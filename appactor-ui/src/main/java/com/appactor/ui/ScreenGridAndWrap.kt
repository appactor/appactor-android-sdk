package com.appactor.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasurePolicy
import androidx.compose.ui.layout.ParentDataModifier
import androidx.compose.ui.layout.Placeable
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.appactor.screens.ScreenNode
import com.appactor.screens.jsonArr
import com.appactor.screens.jsonDouble
import com.appactor.screens.jsonInt
import com.appactor.screens.jsonObj
import com.appactor.screens.jsonString
import kotlinx.serialization.json.JsonObject
import kotlin.math.ceil
import kotlin.math.max

internal data class GridLayoutMath(
    val columnWidthPx: Int,
    val rowCount: Int,
    val trailingEmptyTracks: Int,
)

internal fun computeGridTrackMath(
    availableWidthPx: Int,
    columns: Int,
    columnSpacingPx: Int,
    itemCount: Int,
): GridLayoutMath {
    val safeCols = columns.coerceIn(1, 12)
    val safeAvail = availableWidthPx.coerceAtLeast(0)
    val totalSpacing = columnSpacingPx.coerceAtLeast(0) * (safeCols - 1)
    val columnWidth = ((safeAvail - totalSpacing).coerceAtLeast(0)) / safeCols
    val rows = if (itemCount <= 0) 0 else ceil(itemCount.toDouble() / safeCols.toDouble()).toInt()
    val lastRowCount = if (itemCount <= 0) 0 else itemCount - (rows - 1) * safeCols
    val trailingEmpty = if (itemCount <= 0) 0 else safeCols - lastRowCount
    return GridLayoutMath(
        columnWidthPx = columnWidth,
        rowCount = rows,
        trailingEmptyTracks = trailingEmpty,
    )
}

private object SubcomposeChildMarker

private val SubcomposeChildMarkerModifier: Modifier = object : ParentDataModifier {
    override fun Density.modifyParentData(parentData: Any?): Any = SubcomposeChildMarker
}

private fun containsSubcomposeJson(obj: JsonObject?): Boolean {
    if (obj == null) return false
    when (obj["type"].jsonString()) {
        "Carousel" -> return true
        "Match" -> {
            obj["cases"].jsonArr()?.forEach { entry ->
                if (containsSubcomposeJson(entry.jsonObj()?.get("child").jsonObj())) return true
            }
            if (containsSubcomposeJson(obj["default"].jsonObj())) return true
        }
    }
    if (containsSubcomposeJson(obj["child"].jsonObj())) return true
    obj["children"].jsonArr()?.forEach { elem ->
        if (containsSubcomposeJson(elem.jsonObj())) return true
    }
    return false
}

/**
 * Returns `true` when [node] or any descendant contains a subcomposed lazy layout
 * (currently `<Carousel>` / `HorizontalPager`), whose intrinsic measurements throw in Compose.
 */
internal fun containsSubcomposeDescendant(node: ScreenNode): Boolean {
    if (node.type == "Carousel") return true
    if (node.type == "Match") {
        node.properties["cases"].jsonArr()?.forEach { entry ->
            if (containsSubcomposeJson(entry.jsonObj()?.get("child").jsonObj())) return true
        }
        if (containsSubcomposeJson(node.properties["default"].jsonObj())) return true
    }
    node.child?.let { if (containsSubcomposeDescendant(it)) return true }
    return node.children.any(::containsSubcomposeDescendant)
}

