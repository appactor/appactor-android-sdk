package com.appactor.plugin.requests

import com.appactor.android.api.AppActor
import com.appactor.android.models.AppActorCustomerInfo
import com.appactor.android.models.AppActorError
import com.appactor.android.models.AppActorWebPurchaseRedemption
import com.appactor.android.models.AppActorWebPurchaseRedemptionResult
import com.appactor.plugin.encoding.CustomerInfoSurrogate
import com.appactor.plugin.infrastructure.PluginCoder
import com.appactor.plugin.infrastructure.PluginError
import com.appactor.plugin.infrastructure.PluginRequestRouter
import com.appactor.plugin.infrastructure.PluginResult
import io.mockk.coEvery
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class PluginWebRedemptionTests {

    @Before
    fun setUp() {
        PluginRequestRouter.registerDefaults()
    }

    @Test
    fun `customer surrogate encodes duplicate_subscription_stores and management_url`() {
        val info = AppActorCustomerInfo(
            managementUrl = "https://billing.stripe.com/portal",
            duplicateSubscriptionStores = listOf("play_store", "stripe"),
        )
        val json = PluginCoder.json.encodeToString(CustomerInfoSurrogate.serializer(), CustomerInfoSurrogate(info))
        val obj = PluginCoder.json.parseToJsonElement(json).jsonObject
        assertEquals("https://billing.stripe.com/portal", obj["management_url"]?.jsonPrimitive?.content)
        val stores = obj["duplicate_subscription_stores"]?.jsonArray?.map { it.jsonPrimitive.content }
        assertEquals(listOf("play_store", "stripe"), stores)
    }

    @Test
    fun `redeem_web_purchase is registered and validates inputs`() = runTest {
        assertTrue(PluginRequestRouter.availableMethods.contains("redeem_web_purchase"))

        val missing = PluginRequestRouter.route("redeem_web_purchase", "{}")
        assertTrue(missing is PluginResult.Error)
        assertEquals(PluginError.DECODING_FAILED, (missing as PluginResult.Error).error.code)

        val invalid = PluginRequestRouter.route("redeem_web_purchase", """{"url":"https://shop.example/open"}""")
        assertTrue(invalid is PluginResult.Success)
        val obj = PluginCoder.json.parseToJsonElement((invalid as PluginResult.Success).payload).jsonObject
        assertEquals("invalid_token", obj["result"]?.jsonPrimitive?.content)
    }

    @Test
    fun `redeem_web_purchase encodes Expired as expired`() = runTest {
        mockkObject(AppActor)
        try {
            coEvery { AppActor.redeemWebPurchase(any<AppActorWebPurchaseRedemption>()) } returns AppActorWebPurchaseRedemptionResult.Expired

            val expired = PluginRequestRouter.route(
                "redeem_web_purchase",
                """{"token":"${"t".repeat(43)}"}""",
            )
            assertTrue(expired is PluginResult.Success)
            val obj = PluginCoder.json.parseToJsonElement((expired as PluginResult.Success).payload).jsonObject
            assertEquals("expired", obj["result"]?.jsonPrimitive?.content)
        } finally {
            unmockkObject(AppActor)
        }
    }

    @Test
    fun `redeem_web_purchase maps server 422 and 403 errors to SDK_SERVER 2007`() = runTest {
        mockkObject(AppActor)
        try {
            coEvery { AppActor.redeemWebPurchase(any<AppActorWebPurchaseRedemption>()) } returnsMany listOf(
                AppActorWebPurchaseRedemptionResult.Error(
                    AppActorError.Server(description = "HTTP 422 (stripe_purchase_not_found): Not found", statusCode = 422)
                ),
                AppActorWebPurchaseRedemptionResult.Error(
                    AppActorError.Server(description = "HTTP 403 (stripe_permission_denied): Denied", statusCode = 403)
                ),
            )

            val res422 = PluginRequestRouter.route(
                "redeem_web_purchase",
                """{"token":"${"t".repeat(43)}"}""",
            )
            assertTrue(res422 is PluginResult.Success)
            val err422 = PluginCoder.json.parseToJsonElement((res422 as PluginResult.Success).payload)
                .jsonObject["error"]!!.jsonObject
            assertEquals("2007", err422["code"]?.jsonPrimitive?.content)
            assertTrue(err422["detail"]?.jsonPrimitive?.content?.contains("httpStatus=422") == true)

            val res403 = PluginRequestRouter.route(
                "redeem_web_purchase",
                """{"token":"${"t".repeat(43)}"}""",
            )
            assertTrue(res403 is PluginResult.Success)
            val err403 = PluginCoder.json.parseToJsonElement((res403 as PluginResult.Success).payload)
                .jsonObject["error"]!!.jsonObject
            assertEquals("2007", err403["code"]?.jsonPrimitive?.content)
            assertTrue(err403["detail"]?.jsonPrimitive?.content?.contains("httpStatus=403") == true)
        } finally {
            unmockkObject(AppActor)
        }
    }
}
