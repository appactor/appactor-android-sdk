package com.appactor.android.backend.dto

import com.appactor.android.backend.mappers.toModel
import com.appactor.android.models.AppActorCustomerInfo
import kotlinx.serialization.Serializable

@Serializable
internal data class AppActorStripeRedemptionRequestDTO(
    val appUserId: String,
    val token: String,
    val retryKey: String? = null,
)

@Serializable
internal data class AppActorStripeRedemptionResponseDTO(
    val customerInfo: AppActorRedemptionUserDTO,
    val syncedTransactions: Int = 0,
    val ownershipTransferred: Boolean = false,
    override val requestId: String? = null,
) : AppActorRequestIdCarrier

@Serializable
internal data class AppActorRedemptionUserDTO(
    val appUserId: String? = null,
    val managementUrl: String? = null,
    val duplicateSubscriptionStores: List<String>? = null,
    val tokenBalance: AppActorTokenBalanceDTO? = null,
    val firstSeen: String? = null,
    val lastSeen: String? = null,
    val firstSeenAt: String? = null,
    val lastSeenAt: String? = null,
    val entitlements: Map<String, AppActorEntitlementDTO> = emptyMap(),
    val subscriptions: Map<String, AppActorRedemptionSubscriptionDTO> = emptyMap(),
    val nonSubscriptions: Map<String, List<AppActorNonSubscriptionDTO>> = emptyMap(),
) {
    fun toCustomerEnvelope(fallbackAppUserId: String, requestId: String?): AppActorCustomerEnvelopeDTO {
        return AppActorCustomerEnvelopeDTO(
            requestId = requestId,
            appUserId = appUserId ?: fallbackAppUserId,
            customer = AppActorCustomerDTO(
                managementUrl = managementUrl,
                duplicateSubscriptionStores = duplicateSubscriptionStores,
                tokenBalance = tokenBalance,
                firstSeen = firstSeen ?: firstSeenAt,
                lastSeen = lastSeen ?: lastSeenAt,
                entitlements = entitlements,
                subscriptions = subscriptions.mapValues { (_, dto) -> dto.toSubscriptionDTO() },
                nonSubscriptions = nonSubscriptions,
            ),
        )
    }

    fun toCustomerInfo(fallbackAppUserId: String, requestId: String?): AppActorCustomerInfo {
        return toCustomerEnvelope(fallbackAppUserId, requestId).toModel()
    }
}

/**
 * Backend `UserInfo.subscriptions` omits `isActive` because it only includes active
 * subscriptions; default missing values to `true` for the redemption fallback snapshot.
 */
@Serializable
internal data class AppActorRedemptionSubscriptionDTO(
    val isActive: Boolean? = null,
    val status: String? = null,
    val purchaseDate: String? = null,
    val startsAt: String? = null,
    val expiresAt: String? = null,
    val store: String? = null,
    val productId: String? = null,
    val basePlanId: String? = null,
    val offerId: String? = null,
    val isSandbox: Boolean? = null,
    val autoRenew: Boolean? = null,
    val periodType: String? = null,
    val gracePeriodExpiresAt: String? = null,
    val unsubscribeDetectedAt: String? = null,
    val cancellationReason: String? = null,
    val renewedAt: String? = null,
    val originalTransactionId: String? = null,
    val latestTransactionId: String? = null,
    val activePromotionalOfferType: String? = null,
    val activePromotionalOfferId: String? = null,
) {
    fun toSubscriptionDTO(): AppActorSubscriptionDTO = AppActorSubscriptionDTO(
        isActive = isActive ?: true,
        status = status,
        purchaseDate = purchaseDate,
        startsAt = startsAt,
        expiresAt = expiresAt,
        store = store,
        productId = productId,
        basePlanId = basePlanId,
        offerId = offerId,
        isSandbox = isSandbox,
        autoRenew = autoRenew,
        periodType = periodType,
        gracePeriodExpiresAt = gracePeriodExpiresAt,
        unsubscribeDetectedAt = unsubscribeDetectedAt,
        cancellationReason = cancellationReason,
        renewedAt = renewedAt,
        originalTransactionId = originalTransactionId,
        latestTransactionId = latestTransactionId,
        activePromotionalOfferType = activePromotionalOfferType,
        activePromotionalOfferId = activePromotionalOfferId,
    )
}
