package com.appactor.android.api

import com.appactor.android.backend.client.AppActorBackendException
import com.appactor.android.backend.client.AppActorBackendHttpResponse
import com.appactor.android.backend.client.AppActorBackendJson
import com.appactor.android.backend.client.AppActorExperimentStickyAction
import com.appactor.android.backend.dto.AppActorCustomerDTO
import com.appactor.android.backend.dto.AppActorExperimentExposureEnvelopeDTO
import com.appactor.android.backend.dto.AppActorExperimentSummaryDTO
import com.appactor.android.backend.dto.AppActorExperimentsEvaluateEnvelopeDTO
import com.appactor.android.backend.dto.AppActorLoginResponseDTO
import com.appactor.android.billing.AppActorStoreProduct
import com.appactor.android.billing.AppActorStoreProductRequest
import com.appactor.android.cache.AppActorExperimentCacheStore
import com.appactor.android.cache.AppActorOfferingsCacheStore
import com.appactor.android.cache.AppActorRemoteConfigsCacheStore
import com.appactor.android.internal.runtime.AppActorRuntimeState
import com.appactor.android.internal.runtime.createRuntimeState
import com.appactor.android.models.AppActorError
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.IOException
import java.net.SocketTimeoutException

@RunWith(RobolectricTestRunner::class)
class AppActorExperimentParityTests {
    private lateinit var runtime: AppActorRuntimeState

    @Before
    fun setUp() {
        resetApiTestState()
        // Install the real managers without starting a background evaluation.
        runtime = createRuntimeState(appUserId = "source")
        AppActor::class.java.getDeclaredField("runtime").apply {
            isAccessible = true
            set(AppActor, runtime)
        }
        mockkObject(runtime.backendClient)
    }

    @After
    fun tearDown() = runBlocking {
        AppActor.reset()
        unmockkObject(runtime.backendClient)
    }

    private fun evaluation(holdout: Boolean = false) =
        AppActorBackendJson.instance.decodeFromString<AppActorExperimentsEvaluateEnvelopeDTO>(
            """{"data":{"assignments":{"key":{
                "inExperiment":true,"assignedAt":"now","exposureToken":"proof",
                "experiment":{"id":"id","key":"key","exposureMode":"explicit","shouldReportExposure":true},
                "variant":{"id":"v","key":"v","payload":{},"isHoldout":$holdout}
            }}}}""",
        )

    private fun cacheOfferings() {
        val payload = requireNotNull(javaClass.classLoader?.getResource("fixtures/backend/offerings_android_sample.json"))
        AppActorOfferingsCacheStore(runtime.eTagManager).save(payload.readText(), eTag = null, verified = true)
        coEvery { runtime.storeAdapter.queryProductDetails(any()) } answers {
            firstArg<List<AppActorStoreProductRequest>>().map {
                AppActorStoreProduct(it.productId, it.productType, it.basePlanId, it.offerId, sourceRequest = it)
            }
        }
    }

    @Test
    fun cachedOfferingsAwaitColdHoldoutAndReuseFreshEvaluation() = runBlocking {
        cacheOfferings()
        val baseline = runtime.offeringsManager.getOfferings()
        assertEquals("main", baseline.current?.offeringKey)
        val release = CompletableDeferred<Unit>()
        coEvery { runtime.backendClient.postExperimentsEvaluate(any(), any(), any(), any()) } coAnswers {
            release.await()
            AppActorBackendHttpResponse(evaluation(holdout = true), 200)
        }

        val pending = async(start = CoroutineStart.UNDISPATCHED) { AppActor.offerings() }
        assertFalse(pending.isCompleted)
        release.complete(Unit)
        val suppressed = pending.await()
        assertNull(suppressed.current)
        assertTrue(suppressed.all.isEmpty())
        assertEquals(baseline.productEntitlements, suppressed.productEntitlements)
        assertEquals(suppressed, AppActor.offerings())
        coVerify(exactly = 1) { runtime.backendClient.postExperimentsEvaluate(any(), any(), any(), any()) }
        coVerify(exactly = 0) { runtime.backendClient.getOfferings(any()) }
    }

    @Test
    fun diskOfferingsSkipFreshNegativeBatchAndFailOpenWhenStaleEvaluationTimesOut() = runBlocking {
        cacheOfferings()
        coEvery { runtime.backendClient.postExperimentsEvaluate(any(), any(), any(), any()) } throws
            SocketTimeoutException("offline")
        val inactive = AppActorExperimentSummaryDTO(hasActive = false)
        runtime.experimentManager.observeCatalog("source", inactive, verified = true)
        val cached = AppActor.offerings()
        assertEquals("main", cached.current?.offeringKey)
        coVerify(exactly = 0) { runtime.backendClient.postExperimentsEvaluate(any(), any(), any(), any()) }

        runtime.experimentManager.observeCatalog("source", inactive.copy(negativeTtlSeconds = 0), verified = true)
        assertEquals(cached, AppActor.offerings())
        coVerify(exactly = 1) { runtime.backendClient.postExperimentsEvaluate(any(), any(), any(), any()) }
        coVerify(exactly = 0) { runtime.backendClient.getOfferings(any()) }
    }

