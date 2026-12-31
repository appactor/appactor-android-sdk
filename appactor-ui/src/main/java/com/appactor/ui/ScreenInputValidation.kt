package com.appactor.ui

import android.icu.text.ListFormatter
import com.appactor.screens.ConditionAst
import com.appactor.screens.ConditionContext
import com.appactor.screens.ConditionEvaluator
import com.appactor.screens.ConditionParseResult
import com.appactor.screens.ConditionScope
import com.appactor.screens.FlowStateStore
import com.appactor.screens.MatchBranchResult
import com.appactor.screens.MatchBranchSelector
import com.appactor.screens.ResolvedScreen
import com.appactor.screens.ScreenNode
import com.appactor.screens.ScreenNodeSerializer
import com.appactor.screens.headerLeading
import com.appactor.screens.headerTrailing
import com.appactor.screens.jsonArr
import com.appactor.screens.jsonBool
import com.appactor.screens.jsonDouble
import com.appactor.screens.jsonInt
import com.appactor.screens.jsonObj
import com.appactor.screens.jsonString
import com.appactor.screens.stableIdentity
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import java.text.BreakIterator
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.round

/**
 * Validation failure category for a text field.
 */
internal enum class TextFieldProblem(val wireValue: String) {
    EMPTY("empty"),
    INVALID("invalid"),
}

/**
 * Parsed checks for a `TextField` or `field` gate.
 */
internal data class TextFieldChecks(
    val inputType: String = "text",
    val required: Boolean = false,
    val minLength: Int? = null,
    val maxLength: Int? = null,
    val min: Double? = null,
    val max: Double? = null,
) {
    val canBeInvalid: Boolean
        get() = inputType == "email" || inputType == "number" || minLength != null || maxLength != null

    companion object {
        fun fromJson(props: Map<String, JsonElement>): TextFieldChecks = TextFieldChecks(
            inputType = props["inputType"].jsonString() ?: props["type"].jsonString() ?: "text",
            required = props["required"].jsonBool() == true,
            minLength = props["minLength"].jsonInt(),
            maxLength = props["maxLength"].jsonInt(),
            min = props["min"].jsonDouble(),
            max = props["max"].jsonDouble(),
        )
    }
}

/**
 * Blocking validation issue reported by [ScreenPresentationSession.validateCurrentScreenGates].
 * Contains only metadata (`name`, `kind`, `problem`, `label`, `minAnswers`) — never typed values.
 */
internal data class ScreenGateIssue(
    val name: String,
    val kind: String,
    val problem: String,
    val label: String? = null,
    val minAnswers: Int? = null,
)

internal data class AnswerOptionMeta(
    val value: String,
    val label: String,
)

internal data class AnswerCatalogEntry(
    val kind: String,
    val select: String,
    val stateVar: String?,
    val choices: List<AnswerOptionMeta>,
)

internal object ScreenInputMath {
    private val numberRegex: Regex = Regex("^[0-9]+(?:\\.[0-9]+)?$")
    private val decimalSeparators: Set<Char> = setOf('.', ',', '\u066B')

    /**
     * Trims leading and trailing Unicode whitespace (including NBSP, NEL, and BOM).
     */
    fun trimUnicodeSpaces(text: String): String {
        var start = 0
        var end = text.length
        while (start < end && isUnicodeWhitespace(text[start])) start += 1
        while (end > start && isUnicodeWhitespace(text[end - 1])) end -= 1
        return text.substring(start, end)
    }

    private fun isUnicodeWhitespace(ch: Char): Boolean =
        ch.isWhitespace() || Character.isSpaceChar(ch) || ch == '\u0085' || ch == '\u00A0' || ch == '\uFEFF'

    /**
     * Counts user-perceived grapheme clusters.
     */
    fun graphemeCount(text: String): Int {
        if (text.isEmpty()) return 0
        val iterator = BreakIterator.getCharacterInstance(Locale.ROOT)
        iterator.setText(text)
        var count = 0
        while (iterator.next() != BreakIterator.DONE) {
            count += 1
        }
        return count
    }

    /**
     * Truncates [text] to at most [limit] user-perceived grapheme clusters.
     */
    fun limitGraphemes(text: String, limit: Int): String {
        if (limit <= 0 || text.isEmpty()) return ""
        val iterator = BreakIterator.getCharacterInstance(Locale.ROOT)
        iterator.setText(text)
        var count = 0
        var end = 0
        while (count < limit) {
            val next = iterator.next()
            if (next == BreakIterator.DONE) return text
            end = next
            count += 1
        }
        return text.substring(0, end)
    }

    /**
     * Evaluates required, type, and length/range checks against [rawValue].
     */
    fun fieldProblem(checks: TextFieldChecks, rawValue: String?): TextFieldProblem? {
        val typed = trimUnicodeSpaces(rawValue.orEmpty())
        if (typed.isEmpty()) {
            return if (checks.required) TextFieldProblem.EMPTY else null
        }

        if (checks.inputType == "number") {
            val parsed = parseFieldNumber(typed) ?: return TextFieldProblem.INVALID
            return if (isOutside(parsed, checks.min, checks.max)) TextFieldProblem.INVALID else null
        }

        if (checks.inputType == "email" && !isValidLooseEmail(typed)) {
            return TextFieldProblem.INVALID
        }

        val minLen = checks.minLength
        val maxLen = checks.maxLength
        if (minLen == null && maxLen == null) return null
        val len = graphemeCount(typed)
        return if (isOutside(len.toDouble(), minLen?.toDouble(), maxLen?.toDouble())) {
            TextFieldProblem.INVALID
        } else {
            null
        }
    }

    /**
     * Matches `^[^\p{White_Space}@]+@[^\p{White_Space}@.]+(?:\.[^\p{White_Space}@.]+)+$`.
     */
    private fun isValidLooseEmail(value: String): Boolean {
        if (value.any { isUnicodeWhitespace(it) }) return false
        val atIndex = value.indexOf('@')
        if (atIndex <= 0 || atIndex != value.lastIndexOf('@') || atIndex == value.lastIndex) return false
        val domain = value.substring(atIndex + 1)
        val parts = domain.split('.')
        return parts.size >= 2 && parts.all { it.isNotEmpty() }
    }

