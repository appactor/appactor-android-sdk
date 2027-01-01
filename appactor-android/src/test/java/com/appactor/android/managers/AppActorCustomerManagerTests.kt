package com.appactor.android.managers

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.appactor.android.backend.client.AppActorBackendClient
import com.appactor.android.backend.client.AppActorBackendHttpResponse
import com.appactor.android.backend.client.AppActorBackendJson
import com.appactor.android.backend.dto.AppActorCustomerEnvelopeDTO
import com.appactor.android.backend.dto.AppActorIdentifyRequestDTO
import com.appactor.android.backend.dto.AppActorLoginRequestDTO
import com.appactor.android.backend.dto.AppActorLoginResponseDTO
import com.appactor.android.backend.dto.AppActorOfferingsEnvelopeDTO
import com.appactor.android.billing.AppActorStoreAdapter
import com.appactor.android.billing.AppActorStoreProduct
import com.appactor.android.billing.AppActorStoreProductRequest
import com.appactor.android.billing.AppActorStorePurchase
import com.appactor.android.cache.AppActorCacheDiskStore
import com.appactor.android.cache.AppActorCustomerCacheStore
import com.appactor.android.cache.AppActorETagManager
import com.appactor.android.cache.AppActorOfflineProductCatalogStore
import com.appactor.android.cache.AppActorOfferingsCacheStore
import com.appactor.android.internal.AppActorSDK
import com.appactor.android.models.AppActorConfiguration
import com.appactor.android.models.AppActorEnvironment
import com.appactor.android.models.AppActorPlatformInfo
import com.appactor.android.models.AppActorProductType
import com.appactor.android.models.appActorGoogleObfuscatedAccountId
import com.appactor.android.storage.AppActorFoldedAppUser
import com.appactor.android.storage.AppActorIdentityStore
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
class AppActorCustomerManagerTests {

    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    @Test
    fun `verified identify seeds the shared customer cache and confirms only a boolean ack`() = runBlocking {
        val client = mockk<AppActorBackendClient>()
        coEvery { client.getOfferings(any()) } returns freshOfferingsResponse(fixtureOfferings())
        val manager = createCustomerManager(client)
        val user = "user_android_123"
        val launch = LaunchProfile(user, 0, mapOf("platform" to kotlinx.serialization.json.JsonPrimitive("android")), "fp")
        val body = fixtureCustomer("fixtures/backend/customer_android_active.json").copy(appUserId = user, profileQueued = true)
        val json = AppActorBackendJson.instance
        val wire = json.encodeToString(AppActorCustomerEnvelopeDTO.serializer(), body)
        val decoded = json.decodeFromString(AppActorCustomerEnvelopeDTO.serializer(), wire)
        assertEquals(true, decoded.profileQueued)
        val invalid = wire.replace("\"profileQueued\":true", "\"profileQueued\":\"true\"")
        assertEquals(null, json.decodeFromString(AppActorCustomerEnvelopeDTO.serializer(), invalid).profileQueued)
        coEvery { client.identify(any()) } returns freshCustomerResponse(decoded)
        assertEquals(user, manager.getCustomerInfo(user, launch = launch).appUserId)
        assertTrue(launch.queued)
        coVerify(exactly = 1) { client.identify(match { it.profile == launch.fields && it.appUserId == user }) }
        coVerify(exactly = 0) { client.getCustomer(any(), any()) }
        coEvery { client.getCustomer(user, "\"etag_customer\"") } returns freshCustomerResponse(body)
        manager.getCustomerInfo(user)
        coVerify(exactly = 1) { client.getCustomer(user, "\"etag_customer\"") }
    }

