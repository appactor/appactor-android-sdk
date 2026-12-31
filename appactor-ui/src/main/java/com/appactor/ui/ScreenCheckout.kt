package com.appactor.ui

import android.app.Activity
import com.appactor.android.api.AppActor
import com.appactor.android.models.AppActorError
import com.appactor.android.models.AppActorOffering
import com.appactor.android.models.AppActorPackage
import com.appactor.android.models.AppActorPackageType
import com.appactor.android.models.AppActorPricingPhase
import com.appactor.android.models.AppActorPurchaseResult
import com.appactor.android.models.AppActorRecurrenceMode
import com.appactor.android.models.AppActorSubscriptionPeriodUnit
import com.appactor.android.spi.AppActorScreensScreenContext
import com.appactor.android.spi.AppActorScreensSpi
import com.appactor.android.spi.InternalAppActorScreensApi
import kotlinx.coroutines.CancellationException
import java.text.NumberFormat
import java.util.Currency
import java.util.Locale
import kotlin.math.floor

/**
 * Snapshot of one Google Play pricing phase used to compare displayed vs refreshed terms.
 */
internal data class ScreenPricingPhaseSummary(
    val billingPeriod: String? = null,
    val formattedPrice: String? = null,
    val priceAmountMicros: Long? = null,
    val currencyCode: String? = null,
    val billingCycleCount: Int? = null,
    val recurrenceMode: String? = null,
)

/**
 * Comparable package pricing terms capturing price, currency, billing phases, and trial/intro
 * offers so checkout never relies solely on `package.id` or `lookupKey`.
 */
internal data class ScreenPackageTerms(
    val lookupKey: String,
    val formattedPrice: String,
    val priceAmountMicros: Long? = null,
    val currencyCode: String = "",
    val pricingPhases: List<ScreenPricingPhaseSummary> = emptyList(),
    val trialSummary: String? = null,
    val introSummary: String? = null,
    val storeProductId: String? = null,
    val basePlanId: String? = null,
    val offerId: String? = null,
) {
    /**
     * Deterministic canonical signature of all displayed/store terms.
     */
    val pricingSignature: String
        get() = buildString {
            append(lookupKey)
            append('|')
            append(storeProductId.orEmpty())
            append('|')
            append(basePlanId.orEmpty())
            append('|')
            append(offerId.orEmpty())
            append('|')
            append(priceAmountMicros ?: "null")
            append('|')
            append(currencyCode.uppercase())
            append('|')
            if (pricingPhases.isNotEmpty()) {
                pricingPhases.joinTo(this, separator = ";") { phase ->
                    "${phase.priceAmountMicros ?: "null"}:${phase.currencyCode.orEmpty().uppercase()}:" +
                        "${phase.billingPeriod.orEmpty()}:${phase.billingCycleCount ?: "null"}:" +
                        phase.recurrenceMode.orEmpty()
                }
            } else {
                append(formattedPrice)
            }
            append('|')
            append(trialSummary.orEmpty())
            append('|')
            append(introSummary.orEmpty())
        }

    /**
     * Returns `true` only when SKU identity, price, currency, pricing phases, and trial/intro terms all match.
     * Never matches solely on `lookupKey` or `package.id`.
     */
    fun matchesTerms(other: ScreenPackageTerms): Boolean {
        if (lookupKey != other.lookupKey) return false
        if (storeProductId != other.storeProductId) return false
        if (basePlanId != other.basePlanId) return false
        if (offerId != other.offerId) return false
        if (!currencyCode.equals(other.currencyCode, ignoreCase = true)) return false
        val hasStructuredDisplayed = priceAmountMicros != null || pricingPhases.isNotEmpty()
        if (hasStructuredDisplayed) {
            if (priceAmountMicros != other.priceAmountMicros) return false
            if (pricingPhases.size != other.pricingPhases.size) return false
            val phasesMatch = pricingPhases.zip(other.pricingPhases).all { (displayed, fresh) ->
                displayed.priceAmountMicros == fresh.priceAmountMicros &&
                    displayed.currencyCode.orEmpty().equals(fresh.currencyCode.orEmpty(), ignoreCase = true) &&
                    displayed.billingPeriod == fresh.billingPeriod &&
                    displayed.billingCycleCount == fresh.billingCycleCount &&
                    displayed.recurrenceMode == fresh.recurrenceMode
            }
            if (!phasesMatch) return false
        }
        if (pricingPhases.isEmpty() || other.pricingPhases.isEmpty()) {
            if (formattedPrice != other.formattedPrice) return false
        } else if (formattedPrice.isNotBlank() && other.formattedPrice.isNotBlank() &&
            formattedPrice != other.formattedPrice
        ) {
            return false
        }
        return trialSummary == other.trialSummary && introSummary == other.introSummary
    }
}

