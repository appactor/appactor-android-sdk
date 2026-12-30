package com.appactor.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.invisibleToUser
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.appactor.screens.ScreenNode
import com.appactor.screens.jsonBool
import com.appactor.screens.jsonDouble
import com.appactor.screens.jsonInt
import com.appactor.screens.jsonObj
import com.appactor.screens.jsonString
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Selection state propagated via [CompositionLocalProvider] from `Choice` down to `SelectionIndicator`.
 */
internal data class SelectionVisualContext(
    val isSelected: Boolean,
    val mode: String,
    val enabled: Boolean,
)

internal val LocalSelectionContext = compositionLocalOf<SelectionVisualContext?> { null }

/**
 * Visual `<Selected>` / `<Disabled>` state patch context inside an enclosing `Choice` card.
 */
internal data class ChoiceCardVisualState(
    val selected: Boolean,
    val disabled: Boolean,
    val busy: Boolean = false,
)

internal val LocalChoiceCardState = compositionLocalOf<ChoiceCardVisualState?> { null }

// Vector geometry constants for selection indicators.
private const val INDICATOR_UNITS = 24f
private const val INDICATOR_STROKE = 2f
private const val INDICATOR_SQUARE_RADIUS = 6f
private const val INDICATOR_CHECK_PATH = "M7 12.5l3.5 3.5l6.5 -7"
private const val INDICATOR_CHECK_STROKE = 2.5f
private const val INDICATOR_KNOB_RADIUS = 10f
private const val INDICATOR_KNOB_INSET = 2f
private const val SWITCH_ASPECT = 1.625f

