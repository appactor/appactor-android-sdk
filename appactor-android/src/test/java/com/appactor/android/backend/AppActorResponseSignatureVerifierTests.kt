package com.appactor.android.backend

import com.appactor.android.backend.client.AppActorResponseSignatureHeaders
import com.appactor.android.backend.client.AppActorResponseSignatureVerifier
import com.appactor.android.internal.AppActorClock
import com.google.crypto.tink.subtle.Ed25519Sign
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Base64

class AppActorResponseSignatureVerifierTests {

    @Test
    fun catalogSignatureBindsRawBodyValidatorTargetKeyAndTime() {
        val keys = Ed25519Sign.KeyPair.newKeyPair()
        val verifier = AppActorResponseSignatureVerifier
        val pk = verifier.sha256Hex("pk_test".toByteArray())
        val target = "/v1/public/catalog/$pk/remote-config?app_version=v1%2B2&country=TR"
        val raw = """{ "data": [], "unknown": "ç" }""".toByteArray()
        val hash = verifier.sha256Hex(raw)
        val tag = "W/\"$hash\""
        val start = 1710000000L
        fun signed(end: Long): AppActorResponseSignatureHeaders {
            val payload = "catalog-v1\n$pk\n$target\n$tag\n$start\n$end\n$hash"
            return AppActorResponseSignatureHeaders(
                signature = Base64.getEncoder().encodeToString(signPayload(keys, payload.toByteArray())),
                signatureTimestamp = start.toString(), expires = end.toString(), bodySha256 = hash,
                mode = "CaTaLoG-V1",
            )
        }
        val valid = signed(start + 86400)
        val success = AppActorResponseSignatureVerifier.VerificationResult.Success
        val invalid = AppActorResponseSignatureVerifier.VerificationResult.SignatureInvalid
        val expired = AppActorResponseSignatureVerifier.VerificationResult.TimestampOutOfRange
        fun verify(
            h: AppActorResponseSignatureHeaders = valid, bytes: ByteArray = raw, status: Int = 200,
            sent: String? = tag.removePrefix("W/"), cached: String? = hash, path: String = target,
            key: String = "pk_test", date: String? = null, etag: String? = tag,
        ) = verifier.verifyCatalog(h, bytes, key, path, etag, status, sent, cached, date, keys.publicKey)
        var now = start
        val elapsed = 10_000L
        AppActorClock.setClockForTests({ now * 1000 }, elapsedRealtimeProvider = { elapsed })
        try {
            assertEquals(success, verify())
            assertEquals(invalid, verify(path = target + "&debug=true"))
            assertEquals(invalid, verify(key = "pk_other"))
            assertEquals(invalid, verify(bytes = raw + 32.toByte()))
            assertEquals(invalid, verify(etag = "other"))
            assertEquals(invalid, verify(status = 304))
            assertEquals(success, verify(status = 304, bytes = byteArrayOf()))
            assertEquals(invalid, verify(status = 304, bytes = byteArrayOf(), cached = null))
            assertEquals(invalid, verify(status = 304, bytes = byteArrayOf(), cached = "wrong"))
            assertEquals(invalid, verify(status = 304, bytes = byteArrayOf(), sent = "wrong"))
            val missing = AppActorResponseSignatureVerifier.VerificationResult.SignatureMissing
            listOf(valid.copy(signature = null), valid.copy(signatureTimestamp = null),
                valid.copy(expires = null), valid.copy(bodySha256 = null)).forEach { assertEquals(missing, verify(it)) }
            assertEquals(missing, verify(etag = null))
            assertEquals(expired, verify(signed(start)))
            assertEquals(expired, verify(signed(start + 86401)))
            now = start - 300
            assertEquals(success, verify())
            now--
            assertEquals(expired, verify())
            // Strict half-open expiry [start - drift, end): end - 1 accepted, end rejected.
            now = start + 86400 - 1
            assertEquals(success, verify())
            now = start + 86400
            assertEquals(expired, verify(date = "invalid"))
            val date = "Sat, 9 Mar 2024 16:00:00 GMT"
            assertEquals(invalid, verify(date = date, path = "wrong"))
            assertEquals(now * 1000, AppActorClock.currentTimeMillis())
            // Expired catalog with an earlier valid HTTP Date must stay rejected and never calibrate AppActorClock.
            assertEquals(expired, verify(date = date))
            assertEquals(now * 1000, AppActorClock.currentTimeMillis())
            now += 1
            assertEquals(now * 1000, AppActorClock.currentTimeMillis())
            // When already calibrated, an expired catalog with an earlier valid HTTP Date must not pull clock backward.
            val calibratedEpoch = start + 86400.0
            assertEquals(true, AppActorClock.calibrateToEpochSeconds(calibratedEpoch))
            assertEquals(expired, verify(date = date))
            assertEquals((calibratedEpoch * 1000).toLong(), AppActorClock.currentTimeMillis())
        } finally {
            AppActorClock.resetForTests()
        }
    }

