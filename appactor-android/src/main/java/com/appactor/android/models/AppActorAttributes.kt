package com.appactor.android.models

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Date
import java.util.Locale

public sealed class AppActorAttributeValue {
    internal abstract fun toJsonElement(): JsonElement

    public data class StringValue(public val value: String) : AppActorAttributeValue() {
        override fun toJsonElement(): JsonElement = JsonPrimitive(value)
    }

    public data class NumberValue(public val value: Double) : AppActorAttributeValue() {
        init {
            require(value.isFinite()) { "Attribute number value must be finite." }
        }

        override fun toJsonElement(): JsonElement = JsonPrimitive(value)
    }

    public data class BooleanValue(public val value: Boolean) : AppActorAttributeValue() {
        override fun toJsonElement(): JsonElement = JsonPrimitive(value)
    }

    public data class DateValue(public val value: Date) : AppActorAttributeValue() {
        override fun toJsonElement(): JsonElement = JsonObject(
            mapOf(
                "value" to JsonPrimitive(AppActorIso8601.format(value)),
                "valueType" to JsonPrimitive("date"),
            ),
        )
    }

    public data class StringArrayValue(public val value: List<String>) : AppActorAttributeValue() {
        override fun toJsonElement(): JsonElement = JsonArray(value.map(::JsonPrimitive))
    }

    public data class NumberArrayValue(public val value: List<Double>) : AppActorAttributeValue() {
        init {
            require(value.all(Double::isFinite)) { "Attribute number array values must be finite." }
        }

        override fun toJsonElement(): JsonElement = JsonArray(value.map(::JsonPrimitive))
    }

    public data class BooleanArrayValue(public val value: List<Boolean>) : AppActorAttributeValue() {
        override fun toJsonElement(): JsonElement = JsonArray(value.map(::JsonPrimitive))
    }

    /**
     * The value as sent in an attribute PATCH. The backend infers an array's type from its items,
     * so an empty array would be taken as string_array and fix the key's app-wide definition to
     * that. Number and boolean arrays therefore state their type.
     */
    internal fun toAttributePatchElement(): JsonElement {
        val valueType = when (this) {
            is NumberArrayValue -> "number_array"
            is BooleanArrayValue -> "boolean_array"
            else -> return toJsonElement()
        }
        return JsonObject(mapOf("value" to toJsonElement(), "valueType" to JsonPrimitive(valueType)))
    }

    public companion object {
        @JvmStatic
        public fun string(value: String): AppActorAttributeValue = StringValue(value)

        @JvmStatic
        public fun number(value: Double): AppActorAttributeValue = NumberValue(value)

        @JvmStatic
        public fun number(value: Int): AppActorAttributeValue = NumberValue(value.toDouble())

        @JvmStatic
        public fun bool(value: Boolean): AppActorAttributeValue = BooleanValue(value)

        @JvmStatic
        public fun date(value: Date): AppActorAttributeValue = DateValue(value)

        @JvmStatic
        public fun stringArray(value: List<String>): AppActorAttributeValue = StringArrayValue(value)

        @JvmStatic
        public fun numberArray(value: List<Double>): AppActorAttributeValue = NumberArrayValue(value)

        @JvmStatic
        public fun boolArray(value: List<Boolean>): AppActorAttributeValue = BooleanArrayValue(value)
    }
}

internal object AppActorAttributeReservedKeys {
    const val email = "\$email"
    const val displayName = "\$displayName"
    const val phoneNumber = "\$phoneNumber"
    const val bundleId = "\$bundleId"
    const val locale = "\$locale"
    const val timezone = "\$timezone"
    const val platform = "\$platform"
    const val platformFlavor = "\$platformFlavor"
    const val platformVersion = "\$platformVersion"
    const val deviceModel = "\$deviceModel"
    const val osVersion = "\$osVersion"
    const val sdkVersion = "\$sdkVersion"
    const val appVersion = "\$appVersion"
    const val manufacturer = "\$manufacturer"
    const val osBuild = "\$osBuild"
    const val osApiLevel = "\$osApiLevel"
    const val appBuild = "\$appBuild"
    const val storefrontCountry = "\$storefrontCountry"
    const val ipCountry = "\$ipCountry"
    const val localeCountry = "\$localeCountry"

    val all: Set<String> = setOf(
        email,
        displayName,
        phoneNumber,
        bundleId,
        locale,
        timezone,
        platform,
        platformFlavor,
        platformVersion,
        deviceModel,
        osVersion,
        sdkVersion,
        appVersion,
        appBuild,
        manufacturer,
        osBuild,
        osApiLevel,
        storefrontCountry,
        ipCountry,
        localeCountry,
    )
}

internal object AppActorAttributesValidation {
    private const val maxKeyLength = 64
    private const val maxStringLength = 1_024
    private const val maxArrayLength = 20
    private val keyRegex = Regex("^[A-Za-z0-9_.:-]+$")
    private val legacyProfileCurrentAliases = setOf(
        "appVersion",
        "appBuild",
        "sdkVersion",
        "platform",
        "platformFlavor",
        "platformVersion",
        "osVersion",
        "deviceModel",
        "bundleId",
        "locale",
        "timezone",
        "storefrontCountry",
        "ipCountry",
        "localeCountry",
        "attConsentStatus",
        "deviceLocale",
        "userCountry",
        "userCountrySource",
    )
    private val advertisingIdAliases = setOf(
        "gpsadid",
        "gaid",
        "aaid",
        "aifa",
        "googleaid",
        "advertisingid",
        "androidadid",
        "fireadid",
        "amid",
        "amazonadid",
        "idfa",
        "iosifa",
        "ifa",
    )

