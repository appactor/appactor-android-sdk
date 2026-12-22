package com.appactor.android.backend.dto

import kotlinx.serialization.Serializable

@Serializable
internal data class AppActorGoogleRestoreRequestDTO(
    val appUserId: String,
    val obfuscatedAccountId: String? = null,
    val obfuscatedProfileId: String? = null,
    val sourceIntent: String,
    val source: String? = null,
    val observedAt: String? = null,
    val clientPurchaseAttemptStartedAt: String? = null,
    val clientObservedAt: String? = null,
    val clientDeliverySource: String? = null,
    val clientPurchaseAttemptId: String? = null,
    val sdkOriginated: Boolean? = null,
    val sdkVersion: String? = null,
    val purchases: List<AppActorGoogleRestorePurchaseDTO>,
)

@Serializable
internal data class AppActorGoogleRestorePurchaseDTO(
    val productId: String,
    val productType: String,
    val purchaseToken: String,
    val purchaseTime: String,
    val orderId: String? = null,
    val basePlanId: String? = null,
    val offerId: String? = null,
    val priceAmountMicros: Long? = null,
    val currency: String? = null,
    val isAutoRenewing: Boolean? = null,
)

@Serializable
internal data class AppActorGoogleRestoreResponseDTO(
    val appUserId: String? = null,
    val customer: AppActorCustomerDTO,
    val restoredCount: Int = 0,
    val transferred: Boolean = false,
    val results: List<AppActorGoogleBatchResultDTO> = emptyList(),
    override val requestId: String? = null,
    val requestDate: String? = null,
    val requestDateMs: Long? = null,
    val snapshotDate: String? = null,
) : AppActorRequestIdCarrier

internal data class AppActorGoogleRestoreResult(
    val customerInfo: com.appactor.android.models.AppActorCustomerInfo,
    val restoredCount: Int,
    val transferred: Boolean,
    val requestId: String?,
)

@Serializable
internal data class AppActorGoogleSyncRequestDTO(
    val appUserId: String,
    val obfuscatedAccountId: String? = null,
    val obfuscatedProfileId: String? = null,
    val sourceIntent: String,
    val source: String,
    val observedAt: String? = null,
    val clientPurchaseAttemptStartedAt: String? = null,
    val clientObservedAt: String? = null,
    val clientDeliverySource: String? = null,
    val clientPurchaseAttemptId: String? = null,
    val sdkOriginated: Boolean? = null,
    val sdkVersion: String? = null,
    val authoritativeSnapshot: Boolean? = null,
    val purchases: List<AppActorGoogleRestorePurchaseDTO>,
)

@Serializable
internal data class AppActorGoogleSyncResponseDTO(
    val appUserId: String? = null,
    val customer: AppActorCustomerDTO,
    val syncedCount: Int = 0,
    val transferred: Boolean = false,
    val results: List<AppActorGoogleBatchResultDTO> = emptyList(),
    override val requestId: String? = null,
    val requestDate: String? = null,
    val requestDateMs: Long? = null,
    val snapshotDate: String? = null,
) : AppActorRequestIdCarrier

@Serializable
internal data class AppActorGoogleBatchResultDTO(
    val purchaseToken: String,
    val productId: String,
    val basePlanId: String? = null,
    val offerId: String? = null,
    val status: String,
    val message: String? = null,
)

internal fun AppActorGoogleSyncRequestDTO.toRestoreRequest(): AppActorGoogleRestoreRequestDTO {
    return AppActorGoogleRestoreRequestDTO(
        appUserId = appUserId,
        obfuscatedAccountId = obfuscatedAccountId,
        obfuscatedProfileId = obfuscatedProfileId,
        sourceIntent = sourceIntent,
        source = source,
        observedAt = observedAt,
        clientPurchaseAttemptStartedAt = clientPurchaseAttemptStartedAt,
        clientObservedAt = clientObservedAt,
        clientDeliverySource = clientDeliverySource,
        clientPurchaseAttemptId = clientPurchaseAttemptId,
        sdkOriginated = sdkOriginated,
        sdkVersion = sdkVersion,
        purchases = purchases,
    )
}

internal fun AppActorGoogleRestoreResponseDTO.toSyncResponse(): AppActorGoogleSyncResponseDTO {
    return AppActorGoogleSyncResponseDTO(
        appUserId = appUserId,
        customer = customer,
        snapshotDate = snapshotDate,
        requestDate = requestDate,
        requestDateMs = requestDateMs,
        syncedCount = restoredCount,
        transferred = transferred,
        results = results,
        requestId = requestId,
    )
}