/**
 * Confirmation state presented via a native Compose `AlertDialog` when refreshed store terms
 * differ from the terms displayed on screen.
 */
internal data class PendingPriceConfirmation(
    val packageKey: String,
    val offeringKey: String?,
    val displayName: String,
    val displayedTerms: ScreenPackageTerms?,
    val refreshedTerms: ScreenPackageTerms,
)

internal data class ResolvedCheckoutPackage(
    val lookupKey: String,
    val offeringKey: String?,
    val summary: ScreenPackageSummary,
    val terms: ScreenPackageTerms,
    val appActorPackage: AppActorPackage? = null,
    val expectedPricingPhases: List<AppActorPricingPhase> = emptyList(),
) {
    val productId: String? get() = appActorPackage?.productId ?: terms.storeProductId

    fun purchaseFailure(message: String, cause: Throwable? = null): ScreenPurchaseOutcome.Failed =
        ScreenPurchaseOutcome.Failed(lookupKey, productId, message, (cause as? AppActorError)?.toWireCode())
}

internal fun Throwable.toRestoreFailure(): ScreenRestoreOutcome.Failed =
    ScreenRestoreOutcome.Failed(message ?: "Restore failed.", (this as? AppActorError)?.toWireCode())

@OptIn(InternalAppActorScreensApi::class)
internal interface ScreenCheckoutGateway {
    suspend fun fetchOfferings(
        forceRefresh: Boolean,
        offeringKey: String?,
    ): Map<String, ResolvedCheckoutPackage>

    suspend fun fetchOfferings(
        forceRefresh: Boolean,
        offeringKey: String?,
        language: String?,
    ): Map<String, ResolvedCheckoutPackage> = fetchOfferings(
        forceRefresh = forceRefresh,
        offeringKey = offeringKey,
    )

    suspend fun purchase(
        activity: Activity?,
        resolved: ResolvedCheckoutPackage,
        expectedPricingPhases: List<AppActorPricingPhase>,
        screenContext: AppActorScreensScreenContext?,
    ): ScreenPurchaseOutcome

    suspend fun restore(): ScreenRestoreOutcome
}

@OptIn(InternalAppActorScreensApi::class)
internal object LiveAppActorCheckoutGateway : ScreenCheckoutGateway {
    override suspend fun fetchOfferings(
        forceRefresh: Boolean,
        offeringKey: String?,
    ): Map<String, ResolvedCheckoutPackage> = fetchOfferings(
        forceRefresh = forceRefresh,
        offeringKey = offeringKey,
        language = null,
    )

    override suspend fun fetchOfferings(
        forceRefresh: Boolean,
        offeringKey: String?,
        language: String?,
    ): Map<String, ResolvedCheckoutPackage> {
        val offerings = AppActor.offerings(forceRefresh = forceRefresh)
        val offering = if (!offeringKey.isNullOrBlank()) {
            offerings.offering(offeringKey)
        } else {
            offerings.current
        } ?: return emptyMap()
        return mapOfferingPackages(offering, offeringKey, language = language)
    }

    override suspend fun purchase(
        activity: Activity?,
        resolved: ResolvedCheckoutPackage,
        expectedPricingPhases: List<AppActorPricingPhase>,
        screenContext: AppActorScreensScreenContext?,
    ): ScreenPurchaseOutcome {
        val targetActivity = activity
            ?.takeUnless { it.isFinishing || it.isDestroyed }
            ?: return resolved.purchaseFailure("An active Activity is required to launch Google Play Billing.")
        val basePackage = resolved.appActorPackage
            ?: return resolved.purchaseFailure("Package '${resolved.lookupKey}' is unavailable from the store.")
        val pkgToBuy = if (expectedPricingPhases.isNotEmpty()) {
            basePackage.copy(pricingPhases = expectedPricingPhases)
        } else {
            basePackage
        }
        return try {
            val result = if (screenContext != null) {
                AppActorScreensSpi.purchasePackageForScreens(
                    activity = targetActivity,
                    appActorPackage = pkgToBuy,
                    screenContext = screenContext,
                )
            } else {
                // Preview and local sessions omit purchase attribution.
                AppActor.purchase(
                    activity = targetActivity,
                    appActorPackage = pkgToBuy,
                )
            }
            mapPurchaseResult(result, resolved.lookupKey, pkgToBuy.productId)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            resolved.purchaseFailure(t.message ?: "Purchase failed.", t)
        }
    }

