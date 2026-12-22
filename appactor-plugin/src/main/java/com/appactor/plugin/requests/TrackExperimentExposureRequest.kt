package com.appactor.plugin.requests

import com.appactor.android.api.AppActor
import com.appactor.plugin.infrastructure.*
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
internal class TrackExperimentExposureRequest private constructor(
    @SerialName("experiment_key") private val experimentKey: String,
) : PluginRequest {
    override suspend fun execute(): PluginResult {
        val reported = AppActor.trackExposure(experimentKey)
        return PluginResult.encoding(Result.serializer(), Result(reported))
    }

    @Serializable
    private data class Result(val reported: Boolean)

    companion object : PluginRequestFactory {
        override val method: String = "track_experiment_exposure"
        override fun create(json: String): PluginRequest =
            PluginCoder.json.decodeFromString(serializer(), json)
    }
}
