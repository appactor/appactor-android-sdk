package com.appactor.ui

import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.appactor.screens.FlowStateStore
import com.appactor.screens.NavigationAction
import com.appactor.screens.ResolvedFlowDecoder
import com.appactor.screens.ScreenNode
import com.appactor.screens.ScreenTextDirection
import com.appactor.screens.StateVarDeclaration
import com.appactor.screens.StateVarType
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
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
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AppActorUiContainersAndCountersTest {

    @Test
    fun `looping carousel composes only the current page and its two neighbors`() {
        val carousel = ScreenNode(
            type = "Carousel",
            properties = mapOf("loop" to JsonPrimitive(true)),
            children = List(12) { index ->
                ScreenNode(
                    type = "Page",
                    child = ScreenNode(type = "Button", properties = mapOf("testTag" to JsonPrimitive("slide-$index"))),
                )
            },
        )
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            controller.get().setContent { AppActorUI.AppActorNodePreview(carousel) }
            measureAndLayout(controller)
            val root = findRootForTest(controller.get().window.decorView)!!
            val tags = collectSemanticsNodes(root.semanticsOwner.unmergedRootSemanticsNode)
                .mapNotNull { it.config.getOrNull(SemanticsProperties.TestTag) }
            assertEquals(listOf("slide-0", "slide-1", "slide-11"), tags.sorted())
        } finally {
            controller.pause().stop().destroy()
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(32, TimeUnit.MILLISECONDS)
        }
    }

    @Test
    fun `scroll grid and wrap expose their accessibility labels once`() {
        val types = listOf("HScroll", "Grid", "Wrap")
        val column = ScreenNode(type = "Column", children = types.map {
            ScreenNode(type = it, properties = mapOf("accessibilityLabel" to JsonPrimitive("$it label")))
        })
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            controller.get().setContent { AppActorUI.AppActorNodePreview(column) }
            measureAndLayout(controller)
            val root = findRootForTest(controller.get().window.decorView)!!
            val labels = collectSemanticsNodes(root.semanticsOwner.unmergedRootSemanticsNode)
                .flatMap { it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() }
            assertEquals(types.map { "$it label" }, labels)
        } finally {
            controller.pause().stop().destroy()
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(32, TimeUnit.MILLISECONDS)
        }
    }

    @Test
    fun `carousel tracks stable identity handles boundaries and loop and restores page on back`() {
        val flow = ResolvedFlowDecoder.decode(
            """
            {
              "type": "Flow",
              "schemaVersion": "1.0",
              "compilerDigest": "b4-carousel",
              "minSdkVersion": "0.0.1",
              "id": "carousel_flow",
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
                          "type": "Carousel",
                          "id": "hero",
                          "nodeId": "hero_node",
                          "accessibilityLabel": "Highlights",
                          "children": [
                            { "type": "Page", "child": { "type": "Text", "testTag": "p0", "text": [{ "type": "literal", "value": "Alpha" }] } },
                            { "type": "Page", "child": { "type": "Text", "testTag": "p1", "text": [{ "type": "literal", "value": "Beta" }] } },
                            { "type": "Page", "child": { "type": "Text", "testTag": "p2", "text": [{ "type": "literal", "value": "Gamma" }] } }
                          ]
                        },
                        {
                          "type": "Carousel",
                          "id": "loop_hero",
                          "nodeId": "loop_node",
                          "loop": true,
                          "accessibilityLabel": "Looping Highlights",
                          "children": [
                            { "type": "Page", "child": { "type": "Text", "text": [{ "type": "literal", "value": "One" }] } },
                            { "type": "Page", "child": { "type": "Text", "text": [{ "type": "literal", "value": "Two" }] } }
                          ]
                        }
                      ]
                    }
                  }
                },
                { "type": "Screen", "id": "s2" }
              ]
            }
            """.trimIndent(),
        )

        val session = ScreenPresentationSession.local(flow)
        // Non-looping boundaries clamp cleanly at 0 and 2.
        assertTrue(session.handleCarouselAction("previousPage", "hero"))
        assertEquals(0, session.carouselPage("s1:hero_node"))
        assertTrue(session.handleCarouselAction("nextPage", "hero"))
        assertTrue(session.handleCarouselAction("nextPage", "hero"))
        assertEquals(2, session.carouselPage("s1:hero_node"))
        assertTrue(session.handleCarouselAction("nextPage", "hero"))
        assertEquals(2, session.carouselPage("s1:hero_node"))

        // Looping carousel wraps in both directions.
        assertTrue(session.handleCarouselAction("previousPage", "loop_hero"))
        assertEquals(1, session.carouselPage("s1:loop_node"))
        assertTrue(session.handleCarouselAction("nextPage", "loop_hero"))
        assertEquals(0, session.carouselPage("s1:loop_node"))

        // Push s2 and return via back: page index restores to 2 and inactive pages are hidden from semantics.
        session.applyNavigationAction(NavigationAction(type = "navigate", screen = "s2", stack = "push"))
        assertEquals(listOf("s1", "s2"), session.navigationState.stack)
        session.applyNavigationAction(NavigationAction(type = "back"))
        assertEquals(listOf("s1"), session.navigationState.stack)
        assertEquals(2, session.carouselPage("s1:hero_node"))

        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        controller.get().setContent {
            FlowView(session = session, isDarkOverride = false, directionOverride = ScreenTextDirection.LTR)
        }
        measureAndLayout(controller)
        val root = findRootForTest(controller.get().window.decorView)!!
        val nodes = collectSemanticsNodes(root.semanticsOwner.rootSemanticsNode)
        val testTags = nodes.mapNotNull { it.config.getOrNull(SemanticsProperties.TestTag) }
        assertTrue(testTags.contains("p2"))
        assertFalse(testTags.contains("p0"))
        assertFalse(testTags.contains("p1"))
    }

    @Test
    fun `tabs preserve stable identity across locale changes and exclude hidden tabs from semantics`() {
        fun buildFlow(english: Boolean) = ResolvedFlowDecoder.decode(
            """
            {
              "type": "Flow",
              "schemaVersion": "1.0",
              "compilerDigest": "b4-tabs",
              "minSdkVersion": "0.0.1",
              "id": "tabs_flow",
              "language": "${if (english) "en" else "tr"}",
              "direction": "ltr",
              "entry": "plans",
              "screens": [
                {
                  "type": "Screen",
                  "id": "plans",
                  "body": {
                    "type": "ScreenBody",
                    "child": {
                      "type": "Tabs",
                      "id": "plan_tabs",
                      "nodeId": "plan_tabs",
                      "accessibilityLabel": "Plans",
                      "opens": 0,
                      "children": [
                        { "type": "Tab", "nodeId": "tab_basic", "title": "${if (english) "Basic" else "Temel"}", "testTag": "t_basic", "child": { "type": "Text", "testTag": "body_basic", "text": [{ "type": "literal", "value": "Basic Body" }] } },
                        { "type": "Tab", "nodeId": "tab_pro", "title": "${if (english) "Pro" else "Profesyonel"}", "testTag": "t_pro", "child": { "type": "Text", "testTag": "body_pro", "text": [{ "type": "literal", "value": "Pro Body" }] } }
                      ]
                    }
                  }
                }
              ]
            }
            """.trimIndent(),
        )

        val trSession = ScreenPresentationSession.local(buildFlow(english = false))
        val trController = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        trController.get().setContent {
            FlowView(session = trSession, isDarkOverride = false, directionOverride = ScreenTextDirection.LTR)
        }
        measureAndLayout(trController)
        val trRoot = findRootForTest(trController.get().window.decorView)!!
        val trNodes = collectSemanticsNodes(trRoot.semanticsOwner.unmergedRootSemanticsNode)
        val proTab = trNodes.first { it.config.getOrNull(SemanticsProperties.TestTag) == "t_pro" }
        assertEquals(Role.Tab, proTab.config.getOrNull(SemanticsProperties.Role))
        assertEquals(false, proTab.config.getOrNull(SemanticsProperties.Selected))

        // Select second tab ("tab_pro").
        proTab.config[SemanticsActions.OnClick].action?.invoke()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals("tab_pro", trSession.activeTab("plans:plan_tabs"))

        // Re-render with translated English titles carrying the same session state key.
        val enSession = ScreenPresentationSession.local(buildFlow(english = true))
        enSession.setActiveTab("plans:plan_tabs", trSession.activeTab("plans:plan_tabs")!!)
        val enController = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        enController.get().setContent {
            FlowView(session = enSession, isDarkOverride = false, directionOverride = ScreenTextDirection.LTR)
        }
        measureAndLayout(enController)
        val enRoot = findRootForTest(enController.get().window.decorView)!!
        val enNodes = collectSemanticsNodes(enRoot.semanticsOwner.unmergedRootSemanticsNode)
        val enProTab = enNodes.first { it.config.getOrNull(SemanticsProperties.TestTag) == "t_pro" }
        assertEquals(true, enProTab.config.getOrNull(SemanticsProperties.Selected))
        val enMergedTags = collectSemanticsNodes(enRoot.semanticsOwner.rootSemanticsNode)
            .mapNotNull { it.config.getOrNull(SemanticsProperties.TestTag) }
        assertTrue(enMergedTags.contains("body_pro"))
        assertFalse(enMergedTags.contains("body_basic"))
    }

    @Test
    fun `accordion persists session expand state and excludes collapsed content from semantics`() {
        val flow = ResolvedFlowDecoder.decode(
            """
            {
              "type": "Flow",
              "schemaVersion": "1.0",
              "compilerDigest": "b4-accordion",
              "minSdkVersion": "0.0.1",
              "id": "acc_flow",
              "language": "tr",
              "direction": "ltr",
              "entry": "faq",
              "screens": [
                {
                  "type": "Screen",
                  "id": "faq",
                  "body": {
                    "type": "ScreenBody",
                    "child": {
                      "type": "Accordion",
                      "nodeId": "faq_1",
                      "title": "Billing FAQ",
                      "defaultExpanded": false,
                      "child": {
                        "type": "Text",
                        "testTag": "secret_answer",
                        "text": [{ "type": "literal", "value": "Hidden until expanded" }]
                      }
                    }
                  }
                }
              ]
            }
            """.trimIndent(),
        )

        val session = ScreenPresentationSession.local(flow)
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        controller.get().setContent {
            FlowView(session = session, isDarkOverride = false, directionOverride = ScreenTextDirection.LTR)
        }
        measureAndLayout(controller)
        val root = findRootForTest(controller.get().window.decorView)!!
        val collapsedNodes = collectSemanticsNodes(root.semanticsOwner.unmergedRootSemanticsNode)
        assertTrue(collapsedNodes.none { it.config.getOrNull(SemanticsProperties.TestTag) == "secret_answer" })

        val headerNode = collapsedNodes.first { it.config.getOrNull(SemanticsProperties.Role) == Role.Button }
        assertEquals("Daraltıldı", headerNode.config.getOrNull(SemanticsProperties.StateDescription))

        headerNode.config[SemanticsActions.OnClick].action?.invoke()
        measureAndLayout(controller)
        assertTrue(session.isAccordionExpanded("faq:faq_1"))

        val expandedNodes = collectSemanticsNodes(root.semanticsOwner.unmergedRootSemanticsNode)
        val expandedHeader = expandedNodes.first { it.config.getOrNull(SemanticsProperties.Role) == Role.Button }
        assertEquals("Genişletildi", expandedHeader.config.getOrNull(SemanticsProperties.StateDescription))
        assertTrue(expandedNodes.any { it.config.getOrNull(SemanticsProperties.TestTag) == "secret_answer" })

        // Recreate Activity with the same session (simulating rotation): expanded state survives.
        val recreated = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        recreated.get().setContent {
            FlowView(session = session, isDarkOverride = false, directionOverride = ScreenTextDirection.LTR)
        }
        measureAndLayout(recreated)
        val recreatedRoot = findRootForTest(recreated.get().window.decorView)!!
        val recreatedNodes = collectSemanticsNodes(recreatedRoot.semanticsOwner.unmergedRootSemanticsNode)
        assertTrue(recreatedNodes.any { it.config.getOrNull(SemanticsProperties.TestTag) == "secret_answer" })
    }

    @Test
    fun `countdown anchors to monotonic clock survives rotation and fires completion strictly once`() {
        val fakeElapsed = AtomicLong(1_000L)
        val fakeWall = AtomicLong(1_700_000_000_000L)
        val completionCalls = AtomicInteger(0)

        // Pure formatting & ceil rounding checks.
        assertEquals("02:14:05", CountdownMath.formatDigits("hms", 8_045L, 2))
        assertEquals("100:00:00", CountdownMath.formatDigits("hms", 360_000L, 3))
        assertEquals("099:59:59", CountdownMath.formatDigits("hms", 359_999L, 3))
        assertEquals("01:02:03:04", CountdownMath.formatDigits("dhms", 93_784L, 2))
        assertEquals("05:01", CountdownMath.formatDigits("ms", 301L, 2))
        assertEquals(1L, CountdownMath.remainingSecondsFromMs(1L))
        assertEquals(0L, CountdownMath.remainingSecondsFromMs(0L))

        val flow = ResolvedFlowDecoder.decode(
            """
            {
              "type": "Flow",
              "schemaVersion": "1.0",
              "compilerDigest": "b4-countdown",
              "minSdkVersion": "0.0.1",
              "id": "cd_flow",
              "language": "en",
              "direction": "ltr",
              "entry": "offer",
              "screens": [
                {
                  "type": "Screen",
                  "id": "offer",
                  "body": {
                    "type": "ScreenBody",
                    "child": {
                      "type": "Countdown",
                      "nodeId": "deal_timer",
                      "until": 1700000010,
                      "format": "hms",
                      "accessibilityLabel": "Offer timer",
                      "onComplete": { "type": "offerExpired" }
                    }
                  }
                }
              ]
            }
            """.trimIndent(),
        )

        val session = ScreenPresentationSession(
            presentationId = "cd-test",
            flow = flow,
            prepared = null,
            ownerApiKey = null,
            actionRouter = { action, _ ->
                if (action["type"] == JsonPrimitive("offerExpired")) {
                    completionCalls.incrementAndGet()
                }
            },
            elapsedMsProvider = { fakeElapsed.get() },
            wallClockMsProvider = { fakeWall.get() },
        )
        session.setLifecycleState(visible = true, backgrounded = false, covered = false)

        val sig = CountdownMath.targetSignature(1700000010.0, null)
        val anchor1 = session.countdownAnchorFor("offer:deal_timer", sig, "hms", 1700000010.0, null)
        assertEquals(10_000L, session.remainingCountdownMs(anchor1))

        // Wall clock jumps backwards by 1 hour; monotonic clock advances 3s -> countdown MUST be 7s.
        fakeWall.addAndGet(-3_600_000L)
        fakeElapsed.addAndGet(3_000L)
        val anchor2 = session.countdownAnchorFor("offer:deal_timer", sig, "hms", 1700000010.0, null)
        assertEquals(anchor1, anchor2)
        assertEquals(7_000L, session.remainingCountdownMs(anchor2))

        // Advance monotonic clock past end and compose twice (simulating rotation).
        fakeElapsed.addAndGet(8_000L)
        assertEquals(0L, session.remainingCountdownMs(anchor2))

        val c1 = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        c1.get().setContent {
            FlowView(session = session, isDarkOverride = false, directionOverride = ScreenTextDirection.LTR)
        }
        measureAndLayout(c1)
        val r1 = findRootForTest(c1.get().window.decorView)!!
        val timerNode = collectSemanticsNodes(r1.semanticsOwner.rootSemanticsNode)
            .first { it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Offer timer") == true }
        assertNull(timerNode.config.getOrNull(SemanticsProperties.LiveRegion))
        assertEquals(1, completionCalls.get())

        val c2 = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        c2.get().setContent {
            FlowView(session = session, isDarkOverride = false, directionOverride = ScreenTextDirection.LTR)
        }
        measureAndLayout(c2)
        // Must NOT fire a second time after rotation/recomposition.
        assertEquals(1, completionCalls.get())
    }

    @Test
    fun `progress bar clamps finite and non finite values evaluates expressions and exposes range semantics`() {
        val store = FlowStateStore(
            listOf(
                StateVarDeclaration("step", StateVarType.NUMBER, JsonPrimitive(3)),
                StateVarDeclaration("total", StateVarType.NUMBER, JsonPrimitive(4)),
            ),
        )

        // Clamping & non-finite safety.
        assertEquals(0f, ProgressBarMath.clampFraction(Double.NaN, 0.0, 1.0), 0.0001f)
        assertEquals(0f, ProgressBarMath.clampFraction(Double.POSITIVE_INFINITY, 0.0, 1.0), 0.0001f)
        assertEquals(0f, ProgressBarMath.clampFraction(-0.5, 0.0, 1.0), 0.0001f)
        assertEquals(1f, ProgressBarMath.clampFraction(1.8, 0.0, 1.0), 0.0001f)
        assertEquals(0.5f, ProgressBarMath.clampFraction(50.0, 0.0, 100.0), 0.0001f)

        val exprProps = Json.parseToJsonElement("""{"value":"{step / total}"}""").jsonObject
        assertEquals(0.75, ProgressBarMath.resolveRawValue(exprProps, store), 0.0001)

        val barNode = ScreenNode(
            type = "ProgressBar",
            properties = Json.parseToJsonElement(
                """{"value":"{step / total}","height":6,"accessibilityLabel":"Step progress"}""",
            ).jsonObject,
        )
        val c = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        c.get().setContent {
            StandaloneNodePreview(
                node = barNode,
                direction = ScreenTextDirection.RTL,
                isDark = false,
                stateStore = store,
                actionRouter = null,
            )
        }
        measureAndLayout(c)
        val root = findRootForTest(c.get().window.decorView)!!
        val barSem = collectSemanticsNodes(root.semanticsOwner.unmergedRootSemanticsNode)
            .firstOrNull { it.config.getOrNull(SemanticsProperties.ProgressBarRangeInfo) != null }
        assertNotNull(barSem)
        assertEquals(
            ProgressBarRangeInfo(current = 0.75f, range = 0f..1f),
            barSem!!.config.getOrNull(SemanticsProperties.ProgressBarRangeInfo),
        )

        // Decorative mode clears semantics for <Sequence>.
        val decoController = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        decoController.get().setContent {
            RenderProgressBar(
                node = barNode,
                context = NodeRenderContext(
                    screenId = "preview",
                    path = "seq.bar",
                    isDark = false,
                    stateStore = store,
                    session = null,
                    actionRouter = null,
                ),
                extra = Modifier,
                decorative = true,
            )
        }
        measureAndLayout(decoController)
        val decoRoot = findRootForTest(decoController.get().window.decorView)!!
        assertTrue(
            collectSemanticsNodes(decoRoot.semanticsOwner.unmergedRootSemanticsNode)
                .none { it.config.getOrNull(SemanticsProperties.ProgressBarRangeInfo) != null },
        )

        // Node prop decorative=true also clears semantics when rendered through NodeRenderer.
        val decoPropNode = ScreenNode(
            type = "ProgressBar",
            properties = Json.parseToJsonElement(
                """{"value":0.5,"height":6,"decorative":true,"accessibilityLabel":"Hidden bar"}""",
            ).jsonObject,
        )
        val decoPropController = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        decoPropController.get().setContent {
            StandaloneNodePreview(
                node = decoPropNode,
                direction = ScreenTextDirection.LTR,
                isDark = false,
                stateStore = store,
                actionRouter = null,
            )
        }
        measureAndLayout(decoPropController)
        val decoPropRoot = findRootForTest(decoPropController.get().window.decorView)!!
        assertTrue(
            collectSemanticsNodes(decoPropRoot.semanticsOwner.rootSemanticsNode)
                .none { it.config.getOrNull(SemanticsProperties.ProgressBarRangeInfo) != null },
        )
    }

    @Test
    fun `carousel swipe 0 to 1 to 0 updates session state indicators and active page`() {
        val flow = ResolvedFlowDecoder.decode(
            """
            {
              "type": "Flow",
              "schemaVersion": "1.0",
              "compilerDigest": "b4-swipe",
              "minSdkVersion": "0.0.1",
              "id": "swipe_flow",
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
                      "type": "Carousel",
                      "id": "hero",
                      "nodeId": "hero_swipe",
                      "accessibilityLabel": "Swipe deck",
                      "children": [
                        { "type": "Page", "child": { "type": "Text", "testTag": "p0", "text": [{ "type": "literal", "value": "Page Zero" }] } },
                        { "type": "Page", "child": { "type": "Text", "testTag": "p1", "text": [{ "type": "literal", "value": "Page One" }] } },
                        { "type": "Page", "child": { "type": "Text", "testTag": "p2", "text": [{ "type": "literal", "value": "Page Two" }] } }
                      ]
                    }
                  }
                }
              ]
            }
            """.trimIndent(),
        )

        val session = ScreenPresentationSession.local(flow)
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        controller.get().setContent {
            FlowView(session = session, isDarkOverride = false, directionOverride = ScreenTextDirection.LTR)
        }
        measureAndLayout(controller)
        val decor = controller.get().window.decorView
        val root = findRootForTest(decor)!!

        // Swipe 0 -> 1 (drag left).
        val p0Bounds = collectSemanticsNodes(root.semanticsOwner.rootSemanticsNode)
            .first { it.config.getOrNull(SemanticsProperties.TestTag) == "p0" }
            .boundsInRoot
        val composeView = root as android.view.View
        val swipeY = p0Bounds.center.y.coerceAtLeast(10f)
        dispatchHorizontalSwipe(composeView, startX = 950f, endX = 50f, y = swipeY)
        settleFrames(controller, steps = 40)
        assertEquals(1, session.carouselPage("s1:hero_swipe"))
        var nodes = collectSemanticsNodes(root.semanticsOwner.rootSemanticsNode)
        var tags = nodes.mapNotNull { it.config.getOrNull(SemanticsProperties.TestTag) }
        assertTrue("Expected p1 active after 0->1 swipe, got $tags", tags.contains("p1"))
        assertFalse(tags.contains("p0"))
        assertTrue(nodes.any { it.config.getOrNull(SemanticsProperties.StateDescription) == "2 / 3" })

        // Swipe 1 -> 0 (drag right).
        dispatchHorizontalSwipe(composeView, startX = 100f, endX = 1000f, y = swipeY)
        settleFrames(controller, steps = 40)
        assertEquals(0, session.carouselPage("s1:hero_swipe"))
        nodes = collectSemanticsNodes(root.semanticsOwner.rootSemanticsNode)
        tags = nodes.mapNotNull { it.config.getOrNull(SemanticsProperties.TestTag) }
        assertTrue("Expected p0 active after 1->0 swipe, got $tags", tags.contains("p0"))
        assertFalse(tags.contains("p1"))
        assertTrue(nodes.any { it.config.getOrNull(SemanticsProperties.StateDescription) == "1 / 3" })
    }

    @Test
    fun `carousel respects nonzero initial stateVar with session and wraps looping swipes`() {
        assertEquals(499_997, nearestVirtualCarouselPage(499_998, 2, 3, 1_000_000))
        assertEquals(499_998, nearestVirtualCarouselPage(499_997, 0, 3, 1_000_000))

        val flow = ResolvedFlowDecoder.decode(
            """
            {
              "type": "Flow",
              "schemaVersion": "1.0",
              "compilerDigest": "b4-statevar",
              "minSdkVersion": "0.0.1",
              "id": "sv_flow",
              "language": "en",
              "direction": "ltr",
              "entry": "s1",
              "state": [
                { "name": "slide", "type": "number", "default": 1 }
              ],
              "screens": [
                {
                  "type": "Screen",
                  "id": "s1",
                  "body": {
                    "type": "ScreenBody",
                    "child": {
                      "type": "Carousel",
                      "id": "hero",
                      "nodeId": "hero_sv",
                      "stateVar": "slide",
                      "loop": true,
                      "accessibilityLabel": "Looping deck",
                      "children": [
                        { "type": "Page", "child": { "type": "Text", "testTag": "p0", "text": [{ "type": "literal", "value": "Zero" }] } },
                        { "type": "Page", "child": { "type": "Text", "testTag": "p1", "text": [{ "type": "literal", "value": "One" }] } },
                        { "type": "Page", "child": { "type": "Text", "testTag": "p2", "text": [{ "type": "literal", "value": "Two" }] } }
                      ]
                    }
                  }
                }
              ]
            }
            """.trimIndent(),
        )

        val session = ScreenPresentationSession.local(flow)
        assertNull(session.savedCarouselPage("s1:hero_sv"))

        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        controller.get().setContent {
            FlowView(session = session, isDarkOverride = false, directionOverride = ScreenTextDirection.LTR)
        }
        measureAndLayout(controller)
        val decor = controller.get().window.decorView
        val root = findRootForTest(decor)!!
        var nodes = collectSemanticsNodes(root.semanticsOwner.rootSemanticsNode)
        var tags = nodes.mapNotNull { it.config.getOrNull(SemanticsProperties.TestTag) }
        assertTrue("Expected initial stateVar page p1 active, got $tags", tags.contains("p1"))
        assertFalse(tags.contains("p0"))
        assertTrue(nodes.any { it.config.getOrNull(SemanticsProperties.StateDescription) == "2 / 3" })

        // Action nextPage agrees with initial stateVar (1 -> 2).
        assertTrue(session.handleCarouselAction("nextPage", "hero"))
        assertEquals(2, session.carouselPage("s1:hero_sv"))
        settleFrames(controller, steps = 20)
        nodes = collectSemanticsNodes(root.semanticsOwner.rootSemanticsNode)
        tags = nodes.mapNotNull { it.config.getOrNull(SemanticsProperties.TestTag) }
        assertTrue("Expected p2 active after nextPage from stateVar=1, got $tags", tags.contains("p2"))

        // Swipe forward past last page (2 -> 0) on loop=true.
        val p2Bounds = collectSemanticsNodes(root.semanticsOwner.rootSemanticsNode)
            .first { it.config.getOrNull(SemanticsProperties.TestTag) == "p2" }
            .boundsInRoot
        val loopComposeView = root as android.view.View
        val loopSwipeY = p2Bounds.center.y.coerceAtLeast(10f)
        dispatchHorizontalSwipe(loopComposeView, startX = 950f, endX = 50f, y = loopSwipeY)
        settleFrames(controller, steps = 40)
        assertEquals(0, session.carouselPage("s1:hero_sv"))
        nodes = collectSemanticsNodes(root.semanticsOwner.rootSemanticsNode)
        tags = nodes.mapNotNull { it.config.getOrNull(SemanticsProperties.TestTag) }
        assertTrue("Expected wrapped p0 after swiping past last page, got $tags", tags.contains("p0"))

        // Swipe backward past first page (0 -> 2) on loop=true.
        dispatchHorizontalSwipe(loopComposeView, startX = 100f, endX = 1000f, y = loopSwipeY)
        settleFrames(controller, steps = 40)
        assertEquals(2, session.carouselPage("s1:hero_sv"))
        nodes = collectSemanticsNodes(root.semanticsOwner.rootSemanticsNode)
        tags = nodes.mapNotNull { it.config.getOrNull(SemanticsProperties.TestTag) }
        assertTrue("Expected wrapped p2 after swiping backward from page 0, got $tags", tags.contains("p2"))
    }

    @Test
    fun `countdown pauses behind sheet backgrounded covered invisible and dismissed`() {
        val fakeElapsed = AtomicLong(1_000L)
        val fakeWall = AtomicLong(1_700_000_000_000L)
        val completionCalls = AtomicInteger(0)

        val flow = ResolvedFlowDecoder.decode(
            """
            {
              "type": "Flow",
              "schemaVersion": "1.0",
              "compilerDigest": "b4-cd-guard",
              "minSdkVersion": "0.0.1",
              "id": "cd_guard_flow",
              "language": "en",
              "direction": "ltr",
              "entry": "offer",
              "screens": [
                {
                  "type": "Screen",
                  "id": "offer",
                  "body": {
                    "type": "ScreenBody",
                    "child": {
                      "type": "Countdown",
                      "nodeId": "deal_timer",
                      "until": 1700000005,
                      "format": "ms",
                      "accessibilityLabel": "Offer timer",
                      "onComplete": { "type": "offerExpired" }
                    }
                  }
                },
                {
                  "type": "Screen",
                  "id": "details",
                  "presentation": "bottomSheet",
                  "body": {
                    "type": "ScreenBody",
                    "child": { "type": "Text", "text": [{ "type": "literal", "value": "Sheet" }] }
                  }
                }
              ]
            }
            """.trimIndent(),
        )

        val session = ScreenPresentationSession(
            presentationId = "cd-guard",
            flow = flow,
            prepared = null,
            ownerApiKey = null,
            actionRouter = { action, _ ->
                if (action["type"] == JsonPrimitive("offerExpired")) {
                    completionCalls.incrementAndGet()
                }
            },
            elapsedMsProvider = { fakeElapsed.get() },
            wallClockMsProvider = { fakeWall.get() },
        )
        // Start hidden (isVisible = false) and advance past deadline.
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        controller.get().setContent {
            FlowView(session = session, isDarkOverride = false, directionOverride = ScreenTextDirection.LTR)
        }
        fakeElapsed.addAndGet(6_000L)
        measureAndLayout(controller)
        assertEquals(0, completionCalls.get())

        // Backgrounded -> still must NOT fire.
        session.setLifecycleState(visible = true, backgrounded = true, covered = false)
        measureAndLayout(controller)
        assertEquals(0, completionCalls.get())

        // Covered -> still must NOT fire.
        session.setLifecycleState(visible = true, backgrounded = false, covered = true)
        measureAndLayout(controller)
        assertEquals(0, completionCalls.get())

        // Active, but parentActive=false (same LocalContentActive signal FlowView applies behind a sheet / inactive tab / carousel page).
        val coveredBySheetCalls = AtomicInteger(0)
        val sheetTestSession = ScreenPresentationSession(
            presentationId = "cd-behind-sheet",
            flow = flow,
            prepared = null,
            ownerApiKey = null,
            actionRouter = { action, _ ->
                if (action["type"] == JsonPrimitive("offerExpired")) {
                    coveredBySheetCalls.incrementAndGet()
                }
            },
            elapsedMsProvider = { fakeElapsed.get() },
            wallClockMsProvider = { fakeWall.get() },
        )
        sheetTestSession.setLifecycleState(visible = true, backgrounded = false, covered = false)
        val countdownNode = flow.screenById("offer")!!.body!!.child!!
        val contentActiveState = androidx.compose.runtime.mutableStateOf(false)
        val screenActiveState = androidx.compose.runtime.mutableStateOf(false)
        val cSheet = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        cSheet.get().setContent {
            androidx.compose.runtime.CompositionLocalProvider(LocalContentActive provides contentActiveState.value) {
                RenderCountdown(
                    node = countdownNode,
                    context = NodeRenderContext(
                        screenId = "offer",
                        path = "body.cd",
                        isDark = false,
                        stateStore = sheetTestSession.stateStore,
                        session = sheetTestSession,
                        isScreenActive = screenActiveState.value,
                        actionRouter = sheetTestSession.actionRouter,
                    ),
                    extra = Modifier,
                )
            }
        }
        measureAndLayout(cSheet)
        fakeElapsed.addAndGet(6_000L)
        measureAndLayout(cSheet)
        assertEquals(0, coveredBySheetCalls.get())
        screenActiveState.value = true
        measureAndLayout(cSheet)
        assertEquals(0, coveredBySheetCalls.get())
        screenActiveState.value = false
        contentActiveState.value = true
        measureAndLayout(cSheet)
        assertEquals(0, coveredBySheetCalls.get())
        screenActiveState.value = true
        measureAndLayout(cSheet)
        assertEquals(1, coveredBySheetCalls.get())

        // Main session becomes visible, foregrounded, and uncovered -> completion fires strictly once.
        session.setLifecycleState(visible = true, backgrounded = false, covered = false)
        measureAndLayout(controller)
        assertEquals(1, completionCalls.get())

        // Dismissed session never fires even before becoming visible.
        val dismissedCalls = AtomicInteger(0)
        val dismissedSession = ScreenPresentationSession(
            presentationId = "cd-dismissed",
            flow = flow,
            prepared = null,
            ownerApiKey = null,
            actionRouter = { _, _ -> dismissedCalls.incrementAndGet() },
            elapsedMsProvider = { fakeElapsed.get() },
            wallClockMsProvider = { fakeWall.get() },
        )
        dismissedSession.dismiss()
        val c2 = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        c2.get().setContent {
            FlowView(session = dismissedSession, isDarkOverride = false, directionOverride = ScreenTextDirection.LTR)
        }
        measureAndLayout(c2)
        assertEquals(0, dismissedCalls.get())
    }

    @Test
    fun `tabs reserve tallest height support sessionless package preview and fallback unavailable opens`() {
        val tabsNode = ScreenNode(
            type = "Tabs",
            properties = Json.parseToJsonElement(
                """{"nodeId":"height_tabs","opens":0}""",
            ).jsonObject,
            children = listOf(
                ScreenNode(
                    type = "Tab",
                    properties = Json.parseToJsonElement("""{"nodeId":"short_tab","title":"Short","testTag":"t_short"}""").jsonObject,
                    child = ScreenNode(
                        type = "Container",
                        properties = Json.parseToJsonElement("""{"testTag":"body_short","frame":{"height":40}}""").jsonObject,
                    ),
                ),
                ScreenNode(
                    type = "Tab",
                    properties = Json.parseToJsonElement("""{"nodeId":"tall_tab","title":"Tall","testTag":"t_tall"}""").jsonObject,
                    child = ScreenNode(
                        type = "Container",
                        properties = Json.parseToJsonElement("""{"testTag":"body_tall","frame":{"height":180}}""").jsonObject,
                    ),
                ),
            ),
        )
        val cHeight = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        cHeight.get().setContent {
            RenderTabs(
                node = tabsNode,
                context = NodeRenderContext(
                    screenId = "preview",
                    path = "tabs",
                    isDark = false,
                    stateStore = FlowStateStore(),
                    session = null,
                    actionRouter = null,
                ),
                extra = Modifier,
            )
        }
        measureAndLayout(cHeight)
        val hRoot = findRootForTest(cHeight.get().window.decorView)!!
        val initialHeight = cHeight.get().window.decorView.measuredHeight
        val tallTab = collectSemanticsNodes(hRoot.semanticsOwner.unmergedRootSemanticsNode)
            .first { it.config.getOrNull(SemanticsProperties.TestTag) == "t_tall" }
        tallTab.config[SemanticsActions.OnClick].action?.invoke()
        measureAndLayout(cHeight)
        val tallHeight = cHeight.get().window.decorView.measuredHeight
        assertEquals("Tabs should reserve tallest tab height without jumping", tallHeight, initialHeight)
        val activeMergedTags = collectSemanticsNodes(hRoot.semanticsOwner.rootSemanticsNode)
            .mapNotNull { it.config.getOrNull(SemanticsProperties.TestTag) }
        assertTrue(activeMergedTags.contains("body_tall"))
        assertFalse(activeMergedTags.contains("body_short"))

        // Preview mode (session == null) with package-holding tabs stays clickable despite static selectedPackageKey.
        val pkgTabsNode = ScreenNode(
            type = "Tabs",
            properties = Json.parseToJsonElement("""{"nodeId":"pkg_tabs","opens":0}""").jsonObject,
            children = listOf(
                ScreenNode(
                    type = "Tab",
                    properties = Json.parseToJsonElement(
                        """{"nodeId":"tab_missing","title":"Missing","testTag":"t_missing","defaultPackage":"pkg_missing"}""",
                    ).jsonObject,
                    child = ScreenNode(type = "Text", properties = Json.parseToJsonElement("""{"testTag":"body_missing","text":[{"type":"literal","value":"Missing"}]}""").jsonObject),
                ),
                ScreenNode(
                    type = "Tab",
                    properties = Json.parseToJsonElement(
                        """{"nodeId":"tab_a","title":"Plan A","testTag":"t_a","defaultPackage":"pkg_a"}""",
                    ).jsonObject,
                    child = ScreenNode(type = "Text", properties = Json.parseToJsonElement("""{"testTag":"body_a","text":[{"type":"literal","value":"Plan A"}]}""").jsonObject),
                ),
                ScreenNode(
                    type = "Tab",
                    properties = Json.parseToJsonElement(
                        """{"nodeId":"tab_b","title":"Plan B","testTag":"t_b","defaultPackage":"pkg_b"}""",
                    ).jsonObject,
                    child = ScreenNode(type = "Text", properties = Json.parseToJsonElement("""{"testTag":"body_b","text":[{"type":"literal","value":"Plan B"}]}""").jsonObject),
                ),
            ),
        )
        val pkgs = mapOf(
            "pkg_a" to ScreenPackageSummary(lookupKey = "pkg_a", priceString = "$5"),
            "pkg_b" to ScreenPackageSummary(lookupKey = "pkg_b", priceString = "$10"),
        )
        val cPkg = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        cPkg.get().setContent {
            RenderTabs(
                node = pkgTabsNode,
                context = NodeRenderContext(
                    screenId = "preview",
                    path = "pkg_tabs",
                    isDark = false,
                    stateStore = FlowStateStore(),
                    session = null,
                    actionRouter = null,
                    packagesOverride = pkgs,
                    selectedPackageKeyOverride = "pkg_a",
                ),
                extra = Modifier,
            )
        }
        measureAndLayout(cPkg)
        val pkgRoot = findRootForTest(cPkg.get().window.decorView)!!
        var pkgNodes = collectSemanticsNodes(pkgRoot.semanticsOwner.unmergedRootSemanticsNode)
        // Unavailable opens=0 falls back to first available tab ("t_a").
        assertEquals(true, pkgNodes.first { it.config.getOrNull(SemanticsProperties.TestTag) == "t_a" }.config.getOrNull(SemanticsProperties.Selected))
        assertEquals(true, pkgNodes.first { it.config.getOrNull(SemanticsProperties.TestTag) == "t_missing" }.config.getOrNull(SemanticsProperties.Disabled) != null)

        // Clicking Plan B updates local selection even when session == null and selectedPackageKey is static "pkg_a".
        val tabB = pkgNodes.first { it.config.getOrNull(SemanticsProperties.TestTag) == "t_b" }
        tabB.config[SemanticsActions.OnClick].action?.invoke()
        measureAndLayout(cPkg)
        pkgNodes = collectSemanticsNodes(pkgRoot.semanticsOwner.unmergedRootSemanticsNode)
        assertEquals(true, pkgNodes.first { it.config.getOrNull(SemanticsProperties.TestTag) == "t_b" }.config.getOrNull(SemanticsProperties.Selected))
        val mergedAfterClick = collectSemanticsNodes(pkgRoot.semanticsOwner.rootSemanticsNode)
            .mapNotNull { it.config.getOrNull(SemanticsProperties.TestTag) }
        assertTrue(mergedAfterClick.contains("body_b"))
        assertFalse(mergedAfterClick.contains("body_a"))
    }

    private fun dispatchHorizontalSwipe(
        view: android.view.View,
        startX: Float,
        endX: Float,
        y: Float,
        steps: Int = 10,
    ) {
        val downTime = SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, startX, y, 0).apply {
            source = android.view.InputDevice.SOURCE_TOUCHSCREEN
        }
        view.dispatchTouchEvent(down)
        down.recycle()
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(16, TimeUnit.MILLISECONDS)
        for (i in 1..steps) {
            val fraction = i.toFloat() / steps.toFloat()
            val x = startX + (endX - startX) * fraction
            val move = MotionEvent.obtain(downTime, downTime + i * 16L, MotionEvent.ACTION_MOVE, x, y, 0).apply {
                source = android.view.InputDevice.SOURCE_TOUCHSCREEN
            }
            view.dispatchTouchEvent(move)
            move.recycle()
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(16, TimeUnit.MILLISECONDS)
        }
        val up = MotionEvent.obtain(downTime, downTime + (steps + 1) * 16L, MotionEvent.ACTION_UP, endX, y, 0).apply {
            source = android.view.InputDevice.SOURCE_TOUCHSCREEN
        }
        view.dispatchTouchEvent(up)
        up.recycle()
    }

    @Test
    fun `element safeTop and safeBottom add available safe-area insets onto inner padding`() {
        val available = ScreenSafeAreaInsets(
            top = androidx.compose.ui.unit.Dp(59f),
            bottom = androidx.compose.ui.unit.Dp(34f),
        )
        val props = mapOf(
            "padding" to kotlinx.serialization.json.JsonObject(
                mapOf(
                    "top" to JsonPrimitive(8),
                    "bottom" to JsonPrimitive(12),
                    "leading" to JsonPrimitive(0),
                    "trailing" to JsonPrimitive(16),
                ),
            ),
            "safeArea" to kotlinx.serialization.json.JsonObject(
                mapOf(
                    "top" to JsonPrimitive(true),
                    "bottom" to JsonPrimitive(false),
                ),
            ),
        )
        val resolved = SurfaceParser.paddingWithSafeArea(props, available)
        assertEquals(androidx.compose.ui.unit.Dp(67f), resolved.calculateTopPadding())
        assertEquals(androidx.compose.ui.unit.Dp(12f), resolved.calculateBottomPadding())

        val noSafe = SurfaceParser.paddingWithSafeArea(props, ScreenSafeAreaInsets.Zero)
        assertEquals(androidx.compose.ui.unit.Dp(8f), noSafe.calculateTopPadding())
        assertEquals(androidx.compose.ui.unit.Dp(12f), noSafe.calculateBottomPadding())
    }

    @Test
    fun `active countdown ticks rendered text down and indeterminate progressbar renders safely`() {
        val fakeElapsed = AtomicLong(1_000L)
        val fakeWall = AtomicLong(1_700_000_000_000L)
        val flow = ResolvedFlowDecoder.decode(
            """
            {
              "type": "Flow",
              "schemaVersion": "1.0",
              "compilerDigest": "d3-2-cd-tick",
              "minSdkVersion": "0.0.1",
              "id": "cd_tick_flow",
              "language": "en",
              "direction": "ltr",
              "entry": "offer",
              "screens": [
                {
                  "type": "Screen",
                  "id": "offer",
                  "body": {
                    "type": "ScreenBody",
                    "child": {
                      "type": "Countdown",
                      "nodeId": "timer",
                      "durationMs": 5000,
                      "format": "ms"
                    }
                  }
                }
              ]
            }
            """.trimIndent(),
        )
        val session = ScreenPresentationSession(
            presentationId = "cd-tick",
            flow = flow,
            prepared = null,
            ownerApiKey = null,
            actionRouter = null,
            elapsedMsProvider = { fakeElapsed.get() },
            wallClockMsProvider = { fakeWall.get() },
        )
        session.setLifecycleState(visible = true, backgrounded = false, covered = false)
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        controller.get().setContent {
            FlowView(
                session = session,
                isDarkOverride = false,
                directionOverride = ScreenTextDirection.LTR,
            )
        }
        measureAndLayout(controller)
        val root = findRootForTest(controller.get().window.decorView)!!

        fun displayedDigits(): String = collectSemanticsNodes(root.semanticsOwner.unmergedRootSemanticsNode)
            .flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }
            .map { it.text }
            .first { it.contains(":") }

        assertEquals("00:05", displayedDigits())

        // RenderCountdown uses real kotlinx.coroutines.delay() on DefaultExecutor; wait one tick.
        fakeElapsed.addAndGet(1_000L)
        Thread.sleep(1_150L)
        measureAndLayout(controller)
        assertEquals("00:04", displayedDigits())

        // Indeterminate ProgressBars expose indeterminate semantics cleanly under Reduce Motion.
        val progressContainer = ScreenNode(
            type = "Column",
            children = listOf(
                ScreenNode(
                    type = "ProgressBar",
                    properties = Json.parseToJsonElement(
                        """{"variant":"linear","indeterminate":true,"accessibilityLabel":"Loading bar"}""",
                    ).jsonObject,
                ),
                ScreenNode(
                    type = "ProgressBar",
                    properties = Json.parseToJsonElement(
                        """{"variant":"ring","indeterminate":true,"accessibilityLabel":"Loading ring"}""",
                    ).jsonObject,
                ),
            ),
        )
        val cProgress = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        cProgress.get().setContent {
            StandaloneNodePreview(
                node = progressContainer,
                direction = ScreenTextDirection.LTR,
                isDark = false,
                stateStore = FlowStateStore(),
                actionRouter = null,
                reduceMotionOverride = true,
            )
        }
        measureAndLayout(cProgress)
        val pRoot = findRootForTest(cProgress.get().window.decorView)!!
        val pNodes = collectSemanticsNodes(pRoot.semanticsOwner.unmergedRootSemanticsNode)
        val progressDescs = pNodes.flatMap { it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() }
        assertTrue(progressDescs.contains("Loading bar"))
        assertTrue(progressDescs.contains("Loading ring"))
        assertEquals(
            2,
            pNodes.count { it.config.getOrNull(SemanticsProperties.ProgressBarRangeInfo) == ProgressBarRangeInfo.Indeterminate },
        )
    }

    private fun settleFrames(
        controller: org.robolectric.android.controller.ActivityController<ComponentActivity>,
        steps: Int = 12,
    ) {
        repeat(steps) {
            Snapshot.sendApplyNotifications()
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(16, TimeUnit.MILLISECONDS)
        }
        measureAndLayout(controller)
    }

    private fun measureAndLayout(controller: org.robolectric.android.controller.ActivityController<ComponentActivity>) {
        Snapshot.sendApplyNotifications()
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(32, TimeUnit.MILLISECONDS)
        val decor = controller.get().window.decorView
        val wSpec = android.view.View.MeasureSpec.makeMeasureSpec(1080, android.view.View.MeasureSpec.EXACTLY)
        val hSpec = android.view.View.MeasureSpec.makeMeasureSpec(1920, android.view.View.MeasureSpec.AT_MOST)
        decor.measure(wSpec, hSpec)
        decor.layout(0, 0, 1080, decor.measuredHeight)
        Snapshot.sendApplyNotifications()
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(32, TimeUnit.MILLISECONDS)
        decor.measure(wSpec, hSpec)
        decor.layout(0, 0, 1080, decor.measuredHeight)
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
