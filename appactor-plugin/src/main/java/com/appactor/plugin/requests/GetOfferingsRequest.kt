package com.appactor.plugin.requests

import com.appactor.android.api.AppActor
import com.appactor.plugin.encoding.OfferingsSurrogate
import com.appactor.plugin.infrastructure.*
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

internal class GetOfferingsRequest private constructor(
    private val forceRefresh: Boolean,
) : PluginRequest {

    override suspend fun execute(): PluginResult {
        val offerings = AppActor.offerings(forceRefresh = forceRefresh)
        return PluginResult.encoding(OfferingsSurrogate.serializer(), OfferingsSurrogate(offerings))
    }

    companion object : PluginRequestFactory {
        override val method: String = "get_offerings"

        override fun create(json: String): PluginRequest {
            val params = if (json.isBlank()) {
                Params()
            } else {
                PluginCoder.json.decodeFromString(Params.serializer(), json)
            }
            val resolvedForceRefresh = params.forceRefresh
                ?: params.forceRefreshAlias
                ?: false
            return GetOfferingsRequest(forceRefresh = resolvedForceRefresh)
        }

        @Serializable
        private data class Params(
            @SerialName("force_refresh") val forceRefresh: Boolean? = null,
            @SerialName("forceRefresh") val forceRefreshAlias: Boolean? = null,
        )
    }
}
