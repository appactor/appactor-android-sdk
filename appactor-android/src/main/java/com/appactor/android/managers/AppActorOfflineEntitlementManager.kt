package com.appactor.android.managers

import com.appactor.android.backend.client.AppActorBackendJson
import com.appactor.android.backend.dto.AppActorCustomerEnvelopeDTO
import com.appactor.android.backend.mappers.toModel
import com.appactor.android.billing.AppActorStoreAdapter
import com.appactor.android.billing.AppActorStorePurchase
import com.appactor.android.billing.AppActorStorePurchaseState
import com.appactor.android.cache.AppActorCustomerCacheStore
import com.appactor.android.cache.AppActorOfflineProductCatalogStore
import com.appactor.android.internal.AppActorClock
import com.appactor.android.internal.runtime.throwIfCancellation
import com.appactor.android.models.AppActorCustomerInfo
import com.appactor.android.models.AppActorEntitlementKeyResolver
import com.appactor.android.models.AppActorProductType
import com.appactor.android.models.AppActorVerificationResult
import com.appactor.android.models.appActorGoogleObfuscatedAccountId
import com.appactor.android.storage.AppActorIdentityStore
import com.appactor.android.storage.AppActorReceiptQueuePhase
import com.appactor.android.storage.AppActorReceiptQueueStore

internal data class AppActorOfflineEntitlementSnapshot(
    val offlineKeys: Set<String>,
    val playPurchasesByKey: Map<String, AppActorStorePurchase>,
    val cachedCustomer: AppActorCustomerInfo?,
    val productEntitlements: Map<String, List<String>>,
)

internal class AppActorOfflineEntitlementManager(
    private val customerCacheStore: AppActorCustomerCacheStore,
    private val offlineProductCatalogStore: AppActorOfflineProductCatalogStore,
    private val offeringsManager: AppActorOfferingsManager,
    private val storeAdapter: AppActorStoreAdapter,
    private val dateProviderMillis: () -> Long = { AppActorClock.currentTimeMillis() },
    private val identityStore: AppActorIdentityStore? = null,
    private val receiptQueueStore: AppActorReceiptQueueStore? = null,
) {

    suspend fun offlineEntitlementSnapshot(
        appUserId: String,
        preloadedActivePurchases: List<AppActorStorePurchase>? = null,
    ): AppActorOfflineEntitlementSnapshot {
        val productEntitlements = currentProductEntitlements()
            .ifEmpty { offlineProductCatalogStore.load()?.productEntitlements.orEmpty() }
        val allowedObfuscatedIds = allowedObfuscatedAccountIds(appUserId)
        val playPurchasesByKey = LinkedHashMap<String, AppActorStorePurchase>()
        if (productEntitlements.isNotEmpty()) {
            val rawPurchases = preloadedActivePurchases ?: try {
                storeAdapter.queryActivePurchases()
            } catch (t: Throwable) {
                throwIfCancellation(t)
                emptyList()
            }
            val deadLetteredTokens = receiptQueueStore?.snapshot().orEmpty()
                .filter { it.phase == AppActorReceiptQueuePhase.DeadLettered || it.deadLetteredAtMillis != null }
                .mapTo(HashSet()) { it.purchaseToken }
            // Google: grant only on PURCHASED for purchases bound to the active user account
            // so a PENDING purchase or another device user's Play subscription never leaks offline.
            rawPurchases
                .filter { purchase ->
                    purchase.purchaseState == AppActorStorePurchaseState.Purchased &&
                        purchase.obfuscatedAccountId?.takeIf(String::isNotBlank) in allowedObfuscatedIds &&
                        receiptQueueStore?.pendingInAnotherProject(purchase.purchaseToken) != true &&
                        purchase.purchaseToken !in deadLetteredTokens
                }
                .forEach { purchase ->
                    AppActorEntitlementKeyResolver.entitlementKeysForPurchase(
                        purchase = purchase,
                        productEntitlements = productEntitlements,
                    ).forEach { key ->
                        val existing = playPurchasesByKey[key]
                        if (existing == null || shouldPreferPurchase(purchase, existing)) {
                            playPurchasesByKey[key] = purchase
                        }
                    }
                }
        }

        // The store-derived set is only the subset Google Play locally owns; the cached
        // customer's activeEntitlementKeys (within the 3-day offline grace window) includes
        // server-only grants. Both respect dynamic expiration and cross-user isolation.
        val cachedCustomer = freshCachedCustomer(appUserId)
        val offlineKeys = playPurchasesByKey.keys + cachedCustomer?.activeEntitlementKeys.orEmpty()
        return AppActorOfflineEntitlementSnapshot(
            offlineKeys = offlineKeys,
            playPurchasesByKey = playPurchasesByKey,
            cachedCustomer = cachedCustomer,
            productEntitlements = productEntitlements,
        )
    }

    suspend fun activeEntitlementKeysOffline(appUserId: String): Set<String> =
        offlineEntitlementSnapshot(appUserId).offlineKeys

    private fun shouldPreferPurchase(
        candidate: AppActorStorePurchase,
        existing: AppActorStorePurchase,
    ): Boolean {
        val candidateIsSub = candidate.productType == AppActorProductType.Subscription
        val existingIsSub = existing.productType == AppActorProductType.Subscription
        if (candidateIsSub != existingIsSub) return candidateIsSub
        val candidateAutoRenew = candidate.isAutoRenewing == true
        val existingAutoRenew = existing.isAutoRenewing == true
        if (candidateAutoRenew != existingAutoRenew) return candidateAutoRenew
        return candidate.purchaseTimeMillis > existing.purchaseTimeMillis
    }

    fun freshCachedCustomer(appUserId: String): AppActorCustomerInfo? {
        val cached = customerCacheStore.load(appUserId)
            ?.takeIf { it.verification != AppActorVerificationResult.Failed && it.payload.isNotBlank() && isWithinOfflineGrace(it.cachedAtMillis) }
            ?: return null
        return runCatching { decodeCachedCustomer(appUserId = appUserId, payload = cached.payload) }.getOrNull()
    }

    private fun allowedObfuscatedAccountIds(appUserId: String): Set<String> {
        val folded = identityStore?.foldedAppUser?.takeIf { it.into == appUserId }?.anonymousId
        return setOfNotNull(
            appActorGoogleObfuscatedAccountId(appUserId),
            folded?.let(::appActorGoogleObfuscatedAccountId),
        )
    }

    private fun decodeCachedCustomer(
        appUserId: String,
        payload: String,
    ): AppActorCustomerInfo {
        val envelope = AppActorBackendJson.instance.decodeFromString<AppActorCustomerEnvelopeDTO>(payload)
        return envelope.toModel(productEntitlements = currentProductEntitlements())
            .copy(
                appUserId = envelope.appUserId ?: appUserId,
            )
    }

    private fun currentProductEntitlements(): Map<String, List<String>> {
        return offeringsManager.currentProductEntitlements()
    }

    private fun isWithinOfflineGrace(cachedAtMillis: Long): Boolean {
        val ageMillis = dateProviderMillis() - cachedAtMillis
        return ageMillis in -MAX_CLOCK_BACKWARD_DRIFT_MILLIS..CUSTOMER_CACHE_TTL_MILLIS
    }

    companion object {
        internal const val CUSTOMER_CACHE_TTL_MILLIS: Long = 3L * 24 * 60 * 60 * 1_000L
        internal const val MAX_CLOCK_BACKWARD_DRIFT_MILLIS: Long = 5L * 60 * 1_000L
    }
}
