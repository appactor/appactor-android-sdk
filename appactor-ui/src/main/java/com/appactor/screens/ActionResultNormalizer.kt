package com.appactor.screens

import java.net.IDN
import java.net.URI
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

internal enum class PermissionResultStatus(internal val wireValue: String) {
    GRANTED("granted"),
    DENIED("denied"),
    CANCELLED("cancelled"),
    RESTRICTED("restricted"),
    UNAVAILABLE("unavailable"),
    ;

    internal companion object {
        private val byWire: Map<String, PermissionResultStatus> = entries.associateBy { it.wireValue }
        internal fun fromWireValue(value: String?): PermissionResultStatus? = byWire[value]
    }
}

internal enum class ActionResultStatus(internal val wireValue: String) {
    COMPLETED("completed"),
    DENIED("denied"),
    CANCELLED("cancelled"),
    FAILED("failed"),
    IGNORED("ignored"),
    RESTRICTED("restricted"),
    UNAVAILABLE("unavailable"),
    ;

    internal companion object {
        private val byWire: Map<String, ActionResultStatus> = entries.associateBy { it.wireValue }
        internal fun fromWireValue(value: String?): ActionResultStatus? = byWire[value]
    }
}

internal data class NormalizedPermissionResult(
    internal val ok: Boolean,
    internal val permission: String?,
    internal val status: PermissionResultStatus,
    internal val kind: String = "permission",
)

internal data class NormalizedDispatchResult(
    internal val handled: Boolean,
    internal val status: ActionResultStatus,
    internal val actionType: String?,
    internal val ok: Boolean? = null,
    internal val result: Any? = null,
    internal val error: Throwable? = null,
)

/**
 * Action URL validator and outcome normalizer for screen actions.
 */
internal object ActionResultNormalizer {
    internal val PERMISSION_KINDS: Set<String> = setOf(
        "notifications",
        "tracking",
        "camera",
        "photos",
        "location",
    )

    internal val ACTION_HANDLERS: Map<String, String> = mapOf(
        "purchase" to "onPurchase",
        "select" to "onSelect",
        "restore" to "onRestore",
        "close" to "onClose",
        "openUrl" to "onOpenUrl",
        "navigate" to "onNavigate",
        "back" to "onBack",
        "openSheet" to "onOpenSheet",
        "dismissSheet" to "onDismissSheet",
        "customAction" to "onCustomAction",
        "deepLink" to "onDeepLink",
        "haptic" to "onHaptic",
        "requestPermission" to "onRequestPermission",
        "requestReview" to "onRequestReview",
        "redeemOfferCode" to "onRedeemOfferCode",
        "manageSubscriptions" to "onManageSubscriptions",
    )

    private val forbiddenDeepLinkSchemes: Set<String> = setOf(
        "http:",
        "ftp:",
        "ws:",
        "wss:",
        "ssh:",
        "intent:",
        "javascript:",
        "data:",
        "file:",
        "vbscript:",
        "blob:",
        "about:",
    )

    private val httpsAuthorityRegex: Regex = Regex("^https://[^/?#]", RegexOption.IGNORE_CASE)
    private val customSchemeRegex: Regex = Regex("^[a-z][a-z0-9+.-]*://", RegexOption.IGNORE_CASE)

    /**
     * Strict absolute `https://` validation with no whitespace (including Unicode whitespace and
     * `\uFEFF`), control chars, or backslashes, enforcing valid ports (`0..65535`) and IDN hosts.
     */
    internal fun isHttpsUrl(value: String?): Boolean {
        if (value == null || value.isEmpty() || !httpsAuthorityRegex.containsMatchIn(value)) return false
        val uri = parseSafeUri(value, schemePrefixEnd = 8) ?: return false
        val scheme = uri.scheme?.lowercase() ?: return false
        return scheme == "https" && !uri.host.isNullOrEmpty()
    }

    /**
     * Validates `https://` URLs or safe custom app-scheme deep links, rejecting `http://`,
     * backslashes, Unicode whitespace / `\uFEFF`, out-of-range ports, and dangerous schemes.
     */
    internal fun isDeepLinkUrl(value: String?): Boolean {
        if (value == null || value.isEmpty()) return false
        val isHttpsPrefix = value.startsWith("https://", ignoreCase = true)
        if (isHttpsPrefix) {
            return isHttpsUrl(value)
        }
        val schemeMatch = customSchemeRegex.find(value) ?: return false
        val schemePrefixEnd = schemeMatch.value.length
        val uri = parseSafeUri(value, schemePrefixEnd = schemePrefixEnd) ?: return false
        val rawScheme = uri.scheme?.lowercase() ?: return false
        val schemeWithColon = "$rawScheme:"
        if (schemeWithColon in forbiddenDeepLinkSchemes) return false
        val afterScheme = value.substring(schemePrefixEnd)
        val authorityAndPath = afterScheme.split('?', '#', limit = 2).first()
        return authorityAndPath.replace("/", "").isNotEmpty()
    }

