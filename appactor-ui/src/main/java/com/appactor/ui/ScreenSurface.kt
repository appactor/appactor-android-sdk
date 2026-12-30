package com.appactor.ui

import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.SweepGradient
import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.LinearGradientShader
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.RadialGradientShader
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.asComposePath
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.appactor.screens.ScreenNode
import com.appactor.screens.adaptiveColorHex
import com.appactor.screens.jsonArr
import com.appactor.screens.jsonBool
import com.appactor.screens.jsonDouble
import com.appactor.screens.jsonObj
import com.appactor.screens.jsonString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

internal data class SurfacePadding(
    val top: Float = 0f,
    val leading: Float = 0f,
    val trailing: Float = 0f,
    val bottom: Float = 0f,
) {
    fun toPaddingValues(): PaddingValues = PaddingValues(
        start = leading.dp,
        top = top.dp,
        end = trailing.dp,
        bottom = bottom.dp,
    )
}

internal data class ScreenSafeAreaInsets(
    val top: Dp = 0.dp,
    val bottom: Dp = 0.dp,
) {
    companion object {
        val Zero = ScreenSafeAreaInsets()
    }
}

internal val LocalScreenSafeAreaInsets = compositionLocalOf { ScreenSafeAreaInsets.Zero }

/**
 * Tracks whether `RenderNode` already applied the node's static physical offset outside
 * `applyNodeMotion`, so `applyNodeFrame` does not double-apply it.
 */
internal val LocalStaticOffsetApplied = compositionLocalOf { false }

/**
 * True inscribed circle centered inside non-square bounds (`diameter = min(width, height)`),
 * matching iOS/CSS circle clipping instead of Compose's capsule-shaped `CircleShape`.
 */
internal object InscribedCircleShape : Shape {
    override fun createOutline(
        size: Size,
        layoutDirection: LayoutDirection,
        density: Density,
    ): Outline {
        val diameter = min(size.width, size.height).coerceAtLeast(0f)
        val left = (size.width - diameter) / 2f
        val top = (size.height - diameter) / 2f
        val path = androidx.compose.ui.graphics.Path().apply {
            addOval(Rect(left, top, left + diameter, top + diameter))
        }
        return Outline.Generic(path)
    }
}

internal data class SurfaceCornerRadii(
    val topLeading: Float = 0f,
    val topTrailing: Float = 0f,
    val bottomLeading: Float = 0f,
    val bottomTrailing: Float = 0f,
) {
    val isZero: Boolean
        get() = topLeading <= 0f && topTrailing <= 0f && bottomLeading <= 0f && bottomTrailing <= 0f

    fun toShape(): Shape = if (isZero) {
        RectangleShape
    } else {
        RoundedCornerShape(
            topStart = topLeading.dp,
            topEnd = topTrailing.dp,
            bottomEnd = bottomTrailing.dp,
            bottomStart = bottomLeading.dp,
        )
    }
}

internal data class SurfaceShadow(
    val color: Color,
    val radiusDp: Float,
    val offsetXDp: Float,
    val offsetYDp: Float,
)

internal enum class SurfaceBlurStyle(val radiusDp: Float, val lightTintAlpha: Float, val darkTintAlpha: Float) {
    NONE(0f, 0f, 0f),
    ULTRA_THIN(6f, 0.42f, 0.32f),
    THIN(10f, 0.55f, 0.45f),
    REGULAR(20f, 0.72f, 0.62f),
    THICK(32f, 0.86f, 0.78f),
    ULTRA_THICK(42f, 0.93f, 0.88f),
}

internal data class SurfaceBorder(
    val widthDp: Float,
    val color: Color,
)

internal object SurfaceParser {
    /**
     * Parses `#RRGGBB` or `#RRGGBBAA` (alpha last).
     */
    fun parseHexColor(raw: String?): Color? {
        val hex = raw?.trim()?.removePrefix("#") ?: return null
        return when (hex.length) {
            6 -> {
                val rgb = hex.toLongOrNull(16) ?: return null
                Color(
                    red = ((rgb shr 16) and 0xFF).toInt(),
                    green = ((rgb shr 8) and 0xFF).toInt(),
                    blue = (rgb and 0xFF).toInt(),
                    alpha = 0xFF,
                )
            }
            8 -> {
                val rgba = hex.toLongOrNull(16) ?: return null
                Color(
                    red = ((rgba shr 24) and 0xFF).toInt(),
                    green = ((rgba shr 16) and 0xFF).toInt(),
                    blue = ((rgba shr 8) and 0xFF).toInt(),
                    alpha = (rgba and 0xFF).toInt(),
                )
            }
            else -> null
        }
    }