    override suspend fun restore(): ScreenRestoreOutcome = try {
        val info = AppActor.restorePurchases()
        ScreenRestoreOutcome.Success(activeEntitlementKeys = info.activeEntitlementKeys)
    } catch (e: CancellationException) {
        throw e
    } catch (t: Throwable) {
        t.toRestoreFailure()
    }

    fun mapCachedOfferings(
        offeringKey: String?,
        language: String? = null,
    ): Map<String, ResolvedCheckoutPackage> {
        val offerings = AppActor.cachedOfferings ?: return emptyMap()
        val offering = if (!offeringKey.isNullOrBlank()) {
            offerings.offering(offeringKey)
        } else {
            offerings.current
        } ?: return emptyMap()
        return mapOfferingPackages(offering, offeringKey, language = language)
    }

    internal fun mapPurchaseResult(
        result: AppActorPurchaseResult,
        packageKey: String,
        fallbackProductId: String?,
    ): ScreenPurchaseOutcome = when (result) {
        is AppActorPurchaseResult.Success -> ScreenPurchaseOutcome.Success(
            packageKey = packageKey,
            productId = result.purchaseInfo?.productId ?: fallbackProductId,
            transactionId = result.purchaseInfo?.transactionId,
            activeEntitlementKeys = result.customerInfo.activeEntitlementKeys,
        )
        is AppActorPurchaseResult.Queued -> ScreenPurchaseOutcome.Queued(
            packageKey = packageKey,
            productId = result.purchaseInfo?.productId ?: fallbackProductId,
            transactionId = result.purchaseInfo?.transactionId,
            activeEntitlementKeys = result.customerInfo?.activeEntitlementKeys,
        )
        AppActorPurchaseResult.Pending -> ScreenPurchaseOutcome.Pending(packageKey, fallbackProductId)
        AppActorPurchaseResult.Cancelled -> ScreenPurchaseOutcome.Cancelled(packageKey, fallbackProductId)
    }

    internal fun mapOfferingPackages(
        offering: AppActorOffering,
        requestedOfferingKey: String?,
        language: String? = null,
    ): Map<String, ResolvedCheckoutPackage> {
        val dearestPerMonthByCurrency = HashMap<String, Double>()
        for (pkg in offering.packages) {
            val (unit, count) = resolvePeriod(pkg)
            if (unit == null || count == null || count <= 0) continue
            val currency = (pkg.fullPricePhase?.currencyCode ?: pkg.currencyCode)
                ?.uppercase(Locale.ROOT)
                ?.takeIf { it.isNotBlank() }
                ?: continue
            val priceAmount = resolvePriceAmount(pkg) ?: continue
            if (!priceAmount.isFinite() || priceAmount <= 0.0) continue
            val months = count.toDouble() * monthsPerUnit(unit)
            if (months <= 0.0) continue
            val perMonth = priceAmount / months
            val existing = dearestPerMonthByCurrency[currency]
            if (existing == null || perMonth > existing) {
                dearestPerMonthByCurrency[currency] = perMonth
            }
        }
        val resolved = LinkedHashMap<String, ResolvedCheckoutPackage>()
        for (pkg in offering.packages) {
            // Strict exact lookupKey matching — never fall back to id, identifier, packageType, or productId.
            val key = pkg.lookupKey?.takeIf { it.isNotBlank() } ?: continue
            val currency = (pkg.fullPricePhase?.currencyCode ?: pkg.currencyCode)
                ?.uppercase(Locale.ROOT)
                ?.takeIf { it.isNotBlank() }
            val summary = pkg.toScreenPackageSummary(
                lookupKey = key,
                dearestPerMonth = currency?.let(dearestPerMonthByCurrency::get),
                baselineCurrency = currency,
                language = language,
            )
            val terms = pkg.toScreenPackageTerms(lookupKey = key)
            resolved[key] = ResolvedCheckoutPackage(
                lookupKey = key,
                offeringKey = requestedOfferingKey ?: offering.offeringKey,
                summary = summary,
                terms = terms,
                appActorPackage = pkg,
                expectedPricingPhases = pkg.pricingPhases,
            )
        }
        return resolved
    }
}

