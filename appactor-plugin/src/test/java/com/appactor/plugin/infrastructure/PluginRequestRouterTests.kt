package com.appactor.plugin.infrastructure

import android.app.Activity
import android.content.Context
import com.appactor.android.api.AppActor
import com.appactor.android.models.AppActorEntitlementInfo
import com.appactor.android.models.AppActorError
import com.appactor.android.models.AppActorAttributeValue
import com.appactor.android.models.AppActorConfigValueType
import com.appactor.android.models.AppActorCustomerInfo
import com.appactor.android.models.AppActorExperiment
import com.appactor.android.models.AppActorExperimentAssignment
import com.appactor.android.models.AppActorIntegrationConsentDecision
import com.appactor.android.models.AppActorIntegrationConsentPurpose
import com.appactor.android.models.AppActorIntegrationEnvironment
import com.appactor.android.models.AppActorIntegrationIdentifier
import com.appactor.android.models.AppActorLogLevel
import com.appactor.android.models.AppActorOffering
import com.appactor.android.models.AppActorOfferings
import com.appactor.android.models.AppActorOptions
import com.appactor.android.models.AppActorOwnershipType
import com.appactor.android.models.AppActorPackage
import com.appactor.android.models.AppActorPackageType
import com.appactor.android.models.AppActorPlatformInfo
import com.appactor.android.models.AppActorPricingPhase
import com.appactor.android.models.AppActorProductType
import com.appactor.android.models.AppActorPurchaseResult
import com.appactor.android.models.AppActorRecurrenceMode
import com.appactor.android.models.AppActorStore
import com.appactor.plugin.AppActorPlugin
import com.appactor.plugin.encoding.CustomerInfoSurrogate
import com.appactor.plugin.encoding.OfferingsSurrogate
import com.appactor.plugin.encoding.PackageSurrogate
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.mockk
import io.mockk.unmockkObject
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.Instant
import java.util.Date

class PluginRequestRouterTests {
    @Test
    fun `surrogates preserve promotional ownership and non renewing product type`() {
        val grant = AppActorEntitlementInfo("pro", true, ownershipType = AppActorOwnershipType.fromWireValue("promotional"))
        val customer = CustomerInfoSurrogate(AppActorCustomerInfo(entitlements = mapOf("pro" to grant)))
        val product = AppActorPackage(
            id = "pass", store = AppActorStore.PlayStore, productId = "pass",
            productType = AppActorProductType.fromWireValue("non_renewing_subscription"),
        )
        assertEquals("promotional", customer.entitlements.getValue("pro").ownershipType)
        assertEquals("non_renewing_subscription", PackageSurrogate(product).productType)
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun `callback completes once for cancellation and unexpected throwable`() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        try {
            for (failure in listOf(kotlinx.coroutines.CancellationException("cancelled"), AssertionError("broken"))) {
                val factory = object : PluginRequestFactory {
                    override val method = "test_failure"
                    override fun create(json: String) = object : PluginRequest {
                        override suspend fun execute(): PluginResult = throw failure
                    }
                }
                AppActorPlugin.register(listOf(factory))
                val replies = mutableListOf<String>()
                AppActorPlugin.execute(factory.method, "{}") { replies.add(it) }
                val error = PluginCoder.json.parseToJsonElement(replies.single()).jsonObject.getValue("error")
                assertEquals("2099", error.jsonObject.getValue("code").jsonPrimitive.content)
            }
        } finally {
            AppActorPlugin.remove(listOf("test_failure"))
            Dispatchers.resetMain()
        }
    }


    @Test
    fun `verbose wire level is distinct from debug`() {
        assertEquals(AppActorLogLevel.Verbose, PluginCoder.parseLogLevel("verbose"))
    }

    @Test
    fun `customer dates remain ISO strings on the wire`() {
        val instant = Instant.parse("2026-03-14T12:00:00.123Z")
        val model = AppActorCustomerInfo(snapshotDate = instant, firstSeen = Instant.EPOCH)
        val json = PluginCoder.json.encodeToString(CustomerInfoSurrogate.serializer(), CustomerInfoSurrogate(model))
        val payload = PluginCoder.json.parseToJsonElement(json).jsonObject
        assertEquals(instant.toString(), payload.getValue("snapshot_date").jsonPrimitive.content)
        assertEquals("1970-01-01T00:00:00.000Z", payload.getValue("first_seen").jsonPrimitive.content)
        assertEquals(JsonNull, payload["last_seen"])
    }

    @Test
    fun `logout still returns a boolean acknowledgement`() = runBlocking {
        mockkObject(AppActor)
        try {
            coEvery { AppActor.logOut() } returns Unit
            val result = PluginRequestRouter.route("log_out", "{}")
            assertTrue(result is PluginResult.Success)
            assertEquals("""{"success":{"value":true}}""", (result as PluginResult.Success).jsonString)
            coVerify(exactly = 1) { AppActor.logOut() }
        } finally {
            unmockkObject(AppActor)
        }
    }

    @Before
    fun setUp() {
        PluginRequestRouter.registerDefaults()
        val context = mockk<Context>(relaxed = true)
        every { context.applicationContext } returns context
        AppActorPlugin.setContext(context)
    }