    fun resolveColor(element: JsonElement?, isDark: Boolean): Color? =
        parseHexColor(element.adaptiveColorHex(isDark))

    fun padding(element: JsonElement?): SurfacePadding {
        val scalar = element.jsonDouble()
        if (scalar != null) {
            val v = scalar.toFloat().coerceAtLeast(0f)
            return SurfacePadding(v, v, v, v)
        }
        val obj = element.jsonObj() ?: return SurfacePadding()
        return SurfacePadding(
            top = obj["top"].jsonDouble()?.toFloat()?.coerceAtLeast(0f) ?: 0f,
            leading = obj["leading"].jsonDouble()?.toFloat()?.coerceAtLeast(0f) ?: 0f,
            trailing = obj["trailing"].jsonDouble()?.toFloat()?.coerceAtLeast(0f) ?: 0f,
            bottom = obj["bottom"].jsonDouble()?.toFloat()?.coerceAtLeast(0f) ?: 0f,
        )
    }

    fun paddingWithSafeArea(
        props: Map<String, JsonElement>,
        availableSafeArea: ScreenSafeAreaInsets,
    ): PaddingValues {
        val base = padding(props["padding"])
        val safeArea = props["safeArea"].jsonObj()
        val extraTop = if (safeArea?.get("top").jsonBool() == true) availableSafeArea.top else 0.dp
        val extraBottom = if (safeArea?.get("bottom").jsonBool() == true) availableSafeArea.bottom else 0.dp
        return PaddingValues(
            start = base.leading.dp,
            top = base.top.dp + extraTop,
            end = base.trailing.dp,
            bottom = base.bottom.dp + extraBottom,
        )
    }

    fun remainingSafeArea(
        props: Map<String, JsonElement>,
        availableSafeArea: ScreenSafeAreaInsets,
    ): ScreenSafeAreaInsets {
        val safeArea = props["safeArea"].jsonObj() ?: return availableSafeArea
        val consumesTop = safeArea["top"].jsonBool() == true
        val consumesBottom = safeArea["bottom"].jsonBool() == true
        if (!consumesTop && !consumesBottom) return availableSafeArea
        return ScreenSafeAreaInsets(
            top = if (consumesTop) 0.dp else availableSafeArea.top,
            bottom = if (consumesBottom) 0.dp else availableSafeArea.bottom,
        )
    }

    fun cornerRadii(element: JsonElement?): SurfaceCornerRadii {
        val scalar = element.jsonDouble()
        if (scalar != null) {
            val v = scalar.toFloat().coerceAtLeast(0f)
            return SurfaceCornerRadii(v, v, v, v)
        }
        val obj = element.jsonObj() ?: return SurfaceCornerRadii()
        return SurfaceCornerRadii(
            topLeading = obj["topLeading"].jsonDouble()?.toFloat()?.coerceAtLeast(0f) ?: 0f,
            topTrailing = obj["topTrailing"].jsonDouble()?.toFloat()?.coerceAtLeast(0f) ?: 0f,
            bottomLeading = obj["bottomLeading"].jsonDouble()?.toFloat()?.coerceAtLeast(0f) ?: 0f,
            bottomTrailing = obj["bottomTrailing"].jsonDouble()?.toFloat()?.coerceAtLeast(0f) ?: 0f,
        )
    }

    fun shape(clipShape: String?, radii: SurfaceCornerRadii): Shape = when (clipShape) {
        "circle" -> InscribedCircleShape
        "capsule" -> RoundedCornerShape(percent = 50)
        else -> radii.toShape()
    }

    fun border(element: JsonElement?, isDark: Boolean): SurfaceBorder? {
        val obj = element.jsonObj() ?: return null
        val width = obj["width"].jsonDouble()?.toFloat() ?: return null
        val color = resolveColor(obj["color"], isDark) ?: return null
        if (width <= 0f) return null
        return SurfaceBorder(widthDp = width, color = color)
    }