    private fun hasDisallowedUrlChar(value: String): Boolean =
        value.any { ch ->
            ch.code <= 0x1F || ch.code == 0x7F || ch == '\\' || isUnicodeWhitespace(ch)
        }

    private fun parseSafeUri(value: String, schemePrefixEnd: Int): URI? {
        if (hasDisallowedUrlChar(value)) return null
        val authorityEnd = value.indexOfAny(charArrayOf('/', '?', '#'), startIndex = schemePrefixEnd)
            .let { if (it == -1) value.length else it }
        val authority = value.substring(schemePrefixEnd, authorityEnd)
        val atIndex = authority.lastIndexOf('@')
        val userInfoPrefix = if (atIndex >= 0) authority.substring(0, atIndex + 1) else ""
        val hostPort = if (atIndex >= 0) authority.substring(atIndex + 1) else authority

        val normalizedHostPort = if (hostPort.startsWith('[')) {
            val closeBracket = hostPort.indexOf(']')
            if (closeBracket < 0) return null
            val host = hostPort.substring(0, closeBracket + 1)
            val rest = hostPort.substring(closeBracket + 1)
            if (rest.isNotEmpty() && (!rest.startsWith(':') || !isValidPort(rest.substring(1)))) {
                return null
            }
            host + rest
        } else {
            val colonIndex = hostPort.lastIndexOf(':')
            val host = if (colonIndex >= 0) hostPort.substring(0, colonIndex) else hostPort
            val portPart = if (colonIndex >= 0) hostPort.substring(colonIndex + 1) else null
            if (portPart != null && !isValidPort(portPart)) return null
            val asciiHost = if (host.any { it.code > 0x7F }) {
                try {
                    IDN.toASCII(host)
                } catch (_: IllegalArgumentException) {
                    return null
                }
            } else {
                host
            }
            if (asciiHost.any { it == '/' || it == '?' || it == '#' || it == '@' || it == '\\' || isUnicodeWhitespace(it) }) {
                return null
            }
            if (portPart != null) "$asciiHost:$portPart" else asciiHost
        }

        val normalized = value.substring(0, schemePrefixEnd) + userInfoPrefix + normalizedHostPort + value.substring(authorityEnd)
        val uri = try {
            URI(normalized)
        } catch (_: Exception) {
            return null
        }
        if (uri.port != -1 && uri.port !in 0..65535) return null
        return uri
    }

    private fun isValidPort(portStr: String): Boolean {
        if (portStr.isEmpty()) return true
        if (!portStr.all { it in '0'..'9' }) return false
        val port = portStr.toIntOrNull() ?: return false
        return port in 0..65535
    }

    /**
     * Normalizes a raw host permission outcome, keeping `denied` and `cancelled` strictly distinct.
     */
    internal fun normalizePermissionResult(
        rawStatus: String?,
        permission: String? = null,
    ): NormalizedPermissionResult {
        val status = PermissionResultStatus.fromWireValue(rawStatus) ?: PermissionResultStatus.UNAVAILABLE
        val validPermission = permission?.takeIf { it in PERMISSION_KINDS }
        return NormalizedPermissionResult(
            ok = status == PermissionResultStatus.GRANTED,
            permission = validPermission,
            status = status,
        )
    }

    /**
     * Normalizes a raw host permission outcome from any supported type including [JsonPrimitive],
     * [JsonObject], [JsonNull], [Map], [String], [PermissionResultStatus], or [NormalizedPermissionResult].
     * Explicit `"permission": null` / [JsonNull] stays `null` instead of falling back to [permission].
     */
    internal fun normalizePermissionResult(
        raw: Any?,
        permission: String? = null,
    ): NormalizedPermissionResult = when (raw) {
        is NormalizedPermissionResult -> normalizePermissionResult(
            rawStatus = raw.status.wireValue,
            permission = raw.permission ?: permission,
        )
        is PermissionResultStatus -> normalizePermissionResult(raw.wireValue, permission)
        is String -> normalizePermissionResult(raw, permission)
        is JsonNull, null -> normalizePermissionResult(rawStatus = null, permission = permission)
        is JsonPrimitive -> normalizePermissionResult(rawStatus = unwrapStringOrNull(raw), permission = permission)
        is Map<*, *> -> {
            val rawStatus = unwrapStringOrNull(raw["status"])
            val rawPermission = if (raw.containsKey("permission")) {
                unwrapStringOrNull(raw["permission"])
            } else {
                permission
            }
            normalizePermissionResult(rawStatus = rawStatus, permission = rawPermission)
        }
        else -> normalizePermissionResult(rawStatus = null, permission = permission)
    }

