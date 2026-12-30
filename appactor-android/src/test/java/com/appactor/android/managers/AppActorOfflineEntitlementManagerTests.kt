package com.appactor.android.managers

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.appactor.android.backend.client.AppActorBackendClient
import com.appactor.android.backend.client.AppActorBackendHttpResponse
import com.appactor.android.backend.client.AppActorBackendJson
import com.appactor.android.backend.dto.AppActorCustomerEnvelopeDTO
import com.appactor.android.backend.dto.AppActorOfferingsEnvelopeDTO
import com.appactor.android.billing.AppActorStoreAdapter
import com.appactor.android.billing.AppActorStoreProduct
import com.appactor.android.billing.AppActorStoreProductRequest
import com.appactor.android.billing.AppActorStorePurchase
import com.appactor.android.cache.AppActorCacheDiskStore
import com.appactor.android.cache.AppActorCustomerCacheStore
import com.appactor.android.cache.AppActorETagManager
import com.appactor.android.cache.AppActorOfflineProductCatalog
import com.appactor.android.cache.AppActorOfflineProductCatalogStore
import com.appactor.android.cache.AppActorOfferingsCacheStore
import com.appactor.android.models.AppActorProductType
import com.appactor.android.models.appActorGoogleObfuscatedAccountId
import com.appactor.android.storage.AppActorReceiptQueueItem
import com.appactor.android.storage.AppActorReceiptQueuePhase
import com.appactor.android.storage.AppActorReceiptQueueStore
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
class AppActorOfflineEntitlementManagerTests {

    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    @Test
    fun `offline manager derives keys from active play purchases first`() = runBlocking {
        val activePurchase = AppActorStorePurchase(
            productId = "com.appactor.pro.monthly",
            productType = AppActorProductType.Subscription,
            purchaseToken = "token_123",
            orderId = "GPA.1234",
            purchaseTimeMillis = 1_710_000_000_000,
            purchaseState = com.appactor.android.billing.AppActorStorePurchaseState.Purchased,
            basePlanId = "monthly001",
            obfuscatedAccountId = appActorGoogleObfuscatedAccountId("user_android_123"),
        )
        val seedStoreAdapter = createMockStoreAdapter(activePurchases = listOf(activePurchase))
        val offeringsManager = createOfferingsManager(storeAdapter = seedStoreAdapter)
        val testStoreAdapter = createMockStoreAdapter(activePurchases = listOf(activePurchase))
        val manager = AppActorOfflineEntitlementManager(
            customerCacheStore = createCustomerCacheStore(),
            offlineProductCatalogStore = createOfflineProductCatalogStore(),
            offeringsManager = offeringsManager,
            storeAdapter = testStoreAdapter,
        )

        val keys = manager.activeEntitlementKeysOffline("user_android_123")

        assertEquals(setOf("premium"), keys)
    }

    @Test
    fun `offline manager grants nothing for a pending play purchase`() = runBlocking {
        val purchased = AppActorStorePurchase(
            productId = "com.appactor.pro.monthly",
            productType = AppActorProductType.Subscription,
            purchaseToken = "token_123",
            orderId = "GPA.1234",
            purchaseTimeMillis = 1_710_000_000_000,
            purchaseState = com.appactor.android.billing.AppActorStorePurchaseState.Purchased,
            basePlanId = "monthly001",
            obfuscatedAccountId = appActorGoogleObfuscatedAccountId("user_android_123"),
        )
        val pending = purchased.copy(
            purchaseState = com.appactor.android.billing.AppActorStorePurchaseState.Pending,
        )
        val manager = AppActorOfflineEntitlementManager(
            customerCacheStore = createCustomerCacheStore(),
            offlineProductCatalogStore = createOfflineProductCatalogStore(),
            offeringsManager = createOfferingsManager(storeAdapter = createMockStoreAdapter(activePurchases = listOf(purchased))),
            storeAdapter = createMockStoreAdapter(activePurchases = listOf(pending)),
        )

        assertTrue(manager.activeEntitlementKeysOffline("user_android_123").isEmpty())
    }

    @Test
    fun `offline manager falls back to fresh cached customer when no active purchases exist`() = runBlocking {
        val now = System.currentTimeMillis()
        val offeringsManager = createOfferingsManager()
        val customerCacheStore = createCustomerCacheStore()
        customerCacheStore.save(
            appUserId = "user_android_123",
            payload = AppActorBackendJson.instance.encodeToString(
                fixtureCustomer("fixtures/backend/customer_android_active.json")
            ),
            eTag = "\"etag_customer\"",
            verified = true,
        )
        val mockStoreAdapter = createMockStoreAdapter()
        val manager = AppActorOfflineEntitlementManager(
            customerCacheStore = customerCacheStore,
            offlineProductCatalogStore = createOfflineProductCatalogStore(),
            offeringsManager = offeringsManager,
            storeAdapter = mockStoreAdapter,
            dateProviderMillis = { now },
        )

        val keys = manager.activeEntitlementKeysOffline("user_android_123")

        assertEquals(setOf("premium"), keys)
    }