    fun shadow(element: JsonElement?, isDark: Boolean): SurfaceShadow? {
        val obj = element.jsonObj() ?: return null
        val color = resolveColor(obj["color"], isDark) ?: return null
        val radius = obj["radius"].jsonDouble()?.toFloat()?.coerceAtLeast(0f) ?: 0f
        val offsetObj = obj["offset"].jsonObj()
        return SurfaceShadow(
            color = color,
            radiusDp = radius,
            offsetXDp = offsetObj?.get("x").jsonDouble()?.toFloat() ?: 0f,
            offsetYDp = offsetObj?.get("y").jsonDouble()?.toFloat() ?: 0f,
        )
    }

    fun blurStyle(raw: String?): SurfaceBlurStyle = when (raw) {
        "ultraThin" -> SurfaceBlurStyle.ULTRA_THIN
        "thin" -> SurfaceBlurStyle.THIN
        "regular" -> SurfaceBlurStyle.REGULAR
        "thick" -> SurfaceBlurStyle.THICK
        "ultraThick" -> SurfaceBlurStyle.ULTRA_THICK
        else -> SurfaceBlurStyle.NONE
    }

    fun resolveBackgroundBrush(
        backgroundElement: JsonElement?,
        isDark: Boolean,
    ): Pair<Color?, Brush?> {
        val obj = backgroundElement.jsonObj() ?: return null to null
        val color = resolveColor(obj["color"], isDark)
        val gradient = obj["gradient"].jsonObj()?.let { resolveGradientBrush(it, isDark) }
        return color to gradient
    }

    fun resolveGradientBrush(gradientObj: JsonObject, isDark: Boolean): Brush? {
        val colors = (gradientObj["colors"].jsonArr() ?: return null)
            .mapNotNull { resolveColor(it, isDark) }
        if (colors.isEmpty()) return null
        val fallback = resolveColor(gradientObj["fallbackColor"], isDark) ?: colors.first()
        if (colors.size < 2) {
            return SolidBrushFallback(fallback)
        }
        val locations = parseLocations(gradientObj["locations"].jsonArr(), colors.size)
        val type = gradientObj["type"].jsonString() ?: "LinearGradient"

        return when (type) {
            "RadialGradient" -> {
                val center = parsePoint(gradientObj["center"]) ?: Offset(0.5f, 0.5f)
                NormalizedRadialGradientBrush(colors, locations, center)
            }
            "ConicGradient" -> {
                val center = parsePoint(gradientObj["center"]) ?: Offset(0.5f, 0.5f)
                val angle = gradientObj["angle"].jsonDouble()?.toFloat() ?: 0f
                NormalizedConicGradientBrush(colors, locations, center, angle)
            }
            else -> {
                val startObj = parsePoint(gradientObj["start"])
                val endObj = parsePoint(gradientObj["end"])
                val (start, end) = if (startObj != null && endObj != null) {
                    startObj to endObj
                } else {
                    when (gradientObj["direction"].jsonString()) {
                        "horizontal" -> Offset(0f, 0.5f) to Offset(1f, 0.5f)
                        "diagonal" -> Offset(0f, 0f) to Offset(1f, 1f)
                        else -> Offset(0.5f, 0f) to Offset(0.5f, 1f)
                    }
                }
                NormalizedLinearGradientBrush(colors, locations, start, end)
            }
        }
    }

    fun alignment(raw: String?, fallback: Alignment = Alignment.TopStart): Alignment = when (raw) {
        "topLeading" -> Alignment.TopStart
        "top", "topCenter" -> Alignment.TopCenter
        "topTrailing" -> Alignment.TopEnd
        "leading", "centerStart" -> Alignment.CenterStart
        "center" -> Alignment.Center
        "trailing", "centerEnd" -> Alignment.CenterEnd
        "bottomLeading" -> Alignment.BottomStart
        "bottom", "bottomCenter" -> Alignment.BottomCenter
        "bottomTrailing" -> Alignment.BottomEnd
        else -> fallback
    }

    fun parsePoint(element: JsonElement?): Offset? {
        val obj = element.jsonObj() ?: return null
        val x = obj["x"].jsonDouble()?.toFloat() ?: return null
        val y = obj["y"].jsonDouble()?.toFloat() ?: return null
        return Offset(x, y)
    }

    private fun parseLocations(arr: JsonArray?, expectedSize: Int): List<Float>? {
        if (arr == null || arr.size != expectedSize) return null
        val values = arr.mapNotNull { it.jsonDouble()?.toFloat()?.coerceIn(0f, 1f) }
        return if (values.size == expectedSize) values else null
    }
}

