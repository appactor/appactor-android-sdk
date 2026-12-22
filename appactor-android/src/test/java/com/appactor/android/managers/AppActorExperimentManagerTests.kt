package com.appactor.android.managers

import com.appactor.android.storage.appActorPreferences
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.appactor.android.backend.client.AppActorBackendClient
import com.appactor.android.backend.client.AppActorBackendException
import com.appactor.android.backend.client.AppActorBackendHttpResponse
import com.appactor.android.backend.client.AppActorExperimentStickyAction
import com.appactor.android.backend.dto.AppActorExperimentAssignmentResponseDTO
import com.appactor.android.backend.dto.AppActorExperimentSummaryDTO
import com.appactor.android.backend.dto.AppActorExperimentDTO
import com.appactor.android.backend.dto.AppActorExperimentExposureDataDTO
import com.appactor.android.backend.dto.AppActorExperimentExposureEnvelopeDTO
import com.appactor.android.backend.dto.AppActorExperimentExposureRequestDTO
import com.appactor.android.backend.dto.AppActorExperimentTargetDTO
import com.appactor.android.backend.dto.AppActorExperimentVariantDTO
import com.appactor.android.backend.dto.AppActorExperimentsEvaluateDataDTO
import com.appactor.android.backend.dto.AppActorExperimentsEvaluateEnvelopeDTO
import com.appactor.android.cache.AppActorCacheDiskStore
import com.appactor.android.cache.AppActorCacheResource
import com.appactor.android.cache.AppActorETagManager
import com.appactor.android.cache.AppActorExperimentCacheStore
import com.appactor.android.internal.logging.AppActorLogger
import com.appactor.android.models.AppActorError
import com.appactor.android.models.AppActorExperimentTarget
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.io.IOException
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
class AppActorExperimentManagerTests {

    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        context.appActorPreferences("appactor_experiment_exposures")
            .edit()
            .clear()
            .apply()
    }

    private fun mockClient(
        response: AppActorBackendHttpResponse<AppActorExperimentsEvaluateEnvelopeDTO>? = null,
        throwable: Throwable? = null,
    ): AppActorBackendClient {
        val mock = mockk<AppActorBackendClient>(relaxed = true)
        when {
            throwable != null -> coEvery { mock.postExperimentsEvaluate(any(), any(), any()) } throws throwable
            response != null -> coEvery { mock.postExperimentsEvaluate(any(), any(), any()) } returns response
        }
        coEvery { mock.postExperimentExposure(any(), any()) } returns AppActorBackendHttpResponse(
            body = AppActorExperimentExposureEnvelopeDTO(data = AppActorExperimentExposureDataDTO(accepted = true)),
            statusCode = 200,
            requestId = "req_exp_exposure",
            signatureVerified = true,
        )
        return mock
    }

    @Test
    fun `experiment manager caches evaluated batch assignments across repeated reads`() = runBlocking {
        val mock = mockClient(response = successBatchResponse())
        val manager = createManager(mock)

        val first = manager.getAssignment("paywall_copy", "user_android_123")
        val second = manager.getAssignment("paywall_copy", "user_android_123")

        assertEquals("variant_b", first?.variantKey)
        assertEquals("variant_b", second?.variantKey)
        coVerify(exactly = 1) { mock.postExperimentsEvaluate("user_android_123", any(), any()) }
    }

    @Test
    fun `experiment manager caches nil assignment for non-targeted experiments`() = runBlocking {
        val mock = mockClient(
            response = AppActorBackendHttpResponse(
                body = AppActorExperimentsEvaluateEnvelopeDTO(
                    data = AppActorExperimentsEvaluateDataDTO(
                        assignments = mapOf(
                            "paywall_copy" to AppActorExperimentAssignmentResponseDTO(
                                inExperiment = false,
                                reason = "not_targeted",
                            ),
                        ),
                    ),
                    requestId = "req_exp_nil",
                ),
                statusCode = 200,
                requestId = "req_exp_nil",
                signatureVerified = true,
            )
        )
        val manager = createManager(mock)

        val first = manager.getAssignment("paywall_copy", "user_android_123")
        val second = manager.getAssignment("paywall_copy", "user_android_123")

        assertNull(first)
        assertNull(second)
        coVerify(exactly = 1) { mock.postExperimentsEvaluate("user_android_123", any(), any()) }
    }

    @Test
    fun `unsigned 403 and 404 and verified rate limits retain cached Experiment`() = runBlocking {
        for (status in listOf(403, 404, 429)) {
            val cacheStore = createCacheStore("experiment-fallback")
            val seedMock = mockClient(response = successBatchResponse())
            val seededManager = createManager(seedMock, cacheStore = cacheStore)
            seededManager.getAssignment("paywall_copy", "user_android_A")

            val failMock = mockClient(throwable = com.appactor.android.backend.client.AppActorBackendException.Http(statusCode = status, signatureVerified = status == 429))
            val manager = createManager(failMock, cacheStore = cacheStore)
            val assignment = manager.getAssignment("paywall_copy", "user_android_A")

            assertTrue(assignment != null)
            assertEquals("variant_b", assignment?.variantKey)
        }
    }

    @Test
    fun `experiment manager falls back to disk cache on network error`() = runBlocking {
        val cacheStore = createCacheStore("experiment-fallback")
        val seedMock = mockClient(response = successBatchResponse())
        val seededManager = createManager(seedMock, cacheStore = cacheStore)
        seededManager.getAssignment("paywall_copy", "user_android_A")

        val failMock = mockClient(throwable = IOException("offline"))
        val manager = createManager(failMock, cacheStore = cacheStore)
        val assignment = manager.getAssignment("paywall_copy", "user_android_A")

        assertTrue(assignment != null)
        assertEquals("variant_b", assignment?.variantKey)
    }

    @Test
    fun `cancelling the first caller does not fail another waiting on the same fetch`() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val unblock = CompletableDeferred<Unit>()
        val mock = mockk<AppActorBackendClient>(relaxed = true)
        coEvery { mock.postExperimentsEvaluate(any(), any(), any()) } coAnswers {
            started.complete(Unit)
            unblock.await()
            successBatchResponse()
        }
        val manager = createManager(mock)

        val leader = async { manager.getAssignment("paywall_copy", "user_android_123") }
        started.await()
        val follower = async { manager.getAssignment("paywall_copy", "user_android_123") }
        yield()
        leader.cancel()
        unblock.complete(Unit)

        assertEquals("variant_b", withTimeout(5_000) { follower.await() }?.variantKey)
        coVerify(exactly = 1) { mock.postExperimentsEvaluate("user_android_123", any(), any()) }
    }

    @Test
    fun `a new user does not join the previous user's fetch`() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val unblock = CompletableDeferred<Unit>()
        val mock = mockk<AppActorBackendClient>(relaxed = true)
        coEvery { mock.postExperimentsEvaluate("appactor-anon-A", any(), any()) } coAnswers {
            started.complete(Unit)
            unblock.await()
            successBatchResponse()
        }
        coEvery { mock.postExperimentsEvaluate("user_android_B", any(), any()) } returns successBatchResponse()
        val manager = createManager(mock)
        val previous = async { manager.getAssignment("paywall_copy", "appactor-anon-A") }
        started.await()

        withTimeout(5_000) { manager.getAssignment("paywall_copy", "user_android_B") }
        unblock.complete(Unit)
        previous.await()

        coVerify(exactly = 1) { mock.postExperimentsEvaluate("user_android_B", any(), any()) }
    }

    @Test
    fun `an error with no cache fallback rejects failing user without corrupting prior user`() = runBlocking {
        val mock = mockk<AppActorBackendClient>(relaxed = true)
        coEvery { mock.postExperimentsEvaluate("user_android_A", any(), any()) } returns successBatchResponse()
        coEvery { mock.postExperimentsEvaluate("user_android_B", any(), any()) } throws
            AppActorBackendException.Http(statusCode = 400, signatureVerified = true)
        val manager = createManager(mock)
        manager.getAssignment("paywall_copy", "user_android_A")

        val bError = runCatching { manager.getAssignment("paywall_copy", "user_android_B") }.exceptionOrNull()
        assertTrue(bError != null)

        val aAgain = manager.getAssignment("paywall_copy", "user_android_A")
        assertEquals("variant_b", aAgain?.variantKey)
    }

    @Test
    fun `experiment clear cache cancels in flight request and prevents stale repopulation`() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val unblock = CompletableDeferred<Unit>()
        val cacheStore = createCacheStore("experiment-clear-race")
        val mock = mockk<AppActorBackendClient>(relaxed = true)
        coEvery { mock.postExperimentsEvaluate(any(), any(), any()) } coAnswers {
            started.complete(Unit)
            unblock.await()
            successBatchResponse()
        }
        val manager = createManager(mock, cacheStore = cacheStore)

        val failure = async {
            runCatching { manager.getAssignment("paywall_copy", "user_android_123") }.exceptionOrNull()
        }

        started.await()
        manager.clearCache("user_android_123")
        unblock.complete(Unit)

        assertTrue(failure.await() is CancellationException)
        assertNull(cacheStore.load("user_android_123"))
    }

    @Test
    fun `experiment fallback does not leak another user's disk cache`() = runBlocking {
        val cacheStore = createCacheStore("experiment-cross-user")
        val seedMock = mockClient(response = successBatchResponse())
        val seededManager = createManager(seedMock, cacheStore = cacheStore)
        seededManager.getAssignment("paywall_copy", "user_android_A")

        val failMock = mockClient(throwable = IOException("offline"))
        val manager = createManager(failMock, cacheStore = cacheStore)
        val failure = runCatching {
            manager.getAssignment("paywall_copy", "user_android_B")
        }.exceptionOrNull()

        assertTrue(failure != null)
    }

    @Test
    fun `explicit exposure auto-reports once on getAssignment and skips holdout`() = runBlocking {
        val mock = mockClient(
            response = AppActorBackendHttpResponse(
                body = AppActorExperimentsEvaluateEnvelopeDTO(
                    data = AppActorExperimentsEvaluateDataDTO(
                        assignments = mapOf(
                            "explicit_exp" to AppActorExperimentAssignmentResponseDTO(
                                inExperiment = true,
                                experiment = AppActorExperimentDTO(
                                    id = "exp_explicit",
                                    key = "explicit_exp",
                                    exposureMode = "explicit",
                                    shouldReportExposure = true,
                                ),
                                variant = AppActorExperimentVariantDTO(
                                    id = "var_treat",
                                    key = "treatment",
                                    valueType = "string",
                                    payload = JsonPrimitive("hero"),
                                    target = AppActorExperimentTargetDTO(
                                        type = "offering",
                                        offeringId = "off_exp_test",
                                    ),
                                ),
                                assignedAt = "2026-12-08T10:00:00Z",
                            ),
                            "holdout_exp" to AppActorExperimentAssignmentResponseDTO(
                                inExperiment = true,
                                experiment = AppActorExperimentDTO(
                                    id = "exp_holdout",
                                    key = "holdout_exp",
                                    exposureMode = "explicit",
                                    shouldReportExposure = true,
                                ),
                                variant = AppActorExperimentVariantDTO(
                                    id = "var_holdout",
                                    key = "holdout",
                                    valueType = "json",
                                    payload = kotlinx.serialization.json.JsonNull,
                                    isHoldout = true,
                                ),
                                assignedAt = "2026-12-08T10:00:00Z",
                            ),
                        ),
                    ),
                    requestId = "req_exp_eval",
                ),
                statusCode = 200,
                requestId = "req_exp_eval",
                signatureVerified = true,
            )
        )
        val manager = createManager(mock)

        val assigned = manager.getAssignment("explicit_exp", "user_exp_1")
        assertTrue(assigned?.target is AppActorExperimentTarget.Offering)
        assertEquals("off_exp_test", (assigned?.target as? AppActorExperimentTarget.Offering)?.offeringId)
        delay(50)
        // Second read serves cache and deduplicates explicit exposure reporting.
        manager.getAssignment("explicit_exp", "user_exp_1")
        // Reading holdout variant skips exposure reporting cleanly.
        manager.getAssignment("holdout_exp", "user_exp_1")
        delay(50)

        coVerify(exactly = 1) {
            mock.postExperimentExposure(
                "user_exp_1",
                AppActorExperimentExposureRequestDTO(
                    experimentId = "exp_explicit",
                    variantId = "var_treat",
                ),
            )
        }
        coVerify(exactly = 0) {
            mock.postExperimentExposure(
                "user_exp_1",
                AppActorExperimentExposureRequestDTO(
                    experimentId = "exp_holdout",
                    variantId = "var_holdout",
                ),
            )
        }
    }

    @Test
    fun `exposure persistence write failure logs warning without failing exposure or user cache clear`() = runBlocking {
        val warnings = java.util.concurrent.CopyOnWriteArrayList<String>()
        val debugs = java.util.concurrent.CopyOnWriteArrayList<String>()
        val previousHandler = AppActorLogger.logHandler
        AppActorLogger.logHandler = { level, message, _, _ ->
            if (level == "warn") warnings += message
            if (level == "debug") debugs += message
        }
        try {
            val mock = mockClient(
                response = AppActorBackendHttpResponse(
                    body = AppActorExperimentsEvaluateEnvelopeDTO(
                        data = AppActorExperimentsEvaluateDataDTO(
                            assignments = mapOf(
                                "explicit_exp" to AppActorExperimentAssignmentResponseDTO(
                                    inExperiment = true,
                                    experiment = AppActorExperimentDTO(
                                        id = "exp_explicit",
                                        key = "explicit_exp",
                                        exposureMode = "explicit",
                                        shouldReportExposure = true,
                                    ),
                                    variant = AppActorExperimentVariantDTO(
                                        id = "var_treat",
                                        key = "treatment",
                                        valueType = "string",
                                        payload = JsonPrimitive("hero"),
                                    ),
                                    assignedAt = "2026-12-08T10:00:00Z",
                                ),
                            ),
                        ),
                        requestId = "req_exp_eval_blocked",
                    ),
                    statusCode = 200,
                    requestId = "req_exp_eval_blocked",
                    signatureVerified = true,
                ),
            )
            val blockedDir = File(context.noBackupFilesDir, "tests/exp-write-blocked-${UUID.randomUUID()}").apply { mkdirs() }
            File(blockedDir, "preferences").writeText("blocked")
            val manager = AppActorExperimentManager(
                backendClient = mock,
                cacheStore = createCacheStore("experiment-blocked-${UUID.randomUUID()}"),
                appVersionProvider = { "1.0.0" },
                countryProvider = { "TR" },
                context = context,
                directory = blockedDir,
            )

            manager.getAssignment("explicit_exp", "user_exp_blocked")
            delay(50)
            manager.getAssignment("explicit_exp", "user_exp_blocked")
            delay(50)

            coVerify(exactly = 1) {
                mock.postExperimentExposure(
                    "user_exp_blocked",
                    AppActorExperimentExposureRequestDTO(
                        experimentId = "exp_explicit",
                        variantId = "var_treat",
                    ),
                )
            }
            assertTrue(warnings.any { "Failed to persist reported exposures" in it })
            assertTrue(debugs.none { "Auto experiment exposure report failed" in it })

            val clearDir = File(context.noBackupFilesDir, "tests/exp-clear-blocked-${UUID.randomUUID()}")
            val clearPrefs = File(clearDir, "preferences").apply { mkdirs() }
            val clearFile = File(clearPrefs, "appactor_experiment_exposures.json")
            clearFile.writeText(
                """{"reported_keys":["user_a|exp_explicit|var_treat|2026-12-08T10:00:00Z","user_b|exp_explicit|var_treat|2026-12-08T10:00:00Z"]}""",
            )
            val clearManager = AppActorExperimentManager(
                backendClient = mock,
                cacheStore = createCacheStore("experiment-clear-blocked-${UUID.randomUUID()}"),
                appVersionProvider = { "1.0.0" },
                countryProvider = { "TR" },
                context = context,
                directory = clearDir,
            )
            assertTrue(clearFile.delete())
            assertTrue(clearFile.mkdirs())
            File(clearFile, "block").writeText("blocked")
            assertTrue(File(clearPrefs, "appactor_experiment_exposures.json.new").mkdirs())
            warnings.clear()

            clearManager.clearCache("user_a")
            assertTrue(warnings.any { "Failed to persist reported exposures" in it })
        } finally {
            AppActorLogger.logHandler = previousHandler
        }
    }

    @Test
    fun `getAssignment skips exposure on assignment-mode or non-reportable experiments and refreshes offering overrides after TTL`() = runBlocking {
        var nowMillis = 1_000_000L
        var evalCount = 0
        val mock = mockk<AppActorBackendClient>(relaxed = true)
        coEvery { mock.postExperimentExposure(any(), any()) } returns AppActorBackendHttpResponse(
            body = AppActorExperimentExposureEnvelopeDTO(
                data = AppActorExperimentExposureDataDTO(accepted = true),
                requestId = "req_exp_record",
            ),
            statusCode = 200,
            requestId = "req_exp_record",
            signatureVerified = true,
        )
        coEvery { mock.postExperimentsEvaluate(any(), any(), any()) } answers {
            evalCount += 1
            val explicitTarget = if (evalCount == 1) "off_ttl_1" else "off_ttl_2"
            AppActorBackendHttpResponse(
                body = AppActorExperimentsEvaluateEnvelopeDTO(
                    data = AppActorExperimentsEvaluateDataDTO(
                        assignments = mapOf(
                            "assignment_only_exp" to AppActorExperimentAssignmentResponseDTO(
                                inExperiment = true,
                                experiment = AppActorExperimentDTO(
                                    id = "exp_assign",
                                    key = "assignment_only_exp",
                                    exposureMode = null,
                                    shouldReportExposure = false,
                                ),
                                variant = AppActorExperimentVariantDTO(
                                    id = "var_assign",
                                    key = "treat",
                                    valueType = "string",
                                    payload = JsonPrimitive("v"),
                                ),
                                assignedAt = "2026-12-08T10:00:00Z",
                            ),
                            "explicit_not_reportable" to AppActorExperimentAssignmentResponseDTO(
                                inExperiment = true,
                                experiment = AppActorExperimentDTO(
                                    id = "exp_rolled_out",
                                    key = "explicit_not_reportable",
                                    exposureMode = "explicit",
                                    shouldReportExposure = false,
                                ),
                                variant = AppActorExperimentVariantDTO(
                                    id = "var_rolled_out",
                                    key = "treat",
                                    valueType = "string",
                                    payload = JsonPrimitive("v"),
                                ),
                                assignedAt = "2026-12-08T10:00:00Z",
                            ),
                            "offering_exp" to AppActorExperimentAssignmentResponseDTO(
                                inExperiment = true,
                                experiment = AppActorExperimentDTO(
                                    id = "exp_offering",
                                    key = "offering_exp",
                                    exposureMode = "explicit",
                                    shouldReportExposure = true,
                                ),
                                variant = AppActorExperimentVariantDTO(
                                    id = "var_off_$evalCount",
                                    key = "treat_$evalCount",
                                    valueType = "string",
                                    payload = JsonPrimitive("hero"),
                                    target = AppActorExperimentTargetDTO(
                                        type = "offering",
                                        offeringId = explicitTarget,
                                    ),
                                ),
                                assignedAt = "2026-12-08T10:00:00Z",
                            ),
                        ),
                    ),
                    requestId = "req_eval_$evalCount",
                ),
                statusCode = 200,
                requestId = "req_eval_$evalCount",
                signatureVerified = true,
            )
        }

        val manager = createManager(mock, dateProviderMillis = { nowMillis })

        manager.refreshIfNeededForOfferingOverride("user_ttl_1")
        assertEquals("off_ttl_1", (manager.activeOfferingOverride("user_ttl_1")?.target as AppActorExperimentTarget.Offering).offeringId)

        // getAssignment on assignment-mode or shouldReportExposure=false experiments must not report exposure.
        manager.getAssignment("assignment_only_exp", "user_ttl_1")
        manager.getAssignment("explicit_not_reportable", "user_ttl_1")
        delay(50)
        coVerify(exactly = 0) { mock.postExperimentExposure(any(), any()) }

        // Within 5m TTL, refreshIfNeededForOfferingOverride skips backend call.
        nowMillis += 60_000L
        manager.refreshIfNeededForOfferingOverride("user_ttl_1")
        assertEquals(1, evalCount)

        // Offering override exposure auto-reports once for active explicit-exposure experiment.
        manager.reportOfferingOverrideExposureIfNeeded("user_ttl_1", "off_ttl_1")
        delay(50)
        manager.reportOfferingOverrideExposureIfNeeded("user_ttl_1", "off_ttl_1")
        delay(50)
        coVerify(exactly = 1) {
            mock.postExperimentExposure(
                "user_ttl_1",
                AppActorExperimentExposureRequestDTO(
                    experimentId = "exp_offering",
                    variantId = "var_off_1",
                ),
            )
        }

        // After 5m TTL expires, refreshIfNeededForOfferingOverride re-evaluates cleanly.
        nowMillis += 5 * 60_000L
        manager.refreshIfNeededForOfferingOverride("user_ttl_1")
        assertEquals(2, evalCount)
        assertEquals("off_ttl_2", (manager.activeOfferingOverride("user_ttl_1")?.target as AppActorExperimentTarget.Offering).offeringId)
    }

    @Test
    fun `experiment manager persists sticky token from evaluate and propagates it on subsequent evaluate and exposure calls`() = runBlocking {
        var nowMillis = 2_000_000L
        val evaluateStickyTokens = mutableListOf<String?>()
        val exposureStickyTokens = mutableListOf<String?>()
        val cacheStore = createCacheStore("experiment-sticky-prop-${UUID.randomUUID()}")
        val mock = mockk<AppActorBackendClient>(relaxed = true)

        coEvery { mock.postExperimentsEvaluate(any(), any(), any(), any()) } answers {
            val incoming = arg<String?>(3)
            evaluateStickyTokens += incoming
            val nextToken = if (evaluateStickyTokens.size == 1) "v1.tok.first" else "v1.tok.second"
            AppActorBackendHttpResponse(
                body = AppActorExperimentsEvaluateEnvelopeDTO(
                    data = AppActorExperimentsEvaluateDataDTO(
                        assignments = mapOf(
                            "paywall_exp" to AppActorExperimentAssignmentResponseDTO(
                                inExperiment = true,
                                experiment = AppActorExperimentDTO(
                                    id = "exp_sticky_1",
                                    key = "paywall_exp",
                                    exposureMode = "explicit",
                                    shouldReportExposure = true,
                                ),
                                variant = AppActorExperimentVariantDTO(
                                    id = "var_sticky_1",
                                    key = "treat",
                                    valueType = "string",
                                    payload = JsonPrimitive("hero"),
                                ),
                                assignedAt = "2026-12-11T10:00:00Z",
                            ),
                        ),
                    ),
                    requestId = "req_sticky_eval_${evaluateStickyTokens.size}",
                ),
                statusCode = 200,
                requestId = "req_sticky_eval_${evaluateStickyTokens.size}",
                signatureVerified = true,
                experimentStickyToken = nextToken,
            )
        }
        coEvery { mock.postExperimentExposure(any(), any(), any()) } answers {
            exposureStickyTokens += arg<String?>(2)
            AppActorBackendHttpResponse(
                body = AppActorExperimentExposureEnvelopeDTO(data = AppActorExperimentExposureDataDTO(accepted = true)),
                statusCode = 200,
                requestId = "req_sticky_exp",
                signatureVerified = true,
            )
        }

        val manager = createManager(mock, cacheStore = cacheStore, dateProviderMillis = { nowMillis })
        val first = manager.getAssignment("paywall_exp", "user_sticky_1")
        assertEquals("treat", first?.variantKey)
        delay(50)

        assertEquals(listOf<String?>(null), evaluateStickyTokens)
        assertEquals(listOf<String?>("v1.tok.first"), exposureStickyTokens)
        assertEquals("v1.tok.first", manager.stickyTokenFor("user_sticky_1"))

        // Advance past 5m TTL -> next evaluate must send persisted v1.tok.first and update to v1.tok.second.
        nowMillis += 6 * 60_000L
        manager.getAssignment("paywall_exp", "user_sticky_1")
        assertEquals(listOf(null, "v1.tok.first"), evaluateStickyTokens)
        assertEquals("v1.tok.second", manager.stickyTokenFor("user_sticky_1"))

        // Fresh manager backed by same cache store loads sticky token from disk.
        val reloadedManager = createManager(mock, cacheStore = cacheStore, dateProviderMillis = { nowMillis })
        assertEquals("v1.tok.second", reloadedManager.stickyTokenFor("user_sticky_1"))
    }

    @Test
    fun `sticky token storage is isolated per apiKey and appUserId and fails open by deleting invalid entries`() {
        val dir = File(context.cacheDir, "tests/sticky-scope-${UUID.randomUUID()}")
        val eTagManager = AppActorETagManager(
            diskStore = AppActorCacheDiskStore(context, dir),
            responseVerificationEnabled = false,
        )
        val storeAppA = AppActorExperimentCacheStore(eTagManager, apiKeyHash = AppActorCacheResource.apiKeyScopeHash("pk_app_a"))
        val storeAppB = AppActorExperimentCacheStore(eTagManager, apiKeyHash = AppActorCacheResource.apiKeyScopeHash("pk_app_b"))

        storeAppA.saveStickyToken("user_1", "v1.appA.user1", verified = true)
        storeAppA.saveStickyToken("user_2", "v1.appA.user2", verified = true)
        storeAppB.saveStickyToken("user_1", "v1.appB.user1", verified = true)

        assertEquals("v1.appA.user1", storeAppA.loadStickyToken("user_1"))
        assertEquals("v1.appA.user2", storeAppA.loadStickyToken("user_2"))
        assertEquals("v1.appB.user1", storeAppB.loadStickyToken("user_1"))

        // Corrupt/oversized or non-ASCII entries on disk are deleted fail-open on load.
        val oversizedResource = AppActorCacheResource.ExperimentSticky(
            apiKeyHash = AppActorCacheResource.apiKeyScopeHash("pk_app_a"),
            appUserId = "user_corrupt_len",
        )
        eTagManager.storeFresh(oversizedResource, "z".repeat(4097), eTag = null, verified = true)
        assertNull(storeAppA.loadStickyToken("user_corrupt_len"))
        assertNull(eTagManager.cached(oversizedResource))

        val nonAsciiResource = AppActorCacheResource.ExperimentSticky(
            apiKeyHash = AppActorCacheResource.apiKeyScopeHash("pk_app_a"),
            appUserId = "user_corrupt_ascii",
        )
        eTagManager.storeFresh(nonAsciiResource, "v1.bad.é", eTag = null, verified = true)
        assertNull(storeAppA.loadStickyToken("user_corrupt_ascii"))
        assertNull(eTagManager.cached(nonAsciiResource))

        // Clearing one user leaves others intact; clearAllStickyTokens removes all.
        storeAppA.clearStickyToken("user_1")
        assertNull(storeAppA.loadStickyToken("user_1"))
        assertEquals("v1.appA.user2", storeAppA.loadStickyToken("user_2"))

        storeAppA.clearAllStickyTokens()
        assertNull(storeAppA.loadStickyToken("user_2"))
        assertNull(storeAppB.loadStickyToken("user_1"))
    }

    @Test
    fun `clearCache during in-flight evaluate prevents stale sticky token overwrite via cacheGeneration guard`() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val unblock = CompletableDeferred<Unit>()
        val cacheStore = createCacheStore("experiment-sticky-gen-${UUID.randomUUID()}")
        val mock = mockk<AppActorBackendClient>(relaxed = true)
        coEvery { mock.postExperimentsEvaluate(any(), any(), any(), any()) } coAnswers {
            started.complete(Unit)
            unblock.await()
            AppActorBackendHttpResponse(
                body = AppActorExperimentsEvaluateEnvelopeDTO(
                    data = AppActorExperimentsEvaluateDataDTO(
                        assignments = mapOf("paywall_copy" to sampleAssignmentDto()),
                    ),
                    requestId = "req_stale_sticky",
                ),
                statusCode = 200,
                requestId = "req_stale_sticky",
                signatureVerified = true,
                experimentStickyToken = "v1.stale.must_not_persist",
            )
        }
        val manager = createManager(mock, cacheStore = cacheStore)

        val failure = async {
            runCatching { manager.getAssignment("paywall_copy", "user_race_1") }.exceptionOrNull()
        }

        started.await()
        manager.clearCache("user_race_1")
        unblock.complete(Unit)

        assertTrue(failure.await() is CancellationException)
        assertNull(manager.stickyTokenFor("user_race_1"))
        assertNull(cacheStore.loadStickyToken("user_race_1"))
    }

    @Test
    fun negativeCacheSurvivesRestartUntilTtlActivationOrContextChange() = runBlocking {
        var now = 1710000000000L
        var country = "TR"
        val store = createCacheStore("negative")
        val client = mockClient(AppActorBackendHttpResponse(
            AppActorExperimentsEvaluateEnvelopeDTO(AppActorExperimentsEvaluateDataDTO(
                hasActiveExperiments = false, revision = "none",
            )), 200, signatureVerified = true, experiments = AppActorExperimentSummaryDTO(negativeTtlSeconds = 10),
        ))
        fun cold() = AppActorExperimentManager(client, store, { "1" }, { country }, { now })
        cold().refreshIfNeededForOfferingOverride("u")
        now += 9999L
        val manager = cold()
        manager.refreshIfNeededForOfferingOverride("u")
        coVerify(exactly = 1) { client.postExperimentsEvaluate(any(), any(), any()) }
        now++
        manager.refreshIfNeededForOfferingOverride("u")
        country = "US"
        manager.getAssignment("test", "u")
        coVerify(exactly = 3) { client.postExperimentsEvaluate(any(), any(), any()) }
        manager.observeCatalog("u", AppActorExperimentSummaryDTO(false, "none"), true)
        now += 899_999
        cold().refreshIfNeededForOfferingOverride("u")
        coVerify(exactly = 3) { client.postExperimentsEvaluate(any(), any(), any()) }
        manager.observeCatalog("u", AppActorExperimentSummaryDTO(true, "none"), true)
        manager.refreshIfNeededForOfferingOverride("u")
        coVerify(exactly = 4) { client.postExperimentsEvaluate(any(), any(), any()) }
    }

    @Test
    fun assignedLockRequiresMatchingRevisionIdentityAndSortedEntitlements() = runBlocking {
        var now = 1710000000000L
        var version = "1"
        var entitlements = setOf("b", "a")
        val store = createCacheStore("lock")
        val client = mockClient(successBatchResponse())
        fun cold() = AppActorExperimentManager(
            client, store, { version }, { "TR" }, { now }, activeEntitlements = { entitlements },
        )
        val first = cold()
        first.observeCatalog("u", AppActorExperimentSummaryDTO(true, "r1"), true)
        first.refreshIfNeededForOfferingOverride("u")
        entitlements = setOf("a", "b")
        now += 86_399_999
        val manager = cold()
        manager.refreshIfNeededForOfferingOverride("u")
        assertEquals("variant_b", manager.getAssignment("paywall_copy", "u")?.variantKey)
        coVerify(exactly = 1) { client.postExperimentsEvaluate(any(), any(), any()) }
        now++
        manager.refreshIfNeededForOfferingOverride("u")
        manager.observeCatalog("u", AppActorExperimentSummaryDTO(true, "r2"), true)
        manager.refreshIfNeededForOfferingOverride("u")
        entitlements = setOf("a")
        manager.refreshIfNeededForOfferingOverride("u")
        version = "2"
        manager.refreshIfNeededForOfferingOverride("u")
        manager.invalidateIdentity()
        manager.refreshIfNeededForOfferingOverride("u")
        manager.refreshIfNeededForOfferingOverride("new")
        coVerify(exactly = 7) { client.postExperimentsEvaluate(any(), any(), any()) }
    }

    @Test
    fun verifiedEvaluateClearDropsStickyTokenFromMemoryAndDisk() = runBlocking {
        val store = createCacheStore("sticky-clear")
        val client = mockClient()
        val manager = createManager(client, store)
        manager.adoptStickyToken("u", "old", verified = true)
        for (verified in listOf(false, true)) {
            coEvery { client.postExperimentsEvaluate("u", any(), any(), "old") } returns successBatchResponse().copy(
                signatureVerified = verified,
                experimentStickyAction = AppActorExperimentStickyAction.Clear,
            )
            manager.refresh("u")
            val expected = if (verified) null else "old"
            assertEquals(expected, manager.stickyTokenFor("u"))
            assertEquals(expected, store.loadStickyToken("u"))
        }
    }

    @Test
    fun offlineCacheStopsAtSevenDaysForBatchAndSingleReads() = runBlocking {
        var now = 1_710_000_000_000L
        val store = createCacheStore("offline-age")
        createManager(mockClient(successBatchResponse()), store) { now }.refresh("u")
        val client = mockClient(throwable = AppActorBackendException.Http(503))
        val manager = createManager(client, store) { now }
        now += 7L * 86_400_000
        assertEquals("variant_b", manager.getAssignment("paywall_copy", "u")?.variantKey)
        now++
        assertNull(manager.cachedAssignment("paywall_copy", "u"))
        val batchError = runCatching { manager.refresh("u") }.exceptionOrNull()
        assertEquals(503, (batchError as AppActorError.Server).statusCode)
        val readError = runCatching { manager.getAssignment("paywall_copy", "u") }.exceptionOrNull()
        assertEquals(503, (readError as AppActorError.Server).statusCode)
        coEvery { client.postExperimentsEvaluate(any(), any(), any()) } throws UnsupportedOperationException()
        coEvery { client.postExperimentAssignment(any(), any(), any(), any()) } throws AppActorBackendException.Http(503)
        val legacyError = runCatching { manager.getAssignment("paywall_copy", "u") }.exceptionOrNull()
        assertEquals(503, (legacyError as AppActorError.Server).statusCode)
    }

    @Test
    fun exposureQueueSurvivesRestartAndSigned404IsTerminal() = runBlocking {
        val sample = sampleAssignmentDto().copy(
            experiment = AppActorExperimentDTO("id", "key", "explicit", true),
            exposureToken = "overflow-token",
        )
        val client = mockClient(AppActorBackendHttpResponse(
            AppActorExperimentsEvaluateEnvelopeDTO(AppActorExperimentsEvaluateDataDTO(mapOf("key" to sample))), 200,
        ))
        val tokens = mutableListOf<String?>()
        coEvery { client.postExperimentExposure(any(), any(), any()) } coAnswers {
            tokens += arg<AppActorExperimentExposureRequestDTO>(1).exposureToken
            when (tokens.size) {
                1 -> AppActorBackendHttpResponse(AppActorExperimentExposureEnvelopeDTO(accepted = false), 202)
                2 -> AppActorBackendHttpResponse(AppActorExperimentExposureEnvelopeDTO(
                    data = AppActorExperimentExposureDataDTO(false)), 200)
                3 -> throw AppActorBackendException.Http(503)
                4 -> throw AppActorBackendException.Http(429)
                5 -> throw IOException("offline")
                6 -> throw AppActorBackendException.Http(404, signatureVerified = false)
                else -> throw AppActorBackendException.Http(404, signatureVerified = true)
            }
        }
        val store = createCacheStore("retry")
        fun cold() = AppActorExperimentManager(client, store, { "1" }, { "TR" },
            backgroundScope = CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined), context = context)
        cold().refresh("u")
        val assignment = requireNotNull(cold().cachedAssignment("key", "u"))
        assertEquals("overflow-token", assignment.exposureToken)
        assertEquals(false, cold().reportExposureIfNeeded("u", assignment))
        cold().getAssignment("key", "u") // Automatic reads leave queued reports for a retry.
        cold().drainExposures("another")
        assertEquals(1, tokens.size)
        repeat(8) { cold().drainExposures("u") }
        cold().getAssignment("key", "u")
        assertEquals(List(7) { "overflow-token" }, tokens)
    }

    @Test
    fun assignmentOnlyClearsPreservePersistedRetriesAndDedupUntilLogout() = runBlocking {
        val client = mockClient(successBatchResponse())
        val store = createCacheStore("exposure-clear")
        val manager = createManager(client, store)
        val reported = manager.refresh("u").getValue("paywall_copy").copy(
            exposureMode = "explicit", shouldReportExposure = true,
        )
        val queued = reported.copy(variantId = "queued")
        val accepted = AppActorBackendHttpResponse(AppActorExperimentExposureEnvelopeDTO(accepted = true), 200)
        coEvery { client.postExperimentExposure(any(), any(), any()) } returns accepted andThenThrows
            IOException("offline") andThen accepted
        assertTrue(manager.reportExposureIfNeeded("u", reported))
        assertEquals(false, manager.reportExposureIfNeeded("u", queued))
        manager.clearCache("u", clearStickyToken = false)
        assertNull(manager.cachedAssignment("paywall_copy", "u"))
        manager.clearCache(null, clearStickyToken = false)

        val restarted = createManager(client, store)
        restarted.drainExposures("u")
        assertEquals(false, restarted.reportExposureIfNeeded("u", reported))
        assertEquals(false, restarted.reportExposureIfNeeded("u", queued))
        coVerify(exactly = 3) { client.postExperimentExposure("u", any(), any()) }

        coEvery { client.postExperimentExposure(any(), any(), any()) } throws IOException("offline") andThen accepted
        assertEquals(false, restarted.reportExposureIfNeeded("u", queued.copy(variantId = "another")))
        restarted.clearCache("u", clearStickyToken = true)
        val afterLogout = createManager(client, store)
        afterLogout.drainExposures("u")
        assertTrue(afterLogout.reportExposureIfNeeded("u", reported))
        coVerify(exactly = 5) { client.postExperimentExposure("u", any(), any()) }
    }

    @Test
    fun exposureQueueEvictsOldestExpiresAndClearsOnLogout() = runBlocking {
        var now = 1710000000000L
        val assignments = (1..51).associate { id ->
            "$id" to sampleAssignmentDto().copy(experiment = AppActorExperimentDTO("$id", "$id", "explicit", true))
        }
        val client = mockClient(AppActorBackendHttpResponse(
            AppActorExperimentsEvaluateEnvelopeDTO(AppActorExperimentsEvaluateDataDTO(assignments)), 200,
        ))
        val calls = mutableListOf<String>()
        var accept = false
        coEvery { client.postExperimentExposure(any(), any(), any()) } coAnswers {
            calls += arg<AppActorExperimentExposureRequestDTO>(1).experimentId
            AppActorBackendHttpResponse(AppActorExperimentExposureEnvelopeDTO(accepted = accept), 202)
        }
        val store = createCacheStore("bounded")
        fun cold() = AppActorExperimentManager(client, store, { "1" }, { "TR" }, { now },
            backgroundScope = CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined), context = context)
        val manager = cold()
        for (id in assignments.keys) manager.getAssignment(id, "u")
        calls.clear()
        accept = true
        cold().drainExposures("u")
        cold().drainExposures("u")
        cold().getAssignment("2", "u")
        assertEquals((2..51).map { "$it" }, calls)
        accept = false
        cold().getAssignment("1", "u")
        now += 7 * 86400000L
        cold().drainExposures("u")
        assertEquals(51, calls.size)
        cold().getAssignment("1", "u")
        cold().clearCache("u")
        cold().drainExposures("u")
        assertEquals(52, calls.size)
    }

    private fun successBatchResponse(): AppActorBackendHttpResponse<AppActorExperimentsEvaluateEnvelopeDTO> {
        return AppActorBackendHttpResponse(
            body = AppActorExperimentsEvaluateEnvelopeDTO(
                data = AppActorExperimentsEvaluateDataDTO(
                    assignments = mapOf("paywall_copy" to sampleAssignmentDto()),
                ),
                requestId = "req_exp_001",
            ),
            statusCode = 200,
            requestId = "req_exp_001",
            signatureVerified = true,
        )
    }

    private fun createManager(
        backendClient: AppActorBackendClient,
        cacheStore: AppActorExperimentCacheStore = createCacheStore("experiment-${UUID.randomUUID()}"),
        dateProviderMillis: () -> Long = { System.currentTimeMillis() },
    ): AppActorExperimentManager {
        return AppActorExperimentManager(
            backendClient = backendClient,
            cacheStore = cacheStore,
            appVersionProvider = { "1.0.0" },
            countryProvider = { "TR" },
            dateProviderMillis = dateProviderMillis,
            context = context,
        )
    }

    private fun createCacheStore(name: String): AppActorExperimentCacheStore {
        return AppActorExperimentCacheStore(
            AppActorETagManager(
                diskStore = AppActorCacheDiskStore(
                    context,
                    File(context.cacheDir, "tests/$name")
                ),
                responseVerificationEnabled = false,
            )
        )
    }

    private fun sampleAssignmentDto(): AppActorExperimentAssignmentResponseDTO {
        return AppActorExperimentAssignmentResponseDTO(
            inExperiment = true,
            experiment = AppActorExperimentDTO(
                id = "exp_001",
                key = "paywall_copy",
            ),
            variant = AppActorExperimentVariantDTO(
                id = "var_002",
                key = "variant_b",
                valueType = "string",
                payload = JsonPrimitive("new_copy"),
            ),
            assignedAt = "2026-03-14T12:00:00Z",
        )
    }
}
