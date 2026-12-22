package com.appactor.plugin.encoding

import com.appactor.android.models.*
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
internal data class ExperimentTargetSurrogate(
    val type: String,
    @SerialName("offering_id") val offeringId: String? = null,
    @SerialName("screen_revision_id") val screenRevisionId: String? = null,
    @SerialName("remote_config_value_id") val remoteConfigValueId: String? = null,
) {
    companion object {
        fun from(target: AppActorExperimentTarget): ExperimentTargetSurrogate {
            return when (target) {
                is AppActorExperimentTarget.Offering -> ExperimentTargetSurrogate(
                    type = "offering",
                    offeringId = target.offeringId,
                )
                is AppActorExperimentTarget.Screen -> ExperimentTargetSurrogate(
                    type = "screen",
                    screenRevisionId = target.screenRevisionId,
                )
                is AppActorExperimentTarget.RemoteConfig -> ExperimentTargetSurrogate(
                    type = "remote_config",
                    remoteConfigValueId = target.remoteConfigValueId,
                )
                is AppActorExperimentTarget.Unknown -> ExperimentTargetSurrogate(type = target.type)
            }
        }
    }
}

@Serializable
internal data class ExperimentAssignmentSurrogate(
    @SerialName("experiment_id") val experimentId: String,
    @SerialName("experiment_key") val experimentKey: String,
    @SerialName("variant_id") val variantId: String,
    @SerialName("variant_key") val variantKey: String,
    @Serializable(with = ConfigValueSerializer::class) val payload: AppActorConfigValue,
    @SerialName("value_type") val valueType: String,
    @SerialName("assigned_at") val assignedAt: String,
    @SerialName("exposure_mode") val exposureMode: String? = null,
    @SerialName("should_report_exposure") val shouldReportExposure: Boolean = false,
    @SerialName("is_holdout") val isHoldout: Boolean = false,
    val target: ExperimentTargetSurrogate? = null,
    @SerialName("exposure_token") val exposureToken: String? = null,
) {
    constructor(from: AppActorExperimentAssignment) : this(
        experimentId = from.experimentId,
        experimentKey = from.experimentKey,
        variantId = from.variantId,
        variantKey = from.variantKey,
        payload = from.payload,
        valueType = from.valueType.name.lowercase(),
        assignedAt = from.assignedAt,
        exposureMode = from.exposureMode,
        shouldReportExposure = from.shouldReportExposure,
        isHoldout = from.isHoldout,
        target = from.target?.let(ExperimentTargetSurrogate::from),
        exposureToken = from.exposureToken,
    )
}
