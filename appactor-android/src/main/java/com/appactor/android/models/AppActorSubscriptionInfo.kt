package com.appactor.android.models

import com.appactor.android.internal.AppActorClock
import java.time.Instant

public class AppActorSubscriptionInfo(
    public val subscriptionKey: String,
    public val productIdentifier: String,
    public val store: AppActorStore = AppActorStore.Unknown,
    public val basePlanId: String? = null,
    public val offerId: String? = null,
    isActive: Boolean = false,
    public val expiresDate: Instant? = null,
    public val purchaseDate: Instant? = null,
    public val startsAt: Instant? = null,
    public val periodType: AppActorPeriodType? = null,
    public val status: String? = null,
    public val autoRenew: Boolean? = null,
    public val isSandbox: Boolean? = null,
    public val gracePeriodExpiresAt: Instant? = null,
    public val unsubscribeDetectedAt: Instant? = null,
    public val cancellationReason: AppActorCancellationReason? = null,
    public val renewedAt: Instant? = null,
    public val originalTransactionId: String? = null,
    public val latestTransactionId: String? = null,
    public val activePromotionalOfferType: String? = null,
    public val activePromotionalOfferId: String? = null,
) {
    private val storedIsActive: Boolean = isActive

    public val isActive: Boolean
        get() = AppActorClock.isEntitledAt(
            storedIsActive = storedIsActive,
            expirationDate = expiresDate,
            gracePeriodExpiresAt = gracePeriodExpiresAt,
            subscriptionStatus = status?.let(AppActorSubscriptionStatus::fromWireValue),
        )

    public val willRenew: Boolean
        get() = autoRenew ?: false

    public val isInGracePeriod: Boolean
        get() = status == "grace" || status == "grace_period"

    public val isTrial: Boolean
        get() = periodType == AppActorPeriodType.Trial

    public fun copy(
        subscriptionKey: String = this.subscriptionKey,
        productIdentifier: String = this.productIdentifier,
        store: AppActorStore = this.store,
        basePlanId: String? = this.basePlanId,
        offerId: String? = this.offerId,
        isActive: Boolean = this.storedIsActive,
        expiresDate: Instant? = this.expiresDate,
        purchaseDate: Instant? = this.purchaseDate,
        startsAt: Instant? = this.startsAt,
        periodType: AppActorPeriodType? = this.periodType,
        status: String? = this.status,
        autoRenew: Boolean? = this.autoRenew,
        isSandbox: Boolean? = this.isSandbox,
        gracePeriodExpiresAt: Instant? = this.gracePeriodExpiresAt,
        unsubscribeDetectedAt: Instant? = this.unsubscribeDetectedAt,
        cancellationReason: AppActorCancellationReason? = this.cancellationReason,
        renewedAt: Instant? = this.renewedAt,
        originalTransactionId: String? = this.originalTransactionId,
        latestTransactionId: String? = this.latestTransactionId,
        activePromotionalOfferType: String? = this.activePromotionalOfferType,
        activePromotionalOfferId: String? = this.activePromotionalOfferId,
    ): AppActorSubscriptionInfo = AppActorSubscriptionInfo(
        subscriptionKey = subscriptionKey,
        productIdentifier = productIdentifier,
        store = store,
        basePlanId = basePlanId,
        offerId = offerId,
        isActive = isActive,
        expiresDate = expiresDate,
        purchaseDate = purchaseDate,
        startsAt = startsAt,
        periodType = periodType,
        status = status,
        autoRenew = autoRenew,
        isSandbox = isSandbox,
        gracePeriodExpiresAt = gracePeriodExpiresAt,
        unsubscribeDetectedAt = unsubscribeDetectedAt,
        cancellationReason = cancellationReason,
        renewedAt = renewedAt,
        originalTransactionId = originalTransactionId,
        latestTransactionId = latestTransactionId,
        activePromotionalOfferType = activePromotionalOfferType,
        activePromotionalOfferId = activePromotionalOfferId,
    )

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is AppActorSubscriptionInfo) return false
        return subscriptionKey == other.subscriptionKey &&
            productIdentifier == other.productIdentifier &&
            store == other.store &&
            basePlanId == other.basePlanId &&
            offerId == other.offerId &&
            storedIsActive == other.storedIsActive &&
            expiresDate == other.expiresDate &&
            purchaseDate == other.purchaseDate &&
            startsAt == other.startsAt &&
            periodType == other.periodType &&
            status == other.status &&
            autoRenew == other.autoRenew &&
            isSandbox == other.isSandbox &&
            gracePeriodExpiresAt == other.gracePeriodExpiresAt &&
            unsubscribeDetectedAt == other.unsubscribeDetectedAt &&
            cancellationReason == other.cancellationReason &&
            renewedAt == other.renewedAt &&
            originalTransactionId == other.originalTransactionId &&
            latestTransactionId == other.latestTransactionId &&
            activePromotionalOfferType == other.activePromotionalOfferType &&
            activePromotionalOfferId == other.activePromotionalOfferId
    }

    override fun hashCode(): Int {
        var result = subscriptionKey.hashCode()
        result = 31 * result + productIdentifier.hashCode()
        result = 31 * result + store.hashCode()
        result = 31 * result + (basePlanId?.hashCode() ?: 0)
        result = 31 * result + (offerId?.hashCode() ?: 0)
        result = 31 * result + storedIsActive.hashCode()
        result = 31 * result + (expiresDate?.hashCode() ?: 0)
        result = 31 * result + (purchaseDate?.hashCode() ?: 0)
        result = 31 * result + (startsAt?.hashCode() ?: 0)
        result = 31 * result + (periodType?.hashCode() ?: 0)
        result = 31 * result + (status?.hashCode() ?: 0)
        result = 31 * result + (autoRenew?.hashCode() ?: 0)
        result = 31 * result + (isSandbox?.hashCode() ?: 0)
        result = 31 * result + (gracePeriodExpiresAt?.hashCode() ?: 0)
        result = 31 * result + (unsubscribeDetectedAt?.hashCode() ?: 0)
        result = 31 * result + (cancellationReason?.hashCode() ?: 0)
        result = 31 * result + (renewedAt?.hashCode() ?: 0)
        result = 31 * result + (originalTransactionId?.hashCode() ?: 0)
        result = 31 * result + (latestTransactionId?.hashCode() ?: 0)
        result = 31 * result + (activePromotionalOfferType?.hashCode() ?: 0)
        result = 31 * result + (activePromotionalOfferId?.hashCode() ?: 0)
        return result
    }

    override fun toString(): String {
        return "AppActorSubscriptionInfo(subscriptionKey=$subscriptionKey, productIdentifier=$productIdentifier, isActive=$isActive, expiresDate=$expiresDate)"
    }
}