private fun SolidBrushFallback(color: Color): Brush =
    Brush.linearGradient(colors = listOf(color, color))

private class NormalizedLinearGradientBrush(
    private val colors: List<Color>,
    private val locations: List<Float>?,
    private val start: Offset,
    private val end: Offset,
) : ShaderBrush() {
    override fun createShader(size: Size): Shader = LinearGradientShader(
        from = Offset(start.x * size.width, start.y * size.height),
        to = Offset(end.x * size.width, end.y * size.height),
        colors = colors,
        colorStops = locations,
    )
}

internal fun computeRadialFarthestCornerRadius(
    width: Float,
    height: Float,
    center: Offset,
): Float {
    val cx = center.x * width
    val cy = center.y * height
    val dx = max(abs(cx), abs(width - cx))
    val dy = max(abs(cy), abs(height - cy))
    return hypot(dx, dy).coerceAtLeast(1f)
}

private class NormalizedRadialGradientBrush(
    private val colors: List<Color>,
    private val locations: List<Float>?,
    private val center: Offset,
) : ShaderBrush() {
    override fun createShader(size: Size): Shader {
        val cx = center.x * size.width
        val cy = center.y * size.height
        val radius = computeRadialFarthestCornerRadius(size.width, size.height, center)
        return RadialGradientShader(
            center = Offset(cx, cy),
            radius = radius,
            colors = colors,
            colorStops = locations,
        )
    }
}

private class NormalizedConicGradientBrush(
    private val colors: List<Color>,
    private val locations: List<Float>?,
    private val center: Offset,
    private val angleDegrees: Float,
) : ShaderBrush() {
    override fun createShader(size: Size): Shader {
        val cx = center.x * size.width
        val cy = center.y * size.height
        val intColors = IntArray(colors.size) { colors[it].toArgb() }
        val positions = locations?.toFloatArray()
        val sweep = SweepGradient(cx, cy, intColors, positions)
        // CSS conic-gradient 0deg starts at 12 o'clock clockwise; Android SweepGradient starts at 3 o'clock.
        val rotation = angleDegrees - 90f
        if (rotation != 0f) {
            val matrix = Matrix().apply { setRotate(rotation, cx, cy) }
            sweep.setLocalMatrix(matrix)
        }
        return sweep
    }
}

internal fun hasNonZeroStaticOffset(node: ScreenNode): Boolean {
    val offsetObj = node.properties["offset"].jsonObj() ?: return false
    val offsetX = offsetObj["x"].jsonDouble()?.toFloat() ?: 0f
    val offsetY = offsetObj["y"].jsonDouble()?.toFloat() ?: 0f
    return offsetX != 0f || offsetY != 0f
}

/**
 * Applies physical (unmirrored in RTL) static node offset outside `applyNodeMotion`.
 */
internal fun Modifier.applyNodeStaticOffset(node: ScreenNode): Modifier {
    val offsetObj = node.properties["offset"].jsonObj() ?: return this
    val offsetX = offsetObj["x"].jsonDouble()?.toFloat() ?: 0f
    val offsetY = offsetObj["y"].jsonDouble()?.toFloat() ?: 0f
    if (offsetX == 0f && offsetY == 0f) return this
    return this.absoluteOffset(x = offsetX.dp, y = offsetY.dp)
}

/**
 * Resolves inner child constraints so explicit `maxWidth`/`maxHeight`/`width`/`height`
 * are honored even when a parent passes tight minimum constraints (e.g. stretched Column/Row/Grid).
 */
