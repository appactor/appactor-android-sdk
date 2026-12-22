package com.appactor.android.billing

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.android.billingclient.api.AcknowledgePurchaseParams
import com.android.billingclient.api.AlternativeBillingOnlyAvailabilityListener
import com.android.billingclient.api.AlternativeBillingOnlyInformationDialogListener
import com.android.billingclient.api.AlternativeBillingOnlyReportingDetailsListener
import com.android.billingclient.api.BillingClient
import com.android.billingclient.api.BillingConfig
import com.android.billingclient.api.BillingFlowParams
import com.android.billingclient.api.BillingProgramAvailabilityListener
import com.android.billingclient.api.BillingProgramReportingDetailsListener
import com.android.billingclient.api.BillingProgramReportingDetailsParams
import com.android.billingclient.api.BillingResult
import com.android.billingclient.api.ConsumeParams
import com.android.billingclient.api.ConsumeResponseListener
import com.android.billingclient.api.ExternalOfferAvailabilityListener
import com.android.billingclient.api.ExternalOfferInformationDialogListener
import com.android.billingclient.api.ExternalOfferReportingDetailsListener
import com.android.billingclient.api.GetBillingConfigParams
import com.android.billingclient.api.InAppMessageParams
import com.android.billingclient.api.InAppMessageResponseListener
import com.android.billingclient.api.LaunchExternalLinkParams
import com.android.billingclient.api.LaunchExternalLinkResponseListener
import com.android.billingclient.api.ProductDetails
import com.android.billingclient.api.ProductDetailsResponseListener
import com.android.billingclient.api.Purchase
import com.android.billingclient.api.PurchasesUpdatedListener
import com.android.billingclient.api.PurchasesResponseListener
import com.android.billingclient.api.QueryProductDetailsParams
import com.android.billingclient.api.QueryProductDetailsResult
import com.android.billingclient.api.QueryPurchasesParams
import com.android.billingclient.api.UnfetchedProduct
import com.appactor.android.internal.logging.AppActorLogger
import com.appactor.android.models.AppActorError
import com.appactor.android.models.AppActorProductType
import io.mockk.mockk
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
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
import java.util.ArrayDeque
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
class GooglePlayBillingClientBridgeTests {

    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    @Test
    fun `deferred replacement ignores unrelated updates and only returns the new token`() = runBlocking {
        val old = playPurchase("original", "monthly", acknowledged = true)
        val fake = FakeBillingClient(ownedPurchases = listOf(old))
        lateinit var listener: PurchasesUpdatedListener
        val bridge = GooglePlayBillingClientBridge(context, billingClientFactory = { _, updates ->
            listener = updates
            fake
        })
        val launch = async {
            bridge.launchPurchase(
                mockk(relaxed = true), inAppProductDetails("annual"), AppActorProductType.Subscription,
                null, null, "original", BillingFlowParams.SubscriptionUpdateParams.ReplacementMode.DEFERRED,
            )
        }
        withTimeout(5_000) { while (fake.launchBillingFlowCalls == 0) delay(10) }
        val ok = billingResult(BillingClient.BillingResponseCode.OK)
        listener.onPurchasesUpdated(ok, mutableListOf(pendingPrepaidUpdatePurchase(), old))
        listener.onPurchasesUpdated(ok, mutableListOf(playPurchase("coins", "other"), playPurchase("new", "monthly")))
        val result = withTimeout(5_000) { launch.await() } as AppActorBillingLaunchResult.Purchased
        assertEquals("new", result.purchases.single().purchaseToken)
        assertEquals(setOf("original"), withTimeout(5_000) { bridge.purchaseUpdates().first() }.purchaseTokens)
        assertEquals(setOf("coins"), withTimeout(5_000) { bridge.purchaseUpdates().first() }.purchaseTokens)
        bridge.shutdown()
    }

    @Test
    fun `connect refreshes storefront on subsequent connects`() = runBlocking {
        val fakeBillingClient = FakeBillingClient(
            storefrontCountryCodes = ArrayDeque(listOf("US", "TR")),
        )
        val bridge = GooglePlayBillingClientBridge(
            context = context,
            billingClientFactory = { _, _ -> fakeBillingClient },
        )

        bridge.connect()
        assertEquals("US", bridge.currentStorefront()?.countryCode)

        bridge.connect()
        assertEquals("TR", bridge.currentStorefront()?.countryCode)
    }

