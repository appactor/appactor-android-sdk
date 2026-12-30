package com.appactor.ui

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.findRootCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.appactor.screens.MarqueeModel
import com.appactor.screens.ScreenNode
import com.appactor.screens.jsonDouble
import com.appactor.screens.jsonString
import com.appactor.screens.stableIdentity
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToInt

internal object MarqueeMath {
    data class MarqueeTrackOffsets(
        val primaryOffsetPx: Float,
        val cloneOffsetPx: Float,
    )

    /**
     * Logical direction mirroring: `"leading"` scrolls left (`-1`) in LTR and right (`+1`) in RTL.
     */
    fun computeScrollSign(direction: String, isRtl: Boolean): Float {
        val isLeading = direction != "trailing"
        return if (isRtl) {
            if (isLeading) 1f else -1f
        } else {
            if (isLeading) -1f else 1f
        }
    }

    fun wrapOffsetPx(offsetPx: Float, spanPx: Float): Float {
        if (!offsetPx.isFinite() || !spanPx.isFinite() || spanPx <= 0f) return 0f
        return ((offsetPx % spanPx) + spanPx) % spanPx
    }

    fun computeTrackOffsets(
        offsetPx: Float,
        spanPx: Float,
        groupWidthPx: Float,
        viewportWidthPx: Float,
        isRtl: Boolean,
        scrollSign: Float,
    ): MarqueeTrackOffsets {
        if (spanPx <= 0f) return MarqueeTrackOffsets(0f, 0f)
        val wrapped = wrapOffsetPx(offsetPx, spanPx)
        return if (isRtl) {
            val anchor = viewportWidthPx - groupWidthPx
            val primary = anchor + wrapped
            MarqueeTrackOffsets(primaryOffsetPx = primary, cloneOffsetPx = primary - spanPx)
        } else {
            val renderOffset = if (scrollSign < 0f && wrapped == 0f) 0f else wrapped - spanPx
            MarqueeTrackOffsets(primaryOffsetPx = renderOffset, cloneOffsetPx = renderOffset + spanPx)
        }
    }

    fun computeCloneCount(
        viewportWidthPx: Float,
        spanPx: Float,
        reduceMotion: Boolean,
    ): Int {
        if (reduceMotion) return 0
        if (!viewportWidthPx.isFinite() || !spanPx.isFinite() || viewportWidthPx <= 0f || spanPx <= 0f) {
            return 1
        }
        return (ceil(viewportWidthPx / spanPx).toInt() + 1).coerceAtLeast(1)
    }

    fun shouldMarqueeTick(
        speed: Double,
        spanPx: Float,
        isVisible: Boolean,
        isBackgrounded: Boolean,
        isCovered: Boolean,
        isDismissed: Boolean,
        parentActive: Boolean,
        isScreenActive: Boolean,
        isInViewport: Boolean,
        isDragging: Boolean,
        reduceMotion: Boolean,
    ): Boolean {
        if (reduceMotion || isDragging) return false
        if (speed <= 0.0 || spanPx <= 0f) return false
        if (!isVisible || isBackgrounded || isCovered || isDismissed || !parentActive || !isScreenActive) {
            return false
        }
        return isInViewport
    }
}

