package com.appactor.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.MenuAnchorType
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.invisibleToUser
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.appactor.screens.ScreenNode
import com.appactor.screens.jsonBool
import com.appactor.screens.jsonDouble
import com.appactor.screens.jsonInt
import com.appactor.screens.jsonObj
import com.appactor.screens.jsonString
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull

/**
 * Registry mapping active `TextField` names on the current screen to their [FocusRequester]
 * so blocked forward navigation can focus the first invalid field.
 */
internal class FieldFocusRegistry {
    private val requesters = LinkedHashMap<String, FocusRequester>()

    fun register(name: String, requester: FocusRequester) {
        requesters[name] = requester
    }

    fun unregister(name: String, requester: FocusRequester) {
        if (requesters[name] === requester) {
            requesters.remove(name)
        }
    }

    fun requestFocus(name: String): Boolean {
        val requester = requesters[name] ?: return false
        return runCatching {
            requester.requestFocus()
            true
        }.getOrDefault(false)
    }
}

internal val LocalFieldFocusRegistry = compositionLocalOf<FieldFocusRegistry?> { null }

@Composable
internal fun RenderTextField(
    node: ScreenNode,
    context: NodeRenderContext,
    extra: Modifier,
) {
    // Device-local FlowStateStore storage only; never emitted to telemetry or logs.
    context.session?.stateRevision
    val baseProps = node.properties
    val fieldName = baseProps["name"].jsonString().orEmpty()
    val checks = remember(node) { TextFieldChecks.fromJson(baseProps) }
    val multiline = baseProps["multiline"].jsonBool() == true && checks.inputType == "text"
    val minLines = if (multiline) (baseProps["minLines"].jsonInt() ?: 1).coerceAtLeast(1) else 1
    val maxLines = if (multiline) (baseProps["maxLines"].jsonInt() ?: Int.MAX_VALUE).coerceAtLeast(minLines) else 1
    val enabled = baseProps["enabled"].jsonBool() != false
    val placeholder = baseProps["placeholder"].jsonString()
    val a11yLabel = baseProps["accessibilityLabel"].jsonString()?.takeIf { it.isNotBlank() } ?: placeholder

    var isFocused by remember(fieldName) { mutableStateOf(false) }
    val focusRequester = remember(fieldName) { FocusRequester() }
    val focusRegistry = LocalFieldFocusRegistry.current
    if (fieldName.isNotEmpty() && focusRegistry != null) {
        DisposableEffect(fieldName, focusRegistry, focusRequester) {
            focusRegistry.register(fieldName, focusRequester)
            onDispose { focusRegistry.unregister(fieldName, focusRequester) }
        }
    }

    val storedValue = if (fieldName.isNotEmpty()) context.stateStore.getFieldAnswer(fieldName).orEmpty() else ""
    var tfv by remember(fieldName) {
        mutableStateOf(TextFieldValue(text = storedValue, selection = TextRange(storedValue.length)))
    }
    if (tfv.text != storedValue) {
        tfv = TextFieldValue(text = storedValue, selection = TextRange(storedValue.length))
    }

    val liveProblem = ScreenInputMath.fieldProblem(checks, tfv.text)
    val gateError = if (fieldName.isNotEmpty()) context.session?.fieldErrors?.get(fieldName) else null
    val hasNonEmptyText = ScreenInputMath.trimUnicodeSpaces(tfv.text).isNotEmpty()
    val showInvalidPatch = !isFocused && hasNonEmptyText && liveProblem == TextFieldProblem.INVALID
    val displayError = gateError ?: if (showInvalidPatch) {
        ScreenInputMath.fieldErrorMessage(checks, TextFieldProblem.INVALID, context.language)
    } else {
        null
    }

    val invalidPatch = baseProps["invalid"].jsonObj()
    val effectiveNode = if (showInvalidPatch && invalidPatch != null) {
        ScreenInputMath.mergeStatePatch(node, invalidPatch)
    } else {
        node
    }
    val props = effectiveNode.properties

    val fontSize = props["fontSize"].jsonDouble()?.toFloat()?.coerceAtLeast(1f) ?: 17f
    val fontWeight = FontWeight((props["fontWeight"].jsonInt() ?: 400).coerceIn(100, 900))
    val fontFamily = resolveFontFamily(props["fontFamily"].jsonString(), props["fontDesign"].jsonString())
    val textColor = SurfaceParser.resolveColor(props["color"], context.isDark)
        ?: if (context.isDark) Color.White else Color.Black
    val placeholderColor = SurfaceParser.resolveColor(baseProps["placeholderColor"], context.isDark)
        ?: if (context.isDark) Color(0x4DEBEBF5) else Color(0x4D3C3C43)

    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val keyboardOptions = resolveTextFieldKeyboardOptions(checks.inputType, multiline)
    val keyboardActions = if (!multiline) {
        KeyboardActions(
            onDone = {
                focusManager.clearFocus()
                keyboardController?.hide()
            },
        )
    } else {
        KeyboardActions.Default
    }

    val textStyle = TextStyle(
        color = textColor,
        fontSize = fontSize.sp,
        fontWeight = fontWeight,
        fontFamily = fontFamily,
        textAlign = TextAlign.Start,
    )

    val nodeInteractive = LocalNodeInteractive.current
    val fieldEnabled = enabled && nodeInteractive
    val innerPadding = SurfaceParser.padding(props["padding"]).toPaddingValues()

    Column(
        modifier = extra
            .applyParentPlacement(node, context)
            .fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        BasicTextField(
            value = tfv,
            onValueChange = { incoming ->
                if (!fieldEnabled) return@BasicTextField
                val nextValue = enforceMaxLength(previous = tfv, candidate = incoming, maxLength = checks.maxLength)
                tfv = nextValue
                if (fieldName.isNotEmpty()) {
                    if (context.session != null) {
                        context.session.setFieldValue(fieldName, nextValue.text)
                    } else {
                        context.stateStore.setFieldAnswer(fieldName, nextValue.text)
                    }
                }
            },
            enabled = fieldEnabled,
            singleLine = !multiline,
            minLines = minLines,
            maxLines = maxLines,
            textStyle = textStyle,
            cursorBrush = SolidColor(textColor),
            keyboardOptions = keyboardOptions,
            keyboardActions = keyboardActions,
            modifier = Modifier
                .fillMaxWidth()
                .focusRequester(focusRequester)
                .onFocusChanged { focusState -> isFocused = focusState.isFocused }
                // Apply inner padding inside decorationBox so the entire padded field area accepts focus/taps.
                .applyBoxDecoration(effectiveNode, context.isDark, applyInnerPadding = false)
                .then(
                    if (!nodeInteractive) {
                        @OptIn(ExperimentalComposeUiApi::class)
                        Modifier
                            .focusProperties { canFocus = false }
                            .clearAndSetSemantics { invisibleToUser() }
                    } else {
                        Modifier.semantics {
                            if (a11yLabel != null) contentDescription = a11yLabel
                            if (!enabled) disabled()
                            if (displayError != null) error(displayError)
                        }
                    },
                ),
            decorationBox = { innerTextField ->
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(innerPadding),
                ) {
                    if (tfv.text.isEmpty() && !placeholder.isNullOrEmpty()) {
                        Text(
                            text = placeholder,
                            style = textStyle.copy(color = placeholderColor),
                        )
                    }
                    innerTextField()
                }
            },
        )

        if (displayError != null && nodeInteractive) {
            Text(
                text = displayError,
                color = if (context.isDark) Color(0xFFFF453A) else Color(0xFFFF3B30),
                fontSize = 12.sp,
                modifier = Modifier.semantics {
                    liveRegion = LiveRegionMode.Assertive
                    error(displayError)
                },
            )
        }
    }
}