    @Test
    fun `unsigned and wrong user identifies fall back without acknowledging fields`() = runBlocking {
        val user = "user_android_123"
        for (signed in listOf(false, true)) {
            val client = mockk<AppActorBackendClient>()
            coEvery { client.getOfferings(any()) } returns freshOfferingsResponse(fixtureOfferings())
            val manager = createCustomerManager(client)
            val launch = LaunchProfile(user, 0, emptyMap(), "fp")
            val body = fixtureCustomer("fixtures/backend/customer_android_active.json").copy(appUserId = user)
            val wrong = body.copy(appUserId = if (signed) "other" else user, profileQueued = true)
            coEvery { client.identify(any()) } returns freshCustomerResponse(wrong).copy(signatureVerified = signed)
            coEvery { client.getCustomer(user, null) } returns freshCustomerResponse(body)
            assertEquals(user, manager.getCustomerInfo(user, launch = launch).appUserId)
            assertFalse(launch.queued)
            coVerify(exactly = 1) { client.getCustomer(user, null) }
        }
    }

    @Test
    fun `a delayed 304 cannot rotate a newer seed etag`() = runBlocking {
        val client = mockk<AppActorBackendClient>()
        coEvery { client.getOfferings(any()) } returns freshOfferingsResponse(fixtureOfferings())
        val manager = createCustomerManager(client)
        val user = "user_android_123"
        val old = fixtureCustomer("fixtures/backend/customer_android_active.json")
        val newer = fixtureCustomer("fixtures/backend/customer_android_expired.json")
        manager.seedEnvelope(user, old, "old", true, emptyMap())
        coEvery { client.getCustomer(user, "old") } coAnswers {
            manager.seedEnvelope(user, newer, "new", true, emptyMap())
            AppActorBackendHttpResponse(null, 304, eTag = "rotated-old", isNotModified = true)
        }
        coEvery { client.getCustomer(user, "new") } returns freshCustomerResponse(newer)
        assertEquals(newer.requestId, manager.getCustomerInfo(user).requestId)
        manager.getCustomerInfo(user)
        coVerify(exactly = 1) { client.getCustomer(user, "new") }
    }

    @Test
    fun `older GET and seed cannot replace a newer customer or etag`() = runBlocking {
        val client = mockk<AppActorBackendClient>()
        coEvery { client.getOfferings(any()) } returns freshOfferingsResponse(fixtureOfferings())
        val manager = createCustomerManager(client)
        val user = "user_android_123"
        val old = fixtureCustomer("fixtures/backend/customer_android_active.json")
        val newer = fixtureCustomer("fixtures/backend/customer_android_expired.json")
        coEvery { client.getCustomer(user, any()) } returns freshCustomerResponse(old)
        manager.seedEnvelope(user, newer, "new", true, emptyMap())
        assertEquals(newer.requestId, manager.getCustomerInfo(user).requestId)
        assertEquals(newer.requestId, manager.seedEnvelope(user, old, "old", true, emptyMap()).requestId)
        assertEquals(newer.requestId, manager.cachedInfo(user)?.requestId)
        manager.getCustomerInfo(user)
        coVerify(exactly = 2) { client.getCustomer(user, "new") }
    }

    @Test
    fun `clear cancels shared GET and fences late forced responses`() = runBlocking {
        val client = mockk<AppActorBackendClient>()
        coEvery { client.getOfferings(any()) } returns freshOfferingsResponse(fixtureOfferings())
        val manager = createCustomerManager(client)
        val user = "user_android_123"
        val response = freshCustomerResponse(fixtureCustomer("fixtures/backend/customer_android_active.json"))
        for (forced in listOf(false, true)) {
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            coEvery { client.getCustomer(user, any()) } coAnswers {
                started.complete(Unit)
                release.await()
                response
            }
            val request = async { runCatching { manager.getCustomerInfo(user, forced) } }
            withTimeout(5000) { started.await() }
            manager.clearCache(user)
            try {
                assertTrue(withTimeout(5000) { request.await() }.isFailure)
            } finally {
                release.complete(Unit)
            }
            assertEquals(null, manager.cachedInfo(user))
        }
    }

