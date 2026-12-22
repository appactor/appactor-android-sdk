package com.appactor.android.cache

import com.appactor.android.backend.client.AppActorExperimentStickyHeader

internal class AppActorExperimentCacheStore(
    private val eTagManager: AppActorETagManager,
    private val apiKeyHash: String = DEFAULT_API_KEY_HASH,
) {

    fun load(appUserId: String): AppActorCachedValue? {
        return eTagManager.cached(AppActorCacheResource.Experiments(appUserId))
    }

    fun save(
        appUserId: String,
        payload: String,
        verified: Boolean,
    ) {
        eTagManager.storeFresh(
            resource = AppActorCacheResource.Experiments(appUserId),
            payload = payload,
            eTag = null,
            verified = verified,
        )
    }

    fun clear(appUserId: String) {
        eTagManager.clear(AppActorCacheResource.Experiments(appUserId))
    }

    fun clearAssignments() {
        eTagManager.clearPrefix("experiments_")
    }

    fun loadStickyToken(appUserId: String): String? {
        if (appUserId.isBlank()) return null
        val resource = AppActorCacheResource.ExperimentSticky(
            apiKeyHash = apiKeyHash,
            appUserId = appUserId,
        )
        val cached = eTagManager.cached(resource) ?: return null
        val sanitized = AppActorExperimentStickyHeader.sanitize(cached.payload)
        if (sanitized == null) {
            // Fail-open: delete corrupted, oversized, or non-ASCII stored sticky token.
            eTagManager.clear(resource)
            return null
        }
        return sanitized
    }

    fun saveStickyToken(
        appUserId: String,
        token: String,
        verified: Boolean,
    ) {
        if (appUserId.isBlank()) return
        val resource = AppActorCacheResource.ExperimentSticky(
            apiKeyHash = apiKeyHash,
            appUserId = appUserId,
        )
        val sanitized = AppActorExperimentStickyHeader.sanitize(token)
        if (sanitized == null) {
            // Fail-open: never store oversized or non-ASCII tokens; clear any stale entry.
            eTagManager.clear(resource)
            return
        }
        eTagManager.storeFresh(
            resource = resource,
            payload = sanitized,
            eTag = null,
            verified = verified,
        )
    }

    fun clearStickyToken(appUserId: String) {
        if (appUserId.isBlank()) return
        eTagManager.clear(
            AppActorCacheResource.ExperimentSticky(
                apiKeyHash = apiKeyHash,
                appUserId = appUserId,
            ),
        )
    }

    fun clearAllStickyTokens() {
        eTagManager.clearPrefix(AppActorCacheResource.EXPERIMENT_STICKY_PREFIX)
    }

    private companion object {
        const val DEFAULT_API_KEY_HASH: String = "default"
    }
}