internal fun computeConstrainedBounds(
    constraints: Constraints,
    minWidthPx: Int?,
    maxWidthPx: Int?,
    exactWidthPx: Int?,
    minHeightPx: Int?,
    maxHeightPx: Int?,
    exactHeightPx: Int?,
): Constraints {
    var cMinW = constraints.minWidth
    var cMaxW = constraints.maxWidth
    if (maxWidthPx != null) {
        val safeMaxW = maxWidthPx.coerceAtLeast(0)
        val upper = if (constraints.hasBoundedWidth) min(constraints.maxWidth, safeMaxW) else safeMaxW
        cMinW = min(cMinW, upper)
        cMaxW = min(cMaxW, upper)
    }
    if (minWidthPx != null) {
        val lower = minWidthPx.coerceAtLeast(0).coerceAtMost(cMaxW)
        cMinW = max(cMinW, lower)
    }
    if (exactWidthPx != null && exactWidthPx > 0) {
        val lower = if (minWidthPx != null) min(minWidthPx.coerceAtLeast(0), cMaxW) else 0
        val clamped = exactWidthPx.coerceIn(lower, cMaxW)
        cMinW = clamped
        cMaxW = clamped
    }

    var cMinH = constraints.minHeight
    var cMaxH = constraints.maxHeight
    if (maxHeightPx != null) {
        val safeMaxH = maxHeightPx.coerceAtLeast(0)
        val upper = if (constraints.hasBoundedHeight) min(constraints.maxHeight, safeMaxH) else safeMaxH
        cMinH = min(cMinH, upper)
        cMaxH = min(cMaxH, upper)
    }
    if (minHeightPx != null) {
        val lower = minHeightPx.coerceAtLeast(0).coerceAtMost(cMaxH)
        cMinH = max(cMinH, lower)
    }
    if (exactHeightPx != null && exactHeightPx > 0) {
        val lower = if (minHeightPx != null) min(minHeightPx.coerceAtLeast(0), cMaxH) else 0
        val clamped = exactHeightPx.coerceIn(lower, cMaxH)
        cMinH = clamped
        cMaxH = clamped
    }

    return Constraints(
        minWidth = cMinW,
        maxWidth = cMaxW.coerceAtLeast(cMinW),
        minHeight = cMinH,
        maxHeight = cMaxH.coerceAtLeast(cMinH),
    )
}

/**
 * Applies box layout constraints (`offset`, `width`/`height`, `minWidth`/`maxWidth`,
 * `aspectRatio`, `fillsWidth`, `fillsHeight`) derived from a resolved DSL node.
 */
@Composable
internal fun Modifier.applyNodeFrame(
    node: ScreenNode,
    skipOffset: Boolean = false,
): Modifier {
    var m = this
    val props = node.properties

    if (!skipOffset && !LocalStaticOffsetApplied.current) {
        m = m.applyNodeStaticOffset(node)
    }

    val width = props["width"].jsonDouble()?.toFloat()
    val height = props["height"].jsonDouble()?.toFloat()
    val minWidth = props["minWidth"].jsonDouble()?.toFloat()
    val maxWidth = props["maxWidth"].jsonDouble()?.toFloat()
    val minHeight = props["minHeight"].jsonDouble()?.toFloat()
    val maxHeight = props["maxHeight"].jsonDouble()?.toFloat()
    val aspectRatio = props["aspectRatio"].jsonDouble()?.toFloat()
    val fillsWidth = props["fillsWidth"].jsonBool() == true
    val fillsHeight = props["fillsHeight"].jsonBool() == true

    val hasExplicitCapOrSize = maxWidth != null ||
        maxHeight != null ||
        (width != null && width > 0f) ||
        (height != null && height > 0f)

    if (hasExplicitCapOrSize) {
        m = m.layout { measurable, constraints ->
            val innerConstraints = computeConstrainedBounds(
                constraints = constraints,
                minWidthPx = minWidth?.dp?.roundToPx(),
                maxWidthPx = maxWidth?.dp?.roundToPx(),
                exactWidthPx = width?.takeIf { it > 0f }?.dp?.roundToPx(),
                minHeightPx = minHeight?.dp?.roundToPx(),
                maxHeightPx = maxHeight?.dp?.roundToPx(),
                exactHeightPx = height?.takeIf { it > 0f }?.dp?.roundToPx(),
            )
            val placeable = measurable.measure(innerConstraints)
            val constrainedW = placeable.width.coerceIn(innerConstraints.minWidth, innerConstraints.maxWidth)
            val constrainedH = placeable.height.coerceIn(innerConstraints.minHeight, innerConstraints.maxHeight)
            val outerW = constrainedW.coerceIn(constraints.minWidth, constraints.maxWidth)
            val outerH = constrainedH.coerceIn(constraints.minHeight, constraints.maxHeight)
            layout(outerW, outerH) {
                placeable.place(
                    x = (outerW - placeable.width) / 2,
                    y = (outerH - placeable.height) / 2,
                )
            }
        }
    } else if (minWidth != null || minHeight != null) {
        if (minWidth != null) m = m.widthIn(min = minWidth.dp)
        if (minHeight != null) m = m.heightIn(min = minHeight.dp)
    }

    if ((width == null || width <= 0f) && fillsWidth) {
        m = m.fillMaxWidth()
    }
    if ((height == null || height <= 0f) && fillsHeight) {
        m = m.fillMaxHeight()
    }
    if (aspectRatio != null && aspectRatio > 0f) {
        m = m.aspectRatio(aspectRatio)
    }
    return m
}