    @Test
    fun `identify seeds cache and updates identity`() = runBlocking {
        val identifyRequestSlot = slot<AppActorIdentifyRequestDTO>()
        val mockClient = mockk<AppActorBackendClient>(relaxed = true)
        coEvery { mockClient.getOfferings(any()) } returns freshOfferingsResponse(fixtureOfferings())
        coEvery { mockClient.identify(capture(identifyRequestSlot)) } returns freshCustomerResponse(
            fixtureCustomer("fixtures/backend/customer_android_active.json")
        )
        val manager = createCustomerManager(mockClient)

        val info = manager.identify()

        assertEquals("user_android_123", info.appUserId)
        assertEquals("user_android_123", identifyRequestSlot.captured.appUserId)
        assertEquals("user_android_123", manager.cachedInfo("user_android_123")?.appUserId)
    }

    @Test
    fun `a null product id from the backend maps to an empty product identifier`() = runBlocking {
        val mockClient = mockk<AppActorBackendClient>(relaxed = true)
        coEvery { mockClient.getOfferings(any()) } returns freshOfferingsResponse(fixtureOfferings())
        coEvery { mockClient.identify(any()) } returns freshCustomerResponse(
            fixtureCustomer("fixtures/backend/customer_null_product_id.json")
        )
        val manager = createCustomerManager(mockClient)

        val info = manager.identify()

        assertEquals("", info.subscriptions["premium"]?.productIdentifier)
        assertEquals("", info.nonSubscriptions["coins"]?.single()?.productIdentifier)
    }

    @Test
    fun `entitlement dates take the original from purchaseDate and the latest from renewedAt`() = runBlocking {
        val fixture = fixtureCustomer("fixtures/backend/customer_android_active.json")
        val premium = fixture.customer.entitlements.getValue("premium")
        val renewed = fixture.copy(
            customer = fixture.customer.copy(
                entitlements = mapOf("premium" to premium.copy(renewedAt = "2026-04-14T09:00:00.000Z")),
            ),
        )
        val mockClient = mockk<AppActorBackendClient>(relaxed = true)
        coEvery { mockClient.getOfferings(any()) } returns freshOfferingsResponse(fixtureOfferings())
        coEvery { mockClient.identify(any()) } returns freshCustomerResponse(renewed)
        val manager = createCustomerManager(mockClient)

        val entitlement = manager.identify().entitlements.getValue("premium")

        assertEquals(java.time.Instant.parse("2026-03-14T09:00:00.000Z"), entitlement.originalPurchaseDate)
        assertEquals(java.time.Instant.parse("2026-04-14T09:00:00.000Z"), entitlement.latestPurchaseDate)
    }

    @Test
    fun `identify sends sdk version telemetry`() = runBlocking {
        val identifyRequestSlot = slot<AppActorIdentifyRequestDTO>()
        val mockClient = mockk<AppActorBackendClient>(relaxed = true)
        coEvery { mockClient.getOfferings(any()) } returns freshOfferingsResponse(fixtureOfferings())
        coEvery { mockClient.identify(capture(identifyRequestSlot)) } returns freshCustomerResponse(
            fixtureCustomer("fixtures/backend/customer_android_active.json")
        )
        val manager = createCustomerManager(mockClient)

        manager.identify()

        assertEquals(AppActorSDK.version, identifyRequestSlot.captured.sdkVersion)
    }

    @Test
    fun `identify sends wrapper platform info telemetry`() = runBlocking {
        val identifyRequestSlot = slot<AppActorIdentifyRequestDTO>()
        val mockClient = mockk<AppActorBackendClient>(relaxed = true)
        coEvery { mockClient.getOfferings(any()) } returns freshOfferingsResponse(fixtureOfferings())
        coEvery { mockClient.identify(capture(identifyRequestSlot)) } returns freshCustomerResponse(
            fixtureCustomer("fixtures/backend/customer_android_active.json")
        )
        val manager = createCustomerManager(
            backendClient = mockClient,
            options = AppActorConfiguration.Options(platformInfo = AppActorPlatformInfo("flutter", "0.0.8")),
        )

        manager.identify()

        assertEquals("flutter", identifyRequestSlot.captured.platformFlavor)
        assertEquals("0.0.8", identifyRequestSlot.captured.platformVersion)
    }

