package com.appactor.ui

import android.util.LruCache
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asComposePath
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.core.graphics.PathParser
import com.appactor.screens.ScreenNode
import com.appactor.screens.jsonBool
import com.appactor.screens.jsonDouble
import com.appactor.screens.jsonString
import com.appactor.screens.partIndex
import kotlinx.serialization.json.JsonObject
import kotlin.math.min

internal object IconPathCache {
    private const val MAX_ENTRIES = 128
    private val cache = object : LruCache<String, Path>(MAX_ENTRIES) {}

    /**
     * Parses SVG path data strictly via AndroidX [PathParser] and caches the resulting Compose [Path].
     */
    fun getOrParse(pathData: String): Path? {
        val trimmed = pathData.trim()
        if (trimmed.isEmpty()) return null
        cache.get(trimmed)?.let { return it }
        val androidPath = runCatching { PathParser.createPathFromPathData(trimmed) }.getOrNull() ?: return null
        if (androidPath.isEmpty) return null
        val composePath = androidPath.asComposePath()
        cache.put(trimmed, composePath)
        return composePath
    }

    internal fun clear() {
        cache.evictAll()
    }
}

@Composable
internal fun RenderIcon(
    node: ScreenNode,
    context: NodeRenderContext,
    extra: Modifier,
) {
    val props = node.properties
    val pathData = props["path"].jsonString() ?: return
    val sizeDp = props["size"].jsonDouble()?.toFloat()?.coerceAtLeast(1f) ?: 24f
    val staticColor = SurfaceParser.resolveColor(props["color"], context.isDark)
        ?: if (context.isDark) Color.White else Color.Black
    val seqController = LocalSequenceFrameState.current
    val partIdx = node.partIndex
    val colorProvider: () -> Color = if (seqController != null && partIdx != null && seqController.controlsProperty(partIdx, "color")) {
        { seqController.partColor(partIdx, "color") ?: staticColor }
    } else {
        { staticColor }
    }
    val drawing = props["drawing"].jsonString() ?: "stroke"
    val viewBox = props["viewBox"].jsonDouble()?.toFloat()?.takeIf { it > 0f } ?: 24f
    val strokeWidth = props["strokeWidth"].jsonDouble()?.toFloat()?.coerceAtLeast(0f) ?: 2f
    val strokeCap = parseStrokeCap(props["strokeCap"].jsonString())
    val strokeJoin = parseStrokeJoin(props["strokeJoin"].jsonString())
    val autoMirror = props["autoMirror"].jsonBool() == true
    val padding = SurfaceParser.padding(props["padding"]).toPaddingValues()
    val a11yLabel = props["accessibilityLabel"].jsonString()?.takeIf { it.isNotBlank() }

    val semanticsModifier = if (a11yLabel != null) {
        Modifier.semantics {
            contentDescription = a11yLabel
            role = Role.Image
        }
    } else {
        Modifier.clearAndSetSemantics {}
    }

    IconCanvas(
        pathData = pathData,
        sizeDp = sizeDp,
        tintProvider = colorProvider,
        drawing = drawing,
        viewBox = viewBox,
        strokeWidth = strokeWidth,
        strokeCap = strokeCap,
        strokeJoin = strokeJoin,
        autoMirror = autoMirror,
        modifier = extra
            .applyParentPlacement(node, context)
            .applyNodeFrame(node, skipOffset = LocalSequenceFrameState.current.controlsTranslation(node))
            .padding(padding)
            .then(semanticsModifier),
    )
}

@Composable
internal fun RenderTimelineIconGlyph(
    iconObj: JsonObject,
    sizeDp: Float,
    tint: Color,
    modifier: Modifier = Modifier,
) {
    val pathData = iconObj["path"].jsonString() ?: return
    val drawing = iconObj["drawing"].jsonString() ?: "stroke"
    val viewBox = iconObj["viewBox"].jsonDouble()?.toFloat()?.takeIf { it > 0f } ?: 24f
    val strokeWidth = iconObj["strokeWidth"].jsonDouble()?.toFloat()?.coerceAtLeast(0f) ?: 2f
    val strokeCap = parseStrokeCap(iconObj["strokeCap"].jsonString())
    val strokeJoin = parseStrokeJoin(iconObj["strokeJoin"].jsonString())
    val autoMirror = iconObj["autoMirror"].jsonBool() == true

    IconCanvas(
        pathData = pathData,
        sizeDp = sizeDp,
        tintProvider = { tint },
        drawing = drawing,
        viewBox = viewBox,
        strokeWidth = strokeWidth,
        strokeCap = strokeCap,
        strokeJoin = strokeJoin,
        autoMirror = autoMirror,
        modifier = modifier.clearAndSetSemantics {},
    )
}

@Composable
private fun IconCanvas(
    pathData: String,
    sizeDp: Float,
    tintProvider: () -> Color,
    drawing: String,
    viewBox: Float,
    strokeWidth: Float,
    strokeCap: StrokeCap,
    strokeJoin: StrokeJoin,
    autoMirror: Boolean,
    modifier: Modifier = Modifier,
) {
    val path = remember(pathData) { IconPathCache.getOrParse(pathData) } ?: return
    val style = remember(drawing, strokeWidth, strokeCap, strokeJoin) {
        if (drawing == "fill") {
            Fill
        } else {
            Stroke(width = strokeWidth, cap = strokeCap, join = strokeJoin)
        }
    }

    Canvas(modifier = modifier.size(sizeDp.dp)) {
        val scale = min(size.width, size.height) / viewBox
        val offsetX = (size.width - viewBox * scale) / 2f
        val offsetY = (size.height - viewBox * scale) / 2f
        val shouldFlip = autoMirror && layoutDirection == LayoutDirection.Rtl

        withTransform({
            if (shouldFlip) {
                scale(scaleX = -1f, scaleY = 1f, pivot = Offset(size.width / 2f, size.height / 2f))
            }
            translate(left = offsetX, top = offsetY)
            scale(scaleX = scale, scaleY = scale, pivot = Offset.Zero)
        }) {
            drawPath(path = path, color = tintProvider(), style = style)
        }
    }
}

private fun parseStrokeCap(raw: String?): StrokeCap = when (raw) {
    "butt" -> StrokeCap.Butt
    "square" -> StrokeCap.Square
    else -> StrokeCap.Round
}

private fun parseStrokeJoin(raw: String?): StrokeJoin = when (raw) {
    "bevel" -> StrokeJoin.Bevel
    else -> StrokeJoin.Round
}