    @Test
    fun `catalog X-AppActor-Key-Id fails closed on unknown blank malformed and supports rotation`() {
        val primary = Ed25519Sign.KeyPair.newKeyPair()
        val rotated = Ed25519Sign.KeyPair.newKeyPair()
        val verifier = AppActorResponseSignatureVerifier
        val primaryId = verifier.computeKeyId(primary.publicKey)
        val rotatedId = verifier.computeKeyId(rotated.publicKey)
        val keyring = mapOf(primaryId to primary.publicKey, rotatedId to rotated.publicKey)
        val pk = verifier.sha256Hex("pk_test".toByteArray())
        val target = "/v1/public/catalog/$pk/offerings"
        val raw = """{"data":{}}""".toByteArray()
        val hash = verifier.sha256Hex(raw)
        val tag = "W/\"$hash\""
        val start = 1710000000L
        val end = start + 3600L
        val payload = "catalog-v1\n$pk\n$target\n$tag\n$start\n$end\n$hash".toByteArray()

        fun headers(keyPair: Ed25519Sign.KeyPair, keyId: String?) = AppActorResponseSignatureHeaders(
            signature = Base64.getEncoder().encodeToString(signPayload(keyPair, payload)),
            signatureTimestamp = start.toString(),
            expires = end.toString(),
            bodySha256 = hash,
            mode = "catalog-v1",
            keyId = keyId,
        )

        fun verify(h: AppActorResponseSignatureHeaders) = verifier.verifyCatalog(
            headers = h,
            rawBytes = raw,
            apiKey = "pk_test",
            target = target,
            eTag = tag,
            status = 200,
            sentETag = null,
            cachedBodySha256 = null,
            httpDate = null,
            keyring = keyring,
            defaultPublicKey = primary.publicKey,
        )

        AppActorClock.setClockForTests({ (start + 10) * 1000 }, elapsedRealtimeProvider = { 5_000L })
        try {
            assertEquals(AppActorResponseSignatureVerifier.VerificationResult.Success, verify(headers(primary, primaryId)))
            assertEquals(AppActorResponseSignatureVerifier.VerificationResult.Success, verify(headers(rotated, rotatedId)))
            assertEquals(AppActorResponseSignatureVerifier.VerificationResult.Success, verify(headers(primary, null)))

            // Unknown, blank, whitespace, and malformed keyIds must fail closed even with a valid default-key signature.
            listOf("0000000000000000", "", "   ", primaryId.uppercase(), "bad-key-id").forEach { badKeyId ->
                assertEquals(
                    "expected SignatureInvalid for keyId='$badKeyId'",
                    AppActorResponseSignatureVerifier.VerificationResult.SignatureInvalid,
                    verify(headers(primary, badKeyId)),
                )
            }

            // Reusable Ed25519 verifier helper matches keyring and fails closed on unknown keyId.
            val sig = signPayload(rotated, "offline-pack".toByteArray())
            assertEquals(
                AppActorResponseSignatureVerifier.VerificationResult.Success,
                verifier.verifyEd25519Signature(sig, "offline-pack".toByteArray(), rotatedId, keyring),
            )
            assertEquals(
                AppActorResponseSignatureVerifier.VerificationResult.SignatureInvalid,
                verifier.verifyEd25519Signature(sig, "offline-pack".toByteArray(), "deadbeef01234567", keyring),
            )
        } finally {
            AppActorClock.resetForTests()
        }
    }