    @Test
    fun `register defaults includes quiet sync and drain methods`() {
        val methods = PluginRequestRouter.availableMethods

        assertTrue(methods.contains("quiet_sync_purchases"))
        assertTrue(methods.contains("drain_receipt_queue_and_refresh_customer"))
        assertTrue(methods.contains("set_attributes"))
        assertTrue(methods.contains("set_email"))
        assertTrue(methods.contains("set_display_name"))
        assertTrue(methods.contains("set_phone_number"))
        assertFalse(methods.contains("enable_install_referrer"))
        assertFalse(methods.contains("set_push_token"))
        assertFalse(methods.contains("set_ad_consent"))
        assertFalse(methods.contains("collect_iab_tcf_consent"))
        assertFalse(methods.contains("collect_attribution_from_url"))
        assertTrue(methods.contains("collect_device_identifiers"))
        assertTrue(methods.contains("set_integration_identifier"))
        assertTrue(methods.contains("set_integration_identifiers"))
        assertTrue(methods.contains("clear_integration_identifier"))
        assertTrue(methods.contains("set_integration_consent"))
        assertFalse(methods.contains("update_attribution"))
        assertFalse(methods.contains("set_media_source"))
        assertFalse(methods.contains("set_campaign"))
        assertFalse(methods.contains("set_ad_group"))
        assertFalse(methods.contains("set_ad"))
        assertFalse(methods.contains("set_keyword"))
        assertFalse(methods.contains("set_creative"))
        assertTrue(methods.contains("get_experiment_assignment"))
        assertTrue(methods.contains("track_experiment_exposure"))
        assertFalse(methods.contains("get_cached_experiment_assignment"))
        assertFalse(methods.contains("refresh_experiments"))
        assertFalse(methods.contains("log_experiment_exposure"))
    }

    @Test
    fun `get experiment assignment includes the exposure token`() = runBlocking {
        mockkObject(AppActor)
        try {
            coEvery { AppActor.getExperimentAssignment("headline") } returns AppActorExperimentAssignment(
                experimentId = "exp", experimentKey = "headline", variantId = "v", variantKey = "a",
                payload = AppActorExperiment("headline", null).payload, valueType = AppActorConfigValueType.Json,
                assignedAt = "now", exposureToken = "proof",
            )
            val result = PluginRequestRouter.route("get_experiment_assignment", """{"experiment_key":"headline"}""")
            val payload = PluginCoder.json.parseToJsonElement(result.jsonString).jsonObject.getValue("success").jsonObject
            assertEquals("proof", payload.getValue("exposure_token").jsonPrimitive.content)
        } finally {
            unmockkObject(AppActor)
        }
    }

    @Test
    fun `track experiment exposure returns the reported flag and propagates cancellation`() = runBlocking {
        mockkObject(AppActor)
        try {
            val params = """{"experiment_key":"headline"}"""
            coEvery { AppActor.trackExposure("headline") } returnsMany listOf(true, false) andThenThrows
                kotlinx.coroutines.CancellationException("cancelled")
            for (reported in listOf(true, false)) {
                val result = PluginRequestRouter.route("track_experiment_exposure", params)
                assertEquals("""{"success":{"reported":$reported}}""", result.jsonString)
            }
            val failure = runCatching { PluginRequestRouter.route("track_experiment_exposure", params) }.exceptionOrNull()
            assertTrue(failure is kotlinx.coroutines.CancellationException)
        } finally {
            unmockkObject(AppActor)
        }
    }

    @Test
    fun `quiet sync and drain aliases resolve to registered handlers`() = runBlocking {
        val quietResult = PluginRequestRouter.route("quiet_sync_purchases", "{}")
        val drainResult = PluginRequestRouter.route("drain_receipt_queue_and_refresh_customer", "{}")

        assertEquals(PluginError.SDK_NOT_CONFIGURED, (quietResult as PluginResult.Error).error.code)
        assertEquals(PluginError.SDK_NOT_CONFIGURED, (drainResult as PluginResult.Error).error.code)
    }

    @Test
    fun `sync purchases wire method uses quiet native sync`() = runBlocking {
        mockkObject(AppActor)
        try {
            coEvery { AppActor.syncPurchases() } returns AppActorCustomerInfo(appUserId = "user-sync")
            coEvery { AppActor.drainReceiptQueueAndRefreshCustomer() } returns AppActorCustomerInfo(appUserId = "user-drain")

            val result = PluginRequestRouter.route("sync_purchases", "{}")

            val payload = PluginCoder.json.decodeFromString(
                CustomerInfoSurrogate.serializer(),
                (result as PluginResult.Success).payload,
            )
            assertEquals("user-sync", payload.appUserId)
            coVerify(exactly = 1) { AppActor.syncPurchases() }
            coVerify(exactly = 0) { AppActor.drainReceiptQueueAndRefreshCustomer() }
        } finally {
            unmockkObject(AppActor)
        }
    }

    @Test
    fun `get offerings returns 2008 when native sdk surfaces store products missing`() = runBlocking {
        mockkObject(AppActor)
        try {
            coEvery { AppActor.offerings(any()) } throws AppActorError.StoreProductsMissing(
                "Failed to resolve Play product details for productId=com.appactor.pro.monthly"
            )

            val result = PluginRequestRouter.route("get_offerings", "{}")

            assertEquals(PluginError.SDK_STORE_PRODUCTS_MISSING, (result as PluginResult.Error).error.code)
        } finally {
            unmockkObject(AppActor)
        }
    }

