package com.appactor.android.cache

import com.appactor.android.models.AppActorVerificationResult
import kotlinx.serialization.Serializable

@Serializable
internal data class AppActorCacheEntry(
    val payload: String,
    val eTag: String? = null,
    val cachedAtMillis: Long,
    // Legacy field kept for deserializing cache entries without verificationStatus.
    val responseVerified: Boolean,
    val verificationStatus: AppActorVerificationResult? = null,
    val freshnessReset: Boolean = false,
    val bodySha256: String? = null,
    val customerPollTtl: Long? = null,
    val requiresUserContext: Boolean? = null,
) {
    // Legacy entries without verificationStatus default responseVerified=false to Failed.
    val resolvedStatus: AppActorVerificationResult
        get() = verificationStatus
            ?: if (responseVerified) AppActorVerificationResult.Verified
            else AppActorVerificationResult.Failed
}

internal data class AppActorCachedValue(
    val payload: String,
    val eTag: String?,
    val cachedAtMillis: Long,
    val verification: AppActorVerificationResult = AppActorVerificationResult.NotRequested,
    val freshnessReset: Boolean = false,
    val bodySha256: String? = null,
    val customerPollTtl: Long? = null,
    val requiresUserContext: Boolean? = null,
)
