package com.appactor.android.pipeline

import com.appactor.android.pipeline.AppActorRestoreSyncCoordinator.Companion.MAX_PURCHASES_PER_REQUEST
import com.appactor.android.pipeline.AppActorRestoreSyncCoordinator.Companion.SOURCE_INTENT_RESTORE
import com.appactor.android.pipeline.AppActorRestoreSyncCoordinator.CurrentPurchasesSyncMetadata
import com.appactor.android.pipeline.AppActorRestoreSyncCoordinator.RestoreCandidate
import com.appactor.android.pipeline.AppActorRestoreSyncCoordinator.RestorePlan
import com.appactor.android.backend.client.AppActorBackendException
import com.appactor.android.backend.client.toAppActorError
import com.appactor.android.backend.dto.AppActorCustomerEnvelopeDTO
import com.appactor.android.backend.dto.AppActorGoogleBatchResultDTO
import com.appactor.android.backend.dto.AppActorGoogleRestorePurchaseDTO
import com.appactor.android.backend.dto.AppActorGoogleRestoreRequestDTO
import com.appactor.android.backend.dto.AppActorGoogleSyncResponseDTO
import com.appactor.android.billing.AppActorStorePurchase
import com.appactor.android.billing.AppActorStorePurchaseState
import com.appactor.android.internal.runtime.throwIfCancellation
import com.appactor.android.models.AppActorCustomerInfo
import com.appactor.android.models.AppActorError
import com.appactor.android.models.AppActorIso8601
import com.appactor.android.models.AppActorProductType
import com.appactor.android.models.appActorGoogleObfuscatedAccountId
import com.appactor.android.storage.AppActorIdentityStore
import com.appactor.android.storage.AppActorReceiptQueueItem
import com.appactor.android.storage.AppActorReceiptQueuePhase
import kotlinx.coroutines.CancellationException
import java.util.Date

internal suspend fun AppActorRestoreSyncCoordinator.restorePurchasesAssumingLockedInternal(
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
    val attributedQueuedTokens = queueStore.snapshot().attributedQueuedTokens()
    val restorePlan = buildRestorePlan(
        activePurchases = activePurchases,
        historyPurchases = historyPurchases,
        productEntitlements = productEntitlements,
        attributedQueuedTokens = attributedQueuedTokens,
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

internal suspend fun AppActorRestoreSyncCoordinator.buildRestorePlan(
    activePurchases: List<AppActorStorePurchase>,
    historyPurchases: List<com.appactor.android.billing.AppActorStorePurchaseHistoryRecord>,
    productEntitlements: Map<String, List<String>>,
    attributedQueuedTokens: Set<String>,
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
            if (merged.productType == AppActorProductType.Unknown ||
                merged.purchaseToken in attributedQueuedTokens
            ) {
                followUpSyncRequired = true
            } else {
                bulkCandidates += RestoreCandidate(
                    purchase = merged,
                    isActive = true,
                )
            }
        } else if (history != null &&
            history.productType != AppActorProductType.Unknown &&
            history.purchaseToken !in attributedQueuedTokens
        ) {
            bulkCandidates += RestoreCandidate(
                purchase = history,
                isActive = false,
            )
        } else if (history != null) {
            // History-only purchase with Unknown type or unposted attributed queued receipt —
            // cannot be sent in bulk restore. Defer to the follow-up sync, which drains queued
            // receipts through /v1/payment/receipts/google preserving screenContext.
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

internal suspend fun AppActorRestoreSyncCoordinator.normalizeHistoryPurchaseForRestore(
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

internal fun AppActorRestoreSyncCoordinator.mergeRestorePurchases(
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

internal suspend fun AppActorRestoreSyncCoordinator.completeSyncChunk(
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

internal suspend fun AppActorRestoreSyncCoordinator.finalizeRestoredActivePurchases(
    purchases: List<AppActorStorePurchase>,
    appUserId: String,
) {
    val attributedUnpostedTokens = queueStore.snapshot().attributedUnpostedTokens()
    purchases.forEach { purchase ->
        if (purchase.purchaseToken in attributedUnpostedTokens) return@forEach
        val finishItem = buildRestoreFinishItem(
            purchase = purchase,
            appUserId = appUserId,
        ) ?: return@forEach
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

/** Enqueues purchases that failed in a batch sync/restore individually for retry and acknowledgement. */
internal suspend fun AppActorRestoreSyncCoordinator.enqueueFailedBatchPurchases(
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

internal fun AppActorRestoreSyncCoordinator.adoptResolvedAppUserId(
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

internal fun AppActorRestoreSyncCoordinator.buildRestoreFinishItem(
    purchase: AppActorStorePurchase,
    appUserId: String,
): AppActorReceiptQueueItem? {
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
    // Defense-in-depth: never downgrade an unposted attributed queued receipt to finish-only.
    if (existing.screenContext != null &&
        !existing.isRecoverableDeadLetter &&
        existing.phase != AppActorReceiptQueuePhase.NeedsFinish
    ) {
        return null
    }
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
        screenContext = existing.screenContext,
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

// The canonical types for backend answers (a 5xx/429 Server error with its status and retry-after,
// the Signature errors), and the restore's own message where the exception's would say less.
internal fun restoreFailure(throwable: Throwable, defaultMessage: String): AppActorError = when (throwable) {
    is AppActorBackendException.Network -> AppActorError.Network(defaultMessage, throwable)
    is AppActorBackendException.Decoding -> AppActorError.Unknown(defaultMessage, throwable)
    is AppActorError, is AppActorBackendException -> throwable.toAppActorError(defaultMessage)
    else -> AppActorError.Unknown(defaultMessage, throwable)
}

internal fun AppActorStorePurchase.toRestorePurchaseDTO(): AppActorGoogleRestorePurchaseDTO {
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

internal fun isoNow(): String = AppActorIso8601.format(Date())

internal fun com.appactor.android.billing.AppActorStorePurchaseHistoryRecord.toStorePurchase(): AppActorStorePurchase {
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

internal fun restoreDedupKey(purchase: AppActorStorePurchase): String {
    return listOf(
        purchase.purchaseToken,
        purchase.productId,
        purchase.purchaseTimeMillis.toString(),
    ).joinToString("|")
}

internal fun batchPurchaseKey(purchase: AppActorStorePurchase): String {
    return listOf(
        purchase.purchaseToken,
        purchase.productId,
        purchase.basePlanId.orEmpty(),
        purchase.offerId.orEmpty(),
    ).joinToString("|")
}

internal fun batchPurchaseKey(result: AppActorGoogleBatchResultDTO): String {
    return listOf(
        result.purchaseToken,
        result.productId,
        result.basePlanId.orEmpty(),
        result.offerId.orEmpty(),
    ).joinToString("|")
}

internal fun successfulBatchPurchaseKeys(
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

internal fun List<AppActorReceiptQueueItem>.attributedQueuedTokens(): Set<String> =
    filter { it.screenContext != null && !it.isRecoverableDeadLetter }
        .mapTo(HashSet()) { it.purchaseToken }

internal fun List<AppActorReceiptQueueItem>.attributedUnpostedTokens(): Set<String> =
    filter {
        it.screenContext != null &&
            !it.isRecoverableDeadLetter &&
            it.phase != AppActorReceiptQueuePhase.NeedsFinish
    }.mapTo(HashSet()) { it.purchaseToken }