    @Test
    fun `get customer info always goes to network with etag for 304`() = runBlocking {
        val cachedEnvelope = fixtureCustomer("fixtures/backend/customer_android_active.json")
        val mockClient = mockk<AppActorBackendClient>(relaxed = true)
        coEvery { mockClient.getOfferings(any()) } returns freshOfferingsResponse(fixtureOfferings())
        coEvery { mockClient.identify(any()) } returns freshCustomerResponse(cachedEnvelope)
        coEvery { mockClient.getCustomer(any(), any()) } returns AppActorBackendHttpResponse(
            body = null,
            statusCode = 304,
            requestId = "req_304",
            eTag = "\"etag_customer\"",
            isNotModified = true,
        )
        val manager = createCustomerManager(mockClient)
        manager.identify()

        val info = manager.getCustomerInfo("user_android_123")

        assertTrue(info.hasActiveEntitlement("premium"))
        coVerify(exactly = 1) { mockClient.getCustomer(any(), any()) }
    }

    @Test
    fun `resetFreshness preserves data and etag but makes cache stale`() = runBlocking {
        val mockClient = mockk<AppActorBackendClient>(relaxed = true)
        coEvery { mockClient.getOfferings(any()) } returns freshOfferingsResponse(fixtureOfferings())
        coEvery { mockClient.identify(any()) } returns freshCustomerResponse(
            fixtureCustomer("fixtures/backend/customer_android_active.json")
        )
        val manager = createCustomerManager(mockClient)
        manager.identify()
        assertTrue(manager.isCustomerCacheFresh("user_android_123"))

        manager.resetFreshness("user_android_123")

        assertFalse(manager.isCustomerCacheFresh("user_android_123"))
        // Data is still accessible via cachedInfo (ETag preserved for 304)
        val cached = manager.cachedInfo("user_android_123")
        assertEquals("user_android_123", cached?.appUserId)
    }

    @Test
    fun `isCustomerCacheFresh rejects backward clock drift exceeding five minutes`() = runBlocking {
        var nowMillis = 10_000_000L
        val mockClient = mockk<AppActorBackendClient>(relaxed = true)
        coEvery { mockClient.getOfferings(any()) } returns freshOfferingsResponse(fixtureOfferings())
        coEvery { mockClient.identify(any()) } returns freshCustomerResponse(
            fixtureCustomer("fixtures/backend/customer_android_active.json")
        )
        val manager = createCustomerManager(mockClient, dateProviderMillis = { nowMillis })
        manager.identify()
        assertTrue(manager.isCustomerCacheFresh("user_android_123"))

        // Rolling the device clock backward by 6 minutes must invalidate cache freshness.
        nowMillis -= 6 * 60 * 1_000L
        assertFalse(manager.isCustomerCacheFresh("user_android_123"))
    }

    @Test
    fun `active entitlement keys offline derives from active play purchases and offerings mapping`() = runBlocking {
        val mockClient = mockk<AppActorBackendClient>(relaxed = true)
        coEvery { mockClient.getOfferings(any()) } returns freshOfferingsResponse(fixtureOfferings())
        coEvery { mockClient.identify(any()) } returns freshCustomerResponse(
            fixtureCustomer("fixtures/backend/customer_android_active.json")
        )
        val mockStoreAdapter = mockk<AppActorStoreAdapter>(relaxed = true)
        coEvery { mockStoreAdapter.queryProductDetails(any()) } answers {
            val requests = firstArg<List<AppActorStoreProductRequest>>()
            requests.map { request ->
                AppActorStoreProduct(
                    productId = request.productId,
                    productType = request.productType,
                    basePlanId = request.basePlanId,
                    offerId = request.offerId,
                    localizedPrice = if (request.productType == AppActorProductType.Subscription) "$4.99" else "$1.99",
                )
            }
        }
        coEvery { mockStoreAdapter.queryActivePurchases() } returns listOf(
            AppActorStorePurchase(
                productId = "com.appactor.pro.monthly",
                productType = AppActorProductType.Subscription,
                purchaseToken = "token_123",
                orderId = "GPA.1234",
                purchaseTimeMillis = 1_710_000_000_000,
                purchaseState = com.appactor.android.billing.AppActorStorePurchaseState.Purchased,
                basePlanId = "monthly001",
                offerId = "intro7d",
                isAcknowledged = true,
                isAutoRenewing = true,
                obfuscatedAccountId = appActorGoogleObfuscatedAccountId("user_android_123"),
            )
        )
        val manager = createCustomerManager(mockClient, mockStoreAdapter)
        manager.identify()

        val keys = manager.activeEntitlementKeysOffline("user_android_123")

        assertEquals(setOf("premium"), keys)
    }

