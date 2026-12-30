package com.appactor.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.inset
import androidx.compose.ui.layout.IntrinsicMeasurable
import androidx.compose.ui.layout.IntrinsicMeasureScope
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasurePolicy
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.findRootCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.appactor.screens.MotionColorScheme
import com.appactor.screens.ScreenNode
import com.appactor.screens.SequenceModel
import com.appactor.screens.SequenceSample
import com.appactor.screens.SequenceSampleValue
import com.appactor.screens.SequenceSampler
import com.appactor.screens.jsonDouble
import com.appactor.screens.jsonString
import com.appactor.screens.partIndex
import com.appactor.screens.stableIdentity
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Set to `true` inside `<Sequence>` stages so descendant `<ProgressBar>` nodes automatically
 * render as decorative (`clearAndSetSemantics {}`).
 */
internal val LocalInsideSequence = compositionLocalOf { false }

/**
 * Publishes the live frame-clock [SequenceFrameController] to `<Sequence>` stage children
 * keyed by numeric `partIndex`.
 */
internal val LocalSequenceFrameState = compositionLocalOf<SequenceFrameController?> { null }

/**
 * Snapshot-backed per-sequence frame state holder driving `graphicsLayer` and draw-phase
 * reads without forcing outer screen relayout or full-subtree recomposition.
 */
internal class SequenceFrameController(
    val sequence: SequenceModel,
    initialIsDark: Boolean,
    initialSample: SequenceSample,
) {
    var isDark: Boolean = initialIsDark
        private set

    var sample: SequenceSample by mutableStateOf(initialSample)
        private set

    var elapsedMs: Double by mutableStateOf(0.0)
        private set

    var isCompleted: Boolean by mutableStateOf(!sequence.loop && sequence.totalDurationMs <= 0.0)
        private set

    /** Monotonic count of frame ticks executed (0 under Reduce Motion or off-viewport). */
    var activeTickCount: Long = 0L
        private set

    private val controlledPropsByPart: Map<Int, Set<String>> = buildMap {
        val map = HashMap<Int, MutableSet<String>>()
        for (part in sequence.parts) {
            if (part.initial.isNotEmpty()) {
                map.getOrPut(part.index) { HashSet() }.addAll(part.initial.keys)
            }
        }
        for (phase in sequence.phases) {
            for (track in phase.tracks) {
                map.getOrPut(track.partIndex) { HashSet() }.add(track.property)
            }
        }
        putAll(map)
    }

    private val scheme: MotionColorScheme
        get() = if (isDark) MotionColorScheme.DARK else MotionColorScheme.LIGHT

    fun hasPart(partIndex: Int): Boolean =
        partIndex in 0 until sequence.parts.size || controlledPropsByPart.containsKey(partIndex)

    fun controlsProperty(partIndex: Int, property: String): Boolean =
        controlledPropsByPart[partIndex]?.contains(property) == true

    fun controlsSurfaceMorph(partIndex: Int): Boolean =
        controlsProperty(partIndex, "width") ||
            controlsProperty(partIndex, "height") ||
            controlsProperty(partIndex, "cornerRadius") ||
            controlsProperty(partIndex, "background") ||
            controlsProperty(partIndex, "borderColor")

    fun partState(partIndex: Int?): Map<String, SequenceSampleValue>? =
        if (partIndex != null) sample.parts.getOrNull(partIndex) else null

    fun partColor(partIndex: Int?, property: String): Color? {
        val hex = (partState(partIndex)?.get(property) as? SequenceSampleValue.Text)?.value ?: return null
        return SurfaceParser.parseHexColor(hex)
    }

    fun updateTheme(dark: Boolean, reduceMotion: Boolean) {
        if (isDark == dark) return
        isDark = dark
        if (reduceMotion) {
            applyStillFrame()
        } else {
            sample = SequenceSampler.sampleSequence(sequence, elapsedMs, scheme)
        }
    }

    fun advanceBy(deltaMs: Double) {
        if (!deltaMs.isFinite() || deltaMs <= 0.0) return
        activeTickCount += 1L
        val total = sequence.totalDurationMs
        val next = if (!sequence.loop && total > 0.0) {
            min(total, elapsedMs + deltaMs)
        } else {
            elapsedMs + deltaMs
        }
        elapsedMs = next
        if (!sequence.loop && total > 0.0 && next >= total && !isCompleted) {
            isCompleted = true
        }
        sample = SequenceSampler.sampleSequence(sequence, next, scheme)
    }

    fun seekTo(targetMs: Double) {
        val clamped = targetMs.coerceAtLeast(0.0)
        elapsedMs = clamped
        val total = sequence.totalDurationMs
        isCompleted = !sequence.loop && total > 0.0 && clamped >= total
        sample = SequenceSampler.sampleSequence(sequence, clamped, scheme)
    }

    fun applyStillFrame() {
        sample = SequenceSampler.sampleStillSequence(sequence, scheme)
    }

    fun resetToStart() {
        elapsedMs = 0.0
        isCompleted = !sequence.loop && sequence.totalDurationMs <= 0.0
        sample = SequenceSampler.sampleSequence(sequence, 0.0, scheme)
    }
}

