package com.appactor.android.api

import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.appactor.android.backend.client.AppActorBackendJson
import com.appactor.android.backend.dto.AppActorGoogleReceiptRequestDTO
import com.appactor.android.billing.AppActorStoreAdapter
import com.appactor.android.billing.AppActorStoreProduct
import com.appactor.android.billing.AppActorStorePurchase
import com.appactor.android.billing.AppActorStorePurchaseState
import com.appactor.android.cache.AppActorCacheDiskStore
import com.appactor.android.cache.AppActorETagManager
import com.appactor.android.cache.AppActorOfflineProductCatalog
import com.appactor.android.cache.AppActorOfflineProductCatalogStore
import com.appactor.android.models.AppActorConfiguration
import com.appactor.android.models.AppActorError
import com.appactor.android.models.AppActorLogLevel
import com.appactor.android.models.AppActorProductType
import com.appactor.android.models.AppActorReceiptPipelineEvent
import com.appactor.android.models.AppActorStore
import com.appactor.android.models.AppActorStoreCapability
import com.appactor.android.models.AppActorStorefront
import com.appactor.android.models.appActorGoogleObfuscatedAccountId
import com.appactor.android.models.appActorPublicReceiptId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import okhttp3.mockwebserver.MockResponse
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
class AppActorStartupTests {

    @Before
    fun setUp() {
        resetApiTestState()
    }

    @Test
    fun `configure returns with startup customer offerings store readiness and local app user id available`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val requestedCustomerUserId = AtomicReference<String?>()
        val fakeStoreAdapter = FakeStoreAdapter(
            storefront = AppActorStorefront(
                store = AppActorStore.PlayStore,
                countryCode = "US",
            ),
            capabilities = linkedSetOf(
                AppActorStoreCapability.Purchases,
                AppActorStoreCapability.Subscriptions,
                AppActorStoreCapability.Storefront,
            ),
        )
        AppActor.storeAdapterFactory = { fakeStoreAdapter }

