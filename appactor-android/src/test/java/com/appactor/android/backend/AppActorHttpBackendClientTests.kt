package com.appactor.android.backend

import com.appactor.android.backend.auth.AppActorAuthHeaderProvider
import com.appactor.android.internal.AppActorSDK
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.appactor.android.backend.client.AppActorBackendException
import com.appactor.android.backend.client.AppActorHttpBackendClient
import com.appactor.android.backend.client.AppActorResponseSignatureVerifier
import com.appactor.android.backend.client.toAppActorError
import com.appactor.android.backend.dto.AppActorAttributesPatchRequestDTO
import com.appactor.android.backend.dto.AppActorIdentifyRequestDTO
import com.appactor.android.backend.dto.AppActorIntegrationSessionRequestDTO
import com.appactor.android.backend.dto.AppActorGoogleReceiptRequestDTO
import com.appactor.android.backend.dto.AppActorLoginRequestDTO
import com.appactor.android.models.AppActorConfiguration
import com.appactor.android.models.AppActorError
import com.appactor.android.models.AppActorPlatformInfo
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
class AppActorHttpBackendClientTests {

    @Test
    fun `identify retries on transient server failure and succeeds`() = runBlocking {
        val attempts = AtomicInteger(0)
        val client = backendClient(
            okHttpClient = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val currentAttempt = attempts.incrementAndGet()
                    if (currentAttempt == 1) {
                        response(
                            chain = chain,
                            code = 500,
                            body = """
                                {
                                  "requestId": "req_retry_500",
                                  "error": {
                                    "code": "INTERNAL_ERROR",
                                    "message": "temporary failure"
                                  }
                                }
                            """.trimIndent(),
                        )
                    } else {
                        response(
                            chain = chain,
                            code = 200,
                            body = fixture("fixtures/backend/identify_android_sample.json"),
                        )
                    }
                }
                .build(),
            options = AppActorConfiguration.Options(
                verifyResponseSignatures = false,
                requireResponseSignatures = false,
            ),
        )

        val result = client.identify(AppActorIdentifyRequestDTO(appUserId = "user_android_123"))

