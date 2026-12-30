package com.appactor.android.managers

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.appactor.android.backend.client.AppActorBackendClient
import com.appactor.android.backend.client.AppActorBackendException
import com.appactor.android.backend.client.AppActorBackendHttpResponse
import com.appactor.android.backend.client.AppActorBackendJson
import com.appactor.android.backend.dto.AppActorBackendErrorDTO
import com.appactor.android.backend.dto.AppActorOfferingDTO
import com.appactor.android.backend.dto.AppActorOfferingsEnvelopeDTO
import com.appactor.android.backend.dto.AppActorOfferingsPayloadDTO
import com.appactor.android.backend.dto.AppActorPackageDTO
import com.appactor.android.billing.AppActorStoreAdapter
import com.appactor.android.billing.AppActorStoreProduct
import com.appactor.android.billing.AppActorStoreProductRequest
import com.appactor.android.cache.AppActorCacheResource
import com.appactor.android.cache.AppActorCacheDiskStore
import com.appactor.android.cache.AppActorETagManager
import com.appactor.android.cache.AppActorOfflineProductCatalog
import com.appactor.android.cache.AppActorOfferingsCacheStore
import com.appactor.android.models.AppActorDiagnosticsDataSource
import com.appactor.android.models.AppActorError
import com.appactor.android.models.AppActorProductType
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
class AppActorOfferingsManagerTests {

    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    @Test
    fun `get offerings enriches backend packages with play pricing`() = runBlocking {
        val dto = fixtureOfferings()
        val mockClient = mockk<AppActorBackendClient>(relaxed = true)
        coEvery { mockClient.getOfferings(any()) } returns freshOfferingsResponse(dto)
        val mockStoreAdapter = mockk<AppActorStoreAdapter>(relaxed = true)
        coEvery { mockStoreAdapter.queryProductDetails(any()) } answers {
            val requests = firstArg<List<AppActorStoreProductRequest>>()
            requests.mapNotNull { request -> pricedProducts()[requestKey(request)] }
        }
        val manager = AppActorOfferingsManager(
            backendClient = mockClient,
            cacheStore = offeringsCacheStore("offerings-enrich"),
            offlineProductCatalogStore = offlineProductCatalogStore("offerings-enrich"),
            storeAdapter = mockStoreAdapter,
        )

        val offerings = manager.getOfferings()

        assertEquals("off_main_android", offerings.current?.id)
        assertEquals(2, offerings.current?.packages?.size)
        assertEquals("$4.99", offerings.current?.monthly?.localizedPriceString)
        assertEquals("pro_monthly", offerings.current?.monthly?.lookupKey)
        assertEquals(offerings.current?.monthly, offerings.current?.packageForLookupKey("pro_monthly"))
        val coins = offerings.current?.packages?.firstOrNull { it.productId == "com.appactor.coins.100" }
        assertEquals("$1.99", coins?.localizedPriceString)
        assertEquals("coin_pack_100", coins?.lookupKey)
        assertEquals(coins, offerings.current?.packageForLookupKey("coin_pack_100"))
        assertEquals(listOf("premium"), offerings.productEntitlements["android:com.appactor.pro.monthly:monthly001"])
    }

    @Test
    fun `get offerings keeps packages whose request has no offer id when the adapter auto-selects an offer`() = runBlocking {
        // Backend names only the base plan (offerId == null); the store adapter auto-selects an
        // eligible offer, so the resolved product's offerId differs from the request's.
        val fixture = fixtureOfferings()

        fun rewriteOffering(offeringDTO: AppActorOfferingDTO): AppActorOfferingDTO {
            return offeringDTO.copy(
                packages = offeringDTO.packages.map { packageDTO ->
                    packageDTO.copy(
                        products = packageDTO.products.map { productRef ->
                            if (productRef.productId == "com.appactor.pro.monthly") productRef.copy(offerId = null) else productRef
                        }
                    )
                }
            )
        }

        val dto = fixture.copy(
            data = fixture.data.copy(
                currentOffering = fixture.data.currentOffering?.let(::rewriteOffering),
                offerings = fixture.data.offerings.map(::rewriteOffering),
            )
        )
        val mockClient = mockk<AppActorBackendClient>(relaxed = true)
        coEvery { mockClient.getOfferings(any()) } returns freshOfferingsResponse(dto)
        val mockStoreAdapter = mockk<AppActorStoreAdapter>(relaxed = true)
        coEvery { mockStoreAdapter.queryProductDetails(any()) } answers {
            val requests = firstArg<List<AppActorStoreProductRequest>>()
            requests.mapNotNull { request ->
                if (request.productId == "com.appactor.pro.monthly") {
                    AppActorStoreProduct(
                        productId = "com.appactor.pro.monthly",
                        productType = AppActorProductType.Subscription,
                        basePlanId = "monthly001",
                        offerId = "trial7d",
                        localizedPrice = "$9.99",
                        priceAmountMicros = 9_990_000,
                        currencyCode = "USD",
                        sourceRequest = request,
                    )
                } else {
                    pricedProducts()[requestKey(request)]
                }
            }
        }
        val manager = AppActorOfferingsManager(
            backendClient = mockClient,
            cacheStore = offeringsCacheStore("offerings-auto-offer"),
            offlineProductCatalogStore = offlineProductCatalogStore("offerings-auto-offer"),
            storeAdapter = mockStoreAdapter,
        )

        val offerings = manager.getOfferings()

        val monthly = offerings.current?.packages?.firstOrNull { it.productId == "com.appactor.pro.monthly" }
        assertNotNull(monthly)
        assertEquals("monthly001", monthly?.basePlanId)
        assertEquals("trial7d", monthly?.offerId)
    }

    @Test
    fun `get offerings keeps packages whose pinned offer was degraded to the base plan`() = runBlocking {
        // Backend pins offerId=intro7d but Play omits it for this user; the adapter falls back
        // to the base plan, so the resolved product's offerId (null) differs from the request's.
        val dto = fixtureOfferings()
        val mockClient = mockk<AppActorBackendClient>(relaxed = true)
        coEvery { mockClient.getOfferings(any()) } returns freshOfferingsResponse(dto)
        val mockStoreAdapter = mockk<AppActorStoreAdapter>(relaxed = true)
        coEvery { mockStoreAdapter.queryProductDetails(any()) } answers {
            val requests = firstArg<List<AppActorStoreProductRequest>>()
            requests.mapNotNull { request ->
                if (request.productId == "com.appactor.pro.monthly") {
                    AppActorStoreProduct(
                        productId = "com.appactor.pro.monthly",
                        productType = AppActorProductType.Subscription,
                        basePlanId = "monthly001",
                        offerId = null,
                        localizedPrice = "$9.99",
                        priceAmountMicros = 9_990_000,
                        currencyCode = "USD",
                        sourceRequest = request,
                    )
                } else {
                    pricedProducts()[requestKey(request)]
                }
            }
        }
        val manager = AppActorOfferingsManager(
            backendClient = mockClient,
            cacheStore = offeringsCacheStore("offerings-degraded-offer"),
            offlineProductCatalogStore = offlineProductCatalogStore("offerings-degraded-offer"),
            storeAdapter = mockStoreAdapter,
        )

        val offerings = manager.getOfferings()

        val monthly = offerings.current?.packages?.firstOrNull { it.productId == "com.appactor.pro.monthly" }
        assertNotNull(monthly)
        assertEquals("monthly001", monthly?.basePlanId)
        assertNull(monthly?.offerId)
        assertEquals("$9.99", monthly?.localizedPriceString)
    }

    @Test
    fun `get offerings shows each package what its own request resolved to on a shared base plan`() = runBlocking {
        // pkg_pro_monthly pins intro7d, which Play does not return, so it degrades to the base
        // plan; an unpinned package on the same base plan auto-selects trial7d. The degraded
        // product's own key equals the unpinned request's key, so keying by product showed the
        // base plan on the unpinned package.
        val fixture = fixtureOfferings()
        val current = requireNotNull(fixture.data.currentOffering)
        val pinned = current.packages.single { it.id == "pkg_pro_monthly" }
        val unpinned = pinned.copy(
            id = "pkg_pro_monthly_unpinned",
            products = pinned.products.map { productRef -> productRef.copy(offerId = null) },
        )
        val offering = current.copy(packages = current.packages + unpinned)
        val dto = fixture.copy(data = fixture.data.copy(currentOffering = offering, offerings = listOf(offering)))
        val mockClient = mockk<AppActorBackendClient>(relaxed = true)
        coEvery { mockClient.getOfferings(any()) } returns freshOfferingsResponse(dto)
        val mockStoreAdapter = mockk<AppActorStoreAdapter>(relaxed = true)
        coEvery { mockStoreAdapter.queryProductDetails(any()) } answers {
            val requests = firstArg<List<AppActorStoreProductRequest>>()
            requests.mapNotNull { request ->
                if (request.productId == "com.appactor.pro.monthly") {
                    AppActorStoreProduct(
                        productId = "com.appactor.pro.monthly",
                        productType = AppActorProductType.Subscription,
                        basePlanId = "monthly001",
                        offerId = if (request.offerId == null) "trial7d" else null,
                        localizedPrice = "$9.99",
                        sourceRequest = request,
                    )
                } else {
                    pricedProducts()[requestKey(request)]
                }
            }
        }
        val manager = AppActorOfferingsManager(
            backendClient = mockClient,
            cacheStore = offeringsCacheStore("offerings-shared-base-plan"),
            offlineProductCatalogStore = offlineProductCatalogStore("offerings-shared-base-plan"),
            storeAdapter = mockStoreAdapter,
        )

        val packages = manager.getOfferings().current?.packages.orEmpty().associateBy { it.id }

        assertNull(packages["pkg_pro_monthly"]?.offerId)
        assertEquals("trial7d", packages["pkg_pro_monthly_unpinned"]?.offerId)
    }