    @Test
    fun `configure accepts canonical nested platform info contract`() = runBlocking {
        mockkObject(AppActor)
        try {
            coEvery { AppActor.configure(any(), any(), any(), any()) } returns Unit

            val result = PluginRequestRouter.route(
                "configure",
                """
                {
                  "api_key": "pk_test_123",
                  "platform_flavor": "legacy",
                  "platform_version": "0.9.0",
                  "options": {
                    "log_level": "debug",
                    "platform_info": {
                      "flavor": "flutter",
                      "version": "1.2.3"
                    }
                  }
                }
                """.trimIndent(),
            )

            assertTrue(result is PluginResult.Success)
            coVerify(exactly = 1) {
                AppActor.configure(
                    any(),
                    "pk_test_123",
                    null,
                    withArg<AppActorOptions> { options ->
                        assertEquals(AppActorLogLevel.Debug, options.logLevel)
                        assertEquals(AppActorPlatformInfo("flutter", "1.2.3"), options.platformInfo)
                    },
                )
            }
        } finally {
            unmockkObject(AppActor)
        }
    }

    @Test
    fun `configure leaves platform info null when omitted`() = runBlocking {
        mockkObject(AppActor)
        try {
            coEvery { AppActor.configure(any(), any(), any(), any()) } returns Unit

            val result = PluginRequestRouter.route(
                "configure",
                """{"api_key":"pk_test_123"}""",
            )

            assertTrue(result is PluginResult.Success)
            coVerify(exactly = 1) {
                AppActor.configure(
                    any(),
                    "pk_test_123",
                    null,
                    withArg<AppActorOptions> { options ->
                        assertEquals(null, options.platformInfo)
                    },
                )
            }
        } finally {
            unmockkObject(AppActor)
        }
    }

    @Test
    fun `configure keeps legacy top level platform aliases during migration`() = runBlocking {
        mockkObject(AppActor)
        try {
            coEvery { AppActor.configure(any(), any(), any(), any()) } returns Unit

            val result = PluginRequestRouter.route(
                "configure",
                """
                {
                  "api_key": "pk_test_123",
                  "platform_info": {
                    "flavor": "flutter",
                    "version": "1.2.3"
                  }
                }
                """.trimIndent(),
            )

            assertTrue(result is PluginResult.Success)
            coVerify(exactly = 1) {
                AppActor.configure(
                    any(),
                    "pk_test_123",
                    null,
                    withArg<AppActorOptions> { options ->
                        assertEquals(AppActorPlatformInfo("flutter", "1.2.3"), options.platformInfo)
                    },
                )
            }
        } finally {
            unmockkObject(AppActor)
        }
    }

    @Test
    fun `configure keeps flutter fallback when only version is provided`() = runBlocking {
        mockkObject(AppActor)
        try {
            coEvery { AppActor.configure(any(), any(), any(), any()) } returns Unit

            val result = PluginRequestRouter.route(
                "configure",
                """{"api_key":"pk_test_123","platform_version":"1.2.3"}""",
            )

            assertTrue(result is PluginResult.Success)
            coVerify(exactly = 1) {
                AppActor.configure(
                    any(),
                    "pk_test_123",
                    null,
                    withArg<AppActorOptions> { options ->
                        assertEquals(AppActorPlatformInfo("flutter", "1.2.3"), options.platformInfo)
                    },
                )
            }
        } finally {
            unmockkObject(AppActor)
        }
    }

    @Test
    fun `plugin errors preserve structured server diagnostics`() = runBlocking {
        mockkObject(AppActor)
        try {
            coEvery { AppActor.offerings(any()) } throws AppActorError.Server(
                description = "Too many requests",
                statusCode = 429,
                scope = "app",
                retryAfterSeconds = 12.5,
            )

            val result = PluginRequestRouter.route("get_offerings", "{}")

            result as PluginResult.Error
            assertEquals(PluginError.SDK_SERVER, result.error.code)
            assertEquals(null, result.error.requestId)
            assertEquals("app", result.error.scope)
            assertEquals(12.5, result.error.retryAfterSeconds ?: -1.0, 0.0)
        } finally {
            unmockkObject(AppActor)
        }
    }

    @Test
    fun `plugin errors preserve request id for customer not found`() = runBlocking {
        mockkObject(AppActor)
        try {
            coEvery { AppActor.offerings(any()) } throws AppActorError.CustomerNotFound(
                appUserId = "user_123",
                requestId = "req_404",
            )

            val result = PluginRequestRouter.route("get_offerings", "{}")

            result as PluginResult.Error
            assertEquals(PluginError.SDK_CUSTOMER_NOT_FOUND, result.error.code)
            assertEquals("req_404", result.error.requestId)
        } finally {
            unmockkObject(AppActor)
        }
    }

    @Test
    fun `get offerings accepts force refresh flag`() = runBlocking {
        mockkObject(AppActor)
        try {
            coEvery { AppActor.offerings(any()) } returns AppActorOfferings()

            val result = PluginRequestRouter.route(
                "get_offerings",
                """{"force_refresh":true}""",
            )

            assertTrue(result is PluginResult.Success)
            coVerify(exactly = 1) {
                AppActor.offerings(forceRefresh = true)
            }
        } finally {
            unmockkObject(AppActor)
        }
    }

