package com.appactor.screens

import java.util.Locale

internal enum class ScreenTextDirection(internal val wireValue: String) {
    LTR("ltr"),
    RTL("rtl"),
}

internal data class ResolvedScreenLocale(
    internal val language: String,
    internal val direction: ScreenTextDirection,
)

/**
 * Closed 50-language table mapping canonical codes to text direction.
 */
internal object ScreenLocaleResolver {
    internal const val DEFAULT_LANGUAGE: String = "en-US"

    private val directionsByCode: Map<String, ScreenTextDirection> = mapOf(
        "ar" to ScreenTextDirection.RTL,
        "bn" to ScreenTextDirection.LTR,
        "ca" to ScreenTextDirection.LTR,
        "cs" to ScreenTextDirection.LTR,
        "da" to ScreenTextDirection.LTR,
        "de" to ScreenTextDirection.LTR,
        "el" to ScreenTextDirection.LTR,
        "en-AU" to ScreenTextDirection.LTR,
        "en-CA" to ScreenTextDirection.LTR,
        "en-GB" to ScreenTextDirection.LTR,
        "en-US" to ScreenTextDirection.LTR,
        "es-ES" to ScreenTextDirection.LTR,
        "es-MX" to ScreenTextDirection.LTR,
        "fi" to ScreenTextDirection.LTR,
        "fr-CA" to ScreenTextDirection.LTR,
        "fr-FR" to ScreenTextDirection.LTR,
        "gu" to ScreenTextDirection.LTR,
        "he" to ScreenTextDirection.RTL,
        "hi" to ScreenTextDirection.LTR,
        "hr" to ScreenTextDirection.LTR,
        "hu" to ScreenTextDirection.LTR,
        "id" to ScreenTextDirection.LTR,
        "it" to ScreenTextDirection.LTR,
        "ja" to ScreenTextDirection.LTR,
        "kn" to ScreenTextDirection.LTR,
        "ko" to ScreenTextDirection.LTR,
        "ml" to ScreenTextDirection.LTR,
        "mr" to ScreenTextDirection.LTR,
        "ms" to ScreenTextDirection.LTR,
        "nl" to ScreenTextDirection.LTR,
        "no" to ScreenTextDirection.LTR,
        "or" to ScreenTextDirection.LTR,
        "pa" to ScreenTextDirection.LTR,
        "pl" to ScreenTextDirection.LTR,
        "pt-BR" to ScreenTextDirection.LTR,
        "pt-PT" to ScreenTextDirection.LTR,
        "ro" to ScreenTextDirection.LTR,
        "ru" to ScreenTextDirection.LTR,
        "sk" to ScreenTextDirection.LTR,
        "sl" to ScreenTextDirection.LTR,
        "sv" to ScreenTextDirection.LTR,
        "ta" to ScreenTextDirection.LTR,
        "te" to ScreenTextDirection.LTR,
        "th" to ScreenTextDirection.LTR,
        "tr" to ScreenTextDirection.LTR,
        "uk" to ScreenTextDirection.LTR,
        "ur" to ScreenTextDirection.RTL,
        "vi" to ScreenTextDirection.LTR,
        "zh-Hans" to ScreenTextDirection.LTR,
        "zh-Hant" to ScreenTextDirection.LTR,
    )

    internal val supportedLanguages: Set<String>
        get() = directionsByCode.keys

    internal fun directionOf(code: String): ScreenTextDirection? = directionsByCode[code]

    /**
     * Resolves the first matching canonical language from [preferredLocales].
     * When [availableLanguages] is provided, only codes present in that set can match;
     * falls back strictly to [DEFAULT_LANGUAGE] (`"en-US"`).
     */
    internal fun resolve(
        preferredLocales: List<String>,
        availableLanguages: Set<String>? = null,
    ): ResolvedScreenLocale {
        val available = availableLanguages ?: supportedLanguages
        for (rawLocale in preferredLocales) {
            val candidate = canonicalCandidates(rawLocale).firstOrNull { it in available } ?: continue
            return ResolvedScreenLocale(candidate, directionsByCode[candidate] ?: ScreenTextDirection.LTR)
        }
        return ResolvedScreenLocale(DEFAULT_LANGUAGE, ScreenTextDirection.LTR)
    }

    private fun canonicalCandidates(rawLocale: String): List<String> {
        val parts = rawLocale.trim().lowercase(Locale.ROOT).split('-', '_').filter(String::isNotEmpty)
        val primary = parts.firstOrNull() ?: return emptyList()
        val subtags = parts.drop(1)
        val region = subtags.firstOrNull { it.length == 2 || (it.length == 3 && it.all(Char::isDigit)) }
        val fallback = when (primary) {
            "zh" -> return when (subtags.firstOrNull { it.length == 4 }) {
                "hans" -> listOf("zh-Hans")
                "hant" -> listOf("zh-Hant")
                else -> if (region in listOf("tw", "hk", "mo")) listOf("zh-Hant") else listOf("zh-Hans")
            }
            "nb", "nn", "no" -> return listOf("no")
            "iw" -> return listOf("he")
            "in" -> return listOf("id")
            "en" -> "en-US"
            "es" -> {
                if (region == "419") return listOf("es-419", "es-MX", "es-ES")
                "es-ES"
            }
            "fr" -> "fr-FR"
            "pt" -> "pt-BR"
            else -> return if (primary in directionsByCode) listOf(primary) else emptyList()
        }
        val exact = region?.let { "$primary-${it.uppercase(Locale.ROOT)}" }
        return if (exact != null && exact != fallback && exact in directionsByCode) {
            listOf(exact, fallback)
        } else {
            listOf(fallback)
        }
    }
}
