package com.appactor.android.backend.client

import com.appactor.android.backend.auth.AppActorAuthHeaderProvider
import com.appactor.android.backend.auth.AppActorEndpointSigningPolicy
import java.net.URLEncoder
import java.util.Locale
import com.appactor.android.backend.dto.AppActorAttributesPatchRequestDTO
import com.appactor.android.backend.dto.AppActorBackendErrorDTO
import com.appactor.android.backend.dto.AppActorBackendErrorEnvelopeDTO
import com.appactor.android.backend.dto.AppActorCustomerEnvelopeDTO
import com.appactor.android.backend.dto.AppActorGoogleReceiptRequestDTO
import com.appactor.android.backend.dto.AppActorGoogleReceiptResponseDTO
import com.appactor.android.backend.dto.AppActorGoogleRestoreRequestDTO
import com.appactor.android.backend.dto.AppActorGoogleRestoreResponseDTO
import com.appactor.android.backend.dto.AppActorGoogleSyncRequestDTO
import com.appactor.android.backend.dto.AppActorGoogleSyncResponseDTO
import com.appactor.android.backend.dto.APPACTOR_INSTALL_PROOF_HEADER
import com.appactor.android.backend.dto.AppActorIntegrationContextRequestDTO
import com.appactor.android.backend.dto.AppActorIntegrationContextResponseEnvelopeDTO
import com.appactor.android.backend.dto.AppActorIntegrationContextStateEnvelopeDTO
import com.appactor.android.backend.dto.AppActorIntegrationSessionEnvelopeDTO
import com.appactor.android.backend.dto.AppActorIntegrationSessionRequestDTO
import com.appactor.android.backend.dto.AppActorLogoutRequestDTO
import com.appactor.android.backend.dto.AppActorIdentifyRequestDTO
import com.appactor.android.backend.dto.AppActorLoginRequestDTO
import com.appactor.android.backend.dto.AppActorLoginResponseDTO
import com.appactor.android.backend.dto.AppActorOfferingsEnvelopeDTO
import com.appactor.android.backend.dto.AppActorRemoteConfigsEnvelopeDTO
import com.appactor.android.backend.dto.AppActorStripeRedemptionRequestDTO
import com.appactor.android.backend.dto.AppActorStripeRedemptionResponseDTO
import com.appactor.android.internal.runtime.throwIfCancellation
import com.appactor.android.models.AppActorConfiguration
import com.appactor.android.models.AppActorError
import com.appactor.android.models.AppActorIdentityTokenProvider
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okio.Buffer
import okio.BufferedSink
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.min
import kotlin.math.pow
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