@Composable
internal fun RenderMarquee(
    node: ScreenNode,
    context: NodeRenderContext,
    extra: Modifier,
) {
    val marquee = node.marquee ?: MarqueeModel(children = node.children)
    val children = if (marquee.children.isNotEmpty()) marquee.children else node.children
    if (children.isEmpty()) return

    val props = node.properties
    val spacingDp = marquee.spacing.toFloat().coerceAtLeast(0f)
    val speedDpPerSec = marquee.speed.coerceAtLeast(0.0)
    val pauseOnTouch = marquee.pauseOnTouch
    val a11yLabel = props["accessibilityLabel"].jsonString()?.takeIf { it.isNotBlank() }
    val reduceMotion = rememberEffectiveReduceMotion(context.reduceMotionOverride)
    val isSessionActive = rememberIsSessionActive(context)
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val density = LocalDensity.current
    val scrollSign = MarqueeMath.computeScrollSign(marquee.direction, isRtl)
    val speedPxPerSec = with(density) { speedDpPerSec.toFloat().dp.toPx() }.toDouble()
    val spacingPx = with(density) { spacingDp.dp.toPx() }
    val padding = SurfaceParser.padding(props["padding"]).toPaddingValues()
    val marqueeKey = node.stableIdentity(context.screenId, context.path)

    var isInViewport by remember(marqueeKey) { mutableStateOf(true) }
    var isDragging by remember(marqueeKey) { mutableStateOf(false) }
    var groupWidthPx by remember(marqueeKey) { mutableFloatStateOf(0f) }
    var viewportWidthPx by remember(marqueeKey) { mutableFloatStateOf(0f) }
    var offsetPx by remember(marqueeKey) { mutableFloatStateOf(0f) }

    val spanPx = if (groupWidthPx > 0f) groupWidthPx + spacingPx else 0f
    val session = context.session
    val contentActive = LocalContentActive.current
    val shouldTick = MarqueeMath.shouldMarqueeTick(
        speed = speedDpPerSec,
        spanPx = spanPx,
        isVisible = session?.isVisible ?: true,
        isBackgrounded = session?.isBackgrounded ?: false,
        isCovered = session?.isCovered ?: false,
        isDismissed = session?.isDismissed ?: false,
        parentActive = contentActive,
        isScreenActive = isSessionActive,
        isInViewport = isInViewport,
        isDragging = isDragging,
        reduceMotion = reduceMotion,
    )

    LaunchedEffect(reduceMotion, marqueeKey) {
        if (reduceMotion) {
            offsetPx = 0f
        }
    }

    LaunchedEffect(shouldTick, speedPxPerSec, spanPx, scrollSign) {
        if (!shouldTick) return@LaunchedEffect
        var lastFrameNanos = 0L
        while (true) {
            withFrameNanos { frameNanos ->
                if (lastFrameNanos != 0L) {
                    val dtSeconds = ((frameNanos - lastFrameNanos) / 1_000_000_000.0).coerceAtLeast(0.0)
                    val deltaPx = (scrollSign * speedPxPerSec * dtSeconds).toFloat()
                    offsetPx = MarqueeMath.wrapOffsetPx(offsetPx + deltaPx, spanPx)
                }
                lastFrameNanos = frameNanos
            }
        }
    }

    val nodeInteractive = LocalNodeInteractive.current
    val touchSlop = LocalViewConfiguration.current.touchSlop
    val touchModifier = if (nodeInteractive && pauseOnTouch && !reduceMotion) {
        Modifier.pointerInput(marqueeKey, spanPx, touchSlop) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                isDragging = true
                var lockedAxis: Char? = null
                var totalDx = 0f
                var totalDy = 0f
                try {
                    drag(down.id) { change ->
                        val dx = change.position.x - change.previousPosition.x
                        val dy = change.position.y - change.previousPosition.y
                        totalDx += abs(dx)
                        totalDy += abs(dy)
                        if (lockedAxis == null && (totalDx > touchSlop || totalDy > touchSlop)) {
                            lockedAxis = if (totalDx >= totalDy) 'x' else 'y'
                        }
                        if (lockedAxis == 'x' && spanPx > 0f) {
                            offsetPx = MarqueeMath.wrapOffsetPx(offsetPx + dx, spanPx)
                            change.consume()
                        }
                    }
                } finally {
                    isDragging = false
                }
            }
        }
    } else {
        Modifier
    }

    val hasExplicitWidth = props["width"].jsonDouble()?.let { it > 0.0 } == true
    val hasExplicitAspectRatio = props["aspectRatio"].jsonDouble()?.let { it > 0.0 } == true

    val outerModifier = extra
        .applyParentPlacement(node, context)
        .applyNodeFrame(node)
        .then(if (!hasExplicitWidth && !hasExplicitAspectRatio) Modifier.fillMaxWidth() else Modifier)
        .padding(padding)
        .clipToBounds()
        .then(touchModifier)
        .onGloballyPositioned { coordinates ->
            if (!coordinates.isAttached) {
                isInViewport = false
                return@onGloballyPositioned
            }
            val rootSize = coordinates.findRootCoordinates().size
            isInViewport = isRectVisibleInViewport(
                boundsInRoot = coordinates.boundsInRoot(),
                viewportWidth = rootSize.width,
                viewportHeight = rootSize.height,
            )
        }
        .semantics {
            if (a11yLabel != null) contentDescription = a11yLabel
        }

    val renderTrackItems: @Composable (String) -> Unit = { prefix ->
        val trackSpacing = spacingDp.dp
        androidx.compose.foundation.layout.Row(
            horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(trackSpacing),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            children.forEachIndexed { index, child ->
                RenderNode(
                    node = child,
                    context = context.copy(
                        path = "${context.path}.$prefix[$index]",
                        rowScope = this,
                        columnScope = null,
                        boxScope = null,
                        rowCrossAxisBaseline = false,
                        staggerDelayMs = 0,
                    ),
                )
            }
        }
    }

    val cloneCount = MarqueeMath.computeCloneCount(
        viewportWidthPx = viewportWidthPx,
        spanPx = spanPx,
        reduceMotion = reduceMotion,
    )

    Box(modifier = outerModifier) {
        Layout(
            content = {
                renderTrackItems("marquee")
                if (!reduceMotion) {
                    repeat(cloneCount) { cloneIndex ->
                        Box(
                            modifier = Modifier
                                .focusProperties { canFocus = false }
                                .clearAndSetSemantics {},
                        ) {
                            renderTrackItems("marqueeClone$cloneIndex")
                        }
                    }
                }
            },
        ) { measurables, constraints ->
            val unbounded = Constraints(
                minWidth = 0,
                maxWidth = Constraints.Infinity,
                minHeight = 0,
                maxHeight = if (constraints.hasBoundedHeight) constraints.maxHeight else Constraints.Infinity,
            )
            val placeables = measurables.map { it.measure(unbounded) }
            val primary = placeables.firstOrNull()
            val measuredGroupW = primary?.width?.toFloat() ?: 0f
            val layoutH = (placeables.maxOfOrNull { it.height } ?: 0)
                .coerceIn(constraints.minHeight, constraints.maxHeight)
            val layoutW = if (constraints.hasBoundedWidth) {
                constraints.maxWidth
            } else {
                measuredGroupW.roundToInt().coerceIn(constraints.minWidth, constraints.maxWidth)
            }
            if (groupWidthPx != measuredGroupW) groupWidthPx = measuredGroupW
            if (viewportWidthPx != layoutW.toFloat()) viewportWidthPx = layoutW.toFloat()

            layout(layoutW, layoutH) {
                if (primary == null) return@layout
                val primaryY = (layoutH - primary.height) / 2
                if (reduceMotion || measuredGroupW <= 0f) {
                    val staticX = if (isRtl) layoutW - primary.width else 0
                    primary.place(staticX, primaryY)
                } else {
                    val activeSpan = measuredGroupW + spacingPx
                    val offsets = MarqueeMath.computeTrackOffsets(
                        offsetPx = offsetPx,
                        spanPx = activeSpan,
                        groupWidthPx = measuredGroupW,
                        viewportWidthPx = layoutW.toFloat(),
                        isRtl = isRtl,
                        scrollSign = scrollSign,
                    )
                    val baseX = offsets.primaryOffsetPx.roundToInt()
                    primary.place(baseX, primaryY)
                    val step = if (isRtl) -activeSpan else activeSpan
                    for (i in 1 until placeables.size) {
                        val clone = placeables[i]
                        val cloneX = (offsets.primaryOffsetPx + step * i).roundToInt()
                        clone.place(cloneX, (layoutH - clone.height) / 2)
                    }
                }
            }
        }
    }
}
