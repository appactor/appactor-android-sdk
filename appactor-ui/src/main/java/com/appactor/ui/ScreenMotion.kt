package com.appactor.ui

import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.invisibleToUser
import androidx.compose.ui.composed
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.findRootCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.appactor.screens.AmbientMotion
import com.appactor.screens.EnterMotion
import com.appactor.screens.MotionCurves
import com.appactor.screens.NodeMotion
import com.appactor.screens.ScreenNode
import com.appactor.screens.SequenceSampleValue
import com.appactor.screens.ShimmerConfig
import com.appactor.screens.jsonBool
import com.appactor.screens.jsonDouble
import com.appactor.screens.jsonObj
import com.appactor.screens.jsonString
import com.appactor.screens.partIndex
import kotlin.math.PI
import kotlin.math.cos

/**
 * Optional override for system Reduce Motion (`Settings.Global.ANIMATOR_DURATION_SCALE == 0f`).
 * When `null`, renderers read the live Android system setting.
 */
internal val LocalReduceMotion = compositionLocalOf<Boolean?> { null }

/**
 * Tracks whether delayed entrance animations on the node or any ancestor have become visible
 * and interactive. Interactive controls must stay disabled and hidden from accessibility while `false`.
 */
internal val LocalEntranceVisible = compositionLocalOf { true }

/**
 * Tracks whether the node and all ancestors are interactive (`true`) or inert (`false`, e.g.
 * during a delayed entrance while invisible or under static `opacity <= 0`).
 * Controls read this to omit click/drag/focus handlers so touches pass through to siblings underneath.
 */
internal val LocalNodeInteractive = compositionLocalOf { true }

internal class EntranceVisibilityState(initialVisible: Boolean) {
    var isVisible: Boolean by mutableStateOf(initialVisible)
}

internal fun SequenceFrameController?.controlsTranslation(node: ScreenNode): Boolean {
    val idx = node.partIndex ?: return false
    return this != null && (controlsProperty(idx, "offsetX") || controlsProperty(idx, "offsetY"))
}

/**
 * Resolves effective Reduce Motion state from an explicit node/preview override,
 * enclosing [LocalReduceMotion], or cached Android `Settings.Global.ANIMATOR_DURATION_SCALE`.
 */
@Composable
internal fun rememberEffectiveReduceMotion(override: Boolean? = null): Boolean {
    val local = LocalReduceMotion.current
    if (override != null) return override
    if (local != null) return local
    return rememberSystemReduceMotion()
}

@Composable
private fun rememberSystemReduceMotion(): Boolean {
    val context = LocalContext.current
    val appContext = context.applicationContext ?: context
    val lifecycleOwner = LocalLifecycleOwner.current
    var reduceMotion by remember(appContext) {
        mutableStateOf(isReduceMotionEnabled(appContext, override = null))
    }
    DisposableEffect(appContext, lifecycleOwner) {
        val refresh = {
            val latest = isReduceMotionEnabled(appContext, override = null)
            if (reduceMotion != latest) {
                reduceMotion = latest
            }
        }
        val resolver = appContext.contentResolver
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                refresh()
            }
        }
        val uri = Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE)
        if (uri != null) {
            runCatching { resolver.registerContentObserver(uri, false, observer) }
        }
        val lifecycleObserver = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                refresh()
            }
        }
        lifecycleOwner.lifecycle.addObserver(lifecycleObserver)
        refresh()
        onDispose {
            runCatching { resolver.unregisterContentObserver(observer) }
            lifecycleOwner.lifecycle.removeObserver(lifecycleObserver)
        }
    }
    return reduceMotion
}

/**
 * Tracks whether the enclosing Android [Lifecycle] is currently started/resumed.
 */
@Composable
internal fun rememberLifecycleActive(): Boolean {
    val lifecycleOwner = LocalLifecycleOwner.current
    var active by remember(lifecycleOwner) {
        mutableStateOf(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
    }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START, Lifecycle.Event.ON_RESUME -> active = true
                Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP -> active = false
                else -> Unit
            }
        }
        active = lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }
    return active
}