internal object SequenceLayoutMath {
    data class StageTransform(
        val scale: Float,
        val offsetXPx: Float,
        val offsetYPx: Float,
    )

    /**
     * Aspect-fits a logical `viewWidth × viewHeight` stage centered inside container bounds.
     */
    fun computeStageFit(
        containerWidthPx: Float,
        containerHeightPx: Float,
        viewWidth: Double,
        viewHeight: Double,
    ): StageTransform {
        if (containerWidthPx <= 0f || containerHeightPx <= 0f || viewWidth <= 0.0 || viewHeight <= 0.0) {
            return StageTransform(scale = 1f, offsetXPx = 0f, offsetYPx = 0f)
        }
        val vw = viewWidth.toFloat()
        val vh = viewHeight.toFloat()
        val scale = min(containerWidthPx / vw, containerHeightPx / vh)
        val offsetX = (containerWidthPx - vw * scale) / 2f
        val offsetY = (containerHeightPx - vh * scale) / 2f
        return StageTransform(scale = scale, offsetXPx = offsetX, offsetYPx = offsetY)
    }

    /**
     * Computes clip rect for `reveal` wipes in the current layout direction.
     */
    fun computeRevealClipRect(
        width: Float,
        height: Float,
        reveal: Float,
        revealFrom: String,
        isRtl: Boolean,
    ): Rect {
        val clamped = reveal.coerceIn(0f, 1f)
        val w = width.coerceAtLeast(0f)
        val h = height.coerceAtLeast(0f)
        return when (revealFrom) {
            "top" -> Rect(0f, 0f, w, h * clamped)
            "bottom" -> Rect(0f, h * (1f - clamped), w, h)
            "leading" -> if (isRtl) Rect(w * (1f - clamped), 0f, w, h) else Rect(0f, 0f, w * clamped, h)
            "trailing" -> if (isRtl) Rect(0f, 0f, w * clamped, h) else Rect(w * (1f - clamped), 0f, w, h)
            else -> Rect(0f, 0f, w * clamped, h)
        }
    }

    /**
     * Computes a centered visual morph rect so animated `width`/`height` never force outer relayout.
     */
    fun computeMorphSurfaceRect(
        baseWidth: Float,
        baseHeight: Float,
        morphWidthPx: Float,
        morphHeightPx: Float,
    ): Rect {
        val left = (baseWidth - morphWidthPx) / 2f
        val top = (baseHeight - morphHeightPx) / 2f
        return Rect(left, top, left + morphWidthPx, top + morphHeightPx)
    }

    fun shouldSequenceTick(
        playWhenVisible: Boolean,
        isVisible: Boolean,
        isBackgrounded: Boolean,
        isCovered: Boolean,
        isDismissed: Boolean,
        parentActive: Boolean,
        isScreenActive: Boolean,
        isInViewport: Boolean,
        reduceMotion: Boolean,
        totalDurationMs: Double,
        loop: Boolean,
        elapsedMs: Double,
    ): Boolean {
        if (reduceMotion) return false
        if (!isVisible || isBackgrounded || isCovered || isDismissed || !parentActive || !isScreenActive) {
            return false
        }
        if (!isInViewport) return false
        if (totalDurationMs <= 0.0) return false
        if (!loop && elapsedMs >= totalDurationMs) return false
        return true
    }
}

/**
 * Draws layout-safe morphed `width`/`height`/`cornerRadius`/`background`/`borderColor`
 * strictly inside a `<Sequence>` stage without forcing parent layout passes.
 */
