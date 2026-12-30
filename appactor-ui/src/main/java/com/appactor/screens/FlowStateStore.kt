package com.appactor.screens

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull

/** In-memory, redacted state store scoped to a single Flow presentation (never persisted or logged). */
internal class FlowStateStore(
    declarations: List<StateVarDeclaration> = emptyList(),
) {
    private val schema: MutableMap<String, Pair<StateVarType, Any>> = LinkedHashMap()
    private val vars: MutableMap<String, Any> = LinkedHashMap()
    private val choiceAnswers: MutableMap<String, List<String>> = LinkedHashMap()
    private val fieldAnswers: MutableMap<String, String> = LinkedHashMap()
    private val booleanAnswers: MutableMap<String, Boolean> = LinkedHashMap()
    private val numberAnswers: MutableMap<String, Double> = LinkedHashMap()
    private val accordionExpanded: MutableMap<String, Boolean> = LinkedHashMap()

    internal var selectedPackageId: String? = null

    init {
        for (decl in declarations) {
            require(stateVarNameRegex.matches(decl.name)) {
                "Invalid state variable name '${decl.name}'"
            }
            require(!schema.containsKey(decl.name)) {
                "Duplicate state variable '${decl.name}'"
            }
            val parsedDefault = parseDeclaredDefault(decl.type, decl.default)
            schema[decl.name] = decl.type to parsedDefault
            vars[decl.name] = parsedDefault
        }
    }

    internal fun getVar(name: String): Any? = vars[name]

    internal fun setVar(name: String, value: Any) {
        val (expectedType, _) = schema[name]
            ?: throw IllegalArgumentException("Unknown state variable '$name'")
        val normalized = when (expectedType) {
            StateVarType.BOOLEAN -> {
                require(value is Boolean) { "State variable '$name' expects boolean" }
                value
            }
            StateVarType.NUMBER -> {
                require(value is Number && value.toDouble().isFinite()) {
                    "State variable '$name' expects finite number"
                }
                val d = value.toDouble()
                if (d == 0.0) 0.0 else d
            }
            StateVarType.STRING -> {
                require(value is String) { "State variable '$name' expects string" }
                value
            }
        }
        vars[name] = normalized
    }

    /**
     * Returns a shallow read-only copy of declared `<State><Var>` values strictly for
     * in-memory condition evaluation. Do not log or emit into telemetry.
     */
    internal fun snapshotVars(): Map<String, Any> = LinkedHashMap(vars)

    internal fun setChoiceAnswer(question: String, values: List<String>) {
        choiceAnswers[question] = values.toList()
    }

    internal fun getChoiceAnswer(question: String): List<String>? = choiceAnswers[question]?.toList()

    internal fun setFieldAnswer(question: String, text: String) {
        fieldAnswers[question] = text
    }

    internal fun getFieldAnswer(question: String): String? = fieldAnswers[question]

    internal fun setBooleanAnswer(question: String, value: Boolean) {
        booleanAnswers[question] = value
    }

    internal fun getBooleanAnswer(question: String): Boolean? = booleanAnswers[question]

    internal fun setNumberAnswer(question: String, value: Double) {
        require(value.isFinite()) { "Answer for '$question' must be finite" }
        numberAnswers[question] = if (value == 0.0) 0.0 else value
    }

    internal fun getNumberAnswer(question: String): Double? = numberAnswers[question]

    internal fun snapshotChoiceAnswers(): Map<String, List<String>> =
        choiceAnswers.mapValues { (_, v) -> v.toList() }

    internal fun snapshotFieldAnswers(): Map<String, String> = LinkedHashMap(fieldAnswers)

    internal fun snapshotBooleanAnswers(): Map<String, Boolean> = LinkedHashMap(booleanAnswers)

    internal fun snapshotNumberAnswers(): Map<String, Double> = LinkedHashMap(numberAnswers)

    internal fun setAccordionExpanded(id: String, expanded: Boolean) {
        accordionExpanded[id] = expanded
    }

    internal fun isAccordionExpanded(id: String): Boolean? = accordionExpanded[id]

    /**
     * Looks up a question answer according to its resolved `kind`.
     */
    internal fun answerOf(condition: RouteCondition.Question): Any? = when (condition.kind) {
        "choice" -> choiceAnswers[condition.question]
        "field" -> fieldAnswers[condition.question]
        "boolean" -> booleanAnswers[condition.question]
        "number" -> numberAnswers[condition.question]
        else -> null
    }

    /**
     * Builds an in-memory [ConditionContext] carrying this store's declared `<State><Var>` values.
     */
    internal fun toConditionContext(
        remoteConfig: Map<String, Any?>? = null,
        entitlement: Map<String, Any?>? = null,
        user: Map<String, Any?>? = null,
        packageScope: Map<String, Any?>? = null,
        answer: Map<String, Any?>? = null,
    ): ConditionContext = ConditionContext(
        remoteConfig = remoteConfig,
        entitlement = entitlement,
        state = snapshotVars(),
        user = user,
        packageScope = packageScope,
        answer = answer,
    )

    internal fun resetVars() {
        for ((name, entry) in schema) {
            vars[name] = entry.second
        }
    }

    internal fun clear() {
        resetVars()
        choiceAnswers.clear()
        fieldAnswers.clear()
        booleanAnswers.clear()
        numberAnswers.clear()
        accordionExpanded.clear()
        selectedPackageId = null
    }

    override fun toString(): String = "FlowStateStore(redacted)"

    private fun parseDeclaredDefault(type: StateVarType, raw: JsonElement): Any {
        val primitive = raw as? JsonPrimitive
            ?: throw IllegalArgumentException("State variable default must be a scalar primitive")
        return when (type) {
            StateVarType.BOOLEAN -> primitive.booleanOrNull
                ?: throw IllegalArgumentException("Default does not match type='boolean'")
            StateVarType.NUMBER -> {
                val d = primitive.doubleOrNull?.takeIf { it.isFinite() }
                    ?: throw IllegalArgumentException("Default does not match type='number'")
                if (d == 0.0) 0.0 else d
            }
            StateVarType.STRING -> {
                if (!primitive.isString) {
                    throw IllegalArgumentException("Default does not match type='string'")
                }
                primitive.content
            }
        }
    }

    private companion object {
        val stateVarNameRegex: Regex = Regex("^[A-Za-z_][A-Za-z0-9_]*$")
    }
}

