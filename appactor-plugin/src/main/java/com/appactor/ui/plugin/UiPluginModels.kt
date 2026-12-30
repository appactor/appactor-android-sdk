package com.appactor.ui.plugin

import com.appactor.android.api.AppActor
import com.appactor.android.models.AppActorAttributeValue
import com.appactor.ui.ScreenCustomActionResult
import com.appactor.ui.ScreenError
import com.appactor.ui.ScreenEvent
import com.appactor.ui.ScreenPurchaseOutcome
import com.appactor.ui.ScreenRestoreOutcome
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put
import java.math.BigDecimal
import java.time.Instant
import java.time.OffsetDateTime
import java.util.Base64
import java.util.Date

internal enum class UiPluginPermissionStatus {
    GRANTED,
    DENIED,
    CANCELLED,
    RESTRICTED,
    UNAVAILABLE,
}

@Serializable
internal data class UiPluginError(
    val code: Int,
    val message: String,
    val detail: String = "",
)

internal class UiPluginDecodeException(
    val detail: String,
) : IllegalArgumentException(detail)

internal object UiPluginResult {
    fun success(payload: JsonElement): String =
        """{"success":${UiPluginModels.json.encodeToString(JsonElement.serializer(), payload)}}"""

    fun successVoid(): String = """{"success":true}"""

    fun error(code: Int, message: String, detail: String = ""): String {
        return try {
            val encoded = UiPluginModels.json.encodeToString(
                UiPluginError.serializer(),
                UiPluginError(code = code, message = message, detail = detail),
            )
            """{"error":$encoded}"""
        } catch (_: Throwable) {
            """{"error":{"code":${UiPluginModels.ERROR_ENCODING_FAILED},"message":"Failed to encode error","detail":""}}"""
        }
    }

    fun fromScreenError(error: ScreenError): String = when (error) {
        ScreenError.NotConfigured ->
            this.error(UiPluginModels.ERROR_SCREEN_NOT_CONFIGURED, "AppActorUI is not configured.")
        ScreenError.Timeout ->
            this.error(UiPluginModels.ERROR_SCREEN_TIMEOUT, "Screen operation timed out.")
        is ScreenError.Skipped ->
            this.error(UiPluginModels.ERROR_SCREEN_SKIPPED, "Screen presentation was skipped.", error.reason)
        ScreenError.AlreadyPresented ->
            this.error(UiPluginModels.ERROR_SCREEN_ALREADY_PRESENTED, "Another screen is already presented.")
        ScreenError.NoPresenter ->
            this.error(UiPluginModels.ERROR_SCREEN_NO_PRESENTER, "No active presenter is available.")
        is ScreenError.Failed ->
            this.error(UiPluginModels.ERROR_SCREEN_FAILED, "Screen operation failed.", error.message)
    }
}

internal object UiPluginModels {
    const val CONTRACT_VERSION: Int = 1
    const val PLATFORM: String = "android"
    const val MIN_TIMEOUT_MS: Long = 1L
    const val MAX_TIMEOUT_MS: Long = 3_600_000L
    private val MIN_TIMEOUT_BD: BigDecimal = BigDecimal.valueOf(MIN_TIMEOUT_MS)
    private val MAX_TIMEOUT_BD: BigDecimal = BigDecimal.valueOf(MAX_TIMEOUT_MS)

    const val ERROR_ENCODING_FAILED: Int = 1001
    const val ERROR_DECODING_FAILED: Int = 1002
    const val ERROR_UNKNOWN_METHOD: Int = 1003
    const val ERROR_MISSING_CONTEXT: Int = 1004
    const val ERROR_MISSING_ACTIVITY: Int = 1005

    const val ERROR_SCREEN_NOT_CONFIGURED: Int = 3001
    const val ERROR_SCREEN_TIMEOUT: Int = 3002
    const val ERROR_SCREEN_SKIPPED: Int = 3003
    const val ERROR_SCREEN_ALREADY_PRESENTED: Int = 3004
    const val ERROR_SCREEN_NO_PRESENTER: Int = 3005
    const val ERROR_SCREEN_FAILED: Int = 3006
    const val ERROR_UNSUPPORTED_CAPABILITY: Int = 3007
    const val ERROR_PROCESS_LOST: Int = 3008

    const val EVENT_SCREEN_EVENT: String = "screen_event"
    const val EVENT_SCREEN_ACTION_REQUESTED: String = "screen_action_requested"
    const val EVENT_SCREEN_PERMISSION_REQUESTED: String = "screen_permission_requested"
    const val EVENT_SCREEN_URL_OPEN_REQUESTED: String = "screen_url_open_requested"