@Composable
internal fun RenderChoiceGroup(
    node: ScreenNode,
    context: NodeRenderContext,
    extra: Modifier,
) {
    // Observe stateRevision so selection & validation updates recompose cleanly.
    context.session?.stateRevision
    val props = node.properties
    val groupName = props["name"].jsonString().orEmpty()
    val selectMode = props["select"].jsonString() ?: "one"
    val stateVar = if (selectMode == "one") props["stateVar"].jsonString()?.takeIf { it.isNotEmpty() } else null
    val maxSelected = props["maxSelected"].jsonInt()
    val columns = (props["columns"].jsonInt() ?: 1).coerceAtLeast(1)
    val spacingDp = props["spacing"].jsonDouble()?.toFloat()?.coerceAtLeast(0f) ?: 0f
    val padding = SurfaceParser.padding(props["padding"]).toPaddingValues()
    val a11yLabel = props["accessibilityLabel"].jsonString()?.takeIf { it.isNotBlank() }

    val validValues = remember(node) { ScreenInputMath.choiceValuesOf(node) }
    val defaults = remember(node) { ScreenInputMath.choiceDefaultsOf(node) }
    var localRevision by remember(groupName) { mutableLongStateOf(0L) }
    // Read localRevision so standalone previews recompose on tap.
    @Suppress("UNUSED_EXPRESSION")
    localRevision

    val stateVarValue = stateVar?.let { context.stateStore.getVar(it) as? String }
    val currentAnswer = ScreenInputMath.resolveChoiceAnswer(
        stored = if (groupName.isNotEmpty()) context.stateStore.getChoiceAnswer(groupName) else null,
        defaults = defaults,
        validValues = validValues,
        selectMode = selectMode,
        maxSelected = maxSelected,
        stateVarValue = stateVarValue,
    )
    if (stateVar != null && currentAnswer.size == 1 && context.stateStore.getVar(stateVar) != currentAnswer[0]) {
        runCatching { context.stateStore.setVar(stateVar, currentAnswer[0]) }
    }
    val isFull = selectMode == "many" && maxSelected != null && maxSelected > 0 && currentAnswer.size >= maxSelected
    val groupError = if (groupName.isNotEmpty()) context.session?.fieldErrors?.get(groupName) else null

    val onChoiceTap: (ScreenNode) -> Unit = { choiceNode ->
        val value = choiceNode.properties["value"].jsonString()
        if (!value.isNullOrEmpty() && groupName.isNotEmpty()) {
            val isAlreadySelected = value in currentAnswer
            if (!(isFull && !isAlreadySelected)) {
                val next = ScreenInputMath.choiceAnswerAfterTap(selectMode, currentAnswer, value, maxSelected)
                if (context.session != null) {
                    context.session.setChoiceSelection(groupName, next, stateVar = stateVar)
                } else {
                    context.stateStore.setChoiceAnswer(groupName, next)
                    if (stateVar != null && next.size == 1) {
                        runCatching { context.stateStore.setVar(stateVar, next[0]) }
                    }
                    localRevision += 1L
                }
                val advance = choiceNode.properties["advance"].jsonObj()
                if (advance != null && context.session != null) {
                    val advanceAction = JsonObject(
                        buildMap {
                            putAll(advance)
                            if (advance["type"] == null) put("type", JsonPrimitive("navigate"))
                            if (advance["stack"] == null) put("stack", JsonPrimitive("push"))
                        },
                    )
                    context.session.dispatchSyncTapAction(
                        action = advanceAction,
                        sourceNodeId = choiceNode.id,
                        waits = true,
                    )
                }
            }
        }
    }

    val groupSemantics = Modifier
        .selectableGroup()
        .semantics {
            if (a11yLabel != null) contentDescription = a11yLabel
            if (groupError != null) {
                error(groupError)
                liveRegion = LiveRegionMode.Assertive
            }
        }

    val choices = node.children.filter { it.type == "Choice" }
    Column(
        modifier = extra
            .applyParentPlacement(node, context)
            .applyNodeFrame(node)
            .then(groupSemantics)
            .padding(padding),
        verticalArrangement = Arrangement.spacedBy(spacingDp.dp),
    ) {
        if (columns > 1) {
            choices.chunked(columns).forEachIndexed { rowIndex, rowChoices ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(spacingDp.dp),
                    verticalAlignment = Alignment.Top,
                ) {
                    rowChoices.forEachIndexed { colIndex, choice ->
                        val flatIndex = rowIndex * columns + colIndex
                        Box(modifier = Modifier.weight(1f)) {
                            RenderChoice(
                                node = choice,
                                context = context.copy(
                                    path = "${context.path}.choice[$flatIndex]",
                                    rowScope = null,
                                    columnScope = null,
                                    boxScope = this,
                                    rowCrossAxisBaseline = false,
                                ),
                                selectMode = selectMode,
                                currentAnswer = currentAnswer,
                                isGroupFull = isFull,
                                onTapChoice = onChoiceTap,
                            )
                        }
                    }
                    repeat(columns - rowChoices.size) {
                        Spacer(modifier = Modifier.weight(1f))
                    }
                }
            }
        } else {
            choices.forEachIndexed { index, choice ->
                RenderChoice(
                    node = choice,
                    context = context.copy(
                        path = "${context.path}.choice[$index]",
                        rowScope = null,
                        columnScope = this@Column,
                        boxScope = null,
                        rowCrossAxisBaseline = false,
                    ),
                    selectMode = selectMode,
                    currentAnswer = currentAnswer,
                    isGroupFull = isFull,
                    onTapChoice = onChoiceTap,
                )
            }
        }

        if (groupError != null) {
            Text(
                text = groupError,
                color = if (context.isDark) Color(0xFFFF453A) else Color(0xFFFF3B30),
                fontSize = 12.sp,
                modifier = Modifier.semantics {
                    liveRegion = LiveRegionMode.Assertive
                    error(groupError)
                },
            )
        }
    }
}

