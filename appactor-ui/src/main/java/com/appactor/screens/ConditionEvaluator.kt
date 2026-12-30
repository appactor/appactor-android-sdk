package com.appactor.screens

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull

/**
 * Allowed selector roots for typed condition expressions.
 * Unsupported scopes are rejected at parse time.
 */
internal enum class ConditionScope(internal val wireValue: String) {
    REMOTE_CONFIG("remoteConfig"),
    ENTITLEMENT("entitlement"),
    STATE("state"),
    USER("user"),
    PACKAGE("package"),
    ANSWER("answer"),
    ;

    internal companion object {
        internal val wireNames: List<String> = entries.map { it.wireValue }
        private val byWire: Map<String, ConditionScope> = entries.associateBy { it.wireValue }

        internal fun fromWireValue(value: String): ConditionScope? = byWire[value]
    }
}

internal data class ConditionSelector(
    internal val scope: ConditionScope,
    internal val key: String,
)

internal sealed interface ConditionLiteral {
    data class Bool(internal val value: Boolean) : ConditionLiteral
    data class Number(internal val value: Double) : ConditionLiteral
    data class Text(internal val value: String) : ConditionLiteral
    data object Null : ConditionLiteral
}

internal sealed interface ConditionAst {
    data class Literal(internal val value: ConditionLiteral) : ConditionAst
    data class Selector(internal val scope: ConditionScope, internal val key: String) : ConditionAst
    data class Unary(internal val operator: String, internal val operand: ConditionAst) : ConditionAst
    data class Binary(
        internal val operator: String,
        internal val left: ConditionAst,
        internal val right: ConditionAst,
    ) : ConditionAst
}

internal sealed class ConditionParseResult {
    internal data class Success(
        internal val ast: ConditionAst,
        internal val depth: Int,
        internal val nodeCount: Int,
        internal val selectors: List<ConditionSelector>,
    ) : ConditionParseResult()

    internal data class Failure(
        internal val error: String,
        internal val position: Int,
    ) : ConditionParseResult()
}

internal enum class ConditionTruthValue(internal val wireValue: String) {
    TRUE("true"),
    FALSE("false"),
    UNKNOWN("unknown"),
}

internal data class ConditionEvalResult(
    internal val value: ConditionTruthValue,
    internal val matched: Boolean,
    internal val error: String? = null,
)

internal data class ConditionContext(
    internal val remoteConfig: Map<String, Any?>? = null,
    internal val entitlement: Map<String, Any?>? = null,
    internal val state: Map<String, Any?>? = null,
    internal val user: Map<String, Any?>? = null,
    internal val packageScope: Map<String, Any?>? = null,
    internal val answer: Map<String, Any?>? = null,
) {
    internal fun scopeMap(scope: ConditionScope): Map<String, Any?>? = when (scope) {
        ConditionScope.REMOTE_CONFIG -> remoteConfig
        ConditionScope.ENTITLEMENT -> entitlement
        ConditionScope.STATE -> state
        ConditionScope.USER -> user
        ConditionScope.PACKAGE -> packageScope
        ConditionScope.ANSWER -> answer
    }

    internal companion object {
        /**
         * Builds a [ConditionContext] from a JSON object keyed by condition scopes.
         */
        internal fun fromJson(obj: JsonObject?): ConditionContext {
            if (obj == null) return ConditionContext()
            return ConditionContext(
                remoteConfig = decodeScope(obj["remoteConfig"]),
                entitlement = decodeScope(obj["entitlement"]),
                state = decodeScope(obj["state"]),
                user = decodeScope(obj["user"]),
                packageScope = decodeScope(obj["package"]),
                answer = decodeScope(obj["answer"]),
            )
        }

        private fun decodeScope(element: JsonElement?): Map<String, Any?>? {
            val obj = element as? JsonObject ?: return null
            val out = LinkedHashMap<String, Any?>(obj.size)
            for ((key, value) in obj) {
                out[key] = decodeValue(value)
            }
            return out
        }

        private fun decodeValue(element: JsonElement): Any? = when (element) {
            is JsonNull -> null
            is JsonPrimitive -> when {
                element.isString -> element.content
                element.booleanOrNull != null -> element.booleanOrNull
                element.doubleOrNull != null -> element.doubleOrNull
                else -> element.content
            }
            is JsonArray -> element.map { decodeValue(it) }
            is JsonObject -> element.entries.associate { (k, v) -> k to decodeValue(v) }
        }
    }
}

