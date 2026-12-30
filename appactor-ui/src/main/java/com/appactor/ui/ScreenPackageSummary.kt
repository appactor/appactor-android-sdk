package com.appactor.ui

import com.appactor.screens.StoreWords
import com.appactor.screens.TextTemplateResolver
import java.time.LocalDate

/**
 * Read-only package display metadata supplied from live `AppActorOfferings`
 * or local preview data so `<Text>`, `<RichText>`, and `<TimelineItem drawnFor="...">`
 * render package variables and trial visibility without coupling `:appactor-ui` to billing internals.
 */
internal data class ScreenPackageSummary(
    val lookupKey: String,
    val displayName: String = lookupKey,
    val priceString: String,
    val currencyCode: String = "",
    val currencySymbol: String = "",
    val periodUnit: String? = null,
    val periodCount: Int? = null,
    val pricePerDayString: String? = null,
    val pricePerWeekString: String? = null,
    val pricePerMonthString: String? = null,
    val pricePerYearString: String? = null,
    val introFreeTrialUnit: String? = null,
    val introFreeTrialCount: Int? = null,
    val offerPriceString: String? = null,
    val secondOfferPriceString: String? = null,
    val secondOfferPeriodUnit: String? = null,
    val secondOfferPeriodCount: Int? = null,
    val offerCyclePeriodUnit: String? = null,
    val offerCyclePeriodCount: Int? = null,
    val offerBillingCycleCount: Int? = null,
    val secondOfferCyclePeriodUnit: String? = null,
    val secondOfferCyclePeriodCount: Int? = null,
    val secondOfferBillingCycleCount: Int? = null,
    val savingsPercent: Int? = null,
    val comparePriceString: String? = null,
    val isTrial: Boolean = false,
    val hasIntroOffer: Boolean = isTrial ||
        !offerPriceString.isNullOrEmpty() ||
        (introFreeTrialUnit != null && (introFreeTrialCount ?: 0) > 0),
    val offerType: String? = null,
)

internal object PackageVariableResolver {
    private val supportedUnits = setOf("day", "week", "month", "year")

    fun buyerHasOffer(
        summary: ScreenPackageSummary?,
        storeWords: StoreWords,
    ): Boolean {
        if (summary == null) return false
        return !offerPriceOf(summary, storeWords).isNullOrEmpty()
    }

    /**
     * Closed offer type for a package (`"freeTrial"`, `"introDiscount"`, or `"none"`).
     */
    fun offerTypeOf(
        summary: ScreenPackageSummary?,
        storeWords: StoreWords,
    ): String {
        if (summary == null || !buyerHasOffer(summary, storeWords)) return "none"
        val explicit = summary.offerType
        if (explicit == "freeTrial" || explicit == "introDiscount") return explicit
        if (summary.isTrial) return "freeTrial"
        val price = offerPriceOf(summary, storeWords) ?: return "none"
        return if (hasUnicodeDecimalDigit(price)) "introDiscount" else "freeTrial"
    }

    /**
     * Builds the read-only `package` condition scope snapshot.
     * Explicitly binds `"key" to null` when no package is selected so `package.key == null`
     * and `package.key != 'annual'` evaluate to `true` (never unknown).
     */
    fun packageConditionMap(
        selectedKey: String?,
        summary: ScreenPackageSummary?,
        storeWords: StoreWords,
    ): Map<String, Any?> {
        if (selectedKey.isNullOrBlank() || summary == null) {
            return linkedMapOf(
                "key" to null,
                "hasOffer" to false,
                "offerType" to "none",
            )
        }
        val resolvedKey = summary.lookupKey.takeIf { it.isNotBlank() } ?: selectedKey
        return linkedMapOf(
            "key" to resolvedKey,
            "hasOffer" to buyerHasOffer(summary, storeWords),
            "offerType" to offerTypeOf(summary, storeWords),
        )
    }

    /**
     * Evaluates `<TimelineItem drawnFor="...">` against the screen's currently selected package.
     * Unlike `<Container drawnFor>` inside a `<Package>`, a missing/null selected package hides
     * both `offer` and `noOffer` items.
     */
    fun isTimelineItemVisible(
        drawnFor: String?,
        selectedPackage: ScreenPackageSummary?,
        storeWords: StoreWords,
    ): Boolean {
        if (drawnFor.isNullOrEmpty()) return true
        if (selectedPackage == null) return false
        val hasOffer = buyerHasOffer(selectedPackage, storeWords)
        return when (drawnFor) {
            "offer" -> hasOffer
            "noOffer" -> !hasOffer
            else -> false
        }
    }