    val CAPABILITIES: List<String> = listOf(
        "modal_presentation",
        "preview_presentation",
        "preload_placement",
        "custom_actions",
        "permission_requests",
        "external_url_handler",
        "offline_fallbacks",
        "screen_events",
    )

    val CAPABILITY_SET: Set<String> = CAPABILITIES.toSet()

    val METHODS: Set<String> = linkedSetOf(
        "get_ui_bridge_info",
        "check_ui_capabilities",
        "configure_ui",
        "preload_placement",
        "present_placement",
        "present_preview",
        "dismiss_screen",
        "register_screen_action",
        "unregister_screen_action",
        "complete_screen_action",
        "set_permission_handler_enabled",
        "complete_permission_request",
        "set_url_opener_enabled",
        "complete_url_open",
        "recover_presentation",
    )

    val json: Json = Json {
        encodeDefaults = true
        explicitNulls = true
        ignoreUnknownKeys = true
    }

    fun parseObject(rawJson: String): JsonObject {
        if (rawJson.isBlank()) {
            throw UiPluginDecodeException("Request payload must be a valid JSON object.")
        }
        val element = try {
            json.parseToJsonElement(rawJson)
        } catch (error: Throwable) {
            throw UiPluginDecodeException(error.message ?: "Invalid JSON payload.")
        }
        return element as? JsonObject
            ?: throw UiPluginDecodeException("Request payload must be a JSON object.")
    }

    fun requireNonBlankString(obj: JsonObject, key: String): String {
        val value = requireString(obj, key)
        if (value.isBlank()) {
            throw UiPluginDecodeException("Field '$key' must not be blank.")
        }
        return value
    }

    fun requireString(obj: JsonObject, key: String): String {
        val primitive = obj[key] as? JsonPrimitive
            ?: throw UiPluginDecodeException("Field '$key' must be a string.")
        if (!primitive.isString) {
            throw UiPluginDecodeException("Field '$key' must be a string.")
        }
        return primitive.content
    }

    fun optionalString(obj: JsonObject, key: String): String? {
        val element = obj[key] ?: return null
        if (element is JsonNull) return null
        val primitive = element as? JsonPrimitive
            ?: throw UiPluginDecodeException("Field '$key' must be a string or null.")
        if (!primitive.isString) {
            throw UiPluginDecodeException("Field '$key' must be a string or null.")
        }
        return primitive.content
    }

    fun optionalNonBlankString(obj: JsonObject, key: String): String? {
        val value = optionalString(obj, key) ?: return null
        if (value.isBlank()) {
            throw UiPluginDecodeException("Field '$key' must not be blank.")
        }
        return value
    }

    fun requireBoolean(obj: JsonObject, key: String): Boolean {
        val primitive = obj[key] as? JsonPrimitive
            ?: throw UiPluginDecodeException("Field '$key' must be a boolean.")
        if (primitive.isString) {
            throw UiPluginDecodeException("Field '$key' must be a boolean.")
        }
        return primitive.booleanOrNull
            ?: throw UiPluginDecodeException("Field '$key' must be a boolean.")
    }

    fun optionalBoolean(obj: JsonObject, key: String): Boolean? {
        val element = obj[key] ?: return null
        if (element is JsonNull) return null
        val primitive = element as? JsonPrimitive
            ?: throw UiPluginDecodeException("Field '$key' must be a boolean or null.")
        if (primitive.isString) {
            throw UiPluginDecodeException("Field '$key' must be a boolean or null.")
        }
        return primitive.booleanOrNull
            ?: throw UiPluginDecodeException("Field '$key' must be a boolean or null.")
    }

    fun optionalTimeoutMs(obj: JsonObject, key: String): Long? {
        val element = obj[key] ?: return null
        if (element is JsonNull) return null
        val primitive = element as? JsonPrimitive
            ?: throw UiPluginDecodeException("Field '$key' must be an integer between $MIN_TIMEOUT_MS and $MAX_TIMEOUT_MS.")
        if (primitive.isString || primitive.booleanOrNull != null) {
            throw UiPluginDecodeException("Field '$key' must be an integer between $MIN_TIMEOUT_MS and $MAX_TIMEOUT_MS.")
        }
        val decimal = primitive.content.toBigDecimalOrNull()
            ?: throw UiPluginDecodeException("Field '$key' must be an integer between $MIN_TIMEOUT_MS and $MAX_TIMEOUT_MS.")
        if (decimal < MIN_TIMEOUT_BD || decimal > MAX_TIMEOUT_BD) {
            throw UiPluginDecodeException("Field '$key' must be between $MIN_TIMEOUT_MS and $MAX_TIMEOUT_MS.")
        }
        return try {
            decimal.longValueExact()
        } catch (_: ArithmeticException) {
            throw UiPluginDecodeException("Field '$key' must be an integer between $MIN_TIMEOUT_MS and $MAX_TIMEOUT_MS.")
        }
    }