    @Test
    fun `get customer info on 304 returns cached payload and refresh request id`() = runBlocking {
        val cachedEnvelope = fixtureCustomer("fixtures/backend/customer_android_active.json")
        val mockClient = mockk<AppActorBackendClient>(relaxed = true)
        coEvery { mockClient.getOfferings(any()) } returns freshOfferingsResponse(fixtureOfferings())
        coEvery { mockClient.identify(any()) } returns freshCustomerResponse(cachedEnvelope)
        coEvery { mockClient.getCustomer(any(), any()) } returns AppActorBackendHttpResponse(
            body = null,
            statusCode = 304,
            requestId = "req_customer_304",
            eTag = "\"etag_customer\"",
            isNotModified = true,
        )
        val manager = createCustomerManager(mockClient)
        manager.identify()

        val info = manager.getCustomerInfo("user_android_123", forceRefresh = true)

        assertEquals("req_customer_304", info.requestId)
        assertTrue(info.hasActiveEntitlement("premium"))
    }

    @Test
    fun `force refresh does not fall back to stale cache on network error`() = runBlocking {
        var now = 1_710_000_000_000L
        val mockClient = mockk<AppActorBackendClient>(relaxed = true)
        coEvery { mockClient.getOfferings(any()) } returns freshOfferingsResponse(fixtureOfferings())
        coEvery { mockClient.identify(any()) } returns freshCustomerResponse(
            fixtureCustomer("fixtures/backend/customer_android_active.json")
        )
        coEvery { mockClient.getCustomer(any(), any()) } throws java.io.IOException("offline")
        val manager = createCustomerManager(
            backendClient = mockClient,
            dateProviderMillis = { now },
        )
        manager.identify()
        now += 10 * 60 * 1_000

        val error = runCatching {
            manager.getCustomerInfo("user_android_123", forceRefresh = true)
        }.exceptionOrNull()

        assertTrue(error is java.io.IOException)
    }

    @Test
    fun `unsigned 403 and 404 and verified rate limits retain cached Customer`() = runBlocking {
        for (status in listOf(403, 404, 429)) {
            val mockClient = mockk<AppActorBackendClient>(relaxed = true)
            coEvery { mockClient.getOfferings(any()) } returns freshOfferingsResponse(fixtureOfferings())
            coEvery { mockClient.identify(any()) } returns freshCustomerResponse(
                fixtureCustomer("fixtures/backend/customer_android_active.json")
            )
            coEvery { mockClient.getCustomer(any(), any()) } throws
                com.appactor.android.backend.client.AppActorBackendException.Http(statusCode = status, signatureVerified = status == 429)
            val manager = createCustomerManager(mockClient)
            manager.identify()

            val info = manager.getCustomerInfo("user_android_123")

            assertTrue(info.hasActiveEntitlement("premium"))
        }
    }

