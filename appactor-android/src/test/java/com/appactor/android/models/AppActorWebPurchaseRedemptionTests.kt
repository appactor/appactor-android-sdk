package com.appactor.android.models

import com.appactor.android.backend.client.AppActorBackendException
import com.appactor.android.backend.client.AppActorHttpBackendClient
import com.appactor.android.backend.dto.AppActorCustomerDTO
import com.appactor.android.backend.dto.AppActorStripeRedemptionRequestDTO
import com.appactor.android.backend.dto.AppActorStripeRedemptionResponseDTO
import com.appactor.android.backend.mappers.toModel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import androidx.test.core.app.ApplicationProvider

@RunWith(RobolectricTestRunner::class)
class AppActorWebPurchaseRedemptionTests {

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `parse prefers fragment token over query and supports fallbacks`() {
        val fragToken = "A".repeat(43)
        val queryToken = "B".repeat(43)
        val parsed = AppActorWebPurchaseRedemption.parse("https://shop.example/open?token=$queryToken#a=1&token=$fragToken")
        assertEquals(fragToken, parsed?.token)

        val custom = AppActorWebPurchaseRedemption.parse("myapp://redeem#token=$fragToken")
        assertEquals(fragToken, custom?.token)

        val queryFallback = AppActorWebPurchaseRedemption.parse("https://shop.example/open?redemption_token=$queryToken")
        assertEquals(queryToken, queryFallback?.token)

        val directQuery = AppActorWebPurchaseRedemption.parse("https://shop.example/open?token=$queryToken")
        assertEquals(queryToken, directQuery?.token)
    }

    @Test
    fun `parse and fromToken reject empty or unsafe tokens`() {
        assertNull(AppActorWebPurchaseRedemption.fromToken(""))
        assertNull(AppActorWebPurchaseRedemption.fromToken("   "))
        assertNull(AppActorWebPurchaseRedemption.fromToken("bad token!"))
        assertNull(AppActorWebPurchaseRedemption.fromToken("a".repeat(257)))
        assertNull(AppActorWebPurchaseRedemption.parse("https://shop.example/open#token="))
        assertNull(AppActorWebPurchaseRedemption.parse("https://shop.example/open"))
        assertNull(AppActorWebPurchaseRedemption.parse("https://shop.example/open#token=abc+def"))
    }

    @Test
    fun `customer DTO maps duplicateSubscriptionStores, managementUrl, and stripe store`() {
        val dto = json.decodeFromString(
            AppActorCustomerDTO.serializer(),
            """
            {
              "entitlements": {
                "pro": { "isActive": true, "store": "stripe", "productId": "price_123" }
              },
              "subscriptions": {},
              "managementUrl": "https://billing.stripe.com/session/abc",
              "duplicateSubscriptionStores": ["play_store", "stripe"]
            }
            """.trimIndent(),
        )
        val info = dto.toModel(appUserId = "buyer")
        assertEquals("https://billing.stripe.com/session/abc", info.managementUrl)
        assertEquals(listOf("play_store", "stripe"), info.duplicateSubscriptionStores)
        assertEquals(AppActorStore.Stripe, info.entitlements["pro"]?.store)

        val emptyDto = json.decodeFromString(AppActorCustomerDTO.serializer(), "{}")
        assertNull(emptyDto.toModel().duplicateSubscriptionStores)
        assertNull(AppActorCustomerInfo.empty.duplicateSubscriptionStores)
    }

    @Test
    fun `redemption response DTO maps UserInfo shape`() {
        val decoded = json.decodeFromString(
            AppActorStripeRedemptionResponseDTO.serializer(),
            """
            {
              "customerInfo": {
                "appUserId": "buyer",
                "entitlements": {
                  "pro": { "isActive": true, "store": "stripe", "productId": "pro_monthly" }
                },
                "subscriptions": {
                  "stripe:sub_123": { "productId": "pro_monthly", "store": "stripe", "status": "active" }
                },
                "nonSubscriptions": {},
                "firstSeenAt": "2026-12-19T00:00:00Z",
                "lastSeenAt": "2026-12-20T00:00:00Z"
              },
              "syncedTransactions": 1,
              "ownershipTransferred": true,
              "requestId": "req_redeem"
            }
            """.trimIndent(),
        )
        val info = decoded.customerInfo.toCustomerInfo("fallback", decoded.requestId)
        assertEquals("buyer", info.appUserId)
        assertEquals("req_redeem", info.requestId)
        assertEquals(true, info.subscriptions["stripe:sub_123"]?.isActive)
        assertEquals(AppActorStore.Stripe, info.subscriptions["stripe:sub_123"]?.store)
        assertNotNull(info.firstSeen)
        assertNotNull(info.lastSeen)
    }

    @Test
    fun `postStripeRedemption sends nonce, handles 200, 404, 409 already_owned, and never retries 500`() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            val config = AppActorConfiguration(
                context = ApplicationProvider.getApplicationContext(),
                apiKey = "pk_test_123",
                baseUrl = server.url("/").toString().removeSuffix("/"),
                options = AppActorConfiguration.Options(
                    verifyResponseSignatures = false,
                    requireResponseSignatures = false,
                ),
            )
            val client = AppActorHttpBackendClient(config)
            val request = AppActorStripeRedemptionRequestDTO(appUserId = "buyer", token = "a".repeat(43))

            // 200
            server.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    """{"customerInfo":{"appUserId":"buyer"},"syncedTransactions":1,"ownershipTransferred":true,"requestId":"r1"}"""
                )
            )
            val ok = client.postStripeRedemption(request)
            assertEquals("buyer", ok.body?.customerInfo?.appUserId)
            val recorded = server.takeRequest()
            assertEquals("/v1/payment/redemptions/stripe", recorded.path)
            assertNotNull(recorded.getHeader("X-AppActor-Nonce"))

            // 404
            server.enqueue(MockResponse().setResponseCode(404).setBody("""{"error":{"code":"NOT_FOUND"},"requestId":"r2"}"""))
            val notFound = runCatching { client.postStripeRedemption(request) }.exceptionOrNull() as? AppActorBackendException.Http
            assertEquals(404, notFound?.statusCode)
            server.takeRequest()

            // 409 already_owned
            server.enqueue(MockResponse().setResponseCode(409).setBody("""{"error":{"code":"already_owned","message":"Owned"},"requestId":"r3"}"""))
            val conflict = runCatching { client.postStripeRedemption(request) }.exceptionOrNull() as? AppActorBackendException.Http
            assertEquals(409, conflict?.statusCode)
            assertEquals("already_owned", conflict?.error?.code)
            server.takeRequest()

            // 500 -> single attempt only!
            val beforeCount = server.requestCount
            server.enqueue(MockResponse().setResponseCode(500).setBody("""{"error":{"code":"INTERNAL_ERROR"},"requestId":"r4"}"""))
            val err = runCatching { client.postStripeRedemption(request) }.exceptionOrNull() as? AppActorBackendException.Http
            assertEquals(500, err?.statusCode)
            assertTrue(server.requestCount == beforeCount + 1)
        } finally {
            server.shutdown()
        }
    }
}