internal fun AppActorPackage.toScreenPackageTerms(lookupKey: String): ScreenPackageTerms {
    val fullPhase = fullPricePhase
    val resolvedCurrency = (fullPhase?.currencyCode ?: currencyCode).orEmpty()
    val resolvedPrice = localizedPriceString?.takeIf { it.isNotBlank() }
        ?: fullPhase?.formattedPrice.orEmpty()
    val resolvedMicros = fullPhase?.priceAmountMicros ?: priceAmountMicros
    val phaseSummaries = pricingPhases.map { phase ->
        ScreenPricingPhaseSummary(
            billingPeriod = phase.billingPeriod,
            formattedPrice = phase.formattedPrice,
            priceAmountMicros = phase.priceAmountMicros,
            currencyCode = phase.currencyCode,
            billingCycleCount = phase.billingCycleCount,
            recurrenceMode = phase.recurrenceMode?.name,
        )
    }
    val trial = freePhase?.let { phase ->
        val periodText = formatPhasePeriod(phase.billingPeriod)
        val cycleSuffix = formatCycleCountSuffix(phase.billingCycleCount)
        if (periodText != null) {
            "$periodText free trial$cycleSuffix"
        } else {
            "Free trial$cycleSuffix"
        }
    }
    val intro = introPhase?.let { phase ->
        val periodText = formatPhasePeriod(phase.billingPeriod)
        val cycleSuffix = formatCycleCountSuffix(phase.billingCycleCount)
        val price = phase.formattedPrice ?: phase.priceAmountMicros?.toString().orEmpty()
        if (periodText != null) {
            "$price for $periodText$cycleSuffix"
        } else {
            "$price intro$cycleSuffix"
        }
    }
    return ScreenPackageTerms(
        lookupKey = lookupKey,
        formattedPrice = resolvedPrice,
        priceAmountMicros = resolvedMicros,
        currencyCode = resolvedCurrency,
        pricingPhases = phaseSummaries,
        trialSummary = trial,
        introSummary = intro,
        storeProductId = storeProductId?.takeIf { it.isNotBlank() } ?: productId.takeIf { it.isNotBlank() },
        basePlanId = basePlanId?.takeIf { it.isNotBlank() },
        offerId = offerId?.takeIf { it.isNotBlank() },
    )
}

/**
 * Exhaustive R8-safe wire-code mapper for [AppActorError]. Never relies on `simpleName` reflection.
 */
internal fun AppActorError.toWireCode(): String = when (this) {
    AppActorError.NotConfigured -> "NotConfigured"
    AppActorError.AlreadyConfigured -> "AlreadyConfigured"
    is AppActorError.InvalidConfiguration -> "InvalidConfiguration"
    is AppActorError.Network -> "Network"
    is AppActorError.Server -> "Server"
    is AppActorError.PurchaseFailed -> "PurchaseFailed"
    is AppActorError.ReceiptPostFailed -> "ReceiptPostFailed"
    is AppActorError.Decoding -> "Decoding"
    is AppActorError.StoreProductsMissing -> "StoreProductsMissing"
    is AppActorError.CustomerNotFound -> "CustomerNotFound"
    is AppActorError.ReceiptQueuedForRetry -> "ReceiptQueuedForRetry"
    AppActorError.PurchaseAlreadyInProgress -> "PurchaseAlreadyInProgress"
    is AppActorError.ProductNotAvailable -> "ProductNotAvailable"
    is AppActorError.InvalidOffer -> "InvalidOffer"
    is AppActorError.PurchaseIneligible -> "PurchaseIneligible"
    is AppActorError.SignatureVerificationFailed -> "SignatureVerificationFailed"
    is AppActorError.SignatureTimestampOutOfRange -> "SignatureTimestampOutOfRange"
    is AppActorError.SignatureMissing -> "SignatureMissing"
    is AppActorError.NonceMismatch -> "NonceMismatch"
    is AppActorError.IntermediateCertInvalid -> "IntermediateCertInvalid"
    is AppActorError.IntermediateKeyExpired -> "IntermediateKeyExpired"
    is AppActorError.Unknown -> "Unknown"
}