internal class AppActorHttpBackendClient(
    private val configuration: AppActorConfiguration,
    private val okHttpClient: OkHttpClient = OkHttpClient(),
    private val identityTokenProviderRef: AtomicReference<AppActorIdentityTokenProvider?> =
        AtomicReference(configuration.options.identityTokenProvider),
) : AppActorBackendClient {

    private companion object {
        const val maxRetries: Int = 3
        const val maxRetryAfterSeconds: Double = 3600.0
        const val maxRetryDelaySeconds: Double = 120.0
        const val signatureTargetPathQuery: String = "path-query"
        const val remoteConfigRequiresUserContextHeader: String = "X-AppActor-Remote-Config-Requires-User-Context"
    }

    internal val supportsLaunchIdentify: Boolean
        get() = configuration.options.requireResponseSignatures && configuration.options.verifyResponseSignatures &&
            identityTokenProviderRef.get() == null

    override suspend fun identify(request: AppActorIdentifyRequestDTO): AppActorBackendHttpResponse<AppActorCustomerEnvelopeDTO> {
        val httpRequest = buildJsonRequest(
            url = buildAppActorUrl(configuration.baseUrl, "v1", "payment", "identify"),
            method = "POST",
            body = request,
        )
        return executeRetryable(httpRequest)
    }

    override suspend fun login(
        request: AppActorLoginRequestDTO,
    ): AppActorBackendHttpResponse<AppActorLoginResponseDTO> = login(
        request = request,
        prefetchedIdentityToken = null,
    )

    override suspend fun login(
        request: AppActorLoginRequestDTO,
        prefetchedIdentityToken: String?,
    ): AppActorBackendHttpResponse<AppActorLoginResponseDTO> {
        val resolvedPrefetchedToken = prefetchedIdentityToken?.trim()?.takeIf { it.isNotEmpty() }
            ?: if (request.newAppUserId == null) {
                val provider = identityTokenProviderRef.get()
                    ?: throw AppActorError.InvalidConfiguration(
                        "login() without newAppUserId requires an identityTokenProvider.",
                    )
                resolveIdentityToken(provider, forceRefresh = false)
                    ?: throw AppActorError.InvalidConfiguration(
                        "login() without newAppUserId requires a non-blank token from identityTokenProvider.",
                    )
            } else {
                null
            }
        val httpRequest = buildJsonRequest(
            url = buildAppActorUrl(configuration.baseUrl, "v1", "payment", "login"),
            method = "POST",
            body = request,
        )
        return executeRetryable(
            request = httpRequest,
            prefetchedIdentityToken = resolvedPrefetchedToken,
        )
    }

    // OkHttp adds default headers after application interceptors. Keep only the HTTP Host
    // and the catalog allowlist on the wire, including when a caller supplied a cookie jar.
    private val catalogClient by lazy {
        okHttpClient.newBuilder().followRedirects(false).addNetworkInterceptor { chain ->
            val request = chain.request()
            val builder = request.newBuilder()
            request.headers.names().filterNot { name ->
                name.lowercase(Locale.ROOT) in setOf("host", "accept", "accept-encoding", "x-api-key", "if-none-match")
            }.forEach(builder::removeHeader)
            chain.proceed(builder.build())
        }.build()
    }

    private val pkHash = AppActorResponseSignatureVerifier.sha256Hex(configuration.apiKey.toByteArray())
    private val unavailableCatalogs = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private data class CatalogValidator(val bodySha256: String?)
    private class OneShotBodyBytes(val bytes: ByteArray, val mediaType: MediaType)

    private suspend inline fun <reified T> catalog(
        resource: String,
        eTag: String?,
        bodySha256: String?,
        query: String? = null,
        legacy: () -> AppActorBackendHttpResponse<T>,
    ): AppActorBackendHttpResponse<T> {
        if (resource !in unavailableCatalogs) {
            val url = requireNotNull(configuration.baseUrl.toHttpUrlOrNull()).newBuilder()
                .addPathSegments("v1/public/catalog/$pkHash/$resource")
                .encodedQuery(query).build()
            // Pre-catalog entries lack the raw body hash needed to verify a catalog 304.
            val request = buildGetRequest(url.toString(), if (bodySha256 != null) eTag else null).newBuilder()
                .tag(CatalogValidator::class.java, CatalogValidator(bodySha256)).build()
            try {
                return executeRetryable(request)
            } catch (error: AppActorBackendException.Http) {
                if (error.statusCode != 404) throw error
                unavailableCatalogs.add(resource)
            }
        }
        return legacy()
    }

    override suspend fun getOfferings(
        eTag: String?,
        bodySha256: String?,
    ): AppActorBackendHttpResponse<AppActorOfferingsEnvelopeDTO> = catalog("offerings", eTag, bodySha256) {
        legacyOfferings(eTag)
    }

    private suspend fun legacyOfferings(eTag: String?): AppActorBackendHttpResponse<AppActorOfferingsEnvelopeDTO> {
        val httpRequest = buildGetRequest(
            url = buildAppActorUrl(configuration.baseUrl, "v1", "payment", "offerings"),
            eTag = eTag,
        )
        return executeRetryable(httpRequest)
    }

    override suspend fun getCustomer(
        appUserId: String,
        eTag: String?,
    ): AppActorBackendHttpResponse<AppActorCustomerEnvelopeDTO> {
        val httpRequest = buildGetRequest(
            url = buildAppActorUrl(configuration.baseUrl, "v1", "customers", appUserId),
            eTag = eTag,
        )
        return executeRetryable(httpRequest) { statusCode, requestId ->
            if (statusCode == 404) {
                throw AppActorBackendException.CustomerNotFound(
                    appUserId = appUserId,
                    requestId = requestId,
                )
            }
        }
    }

    private suspend fun getCatalogRemoteConfigs(
        appVersion: String?,
        country: String?,
        eTag: String?,
        bodySha256: String?,
    ): AppActorBackendHttpResponse<AppActorRemoteConfigsEnvelopeDTO> {
        val version = appVersion?.trim()?.takeIf { it.length <= 64 && Regex("^[vV]?[0-9]").containsMatchIn(it) }
        val region = country?.takeIf { it.matches(Regex("[a-zA-Z]{2}")) }?.uppercase(Locale.ROOT)
        val query = listOfNotNull(
            version?.let { "app_version=" + URLEncoder.encode(it, "UTF-8") },
            region?.let { "country=$it" },
        ).joinToString("&").ifEmpty { null }
        return catalog("remote-config", eTag, bodySha256, query) {
            legacyRemoteConfigs(null, appVersion, country, eTag)
        }
    }

    override suspend fun getRemoteConfigs(
        appUserId: String?,
        appVersion: String?,
        country: String?,
        eTag: String?,
        bodySha256: String?,
    ): AppActorBackendHttpResponse<AppActorRemoteConfigsEnvelopeDTO> =
        if (appUserId.isNullOrBlank()) getCatalogRemoteConfigs(appVersion, country, eTag, bodySha256)
        else legacyRemoteConfigs(appUserId, appVersion, country, eTag)

    private suspend fun legacyRemoteConfigs(
        appUserId: String?,
        appVersion: String?,
        country: String?,
        eTag: String?,
    ): AppActorBackendHttpResponse<AppActorRemoteConfigsEnvelopeDTO> {
        val url = buildAppActorUrl(
            baseUrl = configuration.baseUrl,
            pathSegments = arrayOf("v1", "remote-config"),
            queryParameters = listOfNotNull(
                appVersion?.takeIf { it.isNotBlank() }?.let { "app_version" to it },
                country?.takeIf { it.isNotBlank() }?.let { "country" to it },
                appUserId?.takeIf { it.isNotBlank() }?.let { "app_user_id" to it },
            ),
        )
        val httpRequest = buildGetRequest(
            url = url,
            eTag = eTag,
        )
        return executeRetryable(httpRequest)
    }

    override suspend fun patchUserAttributes(
        appUserId: String,
        request: AppActorAttributesPatchRequestDTO,
    ): AppActorBackendHttpResponse<Unit> {
        val httpRequest = buildJsonRequest(
            url = buildAppActorUrl(configuration.baseUrl, "v1", "payment", "users", appUserId, "attributes"),
            method = "PATCH",
            body = request,
        )
        return executeRetryable(httpRequest)
    }

    override suspend fun deleteUserAttribute(
        appUserId: String,
        key: String,
    ): AppActorBackendHttpResponse<Unit> {
        val path = buildAppActorUrl(configuration.baseUrl, "v1", "payment", "users", appUserId, "attributes", key)
        val builder = Request.Builder()
            .url(path)
            .delete()
            .header("Accept", "application/json")
        AppActorAuthHeaderProvider.apply(builder, configuration, extractPath(path))
        return executeRetryable(builder.build())
    }

    override suspend fun createIntegrationSession(
        appUserId: String,
        request: AppActorIntegrationSessionRequestDTO,
    ): AppActorBackendHttpResponse<AppActorIntegrationSessionEnvelopeDTO> {
        val httpRequest = buildJsonRequest(
            url = buildAppActorUrl(
                configuration.baseUrl,
                "v1",
                "payment",
                "users",
                appUserId,
                "integration-context",
                "sessions",
            ),
            method = "POST",
            body = request,
        )
        return executeSingleAttempt(httpRequest)
    }

    override suspend fun getIntegrationContext(
        appUserId: String,
        installId: String,
        installProof: String,
    ): AppActorBackendHttpResponse<AppActorIntegrationContextStateEnvelopeDTO> {
        val url = buildAppActorUrl(
            baseUrl = configuration.baseUrl,
            pathSegments = arrayOf("v1", "payment", "users", appUserId, "integration-context"),
            queryParameters = listOf("installId" to installId),
        )
        val httpRequest = buildGetRequest(url = url).newBuilder()
            .header(APPACTOR_INSTALL_PROOF_HEADER, installProof)
            .build()
        return executeSingleAttempt(httpRequest)
    }

    override suspend fun postIntegrationContext(
        appUserId: String,
        installProof: String,
        request: AppActorIntegrationContextRequestDTO,
    ): AppActorBackendHttpResponse<AppActorIntegrationContextResponseEnvelopeDTO> {
        val url = buildAppActorUrl(
            configuration.baseUrl,
            "v1",
            "payment",
            "users",
            appUserId,
            "integration-context",
        )
        val httpRequest = buildJsonRequest(
            url = url,
            method = "POST",
            body = request,
            extraHeaders = listOf(APPACTOR_INSTALL_PROOF_HEADER to installProof),
        )
        return executeSingleAttempt(httpRequest)
    }

    override suspend fun logout(
        request: AppActorLogoutRequestDTO,
        installProof: String?,
    ): AppActorBackendHttpResponse<Unit> {
        val extraHeaders = if (installProof != null) {
            listOf(APPACTOR_INSTALL_PROOF_HEADER to installProof)
        } else {
            emptyList()
        }
        val httpRequest = buildJsonRequest(
            url = buildAppActorUrl(configuration.baseUrl, "v1", "payment", "logout"),
            method = "POST",
            body = request,
            extraHeaders = extraHeaders,
        )
        return executeSingleAttempt(httpRequest)
    }

    override suspend fun postGoogleReceipt(
        request: AppActorGoogleReceiptRequestDTO,
    ): AppActorBackendHttpResponse<AppActorGoogleReceiptResponseDTO> {
        val httpRequest = buildJsonRequest(
            url = buildAppActorUrl(configuration.baseUrl, "v1", "payment", "receipts", "google"),
            method = "POST",
            body = request,
        )
        return executeSingleAttempt(httpRequest)
    }

    override suspend fun postGoogleRestore(
        request: AppActorGoogleRestoreRequestDTO,
    ): AppActorBackendHttpResponse<AppActorGoogleRestoreResponseDTO> {
        val httpRequest = buildJsonRequest(
            url = buildAppActorUrl(configuration.baseUrl, "v1", "payment", "restore", "google"),
            method = "POST",
            body = request,
        )
        return executeRetryable(httpRequest)
    }

    override suspend fun postGoogleSync(
        request: AppActorGoogleSyncRequestDTO,
    ): AppActorBackendHttpResponse<AppActorGoogleSyncResponseDTO> {
        val httpRequest = buildJsonRequest(
            url = buildAppActorUrl(configuration.baseUrl, "v1", "payment", "sync", "google"),
            method = "POST",
            body = request,
        )
        return executeRetryable(httpRequest)
    }

    override suspend fun postStripeRedemption(
        request: AppActorStripeRedemptionRequestDTO,
    ): AppActorBackendHttpResponse<AppActorStripeRedemptionResponseDTO> {
        val httpRequest = buildJsonRequest(
            url = buildAppActorUrl(configuration.baseUrl, "v1", "payment", "redemptions", "stripe"),
            method = "POST",
            body = request,
            oneShot = true,
        )
        // Single attempt — redemption tokens are single-use and must not be retried automatically.
        return executeSingleAttempt(httpRequest)
    }

    private inline fun <reified T> buildJsonRequest(
        url: String,
        method: String,
        body: T,
        extraHeaders: List<Pair<String, String>> = emptyList(),
        oneShot: Boolean = false,
    ): Request {
        val jsonBody = AppActorBackendJson.instance.encodeToString(body)
        val mediaType = "application/json; charset=utf-8".toMediaType()
        val rawJsonBytes = if (oneShot) jsonBody.toByteArray(Charsets.UTF_8) else null
        val requestBody = if (rawJsonBytes != null) {
            oneShotJsonRequestBody(rawJsonBytes, mediaType)
        } else {
            jsonBody.toRequestBody(mediaType)
        }
        val path = extractPath(url)
        val builder = Request.Builder()
            .url(url)
            .method(method, requestBody)
            .header("Accept", "application/json")
            .header("Content-Type", "application/json")
        if (rawJsonBytes != null) {
            // Kept solely so a 1x 401 token-refresh retry can rebuild a fresh one-shot body.
            builder.tag(OneShotBodyBytes::class.java, OneShotBodyBytes(rawJsonBytes, mediaType))
        }

        extraHeaders.forEach { (name, value) ->
            builder.header(name, value)
        }
        AppActorAuthHeaderProvider.apply(builder, configuration, path)
        return builder.build()
    }

    // In-memory ByteArray keeps signatureRequestBinding readable while isOneShot() blocks
    // OkHttp RetryAndFollowUpInterceptor and executeResendingReplayedNonce from resending.
    private fun oneShotJsonRequestBody(bytes: ByteArray, mediaType: MediaType): RequestBody =
        object : RequestBody() {
            override fun contentType(): MediaType = mediaType
            override fun contentLength(): Long = bytes.size.toLong()
            override fun isOneShot(): Boolean = true
            override fun writeTo(sink: BufferedSink) {
                sink.write(bytes)
            }
        }

    private fun buildGetRequest(
        url: String,
        eTag: String? = null,
    ): Request {
        val path = extractPath(url)
        val builder = Request.Builder()
            .url(url)
            .get()
            .header("Accept", "application/json")

        if (!eTag.isNullOrBlank()) {
            builder.header("If-None-Match", eTag)
        }

        AppActorAuthHeaderProvider.apply(builder, configuration, path)
        return builder.build()
    }

    private suspend inline fun <reified T> executeSingleAttempt(
        request: Request,
    ): AppActorBackendHttpResponse<T> = executeInternal(
        initialRequest = request,
        retryEnabled = false,
    )

    private suspend inline fun <reified T> executeRetryable(
        request: Request,
        prefetchedIdentityToken: String? = null,
        noinline additionalNonRetryableHandler: ((statusCode: Int, requestId: String?) -> Unit)? = null,
    ): AppActorBackendHttpResponse<T> = executeInternal(
        initialRequest = request,
        retryEnabled = true,
        prefetchedIdentityToken = prefetchedIdentityToken,
        additionalNonRetryableHandler = additionalNonRetryableHandler,
    )

    private suspend inline fun <reified T> executeInternal(
        initialRequest: Request,
        retryEnabled: Boolean,
        prefetchedIdentityToken: String? = null,
        noinline additionalNonRetryableHandler: ((statusCode: Int, requestId: String?) -> Unit)? = null,
    ): AppActorBackendHttpResponse<T> = withContext(Dispatchers.IO) {
        val totalAttempts = if (retryEnabled) maxRetries else 1
        val isCatalog = AppActorEndpointSigningPolicy.isCatalog(initialRequest.url.encodedPath)
        var lastError: AppActorBackendException = AppActorBackendException.Network(
            description = "Backend request failed.",
        )
        var retryAfterOverride: Double? = null
        var attempt = 0
        var didRefreshIdentityToken = false
        var currentIdentityToken: String? = null
        var pendingRefreshRequest: Request? = null
        var remainingPrefetchedIdentityToken = prefetchedIdentityToken?.trim()?.takeIf { it.isNotEmpty() }

        while (attempt < totalAttempts) {
            val request = if (pendingRefreshRequest != null) {
                pendingRefreshRequest.also { pendingRefreshRequest = null }
            } else {
                if (attempt > 0) {
                    val baseDelay = min(2.0.pow((attempt - 1).toDouble()), 30.0)
                    val ownDelay = baseDelay + kotlin.random.Random.nextDouble(0.0, baseDelay)
                    val resolvedDelay = min(maxOf(ownDelay, retryAfterOverride ?: 0.0), maxRetryDelaySeconds)
                    retryAfterOverride = null
                    delay((resolvedDelay * 1_000).toLong())
                }

                val provider = if (!isCatalog) identityTokenProviderRef.get() else null
                val prefetchedForAttempt = if (attempt == 0 && !isCatalog) {
                    remainingPrefetchedIdentityToken.also { remainingPrefetchedIdentityToken = null }
                } else {
                    null
                }
                if (prefetchedForAttempt != null) {
                    currentIdentityToken = prefetchedForAttempt
                    resigned(initialRequest, prefetchedForAttempt, preserveETag = true)
                } else if (provider != null) {
                    val token = resolveIdentityToken(provider, forceRefresh = false)
                    currentIdentityToken = token
                    if (token != null || attempt > 0) {
                        resigned(initialRequest, token, preserveETag = attempt == 0)
                    } else {
                        initialRequest
                    }
                } else {
                    currentIdentityToken = null
                    requestForAttempt(
                        initialRequest = initialRequest,
                        attempt = attempt,
                    )
                }
            }

            try {
                val rawResponse = executeRevalidating(request, initialRequest, currentIdentityToken)
                val errorEnvelope = parseErrorEnvelope(rawResponse.rawBody)
                val resolvedRequestId = errorEnvelope?.requestId ?: rawResponse.requestId

                when (rawResponse.statusCode) {
                    304 -> {
                        return@withContext AppActorBackendHttpResponse(
                            body = null,
                            statusCode = rawResponse.statusCode,
                            requestId = resolvedRequestId,
                            eTag = rawResponse.eTag,
                            isNotModified = true,
                            signatureHeaders = rawResponse.signatureHeaders,
                            signatureVerified = rawResponse.signatureVerified,
                            remoteConfigRequiresUserContext = rawResponse.remoteConfigRequiresUserContext,
                            bodySha256 = rawResponse.bodySha256,
                            customerPollTtl = rawResponse.customerPollTtl,
                        )
                    }

                    in 200..299 -> {
                        val decoded = decodeSuccessBody<T>(rawResponse.rawBody, resolvedRequestId)

                        return@withContext AppActorBackendHttpResponse(
                            body = decoded,
                            statusCode = rawResponse.statusCode,
                            requestId = resolvedRequestId,
                            eTag = rawResponse.eTag,
                            isNotModified = false,
                            signatureHeaders = rawResponse.signatureHeaders,
                            signatureVerified = rawResponse.signatureVerified,
                            remoteConfigRequiresUserContext = rawResponse.remoteConfigRequiresUserContext,
                            bodySha256 = rawResponse.bodySha256,
                            customerPollTtl = rawResponse.customerPollTtl,
                        )
                    }

                    429 -> {
                        additionalNonRetryableHandler?.invoke(rawResponse.statusCode, resolvedRequestId)
                        val parsedRetryAfter = parseRetryAfterHeader(rawResponse.retryAfterHeader)
                        lastError = AppActorBackendException.Http(
                            statusCode = rawResponse.statusCode,
                            requestId = resolvedRequestId,
                            error = errorEnvelope?.error,
                            rawBodyLength = rawResponse.rawBody?.length,
                            retryAfterSeconds = parsedRetryAfter,
                            signatureVerified = rawResponse.signatureVerified,
                        )
                        retryAfterOverride = parsedRetryAfter
                        if (attempt < totalAttempts - 1) {
                            attempt += 1
                            continue
                        }
                        throw lastError
                    }

                    in 500..599 -> {
                        val parsedRetryAfter = parseRetryAfterHeader(rawResponse.retryAfterHeader)
                        lastError = AppActorBackendException.Http(
                            statusCode = rawResponse.statusCode,
                            requestId = resolvedRequestId,
                            error = errorEnvelope?.error,
                            rawBodyLength = rawResponse.rawBody?.length,
                            retryAfterSeconds = parsedRetryAfter,
                            signatureVerified = rawResponse.signatureVerified,
                        )
                        retryAfterOverride = parsedRetryAfter
                        if (attempt < totalAttempts - 1) {
                            attempt += 1
                            continue
                        }
                        throw lastError
                    }

                    else -> {
                        val httpError = AppActorBackendException.Http(
                            statusCode = rawResponse.statusCode,
                            requestId = resolvedRequestId,
                            error = errorEnvelope?.error,
                            rawBodyLength = rawResponse.rawBody?.length,
                            signatureVerified = rawResponse.signatureVerified,
                        )
                        if (rawResponse.statusCode == 401 && !isCatalog) {
                            if (didRefreshIdentityToken) {
                                if (rawResponse.signatureVerified) {
                                    additionalNonRetryableHandler?.invoke(rawResponse.statusCode, resolvedRequestId)
                                }
                                throw httpError
                            }
                            val provider = identityTokenProviderRef.get()
                            if (provider != null) {
                                didRefreshIdentityToken = true
                                val refreshedToken = try {
                                    resolveIdentityToken(provider, forceRefresh = true)
                                } catch (throwable: Throwable) {
                                    throwIfCancellation(throwable)
                                    null
                                }
                                if (refreshedToken != null) {
                                    currentIdentityToken = refreshedToken
                                    pendingRefreshRequest = resigned(
                                        initialRequest = initialRequest,
                                        identityToken = refreshedToken,
                                        rebuildOneShotBody = true,
                                    )
                                    continue
                                }
                                if (rawResponse.signatureVerified) {
                                    additionalNonRetryableHandler?.invoke(rawResponse.statusCode, resolvedRequestId)
                                }
                                throw httpError
                            }
                        }
                        val isUnsignedTransient4xx = rawResponse.statusCode == 408 ||
                            (rawResponse.statusCode in 400..499 &&
                                configuration.options.verifyResponseSignatures &&
                                configuration.options.requireResponseSignatures &&
                                !rawResponse.signatureVerified)
                        // Retry concurrent merge responses and transient 408 / unsigned 4xx errors.
                        if (rawResponse.statusCode == 404 && request.tag(CatalogValidator::class.java) != null) throw httpError
                        if ((httpError.isConcurrentMerge || isUnsignedTransient4xx) && attempt < totalAttempts - 1) {
                            lastError = httpError
                            attempt += 1
                            continue
                        }
                        if (rawResponse.signatureVerified) {
                            additionalNonRetryableHandler?.invoke(rawResponse.statusCode, resolvedRequestId)
                        }
                        throw httpError
                    }
                }
            } catch (backendException: AppActorBackendException.Signature) {
                throw backendException
            } catch (backendException: AppActorBackendException.Decoding) {
                throw backendException
            } catch (backendException: AppActorBackendException.CustomerNotFound) {
                throw backendException
            } catch (backendException: AppActorBackendException.Http) {
                throw backendException
            } catch (ioException: IOException) {
                // A call cancelled with its coroutine ends here; that is no network failure.
                currentCoroutineContext().ensureActive()
                lastError = AppActorBackendException.Network(
                    description = "Backend request failed.",
                    throwable = ioException,
                )
                if (attempt < totalAttempts - 1) {
                    attempt += 1
                    continue
                }
                throw lastError
            } catch (throwable: Throwable) {
                throwIfCancellation(throwable)
                lastError = AppActorBackendException.Network(
                    description = "Backend request failed.",
                    throwable = throwable,
                )
                if (retryEnabled && attempt < totalAttempts - 1) {
                    attempt += 1
                    continue
                }
                throw lastError
            }
        }

        throw lastError
    }

    private suspend fun resolveIdentityToken(
        provider: AppActorIdentityTokenProvider,
        forceRefresh: Boolean,
    ): String? = try {
        provider.getToken(forceRefresh = forceRefresh)?.trim()?.takeIf { it.isNotEmpty() }
    } catch (throwable: Throwable) {
        throwIfCancellation(throwable)
        if (throwable is AppActorError || throwable is AppActorBackendException) throw throwable
        throw AppActorBackendException.Network(
            description = "Identity token provider failed.",
            throwable = throwable,
        )
    }

    private fun requestForAttempt(
        initialRequest: Request,
        attempt: Int,
        identityToken: String? = null,
    ): Request = if (attempt == 0) initialRequest else resigned(initialRequest, identityToken)

    // A fresh nonce and auth headers, removing If-None-Match unless applying initial headers on attempt 0.
    private fun resigned(
        initialRequest: Request,
        identityToken: String? = null,
        rebuildOneShotBody: Boolean = false,
        preserveETag: Boolean = false,
    ): Request {
        val builder = initialRequest.newBuilder()
        if (!preserveETag) {
            builder.removeHeader("If-None-Match")
        }
        if (rebuildOneShotBody) {
            initialRequest.tag(OneShotBodyBytes::class.java)?.let { oneShotBody ->
                builder.method(
                    initialRequest.method,
                    oneShotJsonRequestBody(oneShotBody.bytes, oneShotBody.mediaType),
                )
            }
        }
        AppActorAuthHeaderProvider.apply(
            builder = builder,
            configuration = configuration,
            path = initialRequest.url.encodedPath,
            identityToken = identityToken,
        )
        return builder.build()
    }

    /** Retries once with a fresh nonce when a transport retry hits a replayed nonce. */
    private suspend fun executeResendingReplayedNonce(
        request: Request,
        initialRequest: Request,
        identityToken: String?,
    ): RawBackendResponse {
        val response = executeRaw(request)
        if (request.body?.isOneShot() == true || !response.isReplayedNonce()) return response
        val resent = executeRaw(resigned(initialRequest, identityToken))
        if (resent.isReplayedNonce()) throw IOException("Response signing nonce was replayed twice.")
        return resent
    }

    /** Refetches once without `If-None-Match` if a 304 fails to revalidate the sent ETag. */
    private suspend fun executeRevalidating(
        request: Request,
        initialRequest: Request,
        identityToken: String?,
    ): RawBackendResponse {
        val response = executeResendingReplayedNonce(request, initialRequest, identityToken)
        if (response.revalidatesSentETag()) return response
        if (response.sentETag == null) throw response.notModifiedFailure()
        val refetched = executeResendingReplayedNonce(resigned(initialRequest, identityToken), initialRequest, identityToken)
        if (!refetched.revalidatesSentETag()) throw refetched.notModifiedFailure()
        return refetched
    }

    /** True for anything but a 304, and for a verified empty-body 304 of the ETag its request sent (W/ aside). */
    private fun RawBackendResponse.revalidatesSentETag(): Boolean {
        if (statusCode != 304) return true
        if (!rawBody.isNullOrEmpty()) return false
        val sent = sentETag ?: return false
        if (isUnverified()) return false
        return eTag == null || eTag.removePrefix("W/") == sent.removePrefix("W/")
    }

    private fun RawBackendResponse.notModifiedFailure(): AppActorBackendException =
        if (isUnverified()) {
            AppActorBackendException.Signature(
                result = AppActorResponseSignatureVerifier.VerificationResult.SignatureMissing,
                requestId = requestId,
            )
        } else {
            AppActorBackendException.Http(
                statusCode = 304,
                requestId = requestId,
                error = AppActorBackendErrorDTO(
                    code = "CACHE_INCONSISTENCY",
                    message = "Server returned 304 for a validator this request did not send",
                ),
                signatureVerified = signatureVerified,
            )
        }

    private fun RawBackendResponse.isUnverified(): Boolean =
        configuration.options.verifyResponseSignatures && !signatureVerified

    private fun parseErrorEnvelope(rawBody: String?): AppActorBackendErrorEnvelopeDTO? {
        return rawBody
            ?.takeIf { it.isNotBlank() }
            ?.let {
                runCatching {
                    AppActorBackendJson.instance.decodeFromString<AppActorBackendErrorEnvelopeDTO>(it)
                }.getOrNull()
            }
    }

    private inline fun <reified T> decodeSuccessBody(
        rawBody: String?,
        requestId: String?,
    ): T {
        if (T::class == Unit::class) {
            @Suppress("UNCHECKED_CAST")
            return Unit as T
        }
        val bodyString = rawBody ?: throw AppActorBackendException.Decoding(
            description = "Response body was null.",
            requestId = requestId,
        )
        return runCatching {
            AppActorBackendJson.instance.decodeFromString<T>(bodyString)
        }.getOrElse { throwable ->
            throw AppActorBackendException.Decoding(
                description = "Failed to decode backend response.",
                requestId = requestId,
                throwable = throwable,
            )
        }
    }

    private fun parseRetryAfterHeader(value: String?): Double? {
        val raw = value?.trim().orEmpty()
        if (raw.isEmpty()) return null

        val seconds = raw.toDoubleOrNull()
        if (seconds != null && seconds > 0 && seconds <= maxRetryAfterSeconds) {
            return seconds
        }
        return null
    }

    private fun extractRequestId(rawBody: String?): String? {
        val jsonString = rawBody?.takeIf { it.isNotBlank() } ?: return null
        return runCatching {
            AppActorBackendJson.instance
                .parseToJsonElement(jsonString)
                .jsonObject["requestId"]
                ?.jsonPrimitive
                ?.contentOrNull
        }.getOrNull()
    }

    private suspend fun executeRaw(request: Request): RawBackendResponse = coroutineScope {
        val client = if (request.tag(CatalogValidator::class.java) != null) catalogClient else okHttpClient
        val call = client.newCall(request)
        val finished = AtomicBoolean(false)
        // A blocking execute() doesn't see the coroutine's cancellation and would run on to
        // OkHttp's timeouts, holding up reset(), which waits for the runtime's work to end.
        val canceller = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                if (!finished.get()) call.cancel()
            }
        }
        try {
            executeCall(call, request)
        } finally {
            finished.set(true)
            canceller.cancel()
        }
    }

    private fun executeCall(call: Call, request: Request): RawBackendResponse {
        try {
            call.execute().use { response ->
                val statusCode = response.code
                val rawBytes = response.body?.bytes()
                val rawBody = rawBytes?.toString(Charsets.UTF_8)
                val requestId = response.header("X-Request-Id") ?: extractRequestId(rawBody)
                val eTag = response.header("ETag")
                val signatureHeaders = AppActorResponseSignatureHeaders.fromHeaders(response.headers)
                val retryAfterHeader = response.header("Retry-After")
                val remoteConfigRequiresUserContext = parseBooleanHeader(
                    response.header(remoteConfigRequiresUserContextHeader),
                )
                val signatureVerified = verifyResponseSignature(
                    request = request,
                    statusCode = statusCode,
                    signatureHeaders = signatureHeaders,
                    rawBytes = rawBytes ?: ByteArray(0),
                    eTag = eTag,
                    httpDateHeader = response.header("Date"),
                    requestId = requestId,
                )

                return RawBackendResponse(
                    statusCode = statusCode,
                    sentETag = request.header("If-None-Match"),
                    rawBody = rawBody,
                    requestId = requestId,
                    eTag = eTag,
                    signatureHeaders = signatureHeaders,
                    signatureVerified = signatureVerified,
                    retryAfterHeader = retryAfterHeader,
                    bodySha256 = signatureHeaders?.bodySha256,
                    customerPollTtl = response.header("X-AppActor-Customer-Poll-Ttl")?.toLongOrNull(),
                    remoteConfigRequiresUserContext = remoteConfigRequiresUserContext,
                )
            }
        } catch (backendException: AppActorBackendException) {
            throw backendException
        } catch (ioException: IOException) {
            throw ioException
        } catch (throwable: Throwable) {
            throw AppActorBackendException.Network(
                description = "Backend request failed.",
                throwable = throwable,
            )
        }
    }

    private fun verifyResponseSignature(
        request: Request,
        statusCode: Int,
        signatureHeaders: AppActorResponseSignatureHeaders?,
        rawBytes: ByteArray,
        eTag: String?,
        httpDateHeader: String?,
        requestId: String?,
    ): Boolean {
        if (!configuration.options.verifyResponseSignatures) {
            return false
        }
        if (AppActorEndpointSigningPolicy.forPath(request.url.encodedPath) == AppActorEndpointSigningPolicy.UNSIGNED) {
            return false
        }
        val isSuccessOrNotModified = statusCode in 200..299 || statusCode == 304
        val isClientError = statusCode in 400..499
        if (!isSuccessOrNotModified && !isClientError) {
            return false
        }
        val validator = request.tag(CatalogValidator::class.java)
        if (isSuccessOrNotModified && (validator != null || signatureHeaders?.mode.equals("catalog-v1", true))) {
            if (statusCode == 304 && signatureHeaders == null) return false
            if (validator == null || signatureHeaders == null || !signatureHeaders.mode.equals("catalog-v1", true)) {
                throw AppActorBackendException.Signature(
                    AppActorResponseSignatureVerifier.VerificationResult.SignatureMissing, requestId,
                )
            }
            val result = AppActorResponseSignatureVerifier.verifyCatalog(
                signatureHeaders, rawBytes, configuration.apiKey, request.url.pathAndQuery(), eTag,
                statusCode, request.header("If-None-Match"), validator.bodySha256, httpDateHeader,
            )
            if (statusCode == 304 && result == AppActorResponseSignatureVerifier.VerificationResult.SignatureMissing) {
                return false
            }
            if (result != AppActorResponseSignatureVerifier.VerificationResult.Success) {
                throw AppActorBackendException.Signature(result, requestId)
            }
            return true
        }
        val sentNonce: String? = request.header("X-AppActor-Nonce")
        val requestBinding = request
            .takeIf {
                it.header(AppActorAuthHeaderProvider.SIGNATURE_BINDING_HEADER) ==
                    AppActorAuthHeaderProvider.SIGNATURE_BINDING_REQUEST
            }
            ?.let(::signatureRequestBinding)
        val signedStatusCode = statusCode.takeIf {
            sentNonce != null && request.header("X-AppActor-Signature-Status") == "include"
        }

        val result = AppActorResponseSignatureVerifier.verifyWithClockCalibration(
            headers = signatureHeaders,
            body = rawBytes.toString(Charsets.UTF_8),
            sentNonce = sentNonce,
            apiKey = configuration.apiKey,
            requestPath = signatureRequestTarget(request),
            eTag = eTag.orEmpty(),
            requestBinding = requestBinding,
            statusCode = signedStatusCode,
            httpDateHeader = httpDateHeader,
        )
        if (isClientError) {
            return result == AppActorResponseSignatureVerifier.VerificationResult.Success
        }
        // A 304 without its signature is left to the 304 check, which fetches once more without
        // the validator.
        if (statusCode == 304 &&
            (result == AppActorResponseSignatureVerifier.VerificationResult.SigningNotSupported ||
                result == AppActorResponseSignatureVerifier.VerificationResult.SignatureMissing)
        ) {
            return false
        }
        return when (result) {
            AppActorResponseSignatureVerifier.VerificationResult.Success -> true
            AppActorResponseSignatureVerifier.VerificationResult.SigningNotSupported -> {
                // Treat missing signatures as failures when signature verification is required.
                if (configuration.options.requireResponseSignatures) {
                    throw AppActorBackendException.Signature(
                        result = AppActorResponseSignatureVerifier.VerificationResult.SignatureMissing,
                        requestId = requestId,
                    )
                }
                false
            }
            else -> throw AppActorBackendException.Signature(
                result = result,
                requestId = requestId,
            )
        }
    }

    private fun signatureRequestTarget(request: Request): String {
        if (request.header("X-AppActor-Signature-Target") != signatureTargetPathQuery) {
            return request.url.encodedPath
        }
        return request.url.pathAndQuery()
    }

    // Request target matches the encoded path and query as sent.
    private fun signatureRequestBinding(request: Request): String {
        val body = Buffer().also { buffer -> request.body?.writeTo(buffer) }.readByteArray()
        return AppActorResponseSignatureVerifier.requestBinding(request.method, request.url.pathAndQuery(), body)
    }

    private fun HttpUrl.pathAndQuery(): String {
        val query = encodedQuery
        return if (query.isNullOrEmpty()) encodedPath else "$encodedPath?$query"
    }

    // Matches a conflict response by message substring.
    private fun AppActorBackendErrorEnvelopeDTO?.isConflict(statusCode: Int, message: String): Boolean =
        statusCode == 409 && this?.error?.message?.contains(message, ignoreCase = true) == true

    private fun RawBackendResponse.isReplayedNonce(): Boolean =
        signatureVerified &&
            statusCode == 409 &&
            parseErrorEnvelope(rawBody).isConflict(statusCode, "nonce has already been used")

    private fun parseBooleanHeader(value: String?): Boolean? {
        return when (value?.trim()?.lowercase()) {
            "true", "1", "yes" -> true
            "false", "0", "no" -> false
            else -> null
        }
    }
}