/**
 * Pure parser, validator, and symmetric three-valued Kleene condition evaluator.
 */
internal object ConditionEvaluator {
    internal const val CONDITION_UNKNOWN: String = "unknown"
    internal const val CONDITION_MAX_DEPTH: Int = 6
    internal const val CONDITION_MAX_NODES: Int = 32
    private const val MAX_PAREN_DEPTH: Int = 64

    private val scopeListText: String = ConditionScope.wireNames.joinToString(", ")
    private val selectorKeyRegex: Regex = Regex("^[A-Za-z0-9_.:-]+$")
    private val comparisonOps: Set<String> = setOf("==", "!=", "<", "<=", ">", ">=", "includes")
    private val orderingOps: Set<String> = setOf("<", "<=", ">", ">=")
    private val packageFieldTypes: Map<String, String> = linkedMapOf(
        "key" to "string",
        "hasOffer" to "boolean",
        "offerType" to "string",
    )
    private val packageFieldListText: String = packageFieldTypes.keys.joinToString(", ")
    private val packageOfferTypes: Set<String> = linkedSetOf("freeTrial", "introDiscount", "none")
    private val packageOfferTypeListText: String = packageOfferTypes.joinToString(", ")

    private class ParseFailure(override val message: String, val position: Int) : RuntimeException(message)

    private sealed interface Token {
        val position: Int

        data class Op(val value: String, override val position: Int) : Token
        data class LParen(override val position: Int) : Token
        data class RParen(override val position: Int) : Token
        data class Literal(val value: ConditionLiteral, override val position: Int) : Token
        data class Selector(
            val scope: ConditionScope,
            val key: String,
            override val position: Int,
        ) : Token
        data class Eof(override val position: Int) : Token
    }

    private sealed interface RuntimeValue {
        data class Bool(val value: Boolean) : RuntimeValue
        data class Number(val value: Double) : RuntimeValue
        data class Text(val value: String) : RuntimeValue
        data object Null : RuntimeValue
        data class Array(val value: Any) : RuntimeValue
        data class Other(val value: Any) : RuntimeValue
        data object Unknown : RuntimeValue
    }

    internal fun parseConditionExpr(input: String): ConditionParseResult {
        val source = input.trim()
        if (source.isEmpty()) {
            return ConditionParseResult.Failure("must not be empty", 0)
        }
        return try {
            val tokens = tokenize(source)
            val parser = Parser(tokens)
            val (ast, depth) = parser.parseOr()
            val tail = parser.peek()
            if (tail !is Token.Eof) {
                throw ParseFailure("unexpected token \"${tokenLabel(tail)}\"", tail.position)
            }
            validateIncludesAst(ast)
            validatePackageAst(ast, expectsBoolean = true)
            ConditionParseResult.Success(
                ast = ast,
                depth = depth,
                nodeCount = parser.nodeCount,
                selectors = conditionSelectorsOf(ast),
            )
        } catch (failure: ParseFailure) {
            ConditionParseResult.Failure(failure.message, failure.position)
        }
    }

    internal fun validateConditionExpr(input: String): String? =
        when (val parsed = parseConditionExpr(input)) {
            is ConditionParseResult.Success -> null
            is ConditionParseResult.Failure -> parsed.error
        }

    internal fun conditionSelectorsOf(ast: ConditionAst?): List<ConditionSelector> {
        val selectors = ArrayList<ConditionSelector>()
        val seen = HashSet<String>()

        fun visit(node: ConditionAst?) {
            when (node) {
                null -> Unit
                is ConditionAst.Literal -> Unit
                is ConditionAst.Selector -> {
                    val key = "${node.scope.wireValue}\u0000${node.key}"
                    if (seen.add(key)) {
                        selectors.add(ConditionSelector(node.scope, node.key))
                    }
                }
                is ConditionAst.Unary -> visit(node.operand)
                is ConditionAst.Binary -> {
                    visit(node.left)
                    visit(node.right)
                }
            }
        }

        visit(ast)
        return selectors
    }

    internal fun evaluateCondition(
        expr: String,
        context: ConditionContext? = null,
    ): ConditionEvalResult {
        val parsed = parseConditionExpr(expr)
        if (parsed is ConditionParseResult.Failure) {
            return ConditionEvalResult(
                value = ConditionTruthValue.UNKNOWN,
                matched = false,
                error = parsed.error,
            )
        }
        return evaluateCondition((parsed as ConditionParseResult.Success).ast, context)
    }