internal sealed interface MatchBranchResult {
    data class Case(
        internal val index: Int,
        internal val `when`: String,
        internal val child: ScreenNode?,
    ) : MatchBranchResult

    data class Default(
        internal val child: ScreenNode?,
    ) : MatchBranchResult
}

/**
 * Selects the winning branch of a `<Match>` node.
 */
internal object MatchBranchSelector {
    internal fun selectMatchBranch(
        matchNode: ScreenNode,
        context: ConditionContext? = null,
    ): MatchBranchResult? {
        val cases = matchNode.properties["cases"] as? JsonArray
        if (cases != null) {
            for (index in cases.indices) {
                val branch = cases[index] as? JsonObject ?: continue
                val whenStr = (branch["when"] as? JsonPrimitive)?.contentOrNull
                val exprAst = ConditionEvaluator.astFromJson(branch["expr"])
                val matched = when {
                    exprAst != null -> ConditionEvaluator.evaluateCondition(exprAst, context).matched
                    whenStr != null -> ConditionEvaluator.evaluateCondition(whenStr, context).matched
                    else -> continue
                }
                if (matched) {
                    val child = decodeOptionalChild(branch["child"])
                    return MatchBranchResult.Case(index = index, `when` = whenStr.orEmpty(), child = child)
                }
            }
        }

        if (matchNode.properties.containsKey("default")) {
            val defaultElem = matchNode.properties["default"]
            if (defaultElem != null && defaultElem !is JsonNull) {
                return MatchBranchResult.Default(child = decodeOptionalChild(defaultElem))
            }
        }
        return null
    }

