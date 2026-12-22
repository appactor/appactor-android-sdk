package com.appactor.android.pipeline

import com.appactor.android.billing.AppActorStorePurchase
import com.appactor.android.models.AppActorConfiguration
import com.appactor.android.models.AppActorCustomerInfo
import com.appactor.android.models.AppActorEntitlementInfo
import com.appactor.android.models.AppActorEntitlementKeyResolver
import com.appactor.android.models.AppActorEnvironment
import com.appactor.android.models.AppActorOwnershipType
import com.appactor.android.models.AppActorPeriodType
import com.appactor.android.models.AppActorProductType
import com.appactor.android.models.AppActorStore
import com.appactor.android.models.AppActorSubscriptionStatus
import com.appactor.android.models.AppActorVerificationResult

/**
 * Synthesizes an on-device [AppActorCustomerInfo] for a successful purchase whose
 * receipt is queued for retry, so callers still observe granted entitlements while
 * the backend reconciles. Pure-ish: depends only on the static entitlement-key
 * resolver and the SDK [configuration]; holds no lock.
 *
 * Temporary offline Play entitlements without a server expiration date
 * (`expirationDate == null`) never fabricate synthetic expiry durations (such as +1 day).
 * Access ends deterministically on:
 * 1. authoritative server confirmation (receipt accepted / updated server [AppActorCustomerInfo]),
 * 2. permanent receipt rejection (`DeadLettered`),
 * 3. disappearance of the purchase token from Play's `queryActivePurchases()` (expiry/revocation/refund),
 * 4. identity or session change (`logIn`, `logOut`, `reset`), or
 * 5. the 3-day disk offline grace window (`CUSTOMER_CACHE_TTL_MILLIS`) for cache-only fallback.
 */
