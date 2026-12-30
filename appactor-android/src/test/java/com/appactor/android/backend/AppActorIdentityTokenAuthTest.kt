package com.appactor.android.backend

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.appactor.android.api.AppActor
import com.appactor.android.api.FakeStoreAdapter
import com.appactor.android.api.TestBackendServer
import com.appactor.android.api.customerEnvelope
import com.appactor.android.api.jsonResponse
import com.appactor.android.api.loginEnvelope
import com.appactor.android.api.resetApiTestState
import com.appactor.android.api.testOptionsForLocalBackend
import com.appactor.android.backend.client.AppActorBackendException
import com.appactor.android.backend.client.AppActorHttpBackendClient
import com.appactor.android.backend.dto.AppActorLoginRequestDTO
import com.appactor.android.backend.dto.AppActorStripeRedemptionRequestDTO
import com.appactor.android.managers.shouldFallbackToCache
import com.appactor.android.models.AppActorConfiguration
import com.appactor.android.models.AppActorError
import com.appactor.android.models.AppActorIdentityTokenProvider
import com.appactor.android.models.AppActorLogLevel
import com.appactor.android.models.AppActorOptions
import com.appactor.android.models.AppActorPlatformInfo
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
class AppActorIdentityTokenAuthTest {

    @Before
    fun setUp() {
        resetApiTestState()
    }

    @After
    fun tearDown() {
        resetApiTestState()
    }

    @Test
    fun `non-catalog request sends dual-header JWT while public catalog sends only X-API-Key`() = runBlocking {
        val providerCalls = AtomicInteger(0)
        MockWebServer().use { server ->
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody(customerEnvelope(requestId = "req_cust", appUserId = "usr_1")),
            )
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody("""{"data":{}}"""),
            )
            val client = client(
                baseUrl = server.url("/").toString(),
                headerMode = AppActorConfiguration.HeaderMode.Bearer,
                provider = AppActorIdentityTokenProvider {
                    providerCalls.incrementAndGet()
                    "jwt_valid_token"
                },
            )

            client.getCustomer("usr_1")
            val customerRequest = server.takeRequest()
            assertEquals("pk_test_123", customerRequest.getHeader("X-API-Key"))
            assertEquals("Bearer jwt_valid_token", customerRequest.getHeader("Authorization"))
            assertEquals(1, providerCalls.get())