    private fun decodeOptionalChild(element: JsonElement?): ScreenNode? =
        (element as? JsonObject)
            ?.takeIf { (it["type"] as? JsonPrimitive)?.isString == true }
            ?.let { ScreenNodeSerializer.decodeObject(it) }
}

internal sealed interface RouteCondition {
    data class Question(
        internal val question: String,
        internal val kind: String,
        internal val test: String,
        internal val value: String? = null,
    ) : RouteCondition

    data class Expr(
        internal val `when`: String,
        internal val expr: ConditionAst? = null,
    ) : RouteCondition
}

internal data class ResolvedRoute(
    internal val `when`: List<RouteCondition>,
    internal val screen: String? = null,
    internal val flow: String? = null,
)

internal sealed interface RouteTarget {
    data class Screen(internal val id: String) : RouteTarget
    data class Flow(internal val id: String) : RouteTarget
}

/**
 * Pure `<Route>` condition and target evaluator.
 */
internal object RouteEvaluator {
    internal fun conditionHolds(
        condition: RouteCondition,
        answer: Any?,
        context: ConditionContext? = null,
    ): Boolean = when (condition) {
        is RouteCondition.Expr -> {
            val result = if (condition.expr != null) {
                ConditionEvaluator.evaluateCondition(condition.expr, context)
            } else {
                ConditionEvaluator.evaluateCondition(condition.`when`, context)
            }
            result.matched
        }
        is RouteCondition.Question -> {
            val values: List<String> = if (condition.kind == "choice" && answer is List<*>) {
                answer.filterIsInstance<String>()
            } else {
                emptyList()
            }
            val answered = when (condition.kind) {
                "field" -> answer is String && trimUnicodeSpaces(answer).isNotEmpty()
                "boolean" -> answer is Boolean
                "number" -> answer is Number && answer.toDouble().isFinite()
                else -> values.isNotEmpty()
            }
            when (condition.test) {
                "answered" -> answered
                "unanswered" -> !answered
                "equals", "includes" -> condition.value != null && values.contains(condition.value)
                "notEquals" -> answered && (condition.value == null || !values.contains(condition.value))
                else -> false
            }
        }
    }

    internal fun routeTarget(
        routes: List<ResolvedRoute>,
        fallbackScreen: String? = null,
        fallbackFlow: String? = null,
        answerOf: (RouteCondition.Question) -> Any?,
        context: ConditionContext? = null,
    ): RouteTarget? {
        val taken = routes.firstOrNull { route ->
            route.`when`.all { condition ->
                when (condition) {
                    is RouteCondition.Expr -> conditionHolds(condition, null, context)
                    is RouteCondition.Question -> conditionHolds(condition, answerOf(condition), context)
                }
            }
        }
        val destinationScreen: String?
        val destinationFlow: String?
        if (taken != null) {
            destinationScreen = taken.screen
            destinationFlow = taken.flow
        } else {
            destinationScreen = fallbackScreen
            destinationFlow = fallbackFlow
        }
        return when {
            destinationScreen != null -> RouteTarget.Screen(destinationScreen)
            destinationFlow != null -> RouteTarget.Flow(destinationFlow)
            else -> null
        }
    }

    /**
     * Evaluates a resolved `navigate` JSON action object directly against a [FlowStateStore].
     */
    internal fun routeTarget(
        navigateAction: JsonObject,
        store: FlowStateStore,
        context: ConditionContext? = null,
    ): RouteTarget? {
        val routes = decodeRoutes(navigateAction["routes"] as? JsonArray)
        val fallbackScreen = (navigateAction["screen"] as? JsonPrimitive)?.contentOrNull
        val fallbackFlow = (navigateAction["flow"] as? JsonPrimitive)?.contentOrNull
        return routeTarget(
            routes = routes,
            fallbackScreen = fallbackScreen,
            fallbackFlow = fallbackFlow,
            answerOf = { condition ->
                store.answerOf(condition) ?: answerFromContext(condition, context)
            },
            context = context,
        )
    }