internal class AppActorOfflineCustomerInfoBuilder(
    private val configuration: AppActorConfiguration,
) {

    /**
     * The purchase's entitlements laid over [baseCustomer] (the cached server state), so the
     * user's other entitlements, subscriptions and balances stay. Null when the purchase maps to
     * no entitlement.
     */
    fun buildOfflineCustomerInfo(
        purchase: AppActorStorePurchase,
        appUserId: String,
        productEntitlements: Map<String, List<String>>,
        baseCustomer: AppActorCustomerInfo? = null,
    ): AppActorCustomerInfo? {
        val keys = entitlementKeysForPurchase(purchase, productEntitlements)
        if (keys.isEmpty()) return null

        val entitlements = LinkedHashMap(baseCustomer?.entitlements.orEmpty()).apply {
            keys.forEach { key ->
                val existing = baseCustomer?.entitlements?.get(key)
                val candidate = buildEntitlementInfo(
                    key = key,
                    purchase = purchase,
                    existingEntitlement = existing,
                )
                if (existing == null || !existing.isActive) {
                    put(key, candidate)
                } else if (matchesActivePlayEntitlement(existing, purchase)) {
                    if (shouldRefreshMatchingPlayEntitlement(candidate, existing, purchase)) {
                        put(key, candidate)
                    }
                } else if (shouldReplaceActiveEntitlement(candidate, existing)) {
                    put(key, candidate)
                }
            }
        }

        val purchaseInstant = purchase.purchaseInstant()
        val base = baseCustomer ?: AppActorCustomerInfo.empty
        return base.copy(
            entitlements = entitlements,
            appUserId = appUserId,
            snapshotDate = listOfNotNull(purchaseInstant, baseCustomer?.snapshotDate, baseCustomer?.requestDate).maxOrNull(),
            requestDate = listOfNotNull(purchaseInstant, baseCustomer?.requestDate).maxOrNull(),
            isComputedOffline = true,
            productEntitlements = productEntitlements,
            verification = AppActorVerificationResult.VerifiedOnDevice,
        )
    }

    internal fun buildEntitlementInfo(
        key: String,
        purchase: AppActorStorePurchase,
        existingEntitlement: AppActorEntitlementInfo? = null,
    ): AppActorEntitlementInfo {
        val purchaseInstant = purchase.purchaseInstant()
        val isSubscription = purchase.productType == AppActorProductType.Subscription
        val matchingActivePlay = existingEntitlement?.takeIf { matchesActivePlayEntitlement(it, purchase) }
        val willRenew = isSubscription && purchase.isAutoRenewing == true
        val subscriptionStatus = if (isSubscription) {
            matchingActivePlay?.subscriptionStatus?.takeIf { it.isEntitled } ?: AppActorSubscriptionStatus.Active
        } else {
            null
        }
        if (matchingActivePlay != null) {
            return matchingActivePlay.copy(
                identifier = key,
                isActive = true,
                status = matchingActivePlay.status?.takeIf { it.isNotBlank() } ?: "active",
                productIdentifier = purchase.productId,
                willRenew = willRenew,
                subscriptionStatus = subscriptionStatus,
                store = AppActorStore.PlayStore,
                basePlanId = matchingActivePlay.basePlanId ?: purchase.basePlanId,
                offerId = matchingActivePlay.offerId ?: purchase.offerId,
                isSandbox = matchingActivePlay.isSandbox ?: (configuration.environment == AppActorEnvironment.Sandbox),
                purchaseDate = matchingActivePlay.purchaseDate ?: purchaseInstant,
                startsAt = matchingActivePlay.startsAt ?: purchaseInstant,
                latestPurchaseDate = listOfNotNull(purchaseInstant, matchingActivePlay.latestPurchaseDate).maxOrNull()
                    ?: purchaseInstant,
                originalPurchaseDate = matchingActivePlay.originalPurchaseDate ?: purchaseInstant,
                unsubscribeDetectedAt = if (isSubscription && purchase.isAutoRenewing == false) {
                    matchingActivePlay.unsubscribeDetectedAt
                } else {
                    null
                },
            )
        }
        return AppActorEntitlementInfo(
            identifier = key,
            isActive = true,
            status = "active",
            productIdentifier = purchase.productId,
            grantedBy = "purchase",
            ownershipType = AppActorOwnershipType.Purchased,
            periodType = AppActorPeriodType.Unknown,
            willRenew = willRenew,
            subscriptionStatus = subscriptionStatus,
            store = AppActorStore.PlayStore,
            basePlanId = purchase.basePlanId,
            offerId = purchase.offerId,
            isSandbox = configuration.environment == AppActorEnvironment.Sandbox,
            purchaseDate = purchaseInstant,
            startsAt = purchaseInstant,
            latestPurchaseDate = purchaseInstant,
            originalPurchaseDate = purchaseInstant,
            expirationDate = null,
            gracePeriodExpiresAt = null,
            unsubscribeDetectedAt = null,
        )
    }

    private fun entitlementKeysForPurchase(
        purchase: AppActorStorePurchase,
        productEntitlements: Map<String, List<String>>,
    ): List<String> {
        return AppActorEntitlementKeyResolver.entitlementKeysForPurchase(
            purchase = purchase,
            productEntitlements = productEntitlements,
        )
    }

    internal companion object {
        fun matchesActivePlayEntitlement(
            existing: AppActorEntitlementInfo,
            purchase: AppActorStorePurchase,
        ): Boolean {
            return existing.isActive &&
                existing.store == AppActorStore.PlayStore &&
                existing.productIdentifier == purchase.productId &&
                (purchase.basePlanId == null || existing.basePlanId == null || existing.basePlanId == purchase.basePlanId)
        }

        fun shouldRefreshMatchingPlayEntitlement(
            candidate: AppActorEntitlementInfo,
            existing: AppActorEntitlementInfo,
            purchase: AppActorStorePurchase,
        ): Boolean {
            return (purchase.isAutoRenewing != null && existing.willRenew != candidate.willRenew) ||
                (existing.basePlanId == null && candidate.basePlanId != null) ||
                (existing.offerId == null && candidate.offerId != null) ||
                shouldReplaceActiveEntitlement(candidate, existing)
        }

        fun shouldReplaceActiveEntitlement(
            incoming: AppActorEntitlementInfo,
            existing: AppActorEntitlementInfo,
        ): Boolean {
            if (isExistingLifetime(existing)) return false
            if (isIncomingLifetime(incoming)) return existing.expirationDate != null
            val incomingExpiration = incoming.expirationDate
            val existingExpiration = existing.expirationDate
            if (incomingExpiration != null && existingExpiration != null) {
                return incomingExpiration.isAfter(existingExpiration)
            }
            return false
        }

        private fun isIncomingLifetime(entitlement: AppActorEntitlementInfo): Boolean {
            return entitlement.periodType == AppActorPeriodType.Lifetime
        }

        private fun isExistingLifetime(entitlement: AppActorEntitlementInfo): Boolean {
            return entitlement.periodType == AppActorPeriodType.Lifetime ||
                (entitlement.expirationDate == null &&
                    entitlement.subscriptionStatus == null &&
                    entitlement.productIdentifier != null &&
                    entitlement.periodType != AppActorPeriodType.Unknown)
        }
    }
}