/**
 * Combines screen activity, enclosing container visibility (`LocalContentActive`),
 * presentation session lifecycle (`isVisible`, `!isBackgrounded`, `!isCovered`, `!isDismissed`),
 * and Android lifecycle state.
 */
@Composable
internal fun rememberIsSessionActive(context: NodeRenderContext): Boolean {
    val contentActive = LocalContentActive.current
    val lifecycleActive = rememberLifecycleActive()
    val session = context.session
    val sessionActive = session == null ||
        (!session.isDismissed && session.isVisible && !session.isBackgrounded && !session.isCovered)
    return context.isScreenActive && contentActive && sessionActive && lifecycleActive
}

/**
 * Maps web CSS `perspective(800px)` to Compose `GraphicsLayerScope.cameraDistance`
 * scaled by display density so 3D `rotateX`/`rotateY` tilts keep consistent depth.
 */
internal fun perspectiveCameraDistance(density: Float): Float =
    (800f / 72f) * density.coerceAtLeast(1f)

internal data class NodeMotionTransform(
    val alpha: Float = 1f,
    val translationXDp: Float = 0f,
    val translationYDp: Float = 0f,
    val scaleX: Float = 1f,
    val scaleY: Float = 1f,
    val rotationDeg: Float = 0f,
    val rotateXDeg: Float = 0f,
    val rotateYDeg: Float = 0f,
) {
    val isIdentity: Boolean
        get() = alpha == 1f &&
            translationXDp == 0f &&
            translationYDp == 0f &&
            scaleX == 1f &&
            scaleY == 1f &&
            rotationDeg == 0f &&
            rotateXDeg == 0f &&
            rotateYDeg == 0f
}

/**
 * Deterministic micro-motion sampling reusing `:appactor-screens` [MotionCurves].
 */
internal object NodeMotionMath {
    fun totalEnterDurationMs(enter: EnterMotion?, staggerDelayMs: Int): Double {
        if (enter == null) return 0.0
        val delay = (enter.delayMs + staggerDelayMs).coerceAtLeast(0).toDouble()
        return delay + enter.durationMs.coerceAtLeast(1).toDouble()
    }

    fun isEnterInteractive(
        enter: EnterMotion?,
        elapsedMs: Double,
        staggerDelayMs: Int,
        reduceMotion: Boolean,
    ): Boolean {
        if (reduceMotion || enter == null) return true
        val delayMs = (enter.delayMs + staggerDelayMs).coerceAtLeast(0).toDouble()
        if (delayMs <= 0.0) return true
        if (elapsedMs < delayMs) return false
        return sampleEnter(enter, elapsedMs, staggerDelayMs, isRtl = false).alpha > 0.05f
    }

    fun sampleEnter(
        enter: EnterMotion,
        elapsedMs: Double,
        staggerDelayMs: Int,
        isRtl: Boolean,
    ): NodeMotionTransform {
        val delayMs = (enter.delayMs + staggerDelayMs).coerceAtLeast(0).toDouble()
        val durationMs = enter.durationMs.coerceAtLeast(1).toDouble()
        val p = MotionCurves.sampleProgress(
            elapsedMs = elapsedMs.coerceAtLeast(0.0),
            delayMs = delayMs,
            durationMs = durationMs,
            curve = enter.curve,
            loop = false,
        )
        val inv = (1.0 - p).toFloat()
        val alpha = p.coerceIn(0.0, 1.0).toFloat()
        return when (enter.preset) {
            "fade" -> NodeMotionTransform(alpha = alpha)
            "rise" -> NodeMotionTransform(alpha = alpha, translationYDp = 16f * inv)
            "drop" -> NodeMotionTransform(alpha = alpha, translationYDp = -16f * inv)
            "scale" -> {
                val s = (0.92 + 0.08 * p).toFloat().coerceAtLeast(0f)
                NodeMotionTransform(alpha = alpha, scaleX = s, scaleY = s)
            }
            "slideLeading" -> {
                val sign = if (isRtl) 1f else -1f
                NodeMotionTransform(alpha = alpha, translationXDp = sign * 24f * inv)
            }
            "slideTrailing" -> {
                val sign = if (isRtl) -1f else 1f
                NodeMotionTransform(alpha = alpha, translationXDp = sign * 24f * inv)
            }
            else -> NodeMotionTransform()
        }
    }