internal fun Modifier.drawSequenceMorphSurface(
    node: ScreenNode,
    controller: SequenceFrameController,
    isDark: Boolean,
): Modifier {
    val partIdx = node.partIndex ?: return this
    if (!controller.controlsSurfaceMorph(partIdx)) return this
    val props = node.properties
    val (staticBgColor, staticBgBrush) = SurfaceParser.resolveBackgroundBrush(props["background"], isDark)
    val staticBorder = SurfaceParser.border(props["border"], isDark)
    val staticRadii = SurfaceParser.cornerRadii(props["cornerRadius"])
    val staticClipShape = props["clipShape"].jsonString()
    val hasUniformStaticCorner = staticRadii.topLeading == staticRadii.topTrailing &&
        staticRadii.topLeading == staticRadii.bottomLeading &&
        staticRadii.topLeading == staticRadii.bottomTrailing

    return drawWithContent {
        val state = controller.partState(partIdx)
        val morphW = (state?.get("width") as? SequenceSampleValue.Number)?.value?.toFloat()?.dp?.toPx()
            ?: size.width
        val morphH = (state?.get("height") as? SequenceSampleValue.Number)?.value?.toFloat()?.dp?.toPx()
            ?: size.height
        val rect = SequenceLayoutMath.computeMorphSurfaceRect(size.width, size.height, morphW, morphH)
        val maxRadius = min(rect.width, rect.height).coerceAtLeast(0f) / 2f
        val animatedCornerPx = (state?.get("cornerRadius") as? SequenceSampleValue.Number)?.value?.toFloat()?.dp?.toPx()
        val isRtl = layoutDirection == LayoutDirection.Rtl

        val morphRoundRect = when {
            animatedCornerPx != null -> {
                val r = CornerRadius(animatedCornerPx.coerceIn(0f, maxRadius))
                RoundRect(rect, r, r, r, r)
            }
            staticClipShape == "circle" || staticClipShape == "capsule" -> {
                val r = CornerRadius(maxRadius)
                RoundRect(rect, r, r, r, r)
            }
            hasUniformStaticCorner -> {
                val r = CornerRadius(staticRadii.topLeading.dp.toPx().coerceIn(0f, maxRadius))
                RoundRect(rect, r, r, r, r)
            }
            else -> {
                val tl = (if (isRtl) staticRadii.topTrailing else staticRadii.topLeading).dp.toPx().coerceIn(0f, maxRadius)
                val tr = (if (isRtl) staticRadii.topLeading else staticRadii.topTrailing).dp.toPx().coerceIn(0f, maxRadius)
                val br = (if (isRtl) staticRadii.bottomLeading else staticRadii.bottomTrailing).dp.toPx().coerceIn(0f, maxRadius)
                val bl = (if (isRtl) staticRadii.bottomTrailing else staticRadii.bottomLeading).dp.toPx().coerceIn(0f, maxRadius)
                RoundRect(
                    rect = rect,
                    topLeft = CornerRadius(tl),
                    topRight = CornerRadius(tr),
                    bottomRight = CornerRadius(br),
                    bottomLeft = CornerRadius(bl),
                )
            }
        }
        val morphPath = Path().apply { addRoundRect(morphRoundRect) }

        val animatedBgColor = controller.partColor(partIdx, "background")
        if (animatedBgColor != null) {
            if (animatedBgColor.alpha > 0f) {
                drawPath(path = morphPath, color = animatedBgColor)
            }
        } else if (staticBgBrush != null) {
            if (rect.width > 0f && rect.height > 0f) {
                clipPath(morphPath) {
                    inset(
                        left = rect.left,
                        top = rect.top,
                        right = size.width - rect.right,
                        bottom = size.height - rect.bottom,
                    ) {
                        drawRect(brush = staticBgBrush)
                    }
                }
            }
        } else if (staticBgColor != null && staticBgColor.alpha > 0f) {
            drawPath(path = morphPath, color = staticBgColor)
        }

        clipPath(morphPath) {
            this@drawWithContent.drawContent()
        }

        val borderColor = controller.partColor(partIdx, "borderColor") ?: staticBorder?.color
        val borderWidthPx = staticBorder?.widthDp?.dp?.toPx() ?: 0f
        if (borderColor != null && borderWidthPx > 0f && borderColor.alpha > 0f) {
            val insetPx = borderWidthPx / 2f
            val borderRect = Rect(
                left = rect.left + insetPx,
                top = rect.top + insetPx,
                right = (rect.right - insetPx).coerceAtLeast(rect.left + insetPx),
                bottom = (rect.bottom - insetPx).coerceAtLeast(rect.top + insetPx),
            )
            val borderMaxR = min(borderRect.width, borderRect.height).coerceAtLeast(0f) / 2f
            val borderRoundRect = RoundRect(
                rect = borderRect,
                topLeft = CornerRadius((morphRoundRect.topLeftCornerRadius.x - insetPx).coerceIn(0f, borderMaxR)),
                topRight = CornerRadius((morphRoundRect.topRightCornerRadius.x - insetPx).coerceIn(0f, borderMaxR)),
                bottomRight = CornerRadius((morphRoundRect.bottomRightCornerRadius.x - insetPx).coerceIn(0f, borderMaxR)),
                bottomLeft = CornerRadius((morphRoundRect.bottomLeftCornerRadius.x - insetPx).coerceIn(0f, borderMaxR)),
            )
            val borderPath = Path().apply { addRoundRect(borderRoundRect) }
            drawPath(path = borderPath, color = borderColor, style = Stroke(width = borderWidthPx))
        }
    }
}

