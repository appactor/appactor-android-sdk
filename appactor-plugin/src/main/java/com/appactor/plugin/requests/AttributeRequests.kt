package com.appactor.plugin.requests

import com.appactor.android.api.AppActor
import com.appactor.android.models.AppActorAttributeValue
import com.appactor.plugin.infrastructure.PluginCoder
import com.appactor.plugin.infrastructure.PluginRequest
import com.appactor.plugin.infrastructure.PluginRequestFactory
import com.appactor.plugin.infrastructure.PluginResult
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

internal class SetAttributesRequest private constructor(
    private val attributes: Map<String, AppActorAttributeValue>,
) : PluginRequest {

    override suspend fun execute(): PluginResult {
        AppActor.setAttributes(attributes)
        return PluginResult.successVoid
    }

    companion object : PluginRequestFactory {
        override val method: String = "set_attributes"
        override fun create(json: String): PluginRequest {
            val p = PluginCoder.json.decodeFromString(Params.serializer(), json)
            return SetAttributesRequest(AttributePluginParsing.toAttributeMap(p.attributes))
        }

        @Serializable
        private data class Params(val attributes: Map<String, JsonElement>)
    }
}

internal class SetAttributeRequest private constructor(
    private val key: String,
    private val value: AppActorAttributeValue,
) : PluginRequest {

    override suspend fun execute(): PluginResult {
        AppActor.setAttribute(key, value)
        return PluginResult.successVoid
    }

    companion object : PluginRequestFactory {
        override val method: String = "set_attribute"
        override fun create(json: String): PluginRequest {
            val p = PluginCoder.json.decodeFromString(Params.serializer(), json)
            val value = AttributePluginParsing.toAttributeValue(p.value)
                ?: throw IllegalArgumentException("set_attribute value must not be null; use unset_attribute.")
            return SetAttributeRequest(p.key, value)
        }

        @Serializable
        private data class Params(
            val key: String,
            val value: JsonElement,
        )
    }
}

internal class UnsetAttributeRequest private constructor(
    private val key: String,
) : PluginRequest {

    override suspend fun execute(): PluginResult {
        AppActor.unsetAttribute(key)
        return PluginResult.successVoid
    }

    companion object : PluginRequestFactory {
        override val method: String = "unset_attribute"
        override fun create(json: String): PluginRequest {
            val p = PluginCoder.json.decodeFromString(Params.serializer(), json)
            return UnsetAttributeRequest(p.key)
        }

        @Serializable
        private data class Params(val key: String)
    }
}

internal class SetEmailRequest private constructor(
    private val value: String?,
) : PluginRequest {

    override suspend fun execute(): PluginResult {
        AppActor.setEmail(value)
        return PluginResult.successVoid
    }

    companion object : PluginRequestFactory {
        override val method: String = "set_email"
        override fun create(json: String): PluginRequest {
            return SetEmailRequest(
                ReservedAttributeHelperParsing.value(
                    json = json,
                    method = method,
                    canonicalKey = "value",
                    legacyKey = "email",
                )
            )
        }
    }
}

internal class SetDisplayNameRequest private constructor(
    private val value: String?,
) : PluginRequest {

    override suspend fun execute(): PluginResult {
        AppActor.setDisplayName(value)
        return PluginResult.successVoid
    }

    companion object : PluginRequestFactory {
        override val method: String = "set_display_name"
        override fun create(json: String): PluginRequest {
            return SetDisplayNameRequest(
                ReservedAttributeHelperParsing.value(
                    json = json,
                    method = method,
                    canonicalKey = "value",
                    legacyKey = "display_name",
                )
            )
        }
    }
}

internal class SetPhoneNumberRequest private constructor(
    private val value: String?,
) : PluginRequest {

    override suspend fun execute(): PluginResult {
        AppActor.setPhoneNumber(value)
        return PluginResult.successVoid
    }

    companion object : PluginRequestFactory {
        override val method: String = "set_phone_number"
        override fun create(json: String): PluginRequest {
            return SetPhoneNumberRequest(
                ReservedAttributeHelperParsing.value(
                    json = json,
                    method = method,
                    canonicalKey = "value",
                    legacyKey = "phone_number",
                )
            )
        }
    }
}