@Composable
internal fun RenderChoice(
    node: ScreenNode,
    context: NodeRenderContext,
    selectMode: String = "one",
    currentAnswer: List<String> = emptyList(),
    isGroupFull: Boolean = false,
    onTapChoice: (ScreenNode) -> Unit = {},
) {
    val props = node.properties
    val value = props["value"].jsonString().orEmpty()
    val child = node.child ?: return
    val isSelected = value.isNotEmpty() && value in currentAnswer
    val isOptionDisabled = isGroupFull && !isSelected
    val role = when (props["role"].jsonString()) {
        "checkbox" -> Role.Checkbox
        "switch" -> Role.Switch
        else -> if (selectMode == "many") Role.Checkbox else Role.RadioButton
    }
    val a11yLabel = props["accessibilityLabel"].jsonString()?.takeIf { it.isNotBlank() }
    val fillsWidth = props["fillsWidth"].jsonBool() == true || child.properties["fillsWidth"].jsonBool() == true
    val directPlacementModifier = Modifier
        .applyParentPlacement(node, context)
        .then(if (fillsWidth) Modifier.fillMaxWidth() else Modifier)

    // Choice owns the entire tap target; SelectionIndicator strictly reads LocalSelectionContext.
    // Gate selectable/semantics inside RenderNode after child's own entrance & opacity checks.
    CompositionLocalProvider(
        LocalSelectionContext provides SelectionVisualContext(
            isSelected = isSelected,
            mode = selectMode,
            enabled = !isOptionDisabled,
        ),
        LocalChoiceCardState provides ChoiceCardVisualState(
            selected = isSelected,
            disabled = isOptionDisabled,
        ),
    ) {
        RenderNode(
            node = child,
            context = context.copy(
                path = "${context.path}.card",
                rowScope = null,
                columnScope = null,
                boxScope = null,
                rowCrossAxisBaseline = false,
            ),
            outerModifier = directPlacementModifier,
            innerInteractionModifier = { effectiveInteractive ->
                if (!effectiveInteractive) {
                    @OptIn(ExperimentalComposeUiApi::class)
                    Modifier
                        .focusProperties { canFocus = false }
                        .clearAndSetSemantics { invisibleToUser() }
                } else {
                    Modifier
                        .selectable(
                            selected = isSelected,
                            enabled = !isOptionDisabled,
                            role = role,
                            onClick = { onTapChoice(node) },
                        )
                        .semantics(mergeDescendants = true) {
                            if (a11yLabel != null) contentDescription = a11yLabel
                            this.selected = isSelected
                            if (isOptionDisabled) disabled()
                        }
                }
            },
        )
    }
}

