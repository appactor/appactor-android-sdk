package com.appactor.android.api

import android.app.Activity
import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.appactor.android.billing.AppActorStoreAdapter
import com.appactor.android.billing.AppActorStoreProduct
import com.appactor.android.billing.AppActorStoreProductRequest
import com.appactor.android.billing.AppActorStorePurchase
import com.appactor.android.billing.AppActorStorePurchaseHistoryRecord
import com.appactor.android.billing.AppActorStorePurchaseLaunchResult
import com.appactor.android.billing.AppActorStorePurchaseState
import com.appactor.android.cache.AppActorCacheDiskStore
import com.appactor.android.cache.AppActorCacheResource
import com.appactor.android.cache.AppActorETagManager
import com.appactor.android.cache.AppActorOfflineProductCatalog
import com.appactor.android.cache.AppActorOfflineProductCatalogStore
import com.appactor.android.internal.runtime.AppActorRuntimeState
import com.appactor.android.models.AppActorConfiguration
import com.appactor.android.models.AppActorCustomerInfo
import com.appactor.android.models.AppActorEntitlementInfo
import com.appactor.android.models.AppActorPackage
import com.appactor.android.models.isSnapshotOlderThan
import com.appactor.android.models.AppActorPackageType
import com.appactor.android.models.AppActorPeriodType
import com.appactor.android.models.AppActorProductType
import com.appactor.android.models.AppActorPurchaseResult
import com.appactor.android.models.AppActorStore
import com.appactor.android.models.AppActorStoreCapability
import com.appactor.android.models.AppActorStorefront
import com.appactor.android.models.AppActorSubscriptionStatus
import com.appactor.android.models.AppActorVerificationResult
import com.appactor.android.models.appActorGoogleObfuscatedAccountId
import com.appactor.android.storage.AppActorAtomicJsonReceiptQueueStore
import com.appactor.android.storage.AppActorReceiptQueueItem
import com.appactor.android.storage.AppActorReceiptQueuePhase
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.io.File
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
class AppActorQueuedProtectionTests {

    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        resetApiTestState()
    }

    @Test
    fun `304 not modified after queued preserves premium across all surfaces and resets cache freshness`() = runBlocking {
        val userId = "user_queued_304"
        val purchase = subPurchase(
            productId = PRO_PRODUCT_ID,
            basePlanId = PRO_BASE_PLAN_ID,
            token = "tok_q_304",
            purchaseTimeMillis = 1_735_689_590_000L, // slightly behind server snapshotDate
            appUserId = userId,
        )
        val adapter = QueuedFakeStoreAdapter(
            activePurchases = emptyList(),
            launchResult = AppActorStorePurchaseLaunchResult.Purchased(listOf(purchase)),
            onLaunchPurchase = { activePurchases = listOf(purchase) },
        )
        AppActor.storeAdapterFactory = { adapter }

        val customerCalls = AtomicInteger(0)
        val ifNoneMatch = AtomicReference<String?>()
        val callbackInfos = CopyOnWriteArrayList<AppActorCustomerInfo>()
        AppActor.onCustomerInfoChanged = { callbackInfos += it }

        TestBackendServer { request ->
            val path = request.path?.substringBefore("?").orEmpty()
            when {
                path.endsWith("/offerings") -> jsonResponse(offeringsPayload())
                path == "/v1/customers/$userId" -> {
                    val call = customerCalls.incrementAndGet()
                    if (call == 1) {
                        jsonResponse(
                            customerJson(
                                requestId = "req_free_1",
                                appUserId = userId,
                                snapshotDate = "2025-01-01T00:00:00Z",
                            ),
                        ).addHeader("ETag", "\"etag-free-1\"")
                    } else {
                        ifNoneMatch.set(request.getHeader("If-None-Match"))
                        MockResponse().setResponseCode(304).addHeader("ETag", "\"etag-free-1\"")
                    }
                }
                path == "/v1/payment/receipts/google" -> jsonResponse("""{"error":{"code":"temp","message":"down"}}""", 503)
                else -> jsonResponse("{}", 404)
            }
        }.use { backend ->
            AppActor.configure(localConfig(backend.baseUrl, userId))
            AppActor.awaitBootstrapForTests()
            AppActor.offerings(forceRefresh = true)
            shadowOf(Looper.getMainLooper()).idle()

            assertTrue(AppActor.customerInfo.activeEntitlementKeys.isEmpty())
            val runtime = currentRuntime()

            val purchaseResult = AppActor.purchase(Activity(), monthlyPackage())
            assertTrue(purchaseResult is AppActorPurchaseResult.Queued)
            shadowOf(Looper.getMainLooper()).idle()

            assertTrue(AppActor.customerInfo.hasActiveEntitlement("premium"))
            assertTrue(AppActor.customerInfo.isComputedOffline)
            assertTrue(runtime.eTagManager.cached(AppActorCacheResource.Customer(userId))?.freshnessReset == true)
            assertFalse(runtime.customerManager.isCustomerCacheFresh(userId))
            val cachedAfterQueue = runtime.customerManager.cachedInfo(userId)
            assertNotNull(cachedAfterQueue)
            assertFalse(cachedAfterQueue!!.hasActiveEntitlement("premium"))

            val refreshed = AppActor.getCustomerInfo()
            shadowOf(Looper.getMainLooper()).idle()

            assertEquals("\"etag-free-1\"", ifNoneMatch.get())
            assertTrue(refreshed.hasActiveEntitlement("premium"))
            assertTrue(refreshed.isComputedOffline)
            assertEquals(AppActorVerificationResult.VerifiedOnDevice, refreshed.verification)
            assertEquals(refreshed, AppActor.customerInfo)
            assertEquals(refreshed, AppActor.customerInfoFlow.value)
            assertTrue(callbackInfos.isNotEmpty())
            assertEquals(refreshed, callbackInfos.last())
            assertTrue(runtime.eTagManager.cached(AppActorCacheResource.Customer(userId))?.freshnessReset == true)
            assertFalse(runtime.customerManager.isCustomerCacheFresh(userId))
            assertFalse(runtime.customerManager.cachedInfo(userId)!!.hasActiveEntitlement("premium"))
        }
    }

    @Test
    fun `stale 200 free and transient 503 disk fallback preserve queued premium across all surfaces`() = runBlocking {
        val userId = "user_queued_200_503"
        val purchase = subPurchase(
            productId = PRO_PRODUCT_ID,
            basePlanId = PRO_BASE_PLAN_ID,
            token = "tok_q_200_503",
            purchaseTimeMillis = 1_735_690_000_000L,
            appUserId = userId,
        )
        val adapter = QueuedFakeStoreAdapter(
            activePurchases = emptyList(),
            launchResult = AppActorStorePurchaseLaunchResult.Purchased(listOf(purchase)),
            onLaunchPurchase = { activePurchases = listOf(purchase) },
        )
        AppActor.storeAdapterFactory = { adapter }

        val customerCalls = AtomicInteger(0)
        val callbackInfos = CopyOnWriteArrayList<AppActorCustomerInfo>()
        AppActor.onCustomerInfoChanged = { callbackInfos += it }

        TestBackendServer { request ->
            val path = request.path?.substringBefore("?").orEmpty()
            when {
                path.endsWith("/offerings") -> jsonResponse(offeringsPayload())
                path == "/v1/customers/$userId" -> when (customerCalls.incrementAndGet()) {
                    1 -> jsonResponse(
                        customerJson(
                            requestId = "req_init",
                            appUserId = userId,
                            snapshotDate = "2025-01-01T00:00:00Z",
                        ),
                    ).addHeader("ETag", "\"etag-init\"")
                    2 -> jsonResponse(
                        customerJson(
                            requestId = "req_stale_200",
                            appUserId = userId,
                            snapshotDate = "2025-01-01T00:05:00Z",
                        ),
                    ).addHeader("ETag", "\"etag-stale-200\"")
                    else -> jsonResponse("""{"error":{"code":"unavailable","message":"retry"}}""", 503)
                }
                path == "/v1/payment/receipts/google" -> jsonResponse("""{"error":{"code":"temp","message":"down"}}""", 503)
                else -> jsonResponse("{}", 404)
            }
        }.use { backend ->
            AppActor.configure(localConfig(backend.baseUrl, userId))
            AppActor.awaitBootstrapForTests()
            AppActor.offerings(forceRefresh = true)
            assertTrue(AppActor.purchase(Activity(), monthlyPackage()) is AppActorPurchaseResult.Queued)
            shadowOf(Looper.getMainLooper()).idle()

            // Stale 200 Free
            callbackInfos.clear()
            val after200 = AppActor.getCustomerInfo()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(after200.hasActiveEntitlement("premium"))
            assertTrue(after200.isComputedOffline)
            assertEquals(after200, AppActor.customerInfo)
            assertEquals(after200, AppActor.customerInfoFlow.value)
            assertEquals(after200, callbackInfos.last())
            assertFalse(currentRuntime().customerManager.cachedInfo(userId)!!.hasActiveEntitlement("premium"))

            // Transient 503 hitting customerManager disk fallback
            val after503 = AppActor.getCustomerInfo()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(after503.hasActiveEntitlement("premium"))
            assertTrue(after503.isComputedOffline)
            assertEquals(after503, AppActor.customerInfo)
            assertEquals(after503, AppActor.customerInfoFlow.value)
            assertEquals(after503, callbackInfos.last())
            assertFalse(currentRuntime().customerManager.cachedInfo(userId)!!.hasActiveEntitlement("premium"))

            // Transient Play query failure after Queued still keeps offline grant from published state
            adapter.queryError = RuntimeException("play unavailable")
            val afterPlayFailure = AppActor.getCustomerInfo()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(afterPlayFailure.hasActiveEntitlement("premium"))
            assertTrue(afterPlayFailure.isComputedOffline)
            assertEquals(afterPlayFailure, AppActor.customerInfo)
            assertEquals(afterPlayFailure, AppActor.customerInfoFlow.value)
        }
    }

    @Test
    fun `startup and foreground refresh preserve queued premium on 304 and 200 free`() = runBlocking {
        val userId = "user_startup_fg_q"
        val baseConfig = AppActorConfiguration(context, "pk_test_123", userId)
        val storageDir = baseConfig.storageDirectory
        val eTagManager = AppActorETagManager(AppActorCacheDiskStore(context, File(storageDir, "http-cache")))
        eTagManager.storeFresh(
            resource = AppActorCacheResource.Customer(userId),
            payload = customerJson(
                requestId = "req_cached_free",
                appUserId = userId,
                snapshotDate = "2025-01-01T00:00:00Z",
            ),
            eTag = "\"etag-startup-free\"",
            verified = true,
        )
        AppActorOfflineProductCatalogStore(eTagManager).save(
            AppActorOfflineProductCatalog(
                productEntitlements = mapOf("android:$PRO_PRODUCT_ID:$PRO_BASE_PLAN_ID" to listOf("premium")),
            ),
        )
        val queueStore = AppActorAtomicJsonReceiptQueueStore(context, storageDir)
        queueStore.upsert(
            queuedItemFor(
                appUserId = userId,
                token = "tok_startup_q",
                productId = PRO_PRODUCT_ID,
                basePlanId = PRO_BASE_PLAN_ID,
                phase = AppActorReceiptQueuePhase.NeedsPost,
            ),
        )

        val purchase = subPurchase(
            productId = PRO_PRODUCT_ID,
            basePlanId = PRO_BASE_PLAN_ID,
            token = "tok_startup_q",
            purchaseTimeMillis = 1_735_690_000_000L,
            appUserId = userId,
        )
        AppActor.storeAdapterFactory = { QueuedFakeStoreAdapter(activePurchases = listOf(purchase)) }

        val customerCalls = AtomicInteger(0)
        TestBackendServer { request ->
            val path = request.path?.substringBefore("?").orEmpty()
            when {
                path.endsWith("/offerings") -> jsonResponse(offeringsPayload())
                path == "/v1/customers/$userId" -> {
                    val call = customerCalls.incrementAndGet()
                    if (call == 1) {
                        MockResponse().setResponseCode(304).addHeader("ETag", "\"etag-startup-free\"")
                    } else {
                        jsonResponse(
                            customerJson(
                                requestId = "req_fg_free_$call",
                                appUserId = userId,
                                snapshotDate = "2025-01-01T01:00:00Z",
                            ),
                        )
                    }
                }
                path == "/v1/payment/receipts/google" -> jsonResponse("""{"error":{"code":"temp","message":"down"}}""", 503)
                else -> jsonResponse("{}", 404)
            }
        }.use { backend ->
            AppActor.configure(localConfig(backend.baseUrl, userId))
            AppActor.awaitBootstrapForTests()
            shadowOf(Looper.getMainLooper()).idle()

            assertTrue(customerCalls.get() >= 1)
            assertTrue(AppActor.customerInfo.hasActiveEntitlement("premium"))
            assertTrue(AppActor.customerInfo.isComputedOffline)
            assertEquals(AppActor.customerInfo, AppActor.customerInfoFlow.value)

            val callsBeforeForeground = customerCalls.get()
            val activity = Activity()
            val callbacks = requireNotNull(currentRuntime().lifecycleCallbacks)
            callbacks.onActivityStarted(activity)
            callbacks.onActivityStopped(activity)
            callbacks.onActivityStarted(activity)

            withTimeout(5_000L) {
                while (customerCalls.get() <= callsBeforeForeground) {
                    kotlinx.coroutines.delay(20)
                }
                kotlinx.coroutines.delay(50)
            }
            shadowOf(Looper.getMainLooper()).idle()

            assertTrue(AppActor.customerInfo.hasActiveEntitlement("premium"))
            assertTrue(AppActor.customerInfo.isComputedOffline)
            assertEquals(AppActor.customerInfo, AppActor.customerInfoFlow.value)
        }
    }

    @Test
    fun `needs finish dead lettered revoked play purchase and identity switches stop preserving offline premium`() = runBlocking {
        val userA = "user_owner_a"
        val userB = "user_other_b"
        val purchaseA = subPurchase(
            productId = PRO_PRODUCT_ID,
            basePlanId = PRO_BASE_PLAN_ID,
            token = "tok_owner_a",
            purchaseTimeMillis = 1_735_690_000_000L,
            appUserId = userA,
        )
        val adapter = QueuedFakeStoreAdapter(activePurchases = emptyList())
        AppActor.storeAdapterFactory = { adapter }

        val receiptAccept = AtomicReference(false)
        TestBackendServer { request ->
            val path = request.path?.substringBefore("?").orEmpty()
            when {
                path.endsWith("/offerings") -> jsonResponse(offeringsPayload())
                path == "/v1/payment/login" -> jsonResponse(loginEnvelope("req_login_b", userB))
                path == "/v1/payment/receipts/google" -> {
                    if (receiptAccept.get()) {
                        jsonResponse(
                            """
                            {
                              "status": "ok",
                              "requestId": "req_rcpt_ok",
                              "snapshotDate": "2026-12-21T20:20:00Z",
                              "acknowledgePurchase": false,
                              "consumePurchase": false,
                              "customer": {
                                "entitlements": {
                                  "premium": {
                                    "isActive": true,
                                    "status": "active",
                                    "productId": "$PRO_PRODUCT_ID",
                                    "basePlanId": "$PRO_BASE_PLAN_ID",
                                    "store": "play_store",
                                    "expiresAt": "2030-01-01T00:00:00Z"
                                  }
                                },
                                "subscriptions": {},
                                "nonSubscriptions": {}
                              }
                            }
                            """.trimIndent(),
                        )
                    } else {
                        jsonResponse("""{"error":{"code":"temp","message":"down"}}""", 503)
                    }
                }
                path == "/v1/customers/$userA" -> jsonResponse(
                    customerJson(
                        requestId = "req_a_free",
                        appUserId = userA,
                        snapshotDate = "2025-01-01T00:00:00Z",
                    ),
                )
                path.startsWith("/v1/customers/") -> {
                    val requestedUser = path.substringAfter("/v1/customers/")
                    jsonResponse(
                        customerJson(
                            requestId = "req_free_$requestedUser",
                            appUserId = requestedUser,
                            snapshotDate = "2025-01-01T00:00:00Z",
                        ),
                    )
                }
                else -> jsonResponse("{}", 404)
            }
        }.use { backend ->
            AppActor.configure(localConfig(backend.baseUrl, userA))
            AppActor.awaitBootstrapForTests()
            AppActor.offerings(forceRefresh = true)
            adapter.activePurchases = listOf(purchaseA)
            val runtime = currentRuntime()

            // NeedsFinish must NOT synthesize offline entitlement
            runtime.receiptQueueStore.upsert(
                queuedItemFor(userA, "tok_owner_a", PRO_PRODUCT_ID, PRO_BASE_PLAN_ID, AppActorReceiptQueuePhase.NeedsFinish),
            )
            val afterNeedsFinish = AppActor.getCustomerInfo(forceRefresh = true)
            assertFalse(afterNeedsFinish.hasActiveEntitlement("premium"))
            assertFalse(afterNeedsFinish.isComputedOffline)

            // DeadLettered must NOT synthesize offline entitlement
            runtime.receiptQueueStore.clear()
            runtime.receiptQueueStore.upsert(
                queuedItemFor(userA, "tok_owner_a", PRO_PRODUCT_ID, PRO_BASE_PLAN_ID, AppActorReceiptQueuePhase.DeadLettered),
            )
            val afterDeadLetter = AppActor.getCustomerInfo(forceRefresh = true)
            assertFalse(afterDeadLetter.hasActiveEntitlement("premium"))
            assertFalse(afterDeadLetter.isComputedOffline)

            // NeedsPost with Play purchase revoked (absent from queryActivePurchases) must NOT preserve
            runtime.receiptQueueStore.clear()
            runtime.receiptQueueStore.upsert(
                queuedItemFor(userA, "tok_owner_a", PRO_PRODUCT_ID, PRO_BASE_PLAN_ID, AppActorReceiptQueuePhase.NeedsPost),
            )
            adapter.activePurchases = emptyList()
            val afterRevoked = AppActor.getCustomerInfo(forceRefresh = true)
            assertFalse(afterRevoked.hasActiveEntitlement("premium"))
            assertFalse(afterRevoked.isComputedOffline)

            // Restore live purchase so NeedsPost preserves; then switch to userB -> must NOT leak
            adapter.activePurchases = listOf(purchaseA)
            assertTrue(AppActor.getCustomerInfo(forceRefresh = true).hasActiveEntitlement("premium"))

            AppActor.logIn(userB)
            val infoB = AppActor.getCustomerInfo(forceRefresh = true)
            assertEquals(userB, infoB.appUserId)
            assertFalse(infoB.hasActiveEntitlement("premium"))
            assertFalse(infoB.isComputedOffline)

            // logOut to anonymous -> must NOT leak userA's queued entitlement
            AppActor.logOut()
            val anonInfo = AppActor.getCustomerInfo(forceRefresh = true)
            assertFalse(anonInfo.hasActiveEntitlement("premium"))
            assertFalse(anonInfo.isComputedOffline)

            // Accepted receipt switches cleanly to authoritative server CustomerInfo (isComputedOffline == false)
            AppActor.reset()
            adapter.activePurchases = emptyList()
            AppActor.storeAdapterFactory = { adapter }
            receiptAccept.set(true)
            AppActor.configure(localConfig(backend.baseUrl, userA))
            AppActor.awaitBootstrapForTests()
            adapter.activePurchases = listOf(purchaseA)
            val acceptedQueueItem = queuedItemFor(userA, "tok_owner_a", PRO_PRODUCT_ID, PRO_BASE_PLAN_ID, AppActorReceiptQueuePhase.NeedsPost)
            currentRuntime().receiptQueueStore.upsert(acceptedQueueItem)
            val drained = currentRuntime().paymentProcessor.drainAll()
            assertNotNull(drained)
            assertTrue(drained!!.hasActiveEntitlement("premium"))
            assertFalse(drained.isComputedOffline)
        }
    }

    @Test
    fun `scope boundaries preserve revoked stripe entitlement stronger active grant tokenBalance and reject pending or consumable`() = runBlocking {
        val userId = "user_scope_boundaries"
        val entBPurchase = AppActorStorePurchase(
            productId = ADDON_PRODUCT_ID,
            productType = AppActorProductType.NonConsumable,
            purchaseToken = "tok_ent_b",
            purchaseTimeMillis = 1_735_690_000_000L,
            purchaseState = AppActorStorePurchaseState.Purchased,
            obfuscatedAccountId = appActorGoogleObfuscatedAccountId(userId),
        )
        val pendingPurchase = AppActorStorePurchase(
            productId = PENDING_PRODUCT_ID,
            productType = AppActorProductType.NonConsumable,
            purchaseToken = "tok_pending",
            purchaseTimeMillis = 1_735_690_000_000L,
            purchaseState = AppActorStorePurchaseState.Pending,
            obfuscatedAccountId = appActorGoogleObfuscatedAccountId(userId),
        )
        val consumablePurchase = AppActorStorePurchase(
            productId = CONSUMABLE_PRODUCT_ID,
            productType = AppActorProductType.Consumable,
            purchaseToken = "tok_consumable",
            purchaseTimeMillis = 1_735_690_000_000L,
            purchaseState = AppActorStorePurchaseState.Purchased,
            obfuscatedAccountId = appActorGoogleObfuscatedAccountId(userId),
        )
        val strongOverridePurchase = AppActorStorePurchase(
            productId = STRONG_PRODUCT_ID,
            productType = AppActorProductType.Subscription,
            purchaseToken = "tok_strong_play",
            purchaseTimeMillis = 1_735_690_000_000L,
            purchaseState = AppActorStorePurchaseState.Purchased,
            basePlanId = "monthly001",
            obfuscatedAccountId = appActorGoogleObfuscatedAccountId(userId),
        )
        AppActor.storeAdapterFactory = {
            QueuedFakeStoreAdapter(
                activePurchases = listOf(entBPurchase, pendingPurchase, consumablePurchase, strongOverridePurchase),
            )
        }

        TestBackendServer { request ->
            val path = request.path?.substringBefore("?").orEmpty()
            when {
                path.endsWith("/offerings") -> jsonResponse(
                    """
                    {
                      "requestId": "req_off_scope",
                      "data": {
                        "offerings": [],
                        "productEntitlements": {
                          "android:$ADDON_PRODUCT_ID": ["ent_b"],
                          "android:$PENDING_PRODUCT_ID": ["ent_pending"],
                          "android:$CONSUMABLE_PRODUCT_ID": ["ent_consumable"],
                          "android:$STRONG_PRODUCT_ID:monthly001": ["ent_strong"]
                        }
                      }
                    }
                    """.trimIndent(),
                )
                path == "/v1/customers/$userId" -> jsonResponse(
                    """
                    {
                      "requestId": "req_scope_customer",
                      "appUserId": "$userId",
                      "snapshotDate": "2025-01-01T00:00:00Z",
                      "customer": {
                        "tokenBalance": { "renewable": 10, "nonRenewable": 32, "total": 42 },
                        "entitlements": {
                          "ent_a": {
                            "isActive": false,
                            "status": "revoked",
                            "productId": "stripe_prod_a",
                            "store": "stripe"
                          },
                          "ent_strong": {
                            "isActive": true,
                            "status": "active",
                            "productId": "stripe_prod_strong",
                            "store": "stripe",
                            "expiresAt": "2030-01-01T00:00:00Z"
                          }
                        },
                        "subscriptions": {},
                        "nonSubscriptions": {}
                      }
                    }
                    """.trimIndent(),
                )
                else -> jsonResponse("{}", 404)
            }
        }.use { backend ->
            AppActor.configure(localConfig(backend.baseUrl, userId))
            AppActor.awaitBootstrapForTests()
            AppActor.offerings(forceRefresh = true)
            val queue = currentRuntime().receiptQueueStore
            queue.upsert(
                queuedItemFor(userId, "tok_ent_b", ADDON_PRODUCT_ID, null, AppActorReceiptQueuePhase.NeedsPost, productType = "non_consumable"),
            )
            queue.upsert(
                queuedItemFor(userId, "tok_pending", PENDING_PRODUCT_ID, null, AppActorReceiptQueuePhase.NeedsPost, productType = "non_consumable", purchaseState = "PENDING"),
            )
            queue.upsert(
                queuedItemFor(userId, "tok_consumable", CONSUMABLE_PRODUCT_ID, null, AppActorReceiptQueuePhase.NeedsPost, productType = "consumable"),
            )
            queue.upsert(
                queuedItemFor(userId, "tok_strong_play", STRONG_PRODUCT_ID, "monthly001", AppActorReceiptQueuePhase.NeedsPost),
            )

            val info = AppActor.getCustomerInfo(forceRefresh = true)

            assertTrue(info.isComputedOffline)
            assertTrue(info.hasActiveEntitlement("ent_b"))
            assertEquals(AppActorStore.PlayStore, info.entitlements["ent_b"]?.store)
            assertFalse(info.hasActiveEntitlement("ent_a"))
            assertEquals(AppActorStore.Stripe, info.entitlements["ent_a"]?.store)
            assertTrue(info.hasActiveEntitlement("ent_strong"))
            assertEquals(AppActorStore.Stripe, info.entitlements["ent_strong"]?.store)
            assertEquals(Instant.parse("2030-01-01T00:00:00Z"), info.entitlements["ent_strong"]?.expirationDate)
            assertEquals(42, info.tokenBalance?.total)
            assertFalse(info.hasActiveEntitlement("ent_pending"))
            assertFalse(info.hasActiveEntitlement("ent_consumable"))
        }
    }

    @Test
    fun `offline fallback surfaces rich Play metadata without reactivating inactive Stripe and preserves stronger server grants`() = runBlocking {
        val userId = "user_offline_rich_fallback"
        val playPurchase = AppActorStorePurchase(
            productId = PRO_PRODUCT_ID,
            productType = AppActorProductType.Subscription,
            purchaseToken = "tok_rich_play",
            purchaseTimeMillis = 1_735_690_000_000L,
            purchaseState = AppActorStorePurchaseState.Purchased,
            basePlanId = PRO_BASE_PLAN_ID,
            offerId = "intro7d",
            isAutoRenewing = false,
            obfuscatedAccountId = appActorGoogleObfuscatedAccountId(userId),
        )
        val strongPurchase = subPurchase(
            productId = STRONG_PRODUCT_ID,
            basePlanId = "monthly001",
            token = "tok_rich_strong",
            purchaseTimeMillis = 1_735_690_000_000L,
            appUserId = userId,
        )
        val adapter = QueuedFakeStoreAdapter(activePurchases = listOf(playPurchase, strongPurchase))
        AppActor.storeAdapterFactory = { adapter }

        val failCustomer = AtomicReference(false)
        TestBackendServer { request ->
            val path = request.path?.substringBefore("?").orEmpty()
            when {
                path.endsWith("/offerings") -> jsonResponse(
                    """
                    {
                      "requestId": "req_off_rich",
                      "data": {
                        "offerings": [],
                        "productEntitlements": {
                          "android:$PRO_PRODUCT_ID:$PRO_BASE_PLAN_ID": ["premium"],
                          "android:$STRONG_PRODUCT_ID:monthly001": ["lifetime_ent"]
                        }
                      }
                    }
                    """.trimIndent(),
                )
                path == "/v1/customers/$userId" -> {
                    if (failCustomer.get()) {
                        jsonResponse("""{"error":{"code":"unavailable","message":"down"}}""", 503)
                    } else {
                        jsonResponse(
                            """
                            {
                              "requestId": "req_rich_base",
                              "appUserId": "$userId",
                              "snapshotDate": "2025-01-01T00:00:00Z",
                              "customer": {
                                "entitlements": {
                                  "premium": {
                                    "isActive": false,
                                    "status": "revoked",
                                    "productId": "stripe_old_pro",
                                    "store": "stripe"
                                  },
                                  "lifetime_ent": {
                                    "isActive": true,
                                    "status": "active",
                                    "productId": "stripe_lifetime",
                                    "periodType": "lifetime",
                                    "store": "stripe"
                                  }
                                },
                                "subscriptions": {},
                                "nonSubscriptions": {}
                              }
                            }
                            """.trimIndent(),
                        )
                    }
                }
                else -> jsonResponse("{}", 404)
            }
        }.use { backend ->
            AppActor.configure(localConfig(backend.baseUrl, userId))
            AppActor.awaitBootstrapForTests()
            AppActor.offerings(forceRefresh = true)

            failCustomer.set(true)
            val fallback = AppActor.getCustomerInfo(forceRefresh = true)

            assertTrue(fallback.isComputedOffline)
            val premium = requireNotNull(fallback.entitlements["premium"])
            assertTrue(premium.isActive)
            assertEquals(AppActorStore.PlayStore, premium.store)
            assertEquals(PRO_PRODUCT_ID, premium.productIdentifier)
            assertEquals(PRO_BASE_PLAN_ID, premium.basePlanId)
            assertEquals("intro7d", premium.offerId)
            assertFalse(premium.willRenew)
            assertEquals(AppActorSubscriptionStatus.Active, premium.subscriptionStatus)
            assertEquals(AppActorPeriodType.Unknown, premium.periodType)

            val lifetime = requireNotNull(fallback.entitlements["lifetime_ent"])
            assertTrue(lifetime.isActive)
            assertEquals(AppActorStore.Stripe, lifetime.store)
            assertEquals("stripe_lifetime", lifetime.productIdentifier)
            assertEquals(AppActorPeriodType.Lifetime, lifetime.periodType)
        }
    }

    @Test
    fun `seedOfflineCustomerInfoIfEmpty publishes rich Play metadata on cold start`() = runBlocking {
        val userId = "user_cold_seed_rich"
        val baseConfig = AppActorConfiguration(context, "pk_test_123", userId)
        val eTagManager = AppActorETagManager(AppActorCacheDiskStore(context, File(baseConfig.storageDirectory, "http-cache")))
        AppActorOfflineProductCatalogStore(eTagManager).save(
            AppActorOfflineProductCatalog(
                productEntitlements = mapOf("android:$PRO_PRODUCT_ID:$PRO_BASE_PLAN_ID" to listOf("premium")),
            ),
        )
        val purchase = AppActorStorePurchase(
            productId = PRO_PRODUCT_ID,
            productType = AppActorProductType.Subscription,
            purchaseToken = "tok_cold_seed",
            purchaseTimeMillis = 1_735_690_000_000L,
            purchaseState = AppActorStorePurchaseState.Purchased,
            basePlanId = PRO_BASE_PLAN_ID,
            offerId = "offer_cold",
            isAutoRenewing = true,
            obfuscatedAccountId = appActorGoogleObfuscatedAccountId(userId),
        )
        AppActor.storeAdapterFactory = { QueuedFakeStoreAdapter(activePurchases = listOf(purchase)) }

        TestBackendServer { request ->
            val path = request.path?.substringBefore("?").orEmpty()
            when {
                path.endsWith("/offerings") -> jsonResponse("""{"error":{"code":"unavailable","message":"down"}}""", 503)
                path == "/v1/customers/$userId" -> jsonResponse("""{"error":{"code":"unavailable","message":"down"}}""", 503)
                else -> jsonResponse("{}", 404)
            }
        }.use { backend ->
            AppActor.configure(localConfig(backend.baseUrl, userId))
            AppActor.awaitBootstrapForTests()

            val seeded = AppActor.customerInfo
            assertTrue(seeded.isComputedOffline)
            val premium = requireNotNull(seeded.entitlements["premium"])
            assertTrue(premium.isActive)
            assertEquals(AppActorStore.PlayStore, premium.store)
            assertEquals(PRO_PRODUCT_ID, premium.productIdentifier)
            assertEquals(PRO_BASE_PLAN_ID, premium.basePlanId)
            assertEquals("offer_cold", premium.offerId)
            assertTrue(premium.willRenew)
            assertEquals(AppActorSubscriptionStatus.Active, premium.subscriptionStatus)
            assertEquals(AppActorPeriodType.Unknown, premium.periodType)
        }
    }

    @Test
    fun `reconcileQueuedEntitlementsIfPending updates same Play entitlement willRenew false while keeping periodType and expirationDate`() = runBlocking {
        val userId = "user_queued_autorenew_off"
        val purchase = AppActorStorePurchase(
            productId = PRO_PRODUCT_ID,
            productType = AppActorProductType.Subscription,
            purchaseToken = "tok_autorenew_off",
            purchaseTimeMillis = 1_735_690_000_000L,
            purchaseState = AppActorStorePurchaseState.Purchased,
            basePlanId = PRO_BASE_PLAN_ID,
            isAutoRenewing = false,
            obfuscatedAccountId = appActorGoogleObfuscatedAccountId(userId),
        )
        AppActor.storeAdapterFactory = { QueuedFakeStoreAdapter(activePurchases = listOf(purchase)) }

        TestBackendServer { request ->
            val path = request.path?.substringBefore("?").orEmpty()
            when {
                path.endsWith("/offerings") -> jsonResponse(offeringsPayload())
                path == "/v1/customers/$userId" -> jsonResponse(
                    """
                    {
                      "requestId": "req_play_trial",
                      "appUserId": "$userId",
                      "snapshotDate": "2025-01-01T00:00:00Z",
                      "customer": {
                        "entitlements": {
                          "premium": {
                            "isActive": true,
                            "status": "active",
                            "productId": "$PRO_PRODUCT_ID",
                            "basePlanId": "$PRO_BASE_PLAN_ID",
                            "periodType": "trial",
                            "willRenew": true,
                            "store": "play_store",
                            "expiresAt": "2030-01-01T00:00:00Z"
                          }
                        },
                        "subscriptions": {},
                        "nonSubscriptions": {}
                      }
                    }
                    """.trimIndent(),
                )
                else -> jsonResponse("{}", 404)
            }
        }.use { backend ->
            AppActor.configure(localConfig(backend.baseUrl, userId))
            AppActor.awaitBootstrapForTests()
            AppActor.offerings(forceRefresh = true)
            currentRuntime().receiptQueueStore.upsert(
                queuedItemFor(userId, "tok_autorenew_off", PRO_PRODUCT_ID, PRO_BASE_PLAN_ID, AppActorReceiptQueuePhase.NeedsPost),
            )

            val reconciled = AppActor.getCustomerInfo(forceRefresh = true)
            val premium = requireNotNull(reconciled.entitlements["premium"])
            assertTrue(reconciled.isComputedOffline)
            assertTrue(premium.isActive)
            assertFalse(premium.willRenew)
            assertEquals(AppActorPeriodType.Trial, premium.periodType)
            assertEquals(Instant.parse("2030-01-01T00:00:00Z"), premium.expirationDate)
        }
    }

    @Test
    fun `reconcileQueuedEntitlementsIfPending rejects TOCTOU dead-letter revived item and productId mismatch`() = runBlocking {
        val userId = "user_queued_guards"
        val purchase = subPurchase(
            productId = PRO_PRODUCT_ID,
            basePlanId = PRO_BASE_PLAN_ID,
            token = "tok_toctou",
            purchaseTimeMillis = 1_735_690_000_000L,
            appUserId = userId,
        )
        val adapter = QueuedFakeStoreAdapter(activePurchases = emptyList())
        AppActor.storeAdapterFactory = { adapter }

        TestBackendServer { request ->
            val path = request.path?.substringBefore("?").orEmpty()
            when {
                path.endsWith("/offerings") -> jsonResponse(offeringsPayload())
                path == "/v1/customers/$userId" -> jsonResponse(customerJson("req_free", userId, "2025-01-01T00:00:00Z"))
                else -> jsonResponse("{}", 404)
            }
        }.use { backend ->
            AppActor.configure(localConfig(backend.baseUrl, userId))
            AppActor.awaitBootstrapForTests()
            AppActor.offerings(forceRefresh = true)
            shadowOf(Looper.getMainLooper()).idle()
            val runtime = currentRuntime()
            val freeServer = AppActorCustomerInfo(appUserId = userId, snapshotDate = Instant.parse("2025-01-01T00:00:00Z"))

            adapter.activePurchases = listOf(purchase)
            val toctouItem = queuedItemFor(userId, "tok_toctou", PRO_PRODUCT_ID, PRO_BASE_PLAN_ID, AppActorReceiptQueuePhase.NeedsPost)
            runtime.receiptQueueStore.upsert(toctouItem)
            adapter.onQueryActivePurchases = {
                runtime.receiptQueueStore.update(
                    toctouItem.copy(
                        phase = AppActorReceiptQueuePhase.DeadLettered,
                        deadLetteredAtMillis = System.currentTimeMillis(),
                    ),
                )
            }
            val toctouResult = runtime.paymentProcessor.reconcileQueuedEntitlementsIfPending(freeServer, userId, AppActorCustomerInfo.empty)
            assertFalse(toctouResult.preservedQueued)
            assertFalse(toctouResult.customerInfo.hasActiveEntitlement("premium"))

            adapter.onQueryActivePurchases = null
            runtime.receiptQueueStore.clear()
            runtime.receiptQueueStore.upsert(
                queuedItemFor(userId, "tok_toctou", PRO_PRODUCT_ID, PRO_BASE_PLAN_ID, AppActorReceiptQueuePhase.NeedsPost)
                    .copy(deadLetteredAtMillis = 1_735_690_000_000L),
            )
            val revivedResult = runtime.paymentProcessor.reconcileQueuedEntitlementsIfPending(freeServer, userId, AppActorCustomerInfo.empty)
            assertFalse(revivedResult.preservedQueued)

            runtime.receiptQueueStore.clear()
            runtime.receiptQueueStore.upsert(
                queuedItemFor(userId, "tok_mismatch", PRO_PRODUCT_ID, PRO_BASE_PLAN_ID, AppActorReceiptQueuePhase.NeedsPost),
            )
            adapter.activePurchases = listOf(
                subPurchase(ADDON_PRODUCT_ID, null, "tok_mismatch", 1_735_690_000_000L, userId),
            )
            val mismatchResult = runtime.paymentProcessor.reconcileQueuedEntitlementsIfPending(freeServer, userId, AppActorCustomerInfo.empty)
            assertFalse(mismatchResult.preservedQueued)
        }
    }

    @Test
    fun `syncPurchases and drainReceiptQueueAndRefreshCustomer preserve queued premium on retryable error`() = runBlocking {
        val userId = "user_sync_drain_q"
        val purchase = subPurchase(
            productId = PRO_PRODUCT_ID,
            basePlanId = PRO_BASE_PLAN_ID,
            token = "tok_sync_drain",
            purchaseTimeMillis = 1_735_690_000_000L,
            appUserId = userId,
        )
        AppActor.storeAdapterFactory = { QueuedFakeStoreAdapter(activePurchases = listOf(purchase)) }

        TestBackendServer { request ->
            val path = request.path?.substringBefore("?").orEmpty()
            when {
                path.endsWith("/offerings") -> jsonResponse(offeringsPayload())
                path == "/v1/payment/receipts/google" -> jsonResponse("""{"error":{"code":"retryable_error","message":"try again"}}""", 503)
                path == "/v1/customers/$userId" -> jsonResponse(customerJson("req_free", userId, "2025-01-01T00:00:00Z"))
                else -> jsonResponse("{}", 404)
            }
        }.use { backend ->
            AppActor.configure(localConfig(backend.baseUrl, userId))
            AppActor.awaitBootstrapForTests()
            AppActor.offerings(forceRefresh = true)
            currentRuntime().receiptQueueStore.upsert(
                queuedItemFor(userId, "tok_sync_drain", PRO_PRODUCT_ID, PRO_BASE_PLAN_ID, AppActorReceiptQueuePhase.NeedsPost),
            )

            val synced = AppActor.syncPurchases()
            assertTrue(synced.hasActiveEntitlement("premium"))
            assertTrue(synced.isComputedOffline)
            assertEquals(AppActorVerificationResult.VerifiedOnDevice, synced.verification)

            val drained = AppActor.drainReceiptQueueAndRefreshCustomer()
            assertTrue(drained.hasActiveEntitlement("premium"))
            assertTrue(drained.isComputedOffline)
            assertEquals(AppActorVerificationResult.VerifiedOnDevice, drained.verification)
        }
    }

    @Test
    fun `reconciled snapshotDate respects server requestDate and preserves published Play metadata`() = runBlocking {
        val userId = "user_reconcile_dates"
        val purchase = subPurchase(
            productId = PRO_PRODUCT_ID,
            basePlanId = PRO_BASE_PLAN_ID,
            token = "tok_dates",
            purchaseTimeMillis = 1_735_689_600_000L, // 2025-01-01T00:00:00Z
            appUserId = userId,
        )
        AppActor.storeAdapterFactory = { QueuedFakeStoreAdapter(activePurchases = listOf(purchase)) }

        TestBackendServer { request ->
            val path = request.path?.substringBefore("?").orEmpty()
            when {
                path.endsWith("/offerings") -> jsonResponse(offeringsPayload())
                path == "/v1/customers/$userId" -> jsonResponse(customerJson("req_free", userId, "2025-01-01T00:00:00Z"))
                else -> jsonResponse("{}", 404)
            }
        }.use { backend ->
            AppActor.configure(localConfig(backend.baseUrl, userId))
            AppActor.awaitBootstrapForTests()
            AppActor.offerings(forceRefresh = true)
            val runtime = currentRuntime()
            runtime.receiptQueueStore.upsert(
                queuedItemFor(userId, "tok_dates", PRO_PRODUCT_ID, PRO_BASE_PLAN_ID, AppActorReceiptQueuePhase.NeedsPost),
            )
            val serverRequestDate = Instant.parse("2035-01-01T00:00:00Z")
            val publishedExpiry = Instant.parse("2030-06-01T00:00:00Z")
            val published = AppActorCustomerInfo(
                appUserId = userId,
                isComputedOffline = true,
                verification = AppActorVerificationResult.VerifiedOnDevice,
                entitlements = mapOf(
                    "premium" to AppActorEntitlementInfo(
                        identifier = "premium",
                        isActive = true,
                        productIdentifier = PRO_PRODUCT_ID,
                        basePlanId = PRO_BASE_PLAN_ID,
                        periodType = AppActorPeriodType.Trial,
                        expirationDate = publishedExpiry,
                        store = AppActorStore.PlayStore,
                    ),
                ),
            )
            val serverFree = AppActorCustomerInfo(
                appUserId = userId,
                snapshotDate = null,
                requestDate = serverRequestDate,
            )

            val reconciled = runtime.paymentProcessor.reconcileQueuedEntitlementsIfPending(serverFree, userId, published)
            assertTrue(reconciled.preservedQueued)
            assertEquals(serverRequestDate, reconciled.customerInfo.snapshotDate)
            val premium = requireNotNull(reconciled.customerInfo.entitlements["premium"])
            assertEquals(AppActorPeriodType.Trial, premium.periodType)
            assertEquals(publishedExpiry, premium.expirationDate)
        }
    }

    @Test
    fun `isSnapshotOlderThan rejects older offline snapshot`() {
        val olderOffline = AppActorCustomerInfo(
            appUserId = "user_ord",
            snapshotDate = Instant.parse("2025-01-01T00:00:00Z"),
            isComputedOffline = true,
        )
        val newerOffline = olderOffline.copy(snapshotDate = Instant.parse("2025-01-02T00:00:00Z"))
        val olderServer = olderOffline.copy(isComputedOffline = false)

        assertTrue(olderOffline.isSnapshotOlderThan(newerOffline))
        assertFalse(newerOffline.isSnapshotOlderThan(olderOffline))
        assertFalse(olderServer.isSnapshotOlderThan(newerOffline))
    }

    @Test
    fun `restorePurchases preserves queued premium on retryable_error and yields on settled server response`() = runBlocking {
        val userId = "user_restore_q"
        val targetUserId = "user_restore_target"
        val purchase = subPurchase(
            productId = PRO_PRODUCT_ID,
            basePlanId = PRO_BASE_PLAN_ID,
            token = "tok_restore_q",
            purchaseTimeMillis = 1_735_690_000_000L,
            appUserId = userId,
        )
        val adapter = QueuedFakeStoreAdapter(activePurchases = listOf(purchase))
        AppActor.storeAdapterFactory = { adapter }

        val restoreMode = AtomicReference("retryable_free")
        val callbackInfos = CopyOnWriteArrayList<AppActorCustomerInfo>()
        AppActor.onCustomerInfoChanged = { callbackInfos += it }

        TestBackendServer { request ->
            val path = request.path?.substringBefore("?").orEmpty()
            when {
                path.endsWith("/offerings") -> jsonResponse(offeringsPayload())
                path == "/v1/customers/$userId" -> jsonResponse(customerJson("req_free", userId, "2025-01-01T00:00:00Z"))
                path == "/v1/payment/restore/google" -> when (restoreMode.get()) {
                    "retryable_free" -> jsonResponse(
                        """
                        {
                          "requestId": "req_restore_retry",
                          "appUserId": "$userId",
                          "snapshotDate": "2025-01-01T00:05:00Z",
                          "restoredCount": 0,
                          "transferred": false,
                          "results": [
                            {
                              "purchaseToken": "tok_restore_q",
                              "productId": "$PRO_PRODUCT_ID",
                              "basePlanId": "$PRO_BASE_PLAN_ID",
                              "status": "retryable_error",
                              "message": "temporary failure"
                            }
                          ],
                          "customer": {
                            "entitlements": {},
                            "subscriptions": {},
                            "nonSubscriptions": {}
                          }
                        }
                        """.trimIndent(),
                    )
                    "settled_free" -> jsonResponse(
                        """
                        {
                          "requestId": "req_restore_settled_free",
                          "appUserId": "$userId",
                          "snapshotDate": "2025-01-01T00:10:00Z",
                          "restoredCount": 1,
                          "transferred": false,
                          "results": [
                            {
                              "purchaseToken": "tok_restore_q",
                              "productId": "$PRO_PRODUCT_ID",
                              "basePlanId": "$PRO_BASE_PLAN_ID",
                              "status": "synced"
                            }
                          ],
                          "customer": {
                            "entitlements": {},
                            "subscriptions": {},
                            "nonSubscriptions": {}
                          }
                        }
                        """.trimIndent(),
                    )
                    "settled_premium" -> jsonResponse(
                        """
                        {
                          "requestId": "req_restore_settled_pro",
                          "appUserId": "$userId",
                          "snapshotDate": "2025-01-01T00:15:00Z",
                          "restoredCount": 1,
                          "transferred": false,
                          "results": [
                            {
                              "purchaseToken": "tok_restore_q",
                              "productId": "$PRO_PRODUCT_ID",
                              "basePlanId": "$PRO_BASE_PLAN_ID",
                              "status": "synced"
                            }
                          ],
                          "customer": {
                            "entitlements": {
                              "premium": {
                                "isActive": true,
                                "status": "active",
                                "productId": "$PRO_PRODUCT_ID",
                                "basePlanId": "$PRO_BASE_PLAN_ID",
                                "store": "play_store",
                                "expiresAt": "2030-01-01T00:00:00Z"
                              }
                            },
                            "subscriptions": {},
                            "nonSubscriptions": {}
                          }
                        }
                        """.trimIndent(),
                    )
                    else -> jsonResponse(
                        """
                        {
                          "requestId": "req_restore_transfer",
                          "appUserId": "$targetUserId",
                          "snapshotDate": "2025-01-01T00:20:00Z",
                          "restoredCount": 0,
                          "transferred": true,
                          "results": [],
                          "customer": {
                            "entitlements": {},
                            "subscriptions": {},
                            "nonSubscriptions": {}
                          }
                        }
                        """.trimIndent(),
                    )
                }
                else -> jsonResponse("{}", 404)
            }
        }.use { backend ->
            AppActor.configure(localConfig(backend.baseUrl, userId))
            AppActor.awaitBootstrapForTests()
            AppActor.offerings(forceRefresh = true)
            shadowOf(Looper.getMainLooper()).idle()

            // Retryable error + Free keeps queued offline Premium across all surfaces.
            callbackInfos.clear()
            val retryable = AppActor.restorePurchases()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(retryable.hasActiveEntitlement("premium"))
            assertTrue(retryable.isComputedOffline)
            assertEquals(retryable, AppActor.customerInfo)
            assertEquals(retryable, AppActor.customerInfoFlow.value)
            assertEquals(retryable, callbackInfos.last())

            // Settled authoritative Free clears offline Premium.
            restoreMode.set("settled_free")
            val settledFree = AppActor.restorePurchases()
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(settledFree.hasActiveEntitlement("premium"))
            assertFalse(settledFree.isComputedOffline)
            assertEquals(settledFree, AppActor.customerInfo)
            assertEquals(settledFree, AppActor.customerInfoFlow.value)
            assertEquals(settledFree, callbackInfos.last())

            // Settled authoritative Premium wins.
            restoreMode.set("settled_premium")
            val settledPremium = AppActor.restorePurchases()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(settledPremium.hasActiveEntitlement("premium"))
            assertFalse(settledPremium.isComputedOffline)
            assertEquals(settledPremium, AppActor.customerInfo)

            // Account transfer with queued item owned by old user must not leak to target user.
            val oldUserPurchase = subPurchase(
                productId = PRO_PRODUCT_ID,
                basePlanId = PRO_BASE_PLAN_ID,
                token = "tok_old_user_only",
                purchaseTimeMillis = 1_735_690_000_000L,
                appUserId = userId,
            )
            currentRuntime().receiptQueueStore.clear()
            currentRuntime().receiptQueueStore.upsert(
                queuedItemFor(userId, "tok_old_user_only", PRO_PRODUCT_ID, PRO_BASE_PLAN_ID, AppActorReceiptQueuePhase.NeedsPost),
            )
            adapter.activePurchases = listOf(oldUserPurchase)
            restoreMode.set("transfer_free")
            val transferred = AppActor.restorePurchases()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(targetUserId, transferred.appUserId)
            assertFalse(transferred.hasActiveEntitlement("premium"))
            assertFalse(transferred.isComputedOffline)
            assertEquals(transferred, AppActor.customerInfo)
        }
    }

    @Test
    fun `background permanent rejection revokes sole queued offline premium without getCustomerInfo while preserving cached Stripe or transient failure`() = runBlocking {
        // Case 1: Sole queued receipt permanently rejected clears offline Premium with zero extra GET /v1/customers.
        val userId = "user_bg_reject"
        val purchase = subPurchase(
            productId = PRO_PRODUCT_ID,
            basePlanId = PRO_BASE_PLAN_ID,
            token = "tok_bg_reject",
            purchaseTimeMillis = 1_735_690_000_000L,
            appUserId = userId,
        )
        val adapter = QueuedFakeStoreAdapter(
            activePurchases = emptyList(),
            launchResult = AppActorStorePurchaseLaunchResult.Purchased(listOf(purchase)),
            onLaunchPurchase = { activePurchases = listOf(purchase) },
        )
        AppActor.storeAdapterFactory = { adapter }

        val customerCalls = AtomicInteger(0)
        val receiptMode = AtomicReference("503")
        val callbackInfos = CopyOnWriteArrayList<AppActorCustomerInfo>()
        AppActor.onCustomerInfoChanged = { callbackInfos += it }

        TestBackendServer { request ->
            val path = request.path?.substringBefore("?").orEmpty()
            when {
                path.endsWith("/offerings") -> jsonResponse(offeringsPayload())
                path == "/v1/customers/$userId" -> {
                    customerCalls.incrementAndGet()
                    jsonResponse(customerJson("req_free_$userId", userId, "2025-01-01T00:00:00Z"))
                }
                path == "/v1/payment/receipts/google" -> when (receiptMode.get()) {
                    "503" -> jsonResponse("""{"error":{"code":"temp","message":"down"}}""", 503)
                    else -> jsonResponse(
                        """{"status":"permanent_error","error":{"code":"invalid_receipt","message":"rejected"}}""",
                        200,
                    )
                }
                else -> jsonResponse("{}", 404)
            }
        }.use { backend ->
            AppActor.configure(localConfig(backend.baseUrl, userId))
            AppActor.awaitBootstrapForTests()
            AppActor.offerings(forceRefresh = true)
            assertTrue(AppActor.purchase(Activity(), monthlyPackage()) is AppActorPurchaseResult.Queued)
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(AppActor.customerInfo.hasActiveEntitlement("premium"))
            assertTrue(AppActor.customerInfo.isComputedOffline)

            // Transient 503 during background drain keeps offline Premium intact.
            val queueStore = currentRuntime().receiptQueueStore
            queueStore.snapshot().forEach { queueStore.update(it.copy(nextRetryAtMillis = 0L)) }
            val callsBeforeTransient = customerCalls.get()
            currentRuntime().paymentProcessor.drainForScheduler()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(callsBeforeTransient, customerCalls.get())
            assertTrue(AppActor.customerInfo.hasActiveEntitlement("premium"))
            assertTrue(AppActor.customerInfo.isComputedOffline)

            // Permanent rejection immediately clears offline Premium with zero GET /v1/customers.
            callbackInfos.clear()
            receiptMode.set("permanent_error")
            queueStore.snapshot().forEach { queueStore.update(it.copy(nextRetryAtMillis = 0L)) }
            val callsBeforeReject = customerCalls.get()
            currentRuntime().paymentProcessor.drainForScheduler()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(1, queueStore.deadLetteredCount())
            assertEquals(callsBeforeReject, customerCalls.get())
            assertFalse(AppActor.customerInfo.hasActiveEntitlement("premium"))
            assertFalse(AppActor.customerInfoFlow.value.hasActiveEntitlement("premium"))
            assertTrue(callbackInfos.isNotEmpty())
            assertFalse(callbackInfos.last().hasActiveEntitlement("premium"))
        }

        // Case 2: Cached active Stripe entitlement is preserved when queued Play receipt is permanently rejected.
        resetApiTestState()
        val stripeUserId = "user_bg_reject_stripe"
        val stripePlayPurchase = subPurchase(
            productId = PRO_PRODUCT_ID,
            basePlanId = PRO_BASE_PLAN_ID,
            token = "tok_bg_reject_stripe",
            purchaseTimeMillis = 1_735_690_000_000L,
            appUserId = stripeUserId,
        )
        val stripeAdapter = QueuedFakeStoreAdapter(
            activePurchases = emptyList(),
            launchResult = AppActorStorePurchaseLaunchResult.Purchased(listOf(stripePlayPurchase)),
            onLaunchPurchase = { activePurchases = listOf(stripePlayPurchase) },
        )
        AppActor.storeAdapterFactory = { stripeAdapter }

        val stripeCustomerCalls = AtomicInteger(0)
        val stripeReceiptMode = AtomicReference("503")
        TestBackendServer { request ->
            val path = request.path?.substringBefore("?").orEmpty()
            when {
                path.endsWith("/offerings") -> jsonResponse(offeringsPayload())
                path == "/v1/customers/$stripeUserId" -> {
                    stripeCustomerCalls.incrementAndGet()
                    jsonResponse(
                        """
                        {
                          "requestId": "req_stripe_cached",
                          "appUserId": "$stripeUserId",
                          "snapshotDate": "2025-01-01T00:00:00Z",
                          "customer": {
                            "entitlements": {
                              "stripe_pro": {
                                "isActive": true,
                                "status": "active",
                                "productId": "stripe_prod",
                                "store": "stripe",
                                "expiresAt": "2030-01-01T00:00:00Z"
                              }
                            },
                            "subscriptions": {},
                            "nonSubscriptions": {}
                          }
                        }
                        """.trimIndent(),
                    )
                }
                path == "/v1/payment/receipts/google" -> when (stripeReceiptMode.get()) {
                    "503" -> jsonResponse("""{"error":{"code":"temp","message":"down"}}""", 503)
                    else -> jsonResponse(
                        """{"status":"permanent_error","error":{"code":"invalid_receipt","message":"rejected"}}""",
                        200,
                    )
                }
                else -> jsonResponse("{}", 404)
            }
        }.use { backend ->
            AppActor.configure(localConfig(backend.baseUrl, stripeUserId))
            AppActor.awaitBootstrapForTests()
            AppActor.offerings(forceRefresh = true)
            assertTrue(AppActor.purchase(Activity(), monthlyPackage()) is AppActorPurchaseResult.Queued)
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(AppActor.customerInfo.hasActiveEntitlement("premium"))
            assertTrue(AppActor.customerInfo.hasActiveEntitlement("stripe_pro"))

            stripeReceiptMode.set("permanent_error")
            val stripeQueueStore = currentRuntime().receiptQueueStore
            stripeQueueStore.snapshot().forEach { stripeQueueStore.update(it.copy(nextRetryAtMillis = 0L)) }
            val callsBeforeReject = stripeCustomerCalls.get()
            currentRuntime().paymentProcessor.drainAll()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(1, stripeQueueStore.deadLetteredCount())
            assertEquals(callsBeforeReject, stripeCustomerCalls.get())
            assertFalse(AppActor.customerInfo.hasActiveEntitlement("premium"))
            assertTrue(AppActor.customerInfo.hasActiveEntitlement("stripe_pro"))
            assertEquals(AppActorStore.Stripe, AppActor.customerInfo.entitlements["stripe_pro"]?.store)
            assertEquals(AppActor.customerInfo, AppActor.customerInfoFlow.value)
        }
    }

    @Test
    fun `reconcileQueuedEntitlementsIfPending enriches missing basePlanId and offerId without overwriting different plan`() = runBlocking {
        val userId = "user_queued_enrich_plan"
        val purchase = AppActorStorePurchase(
            productId = PRO_PRODUCT_ID,
            productType = AppActorProductType.Subscription,
            purchaseToken = "tok_enrich_plan",
            purchaseTimeMillis = 1_735_690_000_000L,
            purchaseState = AppActorStorePurchaseState.Purchased,
            basePlanId = PRO_BASE_PLAN_ID,
            offerId = "intro7d",
            isAutoRenewing = true,
            obfuscatedAccountId = appActorGoogleObfuscatedAccountId(userId),
        )
        AppActor.storeAdapterFactory = { QueuedFakeStoreAdapter(activePurchases = listOf(purchase)) }

        TestBackendServer { request ->
            val path = request.path?.substringBefore("?").orEmpty()
            when {
                path.endsWith("/offerings") -> jsonResponse(offeringsPayload())
                path == "/v1/customers/$userId" -> jsonResponse(customerJson("req_free", userId, "2025-01-01T00:00:00Z"))
                else -> jsonResponse("{}", 404)
            }
        }.use { backend ->
            AppActor.configure(localConfig(backend.baseUrl, userId))
            AppActor.awaitBootstrapForTests()
            AppActor.offerings(forceRefresh = true)
            val runtime = currentRuntime()
            runtime.receiptQueueStore.upsert(
                queuedItemFor(userId, "tok_enrich_plan", PRO_PRODUCT_ID, PRO_BASE_PLAN_ID, AppActorReceiptQueuePhase.NeedsPost)
                    .copy(offerId = "intro7d", isAutoRenewing = true),
            )
            val expiry = Instant.parse("2030-01-01T00:00:00Z")

            // Missing basePlanId and offerId get filled while keeping willRenew and expirationDate.
            val missingPlanServer = AppActorCustomerInfo(
                appUserId = userId,
                snapshotDate = Instant.parse("2025-01-01T00:00:00Z"),
                entitlements = mapOf(
                    "premium" to AppActorEntitlementInfo(
                        identifier = "premium",
                        isActive = true,
                        productIdentifier = PRO_PRODUCT_ID,
                        basePlanId = null,
                        offerId = null,
                        willRenew = true,
                        expirationDate = expiry,
                        store = AppActorStore.PlayStore,
                    ),
                ),
            )
            val enriched = runtime.paymentProcessor.reconcileQueuedEntitlementsIfPending(
                missingPlanServer,
                userId,
                AppActorCustomerInfo.empty,
            )
            assertTrue(enriched.preservedQueued)
            val enrichedPremium = requireNotNull(enriched.customerInfo.entitlements["premium"])
            assertEquals(PRO_BASE_PLAN_ID, enrichedPremium.basePlanId)
            assertEquals("intro7d", enrichedPremium.offerId)
            assertTrue(enrichedPremium.willRenew)
            assertEquals(expiry, enrichedPremium.expirationDate)

            // Different populated basePlanId must not be overwritten.
            val differentPlanServer = missingPlanServer.copy(
                entitlements = mapOf(
                    "premium" to missingPlanServer.entitlements.getValue("premium").copy(
                        basePlanId = "annual001",
                        offerId = "annual_offer",
                    ),
                ),
            )
            val untouched = runtime.paymentProcessor.reconcileQueuedEntitlementsIfPending(
                differentPlanServer,
                userId,
                AppActorCustomerInfo.empty,
            )
            assertFalse(untouched.preservedQueued)
            val untouchedPremium = requireNotNull(untouched.customerInfo.entitlements["premium"])
            assertEquals("annual001", untouchedPremium.basePlanId)
            assertEquals("annual_offer", untouchedPremium.offerId)
        }
    }

    @Test
    fun `live Play purchase update permanent rejection clears sole offline premium without getCustomerInfo`() = runBlocking {
        val userId = "user_live_reject"
        val purchase = subPurchase(
            productId = PRO_PRODUCT_ID,
            basePlanId = PRO_BASE_PLAN_ID,
            token = "tok_live_reject",
            purchaseTimeMillis = 1_735_690_000_000L,
            appUserId = userId,
        )
        val liveUpdates = MutableSharedFlow<List<AppActorStorePurchase>>()
        val adapter = QueuedFakeStoreAdapter(
            activePurchases = emptyList(),
            launchResult = AppActorStorePurchaseLaunchResult.Purchased(listOf(purchase)),
            purchaseUpdatesFlow = liveUpdates,
            onLaunchPurchase = { activePurchases = listOf(purchase) },
        )
        AppActor.storeAdapterFactory = { adapter }

        val customerCalls = AtomicInteger(0)
        val receiptMode = AtomicReference("503")
        val callbackInfos = CopyOnWriteArrayList<AppActorCustomerInfo>()
        AppActor.onCustomerInfoChanged = { callbackInfos += it }

        TestBackendServer { request ->
            val path = request.path?.substringBefore("?").orEmpty()
            when {
                path.endsWith("/offerings") -> jsonResponse(offeringsPayload())
                path == "/v1/customers/$userId" -> {
                    customerCalls.incrementAndGet()
                    jsonResponse(customerJson("req_free_$userId", userId, "2025-01-01T00:00:00Z"))
                }
                path == "/v1/payment/receipts/google" -> when (receiptMode.get()) {
                    "503" -> jsonResponse("""{"error":{"code":"temp","message":"down"}}""", 503)
                    else -> jsonResponse(
                        """{"status":"permanent_error","error":{"code":"invalid_receipt","message":"rejected"}}""",
                        200,
                    )
                }
                else -> jsonResponse("{}", 404)
            }
        }.use { backend ->
            AppActor.configure(localConfig(backend.baseUrl, userId))
            AppActor.awaitBootstrapForTests()
            AppActor.offerings(forceRefresh = true)
            assertTrue(AppActor.purchase(Activity(), monthlyPackage()) is AppActorPurchaseResult.Queued)
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(AppActor.customerInfo.hasActiveEntitlement("premium"))
            assertTrue(AppActor.customerInfo.isComputedOffline)

            withTimeout(5_000L) {
                while (liveUpdates.subscriptionCount.value == 0) {
                    kotlinx.coroutines.delay(10)
                }
            }

            callbackInfos.clear()
            receiptMode.set("permanent_error")
            val queueStore = currentRuntime().receiptQueueStore
            queueStore.snapshot().forEach { queueStore.update(it.copy(nextRetryAtMillis = 0L)) }
            val callsBeforeReject = customerCalls.get()

            liveUpdates.emit(listOf(purchase))
            withTimeout(5_000L) {
                while (queueStore.deadLetteredCount() == 0 || AppActor.customerInfo.hasActiveEntitlement("premium")) {
                    kotlinx.coroutines.delay(10)
                }
            }
            shadowOf(Looper.getMainLooper()).idle()

            assertEquals(1, queueStore.deadLetteredCount())
            assertEquals(callsBeforeReject, customerCalls.get())
            assertFalse(AppActor.customerInfo.hasActiveEntitlement("premium"))
            assertFalse(AppActor.customerInfoFlow.value.hasActiveEntitlement("premium"))
            assertTrue(callbackInfos.isNotEmpty())
            assertFalse(callbackInfos.last().hasActiveEntitlement("premium"))
        }
    }

    @Test
    fun `background drain accepting receipt A while receipt B stays 503 preserves receipt B offline premium`() = runBlocking {
        val userId = "user_bg_partial_drain"
        val purchaseA = AppActorStorePurchase(
            productId = ADDON_PRODUCT_ID,
            productType = AppActorProductType.NonConsumable,
            purchaseToken = "tok_drain_a",
            orderId = "GPA.tok_drain_a",
            purchaseTimeMillis = 1_735_690_000_000L,
            purchaseState = AppActorStorePurchaseState.Purchased,
            obfuscatedAccountId = appActorGoogleObfuscatedAccountId(userId),
        )
        val purchaseB = subPurchase(
            productId = PRO_PRODUCT_ID,
            basePlanId = PRO_BASE_PLAN_ID,
            token = "tok_drain_b",
            purchaseTimeMillis = 1_735_690_005_000L,
            appUserId = userId,
        )
        val adapter = QueuedFakeStoreAdapter(activePurchases = emptyList())
        AppActor.storeAdapterFactory = { adapter }

        val callbackInfos = CopyOnWriteArrayList<AppActorCustomerInfo>()
        AppActor.onCustomerInfoChanged = { callbackInfos += it }

        TestBackendServer { request ->
            val path = request.path?.substringBefore("?").orEmpty()
            val body = request.body.readUtf8()
            when {
                path.endsWith("/offerings") -> jsonResponse(
                    """
                    {
                      "requestId": "req_off_partial",
                      "data": {
                        "offerings": [],
                        "productEntitlements": {
                          "android:$ADDON_PRODUCT_ID": ["ent_a"],
                          "android:$PRO_PRODUCT_ID:$PRO_BASE_PLAN_ID": ["premium"]
                        }
                      }
                    }
                    """.trimIndent(),
                )
                path == "/v1/customers/$userId" -> jsonResponse(customerJson("req_free_$userId", userId, "2025-01-01T00:00:00Z"))
                path == "/v1/payment/receipts/google" -> {
                    if (body.contains("tok_drain_a")) {
                        jsonResponse(
                            """
                            {
                              "status": "ok",
                              "requestId": "req_rcpt_a",
                              "snapshotDate": "2026-12-21T21:00:00Z",
                              "acknowledgePurchase": false,
                              "consumePurchase": false,
                              "customer": {
                                "entitlements": {
                                  "ent_a": {
                                    "isActive": true,
                                    "status": "active",
                                    "productId": "$ADDON_PRODUCT_ID",
                                    "store": "play_store"
                                  }
                                },
                                "subscriptions": {},
                                "nonSubscriptions": {}
                              }
                            }
                            """.trimIndent(),
                        )
                    } else {
                        jsonResponse("""{"error":{"code":"temp","message":"down"}}""", 503)
                    }
                }
                else -> jsonResponse("{}", 404)
            }
        }.use { backend ->
            AppActor.configure(localConfig(backend.baseUrl, userId))
            AppActor.awaitBootstrapForTests()
            AppActor.offerings(forceRefresh = true)
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(AppActor.customerInfo.hasActiveEntitlement("ent_a"))
            assertFalse(AppActor.customerInfo.hasActiveEntitlement("premium"))

            adapter.activePurchases = listOf(purchaseA, purchaseB)
            val queueStore = currentRuntime().receiptQueueStore
            queueStore.upsert(
                queuedItemFor(
                    userId,
                    "tok_drain_a",
                    ADDON_PRODUCT_ID,
                    null,
                    AppActorReceiptQueuePhase.NeedsPost,
                    productType = "non_consumable",
                ).copy(nextRetryAtMillis = 0L),
            )
            queueStore.upsert(
                queuedItemFor(
                    userId,
                    "tok_drain_b",
                    PRO_PRODUCT_ID,
                    PRO_BASE_PLAN_ID,
                    AppActorReceiptQueuePhase.NeedsPost,
                ).copy(nextRetryAtMillis = 0L),
            )

            callbackInfos.clear()
            currentRuntime().paymentProcessor.drainForScheduler()
            shadowOf(Looper.getMainLooper()).idle()

            assertTrue(AppActor.customerInfo.hasActiveEntitlement("ent_a"))
            assertTrue(AppActor.customerInfo.hasActiveEntitlement("premium"))
            assertTrue(AppActor.customerInfo.isComputedOffline)
            assertEquals(AppActor.customerInfo, AppActor.customerInfoFlow.value)
            assertTrue(callbackInfos.isNotEmpty())
            assertEquals(AppActor.customerInfo, callbackInfos.last())
        }
    }

    @Test
    fun `consecutive queued purchases preserve earlier queued entitlement`() = runBlocking {
        val userId = "user_consecutive_queued"
        val proPurchase = subPurchase(
            productId = PRO_PRODUCT_ID,
            basePlanId = PRO_BASE_PLAN_ID,
            token = "tok_seq_pro",
            purchaseTimeMillis = 1_735_690_000_000L,
            appUserId = userId,
        )
        val noAdsPurchase = AppActorStorePurchase(
            productId = NO_ADS_PRODUCT_ID,
            productType = AppActorProductType.NonConsumable,
            purchaseToken = "tok_seq_no_ads",
            orderId = "GPA.tok_seq_no_ads",
            purchaseTimeMillis = 1_735_690_005_000L,
            purchaseState = AppActorStorePurchaseState.Purchased,
            obfuscatedAccountId = appActorGoogleObfuscatedAccountId(userId),
        )
        val noAdsPackage = AppActorPackage(
            id = "pkg_no_ads",
            packageType = AppActorPackageType.Lifetime,
            store = AppActorStore.PlayStore,
            productId = NO_ADS_PRODUCT_ID,
            storeProductId = NO_ADS_PRODUCT_ID,
            productType = AppActorProductType.NonConsumable,
            localizedPriceString = "$9.99",
            price = 9.99,
            currencyCode = "USD",
        )
        val adapter = QueuedFakeStoreAdapter(
            activePurchases = emptyList(),
            launchResult = AppActorStorePurchaseLaunchResult.Purchased(listOf(proPurchase)),
            onLaunchPurchase = { activePurchases = activePurchases + proPurchase },
        )
        AppActor.storeAdapterFactory = { adapter }

        val callbackInfos = CopyOnWriteArrayList<AppActorCustomerInfo>()
        AppActor.onCustomerInfoChanged = { callbackInfos += it }

        TestBackendServer { request ->
            val path = request.path?.substringBefore("?").orEmpty()
            when {
                path.endsWith("/offerings") -> jsonResponse(
                    """
                    {
                      "requestId": "req_off_seq",
                      "data": {
                        "offerings": [],
                        "productEntitlements": {
                          "android:$PRO_PRODUCT_ID:$PRO_BASE_PLAN_ID": ["premium"],
                          "android:$NO_ADS_PRODUCT_ID": ["no_ads"]
                        }
                      }
                    }
                    """.trimIndent(),
                )
                path == "/v1/customers/$userId" -> jsonResponse(
                    customerJson("req_free_seq", userId, "2025-01-01T00:00:00Z"),
                )
                path == "/v1/payment/receipts/google" -> jsonResponse(
                    """{"error":{"code":"temp","message":"down"}}""",
                    503,
                )
                else -> jsonResponse("{}", 404)
            }
        }.use { backend ->
            AppActor.configure(localConfig(backend.baseUrl, userId))
            AppActor.awaitBootstrapForTests()
            AppActor.offerings(forceRefresh = true)
            shadowOf(Looper.getMainLooper()).idle()

            val firstResult = AppActor.purchase(Activity(), monthlyPackage())
            assertTrue(firstResult is AppActorPurchaseResult.Queued)
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(AppActor.customerInfo.hasActiveEntitlement("premium"))

            adapter.launchResult = AppActorStorePurchaseLaunchResult.Purchased(listOf(noAdsPurchase))
            adapter.onLaunchPurchase = { activePurchases = activePurchases + noAdsPurchase }
            callbackInfos.clear()

            val secondResult = AppActor.purchase(Activity(), noAdsPackage)
            assertTrue(secondResult is AppActorPurchaseResult.Queued)
            shadowOf(Looper.getMainLooper()).idle()

            val secondInfo = requireNotNull((secondResult as AppActorPurchaseResult.Queued).customerInfo)
            assertTrue(secondInfo.isComputedOffline)
            assertTrue(secondInfo.hasActiveEntitlement("premium"))
            assertTrue(secondInfo.hasActiveEntitlement("no_ads"))
            assertTrue(AppActor.customerInfo.hasActiveEntitlement("premium"))
            assertTrue(AppActor.customerInfo.hasActiveEntitlement("no_ads"))
            assertTrue(AppActor.customerInfoFlow.value.hasActiveEntitlement("premium"))
            assertTrue(AppActor.customerInfoFlow.value.hasActiveEntitlement("no_ads"))
            assertTrue(callbackInfos.isNotEmpty())
            assertTrue(callbackInfos.last().hasActiveEntitlement("premium"))
            assertTrue(callbackInfos.last().hasActiveEntitlement("no_ads"))
        }
    }

    @Test
    fun `syncPurchases and drainReceiptQueueAndRefreshCustomer revoke rejected offline premium even when follow-up getCustomerInfo fails`() = runBlocking {
        suspend fun verifyRejectionRevocation(
            userId: String,
            token: String,
            trigger: suspend () -> Unit,
        ) {
            AppActor.reset()
            val purchase = subPurchase(
                productId = PRO_PRODUCT_ID,
                basePlanId = PRO_BASE_PLAN_ID,
                token = token,
                purchaseTimeMillis = 1_735_690_000_000L,
                appUserId = userId,
            )
            val adapter = QueuedFakeStoreAdapter(
                activePurchases = emptyList(),
                launchResult = AppActorStorePurchaseLaunchResult.Purchased(listOf(purchase)),
                onLaunchPurchase = { activePurchases = listOf(purchase) },
            )
            AppActor.storeAdapterFactory = { adapter }

            val failCustomer = AtomicReference(false)
            val receiptMode = AtomicReference("503")
            val followUpGetCount = AtomicInteger(0)
            val infoAtFollowUpGet = AtomicReference<AppActorCustomerInfo?>()
            val flowAtFollowUpGet = AtomicReference<AppActorCustomerInfo?>()
            val deadLetteredAtFollowUpGet = AtomicInteger(-1)

            TestBackendServer { request ->
                val path = request.path?.substringBefore("?").orEmpty()
                when {
                    path.endsWith("/offerings") -> jsonResponse(offeringsPayload())
                    path == "/v1/customers/$userId" -> {
                        if (failCustomer.get()) {
                            if (followUpGetCount.incrementAndGet() == 1) {
                                deadLetteredAtFollowUpGet.set(currentRuntime().receiptQueueStore.deadLetteredCount())
                                infoAtFollowUpGet.set(AppActor.customerInfo)
                                flowAtFollowUpGet.set(AppActor.customerInfoFlow.value)
                            }
                            jsonResponse("""{"error":{"code":"unavailable","message":"down"}}""", 503)
                        } else {
                            jsonResponse(
                                """
                                {
                                  "requestId": "req_stripe_base_$userId",
                                  "appUserId": "$userId",
                                  "snapshotDate": "2025-01-01T00:00:00Z",
                                  "customer": {
                                    "entitlements": {
                                      "stripe_addon": {
                                        "isActive": true,
                                        "status": "active",
                                        "productId": "stripe_addon_prod",
                                        "store": "stripe",
                                        "expiresAt": "2030-01-01T00:00:00Z"
                                      }
                                    },
                                    "subscriptions": {},
                                    "nonSubscriptions": {}
                                  }
                                }
                                """.trimIndent(),
                            )
                        }
                    }
                    path == "/v1/payment/sync/google" -> jsonResponse("{}", 200)
                    path == "/v1/payment/receipts/google" -> when (receiptMode.get()) {
                        "permanent_error" -> jsonResponse(
                            """{"status":"permanent_error","error":{"code":"invalid_receipt","message":"rejected"}}""",
                            200,
                        )
                        else -> jsonResponse("""{"error":{"code":"temp","message":"down"}}""", 503)
                    }
                    else -> jsonResponse("{}", 404)
                }
            }.use { backend ->
                AppActor.configure(localConfig(backend.baseUrl, userId))
                AppActor.awaitBootstrapForTests()
                AppActor.offerings(forceRefresh = true)
                assertTrue(AppActor.purchase(Activity(), monthlyPackage()) is AppActorPurchaseResult.Queued)
                shadowOf(Looper.getMainLooper()).idle()

                assertTrue(AppActor.customerInfo.hasActiveEntitlement("premium"))
                assertTrue(AppActor.customerInfo.hasActiveEntitlement("stripe_addon"))
                assertTrue(AppActor.customerInfo.isComputedOffline)

                val queueStore = currentRuntime().receiptQueueStore
                queueStore.snapshot().forEach { queueStore.update(it.copy(nextRetryAtMillis = 0L)) }
                receiptMode.set("permanent_error")
                failCustomer.set(true)

                // Note: refreshCurrentUsersCustomerInfo uses forceRefresh = false, so when a cached
                // Stripe customer exists on disk, a 503 response falls back to cache instead of throwing.
                // Capturing SDK state when the follow-up GET hits the server proves permanent-rejection
                // re-evaluation already revoked offline premium BEFORE the GET completed.
                trigger()
                shadowOf(Looper.getMainLooper()).idle()

                assertTrue(followUpGetCount.get() >= 1)
                assertEquals(1, deadLetteredAtFollowUpGet.get())
                val preGetInfo = requireNotNull(infoAtFollowUpGet.get())
                val preGetFlow = requireNotNull(flowAtFollowUpGet.get())
                assertFalse(preGetInfo.hasActiveEntitlement("premium"))
                assertFalse(preGetFlow.hasActiveEntitlement("premium"))
                assertTrue(preGetInfo.hasActiveEntitlement("stripe_addon"))
                assertEquals(AppActorStore.Stripe, preGetInfo.entitlements["stripe_addon"]?.store)
                assertTrue(preGetFlow.hasActiveEntitlement("stripe_addon"))
                assertEquals(AppActorStore.Stripe, preGetFlow.entitlements["stripe_addon"]?.store)

                assertEquals(1, queueStore.deadLetteredCount())
                assertFalse(AppActor.customerInfo.hasActiveEntitlement("premium"))
                assertFalse(AppActor.customerInfoFlow.value.hasActiveEntitlement("premium"))
                assertTrue(AppActor.customerInfo.hasActiveEntitlement("stripe_addon"))
                assertEquals(AppActorStore.Stripe, AppActor.customerInfo.entitlements["stripe_addon"]?.store)
                assertTrue(AppActor.customerInfoFlow.value.hasActiveEntitlement("stripe_addon"))
                assertEquals(AppActorStore.Stripe, AppActor.customerInfoFlow.value.entitlements["stripe_addon"]?.store)
            }
        }

        verifyRejectionRevocation("user_reject_sync", "tok_reject_sync") {
            AppActor.syncPurchases()
        }
        verifyRejectionRevocation("user_reject_drain", "tok_reject_drain") {
            AppActor.drainReceiptQueueAndRefreshCustomer()
        }
    }

    @Test
    fun `purchase returns newer customerInfo when concurrent newer snapshot wins before publish`() = runBlocking {
        val userId = "user_purchase_newer_wins"
        val purchase = subPurchase(
            productId = PRO_PRODUCT_ID,
            basePlanId = PRO_BASE_PLAN_ID,
            token = "tok_newer_wins",
            purchaseTimeMillis = 1_735_690_000_000L,
            appUserId = userId,
        )
        val acknowledgeEntered = CompletableDeferred<Unit>()
        val allowAcknowledgeFinish = CompletableDeferred<Unit>()
        val adapter = QueuedFakeStoreAdapter(
            activePurchases = emptyList(),
            launchResult = AppActorStorePurchaseLaunchResult.Purchased(listOf(purchase)),
            onLaunchPurchase = { activePurchases = listOf(purchase) },
            onAcknowledgePurchase = {
                acknowledgeEntered.complete(Unit)
                allowAcknowledgeFinish.await()
            },
        )
        AppActor.storeAdapterFactory = { adapter }

        val customerCalls = AtomicInteger(0)
        TestBackendServer { request ->
            val path = request.path?.substringBefore("?").orEmpty()
            when {
                path.endsWith("/offerings") -> jsonResponse(offeringsPayload())
                path == "/v1/customers/$userId" -> {
                    if (customerCalls.incrementAndGet() == 1) {
                        jsonResponse(customerJson("req_init_free", userId, "2025-01-01T00:00:00Z"))
                    } else {
                        jsonResponse(
                            """
                            {
                              "requestId": "req_newer_snapshot",
                              "appUserId": "$userId",
                              "snapshotDate": "2026-12-21T22:00:00Z",
                              "customer": {
                                "entitlements": {
                                  "premium": {
                                    "isActive": true,
                                    "status": "active",
                                    "productId": "$PRO_PRODUCT_ID",
                                    "basePlanId": "$PRO_BASE_PLAN_ID",
                                    "store": "play_store",
                                    "expiresAt": "2030-06-01T00:00:00Z"
                                  },
                                  "vip_bonus": {
                                    "isActive": true,
                                    "status": "active",
                                    "productId": "stripe_vip_bonus",
                                    "store": "stripe",
                                    "expiresAt": "2030-06-01T00:00:00Z"
                                  }
                                },
                                "subscriptions": {},
                                "nonSubscriptions": {}
                              }
                            }
                            """.trimIndent(),
                        )
                    }
                }
                path == "/v1/payment/receipts/google" -> jsonResponse(
                    """
                    {
                      "status": "ok",
                      "requestId": "req_older_purchase",
                      "snapshotDate": "2026-12-21T20:00:00Z",
                      "acknowledgePurchase": true,
                      "consumePurchase": false,
                      "customer": {
                        "entitlements": {
                          "premium": {
                            "isActive": true,
                            "status": "active",
                            "productId": "$PRO_PRODUCT_ID",
                            "basePlanId": "$PRO_BASE_PLAN_ID",
                            "store": "play_store",
                            "expiresAt": "2030-01-01T00:00:00Z"
                          }
                        },
                        "subscriptions": {},
                        "nonSubscriptions": {}
                      }
                    }
                    """.trimIndent(),
                )
                else -> jsonResponse("{}", 404)
            }
        }.use { backend ->
            AppActor.configure(localConfig(backend.baseUrl, userId))
            AppActor.awaitBootstrapForTests()
            AppActor.offerings(forceRefresh = true)
            shadowOf(Looper.getMainLooper()).idle()

            val purchaseJob = async { AppActor.purchase(Activity(), monthlyPackage()) }
            withTimeout(5_000L) { acknowledgeEntered.await() }

            val newer = AppActor.getCustomerInfo(forceRefresh = true)
            assertEquals("req_newer_snapshot", newer.requestId)
            assertTrue(newer.hasActiveEntitlement("vip_bonus"))

            allowAcknowledgeFinish.complete(Unit)
            val result = withTimeout(5_000L) { purchaseJob.await() }
            shadowOf(Looper.getMainLooper()).idle()

            assertTrue(result is AppActorPurchaseResult.Success)
            val returnedInfo = (result as AppActorPurchaseResult.Success).customerInfo
            assertEquals(AppActor.customerInfo, returnedInfo)
            assertEquals("req_newer_snapshot", returnedInfo.requestId)
            assertEquals(Instant.parse("2026-12-21T22:00:00Z"), returnedInfo.snapshotDate)
            assertTrue(returnedInfo.hasActiveEntitlement("vip_bonus"))
        }
    }

    private fun currentRuntime(): AppActorRuntimeState {
        val field = AppActor::class.java.getDeclaredField("runtime").apply { isAccessible = true }
        return requireNotNull(field.get(AppActor) as? AppActorRuntimeState)
    }

    private fun localConfig(baseUrl: String, appUserId: String): AppActorConfiguration = AppActorConfiguration(
        context = context,
        apiKey = "pk_test_123",
        appUserId = appUserId,
        baseUrl = baseUrl,
        options = testOptionsForLocalBackend(),
    )

    private fun monthlyPackage(): AppActorPackage = AppActorPackage(
        id = "pkg_pro_monthly",
        packageType = AppActorPackageType.Monthly,
        store = AppActorStore.PlayStore,
        productId = PRO_PRODUCT_ID,
        storeProductId = PRO_PRODUCT_ID,
        productType = AppActorProductType.Subscription,
        basePlanId = PRO_BASE_PLAN_ID,
        localizedPriceString = "$4.99",
        price = 4.99,
        currencyCode = "USD",
    )

    private fun subPurchase(
        productId: String,
        basePlanId: String?,
        token: String,
        purchaseTimeMillis: Long,
        appUserId: String,
    ): AppActorStorePurchase = AppActorStorePurchase(
        productId = productId,
        productType = AppActorProductType.Subscription,
        purchaseToken = token,
        orderId = "GPA.$token",
        purchaseTimeMillis = purchaseTimeMillis,
        purchaseState = AppActorStorePurchaseState.Purchased,
        basePlanId = basePlanId,
        isAutoRenewing = true,
        obfuscatedAccountId = appActorGoogleObfuscatedAccountId(appUserId),
    )

    private fun queuedItemFor(
        appUserId: String,
        token: String,
        productId: String,
        basePlanId: String?,
        phase: AppActorReceiptQueuePhase,
        productType: String = "subscription",
        purchaseState: String = "PURCHASED",
    ): AppActorReceiptQueueItem {
        val now = System.currentTimeMillis()
        return AppActorReceiptQueueItem(
            key = AppActorReceiptQueueItem.makeKey(
                purchaseToken = token,
                productId = productId,
                basePlanId = basePlanId,
            ),
            appUserId = appUserId,
            packageName = context.packageName,
            environment = "production",
            productId = productId,
            productType = productType,
            purchaseToken = token,
            purchaseTime = "1735690000000",
            purchaseState = purchaseState,
            basePlanId = basePlanId,
            obfuscatedAccountId = appActorGoogleObfuscatedAccountId(appUserId),
            idempotencyKey = "google:$productId:${basePlanId.orEmpty()}:$token",
            createdAtMillis = now,
            lastUpdatedAtMillis = now,
            phase = phase,
        )
    }

    private fun offeringsPayload(): String = """
        {
          "requestId": "req_offerings_q",
          "data": {
            "offerings": [],
            "productEntitlements": {
              "android:$PRO_PRODUCT_ID:$PRO_BASE_PLAN_ID": ["premium"]
            }
          }
        }
    """.trimIndent()

    private fun customerJson(
        requestId: String,
        appUserId: String,
        snapshotDate: String,
    ): String = """
        {
          "requestId": "$requestId",
          "appUserId": "$appUserId",
          "snapshotDate": "$snapshotDate",
          "customer": {
            "entitlements": {},
            "subscriptions": {},
            "nonSubscriptions": {}
          }
        }
    """.trimIndent()

    private class QueuedFakeStoreAdapter(
        @Volatile var activePurchases: List<AppActorStorePurchase> = emptyList(),
        @Volatile var launchResult: AppActorStorePurchaseLaunchResult = AppActorStorePurchaseLaunchResult.Cancelled,
        @Volatile var queryError: Throwable? = null,
        @Volatile var onQueryActivePurchases: (() -> Unit)? = null,
        @Volatile var onLaunchPurchase: (QueuedFakeStoreAdapter.() -> Unit)? = null,
        private val purchaseUpdatesFlow: Flow<List<AppActorStorePurchase>> = emptyFlow(),
        private val onAcknowledgePurchase: (suspend () -> Unit)? = null,
    ) : AppActorStoreAdapter {
        @Volatile
        private var connected: Boolean = false

        override suspend fun connect() {
            connected = true
        }

        override fun shutdown() {
            connected = false
        }

        override fun isConnected(): Boolean = connected

        override fun currentStorefront(): AppActorStorefront? = null

        override fun currentCapabilities(): Set<AppActorStoreCapability> = setOf(
            AppActorStoreCapability.Purchases,
            AppActorStoreCapability.Subscriptions,
        )

        override suspend fun queryProductDetails(requests: List<AppActorStoreProductRequest>): List<AppActorStoreProduct> = emptyList()

        override suspend fun launchPurchase(
            activity: Activity,
            request: AppActorStoreProductRequest,
        ): AppActorStorePurchaseLaunchResult {
            onLaunchPurchase?.invoke(this)
            return launchResult
        }

        override fun purchaseUpdates(): Flow<List<AppActorStorePurchase>> = purchaseUpdatesFlow

        override suspend fun resolveDirectPurchaseRequest(request: AppActorStoreProductRequest): AppActorStoreProductRequest = request

        override suspend fun queryActivePurchases(): List<AppActorStorePurchase> {
            connect()
            onQueryActivePurchases?.invoke()
            queryError?.let { throw it }
            return activePurchases
        }

        override suspend fun queryPurchaseHistory(): List<AppActorStorePurchaseHistoryRecord> = emptyList()

        override suspend fun acknowledgePurchase(purchaseToken: String) {
            onAcknowledgePurchase?.invoke()
        }

        override suspend fun consumePurchase(purchaseToken: String) = Unit
    }

    private companion object {
        const val PRO_PRODUCT_ID = "com.appactor.pro.monthly"
        const val PRO_BASE_PLAN_ID = "monthly001"
        const val NO_ADS_PRODUCT_ID = "com.appactor.no_ads"
        const val ADDON_PRODUCT_ID = "com.appactor.addon"
        const val PENDING_PRODUCT_ID = "com.appactor.pending"
        const val CONSUMABLE_PRODUCT_ID = "com.appactor.coins.100"
        const val STRONG_PRODUCT_ID = "com.appactor.strong.monthly"
    }
}
