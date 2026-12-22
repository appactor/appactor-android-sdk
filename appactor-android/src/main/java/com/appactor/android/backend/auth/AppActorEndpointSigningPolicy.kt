package com.appactor.android.backend.auth

/**
 * Determines whether an endpoint requires a nonce for response signing.
 *
 * Nonce-required endpoints get per-request replay protection.
 * Nonce-free endpoints use legacy salt signing or catalog-v1.
 */
internal enum class AppActorEndpointSigningPolicy {
    NonceRequired,
    NonceFree,
    ;

    val needsNonce: Boolean get() = this == NonceRequired

    internal companion object {
        private val nonceFreePathSuffixes: List<String> = listOf(
            "/v1/payment/offerings",
            "/v1/remote-config",
        )

        fun isCatalog(path: String): Boolean = path.contains("/v1/public/catalog/")

        fun forPath(path: String): AppActorEndpointSigningPolicy {
            return if (isCatalog(path) || nonceFreePathSuffixes.any { path.endsWith(it) }) NonceFree else NonceRequired
        }
    }
}
