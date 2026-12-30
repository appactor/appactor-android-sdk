package com.appactor.screens

import com.appactor.android.spi.AppActorScreensSpi
import com.appactor.android.spi.InternalAppActorScreensApi
import com.google.crypto.tink.subtle.Ed25519Sign
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.zip.GZIPOutputStream

@OptIn(InternalAppActorScreensApi::class)
internal object ScreenTestFixtures {
    const val API_KEY = "pk_test_android_screens_0609"
    const val APP_ID = "00000000-0000-7000-8000-000000000003"
    const val SCREEN_ROW_ID = "00000000-0000-7000-8000-000000000004"
    const val BUILD_ID = "00000000-0000-7000-8000-000000000005"
    const val REVISION_ID = "00000000-0000-7000-8000-000000000006"
    const val CDN_NAMESPACE = "0123456789abcdef0123456789abcdef"

    val pkHash: String = ScreenCrypto.sha256Hex(API_KEY)

    class TestSigner {
        private val keyPair = Ed25519Sign.KeyPair.newKeyPair()
        private val signer = Ed25519Sign(keyPair.privateKey)
        val publicKey: ByteArray = keyPair.publicKey
        val keyId: String = AppActorScreensSpi.computeEd25519KeyId(publicKey)
        val keyring: Map<String, ByteArray> = mapOf(keyId to publicKey)

        fun signBase64(payload: String): String =
            Base64.getEncoder().encodeToString(signer.sign(payload.toByteArray(Charsets.UTF_8)))

        fun catalogHeaders(
            targetPath: String,
            bodyJson: String,
            signedAt: Long = System.currentTimeMillis() / 1000L,
            expiresAt: Long = signedAt + 600L,
            apiKey: String = API_KEY,
            keyIdHeader: String? = keyId,
            bodyShaOverride: String? = null,
        ): Map<String, String> {
            val hash = bodyShaOverride ?: ScreenCrypto.sha256Hex(bodyJson)
            val etag = "W/\"$hash\""
            val payload = listOf("catalog-v1", ScreenCrypto.sha256Hex(apiKey), targetPath, etag, signedAt, expiresAt, hash)
                .joinToString("\n")
            val map = linkedMapOf(
                "ETag" to etag,
                "X-AppActor-Body-SHA256" to hash,
                "X-AppActor-Signature-Mode" to "catalog-v1",
                "X-AppActor-Signature-Timestamp" to signedAt.toString(),
                "X-AppActor-Signature-Expires" to expiresAt.toString(),
                "X-AppActor-Signature" to signBase64(payload),
            )
            if (keyIdHeader != null) map["X-AppActor-Key-Id"] = keyIdHeader
            return map
        }

        fun previewHeaders(
            sentNonce: String,
            pathAndQuery: String,
            rawBody: String,
            statusCode: Int = 200,
            apiKey: String = API_KEY,
            timestamp: Long = System.currentTimeMillis() / 1000L,
        ): Map<String, String> {
            val emptySha = ScreenCrypto.sha256Hex(ByteArray(0))
            val payload = "$sentNonce\n$timestamp\n$statusCode\n$apiKey\nGET\n$pathAndQuery\n$emptySha\n$rawBody"
            return linkedMapOf(
                "X-AppActor-Request-Nonce" to sentNonce,
                "X-AppActor-Signature-Timestamp" to timestamp.toString(),
                "X-AppActor-Signature" to signBase64(payload),
                "X-AppActor-Key-Id" to keyId,
            )
        }

        fun offlinePackV2Envelope(
            appId: String = APP_ID,
            environment: String = "production",
            revisionId: String = REVISION_ID,
            languages: Map<String, ByteArray> = mapOf("en-US" to """{"screen":"ok"}""".toByteArray(Charsets.UTF_8)),
            issuedAt: String = "2026-12-01T00:00:00.000Z",
            refreshAfter: String = "2026-12-15T00:00:00.000Z",
            expiresAt: String = "2027-01-01T00:00:00.000Z",
            domainOverride: String = OfflinePackV2Verifier.SIGNATURE_DOMAIN,
            keyIdOverride: String = keyId,
            minSdkVersion: String = "0.0.1",
            capabilities: List<String> = listOf("motion@1"),
            tamperPayloadAfterSign: Boolean = false,
            padFieldBytes: Int = 0,
        ): ByteArray {
            val packsEntries = languages.entries.sortedBy { it.key }.joinToString(",") { (lang, jsonBytes) ->
                val gz = gzip(jsonBytes)
                val b64 = Base64.getEncoder().encodeToString(gz)
                """"$lang":{"encoding":"gzip+base64","jsonSha256":"${ScreenCrypto.sha256Hex(jsonBytes)}","gzipSha256":"${ScreenCrypto.sha256Hex(gz)}","jsonBytes":${jsonBytes.size},"gzipBytes":${gz.size},"dataBase64":"$b64"}"""
            }
            val capsJson = capabilities.joinToString(",") { "\"$it\"" }
            val langsJson = languages.keys.sorted().joinToString(",") { "\"$it\"" }
            val screenKey = if (padFieldBytes > 0) "a".repeat(padFieldBytes) else "paywall_main"
            val rawPayload = """
                {
                  "appId": "$appId",
                  "environment": "$environment",
                  "screenRowId": "$SCREEN_ROW_ID",
                  "screenKey": "$screenKey",
                  "buildId": "$BUILD_ID",
                  "revisionId": "$revisionId",
                  "revisionNumber": 3,
                  "schemaVersion": "1",
                  "compilerVersion": "1.3.0",
                  "compilerDigest": "${"c".repeat(64)}",
                  "minSdkVersion": "$minSdkVersion",
                  "capabilities": [$capsJson],
                  "sourceLanguage": "${languages.keys.first()}",
                  "languages": [$langsJson],
                  "issuedAt": "$issuedAt",
                  "refreshAfter": "$refreshAfter",
                  "expiresAt": "$expiresAt",
                  "expiredBehavior": "fallback_disabled",
                  "packs": {$packsEntries}
                }
            """.trimIndent()
            val payloadElement = Json.parseToJsonElement(rawPayload) as JsonObject
            val canonicalPayload = ScreenCrypto.canonicalJson(payloadElement)
            val signedMessage = "${OfflinePackV2Verifier.SIGNATURE_DOMAIN}\n${ScreenCrypto.sha256Hex(canonicalPayload)}"
            val sigB64 = signBase64(signedMessage)
            val finalPayload = if (tamperPayloadAfterSign) {
                canonicalPayload.replace(""""revisionNumber":3""", """"revisionNumber":4""")
            } else {
                rawPayload
            }
            return """
                {
                  "formatVersion": 2,
                  "signatureDomain": "$domainOverride",
                  "payload": $finalPayload,
                  "signature": {
                    "version": 2,
                    "domain": "$domainOverride",
                    "algorithm": "ed25519",
                    "keyId": "$keyIdOverride",
                    "value": "$sigB64"
                  }
                }
            """.trimIndent().toByteArray(Charsets.UTF_8)
        }
    }