    @Test
    fun `get offerings and get cached offerings serialize package lookup_key with null handling`() = runBlocking {
        val keyedPackage = AppActorPackage(
            id = "pkg_monthly",
            packageType = AppActorPackageType.Monthly,
            store = AppActorStore.PlayStore,
            productId = "com.appactor.pro.monthly",
            productType = AppActorProductType.Subscription,
            basePlanId = "monthly001",
            offeringId = "off_main",
            lookupKey = "pro_monthly",
        )
        val keylessPackage = AppActorPackage(
            id = "pkg_annual",
            packageType = AppActorPackageType.Annual,
            store = AppActorStore.PlayStore,
            productId = "com.appactor.pro.annual",
            productType = AppActorProductType.Subscription,
            basePlanId = "annual001",
            offeringId = "off_main",
            lookupKey = null,
        )
        val blankKeyPackage = AppActorPackage(
            id = "pkg_lifetime",
            packageType = AppActorPackageType.Lifetime,
            store = AppActorStore.PlayStore,
            productId = "com.appactor.pro.lifetime",
            productType = AppActorProductType.NonConsumable,
            offeringId = "off_main",
            lookupKey = "   ",
        )
        val offering = AppActorOffering(
            id = "off_main",
            displayName = "Main",
            isCurrent = true,
            lookupKey = "main",
            packages = listOf(keyedPackage, keylessPackage, blankKeyPackage),
        )
        val offerings = AppActorOfferings(
            current = offering,
            all = mapOf("off_main" to offering),
        )

        mockkObject(AppActor)
        try {
            coEvery { AppActor.offerings(any()) } returns offerings
            every { AppActor.cachedOfferings } returns offerings

            for (method in listOf("get_offerings", "get_cached_offerings")) {
                val result = PluginRequestRouter.route(method, "{}") as PluginResult.Success
                val root = PluginCoder.json.parseToJsonElement(result.payload).jsonObject
                val packages = root.getValue("current").jsonObject.getValue("packages").jsonArray

                assertEquals(3, packages.size)
                val firstPkg = packages[0].jsonObject
                val secondPkg = packages[1].jsonObject
                val thirdPkg = packages[2].jsonObject

                assertEquals("pro_monthly", firstPkg.getValue("lookup_key").jsonPrimitive.content)
                assertFalse("Bridge wire format must use snake_case lookup_key", firstPkg.containsKey("lookupKey"))
                assertTrue("Null lookup_key must serialize explicitly", secondPkg["lookup_key"] is JsonNull)
                assertTrue("Blank lookup_key must normalize to null", thirdPkg["lookup_key"] is JsonNull)

                val decoded = PluginCoder.json.decodeFromString(OfferingsSurrogate.serializer(), result.payload)
                assertEquals("pro_monthly", decoded.current?.packages?.get(0)?.lookupKey)
                assertNull(decoded.current?.packages?.get(1)?.lookupKey)
                assertNull(decoded.current?.packages?.get(2)?.lookupKey)
            }
        } finally {
            unmockkObject(AppActor)
        }
    }

    @Test
    fun `set attributes request converts json values to native attribute values`() = runBlocking {
        mockkObject(AppActor)
        try {
            coEvery { AppActor.setAttributes(any()) } returns Unit

            val result = PluginRequestRouter.route(
                "set_attributes",
                """
                {
                  "attributes": {
                  "favorite_color": "blue",
                  "age": 42,
                  "subscriber": true,
                  "tags": ["alpha", "beta"],
                  "flags": [true, false],
                  "last_seen": { "value": "1970-01-01T00:00:00.123456Z", "valueType": "date" }
                  }
                }
                """.trimIndent(),
            )

            assertTrue(result is PluginResult.Success)
            coVerify(exactly = 1) {
                AppActor.setAttributes(
                    withArg<Map<String, AppActorAttributeValue>> { attributes ->
                        assertEquals(AppActorAttributeValue.string("blue"), attributes["favorite_color"])
                        assertEquals(AppActorAttributeValue.number(42.0), attributes["age"])
                        assertEquals(AppActorAttributeValue.bool(true), attributes["subscriber"])
                        assertEquals(AppActorAttributeValue.stringArray(listOf("alpha", "beta")), attributes["tags"])
                        assertEquals(AppActorAttributeValue.boolArray(listOf(true, false)), attributes["flags"])
                        assertEquals(AppActorAttributeValue.date(Date(123)), attributes["last_seen"])
                    },
                )
            }
        } finally {
            unmockkObject(AppActor)
        }
    }

    @Test
    fun `set attributes rejects null values because unset has a dedicated method`() = runBlocking {
        val result = PluginRequestRouter.route(
            "set_attributes",
            """{"attributes":{"old_key":null}}""",
        )

        assertTrue(result is PluginResult.Error)
    }

    private fun bridgeContract() = PluginCoder.json.parseToJsonElement(
        java.io.File("../contract/bridge.json").readText(),
    ).jsonObject

