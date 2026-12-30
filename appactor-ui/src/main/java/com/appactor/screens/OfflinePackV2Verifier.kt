package com.appactor.screens

import com.appactor.android.spi.AppActorScreensSpi
import com.appactor.android.spi.AppActorScreensVerificationResult
import com.appactor.android.spi.InternalAppActorScreensApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import java.time.Instant

internal enum class OfflinePackFailureReason {
    TOO_LARGE,
    INVALID_DOMAIN,
    INVALID_ENVELOPE,
    UNKNOWN_KEY,
    KEY_ID_MISMATCH,
    INVALID_SIGNATURE,
    INVALID_APP_ID,
    INVALID_ENVIRONMENT,
    REVISION_BLOCKED,
    EXPIRED,
    INCOMPATIBLE_SDK,
    UNSUPPORTED_CAPABILITY,
    LANGUAGE_NOT_FOUND,
    INVALID_PACK,
}

internal data class OfflinePackV2Payload(
    internal val appId: String,
    internal val environment: String,
    internal val screenRowId: String,
    internal val screenKey: String,
    internal val buildId: String,
    internal val revisionId: String,
    internal val revisionNumber: Int,
    internal val schemaVersion: String,
    internal val compilerVersion: String,
    internal val compilerDigest: String,
    internal val minSdkVersion: String,
    internal val capabilities: List<String>,
    internal val sourceLanguage: String,
    internal val languages: List<String>,
    internal val issuedAt: String,
    internal val refreshAfter: String,
    internal val expiresAt: String,
    internal val expiredBehavior: String,
)

internal sealed class OfflinePackVerificationResult {
    internal data class Valid(
        internal val payload: OfflinePackV2Payload,
        internal val keyId: String,
        internal val selectedLanguage: String,
        internal val direction: ScreenTextDirection,
        internal val jsonBytes: ByteArray,
        internal val totalBytes: Int,
        internal val needsRefresh: Boolean,
    ) : OfflinePackVerificationResult() {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Valid) return false
            return payload == other.payload &&
                keyId == other.keyId &&
                selectedLanguage == other.selectedLanguage &&
                direction == other.direction &&
                jsonBytes.contentEquals(other.jsonBytes) &&
                totalBytes == other.totalBytes &&
                needsRefresh == other.needsRefresh
        }

        override fun hashCode(): Int {
            var result = payload.hashCode()
            result = 31 * result + keyId.hashCode()
            result = 31 * result + selectedLanguage.hashCode()
            result = 31 * result + direction.hashCode()
            result = 31 * result + jsonBytes.contentHashCode()
            result = 31 * result + totalBytes
            result = 31 * result + needsRefresh.hashCode()
            return result
        }
    }

    internal data class Invalid(
        internal val reason: OfflinePackFailureReason,
        internal val message: String,
    ) : OfflinePackVerificationResult()
}

/**
 * Verifies embedded Ed25519 v2 offline fallback packs (`<= 100 KiB`) and envelope integrity.
 */
@OptIn(InternalAppActorScreensApi::class)
internal object OfflinePackV2Verifier {
    internal const val FORMAT_VERSION: Int = 2
    internal const val SIGNATURE_DOMAIN: String = "appactor-offline-pack-v2"
    internal const val EXPIRED_BEHAVIOR: String = "fallback_disabled"

    private val envelopeKeys = setOf("formatVersion", "signatureDomain", "payload", "signature")
    private val signatureKeys = setOf("version", "domain", "algorithm", "keyId", "value")
    private val payloadKeys = setOf(
        "appId", "environment", "screenRowId", "screenKey", "buildId", "revisionId",
        "revisionNumber", "schemaVersion", "compilerVersion", "compilerDigest",
        "minSdkVersion", "capabilities", "sourceLanguage", "languages",
        "issuedAt", "refreshAfter", "expiresAt", "expiredBehavior", "packs",
    )
    private val blobKeys = setOf("encoding", "jsonSha256", "gzipSha256", "jsonBytes", "gzipBytes", "dataBase64")
    private val uuidRegex = Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")

