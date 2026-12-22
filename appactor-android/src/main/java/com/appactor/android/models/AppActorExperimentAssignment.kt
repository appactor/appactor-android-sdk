package com.appactor.android.models

public sealed class AppActorExperimentTarget {
    public data class Offering(public val offeringId: String) : AppActorExperimentTarget()
    public data class Screen(public val screenRevisionId: String) : AppActorExperimentTarget()
    public data class RemoteConfig(public val remoteConfigValueId: String) : AppActorExperimentTarget()
    public data class Unknown(public val type: String) : AppActorExperimentTarget()
}

public data class AppActorExperimentAssignment(
    val experimentId: String,
    val experimentKey: String,
    val variantId: String,
    val variantKey: String,
    val payload: AppActorConfigValue,
    val valueType: AppActorConfigValueType,
    val assignedAt: String,
    val exposureMode: String? = null,
    val shouldReportExposure: Boolean = false,
    val isHoldout: Boolean = false,
    val target: AppActorExperimentTarget? = null,
    val exposureToken: String? = null,
)
