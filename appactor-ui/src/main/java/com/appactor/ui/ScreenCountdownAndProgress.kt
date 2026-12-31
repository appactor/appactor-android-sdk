package com.appactor.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.findRootCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.appactor.screens.FlowStateStore
import com.appactor.screens.NavigationAction
import com.appactor.screens.ScreenNode
import com.appactor.screens.SequenceSampleValue
import com.appactor.screens.jsonBool
import com.appactor.screens.jsonDouble
import com.appactor.screens.jsonInt
import com.appactor.screens.jsonObj
import com.appactor.screens.jsonString
import com.appactor.screens.partIndex
import com.appactor.screens.stableIdentity
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlin.math.max

internal data class CountdownAnchor(
    val targetSignature: String,
    val anchorElapsedMs: Long,
    val initialRemainingMs: Long,
    val firstFieldWidth: Int,
)


internal object CountdownMath {
    private val dhmsUnits = longArrayOf(86_400L, 3_600L, 60L, 1L)
    private val hmsUnits = longArrayOf(3_600L, 60L, 1L)
    private val msUnits = longArrayOf(60L, 1L)

    fun unitsFor(format: String): LongArray = when (format) {
        "dhms" -> dhmsUnits
        "ms" -> msUnits
        else -> hmsUnits
    }

    fun fieldsFor(format: String, totalSeconds: Long): List<Long> {
        var left = totalSeconds.coerceAtLeast(0L)
        val units = unitsFor(format)
        val out = ArrayList<Long>(units.size)
        for (unit in units) {
            val value = left / unit
            left -= value * unit
            out.add(value)
        }
        return out
    }

    fun remainingSecondsFromMs(remainingMs: Long): Long =
        if (remainingMs <= 0L) 0L else (remainingMs + 999L) / 1_000L

    fun firstFieldWidth(format: String, initialSeconds: Long): Int =
        max(2, fieldsFor(format, initialSeconds.coerceAtLeast(0L))[0].toString().length)

    fun formatDigits(
        format: String,
        remainingSeconds: Long,
        firstWidth: Int,
    ): String {
        val clampedWidth = max(2, firstWidth)
        return fieldsFor(format, remainingSeconds.coerceAtLeast(0L))
            .mapIndexed { index, value ->
                val width = if (index == 0) clampedWidth else 2
                value.toString().padStart(width, '0')
            }
            .joinToString(":")
    }

    fun targetSignature(untilSeconds: Double?, durationMs: Long?): String = when {
        durationMs != null -> "dur:$durationMs"
        untilSeconds != null && untilSeconds.isFinite() -> "until:${kotlin.math.round(untilSeconds * 1_000.0).toLong()}"
        else -> "none"
    }

    fun nextTickDelayMs(remainingMs: Long): Long =
        if (remainingMs <= 0L) 0L else ((remainingMs - 1L) % 1_000L) + 1L
}

internal object ProgressBarMath {
    fun resolveBounds(props: Map<String, JsonElement>): Pair<Double, Double> {
        val rawMin = props["min"].jsonDouble() ?: 0.0
        val rawMax = props["max"].jsonDouble() ?: 1.0
        return if (!rawMin.isFinite() || !rawMax.isFinite() || rawMax <= rawMin) {
            0.0 to 1.0
        } else {
            rawMin to rawMax
        }
    }

    fun resolveRawValue(
        props: Map<String, JsonElement>,
        stateStore: FlowStateStore,
    ): Double {
        val stateVar = props["stateVar"].jsonString()?.takeIf { it.isNotEmpty() }
        if (stateVar != null) {
            readNumericState(stateVar, stateStore)?.let { return it }
        }
        val valueElem = props["value"] ?: return 0.0
        val numeric = valueElem.jsonDouble()
        if (numeric != null) return numeric

        val primitive = valueElem as? JsonPrimitive ?: return 0.0
        if (!primitive.isString) return 0.0
        val trimmed = primitive.contentOrNull?.trim().orEmpty()
        if (trimmed.isEmpty()) return 0.0

        val expr = if (trimmed.startsWith("{") && trimmed.endsWith("}")) {
            trimmed.substring(1, trimmed.length - 1).trim()
        } else {
            return trimmed.toDoubleOrNull()?.takeIf { it.isFinite() } ?: 0.0
        }

        val slashIndex = expr.indexOf('/')
        if (slashIndex > 0 && expr.indexOf('/', slashIndex + 1) < 0) {
            val left = resolveOperand(expr.substring(0, slashIndex).trim(), stateStore) ?: return 0.0
            val right = resolveOperand(expr.substring(slashIndex + 1).trim(), stateStore) ?: return 0.0
            if (right == 0.0) return 0.0
            val quotient = left / right
            return if (quotient.isFinite()) quotient else 0.0
        }
        return resolveOperand(expr, stateStore) ?: 0.0
    }