@Composable
internal fun RenderSequence(
    node: ScreenNode,
    context: NodeRenderContext,
    extra: Modifier,
) {
    val sequence = node.sequence ?: return
    val props = node.properties
    val viewWidth = sequence.viewWidth?.takeIf { it > 0.0 } ?: return
    val viewHeight = sequence.viewHeight?.takeIf { it > 0.0 } ?: return
    val a11yLabel = props["accessibilityLabel"].jsonString()?.takeIf { it.isNotBlank() }
    val reduceMotion = rememberEffectiveReduceMotion(context.reduceMotionOverride)
    val isSessionActive = rememberIsSessionActive(context)
    val scheme = if (context.isDark) MotionColorScheme.DARK else MotionColorScheme.LIGHT
    val seqKey = node.stableIdentity(context.screenId, context.path)

    val controller = remember(seqKey, sequence) {
        val initial = if (reduceMotion) {
            SequenceSampler.sampleStillSequence(sequence, scheme)
        } else {
            SequenceSampler.sampleSequence(sequence, 0.0, scheme)
        }
        SequenceFrameController(
            sequence = sequence,
            initialIsDark = context.isDark,
            initialSample = initial,
        )
    }

    LaunchedEffect(controller, context.isDark, reduceMotion) {
        controller.updateTheme(context.isDark, reduceMotion)
        if (reduceMotion) {
            controller.applyStillFrame()
        }
    }

    var isInViewport by remember(seqKey) { mutableStateOf(true) }

    val session = context.session
    val contentActive = LocalContentActive.current
    val shouldTick = SequenceLayoutMath.shouldSequenceTick(
        playWhenVisible = sequence.playWhenVisible,
        isVisible = session?.isVisible ?: true,
        isBackgrounded = session?.isBackgrounded ?: false,
        isCovered = session?.isCovered ?: false,
        isDismissed = session?.isDismissed ?: false,
        parentActive = contentActive,
        isScreenActive = isSessionActive,
        isInViewport = isInViewport,
        reduceMotion = reduceMotion,
        totalDurationMs = sequence.totalDurationMs,
        loop = sequence.loop,
        elapsedMs = if (controller.isCompleted) sequence.totalDurationMs else 0.0,
    )

    LaunchedEffect(controller, reduceMotion, isInViewport, sequence.playWhenVisible) {
        if (reduceMotion) {
            controller.applyStillFrame()
        } else if (sequence.playWhenVisible && !isInViewport) {
            controller.resetToStart()
        }
    }

    LaunchedEffect(controller, shouldTick) {
        if (!shouldTick) return@LaunchedEffect
        var lastFrameNanos = 0L
        val total = sequence.totalDurationMs
        while (true) {
            withFrameNanos { frameNanos ->
                if (lastFrameNanos != 0L) {
                    val deltaMs = (frameNanos - lastFrameNanos) / 1_000_000.0
                    if (deltaMs > 0.0) {
                        controller.advanceBy(deltaMs)
                    }
                }
                lastFrameNanos = frameNanos
            }
            if (!sequence.loop && total > 0.0 && controller.elapsedMs >= total) {
                break
            }
        }
    }

    val hasExplicitWidth = props["width"].jsonDouble()?.let { it > 0.0 } == true
    val hasExplicitHeight = props["height"].jsonDouble()?.let { it > 0.0 } == true
    val hasExplicitAspectRatio = props["aspectRatio"].jsonDouble()?.let { it > 0.0 } == true
    val stageRatio = (viewWidth / viewHeight).toFloat()

    val outerModifier = extra
        .applyParentPlacement(node, context)
        .applyNodeFrame(node, skipOffset = LocalSequenceFrameState.current.controlsTranslation(node))
        .then(if (!hasExplicitWidth && !hasExplicitAspectRatio) Modifier.fillMaxWidth() else Modifier)
        .then(if (!hasExplicitHeight && !hasExplicitAspectRatio) Modifier.aspectRatio(stageRatio) else Modifier)
        .applyBoxDecoration(node, context.isDark, applyInnerPadding = true)
        .clipToBounds()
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

    val viewWidthDp = viewWidth.toFloat().dp
    val viewHeightDp = viewHeight.toFloat().dp
    val density = LocalDensity.current
    val stageWPx = with(density) { viewWidthDp.roundToPx() }.coerceAtLeast(1)
    val stageHPx = with(density) { viewHeightDp.roundToPx() }.coerceAtLeast(1)
    val stageChildren = if (sequence.children.isNotEmpty()) sequence.children else node.children

    val measurePolicy = remember(stageWPx, stageHPx, stageRatio) {
        object : MeasurePolicy {
            override fun MeasureScope.measure(
                measurables: List<Measurable>,
                constraints: Constraints,
            ): MeasureResult {
                val stagePlaceable = measurables.firstOrNull()?.measure(
                    Constraints.fixed(stageWPx, stageHPx),
                )
                val containerW = if (constraints.hasBoundedWidth) {
                    constraints.maxWidth
                } else {
                    stageWPx.coerceIn(constraints.minWidth, constraints.maxWidth)
                }
                val containerH = if (constraints.hasBoundedHeight) {
                    constraints.maxHeight
                } else {
                    (containerW / stageRatio).roundToInt().coerceIn(constraints.minHeight, constraints.maxHeight)
                }
                val fit = SequenceLayoutMath.computeStageFit(
                    containerWidthPx = containerW.toFloat(),
                    containerHeightPx = containerH.toFloat(),
                    viewWidth = stageWPx.toDouble(),
                    viewHeight = stageHPx.toDouble(),
                )
                return layout(containerW, containerH) {
                    stagePlaceable?.placeWithLayer(0, 0) {
                        transformOrigin = TransformOrigin(0f, 0f)
                        scaleX = fit.scale
                        scaleY = fit.scale
                        translationX = fit.offsetXPx
                        translationY = fit.offsetYPx
                    }
                }
            }

            override fun IntrinsicMeasureScope.minIntrinsicWidth(
                measurables: List<IntrinsicMeasurable>,
                height: Int,
            ): Int = if (height > 0 && height != Constraints.Infinity) {
                (height * stageRatio).roundToInt().coerceAtLeast(1)
            } else {
                stageWPx
            }

            override fun IntrinsicMeasureScope.maxIntrinsicWidth(
                measurables: List<IntrinsicMeasurable>,
                height: Int,
            ): Int = minIntrinsicWidth(measurables, height)

            override fun IntrinsicMeasureScope.minIntrinsicHeight(
                measurables: List<IntrinsicMeasurable>,
                width: Int,
            ): Int = if (width > 0 && width != Constraints.Infinity) {
                (width / stageRatio).roundToInt().coerceAtLeast(1)
            } else {
                stageHPx
            }

            override fun IntrinsicMeasureScope.maxIntrinsicHeight(
                measurables: List<IntrinsicMeasurable>,
                width: Int,
            ): Int = minIntrinsicHeight(measurables, width)
        }
    }

    Layout(
        modifier = outerModifier,
        measurePolicy = measurePolicy,
        content = {
            CompositionLocalProvider(
                LocalInsideSequence provides true,
                LocalSequenceFrameState provides controller,
            ) {
                if (stageChildren.size == 1) {
                    Box(
                        modifier = Modifier.size(viewWidthDp, viewHeightDp),
                        contentAlignment = Alignment.Center,
                    ) {
                        RenderNode(
                            node = stageChildren[0],
                            context = context.copy(
                                path = "${context.path}.seq[0]",
                                rowScope = null,
                                columnScope = null,
                                boxScope = this,
                                rowCrossAxisBaseline = false,
                                staggerDelayMs = 0,
                            ),
                        )
                    }
                } else {
                    Column(
                        modifier = Modifier.size(viewWidthDp, viewHeightDp),
                        verticalArrangement = Arrangement.Center,
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        stageChildren.forEachIndexed { index, child ->
                            RenderNode(
                                node = child,
                                context = context.copy(
                                    path = "${context.path}.seq[$index]",
                                    rowScope = null,
                                    columnScope = this@Column,
                                    boxScope = null,
                                    rowCrossAxisBaseline = false,
                                    staggerDelayMs = 0,
                                ),
                            )
                        }
                    }
                }
            }
        },
    )
}