internal fun resolveNodeClipShape(node: ScreenNode): Shape {
    val props = node.properties
    val clipShape = props["clipShape"].jsonString()
    val radii = SurfaceParser.cornerRadii(props["cornerRadius"])
    return SurfaceParser.shape(clipShape, radii)
}

/**
 * Applies opacity, dual shadows (drawn BEFORE clip), clipping, background color/gradient,
 * translucent glass tint fallback for blur styling on Android,
 * and border.
 */
internal fun Modifier.applyBoxDecoration(
    node: ScreenNode,
    isDark: Boolean,
    applyInnerPadding: Boolean = true,
    skipOpacity: Boolean = false,
    skipBackgroundAndBorder: Boolean = false,
    availableSafeArea: ScreenSafeAreaInsets = ScreenSafeAreaInsets.Zero,
): Modifier {
    val props = node.properties
    val opacity = props["opacity"].jsonDouble()?.toFloat()?.coerceIn(0f, 1f) ?: 1f
    val clipShape = props["clipShape"].jsonString()
    val radii = SurfaceParser.cornerRadii(props["cornerRadius"])
    val shape = SurfaceParser.shape(clipShape, radii)
    val shouldClip = props["clip"].jsonBool() == true || clipShape != null
    val shadow1 = SurfaceParser.shadow(props["shadow"], isDark)
    val shadow2 = SurfaceParser.shadow(props["shadow2"], isDark)
    val border = SurfaceParser.border(props["border"], isDark)

    var m = this
    // Shadows must be drawn strictly behind and outside the clip region AND outside alpha
    // graphicsLayer so opacity < 1f never clips the outer shadow halo to box bounds.
    if (shadow1 != null || shadow2 != null) {
        m = m.drawShadowsBehind(
            shadows = listOfNotNull(shadow1, shadow2),
            clipShape = clipShape,
            radii = radii,
            surfaceOpacity = if (skipOpacity) 1f else opacity,
        )
    }

    if (!skipOpacity && opacity < 1f) {
        m = m.graphicsLayer { alpha = opacity }
    }

    if (shouldClip && !skipBackgroundAndBorder) {
        m = m.clip(shape)
    }

    val blurStyle = SurfaceParser.blurStyle(props["blurStyle"].jsonString())
    // Paint blur backdrop tint behind background color/gradient so it never washes over surface fills.
    if (!skipBackgroundAndBorder && blurStyle != SurfaceBlurStyle.NONE) {
        val tint = if (isDark) {
            Color(0xFF1C1C1E).copy(alpha = blurStyle.darkTintAlpha)
        } else {
            Color.White.copy(alpha = blurStyle.lightTintAlpha)
        }
        m = m.background(color = tint, shape = shape)
    }
    if (!skipBackgroundAndBorder) {
        val (bgColor, bgBrush) = SurfaceParser.resolveBackgroundBrush(props["background"], isDark)
        if (bgBrush != null) {
            m = m.background(brush = bgBrush, shape = shape)
        } else if (bgColor != null) {
            m = m.background(color = bgColor, shape = shape)
        }
    }

    if (!skipBackgroundAndBorder && border != null) {
        m = m.border(width = border.widthDp.dp, color = border.color, shape = shape)
    }

    if (applyInnerPadding) {
        m = m.padding(SurfaceParser.paddingWithSafeArea(props, availableSafeArea))
    }
    return m
}

internal fun shouldUseHardwareShadowLayer(sdkInt: Int, radiusPx: Float): Boolean =
    radiusPx > 0f && sdkInt >= Build.VERSION_CODES.P

internal fun resolveEffectiveShadowAlpha(shadowColorAlpha: Float, surfaceOpacity: Float): Float =
    (shadowColorAlpha * surfaceOpacity).coerceIn(0f, 1f)

internal data class ShadowCasterGeometry(
    val rect: RectF,
    val insetPx: Float,
    val topLeftRadiusPx: Float,
    val topRightRadiusPx: Float,
    val bottomRightRadiusPx: Float,
    val bottomLeftRadiusPx: Float,
)

