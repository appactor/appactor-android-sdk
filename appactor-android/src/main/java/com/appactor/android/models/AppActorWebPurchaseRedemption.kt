package com.appactor.android.models

import android.net.Uri
import java.net.URI
import java.net.URLDecoder
import java.util.Locale

/**
 * A parsed web-purchase redemption token (for example from a Stripe checkout
 * bounce URL containing `#token=<token>`).
 *
 * The token is a bearer credential — never log [token].
 */
@ConsistentCopyVisibility
public data class AppActorWebPurchaseRedemption private constructor(
    public val token: String,
) {
    public companion object {
        private val tokenRegex = Regex("^[A-Za-z0-9_-]{1,256}$")
        private const val explicitRedemptionTokenKey = "redemption_token"
        private val parameterKeys = listOf("token", explicitRedemptionTokenKey)
        private val allowedIntentTargets = setOf("redeem", "redeem_web_purchase")

        /**
         * Creates a redemption handle from a raw token string.
         * Returns `null` if blank or outside the URL-safe base64 alphabet.
         */
        public fun fromToken(token: String): AppActorWebPurchaseRedemption? {
            val trimmed = token.trim()
            if (!tokenRegex.matches(trimmed)) return null
            return AppActorWebPurchaseRedemption(trimmed)
        }

        /** Parses a redemption link URL string from its fragment or query parameters. */
        public fun parse(url: String): AppActorWebPurchaseRedemption? {
            val parsed = runCatching { URI(url) }.getOrNull() ?: return null
            val fragment = parsed.rawFragment
            if (!fragment.isNullOrEmpty()) {
                extractParameter(fragment)?.let { return fromToken(it) }
            }
            val query = parsed.rawQuery
            if (!query.isNullOrEmpty()) {
                extractParameter(query)?.let { return fromToken(it) }
            }
            return null
        }

        /** Parses a redemption link [Uri]. */
        public fun parse(uri: Uri): AppActorWebPurchaseRedemption? = parse(uri.toString())

        internal fun isDefaultRedemptionUri(uri: Uri): Boolean {
            val host = uri.host?.lowercase(Locale.ROOT)
            if (host != null && host in allowedIntentTargets) {
                return true
            }
            if (uri.pathSegments.any { it.lowercase(Locale.ROOT) in allowedIntentTargets }) {
                return true
            }
            if (containsParameterKey(uri.encodedFragment, explicitRedemptionTokenKey)) {
                return true
            }
            if (containsParameterKey(uri.encodedQuery, explicitRedemptionTokenKey)) {
                return true
            }
            return false
        }

        private fun containsParameterKey(rawPairs: String?, targetKey: String): Boolean {
            if (rawPairs.isNullOrEmpty()) return false
            for (pair in rawPairs.split('&')) {
                if (pair.isEmpty()) continue
                val eq = pair.indexOf('=')
                if (eq <= 0) continue
                if (decodeComponent(pair.substring(0, eq)) == targetKey) {
                    return true
                }
            }
            return false
        }

        private fun extractParameter(rawPairs: String): String? {
            val found = mutableMapOf<String, String>()
            for (pair in rawPairs.split('&')) {
                if (pair.isEmpty()) continue
                val eq = pair.indexOf('=')
                if (eq <= 0) continue
                val key = decodeComponent(pair.substring(0, eq))
                if (key !in parameterKeys || key in found) continue
                val value = decodeComponent(pair.substring(eq + 1))
                if (value.isNotEmpty()) {
                    found[key] = value
                }
            }
            return parameterKeys.firstNotNullOfOrNull { found[it] }
        }

        private fun decodeComponent(value: String): String =
            runCatching { URLDecoder.decode(value.replace("+", "%2B"), Charsets.UTF_8.name()) }.getOrDefault(value)
    }
}

/** Result of redeeming a web-purchase token. */
public sealed class AppActorWebPurchaseRedemptionResult {
    /** Redemption succeeded. Contains the latest server-authoritative [AppActorCustomerInfo]. */
    public data class Success(public val customerInfo: AppActorCustomerInfo) : AppActorWebPurchaseRedemptionResult()

    /** The token was missing, invalid, revoked, or already redeemed. */
    public data object InvalidToken : AppActorWebPurchaseRedemptionResult()

    /** The token has expired and can no longer be redeemed. */
    public data object Expired : AppActorWebPurchaseRedemptionResult()

    /** The purchase already belongs to another identified user. */
    public data object AlreadyOwned : AppActorWebPurchaseRedemptionResult()

    /** A configuration, network, rate-limit, decoding, or server error occurred. */
    public data class Error(public val error: AppActorError) : AppActorWebPurchaseRedemptionResult()
}