    @Test
    fun `get offerings surfaces store products missing when all play packages fail to resolve`() = runBlocking {
        val dto = fixtureOfferings()
        val mockClient = mockk<AppActorBackendClient>(relaxed = true)
        coEvery { mockClient.getOfferings(any()) } returns freshOfferingsResponse(dto)
        val mockStoreAdapter = mockk<AppActorStoreAdapter>(relaxed = true)
        coEvery { mockStoreAdapter.queryProductDetails(any()) } returns emptyList()
        val manager = AppActorOfferingsManager(
            backendClient = mockClient,
            cacheStore = offeringsCacheStore("offerings-filter"),
            offlineProductCatalogStore = offlineProductCatalogStore("offerings-filter"),
            storeAdapter = mockStoreAdapter,
        )

        val error = runCatching { manager.getOfferings() }.exceptionOrNull()

        assertTrue(error is AppActorError.StoreProductsMissing)
        assertTrue(error?.message?.contains("com.appactor.pro.monthly") == true)
    }

    @Test
    fun `get offerings keeps partial success when at least one package resolves`() = runBlocking {
        val dto = fixtureOfferings()
        val mockClient = mockk<AppActorBackendClient>(relaxed = true)
        coEvery { mockClient.getOfferings(any()) } returns freshOfferingsResponse(dto)
        val mockStoreAdapter = mockk<AppActorStoreAdapter>(relaxed = true)
        coEvery { mockStoreAdapter.queryProductDetails(any()) } answers {
            val requests = firstArg<List<AppActorStoreProductRequest>>()
            requests.mapNotNull { request ->
                pricedProducts()[requestKey(request)]
                    ?.takeIf { it.productId == "com.appactor.pro.monthly" }
            }
        }
        val manager = AppActorOfferingsManager(
            backendClient = mockClient,
            cacheStore = offeringsCacheStore("offerings-partial-success"),
            offlineProductCatalogStore = offlineProductCatalogStore("offerings-partial-success"),
            storeAdapter = mockStoreAdapter,
        )

        val offerings = manager.getOfferings()

        assertNotNull(offerings.current)
        assertEquals(1, offerings.current?.packages?.size)
        assertEquals("com.appactor.pro.monthly", offerings.current?.packages?.single()?.productId)
    }

    @Test
    fun `get offerings keeps empty success when backend has no play product references`() = runBlocking {
        val fixture = fixtureOfferings()
        val currentOffering = requireNotNull(fixture.data.currentOffering)
        val dto = fixture.copy(
            data = fixture.data.copy(
                currentOffering = currentOffering.copy(
                    packages = currentOffering.packages.map { packageDTO ->
                        packageDTO.copy(
                            products = packageDTO.products.map { product ->
                                product.copy(store = "app_store")
                            }
                        )
                    }
                ),
                offerings = fixture.data.offerings.map { offering ->
                    offering.copy(
                        packages = offering.packages.map { packageDTO ->
                            packageDTO.copy(
                                products = packageDTO.products.map { product ->
                                    product.copy(store = "app_store")
                                }
                            )
                        }
                    )
                }
            )
        )
        val mockClient = mockk<AppActorBackendClient>(relaxed = true)
        coEvery { mockClient.getOfferings(any()) } returns freshOfferingsResponse(dto)
        val mockStoreAdapter = mockk<AppActorStoreAdapter>(relaxed = true)
        val manager = AppActorOfferingsManager(
            backendClient = mockClient,
            cacheStore = offeringsCacheStore("offerings-no-play-products"),
            offlineProductCatalogStore = offlineProductCatalogStore("offerings-no-play-products"),
            storeAdapter = mockStoreAdapter,
        )

        val offerings = manager.getOfferings()

        assertNull(offerings.current)
        assertTrue(offerings.all.isEmpty())
    }

    @Test
    fun `get offerings uses cached payload on not modified responses`() = runBlocking {
        val dto = fixtureOfferings()
        val cacheStore = offeringsCacheStore("offerings-304")
        cacheStore.save(
            payload = AppActorBackendJson.instance.encodeToString(dto),
            eTag = "\"etag_123\"",
            verified = true,
        )
        val mockClient = mockk<AppActorBackendClient>(relaxed = true)
        coEvery { mockClient.getOfferings(any()) } returns AppActorBackendHttpResponse(
            body = null,
            statusCode = 304,
            requestId = "req_304",
            eTag = "\"etag_123\"",
            isNotModified = true,
        )
        val mockStoreAdapter = mockk<AppActorStoreAdapter>(relaxed = true)
        coEvery { mockStoreAdapter.queryProductDetails(any()) } answers {
            val requests = firstArg<List<AppActorStoreProductRequest>>()
            requests.mapNotNull { request ->
                val products = mapOf(
                    requestKey("com.appactor.pro.monthly", AppActorProductType.Subscription, "monthly001", "intro7d") to
                        AppActorStoreProduct(
                            productId = "com.appactor.pro.monthly",
                            productType = AppActorProductType.Subscription,
                            basePlanId = "monthly001",
                            offerId = "intro7d",
                            localizedPrice = "$4.99",
                        ),
                    requestKey("com.appactor.coins.100", AppActorProductType.Consumable, null, null) to
                        AppActorStoreProduct(
                            productId = "com.appactor.coins.100",
                            productType = AppActorProductType.Consumable,
                            localizedPrice = "$1.99",
                        ),
                )
                products[requestKey(request)]
            }
        }
        coEvery { mockStoreAdapter.queryProductDetails(any(), any()) } coAnswers {
            mockStoreAdapter.queryProductDetails(firstArg())
        }
        val manager = AppActorOfferingsManager(
            backendClient = mockClient,
            cacheStore = cacheStore,
            offlineProductCatalogStore = offlineProductCatalogStore("offerings-304"),
            storeAdapter = mockStoreAdapter,
        )

        val offerings = manager.getOfferings(forceRefresh = true)

        assertNotNull(offerings.current)
        assertEquals(2, offerings.current?.packages?.size)
    }

    @Test
    fun `get offerings merges current offering when it is not present in offerings list`() = runBlocking {
        val fixture = fixtureOfferings()
        val currentOnly = requireNotNull(fixture.data.currentOffering)
        val dto = AppActorOfferingsEnvelopeDTO(
            data = AppActorOfferingsPayloadDTO(
                currentOffering = currentOnly,
                offerings = emptyList(),
                productEntitlements = fixture.data.productEntitlements,
            ),
            requestId = fixture.requestId,
        )
        val mockClient = mockk<AppActorBackendClient>(relaxed = true)
        coEvery { mockClient.getOfferings(any()) } returns freshOfferingsResponse(dto)
        val mockStoreAdapter = mockk<AppActorStoreAdapter>(relaxed = true)
        coEvery { mockStoreAdapter.queryProductDetails(any()) } answers {
            val requests = firstArg<List<AppActorStoreProductRequest>>()
            requests.mapNotNull { request ->
                val products = mapOf(
                    requestKey("com.appactor.pro.monthly", AppActorProductType.Subscription, "monthly001", "intro7d") to
                        AppActorStoreProduct(
                            productId = "com.appactor.pro.monthly",
                            productType = AppActorProductType.Subscription,
                            basePlanId = "monthly001",
                            offerId = "intro7d",
                            localizedPrice = "$4.99",
                        ),
                    requestKey("com.appactor.coins.100", AppActorProductType.Consumable, null, null) to
                        AppActorStoreProduct(
                            productId = "com.appactor.coins.100",
                            productType = AppActorProductType.Consumable,
                            localizedPrice = "$1.99",
                        ),
                )
                products[requestKey(request)]
            }
        }
        val manager = AppActorOfferingsManager(
            backendClient = mockClient,
            cacheStore = offeringsCacheStore("offerings-current-only"),
            offlineProductCatalogStore = offlineProductCatalogStore("offerings-current-only"),
            storeAdapter = mockStoreAdapter,
        )

        val offerings = manager.getOfferings()

        assertNotNull(offerings.current)
        assertEquals(1, offerings.all.size)
        assertEquals(currentOnly.id, offerings.current?.id)
    }

    @Test
    fun `get offerings prefers play store product reference when package contains mixed stores`() = runBlocking {
        val fixture = fixtureOfferings()
        val monthlyPackage = fixture.data.offerings.first().packages.first().copy(
            products = listOf(
                com.appactor.android.backend.dto.AppActorProductReferenceDTO(
                    id = "ios_product_ref",
                    store = "app_store",
                    productId = "com.appactor.pro.monthly.ios",
                    storeProductId = "com.appactor.pro.monthly.ios",
                    productType = "subscription",
                ),
                com.appactor.android.backend.dto.AppActorProductReferenceDTO(
                    id = "play_product_ref",
                    store = "play_store",
                    productId = "com.appactor.pro.monthly",
                    storeProductId = "com.appactor.pro.monthly",
                    productType = "subscription",
                    basePlanId = "monthly001",
                    offerId = "intro7d",
                ),
            ),
        )
        val dto = fixture.copy(
            data = fixture.data.copy(
                currentOffering = fixture.data.currentOffering?.copy(
                    packages = listOf(monthlyPackage) + fixture.data.currentOffering.packages.drop(1),
                ),
                offerings = fixture.data.offerings.mapIndexed { index, offering ->
                    if (index == 0) {
                        offering.copy(packages = listOf(monthlyPackage) + offering.packages.drop(1))
                    } else {
                        offering
                    }
                }
            )
        )
        val mockClient = mockk<AppActorBackendClient>(relaxed = true)
        coEvery { mockClient.getOfferings(any()) } returns freshOfferingsResponse(dto)
        val mockStoreAdapter = mockk<AppActorStoreAdapter>(relaxed = true)
        coEvery { mockStoreAdapter.queryProductDetails(any()) } answers {
            val requests = firstArg<List<AppActorStoreProductRequest>>()
            requests.mapNotNull { request -> pricedProducts()[requestKey(request)] }
        }
        val manager = AppActorOfferingsManager(
            backendClient = mockClient,
            cacheStore = offeringsCacheStore("offerings-mixed-store"),
            offlineProductCatalogStore = offlineProductCatalogStore("offerings-mixed-store"),
            storeAdapter = mockStoreAdapter,
        )

        val offerings = manager.getOfferings()
        val resolvedPackage = requireNotNull(offerings.current?.monthly)

        assertEquals(AppActorProductType.Subscription, resolvedPackage.productType)
        assertEquals("com.appactor.pro.monthly", resolvedPackage.productId)
        assertEquals("monthly001", resolvedPackage.basePlanId)
    }

