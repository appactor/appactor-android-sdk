package com.appactor.screens

import com.appactor.android.spi.AppActorScreensRuntimeSnapshot
import com.appactor.android.spi.InternalAppActorScreensApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.time.OffsetDateTime
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

@OptIn(InternalAppActorScreensApi::class, ExperimentalCoroutinesApi::class)
class ScreenTelemetryQueueTest {
    private lateinit var tempDir: File
    private lateinit var server: MockWebServer
    private lateinit var signer: ScreenTestFixtures.TestSigner
    private lateinit var ioScope: CoroutineScope

    private val rowId = ScreenTestFixtures.SCREEN_ROW_ID
    private val revId = ScreenTestFixtures.REVISION_ID
    private val buildId = ScreenTestFixtures.BUILD_ID
    private val campaignId = "00000000-0000-7000-8000-000000000901"
    private val variantId = "00000000-0000-7000-8000-000000000801"
    private val placementId = "00000000-0000-7000-8000-000000000701"

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("appactor-telemetry-queue-test").toFile()
        server = MockWebServer()
        server.start()
        signer = ScreenTestFixtures.TestSigner()
        ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }

    @After
    fun tearDown() {
        ioScope.cancel()
        server.shutdown()
        tempDir.deleteRecursively()
    }

    private fun baseUrl(): String = server.url("/").toString().trimEnd('/')

    private fun sampleExposure(
        environment: String = "production",
        occurredAt: String = "2026-12-27T22:20:00.123Z",
        appUserId: String? = "user_123",
        presentationId: String = "pres-${UUID.randomUUID()}",
        screenId: String = "paywall_main",
        campaignId: String? = this.campaignId,
        variantId: String? = this.variantId,
        splitVersion: Int? = 2,
    ): ScreenShownExposure = ScreenShownExposure(
        placementId = "onboarding",
        campaignId = campaignId,
        variantId = variantId,
        splitVersion = splitVersion,
        presentationId = presentationId,
        screenId = screenId,
        revisionId = revId,
        buildId = buildId,
        environment = environment,
        occurredAt = occurredAt,
        appUserId = appUserId,
    )

    private fun newQueue(
        environment: ScreenEnvironment = ScreenEnvironment.PRODUCTION,
        apiKey: String = ScreenTestFixtures.API_KEY,
        scope: CoroutineScope = ioScope,
        clockMs: () -> Long = { 1_766_874_000_000L },
        randomDouble: () -> Double = { 1.0 },
        debounceMs: Long = 3_000L,
        okHttpClient: OkHttpClient = OkHttpClient(),
        baseUrl: String = baseUrl(),
    ): ScreenTelemetryQueue = ScreenTelemetryQueue(
        noBackupFilesDir = tempDir,
        apiKey = apiKey,
        baseUrl = baseUrl,
        environment = environment,
        okHttpClient = okHttpClient,
        allowInsecureLocalhost = true,
        scope = scope,
        clockMs = clockMs,
        randomDouble = randomDouble,
        debounceMs = debounceMs,
    )

    private fun snapshot(
        appUserId: String? = "user_123",
        epoch: Long = 1L,
    ): AppActorScreensRuntimeSnapshot = AppActorScreensRuntimeSnapshot(
        apiKey = ScreenTestFixtures.API_KEY,
        baseUrl = baseUrl(),
        headerMode = "default",
        environment = "production",
        verifyResponseSignatures = true,
        requireResponseSignatures = true,
        sessionId = 1L,
        operationEpoch = epoch,
        installId = "install-test-1",
        appUserId = appUserId,
        isAnonymous = false,
        activeEntitlementKeys = emptySet(),
        queuedAttributes = emptyMap(),
    )

    @Test
    fun `10_000 preloadPlacement calls emit zero queued telemetry events`() = runBlocking {
        val packBytes = """{"screen":"ok"}""".toByteArray(Charsets.UTF_8)
        val (artifact, gzipBytes) = ScreenTestFixtures.buildArtifact("en-US", packBytes)
        val manifestPath = "/v1/public/catalog/${ScreenTestFixtures.pkHash}/screens/production/manifest"
        val entriesJson = """{"paywall_main":${ScreenTestFixtures.entryJson(artifact, revisionId = revId)}}"""
        val placementsJson = """[{
            "id":"$placementId",
            "key":"onboarding",
            "campaigns":[{
                "id":"$campaignId",
                "name":"Main",
                "priority":1,
                "targetScreenId":"$rowId",
                "targetExperimentId":null,
                "salt":"salt-1",
                "splitVersion":1,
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
                "targetingRules":{},
                "frequencyCap":null
            }]
        }]""".trimIndent().replace("\n", "")
        val manifestBody = ScreenTestFixtures.manifestEnvelopeJson(
            packBaseUrl = baseUrl(),
            entriesJson = entriesJson,
            placementsJson = placementsJson,
        )
        val nowSec = System.currentTimeMillis() / 1000L
        val telemetryRequests = AtomicInteger(0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.requestUrl?.encodedPath) {
                manifestPath -> MockResponse().setResponseCode(200).setBody(manifestBody).also { resp ->
                    signer.catalogHeaders(manifestPath, manifestBody, signedAt = nowSec, expiresAt = nowSec + 3600L)
                        .forEach { (k, v) -> resp.addHeader(k, v) }
                }
                "/${artifact.r2Key}" -> MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Encoding", "identity")
                    .setBody(Buffer().write(gzipBytes))
                "/v1/telemetry/batch" -> {
                    telemetryRequests.incrementAndGet()
                    MockResponse().setResponseCode(202).setBody("{}")
                }
                else -> MockResponse().setResponseCode(404)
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
            operationEpochProvider = { 1L },
            nowEpochSecondsProvider = { nowSec.toDouble() },
            elapsedMsProvider = { 1_000L },
            backgroundScope = ioScope,
        )
        val queue = newQueue(debounceMs = 60_000L)
        val coordinator = PresentationCoordinator(
            screenRepository = repo,
            runtimeSnapshotProvider = { snapshot() },
            operationEpochProvider = { 1L },
            nowEpochSecondsProvider = { nowSec.toDouble() },
            elapsedMsProvider = { 1_000L },
            telemetryQueue = queue,
        )

        repeat(10_000) {
            val result = coordinator.preloadPlacement("onboarding", preferredLocales = listOf("en-US"))
            assertTrue("Expected Success, got $result", result is ScreenOperationResult.Success)
        }
        assertEquals(0, queue.queuedCount())
        assertEquals(0, telemetryRequests.get())
        assertTrue(queue.flush() is TelemetryFlushResult.Empty)

        // Verify presentPlacement -> commit -> dismiss enqueues once, builds screen context, and flushes on dismiss.
        val flushedLatch = CountDownLatch(1)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.requestUrl?.encodedPath) {
                "/v1/telemetry/batch" -> {
                    telemetryRequests.incrementAndGet()
                    flushedLatch.countDown()
                    MockResponse().setResponseCode(202).setBody("{}")
                }
                else -> MockResponse().setResponseCode(404)
            }
        }
        val prepared = (coordinator.presentPlacement("onboarding", preferredLocales = listOf("en-US"))
            as ScreenOperationResult.Success).value
        val ctx = requireNotNull(prepared.screenContext(packageKey = "pro_annual"))
        assertEquals("onboarding", ctx.placementId)
        assertEquals(campaignId, ctx.campaignId)
        assertEquals(variantId, ctx.variantId)
        assertEquals(1, ctx.splitVersion)
        assertEquals(prepared.presentationId, ctx.presentationId)
        assertEquals("paywall_main", ctx.screenId)
        assertEquals(revId, ctx.revisionId)
        assertEquals(buildId, ctx.buildId)
        assertEquals("production", ctx.environment)
        assertEquals("pro_annual", ctx.packageKey)

        assertTrue(prepared.commitFirstVisibleFrame())
        assertFalse(prepared.commitFirstVisibleFrame())
        assertEquals(1, queue.queuedCount())
        prepared.dismiss()
        assertTrue(flushedLatch.await(5, TimeUnit.SECONDS))
        assertEquals(1, telemetryRequests.get())
        queue.close()
    }

    @Test
    fun `offline enqueue persists across reload retries 500 with same batchId and deletes only acked events on 202`() = runBlocking {
        val nowMs = AtomicLong(1_000_000L)
        val received = CopyOnWriteArrayList<Pair<String, List<String>>>()
        val statusToReturn = AtomicInteger(500)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val json = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
                val batchId = json.getValue("batchId").jsonPrimitive.content
                val eventIds = json.getValue("events").jsonArray.map {
                    it.jsonObject.getValue("eventId").jsonPrimitive.content
                }
                received += batchId to eventIds
                return MockResponse().setResponseCode(statusToReturn.get()).setBody("{}")
            }
        }

        val queue1 = newQueue(clockMs = nowMs::get, randomDouble = { 1.0 }, debounceMs = 60_000L)
        assertTrue(queue1.enqueue(sampleExposure(presentationId = "pres-1")))
        assertTrue(queue1.enqueue(sampleExposure(presentationId = "pres-2")))
        assertEquals(2, queue1.queuedCount())
        queue1.close()

        // Reload into a fresh queue instance and hit HTTP 500.
        val queue2 = newQueue(clockMs = nowMs::get, randomDouble = { 1.0 }, debounceMs = 60_000L)
        assertEquals(2, queue2.queuedCount())
        val firstAttempt = queue2.flush() as TelemetryFlushResult.RetryScheduled
        assertEquals(1, firstAttempt.backoffAttempt)
        assertEquals(1_000_000L + 1_000L, firstAttempt.nextAttemptAtMs)
        assertEquals(2, queue2.queuedCount())
        assertEquals(1, received.size)
        val originalBatchId = received[0].first
        val originalEventIds = received[0].second
        assertEquals(2, originalEventIds.size)

        // Respect backoff before deadline.
        val deferred = queue2.flush() as TelemetryFlushResult.Deferred
        assertEquals(firstAttempt.nextAttemptAtMs, deferred.nextAttemptAtMs)
        assertEquals(1, received.size)

        // Enqueue a third event while the first batch waits to retry, then reload into queue3.
        assertTrue(queue2.enqueue(sampleExposure(presentationId = "pres-3")))
        queue2.close()

        val queue3 = newQueue(clockMs = nowMs::get, randomDouble = { 1.0 }, debounceMs = 60_000L)
        assertEquals(3, queue3.queuedCount())
        nowMs.set(firstAttempt.nextAttemptAtMs)

        // Second attempt hits 500 again -> same batchId and exact same 2 eventIds; backoff doubles to 2000ms.
        val secondAttempt = queue3.flush() as TelemetryFlushResult.RetryScheduled
        assertEquals(2, secondAttempt.backoffAttempt)
        assertEquals(nowMs.get() + 2_000L, secondAttempt.nextAttemptAtMs)
        assertEquals(originalBatchId, received[1].first)
        assertEquals(originalEventIds, received[1].second)

        // Advance past backoff and return 202 -> first batch reuses originalBatchId and deletes only its 2 events,
        // then second batch sends the 3rd event with a new batchId.
        nowMs.set(secondAttempt.nextAttemptAtMs)
        statusToReturn.set(202)
        val completed = queue3.flush() as TelemetryFlushResult.Completed
        assertEquals(3, completed.accepted)
        assertEquals(0, completed.dropped)
        assertEquals(0, queue3.queuedCount())
        assertEquals(4, received.size)
        assertEquals(originalBatchId, received[2].first)
        assertEquals(originalEventIds, received[2].second)
        assertNotEquals(originalBatchId, received[3].first)
        assertEquals(1, received[3].second.size)
        assertFalse(received[3].second.single() in originalEventIds)
        queue3.close()
    }

    @Test
    fun `poisoned 400 and 422 events are isolated without dropping valid siblings or stalling queue`() = runBlocking {
        val ackedPresentations = CopyOnWriteArrayList<String>()
        val rejectedCodes = mapOf("poison-400" to 400, "poison-422" to 422)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val events = Json.parseToJsonElement(request.body.readUtf8())
                    .jsonObject.getValue("events").jsonArray
                val presentations = events.map { it.jsonObject.getValue("presentationId").jsonPrimitive.content }
                val poison = presentations.firstNotNullOfOrNull { rejectedCodes[it] }
                if (poison != null) {
                    return MockResponse().setResponseCode(poison).setBody("""{"error":{"code":"VALIDATION_ERROR"}}""")
                }
                ackedPresentations += presentations
                return MockResponse().setResponseCode(202).setBody("{}")
            }
        }

        val queue = newQueue(debounceMs = 60_000L)
        listOf("good-1", "poison-400", "good-2", "poison-422", "good-3").forEach { id ->
            assertTrue(queue.enqueue(sampleExposure(presentationId = id)))
        }
        val result = queue.flush() as TelemetryFlushResult.Completed
        assertEquals(3, result.accepted)
        assertEquals(2, result.dropped)
        assertEquals(0, queue.queuedCount())
        assertEquals(listOf("good-1", "good-2", "good-3"), ackedPresentations)
        queue.close()
    }

    @Test
    fun `512 KiB disk cap drops oldest events and batch split obeys max 25 events and 32 KiB`() = runBlocking {
        val batches = CopyOnWriteArrayList<Pair<Int, Int>>() // (eventCount, utf8Bytes)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val rawBytes = request.body.readByteArray()
                val count = Json.parseToJsonElement(rawBytes.toString(Charsets.UTF_8))
                    .jsonObject.getValue("events").jsonArray.size
                batches += count to rawBytes.size
                return MockResponse().setResponseCode(202).setBody("{}")
            }
        }

        // Use an unstarted TestScope so auto-flush jobs do not drain while verifying the offline 512 KiB disk cap.
        val pausedScope = TestScope(StandardTestDispatcher())
        val queue = newQueue(scope = pausedScope, debounceMs = 60_000L)
        val longUser = "u".repeat(220)
        val longPresPrefix = "p".repeat(100)
        // Each serialized event is ~600 bytes; 1_050 events exceed 512 KiB and must drop oldest cleanly.
        val totalEnqueued = 1_050
        for (i in 0 until totalEnqueued) {
            assertTrue(
                queue.enqueue(
                    sampleExposure(
                        presentationId = "${longPresPrefix}_$i",
                        appUserId = longUser,
                    ),
                ),
            )
        }
        assertTrue("Expected disk bytes <= 512 KiB, got ${queue.queuedDiskBytes()}", queue.queuedDiskBytes() <= 512L * 1024L)
        val surviving = queue.queuedCount()
        assertTrue("Expected oldest drop (< $totalEnqueued), got $surviving", surviving in 1 until totalEnqueued)

        val flushed = queue.flush() as TelemetryFlushResult.Completed
        assertEquals(surviving, flushed.accepted)
        assertEquals(0, flushed.dropped)
        assertEquals(0, queue.queuedCount())
        assertTrue(batches.all { (count, bytes) -> count in 1..25 && bytes <= 32 * 1024 })
        assertTrue(batches.size > 1)

        // Ensure even 26 small events split into <= 25 per batch (25 + 1).
        batches.clear()
        repeat(26) { idx ->
            assertTrue(queue.enqueue(sampleExposure(presentationId = "small-$idx", appUserId = null)))
        }
        val smallResult = queue.flush() as TelemetryFlushResult.Completed
        assertEquals(26, smallResult.accepted)
        assertEquals(listOf(25, 1), batches.map { it.first })
        queue.close()
    }

    @Test
    fun `strict flat JSON omits nulls excludes screenContext normalizes time to UTC and preserves untrimmed appUserId and sends zero nonce headers`() = runBlocking {
        val capturedRequests = CopyOnWriteArrayList<RecordedRequest>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                capturedRequests += request
                return MockResponse().setResponseCode(202).setBody("{}")
            }
        }
        // Even if a host OkHttpClient injects nonce/signature headers, telemetry client must strip them.
        val hostileClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                chain.proceed(
                    chain.request().newBuilder()
                        .header("X-AppActor-Nonce", "should-be-stripped")
                        .header("X-AppActor-Signature-Binding", "request")
                        .header("X-AppActor-Signature-Api-Key", "include")
                        .build(),
                )
            }
            .build()

        val queue = newQueue(okHttpClient = hostileClient, debounceMs = 60_000L)
        assertTrue(
            queue.enqueue(
                sampleExposure(
                    occurredAt = "2026-12-27T22:20:00.123+03:00",
                    appUserId = " user_spaced ",
                    campaignId = null,
                    variantId = null,
                    splitVersion = null,
                    presentationId = "pres-spaced",
                ),
            ),
        )
        assertTrue(
            queue.enqueue(
                sampleExposure(
                    occurredAt = "2026-12-27T22:21:00.000Z",
                    appUserId = null,
                    presentationId = "pres-anon",
                ),
            ),
        )

        val result = queue.flush() as TelemetryFlushResult.Completed
        assertEquals(2, result.accepted)
        val recorded = capturedRequests.single()
        assertEquals("/v1/telemetry/batch", recorded.requestUrl?.encodedPath)
        assertEquals(ScreenTestFixtures.API_KEY, recorded.getHeader("X-API-Key"))
        assertNull(recorded.getHeader("X-AppActor-Nonce"))
        assertNull(recorded.getHeader("X-AppActor-Signature"))
        assertNull(recorded.getHeader("X-AppActor-Signature-Binding"))
        assertNull(recorded.getHeader("X-AppActor-Signature-Api-Key"))

        val bodyObj = Json.parseToJsonElement(recorded.body.readUtf8()).jsonObject
        assertEquals(setOf("batchId", "events"), bodyObj.keys)
        val events = bodyObj.getValue("events").jsonArray
        val first = events[0].jsonObject
        val second = events[1].jsonObject

        assertEquals("screen_shown", first.getValue("eventType").jsonPrimitive.content)
        assertEquals("production", first.getValue("environment").jsonPrimitive.content)
        assertEquals("2026-12-27T19:20:00.123Z", first.getValue("occurredAt").jsonPrimitive.content)
        assertNotNull(OffsetDateTime.parse(first.getValue("occurredAt").jsonPrimitive.content))
        assertEquals(" user_spaced ", first.getValue("appUserId").jsonPrimitive.content)
        assertFalse(first.containsKey("screenContext"))
        assertFalse(first.containsKey("experimentId"))
        assertFalse(first.containsKey("campaignId"))
        assertFalse(first.containsKey("variantId"))
        assertFalse(first.containsKey("splitVersion"))

        assertFalse(second.containsKey("appUserId"))
        assertFalse(second.containsKey("screenContext"))
        assertFalse(second.containsKey("experimentId"))
        assertTrue(second.containsKey("campaignId"))
        assertTrue(second.containsKey("variantId"))
        assertTrue(second.containsKey("splitVersion"))
        queue.close()
    }

    @Test
    fun `disk reload preserves the four strict event shapes and the original presentation day`() = runBlocking {
        val queue = newQueue(scope = TestScope(StandardTestDispatcher()))
        val funnel = PresentationFunnel(queue)
        funnel.commit(sampleExposure(), "A")
        funnel.navigate("navigate", "B", "2026-12-28T00:00:01Z")
        funnel.dismiss(FlowDismissReason.USER_DISMISSED, "2026-12-28T00:00:02Z")
        queue.close()

        val saved = Json.parseToJsonElement(queue.namespace.telemetryQueueFile.readText())
            .jsonObject.getValue("events").jsonArray.map { it.jsonObject }
        val common = setOf(
            "eventId", "eventType", "environment", "occurredAt", "presentationId", "screenId",
            "revisionId", "buildId", "placementId", "campaignId", "variantId", "splitVersion",
            "appUserId", "presentationDay",
        )
        assertEquals(common, saved.first().keys)
        saved.subList(1, 4).forEach { assertEquals(common + setOf("stepId", "visitId"), it.keys) }
        assertEquals(common + setOf("stepId", "dismissReason"), saved.last().keys)
        assertEquals(
            listOf("screen_shown", "step_viewed", "step_completed", "step_viewed", "flow_dismissed"),
            saved.map { it.getValue("eventType").jsonPrimitive.content },
        )
        assertTrue(saved.all { it.getValue("presentationDay").jsonPrimitive.content == "2026-12-27" })
        assertEquals("user_dismissed", saved.last().getValue("dismissReason").jsonPrimitive.content)
        assertEquals(5, saved.map { UUID.fromString(it.getValue("eventId").jsonPrimitive.content) }.toSet().size)

        val reloaded = newQueue()
        assertEquals(5, reloaded.queuedCount())
        server.enqueue(MockResponse().setResponseCode(202))
        assertEquals(TelemetryFlushResult.Completed(5, 0), reloaded.flush())
        val posted = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
        assertEquals(saved, posted.getValue("events").jsonArray)
        reloaded.close()
    }

    @Test
    fun `PREVIEW environment queues zero telemetry events and writes nothing to disk`() = runBlocking {
        val requests = AtomicInteger(0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests.incrementAndGet()
                return MockResponse().setResponseCode(202).setBody("{}")
            }
        }
        val previewQueue = newQueue(environment = ScreenEnvironment.PREVIEW, debounceMs = 10L)
        assertFalse(previewQueue.enqueue(sampleExposure(environment = "preview")))
        assertFalse(previewQueue.enqueue(sampleExposure(environment = "production")))
        val preview = PresentationFunnel(previewQueue)
        preview.commit(sampleExposure(environment = "preview"), "A")
        preview.navigate("navigate", "B", "2026-12-28T00:00:01Z")
        preview.dismiss(FlowDismissReason.HOST_DISMISSED, "2026-12-28T00:00:02Z")
        assertEquals(0, previewQueue.queuedCount())
        assertTrue(previewQueue.flush() is TelemetryFlushResult.SkippedPreview)
        assertEquals(0, requests.get())

        val prodQueue = newQueue(environment = ScreenEnvironment.PRODUCTION, debounceMs = 60_000L)
        assertFalse(prodQueue.enqueue(sampleExposure(environment = "preview")))
        assertEquals(0, prodQueue.queuedCount())
        assertFalse(ScreenStorageNamespace(tempDir, ScreenTestFixtures.API_KEY, ScreenEnvironment.PREVIEW).telemetryQueueFile.exists())
        previewQueue.close()
        prodQueue.close()
    }

    @Test
    fun `a new event during a debounced HTTP flush does not resend the first batch`() = runBlocking {
        val release = CountDownLatch(1)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                release.await(5, TimeUnit.SECONDS)
                return MockResponse().setResponseCode(202)
            }
        }
        val queue = newQueue(debounceMs = 20L)
        try {
            assertTrue(queue.enqueue(sampleExposure(presentationId = "first")))
            val first = requireNotNull(server.takeRequest(5, TimeUnit.SECONDS))
            assertTrue(first.body.readUtf8().contains("first"))
            assertTrue(queue.enqueue(sampleExposure(presentationId = "second")))
            release.countDown()
            synchronized(queue.jobLock) { queue.trackedJobs.toList() }.joinAll()
            val second = requireNotNull(server.takeRequest(5, TimeUnit.SECONDS))
            assertTrue(second.body.readUtf8().contains("second"))
            assertEquals(2, server.requestCount)
            assertEquals(0, queue.queuedCount())
        } finally {
            release.countDown()
            queue.close()
        }
    }

    @Test
    fun `debounce 3s triggers flush after quiet period and immediate flush fires at 25 events`() = runTest {
        val requests = CopyOnWriteArrayList<Int>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val count = Json.parseToJsonElement(request.body.readUtf8())
                    .jsonObject.getValue("events").jsonArray.size
                requests += count
                return MockResponse().setResponseCode(202).setBody("{}")
            }
        }
        val testScope = TestScope(StandardTestDispatcher(testScheduler))
        val queue = newQueue(scope = testScope, debounceMs = 3_000L)
        assertTrue(queue.enqueue(sampleExposure(presentationId = "debounced-1")))
        testScope.advanceTimeBy(2_999L)
        testScope.runCurrent()
        assertEquals(1, queue.queuedCount())
        assertTrue(requests.isEmpty())

        testScope.advanceTimeBy(2L)
        testScope.runCurrent()
        // Network call executes on Dispatchers.IO; pump StandardTestDispatcher until completion.
        val deadline = System.currentTimeMillis() + 3_000L
        while (queue.queuedCount() > 0 && System.currentTimeMillis() < deadline) {
            testScope.runCurrent()
            Thread.sleep(10)
        }
        assertEquals(0, queue.queuedCount())
        assertEquals(listOf(1), requests)

        // Immediate flush triggers at >= 25 events without waiting for the 60s debounce.
        val immediateQueue = newQueue(scope = testScope, debounceMs = 60_000L)
        repeat(25) { idx ->
            assertTrue(immediateQueue.enqueue(sampleExposure(presentationId = "imm-$idx")))
        }
        testScope.runCurrent()
        val immDeadline = System.currentTimeMillis() + 3_000L
        while (immediateQueue.queuedCount() > 0 && System.currentTimeMillis() < immDeadline) {
            testScope.runCurrent()
            Thread.sleep(10)
        }
        assertEquals(0, immediateQueue.queuedCount())
        assertEquals(listOf(1, 25), requests)
        immediateQueue.close()
        queue.close()
    }

    @Test
    fun `PreparedPresentation screenContext returns null for preview environment`() {
        val packBytes = "{}".toByteArray(Charsets.UTF_8)
        val (artifact, _) = ScreenTestFixtures.buildArtifact("en-US", packBytes)
        val entry = ScreenCatalogEntry(
            screenRowId = rowId,
            buildId = buildId,
            revisionId = revId,
            revisionNumber = 1,
            schemaVersion = "1.0.0",
            compilerVersion = "1.3.1",
            compilerDigest = "0".repeat(64),
            minSdkVersion = "0.1.0",
            sourceLanguage = "en-US",
            languages = listOf("en-US"),
            cdnNamespace = "ns",
            artifacts = mapOf("en-US" to artifact),
            publishContentHash = "0".repeat(64),
        )
        val pack = VerifiedScreenPack(
            entry = entry,
            artifact = artifact,
            language = "en-US",
            direction = ScreenTextDirection.LTR,
            jsonBytes = packBytes,
            fromCache = false,
        )
        val preview = PreparedPresentation(
            presentationId = "pres-preview",
            placementKey = "onboarding",
            campaignId = campaignId,
            variantId = variantId,
            splitVersion = 1,
            screenId = "paywall_main",
            revisionId = revId,
            buildId = buildId,
            environment = "preview",
            pack = pack,
            isOfflineFallback = false,
            commitAction = { _, _ -> true },
            nowEpochSecondsProvider = { 0.0 },
            dismissAction = {},
            cancelAction = {},
        )
        assertNull(preview.screenContext())
        assertNull(preview.screenContext(packageKey = "pro_annual"))
    }

    @Test
    fun `transient IOException during load merges disk and outage-buffered events on recovery`() = runBlocking {
        val sentPresentations = CopyOnWriteArrayList<String>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val events = Json.parseToJsonElement(request.body.readUtf8())
                    .jsonObject.getValue("events").jsonArray
                sentPresentations += events.map { it.jsonObject.getValue("presentationId").jsonPrimitive.content }
                return MockResponse().setResponseCode(202).setBody("{}")
            }
        }

        val pausedScope = TestScope(StandardTestDispatcher())
        val queue1 = newQueue(scope = pausedScope, debounceMs = 60_000L)
        assertTrue(queue1.enqueue(sampleExposure(presentationId = "disk-before-outage")))
        queue1.close()

        val queueFile = ScreenStorageNamespace(tempDir, ScreenTestFixtures.API_KEY, ScreenEnvironment.PRODUCTION).telemetryQueueFile
        assertTrue(queueFile.isFile)
        assertTrue(queueFile.setReadable(false))
        assertFalse("Expected queue file to be unreadable to simulate transient IOException", queueFile.canRead())
        val queue2 = newQueue(scope = pausedScope, debounceMs = 60_000L)
        try {
            assertTrue(queue2.enqueue(sampleExposure(presentationId = "buffered-during-outage")))
            assertEquals(1, queue2.queuedCount())
        } finally {
            assertTrue(queueFile.setReadable(true))
        }

        assertEquals(2, queue2.queuedCount())
        val result = queue2.flush() as TelemetryFlushResult.Completed
        assertEquals(2, result.accepted)
        assertEquals(0, result.dropped)
        assertEquals(0, queue2.queuedCount())
        assertEquals(listOf("disk-before-outage", "buffered-during-outage"), sentPresentations)
        queue2.close()
    }

    @Test
    fun `RetryScheduled launches delayed retry automatically after backoff without external trigger`() = runTest {
        val nowMs = AtomicLong(1_000_000L)
        val statusCode = AtomicInteger(500)
        val batchIds = CopyOnWriteArrayList<String>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val json = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
                batchIds += json.getValue("batchId").jsonPrimitive.content
                return MockResponse().setResponseCode(statusCode.get()).setBody("{}")
            }
        }
        val testScope = TestScope(StandardTestDispatcher(testScheduler))
        val queue = newQueue(scope = testScope, clockMs = nowMs::get, randomDouble = { 1.0 }, debounceMs = 60_000L)
        assertTrue(queue.enqueue(sampleExposure(presentationId = "retry-auto-1")))

        val first = queue.flush() as TelemetryFlushResult.RetryScheduled
        assertEquals(1_001_000L, first.nextAttemptAtMs)
        assertEquals(1, queue.queuedCount())
        assertEquals(1, batchIds.size)

        statusCode.set(202)
        testScope.advanceTimeBy(999L)
        testScope.runCurrent()
        assertEquals(1, batchIds.size)
        assertEquals(1, queue.queuedCount())

        nowMs.set(first.nextAttemptAtMs)
        testScope.advanceTimeBy(1L)
        testScope.runCurrent()
        val deadline = System.currentTimeMillis() + 3_000L
        while (queue.queuedCount() > 0 && System.currentTimeMillis() < deadline) {
            testScope.runCurrent()
            Thread.sleep(10)
        }
        assertEquals(0, queue.queuedCount())
        assertEquals(2, batchIds.size)
        assertEquals(batchIds[0], batchIds[1])
        queue.close()
    }

    @Test
    fun `512 KiB disk cap with active inFlightBatch stays bounded and preserves batchId on reload`() = runBlocking {
        val nowMs = AtomicLong(1_000_000L)
        val statusCode = AtomicInteger(500)
        val received = CopyOnWriteArrayList<Pair<String, List<String>>>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val json = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
                val batchId = json.getValue("batchId").jsonPrimitive.content
                val eventIds = json.getValue("events").jsonArray.map {
                    it.jsonObject.getValue("eventId").jsonPrimitive.content
                }
                received += batchId to eventIds
                return MockResponse().setResponseCode(statusCode.get()).setBody("{}")
            }
        }
        val pausedScope = TestScope(StandardTestDispatcher())
        val queue1 = newQueue(scope = pausedScope, clockMs = nowMs::get, randomDouble = { 1.0 }, debounceMs = 60_000L)
        assertTrue(queue1.enqueue(sampleExposure(presentationId = "inflight-1")))
        assertTrue(queue1.enqueue(sampleExposure(presentationId = "inflight-2")))
        val scheduled = queue1.flush() as TelemetryFlushResult.RetryScheduled
        val originalBatchId = received.single().first
        val originalEventIds = received.single().second

        val longUser = "u".repeat(220)
        val longPresPrefix = "p".repeat(100)
        for (i in 0 until 1_050) {
            assertTrue(queue1.enqueue(sampleExposure(presentationId = "${longPresPrefix}_$i", appUserId = longUser)))
        }
        val diskBytes = queue1.queuedDiskBytes()
        assertTrue("Expected persisted telemetry-queue.json <= 512 KiB, got $diskBytes", diskBytes <= 512L * 1024L)
        queue1.close()

        val queue2 = newQueue(scope = pausedScope, clockMs = nowMs::get, randomDouble = { 1.0 }, debounceMs = 60_000L)
        nowMs.set(scheduled.nextAttemptAtMs)
        statusCode.set(202)
        val flushed = queue2.flush() as TelemetryFlushResult.Completed
        assertEquals(0, queue2.queuedCount())
        assertTrue(flushed.accepted > 2)
        assertEquals(originalBatchId, received[1].first)
        assertEquals(originalEventIds, received[1].second)
        queue2.close()
    }

    @Test
    fun `HTTP 413 splits batch and drops only offending single event without discarding valid siblings`() = runBlocking {
        val ackedPresentations = CopyOnWriteArrayList<String>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val events = Json.parseToJsonElement(request.body.readUtf8())
                    .jsonObject.getValue("events").jsonArray
                val presentations = events.map { it.jsonObject.getValue("presentationId").jsonPrimitive.content }
                if ("too-large-413" in presentations) {
                    return MockResponse().setResponseCode(413).setBody("""{"error":{"code":"PAYLOAD_TOO_LARGE"}}""")
                }
                ackedPresentations += presentations
                return MockResponse().setResponseCode(202).setBody("{}")
            }
        }
        val queue = newQueue(debounceMs = 60_000L)
        listOf("good-1", "too-large-413", "good-2").forEach { id ->
            assertTrue(queue.enqueue(sampleExposure(presentationId = id)))
        }
        val result = queue.flush() as TelemetryFlushResult.Completed
        assertEquals(2, result.accepted)
        assertEquals(1, result.dropped)
        assertEquals(0, queue.queuedCount())
        assertEquals(listOf("good-1", "good-2"), ackedPresentations)
        queue.close()
    }
}