internal fun computeShadowCasterInset(widthPx: Float, heightPx: Float): Float {
    if (widthPx <= 0f || heightPx <= 0f) return 0f
    return minOf(1.5f, widthPx / 4f, heightPx / 4f)
}

internal fun computeShadowCasterGeometry(
    widthPx: Float,
    heightPx: Float,
    tlBase: Float,
    trBase: Float,
    brBase: Float,
    blBase: Float,
): ShadowCasterGeometry {
    val inset = computeShadowCasterInset(widthPx, heightPx)
    val rect = RectF(
        inset,
        inset,
        (widthPx - inset).coerceAtLeast(inset),
        (heightPx - inset).coerceAtLeast(inset),
    )
    return ShadowCasterGeometry(
        rect = rect,
        insetPx = inset,
        topLeftRadiusPx = (tlBase - inset).coerceAtLeast(0f),
        topRightRadiusPx = (trBase - inset).coerceAtLeast(0f),
        bottomRightRadiusPx = (brBase - inset).coerceAtLeast(0f),
        bottomLeftRadiusPx = (blBase - inset).coerceAtLeast(0f),
    )
}

private fun Modifier.drawShadowsBehind(
    shadows: List<SurfaceShadow>,
    clipShape: String?,
    radii: SurfaceCornerRadii,
    surfaceOpacity: Float,
): Modifier = drawBehind {
    if (surfaceOpacity <= 0f || size.width <= 0f || size.height <= 0f) return@drawBehind
    val isRtl = layoutDirection == LayoutDirection.Rtl
    val tlBase = (if (isRtl) radii.topTrailing else radii.topLeading).dp.toPx()
    val trBase = (if (isRtl) radii.topLeading else radii.topTrailing).dp.toPx()
    val brBase = (if (isRtl) radii.bottomLeading else radii.bottomTrailing).dp.toPx()
    val blBase = (if (isRtl) radii.bottomTrailing else radii.bottomLeading).dp.toPx()
    val nodeRect = RectF(0f, 0f, size.width, size.height)
    val clipOutPath = buildShadowShapePath(nodeRect, clipShape, tlBase, trBase, brBase, blBase, 0f).asComposePath()

    // Clip out the node interior so shadows are strictly outer-only and never bleed through translucent fills.
    clipPath(clipOutPath, clipOp = ClipOp.Difference) {
        drawIntoCanvas { canvas ->
            val nativeCanvas = canvas.nativeCanvas
            for (shadow in shadows) {
                val effectiveAlpha = resolveEffectiveShadowAlpha(shadow.color.alpha, surfaceOpacity)
                if (effectiveAlpha <= 0f) continue
                val shadowColorArgb = shadow.color.copy(alpha = effectiveAlpha).toArgb()
                // Keep physical shadow offset unmirrored in RTL.
                val dx = shadow.offsetXDp.dp.toPx()
                val dy = shadow.offsetYDp.dp.toPx()
                val radiusPx = shadow.radiusDp.dp.toPx()

                if (radiusPx <= 0f) {
                    val shiftedRect = RectF(dx, dy, size.width + dx, size.height + dy)
                    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = shadowColorArgb }
                    drawShadowShape(nativeCanvas, shiftedRect, clipShape, tlBase, trBase, brBase, blBase, 0f, paint)
                } else if (shouldUseHardwareShadowLayer(Build.VERSION.SDK_INT, radiusPx)) {
                    // Paint.setShadowLayer is hardware-accelerated on API 28+. Inset the opaque caster
                    // strictly inside clipOutPath so AA clip coverage never conflates with solid black.
                    val caster = computeShadowCasterGeometry(
                        widthPx = size.width,
                        heightPx = size.height,
                        tlBase = tlBase,
                        trBase = trBase,
                        brBase = brBase,
                        blBase = blBase,
                    )
                    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        color = android.graphics.Color.BLACK
                        setShadowLayer(radiusPx, dx, dy, shadowColorArgb)
                    }
                    drawShadowShape(
                        nativeCanvas,
                        caster.rect,
                        clipShape,
                        caster.topLeftRadiusPx,
                        caster.topRightRadiusPx,
                        caster.bottomRightRadiusPx,
                        caster.bottomLeftRadiusPx,
                        0f,
                        paint,
                    )
                } else {
                    // Hardware Canvas ignores BlurMaskFilter on API 26–27; draw soft layered fallback.
                    val shiftedRect = RectF(dx, dy, size.width + dx, size.height + dy)
                    val layers = arrayOf(
                        1.0f to 0.08f,
                        0.75f to 0.14f,
                        0.5f to 0.22f,
                        0.25f to 0.30f,
                    )
                    for ((spreadFactor, alphaFactor) in layers) {
                        val spread = radiusPx * spreadFactor
                        val layerColor = shadow.color.copy(alpha = (effectiveAlpha * alphaFactor).coerceIn(0f, 1f))
                        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                            color = layerColor.toArgb()
                        }
                        drawShadowShape(nativeCanvas, shiftedRect, clipShape, tlBase, trBase, brBase, blBase, spread, paint)
                    }
                }
            }
        }
    }
}