internal fun AppActorPackage.toScreenPackageSummary(
    lookupKey: String,
    dearestPerMonth: Double? = null,
    baselineCurrency: String? = null,
    language: String? = null,
): ScreenPackageSummary {
    val fullPhase = fullPricePhase
    val resolvedCurrency = (fullPhase?.currencyCode ?: currencyCode).orEmpty()
    val locale = resolveMoneyLocale(language)
    val resolvedPrice = localizedPriceString?.takeIf { it.isNotBlank() }
        ?: fullPhase?.formattedPrice.orEmpty()
    val resolvedSymbol = resolvedCurrency
        .takeIf { it.length == 3 }
        ?.let { code -> runCatching { Currency.getInstance(code).getSymbol(locale) }.getOrNull() }
        .orEmpty()

    val (periodUnit, periodCount) = resolvePeriod(this)
    val trialPeriod = freePhase?.period
    val introOffer = introPhase
    val firstIntroPhase = freePhase ?: introOffer
    val firstPaidOffer = if (freePhase == null) introOffer else null
    val secondOffer = if (freePhase != null) introOffer else null
    val firstPaidMultiCycle = firstPaidOffer?.takeIf {
        (it.billingCycleCount ?: 0) > 1 && (it.priceAmountMicros ?: 0L) > 0L
    }
    val secondOfferMultiCycle = secondOffer?.takeIf {
        (it.billingCycleCount ?: 0) > 1 && (it.priceAmountMicros ?: 0L) > 0L
    }

    val priceAmount = resolvePriceAmount(this)
    var pricePerDayString: String? = null
    var pricePerWeekString: String? = null
    var pricePerMonthString: String? = null
    var pricePerYearString: String? = null
    var savingsPercent: Int? = null
    var comparePriceString: String? = null

    if (periodUnit != null && periodCount != null && periodCount > 0 && priceAmount != null && priceAmount.isFinite() && priceAmount >= 0.0) {
        val months = periodCount.toDouble() * monthsPerUnit(periodUnit)
        if (months > 0.0) {
            val perMonth = priceAmount / months
            pricePerDayString = ScreenMoneyFormatter.format(perMonth * monthsPerUnit("day"), resolvedCurrency, locale)
            pricePerWeekString = ScreenMoneyFormatter.format(perMonth * monthsPerUnit("week"), resolvedCurrency, locale)
            pricePerMonthString = ScreenMoneyFormatter.format(perMonth, resolvedCurrency, locale)
            pricePerYearString = ScreenMoneyFormatter.format(perMonth * monthsPerUnit("year"), resolvedCurrency, locale)

            val currencyMatches = baselineCurrency == null ||
                (resolvedCurrency.isNotBlank() && resolvedCurrency.equals(baselineCurrency, ignoreCase = true))
            if (dearestPerMonth != null && dearestPerMonth.isFinite() && dearestPerMonth > 0.0 && priceAmount > 0.0 && currencyMatches) {
                // Round down with epsilon tolerance to avoid overstating savings.
                val discount = floor(100.0 * (1.0 - perMonth / dearestPerMonth) + 1e-9).toInt()
                if (discount >= 1) {
                    savingsPercent = discount
                    comparePriceString = ScreenMoneyFormatter.format(dearestPerMonth * months, resolvedCurrency, locale)
                }
            }
        }
    }

    return ScreenPackageSummary(
        lookupKey = lookupKey,
        displayName = displayName?.takeIf { it.isNotBlank() }
            ?: productName?.takeIf { it.isNotBlank() }
            ?: lookupKey,
        priceString = resolvedPrice,
        currencyCode = resolvedCurrency,
        currencySymbol = resolvedSymbol,
        periodUnit = periodUnit,
        periodCount = periodCount,
        pricePerDayString = pricePerDayString,
        pricePerWeekString = pricePerWeekString,
        pricePerMonthString = pricePerMonthString,
        pricePerYearString = pricePerYearString,
        introFreeTrialUnit = firstIntroPhase?.period?.unit?.toWireUnit(),
        introFreeTrialCount = firstIntroPhase?.totalPeriodUnits(),
        offerPriceString = firstPaidOffer?.formattedPrice?.takeIf { it.isNotBlank() },
        secondOfferPriceString = secondOffer?.formattedPrice?.takeIf { it.isNotBlank() },
        secondOfferPeriodUnit = secondOffer?.period?.unit?.toWireUnit(),
        secondOfferPeriodCount = secondOffer?.totalPeriodUnits(),
        offerCyclePeriodUnit = firstPaidMultiCycle?.period?.unit?.toWireUnit(),
        offerCyclePeriodCount = firstPaidMultiCycle?.period?.numberOfUnits,
        offerBillingCycleCount = firstPaidMultiCycle?.billingCycleCount,
        secondOfferCyclePeriodUnit = secondOfferMultiCycle?.period?.unit?.toWireUnit(),
        secondOfferCyclePeriodCount = secondOfferMultiCycle?.period?.numberOfUnits,
        secondOfferBillingCycleCount = secondOfferMultiCycle?.billingCycleCount,
        savingsPercent = savingsPercent,
        comparePriceString = comparePriceString,
        isTrial = trialPeriod != null,
        hasIntroOffer = trialPeriod != null || introOffer != null,
        offerType = when {
            trialPeriod != null -> "freeTrial"
            introOffer != null -> "introDiscount"
            else -> "none"
        },
    )
}