        assertEquals(2, attempts.get())
        assertEquals("user_android_123", result.body?.appUserId)
        assertFalse(result.signatureVerified)
    }

    @Test
    fun `identify enforces response signatures when required`() = runBlocking {
        val client = backendClient(
            okHttpClient = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    response(
                        chain = chain,
                        code = 200,
                        body = fixture("fixtures/backend/identify_android_sample.json"),
                    )
                }
                .build(),
            options = AppActorConfiguration.Options(
                verifyResponseSignatures = true,
                requireResponseSignatures = true,
            ),
        )

        try {
            client.identify(AppActorIdentifyRequestDTO(appUserId = "user_android_123"))
            throw AssertionError("Expected signature exception")
        } catch (error: AppActorBackendException.Signature) {
            assertEquals("req_android_identify_001", error.requestId)
            assertEquals("SignatureMissing", error.result.name)
        }
    }

    @Test
    fun `google receipt remains single attempt because queue owns retry policy`() = runBlocking {
        val attempts = AtomicInteger(0)
        val client = backendClient(
            okHttpClient = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    attempts.incrementAndGet()
                    response(
                        chain = chain,
                        code = 500,
                        body = """
                            {
                              "requestId": "req_receipt_500",
                              "error": {
                                "code": "INTERNAL_ERROR",
                                "message": "temporary failure"
                              }
                            }
                        """.trimIndent(),
                    )
                }
                .build(),
            options = AppActorConfiguration.Options(
                verifyResponseSignatures = false,
                requireResponseSignatures = false,
            ),
        )

        try {
            client.postGoogleReceipt(
                AppActorGoogleReceiptRequestDTO(
                    appUserId = "user_android_123",
                    packageName = "com.appactor.android",
                    environment = "production",
                    productId = "com.appactor.pro.monthly",
                    productType = "subscription",
                    purchaseToken = "token_123",
                    purchaseTime = "1710000000000",
                    purchaseState = "PURCHASED",
                    sourceIntent = "purchase",
                    idempotencyKey = "google:purchase:token_123",
                )
            )
            throw AssertionError("Expected HTTP exception")
        } catch (error: AppActorBackendException.Http) {
            assertEquals(500, error.statusCode)
            assertEquals(1, attempts.get())
        }
    }

    @Test
    fun `remote config client sends query params and decodes envelope`() = runBlocking {
        var capturedPath = ""
        var capturedQuery = ""
        val client = backendClient(
            okHttpClient = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    capturedPath = chain.request().url.encodedPath
                    capturedQuery = chain.request().url.encodedQuery.orEmpty()
                    response(
                        chain = chain,
                        code = 200,
                        body = """
                            {
                              "requestId": "req_remote_001",
                              "data": [
                                { "key": "has_rating", "value": true, "valueType": "boolean" }
                              ]
                            }
                        """.trimIndent(),
                        headers = mapOf("X-AppActor-Remote-Config-Requires-User-Context" to "false"),
                    )
                }
                .build(),
            options = AppActorConfiguration.Options(
                verifyResponseSignatures = false,
                requireResponseSignatures = false,
            ),
        )

        val result = client.getRemoteConfigs(
            appUserId = "user_android_123",
            appVersion = "1.2.3",
            country = "TR",
            eTag = "\"etag_remote\"",
        )

        assertEquals("/v1/remote-config", capturedPath)
        assertTrue(capturedQuery.contains("app_user_id=user_android_123"))
        assertTrue(capturedQuery.contains("app_version=1.2.3"))
        assertTrue(capturedQuery.contains("country=TR"))
        assertEquals("has_rating", result.body?.data?.single()?.key)
        assertEquals(false, result.remoteConfigRequiresUserContext)
    }

    @Test
    fun `platform info headers are attached to backend requests`() = runBlocking {
        val unsafe = AppActorAuthHeaderProvider.userAgent("14\n", "ü".repeat(800), "id\r")
        assertTrue(unsafe.length <= 512 && unsafe.all { it in ' '..'~' })
        var capturedFlavor: String? = null
        var capturedVersion: String? = null
        val client = backendClient(
            okHttpClient = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val ua = requireNotNull(chain.request().header("User-Agent"))
                    assertTrue(ua.startsWith("Dalvik/2.1.0 (Linux; U; Android "))
                    assertTrue(ua.endsWith("AppActor-Android/" + AppActorSDK.version))
                    assertEquals("3.0.0", chain.request().header("X-Platform-Version"))
                    capturedFlavor = chain.request().header("X-Platform-Flavor")
                    capturedVersion = chain.request().header("X-Platform-Flavor-Version")
                    response(
                        chain = chain,
                        code = 200,
                        body = fixture("fixtures/backend/identify_android_sample.json"),
                    )
                }
                .build(),
            options = AppActorConfiguration.Options(
                verifyResponseSignatures = false,
                requireResponseSignatures = false,
                platformInfo = AppActorPlatformInfo("flutter", "3.0.0"),
            ),
        )

        client.identify(AppActorIdentifyRequestDTO(appUserId = "user_android_123"))

        assertEquals("flutter", capturedFlavor)
        assertEquals("3.0.0", capturedVersion)
    }

    @Test
    fun `offerings request does not include nonce header`() = runBlocking {
        var capturedNonce: String? = "UNSET"
        var capturedApiKeyBinding: String? = "UNSET"
        val client = backendClient(
            okHttpClient = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    capturedNonce = chain.request().header("X-AppActor-Nonce")
                    capturedApiKeyBinding = chain.request().header("X-AppActor-Signature-Api-Key")
                    response(
                        chain = chain,
                        code = 200,
                        body = """
                            {
                              "requestId": "req_off_001",
                              "data": {
                                "offerings": [],
                                "currentOfferingId": null
                              }
                            }
                        """.trimIndent(),
                    )
                }
                .build(),
            options = AppActorConfiguration.Options(
                verifyResponseSignatures = false,
                requireResponseSignatures = false,
            ),
        )

        client.getOfferings(eTag = null)

        assertNull("Offerings request should NOT include X-AppActor-Nonce", capturedNonce)
        // The salt payload signs the API key already.
        assertNull(capturedApiKeyBinding)
    }

    @Test
    fun `remote config request does not include nonce header`() = runBlocking {
        var capturedNonce: String? = "UNSET"
        var capturedSignatureTarget: String? = null
        val client = backendClient(
            okHttpClient = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    capturedNonce = chain.request().header("X-AppActor-Nonce")
                    if (chain.request().url.encodedPath.startsWith("/v1/public/")) {
                        return@addInterceptor response(chain, 404, "{}")
                    }
                    capturedSignatureTarget = chain.request().header("X-AppActor-Signature-Target")
                    response(
                        chain = chain,
                        code = 200,
                        body = """
                            {
                              "requestId": "req_remote_nonce",
                              "data": []
                            }
                        """.trimIndent(),
                    )
                }
                .build(),
            options = AppActorConfiguration.Options(
                verifyResponseSignatures = false,
                requireResponseSignatures = false,
            ),
        )

        client.getRemoteConfigs(appUserId = null, appVersion = null, country = null, eTag = null)

        assertNull("Remote config request should NOT include X-AppActor-Nonce", capturedNonce)
        assertEquals("path-query", capturedSignatureTarget)
    }

    @Test
    fun `identify request includes nonce header`() = runBlocking {
        var capturedNonce: String? = null
        val client = backendClient(
            okHttpClient = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    capturedNonce = chain.request().header("X-AppActor-Nonce")
                    response(
                        chain = chain,
                        code = 200,
                        body = fixture("fixtures/backend/identify_android_sample.json"),
                    )
                }
                .build(),
            options = AppActorConfiguration.Options(
                verifyResponseSignatures = false,
                requireResponseSignatures = false,
            ),
        )

        client.identify(AppActorIdentifyRequestDTO(appUserId = "user_android_123"))

        assertNotNull("Identify request MUST include X-AppActor-Nonce", capturedNonce)
    }

    @Test
    fun `nonce requests ask for a request and api key bound signature`() = runBlocking {
        var binding: String? = null
        var apiKeyBinding: String? = null
        val client = backendClient(
            okHttpClient = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    binding = chain.request().header("X-AppActor-Signature-Binding")
                    apiKeyBinding = chain.request().header("X-AppActor-Signature-Api-Key")
                    response(
                        chain = chain,
                        code = 200,
                        body = fixture("fixtures/backend/identify_android_sample.json"),
                    )
                }
                .build(),
            options = AppActorConfiguration.Options(
                verifyResponseSignatures = false,
                requireResponseSignatures = false,
            ),
        )

        client.identify(AppActorIdentifyRequestDTO(appUserId = "user_android_123"))

        assertEquals("request", binding)
        assertEquals("include", apiKeyBinding)
    }

    @Test
    fun `a 409 for a replayed nonce is sent again once with a fresh nonce`() = runBlocking {
        val nonces = mutableListOf<String?>()
        mockkObject(AppActorResponseSignatureVerifier)
        try {
            every {
                AppActorResponseSignatureVerifier.verifyWithClockCalibration(
                    any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
                )
            } returns AppActorResponseSignatureVerifier.VerificationResult.Success
            val client = backendClient(
                okHttpClient = OkHttpClient.Builder()
                    .addInterceptor { chain ->
                        nonces += chain.request().header("X-AppActor-Nonce")
                        if (nonces.size == 1) {
                            response(
                                chain = chain,
                                code = 409,
                                body = """{"error":{"code":"CONFLICT","message":"Response signing nonce has already been used."}}""",
                            )
                        } else {
                            response(chain = chain, code = 204, body = "")
                        }
                    }
                    .build(),
                options = AppActorConfiguration.Options(
                    verifyResponseSignatures = true,
                    requireResponseSignatures = true,
                ),
            )

            client.deleteUserAttribute(appUserId = "user_android_123", key = "tier")

            assertEquals(2, nonces.size)
            assertTrue(nonces[0] != nonces[1])
        } finally {
            unmockkObject(AppActorResponseSignatureVerifier)
        }
    }

    @Test
    fun `an unverified 409 for a replayed nonce is never retried`() = runBlocking {
        val deleteNonces = mutableListOf<String?>()
        val sessionNonces = mutableListOf<String?>()
        val client = backendClient(
            okHttpClient = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val nonce = chain.request().header("X-AppActor-Nonce")
                    if (chain.request().url.encodedPath.endsWith("/integration-context/sessions")) {
                        sessionNonces += nonce
                    } else {
                        deleteNonces += nonce
                    }
                    response(
                        chain = chain,
                        code = 409,
                        body = """{"error":{"code":"CONFLICT","message":"Response signing nonce has already been used."}}""",
                    )
                }
                .build(),
            options = AppActorConfiguration.Options(
                verifyResponseSignatures = true,
                requireResponseSignatures = false,
            ),
        )

        val deleteError = runCatching {
            client.deleteUserAttribute(appUserId = "user_android_123", key = "tier")
        }.exceptionOrNull()
        val sessionError = runCatching {
            client.createIntegrationSession(
                appUserId = "user_android_123",
                request = AppActorIntegrationSessionRequestDTO(installId = "inst_1", environment = "production"),
            )
        }.exceptionOrNull()

        assertTrue(deleteError is AppActorBackendException.Http && deleteError.statusCode == 409)
        assertTrue(sessionError is AppActorBackendException.Http && sessionError.statusCode == 409)
        assertEquals(1, deleteNonces.size)
        assertEquals(1, sessionNonces.size)
    }

    @Test
    fun `attributes client patches attributes route with typed json body`() = runBlocking {
        var capturedMethod = ""
        var capturedPath = ""
        var capturedBody = ""
        val client = backendClient(
            okHttpClient = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    capturedMethod = chain.request().method
                    capturedPath = chain.request().url.encodedPath
                    capturedBody = chain.request().bodyToString()
                    response(chain = chain, code = 204, body = "")
                }
                .build(),
            options = AppActorConfiguration.Options(
                verifyResponseSignatures = false,
                requireResponseSignatures = false,
            ),
        )

        client.patchUserAttributes(
            appUserId = "user_android_123",
            request = AppActorAttributesPatchRequestDTO(
                attributes = mapOf("favorite_color" to JsonPrimitive("blue")),
                unsetAttributes = listOf("old_key"),
            ),
        )

        assertEquals("PATCH", capturedMethod)
        assertEquals("/v1/payment/users/user_android_123/attributes", capturedPath)
        assertTrue(capturedBody.contains("\"favorite_color\":\"blue\""))
        assertTrue(capturedBody.contains("\"unset_attributes\":[\"old_key\"]"))
    }

    @Test
    fun `attributes client deletes encoded attribute key`() = runBlocking {
        var capturedMethod = ""
        var capturedPath = ""
        val client = backendClient(
            okHttpClient = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    capturedMethod = chain.request().method
                    capturedPath = chain.request().url.encodedPath
                    response(chain = chain, code = 204, body = "")
                }
                .build(),
            options = AppActorConfiguration.Options(
                verifyResponseSignatures = false,
                requireResponseSignatures = false,
            ),
        )

        client.deleteUserAttribute(appUserId = "user_android_123", key = "\$email")

        assertEquals("DELETE", capturedMethod)
        assertEquals("/v1/payment/users/user_android_123/attributes/\$email", capturedPath)
    }

    @Test
    fun `an unsigned offerings response is refused when signatures are required`() = runBlocking {
        val client = backendClient(
            okHttpClient = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    response(
                        chain = chain,
                        code = 200,
                        body = fixture("fixtures/backend/offerings_android_sample.json"),
                    )
                }
                .build(),
            options = AppActorConfiguration.Options(
                verifyResponseSignatures = true,
                requireResponseSignatures = true,
            ),
        )

        try {
            client.getOfferings(eTag = null)
            throw AssertionError("Expected signature exception")
        } catch (error: AppActorBackendException.Signature) {
            assertEquals("SignatureMissing", error.result.name)
        }
    }

    @Test
    fun `a padded api key is sent trimmed, and signatures are checked with the trimmed key`() = runBlocking {
        // A BOM, and a newline as a key read from a file ends with: OkHttp refuses a header holding either.
        val paddedApiKey = "\uFEFF pk_test_123\n\u00A0"
        val sentAuthorization = mutableListOf<String?>()
        val client = backendClient(
            okHttpClient = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    if (chain.request().url.encodedPath.startsWith("/v1/public/")) {
                        return@addInterceptor response(chain, 404, "{}")
                    }
                    sentAuthorization += chain.request().header("Authorization")
                    response(chain = chain, code = 200, body = fixture("fixtures/backend/offerings_android_sample.json"))
                }
                .build(),
            options = AppActorConfiguration.Options(
                verifyResponseSignatures = false,
                requireResponseSignatures = false,
            ),
            apiKey = paddedApiKey,
        )

        client.getOfferings(eTag = null)

        assertEquals(listOf("Bearer pk_test_123"), sentAuthorization)
        // The key salt-signed responses are verified with.
        val context = ApplicationProvider.getApplicationContext<Context>()
        assertEquals("pk_test_123", AppActorConfiguration(context = context, apiKey = paddedApiKey).apiKey)
    }

    @Test
    fun `a 304 for another etag is fetched again without the validator`() = runBlocking {
        val sentValidators = mutableListOf<String?>()
        val client = backendClient(
            okHttpClient = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    sentValidators += chain.request().header("If-None-Match")
                    if (sentValidators.size == 1) {
                        // A proxy sent If-None-Match: * instead, and the server answered its current ETag.
                        response(chain = chain, code = 304, body = "", headers = mapOf("ETag" to "\"E1\""))
                    } else {
                        response(
                            chain = chain,
                            code = 200,
                            body = fixture("fixtures/backend/customer_android_active.json"),
                            headers = mapOf("ETag" to "\"E1\""),
                        )
                    }
                }
                .build(),
            options = AppActorConfiguration.Options(
                verifyResponseSignatures = false,
                requireResponseSignatures = false,
            ),
        )

        val result = client.getCustomer(appUserId = "user_android_123", eTag = "\"E0\"")

        assertEquals(listOf("\"E0\"", null), sentValidators)
        assertFalse(result.isNotModified)
        assertNotNull(result.body)
    }

    @Test
    fun `a 304 to a request without a validator is refused`() = runBlocking {
        val attempts = AtomicInteger(0)
        val client = backendClient(
            okHttpClient = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    attempts.incrementAndGet()
                    response(chain = chain, code = 304, body = "", headers = mapOf("ETag" to "\"E1\""))
                }
                .build(),
            options = AppActorConfiguration.Options(
                verifyResponseSignatures = false,
                requireResponseSignatures = false,
            ),
        )

        try {
            client.getCustomer(appUserId = "user_android_123", eTag = null)
            throw AssertionError("Expected HTTP exception")
        } catch (error: AppActorBackendException.Http) {
            assertEquals(304, error.statusCode)
            assertEquals("CACHE_INCONSISTENCY", error.error?.code)
            assertEquals(1, attempts.get())
        }
    }

    @Test
    fun `a 304 for the sent weak etag revalidates the cache`() = runBlocking {
        val client = backendClient(
            okHttpClient = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    response(chain = chain, code = 304, body = "", headers = mapOf("ETag" to "\"E0\""))
                }
                .build(),
            options = AppActorConfiguration.Options(
                verifyResponseSignatures = false,
                requireResponseSignatures = false,
            ),
        )

        val result = client.getCustomer(appUserId = "user_android_123", eTag = "W/\"E0\"")

        assertTrue(result.isNotModified)
    }

    @Test
    fun `login is sent again after a concurrent merge conflict`() = runBlocking {
        val attempts = AtomicInteger(0)
        val client = backendClient(
            okHttpClient = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    if (attempts.incrementAndGet() == 1) {
                        response(
                            chain = chain,
                            code = 409,
                            body = """
                                {
                                  "requestId": "req_login_409",
                                  "error": {
                                    "code": "CONFLICT",
                                    "message": "Concurrent identity merge in progress, please retry"
                                  }
                                }
                            """.trimIndent(),
                        )
                    } else {
                        response(
                            chain = chain,
                            code = 200,
                            body = fixture("fixtures/backend/identify_android_sample.json"),
                        )
                    }
                }
                .build(),
            options = AppActorConfiguration.Options(
                verifyResponseSignatures = false,
                requireResponseSignatures = false,
            ),
        )

        val result = client.login(
            AppActorLoginRequestDTO(currentAppUserId = "appactor-anon-1", newAppUserId = "user_android_123"),
        )

        assertEquals(2, attempts.get())
        assertEquals("user_android_123", result.body?.appUserId)
    }

    @Test
    fun `503 Retry-After header populates retryAfterSeconds on Http exception and AppActorError Server`() = runBlocking {
        val attempts = AtomicInteger(0)
        val client = localInterceptedClient(
            okHttpClient = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    attempts.incrementAndGet()
                    response(
                        chain = chain,
                        code = 503,
                        body = """
                            {
                              "requestId": "req_503_retry_after",
                              "error": {
                                "code": "TEMPORARY_UNAVAILABLE",
                                "message": "Experiment settings changed"
                              }
                            }
                        """.trimIndent(),
                        headers = mapOf("Retry-After" to "7"),
                    )
                }
                .build(),
        )

        val thrown = try {
            client.postGoogleReceipt(
                AppActorGoogleReceiptRequestDTO(
                    appUserId = "user_android_123",
                    packageName = "com.appactor.android",
                    environment = "production",
                    productId = "com.appactor.pro.monthly",
                    productType = "subscription",
                    purchaseToken = "tok_503",
                    purchaseTime = "1710000000000",
                    purchaseState = "PURCHASED",
                    sourceIntent = "purchase",
                    idempotencyKey = "google:purchase:tok_503",
                ),
            )
            throw AssertionError("Expected 503 Http exception")
        } catch (error: AppActorBackendException.Http) {
            error
        }

        assertEquals(1, attempts.get())
        assertEquals(503, thrown.statusCode)
        assertEquals(7.0, thrown.retryAfterSeconds)

        val mapped = thrown.toAppActorError("fallback") as AppActorError.Server
        assertEquals(503, mapped.statusCode)
        assertEquals(7.0, mapped.retryAfterSeconds)
    }

    @Test
    fun publicCatalogUsesOnlyCanonicalParametersAndPublicHeaders() = runBlocking {
        val requests = mutableListOf<okhttp3.Request>()
        val client = localInterceptedClient(OkHttpClient.Builder().addInterceptor { chain ->
            requests += chain.request()
            val body = if (chain.request().url.encodedPath.endsWith("offerings")) """{"data":{}}""" else """{"data":[]}"""
            response(chain, 200, body)
        }.build())
        val hash = java.security.MessageDigest.getInstance("SHA-256").digest("pk_test_123".toByteArray())
            .joinToString("") { "%02x".format(it) }
        val root = "/v1/public/catalog/$hash"
        client.getOfferings("etag", bodySha256 = "a".repeat(64))
        assertEquals("$root/offerings", requests.single().url.encodedPath)
        assertNull(requests.single().url.encodedQuery)
        assertEquals("etag", requests.single().header("If-None-Match"))
        client.getRemoteConfigs(null, " V1.2 +~*_-ç ", "tr")
        assertEquals("app_version=V1.2+%2B%7E*_-%C3%A7&country=TR", requests.last().url.encodedQuery)
        client.getRemoteConfigs(null, "dev", "us")
        assertEquals("country=US", requests.last().url.encodedQuery)
        client.getRemoteConfigs(null, "1", "419")
        assertEquals("app_version=1", requests.last().url.encodedQuery)
        for (country in listOf("", "419", "001", " tr", "İT")) {
            client.getRemoteConfigs(null, "1".repeat(65), country)
            assertEquals("$root/remote-config", requests.last().url.encodedPath)
            assertNull(requests.last().url.encodedQuery)
        }
        for (request in requests) {
            assertEquals("pk_test_123", request.header("X-API-Key"))
            assertEquals("application/json", request.header("Accept"))
            assertTrue(request.headers.names().all { it in setOf("X-API-Key", "Accept", "If-None-Match") })
        }
    }

    @Test
    fun public404FallsBackOncePerResourceAndSession() = runBlocking {
        val paths = mutableListOf<String>()
        val validators = mutableListOf<String?>()
        val client = localInterceptedClient(OkHttpClient.Builder().addInterceptor { chain ->
            val path = chain.request().url.encodedPath
            paths += path
            validators += chain.request().header("If-None-Match")
            when {
                path.startsWith("/v1/public/") -> response(chain, 404, "{}")
                path.endsWith("offerings") -> response(chain, 200, """{"data":{}}""")
                else -> response(chain, 200, """{"data":[]}""")
            }
        }.build())
        repeat(2) {
            client.getOfferings("old-offerings", bodySha256 = null)
            client.getRemoteConfigs(null, null, null, "old-config", bodySha256 = null)
        }
        // Upgrade entries can still revalidate on the legacy routes after the public 404.
        assertEquals(listOf(null, "old-offerings", null, "old-config", "old-offerings", "old-config"), validators)
        assertEquals(2, paths.count { it.startsWith("/v1/public/") })
        assertEquals(2, paths.count { it == "/v1/payment/offerings" })
        assertEquals(2, paths.count { it == "/v1/remote-config" })
    }

    @Test
    fun catalogPreservesGzipButStripsPrivateHeadersOnTheWire() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"data":{}}"""))
            val http = OkHttpClient.Builder().addNetworkInterceptor { chain ->
                chain.proceed(chain.request().newBuilder()
                    .header("Authorization", "Bearer private")
                    .header("Cookie", "session=private")
                    .header("User-Agent", "private")
                    .build())
            }.build()
            val client = localInterceptedClient(http, baseUrl = server.url("/").toString())
            client.getOfferings()
            val request = server.takeRequest()
            assertEquals("gzip", request.getHeader("Accept-Encoding"))
            assertEquals("pk_test_123", request.getHeader("X-API-Key"))
            assertNull(request.getHeader("Authorization"))
            assertNull(request.getHeader("Cookie"))
            assertNull(request.getHeader("User-Agent"))
        }
    }

    @Test
    fun strippedCatalog304RetriesOnceWithoutValidatorAndNeverAcceptsUnsignedData() = runBlocking {
        for (headers in listOf(emptyMap(), mapOf("X-AppActor-Signature-Mode" to "catalog-v1"))) {
            val validators = mutableListOf<String?>()
            val http = OkHttpClient.Builder().addInterceptor { chain ->
                validators += chain.request().header("If-None-Match")
                response(chain, 304, "", headers + ("ETag" to "tag"))
            }.build()
            val client = localInterceptedClient(http, verifySignatures = true)
            val failure = runCatching { client.getOfferings("tag", bodySha256 = "a".repeat(64)) }.exceptionOrNull()
            assertEquals(listOf("tag", null), validators)
            assertEquals("SignatureMissing", (failure as AppActorBackendException.Signature).result.name)
        }
    }

    @Test
    fun pollRecommendationsReachCustomerManagerOnBothStatuses() = runBlocking {
        var status = 200
        val client = localInterceptedClient(OkHttpClient.Builder().addInterceptor { chain ->
            val customer = chain.request().url.encodedPath.contains("/customers/")
            val body = when {
                status == 304 -> ""
                customer -> """{"data":{},"recommendedRefreshSeconds":600}"""
                else -> """{"data":{}}"""
            }
            response(chain, status, body, mapOf(
                "ETag" to "tag", "X-AppActor-Customer-Poll-Ttl" to "750",
            ))
        }.build())
        assertEquals(600L, client.getCustomer("user").body?.recommendedRefreshSeconds)
        for (code in listOf(200, 304)) {
            status = code
            assertEquals(750L, client.getCustomer("user", "tag").customerPollTtl)
        }
    }

    private fun localInterceptedClient(
        okHttpClient: OkHttpClient,
        apiKey: String = "pk_test_123",
        baseUrl: String = "http://127.0.0.1:18080",
        verifySignatures: Boolean = false,
    ): AppActorHttpBackendClient {
        val context = ApplicationProvider.getApplicationContext<Context>()
        return AppActorHttpBackendClient(
            configuration = AppActorConfiguration(
                context = context,
                apiKey = apiKey,
                baseUrl = baseUrl,
                options = AppActorConfiguration.Options(
                    verifyResponseSignatures = verifySignatures,
                    requireResponseSignatures = verifySignatures,
                ),
            ),
            okHttpClient = okHttpClient,
        )
    }

    private fun backendClient(
        okHttpClient: OkHttpClient,
        options: AppActorConfiguration.Options,
        apiKey: String = "pk_test_123",
    ): AppActorHttpBackendClient {
        val context = ApplicationProvider.getApplicationContext<Context>()
        return AppActorHttpBackendClient(
            configuration = AppActorConfiguration(
                context = context,
                apiKey = apiKey,
                baseUrl = "https://api.appactor.com",
                options = options,
            ),
            okHttpClient = okHttpClient,
        )
    }

    private fun response(
        chain: Interceptor.Chain,
        code: Int,
        body: String,
        headers: Map<String, String> = emptyMap(),
    ): Response {
        val responseBuilder = Response.Builder()
            .request(chain.request())
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message(if (code in 200..299) "OK" else "ERROR")
            .body(body.toResponseBody("application/json".toMediaType()))

        headers.forEach { (key, value) ->
            responseBuilder.header(key, value)
        }

        return responseBuilder.build()
    }

    private fun okhttp3.Request.bodyToString(): String {
        val buffer = okio.Buffer()
        body?.writeTo(buffer)
        return buffer.readUtf8()
    }

    private fun fixture(path: String): String {
        return requireNotNull(javaClass.classLoader?.getResource(path)) {
            "Missing fixture: $path"
        }.readText()
    }
}
