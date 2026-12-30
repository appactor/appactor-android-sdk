package com.appactor.android.models

import com.appactor.android.internal.AppActorClock
import java.time.Instant

public class AppActorEntitlementInfo(
    public val identifier: String,
    isActive: Boolean,
    public val status: String? = null,
    public val productIdentifier: String? = null,
    public val grantedBy: String? = null,
    public val ownershipType: AppActorOwnershipType = AppActorOwnershipType.Unknown,
    public val periodType: AppActorPeriodType = AppActorPeriodType.Unknown,
    public val willRenew: Boolean = false,
    public val subscriptionStatus: AppActorSubscriptionStatus? = null,
    public val store: AppActorStore = AppActorStore.Unknown,
    public val basePlanId: String? = null,
    public val offerId: String? = null,
    public val isSandbox: Boolean? = null,
    public val cancellationReason: AppActorCancellationReason? = null,
    public val purchaseDate: Instant? = null,
    public val startsAt: Instant? = null,
    public val latestPurchaseDate: Instant? = null,
    public val originalPurchaseDate: Instant? = null,
    public val expirationDate: Instant? = null,
    public val gracePeriodExpiresAt: Instant? = null,
    public val billingIssueDetectedAt: Instant? = null,
    public val unsubscribeDetectedAt: Instant? = null,
    public val renewedAt: Instant? = null,
    public val activePromotionalOfferType: String? = null,
    public val activePromotionalOfferId: String? = null,
) {
    private val storedIsActive: Boolean = isActive

    public val isActive: Boolean
        get() = AppActorClock.isEntitledAt(
            storedIsActive = storedIsActive,
            expirationDate = expirationDate,
            gracePeriodExpiresAt = gracePeriodExpiresAt,
            subscriptionStatus = subscriptionStatus,
        )

    public fun copy(
        identifier: String = this.identifier,
        isActive: Boolean = this.storedIsActive,
        status: String? = this.status,
        productIdentifier: String? = this.productIdentifier,
        grantedBy: String? = this.grantedBy,
        ownershipType: AppActorOwnershipType = this.ownershipType,
        periodType: AppActorPeriodType = this.periodType,
        willRenew: Boolean = this.willRenew,
        subscriptionStatus: AppActorSubscriptionStatus? = this.subscriptionStatus,
        store: AppActorStore = this.store,
        basePlanId: String? = this.basePlanId,
        offerId: String? = this.offerId,
        isSandbox: Boolean? = this.isSandbox,
        cancellationReason: AppActorCancellationReason? = this.cancellationReason,
        purchaseDate: Instant? = this.purchaseDate,
        startsAt: Instant? = this.startsAt,
        latestPurchaseDate: Instant? = this.latestPurchaseDate,
        originalPurchaseDate: Instant? = this.originalPurchaseDate,
        expirationDate: Instant? = this.expirationDate,
        gracePeriodExpiresAt: Instant? = this.gracePeriodExpiresAt,
        billingIssueDetectedAt: Instant? = this.billingIssueDetectedAt,
        unsubscribeDetectedAt: Instant? = this.unsubscribeDetectedAt,
        renewedAt: Instant? = this.renewedAt,
        activePromotionalOfferType: String? = this.activePromotionalOfferType,
        activePromotionalOfferId: String? = this.activePromotionalOfferId,
    ): AppActorEntitlementInfo = AppActorEntitlementInfo(
        identifier = identifier,
        isActive = isActive,
        status = status,
        productIdentifier = productIdentifier,
        grantedBy = grantedBy,
        ownershipType = ownershipType,
        periodType = periodType,
        willRenew = willRenew,
        subscriptionStatus = subscriptionStatus,
        store = store,
        basePlanId = basePlanId,
        offerId = offerId,
        isSandbox = isSandbox,
        cancellationReason = cancellationReason,
        purchaseDate = purchaseDate,
        startsAt = startsAt,
        latestPurchaseDate = latestPurchaseDate,
        originalPurchaseDate = originalPurchaseDate,
        expirationDate = expirationDate,
        gracePeriodExpiresAt = gracePeriodExpiresAt,
        billingIssueDetectedAt = billingIssueDetectedAt,
        unsubscribeDetectedAt = unsubscribeDetectedAt,
        renewedAt = renewedAt,
        activePromotionalOfferType = activePromotionalOfferType,
        activePromotionalOfferId = activePromotionalOfferId,
    )

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is AppActorEntitlementInfo) return false
        return identifier == other.identifier &&
            storedIsActive == other.storedIsActive &&
            status == other.status &&
            productIdentifier == other.productIdentifier &&
            grantedBy == other.grantedBy &&
            ownershipType == other.ownershipType &&
            periodType == other.periodType &&
            willRenew == other.willRenew &&
            subscriptionStatus == other.subscriptionStatus &&
            store == other.store &&
            basePlanId == other.basePlanId &&
            offerId == other.offerId &&
            isSandbox == other.isSandbox &&
            cancellationReason == other.cancellationReason &&
            purchaseDate == other.purchaseDate &&
            startsAt == other.startsAt &&
            latestPurchaseDate == other.latestPurchaseDate &&
            originalPurchaseDate == other.originalPurchaseDate &&
            expirationDate == other.expirationDate &&
            gracePeriodExpiresAt == other.gracePeriodExpiresAt &&
            billingIssueDetectedAt == other.billingIssueDetectedAt &&
            unsubscribeDetectedAt == other.unsubscribeDetectedAt &&
            renewedAt == other.renewedAt &&
            activePromotionalOfferType == other.activePromotionalOfferType &&
            activePromotionalOfferId == other.activePromotionalOfferId
    }

    override fun hashCode(): Int {
        var result = identifier.hashCode()
        result = 31 * result + storedIsActive.hashCode()
        result = 31 * result + (status?.hashCode() ?: 0)
        result = 31 * result + (productIdentifier?.hashCode() ?: 0)
        result = 31 * result + (grantedBy?.hashCode() ?: 0)
        result = 31 * result + ownershipType.hashCode()
        result = 31 * result + periodType.hashCode()
        result = 31 * result + willRenew.hashCode()
        result = 31 * result + (subscriptionStatus?.hashCode() ?: 0)
        result = 31 * result + store.hashCode()
        result = 31 * result + (basePlanId?.hashCode() ?: 0)
        result = 31 * result + (offerId?.hashCode() ?: 0)
        result = 31 * result + (isSandbox?.hashCode() ?: 0)
        result = 31 * result + (cancellationReason?.hashCode() ?: 0)
        result = 31 * result + (purchaseDate?.hashCode() ?: 0)
        result = 31 * result + (startsAt?.hashCode() ?: 0)
        result = 31 * result + (latestPurchaseDate?.hashCode() ?: 0)
        result = 31 * result + (originalPurchaseDate?.hashCode() ?: 0)
        result = 31 * result + (expirationDate?.hashCode() ?: 0)
        result = 31 * result + (gracePeriodExpiresAt?.hashCode() ?: 0)
        result = 31 * result + (billingIssueDetectedAt?.hashCode() ?: 0)
        result = 31 * result + (unsubscribeDetectedAt?.hashCode() ?: 0)
        result = 31 * result + (renewedAt?.hashCode() ?: 0)
        result = 31 * result + (activePromotionalOfferType?.hashCode() ?: 0)
        result = 31 * result + (activePromotionalOfferId?.hashCode() ?: 0)
        return result
    }

    override fun toString(): String {
        return "AppActorEntitlementInfo(identifier=$identifier, isActive=$isActive, productIdentifier=$productIdentifier, expirationDate=$expirationDate)"
    }
}
