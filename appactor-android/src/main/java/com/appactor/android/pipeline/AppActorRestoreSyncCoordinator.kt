package com.appactor.android.pipeline

import com.appactor.android.backend.client.AppActorBackendClient
import com.appactor.android.backend.client.AppActorBackendException
import com.appactor.android.backend.dto.AppActorGoogleSyncRequestDTO
import com.appactor.android.billing.AppActorStoreAdapter
import com.appactor.android.billing.AppActorStorePurchase
import com.appactor.android.billing.AppActorStorePurchaseState
import com.appactor.android.managers.AppActorCustomerManager
import com.appactor.android.models.AppActorCustomerInfo
import com.appactor.android.models.AppActorProductType
import com.appactor.android.models.appActorGoogleObfuscatedAccountId
import com.appactor.android.storage.AppActorIdentityStore
import com.appactor.android.storage.AppActorPlaySnapshotStore
import com.appactor.android.storage.AppActorReceiptQueueItem
import com.appactor.android.storage.AppActorReceiptQueueStore
import com.appactor.android.storage.isCurrentUsersPurchase
import kotlinx.coroutines.CancellationException

internal data class AppActorLifecycleSyncResult(
    val customerInfo: AppActorCustomerInfo?,
    val scannedAppUserId: String,
    val activePurchases: List<AppActorStorePurchase>? = null,
)

/**
 * Plans and runs bulk restore and startup/foreground purchase syncing under the caller's lock.
 */
internal class AppActorRestoreSyncCoordinator(
    internal val backendClient: AppActorBackendClient,
    internal val storeAdapter: AppActorStoreAdapter,
    internal val queueStore: AppActorReceiptQueueStore,
    internal val customerManager: AppActorCustomerManager,
    internal val identityStore: AppActorIdentityStore,
    internal val receiptQueueDrainer: AppActorReceiptQueueDrainer,
    internal val dateProviderMillis: () -> Long,
    internal val ensureProductEntitlements: suspend (refreshIfMissing: Boolean) -> Map<String, List<String>>,
    internal val enqueueAndProcess: suspend (
        purchase: AppActorStorePurchase,
        productEntitlements: Map<String, List<String>>,
        appUserIdOverride: String?,
        sourceIntent: String,
        clientPurchaseContext: AppActorClientPurchaseContext?,
    ) -> ProcessingOutcome,
    internal val normalizePurchaseForPosting: suspend (AppActorStorePurchase) -> AppActorStorePurchase,
    internal val resolveUnknownOneTimePurchase: suspend (
        purchase: AppActorStorePurchase,
        productEntitlements: Map<String, List<String>>,
    ) -> AppActorStorePurchase?,
    internal val consumePendingPurchaseUpdateContext: (AppActorStorePurchase) -> AppActorPaymentProcessor.PurchaseUpdateContext?,
    // Returns the current user's customer info when it fetched it.
    internal val resolveDeferredPurchaseCallbackIfNeeded: suspend (
        purchaseToken: String,
        receiptAppUserId: String,
        customerInfo: AppActorCustomerInfo,
        emitCallback: Boolean,
    ) -> AppActorCustomerInfo?,
    internal val markPurchasePosted: (AppActorReceiptQueueItem) -> Unit,
    internal val finalizePostedPurchase: suspend (AppActorReceiptQueueItem) -> Boolean,
    internal val makeQueueItem: (
        purchase: AppActorStorePurchase,
        appUserIdOverride: String?,
        sourceIntent: String,
    ) -> AppActorReceiptQueueItem,
    internal val queueItemForIncomingPurchase: (AppActorReceiptQueueItem) -> AppActorReceiptQueueItem,
    internal val playSnapshotStore: AppActorPlaySnapshotStore? = null,
    internal val beforeReceipt: suspend (String) -> Unit = {},
    internal val hasPendingEntryForUser: (purchaseToken: String, appUserId: String) -> Boolean = { _, _ -> false },
    internal val hasAnyPendingEntry: (purchaseToken: String) -> Boolean = { false },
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

        // Keep launch sweeps limited to unhandled purchases; route unknown-type and revivable items via queue.
        val queue = queueStore.snapshot()
        val restoring = metadata.sourceIntent == SOURCE_INTENT_RESTORE
        val skippedPurchaseTokens = if (restoring) {
            excludedPurchaseTokens
        } else {
            excludedPurchaseTokens + queue.otherUserQueuedTokens(appUserId)
        }
        val revivablePurchaseTokens = queue.filter { it.isRecoverableDeadLetter && it.appUserId == appUserId }
            .mapTo(HashSet()) { it.purchaseToken }
        val attributedQueuedTokens = queue.attributedQueuedTokens()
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
            if (normalized.purchaseToken in attributedQueuedTokens) {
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

        // Split sync candidates into bounded request chunks, carrying forward any resolved user id.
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
        val attributedQueuedTokens = queue.attributedQueuedTokens()

        val eligiblePurchases = activePurchases
            .map { normalizePurchaseForPosting(it) }
            .filter { purchase ->
                if (purchase.purchaseToken in otherUserQueuedTokens) return@filter false
                // Check persisted pending entries BEFORE account-id filtering (matches syncCurrentPurchasesAssumingLocked)
                // so user A's pending purchase approved while closed recovers under A after logOut / switch to user B.
                val hasPending = hasAnyPendingEntry(purchase.purchaseToken)
                val account = purchase.obfuscatedAccountId?.takeIf(String::isNotBlank)
                if (!hasPending && account != null && account !in allowedObfuscatedIds) return@filter false
                hasPending ||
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
            val account = normalized.obfuscatedAccountId?.takeIf(String::isNotBlank)
            if (pendingUpdateContext != null) {
                val pendingAppUserId = pendingUpdateContext.appUserId?.takeIf { it.isNotBlank() } ?: initialAppUserId
                if (account != null) {
                    val buyerIds = if (pendingAppUserId == initialAppUserId) {
                        allowedObfuscatedIds
                    } else {
                        identityStore.allowedObfuscatedAccountIds(pendingAppUserId)
                    }
                    if (account !in buyerIds) return@forEach
                }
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
            if (account != null && account !in allowedObfuscatedIds) {
                return@forEach
            }
            if (normalized.purchaseToken in attributedQueuedTokens) {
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
                        // Preserve playSnapshotStore until a retry-free snapshot completes.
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
    ): AppActorCustomerInfo = restorePurchasesAssumingLockedInternal(
        maxPurchases = maxPurchases,
        appUserIdOverride = appUserIdOverride,
    )

    internal data class RestoreCandidate(
        val purchase: AppActorStorePurchase,
        val isActive: Boolean,
    )

    internal data class RestorePlan(
        val bulkCandidates: List<RestoreCandidate>,
        val followUpSyncRequired: Boolean,
        val restoredActivePurchaseTokens: Set<String>,
    )

    internal companion object {
        // Maximum purchases accepted per sync/restore request.
        const val MAX_PURCHASES_PER_REQUEST = 20
        const val FOREGROUND_SYNC_COOLDOWN_MS = 60_000L
        const val SOURCE_INTENT_RESTORE = "restore"
        const val SOURCE_INTENT_SYNC = "sync"
    }
}