    internal fun evaluateCondition(
        ast: ConditionAst,
        context: ConditionContext? = null,
    ): ConditionEvalResult = when (val result = evalNode(ast, context)) {
        is RuntimeValue.Bool -> if (result.value) {
            ConditionEvalResult(ConditionTruthValue.TRUE, matched = true)
        } else {
            ConditionEvalResult(ConditionTruthValue.FALSE, matched = false)
        }
        else -> ConditionEvalResult(ConditionTruthValue.UNKNOWN, matched = false)
    }

    /**
     * Decodes a pre-parsed condition AST inside resolved `Match` / `Route` JSON.
     */
    internal fun astFromJson(element: JsonElement?): ConditionAst? {
        val obj = element as? JsonObject ?: return null
        val type = (obj["type"] as? JsonPrimitive)?.contentOrNull ?: return null
        return when (type) {
            "literal" -> {
                val raw = obj["value"] ?: return null
                val literal = when (raw) {
                    is JsonNull -> ConditionLiteral.Null
                    is JsonPrimitive -> when {
                        raw.isString -> ConditionLiteral.Text(raw.content)
                        raw.booleanOrNull != null -> ConditionLiteral.Bool(raw.booleanOrNull!!)
                        raw.doubleOrNull != null && raw.doubleOrNull!!.isFinite() -> {
                            val d = raw.doubleOrNull!!
                            ConditionLiteral.Number(if (d == 0.0) 0.0 else d)
                        }
                        else -> return null
                    }
                    else -> return null
                }
                ConditionAst.Literal(literal)
            }
            "selector" -> {
                val scopeName = (obj["scope"] as? JsonPrimitive)?.contentOrNull ?: return null
                val scope = ConditionScope.fromWireValue(scopeName) ?: return null
                val key = (obj["key"] as? JsonPrimitive)?.contentOrNull ?: return null
                ConditionAst.Selector(scope, key)
            }
            "unary" -> {
                val op = (obj["operator"] as? JsonPrimitive)?.contentOrNull ?: return null
                val operand = astFromJson(obj["operand"]) ?: return null
                ConditionAst.Unary(op, operand)
            }
            "binary" -> {
                val op = (obj["operator"] as? JsonPrimitive)?.contentOrNull ?: return null
                val left = astFromJson(obj["left"]) ?: return null
                val right = astFromJson(obj["right"]) ?: return null
                ConditionAst.Binary(op, left, right)
            }
            else -> null
        }
    }

    private fun evalNode(node: ConditionAst, context: ConditionContext?): RuntimeValue = when (node) {
        is ConditionAst.Literal -> when (val lit = node.value) {
            is ConditionLiteral.Bool -> RuntimeValue.Bool(lit.value)
            is ConditionLiteral.Number -> RuntimeValue.Number(lit.value)
            is ConditionLiteral.Text -> RuntimeValue.Text(lit.value)
            ConditionLiteral.Null -> RuntimeValue.Null
        }
        is ConditionAst.Selector -> readScopeValue(context, node.scope, node.key)
        is ConditionAst.Unary -> {
            if (node.operator != "!") {
                RuntimeValue.Unknown
            } else {
                val operand = evalNode(node.operand, context)
                if (operand is RuntimeValue.Bool) RuntimeValue.Bool(!operand.value) else RuntimeValue.Unknown
            }
        }
        is ConditionAst.Binary -> {
            val left = evalNode(node.left, context)
            val right = evalNode(node.right, context)
            when (node.operator) {
                "&&" -> when {
                    left == RuntimeValue.Bool(false) || right == RuntimeValue.Bool(false) -> RuntimeValue.Bool(false)
                    left == RuntimeValue.Bool(true) && right == RuntimeValue.Bool(true) -> RuntimeValue.Bool(true)
                    else -> RuntimeValue.Unknown
                }
                "||" -> when {
                    left == RuntimeValue.Bool(true) || right == RuntimeValue.Bool(true) -> RuntimeValue.Bool(true)
                    left == RuntimeValue.Bool(false) && right == RuntimeValue.Bool(false) -> RuntimeValue.Bool(false)
                    else -> RuntimeValue.Unknown
                }
                "includes" -> {
                    if (node.left !is ConditionAst.Selector || node.left.scope != ConditionScope.ANSWER || right !is RuntimeValue.Text) {
                        RuntimeValue.Unknown
                    } else {
                        val matched = when (left) {
                            is RuntimeValue.Array -> when (val raw = left.value) {
                                is List<*> -> raw.any { it is String && it == right.value }
                                is Array<*> -> raw.any { it is String && it == right.value }
                                else -> false
                            }
                            else -> false
                        }
                        RuntimeValue.Bool(matched)
                    }
                }
                "==" -> if (left is RuntimeValue.Unknown || right is RuntimeValue.Unknown) {
                    RuntimeValue.Unknown
                } else {
                    RuntimeValue.Bool(strictEquals(left, right))
                }
                "!=" -> if (left is RuntimeValue.Unknown || right is RuntimeValue.Unknown) {
                    RuntimeValue.Unknown
                } else {
                    RuntimeValue.Bool(!strictEquals(left, right))
                }
                "<", "<=", ">", ">=" -> evalOrdering(node.operator, left, right)
                else -> RuntimeValue.Unknown
            }
        }
    }