    @Test
    fun `hybrid wire requests reach native and preserve plugin errors`() = runBlocking {
        val contract = bridgeContract()
        mockkObject(AppActor)
        try {
            coEvery { AppActor.setEmail(null) } returns Unit
            coEvery { AppActor.setDisplayName(null) } returns Unit
            coEvery { AppActor.setPhoneNumber(null) } returns Unit
            coEvery { AppActor.setIntegrationConsent(any(), any()) } returns Unit
            coEvery { AppActor.setIntegrationIdentifier(any(), any()) } returns Unit
            coEvery { AppActor.setIntegrationIdentifiers(any()) } returns Unit
            coEvery { AppActor.clearIntegrationIdentifier(any()) } returns Unit
            coEvery { AppActor.collectDeviceIdentifiers() } returns Unit
            for (group in listOf("calls", "errors")) {
                for (entry in contract.getValue(group).jsonArray) {
                    val call = entry.jsonObject
                    val method = call.getValue("method").jsonPrimitive.content
                    val result = PluginRequestRouter.route(method, call.getValue("payload").toString())
                    if (group == "errors") {
                        assertEquals(method, call.getValue("code").jsonPrimitive.content.toInt(), (result as PluginResult.Error).error.code)
                    } else {
                        assertEquals(method, PluginResult.successVoid, result)
                    }
                }
            }
            coVerify(exactly = 1) { AppActor.setEmail(null) }
            coVerify(exactly = 1) { AppActor.setDisplayName(null) }
            coVerify(exactly = 1) { AppActor.setPhoneNumber(null) }
            coVerify(exactly = 1) {
                AppActor.setIntegrationConsent(
                    AppActorIntegrationConsentPurpose.Attribution,
                    AppActorIntegrationConsentDecision.Granted,
                )
            }
            coVerify(exactly = 1) {
                AppActor.setIntegrationIdentifier(AppActorIntegrationIdentifier.AppsFlyerId, "af123")
            }
            coVerify(exactly = 1) {
                AppActor.setIntegrationIdentifiers(mapOf(AppActorIntegrationIdentifier.AppsFlyerId to "af123"))
            }
            coVerify(exactly = 1) {
                AppActor.clearIntegrationIdentifier(AppActorIntegrationIdentifier.AppsFlyerId)
            }
            coVerify(exactly = 1) { AppActor.collectDeviceIdentifiers() }
        } finally {
            unmockkObject(AppActor)
        }
    }

    @Test
    fun `purchase package rejects unsupported android quantity before launching billing`() = runBlocking {
        val invalidQuantity = PluginRequestRouter.route(
            "purchase_package",
            """{"package_id":"monthly","quantity":0}""",
        )
        val unsupportedQuantity = PluginRequestRouter.route(
            "purchase_package",
            """{"package_id":"monthly","quantity":2}""",
        )

        assertEquals(PluginError.SDK_VALIDATION, (invalidQuantity as PluginResult.Error).error.code)
        assertEquals(PluginError.SDK_VALIDATION, (unsupportedQuantity as PluginResult.Error).error.code)
        assertTrue(unsupportedQuantity.error.message.contains("quantity greater than 1"))
    }

    @Test
    fun `purchase package forwards placement to native sdk`() = runBlocking {
        val activity = Activity()
        AppActorPlugin.setActivity(activity)
        val monthlyPackage = AppActorPackage(
            id = "monthly",
            packageType = AppActorPackageType.Monthly,
            store = AppActorStore.PlayStore,
            productId = "com.appactor.pro.monthly",
            productType = AppActorProductType.Subscription,
            basePlanId = "monthly001",
        )
        val offerings = AppActorOfferings(
            current = AppActorOffering(
                id = "main",
                packages = listOf(monthlyPackage),
            ),
            all = mapOf(
                "main" to AppActorOffering(
                    id = "main",
                    packages = listOf(monthlyPackage),
                )
            ),
        )

        mockkObject(AppActor)
        try {
            every { AppActor.cachedOfferings } returns offerings
            coEvery { AppActor.purchase(any(), any<AppActorPackage>(), any(), any(), any()) } returns AppActorPurchaseResult.Cancelled

            val result = PluginRequestRouter.route(
                "purchase_package",
                """{"package_id":"monthly","offering_id":"main","placement":"paywall_hero"}""",
            )

            assertTrue(result is PluginResult.Success)
            coVerify(exactly = 1) {
                AppActor.purchase(activity, monthlyPackage, "paywall_hero", null, null)
            }
        } finally {
            unmockkObject(AppActor)
            AppActorPlugin.setActivity(null)
        }
    }

    @Test
    fun `purchase package maps queued result cleanly`() = runBlocking {
        val activity = mockk<Activity>(relaxed = true)
        AppActorPlugin.setActivity(activity)
        val monthlyPackage = AppActorPackage(
            id = "monthly",
            packageType = AppActorPackageType.Monthly,
            store = AppActorStore.PlayStore,
            productId = "com.appactor.pro.monthly",
            productType = AppActorProductType.Subscription,
        )
        val offerings = AppActorOfferings(
            all = mapOf(
                "main" to AppActorOffering(
                    id = "main",
                    packages = listOf(monthlyPackage),
                )
            ),
        )
        mockkObject(AppActor)
        try {
            every { AppActor.cachedOfferings } returns offerings
            coEvery { AppActor.purchase(any(), any<AppActorPackage>(), any(), any(), any()) } returns
                AppActorPurchaseResult.Queued(customerInfo = null, purchaseInfo = null)

            val result = PluginRequestRouter.route(
                "purchase_package",
                """{"package_id":"monthly","offering_id":"main","old_purchase_token":"old_tok","replacement_mode":"deferred"}""",
            )

            assertTrue(result is PluginResult.Success)
            assertTrue(result.jsonString.contains("\"status\":\"queued\""))
        } finally {
            unmockkObject(AppActor)
            AppActorPlugin.setActivity(null)
        }
    }

    @Test
    fun `removed integration, attribution, consent, push, and referrer bridge methods return unknown method error`() = runBlocking {
        listOf(
            "enable_install_referrer",
            "set_push_token",
            "set_ad_consent",
            "collect_iab_tcf_consent",
            "collect_attribution_from_url",
            "update_attribution",
            "set_media_source",
            "set_campaign",
            "set_ad_group",
            "set_ad",
            "set_keyword",
            "set_creative",
        ).forEach { method ->
            val result = PluginRequestRouter.route(method, """{}""")
            assertEquals(method, PluginError.UNKNOWN_METHOD, (result as PluginResult.Error).error.code)
        }
    }