    fun sampleAmbient(
        ambient: AmbientMotion,
        elapsedMs: Double,
    ): NodeMotionTransform {
        val periodMs = ambient.periodMs.coerceAtLeast(1).toDouble()
        val phase = ((elapsedMs.coerceAtLeast(0.0) % periodMs) / periodMs)
        // Smooth ease-in-out half-cosine wave: 0 -> 1 -> 0.
        val wave = (0.5 * (1.0 - cos(2.0 * PI * phase))).toFloat()
        return when (ambient.preset) {
            "float" -> NodeMotionTransform(translationYDp = -6f * wave)
            "pulse" -> NodeMotionTransform(alpha = 1f - 0.28f * wave)
            "breathe" -> {
                val s = 1f + 0.03f * wave
                NodeMotionTransform(scaleX = s, scaleY = s)
            }
            "spin" -> NodeMotionTransform(rotationDeg = (phase * 360.0).toFloat())
            else -> NodeMotionTransform()
        }
    }

    fun sampleNodeMotion(
        motion: NodeMotion?,
        elapsedMs: Double,
        staggerDelayMs: Int,
        isRtl: Boolean,
        reduceMotion: Boolean,
    ): NodeMotionTransform {
        if (motion == null || reduceMotion) return NodeMotionTransform()
        val enter = motion.enter
        val ambient = motion.ambient
        val enterPart = if (enter != null) {
            sampleEnter(enter, elapsedMs, staggerDelayMs, isRtl)
        } else {
            NodeMotionTransform()
        }
        val ambientStartMs = totalEnterDurationMs(enter, staggerDelayMs)
        val ambientPart = if (ambient != null && elapsedMs >= ambientStartMs) {
            sampleAmbient(ambient, elapsedMs - ambientStartMs)
        } else {
            NodeMotionTransform()
        }
        return combine(enterPart, ambientPart)
    }

    fun combine(a: NodeMotionTransform, b: NodeMotionTransform): NodeMotionTransform =
        NodeMotionTransform(
            alpha = (a.alpha * b.alpha).coerceIn(0f, 1f),
            translationXDp = a.translationXDp + b.translationXDp,
            translationYDp = a.translationYDp + b.translationYDp,
            scaleX = a.scaleX * b.scaleX,
            scaleY = a.scaleY * b.scaleY,
            rotationDeg = a.rotationDeg + b.rotationDeg,
            rotateXDeg = a.rotateXDeg + b.rotateXDeg,
            rotateYDeg = a.rotateYDeg + b.rotateYDeg,
        )
}

internal object ShimmerMath {
    /**
     * Maps normalized sweep progress `[0, 1]` to leading-edge band offset fraction.
     * Reverses direction automatically in RTL layouts.
     */
    fun sweepOffsetFraction(progress: Float, isRtl: Boolean): Float {
        val clamped = progress.coerceIn(0f, 1f)
        return if (isRtl) {
            2f - clamped * 3f
        } else {
            -1f + clamped * 3f
        }
    }
}

internal object AutoPlayPolicy {
    fun shouldCarouselAutoPlay(
        autoPlayIntervalMs: Int?,
        pageCount: Int,
        loop: Boolean,
        currentPage: Int,
        isVisible: Boolean,
        isBackgrounded: Boolean,
        isCovered: Boolean,
        isDismissed: Boolean,
        parentActive: Boolean,
        isScreenActive: Boolean,
        isDragging: Boolean,
        reduceMotion: Boolean,
        isInViewport: Boolean = true,
    ): Boolean {
        if (autoPlayIntervalMs == null || autoPlayIntervalMs <= 0) return false
        if (pageCount < 2) return false
        if (reduceMotion || isDragging) return false
        if (!isVisible || isBackgrounded || isCovered || isDismissed || !parentActive || !isScreenActive || !isInViewport) {
            return false
        }
        if (!loop && currentPage >= pageCount - 1) return false
        return true
    }
}