    private fun evalOrdering(op: String, left: RuntimeValue, right: RuntimeValue): RuntimeValue {
        if (left is RuntimeValue.Unknown || right is RuntimeValue.Unknown) return RuntimeValue.Unknown
        return when {
            left is RuntimeValue.Number && right is RuntimeValue.Number -> {
                val result = when (op) {
                    "<" -> left.value < right.value
                    "<=" -> left.value <= right.value
                    ">" -> left.value > right.value
                    else -> left.value >= right.value
                }
                RuntimeValue.Bool(result)
            }
            left is RuntimeValue.Text && right is RuntimeValue.Text -> {
                val cmp = left.value.compareTo(right.value)
                val result = when (op) {
                    "<" -> cmp < 0
                    "<=" -> cmp <= 0
                    ">" -> cmp > 0
                    else -> cmp >= 0
                }
                RuntimeValue.Bool(result)
            }
            else -> RuntimeValue.Unknown
        }
    }

    private fun strictEquals(left: RuntimeValue, right: RuntimeValue): Boolean = when {
        left is RuntimeValue.Null && right is RuntimeValue.Null -> true
        left is RuntimeValue.Bool && right is RuntimeValue.Bool -> left.value == right.value
        left is RuntimeValue.Number && right is RuntimeValue.Number -> left.value == right.value
        left is RuntimeValue.Text && right is RuntimeValue.Text -> left.value == right.value
        left is RuntimeValue.Array && right is RuntimeValue.Array -> left.value === right.value
        left is RuntimeValue.Other && right is RuntimeValue.Other -> left.value === right.value
        else -> false
    }

    private fun readScopeValue(
        context: ConditionContext?,
        scope: ConditionScope,
        key: String,
    ): RuntimeValue {
        val bucket = context?.scopeMap(scope) ?: return RuntimeValue.Unknown
        if (!bucket.containsKey(key)) return RuntimeValue.Unknown
        return toRuntimeValue(bucket[key])
    }

    private fun toRuntimeValue(raw: Any?): RuntimeValue = when (raw) {
        null -> RuntimeValue.Null
        is Boolean -> RuntimeValue.Bool(raw)
        is Number -> {
            val d = raw.toDouble()
            if (!d.isFinite()) RuntimeValue.Unknown else RuntimeValue.Number(if (d == 0.0) 0.0 else d)
        }
        is String -> RuntimeValue.Text(raw)
        is List<*> -> RuntimeValue.Array(raw)
        is Array<*> -> RuntimeValue.Array(raw)
        else -> RuntimeValue.Other(raw)
    }

    private fun isDigit(ch: Char): Boolean = ch in '0'..'9'
    private fun isIdentStart(ch: Char): Boolean = ch in 'A'..'Z' || ch in 'a'..'z' || ch == '_'
    private fun isIdentPart(ch: Char): Boolean =
        isIdentStart(ch) || isDigit(ch) || ch == '.' || ch == ':' || ch == '-'
    private fun isWhitespace(ch: Char): Boolean = ch == ' ' || ch == '\t' || ch == '\n' || ch == '\r'

    private fun tokenLabel(token: Token): String = when (token) {
        is Token.Op -> token.value
        is Token.LParen -> "("
        is Token.RParen -> ")"
        is Token.Literal -> when (val lit = token.value) {
            is ConditionLiteral.Bool -> lit.value.toString()
            is ConditionLiteral.Number -> lit.value.toString()
            is ConditionLiteral.Text -> lit.value
            ConditionLiteral.Null -> "null"
        }
        is Token.Selector -> "${token.scope.wireValue}.${token.key}"
        is Token.Eof -> ""
    }