    fun requireStringArray(obj: JsonObject, key: String): List<String> {
        val array = obj[key] as? JsonArray
            ?: throw UiPluginDecodeException("Field '$key' must be an array of strings.")
        return parseStringArray(array, key)
    }

    fun optionalStringArray(obj: JsonObject, key: String): List<String>? {
        val element = obj[key] ?: return null
        if (element is JsonNull) return null
        val array = element as? JsonArray
            ?: throw UiPluginDecodeException("Field '$key' must be an array of strings.")
        return parseStringArray(array, key)
    }

    private fun parseStringArray(array: JsonArray, key: String): List<String> {
        return array.map { item ->
            val primitive = item as? JsonPrimitive
                ?: throw UiPluginDecodeException("Field '$key' must contain only strings.")
            if (!primitive.isString) {
                throw UiPluginDecodeException("Field '$key' must contain only strings.")
            }
            primitive.content
        }
    }

    fun decodeStrictBase64(raw: String, fieldName: String): ByteArray {
        if (raw.isEmpty() || raw.any { it.isWhitespace() } || raw.length % 4 != 0) {
            throw UiPluginDecodeException("Field '$fieldName' must be valid strict base64.")
        }
        val decoded = try {
            Base64.getDecoder().decode(raw)
        } catch (_: IllegalArgumentException) {
            throw UiPluginDecodeException("Field '$fieldName' must be valid strict base64.")
        }
        if (decoded.isEmpty() || Base64.getEncoder().encodeToString(decoded) != raw) {
            throw UiPluginDecodeException("Field '$fieldName' must be valid strict base64.")
        }
        return decoded
    }

    fun parseFallbackScreens(obj: JsonObject): Map<String, ByteArray> {
        val element = obj["fallback_screens"] ?: return emptyMap()
        if (element is JsonNull) return emptyMap()
        val map = element as? JsonObject
            ?: throw UiPluginDecodeException("Field 'fallback_screens' must be an object.")
        val result = LinkedHashMap<String, ByteArray>(map.size)
        for ((placementKey, value) in map) {
            if (placementKey.isBlank()) {
                throw UiPluginDecodeException("Fallback screen placement key must not be blank.")
            }
            val primitive = value as? JsonPrimitive
                ?: throw UiPluginDecodeException("Fallback screen '$placementKey' must be a base64 string.")
            if (!primitive.isString) {
                throw UiPluginDecodeException("Fallback screen '$placementKey' must be a base64 string.")
            }
            result[placementKey] = decodeStrictBase64(primitive.content, "fallback_screens.$placementKey")
        }
        return result
    }

    fun parseAttributes(obj: JsonObject): Map<String, AppActorAttributeValue> {
        val element = obj["attributes"] ?: return emptyMap()
        if (element is JsonNull) return emptyMap()
        val attributesObj = element as? JsonObject
            ?: throw UiPluginDecodeException("Field 'attributes' must be an object.")
        val result = LinkedHashMap<String, AppActorAttributeValue>(attributesObj.size)
        for ((key, value) in attributesObj) {
            result[key] = parseAttributeValue(key, value)
        }
        return result
    }