internal fun hasStaticTransformOrReveal(node: ScreenNode): Boolean {
    val props = node.properties
    val rotation = props["rotation"].jsonDouble() ?: 0.0
    val rotateX = props["rotateX"].jsonDouble() ?: 0.0
    val rotateY = props["rotateY"].jsonDouble() ?: 0.0
    val reveal = props["reveal"].jsonDouble()
    return rotation != 0.0 || rotateX != 0.0 || rotateY != 0.0 || (reveal != null && reveal < 1.0)
}

internal fun hasNodeMotionOrSequencePart(
    node: ScreenNode,
    sequenceController: SequenceFrameController?,
): Boolean {
    if (node.motion?.enter != null || node.motion?.ambient != null) return true
    if (node.type != "Button" && node.shimmer == true) return true
    if (hasStaticTransformOrReveal(node)) return true
    val idx = node.partIndex
    return sequenceController != null && idx != null && sequenceController.hasPart(idx)
}

/**
 * Shared frame-clock shimmer sweep clipped strictly to [clipShape].
 * Produces 0 active `withFrameNanos` ticks whenever [active] is `false`.
 */
internal fun Modifier.applyShimmerOverlay(
    enabled: Boolean,
    shimmerMs: Int,
    active: Boolean,
    clipShape: Shape,
    isRtl: Boolean,
    alpha: Float = 0.28f,
): Modifier {
    if (!enabled || !active) return this
    return composed {
        val durationMs = shimmerMs.coerceIn(400, 10_000).toFloat()
        var progress by remember(durationMs) { mutableFloatStateOf(0f) }

        LaunchedEffect(durationMs, active) {
            var lastFrameNanos = 0L
            var elapsedMs = 0f
            while (true) {
                withFrameNanos { frameNanos ->
                    if (lastFrameNanos != 0L) {
                        elapsedMs = (elapsedMs + (frameNanos - lastFrameNanos) / 1_000_000f) % durationMs
                        progress = (elapsedMs / durationMs).coerceIn(0f, 1f)
                    }
                    lastFrameNanos = frameNanos
                }
            }
        }

        drawWithContent {
            drawContent()
            if (size.width <= 0f || size.height <= 0f) return@drawWithContent
            val bandW = size.width * 0.35f
            val startX = ShimmerMath.sweepOffsetFraction(progress, isRtl) * size.width
            val brush = Brush.linearGradient(
                colors = listOf(Color.Transparent, Color.White.copy(alpha = alpha), Color.Transparent),
                start = Offset(startX, 0f),
                end = Offset(startX + bandW, size.height),
            )
            when (val outline = clipShape.createOutline(size, layoutDirection, this)) {
                is Outline.Rectangle -> clipRect(
                    left = outline.rect.left,
                    top = outline.rect.top,
                    right = outline.rect.right,
                    bottom = outline.rect.bottom,
                ) {
                    drawRect(brush = brush)
                }
                is Outline.Rounded -> {
                    val path = Path().apply { addRoundRect(outline.roundRect) }
                    clipPath(path) { drawRect(brush = brush) }
                }
                is Outline.Generic -> clipPath(outline.path) { drawRect(brush = brush) }
            }
        }
    }
}

