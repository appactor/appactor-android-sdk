package com.appactor.android.internal.runtime

import com.appactor.android.billing.AppActorStorePurchase
import com.appactor.android.internal.logging.AppActorLogger
import com.appactor.android.models.AppActorCustomerInfo
import com.appactor.android.models.AppActorDebugCategory
import com.appactor.android.models.AppActorDiagnosticsDataSource
import com.appactor.android.models.AppActorLogLevel
import com.appactor.android.pipeline.AppActorLifecycleSyncResult
import com.appactor.android.pipeline.AppActorPurchaseUpdateProcessingResult
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

internal interface AppActorStartupCoordinatorHost {
    suspend fun captureOperationSnapshot(
        resolveAppUserId: Boolean,
        awaitBootstrapCompletion: Boolean,
    ): AppActorOperationSnapshot

    suspend fun syncCurrentPurchases(snapshot: AppActorOperationSnapshot): AppActorCustomerInfo?

    suspend fun syncCurrentPurchasesWithSnapshot(
        snapshot: AppActorOperationSnapshot,
    ): AppActorLifecycleSyncResult? =
        syncCurrentPurchases(snapshot)?.let {
            AppActorLifecycleSyncResult(
                customerInfo = it,
                scannedAppUserId = snapshot.appUserId,
                activePurchases = null,
            )
        }

    suspend fun retryDeadLetteredItems(snapshot: AppActorOperationSnapshot): AppActorCustomerInfo?

    suspend fun prefetchOfferings(runtimeState: AppActorRuntimeState): AppActorDiagnosticsDataSource?

    suspend fun fetchCustomerInfo(
        snapshot: AppActorOperationSnapshot,
    ): Pair<AppActorCustomerInfo, AppActorDiagnosticsDataSource?>

    suspend fun persistCustomerInfoIfCurrent(
        snapshot: AppActorOperationSnapshot,
        info: AppActorCustomerInfo,
    ): Boolean

    suspend fun publishCustomerInfoIfCurrent(
        snapshot: AppActorOperationSnapshot,
        info: AppActorCustomerInfo,
        source: AppActorDiagnosticsDataSource? = null,
    ): Boolean

    suspend fun seedOfflineCustomerInfoIfEmpty(
        snapshot: AppActorOperationSnapshot,
    ): Boolean

    suspend fun seedOfflineCustomerInfoIfEmpty(
        snapshot: AppActorOperationSnapshot,
        preloadedActivePurchases: List<AppActorStorePurchase>?,
    ): Boolean = seedOfflineCustomerInfoIfEmpty(snapshot)

    suspend fun recordBootstrapCustomerRefreshIfCurrent(
        snapshot: AppActorOperationSnapshot,
        info: AppActorCustomerInfo,
        completedAtNanos: Long,
    ) {}

    suspend fun persistOfferingsSource(
        runtimeSessionId: Long,
        source: AppActorDiagnosticsDataSource?,
    )

    suspend fun processPurchaseUpdates(
        runtimeState: AppActorRuntimeState,
        purchases: List<AppActorStorePurchase>,
    ): AppActorPurchaseUpdateProcessingResult?

    suspend fun publishPurchaseUpdateIfCurrent(
        runtimeState: AppActorRuntimeState,
        result: AppActorPurchaseUpdateProcessingResult,
    ): Boolean

    fun deliverOnMain(block: () -> Unit)

    fun emitDebugEvent(
        runtimeSessionId: Long,
        category: AppActorDebugCategory,
        level: AppActorLogLevel,
        name: String,
        message: String,
        requestId: String? = null,
        attributes: Map<String, String> = emptyMap(),
    )
}

