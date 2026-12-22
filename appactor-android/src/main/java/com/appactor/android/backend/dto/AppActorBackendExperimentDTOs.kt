package com.appactor.android.backend.dto

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

@Serializable
internal data class AppActorExperimentAssignmentEnvelopeDTO(
    val data: AppActorExperimentAssignmentResponseDTO,
    override val requestId: String? = null,
) : AppActorRequestIdCarrier

@Serializable
internal data class AppActorExperimentsEvaluateEnvelopeDTO(
    val data: AppActorExperimentsEvaluateDataDTO,
    override val requestId: String? = null,
) : AppActorRequestIdCarrier

@Serializable
internal data class AppActorExperimentSummaryDTO(
    val hasActive: Boolean? = null,
    val revision: String? = null,
    val negativeTtlSeconds: Long? = null,
)

@Serializable
internal data class AppActorExperimentsEvaluateDataDTO(
    val assignments: Map<String, AppActorExperimentAssignmentResponseDTO> = emptyMap(),
    val stickyToken: String? = null,
    val hasActiveExperiments: Boolean? = null,
    val revision: String? = null,
    val negativeTtlSeconds: Long? = null,
)

@Serializable
internal data class AppActorExperimentAssignmentResponseDTO(
    val inExperiment: Boolean = false,
    val reason: String? = null,
    val experiment: AppActorExperimentDTO? = null,
    val variant: AppActorExperimentVariantDTO? = null,
    val assignedAt: String? = null,
    val stickyToken: String? = null,
    val exposureToken: String? = null,
)

@Serializable
internal data class AppActorExperimentDTO(
    val id: String,
    val key: String,
    val exposureMode: String? = null,
    val shouldReportExposure: Boolean? = null,
)

@Serializable
internal data class AppActorExperimentVariantDTO(
    val id: String,
    val key: String,
    val valueType: String? = null,
    val payload: JsonElement,
    val target: AppActorExperimentTargetDTO? = null,
    val isHoldout: Boolean? = null,
)

@Serializable
internal data class AppActorExperimentTargetDTO(
    val type: String,
    val offeringId: String? = null,
    val screenRevisionId: String? = null,
    val remoteConfigValueId: String? = null,
)

@Serializable
internal data class AppActorExperimentExposureRequestDTO(
    val experimentId: String,
    val variantId: String,
    val exposureToken: String? = null,
)

@Serializable
internal data class AppActorExperimentExposureEnvelopeDTO(
    val data: AppActorExperimentExposureDataDTO? = null,
    val accepted: Boolean? = null,
    override val requestId: String? = null,
) : AppActorRequestIdCarrier

@Serializable
internal data class AppActorExperimentExposureDataDTO(
    val accepted: Boolean = true,
)