    @Test
    fun `get offerings queries play details with store product id while preserving logical product id`() = runBlocking {
        val fixture = fixtureOfferings()
        val monthlyPackage = fixture.data.offerings.first().packages.first().copy(
            products = listOf(
                com.appactor.android.backend.dto.AppActorProductReferenceDTO(
                    id = "play_product_ref",
                    store = "play_store",
                    productId = "logical_monthly",
                    storeProductId = "com.appactor.pro.monthly",
                    productType = "subscription",
                    basePlanId = "monthly001",
                    offerId = "intro7d",
                ),
            ),
        )
        val dto = fixture.copy(
            data = fixture.data.copy(
                currentOffering = fixture.data.currentOffering?.copy(
                    packages = listOf(monthlyPackage) + fixture.data.currentOffering.packages.drop(1),
                ),
                offerings = fixture.data.offerings.mapIndexed { index, offering ->
                    if (index == 0) {
                        offering.copy(packages = listOf(monthlyPackage) + offering.packages.drop(1))
                    } else {
                        offering
                    }
                }
            )
        )
        val capturedRequests = mutableListOf<AppActorStoreProductRequest>()
        val mockClient = mockk<AppActorBackendClient>(relaxed = true)
        coEvery { mockClient.getOfferings(any()) } returns freshOfferingsResponse(dto)
        val mockStoreAdapter = mockk<AppActorStoreAdapter>(relaxed = true)
        coEvery { mockStoreAdapter.queryProductDetails(any()) } answers {
            val requests = firstArg<List<AppActorStoreProductRequest>>()
            capturedRequests += requests
            requests.mapNotNull { request -> pricedProducts()[requestKey(request)] }
        }
        val manager = AppActorOfferingsManager(
            backendClient = mockClient,
            cacheStore = offeringsCacheStore("offerings-store-product-id"),
            offlineProductCatalogStore = offlineProductCatalogStore("offerings-store-product-id"),
            storeAdapter = mockStoreAdapter,
        )

        val offerings = manager.getOfferings()
        val resolvedPackage = requireNotNull(offerings.current?.monthly)

        assertTrue(capturedRequests.any { it.productId == "com.appactor.pro.monthly" })
        assertFalse(capturedRequests.any { it.productId == "logical_monthly" })
        assertEquals("logical_monthly", resolvedPackage.productId)
        assertEquals("com.appactor.pro.monthly", resolvedPackage.storeProductId)
        assertEquals("$4.99", resolvedPackage.localizedPriceString)
    }

    @Test
    fun `get offerings keeps memory cache fresh longer in background mode`() = runBlocking {
        var now = 1_710_000_000_000L
        val mockClient = mockk<AppActorBackendClient>(relaxed = true)
        coEvery { mockClient.getOfferings(any()) } returns freshOfferingsResponse(fixtureOfferings())
        val mockStoreAdapter = mockk<AppActorStoreAdapter>(relaxed = true)
        coEvery { mockStoreAdapter.queryProductDetails(any()) } answers {
            val requests = firstArg<List<AppActorStoreProductRequest>>()
            requests.mapNotNull { request -> pricedProducts()[requestKey(request)] }
        }
        val manager = AppActorOfferingsManager(
            backendClient = mockClient,
            cacheStore = offeringsCacheStore("offerings-background-ttl"),
            offlineProductCatalogStore = offlineProductCatalogStore("offerings-background-ttl"),
            storeAdapter = mockStoreAdapter,
            dateProviderMillis = { now },
        )

        manager.getOfferings()
        manager.setBackground(true)
        now += 6 * 60 * 1_000
        manager.getOfferings()

        coVerify(exactly = 1) { mockClient.getOfferings(any()) }
    }

    @Test
    fun `backward wall clock jump does not extend offerings memory cache freshness`() = runBlocking {
        var wallMs = 1_710_000_000_000L
        var elapsedMs = 10_000L
        val mockClient = mockk<AppActorBackendClient>(relaxed = true)
        coEvery { mockClient.getOfferings(any(), any()) } returns freshOfferingsResponse(fixtureOfferings())
        val mockStoreAdapter = mockk<AppActorStoreAdapter>(relaxed = true)
        coEvery { mockStoreAdapter.queryProductDetails(any()) } answers {
            val requests = firstArg<List<AppActorStoreProductRequest>>()
            requests.mapNotNull { request -> pricedProducts()[requestKey(request)] }
        }
        val manager = AppActorOfferingsManager(
            backendClient = mockClient,
            cacheStore = offeringsCacheStore("offerings-wall-jump", now = { wallMs }),
            offlineProductCatalogStore = offlineProductCatalogStore("offerings-wall-jump"),
            storeAdapter = mockStoreAdapter,
            dateProviderMillis = { wallMs },
            elapsedRealtimeProviderMillis = { elapsedMs },
        )

        manager.getOfferings()
        // Advance monotonic time 4 minutes and jump wall clock backward by 1 hour.
        elapsedMs += 4 * 60 * 1_000L
        wallMs -= 60 * 60 * 1_000L
        manager.getOfferings()
        manager.awaitInFlightForTests()

        coVerify(exactly = 2) { mockClient.getOfferings(any(), any()) }
    }

    @Test
    fun `disk-derived offerings anchor monotonic TTL and reject future disk timestamps`() = runBlocking {
        // Case 1: wallAge = 2 min (fresh), then wall clock jumps backward by -1 hour -> expires.
        var wallMs = 1_710_000_000_000L
        var elapsedMs = 500_000L
        val cacheStore1 = offeringsCacheStore("offerings-disk-monotonic-1", now = { wallMs })
        cacheStore1.save(
            payload = AppActorBackendJson.instance.encodeToString(fixtureOfferings()),
            eTag = "\"etag_disk_1\"",
            verified = true,
        )
        val client1 = mockk<AppActorBackendClient>(relaxed = true)
        coEvery { client1.getOfferings(any(), any()) } returns freshOfferingsResponse(fixtureOfferings(), eTag = "\"etag_v2\"")
        val manager1 = AppActorOfferingsManager(
            backendClient = client1,
            cacheStore = cacheStore1,
            offlineProductCatalogStore = offlineProductCatalogStore("offerings-disk-monotonic-1"),
            storeAdapter = pricedStoreAdapter(),
            dateProviderMillis = { wallMs },
            elapsedRealtimeProviderMillis = { elapsedMs },
        )

        wallMs += 2 * 60 * 1_000L
        manager1.getOfferings()
        manager1.awaitInFlightForTests()
        coVerify(exactly = 0) { client1.getOfferings(any(), any()) }

        wallMs -= 60 * 60 * 1_000L
        elapsedMs += 3 * 60 * 1_000L
        manager1.getOfferings()
        manager1.awaitInFlightForTests()
        coVerify(exactly = 1) { client1.getOfferings(any(), any()) }

        // Case 2: wallAge = 2 min (fresh), then small backward jump (-1 min) keeps wall age < TTL,
        // yet monotonic elapsed anchor expires strictly at 5 min total age.
        var wallMs2 = 1_710_000_000_000L
        var elapsedMs2 = 500_000L
        val cacheStore2 = offeringsCacheStore("offerings-disk-monotonic-2", now = { wallMs2 })
        cacheStore2.save(
            payload = AppActorBackendJson.instance.encodeToString(fixtureOfferings()),
            eTag = "\"etag_disk_2\"",
            verified = true,
        )
        val client2 = mockk<AppActorBackendClient>(relaxed = true)
        coEvery { client2.getOfferings(any(), any()) } returns freshOfferingsResponse(fixtureOfferings(), eTag = "\"etag_v2\"")
        val manager2 = AppActorOfferingsManager(
            backendClient = client2,
            cacheStore = cacheStore2,
            offlineProductCatalogStore = offlineProductCatalogStore("offerings-disk-monotonic-2"),
            storeAdapter = pricedStoreAdapter(),
            dateProviderMillis = { wallMs2 },
            elapsedRealtimeProviderMillis = { elapsedMs2 },
        )

        wallMs2 += 2 * 60 * 1_000L
        manager2.getOfferings()
        manager2.awaitInFlightForTests()
        coVerify(exactly = 0) { client2.getOfferings(any(), any()) }

        wallMs2 -= 60 * 1_000L
        elapsedMs2 += 3 * 60 * 1_000L - 1_000L
        wallMs2 += 3 * 60 * 1_000L - 1_000L
        manager2.getOfferings()
        manager2.awaitInFlightForTests()
        coVerify(exactly = 0) { client2.getOfferings(any(), any()) }

        elapsedMs2 += 1_000L
        wallMs2 += 1_000L
        manager2.getOfferings()
        manager2.awaitInFlightForTests()
        coVerify(exactly = 1) { client2.getOfferings(any(), any()) }

        // Case 3: future disk timestamp (wallAge < 0) must not hydrate as fresh.
        var wallMs3 = 1_710_000_000_000L
        val cacheStore3 = offeringsCacheStore("offerings-disk-monotonic-3", now = { wallMs3 })
        cacheStore3.save(
            payload = AppActorBackendJson.instance.encodeToString(fixtureOfferings()),
            eTag = "\"etag_disk_3\"",
            verified = true,
        )
        val client3 = mockk<AppActorBackendClient>(relaxed = true)
        coEvery { client3.getOfferings(any(), any()) } returns freshOfferingsResponse(fixtureOfferings(), eTag = "\"etag_v2\"")
        val manager3 = AppActorOfferingsManager(
            backendClient = client3,
            cacheStore = cacheStore3,
            offlineProductCatalogStore = offlineProductCatalogStore("offerings-disk-monotonic-3"),
            storeAdapter = pricedStoreAdapter(),
            dateProviderMillis = { wallMs3 },
            elapsedRealtimeProviderMillis = { 500_000L },
        )

        wallMs3 -= 60 * 1_000L
        manager3.getOfferings()
        manager3.awaitInFlightForTests()
        coVerify(exactly = 1) { client3.getOfferings(any(), any()) }
    }

