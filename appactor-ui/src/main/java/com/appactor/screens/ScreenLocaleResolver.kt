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
        for (rawLocale in preferredLocales) {
            val candidate = mapToSupportedLanguage(rawLocale) ?: continue
            if (availableLanguages == null || candidate in availableLanguages) {
                return ResolvedScreenLocale(
                    language = candidate,
                    direction = directionsByCode.getValue(candidate),
                )
            }
        }
        return ResolvedScreenLocale(
            language = DEFAULT_LANGUAGE,
            direction = ScreenTextDirection.LTR,
        )
    }

    private fun mapToSupportedLanguage(rawLocale: String): String? {
        val cleaned = rawLocale.trim().replace('_', '-')
        if (cleaned.isEmpty()) return null

        // Exact match first (preserves closed-table canonical codes like pt-PT, zh-Hans).
        if (cleaned in directionsByCode) return cleaned

        val normalized = normalizeBcp47Case(cleaned)
        if (normalized in directionsByCode) return normalized

        val parts = normalized.split('-')
        val primary = parts[0]
        val second = parts.getOrNull(1)
        val region = parts.firstOrNull { it.length == 2 && it.all(Char::isUpperCase) }

        // Canonical language tag mappings.
        when (normalized) {
            "nb-NO", "nb", "nn-NO", "nn" -> return "no"
            "zh-CN", "zh-SG" -> return "zh-Hans"
            "zh-TW", "zh-HK", "zh-MO" -> return "zh-Hant"
            "zh" -> return "zh-Hans"
            "en" -> return "en-US"
            "es" -> return "es-ES"
            "fr" -> return "fr-FR"
            "pt" -> return "pt-BR"
        }

        if (primary == "nb" || primary == "nn" || primary == "no") return "no"
        if (primary == "iw") return "he"
        if (primary == "in") return "id"
        if (primary == "zh") {
            if (second == "Hans" || region == "CN" || region == "SG") return "zh-Hans"
            if (second == "Hant" || region == "TW" || region == "HK" || region == "MO") return "zh-Hant"
            return "zh-Hans"
        }

        // Regional fallbacks for multi-region languages.
        when (primary) {
            "en" -> return region?.let { "en-$it" }?.takeIf { it in directionsByCode } ?: "en-US"
            "es" -> return region?.let { "es-$it" }?.takeIf { it in directionsByCode } ?: "es-ES"
            "fr" -> return region?.let { "fr-$it" }?.takeIf { it in directionsByCode } ?: "fr-FR"
            "pt" -> return region?.let { "pt-$it" }?.takeIf { it in directionsByCode } ?: "pt-BR"
        }

        // Bare language fallback only for languages stored without region (e.g. de-AT -> de, tr-TR -> tr).
        if (primary in directionsByCode) return primary

        return null
    }

    private fun normalizeBcp47Case(tag: String): String =
        tag.split('-')
            .filter(String::isNotEmpty)
            .mapIndexed { index, subtag ->
                when {
                    index == 0 -> subtag.lowercase(Locale.ROOT)
                    subtag.length == 4 && subtag.all(Char::isLetter) ->
                        subtag.lowercase(Locale.ROOT).replaceFirstChar { it.titlecase(Locale.ROOT) }
                    subtag.length == 2 && subtag.all(Char::isLetter) -> subtag.uppercase(Locale.ROOT)
                    else -> subtag.lowercase(Locale.ROOT)
                }
            }
            .joinToString("-")
}