    /**
     * Accepts decimal digits in any Unicode script (`Nd`, e.g. Arabic `٢٠`, Persian `۲۰`)
     * and decimal separators `.`, `,`, `\u066B`. Rejects signs and trailing/leading separators.
     */
    private fun parseFieldNumber(typed: String): Double? {
        val ascii = StringBuilder(typed.length)
        var i = 0
        while (i < typed.length) {
            val cp = typed.codePointAt(i)
            val charCount = Character.charCount(cp)
            val digitType = Character.getType(cp)
            if (digitType == Character.DECIMAL_DIGIT_NUMBER.toInt()) {
                val digit = Character.digit(cp, 10)
                if (digit !in 0..9) return null
                ascii.append(('0'.code + digit).toChar())
            } else if (charCount == 1 && typed[i] in decimalSeparators) {
                ascii.append('.')
            } else {
                return null
            }
            i += charCount
        }
        val normalized = ascii.toString()
        if (!numberRegex.matches(normalized)) return null
        val number = normalized.toDoubleOrNull() ?: return null
        return if (number.isFinite()) number else null
    }

    private fun isOutside(value: Double, low: Double?, high: Double?): Boolean =
        (low != null && value < low) || (high != null && value > high)

    fun fieldErrorMessage(
        checks: TextFieldChecks,
        problem: TextFieldProblem,
        language: String = "en",
    ): String {
        val strings = ScreenLocalizedStrings.tableFor(language)
        return when (problem) {
            TextFieldProblem.EMPTY -> strings.fieldRequired
            TextFieldProblem.INVALID -> when {
                checks.inputType == "email" -> strings.invalidEmail
                checks.inputType == "number" && checks.min != null && checks.max != null ->
                    strings.invalidNumberRange
                        .replace("{min}", formatCompactNumber(checks.min))
                        .replace("{max}", formatCompactNumber(checks.max))
                checks.inputType == "number" && checks.min != null ->
                    strings.invalidNumberMin.replace("{min}", formatCompactNumber(checks.min))
                checks.inputType == "number" && checks.max != null ->
                    strings.invalidNumberMax.replace("{max}", formatCompactNumber(checks.max))
                checks.inputType == "number" -> strings.invalidNumber
                checks.minLength != null && checks.maxLength != null ->
                    strings.invalidLengthRange
                        .replace("{min}", checks.minLength.toString())
                        .replace("{max}", checks.maxLength.toString())
                checks.minLength != null ->
                    strings.invalidLengthMin.replace("{min}", checks.minLength.toString())
                checks.maxLength != null ->
                    strings.invalidLengthMax.replace("{max}", checks.maxLength.toString())
                else -> strings.invalidValue
            }
        }
    }

    fun choiceErrorMessage(minAnswers: Int, language: String = "en"): String {
        val strings = ScreenLocalizedStrings.tableFor(language)
        return if (minAnswers > 1) {
            strings.choiceMinMultiple.replace("{min}", minAnswers.toString())
        } else {
            strings.choiceMinSingle
        }
    }

    fun formatCompactNumber(value: Double): String =
        if (value % 1.0 == 0.0 && abs(value) < 1e15) value.toLong().toString() else value.toString()

    // ---- ChoiceGroup helpers ----

    fun choiceValuesOf(groupNode: ScreenNode): List<String> =
        groupNode.children
            .filter { it.type == "Choice" }
            .mapNotNull { it.properties["value"].jsonString() }

    fun choiceDefaultsOf(groupNode: ScreenNode): List<String> =
        groupNode.properties["default"].jsonArr()?.mapNotNull { it.jsonString() }
            ?: groupNode.children.mapNotNull { child ->
                if (child.type != "Choice" || child.properties["selectedByDefault"].jsonBool() != true) return@mapNotNull null
                child.properties["value"].jsonString()?.takeIf { it.isNotEmpty() }
            }

    /**
     * Resolves drawn selection strictly filtered against current option [validValues].
     * For single-select groups, enforces precedence: `stored > valid state[stateVar] > defaults`.
     */
    fun resolveChoiceAnswer(
        stored: List<String>?,
        defaults: List<String>,
        validValues: List<String>,
        selectMode: String,
        maxSelected: Int?,
        stateVarValue: String? = null,
    ): List<String> {
        val validSet = validValues.toSet()
        val source = when {
            stored != null -> stored
            selectMode == "one" && stateVarValue != null && stateVarValue in validSet -> listOf(stateVarValue)
            else -> defaults
        }
        val filtered = source.filter { it in validSet }.distinct()
        return when {
            selectMode == "one" -> filtered.take(1)
            maxSelected != null && maxSelected > 0 -> filtered.take(maxSelected)
            else -> filtered
        }
    }

    /**
     * Returns the updated selection list after tapping [tappedValue].
     */
    fun choiceAnswerAfterTap(
        selectMode: String,
        current: List<String>,
        tappedValue: String,
        maxSelected: Int?,
    ): List<String> {
        if (selectMode == "one") return listOf(tappedValue)
        if (tappedValue in current) return current.filterNot { it == tappedValue }
        if (maxSelected != null && maxSelected > 0 && current.size >= maxSelected) return current
        return current + tappedValue
    }

    // ---- Switch helper ----

    /**
     * Toggles [current] only when [enabled] is `true`, returning `(changed, nextValue)`.
     */
    fun toggleSwitchValue(current: Boolean, enabled: Boolean): Pair<Boolean, Boolean> =
        if (!enabled) false to current else true to !current

    // ---- Slider helpers ----

    private fun normalizeZero(value: Double): Double = if (value == 0.0) 0.0 else value

    private fun decimalPlaces(value: Double): Int {
        if (!value.isFinite()) return 0
        val text = value.toString()
        val expIndex = text.indexOfFirst { it == 'e' || it == 'E' }
        if (expIndex != -1) {
            val mantissa = text.substring(0, expIndex)
            val exp = text.substring(expIndex + 1).toIntOrNull() ?: 0
            val dot = mantissa.indexOf('.')
            val frac = if (dot == -1) 0 else mantissa.length - dot - 1
            return max(0, frac - exp)
        }
        val dot = text.indexOf('.')
        if (dot == -1) return 0
        val fracPart = text.substring(dot + 1).trimEnd('0')
        return fracPart.length
    }

    private fun roundPrecision(value: Double, places: Int): Double {
        if (!value.isFinite() || places <= 0 || places > 15) return normalizeZero(value)
        val factor = 10.0.pow(places)
        if (!factor.isFinite()) return normalizeZero(value)
        return normalizeZero(round(value * factor) / factor)
    }