    private fun tokenize(source: String): List<Token> {
        val tokens = ArrayList<Token>()
        var index = 0
        while (index < source.length) {
            val ch = source[index]
            if (isWhitespace(ch)) {
                index += 1
                continue
            }
            if (index + 1 < source.length) {
                val two = source.substring(index, index + 2)
                if (two == "&&" || two == "||" || two == "==" || two == "!=" || two == "<=" || two == ">=") {
                    tokens.add(Token.Op(two, index))
                    index += 2
                    continue
                }
            }
            when (ch) {
                '!', '<', '>' -> {
                    tokens.add(Token.Op(ch.toString(), index))
                    index += 1
                }
                '(' -> {
                    tokens.add(Token.LParen(index))
                    index += 1
                }
                ')' -> {
                    tokens.add(Token.RParen(index))
                    index += 1
                }
                '"', '\'' -> {
                    val (token, next) = readString(source, index)
                    tokens.add(token)
                    index = next
                }
                '-', in '0'..'9' -> {
                    val (token, next) = readNumber(source, index)
                    tokens.add(token)
                    index = next
                }
                '&', '|', '=' -> throw ParseFailure("unexpected \"$ch\"; did you mean \"$ch$ch\"?", index)
                else -> if (isIdentStart(ch)) {
                    val (token, next) = readIdentifier(source, index)
                    tokens.add(token)
                    index = next
                } else {
                    throw ParseFailure("unexpected character \"$ch\"", index)
                }
            }
        }
        tokens.add(Token.Eof(source.length))
        return tokens
    }

    private fun readString(source: String, start: Int): Pair<Token.Literal, Int> {
        val quote = source[start]
        var index = start + 1
        val sb = StringBuilder()
        while (index < source.length) {
            val ch = source[index]
            if (ch == quote) {
                return Token.Literal(ConditionLiteral.Text(sb.toString()), start) to (index + 1)
            }
            if (ch == '\\') {
                if (index + 1 >= source.length) {
                    throw ParseFailure("unterminated string escape", index)
                }
                when (val next = source[index + 1]) {
                    '\\', '\'', '"' -> sb.append(next)
                    'n' -> sb.append('\n')
                    't' -> sb.append('\t')
                    else -> throw ParseFailure("unsupported escape sequence \"\\$next\"", index)
                }
                index += 2
                continue
            }
            sb.append(ch)
            index += 1
        }
        throw ParseFailure("unterminated string literal", start)
    }

    private fun readNumber(source: String, start: Int): Pair<Token.Literal, Int> {
        var index = start
        if (source[index] == '-') {
            index += 1
            if (index >= source.length || !isDigit(source[index])) {
                throw ParseFailure("unexpected '-' in condition expression", start)
            }
        }
        while (index < source.length && isDigit(source[index])) index += 1
        if (index < source.length && source[index] == '.') {
            index += 1
            if (index >= source.length || !isDigit(source[index])) {
                throw ParseFailure("invalid number literal", start)
            }
            while (index < source.length && isDigit(source[index])) index += 1
        }
        if (index < source.length && (source[index] == '.' || isIdentStart(source[index]))) {
            throw ParseFailure("invalid number literal", start)
        }
        val raw = source.substring(start, index)
        val parsed = raw.toDoubleOrNull()
        if (parsed == null || !parsed.isFinite()) {
            throw ParseFailure("number literal \"$raw\" is out of range", start)
        }
        val normalized = if (parsed == 0.0) 0.0 else parsed
        return Token.Literal(ConditionLiteral.Number(normalized), start) to index
    }

