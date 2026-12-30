package com.appactor.android.backend.client

import com.appactor.android.backend.dto.AppActorBackendErrorDTO
import kotlinx.serialization.json.Json

internal object AppActorBackendJson {
    val instance: Json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
        isLenient = true
    }
}

internal data class AppActorResponseSignatureHeaders(
    val requestNonce: String? = null,
    val signature: String? = null,
    val signatureTimestamp: String? = null,
    val salt: String? = null,
    val mode: String? = null,
    val expires: String? = null,
    val bodySha256: String? = null,
    val keyId: String? = null,
) {
    companion object {
        fun fromHeaders(headers: okhttp3.Headers): AppActorResponseSignatureHeaders? {
            val requestNonce = headers["X-AppActor-Request-Nonce"]
            val signature = headers["X-AppActor-Signature"]
            val signatureTimestamp = headers["X-AppActor-Signature-Timestamp"]
            val salt = headers["X-AppActor-Signature-Salt"]
            val mode = headers["X-AppActor-Signature-Mode"]
            val keyId = headers["X-AppActor-Key-Id"]
            if (mode == null && requestNonce == null && signature == null &&
                signatureTimestamp == null && salt == null && keyId == null
            ) {
                return null
            }
            return AppActorResponseSignatureHeaders(
                requestNonce = requestNonce,
                signature = signature,
                signatureTimestamp = signatureTimestamp,
                salt = salt,
                mode = mode,
                expires = headers["X-AppActor-Signature-Expires"],
                bodySha256 = headers["X-AppActor-Body-SHA256"],
                keyId = keyId,
            )
        }
    }
}

internal data class AppActorBackendHttpResponse<T>(
    val body: T?,
    val statusCode: Int,
    val requestId: String? = null,
    val eTag: String? = null,
    val isNotModified: Boolean = false,
    val signatureHeaders: AppActorResponseSignatureHeaders? = null,
    val signatureVerified: Boolean = false,
    val remoteConfigRequiresUserContext: Boolean? = null,
    val bodySha256: String? = null,
    val customerPollTtl: Long? = null,
)

internal sealed class AppActorBackendException(
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause) {

    data class Network(
        val description: String,
        val throwable: Throwable? = null,
    ) : AppActorBackendException(description, throwable)

    data class Decoding(
        val description: String,
        val requestId: String? = null,
        val throwable: Throwable? = null,
    ) : AppActorBackendException(description, throwable)

    data class Signature(
        val result: AppActorResponseSignatureVerifier.VerificationResult,
        val requestId: String? = null,
    ) : AppActorBackendException(
        message = "Response signature verification failed: $result",
    )

    data class Http(
        val statusCode: Int,
        val requestId: String? = null,
        val error: AppActorBackendErrorDTO? = null,
        val rawBodyLength: Int? = null,
        val retryAfterSeconds: Double? = null,
        val signatureVerified: Boolean = false,
    ) : AppActorBackendException(
        message = buildString {
            append("HTTP ").append(statusCode)
            error?.code?.let { append(" (").append(it).append(")") }
            error?.message?.let { append(": ").append(it) }
        }
    ) {
        val isConcurrentMerge: Boolean
            get() = statusCode == 409 &&
                error?.message?.contains("Concurrent identity merge in progress", ignoreCase = true) == true
    }

    data class CustomerNotFound(
        val appUserId: String,
        val requestId: String? = null,
    ) : AppActorBackendException(
        message = "Customer not found for appUserId=$appUserId",
    )
}