    /**
     * Rejects NaN, infinity, inverted bounds, or non-positive step (`null`), and otherwise
     * clamps/snaps [raw] to `[min, max]` so
     * endpoints remain reachable even when `max - min` is not a multiple of `step`.
     */
    fun sanitizeSliderValue(
        raw: Double,
        min: Double,
        max: Double,
        step: Double,
    ): Double? {
        if (!raw.isFinite() || !min.isFinite() || !max.isFinite() || !step.isFinite()) return null
        if (max <= min || step <= 0.0) return null
        if (raw <= min) return normalizeZero(min)
        if (raw >= max) return normalizeZero(max)

        val span = max - min
        if (!span.isFinite()) return normalizeZero(raw)
        if (step >= span) {
            return normalizeZero(if (raw >= min + span / 2.0) max else min)
        }

        val places = maxOf(decimalPlaces(min), decimalPlaces(max), decimalPlaces(step))
        // Nonnegative step index uses half-up rounding for consistent cross-platform snapping.
        val index = floor((raw - min) / step + 0.5)
        val snapped = roundPrecision(min + index * step, places)
        if (snapped <= min) return normalizeZero(min)
        if (snapped >= max) return normalizeZero(max)

        // Trailing partial interval: snap upper half directly to max so max is always reachable.
        if (raw > snapped && roundPrecision(snapped + step, places) > max && raw >= (snapped + max) / 2.0) {
            return normalizeZero(max)
        }
        return snapped
    }

    /**
     * Resolves TalkBack `setProgress` requests on stepped sliders so small default increments
     * (e.g. +0.5 on step=3) advance/retreat to the adjacent valid grid value, including a partial
     * trailing `max` endpoint (e.g. 0 -> 3 -> 6 -> 9 -> 10 -> 9 -> 6).
     */
    fun stepSliderForAccessibility(
        current: Double,
        target: Double,
        min: Double,
        max: Double,
        step: Double,
    ): Double? {
        val snappedCurrent = sanitizeSliderValue(current, min, max, step) ?: return null
        if (!target.isFinite()) return null
        val snappedTarget = sanitizeSliderValue(target, min, max, step) ?: return null
        if (snappedTarget != snappedCurrent) return snappedTarget

        val places = maxOf(decimalPlaces(min), decimalPlaces(max), decimalPlaces(step))
        val ratio = (snappedCurrent - min) / step
        return when {
            target > snappedCurrent && snappedCurrent < max -> {
                val nextIndex = floor(ratio + 1e-9) + 1.0
                val candidate = roundPrecision(min + nextIndex * step, places)
                if (candidate >= max) normalizeZero(max) else candidate
            }
            target < snappedCurrent && snappedCurrent > min -> {
                val prevIndex = ceil(ratio - 1e-9) - 1.0
                val candidate = roundPrecision(min + prevIndex * step, places)
                if (candidate <= min) normalizeZero(min) else candidate
            }
            else -> snappedCurrent
        }
    }

    fun sliderProgressFraction(value: Double, min: Double, max: Double): Double {
        if (!value.isFinite() || !min.isFinite() || !max.isFinite() || max <= min) return 0.0
        if (value <= min) return 0.0
        if (value >= max) return 1.0
        return normalizeZero((value - min) / (max - min))
    }

    fun sliderValueFromVisualFraction(
        visualFraction: Double,
        min: Double,
        max: Double,
        step: Double,
        isRtl: Boolean,
    ): Double? {
        if (!visualFraction.isFinite()) return null
        val clamped = visualFraction.coerceIn(0.0, 1.0)
        val logical = if (isRtl) 1.0 - clamped else clamped
        if (logical == 0.0) return sanitizeSliderValue(min, min, max, step)
        if (logical == 1.0) return sanitizeSliderValue(max, min, max, step)
        return sanitizeSliderValue(min + logical * (max - min), min, max, step)
    }

    // ---- Picker helpers ----

    internal data class PickerOption(
        val value: String,
        val label: String,
    )

    fun pickerOptionsOf(pickerNode: ScreenNode): List<PickerOption> {
        val fromProp = pickerNode.properties["options"].jsonArr()?.mapNotNull { elem ->
            val obj = elem.jsonObj() ?: return@mapNotNull null
            val value = obj["value"].jsonString()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val label = obj["label"].jsonString() ?: value
            PickerOption(value = value, label = label)
        }
        if (!fromProp.isNullOrEmpty()) return fromProp
        return pickerNode.children
            .filter { it.type == "PickerOption" }
            .mapNotNull { child ->
                val value = child.properties["value"].jsonString()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                val label = child.properties["label"].jsonString() ?: value
                PickerOption(value = value, label = label)
            }
    }

    /**
     * Resolves active selection strictly by stable option ID (`value`), never label or index.
     */
    fun resolvePickerSelection(
        options: List<PickerOption>,
        name: String?,
        stateVar: String?,
        defaultValue: String?,
        stateStore: FlowStateStore,
    ): String? {
        if (options.isEmpty()) return null
        val valid = options.map { it.value }.toSet()
        val fallback = defaultValue?.takeIf { it in valid } ?: options.first().value

        if (!name.isNullOrEmpty()) {
            val storedAnswer = stateStore.getChoiceAnswer(name)?.firstOrNull()
            if (storedAnswer != null && storedAnswer in valid) return storedAnswer
        }
        if (!stateVar.isNullOrEmpty()) {
            val storedVar = stateStore.getVar(stateVar) as? String
            if (storedVar != null && storedVar in valid) return storedVar
        }
        return fallback
    }

    // ---- Answer catalog, formatting & live answer context ----