private fun buildShadowShapePath(
    baseRect: RectF,
    clipShape: String?,
    tlBase: Float,
    trBase: Float,
    brBase: Float,
    blBase: Float,
    spreadPx: Float,
): Path = Path().apply {
    when (clipShape) {
        "circle" -> {
            val diameter = min(baseRect.width(), baseRect.height())
            val left = baseRect.left + (baseRect.width() - diameter) / 2f - spreadPx
            val top = baseRect.top + (baseRect.height() - diameter) / 2f - spreadPx
            addOval(
                RectF(left, top, left + diameter + spreadPx * 2f, top + diameter + spreadPx * 2f),
                Path.Direction.CW,
            )
        }
        "capsule" -> {
            val target = RectF(
                baseRect.left - spreadPx,
                baseRect.top - spreadPx,
                baseRect.right + spreadPx,
                baseRect.bottom + spreadPx,
            )
            val r = min(target.width(), target.height()) / 2f
            addRoundRect(target, r, r, Path.Direction.CW)
        }
        else -> {
            val target = RectF(
                baseRect.left - spreadPx,
                baseRect.top - spreadPx,
                baseRect.right + spreadPx,
                baseRect.bottom + spreadPx,
            )
            val tl = (tlBase + spreadPx).coerceAtLeast(0f)
            val tr = (trBase + spreadPx).coerceAtLeast(0f)
            val br = (brBase + spreadPx).coerceAtLeast(0f)
            val bl = (blBase + spreadPx).coerceAtLeast(0f)
            addRoundRect(
                target,
                floatArrayOf(tl, tl, tr, tr, br, br, bl, bl),
                Path.Direction.CW,
            )
        }
    }
}

private fun drawShadowShape(
    nativeCanvas: android.graphics.Canvas,
    baseRect: RectF,
    clipShape: String?,
    tlBase: Float,
    trBase: Float,
    brBase: Float,
    blBase: Float,
    spreadPx: Float,
    paint: Paint,
) {
    when (clipShape) {
        "circle" -> {
            val diameter = min(baseRect.width(), baseRect.height())
            val left = baseRect.left + (baseRect.width() - diameter) / 2f - spreadPx
            val top = baseRect.top + (baseRect.height() - diameter) / 2f - spreadPx
            nativeCanvas.drawOval(
                RectF(left, top, left + diameter + spreadPx * 2f, top + diameter + spreadPx * 2f),
                paint,
            )
        }
        "capsule" -> {
            val target = RectF(
                baseRect.left - spreadPx,
                baseRect.top - spreadPx,
                baseRect.right + spreadPx,
                baseRect.bottom + spreadPx,
            )
            val r = min(target.width(), target.height()) / 2f
            nativeCanvas.drawRoundRect(target, r, r, paint)
        }
        else -> {
            val target = RectF(
                baseRect.left - spreadPx,
                baseRect.top - spreadPx,
                baseRect.right + spreadPx,
                baseRect.bottom + spreadPx,
            )
            val tl = (tlBase + spreadPx).coerceAtLeast(0f)
            val tr = (trBase + spreadPx).coerceAtLeast(0f)
            val br = (brBase + spreadPx).coerceAtLeast(0f)
            val bl = (blBase + spreadPx).coerceAtLeast(0f)
            if (tl == tr && tr == br && br == bl) {
                nativeCanvas.drawRoundRect(target, tl, tl, paint)
            } else {
                nativeCanvas.drawPath(
                    buildShadowShapePath(baseRect, clipShape, tlBase, trBase, brBase, blBase, spreadPx),
                    paint,
                )
            }
        }
    }
}
