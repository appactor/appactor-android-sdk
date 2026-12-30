package com.appactor.ui

import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.MotionEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.state.ToggleableState
import com.appactor.screens.FlowStateStore
import java.util.concurrent.TimeUnit
import androidx.test.core.app.ApplicationProvider
import com.appactor.screens.AmbientMotion
import com.appactor.screens.EnterMotion
import com.appactor.screens.MotionColorScheme
import com.appactor.screens.MotionCurve
import com.appactor.screens.MotionCurves
import com.appactor.screens.NodeMotion
import com.appactor.screens.ResolvedFlow
import com.appactor.screens.ResolvedFlowDecoder
import com.appactor.screens.ScreenNode
import com.appactor.screens.ScreenTextDirection
import com.appactor.screens.SequenceSampleValue
import com.appactor.screens.SequenceSampler
import com.appactor.screens.partIndex
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AppActorUiMotionTest {

    private data class GoldenSceneFixture(
        val file: String,
        val id: String,
        val flow: ResolvedFlow,
    )

    private fun loadGoldenScenes(): List<GoldenSceneFixture> {
        val stream = checkNotNull(javaClass.classLoader?.getResourceAsStream("fixtures/motion-scenes-v1.json")) {
            "Missing fixtures/motion-scenes-v1.json in test resources"
        }
        val raw = stream.bufferedReader().use { it.readText() }
        val root = Json.parseToJsonElement(raw).jsonObject
        val scenes = root["scenes"]!!.jsonArray
        return scenes.map { elem ->
            val obj = elem.jsonObject
            GoldenSceneFixture(
                file = obj["file"]!!.jsonPrimitive.content,
                id = obj["id"]!!.jsonPrimitive.content,
                flow = ResolvedFlowDecoder.decode(obj["flow"]!!.toString()),
            )
        }
    }

    private fun findNodesByType(node: ScreenNode?, targetType: String, out: MutableList<ScreenNode>) {
        if (node == null) return
        if (node.type == targetType) out.add(node)
        findNodesByType(node.child, targetType, out)
        node.children.forEach { findNodesByType(it, targetType, out) }
    }

    @Before
    fun setUp() {
        runCatching {
            val disp = androidx.compose.ui.platform.AndroidUiDispatcher.Main[kotlin.coroutines.ContinuationInterceptor] ?: return@runCatching
            val cls = disp.javaClass
            val lock = cls.getDeclaredField("lock").apply { isAccessible = true }.get(disp)
            synchronized(lock) {
                cls.getDeclaredField("scheduledTrampolineDispatch").apply { isAccessible = true }.setBoolean(disp, false)
                cls.getDeclaredField("scheduledFrameDispatch").apply { isAccessible = true }.setBoolean(disp, false)
                val toRun = cls.getDeclaredField("toRunTrampolined").apply { isAccessible = true }.get(disp) as Collection<*>
                if (toRun.isNotEmpty()) {
                    val handler = cls.getDeclaredField("handler").apply { isAccessible = true }.get(disp) as android.os.Handler
                    val callback = cls.getDeclaredField("dispatchCallback").apply { isAccessible = true }.get(disp) as Runnable
                    cls.getDeclaredField("scheduledTrampolineDispatch").apply { isAccessible = true }.setBoolean(disp, true)
                    handler.post(callback)
                }
            }
        }
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    private fun destroyActivity(controller: org.robolectric.android.controller.ActivityController<ComponentActivity>) {
        Snapshot.sendApplyNotifications()
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(32, TimeUnit.MILLISECONDS)
        controller.pause().stop().destroy()
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(32, TimeUnit.MILLISECONDS)
    }

    private fun collectSemantics(node: SemanticsNode, out: MutableList<SemanticsNode>) {
        out.add(node)
        node.children.forEach { collectSemantics(it, out) }
    }

    @Test
    fun `all 14 golden motion scenes decode and sample matching screens MotionMath across phases`() {
        val scenes = loadGoldenScenes()
        assertEquals("Expected all 14 golden motion scenes", 14, scenes.size)

        var sequenceSceneCount = 0
        for (scene in scenes) {
            val screen = scene.flow.screenById(scene.id)
            assertNotNull("Screen missing for ${scene.file}", screen)
            val bodyChild = screen!!.body?.child
            assertNotNull("Body child missing for ${scene.file}", bodyChild)

            val sequences = mutableListOf<ScreenNode>()
            findNodesByType(bodyChild, "Sequence", sequences)
            for (seqNode in sequences) {
                sequenceSceneCount += 1
                val seq = checkNotNull(seqNode.sequence) { "Sequence model null in ${scene.file}" }
                assertTrue("Sequence duration must be > 0 in ${scene.file}", seq.totalDurationMs > 0.0)
                assertTrue("Sequence parts must be non-empty in ${scene.file}", seq.parts.isNotEmpty())
                assertTrue("Sequence phases must be non-empty in ${scene.file}", seq.phases.isNotEmpty())

                for (scheme in listOf(MotionColorScheme.LIGHT, MotionColorScheme.DARK)) {
                    val controller = SequenceFrameController(
                        sequence = seq,
                        initialIsDark = scheme == MotionColorScheme.DARK,
                        initialSample = SequenceSampler.sampleSequence(seq, 0.0, scheme),
                    )
                    // Start frame matches MotionMath exactly.
                    val expectedStart = SequenceSampler.sampleSequence(seq, 0.0, scheme)
                    assertEquals(expectedStart, controller.sample)

                    // Mid-phase frame for every phase matches MotionMath exactly.
                    for (phase in seq.phases) {
                        val midMs = phase.startMs + (phase.endMs - phase.startMs) * 0.5
                        controller.seekTo(midMs)
                        val expectedMid = SequenceSampler.sampleSequence(seq, midMs, scheme)
                        assertEquals("Mid-phase mismatch in ${scene.file}/${phase.name}", expectedMid, controller.sample)
                    }

                    // Still frame (Reduce Motion) matches sampleStillSequence exactly.
                    controller.applyStillFrame()
                    val expectedStill = SequenceSampler.sampleStillSequence(seq, scheme)
                    assertEquals("Still frame mismatch in ${scene.file}", expectedStill, controller.sample)
                }
            }
        }
        assertEquals("Expected 10 compiled <Sequence> golden scenes", 10, sequenceSceneCount)
    }

    @Test
    fun `sequence numeric partIndex targeting proportional fit morph rect reveal clip and decorative progressbar`() {
        val scenes = loadGoldenScenes()
        val morphScene = scenes.first { it.id == "dynamic_island_morph" }
        val seqNode = mutableListOf<ScreenNode>().also {
            findNodesByType(morphScene.flow.screenById(morphScene.id)!!.body?.child, "Sequence", it)
        }.single()
        val seq = seqNode.sequence!!

        // Verify numeric partIndex nodes match compiled parts table.
        val islandChild = seq.children.single().children.single()
        assertEquals(0, islandChild.partIndex)
        assertEquals("island", seq.parts[0].name)

        // Aspect-fit scaling preserves proportions inside wider & taller containers.
        val wideFit = SequenceLayoutMath.computeStageFit(600f, 120f, 300.0, 120.0)
        assertEquals(1f, wideFit.scale, 1e-4f)
        assertEquals(150f, wideFit.offsetXPx, 1e-4f)
        assertEquals(0f, wideFit.offsetYPx, 1e-4f)

        val scaledFit = SequenceLayoutMath.computeStageFit(150f, 120f, 300.0, 120.0)
        assertEquals(0.5f, scaledFit.scale, 1e-4f)
        assertEquals(0f, scaledFit.offsetXPx, 1e-4f)
        assertEquals(30f, scaledFit.offsetYPx, 1e-4f)

        // Layout-safe morph surface rect stays centered on base box without relayout.
        val morphRect = SequenceLayoutMath.computeMorphSurfaceRect(
            baseWidth = 124f,
            baseHeight = 36f,
            morphWidthPx = 248f,
            morphHeightPx = 72f,
        )
        assertEquals(-62f, morphRect.left, 1e-4f)
        assertEquals(-18f, morphRect.top, 1e-4f)
        assertEquals(248f, morphRect.width, 1e-4f)
        assertEquals(72f, morphRect.height, 1e-4f)

        // Reveal clip respects direction & RTL mirroring.
        assertEquals(Rect(0f, 0f, 200f, 50f), SequenceLayoutMath.computeRevealClipRect(200f, 100f, 0.5f, "top", false))
        assertEquals(Rect(0f, 50f, 200f, 100f), SequenceLayoutMath.computeRevealClipRect(200f, 100f, 0.5f, "bottom", false))
        assertEquals(Rect(0f, 0f, 100f, 100f), SequenceLayoutMath.computeRevealClipRect(200f, 100f, 0.5f, "leading", false))
        assertEquals(Rect(100f, 0f, 200f, 100f), SequenceLayoutMath.computeRevealClipRect(200f, 100f, 0.5f, "leading", true))

        // Render scene 14 (<ProgressBar variant="ring"> inside <Sequence>) and confirm progress semantics are cleared.
        val ringScene = scenes.first { it.id == "watch_countdown_ring" }
        val ringBodyChild = ringScene.flow.screenById(ringScene.id)!!.body!!.child!!
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = controller.get()
        activity.setContent {
            AppActorUI.AppActorNodePreview(
                node = ringBodyChild,
                direction = ScreenTextDirection.LTR,
                isDark = false,
                reduceMotion = true,
            )
        }
        Snapshot.sendApplyNotifications()
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(32, TimeUnit.MILLISECONDS)
        val decor = activity.window.decorView
        val wSpec = android.view.View.MeasureSpec.makeMeasureSpec(1080, android.view.View.MeasureSpec.EXACTLY)
        val hSpec = android.view.View.MeasureSpec.makeMeasureSpec(1920, android.view.View.MeasureSpec.AT_MOST)
        decor.measure(wSpec, hSpec)
        decor.layout(0, 0, 1080, decor.measuredHeight)
        Snapshot.sendApplyNotifications()
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(32, TimeUnit.MILLISECONDS)
        decor.measure(wSpec, hSpec)
        decor.layout(0, 0, 1080, decor.measuredHeight)

        val rootForTest = findRootForTest(decor)
        assertNotNull("AndroidComposeView RootForTest not found", rootForTest)
        val semanticsNodes = mutableListOf<SemanticsNode>()
        collectSemantics(rootForTest!!.semanticsOwner.unmergedRootSemanticsNode, semanticsNodes)
        val descriptions = semanticsNodes.flatMap {
            it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
        }
        assertTrue(
            "Expected Sequence accessibilityLabel in semantics tree, found: $descriptions",
            descriptions.contains("Watch countdown progress ring"),
        )
        val progressRangeNode = semanticsNodes.firstOrNull {
            it.config.getOrNull(SemanticsProperties.ProgressBarRangeInfo) != null
        }
        assertNull("ProgressBar inside <Sequence> must be decorative (no ProgressBarRangeInfo)", progressRangeNode)
        destroyActivity(controller)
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

    @Test
    fun `reduce motion renders deterministic stillPhase with zero active ticks and settles enter motion`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val originalScale = Settings.Global.getFloat(
            context.contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            1f,
        )
        try {
            Settings.Global.putFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 0f)
            assertTrue(isReduceMotionEnabled(context, override = null))

            val morphScene = loadGoldenScenes().first { it.id == "dynamic_island_morph" }
            val seq = mutableListOf<ScreenNode>().also {
                findNodesByType(morphScene.flow.screenById(morphScene.id)!!.body?.child, "Sequence", it)
            }.single().sequence!!

            val seqController = SequenceFrameController(
                sequence = seq,
                initialIsDark = false,
                initialSample = SequenceSampler.sampleStillSequence(seq, MotionColorScheme.LIGHT),
            )
            assertEquals("expanded", seqController.sample.phaseName)
            assertEquals(248.0, (seqController.sample.byName["island"]!!["width"] as SequenceSampleValue.Number).value, 1e-6)
            assertFalse(
                SequenceLayoutMath.shouldSequenceTick(
                    playWhenVisible = true,
                    isVisible = true,
                    isBackgrounded = false,
                    isCovered = false,
                    isDismissed = false,
                    parentActive = true,
                    isScreenActive = true,
                    isInViewport = true,
                    reduceMotion = true,
                    totalDurationMs = seq.totalDurationMs,
                    loop = seq.loop,
                    elapsedMs = 0.0,
                ),
            )
            assertEquals(0L, seqController.activeTickCount)

            // Under Reduce Motion, enter motion immediately settles at identity and ambient pauses.
            val nodeMotion = NodeMotion(
                enter = EnterMotion(preset = "rise", durationMs = 340, delayMs = 80, curve = MotionCurve.EASE_OUT),
                ambient = AmbientMotion(preset = "float", periodMs = 2400),
            )
            val settled = NodeMotionMath.sampleNodeMotion(
                motion = nodeMotion,
                elapsedMs = 0.0,
                staggerDelayMs = 160,
                isRtl = false,
                reduceMotion = true,
            )
            assertTrue(settled.isIdentity)

            // Without Reduce Motion, stagger delay + curve matches MotionCurves.sampleProgress.
            val midEnter = NodeMotionMath.sampleNodeMotion(
                motion = nodeMotion,
                elapsedMs = 410.0, // delay 80 + stagger 160 = 240 -> 170ms into 340ms (t = 0.5)
                staggerDelayMs = 160,
                isRtl = false,
                reduceMotion = false,
            )
            val expectedProgress = MotionCurves.sampleProgress(
                elapsedMs = 410.0,
                delayMs = 240.0,
                durationMs = 340.0,
                curve = MotionCurve.EASE_OUT,
            ).toFloat()
            assertEquals(expectedProgress, midEnter.alpha, 1e-5f)
            assertEquals(16f * (1f - expectedProgress), midEnter.translationYDp, 1e-4f)
        } finally {
            Settings.Global.putFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, originalScale)
        }
    }

    @Test
    fun `viewport background cover visibility lifecycle pauses and resets off-screen sequence with zero ticks`() {
        val seqScene = loadGoldenScenes().first { it.id == "trial_unlock_sequence" }
        val seq = mutableListOf<ScreenNode>().also {
            findNodesByType(seqScene.flow.screenById(seqScene.id)!!.body?.child, "Sequence", it)
        }.single().sequence!!

        // On-screen & active ticks cleanly.
        assertTrue(
            SequenceLayoutMath.shouldSequenceTick(
                playWhenVisible = true,
                isVisible = true,
                isBackgrounded = false,
                isCovered = false,
                isDismissed = false,
                parentActive = true,
                isScreenActive = true,
                isInViewport = true,
                reduceMotion = false,
                totalDurationMs = seq.totalDurationMs,
                loop = seq.loop,
                elapsedMs = 0.0,
            ),
        )
        // Off-viewport, backgrounded, covered, dismissed, or inactive parent all stop ticking.
        assertFalse(SequenceLayoutMath.shouldSequenceTick(true, true, false, false, false, true, true, isInViewport = false, false, seq.totalDurationMs, seq.loop, 0.0))
        assertFalse(SequenceLayoutMath.shouldSequenceTick(true, true, isBackgrounded = true, false, false, true, true, true, false, seq.totalDurationMs, seq.loop, 0.0))
        assertFalse(SequenceLayoutMath.shouldSequenceTick(true, true, false, isCovered = true, false, true, true, true, false, seq.totalDurationMs, seq.loop, 0.0))
        assertFalse(SequenceLayoutMath.shouldSequenceTick(true, true, false, false, isDismissed = true, true, true, true, false, seq.totalDurationMs, seq.loop, 0.0))
        assertFalse(SequenceLayoutMath.shouldSequenceTick(true, true, false, false, false, parentActive = false, true, true, false, seq.totalDurationMs, seq.loop, 0.0))
        assertFalse(SequenceLayoutMath.shouldSequenceTick(true, isVisible = false, false, false, false, true, true, true, false, seq.totalDurationMs, seq.loop, 0.0))

        // Resetting off-screen sequence rewinds elapsedMs and sample back to t = 0.
        val controller = SequenceFrameController(
            sequence = seq,
            initialIsDark = false,
            initialSample = SequenceSampler.sampleSequence(seq, 0.0, MotionColorScheme.LIGHT),
        )
        controller.advanceBy(500.0)
        assertEquals(1L, controller.activeTickCount)
        assertEquals(500.0, controller.elapsedMs, 1e-6)
        controller.resetToStart()
        assertEquals(0.0, controller.elapsedMs, 1e-6)
        assertEquals(SequenceSampler.sampleSequence(seq, 0.0, MotionColorScheme.LIGHT), controller.sample)

        // Non-looping sequence stops once elapsedMs reaches totalDurationMs.
        assertFalse(SequenceLayoutMath.shouldSequenceTick(true, true, false, false, false, true, true, true, false, 1000.0, loop = false, elapsedMs = 1000.0))

        // playWhenVisible=false still suspends ticks off-viewport (only controls reset-to-zero).
        assertFalse(SequenceLayoutMath.shouldSequenceTick(playWhenVisible = false, true, false, false, false, true, true, isInViewport = false, false, seq.totalDurationMs, seq.loop, 0.0))

        // isCompleted flips once for non-looping sequences when reaching totalDurationMs.
        val nonLoopSeq = seq.copy(loop = false, totalDurationMs = 1000.0)
        val nonLoopCtrl = SequenceFrameController(
            sequence = nonLoopSeq,
            initialIsDark = false,
            initialSample = SequenceSampler.sampleSequence(nonLoopSeq, 0.0, MotionColorScheme.LIGHT),
        )
        assertFalse(nonLoopCtrl.isCompleted)
        nonLoopCtrl.advanceBy(400.0)
        assertFalse(nonLoopCtrl.isCompleted)
        nonLoopCtrl.advanceBy(600.0)
        assertTrue(nonLoopCtrl.isCompleted)
        nonLoopCtrl.resetToStart()
        assertFalse(nonLoopCtrl.isCompleted)

        // Viewport intersection helper rejects off-screen rects.
        assertFalse(isRectVisibleInViewport(Rect(0f, 1000f, 300f, 1200f), viewportWidth = 400, viewportHeight = 900))
        assertTrue(isRectVisibleInViewport(Rect(0f, 800f, 300f, 1000f), viewportWidth = 400, viewportHeight = 900))
    }

    @Test
    fun `marquee seamless dual track math and carousel autoplay pause policy and autonavigate afterMs`() {
        // Logical direction mirroring matches the reference motion runtime.
        assertEquals(-1f, MarqueeMath.computeScrollSign("leading", isRtl = false), 1e-4f)
        assertEquals(1f, MarqueeMath.computeScrollSign("leading", isRtl = true), 1e-4f)
        assertEquals(1f, MarqueeMath.computeScrollSign("trailing", isRtl = false), 1e-4f)
        assertEquals(-1f, MarqueeMath.computeScrollSign("trailing", isRtl = true), 1e-4f)

        // LTR dual tracks remain strictly separated by spanPx with zero gaps.
        val ltr = MarqueeMath.computeTrackOffsets(
            offsetPx = 120f,
            spanPx = 400f,
            groupWidthPx = 388f,
            viewportWidthPx = 320f,
            isRtl = false,
            scrollSign = -1f,
        )
        assertEquals(-280f, ltr.primaryOffsetPx, 1e-4f)
        assertEquals(120f, ltr.cloneOffsetPx, 1e-4f)
        assertEquals(400f, ltr.cloneOffsetPx - ltr.primaryOffsetPx, 1e-4f)

        // RTL dual tracks mirror seamlessly from the right edge.
        val rtl = MarqueeMath.computeTrackOffsets(
            offsetPx = 100f,
            spanPx = 400f,
            groupWidthPx = 388f,
            viewportWidthPx = 320f,
            isRtl = true,
            scrollSign = 1f,
        )
        assertEquals(32f, rtl.primaryOffsetPx, 1e-4f)
        assertEquals(-368f, rtl.cloneOffsetPx, 1e-4f)
        assertEquals(-400f, rtl.cloneOffsetPx - rtl.primaryOffsetPx, 1e-4f)

        // Marquee pauses when dragging, off-viewport, backgrounded, covered, or under Reduce Motion.
        assertTrue(MarqueeMath.shouldMarqueeTick(42.0, 400f, true, false, false, false, true, true, true, false, false))
        assertFalse(MarqueeMath.shouldMarqueeTick(42.0, 400f, true, false, false, false, true, true, true, isDragging = true, false))
        assertFalse(MarqueeMath.shouldMarqueeTick(42.0, 400f, true, false, false, false, true, true, true, false, reduceMotion = true))
        assertFalse(MarqueeMath.shouldMarqueeTick(42.0, 400f, true, false, false, false, true, true, isInViewport = false, false, false))
        assertFalse(MarqueeMath.shouldMarqueeTick(42.0, 400f, true, isBackgrounded = true, false, false, true, true, true, false, false))
        assertFalse(MarqueeMath.shouldMarqueeTick(42.0, 400f, true, false, isCovered = true, false, true, true, true, false, false))

        // Carousel autoplay policy pauses on background, covered, inactive, manual drag, Reduce Motion, and non-loop end.
        assertTrue(AutoPlayPolicy.shouldCarouselAutoPlay(2500, 3, true, 0, true, false, false, false, true, true, false, false))
        assertFalse(AutoPlayPolicy.shouldCarouselAutoPlay(null, 3, true, 0, true, false, false, false, true, true, false, false))
        assertFalse(AutoPlayPolicy.shouldCarouselAutoPlay(2500, 3, true, 0, true, isBackgrounded = true, false, false, true, true, false, false))
        assertFalse(AutoPlayPolicy.shouldCarouselAutoPlay(2500, 3, true, 0, true, false, isCovered = true, false, true, true, false, false))
        assertFalse(AutoPlayPolicy.shouldCarouselAutoPlay(2500, 3, true, 0, true, false, false, false, parentActive = false, true, false, false))
        assertFalse(AutoPlayPolicy.shouldCarouselAutoPlay(2500, 3, true, 0, true, false, false, false, true, true, isDragging = true, false))
        assertFalse(AutoPlayPolicy.shouldCarouselAutoPlay(2500, 3, true, 0, true, false, false, false, true, true, false, reduceMotion = true))
        assertFalse(AutoPlayPolicy.shouldCarouselAutoPlay(2500, 3, true, 0, true, false, false, false, true, true, false, false, isInViewport = false))
        assertFalse(AutoPlayPolicy.shouldCarouselAutoPlay(2500, 3, loop = false, currentPage = 2, true, false, false, false, true, true, false, false))

        // Marquee clone count scales dynamically past 5 for wide viewports & short spans.
        assertEquals(0, MarqueeMath.computeCloneCount(viewportWidthPx = 1200f, spanPx = 100f, reduceMotion = true))
        assertEquals(13, MarqueeMath.computeCloneCount(viewportWidthPx = 1200f, spanPx = 100f, reduceMotion = false))
        assertEquals(2, MarqueeMath.computeCloneCount(viewportWidthPx = 300f, spanPx = 400f, reduceMotion = false))
        assertEquals(1, MarqueeMath.computeCloneCount(viewportWidthPx = 0f, spanPx = 0f, reduceMotion = false))

        // Shimmer sweep reverses automatically in RTL.
        assertEquals(-1f, ShimmerMath.sweepOffsetFraction(0f, isRtl = false), 1e-4f)
        assertEquals(2f, ShimmerMath.sweepOffsetFraction(1f, isRtl = false), 1e-4f)
        assertEquals(2f, ShimmerMath.sweepOffsetFraction(0f, isRtl = true), 1e-4f)
        assertEquals(-1f, ShimmerMath.sweepOffsetFraction(1f, isRtl = true), 1e-4f)

        // AutoNavigateController prefers afterMs over after seconds.
        val resolvedAutoNav = com.appactor.screens.ResolvedAutoNavigate(
            after = 5.0,
            afterMs = 750,
            action = Json.parseToJsonElement("""{"type":"close"}""").jsonObject,
        )
        assertEquals(750L, AutoNavigateController.delayMsOf(resolvedAutoNav))
    }

    @Test
    @Config(sdk = [34], qualifiers = "xxhdpi")
    fun `sequence inside stretch wrap with unspecified width renders without crash and fits 1x at 3x density`() {
        val density = ApplicationProvider.getApplicationContext<android.content.Context>().resources.displayMetrics.density
        assertEquals(3f, density, 1e-4f)
        val stagePx = 180.0 * density // 540px at 3x
        val fit3x = SequenceLayoutMath.computeStageFit(
            containerWidthPx = stagePx.toFloat(),
            containerHeightPx = stagePx.toFloat(),
            viewWidth = stagePx,
            viewHeight = stagePx,
        )
        assertEquals(1f, fit3x.scale, 1e-4f)
        assertEquals(0f, fit3x.offsetXPx, 1e-4f)
        assertEquals(0f, fit3x.offsetYPx, 1e-4f)

        val seqNode = mutableListOf<ScreenNode>().also {
            val ringScene = loadGoldenScenes().first { s -> s.id == "watch_countdown_ring" }
            findNodesByType(ringScene.flow.screenById(ringScene.id)!!.body?.child, "Sequence", it)
        }.single()
        val wrapWithSeq = ScreenNode(
            type = "Wrap",
            properties = mapOf(
                "crossAxisAlignment" to Json.parseToJsonElement("\"stretch\""),
                "spacing" to Json.parseToJsonElement("8"),
            ),
            children = listOf(seqNode),
        )

        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = controller.get()
        activity.setContent {
            AppActorUI.AppActorNodePreview(
                node = wrapWithSeq,
                direction = ScreenTextDirection.LTR,
                isDark = false,
                reduceMotion = true,
            )
        }
        Snapshot.sendApplyNotifications()
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(32, TimeUnit.MILLISECONDS)
        val decor = activity.window.decorView
        val wSpec = android.view.View.MeasureSpec.makeMeasureSpec(1080, android.view.View.MeasureSpec.UNSPECIFIED)
        val hSpec = android.view.View.MeasureSpec.makeMeasureSpec(1920, android.view.View.MeasureSpec.AT_MOST)
        decor.measure(wSpec, hSpec)
        decor.layout(0, 0, decor.measuredWidth, decor.measuredHeight)
        val rootForTest = findRootForTest(decor)
        assertNotNull(rootForTest)
        assertTrue("Sequence stage inside stretch Wrap should measure non-zero width", decor.measuredWidth > 0)
        assertTrue("Sequence stage inside stretch Wrap should measure non-zero height", decor.measuredHeight > 0)
        destroyActivity(controller)
    }

    @Test
    fun `delayed entrance gates button hit targets and ancestor visibility until alpha is visible`() {
        val delayedEnter = EnterMotion(preset = "fade", durationMs = 300, delayMs = 500, curve = MotionCurve.LINEAR)
        assertFalse(NodeMotionMath.isEnterInteractive(delayedEnter, elapsedMs = 0.0, staggerDelayMs = 0, reduceMotion = false))
        assertFalse(NodeMotionMath.isEnterInteractive(delayedEnter, elapsedMs = 500.0, staggerDelayMs = 0, reduceMotion = false))
        assertFalse(NodeMotionMath.isEnterInteractive(delayedEnter, elapsedMs = 510.0, staggerDelayMs = 0, reduceMotion = false)) // alpha = 0.033
        assertTrue(NodeMotionMath.isEnterInteractive(delayedEnter, elapsedMs = 530.0, staggerDelayMs = 0, reduceMotion = false)) // alpha = 0.10
        assertTrue(NodeMotionMath.isEnterInteractive(delayedEnter, elapsedMs = 0.0, staggerDelayMs = 0, reduceMotion = true))
        val immediateEnter = EnterMotion(preset = "fade", durationMs = 300, delayMs = 0, curve = MotionCurve.LINEAR)
        assertTrue(NodeMotionMath.isEnterInteractive(immediateEnter, elapsedMs = 0.0, staggerDelayMs = 0, reduceMotion = false))
        assertFalse(NodeMotionMath.isEnterInteractive(immediateEnter, elapsedMs = 0.0, staggerDelayMs = 200, reduceMotion = false))

        // Render a delayed Column wrapping a Button and verify it starts disabled with no OnClick action.
        val buttonNode = ScreenNode(
            type = "Button",
            properties = mapOf(
                "testTag" to Json.parseToJsonElement("\"delayed_buy\""),
                "accessibilityLabel" to Json.parseToJsonElement("\"Buy Pro\""),
                "onTap" to Json.parseToJsonElement("""{"type":"close"}"""),
            ),
            child = ScreenNode(
                type = "Text",
                properties = mapOf(
                    "text" to Json.parseToJsonElement("""[{"type":"literal","value":"Continue"}]"""),
                ),
            ),
        )
        val rootNode = ScreenNode(
            type = "Column",
            motion = NodeMotion(
                enter = EnterMotion(preset = "fade", durationMs = 300, delayMs = 600, curve = MotionCurve.EASE_OUT),
            ),
            children = listOf(buttonNode),
        )
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = controller.get()
        activity.setContent {
            AppActorUI.AppActorNodePreview(
                node = rootNode,
                direction = ScreenTextDirection.LTR,
                isDark = false,
                reduceMotion = false,
            )
        }
        Snapshot.sendApplyNotifications()
        val decor = activity.window.decorView
        val wSpec = android.view.View.MeasureSpec.makeMeasureSpec(1080, android.view.View.MeasureSpec.EXACTLY)
        val hSpec = android.view.View.MeasureSpec.makeMeasureSpec(1920, android.view.View.MeasureSpec.AT_MOST)
        decor.measure(wSpec, hSpec)
        decor.layout(0, 0, 1080, decor.measuredHeight)

        val rootForTest = findRootForTest(decor)
        assertNotNull(rootForTest)
        try {
            val initialNodes = mutableListOf<SemanticsNode>()
            collectSemantics(rootForTest!!.semanticsOwner.rootSemanticsNode, initialNodes)
            val gatedBtn = initialNodes.firstOrNull {
                it.config.getOrNull(SemanticsProperties.TestTag) == "delayed_buy"
            }
            assertNull(
                "Delayed button inside gated subtree must be hidden from semantics while invisible",
                gatedBtn,
            )

            // Let Robolectric's frame clock finish the delayed entrance (600ms delay + 300ms fade).
            // Step in 80ms increments to respect the 100ms per-frame clamp (15 * 80ms = 1200ms > 900ms).
            repeat(15) {
                Shadows.shadowOf(Looper.getMainLooper()).idleFor(80, TimeUnit.MILLISECONDS)
            }
            Snapshot.sendApplyNotifications()
            decor.measure(wSpec, hSpec)
            decor.layout(0, 0, 1080, decor.measuredHeight)
            val settledNodes = mutableListOf<SemanticsNode>()
            collectSemantics(rootForTest.semanticsOwner.rootSemanticsNode, settledNodes)
            val activeBtn = settledNodes.firstOrNull {
                it.config.getOrNull(SemanticsProperties.TestTag) == "delayed_buy"
            }
            assertNotNull("Expected delayed_buy button after entrance completes", activeBtn)
            assertFalse(
                "Delayed button must become enabled once ancestor entrance is visible",
                activeBtn!!.config.contains(SemanticsProperties.Disabled),
            )
            assertEquals(
                listOf("Buy Pro"),
                activeBtn.config.getOrNull(SemanticsProperties.ContentDescription),
            )
            assertNotNull(
                "Delayed button must expose OnClick once visible",
                activeBtn.config.getOrNull(SemanticsActions.OnClick),
            )
        } finally {
            destroyActivity(controller)
        }
    }

    @Test
    fun `stretch Grid and stretch Wrap containing Carousel measure and lay out with zero crash`() {
        val carouselNode = ScreenNode(
            type = "Carousel",
            children = listOf(
                ScreenNode(
                    type = "Page",
                    child = ScreenNode(
                        type = "Text",
                        properties = mapOf(
                            "text" to Json.parseToJsonElement("""[{"type":"literal","value":"Slide 1"}]"""),
                        ),
                    ),
                ),
                ScreenNode(
                    type = "Page",
                    child = ScreenNode(
                        type = "Text",
                        properties = mapOf(
                            "text" to Json.parseToJsonElement("""[{"type":"literal","value":"Slide 2"}]"""),
                        ),
                    ),
                ),
            ),
        )
        val siblingText = ScreenNode(
            type = "Text",
            properties = mapOf(
                "text" to Json.parseToJsonElement("""[{"type":"literal","value":"Sibling"}]"""),
            ),
        )
        val rootNode = ScreenNode(
            type = "Column",
            children = listOf(
                ScreenNode(
                    type = "Grid",
                    properties = mapOf(
                        "columns" to Json.parseToJsonElement("2"),
                        "crossAxisAlignment" to Json.parseToJsonElement("\"stretch\""),
                    ),
                    children = listOf(carouselNode, siblingText),
                ),
                ScreenNode(
                    type = "Wrap",
                    properties = mapOf(
                        "crossAxisAlignment" to Json.parseToJsonElement("\"stretch\""),
                    ),
                    children = listOf(carouselNode, siblingText),
                ),
            ),
        )
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            val activity = controller.get()
            activity.setContent {
                AppActorUI.AppActorNodePreview(
                    node = rootNode,
                    direction = ScreenTextDirection.LTR,
                    isDark = false,
                    reduceMotion = true,
                )
            }
            Snapshot.sendApplyNotifications()
            val decor = activity.window.decorView
            val wSpec = android.view.View.MeasureSpec.makeMeasureSpec(1080, android.view.View.MeasureSpec.EXACTLY)
            val hSpec = android.view.View.MeasureSpec.makeMeasureSpec(1920, android.view.View.MeasureSpec.AT_MOST)
            decor.measure(wSpec, hSpec)
            decor.layout(0, 0, 1080, decor.measuredHeight)
            assertTrue("Expected non-zero laid-out height for Grid + Wrap with Carousel", decor.measuredHeight > 0)
        } finally {
            destroyActivity(controller)
        }
    }

    @Test
    fun `Switch inside delayed entrance container ignores taps focus and semantics until revealed`() {
        val stateStore = FlowStateStore()
        val switchNode = ScreenNode(
            type = "Switch",
            properties = mapOf(
                "testTag" to Json.parseToJsonElement("\"delayed_switch\""),
                "name" to Json.parseToJsonElement("\"opt_in\""),
                "label" to Json.parseToJsonElement("\"Enable alerts\""),
                "defaultValue" to Json.parseToJsonElement("false"),
            ),
        )
        val rootNode = ScreenNode(
            type = "Column",
            motion = NodeMotion(
                enter = EnterMotion(preset = "fade", durationMs = 300, delayMs = 600, curve = MotionCurve.EASE_OUT),
            ),
            children = listOf(switchNode),
        )
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            val activity = controller.get()
            activity.setContent {
                AppActorUI.AppActorNodePreview(
                    node = rootNode,
                    direction = ScreenTextDirection.LTR,
                    isDark = false,
                    stateStore = stateStore,
                    reduceMotion = false,
                )
            }
            Snapshot.sendApplyNotifications()
            val decor = activity.window.decorView
            val wSpec = android.view.View.MeasureSpec.makeMeasureSpec(1080, android.view.View.MeasureSpec.EXACTLY)
            val hSpec = android.view.View.MeasureSpec.makeMeasureSpec(1920, android.view.View.MeasureSpec.AT_MOST)
            decor.measure(wSpec, hSpec)
            decor.layout(0, 0, 1080, decor.measuredHeight)

            val rootForTest = findRootForTest(decor)
            assertNotNull(rootForTest)

            // While invisible, Switch is absent from merged semantics (a11y) and ignores raw pointer taps.
            val hiddenNodes = mutableListOf<SemanticsNode>()
            collectSemantics(rootForTest!!.semanticsOwner.rootSemanticsNode, hiddenNodes)
            assertNull(
                "Switch inside delayed entrance container must be hidden from semantics while invisible",
                hiddenNodes.firstOrNull { it.config.getOrNull(SemanticsProperties.TestTag) == "delayed_switch" },
            )
            // Also verify the gated ancestor node marks itself as clearing semantics.
            val unmergedHidden = mutableListOf<SemanticsNode>()
            collectSemantics(rootForTest.semanticsOwner.unmergedRootSemanticsNode, unmergedHidden)
            assertTrue(
                "Delayed ancestor must clear descendant semantics while invisible",
                unmergedHidden.any { it.config.isClearingSemantics },
            )
            val downTime = SystemClock.uptimeMillis()
            val tapX = 120f
            val tapY = 60f
            val down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, tapX, tapY, 0)
            val up = MotionEvent.obtain(downTime, downTime + 20L, MotionEvent.ACTION_UP, tapX, tapY, 0)
            decor.dispatchTouchEvent(down)
            decor.dispatchTouchEvent(up)
            down.recycle()
            up.recycle()
            assertEquals("Switch must ignore taps while invisible", false, stateStore.getBooleanAnswer("opt_in") ?: false)

            // Advance frame clock past delayed entrance (600ms delay + 300ms fade).
            repeat(15) {
                Shadows.shadowOf(Looper.getMainLooper()).idleFor(80, TimeUnit.MILLISECONDS)
            }
            Snapshot.sendApplyNotifications()
            decor.measure(wSpec, hSpec)
            decor.layout(0, 0, 1080, decor.measuredHeight)

            val revealedNodes = mutableListOf<SemanticsNode>()
            collectSemantics(rootForTest.semanticsOwner.rootSemanticsNode, revealedNodes)
            val activeSwitch = revealedNodes.firstOrNull {
                it.config.getOrNull(SemanticsProperties.TestTag) == "delayed_switch"
            }
            assertNotNull("Switch must appear in semantics once entrance completes", activeSwitch)
            assertEquals(ToggleableState.Off, activeSwitch!!.config.getOrNull(SemanticsProperties.ToggleableState))
            val onClick = activeSwitch.config.getOrNull(SemanticsActions.OnClick)
            assertNotNull("Switch must expose OnClick once entrance completes", onClick)
            onClick!!.action!!.invoke()
            assertEquals(true, stateStore.getBooleanAnswer("opt_in"))
        } finally {
            destroyActivity(controller)
        }
    }

    @Test
    fun `containsSubcomposeDescendant detects Carousel inside Match cases and default`() {
        val matchWithCaseCarousel = ScreenNode(
            type = "Match",
            properties = mapOf(
                "cases" to Json.parseToJsonElement(
                    """[{"when":{"type":"var","name":"showCarousel"},"child":{"type":"Column","children":[{"type":"Carousel","children":[]}]}}]""",
                ),
                "default" to Json.parseToJsonElement("""{"type":"Text","text":[]}"""),
            ),
        )
        val matchWithDefaultCarousel = ScreenNode(
            type = "Match",
            properties = mapOf(
                "cases" to Json.parseToJsonElement(
                    """[{"when":{"type":"var","name":"plain"},"child":{"type":"Text","text":[]}}]""",
                ),
                "default" to Json.parseToJsonElement("""{"type":"Carousel","children":[]}"""),
            ),
        )
        val matchWithoutCarousel = ScreenNode(
            type = "Match",
            properties = mapOf(
                "cases" to Json.parseToJsonElement(
                    """[{"when":{"type":"var","name":"plain"},"child":{"type":"Text","text":[]}}]""",
                ),
                "default" to Json.parseToJsonElement("""{"type":"Column","children":[{"type":"Text","text":[]}]}"""),
            ),
        )

        assertTrue(containsSubcomposeDescendant(matchWithCaseCarousel))
        assertTrue(containsSubcomposeDescendant(matchWithDefaultCarousel))
        assertFalse(containsSubcomposeDescendant(matchWithoutCarousel))
    }

    @Test
    fun `TimelineItem applies delayed entrance motion and rememberEffectiveReduceMotion caches and refreshes on resume`() {
        val timelineNode = ScreenNode(
            type = "Timeline",
            children = listOf(
                ScreenNode(
                    type = "TimelineItem",
                    properties = mapOf("testTag" to Json.parseToJsonElement("\"tl_item_0\"")),
                    motion = NodeMotion(
                        enter = EnterMotion(preset = "fade", durationMs = 200, delayMs = 400, curve = MotionCurve.LINEAR),
                    ),
                    child = ScreenNode(
                        type = "Button",
                        properties = mapOf(
                            "testTag" to Json.parseToJsonElement("\"tl_btn\""),
                            "onTap" to Json.parseToJsonElement("""{"type":"close"}"""),
                        ),
                        child = ScreenNode(
                            type = "Text",
                            properties = mapOf("text" to Json.parseToJsonElement("""[{"type":"literal","value":"Step 1"}]""")),
                        ),
                    ),
                ),
            ),
        )
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            val activity = controller.get()
            activity.setContent {
                AppActorUI.AppActorNodePreview(
                    node = timelineNode,
                    direction = ScreenTextDirection.LTR,
                    isDark = false,
                    reduceMotion = false,
                )
            }
            Snapshot.sendApplyNotifications()
            val decor = activity.window.decorView
            val wSpec = android.view.View.MeasureSpec.makeMeasureSpec(1080, android.view.View.MeasureSpec.EXACTLY)
            val hSpec = android.view.View.MeasureSpec.makeMeasureSpec(1920, android.view.View.MeasureSpec.AT_MOST)
            decor.measure(wSpec, hSpec)
            decor.layout(0, 0, 1080, decor.measuredHeight)
            val root = findRootForTest(decor)!!

            val initial = mutableListOf<SemanticsNode>()
            collectSemantics(root.semanticsOwner.rootSemanticsNode, initial)
            assertNull(
                "TimelineItem button must be gated while delayed entrance is invisible",
                initial.firstOrNull { it.config.getOrNull(SemanticsProperties.TestTag) == "tl_btn" },
            )

            repeat(15) {
                Shadows.shadowOf(Looper.getMainLooper()).idleFor(80, TimeUnit.MILLISECONDS)
            }
            Snapshot.sendApplyNotifications()
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(32, TimeUnit.MILLISECONDS)
            decor.measure(wSpec, hSpec)
            decor.layout(0, 0, 1080, decor.measuredHeight)
            val settled = mutableListOf<SemanticsNode>()
            collectSemantics(root.semanticsOwner.rootSemanticsNode, settled)
            assertNotNull(
                "TimelineItem button must become visible after delayed entrance completes",
                settled.firstOrNull { it.config.getOrNull(SemanticsProperties.TestTag) == "tl_btn" },
            )
        } finally {
            destroyActivity(controller)
        }

        // Verify cached reduce motion refreshes on ON_RESUME without querying on every recompose.
        val appContext = ApplicationProvider.getApplicationContext<android.content.Context>()
        val originalScale = Settings.Global.getFloat(appContext.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
        val c2 = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        var observedReduceMotion = false
        try {
            Settings.Global.putFloat(appContext.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
            c2.get().setContent {
                observedReduceMotion = rememberEffectiveReduceMotion(override = null)
            }
            Snapshot.sendApplyNotifications()
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertFalse(observedReduceMotion)

            Settings.Global.putFloat(appContext.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 0f)
            c2.pause().resume()
            Snapshot.sendApplyNotifications()
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertTrue(observedReduceMotion)
        } finally {
            Settings.Global.putFloat(appContext.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, originalScale)
            destroyActivity(c2)
        }
    }
}