internal fun gridMeasurePolicy(
    columns: Int,
    rowSpacingDp: Float,
    columnSpacingDp: Float,
    crossAxisAlignment: String,
): MeasurePolicy = MeasurePolicy { measurables, constraints ->
    val rowSpacingPx = rowSpacingDp.dp.roundToPx()
    val colSpacingPx = columnSpacingDp.dp.roundToPx()
    val availWidth = if (constraints.hasBoundedWidth) constraints.maxWidth else 0
    val math = computeGridTrackMath(availWidth, columns, colSpacingPx, measurables.size)
    val cellConstraints = Constraints(
        minWidth = math.columnWidthPx,
        maxWidth = math.columnWidthPx,
        minHeight = 0,
        maxHeight = Constraints.Infinity,
    )

    val rows = measurables.chunked(columns).map { rowMeasurables ->
        if (crossAxisAlignment == "stretch") {
            val hasSubcompose = rowMeasurables.any { it.parentData === SubcomposeChildMarker }
            if (hasSubcompose) {
                // Measure subcomposed cells (e.g. Carousel/HorizontalPager) once without querying intrinsics.
                val premeasured = arrayOfNulls<Placeable>(rowMeasurables.size)
                var rowHeight = 0
                rowMeasurables.forEachIndexed { idx, measurable ->
                    if (measurable.parentData === SubcomposeChildMarker) {
                        val placeable = measurable.measure(cellConstraints)
                        premeasured[idx] = placeable
                        rowHeight = max(rowHeight, placeable.height)
                    } else {
                        rowHeight = max(rowHeight, measurable.maxIntrinsicHeight(math.columnWidthPx).coerceAtLeast(0))
                    }
                }
                val stretchedConstraints = cellConstraints.copy(
                    minHeight = rowHeight,
                    maxHeight = if (rowHeight > 0) rowHeight else Constraints.Infinity,
                )
                val placeables = rowMeasurables.mapIndexed { idx, measurable ->
                    premeasured[idx] ?: measurable.measure(stretchedConstraints)
                }
                val finalRowHeight = max(rowHeight, placeables.maxOfOrNull { it.height } ?: 0)
                placeables to finalRowHeight
            } else {
                val intrinsicRowHeight = rowMeasurables.maxOfOrNull {
                    it.maxIntrinsicHeight(math.columnWidthPx).coerceAtLeast(0)
                } ?: 0
                val stretchedConstraints = cellConstraints.copy(
                    minHeight = intrinsicRowHeight,
                    maxHeight = if (intrinsicRowHeight > 0) intrinsicRowHeight else Constraints.Infinity,
                )
                // Measure strictly once per child so mixed-height rows never trigger Compose double-measure crashes.
                val placeables = rowMeasurables.map { it.measure(stretchedConstraints) }
                val finalRowHeight = max(intrinsicRowHeight, placeables.maxOfOrNull { it.height } ?: 0)
                placeables to finalRowHeight
            }
        } else {
            val placeables = rowMeasurables.map { it.measure(cellConstraints) }
            val maxRowHeight = placeables.maxOfOrNull { it.height } ?: 0
            placeables to maxRowHeight
        }
    }

    val totalHeight = rows.sumOf { it.second } + (rowSpacingPx * (rows.size - 1).coerceAtLeast(0))
    val layoutWidth = if (constraints.hasBoundedWidth) constraints.maxWidth else {
        math.columnWidthPx * columns + colSpacingPx * (columns - 1)
    }

    layout(
        layoutWidth.coerceIn(constraints.minWidth, constraints.maxWidth),
        totalHeight.coerceIn(constraints.minHeight, constraints.maxHeight),
    ) {
        val isRtl = layoutDirection == LayoutDirection.Rtl
        var y = 0
        for ((placeables, rowHeight) in rows) {
            placeables.forEachIndexed { colIndex, placeable ->
                val logicalX = colIndex * (math.columnWidthPx + colSpacingPx)
                val x = if (isRtl) layoutWidth - logicalX - placeable.width else logicalX
                val yOffset = when (crossAxisAlignment) {
                    "center" -> (rowHeight - placeable.height) / 2
                    "end" -> rowHeight - placeable.height
                    else -> 0
                }
                placeable.place(x, y + yOffset)
            }
            y += rowHeight + rowSpacingPx
        }
    }
}

