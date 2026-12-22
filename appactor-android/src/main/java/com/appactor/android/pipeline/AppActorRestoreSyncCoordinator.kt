package com.appactor.android.pipeline

import com.appactor.android.backend.client.AppActorBackendClient
import com.appactor.android.backend.client.AppActorBackendException
import com.appactor.android.backend.client.toAppActorError
import com.appactor.android.backend.dto.AppActorCustomerEnvelopeDTO
import com.appactor.android.backend.dto.AppActorGoogleBatchResultDTO
import com.appactor.android.backend.dto.AppActorGoogleRestorePurchaseDTO
import com.appactor.android.backend.dto.AppActorGoogleRestoreRequestDTO
import com.appactor.android.backend.dto.AppActorGoogleSyncRequestDTO
import com.appactor.android.backend.dto.AppActorGoogleSyncResponseDTO
import com.appactor.android.billing.AppActorStoreAdapter
import com.appactor.android.billing.AppActorStorePurchase
import com.appactor.android.billing.AppActorStorePurchaseState
import com.appactor.android.internal.runtime.throwIfCancellation
import com.appactor.android.managers.AppActorCustomerManager
import com.appactor.android.models.AppActorCustomerInfo
import com.appactor.android.models.AppActorError
import com.appactor.android.models.AppActorIso8601
import com.appactor.android.models.AppActorProductType
import com.appactor.android.models.appActorGoogleObfuscatedAccountId
import com.appactor.android.storage.AppActorIdentityStore
import com.appactor.android.storage.AppActorPlaySnapshotStore
import com.appactor.android.storage.AppActorReceiptQueueItem
import com.appactor.android.storage.AppActorReceiptQueuePhase
import com.appactor.android.storage.AppActorReceiptQueueStore
import com.appactor.android.storage.isCurrentUsersPurchase
import kotlinx.coroutines.CancellationException
import java.util.Date

internal data class AppActorLifecycleSyncResult(
    val customerInfo: AppActorCustomerInfo?,
    val scannedAppUserId: String,
    val activePurchases: List<AppActorStorePurchase>? = null,
)

/**
 * Owns restore + startup/foreground-sync PLANNING for the payment pipeline: the
 * bulk-restore batch builder, the foreground-sync orchestration, and the
 * finalize/enqueue helpers those two flows share.
 *
 * CONCURRENCY (the #1 safety rule): the shared [pipelineMutex] is NOT owned by
 * this collaborator — it STAYS in the orchestrator. The two entry points here
 * ([restorePurchasesAssumingLocked], [syncCurrentPurchasesAssumingLocked]) assume
 * the pipeline lock is already held; the orchestrator acquires the mutex and then
 * calls them (e.g. `pipelineMutex.withLock { restoreSyncCoordinator.restorePurchasesAssumingLocked(...) }`).
 * The post-lock `retryWakeScheduler.scheduleNextRetryWake(...)` also stays in the
 * orchestrator. This class never touches [pipelineMutex] or the retry-wake
 * scheduler and therefore can never re-enter the lock.
 *
 * Shared logic that other (orchestrator-resident) flows also need — entitlement
 * resolution, enqueue-and-process, queue-item construction, posted-ledger
 * finalization, deferred-callback resolution — stays in the orchestrator and is
 * supplied here as callbacks so there is exactly one implementation. It also
 * collaborates with the [AppActorReceiptQueueDrainer] for the post-sync drain.
 */