    private fun answerFromContext(
        condition: RouteCondition.Question,
        context: ConditionContext?,
    ): Any? {
        val raw = context?.answer?.get(condition.question) ?: return null
        return when (condition.kind) {
            "choice" -> when (raw) {
                is List<*> -> raw.filterIsInstance<String>()
                is String -> if (raw.isNotEmpty()) listOf(raw) else emptyList<String>()
                else -> null
            }
            "field" -> raw as? String
            "boolean" -> raw as? Boolean
            "number" -> (raw as? Number)?.toDouble()?.takeIf { it.isFinite() }
            else -> null
        }
    }

    internal fun decodeRoutes(array: JsonArray?): List<ResolvedRoute> {
        if (array == null) return emptyList()
        return array.mapNotNull { elem ->
            val obj = elem as? JsonObject ?: return@mapNotNull null
            val conditions = (obj["when"] as? JsonArray)?.mapNotNull { decodeCondition(it) } ?: emptyList()
            val screen = (obj["screen"] as? JsonPrimitive)?.contentOrNull
            val flow = (obj["flow"] as? JsonPrimitive)?.contentOrNull
            ResolvedRoute(`when` = conditions, screen = screen, flow = flow)
        }
    }

    private fun decodeCondition(elem: JsonElement): RouteCondition? {
        val obj = elem as? JsonObject ?: return null
        val kind = (obj["kind"] as? JsonPrimitive)?.contentOrNull ?: return null
        return if (kind == "expr") {
            val whenStr = (obj["when"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            val expr = ConditionEvaluator.astFromJson(obj["expr"])
            RouteCondition.Expr(`when` = whenStr, expr = expr)
        } else {
            val question = (obj["question"] as? JsonPrimitive)?.contentOrNull ?: return null
            val test = (obj["test"] as? JsonPrimitive)?.contentOrNull ?: return null
            val value = (obj["value"] as? JsonPrimitive)?.contentOrNull
            RouteCondition.Question(question = question, kind = kind, test = test, value = value)
        }
    }

    private fun trimUnicodeSpaces(text: String): String {
        var start = 0
        var end = text.length
        while (start < end && isUnicodeWhitespace(text[start])) start += 1
        while (end > start && isUnicodeWhitespace(text[end - 1])) end -= 1
        return text.substring(start, end)
    }
}

/**
 * Matches Unicode whitespace plus `U+0085` (NEL), `U+00A0` (NBSP), and `U+FEFF` (BOM).
 */
internal fun isUnicodeWhitespace(ch: Char): Boolean =
    ch.isWhitespace() || Character.isSpaceChar(ch) || ch == '\u0085' || ch == '\u00A0' || ch == '\uFEFF'

/**
 * Lightweight `{placeholder}` template resolver powered by local values and [StoreWords].
 */
internal object TextTemplateResolver {
    private val placeholderRegex: Regex = Regex("\\{([a-zA-Z0-9_.-]+)\\}")

    internal fun resolve(
        template: String,
        values: Map<String, String> = emptyMap(),
        storeWords: StoreWords? = null,
    ): String = placeholderRegex.replace(template) { match ->
        val key = match.groupValues[1]
        values[key] ?: when {
            key == "free" && storeWords != null -> storeWords.free
            else -> match.value
        }
    }

    internal fun formatPricePerPeriod(
        price: String,
        period: String,
        storeWords: StoreWords? = null,
    ): String = resolve(
        template = storeWords?.pricePerPeriod ?: "{price} / {period}",
        values = mapOf("price" to price, "period" to period),
        storeWords = storeWords,
    )

    internal fun formatPercent(
        value: String,
        storeWords: StoreWords? = null,
    ): String = resolve(
        template = storeWords?.percent ?: "{value}%",
        values = mapOf("value" to mapDigits(value, storeWords)),
        storeWords = storeWords,
    )

    internal fun formatPeriod(
        unit: String,
        count: Int? = null,
        storeWords: StoreWords? = null,
    ): String {
        val forms = when (unit) {
            "day" -> storeWords?.day
            "week" -> storeWords?.week
            "month" -> storeWords?.month
            "year" -> storeWords?.year
            else -> null
        } ?: return if (count == null) unit else "${formatCount(count, storeWords)} $unit"

        if (count == null) return forms.bare.ifEmpty { unit }
        val category = pluralCategory(storeWords?.plural ?: "one", count)
        val pattern = when (category) {
            "zero" -> forms.zero
            "one" -> forms.one.ifEmpty { null }
            "two" -> forms.two
            "few" -> forms.few
            "many" -> forms.many
            else -> forms.other.ifEmpty { null }
        }?.ifEmpty { null }
            ?: forms.other.ifEmpty { null }
            ?: forms.one.ifEmpty { null }
            ?: return "${formatCount(count, storeWords)} $unit"
        return pattern.replace("{count}", formatCount(count, storeWords))
    }

    /**
     * Formats an integer using `storeWords.digits` when a 10-character digit alphabet is supplied.
     */
    internal fun formatCount(
        count: Int,
        storeWords: StoreWords? = null,
    ): String = mapDigits(count.toString(), storeWords)

    private fun mapDigits(raw: String, storeWords: StoreWords?): String {
        val digits = storeWords?.digits
        if (digits == null || digits.length != 10 || digits == "0123456789") {
            return raw
        }
        return buildString(raw.length) {
            for (ch in raw) {
                if (ch in '0'..'9') append(digits[ch - '0']) else append(ch)
            }
        }
    }

    /**
     * Integer half of CLDR plural rules.
     */
    internal fun pluralCategory(rule: String, count: Int): String {
        if (count < 0) return "other"
        return when (rule) {
            "other" -> "other"
            "one" -> if (count == 1) "one" else "other"
            "zeroOne" -> if (count <= 1) "one" else "other"
            "oneMany" -> if (count == 1) "one" else if (isMillion(count)) "many" else "other"
            "zeroOneMany" -> if (count <= 1) "one" else if (isMillion(count)) "many" else "other"
            "eastSlavic" -> if (slavicOne(count)) "one" else if (slavicFew(count)) "few" else "many"
            "polish" -> if (count == 1) "one" else if (slavicFew(count)) "few" else "many"
            "czech" -> if (count == 1) "one" else if (count in 2..4) "few" else "other"
            "croatian" -> if (slavicOne(count)) "one" else if (slavicFew(count)) "few" else "other"
            "slovenian" -> when (count % 100) {
                1 -> "one"
                2 -> "two"
                3, 4 -> "few"
                else -> "other"
            }
            "romanian" -> if (count == 1) "one" else if (count == 0 || (count % 100 in 1..19)) "few" else "other"
            "arabic" -> when {
                count == 0 -> "zero"
                count == 1 -> "one"
                count == 2 -> "two"
                count % 100 in 3..10 -> "few"
                count % 100 in 11..99 -> "many"
                else -> "other"
            }
            "hebrew" -> if (count == 1) "one" else if (count == 2) "two" else "other"
            else -> "other"
        }
    }

    private fun slavicOne(n: Int): Boolean = n % 10 == 1 && n % 100 != 11

    private fun slavicFew(n: Int): Boolean = n % 10 in 2..4 && n % 100 !in 12..14

    private fun isMillion(n: Int): Boolean = n != 0 && n % 1_000_000 == 0
}