    @Test
    fun `offline manager unions store-derived keys with server-granted cached keys`() = runBlocking {
        // Local Play ownership resolves to coin_pack_100, while the cached server-authoritative
        // customer holds a separate active entitlement (premium) that has no local Play purchase.
        // The offline fallback must surface BOTH, not just the store-derived subset.
        val now = System.currentTimeMillis()
        val consumablePurchase = AppActorStorePurchase(
            productId = "com.appactor.coins.100",
            productType = AppActorProductType.Consumable,
            purchaseToken = "token_coins_100",
            orderId = "GPA.5555",
            purchaseTimeMillis = 1_710_000_000_000,
            purchaseState = com.appactor.android.billing.AppActorStorePurchaseState.Purchased,
            basePlanId = null,
            obfuscatedAccountId = appActorGoogleObfuscatedAccountId("user_android_123"),
        )
        val seedStoreAdapter = createMockStoreAdapter(activePurchases = listOf(consumablePurchase))
        val offeringsManager = createOfferingsManager(storeAdapter = seedStoreAdapter)
        val testStoreAdapter = createMockStoreAdapter(activePurchases = listOf(consumablePurchase))
        val customerCacheStore = createCustomerCacheStore()
        customerCacheStore.save(
            appUserId = "user_android_123",
            payload = AppActorBackendJson.instance.encodeToString(
                fixtureCustomer("fixtures/backend/customer_android_active.json")
            ),
            eTag = "\"etag_customer\"",
            verified = true,
        )
        val manager = AppActorOfflineEntitlementManager(
            customerCacheStore = customerCacheStore,
            offlineProductCatalogStore = createOfflineProductCatalogStore(),
            offeringsManager = offeringsManager,
            storeAdapter = testStoreAdapter,
            dateProviderMillis = { now },
        )

        val keys = manager.activeEntitlementKeysOffline("user_android_123")

        assertEquals(setOf("coin_pack_100", "premium"), keys)
    }

    @Test
    fun `offline manager ignores stale cached customer fallback`() = runBlocking {
        val offeringsManager = createOfferingsManager()
        val customerCacheStore = createCustomerCacheStore()
        customerCacheStore.save(
            appUserId = "user_android_123",
            payload = AppActorBackendJson.instance.encodeToString(
                fixtureCustomer("fixtures/backend/customer_android_active.json")
            ),
            eTag = "\"etag_customer\"",
            verified = true,
        )
        val persistedCachedAt = requireNotNull(customerCacheStore.load("user_android_123")).cachedAtMillis
        val mockStoreAdapter = createMockStoreAdapter()
        val manager = AppActorOfflineEntitlementManager(
            customerCacheStore = customerCacheStore,
            offlineProductCatalogStore = createOfflineProductCatalogStore(),
            offeringsManager = offeringsManager,
            storeAdapter = mockStoreAdapter,
            dateProviderMillis = {
                persistedCachedAt + AppActorOfflineEntitlementManager.CUSTOMER_CACHE_TTL_MILLIS + 1
            },
        )

        val keys = manager.activeEntitlementKeysOffline("user_android_123")

        assertTrue(keys.isEmpty())
    }

    @Test
    fun `offline manager isolates purchases across users on same device`() = runBlocking {
        val purchaseForUserA = AppActorStorePurchase(
            productId = "com.appactor.pro.monthly",
            productType = AppActorProductType.Subscription,
            purchaseToken = "token_user_a",
            orderId = "GPA.A",
            purchaseTimeMillis = 1_710_000_000_000,
            purchaseState = com.appactor.android.billing.AppActorStorePurchaseState.Purchased,
            basePlanId = "monthly001",
            obfuscatedAccountId = appActorGoogleObfuscatedAccountId("user_A"),
        )
        val offeringsManager = createOfferingsManager(storeAdapter = createMockStoreAdapter(activePurchases = listOf(purchaseForUserA)))
        val manager = AppActorOfflineEntitlementManager(
            customerCacheStore = createCustomerCacheStore(),
            offlineProductCatalogStore = createOfflineProductCatalogStore(),
            offeringsManager = offeringsManager,
            storeAdapter = createMockStoreAdapter(activePurchases = listOf(purchaseForUserA)),
        )

        assertEquals(setOf("premium"), manager.activeEntitlementKeysOffline("user_A"))
        assertTrue(manager.activeEntitlementKeysOffline("user_B").isEmpty())
    }

