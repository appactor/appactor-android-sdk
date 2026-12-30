package com.appactor.android.pipeline

import com.appactor.android.internal.runtime.throwIfCancellation
import com.appactor.android.billing.AppActorStorePurchase
import com.appactor.android.billing.AppActorStorePurchaseState
import com.appactor.android.models.AppActorCustomerInfo
import com.appactor.android.models.AppActorEntitlementInfo
import com.appactor.android.models.AppActorEntitlementKeyResolver
import com.appactor.android.models.AppActorProductType
import com.appactor.android.models.AppActorStore
import com.appactor.android.models.AppActorVerificationResult
import com.appactor.android.storage.AppActorFoldedAppUser
import com.appactor.android.storage.AppActorReceiptQueueItem
import com.appactor.android.storage.AppActorReceiptQueuePhase
import kotlinx.coroutines.sync.withLock
import java.time.Instant

internal fun AppActorPaymentProcessor.isQueuedItemEligibleForOfflineGrant(
    item: AppActorReceiptQueueItem,
    appUserId: String,
    allowedObfuscatedIds: Set<String>,
): Boolean =
    (item.phase == AppActorReceiptQueuePhase.NeedsPost || item.phase == AppActorReceiptQueuePhase.Posting) &&
        item.deadLetteredAtMillis == null &&
        item.purchaseState == "PURCHASED" &&
        !queueStore.pendingInAnotherProject(item.purchaseToken) &&
        (item.appUserId == appUserId || identityStore.foldedAppUser == AppActorFoldedAppUser(item.appUserId, appUserId)) &&
        !isPurchasePosted(item) &&
        item.productType != AppActorProductType.Consumable.wireValue &&
        (item.obfuscatedAccountId.isNullOrBlank() || item.obfuscatedAccountId in allowedObfuscatedIds)

internal fun AppActorPaymentProcessor.isQueuedItemStillEligibleForOfflineGrant(
    item: AppActorReceiptQueueItem,
    appUserId: String,
    allowedObfuscatedIds: Set<String>,
): Boolean =
    queueStore.get(item.key)?.let {
        isQueuedItemEligibleForOfflineGrant(it, appUserId, allowedObfuscatedIds)
    } == true

