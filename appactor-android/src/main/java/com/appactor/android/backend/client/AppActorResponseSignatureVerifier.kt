package com.appactor.android.backend.client

import com.appactor.android.internal.AppActorClock
import com.google.crypto.tink.signature.Ed25519PublicKey
import com.google.crypto.tink.subtle.Ed25519Verify
import com.google.crypto.tink.util.Bytes
import java.util.Base64
import kotlin.math.abs
import kotlin.math.max

internal object AppActorResponseSignatureVerifier {

    internal const val v1PublicKeyBase64: String = "ucf5p+d5KfS0hZDKe/GFsDMumPpJtwdDHQFB9ymfMlA="
    internal const val rootPublicKeyBase64: String = "T7+gp+5ABLXlyTpnrWWVanJJcpuijExFBn5n/Ek/I1Q="

    private const val maxTimestampDriftSeconds: Double = 300.0
    private const val v2BlobSize: Int = 180
    private const val v1SignatureSize: Int = 64
    private const val certHeaderSize: Int = 52
    private val certPrefix: ByteArray = "appactor-cert-v1".toByteArray(Charsets.UTF_8)

    internal enum class VerificationResult {
        Success,
        SignatureMissing,
        SigningNotSupported,
        SignatureInvalid,
        TimestampOutOfRange,
        NonceMismatch,
        PublicKeyUnavailable,
        IntermediateCertInvalid,
        IntermediateKeyExpired,
    }

    /**
     * [requestBinding] is the request's [requestBinding] when it sent
     * `X-AppActor-Signature-Binding: request`, and null when it didn't.
     */
    internal fun verify(
        headers: AppActorResponseSignatureHeaders?,
        body: String,
        sentNonce: String?,
        apiKey: String,
        requestPath: String,
        eTag: String,
        requestBinding: String?,
        statusCode: Int? = null,
    ): VerificationResult {
        return verify(
            headers = headers,
            body = body,
            sentNonce = sentNonce,
            apiKey = apiKey,
            requestPath = requestPath,
            eTag = eTag,
            v1PublicKey = decodeBase64(v1PublicKeyBase64),
            rootPublicKey = decodeBase64(rootPublicKeyBase64),
            nowEpochSeconds = AppActorClock.currentEpochSeconds(),
            requestBinding = requestBinding,
            statusCode = statusCode,
        )
    }

    internal fun verifyWithClockCalibration(
        headers: AppActorResponseSignatureHeaders?,
        body: String,
        sentNonce: String?,
        apiKey: String,
        requestPath: String,
        eTag: String,
        requestBinding: String?,
        statusCode: Int? = null,
        httpDateHeader: String? = null,
        v1PublicKey: ByteArray? = decodeBase64(v1PublicKeyBase64),
        rootPublicKey: ByteArray? = decodeBase64(rootPublicKeyBase64),
    ): VerificationResult {
        val nowEpochSeconds = AppActorClock.currentEpochSeconds()
        val result = verify(
            headers = headers,
            body = body,
            sentNonce = sentNonce,
            apiKey = apiKey,
            requestPath = requestPath,
            eTag = eTag,
            v1PublicKey = v1PublicKey,
            rootPublicKey = rootPublicKey,
            nowEpochSeconds = nowEpochSeconds,
            requestBinding = requestBinding,
            statusCode = statusCode,
        )
        if (sentNonce == null) return result
        val signedTimestamp = headers?.signatureTimestamp?.toDoubleOrNull()?.takeIf { it.isFinite() } ?: return result
        val serverTime = AppActorClock.parseHttpDateEpochSeconds(httpDateHeader) ?: signedTimestamp
        if (result == VerificationResult.Success) {
            if (abs(serverTime - signedTimestamp) <= maxTimestampDriftSeconds) {
                AppActorClock.calibrateToEpochSeconds(serverTime)
            }
            return result
        }
        if (result != VerificationResult.TimestampOutOfRange &&
            result != VerificationResult.IntermediateCertInvalid &&
            result != VerificationResult.IntermediateKeyExpired
        ) return result

        val verifiedAtServerDate = verify(
            headers = headers,
            body = body,
            sentNonce = sentNonce,
            apiKey = apiKey,
            requestPath = requestPath,
            eTag = eTag,
            v1PublicKey = v1PublicKey,
            rootPublicKey = rootPublicKey,
            nowEpochSeconds = serverTime,
            requestBinding = requestBinding,
            statusCode = statusCode,
        )
        if (verifiedAtServerDate == VerificationResult.Success &&
            AppActorClock.calibrateToEpochSeconds(serverTime)
        ) {
            return VerificationResult.Success
        }
        return result
    }