internal class AppActorRestoreSyncCoordinator(
    private val backendClient: AppActorBackendClient,
    private val storeAdapter: AppActorStoreAdapter,
    private val queueStore: AppActorReceiptQueueStore,
    private val customerManager: AppActorCustomerManager,
    private val identityStore: AppActorIdentityStore,
    private val receiptQueueDrainer: AppActorReceiptQueueDrainer,
    private val dateProviderMillis: () -> Long,
    private val ensureProductEntitlements: suspend (refreshIfMissing: Boolean) -> Map<String, List<String>>,
    private val enqueueAndProcess: suspend (
        purchase: AppActorStorePurchase,
        productEntitlements: Map<String, List<String>>,
        appUserIdOverride: String?,
        sourceIntent: String,
        clientPurchaseContext: AppActorClientPurchaseContext?,
    ) -> ProcessingOutcome,
    private val normalizePurchaseForPosting: suspend (AppActorStorePurchase) -> AppActorStorePurchase,
    private val resolveUnknownOneTimePurchase: suspend (
        purchase: AppActorStorePurchase,
        productEntitlements: Map<String, List<String>>,
    ) -> AppActorStorePurchase?,
    private val consumePendingPurchaseUpdateContext: (AppActorStorePurchase) -> AppActorPaymentProcessor.PurchaseUpdateContext?,
    // Returns the current user's customer info when it fetched it.
    private val resolveDeferredPurchaseCallbackIfNeeded: suspend (
        purchaseToken: String,
        receiptAppUserId: String,
        customerInfo: AppActorCustomerInfo,
        emitCallback: Boolean,
    ) -> AppActorCustomerInfo?,
    private val markPurchasePosted: (AppActorReceiptQueueItem) -> Unit,
    private val finalizePostedPurchase: suspend (AppActorReceiptQueueItem) -> Boolean,
    private val makeQueueItem: (
        purchase: AppActorStorePurchase,
        appUserIdOverride: String?,
        sourceIntent: String,
    ) -> AppActorReceiptQueueItem,
    private val queueItemForIncomingPurchase: (AppActorReceiptQueueItem) -> AppActorReceiptQueueItem,
    private val playSnapshotStore: AppActorPlaySnapshotStore? = null,
    private val beforeReceipt: suspend (String) -> Unit = {},
    private val hasPendingEntryForUser: (purchaseToken: String, appUserId: String) -> Boolean = { _, _ -> false },
) {

    internal enum class LifecycleSyncTrigger {
        Launch,
        Foreground,
    }

    // Only debounce a failed batch if Play still reports exactly the same purchases.
    private data class DeferredSync(val user: String, val at: Long, val purchases: List<AppActorStorePurchase>)
    private var deferredSync: DeferredSync? = null

    internal data class CurrentPurchasesSyncMetadata(
        val sourceIntent: String,
        val source: String,
        val clientDeliverySource: AppActorClientDeliverySource,
    ) {
        fun clientPurchaseContext(observedAtMillis: Long): AppActorClientPurchaseContext {
            return AppActorClientPurchaseContext(
                clientObservedAtMillis = observedAtMillis,
                clientDeliverySource = clientDeliverySource,
            )
        }

        companion object {
            fun foregroundSync(): CurrentPurchasesSyncMetadata {
                return CurrentPurchasesSyncMetadata(
                    sourceIntent = SOURCE_INTENT_SYNC,
                    source = "foreground_sync",
                    clientDeliverySource = AppActorClientDeliverySource.ForegroundSync,
                )
            }

            fun restoreFallback(): CurrentPurchasesSyncMetadata {
                return CurrentPurchasesSyncMetadata(
                    sourceIntent = SOURCE_INTENT_RESTORE,
                    source = "user_restore",
                    clientDeliverySource = AppActorClientDeliverySource.RestoreFlow,
                )
            }
        }
    }

    // Called under pipelineMutex. A failed batch should cost one backend attempt,
    // even when more chunks or a foreground drain are waiting behind it.
    private fun deferSyncChunk(
        chunk: List<AppActorStorePurchase>,
        userId: String,
        metadata: CurrentPurchasesSyncMetadata,
        failure: Throwable? = null,
    ): Boolean {
        val now = dateProviderMillis()
        val cooldown = receiptQueueDrainer.activeRateLimitCooldown(now) ?: run {
            if (failure == null || !com.appactor.android.managers.shouldFallbackToCache(failure)) return false
            val retryAfter = (failure as? AppActorBackendException.Http)?.retryAfterSeconds
            AppActorRetryPolicy.nextRetryAtMillis(now, 1, retryAfter).also(queueStore::setRateLimitCooldownMillis)
        }
        val context = metadata.clientPurchaseContext(now)
        chunk.forEach { purchase ->
            val item = queueItemForIncomingPurchase(makeQueueItem(purchase, userId, metadata.sourceIntent))
            queueStore.upsert(item.copy(
                nextRetryAtMillis = cooldown,
                clientObservedAt = context.clientObservedAt,
                clientDeliverySource = context.clientDeliverySource.wireValue,
            ))
        }
        return true
    }

    suspend fun syncCurrentPurchasesAssumingLocked(
        limit: Int = 20,
        appUserIdOverride: String? = null,
        excludedPurchaseTokens: Set<String> = emptySet(),
        refreshEntitlementsIfMissing: Boolean = true,
        metadata: CurrentPurchasesSyncMetadata = CurrentPurchasesSyncMetadata.foregroundSync(),
        unfinishedOnly: Boolean = false,
    ): AppActorCustomerInfo? {
        val appUserId = appUserIdOverride
            ?.takeIf { it.isNotBlank() }
            ?: identityStore.currentAppUserId
            ?: identityStore.ensureAppUserId()
        val productEntitlements = ensureProductEntitlements(refreshEntitlementsIfMissing)
        var latestCustomer: AppActorCustomerInfo? = null
        // A queued purchase keeps the user who bought it, so its outcome can carry another
        // user's customer info; only the current user's goes back to the caller.
        fun report(customerInfo: AppActorCustomerInfo?) {
            if (customerInfo != null && customerInfo.appUserId == identityStore.currentAppUserId) {
                latestCustomer = customerInfo
            }
        }
        val syncCandidates = mutableListOf<AppActorStorePurchase>()

        // The launch sweep takes only purchases nothing has handled yet, as iOS sweeps only
        // unfinished transactions. Posting a finished purchase for a fresh anonymous user (after
        // a logout, a reset or a reinstall) has the backend merge that user into the buyer and
        // undo the logout. Another user's queued purchases are posted by the drain below (and
        // dead letters by the launch retry) for that user. An unknown-type dead letter revives
        // only when its purchase is seen again, so it goes back through the queue, which keeps
        // a purchase-flow receipt with its buyer.
        val queue = queueStore.snapshot()
        val restoring = metadata.sourceIntent == SOURCE_INTENT_RESTORE
        val skippedPurchaseTokens = if (restoring) {
            excludedPurchaseTokens
        } else {
            excludedPurchaseTokens + queue.otherUserQueuedTokens(appUserId)
        }
        val revivablePurchaseTokens = queue.filter { it.isRecoverableDeadLetter && it.appUserId == appUserId }
            .mapTo(HashSet()) { it.purchaseToken }
        val allowedIds = identityStore.allowedObfuscatedAccountIds(appUserId)

        storeAdapter.queryActivePurchases().filter { it.purchaseState == AppActorStorePurchaseState.Purchased }.forEach { purchase ->
            if (purchase.purchaseToken in skippedPurchaseTokens ||
                (unfinishedOnly && (purchase.isAcknowledged || queueStore.pendingInAnotherProject(purchase.purchaseToken)))
            ) {
                return@forEach
            }
            val normalized = normalizePurchaseForPosting(purchase)
            val pendingUpdateContext = consumePendingPurchaseUpdateContext(normalized)
            val pendingAppUserId = pendingUpdateContext?.appUserId?.takeIf { it.isNotBlank() } ?: appUserId
            val account = normalized.obfuscatedAccountId?.takeIf(String::isNotBlank)
            if (!restoring && account != null) {
                val buyerIds = if (pendingAppUserId == appUserId) allowedIds else identityStore.allowedObfuscatedAccountIds(pendingAppUserId)
                if (account !in buyerIds) return@forEach
            }
            if (pendingUpdateContext != null) {
                val customerInfo = enqueueAndProcess(
                    normalized,
                    productEntitlements,
                    pendingAppUserId,
                    pendingUpdateContext.sourceIntent,
                    pendingUpdateContext.clientPurchaseContext,
                ).finishedCustomerInfo ?: return@forEach
                report(customerInfo)
                report(
                    resolveDeferredPurchaseCallbackIfNeeded(
                        normalized.purchaseToken,
                        pendingAppUserId,
                        customerInfo,
                        identityStore.isCurrentUsersPurchase(pendingAppUserId),
                    )
                )
                return@forEach
            }
            if (normalized.productType == AppActorProductType.Unknown ||
                normalized.purchaseToken in revivablePurchaseTokens
            ) {
                report(
                    enqueueAndProcess(
                        normalized,
                        productEntitlements,
                        appUserId,
                        metadata.sourceIntent,
                        metadata.clientPurchaseContext(dateProviderMillis()),
                    ).finishedCustomerInfo
                )
            } else {
                syncCandidates += normalized
            }
        }

        // The backend takes at most MAX_PURCHASES_PER_REQUEST purchases per sync request. A chunk
        // that adopts a canonical id passes it on to the next.
        var syncAppUserId = appUserId
        syncCandidates.chunked(MAX_PURCHASES_PER_REQUEST).forEach { chunk ->
            if (deferSyncChunk(chunk, syncAppUserId, metadata)) return@forEach
            try {
                val syncContext = metadata.clientPurchaseContext(dateProviderMillis())
                beforeReceipt(syncAppUserId)
                val response = backendClient.postGoogleSync(
                    AppActorGoogleSyncRequestDTO(
                        appUserId = syncAppUserId,
                        obfuscatedAccountId = appActorGoogleObfuscatedAccountId(syncAppUserId),
                        obfuscatedProfileId = null,
                        sourceIntent = metadata.sourceIntent,
                        source = metadata.source,
                        observedAt = isoNow(),
                        clientPurchaseAttemptStartedAt = syncContext.clientPurchaseAttemptStartedAt,
                        clientObservedAt = syncContext.clientObservedAt,
                        clientDeliverySource = syncContext.clientDeliverySource.wireValue,
                        clientPurchaseAttemptId = syncContext.clientPurchaseAttemptId,
                        sdkOriginated = syncContext.sdkOriginated,
                        sdkVersion = syncContext.sdkVersion,
                        purchases = chunk.map { it.toRestorePurchaseDTO() },
                    )
                )
                val body = requireNotNull(response.body) { "Google sync response body was null." }
                val resolvedAppUserId = adoptResolvedAppUserId(
                    requestedAppUserId = syncAppUserId,
                    resolvedAppUserId = body.appUserId,
                )
                syncAppUserId = resolvedAppUserId
                report(completeSyncChunk(
                    chunk, body, response.signatureVerified, resolvedAppUserId,
                    productEntitlements, metadata.sourceIntent, syncContext,
                ))
            } catch (throwable: Throwable) {
                if (throwable is CancellationException) throw throwable
                if (deferSyncChunk(chunk, syncAppUserId, metadata, throwable)) return@forEach
                chunk.forEach { purchase ->
                    report(
                        enqueueAndProcess(
                            purchase,
                            productEntitlements,
                            syncAppUserId,
                            metadata.sourceIntent,
                            metadata.clientPurchaseContext(dateProviderMillis()),
                        ).finishedCustomerInfo
                    )
                }
            }
        }

        // A pending purchase resolves only through its own receipt: above when it posts, or in a
        // drain. One whose post was queued or rejected stays pending, so it isn't reported as
        // resolved with customer info from other purchases.
        report(receiptQueueDrainer.drainAllAssumingLocked(limit))

        return latestCustomer
    }

    suspend fun syncLifecyclePurchasesAssumingLocked(
        limit: Int = 20,
        appUserIdOverride: String? = null,
        trigger: LifecycleSyncTrigger,
    ): AppActorCustomerInfo? = syncLifecyclePurchasesWithSnapshotAssumingLocked(
        limit = limit,
        appUserIdOverride = appUserIdOverride,
        trigger = trigger,
    ).customerInfo

    suspend fun syncLifecyclePurchasesWithSnapshotAssumingLocked(
        limit: Int = 20,
        appUserIdOverride: String? = null,
        trigger: LifecycleSyncTrigger,
    ): AppActorLifecycleSyncResult {
        val initialAppUserId = appUserIdOverride
            ?.takeIf { it.isNotBlank() }
            ?: identityStore.currentAppUserId
            ?: identityStore.ensureAppUserId()
        val rawActivePurchases = storeAdapter.queryActivePurchases()
        val activePurchases = rawActivePurchases.filter {
            it.purchaseState == AppActorStorePurchaseState.Purchased && !queueStore.pendingInAnotherProject(it.purchaseToken)
        }
        val previousFailure = deferredSync
        if (trigger == LifecycleSyncTrigger.Foreground && previousFailure?.user == initialAppUserId &&
            previousFailure.purchases == activePurchases &&
            dateProviderMillis() - previousFailure.at in 0L until FOREGROUND_SYNC_COOLDOWN_MS
        ) {
            return AppActorLifecycleSyncResult(
                customerInfo = null,
                scannedAppUserId = identityStore.currentAppUserId ?: initialAppUserId,
                activePurchases = activePurchases,
            )
        }
        deferredSync = null

        val productEntitlements = ensureProductEntitlements(false)
        var latestCustomer: AppActorCustomerInfo? = null
        fun report(customerInfo: AppActorCustomerInfo?) {
            if (customerInfo != null && customerInfo.appUserId == identityStore.currentAppUserId) {
                latestCustomer = customerInfo
            }
        }

        val snapshotStore = playSnapshotStore
        val previousSnapshot = snapshotStore?.loadSnapshot(initialAppUserId)
        val previousEntries = previousSnapshot?.entries.orEmpty()
        val allowedObfuscatedIds = identityStore.allowedObfuscatedAccountIds(initialAppUserId)
        val queue = queueStore.snapshot()
        val otherUserQueuedTokens = queue.otherUserQueuedTokens(initialAppUserId)
        val revivablePurchaseTokens = queue.filter { it.isRecoverableDeadLetter && it.appUserId == initialAppUserId }
            .mapTo(HashSet()) { it.purchaseToken }

        val eligiblePurchases = activePurchases
            .map { normalizePurchaseForPosting(it) }
            .filter { purchase ->
                if (purchase.purchaseToken in otherUserQueuedTokens) return@filter false
                val account = purchase.obfuscatedAccountId?.takeIf(String::isNotBlank)
                if (account != null && account !in allowedObfuscatedIds) return@filter false
                !purchase.isAcknowledged ||
                    hasPendingEntryForUser(purchase.purchaseToken, initialAppUserId) ||
                    purchase.purchaseToken in revivablePurchaseTokens ||
                    purchase.purchaseToken in previousEntries ||
                    account != null
            }

        val individuallyProcessed = mutableListOf<AppActorStorePurchase>()
        val batchEligible = mutableListOf<AppActorStorePurchase>()

        eligiblePurchases.forEach { normalized ->
            val pendingUpdateContext = consumePendingPurchaseUpdateContext(normalized)
            if (pendingUpdateContext != null) {
                val pendingAppUserId = pendingUpdateContext.appUserId?.takeIf { it.isNotBlank() } ?: initialAppUserId
                val customerInfo = enqueueAndProcess(
                    normalized,
                    productEntitlements,
                    pendingAppUserId,
                    pendingUpdateContext.sourceIntent,
                    pendingUpdateContext.clientPurchaseContext,
                ).finishedCustomerInfo
                if (customerInfo != null) {
                    if (pendingAppUserId == initialAppUserId) {
                        individuallyProcessed += normalized
                    }
                    report(customerInfo)
                    report(
                        resolveDeferredPurchaseCallbackIfNeeded(
                            normalized.purchaseToken,
                            pendingAppUserId,
                            customerInfo,
                            identityStore.isCurrentUsersPurchase(pendingAppUserId),
                        )
                    )
                }
                return@forEach
            }
            if (normalized.productType == AppActorProductType.Unknown ||
                normalized.purchaseToken in revivablePurchaseTokens
            ) {
                val outcome = enqueueAndProcess(
                    normalized,
                    productEntitlements,
                    initialAppUserId,
                    SOURCE_INTENT_SYNC,
                    CurrentPurchasesSyncMetadata.foregroundSync().clientPurchaseContext(dateProviderMillis()),
                )
                if (outcome is ProcessingOutcome.Success || outcome is ProcessingOutcome.AlreadyPosted) {
                    individuallyProcessed += normalized
                }
                report(outcome.finishedCustomerInfo)
            } else {
                batchEligible += normalized
            }
        }

        val presentTokens = activePurchases.mapTo(HashSet()) { it.purchaseToken }
        val settledTokens = buildSet {
            individuallyProcessed.forEach { add(it.purchaseToken) }
            batchEligible.forEach { add(it.purchaseToken) }
        }
        val hasUnsettledEligibleSub = eligiblePurchases.any { purchase ->
            purchase.productType == AppActorProductType.Subscription &&
                purchase.purchaseToken !in settledTokens
        }
        val vanishedSubExists = !hasUnsettledEligibleSub && previousEntries.values.any { previous ->
            previous.productType == AppActorProductType.Subscription.wireValue &&
                previous.purchaseToken !in presentTokens
        }
        val changedOrNewBatch = batchEligible.filter { purchase ->
            val previous = previousEntries[purchase.purchaseToken]
            !purchase.isAcknowledged ||
                previous == null ||
                previous.orderId != purchase.orderId ||
                previous.isAutoRenewing != purchase.isAutoRenewing ||
                (purchase.basePlanId != null && previous.basePlanId != purchase.basePlanId)
        }

        if (vanishedSubExists || changedOrNewBatch.isNotEmpty()) {
            // A retryable sync failure must not leave the previous free snapshot fresh for hours.
            customerManager.resetFreshness(initialAppUserId)
            val snapshotPurchases = (
                individuallyProcessed.filter { it.productType == AppActorProductType.Subscription } +
                    batchEligible
                ).distinctBy { it.purchaseToken }
            val purchasesToSync = if (vanishedSubExists) snapshotPurchases else changedOrNewBatch
            val syncMetadata = CurrentPurchasesSyncMetadata.foregroundSync()
            var syncAppUserId = initialAppUserId
            var allChunksSucceeded = true
            var deferredByBatch = false
            val chunks = if (purchasesToSync.isEmpty()) {
                listOf(emptyList())
            } else {
                purchasesToSync.chunked(MAX_PURCHASES_PER_REQUEST)
            }
            chunks.forEachIndexed { index, chunk ->
                if (deferSyncChunk(chunk, syncAppUserId, syncMetadata)) {
                    allChunksSucceeded = false
                    return@forEachIndexed
                }
                try {
                    val syncContext = syncMetadata.clientPurchaseContext(dateProviderMillis())
                    beforeReceipt(syncAppUserId)
                    val response = backendClient.postGoogleSync(
                        AppActorGoogleSyncRequestDTO(
                            appUserId = syncAppUserId,
                            obfuscatedAccountId = appActorGoogleObfuscatedAccountId(syncAppUserId),
                            obfuscatedProfileId = null,
                            sourceIntent = syncMetadata.sourceIntent,
                            source = syncMetadata.source,
                            observedAt = isoNow(),
                            clientPurchaseAttemptStartedAt = syncContext.clientPurchaseAttemptStartedAt,
                            clientObservedAt = syncContext.clientObservedAt,
                            clientDeliverySource = syncContext.clientDeliverySource.wireValue,
                            clientPurchaseAttemptId = syncContext.clientPurchaseAttemptId,
                            sdkOriginated = syncContext.sdkOriginated,
                            sdkVersion = syncContext.sdkVersion,
                            authoritativeSnapshot = if (vanishedSubExists && index == 0) true else null,
                            purchases = chunk.map { it.toRestorePurchaseDTO() },
                        )
                    )
                    val body = requireNotNull(response.body) { "Google sync response body was null." }
                    if (body.results.any { it.status == "retryable_error" }) {
                        // Backend skips absent-token reconciliation on retryable Loop-1 errors, so
                        // preserve playSnapshotStore until a clean snapshot confirms vanished subs.
                        deferredByBatch = true
                        allChunksSucceeded = false
                    }
                    val resolvedAppUserId = adoptResolvedAppUserId(
                        requestedAppUserId = syncAppUserId,
                        resolvedAppUserId = body.appUserId,
                    )
                    syncAppUserId = resolvedAppUserId
                    report(completeSyncChunk(
                        chunk, body, response.signatureVerified, resolvedAppUserId,
                        productEntitlements, syncMetadata.sourceIntent, syncContext,
                    ))
                } catch (throwable: Throwable) {
                    if (throwable is CancellationException) throw throwable
                    allChunksSucceeded = false
                    if (deferSyncChunk(chunk, syncAppUserId, syncMetadata, throwable)) return@forEachIndexed
                    chunk.forEach { purchase ->
                        report(
                            enqueueAndProcess(
                                purchase,
                                productEntitlements,
                                syncAppUserId,
                                syncMetadata.sourceIntent,
                                syncMetadata.clientPurchaseContext(dateProviderMillis()),
                            ).finishedCustomerInfo
                        )
                    }
                }
            }
            if (allChunksSucceeded && snapshotStore != null) {
                val syncedPurchases = individuallyProcessed + batchEligible
                snapshotStore.saveSnapshot(syncAppUserId, syncedPurchases)
            } else if (deferredByBatch) {
                deferredSync = DeferredSync(syncAppUserId, dateProviderMillis(), activePurchases)
            }
        } else if (individuallyProcessed.isNotEmpty() && snapshotStore != null) {
            snapshotStore.saveSnapshot(initialAppUserId, individuallyProcessed + batchEligible)
        }

        report(receiptQueueDrainer.drainAllAssumingLocked(limit))
        return AppActorLifecycleSyncResult(
            customerInfo = latestCustomer,
            scannedAppUserId = identityStore.currentAppUserId ?: initialAppUserId,
            activePurchases = activePurchases,
        )
    }

    suspend fun restorePurchasesAssumingLocked(
        maxPurchases: Int = 500,
        appUserIdOverride: String? = null,
    ): AppActorCustomerInfo {
        val batchSize = maxPurchases.coerceAtLeast(1)
        var currentAppUserId = appUserIdOverride
            ?.takeIf { it.isNotBlank() }
            ?: identityStore.currentAppUserId
            ?: identityStore.ensureAppUserId()
        val activePurchases = storeAdapter.queryActivePurchases().filter { it.purchaseState == AppActorStorePurchaseState.Purchased }
        val historyPurchases = storeAdapter.queryPurchaseHistory()
        if (activePurchases.isEmpty() && historyPurchases.isEmpty()) {
            return customerManager.getCustomerInfo(currentAppUserId, forceRefresh = true)
        }

        val productEntitlements = ensureProductEntitlements(true)
        val restorePlan = buildRestorePlan(
            activePurchases = activePurchases,
            historyPurchases = historyPurchases,
            productEntitlements = productEntitlements,
        )
        if (restorePlan.bulkCandidates.isEmpty()) {
            val syncCustomer = if (restorePlan.followUpSyncRequired) {
                syncCurrentPurchasesAssumingLocked(
                    limit = batchSize,
                    appUserIdOverride = currentAppUserId,
                    metadata = CurrentPurchasesSyncMetadata.restoreFallback(),
                )
            } else {
                null
            }
            currentAppUserId = identityStore.currentAppUserId ?: currentAppUserId
            if (syncCustomer != null) {
                return syncCustomer
            }
            return customerManager.getCustomerInfo(
                currentAppUserId,
                forceRefresh = true,
            )
        }

        val restoreBatches = restorePlan.bulkCandidates.chunked(minOf(batchSize, MAX_PURCHASES_PER_REQUEST))
        val shouldRunFollowUpSync = restorePlan.followUpSyncRequired

        var latestBatchCustomer: AppActorCustomerInfo? = null
        for (batchIndex in restoreBatches.indices) {
            val batch = restoreBatches[batchIndex]
            try {
                val restoreContext = AppActorClientPurchaseContext.restoreFlow(dateProviderMillis())
                val activeCandidates = batch
                    .filter { it.isActive }
                    .map { it.purchase }
                beforeReceipt(currentAppUserId)
                val response = backendClient.postGoogleRestore(
                    AppActorGoogleRestoreRequestDTO(
                        appUserId = currentAppUserId,
                        obfuscatedAccountId = appActorGoogleObfuscatedAccountId(currentAppUserId),
                        obfuscatedProfileId = null,
                        sourceIntent = SOURCE_INTENT_RESTORE,
                        source = "user_restore",
                        observedAt = isoNow(),
                        clientPurchaseAttemptStartedAt = restoreContext.clientPurchaseAttemptStartedAt,
                        clientObservedAt = restoreContext.clientObservedAt,
                        clientDeliverySource = restoreContext.clientDeliverySource.wireValue,
                        clientPurchaseAttemptId = restoreContext.clientPurchaseAttemptId,
                        sdkOriginated = restoreContext.sdkOriginated,
                        sdkVersion = restoreContext.sdkVersion,
                        purchases = batch.map { it.purchase.toRestorePurchaseDTO() },
                    )
                )
                val body = requireNotNull(response.body) { "Google restore response body was null." }
                val resolvedAppUserId = adoptResolvedAppUserId(
                    requestedAppUserId = currentAppUserId,
                    resolvedAppUserId = body.appUserId,
                )
                currentAppUserId = resolvedAppUserId
                val successfulPurchaseKeys = successfulBatchPurchaseKeys(
                    purchases = activeCandidates,
                    successCount = body.restoredCount,
                    results = body.results,
                )
                val successfullyRestoredActivePurchases = activeCandidates.filter { purchase ->
                    successfulPurchaseKeys.contains(batchPurchaseKey(purchase))
                }
                finalizeRestoredActivePurchases(
                    purchases = successfullyRestoredActivePurchases,
                    appUserId = resolvedAppUserId,
                )
                playSnapshotStore?.mergePurchases(resolvedAppUserId, successfullyRestoredActivePurchases)
                val restoredCustomer = customerManager.seedEnvelope(
                    appUserId = resolvedAppUserId,
                    envelope = AppActorCustomerEnvelopeDTO(
                        snapshotDate = body.snapshotDate,
                        requestDate = body.requestDate,
                        requestDateMs = body.requestDateMs,
                        requestId = body.requestId,
                        appUserId = resolvedAppUserId,
                        customer = body.customer,
                    ),
                    eTag = null,
                    verified = response.signatureVerified,
                    productEntitlements = productEntitlements,
                )
                latestBatchCustomer = enqueueFailedBatchPurchases(
                    activeCandidates,
                    successfulPurchaseKeys,
                    body.results,
                    productEntitlements,
                    resolvedAppUserId,
                    SOURCE_INTENT_RESTORE,
                    restoreContext,
                ) ?: restoredCustomer
                successfullyRestoredActivePurchases.forEach { purchase ->
                    resolveDeferredPurchaseCallbackIfNeeded(
                        purchase.purchaseToken,
                        resolvedAppUserId,
                        restoredCustomer,
                        true,
                    )
                }
            } catch (throwable: Throwable) {
                if (throwable is CancellationException) throw throwable
                val fallbackCustomer = runCatching {
                    val syncCustomer = syncCurrentPurchasesAssumingLocked(
                        limit = batchSize,
                        appUserIdOverride = currentAppUserId,
                        metadata = CurrentPurchasesSyncMetadata.restoreFallback(),
                    )
                    currentAppUserId = identityStore.currentAppUserId ?: currentAppUserId
                    syncCustomer ?: customerManager.getCustomerInfo(
                        currentAppUserId,
                        forceRefresh = true,
                    )
                }.onFailure(::throwIfCancellation)
                val remainingHistoryRestore = restoreBatches
                    .subList(batchIndex, restoreBatches.size)
                    .any { remainingBatch -> remainingBatch.any { !it.isActive } }
                if (remainingHistoryRestore) {
                    val error = restoreFailure(throwable, "Failed to restore full Google Play purchase history.")
                    fallbackCustomer.exceptionOrNull()?.let(error::addSuppressed)
                    throw error
                }
                return fallbackCustomer.getOrElse { syncThrowable ->
                    throw restoreFailure(syncThrowable, "Failed to restore Google Play purchases.")
                }
            }
        }
        val followUpCustomer = if (shouldRunFollowUpSync) {
            syncCurrentPurchasesAssumingLocked(
                limit = batchSize,
                appUserIdOverride = currentAppUserId,
                excludedPurchaseTokens = restorePlan.restoredActivePurchaseTokens,
                metadata = CurrentPurchasesSyncMetadata.restoreFallback(),
            )
        } else {
            null
        }
        return followUpCustomer
            ?: latestBatchCustomer
            ?: customerManager.getCustomerInfo(
                currentAppUserId,
                forceRefresh = true,
            )
    }

    private suspend fun buildRestorePlan(
        activePurchases: List<AppActorStorePurchase>,
        historyPurchases: List<com.appactor.android.billing.AppActorStorePurchaseHistoryRecord>,
        productEntitlements: Map<String, List<String>>,
    ): RestorePlan {
        val normalizedHistory = LinkedHashMap<String, AppActorStorePurchase>()
        historyPurchases.forEach { historyRecord ->
            val normalized = normalizeHistoryPurchaseForRestore(historyRecord, productEntitlements)
            normalizedHistory[restoreDedupKey(normalized)] = normalized
        }

        val normalizedActive = LinkedHashMap<String, AppActorStorePurchase>()
        activePurchases.forEach { activePurchase ->
            val normalized = normalizePurchaseForPosting(activePurchase)
            normalizedActive[restoreDedupKey(normalized)] = normalized
        }

        val orderedKeys = linkedSetOf<String>().apply {
            addAll(normalizedHistory.keys)
            addAll(normalizedActive.keys)
        }
        val bulkCandidates = mutableListOf<RestoreCandidate>()
        var followUpSyncRequired = false

        orderedKeys.forEach { key ->
            val active = normalizedActive[key]
            val history = normalizedHistory[key]
            if (active != null) {
                val merged = mergeRestorePurchases(active = active, history = history)
                if (merged.productType == AppActorProductType.Unknown) {
                    followUpSyncRequired = true
                } else {
                    bulkCandidates += RestoreCandidate(
                        purchase = merged,
                        isActive = true,
                    )
                }
            } else if (history != null && history.productType != AppActorProductType.Unknown) {
                bulkCandidates += RestoreCandidate(
                    purchase = history,
                    isActive = false,
                )
            } else if (history != null) {
                // History-only purchase with Unknown type — cannot be sent in bulk
                // restore. Defer to the follow-up sync, which posts what Play still
                // lists as a one-time receipt for the backend to type.
                followUpSyncRequired = true
            }
        }

        return RestorePlan(
            bulkCandidates = bulkCandidates,
            followUpSyncRequired = followUpSyncRequired,
            restoredActivePurchaseTokens = bulkCandidates
                .asSequence()
                .filter { it.isActive }
                .map { it.purchase.purchaseToken }
                .toSet(),
        )
    }

    private suspend fun normalizeHistoryPurchaseForRestore(
        historyRecord: com.appactor.android.billing.AppActorStorePurchaseHistoryRecord,
        productEntitlements: Map<String, List<String>>,
    ): AppActorStorePurchase {
        val historyPurchase = historyRecord.toStorePurchase()
        if (historyPurchase.productType != AppActorProductType.Unknown) {
            return historyPurchase
        }
        return resolveUnknownOneTimePurchase(
            historyPurchase,
            productEntitlements,
        ) ?: historyPurchase
    }

    private fun mergeRestorePurchases(
        active: AppActorStorePurchase,
        history: AppActorStorePurchase?,
    ): AppActorStorePurchase {
        if (history == null) return active
        return active.copy(
            productType = if (active.productType != AppActorProductType.Unknown) {
                active.productType
            } else {
                history.productType
            },
            orderId = active.orderId ?: history.orderId,
            basePlanId = active.basePlanId ?: history.basePlanId,
            offerId = active.offerId ?: history.offerId,
            priceAmountMicros = active.priceAmountMicros ?: history.priceAmountMicros,
            currencyCode = active.currencyCode ?: history.currencyCode,
            isAutoRenewing = active.isAutoRenewing ?: history.isAutoRenewing,
            obfuscatedAccountId = active.obfuscatedAccountId ?: history.obfuscatedAccountId,
            rawPurchaseData = active.rawPurchaseData ?: history.rawPurchaseData,
            purchaseSignature = active.purchaseSignature ?: history.purchaseSignature,
        )
    }

    private suspend fun completeSyncChunk(
        chunk: List<AppActorStorePurchase>,
        body: AppActorGoogleSyncResponseDTO,
        verified: Boolean,
        userId: String,
        entitlements: Map<String, List<String>>,
        source: String,
        context: AppActorClientPurchaseContext,
    ): AppActorCustomerInfo {
        val successful = successfulBatchPurchaseKeys(chunk, body.syncedCount, body.results)
        finalizeRestoredActivePurchases(chunk.filter { batchPurchaseKey(it) in successful }, userId)
        val customer = customerManager.seedEnvelope(
            appUserId = userId,
            envelope = AppActorCustomerEnvelopeDTO(
                snapshotDate = body.snapshotDate,
                requestDate = body.requestDate, requestDateMs = body.requestDateMs,
                requestId = body.requestId, appUserId = userId, customer = body.customer,
            ),
            eTag = null,
            verified = verified,
            productEntitlements = entitlements,
        )
        // Individual successes can supersede the snapshot that came with a partial batch.
        return enqueueFailedBatchPurchases(chunk, successful, body.results, entitlements, userId, source, context) ?: customer
    }

    private suspend fun finalizeRestoredActivePurchases(
        purchases: List<AppActorStorePurchase>,
        appUserId: String,
    ) {
        purchases.forEach { purchase ->
            val finishItem = buildRestoreFinishItem(
                purchase = purchase,
                appUserId = appUserId,
            )
            queueStore.update(finishItem)
            markPurchasePosted(finishItem)
            val finished = finalizePostedPurchase(finishItem)
            if (finished) {
                queueStore.remove(finishItem.key)
            } else {
                queueStore.update(
                    finishItem.copy(
                        nextRetryAtMillis = dateProviderMillis(),
                        lastUpdatedAtMillis = dateProviderMillis(),
                    )
                )
            }
        }
    }

    /**
     * Enqueue purchases that failed in a batch sync/restore individually so they
     * enter the normal pipeline and are eventually finalized at Google. Without
     * this, partial-success batches leave purchases unacknowledged and Google
     * auto-refunds them after 3 days.
     */
    private suspend fun enqueueFailedBatchPurchases(
        candidates: List<AppActorStorePurchase>,
        successfulKeys: Set<String>,
        results: List<AppActorGoogleBatchResultDTO>,
        productEntitlements: Map<String, List<String>>,
        appUserId: String,
        sourceIntent: String,
        clientPurchaseContext: AppActorClientPurchaseContext,
    ): AppActorCustomerInfo? {
        var latest: AppActorCustomerInfo? = null
        val retryableKeys = results.asSequence()
            .filter { it.status == "retryable_error" }
            .map(::batchPurchaseKey)
            .toSet()
        candidates.filter { !successfulKeys.contains(batchPurchaseKey(it)) }
            .forEach {
                if (batchPurchaseKey(it) in retryableKeys) {
                    val item = makeQueueItem(it, appUserId, sourceIntent).copy(
                        clientPurchaseAttemptStartedAt = clientPurchaseContext.clientPurchaseAttemptStartedAt,
                        clientObservedAt = clientPurchaseContext.clientObservedAt,
                        clientDeliverySource = clientPurchaseContext.clientDeliverySource.wireValue,
                        clientPurchaseAttemptId = clientPurchaseContext.clientPurchaseAttemptId,
                        sdkOriginated = clientPurchaseContext.sdkOriginated,
                        sdkVersion = clientPurchaseContext.sdkVersion,
                    )
                    receiptQueueDrainer.deferBatchRetry(queueItemForIncomingPurchase(item))
                    return@forEach
                }
                enqueueAndProcess(
                    it,
                    productEntitlements,
                    appUserId,
                    sourceIntent,
                    clientPurchaseContext,
                ).finishedCustomerInfo?.takeIf { it.appUserId == appUserId }?.let { latest = it }
            }
        return latest
    }

    private fun adoptResolvedAppUserId(
        requestedAppUserId: String,
        resolvedAppUserId: String?,
    ): String {
        val finalAppUserId = resolvedAppUserId?.takeIf { it.isNotBlank() } ?: requestedAppUserId
        if (finalAppUserId != requestedAppUserId) {
            customerManager.clearCache(requestedAppUserId)
            // A reset or logout while the request was in flight must not be undone by its answer.
            identityStore.replaceAppUserId(expected = requestedAppUserId, appUserId = finalAppUserId)
        }
        return finalAppUserId
    }

    private fun buildRestoreFinishItem(
        purchase: AppActorStorePurchase,
        appUserId: String,
    ): AppActorReceiptQueueItem {
        val now = dateProviderMillis()
        val restoreItem = makeQueueItem(
            purchase,
            appUserId,
            SOURCE_INTENT_RESTORE,
        ).copy(
            shouldAcknowledge = !purchase.isAcknowledged &&
                (purchase.productType == AppActorProductType.Subscription ||
                    purchase.productType == AppActorProductType.NonConsumable ||
                    purchase.productType == AppActorProductType.NonRenewingSubscription),
            shouldConsume = false,
            phase = AppActorReceiptQueuePhase.NeedsFinish,
            nextRetryAtMillis = 0L,
            claimedAtMillis = null,
            lastUpdatedAtMillis = now,
            lastError = null,
        )
        val keyedRestoreItem = queueItemForIncomingPurchase(restoreItem)
        val existing = queueStore.get(keyedRestoreItem.key) ?: return keyedRestoreItem
        return existing.copy(
            appUserId = keyedRestoreItem.appUserId,
            packageName = keyedRestoreItem.packageName,
            environment = keyedRestoreItem.environment,
            productId = keyedRestoreItem.productId,
            productType = if (restoreItem.productType != AppActorProductType.Unknown.wireValue) {
                keyedRestoreItem.productType
            } else {
                existing.productType
            },
            purchaseToken = keyedRestoreItem.purchaseToken,
            purchaseTime = keyedRestoreItem.purchaseTime,
            purchaseState = keyedRestoreItem.purchaseState,
            orderId = keyedRestoreItem.orderId ?: existing.orderId,
            basePlanId = keyedRestoreItem.basePlanId ?: existing.basePlanId,
            offerId = keyedRestoreItem.offerId ?: existing.offerId,
            priceAmountMicros = keyedRestoreItem.priceAmountMicros ?: existing.priceAmountMicros,
            currencyCode = keyedRestoreItem.currencyCode ?: existing.currencyCode,
            isAutoRenewing = keyedRestoreItem.isAutoRenewing ?: existing.isAutoRenewing,
            obfuscatedAccountId = keyedRestoreItem.obfuscatedAccountId ?: existing.obfuscatedAccountId,
            sourceIntent = existing.sourceIntent,
            idempotencyKey = keyedRestoreItem.idempotencyKey,
            rawPurchaseData = keyedRestoreItem.rawPurchaseData ?: existing.rawPurchaseData,
            purchaseSignature = keyedRestoreItem.purchaseSignature ?: existing.purchaseSignature,
            clientPurchaseAttemptStartedAt = keyedRestoreItem.clientPurchaseAttemptStartedAt ?: existing.clientPurchaseAttemptStartedAt,
            clientObservedAt = keyedRestoreItem.clientObservedAt ?: existing.clientObservedAt,
            clientDeliverySource = keyedRestoreItem.clientDeliverySource ?: existing.clientDeliverySource,
            clientPurchaseAttemptId = keyedRestoreItem.clientPurchaseAttemptId ?: existing.clientPurchaseAttemptId,
            placement = existing.placement,
            sdkOriginated = keyedRestoreItem.sdkOriginated ?: existing.sdkOriginated,
            sdkVersion = keyedRestoreItem.sdkVersion ?: existing.sdkVersion,
            isAcknowledged = existing.isAcknowledged || keyedRestoreItem.isAcknowledged,
            shouldAcknowledge = existing.shouldAcknowledge || keyedRestoreItem.shouldAcknowledge,
            shouldConsume = existing.shouldConsume || keyedRestoreItem.shouldConsume,
            retryCount = existing.retryCount,
            nextRetryAtMillis = 0L,
            createdAtMillis = existing.createdAtMillis,
            lastUpdatedAtMillis = now,
            claimedAtMillis = null,
            phase = AppActorReceiptQueuePhase.NeedsFinish,
            lastError = null,
        )
    }

    private data class RestoreCandidate(
        val purchase: AppActorStorePurchase,
        val isActive: Boolean,
    )

    private data class RestorePlan(
        val bulkCandidates: List<RestoreCandidate>,
        val followUpSyncRequired: Boolean,
        val restoredActivePurchaseTokens: Set<String>,
    )

    private companion object {
        // GOOGLE_SYNC_MAX_PURCHASES_PER_REQUEST on the backend; a larger restore or sync gets a 400.
        const val MAX_PURCHASES_PER_REQUEST = 20
        const val FOREGROUND_SYNC_COOLDOWN_MS = 60_000L
        const val SOURCE_INTENT_RESTORE = "restore"
        const val SOURCE_INTENT_SYNC = "sync"
    }
}