internal class AppActorStartupCoordinator(
    private val host: AppActorStartupCoordinatorHost,
) {

    private data class StartupPurchaseScan(
        val appUserId: String,
        val epoch: Long,
        val purchaseActivityGen: Long,
        val activePurchases: List<AppActorStorePurchase>,
    )

    fun start(
        runtimeState: AppActorRuntimeState,
        startupStartNanos: Long = System.nanoTime(),
        configureMs: Long = 0L,
    ): AppActorStartupHandles {
        runtimeState.scope.launch {
            warmStoreState(runtimeState)
        }

        val bootstrapCompletionJob = runtimeState.scope.launch {
            runtimeState.priorHeadlessDrainJob?.join()
            if (runtimeState.configuration.options.shouldStartBootstrap()) {
                runDeferredBootstrapPhases(runtimeState, startupStartNanos, configureMs)
            }
        }

        val purchaseUpdates = runtimeState.storeAdapter.purchaseUpdates()
        val purchaseUpdatesJob = runtimeState.scope.launch {
            runtimeState.priorHeadlessDrainJob?.join()
            purchaseUpdates.collect { purchases ->
                if (purchases.isNotEmpty()) {
                    runtimeState.purchaseActivityGeneration.incrementAndGet()
                }
                runCatching {
                    host.processPurchaseUpdates(runtimeState, purchases)
                }.onSuccess { updatedCustomer ->
                    if (updatedCustomer?.customerInfo != null) {
                        host.publishPurchaseUpdateIfCurrent(
                            runtimeState = runtimeState,
                            result = updatedCustomer,
                        )
                    }
                }.onFailure { throwable ->
                    throwIfCancellation(throwable)
                    AppActorLogger.debug("Purchase update processing failed: ${throwable.message}")
                    host.emitDebugEvent(
                        runtimeSessionId = runtimeState.sessionId,
                        category = AppActorDebugCategory.Purchase,
                        level = AppActorLogLevel.Warn,
                        name = "purchase_update_failed",
                        message = "Purchase update processing failed.",
                        attributes = debugAttributes("reason" to throwable.message),
                    )
                }
            }
        }

        return AppActorStartupHandles(
            bootstrapCompletionJob = bootstrapCompletionJob,
            purchaseUpdatesJob = purchaseUpdatesJob,
        )
    }

    suspend fun awaitStartupIfNeeded(currentRuntime: AppActorRuntimeState) {
        awaitBootstrapCompletionIfNeeded(currentRuntime.bootstrapCompletionJob)
    }

    private suspend fun runDeferredBootstrapPhases(
        runtimeState: AppActorRuntimeState,
        startupStartNanos: Long,
        configureMs: Long,
    ) {
        val playPricesDone = AtomicBoolean(false)
        val firstUsablePaywallEmitted = AtomicBoolean(false)
        val firstReliableCustomerEmitted = AtomicBoolean(false)
        val playPricesEventEmitted = AtomicBoolean(false)
        val apiDurationMs = AtomicLong(0L)
        val billingDurationMs = AtomicLong(0L)

        fun emitFirstUsablePaywallIfReady() {
            if (!playPricesDone.get()) return
            val cachedOfferings = runtimeState.offeringsManager.cached()
            if (cachedOfferings != null && cachedOfferings.all.isEmpty()) return
            if (firstUsablePaywallEmitted.compareAndSet(false, true)) {
                host.emitDebugEvent(
                    runtimeSessionId = runtimeState.sessionId,
                    category = AppActorDebugCategory.Lifecycle,
                    level = AppActorLogLevel.Info,
                    name = "startup_first_usable_paywall",
                    message = "First usable paywall ready.",
                    attributes = debugAttributes(
                        "since_start_ms" to elapsedMs(startupStartNanos).toString(),
                    ),
                )
            }
        }

        fun emitFirstReliableCustomerIfNeeded(source: String) {
            if (firstReliableCustomerEmitted.compareAndSet(false, true)) {
                host.emitDebugEvent(
                    runtimeSessionId = runtimeState.sessionId,
                    category = AppActorDebugCategory.Lifecycle,
                    level = AppActorLogLevel.Info,
                    name = "startup_first_reliable_customer",
                    message = "First reliable customer info available.",
                    attributes = debugAttributes(
                        "since_start_ms" to elapsedMs(startupStartNanos).toString(),
                        "source" to source,
                    ),
                )
            }
        }

        if (runtimeState.identityStore.currentAppUserId?.let(runtimeState::canSkipCustomerPoll) == true) {
            emitFirstReliableCustomerIfNeeded("cache")
        }

        runtimeState.offeringsManager.onPlayPricesEnriched = { metrics ->
            if (playPricesEventEmitted.compareAndSet(false, true)) {
                runtimeState.offeringsManager.onPlayPricesEnriched = null
                billingDurationMs.set(maxOf(0L, metrics.durationMs))
                host.emitDebugEvent(
                    runtimeSessionId = runtimeState.sessionId,
                    category = AppActorDebugCategory.Billing,
                    level = AppActorLogLevel.Info,
                    name = "startup_phase_play_prices",
                    message = "Startup play_prices completed.",
                    attributes = debugAttributes(
                        "duration_ms" to metrics.durationMs.toString(),
                        "since_start_ms" to elapsedMs(startupStartNanos).toString(),
                        "requested_count" to metrics.requestedCount.toString(),
                        "resolved_count" to metrics.resolvedCount.toString(),
                        "source" to metrics.source.name.lowercase(Locale.US),
                    ),
                )
            }
            if (metrics.resolvedCount > 0 || runtimeState.offeringsManager.cached()?.all?.isNotEmpty() == true) {
                playPricesDone.set(true)
                emitFirstUsablePaywallIfReady()
            }
        }

        // Start offerings warmup in the background, then
        // continue purchase reconciliation and customer refresh without waiting for it.
        runtimeState.scope.launch {
            runStartupOfferingsFetch(runtimeState, startupStartNanos) {
                playPricesDone.set(true)
                emitFirstUsablePaywallIfReady()
            }
        }
        runStartupProfileContextSync(runtimeState, startupStartNanos)
        val purchaseScan = runStartupPurchaseSync(
            runtimeState,
            startupStartNanos,
            ::emitFirstReliableCustomerIfNeeded,
            apiDurationMs::addAndGet,
        )
        runStartupDeadLetterRetry(
            runtimeState,
            startupStartNanos,
            ::emitFirstReliableCustomerIfNeeded,
            apiDurationMs::addAndGet,
        )
        runStartupOfflineSeed(runtimeState, startupStartNanos, purchaseScan)
        runStartupCustomerRefresh(
            runtimeState,
            startupStartNanos,
            ::emitFirstReliableCustomerIfNeeded,
            apiDurationMs::addAndGet,
        )
        val totalMs = elapsedMs(startupStartNanos)
        AppActorLogger.info(
            "Ready in $totalMs ms (configure: $configureMs ms · api: ${apiDurationMs.get()} ms · billing: ${billingDurationMs.get()} ms)",
        )
    }

    private suspend fun <T> timedPhase(
        runtimeState: AppActorRuntimeState,
        startupStartNanos: Long,
        phaseName: String,
        failCategory: AppActorDebugCategory,
        onDurationMs: ((Long) -> Unit)? = null,
        block: suspend () -> T,
    ): T? {
        val startNanos = System.nanoTime()
        return try {
            block()
        } catch (throwable: Throwable) {
            throwIfCancellation(throwable)
            AppActorLogger.debug("Startup $phaseName failed: ${throwable.message}")
            host.emitDebugEvent(
                runtimeSessionId = runtimeState.sessionId,
                category = failCategory,
                level = AppActorLogLevel.Warn,
                name = "startup_${phaseName}_failed",
                message = "Startup $phaseName failed.",
                attributes = debugAttributes("reason" to throwable.message),
            )
            null
        } finally {
            val durationMs = elapsedMs(startNanos)
            onDurationMs?.invoke(durationMs)
            host.emitDebugEvent(
                runtimeSessionId = runtimeState.sessionId,
                category = AppActorDebugCategory.Lifecycle,
                level = AppActorLogLevel.Info,
                name = "startup_phase_$phaseName",
                message = "Startup $phaseName completed.",
                attributes = debugAttributes(
                    "duration_ms" to durationMs.toString(),
                    "since_start_ms" to elapsedMs(startupStartNanos).toString(),
                ),
            )
        }
    }

    private suspend fun runStartupOfferingsFetch(
        runtimeState: AppActorRuntimeState,
        startupStartNanos: Long,
        onCachedOfferingsReady: () -> Unit,
    ) {
        timedPhase(runtimeState, startupStartNanos, "offerings", AppActorDebugCategory.Network) {
            val source = host.prefetchOfferings(runtimeState)
            host.persistOfferingsSource(runtimeState.sessionId, source)
            if (source == null) {
                runtimeState.offeringsManager.onPlayPricesEnriched = null
            }
            if (runtimeState.offeringsManager.cached()?.all?.isNotEmpty() == true) {
                runtimeState.offeringsManager.onPlayPricesEnriched = null
                onCachedOfferingsReady()
            }
        }
    }

    private suspend fun runStartupProfileContextSync(
        runtimeState: AppActorRuntimeState,
        startupStartNanos: Long,
    ) {
        timedPhase(runtimeState, startupStartNanos, "profile_context", AppActorDebugCategory.Network) {
            val snapshot = host.captureOperationSnapshot(
                resolveAppUserId = true,
                awaitBootstrapCompletion = false,
            )
            if (snapshot.runtime.sessionId != runtimeState.sessionId) {
                return@timedPhase
            }
            if (runtimeState.backendClient.supportsLaunchIdentify &&
                runtimeState.configuration.appUserId == null &&
                runtimeState.integrationContextManager.freshlyMintedAnonymousAppUserId == snapshot.appUserId &&
                runtimeState.receiptQueueStore.pendingCount() == 0 &&
                runtimeState.receiptQueueStore.deadLetteredCount() == 0
            ) {
                runtimeState.attributesManager.stageLaunch(snapshot.appUserId, snapshot.epoch)
            } else {
                runtimeState.attributesManager.prepareForReceipt(snapshot.appUserId)
            }
        }
    }

    private suspend fun runStartupPurchaseSync(
        runtimeState: AppActorRuntimeState,
        startupStartNanos: Long,
        onReliableCustomer: (String) -> Unit,
        onDurationMs: (Long) -> Unit,
    ): StartupPurchaseScan? {
        return timedPhase(
            runtimeState,
            startupStartNanos,
            "purchase_sync",
            AppActorDebugCategory.Purchase,
            onDurationMs = onDurationMs,
        ) {
            val snapshot = host.captureOperationSnapshot(
                resolveAppUserId = true,
                awaitBootstrapCompletion = false,
            )
            if (snapshot.runtime.sessionId != runtimeState.sessionId) {
                return@timedPhase null
            }
            val activityGenBefore = runtimeState.purchaseActivityGeneration.get()
            val result = host.syncCurrentPurchasesWithSnapshot(snapshot) ?: return@timedPhase null
            val synced = result.customerInfo
            if (synced != null && host.persistCustomerInfoIfCurrent(snapshot, synced)) {
                host.publishCustomerInfoIfCurrent(
                    snapshot = snapshot,
                    info = synced,
                    source = if (synced.isComputedOffline) {
                        AppActorDiagnosticsDataSource.Offline
                    } else {
                        AppActorDiagnosticsDataSource.Network
                    },
                )
                if (!synced.isComputedOffline) {
                    host.recordBootstrapCustomerRefreshIfCurrent(snapshot, synced, System.nanoTime())
                    onReliableCustomer("network")
                }
            }
            if (result.activePurchases != null &&
                result.scannedAppUserId == snapshot.appUserId &&
                runtimeState.purchaseActivityGeneration.get() == activityGenBefore
            ) {
                StartupPurchaseScan(
                    appUserId = snapshot.appUserId,
                    epoch = snapshot.epoch,
                    purchaseActivityGen = activityGenBefore,
                    activePurchases = result.activePurchases,
                )
            } else {
                null
            }
        }
    }

    private suspend fun runStartupDeadLetterRetry(
        runtimeState: AppActorRuntimeState,
        startupStartNanos: Long,
        onReliableCustomer: (String) -> Unit,
        onDurationMs: (Long) -> Unit,
    ) {
        timedPhase(
            runtimeState,
            startupStartNanos,
            "dead_letter_retry",
            AppActorDebugCategory.Purchase,
            onDurationMs = onDurationMs,
        ) {
            val snapshot = host.captureOperationSnapshot(
                resolveAppUserId = true,
                awaitBootstrapCompletion = false,
            )
            if (snapshot.runtime.sessionId != runtimeState.sessionId) {
                return@timedPhase
            }
            val retried = host.retryDeadLetteredItems(snapshot) ?: return@timedPhase
            runtimeState.purchaseActivityGeneration.incrementAndGet()
            if (host.persistCustomerInfoIfCurrent(snapshot, retried)) {
                host.publishCustomerInfoIfCurrent(
                    snapshot = snapshot,
                    info = retried,
                    source = AppActorDiagnosticsDataSource.Network,
                )
                if (!retried.isComputedOffline) {
                    host.recordBootstrapCustomerRefreshIfCurrent(snapshot, retried, System.nanoTime())
                    onReliableCustomer("network")
                }
            }
        }
    }

    private suspend fun runStartupOfflineSeed(
        runtimeState: AppActorRuntimeState,
        startupStartNanos: Long,
        preloadedScan: StartupPurchaseScan?,
    ) {
        timedPhase(runtimeState, startupStartNanos, "offline_seed", AppActorDebugCategory.Purchase) {
            val snapshot = host.captureOperationSnapshot(
                resolveAppUserId = true,
                awaitBootstrapCompletion = false,
            )
            if (snapshot.runtime.sessionId != runtimeState.sessionId) {
                return@timedPhase
            }
            val reusablePurchases = preloadedScan?.takeIf { scan ->
                snapshot.appUserId == scan.appUserId &&
                    snapshot.epoch == scan.epoch &&
                    runtimeState.purchaseActivityGeneration.get() == scan.purchaseActivityGen
            }?.activePurchases
            host.seedOfflineCustomerInfoIfEmpty(snapshot, reusablePurchases)
        }
    }

    private suspend fun runStartupCustomerRefresh(
        runtimeState: AppActorRuntimeState,
        startupStartNanos: Long,
        onReliableCustomer: (String) -> Unit,
        onDurationMs: (Long) -> Unit,
    ) {
        timedPhase(
            runtimeState,
            startupStartNanos,
            "customer_refresh",
            AppActorDebugCategory.Network,
            onDurationMs = onDurationMs,
        ) {
            val snapshot = host.captureOperationSnapshot(
                resolveAppUserId = true,
                awaitBootstrapCompletion = false,
            )
            if (snapshot.runtime.sessionId != runtimeState.sessionId) {
                return@timedPhase
            }
            if (runtimeState.canSkipCustomerPoll(snapshot.appUserId)) {
                onReliableCustomer("cache")
                return@timedPhase
            }
            val (info, source) = host.fetchCustomerInfo(snapshot)
            if (host.persistCustomerInfoIfCurrent(snapshot, info)) {
                host.publishCustomerInfoIfCurrent(
                    snapshot = snapshot,
                    info = info,
                    source = source,
                )
                if (!info.isComputedOffline) {
                    host.recordBootstrapCustomerRefreshIfCurrent(snapshot, info, System.nanoTime())
                    onReliableCustomer(source?.name?.lowercase(Locale.US) ?: "network")
                }
            }
        }
    }

    private suspend fun warmStoreState(runtimeState: AppActorRuntimeState) {
        val startNanos = System.nanoTime()
        runCatching { runtimeState.storeAdapter.connect() }
            .onSuccess {
                host.emitDebugEvent(
                    runtimeSessionId = runtimeState.sessionId,
                    category = AppActorDebugCategory.Billing,
                    level = AppActorLogLevel.Info,
                    name = "billing_connected",
                    message = "Billing store state warmed.",
                    attributes = debugAttributes(
                        "capabilities" to runtimeState.storeAdapter.currentCapabilities().joinToString(",") { it.name },
                        "storefront" to runtimeState.storeAdapter.currentStorefront()?.countryCode,
                        "duration_ms" to elapsedMs(startNanos).toString(),
                    ),
                )
            }
            .onFailure { throwable ->
                throwIfCancellation(throwable)
                AppActorLogger.debug("Initial billing warmup failed: ${throwable.message}")
                host.emitDebugEvent(
                    runtimeSessionId = runtimeState.sessionId,
                    category = AppActorDebugCategory.Billing,
                    level = AppActorLogLevel.Warn,
                    name = "billing_warmup_failed",
                    message = "Initial billing warmup failed.",
                    attributes = debugAttributes(
                        "reason" to throwable.message,
                        "duration_ms" to elapsedMs(startNanos).toString(),
                    ),
                )
            }
    }

    private suspend fun awaitBootstrapCompletionIfNeeded(bootstrapCompletionJob: Job?) {
        awaitJobIfNeeded(bootstrapCompletionJob)
    }

    private suspend fun awaitJobIfNeeded(job: Job?) {
        if (job == null) {
            return
        }
        if (currentCoroutineContext()[Job] !== job) {
            job.join()
        }
    }

    private fun elapsedMs(startNanos: Long): Long =
        maxOf(0L, (System.nanoTime() - startNanos) / 1_000_000)

}

internal fun AppActorRuntimeState.canSkipCustomerPoll(appUserId: String): Boolean =
    receiptQueueStore.pendingCount() == 0 && receiptQueueStore.deadLetteredCount() == 0 &&
        customerManager.isCustomerCacheFresh(appUserId)