    private fun readIdentifier(source: String, start: Int): Pair<Token, Int> {
        var index = start + 1
        while (index < source.length && isIdentPart(source[index])) index += 1
        val raw = source.substring(start, index)

        when (raw) {
            "true" -> return Token.Literal(ConditionLiteral.Bool(true), start) to index
            "false" -> return Token.Literal(ConditionLiteral.Bool(false), start) to index
            "null" -> return Token.Literal(ConditionLiteral.Null, start) to index
            "includes" -> return Token.Op("includes", start) to index
        }

        val firstDot = raw.indexOf('.')
        if (firstDot == -1) {
            throw ParseFailure(
                "unknown identifier \"$raw\"; selectors must use <scope>.<key> where scope is one of: $scopeListText",
                start,
            )
        }
        val scopeName = raw.substring(0, firstDot)
        val key = raw.substring(firstDot + 1)
        val scope = ConditionScope.fromWireValue(scopeName)
            ?: throw ParseFailure(
                "unknown condition scope \"$scopeName\"; expected one of: $scopeListText",
                start,
            )
        if (key.isEmpty()) {
            throw ParseFailure("missing selector key after \"$scopeName.\"", start)
        }
        if (key.startsWith('.') || key.endsWith('.')) {
            throw ParseFailure("selector key \"$key\" must not start or end with \".\"", start + firstDot + 1)
        }
        if (key.contains("..")) {
            throw ParseFailure("selector key \"$key\" must not contain \"..\"", start + firstDot + 1)
        }
        if (!selectorKeyRegex.matches(key)) {
            throw ParseFailure("invalid selector key \"$key\"", start + firstDot + 1)
        }
        if (scope == ConditionScope.PACKAGE && !packageFieldTypes.containsKey(key)) {
            throw ParseFailure(
                "unknown package field \"$key\"; supported package fields: $packageFieldListText",
                start + firstDot + 1,
            )
        }
        return Token.Selector(scope, key, start) to index
    }

    private fun staticTypeOf(node: ConditionAst): String = when (node) {
        is ConditionAst.Literal -> when (node.value) {
            ConditionLiteral.Null -> "null"
            is ConditionLiteral.Bool -> "boolean"
            is ConditionLiteral.Number -> "number"
            is ConditionLiteral.Text -> "string"
        }
        is ConditionAst.Selector -> if (node.scope == ConditionScope.PACKAGE) {
            packageFieldTypes[node.key] ?: "unknown"
        } else {
            "unknown"
        }
        is ConditionAst.Unary, is ConditionAst.Binary -> "boolean"
    }

    private fun literalTypeName(literal: ConditionLiteral): String = when (literal) {
        ConditionLiteral.Null -> "null"
        is ConditionLiteral.Bool -> "boolean"
        is ConditionLiteral.Number -> "number"
        is ConditionLiteral.Text -> "string"
    }

    private fun formatLiteralJson(literal: ConditionLiteral): String = when (literal) {
        ConditionLiteral.Null -> "null"
        is ConditionLiteral.Bool -> literal.value.toString()
        is ConditionLiteral.Number -> {
            val d = literal.value
            if (d.isFinite() && d % 1.0 == 0.0 && d >= Long.MIN_VALUE.toDouble() && d <= Long.MAX_VALUE.toDouble()) {
                d.toLong().toString()
            } else {
                d.toString()
            }
        }
        is ConditionLiteral.Text -> JsonPrimitive(literal.value).toString()
    }

    private fun validatePackageLiteral(
        selector: ConditionAst.Selector,
        literal: ConditionAst.Literal,
        operator: String,
    ) {
        val field = selector.key
        val value = literal.value
        if (field == "offerType") {
            if (value !is ConditionLiteral.Text) {
                throw ParseFailure(
                    "compares \"package.offerType\" against ${literalTypeName(value)} literal ${formatLiteralJson(value)}; expected one of: $packageOfferTypeListText",
                    0,
                )
            }
            if (value.value !in packageOfferTypes) {
                throw ParseFailure(
                    "invalid package.offerType value ${formatLiteralJson(value)}; expected one of: $packageOfferTypeListText",
                    0,
                )
            }
            return
        }
        val fieldType = packageFieldTypes[field] ?: return
        if (value is ConditionLiteral.Null) {
            if (field == "hasOffer") {
                throw ParseFailure(
                    "compares \"package.hasOffer\" (boolean) against null literal null; expected true or false",
                    0,
                )
            }
            if (operator in orderingOps) {
                throw ParseFailure("cannot order \"package.$field\" ($fieldType) against null", 0)
            }
            return
        }
        val valueType = literalTypeName(value)
        if (valueType != fieldType) {
            throw ParseFailure(
                "compares \"package.$field\" ($fieldType) against $valueType literal ${formatLiteralJson(value)}",
                0,
            )
        }
    }