    @Test
    fun `batches by Play type with at most twenty distinct ids`() = runBlocking {
        for (count in listOf(25, 45)) {
            val products = (1..count).map { AppActorBillingQueryProduct("sku$it", AppActorProductType.Subscription) }
            val batches = billingQueryBatches(products + products.first() + AppActorBillingQueryProduct("other", AppActorProductType.Consumable))
            assertEquals(products, batches.dropLast(1).flatten())
            assertEquals((count + 19) / 20 + 1, batches.size)
            assertTrue(batches.all { it.size <= 20 })
            val fake = FakeBillingClient()
            val bridge = GooglePlayBillingClientBridge(context, billingClientFactory = { _, _ -> fake })
            bridge.queryProductDetails(products)
            assertEquals((count + 19) / 20, fake.queryProductDetailsCalls)
            bridge.shutdown()
        }
    }

    @Test
    fun `mixed checkout does not promote pending to purchased`() {
        val paid = playPurchase("paid", "monthly", false)
        val pending = Purchase("""{"productIds":["other"],"purchaseToken":"unpaid","purchaseState":4}""", "signature")
        val ok = billingResult(BillingClient.BillingResponseCode.OK)
        val result = ok.toLaunchResult(AppActorProductType.Subscription, listOf(paid, pending))
        assertEquals("paid", (result as AppActorBillingLaunchResult.Purchased).purchases.single().purchaseToken)
        val waiting = ok.toLaunchResult(AppActorProductType.Subscription, listOf(paid, pending), expectedProductId = "other")
        assertEquals("unpaid", (waiting as AppActorBillingLaunchResult.Pending).purchases.single().purchaseToken)
        assertTrue(ok.toLaunchResult(AppActorProductType.Subscription, listOf(pending)) is AppActorBillingLaunchResult.Pending)
    }

    @Test
    fun `a pending prepaid plan update is a pending purchase of the new token`() {
        val result = billingResult(BillingClient.BillingResponseCode.OK)
            .toLaunchResult(AppActorProductType.Subscription, listOf(pendingPrepaidUpdatePurchase()))

        val pending = (result as AppActorBillingLaunchResult.Pending).purchases.single()
        assertEquals("token_new", pending.purchaseToken)
        assertEquals(listOf("prepaid.yearly"), pending.products)
        assertEquals(AppActorStorePurchaseState.Pending, pending.purchaseState)
    }

    @Test
    fun `a live pending prepaid plan update is not reported as a purchase`() = runBlocking {
        var listener: PurchasesUpdatedListener? = null
        val bridge = GooglePlayBillingClientBridge(
            context = context,
            billingClientFactory = { _, purchasesUpdatedListener ->
                listener = purchasesUpdatedListener
                FakeBillingClient()
            },
        )
        val completed = playPurchase(token = "token_new", productId = "prepaid.yearly")

        // No purchase flow is waiting: the pending update arrives, then later the paid update.
        requireNotNull(listener).onPurchasesUpdated(
            billingResult(BillingClient.BillingResponseCode.OK),
            mutableListOf(pendingPrepaidUpdatePurchase()),
        )
        requireNotNull(listener).onPurchasesUpdated(
            billingResult(BillingClient.BillingResponseCode.OK),
            mutableListOf(completed),
        )

        val update = withTimeout(5_000) { bridge.purchaseUpdates().first() }
        assertEquals(setOf("token_new"), update.purchaseTokens)
        assertEquals(AppActorStorePurchaseState.Purchased, update.purchases.single().purchaseState)
        bridge.shutdown()
    }

    @Test
    fun `shutdown fails a purchase still waiting on the play sheet`() = runBlocking {
        val fakeBillingClient = FakeBillingClient()
        val bridge = GooglePlayBillingClientBridge(
            context = context,
            billingClientFactory = { _, _ -> fakeBillingClient },
        )
        val purchase = async {
            bridge.launchPurchase(
                activity = mockk(relaxed = true),
                productDetails = inAppProductDetails("coins_100"),
                productType = AppActorProductType.Consumable,
                offerToken = null,
                obfuscatedAccountId = null,
                oldPurchaseToken = null,
                replacementMode = null,
            )
        }
        withTimeout(5_000) {
            while (fakeBillingClient.launchBillingFlowCalls == 0) delay(10)
        }

        bridge.shutdown()

        val result = withTimeout(5_000) { purchase.await() }
        assertEquals(AppActorError.NotConfigured, (result as AppActorBillingLaunchResult.Failed).error)
    }

