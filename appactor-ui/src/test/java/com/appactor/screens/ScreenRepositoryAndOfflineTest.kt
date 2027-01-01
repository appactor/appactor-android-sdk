package com.appactor.screens

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class ScreenRepositoryAndOfflineTest {
    private lateinit var tempDir: File
    private lateinit var server: MockWebServer
    private lateinit var signer: ScreenTestFixtures.TestSigner
    private lateinit var scope: CoroutineScope

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("appactor-screens-repo-test").toFile()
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

    @Test
    fun `manifest detects ETag changes at constant generation, handles 304, rejects expired disk cache, and filters deprecated campaign targets`() = runBlocking {
        val manifestPath = "/v1/public/catalog/${ScreenTestFixtures.pkHash}/screens/production/manifest"
        val nowSec = System.currentTimeMillis() / 1000L
        var clockSec = nowSec.toDouble()

        val legacyPlacements = """[
            {"id":"p1","key":"main","campaigns":[
                {"id":"c_exp","name":"Legacy","priority":1,"targetScreenId":null,"targetExperimentId":"exp-1","salt":"s","splitVersion":1,"variants":[],"targetingRules":{},"frequencyCap":null},
                {"id":"c_empty","name":"Empty","priority":2,"targetScreenId":null,"targetExperimentId":null,"salt":"s","splitVersion":1,"variants":[],"targetingRules":{},"frequencyCap":null},
                {"id":"c_live","name":"Live","priority":3,"targetScreenId":"${ScreenTestFixtures.SCREEN_ROW_ID}","targetExperimentId":null,"salt":"s","splitVersion":1,"variants":[{"id":"v1","name":"Control","screenId":"paywall","screenRowId":"${ScreenTestFixtures.SCREEN_ROW_ID}","revisionId":"${ScreenTestFixtures.REVISION_ID}","buildId":"${ScreenTestFixtures.BUILD_ID}","weightBp":10000,"position":0}],"targetingRules":{},"frequencyCap":null}
            ]}
        ]"""
        val body1 = ScreenTestFixtures.manifestEnvelopeJson(generation = 5, packBaseUrl = baseUrl(), placementsJson = legacyPlacements)
        val body2 = ScreenTestFixtures.manifestEnvelopeJson(generation = 5, packBaseUrl = baseUrl(), placementsJson = "[]")

        val reqCount = AtomicInteger(0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val n = reqCount.incrementAndGet()
                return when (n) {
                    1 -> {
                        val resp = MockResponse().setResponseCode(200).setBody(body1)
                        signer.catalogHeaders(manifestPath, body1, signedAt = nowSec, expiresAt = nowSec + 600L)
                            .forEach { (k, v) -> resp.addHeader(k, v) }
                        resp
                    }
                    2 -> {
                        val resp = MockResponse().setResponseCode(200).setBody(body2)
                        signer.catalogHeaders(manifestPath, body2, signedAt = nowSec, expiresAt = nowSec + 600L)
                            .forEach { (k, v) -> resp.addHeader(k, v) }
                        resp
                    }
                    3 -> {
                        val resp = MockResponse().setResponseCode(304)
                        signer.catalogHeaders(manifestPath, body2, signedAt = nowSec, expiresAt = nowSec + 900L)
                            .forEach { (k, v) -> resp.addHeader(k, v) }
                        resp
                    }
                    else -> MockResponse().setResponseCode(500)
                }
            }
        }

        val repo = ScreenRepository(
            noBackupFilesDir = tempDir,
            apiKey = ScreenTestFixtures.API_KEY,
            appId = ScreenTestFixtures.APP_ID,
            baseUrl = baseUrl(),
            environment = ScreenEnvironment.PRODUCTION,
            keyring = signer.keyring,
            allowInsecureLocalhost = true,
            nowEpochSecondsProvider = { clockSec },
            backgroundScope = scope,
        )

        val r1 = repo.loadManifest() as ScreenOperationResult.Success
        assertTrue(r1.value.changed)
        assertEquals(listOf("c_live"), r1.value.manifest.deliverablePlacements().single().campaigns.map { it.id })

        // Same generation=5, different ETag/bodySha256 => changed=true.
        val r2 = repo.loadManifest(forceRefresh = true) as ScreenOperationResult.Success
        assertTrue(r2.value.changed)
        assertEquals(5, r2.value.manifest.generation)

        // Signed 304 keeps body and extends expiry, changed=false.
        val r3 = repo.loadManifest(forceRefresh = true) as ScreenOperationResult.Success
        assertFalse(r3.value.changed)
        assertEquals(nowSec + 900L, r3.value.expiresAt)

        // Transient 500 does not destroy previously verified unexpired snapshot.
        val r4 = repo.loadManifest(forceRefresh = true)
        assertTrue(r4 is ScreenOperationResult.Failure)
        val stillValid = repo.loadManifest(forceRefresh = false) as ScreenOperationResult.Success
        assertEquals(nowSec + 900L, stillValid.value.expiresAt)

        // Expired disk manifest rejected strictly when now >= expiresAt.
        val namespace = ScreenStorageNamespace(tempDir, ScreenTestFixtures.API_KEY, ScreenEnvironment.PRODUCTION)
        val store = ScreenManifestStore(namespace, ScreenEnvironment.PRODUCTION)
        clockSec = (nowSec + 900L).toDouble()
        assertNull(store.loadValid(clockSec))
        assertEquals(5, (repo.loadManifest() as ScreenOperationResult.Success).value.manifest.generation)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse().setResponseCode(403)
        }
        assertTrue(repo.loadManifest() is ScreenOperationResult.Failure)
    }

    @Test
    fun `blockedRevisionIds blocks cached pack immediately and rejects Tier 2 fallback`() = runBlocking {
        val manifestPath = "/v1/public/catalog/${ScreenTestFixtures.pkHash}/screens/production/manifest"
        val nowSec = System.currentTimeMillis() / 1000L
        val packJson = """{"hello":"world"}""".toByteArray(Charsets.UTF_8)
        val (artifact, gz) = ScreenTestFixtures.buildArtifact("en-US", packJson)

        // Pre-populate CAS with the pack.
        val namespace = ScreenStorageNamespace(tempDir, ScreenTestFixtures.API_KEY, ScreenEnvironment.PRODUCTION)
        assertTrue(ScreenCasStore(namespace).put(artifact.jsonSha256, packJson))

        val bodyBlocked = ScreenTestFixtures.manifestEnvelopeJson(
            generation = 2,
            packBaseUrl = baseUrl(),
            blockedRevisionIds = listOf(ScreenTestFixtures.REVISION_ID),
            entriesJson = """{"paywall":${ScreenTestFixtures.entryJson(artifact)}}""",
        )
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.path == manifestPath) {
                    val resp = MockResponse().setResponseCode(200).setBody(bodyBlocked)
                    signer.catalogHeaders(manifestPath, bodyBlocked, signedAt = nowSec, expiresAt = nowSec + 600L)
                        .forEach { (k, v) -> resp.addHeader(k, v) }
                    return resp
                }
                return MockResponse().setResponseCode(200).addHeader("Content-Encoding", "gzip").setBody(Buffer().write(gz))
            }
        }

        val repo = ScreenRepository(
            noBackupFilesDir = tempDir,
            apiKey = ScreenTestFixtures.API_KEY,
            appId = ScreenTestFixtures.APP_ID,
            baseUrl = baseUrl(),
            environment = ScreenEnvironment.PRODUCTION,
            keyring = signer.keyring,
            allowInsecureLocalhost = true,
            nowEpochSecondsProvider = { nowSec.toDouble() },
            backgroundScope = scope,
        )

        val packResult = repo.loadScreenPack("paywall", listOf("en-US"))
        assertTrue(packResult is ScreenOperationResult.Failure)
        assertEquals(ScreenError.Skipped("revision_blocked"), (packResult as ScreenOperationResult.Failure).error)

        // Tier 2 fallback also respects persisted revocation even if called with empty override set.
        val offlineEnv = signer.offlinePackV2Envelope(
            issuedAt = "2026-12-01T00:00:00.000Z",
            refreshAfter = "2026-12-15T00:00:00.000Z",
            expiresAt = "2027-01-01T00:00:00.000Z",
        )
        repo.registerFallbackScreen("onboarding", offlineEnv)
        val fbResult = repo.resolveFallbackScreen("onboarding", listOf("en-US"))
        assertTrue(fbResult is ScreenOperationResult.Failure)
        assertEquals(ScreenError.Skipped("revision_blocked"), (fbResult as ScreenOperationResult.Failure).error)
    }

    @Test
    fun `coalesces concurrent manifest and pack fetches, drops superseded epoch, and enforces single deadline`() = runBlocking {
        val manifestPath = "/v1/public/catalog/${ScreenTestFixtures.pkHash}/screens/production/manifest"
        val nowSec = System.currentTimeMillis() / 1000L
        val packJson = """{"coalesced":true}""".toByteArray(Charsets.UTF_8)
        val (artifact, gz) = ScreenTestFixtures.buildArtifact("en-US", packJson)
        val body = ScreenTestFixtures.manifestEnvelopeJson(
            generation = 1,
            packBaseUrl = baseUrl(),
            entriesJson = """{"home":${ScreenTestFixtures.entryJson(artifact)}}""",
        )

        val manifestHits = AtomicInteger(0)
        val packHits = AtomicInteger(0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    manifestPath -> {
                        manifestHits.incrementAndGet()
                        val resp = MockResponse().setResponseCode(200).setBody(body)
                            .setBodyDelay(150, TimeUnit.MILLISECONDS)
                        signer.catalogHeaders(manifestPath, body, signedAt = nowSec, expiresAt = nowSec + 600L)
                            .forEach { (k, v) -> resp.addHeader(k, v) }
                        resp
                    }
                    "/${artifact.r2Key}" -> {
                        packHits.incrementAndGet()
                        MockResponse().setResponseCode(200)
                            .addHeader("Content-Encoding", "gzip")
                            .setBody(Buffer().write(gz))
                            .setBodyDelay(250, TimeUnit.MILLISECONDS)
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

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

        val results = (1..3).map {
            async { repo.loadScreenPack("home", listOf("en-US"), timeoutMs = 2_000L) }
        }.awaitAll()
        assertTrue(results.all { it is ScreenOperationResult.Success })
        assertEquals(1, manifestHits.get())
        assertEquals(1, packHits.get())

        // Single total deadline: manifest (150ms) + pack (250ms) = 400ms > 300ms budget => Timeout.
        val tempDir2 = Files.createTempDirectory("appactor-screens-timeout").toFile()
        try {
            val timeoutRepo = ScreenRepository(
                noBackupFilesDir = tempDir2,
                apiKey = ScreenTestFixtures.API_KEY,
                appId = ScreenTestFixtures.APP_ID,
                baseUrl = baseUrl(),
                keyring = signer.keyring,
                allowInsecureLocalhost = true,
                nowEpochSecondsProvider = { nowSec.toDouble() },
                backgroundScope = scope,
            )
            val timedOut = timeoutRepo.loadScreenPack("home", listOf("en-US"), timeoutMs = 300L)
            assertTrue(timedOut is ScreenOperationResult.Failure)
            assertEquals(ScreenError.Timeout, (timedOut as ScreenOperationResult.Failure).error)
        } finally {
            tempDir2.deleteRecursively()
        }

        // Epoch bump drops late response without caching.
        val epoch = AtomicLong(1L)
        val tempDir3 = Files.createTempDirectory("appactor-screens-epoch").toFile()
        try {
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    epoch.set(2L)
                    val resp = MockResponse().setResponseCode(200).setBody(body)
                    signer.catalogHeaders(manifestPath, body, signedAt = nowSec, expiresAt = nowSec + 600L)
                        .forEach { (k, v) -> resp.addHeader(k, v) }
                    return resp
                }
            }
            val epochRepo = ScreenRepository(
                noBackupFilesDir = tempDir3,
                apiKey = ScreenTestFixtures.API_KEY,
                appId = ScreenTestFixtures.APP_ID,
                baseUrl = baseUrl(),
                keyring = signer.keyring,
                allowInsecureLocalhost = true,
                operationEpochProvider = { epoch.get() },
                nowEpochSecondsProvider = { nowSec.toDouble() },
                backgroundScope = scope,
            )
            val dropped = epochRepo.loadManifest()
            assertEquals(ScreenOperationResult.Failure(ScreenError.Skipped("epoch_changed")), dropped)
        } finally {
            tempDir3.deleteRecursively()
        }
    }

    @Test
    fun `offline pack v2 verifier enforces Ed25519 signature, limits, scope, expiry, and host fallback rules`() {
        val validJson = """{"tier":2}""".toByteArray(Charsets.UTF_8)
        val envBytes = signer.offlinePackV2Envelope(languages = mapOf("en-US" to validJson))

        // Before refreshAfter => needsRefresh=false.
        val beforeRefresh = OfflinePackV2Verifier.verify(
            envelopeBytes = envBytes,
            expectedAppId = ScreenTestFixtures.APP_ID,
            expectedEnvironment = ScreenEnvironment.PRODUCTION,
            preferredLocales = listOf("de-AT"),
            keyring = signer.keyring,
            nowEpochSeconds = java.time.Instant.parse("2026-12-10T00:00:00.000Z").epochSecond.toDouble(),
        ) as OfflinePackVerificationResult.Valid
        assertEquals("en-US", beforeRefresh.selectedLanguage)
        assertFalse(beforeRefresh.needsRefresh)
        assertArrayEquals(validJson, beforeRefresh.jsonBytes)

        // At refreshAfter => needsRefresh=true.
        val atRefresh = OfflinePackV2Verifier.verify(
            envelopeBytes = envBytes,
            expectedAppId = ScreenTestFixtures.APP_ID,
            expectedEnvironment = ScreenEnvironment.PRODUCTION,
            keyring = signer.keyring,
            nowEpochSeconds = java.time.Instant.parse("2026-12-15T00:00:00.000Z").epochSecond.toDouble(),
        ) as OfflinePackVerificationResult.Valid
        assertTrue(atRefresh.needsRefresh)

        // Exact expiresAt => EXPIRED (strict <).
        val expired = OfflinePackV2Verifier.verify(
            envelopeBytes = envBytes,
            expectedAppId = ScreenTestFixtures.APP_ID,
            expectedEnvironment = ScreenEnvironment.PRODUCTION,
            keyring = signer.keyring,
            nowEpochSeconds = java.time.Instant.parse("2027-01-01T00:00:00.000Z").epochSecond.toDouble(),
        ) as OfflinePackVerificationResult.Invalid
        assertEquals(OfflinePackFailureReason.EXPIRED, expired.reason)

        // Wrong appId / environment / blocked / tampered / unknown key / >100 KiB.
        assertEquals(
            OfflinePackFailureReason.INVALID_APP_ID,
            (OfflinePackV2Verifier.verify(
                envBytes, "00000000-0000-7000-8000-000000009999", ScreenEnvironment.PRODUCTION,
                keyring = signer.keyring, nowEpochSeconds = java.time.Instant.parse("2026-12-10T00:00:00Z").epochSecond.toDouble(),
            ) as OfflinePackVerificationResult.Invalid).reason,
        )
        assertEquals(
            OfflinePackFailureReason.INVALID_ENVIRONMENT,
            (OfflinePackV2Verifier.verify(
                envBytes, ScreenTestFixtures.APP_ID, ScreenEnvironment.SANDBOX,
                keyring = signer.keyring, nowEpochSeconds = java.time.Instant.parse("2026-12-10T00:00:00Z").epochSecond.toDouble(),
            ) as OfflinePackVerificationResult.Invalid).reason,
        )
        assertEquals(
            OfflinePackFailureReason.REVISION_BLOCKED,
            (OfflinePackV2Verifier.verify(
                envBytes, ScreenTestFixtures.APP_ID, ScreenEnvironment.PRODUCTION,
                blockedRevisionIds = setOf(ScreenTestFixtures.REVISION_ID),
                keyring = signer.keyring, nowEpochSeconds = java.time.Instant.parse("2026-12-10T00:00:00Z").epochSecond.toDouble(),
            ) as OfflinePackVerificationResult.Invalid).reason,
        )
        val tampered = signer.offlinePackV2Envelope(tamperPayloadAfterSign = true)
        assertEquals(
            OfflinePackFailureReason.INVALID_SIGNATURE,
            (OfflinePackV2Verifier.verify(
                tampered, ScreenTestFixtures.APP_ID, ScreenEnvironment.PRODUCTION,
                keyring = signer.keyring, nowEpochSeconds = java.time.Instant.parse("2026-12-10T00:00:00Z").epochSecond.toDouble(),
            ) as OfflinePackVerificationResult.Invalid).reason,
        )
        val unknownKey = signer.offlinePackV2Envelope(keyIdOverride = "deadbeefdeadbeef")
        assertEquals(
            OfflinePackFailureReason.UNKNOWN_KEY,
            (OfflinePackV2Verifier.verify(
                unknownKey, ScreenTestFixtures.APP_ID, ScreenEnvironment.PRODUCTION,
                keyring = signer.keyring, nowEpochSeconds = java.time.Instant.parse("2026-12-10T00:00:00Z").epochSecond.toDouble(),
            ) as OfflinePackVerificationResult.Invalid).reason,
        )
        val oversized = signer.offlinePackV2Envelope(padFieldBytes = 103_000)
        assertEquals(
            OfflinePackFailureReason.TOO_LARGE,
            (OfflinePackV2Verifier.verify(
                oversized, ScreenTestFixtures.APP_ID, ScreenEnvironment.PRODUCTION,
                keyring = signer.keyring, nowEpochSeconds = java.time.Instant.parse("2026-12-10T00:00:00Z").epochSecond.toDouble(),
            ) as OfflinePackVerificationResult.Invalid).reason,
        )

        // Repository fallback registration NEVER overrides targeting rejection, frequency cap, or online no-match.
        val repo = ScreenRepository(
            noBackupFilesDir = tempDir,
            apiKey = ScreenTestFixtures.API_KEY,
            appId = ScreenTestFixtures.APP_ID,
            baseUrl = baseUrl(),
            keyring = signer.keyring,
            nowEpochSecondsProvider = { java.time.Instant.parse("2026-12-10T00:00:00Z").epochSecond.toDouble() },
            backgroundScope = scope,
        )
        repo.registerFallbackScreen("paywall", envBytes)
        for (eligibility in listOf(
            FallbackEligibility.TARGETING_REJECTED,
            FallbackEligibility.FREQUENCY_CAP_REACHED,
            FallbackEligibility.ONLINE_NO_MATCH,
            FallbackEligibility.REVISION_BLOCKED,
        )) {
            assertTrue(repo.resolveFallbackScreen("paywall", listOf("en-US"), onlineDecision = eligibility) is ScreenOperationResult.Failure)
        }
        assertTrue(repo.resolveFallbackScreen("paywall", listOf("en-US"), onlineDecision = FallbackEligibility.UNAVAILABLE) is ScreenOperationResult.Success)
    }

    @Test
    fun `QR preview resolves into isolated preview namespace without mutating production`() = runBlocking {
        val packJson = """{"preview":true}""".toByteArray(Charsets.UTF_8)
        val (artifact, gz) = ScreenTestFixtures.buildArtifact("ar", packJson)
        val nowSec = java.time.Instant.parse("2026-12-31T23:55:00Z").epochSecond
        val previewJson = """{"data":{"schemaVersion":1,"preview":true,"telemetryDisabled":true,"experimentAssignmentDisabled":true,"appId":"${ScreenTestFixtures.APP_ID}","environment":"sandbox","screenKey":"draft_screen","language":"ar","expiresAt":"2027-01-01T00:00:00.000Z","packBaseUrl":"${baseUrl()}","entry":${ScreenTestFixtures.entryJson(artifact)}},"requestId":"prev_1"}"""

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.path?.startsWith("/v1/screens/preview") == true) {
                    val nonce = request.getHeader("X-AppActor-Nonce")!!
                    val resp = MockResponse().setResponseCode(200).setBody(previewJson)
                    signer.previewHeaders(nonce, request.path!!, previewJson, timestamp = nowSec)
                        .forEach { (k, v) -> resp.addHeader(k, v) }
                    return resp
                }
                if (request.path == "/${artifact.r2Key}") {
                    return MockResponse().setResponseCode(200).addHeader("Content-Encoding", "gzip").setBody(Buffer().write(gz))
                }
                return MockResponse().setResponseCode(404)
            }
        }

        val repo = ScreenRepository(
            noBackupFilesDir = tempDir,
            apiKey = ScreenTestFixtures.API_KEY,
            appId = ScreenTestFixtures.APP_ID,
            baseUrl = baseUrl(),
            environment = ScreenEnvironment.PRODUCTION,
            keyring = signer.keyring,
            allowInsecureLocalhost = true,
            nowEpochSecondsProvider = { nowSec.toDouble() },
            backgroundScope = scope,
        )

        val resolved = repo.resolvePreview("spt1.abc.def") as ScreenOperationResult.Success
        assertEquals(ScreenTextDirection.RTL, resolved.value.direction)
        assertArrayEquals(packJson, resolved.value.jsonBytes)
        assertEquals(1, repo.previewCasStats().entryCount)
        assertEquals(0, repo.casStats().entryCount)
        val prodManifestFile = ScreenStorageNamespace(tempDir, ScreenTestFixtures.API_KEY, ScreenEnvironment.PRODUCTION).manifestFile
        assertFalse(prodManifestFile.exists())
    }

    @Test
    fun `QR preview allows null or blank appId and rejects mismatch when explicit appId is configured`() = runBlocking {
        val packJson = """{"preview":true}""".toByteArray(Charsets.UTF_8)
        val (artifact, gz) = ScreenTestFixtures.buildArtifact("en", packJson)
        val nowSec = java.time.Instant.parse("2026-12-31T23:55:00Z").epochSecond
        val previewJson = """{"data":{"schemaVersion":1,"preview":true,"telemetryDisabled":true,"experimentAssignmentDisabled":true,"appId":"${ScreenTestFixtures.APP_ID}","environment":"sandbox","screenKey":"draft_screen","language":"en","expiresAt":"2027-01-01T00:00:00.000Z","packBaseUrl":"${baseUrl()}","entry":${ScreenTestFixtures.entryJson(artifact)}},"requestId":"prev_2"}"""

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.path?.startsWith("/v1/screens/preview") == true) {
                    val nonce = request.getHeader("X-AppActor-Nonce")!!
                    val resp = MockResponse().setResponseCode(200).setBody(previewJson)
                    signer.previewHeaders(nonce, request.path!!, previewJson, timestamp = nowSec)
                        .forEach { (k, v) -> resp.addHeader(k, v) }
                    return resp
                }
                if (request.path == "/${artifact.r2Key}") {
                    return MockResponse().setResponseCode(200).addHeader("Content-Encoding", "gzip").setBody(Buffer().write(gz))
                }
                return MockResponse().setResponseCode(404)
            }
        }

        val nullAppIdRepo = ScreenRepository(
            noBackupFilesDir = tempDir,
            apiKey = ScreenTestFixtures.API_KEY,
            appId = null,
            baseUrl = baseUrl(),
            environment = ScreenEnvironment.PRODUCTION,
            keyring = signer.keyring,
            allowInsecureLocalhost = true,
            nowEpochSecondsProvider = { nowSec.toDouble() },
            backgroundScope = scope,
        )
        assertTrue(nullAppIdRepo.resolvePreview("spt1.null.ok") is ScreenOperationResult.Success)
        // Offline fallback verification still strictly requires a configured appId.
        nullAppIdRepo.registerFallbackScreen("paywall", byteArrayOf(1, 2, 3))
        val fbMissingAppId = nullAppIdRepo.resolveFallbackScreen("paywall", listOf("en"))
        assertTrue(fbMissingAppId is ScreenOperationResult.Failure)
        assertTrue((fbMissingAppId as ScreenOperationResult.Failure).error is ScreenError.Failed)

        val blankAppIdRepo = ScreenRepository(
            noBackupFilesDir = tempDir,
            apiKey = ScreenTestFixtures.API_KEY,
            appId = "   ",
            baseUrl = baseUrl(),
            environment = ScreenEnvironment.PRODUCTION,
            keyring = signer.keyring,
            allowInsecureLocalhost = true,
            nowEpochSecondsProvider = { nowSec.toDouble() },
            backgroundScope = scope,
        )
        assertTrue(blankAppIdRepo.resolvePreview("spt1.blank.ok") is ScreenOperationResult.Success)

        val mismatchRepo = ScreenRepository(
            noBackupFilesDir = tempDir,
            apiKey = ScreenTestFixtures.API_KEY,
            appId = "00000000-0000-7000-8000-999999999999",
            baseUrl = baseUrl(),
            environment = ScreenEnvironment.PRODUCTION,
            keyring = signer.keyring,
            allowInsecureLocalhost = true,
            nowEpochSecondsProvider = { nowSec.toDouble() },
            backgroundScope = scope,
        )
        val mismatch = mismatchRepo.resolvePreview("spt1.mismatch.fail")
        assertTrue(mismatch is ScreenOperationResult.Failure)
        assertEquals(
            ScreenError.Failed("Preview response appId mismatch"),
            (mismatch as ScreenOperationResult.Failure).error,
        )
    }

    @Test
    fun `gen 11 pack failure keeps gen 10 complete fallback intact while enforcing gen 11 blockedRevisionIds immediately`() = runBlocking {
        val manifestPath = "/v1/public/catalog/${ScreenTestFixtures.pkHash}/screens/production/manifest"
        val nowSec = System.currentTimeMillis() / 1000L

        val rev10Id = "00000000-0000-7000-8000-000000000010"
        val rev11Id = "00000000-0000-7000-8000-000000000011"
        val revBlockedId = "00000000-0000-7000-8000-000000000099"

        val pack10Json = """{"gen":10}""".toByteArray(Charsets.UTF_8)
        val pack11Json = """{"gen":11}""".toByteArray(Charsets.UTF_8)
        val (art10, gz10) = ScreenTestFixtures.buildArtifact("en-US", pack10Json)
        val (art11, _) = ScreenTestFixtures.buildArtifact("en-US", pack11Json)

        val manifest10 = ScreenTestFixtures.manifestEnvelopeJson(
            generation = 10,
            packBaseUrl = baseUrl(),
            entriesJson = """{"paywall":${ScreenTestFixtures.entryJson(art10, revisionId = rev10Id)}}""",
        )
        val manifest11 = ScreenTestFixtures.manifestEnvelopeJson(
            generation = 11,
            packBaseUrl = baseUrl(),
            blockedRevisionIds = listOf(revBlockedId),
            entriesJson = """{"paywall":${ScreenTestFixtures.entryJson(art11, revisionId = rev11Id)}}""",
        )
        val manifest12 = ScreenTestFixtures.manifestEnvelopeJson(
            generation = 12,
            packBaseUrl = baseUrl(),
            blockedRevisionIds = listOf(revBlockedId, rev10Id),
            entriesJson = """{"paywall":${ScreenTestFixtures.entryJson(art11, revisionId = rev11Id)}}""",
        )

        val phase = AtomicInteger(10)
        val pack11BadSha = java.util.concurrent.atomic.AtomicBoolean(false)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                manifestPath -> {
                    val body = when (phase.get()) {
                        10 -> manifest10
                        11 -> manifest11
                        else -> manifest12
                    }
                    val resp = MockResponse().setResponseCode(200).setBody(body)
                    signer.catalogHeaders(manifestPath, body, signedAt = nowSec, expiresAt = nowSec + 600L)
                        .forEach { (k, v) -> resp.addHeader(k, v) }
                    resp
                }
                "/${art10.r2Key}" -> MockResponse().setResponseCode(200)
                    .addHeader("Content-Encoding", "gzip")
                    .setBody(Buffer().write(gz10))
                "/${art11.r2Key}" -> if (pack11BadSha.get()) {
                    MockResponse().setResponseCode(200)
                        .addHeader("Content-Encoding", "gzip")
                        .setBody(Buffer().write(ScreenTestFixtures.gzip("""{"corrupt":true}""".toByteArray(Charsets.UTF_8))))
                } else {
                    MockResponse().setResponseCode(404)
                }
                else -> MockResponse().setResponseCode(404)
            }
        }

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

        // Gen 10 complete: verified manifest + verified pack in CAS.
        val g10Pack = repo.loadScreenPack("paywall", listOf("en-US")) as ScreenOperationResult.Success
        assertArrayEquals(pack10Json, g10Pack.value.jsonBytes)

        // Gen 11 manifest verifies, adds revBlockedId, but pack returns 404.
        phase.set(11)
        val g11Manifest = repo.loadManifest(forceRefresh = true) as ScreenOperationResult.Success
        assertEquals(11, g11Manifest.value.manifest.generation)

        val fallbackAfter404 = repo.loadScreenPack("paywall", listOf("en-US")) as ScreenOperationResult.Success
        assertArrayEquals(pack10Json, fallbackAfter404.value.jsonBytes)
        assertTrue(fallbackAfter404.value.fromCache)

        // Same behavior on bad SHA-256 pack response.
        pack11BadSha.set(true)
        val fallbackAfterBadSha = repo.loadScreenPack("paywall", listOf("en-US")) as ScreenOperationResult.Success
        assertArrayEquals(pack10Json, fallbackAfterBadSha.value.jsonBytes)

        // Disk & memory active manifest stayed on complete gen 10.
        val activeManifest = repo.loadManifest(forceRefresh = false) as ScreenOperationResult.Success
        assertEquals(10, activeManifest.value.manifest.generation)
        val namespace = ScreenStorageNamespace(tempDir, ScreenTestFixtures.API_KEY, ScreenEnvironment.PRODUCTION)
        val store = ScreenManifestStore(namespace, ScreenEnvironment.PRODUCTION)
        assertEquals(10, store.loadValid(nowSec.toDouble())?.manifest?.generation)

        // Revocation from gen 11 took effect immediately on disk & Tier 2 fallback.
        assertTrue(revBlockedId in repo.knownBlockedRevisionIds())
        val blockedEnv = signer.offlinePackV2Envelope(revisionId = revBlockedId)
        repo.registerFallbackScreen("blocked_slot", blockedEnv)
        assertEquals(
            ScreenOperationResult.Failure(ScreenError.Skipped("revision_blocked")),
            repo.resolveFallbackScreen("blocked_slot", listOf("en-US")),
        )

        // If gen 12 revokes gen 10's own revision while gen 11/12 pack still fails, gen 10 MUST be blocked too.
        phase.set(12)
        pack11BadSha.set(false)
        repo.loadManifest(forceRefresh = true)
        assertEquals(
            ScreenOperationResult.Failure(ScreenError.Skipped("revision_blocked")),
            repo.loadScreenPack("paywall", listOf("en-US")),
        )
    }

    @Test
    fun `single-language Turkish-only offline pack falls back to sourceLanguage tr on de-DE device`() {
        val trJson = """{"lang":"tr"}""".toByteArray(Charsets.UTF_8)
        val envBytes = signer.offlinePackV2Envelope(languages = mapOf("tr" to trJson))
        val verified = OfflinePackV2Verifier.verify(
            envelopeBytes = envBytes,
            expectedAppId = ScreenTestFixtures.APP_ID,
            expectedEnvironment = ScreenEnvironment.PRODUCTION,
            preferredLocales = listOf("de-DE"),
            keyring = signer.keyring,
            nowEpochSeconds = java.time.Instant.parse("2026-12-10T00:00:00.000Z").epochSecond.toDouble(),
        ) as OfflinePackVerificationResult.Valid
        assertEquals("tr", verified.selectedLanguage)
        assertEquals(ScreenTextDirection.LTR, verified.direction)
        assertArrayEquals(trJson, verified.jsonBytes)
    }

    @Test
    fun `atomicWriteBytes throws IOException on rename failure without corrupting target or leaking temp files`() = runBlocking {
        // Non-empty directory forces renameTo() to fail reliably on POSIX filesystems.
        val targetDir = File(tempDir, "rename-blocked-target")
        assertTrue(targetDir.mkdirs())
        val sentinel = File(targetDir, "keep.txt")
        sentinel.writeText("intact")

        var caught: java.io.IOException? = null
        try {
            ScreenStorageNamespace.atomicWriteBytes(targetDir, "new-bytes".toByteArray(Charsets.UTF_8))
        } catch (io: java.io.IOException) {
            caught = io
        }
        assertTrue(caught != null)
        assertEquals("intact", sentinel.readText())
        assertEquals(emptyList<String>(), tempDir.listFiles { f -> f.name.endsWith(".tmp") }?.map { it.name }.orEmpty())

        // Manifest persistence failure propagates cleanly without mutating memoryManifest.
        val manifestPath = "/v1/public/catalog/${ScreenTestFixtures.pkHash}/screens/production/manifest"
        val nowSec = System.currentTimeMillis() / 1000L
        val body = ScreenTestFixtures.manifestEnvelopeJson(generation = 7, packBaseUrl = baseUrl())
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val resp = MockResponse().setResponseCode(200).setBody(body)
                signer.catalogHeaders(manifestPath, body, signedAt = nowSec, expiresAt = nowSec + 600L)
                    .forEach { (k, v) -> resp.addHeader(k, v) }
                return resp
            }
        }
        val failingRoot = File(tempDir, "persist-fail")
        val ns = ScreenStorageNamespace(failingRoot, ScreenTestFixtures.API_KEY, ScreenEnvironment.PRODUCTION)
        assertTrue(ns.manifestFile.mkdirs())
        File(ns.manifestFile, "block-rename").writeText("keep")

        val repo = ScreenRepository(
            noBackupFilesDir = failingRoot,
            apiKey = ScreenTestFixtures.API_KEY,
            appId = ScreenTestFixtures.APP_ID,
            baseUrl = baseUrl(),
            keyring = signer.keyring,
            allowInsecureLocalhost = true,
            nowEpochSecondsProvider = { nowSec.toDouble() },
            backgroundScope = scope,
        )
        val failResult = repo.loadManifest(forceRefresh = true)
        assertTrue(failResult is ScreenOperationResult.Failure)
        assertTrue((failResult as ScreenOperationResult.Failure).error is ScreenError.Failed)
        // memoryManifest was not populated on failed disk persist.
        assertEquals(emptyList<String>(), ns.rootDir.listFiles { f -> f.name.endsWith(".tmp") }?.map { it.name }.orEmpty())
    }

    @Test
    fun `multi-entry partial failure keeps gen 10 active when gen 11 A succeeds and B returns 404`() = runBlocking {
        val manifestPath = "/v1/public/catalog/${ScreenTestFixtures.pkHash}/screens/production/manifest"
        val nowSec = System.currentTimeMillis() / 1000L

        val packAJson = """{"screen":"A","gen":10}""".toByteArray(Charsets.UTF_8)
        val packB10Json = """{"screen":"B","gen":10}""".toByteArray(Charsets.UTF_8)
        val packB11Json = """{"screen":"B","gen":11}""".toByteArray(Charsets.UTF_8)
        val (artA, gzA) = ScreenTestFixtures.buildArtifact("en-US", packAJson)
        val (artB10, gzB10) = ScreenTestFixtures.buildArtifact("en-US", packB10Json)
        val (artB11, gzB11) = ScreenTestFixtures.buildArtifact("en-US", packB11Json)

        val rev10A = "00000000-0000-7000-8000-00000000010a"
        val rev10B = "00000000-0000-7000-8000-00000000010b"
        val rev11B = "00000000-0000-7000-8000-00000000011b"

        val manifest10 = ScreenTestFixtures.manifestEnvelopeJson(
            generation = 10,
            packBaseUrl = baseUrl(),
            entriesJson = """{"screenA":${ScreenTestFixtures.entryJson(artA, revisionId = rev10A)},"screenB":${ScreenTestFixtures.entryJson(artB10, revisionId = rev10B)}}""",
        )
        val manifest11 = ScreenTestFixtures.manifestEnvelopeJson(
            generation = 11,
            packBaseUrl = baseUrl(),
            entriesJson = """{"screenA":${ScreenTestFixtures.entryJson(artA, revisionId = rev10A)},"screenB":${ScreenTestFixtures.entryJson(artB11, revisionId = rev11B)}}""",
        )

        val phase = AtomicInteger(10)
        val b11Available = AtomicBoolean(false)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                manifestPath -> {
                    val body = if (phase.get() == 10) manifest10 else manifest11
                    val resp = MockResponse().setResponseCode(200).setBody(body)
                    signer.catalogHeaders(manifestPath, body, signedAt = nowSec, expiresAt = nowSec + 600L)
                        .forEach { (k, v) -> resp.addHeader(k, v) }
                    resp
                }
                "/${artA.r2Key}" -> MockResponse().setResponseCode(200).addHeader("Content-Encoding", "gzip").setBody(Buffer().write(gzA))
                "/${artB10.r2Key}" -> MockResponse().setResponseCode(200).addHeader("Content-Encoding", "gzip").setBody(Buffer().write(gzB10))
                "/${artB11.r2Key}" -> if (b11Available.get()) {
                    MockResponse().setResponseCode(200).addHeader("Content-Encoding", "gzip").setBody(Buffer().write(gzB11))
                } else {
                    MockResponse().setResponseCode(404)
                }
                else -> MockResponse().setResponseCode(404)
            }
        }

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

        assertArrayEquals(packAJson, (repo.loadScreenPack("screenA", listOf("en-US")) as ScreenOperationResult.Success).value.jsonBytes)
        assertArrayEquals(packB10Json, (repo.loadScreenPack("screenB", listOf("en-US")) as ScreenOperationResult.Success).value.jsonBytes)

        phase.set(11)
        val staged = repo.loadManifest(forceRefresh = true) as ScreenOperationResult.Success
        assertEquals(11, staged.value.manifest.generation)

        // Loading unchanged cached screenA MUST NOT promote gen 11 while screenB is missing.
        val loadA = repo.loadScreenPack("screenA", listOf("en-US")) as ScreenOperationResult.Success
        assertArrayEquals(packAJson, loadA.value.jsonBytes)
        val namespace = ScreenStorageNamespace(tempDir, ScreenTestFixtures.API_KEY, ScreenEnvironment.PRODUCTION)
        val store = ScreenManifestStore(namespace, ScreenEnvironment.PRODUCTION)
        assertEquals(10, store.loadValid(nowSec.toDouble())?.manifest?.generation)
        assertEquals(10, (repo.loadManifest(forceRefresh = false) as ScreenOperationResult.Success).value.manifest.generation)

        // Loading screenB fails on gen 11 (404) and recovers gen 10's verified pack B.
        val loadBFallback = repo.loadScreenPack("screenB", listOf("en-US")) as ScreenOperationResult.Success
        assertArrayEquals(packB10Json, loadBFallback.value.jsonBytes)
        assertTrue(loadBFallback.value.fromCache)
        assertEquals(10, store.loadValid(nowSec.toDouble())?.manifest?.generation)

        // Once gen 11 pack B becomes available and verifies, both entries are complete so gen 11 promotes atomically.
        b11Available.set(true)
        val loadB11 = repo.loadScreenPack("screenB", listOf("en-US")) as ScreenOperationResult.Success
        assertArrayEquals(packB11Json, loadB11.value.jsonBytes)
        assertFalse(loadB11.value.fromCache)
        assertEquals(11, store.loadValid(nowSec.toDouble())?.manifest?.generation)
    }

    @Test
    fun `expired previous manifest is never served on fallback`() = runBlocking {
        val manifestPath = "/v1/public/catalog/${ScreenTestFixtures.pkHash}/screens/production/manifest"
        val nowSec = System.currentTimeMillis() / 1000L
        var clockSec = nowSec.toDouble()

        val pack10Json = """{"gen":10}""".toByteArray(Charsets.UTF_8)
        val pack11Json = """{"gen":11}""".toByteArray(Charsets.UTF_8)
        val (art10, gz10) = ScreenTestFixtures.buildArtifact("en-US", pack10Json)
        val (art11, _) = ScreenTestFixtures.buildArtifact("en-US", pack11Json)

        val manifest10 = ScreenTestFixtures.manifestEnvelopeJson(
            generation = 10,
            packBaseUrl = baseUrl(),
            entriesJson = """{"paywall":${ScreenTestFixtures.entryJson(art10, revisionId = "00000000-0000-7000-8000-000000000210")}}""",
        )
        val manifest11 = ScreenTestFixtures.manifestEnvelopeJson(
            generation = 11,
            packBaseUrl = baseUrl(),
            entriesJson = """{"paywall":${ScreenTestFixtures.entryJson(art11, revisionId = "00000000-0000-7000-8000-000000000211")}}""",
        )

        val phase = AtomicInteger(10)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                manifestPath -> {
                    val body = if (phase.get() == 10) manifest10 else manifest11
                    val signedAt = nowSec
                    val expiresAt = if (phase.get() == 10) nowSec + 120L else nowSec + 600L
                    val resp = MockResponse().setResponseCode(200).setBody(body)
                    signer.catalogHeaders(manifestPath, body, signedAt = signedAt, expiresAt = expiresAt)
                        .forEach { (k, v) -> resp.addHeader(k, v) }
                    resp
                }
                "/${art10.r2Key}" -> MockResponse().setResponseCode(200).addHeader("Content-Encoding", "gzip").setBody(Buffer().write(gz10))
                else -> MockResponse().setResponseCode(404)
            }
        }

        val repo = ScreenRepository(
            noBackupFilesDir = tempDir,
            apiKey = ScreenTestFixtures.API_KEY,
            appId = ScreenTestFixtures.APP_ID,
            baseUrl = baseUrl(),
            keyring = signer.keyring,
            allowInsecureLocalhost = true,
            nowEpochSecondsProvider = { clockSec },
            backgroundScope = scope,
        )

        assertArrayEquals(pack10Json, (repo.loadScreenPack("paywall", listOf("en-US")) as ScreenOperationResult.Success).value.jsonBytes)

        // Stage gen 11 while gen 10 is still valid, then expire gen 10 before loading gen 11's 404 pack.
        phase.set(11)
        assertEquals(11, (repo.loadManifest(forceRefresh = true) as ScreenOperationResult.Success).value.manifest.generation)
        clockSec = (nowSec + 120L).toDouble()

        val expiredFallbackResult = repo.loadScreenPack("paywall", listOf("en-US"))
        assertTrue(expiredFallbackResult is ScreenOperationResult.Failure)
        assertTrue((expiredFallbackResult as ScreenOperationResult.Failure).error is ScreenError.Failed)
    }

    @Test
    fun `locale-specific and corrupt CAS completeness blocks promotion on tr device until verified tr pack downloads`() = runBlocking {
        val manifestPath = "/v1/public/catalog/${ScreenTestFixtures.pkHash}/screens/production/manifest"
        val nowSec = System.currentTimeMillis() / 1000L

        val pack10Tr = """{"gen":10,"lang":"tr"}""".toByteArray(Charsets.UTF_8)
        val pack11En = """{"gen":11,"lang":"en-US"}""".toByteArray(Charsets.UTF_8)
        val pack11Tr = """{"gen":11,"lang":"tr"}""".toByteArray(Charsets.UTF_8)
        val (art10Tr, gz10Tr) = ScreenTestFixtures.buildArtifact("tr", pack10Tr)
        val (art11En, _) = ScreenTestFixtures.buildArtifact("en-US", pack11En)
        val (art11Tr, gz11Tr) = ScreenTestFixtures.buildArtifact("tr", pack11Tr)

        val manifest10 = ScreenTestFixtures.manifestEnvelopeJson(
            generation = 10,
            packBaseUrl = baseUrl(),
            entriesJson = """{"paywall":${ScreenTestFixtures.entryJson(art10Tr, revisionId = "00000000-0000-7000-8000-000000000310")}}""",
        )
        val manifest11 = ScreenTestFixtures.manifestEnvelopeJson(
            generation = 11,
            packBaseUrl = baseUrl(),
            entriesJson = """{"paywall":${ScreenTestFixtures.entryJson(listOf(art11En, art11Tr), revisionId = "00000000-0000-7000-8000-000000000311")}}""",
        )

        val phase = AtomicInteger(10)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                manifestPath -> {
                    val body = if (phase.get() == 10) manifest10 else manifest11
                    val resp = MockResponse().setResponseCode(200).setBody(body)
                    signer.catalogHeaders(manifestPath, body, signedAt = nowSec, expiresAt = nowSec + 600L)
                        .forEach { (k, v) -> resp.addHeader(k, v) }
                    resp
                }
                "/${art10Tr.r2Key}" -> MockResponse().setResponseCode(200).addHeader("Content-Encoding", "gzip").setBody(Buffer().write(gz10Tr))
                "/${art11Tr.r2Key}" -> MockResponse().setResponseCode(200).addHeader("Content-Encoding", "gzip").setBody(Buffer().write(gz11Tr))
                else -> MockResponse().setResponseCode(404)
            }
        }

        val namespace = ScreenStorageNamespace(tempDir, ScreenTestFixtures.API_KEY, ScreenEnvironment.PRODUCTION)
        val cas = ScreenCasStore(namespace)
        val store = ScreenManifestStore(namespace, ScreenEnvironment.PRODUCTION)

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

        assertArrayEquals(pack10Tr, (repo.loadScreenPack("paywall", listOf("tr")) as ScreenOperationResult.Success).value.jsonBytes)

        // Gen 11 has verified en-US cached, plus a corrupt tr CAS file on disk (exists, wrong SHA-256).
        assertTrue(cas.put(art11En.jsonSha256, pack11En))
        val trCasFile = namespace.packFile(art11Tr.jsonSha256)
        trCasFile.parentFile?.mkdirs()
        trCasFile.writeBytes("""{"corrupt":true}""".toByteArray(Charsets.UTF_8))

        phase.set(11)
        val staged = repo.loadManifest(forceRefresh = true, verifyEntryPacks = false, preferredLocales = listOf("tr")) as ScreenOperationResult.Success
        assertEquals(11, staged.value.manifest.generation)
        // Corrupt tr CAS file was evicted and gen 10 stayed active despite cached en-US.
        assertFalse(trCasFile.exists())
        assertEquals(10, store.loadValid(nowSec.toDouble())?.manifest?.generation)

        // Now verifyEntryPacks = true fetches valid tr pack and promotes gen 11 atomically.
        val promoted = repo.loadManifest(forceRefresh = true, verifyEntryPacks = true, preferredLocales = listOf("tr")) as ScreenOperationResult.Success
        assertEquals(11, promoted.value.manifest.generation)
        assertArrayEquals(pack11Tr, cas.get(art11Tr.jsonSha256))
        assertEquals(11, store.loadValid(nowSec.toDouble())?.manifest?.generation)
    }

    @Test
    fun `revocation monotonic ordering blocks slow gen 11 and older signedAt from overwriting gen 12`() = runBlocking {
        val manifestPath = "/v1/public/catalog/${ScreenTestFixtures.pkHash}/screens/production/manifest"
        val nowSec = System.currentTimeMillis() / 1000L

        val pack10Json = """{"gen":10}""".toByteArray(Charsets.UTF_8)
        val pack11Json = """{"gen":11}""".toByteArray(Charsets.UTF_8)
        val (art10, gz10) = ScreenTestFixtures.buildArtifact("en-US", pack10Json)
        val (art11, gz11) = ScreenTestFixtures.buildArtifact("en-US", pack11Json)

        val rev11Blocked = "00000000-0000-7000-8000-000000000411"
        val rev12Blocked = "00000000-0000-7000-8000-000000000412"
        val revStaleBlocked = "00000000-0000-7000-8000-000000000499"

        val manifest10 = ScreenTestFixtures.manifestEnvelopeJson(
            generation = 10,
            packBaseUrl = baseUrl(),
            entriesJson = """{"paywall":${ScreenTestFixtures.entryJson(art10, revisionId = "00000000-0000-7000-8000-000000000410")}}""",
        )
        val manifest11 = ScreenTestFixtures.manifestEnvelopeJson(
            generation = 11,
            packBaseUrl = baseUrl(),
            blockedRevisionIds = listOf(rev11Blocked),
            entriesJson = """{"paywall":${ScreenTestFixtures.entryJson(art11, revisionId = "00000000-0000-7000-8000-000000000421")}}""",
        )
        val manifest12 = ScreenTestFixtures.manifestEnvelopeJson(
            generation = 12,
            packBaseUrl = baseUrl(),
            blockedRevisionIds = listOf(rev11Blocked, rev12Blocked),
            entriesJson = "{}",
        )
        val manifestStale = ScreenTestFixtures.manifestEnvelopeJson(
            generation = 9,
            packBaseUrl = baseUrl(),
            blockedRevisionIds = listOf(revStaleBlocked),
            entriesJson = "{}",
        )

        val phase = AtomicInteger(10)
        val pack11Started = CountDownLatch(1)
        val releasePack11 = CountDownLatch(1)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                manifestPath -> {
                    val (body, signedAt) = when (phase.get()) {
                        10 -> manifest10 to (nowSec - 30L)
                        11 -> manifest11 to (nowSec - 20L)
                        12 -> manifest12 to (nowSec - 10L)
                        else -> manifestStale to (nowSec - 15L)
                    }
                    val resp = MockResponse().setResponseCode(200).setBody(body)
                    signer.catalogHeaders(manifestPath, body, signedAt = signedAt, expiresAt = signedAt + 600L)
                        .forEach { (k, v) -> resp.addHeader(k, v) }
                    resp
                }
                "/${art10.r2Key}" -> MockResponse().setResponseCode(200).addHeader("Content-Encoding", "gzip").setBody(Buffer().write(gz10))
                "/${art11.r2Key}" -> {
                    pack11Started.countDown()
                    releasePack11.await(5, TimeUnit.SECONDS)
                    MockResponse().setResponseCode(200).addHeader("Content-Encoding", "gzip").setBody(Buffer().write(gz11))
                }
                else -> MockResponse().setResponseCode(404)
            }
        }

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

        assertArrayEquals(pack10Json, (repo.loadScreenPack("paywall", listOf("en-US")) as ScreenOperationResult.Success).value.jsonBytes)

        // Start slow gen 11 fetch with verifyEntryPacks = true.
        phase.set(11)
        val gen11Deferred = async(Dispatchers.IO) {
            repo.loadManifest(forceRefresh = true, verifyEntryPacks = true, preferredLocales = listOf("en-US"))
        }
        assertTrue(pack11Started.await(5, TimeUnit.SECONDS))

        // Newer gen 12 arrives and promotes while gen 11's pack verification is still paused.
        phase.set(12)
        val gen12Result = repo.loadManifest(forceRefresh = true) as ScreenOperationResult.Success
        assertEquals(12, gen12Result.value.manifest.generation)

        // Finish gen 11's slow pack download; promotion MUST be rejected without overwriting gen 12 or its blocklist.
        releasePack11.countDown()
        val gen11Result = gen11Deferred.await()
        assertEquals(ScreenOperationResult.Failure(ScreenError.Skipped("manifest_superseded")), gen11Result)

        val namespace = ScreenStorageNamespace(tempDir, ScreenTestFixtures.API_KEY, ScreenEnvironment.PRODUCTION)
        val store = ScreenManifestStore(namespace, ScreenEnvironment.PRODUCTION)
        assertEquals(12, store.loadValid(nowSec.toDouble())?.manifest?.generation)
        assertEquals(12, (repo.loadManifest(forceRefresh = false) as ScreenOperationResult.Success).value.manifest.generation)
        assertTrue(rev11Blocked in store.loadBlockedRevisionIds())
        assertTrue(rev12Blocked in store.loadBlockedRevisionIds())
        assertTrue(rev12Blocked in repo.knownBlockedRevisionIds())

        // Older signedAt response MUST be discarded without touching blocked-revisions.json or memoryBlockedRevisions.
        phase.set(9)
        val staleResult = repo.loadManifest(forceRefresh = true)
        assertEquals(ScreenOperationResult.Failure(ScreenError.Skipped("manifest_superseded")), staleResult)
        assertFalse(revStaleBlocked in store.loadBlockedRevisionIds())
        assertFalse(revStaleBlocked in repo.knownBlockedRevisionIds())
    }

    @Test
    fun `304 with verifyEntryPacks fetches missing CAS pack and background refresh verifies and promotes automatically`() = runBlocking {
        val manifestPath = "/v1/public/catalog/${ScreenTestFixtures.pkHash}/screens/production/manifest"
        val nowSec = System.currentTimeMillis() / 1000L
        var clockSec = nowSec.toDouble()

        val pack10Json = """{"gen":10}""".toByteArray(Charsets.UTF_8)
        val pack11AJson = """{"gen":11,"screen":"A"}""".toByteArray(Charsets.UTF_8)
        val pack11BJson = """{"gen":11,"screen":"B"}""".toByteArray(Charsets.UTF_8)
        val (art10, gz10) = ScreenTestFixtures.buildArtifact("en-US", pack10Json)
        val (art11A, gz11A) = ScreenTestFixtures.buildArtifact("en-US", pack11AJson)
        val (art11B, gz11B) = ScreenTestFixtures.buildArtifact("en-US", pack11BJson)

        val manifest10 = ScreenTestFixtures.manifestEnvelopeJson(
            generation = 10,
            packBaseUrl = baseUrl(),
            entriesJson = """{"paywall":${ScreenTestFixtures.entryJson(art10, revisionId = "00000000-0000-7000-8000-000000000510")}}""",
        )
        val manifest11 = ScreenTestFixtures.manifestEnvelopeJson(
            generation = 11,
            packBaseUrl = baseUrl(),
            entriesJson = """{"paywall":${ScreenTestFixtures.entryJson(art11A, revisionId = "00000000-0000-7000-8000-000000000511")},"onboarding":${ScreenTestFixtures.entryJson(art11B, revisionId = "00000000-0000-7000-8000-000000000512")}}""",
        )

        val phase = AtomicInteger(10)
        val pack10Hits = AtomicInteger(0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                manifestPath -> when (phase.get()) {
                    10 -> {
                        val resp = MockResponse().setResponseCode(200).setBody(manifest10)
                        signer.catalogHeaders(manifestPath, manifest10, signedAt = nowSec, expiresAt = nowSec + 600L)
                            .forEach { (k, v) -> resp.addHeader(k, v) }
                        resp
                    }
                    304 -> {
                        val resp = MockResponse().setResponseCode(304)
                        signer.catalogHeaders(manifestPath, manifest10, signedAt = nowSec, expiresAt = nowSec + 900L)
                            .forEach { (k, v) -> resp.addHeader(k, v) }
                        resp
                    }
                    else -> {
                        val resp = MockResponse().setResponseCode(200).setBody(manifest11)
                        signer.catalogHeaders(manifestPath, manifest11, signedAt = nowSec, expiresAt = nowSec + 1500L)
                            .forEach { (k, v) -> resp.addHeader(k, v) }
                        resp
                    }
                }
                "/${art10.r2Key}" -> {
                    pack10Hits.incrementAndGet()
                    MockResponse().setResponseCode(200).addHeader("Content-Encoding", "gzip").setBody(Buffer().write(gz10))
                }
                "/${art11A.r2Key}" -> MockResponse().setResponseCode(200).addHeader("Content-Encoding", "gzip").setBody(Buffer().write(gz11A))
                "/${art11B.r2Key}" -> MockResponse().setResponseCode(200).addHeader("Content-Encoding", "gzip").setBody(Buffer().write(gz11B))
                else -> MockResponse().setResponseCode(404)
            }
        }

        val namespace = ScreenStorageNamespace(tempDir, ScreenTestFixtures.API_KEY, ScreenEnvironment.PRODUCTION)
        val cas = ScreenCasStore(namespace)
        val store = ScreenManifestStore(namespace, ScreenEnvironment.PRODUCTION)

        val repo = ScreenRepository(
            noBackupFilesDir = tempDir,
            apiKey = ScreenTestFixtures.API_KEY,
            appId = ScreenTestFixtures.APP_ID,
            baseUrl = baseUrl(),
            keyring = signer.keyring,
            allowInsecureLocalhost = true,
            nowEpochSecondsProvider = { clockSec },
            backgroundScope = scope,
        )

        assertArrayEquals(pack10Json, (repo.loadScreenPack("paywall", listOf("en-US")) as ScreenOperationResult.Success).value.jsonBytes)
        assertEquals(1, pack10Hits.get())

        // Remove cached pack to simulate missing CAS entry under signed 304 Not Modified.
        cas.remove(art10.jsonSha256)
        assertNull(cas.get(art10.jsonSha256))

        phase.set(304)
        val revalidated = repo.loadManifest(forceRefresh = true, verifyEntryPacks = true, preferredLocales = listOf("en-US")) as ScreenOperationResult.Success
        assertFalse(revalidated.value.changed)
        assertEquals(2, pack10Hits.get())
        assertArrayEquals(pack10Json, cas.get(art10.jsonSha256))
        assertEquals(nowSec + 900L, store.loadValid(clockSec)?.expiresAt)

        // Advance clock into refresh threshold (50s left <= 60s default); background refresh must verify both gen 11 packs and promote automatically.
        phase.set(11)
        clockSec = (nowSec + 850L).toDouble()
        val immediate = repo.loadManifest(forceRefresh = false, preferredLocales = listOf("en-US")) as ScreenOperationResult.Success
        assertEquals(10, immediate.value.manifest.generation)

        var promoted = false
        repeat(120) {
            if (store.loadValid(clockSec)?.manifest?.generation == 11) {
                promoted = true
                return@repeat
            }
            delay(25)
        }
        assertTrue("Expected background refresh to verify packs and promote gen 11", promoted)
        assertArrayEquals(pack11AJson, cas.get(art11A.jsonSha256))
        assertArrayEquals(pack11BJson, cas.get(art11B.jsonSha256))
    }

    @Test
    fun `cold restart with persisted gen 12 rejects older still-valid signed gen 11 response`() = runBlocking {
        val manifestPath = "/v1/public/catalog/${ScreenTestFixtures.pkHash}/screens/production/manifest"
        val nowSec = System.currentTimeMillis() / 1000L
        val rev12Blocked = "00000000-0000-7000-8000-000000000612"
        val rev11Blocked = "00000000-0000-7000-8000-000000000611"

        val manifest12 = ScreenTestFixtures.manifestEnvelopeJson(
            generation = 12,
            packBaseUrl = baseUrl(),
            blockedRevisionIds = listOf(rev12Blocked),
        )
        val manifest11 = ScreenTestFixtures.manifestEnvelopeJson(
            generation = 11,
            packBaseUrl = baseUrl(),
            blockedRevisionIds = listOf(rev11Blocked),
        )

        val phase = AtomicInteger(12)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val (body, signedAt) = if (phase.get() == 12) {
                    manifest12 to (nowSec - 10L)
                } else {
                    manifest11 to (nowSec - 20L)
                }
                val resp = MockResponse().setResponseCode(200).setBody(body)
                signer.catalogHeaders(manifestPath, body, signedAt = signedAt, expiresAt = signedAt + 600L)
                    .forEach { (k, v) -> resp.addHeader(k, v) }
                return resp
            }
        }

        val repo1 = ScreenRepository(
            noBackupFilesDir = tempDir,
            apiKey = ScreenTestFixtures.API_KEY,
            appId = ScreenTestFixtures.APP_ID,
            baseUrl = baseUrl(),
            keyring = signer.keyring,
            allowInsecureLocalhost = true,
            nowEpochSecondsProvider = { nowSec.toDouble() },
            backgroundScope = scope,
        )
        assertEquals(12, (repo1.loadManifest(forceRefresh = true) as ScreenOperationResult.Success).value.manifest.generation)

        // Fresh repository instance simulates cold restart with gen 12 persisted on disk.
        val repo2 = ScreenRepository(
            noBackupFilesDir = tempDir,
            apiKey = ScreenTestFixtures.API_KEY,
            appId = ScreenTestFixtures.APP_ID,
            baseUrl = baseUrl(),
            keyring = signer.keyring,
            allowInsecureLocalhost = true,
            nowEpochSecondsProvider = { nowSec.toDouble() },
            backgroundScope = scope,
        )
        phase.set(11)
        val rejected = repo2.loadManifest(forceRefresh = true)
        assertEquals(ScreenOperationResult.Failure(ScreenError.Skipped("manifest_superseded")), rejected)

        val namespace = ScreenStorageNamespace(tempDir, ScreenTestFixtures.API_KEY, ScreenEnvironment.PRODUCTION)
        val store = ScreenManifestStore(namespace, ScreenEnvironment.PRODUCTION)
        assertEquals(12, store.loadValid(nowSec.toDouble())?.manifest?.generation)
        assertTrue(rev12Blocked in store.loadBlockedRevisionIds())
        assertFalse(rev11Blocked in store.loadBlockedRevisionIds())
        assertFalse(rev11Blocked in repo2.knownBlockedRevisionIds())
    }

    @Test
    fun `two-entry LRU cache protects active gen 10 hashes when staging gen 11 fails`() = runBlocking {
        val manifestPath = "/v1/public/catalog/${ScreenTestFixtures.pkHash}/screens/production/manifest"
        val nowSec = System.currentTimeMillis() / 1000L

        val packA10 = """{"gen":10,"screen":"A"}""".toByteArray(Charsets.UTF_8)
        val packB10 = """{"gen":10,"screen":"B"}""".toByteArray(Charsets.UTF_8)
        val packA11 = """{"gen":11,"screen":"A"}""".toByteArray(Charsets.UTF_8)
        val packB11 = """{"gen":11,"screen":"B"}""".toByteArray(Charsets.UTF_8)
        val (artA10, gzA10) = ScreenTestFixtures.buildArtifact("en-US", packA10)
        val (artB10, gzB10) = ScreenTestFixtures.buildArtifact("en-US", packB10)
        val (artA11, gzA11) = ScreenTestFixtures.buildArtifact("en-US", packA11)
        val (artB11, _) = ScreenTestFixtures.buildArtifact("en-US", packB11)

        val manifest10 = ScreenTestFixtures.manifestEnvelopeJson(
            generation = 10,
            packBaseUrl = baseUrl(),
            entriesJson = """{"screenA":${ScreenTestFixtures.entryJson(artA10, revisionId = "00000000-0000-7000-8000-000000000710")},"screenB":${ScreenTestFixtures.entryJson(artB10, revisionId = "00000000-0000-7000-8000-000000000720")}}""",
        )
        val manifest11 = ScreenTestFixtures.manifestEnvelopeJson(
            generation = 11,
            packBaseUrl = baseUrl(),
            entriesJson = """{"screenA":${ScreenTestFixtures.entryJson(artA11, revisionId = "00000000-0000-7000-8000-000000000711")},"screenB":${ScreenTestFixtures.entryJson(artB11, revisionId = "00000000-0000-7000-8000-000000000721")}}""",
        )

        val phase = AtomicInteger(10)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                manifestPath -> {
                    val body = if (phase.get() == 10) manifest10 else manifest11
                    val resp = MockResponse().setResponseCode(200).setBody(body)
                    signer.catalogHeaders(manifestPath, body, signedAt = nowSec, expiresAt = nowSec + 600L)
                        .forEach { (k, v) -> resp.addHeader(k, v) }
                    resp
                }
                "/${artA10.r2Key}" -> MockResponse().setResponseCode(200).addHeader("Content-Encoding", "gzip").setBody(Buffer().write(gzA10))
                "/${artB10.r2Key}" -> MockResponse().setResponseCode(200).addHeader("Content-Encoding", "gzip").setBody(Buffer().write(gzB10))
                "/${artA11.r2Key}" -> MockResponse().setResponseCode(200).addHeader("Content-Encoding", "gzip").setBody(Buffer().write(gzA11))
                else -> MockResponse().setResponseCode(404)
            }
        }

        val repo = ScreenRepository(
            noBackupFilesDir = tempDir,
            apiKey = ScreenTestFixtures.API_KEY,
            appId = ScreenTestFixtures.APP_ID,
            baseUrl = baseUrl(),
            keyring = signer.keyring,
            allowInsecureLocalhost = true,
            casMaxEntries = 2,
            nowEpochSecondsProvider = { nowSec.toDouble() },
            backgroundScope = scope,
        )

        assertArrayEquals(packA10, (repo.loadScreenPack("screenA", listOf("en-US")) as ScreenOperationResult.Success).value.jsonBytes)
        assertArrayEquals(packB10, (repo.loadScreenPack("screenB", listOf("en-US")) as ScreenOperationResult.Success).value.jsonBytes)

        phase.set(11)
        val gen11Result = repo.loadManifest(forceRefresh = true, verifyEntryPacks = true, preferredLocales = listOf("en-US"))
        assertTrue(gen11Result is ScreenOperationResult.Failure)
        val delivered = repo.loadScreenPack("screenA", listOf("en-US")) as ScreenOperationResult.Success
        assertArrayEquals(packA11, delivered.value.jsonBytes)
        assertFalse(delivered.value.fromCache)

        val namespace = ScreenStorageNamespace(tempDir, ScreenTestFixtures.API_KEY, ScreenEnvironment.PRODUCTION)
        val cas = ScreenCasStore(namespace, maxEntries = 2)
        val store = ScreenManifestStore(namespace, ScreenEnvironment.PRODUCTION)
        assertEquals(10, store.loadValid(nowSec.toDouble())?.manifest?.generation)
        assertArrayEquals(packA10, cas.get(artA10.jsonSha256))
        assertArrayEquals(packB10, cas.get(artB10.jsonSha256))
        assertNull(cas.get(artA11.jsonSha256))
        assertEquals(2, cas.stats().entryCount)
    }

    @Test
    fun `background refresh skips only incompatible packs and promotes healthy screens`() = runBlocking {
        val path = "/v1/public/catalog/${ScreenTestFixtures.pkHash}/screens/production/manifest"
        val (missing, _) = ScreenTestFixtures.buildArtifact("en-US", "missing".toByteArray())
        val (healthy, gzip) = ScreenTestFixtures.buildArtifact("en-US", "{}".toByteArray())
        val entries = """{
            "future":${ScreenTestFixtures.entryJson(missing, minSdkVersion = "999.0.0")},
            "unsupported":${ScreenTestFixtures.entryJson(missing, capabilities = listOf("unknown@1"))},
            "healthy":${ScreenTestFixtures.entryJson(healthy)}
        }"""
        for (generation in 1..2) {
            val body = ScreenTestFixtures.manifestEnvelopeJson(
                generation = generation, packBaseUrl = baseUrl(), entriesJson = if (generation == 1) "{}" else entries,
            )
            val response = MockResponse().setBody(body)
            signer.catalogHeaders(path, body).forEach { (k, v) -> response.addHeader(k, v) }
            server.enqueue(response)
        }
        server.enqueue(MockResponse().setBody(Buffer().write(gzip)))
        val repo = ScreenRepository(
            tempDir, ScreenTestFixtures.API_KEY, baseUrl = baseUrl(), keyring = signer.keyring,
            allowInsecureLocalhost = true, backgroundScope = scope,
        )
        assertTrue(repo.loadManifest() is ScreenOperationResult.Success)
        repo.triggerBackgroundManifestRefresh(listOf("en-US"))
        scope.coroutineContext.job.children.toList().joinAll()

        assertEquals(2, repo.manifestStore.loadForRevalidation()?.manifest?.generation)
        assertArrayEquals("{}".toByteArray(), repo.casStore.get(healthy.jsonSha256))
        assertTrue(repo.loadScreenPack("future", listOf("en-US")) is ScreenOperationResult.Failure)
        assertEquals(3, server.requestCount)
    }

    @Test
    fun `background refresh keeps the cached generation when a compatible pack returns 503`() = runBlocking {
        val path = "/v1/public/catalog/${ScreenTestFixtures.pkHash}/screens/production/manifest"
        val locales = listOf("en-US")
        for (generation in 1..2) {
            val (artifact, gzip) = ScreenTestFixtures.buildArtifact("en-US", """{"gen":$generation}""".toByteArray())
            val body = ScreenTestFixtures.manifestEnvelopeJson(
                generation = generation, packBaseUrl = baseUrl(),
                entriesJson = """{"paywall":${ScreenTestFixtures.entryJson(artifact)}}""",
            )
            val response = MockResponse().setBody(body)
            signer.catalogHeaders(path, body).forEach { (k, v) -> response.addHeader(k, v) }
            server.enqueue(response)
            val pack = if (generation == 1) MockResponse().setBody(Buffer().write(gzip)) else MockResponse().setResponseCode(503)
            server.enqueue(pack)
        }
        val repo = ScreenRepository(
            tempDir, ScreenTestFixtures.API_KEY, baseUrl = baseUrl(), keyring = signer.keyring,
            allowInsecureLocalhost = true, backgroundScope = scope,
        )
        assertTrue(repo.loadScreenPack("paywall", locales) is ScreenOperationResult.Success)
        repo.triggerBackgroundManifestRefresh(locales)
        scope.coroutineContext.job.children.toList().joinAll()

        assertEquals(4, server.requestCount)
        assertEquals(1, repo.currentValidManifest()?.manifest?.generation)
        assertEquals(1, repo.manifestStore.loadForRevalidation()?.manifest?.generation)
        val pack = (repo.loadScreenPack("paywall", locales) as ScreenOperationResult.Success).value
        assertTrue(pack.fromCache)
        assertArrayEquals("""{"gen":1}""".toByteArray(), pack.jsonBytes)
        assertEquals(4, server.requestCount)
    }

    @Test
    fun `background refresh joining in-flight foreground fetch still verifies packs and promotes`() = runBlocking {
        val manifestPath = "/v1/public/catalog/${ScreenTestFixtures.pkHash}/screens/production/manifest"
        val nowSec = System.currentTimeMillis() / 1000L
        var clockSec = nowSec.toDouble()

        val pack10 = """{"gen":10}""".toByteArray(Charsets.UTF_8)
        val pack11 = """{"gen":11}""".toByteArray(Charsets.UTF_8)
        val (art10, gz10) = ScreenTestFixtures.buildArtifact("en-US", pack10)
        val (art11, gz11) = ScreenTestFixtures.buildArtifact("en-US", pack11)

        val manifest10 = ScreenTestFixtures.manifestEnvelopeJson(
            generation = 10,
            packBaseUrl = baseUrl(),
            entriesJson = """{"paywall":${ScreenTestFixtures.entryJson(art10, revisionId = "00000000-0000-7000-8000-000000000810")}}""",
        )
        val manifest11 = ScreenTestFixtures.manifestEnvelopeJson(
            generation = 11,
            packBaseUrl = baseUrl(),
            entriesJson = """{"paywall":${ScreenTestFixtures.entryJson(art11, revisionId = "00000000-0000-7000-8000-000000000811")}}""",
        )

        val phase = AtomicInteger(10)
        val manifest11Started = CountDownLatch(1)
        val releaseManifest11 = CountDownLatch(1)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                manifestPath -> if (phase.get() == 10) {
                    val resp = MockResponse().setResponseCode(200).setBody(manifest10)
                    signer.catalogHeaders(manifestPath, manifest10, signedAt = nowSec, expiresAt = nowSec + 600L)
                        .forEach { (k, v) -> resp.addHeader(k, v) }
                    resp
                } else {
                    manifest11Started.countDown()
                    releaseManifest11.await(5, TimeUnit.SECONDS)
                    val resp = MockResponse().setResponseCode(200).setBody(manifest11)
                    signer.catalogHeaders(manifestPath, manifest11, signedAt = nowSec, expiresAt = nowSec + 1200L)
                        .forEach { (k, v) -> resp.addHeader(k, v) }
                    resp
                }
                "/${art10.r2Key}" -> MockResponse().setResponseCode(200).addHeader("Content-Encoding", "gzip").setBody(Buffer().write(gz10))
                "/${art11.r2Key}" -> MockResponse().setResponseCode(200).addHeader("Content-Encoding", "gzip").setBody(Buffer().write(gz11))
                else -> MockResponse().setResponseCode(404)
            }
        }

        val repo = ScreenRepository(
            noBackupFilesDir = tempDir,
            apiKey = ScreenTestFixtures.API_KEY,
            appId = ScreenTestFixtures.APP_ID,
            baseUrl = baseUrl(),
            keyring = signer.keyring,
            allowInsecureLocalhost = true,
            nowEpochSecondsProvider = { clockSec },
            backgroundScope = scope,
        )

        assertArrayEquals(pack10, (repo.loadScreenPack("paywall", listOf("en-US")) as ScreenOperationResult.Success).value.jsonBytes)

        // Start foreground forceRefresh with verifyEntryPacks = false and hold the response open.
        phase.set(11)
        clockSec = (nowSec + 550L).toDouble()
        val fgDeferred = async(Dispatchers.IO) {
            repo.loadManifest(forceRefresh = true, verifyEntryPacks = false, preferredLocales = listOf("en-US"))
        }
        assertTrue(manifest11Started.await(5, TimeUnit.SECONDS))

        // While foreground fetch is in-flight, cached gen 10 (50s left <= 60s threshold) triggers
        // background refresh that coalesces onto the foreground verifyEntryPacks = false deferred.
        val cached = repo.loadManifest(forceRefresh = false, preferredLocales = listOf("en-US")) as ScreenOperationResult.Success
        assertEquals(10, cached.value.manifest.generation)

        releaseManifest11.countDown()
        assertEquals(11, (fgDeferred.await() as ScreenOperationResult.Success).value.manifest.generation)

        val namespace = ScreenStorageNamespace(tempDir, ScreenTestFixtures.API_KEY, ScreenEnvironment.PRODUCTION)
        val cas = ScreenCasStore(namespace)
        val store = ScreenManifestStore(namespace, ScreenEnvironment.PRODUCTION)
        var promoted = false
        repeat(120) {
            if (store.loadValid(clockSec)?.manifest?.generation == 11) {
                promoted = true
                return@repeat
            }
            delay(25)
        }
        assertTrue("Expected coalesced background refresh to verify gen 11 pack and promote", promoted)
        assertArrayEquals(pack11, cas.get(art11.jsonSha256))
    }

    @Test
    fun `retired keyId cached manifest is rejected after keyring rotation while revocations persist`() = runBlocking {
        val manifestPath = "/v1/public/catalog/${ScreenTestFixtures.pkHash}/screens/production/manifest"
        val nowSec = System.currentTimeMillis() / 1000L
        val signerA = ScreenTestFixtures.TestSigner()
        val signerB = ScreenTestFixtures.TestSigner()
        val revokedId = "00000000-0000-7000-8000-000000000901"

        val body = ScreenTestFixtures.manifestEnvelopeJson(
            generation = 15,
            packBaseUrl = baseUrl(),
            blockedRevisionIds = listOf(revokedId),
        )
        val manifestHits = AtomicInteger(0)
        val failServer = AtomicBoolean(false)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.path == manifestPath) {
                    manifestHits.incrementAndGet()
                    if (failServer.get()) {
                        return MockResponse().setResponseCode(500)
                    }
                    val resp = MockResponse().setResponseCode(200).setBody(body)
                    signerA.catalogHeaders(manifestPath, body, signedAt = nowSec, expiresAt = nowSec + 600L)
                        .forEach { (k, v) -> resp.addHeader(k, v) }
                    return resp
                }
                return MockResponse().setResponseCode(404)
            }
        }

        val repoA = ScreenRepository(
            noBackupFilesDir = tempDir,
            apiKey = ScreenTestFixtures.API_KEY,
            appId = ScreenTestFixtures.APP_ID,
            baseUrl = baseUrl(),
            keyring = signerA.keyring,
            allowInsecureLocalhost = true,
            nowEpochSecondsProvider = { nowSec.toDouble() },
            backgroundScope = scope,
        )
        val saved = repoA.loadManifest(forceRefresh = true) as ScreenOperationResult.Success
        assertEquals(signerA.keyId, saved.value.keyId)
        assertEquals(1, manifestHits.get())

        val namespace = ScreenStorageNamespace(tempDir, ScreenTestFixtures.API_KEY, ScreenEnvironment.PRODUCTION)
        val store = ScreenManifestStore(namespace, ScreenEnvironment.PRODUCTION)
        assertNull(store.loadValid(nowSec.toDouble(), allowedKeyIds = signerB.keyring.keys))
        assertNull(store.loadStaleIfError(nowSec + 600.0, signerB.keyring.keys))
        assertEquals(15, store.loadValid(nowSec.toDouble(), allowedKeyIds = signerA.keyring.keys)?.manifest?.generation)

        // Reopen with keyring containing only key B while server fails: key A's cached manifest must never be served.
        failServer.set(true)
        val repoB = ScreenRepository(
            noBackupFilesDir = tempDir,
            apiKey = ScreenTestFixtures.API_KEY,
            appId = ScreenTestFixtures.APP_ID,
            baseUrl = baseUrl(),
            keyring = signerB.keyring,
            allowInsecureLocalhost = true,
            nowEpochSecondsProvider = { nowSec.toDouble() },
            backgroundScope = scope,
        )
        val resultB = repoB.loadManifest(forceRefresh = false)
        assertTrue(resultB is ScreenOperationResult.Failure)
        assertEquals(2, manifestHits.get())

        // Revocation persistence in blocked-revisions.json remains intact.
        assertTrue(revokedId in store.loadBlockedRevisionIds())
        assertTrue(revokedId in repoB.knownBlockedRevisionIds())
    }

    @Test
    fun `backward clock jump rejects manifest on memory, disk, and pending reads`() = runBlocking {
        val manifestPath = "/v1/public/catalog/${ScreenTestFixtures.pkHash}/screens/production/manifest"
        val nowSec = System.currentTimeMillis() / 1000L
        var clockSec = nowSec.toDouble()

        val body = ScreenTestFixtures.manifestEnvelopeJson(generation = 16, packBaseUrl = baseUrl())
        val packJson = """{"pending":true}""".toByteArray(Charsets.UTF_8)
        val (art, _) = ScreenTestFixtures.buildArtifact("en-US", packJson)
        val pendingBody = ScreenTestFixtures.manifestEnvelopeJson(
            generation = 17,
            packBaseUrl = baseUrl(),
            entriesJson = """{"paywall":${ScreenTestFixtures.entryJson(art, revisionId = "00000000-0000-7000-8000-000000000902")}}""",
        )

        val manifestHits = AtomicInteger(0)
        val failServer = AtomicBoolean(false)
        val servePending = AtomicBoolean(false)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.path == manifestPath) {
                    manifestHits.incrementAndGet()
                    if (failServer.get()) {
                        return MockResponse().setResponseCode(500)
                    }
                    val respBody = if (servePending.get()) pendingBody else body
                    val resp = MockResponse().setResponseCode(200).setBody(respBody)
                    signer.catalogHeaders(manifestPath, respBody, signedAt = nowSec, expiresAt = nowSec + 600L)
                        .forEach { (k, v) -> resp.addHeader(k, v) }
                    return resp
                }
                return MockResponse().setResponseCode(404)
            }
        }

        // 1) Memory + disk reads reject when signedAt > now + 300 (strict boundary at 300s).
        val repo1 = ScreenRepository(
            noBackupFilesDir = tempDir,
            apiKey = ScreenTestFixtures.API_KEY,
            appId = ScreenTestFixtures.APP_ID,
            baseUrl = baseUrl(),
            keyring = signer.keyring,
            allowInsecureLocalhost = true,
            nowEpochSecondsProvider = { clockSec },
            backgroundScope = scope,
        )
        val loaded = (repo1.loadManifest(forceRefresh = true) as ScreenOperationResult.Success).value
        assertFalse(loaded.isExpired((nowSec - 300L).toDouble()))
        assertTrue(loaded.isExpired((nowSec - 301L).toDouble()))
        assertTrue(loaded.isExpired(Double.NaN))

        val namespace = ScreenStorageNamespace(tempDir, ScreenTestFixtures.API_KEY, ScreenEnvironment.PRODUCTION)
        val store = ScreenManifestStore(namespace, ScreenEnvironment.PRODUCTION)
        assertEquals(16, store.loadValid((nowSec - 300L).toDouble(), allowedKeyIds = signer.keyring.keys)?.manifest?.generation)
        assertNull(store.loadValid((nowSec - 301L).toDouble(), allowedKeyIds = signer.keyring.keys))

        failServer.set(true)
        clockSec = (nowSec - 301L).toDouble()
        assertTrue(repo1.loadManifest(forceRefresh = false) is ScreenOperationResult.Failure)
        assertEquals(2, manifestHits.get())

        // Cold restart with persisted manifest rejects disk read when clock jumped backward > 300s.
        val repo2 = ScreenRepository(
            noBackupFilesDir = tempDir,
            apiKey = ScreenTestFixtures.API_KEY,
            appId = ScreenTestFixtures.APP_ID,
            baseUrl = baseUrl(),
            keyring = signer.keyring,
            allowInsecureLocalhost = true,
            nowEpochSecondsProvider = { clockSec },
            backgroundScope = scope,
        )
        assertTrue(repo2.loadManifest(forceRefresh = false) is ScreenOperationResult.Failure)
        assertEquals(3, manifestHits.get())

        // 2) Pending read rejects staged manifest when clock jumped backward > 300s.
        val pendingRoot = Files.createTempDirectory("appactor-screens-pending-drift").toFile()
        try {
            clockSec = nowSec.toDouble()
            failServer.set(false)
            servePending.set(true)
            val repo3 = ScreenRepository(
                noBackupFilesDir = pendingRoot,
                apiKey = ScreenTestFixtures.API_KEY,
                appId = ScreenTestFixtures.APP_ID,
                baseUrl = baseUrl(),
                keyring = signer.keyring,
                allowInsecureLocalhost = true,
                nowEpochSecondsProvider = { clockSec },
                backgroundScope = scope,
            )
            val staged = repo3.loadManifest(forceRefresh = true, verifyEntryPacks = false) as ScreenOperationResult.Success
            assertEquals(17, staged.value.manifest.generation)
            assertEquals(4, manifestHits.get())

            // While within drift window, pending manifest is reused without hitting /manifest again.
            val packAtValidClock = repo3.loadScreenPack("paywall", listOf("en-US"))
            assertTrue(packAtValidClock is ScreenOperationResult.Failure)
            assertEquals(4, manifestHits.get())

            // After backward clock jump (> 300s), pending manifest is rejected and forces a fresh manifest fetch.
            failServer.set(true)
            clockSec = (nowSec - 301L).toDouble()
            val packAfterJump = repo3.loadScreenPack("paywall", listOf("en-US"))
            assertTrue(packAfterJump is ScreenOperationResult.Failure)
            assertEquals(5, manifestHits.get())
        } finally {
            pendingRoot.deleteRecursively()
        }
    }
}