internal fun ScreenPackageSummary.toFallbackTerms(): ScreenPackageTerms {
    val trial = if (isTrial || (introFreeTrialUnit != null && (introFreeTrialCount ?: 0) > 0 && offerPriceString.isNullOrBlank())) {
        val count = introFreeTrialCount ?: 0
        val unit = introFreeTrialUnit.orEmpty()
        if (count > 0 && unit.isNotEmpty()) "$count $unit free trial" else "Free trial"
    } else {
        null
    }
    val intro = offerPriceString?.takeIf { it.isNotBlank() }?.let { price ->
        val cycleCount = offerBillingCycleCount?.takeIf { it > 1 }
        val cyclePeriodUnit = offerCyclePeriodUnit
        val cyclePeriodCount = offerCyclePeriodCount?.takeIf { it > 0 }
        val count = introFreeTrialCount
        val unit = introFreeTrialUnit
        when {
            cycleCount != null && !cyclePeriodUnit.isNullOrEmpty() && cyclePeriodCount != null -> {
                "$price for $cyclePeriodCount $cyclePeriodUnit${formatCycleCountSuffix(cycleCount)}"
            }
            count != null && count > 0 && !unit.isNullOrEmpty() -> "$price for $count $unit"
            else -> price
        }
    }
    return ScreenPackageTerms(
        lookupKey = lookupKey,
        formattedPrice = priceString,
        priceAmountMicros = null,
        currencyCode = currencyCode,
        pricingPhases = emptyList(),
        trialSummary = trial,
        introSummary = intro,
    )
}

private fun resolvePeriod(pkg: AppActorPackage): Pair<String?, Int?> {
    pkg.fullPricePhase?.period?.let { period ->
        val unit = period.unit.toWireUnit()
        if (unit != null) return unit to period.numberOfUnits
    }
    return when (pkg.packageType) {
        AppActorPackageType.Weekly -> "week" to 1
        AppActorPackageType.Monthly -> "month" to 1
        AppActorPackageType.TwoMonth -> "month" to 2
        AppActorPackageType.ThreeMonth -> "month" to 3
        AppActorPackageType.SixMonth -> "month" to 6
        AppActorPackageType.Annual -> "year" to 1
        else -> null to null
    }
}

private fun AppActorSubscriptionPeriodUnit.toWireUnit(): String? = when (this) {
    AppActorSubscriptionPeriodUnit.Day -> "day"
    AppActorSubscriptionPeriodUnit.Week -> "week"
    AppActorSubscriptionPeriodUnit.Month -> "month"
    AppActorSubscriptionPeriodUnit.Year -> "year"
    AppActorSubscriptionPeriodUnit.Unknown -> null
}