    fun isAdvertisingIdAlias(key: String): Boolean {
        val compact = key.trim().lowercase(Locale.US).filterNot { it in "_.:-" || it.isWhitespace() }
        return compact in advertisingIdAliases
    }

    /**
     * Whether a previously persisted queue key is still permitted to be kept and flushed.
     * Drops removed reserved `$` keys (integrations, ad IDs, ad consent, push forwarding,
     * general attribution), `integration.*`, legacy `attConsentStatus`, and ad-ID aliases.
     */
    fun isAllowedQueuedAttributeKey(key: String): Boolean {
        val normalized = key.trim()
        if (normalized.isEmpty()) return false
        if (normalized.startsWith("$")) {
            return AppActorAttributeReservedKeys.all.contains(normalized)
        }
        if (normalized.startsWith("integration.", ignoreCase = true)) return false
        if (normalized == "attConsentStatus") return false
        if (isAdvertisingIdAlias(normalized)) return false
        return true
    }

    fun normalizeCustomKey(key: String): String {
        val normalized = key.trim()
        require(normalized.isNotEmpty()) { "Attribute key must not be blank." }
        require(normalized.length <= maxKeyLength) { "Attribute key must be at most $maxKeyLength characters." }
        require(keyRegex.matches(normalized)) {
            "Attribute key may only contain letters, numbers, underscore, dot, colon, or dash."
        }
        require(!normalized.startsWith("$")) {
            "Custom attribute keys must not start with '$'. Use the reserved helper APIs instead."
        }
        require(!normalized.startsWith("appactor.", ignoreCase = true)) {
            "Custom attribute keys must not start with 'appactor.'."
        }
        require(!normalized.startsWith("integration.", ignoreCase = true)) {
            "Custom attribute keys must not start with 'integration.'."
        }
        require(!legacyProfileCurrentAliases.contains(normalized)) {
            "Custom attribute key '$normalized' is reserved for AppActor's automatic profile context. Use the reserved '$' helper key instead."
        }
        require(!isAdvertisingIdAlias(normalized)) {
            "Custom attribute key '$normalized' is reserved."
        }
        return normalized
    }

    fun normalizeReservedKey(key: String): String {
        val normalized = key.trim()
        require(normalized.startsWith("$")) { "Reserved attribute keys must start with '$'." }
        require(normalized.length <= maxKeyLength) { "Attribute key must be at most $maxKeyLength characters." }
        require(AppActorAttributeReservedKeys.all.contains(normalized)) {
            "Unknown reserved attribute key '$normalized'."
        }
        return normalized
    }

    fun validateValue(value: AppActorAttributeValue) {
        when (value) {
            is AppActorAttributeValue.StringValue -> validateString(value.value)
            is AppActorAttributeValue.NumberValue -> Unit
            is AppActorAttributeValue.BooleanValue -> Unit
            is AppActorAttributeValue.DateValue -> Unit
            is AppActorAttributeValue.StringArrayValue -> {
                validateArraySize(value.value.size)
                value.value.forEach(::validateString)
            }
            is AppActorAttributeValue.NumberArrayValue -> validateArraySize(value.value.size)
            is AppActorAttributeValue.BooleanArrayValue -> validateArraySize(value.value.size)
        }
    }

    fun validateEmail(value: String) {
        val normalized = value.trim()
        require(normalized == value && value.isNotEmpty()) {
            "Email must not be empty or padded with whitespace."
        }
        require(value.toByteArray(Charsets.UTF_8).size <= 320) {
            "Email must be at most 320 bytes."
        }
        require(Regex("^[^\\s@]+@[^\\s@]+\\.[^\\s@]+$").matches(value)) {
            "Email must be a valid email address."
        }
    }

    fun validatePhoneNumber(value: String) {
        val normalized = value.trim()
        require(normalized == value && value.isNotEmpty()) {
            "Phone number must not be empty or padded with whitespace."
        }
        require(value.toByteArray(Charsets.UTF_8).size <= 64) {
            "Phone number must be at most 64 bytes."
        }
        require(value.count(Char::isDigit) >= 3) {
            "Phone number must contain at least 3 digits."
        }
        require(Regex("^[+0-9().\\-\\s]+$").matches(value)) {
            "Phone number contains unsupported characters."
        }
    }

    private fun validateString(value: String) {
        require(value.toByteArray(Charsets.UTF_8).size <= maxStringLength) {
            "Attribute string values must be at most $maxStringLength bytes."
        }
    }

    private fun validateArraySize(size: Int) {
        require(size <= maxArrayLength) { "Attribute arrays must contain at most $maxArrayLength values." }
    }
}

internal object AppActorIso8601 {
    // Always prints milliseconds, unlike Instant.toString(). Immutable, so shared across threads.
    private val formatter = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
        .withZone(ZoneOffset.UTC)

    // From the millis, not Date#toInstant, which a java.sql.Date an app passes always throws from.
    fun format(date: Date): String = formatter.format(Instant.ofEpochMilli(date.time))
}