internal suspend fun AppActorPaymentProcessor.reconcileQueuedEntitlementsIfPendingInternal(
    serverInfo: AppActorCustomerInfo,
    appUserId: String,
    currentPublishedInfo: AppActorCustomerInfo,
): AppActorQueuedReconciliationResult {
    val allowedObfuscatedIds = identityStore.allowedObfuscatedAccountIds(appUserId)
    val candidates = queueStore.snapshot().filter { item ->
        isQueuedItemEligibleForOfflineGrant(item, appUserId, allowedObfuscatedIds)
    }
    if (candidates.isEmpty()) {
        return AppActorQueuedReconciliationResult(serverInfo, preservedQueued = false)
    }

    val productEntitlements = offeringsManager.currentProductEntitlements()
        .ifEmpty { offlineProductCatalogStore.load()?.productEntitlements.orEmpty() }
        .ifEmpty { serverInfo.productEntitlements }
        .ifEmpty { currentPublishedInfo.productEntitlements }
    if (productEntitlements.isEmpty()) {
        return AppActorQueuedReconciliationResult(serverInfo, preservedQueued = false)
    }

    val mappedCandidates = candidates.mapNotNull { item ->
        if (item.productType == AppActorProductType.Unknown.wireValue &&
            resolveKnownOneTimeProductType(item.productId, productEntitlements) == AppActorProductType.Consumable
        ) {
            return@mapNotNull null
        }
        val keys = AppActorEntitlementKeyResolver.entitlementKeysForProduct(
            productId = item.productId,
            basePlanId = item.basePlanId,
            offerId = item.offerId,
            productEntitlements = productEntitlements,
        )
        if (keys.isEmpty()) null else item to keys
    }
    if (mappedCandidates.isEmpty()) {
        return AppActorQueuedReconciliationResult(serverInfo, preservedQueued = false)
    }

    val verifiedPurchases = try {
        val activeByToken = storeAdapter.queryActivePurchases()
            .filter { purchase ->
                purchase.purchaseState == AppActorStorePurchaseState.Purchased &&
                    !queueStore.pendingInAnotherProject(purchase.purchaseToken) &&
                    (purchase.obfuscatedAccountId.isNullOrBlank() || purchase.obfuscatedAccountId in allowedObfuscatedIds)
            }
            .associateBy { it.purchaseToken }
        mappedCandidates.mapNotNull { (item, keys) ->
            if (!isQueuedItemStillEligibleForOfflineGrant(item, appUserId, allowedObfuscatedIds)) {
                return@mapNotNull null
            }
            val livePurchase = activeByToken[item.purchaseToken] ?: return@mapNotNull null
            if (livePurchase.productId != item.productId) {
                return@mapNotNull null
            }
            val verified = item.toStorePurchase().copy(
                isAcknowledged = livePurchase.isAcknowledged || item.isAcknowledged,
                isAutoRenewing = livePurchase.isAutoRenewing ?: item.isAutoRenewing,
                obfuscatedAccountId = livePurchase.obfuscatedAccountId ?: item.obfuscatedAccountId,
            )
            verified to keys
        }
    } catch (throwable: Throwable) {
        throwIfCancellation(throwable)
        val canUsePublishedBasis = currentPublishedInfo.appUserId == appUserId &&
            currentPublishedInfo.isComputedOffline &&
            currentPublishedInfo.verification == AppActorVerificationResult.VerifiedOnDevice
        if (!canUsePublishedBasis) {
            emptyList()
        } else {
            mappedCandidates.mapNotNull { (item, keys) ->
                if (!isQueuedItemStillEligibleForOfflineGrant(item, appUserId, allowedObfuscatedIds)) {
                    return@mapNotNull null
                }
                val hasActivePublishedGrant = currentPublishedInfo.entitlements.values.any { entitlement ->
                    entitlement.isActive &&
                        entitlement.store == AppActorStore.PlayStore &&
                        entitlement.productIdentifier == item.productId &&
                        (item.basePlanId == null || entitlement.basePlanId == item.basePlanId)
                }
                if (hasActivePublishedGrant) item.toStorePurchase() to keys else null
            }
        }
    }
    if (verifiedPurchases.isEmpty()) {
        return AppActorQueuedReconciliationResult(serverInfo, preservedQueued = false)
    }

    val bestByKey = LinkedHashMap<String, Triple<AppActorEntitlementInfo, AppActorStorePurchase, Instant>>()
    verifiedPurchases.forEach { (purchase, keys) ->
        val purchaseInstant = purchase.purchaseInstant()
        keys.forEach { key ->
            val existingForKey = serverInfo.entitlements[key]
                ?: currentPublishedInfo.entitlements[key]?.takeIf {
                    currentPublishedInfo.appUserId == appUserId &&
                        AppActorOfflineCustomerInfoBuilder.matchesActivePlayEntitlement(it, purchase)
                }
            val candidate = offlineCustomerInfoBuilder.buildEntitlementInfo(
                key = key,
                purchase = purchase,
                existingEntitlement = existingForKey,
            )
            val currentBest = bestByKey[key]
            if (currentBest == null ||
                AppActorOfflineCustomerInfoBuilder.shouldReplaceActiveEntitlement(
                    incoming = candidate,
                    existing = currentBest.first,
                ) ||
                (!AppActorOfflineCustomerInfoBuilder.shouldReplaceActiveEntitlement(
                    incoming = currentBest.first,
                    existing = candidate,
                ) && purchaseInstant.isAfter(currentBest.third))
            ) {
                bestByKey[key] = Triple(candidate, purchase, purchaseInstant)
            }
        }
    }

    val mergedEntitlements = LinkedHashMap(serverInfo.entitlements)
    var preservedAny = false
    bestByKey.forEach { (key, candidateTriple) ->
        val (candidate, purchase, _) = candidateTriple
        val activeServer = serverInfo.entitlements[key]?.takeIf { it.isActive }
        val shouldRefreshSamePlay = activeServer != null &&
            AppActorOfflineCustomerInfoBuilder.matchesActivePlayEntitlement(activeServer, purchase) &&
            AppActorOfflineCustomerInfoBuilder.shouldRefreshMatchingPlayEntitlement(
                candidate = candidate,
                existing = activeServer,
                purchase = purchase,
            )
        if (activeServer == null ||
            shouldRefreshSamePlay ||
            AppActorOfflineCustomerInfoBuilder.shouldReplaceActiveEntitlement(
                incoming = candidate,
                existing = activeServer,
            )
        ) {
            mergedEntitlements[key] = candidate
            preservedAny = true
        }
    }
    if (!preservedAny) {
        return AppActorQueuedReconciliationResult(serverInfo, preservedQueued = false)
    }

    val latestPurchaseInstant = verifiedPurchases.maxOf { (purchase, _) -> purchase.purchaseInstant() }
    return AppActorQueuedReconciliationResult(
        customerInfo = serverInfo.copy(
            entitlements = mergedEntitlements,
            appUserId = serverInfo.appUserId ?: appUserId,
            snapshotDate = listOfNotNull(serverInfo.snapshotDate, serverInfo.requestDate, latestPurchaseInstant).maxOrNull(),
            requestDate = serverInfo.requestDate ?: latestPurchaseInstant,
            isComputedOffline = true,
            productEntitlements = serverInfo.productEntitlements.ifEmpty { productEntitlements },
            verification = AppActorVerificationResult.VerifiedOnDevice,
        ),
        preservedQueued = true,
    )
}

internal suspend fun <T> AppActorPaymentProcessor.runLockedCollectingRejections(
    block: suspend () -> T,
): Pair<T, Set<String>> = pipelineMutex.withLock {
    drainRejectedAppUserIds.clear()
    try {
        val value = block()
        val rejected = if (drainRejectedAppUserIds.isEmpty()) emptySet() else drainRejectedAppUserIds.toSet()
        value to rejected
    } finally {
        drainRejectedAppUserIds.clear()
    }
}

internal suspend fun AppActorPaymentProcessor.notifyPermanentRejectionsIfNeeded(
    drained: AppActorCustomerInfo?,
    rejectedAppUserIds: Set<String>,
) {
    if (rejectedAppUserIds.isNotEmpty() && (drained == null || drained.isComputedOffline)) {
        onPermanentRejectionDrained?.invoke(rejectedAppUserIds)
    }
}