    fun clampFraction(rawValue: Double, min: Double, max: Double): Float {
        if (!rawValue.isFinite() || !min.isFinite() || !max.isFinite() || max <= min) return 0f
        return ((rawValue - min) / (max - min)).coerceIn(0.0, 1.0).toFloat()
    }

    fun clampValue(rawValue: Double, min: Double, max: Double): Float {
        if (!min.isFinite() || !max.isFinite() || max <= min) return 0f
        if (!rawValue.isFinite()) return min.toFloat()
        return rawValue.coerceIn(min, max).toFloat()
    }

    private fun resolveOperand(token: String, stateStore: FlowStateStore): Double? {
        if (token.isEmpty()) return null
        token.toDoubleOrNull()?.takeIf { it.isFinite() }?.let { return it }
        val varName = token.removePrefix("state.").trim()
        if (varName.isEmpty()) return null
        return readNumericState(varName, stateStore)
    }

    private fun readNumericState(name: String, stateStore: FlowStateStore): Double? {
        val fromVar = (stateStore.getVar(name) as? Number)?.toDouble()
        if (fromVar != null && fromVar.isFinite()) return fromVar
        val fromAnswer = stateStore.getNumberAnswer(name)
        if (fromAnswer != null && fromAnswer.isFinite()) return fromAnswer
        return null
    }
}

