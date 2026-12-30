package com.appactor.android.backend.auth

/** Determines the response-signing policy for an endpoint path. */
internal enum class AppActorEndpointSigningPolicy {
    NonceRequired,
    NonceFree,
    UNSIGNED,
    ;

    val needsNonce: Boolean get() = this == NonceRequired
    val requiresSignature: Boolean get() = this != UNSIGNED

    internal companion object {
        const val TELEMETRY_BATCH_PATH: String = "/v1/telemetry/batch"

        private val nonceFreePathSuffixes: List<String> = listOf(
            "/v1/payment/offerings",
            "/v1/remote-config",
        )

        fun isUnsigned(path: String): Boolean = path == TELEMETRY_BATCH_PATH

        fun isCatalog(path: String): Boolean = path.contains("/v1/public/catalog/")

        fun forPath(path: String): AppActorEndpointSigningPolicy {
            if (isUnsigned(path)) return UNSIGNED
            return if (isCatalog(path) || nonceFreePathSuffixes.any { path.endsWith(it) }) NonceFree else NonceRequired
        }
    }
}
