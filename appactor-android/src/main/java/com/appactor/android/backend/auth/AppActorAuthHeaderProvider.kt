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
        when (configuration.headerMode) {
            AppActorConfiguration.HeaderMode.Bearer -> {
                builder.header("Authorization", "Bearer ${configuration.apiKey}")
            }
            AppActorConfiguration.HeaderMode.ApiKey -> {
                builder.header("X-API-Key", configuration.apiKey)
            }
        }

        configuration.options.platformInfo?.let { platformInfo ->
            builder.header("X-Platform-Flavor", platformInfo.flavor)
            platformInfo.version?.takeIf(String::isNotBlank)?.let { version ->
                builder.header("X-Platform-Version", version)
                builder.header("X-Platform-Flavor-Version", version)
            }
        }

        if (!AppActorEndpointSigningPolicy.forPath(path).needsNonce) {
            builder.header("X-AppActor-Signature-Target", "path-query")
            return null
        }

        val nonce = UUID.randomUUID().toString()
        builder.header("X-AppActor-Nonce", nonce)
        // Asks the backend to sign the method, path + query and body next to the nonce, so a
        // response to a rewritten request (another user's path) can't pass as this one's; and the
        // API key, so another project's signed answer can't pass as this app's.
        builder.header(SIGNATURE_BINDING_HEADER, SIGNATURE_BINDING_REQUEST)
        builder.header("X-AppActor-Signature-Api-Key", "include")
        builder.header("X-AppActor-Signature-Status", "include")
        return nonce
    }
}