private fun enforceMaxLength(
    previous: TextFieldValue,
    candidate: TextFieldValue,
    maxLength: Int?,
): TextFieldValue {
    if (maxLength == null || maxLength <= 0) return candidate
    val candidateTrimmed = ScreenInputMath.trimUnicodeSpaces(candidate.text)
    if (ScreenInputMath.graphemeCount(candidateTrimmed) <= maxLength) return candidate

    val previousTrimmedLen = ScreenInputMath.graphemeCount(ScreenInputMath.trimUnicodeSpaces(previous.text))
    if (previousTrimmedLen == maxLength && previous.selection.collapsed && candidate.text.length > previous.text.length) {
        return previous
    }
    val cut = ScreenInputMath.limitGraphemes(candidateTrimmed, maxLength)
    return TextFieldValue(
        text = cut,
        selection = TextRange(candidate.selection.end.coerceIn(0, cut.length)),
    )
}

@Composable
internal fun RenderSwitch(
    node: ScreenNode,
    context: NodeRenderContext,
    extra: Modifier,
) {
    context.session?.stateRevision
    val props = node.properties
    val name = props["name"].jsonString()
    val stateVar = props["stateVar"].jsonString()
    val defaultValue = props["defaultValue"].jsonBool() == true
    val enabled = props["enabled"].jsonBool() != false
    val label = props["label"].jsonString()
    val a11yLabel = props["accessibilityLabel"].jsonString()?.takeIf { it.isNotBlank() } ?: label
    val controlKey = nodeKeyForInput(context.screenId, props, context.path)

    var localFallback by remember(controlKey) { mutableStateOf(defaultValue) }
    var localRevision by remember(controlKey) { mutableLongStateOf(0L) }
    // Read localRevision unconditionally so standalone previews recompose for bound inputs too.
    @Suppress("UNUSED_EXPRESSION")
    localRevision
    val checked: Boolean = when {
        !name.isNullOrEmpty() -> context.stateStore.getBooleanAnswer(name)
            ?: stateVar?.let { context.stateStore.getVar(it) as? Boolean }
            ?: defaultValue
        !stateVar.isNullOrEmpty() -> context.stateStore.getVar(stateVar) as? Boolean ?: defaultValue
        context.session != null -> context.session.getLocalControlValue(controlKey) as? Boolean ?: defaultValue
        else -> localFallback
    }

    val onColor = SurfaceParser.resolveColor(props["onColor"], context.isDark)
        ?: if (context.isDark) Color(0xFF0A84FF) else Color(0xFF007AFF)
    val offColor = SurfaceParser.resolveColor(props["offColor"], context.isDark)
        ?: if (context.isDark) Color(0xFF3A3A3C) else Color(0xFFD1D1D6)
    val thumbColor = SurfaceParser.resolveColor(props["thumbColor"], context.isDark) ?: Color.White
    val textColor = if (context.isDark) Color.White else Color.Black

    val onToggle: () -> Unit = {
        val (changed, next) = ScreenInputMath.toggleSwitchValue(checked, enabled)
        if (changed) {
            if (context.session != null) {
                context.session.setBooleanInput(name, stateVar, controlKey, next)
            } else {
                if (!name.isNullOrEmpty()) context.stateStore.setBooleanAnswer(name, next)
                if (!stateVar.isNullOrEmpty()) runCatching { context.stateStore.setVar(stateVar, next) }
                localFallback = next
                localRevision += 1L
            }
        }
    }

    val colors = SwitchDefaults.colors(
        checkedThumbColor = thumbColor,
        uncheckedThumbColor = thumbColor,
        checkedTrackColor = onColor,
        uncheckedTrackColor = offColor,
        disabledCheckedTrackColor = onColor.copy(alpha = 0.4f),
        disabledUncheckedTrackColor = offColor.copy(alpha = 0.5f),
        disabledCheckedThumbColor = thumbColor.copy(alpha = 0.8f),
        disabledUncheckedThumbColor = thumbColor.copy(alpha = 0.8f),
    )

    val nodeInteractive = LocalNodeInteractive.current
    val switchEnabled = enabled && nodeInteractive
    Row(
        modifier = extra
            .applyParentPlacement(node, context)
            .applyNodeFrame(node)
            .then(
                if (!nodeInteractive) {
                    @OptIn(ExperimentalComposeUiApi::class)
                    Modifier
                        .focusProperties { canFocus = false }
                        .clearAndSetSemantics { invisibleToUser() }
                } else {
                    Modifier
                        .toggleable(
                            value = checked,
                            enabled = switchEnabled,
                            role = Role.Switch,
                            onValueChange = { onToggle() },
                        )
                        .semantics(mergeDescendants = true) {
                            if (a11yLabel != null) contentDescription = a11yLabel
                            role = Role.Switch
                            if (!enabled) disabled()
                        }
                },
            ),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (!label.isNullOrEmpty()) {
            Text(
                text = label,
                color = if (enabled) textColor else textColor.copy(alpha = 0.45f),
                fontSize = 15.sp,
                modifier = Modifier.weight(1f, fill = false),
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = null,
            enabled = switchEnabled,
            colors = colors,
            modifier = Modifier.clearAndSetSemantics {},
        )
    }
}

@Composable
internal fun RenderSlider(
    node: ScreenNode,
    context: NodeRenderContext,
    extra: Modifier,
) {
    context.session?.stateRevision
    val props = node.properties
    val minVal = parseFiniteSliderBound(props["min"], 0.0) ?: return
    val maxVal = parseFiniteSliderBound(props["max"], 100.0) ?: return
    val step = parseFiniteSliderBound(props["step"], 1.0) ?: return
    if (maxVal <= minVal || step <= 0.0) return
    val rawDefault = props["defaultValue"].jsonDouble() ?: minVal
    val defaultValue = ScreenInputMath.sanitizeSliderValue(rawDefault, minVal, maxVal, step) ?: minVal
    val name = props["name"].jsonString()
    val stateVar = props["stateVar"].jsonString()
    val enabled = props["enabled"].jsonBool() != false
    val label = props["label"].jsonString()
    val a11yLabel = props["accessibilityLabel"].jsonString()?.takeIf { it.isNotBlank() } ?: label
    val controlKey = nodeKeyForInput(context.screenId, props, context.path)

    var localFallback by remember(controlKey) { mutableStateOf(defaultValue) }
    var localRevision by remember(controlKey) { mutableLongStateOf(0L) }
    // Read localRevision unconditionally so standalone previews recompose for bound inputs too.
    @Suppress("UNUSED_EXPRESSION")
    localRevision
    val rawCurrent: Double = when {
        !name.isNullOrEmpty() -> context.stateStore.getNumberAnswer(name)
            ?: stateVar?.let { (context.stateStore.getVar(it) as? Number)?.toDouble() }
            ?: defaultValue
        !stateVar.isNullOrEmpty() -> (context.stateStore.getVar(stateVar) as? Number)?.toDouble() ?: defaultValue
        context.session != null -> (context.session.getLocalControlValue(controlKey) as? Number)?.toDouble() ?: defaultValue
        else -> localFallback
    }
    val value = ScreenInputMath.sanitizeSliderValue(rawCurrent, minVal, maxVal, step) ?: defaultValue

    val writeSliderValue: (Double) -> Unit = { snapped ->
        if (context.session != null) {
            context.session.setNumberInput(name, stateVar, controlKey, snapped)
        } else {
            if (!name.isNullOrEmpty()) context.stateStore.setNumberAnswer(name, snapped)
            if (!stateVar.isNullOrEmpty()) runCatching { context.stateStore.setVar(stateVar, snapped) }
            localFallback = snapped
            localRevision += 1L
        }
    }

    val trackColor = SurfaceParser.resolveColor(props["trackColor"], context.isDark)
        ?: if (context.isDark) Color(0xFF3A3A3C) else Color(0xFFD1D1D6)
    val fillColor = SurfaceParser.resolveColor(props["fillColor"], context.isDark)
        ?: if (context.isDark) Color(0xFF0A84FF) else Color(0xFF007AFF)
    val thumbColor = SurfaceParser.resolveColor(props["thumbColor"], context.isDark) ?: Color.White
    val textColor = if (context.isDark) Color.White else Color.Black

    Column(
        modifier = extra
            .applyParentPlacement(node, context)
            .fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (!label.isNullOrEmpty()) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = label,
                    color = if (enabled) textColor else textColor.copy(alpha = 0.45f),
                    fontSize = 15.sp,
                )
                Text(
                    text = ScreenInputMath.formatCompactNumber(value),
                    color = if (enabled) textColor.copy(alpha = 0.7f) else textColor.copy(alpha = 0.35f),
                    fontSize = 13.sp,
                )
            }
        }
        // Material3 Slider automatically flips track direction under LayoutDirection.Rtl.
        // Keeping steps = 0 delegates exact step snapping & max reachability to sanitizeSliderValue.
        val nodeInteractive = LocalNodeInteractive.current
        val sliderEnabled = enabled && nodeInteractive
        Slider(
            value = value.toFloat(),
            onValueChange = { nextFloat ->
                if (!sliderEnabled) return@Slider
                val snapped = ScreenInputMath.sanitizeSliderValue(nextFloat.toDouble(), minVal, maxVal, step)
                    ?: return@Slider
                writeSliderValue(snapped)
            },
            valueRange = minVal.toFloat()..maxVal.toFloat(),
            enabled = sliderEnabled,
            colors = SliderDefaults.colors(
                thumbColor = thumbColor,
                activeTrackColor = fillColor,
                inactiveTrackColor = trackColor,
            ),
            modifier = Modifier
                .fillMaxWidth()
                .then(
                    if (!nodeInteractive) {
                        @OptIn(ExperimentalComposeUiApi::class)
                        Modifier
                            .focusProperties { canFocus = false }
                            .clearAndSetSemantics { invisibleToUser() }
                    } else {
                        Modifier.semantics {
                            if (a11yLabel != null) contentDescription = a11yLabel
                            if (!enabled) disabled()
                            setProgress { targetFloat ->
                                if (!sliderEnabled || !targetFloat.isFinite() || targetFloat == value.toFloat()) {
                                    return@setProgress false
                                }
                                val next = ScreenInputMath.stepSliderForAccessibility(
                                    current = value,
                                    target = targetFloat.toDouble(),
                                    min = minVal,
                                    max = maxVal,
                                    step = step,
                                ) ?: return@setProgress false
                                if (next == value) return@setProgress false
                                writeSliderValue(next)
                                true
                            }
                        }
                    },
                ),
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun RenderPicker(
    node: ScreenNode,
    context: NodeRenderContext,
    extra: Modifier,
) {
    context.session?.stateRevision
    val props = node.properties
    val variant = props["variant"].jsonString() ?: "menu"
    val name = props["name"].jsonString()
    val stateVar = props["stateVar"].jsonString()
    val defaultValue = props["defaultValue"].jsonString()
    val enabled = props["enabled"].jsonBool() != false
    val label = props["label"].jsonString()
    val a11yLabel = props["accessibilityLabel"].jsonString()?.takeIf { it.isNotBlank() } ?: label
    val options = remember(node) { ScreenInputMath.pickerOptionsOf(node) }
    val validValues = remember(options) { options.map { it.value }.toSet() }
    val controlKey = nodeKeyForInput(context.screenId, props, context.path)

    var localFallback by remember(controlKey) { mutableStateOf(defaultValue) }
    var localRevision by remember(controlKey) { mutableLongStateOf(0L) }
    // Read localRevision unconditionally so standalone previews recompose for bound inputs too.
    @Suppress("UNUSED_EXPRESSION")
    localRevision
    val resolvedFromStore = ScreenInputMath.resolvePickerSelection(
        options = options,
        name = name,
        stateVar = stateVar,
        defaultValue = if (name.isNullOrEmpty() && stateVar.isNullOrEmpty()) {
            val remembered = if (context.session != null) {
                context.session.getLocalControlValue(controlKey) as? String
            } else {
                localFallback
            }
            remembered?.takeIf { it in validValues } ?: defaultValue
        } else {
            defaultValue
        },
        stateStore = context.stateStore,
    )
    val selectedOption = options.firstOrNull { it.value == resolvedFromStore }

    val onSelectOption: (String) -> Unit = { optionId ->
        if (enabled && optionId in validValues) {
            if (context.session != null) {
                context.session.setPickerInput(name, stateVar, controlKey, optionId, validValues)
            } else {
                if (!name.isNullOrEmpty()) context.stateStore.setChoiceAnswer(name, listOf(optionId))
                if (!stateVar.isNullOrEmpty()) runCatching { context.stateStore.setVar(stateVar, optionId) }
                localFallback = optionId
                localRevision += 1L
            }
        }
    }

    val nodeInteractive = LocalNodeInteractive.current
    val pickerEnabled = enabled && nodeInteractive

    Column(
        modifier = extra
            .applyParentPlacement(node, context)
            .applyNodeFrame(node),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (variant == "wheel") {
            if (!label.isNullOrEmpty()) {
                Text(
                    text = label,
                    color = if (context.isDark) Color.White else Color.Black,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                )
            }
            val borderColor = if (context.isDark) Color(0xFF3A3A3C) else Color(0xFFD1D1D6)
            val scrollState = rememberScrollState()
            val optionPositions = remember(controlKey) { mutableStateMapOf<String, Pair<Int, Int>>() }
            var viewportHeightPx by remember(controlKey) { mutableIntStateOf(0) }

            LaunchedEffect(resolvedFromStore, optionPositions[resolvedFromStore], viewportHeightPx, scrollState.maxValue) {
                val selectedKey = resolvedFromStore ?: return@LaunchedEffect
                val (offsetY, itemHeight) = optionPositions[selectedKey] ?: return@LaunchedEffect
                if (viewportHeightPx <= 0 || scrollState.maxValue == Int.MAX_VALUE) return@LaunchedEffect
                val targetScroll = wheelPickerScrollTarget(
                    offsetY = offsetY,
                    itemHeight = itemHeight,
                    viewportHeight = viewportHeightPx,
                    maxScroll = scrollState.maxValue,
                )
                scrollState.scrollTo(targetScroll)
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 168.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .border(1.dp, borderColor, RoundedCornerShape(10.dp))
                    .onSizeChanged { viewportHeightPx = it.height }
                    .verticalScroll(scrollState, enabled = nodeInteractive)
                    .then(
                        if (!nodeInteractive) {
                            @OptIn(ExperimentalComposeUiApi::class)
                            Modifier
                                .focusProperties { canFocus = false }
                                .clearAndSetSemantics { invisibleToUser() }
                        } else {
                            Modifier
                                .selectableGroup()
                                .semantics {
                                    if (a11yLabel != null) contentDescription = a11yLabel
                                    if (!enabled) disabled()
                                }
                        },
                    ),
            ) {
                options.forEach { option ->
                    val isSelected = option.value == resolvedFromStore
                    val rowBg = when {
                        isSelected && context.isDark -> Color(0xFF1E3A8A)
                        isSelected -> Color(0xFFDBEAFE)
                        else -> Color.Transparent
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .onGloballyPositioned { coords ->
                                val next = coords.positionInParent().y.toInt() to coords.size.height
                                if (optionPositions[option.value] != next) {
                                    optionPositions[option.value] = next
                                }
                            }
                            .background(rowBg)
                            .then(
                                if (!nodeInteractive) {
                                    Modifier
                                } else {
                                    Modifier
                                        .selectable(
                                            selected = isSelected,
                                            enabled = pickerEnabled,
                                            role = Role.RadioButton,
                                            onClick = { onSelectOption(option.value) },
                                        )
                                        .semantics(mergeDescendants = true) {
                                            this.selected = isSelected
                                            if (!enabled) disabled()
                                        }
                                },
                            )
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = option.label,
                            color = when {
                                !enabled && context.isDark -> Color(0x66FFFFFF)
                                !enabled -> Color(0x66000000)
                                context.isDark -> Color.White
                                else -> Color.Black
                            },
                            fontSize = 15.sp,
                            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                        )
                        if (isSelected) {
                            Text(
                                text = "✓",
                                color = if (context.isDark) Color(0xFF60A5FA) else Color(0xFF2563EB),
                                fontSize = 14.sp,
                                modifier = Modifier.clearAndSetSemantics {},
                            )
                        }
                    }
                }
            }
        } else {
            var expanded by remember(controlKey) { mutableStateOf(false) }
            val palette = pickerMenuPalette(context.isDark)
            ExposedDropdownMenuBox(
                expanded = expanded && pickerEnabled,
                onExpandedChange = { if (pickerEnabled) expanded = it },
                modifier = Modifier.fillMaxWidth(),
            ) {
                OutlinedTextField(
                    value = selectedOption?.label.orEmpty(),
                    onValueChange = {},
                    readOnly = true,
                    enabled = pickerEnabled,
                    label = label?.let { { Text(it) } },
                    trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded && pickerEnabled) },
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = palette.textColor,
                        unfocusedTextColor = palette.textColor,
                        disabledTextColor = palette.disabledTextColor,
                        focusedBorderColor = palette.focusedBorderColor,
                        unfocusedBorderColor = palette.borderColor,
                        disabledBorderColor = palette.borderColor.copy(alpha = 0.5f),
                        focusedLabelColor = palette.focusedBorderColor,
                        unfocusedLabelColor = palette.labelColor,
                        disabledLabelColor = palette.disabledTextColor,
                        focusedTrailingIconColor = palette.iconColor,
                        unfocusedTrailingIconColor = palette.iconColor,
                        disabledTrailingIconColor = palette.disabledTextColor,
                        focusedContainerColor = palette.containerColor,
                        unfocusedContainerColor = palette.containerColor,
                        disabledContainerColor = palette.containerColor.copy(alpha = 0.6f),
                    ),
                    modifier = Modifier
                        .menuAnchor(MenuAnchorType.PrimaryNotEditable, enabled = pickerEnabled)
                        .fillMaxWidth()
                        .then(
                            if (!nodeInteractive) {
                                @OptIn(ExperimentalComposeUiApi::class)
                                Modifier
                                    .focusProperties { canFocus = false }
                                    .clearAndSetSemantics { invisibleToUser() }
                            } else {
                                Modifier.semantics {
                                    if (a11yLabel != null) contentDescription = a11yLabel
                                    if (!enabled) disabled()
                                }
                            },
                        ),
                )
                ExposedDropdownMenu(
                    expanded = expanded && pickerEnabled,
                    onDismissRequest = { expanded = false },
                    containerColor = palette.menuContainerColor,
                ) {
                    options.forEach { option ->
                        val isSelected = option.value == resolvedFromStore
                        DropdownMenuItem(
                            text = {
                                Text(
                                    text = option.label,
                                    color = if (isSelected) palette.selectedOptionColor else palette.textColor,
                                    fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                                )
                            },
                            colors = MenuDefaults.itemColors(
                                textColor = palette.textColor,
                                disabledTextColor = palette.disabledTextColor,
                            ),
                            onClick = {
                                expanded = false
                                onSelectOption(option.value)
                            },
                        )
                    }
                }
            }
        }
    }
}

