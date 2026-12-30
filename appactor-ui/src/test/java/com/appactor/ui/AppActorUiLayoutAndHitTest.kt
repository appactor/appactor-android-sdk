package com.appactor.ui

import android.graphics.RectF
import android.os.Build
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.appactor.screens.FlowStateStore
import com.appactor.screens.NavigationAction
import com.appactor.screens.ResolvedFlowDecoder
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
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AppActorUiLayoutAndHitTest {

    @Test
    fun `Button and TextField accept taps inside their outer padding ring`() {
        val taps = AtomicInteger(0)
        val node = ScreenNode(
            type = "Column",
            properties = Json.parseToJsonElement("""{"spacing":12}""").jsonObject,
            children = listOf(
                ScreenNode(
                    type = "Button",
                    properties = Json.parseToJsonElement(
                        """
                        {
                          "testTag": "padded_btn",
                          "padding": 24,
                          "onTap": { "type": "customAction", "name": "hit" }
                        }
                        """.trimIndent(),
                    ).jsonObject,
                    child = ScreenNode(
                        type = "Text",
                        properties = Json.parseToJsonElement(
                            """{"text":[{"type":"literal","value":"X"}]}""",
                        ).jsonObject,
                    ),
                ),
                ScreenNode(
                    type = "TextField",
                    properties = Json.parseToJsonElement(
                        """
                        {
                          "name": "email",
                          "testTag": "padded_field",
                          "padding": 24,
                          "placeholder": "a"
                        }
                        """.trimIndent(),
                    ).jsonObject,
                ),
            ),
        )
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            val activity = controller.get()
            activity.setContent {
                StandaloneNodePreview(
                    node = node,
                    direction = ScreenTextDirection.LTR,
                    isDark = false,
                    stateStore = FlowStateStore(),
                    actionRouter = { _, _ -> taps.incrementAndGet() },
                    reduceMotionOverride = true,
                )
            }
            measureAndLayout(controller)
            val root = findRootForTest(activity.window.decorView)!!
            val nodes = collectSemantics(root.semanticsOwner.unmergedRootSemanticsNode)
            val btn = nodes.first { it.config.getOrNull(SemanticsProperties.TestTag) == "padded_btn" }
            val field = nodes.first { it.config.getOrNull(SemanticsProperties.TestTag) == "padded_field" }

            // Semantics bounds must cover the full 24dp padding ring (>= 48px on mdpi).
            assertTrue("Button height should include padding ring, got ${btn.boundsInRoot.height}", btn.boundsInRoot.height >= 48f)
            assertTrue("Button width should include padding ring, got ${btn.boundsInRoot.width}", btn.boundsInRoot.width >= 48f)
            assertTrue("TextField height should include padding ring, got ${field.boundsInRoot.height}", field.boundsInRoot.height >= 48f)

            // Tap strictly inside the top-left padding corner (away from inner text "X").
            val composeView = root as View
            dispatchTap(composeView, btn.boundsInRoot.left + 4f, btn.boundsInRoot.top + 4f)
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(32, TimeUnit.MILLISECONDS)
            assertEquals("Tap inside Button padding ring must trigger onTap (btn=${btn.boundsInRoot})", 1, taps.get())

            // Tap strictly inside TextField padding ring to focus it.
            dispatchTap(composeView, field.boundsInRoot.left + 4f, field.boundsInRoot.top + 4f)
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(32, TimeUnit.MILLISECONDS)
            val allAfterTap = collectSemantics(root.semanticsOwner.unmergedRootSemanticsNode)
            val anyFocused = allAfterTap.any { it.config.getOrNull(SemanticsProperties.Focused) == true }
            assertTrue("Expected TextField to be focused after tapping padding ring; nodes=${allAfterTap.map { it.config }}", anyFocused)
        } finally {
            destroyActivity(controller)
        }
    }

    @Test
    fun `delayed entrance and opacity zero let taps pass through to sibling Button underneath`() {
        val closeTaps = AtomicInteger(0)
        val overlayTaps = AtomicInteger(0)
        val stack = ScreenNode(
            type = "Stack",
            properties = Json.parseToJsonElement("""{"alignment":"topLeading","width":200,"height":120}""").jsonObject,
            children = listOf(
                ScreenNode(
                    type = "Button",
                    properties = Json.parseToJsonElement(
                        """{"testTag":"under_x","width":120,"height":60,"onTap":{"type":"customAction","name":"close_x"}}""",
                    ).jsonObject,
                    child = ScreenNode(
                        type = "Text",
                        properties = Json.parseToJsonElement("""{"text":[{"type":"literal","value":"X"}]}""").jsonObject,
                    ),
                ),
                ScreenNode(
                    type = "Column",
                    properties = Json.parseToJsonElement(
                        """{"width":120,"height":60}""",
                    ).jsonObject,
                    motion = com.appactor.screens.NodeMotion(
                        enter = com.appactor.screens.EnterMotion(
                            preset = "fade",
                            durationMs = 300,
                            delayMs = 600,
                            curve = com.appactor.screens.MotionCurve.EASE_OUT,
                        ),
                    ),
                    children = listOf(
                        ScreenNode(
                            type = "Button",
                            properties = Json.parseToJsonElement(
                                """{"testTag":"delayed_cover","width":120,"height":60,"onTap":{"type":"customAction","name":"cover"}}""",
                            ).jsonObject,
                            child = ScreenNode(
                                type = "Text",
                                properties = Json.parseToJsonElement("""{"text":[{"type":"literal","value":"Cover"}]}""").jsonObject,
                            ),
                        ),
                    ),
                ),
                ScreenNode(
                    type = "Button",
                    properties = Json.parseToJsonElement(
                        """{"testTag":"zero_opacity_cover","opacity":0,"width":120,"height":60,"onTap":{"type":"customAction","name":"cover"}}""",
                    ).jsonObject,
                    child = ScreenNode(
                        type = "Text",
                        properties = Json.parseToJsonElement("""{"text":[{"type":"literal","value":"Ghost"}]}""").jsonObject,
                    ),
                ),
            ),
        )
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            val activity = controller.get()
            activity.setContent {
                StandaloneNodePreview(
                    node = stack,
                    direction = ScreenTextDirection.LTR,
                    isDark = false,
                    stateStore = FlowStateStore(),
                    actionRouter = { action, _ ->
                        if (action["name"].toString().contains("close_x")) closeTaps.incrementAndGet()
                        else overlayTaps.incrementAndGet()
                    },
                    reduceMotionOverride = false,
                )
            }
            // Measure synchronously without advancing frame clock past the 600ms entrance delay.
            Snapshot.sendApplyNotifications()
            val decor = activity.window.decorView
            val wSpec = View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY)
            val hSpec = View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.AT_MOST)
            decor.measure(wSpec, hSpec)
            decor.layout(0, 0, 1080, decor.measuredHeight)
            val root = findRootForTest(decor)!!
            val unmerged = collectSemantics(root.semanticsOwner.unmergedRootSemanticsNode)
            val merged = collectSemantics(root.semanticsOwner.rootSemanticsNode)
            val delayedHit = merged.firstOrNull { it.config.getOrNull(SemanticsProperties.TestTag) == "delayed_cover" }
            val zeroHit = merged.firstOrNull { it.config.getOrNull(SemanticsProperties.TestTag) == "zero_opacity_cover" }
            assertNull(
                "delayed_cover must be hidden, clearing=${unmerged.filter { it.config.isClearingSemantics }.map { it.boundsInRoot }}, delayedBounds=${delayedHit?.boundsInRoot}, zeroFound=${zeroHit != null}, unmergedTags=${unmerged.mapNotNull { it.config.getOrNull(SemanticsProperties.TestTag) }}",
                delayedHit,
            )
            assertNull("zero_opacity_cover must be hidden, config=${zeroHit?.config}", zeroHit)

            // Tap directly on overlapping coordinates: must pass through both delayed entrance & opacity=0 overlays.
            val composeView = root as View
            dispatchTap(composeView, 40f, 30f)
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertEquals("Tap must pass through invisible overlays to under_x", 1, closeTaps.get())
            assertEquals("Invisible overlays must not intercept taps", 0, overlayTaps.get())
        } finally {
            destroyActivity(controller)
        }
    }

    @Test
    fun `safeArea inset coordination header symmetry and navigation scroll reset`() {
        val noAvoidBody = ScreenNode(
            type = "ScreenBody",
            properties = Json.parseToJsonElement("""{"keyboardAvoidance":"none"}""").jsonObject,
        )
        val defaultBody = ScreenNode(type = "ScreenBody")
        assertFalse(resolveAvoidsKeyboard(noAvoidBody))
        assertTrue(resolveAvoidsKeyboard(defaultBody))

        // Host-consumed insets already excluded -> zero double-counting.
        assertEquals(
            ScreenSafeAreaInsets(top = 0.dp, bottom = 0.dp),
            computeElementSafeAreaInsets(
                isSheet = false,
                hasVisibleHeader = false,
                hasFooter = false,
                bodySafeTop = false,
                bodySafeBottom = false,
                avoidKeyboard = true,
                unconsumedTop = 0.dp,
                unconsumedBottom = 0.dp,
                imeBottom = 0.dp,
            ),
        )
        // IME open with avoidKeyboard=true subtracts IME so element safeBottom never adds a dead gap.
        assertEquals(
            ScreenSafeAreaInsets(top = 24.dp, bottom = 0.dp),
            computeElementSafeAreaInsets(
                isSheet = false,
                hasVisibleHeader = false,
                hasFooter = false,
                bodySafeTop = false,
                bodySafeBottom = false,
                avoidKeyboard = true,
                unconsumedTop = 24.dp,
                unconsumedBottom = 48.dp,
                imeBottom = 300.dp,
            ),
        )
        // IME open with keyboardAvoidance="none" keeps real nav bar bottom inset without IME inflation.
        assertEquals(
            ScreenSafeAreaInsets(top = 24.dp, bottom = 48.dp),
            computeElementSafeAreaInsets(
                isSheet = false,
                hasVisibleHeader = false,
                hasFooter = false,
                bodySafeTop = false,
                bodySafeBottom = false,
                avoidKeyboard = false,
                unconsumedTop = 24.dp,
                unconsumedBottom = 48.dp,
                imeBottom = 300.dp,
            ),
        )
        // Header/footer suppress top/bottom element safe area.
        assertEquals(
            ScreenSafeAreaInsets(top = 0.dp, bottom = 0.dp),
            computeElementSafeAreaInsets(
                isSheet = false,
                hasVisibleHeader = true,
                hasFooter = true,
                bodySafeTop = false,
                bodySafeBottom = false,
                avoidKeyboard = true,
                unconsumedTop = 24.dp,
                unconsumedBottom = 48.dp,
                imeBottom = 0.dp,
            ),
        )

        // Centered header reserves symmetric width matching the wider side so title never collides.
        val centered = computeHeaderSlotLayout(
            totalWidth = 360,
            leadingWidth = 110,
            trailingWidth = 32,
            titleWidth = 100,
            titleAlignment = "center",
            gapPx = 8,
            leadingTitleInsetPx = 4,
        )
        assertEquals(124, centered.titleMaxWidth) // 360 - 2*110 - 2*8
        assertTrue("Centered title start must clear leading chrome", centered.titleX >= 118)
        assertTrue("Centered title end must clear symmetric trailing bound", centered.titleX + 100 <= 242)

        val leadingAligned = computeHeaderSlotLayout(
            totalWidth = 360,
            leadingWidth = 40,
            trailingWidth = 90,
            titleWidth = 200,
            titleAlignment = "leading",
            gapPx = 8,
            leadingTitleInsetPx = 4,
        )
        assertEquals(48, leadingAligned.titleX)
        assertEquals(214, leadingAligned.titleMaxWidth) // 360 - 48 - 98

        // Scrollable screen navigation resets scroll offset via key(baseScreen.id).
        val tallItems = (0 until 40).joinToString(",") {
            """{"type":"Text","testTag":"s1_item_$it","height":40,"text":[{"type":"literal","value":"Row $it"}]}"""
        }
        val flow = ResolvedFlowDecoder.decode(
            """
            {
              "type": "Flow",
              "schemaVersion": "1.0",
              "compilerDigest": "d2-2-scroll",
              "minSdkVersion": "0.0.1",
              "id": "scroll_flow",
              "language": "en",
              "direction": "ltr",
              "entry": "s1",
              "screens": [
                {
                  "type": "Screen",
                  "id": "s1",
                  "body": { "type": "ScreenBody", "scrollable": true, "child": { "type": "Column", "children": [$tallItems] } }
                },
                {
                  "type": "Screen",
                  "id": "s2",
                  "body": { "type": "ScreenBody", "scrollable": true, "child": { "type": "Column", "children": [
                    {"type":"Text","testTag":"s2_top","height":40,"text":[{"type":"literal","value":"Top"}]},
                    {"type":"Container","height":1600}
                  ] } }
                }
              ]
            }
            """.trimIndent(),
        )
        val session = ScreenPresentationSession.local(flow)
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            val activity = controller.get()
            activity.setContent {
                FlowView(session = session, isDarkOverride = false, directionOverride = ScreenTextDirection.LTR)
            }
            measureAndLayout(controller, heightPx = 400)
            val root = findRootForTest(activity.window.decorView)!!
            val scrollRangeBefore = collectSemantics(root.semanticsOwner.rootSemanticsNode)
                .first { it.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange) != null }
                .config[SemanticsProperties.VerticalScrollAxisRange]
            val s1ScrollBefore = scrollRangeBefore.value()
            assertEquals("s1 should start at scroll offset 0", 0f, s1ScrollBefore, 0.5f)
            val composeView = root as View
            dispatchVerticalDrag(composeView, x = 200f, startY = 350f, endY = 50f)
            measureAndLayout(controller, heightPx = 400)
            val s1ScrollAfter = collectSemantics(root.semanticsOwner.rootSemanticsNode)
                .first { it.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange) != null }
                .config[SemanticsProperties.VerticalScrollAxisRange].value()
            assertTrue("Expected s1 to scroll down, before=$s1ScrollBefore after=$s1ScrollAfter", s1ScrollAfter > s1ScrollBefore)

            session.applyNavigationAction(NavigationAction(type = "navigate", screen = "s2", stack = "push"))
            measureAndLayout(controller, heightPx = 400)
            val s2Scroll = collectSemantics(root.semanticsOwner.rootSemanticsNode)
                .first { it.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange) != null }
                .config[SemanticsProperties.VerticalScrollAxisRange].value()
            assertEquals("Navigating to s2 must reset scroll offset to 0", 0f, s2Scroll, 0.5f)
        } finally {
            destroyActivity(controller)
        }
    }

    @Test
    fun `circle shape hardware shadow gate constrained bounds RTL offset HScroll stretch and Package unwrapping`() {
        // Inscribed circle on non-square 200x100 bounds centers a 100x100 circle at x=50..150.
        val shape = SurfaceParser.shape("circle", SurfaceCornerRadii())
        val outline = shape.createOutline(Size(200f, 100f), LayoutDirection.Ltr, Density(1f))
        assertTrue(outline is Outline.Generic)
        assertEquals(Rect(50f, 0f, 150f, 100f), (outline as Outline.Generic).path.getBounds())

        // Hardware shadow layer gate (API 28+) and shadow opacity multiplication.
        assertTrue(shouldUseHardwareShadowLayer(Build.VERSION_CODES.P, 8f))
        assertFalse(shouldUseHardwareShadowLayer(Build.VERSION_CODES.O_MR1, 8f))
        assertFalse(shouldUseHardwareShadowLayer(Build.VERSION_CODES.UPSIDE_DOWN_CAKE, 0f))
        assertEquals(0.25f, resolveEffectiveShadowAlpha(0.5f, 0.5f), 1e-4f)

        // Tight parent constraints must still respect maxWidth, width, and height caps.
        assertEquals(
            Constraints(minWidth = 280, maxWidth = 280, minHeight = 0, maxHeight = 600),
            computeConstrainedBounds(
                constraints = Constraints(minWidth = 360, maxWidth = 360, minHeight = 0, maxHeight = 600),
                minWidthPx = null, maxWidthPx = 280, exactWidthPx = null,
                minHeightPx = null, maxHeightPx = null, exactHeightPx = null,
            ),
        )
        assertEquals(
            Constraints(minWidth = 80, maxWidth = 80, minHeight = 40, maxHeight = 40),
            computeConstrainedBounds(
                constraints = Constraints(minWidth = 160, maxWidth = 160, minHeight = 200, maxHeight = 200),
                minWidthPx = null, maxWidthPx = null, exactWidthPx = 80,
                minHeightPx = null, maxHeightPx = null, exactHeightPx = 40,
            ),
        )

        // RTL static offset stays physical (positive offsetX shifts right, never mirrored left),
        // HScroll stretch matches tallest child, and Package passes Row weight directly to its child.
        val pkg = ScreenPackageSummary(lookupKey = "pro", displayName = "Pro", priceString = "$9.99")
        val rootNode = ScreenNode(
            type = "Column",
            children = listOf(
                ScreenNode(
                    type = "Row",
                    properties = Json.parseToJsonElement("""{"width":300}""").jsonObject,
                    children = listOf(
                        ScreenNode(
                            type = "Text",
                            properties = Json.parseToJsonElement(
                                """{"testTag":"rtl_base","text":[{"type":"literal","value":"A"}]}""",
                            ).jsonObject,
                        ),
                        ScreenNode(
                            type = "Text",
                            properties = Json.parseToJsonElement(
                                """{"testTag":"rtl_offset","offset":{"x":20,"y":0},"text":[{"type":"literal","value":"B"}]}""",
                            ).jsonObject,
                        ),
                    ),
                ),
                ScreenNode(
                    type = "HScroll",
                    properties = Json.parseToJsonElement(
                        """{"width":200,"padding":12,"crossAxisAlignment":"stretch","spacing":8}""",
                    ).jsonObject,
                    children = listOf(
                        ScreenNode(
                            type = "Container",
                            properties = Json.parseToJsonElement("""{"testTag":"hs_short","width":80}""").jsonObject,
                        ),
                        ScreenNode(
                            type = "Container",
                            properties = Json.parseToJsonElement("""{"testTag":"hs_tall","width":80,"height":90}""").jsonObject,
                        ),
                    ),
                ),
                ScreenNode(
                    type = "Row",
                    properties = Json.parseToJsonElement("""{"width":300}""").jsonObject,
                    children = listOf(
                        ScreenNode(
                            type = "Package",
                            properties = Json.parseToJsonElement("""{"key":"pro"}""").jsonObject,
                            child = ScreenNode(
                                type = "Container",
                                properties = Json.parseToJsonElement("""{"testTag":"pkg_card","flex":1,"height":40}""").jsonObject,
                            ),
                        ),
                        ScreenNode(
                            type = "Container",
                            properties = Json.parseToJsonElement("""{"testTag":"pkg_sib","flex":1,"height":40}""").jsonObject,
                        ),
                    ),
                ),
            ),
        )
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            val activity = controller.get()
            activity.setContent {
                StandaloneNodePreview(
                    node = rootNode,
                    direction = ScreenTextDirection.RTL,
                    isDark = false,
                    stateStore = FlowStateStore(),
                    actionRouter = null,
                    packages = mapOf("pro" to pkg),
                    reduceMotionOverride = true,
                )
            }
            measureAndLayout(controller)
            val root = findRootForTest(activity.window.decorView)!!
            val nodes = collectSemantics(root.semanticsOwner.unmergedRootSemanticsNode)
            val baseNode = nodes.first { it.config.getOrNull(SemanticsProperties.TestTag) == "rtl_base" }
            val offsetNode = nodes.first { it.config.getOrNull(SemanticsProperties.TestTag) == "rtl_offset" }
            // In RTL without offset, B would sit strictly to the LEFT of A (offsetNode.right <= baseNode.left).
            // With physical offsetX=+20, B shifts RIGHT by +20px instead of mirroring left.
            assertTrue(
                "Physical positive offsetX in RTL must shift right, base.left=${baseNode.boundsInRoot.left} offset.right=${offsetNode.boundsInRoot.right}",
                offsetNode.boundsInRoot.right > baseNode.boundsInRoot.left,
            )

            val shortCell = nodes.first { it.config.getOrNull(SemanticsProperties.TestTag) == "hs_short" }
            val tallCell = nodes.first { it.config.getOrNull(SemanticsProperties.TestTag) == "hs_tall" }
            assertTrue("HScroll tall cell must preserve explicit height, was ${tallCell.boundsInRoot.height}", tallCell.boundsInRoot.height >= 89f)
            assertEquals("HScroll stretch must match tallest child height", tallCell.boundsInRoot.height, shortCell.boundsInRoot.height, 1f)

            val pkgCard = nodes.first { it.config.getOrNull(SemanticsProperties.TestTag) == "pkg_card" }
            val pkgSib = nodes.first { it.config.getOrNull(SemanticsProperties.TestTag) == "pkg_sib" }
            assertEquals("Unwrapped Package child must receive Row flex weight equally", pkgSib.boundsInRoot.width, pkgCard.boundsInRoot.width, 1f)
            assertEquals(150f, pkgCard.boundsInRoot.width, 1f)
        } finally {
            destroyActivity(controller)
        }
    }

    @Test
    fun `grid stretch preserves explicit height intrinsics`() {
        val grid = ScreenNode(
            type = "Grid",
            properties = Json.parseToJsonElement(
                """{"width":300,"columns":2,"spacing":0,"crossAxisAlignment":"stretch"}""",
            ).jsonObject,
            children = listOf(
                ScreenNode(
                    type = "Container",
                    properties = Json.parseToJsonElement("""{"testTag":"grid_tall","height":90}""").jsonObject,
                ),
                ScreenNode(
                    type = "Container",
                    properties = Json.parseToJsonElement("""{"testTag":"grid_short"}""").jsonObject,
                ),
            ),
        )
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            val activity = controller.get()
            activity.setContent {
                StandaloneNodePreview(
                    node = grid,
                    direction = ScreenTextDirection.LTR,
                    isDark = false,
                    stateStore = FlowStateStore(),
                    actionRouter = null,
                    reduceMotionOverride = true,
                )
            }
            measureAndLayout(controller)
            val root = findRootForTest(activity.window.decorView)!!
            val nodes = collectSemantics(root.semanticsOwner.unmergedRootSemanticsNode)
            val tallCell = nodes.first { it.config.getOrNull(SemanticsProperties.TestTag) == "grid_tall" }
            val shortCell = nodes.first { it.config.getOrNull(SemanticsProperties.TestTag) == "grid_short" }
            assertTrue("Grid tall cell must preserve explicit height, was ${tallCell.boundsInRoot.height}", tallCell.boundsInRoot.height >= 89f)
            assertEquals("Grid stretch must match tallest child height", tallCell.boundsInRoot.height, shortCell.boundsInRoot.height, 1f)
        } finally {
            destroyActivity(controller)
        }
    }

    @Test
    fun `delayed package keeps flex weight without being selectable before entrance`() {
        val pkg = ScreenPackageSummary(lookupKey = "pro", displayName = "Pro", priceString = "$9.99")
        val stateStore = FlowStateStore()
        val row = ScreenNode(
            type = "Row",
            properties = Json.parseToJsonElement("""{"width":300}""").jsonObject,
            children = listOf(
                ScreenNode(
                    type = "Package",
                    properties = Json.parseToJsonElement("""{"key":"pro","flex":1}""").jsonObject,
                    child = ScreenNode(
                        type = "Container",
                        properties = Json.parseToJsonElement("""{"testTag":"delayed_pkg","height":40}""").jsonObject,
                        motion = com.appactor.screens.NodeMotion(
                            enter = com.appactor.screens.EnterMotion(
                                preset = "fade",
                                durationMs = 200,
                                delayMs = 200,
                                curve = com.appactor.screens.MotionCurve.EASE_OUT,
                            ),
                        ),
                    ),
                ),
                ScreenNode(
                    type = "Container",
                    properties = Json.parseToJsonElement("""{"testTag":"delayed_sib","flex":1,"height":40}""").jsonObject,
                ),
            ),
        )
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            val activity = controller.get()
            activity.setContent {
                StandaloneNodePreview(
                    node = row,
                    direction = ScreenTextDirection.LTR,
                    isDark = false,
                    stateStore = stateStore,
                    actionRouter = null,
                    packages = mapOf("pro" to pkg),
                    reduceMotionOverride = false,
                )
            }
            // Measure synchronously before the 200ms entrance delay elapses.
            Snapshot.sendApplyNotifications()
            val decor = activity.window.decorView
            val wSpec = View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY)
            val hSpec = View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.AT_MOST)
            decor.measure(wSpec, hSpec)
            decor.layout(0, 0, 1080, decor.measuredHeight)
            val root = findRootForTest(decor)!!
            val merged = collectSemantics(root.semanticsOwner.rootSemanticsNode)
            val sibling = merged.first { it.config.getOrNull(SemanticsProperties.TestTag) == "delayed_sib" }
            assertEquals("Delayed Package must keep weight(1f) so sibling stays half width", 150f, sibling.boundsInRoot.width, 1f)
            val delayedMerged = merged.firstOrNull { it.config.getOrNull(SemanticsProperties.TestTag) == "delayed_pkg" }
            assertTrue(
                "Delayed Package must not expose Selected or OnClick before entrance completes",
                delayedMerged == null || (
                    delayedMerged.config.getOrNull(SemanticsProperties.Selected) == null &&
                        delayedMerged.config.getOrNull(androidx.compose.ui.semantics.SemanticsActions.OnClick) == null
                    ),
            )
            dispatchTap(root as View, 50f, 20f)
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertNull("Delayed Package must not select on tap before entrance completes", stateStore.selectedPackageId)
        } finally {
            destroyActivity(controller)
        }
    }

    @Test
    fun `opacity zero package preserves flex weight in row`() {
        val pkg = ScreenPackageSummary(lookupKey = "pro", displayName = "Pro", priceString = "$9.99")
        val stateStore = FlowStateStore()
        val row = ScreenNode(
            type = "Row",
            properties = Json.parseToJsonElement("""{"width":300}""").jsonObject,
            children = listOf(
                ScreenNode(
                    type = "Package",
                    properties = Json.parseToJsonElement("""{"key":"pro","flex":1}""").jsonObject,
                    child = ScreenNode(
                        type = "Match",
                        properties = Json.parseToJsonElement(
                            """{"cases":[{"when":"true","child":{"type":"Container","testTag":"zero_pkg","opacity":0,"height":40}}]}""",
                        ).jsonObject,
                    ),
                ),
                ScreenNode(
                    type = "Container",
                    properties = Json.parseToJsonElement("""{"testTag":"zero_sib","flex":1,"height":40}""").jsonObject,
                ),
            ),
        )
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            val activity = controller.get()
            activity.setContent {
                StandaloneNodePreview(
                    node = row,
                    direction = ScreenTextDirection.LTR,
                    isDark = false,
                    stateStore = stateStore,
                    actionRouter = null,
                    packages = mapOf("pro" to pkg),
                    reduceMotionOverride = true,
                )
            }
            measureAndLayout(controller)
            val root = findRootForTest(activity.window.decorView)!!
            val merged = collectSemantics(root.semanticsOwner.rootSemanticsNode)
            val sibling = merged.first { it.config.getOrNull(SemanticsProperties.TestTag) == "zero_sib" }
            assertEquals("Opacity=0 Package must preserve weight(1f) so sibling stays half width", 150f, sibling.boundsInRoot.width, 1f)
            assertNull("Opacity=0 matched Package child must stay hidden", merged.firstOrNull { it.config.getOrNull(SemanticsProperties.TestTag) == "zero_pkg" })
            dispatchTap(root as View, 50f, 20f)
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertNull("Opacity=0 matched Package child must not select on tap", stateStore.selectedPackageId)
        } finally {
            destroyActivity(controller)
        }
    }

    @Test
    fun `stretched row unwraps Package to preserve child Button flex widths`() {
        val monthly = ScreenPackageSummary(lookupKey = "monthly", displayName = "Monthly", priceString = "$4.99")
        val annual = ScreenPackageSummary(lookupKey = "annual", displayName = "Annual", priceString = "$29.99")
        val row = ScreenNode(
            type = "Row",
            properties = Json.parseToJsonElement("""{"width":300,"crossAxisAlignment":"stretch"}""").jsonObject,
            children = listOf(
                ScreenNode(
                    type = "Package",
                    properties = Json.parseToJsonElement("""{"key":"monthly"}""").jsonObject,
                    child = ScreenNode(
                        type = "Button",
                        properties = Json.parseToJsonElement("""{"testTag":"pkg_btn_1","flex":1,"fillsWidth":true}""").jsonObject,
                        child = ScreenNode(
                            type = "Text",
                            properties = Json.parseToJsonElement("""{"text":[{"type":"literal","value":"M"}]}""").jsonObject,
                        ),
                    ),
                ),
                ScreenNode(
                    type = "Package",
                    properties = Json.parseToJsonElement("""{"key":"annual"}""").jsonObject,
                    child = ScreenNode(
                        type = "Button",
                        properties = Json.parseToJsonElement("""{"testTag":"pkg_btn_2","flex":1,"fillsWidth":true}""").jsonObject,
                        child = ScreenNode(
                            type = "Text",
                            properties = Json.parseToJsonElement("""{"text":[{"type":"literal","value":"Y"}]}""").jsonObject,
                        ),
                    ),
                ),
            ),
        )
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            val activity = controller.get()
            activity.setContent {
                StandaloneNodePreview(
                    node = row,
                    direction = ScreenTextDirection.LTR,
                    isDark = false,
                    stateStore = FlowStateStore(),
                    actionRouter = null,
                    packages = mapOf("monthly" to monthly, "annual" to annual),
                    reduceMotionOverride = true,
                )
            }
            measureAndLayout(controller)
            val root = findRootForTest(activity.window.decorView)!!
            val nodes = collectSemantics(root.semanticsOwner.unmergedRootSemanticsNode)
            val btn1 = nodes.first { it.config.getOrNull(SemanticsProperties.TestTag) == "pkg_btn_1" }
            val btn2 = nodes.first { it.config.getOrNull(SemanticsProperties.TestTag) == "pkg_btn_2" }
            assertEquals("Stretched Row must preserve equal flex widths for Package>Button", btn1.boundsInRoot.width, btn2.boundsInRoot.width, 1f)
            assertEquals(150f, btn1.boundsInRoot.width, 1f)
        } finally {
            destroyActivity(controller)
        }
    }

    @Test
    fun `auto height stretched Row matches tallest sibling and skips nested hidden Match`() {
        val stack = ScreenNode(
            type = "Stack",
            properties = Json.parseToJsonElement("""{"alignment":"topLeading"}""").jsonObject,
            children = listOf(
                ScreenNode(
                    type = "Row",
                    properties = Json.parseToJsonElement(
                        """{"testTag":"auto_stretch_row","crossAxisAlignment":"stretch","spacing":12}""",
                    ).jsonObject,
                    children = listOf(
                        ScreenNode(
                            type = "Container",
                            properties = Json.parseToJsonElement("""{"testTag":"stretch_tall","width":80,"height":56}""").jsonObject,
                        ),
                        ScreenNode(
                            type = "Match",
                            properties = Json.parseToJsonElement(
                                """{"cases":[{"when":"true","child":{"type":"Package","key":"missing_pkg","child":{"type":"Container","testTag":"hidden_nested_pkg","width":80,"height":40}}}]}""",
                            ).jsonObject,
                        ),
                        ScreenNode(
                            type = "Container",
                            properties = Json.parseToJsonElement("""{"testTag":"stretch_short","width":80}""").jsonObject,
                        ),
                    ),
                ),
            ),
        )
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            val activity = controller.get()
            activity.setContent {
                StandaloneNodePreview(
                    node = stack,
                    direction = ScreenTextDirection.LTR,
                    isDark = false,
                    stateStore = FlowStateStore(),
                    actionRouter = null,
                    reduceMotionOverride = true,
                )
            }
            measureAndLayout(controller, widthPx = 1080, heightPx = 1920)
            val root = findRootForTest(activity.window.decorView)!!
            val nodes = collectSemantics(root.semanticsOwner.unmergedRootSemanticsNode)
            val row = nodes.first { it.config.getOrNull(SemanticsProperties.TestTag) == "auto_stretch_row" }
            val tall = nodes.first { it.config.getOrNull(SemanticsProperties.TestTag) == "stretch_tall" }
            val short = nodes.first { it.config.getOrNull(SemanticsProperties.TestTag) == "stretch_short" }
            assertEquals("Auto-height stretched Row must size to tallest sibling, not viewport", 56f, row.boundsInRoot.height, 1f)
            assertEquals(56f, tall.boundsInRoot.height, 1f)
            assertEquals(56f, short.boundsInRoot.height, 1f)
            assertNull(nodes.firstOrNull { it.config.getOrNull(SemanticsProperties.TestTag) == "hidden_nested_pkg" })
            assertEquals("Hidden Match>Package must leave zero phantom spacing gap", 12f, short.boundsInRoot.left - tall.boundsInRoot.right, 1f)
        } finally {
            destroyActivity(controller)
        }
    }

    @Test
    fun `nested unbounded HScroll renders safely while bounded nested HScroll stays scrollable`() {
        val outer = ScreenNode(
            type = "HScroll",
            properties = Json.parseToJsonElement("""{"testTag":"outer_hscroll","width":200}""").jsonObject,
            children = listOf(
                ScreenNode(
                    type = "Column",
                    properties = Json.parseToJsonElement("""{"spacing":8}""").jsonObject,
                    children = listOf(
                        ScreenNode(
                            type = "HScroll",
                            properties = Json.parseToJsonElement("""{"testTag":"unbounded_inner_hscroll","spacing":8}""").jsonObject,
                            children = listOf(
                                ScreenNode(type = "Container", properties = Json.parseToJsonElement("""{"testTag":"inner_a","width":120,"height":30}""").jsonObject),
                                ScreenNode(type = "Container", properties = Json.parseToJsonElement("""{"testTag":"inner_b","width":120,"height":30}""").jsonObject),
                            ),
                        ),
                        ScreenNode(
                            type = "HScroll",
                            properties = Json.parseToJsonElement("""{"testTag":"bounded_inner_hscroll","width":100,"spacing":8}""").jsonObject,
                            children = listOf(
                                ScreenNode(type = "Container", properties = Json.parseToJsonElement("""{"testTag":"bounded_a","width":120,"height":30}""").jsonObject),
                                ScreenNode(type = "Container", properties = Json.parseToJsonElement("""{"testTag":"bounded_b","width":120,"height":30}""").jsonObject),
                            ),
                        ),
                    ),
                ),
            ),
        )
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            val activity = controller.get()
            activity.setContent {
                StandaloneNodePreview(
                    node = outer,
                    direction = ScreenTextDirection.LTR,
                    isDark = false,
                    stateStore = FlowStateStore(),
                    actionRouter = null,
                    reduceMotionOverride = true,
                )
            }
            measureAndLayout(controller)
            val root = findRootForTest(activity.window.decorView)!!
            val nodes = collectSemantics(root.semanticsOwner.unmergedRootSemanticsNode)
            val innerA = nodes.first { it.config.getOrNull(SemanticsProperties.TestTag) == "inner_a" }
            val innerB = nodes.first { it.config.getOrNull(SemanticsProperties.TestTag) == "inner_b" }
            assertEquals(120f, innerA.boundsInRoot.width, 1f)
            assertEquals(8f, innerB.boundsInRoot.left - innerA.boundsInRoot.right, 1f)
            val unboundedInner = nodes.first { it.config.getOrNull(SemanticsProperties.TestTag) == "unbounded_inner_hscroll" }
            val boundedInner = nodes.first { it.config.getOrNull(SemanticsProperties.TestTag) == "bounded_inner_hscroll" }
            assertNull(unboundedInner.config.getOrNull(SemanticsProperties.HorizontalScrollAxisRange))
            assertNotNull(boundedInner.config.getOrNull(SemanticsProperties.HorizontalScrollAxisRange))
        } finally {
            destroyActivity(controller)
        }
    }

    @Test
    fun `standalone Choice SelectionIndicator is selectable when visible and inert during delayed entrance`() {
        val stateStore = FlowStateStore()
        val group = ScreenNode(
            type = "ChoiceGroup",
            properties = Json.parseToJsonElement("""{"name":"solo_plan","select":"one","spacing":0}""").jsonObject,
            children = listOf(
                ScreenNode(
                    type = "Choice",
                    properties = Json.parseToJsonElement("""{"value":"opt_a"}""").jsonObject,
                    child = ScreenNode(
                        type = "SelectionIndicator",
                        properties = Json.parseToJsonElement("""{"testTag":"solo_indicator","width":32,"height":32}""").jsonObject,
                    ),
                ),
                ScreenNode(
                    type = "Choice",
                    properties = Json.parseToJsonElement("""{"value":"opt_b"}""").jsonObject,
                    child = ScreenNode(
                        type = "SelectionIndicator",
                        properties = Json.parseToJsonElement("""{"testTag":"delayed_solo_indicator","width":32,"height":32}""").jsonObject,
                        motion = com.appactor.screens.NodeMotion(
                            enter = com.appactor.screens.EnterMotion(
                                preset = "fade",
                                durationMs = 200,
                                delayMs = 600,
                                curve = com.appactor.screens.MotionCurve.EASE_OUT,
                            ),
                        ),
                    ),
                ),
            ),
        )
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            val activity = controller.get()
            activity.setContent {
                StandaloneNodePreview(
                    node = group,
                    direction = ScreenTextDirection.LTR,
                    isDark = false,
                    stateStore = stateStore,
                    actionRouter = null,
                    reduceMotionOverride = false,
                )
            }
            // Measure synchronously before the 600ms entrance delay elapses.
            Snapshot.sendApplyNotifications()
            val decor = activity.window.decorView
            val wSpec = View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY)
            val hSpec = View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.AT_MOST)
            decor.measure(wSpec, hSpec)
            decor.layout(0, 0, 1080, decor.measuredHeight)
            val root = findRootForTest(decor)!!
            val merged = collectSemantics(root.semanticsOwner.rootSemanticsNode)
            val delayed = merged.firstOrNull { it.config.getOrNull(SemanticsProperties.TestTag) == "delayed_solo_indicator" }
            assertTrue(
                "Delayed standalone SelectionIndicator Choice must not be selectable before entrance completes",
                delayed == null || (
                    delayed.config.getOrNull(SemanticsProperties.Selected) == null &&
                        delayed.config.getOrNull(androidx.compose.ui.semantics.SemanticsActions.OnClick) == null
                    ),
            )
            val solo = merged.first { it.config.getOrNull(SemanticsProperties.TestTag) == "solo_indicator" }
            assertEquals(false, solo.config.getOrNull(SemanticsProperties.Selected))
            assertNotNull(solo.config.getOrNull(androidx.compose.ui.semantics.SemanticsActions.OnClick))

            val composeView = root as View
            // Tap where the delayed 32x32 indicator sits directly below the first 32x32 indicator.
            dispatchTap(composeView, solo.boundsInRoot.center.x, solo.boundsInRoot.bottom + 16f)
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(16, TimeUnit.MILLISECONDS)
            assertTrue("Delayed standalone SelectionIndicator must not update selection", stateStore.getChoiceAnswer("solo_plan").isNullOrEmpty())

            // Tap the visible standalone SelectionIndicator.
            dispatchTap(composeView, solo.boundsInRoot.center.x, solo.boundsInRoot.center.y)
            Snapshot.sendApplyNotifications()
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(32, TimeUnit.MILLISECONDS)
            decor.measure(wSpec, hSpec)
            decor.layout(0, 0, 1080, decor.measuredHeight)
            assertEquals(listOf("opt_a"), stateStore.getChoiceAnswer("solo_plan"))
            val soloAfter = collectSemantics(root.semanticsOwner.rootSemanticsNode)
                .first { it.config.getOrNull(SemanticsProperties.TestTag) == "solo_indicator" }
            assertEquals(true, soloAfter.config.getOrNull(SemanticsProperties.Selected))
        } finally {
            destroyActivity(controller)
        }
    }

    @Test
    fun `nested HScroll inside fixed-width intermediate Container stays scrollable while unbounded Column skips scroll`() {
        val outer = ScreenNode(
            type = "HScroll",
            properties = Json.parseToJsonElement("""{"testTag":"outer_card_hscroll","width":200}""").jsonObject,
            children = listOf(
                ScreenNode(
                    type = "Container",
                    properties = Json.parseToJsonElement("""{"width":240}""").jsonObject,
                    child = ScreenNode(
                        type = "HScroll",
                        properties = Json.parseToJsonElement("""{"testTag":"card_inner_hscroll","spacing":8}""").jsonObject,
                        children = listOf(
                            ScreenNode(type = "Container", properties = Json.parseToJsonElement("""{"width":160,"height":30}""").jsonObject),
                            ScreenNode(type = "Container", properties = Json.parseToJsonElement("""{"width":160,"height":30}""").jsonObject),
                        ),
                    ),
                ),
                ScreenNode(
                    type = "Container",
                    properties = Json.parseToJsonElement("""{"maxWidth":240}""").jsonObject,
                    child = ScreenNode(
                        type = "HScroll",
                        properties = Json.parseToJsonElement("""{"testTag":"maxw_inner_hscroll","spacing":8}""").jsonObject,
                        children = listOf(
                            ScreenNode(type = "Container", properties = Json.parseToJsonElement("""{"width":160,"height":30}""").jsonObject),
                            ScreenNode(type = "Container", properties = Json.parseToJsonElement("""{"width":160,"height":30}""").jsonObject),
                        ),
                    ),
                ),
                ScreenNode(
                    type = "Column",
                    properties = Json.parseToJsonElement("""{"spacing":8}""").jsonObject,
                    children = listOf(
                        ScreenNode(
                            type = "HScroll",
                            properties = Json.parseToJsonElement("""{"testTag":"unbounded_col_hscroll","spacing":8}""").jsonObject,
                            children = listOf(
                                ScreenNode(type = "Container", properties = Json.parseToJsonElement("""{"width":120,"height":30}""").jsonObject),
                                ScreenNode(type = "Container", properties = Json.parseToJsonElement("""{"width":120,"height":30}""").jsonObject),
                            ),
                        ),
                    ),
                ),
            ),
        )
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            val activity = controller.get()
            activity.setContent {
                StandaloneNodePreview(
                    node = outer,
                    direction = ScreenTextDirection.LTR,
                    isDark = false,
                    stateStore = FlowStateStore(),
                    actionRouter = null,
                    reduceMotionOverride = true,
                )
            }
            measureAndLayout(controller)
            val root = findRootForTest(activity.window.decorView)!!
            val nodes = collectSemantics(root.semanticsOwner.unmergedRootSemanticsNode)
            val cardInner = nodes.first { it.config.getOrNull(SemanticsProperties.TestTag) == "card_inner_hscroll" }
            val maxWInner = nodes.first { it.config.getOrNull(SemanticsProperties.TestTag) == "maxw_inner_hscroll" }
            val unboundedInner = nodes.first { it.config.getOrNull(SemanticsProperties.TestTag) == "unbounded_col_hscroll" }
            assertNotNull(cardInner.config.getOrNull(SemanticsProperties.HorizontalScrollAxisRange))
            assertNotNull(maxWInner.config.getOrNull(SemanticsProperties.HorizontalScrollAxisRange))
            assertNull(unboundedInner.config.getOrNull(SemanticsProperties.HorizontalScrollAxisRange))
        } finally {
            destroyActivity(controller)
        }
    }

    @Test
    fun `hardware shadow caster insets strictly inside nodeRect and scales corner radii`() {
        val standard = computeShadowCasterGeometry(
            widthPx = 200f,
            heightPx = 100f,
            tlBase = 20f,
            trBase = 16f,
            brBase = 12f,
            blBase = 8f,
        )
        assertEquals(1.5f, standard.insetPx, 1e-4f)
        assertEquals(RectF(1.5f, 1.5f, 198.5f, 98.5f), standard.rect)
        assertEquals(18.5f, standard.topLeftRadiusPx, 1e-4f)
        assertEquals(14.5f, standard.topRightRadiusPx, 1e-4f)
        assertEquals(10.5f, standard.bottomRightRadiusPx, 1e-4f)
        assertEquals(6.5f, standard.bottomLeftRadiusPx, 1e-4f)

        val tiny = computeShadowCasterGeometry(
            widthPx = 2f,
            heightPx = 4f,
            tlBase = 2f,
            trBase = 0f,
            brBase = 1f,
            blBase = 0f,
        )
        assertEquals(0.5f, tiny.insetPx, 1e-4f)
        assertEquals(RectF(0.5f, 0.5f, 1.5f, 3.5f), tiny.rect)
        assertEquals(1.5f, tiny.topLeftRadiusPx, 1e-4f)
        assertEquals(0f, tiny.topRightRadiusPx, 1e-4f)
        assertEquals(0.5f, tiny.bottomRightRadiusPx, 1e-4f)
        assertEquals(0f, tiny.bottomLeftRadiusPx, 1e-4f)

        assertEquals(0f, computeShadowCasterInset(0f, 10f), 1e-4f)
    }

    @Test
    fun `delayed Choice opacity zero Marquee pass-through and Sequence skipOffset`() {
        val stateStore = FlowStateStore()
        val overlayStack = ScreenNode(
            type = "Column",
            properties = Json.parseToJsonElement("""{"spacing":12}""").jsonObject,
            children = listOf(
                ScreenNode(
                    type = "ChoiceGroup",
                    properties = Json.parseToJsonElement("""{"name":"plan","select":"one"}""").jsonObject,
                    children = listOf(
                        ScreenNode(
                            type = "Choice",
                            properties = Json.parseToJsonElement("""{"value":"pro"}""").jsonObject,
                            child = ScreenNode(
                                type = "Container",
                                properties = Json.parseToJsonElement("""{"testTag":"delayed_choice","width":120,"height":60}""").jsonObject,
                                motion = com.appactor.screens.NodeMotion(
                                    enter = com.appactor.screens.EnterMotion(
                                        preset = "fade",
                                        durationMs = 200,
                                        delayMs = 600,
                                        curve = com.appactor.screens.MotionCurve.EASE_OUT,
                                    ),
                                ),
                            ),
                        ),
                    ),
                ),
                ScreenNode(
                    type = "Stack",
                    properties = Json.parseToJsonElement("""{"width":240,"height":80}""").jsonObject,
                    children = listOf(
                        ScreenNode(
                            type = "HScroll",
                            properties = Json.parseToJsonElement("""{"testTag":"under_hscroll","width":240,"height":80}""").jsonObject,
                            children = listOf(
                                ScreenNode(type = "Container", properties = Json.parseToJsonElement("""{"width":160,"height":80}""").jsonObject),
                                ScreenNode(type = "Container", properties = Json.parseToJsonElement("""{"width":160,"height":80}""").jsonObject),
                                ScreenNode(type = "Container", properties = Json.parseToJsonElement("""{"width":160,"height":80}""").jsonObject),
                            ),
                        ),
                        ScreenNode(
                            type = "Marquee",
                            properties = Json.parseToJsonElement("""{"opacity":0,"width":240,"height":80}""").jsonObject,
                            marquee = com.appactor.screens.MarqueeModel(
                                speed = 0.0,
                                pauseOnTouch = true,
                                children = listOf(
                                    ScreenNode(
                                        type = "Text",
                                        properties = Json.parseToJsonElement("""{"text":[{"type":"literal","value":"Ghost"}]}""").jsonObject,
                                    ),
                                ),
                            ),
                        ),
                    ),
                ),
            ),
        )
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            val activity = controller.get()
            activity.setContent {
                StandaloneNodePreview(
                    node = overlayStack,
                    direction = ScreenTextDirection.LTR,
                    isDark = false,
                    stateStore = stateStore,
                    actionRouter = null,
                    reduceMotionOverride = false,
                )
            }
            Snapshot.sendApplyNotifications()
            val decor = activity.window.decorView
            val wSpec = View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY)
            val hSpec = View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.AT_MOST)
            decor.measure(wSpec, hSpec)
            decor.layout(0, 0, 1080, decor.measuredHeight)
            val root = findRootForTest(decor)!!
            val merged = collectSemantics(root.semanticsOwner.rootSemanticsNode)
            val delayedChoice = merged.firstOrNull { it.config.getOrNull(SemanticsProperties.TestTag) == "delayed_choice" }
            assertTrue(
                "Delayed Choice must not be selectable before entrance completes",
                delayedChoice == null || (
                    delayedChoice.config.getOrNull(SemanticsProperties.Selected) == null &&
                        delayedChoice.config.getOrNull(androidx.compose.ui.semantics.SemanticsActions.OnClick) == null
                    ),
            )
            val composeView = root as View
            dispatchTap(composeView, 40f, 30f)
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(16, TimeUnit.MILLISECONDS)
            assertTrue("Delayed Choice tap must not update answer", stateStore.getChoiceAnswer("plan").isNullOrEmpty())

            val hscroll = collectSemantics(root.semanticsOwner.unmergedRootSemanticsNode)
                .first { it.config.getOrNull(SemanticsProperties.TestTag) == "under_hscroll" }
            val beforeScroll = hscroll.config[SemanticsProperties.HorizontalScrollAxisRange].value()
            dispatchHorizontalDrag(composeView, startX = 200f, endX = 40f, y = hscroll.boundsInRoot.center.y)
            decor.measure(wSpec, hSpec)
            decor.layout(0, 0, 1080, decor.measuredHeight)
            val afterScroll = collectSemantics(root.semanticsOwner.unmergedRootSemanticsNode)
                .first { it.config.getOrNull(SemanticsProperties.TestTag) == "under_hscroll" }
                .config[SemanticsProperties.HorizontalScrollAxisRange].value()
            assertTrue("Opacity=0 Marquee must pass horizontal drag through, before=$beforeScroll after=$afterScroll", afterScroll > beforeScroll)
        } finally {
            destroyActivity(controller)
        }

        // Sequence skipOffset prevents double-applying static offsetX on Image, Timeline, Grid, and Wrap.
        val seqParts = (0..3).map { idx ->
            com.appactor.screens.SequencePart(
                index = idx,
                name = "p$idx",
                initial = mapOf("offsetX" to com.appactor.screens.SequenceValue.Number(10.0)),
            )
        }
        val seqNode = ScreenNode(
            type = "Sequence",
            properties = Json.parseToJsonElement("""{"width":300,"height":300}""").jsonObject,
            sequence = com.appactor.screens.SequenceModel(
                parts = seqParts,
                totalDurationMs = 1000.0,
                stillSampleMs = 0.0,
                viewWidth = 300.0,
                viewHeight = 300.0,
                children = listOf(
                    ScreenNode(
                        type = "Column",
                        properties = Json.parseToJsonElement("""{"testTag":"seq_col","width":300}""").jsonObject,
                        children = listOf(
                            ScreenNode(
                                type = "Image",
                                properties = Json.parseToJsonElement("""{"testTag":"seq_image","partIndex":0,"width":40,"height":20,"offset":{"x":50,"y":0},"source":"https://example.com/a.png"}""").jsonObject,
                            ),
                            ScreenNode(
                                type = "Timeline",
                                properties = Json.parseToJsonElement("""{"testTag":"seq_timeline","partIndex":1,"width":80,"offset":{"x":50,"y":0}}""").jsonObject,
                                children = listOf(
                                    ScreenNode(
                                        type = "TimelineItem",
                                        child = ScreenNode(type = "Container", properties = Json.parseToJsonElement("""{"width":20,"height":20}""").jsonObject),
                                    ),
                                ),
                            ),
                            ScreenNode(
                                type = "Grid",
                                properties = Json.parseToJsonElement("""{"testTag":"seq_grid","partIndex":2,"columns":1,"width":60,"height":20,"offset":{"x":50,"y":0}}""").jsonObject,
                                children = listOf(
                                    ScreenNode(type = "Container", properties = Json.parseToJsonElement("""{"width":20,"height":20}""").jsonObject),
                                ),
                            ),
                            ScreenNode(
                                type = "Wrap",
                                properties = Json.parseToJsonElement("""{"testTag":"seq_wrap","partIndex":3,"width":60,"height":20,"offset":{"x":50,"y":0}}""").jsonObject,
                                children = listOf(
                                    ScreenNode(type = "Container", properties = Json.parseToJsonElement("""{"width":20,"height":20}""").jsonObject),
                                ),
                            ),
                        ),
                    ),
                ),
            ),
        )
        val seqController = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            val activity = seqController.get()
            activity.setContent {
                StandaloneNodePreview(
                    node = seqNode,
                    direction = ScreenTextDirection.LTR,
                    isDark = false,
                    stateStore = FlowStateStore(),
                    actionRouter = null,
                    reduceMotionOverride = true,
                )
            }
            measureAndLayout(seqController)
            val root = findRootForTest(activity.window.decorView)!!
            val nodes = collectSemantics(root.semanticsOwner.unmergedRootSemanticsNode)
            for (tag in listOf("seq_image", "seq_timeline", "seq_grid", "seq_wrap")) {
                val n = nodes.first { it.config.getOrNull(SemanticsProperties.TestTag) == tag }
                assertTrue(
                    "Sequence-controlled $tag must skip static offsetX=50 (left=${n.boundsInRoot.left})",
                    n.boundsInRoot.left < 20f,
                )
            }
        } finally {
            destroyActivity(seqController)
        }
    }

    private fun dispatchHorizontalDrag(view: View, startX: Float, endX: Float, y: Float) {
        val now = SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, startX, y, 0).apply {
            source = android.view.InputDevice.SOURCE_TOUCHSCREEN
        }
        view.dispatchTouchEvent(down)
        down.recycle()
        val steps = 8
        for (i in 1..steps) {
            val x = startX + (endX - startX) * (i.toFloat() / steps)
            val move = MotionEvent.obtain(now, now + i * 16L, MotionEvent.ACTION_MOVE, x, y, 0).apply {
                source = android.view.InputDevice.SOURCE_TOUCHSCREEN
            }
            view.dispatchTouchEvent(move)
            move.recycle()
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(16, TimeUnit.MILLISECONDS)
        }
        val up = MotionEvent.obtain(now, now + (steps + 1) * 16L, MotionEvent.ACTION_UP, endX, y, 0).apply {
            source = android.view.InputDevice.SOURCE_TOUCHSCREEN
        }
        view.dispatchTouchEvent(up)
        up.recycle()
    }

    private fun dispatchTap(view: View, x: Float, y: Float) {
        val now = SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, x, y, 0).apply {
            source = android.view.InputDevice.SOURCE_TOUCHSCREEN
        }
        val up = MotionEvent.obtain(now, now + 20L, MotionEvent.ACTION_UP, x, y, 0).apply {
            source = android.view.InputDevice.SOURCE_TOUCHSCREEN
        }
        view.dispatchTouchEvent(down)
        view.dispatchTouchEvent(up)
        down.recycle()
        up.recycle()
    }

    private fun dispatchVerticalDrag(view: View, x: Float, startY: Float, endY: Float) {
        val now = SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, x, startY, 0).apply {
            source = android.view.InputDevice.SOURCE_TOUCHSCREEN
        }
        view.dispatchTouchEvent(down)
        down.recycle()
        val steps = 8
        for (i in 1..steps) {
            val y = startY + (endY - startY) * (i.toFloat() / steps)
            val move = MotionEvent.obtain(now, now + i * 16L, MotionEvent.ACTION_MOVE, x, y, 0).apply {
                source = android.view.InputDevice.SOURCE_TOUCHSCREEN
            }
            view.dispatchTouchEvent(move)
            move.recycle()
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(16, TimeUnit.MILLISECONDS)
        }
        val up = MotionEvent.obtain(now, now + (steps + 1) * 16L, MotionEvent.ACTION_UP, x, endY, 0).apply {
            source = android.view.InputDevice.SOURCE_TOUCHSCREEN
        }
        view.dispatchTouchEvent(up)
        up.recycle()
    }

    private fun measureAndLayout(
        controller: org.robolectric.android.controller.ActivityController<ComponentActivity>,
        widthPx: Int = 1080,
        heightPx: Int = 1920,
    ) {
        Snapshot.sendApplyNotifications()
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(32, TimeUnit.MILLISECONDS)
        val decor = controller.get().window.decorView
        val wSpec = View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY)
        val hSpec = View.MeasureSpec.makeMeasureSpec(heightPx, View.MeasureSpec.EXACTLY)
        decor.measure(wSpec, hSpec)
        decor.layout(0, 0, widthPx, heightPx)
        Snapshot.sendApplyNotifications()
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(32, TimeUnit.MILLISECONDS)
        decor.measure(wSpec, hSpec)
        decor.layout(0, 0, widthPx, heightPx)
    }

    private fun findRootForTest(view: View): RootForTest? {
        if (view is RootForTest) return view
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                findRootForTest(view.getChildAt(i))?.let { return it }
            }
        }
        return null
    }

    private fun collectSemantics(node: SemanticsNode, out: MutableList<SemanticsNode> = mutableListOf()): List<SemanticsNode> {
        out.add(node)
        node.children.forEach { collectSemantics(it, out) }
        return out
    }

    private fun destroyActivity(controller: org.robolectric.android.controller.ActivityController<ComponentActivity>) {
        controller.pause().stop().destroy()
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(16, TimeUnit.MILLISECONDS)
    }
}