    @Test
    fun `calibrated clock stays anchored to monotonic elapsedRealtime across wall clock jumps`() {
        var wallMs = 1_710_000_000_000L
        var elapsedMs = 100_000L
        AppActorClock.setClockForTests(
            provider = { wallMs },
            elapsedRealtimeProvider = { elapsedMs },
        )
        try {
            assertEquals(wallMs, AppActorClock.currentTimeMillis())
            assertEquals(true, AppActorClock.calibrateToEpochSeconds(1_720_000_000.0))

            // Wall clock jumps +3600s and -3600s must not shift calibrated timestamp.
            wallMs += 3_600_000L
            assertEquals(1_720_000_000_000L, AppActorClock.calibratedTimestampMs())
            wallMs -= 7_200_000L
            assertEquals(1_720_000_000_000L, AppActorClock.calibratedTimestampMs())

            // Advancing monotonic elapsed time advances calibrated clock strictly by delta.
            elapsedMs += 15_000L
            assertEquals(1_720_000_015_000L, AppActorClock.calibratedTimestampMs())
            assertEquals(1_720_000_015.0, AppActorClock.calibratedNowSeconds(), 0.0)
        } finally {
            AppActorClock.resetForTests()
        }
    }

    // ── Nonce-based tests ──

    @Test
    fun `only a verified nonce timestamp recalibrates without Date`() {
        val keyPair = Ed25519Sign.KeyPair.newKeyPair()
        val payload = "nonce\n1710000000\npk_test\n{}".toByteArray()
        val headers = AppActorResponseSignatureHeaders(
            requestNonce = "nonce", signatureTimestamp = "1710000000",
            signature = Base64.getEncoder().encodeToString(signPayload(keyPair, payload)),
        )
        fun verify(body: String) = AppActorResponseSignatureVerifier.verifyWithClockCalibration(
            headers, body, "nonce", "pk_test", "/identify", "", null, v1PublicKey = keyPair.publicKey,
        )
        AppActorClock.setClockForTests({ 1710100000000L })
        try {
            verify("tampered")
            assertEquals(1710100000000L, AppActorClock.currentTimeMillis())
            assertEquals(AppActorResponseSignatureVerifier.VerificationResult.Success, verify("{}"))
            assertEquals(1710000000000L, AppActorClock.currentTimeMillis())
        } finally {
            AppActorClock.resetForTests()
        }
    }

    @Test
    fun `v1 nonce based signature verifies successfully`() {
        val keyPair = Ed25519Sign.KeyPair.newKeyPair()
        val publicKey = keyPair.publicKey
        val nonce = "nonce_123"
        val timestamp = "1710000000"
        val body = """{"hello":"world"}"""
        val payload = "$nonce\n$timestamp\npk_test_123\n$body".toByteArray(Charsets.UTF_8)
        val signature = signPayload(keyPair, payload)

        val result = AppActorResponseSignatureVerifier.verify(
            headers = AppActorResponseSignatureHeaders(
                requestNonce = nonce,
                signature = Base64.getEncoder().encodeToString(signature),
                signatureTimestamp = timestamp,
            ),
            body = body,
            sentNonce = nonce,
            apiKey = "pk_test_123",
            requestPath = "/v1/payment/identify",
            eTag = "",
            v1PublicKey = publicKey,
            rootPublicKey = null,
            nowEpochSeconds = timestamp.toDouble(),
        )

        assertEquals(AppActorResponseSignatureVerifier.VerificationResult.Success, result)
    }

