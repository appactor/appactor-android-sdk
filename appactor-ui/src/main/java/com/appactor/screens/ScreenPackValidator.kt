package com.appactor.screens

import com.appactor.android.api.AppActor
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal object ScreenPackValidator {
    internal val DEFAULT_SDK_VERSION: String
        get() = AppActor.sdkVersion
    internal val DEFAULT_SUPPORTED_CAPABILITIES: Set<String> = setOf("motion@1")
    internal const val MAX_GZIP_BYTES: Int = 256 * 1024
    internal const val MAX_JSON_BYTES: Int = 512 * 1024
    internal const val OFFLINE_PACK_MAX_BYTES: Int = 102_400

    private val r2KeyRegex = Regex("^packs/v1/[0-9a-f]{32}/[0-9a-f]{64}\\.json\\.gz$")
    private val semverRegex = Regex("^(\\d+)\\.(\\d+)\\.(\\d+)$")
    private val localhostHosts = setOf("127.0.0.1", "localhost", "::1")

    /**
     * Strictly validates `packBaseUrl`: must be `https://` with no userinfo, `?query`, or `#fragment`.
     * `http://` is permitted only for loopback hosts when [allowInsecureLocalhost] is true (tests).
     */
    internal fun validatePackBaseUrl(
        rawUrl: String,
        allowInsecureLocalhost: Boolean = false,
    ): HttpUrl? {
        if (rawUrl.isBlank()) return null
        if (rawUrl.any { it <= ' ' || it == '\u007f' }) return null
        if (rawUrl.contains('?') || rawUrl.contains('#')) return null

        val parsed = rawUrl.toHttpUrlOrNull() ?: return null
        if (parsed.encodedUsername.isNotEmpty() || parsed.encodedPassword.isNotEmpty()) return null
        // Catch empty userinfo such as "https://@host/".
        val authorityStart = rawUrl.indexOf("://").takeIf { it >= 0 }?.plus(3) ?: return null
        val authorityEnd = rawUrl.indexOf('/', startIndex = authorityStart).takeIf { it >= 0 } ?: rawUrl.length
        if (rawUrl.substring(authorityStart, authorityEnd).contains('@')) return null
        if (parsed.encodedQuery != null || parsed.encodedFragment != null) return null

        val schemeAllowed = when (parsed.scheme) {
            "https" -> true
            "http" -> allowInsecureLocalhost && parsed.host in localhostHosts
            else -> false
        }
        return if (schemeAllowed) parsed else null
    }

    /** Validates content-addressed screen pack keys. */
    internal fun validateR2Key(r2Key: String): Boolean = r2KeyRegex.matches(r2Key)

    /** Builds a validated pack download URL or returns null on any violation. */
    internal fun buildPackUrl(
        packBaseUrl: String,
        r2Key: String,
        allowInsecureLocalhost: Boolean = false,
    ): HttpUrl? {
        if (!validateR2Key(r2Key)) return null
        val base = validatePackBaseUrl(packBaseUrl, allowInsecureLocalhost) ?: return null
        val builder = base.newBuilder()
        if (base.pathSegments.lastOrNull()?.isEmpty() == true) {
            builder.removePathSegment(base.pathSize - 1)
        }
        val built = builder.addPathSegments(r2Key).build()
        if (built.encodedQuery != null || built.encodedFragment != null) return null
        if (built.encodedUsername.isNotEmpty() || built.encodedPassword.isNotEmpty()) return null
        return built
    }

    /**
     * Three-part numeric semver compatibility check (`minSdkVersion <= currentSdkVersion`).
     * Fails closed on malformed versions.
     */
    internal fun isSdkVersionCompatible(
        minSdkVersion: String,
        currentSdkVersion: String = DEFAULT_SDK_VERSION,
    ): Boolean {
        val minParts = parseSemver(minSdkVersion) ?: return false
        val currentParts = parseSemver(currentSdkVersion) ?: return false
        for (i in 0 until 3) {
            if (minParts[i] < currentParts[i]) return true
            if (minParts[i] > currentParts[i]) return false
        }
        return true
    }

    /**
     * Fails closed if any capability required by the entry is absent from [supportedCapabilities].
     */
    internal fun areCapabilitiesSupported(
        requiredCapabilities: List<String>,
        supportedCapabilities: Set<String> = DEFAULT_SUPPORTED_CAPABILITIES,
    ): Boolean = requiredCapabilities.all { it in supportedCapabilities }

    internal fun validateCompatibility(
        minSdkVersion: String,
        capabilities: List<String>,
        currentSdkVersion: String,
        supportedCapabilities: Set<String>,
    ): ScreenError.Failed? {
        if (!isSdkVersionCompatible(minSdkVersion, currentSdkVersion)) {
            return ScreenError.Failed("Incompatible minSdkVersion $minSdkVersion for SDK $currentSdkVersion")
        }
        if (!areCapabilitiesSupported(capabilities, supportedCapabilities)) {
            val unsupported = capabilities.filterNot { it in supportedCapabilities }
            return ScreenError.Failed("Unsupported capabilities: ${unsupported.joinToString(",")}")
        }
        return null
    }

    private fun parseSemver(raw: String): IntArray? {
        val match = semverRegex.matchEntire(raw.trim()) ?: return null
        val major = match.groupValues[1].toIntOrNull() ?: return null
        val minor = match.groupValues[2].toIntOrNull() ?: return null
        val patch = match.groupValues[3].toIntOrNull() ?: return null
        return intArrayOf(major, minor, patch)
    }
}