@Composable
internal fun RenderGrid(
    node: ScreenNode,
    context: NodeRenderContext,
    extra: Modifier,
) {
    val props = node.properties
    val columns = (props["columns"].jsonInt() ?: 2).coerceIn(1, 12)
    val spacing = props["spacing"].jsonDouble()?.toFloat()?.coerceAtLeast(0f) ?: 0f
    val rowSpacing = props["rowSpacing"].jsonDouble()?.toFloat()?.coerceAtLeast(0f) ?: spacing
    val colSpacing = props["columnSpacing"].jsonDouble()?.toFloat()?.coerceAtLeast(0f) ?: spacing
    val cross = props["crossAxisAlignment"].jsonString() ?: "stretch"
    val bgImage = backgroundImageSpec(props["background"])
    val outerModifier = extra
        .applyParentPlacement(node, context)
        .applyNodeFrame(node, skipOffset = LocalSequenceFrameState.current.controlsTranslation(node))
        .containerAccessibilityLabel(node)
    val policy = gridMeasurePolicy(
        columns = columns,
        rowSpacingDp = rowSpacing,
        columnSpacingDp = colSpacing,
        crossAxisAlignment = cross,
    )
    val staggerMs = props["staggerMs"].jsonInt()?.coerceIn(0, 1000) ?: 0
    val gridContent: @Composable () -> Unit = {
        node.children.forEachIndexed { index, child ->
            val childCtx = context.copy(
                path = "${context.path}.grid[$index]",
                rowScope = null,
                columnScope = null,
                boxScope = null,
                rowCrossAxisBaseline = false,
                staggerDelayMs = if (staggerMs > 0) index * staggerMs else 0,
            )
            if (containsSubcomposeDescendant(child)) {
                Box(modifier = SubcomposeChildMarkerModifier) {
                    RenderNode(node = child, context = childCtx)
                }
            } else {
                RenderNode(node = child, context = childCtx)
            }
        }
    }

    if (bgImage != null) {
        val bgClipShape = resolveNodeClipShape(node)
        val innerPadding = SurfaceParser.padding(props["padding"]).toPaddingValues()
        Box(
            modifier = outerModifier.applyBoxDecoration(node, context.isDark, applyInnerPadding = false),
            propagateMinConstraints = true,
        ) {
            ScreenBackgroundImageLayer(
                imageSpec = bgImage,
                clipShape = bgClipShape,
                modifier = Modifier.matchParentSize(),
            )
            Layout(
                modifier = Modifier.padding(innerPadding),
                measurePolicy = policy,
                content = gridContent,
            )
        }
    } else {
        Layout(
            modifier = outerModifier.applyBoxDecoration(node, context.isDark, applyInnerPadding = true),
            measurePolicy = policy,
            content = gridContent,
        )
    }
}

internal data class WrapRun<T>(
    val items: List<T>,
    val widthPx: Int,
    val heightPx: Int,
)

private data class WrapStretchSpec(
    val measurable: Measurable,
    val widthPx: Int,
    val heightPx: Int,
    val premeasured: Placeable?,
)

internal fun <T> computeWrapRuns(
    items: List<T>,
    maxWidthPx: Int,
    spacingPx: Int,
    itemWidth: (T) -> Int,
    itemHeight: (T) -> Int,
): List<WrapRun<T>> {
    if (items.isEmpty()) return emptyList()
    val safeSpacing = spacingPx.coerceAtLeast(0)
    val runs = mutableListOf<WrapRun<T>>()
    var current = mutableListOf<T>()
    var runWidth = 0
    var runHeight = 0

    for (item in items) {
        val w = itemWidth(item).coerceAtLeast(0)
        val h = itemHeight(item).coerceAtLeast(0)
        val candidateWidth = if (current.isEmpty()) w else runWidth + safeSpacing + w
        if (current.isNotEmpty() && maxWidthPx > 0 && candidateWidth > maxWidthPx) {
            runs.add(WrapRun(current, runWidth, runHeight))
            current = mutableListOf(item)
            runWidth = w
            runHeight = h
        } else {
            current.add(item)
            runWidth = candidateWidth
            runHeight = max(runHeight, h)
        }
    }
    if (current.isNotEmpty()) {
        runs.add(WrapRun(current, runWidth, runHeight))
    }
    return runs
}

