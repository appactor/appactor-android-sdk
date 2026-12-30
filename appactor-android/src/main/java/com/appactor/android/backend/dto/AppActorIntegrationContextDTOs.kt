package com.appactor.android.backend.dto

import kotlinx.serialization.Serializable

internal const val APPACTOR_INSTALL_PROOF_HEADER: String = "x-appactor-install-proof"

@Serializable
internal data class AppActorIntegrationSessionRequestDTO(
    val installId: String,
    val environment: String,
)

@Serializable
internal data class AppActorIntegrationSessionDataDTO(
    val sessionId: String,
    val installId: String,
    val environment: String,
    val status: String,
    val installProof: String,
    val createdAt: String? = null,
) {
    override fun toString(): String {
        return "AppActorIntegrationSessionDataDTO(sessionId=$sessionId, installId=$installId, environment=$environment, status=$status, installProof=<redacted>)"
    }
}

@Serializable
internal data class AppActorIntegrationSessionEnvelopeDTO(
    val data: AppActorIntegrationSessionDataDTO,
    override val requestId: String? = null,
) : AppActorRequestIdCarrier {
    override fun toString(): String {
        return "AppActorIntegrationSessionEnvelopeDTO(requestId=$requestId, data=$data)"
    }
}

@Serializable
internal data class AppActorIntegrationConsentSnapshotDTO(
    val decision: String,
    val policyVersion: String? = null,
    val version: Int,
)

@Serializable
internal data class AppActorIntegrationIdentifierMetadataDTO(
    val scopeKind: String,
    val scopeId: String,
    val key: String,
    val purpose: String,
    val state: String,
    val source: String,
    val trustLevel: String,
    val clientSeq: Long,
    val serverVersion: Int,
    val lastOperationId: String? = null,
    val observedAt: String? = null,
)

@Serializable
internal data class AppActorIntegrationContextStateDTO(
    val schemaVersion: Int,
    val installId: String,
    val consents: Map<String, AppActorIntegrationConsentSnapshotDTO>,
    val identifiers: List<AppActorIntegrationIdentifierMetadataDTO>,
)

@Serializable
internal data class AppActorIntegrationContextStateEnvelopeDTO(
    val data: AppActorIntegrationContextStateDTO,
    override val requestId: String? = null,
) : AppActorRequestIdCarrier

@Serializable
internal data class AppActorIntegrationContextCommandDTO(
    val operationId: String,
    val kind: String,
    val scopeKind: String? = null,
    val scopeId: String? = null,
    val key: String? = null,
    val value: String? = null,
    val clientSeq: Long? = null,
    val expectedServerVersion: Int? = null,
    val expectedConsentVersion: Int? = null,
    val observedAt: String? = null,
    val purpose: String? = null,
    val decision: String? = null,
    val policyVersion: String? = null,
    val expectedVersion: Int? = null,
)

@Serializable
internal data class AppActorIntegrationContextRequestDTO(
    val schemaVersion: Int,
    val installId: String,
    val commands: List<AppActorIntegrationContextCommandDTO>,
)

@Serializable
internal data class AppActorIntegrationContextItemResultDTO(
    val operationId: String,
    val kind: String,
    val scopeKind: String,
    val scopeId: String,
    val key: String? = null,
    val purpose: String? = null,
    val clientSeq: Long? = null,
    val version: Int? = null,
    val currentServerVersion: Int? = null,
    val currentConsentVersion: Int? = null,
    val status: String,
    val reason: String? = null,
    val currentConsent: AppActorIntegrationConsentSnapshotDTO? = null,
)

@Serializable
internal data class AppActorIntegrationContextResponseDTO(
    val schemaVersion: Int,
    val installId: String,
    val sessionMode: String,
    val results: List<AppActorIntegrationContextItemResultDTO>,
)

@Serializable
internal data class AppActorIntegrationContextResponseEnvelopeDTO(
    val data: AppActorIntegrationContextResponseDTO,
    override val requestId: String? = null,
) : AppActorRequestIdCarrier

@Serializable
internal data class AppActorLogoutRequestDTO(
    val appUserId: String,
    val installId: String? = null,
    val sessionId: String? = null,
)