    @Test
    fun `get offerings forceRefresh propagates forceRefresh to storeAdapter queryProductDetails`() = runBlocking {
        val mockClient = mockk<AppActorBackendClient>(relaxed = true)
        coEvery { mockClient.getOfferings(any(), any()) } returns freshOfferingsResponse(fixtureOfferings())
        val mockStoreAdapter = pricedStoreAdapter()
        val manager = AppActorOfferingsManager(
            backendClient = mockClient,
            cacheStore = offeringsCacheStore("offerings-force-refresh-play"),
            offlineProductCatalogStore = offlineProductCatalogStore("offerings-force-refresh-play"),
            storeAdapter = mockStoreAdapter,
        )

        manager.getOfferings(forceRefresh = true)

        coVerify(exactly = 1) { mockStoreAdapter.queryProductDetails(any(), forceRefresh = true) }
    }

    @Test
    fun `forceRefresh does not coalesce onto in-flight non-forced 304 fetch and fails closed without memory fallback`() = runBlocking {
        val dto = fixtureOfferings()
        var now = 1_710_000_000_000L
        val nonForcedStarted = CompletableDeferred<Unit>()
        val releaseNonForced = CompletableDeferred<Unit>()
        val mockClient = mockk<AppActorBackendClient>(relaxed = true)
        coEvery { mockClient.getOfferings(any(), any()) } coAnswers {
            val eTag = firstArg<String?>()
            if (eTag != null) {
                nonForcedStarted.complete(Unit)
                releaseNonForced.await()
                notModifiedResponse(eTag = eTag)
            } else {
                freshOfferingsResponse(dto, eTag = "\"etag_fresh\"")
            }
        }
        val mockStoreAdapter = pricedStoreAdapter()
        val manager = AppActorOfferingsManager(
            backendClient = mockClient,
            cacheStore = offeringsCacheStore("offerings-force-vs-inflight-304", now = { now }),
            offlineProductCatalogStore = offlineProductCatalogStore("offerings-force-vs-inflight-304"),
            storeAdapter = mockStoreAdapter,
            dateProviderMillis = { now },
        )

        // Seed initial offerings + ETag.
        manager.getOfferings()
        now += 6 * 60 * 1_000L

        // Start a non-forced refresh (uses ETag and resolves via 304 without fresh store enrichment).
        val nonForced = async(Dispatchers.Default) { manager.getOfferings(forceRefresh = false) }
        nonForcedStarted.await()

        // Concurrent forceRefresh must NOT join the non-forced 304 fetch — it sends null ETag and force-refreshes Play.
        val forced = manager.getOfferings(forceRefresh = true)
        assertNotNull(forced.current)
        coVerify(atLeast = 1) { mockStoreAdapter.queryProductDetails(any(), forceRefresh = true) }
        coVerify(exactly = 2) { mockClient.getOfferings(null, null) }

        releaseNonForced.complete(Unit)
        nonForced.await()

        // On forced refresh failure (304 + Play unavailable), never fall back to stale in-memory cache.
        val failingClient = mockk<AppActorBackendClient>(relaxed = true)
        coEvery { failingClient.getOfferings(any(), any()) } returns freshOfferingsResponse(dto, eTag = "\"e1\"") andThenThrows
            AppActorBackendException.Network("offline")
        val failingAdapter = pricedStoreAdapter(failsOnQuery = { it > 1 })
        val failClosedManager = AppActorOfferingsManager(
            backendClient = failingClient,
            cacheStore = offeringsCacheStore("offerings-force-fail-closed"),
            offlineProductCatalogStore = offlineProductCatalogStore("offerings-force-fail-closed"),
            storeAdapter = failingAdapter,
        )
        assertNotNull(failClosedManager.getOfferings().current)
        val forcedError = runCatching { failClosedManager.getOfferings(forceRefresh = true) }.exceptionOrNull()
        assertNotNull("Expected forceRefresh to fail closed instead of returning stale memory", forcedError)
    }

    @Test
    fun `get offerings does not hide non transient backend errors behind cache fallback`() = runBlocking {
        val dto = fixtureOfferings()
        val cacheStore = offeringsCacheStore("offerings-no-fallback", now = { 0L })
        cacheStore.save(
            payload = AppActorBackendJson.instance.encodeToString(dto),
            eTag = "\"etag_123\"",
            verified = true,
        )
        val mockClient = mockk<AppActorBackendClient>(relaxed = true)
        coEvery { mockClient.getOfferings(any()) } throws IllegalStateException("decode bug")
        val mockStoreAdapter = mockk<AppActorStoreAdapter>(relaxed = true)
        coEvery { mockStoreAdapter.queryProductDetails(any()) } answers {
            val requests = firstArg<List<AppActorStoreProductRequest>>()
            requests.mapNotNull { request -> pricedProducts()[requestKey(request)] }
        }
        val manager = AppActorOfferingsManager(
            backendClient = mockClient,
            cacheStore = cacheStore,
            offlineProductCatalogStore = offlineProductCatalogStore("offerings-no-fallback"),
            storeAdapter = mockStoreAdapter,
        )

        val error = runCatching { manager.getOfferings() }.exceptionOrNull()

        assertTrue(error is com.appactor.android.models.AppActorError.Unknown)
    }

    @Test
    fun `unsigned 403 and 404 and verified rate limits retain cached Offerings`() = runBlocking {
        for (status in listOf(403, 404, 429)) {
            val cacheStore = offeringsCacheStore("offerings-refused-304")
            cacheStore.save(
                payload = AppActorBackendJson.instance.encodeToString(fixtureOfferings()),
                eTag = "\"etag_123\"",
                verified = true,
            )
            val mockClient = mockk<AppActorBackendClient>(relaxed = true)
            coEvery { mockClient.getOfferings(any()) } throws com.appactor.android.backend.client.AppActorBackendException.Http(statusCode = status, signatureVerified = status == 429)
            val mockStoreAdapter = mockk<AppActorStoreAdapter>(relaxed = true)
            coEvery { mockStoreAdapter.queryProductDetails(any()) } answers {
                val requests = firstArg<List<AppActorStoreProductRequest>>()
                requests.mapNotNull { request -> pricedProducts()[requestKey(request)] }
            }
            val manager = AppActorOfferingsManager(
                backendClient = mockClient,
                cacheStore = cacheStore,
                offlineProductCatalogStore = offlineProductCatalogStore("offerings-refused-304"),
                storeAdapter = mockStoreAdapter,
            )

            val offerings = manager.getOfferings()

            assertNotNull(offerings.current)
        }
    }

    @Test
    fun `get offerings serves the disk cache when the client refuses a 304`() = runBlocking {
        val cacheStore = offeringsCacheStore("offerings-refused-304")
        cacheStore.save(
            payload = AppActorBackendJson.instance.encodeToString(fixtureOfferings()),
            eTag = "\"etag_123\"",
            verified = true,
        )
        val mockClient = mockk<AppActorBackendClient>(relaxed = true)
        coEvery { mockClient.getOfferings(any()) } throws AppActorBackendException.Http(
            statusCode = 304,
            error = AppActorBackendErrorDTO(code = "CACHE_INCONSISTENCY"),
        )
        val mockStoreAdapter = mockk<AppActorStoreAdapter>(relaxed = true)
        coEvery { mockStoreAdapter.queryProductDetails(any()) } answers {
            val requests = firstArg<List<AppActorStoreProductRequest>>()
            requests.mapNotNull { request -> pricedProducts()[requestKey(request)] }
        }
        val manager = AppActorOfferingsManager(
            backendClient = mockClient,
            cacheStore = cacheStore,
            offlineProductCatalogStore = offlineProductCatalogStore("offerings-refused-304"),
            storeAdapter = mockStoreAdapter,
        )

        val offerings = manager.getOfferings()

        assertNotNull(offerings.current)
    }

    @Test
    fun `cache only rejects disk offerings cache when locale metadata mismatches current locale`() = runBlocking {
        val originalLocale = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("en-US"))
            val cacheStore = offeringsCacheStore("offerings-cache-only-locale-mismatch")
            cacheStore.save(
                payload = AppActorBackendJson.instance.encodeToString(fixtureOfferings()),
                eTag = "\"etag_123\"",
                verified = true,
                preferredLocales = listOf("en-US"),
            )
            val mockClient = mockk<AppActorBackendClient>(relaxed = true)
            coEvery { mockClient.getOfferings(any()) } returns freshOfferingsResponse(fixtureOfferings())
            val manager = AppActorOfferingsManager(
                backendClient = mockClient,
                cacheStore = cacheStore,
                offlineProductCatalogStore = offlineProductCatalogStore("offerings-cache-only-locale-mismatch"),
                storeAdapter = pricedStoreAdapter(),
            )

            Locale.setDefault(Locale.forLanguageTag("tr-TR"))
            assertNull(cacheStore.loadLocaleCompatible(listOf("tr-TR")))
            val refreshed = manager.getOfferings()