    internal fun verify(
        envelopeBytes: ByteArray,
        expectedAppId: String,
        expectedEnvironment: ScreenEnvironment,
        blockedRevisionIds: Set<String> = emptySet(),
        preferredLocales: List<String> = listOf(ScreenLocaleResolver.DEFAULT_LANGUAGE),
        currentSdkVersion: String = ScreenPackValidator.DEFAULT_SDK_VERSION,
        supportedCapabilities: Set<String> = ScreenPackValidator.DEFAULT_SUPPORTED_CAPABILITIES,
        keyring: Map<String, ByteArray> = AppActorScreensSpi.v1Keyring,
        nowEpochSeconds: Double = AppActorScreensSpi.calibratedNowSeconds(),
    ): OfflinePackVerificationResult {
        if (expectedEnvironment == ScreenEnvironment.PREVIEW) {
            return invalid(OfflinePackFailureReason.INVALID_ENVIRONMENT, "Offline packs are not valid for preview.")
        }
        if (envelopeBytes.size > ScreenPackValidator.OFFLINE_PACK_MAX_BYTES) {
            return invalid(
                OfflinePackFailureReason.TOO_LARGE,
                "Offline pack envelope is ${envelopeBytes.size} bytes (limit ${ScreenPackValidator.OFFLINE_PACK_MAX_BYTES}).",
            )
        }

        val root = runCatching {
            Json.parseToJsonElement(envelopeBytes.toString(Charsets.UTF_8)) as? JsonObject
        }.getOrNull() ?: return invalid(OfflinePackFailureReason.INVALID_ENVELOPE, "Envelope must be a JSON object.")

        val canonicalEnvelopeBytes = ScreenCrypto.canonicalJson(root).toByteArray(Charsets.UTF_8).size
        if (canonicalEnvelopeBytes > ScreenPackValidator.OFFLINE_PACK_MAX_BYTES) {
            return invalid(
                OfflinePackFailureReason.TOO_LARGE,
                "Canonical offline pack envelope exceeds ${ScreenPackValidator.OFFLINE_PACK_MAX_BYTES} bytes.",
            )
        }

        val rawDomain = root["signatureDomain"].asStrictString()
        val rawSigObj = root["signature"] as? JsonObject
        val rawSigDomain = rawSigObj?.get("domain").asStrictString()
        if (rawDomain != SIGNATURE_DOMAIN || rawSigDomain != SIGNATURE_DOMAIN) {
            return invalid(OfflinePackFailureReason.INVALID_DOMAIN, "Expected signature domain $SIGNATURE_DOMAIN.")
        }

        if (root.keys != envelopeKeys) {
            return invalid(OfflinePackFailureReason.INVALID_ENVELOPE, "Unexpected envelope fields.")
        }
        if (root["formatVersion"].asStrictInt() != FORMAT_VERSION) {
            return invalid(OfflinePackFailureReason.INVALID_ENVELOPE, "Expected formatVersion $FORMAT_VERSION.")
        }

        val signatureObj = rawSigObj ?: return invalid(OfflinePackFailureReason.INVALID_ENVELOPE, "Missing signature.")
        if (signatureObj.keys != signatureKeys) {
            return invalid(OfflinePackFailureReason.INVALID_ENVELOPE, "Unexpected signature fields.")
        }
        if (signatureObj["version"].asStrictInt() != FORMAT_VERSION ||
            signatureObj["algorithm"].asStrictString() != "ed25519"
        ) {
            return invalid(OfflinePackFailureReason.INVALID_ENVELOPE, "Invalid signature metadata.")
        }

        val keyId = signatureObj["keyId"].asStrictString()
        if (keyId == null || !ScreenCrypto.ed25519KeyIdRegex.matches(keyId)) {
            return invalid(OfflinePackFailureReason.INVALID_ENVELOPE, "Invalid Ed25519 keyId format.")
        }
        val sigValue = signatureObj["value"].asStrictString()
        val sigBytes = sigValue?.let(ScreenCrypto::decodeStrictBase64)
        if (sigBytes == null || sigBytes.size != 64) {
            return invalid(OfflinePackFailureReason.INVALID_SIGNATURE, "Invalid Base64 Ed25519 signature.")
        }

        val payloadObj = root["payload"] as? JsonObject
            ?: return invalid(OfflinePackFailureReason.INVALID_ENVELOPE, "Missing payload object.")
        if (payloadObj.keys != payloadKeys) {
            return invalid(OfflinePackFailureReason.INVALID_ENVELOPE, "Unexpected payload fields.")
        }

        val parsedPayload = parsePayload(payloadObj)
            ?: return invalid(OfflinePackFailureReason.INVALID_ENVELOPE, "Payload failed schema validation.")
        val (payload, packsObj, issuedSec, refreshSec, expiresSec) = parsedPayload

        val publicKey = keyring[keyId]
            ?: return invalid(OfflinePackFailureReason.UNKNOWN_KEY, "Unknown Ed25519 keyId \"$keyId\".")
        if (AppActorScreensSpi.computeEd25519KeyId(publicKey) != keyId) {
            return invalid(OfflinePackFailureReason.KEY_ID_MISMATCH, "Public key does not match keyId \"$keyId\".")
        }

        // Verify the signature over the canonicalized payload digest.
        val signedMessage = "$SIGNATURE_DOMAIN\n${ScreenCrypto.sha256Hex(ScreenCrypto.canonicalJson(payloadObj))}"
        val verification = AppActorScreensSpi.verifyEd25519Signature(
            signature = sigBytes,
            payload = signedMessage.toByteArray(Charsets.UTF_8),
            keyId = keyId,
            keyring = keyring,
        )
        if (verification != AppActorScreensVerificationResult.SUCCESS) {
            return invalid(OfflinePackFailureReason.INVALID_SIGNATURE, "Ed25519 signature verification failed.")
        }

        if (!payload.appId.equals(expectedAppId, ignoreCase = true)) {
            return invalid(OfflinePackFailureReason.INVALID_APP_ID, "Offline pack appId mismatch.")
        }
        if (payload.environment != expectedEnvironment.wireValue) {
            return invalid(OfflinePackFailureReason.INVALID_ENVIRONMENT, "Offline pack environment mismatch.")
        }
        if (blockedRevisionIds.any { it.equals(payload.revisionId, ignoreCase = true) }) {
            return invalid(OfflinePackFailureReason.REVISION_BLOCKED, "Revision \"${payload.revisionId}\" is blocked.")
        }
        // Strict half-open expiry: now < expiresAt.
        if (!nowEpochSeconds.isFinite() || nowEpochSeconds >= expiresSec) {
            return invalid(OfflinePackFailureReason.EXPIRED, "Offline pack expired at ${payload.expiresAt}.")
        }
        if (!ScreenPackValidator.isSdkVersionCompatible(payload.minSdkVersion, currentSdkVersion)) {
            return invalid(
                OfflinePackFailureReason.INCOMPATIBLE_SDK,
                "Incompatible minSdkVersion ${payload.minSdkVersion} for SDK $currentSdkVersion.",
            )
        }
        if (!ScreenPackValidator.areCapabilitiesSupported(payload.capabilities, supportedCapabilities)) {
            return invalid(
                OfflinePackFailureReason.UNSUPPORTED_CAPABILITY,
                "Offline pack requires unsupported capabilities.",
            )
        }

        val resolvedCandidate = ScreenLocaleResolver.resolve(preferredLocales, packsObj.keys)
        val selectedLanguage = when {
            resolvedCandidate.language in packsObj.keys -> resolvedCandidate.language
            ScreenLocaleResolver.DEFAULT_LANGUAGE in packsObj.keys -> ScreenLocaleResolver.DEFAULT_LANGUAGE
            // Only reached when a single-language offline pack explicitly omitted "en-US".
            else -> payload.sourceLanguage
        }
        val blobObj = packsObj[selectedLanguage] as? JsonObject
            ?: return invalid(
                OfflinePackFailureReason.LANGUAGE_NOT_FOUND,
                "Language \"$selectedLanguage\" not embedded in offline pack.",
            )
        val selectedDirection = ScreenLocaleResolver.directionOf(selectedLanguage) ?: ScreenTextDirection.LTR

        val jsonBytes = verifyAndExtractBlob(blobObj)
            ?: return invalid(
                OfflinePackFailureReason.INVALID_PACK,
                "Embedded pack for \"$selectedLanguage\" failed integrity checks.",
            )

        return OfflinePackVerificationResult.Valid(
            payload = payload,
            keyId = keyId,
            selectedLanguage = selectedLanguage,
            direction = selectedDirection,
            jsonBytes = jsonBytes,
            totalBytes = envelopeBytes.size,
            needsRefresh = nowEpochSeconds >= refreshSec,
        )
    }

