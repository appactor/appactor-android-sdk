package com.appactor.ui

import android.os.Looper
import android.view.View
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.BiasAbsoluteAlignment
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import com.appactor.screens.ConditionEvaluator
import com.appactor.screens.ConditionTruthValue
import com.appactor.screens.NavigationAction
import com.appactor.screens.ResolvedFlowDecoder
import com.appactor.screens.RouteEvaluator
import com.appactor.screens.RouteTarget
import com.appactor.screens.ScreenNode
import com.appactor.screens.ScreenTextDirection
import com.appactor.screens.StoreWordForms
import com.appactor.screens.StoreWords
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AppActorUiCapabilitiesParityTest {

    @After
    fun tearDown() {
        Snapshot.sendApplyNotifications()
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(32, TimeUnit.MILLISECONDS)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    private val enWords = StoreWords(
        plural = "one",
        digits = "0123456789",
        day = StoreWordForms(bare = "day", one = "{count} day", other = "{count} days"),
        week = StoreWordForms(bare = "week", one = "{count} week", other = "{count} weeks"),
        month = StoreWordForms(bare = "month", one = "{count} month", other = "{count} months"),
        year = StoreWordForms(bare = "year", one = "{count} year", other = "{count} years"),
        date = listOf(
            "January {day}", "February {day}", "March {day}", "April {day}", "May {day}", "June {day}",
            "July {day}", "August {day}", "September {day}", "October {day}", "November {day}", "December {day}",
        ),
        free = "free",
        percent = "{value}%",
        pricePerPeriod = "{price} / {period}",
    )

    @Test
    fun `package scope binds explicit null key when unselected and re-evaluates Match and Route live`() {
        val trialPkg = ScreenPackageSummary(
            lookupKey = "annual",
            displayName = "Annual",
            priceString = "$39.99",
            periodUnit = "year",
            periodCount = 1,
            introFreeTrialUnit = "day",
            introFreeTrialCount = 7,
            isTrial = true,
            offerType = "freeTrial",
        )
        val promoPkg = ScreenPackageSummary(
            lookupKey = "seasonal",
            displayName = "Seasonal",
            priceString = "$19.99",
            periodUnit = "month",
            periodCount = 3,
            introFreeTrialUnit = "month",
            introFreeTrialCount = 1,
            offerPriceString = "$4.99",
            isTrial = false,
            offerType = "introDiscount",
        )
        val plainPkg = ScreenPackageSummary(
            lookupKey = "monthly",
            displayName = "Monthly",
            priceString = "$9.99",
            periodUnit = "month",
            periodCount = 1,
            isTrial = false,
            hasIntroOffer = false,
            offerType = "none",
        )

        val flow = ResolvedFlowDecoder.decode(
            """
            {
              "type": "Flow",
              "schemaVersion": "1.0",
              "compilerDigest": "pkg-scope",
              "minSdkVersion": "0.0.1",
              "id": "pkg_flow",
              "language": "en-US",
              "direction": "ltr",
              "entry": "paywall",
              "screens": [
                {
                  "type": "Screen",
                  "id": "paywall",
                  "body": {
                    "type": "ScreenBody",
                    "child": {
                      "type": "Column",
                      "children": [
                        {
                          "type": "Match",
                          "cases": [
                            {
                              "when": "package.key == null",
                              "child": { "type": "Text", "testTag": "match_label", "text": [{ "type": "literal", "value": "No Plan" }] }
                            },
                            {
                              "when": "package.offerType == 'freeTrial' && package.hasOffer",
                              "child": { "type": "Text", "testTag": "match_label", "text": [{ "type": "literal", "value": "Trial CTA" }] }
                            },
                            {
                              "when": "package.offerType == 'introDiscount'",
                              "child": { "type": "Text", "testTag": "match_label", "text": [{ "type": "literal", "value": "Promo CTA" }] }
                            }
                          ],
                          "default": { "type": "Text", "testTag": "match_label", "text": [{ "type": "literal", "value": "Standard CTA" }] }
                        }
                      ]
                    }
                  }
                },
                { "type": "Screen", "id": "trial_dest" },
                { "type": "Screen", "id": "promo_dest" },
                { "type": "Screen", "id": "plain_dest" }
              ]
            }
            """.trimIndent(),
        )

        // No package selected -> package.key is explicitly null (never unknown).
        val session = ScreenPresentationSession.local(
            flow = flow,
            packages = mapOf("annual" to trialPkg, "seasonal" to promoPkg, "monthly" to plainPkg),
        )
        val noSelectionCtx = session.conditionContext()
        assertEquals(ConditionTruthValue.TRUE, ConditionEvaluator.evaluateCondition("package.key == null", noSelectionCtx).value)
        assertEquals(ConditionTruthValue.TRUE, ConditionEvaluator.evaluateCondition("package.key != 'annual'", noSelectionCtx).value)
        assertEquals(ConditionTruthValue.TRUE, ConditionEvaluator.evaluateCondition("!package.hasOffer", noSelectionCtx).value)
        assertEquals(ConditionTruthValue.TRUE, ConditionEvaluator.evaluateCondition("package.offerType == 'none'", noSelectionCtx).value)

        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            controller.get().setContent {
                FlowView(session = session, isDarkOverride = false, directionOverride = ScreenTextDirection.LTR)
            }
            measureAndLayout(controller)
            assertEquals("No Plan", textOfTag(controller, "match_label"))

            // Switching selected package updates Match and Route live.
            val navAction = Json.parseToJsonElement(
                """
                {
                  "type": "navigate",
                  "screen": "plain_dest",
                  "routes": [
                    { "when": [{ "kind": "expr", "when": "package.offerType == 'freeTrial'" }], "screen": "trial_dest" },
                    { "when": [{ "kind": "expr", "when": "package.offerType == 'introDiscount'" }], "screen": "promo_dest" }
                  ]
                }
                """.trimIndent(),
            ).jsonObject

            session.selectPackage("annual")
            measureAndLayout(controller)
            assertEquals("Trial CTA", textOfTag(controller, "match_label"))
            assertEquals(RouteTarget.Screen("trial_dest"), RouteEvaluator.routeTarget(navAction, session.stateStore, session.conditionContext()))

            session.selectPackage("seasonal")
            measureAndLayout(controller)
            assertEquals("Promo CTA", textOfTag(controller, "match_label"))
            assertEquals(RouteTarget.Screen("promo_dest"), RouteEvaluator.routeTarget(navAction, session.stateStore, session.conditionContext()))

            session.selectPackage("monthly")
            measureAndLayout(controller)
            assertEquals("Standard CTA", textOfTag(controller, "match_label"))
            assertEquals(RouteTarget.Screen("plain_dest"), RouteEvaluator.routeTarget(navAction, session.stateStore, session.conditionContext()))
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun `offerReminderDay and offerReminderDate follow exact formula calendar rollover and fallback`() {
        assertEquals(12, PackageVariableResolver.offerReminderDaysOf("day", 14))
        assertEquals(5, PackageVariableResolver.offerReminderDaysOf("day", 7))
        assertEquals(5, PackageVariableResolver.offerReminderDaysOf("week", 1))
        assertEquals(1, PackageVariableResolver.offerReminderDaysOf("day", 3))
        assertEquals(1, PackageVariableResolver.offerReminderDaysOf("day", 2))
        assertNull(PackageVariableResolver.offerReminderDaysOf("day", 1))
        assertNull(PackageVariableResolver.offerReminderDaysOf("day", 0))

        val dec30 = LocalDate.of(2026, 12, 30)
        val weekTrial = ScreenPackageSummary(
            lookupKey = "annual",
            priceString = "$49.99",
            introFreeTrialUnit = "day",
            introFreeTrialCount = 7,
            isTrial = true,
        )
        val oneDayTrial = ScreenPackageSummary(
            lookupKey = "short",
            priceString = "$9.99",
            introFreeTrialUnit = "day",
            introFreeTrialCount = 1,
            isTrial = true,
        )
        val noOffer = ScreenPackageSummary(
            lookupKey = "plain",
            priceString = "$9.99",
            isTrial = false,
            hasIntroOffer = false,
        )

        // Dec 30 + 5 days -> January 4; reminder day -> "5".
        assertEquals("5", PackageVariableResolver.resolveVariable(weekTrial, "offerReminderDay", enWords, today = dec30))
        assertEquals("January 4", PackageVariableResolver.resolveVariable(weekTrial, "offerReminderDate", enWords, today = dec30))

        // Localized Arabic-Indic digits match {offerDays}.
        val arWords = enWords.copy(
            digits = "٠١٢٣٤٥٦٧٨٩",
            date = List(12) { "{day} M${it + 1}" },
        )
        assertEquals("٥", PackageVariableResolver.resolveVariable(weekTrial, "offerReminderDay", arWords, today = dec30))
        assertEquals("٤ M1", PackageVariableResolver.resolveVariable(weekTrial, "offerReminderDate", arWords, today = dec30))

        // 1-day trial and no-offer return null -> fallbackText triggers cleanly.
        assertNull(PackageVariableResolver.resolveVariable(oneDayTrial, "offerReminderDay", enWords, today = dec30))
        assertNull(PackageVariableResolver.resolveVariable(oneDayTrial, "offerReminderDate", enWords, today = dec30))
        assertNull(PackageVariableResolver.resolveVariable(noOffer, "offerReminderDay", enWords, today = dec30))
        assertNull(PackageVariableResolver.resolveVariable(noOffer, "offerReminderDate", enWords, today = dec30))

        val reminderTextNode = ScreenNode(
            type = "Text",
            properties = Json.parseToJsonElement(
                """
                {
                  "text": [
                    { "type": "literal", "value": "Day " },
                    { "type": "variable", "name": "offerReminderDay", "package": null },
                    { "type": "literal", "value": " (" },
                    { "type": "variable", "name": "offerReminderDate", "package": null },
                    { "type": "literal", "value": ")" }
                  ],
                  "fallbackText": [{ "type": "literal", "value": "Cancel anytime" }]
                }
                """.trimIndent(),
            ).jsonObject,
        )
        val packages = mapOf("annual" to weekTrial, "short" to oneDayTrial, "plain" to noOffer)
        val drawnTrial = TextSegmentResolver.resolveDrawnText(reminderTextNode, enWords, packages, "annual", { null }, today = dec30)!!
        assertFalse(drawnTrial.usedFallback)
        assertEquals("Day 5 (January 4)", drawnTrial.value)

        val drawnShort = TextSegmentResolver.resolveDrawnText(reminderTextNode, enWords, packages, "short", { null }, today = dec30)!!
        assertTrue(drawnShort.usedFallback)
        assertEquals("Cancel anytime", drawnShort.value)
    }

    @Test
    fun `ChoiceGroup stateVar, answer scope with includes, drawn defaults, and localized answer or state text work end to end`() {
        val flow = ResolvedFlowDecoder.decode(
            """
            {
              "type": "Flow",
              "schemaVersion": "1.0",
              "compilerDigest": "onboarding",
              "minSdkVersion": "0.0.1",
              "id": "onboarding",
              "language": "en-US",
              "direction": "ltr",
              "state": [
                { "name": "goal_var", "type": "string", "default": "" },
                { "name": "tier_label", "type": "string", "default": "Starter" }
              ],
              "entry": "step1",
              "screens": [
                {
                  "type": "Screen",
                  "id": "step1",
                  "body": {
                    "type": "ScreenBody",
                    "child": {
                      "type": "Column",
                      "children": [
                        {
                          "type": "ChoiceGroup",
                          "name": "goal",
                          "select": "one",
                          "stateVar": "goal_var",
                          "default": ["cardio"],
                          "children": [
                            { "type": "Choice", "value": "strength", "label": "Build Strength", "child": { "type": "Text", "testTag": "opt_strength", "text": [{ "type": "literal", "value": "Build Strength" }] } },
                            { "type": "Choice", "value": "cardio", "label": "Run Faster", "child": { "type": "Text", "testTag": "opt_cardio", "text": [{ "type": "literal", "value": "Run Faster" }] } }
                          ]
                        },
                        {
                          "type": "ChoiceGroup",
                          "name": "days",
                          "select": "many",
                          "children": [
                            { "type": "Choice", "value": "mon", "label": "Monday", "child": { "type": "Text", "text": [{ "type": "literal", "value": "Monday" }] } },
                            { "type": "Choice", "value": "wed", "label": "Wednesday", "child": { "type": "Text", "text": [{ "type": "literal", "value": "Wednesday" }] } },
                            { "type": "Choice", "value": "fri", "label": "Friday", "child": { "type": "Text", "text": [{ "type": "literal", "value": "Friday" }] } }
                          ]
                        },
                        {
                          "type": "Picker",
                          "name": "level",
                          "defaultValue": "mid",
                          "options": [
                            { "value": "beg", "label": "Beginner" },
                            { "value": "mid", "label": "Intermediate" }
                          ]
                        },
                        { "type": "Switch", "name": "pro_mode", "defaultValue": true },
                        { "type": "Switch", "name": "locked_sw", "defaultValue": true, "enabled": false },
                        { "type": "Slider", "name": "minutes", "min": 5, "max": 60, "step": 5, "defaultValue": 23 },
                        {
                          "type": "Match",
                          "cases": [
                            {
                              "when": "answer.pro_mode == true && answer.minutes == 25 && !(answer.days includes 'sun')",
                              "child": { "type": "Text", "testTag": "defaults_match", "text": [{ "type": "literal", "value": "Defaults Seeded" }] }
                            }
                          ],
                          "default": { "type": "Text", "testTag": "defaults_match", "text": [{ "type": "literal", "value": "Fallback" }] }
                        },
                        {
                          "type": "Text",
                          "testTag": "summary_text",
                          "text": [
                            { "type": "answer", "name": "goal" },
                            { "type": "literal", "value": " · " },
                            { "type": "answer", "name": "days" },
                            { "type": "literal", "value": " · " },
                            { "type": "answer", "name": "level" },
                            { "type": "literal", "value": " · " },
                            { "type": "answer", "name": "minutes" },
                            { "type": "literal", "value": " · " },
                            { "type": "state", "name": "tier_label" }
                          ],
                          "fallbackText": [{ "type": "literal", "value": "Pick your days" }]
                        },
                        {
                          "type": "RichText",
                          "testTag": "rich_summary",
                          "spans": [
                            { "text": [{ "type": "literal", "value": "Plan: " }] },
                            { "text": [{ "type": "answer", "name": "goal" }] },
                            { "text": [{ "type": "answer", "name": "unanswered_q" }] },
                            { "text": [{ "type": "literal", "value": " (" }, { "type": "state", "name": "goal_var" }, { "type": "literal", "value": ")" }] }
                          ]
                        }
                      ]
                    }
                  }
                },
                { "type": "Screen", "id": "step2" }
              ]
            }
            """.trimIndent(),
        )

        val session = ScreenPresentationSession.local(flow)
        // Initial draw syncs ChoiceGroup default into stateVar without prematurely persisting choice answer.
        assertEquals("cardio", session.stateStore.getVar("goal_var"))
        assertNull(session.stateStore.getChoiceAnswer("goal"))

        // Drawn Switch (true), snapped Slider (23 -> 25), Picker ("mid"), ChoiceGroup ("cardio") are seeded in answer scope.
        val ctx = session.conditionContext()
        assertEquals(true, ctx.answer?.get("pro_mode"))
        assertEquals(25.0, ctx.answer?.get("minutes"))
        assertEquals("mid", ctx.answer?.get("level"))
        assertEquals("cardio", ctx.answer?.get("goal"))
        assertEquals(ConditionTruthValue.FALSE, ConditionEvaluator.evaluateCondition("answer.days includes 'mon'", ctx).value)
        assertEquals(ConditionTruthValue.TRUE, ConditionEvaluator.evaluateCondition("!(answer.days includes 'sun')", ctx).value)

        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            controller.get().setContent {
                FlowView(session = session, isDarkOverride = false, directionOverride = ScreenTextDirection.LTR)
            }
            measureAndLayout(controller)
            // Initial render: defaults Match passes; summary_text falls back because `days` is empty; RichText skips unanswered span.
            assertEquals("Defaults Seeded", textOfTag(controller, "defaults_match"))
            assertEquals("Pick your days", textOfTag(controller, "summary_text"))
            assertEquals("Plan: Run Faster (cardio)", textOfTag(controller, "rich_summary"))

            // Tapping choice syncs stateVar + answer + RichText.
            session.setChoiceSelection("goal", listOf("strength"))
            assertEquals("strength", session.stateStore.getVar("goal_var"))

            // Selecting multi-select choices in reverse order preserves DECLARATION order (Monday, Wednesday, Friday).
            session.setChoiceSelection("days", listOf("fri", "mon"))
            assertEquals(ConditionTruthValue.TRUE, ConditionEvaluator.evaluateCondition("answer.days includes 'mon'", session.conditionContext()).value)
            assertEquals(ConditionTruthValue.FALSE, ConditionEvaluator.evaluateCondition("answer.days includes 'wed'", session.conditionContext()).value)

            measureAndLayout(controller)
            assertEquals("Build Strength · Monday and Friday · Intermediate · 25 · Starter", textOfTag(controller, "summary_text"))
            assertEquals("Plan: Build Strength (strength)", textOfTag(controller, "rich_summary"))
        } finally {
            controller.pause().stop().destroy()
        }

        // 3 items in English and Turkish use locale-aware ListFormatter.
        val daysMeta = session.answerCatalog["days"]
        assertEquals("Monday, Wednesday, and Friday", ScreenInputMath.formatAnswerDisplay(listOf("fri", "mon", "wed"), daysMeta, "en-US"))
        val trMeta = AnswerCatalogEntry(
            kind = "choice",
            select = "many",
            stateVar = null,
            choices = listOf(
                AnswerOptionMeta("mon", "Pazartesi"),
                AnswerOptionMeta("wed", "Çarşamba"),
                AnswerOptionMeta("fri", "Cuma"),
            ),
        )
        assertEquals("Pazartesi, Çarşamba ve Cuma", ScreenInputMath.formatAnswerDisplay(listOf("fri", "mon", "wed"), trMeta, "tr"))

        // Single-item multi-select stays a list for `includes` even after navigating to step2!
        session.setChoiceSelection("days", listOf("mon"))
        session.applyNavigationAction(NavigationAction(type = "navigate", screen = "step2"))
        assertEquals(listOf("step1", "step2"), session.navigationState.stack)
        val step2Ctx = session.conditionContext()
        assertEquals(ConditionTruthValue.TRUE, ConditionEvaluator.evaluateCondition("answer.days includes 'mon'", step2Ctx).value)
        assertEquals(ConditionTruthValue.TRUE, ConditionEvaluator.evaluateCondition("answer.pro_mode == true && answer.minutes == 25", step2Ctx).value)
        // Disabled Switch default is NOT persisted across navigation.
        assertNull(session.stateStore.getBooleanAnswer("locked_sw"))

        // Valid initial state[stateVar] beats default on fresh session.
        val presetFlow = ResolvedFlowDecoder.decode(
            """
            {
              "type": "Flow",
              "schemaVersion": "1.0",
              "compilerDigest": "preset",
              "minSdkVersion": "0.0.1",
              "id": "preset",
              "language": "en-US",
              "direction": "ltr",
              "state": [{ "name": "goal_var", "type": "string", "default": "strength" }],
              "entry": "s1",
              "screens": [
                {
                  "type": "Screen",
                  "id": "s1",
                  "body": {
                    "type": "ScreenBody",
                    "child": {
                      "type": "ChoiceGroup",
                      "name": "goal",
                      "select": "one",
                      "stateVar": "goal_var",
                      "default": ["cardio"],
                      "children": [
                        { "type": "Choice", "value": "strength", "label": "Strength", "child": { "type": "Text", "text": [{ "type": "literal", "value": "Strength" }] } },
                        { "type": "Choice", "value": "cardio", "label": "Cardio", "child": { "type": "Text", "text": [{ "type": "literal", "value": "Cardio" }] } }
                      ]
                    }
                  }
                }
              ]
            }
            """.trimIndent(),
        )
        val presetSession = ScreenPresentationSession.local(presetFlow)
        assertNull(presetSession.stateStore.getChoiceAnswer("goal"))
        assertEquals("strength", presetSession.conditionContext().answer?.get("goal"))
        assertEquals("strength", presetSession.stateStore.getVar("goal_var"))
    }

    @Test
    fun `full-height Carousel stretches pager and Page while intrinsic Carousel stays compact`() {
        val fullHeightFlow = ResolvedFlowDecoder.decode(
            """
            {
              "type": "Flow",
              "schemaVersion": "1.0",
              "compilerDigest": "carousel",
              "minSdkVersion": "0.0.1",
              "id": "carousel",
              "language": "en-US",
              "direction": "ltr",
              "entry": "full",
              "screens": [
                {
                  "type": "Screen",
                  "id": "full",
                  "body": {
                    "type": "ScreenBody",
                    "safeArea": { "top": false, "bottom": false, "leading": false, "trailing": false },
                    "child": {
                      "type": "Column",
                      "crossAxisAlignment": "stretch",
                      "fillsHeight": true,
                      "fillsWidth": true,
                      "children": [
                        {
                          "type": "Carousel",
                          "testTag": "full_carousel",
                          "fillsHeight": true,
                          "fillsWidth": true,
                          "flex": 1,
                          "children": [
                            {
                              "type": "Page",
                              "testTag": "full_page_0",
                              "fillsHeight": true,
                              "fillsWidth": true,
                              "child": { "type": "Text", "text": [{ "type": "literal", "value": "Slide 1" }] }
                            },
                            {
                              "type": "Page",
                              "fillsHeight": true,
                              "fillsWidth": true,
                              "child": { "type": "Text", "text": [{ "type": "literal", "value": "Slide 2" }] }
                            }
                          ]
                        },
                        { "type": "Text", "text": [{ "type": "literal", "value": "Bottom Caption" }] }
                      ]
                    }
                  }
                },
                {
                  "type": "Screen",
                  "id": "intrinsic",
                  "body": {
                    "type": "ScreenBody",
                    "safeArea": { "top": false, "bottom": false, "leading": false, "trailing": false },
                    "child": {
                      "type": "Carousel",
                      "testTag": "intrinsic_carousel",
                      "fillsHeight": false,
                      "fillsWidth": true,
                      "children": [
                        { "type": "Page", "testTag": "intrinsic_page_0", "fillsHeight": false, "child": { "type": "Text", "text": [{ "type": "literal", "value": "Compact" }] } },
                        { "type": "Page", "fillsHeight": false, "child": { "type": "Text", "text": [{ "type": "literal", "value": "Second" }] } }
                      ]
                    }
                  }
                }
              ]
            }
            """.trimIndent(),
        )

        val fullSession = ScreenPresentationSession.local(fullHeightFlow, initialScreenId = "full")
        val fullCtrl = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            fullCtrl.get().setContent {
                FlowView(session = fullSession, isDarkOverride = false, directionOverride = ScreenTextDirection.LTR)
            }
            measureAndLayout(fullCtrl, heightPx = 1200)
            val fullPageNode = findSemanticsNodeByTag(fullCtrl, "full_page_0")!!
            assertTrue("Full-height page should stretch near viewport height, got ${fullPageNode.size.height}", fullPageNode.size.height > 800)
        } finally {
            fullCtrl.pause().stop().destroy()
        }

        val intrinsicSession = ScreenPresentationSession.local(fullHeightFlow, initialScreenId = "intrinsic")
        val intrinsicCtrl = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            intrinsicCtrl.get().setContent {
                FlowView(session = intrinsicSession, isDarkOverride = false, directionOverride = ScreenTextDirection.LTR)
            }
            measureAndLayout(intrinsicCtrl, heightPx = 1200)
            val intrinsicPageNode = findSemanticsNodeByTag(intrinsicCtrl, "intrinsic_page_0")!!
            assertTrue("Intrinsic page should stay compact, got ${intrinsicPageNode.size.height}", intrinsicPageNode.size.height < 300)
        } finally {
            intrinsicCtrl.pause().stop().destroy()
        }
    }

    @Test
    fun `customizable Accordion resolves optional typography colors iconSize openBackground openBorderColor and preserves defaults`() {
        val defaultNode = ScreenNode(
            type = "Accordion",
            properties = Json.parseToJsonElement("""{"title":"Default FAQ"}""").jsonObject,
        )
        val defaultLight = resolveAccordionStyle(defaultNode, isDark = false, expanded = false)
        assertEquals(17f, defaultLight.titleFontSize, 0f)
        assertEquals(FontWeight.SemiBold, defaultLight.titleFontWeight)
        assertEquals(FontFamily.Default, defaultLight.titleFontFamily)
        assertEquals(Color.Black, defaultLight.titleColor)
        assertEquals(Color(0x993C3C43), defaultLight.iconColor)
        assertEquals(14f, defaultLight.iconSizeDp, 0f)
        assertNull(defaultLight.effectiveBorderWidthDp)
        assertNull(defaultLight.effectiveBorderColor)

        // Open border color without base border defaults to 1.dp when expanded, none when collapsed.
        val openBorderOnly = ScreenNode(
            type = "Accordion",
            properties = Json.parseToJsonElement(
                """
                {
                  "title": "Styled FAQ",
                  "titleFontSize": 18,
                  "titleFontWeight": 700,
                  "titleFontFamily": "serif",
                  "titleColor": { "light": "#112233FF", "dark": "#AABBCCFF" },
                  "iconColor": { "light": "#445566FF", "dark": "#DDEEFF80" },
                  "iconSize": 20,
                  "openBackground": { "light": "#007AFF1A", "dark": "#0A84FF1A" },
                  "openBorderColor": { "light": "#007AFFFF", "dark": "#0A84FFFF" }
                }
                """.trimIndent(),
            ).jsonObject,
        )
        val collapsedLight = resolveAccordionStyle(openBorderOnly, isDark = false, expanded = false)
        assertEquals(18f, collapsedLight.titleFontSize, 0f)
        assertEquals(FontWeight.Bold, collapsedLight.titleFontWeight)
        assertEquals(FontFamily.Serif, collapsedLight.titleFontFamily)
        assertEquals(Color(0xFF112233), collapsedLight.titleColor)
        assertEquals(Color(0xFF445566), collapsedLight.iconColor)
        assertEquals(20f, collapsedLight.iconSizeDp, 0f)
        assertNull(collapsedLight.effectiveBorderWidthDp)
        assertNull(collapsedLight.effectiveBorderColor)
        assertFalse(collapsedLight.skipBaseBackgroundImage)

        val expandedLight = resolveAccordionStyle(openBorderOnly, isDark = false, expanded = true)
        assertEquals(1f, expandedLight.effectiveBorderWidthDp!!, 0f)
        assertEquals(Color(0xFF007AFF), expandedLight.effectiveBorderColor)
        assertTrue(expandedLight.skipBaseBackgroundImage)
        assertEquals(Color(0x1A007AFF), SurfaceParser.resolveBackgroundBrush(expandedLight.decoratedNode.properties["background"], false).first)

        val expandedDark = resolveAccordionStyle(openBorderOnly, isDark = true, expanded = true)
        assertEquals(Color(0xFFAABBCC), expandedDark.titleColor)
        assertEquals(Color(0xFF0A84FF), expandedDark.effectiveBorderColor)
        assertEquals(Color(0x1A0A84FF), SurfaceParser.resolveBackgroundBrush(expandedDark.decoratedNode.properties["background"], true).first)

        // When base border has width=2.5, openBorderColor preserves 2.5dp width.
        val withBaseBorder = ScreenNode(
            type = "Accordion",
            properties = Json.parseToJsonElement(
                """
                {
                  "title": "Bordered FAQ",
                  "border": { "width": 2.5, "color": { "light": "#CCCCCCFF", "dark": "#444444FF" } },
                  "openBorderColor": { "light": "#FF0000FF", "dark": "#00FF00FF" }
                }
                """.trimIndent(),
            ).jsonObject,
        )
        assertEquals(2.5f, resolveAccordionStyle(withBaseBorder, isDark = false, expanded = true).effectiveBorderWidthDp!!, 0f)
        assertEquals(Color(0xFFFF0000), resolveAccordionStyle(withBaseBorder, isDark = false, expanded = true).effectiveBorderColor)
        assertEquals(Color(0xFFCCCCCC), resolveAccordionStyle(withBaseBorder, isDark = false, expanded = false).effectiveBorderColor)
    }

    @Test
    fun `image focal point supports percentage coordinates without RTL flip and keeps 5 presets`() {
        // String presets keep exact existing Alignment (leading/trailing mirror in RTL).
        assertEquals(Alignment.Center, resolveImagePositionAlignment(null))
        assertEquals(Alignment.Center, resolveImagePositionAlignment(JsonPrimitive("center")))
        assertEquals(Alignment.TopCenter, resolveImagePositionAlignment(JsonPrimitive("top")))
        assertEquals(Alignment.BottomCenter, resolveImagePositionAlignment(JsonPrimitive("bottom")))
        assertEquals(Alignment.CenterStart, resolveImagePositionAlignment(JsonPrimitive("leading")))
        assertEquals(Alignment.CenterEnd, resolveImagePositionAlignment(JsonPrimitive("trailing")))

        val space = IntSize(100, 100)
        val child = IntSize(20, 20)
        // Leading mirrors in RTL (0 in LTR, 80 in RTL).
        assertEquals(IntOffset(0, 40), resolveImagePositionAlignment(JsonPrimitive("leading")).align(child, space, LayoutDirection.Ltr))
        assertEquals(IntOffset(80, 40), resolveImagePositionAlignment(JsonPrimitive("leading")).align(child, space, LayoutDirection.Rtl))

        // Percentage { x, y } uses physical BiasAbsoluteAlignment (NO RTL flip!).
        val focal = resolveImagePositionAlignment(
            buildJsonObject {
                put("x", 0.25)
                put("y", 0.2)
            },
        )
        assertTrue(focal is BiasAbsoluteAlignment)
        assertEquals(IntOffset(20, 16), focal.align(child, space, LayoutDirection.Ltr))
        assertEquals(IntOffset(20, 16), focal.align(child, space, LayoutDirection.Rtl))

        // Crop geometry verification: image wider/taller than container (200x200 in 100x100) at (0.5, 0.2) -> (-50, -20).
        val cropFocal = resolveImagePositionAlignment(
            buildJsonObject {
                put("x", 0.5)
                put("y", 0.2)
            },
        )
        assertEquals(IntOffset(-50, -20), cropFocal.align(IntSize(200, 200), IntSize(100, 100), LayoutDirection.Ltr))
        assertEquals(IntOffset(-50, -20), cropFocal.align(IntSize(200, 200), IntSize(100, 100), LayoutDirection.Rtl))
    }

    @Test
    fun `regressions cover openSheet scalar persistence, fixed-size Page child, and live Match flex in stretched Column`() {
        // 1) openSheet persists untouched enabled Switch/Slider defaults (not disabled ones) without tripping navigate gates.
        val sheetFlow = ResolvedFlowDecoder.decode(
            """
            {
              "type": "Flow",
              "schemaVersion": "1.0",
              "compilerDigest": "sheet-regression",
              "minSdkVersion": "0.0.1",
              "id": "sheet_regression",
              "language": "en-US",
              "direction": "ltr",
              "entry": "home",
              "screens": [
                {
                  "type": "Screen",
                  "id": "home",
                  "body": {
                    "type": "ScreenBody",
                    "child": {
                      "type": "Column",
                      "children": [
                        { "type": "TextField", "name": "email", "inputType": "email", "required": true },
                        { "type": "Switch", "name": "daily_reminder", "defaultValue": true },
                        { "type": "Switch", "name": "disabled_sw", "defaultValue": true, "enabled": false },
                        { "type": "Slider", "name": "target_mins", "min": 5, "max": 60, "step": 5, "defaultValue": 18 }
                      ]
                    }
                  }
                },
                {
                  "type": "Screen",
                  "id": "details_sheet",
                  "presentation": "bottomSheet",
                  "body": {
                    "type": "ScreenBody",
                    "child": {
                      "type": "Text",
                      "text": [
                        { "type": "answer", "name": "daily_reminder" },
                        { "type": "literal", "value": ":" },
                        { "type": "answer", "name": "target_mins" }
                      ]
                    }
                  }
                }
              ]
            }
            """.trimIndent(),
        )
        val sheetSession = ScreenPresentationSession.local(sheetFlow)
        sheetSession.applyNavigationAction(NavigationAction(type = "openSheet", screen = "details_sheet"))
        assertEquals("details_sheet", sheetSession.navigationState.sheet)
        assertEquals(true, sheetSession.stateStore.getBooleanAnswer("daily_reminder"))
        assertEquals(20.0, sheetSession.stateStore.getNumberAnswer("target_mins")!!, 0.0)
        assertNull(sheetSession.stateStore.getBooleanAnswer("disabled_sw"))
        assertEquals("true", sheetSession.formatAnswerText("daily_reminder"))
        assertEquals("20", sheetSession.formatAnswerText("target_mins"))
        assertEquals(
            ConditionTruthValue.TRUE,
            ConditionEvaluator.evaluateCondition("answer.daily_reminder == true && answer.target_mins == 20", sheetSession.conditionContext()).value,
        )

        // 2) Full-height Page preserves fixed-size child height (no propagateMinConstraints crushing) AND
        //    stretched Column live-updates Match flex weight when switching Default -> Carousel(flex=1).
        val matchCarouselFlow = ResolvedFlowDecoder.decode(
            """
            {
              "type": "Flow",
              "schemaVersion": "1.0",
              "compilerDigest": "match-carousel",
              "minSdkVersion": "0.0.1",
              "id": "match_carousel",
              "language": "en-US",
              "direction": "ltr",
              "state": [{ "name": "show_gallery", "type": "boolean", "default": false }],
              "entry": "main",
              "screens": [
                {
                  "type": "Screen",
                  "id": "main",
                  "body": {
                    "type": "ScreenBody",
                    "safeArea": { "top": false, "bottom": false, "leading": false, "trailing": false },
                    "child": {
                      "type": "Column",
                      "crossAxisAlignment": "stretch",
                      "fillsHeight": true,
                      "fillsWidth": true,
                      "children": [
                        {
                          "type": "Match",
                          "cases": [
                            {
                              "when": "state.show_gallery == true",
                              "child": {
                                "type": "Carousel",
                                "testTag": "match_carousel",
                                "fillsHeight": true,
                                "fillsWidth": true,
                                "flex": 1,
                                "children": [
                                  {
                                    "type": "Page",
                                    "testTag": "match_page_0",
                                    "fillsHeight": true,
                                    "fillsWidth": true,
                                    "child": {
                                      "type": "Container",
                                      "testTag": "fixed_card",
                                      "width": 120,
                                      "height": 80,
                                      "child": { "type": "Text", "text": [{ "type": "literal", "value": "Fixed" }] }
                                    }
                                  },
                                  {
                                    "type": "Page",
                                    "fillsHeight": true,
                                    "fillsWidth": true,
                                    "child": { "type": "Text", "text": [{ "type": "literal", "value": "Two" }] }
                                  }
                                ]
                              }
                            }
                          ],
                          "default": {
                            "type": "Text",
                            "testTag": "default_banner",
                            "text": [{ "type": "literal", "value": "Banner" }]
                          }
                        },
                        {
                          "type": "Text",
                          "testTag": "bottom_sibling",
                          "text": [{ "type": "literal", "value": "Footer Sibling" }]
                        }
                      ]
                    }
                  }
                }
              ]
            }
            """.trimIndent(),
        )
        val mcSession = ScreenPresentationSession.local(matchCarouselFlow)
        val ctrl = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            ctrl.get().setContent {
                FlowView(session = mcSession, isDarkOverride = false, directionOverride = ScreenTextDirection.LTR)
            }
            measureAndLayout(ctrl, heightPx = 1200)
            assertEquals("Banner", textOfTag(ctrl, "default_banner"))

            // Flip state.show_gallery -> true: stretched Column must recompose and apply weight(1f) to Match's Carousel,
            // keeping bottom_sibling visible inside 1200px AND keeping fixed_card at its declared 80dp height!
            mcSession.stateStore.setVar("show_gallery", true)
            mcSession.notifyStateChanged()
            measureAndLayout(ctrl, heightPx = 1200)

            val pageNode = findSemanticsNodeByTag(ctrl, "match_page_0")!!
            val fixedCardNode = findSemanticsNodeByTag(ctrl, "fixed_card")!!
            val siblingNode = findSemanticsNodeByTag(ctrl, "bottom_sibling")!!
            assertTrue("Match Carousel page should stretch > 800px, got ${pageNode.size.height}", pageNode.size.height > 800)
            assertTrue(
                "Fixed-size child inside full-height Page must keep compact height (< 250px), got ${fixedCardNode.size.height}",
                fixedCardNode.size.height < 250,
            )
            assertTrue(
                "Bottom sibling must stay within 1200px viewport (top=${siblingNode.boundsInRoot.top}, bottom=${siblingNode.boundsInRoot.bottom})",
                siblingNode.boundsInRoot.bottom <= 1200f && siblingNode.size.height > 0,
            )
        } finally {
            ctrl.pause().stop().destroy()
        }
    }

    @Test
    fun `manual Carousel page change reconciles selected package and active ChoiceGroup stateVar`() {
        val monthlyPkg = ScreenPackageSummary(
            lookupKey = "monthly",
            displayName = "Monthly",
            priceString = "$9.99",
            periodUnit = "month",
            periodCount = 1,
            isTrial = false,
            hasIntroOffer = false,
            offerType = "none",
        )
        val annualPkg = ScreenPackageSummary(
            lookupKey = "annual",
            displayName = "Annual",
            priceString = "$49.99",
            periodUnit = "year",
            periodCount = 1,
            introFreeTrialUnit = "day",
            introFreeTrialCount = 7,
            isTrial = true,
            offerType = "freeTrial",
        )
        val flow = ResolvedFlowDecoder.decode(
            """
            {
              "type": "Flow",
              "schemaVersion": "1.0",
              "compilerDigest": "carousel-pkg-reconcile",
              "minSdkVersion": "0.0.1",
              "id": "carousel_pkg_reconcile",
              "language": "en-US",
              "direction": "ltr",
              "state": [
                { "name": "page", "type": "number", "default": 0 },
                { "name": "tier_var", "type": "string", "default": "" }
              ],
              "entry": "paywall",
              "screens": [
                {
                  "type": "Screen",
                  "id": "paywall",
                  "defaultPackage": "monthly",
                  "body": {
                    "type": "ScreenBody",
                    "child": {
                      "type": "Column",
                      "children": [
                        {
                          "type": "Carousel",
                          "id": "plans",
                          "stateVar": "page",
                          "showIndicators": true,
                          "children": [
                            { "type": "Page", "child": { "type": "Text", "text": [{ "type": "literal", "value": "Slide 1" }] } },
                            { "type": "Page", "child": { "type": "Text", "text": [{ "type": "literal", "value": "Slide 2" }] } }
                          ]
                        },
                        {
                          "type": "Match",
                          "cases": [
                            {
                              "when": "state.page == 0",
                              "child": {
                                "type": "Package",
                                "key": "monthly",
                                "child": { "type": "Text", "text": [{ "type": "literal", "value": "Monthly Plan" }] }
                              }
                            },
                            {
                              "when": "state.page == 1",
                              "child": {
                                "type": "Column",
                                "children": [
                                  {
                                    "type": "Package",
                                    "key": "annual",
                                    "child": { "type": "Text", "text": [{ "type": "literal", "value": "Annual Plan" }] }
                                  },
                                  {
                                    "type": "ChoiceGroup",
                                    "name": "tier",
                                    "select": "one",
                                    "stateVar": "tier_var",
                                    "default": ["pro"],
                                    "children": [
                                      { "type": "Choice", "value": "pro", "label": "Pro", "child": { "type": "Text", "text": [{ "type": "literal", "value": "Pro" }] } },
                                      { "type": "Choice", "value": "team", "label": "Team", "child": { "type": "Text", "text": [{ "type": "literal", "value": "Team" }] } }
                                    ]
                                  }
                                ]
                              }
                            }
                          ]
                        },
                        {
                          "type": "Text",
                          "testTag": "cta_price",
                          "text": [{ "type": "variable", "name": "price", "package": null }]
                        },
                        {
                          "type": "Text",
                          "testTag": "cta_trial",
                          "text": [
                            { "type": "literal", "value": "Trial: " },
                            { "type": "variable", "name": "offerReminderDay", "package": null }
                          ],
                          "fallbackText": [{ "type": "literal", "value": "No Trial" }]
                        }
                      ]
                    }
                  }
                }
              ]
            }
            """.trimIndent(),
        )

        val session = ScreenPresentationSession.local(
            flow = flow,
            packages = mapOf("monthly" to monthlyPkg, "annual" to annualPkg),
        )
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            controller.get().setContent {
                FlowView(session = session, isDarkOverride = false, directionOverride = ScreenTextDirection.LTR)
            }
            measureAndLayout(controller)
            assertEquals("monthly", session.selectedPackageKey)
            assertEquals("$9.99", textOfTag(controller, "cta_price"))
            assertEquals("No Trial", textOfTag(controller, "cta_trial"))
            assertEquals("", session.stateStore.getVar("tier_var"))

            // Manual Carousel page change via ScreenCarousel.selectPage() (PageRight / indicator swipe path).
            val pagerControl = collectSemanticsNodes(findRootForTest(controller.get().window.decorView)!!.semanticsOwner.unmergedRootSemanticsNode)
                .first { it.config.contains(SemanticsActions.PageRight) }
            assertTrue(pagerControl.config[SemanticsActions.PageRight].action!!.invoke())
            measureAndLayout(controller)

            assertEquals(1.0, session.stateStore.getVar("page"))
            assertEquals("annual", session.selectedPackageKey)
            assertEquals("$49.99", textOfTag(controller, "cta_price"))
            assertEquals("Trial: 5", textOfTag(controller, "cta_trial"))
            assertEquals("pro", session.stateStore.getVar("tier_var"))
            assertNull(session.stateStore.getChoiceAnswer("tier"))

            // Swiping back to page 0 reconciles back to monthly with no stale annual trial copy.
            val pagerBack = collectSemanticsNodes(findRootForTest(controller.get().window.decorView)!!.semanticsOwner.unmergedRootSemanticsNode)
                .first { it.config.contains(SemanticsActions.PageLeft) }
            assertTrue(pagerBack.config[SemanticsActions.PageLeft].action!!.invoke())
            measureAndLayout(controller)

            assertEquals(0.0, session.stateStore.getVar("page"))
            assertEquals("monthly", session.selectedPackageKey)
            assertEquals("$9.99", textOfTag(controller, "cta_price"))
            assertEquals("No Trial", textOfTag(controller, "cta_trial"))
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun `hiding conditional default ChoiceGroup leaves no stale default in stateStore or answer scope`() {
        val flow = ResolvedFlowDecoder.decode(
            """
            {
              "type": "Flow",
              "schemaVersion": "1.0",
              "compilerDigest": "conditional-choice-default",
              "minSdkVersion": "0.0.1",
              "id": "conditional_choice_default",
              "language": "en-US",
              "direction": "ltr",
              "state": [{ "name": "show_days", "type": "boolean", "default": true }],
              "entry": "step1",
              "screens": [
                {
                  "type": "Screen",
                  "id": "step1",
                  "body": {
                    "type": "ScreenBody",
                    "child": {
                      "type": "Column",
                      "children": [
                        { "type": "Switch", "name": "custom_days", "stateVar": "show_days", "defaultValue": true },
                        {
                          "type": "Match",
                          "cases": [
                            {
                              "when": "state.show_days == true",
                              "child": {
                                "type": "ChoiceGroup",
                                "name": "days",
                                "select": "many",
                                "default": ["mon"],
                                "children": [
                                  { "type": "Choice", "value": "mon", "label": "Monday", "child": { "type": "Text", "text": [{ "type": "literal", "value": "Monday" }] } },
                                  { "type": "Choice", "value": "wed", "label": "Wednesday", "child": { "type": "Text", "text": [{ "type": "literal", "value": "Wednesday" }] } }
                                ]
                              }
                            }
                          ]
                        },
                        {
                          "type": "Match",
                          "cases": [
                            {
                              "when": "answer.days includes 'mon'",
                              "child": { "type": "Text", "testTag": "mon_match", "text": [{ "type": "literal", "value": "Has Monday" }] }
                            }
                          ],
                          "default": { "type": "Text", "testTag": "mon_match", "text": [{ "type": "literal", "value": "No Monday" }] }
                        },
                        {
                          "type": "Text",
                          "testTag": "days_label",
                          "text": [{ "type": "answer", "name": "days" }],
                          "fallbackText": [{ "type": "literal", "value": "None" }]
                        }
                      ]
                    }
                  }
                },
                { "type": "Screen", "id": "mon_dest" },
                { "type": "Screen", "id": "fallback_dest" },
                { "type": "Screen", "id": "info_sheet", "presentation": "bottomSheet" }
              ]
            }
            """.trimIndent(),
        )

        val routeAction = Json.parseToJsonElement(
            """
            {
              "type": "navigate",
              "screen": "fallback_dest",
              "routes": [
                {
                  "when": [{ "kind": "choice", "question": "days", "test": "includes", "value": "mon" }],
                  "screen": "mon_dest"
                }
              ]
            }
            """.trimIndent(),
        ).jsonObject

        // 1) Initial draw keeps untouched conditional default ephemeral (readable, not persisted in stateStore).
        val hiddenSession = ScreenPresentationSession.local(flow)
        assertNull(hiddenSession.stateStore.getChoiceAnswer("days"))
        assertEquals(listOf("mon"), hiddenSession.conditionContext().answer?.get("days"))
        assertEquals(ConditionTruthValue.TRUE, ConditionEvaluator.evaluateCondition("answer.days includes 'mon'", hiddenSession.conditionContext()).value)
        assertEquals("Monday", hiddenSession.formatAnswerText("days"))
        assertEquals(
            RouteTarget.Screen("mon_dest"),
            RouteEvaluator.routeTarget(routeAction, hiddenSession.stateStore, hiddenSession.conditionContext()),
        )

        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            controller.get().setContent {
                FlowView(session = hiddenSession, isDarkOverride = false, directionOverride = ScreenTextDirection.LTR)
            }
            measureAndLayout(controller)
            assertEquals("Has Monday", textOfTag(controller, "mon_match"))
            assertEquals("Monday", textOfTag(controller, "days_label"))

            // Toggling the Switch hides the conditional ChoiceGroup; untouched "mon" must NOT linger anywhere.
            hiddenSession.setBooleanInput("custom_days", "show_days", false)
            measureAndLayout(controller)
            assertNull(hiddenSession.stateStore.getChoiceAnswer("days"))
            assertNull(hiddenSession.conditionContext().answer?.get("days"))
            assertEquals(ConditionTruthValue.FALSE, ConditionEvaluator.evaluateCondition("answer.days includes 'mon'", hiddenSession.conditionContext()).value)
            assertEquals("No Monday", textOfTag(controller, "mon_match"))
            assertEquals("None", textOfTag(controller, "days_label"))
            assertEquals(
                RouteTarget.Screen("fallback_dest"),
                RouteEvaluator.routeTarget(routeAction, hiddenSession.stateStore, hiddenSession.conditionContext()),
            )

            // Navigating after hiding leaves "days" absent in stateStore and answer scope.
            hiddenSession.dispatchSyncTapAction(routeAction, sourceNodeId = null, waits = true)
            assertEquals(listOf("step1", "fallback_dest"), hiddenSession.navigationState.stack)
            assertNull(hiddenSession.stateStore.getChoiceAnswer("days"))
            assertNull(hiddenSession.conditionContext().answer?.get("days"))
        } finally {
            controller.pause().stop().destroy()
        }

        // 2) Navigating while visible persists the untouched default into stateStore.
        val navSession = ScreenPresentationSession.local(flow)
        assertNull(navSession.stateStore.getChoiceAnswer("days"))
        navSession.dispatchSyncTapAction(routeAction, sourceNodeId = null, waits = true)
        assertEquals(listOf("step1", "mon_dest"), navSession.navigationState.stack)
        assertEquals(listOf("mon"), navSession.stateStore.getChoiceAnswer("days"))
        assertEquals(listOf("mon"), navSession.conditionContext().answer?.get("days"))

        // 3) Opening a sheet while visible also persists the untouched default into stateStore.
        val sheetSession = ScreenPresentationSession.local(flow)
        assertNull(sheetSession.stateStore.getChoiceAnswer("days"))
        sheetSession.applyNavigationAction(NavigationAction(type = "openSheet", screen = "info_sheet"))
        assertEquals("info_sheet", sheetSession.navigationState.sheet)
        assertEquals(listOf("mon"), sheetSession.stateStore.getChoiceAnswer("days"))
    }

    private fun measureAndLayout(
        controller: org.robolectric.android.controller.ActivityController<ComponentActivity>,
        widthPx: Int = 1080,
        heightPx: Int = 1920,
    ) {
        val decor = controller.get().window.decorView
        val wSpec = View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY)
        val hSpec = View.MeasureSpec.makeMeasureSpec(heightPx, View.MeasureSpec.EXACTLY)
        repeat(2) {
            Snapshot.sendApplyNotifications()
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(32, TimeUnit.MILLISECONDS)
            decor.measure(wSpec, hSpec)
            decor.layout(0, 0, widthPx, heightPx)
            findRootForTest(decor)?.measureAndLayoutForTest()
        }
    }

    private fun findRootForTest(view: View): RootForTest? {
        if (view is RootForTest) return view
        if (view is android.view.ViewGroup) {
            for (i in 0 until view.childCount) {
                findRootForTest(view.getChildAt(i))?.let { return it }
            }
        }
        return null
    }

    private fun collectSemanticsNodes(root: SemanticsNode): List<SemanticsNode> {
        val out = mutableListOf(root)
        for (child in root.children) {
            out.addAll(collectSemanticsNodes(child))
        }
        return out
    }

    private fun findSemanticsNodeByTag(
        controller: org.robolectric.android.controller.ActivityController<ComponentActivity>,
        tag: String,
    ): SemanticsNode? {
        val root = findRootForTest(controller.get().window.decorView) ?: return null
        return collectSemanticsNodes(root.semanticsOwner.unmergedRootSemanticsNode)
            .firstOrNull { it.config.getOrNull(SemanticsProperties.TestTag) == tag }
    }

    private fun textOfTag(
        controller: org.robolectric.android.controller.ActivityController<ComponentActivity>,
        tag: String,
    ): String? {
        val node = findSemanticsNodeByTag(controller, tag) ?: return null
        return node.config.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }
    }
}
