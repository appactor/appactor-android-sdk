package com.appactor.android.backend.auth

import android.os.Build
import com.appactor.android.internal.AppActorSDK
import com.appactor.android.models.AppActorConfiguration
import okhttp3.Request
import java.util.UUID

internal object AppActorAuthHeaderProvider {
    const val SIGNATURE_BINDING_HEADER: String = "X-AppActor-Signature-Binding"
    const val SIGNATURE_BINDING_REQUEST: String = "request"

    internal fun userAgent(release: String?, model: String?, build: String?): String {
        fun safe(value: String?, limit: Int): String = value.orEmpty().take(limit)
            .map { if (it in ' '..'~') it else '?' }.joinToString("")
        return "Dalvik/2.1.0 (Linux; U; Android ${safe(release, 64)}; ${safe(model, 120)} " +
            "Build/${safe(build, 64)}) AppActor-Android/${safe(AppActorSDK.version, 64)}"
    }

    fun apply(
        builder: Request.Builder,
        configuration: AppActorConfiguration,
        path: String,
        identityToken: String? = null,
    ): String? {
        if (AppActorEndpointSigningPolicy.isCatalog(path)) {
            builder.headers(okhttp3.Headers.Builder().apply {
                set("Accept", "application/json")
                set("X-API-Key", configuration.apiKey)
                builder.build().header("If-None-Match")?.let { set("If-None-Match", it) }
            }.build())
            return null
        }
        builder.header("User-Agent", userAgent(Build.VERSION.RELEASE, Build.MODEL, Build.ID))
        builder.removeHeader("Authorization")
        builder.removeHeader("X-API-Key")
        val normalizedToken = identityToken?.trim()?.takeIf { it.isNotEmpty() }
        if (normalizedToken != null) {
            builder.header("X-API-Key", configuration.apiKey)
            builder.header("Authorization", "Bearer $normalizedToken")
        } else {
            when (configuration.headerMode) {
                AppActorConfiguration.HeaderMode.Bearer -> {
                    builder.header("Authorization", "Bearer ${configuration.apiKey}")
                }
                AppActorConfiguration.HeaderMode.ApiKey -> {
                    builder.header("X-API-Key", configuration.apiKey)
                }
            }
        }

        configuration.options.platformInfo?.let { platformInfo ->
            builder.header("X-Platform-Flavor", platformInfo.flavor)
            platformInfo.version?.takeIf(String::isNotBlank)?.let { version ->
                builder.header("X-Platform-Version", version)
                builder.header("X-Platform-Flavor-Version", version)
            }
        }

        val policy = AppActorEndpointSigningPolicy.forPath(path)
        if (policy == AppActorEndpointSigningPolicy.UNSIGNED) {
            return null
        }
        if (!policy.needsNonce) {
            builder.header("X-AppActor-Signature-Target", "path-query")
            return null
        }

        val nonce = UUID.randomUUID().toString()
        builder.header("X-AppActor-Nonce", nonce)
        // Request-bound signature headers.
        builder.header(SIGNATURE_BINDING_HEADER, SIGNATURE_BINDING_REQUEST)
        builder.header("X-AppActor-Signature-Api-Key", "include")
        builder.header("X-AppActor-Signature-Status", "include")
        return nonce
    }
}