    private data class ParsedPayload(
        val payload: OfflinePackV2Payload,
        val packsObj: JsonObject,
        val issuedEpochSeconds: Double,
        val refreshEpochSeconds: Double,
        val expiresEpochSeconds: Double,
    )

    private fun parsePayload(obj: JsonObject): ParsedPayload? {
        val appId = obj["appId"].asStrictUuid() ?: return null
        val environment = obj["environment"].asStrictString()
            ?.takeIf { it == "production" || it == "sandbox" } ?: return null
        val screenRowId = obj["screenRowId"].asStrictUuid() ?: return null
        val screenKey = obj["screenKey"].asStrictNonBlankString() ?: return null
        val buildId = obj["buildId"].asStrictUuid() ?: return null
        val revisionId = obj["revisionId"].asStrictUuid() ?: return null
        val revisionNumber = obj["revisionNumber"].asStrictInt()?.takeIf { it > 0 } ?: return null
        val schemaVersion = obj["schemaVersion"].asStrictNonBlankString() ?: return null
        val compilerVersion = obj["compilerVersion"].asStrictNonBlankString() ?: return null
        val compilerDigest = obj["compilerDigest"].asStrictSha256() ?: return null
        val minSdkVersion = obj["minSdkVersion"].asStrictNonBlankString() ?: return null
        val capabilities = obj["capabilities"].asStrictStringList() ?: return null
        val sourceLanguage = obj["sourceLanguage"].asStrictNonBlankString(maxLen = 32) ?: return null
        val languages = obj["languages"].asStrictStringList()?.takeIf {
            it.isNotEmpty() && it.all { lang -> lang.isNotEmpty() && lang.length <= 32 }
        } ?: return null
        val issuedAt = obj["issuedAt"].asStrictNonBlankString() ?: return null
        val refreshAfter = obj["refreshAfter"].asStrictNonBlankString() ?: return null
        val expiresAt = obj["expiresAt"].asStrictNonBlankString() ?: return null
        val expiredBehavior = obj["expiredBehavior"].asStrictString()
            ?.takeIf { it == EXPIRED_BEHAVIOR } ?: return null
        val packsObj = obj["packs"] as? JsonObject ?: return null

        val issuedSec = parseIsoEpochSeconds(issuedAt) ?: return null
        val refreshSec = parseIsoEpochSeconds(refreshAfter) ?: return null
        val expiresSec = parseIsoEpochSeconds(expiresAt) ?: return null
        if (!(issuedSec < refreshSec && refreshSec <= expiresSec)) return null

        val sortedLanguages = languages.distinct().sortedWith { a, b -> a.compareTo(b) }
        val sortedPackKeys = packsObj.keys.sortedWith { a, b -> a.compareTo(b) }
        if (sortedLanguages.size != languages.size || sortedLanguages != sortedPackKeys) return null

        return ParsedPayload(
            payload = OfflinePackV2Payload(
                appId = appId,
                environment = environment,
                screenRowId = screenRowId,
                screenKey = screenKey,
                buildId = buildId,
                revisionId = revisionId,
                revisionNumber = revisionNumber,
                schemaVersion = schemaVersion,
                compilerVersion = compilerVersion,
                compilerDigest = compilerDigest,
                minSdkVersion = minSdkVersion,
                capabilities = capabilities,
                sourceLanguage = sourceLanguage,
                languages = languages,
                issuedAt = issuedAt,
                refreshAfter = refreshAfter,
                expiresAt = expiresAt,
                expiredBehavior = expiredBehavior,
            ),
            packsObj = packsObj,
            issuedEpochSeconds = issuedSec,
            refreshEpochSeconds = refreshSec,
            expiresEpochSeconds = expiresSec,
        )
    }