/** Applies node motion, transforms, reveal clip, sequence sampling, and shimmer modifiers. */
internal fun Modifier.applyNodeMotion(
    node: ScreenNode,
    context: NodeRenderContext,
    clipShape: Shape = resolveNodeClipShape(node),
    entranceState: EntranceVisibilityState? = null,
): Modifier = composed {
    val sequenceController = LocalSequenceFrameState.current
    if (!hasNodeMotionOrSequencePart(node, sequenceController)) {
        return@composed this
    }

    val reduceMotion = rememberEffectiveReduceMotion(context.reduceMotionOverride)
    val isSessionActive = rememberIsSessionActive(context)
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val density = LocalDensity.current.density
    val props = node.properties

    val motion = node.motion
    val enter = motion?.enter
    val ambient = motion?.ambient
    val needsNodeClock = !reduceMotion && isSessionActive && (enter != null || ambient != null)
    val hasNonButtonShimmer = node.type != "Button" && node.shimmer == true

    var isInViewport by remember { mutableStateOf(true) }
    val elapsedMsState = remember(node.id, context.path, enter, ambient, context.staggerDelayMs) {
        mutableDoubleStateOf(0.0)
    }
    var enterDone by remember(node.id, context.path, enter, context.staggerDelayMs) {
        mutableStateOf(enter == null)
    }
    val shouldTickNodeClock = needsNodeClock && isInViewport && (ambient != null || !enterDone)

    LaunchedEffect(reduceMotion, enter, context.staggerDelayMs, entranceState) {
        if (entranceState != null && !entranceState.isVisible &&
            NodeMotionMath.isEnterInteractive(enter, elapsedMsState.doubleValue, context.staggerDelayMs, reduceMotion)
        ) {
            entranceState.isVisible = true
        }
    }

    LaunchedEffect(shouldTickNodeClock, enter, ambient, context.staggerDelayMs, entranceState) {
        if (!shouldTickNodeClock) return@LaunchedEffect
        var lastFrameNanos = 0L
        val totalEnterMs = NodeMotionMath.totalEnterDurationMs(enter, context.staggerDelayMs)
        while (true) {
            withFrameNanos { frameNanos ->
                if (lastFrameNanos != 0L) {
                    val deltaMs = ((frameNanos - lastFrameNanos) / 1_000_000.0).coerceIn(0.0, 100.0)
                    if (deltaMs > 0.0) {
                        elapsedMsState.doubleValue += deltaMs
                    }
                }
                lastFrameNanos = frameNanos
            }
            val nowMs = elapsedMsState.doubleValue
            if (entranceState != null && !entranceState.isVisible &&
                NodeMotionMath.isEnterInteractive(enter, nowMs, context.staggerDelayMs, reduceMotion = false)
            ) {
                entranceState.isVisible = true
            }
            if (!enterDone && nowMs >= totalEnterMs) {
                if (ambient == null) {
                    elapsedMsState.doubleValue = totalEnterMs
                }
                if (entranceState != null && !entranceState.isVisible) {
                    entranceState.isVisible = true
                }
                enterDone = true
                if (ambient == null) break
            }
        }
    }

    val partIndex = node.partIndex
    val partTracked = sequenceController != null && partIndex != null && sequenceController.hasPart(partIndex)
    val staticOffsetObj = props["offset"].jsonObj()
    val staticOffsetX = staticOffsetObj?.get("x").jsonDouble()?.toFloat() ?: 0f
    val staticOffsetY = staticOffsetObj?.get("y").jsonDouble()?.toFloat() ?: 0f
    val staticRotation = props["rotation"].jsonDouble()?.toFloat() ?: 0f
    val staticRotateX = props["rotateX"].jsonDouble()?.toFloat() ?: 0f
    val staticRotateY = props["rotateY"].jsonDouble()?.toFloat() ?: 0f
    val staticReveal = props["reveal"].jsonDouble()?.toFloat()
    val revealFrom = props["revealFrom"].jsonString() ?: "leading"
    val controlsReveal = partTracked && sequenceController!!.controlsProperty(partIndex!!, "reveal")
    val controlsOpacity = partTracked && sequenceController!!.controlsProperty(partIndex!!, "opacity")
    val controlsOffset = partTracked && (
        sequenceController!!.controlsProperty(partIndex!!, "offsetX") ||
            sequenceController.controlsProperty(partIndex, "offsetY")
        )
    val shimmerMs = node.shimmerMs ?: ShimmerConfig.DEFAULT_SHIMMER_MS

    val visibilityModifier = if (needsNodeClock || hasNonButtonShimmer) {
        Modifier.onGloballyPositioned { coordinates ->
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
    } else {
        Modifier
    }

    val layerModifier = Modifier.graphicsLayer {
        val nodeTransform = NodeMotionMath.sampleNodeMotion(
            motion = motion,
            elapsedMs = elapsedMsState.doubleValue,
            staggerDelayMs = context.staggerDelayMs,
            isRtl = isRtl,
            reduceMotion = reduceMotion,
        )
        val partState = if (partTracked) sequenceController!!.partState(partIndex) else null

        var finalAlpha = nodeTransform.alpha
        var txDp = nodeTransform.translationXDp
        var tyDp = nodeTransform.translationYDp
        var sx = nodeTransform.scaleX
        var sy = nodeTransform.scaleY
        var rotZ = staticRotation + nodeTransform.rotationDeg
        var rotX = staticRotateX + nodeTransform.rotateXDeg
        var rotY = staticRotateY + nodeTransform.rotateYDeg

        if (partState != null) {
            if (controlsOpacity) {
                finalAlpha *= (partState["opacity"] as? SequenceSampleValue.Number)?.value?.toFloat()?.coerceIn(0f, 1f) ?: 1f
            } else {
                // Static opacity handled by applyBoxDecoration when not animated by sequence.
            }
            if (controlsOffset) {
                val ox = (partState["offsetX"] as? SequenceSampleValue.Number)?.value?.toFloat() ?: staticOffsetX
                val oy = (partState["offsetY"] as? SequenceSampleValue.Number)?.value?.toFloat() ?: staticOffsetY
                // applyNodeFrame skips static layout offset when sequence controls translation.
                txDp += ox
                tyDp += oy
            }
            val baseScale = (partState["scale"] as? SequenceSampleValue.Number)?.value?.toFloat() ?: 1f
            val partScaleX = (partState["scaleX"] as? SequenceSampleValue.Number)?.value?.toFloat() ?: 1f
            val partScaleY = (partState["scaleY"] as? SequenceSampleValue.Number)?.value?.toFloat() ?: 1f
            sx *= baseScale * partScaleX
            sy *= baseScale * partScaleY

            (partState["rotation"] as? SequenceSampleValue.Number)?.value?.toFloat()?.let { rotZ = it + nodeTransform.rotationDeg }
            (partState["rotateX"] as? SequenceSampleValue.Number)?.value?.toFloat()?.let { rotX = it + nodeTransform.rotateXDeg }
            (partState["rotateY"] as? SequenceSampleValue.Number)?.value?.toFloat()?.let { rotY = it + nodeTransform.rotateYDeg }
        }

        alpha = finalAlpha.coerceIn(0f, 1f)
        translationX = txDp.dp.toPx()
        translationY = tyDp.dp.toPx()
        scaleX = sx
        scaleY = sy
        rotationZ = rotZ
        rotationX = rotX
        rotationY = rotY
        if (rotX != 0f || rotY != 0f) {
            cameraDistance = perspectiveCameraDistance(density)
        }
    }

    val revealModifier = if (controlsReveal || (staticReveal != null && staticReveal < 1f)) {
        Modifier.drawWithContent {
            val partReveal = if (controlsReveal) {
                (sequenceController!!.partState(partIndex)?.get("reveal") as? SequenceSampleValue.Number)
                    ?.value
                    ?.toFloat()
            } else {
                null
            }
            val reveal = (partReveal ?: staticReveal ?: 1f).coerceIn(0f, 1f)
            if (reveal >= 0.999f) {
                drawContent()
            } else if (reveal <= 0.001f) {
                // Fully masked: skip drawing content cleanly.
            } else {
                val rect: Rect = SequenceLayoutMath.computeRevealClipRect(
                    width = size.width,
                    height = size.height,
                    reveal = reveal,
                    revealFrom = revealFrom,
                    isRtl = isRtl,
                )
                clipRect(
                    left = rect.left,
                    top = rect.top,
                    right = rect.right,
                    bottom = rect.bottom,
                ) {
                    this@drawWithContent.drawContent()
                }
            }
        }
    } else {
        Modifier
    }

    val shimmerModifier = if (hasNonButtonShimmer) {
        Modifier.applyShimmerOverlay(
            enabled = true,
            shimmerMs = shimmerMs,
            active = !reduceMotion && isSessionActive && isInViewport,
            clipShape = clipShape,
            isRtl = isRtl,
        )
    } else {
        Modifier
    }

    val isEntranceGated = entranceState != null && !entranceState.isVisible
    val entranceGateModifier = if (isEntranceGated) {
        @OptIn(ExperimentalComposeUiApi::class)
        Modifier
            .focusProperties {
                canFocus = false
                onEnter = { cancelFocusChange() }
            }
            .clearAndSetSemantics {
                invisibleToUser()
            }
    } else {
        Modifier
    }

    this
        .then(entranceGateModifier)
        .then(visibilityModifier)
        .then(layerModifier)
        .then(revealModifier)
        .then(shimmerModifier)
}
