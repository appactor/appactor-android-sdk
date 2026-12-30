package com.appactor.ui

import android.app.Activity
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.appactor.screens.ActionResultNormalizer
import com.appactor.screens.NavigationAction
import com.appactor.screens.ResolvedFlow
import com.appactor.screens.ResolvedFlowDecoder
import com.appactor.screens.ScreenTextDirection
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowChoreographer
import java.time.Duration
import java.util.concurrent.TimeUnit

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AppActorUiReviewAndOnAppearTest {
    @After
    fun tearDown() {
        Snapshot.sendApplyNotifications()
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(32, TimeUnit.MILLISECONDS)
        ShadowChoreographer.reset()
    }

    @Test
    fun `requestReview without target invokes requester repeatedly and stays on screen`() = runTest {
        assertEquals("onRequestReview", ActionResultNormalizer.ACTION_HANDLERS["requestReview"])
        val dispatcher = StandardTestDispatcher(testScheduler)
        var calls = 0
        val session = ScreenPresentationSession.local(
            flow = threeScreenFlow(),
            mainDispatcher = dispatcher,
            actionDispatcher = dispatcher,
            reviewRequester = { _ -> calls += 1 },
        )
        val action = buildJsonObject { put("type", "requestReview") }

        val first = session.dispatchTapAction(action, sourceNodeId = "btn_review", buttonKey = "btn_review")
        val second = session.dispatchTapAction(action, sourceNodeId = "btn_review", buttonKey = "btn_review")

        assertEquals(ScreenActionDeliveryStatus.COMPLETED, first.status)
        assertEquals(ScreenActionDeliveryStatus.COMPLETED, second.status)
        assertEquals(2, calls)
        assertEquals(listOf("s1"), session.navigationState.stack)
        assertFalseOrEmpty(session.inFlightButtonKeys)
    }

    @Test
    fun `requestReview button clears busy spinner reactively and allows repeated taps`() {
        val flow = ResolvedFlowDecoder.decode(
            """
            {
              "type": "Flow",
              "schemaVersion": "1.0",
              "compilerDigest": "review-btn-test",
              "minSdkVersion": "0.0.1",
              "id": "review_btn_flow",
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
                      "type": "Button",
                      "testTag": "btn_review",
                      "onTap": { "type": "requestReview" },
                      "child": {
                        "type": "Text",
                        "text": [{ "type": "literal", "value": "Rate Us" }]
                      }
                    }
                  }
                }
              ]
            }
            """.trimIndent(),
        )
        var calls = 0
        val gates = mutableListOf<CompletableDeferred<Unit>>()
        val session = ScreenPresentationSession.local(
            flow = flow,
            reviewRequester = { _: Activity? ->
                val gate = CompletableDeferred<Unit>()
                gates.add(gate)
                calls += 1
                gate.await()
            },
        )
        session.setLifecycleState(visible = true, backgrounded = false, covered = false)

        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            controller.get().setContent {
                FlowView(
                    session = session,
                    isDarkOverride = false,
                    directionOverride = ScreenTextDirection.LTR,
                )
            }
            measureAndLayout(controller)

            val initialBtn = findNodeByTag(controller.get().window.decorView, "btn_review")
            assertNotNull(initialBtn)
            assertNull(initialBtn!!.config.getOrNull(SemanticsProperties.StateDescription))

            initialBtn.config.getOrNull(SemanticsActions.OnClick)!!.action!!.invoke()
            measureAndLayout(controller)
            assertEquals(1, calls)
            val busyBtn = findNodeByTag(controller.get().window.decorView, "btn_review")!!
            assertEquals("Loading", busyBtn.config.getOrNull(SemanticsProperties.StateDescription))

            // Completing the suspending review requester must reactively clear Loading and allow a second tap.
            gates[0].complete(Unit)
            measureAndLayout(controller)
            val recoveredBtn = findNodeByTag(controller.get().window.decorView, "btn_review")!!
            assertNull(recoveredBtn.config.getOrNull(SemanticsProperties.StateDescription))
            assertFalseOrEmpty(session.inFlightButtonKeys)

            recoveredBtn.config.getOrNull(SemanticsActions.OnClick)!!.action!!.invoke()
            measureAndLayout(controller)
            assertEquals(2, calls)
            gates[1].complete(Unit)
            measureAndLayout(controller)
            assertNull(findNodeByTag(controller.get().window.decorView, "btn_review")!!.config.getOrNull(SemanticsProperties.StateDescription))
            assertFalseOrEmpty(session.inFlightButtonKeys)
        } finally {
            gates.forEach { it.complete(Unit) }
            destroyActivity(controller)
        }
    }

    @Test
    fun `requestReview with screen navigates using default push and explicit replace or reset`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var calls = 0
        val session = ScreenPresentationSession.local(
            flow = threeScreenFlow(),
            mainDispatcher = dispatcher,
            actionDispatcher = dispatcher,
            reviewRequester = { _ -> calls += 1 },
        )

        val pushResult = session.dispatchTapAction(
            buildJsonObject {
                put("type", "requestReview")
                put("screen", "s2")
            },
            sourceNodeId = "btn_push",
        )
        assertEquals(ScreenActionDeliveryStatus.COMPLETED, pushResult.status)
        assertEquals(listOf("s1", "s2"), session.navigationState.stack)

        val replaceResult = session.dispatchTapAction(
            buildJsonObject {
                put("type", "requestReview")
                put("screen", "s3")
                put("stack", "replace")
            },
            sourceNodeId = "btn_replace",
        )
        assertEquals(ScreenActionDeliveryStatus.COMPLETED, replaceResult.status)
        assertEquals(listOf("s1", "s3"), session.navigationState.stack)

        val resetResult = session.dispatchTapAction(
            buildJsonObject {
                put("type", "requestReview")
                put("screen", "s2")
                put("stack", "reset")
            },
            sourceNodeId = "btn_reset",
        )
        assertEquals(ScreenActionDeliveryStatus.COMPLETED, resetResult.status)
        assertEquals(listOf("s2"), session.navigationState.stack)
        assertEquals(3, calls)
    }

    @Test
    fun `legacy requestPermission and customAction navigate after completion and suppress nav if session changes`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val registry = ScreenActionRegistry()
        val customGate = CompletableDeferred<Unit>()
        val dismissGate = CompletableDeferred<Unit>()

        registry.registerCustomAction("save") {
            customGate.await()
            ScreenCustomActionResult.Completed("ok")
        }
        registry.registerCustomAction("slow_dismiss") {
            dismissGate.await()
            ScreenCustomActionResult.Completed("ok")
        }

        // 1) Legacy requestPermission no-op still navigates forward for older published XML.
        val permSession = ScreenPresentationSession.local(
            flow = threeScreenFlow(),
            actionRegistry = registry,
            mainDispatcher = dispatcher,
            actionDispatcher = dispatcher,
        )
        val permResult = permSession.dispatchTapAction(
            buildJsonObject {
                put("type", "requestPermission")
                put("permission", "notifications")
                put("screen", "s2")
            },
            sourceNodeId = "btn_perm",
        )
        assertEquals(ScreenActionDeliveryStatus.COMPLETED, permResult.status)
        assertEquals(listOf("s1", "s2"), permSession.navigationState.stack)

        // 2) action alias navigates with explicit stack after customAction finishes.
        val aliasSession = ScreenPresentationSession.local(
            flow = threeScreenFlow(),
            actionRegistry = registry,
            mainDispatcher = dispatcher,
            actionDispatcher = dispatcher,
        )
        val aliasDeferred = async {
            aliasSession.dispatchTapAction(
                buildJsonObject {
                    put("type", "action")
                    put("action", "save")
                    put("screen", "s3")
                    put("stack", "replace")
                },
                sourceNodeId = "btn_save",
            )
        }
        runCurrent()
        assertEquals(listOf("s1"), aliasSession.navigationState.stack)
        customGate.complete(Unit)
        runCurrent()
        assertEquals(ScreenActionDeliveryStatus.COMPLETED, aliasDeferred.await().status)
        assertEquals(listOf("s3"), aliasSession.navigationState.stack)

        // 3) Dismissing session while customAction is pending suppresses post-action navigation.
        val dismissSession = ScreenPresentationSession.local(
            flow = threeScreenFlow(),
            actionRegistry = registry,
            mainDispatcher = dispatcher,
            actionDispatcher = dispatcher,
        )
        val dismissDeferred = async {
            dismissSession.dispatchTapAction(
                buildJsonObject {
                    put("type", "customAction")
                    put("name", "slow_dismiss")
                    put("screen", "s2")
                },
                sourceNodeId = "btn_dismiss_stale",
            )
        }
        runCurrent()
        dismissSession.dismiss()
        dismissGate.complete(Unit)
        runCurrent()
        assertEquals(ScreenActionDeliveryStatus.STALE_SUPPRESSED, dismissDeferred.await().status)
        assertTrue(dismissSession.isDismissed)
        assertEquals(listOf("s1"), dismissSession.navigationState.stack)
    }

    @Test
    fun `screen onAppear respects lifecycle, keeps in-flight review alive when covered, and decodes loosely`() {
        // Float delayMs, null delayMs, and missing action all decode without throwing.
        val parityFlow = ResolvedFlowDecoder.decode(
            """
            {
              "type": "Flow",
              "schemaVersion": "1.0",
              "compilerDigest": "on-appear-parity",
              "minSdkVersion": "0.0.1",
              "id": "parity_flow",
              "language": "en",
              "direction": "ltr",
              "entry": "f1",
              "screens": [
                { "type": "Screen", "id": "f1", "onAppear": { "action": { "type": "requestReview" }, "delayMs": 500.0 } },
                { "type": "Screen", "id": "f2", "onAppear": { "action": { "type": "requestReview" }, "delayMs": null } },
                { "type": "Screen", "id": "f3", "onAppear": {} }
              ]
            }
            """.trimIndent(),
        )
        assertEquals(500L, parityFlow.screenById("f1")?.onAppear?.delayMsLong)
        assertEquals(0L, parityFlow.screenById("f2")?.onAppear?.delayMsLong)
        assertEquals(0L, parityFlow.screenById("f3")?.onAppear?.delayMsLong)
        assertTrue(parityFlow.screenById("f3")?.onAppear?.action?.isEmpty() == true)

        val flow = flowWithOnAppear(delayMs = 200L, targetScreen = "s2")
        assertNotNull(flow.screenById("s1")?.onAppear)
        assertEquals(200L, flow.screenById("s1")?.onAppear?.delayMsLong)
        assertNull(flow.screenById("s2")?.onAppear)

        // (a) Must not fire while isVisible == false; (b) covering before delayMs cancels without burning slot;
        // (c) once foregrounded and dispatched on actionScope, covering does not cancel in-flight review or post-action nav.
        var firedCalls = 0
        val reviewStarted = CompletableDeferred<Unit>()
        val reviewGate = CompletableDeferred<Unit>()
        val session = ScreenPresentationSession.local(
            flow = flow,
            reviewRequester = { _: Activity? ->
                firedCalls += 1
                reviewStarted.complete(Unit)
                reviewGate.await()
            },
        )
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            controller.get().setContent {
                FlowView(
                    session = session,
                    isDarkOverride = false,
                    directionOverride = ScreenTextDirection.LTR,
                )
            }
            // Still not visible (initial onCreate state).
            measureAndLayout(controller)
            Thread.sleep(320L)
            measureAndLayout(controller)
            assertEquals(0, firedCalls)

            // Become visible, then cover before delay expires -> must cancel without burning the slot.
            session.setLifecycleState(visible = true, backgrounded = false, covered = false)
            measureAndLayout(controller)
            session.setLifecycleState(visible = true, backgrounded = false, covered = true)
            measureAndLayout(controller)
            Thread.sleep(320L)
            measureAndLayout(controller)
            assertEquals(0, firedCalls)

            // Return to foreground -> slot is still available and fires once after delay.
            session.setLifecycleState(visible = true, backgrounded = false, covered = false)
            measureAndLayout(controller)
            val deadline = System.currentTimeMillis() + 2_000L
            while (!reviewStarted.isCompleted && System.currentTimeMillis() < deadline) {
                Thread.sleep(25L)
                measureAndLayout(controller)
            }
            assertEquals(1, firedCalls)

            // Simulate PlayCoreDialogWrapperActivity triggering onPause() -> isCovered = true while in flight.
            session.setLifecycleState(visible = true, backgrounded = false, covered = true)
            measureAndLayout(controller)
            reviewGate.complete(Unit)
            val navDeadline = System.currentTimeMillis() + 2_000L
            while (session.navigationState.stack != listOf("s1", "s2") && System.currentTimeMillis() < navDeadline) {
                Thread.sleep(25L)
                measureAndLayout(controller)
            }
            assertEquals(listOf("s1", "s2"), session.navigationState.stack)

            // Return to s1 in foreground -> must NOT re-fire within the same session.
            session.setLifecycleState(visible = true, backgrounded = false, covered = false)
            session.applyNavigationAction(NavigationAction(type = "back"))
            measureAndLayout(controller)
            Thread.sleep(320L)
            measureAndLayout(controller)
            assertEquals(1, firedCalls)
        } finally {
            reviewGate.complete(Unit)
            destroyActivity(controller)
        }
    }

    private fun assertFalseOrEmpty(set: Set<String>) {
        assertTrue("Expected empty in-flight keys, got $set", set.isEmpty())
    }

    private fun threeScreenFlow(): ResolvedFlow = ResolvedFlowDecoder.decode(
        """
        {
          "type": "Flow",
          "schemaVersion": "1.0",
          "compilerDigest": "review-test",
          "minSdkVersion": "0.0.1",
          "id": "review_flow",
          "language": "en",
          "direction": "ltr",
          "entry": "s1",
          "screens": [
            { "type": "Screen", "id": "s1" },
            { "type": "Screen", "id": "s2" },
            { "type": "Screen", "id": "s3" }
          ]
        }
        """.trimIndent(),
    )

    private fun flowWithOnAppear(delayMs: Long, targetScreen: String? = null): ResolvedFlow {
        val screenField = if (targetScreen != null) """, "screen": "$targetScreen"""" else ""
        return ResolvedFlowDecoder.decode(
            """
            {
              "type": "Flow",
              "schemaVersion": "1.0",
              "compilerDigest": "on-appear-test",
              "minSdkVersion": "0.0.1",
              "id": "on_appear_flow",
              "language": "en",
              "direction": "ltr",
              "entry": "s1",
              "screens": [
                {
                  "type": "Screen",
                  "id": "s1",
                  "onAppear": {
                    "action": { "type": "requestReview"$screenField },
                    "delayMs": $delayMs
                  }
                },
                { "type": "Screen", "id": "s2" }
              ]
            }
            """.trimIndent(),
        )
    }

    private fun findNodeByTag(decor: View, tag: String): SemanticsNode? {
        val root = findRootForTest(decor) ?: return null
        fun walk(node: SemanticsNode): SemanticsNode? {
            if (node.config.getOrNull(SemanticsProperties.TestTag) == tag) return node
            for (child in node.children) {
                walk(child)?.let { return it }
            }
            return null
        }
        return walk(root.semanticsOwner.rootSemanticsNode)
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

    private fun measureAndLayout(controller: org.robolectric.android.controller.ActivityController<ComponentActivity>) {
        val decor = controller.get().window.decorView
        val wSpec = View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY)
        val hSpec = View.MeasureSpec.makeMeasureSpec(2400, View.MeasureSpec.EXACTLY)
        repeat(4) {
            Snapshot.sendApplyNotifications()
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(16, TimeUnit.MILLISECONDS)
            decor.measure(wSpec, hSpec)
            decor.layout(0, 0, 1080, 2400)
        }
    }

    private fun destroyActivity(controller: org.robolectric.android.controller.ActivityController<ComponentActivity>) {
        controller.pause().stop().destroy()
        Snapshot.sendApplyNotifications()
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(32, TimeUnit.MILLISECONDS)
    }
}
