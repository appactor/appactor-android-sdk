package com.appactor.plugin.encoding

import com.appactor.android.models.*
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
internal data class OfferingsSurrogate(
    val current: OfferingSurrogate? = null,
    val all: Map<String, OfferingSurrogate> = emptyMap(),
    @SerialName("product_entitlements") val productEntitlements: Map<String, List<String>> = emptyMap(),
    @SerialName("verification") val verification: String = "notRequested",
) {
    constructor(from: AppActorOfferings) : this(
        current = from.current?.let { OfferingSurrogate(it) },
        all = from.all.mapValues { OfferingSurrogate(it.value) },
        productEntitlements = from.productEntitlements,
        verification = from.verification.wireValue,
    )
}

@Serializable
internal data class OfferingSurrogate(
    val id: String,
    @SerialName("display_name") val displayName: String,
    @SerialName("is_current") val isCurrent: Boolean,
    @SerialName("lookup_key") val lookupKey: String? = null,
    val metadata: Map<String, String>? = null,
    val packages: List<PackageSurrogate> = emptyList(),
) {
    constructor(from: AppActorOffering) : this(
        id = from.id,
        displayName = from.displayName,
        isCurrent = from.isCurrent,
        lookupKey = from.lookupKey,
        metadata = from.metadata.toStringMap(),
        packages = from.packages.map { PackageSurrogate(it) },
    )
}

@Serializable
internal data class PackageSurrogate(
    val id: String,
    @SerialName("package_type") val packageType: String,
    @SerialName("lookup_key") val lookupKey: String? = null,
    @SerialName("product_id") val productId: String,
    @SerialName("store_product_id") val storeProductId: String? = null,
    @SerialName("product_type") val productType: String,
    val store: String,
    @SerialName("base_plan_id") val basePlanId: String? = null,
    @SerialName("offer_id") val offerId: String? = null,
    @SerialName("localized_price_string") val localizedPriceString: String? = null,
    @SerialName("price_amount_micros") val priceAmountMicros: Long? = null,
    val price: Double? = null,
    @SerialName("currency_code") val currencyCode: String? = null,
    @SerialName("display_name") val displayName: String? = null,
    @SerialName("product_name") val productName: String? = null,
    @SerialName("product_description") val productDescription: String? = null,
    val metadata: Map<String, String>? = null,
    @SerialName("token_amount") val tokenAmount: Int? = null,
    val position: Int? = null,
    @SerialName("offering_id") val offeringId: String? = null,
    @SerialName("subscription_period") val subscriptionPeriod: SubscriptionPeriodSurrogate? = null,
    @SerialName("introductory_offer") val introductoryOffer: SubscriptionOfferSurrogate? = null,
    @SerialName("is_eligible_for_intro_offer") val isEligibleForIntroOffer: Boolean = false,
    @SerialName("promotional_offers") val promotionalOffers: List<SubscriptionOfferSurrogate> = emptyList(),
    @SerialName("pricing_phases") val pricingPhases: List<PricingPhaseSurrogate> = emptyList(),
) {
    companion object {
        operator fun invoke(from: AppActorPackage): PackageSurrogate {
            val introductoryOffer = (from.freePhase ?: from.introPhase)?.let { phase ->
                SubscriptionPeriodSurrogate.from(phase.period)?.let { period ->
                    SubscriptionOfferSurrogate.introductory(offerId = from.offerId, phase = phase, period = period)
                }
            }
            return PackageSurrogate(
                id = from.id,
                packageType = from.packageType.wireValue,
                lookupKey = from.lookupKey?.trim()?.takeIf { it.isNotEmpty() },
                productId = from.productId,
                storeProductId = from.storeProductId,
                productType = from.productType.wireValue,
                store = from.store.wireValue,
                basePlanId = from.basePlanId,
                offerId = from.offerId,
                localizedPriceString = from.localizedPriceString,
                priceAmountMicros = from.priceAmountMicros,
                price = from.price,
                currencyCode = from.currencyCode,
                displayName = from.displayName,
                productName = from.productName,
                productDescription = from.productDescription,
                metadata = from.metadata.toStringMap(),
                tokenAmount = from.tokenAmount,
                position = from.position,
                offeringId = from.offeringId,
                subscriptionPeriod = SubscriptionPeriodSurrogate.from(from.fullPricePhase?.period),
                introductoryOffer = introductoryOffer,
                isEligibleForIntroOffer = introductoryOffer != null,
                promotionalOffers = emptyList(),
                pricingPhases = from.pricingPhases.map(::PricingPhaseSurrogate),
            )
        }
    }
}