    fun resolveVariable(
        summary: ScreenPackageSummary?,
        name: String,
        storeWords: StoreWords,
        today: LocalDate = LocalDate.now(),
    ): String? {
        if (summary == null) return null
        return when (name) {
            "name" -> summary.displayName.takeIf { it.isNotEmpty() }
            "price" -> summary.priceString.takeIf { it.isNotEmpty() }
            "currencyCode" -> summary.currencyCode.takeIf { it.isNotEmpty() }
            "currencySymbol" -> summary.currencySymbol.takeIf { it.isNotEmpty() }
            "pricePerDay" -> summary.pricePerDayString?.takeIf { it.isNotEmpty() }
            "pricePerWeek" -> summary.pricePerWeekString?.takeIf { it.isNotEmpty() }
            "pricePerMonth" -> summary.pricePerMonthString?.takeIf { it.isNotEmpty() }
            "pricePerYear" -> summary.pricePerYearString?.takeIf { it.isNotEmpty() }
            "period" -> formatSubscriptionPeriod(summary, storeWords)
            "pricePerPeriod" -> {
                val price = summary.priceString.takeIf { it.isNotEmpty() } ?: return null
                val barePeriod = formatSubscriptionPeriod(summary, storeWords) ?: return null
                TextTemplateResolver.formatPricePerPeriod(price, barePeriod, storeWords)
            }
            "offerPrice" -> offerPriceOf(summary, storeWords)
            "offerPeriod" -> {
                if (!summary.hasIntroOffer) return null
                val unit = normalizeUnit(summary.introFreeTrialUnit) ?: return null
                val count = summary.introFreeTrialCount?.takeIf { it > 0 } ?: return null
                TextTemplateResolver.formatPeriod(unit, count = count, storeWords = storeWords)
            }
            "offerDays" -> {
                if (!summary.hasIntroOffer) return null
                val unit = normalizeUnit(summary.introFreeTrialUnit) ?: return null
                val count = summary.introFreeTrialCount?.takeIf { it > 0 } ?: return null
                TextTemplateResolver.formatCount(offerDaysOf(unit, count), storeWords)
            }
            "offerEndDate" -> {
                if (!summary.hasIntroOffer) return null
                val unit = normalizeUnit(summary.introFreeTrialUnit) ?: return null
                val count = summary.introFreeTrialCount?.takeIf { it > 0 } ?: return null
                formatOfferEndDate(today, unit, count, storeWords)
            }
            "offerReminderDay" -> {
                if (!buyerHasOffer(summary, storeWords)) return null
                val unit = normalizeUnit(summary.introFreeTrialUnit) ?: return null
                val count = summary.introFreeTrialCount?.takeIf { it > 0 } ?: return null
                val reminderDays = offerReminderDaysOf(unit, count) ?: return null
                TextTemplateResolver.formatCount(reminderDays, storeWords)
            }
            "offerReminderDate" -> {
                if (!buyerHasOffer(summary, storeWords)) return null
                val unit = normalizeUnit(summary.introFreeTrialUnit) ?: return null
                val count = summary.introFreeTrialCount?.takeIf { it > 0 } ?: return null
                formatOfferReminderDate(today, unit, count, storeWords)
            }
            "secondOfferPrice" -> {
                if (!summary.hasIntroOffer) return null
                formatOfferPrice(
                    rawPrice = summary.secondOfferPriceString,
                    cyclePeriodUnit = summary.secondOfferCyclePeriodUnit,
                    cyclePeriodCount = summary.secondOfferCyclePeriodCount,
                    billingCycleCount = summary.secondOfferBillingCycleCount,
                    storeWords = storeWords,
                )
            }
            "secondOfferPeriod" -> {
                if (!summary.hasIntroOffer) return null
                val unit = normalizeUnit(summary.secondOfferPeriodUnit) ?: return null
                val count = summary.secondOfferPeriodCount?.takeIf { it > 0 } ?: return null
                TextTemplateResolver.formatPeriod(unit, count = count, storeWords = storeWords)
            }
            "discount" -> {
                val percent = summary.savingsPercent?.takeIf { it >= 1 } ?: return null
                TextTemplateResolver.formatPercent(percent.toString(), storeWords)
            }
            "comparePrice" -> summary.comparePriceString?.takeIf { it.isNotEmpty() }
            else -> null
        }
    }