    @Test
    fun `item not owned still fails a consume while play lists the purchase`() = runBlocking {
        val stillOwned = playPurchase(token = "token_still_owned", productId = "coins_100")
        val bridge = GooglePlayBillingClientBridge(
            context = context,
            billingClientFactory = { _, _ ->
                FakeBillingClient(
                    consumeResponseCode = BillingClient.BillingResponseCode.ITEM_NOT_OWNED,
                    ownedPurchases = listOf(stillOwned),
                )
            },
        )

        val error = runCatching { bridge.consumePurchase("token_still_owned") }.exceptionOrNull()

        assertNotNull(error)
        bridge.shutdown()
    }

    @Test
    fun `consuming a purchase play no longer owns counts as consumed`() = runBlocking {
        val bridge = GooglePlayBillingClientBridge(
            context = context,
            billingClientFactory = { _, _ ->
                FakeBillingClient(consumeResponseCode = BillingClient.BillingResponseCode.ITEM_NOT_OWNED)
            },
        )

        // Already consumed by the backend after a bulk sync; this must not throw.
        bridge.consumePurchase("token_consumed_by_backend")
        bridge.shutdown()
    }

    @Test
    fun `a device whose play billing is unavailable reports no purchase capability`() = runBlocking {
        // With automatic service reconnection isReady() is always true, whatever the setup said.
        val fakeBillingClient = FakeBillingClient(
            initialReady = true,
            connectResults = ArrayDeque(listOf(BillingClient.BillingResponseCode.BILLING_UNAVAILABLE)),
        )
        val bridge = GooglePlayBillingClientBridge(
            context = context,
            billingClientFactory = { _, _ -> fakeBillingClient },
        )

        // connect() stays best effort: the setup result only feeds the connection state.
        bridge.connect()
        fakeBillingClient.ready = true

        assertEquals(1, fakeBillingClient.startConnectionCalls)
        assertFalse(bridge.isConnected())
        assertTrue(bridge.currentCapabilities().isEmpty())
        bridge.shutdown()
    }

    @Test
    fun `connect after shutdown returns instead of waiting on a cancelled scope`() = runBlocking {
        val fakeBillingClient = FakeBillingClient(initialReady = false)
        val bridge = GooglePlayBillingClientBridge(
            context = context,
            billingClientFactory = { _, _ -> fakeBillingClient },
        )

        bridge.shutdown()

        withTimeout(5_000) { bridge.connect() }
        assertFalse(bridge.isConnected())
    }

    @Test
    fun `service disconnect clears storefront until the next successful refresh`() = runBlocking {
        val fakeBillingClient = FakeBillingClient(
            storefrontCountryCodes = ArrayDeque(listOf("US", "TR")),
            initialReady = false,
            connectResults = ArrayDeque(
                listOf(
                    BillingClient.BillingResponseCode.OK,
                    BillingClient.BillingResponseCode.OK,
                )
            ),
        )
        val bridge = GooglePlayBillingClientBridge(
            context = context,
            billingClientFactory = { _, _ -> fakeBillingClient },
        )

        bridge.connect()
        assertEquals("US", bridge.currentStorefront()?.countryCode)

        fakeBillingClient.simulateServiceDisconnect()
        assertNull(bridge.currentStorefront())

        bridge.connect()
        assertEquals("TR", bridge.currentStorefront()?.countryCode)
    }

    @Test
    fun `queued requests wait for connection then execute in order`() = runBlocking {
        val fakeBillingClient = FakeBillingClient(
            initialReady = false,
            connectResults = ArrayDeque(listOf(BillingClient.BillingResponseCode.OK)),
            connectRelease = CountDownLatch(1),
        )
        val bridge = GooglePlayBillingClientBridge(
            context = context,
            billingClientFactory = { _, _ -> fakeBillingClient },
        )

        val deferred = async(Dispatchers.Default) {
            bridge.queryProductDetails(
                listOf(
                    AppActorBillingQueryProduct(
                        productId = "monthly",
                        productType = AppActorProductType.Subscription,
                    )
                )
            )
        }

        assertTrue(fakeBillingClient.connectionStarted.await(5, TimeUnit.SECONDS))
        assertEquals(0, fakeBillingClient.queryProductDetailsCalls)
        assertFalse(deferred.isCompleted)

        fakeBillingClient.connectRelease?.countDown()

        deferred.await()

        assertEquals(1, fakeBillingClient.startConnectionCalls)
        assertEquals(1, fakeBillingClient.queryProductDetailsCalls)
    }