// The canonical types for backend answers (a 5xx/429 Server error with its status and retry-after,
// the Signature errors), and the restore's own message where the exception's would say less.
private fun restoreFailure(throwable: Throwable, defaultMessage: String): AppActorError = when (throwable) {
    is AppActorBackendException.Network -> AppActorError.Network(defaultMessage, throwable)
    is AppActorBackendException.Decoding -> AppActorError.Unknown(defaultMessage, throwable)
    is AppActorError, is AppActorBackendException -> throwable.toAppActorError(defaultMessage)
    else -> AppActorError.Unknown(defaultMessage, throwable)
}

private fun AppActorStorePurchase.toRestorePurchaseDTO(): AppActorGoogleRestorePurchaseDTO {
    return AppActorGoogleRestorePurchaseDTO(
        productId = productId,
        productType = productType.wireValue,
        purchaseToken = purchaseToken,
        purchaseTime = purchaseTimeMillis.toString(),
        orderId = orderId,
        basePlanId = basePlanId,
        offerId = offerId,
        priceAmountMicros = priceAmountMicros,
        currency = currencyCode,
        isAutoRenewing = isAutoRenewing,
    )
}

private fun isoNow(): String = AppActorIso8601.format(Date())

private fun com.appactor.android.billing.AppActorStorePurchaseHistoryRecord.toStorePurchase(): AppActorStorePurchase {
    return AppActorStorePurchase(
        productId = productId,
        productType = productType,
        purchaseToken = purchaseToken,
        orderId = orderId,
        purchaseTimeMillis = purchaseTimeMillis,
        purchaseState = com.appactor.android.billing.AppActorStorePurchaseState.Purchased,
        basePlanId = basePlanId,
        offerId = offerId,
        priceAmountMicros = priceAmountMicros,
        currencyCode = currencyCode,
        isAcknowledged = false,
        isAutoRenewing = isAutoRenewing,
        obfuscatedAccountId = obfuscatedAccountId,
        rawPurchaseData = rawPurchaseData,
        purchaseSignature = purchaseSignature,
    )
}