    fun buildAnswerCatalog(screens: List<ResolvedScreen>): Map<String, AnswerCatalogEntry> {
        val catalog = LinkedHashMap<String, AnswerCatalogEntry>()

        fun visit(node: ScreenNode?) {
            if (node == null) return
            when (node.type) {
                "ChoiceGroup" -> {
                    val name = node.properties["name"].jsonString()
                    if (!name.isNullOrEmpty() && !catalog.containsKey(name)) {
                        val select = if (node.properties["select"].jsonString() == "many") "many" else "one"
                        val stateVar = node.properties["stateVar"].jsonString()?.takeIf { it.isNotEmpty() }
                        val choices = node.children
                            .filter { it.type == "Choice" }
                            .mapNotNull { choice ->
                                val value = choice.properties["value"].jsonString()?.takeIf { it.isNotEmpty() }
                                    ?: return@mapNotNull null
                                val label = choice.properties["label"].jsonString()?.takeIf { it.isNotEmpty() } ?: value
                                AnswerOptionMeta(value = value, label = label)
                            }
                        catalog[name] = AnswerCatalogEntry(
                            kind = "choice",
                            select = select,
                            stateVar = stateVar,
                            choices = choices,
                        )
                    }
                    node.children.forEach(::visit)
                }
                "Picker" -> {
                    val name = node.properties["name"].jsonString()
                    if (!name.isNullOrEmpty() && !catalog.containsKey(name)) {
                        val stateVar = node.properties["stateVar"].jsonString()?.takeIf { it.isNotEmpty() }
                        val options = pickerOptionsOf(node).map {
                            AnswerOptionMeta(value = it.value, label = it.label.ifEmpty { it.value })
                        }
                        catalog[name] = AnswerCatalogEntry(
                            kind = "picker",
                            select = "one",
                            stateVar = stateVar,
                            choices = options,
                        )
                    }
                }
                "Match" -> {
                    node.properties["cases"].jsonArr()?.forEach { branch ->
                        branch.jsonObj()?.get("child").jsonObj()
                            ?.takeIf { it["type"].jsonString() != null }
                            ?.let { visit(ScreenNodeSerializer.decodeObject(it)) }
                    }
                    node.properties["default"].jsonObj()
                        ?.takeIf { it["type"].jsonString() != null }
                        ?.let { visit(ScreenNodeSerializer.decodeObject(it)) }
                }
                else -> {
                    visit(node.child)
                    node.children.forEach(::visit)
                }
            }
        }

        for (screen in screens) {
            visit(screen.header?.child)
            visit(screen.body?.child)
            visit(screen.footer?.child)
        }
        return catalog
    }

    fun includesAnswerKeysOf(screens: List<ResolvedScreen>): Set<String> {
        val keys = LinkedHashSet<String>()

        fun walkAst(ast: ConditionAst?) {
            when (ast) {
                is ConditionAst.Unary -> walkAst(ast.operand)
                is ConditionAst.Binary -> {
                    if (ast.operator == "includes") {
                        val left = ast.left
                        if (left is ConditionAst.Selector && left.scope == ConditionScope.ANSWER) {
                            keys.add(left.key)
                        }
                    } else {
                        walkAst(ast.left)
                        walkAst(ast.right)
                    }
                }
                else -> Unit
            }
        }

        fun scanExpr(exprElem: JsonElement?, whenStr: String?) {
            val fromJson = ConditionEvaluator.astFromJson(exprElem)
            if (fromJson != null) {
                walkAst(fromJson)
                return
            }
            if (!whenStr.isNullOrBlank()) {
                val parsed = ConditionEvaluator.parseConditionExpr(whenStr)
                if (parsed is ConditionParseResult.Success) {
                    walkAst(parsed.ast)
                }
            }
        }

        fun scanRoutes(action: JsonObject?) {
            val routes = action?.get("routes").jsonArr() ?: return
            for (routeElem in routes) {
                val conds = routeElem.jsonObj()?.get("when").jsonArr() ?: continue
                for (condElem in conds) {
                    val condObj = condElem.jsonObj() ?: continue
                    if (condObj["kind"].jsonString() == "expr") {
                        scanExpr(condObj["expr"], condObj["when"].jsonString())
                    }
                }
            }
        }

        fun visit(node: ScreenNode?) {
            if (node == null) return
            if (node.type == "Match") {
                node.properties["cases"].jsonArr()?.forEach { branchElem ->
                    val branchObj = branchElem.jsonObj() ?: return@forEach
                    scanExpr(branchObj["expr"], branchObj["when"].jsonString())
                    branchObj["child"].jsonObj()?.takeIf { it["type"].jsonString() != null }?.let {
                        visit(ScreenNodeSerializer.decodeObject(it))
                    }
                }
                node.properties["default"].jsonObj()?.takeIf { it["type"].jsonString() != null }?.let {
                    visit(ScreenNodeSerializer.decodeObject(it))
                }
                return
            }
            scanRoutes(node.properties["onTap"].jsonObj())
            scanRoutes(node.properties["advance"].jsonObj())
            visit(node.child)
            node.children.forEach(::visit)
        }

        for (screen in screens) {
            visit(screen.header?.child)
            visit(screen.header?.headerLeading())
            visit(screen.header?.headerTrailing())
            visit(screen.body?.child)
            visit(screen.footer?.child)
            scanRoutes(screen.autoNavigate?.action)
        }
        return keys
    }

    fun formatConjunctionList(
        items: List<String>,
        language: String = "en-US",
    ): String? {
        if (items.isEmpty()) return null
        if (items.size == 1) return items[0]
        val locale = Locale.forLanguageTag(language.ifBlank { "en-US" })
        return runCatching {
            ListFormatter.getInstance(locale).format(items)
        }.getOrElse {
            runCatching {
                ListFormatter.getInstance(Locale.US).format(items)
            }.getOrElse {
                items.joinToString(", ")
            }
        }
    }

    fun formatAnswerDisplay(
        raw: Any?,
        meta: AnswerCatalogEntry? = null,
        language: String = "en-US",
    ): String? {
        if (raw == null) return null

        if (meta?.kind == "choice") {
            val selected = when (raw) {
                is List<*> -> raw.filterIsInstance<String>().filter { it.isNotEmpty() }
                is String -> if (raw.isNotEmpty()) listOf(raw) else emptyList()
                else -> emptyList()
            }
            if (selected.isEmpty()) return null
            val chosen = selected.toSet()
            val labels = ArrayList<String>(selected.size)
            for (option in meta.choices) {
                if (option.value in chosen) {
                    labels.add(option.label.ifEmpty { option.value })
                }
            }
            if (labels.isEmpty()) return null
            return if (meta.select == "many") formatConjunctionList(labels, language) else labels[0]
        }

        if (meta?.kind == "picker") {
            val value = when (raw) {
                is String -> raw
                is List<*> -> raw.filterIsInstance<String>().firstOrNull()
                else -> null
            } ?: return null
            val trimmed = trimUnicodeSpaces(value)
            if (trimmed.isEmpty()) return null
            val found = meta.choices.firstOrNull { it.value == value }
            return found?.label?.ifEmpty { found.value } ?: trimmed
        }

        if (raw is List<*>) {
            val items = raw.filterIsInstance<String>()
                .map { trimUnicodeSpaces(it) }
                .filter { it.isNotEmpty() }
                .distinct()
            return formatConjunctionList(items, language)
        }

        return when (raw) {
            is String -> trimUnicodeSpaces(raw).ifEmpty { null }
            is Number -> {
                val d = raw.toDouble()
                if (!d.isFinite()) null else TextSegmentResolver.stringifyStateValue(if (d == 0.0) 0.0 else d)
            }
            is Boolean -> if (raw) "true" else "false"
            else -> null
        }
    }

