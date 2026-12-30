package com.appactor.plugin.requests

import com.appactor.android.api.AppActor
import com.appactor.plugin.encoding.CustomerInfoSurrogate
import com.appactor.plugin.infrastructure.PluginCoder
import com.appactor.plugin.infrastructure.PluginIdentityTokenBridge
import com.appactor.plugin.infrastructure.PluginRequest
import com.appactor.plugin.infrastructure.PluginRequestFactory
import com.appactor.plugin.infrastructure.PluginResult
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject

internal class SetIdentityTokenProviderEnabledRequest private constructor(
    private val enabled: Boolean,
) : PluginRequest {

    override suspend fun execute(): PluginResult {
        PluginIdentityTokenBridge.setEnabled(enabled)
        return PluginResult.successVoid
    }

    companion object : PluginRequestFactory {
        override val method: String = "set_identity_token_provider_enabled"

        override fun create(json: String): PluginRequest {
            val root = PluginCoder.json.parseToJsonElement(json).jsonObject
            val element = root["enabled"]
                ?: throw IllegalArgumentException("Missing required boolean field 'enabled'.")
            val primitive = element as? JsonPrimitive
                ?: throw IllegalArgumentException("Field 'enabled' must be a boolean.")
            if (primitive.isString) {
                throw IllegalArgumentException("Field 'enabled' must be a boolean.")
            }
            val enabled = primitive.booleanOrNull
                ?: throw IllegalArgumentException("Field 'enabled' must be a boolean.")
            return SetIdentityTokenProviderEnabledRequest(enabled)
        }
    }
}

internal class CompleteIdentityTokenRequest private constructor(
    private val callId: String,
    private val token: String?,
    private val error: String?,
) : PluginRequest {

    override suspend fun execute(): PluginResult {
        val completed = PluginIdentityTokenBridge.complete(
            callId = callId,
            token = token,
            error = error,
        )
        return PluginResult.encoding(Response.serializer(), Response(completed))
    }

    companion object : PluginRequestFactory {
        override val method: String = "complete_identity_token_request"

        override fun create(json: String): PluginRequest {
            val params = PluginCoder.json.decodeFromString(Params.serializer(), json)
            val trimmedCallId = params.callId.trim()
            require(trimmedCallId.isNotEmpty()) { "'call_id' must be non-empty." }
            return CompleteIdentityTokenRequest(
                callId = trimmedCallId,
                token = params.token,
                error = params.error,
            )
        }

        @Serializable
        private data class Params(
            @SerialName("call_id") val callId: String,
            val token: String? = null,
            val error: String? = null,
        )

        @Serializable
        private data class Response(val completed: Boolean)
    }
}

internal class LogInWithIdentityTokenRequest : PluginRequest {

    override suspend fun execute(): PluginResult {
        val info = AppActor.logInWithIdentityToken()
        return PluginResult.encoding(CustomerInfoSurrogate.serializer(), CustomerInfoSurrogate(info))
    }

    companion object : PluginRequestFactory {
        override val method: String = "log_in_with_identity_token"

        override fun create(json: String): PluginRequest = LogInWithIdentityTokenRequest()
    }
}