        TestBackendServer { request ->
            when (val path = request.path?.substringBefore("?")) {
                "/v1/payment/offerings" -> jsonResponse(
                    """
                        {
                          "requestId": "req_offerings_startup",
                          "data": {
                            "offerings": [],
                            "productEntitlements": {}
                          }
                        }
                    """.trimIndent(),
                )

                else -> if (path?.startsWith("/v1/customers/") == true) {
                    val appUserId = path.substringAfter("/v1/customers/")
                    requestedCustomerUserId.set(appUserId)
                    customerEnvelope(
                        requestId = "req_customer_startup",
                        appUserId = appUserId,
                    ).let(::jsonResponse)
                } else {
                    jsonResponse("{}", 404)
                }
            }
        }.use { backend ->
            AppActor.configure(
                AppActorConfiguration(
                    context = context,
                    apiKey = "pk_test_123",
                    appUserId = null,
                    baseUrl = backend.baseUrl,
                    options = AppActorConfiguration.Options(
                        verifyResponseSignatures = false,
                        requireResponseSignatures = false,
                    ),
                )
            )

            assertTrue(AppActor.isAnonymous)
            assertTrue(AppActor.appUserId?.startsWith("appactor-anon-") == true)
            assertEquals(fakeStoreAdapter.storefront, AppActor.getStorefront())
            assertEquals(fakeStoreAdapter.capabilities, AppActor.getStoreCapabilities())
            assertTrue(AppActor.canMakePurchases(setOf(AppActorStoreCapability.Purchases)))

            AppActor.awaitBootstrapForTests()
            assertEquals(AppActor.appUserId, AppActor.customerInfo.appUserId)
            assertEquals(AppActor.appUserId, requestedCustomerUserId.get())
        }
    }

    @Test
    fun `configure does not wait for startup offerings enrichment to finish`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val queryStarted = CountDownLatch(1)
        val releaseStartup = CountDownLatch(1)
        val fakeStoreAdapter = FakeStoreAdapter(
            queryProductDetailsStarted = queryStarted,
            releaseQueryProductDetails = releaseStartup,
            resolvedProducts = startupFixtureProducts(),
        )
        AppActor.storeAdapterFactory = { fakeStoreAdapter }

        TestBackendServer { request ->
            val path = request.path.orEmpty().substringBefore("?")
            when {
                path.startsWith("/v1/public/catalog/") && path.endsWith("/offerings") ->
                    jsonResponse(startupOfferingsFixture())
                path.startsWith("/v1/customers/") -> {
                    // Customer refresh runs independently of Play enrichment.
                    releaseStartup.await(15, TimeUnit.SECONDS)
                    val appUserId = path.substringAfter("/v1/customers/")
                    customerEnvelope(
                        requestId = "req_customer_startup_non_blocking",
                        appUserId = appUserId,
                    ).let(::jsonResponse)
                }
                else -> jsonResponse("{}", 404)
            }
        }.use { backend ->
            val configureFinished = CountDownLatch(1)
            val configureError = AtomicReference<Throwable?>()
            Thread {
                try {
                    runBlocking {
                        AppActor.configure(
                            AppActorConfiguration(
                                context = context,
                                apiKey = "pk_test_123",
                                appUserId = "user_android_123",
                                baseUrl = backend.baseUrl,
                                options = testOptionsForLocalBackend(),
                            )
                        )
                    }
                } catch (throwable: Throwable) {
                    configureError.set(throwable)
                } finally {
                    configureFinished.countDown()
                }
            }.start()

            try {
                assertTrue(queryStarted.await(5, TimeUnit.SECONDS))
                assertTrue(configureFinished.await(5, TimeUnit.SECONDS))
                configureError.get()?.let { throw AssertionError("configure failed", it) }
                assertEquals("user_android_123", AppActor.appUserId)
                assertNull(AppActor.customerInfo.appUserId)
                assertNull(AppActor.cachedOfferings)
            } finally {
                releaseStartup.countDown()
            }
            withTimeout(5_000L) {
                while (AppActor.cachedOfferings == null) {
                    kotlinx.coroutines.delay(10)
                }
            }
            AppActor.awaitBootstrapForTests()
            assertEquals(AppActor.appUserId, AppActor.customerInfo.appUserId)
        }
    }

    @Test
    fun `configure does not wait for startup offerings api warmup to finish`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val offeringsRequested = CountDownLatch(1)
        val releaseOfferings = CountDownLatch(1)
        val customerRequested = CountDownLatch(1)
        val fakeStoreAdapter = FakeStoreAdapter(
            resolvedProducts = startupFixtureProducts(),
        )
        AppActor.storeAdapterFactory = { fakeStoreAdapter }

        TestBackendServer { request ->
            when (val path = request.path?.substringBefore("?")) {
                "/v1/payment/offerings" -> {
                    offeringsRequested.countDown()
                    releaseOfferings.await(5, TimeUnit.SECONDS)
                    jsonResponse(startupOfferingsFixture())
                }

                else -> if (path?.startsWith("/v1/customers/") == true) {
                    val appUserId = path.substringAfter("/v1/customers/")
                    customerRequested.countDown()
                    customerEnvelope(
                        requestId = "req_customer_startup_offer_warmup",
                        appUserId = appUserId,
                    ).let(::jsonResponse)
                } else {
                    jsonResponse("{}", 404)
                }
            }
        }.use { backend ->
            val configureFinished = CountDownLatch(1)
            val configureError = AtomicReference<Throwable?>()
            Thread {
                try {
                    runBlocking {
                        AppActor.configure(
                            AppActorConfiguration(
                                context = context,
                                apiKey = "pk_test_123",
                                appUserId = "user_android_123",
                                baseUrl = backend.baseUrl,
                                options = testOptionsForLocalBackend(),
                            )
                        )
                    }
                } catch (throwable: Throwable) {
                    configureError.set(throwable)
                } finally {
                    configureFinished.countDown()
                }
            }.start()

            assertTrue(offeringsRequested.await(5, TimeUnit.SECONDS))
            assertTrue(customerRequested.await(5, TimeUnit.SECONDS))
            assertTrue(configureFinished.await(5, TimeUnit.SECONDS))
            configureError.get()?.let { throw AssertionError("configure failed", it) }

            assertEquals("user_android_123", AppActor.appUserId)
            assertNull(AppActor.customerInfo.appUserId)
            assertNull(AppActor.cachedOfferings)

            releaseOfferings.countDown()
            withTimeout(5_000L) {
                while (AppActor.cachedOfferings == null) {
                    kotlinx.coroutines.delay(10)
                }
            }
            AppActor.awaitBootstrapForTests()
            assertEquals(AppActor.appUserId, AppActor.customerInfo.appUserId)
        }
    }

    @Test
    fun `receipt pipeline callback can be installed before configure`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val callback: (com.appactor.android.models.AppActorReceiptPipelineEvent) -> Unit = { }
        val fakeStoreAdapter = FakeStoreAdapter()
        AppActor.storeAdapterFactory = { fakeStoreAdapter }

        AppActor.onReceiptPipelineEvent = callback

        assertTrue(AppActor.onReceiptPipelineEvent === callback)

        TestBackendServer { request ->
            when (val path = request.path?.substringBefore("?")) {
                "/v1/payment/offerings" -> jsonResponse(
                    """
                        {
                          "requestId": "req_offerings_callback_startup",
                          "data": {
                            "offerings": [],
                            "productEntitlements": {}
                          }
                        }
                    """.trimIndent(),
                )

                else -> if (path?.startsWith("/v1/customers/") == true) {
                    val appUserId = path.substringAfter("/v1/customers/")
                    customerEnvelope(
                        requestId = "req_customer_callback_startup",
                        appUserId = appUserId,
                    ).let(::jsonResponse)
                } else {
                    jsonResponse("{}", 404)
                }
            }
        }.use { backend ->
            AppActor.configure(
                AppActorConfiguration(
                    context = context,
                    apiKey = "pk_test_123",
                    appUserId = null,
                    baseUrl = backend.baseUrl,
                    options = testOptionsForLocalBackend(),
                )
            )
        }

        assertTrue(AppActor.onReceiptPipelineEvent === callback)
    }

    @Test
    fun `customer info callback survives reset and fires again after reconfigure`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val deliveredUserIds = ConcurrentHashMap.newKeySet<String>()
        val callbackLatch = CountDownLatch(1)
        val fakeStoreAdapter = FakeStoreAdapter()
        AppActor.storeAdapterFactory = { fakeStoreAdapter }

        AppActor.onCustomerInfoChanged = { info ->
            val appUserId = info.appUserId
            if (appUserId == "user_reset_b" && deliveredUserIds.add(appUserId)) {
                callbackLatch.countDown()
            }
        }

        TestBackendServer { request ->
            when (val path = request.path?.substringBefore("?")) {
                "/v1/payment/offerings" -> jsonResponse(
                    """
                        {
                          "requestId": "req_offerings_callback_reconfigure",
                          "data": {
                            "offerings": [],
                            "productEntitlements": {}
                          }
                        }
                    """.trimIndent(),
                )

                else -> if (path?.startsWith("/v1/customers/") == true) {
                    val appUserId = path.substringAfter("/v1/customers/")
                    customerEnvelope(
                        requestId = "req_customer_callback_reconfigure_$appUserId",
                        appUserId = appUserId,
                    ).let(::jsonResponse)
                } else {
                    jsonResponse("{}", 404)
                }
            }
        }.use { backend ->
            AppActor.configure(
                AppActorConfiguration(
                    context = context,
                    apiKey = "pk_test_123",
                    appUserId = "user_reset_a",
                    baseUrl = backend.baseUrl,
                    options = testOptionsForLocalBackend(),
                )
            )

            AppActor.reset()

            AppActor.configure(
                AppActorConfiguration(
                    context = context,
                    apiKey = "pk_test_123",
                    appUserId = "user_reset_b",
                    baseUrl = backend.baseUrl,
                    options = testOptionsForLocalBackend(),
                )
            )
            assertTrue(awaitMainThreadCallback(callbackLatch))
        }

        assertTrue(deliveredUserIds.contains("user_reset_b"))
    }

    @Test
    fun `fallback offerings set before configure are still served after reset`() = runBlocking {
        AppActor.setFallbackOfferings(startupOfferingsFixture().toByteArray())

        offlineOfferingsBackend().use { backend ->
            backend.configure("user_fallback_a")
            AppActor.reset()
            backend.configure("user_fallback_b")

            assertEquals("off_main_android", AppActor.offerings().current?.id)
        }
    }

    @Test
    fun `fallback offerings set after configure are still served after reset`() = runBlocking {
        offlineOfferingsBackend().use { backend ->
            backend.configure("user_fallback_a")
            startupOfferingsFixture().byteInputStream().use { AppActor.setFallbackOfferings(it) }
            AppActor.reset()
            backend.configure("user_fallback_b")

            assertEquals("off_main_android", AppActor.offerings().current?.id)
        }
    }

    @Test
    fun `a fallback file holding only the data object is served`() = runBlocking {
        // The endpoint body's data object, the shape iOS took first: one file serves both platforms.
        val dataObject = AppActorBackendJson.instance.parseToJsonElement(startupOfferingsFixture())
            .jsonObject.getValue("data")
        val file = java.io.File.createTempFile("offerings", ".json")
        try {
            file.writeText(dataObject.toString())
            AppActor.setFallbackOfferings(file)
        } finally {
            file.delete()
        }

        offlineOfferingsBackend().use { backend ->
            backend.configure("user_fallback_data")

            assertEquals("off_main_android", AppActor.offerings().current?.id)
        }
    }

    @Test
    fun `fallback read and decode failures use the same error`() {
        val missing = java.io.File.createTempFile("missing", ".json")
        assertTrue(missing.delete())
        val readFailure = runCatching { AppActor.setFallbackOfferings(missing) }.exceptionOrNull()
        assertTrue(readFailure is AppActorError.Decoding)
        val decodeFailure = runCatching { AppActor.setFallbackOfferings("{}".byteInputStream()) }.exceptionOrNull()
        assertTrue(decodeFailure is AppActorError.Decoding)
    }

    @Test
    fun `a fallback file without offerings is a decoding error`() {
        listOf("{}", """{"data":{}}""", """{"requestId":"req_1","currentOffering":null}""").forEach { json ->
            val error = runCatching { AppActor.setFallbackOfferings(json.toByteArray()) }.exceptionOrNull()

            assertTrue(json, error is AppActorError.Decoding)
        }
    }

    @Test
    fun `queued receipt callback from a previous runtime is dropped after reset`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val callbackLatch = CountDownLatch(1)

        AppActor.onReceiptPipelineEvent = {
            callbackLatch.countDown()
        }

        stubBackend().use { backend ->
            AppActor.configure(
                AppActorConfiguration(
                    context = context,
                    apiKey = "pk_test_123",
                    appUserId = "user_runtime_a",
                    baseUrl = backend.baseUrl,
                    options = testOptionsForLocalBackend(),
                )
            )

            val publishMethod = AppActor::class.java.getDeclaredMethod(
                "publishReceiptPipelineEvent",
                java.lang.Long.TYPE,
                AppActorReceiptPipelineEvent::class.java,
            ).apply {
                isAccessible = true
            }

            shadowOf(Looper.getMainLooper()).pause()
            Thread {
                publishMethod.invoke(
                    AppActor,
                    currentRuntimeSessionId(),
                    AppActorReceiptPipelineEvent.RetryScheduled(
                        key = appActorPublicReceiptId("raw_receipt_key_runtime_a"),
                        productId = "com.appactor.pro.monthly",
                        retryCount = 1,
                        nextRetryAtMillis = 1_234L,
                        errorCode = "NETWORK_TIMEOUT",
                        appUserId = "user_runtime_a",
                    ),
                )
            }.apply {
                start()
                join()
            }

            AppActor.reset()
            assertFalse(awaitMainThreadCallback(callbackLatch, timeoutMillis = 500L))
        }
    }

    @Test
    fun `configure returns immediately while startup purchase sync finishes asynchronously`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val purchaseSyncCalls = AtomicInteger(0)
        val syncStarted = CountDownLatch(1)
        val releaseSync = CountDownLatch(1)
        val fakeStoreAdapter = FakeStoreAdapter(
            activePurchases = listOf(
                com.appactor.android.billing.AppActorStorePurchase(
                    productId = "com.appactor.pro.monthly",
                    productType = com.appactor.android.models.AppActorProductType.Subscription,
                    purchaseToken = "token_startup_sync_blocked",
                    orderId = "GPA.startup.blocked.1234",
                    purchaseTimeMillis = 1_710_000_000_000,
                    purchaseState = com.appactor.android.billing.AppActorStorePurchaseState.Purchased,
                    basePlanId = "monthly001",
                    offerId = "intro7d",
                    isAcknowledged = false,
                    isAutoRenewing = true,
                    rawPurchaseData = "{\"purchaseToken\":\"token_startup_sync_blocked\"}",
                    purchaseSignature = "signature_startup_sync_blocked",
                )
            ),
        )
        AppActor.storeAdapterFactory = { fakeStoreAdapter }

        TestBackendServer { request ->
            when (request.path?.substringBefore("?")) {
                "/v1/payment/sync/google" -> {
                    purchaseSyncCalls.incrementAndGet()
                    syncStarted.countDown()
                    releaseSync.await(5, TimeUnit.SECONDS)
                    jsonResponse(
                        """
                            {
                              "requestId": "req_sync_default_startup",
                              "appUserId": "user_android_123",
                              "customer": {
                                "entitlements": {},
                                "subscriptions": {},
                                "nonSubscriptions": {}
                              },
                              "syncedCount": 1,
                              "transferred": false,
                              "results": [
                                {
                                  "purchaseToken": "token_startup_sync_blocked",
                                  "productId": "com.appactor.pro.monthly",
                                  "basePlanId": "monthly001",
                                  "offerId": "intro7d",
                                  "status": "synced"
                                }
                              ]
                            }
                        """.trimIndent(),
                    )
                }

                "/v1/payment/offerings" -> jsonResponse(
                    """
                        {
                          "requestId": "req_offerings_default_startup",
                          "data": {
                            "offerings": [],
                            "productEntitlements": {}
                          }
                        }
                    """.trimIndent(),
                )

                "/v1/customers/user_android_123" -> jsonResponse(
                    customerEnvelope(
                        requestId = "req_customer_default_startup",
                        appUserId = "user_android_123",
                    ),
                )

                else -> jsonResponse("{}", 404)
            }
        }.use { backend ->
            AppActor.configure(
                AppActorConfiguration(
                    context = context,
                    apiKey = "pk_test_123",
                    appUserId = "user_android_123",
                    baseUrl = backend.baseUrl,
                    options = AppActorConfiguration.Options(
                        verifyResponseSignatures = false,
                        requireResponseSignatures = false,
                    ),
                )
            )

            // configure() returns non-blocking without waiting for startup network sync.
            assertEquals("user_android_123", AppActor.appUserId)
            assertTrue(syncStarted.await(5, TimeUnit.SECONDS))
            releaseSync.countDown()
            assertEquals(1, purchaseSyncCalls.get())
        }
    }

    @Test
    fun `startup purchase sync uses local app user id before posting receipts`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val receiptPosted = CountDownLatch(1)
        val postedAppUserId = AtomicReference<String?>()
        val calls = java.util.concurrent.CopyOnWriteArrayList<String>()
        com.appactor.android.storage.AppActorSharedPrefsAttributeQueueStore(context, "pk_test_123").save(
            "local_user_123",
            com.appactor.android.storage.AppActorQueuedAttributeMutation(
                attributes = mapOf("tier" to JsonPrimitive("gold")),
            ),
        )
        val fakeStoreAdapter = FakeStoreAdapter(
            activePurchases = listOf(
                com.appactor.android.billing.AppActorStorePurchase(
                    productId = "com.appactor.pro.monthly",
                    productType = com.appactor.android.models.AppActorProductType.Subscription,
                    purchaseToken = "token_startup_sync_123",
                    orderId = "GPA.startup.1234",
                    purchaseTimeMillis = 1_710_000_000_000,
                    purchaseState = com.appactor.android.billing.AppActorStorePurchaseState.Purchased,
                    basePlanId = "monthly001",
                    offerId = "intro7d",
                    isAcknowledged = false,
                    isAutoRenewing = true,
                    rawPurchaseData = "{\"purchaseToken\":\"token_startup_sync_123\"}",
                    purchaseSignature = "signature_startup_sync_123",
                )
            ),
        )
        AppActor.storeAdapterFactory = { fakeStoreAdapter }

        TestBackendServer { request ->
            when (request.path?.substringBefore("?")) {
                "/v1/payment/users/local_user_123/attributes" -> {
                    val body = request.body.readUtf8()
                    calls += if (body.contains("\"tier\":\"gold\"")) "attributes" else "profile"
                    MockResponse().setResponseCode(204)
                }
                "/v1/payment/receipts/google" -> {
                    calls += "receipt"
                    val payload = AppActorBackendJson.instance.decodeFromString<AppActorGoogleReceiptRequestDTO>(
                        request.body.readUtf8()
                    )
                    postedAppUserId.set(payload.appUserId)
                    receiptPosted.countDown()
                    jsonResponse(
                        googleReceiptEnvelope(
                            requestId = "req_receipt_sync_order",
                            appUserId = "local_user_123",
                        ),
                    )
                }

                "/v1/payment/offerings" -> jsonResponse(
                    """
                        {
                          "requestId": "req_offerings_sync_order",
                          "data": {
                            "offerings": [],
                            "productEntitlements": {}
                          }
                        }
                    """.trimIndent(),
                )

                "/v1/customers/local_user_123" -> jsonResponse(
                    customerEnvelope(
                        requestId = "req_customer_sync_order",
                        appUserId = "local_user_123",
                    ),
                )

                else -> jsonResponse("{}", 404)
            }
        }.use { backend ->
            AppActor.configure(
                AppActorConfiguration(
                    context = context,
                    apiKey = "pk_test_123",
                    appUserId = "local_user_123",
                    baseUrl = backend.baseUrl,
                    options = AppActorConfiguration.Options(
                        verifyResponseSignatures = false,
                        requireResponseSignatures = false,
                    ),
                )
            )

            assertTrue(receiptPosted.await(5, TimeUnit.SECONDS))
            assertEquals("local_user_123", postedAppUserId.get())
            assertEquals(listOf("attributes", "receipt"), calls.toList())
        }
    }

    /**
     * A backend whose offerings always fail over to the cache: a 304 to a request without an ETag
     * is refused at once, where a 5xx would be retried for seconds.
     */
    private fun offlineOfferingsBackend(): TestBackendServer {
        val fakeStoreAdapter = FakeStoreAdapter(resolvedProducts = startupFixtureProducts())
        AppActor.storeAdapterFactory = { fakeStoreAdapter }
        return TestBackendServer { request ->
            val path = request.path?.substringBefore("?").orEmpty()
            when {
                path == "/v1/payment/offerings" -> MockResponse().setResponseCode(304)
                path.startsWith("/v1/customers/") -> jsonResponse(
                    customerEnvelope(
                        requestId = "req_customer_fallback",
                        appUserId = path.substringAfter("/v1/customers/"),
                    ),
                )
                else -> jsonResponse("{}", 404)
            }
        }
    }

    @Test
    fun automaticProfileContextIgnoresIabTcfPreferencesAndSendsCoreDeviceContext() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = context.getSharedPreferences(context.packageName + "_preferences", Context.MODE_PRIVATE)
        val key = "IABTCF_TCString"
        val received = java.util.concurrent.CopyOnWriteArrayList<JSONObject>()
        AppActor.storeAdapterFactory = { FakeStoreAdapter() }
        prefs.edit().putString(key, "CO.test").commit()
        try {
            TestBackendServer { request ->
                when (request.path?.substringBefore("?")) {
                    "/v1/customers/profile_only" -> jsonResponse(customerEnvelope("customer", "profile_only"))
                    "/v1/payment/users/profile_only/attributes" -> {
                        received.add(JSONObject(request.body.readUtf8()).getJSONObject("attributes"))
                        MockResponse().setResponseCode(204)
                    }
                    else -> jsonResponse("{}", 404)
                }
            }.use { backend ->
                backend.configure("profile_only")
                AppActor.awaitBootstrapForTests()
                val profile = received.single()
                assertFalse(profile.has("\$tcString"))
                assertFalse(profile.has("\$adUserData"))
                assertFalse(profile.has("\$adPersonalization"))
                assertFalse(profile.has("\$limitAdTracking"))
                assertEquals(android.os.Build.VERSION.SDK_INT.toString(), profile.get("\$osApiLevel"))
                val info = context.packageManager.getPackageInfo(context.packageName, 0)
                assertEquals(androidx.core.content.pm.PackageInfoCompat.getLongVersionCode(info).toString(), profile.get("\$appBuild"))
            }
        } finally {
            prefs.edit().remove(key).commit()
        }
    }

    @Test
    fun `cold start getCustomerInfo deduplicates with in-flight bootstrap then refreshes afterward`() = runBlocking {
        val userId = "user_dedup"
        val customerGetCount = AtomicInteger(0)
        val firstGetStarted = CountDownLatch(1)
        val releaseFirstGet = CountDownLatch(1)
        AppActor.storeAdapterFactory = { FakeStoreAdapter() }

        TestBackendServer { request ->
            val path = request.path?.substringBefore("?").orEmpty()
            when {
                path == "/v1/customers/$userId" -> {
                    val callIndex = customerGetCount.incrementAndGet()
                    if (callIndex == 1) {
                        firstGetStarted.countDown()
                        releaseFirstGet.await(5, TimeUnit.SECONDS)
                    }
                    jsonResponse(customerEnvelope("req_customer_$callIndex", userId))
                }
                path.endsWith("/offerings") -> jsonResponse(
                    """{"requestId":"req_off","data":{"offerings":[],"productEntitlements":{}}}"""
                )
                else -> jsonResponse("{}", 404)
            }
        }.use { backend ->
            backend.configure(userId)
            assertTrue(firstGetStarted.await(5, TimeUnit.SECONDS))

            val deferred = async(Dispatchers.Default) { AppActor.getCustomerInfo() }
            delay(50)
            releaseFirstGet.countDown()

            val info = withTimeout(5_000L) { deferred.await() }
            assertEquals(userId, info.appUserId)
            assertEquals(1, customerGetCount.get())

            AppActor.awaitBootstrapForTests()
            AppActor.getCustomerInfo()
            assertEquals(2, customerGetCount.get())

            AppActor.getCustomerInfo(forceRefresh = true)
            assertEquals(3, customerGetCount.get())
        }
    }

    @Test
    fun `cold start getCustomerInfo does not reuse bootstrap refresh after logIn switches user`() = runBlocking {
        val userA = "user_dedup_a"
        val userB = "user_dedup_b"
        val userAGetStarted = CountDownLatch(1)
        val releaseUserAGet = CountDownLatch(1)
        val userBGetCount = AtomicInteger(0)
        AppActor.storeAdapterFactory = { FakeStoreAdapter() }

        TestBackendServer { request ->
            val path = request.path?.substringBefore("?").orEmpty()
            when {
                path == "/v1/customers/$userA" -> {
                    userAGetStarted.countDown()
                    releaseUserAGet.await(5, TimeUnit.SECONDS)
                    jsonResponse(customerEnvelope("req_customer_a", userA))
                }
                path == "/v1/customers/$userB" -> {
                    userBGetCount.incrementAndGet()
                    jsonResponse(customerEnvelope("req_customer_b", userB))
                }
                path == "/v1/payment/users/login" || path == "/v1/auth/login" || path.endsWith("/login") ->
                    jsonResponse(loginEnvelope("req_login_b", userB))
                path.endsWith("/offerings") -> jsonResponse(
                    """{"requestId":"req_off","data":{"offerings":[],"productEntitlements":{}}}"""
                )
                else -> jsonResponse("{}", 404)
            }
        }.use { backend ->
            backend.configure(userA)
            assertTrue(userAGetStarted.await(5, TimeUnit.SECONDS))

            val infoDeferred = async(Dispatchers.Default) { AppActor.getCustomerInfo() }
            delay(50)
            val loginDeferred = async(Dispatchers.Default) { AppActor.logIn(userB) }
            delay(50)
            releaseUserAGet.countDown()

            val loggedIn = withTimeout(5_000L) { loginDeferred.await() }
            assertEquals(userB, loggedIn.appUserId)

            val fetched = withTimeout(5_000L) { infoDeferred.await() }
            assertEquals(userB, fetched.appUserId)
            assertTrue(userBGetCount.get() >= 1)
        }
    }

    @Test
    fun `cold start shares successful queryActivePurchases scan with offline seed`() = runBlocking {
        val userId = "user_shared_scan"
        seedOfflineCatalogForPro(userId)
        val queryCount = AtomicInteger(0)
        val purchase = acknowledgedProPurchase(userId, "tok_shared_scan")
        val delegate = FakeStoreAdapter(activePurchases = listOf(purchase))
        AppActor.storeAdapterFactory = {
            object : AppActorStoreAdapter by delegate {
                override suspend fun queryActivePurchases(): List<AppActorStorePurchase> {
                    queryCount.incrementAndGet()
                    return delegate.queryActivePurchases()
                }
            }
        }

        TestBackendServer { request ->
            val path = request.path?.substringBefore("?").orEmpty()
            when {
                path.endsWith("/offerings") -> jsonResponse("""{"error":{"code":"unavailable","message":"down"}}""", 503)
                path == "/v1/payment/sync/google" -> jsonResponse("""{"error":{"code":"unavailable","message":"down"}}""", 503)
                path == "/v1/customers/$userId" -> jsonResponse("""{"error":{"code":"unavailable","message":"down"}}""", 503)
                else -> jsonResponse("{}", 404)
            }
        }.use { backend ->
            backend.configure(userId)
            AppActor.awaitBootstrapForTests()

            assertEquals(1, queryCount.get())
            assertTrue(AppActor.customerInfo.isComputedOffline)
            assertTrue(AppActor.customerInfo.entitlements["premium"]?.isActive == true)
        }
    }

    @Test
    fun `cold start does not cache failed queryActivePurchases scan and retries in offline seed`() = runBlocking {
        val userId = "user_failed_scan"
        seedOfflineCatalogForPro(userId)
        val queryCount = AtomicInteger(0)
        val purchase = acknowledgedProPurchase(userId, "tok_failed_scan")
        val delegate = FakeStoreAdapter(activePurchases = listOf(purchase))
        AppActor.storeAdapterFactory = {
            object : AppActorStoreAdapter by delegate {
                override suspend fun queryActivePurchases(): List<AppActorStorePurchase> {
                    if (queryCount.incrementAndGet() == 1) {
                        throw IllegalStateException("Play temporarily unavailable")
                    }
                    return delegate.queryActivePurchases()
                }
            }
        }

        TestBackendServer { request ->
            val path = request.path?.substringBefore("?").orEmpty()
            when {
                path.endsWith("/offerings") -> jsonResponse("""{"error":{"code":"unavailable","message":"down"}}""", 503)
                path == "/v1/payment/sync/google" -> jsonResponse("""{"error":{"code":"unavailable","message":"down"}}""", 503)
                path == "/v1/customers/$userId" -> jsonResponse("""{"error":{"code":"unavailable","message":"down"}}""", 503)
                else -> jsonResponse("{}", 404)
            }
        }.use { backend ->
            backend.configure(userId)
            AppActor.awaitBootstrapForTests()

            assertEquals(2, queryCount.get())
            assertTrue(AppActor.customerInfo.isComputedOffline)
            assertTrue(AppActor.customerInfo.entitlements["premium"]?.isActive == true)
        }
    }

    @Test
    fun `cold start emits separate paywall and customer milestones waiting for play prices`() = runBlocking {
        val userId = "user_startup_milestones"
        val playStarted = CountDownLatch(1)
        val releasePlay = CountDownLatch(1)
        val events = CopyOnWriteArrayList<String>()
        AppActor.setLogLevel(AppActorLogLevel.Info)
        AppActor.setLogHandler { _, message, _, _ ->
            if (message.startsWith("startup_")) {
                events += message
            }
        }
        AppActor.storeAdapterFactory = {
            FakeStoreAdapter(
                queryProductDetailsStarted = playStarted,
                releaseQueryProductDetails = releasePlay,
                resolvedProducts = startupFixtureProducts(),
            )
        }

        try {
            TestBackendServer { request ->
                val path = request.path?.substringBefore("?").orEmpty()
                when {
                    path.endsWith("/offerings") -> jsonResponse(startupOfferingsFixture())
                    path == "/v1/customers/$userId" -> jsonResponse(customerEnvelope("req_cust", userId))
                    else -> jsonResponse("{}", 404)
                }
            }.use { backend ->
                backend.configure(userId)
                assertTrue(playStarted.await(5, TimeUnit.SECONDS))
                withTimeout(5_000L) {
                    while (events.none { it.startsWith("startup_phase_experiments:") }) {
                        delay(10)
                    }
                }
                assertTrue(events.none { it.startsWith("startup_first_usable_paywall:") })

                releasePlay.countDown()
                AppActor.awaitBootstrapForTests()
                withTimeout(5_000L) {
                    while (
                        events.none { it.startsWith("startup_first_usable_paywall:") } ||
                        events.none { it.startsWith("startup_first_reliable_customer:") } ||
                        events.none { it.startsWith("startup_phase_play_prices:") }
                    ) {
                        delay(10)
                    }
                }

                val parsed = events.associateBy(
                    keySelector = { it.substringBefore(":") },
                    valueTransform = { line ->
                        line.substringAfter("attributes=", "")
                            .split(",")
                            .filter { it.contains("=") }
                            .associate { it.substringBefore("=") to it.substringAfter("=") }
                    },
                )
                assertTrue(parsed.getValue("startup_phase_offerings").getValue("duration_ms").toLong() >= 0L)
                assertTrue(parsed.getValue("startup_phase_offerings").getValue("since_start_ms").toLong() >= 0L)
                assertTrue(parsed.getValue("startup_phase_play_prices").getValue("duration_ms").toLong() >= 0L)
                assertTrue(parsed.getValue("startup_phase_play_prices").getValue("since_start_ms").toLong() >= 0L)
                assertTrue(parsed.getValue("startup_phase_experiments").getValue("duration_ms").toLong() >= 0L)
                assertTrue(parsed.getValue("startup_phase_experiments").getValue("since_start_ms").toLong() >= 0L)
                assertTrue(parsed.getValue("startup_first_usable_paywall").getValue("since_start_ms").toLong() >= 0L)
                assertTrue(parsed.getValue("startup_first_reliable_customer").getValue("since_start_ms").toLong() >= 0L)
            }
        } finally {
            releasePlay.countDown()
            AppActor.setLogHandler(null)
            AppActor.setLogLevel(AppActorLogLevel.Info)
        }
    }

    private fun seedOfflineCatalogForPro(userId: String) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val baseConfig = AppActorConfiguration(context, "pk_test_123", userId)
        val eTagManager = AppActorETagManager(
            AppActorCacheDiskStore(context, File(baseConfig.storageDirectory, "http-cache")),
        )
        AppActorOfflineProductCatalogStore(eTagManager).save(
            AppActorOfflineProductCatalog(
                productEntitlements = mapOf("android:com.appactor.pro.monthly:monthly001" to listOf("premium")),
            ),
        )
    }

    private fun acknowledgedProPurchase(
        userId: String,
        purchaseToken: String,
    ): AppActorStorePurchase = AppActorStorePurchase(
        productId = "com.appactor.pro.monthly",
        productType = AppActorProductType.Subscription,
        purchaseToken = purchaseToken,
        purchaseTimeMillis = 1_735_690_000_000L,
        purchaseState = AppActorStorePurchaseState.Purchased,
        basePlanId = "monthly001",
        isAcknowledged = true,
        isAutoRenewing = true,
        obfuscatedAccountId = appActorGoogleObfuscatedAccountId(userId),
    )

    private suspend fun TestBackendServer.configure(appUserId: String) {
        AppActor.configure(
            AppActorConfiguration(
                context = ApplicationProvider.getApplicationContext<Context>(),
                apiKey = "pk_test_123",
                appUserId = appUserId,
                baseUrl = baseUrl,
                options = testOptionsForLocalBackend(),
            )
        )
    }

    /** The Play products of offerings_android_sample.json, so its packages survive enrichment. */
    private fun startupFixtureProducts(): List<AppActorStoreProduct> = listOf(
        AppActorStoreProduct(
            productId = "com.appactor.pro.monthly",
            productType = AppActorProductType.Subscription,
            basePlanId = "monthly001",
            offerId = "intro7d",
            localizedPrice = "$4.99",
        ),
        AppActorStoreProduct(
            productId = "com.appactor.coins.100",
            productType = AppActorProductType.Consumable,
            localizedPrice = "$1.99",
        ),
    )

    private fun startupOfferingsFixture(): String {
        return requireNotNull(
            javaClass.classLoader?.getResource("fixtures/backend/offerings_android_sample.json")
        ).readText()
    }
}