    internal fun offerDaysOf(unit: String, count: Int): Int = when (unit) {
        "day" -> count
        "week" -> count * 7
        "month" -> count * 30
        "year" -> count * 365
        else -> count
    }

    internal fun offerEndOf(start: LocalDate, unit: String, count: Int): LocalDate = when (unit) {
        "day" -> start.plusDays(count.toLong())
        "week" -> start.plusWeeks(count.toLong())
        "month" -> start.plusMonths(count.toLong())
        "year" -> start.plusYears(count.toLong())
        else -> start
    }

    internal fun offerReminderDaysOf(unit: String, count: Int): Int? {
        if (count <= 0) return null
        val normalized = normalizeUnit(unit) ?: return null
        val days = offerDaysOf(normalized, count)
        if (days < 2) return null
        return if (days >= 3) days - 2 else 1
    }

    internal fun offerReminderOf(start: LocalDate, unit: String, count: Int): LocalDate? {
        val offsetDays = offerReminderDaysOf(unit, count) ?: return null
        return offerEndOf(start, "day", offsetDays)
    }

    internal fun formatOfferEndDate(
        start: LocalDate,
        unit: String,
        count: Int,
        storeWords: StoreWords,
    ): String? = formatCalendarDate(offerEndOf(start, unit, count), storeWords)

    internal fun formatOfferReminderDate(
        start: LocalDate,
        unit: String,
        count: Int,
        storeWords: StoreWords,
    ): String? {
        val reminder = offerReminderOf(start, unit, count) ?: return null
        return formatCalendarDate(reminder, storeWords)
    }

    private fun formatCalendarDate(date: LocalDate, storeWords: StoreWords): String? {
        val pattern = storeWords.date.getOrNull(date.monthValue - 1)?.takeIf { it.isNotEmpty() }
            ?: return null
        val formattedDay = TextTemplateResolver.formatCount(date.dayOfMonth, storeWords)
        return pattern.replace("{day}", formattedDay)
    }

    private fun hasUnicodeDecimalDigit(text: String): Boolean {
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            if (Character.getType(cp) == Character.DECIMAL_DIGIT_NUMBER.toInt()) return true
            i += Character.charCount(cp)
        }
        return false
    }

    private fun offerPriceOf(
        summary: ScreenPackageSummary,
        storeWords: StoreWords,
    ): String? {
        if (!summary.hasIntroOffer) return null
        val explicit = formatOfferPrice(
            rawPrice = summary.offerPriceString,
            cyclePeriodUnit = summary.offerCyclePeriodUnit,
            cyclePeriodCount = summary.offerCyclePeriodCount,
            billingCycleCount = summary.offerBillingCycleCount,
            storeWords = storeWords,
        )
        if (explicit != null) return explicit
        if (summary.isTrial || (normalizeUnit(summary.introFreeTrialUnit) != null && (summary.introFreeTrialCount ?: 0) > 0)) {
            return storeWords.free.takeIf { it.isNotEmpty() }
        }
        return null
    }

    private fun formatOfferPrice(
        rawPrice: String?,
        cyclePeriodUnit: String?,
        cyclePeriodCount: Int?,
        billingCycleCount: Int?,
        storeWords: StoreWords,
    ): String? {
        val price = rawPrice?.takeIf { it.isNotEmpty() } ?: return null
        if ((billingCycleCount ?: 0) > 1) {
            val barePeriod = formatBarePeriod(cyclePeriodUnit, cyclePeriodCount, storeWords)
            if (barePeriod != null) {
                return TextTemplateResolver.formatPricePerPeriod(price, barePeriod, storeWords)
            }
        }
        return price
    }

    private fun formatBarePeriod(
        unit: String?,
        count: Int?,
        storeWords: StoreWords,
    ): String? {
        val normalizedUnit = normalizeUnit(unit) ?: return null
        val normalizedCount = count?.takeIf { it > 0 } ?: 1
        // Bare period omits count when 1 (e.g. "year", "yıl", "6 ay").
        return TextTemplateResolver.formatPeriod(
            unit = normalizedUnit,
            count = if (normalizedCount == 1) null else normalizedCount,
            storeWords = storeWords,
        )
    }

    private fun formatSubscriptionPeriod(
        summary: ScreenPackageSummary,
        storeWords: StoreWords,
    ): String? = formatBarePeriod(summary.periodUnit, summary.periodCount, storeWords)

    private fun normalizeUnit(raw: String?): String? =
        raw?.lowercase()?.takeIf { it in supportedUnits }
}