    fun gzip(bytes: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { it.write(bytes) }
        return out.toByteArray()
    }

    fun buildArtifact(language: String, jsonBytes: ByteArray): Pair<ScreenBuildArtifact, ByteArray> {
        val gz = gzip(jsonBytes)
        val gzSha = ScreenCrypto.sha256Hex(gz)
        val jsonSha = ScreenCrypto.sha256Hex(jsonBytes)
        val artifact = ScreenBuildArtifact(
            language = language,
            r2Key = "packs/v1/$CDN_NAMESPACE/$gzSha.json.gz",
            jsonSha256 = jsonSha,
            gzipSha256 = gzSha,
            jsonBytes = jsonBytes.size,
            gzipBytes = gz.size,
            verifiedAt = "2026-12-26T10:00:00.000Z",
        )
        return artifact to gz
    }

    fun manifestEnvelopeJson(
        environment: String = "production",
        generation: Int = 1,
        packBaseUrl: String? = "https://cdn.example.com",
        blockedRevisionIds: List<String> = emptyList(),
        entriesJson: String = "{}",
        placementsJson: String = "[]",
        experimentRevisionsJson: String = "{}",
    ): String {
        val baseUrlJson = packBaseUrl?.let { "\"$it\"" } ?: "null"
        val blockedJson = blockedRevisionIds.joinToString(",") { "\"$it\"" }
        return """{"data":{"schemaVersion":1,"environment":"$environment","generation":$generation,"packBaseUrl":$baseUrlJson,"blockedRevisionIds":[$blockedJson],"entries":$entriesJson,"experimentRevisions":$experimentRevisionsJson,"placements":$placementsJson},"requestId":"req_123"}"""
    }

    fun entryJson(
        artifact: ScreenBuildArtifact,
        revisionId: String = REVISION_ID,
        minSdkVersion: String = "0.0.1",
        capabilities: List<String> = listOf("motion@1"),
    ): String = entryJson(
        artifacts = listOf(artifact),
        revisionId = revisionId,
        minSdkVersion = minSdkVersion,
        capabilities = capabilities,
    )

    fun entryJson(
        artifacts: List<ScreenBuildArtifact>,
        revisionId: String = REVISION_ID,
        minSdkVersion: String = "0.0.1",
        capabilities: List<String> = listOf("motion@1"),
    ): String {
        val capsJson = capabilities.joinToString(",") { "\"$it\"" }
        val langsJson = artifacts.joinToString(",") { "\"${it.language}\"" }
        val artifactsJson = artifacts.joinToString(",") { artifact ->
            """"${artifact.language}":{
                "language":"${artifact.language}",
                "r2Key":"${artifact.r2Key}",
                "jsonSha256":"${artifact.jsonSha256}",
                "gzipSha256":"${artifact.gzipSha256}",
                "jsonBytes":${artifact.jsonBytes},
                "gzipBytes":${artifact.gzipBytes},
                "verifiedAt":"${artifact.verifiedAt}"
              }"""
        }
        return """{
            "screenRowId":"$SCREEN_ROW_ID",
            "buildId":"$BUILD_ID",
            "revisionId":"$revisionId",
            "revisionNumber":1,
            "schemaVersion":"1",
            "compilerVersion":"1.3.0",
            "compilerDigest":"${"c".repeat(64)}",
            "minSdkVersion":"$minSdkVersion",
            "capabilities":[$capsJson],
            "sourceLanguage":"${artifacts.first().language}",
            "languages":[$langsJson],
            "cdnNamespace":"$CDN_NAMESPACE",
            "artifacts":{$artifactsJson},
            "assetIds":[],
            "screenRefs":[],
            "publishContentHash":"${"d".repeat(64)}"
        }""".trimIndent().replace("\n", "")
    }
}