    @Test
    fun `offline manager rejects cached customer when device clock rolls backwards`() = runBlocking {
        val now = System.currentTimeMillis()
        val offeringsManager = createOfferingsManager()
        val customerCacheStore = createCustomerCacheStore()
        customerCacheStore.save(
            appUserId = "user_android_123",
            payload = AppActorBackendJson.instance.encodeToString(
                fixtureCustomer("fixtures/backend/customer_android_active.json")
            ),
            eTag = "\"etag_customer\"",
            verified = true,
        )
        val persistedCachedAt = requireNotNull(customerCacheStore.load("user_android_123")).cachedAtMillis
        val manager = AppActorOfflineEntitlementManager(
            customerCacheStore = customerCacheStore,
            offlineProductCatalogStore = createOfflineProductCatalogStore(),
            offeringsManager = offeringsManager,
            storeAdapter = createMockStoreAdapter(),
            dateProviderMillis = { persistedCachedAt - 10 * 60 * 1_000L },
        )

        assertTrue(manager.activeEntitlementKeysOffline("user_android_123").isEmpty())
    }

    @Test
    fun `offlineEntitlementSnapshot falls back to offline catalog and picks strongest Play purchase`() = runBlocking {
        val userId = "user_snapshot"
        val obfuscated = appActorGoogleObfuscatedAccountId(userId)
        val nonSub = AppActorStorePurchase(
            productId = "com.appactor.pro.monthly",
            productType = AppActorProductType.NonConsumable,
            purchaseToken = "tok_non_sub",
            purchaseTimeMillis = 1_720_000_000_000,
            purchaseState = com.appactor.android.billing.AppActorStorePurchaseState.Purchased,
            basePlanId = "monthly001",
            obfuscatedAccountId = obfuscated,
        )
        val subCancelled = nonSub.copy(
            productType = AppActorProductType.Subscription,
            purchaseToken = "tok_sub_cancelled",
            purchaseTimeMillis = 1_715_000_000_000,
            isAutoRenewing = false,
        )
        val subAutoRenew = subCancelled.copy(
            purchaseToken = "tok_sub_renew",
            purchaseTimeMillis = 1_710_000_000_000,
            isAutoRenewing = true,
        )
        val catalogStore = createOfflineProductCatalogStore().apply {
            save(
                AppActorOfflineProductCatalog(
                    productEntitlements = mapOf("android:com.appactor.pro.monthly:monthly001" to listOf("premium")),
                ),
            )
        }
        val emptyOfferingsManager = AppActorOfferingsManager(
            backendClient = mockk<AppActorBackendClient>(relaxed = true),
            cacheStore = AppActorOfferingsCacheStore(
                AppActorETagManager(
                    diskStore = AppActorCacheDiskStore(
                        context,
                        File(context.cacheDir, "tests/offline-empty-offerings-${UUID.randomUUID()}"),
                    ),
                    responseVerificationEnabled = false,
                ),
            ),
            offlineProductCatalogStore = catalogStore,
            storeAdapter = createMockStoreAdapter(),
        )
        val manager = AppActorOfflineEntitlementManager(
            customerCacheStore = createCustomerCacheStore(),
            offlineProductCatalogStore = catalogStore,
            offeringsManager = emptyOfferingsManager,
            storeAdapter = createMockStoreAdapter(activePurchases = listOf(nonSub, subCancelled, subAutoRenew)),
        )

        val snapshot = manager.offlineEntitlementSnapshot(userId)

        assertEquals(setOf("premium"), snapshot.offlineKeys)
        assertEquals("tok_sub_renew", snapshot.playPurchasesByKey["premium"]?.purchaseToken)
        assertEquals(mapOf("android:com.appactor.pro.monthly:monthly001" to listOf("premium")), snapshot.productEntitlements)
    }