            client.getOfferings()
            val catalogRequest = server.takeRequest()
            assertTrue(catalogRequest.path!!.startsWith("/v1/public/catalog/"))
            assertEquals("pk_test_123", catalogRequest.getHeader("X-API-Key"))
            assertNull(catalogRequest.getHeader("Authorization"))
            assertEquals(1, providerCalls.get())
        }
    }

    @Test
    fun `null provider token preserves normal api key header mode`() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody(customerEnvelope(requestId = "req_cust_null", appUserId = "usr_2")),
            )
            val client = client(
                baseUrl = server.url("/").toString(),
                headerMode = AppActorConfiguration.HeaderMode.Bearer,
                provider = AppActorIdentityTokenProvider { null },
            )

            client.getCustomer("usr_2")
            val request = server.takeRequest()
            assertEquals("Bearer pk_test_123", request.getHeader("Authorization"))
            assertNull(request.getHeader("X-API-Key"))
        }
    }

    @Test
    fun `401 refreshes token once with fresh nonce, stops on repeated 401, and handles one-shot redemption`() = runBlocking {
        val refreshFlags = CopyOnWriteArrayList<Boolean>()
        MockWebServer().use { server ->
            // Case 1: 401 -> refresh -> 200
            server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":{"code":"UNAUTHORIZED"}}"""))
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody(customerEnvelope(requestId = "req_after_refresh", appUserId = "usr_3")),
            )
            val client = client(
                baseUrl = server.url("/").toString(),
                provider = AppActorIdentityTokenProvider { forceRefresh ->
                    refreshFlags += forceRefresh
                    if (forceRefresh) "jwt_fresh" else "jwt_stale"
                },
            )

            val ok = client.getCustomer("usr_3", eTag = "\"etag_old\"")
            assertEquals("req_after_refresh", ok.requestId)
            val firstReq = server.takeRequest()
            val retryReq = server.takeRequest()
            assertEquals("Bearer jwt_stale", firstReq.getHeader("Authorization"))
            assertEquals("pk_test_123", firstReq.getHeader("X-API-Key"))
            assertEquals("\"etag_old\"", firstReq.getHeader("If-None-Match"))
            assertEquals("Bearer jwt_fresh", retryReq.getHeader("Authorization"))
            assertEquals("pk_test_123", retryReq.getHeader("X-API-Key"))
            assertNull(retryReq.getHeader("If-None-Match"))
            assertNotNull(firstReq.getHeader("X-AppActor-Nonce"))
            assertNotNull(retryReq.getHeader("X-AppActor-Nonce"))
            assertNotEquals(firstReq.getHeader("X-AppActor-Nonce"), retryReq.getHeader("X-AppActor-Nonce"))
            assertEquals(listOf(false, true), refreshFlags)

            // Case 2: 401 -> refresh -> 401 stops cleanly
            refreshFlags.clear()
            server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":{"code":"UNAUTHORIZED"}}"""))
            server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":{"code":"UNAUTHORIZED"}}"""))
            val repeated401 = runCatching { client.getCustomer("usr_3") }.exceptionOrNull() as? AppActorBackendException.Http
            assertEquals(401, repeated401?.statusCode)
            server.takeRequest()
            server.takeRequest()
            assertEquals(listOf(false, true), refreshFlags)

            // Case 3: one-shot postStripeRedemption rebuilds a fresh one-shot body only on 401 refresh retry
            val oneShotFlags = CopyOnWriteArrayList<Boolean?>()
            val redemptionClient = client(
                baseUrl = server.url("/").toString(),
                provider = AppActorIdentityTokenProvider { forceRefresh ->
                    if (forceRefresh) "jwt_fresh_redemption" else "jwt_stale_redemption"
                },
                okHttpClient = OkHttpClient.Builder()
                    .addInterceptor { chain ->
                        oneShotFlags += chain.request().body?.isOneShot()
                        chain.proceed(chain.request())
                    }
                    .build(),
            )
            server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":{"code":"UNAUTHORIZED"}}"""))
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody("""{"customerInfo":{"appUserId":"usr_3"},"syncedTransactions":1,"ownershipTransferred":false,"requestId":"req_redeem"}"""),
            )
            val redeem = redemptionClient.postStripeRedemption(
                AppActorStripeRedemptionRequestDTO(appUserId = "usr_3", token = "a".repeat(43)),
            )
            assertEquals("req_redeem", redeem.requestId)
            val redeemReq1 = server.takeRequest()
            val redeemReq2 = server.takeRequest()
            assertEquals("Bearer jwt_stale_redemption", redeemReq1.getHeader("Authorization"))
            assertEquals("Bearer jwt_fresh_redemption", redeemReq2.getHeader("Authorization"))
            assertEquals(redeemReq1.body.readUtf8(), redeemReq2.body.readUtf8())
            assertEquals(listOf(true, true), oneShotFlags)
        }
    }

    @Test
    fun `logIn without newAppUserId omits newAppUserId, sends dual-header JWT, and adopts server appUserId`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val canonicalUserId = "usr_11111111-2222-3333-4444-555555555555"
        var capturedLoginBody: String? = null
        var capturedLoginApiKey: String? = null
        var capturedLoginAuth: String? = null
        AppActor.storeAdapterFactory = { FakeStoreAdapter() }

        TestBackendServer { request ->
            val path = request.path?.substringBefore("?") ?: ""
            when {
                path == "/v1/payment/identify" -> jsonResponse(
                    customerEnvelope(requestId = "req_id", appUserId = "appactor-anon-initial"),
                )
                path == "/v1/payment/login" -> {
                    capturedLoginBody = request.body.readUtf8()
                    capturedLoginApiKey = request.getHeader("X-API-Key")
                    capturedLoginAuth = request.getHeader("Authorization")
                    jsonResponse(loginEnvelope(requestId = "req_jwt_login", appUserId = canonicalUserId))
                }
                path.startsWith("/v1/public/catalog/") -> jsonResponse("""{"data":{}}""")
                path.startsWith("/v1/customers/") -> jsonResponse(
                    customerEnvelope(requestId = "req_cust", appUserId = canonicalUserId),
                )
                else -> jsonResponse("{}", 404)
            }
        }.use { backend ->
            AppActor.configure(
                AppActorConfiguration(
                    context = context,
                    apiKey = "pk_test_jwt",
                    baseUrl = backend.baseUrl,
                    options = testOptionsForLocalBackend(),
                ),
            )

            val missingProviderError = runCatching { AppActor.logInWithIdentityToken() }.exceptionOrNull()
            assertTrue(missingProviderError is AppActorError.InvalidConfiguration)

            AppActor.setIdentityTokenProvider { "jwt_login_token" }
            val info = AppActor.logInWithIdentityToken()

            assertEquals(canonicalUserId, info.appUserId)
            assertEquals(canonicalUserId, AppActor.appUserId)
            assertEquals("pk_test_jwt", capturedLoginApiKey)
            assertEquals("Bearer jwt_login_token", capturedLoginAuth)
            val body = requireNotNull(capturedLoginBody)
            assertTrue(body.contains("currentAppUserId"))
            assertFalse(body.contains("newAppUserId"))
            assertFalse(body.contains("new_app_user_id"))
        }
    }

    @Test
    fun `provider getToken(false) non-IO exception wraps into Network and allows cache fallback`() = runBlocking {
        class FakeFirebaseNetworkException(message: String) : RuntimeException(message)

        MockWebServer().use { server ->
            val failure = FakeFirebaseNetworkException("offline")
            val httpClient = client(
                baseUrl = server.url("/").toString(),
                provider = AppActorIdentityTokenProvider { throw failure },
            )

            val thrown = runCatching { httpClient.getCustomer("usr_offline") }.exceptionOrNull()
            assertTrue(thrown is AppActorBackendException.Network)
            assertEquals(failure, thrown?.cause)
            assertTrue(shouldFallbackToCache(requireNotNull(thrown)))
            assertEquals(0, server.requestCount)
        }

        val context = ApplicationProvider.getApplicationContext<Context>()
        val loginRequests = AtomicInteger(0)
        AppActor.storeAdapterFactory = { FakeStoreAdapter() }
        TestBackendServer { request ->
            val path = request.path?.substringBefore("?") ?: ""
            when {
                path == "/v1/payment/identify" -> jsonResponse(
                    customerEnvelope(requestId = "req_id", appUserId = "appactor-anon-offline"),
                )
                path == "/v1/payment/login" -> {
                    loginRequests.incrementAndGet()
                    jsonResponse(loginEnvelope(requestId = "req_login", appUserId = "usr_x"))
                }
                else -> jsonResponse("""{"data":{}}""")
            }
        }.use { backend ->
            AppActor.configure(
                AppActorConfiguration(
                    context = context,
                    apiKey = "pk_test_jwt_err",
                    baseUrl = backend.baseUrl,
                    options = testOptionsForLocalBackend(),
                ),
            )
            val failure = FakeFirebaseNetworkException("network down")
            AppActor.setIdentityTokenProvider { throw failure }
            val loginError = runCatching { AppActor.logInWithIdentityToken() }.exceptionOrNull()
            assertTrue(loginError is AppActorError.Network)
            assertEquals(failure, loginError?.cause)
            assertEquals(0, loginRequests.get())
        }
    }

    @Test
    fun `zero-arg logIn rejects null or blank token with zero HTTP requests and fetches token once on success`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val loginRequests = AtomicInteger(0)
        val loginFlowTokenCalls = AtomicInteger(0)
        var capturedLoginAuth: String? = null
        val canonicalUserId = "usr_single_fetch"
        AppActor.storeAdapterFactory = { FakeStoreAdapter() }

        TestBackendServer { request ->
            val path = request.path?.substringBefore("?") ?: ""
            when {
                path == "/v1/payment/identify" -> jsonResponse(
                    customerEnvelope(requestId = "req_id", appUserId = "appactor-anon-initial"),
                )
                path == "/v1/payment/login" -> {
                    loginRequests.incrementAndGet()
                    capturedLoginAuth = request.getHeader("Authorization")
                    jsonResponse(loginEnvelope(requestId = "req_jwt_login", appUserId = canonicalUserId))
                }
                else -> jsonResponse("""{"data":{}}""")
            }
        }.use { backend ->
            AppActor.configure(
                AppActorConfiguration(
                    context = context,
                    apiKey = "pk_test_jwt_guard",
                    baseUrl = backend.baseUrl,
                    options = testOptionsForLocalBackend(),
                ),
            )

            AppActor.setIdentityTokenProvider { null }
            assertTrue(runCatching { AppActor.logInWithIdentityToken() }.exceptionOrNull() is AppActorError.InvalidConfiguration)
            assertEquals(0, loginRequests.get())

            AppActor.setIdentityTokenProvider { "   " }
            assertTrue(runCatching { AppActor.logInWithIdentityToken() }.exceptionOrNull() is AppActorError.InvalidConfiguration)
            assertEquals(0, loginRequests.get())

            AppActor.setIdentityTokenProvider { forceRefresh ->
                assertFalse(forceRefresh)
                val isLoginFlow = Throwable().stackTrace.any {
                    it.className.contains("AppActorIdentityRuntime") || it.methodName.contains("login")
                }
                if (isLoginFlow) {
                    loginFlowTokenCalls.incrementAndGet()
                }
                "  jwt_trimmed_once  "
            }
            val info = AppActor.logInWithIdentityToken()
            assertEquals(canonicalUserId, info.appUserId)
            assertEquals("Bearer jwt_trimmed_once", capturedLoginAuth)
            assertEquals(1, loginRequests.get())
            assertEquals(1, loginFlowTokenCalls.get())
        }

        // Direct internal client guard rejects tokenless login without newAppUserId before sending HTTP,
        // and reuses prefetchedIdentityToken without invoking the provider again.
        MockWebServer().use { server ->
            val blankClient = client(
                baseUrl = server.url("/").toString(),
                provider = AppActorIdentityTokenProvider { "  " },
            )
            val err = runCatching {
                blankClient.login(AppActorLoginRequestDTO(currentAppUserId = "anon_1", newAppUserId = null))
            }.exceptionOrNull()
            assertTrue(err is AppActorError.InvalidConfiguration)
            assertEquals(0, server.requestCount)

            val prefetchProviderCalls = AtomicInteger(0)
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody(loginEnvelope(requestId = "req_prefetched", appUserId = canonicalUserId)),
            )
            val prefetchClient = client(
                baseUrl = server.url("/").toString(),
                provider = AppActorIdentityTokenProvider {
                    prefetchProviderCalls.incrementAndGet()
                    "should_not_be_called"
                },
            )
            prefetchClient.login(
                request = AppActorLoginRequestDTO(currentAppUserId = "anon_1", newAppUserId = null),
                prefetchedIdentityToken = "  jwt_prefetched  ",
            )
            val loginReq = server.takeRequest()
            assertEquals("Bearer jwt_prefetched", loginReq.getHeader("Authorization"))
            assertEquals(0, prefetchProviderCalls.get())
        }
    }

    @Test
    fun `AppActorOptions preserves 2-arg and 3-arg constructors and copy overloads`() {
        val provider = AppActorIdentityTokenProvider { "jwt_opt" }
        val platform = AppActorPlatformInfo("flutter", "0.2.0")

        val twoArg = AppActorOptions(AppActorLogLevel.Debug, platform)
        assertEquals(AppActorLogLevel.Debug, twoArg.logLevel)
        assertEquals(platform, twoArg.platformInfo)
        assertNull(twoArg.identityTokenProvider)

        val threeArg = AppActorOptions(AppActorLogLevel.Info, platform, provider)
        assertEquals(provider, threeArg.identityTokenProvider)

        val copiedTwoArg = threeArg.copy(logLevel = AppActorLogLevel.Warn)
        assertEquals(AppActorLogLevel.Warn, copiedTwoArg.logLevel)
        assertEquals(platform, copiedTwoArg.platformInfo)
        assertEquals(provider, copiedTwoArg.identityTokenProvider)

        val copiedTwoArgPositional = threeArg.copy(AppActorLogLevel.Error, null)
        assertEquals(AppActorLogLevel.Error, copiedTwoArgPositional.logLevel)
        assertNull(copiedTwoArgPositional.platformInfo)
        assertEquals(provider, copiedTwoArgPositional.identityTokenProvider)

        val copiedThreeArg = twoArg.copy(AppActorLogLevel.Debug, platform, provider)
        assertEquals(provider, copiedThreeArg.identityTokenProvider)
        assertEquals(
            AppActorOptions(AppActorLogLevel.Debug, platform, provider),
            copiedThreeArg,
        )
        assertFalse(copiedThreeArg.toString().contains("jwt_opt"))
    }

    private fun client(
        baseUrl: String,
        provider: AppActorIdentityTokenProvider?,
        headerMode: AppActorConfiguration.HeaderMode = AppActorConfiguration.HeaderMode.Bearer,
        okHttpClient: OkHttpClient = OkHttpClient(),
    ): AppActorHttpBackendClient {
        val context = ApplicationProvider.getApplicationContext<Context>()
        return AppActorHttpBackendClient(
            configuration = AppActorConfiguration(
                context = context,
                apiKey = "pk_test_123",
                baseUrl = baseUrl,
                headerMode = headerMode,
                options = AppActorConfiguration.Options(
                    verifyResponseSignatures = false,
                    requireResponseSignatures = false,
                    identityTokenProvider = provider,
                ),
            ),
            okHttpClient = okHttpClient,
        )
    }
}