internal data class PickerMenuPalette(
    val textColor: Color,
    val disabledTextColor: Color,
    val labelColor: Color,
    val borderColor: Color,
    val focusedBorderColor: Color,
    val iconColor: Color,
    val containerColor: Color,
    val menuContainerColor: Color,
    val selectedOptionColor: Color,
)

internal fun pickerMenuPalette(isDark: Boolean): PickerMenuPalette = if (isDark) {
    PickerMenuPalette(
        textColor = Color.White,
        disabledTextColor = Color(0x66FFFFFF),
        labelColor = Color(0xB3EBEBF5),
        borderColor = Color(0xFF3A3A3C),
        focusedBorderColor = Color(0xFF0A84FF),
        iconColor = Color(0xB3EBEBF5),
        containerColor = Color(0xFF1C1C1E),
        menuContainerColor = Color(0xFF1C1C1E),
        selectedOptionColor = Color(0xFF0A84FF),
    )
} else {
    PickerMenuPalette(
        textColor = Color.Black,
        disabledTextColor = Color(0x66000000),
        labelColor = Color(0x993C3C43),
        borderColor = Color(0xFFD1D1D6),
        focusedBorderColor = Color(0xFF007AFF),
        iconColor = Color(0x993C3C43),
        containerColor = Color.White,
        menuContainerColor = Color.White,
        selectedOptionColor = Color(0xFF007AFF),
    )
}