    @Test
    fun `missing signature returns signature missing`() {
        val result = AppActorResponseSignatureVerifier.verify(
            headers = AppActorResponseSignatureHeaders(
                requestNonce = "nonce_123",
                signature = null,
                signatureTimestamp = "1710000000",
            ),
            body = """{"hello":"world"}""",
            sentNonce = "nonce_123",
            apiKey = "pk_test_123",
            requestPath = "/v1/payment/identify",
            eTag = "",
            v1PublicKey = ByteArray(32),
            rootPublicKey = null,
            nowEpochSeconds = 1710000000.0,
        )

        assertEquals(AppActorResponseSignatureVerifier.VerificationResult.SignatureMissing, result)
    }

    @Test
    fun `nonce mismatch returns nonce mismatch`() {
        val keyPair = Ed25519Sign.KeyPair.newKeyPair()
        val publicKey = keyPair.publicKey
        val timestamp = "1710000000"
        val body = """{"hello":"world"}"""
        val payload = "sent_nonce\n$timestamp\npk_test_123\n$body".toByteArray(Charsets.UTF_8)
        val signature = signPayload(keyPair, payload)

        val result = AppActorResponseSignatureVerifier.verify(
            headers = AppActorResponseSignatureHeaders(
                requestNonce = "echoed_nonce",
                signature = Base64.getEncoder().encodeToString(signature),
                signatureTimestamp = timestamp,
            ),
            body = body,
            sentNonce = "sent_nonce",
            apiKey = "pk_test_123",
            requestPath = "/v1/payment/identify",
            eTag = "",
            v1PublicKey = publicKey,
            rootPublicKey = null,
            nowEpochSeconds = timestamp.toDouble(),
        )

        assertEquals(AppActorResponseSignatureVerifier.VerificationResult.NonceMismatch, result)
    }

    // ── Salt-based tests ──

    @Test
    fun `v1 salt based signature verifies successfully`() {
        val keyPair = Ed25519Sign.KeyPair.newKeyPair()
        val publicKey = keyPair.publicKey
        val salt = Base64.getEncoder().encodeToString(ByteArray(16) { it.toByte() })
        val apiKey = "pk_test_123"
        val path = "/v1/payment/offerings"
        val timestamp = "1710000000"
        val eTag = "W/\"abc123\""
        val body = """{"data":{"offerings":[]}}"""
        val payload = "$salt\n$apiKey\n$path\n$timestamp\n$eTag\n$body".toByteArray(Charsets.UTF_8)
        val signature = signPayload(keyPair, payload)

        val result = AppActorResponseSignatureVerifier.verify(
            headers = AppActorResponseSignatureHeaders(
                salt = salt,
                signature = Base64.getEncoder().encodeToString(signature),
                signatureTimestamp = timestamp,
            ),
            body = body,
            sentNonce = null,
            apiKey = apiKey,
            requestPath = path,
            eTag = eTag,
            v1PublicKey = publicKey,
            rootPublicKey = null,
            nowEpochSeconds = timestamp.toDouble(),
        )

        assertEquals(AppActorResponseSignatureVerifier.VerificationResult.Success, result)
    }

    @Test
    fun `salt based with empty etag verifies successfully`() {
        val keyPair = Ed25519Sign.KeyPair.newKeyPair()
        val publicKey = keyPair.publicKey
        val salt = Base64.getEncoder().encodeToString(ByteArray(16) { 0x42 })
        val apiKey = "pk_test_123"
        val path = "/v1/remote-config"
        val timestamp = "1710000000"
        val eTag = ""
        val body = """{"data":[]}"""
        val payload = "$salt\n$apiKey\n$path\n$timestamp\n$eTag\n$body".toByteArray(Charsets.UTF_8)
        val signature = signPayload(keyPair, payload)

        val result = AppActorResponseSignatureVerifier.verify(
            headers = AppActorResponseSignatureHeaders(
                salt = salt,
                signature = Base64.getEncoder().encodeToString(signature),
                signatureTimestamp = timestamp,
            ),
            body = body,
            sentNonce = null,
            apiKey = apiKey,
            requestPath = path,
            eTag = eTag,
            v1PublicKey = publicKey,
            rootPublicKey = null,
            nowEpochSeconds = timestamp.toDouble(),
        )

        assertEquals(AppActorResponseSignatureVerifier.VerificationResult.Success, result)
    }