@Composable
internal fun RenderCountdown(
    node: ScreenNode,
    context: NodeRenderContext,
    extra: Modifier,
) {
    val props = node.properties
    val session = context.session
    val countdownKey = node.stableIdentity(context.screenId, context.path)
    val format = props["format"].jsonString() ?: "hms"
    val untilSeconds = props["until"].jsonDouble()
    val durationMs = props["durationMs"].jsonDouble()?.toLong()
        ?: props["duration"].jsonDouble()?.let { (it * 1_000.0).toLong() }
    val targetSignature = CountdownMath.targetSignature(untilSeconds, durationMs)

    val anchor = if (session != null) {
        remember(session, countdownKey, targetSignature, format) {
            session.countdownAnchorFor(
                countdownKey = countdownKey,
                targetSignature = targetSignature,
                format = format,
                untilSeconds = untilSeconds,
                durationMs = durationMs,
            )
        }
    } else {
        remember(countdownKey, targetSignature, format) {
            val initialMs = when {
                durationMs != null -> durationMs.coerceAtLeast(0L)
                untilSeconds != null && untilSeconds.isFinite() -> {
                    ((untilSeconds * 1_000.0) - System.currentTimeMillis().toDouble())
                        .coerceAtLeast(0.0)
                        .toLong()
                }
                else -> 0L
            }
            val initialSec = CountdownMath.remainingSecondsFromMs(initialMs)
            CountdownAnchor(
                targetSignature = targetSignature,
                anchorElapsedMs = ScreenPresentationSession.safeElapsedRealtimeMs(),
                initialRemainingMs = initialMs,
                firstFieldWidth = CountdownMath.firstFieldWidth(format, initialSec),
            )
        }
    }

    fun readRemainingMs(): Long = if (session != null) {
        session.remainingCountdownMs(anchor)
    } else {
        val elapsed = (ScreenPresentationSession.safeElapsedRealtimeMs() - anchor.anchorElapsedMs).coerceAtLeast(0L)
        (anchor.initialRemainingMs - elapsed).coerceAtLeast(0L)
    }

    var remainingMs by remember(anchor) { mutableLongStateOf(readRemainingMs()) }
    var localFired by remember(anchor) { mutableStateOf(false) }
    val parentActive = context.isScreenActive && LocalContentActive.current
    val sessionActive = if (session != null) {
        !session.isDismissed && session.isVisible && !session.isBackgrounded && !session.isCovered
    } else {
        true
    }
    val isActive = parentActive && sessionActive
    // Read Compose state unconditionally so ticking updates always trigger recomposition when active.
    val tickedRemainingMs = remainingMs
    val effectiveRemainingMs = if (isActive) readRemainingMs() else tickedRemainingMs
    val ended = effectiveRemainingMs <= 0L

    val completionAction = props["onComplete"].jsonObj()
        ?: props["onEnded"].jsonObj()
        ?: props["onFinish"].jsonObj()

    suspend fun fireCompletionIfNeeded() {
        val shouldFire = if (session != null) {
            session.markCountdownCompletedOnce(countdownKey)
        } else if (!localFired) {
            localFired = true
            true
        } else {
            false
        }
        if (!shouldFire || completionAction == null) return
        val actionType = completionAction["type"].jsonString()
        when (actionType) {
            "nextPage", "previousPage" -> {
                val target = completionAction["carousel"].jsonString()
                    ?: completionAction["target"].jsonString()
                session?.handleCarouselAction(actionType, target)
            }
            "navigate", "openSheet", "dismissSheet", "back", "close" -> {
                session?.applyNavigationAction(
                    NavigationAction(
                        type = actionType,
                        screen = completionAction["screen"].jsonString(),
                        flow = completionAction["flow"].jsonString(),
                        stack = completionAction["stack"].jsonString(),
                    ),
                    bypassGates = true,
                )
            }
            else -> context.actionRouter?.dispatch(completionAction, countdownKey)
        }
    }

    LaunchedEffect(
        anchor,
        parentActive,
        session?.isDismissed,
        session?.isVisible,
        session?.isBackgrounded,
        session?.isCovered,
    ) {
        fun currentlyActive(): Boolean = parentActive && (
            session == null ||
                (!session.isDismissed && session.isVisible && !session.isBackgrounded && !session.isCovered)
            )
        if (!currentlyActive()) return@LaunchedEffect
        var current = readRemainingMs()
        remainingMs = current
        while (current > 0L) {
            delay(CountdownMath.nextTickDelayMs(current))
            if (!currentlyActive()) return@LaunchedEffect
            current = readRemainingMs()
            remainingMs = current
        }
        if (currentlyActive()) {
            fireCompletionIfNeeded()
        }
    }

    val effectiveNode = if (ended) {
        ScreenInputMath.mergeStatePatch(node, props["ended"].jsonObj())
    } else {
        node
    }
    val visualProps = effectiveNode.properties
    val digits = CountdownMath.formatDigits(
        format = format,
        remainingSeconds = CountdownMath.remainingSecondsFromMs(effectiveRemainingMs),
        firstWidth = anchor.firstFieldWidth,
    )
    val fontSize = visualProps["fontSize"].jsonDouble()?.toFloat()?.coerceAtLeast(1f) ?: 17f
    val fontWeight = FontWeight((visualProps["fontWeight"].jsonInt() ?: 400).coerceIn(100, 900))
    val fontFamily = resolveFontFamily(visualProps["fontFamily"].jsonString(), null)
    val color = SurfaceParser.resolveColor(visualProps["color"], context.isDark)
        ?: if (context.isDark) Color.White else Color.Black
    val padding = SurfaceParser.padding(visualProps["padding"]).toPaddingValues()
    val a11yLabel = props["accessibilityLabel"].jsonString()?.takeIf { it.isNotBlank() }
    val align = when (visualProps["align"].jsonString()) {
        "center" -> Alignment.Center
        "trailing", "end" -> Alignment.CenterEnd
        else -> Alignment.CenterStart
    }

    // No liveRegion so TalkBack never announces every second tick; digits remain LTR in RTL screens.
    Box(
        modifier = extra
            .applyParentPlacement(effectiveNode, context)
            .applyNodeFrame(effectiveNode)
            .padding(padding)
            .semantics {
                if (a11yLabel != null) contentDescription = a11yLabel
            },
        contentAlignment = align,
    ) {
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
            Text(
                text = digits,
                style = TextStyle(
                    color = color,
                    fontSize = fontSize.sp,
                    fontWeight = fontWeight,
                    fontFamily = fontFamily,
                    fontFeatureSettings = "tnum",
                ),
                maxLines = 1,
            )
        }
    }
}