    private fun parseAttributeValue(key: String, element: JsonElement): AppActorAttributeValue {
        if (element is JsonPrimitive) {
            if (element.isString) return AppActorAttributeValue.string(element.content)
            element.booleanOrNull?.let { return AppActorAttributeValue.bool(it) }
            element.doubleOrNull?.takeIf { it.isFinite() }?.let { return AppActorAttributeValue.number(it) }
            throw UiPluginDecodeException("Attribute '$key' has an unsupported primitive value.")
        }
        if (element is JsonArray) {
            if (element.isEmpty()) return AppActorAttributeValue.stringArray(emptyList())
            val primitives = element.map { item ->
                item as? JsonPrimitive
                    ?: throw UiPluginDecodeException("Attribute '$key' arrays must contain only primitives.")
            }
            if (primitives.all { it.isString }) {
                return AppActorAttributeValue.stringArray(primitives.map { it.content })
            }
            val booleans = primitives.map { if (it.isString) null else it.booleanOrNull }
            if (booleans.all { it != null }) {
                return AppActorAttributeValue.boolArray(booleans.filterNotNull())
            }
            val numbers = primitives.map {
                if (it.isString || it.booleanOrNull != null) null else it.doubleOrNull?.takeIf(Double::isFinite)
            }
            if (numbers.all { it != null }) {
                return AppActorAttributeValue.numberArray(numbers.filterNotNull())
            }
            throw UiPluginDecodeException("Attribute '$key' arrays must be homogeneous strings, numbers, or booleans.")
        }
        if (element is JsonObject) {
            val hasCamel = element.containsKey("valueType")
            val hasSnake = element.containsKey("value_type")
            if (hasCamel && hasSnake) {
                throw UiPluginDecodeException("Attribute '$key' must not contain both 'valueType' and 'value_type'.")
            }
            val typeKey = when {
                hasCamel -> "valueType"
                hasSnake -> "value_type"
                else -> throw UiPluginDecodeException("Attribute '$key' uses an unsupported object format.")
            }
            if (element.keys != setOf(typeKey, "value")) {
                throw UiPluginDecodeException("Date attribute '$key' must contain only '$typeKey' and 'value'.")
            }
            val rawType = (element[typeKey] as? JsonPrimitive)?.takeIf { it.isString }?.content
            if (rawType == "date") {
                val rawDate = (element["value"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                    ?: throw UiPluginDecodeException("Date attribute '$key' requires a string 'value'.")
                val instant = runCatching { Instant.parse(rawDate.trim()) }
                    .recoverCatching { OffsetDateTime.parse(rawDate.trim()).toInstant() }
                    .getOrNull()
                    ?: throw UiPluginDecodeException("Date attribute '$key' has an invalid ISO-8601 value.")
                return AppActorAttributeValue.date(Date.from(instant))
            }
            throw UiPluginDecodeException("Attribute '$key' uses an unsupported object format.")
        }
        throw UiPluginDecodeException("Attribute '$key' must not be null.")
    }

    fun parseCustomActionResult(
        status: String,
        value: String?,
        message: String?,
    ): ScreenCustomActionResult = when (status) {
        "completed" -> ScreenCustomActionResult.Completed(value)
        "cancelled" -> ScreenCustomActionResult.Cancelled
        "failed" -> ScreenCustomActionResult.Failed(message)
        "ignored" -> ScreenCustomActionResult.Ignored
        "denied" -> ScreenCustomActionResult.Denied
        "restricted" -> ScreenCustomActionResult.Restricted
        "unavailable" -> ScreenCustomActionResult.Unavailable
        else -> throw UiPluginDecodeException("Unsupported action status '$status'.")
    }

    fun parsePermissionStatus(status: String): UiPluginPermissionStatus = when (status) {
        "granted" -> UiPluginPermissionStatus.GRANTED
        "denied" -> UiPluginPermissionStatus.DENIED
        "cancelled" -> UiPluginPermissionStatus.CANCELLED
        "restricted" -> UiPluginPermissionStatus.RESTRICTED
        "unavailable" -> UiPluginPermissionStatus.UNAVAILABLE
        else -> throw UiPluginDecodeException("Unsupported permission status '$status'.")
    }

    fun encodeBridgeInfo(): JsonObject = buildJsonObject {
        put("contract_version", CONTRACT_VERSION)
        put("sdk_version", AppActor.sdkVersion)
        put("platform", PLATFORM)
        put("capabilities", JsonArray(CAPABILITIES.map(::JsonPrimitive)))
    }

    fun encodeScreenEvent(presentationId: String, event: ScreenEvent): String {
        val payload = buildJsonObject {
            put("presentation_id", presentationId)
            when (event) {
                ScreenEvent.Presented -> put("type", "presented")
                ScreenEvent.Dismissed -> put("type", "dismissed")
                is ScreenEvent.Purchase -> {
                    put("type", "purchase")
                    put("package_key", JsonNull)
                    put("transaction_id", JsonNull)
                    when (val outcome = event.outcome) {
                        is ScreenPurchaseOutcome.Success -> {
                            put("outcome", "success")
                            put("product_id", outcome.productId?.let(::JsonPrimitive) ?: JsonNull)
                            put(
                                "active_entitlement_keys",
                                JsonArray(outcome.activeEntitlementKeys.sorted().map(::JsonPrimitive)),
                            )
                            put("code", JsonNull)
                            put("message", JsonNull)
                        }
                        is ScreenPurchaseOutcome.Queued -> {
                            put("outcome", "queued")
                            put("product_id", outcome.productId?.let(::JsonPrimitive) ?: JsonNull)
                            put("active_entitlement_keys", JsonNull)
                            put("code", JsonNull)
                            put("message", JsonNull)
                        }
                        ScreenPurchaseOutcome.Pending -> {
                            put("outcome", "pending")
                            put("product_id", JsonNull)
                            put("active_entitlement_keys", JsonNull)
                            put("code", JsonNull)
                            put("message", JsonNull)
                        }
                        ScreenPurchaseOutcome.Cancelled -> {
                            put("outcome", "cancelled")
                            put("product_id", JsonNull)
                            put("active_entitlement_keys", JsonNull)
                            put("code", JsonNull)
                            put("message", JsonNull)
                        }
                        is ScreenPurchaseOutcome.Failed -> {
                            put("outcome", "failed")
                            put("product_id", JsonNull)
                            put("active_entitlement_keys", JsonNull)
                            put("code", outcome.code?.let(::JsonPrimitive) ?: JsonNull)
                            put("message", outcome.message)
                        }
                    }
                }
                is ScreenEvent.Restore -> {
                    put("type", "restore")
                    when (val outcome = event.outcome) {
                        is ScreenRestoreOutcome.Success -> {
                            put("outcome", "success")
                            put("active_entitlement_count", outcome.activeEntitlementKeys.size)
                            put(
                                "active_entitlement_keys",
                                JsonArray(outcome.activeEntitlementKeys.sorted().map(::JsonPrimitive)),
                            )
                            put("message", JsonNull)
                        }
                        is ScreenRestoreOutcome.Failed -> {
                            put("outcome", "failed")
                            put("active_entitlement_count", JsonNull)
                            put("active_entitlement_keys", JsonNull)
                            put("message", outcome.message)
                        }
                    }
                }
                is ScreenEvent.CustomAction -> {
                    put("type", "custom_action")
                    put("name", event.name)
                    event.payload?.let { put("payload", it) }
                }
                is ScreenEvent.CustomActionCompleted -> {
                    put("type", "custom_action_completed")
                    put("name", event.name)
                    event.value?.let { put("value", it) }
                }
                is ScreenEvent.CustomActionFailed -> {
                    put("type", "custom_action_failed")
                    put("name", event.name)
                    event.message?.let { put("message", it) }
                }
                is ScreenEvent.FlowRequested -> {
                    put("type", "flow_requested")
                    put("flow_id", event.flowId)
                }
                ScreenEvent.OfferCodeRedemptionRequested ->
                    put("type", "offer_code_redemption_requested")
                ScreenEvent.ManageSubscriptionsRequested ->
                    put("type", "manage_subscriptions_requested")
            }
        }
        return json.encodeToString(JsonObject.serializer(), payload)
    }

    fun encodeScreenActionRequested(
        callId: String,
        actionId: String,
        name: String,
        screenId: String?,
        payload: String?,
    ): String {
        val params = payload?.trim()
            ?.takeIf { it.startsWith("{") }
            ?.let { raw -> runCatching { json.parseToJsonElement(raw) as? JsonObject }.getOrNull() }
            ?: JsonObject(emptyMap())
        val body = buildJsonObject {
            put("call_id", callId)
            put("action_id", actionId)
            put("name", name)
            put("screen_id", screenId?.let(::JsonPrimitive) ?: JsonNull)
            put("params", params)
            put("payload", payload?.let(::JsonPrimitive) ?: JsonNull)
        }
        return json.encodeToString(JsonObject.serializer(), body)
    }

    fun encodeScreenPermissionRequested(
        callId: String,
        permission: String,
        screenId: String?,
    ): String {
        val body = buildJsonObject {
            put("call_id", callId)
            put("permission", permission)
            put("screen_id", screenId?.let(::JsonPrimitive) ?: JsonNull)
        }
        return json.encodeToString(JsonObject.serializer(), body)
    }

    fun encodeScreenUrlOpenRequested(
        callId: String,
        url: String,
        isDeepLink: Boolean,
        screenId: String?,
    ): String {
        val body = buildJsonObject {
            put("call_id", callId)
            put("url", url)
            put("is_deep_link", isDeepLink)
            put("screen_id", screenId?.let(::JsonPrimitive) ?: JsonNull)
        }
        return json.encodeToString(JsonObject.serializer(), body)
    }
}