    private fun resolvedSwitchValue(node: ScreenNode, stateStore: FlowStateStore): Boolean {
        val props = node.properties
        val name = props["name"].jsonString()
        val stateVar = props["stateVar"].jsonString()
        val defaultValue = props["defaultValue"].jsonBool() == true
        return when {
            !name.isNullOrEmpty() -> stateStore.getBooleanAnswer(name)
                ?: stateVar?.let { stateStore.getVar(it) as? Boolean }
                ?: defaultValue
            !stateVar.isNullOrEmpty() -> stateStore.getVar(stateVar) as? Boolean ?: defaultValue
            else -> defaultValue
        }
    }

    private fun resolvedSliderValue(node: ScreenNode, stateStore: FlowStateStore): Double? {
        val props = node.properties
        val minElem = props["min"]
        val minVal = if (minElem == null || minElem is JsonNull) 0.0 else minElem.jsonDouble() ?: return null
        val maxElem = props["max"]
        val maxVal = if (maxElem == null || maxElem is JsonNull) 100.0 else maxElem.jsonDouble() ?: return null
        val stepElem = props["step"]
        val step = if (stepElem == null || stepElem is JsonNull) 1.0 else stepElem.jsonDouble() ?: return null
        if (maxVal <= minVal || step <= 0.0) return null
        val name = props["name"].jsonString()
        val stateVar = props["stateVar"].jsonString()
        val rawDefault = props["defaultValue"].jsonDouble() ?: minVal
        val rawCurrent = when {
            !name.isNullOrEmpty() -> stateStore.getNumberAnswer(name)
                ?: stateVar?.let { (stateStore.getVar(it) as? Number)?.toDouble() }
                ?: rawDefault
            !stateVar.isNullOrEmpty() -> (stateStore.getVar(stateVar) as? Number)?.toDouble() ?: rawDefault
            else -> rawDefault
        }
        return sanitizeSliderValue(rawCurrent, minVal, maxVal, step)
            ?: sanitizeSliderValue(rawDefault, minVal, maxVal, step)
            ?: minVal
    }

    /**
     * Builds the live `answer` condition scope map from persisted [stateStore] answers plus
     * active drawn `ChoiceGroup`, `Picker`, `Switch`, and snapped `Slider` defaults on [screen].
     */
    fun buildAnswerScopeMap(
        screen: ResolvedScreen?,
        stateStore: FlowStateStore,
        baseContext: ConditionContext,
        answerCatalog: Map<String, AnswerCatalogEntry>,
        includesAnswerKeys: Set<String>,
        isAccordionExpanded: (String, Boolean) -> Boolean = { key, def ->
            stateStore.isAccordionExpanded(key) ?: def
        },
    ): Map<String, Any?> {
        val map = LinkedHashMap<String, Any?>()
        for ((name, value) in stateStore.snapshotBooleanAnswers()) {
            map[name] = value
        }
        for ((name, value) in stateStore.snapshotNumberAnswers()) {
            map[name] = value
        }
        for ((name, value) in stateStore.snapshotFieldAnswers()) {
            map[name] = value
        }
        for ((name, values) in stateStore.snapshotChoiceAnswers()) {
            val meta = answerCatalog[name]
            when {
                (meta?.kind == "choice" && meta.select == "many") || name in includesAnswerKeys -> {
                    map[name] = values.toList()
                }
                meta?.kind == "choice" && meta.select == "one" -> {
                    if (values.isNotEmpty()) map[name] = values[0] else map.remove(name)
                }
                meta?.kind == "picker" -> {
                    if (values.isNotEmpty()) map[name] = values[0] else map.remove(name)
                }
                else -> {
                    map[name] = if (values.size == 1) values[0] else values.toList()
                }
            }
        }

        if (screen == null) return map

        val gateDefaultsByName = screen.gates
            .filter { it["kind"].jsonString() == "choice" }
            .mapNotNull { gate ->
                val name = gate["name"].jsonString()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                val defs = gate["default"].jsonArr()?.mapNotNull { it.jsonString() } ?: return@mapNotNull null
                name to defs
            }
            .toMap()

        val storedMap = LinkedHashMap(map)

        fun overlayDrawn(targetMap: LinkedHashMap<String, Any?>, evalContext: ConditionContext): Boolean {
            var changed = false
            val seen = HashSet<String>()

            fun putIfChanged(key: String, value: Any?) {
                if (!targetMap.containsKey(key) || targetMap[key] != value) {
                    targetMap[key] = value
                    changed = true
                }
            }

            fun visit(node: ScreenNode?, path: String) {
                if (node == null) return
                when (node.type) {
                    "Match" -> {
                        val selected = MatchBranchSelector.selectMatchBranch(node, evalContext)
                        val branchChild = when (selected) {
                            is MatchBranchResult.Case -> selected.child
                            is MatchBranchResult.Default -> selected.child
                            null -> null
                        }
                        visit(branchChild, "$path.match")
                    }
                    "Accordion" -> {
                        val enabled = node.properties["enabled"].jsonBool() != false
                        if (!enabled) {
                            val key = node.stableIdentity(screen.id, path)
                            val defaultExp = node.properties["defaultExpanded"].jsonBool() == true
                            if (!isAccordionExpanded(key, defaultExp)) return
                        }
                        visit(node.child, "$path.accordionBody")
                    }
                    "ChoiceGroup" -> {
                        val name = node.properties["name"].jsonString()
                        if (!name.isNullOrEmpty() && seen.add("choice:$name")) {
                            val selectMode = node.properties["select"].jsonString() ?: "one"
                            val stateVar = if (selectMode == "one") {
                                node.properties["stateVar"].jsonString()?.takeIf { it.isNotEmpty() }
                            } else {
                                null
                            }
                            val defaults = choiceDefaultsOf(node).ifEmpty { gateDefaultsByName[name].orEmpty() }
                            val chosen = resolveChoiceAnswer(
                                stored = stateStore.getChoiceAnswer(name),
                                defaults = defaults,
                                validValues = choiceValuesOf(node),
                                selectMode = selectMode,
                                maxSelected = node.properties["maxSelected"].jsonInt(),
                                stateVarValue = stateVar?.let { stateStore.getVar(it) as? String },
                            )
                            if (selectMode == "many" || name in includesAnswerKeys) {
                                putIfChanged(name, chosen)
                            } else if (chosen.isNotEmpty()) {
                                putIfChanged(name, chosen[0])
                            } else if (targetMap.remove(name) != null) {
                                changed = true
                            }
                        }
                        node.children.forEachIndexed { idx, child -> visit(child, "$path[$idx]") }
                    }
                    "Picker" -> {
                        val name = node.properties["name"].jsonString()
                        if (!name.isNullOrEmpty() && seen.add("picker:$name")) {
                            val chosen = resolvePickerSelection(
                                options = pickerOptionsOf(node),
                                name = name,
                                stateVar = node.properties["stateVar"].jsonString(),
                                defaultValue = node.properties["defaultValue"].jsonString(),
                                stateStore = stateStore,
                            )
                            if (chosen != null) putIfChanged(name, chosen)
                        }
                    }
                    "Switch" -> {
                        val name = node.properties["name"].jsonString()
                        if (!name.isNullOrEmpty() && seen.add("switch:$name")) {
                            putIfChanged(name, resolvedSwitchValue(node, stateStore))
                        }
                    }
                    "Slider" -> {
                        val name = node.properties["name"].jsonString()
                        if (!name.isNullOrEmpty() && seen.add("slider:$name")) {
                            resolvedSliderValue(node, stateStore)?.let { putIfChanged(name, it) }
                        }
                    }
                    else -> {
                        visit(node.child, "$path.child")
                        node.children.forEachIndexed { idx, child -> visit(child, "$path[$idx]") }
                    }
                }
            }

            visit(screen.header?.child, "header")
            visit(screen.body?.child, "body")
            visit(screen.footer?.child, "footer")
            return changed
        }

        val pass1Ctx = baseContext.copy(answer = map)
        if (overlayDrawn(map, pass1Ctx)) {
            val pass2Map = LinkedHashMap(storedMap)
            overlayDrawn(pass2Map, baseContext.copy(answer = LinkedHashMap(map)))
            return pass2Map
        }
        return map
    }

