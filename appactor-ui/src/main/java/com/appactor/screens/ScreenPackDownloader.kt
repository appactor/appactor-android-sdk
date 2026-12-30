package com.appactor.screens

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Downloads immutable screen pack JSON artifacts with explicit raw gzip handling
 * (OkHttp transparent decompression disabled via explicit `Accept-Encoding: gzip`).
 */
internal class ScreenPackDownloader(
    baseClient: OkHttpClient,
    private val allowInsecureLocalhost: Boolean = false,
) {
    private val client: OkHttpClient = baseClient.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    suspend fun download(
        packBaseUrl: String,
        artifact: ScreenBuildArtifact,
    ): ScreenOperationResult<ByteArray> {
        val url = ScreenPackValidator.buildPackUrl(packBaseUrl, artifact.r2Key, allowInsecureLocalhost)
            ?: return ScreenOperationResult.Failure(ScreenError.Failed("Invalid screen pack manifest"))

        if (!ScreenCrypto.sha256HexRegex.matches(artifact.gzipSha256) ||
            !ScreenCrypto.sha256HexRegex.matches(artifact.jsonSha256)
        ) {
            return ScreenOperationResult.Failure(ScreenError.Failed("Invalid artifact SHA-256 metadata"))
        }
        if (artifact.gzipBytes <= 0 || artifact.gzipBytes > ScreenPackValidator.MAX_GZIP_BYTES) {
            return ScreenOperationResult.Failure(ScreenError.Failed("Invalid artifact gzipBytes metadata"))
        }
        if (artifact.jsonBytes <= 0 || artifact.jsonBytes > ScreenPackValidator.MAX_JSON_BYTES) {
            return ScreenOperationResult.Failure(ScreenError.Failed("Invalid artifact jsonBytes metadata"))
        }

        // Explicit Accept-Encoding: gzip disables OkHttp transparent decompression so raw wire bytes arrive intact.
        val request = Request.Builder()
            .url(url)
            .get()
            .header("Accept-Encoding", "gzip")
            .header("Accept", "application/json")
            .build()

        return withContext(Dispatchers.IO) {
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
                        if (response.code != 200) {
                            return@coroutineScope ScreenOperationResult.Failure(
                                ScreenError.Failed("Pack download failed with HTTP ${response.code}"),
                            )
                        }
                        val body = response.body
                            ?: return@coroutineScope ScreenOperationResult.Failure(
                                ScreenError.Failed("Pack download response body was empty"),
                            )
                        val rawBytes = body.byteStream().use { stream ->
                            ScreenCrypto.readBounded(stream, ScreenPackValidator.MAX_JSON_BYTES)
                        } ?: return@coroutineScope ScreenOperationResult.Failure(
                            ScreenError.Failed("Pack download exceeded ${ScreenPackValidator.MAX_JSON_BYTES} bytes"),
                        )
                        verifyWireBytes(rawBytes, artifact)
                    }
                } catch (io: IOException) {
                    ScreenOperationResult.Failure(ScreenError.Failed("Pack download IO error: ${io.message}"))
                } finally {
                    finished.set(true)
                    canceller.cancel()
                }
            }
        }
    }

    internal fun verifyWireBytes(
        rawBytes: ByteArray,
        artifact: ScreenBuildArtifact,
    ): ScreenOperationResult<ByteArray> {
        val jsonBytes = if (ScreenCrypto.isGzipMagic(rawBytes)) {
            if (rawBytes.size > ScreenPackValidator.MAX_GZIP_BYTES) {
                return ScreenOperationResult.Failure(ScreenError.Failed("Gzip pack exceeds 256 KiB limit"))
            }
            if (rawBytes.size != artifact.gzipBytes) {
                return ScreenOperationResult.Failure(ScreenError.Failed("Gzip pack byte length mismatch"))
            }
            if (ScreenCrypto.sha256Hex(rawBytes) != artifact.gzipSha256) {
                return ScreenOperationResult.Failure(ScreenError.Failed("Gzip pack SHA-256 mismatch"))
            }
            ScreenCrypto.gunzipBounded(rawBytes, ScreenPackValidator.MAX_JSON_BYTES)
                ?: return ScreenOperationResult.Failure(
                    ScreenError.Failed("Gzip pack decompression failed or exceeded 512 KiB"),
                )
        } else {
            if (rawBytes.size > ScreenPackValidator.MAX_JSON_BYTES) {
                return ScreenOperationResult.Failure(ScreenError.Failed("JSON pack exceeds 512 KiB limit"))
            }
            rawBytes
        }

        if (jsonBytes.size != artifact.jsonBytes) {
            return ScreenOperationResult.Failure(ScreenError.Failed("JSON pack byte length mismatch"))
        }
        if (ScreenCrypto.sha256Hex(jsonBytes) != artifact.jsonSha256) {
            return ScreenOperationResult.Failure(ScreenError.Failed("JSON pack SHA-256 mismatch"))
        }
        return ScreenOperationResult.Success(jsonBytes)
    }
}