    private fun verifyAndExtractBlob(blob: JsonObject): ByteArray? {
        if (blob.keys != blobKeys) return null
        if (blob["encoding"].asStrictString() != "gzip+base64") return null
        val jsonSha256 = blob["jsonSha256"].asStrictSha256() ?: return null
        val gzipSha256 = blob["gzipSha256"].asStrictSha256() ?: return null
        val jsonBytesExpected = blob["jsonBytes"].asStrictInt()
            ?.takeIf { it in 1..ScreenPackValidator.MAX_JSON_BYTES } ?: return null
        val gzipBytesExpected = blob["gzipBytes"].asStrictInt()
            ?.takeIf { it in 1..ScreenPackValidator.OFFLINE_PACK_MAX_BYTES } ?: return null
        val dataBase64 = blob["dataBase64"].asStrictNonBlankString() ?: return null

        val gzipBytes = ScreenCrypto.decodeStrictBase64(dataBase64) ?: return null
        if (gzipBytes.size != gzipBytesExpected) return null
        if (ScreenCrypto.sha256Hex(gzipBytes) != gzipSha256) return null

        val decompressed = ScreenCrypto.gunzipBounded(gzipBytes, ScreenPackValidator.MAX_JSON_BYTES) ?: return null
        if (decompressed.size != jsonBytesExpected) return null
        if (ScreenCrypto.sha256Hex(decompressed) != jsonSha256) return null
        return decompressed
    }

