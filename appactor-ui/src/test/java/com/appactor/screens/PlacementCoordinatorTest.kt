package com.appactor.screens

import com.appactor.android.spi.AppActorScreensRuntimeSnapshot
import com.appactor.android.spi.InternalAppActorScreensApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

@OptIn(InternalAppActorScreensApi::class)
class PlacementCoordinatorTest {
    private lateinit var tempDir: File
    private lateinit var server: MockWebServer
    private lateinit var signer: ScreenTestFixtures.TestSigner
    private lateinit var scope: CoroutineScope

    private val rowId = ScreenTestFixtures.SCREEN_ROW_ID
    private val revId = ScreenTestFixtures.REVISION_ID
    private val buildId = ScreenTestFixtures.BUILD_ID

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("appactor-placement-coord-test").toFile()
        server = MockWebServer()
        server.start()
        signer = ScreenTestFixtures.TestSigner()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }

    @After
    fun tearDown() {
        scope.cancel()
        server.shutdown()
        tempDir.deleteRecursively()
    }

    private fun baseUrl(): String = server.url("/").toString().trimEnd('/')

    private fun snapshot(
        installId: String = "install-test-1",
        epoch: Long = 1L,
        entitlements: Set<String> = emptySet(),
        queuedAttributes: Map<String, JsonElement> = emptyMap(),
        appUserId: String? = "user_123",
    ): AppActorScreensRuntimeSnapshot = AppActorScreensRuntimeSnapshot(
        apiKey = ScreenTestFixtures.API_KEY,
        baseUrl = baseUrl(),
        headerMode = "default",
        environment = "production",
        verifyResponseSignatures = true,
        requireResponseSignatures = true,
        sessionId = 1L,
        operationEpoch = epoch,
        installId = installId,
        appUserId = appUserId,
        isAnonymous = false,
        activeEntitlementKeys = entitlements,
        queuedAttributes = queuedAttributes,
    )

    private fun serveManifestAndPack(
        manifestBody: String,
        artifact: ScreenBuildArtifact,
        gzipBytes: ByteArray,
        nowSec: Long,
        packGate: CountDownLatch? = null,
        packEntered: CountDownLatch? = null,
        manifestStatus: Int = 200,
        packStatus: Int = 200,
        manifestRequestCounter: AtomicInteger = AtomicInteger(0),
        packRequestCounter: AtomicInteger = AtomicInteger(0),
    ) {
        val manifestPath = "/v1/public/catalog/${ScreenTestFixtures.pkHash}/screens/production/manifest"
        val packPath = "/${artifact.r2Key}"
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.requestUrl?.encodedPath.orEmpty()
                return when (path) {
                    manifestPath -> {
                        manifestRequestCounter.incrementAndGet()
                        if (manifestStatus != 200) {
                            MockResponse().setResponseCode(manifestStatus)
                        } else {
                            MockResponse().setResponseCode(200).setBody(manifestBody).also { resp ->
                                signer.catalogHeaders(manifestPath, manifestBody, signedAt = nowSec, expiresAt = nowSec + 600L)
                                    .forEach { (k, v) -> resp.addHeader(k, v) }
                            }
                        }
                    }
                    packPath -> {
                        packRequestCounter.incrementAndGet()
                        packEntered?.countDown()
                        packGate?.await(5, TimeUnit.SECONDS)
                        if (packStatus != 200) {
                            MockResponse().setResponseCode(packStatus)
                        } else {
                            MockResponse()
                                .setResponseCode(200)
                                .setHeader("Content-Type", "application/octet-stream")
                                .setHeader("Content-Encoding", "identity")
                                .setBody(Buffer().write(gzipBytes))
                        }
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
    }

    private fun singleVariantManifest(
        artifact: ScreenBuildArtifact,
        placementKey: String = "onboarding",
        campaignId: String = "00000000-0000-7000-8000-000000000901",
        variantId: String = "00000000-0000-7000-8000-000000000801",
        splitVersion: Int = 1,
        blockedRevisionIds: List<String> = emptyList(),
        targetingRulesJson: String = "{}",
        frequencyCapJson: String = "null",
    ): String {
        val entriesJson = """{"paywall_main":${ScreenTestFixtures.entryJson(artifact, revisionId = revId)}}"""
        val placementsJson = """[{
            "id":"00000000-0000-7000-8000-000000000701",
            "key":"$placementKey",
            "campaigns":[{
                "id":"$campaignId",
                "name":"Main Campaign",
                "priority":1,
                "targetScreenId":"$rowId",
                "targetExperimentId":null,
                "salt":"salt-1",
                "splitVersion":$splitVersion,
                "variants":[{
                    "id":"$variantId",
                    "name":"Control",
                    "screenId":"paywall_main",
                    "screenRowId":"$rowId",
                    "revisionId":"$revId",
                    "buildId":"$buildId",
                    "weightBp":10000,
                    "position":0
                }],
                "targetingRules":$targetingRulesJson,
                "frequencyCap":$frequencyCapJson
            }]
        }]""".trimIndent().replace("\n", "")
        return ScreenTestFixtures.manifestEnvelopeJson(
            packBaseUrl = baseUrl(),
            blockedRevisionIds = blockedRevisionIds,
            entriesJson = entriesJson,
            placementsJson = placementsJson,
        )
    }

    @Test
    fun `assignment store keeps surviving variantId, reselects on splitVersion bump or removed variant, persists across reload, and rejects blank installId`() {
        val store = PlacementAssignmentStore(tempDir, ScreenTestFixtures.API_KEY, ScreenEnvironment.PRODUCTION)
        val vA = PublicScreenManifestVariant("vA", "A", "sA", rowId, revId, buildId, 5_000, 0)
        val vB = PublicScreenManifestVariant("vB", "B", "sB", rowId, revId, buildId, 5_000, 1)
        val vC = PublicScreenManifestVariant("vC", "C", "sC", rowId, revId, buildId, 10_000, 0)

        val baseCampaign = PublicScreenManifestCampaign(
            id = "c1",
            name = "Split",
            priority = 1,
            salt = "salt-split",
            splitVersion = 1,
            variants = listOf(vA, vB),
        )

        try {
            store.resolveVariant(baseCampaign, "   ")
            fail("Expected IllegalArgumentException for blank installId")
        } catch (_: IllegalArgumentException) {
            // Expected
        }

        // Evaluation does NOT persist assignments.json.
        assertNotNull(store.resolveVariant(baseCampaign, "install-1"))
        val assignmentsFile = ScreenStorageNamespace(tempDir, ScreenTestFixtures.API_KEY, ScreenEnvironment.PRODUCTION).assignmentsFile
        assertFalse(assignmentsFile.exists())

        // Commit sticky assignment for (c1, splitVersion=1).
        assertTrue(store.commitAssignment("c1", 1, "vB", 1_760_000_000.0))
        assertTrue(assignmentsFile.isFile)

        // Fresh store instance reloads sticky vB even when weights flip strongly toward vA.
        val reloaded = PlacementAssignmentStore(tempDir, ScreenTestFixtures.API_KEY, ScreenEnvironment.PRODUCTION)
        val shifted = baseCampaign.copy(variants = listOf(vA.copy(weightBp = 9_999), vB.copy(weightBp = 1)))
        assertEquals("vB", reloaded.resolveVariant(shifted, "install-1")?.id)

        // Removed / weightBp == 0 variant forces deterministic re-selection.
        val zeroWeight = baseCampaign.copy(variants = listOf(vA.copy(weightBp = 10_000), vB.copy(weightBp = 0)))
        assertEquals("vA", reloaded.resolveVariant(zeroWeight, "install-1")?.id)

        // splitVersion bump forces deterministic re-selection without overwriting v1 before commit.
        val bumped = baseCampaign.copy(splitVersion = 2, variants = listOf(vC))
        assertEquals("vC", reloaded.resolveVariant(bumped, "install-1")?.id)
        assertEquals("vB", reloaded.resolveVariant(shifted, "install-1")?.id)
    }

    @Test
    fun `concurrent presentPlacement lets exactly one win, cancel and failure release cap, and expired 30s lease frees slot`() = runBlocking {
        val nowSec = System.currentTimeMillis() / 1000L
        val elapsedMs = AtomicLong(1_000L)
        val epoch = AtomicLong(1L)
        val (artifact, gz) = ScreenTestFixtures.buildArtifact("en-US", """{"ok":true}""".toByteArray(Charsets.UTF_8))
        val manifest = singleVariantManifest(
            artifact = artifact,
            frequencyCapJson = """{"maxImpressions":1,"windowSeconds":3600}""",
        )
        val packGate = CountDownLatch(1)
        val packEntered = CountDownLatch(1)
        serveManifestAndPack(manifest, artifact, gz, nowSec, packGate = packGate, packEntered = packEntered)

        val exposures = mutableListOf<ScreenShownExposure>()
        val repo = ScreenRepository(
            noBackupFilesDir = tempDir,
            apiKey = ScreenTestFixtures.API_KEY,
            appId = ScreenTestFixtures.APP_ID,
            baseUrl = baseUrl(),
            keyring = signer.keyring,
            allowInsecureLocalhost = true,
            operationEpochProvider = { epoch.get() },
            nowEpochSecondsProvider = { nowSec.toDouble() },
            elapsedMsProvider = { elapsedMs.get() },
            backgroundScope = scope,
        )
        val assignmentStore = PlacementAssignmentStore(tempDir, ScreenTestFixtures.API_KEY, ScreenEnvironment.PRODUCTION)
        val freqStore = PlacementFrequencyStore(
            noBackupFilesDir = tempDir,
            apiKey = ScreenTestFixtures.API_KEY,
            environment = ScreenEnvironment.PRODUCTION,
            nowEpochSecondsProvider = { nowSec.toDouble() },
            elapsedMsProvider = { elapsedMs.get() },
        )
        val coordinator = PresentationCoordinator(
            screenRepository = repo,
            assignmentStore = assignmentStore,
            frequencyStore = freqStore,
            runtimeSnapshotProvider = { snapshot(epoch = epoch.get()) },
            operationEpochProvider = { epoch.get() },
            nowEpochSecondsProvider = { nowSec.toDouble() },
            elapsedMsProvider = { elapsedMs.get() },
            onScreenShown = { exposures.add(it) },
        )

        // Two concurrent calls: first acquires lock and waits in pack download; second fails immediately.
        val firstDeferred = async(Dispatchers.IO) { coordinator.presentPlacement("onboarding") }
        assertTrue(packEntered.await(5, TimeUnit.SECONDS))
        val secondResult = coordinator.presentPlacement("onboarding")
        assertTrue(secondResult is ScreenOperationResult.Failure && secondResult.error == ScreenError.AlreadyPresented)

        packGate.countDown()
        val firstHandle = (firstDeferred.await() as ScreenOperationResult.Success).value

        // Pre-commit cancel releases reservation + lock with 0 exposure and 0 sticky assignment.
        firstHandle.cancel()
        assertTrue(exposures.isEmpty())
        assertFalse(ScreenStorageNamespace(tempDir, ScreenTestFixtures.API_KEY, ScreenEnvironment.PRODUCTION).assignmentsFile.exists())
        assertFalse(ScreenStorageNamespace(tempDir, ScreenTestFixtures.API_KEY, ScreenEnvironment.PRODUCTION).frequencyFile.exists())

        // Retry works because cancel did not burn the single cap slot.
        val secondHandle = (coordinator.presentPlacement("onboarding") as ScreenOperationResult.Success).value
        // Advance monotonic clock past the 30s lease: reservation expires and commit fails cleanly.
        elapsedMs.addAndGet(30_000L)
        assertFalse(secondHandle.commitFirstVisibleFrame())
        assertTrue(exposures.isEmpty())

        // Non-positive maxImpressions is rejected cleanly without crashing.
        assertNull(freqStore.reserve("c_bad", ScreenFrequencyCap(maxImpressions = 0, windowSeconds = 60)))

        // Fresh presentation commits strictly once on double commitFirstVisibleFrame(), and cancel after commit is a no-op.
        val thirdHandle = (coordinator.presentPlacement("onboarding") as ScreenOperationResult.Success).value
        assertTrue(thirdHandle.commitFirstVisibleFrame())
        assertFalse(thirdHandle.commitFirstVisibleFrame())
        thirdHandle.cancel()
        assertEquals(1, exposures.size)
        val exposure = exposures.single()
        assertEquals("onboarding", exposure.placementId)
        assertEquals("00000000-0000-7000-8000-000000000901", exposure.campaignId)
        assertEquals("00000000-0000-7000-8000-000000000801", exposure.variantId)
        assertEquals(1, exposure.splitVersion)
        assertEquals("paywall_main", exposure.screenId)
        assertEquals(revId, exposure.revisionId)
        assertEquals(buildId, exposure.buildId)
        assertEquals("production", exposure.environment)
        assertEquals("user_123", exposure.appUserId)
        assertTrue(ScreenStorageNamespace(tempDir, ScreenTestFixtures.API_KEY, ScreenEnvironment.PRODUCTION).assignmentsFile.isFile)
        assertTrue(ScreenStorageNamespace(tempDir, ScreenTestFixtures.API_KEY, ScreenEnvironment.PRODUCTION).frequencyFile.isFile)

        // Lock remains held until dismiss().
        val whilePresented = coordinator.presentPlacement("onboarding")
        assertTrue(whilePresented is ScreenOperationResult.Failure && whilePresented.error == ScreenError.AlreadyPresented)

        thirdHandle.dismiss()
        // Now cap of 1 is exhausted.
        val afterCap = coordinator.presentPlacement("onboarding")
        assertTrue(afterCap is ScreenOperationResult.Failure && afterCap.error == ScreenError.Skipped("frequency_cap_reached"))
    }

    @Test
    fun `preloadPlacement loop records zero impressions, sticky assignments, and exposures`() = runBlocking {
        val nowSec = System.currentTimeMillis() / 1000L
        val (artifact, gz) = ScreenTestFixtures.buildArtifact("en-US", """{"preload":true}""".toByteArray(Charsets.UTF_8))
        val manifest = singleVariantManifest(
            artifact = artifact,
            frequencyCapJson = """{"maxImpressions":1,"windowSeconds":3600}""",
        )
        serveManifestAndPack(manifest, artifact, gz, nowSec)

        val exposures = AtomicInteger(0)
        val repo = ScreenRepository(
            noBackupFilesDir = tempDir,
            apiKey = ScreenTestFixtures.API_KEY,
            appId = ScreenTestFixtures.APP_ID,
            baseUrl = baseUrl(),
            keyring = signer.keyring,
            allowInsecureLocalhost = true,
            nowEpochSecondsProvider = { nowSec.toDouble() },
            backgroundScope = scope,
        )
        val freqStore = PlacementFrequencyStore(tempDir, ScreenTestFixtures.API_KEY, ScreenEnvironment.PRODUCTION, { nowSec.toDouble() })
        val coordinator = PresentationCoordinator(
            screenRepository = repo,
            assignmentStore = PlacementAssignmentStore(tempDir, ScreenTestFixtures.API_KEY, ScreenEnvironment.PRODUCTION),
            frequencyStore = freqStore,
            runtimeSnapshotProvider = { snapshot() },
            nowEpochSecondsProvider = { nowSec.toDouble() },
            onScreenShown = { exposures.incrementAndGet() },
        )

        repeat(200) {
            val res = coordinator.preloadPlacement("onboarding")
            assertTrue(res is ScreenOperationResult.Success)
        }

        val ns = ScreenStorageNamespace(tempDir, ScreenTestFixtures.API_KEY, ScreenEnvironment.PRODUCTION)
        assertEquals(0, exposures.get())
        assertFalse(ns.assignmentsFile.exists())
        assertFalse(ns.frequencyFile.exists())
        // Subsequent real presentation still succeeds with cap == 1.
        val handle = (coordinator.presentPlacement("onboarding") as ScreenOperationResult.Success).value
        assertNotNull(handle)
        handle.dismiss()
    }

    @Test
    fun `pack failure releases cap reservation, epoch change aborts without commit, and attributes merge caller overrides`() = runBlocking {
        val nowSec = System.currentTimeMillis() / 1000L
        val epoch = AtomicLong(1L)
        val manifestReqs = AtomicInteger(0)
        val (artifact, gz) = ScreenTestFixtures.buildArtifact("en-US", """{"attr":"ok"}""".toByteArray(Charsets.UTF_8))
        val manifest = singleVariantManifest(
            artifact = artifact,
            targetingRulesJson = """{"attributes":{"tier":"pro","source":"queued"}}""",
            frequencyCapJson = """{"maxImpressions":1,"windowSeconds":3600}""",
        )

        serveManifestAndPack(manifest, artifact, gz, nowSec, packStatus = 500, manifestRequestCounter = manifestReqs)
        val exposures = AtomicInteger(0)
        val repo = ScreenRepository(
            noBackupFilesDir = tempDir,
            apiKey = ScreenTestFixtures.API_KEY,
            appId = ScreenTestFixtures.APP_ID,
            baseUrl = baseUrl(),
            keyring = signer.keyring,
            allowInsecureLocalhost = true,
            operationEpochProvider = { epoch.get() },
            nowEpochSecondsProvider = { nowSec.toDouble() },
            backgroundScope = scope,
        )
        val freqStore = PlacementFrequencyStore(tempDir, ScreenTestFixtures.API_KEY, ScreenEnvironment.PRODUCTION, { nowSec.toDouble() })
        val coordinator = PresentationCoordinator(
            screenRepository = repo,
            assignmentStore = PlacementAssignmentStore(tempDir, ScreenTestFixtures.API_KEY, ScreenEnvironment.PRODUCTION),
            frequencyStore = freqStore,
            runtimeSnapshotProvider = {
                snapshot(
                    epoch = epoch.get(),
                    queuedAttributes = mapOf(
                        "tier" to JsonPrimitive("free"),
                        "source" to JsonPrimitive("queued"),
                    ),
                )
            },
            operationEpochProvider = { epoch.get() },
            nowEpochSecondsProvider = { nowSec.toDouble() },
            onScreenShown = { exposures.incrementAndGet() },
        )

        // Caller overrides tier="pro" over queued tier="free" with zero extra network call.
        val failRes = coordinator.presentPlacement(
            placementKey = "onboarding",
            attributes = mapOf("tier" to JsonPrimitive("pro")),
        )
        assertTrue(failRes is ScreenOperationResult.Failure && failRes.error is ScreenError.Failed)
        assertEquals(1, manifestReqs.get())

        // Retry with pack healthy succeeds because failed prep released reservation & lock.
        serveManifestAndPack(manifest, artifact, gz, nowSec, packStatus = 200, manifestRequestCounter = manifestReqs)
        val handle = (
            coordinator.presentPlacement(
                placementKey = "onboarding",
                attributes = mapOf("tier" to JsonPrimitive("pro")),
            ) as ScreenOperationResult.Success
            ).value

        // Epoch change before first visible frame aborts commit with zero sticky/impression/exposure.
        epoch.incrementAndGet()
        assertFalse(handle.commitFirstVisibleFrame())
        assertEquals(0, exposures.get())
        val ns = ScreenStorageNamespace(tempDir, ScreenTestFixtures.API_KEY, ScreenEnvironment.PRODUCTION)
        assertFalse(ns.assignmentsFile.exists())
        assertFalse(ns.frequencyFile.exists())

        // Lock released so next presentation on new epoch works.
        val freshHandle = (
            coordinator.presentPlacement(
                placementKey = "onboarding",
                attributes = mapOf("tier" to JsonPrimitive("pro")),
            ) as ScreenOperationResult.Success
            ).value
        assertTrue(freshHandle.commitFirstVisibleFrame())
        assertEquals(1, exposures.get())
        freshHandle.dismiss()
    }

    @Test
    fun `expired Tier 1 survives restart and transient refresh errors but still enforces revocations`() = runBlocking {
        val now = System.currentTimeMillis() / 1000L
        var clock = now.toDouble()
        val (artifact, gzip) = ScreenTestFixtures.buildArtifact("en-US", """{"tier":1}""".toByteArray())
        fun repository() = ScreenRepository(
            tempDir, ScreenTestFixtures.API_KEY, ScreenTestFixtures.APP_ID, baseUrl(),
            keyring = signer.keyring, allowInsecureLocalhost = true,
            nowEpochSecondsProvider = { clock }, backgroundScope = scope,
        )
        serveManifestAndPack(singleVariantManifest(artifact), artifact, gzip, now)
        assertTrue(repository().loadScreenPack("paywall_main", listOf("en-US")) is ScreenOperationResult.Success)

        clock += 600
        val repo = repository()
        val coordinator = PresentationCoordinator(repo, runtimeSnapshotProvider = { snapshot() })
        serveManifestAndPack("{}", artifact, gzip, now, manifestStatus = 503)
        for (budget in listOf(5_000L, 0L)) {
            val result = coordinator.presentPlacement("onboarding", timeoutMs = budget) as ScreenOperationResult.Success
            assertTrue(result.value.pack.fromCache)
            assertFalse(result.value.isOfflineFallback)
            assertNotNull(result.value.campaignId)
            result.value.cancel()
        }
        assertNull(repo.currentValidManifestSnapshot())
        val embedded = signer.offlinePackV2Envelope(
            issuedAt = java.time.Instant.ofEpochSecond(now - 60).toString(),
            refreshAfter = java.time.Instant.ofEpochSecond(now + 3600).toString(),
            expiresAt = java.time.Instant.ofEpochSecond(now + 86400).toString(),
        )
        repo.registerFallbackScreen("other", embedded)
        val other = (coordinator.presentPlacement("other") as ScreenOperationResult.Success).value
        assertTrue(other.isOfflineFallback)
        other.cancel()
        repo.manifestStore.mergeAndSaveBlockedRevisionIds(listOf(revId))
        assertEquals(
            ScreenOperationResult.Failure(ScreenError.Skipped("revision_blocked")),
            coordinator.presentPlacement("onboarding"),
        )
    }

    @Test
    fun `a verified pack can be presented even when it exceeds the CAS budget`() = runBlocking {
        val (artifact, gzip) = ScreenTestFixtures.buildArtifact("en-US", """{"tier":1}""".toByteArray())
        serveManifestAndPack(singleVariantManifest(artifact), artifact, gzip, System.currentTimeMillis() / 1000L)
        val repo = ScreenRepository(
            tempDir, ScreenTestFixtures.API_KEY, baseUrl = baseUrl(), keyring = signer.keyring,
            allowInsecureLocalhost = true, casMaxBytes = 1, backgroundScope = scope,
        )
        val coordinator = PresentationCoordinator(repo, runtimeSnapshotProvider = { snapshot() })
        val prepared = (coordinator.presentPlacement("onboarding") as ScreenOperationResult.Success).value
        assertFalse(prepared.pack.fromCache)
        assertEquals(artifact.jsonSha256, ScreenCrypto.sha256Hex(prepared.pack.jsonBytes))
        assertEquals(0, repo.casStats().entryCount)
        assertTrue(prepared.commitFirstVisibleFrame())
        prepared.dismiss()
    }

    @Test
    fun `online targeting rejection, frequency cap, revocation, and no-match never invoke Tier 2 fallback while unavailable does`() = runBlocking {
        val nowSecLong = System.currentTimeMillis() / 1000L
        val nowSec = nowSecLong.toDouble()
        val offlineEnv = signer.offlinePackV2Envelope(
            issuedAt = java.time.Instant.ofEpochSecond(nowSecLong - 3_600L).toString(),
            refreshAfter = java.time.Instant.ofEpochSecond(nowSecLong + 3_600L).toString(),
            expiresAt = java.time.Instant.ofEpochSecond(nowSecLong + 86_400L).toString(),
        )
        val (artifact, gz) = ScreenTestFixtures.buildArtifact("en-US", """{"online":true}""".toByteArray(Charsets.UTF_8))

        val offlineExposures = mutableListOf<ScreenShownExposure>()
        suspend fun runCase(
            manifestBody: String,
            manifestStatus: Int = 200,
            placementKey: String = "onboarding",
            preCommitCapCampaignId: String? = null,
            captureExposures: MutableList<ScreenShownExposure>? = null,
        ): ScreenOperationResult<PreparedPresentation> {
            val caseDir = Files.createTempDirectory(tempDir.toPath(), "case").toFile()
            serveManifestAndPack(manifestBody, artifact, gz, nowSecLong, manifestStatus = manifestStatus)
            val repo = ScreenRepository(
                noBackupFilesDir = caseDir,
                apiKey = ScreenTestFixtures.API_KEY,
                appId = ScreenTestFixtures.APP_ID,
                baseUrl = baseUrl(),
                keyring = signer.keyring,
                allowInsecureLocalhost = true,
                nowEpochSecondsProvider = { nowSec },
                backgroundScope = scope,
            )
            repo.registerFallbackScreen("onboarding", offlineEnv)
            val freqStore = PlacementFrequencyStore(caseDir, ScreenTestFixtures.API_KEY, ScreenEnvironment.PRODUCTION, { nowSec })
            if (preCommitCapCampaignId != null) {
                val resId = freqStore.reserve(preCommitCapCampaignId, ScreenFrequencyCap(1, 3600))!!
                assertTrue(freqStore.commit(resId))
            }
            val coordinator = PresentationCoordinator(
                screenRepository = repo,
                assignmentStore = PlacementAssignmentStore(caseDir, ScreenTestFixtures.API_KEY, ScreenEnvironment.PRODUCTION),
                frequencyStore = freqStore,
                runtimeSnapshotProvider = { snapshot() },
                nowEpochSecondsProvider = { nowSec },
                onScreenShown = captureExposures?.let { list -> { list.add(it) } },
            )
            return coordinator.presentPlacement(placementKey)
        }

        // Targeting rejected -> Skipped("targeting_rejected"), NO fallback.
        val targeting = runCase(singleVariantManifest(artifact, targetingRulesJson = """{"countries":["JP"]}"""))
        assertEquals(ScreenOperationResult.Failure(ScreenError.Skipped("targeting_rejected")), targeting)

        // Frequency cap reached -> Skipped("frequency_cap_reached"), NO fallback.
        val capped = runCase(
            singleVariantManifest(artifact, frequencyCapJson = """{"maxImpressions":1,"windowSeconds":3600}"""),
            preCommitCapCampaignId = "00000000-0000-7000-8000-000000000901",
        )
        assertEquals(ScreenOperationResult.Failure(ScreenError.Skipped("frequency_cap_reached")), capped)

        // Revision blocked -> Skipped("revision_blocked"), NO fallback.
        val blocked = runCase(singleVariantManifest(artifact, blockedRevisionIds = listOf(revId)))
        assertEquals(ScreenOperationResult.Failure(ScreenError.Skipped("revision_blocked")), blocked)

        // Valid online manifest with unknown placement key -> Skipped("online_no_match"), NO fallback.
        val noMatch = runCase(
            ScreenTestFixtures.manifestEnvelopeJson(packBaseUrl = baseUrl(), placementsJson = "[]"),
            placementKey = "onboarding",
        )
        assertEquals(ScreenOperationResult.Failure(ScreenError.Skipped("online_no_match")), noMatch)

        // Genuine unavailability (HTTP 500, no cache) -> Tier 2 offline fallback succeeds with null campaign metadata.
        val offline = runCase("{}", manifestStatus = 500, captureExposures = offlineExposures)
        val offlineHandle = (offline as ScreenOperationResult.Success).value
        assertTrue(offlineHandle.isOfflineFallback)
        assertNull(offlineHandle.campaignId)
        assertNull(offlineHandle.variantId)
        assertNull(offlineHandle.splitVersion)
        assertTrue(offlineHandle.commitFirstVisibleFrame())
        assertEquals(1, offlineExposures.size)
        assertNull(offlineExposures.single().campaignId)
        assertNull(offlineExposures.single().variantId)
        assertNull(offlineExposures.single().splitVersion)
        assertEquals("paywall_main", offlineExposures.single().screenId)
        offlineHandle.dismiss()
    }

    @Test
    fun `incompatible capability or minSdkVersion on online campaign fails closed without Tier 2 fallback`() = runBlocking {
        val nowSecLong = System.currentTimeMillis() / 1000L
        val nowSec = nowSecLong.toDouble()
        val offlineEnv = signer.offlinePackV2Envelope(
            issuedAt = java.time.Instant.ofEpochSecond(nowSecLong - 3_600L).toString(),
            refreshAfter = java.time.Instant.ofEpochSecond(nowSecLong + 3_600L).toString(),
            expiresAt = java.time.Instant.ofEpochSecond(nowSecLong + 86_400L).toString(),
        )
        val (artifact, gz) = ScreenTestFixtures.buildArtifact("en-US", """{"ok":true}""".toByteArray(Charsets.UTF_8))

        suspend fun runIncompatibleCase(minSdkVersion: String, capabilities: List<String>): ScreenOperationResult<PreparedPresentation> {
            val caseDir = Files.createTempDirectory(tempDir.toPath(), "incompat").toFile()
            val entryJson = ScreenTestFixtures.entryJson(
                artifact = artifact,
                revisionId = revId,
                minSdkVersion = minSdkVersion,
                capabilities = capabilities,
            )
            val manifest = ScreenTestFixtures.manifestEnvelopeJson(
                packBaseUrl = baseUrl(),
                entriesJson = """{"paywall_main":$entryJson}""",
                placementsJson = """[{"id":"p1","key":"onboarding","campaigns":[{"id":"c1","name":"Main","priority":1,"targetScreenId":"$rowId","targetExperimentId":null,"salt":"salt-1","splitVersion":1,"variants":[{"id":"v1","name":"Control","screenId":"paywall_main","screenRowId":"$rowId","revisionId":"$revId","buildId":"$buildId","weightBp":10000,"position":0}],"targetingRules":{},"frequencyCap":{"maxImpressions":1,"windowSeconds":3600}}]}]""",
            )
            serveManifestAndPack(manifest, artifact, gz, nowSecLong)
            val repo = ScreenRepository(
                noBackupFilesDir = caseDir,
                apiKey = ScreenTestFixtures.API_KEY,
                appId = ScreenTestFixtures.APP_ID,
                baseUrl = baseUrl(),
                keyring = signer.keyring,
                allowInsecureLocalhost = true,
                nowEpochSecondsProvider = { nowSec },
                backgroundScope = scope,
            )
            repo.registerFallbackScreen("onboarding", offlineEnv)
            val coordinator = PresentationCoordinator(
                screenRepository = repo,
                assignmentStore = PlacementAssignmentStore(caseDir, ScreenTestFixtures.API_KEY, ScreenEnvironment.PRODUCTION),
                frequencyStore = PlacementFrequencyStore(caseDir, ScreenTestFixtures.API_KEY, ScreenEnvironment.PRODUCTION, { nowSec }),
                runtimeSnapshotProvider = { snapshot() },
                nowEpochSecondsProvider = { nowSec },
            )
            return coordinator.presentPlacement("onboarding")
        }

        val badCap = runIncompatibleCase(minSdkVersion = "0.1.0", capabilities = listOf("motion@1", "future@9"))
        assertEquals(ScreenOperationResult.Failure(ScreenError.Skipped("incompatible_screen")), badCap)

        val badSdk = runIncompatibleCase(minSdkVersion = "9.9.9", capabilities = listOf("motion@1"))
        assertEquals(ScreenOperationResult.Failure(ScreenError.Skipped("incompatible_screen")), badSdk)
    }

    @Test
    fun `appUserId change with unchanged epoch aborts commit with zero sticky and zero exposure`() = runBlocking {
        val nowSecLong = System.currentTimeMillis() / 1000L
        val nowSec = nowSecLong.toDouble()
        val (artifact, gz) = ScreenTestFixtures.buildArtifact("en-US", """{"ok":true}""".toByteArray(Charsets.UTF_8))
        val manifest = singleVariantManifest(
            artifact = artifact,
            frequencyCapJson = """{"maxImpressions":1,"windowSeconds":3600}""",
        )
        serveManifestAndPack(manifest, artifact, gz, nowSecLong)

        var currentUserId: String? = "user_before"
        val exposures = AtomicInteger(0)
        val repo = ScreenRepository(
            noBackupFilesDir = tempDir,
            apiKey = ScreenTestFixtures.API_KEY,
            appId = ScreenTestFixtures.APP_ID,
            baseUrl = baseUrl(),
            keyring = signer.keyring,
            allowInsecureLocalhost = true,
            operationEpochProvider = { 1L },
            nowEpochSecondsProvider = { nowSec },
            backgroundScope = scope,
        )
        val coordinator = PresentationCoordinator(
            screenRepository = repo,
            assignmentStore = PlacementAssignmentStore(tempDir, ScreenTestFixtures.API_KEY, ScreenEnvironment.PRODUCTION),
            frequencyStore = PlacementFrequencyStore(tempDir, ScreenTestFixtures.API_KEY, ScreenEnvironment.PRODUCTION, { nowSec }),
            runtimeSnapshotProvider = { snapshot(epoch = 1L, appUserId = currentUserId) },
            operationEpochProvider = { 1L },
            nowEpochSecondsProvider = { nowSec },
            onScreenShown = { exposures.incrementAndGet() },
        )

        val handle = (coordinator.presentPlacement("onboarding") as ScreenOperationResult.Success).value
        // Switch appUserId while keeping operationEpoch identical.
        currentUserId = "user_after"
        assertFalse(handle.commitFirstVisibleFrame())
        assertEquals(0, exposures.get())
        val ns = ScreenStorageNamespace(tempDir, ScreenTestFixtures.API_KEY, ScreenEnvironment.PRODUCTION)
        assertFalse(ns.assignmentsFile.exists())
        assertFalse(ns.frequencyFile.exists())

        // Lock and reservation released cleanly.
        val next = (coordinator.presentPlacement("onboarding") as ScreenOperationResult.Success).value
        assertTrue(next.commitFirstVisibleFrame())
        assertEquals(1, exposures.get())
        next.dismiss()
    }

    @Test
    fun `revocation added to blocked-revisions before commit blocks online and Tier 2 handles with zero sticky and zero exposure`() = runBlocking {
        val nowSecLong = System.currentTimeMillis() / 1000L
        val nowSec = nowSecLong.toDouble()
        val (artifact, gz) = ScreenTestFixtures.buildArtifact("en-US", """{"ok":true}""".toByteArray(Charsets.UTF_8))

        // Online handle revoked before commitFirstVisibleFrame().
        val onlineDir = Files.createTempDirectory(tempDir.toPath(), "revoked-online").toFile()
        val manifest = singleVariantManifest(
            artifact = artifact,
            frequencyCapJson = """{"maxImpressions":1,"windowSeconds":3600}""",
        )
        serveManifestAndPack(manifest, artifact, gz, nowSecLong)
        val onlineExposures = AtomicInteger(0)
        val onlineRepo = ScreenRepository(
            noBackupFilesDir = onlineDir,
            apiKey = ScreenTestFixtures.API_KEY,
            appId = ScreenTestFixtures.APP_ID,
            baseUrl = baseUrl(),
            keyring = signer.keyring,
            allowInsecureLocalhost = true,
            nowEpochSecondsProvider = { nowSec },
            backgroundScope = scope,
        )
        val onlineCoordinator = PresentationCoordinator(
            screenRepository = onlineRepo,
            assignmentStore = PlacementAssignmentStore(onlineDir, ScreenTestFixtures.API_KEY, ScreenEnvironment.PRODUCTION),
            frequencyStore = PlacementFrequencyStore(onlineDir, ScreenTestFixtures.API_KEY, ScreenEnvironment.PRODUCTION, { nowSec }),
            runtimeSnapshotProvider = { snapshot() },
            nowEpochSecondsProvider = { nowSec },
            onScreenShown = { onlineExposures.incrementAndGet() },
        )
        val onlineHandle = (onlineCoordinator.presentPlacement("onboarding") as ScreenOperationResult.Success).value
        val onlineNs = ScreenStorageNamespace(onlineDir, ScreenTestFixtures.API_KEY, ScreenEnvironment.PRODUCTION)
        ScreenStorageNamespace.atomicWriteBytes(onlineNs.blockedRevisionsFile, """["$revId"]""".toByteArray(Charsets.UTF_8))

        assertFalse(onlineHandle.commitFirstVisibleFrame())
        assertEquals(0, onlineExposures.get())
        assertFalse(onlineNs.assignmentsFile.exists())
        assertFalse(onlineNs.frequencyFile.exists())

        // Tier 2 offline fallback handle revoked before commitFirstVisibleFrame().
        val offlineDir = Files.createTempDirectory(tempDir.toPath(), "revoked-offline").toFile()
        serveManifestAndPack("{}", artifact, gz, nowSecLong, manifestStatus = 500)
        val offlineExposures = AtomicInteger(0)
        val offlineEnv = signer.offlinePackV2Envelope(
            issuedAt = java.time.Instant.ofEpochSecond(nowSecLong - 3_600L).toString(),
            refreshAfter = java.time.Instant.ofEpochSecond(nowSecLong + 3_600L).toString(),
            expiresAt = java.time.Instant.ofEpochSecond(nowSecLong + 86_400L).toString(),
        )
        val offlineRepo = ScreenRepository(
            noBackupFilesDir = offlineDir,
            apiKey = ScreenTestFixtures.API_KEY,
            appId = ScreenTestFixtures.APP_ID,
            baseUrl = baseUrl(),
            keyring = signer.keyring,
            allowInsecureLocalhost = true,
            nowEpochSecondsProvider = { nowSec },
            backgroundScope = scope,
        )
        offlineRepo.registerFallbackScreen("onboarding", offlineEnv)
        val offlineCoordinator = PresentationCoordinator(
            screenRepository = offlineRepo,
            assignmentStore = PlacementAssignmentStore(offlineDir, ScreenTestFixtures.API_KEY, ScreenEnvironment.PRODUCTION),
            frequencyStore = PlacementFrequencyStore(offlineDir, ScreenTestFixtures.API_KEY, ScreenEnvironment.PRODUCTION, { nowSec }),
            runtimeSnapshotProvider = { snapshot() },
            nowEpochSecondsProvider = { nowSec },
            onScreenShown = { offlineExposures.incrementAndGet() },
        )
        val offlineHandle = (offlineCoordinator.presentPlacement("onboarding") as ScreenOperationResult.Success).value
        assertTrue(offlineHandle.isOfflineFallback)
        val offlineNs = ScreenStorageNamespace(offlineDir, ScreenTestFixtures.API_KEY, ScreenEnvironment.PRODUCTION)
        ScreenStorageNamespace.atomicWriteBytes(offlineNs.blockedRevisionsFile, """["$revId"]""".toByteArray(Charsets.UTF_8))

        assertFalse(offlineHandle.commitFirstVisibleFrame())
        assertEquals(0, offlineExposures.get())
        assertFalse(offlineNs.assignmentsFile.exists())
        assertFalse(offlineNs.frequencyFile.exists())
    }

    @Test
    fun `assignmentStore commit failure skips exposure and frequency burn, and frequencyStore failure rolls back sticky assignment`() = runBlocking {
        val nowSecLong = System.currentTimeMillis() / 1000L
        val nowSec = nowSecLong.toDouble()
        val (artifact, gz) = ScreenTestFixtures.buildArtifact("en-US", """{"ok":true}""".toByteArray(Charsets.UTF_8))
        val manifest = singleVariantManifest(
            artifact = artifact,
            frequencyCapJson = """{"maxImpressions":1,"windowSeconds":3600}""",
        )
        serveManifestAndPack(manifest, artifact, gz, nowSecLong)

        // Case 1: assignmentStore.commitAssignment fails (assignmentsFile blocked by non-empty directory).
        val assignFailDir = Files.createTempDirectory(tempDir.toPath(), "assign-fail").toFile()
        val assignFailNs = ScreenStorageNamespace(assignFailDir, ScreenTestFixtures.API_KEY, ScreenEnvironment.PRODUCTION)
        assertTrue(assignFailNs.assignmentsFile.mkdirs())
        File(assignFailNs.assignmentsFile, "blocker").writeText("keep")
        val assignFailExposures = AtomicInteger(0)
        val assignFailRepo = ScreenRepository(
            noBackupFilesDir = assignFailDir,
            apiKey = ScreenTestFixtures.API_KEY,
            appId = ScreenTestFixtures.APP_ID,
            baseUrl = baseUrl(),
            keyring = signer.keyring,
            allowInsecureLocalhost = true,
            nowEpochSecondsProvider = { nowSec },
            backgroundScope = scope,
        )
        val assignFailFreq = PlacementFrequencyStore(assignFailDir, ScreenTestFixtures.API_KEY, ScreenEnvironment.PRODUCTION, { nowSec })
        val assignFailCoordinator = PresentationCoordinator(
            screenRepository = assignFailRepo,
            assignmentStore = PlacementAssignmentStore(assignFailDir, ScreenTestFixtures.API_KEY, ScreenEnvironment.PRODUCTION),
            frequencyStore = assignFailFreq,
            runtimeSnapshotProvider = { snapshot() },
            nowEpochSecondsProvider = { nowSec },
            onScreenShown = { assignFailExposures.incrementAndGet() },
        )

        val handle1 = (assignFailCoordinator.presentPlacement("onboarding") as ScreenOperationResult.Success).value
        assertFalse(handle1.commitFirstVisibleFrame())
        assertEquals(0, assignFailExposures.get())
        assertFalse(assignFailNs.frequencyFile.exists())
        // Lock & reservation were released so another presentation can still be attempted.
        val retryAfterAssignFail = (assignFailCoordinator.presentPlacement("onboarding") as ScreenOperationResult.Success).value
        retryAfterAssignFail.dismiss()

        // Case 2: frequencyStore.commit fails after sticky write -> sticky entry rolled back & zero exposure.
        val freqFailDir = Files.createTempDirectory(tempDir.toPath(), "freq-fail").toFile()
        val freqFailNs = ScreenStorageNamespace(freqFailDir, ScreenTestFixtures.API_KEY, ScreenEnvironment.PRODUCTION)
        assertTrue(freqFailNs.frequencyFile.mkdirs())
        File(freqFailNs.frequencyFile, "blocker").writeText("keep")
        val freqFailExposures = AtomicInteger(0)
        val freqFailRepo = ScreenRepository(
            noBackupFilesDir = freqFailDir,
            apiKey = ScreenTestFixtures.API_KEY,
            appId = ScreenTestFixtures.APP_ID,
            baseUrl = baseUrl(),
            keyring = signer.keyring,
            allowInsecureLocalhost = true,
            nowEpochSecondsProvider = { nowSec },
            backgroundScope = scope,
        )
        val freqFailCoordinator = PresentationCoordinator(
            screenRepository = freqFailRepo,
            assignmentStore = PlacementAssignmentStore(freqFailDir, ScreenTestFixtures.API_KEY, ScreenEnvironment.PRODUCTION),
            frequencyStore = PlacementFrequencyStore(freqFailDir, ScreenTestFixtures.API_KEY, ScreenEnvironment.PRODUCTION, { nowSec }),
            runtimeSnapshotProvider = { snapshot() },
            nowEpochSecondsProvider = { nowSec },
            onScreenShown = { freqFailExposures.incrementAndGet() },
        )

        val handle2 = (freqFailCoordinator.presentPlacement("onboarding") as ScreenOperationResult.Success).value
        assertFalse(handle2.commitFirstVisibleFrame())
        assertEquals(0, freqFailExposures.get())
        assertFalse(freqFailNs.assignmentsFile.exists())
    }

    @Test
    fun `single-entry cold preloadPlacement promotes pending manifest so presentPlacement reuses it without refetch`() = runBlocking {
        val nowSecLong = System.currentTimeMillis() / 1000L
        val nowSec = nowSecLong.toDouble()
        val manifestReqs = AtomicInteger(0)
        val packReqs = AtomicInteger(0)
        val (artifact, gz) = ScreenTestFixtures.buildArtifact("en-US", """{"warm":true}""".toByteArray(Charsets.UTF_8))
        val manifest = singleVariantManifest(artifact = artifact)
        serveManifestAndPack(
            manifestBody = manifest,
            artifact = artifact,
            gzipBytes = gz,
            nowSec = nowSecLong,
            manifestRequestCounter = manifestReqs,
            packRequestCounter = packReqs,
        )

        val repo = ScreenRepository(
            noBackupFilesDir = tempDir,
            apiKey = ScreenTestFixtures.API_KEY,
            appId = ScreenTestFixtures.APP_ID,
            baseUrl = baseUrl(),
            keyring = signer.keyring,
            allowInsecureLocalhost = true,
            nowEpochSecondsProvider = { nowSec },
            backgroundScope = scope,
        )
        val coordinator = PresentationCoordinator(
            screenRepository = repo,
            assignmentStore = PlacementAssignmentStore(tempDir, ScreenTestFixtures.API_KEY, ScreenEnvironment.PRODUCTION),
            frequencyStore = PlacementFrequencyStore(tempDir, ScreenTestFixtures.API_KEY, ScreenEnvironment.PRODUCTION, { nowSec }),
            runtimeSnapshotProvider = { snapshot() },
            nowEpochSecondsProvider = { nowSec },
        )

        assertTrue(coordinator.preloadPlacement("onboarding") is ScreenOperationResult.Success)
        assertEquals(1, manifestReqs.get())
        assertEquals(1, packReqs.get())
        val ns = ScreenStorageNamespace(tempDir, ScreenTestFixtures.API_KEY, ScreenEnvironment.PRODUCTION)
        assertTrue(ns.manifestFile.isFile)

        val handle = (coordinator.presentPlacement("onboarding") as ScreenOperationResult.Success).value
        assertEquals(1, manifestReqs.get())
        assertEquals(1, packReqs.get())
        assertTrue(handle.pack.fromCache)
        handle.dismiss()
    }

    @Test
    fun `cold start 2-variant 50-50 AB manifest persists manifest and serves cached winning variant offline with 0 network calls`() = runBlocking {
        val nowSecLong = System.currentTimeMillis() / 1000L
        val nowSec = nowSecLong.toDouble()
        val revA = "00000000-0000-7000-8000-0000000000aa"
        val revB = "00000000-0000-7000-8000-0000000000bb"
        val buildA = "00000000-0000-7000-8000-0000000010aa"
        val buildB = "00000000-0000-7000-8000-0000000010bb"
        val rowA = "00000000-0000-7000-8000-0000000020aa"
        val rowB = "00000000-0000-7000-8000-0000000020bb"

        val packAJson = """{"variant":"A"}""".toByteArray(Charsets.UTF_8)
        val packBJson = """{"variant":"B"}""".toByteArray(Charsets.UTF_8)
        val (artA, gzA) = ScreenTestFixtures.buildArtifact("en-US", packAJson)
        val (artB, gzB) = ScreenTestFixtures.buildArtifact("en-US", packBJson)

        val winningInstallId = (1..100).map { "install-ab-$it" }.first { candidate ->
            com.appactor.android.spi.AppActorScreensSpi.selectVariantId(
                installId = candidate,
                salt = "salt-ab-50",
                variants = listOf(
                    com.appactor.android.spi.AppActorScreensBucketVariant("v_a", 5_000, 0),
                    com.appactor.android.spi.AppActorScreensBucketVariant("v_b", 5_000, 1),
                ),
            ) == "v_a"
        }

        fun customEntryJson(artifact: ScreenBuildArtifact, screenRowId: String, revisionId: String, buildId: String): String = """{
            "screenRowId":"$screenRowId",
            "buildId":"$buildId",
            "revisionId":"$revisionId",
            "revisionNumber":1,
            "schemaVersion":"1",
            "compilerVersion":"1.3.0",
            "compilerDigest":"${"c".repeat(64)}",
            "minSdkVersion":"0.0.1",
            "capabilities":["motion@1"],
            "sourceLanguage":"${artifact.language}",
            "languages":["${artifact.language}"],
            "cdnNamespace":"${ScreenTestFixtures.CDN_NAMESPACE}",
            "artifacts":{"${artifact.language}":{
                "language":"${artifact.language}",
                "r2Key":"${artifact.r2Key}",
                "jsonSha256":"${artifact.jsonSha256}",
                "gzipSha256":"${artifact.gzipSha256}",
                "jsonBytes":${artifact.jsonBytes},
                "gzipBytes":${artifact.gzipBytes},
                "verifiedAt":"${artifact.verifiedAt}"
            }},
            "assetIds":[],
            "screenRefs":[],
            "publishContentHash":"${"d".repeat(64)}"
        }""".trimIndent().replace("\n", "")

        val manifestPath = "/v1/public/catalog/${ScreenTestFixtures.pkHash}/screens/production/manifest"
        val manifestBody = ScreenTestFixtures.manifestEnvelopeJson(
            generation = 1,
            packBaseUrl = baseUrl(),
            entriesJson = """{"paywall_a":${customEntryJson(artA, rowA, revA, buildA)},"paywall_b":${customEntryJson(artB, rowB, revB, buildB)}}""",
            placementsJson = """[{"id":"p_ab","key":"onboarding","campaigns":[{"id":"c_ab","name":"AB 50/50","priority":1,"targetScreenId":null,"targetExperimentId":null,"salt":"salt-ab-50","splitVersion":1,"variants":[{"id":"v_a","name":"A","screenId":"paywall_a","screenRowId":"$rowA","revisionId":"$revA","buildId":"$buildA","weightBp":5000,"position":0},{"id":"v_b","name":"B","screenId":"paywall_b","screenRowId":"$rowB","revisionId":"$revB","buildId":"$buildB","weightBp":5000,"position":1}],"targetingRules":{},"frequencyCap":null}]}]""",
        )

        val offline = java.util.concurrent.atomic.AtomicBoolean(false)
        val manifestReqs = AtomicInteger(0)
        val packAReqs = AtomicInteger(0)
        val packBReqs = AtomicInteger(0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (offline.get()) {
                    manifestReqs.incrementAndGet()
                    return MockResponse().setResponseCode(503)
                }
                return when (request.requestUrl?.encodedPath) {
                    manifestPath -> {
                        manifestReqs.incrementAndGet()
                        MockResponse().setResponseCode(200).setBody(manifestBody).also { resp ->
                            signer.catalogHeaders(manifestPath, manifestBody, signedAt = nowSecLong, expiresAt = nowSecLong + 600L)
                                .forEach { (k, v) -> resp.addHeader(k, v) }
                        }
                    }
                    "/${artA.r2Key}" -> {
                        packAReqs.incrementAndGet()
                        MockResponse().setResponseCode(200)
                            .setHeader("Content-Encoding", "identity")
                            .setBody(Buffer().write(gzA))
                    }
                    "/${artB.r2Key}" -> {
                        packBReqs.incrementAndGet()
                        MockResponse().setResponseCode(200)
                            .setHeader("Content-Encoding", "identity")
                            .setBody(Buffer().write(gzB))
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val warmRepo = ScreenRepository(
            noBackupFilesDir = tempDir,
            apiKey = ScreenTestFixtures.API_KEY,
            appId = ScreenTestFixtures.APP_ID,
            baseUrl = baseUrl(),
            keyring = signer.keyring,
            allowInsecureLocalhost = true,
            nowEpochSecondsProvider = { nowSec },
            backgroundScope = scope,
        )
        val warmCoordinator = PresentationCoordinator(
            screenRepository = warmRepo,
            runtimeSnapshotProvider = { snapshot(installId = winningInstallId) },
            nowEpochSecondsProvider = { nowSec },
        )

        val preloaded = warmCoordinator.preloadPlacement("onboarding") as ScreenOperationResult.Success
        assertEquals("paywall_a", String(preloaded.value.jsonBytes).let { if (it.contains("\"A\"")) "paywall_a" else "paywall_b" })
        assertEquals(1, manifestReqs.get())
        assertEquals(1, packAReqs.get())
        assertEquals(0, packBReqs.get())

        val ns = ScreenStorageNamespace(tempDir, ScreenTestFixtures.API_KEY, ScreenEnvironment.PRODUCTION)
        assertTrue(ns.manifestFile.isFile)
        val cas = ScreenCasStore(ns)
        assertNotNull(cas.get(artA.jsonSha256))
        assertNull(cas.get(artB.jsonSha256))

        // Go completely offline and reopen fresh instances; presentPlacement must succeed with 0 network calls.
        offline.set(true)
        val offlineRepo = ScreenRepository(
            noBackupFilesDir = tempDir,
            apiKey = ScreenTestFixtures.API_KEY,
            appId = ScreenTestFixtures.APP_ID,
            baseUrl = baseUrl(),
            keyring = signer.keyring,
            allowInsecureLocalhost = true,
            nowEpochSecondsProvider = { nowSec },
            backgroundScope = scope,
        )
        val offlineCoordinator = PresentationCoordinator(
            screenRepository = offlineRepo,
            runtimeSnapshotProvider = { snapshot(installId = winningInstallId) },
            nowEpochSecondsProvider = { nowSec },
        )

        val handle = (offlineCoordinator.presentPlacement("onboarding") as ScreenOperationResult.Success).value
        assertEquals("paywall_a", handle.screenId)
        assertEquals("v_a", handle.variantId)
        assertTrue(handle.pack.fromCache)
        assertFalse(handle.isOfflineFallback)
        assertEquals(1, manifestReqs.get())
        assertEquals(1, packAReqs.get())
        assertEquals(0, packBReqs.get())
        handle.dismiss()
    }

    @Test
    fun `two PresentationCoordinator instances sharing a namespace enforce single lock and atomic frequency cap`() = runBlocking {
        val nowSecLong = System.currentTimeMillis() / 1000L
        val nowSec = nowSecLong.toDouble()
        val (artifact, gz) = ScreenTestFixtures.buildArtifact("en-US", """{"shared":true}""".toByteArray(Charsets.UTF_8))
        val manifest = singleVariantManifest(
            artifact = artifact,
            frequencyCapJson = """{"maxImpressions":1,"windowSeconds":3600}""",
        )
        serveManifestAndPack(manifest, artifact, gz, nowSecLong)

        val repo1 = ScreenRepository(
            noBackupFilesDir = tempDir,
            apiKey = ScreenTestFixtures.API_KEY,
            appId = ScreenTestFixtures.APP_ID,
            baseUrl = baseUrl(),
            keyring = signer.keyring,
            allowInsecureLocalhost = true,
            nowEpochSecondsProvider = { nowSec },
            backgroundScope = scope,
        )
        val repo2 = ScreenRepository(
            noBackupFilesDir = tempDir,
            apiKey = ScreenTestFixtures.API_KEY,
            appId = ScreenTestFixtures.APP_ID,
            baseUrl = baseUrl(),
            keyring = signer.keyring,
            allowInsecureLocalhost = true,
            nowEpochSecondsProvider = { nowSec },
            backgroundScope = scope,
        )
        val freq1 = PlacementFrequencyStore(tempDir, ScreenTestFixtures.API_KEY, ScreenEnvironment.PRODUCTION, { nowSec })
        val freq2 = PlacementFrequencyStore(tempDir, ScreenTestFixtures.API_KEY, ScreenEnvironment.PRODUCTION, { nowSec })
        val coord1 = PresentationCoordinator(
            screenRepository = repo1,
            frequencyStore = freq1,
            runtimeSnapshotProvider = { snapshot() },
            nowEpochSecondsProvider = { nowSec },
        )
        val coord2 = PresentationCoordinator(
            screenRepository = repo2,
            frequencyStore = freq2,
            runtimeSnapshotProvider = { snapshot() },
            nowEpochSecondsProvider = { nowSec },
        )

        // Single presentation lock across coordinators for the same namespace.
        val handle1 = (coord1.presentPlacement("onboarding") as ScreenOperationResult.Success).value
        assertEquals(
            ScreenOperationResult.Failure(ScreenError.AlreadyPresented),
            coord2.presentPlacement("onboarding"),
        )

        // Isolated temp directory must NOT collide with coord1's lock or frequency cap.
        val isolatedDir = Files.createTempDirectory(tempDir.toPath(), "isolated-ns").toFile()
        val isolatedRepo = ScreenRepository(
            noBackupFilesDir = isolatedDir,
            apiKey = ScreenTestFixtures.API_KEY,
            appId = ScreenTestFixtures.APP_ID,
            baseUrl = baseUrl(),
            keyring = signer.keyring,
            allowInsecureLocalhost = true,
            nowEpochSecondsProvider = { nowSec },
            backgroundScope = scope,
        )
        val isolatedCoord = PresentationCoordinator(
            screenRepository = isolatedRepo,
            runtimeSnapshotProvider = { snapshot() },
            nowEpochSecondsProvider = { nowSec },
        )
        val isolatedHandle = (isolatedCoord.presentPlacement("onboarding") as ScreenOperationResult.Success).value
        isolatedHandle.dismiss()

        // Commit single impression on coord1 and dismiss; coord2 sees the committed impression immediately.
        assertTrue(handle1.commitFirstVisibleFrame())
        handle1.dismiss()
        assertEquals(
            ScreenOperationResult.Failure(ScreenError.Skipped("frequency_cap_reached")),
            coord2.presentPlacement("onboarding"),
        )

        // Also verify default (omitted) frequencyStore coordinators share lock and frequency state.
        val defaultDir = Files.createTempDirectory(tempDir.toPath(), "default-shared-ns").toFile()
        val defaultRepoA = ScreenRepository(
            noBackupFilesDir = defaultDir,
            apiKey = ScreenTestFixtures.API_KEY,
            appId = ScreenTestFixtures.APP_ID,
            baseUrl = baseUrl(),
            keyring = signer.keyring,
            allowInsecureLocalhost = true,
            nowEpochSecondsProvider = { nowSec },
            backgroundScope = scope,
        )
        val defaultRepoB = ScreenRepository(
            noBackupFilesDir = defaultDir,
            apiKey = ScreenTestFixtures.API_KEY,
            appId = ScreenTestFixtures.APP_ID,
            baseUrl = baseUrl(),
            keyring = signer.keyring,
            allowInsecureLocalhost = true,
            nowEpochSecondsProvider = { nowSec },
            backgroundScope = scope,
        )
        val dCoordA = PresentationCoordinator(
            screenRepository = defaultRepoA,
            runtimeSnapshotProvider = { snapshot() },
            nowEpochSecondsProvider = { nowSec },
        )
        val dCoordB = PresentationCoordinator(
            screenRepository = defaultRepoB,
            runtimeSnapshotProvider = { snapshot() },
            nowEpochSecondsProvider = { nowSec },
        )
        val dHandleA = (dCoordA.presentPlacement("onboarding") as ScreenOperationResult.Success).value
        assertEquals(
            ScreenOperationResult.Failure(ScreenError.AlreadyPresented),
            dCoordB.presentPlacement("onboarding"),
        )
        assertTrue(dHandleA.commitFirstVisibleFrame())
        dHandleA.dismiss()
        assertEquals(
            ScreenOperationResult.Failure(ScreenError.Skipped("frequency_cap_reached")),
            dCoordB.presentPlacement("onboarding"),
        )
    }
}