private fun restoreDedupKey(purchase: AppActorStorePurchase): String {
    return listOf(
        purchase.purchaseToken,
        purchase.productId,
        purchase.purchaseTimeMillis.toString(),
    ).joinToString("|")
}

private fun batchPurchaseKey(purchase: AppActorStorePurchase): String {
    return listOf(
        purchase.purchaseToken,
        purchase.productId,
        purchase.basePlanId.orEmpty(),
        purchase.offerId.orEmpty(),
    ).joinToString("|")
}

private fun batchPurchaseKey(result: AppActorGoogleBatchResultDTO): String {
    return listOf(
        result.purchaseToken,
        result.productId,
        result.basePlanId.orEmpty(),
        result.offerId.orEmpty(),
    ).joinToString("|")
}

private fun successfulBatchPurchaseKeys(
    purchases: List<AppActorStorePurchase>,
    successCount: Int,
    results: List<AppActorGoogleBatchResultDTO>,
): Set<String> {
    if (results.isNotEmpty()) {
        return results
            .asSequence()
            .filter { it.status == "synced" }
            .map(::batchPurchaseKey)
            .toSet()
    }

    if (successCount < purchases.size) {
        return emptySet()
    }

    return purchases.asSequence().map(::batchPurchaseKey).toSet()
}

internal fun AppActorIdentityStore.allowedObfuscatedAccountIds(appUserId: String): Set<String> {
    val folded = foldedAppUser?.takeIf { it.into == appUserId }?.anonymousId
    return setOfNotNull(appActorGoogleObfuscatedAccountId(appUserId), folded?.let(::appActorGoogleObfuscatedAccountId))
}

internal fun List<AppActorReceiptQueueItem>.otherUserQueuedTokens(appUserId: String): Set<String> =
    filter { it.appUserId != appUserId }.mapTo(HashSet()) { it.purchaseToken }