    @Test
    fun `billing unavailable fails queued acknowledgement without waiting for reconnect`() = runBlocking {
        val fake = FakeBillingClient(
            initialReady = false,
            connectResults = ArrayDeque(listOf(BillingClient.BillingResponseCode.BILLING_UNAVAILABLE)),
        )
        val bridge = GooglePlayBillingClientBridge(context = context, billingClientFactory = { _, _ -> fake })
        try {
            val error = withTimeout(3000) {
                runCatching { bridge.acknowledgePurchase("token") }.exceptionOrNull()
            }
            assertTrue(error is AppActorError.InvalidConfiguration)
            assertEquals(1, fake.startConnectionCalls)
        } finally {
            bridge.shutdown()
        }
    }

    @Test
    fun `failed connection keeps queued requests until a later successful connect`() = runBlocking {
        val fakeBillingClient = FakeBillingClient(
            initialReady = false,
            connectResults = ArrayDeque(
                listOf(
                    BillingClient.BillingResponseCode.SERVICE_UNAVAILABLE,
                    BillingClient.BillingResponseCode.OK,
                )
            ),
        )
        val bridge = GooglePlayBillingClientBridge(
            context = context,
            billingClientFactory = { _, _ -> fakeBillingClient },
        )

        val deferred = async(Dispatchers.Default) {
            bridge.queryProductDetails(
                listOf(
                    AppActorBillingQueryProduct(
                        productId = "monthly",
                        productType = AppActorProductType.Subscription,
                    )
                )
            )
        }

        assertTrue(fakeBillingClient.connectionStarted.await(5, TimeUnit.SECONDS))
        delay(100)
        assertFalse(deferred.isCompleted)

        bridge.connect()
        deferred.await()

        assertTrue(fakeBillingClient.startConnectionCalls >= 2)
        assertEquals(1, fakeBillingClient.queryProductDetailsCalls)
    }

    @Test
    fun `service disconnect schedules only one reconnect job`() = runBlocking {
        val fakeBillingClient = FakeBillingClient(
            initialReady = false,
            connectResults = ArrayDeque(
                listOf(
                    BillingClient.BillingResponseCode.OK,
                    BillingClient.BillingResponseCode.OK,
                )
            ),
        )
        val bridge = GooglePlayBillingClientBridge(
            context = context,
            billingClientFactory = { _, _ -> fakeBillingClient },
        )

        bridge.connect()
        fakeBillingClient.simulateServiceDisconnect()
        fakeBillingClient.simulateServiceDisconnect()

        delay(1_300L)

        assertEquals(2, fakeBillingClient.startConnectionCalls)
    }

    @Test
    fun `query product details logs billing debug message`() = runBlocking {
        val previousHandler = AppActorLogger.logHandler
        val messages = mutableListOf<String>()
        AppActorLogger.logHandler = { _, message, _, _ -> messages += message }
        try {
            val fakeBillingClient = FakeBillingClient(
                queryProductDetailsBillingResult = billingResult(
                    BillingClient.BillingResponseCode.OK,
                    debugMessage = "Play debug details",
                ),
            )
            val bridge = GooglePlayBillingClientBridge(
                context = context,
                billingClientFactory = { _, _ -> fakeBillingClient },
            )

            bridge.queryProductDetails(
                listOf(
                    AppActorBillingQueryProduct(
                        productId = "monthly",
                        productType = AppActorProductType.Subscription,
                    )
                )
            )

            assertTrue(messages.any { it.contains("queryProductDetails") && it.contains("debugMessage=Play debug details") })
        } finally {
            AppActorLogger.logHandler = previousHandler
        }
    }

    @Test
    fun `query product details logs unfetched product entries`() = runBlocking {
        val previousHandler = AppActorLogger.logHandler
        val messages = mutableListOf<String>()
        AppActorLogger.logHandler = { _, message, _, _ -> messages += message }
        try {
            val fakeBillingClient = FakeBillingClient(
                queryProductDetailsResult = QueryProductDetailsResult.create(
                    emptyList(),
                    listOf(
                        unfetchedProduct(
                            productId = "missing.monthly",
                            productType = BillingClient.ProductType.SUBS,
                            statusCode = 7,
                            serializedDocid = "doc-123",
                        )
                    ),
                ),
            )
            val bridge = GooglePlayBillingClientBridge(
                context = context,
                billingClientFactory = { _, _ -> fakeBillingClient },
            )

            bridge.queryProductDetails(
                listOf(
                    AppActorBillingQueryProduct(
                        productId = "missing.monthly",
                        productType = AppActorProductType.Subscription,
                    )
                )
            )

            assertTrue(messages.any { it.contains("unfetched productId=missing.monthly") && it.contains("serializedDocid=doc-123") })
        } finally {
            AppActorLogger.logHandler = previousHandler
        }
    }