    /**
     * Safely dispatches/normalizes a resolved tap action against optional host handler callbacks.
     */
    internal fun dispatchAction(
        action: JsonObject?,
        handlers: Map<String, (JsonObject) -> Any?> = emptyMap(),
    ): NormalizedDispatchResult {
        val actionType = (action?.get("type") as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
        if (action == null || actionType == null || !ACTION_HANDLERS.containsKey(actionType)) {
            return NormalizedDispatchResult(
                handled = false,
                status = ActionResultStatus.IGNORED,
                actionType = actionType,
            )
        }

        val url = (action["url"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
        if (actionType == "openUrl" && !isHttpsUrl(url)) {
            return NormalizedDispatchResult(
                handled = false,
                status = ActionResultStatus.FAILED,
                actionType = actionType,
            )
        }
        if (actionType == "deepLink" && !isDeepLinkUrl(url)) {
            return NormalizedDispatchResult(
                handled = false,
                status = ActionResultStatus.FAILED,
                actionType = actionType,
            )
        }

        val handlerName = ACTION_HANDLERS.getValue(actionType)
        val handler = handlers[handlerName] ?: return NormalizedDispatchResult(
            handled = false,
            status = ActionResultStatus.UNAVAILABLE,
            actionType = actionType,
        )

        val permission = (action["permission"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
        return try {
            finalizeOutcome(actionType, permission, handler(action))
        } catch (t: Throwable) {
            NormalizedDispatchResult(
                handled = true,
                status = ActionResultStatus.FAILED,
                actionType = actionType,
                error = t,
            )
        }
    }

    private fun finalizeOutcome(
        actionType: String,
        actionPermission: String?,
        outcome: Any?,
    ): NormalizedDispatchResult {
        if (actionType == "requestPermission") {
            val normalized = normalizePermissionResult(outcome, actionPermission)
            val status = if (normalized.status == PermissionResultStatus.GRANTED) {
                ActionResultStatus.COMPLETED
            } else {
                ActionResultStatus.fromWireValue(normalized.status.wireValue) ?: ActionResultStatus.UNAVAILABLE
            }
            return NormalizedDispatchResult(
                handled = true,
                status = status,
                actionType = actionType,
                ok = normalized.ok,
                result = normalized,
            )
        }

        if (outcome == null || outcome is JsonNull) {
            return NormalizedDispatchResult(handled = true, status = ActionResultStatus.COMPLETED, actionType = actionType)
        }
        if (outcome is ActionResultStatus) {
            val status = if (outcome == ActionResultStatus.RESTRICTED) ActionResultStatus.COMPLETED else outcome
            return NormalizedDispatchResult(handled = true, status = status, actionType = actionType)
        }
        if (outcome is String) {
            val parsed = ActionResultStatus.fromWireValue(outcome)
                ?.takeUnless { it == ActionResultStatus.RESTRICTED }
                ?: ActionResultStatus.COMPLETED
            return NormalizedDispatchResult(handled = true, status = parsed, actionType = actionType)
        }
        if (outcome is JsonPrimitive) {
            if (outcome.isString) {
                val parsed = ActionResultStatus.fromWireValue(outcome.content)
                    ?.takeUnless { it == ActionResultStatus.RESTRICTED }
                    ?: ActionResultStatus.COMPLETED
                return NormalizedDispatchResult(handled = true, status = parsed, actionType = actionType)
            }
            return NormalizedDispatchResult(
                handled = true,
                status = ActionResultStatus.COMPLETED,
                actionType = actionType,
                result = outcome,
            )
        }
        if (outcome is Map<*, *> && outcome.containsKey("status")) {
            val rawStatus = unwrapStringOrNull(outcome["status"])
            val status = ActionResultStatus.fromWireValue(rawStatus)
                ?.takeUnless { it == ActionResultStatus.RESTRICTED }
                ?: ActionResultStatus.COMPLETED
            val result = if (outcome.containsKey("result")) outcome["result"] else outcome
            return NormalizedDispatchResult(
                handled = true,
                status = status,
                actionType = actionType,
                result = result,
            )
        }
        return NormalizedDispatchResult(
            handled = true,
            status = ActionResultStatus.COMPLETED,
            actionType = actionType,
            result = outcome,
        )
    }

    private fun unwrapStringOrNull(value: Any?): String? = when (value) {
        is String -> value
        is JsonPrimitive -> if (value.isString) value.content else null
        else -> null
    }
}