    private fun validatePackageAst(node: ConditionAst, expectsBoolean: Boolean) {
        when (node) {
            is ConditionAst.Selector -> {
                if (!expectsBoolean || node.scope != ConditionScope.PACKAGE) return
                val fieldType = packageFieldTypes[node.key] ?: return
                if (fieldType != "boolean") {
                    throw ParseFailure("cannot use \"package.${node.key}\" ($fieldType) as a boolean", 0)
                }
            }
            is ConditionAst.Unary -> {
                val operand = node.operand
                if (operand is ConditionAst.Selector && operand.scope == ConditionScope.PACKAGE) {
                    val fieldType = packageFieldTypes[operand.key] ?: return
                    if (fieldType != "boolean") {
                        throw ParseFailure("cannot negate \"package.${operand.key}\" ($fieldType); expected boolean", 0)
                    }
                    return
                }
                validatePackageAst(operand, expectsBoolean = true)
            }
            is ConditionAst.Binary -> {
                if (node.operator == "&&" || node.operator == "||") {
                    validatePackageAst(node.left, expectsBoolean = true)
                    validatePackageAst(node.right, expectsBoolean = true)
                    return
                }
                val leftPkg = (node.left as? ConditionAst.Selector)?.takeIf { it.scope == ConditionScope.PACKAGE }
                val rightPkg = (node.right as? ConditionAst.Selector)?.takeIf { it.scope == ConditionScope.PACKAGE }
                if (node.operator in orderingOps) {
                    for (sel in listOfNotNull(leftPkg, rightPkg)) {
                        if (sel.key == "hasOffer") {
                            throw ParseFailure("cannot order \"package.hasOffer\" (boolean) with \"${node.operator}\"", 0)
                        }
                        if (sel.key == "offerType") {
                            throw ParseFailure("cannot order \"package.offerType\" with \"${node.operator}\"; use == or !=", 0)
                        }
                    }
                }
                when {
                    leftPkg != null && node.right is ConditionAst.Literal ->
                        validatePackageLiteral(leftPkg, node.right, node.operator)
                    rightPkg != null && node.left is ConditionAst.Literal ->
                        validatePackageLiteral(rightPkg, node.left, node.operator)
                    leftPkg != null && rightPkg != null -> {
                        val lt = packageFieldTypes[leftPkg.key]
                        val rt = packageFieldTypes[rightPkg.key]
                        if (lt != null && rt != null && lt != rt) {
                            throw ParseFailure("compares \"package.${leftPkg.key}\" ($lt) against \"package.${rightPkg.key}\" ($rt)", 0)
                        }
                    }
                    leftPkg != null -> {
                        val lt = packageFieldTypes[leftPkg.key]
                        val rt = staticTypeOf(node.right)
                        if (lt != null && rt != "unknown" && rt != "null" && rt != lt) {
                            throw ParseFailure("compares \"package.${leftPkg.key}\" ($lt) against $rt expression", 0)
                        }
                    }
                    rightPkg != null -> {
                        val rt = packageFieldTypes[rightPkg.key]
                        val lt = staticTypeOf(node.left)
                        if (rt != null && lt != "unknown" && lt != "null" && lt != rt) {
                            throw ParseFailure("compares \"package.${rightPkg.key}\" ($rt) against $lt expression", 0)
                        }
                    }
                }
                validatePackageAst(node.left, expectsBoolean = false)
                validatePackageAst(node.right, expectsBoolean = false)
            }
            is ConditionAst.Literal -> Unit
        }
    }

    private fun validateIncludesAst(node: ConditionAst) {
        when (node) {
            is ConditionAst.Unary -> validateIncludesAst(node.operand)
            is ConditionAst.Binary -> {
                if (node.operator == "includes") {
                    val left = node.left
                    if (left !is ConditionAst.Selector) {
                        throw ParseFailure("operator \"includes\" requires an answer.<name> selector on the left", 0)
                    }
                    if (left.scope != ConditionScope.ANSWER) {
                        throw ParseFailure(
                            "operator \"includes\" only supports the answer scope, not \"${left.scope.wireValue}.${left.key}\"",
                            0,
                        )
                    }
                    val right = node.right
                    if (right !is ConditionAst.Literal || right.value !is ConditionLiteral.Text) {
                        val got = when (right) {
                            is ConditionAst.Literal -> if (right.value is ConditionLiteral.Null) {
                                "null"
                            } else {
                                "${literalTypeName(right.value)} literal ${formatLiteralJson(right.value)}"
                            }
                            is ConditionAst.Selector -> "selector expression"
                            is ConditionAst.Unary -> "unary expression"
                            is ConditionAst.Binary -> "binary expression"
                        }
                        throw ParseFailure("operator \"includes\" requires a string literal on the right, not $got", 0)
                    }
                    return
                }
                validateIncludesAst(node.left)
                validateIncludesAst(node.right)
            }
            else -> Unit
        }
    }