internal fun resolveTextFieldKeyboardOptions(
    inputType: String,
    multiline: Boolean,
): KeyboardOptions {
    val imeAction = if (multiline) ImeAction.Default else ImeAction.Done
    return when (inputType) {
        "email" -> KeyboardOptions(
            keyboardType = KeyboardType.Email,
            capitalization = KeyboardCapitalization.None,
            autoCorrectEnabled = false,
            imeAction = imeAction,
        )
        "number" -> KeyboardOptions(
            keyboardType = KeyboardType.Decimal,
            imeAction = imeAction,
        )
        else -> KeyboardOptions(imeAction = imeAction)
    }
}

internal fun wheelPickerScrollTarget(
    offsetY: Int,
    itemHeight: Int,
    viewportHeight: Int,
    maxScroll: Int,
): Int {
    if (viewportHeight <= 0 || maxScroll <= 0) return 0
    return (offsetY + itemHeight / 2 - viewportHeight / 2).coerceIn(0, maxScroll)
}

private fun parseFiniteSliderBound(
    element: JsonElement?,
    fallback: Double,
): Double? {
    if (element == null || element is JsonNull) return fallback
    return element.jsonDouble()?.takeIf { it.isFinite() }
}

private fun nodeKeyForInput(
    screenId: String,
    props: Map<String, kotlinx.serialization.json.JsonElement>,
    path: String,
): String {
    val nodeId = props["nodeId"].jsonString()?.takeIf { it.isNotEmpty() }
    return "$screenId:${nodeId ?: path}"
}