    // ---- Active screen defaults & gate evaluation ----

    /**
     * Syncs active single-select `ChoiceGroup.stateVar` bindings on [screen] into [stateStore]
     * without persisting untouched default answers into `stateStore`.
     */
    fun syncActiveChoiceGroupStateVars(
        screen: ResolvedScreen?,
        stateStore: FlowStateStore,
        conditionContextProvider: () -> ConditionContext,
        isAccordionExpanded: (String, Boolean) -> Boolean = { key, def ->
            stateStore.isAccordionExpanded(key) ?: def
        },
    ) {
        if (screen == null) return
        val gateDefaultsByName = screen.gates
            .filter { it["kind"].jsonString() == "choice" }
            .mapNotNull { gate ->
                val name = gate["name"].jsonString()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                val defs = gate["default"].jsonArr()?.mapNotNull { it.jsonString() } ?: return@mapNotNull null
                name to defs
            }
            .toMap()

        for (pass in 0 until 2) {
            val conditionContext = conditionContextProvider()
            var changed = false
            val seen = HashSet<String>()

            fun visit(node: ScreenNode?, path: String) {
                if (node == null) return
                when (node.type) {
                    "Match" -> {
                        val selected = MatchBranchSelector.selectMatchBranch(node, conditionContext)
                        val branchChild = when (selected) {
                            is MatchBranchResult.Case -> selected.child
                            is MatchBranchResult.Default -> selected.child
                            null -> null
                        }
                        visit(branchChild, "$path.match")
                    }
                    "Accordion" -> {
                        val enabled = node.properties["enabled"].jsonBool() != false
                        if (!enabled) {
                            val key = node.stableIdentity(screen.id, path)
                            val defaultExp = node.properties["defaultExpanded"].jsonBool() == true
                            if (!isAccordionExpanded(key, defaultExp)) return
                        }
                        visit(node.child, "$path.accordionBody")
                    }
                    "ChoiceGroup" -> {
                        val name = node.properties["name"].jsonString()
                        val selectMode = node.properties["select"].jsonString() ?: "one"
                        val stateVar = if (selectMode == "one") {
                            node.properties["stateVar"].jsonString()?.takeIf { it.isNotEmpty() }
                        } else {
                            null
                        }
                        if (!name.isNullOrEmpty() && seen.add(name) && stateVar != null) {
                            val defaults = choiceDefaultsOf(node).ifEmpty { gateDefaultsByName[name].orEmpty() }
                            val resolved = resolveChoiceAnswer(
                                stored = stateStore.getChoiceAnswer(name),
                                defaults = defaults,
                                validValues = choiceValuesOf(node),
                                selectMode = selectMode,
                                maxSelected = node.properties["maxSelected"].jsonInt(),
                                stateVarValue = stateStore.getVar(stateVar) as? String,
                            )
                            if (resolved.size == 1 && stateStore.getVar(stateVar) != resolved[0]) {
                                if (runCatching { stateStore.setVar(stateVar, resolved[0]) }.isSuccess) {
                                    changed = true
                                }
                            }
                        }
                        node.children.forEachIndexed { idx, child -> visit(child, "$path[$idx]") }
                    }
                    else -> {
                        visit(node.child, "$path.child")
                        node.children.forEachIndexed { idx, child -> visit(child, "$path[$idx]") }
                    }
                }
            }

            visit(screen.header?.child, "header")
            visit(screen.body?.child, "body")
            visit(screen.footer?.child, "footer")
            if (!changed) break
        }
    }