@Serializable
internal data class SubscriptionPeriodSurrogate(
    val value: Int,
    val unit: String,
) {
    companion object {
        fun from(period: AppActorSubscriptionPeriod?): SubscriptionPeriodSurrogate? {
            val parsed = period ?: return null
            if (parsed.unit == AppActorSubscriptionPeriodUnit.Unknown) return null
            return SubscriptionPeriodSurrogate(
                value = parsed.numberOfUnits,
                unit = parsed.unit.name.lowercase(),
            )
        }
    }
}

@Serializable
internal data class SubscriptionOfferSurrogate(
    val id: String? = null,
    val type: String,
    @SerialName("payment_mode") val paymentMode: String,
    val price: Double,
    @SerialName("localized_price_string") val localizedPriceString: String,
    val period: SubscriptionPeriodSurrogate,
    @SerialName("period_count") val periodCount: Int,
) {
    companion object {
        fun introductory(
            offerId: String?,
            phase: AppActorPricingPhase,
            period: SubscriptionPeriodSurrogate,
        ): SubscriptionOfferSurrogate {
            val mode = when (phase.paymentMode) {
                AppActorOfferPaymentMode.FreeTrial -> "freeTrial"
                AppActorOfferPaymentMode.SinglePayment -> "payUpFront"
                AppActorOfferPaymentMode.DiscountedRecurring -> "payAsYouGo"
                null -> if (phase.isFreeTrial) "freeTrial" else "payAsYouGo"
            }
            return SubscriptionOfferSurrogate(
                id = offerId,
                type = "introductory",
                paymentMode = mode,
                price = (phase.priceAmountMicros ?: 0L) / 1_000_000.0,
                localizedPriceString = phase.formattedPrice ?: "",
                period = period,
                periodCount = phase.billingCycleCount ?: 1,
            )
        }
    }
}

@Serializable
internal data class PricingPhaseSurrogate(
    @SerialName("billing_period") val billingPeriod: String? = null,
    @SerialName("formatted_price") val formattedPrice: String? = null,
    @SerialName("price_amount_micros") val priceAmountMicros: Long? = null,
    @SerialName("currency_code") val currencyCode: String? = null,
    @SerialName("billing_cycle_count") val billingCycleCount: Int? = null,
    @SerialName("recurrence_mode") val recurrenceMode: String? = null,
    val period: SubscriptionPeriodSurrogate? = null,
    @SerialName("is_free_trial") val isFreeTrial: Boolean = false,
    @SerialName("payment_mode") val paymentMode: String? = null,
) {
    constructor(from: AppActorPricingPhase) : this(
        billingPeriod = from.billingPeriod,
        formattedPrice = from.formattedPrice,
        priceAmountMicros = from.priceAmountMicros,
        currencyCode = from.currencyCode,
        billingCycleCount = from.billingCycleCount,
        recurrenceMode = from.recurrenceMode?.toWireValue(),
        period = SubscriptionPeriodSurrogate.from(from.period),
        isFreeTrial = from.isFreeTrial,
        paymentMode = from.paymentMode?.toWireValue(),
    )
}

private fun AppActorRecurrenceMode.toWireValue(): String = when (this) {
    AppActorRecurrenceMode.InfiniteRecurring -> "infinite_recurring"
    AppActorRecurrenceMode.FiniteRecurring -> "finite_recurring"
    AppActorRecurrenceMode.NonRecurring -> "non_recurring"
}

private fun AppActorOfferPaymentMode.toWireValue(): String = when (this) {
    AppActorOfferPaymentMode.FreeTrial -> "free_trial"
    AppActorOfferPaymentMode.SinglePayment -> "single_payment"
    AppActorOfferPaymentMode.DiscountedRecurring -> "discounted_recurring"
}

private fun AppActorMetadata.toStringMap(): Map<String, String>? =
    takeIf { it.isNotEmpty() }?.mapValues { (_, v) -> v?.toString() ?: "" }