    private fun parseIsoEpochSeconds(raw: String): Double? =
        runCatching {
            val instant = Instant.parse(raw)
            instant.epochSecond.toDouble() + instant.nano / 1_000_000_000.0
        }.getOrNull()

    private fun JsonElement?.asStrictString(): String? {
        val primitive = this as? JsonPrimitive ?: return null
        return if (primitive.isString) primitive.content else null
    }

    private fun JsonElement?.asStrictNonBlankString(maxLen: Int = Int.MAX_VALUE): String? =
        asStrictString()?.takeIf { it.isNotEmpty() && it.length <= maxLen }

    private fun JsonElement?.asStrictUuid(): String? =
        asStrictString()?.takeIf { uuidRegex.matches(it) }

    private fun JsonElement?.asStrictSha256(): String? =
        asStrictString()?.takeIf { ScreenCrypto.sha256HexRegex.matches(it) }

    private fun JsonElement?.asStrictInt(): Int? {
        val primitive = this as? JsonPrimitive ?: return null
        if (primitive.isString || primitive.booleanOrNull != null) return null
        val longVal = primitive.longOrNull ?: return null
        if (primitive.content.contains('.') || primitive.content.contains('e', ignoreCase = true)) return null
        return if (longVal in Int.MIN_VALUE..Int.MAX_VALUE) longVal.toInt() else null
    }

    private fun JsonElement?.asStrictStringList(): List<String>? {
        val array = this as? JsonArray ?: return null
        val result = ArrayList<String>(array.size)
        for (item in array) {
            result.add(item.asStrictString() ?: return null)
        }
        return result
    }

    private fun invalid(reason: OfflinePackFailureReason, message: String): OfflinePackVerificationResult.Invalid =
        OfflinePackVerificationResult.Invalid(reason, message)
}
