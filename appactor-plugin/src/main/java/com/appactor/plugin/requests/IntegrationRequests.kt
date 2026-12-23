package com.appactor.plugin.requests

import com.appactor.android.api.AppActor
import com.appactor.android.models.AppActorIntegrationConsentDecision
import com.appactor.android.models.AppActorIntegrationConsentPurpose
import com.appactor.android.models.AppActorIntegrationIdentifier
import com.appactor.plugin.infrastructure.PluginCoder
import com.appactor.plugin.infrastructure.PluginRequest
import com.appactor.plugin.infrastructure.PluginRequestFactory
import com.appactor.plugin.infrastructure.PluginResult
import kotlinx.serialization.Serializable

internal class SetIntegrationConsentRequest private constructor(
    private val purpose: AppActorIntegrationConsentPurpose,
    private val decision: AppActorIntegrationConsentDecision,
) : PluginRequest {

    override suspend fun execute(): PluginResult {
        AppActor.setIntegrationConsent(purpose, decision)
        return PluginResult.successVoid
    }

    companion object : PluginRequestFactory {
        override val method: String = "set_integration_consent"

        override fun create(json: String): PluginRequest {
            val params = PluginCoder.json.decodeFromString(Params.serializer(), json)
            val purpose = AppActorIntegrationConsentPurpose.fromWireValue(params.purpose)
                ?: throw IllegalArgumentException("Invalid integration consent purpose: '${params.purpose}'.")
            val decision = AppActorIntegrationConsentDecision.fromWireValue(params.decision)
                ?: throw IllegalArgumentException("Invalid integration consent decision: '${params.decision}'.")
            return SetIntegrationConsentRequest(purpose, decision)
        }

        @Serializable
        private data class Params(
            val purpose: String,
            val decision: String,
        )
    }
}

internal class SetIntegrationIdentifierRequest private constructor(
    private val identifier: AppActorIntegrationIdentifier,
    private val value: String,
) : PluginRequest {

    override suspend fun execute(): PluginResult {
        AppActor.setIntegrationIdentifier(identifier, value)
        return PluginResult.successVoid
    }

    companion object : PluginRequestFactory {
        override val method: String = "set_integration_identifier"

        override fun create(json: String): PluginRequest {
            val params = PluginCoder.json.decodeFromString(Params.serializer(), json)
            val identifier = parseDeveloperIdentifier(params.identifier)
            return SetIntegrationIdentifierRequest(identifier, params.value)
        }

        @Serializable
        private data class Params(
            val identifier: String,
            val value: String,
        )
    }
}

internal class SetIntegrationIdentifiersRequest private constructor(
    private val identifiers: Map<AppActorIntegrationIdentifier, String>,
) : PluginRequest {

    override suspend fun execute(): PluginResult {
        AppActor.setIntegrationIdentifiers(identifiers)
        return PluginResult.successVoid
    }

    companion object : PluginRequestFactory {
        override val method: String = "set_integration_identifiers"

        override fun create(json: String): PluginRequest {
            val params = PluginCoder.json.decodeFromString(Params.serializer(), json)
            val parsed = params.identifiers.entries.associate { (key, value) ->
                parseDeveloperIdentifier(key) to value
            }
            return SetIntegrationIdentifiersRequest(parsed)
        }

        @Serializable
        private data class Params(
            val identifiers: Map<String, String>,
        )
    }
}

internal class ClearIntegrationIdentifierRequest private constructor(
    private val identifier: AppActorIntegrationIdentifier,
) : PluginRequest {

    override suspend fun execute(): PluginResult {
        AppActor.clearIntegrationIdentifier(identifier)
        return PluginResult.successVoid
    }

    companion object : PluginRequestFactory {
        override val method: String = "clear_integration_identifier"

        override fun create(json: String): PluginRequest {
            val params = PluginCoder.json.decodeFromString(Params.serializer(), json)
            return ClearIntegrationIdentifierRequest(parseDeveloperIdentifier(params.identifier))
        }

        @Serializable
        private data class Params(
            val identifier: String,
        )
    }
}

internal class CollectDeviceIdentifiersRequest : PluginRequest {

    override suspend fun execute(): PluginResult {
        AppActor.collectDeviceIdentifiers()
        return PluginResult.successVoid
    }

    companion object : PluginRequestFactory {
        override val method: String = "collect_device_identifiers"

        override fun create(json: String): PluginRequest = CollectDeviceIdentifiersRequest()
    }
}

private fun parseDeveloperIdentifier(rawKey: String): AppActorIntegrationIdentifier {
    return AppActorIntegrationIdentifier.fromWireValue(rawKey)
        ?: throw IllegalArgumentException("Invalid or disallowed integration identifier: '$rawKey'.")
}