    /**
     * Persists displayed `ChoiceGroup` (with `stateVar` sync), `Picker`, and optionally `Switch`/`Slider`
     * defaults for the active screen (respecting active `<Match>` branches) without overwriting any
     * prior user edits or explicit empty choices.
     */
    fun persistDisplayedDefaults(
        screen: ResolvedScreen?,
        stateStore: FlowStateStore,
        conditionContext: ConditionContext,
        persistScalars: Boolean = false,
        isAccordionExpanded: (String, Boolean) -> Boolean = { key, def ->
            stateStore.isAccordionExpanded(key) ?: def
        },
    ) {
        if (screen == null) return
        val gateDefaultsByName = screen.gates
            .filter { it["kind"].jsonString() == "choice" }
            .mapNotNull { gate ->
                val name = gate["name"].jsonString()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                val defs = gate["default"].jsonArr()?.mapNotNull { it.jsonString() } ?: return@mapNotNull null
                name to defs
            }
            .toMap()

        fun visit(node: ScreenNode?, path: String) {
            if (node == null) return
            when (node.type) {
                "Match" -> {
                    val selected = MatchBranchSelector.selectMatchBranch(node, conditionContext)
                    val branchChild = when (selected) {
                        is MatchBranchResult.Case -> selected.child
                        is MatchBranchResult.Default -> selected.child
                        null -> null
                    }
                    visit(branchChild, "$path.match")
                }
                "Accordion" -> {
                    val enabled = node.properties["enabled"].jsonBool() != false
                    if (!enabled) {
                        val key = node.stableIdentity(screen.id, path)
                        val defaultExp = node.properties["defaultExpanded"].jsonBool() == true
                        if (!isAccordionExpanded(key, defaultExp)) return
                    }
                    visit(node.child, "$path.accordionBody")
                }
                "ChoiceGroup" -> {
                    val name = node.properties["name"].jsonString()
                    val selectMode = node.properties["select"].jsonString() ?: "one"
                    val stateVar = if (selectMode == "one") {
                        node.properties["stateVar"].jsonString()?.takeIf { it.isNotEmpty() }
                    } else {
                        null
                    }
                    if (!name.isNullOrEmpty()) {
                        val stored = stateStore.getChoiceAnswer(name)
                        val defaults = choiceDefaultsOf(node).ifEmpty { gateDefaultsByName[name].orEmpty() }
                        val resolved = resolveChoiceAnswer(
                            stored = stored,
                            defaults = defaults,
                            validValues = choiceValuesOf(node),
                            selectMode = selectMode,
                            maxSelected = node.properties["maxSelected"].jsonInt(),
                            stateVarValue = stateVar?.let { stateStore.getVar(it) as? String },
                        )
                        if (stored == null && resolved.isNotEmpty()) {
                            stateStore.setChoiceAnswer(name, resolved)
                        }
                        if (stateVar != null && resolved.size == 1) {
                            if (stateStore.getVar(stateVar) != resolved[0]) {
                                runCatching { stateStore.setVar(stateVar, resolved[0]) }
                            }
                        }
                    }
                    node.children.forEachIndexed { idx, child -> visit(child, "$path[$idx]") }
                }
                "Picker" -> {
                    if (node.properties["enabled"].jsonBool() == false) return
                    val name = node.properties["name"].jsonString()
                    val stateVar = node.properties["stateVar"].jsonString()
                    val options = pickerOptionsOf(node)
                    if (options.isNotEmpty()) {
                        val valid = options.map { it.value }.toSet()
                        val resolved = resolvePickerSelection(
                            options = options,
                            name = name,
                            stateVar = stateVar,
                            defaultValue = node.properties["defaultValue"].jsonString(),
                            stateStore = stateStore,
                        )
                        if (resolved != null) {
                            if (!name.isNullOrEmpty() && stateStore.getChoiceAnswer(name) == null) {
                                stateStore.setChoiceAnswer(name, listOf(resolved))
                            }
                            if (!stateVar.isNullOrEmpty()) {
                                val currentVar = stateStore.getVar(stateVar) as? String
                                if (currentVar == null || currentVar !in valid) {
                                    runCatching { stateStore.setVar(stateVar, resolved) }
                                }
                            }
                        }
                    }
                }
                "Switch" -> {
                    if (persistScalars && node.properties["enabled"].jsonBool() != false) {
                        val name = node.properties["name"].jsonString()
                        if (!name.isNullOrEmpty() && stateStore.getBooleanAnswer(name) == null) {
                            stateStore.setBooleanAnswer(name, resolvedSwitchValue(node, stateStore))
                        }
                    }
                }
                "Slider" -> {
                    if (persistScalars && node.properties["enabled"].jsonBool() != false) {
                        val name = node.properties["name"].jsonString()
                        if (!name.isNullOrEmpty() && stateStore.getNumberAnswer(name) == null) {
                            resolvedSliderValue(node, stateStore)?.let { stateStore.setNumberAnswer(name, it) }
                        }
                    }
                }
                else -> {
                    visit(node.child, "$path.child")
                    node.children.forEachIndexed { idx, child -> visit(child, "$path[$idx]") }
                }
            }
        }

        visit(screen.header?.child, "header")
        visit(screen.body?.child, "body")
        visit(screen.footer?.child, "footer")
    }