internal fun wrapMeasurePolicy(
    spacingDp: Float,
    runSpacingDp: Float,
    alignment: String,
    crossAxisAlignment: String,
): MeasurePolicy = MeasurePolicy { measurables, constraints ->
    val spacingPx = spacingDp.dp.roundToPx()
    val runSpacingPx = runSpacingDp.dp.roundToPx()
    val maxWidthPx = if (constraints.hasBoundedWidth) constraints.maxWidth else Int.MAX_VALUE
    val itemMaxWidth = if (constraints.hasBoundedWidth) constraints.maxWidth else Constraints.Infinity
    val childConstraints = Constraints(
        minWidth = 0,
        maxWidth = itemMaxWidth,
        minHeight = 0,
        maxHeight = Constraints.Infinity,
    )

    val finalRuns: List<Triple<List<Placeable>, Int, Int>> = if (crossAxisAlignment == "stretch") {
        // Compute run widths and heights without calling intrinsics on subcomposed children (e.g. Carousel).
        val specs = measurables.map { measurable ->
            if (measurable.parentData === SubcomposeChildMarker) {
                val placeable = measurable.measure(childConstraints)
                WrapStretchSpec(measurable, placeable.width, placeable.height, premeasured = placeable)
            } else {
                val rawWidth = measurable.maxIntrinsicWidth(Constraints.Infinity).coerceAtLeast(0)
                val clampedWidth = if (constraints.hasBoundedWidth) rawWidth.coerceAtMost(constraints.maxWidth) else rawWidth
                val queryWidth = if (clampedWidth > 0) clampedWidth else itemMaxWidth
                val intrinsicHeight = measurable.maxIntrinsicHeight(queryWidth).coerceAtLeast(0)
                WrapStretchSpec(measurable, clampedWidth, intrinsicHeight, premeasured = null)
            }
        }
        val runs = computeWrapRuns(
            items = specs,
            maxWidthPx = if (maxWidthPx == Int.MAX_VALUE) 0 else maxWidthPx,
            spacingPx = spacingPx,
            itemWidth = { it.widthPx },
            itemHeight = { it.heightPx },
        )
        runs.map { run ->
            val placeables = run.items.map { spec ->
                spec.premeasured ?: run {
                    val c = if (run.heightPx > 0) {
                        Constraints(
                            minWidth = 0,
                            maxWidth = if (spec.widthPx > 0) spec.widthPx else itemMaxWidth,
                            minHeight = run.heightPx,
                            maxHeight = run.heightPx,
                        )
                    } else {
                        childConstraints
                    }
                    spec.measurable.measure(c)
                }
            }
            val actualRunWidth = placeables.sumOf { it.width } + spacingPx * (placeables.size - 1).coerceAtLeast(0)
            val actualRunHeight = max(run.heightPx, placeables.maxOfOrNull { it.height } ?: 0)
            Triple(placeables, actualRunWidth, actualRunHeight)
        }
    } else {
        val pairs = measurables.map { it to it.measure(childConstraints) }
        val runs = computeWrapRuns(
            items = pairs,
            maxWidthPx = if (maxWidthPx == Int.MAX_VALUE) 0 else maxWidthPx,
            spacingPx = spacingPx,
            itemWidth = { it.second.width },
            itemHeight = { it.second.height },
        )
        runs.map { run -> Triple(run.items.map { it.second }, run.widthPx, run.heightPx) }
    }

    val maxRunWidth = finalRuns.maxOfOrNull { it.second } ?: 0
    val layoutWidth = if (constraints.hasBoundedWidth) {
        constraints.maxWidth
    } else {
        maxRunWidth.coerceIn(constraints.minWidth, constraints.maxWidth)
    }
    val totalHeight = finalRuns.sumOf { it.third } + (runSpacingPx * (finalRuns.size - 1).coerceAtLeast(0))

    layout(layoutWidth, totalHeight.coerceAtLeast(constraints.minHeight)) {
        val isRtl = layoutDirection == LayoutDirection.Rtl
        var y = 0
        for ((placeables, runWidth, runHeight) in finalRuns) {
            val startOffset = when (alignment) {
                "center" -> ((layoutWidth - runWidth) / 2).coerceAtLeast(0)
                "end" -> (layoutWidth - runWidth).coerceAtLeast(0)
                else -> 0
            }
            var logicalX = startOffset
            for (placeable in placeables) {
                val x = if (isRtl) layoutWidth - logicalX - placeable.width else logicalX
                val yOffset = when (crossAxisAlignment) {
                    "start" -> 0
                    "end" -> runHeight - placeable.height
                    "stretch" -> 0
                    else -> (runHeight - placeable.height) / 2
                }
                placeable.place(x, y + yOffset)
                logicalX += placeable.width + spacingPx
            }
            y += runHeight + runSpacingPx
        }
    }
}