    private class Parser(private val tokens: List<Token>) {
        private var cursor = 0
        var nodeCount = 0
            private set
        private var parenDepth = 0
        private var unaryDepth = 0

        fun peek(): Token = tokens[cursor]
        private fun consume(): Token = tokens[cursor++]

        private fun countNode(position: Int) {
            nodeCount += 1
            if (nodeCount > CONDITION_MAX_NODES) {
                throw ParseFailure("condition expression exceeds maximum of $CONDITION_MAX_NODES nodes", position)
            }
        }

        private fun checkDepth(depth: Int, position: Int): Int {
            if (depth > CONDITION_MAX_DEPTH) {
                throw ParseFailure("condition expression exceeds maximum depth of $CONDITION_MAX_DEPTH", position)
            }
            return depth
        }

        fun parseOr(): Pair<ConditionAst, Int> {
            var current = parseAnd()
            while (true) {
                val tok = peek()
                if (tok !is Token.Op || tok.value != "||") break
                consume()
                countNode(tok.position)
                val right = parseAnd()
                val depth = checkDepth(1 + maxOf(current.second, right.second), tok.position)
                current = ConditionAst.Binary("||", current.first, right.first) to depth
            }
            return current
        }

        private fun parseAnd(): Pair<ConditionAst, Int> {
            var current = parseComparison()
            while (true) {
                val tok = peek()
                if (tok !is Token.Op || tok.value != "&&") break
                consume()
                countNode(tok.position)
                val right = parseComparison()
                val depth = checkDepth(1 + maxOf(current.second, right.second), tok.position)
                current = ConditionAst.Binary("&&", current.first, right.first) to depth
            }
            return current
        }

        private fun parseComparison(): Pair<ConditionAst, Int> {
            val left = parseUnary()
            val tok = peek()
            if (tok is Token.Op && tok.value in comparisonOps) {
                consume()
                countNode(tok.position)
                val right = parseUnary()
                val next = peek()
                if (next is Token.Op && next.value in comparisonOps) {
                    throw ParseFailure(
                        "comparisons cannot be chained; combine them with && or ||",
                        next.position,
                    )
                }
                val depth = checkDepth(1 + maxOf(left.second, right.second), tok.position)
                return ConditionAst.Binary(tok.value, left.first, right.first) to depth
            }
            return left
        }

        private fun parseUnary(): Pair<ConditionAst, Int> {
            val tok = peek()
            if (tok is Token.Op && tok.value == "!") {
                consume()
                countNode(tok.position)
                unaryDepth += 1
                if (unaryDepth >= CONDITION_MAX_DEPTH) {
                    unaryDepth -= 1
                    throw ParseFailure("condition expression exceeds maximum depth of $CONDITION_MAX_DEPTH", tok.position)
                }
                val operand = try {
                    parseUnary()
                } finally {
                    unaryDepth -= 1
                }
                val depth = checkDepth(1 + operand.second, tok.position)
                return ConditionAst.Unary("!", operand.first) to depth
            }
            return parsePrimary()
        }

        private fun parsePrimary(): Pair<ConditionAst, Int> {
            val tok = peek()
            return when (tok) {
                is Token.Literal -> {
                    consume()
                    countNode(tok.position)
                    ConditionAst.Literal(tok.value) to 1
                }
                is Token.Selector -> {
                    consume()
                    countNode(tok.position)
                    ConditionAst.Selector(tok.scope, tok.key) to 1
                }
                is Token.LParen -> {
                    consume()
                    parenDepth += 1
                    if (parenDepth > MAX_PAREN_DEPTH) {
                        parenDepth -= 1
                        throw ParseFailure("condition expression parentheses are nested too deeply", tok.position)
                    }
                    val inner = try {
                        parseOr()
                    } finally {
                        parenDepth -= 1
                    }
                    val close = peek()
                    if (close !is Token.RParen) {
                        throw ParseFailure("expected \")\"", close.position)
                    }
                    consume()
                    inner
                }
                is Token.Eof -> throw ParseFailure("unexpected end of condition expression", tok.position)
                else -> throw ParseFailure("unexpected token \"${tokenLabel(tok)}\"", tok.position)
            }
        }
    }
}
