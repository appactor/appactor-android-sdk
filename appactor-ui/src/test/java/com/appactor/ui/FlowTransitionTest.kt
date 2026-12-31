package com.appactor.ui

import android.graphics.Bitmap
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import androidx.activity.ComponentActivity
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.platform.ComposeView
import com.appactor.screens.NavigationAction
import com.appactor.screens.ResolvedFlowDecoder
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FlowTransitionTest {
    @Test
    fun transitionsRenderIntermediateFramesAndRespectReducedMotion() {
        val reduced = mutableStateOf(false)
        val flow = ResolvedFlowDecoder.decode(
            """
            {"type":"Flow","schemaVersion":"1.0","compilerDigest":"nav","minSdkVersion":"0.0.1",
             "id":"transition","language":"en","direction":"ltr","entry":"intro","screens":[
             {"type":"Screen","id":"intro","body":{"type":"ScreenBody","background":{"color":"#FF0000"},"child":{"type":"Column","children":[]}}},
             {"type":"Screen","id":"paywall","body":{"type":"ScreenBody","background":{"color":"#0000FF"},"child":{"type":"Column","children":[]}}}]}
            """.trimIndent(),
        )
        val session = ScreenPresentationSession.local(flow)
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val clock = BroadcastFrameClock()
        val scope = CoroutineScope(Dispatchers.Main.immediate + clock)
        val recomposer = Recomposer(scope.coroutineContext)
        val runner = scope.launch { recomposer.runRecomposeAndApplyChanges() }
        try {
            val activity = controller.get()
            val composeView = ComposeView(activity)
            composeView.setParentCompositionContext(recomposer)
            activity.setContentView(composeView)
            composeView.setContent {
                CompositionLocalProvider(LocalReduceMotion provides reduced.value) { FlowView(session) }
            }
            val decor = activity.window.decorView
            // Draw each frame so Compose can measure both the entering and exiting content.
            val buffer = Bitmap.createBitmap(360, 800, Bitmap.Config.ARGB_8888)
            val surface = android.graphics.Canvas(buffer)
            var elapsed = 0L
            fun sample(ms: Long): Int {
                var remaining = ms
                while (remaining > 0) {
                    Snapshot.sendApplyNotifications()
                    val step = minOf(remaining, 16L)
                    Shadows.shadowOf(Looper.getMainLooper()).idleFor(step, TimeUnit.MILLISECONDS)
                    elapsed += step
                    clock.sendFrame(elapsed * 1_000_000L)
                    val w = android.view.View.MeasureSpec.makeMeasureSpec(360, android.view.View.MeasureSpec.EXACTLY)
                    val h = android.view.View.MeasureSpec.makeMeasureSpec(800, android.view.View.MeasureSpec.EXACTLY)
                    decor.measure(w, h)
                    decor.layout(0, 0, 360, 800)
                    decor.draw(surface)
                    remaining -= step
                }
                val bitmap = Bitmap.createBitmap(decor.width, decor.height, Bitmap.Config.ARGB_8888)
                var result = -1
                PixelCopy.request(activity.window, bitmap, { result = it }, Handler(Looper.getMainLooper()))
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                assertEquals(PixelCopy.SUCCESS, result)
                val pixel = bitmap.getPixel(bitmap.width / 2, bitmap.height / 2)
                bitmap.recycle()
                return pixel
            }
            assertEquals(Color.RED, sample(180))
            fun transition(mode: String, screen: String, final: Int): List<Int> {
                val action = if (mode == "back") NavigationAction(type = "back")
                    else NavigationAction(type = "navigate", screen = screen, stack = mode)
                session.applyNavigationAction(action)
                assertEquals(screen, session.navigationState.stack.last())
                val pixels = listOf(sample(80), sample(170), sample(450))
                assertEquals("end of $mode", final, pixels.last())
                return pixels
            }
            val replace = transition("replace", "paywall", Color.BLUE)
            val reset = transition("reset", "intro", Color.RED)
            val push = transition("push", "paywall", Color.BLUE)
            val back = transition("back", "intro", Color.RED)
            reduced.value = true
            sample(80)
            val immediate = transition("replace", "paywall", Color.BLUE)
            buffer.recycle()
            assertEquals(Color.BLUE, immediate.first())
            for (pixel in listOf(replace[1], reset[1])) {
                assertTrue("Expected blend at 250ms: ${Integer.toHexString(pixel)}",
                    Color.red(pixel) in 1..254 && Color.blue(pixel) in 1..254)
            }
            assertEquals(Color.RED, push.first())
            assertEquals(Color.BLUE, back.first())
        } finally {
            recomposer.cancel()
            runner.cancel()
            controller.pause().stop().destroy()
        }
    }
}