    /**
     * Evaluates active gates on [screen] (respecting active `<Match>` branches) against [stateStore].
     */
    fun evaluateScreenGates(
        screen: ResolvedScreen?,
        stateStore: FlowStateStore,
        conditionContext: ConditionContext,
    ): List<ScreenGateIssue> {
        if (screen == null) return emptyList()
        val activeChoiceGroups = LinkedHashMap<String, ScreenNode>()
        val activeTextFields = LinkedHashMap<String, ScreenNode>()

        fun visit(node: ScreenNode?) {
            if (node == null) return
            when (node.type) {
                "Match" -> {
                    val selected = MatchBranchSelector.selectMatchBranch(node, conditionContext)
                    val branchChild = when (selected) {
                        is MatchBranchResult.Case -> selected.child
                        is MatchBranchResult.Default -> selected.child
                        null -> null
                    }
                    visit(branchChild)
                }
                "ChoiceGroup" -> {
                    val name = node.properties["name"].jsonString()
                    if (!name.isNullOrEmpty()) activeChoiceGroups.putIfAbsent(name, node)
                    node.children.forEach(::visit)
                }
                "TextField" -> {
                    val name = node.properties["name"].jsonString()
                    if (!name.isNullOrEmpty()) activeTextFields.putIfAbsent(name, node)
                }
                else -> {
                    visit(node.child)
                    node.children.forEach(::visit)
                }
            }
        }

        visit(screen.header?.child)
        visit(screen.body?.child)
        visit(screen.footer?.child)

        val issues = mutableListOf<ScreenGateIssue>()
        val evaluatedNames = mutableSetOf<String>()

        for (gateObj in screen.gates) {
            val kind = gateObj["kind"].jsonString() ?: continue
            val name = gateObj["name"].jsonString()?.takeIf { it.isNotEmpty() } ?: continue
            val label = gateObj["label"].jsonString()
            when (kind) {
                "choice" -> {
                    val groupNode = activeChoiceGroups[name] ?: continue
                    evaluatedNames.add(name)
                    val values = gateObj["values"].jsonArr()?.mapNotNull { it.jsonString() }
                        ?: choiceValuesOf(groupNode)
                    val defaults = gateObj["default"].jsonArr()?.mapNotNull { it.jsonString() }
                        ?: choiceDefaultsOf(groupNode)
                    val minAnswers = (gateObj["minAnswers"].jsonInt() ?: 1).coerceAtLeast(1)
                    val selectMode = groupNode.properties["select"].jsonString() ?: "one"
                    val maxSelected = groupNode.properties["maxSelected"].jsonInt()
                    val stateVar = if (selectMode == "one") {
                        groupNode.properties["stateVar"].jsonString()?.takeIf { it.isNotEmpty() }
                    } else {
                        null
                    }
                    val answer = resolveChoiceAnswer(
                        stored = stateStore.getChoiceAnswer(name),
                        defaults = defaults,
                        validValues = values,
                        selectMode = selectMode,
                        maxSelected = maxSelected,
                        stateVarValue = stateVar?.let { stateStore.getVar(it) as? String },
                    )
                    if (answer.size < minAnswers) {
                        issues.add(
                            ScreenGateIssue(
                                name = name,
                                kind = "choice",
                                problem = if (minAnswers > 1) "tooFew" else "unanswered",
                                label = label,
                                minAnswers = minAnswers,
                            ),
                        )
                    }
                }
                "field" -> {
                    val fieldNode = activeTextFields[name] ?: continue
                    evaluatedNames.add(name)
                    val checks = TextFieldChecks.fromJson(gateObj)
                    val problem = fieldProblem(checks, stateStore.getFieldAnswer(name))
                    if (problem != null) {
                        issues.add(
                            ScreenGateIssue(
                                name = name,
                                kind = "field",
                                problem = problem.wireValue,
                                label = label ?: fieldNode.properties["accessibilityLabel"].jsonString(),
                            ),
                        )
                    }
                }
            }
        }

        // Support compact flows that declare required/minSelected/validation directly on nodes without a gates list.
        for ((name, groupNode) in activeChoiceGroups) {
            if (name in evaluatedNames) continue
            val required = groupNode.properties["required"].jsonBool() == true
            val minSelected = groupNode.properties["minSelected"].jsonInt()
            val minAnswers = when {
                minSelected != null && minSelected >= 2 -> minSelected
                required -> 1
                else -> continue
            }
            val selectMode = groupNode.properties["select"].jsonString() ?: "one"
            val maxSelected = groupNode.properties["maxSelected"].jsonInt()
            val stateVar = if (selectMode == "one") {
                groupNode.properties["stateVar"].jsonString()?.takeIf { it.isNotEmpty() }
            } else {
                null
            }
            val answer = resolveChoiceAnswer(
                stored = stateStore.getChoiceAnswer(name),
                defaults = choiceDefaultsOf(groupNode),
                validValues = choiceValuesOf(groupNode),
                selectMode = selectMode,
                maxSelected = maxSelected,
                stateVarValue = stateVar?.let { stateStore.getVar(it) as? String },
            )
            if (answer.size < minAnswers) {
                issues.add(
                    ScreenGateIssue(
                        name = name,
                        kind = "choice",
                        problem = if (minAnswers > 1) "tooFew" else "unanswered",
                        label = groupNode.properties["accessibilityLabel"].jsonString(),
                        minAnswers = minAnswers,
                    ),
                )
            }
        }

        for ((name, fieldNode) in activeTextFields) {
            if (name in evaluatedNames) continue
            val checks = TextFieldChecks.fromJson(fieldNode.properties)
            if (!checks.required && !checks.canBeInvalid) continue
            val problem = fieldProblem(checks, stateStore.getFieldAnswer(name))
            if (problem != null) {
                issues.add(
                    ScreenGateIssue(
                        name = name,
                        kind = "field",
                        problem = problem.wireValue,
                        label = fieldNode.properties["accessibilityLabel"].jsonString(),
                    ),
                )
            }
        }

        return issues
    }

    fun errorMessageForGateIssue(
        issue: ScreenGateIssue,
        screen: ResolvedScreen?,
        language: String = "en",
    ): String =
        if (issue.kind == "choice") {
            choiceErrorMessage(issue.minAnswers ?: 1, language)
        } else {
            val checks = findFieldChecks(screen, issue.name)
            val problem = if (issue.problem == TextFieldProblem.EMPTY.wireValue) {
                TextFieldProblem.EMPTY
            } else {
                TextFieldProblem.INVALID
            }
            fieldErrorMessage(
                checks ?: TextFieldChecks(required = problem == TextFieldProblem.EMPTY),
                problem,
                language,
            )
        }

    fun findFieldChecks(screen: ResolvedScreen?, fieldName: String): TextFieldChecks? {
        if (screen == null) return null
        screen.gates.firstOrNull {
            it["kind"].jsonString() == "field" && it["name"].jsonString() == fieldName
        }?.let { return TextFieldChecks.fromJson(it) }

        fun find(node: ScreenNode?): TextFieldChecks? {
            if (node == null) return null
            if (node.type == "TextField" && node.properties["name"].jsonString() == fieldName) {
                return TextFieldChecks.fromJson(node.properties)
            }
            find(node.child)?.let { return it }
            for (child in node.children) {
                find(child)?.let { return it }
            }
            return null
        }

        return find(screen.header?.child) ?: find(screen.body?.child) ?: find(screen.footer?.child)
    }

    fun findChoiceMinAnswers(screen: ResolvedScreen?, groupName: String): Int? {
        if (screen == null) return null
        screen.gates.firstOrNull {
            it["kind"].jsonString() == "choice" && it["name"].jsonString() == groupName
        }?.let { return (it["minAnswers"].jsonInt() ?: 1).coerceAtLeast(1) }

        fun find(node: ScreenNode?): Int? {
            if (node == null) return null
            if (node.type == "ChoiceGroup" && node.properties["name"].jsonString() == groupName) {
                val minSelected = node.properties["minSelected"].jsonInt()
                return when {
                    minSelected != null && minSelected >= 2 -> minSelected
                    node.properties["required"].jsonBool() == true -> 1
                    else -> null
                }
            }
            find(node.child)?.let { return it }
            for (child in node.children) {
                find(child)?.let { return it }
            }
            return null
        }

        return find(screen.header?.child) ?: find(screen.body?.child) ?: find(screen.footer?.child)
    }

    /**
     * Merges a `<Selected>`, `<Disabled>`, or `<Invalid>` state patch onto [node] properties.
     */
    fun mergeStatePatch(node: ScreenNode, patch: JsonObject?): ScreenNode {
        if (patch == null || patch.isEmpty()) return node
        val merged = LinkedHashMap<String, JsonElement>(node.properties.size + patch.size)
        merged.putAll(node.properties)
        for ((key, value) in patch) {
            if (value !is JsonNull) merged[key] = value
        }
        return node.copy(properties = merged)
    }
}