    @Test
    fun `configure forwards integration_environment and rejects invalid values`() = runBlocking {
        mockkObject(AppActor)
        try {
            coEvery {
                AppActor.configure(any(), any(), any(), any(), any())
            } returns Unit

            val valid = PluginRequestRouter.route(
                "configure",
                """{"api_key":"pk_test_123","options":{"integration_environment":"sandbox"}}""",
            )
            assertTrue(valid is PluginResult.Success)
            coVerify(exactly = 1) {
                AppActor.configure(any(), "pk_test_123", null, any(), AppActorIntegrationEnvironment.Sandbox)
            }

            val invalid = PluginRequestRouter.route(
                "configure",
                """{"api_key":"pk_test_123","options":{"integration_environment":"staging"}}""",
            )
            assertEquals(PluginError.DECODING_FAILED, (invalid as PluginResult.Error).error.code)

            val nonString = PluginRequestRouter.route(
                "configure",
                """{"api_key":"pk_test_123","options":{"integration_environment":123}}""",
            )
            assertEquals(PluginError.DECODING_FAILED, (nonString as PluginResult.Error).error.code)
        } finally {
            unmockkObject(AppActor)
        }
    }

    @Test
    fun `integration bridge rejects unknown device-only and server-only keys`() = runBlocking {
        listOf("idfa", "idfv", "gps_adid", "meta_external_id", "unknown_key").forEach { key ->
            val setOne = PluginRequestRouter.route(
                "set_integration_identifier",
                """{"identifier":"$key","value":"abc"}""",
            )
            assertEquals("set:$key", PluginError.DECODING_FAILED, (setOne as PluginResult.Error).error.code)

            val setMany = PluginRequestRouter.route(
                "set_integration_identifiers",
                """{"identifiers":{"$key":"abc"}}""",
            )
            assertEquals("setMany:$key", PluginError.DECODING_FAILED, (setMany as PluginResult.Error).error.code)

            val clearOne = PluginRequestRouter.route(
                "clear_integration_identifier",
                """{"identifier":"$key"}""",
            )
            assertEquals("clear:$key", PluginError.DECODING_FAILED, (clearOne as PluginResult.Error).error.code)
        }

        val badConsent = PluginRequestRouter.route(
            "set_integration_consent",
            """{"purpose":"attribution","decision":"unknown"}""",
        )
        assertEquals(PluginError.DECODING_FAILED, (badConsent as PluginResult.Error).error.code)
    }

    @Test
    fun `integration backend conflicts map to 2007 while local validation stays 2003`() = runBlocking {
        mockkObject(AppActor)
        try {
            coEvery {
                AppActor.setIntegrationIdentifier(AppActorIntegrationIdentifier.AppsFlyerId, "af_1")
            } throws AppActorError.Server("Integration command rejected (consent_denied) for 'appsflyer_id'.")
            val backendResult = PluginRequestRouter.route(
                "set_integration_identifier",
                """{"identifier":"appsflyer_id","value":"af_1"}""",
            )
            assertEquals(PluginError.SDK_SERVER, (backendResult as PluginResult.Error).error.code)

            coEvery {
                AppActor.setIntegrationIdentifier(AppActorIntegrationIdentifier.AppsFlyerId, "af_2")
            } throws AppActorError.InvalidConfiguration("Integration consent for 'attribution' is 'unknown'.")
            val localResult = PluginRequestRouter.route(
                "set_integration_identifier",
                """{"identifier":"appsflyer_id","value":"af_2"}""",
            )
            assertEquals(PluginError.SDK_VALIDATION, (localResult as PluginResult.Error).error.code)
        } finally {
            unmockkObject(AppActor)
        }
    }

    @Test
    fun `reserved attribute helper requests accept named bridge fields`() = runBlocking {
        mockkObject(AppActor)
        try {
            coEvery { AppActor.setEmail(any()) } returns Unit
            coEvery { AppActor.setDisplayName(any()) } returns Unit
            coEvery { AppActor.setPhoneNumber(any()) } returns Unit

            val email = PluginRequestRouter.route(
                "set_email",
                """{"email":"hello@appactor.com"}""",
            )
            val displayName = PluginRequestRouter.route(
                "set_display_name",
                """{"display_name":"Ada Lovelace"}""",
            )
            val phoneNumber = PluginRequestRouter.route(
                "set_phone_number",
                """{"phone_number":"+15551234567"}""",
            )

            assertTrue(email is PluginResult.Success)
            assertTrue(displayName is PluginResult.Success)
            assertTrue(phoneNumber is PluginResult.Success)
            coVerify(exactly = 1) {
                AppActor.setEmail("hello@appactor.com")
            }
            coVerify(exactly = 1) {
                AppActor.setDisplayName("Ada Lovelace")
            }
            coVerify(exactly = 1) {
                AppActor.setPhoneNumber("+15551234567")
            }
        } finally {
            unmockkObject(AppActor)
        }
    }

    @Test
    fun `reserved attribute helper requests accept explicit null clears`() = runBlocking {
        mockkObject(AppActor)
        try {
            coEvery { AppActor.setEmail(null) } returns Unit
            coEvery { AppActor.setDisplayName(null) } returns Unit
            coEvery { AppActor.setPhoneNumber(null) } returns Unit

            val email = PluginRequestRouter.route("set_email", """{"value":null}""")
            val displayName = PluginRequestRouter.route("set_display_name", """{"value":null}""")
            val phoneNumber = PluginRequestRouter.route("set_phone_number", """{"value":null}""")

            assertTrue(email is PluginResult.Success)
            assertTrue(displayName is PluginResult.Success)
            assertTrue(phoneNumber is PluginResult.Success)
            coVerify(exactly = 1) { AppActor.setEmail(null) }
            coVerify(exactly = 1) { AppActor.setDisplayName(null) }
            coVerify(exactly = 1) { AppActor.setPhoneNumber(null) }
        } finally {
            unmockkObject(AppActor)
        }
    }

