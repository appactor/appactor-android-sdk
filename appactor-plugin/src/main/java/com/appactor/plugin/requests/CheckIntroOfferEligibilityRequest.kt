package com.appactor.plugin.requests

import com.appactor.android.api.AppActor
import com.appactor.plugin.infrastructure.PluginCoder
import com.appactor.plugin.infrastructure.PluginRequest
import com.appactor.plugin.infrastructure.PluginRequestFactory
import com.appactor.plugin.infrastructure.PluginResult
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.serializer

internal class CheckIntroOfferEligibilityRequest private constructor(
    private val packageId: String,
    private val offeringId: String?,
) : PluginRequest {

    override suspend fun execute(): PluginResult {
        val offerings = AppActor.cachedOfferings
            ?: return PluginResult.encoding(Boolean.serializer(), false)

        val pkg = if (offeringId != null) {
            offerings.offering(offeringId)?.packages?.firstOrNull { it.id == packageId }
        } else {
            offerings.all.values.flatMap { it.packages }.firstOrNull { it.id == packageId }
        }
        return PluginResult.encoding(Boolean.serializer(), (pkg?.freePhase ?: pkg?.introPhase) != null)
    }

    companion object : PluginRequestFactory {
        override val method: String = "check_intro_offer_eligibility"
        override fun create(json: String): PluginRequest {
            val p = PluginCoder.json.decodeFromString(Params.serializer(), json)
            return CheckIntroOfferEligibilityRequest(
                packageId = p.packageId,
                offeringId = p.offeringId,
            )
        }

        @Serializable
        private data class Params(
            @SerialName("package_id") val packageId: String,
            @SerialName("offering_id") val offeringId: String? = null,
        )
    }
}