private object ReservedAttributeHelperParsing {
    fun value(
        json: String,
        method: String,
        canonicalKey: String,
        legacyKey: String,
    ): String? {
        val root = PluginCoder.json.parseToJsonElement(json).jsonObject
        val element = when {
            root.containsKey(canonicalKey) -> root[canonicalKey]
            root.containsKey(legacyKey) -> root[legacyKey]
            else -> throw IllegalArgumentException("$method requires '$canonicalKey' or '$legacyKey'; pass null to clear.")
        }
        if (element == null || element is JsonNull) return null
        val primitive = element as? JsonPrimitive
            ?: throw IllegalArgumentException("$method value must be a string or null.")
        require(primitive.isString) {
            "$method value must be a string or null."
        }
        return primitive.content
    }
}

private object AttributePluginParsing {
    fun toAttributeMap(input: Map<String, JsonElement>): Map<String, AppActorAttributeValue> {
        return input.mapValues { (key, value) ->
            toAttributeValue(value)
                ?: throw IllegalArgumentException("Attribute '$key' value must not be null; use unset_attribute.")
        }
    }

    fun toAttributeValue(element: JsonElement): AppActorAttributeValue? {
        if (element is JsonNull) return null
        if (element is JsonPrimitive) {
            if (element.isString) return AppActorAttributeValue.string(element.content)
            element.booleanOrNull?.let { return AppActorAttributeValue.bool(it) }
            element.doubleOrNull?.let { return AppActorAttributeValue.number(it) }
        }
        if (element is JsonArray) {
            return arrayValue(element)
        }
        if (element is JsonObject) {
            return objectValue(element)
        }
        throw IllegalArgumentException("Unsupported attribute value shape.")
    }

    private fun parseIsoDate(value: String?): Date? {
        val raw = value?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val normalized = normalizeIsoFraction(raw)
        return DATE_FORMATS.firstNotNullOfOrNull { format ->
            runCatching {
                synchronized(format) { format.parse(normalized) }
            }.getOrNull()
        }
    }

    private fun normalizeIsoFraction(value: String): String {
        val match = ISO_UTC_FRACTION_RE.matchEntire(value) ?: return value
        val fraction = match.groupValues[2].takeIf { it.isNotEmpty() } ?: return value
        val millis = fraction.take(3).padEnd(3, '0')
        return "${match.groupValues[1]}.$millis${match.groupValues[3]}"
    }

    private fun arrayValue(array: JsonArray): AppActorAttributeValue {
        if (array.isEmpty()) return AppActorAttributeValue.stringArray(emptyList())
        val primitives = array.jsonArray.map { it.jsonPrimitive }
        if (primitives.all { it.isString }) {
            return AppActorAttributeValue.stringArray(primitives.map { it.content })
        }
        val booleans = primitives.map { it.booleanOrNull }
        if (booleans.all { it != null }) {
            return AppActorAttributeValue.boolArray(booleans.filterNotNull())
        }
        val numbers = primitives.map { it.doubleOrNull }
        if (numbers.all { it != null }) {
            return AppActorAttributeValue.numberArray(numbers.filterNotNull())
        }
        throw IllegalArgumentException("Attribute arrays must contain only strings, numbers, or booleans.")
    }

    private fun objectValue(obj: JsonObject): AppActorAttributeValue {
        val rawType = obj["valueType"]?.jsonPrimitive?.contentOrNull
            ?: obj["value_type"]?.jsonPrimitive?.contentOrNull
        if (rawType == "date") {
            val rawValue = obj["value"]?.jsonPrimitive?.contentOrNull
                ?: throw IllegalArgumentException("Date attribute envelope requires a value.")
            val parsed = parseIsoDate(rawValue)
                ?: throw IllegalArgumentException("Date attribute envelope has an invalid ISO-8601 value.")
            return AppActorAttributeValue.date(parsed)
        }
        throw IllegalArgumentException("Unsupported attribute object envelope.")
    }

    private val DATE_FORMATS: List<SimpleDateFormat> = listOf(
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US),
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US),
    ).onEach { it.timeZone = TimeZone.getTimeZone("UTC") }

    private val ISO_UTC_FRACTION_RE = Regex("^(\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2})(?:\\.(\\d{1,9}))?(Z)$")
}