    @Test
    fun `salt based missing salt header returns signing not supported`() {
        val result = AppActorResponseSignatureVerifier.verify(
            headers = AppActorResponseSignatureHeaders(
                signature = Base64.getEncoder().encodeToString(ByteArray(64)),
                signatureTimestamp = "1710000000",
            ),
            body = """{"data":{}}""",
            sentNonce = null,
            apiKey = "pk_test_123",
            requestPath = "/v1/payment/offerings",
            eTag = "",
            v1PublicKey = ByteArray(32),
            rootPublicKey = null,
            nowEpochSeconds = 1710000000.0,
        )

        assertEquals(AppActorResponseSignatureVerifier.VerificationResult.SigningNotSupported, result)
    }

    @Test
    fun `salt based missing signature returns signature missing`() {
        val result = AppActorResponseSignatureVerifier.verify(
            headers = AppActorResponseSignatureHeaders(
                salt = Base64.getEncoder().encodeToString(ByteArray(16)),
                signature = null,
                signatureTimestamp = "1710000000",
            ),
            body = """{"data":{}}""",
            sentNonce = null,
            apiKey = "pk_test_123",
            requestPath = "/v1/payment/offerings",
            eTag = "",
            v1PublicKey = ByteArray(32),
            rootPublicKey = null,
            nowEpochSeconds = 1710000000.0,
        )

        assertEquals(AppActorResponseSignatureVerifier.VerificationResult.SignatureMissing, result)
    }

    @Test
    fun `salt based wrong api key returns signature invalid`() {
        val keyPair = Ed25519Sign.KeyPair.newKeyPair()
        val publicKey = keyPair.publicKey
        val salt = Base64.getEncoder().encodeToString(ByteArray(16) { it.toByte() })
        val timestamp = "1710000000"
        val body = """{"data":{}}"""
        val payload = "$salt\npk_correct\n/v1/payment/offerings\n$timestamp\n\n$body".toByteArray(Charsets.UTF_8)
        val signature = signPayload(keyPair, payload)

        val result = AppActorResponseSignatureVerifier.verify(
            headers = AppActorResponseSignatureHeaders(
                salt = salt,
                signature = Base64.getEncoder().encodeToString(signature),
                signatureTimestamp = timestamp,
            ),
            body = body,
            sentNonce = null,
            apiKey = "pk_WRONG",
            requestPath = "/v1/payment/offerings",
            eTag = "",
            v1PublicKey = publicKey,
            rootPublicKey = null,
            nowEpochSeconds = timestamp.toDouble(),
        )

        assertEquals(AppActorResponseSignatureVerifier.VerificationResult.SignatureInvalid, result)
    }

    @Test
    fun `salt based wrong path returns signature invalid`() {
        val keyPair = Ed25519Sign.KeyPair.newKeyPair()
        val publicKey = keyPair.publicKey
        val salt = Base64.getEncoder().encodeToString(ByteArray(16) { it.toByte() })
        val apiKey = "pk_test_123"
        val timestamp = "1710000000"
        val body = """{"data":{}}"""
        val payload = "$salt\n$apiKey\n/v1/payment/offerings\n$timestamp\n\n$body".toByteArray(Charsets.UTF_8)
        val signature = signPayload(keyPair, payload)

        val result = AppActorResponseSignatureVerifier.verify(
            headers = AppActorResponseSignatureHeaders(
                salt = salt,
                signature = Base64.getEncoder().encodeToString(signature),
                signatureTimestamp = timestamp,
            ),
            body = body,
            sentNonce = null,
            apiKey = apiKey,
            requestPath = "/v1/remote-config",
            eTag = "",
            v1PublicKey = publicKey,
            rootPublicKey = null,
            nowEpochSeconds = timestamp.toDouble(),
        )

        assertEquals(AppActorResponseSignatureVerifier.VerificationResult.SignatureInvalid, result)
    }