private fun resolvePriceAmount(pkg: AppActorPackage): Double? =
    pkg.fullPricePhase?.priceAmountMicros?.let { it.toDouble() / 1_000_000.0 }
        ?: pkg.price?.takeIf { it.isFinite() }

private fun resolveMoneyLocale(language: String?): Locale =
    language?.trim()?.takeIf { it.isNotEmpty() }?.let(Locale::forLanguageTag) ?: Locale.getDefault()

/** Approximate month factor for per-period price comparisons. */
private fun monthsPerUnit(unit: String): Double = when (unit) {
    "day" -> 12.0 / 365.0
    "week" -> 12.0 / 52.0
    "month" -> 1.0
    "year" -> 12.0
    else -> 1.0
}

private object ScreenMoneyFormatter {
    private val lock = Any()
    private val formatters = HashMap<String, NumberFormat>()

    fun format(amount: Double, currencyCode: String, locale: Locale): String? {
        if (!amount.isFinite()) return null
        val normalizedCode = currencyCode.trim().uppercase(Locale.ROOT)
        if (normalizedCode.length != 3) return null
        val key = "${locale.toLanguageTag()}|$normalizedCode"
        return synchronized(lock) {
            val formatter = formatters[key] ?: run {
                val currency = runCatching { Currency.getInstance(normalizedCode) }.getOrNull()
                    ?: return@synchronized null
                val created = NumberFormat.getCurrencyInstance(locale).apply {
                    this.currency = currency
                }
                if (formatters.size >= 32) {
                    formatters.clear()
                }
                formatters[key] = created
                created
            }
            formatter.format(amount)
        }
    }
}

private fun AppActorPricingPhase.totalPeriodUnits(): Int? {
    val baseUnits = period?.numberOfUnits?.takeIf { it > 0 } ?: return null
    val cycles = billingCycleCount?.takeIf { it > 1 } ?: return baseUnits
    return (baseUnits.toLong() * cycles.toLong()).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
}

private val TRIAL_SUMMARY_REGEX =
    Regex("^(\\d+)\\s+(day|week|month|year)s?\\s+free trial(?:\\s+×\\s+(\\d+)\\s+cycles?)?$", RegexOption.IGNORE_CASE)
private val BARE_TRIAL_REGEX =
    Regex("^(?:free trial|freeTrial)(?:\\s+×\\s+(\\d+)\\s+cycles?)?$", RegexOption.IGNORE_CASE)
private val INTRO_SUMMARY_REGEX =
    Regex("^(.+?)\\s+for\\s+(\\d+)\\s+(day|week|month|year)s?(?:\\s+×\\s+(\\d+)\\s+cycles?)?$", RegexOption.IGNORE_CASE)
private val BARE_INTRO_REGEX =
    Regex("^(.+?)\\s+intro(?:\\s+×\\s+(\\d+)\\s+cycles?)?$", RegexOption.IGNORE_CASE)

private fun formatLocalizedPeriod(count: Int, unit: String, strings: ScreenStringTable): String {
    val label = when (unit.lowercase(Locale.ROOT)) {
        "day" -> if (count == 1) strings.daySingular else strings.dayPlural
        "week" -> if (count == 1) strings.weekSingular else strings.weekPlural
        "month" -> if (count == 1) strings.monthSingular else strings.monthPlural
        "year" -> if (count == 1) strings.yearSingular else strings.yearPlural
        else -> unit
    }
    return "$count $label"
}

private fun formatPhasePeriod(billingPeriod: String?, language: String = "en"): String? {
    val parsed = AppActorPricingPhase(billingPeriod = billingPeriod).period
        ?: return billingPeriod?.takeIf { it.isNotBlank() }
    val unit = parsed.unit.toWireUnit() ?: return billingPeriod?.takeIf { it.isNotBlank() }
    return formatLocalizedPeriod(parsed.numberOfUnits, unit, ScreenLocalizedStrings.tableFor(language))
}

private fun formatCycleCountSuffix(billingCycleCount: Int?, language: String = "en"): String {
    val cycles = billingCycleCount?.takeIf { it > 0 } ?: return ""
    val strings = ScreenLocalizedStrings.tableFor(language)
    return if (cycles == 1) {
        " ${strings.cycleSingular}"
    } else {
        " ${strings.cyclePlural.replace("{count}", cycles.toString())}"
    }
}

