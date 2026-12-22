package com.appactor.android.backend

import com.appactor.android.backend.client.buildAppActorUrl
import com.appactor.android.backend.client.AppActorBackendJson
import com.appactor.android.backend.dto.AppActorCustomerEnvelopeDTO
import com.appactor.android.backend.dto.AppActorEntitlementDTO
import com.appactor.android.backend.dto.AppActorGoogleReceiptRequestDTO
import com.appactor.android.backend.dto.AppActorOfferingDTO
import com.appactor.android.backend.dto.AppActorOfferingsPayloadDTO
import com.appactor.android.backend.dto.AppActorGoogleReceiptPostResult
import com.appactor.android.backend.dto.AppActorGoogleReceiptResponseDTO
import com.appactor.android.backend.dto.AppActorGoogleRestoreResponseDTO
import com.appactor.android.backend.dto.AppActorOfferingsEnvelopeDTO
import com.appactor.android.backend.mappers.toModel
import com.appactor.android.backend.mappers.toResult
import com.appactor.android.models.AppActorPackageType
import com.appactor.android.models.AppActorProductType
import com.appactor.android.models.AppActorStore
import com.appactor.android.models.AppActorSubscriptionStatus
import com.appactor.android.models.isSnapshotOlderThan
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppActorBackendContractTests {

    @Test
    fun `snapshot date takes priority over later request time only for the same user`() {
        val customer = AppActorBackendJson.instance.decodeFromString<AppActorCustomerEnvelopeDTO>(
            """{"appUserId":"a","customer":{},"snapshotDate":"2026-01-01T00:00:00Z","requestDate":"2026-01-03T00:00:00Z"}"""
        ).toModel()
        val newer = customer.copy(snapshotDate = java.time.Instant.parse("2026-01-02T00:00:00Z"))
        assertTrue(customer.isSnapshotOlderThan(newer))
        assertFalse(newer.isSnapshotOlderThan(customer))
        assertFalse(customer.isSnapshotOlderThan(newer.copy(appUserId = "b")))
    }

    @Test
    fun `explicit renewal flags override status in both directions`() {
        val dto = AppActorBackendJson.instance.decodeFromString<AppActorCustomerEnvelopeDTO>(
            """{"customer":{"entitlements":{
                "lifetime":{"isActive":true,"status":"active","willRenew":false},
                "monthly":{"status":"active","unsubscribeDetectedAt":"2026-01-01T00:00:00Z","willRenew":true}
            }}}"""
        )
        val entitlements = dto.toModel().entitlements
        assertFalse(entitlements.getValue("lifetime").willRenew)
        assertTrue(entitlements.getValue("monthly").willRenew)
    }

    @Test
    fun `promotional ownership and non renewing products retain their wire values`() {
        val entitlement = AppActorEntitlementDTO(ownershipType = "promotional").toModel("pro")
        assertEquals("promotional", entitlement.ownershipType.wireValue)
        val type = "non_renewing_subscription"
        assertEquals(type, AppActorProductType.fromWireValue(type).wireValue)
    }

    @Test
    fun `customer receipt and restore snapshots retain server dates`() {
        val json = AppActorBackendJson.instance
        val body = """{"customer":{},"requestDateMs":1710000000000,"status":"ok"}"""
        val expected = java.time.Instant.ofEpochMilli(1710000000000)
        val receipt = json.decodeFromString<AppActorGoogleReceiptResponseDTO>(body).toResult()
        val restore = json.decodeFromString<AppActorGoogleRestoreResponseDTO>(
            """{"customer":{},"requestDate":"$expected"}"""
        ).toResult()
        for (info in listOf(
            json.decodeFromString<AppActorCustomerEnvelopeDTO>(body).toModel(),
            (receipt as AppActorGoogleReceiptPostResult.Success).customerInfo,
            restore.customerInfo,
        )) {
            assertEquals(expected, info?.requestDate)
            assertEquals(expected, info?.snapshotDate)
        }
    }

    @Test
    fun `offerings fixture decodes and maps to public model`() {
        val dto = AppActorBackendJson.instance.decodeFromString<AppActorOfferingsEnvelopeDTO>(
            fixture("fixtures/backend/offerings_android_sample.json")
        )

        val offerings = dto.toModel()
        val current = offerings.current

        assertNotNull(current)
        assertEquals("off_main_android", current?.id)
        assertEquals("main", current?.lookupKey)
        assertEquals("Main", current?.displayName)
        assertEquals(2, current?.packages?.size)
        assertEquals("premium", offerings.productEntitlements["android:com.appactor.pro.monthly:monthly001"]?.first())

        val monthlyPackage = current?.monthly
        assertNotNull(monthlyPackage)
        assertEquals(AppActorPackageType.Monthly, monthlyPackage?.packageType)
        assertEquals("pro_monthly", monthlyPackage?.lookupKey)
        assertEquals(AppActorStore.PlayStore, monthlyPackage?.store)
        assertEquals(AppActorProductType.Subscription, monthlyPackage?.productType)
        assertEquals(monthlyPackage, current?.packageForLookupKey("pro_monthly"))

        val consumablePackage = current?.packages?.get(1)
        assertEquals(AppActorPackageType.Consumable, consumablePackage?.packageType)
        assertEquals("coin_pack_100", consumablePackage?.lookupKey)
        assertEquals(AppActorProductType.Consumable, consumablePackage?.productType)
        assertEquals(100, consumablePackage?.tokenAmount)
        assertEquals(consumablePackage, current?.packageForLookupKey("coin_pack_100"))
    }

    @Test
    fun `offerings package lookupKey decodes valid, padded, null, absent, and blank values safely`() {
        val rawJson = """
            {
              "data": {
                "currentOffering": {
                  "id": "off_lookup_cases",
                  "lookupKey": "main",
                  "displayName": "Main",
                  "isCurrent": true,
                  "metadata": {},
                  "packages": [
                    {
                      "id": "pkg_valid",
                      "packageType": "monthly",
                      "lookupKey": "pro_monthly",
                      "products": [
                        { "store": "play_store", "productId": "com.appactor.valid", "productType": "subscription", "basePlanId": "p1" }
                      ]
                    },
                    {
                      "id": "pkg_padded",
                      "packageType": "annual",
                      "lookupKey": "  pro_annual \n ",
                      "products": [
                        { "store": "play_store", "productId": "com.appactor.padded", "productType": "subscription", "basePlanId": "p2" }
                      ]
                    },
                    {
                      "id": "pkg_null",
                      "packageType": "weekly",
                      "lookupKey": null,
                      "products": [
                        { "store": "play_store", "productId": "com.appactor.null", "productType": "subscription", "basePlanId": "p3" }
                      ]
                    },
                    {
                      "id": "pkg_absent",
                      "packageType": "lifetime",
                      "products": [
                        { "store": "play_store", "productId": "com.appactor.absent", "productType": "non_consumable" }
                      ]
                    },
                    {
                      "id": "pkg_empty",
                      "packageType": "consumable",
                      "lookupKey": "",
                      "products": [
                        { "store": "play_store", "productId": "com.appactor.empty", "productType": "consumable" }
                      ]
                    },
                    {
                      "id": "pkg_blank",
                      "packageType": "custom",
                      "lookupKey": "   \t\n  ",
                      "products": [
                        { "store": "play_store", "productId": "com.appactor.blank", "productType": "consumable" }
                      ]
                    }
                  ]
                },
                "offerings": [],
                "productEntitlements": {}
              },
              "requestId": "req_lookup_cases"
            }
        """.trimIndent()

        val offerings = AppActorBackendJson.instance
            .decodeFromString<AppActorOfferingsEnvelopeDTO>(rawJson)
            .toModel()
        val packagesById = requireNotNull(offerings.current).packages.associateBy { it.id }

        assertEquals("pro_monthly", packagesById["pkg_valid"]?.lookupKey)
        assertEquals("monthly", packagesById["pkg_valid"]?.identifier)
        assertEquals("pro_annual", packagesById["pkg_padded"]?.lookupKey)
        assertNull(packagesById["pkg_null"]?.lookupKey)
        assertNull(packagesById["pkg_absent"]?.lookupKey)
        assertNull(packagesById["pkg_empty"]?.lookupKey)
        assertNull(packagesById["pkg_blank"]?.lookupKey)

        val offering = requireNotNull(offerings.current)
        assertEquals("pkg_valid", offering.packageForLookupKey("pro_monthly")?.id)
        assertEquals("pkg_padded", offering.packageForLookupKey("pro_annual")?.id)
        assertNull(offering.packageForLookupKey("pkg_null"))
        assertNull(offering.packageForLookupKey("weekly"))
        assertNull(offering.packageForLookupKey(""))
        assertNull(offering.packageForLookupKey("   "))
    }

    @Test
    fun `current offering is merged into all offerings map when backend omits it from array`() {
        val dto = AppActorOfferingsEnvelopeDTO(
            data = AppActorOfferingsPayloadDTO(
                currentOffering = AppActorOfferingDTO(
                    id = "off_current_only",
                    lookupKey = "main",
                    displayName = "Main",
                    isCurrent = true,
                ),
                offerings = emptyList(),
                productEntitlements = mapOf("android:sku:plan" to listOf("premium")),
            ),
            requestId = "req_merge",
        )

        val offerings = dto.toModel()

        assertEquals("off_current_only", offerings.current?.id)
        assertEquals("off_current_only", offerings.offering("off_current_only")?.id)
        assertEquals("off_current_only", offerings.offering("main")?.id)
    }

    @Test
    fun `google receipt request encodes price snapshot fields`() {
        val payload = AppActorBackendJson.instance.encodeToString(
            AppActorGoogleReceiptRequestDTO(
                appUserId = "user_android_123",
                packageName = "com.appactor.android",
                environment = "production",
                productId = "com.appactor.pro.monthly",
                productType = "subscription",
                purchaseToken = "token_123",
                purchaseTime = "1710000000000",
                purchaseState = "PURCHASED",
                priceAmountMicros = 4_990_000,
                currency = "USD",
                placement = "paywall_hero",
                sourceIntent = "purchase",
                idempotencyKey = "google:com.appactor.pro.monthly:monthly001:token_123",
            )
        )

        assertTrue(payload.contains("\"priceAmountMicros\":4990000"))
        assertTrue(payload.contains("\"currency\":\"USD\""))
        assertTrue(payload.contains("\"placement\":\"paywall_hero\""))
        assertTrue(payload.contains("\"sourceIntent\":\"purchase\""))
    }

    @Test
    fun `google receipt request omits null placement`() {
        val payload = AppActorBackendJson.instance.encodeToString(
            AppActorGoogleReceiptRequestDTO(
                appUserId = "user_android_123",
                packageName = "com.appactor.android",
                environment = "production",
                productId = "com.appactor.pro.monthly",
                productType = "subscription",
                purchaseToken = "token_123",
                purchaseTime = "1710000000000",
                purchaseState = "PURCHASED",
                sourceIntent = "sync",
                idempotencyKey = "google:com.appactor.pro.monthly:monthly001:token_123",
            )
        )

        assertFalse(payload.contains("\"placement\""))
    }

    @Test
    fun `identify fixture decodes and maps to customer info`() {
        val dto = AppActorBackendJson.instance.decodeFromString<AppActorCustomerEnvelopeDTO>(
            fixture("fixtures/backend/identify_android_sample.json")
        )

        val customerInfo = dto.toModel()

        assertEquals("user_android_123", customerInfo.appUserId)
        assertEquals("req_android_identify_001", customerInfo.requestId)
        assertTrue(customerInfo.hasActiveEntitlement("premium"))
        assertEquals(100, customerInfo.tokenBalance?.total)
        assertEquals(1, customerInfo.subscriptions.size)
        assertEquals(1, customerInfo.nonSubscriptions["com.appactor.coins.100"]?.size)
    }

    @Test
    fun `customer envelope supports legacy data payload shape`() {
        val dto = AppActorBackendJson.instance.decodeFromString<AppActorCustomerEnvelopeDTO>(
            """
            {
              "requestDate": "2026-03-14T12:00:00.000Z",
              "requestId": "req_customer_data_shape",
              "appUserId": "user_android_123",
              "data": {
                "entitlements": {
                  "premium": {
                    "isActive": true,
                    "productId": "com.appactor.pro.monthly",
                    "store": "play_store"
                  }
                },
                "subscriptions": {},
                "nonSubscriptions": {}
              }
            }
            """.trimIndent()
        )

        val customer = dto.toModel()
        assertEquals(java.time.Instant.parse("2026-03-14T12:00:00Z"), customer.requestDate)
        assertEquals(customer.requestDate, customer.snapshotDate)
        assertEquals("req_customer_data_shape", dto.requestId)
        assertTrue(dto.customer.entitlements["premium"]?.isActive == true)
    }

    @Test
    fun `customer with a null product id still decodes`() {
        // The backend sends null once a product row is gone, e.g. after its app was deleted.
        val payload = fixture("fixtures/backend/customer_null_product_id.json")

        // The customer envelope goes through its own serializer (a tree decoder)...
        val envelope = AppActorBackendJson.instance.decodeFromString<AppActorCustomerEnvelopeDTO>(payload)
        assertNull(envelope.customer.subscriptions["premium"]?.productId)
        assertNull(envelope.customer.nonSubscriptions["coins"]?.single()?.productId)

        // ...while a receipt response embeds the customer through the generated (streaming) one.
        val customer = AppActorBackendJson.instance.parseToJsonElement(payload).jsonObject.getValue("customer")
        val receipt = AppActorBackendJson.instance.decodeFromString<AppActorGoogleReceiptResponseDTO>(
            """{ "status": "ok", "requestId": "req_null_product", "customer": $customer }"""
        )
        assertNull(receipt.customer?.subscriptions?.get("premium")?.productId)
        assertNull(receipt.customer?.nonSubscriptions?.get("coins")?.single()?.productId)
    }

    @Test
    fun `receipt fixtures classify correctly`() {
        val ok = AppActorBackendJson.instance.decodeFromString<AppActorGoogleReceiptResponseDTO>(
            fixture("fixtures/backend/google_receipt_ok.json")
        ).toResult()
        val retryable = AppActorBackendJson.instance.decodeFromString<AppActorGoogleReceiptResponseDTO>(
            fixture("fixtures/backend/google_receipt_retryable.json")
        ).toResult()
        val permanent = AppActorBackendJson.instance.decodeFromString<AppActorGoogleReceiptResponseDTO>(
            fixture("fixtures/backend/google_receipt_permanent.json")
        ).toResult()

        assertTrue(ok is AppActorGoogleReceiptPostResult.Success)
        assertTrue(retryable is AppActorGoogleReceiptPostResult.RetryableError)
        assertTrue(permanent is AppActorGoogleReceiptPostResult.PermanentError)

        val okResult = ok as AppActorGoogleReceiptPostResult.Success
        assertTrue(okResult.acknowledgePurchase)
        assertFalse(okResult.consumePurchase)
        assertTrue(okResult.customerInfo?.hasActiveEntitlement("premium") == true)
    }

    @Test
    fun `customer mapping preserves product entitlements when caller supplies them`() {
        val productEntitlements = mapOf(
            "android:com.appactor.pro.monthly:monthly001" to listOf("premium")
        )

        val dto = AppActorBackendJson.instance.decodeFromString<AppActorCustomerEnvelopeDTO>(
            fixture("fixtures/backend/identify_android_sample.json")
        )

        val customerInfo = dto.toModel(productEntitlements = productEntitlements)

        assertEquals(productEntitlements, customerInfo.productEntitlements)
    }

    @Test
    fun `receipt result preserves product entitlements when caller supplies them`() {
        val productEntitlements = mapOf(
            "android:com.appactor.pro.monthly:monthly001" to listOf("premium")
        )

        val result = AppActorBackendJson.instance.decodeFromString<AppActorGoogleReceiptResponseDTO>(
            fixture("fixtures/backend/google_receipt_ok.json")
        ).toResult(productEntitlements = productEntitlements)

        val success = result as AppActorGoogleReceiptPostResult.Success
        assertEquals(productEntitlements, success.customerInfo?.productEntitlements)
    }

    @Test
    fun `restore fixture decodes and maps to restore result`() {
        val dto = AppActorBackendJson.instance.decodeFromString<AppActorGoogleRestoreResponseDTO>(
            fixture("fixtures/backend/google_restore_sample.json")
        )

        val result = dto.toResult()

        assertEquals("req_google_restore_001", result.requestId)
        assertEquals(2, result.restoredCount)
        assertFalse(result.transferred)
        assertTrue(result.customerInfo.hasActiveEntitlement("premium"))
    }

    @Test
    fun `entitlement willRenew derives from entitled status and absent unsubscribe signal`() {
        val active = AppActorEntitlementDTO(
            isActive = true,
            status = "active",
            productId = "com.appactor.pro.monthly",
            unsubscribeDetectedAt = null,
        ).toModel("premium")
        assertTrue(active.willRenew)

        val cancelledButActive = AppActorEntitlementDTO(
            isActive = true,
            status = "active",
            productId = "com.appactor.pro.monthly",
            unsubscribeDetectedAt = "2026-03-14T12:00:00.000Z",
        ).toModel("premium")
        assertFalse(cancelledButActive.willRenew)

        // The backend's grace status is "grace".
        val inGracePeriod = AppActorEntitlementDTO(
            isActive = true,
            status = "grace",
            productId = "com.appactor.pro.monthly",
            unsubscribeDetectedAt = null,
        ).toModel("premium")
        assertEquals(AppActorSubscriptionStatus.GracePeriod, inGracePeriod.subscriptionStatus)
        assertTrue(inGracePeriod.willRenew)

        val cancelledInGracePeriod = AppActorEntitlementDTO(
            isActive = true,
            status = "grace",
            productId = "com.appactor.pro.monthly",
            unsubscribeDetectedAt = "2026-03-14T12:00:00.000Z",
        ).toModel("premium")
        assertFalse(cancelledInGracePeriod.willRenew)
    }

    @Test
    fun `customer url builder encodes app user ids as path segments`() {
        val encodedUrl = buildAppActorUrl(
            baseUrl = "https://api.appactor.com",
            "v1",
            "customers",
            "user/with spaces?and#symbols",
        )

        assertEquals(
            "https://api.appactor.com/v1/customers/user%2Fwith%20spaces%3Fand%23symbols",
            encodedUrl
        )
    }

    private fun fixture(path: String): String {
        return requireNotNull(javaClass.classLoader?.getResource(path)) {
            "Missing fixture: $path"
        }.readText()
    }
}