@Composable
internal fun RenderSelectionIndicator(
    node: ScreenNode,
    context: NodeRenderContext,
    extra: Modifier = Modifier,
) {
    val selection = LocalSelectionContext.current ?: SelectionVisualContext(
        isSelected = false,
        mode = "one",
        enabled = true,
    )
    val props = node.properties
    val shape = props["shape"].jsonString() ?: if (selection.mode == "many") "square" else "circle"
    val heightDp = props["height"].jsonDouble()?.toFloat()?.takeIf { it > 0f }
        ?: props["size"].jsonDouble()?.toFloat()?.takeIf { it > 0f }
        ?: INDICATOR_UNITS
    val widthDp = props["width"].jsonDouble()?.toFloat()?.takeIf { it > 0f }
        ?: if (shape == "switch") heightDp * SWITCH_ASPECT else heightDp

    val selectedColor = SurfaceParser.resolveColor(props["selectedColor"], context.isDark)
        ?: if (context.isDark) Color(0xFF0A84FF) else Color(0xFF007AFF)
    val unselectedColor = SurfaceParser.resolveColor(props["unselectedColor"], context.isDark)
        ?: if (context.isDark) Color(0xFF48484A) else Color(0xFFC7C7CC)
    val markColor = SurfaceParser.resolveColor(props["markColor"], context.isDark) ?: Color.White
    val checkPath = remember { IconPathCache.getOrParse(INDICATOR_CHECK_PATH) }

    // Decorative by default; forwards outer/interaction modifiers (e.g. standalone Choice selectable).
    Canvas(
        modifier = extra
            .applyParentPlacement(node, context)
            .size(width = widthDp.dp, height = heightDp.dp),
    ) {
        val scale = size.height / INDICATOR_UNITS
        when (shape) {
            "switch" -> {
                val trackW = INDICATOR_UNITS * SWITCH_ASPECT
                val isRtl = layoutDirection == LayoutDirection.Rtl
                withTransform({
                    if (isRtl) {
                        scale(scaleX = -1f, scaleY = 1f, pivot = Offset(size.width / 2f, size.height / 2f))
                    }
                    scale(scaleX = scale, scaleY = scale, pivot = Offset.Zero)
                }) {
                    drawRoundRect(
                        color = if (selection.isSelected) selectedColor else unselectedColor,
                        topLeft = Offset.Zero,
                        size = Size(trackW, INDICATOR_UNITS),
                        cornerRadius = CornerRadius(INDICATOR_UNITS / 2f, INDICATOR_UNITS / 2f),
                    )
                    val cx = if (selection.isSelected) {
                        trackW - INDICATOR_KNOB_INSET - INDICATOR_KNOB_RADIUS
                    } else {
                        INDICATOR_KNOB_INSET + INDICATOR_KNOB_RADIUS
                    }
                    drawCircle(
                        color = markColor,
                        radius = INDICATOR_KNOB_RADIUS,
                        center = Offset(cx, INDICATOR_UNITS / 2f),
                    )
                }
            }
            "square" -> {
                withTransform({
                    scale(scaleX = scale, scaleY = scale, pivot = Offset.Zero)
                }) {
                    if (selection.isSelected) {
                        drawRoundRect(
                            color = selectedColor,
                            topLeft = Offset.Zero,
                            size = Size(INDICATOR_UNITS, INDICATOR_UNITS),
                            cornerRadius = CornerRadius(INDICATOR_SQUARE_RADIUS, INDICATOR_SQUARE_RADIUS),
                        )
                        checkPath?.let { path ->
                            drawPath(
                                path = path,
                                color = markColor,
                                style = Stroke(
                                    width = INDICATOR_CHECK_STROKE,
                                    cap = StrokeCap.Round,
                                    join = StrokeJoin.Round,
                                ),
                            )
                        }
                    } else {
                        val inset = INDICATOR_STROKE / 2f
                        val side = INDICATOR_UNITS - INDICATOR_STROKE
                        val radius = (INDICATOR_SQUARE_RADIUS - inset).coerceAtLeast(0f)
                        drawRoundRect(
                            color = unselectedColor,
                            topLeft = Offset(inset, inset),
                            size = Size(side, side),
                            cornerRadius = CornerRadius(radius, radius),
                            style = Stroke(width = INDICATOR_STROKE),
                        )
                    }
                }
            }
            else -> {
                withTransform({
                    scale(scaleX = scale, scaleY = scale, pivot = Offset.Zero)
                }) {
                    val center = Offset(INDICATOR_UNITS / 2f, INDICATOR_UNITS / 2f)
                    if (selection.isSelected) {
                        drawCircle(color = selectedColor, radius = INDICATOR_UNITS / 2f, center = center)
                        checkPath?.let { path ->
                            drawPath(
                                path = path,
                                color = markColor,
                                style = Stroke(
                                    width = INDICATOR_CHECK_STROKE,
                                    cap = StrokeCap.Round,
                                    join = StrokeJoin.Round,
                                ),
                            )
                        }
                    } else {
                        drawCircle(
                            color = unselectedColor,
                            radius = INDICATOR_UNITS / 2f - INDICATOR_STROKE / 2f,
                            center = center,
                            style = Stroke(width = INDICATOR_STROKE),
                        )
                    }
                }
            }
        }
    }
}

