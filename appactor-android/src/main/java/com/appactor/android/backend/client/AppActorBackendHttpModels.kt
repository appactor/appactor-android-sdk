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

internal enum class AppActorExperimentStickyAction { Keep, Replace, Clear }

internal object AppActorExperimentStickyHeader {
    const val HEADER_NAME: String = "X-AppActor-Experiment-Sticky"
    const val MAX_LENGTH: Int = 4096

    /**
     * Validates a sticky A/B assignment token for safe HTTP header transport and disk storage:
     * non-empty after trim, printable ASCII (`0x20..0x7E`), and `<= 4096` chars.
     * Raw token contents must never be logged.
     */
    fun sanitize(raw: String?): String? {
        val trimmed = raw?.trim() ?: return null
        if (trimmed.isEmpty() || trimmed.length > MAX_LENGTH) return null
        for (index in 0 until trimmed.length) {
            val code = trimmed[index].code
            if (code < 0x20 || code > 0x7E) return null
        }
        return trimmed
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
) {
    companion object {
        fun fromHeaders(headers: okhttp3.Headers): AppActorResponseSignatureHeaders? {
            val requestNonce = headers["X-AppActor-Request-Nonce"]
            val signature = headers["X-AppActor-Signature"]
            val signatureTimestamp = headers["X-AppActor-Signature-Timestamp"]
            val salt = headers["X-AppActor-Signature-Salt"]
            val mode = headers["X-AppActor-Signature-Mode"]
            if (mode == null && requestNonce == null && signature == null && signatureTimestamp == null && salt == null) {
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
    val experimentStickyToken: String? = null,
    val bodySha256: String? = null,
    val experiments: com.appactor.android.backend.dto.AppActorExperimentSummaryDTO? = null,
    val customerPollTtl: Long? = null,
    val experimentStickyAction: AppActorExperimentStickyAction? = null,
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