    @Test
    fun manualExposureUsesCachedAssignmentWithoutEnrollingAndDeduplicatesBothOverloads() = runBlocking {
        coEvery { runtime.backendClient.postExperimentsEvaluate(any(), any(), any(), any()) } returns
            AppActorBackendHttpResponse(evaluation(), 200)
        coEvery { runtime.backendClient.postExperimentExposure(any(), any(), any()) } throws IOException("offline") andThen
            AppActorBackendHttpResponse(AppActorExperimentExposureEnvelopeDTO(accepted = true), 200)

        assertTrue(runCatching { AppActor.trackExposure(" ") }.exceptionOrNull() is AppActorError.InvalidConfiguration)
        assertFalse(AppActor.trackExposure("key"))
        val assignment = runtime.experimentManager.refresh("source").getValue("key")
        assertFalse(AppActor.trackExposure(assignment))
        assertTrue(AppActor.trackExposure("key"))
        runtime.experimentManager.drainExposures("source")
        assertFalse(AppActor.trackExposure(assignment))
        assertFalse(AppActor.trackExposure(assignment.copy(variantId = "control", isHoldout = true)))
        assertFalse(AppActor.trackExposure(assignment.copy(variantId = "auto", exposureMode = "assignment")))
        assertTrue(AppActor.trackExposure(assignment.copy(variantId = "other")))
        coVerify(exactly = 1) { runtime.backendClient.postExperimentsEvaluate(any(), any(), any(), any()) }
        coVerify(exactly = 3) { runtime.backendClient.postExperimentExposure("source", any(), any()) }
    }

    @Test
    fun manualExposureReturnsFalseForHttpFailuresAndPropagatesCancellation() = runBlocking {
        coEvery { runtime.backendClient.postExperimentsEvaluate(any(), any(), any(), any()) } returns
            AppActorBackendHttpResponse(evaluation(), 200)
        val assignment = runtime.experimentManager.refresh("source").getValue("key")
        coEvery { runtime.backendClient.postExperimentExposure(any(), any(), any()) } throws
            AppActorBackendException.Http(500) andThenThrows
            AppActorBackendException.Http(400, signatureVerified = true) andThenThrows CancellationException("cancelled")

        assertFalse(AppActor.trackExposure("key"))
        assertFalse(AppActor.trackExposure(assignment))
        assertTrue(runCatching { AppActor.trackExposure("key") }.exceptionOrNull() is CancellationException)
        coVerify(exactly = 3) { runtime.backendClient.postExperimentExposure("source", any(), any()) }
    }

    @Test
    fun sameUserLoginRetainsQueuedAndReportedExposures() = runBlocking {
        coEvery { runtime.backendClient.postExperimentsEvaluate(any(), any(), any(), any()) } returns
            AppActorBackendHttpResponse(evaluation(), 200)
        val assignment = runtime.experimentManager.refresh("source").getValue("key")
        val queued = assignment.copy(variantId = "queued")
        coEvery { runtime.backendClient.postExperimentExposure(any(), any(), any()) } throws IOException("offline") andThen
            AppActorBackendHttpResponse(AppActorExperimentExposureEnvelopeDTO(accepted = true), 200)
        coEvery { runtime.backendClient.login(any(), null) } returns AppActorBackendHttpResponse(
            AppActorLoginResponseDTO(appUserId = "source", customer = AppActorCustomerDTO()), 200, signatureVerified = true,
        )
        coEvery { runtime.backendClient.patchUserAttributes(any(), any()) } returns AppActorBackendHttpResponse(Unit, 204)

        assertFalse(AppActor.trackExposure(queued))
        assertTrue(AppActor.trackExposure(assignment))
        AppActor.logIn("source")
        runtime.experimentManager.drainExposures("source")
        assertFalse(AppActor.trackExposure(assignment))
        assertFalse(AppActor.trackExposure(queued))
        coVerify(exactly = 2) { runtime.backendClient.postExperimentExposure("source", match { it.variantId == "queued" }, any()) }
        coVerify(exactly = 1) { runtime.backendClient.postExperimentExposure("source", match { it.variantId == "v" }, any()) }
    }

    @Test
    fun loginClearsBothCachesAndPreservesTargetTokenUntilVerifiedClear() = runBlocking {
        val configs = AppActorRemoteConfigsCacheStore(runtime.eTagManager)
        val experiments = AppActorExperimentCacheStore(runtime.eTagManager)
        for (user in listOf("source", "target")) {
            configs.save(user, payload = "{}", eTag = null, verified = true)
            experiments.save(user, "{}", verified = true)
            runtime.experimentManager.adoptStickyToken(user, "token-$user", verified = true)
        }
        val login = AppActorBackendHttpResponse(
            AppActorLoginResponseDTO(appUserId = "target", customer = AppActorCustomerDTO()),
            200, signatureVerified = true,
        )
        coEvery { runtime.backendClient.login(any(), null) } returnsMany listOf(
            login.copy(experimentStickyToken = "legacy"),
            login.copy(experimentStickyToken = "updated", experimentStickyAction = AppActorExperimentStickyAction.Replace),
            login.copy(experimentStickyAction = AppActorExperimentStickyAction.Clear),
        )
        coEvery { runtime.backendClient.patchUserAttributes(any(), any()) } returns AppActorBackendHttpResponse(Unit, 204)
        AppActor.logIn("alias")
        for (user in listOf("source", "target")) {
            assertNull(configs.load(user))
            assertNull(experiments.load(user))
        }
        assertNull(runtime.experimentManager.stickyTokenFor("source"))
        assertEquals("token-target", runtime.experimentManager.stickyTokenFor("target"))
        AppActor.logIn("target")
        assertEquals("updated", runtime.experimentManager.stickyTokenFor("target"))
        AppActor.logIn("target")
        assertNull(runtime.experimentManager.stickyTokenFor("target"))
    }
}
