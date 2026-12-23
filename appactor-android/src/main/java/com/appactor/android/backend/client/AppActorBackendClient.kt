package com.appactor.android.backend.client

import com.appactor.android.backend.dto.AppActorCustomerEnvelopeDTO
import com.appactor.android.backend.dto.AppActorExperimentAssignmentEnvelopeDTO
import com.appactor.android.backend.dto.AppActorExperimentExposureEnvelopeDTO
import com.appactor.android.backend.dto.AppActorExperimentExposureRequestDTO
import com.appactor.android.backend.dto.AppActorExperimentsEvaluateEnvelopeDTO
import com.appactor.android.backend.dto.AppActorAttributesPatchRequestDTO
import com.appactor.android.backend.dto.AppActorGoogleReceiptRequestDTO
import com.appactor.android.backend.dto.AppActorGoogleReceiptResponseDTO
import com.appactor.android.backend.dto.AppActorGoogleRestoreRequestDTO
import com.appactor.android.backend.dto.AppActorGoogleRestoreResponseDTO
import com.appactor.android.backend.dto.AppActorGoogleSyncRequestDTO
import com.appactor.android.backend.dto.AppActorGoogleSyncResponseDTO
import com.appactor.android.backend.dto.AppActorIntegrationContextRequestDTO
import com.appactor.android.backend.dto.AppActorIntegrationContextResponseEnvelopeDTO
import com.appactor.android.backend.dto.AppActorIntegrationContextStateEnvelopeDTO
import com.appactor.android.backend.dto.AppActorIntegrationSessionEnvelopeDTO
import com.appactor.android.backend.dto.AppActorIntegrationSessionRequestDTO
import com.appactor.android.backend.dto.AppActorLogoutRequestDTO
import com.appactor.android.backend.dto.toRestoreRequest
import com.appactor.android.backend.dto.toSyncResponse
import com.appactor.android.backend.dto.AppActorIdentifyRequestDTO
import com.appactor.android.backend.dto.AppActorLoginRequestDTO
import com.appactor.android.backend.dto.AppActorLoginResponseDTO
import com.appactor.android.backend.dto.AppActorOfferingsEnvelopeDTO
import com.appactor.android.backend.dto.AppActorRemoteConfigsEnvelopeDTO
import com.appactor.android.backend.dto.AppActorStripeRedemptionRequestDTO
import com.appactor.android.backend.dto.AppActorStripeRedemptionResponseDTO

internal interface AppActorBackendClient {
    suspend fun identify(request: AppActorIdentifyRequestDTO): AppActorBackendHttpResponse<AppActorCustomerEnvelopeDTO>

    suspend fun login(
        request: AppActorLoginRequestDTO,
        stickyToken: String? = null,
    ): AppActorBackendHttpResponse<AppActorLoginResponseDTO>

    suspend fun getOfferings(
        eTag: String? = null,
        bodySha256: String? = null,
    ): AppActorBackendHttpResponse<AppActorOfferingsEnvelopeDTO>

    suspend fun getCustomer(
        appUserId: String,
        eTag: String? = null,
    ): AppActorBackendHttpResponse<AppActorCustomerEnvelopeDTO>

    suspend fun getRemoteConfigs(
        appUserId: String?,
        appVersion: String?,
        country: String?,
        eTag: String? = null,
        bodySha256: String? = null,
    ): AppActorBackendHttpResponse<AppActorRemoteConfigsEnvelopeDTO>

    suspend fun postExperimentAssignment(
        experimentKey: String,
        appUserId: String,
        appVersion: String?,
        country: String?,
        stickyToken: String? = null,
    ): AppActorBackendHttpResponse<AppActorExperimentAssignmentEnvelopeDTO>

    suspend fun postExperimentsEvaluate(
        appUserId: String,
        appVersion: String?,
        country: String?,
        stickyToken: String? = null,
    ): AppActorBackendHttpResponse<AppActorExperimentsEvaluateEnvelopeDTO> {
        throw UnsupportedOperationException("postExperimentsEvaluate is not implemented.")
    }

    suspend fun postExperimentExposure(
        appUserId: String,
        request: AppActorExperimentExposureRequestDTO,
        stickyToken: String? = null,
    ): AppActorBackendHttpResponse<AppActorExperimentExposureEnvelopeDTO> {
        throw UnsupportedOperationException("postExperimentExposure is not implemented.")
    }

    suspend fun patchUserAttributes(
        appUserId: String,
        request: AppActorAttributesPatchRequestDTO,
    ): AppActorBackendHttpResponse<Unit>

    suspend fun deleteUserAttribute(
        appUserId: String,
        key: String,
    ): AppActorBackendHttpResponse<Unit>

    suspend fun createIntegrationSession(
        appUserId: String,
        request: AppActorIntegrationSessionRequestDTO,
    ): AppActorBackendHttpResponse<AppActorIntegrationSessionEnvelopeDTO> {
        throw UnsupportedOperationException("createIntegrationSession is not implemented.")
    }

    suspend fun getIntegrationContext(
        appUserId: String,
        installId: String,
        installProof: String,
    ): AppActorBackendHttpResponse<AppActorIntegrationContextStateEnvelopeDTO> {
        throw UnsupportedOperationException("getIntegrationContext is not implemented.")
    }

    suspend fun postIntegrationContext(
        appUserId: String,
        installProof: String,
        request: AppActorIntegrationContextRequestDTO,
    ): AppActorBackendHttpResponse<AppActorIntegrationContextResponseEnvelopeDTO> {
        throw UnsupportedOperationException("postIntegrationContext is not implemented.")
    }

    suspend fun logout(
        request: AppActorLogoutRequestDTO,
        installProof: String? = null,
    ): AppActorBackendHttpResponse<Unit> {
        throw UnsupportedOperationException("logout is not implemented.")
    }

    suspend fun postGoogleReceipt(
        request: AppActorGoogleReceiptRequestDTO,
    ): AppActorBackendHttpResponse<AppActorGoogleReceiptResponseDTO>

    suspend fun postGoogleRestore(
        request: AppActorGoogleRestoreRequestDTO,
    ): AppActorBackendHttpResponse<AppActorGoogleRestoreResponseDTO>

    suspend fun postStripeRedemption(
        request: AppActorStripeRedemptionRequestDTO,
    ): AppActorBackendHttpResponse<AppActorStripeRedemptionResponseDTO> {
        throw UnsupportedOperationException("postStripeRedemption is not implemented.")
    }

    suspend fun postGoogleSync(
        request: AppActorGoogleSyncRequestDTO,
    ): AppActorBackendHttpResponse<AppActorGoogleSyncResponseDTO> {
        val restore = postGoogleRestore(request.toRestoreRequest())
        return AppActorBackendHttpResponse(
            body = restore.body?.toSyncResponse(),
            statusCode = restore.statusCode,
            requestId = restore.requestId,
            eTag = restore.eTag,
            isNotModified = restore.isNotModified,
            signatureHeaders = restore.signatureHeaders,
            signatureVerified = restore.signatureVerified,
            remoteConfigRequiresUserContext = restore.remoteConfigRequiresUserContext,
            experimentStickyToken = restore.experimentStickyToken,
        )
    }
}