    @Test
    fun `reserved attribute helper requests reject missing values instead of clearing`() = runBlocking {
        mockkObject(AppActor)
        try {
            coEvery { AppActor.setEmail(null) } returns Unit
            coEvery { AppActor.setDisplayName(null) } returns Unit
            coEvery { AppActor.setPhoneNumber(null) } returns Unit

            val email = PluginRequestRouter.route("set_email", "{}")
            val displayName = PluginRequestRouter.route("set_display_name", "{}")
            val phoneNumber = PluginRequestRouter.route("set_phone_number", "{}")

            assertEquals(PluginError.DECODING_FAILED, (email as PluginResult.Error).error.code)
            assertEquals(PluginError.DECODING_FAILED, (displayName as PluginResult.Error).error.code)
            assertEquals(PluginError.DECODING_FAILED, (phoneNumber as PluginResult.Error).error.code)
            coVerify(exactly = 0) { AppActor.setEmail(null) }
            coVerify(exactly = 0) { AppActor.setDisplayName(null) }
            coVerify(exactly = 0) { AppActor.setPhoneNumber(null) }
        } finally {
            unmockkObject(AppActor)
        }
    }

    @Test
    fun `package surrogate emits subscription period introductory offer and pricing phases`() {
        val pkg = AppActorPackage(
            id = "pkg_trial_monthly",
            packageType = AppActorPackageType.Monthly,
            store = AppActorStore.PlayStore,
            productId = "com.appactor.pro.monthly",
            productType = AppActorProductType.Subscription,
            basePlanId = "monthly001",
            offerId = "trial7d",
            localizedPriceString = "$9.99",
            price = 9.99,
            currencyCode = "USD",
            pricingPhases = listOf(
                AppActorPricingPhase(
                    billingPeriod = "P7D",
                    formattedPrice = "$0.00",
                    priceAmountMicros = 0L,
                    currencyCode = "USD",
                    billingCycleCount = 1,
                    recurrenceMode = AppActorRecurrenceMode.FiniteRecurring,
                ),
                AppActorPricingPhase(
                    billingPeriod = "P1M",
                    formattedPrice = "$9.99",
                    priceAmountMicros = 9_990_000L,
                    currencyCode = "USD",
                    billingCycleCount = null,
                    recurrenceMode = AppActorRecurrenceMode.InfiniteRecurring,
                ),
            ),
        )
        val offerings = AppActorOfferings(
            current = AppActorOffering(id = "main", packages = listOf(pkg)),
            all = mapOf("main" to AppActorOffering(id = "main", packages = listOf(pkg))),
        )

        val encoded = PluginCoder.json.encodeToString(OfferingsSurrogate.serializer(), OfferingsSurrogate(offerings))
        val pkgJson = PluginCoder.json.parseToJsonElement(encoded).jsonObject
            .getValue("current").jsonObject
            .getValue("packages").jsonArray[0].jsonObject

        assertEquals(1, pkgJson.getValue("subscription_period").jsonObject.getValue("value").jsonPrimitive.content.toInt())
        assertEquals("month", pkgJson.getValue("subscription_period").jsonObject.getValue("unit").jsonPrimitive.content)
        assertEquals("true", pkgJson.getValue("is_eligible_for_intro_offer").jsonPrimitive.content)

        val intro = pkgJson.getValue("introductory_offer").jsonObject
        assertEquals("trial7d", intro.getValue("id").jsonPrimitive.content)
        assertEquals("introductory", intro.getValue("type").jsonPrimitive.content)
        assertEquals("freeTrial", intro.getValue("payment_mode").jsonPrimitive.content)
        assertEquals(0.0, intro.getValue("price").jsonPrimitive.content.toDouble(), 0.0)
        assertEquals("$0.00", intro.getValue("localized_price_string").jsonPrimitive.content)
        assertEquals(7, intro.getValue("period").jsonObject.getValue("value").jsonPrimitive.content.toInt())
        assertEquals("day", intro.getValue("period").jsonObject.getValue("unit").jsonPrimitive.content)
        assertEquals(1, intro.getValue("period_count").jsonPrimitive.content.toInt())

        assertEquals(0, pkgJson.getValue("promotional_offers").jsonArray.size)
        val phases = pkgJson.getValue("pricing_phases").jsonArray
        assertEquals(2, phases.size)
        assertEquals("finite_recurring", phases[0].jsonObject.getValue("recurrence_mode").jsonPrimitive.content)
        assertEquals("free_trial", phases[0].jsonObject.getValue("payment_mode").jsonPrimitive.content)
        assertEquals("infinite_recurring", phases[1].jsonObject.getValue("recurrence_mode").jsonPrimitive.content)
    }

