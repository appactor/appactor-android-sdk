package com.appactor.android.api

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.appactor.android.backend.client.AppActorBackendException
import com.appactor.android.backend.client.AppActorBackendJson
import com.appactor.android.backend.dto.AppActorStripeRedemptionRequestDTO
import com.appactor.android.models.AppActorBridgeError
import com.appactor.android.models.AppActorConfiguration
import com.appactor.android.models.AppActorError
import com.appactor.android.models.AppActorWebPurchaseRedemption
import com.appactor.android.models.AppActorWebPurchaseRedemptionResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.Base64
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
class AppActorWebPurchaseRedemptionApiTests {

    private val token = "t".repeat(43)
    private val base64Url43 = Regex("^[A-Za-z0-9_-]{43}$")

    @Before
    fun setUp() {
        resetApiTestState()
        AppActor.storeAdapterFactory = { FakeStoreAdapter() }
    }

    @Test
    fun `identity transition during redeemWebPurchase sends only one POST and does not publish stale customer info`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val postStarted = CountDownLatch(1)
        val releasePost = CountDownLatch(1)
        val redemptionPosts = Collections.synchronizedList(mutableListOf<AppActorStripeRedemptionRequestDTO>())
        val customerGetCount = AtomicInteger(0)

        TestBackendServer { request ->
            val path = request.path?.substringBefore("?") ?: ""
            when (path) {
                "/v1/payment/identify" -> jsonResponse(customerEnvelope(requestId = "req_id", appUserId = "user_a"))
                "/v1/payment/offerings" -> jsonResponse("""{"requestId":"req_off","data":{"offerings":[],"productEntitlements":{}}}""")
                "/v1/payment/login" -> jsonResponse(loginEnvelope(requestId = "req_login", appUserId = "user_b"))
                "/v1/payment/redemptions/stripe" -> {
                    val body = AppActorBackendJson.instance.decodeFromString(
                        AppActorStripeRedemptionRequestDTO.serializer(),
                        request.body.readUtf8(),
                    )
                    redemptionPosts += body
                    postStarted.countDown()
                    releasePost.await(5, TimeUnit.SECONDS)
                    jsonResponse(
                        """
                        {
                          "customerInfo": {
                            "appUserId": "user_a",
                            "managementUrl": "https://stale.example/user_a",
                            "entitlements": {
                              "pro": { "isActive": true, "store": "stripe", "productId": "pro_monthly" }
                            },
                            "subscriptions": {},
                            "nonSubscriptions": {}
                          },
                          "syncedTransactions": 1,
                          "ownershipTransferred": false,
                          "requestId": "req_redeem"
                        }
                        """.trimIndent(),
                    )
                }
                "/v1/customers/user_a" -> {
                    customerGetCount.incrementAndGet()
                    jsonResponse(customerEnvelope(requestId = "req_cust_a", appUserId = "user_a", managementUrl = "https://stale.example/user_a"))
                }
                "/v1/customers/user_b" -> jsonResponse(customerEnvelope(requestId = "req_cust_b", appUserId = "user_b"))
                else -> jsonResponse("""{"error":{"code":"NOT_FOUND"}}""", statusCode = 404)
            }
        }.use { server ->
            AppActor.configure(
                AppActorConfiguration(
                    context = context,
                    apiKey = "pk_test_redeem_race",
                    appUserId = "user_a",
                    baseUrl = server.baseUrl,
                    options = testOptionsForLocalBackend(),
                ),
            )
            AppActor.awaitBootstrapForTests()
            customerGetCount.set(0)

            val redemption = requireNotNull(AppActorWebPurchaseRedemption.fromToken(token))
            val result = coroutineScope {
                val redeemJob = async(Dispatchers.IO) { AppActor.redeemWebPurchase(redemption) }
                assertTrue(postStarted.await(5, TimeUnit.SECONDS))
                AppActor.logIn("user_b")
                releasePost.countDown()
                redeemJob.await()
            }

            assertEquals(1, redemptionPosts.size)
            assertEquals("user_a", redemptionPosts.single().appUserId)
            assertEquals(0, customerGetCount.get())
            assertTrue(result is AppActorWebPurchaseRedemptionResult.Error)
            assertTrue((result as AppActorWebPurchaseRedemptionResult.Error).error is AppActorError.Network)
            assertEquals("user_b", AppActor.customerInfo.appUserId)
            assertNull(AppActor.customerInfo.managementUrl)
            assertTrue(AppActor.customerInfo.activeEntitlementKeys.isEmpty())
        }
    }

    @Test
    fun `redeemWebPurchase maps expired, invalid token, already owned, 422, and 403 responses`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val queuedResponses = Collections.synchronizedList(
            mutableListOf(
                404 to """{"error":{"code":"redemption_token_expired","message":"Expired"},"requestId":"r_exp"}""",
                404 to """{"error":{"code":"NOT_FOUND","message":"Missing"},"requestId":"r_nf"}""",
                404 to """{}""",
                409 to """{"error":{"code":"already_owned","message":"Owned"},"requestId":"r_ao"}""",
                422 to """{"error":{"code":"stripe_purchase_not_found","message":"Not found"},"requestId":"r_422"}""",
                403 to """{"error":{"code":"stripe_permission_denied","message":"Denied"},"requestId":"r_403"}""",
            ),
        )

        TestBackendServer { request ->
            val path = request.path?.substringBefore("?") ?: ""
            when (path) {
                "/v1/payment/identify" -> jsonResponse(customerEnvelope(requestId = "req_id", appUserId = "buyer"))
                "/v1/payment/offerings" -> jsonResponse("""{"requestId":"req_off","data":{"offerings":[],"productEntitlements":{}}}""")
                "/v1/payment/redemptions/stripe" -> {
                    val (code, body) = queuedResponses.removeAt(0)
                    jsonResponse(body, statusCode = code)
                }
                else -> jsonResponse("""{"error":{"code":"NOT_FOUND"}}""", statusCode = 404)
            }
        }.use { server ->
            AppActor.configure(
                AppActorConfiguration(
                    context = context,
                    apiKey = "pk_test_redeem_codes",
                    appUserId = "buyer",
                    baseUrl = server.baseUrl,
                    options = testOptionsForLocalBackend(),
                ),
            )
            AppActor.awaitBootstrapForTests()
            val redemption = requireNotNull(AppActorWebPurchaseRedemption.fromToken(token))

            assertEquals(AppActorWebPurchaseRedemptionResult.Expired, AppActor.redeemWebPurchase(redemption))
            assertEquals(AppActorWebPurchaseRedemptionResult.InvalidToken, AppActor.redeemWebPurchase(redemption))
            assertEquals(AppActorWebPurchaseRedemptionResult.InvalidToken, AppActor.redeemWebPurchase(redemption))
            assertEquals(AppActorWebPurchaseRedemptionResult.AlreadyOwned, AppActor.redeemWebPurchase(redemption))

            val error422 = (AppActor.redeemWebPurchase(redemption) as AppActorWebPurchaseRedemptionResult.Error).error
            assertTrue(error422 is AppActorError.Server)
            val server422 = error422 as AppActorError.Server
            assertEquals(422, server422.statusCode)
            assertEquals("r_422", (server422.cause as AppActorBackendException.Http).requestId)
            val bridge422 = AppActorBridgeError.from(server422)
            assertEquals(AppActorBridgeError.CODE_SERVER, bridge422.code)
            assertEquals(422, bridge422.statusCode)
            assertEquals("stripe_purchase_not_found", bridge422.backendCode)
            assertEquals("r_422", bridge422.requestId)

            val error403 = (AppActor.redeemWebPurchase(redemption) as AppActorWebPurchaseRedemptionResult.Error).error
            assertTrue(error403 is AppActorError.Server)
            val server403 = error403 as AppActorError.Server
            assertEquals(403, server403.statusCode)
            assertEquals("r_403", (server403.cause as AppActorBackendException.Http).requestId)
            val bridge403 = AppActorBridgeError.from(server403)
            assertEquals(AppActorBridgeError.CODE_SERVER, bridge403.code)
            assertEquals(403, bridge403.statusCode)
            assertEquals("stripe_permission_denied", bridge403.backendCode)
            assertEquals("r_403", bridge403.requestId)
        }
    }

    @Test
    fun `identity transition during follow-up customer GET returns state-changed error instead of cancellation`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val suspendCustomerGet = AtomicBoolean(false)
        val getStarted = CountDownLatch(1)
        val releaseGet = CountDownLatch(1)
        val redemptionPostCount = AtomicInteger(0)

        TestBackendServer { request ->
            val path = request.path?.substringBefore("?") ?: ""
            when (path) {
                "/v1/payment/identify" -> jsonResponse(customerEnvelope(requestId = "req_id", appUserId = "user_a"))
                "/v1/payment/offerings" -> jsonResponse("""{"requestId":"req_off","data":{"offerings":[],"productEntitlements":{}}}""")
                "/v1/payment/login" -> jsonResponse(loginEnvelope(requestId = "req_login", appUserId = "user_b"))
                "/v1/payment/redemptions/stripe" -> {
                    redemptionPostCount.incrementAndGet()
                    jsonResponse(
                        """
                        {
                          "customerInfo": {
                            "appUserId": "user_a",
                            "entitlements": {
                              "pro": { "isActive": true, "store": "stripe", "productId": "pro_monthly" }
                            },
                            "subscriptions": {},
                            "nonSubscriptions": {}
                          },
                          "syncedTransactions": 1,
                          "ownershipTransferred": false,
                          "requestId": "req_redeem"
                        }
                        """.trimIndent(),
                    )
                }
                "/v1/customers/user_a" -> {
                    if (suspendCustomerGet.get()) {
                        getStarted.countDown()
                        releaseGet.await(5, TimeUnit.SECONDS)
                    }
                    jsonResponse(customerEnvelope(requestId = "req_cust_a", appUserId = "user_a"))
                }
                "/v1/customers/user_b" -> jsonResponse(customerEnvelope(requestId = "req_cust_b", appUserId = "user_b"))
                else -> jsonResponse("""{"error":{"code":"NOT_FOUND"}}""", statusCode = 404)
            }
        }.use { server ->
            AppActor.configure(
                AppActorConfiguration(
                    context = context,
                    apiKey = "pk_test_followup_cancel",
                    appUserId = "user_a",
                    baseUrl = server.baseUrl,
                    options = testOptionsForLocalBackend(),
                ),
            )
            AppActor.awaitBootstrapForTests()
            suspendCustomerGet.set(true)

            val redemption = requireNotNull(AppActorWebPurchaseRedemption.fromToken(token))
            val result = coroutineScope {
                val redeemJob = async(Dispatchers.IO) { AppActor.redeemWebPurchase(redemption) }
                assertTrue(getStarted.await(5, TimeUnit.SECONDS))
                AppActor.logIn("user_b")
                releaseGet.countDown()
                redeemJob.await()
            }

            assertEquals(1, redemptionPostCount.get())
            assertTrue(result is AppActorWebPurchaseRedemptionResult.Error)
            assertTrue((result as AppActorWebPurchaseRedemptionResult.Error).error is AppActorError.Network)
            assertEquals("user_b", AppActor.customerInfo.appUserId)
            assertTrue(AppActor.customerInfo.activeEntitlementKeys.isEmpty())
        }
    }

    @Test
    fun `undated redemption fallback replaces existing dated Free snapshot when follow-up GET fails`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val failCustomerGet = AtomicBoolean(false)

        TestBackendServer { request ->
            val path = request.path?.substringBefore("?") ?: ""
            when (path) {
                "/v1/payment/identify" -> jsonResponse(customerEnvelope(requestId = "req_id", appUserId = "user_free"))
                "/v1/payment/offerings" -> jsonResponse("""{"requestId":"req_off","data":{"offerings":[],"productEntitlements":{}}}""")
                "/v1/payment/redemptions/stripe" -> jsonResponse(
                    """
                    {
                      "customerInfo": {
                        "appUserId": "user_free",
                        "entitlements": {
                          "pro": { "isActive": true, "store": "stripe", "productId": "pro_monthly" }
                        },
                        "subscriptions": {},
                        "nonSubscriptions": {}
                      },
                      "syncedTransactions": 1,
                      "ownershipTransferred": false,
                      "requestId": "req_redeem"
                    }
                    """.trimIndent(),
                )
                "/v1/customers/user_free" -> {
                    if (failCustomerGet.get()) {
                        jsonResponse("""{"error":{"code":"INTERNAL_ERROR"},"requestId":"r_500"}""", statusCode = 500)
                    } else {
                        jsonResponse(
                            """
                            {
                              "requestId": "req_cust_free",
                              "appUserId": "user_free",
                              "snapshotDate": "2026-12-24T12:00:00Z",
                              "requestDate": "2026-12-24T12:00:00Z",
                              "customer": {
                                "entitlements": {},
                                "subscriptions": {},
                                "nonSubscriptions": {}
                              }
                            }
                            """.trimIndent(),
                        )
                    }
                }
                else -> jsonResponse("""{"error":{"code":"NOT_FOUND"}}""", statusCode = 404)
            }
        }.use { server ->
            AppActor.configure(
                AppActorConfiguration(
                    context = context,
                    apiKey = "pk_test_undated_fallback",
                    appUserId = "user_free",
                    baseUrl = server.baseUrl,
                    options = testOptionsForLocalBackend(),
                ),
            )
            AppActor.awaitBootstrapForTests()
            assertNotNull(AppActor.customerInfo.snapshotDate)
            assertTrue(AppActor.customerInfo.activeEntitlementKeys.isEmpty())
            failCustomerGet.set(true)

            val redemption = requireNotNull(AppActorWebPurchaseRedemption.fromToken(token))
            val result = AppActor.redeemWebPurchase(redemption)

            assertTrue(result is AppActorWebPurchaseRedemptionResult.Success)
            val info = (result as AppActorWebPurchaseRedemptionResult.Success).customerInfo
            assertNull(info.snapshotDate)
            assertNull(info.requestDate)
            assertTrue(info.hasActiveEntitlement("pro"))
            assertTrue(AppActor.customerInfo.hasActiveEntitlement("pro"))
            assertTrue(AppActor.customerInfoFlow.value.hasActiveEntitlement("pro"))
        }
    }

    @Test
    fun `redemption fallback replaces cached Free disk snapshot so offline getCustomerInfo stays Pro and later 200 updates`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val failCustomerGet = AtomicBoolean(false)
        val returnUpdatedSnapshot = AtomicBoolean(false)
        val ifNoneMatchHeaders = Collections.synchronizedList(mutableListOf<String?>())

        TestBackendServer { request ->
            val path = request.path?.substringBefore("?") ?: ""
            when (path) {
                "/v1/payment/identify" -> jsonResponse(
                    """
                        {
                          "requestId": "req_id",
                          "appUserId": "user_free",
                          "snapshotDate": "2026-12-24T12:00:00Z",
                          "requestDate": "2026-12-24T12:00:00Z",
                          "customer": {
                            "entitlements": {},
                            "subscriptions": {},
                            "nonSubscriptions": {}
                          }
                        }
                    """.trimIndent(),
                ).addHeader("ETag", "\"etag_free\"")
                "/v1/payment/offerings" -> jsonResponse("""{"requestId":"req_off","data":{"offerings":[],"productEntitlements":{}}}""")
                "/v1/payment/redemptions/stripe" -> jsonResponse(
                    """
                    {
                      "customerInfo": {
                        "appUserId": "user_free",
                        "entitlements": {
                          "pro": { "isActive": true, "store": "stripe", "productId": "pro_monthly" }
                        },
                        "subscriptions": {},
                        "nonSubscriptions": {}
                      },
                      "syncedTransactions": 1,
                      "ownershipTransferred": false,
                      "requestId": "req_redeem"
                    }
                    """.trimIndent(),
                )
                "/v1/customers/user_free" -> {
                    ifNoneMatchHeaders += request.getHeader("If-None-Match")
                    when {
                        failCustomerGet.get() ->
                            jsonResponse("""{"error":{"code":"INTERNAL_ERROR"},"requestId":"r_500"}""", statusCode = 500)
                        returnUpdatedSnapshot.get() -> jsonResponse(
                            """
                                {
                                  "requestId": "req_cust_pro",
                                  "appUserId": "user_free",
                                  "snapshotDate": "2026-12-24T12:05:00Z",
                                  "requestDate": "2026-12-24T12:05:00Z",
                                  "customer": {
                                    "managementUrl": "https://billing.stripe.com/portal",
                                    "entitlements": {
                                      "pro": { "isActive": true, "store": "stripe", "productId": "pro_monthly" }
                                    },
                                    "subscriptions": {},
                                    "nonSubscriptions": {}
                                  }
                                }
                            """.trimIndent(),
                        ).addHeader("ETag", "\"etag_pro\"")
                        else -> jsonResponse(
                            """
                                {
                                  "requestId": "req_cust_free",
                                  "appUserId": "user_free",
                                  "snapshotDate": "2026-12-24T12:00:00Z",
                                  "requestDate": "2026-12-24T12:00:00Z",
                                  "customer": {
                                    "entitlements": {},
                                    "subscriptions": {},
                                    "nonSubscriptions": {}
                                  }
                                }
                            """.trimIndent(),
                        ).addHeader("ETag", "\"etag_free\"")
                    }
                }
                else -> jsonResponse("""{"error":{"code":"NOT_FOUND"}}""", statusCode = 404)
            }
        }.use { server ->
            AppActor.configure(
                AppActorConfiguration(
                    context = context,
                    apiKey = "pk_test_fallback_disk_cache",
                    appUserId = "user_free",
                    baseUrl = server.baseUrl,
                    options = testOptionsForLocalBackend(),
                ),
            )
            AppActor.awaitBootstrapForTests()
            assertNotNull(AppActor.customerInfo.snapshotDate)
            assertTrue(AppActor.customerInfo.activeEntitlementKeys.isEmpty())

            failCustomerGet.set(true)
            ifNoneMatchHeaders.clear()
            val redemption = requireNotNull(AppActorWebPurchaseRedemption.fromToken(token))
            val result = AppActor.redeemWebPurchase(redemption)
            assertTrue(result is AppActorWebPurchaseRedemptionResult.Success)
            assertTrue(AppActor.customerInfo.hasActiveEntitlement("pro"))

            val offlineInfo = AppActor.getCustomerInfo()
            assertTrue(ifNoneMatchHeaders.isNotEmpty())
            assertTrue(ifNoneMatchHeaders.all { it == null })
            assertTrue(offlineInfo.hasActiveEntitlement("pro"))
            assertTrue(AppActor.customerInfo.hasActiveEntitlement("pro"))
            assertTrue(AppActor.customerInfoFlow.value.hasActiveEntitlement("pro"))

            val countBeforeRefresh = ifNoneMatchHeaders.size
            failCustomerGet.set(false)
            returnUpdatedSnapshot.set(true)
            val refreshedInfo = AppActor.getCustomerInfo()
            assertTrue(ifNoneMatchHeaders.size > countBeforeRefresh)
            assertTrue(ifNoneMatchHeaders.all { it == null })
            assertEquals("https://billing.stripe.com/portal", refreshedInfo.managementUrl)
            assertNotNull(refreshedInfo.snapshotDate)
            assertTrue(refreshedInfo.hasActiveEntitlement("pro"))
            assertEquals("https://billing.stripe.com/portal", AppActor.customerInfo.managementUrl)
            assertEquals(refreshedInfo.snapshotDate, AppActor.customerInfo.snapshotDate)
        }
    }

    @Test
    fun `pre-redemption GET finishing with stale dated Free during failing follow-up GET does not prevent Pro fallback`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val preRedeemGetStarted = CountDownLatch(1)
        val releasePreRedeemGet = CountDownLatch(1)
        val followUpGetStarted = CountDownLatch(1)
        val releaseFollowUpGet = CountDownLatch(1)
        val redemptionSucceeded = AtomicBoolean(false)
        val postRedeemIfNoneMatch = Collections.synchronizedList(mutableListOf<String?>())

        TestBackendServer { request ->
            val path = request.path?.substringBefore("?") ?: ""
            when (path) {
                "/v1/payment/identify" -> jsonResponse(
                    """
                        {
                          "requestId": "req_id",
                          "appUserId": "user_free",
                          "snapshotDate": "2026-12-24T12:00:00Z",
                          "requestDate": "2026-12-24T12:00:00Z",
                          "customer": {
                            "entitlements": {},
                            "subscriptions": {},
                            "nonSubscriptions": {}
                          }
                        }
                    """.trimIndent(),
                ).addHeader("ETag", "\"etag_free_initial\"")
                "/v1/payment/offerings" -> jsonResponse("""{"requestId":"req_off","data":{"offerings":[],"productEntitlements":{}}}""")
                "/v1/payment/redemptions/stripe" -> {
                    redemptionSucceeded.set(true)
                    jsonResponse(
                        """
                        {
                          "customerInfo": {
                            "appUserId": "user_free",
                            "entitlements": {
                              "pro": { "isActive": true, "store": "stripe", "productId": "pro_monthly" }
                            },
                            "subscriptions": {},
                            "nonSubscriptions": {}
                          },
                          "syncedTransactions": 1,
                          "ownershipTransferred": false,
                          "requestId": "req_redeem"
                        }
                        """.trimIndent(),
                    )
                }
                "/v1/customers/user_free" -> {
                    if (!redemptionSucceeded.get()) {
                        preRedeemGetStarted.countDown()
                        releasePreRedeemGet.await(5, TimeUnit.SECONDS)
                        jsonResponse(
                            """
                                {
                                  "requestId": "req_cust_stale_free",
                                  "appUserId": "user_free",
                                  "snapshotDate": "2026-12-24T12:01:00Z",
                                  "requestDate": "2026-12-24T12:01:00Z",
                                  "customer": {
                                    "entitlements": {},
                                    "subscriptions": {},
                                    "nonSubscriptions": {}
                                  }
                                }
                            """.trimIndent(),
                        ).addHeader("ETag", "\"etag_free_stale\"")
                    } else {
                        postRedeemIfNoneMatch += request.getHeader("If-None-Match")
                        followUpGetStarted.countDown()
                        releaseFollowUpGet.await(5, TimeUnit.SECONDS)
                        jsonResponse("""{"error":{"code":"INTERNAL_ERROR"},"requestId":"r_500"}""", statusCode = 500)
                    }
                }
                else -> jsonResponse("""{"error":{"code":"NOT_FOUND"}}""", statusCode = 404)
            }
        }.use { server ->
            AppActor.configure(
                AppActorConfiguration(
                    context = context,
                    apiKey = "pk_test_pre_redeem_get_race",
                    appUserId = "user_free",
                    baseUrl = server.baseUrl,
                    options = testOptionsForLocalBackend(),
                ),
            )
            AppActor.awaitBootstrapForTests()
            assertNotNull(AppActor.customerInfo.snapshotDate)
            assertTrue(AppActor.customerInfo.activeEntitlementKeys.isEmpty())

            val redemption = requireNotNull(AppActorWebPurchaseRedemption.fromToken(token))
            val result = coroutineScope {
                val preRedeemGetJob = async(Dispatchers.IO) {
                    runCatching { AppActor.getCustomerInfo() }
                }
                assertTrue(preRedeemGetStarted.await(5, TimeUnit.SECONDS))

                val redeemJob = async(Dispatchers.IO) { AppActor.redeemWebPurchase(redemption) }
                assertTrue(followUpGetStarted.await(5, TimeUnit.SECONDS))

                releasePreRedeemGet.countDown()
                preRedeemGetJob.await()
                releaseFollowUpGet.countDown()
                redeemJob.await()
            }

            assertTrue(result is AppActorWebPurchaseRedemptionResult.Success)
            assertTrue((result as AppActorWebPurchaseRedemptionResult.Success).customerInfo.hasActiveEntitlement("pro"))
            assertTrue(AppActor.customerInfo.hasActiveEntitlement("pro"))
            assertTrue(AppActor.customerInfoFlow.value.hasActiveEntitlement("pro"))

            val offlineInfo = AppActor.getCustomerInfo()
            assertTrue(postRedeemIfNoneMatch.size >= 2)
            assertTrue(postRedeemIfNoneMatch.all { it == null })
            assertTrue(offlineInfo.hasActiveEntitlement("pro"))
            assertTrue(AppActor.customerInfo.hasActiveEntitlement("pro"))
            assertTrue(AppActor.customerInfoFlow.value.hasActiveEntitlement("pro"))
        }
    }

    @Test
    fun `stale snapshot after logOut or reset does not insert retryKey`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()

        TestBackendServer { request ->
            val path = request.path?.substringBefore("?") ?: ""
            when (path) {
                "/v1/payment/identify" -> jsonResponse(customerEnvelope(requestId = "req_id", appUserId = "user_a"))
                "/v1/payment/offerings" -> jsonResponse("""{"requestId":"req_off","data":{"offerings":[],"productEntitlements":{}}}""")
                "/v1/payment/logout" -> jsonResponse(logoutEnvelope(requestId = "req_logout"))
                else -> jsonResponse("""{"error":{"code":"NOT_FOUND"}}""", statusCode = 404)
            }
        }.use { server ->
            val config = AppActorConfiguration(
                context = context,
                apiKey = "pk_test_stale_retry_key",
                appUserId = "user_a",
                baseUrl = server.baseUrl,
                options = testOptionsForLocalBackend(),
            )
            AppActor.configure(config)
            AppActor.awaitBootstrapForTests()

            val beforeLogOut = AppActor.captureOperationSnapshot(resolveAppUserId = true)
            AppActor.logOut()
            assertNull(AppActor.getOrCreateRedemptionRetryKeyIfCurrent(beforeLogOut, token))
            assertEquals(0, AppActor.redemptionRetryKeyCountForTests())

            val beforeReset = AppActor.captureOperationSnapshot(resolveAppUserId = true)
            AppActor.reset()
            assertNull(AppActor.getOrCreateRedemptionRetryKeyIfCurrent(beforeReset, token))
            assertEquals(0, AppActor.redemptionRetryKeyCountForTests())
        }
    }

    @Test
    fun `intent redemption helpers enforce default matcher, reject non-view intents, and support custom matching`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val nullIntent: android.content.Intent? = null
        val emptyIntent = android.content.Intent(android.content.Intent.ACTION_VIEW)
        val nonRedeemIntent = android.content.Intent(
            android.content.Intent.ACTION_VIEW,
            android.net.Uri.parse("https://app.example/home"),
        )
        val passwordResetIntent = android.content.Intent(
            android.content.Intent.ACTION_VIEW,
            android.net.Uri.parse("myapp://reset-password?token=secret"),
        )
        val verifyEmailIntent = android.content.Intent(
            android.content.Intent.ACTION_VIEW,
            android.net.Uri.parse("https://app.example/verify-email?token=secret"),
        )
        val wrongActionIntent = android.content.Intent(
            android.content.Intent.ACTION_SEND,
            android.net.Uri.parse("https://go.example.com/redeem#token=$token"),
        )
        val httpsRedeemIntent = android.content.Intent(
            android.content.Intent.ACTION_VIEW,
            android.net.Uri.parse("https://go.example.com/redeem#token=$token"),
        )
        val customSchemeHostIntent = android.content.Intent(
            android.content.Intent.ACTION_VIEW,
            android.net.Uri.parse("myapp://redeem#token=$token"),
        )
        val customSchemeUnderscoreHostIntent = android.content.Intent(
            android.content.Intent.ACTION_VIEW,
            android.net.Uri.parse("myapp://redeem_web_purchase?token=$token"),
        )
        val explicitParamIntent = android.content.Intent(
            android.content.Intent.ACTION_VIEW,
            android.net.Uri.parse("https://app.example/verify-email?redemption_token=$token"),
        )
        val customClaimIntent = android.content.Intent(
            android.content.Intent.ACTION_VIEW,
            android.net.Uri.parse("myapp://custom-claim?token=$token"),
        )

        assertNull(AppActor.parseAsWebPurchaseRedemption(nullIntent))
        assertNull(AppActor.parseAsWebPurchaseRedemption(emptyIntent))
        assertNull(AppActor.parseAsWebPurchaseRedemption(nonRedeemIntent))
        assertNull(AppActor.parseAsWebPurchaseRedemption(passwordResetIntent))
        assertNull(AppActor.parseAsWebPurchaseRedemption(verifyEmailIntent))
        assertNull(AppActor.parseAsWebPurchaseRedemption(wrongActionIntent))
        assertNull(AppActor.parseAsWebPurchaseRedemption(customClaimIntent))
        assertEquals(token, AppActor.parseAsWebPurchaseRedemption(httpsRedeemIntent)?.token)
        assertEquals(token, AppActor.parseAsWebPurchaseRedemption(customSchemeHostIntent)?.token)
        assertEquals(token, AppActor.parseAsWebPurchaseRedemption(customSchemeUnderscoreHostIntent)?.token)
        assertEquals(token, AppActor.parseAsWebPurchaseRedemption(explicitParamIntent)?.token)
        assertEquals(
            token,
            AppActor.parseAsWebPurchaseRedemption(customClaimIntent) { it.host == "custom-claim" }?.token,
        )
        assertNull(
            AppActor.parseAsWebPurchaseRedemption(httpsRedeemIntent) { it.host == "custom-claim" },
        )

        val postedTokens = Collections.synchronizedList(mutableListOf<String>())
        val redemptionRequests = AtomicInteger(0)
        TestBackendServer { request ->
            val path = request.path?.substringBefore("?") ?: ""
            when (path) {
                "/v1/payment/identify" -> jsonResponse(customerEnvelope(requestId = "req_id", appUserId = "buyer_intent"))
                "/v1/payment/offerings" -> jsonResponse("""{"requestId":"req_off","data":{"offerings":[],"productEntitlements":{}}}""")
                "/v1/payment/redemptions/stripe" -> {
                    redemptionRequests.incrementAndGet()
                    val dto = AppActorBackendJson.instance.decodeFromString(
                        AppActorStripeRedemptionRequestDTO.serializer(),
                        request.body.readUtf8(),
                    )
                    postedTokens += dto.token
                    jsonResponse(
                        """
                        {
                          "customerInfo": {
                            "appUserId": "buyer_intent",
                            "entitlements": {
                              "pro": { "isActive": true, "store": "stripe", "productId": "pro_monthly" }
                            },
                            "subscriptions": {},
                            "nonSubscriptions": {}
                          },
                          "syncedTransactions": 1,
                          "ownershipTransferred": false,
                          "requestId": "req_redeem_intent"
                        }
                        """.trimIndent(),
                    )
                }
                "/v1/customers/buyer_intent" -> jsonResponse(
                    """
                    {
                      "requestId": "req_cust_intent",
                      "appUserId": "buyer_intent",
                      "customer": {
                        "entitlements": {
                          "pro": { "isActive": true, "store": "stripe", "productId": "pro_monthly" }
                        },
                        "subscriptions": {},
                        "nonSubscriptions": {}
                      }
                    }
                    """.trimIndent(),
                )
                else -> jsonResponse("""{"error":{"code":"NOT_FOUND"}}""", statusCode = 404)
            }
        }.use { server ->
            AppActor.configure(
                AppActorConfiguration(
                    context = context,
                    apiKey = "pk_test_redeem_intent",
                    appUserId = "buyer_intent",
                    baseUrl = server.baseUrl,
                    options = testOptionsForLocalBackend(),
                ),
            )
            AppActor.awaitBootstrapForTests()

            assertNull(AppActor.redeemWebPurchase(nullIntent))
            assertNull(AppActor.redeemWebPurchase(emptyIntent))
            assertNull(AppActor.redeemWebPurchase(nonRedeemIntent))
            assertNull(AppActor.redeemWebPurchase(passwordResetIntent))
            assertNull(AppActor.redeemWebPurchase(verifyEmailIntent))
            assertNull(AppActor.redeemWebPurchase(wrongActionIntent))
            assertEquals(0, redemptionRequests.get())

            val result = AppActor.redeemWebPurchase(httpsRedeemIntent)
            assertTrue(result is AppActorWebPurchaseRedemptionResult.Success)
            assertTrue((result as AppActorWebPurchaseRedemptionResult.Success).customerInfo.hasActiveEntitlement("pro"))

            val customResult = AppActor.redeemWebPurchase(customClaimIntent) { it.host == "custom-claim" }
            assertTrue(customResult is AppActorWebPurchaseRedemptionResult.Success)
            assertEquals(listOf(token, token), postedTokens)
        }
    }

    @Test
    fun `redeemWebPurchase reuses 32-byte base64url retryKey per identity and clears across logIn, logOut, and reset`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val retryKeys = Collections.synchronizedList(mutableListOf<String>())

        TestBackendServer { request ->
            val path = request.path?.substringBefore("?") ?: ""
            when (path) {
                "/v1/payment/identify" -> jsonResponse(customerEnvelope(requestId = "req_id", appUserId = "user_a"))
                "/v1/payment/offerings" -> jsonResponse("""{"requestId":"req_off","data":{"offerings":[],"productEntitlements":{}}}""")
                "/v1/payment/login" -> jsonResponse(loginEnvelope(requestId = "req_login", appUserId = "user_b"))
                "/v1/payment/logout" -> jsonResponse(logoutEnvelope(requestId = "req_logout"))
                "/v1/payment/redemptions/stripe" -> {
                    val dto = AppActorBackendJson.instance.decodeFromString(
                        AppActorStripeRedemptionRequestDTO.serializer(),
                        request.body.readUtf8(),
                    )
                    retryKeys += requireNotNull(dto.retryKey)
                    jsonResponse("""{"error":{"code":"INTERNAL_ERROR"},"requestId":"r_err"}""", statusCode = 500)
                }
                else -> jsonResponse("""{"error":{"code":"NOT_FOUND"}}""", statusCode = 404)
            }
        }.use { server ->
            val config = AppActorConfiguration(
                context = context,
                apiKey = "pk_test_retry_key",
                appUserId = "user_a",
                baseUrl = server.baseUrl,
                options = testOptionsForLocalBackend(),
            )
            AppActor.configure(config)
            AppActor.awaitBootstrapForTests()
            val redemption = requireNotNull(AppActorWebPurchaseRedemption.fromToken(token))

            AppActor.redeemWebPurchase(redemption)
            AppActor.redeemWebPurchase(redemption)
            val keyA1 = retryKeys[0]
            val keyA2 = retryKeys[1]
            assertTrue(base64Url43.matches(keyA1))
            assertEquals(32, Base64.getUrlDecoder().decode(keyA1).size)
            assertEquals(keyA1, keyA2)

            AppActor.logIn("user_b")
            AppActor.redeemWebPurchase(redemption)
            val keyB = retryKeys[2]
            assertTrue(base64Url43.matches(keyB))
            assertNotEquals(keyA1, keyB)

            AppActor.logOut()
            AppActor.redeemWebPurchase(redemption)
            val keyAnon = retryKeys[3]
            assertTrue(base64Url43.matches(keyAnon))
            assertNotEquals(keyB, keyAnon)

            AppActor.reset()
            AppActor.configure(config)
            AppActor.awaitBootstrapForTests()
            AppActor.redeemWebPurchase(redemption)
            val keyAfterReset = retryKeys[4]
            assertNotNull(keyAfterReset)
            assertTrue(base64Url43.matches(keyAfterReset))
            assertNotEquals(keyA1, keyAfterReset)
        }
    }
}