    @Test
    fun `salt based timestamp drift beyond 300s returns timestamp out of range`() {
        val keyPair = Ed25519Sign.KeyPair.newKeyPair()
        val publicKey = keyPair.publicKey
        val salt = Base64.getEncoder().encodeToString(ByteArray(16) { it.toByte() })
        val apiKey = "pk_test_123"
        val timestamp = "1710000000"
        val body = """{"data":{}}"""
        val payload = "$salt\n$apiKey\n/v1/payment/offerings\n$timestamp\n\n$body".toByteArray(Charsets.UTF_8)
        val signature = signPayload(keyPair, payload)

        val result = AppActorResponseSignatureVerifier.verify(
            headers = AppActorResponseSignatureHeaders(
                salt = salt,
                signature = Base64.getEncoder().encodeToString(signature),
                signatureTimestamp = timestamp,
            ),
            body = body,
            sentNonce = null,
            apiKey = apiKey,
            requestPath = "/v1/payment/offerings",
            eTag = "",
            v1PublicKey = publicKey,
            rootPublicKey = null,
            nowEpochSeconds = 1710000000.0 + 301.0,
        )

        assertEquals(AppActorResponseSignatureVerifier.VerificationResult.TimestampOutOfRange, result)
    }

    @Test
    fun `salt based tampered body returns signature invalid`() {
        val keyPair = Ed25519Sign.KeyPair.newKeyPair()
        val publicKey = keyPair.publicKey
        val salt = Base64.getEncoder().encodeToString(ByteArray(16) { it.toByte() })
        val apiKey = "pk_test_123"
        val path = "/v1/payment/offerings"
        val timestamp = "1710000000"
        val originalBody = """{"data":{"offerings":[]}}"""
        val payload = "$salt\n$apiKey\n$path\n$timestamp\n\n$originalBody".toByteArray(Charsets.UTF_8)
        val signature = signPayload(keyPair, payload)

        val result = AppActorResponseSignatureVerifier.verify(
            headers = AppActorResponseSignatureHeaders(
                salt = salt,
                signature = Base64.getEncoder().encodeToString(signature),
                signatureTimestamp = timestamp,
            ),
            body = """{"data":{"offerings":["TAMPERED"]}}""",
            sentNonce = null,
            apiKey = apiKey,
            requestPath = path,
            eTag = "",
            v1PublicKey = publicKey,
            rootPublicKey = null,
            nowEpochSeconds = timestamp.toDouble(),
        )

        assertEquals(AppActorResponseSignatureVerifier.VerificationResult.SignatureInvalid, result)
    }

    @Test
    fun `null headers with null sentNonce returns signing not supported`() {
        val result = AppActorResponseSignatureVerifier.verify(
            headers = null,
            body = """{"data":{}}""",
            sentNonce = null,
            apiKey = "pk_test_123",
            requestPath = "/v1/payment/offerings",
            eTag = "",
            v1PublicKey = ByteArray(32),
            rootPublicKey = null,
            nowEpochSeconds = 1710000000.0,
        )

        assertEquals(AppActorResponseSignatureVerifier.VerificationResult.SigningNotSupported, result)
    }

    @Test
    fun `nonce signature bound to the request verifies only for that request`() {
        val keyPair = Ed25519Sign.KeyPair.newKeyPair()
        val publicKey = keyPair.publicKey
        val nonce = "nonce_123"
        val timestamp = "1710000000"
        val body = """{"customer":{}}"""
        val binding = AppActorResponseSignatureVerifier.requestBinding(
            method = "GET",
            target = "/v1/customers/user_b",
            body = ByteArray(0),
        )
        // The backend's sha256 of no bytes.
        assertEquals(
            "GET\n/v1/customers/user_b\ne3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            binding,
        )
        val signature = signPayload(keyPair, "$nonce\n$timestamp\npk_test_123\n$binding\n$body".toByteArray(Charsets.UTF_8))

        fun verifyFor(target: String) = verifyBoundNonce(
            signature = signature,
            publicKey = publicKey,
            nonce = nonce,
            timestamp = timestamp,
            body = body,
            apiKey = "pk_test_123",
            target = target,
        )

        assertEquals(AppActorResponseSignatureVerifier.VerificationResult.Success, verifyFor("/v1/customers/user_b"))
        // User B's signed response relayed onto user A's request.
        assertEquals(AppActorResponseSignatureVerifier.VerificationResult.SignatureInvalid, verifyFor("/v1/customers/user_a"))
    }