            assertEquals("off_main_android", refreshed.current?.id)
            coVerify(exactly = 1) { mockClient.getOfferings(null) }
        } finally {
            Locale.setDefault(originalLocale)
        }
    }

    @Test
    fun `cache only rejects legacy raw and pre-bump v1 keyless offerings cache on upgrade`() = runBlocking {
        val currentLocale = Locale.getDefault().toLanguageTag()
        val keylessDto = fixtureKeylessOfferings()
        val keylessJson = AppActorBackendJson.instance.encodeToString(keylessDto)
        val v1WrappedJson = """{"payload":${AppActorBackendJson.instance.encodeToString(keylessJson)},"preferredLocales":["$currentLocale"]}"""

        for ((label, legacyPayload) in listOf("raw" to keylessJson, "v1-wrapped" to v1WrappedJson)) {
            val directory = File(context.cacheDir, "tests/offerings-cache-only-legacy-$label-${UUID.randomUUID()}").apply {
                mkdirs()
            }
            val diskStore = AppActorCacheDiskStore(context, directory)
            val eTagManager = AppActorETagManager(diskStore = diskStore, responseVerificationEnabled = false)
            eTagManager.storeFresh(
                resource = AppActorCacheResource.Offerings,
                payload = legacyPayload,
                eTag = "\"etag_legacy\"",
                verified = true,
            )
            val cacheStore = AppActorOfferingsCacheStore(eTagManager)
            val mockClient = mockk<AppActorBackendClient>(relaxed = true)
            val manager = AppActorOfferingsManager(
                backendClient = mockClient,
                cacheStore = cacheStore,
                offlineProductCatalogStore = offlineProductCatalogStore("offerings-cache-only-legacy-$label"),
                storeAdapter = pricedStoreAdapter(),
            )

            assertNull(cacheStore.loadLocaleCompatible(listOf(currentLocale)))
            assertFalse(File(directory, "${AppActorCacheResource.Offerings.cacheKey}.json").exists())
            coVerify(exactly = 0) { mockClient.getOfferings(any()) }
            Unit
        }
    }

    @Test
    fun `upgraded app discards pre-bump keyless disk cache, skips stale etag, and fetches fresh lookupKeys`() = runBlocking {
        val currentLocale = Locale.getDefault().toLanguageTag()
        val directory = File(context.cacheDir, "tests/offerings-upgrade-keyless-${UUID.randomUUID()}").apply {
            mkdirs()
        }
        val diskStore = AppActorCacheDiskStore(context, directory)
        val eTagManager = AppActorETagManager(diskStore = diskStore, responseVerificationEnabled = false)
        val keylessJson = AppActorBackendJson.instance.encodeToString(fixtureKeylessOfferings())
        val legacyV1Wrapper = """{"payload":${AppActorBackendJson.instance.encodeToString(keylessJson)},"preferredLocales":["$currentLocale"]}"""
        eTagManager.storeFresh(
            resource = AppActorCacheResource.Offerings,
            payload = legacyV1Wrapper,
            eTag = "\"etag_same_backend_hash\"",
            verified = true,
        )

        val cacheStore = AppActorOfferingsCacheStore(eTagManager)
        val mockClient = mockk<AppActorBackendClient>(relaxed = true)
        coEvery { mockClient.getOfferings(any()) } answers {
            // Simulate live backend: if the SDK sent the old ETag it would get 304; with null it gets fresh 200.
            if (firstArg<String?>() == "\"etag_same_backend_hash\"") {
                notModifiedResponse(eTag = "\"etag_same_backend_hash\"")
            } else {
                freshOfferingsResponse(fixtureOfferings(), eTag = "\"etag_same_backend_hash\"")
            }
        }
        val manager = AppActorOfferingsManager(
            backendClient = mockClient,
            cacheStore = cacheStore,
            offlineProductCatalogStore = offlineProductCatalogStore("offerings-upgrade-keyless"),
            storeAdapter = pricedStoreAdapter(),
        )

        val offerings = manager.getOfferings()
        val current = requireNotNull(offerings.current)

        // Must NOT have sent the legacy ETag and must have fetched fresh lookupKeys.
        coVerify(exactly = 1) { mockClient.getOfferings(null) }
        assertEquals("pro_monthly", current.monthly?.lookupKey)
        assertEquals("pkg_pro_monthly", current.packageForLookupKey("pro_monthly")?.id)
        assertEquals("pkg_coin_pack_100", current.packageForLookupKey("coin_pack_100")?.id)
        assertNull(current.packageForLookupKey("nonexistent_key"))
    }

    @Test
    fun `offline launch after upgrade with legacy keyless disk cache fails instead of serving keyless packages`() = runBlocking {
        val currentLocale = Locale.getDefault().toLanguageTag()
        val directory = File(context.cacheDir, "tests/offerings-offline-upgrade-keyless-${UUID.randomUUID()}").apply {
            mkdirs()
        }
        val diskStore = AppActorCacheDiskStore(context, directory)
        val eTagManager = AppActorETagManager(diskStore = diskStore, responseVerificationEnabled = false)
        val keylessJson = AppActorBackendJson.instance.encodeToString(fixtureKeylessOfferings())
        val legacyV1Wrapper = """{"payload":${AppActorBackendJson.instance.encodeToString(keylessJson)},"preferredLocales":["$currentLocale"]}"""
        eTagManager.storeFresh(
            resource = AppActorCacheResource.Offerings,
            payload = legacyV1Wrapper,
            eTag = "\"etag_v1\"",
            verified = true,
        )

        val mockClient = mockk<AppActorBackendClient>(relaxed = true)
        coEvery { mockClient.getOfferings(any()) } throws AppActorBackendException.Network("offline")
        val manager = AppActorOfferingsManager(
            backendClient = mockClient,
            cacheStore = AppActorOfferingsCacheStore(eTagManager),
            offlineProductCatalogStore = offlineProductCatalogStore("offerings-offline-upgrade-keyless"),
            storeAdapter = pricedStoreAdapter(),
        )

        val error = runCatching { manager.getOfferings() }.exceptionOrNull()

        assertTrue(error is AppActorError.Network)
        assertNull(manager.cached())
        assertFalse(File(directory, "${AppActorCacheResource.Offerings.cacheKey}.json").exists())
    }

    @Test
    fun `offline launch with v2 disk cache preserves lookupKey and returns null without fallback for missing or unmatched key`() = runBlocking {
        val directory = File(context.cacheDir, "tests/offerings-offline-v2-lookup-${UUID.randomUUID()}").apply {
            mkdirs()
        }
        val diskStore = AppActorCacheDiskStore(context, directory)
        val cacheStore = AppActorOfferingsCacheStore(
            AppActorETagManager(diskStore = diskStore, responseVerificationEnabled = false)
        )
        val offlineCatalogStore = offlineProductCatalogStore("offerings-offline-v2-lookup")

        // First launch (online): cache a v2 offering with one keyed package and one keyless package.
        val fixture = fixtureOfferings()
        fun clearCoinLookupKey(offering: AppActorOfferingDTO): AppActorOfferingDTO = offering.copy(
            packages = offering.packages.map { pkg ->
                if (pkg.id == "pkg_coin_pack_100") pkg.copy(lookupKey = null) else pkg
            }
        )
        val mixedDto = fixture.copy(
            data = fixture.data.copy(
                currentOffering = fixture.data.currentOffering?.let(::clearCoinLookupKey),
                offerings = fixture.data.offerings.map(::clearCoinLookupKey),
            )
        )
        val onlineClient = mockk<AppActorBackendClient>(relaxed = true)
        coEvery { onlineClient.getOfferings(any()) } returns freshOfferingsResponse(mixedDto, eTag = "\"etag_v2\"")
        val firstLaunchManager = AppActorOfferingsManager(
            backendClient = onlineClient,
            cacheStore = cacheStore,
            offlineProductCatalogStore = offlineCatalogStore,
            storeAdapter = pricedStoreAdapter(),
        )
        firstLaunchManager.getOfferings()

        // Second launch (cold start, completely offline): loads from v2 disk cache.
        val offlineClient = mockk<AppActorBackendClient>(relaxed = true)
        coEvery { offlineClient.getOfferings(any()) } throws AppActorBackendException.Network("offline")
        val secondLaunchManager = AppActorOfferingsManager(
            backendClient = offlineClient,
            cacheStore = cacheStore,
            offlineProductCatalogStore = offlineCatalogStore,
            storeAdapter = pricedStoreAdapter(),
        )

        val offlineOfferings = secondLaunchManager.getOfferings()
        val current = requireNotNull(offlineOfferings.current)

        assertEquals("pkg_pro_monthly", current.packageForLookupKey("pro_monthly")?.id)
        assertEquals("pro_monthly", current.monthly?.lookupKey)
        assertNull(current.packages.first { it.id == "pkg_coin_pack_100" }.lookupKey)

        // Missing, unmatched, blank, or non-lookupKey identifiers must return null and NEVER fall back.
        assertNull(current.packageForLookupKey("coin_pack_100"))
        assertNull(current.packageForLookupKey("unknown_key"))
        assertNull(current.packageForLookupKey(""))
        assertNull(current.packageForLookupKey("   "))
        assertNull(current.packageForLookupKey("pkg_pro_monthly"))
        assertNull(current.packageForLookupKey("monthly"))
        assertNull(current.packageForLookupKey("com.appactor.pro.monthly"))
    }

    @Test
    fun `offline launch with bundled fallback offerings preserves lookupKey and never falls back on unmatched key`() = runBlocking {
        val mockClient = mockk<AppActorBackendClient>(relaxed = true)
        coEvery { mockClient.getOfferings(any()) } throws AppActorBackendException.Network("offline")
        val manager = offeringsManager(
            name = "offerings-fallback-lookup",
            backendClient = mockClient,
            storeAdapter = pricedStoreAdapter(),
        )
        manager.setFallbackOfferings(fixtureOfferings())

        val offerings = manager.getOfferings()
        val current = requireNotNull(offerings.current)

        assertEquals("pkg_pro_monthly", current.packageForLookupKey("pro_monthly")?.id)
        assertEquals("pkg_coin_pack_100", current.packageForLookupKey("coin_pack_100")?.id)
        assertNull(current.packageForLookupKey("missing_in_fallback"))
        assertNull(current.packageForLookupKey("monthly"))
    }

    @Test
    fun `cache only rejects locale mismatched warm memory cache`() = runBlocking {
        val originalLocale = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("en-US"))
            val dto = fixtureOfferings()
            val mockClient = mockk<AppActorBackendClient>(relaxed = true)
            coEvery { mockClient.getOfferings(any()) } returns freshOfferingsResponse(dto)
            val mockStoreAdapter = mockk<AppActorStoreAdapter>(relaxed = true)
            coEvery { mockStoreAdapter.queryProductDetails(any()) } answers {
                val requests = firstArg<List<AppActorStoreProductRequest>>()
                requests.mapNotNull { request -> pricedProducts()[requestKey(request)] }
            }
            val manager = AppActorOfferingsManager(
                backendClient = mockClient,
                cacheStore = offeringsCacheStore("offerings-memory-cache-only-locale-mismatch"),
                offlineProductCatalogStore = offlineProductCatalogStore("offerings-memory-cache-only-locale-mismatch"),
                storeAdapter = mockStoreAdapter,
            )

            manager.getOfferings()

            Locale.setDefault(Locale.forLanguageTag("tr-TR"))
            val refreshed = manager.getOfferings()

            assertEquals("off_main_android", refreshed.current?.id)
            coVerify(exactly = 2) { mockClient.getOfferings(null) }
        } finally {
            Locale.setDefault(originalLocale)
        }
    }

    @Test
    fun `locale mismatched disk cache does not participate in refresh etag flow`() = runBlocking {
        val originalLocale = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("en-US"))
            val dto = fixtureOfferings()
            val cacheStore = offeringsCacheStore("offerings-refresh-locale-mismatch")
            cacheStore.save(
                payload = AppActorBackendJson.instance.encodeToString(dto),
                eTag = "\"etag_123\"",
                verified = true,
                preferredLocales = listOf("en-US"),
            )
            val mockClient = mockk<AppActorBackendClient>(relaxed = true)
            coEvery { mockClient.getOfferings(any()) } returns freshOfferingsResponse(dto)
            val mockStoreAdapter = mockk<AppActorStoreAdapter>(relaxed = true)
            coEvery { mockStoreAdapter.queryProductDetails(any()) } answers {
                val requests = firstArg<List<AppActorStoreProductRequest>>()
                requests.mapNotNull { request -> pricedProducts()[requestKey(request)] }
            }
            val manager = AppActorOfferingsManager(
                backendClient = mockClient,
                cacheStore = cacheStore,
                offlineProductCatalogStore = offlineProductCatalogStore("offerings-refresh-locale-mismatch"),
                storeAdapter = mockStoreAdapter,
            )

            Locale.setDefault(Locale.forLanguageTag("tr-TR"))
            manager.getOfferings()

            coVerify(exactly = 1) { mockClient.getOfferings(null) }
        } finally {
            Locale.setDefault(originalLocale)
        }
    }

    @Test
    fun `return cached then refresh does not reuse locale mismatched warm memory cache`() = runBlocking {
        val originalLocale = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("en-US"))
            val dto = fixtureOfferings()
            val mockClient = mockk<AppActorBackendClient>(relaxed = true)
            coEvery { mockClient.getOfferings(any()) } returns freshOfferingsResponse(dto)
            val mockStoreAdapter = mockk<AppActorStoreAdapter>(relaxed = true)
            coEvery { mockStoreAdapter.queryProductDetails(any()) } answers {
                val requests = firstArg<List<AppActorStoreProductRequest>>()
                requests.mapNotNull { request -> pricedProducts()[requestKey(request)] }
            }
            val manager = AppActorOfferingsManager(
                backendClient = mockClient,
                cacheStore = offeringsCacheStore("offerings-memory-refresh-locale-mismatch"),
                offlineProductCatalogStore = offlineProductCatalogStore("offerings-memory-refresh-locale-mismatch"),
                storeAdapter = mockStoreAdapter,
            )

            manager.getOfferings()

            Locale.setDefault(Locale.forLanguageTag("tr-TR"))
            manager.getOfferings()

            coVerify(exactly = 2) { mockClient.getOfferings(null) }
        } finally {
            Locale.setDefault(originalLocale)
        }
    }

    @Test
    fun `current product entitlements prefers cached offerings payload before stale offline catalog`() = runBlocking {
        val cacheStore = offeringsCacheStore("offerings-entitlement-precedence")
        val offlineCatalogStore = offlineProductCatalogStore("offerings-entitlement-precedence")
        val dto = fixtureOfferings().copy(
            data = fixtureOfferings().data.copy(
                productEntitlements = mapOf(
                    "android:com.appactor.pro.monthly:monthly001" to listOf("fresh_premium")
                )
            )
        )
        cacheStore.save(
            payload = AppActorBackendJson.instance.encodeToString(dto),
            eTag = "\"etag_123\"",
            verified = true,
        )
        offlineCatalogStore.save(
            AppActorOfflineProductCatalog(
                productEntitlements = mapOf(
                    "android:com.appactor.pro.monthly:monthly001" to listOf("stale_premium")
                )
            )
        )
        val manager = AppActorOfferingsManager(
            backendClient = mockk(relaxed = true),
            cacheStore = cacheStore,
            offlineProductCatalogStore = offlineCatalogStore,
            storeAdapter = mockk(relaxed = true),
        )

        val entitlements = manager.currentProductEntitlements()

        assertEquals(
            listOf("fresh_premium"),
            entitlements["android:com.appactor.pro.monthly:monthly001"]
        )
    }

    @Test
    fun `current one time product type prefers cached offerings payload before stale offline catalog`() = runBlocking {
        val cacheStore = offeringsCacheStore("offerings-one-time-type-precedence")
        val offlineCatalogStore = offlineProductCatalogStore("offerings-one-time-type-precedence")
        val dto = fixtureOfferingsWithLogicalCoinProductId()
        cacheStore.save(
            payload = AppActorBackendJson.instance.encodeToString(dto),
            eTag = "\"etag_123\"",
            verified = true,
        )
        offlineCatalogStore.save(
            AppActorOfflineProductCatalog(
                oneTimeProductKinds = mapOf(
                    AppActorOfflineProductCatalog.oneTimeKey("com.appactor.coins.100") to
                        AppActorProductType.NonConsumable.wireValue
                )
            )
        )
        val manager = AppActorOfferingsManager(
            backendClient = mockk(relaxed = true),
            cacheStore = cacheStore,
            offlineProductCatalogStore = offlineCatalogStore,
            storeAdapter = mockk(relaxed = true),
        )

        val productType = manager.currentOneTimeProductType("com.appactor.coins.100")

        assertEquals(AppActorProductType.Consumable, productType)
    }

    @Test
    fun `current one time product type uses store product id from enriched offerings`() = runBlocking {
        val dto = fixtureOfferingsWithLogicalCoinProductId()
        val mockClient = mockk<AppActorBackendClient>(relaxed = true)
        coEvery { mockClient.getOfferings(any()) } returns freshOfferingsResponse(dto)
        val mockStoreAdapter = mockk<AppActorStoreAdapter>(relaxed = true)
        coEvery { mockStoreAdapter.queryProductDetails(any()) } answers {
            val requests = firstArg<List<AppActorStoreProductRequest>>()
            requests.mapNotNull { request -> pricedProducts()[requestKey(request)] }
        }
        val manager = AppActorOfferingsManager(
            backendClient = mockClient,
            cacheStore = offeringsCacheStore("offerings-one-time-store-id"),
            offlineProductCatalogStore = offlineProductCatalogStore("offerings-one-time-store-id"),
            storeAdapter = mockStoreAdapter,
        )

        manager.getOfferings()

        assertEquals(
            AppActorProductType.Consumable,
            manager.currentOneTimeProductType("com.appactor.coins.100"),
        )
        assertNull(manager.currentOneTimeProductType("logical_coin_pack_100"))
    }

    @Test
    fun `current one time product type falls back to persisted offline catalog when offerings cache is unavailable`() = runBlocking {
        val offlineCatalogStore = offlineProductCatalogStore("offerings-one-time-type-offline-fallback")
        offlineCatalogStore.save(
            AppActorOfflineProductCatalog(
                oneTimeProductKinds = mapOf(
                    AppActorOfflineProductCatalog.oneTimeKey("com.appactor.coins.100") to
                        AppActorProductType.Consumable.wireValue
                )
            )
        )
        val manager = AppActorOfferingsManager(
            backendClient = mockk(relaxed = true),
            cacheStore = offeringsCacheStore("offerings-one-time-type-offline-fallback"),
            offlineProductCatalogStore = offlineCatalogStore,
            storeAdapter = mockk(relaxed = true),
        )

        val productType = manager.currentOneTimeProductType("com.appactor.coins.100")

        assertEquals(AppActorProductType.Consumable, productType)
    }

    @Test
    fun `bootstrap prefetch seeds offline catalog before store enrichment completes`() = runBlocking {
        val dto = fixtureOfferings()
        val mockClient = mockk<AppActorBackendClient>(relaxed = true)
        coEvery { mockClient.getOfferings(any()) } returns freshOfferingsResponse(dto)
        val queryStarted = CompletableDeferred<Unit>()
        val releaseQuery = CompletableDeferred<Unit>()
        val mockStoreAdapter = mockk<AppActorStoreAdapter>(relaxed = true)
        coEvery { mockStoreAdapter.queryProductDetails(any()) } coAnswers {
            queryStarted.complete(Unit)
            releaseQuery.await()
            val requests = firstArg<List<AppActorStoreProductRequest>>()
            requests.mapNotNull { request -> pricedProducts()[requestKey(request)] }
        }
        val manager = AppActorOfferingsManager(
            backendClient = mockClient,
            cacheStore = offeringsCacheStore("offerings-bootstrap-prefetch"),
            offlineProductCatalogStore = offlineProductCatalogStore("offerings-bootstrap-prefetch"),
            storeAdapter = mockStoreAdapter,
        )

        val source = manager.prefetchForBootstrap()
        queryStarted.await()

        assertEquals(AppActorDiagnosticsDataSource.Network, source)
        assertEquals(
            listOf("premium"),
            manager.currentProductEntitlements()["android:com.appactor.pro.monthly:monthly001"]
        )
        assertNull(manager.cached())

        val earlyLookup = async(Dispatchers.Default) {
            manager.getOfferings()
        }
        assertFalse(earlyLookup.isCompleted)

        releaseQuery.complete(Unit)
        val offerings = earlyLookup.await()

        assertEquals("off_main_android", offerings.current?.id)
        assertNotNull(manager.cached())
    }

    @Test
    fun `clear cache prevents stale in flight enrich from repopulating offline product catalog`() = runBlocking {
        val dto = fixtureOfferings()
        val mockClient = mockk<AppActorBackendClient>(relaxed = true)
        coEvery { mockClient.getOfferings(any()) } returns freshOfferingsResponse(dto)
        val queryStarted = CompletableDeferred<Unit>()
        val releaseQuery = CompletableDeferred<Unit>()
        val mockStoreAdapter = mockk<AppActorStoreAdapter>(relaxed = true)
        coEvery { mockStoreAdapter.queryProductDetails(any()) } coAnswers {
            queryStarted.complete(Unit)
            releaseQuery.await()
            val requests = firstArg<List<AppActorStoreProductRequest>>()
            requests.mapNotNull { request -> pricedProducts()[requestKey(request)] }
        }
        val offlineCatalogStore = offlineProductCatalogStore("offerings-clear-race")
        val manager = AppActorOfferingsManager(
            backendClient = mockClient,
            cacheStore = offeringsCacheStore("offerings-clear-race"),
            offlineProductCatalogStore = offlineCatalogStore,
            storeAdapter = mockStoreAdapter,
        )

        val fetch = async(Dispatchers.Default) { runCatching { manager.getOfferings() } }
        queryStarted.await()
        manager.clearCache()
        releaseQuery.complete(Unit)
        // The fetch now runs in the background and the cleared request fails its caller.
        fetch.await()

        assertNull(offlineCatalogStore.load())
        assertTrue(manager.currentProductEntitlements().isEmpty())
    }

    @Test
    fun `a failed enrichment of the cached payload does not leave later offerings calls waiting`() = runBlocking {
        val manager = cachedPayloadManagerFailingFirstProductQuery("offerings-cached-enrich-failure")

        val cachedFailure = runCatching {
            manager.getOfferings()
        }.exceptionOrNull()
        assertNotNull(cachedFailure)

        val offerings = withTimeout(5_000L) { manager.getOfferings() }

        assertEquals("off_main_android", offerings.current?.id)
    }

    @Test
    fun `a refresh launched after reset cancelled the scope still releases waiting callers`() = runBlocking {
        // reset() cancels the runtime scope, which is the manager's background scope.
        val manager = cachedPayloadManagerFailingFirstProductQuery(
            name = "offerings-cancelled-scope",
            backgroundScope = CoroutineScope(Job().apply { cancel() }),
        )
        runCatching { manager.getOfferings() }

        val waiting = runCatching { withTimeout(5_000L) { manager.getOfferings() } }

        // The next caller either awaits the refresh and gets its error, or starts its own fetch once
        // the refresh has finished. It must never hang (a timeout) or end as if itself cancelled.
        assertFalse(waiting.exceptionOrNull() is CancellationException)
    }

    @Test
    fun `a 304 after a new payload failed to enrich serves that payload, not the older one in memory`() = runBlocking {
        var now = 1_710_000_000_000L
        val manager = offeringsManager(
            name = "offerings-304-after-failed-enrich",
            backendClient = clientServingNewPayloadAfterE1(),
            storeAdapter = pricedStoreAdapter(failsOnQuery = { it == 2 }),
            now = { now },
        )
        assertEquals("Main", manager.getOfferings().current?.displayName)

        now += 6 * 60 * 1_000
        // The new payload and its ETag are on disk, but enriching it fails in the background refresh.
        assertEquals("Main", manager.getOfferings().current?.displayName)
        manager.awaitInFlightForTests()

        // Next call confirms E2 with a 304 and enriches the Updated payload stored on disk.
        manager.getOfferings()
        manager.awaitInFlightForTests()
        assertEquals("Updated", manager.getOfferings().current?.displayName)
    }

    @Test
    fun `a 304 whose payload can't be enriched serves the older offerings in memory`() = runBlocking {
        var now = 1_710_000_000_000L
        val manager = offeringsManager(
            name = "offerings-304-memory-last-resort",
            backendClient = clientServingNewPayloadAfterE1(),
            storeAdapter = pricedStoreAdapter(failsOnQuery = { it > 1 }),
            now = { now },
        )
        manager.setFallbackOfferings(emptyOfferings())
        manager.getOfferings()
        now += 6 * 60 * 1_000
        runCatching { manager.getOfferings() }

        assertEquals("Main", manager.getOfferings().current?.displayName)
    }

    @Test
    fun `a 304 confirming the offerings in memory restarts their freshness`() = runBlocking {
        var now = 1_710_000_000_000L
        val backendClient = clientConfirmingE1()
        val storeAdapter = pricedStoreAdapter()
        val manager = offeringsManager("offerings-304-restarts-ttl", backendClient, storeAdapter, now = { now })
        manager.getOfferings()

        now += 6 * 60 * 1_000
        manager.getOfferings()
        assertEquals(AppActorDiagnosticsDataSource.Cache, manager.lastLoadSource())
        manager.getOfferings()

        coVerify(exactly = 2) { backendClient.getOfferings(any()) }
        coVerify(exactly = 1) { storeAdapter.queryProductDetails(any()) }
    }

    @Test
    fun `a 304 does not confirm offerings in memory built for another locale`() = runBlocking {
        val originalLocale = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("en-US"))
            // The backend isn't sent the locale, so both locales' payloads share the ETag.
            val backendClient = clientConfirmingE1()
            var clock = System.currentTimeMillis()
            val manager = offeringsManager(
                name = "offerings-304-other-locale",
                now = { clock },
                backendClient = backendClient,
                storeAdapter = pricedStoreAdapter(failsOnQuery = { it == 2 }),
            )
            manager.getOfferings()

            Locale.setDefault(Locale.forLanguageTag("tr-TR"))
            // The tr payload is saved, but enriching it fails. Age it into the 304 path.
            assertNotNull(runCatching { manager.getOfferings() }.exceptionOrNull())
            clock += 301_000L
            manager.getOfferings()
            manager.awaitInFlightForTests()
            manager.getOfferings()

            // The 304 enriched the tr entry, so the last call found fresh tr offerings in memory.
            coVerify(exactly = 3) { backendClient.getOfferings(any()) }
        } finally {
            Locale.setDefault(originalLocale)
        }
    }

    @Test
    fun `offline, offerings in memory beat the bundled fallback when the disk entry can't be enriched`() = runBlocking {
        var now = 1_710_000_000_000L
        val backendClient = mockk<AppActorBackendClient>(relaxed = true)
        coEvery { backendClient.getOfferings(any()) } returns freshOfferingsResponse(fixtureOfferings()) andThenThrows
            AppActorBackendException.Network("offline")
        val manager = offeringsManager(
            name = "offerings-offline-memory-last-resort",
            backendClient = backendClient,
            storeAdapter = pricedStoreAdapter(failsOnQuery = { it > 1 }),
            now = { now },
        )
        manager.setFallbackOfferings(emptyOfferings())
        manager.getOfferings()

        now += 6 * 60 * 1_000

        assertEquals("Main", manager.getOfferings().current?.displayName)
    }

    @Test
    fun `bundled fallback offerings seeded at bootstrap are stale at once`() = runBlocking {
        val backendClient = mockk<AppActorBackendClient>(relaxed = true)
        coEvery { backendClient.getOfferings(any()) } throws
            AppActorBackendException.Network("offline") andThen freshOfferingsResponse(fixtureOfferings())
        val manager = offeringsManager("offerings-bootstrap-fallback-stale", backendClient, pricedStoreAdapter())
        manager.setFallbackOfferings(fixtureOfferings())

        assertEquals(AppActorDiagnosticsDataSource.Cache, manager.prefetchForBootstrap())
        manager.getOfferings() // joins the bootstrap enrichment of the fallback, or refetches after it
        manager.getOfferings()

        coVerify(exactly = 2) { backendClient.getOfferings(any()) }
    }

    // The two backends below answer by the ETag they are sent, as the backend's content-hash ETag does.

    /** The fixture as e1; for e1 a new payload (current offering "Updated") as e2; then 304s for e2. */
    @Test
    fun diskBootstrapSkipsFreshAndServesStaleBeforeOneRevalidation() = runBlocking {
        var now = 1710000000000L
        val store = offeringsCacheStore("swr") { now }
        val client = mockk<AppActorBackendClient>()
        val release = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        coEvery { client.getOfferings("e1", "hash") } coAnswers {
            started.complete(Unit)
            release.await()
            notModifiedResponse("e1")
        }
        coEvery { client.getOfferings(null) } returns freshOfferingsResponse(
            emptyOfferings(),
        ).copy(eTag = "e1", bodySha256 = "hash")
        fun cold() = AppActorOfferingsManager(
            client, store, offlineProductCatalogStore("swr"), pricedStoreAdapter(),
            dateProviderMillis = { now },
        )
        cold().getOfferings(forceRefresh = true)
        val fresh = cold()
        assertEquals(AppActorDiagnosticsDataSource.Cache, fresh.prefetchForBootstrap())
        fresh.getOfferings()
        coVerify(exactly = 1) { client.getOfferings(any()) }
        now += 300_001
        val stale = cold()
        withTimeout(3000) {
            stale.prefetchForBootstrap()
            started.await()
            repeat(3) { stale.getOfferings() }
        }
        release.complete(Unit)
        stale.awaitInFlightForTests()
        assertEquals("hash", store.load()?.bodySha256)
        assertEquals(now, store.load()?.cachedAtMillis)
        coVerify(exactly = 1) { client.getOfferings("e1", "hash") }
    }

    private fun clientServingNewPayloadAfterE1(): AppActorBackendClient {
        val first = fixtureOfferings()
        val second = first.copy(
            data = first.data.copy(currentOffering = first.data.currentOffering?.copy(displayName = "Updated")),
        )
        return mockk<AppActorBackendClient>(relaxed = true).also { client ->
            coEvery { client.getOfferings(any()) } answers {
                when (firstArg<String?>()) {
                    null -> freshOfferingsResponse(first, eTag = "\"e1\"")
                    "\"e1\"" -> freshOfferingsResponse(second, eTag = "\"e2\"")
                    else -> notModifiedResponse(eTag = "\"e2\"")
                }
            }
        }
    }

    /** The fixture as e1, then 304s confirming e1. */
    private fun clientConfirmingE1(): AppActorBackendClient =
        mockk<AppActorBackendClient>(relaxed = true).also { client ->
            coEvery { client.getOfferings(any()) } answers {
                if (firstArg<String?>() == null) {
                    freshOfferingsResponse(fixtureOfferings(), eTag = "\"e1\"")
                } else {
                    notModifiedResponse(eTag = "\"e1\"")
                }
            }
        }

    /** A bundled fallback with no offerings, telling it apart from the fixture. */
    private fun emptyOfferings(): AppActorOfferingsEnvelopeDTO {
        val dto = fixtureOfferings()
        return dto.copy(data = dto.data.copy(currentOffering = null, offerings = emptyList()))
    }

    /** Resolves [pricedProducts]; the product queries [failsOnQuery] picks (counted from 1) fail as Play can. */
    private fun pricedStoreAdapter(failsOnQuery: (Int) -> Boolean = { false }): AppActorStoreAdapter {
        val productQueries = AtomicInteger(0)
        return mockk<AppActorStoreAdapter>(relaxed = true).also { adapter ->
            coEvery { adapter.queryProductDetails(any()) } answers {
                if (failsOnQuery(productQueries.incrementAndGet())) throw IllegalStateException("Billing unavailable")
                val requests = firstArg<List<AppActorStoreProductRequest>>()
                requests.mapNotNull { request -> pricedProducts()[requestKey(request)] }
            }
            coEvery { adapter.queryProductDetails(any(), any()) } coAnswers {
                adapter.queryProductDetails(firstArg())
            }
        }
    }

    private fun offeringsManager(
        name: String,
        backendClient: AppActorBackendClient,
        storeAdapter: AppActorStoreAdapter,
        now: () -> Long = { System.currentTimeMillis() },
    ) = AppActorOfferingsManager(
        backendClient = backendClient,
        cacheStore = offeringsCacheStore(name),
        offlineProductCatalogStore = offlineProductCatalogStore(name),
        storeAdapter = storeAdapter,
        dateProviderMillis = now,
    )

    /**
     * A manager with offerings cached on disk only, whose first Play product query fails (as with
     * BILLING_UNAVAILABLE), so serving the cached payload fails and leaves the refresh to run.
     */
    private fun cachedPayloadManagerFailingFirstProductQuery(
        name: String,
        backgroundScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    ): AppActorOfferingsManager {
        val dto = fixtureOfferings()
        val cacheStore = offeringsCacheStore(name)
        cacheStore.save(
            payload = AppActorBackendJson.instance.encodeToString(dto),
            eTag = "\"etag_123\"",
            verified = true,
        )
        val mockClient = mockk<AppActorBackendClient>(relaxed = true)
        coEvery { mockClient.getOfferings(any()) } returns freshOfferingsResponse(dto)
        val productQueries = AtomicInteger(0)
        val mockStoreAdapter = mockk<AppActorStoreAdapter>(relaxed = true)
        coEvery { mockStoreAdapter.queryProductDetails(any()) } coAnswers {
            if (productQueries.getAndIncrement() == 0) throw IllegalStateException("Billing unavailable")
            delay(1)
            val requests = firstArg<List<AppActorStoreProductRequest>>()
            requests.mapNotNull { request -> pricedProducts()[requestKey(request)] }
        }
        return AppActorOfferingsManager(
            backendClient = mockClient,
            cacheStore = cacheStore,
            offlineProductCatalogStore = offlineProductCatalogStore(name),
            storeAdapter = mockStoreAdapter,
            backgroundScope = backgroundScope,
        )
    }

    private fun freshOfferingsResponse(
        dto: AppActorOfferingsEnvelopeDTO,
        eTag: String = "\"etag_123\"",
    ): AppActorBackendHttpResponse<AppActorOfferingsEnvelopeDTO> {
        return AppActorBackendHttpResponse(
            body = dto,
            statusCode = 200,
            requestId = dto.requestId,
            eTag = eTag,
            isNotModified = false,
            signatureVerified = true,
        )
    }

    private fun notModifiedResponse(eTag: String): AppActorBackendHttpResponse<AppActorOfferingsEnvelopeDTO> {
        return AppActorBackendHttpResponse(
            body = null,
            statusCode = 304,
            requestId = "req_304",
            eTag = eTag,
            isNotModified = true,
            signatureVerified = true,
        )
    }

    private fun fixtureOfferings(): AppActorOfferingsEnvelopeDTO {
        val payload = requireNotNull(
            javaClass.classLoader?.getResource("fixtures/backend/offerings_android_sample.json")
        ).readText()
        return AppActorBackendJson.instance.decodeFromString(payload)
    }

    private fun fixtureKeylessOfferings(): AppActorOfferingsEnvelopeDTO {
        val fixture = fixtureOfferings()
        fun stripLookupKeys(offering: AppActorOfferingDTO): AppActorOfferingDTO = offering.copy(
            packages = offering.packages.map { it.copy(lookupKey = null) }
        )
        return fixture.copy(
            data = fixture.data.copy(
                currentOffering = fixture.data.currentOffering?.let(::stripLookupKeys),
                offerings = fixture.data.offerings.map(::stripLookupKeys),
            )
        )
    }

    private fun fixtureOfferingsWithLogicalCoinProductId(): AppActorOfferingsEnvelopeDTO {
        val fixture = fixtureOfferings()

        fun rewritePackage(packageDTO: AppActorPackageDTO): AppActorPackageDTO {
            if (packageDTO.id != "pkg_coin_pack_100") return packageDTO
            return packageDTO.copy(
                products = packageDTO.products.map { productRef ->
                    if (productRef.id == "prod_google_coins_100") {
                        productRef.copy(
                            productId = "logical_coin_pack_100",
                            storeProductId = "com.appactor.coins.100",
                        )
                    } else {
                        productRef
                    }
                }
            )
        }

        fun rewriteOffering(offeringDTO: AppActorOfferingDTO): AppActorOfferingDTO {
            return offeringDTO.copy(packages = offeringDTO.packages.map(::rewritePackage))
        }

        return fixture.copy(
            data = fixture.data.copy(
                currentOffering = fixture.data.currentOffering?.let(::rewriteOffering),
                offerings = fixture.data.offerings.map(::rewriteOffering),
                productEntitlements = mapOf(
                    "android:com.appactor.pro.monthly:monthly001" to listOf("premium"),
                    "android:com.appactor.coins.100" to listOf("coin_pack_100"),
                ),
            )
        )
    }

    private fun offeringsCacheStore(
        name: String,
        now: () -> Long = { System.currentTimeMillis() },
    ): AppActorOfferingsCacheStore {
        val directory = File(context.cacheDir, "tests/$name-${UUID.randomUUID()}")
        directory.mkdirs()
        val diskStore = AppActorCacheDiskStore(context, directory, dateProviderMillis = now)
        return AppActorOfferingsCacheStore(
            AppActorETagManager(
                diskStore = diskStore,
                responseVerificationEnabled = false,
                dateProviderMillis = now,
            )
        )
    }

    private fun offlineProductCatalogStore(name: String): com.appactor.android.cache.AppActorOfflineProductCatalogStore {
        val directory = File(context.cacheDir, "tests/$name-offline-catalog-${UUID.randomUUID()}")
        directory.mkdirs()
        val diskStore = AppActorCacheDiskStore(context, directory)
        return com.appactor.android.cache.AppActorOfflineProductCatalogStore(
            AppActorETagManager(
                diskStore = diskStore,
                responseVerificationEnabled = false,
            )
        )
    }

    private fun requestKey(
        productId: String,
        productType: AppActorProductType,
        basePlanId: String?,
        offerId: String?,
    ): String {
        return listOf(productType.name, productId, basePlanId.orEmpty(), offerId.orEmpty()).joinToString("|")
    }

    private fun requestKey(request: AppActorStoreProductRequest): String {
        return listOf(
            request.productType.name,
            request.productId,
            request.basePlanId.orEmpty(),
            request.offerId.orEmpty(),
        ).joinToString("|")
    }

    private fun pricedProducts(): Map<String, AppActorStoreProduct> {
        return mapOf(
            requestKey("com.appactor.pro.monthly", AppActorProductType.Subscription, "monthly001", "intro7d") to
                AppActorStoreProduct(
                    productId = "com.appactor.pro.monthly",
                    productType = AppActorProductType.Subscription,
                    basePlanId = "monthly001",
                    offerId = "intro7d",
                    localizedPrice = "$4.99",
                    priceAmountMicros = 4_990_000,
                    currencyCode = "USD",
                    displayName = "AppActor Pro Monthly",
                    description = "Premium monthly plan",
                ),
            requestKey("com.appactor.coins.100", AppActorProductType.Consumable, null, null) to
                AppActorStoreProduct(
                    productId = "com.appactor.coins.100",
                    productType = AppActorProductType.Consumable,
                    localizedPrice = "$1.99",
                    priceAmountMicros = 1_990_000,
                    currencyCode = "USD",
                    displayName = "100 Coins",
                    description = "Coin pack",
                ),
        )
    }
}
