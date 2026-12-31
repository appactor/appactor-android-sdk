package com.appactor.ui

import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.appactor.android.models.AppActorAttributeValue
import com.appactor.screens.ConditionContext
import com.appactor.screens.FlowStateStore
import com.appactor.screens.NavigationAction
import com.appactor.screens.NavigationStepResult
import com.appactor.screens.ResolvedFlowDecoder
import com.appactor.screens.RouteEvaluator
import com.appactor.screens.RouteTarget
import com.appactor.screens.ScreenNode
import com.appactor.screens.ScreenTextDirection
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AppActorUiInputsAndControlsTest {

    @Test
    fun `single and multi ChoiceGroup enforce min max bounds and block gated navigation`() {
        val flow = ResolvedFlowDecoder.decode(
            """
            {
              "type": "Flow",
              "schemaVersion": "1.0",
              "compilerDigest": "b3-choice",
              "minSdkVersion": "0.0.1",
              "id": "choice_flow",
              "language": "tr",
              "direction": "ltr",
              "entry": "q1",
              "screens": [
                {
                  "type": "Screen",
                  "id": "q1",
                  "gates": [
                    { "kind": "choice", "name": "goal", "values": ["weight", "muscle"], "default": [], "minAnswers": 1, "label": "Hedef" },
                    { "kind": "choice", "name": "days", "values": ["mon", "wed", "fri"], "default": [], "minAnswers": 2, "label": "Günler" }
                  ],
                  "body": {
                    "type": "ScreenBody",
                    "child": {
                      "type": "Column",
                      "children": [
                        {
                          "type": "ChoiceGroup",
                          "name": "goal",
                          "select": "one",
                          "required": true,
                          "children": [
                            { "type": "Choice", "value": "weight", "role": "radio", "child": { "type": "Text", "text": [{ "type": "literal", "value": "Kilo" }] } },
                            { "type": "Choice", "value": "muscle", "role": "radio", "child": { "type": "Text", "text": [{ "type": "literal", "value": "Kas" }] } }
                          ]
                        },
                        {
                          "type": "ChoiceGroup",
                          "name": "days",
                          "select": "many",
                          "minSelected": 2,
                          "maxSelected": 2,
                          "children": [
                            { "type": "Choice", "value": "mon", "role": "checkbox", "child": { "type": "Text", "text": [{ "type": "literal", "value": "Pzt" }] } },
                            { "type": "Choice", "value": "wed", "role": "checkbox", "child": { "type": "Text", "text": [{ "type": "literal", "value": "Çar" }] } },
                            { "type": "Choice", "value": "fri", "role": "checkbox", "child": { "type": "Text", "text": [{ "type": "literal", "value": "Cum" }] } }
                          ]
                        }
                      ]
                    }
                  }
                },
                { "type": "Screen", "id": "q2" }
              ]
            }
            """.trimIndent(),
        )

        val session = ScreenPresentationSession.local(flow)
        // Both required gates fail initially.
        val initialIssues = session.validateCurrentScreenGates()
        assertEquals(listOf("goal", "days"), initialIssues.map { it.name })
        assertEquals("unanswered", initialIssues[0].problem)
        assertEquals("tooFew", initialIssues[1].problem)
        assertEquals(2, session.fieldErrors.size)

        // Single select replaces choice and clears only "goal" error.
        val r1 = ScreenInputMath.choiceAnswerAfterTap("one", emptyList(), "weight", null)
        session.setChoiceSelection("goal", r1)
        assertEquals(listOf("weight"), session.stateStore.getChoiceAnswer("goal"))
        assertFalse(session.fieldErrors.containsKey("goal"))
        assertTrue(session.fieldErrors.containsKey("days"))

        // Tapping selected radio keeps it selected; tapping another switches it.
        assertEquals(listOf("weight"), ScreenInputMath.choiceAnswerAfterTap("one", listOf("weight"), "weight", null))
        assertEquals(listOf("muscle"), ScreenInputMath.choiceAnswerAfterTap("one", listOf("weight"), "muscle", null))

        // Multi select enforces maxSelected = 2 and still rejects gate with 1 selection.
        val m1 = ScreenInputMath.choiceAnswerAfterTap("many", emptyList(), "mon", maxSelected = 2)
        session.setChoiceSelection("days", m1)
        assertEquals(AppActorAttributeValue.string("weight"), session.collectedAnswers()["goal"])
        assertEquals(AppActorAttributeValue.stringArray(listOf("mon")), session.collectedAnswers()["days"])
        assertEquals(listOf("days"), session.validateCurrentScreenGates().map { it.name })

        val m2 = ScreenInputMath.choiceAnswerAfterTap("many", m1, "wed", maxSelected = 2)
        session.setChoiceSelection("days", m2)
        assertEquals(listOf("mon", "wed"), m2)
        assertTrue(session.fieldErrors.isEmpty())

        // 3rd choice is blocked while full; toggling existing choice off works.
        assertEquals(listOf("mon", "wed"), ScreenInputMath.choiceAnswerAfterTap("many", m2, "fri", maxSelected = 2))
        assertEquals(listOf("wed"), ScreenInputMath.choiceAnswerAfterTap("many", m2, "mon", maxSelected = 2))

        // Route evaluation reads choice answers directly from FlowStateStore.
        val navigateAction = Json.parseToJsonElement(
            """
            {
              "type": "navigate",
              "screen": "q2",
              "routes": [
                { "when": [{ "kind": "choice", "question": "goal", "test": "equals", "value": "weight" }], "screen": "q2" }
              ]
            }
            """.trimIndent(),
        ).jsonObject
        assertEquals(RouteTarget.Screen("q2"), RouteEvaluator.routeTarget(navigateAction, session.stateStore, ConditionContext()))
        assertTrue(session.validateCurrentScreenGates().isEmpty())
    }

    @Test
    fun `TextField validates input rules, stays device-local redacted, clears error on valid edit, and blocks invalid gate`() {
        val emailChecks = TextFieldChecks(inputType = "email", required = true, maxLength = 80)
        assertEquals(TextFieldProblem.EMPTY, ScreenInputMath.fieldProblem(emailChecks, "   \u00A0"))
        assertEquals(TextFieldProblem.INVALID, ScreenInputMath.fieldProblem(emailChecks, "ali@"))
        assertEquals(TextFieldProblem.INVALID, ScreenInputMath.fieldProblem(emailChecks, "ali@domain"))
        assertEquals(TextFieldProblem.INVALID, ScreenInputMath.fieldProblem(emailChecks, "ali veli@x.co"))
        assertNull(ScreenInputMath.fieldProblem(emailChecks, "ali@örnek.com.tr\u00A0"))

        val textChecks = TextFieldChecks(inputType = "text", minLength = 2, maxLength = 3)
        assertEquals(TextFieldProblem.INVALID, ScreenInputMath.fieldProblem(textChecks, " a "))
        assertNull(ScreenInputMath.fieldProblem(textChecks, "👍🏽👍🏽")) // 2 grapheme clusters, not 8 UTF-16 units
        assertEquals("👍🏽👍🏽", ScreenInputMath.limitGraphemes("👍🏽👍🏽👍🏽", 2))

        val numChecks = TextFieldChecks(inputType = "number", min = 13.0, max = 120.0)
        assertNull(ScreenInputMath.fieldProblem(numChecks, "٢٠")) // Arabic-Indic 20
        assertNull(ScreenInputMath.fieldProblem(numChecks, "72,5")) // Turkish comma decimal
        assertEquals(TextFieldProblem.INVALID, ScreenInputMath.fieldProblem(numChecks, "-5"))
        assertEquals(TextFieldProblem.INVALID, ScreenInputMath.fieldProblem(numChecks, "12"))
        assertEquals(TextFieldProblem.INVALID, ScreenInputMath.fieldProblem(numChecks, "121"))

        val flow = ResolvedFlowDecoder.decode(
            """
            {
              "type": "Flow",
              "schemaVersion": "1.0",
              "compilerDigest": "b3-field",
              "minSdkVersion": "0.0.1",
              "id": "field_flow",
              "language": "en",
              "direction": "ltr",
              "entry": "profile",
              "screens": [
                {
                  "type": "Screen",
                  "id": "profile",
                  "gates": [
                    { "kind": "field", "name": "email", "inputType": "email", "required": true, "minLength": null, "maxLength": 80, "min": null, "max": null, "label": "Email" }
                  ],
                  "body": {
                    "type": "ScreenBody",
                    "child": { "type": "TextField", "name": "email", "inputType": "email", "required": true, "placeholder": "Email" }
                  }
                }
              ]
            }
            """.trimIndent(),
        )

        val session = ScreenPresentationSession.local(flow)
        val secretEmail = "private.user@secret-example.com"

        // Empty required blocks gate.
        assertEquals(listOf("empty"), session.validateCurrentScreenGates().map { it.problem })
        assertTrue(session.fieldErrors.containsKey("email"))

        // Invalid edit updates stale "required" error to email error; device-local FlowStateStore redacts toString().
        assertEquals("This field is required", session.fieldErrors["email"])
        session.setFieldValue("email", "bad@")
        assertEquals("Enter a valid email address", session.fieldErrors["email"])
        assertEquals("FlowStateStore(redacted)", session.stateStore.toString())
        assertFalse(session.fieldErrors.values.joinToString().contains("bad@"))

        // Clearing back to empty updates error back to required.
        session.setFieldValue("email", "")
        assertEquals("This field is required", session.fieldErrors["email"])

        // Valid edit clears error and keeps secret strictly inside stateStore.
        session.setFieldValue("email", secretEmail)
        assertFalse(session.fieldErrors.containsKey("email"))
        assertEquals(secretEmail, session.stateStore.getFieldAnswer("email"))
        assertTrue(session.validateCurrentScreenGates().isEmpty())
        assertFalse(session.stateStore.toString().contains(secretEmail))
    }

    @Test
    fun `Slider clamps and snaps endpoints while rejecting NaN infinity and invalid bounds`() {
        // Non-multiple step: 0..10 step 3 -> max 10 stays reachable via upper half of trailing interval (9..10).
        assertEquals(0.0, ScreenInputMath.sanitizeSliderValue(-5.0, 0.0, 10.0, 3.0)!!, 0.0)
        assertEquals(3.0, ScreenInputMath.sanitizeSliderValue(2.0, 0.0, 10.0, 3.0)!!, 0.0)
        assertEquals(9.0, ScreenInputMath.sanitizeSliderValue(9.4, 0.0, 10.0, 3.0)!!, 0.0)
        assertEquals(10.0, ScreenInputMath.sanitizeSliderValue(9.6, 0.0, 10.0, 3.0)!!, 0.0)
        assertEquals(10.0, ScreenInputMath.sanitizeSliderValue(99.0, 0.0, 10.0, 3.0)!!, 0.0)
        // Precision drift cleanup & half-up midpoint parity (min=0, step=2, raw=1 -> 2.0, not ties-to-even 0.0).
        assertEquals(0.3, ScreenInputMath.sanitizeSliderValue(0.30000000000000004, 0.0, 1.0, 0.1)!!, 0.0)
        assertEquals(2.0, ScreenInputMath.sanitizeSliderValue(1.0, 0.0, 10.0, 2.0)!!, 0.0)
        assertEquals(4.0, ScreenInputMath.sanitizeSliderValue(3.0, 0.0, 10.0, 2.0)!!, 0.0)
        // TalkBack discrete stepping across partial endpoint: 0 -> 3 -> 6 -> 9 -> 10 -> 9 -> 6.
        var stepVal = 0.0
        val upSequence = listOf(0.5, 0.5, 0.5, 0.5).map { delta ->
            stepVal = ScreenInputMath.stepSliderForAccessibility(stepVal, stepVal + delta, 0.0, 10.0, 3.0)!!
            stepVal
        }
        assertEquals(listOf(3.0, 6.0, 9.0, 10.0), upSequence)
        val downSequence = listOf(-0.5, -0.5).map { delta ->
            stepVal = ScreenInputMath.stepSliderForAccessibility(stepVal, stepVal + delta, 0.0, 10.0, 3.0)!!
            stepVal
        }
        assertEquals(listOf(9.0, 6.0), downSequence)
        // RTL visual fraction maps 0.0 -> max, 1.0 -> min.
        assertEquals(10.0, ScreenInputMath.sliderValueFromVisualFraction(0.0, 0.0, 10.0, 2.0, isRtl = true)!!, 0.0)
        assertEquals(0.0, ScreenInputMath.sliderValueFromVisualFraction(1.0, 0.0, 10.0, 2.0, isRtl = true)!!, 0.0)

        // NaN, Infinity, -Infinity, inverted bounds, non-positive step rejected cleanly.
        assertNull(ScreenInputMath.sanitizeSliderValue(Double.NaN, 0.0, 10.0, 1.0))
        assertNull(ScreenInputMath.sanitizeSliderValue(Double.POSITIVE_INFINITY, 0.0, 10.0, 1.0))
        assertNull(ScreenInputMath.sanitizeSliderValue(Double.NEGATIVE_INFINITY, 0.0, 10.0, 1.0))
        assertNull(ScreenInputMath.sanitizeSliderValue(5.0, 10.0, 0.0, 1.0))
        assertNull(ScreenInputMath.sanitizeSliderValue(5.0, 0.0, 10.0, 0.0))

        val flow = ResolvedFlowDecoder.decode(
            """
            {
              "type": "Flow",
              "schemaVersion": "1.0",
              "compilerDigest": "b3-slider",
              "minSdkVersion": "0.0.1",
              "id": "slider_flow",
              "language": "en",
              "direction": "ltr",
              "state": [{ "name": "goalNum", "type": "number", "default": 5 }],
              "entry": "s",
              "screens": [{ "type": "Screen", "id": "s" }]
            }
            """.trimIndent(),
        )
        val session = ScreenPresentationSession.local(flow)
        assertTrue(session.setNumberInput("target", "goalNum", 7.0))
        assertEquals(7.0, session.stateStore.getNumberAnswer("target")!!, 0.0)
        val revBefore = session.stateRevision
        assertFalse(session.setNumberInput("target", "goalNum", Double.NaN))
        assertFalse(session.setNumberInput("target", "goalNum", Double.POSITIVE_INFINITY))
        assertEquals(revBefore, session.stateRevision)
        assertEquals(7.0, session.stateStore.getNumberAnswer("target")!!, 0.0)
        assertEquals(7.0, session.stateStore.getVar("goalNum") as Double, 0.0)
    }

    @Test
    fun `Switch enforces disabled state and Picker preserves stable option ID across locale label changes`() {
        assertEquals(false to false, ScreenInputMath.toggleSwitchValue(current = false, enabled = false))
        assertEquals(false to true, ScreenInputMath.toggleSwitchValue(current = true, enabled = false))
        assertEquals(true to true, ScreenInputMath.toggleSwitchValue(current = false, enabled = true))

        val trPicker = ScreenNode(
            type = "Picker",
            properties = Json.parseToJsonElement(
                """
                {
                  "name": "billing_cycle",
                  "defaultValue": "monthly",
                  "options": [
                    { "value": "monthly", "label": "Aylık" },
                    { "value": "yearly", "label": "Yıllık" }
                  ]
                }
                """.trimIndent(),
            ).jsonObject,
        )
        val enPickerReordered = ScreenNode(
            type = "Picker",
            properties = Json.parseToJsonElement(
                """
                {
                  "name": "billing_cycle",
                  "defaultValue": "monthly",
                  "options": [
                    { "value": "yearly", "label": "Annual" },
                    { "value": "monthly", "label": "Monthly" }
                  ]
                }
                """.trimIndent(),
            ).jsonObject,
        )

        val flow = ResolvedFlowDecoder.decode(
            """
            {
              "type": "Flow",
              "schemaVersion": "1.0",
              "compilerDigest": "b3-picker",
              "minSdkVersion": "0.0.1",
              "id": "picker_flow",
              "language": "tr",
              "direction": "ltr",
              "state": [
                { "name": "marketing", "type": "boolean", "default": false },
                { "name": "cycleVar", "type": "string", "default": "monthly" }
              ],
              "entry": "p",
              "screens": [{ "type": "Screen", "id": "p" }]
            }
            """.trimIndent(),
        )
        val session = ScreenPresentationSession.local(flow)
        session.setBooleanInput("marketing_opt_in", "marketing", true)
        assertEquals(true, session.stateStore.getBooleanAnswer("marketing_opt_in"))
        assertEquals(true, session.stateStore.getVar("marketing"))

        val validIds = setOf("monthly", "yearly")
        // Passing a display label instead of option ID MUST be rejected.
        assertFalse(session.setPickerInput("billing_cycle", "cycleVar", "Yıllık", validIds))
        assertTrue(session.setPickerInput("billing_cycle", "cycleVar", "yearly", validIds))
        assertEquals(
            "yearly",
            ScreenInputMath.resolvePickerSelection(
                options = ScreenInputMath.pickerOptionsOf(trPicker),
                name = "billing_cycle",
                stateVar = "cycleVar",
                defaultValue = "monthly",
                stateStore = session.stateStore,
            ),
        )
        // Switching locale + reordering options preserves the exact stable ID "yearly".
        val enOptions = ScreenInputMath.pickerOptionsOf(enPickerReordered)
        val preservedId = ScreenInputMath.resolvePickerSelection(
            options = enOptions,
            name = "billing_cycle",
            stateVar = "cycleVar",
            defaultValue = "monthly",
            stateStore = session.stateStore,
        )
        assertEquals("yearly", preservedId)
        assertEquals("Annual", enOptions.first { it.value == preservedId }.label)
    }

    @Test
    fun `SelectionIndicator creates zero clickable or semantics nodes inside Choice`() {
        val groupNode = ScreenNode(
            type = "ChoiceGroup",
            properties = Json.parseToJsonElement(
                """
                {
                  "name": "plan_goal",
                  "select": "one",
                  "accessibilityLabel": "Goal",
                  "children": [
                    {
                      "type": "Choice",
                      "value": "fast",
                      "role": "radio",
                      "fillsWidth": true,
                      "child": {
                        "type": "Container",
                        "padding": 12,
                        "fillsWidth": true,
                        "child": {
                          "type": "Row",
                          "spacing": 8,
                          "children": [
                            { "type": "SelectionIndicator", "shape": "circle", "size": 24, "testTag": "indicator_dot" },
                            { "type": "Text", "text": [{ "type": "literal", "value": "Fast" }] }
                          ]
                        }
                      }
                    }
                  ]
                }
                """.trimIndent(),
            ).jsonObject,
            children = listOf(
                ScreenNode(
                    type = "Choice",
                    properties = Json.parseToJsonElement("""{"value":"fast","role":"radio","fillsWidth":true}""").jsonObject,
                    child = ScreenNode(
                        type = "Container",
                        properties = Json.parseToJsonElement("""{"padding":12,"fillsWidth":true}""").jsonObject,
                        child = ScreenNode(
                            type = "Row",
                            properties = Json.parseToJsonElement("""{"spacing":8}""").jsonObject,
                            children = listOf(
                                ScreenNode(
                                    type = "SelectionIndicator",
                                    properties = Json.parseToJsonElement(
                                        """{"shape":"circle","size":24,"testTag":"indicator_dot"}""",
                                    ).jsonObject,
                                ),
                                ScreenNode(
                                    type = "Text",
                                    properties = Json.parseToJsonElement(
                                        """{"text":[{"type":"literal","value":"Fast"}]}""",
                                    ).jsonObject,
                                ),
                            ),
                        ),
                    ),
                ),
            ),
        )

        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        controller.get().setContent {
            StandaloneNodePreview(
                node = groupNode,
                direction = ScreenTextDirection.LTR,
                isDark = false,
                stateStore = FlowStateStore(),
                actionRouter = null,
            )
        }
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        val decor = controller.get().window.decorView
        val wSpec = android.view.View.MeasureSpec.makeMeasureSpec(1080, android.view.View.MeasureSpec.EXACTLY)
        val hSpec = android.view.View.MeasureSpec.makeMeasureSpec(1920, android.view.View.MeasureSpec.AT_MOST)
        decor.measure(wSpec, hSpec)
        decor.layout(0, 0, 1080, decor.measuredHeight)
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        val rootForTest = findRootForTest(decor)
        assertNotNull("Expected Compose RootForTest", rootForTest)
        val allNodes = collectSemanticsNodes(rootForTest!!.semanticsOwner.unmergedRootSemanticsNode)
        val clickableNodes = allNodes.filter { it.config.contains(SemanticsActions.OnClick) }
        assertEquals("Only parent Choice should be clickable, got ${clickableNodes.size}", 1, clickableNodes.size)
        assertEquals(false, clickableNodes.single().config.getOrNull(SemanticsProperties.Selected))
        assertEquals(
            androidx.compose.ui.semantics.Role.RadioButton,
            clickableNodes.single().config.getOrNull(SemanticsProperties.Role),
        )

        // SelectionIndicator emits zero semantics nodes (no clearAndSetSemantics placeholder node).
        val indicatorNode = allNodes.firstOrNull { it.config.getOrNull(SemanticsProperties.TestTag) == "indicator_dot" }
        assertNull("SelectionIndicator must emit no semantics node", indicatorNode)
        val clearingNodes = allNodes.filter { it.config.isClearingSemantics }
        assertTrue("SelectionIndicator must not leave a clearing semantics node", clearingNodes.isEmpty())
        val unmergedDescriptions = allNodes.filter { node ->
            node.id != rootForTest.semanticsOwner.unmergedRootSemanticsNode.id &&
                !node.config.contains(SemanticsProperties.SelectableGroup) &&
                !node.config.contains(SemanticsActions.OnClick) &&
                node.config.getOrNull(SemanticsProperties.Text) == null
        }
        assertTrue("Expected zero empty semantics nodes, got $unmergedDescriptions", unmergedDescriptions.isEmpty())
    }

    @Test
    fun `collected answers include active and visited defaults until overridden`() {
        val flow = ResolvedFlowDecoder.decode(
            """
            {
              "type":"Flow","schemaVersion":"1.0","compilerDigest":"defaults","minSdkVersion":"0.0.1",
              "id":"defaults","language":"en","direction":"ltr","entry":"home","screens":[
                {"type":"Screen","id":"home","body":{"type":"ScreenBody","child":{
                  "type":"ChoiceGroup","name":"plan","select":"one",
                  "children":[{"type":"Choice","value":"pro","selectedByDefault":true}]
                }}},
                {"type":"Screen","id":"settings","body":{"type":"ScreenBody","child":{"type":"Column","children":[
                  {"type":"Switch","name":"alerts","defaultValue":true},
                  {"type":"Slider","name":"score","step":5,"defaultValue":7},
                  {"type":"Picker","name":"language","defaultValue":"tr","options":[{"value":"tr","label":"Türkçe"}]}
                ]}}}
              ]
            }
            """.trimIndent(),
        )
        val session = ScreenPresentationSession.local(flow)
        val plan = mapOf("plan" to AppActorAttributeValue.string("pro"))
        assertEquals(plan, session.collectedAnswers())
        assertNull(session.stateStore.getChoiceAnswer("plan"))
        session.applyNavigationAction(NavigationAction("navigate", "settings"))
        val defaults = plan + mapOf(
            "alerts" to AppActorAttributeValue.bool(true),
            "score" to AppActorAttributeValue.number(5),
            "language" to AppActorAttributeValue.string("tr"),
        )
        assertEquals(defaults, session.collectedAnswers())
        session.setBooleanInput("alerts", null, false)
        session.applyNavigationAction(NavigationAction("back"))
        assertEquals(defaults + ("alerts" to AppActorAttributeValue.bool(false)), session.collectedAnswers())
        session.setChoiceSelection("plan", emptyList())
        assertFalse("plan" in session.collectedAnswers())
    }

    @Test
    fun `untouched ChoiceGroup and Picker defaults persist for routing and respect explicit clears`() {
        val flow = ResolvedFlowDecoder.decode(
            """
            {
              "type": "Flow",
              "schemaVersion": "1.0",
              "compilerDigest": "b3-defaults",
              "minSdkVersion": "0.0.1",
              "id": "defaults_flow",
              "language": "en",
              "direction": "ltr",
              "entry": "s1",
              "screens": [
                {
                  "type": "Screen",
                  "id": "s1",
                  "body": {
                    "type": "ScreenBody",
                    "child": {
                      "type": "Column",
                      "children": [
                        {
                          "type": "ChoiceGroup",
                          "name": "goal",
                          "select": "one",
                          "default": ["muscle"],
                          "required": true,
                          "children": [
                            { "type": "Choice", "value": "weight", "child": { "type": "Text", "text": [{ "type": "literal", "value": "Weight" }] } },
                            { "type": "Choice", "value": "muscle", "child": { "type": "Text", "text": [{ "type": "literal", "value": "Muscle" }] } }
                          ]
                        },
                        {
                          "type": "Picker",
                          "name": "cycle",
                          "defaultValue": "yearly",
                          "options": [
                            { "value": "monthly", "label": "Monthly" },
                            { "value": "yearly", "label": "Yearly" }
                          ]
                        }
                      ]
                    }
                  }
                },
                { "type": "Screen", "id": "muscle_dest" },
                { "type": "Screen", "id": "fallback_dest" }
              ]
            }
            """.trimIndent(),
        )

        val session = ScreenPresentationSession.local(flow)
        // Untouched defaults stay ephemeral in conditionContext until navigate/openSheet.
        assertNull(session.stateStore.getChoiceAnswer("goal"))
        assertNull(session.stateStore.getChoiceAnswer("cycle"))
        assertEquals("muscle", session.conditionContext().answer?.get("goal"))
        assertEquals("yearly", session.conditionContext().answer?.get("cycle"))

        val navAction = Json.parseToJsonElement(
            """
            {
              "type": "navigate",
              "screen": "fallback_dest",
              "routes": [
                {
                  "when": [
                    { "kind": "choice", "question": "goal", "test": "equals", "value": "muscle" },
                    { "kind": "choice", "question": "cycle", "test": "equals", "value": "yearly" }
                  ],
                  "screen": "muscle_dest"
                }
              ]
            }
            """.trimIndent(),
        ).jsonObject
        assertEquals(
            RouteTarget.Screen("muscle_dest"),
            RouteEvaluator.routeTarget(navAction, session.stateStore, session.conditionContext()),
        )

        // Navigating persists untouched drawn defaults into stateStore.
        session.dispatchSyncTapAction(navAction, sourceNodeId = null, waits = true)
        assertEquals(listOf("s1", "muscle_dest"), session.navigationState.stack)
        assertEquals(listOf("muscle"), session.stateStore.getChoiceAnswer("goal"))
        assertEquals(listOf("yearly"), session.stateStore.getChoiceAnswer("cycle"))

        // Explicit empty selection must never be overwritten back to default.
        session.applyNavigationAction(NavigationAction(type = "back"))
        session.setChoiceSelection("goal", emptyList())
        session.persistActiveScreenDefaults()
        assertEquals(emptyList<String>(), session.stateStore.getChoiceAnswer("goal"))
    }

    @Test
    fun `forward navigate enforces gates while openSheet back close dismissSheet and waits-false bypass`() {
        val flow = ResolvedFlowDecoder.decode(
            """
            {
              "type": "Flow",
              "schemaVersion": "1.0",
              "compilerDigest": "b3-gate-nav",
              "minSdkVersion": "0.0.1",
              "id": "gate_nav_flow",
              "language": "tr",
              "direction": "ltr",
              "entry": "form",
              "screens": [
                {
                  "type": "Screen",
                  "id": "form",
                  "body": {
                    "type": "ScreenBody",
                    "child": {
                      "type": "Column",
                      "children": [
                        { "type": "TextField", "name": "email", "inputType": "email", "required": true },
                        {
                          "type": "Button",
                          "testTag": "help_btn",
                          "waits": true,
                          "onTap": { "type": "openSheet", "screen": "help_sheet" },
                          "child": { "type": "Text", "text": [{ "type": "literal", "value": "Help" }] }
                        },
                        {
                          "type": "Button",
                          "testTag": "continue_btn",
                          "onTap": { "type": "navigate", "screen": "next" },
                          "child": { "type": "Text", "text": [{ "type": "literal", "value": "Continue" }] }
                        },
                        {
                          "type": "Button",
                          "testTag": "skip_btn",
                          "waits": false,
                          "onTap": { "type": "navigate", "screen": "next", "stack": "push" },
                          "child": { "type": "Text", "text": [{ "type": "literal", "value": "Skip" }] }
                        }
                      ]
                    }
                  }
                },
                { "type": "Screen", "id": "help_sheet", "presentation": "bottomSheet" },
                { "type": "Screen", "id": "next" }
              ]
            }
            """.trimIndent(),
        )

        val session = ScreenPresentationSession.local(flow)
        // Public navigate is blocked when required gate fails.
        val blocked = session.applyNavigationAction(NavigationAction(type = "navigate", screen = "next"))
        assertTrue(blocked is NavigationStepResult.Failure)
        assertEquals(listOf("form"), session.navigationState.stack)
        assertEquals("Bu alan zorunludur", session.fieldErrors["email"])

        // openSheet, dismissSheet, back, and close are never blocked by gates.
        val opened = session.applyNavigationAction(NavigationAction(type = "openSheet", screen = "help_sheet"))
        assertTrue(opened is NavigationStepResult.Success)
        assertEquals("help_sheet", session.navigationState.sheet)
        assertTrue(session.dismissSheet() is NavigationStepResult.Success)
        assertNull(session.navigationState.sheet)

        // Rendered help_btn and skip_btn must not be blocked or carry gate stateDescription.
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        controller.get().setContent {
            FlowView(session = session, isDarkOverride = false, directionOverride = ScreenTextDirection.LTR)
        }
        measureAndLayout(controller)
        val root = findRootForTest(controller.get().window.decorView)!!
        val nodes = collectSemanticsNodes(root.semanticsOwner.unmergedRootSemanticsNode)
        val helpNode = nodes.first { it.config.getOrNull(SemanticsProperties.TestTag) == "help_btn" }
        val skipNode = nodes.first { it.config.getOrNull(SemanticsProperties.TestTag) == "skip_btn" }
        assertNull(helpNode.config.getOrNull(SemanticsProperties.StateDescription))
        assertNull(skipNode.config.getOrNull(SemanticsProperties.StateDescription))

        val continueNode = nodes.first { it.config.getOrNull(SemanticsProperties.TestTag) == "continue_btn" }
        assertEquals("Devam etmek için zorunlu alanları doldurun", continueNode.config.getOrNull(SemanticsProperties.StateDescription))
        continueNode.config[SemanticsActions.OnClick].action!!.invoke()
        assertEquals(listOf("form"), session.navigationState.stack)

        skipNode.config[SemanticsActions.OnClick].action?.invoke()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf("form", "next"), session.navigationState.stack)

        assertTrue(session.applyNavigationAction(NavigationAction(type = "back")) is NavigationStepResult.Success)
        assertEquals(listOf("form"), session.navigationState.stack)
        assertTrue(session.applyNavigationAction(NavigationAction(type = "close")) is NavigationStepResult.Success)
        assertTrue(session.isDismissed)
    }

    @Test
    fun `rendered Slider TalkBack SetProgress steps across partial max and rejects malformed bounds`() {
        val validSlider = ScreenNode(
            type = "Slider",
            properties = Json.parseToJsonElement(
                """{"name":"goal_days","min":0,"max":10,"step":3,"defaultValue":0,"accessibilityLabel":"Goal"}""",
            ).jsonObject,
        )
        val store = FlowStateStore()
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        controller.get().setContent {
            StandaloneNodePreview(
                node = validSlider,
                direction = ScreenTextDirection.LTR,
                isDark = false,
                stateStore = store,
                actionRouter = null,
            )
        }
        measureAndLayout(controller)
        val root = findRootForTest(controller.get().window.decorView)!!
        val sliderNode = collectSemanticsNodes(root.semanticsOwner.unmergedRootSemanticsNode)
            .first { it.config.contains(SemanticsActions.SetProgress) }
        val setProgress = sliderNode.config[SemanticsActions.SetProgress].action!!
        assertTrue(setProgress.invoke(0.5f))
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals(3.0, store.getNumberAnswer("goal_days")!!, 0.0)

        // Malformed slider (inverted bounds) must render nothing instead of fabricating a range.
        val badSlider = ScreenNode(
            type = "Slider",
            properties = Json.parseToJsonElement("""{"name":"bad","min":10,"max":5,"step":1}""").jsonObject,
        )
        val badController = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        badController.get().setContent {
            StandaloneNodePreview(
                node = badSlider,
                direction = ScreenTextDirection.LTR,
                isDark = false,
                stateStore = FlowStateStore(),
                actionRouter = null,
            )
        }
        measureAndLayout(badController)
        val badRoot = findRootForTest(badController.get().window.decorView)!!
        assertTrue(
            collectSemanticsNodes(badRoot.semanticsOwner.unmergedRootSemanticsNode)
                .none { it.config.contains(SemanticsActions.SetProgress) },
        )
    }

    @Test
    fun `single choice advance targeting flow emits FlowRequested`() {
        val events = mutableListOf<ScreenEvent>()
        val flow = ResolvedFlowDecoder.decode(
            """
            {
              "type": "Flow",
              "schemaVersion": "1.0",
              "compilerDigest": "b3-choice-flow-advance",
              "minSdkVersion": "0.0.1",
              "id": "choice_flow_advance",
              "language": "en",
              "direction": "ltr",
              "entry": "q1",
              "screens": [
                {
                  "type": "Screen",
                  "id": "q1",
                  "body": {
                    "type": "ScreenBody",
                    "child": {
                      "type": "ChoiceGroup",
                      "name": "path",
                      "select": "one",
                      "children": [
                        {
                          "type": "Choice",
                          "value": "pro",
                          "role": "radio",
                          "advance": {
                            "type": "navigate",
                            "routes": [{ "flow": "onboarding_done" }]
                          },
                          "child": { "type": "Text", "text": [{ "type": "literal", "value": "Go Pro" }] }
                        }
                      ]
                    }
                  }
                }
              ]
            }
            """.trimIndent(),
        )
        val session = ScreenPresentationSession.local(flow = flow, onEvent = { events.add(it) })
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        controller.get().setContent {
            FlowView(session = session, isDarkOverride = false, directionOverride = ScreenTextDirection.LTR)
        }
        measureAndLayout(controller)
        val root = findRootForTest(controller.get().window.decorView)!!
        val choiceNode = collectSemanticsNodes(root.semanticsOwner.unmergedRootSemanticsNode)
            .first { it.config.contains(SemanticsActions.OnClick) && it.config.contains(SemanticsProperties.Selected) }
        assertTrue(choiceNode.config[SemanticsActions.OnClick].action!!.invoke())
        assertEquals(listOf("pro"), session.stateStore.getChoiceAnswer("path"))
        assertEquals(listOf<ScreenEvent>(ScreenEvent.FlowRequested("onboarding_done")), events)
    }

    @Test
    fun `TextField sets ImeAction Done for single-line and dark mode Picker menu uses dark palette tokens`() {
        assertEquals(
            androidx.compose.ui.text.input.ImeAction.Done,
            resolveTextFieldKeyboardOptions("text", multiline = false).imeAction,
        )
        assertEquals(
            androidx.compose.ui.text.input.ImeAction.Done,
            resolveTextFieldKeyboardOptions("email", multiline = false).imeAction,
        )
        assertEquals(
            androidx.compose.ui.text.input.ImeAction.Done,
            resolveTextFieldKeyboardOptions("number", multiline = false).imeAction,
        )
        assertEquals(
            androidx.compose.ui.text.input.ImeAction.Default,
            resolveTextFieldKeyboardOptions("text", multiline = true).imeAction,
        )

        val dark = pickerMenuPalette(isDark = true)
        val light = pickerMenuPalette(isDark = false)
        assertEquals(androidx.compose.ui.graphics.Color.White, dark.textColor)
        assertEquals(androidx.compose.ui.graphics.Color(0xFF1C1C1E), dark.containerColor)
        assertEquals(androidx.compose.ui.graphics.Color(0xFF1C1C1E), dark.menuContainerColor)
        assertEquals(androidx.compose.ui.graphics.Color.Black, light.textColor)
        assertEquals(androidx.compose.ui.graphics.Color.White, light.menuContainerColor)

        val pickerNode = ScreenNode(
            type = "Picker",
            properties = Json.parseToJsonElement(
                """
                {
                  "variant": "menu",
                  "name": "plan",
                  "label": "Plan",
                  "defaultValue": "pro",
                  "options": [
                    { "value": "free", "label": "Free" },
                    { "value": "pro", "label": "Pro" }
                  ]
                }
                """.trimIndent(),
            ).jsonObject,
        )
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        controller.get().setContent {
            StandaloneNodePreview(
                node = pickerNode,
                direction = ScreenTextDirection.LTR,
                isDark = true,
                stateStore = FlowStateStore(),
                actionRouter = null,
            )
        }
        measureAndLayout(controller)
        val root = findRootForTest(controller.get().window.decorView)!!
        val texts = collectSemanticsNodes(root.semanticsOwner.unmergedRootSemanticsNode)
            .flatMap { it.config.getOrNull(SemanticsProperties.EditableText)?.let { e -> listOf(e.text) }.orEmpty() }
        assertTrue("Expected selected dark Picker menu label 'Pro', got $texts", texts.contains("Pro"))
    }

    private fun measureAndLayout(controller: org.robolectric.android.controller.ActivityController<ComponentActivity>) {
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        val decor = controller.get().window.decorView
        val wSpec = android.view.View.MeasureSpec.makeMeasureSpec(1080, android.view.View.MeasureSpec.EXACTLY)
        val hSpec = android.view.View.MeasureSpec.makeMeasureSpec(1920, android.view.View.MeasureSpec.AT_MOST)
        decor.measure(wSpec, hSpec)
        decor.layout(0, 0, 1080, decor.measuredHeight)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    private fun findRootForTest(view: android.view.View): RootForTest? {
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
}
