package com.appactor.screens

import com.appactor.android.spi.AppActorScreensSigningPolicy
import com.appactor.android.spi.AppActorScreensSpi
import com.appactor.android.spi.AppActorScreensVerificationResult
import com.appactor.android.spi.InternalAppActorScreensApi
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/**
 * Resolves time-limited QR preview tokens via `GET /v1/screens/preview` and stores packs strictly
 * inside the isolated `preview` CAS namespace without mutating production or sandbox state.
 */
@OptIn(InternalAppActorScreensApi::class)
internal class ScreenPreviewResolver(
    private val baseUrl: String,
    private val apiKey: String,
    private val expectedAppId: String?,
    baseClient: OkHttpClient,
    private val previewCasStore: ScreenCasStore,
    private val packDownloader: ScreenPackDownloader,
    private val keyring: Map<String, ByteArray>,
    private val currentSdkVersion: String,
    private val supportedCapabilities: Set<String>,
    private val allowInsecureLocalhost: Boolean,
    private val verifyResponseSignatures: Boolean,
    private val operationEpochProvider: () -> Long,
    private val nowEpochSecondsProvider: () -> Double,
) {
    private companion object {
        const val PREVIEW_PATH = "/v1/screens/preview"
        const val MAX_TOKEN_LENGTH = 4_096
        const val MAX_TIMESTAMP_DRIFT_SECONDS = 300.0
        const val MAX_RESPONSE_BYTES = 256 * 1024
        val emptyBodySha256 = ScreenCrypto.sha256Hex(ByteArray(0))
    }

    private val normalizedExpectedAppId: String? = expectedAppId?.trim()?.takeIf { it.isNotEmpty() }

    private val client: OkHttpClient = baseClient.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    suspend fun resolve(token: String): ScreenOperationResult<VerifiedPreviewPack> {
        val trimmedToken = token.trim()
        if (trimmedToken.isEmpty() || trimmedToken.length > MAX_TOKEN_LENGTH) {
            return ScreenOperationResult.Failure(ScreenError.Failed("Invalid preview token length"))
        }

        val baseHttpUrl = baseUrl.toHttpUrlOrNull()
            ?: return ScreenOperationResult.Failure(ScreenError.Failed("Invalid API base URL"))
        val requestUrl = baseHttpUrl.newBuilder()
            .encodedPath(PREVIEW_PATH)
            .addQueryParameter("token", trimmedToken)
            .build()

        val startEpoch = operationEpochProvider()
        val signingPolicy = AppActorScreensSpi.signingPolicyForPath(PREVIEW_PATH)
        val nonce = if (signingPolicy == AppActorScreensSigningPolicy.NONCE_REQUIRED) {
            UUID.randomUUID().toString()
        } else {
            null
        }

        val requestBuilder = Request.Builder()
            .url(requestUrl)
            .get()
            .header("Accept", "application/json")
            .header("X-API-Key", apiKey)

        if (nonce != null) {
            requestBuilder
                .header("X-AppActor-Nonce", nonce)
                .header("X-AppActor-Signature-Binding", "request")
                .header("X-AppActor-Signature-Api-Key", "include")
                .header("X-AppActor-Signature-Status", "include")
        }
        val request = requestBuilder.build()

        val rawResponse = withContext(Dispatchers.IO) {
            coroutineScope {
                val call = client.newCall(request)
                val finished = AtomicBoolean(false)
                val canceller = launch(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        awaitCancellation()
                    } finally {
                        if (!finished.get()) call.cancel()
                    }
                }
                try {
                    call.execute().use { response ->
                        val bodyBytes = response.body?.byteStream()?.use { stream ->
                            ScreenCrypto.readBounded(stream, MAX_RESPONSE_BYTES)
                        } ?: return@coroutineScope ScreenOperationResult.Failure(
                            ScreenError.Failed("Preview response exceeded byte limit or was empty"),
                        )
                        val bodyString = bodyBytes.toString(Charsets.UTF_8)
                        if (verifyResponseSignatures && nonce != null && response.code in 200..299) {
                            val sigError = verifyNonceSignature(
                                statusCode = response.code,
                                request = request,
                                sentNonce = nonce,
                                echoedNonce = response.header("X-AppActor-Request-Nonce"),
                                signatureBase64 = response.header("X-AppActor-Signature"),
                                timestampHeader = response.header("X-AppActor-Signature-Timestamp"),
                                keyIdHeader = response.header("X-AppActor-Key-Id"),
                                rawBody = bodyString,
                            )
                            if (sigError != null) {
                                return@coroutineScope ScreenOperationResult.Failure(sigError)
                            }
                        }
                        if (response.code != 200) {
                            return@coroutineScope ScreenOperationResult.Failure(
                                ScreenError.Failed("Preview resolve failed with HTTP ${response.code}"),
                            )
                        }
                        ScreenOperationResult.Success(bodyString)
                    }
                } catch (io: IOException) {
                    ScreenOperationResult.Failure(ScreenError.Failed("Preview resolve IO error: ${io.message}"))
                } finally {
                    finished.set(true)
                    canceller.cancel()
                }
            }
        }

        val bodyJson = when (rawResponse) {
            is ScreenOperationResult.Success -> rawResponse.value
            is ScreenOperationResult.Failure -> return rawResponse
        }

        val preview = runCatching {
            ScreenJson.instance.decodeFromString<ScreenPreviewResolveEnvelope>(bodyJson).data
        }.getOrElse {
            return ScreenOperationResult.Failure(ScreenError.Failed("Invalid preview resolve payload"))
        }

        if (preview.schemaVersion != 1 ||
            !preview.preview ||
            !preview.telemetryDisabled ||
            !preview.experimentAssignmentDisabled
        ) {
            return ScreenOperationResult.Failure(ScreenError.Failed("Preview response safety flags invalid"))
        }
        if (preview.environment != "production" && preview.environment != "sandbox") {
            return ScreenOperationResult.Failure(ScreenError.Failed("Preview response environment invalid"))
        }
        if (normalizedExpectedAppId != null && !preview.appId.equals(normalizedExpectedAppId, ignoreCase = true)) {
            return ScreenOperationResult.Failure(ScreenError.Failed("Preview response appId mismatch"))
        }
        val expiresSec = runCatching {
            val instant = Instant.parse(preview.expiresAt)
            instant.epochSecond.toDouble() + instant.nano / 1_000_000_000.0
        }.getOrNull() ?: return ScreenOperationResult.Failure(ScreenError.Failed("Preview expiresAt invalid"))
        if (nowEpochSecondsProvider() >= expiresSec) {
            return ScreenOperationResult.Failure(ScreenError.Failed("Preview response expired"))
        }

        val packBaseUrl = preview.packBaseUrl
            ?: return ScreenOperationResult.Failure(ScreenError.Failed("Preview packBaseUrl missing"))
        if (ScreenPackValidator.validatePackBaseUrl(packBaseUrl, allowInsecureLocalhost) == null) {
            return ScreenOperationResult.Failure(ScreenError.Failed("Preview packBaseUrl invalid"))
        }

        ScreenPackValidator.validateCompatibility(
            minSdkVersion = preview.entry.minSdkVersion,
            capabilities = preview.entry.capabilities,
            currentSdkVersion = currentSdkVersion,
            supportedCapabilities = supportedCapabilities,
        )?.let { return ScreenOperationResult.Failure(it) }

        val artifact = preview.entry.artifacts[preview.language]
            ?: return ScreenOperationResult.Failure(ScreenError.Failed("Preview language artifact missing"))

        val downloaded = when (val result = packDownloader.download(packBaseUrl, artifact)) {
            is ScreenOperationResult.Success -> result.value
            is ScreenOperationResult.Failure -> return result
        }

        if (operationEpochProvider() != startEpoch) {
            return ScreenOperationResult.Failure(ScreenError.Skipped("epoch_changed"))
        }

        withContext(Dispatchers.IO) {
            // The cache lock can be held across a reset.
            previewCasStore.put(artifact.jsonSha256, downloaded) { operationEpochProvider() == startEpoch }
        }
        if (operationEpochProvider() != startEpoch) {
            return ScreenOperationResult.Failure(ScreenError.Skipped("epoch_changed"))
        }

        val direction = ScreenLocaleResolver.directionOf(preview.language) ?: ScreenTextDirection.LTR
        return ScreenOperationResult.Success(
            VerifiedPreviewPack(
                response = preview,
                direction = direction,
                jsonBytes = downloaded,
            ),
        )
    }

    private fun verifyNonceSignature(
        statusCode: Int,
        request: Request,
        sentNonce: String,
        echoedNonce: String?,
        signatureBase64: String?,
        timestampHeader: String?,
        keyIdHeader: String?,
        rawBody: String,
    ): ScreenError.Failed? {
        if (echoedNonce == null || echoedNonce != sentNonce) {
            return ScreenError.Failed("Preview signature nonce mismatch")
        }
        val sigBytes = signatureBase64?.let(ScreenCrypto::decodeStrictBase64)
            ?: return ScreenError.Failed("Preview signature missing or invalid")
        val timestamp = timestampHeader?.toDoubleOrNull()?.takeIf { it.isFinite() }
            ?: return ScreenError.Failed("Preview signature timestamp missing")
        if (abs(nowEpochSecondsProvider() - timestamp) > MAX_TIMESTAMP_DRIFT_SECONDS) {
            return ScreenError.Failed("Preview signature timestamp out of range")
        }

        val pathAndQuery = request.url.encodedQuery?.takeIf { it.isNotEmpty() }
            ?.let { "${request.url.encodedPath}?$it" }
            ?: request.url.encodedPath
        val payload = "$sentNonce\n$timestampHeader\n$statusCode\n$apiKey\nGET\n$pathAndQuery\n$emptyBodySha256\n$rawBody"
        val result = AppActorScreensSpi.verifyEd25519Signature(
            signature = sigBytes,
            payload = payload.toByteArray(Charsets.UTF_8),
            keyId = keyIdHeader,
            keyring = keyring,
        )
        return if (result == AppActorScreensVerificationResult.SUCCESS) {
            null
        } else {
            ScreenError.Failed("Preview signature verification failed: $result")
        }
    }
}