private fun extractPath(url: String): String =
    requireNotNull(url.toHttpUrlOrNull()) { "Invalid URL: $url" }.encodedPath

internal fun buildAppActorUrl(
    baseUrl: String,
    vararg pathSegments: String,
): String {
    return buildAppActorUrl(baseUrl, pathSegments = pathSegments, queryParameters = emptyList())
}

internal fun buildAppActorUrl(
    baseUrl: String,
    pathSegments: Array<out String>,
    queryParameters: List<Pair<String, String>> = emptyList(),
): String {
    val baseHttpUrl = requireNotNull(baseUrl.toHttpUrlOrNull()) {
        "Invalid AppActor base URL: $baseUrl"
    }

    val builder = baseHttpUrl.newBuilder()
    pathSegments.forEach(builder::addPathSegment)
    queryParameters.forEach { (key, value) ->
        builder.addQueryParameter(key, value)
    }
    return builder.build().toString()
}

private data class RawBackendResponse(
    val statusCode: Int,
    val bodySha256: String?,
    val customerPollTtl: Long?,
    val sentETag: String?,
    val rawBody: String?,
    val requestId: String?,
    val eTag: String?,
    val signatureHeaders: AppActorResponseSignatureHeaders?,
    val signatureVerified: Boolean,
    val retryAfterHeader: String?,
    val remoteConfigRequiresUserContext: Boolean?,
) {
    override fun toString(): String {
        return "RawBackendResponse(statusCode=$statusCode, requestId=$requestId, signatureVerified=$signatureVerified, rawBody=<redacted>)"
    }
}
