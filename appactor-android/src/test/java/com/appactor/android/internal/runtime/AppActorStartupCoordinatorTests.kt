package com.appactor.android.internal.runtime

import com.appactor.android.billing.AppActorStorePurchase
import com.appactor.android.managers.AppActorPlayPricesMetrics
import com.appactor.android.models.AppActorCustomerInfo
import com.appactor.android.models.AppActorDebugCategory
import com.appactor.android.models.AppActorDiagnosticsDataSource
import com.appactor.android.models.AppActorLogLevel
import com.appactor.android.pipeline.AppActorLifecycleSyncResult
import com.appactor.android.pipeline.AppActorPurchaseUpdateProcessingResult
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
class AppActorStartupCoordinatorTests {

    private fun awaitCondition(timeoutMs: Long = 2000, condition: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return true
            Thread.sleep(10)
        }
        return condition()
    }

    @Before
    fun setUp() {
        clearRuntimeTestStorage()
    }

    @Test
    fun verifiedFreshCustomerSkipsOnlyAutomaticCustomerFetch() = runBlocking {
        val user = "appactor-anon-test"
        val runtime = createRuntimeState(appUserId = user)
        val envelope = com.appactor.android.backend.dto.AppActorCustomerEnvelopeDTO(
            appUserId = user, customer = com.appactor.android.backend.dto.AppActorCustomerDTO(),
        )
        runtime.customerManager.seedEnvelope(user, envelope, "tag", true, emptyMap())
        runtime.experimentManager.observeCatalog(
            user, com.appactor.android.backend.dto.AppActorExperimentSummaryDTO(false, "none"), true,
        )
        val host = RecordingStartupHost(runtime)
        AppActorStartupCoordinator(host).start(runtime).bootstrapCompletionJob?.join()
        assertTrue(host.operationOrder.contains("sync"))
        assertTrue(host.operationOrder.contains("dead_letter_retry"))
        assertFalse(host.operationOrder.contains("customer"))
        assertTrue(runtime.canSkipCustomerPoll(user))
        val queue = io.mockk.mockk<com.appactor.android.storage.AppActorReceiptQueueStore>(relaxed = true)
        io.mockk.every { queue.pendingCount() } returns 1
        assertFalse(runtime.copy(receiptQueueStore = queue).canSkipCustomerPoll(user))
        runtime.customerManager.resetFreshness(user)
        assertFalse(runtime.canSkipCustomerPoll(user))
        runtime.scope.cancel()
    }

    @Test
    fun `startup bootstraps without an identify readiness phase`() = runBlocking {
        val runtime = createRuntimeState(
            options = runtimeTestOptions(),
        )
        val host = RecordingStartupHost(runtime).apply {
            deferredStepsExpected = CountDownLatch(4)
        }
        val coordinator = AppActorStartupCoordinator(host)

        val handles = coordinator.start(runtime)
        handles.bootstrapCompletionJob?.join()

        assertTrue(host.deferredStepsExpected!!.await(5, TimeUnit.SECONDS))
        val order = host.operationOrder.toList()
        assertTrue(order.contains("offerings"))
        assertTrue(order.contains("sync"))
        assertTrue(order.contains("dead_letter_retry"))
        assertTrue(order.contains("customer"))
        assertTrue("sync must come before dead_letter_retry", order.indexOf("sync") < order.indexOf("dead_letter_retry"))
        assertTrue("dead_letter_retry must come before customer", order.indexOf("dead_letter_retry") < order.indexOf("customer"))
        runtime.scope.cancel()
    }

    @Test
    fun `offline seed phase runs before the customer refresh`() = runBlocking {
        val runtime = createRuntimeState(
            options = runtimeTestOptions(),
        )
        val host = RecordingStartupHost(runtime).apply {
            deferredStepsExpected = CountDownLatch(4)
        }
        val coordinator = AppActorStartupCoordinator(host)

        val handles = coordinator.start(runtime)
        handles.bootstrapCompletionJob?.join()

        val order = host.operationOrder.toList()
        assertEquals(1, host.seedOfflineCount.get())
        assertTrue(order.contains("offline_seed"))
        assertTrue(
            "offline_seed must come before customer",
            order.indexOf("offline_seed") < order.indexOf("customer"),
        )
        runtime.scope.cancel()
    }

    @Test
    fun `bootstrap completion does not wait for offerings prefetch warmup`() = runBlocking {
        val runtime = createRuntimeState(
            options = runtimeTestOptions(),
        )
        val host = RecordingStartupHost(runtime).apply {
            deferredStepsExpected = CountDownLatch(3)
            offeringsPrefetchStarted = CountDownLatch(1)
            releaseOfferingsPrefetch = CountDownLatch(1)
            offeringsPrefetchFinished = CountDownLatch(1)
        }
        val coordinator = AppActorStartupCoordinator(host)

        val handles = coordinator.start(runtime)

        assertTrue(host.offeringsPrefetchStarted!!.await(5, TimeUnit.SECONDS))
        assertTrue(host.deferredStepsExpected!!.await(5, TimeUnit.SECONDS))
        withTimeout(5_000L) {
            handles.bootstrapCompletionJob?.join()
        }

        val order = host.operationOrder.toList()
        assertTrue(order.contains("sync"))
        assertTrue(order.contains("dead_letter_retry"))
        assertTrue(order.contains("customer"))
        assertFalse(host.offeringsPrefetchFinished!!.await(200, TimeUnit.MILLISECONDS))

        host.releaseOfferingsPrefetch!!.countDown()
        assertTrue(host.offeringsPrefetchFinished!!.await(5, TimeUnit.SECONDS))
        assertTrue(host.deferredStepsExpected!!.await(5, TimeUnit.SECONDS))
        assertTrue("sync must come before dead_letter_retry", order.indexOf("sync") < order.indexOf("dead_letter_retry"))
        assertTrue("dead_letter_retry must come before customer", order.indexOf("dead_letter_retry") < order.indexOf("customer"))
        runtime.scope.cancel()
    }

    @Test
    fun `customer refresh waits for synchronous dead letter retry drain`() = runBlocking {
        val runtime = createRuntimeState(
            options = runtimeTestOptions(),
        )
        val host = RecordingStartupHost(runtime).apply {
            deadLetterRetryStarted = CountDownLatch(1)
            releaseDeadLetterRetry = CountDownLatch(1)
            customerFetchStarted = CountDownLatch(1)
            retryDeadLetterResult = AppActorCustomerInfo.empty.copy(
                appUserId = runtime.identityStore.currentAppUserId ?: runtime.identityStore.ensureAppUserId(),
            )
        }
        val coordinator = AppActorStartupCoordinator(host)

        val handles = coordinator.start(runtime)

        assertTrue(host.deadLetterRetryStarted!!.await(5, TimeUnit.SECONDS))
        assertFalse(host.customerFetchStarted!!.await(200, TimeUnit.MILLISECONDS))

        host.releaseDeadLetterRetry!!.countDown()
        handles.bootstrapCompletionJob?.join()

        assertTrue(host.customerFetchStarted!!.await(5, TimeUnit.SECONDS))
        runtime.scope.cancel()
    }

    @Test
    fun `purchase updates use resolved local identity immediately`() = runBlocking {
        val purchaseUpdates = MutableSharedFlow<List<AppActorStorePurchase>>(replay = 1)
        val runtime = createRuntimeState(
            storeAdapter = createMockStoreAdapter(purchaseUpdatesFlow = purchaseUpdates),
            options = runtimeTestOptions(),
        )
        val host = RecordingStartupHost(runtime).apply {
            purchaseUpdateProcessed = CountDownLatch(1)
        }
        val coordinator = AppActorStartupCoordinator(host)

        coordinator.start(runtime)
        purchaseUpdates.emit(listOf(runtimeTestPurchase(obfuscatedAccountId = runtime.identityStore.currentAppUserId)))

        assertTrue(host.purchaseUpdateProcessed!!.await(5, TimeUnit.SECONDS))
        assertEquals(1, host.processPurchaseUpdatesCount.get())
        runtime.scope.cancel()
    }

    @Test
    fun `purchase updates do not wait for deferred bootstrap completion`() = runBlocking {
        val purchaseUpdates = MutableSharedFlow<List<AppActorStorePurchase>>(extraBufferCapacity = 1)
        val runtime = createRuntimeState(
            storeAdapter = createMockStoreAdapter(purchaseUpdatesFlow = purchaseUpdates),
            options = runtimeTestOptions(),
        )
        val host = RecordingStartupHost(runtime).apply {
            purchaseUpdateProcessed = CountDownLatch(1)
            bootstrapSnapshotAwaited = CountDownLatch(1)
            releaseBootstrapSnapshot = CountDownLatch(1)
        }
        val coordinator = AppActorStartupCoordinator(host)

        coordinator.start(runtime)
        assertTrue(host.bootstrapSnapshotAwaited!!.await(5, TimeUnit.SECONDS))

        purchaseUpdates.emit(listOf(runtimeTestPurchase(obfuscatedAccountId = runtime.identityStore.currentAppUserId)))

        assertTrue(host.purchaseUpdateProcessed!!.await(5, TimeUnit.SECONDS))
        assertEquals(1, host.processPurchaseUpdatesCount.get())
        assertFalse(host.releaseBootstrapSnapshot!!.await(200, TimeUnit.MILLISECONDS))

        host.releaseBootstrapSnapshot!!.countDown()
        runtime.scope.cancel()
    }

    @Test
    fun `purchase updates do not publish when current session guard rejects persistence`() = runBlocking {
        val purchaseUpdates = MutableSharedFlow<List<AppActorStorePurchase>>(replay = 1)
        val runtime = createRuntimeState(
            storeAdapter = createMockStoreAdapter(purchaseUpdatesFlow = purchaseUpdates),
        )
        val host = RecordingStartupHost(runtime).apply {
            persistResult = false
            purchaseUpdateProcessed = CountDownLatch(1)
        }
        val coordinator = AppActorStartupCoordinator(host)
        val handles = coordinator.start(runtime)

        handles.bootstrapCompletionJob?.join()
        purchaseUpdates.emit(listOf(runtimeTestPurchase(obfuscatedAccountId = runtime.identityStore.currentAppUserId)))

        assertTrue(host.purchaseUpdateProcessed!!.await(5, TimeUnit.SECONDS))
        assertEquals(0, host.publishCustomerInfoCount.get())
        runtime.scope.cancel()
    }

    @Test
    fun `startup no longer emits identify phase debug event`() = runBlocking {
        val runtime = createRuntimeState(
            options = runtimeTestOptions(),
        )
        val host = RecordingStartupHost(runtime)
        val coordinator = AppActorStartupCoordinator(host)

        val handles = coordinator.start(runtime)
        handles.bootstrapCompletionJob?.join()

        val identifyEvent = host.debugEvents.firstOrNull { it["name"] == "startup_phase_identify" }
        assertEquals(null, identifyEvent)

        runtime.scope.cancel()
    }

    @Test
    fun `deferred startup phases emit duration debug events`() = runBlocking {
        val runtime = createRuntimeState(
            options = runtimeTestOptions(),
        )
        val host = RecordingStartupHost(runtime).apply {
            deferredStepsExpected = CountDownLatch(3)
        }
        val coordinator = AppActorStartupCoordinator(host)

        val handles = coordinator.start(runtime)
        handles.bootstrapCompletionJob?.join()
        assertTrue(host.deferredStepsExpected!!.await(5, TimeUnit.SECONDS))
        awaitCondition {
            val names = host.debugEvents.map { it["name"] }.toSet()
            names.contains("startup_phase_purchase_sync") && names.contains("startup_phase_offerings") && names.contains("startup_phase_customer_refresh")
        }

        val eventNames = host.debugEvents.filter { it.containsKey("duration_ms") }.map { it["name"] }.toSet()
        assertTrue("Expected purchase_sync event, got: $eventNames", eventNames.contains("startup_phase_purchase_sync"))
        assertTrue("Expected offerings event, got: $eventNames", eventNames.contains("startup_phase_offerings"))
        assertTrue("Expected customer_refresh event, got: $eventNames", eventNames.contains("startup_phase_customer_refresh"))

        runtime.scope.cancel()
    }

    @Test
    fun `offline seed does not reuse stale purchase scan after purchaseUpdates emits`() = runBlocking {
        val purchaseUpdates = MutableSharedFlow<List<AppActorStorePurchase>>(extraBufferCapacity = 1)
        val runtime = createRuntimeState(
            storeAdapter = createMockStoreAdapter(purchaseUpdatesFlow = purchaseUpdates),
            options = runtimeTestOptions(),
        )
        val userId = runtime.identityStore.currentAppUserId ?: runtime.identityStore.ensureAppUserId()
        val staleScanPurchase = runtimeTestPurchase(purchaseToken = "tok_stale")
        val updatedPurchase = runtimeTestPurchase(purchaseToken = "tok_new")
        val host = RecordingStartupHost(runtime).apply {
            syncSnapshotResult = AppActorLifecycleSyncResult(
                customerInfo = null,
                scannedAppUserId = userId,
                activePurchases = listOf(staleScanPurchase),
            )
            deadLetterRetryStarted = CountDownLatch(1)
            releaseDeadLetterRetry = CountDownLatch(1)
            purchaseUpdateProcessed = CountDownLatch(1)
        }
        val coordinator = AppActorStartupCoordinator(host)
        val handles = coordinator.start(runtime)

        assertTrue(host.deadLetterRetryStarted!!.await(5, TimeUnit.SECONDS))
        purchaseUpdates.emit(listOf(updatedPurchase))
        assertTrue(host.purchaseUpdateProcessed!!.await(5, TimeUnit.SECONDS))
        host.releaseDeadLetterRetry!!.countDown()
        handles.bootstrapCompletionJob?.join()

        assertEquals(1, host.seedOfflineCount.get())
        assertEquals(null, host.recordedPreloadedPurchases.single())
        runtime.scope.cancel()
    }

    @Test
    fun `first usable paywall waits until both play prices and experiments complete`() = runBlocking {
        val runtime = createRuntimeState(
            options = runtimeTestOptions(),
        )
        val releaseExperiments = CountDownLatch(1)
        val experimentManager = io.mockk.mockk<com.appactor.android.managers.AppActorExperimentManager>(relaxed = true)
        io.mockk.coEvery { experimentManager.refreshIfNeededForOfferingOverride(any()) } coAnswers {
            assertTrue(releaseExperiments.await(5, TimeUnit.SECONDS))
            null
        }
        val gatedRuntime = runtime.copy(experimentManager = experimentManager)
        val host = RecordingStartupHost(gatedRuntime).apply {
            onPrefetchOfferings = {
                gatedRuntime.offeringsManager.onPlayPricesEnriched?.invoke(
                    AppActorPlayPricesMetrics(
                        durationMs = 15L,
                        requestedCount = 2,
                        resolvedCount = 2,
                        source = AppActorDiagnosticsDataSource.Network,
                    ),
                )
            }
        }
        val coordinator = AppActorStartupCoordinator(host)
        val handles = coordinator.start(gatedRuntime)

        assertTrue(awaitCondition { host.debugEvents.any { it["name"] == "startup_phase_play_prices" } })
        assertFalse(host.debugEvents.any { it["name"] == "startup_first_usable_paywall" })

        releaseExperiments.countDown()
        handles.bootstrapCompletionJob?.join()
        assertTrue(
            awaitCondition {
                val names = host.debugEvents.map { it["name"] }.toSet()
                names.contains("startup_phase_experiments") &&
                    names.contains("startup_first_usable_paywall") &&
                    names.contains("startup_first_reliable_customer")
            },
        )
        val byName = host.debugEvents.associateBy { it["name"] }
        assertTrue(byName.getValue("startup_phase_play_prices").getValue("duration_ms").toLong() >= 0L)
        assertTrue(byName.getValue("startup_phase_play_prices").getValue("since_start_ms").toLong() >= 0L)
        assertTrue(byName.getValue("startup_first_usable_paywall").getValue("since_start_ms").toLong() >= 0L)
        assertTrue(byName.getValue("startup_first_reliable_customer").getValue("since_start_ms").toLong() >= 0L)
        gatedRuntime.scope.cancel()
    }

    @Test
    fun `holdout experiment arriving after play prices suppresses first usable paywall`() = runBlocking {
        val runtime = createRuntimeState(options = runtimeTestOptions())
        val offeringsEmpty = java.util.concurrent.atomic.AtomicBoolean(false)
        val nonEmptyOffering = com.appactor.android.models.AppActorOffering(id = "default", isCurrent = true)
        val offeringsManager = io.mockk.spyk(runtime.offeringsManager)
        io.mockk.every { offeringsManager.cached() } answers {
            if (offeringsEmpty.get()) {
                com.appactor.android.models.AppActorOfferings(current = null, all = emptyMap())
            } else {
                com.appactor.android.models.AppActorOfferings(
                    current = nonEmptyOffering,
                    all = mapOf("default" to nonEmptyOffering),
                )
            }
        }
        val releaseExperiments = CountDownLatch(1)
        val experimentManager = io.mockk.mockk<com.appactor.android.managers.AppActorExperimentManager>(relaxed = true)
        io.mockk.coEvery { experimentManager.refreshIfNeededForOfferingOverride(any()) } coAnswers {
            assertTrue(releaseExperiments.await(5, TimeUnit.SECONDS))
            offeringsEmpty.set(true)
            com.appactor.android.models.AppActorExperimentAssignment(
                experimentId = "exp_1",
                experimentKey = "paywall_test",
                variantId = "var_holdout",
                variantKey = "holdout",
                payload = com.appactor.android.models.AppActorConfigValue(kotlinx.serialization.json.JsonNull),
                valueType = com.appactor.android.models.AppActorConfigValueType.Json,
                assignedAt = "2025-01-01T00:00:00Z",
                isHoldout = true,
            )
        }
        val testRuntime = runtime.copy(
            offeringsManager = offeringsManager,
            experimentManager = experimentManager,
        )
        val host = RecordingStartupHost(testRuntime).apply {
            onPrefetchOfferings = {
                offeringsManager.onPlayPricesEnriched?.invoke(
                    AppActorPlayPricesMetrics(
                        durationMs = 12L,
                        requestedCount = 2,
                        resolvedCount = 2,
                        source = AppActorDiagnosticsDataSource.Network,
                    ),
                )
            }
        }
        val handles = AppActorStartupCoordinator(host).start(testRuntime)

        assertTrue(awaitCondition { host.debugEvents.any { it["name"] == "startup_phase_play_prices" } })
        assertFalse(host.debugEvents.any { it["name"] == "startup_first_usable_paywall" })

        releaseExperiments.countDown()
        handles.bootstrapCompletionJob?.join()
        assertTrue(awaitCondition { host.debugEvents.any { it["name"] == "startup_phase_experiments" } })
        assertFalse(host.debugEvents.any { it["name"] == "startup_first_usable_paywall" })
        testRuntime.scope.cancel()
    }

    @Test
    fun `empty offerings do not emit first usable paywall and clear enrichment hook`() = runBlocking {
        val runtime = createRuntimeState(options = runtimeTestOptions())
        val emptyOfferingsManager = io.mockk.spyk(runtime.offeringsManager)
        io.mockk.every { emptyOfferingsManager.cached() } returns com.appactor.android.models.AppActorOfferings(
            current = null,
            all = emptyMap(),
        )
        val testRuntime = runtime.copy(offeringsManager = emptyOfferingsManager)
        val host = RecordingStartupHost(testRuntime).apply {
            onPrefetchOfferings = {
                emptyOfferingsManager.onPlayPricesEnriched?.invoke(
                    AppActorPlayPricesMetrics(
                        durationMs = 5L,
                        requestedCount = 0,
                        resolvedCount = 0,
                        source = AppActorDiagnosticsDataSource.Network,
                    ),
                )
            }
        }
        AppActorStartupCoordinator(host).start(testRuntime).bootstrapCompletionJob?.join()
        assertTrue(awaitCondition { host.debugEvents.any { it["name"] == "startup_phase_experiments" } })
        assertEquals(null, emptyOfferingsManager.onPlayPricesEnriched)
        assertFalse(host.debugEvents.any { it["name"] == "startup_first_usable_paywall" })
        testRuntime.scope.cancel()

        val failRuntime = createRuntimeState(options = runtimeTestOptions())
        val failHost = RecordingStartupHost(failRuntime).apply {
            prefetchResult = null
        }
        AppActorStartupCoordinator(failHost).start(failRuntime).bootstrapCompletionJob?.join()
        assertTrue(awaitCondition { failHost.debugEvents.any { it["name"] == "startup_phase_experiments" } })
        assertEquals(null, failRuntime.offeringsManager.onPlayPricesEnriched)
        assertFalse(failHost.debugEvents.any { it["name"] == "startup_first_usable_paywall" })
        failRuntime.scope.cancel()
    }

    @Test
    fun `canSkipCustomerPoll emits startup_first_reliable_customer cache before purchase sync finishes`() = runBlocking {
        val user = "appactor-cache-early"
        val runtime = createRuntimeState(appUserId = user)
        val envelope = com.appactor.android.backend.dto.AppActorCustomerEnvelopeDTO(
            appUserId = user,
            customer = com.appactor.android.backend.dto.AppActorCustomerDTO(),
        )
        runtime.customerManager.seedEnvelope(user, envelope, "tag", true, emptyMap())
        val host = RecordingStartupHost(runtime).apply {
            bootstrapSnapshotAwaited = CountDownLatch(1)
            releaseBootstrapSnapshot = CountDownLatch(1)
        }
        val handles = AppActorStartupCoordinator(host).start(runtime)
        assertTrue(host.bootstrapSnapshotAwaited!!.await(5, TimeUnit.SECONDS))
        assertTrue(
            host.debugEvents.any { it["name"] == "startup_first_reliable_customer" && it["source"] == "cache" },
        )
        host.releaseBootstrapSnapshot!!.countDown()
        handles.bootstrapCompletionJob?.join()
        runtime.scope.cancel()
    }

    private class RecordingStartupHost(
        private val runtime: AppActorRuntimeState,
    ) : AppActorStartupCoordinatorHost {

        val operationOrder = CopyOnWriteArrayList<String>()
        val debugEvents = CopyOnWriteArrayList<Map<String, String>>()
        val recordedPreloadedPurchases = CopyOnWriteArrayList<List<AppActorStorePurchase>?>()
        val processPurchaseUpdatesCount = AtomicInteger(0)
        val publishCustomerInfoCount = AtomicInteger(0)
        val seedOfflineCount = AtomicInteger(0)

        var deferredStepsExpected: CountDownLatch? = null
        var purchaseUpdateProcessed: CountDownLatch? = null
        var bootstrapSnapshotAwaited: CountDownLatch? = null
        var releaseBootstrapSnapshot: CountDownLatch? = null
        var offeringsPrefetchStarted: CountDownLatch? = null
        var releaseOfferingsPrefetch: CountDownLatch? = null
        var offeringsPrefetchFinished: CountDownLatch? = null
        var deadLetterRetryStarted: CountDownLatch? = null
        var releaseDeadLetterRetry: CountDownLatch? = null
        var customerFetchStarted: CountDownLatch? = null
        var persistResult: Boolean = true
        var retryDeadLetterResult: AppActorCustomerInfo? = null
        var syncSnapshotResult: AppActorLifecycleSyncResult? = null
        var prefetchResult: AppActorDiagnosticsDataSource? = AppActorDiagnosticsDataSource.Network
        var onPrefetchOfferings: (() -> Unit)? = null

        override suspend fun captureOperationSnapshot(
            resolveAppUserId: Boolean,
            awaitBootstrapCompletion: Boolean,
        ): AppActorOperationSnapshot {
            val appUserId = runtime.identityStore.currentAppUserId ?: runtime.identityStore.ensureAppUserId()
            return AppActorOperationSnapshot(
                runtime = runtime,
                epoch = 1L,
                appUserId = appUserId,
            )
        }

        override suspend fun syncCurrentPurchases(snapshot: AppActorOperationSnapshot): AppActorCustomerInfo? {
            operationOrder += "sync"
            bootstrapSnapshotAwaited?.countDown()
            releaseBootstrapSnapshot?.let { assertTrue(it.await(5, TimeUnit.SECONDS)) }
            deferredStepsExpected?.countDown()
            return null
        }

        override suspend fun syncCurrentPurchasesWithSnapshot(
            snapshot: AppActorOperationSnapshot,
        ): AppActorLifecycleSyncResult? {
            val custom = syncSnapshotResult ?: return super.syncCurrentPurchasesWithSnapshot(snapshot)
            operationOrder += "sync"
            bootstrapSnapshotAwaited?.countDown()
            releaseBootstrapSnapshot?.let { assertTrue(it.await(5, TimeUnit.SECONDS)) }
            deferredStepsExpected?.countDown()
            return custom
        }

        override suspend fun retryDeadLetteredItems(
            snapshot: AppActorOperationSnapshot,
        ): AppActorCustomerInfo? {
            deadLetterRetryStarted?.countDown()
            releaseDeadLetterRetry?.let { assertTrue(it.await(5, TimeUnit.SECONDS)) }
            operationOrder += "dead_letter_retry"
            deferredStepsExpected?.countDown()
            return retryDeadLetterResult
        }

        override suspend fun prefetchOfferings(runtimeState: AppActorRuntimeState): AppActorDiagnosticsDataSource? {
            offeringsPrefetchStarted?.countDown()
            releaseOfferingsPrefetch?.let { assertTrue(it.await(5, TimeUnit.SECONDS)) }
            operationOrder += "offerings"
            onPrefetchOfferings?.invoke()
            deferredStepsExpected?.countDown()
            offeringsPrefetchFinished?.countDown()
            return prefetchResult
        }

        override suspend fun fetchCustomerInfo(
            snapshot: AppActorOperationSnapshot,
        ): Pair<AppActorCustomerInfo, AppActorDiagnosticsDataSource?> {
            customerFetchStarted?.countDown()
            operationOrder += "customer"
            deferredStepsExpected?.countDown()
            return customerInfo(snapshot.appUserId) to AppActorDiagnosticsDataSource.Network
        }

        override suspend fun persistCustomerInfoIfCurrent(
            snapshot: AppActorOperationSnapshot,
            info: AppActorCustomerInfo,
        ): Boolean {
            return persistResult
        }

        override suspend fun publishCustomerInfoIfCurrent(
            snapshot: AppActorOperationSnapshot,
            info: AppActorCustomerInfo,
            source: AppActorDiagnosticsDataSource?,
        ): Boolean {
            publishCustomerInfoCount.incrementAndGet()
            return true
        }

        override suspend fun seedOfflineCustomerInfoIfEmpty(
            snapshot: AppActorOperationSnapshot,
        ): Boolean {
            return seedOfflineCustomerInfoIfEmpty(snapshot, null)
        }

        override suspend fun seedOfflineCustomerInfoIfEmpty(
            snapshot: AppActorOperationSnapshot,
            preloadedActivePurchases: List<AppActorStorePurchase>?,
        ): Boolean {
            seedOfflineCount.incrementAndGet()
            recordedPreloadedPurchases.add(preloadedActivePurchases)
            operationOrder += "offline_seed"
            return false
        }

        override suspend fun persistOfferingsSource(
            runtimeSessionId: Long,
            source: AppActorDiagnosticsDataSource?,
        ) = Unit

        override suspend fun processPurchaseUpdates(
            runtimeState: AppActorRuntimeState,
            purchases: List<AppActorStorePurchase>,
        ): AppActorPurchaseUpdateProcessingResult? {
            processPurchaseUpdatesCount.incrementAndGet()
            purchaseUpdateProcessed?.countDown()
            val appUserId = runtime.identityStore.currentAppUserId ?: runtime.identityStore.ensureAppUserId()
            return AppActorPurchaseUpdateProcessingResult(
                customerInfo = customerInfo(appUserId),
                appUserId = appUserId,
            )
        }

        override suspend fun publishPurchaseUpdateIfCurrent(
            runtimeState: AppActorRuntimeState,
            result: AppActorPurchaseUpdateProcessingResult,
        ): Boolean {
            if (!persistResult) return false
            publishCustomerInfoCount.incrementAndGet()
            return true
        }

        override fun deliverOnMain(block: () -> Unit) {
            block()
        }

        override fun emitDebugEvent(
            runtimeSessionId: Long,
            category: AppActorDebugCategory,
            level: AppActorLogLevel,
            name: String,
            message: String,
            requestId: String?,
            attributes: Map<String, String>,
        ) {
            debugEvents += buildMap {
                put("name", name)
                putAll(attributes)
            }
        }

        private fun customerInfo(appUserId: String): AppActorCustomerInfo {
            return AppActorCustomerInfo.empty.copy(
                appUserId = appUserId,
            )
        }
    }
}