    @Test
    fun `nonce signature verifies only for the api key the sdk sent`() {
        val keyPair = Ed25519Sign.KeyPair.newKeyPair()
        val publicKey = keyPair.publicKey
        val nonce = "nonce_123"
        val timestamp = "1710000000"
        val body = """{"customer":{"entitlements":{"premium":{}}}}"""
        val target = "/v1/customers/user_a"
        val binding = AppActorResponseSignatureVerifier.requestBinding("GET", target, ByteArray(0))

        fun verifySigned(payload: String) = verifyBoundNonce(
            signature = signPayload(keyPair, payload.toByteArray(Charsets.UTF_8)),
            publicKey = publicKey,
            nonce = nonce,
            timestamp = timestamp,
            body = body,
            apiKey = "pk_app",
            target = target,
        )

        assertEquals(
            AppActorResponseSignatureVerifier.VerificationResult.Success,
            verifySigned("$nonce\n$timestamp\npk_app\n$binding\n$body"),
        )
        // Another project's answer, signed for the key a proxy swapped in.
        assertEquals(
            AppActorResponseSignatureVerifier.VerificationResult.SignatureInvalid,
            verifySigned("$nonce\n$timestamp\npk_attacker\n$binding\n$body"),
        )
        // The payload without the key, which a proxy would get by stripping the header.
        assertEquals(
            AppActorResponseSignatureVerifier.VerificationResult.SignatureInvalid,
            verifySigned("$nonce\n$timestamp\n$binding\n$body"),
        )
    }

    @Test
    fun `nonce signature made the way the backend signs verifies`() {
        // Cross-runtime test vector covering nonce, timestamp, API key, and a non-ASCII body.
        val result = AppActorResponseSignatureVerifier.verify(
            headers = AppActorResponseSignatureHeaders(
                requestNonce = "nonce_kat_1",
                signature = "M4GP5m6QiBo1Pr+sjmYwErAHx1ZmOQ77oHH0ipzdard4gdzo55tSdAcd4QEyFXRqVeXHe6aEZeyznWscu2MMAg==",
                signatureTimestamp = "1710000000",
            ),
            body = """{"appUserId":"user_ü","entitlements":{}}""",
            sentNonce = "nonce_kat_1",
            apiKey = "pk_test_kat",
            requestPath = "/v1/payment/identify",
            eTag = "",
            v1PublicKey = Base64.getDecoder().decode("H2vrnxbDbsImzc6iX4UcT1fNL47AbfWp4QnNGf/9NoA="),
            rootPublicKey = null,
            nowEpochSeconds = 1710000000.0,
        )

        assertEquals(AppActorResponseSignatureVerifier.VerificationResult.Success, result)
    }

    // ── Helper ──

    private fun verifyBoundNonce(
        signature: ByteArray,
        publicKey: ByteArray,
        nonce: String,
        timestamp: String,
        body: String,
        apiKey: String,
        target: String,
    ) = AppActorResponseSignatureVerifier.verify(
        headers = AppActorResponseSignatureHeaders(
            requestNonce = nonce,
            signature = Base64.getEncoder().encodeToString(signature),
            signatureTimestamp = timestamp,
        ),
        body = body,
        sentNonce = nonce,
        apiKey = apiKey,
        requestPath = target,
        eTag = "",
        v1PublicKey = publicKey,
        rootPublicKey = null,
        nowEpochSeconds = timestamp.toDouble(),
        requestBinding = AppActorResponseSignatureVerifier.requestBinding("GET", target, ByteArray(0)),
    )

    private fun signPayload(keyPair: Ed25519Sign.KeyPair, payload: ByteArray): ByteArray {
        return Ed25519Sign(keyPair.privateKey).sign(payload)
    }
}
