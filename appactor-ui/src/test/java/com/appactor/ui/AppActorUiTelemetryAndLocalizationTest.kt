package com.appactor.ui

import com.appactor.android.models.AppActorRecurrenceMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AppActorUiTelemetryAndLocalizationTest {

    @Test
    fun `telemetry flush controller flushes only on offline to online recovery and backgrounding`() {
        val flushes = mutableListOf<Boolean>()
        var inForeground = false
        val controller = ScreenTelemetryFlushController(
            context = null,
            flushHandler = { bypassBackoff -> flushes += bypassBackoff },
            isAppInForeground = { inForeground },
        )

        // Initial online callback must not flush.
        controller.onNetworkStateChanged(isOnline = true)
        assertTrue(flushes.isEmpty())

        // Duplicate online callback must not flush.
        controller.onNetworkStateChanged(isOnline = true)
        assertTrue(flushes.isEmpty())

        // Offline transition arms recovery without flushing.
        controller.onNetworkStateChanged(isOnline = false)
        assertTrue(flushes.isEmpty())

        // Offline -> online transition flushes bypassing backoff.
        controller.onNetworkStateChanged(isOnline = true)
        assertEquals(listOf(true), flushes)

        // Remaining online does not flush again.
        controller.onNetworkStateChanged(isOnline = true)
        assertEquals(listOf(true), flushes)

        // Still-visible activity or configuration change does not flush.
        controller.onActivityStarted(activityId = 1)
        controller.onActivityStarted(activityId = 2)
        controller.onActivityStopped(activityId = 2, isChangingConfigurations = false)
        controller.onActivityStopped(activityId = 1, isChangingConfigurations = true)
        assertEquals(listOf(true), flushes)

        // Lazy start: modal closing back to an already-started foreground host must not flush.
        inForeground = true
        controller.onActivityStarted(activityId = 3)
        controller.onActivityStopped(activityId = 3, isChangingConfigurations = false)
        assertEquals(listOf(true), flushes)

        // Lazy start: already-started host moving to background flushes bypassing backoff.
        inForeground = false
        controller.onActivityStopped(activityId = 99, isChangingConfigurations = false)
        assertEquals(listOf(true, true), flushes)

        // Closed controller ignores subsequent callbacks.
        controller.close()
        controller.onNetworkStateChanged(isOnline = false)
        controller.onNetworkStateChanged(isOnline = true)
        controller.onActivityStopped(activityId = 99, isChangingConfigurations = false)
        assertEquals(listOf(true, true), flushes)
    }

    @Test
    fun `header nav glyph mirrors in rtl and labels localize`() {
        assertEquals("←", headerNavGlyph(isSheet = false, isRtl = false))
        assertEquals("→", headerNavGlyph(isSheet = false, isRtl = true))
        assertEquals("✕", headerNavGlyph(isSheet = true, isRtl = false))
        assertEquals("✕", headerNavGlyph(isSheet = true, isRtl = true))

        assertEquals("Back", headerNavAccessibilityLabel(isSheet = false, language = "en-US"))
        assertEquals("Close", headerNavAccessibilityLabel(isSheet = true, language = "en-US"))
        assertEquals("Geri", headerNavAccessibilityLabel(isSheet = false, language = "tr-TR"))
        assertEquals("Kapat", headerNavAccessibilityLabel(isSheet = true, language = "tr-TR"))
        assertEquals("رجوع", headerNavAccessibilityLabel(isSheet = false, language = "ar-SA"))
        assertEquals("關閉", headerNavAccessibilityLabel(isSheet = true, language = "zh-TW"))
    }

    @Test
    fun `TalkBack states follow the flow language including legacy aliases and script overrides`() {
        assertEquals("Yükleniyor", ScreenLocalizedStrings.tableFor("tr-TR").loading)
        assertEquals("zh-Hans", ScreenLocalizedStrings.normalizeLanguage("zh-Hans-TW"))
        assertEquals("zh-Hant", ScreenLocalizedStrings.normalizeLanguage("zh-Hant-CN"))
        assertEquals("no", ScreenLocalizedStrings.normalizeLanguage("nb-NO"))
        assertEquals("id", ScreenLocalizedStrings.normalizeLanguage("in-ID"))
        assertEquals("he", ScreenLocalizedStrings.normalizeLanguage("iw-IL"))
        val en = ScreenLocalizedStrings.tableFor("en")
        for (tag in listOf("he", "ur", "uk", "id", "vi", "th", "cs", "ro", "el", "da", "fi", "no", "hu", "ms")) {
            val table = ScreenLocalizedStrings.tableFor(tag)
            assertNotEquals(tag, en.loading, table.loading)
            assertNotEquals(tag, en.completeRequiredInputs, table.completeRequiredInputs)
            assertNotEquals(tag, en.waitForTransaction, table.waitForTransaction)
            assertNotEquals(tag, en.expanded, table.expanded)
            assertNotEquals(tag, en.collapsed, table.collapsed)
            assertNotEquals(tag, en.fieldRequired, table.fieldRequired)
        }
    }

    @Test
    fun `validation and checkout strings localize across bcp47 tags and fall back to english`() {
        assertEquals("tr", ScreenLocalizedStrings.normalizeLanguage("tr-TR"))
        assertEquals("de", ScreenLocalizedStrings.normalizeLanguage("de-DE"))
        assertEquals("ar", ScreenLocalizedStrings.normalizeLanguage("ar-SA"))
        assertEquals("zh-Hant", ScreenLocalizedStrings.normalizeLanguage("zh-TW"))
        assertEquals("zh-Hans", ScreenLocalizedStrings.normalizeLanguage("zh-CN"))
        assertEquals("en", ScreenLocalizedStrings.normalizeLanguage("xx-YY"))

        val emailChecks = TextFieldChecks(inputType = "email", required = true)
        val rangeChecks = TextFieldChecks(inputType = "number", min = 1.0, max = 10.0)
        val enRequired = ScreenInputMath.fieldErrorMessage(emailChecks, TextFieldProblem.EMPTY)
        assertEquals("This field is required", enRequired)
        assertEquals("Select at least 2 options", ScreenInputMath.choiceErrorMessage(2))

        for (tag in listOf("tr-TR", "de-DE", "ar-SA", "zh-TW")) {
            val localizedRequired = ScreenInputMath.fieldErrorMessage(emailChecks, TextFieldProblem.EMPTY, tag)
            assertNotEquals("Expected localized required text for $tag", enRequired, localizedRequired)
            assertTrue(localizedRequired.isNotBlank())

            val localizedRange = ScreenInputMath.fieldErrorMessage(rangeChecks, TextFieldProblem.INVALID, tag)
            assertTrue("Expected numeric bounds in $tag: $localizedRange", localizedRange.contains("1") && localizedRange.contains("10"))

            val localizedChoice = ScreenInputMath.choiceErrorMessage(3, tag)
            assertTrue("Expected count in $tag: $localizedChoice", localizedChoice.contains("3"))

            assertNotEquals("Confirm Updated Price", ScreenLocalizedStrings.priceConfirmTitle(tag))
            assertNotEquals("Confirm & Continue", ScreenLocalizedStrings.priceConfirmContinue(tag))
            assertNotEquals("Cancel", ScreenLocalizedStrings.priceConfirmCancel(tag))
        }

        assertEquals(
            "This field is required",
            ScreenInputMath.fieldErrorMessage(emailChecks, TextFieldProblem.EMPTY, "xx-YY"),
        )

        val phase = ScreenPricingPhaseSummary(
            billingPeriod = "P1M",
            formattedPrice = "₺49,99",
            priceAmountMicros = 49_990_000L,
            currencyCode = "TRY",
            recurrenceMode = AppActorRecurrenceMode.InfiniteRecurring.name,
        )
        assertTrue(phase.formatPhaseSummary("en").contains("1 month recurring"))
        val turkishPhase = phase.formatPhaseSummary("tr-TR")
        assertTrue(turkishPhase.contains("1 ay yinelenen"))
        assertFalse(turkishPhase.contains("month"))

        val turkishTerms = ScreenPackageTerms(
            lookupKey = "annual",
            formattedPrice = "₺499,99",
            currencyCode = "TRY",
            pricingPhases = listOf(
                ScreenPricingPhaseSummary(
                    billingPeriod = "P7D",
                    formattedPrice = "₺0,00",
                    priceAmountMicros = 0L,
                    currencyCode = "TRY",
                    billingCycleCount = 1,
                ),
                ScreenPricingPhaseSummary(
                    billingPeriod = "P1M",
                    formattedPrice = "₺49,99",
                    priceAmountMicros = 49_990_000L,
                    currencyCode = "TRY",
                    recurrenceMode = AppActorRecurrenceMode.InfiniteRecurring.name,
                ),
            ),
        ).formatTermsSummary("tr-TR")
        assertEquals("Ücretsiz deneme 7 gün boyunca × 1 dönem → ₺49,99 (TRY) / 1 ay yinelenen", turkishTerms)
        assertFalse(turkishTerms.contains("freeTrial"))
        assertFalse(turkishTerms.contains("month"))

        val turkishFallbackTerms = ScreenPackageTerms(
            lookupKey = "monthly",
            formattedPrice = "₺49,99",
            currencyCode = "TRY",
            trialSummary = "7 day free trial",
            introSummary = "₺19,99 for 1 month × 3 cycles",
        ).formatTermsSummary("tr-TR")
        assertEquals("₺49,99 (TRY) · Ücretsiz deneme 7 gün boyunca · ₺19,99 1 ay boyunca × 3 dönem", turkishFallbackTerms)
    }

    @Test
    fun `wheel picker scroll target centers selected row within clamped bounds`() {
        assertEquals(0, wheelPickerScrollTarget(offsetY = 0, itemHeight = 40, viewportHeight = 160, maxScroll = 400))
        assertEquals(140, wheelPickerScrollTarget(offsetY = 200, itemHeight = 40, viewportHeight = 160, maxScroll = 400))
        assertEquals(400, wheelPickerScrollTarget(offsetY = 520, itemHeight = 40, viewportHeight = 160, maxScroll = 400))
        assertEquals(0, wheelPickerScrollTarget(offsetY = 120, itemHeight = 40, viewportHeight = 160, maxScroll = 0))
    }
}