@Composable
internal fun RenderProgressBar(
    node: ScreenNode,
    context: NodeRenderContext,
    extra: Modifier,
    decorative: Boolean = false,
) {
    // Observe stateRevision so stateVar/expression bindings stay reactive.
    context.session?.stateRevision

    val props = node.properties
    val insideSequence = LocalInsideSequence.current
    val seqController = LocalSequenceFrameState.current
    val partIdx = node.partIndex
    val sequenceControlsProgress = seqController != null && partIdx != null && seqController.controlsProperty(partIdx, "progress")
    val isDecorative = decorative || insideSequence || props["decorative"].jsonBool() == true
    val variant = props["variant"].jsonString() ?: "linear"
    val indeterminate = props["indeterminate"].jsonBool() == true
    val (minVal, maxVal) = ProgressBarMath.resolveBounds(props)
    val rawVal = if (indeterminate) minVal else ProgressBarMath.resolveRawValue(props, context.stateStore)
    val staticFraction = if (indeterminate) 0f else ProgressBarMath.clampFraction(rawVal, minVal, maxVal)
    val clampedVal = if (indeterminate) minVal.toFloat() else ProgressBarMath.clampValue(rawVal, minVal, maxVal)
    val fractionProvider: () -> Float = if (sequenceControlsProgress) {
        {
            ((seqController!!.partState(partIdx)?.get("progress") as? SequenceSampleValue.Number)?.value)
                ?.coerceIn(0.0, 1.0)
                ?.toFloat()
                ?: staticFraction
        }
    } else {
        { staticFraction }
    }

    val fillColor = SurfaceParser.resolveColor(props["fillColor"], context.isDark)
        ?: if (context.isDark) Color(0xFF0A84FF) else Color(0xFF007AFF)
    val trackColor = SurfaceParser.resolveColor(props["trackColor"], context.isDark)
        ?: if (context.isDark) Color(0xFF2C2C2E) else Color(0xFFE5E5EA)
    val a11yLabel = props["accessibilityLabel"].jsonString()?.takeIf { it.isNotBlank() }
    val reduceMotion = rememberEffectiveReduceMotion(context.reduceMotionOverride)
    val isSessionActive = rememberIsSessionActive(context)
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val progressKey = node.stableIdentity(context.screenId, context.path)
    var isInViewport by remember(progressKey) { mutableStateOf(false) }
    val animateIndeterminate = indeterminate && !reduceMotion && isSessionActive && isInViewport

    // Drive indeterminate sweep on the frame clock and read floatValue only in Canvas draw scope.
    val indeterminatePhaseState = remember(progressKey) { mutableFloatStateOf(0.25f) }
    LaunchedEffect(animateIndeterminate, progressKey) {
        if (!animateIndeterminate) {
            indeterminatePhaseState.floatValue = 0.25f
            return@LaunchedEffect
        }
        var lastFrameNanos = 0L
        var elapsedMs = 0f
        val durationMs = 1200f
        while (true) {
            withFrameNanos { frameNanos ->
                if (lastFrameNanos != 0L) {
                    val deltaMs = ((frameNanos - lastFrameNanos) / 1_000_000f).coerceIn(0f, 100f)
                    elapsedMs = (elapsedMs + deltaMs) % durationMs
                    indeterminatePhaseState.floatValue = (elapsedMs / durationMs).coerceIn(0f, 1f)
                }
                lastFrameNanos = frameNanos
            }
        }
    }

    val indeterminateViewportModifier = if (indeterminate) {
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

    val skipOffset = seqController.controlsTranslation(node)

    val semanticsModifier = if (isDecorative) {
        Modifier.clearAndSetSemantics {}
    } else {
        Modifier.semantics {
            if (a11yLabel != null) contentDescription = a11yLabel
            progressBarRangeInfo = if (indeterminate) {
                ProgressBarRangeInfo.Indeterminate
            } else {
                ProgressBarRangeInfo(
                    current = clampedVal,
                    range = minVal.toFloat()..maxVal.toFloat(),
                )
            }
        }
    }

    if (variant == "ring") {
        val sizeDp = props["size"].jsonDouble()?.toFloat()?.coerceAtLeast(8f) ?: 32f
        val strokeDp = props["strokeWidth"].jsonDouble()?.toFloat()?.coerceIn(1f, sizeDp / 2.1f) ?: 4f
        Canvas(
            modifier = extra
                .applyParentPlacement(node, context)
                .applyNodeFrame(node, skipOffset = skipOffset)
                .size(sizeDp.dp)
                .then(indeterminateViewportModifier)
                .then(semanticsModifier),
        ) {
            val strokePx = strokeDp.dp.toPx()
            val inset = strokePx / 2f
            val arcSize = Size(size.width - strokePx, size.height - strokePx)
            drawArc(
                color = trackColor,
                startAngle = 0f,
                sweepAngle = 360f,
                useCenter = false,
                topLeft = Offset(inset, inset),
                size = arcSize,
                style = Stroke(width = strokePx),
            )
            if (indeterminate) {
                val indeterminatePhase = indeterminatePhaseState.floatValue
                val startAngle = -90f + indeterminatePhase * 360f
                val sweep = if (isRtl) -90f else 90f
                drawArc(
                    color = fillColor,
                    startAngle = startAngle,
                    sweepAngle = sweep,
                    useCenter = false,
                    topLeft = Offset(inset, inset),
                    size = arcSize,
                    style = Stroke(width = strokePx, cap = StrokeCap.Round),
                )
            } else {
                val fraction = fractionProvider()
                if (fraction > 0f) {
                    val sweep = if (isRtl) -360f * fraction else 360f * fraction
                    drawArc(
                        color = fillColor,
                        startAngle = -90f,
                        sweepAngle = sweep,
                        useCenter = false,
                        topLeft = Offset(inset, inset),
                        size = arcSize,
                        style = Stroke(width = strokePx, cap = StrokeCap.Round),
                    )
                }
            }
        }
    } else {
        val heightDp = props["height"].jsonDouble()?.toFloat()?.coerceAtLeast(1f) ?: 4f
        val cornerDp = props["cornerRadius"].jsonDouble()?.toFloat()?.coerceAtLeast(0f) ?: (heightDp / 2f)
        Canvas(
            modifier = extra
                .applyParentPlacement(node, context)
                .applyNodeFrame(node, skipOffset = skipOffset)
                .fillMaxWidth()
                .height(heightDp.dp)
                .then(indeterminateViewportModifier)
                .then(semanticsModifier),
        ) {
            val radiusPx = cornerDp.dp.toPx().coerceAtMost(size.height / 2f)
            val corner = CornerRadius(radiusPx, radiusPx)
            drawRoundRect(
                color = trackColor,
                topLeft = Offset.Zero,
                size = size,
                cornerRadius = corner,
            )
            if (indeterminate) {
                val indeterminatePhase = indeterminatePhaseState.floatValue
                val barW = size.width * 0.25f
                val travel = (size.width - barW).coerceAtLeast(0f)
                val logicalStart = travel * indeterminatePhase
                val startX = if (isRtl) size.width - logicalStart - barW else logicalStart
                drawRoundRect(
                    color = fillColor,
                    topLeft = Offset(startX, 0f),
                    size = Size(barW, size.height),
                    cornerRadius = corner,
                )
            } else {
                val fraction = fractionProvider()
                if (fraction > 0f) {
                    val fillW = (size.width * fraction).coerceIn(0f, size.width)
                    val startX = if (isRtl) size.width - fillW else 0f
                    drawRoundRect(
                        color = fillColor,
                        topLeft = Offset(startX, 0f),
                        size = Size(fillW, size.height),
                        cornerRadius = corner,
                    )
                }
            }
        }
    }
}