    @Test
    fun `package surrogate marks is_eligible_for_intro_offer false when intro phase billing period is unparseable`() {
        val pkg = AppActorPackage(
            id = "pkg_unparseable_intro",
            packageType = AppActorPackageType.Monthly,
            store = AppActorStore.PlayStore,
            productId = "com.appactor.pro.monthly",
            productType = AppActorProductType.Subscription,
            pricingPhases = listOf(
                AppActorPricingPhase(
                    billingPeriod = "INVALID",
                    formattedPrice = "$0.00",
                    priceAmountMicros = 0L,
                    currencyCode = "USD",
                    billingCycleCount = 1,
                    recurrenceMode = AppActorRecurrenceMode.FiniteRecurring,
                ),
                AppActorPricingPhase(
                    billingPeriod = "P1M",
                    formattedPrice = "$9.99",
                    priceAmountMicros = 9_990_000L,
                    currencyCode = "USD",
                    billingCycleCount = null,
                    recurrenceMode = AppActorRecurrenceMode.InfiniteRecurring,
                ),
            ),
        )
        val encoded = PluginCoder.json.encodeToString(
            OfferingsSurrogate.serializer(),
            OfferingsSurrogate(
                AppActorOfferings(
                    current = AppActorOffering(id = "main", packages = listOf(pkg)),
                    all = mapOf("main" to AppActorOffering(id = "main", packages = listOf(pkg))),
                )
            ),
        )
        val pkgJson = PluginCoder.json.parseToJsonElement(encoded).jsonObject
            .getValue("current").jsonObject
            .getValue("packages").jsonArray[0].jsonObject

        assertTrue(pkgJson["introductory_offer"] is JsonNull)
        assertEquals("false", pkgJson.getValue("is_eligible_for_intro_offer").jsonPrimitive.content)
    }

    @Test
    fun `check intro offer eligibility inspects cached offerings phases without billing queries`() = runBlocking {
        assertTrue(PluginRequestRouter.availableMethods.contains("check_intro_offer_eligibility"))

        val basePhase = AppActorPricingPhase(
            billingPeriod = "P1M",
            formattedPrice = "$9.99",
            priceAmountMicros = 9_990_000L,
            currencyCode = "USD",
            billingCycleCount = null,
            recurrenceMode = AppActorRecurrenceMode.InfiniteRecurring,
        )
        val freeTrialPackage = AppActorPackage(
            id = "pkg_free_trial",
            packageType = AppActorPackageType.Monthly,
            store = AppActorStore.PlayStore,
            productId = "com.appactor.pro.trial",
            productType = AppActorProductType.Subscription,
            pricingPhases = listOf(
                AppActorPricingPhase(
                    billingPeriod = "P7D",
                    formattedPrice = "$0.00",
                    priceAmountMicros = 0L,
                    currencyCode = "USD",
                    billingCycleCount = 1,
                    recurrenceMode = AppActorRecurrenceMode.FiniteRecurring,
                ),
                basePhase,
            ),
        )
        val introPricePackage = AppActorPackage(
            id = "pkg_intro_price",
            packageType = AppActorPackageType.Monthly,
            store = AppActorStore.PlayStore,
            productId = "com.appactor.pro.intro",
            productType = AppActorProductType.Subscription,
            pricingPhases = listOf(
                AppActorPricingPhase(
                    billingPeriod = "P1M",
                    formattedPrice = "$2.99",
                    priceAmountMicros = 2_990_000L,
                    currencyCode = "USD",
                    billingCycleCount = 1,
                    recurrenceMode = AppActorRecurrenceMode.FiniteRecurring,
                ),
                basePhase,
            ),
        )
        val baseOnlyPackage = AppActorPackage(
            id = "pkg_base_only",
            packageType = AppActorPackageType.Annual,
            store = AppActorStore.PlayStore,
            productId = "com.appactor.pro.annual",
            productType = AppActorProductType.Subscription,
            pricingPhases = listOf(basePhase),
        )
        val mainOffering = AppActorOffering(
            id = "main",
            packages = listOf(freeTrialPackage, baseOnlyPackage),
        )
        val promoOffering = AppActorOffering(
            id = "promo",
            packages = listOf(introPricePackage),
        )
        val offerings = AppActorOfferings(
            current = mainOffering,
            all = mapOf("main" to mainOffering, "promo" to promoOffering),
        )

        mockkObject(AppActor)
        try {
            every { AppActor.cachedOfferings } returns offerings

            val freeTrial = PluginRequestRouter.route(
                "check_intro_offer_eligibility",
                """{"package_id":"pkg_free_trial"}""",
            )
            val introPrice = PluginRequestRouter.route(
                "check_intro_offer_eligibility",
                """{"package_id":"pkg_intro_price","offering_id":"promo"}""",
            )
            val wrongOffering = PluginRequestRouter.route(
                "check_intro_offer_eligibility",
                """{"package_id":"pkg_intro_price","offering_id":"main"}""",
            )
            val baseOnly = PluginRequestRouter.route(
                "check_intro_offer_eligibility",
                """{"package_id":"pkg_base_only","offering_id":"main"}""",
            )
            val missing = PluginRequestRouter.route(
                "check_intro_offer_eligibility",
                """{"package_id":"pkg_missing"}""",
            )

            assertEquals("""{"success":true}""", freeTrial.jsonString)
            assertEquals("""{"success":true}""", introPrice.jsonString)
            assertEquals("""{"success":false}""", wrongOffering.jsonString)
            assertEquals("""{"success":false}""", baseOnly.jsonString)
            assertEquals("""{"success":false}""", missing.jsonString)

            every { AppActor.cachedOfferings } returns null
            val uncached = PluginRequestRouter.route(
                "check_intro_offer_eligibility",
                """{"package_id":"pkg_free_trial","offering_id":"main"}""",
            )
            assertEquals("""{"success":false}""", uncached.jsonString)
        } finally {
            unmockkObject(AppActor)
        }
    }
}