    internal fun verify(
        headers: AppActorResponseSignatureHeaders?,
        body: String,
        sentNonce: String?,
        apiKey: String,
        requestPath: String,
        eTag: String,
        v1PublicKey: ByteArray?,
        rootPublicKey: ByteArray?,
        nowEpochSeconds: Double,
        requestBinding: String? = null,
        statusCode: Int? = null,
    ): VerificationResult {
        if (statusCode == 304 && body.isNotEmpty()) {
            return VerificationResult.SignatureInvalid
        }
        if (sentNonce != null) {
            return verifyNonceBased(headers, body, sentNonce, apiKey, requestBinding, statusCode, v1PublicKey, rootPublicKey, nowEpochSeconds)
        }
        return verifySaltBased(headers, body, apiKey, requestPath, eTag, v1PublicKey, rootPublicKey, nowEpochSeconds)
    }

    internal fun sha256Hex(bytes: ByteArray): String =
        java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }

    internal fun verifyCatalog(
        headers: AppActorResponseSignatureHeaders,
        rawBytes: ByteArray,
        apiKey: String,
        target: String,
        eTag: String?,
        status: Int,
        sentETag: String?,
        cachedBodySha256: String?,
        httpDate: String?,
        publicKey: ByteArray? = decodeBase64(v1PublicKeyBase64),
    ): VerificationResult {
        val signature = headers.signature ?: return VerificationResult.SignatureMissing
        val signed = headers.signatureTimestamp ?: return VerificationResult.SignatureMissing
        val expires = headers.expires ?: return VerificationResult.SignatureMissing
        val hash = headers.bodySha256 ?: return VerificationResult.SignatureMissing
        if (eTag.isNullOrBlank()) return VerificationResult.SignatureMissing
        val tag = eTag.removePrefix("W/")
        val matches = when (status) {
            200 -> sha256Hex(rawBytes) == hash
            304 -> rawBytes.isEmpty() && sentETag?.removePrefix("W/") == tag && cachedBodySha256 == hash
            else -> false
        }
        if (!matches || tag != "\"$hash\"" || !hash.matches(Regex("[0-9a-f]{64}"))) {
            return VerificationResult.SignatureInvalid
        }
        val start = signed.toLongOrNull() ?: return VerificationResult.SignatureInvalid
        val end = expires.toLongOrNull() ?: return VerificationResult.SignatureInvalid
        if (start < 0 || end <= start || end - start > 86400) return VerificationResult.TimestampOutOfRange
        val pkHash = sha256Hex(apiKey.toByteArray())
        val payload = listOf("catalog-v1", pkHash, target, eTag, signed, expires, hash).joinToString("\n")
        val bytes = decodeBase64(signature) ?: return VerificationResult.SignatureInvalid
        val verified = verifyV1(bytes, payload.toByteArray(), publicKey)
        if (verified != VerificationResult.Success) return verified

        // The Date header alone is never trusted to adjust the shared clock.
        fun validAt(now: Double) = start <= now + maxTimestampDriftSeconds && now <= end
        if (!validAt(AppActorClock.currentEpochSeconds())) {
            val date = AppActorClock.parseHttpDateEpochSeconds(httpDate)
            if (date == null || !validAt(date) || !AppActorClock.calibrateToEpochSeconds(date) ||
                !validAt(AppActorClock.currentEpochSeconds())
            ) return VerificationResult.TimestampOutOfRange
        }
        return VerificationResult.Success
    }

    // ── Nonce-based verification ──

    private fun verifyNonceBased(
        headers: AppActorResponseSignatureHeaders?,
        body: String,
        sentNonce: String,
        apiKey: String,
        requestBinding: String?,
        statusCode: Int?,
        v1PublicKey: ByteArray?,
        rootPublicKey: ByteArray?,
        nowEpochSeconds: Double,
    ): VerificationResult {
        val echoedNonce = headers?.requestNonce ?: return VerificationResult.SigningNotSupported
        val signatureBase64 = headers.signature ?: return VerificationResult.SignatureMissing
        val timestamp = headers.signatureTimestamp ?: return VerificationResult.SignatureMissing

        if (echoedNonce != sentNonce) {
            return VerificationResult.NonceMismatch
        }

        val payload = noncePayloadBytes(sentNonce, timestamp, statusCode, apiKey, requestBinding, body)
        return validateTimestampAndDispatch(signatureBase64, timestamp, payload, v1PublicKey, rootPublicKey, nowEpochSeconds)
    }

    private fun verifySaltBased(
        headers: AppActorResponseSignatureHeaders?,
        body: String,
        apiKey: String,
        requestPath: String,
        eTag: String,
        v1PublicKey: ByteArray?,
        rootPublicKey: ByteArray?,
        nowEpochSeconds: Double,
    ): VerificationResult {
        val salt = headers?.salt ?: return VerificationResult.SigningNotSupported
        val signatureBase64 = headers.signature ?: return VerificationResult.SignatureMissing
        val timestamp = headers.signatureTimestamp ?: return VerificationResult.SignatureMissing

        val payload = saltPayloadBytes(salt, apiKey, requestPath, timestamp, eTag, body)
        return validateTimestampAndDispatch(signatureBase64, timestamp, payload, v1PublicKey, rootPublicKey, nowEpochSeconds)
    }

    private fun validateTimestampAndDispatch(
        signatureBase64: String,
        timestamp: String,
        payload: ByteArray,
        v1PublicKey: ByteArray?,
        rootPublicKey: ByteArray?,
        nowEpochSeconds: Double,
    ): VerificationResult {
        val timestampValue = timestamp.toDoubleOrNull()
            ?.takeIf { it.isFinite() }
            ?: return VerificationResult.SignatureMissing

        if (abs(nowEpochSeconds - timestampValue) > maxTimestampDriftSeconds) {
            return VerificationResult.TimestampOutOfRange
        }

        val signatureBlob = decodeBase64(signatureBase64)
            ?: return VerificationResult.SignatureInvalid

        return when (signatureBlob.size) {
            v1SignatureSize -> verifyV1(
                signature = signatureBlob,
                payload = payload,
                publicKey = v1PublicKey,
            )

            v2BlobSize -> verifyV2(
                blob = signatureBlob,
                payload = payload,
                rootPublicKey = rootPublicKey,
                nowEpochSeconds = nowEpochSeconds,
            )

            else -> VerificationResult.SignatureInvalid
        }
    }

    private fun verifyV1(
        signature: ByteArray,
        payload: ByteArray,
        publicKey: ByteArray?,
    ): VerificationResult {
        val key = publicKey ?: return VerificationResult.PublicKeyUnavailable
        val isValid = verifyEd25519(
            publicKey = key,
            signature = signature,
            payload = payload,
        )
        return if (isValid) VerificationResult.Success else VerificationResult.SignatureInvalid
    }

    private fun verifyV2(
        blob: ByteArray,
        payload: ByteArray,
        rootPublicKey: ByteArray?,
        nowEpochSeconds: Double,
    ): VerificationResult {
        val rootKey = rootPublicKey ?: return VerificationResult.PublicKeyUnavailable
        if (blob[0].toInt() != 0x02 || blob[1].toInt() != 0x00) {
            return VerificationResult.SignatureInvalid
        }

        val certHeader = blob.copyOfRange(0, certHeaderSize)
        val rootCertSignature = blob.copyOfRange(52, 116)
        val payloadSignature = blob.copyOfRange(116, 180)

        val issuedAt = readUInt64BE(certHeader, 4)
        val expiresAt = readUInt64BE(certHeader, 12)
        val nowSeconds = max(0.0, nowEpochSeconds).toLong().toULong()

        if (nowSeconds < issuedAt) {
            return VerificationResult.IntermediateCertInvalid
        }
        if (nowSeconds >= expiresAt) {
            return VerificationResult.IntermediateKeyExpired
        }

        val certPayload = ByteArray(certPrefix.size + certHeader.size).also { combined ->
            certPrefix.copyInto(combined, destinationOffset = 0)
            certHeader.copyInto(combined, destinationOffset = certPrefix.size)
        }

        val rootSignatureValid = verifyEd25519(
            publicKey = rootKey,
            signature = rootCertSignature,
            payload = certPayload,
        )
        if (!rootSignatureValid) {
            return VerificationResult.IntermediateCertInvalid
        }

        val intermediatePublicKey = certHeader.copyOfRange(20, 52)
        val payloadValid = verifyEd25519(
            publicKey = intermediatePublicKey,
            signature = payloadSignature,
            payload = payload,
        )
        return if (payloadValid) VerificationResult.Success else VerificationResult.SignatureInvalid
    }

    // The API key as well: every nonce request sends `X-AppActor-Signature-Api-Key: include`.
    // Every project is signed with the same key, so without it another project's signed answer
    // would pass as this app's.
    private fun noncePayloadBytes(
        sentNonce: String,
        timestamp: String,
        statusCode: Int?,
        apiKey: String,
        requestBinding: String?,
        body: String,
    ): ByteArray {
        val statusLine = statusCode?.let { "$it\n" }.orEmpty()
        val bound = requestBinding?.let { "$it\n" }.orEmpty()
        return "$sentNonce\n$timestamp\n$statusLine$apiKey\n$bound$body".toByteArray(Charsets.UTF_8)
    }

    /**
     * What the backend signs next to the nonce for a request bound with
     * `X-AppActor-Signature-Binding: request`: the method, path + query, and the lowercase hex
     * SHA-256 of the body (of no bytes when there is none). As on iOS.
     */
    internal fun requestBinding(method: String, target: String, body: ByteArray): String {
        return "$method\n$target\n${sha256Hex(body)}"
    }

    private fun saltPayloadBytes(
        salt: String,
        apiKey: String,
        requestPath: String,
        timestamp: String,
        eTag: String,
        body: String,
    ): ByteArray {
        return "$salt\n$apiKey\n$requestPath\n$timestamp\n$eTag\n$body".toByteArray(Charsets.UTF_8)
    }

    // Tink uses Conscrypt's Ed25519 where the device has it, else pure Java. Its first use loads
    // classes, which is fine: the backend client only verifies on its IO dispatcher.
    private fun verifyEd25519(
        publicKey: ByteArray,
        signature: ByteArray,
        payload: ByteArray,
    ): Boolean {
        return runCatching {
            Ed25519Verify.create(Ed25519PublicKey.create(Bytes.copyFrom(publicKey))).verify(signature, payload)
            true
        }.getOrDefault(false)
    }

    // Standard alphabet, as the backend encodes with Node's toString('base64').
    private fun decodeBase64(base64: String): ByteArray? {
        return runCatching { Base64.getDecoder().decode(base64) }.getOrNull()
    }

    private fun readUInt64BE(
        bytes: ByteArray,
        offset: Int,
    ): ULong {
        var value = 0UL
        for (index in 0 until 8) {
            value = (value shl 8) or bytes[offset + index].toUByte().toULong()
        }
        return value
    }
}