    @Test
    fun `a rate limited fetch falls back to the cached customer`() = runBlocking {
        val mockClient = mockk<AppActorBackendClient>(relaxed = true)
        coEvery { mockClient.getOfferings(any()) } returns freshOfferingsResponse(fixtureOfferings())
        coEvery { mockClient.identify(any()) } returns freshCustomerResponse(
            fixtureCustomer("fixtures/backend/customer_android_active.json")
        )
        coEvery { mockClient.getCustomer(any(), any()) } throws
            com.appactor.android.backend.client.AppActorBackendException.Http(statusCode = 429, requestId = "req_429")
        val manager = createCustomerManager(mockClient)
        manager.identify()

        val info = manager.getCustomerInfo("user_android_123")

        assertTrue(info.hasActiveEntitlement("premium"))
    }

    @Test
    fun `login uses backend login response and updates identity state`() = runBlocking {
        val loginRequestSlot = slot<AppActorLoginRequestDTO>()
        val mockClient = mockk<AppActorBackendClient>(relaxed = true)
        coEvery { mockClient.getOfferings(any()) } returns freshOfferingsResponse(fixtureOfferings())
        coEvery { mockClient.identify(any()) } returns freshCustomerResponse(
            fixtureCustomer("fixtures/backend/customer_android_active.json")
        )
        coEvery { mockClient.login(capture(loginRequestSlot)) } returns AppActorBackendHttpResponse(
            body = AppActorLoginResponseDTO(
                requestId = "req_login_001",
                appUserId = "user_android_456",
                customer = fixtureCustomer("fixtures/backend/customer_android_active.json").customer,
            ),
            statusCode = 200,
            requestId = "req_login_001",
            eTag = "\"etag_login\"",
            signatureVerified = true,
        )
        val manager = createCustomerManager(mockClient)

        val info = manager.logIn(
            currentAppUserId = "user_android_123",
            newAppUserId = "user_android_456",
        )

        assertEquals("user_android_123", loginRequestSlot.captured.currentAppUserId)
        assertEquals("user_android_456", loginRequestSlot.captured.newAppUserId)
        assertEquals("user_android_456", info.appUserId)
        assertEquals("user_android_456", manager.cachedInfo("user_android_456")?.appUserId)
    }

    @Test
    fun `login with same user id still uses backend login endpoint`() = runBlocking {
        val loginRequestSlot = slot<AppActorLoginRequestDTO>()
        val mockClient = mockk<AppActorBackendClient>(relaxed = true)
        coEvery { mockClient.getOfferings(any()) } returns freshOfferingsResponse(fixtureOfferings())
        coEvery { mockClient.login(capture(loginRequestSlot)) } returns AppActorBackendHttpResponse(
            body = AppActorLoginResponseDTO(
                requestId = "req_login_same_user",
                appUserId = "user_android_123",
                customer = fixtureCustomer("fixtures/backend/customer_android_active.json").customer,
            ),
            statusCode = 200,
            requestId = "req_login_same_user",
            eTag = "\"etag_login_same_user\"",
            signatureVerified = true,
        )
        val manager = createCustomerManager(mockClient)

        val info = manager.logIn(
            currentAppUserId = "user_android_123",
            newAppUserId = "user_android_123",
        )

        assertEquals("user_android_123", loginRequestSlot.captured.currentAppUserId)
        assertEquals("user_android_123", loginRequestSlot.captured.newAppUserId)
        assertEquals("user_android_123", info.appUserId)
        coVerify(exactly = 1) { mockClient.login(any()) }
        coVerify(exactly = 0) { mockClient.identify(any()) }
    }

    @Test
    fun `customer cache freshness reflects foreground ttl`() = runBlocking {
        val mockClient = mockk<AppActorBackendClient>(relaxed = true)
        coEvery { mockClient.getOfferings(any()) } returns freshOfferingsResponse(fixtureOfferings())
        coEvery { mockClient.identify(any()) } returns freshCustomerResponse(
            fixtureCustomer("fixtures/backend/customer_android_active.json")
        )
        val manager = createCustomerManager(backendClient = mockClient)
        manager.identify()

        assertTrue(manager.isCustomerCacheFresh("user_android_123"))
        assertFalse(manager.isCustomerCacheFresh("missing_user"))
    }