    @Test
    fun `offlineEntitlementSnapshot excludes dead-lettered and cross-project queued tokens`() = runBlocking {
        val userId = "user_iso"
        val obfuscated = appActorGoogleObfuscatedAccountId(userId)
        val deadPurchase = AppActorStorePurchase(
            productId = "com.appactor.pro.monthly",
            productType = AppActorProductType.Subscription,
            purchaseToken = "tok_dead",
            purchaseTimeMillis = 1_710_000_000_000,
            purchaseState = com.appactor.android.billing.AppActorStorePurchaseState.Purchased,
            basePlanId = "monthly001",
            obfuscatedAccountId = obfuscated,
        )
        val otherProjectPurchase = deadPurchase.copy(purchaseToken = "tok_other_proj")
        val queueStore = mockk<AppActorReceiptQueueStore>(relaxed = true)
        every { queueStore.snapshot() } returns listOf(
            AppActorReceiptQueueItem(
                key = AppActorReceiptQueueItem.makeKey("tok_dead", "com.appactor.pro.monthly", "monthly001"),
                appUserId = userId,
                packageName = context.packageName,
                environment = "production",
                productId = "com.appactor.pro.monthly",
                productType = "subscription",
                purchaseToken = "tok_dead",
                purchaseTime = "1710000000000",
                purchaseState = "PURCHASED",
                basePlanId = "monthly001",
                idempotencyKey = "idem_dead",
                createdAtMillis = 1_710_000_000_000,
                lastUpdatedAtMillis = 1_710_000_000_000,
                phase = AppActorReceiptQueuePhase.DeadLettered,
                deadLetteredAtMillis = 1_710_000_000_000,
            ),
        )
        every { queueStore.pendingInAnotherProject("tok_other_proj") } returns true
        every { queueStore.pendingInAnotherProject("tok_dead") } returns false
        val offeringsManager = createOfferingsManager(storeAdapter = createMockStoreAdapter(listOf(deadPurchase, otherProjectPurchase)))
        val manager = AppActorOfflineEntitlementManager(
            customerCacheStore = createCustomerCacheStore(),
            offlineProductCatalogStore = createOfflineProductCatalogStore(),
            offeringsManager = offeringsManager,
            storeAdapter = createMockStoreAdapter(listOf(deadPurchase, otherProjectPurchase)),
            receiptQueueStore = queueStore,
        )

        val snapshot = manager.offlineEntitlementSnapshot(userId)

        assertTrue(snapshot.offlineKeys.isEmpty())
        assertTrue(snapshot.playPurchasesByKey.isEmpty())
    }

    private fun createMockStoreAdapter(
        activePurchases: List<AppActorStorePurchase> = emptyList(),
    ): AppActorStoreAdapter {
        val mockStoreAdapter = mockk<AppActorStoreAdapter>(relaxed = true)
        coEvery { mockStoreAdapter.queryProductDetails(any()) } answers {
            val requests = firstArg<List<AppActorStoreProductRequest>>()
            requests.map { request ->
                AppActorStoreProduct(
                    productId = request.productId,
                    productType = request.productType,
                    basePlanId = request.basePlanId,
                    offerId = request.offerId,
                    localizedPrice = "$4.99",
                )
            }
        }
        coEvery { mockStoreAdapter.queryProductDetails(any(), any()) } coAnswers {
            mockStoreAdapter.queryProductDetails(firstArg())
        }
        coEvery { mockStoreAdapter.queryActivePurchases() } returns activePurchases
        return mockStoreAdapter
    }

    private fun createOfferingsManager(
        storeAdapter: AppActorStoreAdapter = createMockStoreAdapter(),
    ): AppActorOfferingsManager {
        val mockClient = mockk<AppActorBackendClient>(relaxed = true)
        coEvery { mockClient.getOfferings(any()) } returns AppActorBackendHttpResponse(
            body = fixtureOfferings(),
            statusCode = 200,
            requestId = "req_offerings_123",
            eTag = "\"etag_offerings\"",
            signatureVerified = true,
        )
        return AppActorOfferingsManager(
            backendClient = mockClient,
            cacheStore = AppActorOfferingsCacheStore(
                AppActorETagManager(
                    diskStore = AppActorCacheDiskStore(
                        context,
                        File(context.cacheDir, "tests/offline-offerings-${UUID.randomUUID()}")
                    ),
                    responseVerificationEnabled = false,
                )
            ),
            offlineProductCatalogStore = createOfflineProductCatalogStore(),
            storeAdapter = storeAdapter,
        ).also { runBlocking { it.getOfferings(forceRefresh = true) } }
    }

    private fun createOfflineProductCatalogStore(): AppActorOfflineProductCatalogStore {
        return AppActorOfflineProductCatalogStore(
            AppActorETagManager(
                diskStore = AppActorCacheDiskStore(
                    context,
                    File(context.cacheDir, "tests/offline-product-catalog-${UUID.randomUUID()}")
                ),
                responseVerificationEnabled = false,
            )
        )
    }

    private fun createCustomerCacheStore(): AppActorCustomerCacheStore {
        return AppActorCustomerCacheStore(
            AppActorETagManager(
                diskStore = AppActorCacheDiskStore(
                    context,
                    File(context.cacheDir, "tests/offline-customer-${UUID.randomUUID()}")
                ),
                responseVerificationEnabled = false,
            )
        )
    }

    private fun fixtureOfferings(): AppActorOfferingsEnvelopeDTO {
        val payload = requireNotNull(
            javaClass.classLoader?.getResource("fixtures/backend/offerings_android_sample.json")
        ).readText()
        return AppActorBackendJson.instance.decodeFromString(payload)
    }

    private fun fixtureCustomer(path: String): AppActorCustomerEnvelopeDTO {
        val payload = requireNotNull(javaClass.classLoader?.getResource(path)).readText()
        return AppActorBackendJson.instance.decodeFromString(payload)
    }
}