    private class FakeBillingClient(
        private val storefrontCountryCodes: ArrayDeque<String?> = ArrayDeque(),
        private val supportedFeatures: Set<String> = setOf(
            BillingClient.FeatureType.BILLING_CONFIG,
            BillingClient.FeatureType.SUBSCRIPTIONS,
        ),
        private val connectResults: ArrayDeque<Int> = ArrayDeque(listOf(BillingClient.BillingResponseCode.OK)),
        private val queryProductDetailsBillingResult: BillingResult = billingResult(BillingClient.BillingResponseCode.OK),
        private val queryProductDetailsResult: QueryProductDetailsResult = QueryProductDetailsResult.create(
            emptyList(),
            emptyList(),
        ),
        val connectRelease: CountDownLatch? = null,
        initialReady: Boolean = true,
        private val consumeResponseCode: Int = BillingClient.BillingResponseCode.OK,
        private val ownedPurchases: List<Purchase> = emptyList(),
    ) : BillingClient() {

        var ready: Boolean = initialReady
        @Volatile
        var launchBillingFlowCalls: Int = 0
        var startConnectionCalls: Int = 0
        var queryProductDetailsCalls: Int = 0
        val connectionStarted = CountDownLatch(1)
        private var stateListener: com.android.billingclient.api.BillingClientStateListener? = null

        override fun getConnectionState(): Int = if (ready) 2 else 0

        override fun isFeatureSupported(feature: String): BillingResult {
            val responseCode = if (supportedFeatures.contains(feature)) {
                BillingClient.BillingResponseCode.OK
            } else {
                BillingClient.BillingResponseCode.FEATURE_NOT_SUPPORTED
            }
            return billingResult(responseCode)
        }

        override fun launchBillingFlow(activity: android.app.Activity, params: BillingFlowParams): BillingResult {
            launchBillingFlowCalls += 1
            return billingResult(BillingClient.BillingResponseCode.OK)
        }

        override fun showAlternativeBillingOnlyInformationDialog(
            activity: android.app.Activity,
            listener: AlternativeBillingOnlyInformationDialogListener,
        ): BillingResult = billingResult(BillingClient.BillingResponseCode.FEATURE_NOT_SUPPORTED)

        override fun showExternalOfferInformationDialog(
            activity: android.app.Activity,
            listener: ExternalOfferInformationDialogListener,
        ): BillingResult = billingResult(BillingClient.BillingResponseCode.FEATURE_NOT_SUPPORTED)

        override fun showInAppMessages(
            activity: android.app.Activity,
            params: InAppMessageParams,
            listener: InAppMessageResponseListener,
        ): BillingResult = billingResult(BillingClient.BillingResponseCode.FEATURE_NOT_SUPPORTED)

        override fun acknowledgePurchase(
            params: AcknowledgePurchaseParams,
            listener: com.android.billingclient.api.AcknowledgePurchaseResponseListener,
        ) {
            listener.onAcknowledgePurchaseResponse(billingResult(BillingClient.BillingResponseCode.OK))
        }

        override fun consumeAsync(params: ConsumeParams, listener: ConsumeResponseListener) {
            listener.onConsumeResponse(billingResult(consumeResponseCode), params.purchaseToken)
        }

        override fun createAlternativeBillingOnlyReportingDetailsAsync(
            listener: AlternativeBillingOnlyReportingDetailsListener,
        ) = Unit

        override fun createBillingProgramReportingDetailsAsync(
            params: BillingProgramReportingDetailsParams,
            listener: BillingProgramReportingDetailsListener,
        ) = Unit

        override fun createExternalOfferReportingDetailsAsync(
            listener: ExternalOfferReportingDetailsListener,
        ) = Unit

        override fun endConnection() {
            ready = false
        }

        override fun getBillingConfigAsync(
            params: GetBillingConfigParams,
            listener: com.android.billingclient.api.BillingConfigResponseListener,
        ) {
            val countryCode = storefrontCountryCodes.pollFirst()
            listener.onBillingConfigResponse(
                billingResult(BillingClient.BillingResponseCode.OK),
                countryCode?.let { billingConfigForCountryCode(it) },
            )
        }

        override fun isAlternativeBillingOnlyAvailableAsync(listener: AlternativeBillingOnlyAvailabilityListener) = Unit

        override fun isBillingProgramAvailableAsync(
            program: Int,
            listener: BillingProgramAvailabilityListener,
        ) = Unit

        override fun isExternalOfferAvailableAsync(listener: ExternalOfferAvailabilityListener) = Unit

        override fun launchExternalLink(
            activity: android.app.Activity,
            params: LaunchExternalLinkParams,
            listener: LaunchExternalLinkResponseListener,
        ) = Unit

        override fun queryProductDetailsAsync(
            params: QueryProductDetailsParams,
            listener: ProductDetailsResponseListener,
        ) {
            queryProductDetailsCalls += 1
            listener.onProductDetailsResponse(
                queryProductDetailsBillingResult,
                queryProductDetailsResult,
            )
        }

        override fun queryPurchasesAsync(
            params: QueryPurchasesParams,
            listener: PurchasesResponseListener,
        ) {
            listener.onQueryPurchasesResponse(billingResult(BillingClient.BillingResponseCode.OK), ownedPurchases)
        }

        override fun startConnection(listener: com.android.billingclient.api.BillingClientStateListener) {
            startConnectionCalls += 1
            connectionStarted.countDown()
            stateListener = listener
            connectRelease?.await(5, TimeUnit.SECONDS)
            val responseCode = if (connectResults.isEmpty()) {
                BillingClient.BillingResponseCode.OK
            } else {
                connectResults.removeFirst()
            }
            ready = responseCode == BillingClient.BillingResponseCode.OK
            listener.onBillingSetupFinished(billingResult(responseCode))
        }

        override fun isReady(): Boolean = ready

        fun simulateServiceDisconnect() {
            ready = false
            stateListener?.onBillingServiceDisconnected()
        }
    }
}