    @Test
    fun `get customer info never writes the identity`() = runBlocking {
        val mockClient = mockk<AppActorBackendClient>(relaxed = true)
        coEvery { mockClient.getOfferings(any()) } returns freshOfferingsResponse(fixtureOfferings())
        coEvery { mockClient.getCustomer(any(), any()) } returns freshCustomerResponse(
            fixtureCustomer("fixtures/backend/customer_android_active.json")
        )
        val identityStore = mockIdentityStore()
        val manager = createCustomerManager(mockClient, identityStore = identityStore)

        // A fetch that outlives its session (a reset or logout while in flight) must not
        // restore that session's user.
        manager.getCustomerInfo("user_signed_out", forceRefresh = true)
        manager.getCustomerInfo("user_signed_out")

        verify(exactly = 0) { identityStore.setAppUserId(any()) }
        verify(exactly = 0) { identityStore.setLastRequestId(any()) }
    }

    @Test
    fun dynamicCustomerPollingAppliesOnlyToVerifiedAutomaticReads() = runBlocking {
        var now = 1710000000000L
        val client = mockk<AppActorBackendClient>()
        coEvery { client.getOfferings(any()) } returns freshOfferingsResponse(fixtureOfferings())
        val manager = createCustomerManager(client, dateProviderMillis = { now })
        val user = "appactor-anon-free"
        val free = AppActorCustomerEnvelopeDTO(appUserId = user, customer = com.appactor.android.backend.dto.AppActorCustomerDTO())
        fun expiresAfter(seconds: Long, id: String = user) {
            now += seconds * 1000L - 1
            assertTrue(manager.isCustomerCacheFresh(id))
            now++
            assertFalse(manager.isCustomerCacheFresh(id))
        }
        coEvery { client.getCustomer(user, any()) } returns freshCustomerResponse(free)
        manager.getCustomerInfo(user)
        manager.getCustomerInfo(user)
        coVerify(exactly = 2) { client.getCustomer(user, any()) }
        expiresAfter(21600)
        manager.seedEnvelope("id", free.copy(appUserId = "id"), null, true, emptyMap())
        expiresAfter(300, "id")
        for (status in listOf("billing_retry", "grace", "grace_period")) {
            val sub = com.appactor.android.backend.dto.AppActorSubscriptionDTO(status = status)
            val body = free.copy(customer = free.customer.copy(subscriptions = mapOf("pro" to sub)))
            manager.seedEnvelope(user, body, null, true, emptyMap())
            expiresAfter(300)
        }
        manager.seedEnvelope(user, free, null, false, emptyMap())
        assertFalse(manager.isCustomerCacheFresh(user))
        coEvery { client.getCustomer(user, any()) } returns freshCustomerResponse(
            free.copy(recommendedRefreshSeconds = 750L),
        )
        manager.getCustomerInfo(user)
        expiresAfter(750)
        coEvery { client.getCustomer(user, any()) } returns freshCustomerResponse(free).copy(customerPollTtl = 1L)
        manager.getCustomerInfo(user)
        expiresAfter(300)
        coEvery { client.getCustomer(user, any()) } returns AppActorBackendHttpResponse(
            null, 304, isNotModified = true, signatureVerified = true, customerPollTtl = 100000L,
        )
        manager.getCustomerInfo(user)
        expiresAfter(86400)
        manager.invalidateCustomerInfoCache(user)
        assertEquals(null, manager.cachedInfo(user))
    }

