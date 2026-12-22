package com.appactor.android.cache

import com.appactor.android.internal.AppActorClock
import com.appactor.android.models.AppActorVerificationResult

internal class AppActorETagManager(
    private val diskStore: AppActorCacheDiskStore,
    private val responseVerificationEnabled: Boolean = false,
    private val dateProviderMillis: () -> Long = { AppActorClock.currentTimeMillis() },
) {

    fun eTag(
        resource: AppActorCacheResource,
        forceRefresh: Boolean = false,
    ): String? {
        if (forceRefresh) return null
        val entry = diskStore.load(resource) ?: return null
        if (entry.payload.isBlank()) {
            diskStore.clear(resource)
            return null
        }
        if (responseVerificationEnabled && entry.resolvedStatus == AppActorVerificationResult.Failed) {
            return null
        }
        return entry.eTag
    }

    fun storeFresh(
        resource: AppActorCacheResource,
        payload: String,
        eTag: String?,
        verified: Boolean = responseVerificationEnabled,
        bodySha256: String? = null,
        customerPollTtl: Long? = null,
        requiresUserContext: Boolean? = null,
    ) {
        val status = AppActorVerificationResult.from(verified)
        diskStore.save(
            entry = AppActorCacheEntry(
                payload = payload,
                eTag = eTag,
                cachedAtMillis = dateProviderMillis(),
                responseVerified = verified,
                verificationStatus = status,
                bodySha256 = bodySha256,
                customerPollTtl = customerPollTtl,
                requiresUserContext = requiresUserContext,
            ),
            resource = resource,
        )
    }

    fun handleNotModified(
        resource: AppActorCacheResource,
        rotatedETag: String? = null,
        customerPollTtl: Long? = null,
        requiresUserContext: Boolean? = null,
    ): AppActorCachedValue? {
        val entry = diskStore.updateTimestamp(resource, rotatedETag, customerPollTtl, requiresUserContext) ?: return null
        if (entry.payload.isBlank()) {
            diskStore.clear(resource)
            return null
        }
        if (responseVerificationEnabled && entry.resolvedStatus == AppActorVerificationResult.Failed) {
            return null
        }
        return AppActorCachedValue(
            payload = entry.payload,
            eTag = entry.eTag,
            cachedAtMillis = entry.cachedAtMillis,
            verification = entry.resolvedStatus,
            freshnessReset = entry.freshnessReset,
            bodySha256 = entry.bodySha256,
            customerPollTtl = entry.customerPollTtl,
            requiresUserContext = entry.requiresUserContext,
        )
    }

    fun cached(resource: AppActorCacheResource): AppActorCachedValue? {
        val entry = diskStore.load(resource) ?: return null
        if (entry.payload.isBlank()) {
            diskStore.clear(resource)
            return null
        }
        if (responseVerificationEnabled && entry.resolvedStatus == AppActorVerificationResult.Failed) {
            return null
        }
        return AppActorCachedValue(
            payload = entry.payload,
            eTag = entry.eTag,
            cachedAtMillis = entry.cachedAtMillis,
            verification = entry.resolvedStatus,
            freshnessReset = entry.freshnessReset,
            bodySha256 = entry.bodySha256,
            customerPollTtl = entry.customerPollTtl,
            requiresUserContext = entry.requiresUserContext,
        )
    }

    fun isFresh(
        resource: AppActorCacheResource,
        ttlMillis: Long,
    ): Boolean {
        val entry = diskStore.load(resource) ?: return false
        if (entry.freshnessReset || entry.payload.isBlank()) return false
        if (responseVerificationEnabled && entry.resolvedStatus == AppActorVerificationResult.Failed) {
            return false
        }
        val ageMillis = dateProviderMillis() - entry.cachedAtMillis
        return ageMillis in -MAX_CLOCK_BACKWARD_DRIFT_MILLIS until ttlMillis
    }

    private companion object {
        const val MAX_CLOCK_BACKWARD_DRIFT_MILLIS: Long = 5 * 60 * 1_000L
    }

    /**
     * Removes every entry that doesn't hold a verified response: failed ones, and the unverified
     * offerings and remote-config entries older versions stored from unsigned responses. The offline
     * product catalog is derived from the offerings, so it goes with them.
     */
    fun clearUnverifiedIfNeeded() {
        if (!responseVerificationEnabled) return
        if (AppActorCacheResource.Offerings.cacheKey in diskStore.clearAllUnverified()) {
            diskStore.clear(AppActorCacheResource.OfflineProductCatalog)
        }
    }

    fun resetFreshness(resource: AppActorCacheResource) {
        diskStore.resetFreshness(resource)
    }

    fun clear(resource: AppActorCacheResource) {
        diskStore.clear(resource)
    }

    fun clearPrefix(prefix: String) {
        diskStore.clearPrefix(prefix)
    }

    /** See [AppActorCacheDiskStore.wipe]. */
    fun wipe() {
        diskStore.wipe()
    }
}