@Composable
internal fun RenderWrap(
    node: ScreenNode,
    context: NodeRenderContext,
    extra: Modifier,
) {
    val props = node.properties
    val spacing = props["spacing"].jsonDouble()?.toFloat()?.coerceAtLeast(0f) ?: 0f
    val runSpacing = props["runSpacing"].jsonDouble()?.toFloat()?.coerceAtLeast(0f) ?: spacing
    val alignment = props["alignment"].jsonString() ?: "start"
    val cross = props["crossAxisAlignment"].jsonString() ?: "center"
    val bgImage = backgroundImageSpec(props["background"])
    val outerModifier = extra
        .applyParentPlacement(node, context)
        .applyNodeFrame(node, skipOffset = LocalSequenceFrameState.current.controlsTranslation(node))
        .containerAccessibilityLabel(node)
    val policy = wrapMeasurePolicy(
        spacingDp = spacing,
        runSpacingDp = runSpacing,
        alignment = alignment,
        crossAxisAlignment = cross,
    )
    val staggerMs = props["staggerMs"].jsonInt()?.coerceIn(0, 1000) ?: 0
    val wrapContent: @Composable () -> Unit = {
        node.children.forEachIndexed { index, child ->
            val childCtx = context.copy(
                path = "${context.path}.wrap[$index]",
                rowScope = null,
                columnScope = null,
                boxScope = null,
                rowCrossAxisBaseline = false,
                staggerDelayMs = if (staggerMs > 0) index * staggerMs else 0,
            )
            if (containsSubcomposeDescendant(child)) {
                Box(modifier = SubcomposeChildMarkerModifier) {
                    RenderNode(node = child, context = childCtx)
                }
            } else {
                RenderNode(node = child, context = childCtx)
            }
        }
    }

    if (bgImage != null) {
        val bgClipShape = resolveNodeClipShape(node)
        val innerPadding = SurfaceParser.padding(props["padding"]).toPaddingValues()
        Box(
            modifier = outerModifier.applyBoxDecoration(node, context.isDark, applyInnerPadding = false),
            propagateMinConstraints = true,
        ) {
            ScreenBackgroundImageLayer(
                imageSpec = bgImage,
                clipShape = bgClipShape,
                modifier = Modifier.matchParentSize(),
            )
            Layout(
                modifier = Modifier.padding(innerPadding),
                measurePolicy = policy,
                content = wrapContent,
            )
        }
    } else {
        Layout(
            modifier = outerModifier.applyBoxDecoration(node, context.isDark, applyInnerPadding = true),
            measurePolicy = policy,
            content = wrapContent,
        )
    }
}