    private fun createCustomerManager(
        backendClient: AppActorBackendClient,
        storeAdapter: AppActorStoreAdapter = mockk<AppActorStoreAdapter>(relaxed = true).also { mock ->
            coEvery { mock.queryProductDetails(any()) } answers {
                val requests = firstArg<List<AppActorStoreProductRequest>>()
                requests.map { request ->
                    AppActorStoreProduct(
                        productId = request.productId,
                        productType = request.productType,
                        basePlanId = request.basePlanId,
                        offerId = request.offerId,
                        localizedPrice = if (request.productType == AppActorProductType.Subscription) "$4.99" else "$1.99",
                    )
                }
            }
            coEvery { mock.queryActivePurchases() } returns emptyList()
        },
        options: AppActorConfiguration.Options = AppActorConfiguration.Options(),
        dateProviderMillis: () -> Long = { System.currentTimeMillis() },
        identityStore: AppActorIdentityStore = mockIdentityStore(),
    ): AppActorCustomerManager {
        val offlineProductCatalogStore = AppActorOfflineProductCatalogStore(
            AppActorETagManager(
                diskStore = AppActorCacheDiskStore(
                    context,
                    File(context.cacheDir, "tests/offline-product-${UUID.randomUUID()}")
                ),
                responseVerificationEnabled = false,
            )
        )
        val offeringsManager = AppActorOfferingsManager(
            backendClient = backendClient,
            cacheStore = AppActorOfferingsCacheStore(
                AppActorETagManager(
                    diskStore = AppActorCacheDiskStore(
                        context,
                        File(context.cacheDir, "tests/off-${UUID.randomUUID()}")
                    ),
                    responseVerificationEnabled = false,
                )
            ),
            offlineProductCatalogStore = offlineProductCatalogStore,
            storeAdapter = storeAdapter,
        )
        runBlocking { offeringsManager.getOfferings() }
        return AppActorCustomerManager(
            configuration = AppActorConfiguration(
                context = context,
                apiKey = "pk_test_123",
                appUserId = "user_android_123",
                environment = AppActorEnvironment.Production,
                options = options,
            ),
            backendClient = backendClient,
            cacheStore = AppActorCustomerCacheStore(
                AppActorETagManager(
                    diskStore = AppActorCacheDiskStore(
                        context,
                        File(context.cacheDir, "tests/customer-${UUID.randomUUID()}"),
                        dateProviderMillis = dateProviderMillis,
                    ),
                    responseVerificationEnabled = false,
                    dateProviderMillis = dateProviderMillis,
                )
            ),
            identityStore = identityStore,
            offeringsManager = offeringsManager,
            offlineProductCatalogStore = offlineProductCatalogStore,
            storeAdapter = storeAdapter,
            dateProviderMillis = dateProviderMillis,
        )
    }

    private fun mockIdentityStore(): AppActorIdentityStore = mockk<AppActorIdentityStore>().also { store ->
        var storedAppUserId: String? = "user_android_123"
        var storedLastRequestId: String? = null
        var storedFoldedAppUser: AppActorFoldedAppUser? = null

        every { store.currentAppUserId } answers { storedAppUserId }
        every { store.foldedAppUser } answers { storedFoldedAppUser }
        every { store.installId } returns "install_123"
        every { store.lastRequestId } answers { storedLastRequestId }
        every { store.ensureAppUserId() } answers {
            storedAppUserId ?: "user_android_123".also { storedAppUserId = it }
        }
        every { store.setAppUserId(any()) } answers { storedAppUserId = firstArg() }
        every { store.setFoldedAppUser(any()) } answers { storedFoldedAppUser = firstArg() }
        every { store.setLastRequestId(any()) } answers { storedLastRequestId = firstArg() }
        every { store.clearIdentity() } answers {
            storedAppUserId = null
            storedLastRequestId = null
            storedFoldedAppUser = null
        }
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

    private fun freshOfferingsResponse(dto: AppActorOfferingsEnvelopeDTO): AppActorBackendHttpResponse<AppActorOfferingsEnvelopeDTO> {
        return AppActorBackendHttpResponse(
            body = dto,
            statusCode = 200,
            requestId = dto.requestId,
            eTag = "\"etag_123\"",
            signatureVerified = true,
        )
    }

    private fun freshCustomerResponse(dto: AppActorCustomerEnvelopeDTO): AppActorBackendHttpResponse<AppActorCustomerEnvelopeDTO> {
        return AppActorBackendHttpResponse(
            body = dto,
            statusCode = 200,
            requestId = dto.requestId,
            eTag = "\"etag_customer\"",
            signatureVerified = true,
        )
    }
}