// A purchased Play purchase; [extraJson] adds fields to its JSON.
private fun playPurchase(
    token: String,
    productId: String,
    acknowledged: Boolean = false,
    extraJson: String = "",
): Purchase = Purchase(
    """{"orderId":"GPA.$token","productIds":["$productId"],"purchaseToken":"$token",
       "purchaseState":0,"purchaseTime":1710000000000,"acknowledged":$acknowledged$extraJson}""",
    "signature",
)

// Play hands back the old subscription (token_old) with the pending update inside.
private fun pendingPrepaidUpdatePurchase(): Purchase = playPurchase(
    token = "token_old",
    productId = "prepaid.monthly",
    acknowledged = true,
    extraJson = ""","pendingPurchaseUpdate":{"purchaseToken":"token_new","productIds":["prepaid.yearly"]}""",
)

private fun inAppProductDetails(productId: String): ProductDetails {
    val constructor = ProductDetails::class.java
        .getDeclaredConstructor(String::class.java)
    constructor.isAccessible = true
    return constructor.newInstance(
        """{"productId":"$productId","type":"inapp","title":"Coins","name":"Coins","description":"100 coins"}""",
    )
}

private fun billingResult(responseCode: Int, debugMessage: String = "test"): BillingResult {
    return BillingResult.newBuilder()
        .setResponseCode(responseCode)
        .setDebugMessage(debugMessage)
        .build()
}

private fun billingConfigForCountryCode(countryCode: String): BillingConfig {
    val factory = BillingConfig::class.java.getDeclaredMethod("forCountryCode", String::class.java)
    factory.isAccessible = true
    return factory.invoke(null, countryCode) as BillingConfig
}

private fun unfetchedProduct(
    productId: String,
    productType: String,
    statusCode: Int,
    serializedDocid: String?,
): UnfetchedProduct {
    val json = buildString {
        append("{")
        append("\"productId\":\"").append(productId).append("\",")
        append("\"type\":\"").append(productType).append("\",")
        append("\"statusCode\":").append(statusCode)
        if (serializedDocid != null) {
            append(",\"serializedDocid\":\"").append(serializedDocid).append("\"")
        }
        append("}")
    }
    val factory = UnfetchedProduct::class.java.getDeclaredMethod("fromJson", String::class.java)
    factory.isAccessible = true
    return factory.invoke(null, json) as UnfetchedProduct
}