private fun localizeTrialSummary(summary: String, language: String): String {
    if (ScreenLocalizedStrings.normalizeLanguage(language) == "en") return summary
    val strings = ScreenLocalizedStrings.tableFor(language)
    TRIAL_SUMMARY_REGEX.matchEntire(summary.trim())?.let { match ->
        val count = match.groupValues[1].toIntOrNull() ?: return@let
        val unit = match.groupValues[2]
        val cycles = match.groupValues[3].toIntOrNull()
        val periodText = formatLocalizedPeriod(count, unit, strings)
        return "${strings.freeTrial} ${strings.forPeriod.replace("{period}", periodText)}${formatCycleCountSuffix(cycles, language)}"
    }
    BARE_TRIAL_REGEX.matchEntire(summary.trim())?.let { match ->
        val cycles = match.groupValues[1].toIntOrNull()
        return "${strings.freeTrial}${formatCycleCountSuffix(cycles, language)}"
    }
    return summary
}

private fun localizeIntroSummary(summary: String, language: String): String {
    if (ScreenLocalizedStrings.normalizeLanguage(language) == "en") return summary
    val strings = ScreenLocalizedStrings.tableFor(language)
    INTRO_SUMMARY_REGEX.matchEntire(summary.trim())?.let { match ->
        val price = match.groupValues[1]
        val count = match.groupValues[2].toIntOrNull() ?: return@let
        val unit = match.groupValues[3]
        val cycles = match.groupValues[4].toIntOrNull()
        val periodText = formatLocalizedPeriod(count, unit, strings)
        return "$price ${strings.forPeriod.replace("{period}", periodText)}${formatCycleCountSuffix(cycles, language)}"
    }
    BARE_INTRO_REGEX.matchEntire(summary.trim())?.let { match ->
        val price = match.groupValues[1]
        val cycles = match.groupValues[2].toIntOrNull()
        return "$price ${strings.introOffer}${formatCycleCountSuffix(cycles, language)}"
    }
    return summary
}

internal fun ScreenPricingPhaseSummary.formatPhaseSummary(language: String = "en"): String {
    val strings = ScreenLocalizedStrings.tableFor(language)
    val isFree = priceAmountMicros == 0L
    val periodText = formatPhasePeriod(billingPeriod, language)
    val priceText = when {
        isFree -> strings.freeTrial
        !formattedPrice.isNullOrBlank() -> formattedPrice
        priceAmountMicros != null -> priceAmountMicros.toString()
        else -> "—"
    }
    return buildString {
        append(priceText)
        if (!currencyCode.isNullOrBlank() && !isFree) {
            append(" (")
            append(currencyCode)
            append(')')
        }
        when (recurrenceMode) {
            AppActorRecurrenceMode.InfiniteRecurring.name -> {
                if (periodText != null) {
                    append(" / ")
                    append(periodText)
                    append(' ')
                    append(strings.recurring)
                } else {
                    append(' ')
                    append(strings.recurring)
                }
            }
            AppActorRecurrenceMode.NonRecurring.name -> {
                if (periodText != null) {
                    append(' ')
                    append(strings.forPeriod.replace("{period}", periodText))
                }
                append(" (")
                append(strings.oneTime)
                append(')')
            }
            else -> {
                if (periodText != null) {
                    append(' ')
                    append(strings.forPeriod.replace("{period}", periodText))
                }
                append(formatCycleCountSuffix(billingCycleCount, language))
            }
        }
    }
}

internal fun ScreenPackageTerms.formatTermsSummary(language: String = "en"): String {
    if (pricingPhases.isNotEmpty()) {
        return pricingPhases.joinToString(separator = " → ") { it.formatPhaseSummary(language) }
    }
    return buildString {
        append(formattedPrice.ifBlank { priceAmountMicros?.toString() ?: "—" })
        if (currencyCode.isNotBlank()) {
            append(" (")
            append(currencyCode)
            append(')')
        }
        if (!trialSummary.isNullOrBlank()) {
            append(" · ")
            append(localizeTrialSummary(trialSummary, language))
        }
        if (!introSummary.isNullOrBlank()) {
            append(" · ")
            append(localizeIntroSummary(introSummary, language))
        }
    }
}
