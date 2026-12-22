package com.appactor.android.v3

import java.time.Instant
import android.app.Activity
import android.app.job.JobScheduler
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.android.billingclient.api.BillingClient
import com.android.billingclient.api.BillingResult
import com.android.billingclient.api.Purchase
import com.android.billingclient.api.PurchasesUpdatedListener
import com.appactor.android.backend.client.AppActorBackendClient
import com.appactor.android.backend.client.AppActorBackendException
import com.appactor.android.backend.client.AppActorBackendHttpResponse
import com.appactor.android.backend.client.AppActorBackendJson
import com.appactor.android.backend.client.AppActorHttpBackendClient
import com.appactor.android.backend.client.AppActorResponseSignatureHeaders
import com.appactor.android.backend.client.AppActorResponseSignatureVerifier
import com.appactor.android.backend.dto.AppActorBackendErrorDTO
import com.appactor.android.backend.dto.AppActorCustomerDTO
import com.appactor.android.backend.dto.AppActorCustomerEnvelopeDTO
import com.appactor.android.backend.dto.AppActorExperimentExposureEnvelopeDTO
import com.appactor.android.backend.dto.AppActorExperimentExposureRequestDTO
import com.appactor.android.backend.dto.AppActorExperimentsEvaluateEnvelopeDTO
import com.appactor.android.backend.dto.AppActorGoogleBatchResultDTO
import com.appactor.android.backend.dto.AppActorGoogleReceiptResponseDTO
import com.appactor.android.backend.dto.AppActorGoogleSyncResponseDTO
import com.appactor.android.backend.dto.AppActorIdentifyRequestDTO
import com.appactor.android.backend.dto.AppActorOfferingDTO
import com.appactor.android.backend.dto.AppActorOfferingsEnvelopeDTO
import com.appactor.android.backend.dto.AppActorOfferingsPayloadDTO
import com.appactor.android.backend.dto.AppActorPackageDTO
import com.appactor.android.backend.dto.AppActorProductReferenceDTO
import com.appactor.android.billing.AppActorBillingLaunchResult
import com.appactor.android.billing.AppActorBillingProductDetailsPayload
import com.appactor.android.billing.AppActorBillingPurchasePayload
import com.appactor.android.billing.AppActorBillingSubscriptionOfferPayload
import com.appactor.android.billing.AppActorGoogleBillingClient
import com.appactor.android.billing.AppActorStoreAdapter
import com.appactor.android.billing.AppActorStoreProduct
import com.appactor.android.billing.AppActorStoreProductRequest
import com.appactor.android.billing.AppActorStorePurchase
import com.appactor.android.billing.AppActorStorePurchaseState
import com.appactor.android.billing.GooglePlayBillingClientBridge
import com.appactor.android.billing.GooglePlayStoreAdapter
import com.appactor.android.cache.AppActorCacheDiskStore
import com.appactor.android.cache.AppActorCustomerCacheStore
import com.appactor.android.cache.AppActorETagManager
import com.appactor.android.cache.AppActorExperimentCacheStore
import com.appactor.android.cache.AppActorOfflineProductCatalogStore
import com.appactor.android.cache.AppActorOfferingsCacheStore
import com.appactor.android.internal.AppActorClock
import com.appactor.android.internal.logging.AppActorLogger
import com.appactor.android.internal.runtime.clearRuntimeTestStorage
import com.appactor.android.managers.AppActorCustomerManager
import com.appactor.android.managers.AppActorExperimentManager
import com.appactor.android.managers.AppActorOfferingsManager
import com.appactor.android.models.AppActorConfiguration
import com.appactor.android.models.AppActorCustomerInfo
import com.appactor.android.models.AppActorEntitlementInfo
import com.appactor.android.models.AppActorError
import com.appactor.android.models.AppActorLogLevel
import com.appactor.android.models.AppActorPricingPhase
import com.appactor.android.models.AppActorProductType
import com.appactor.android.models.AppActorPurchaseResult
import com.appactor.android.models.AppActorSubscriptionInfo
import com.appactor.android.models.AppActorSubscriptionStatus
import com.appactor.android.models.appActorGoogleObfuscatedAccountId
import com.appactor.android.pipeline.AppActorPaymentProcessor
import com.appactor.android.pipeline.AppActorReceiptQueueDrainer
import com.appactor.android.pipeline.AppActorRestoreSyncCoordinator
import com.appactor.android.pipeline.AppActorRetryWakeScheduler
import com.appactor.android.storage.AppActorAtomicJsonPostedLedgerStore
import com.appactor.android.storage.AppActorAtomicJsonReceiptQueueStore
import com.appactor.android.storage.AppActorPlaySnapshotStore
import com.appactor.android.storage.AppActorReceiptQueueItem
import com.appactor.android.storage.AppActorReceiptQueuePhase
import com.appactor.android.storage.AppActorSharedPrefsIdentityStore
import com.google.crypto.tink.subtle.Ed25519Sign
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.util.Base64
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
class AppActorV3SecurityAndSyncTests {

    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        clearRuntimeTestStorage(context)
        AppActorLogger.setLevel(AppActorLogLevel.Info)
    }

    @After
    fun tearDown() {
        AppActorClock.resetForTests()
        AppActorLogger.setLevel(AppActorLogLevel.Info)
    }

    @Test
    fun `entitlement and subscription isActive compute dynamically against calibrated clock`() {
        val fixedNow = 1_800_000_000_000L
        AppActorClock.setClockForTests(provider = { fixedNow }, offsetMillis = 0L)

        val pastEntitlement = AppActorEntitlementInfo(
            identifier = "premium",
            isActive = true,
            expirationDate = Instant.parse("2026-01-01T00:00:00Z"),
        )
        val futureEntitlement = AppActorEntitlementInfo(
            identifier = "pro",
            isActive = true,
            expirationDate = Instant.parse("2099-01-01T00:00:00Z"),
        )
        val lifetimeEntitlement = AppActorEntitlementInfo(
            identifier = "lifetime",
            isActive = true,
            expirationDate = null,
        )
        val pastSubscription = AppActorSubscriptionInfo(
            subscriptionKey = "sub_expired",
            productIdentifier = "com.appactor.pro.monthly",
            isActive = true,
            expiresDate = Instant.parse("2026-01-01T00:00:00Z"),
        )
        val info = AppActorCustomerInfo(
            entitlements = mapOf(
                "premium" to pastEntitlement,
                "pro" to futureEntitlement,
                "lifetime" to lifetimeEntitlement,
            ),
            subscriptions = mapOf("sub_expired" to pastSubscription),
        )

        assertFalse(pastEntitlement.isActive)
        assertFalse(pastSubscription.isActive)
        assertTrue(futureEntitlement.isActive)
        assertTrue(lifetimeEntitlement.isActive)
        assertEquals(setOf("pro", "lifetime"), info.activeEntitlementKeys)
        assertFalse(info.hasActiveEntitlement("premium"))
    }

    @Test
    fun `signature status include verifies statusCode in nonce payload and calibrates clock from Date header`() {
        val keyPair = Ed25519Sign.KeyPair.newKeyPair()
        val signer = Ed25519Sign(keyPair.privateKey)
        val nonce = "nonce-status-123"
        val serverTimestamp = "1750000000"
        val body = """{"ok":true}"""
        val payload = "$nonce\n$serverTimestamp\n200\npk_test\n$body".toByteArray(Charsets.UTF_8)
        val signature = Base64.getEncoder().encodeToString(signer.sign(payload))

        // Device clock is skewed 10 days backwards (~2025-06-05 vs server 2025-06-15).
        AppActorClock.setClockForTests(provider = { 1_749_100_000_000L })

        val result = AppActorResponseSignatureVerifier.verifyWithClockCalibration(
            headers = AppActorResponseSignatureHeaders(
                requestNonce = nonce,
                signature = signature,
                signatureTimestamp = serverTimestamp,
            ),
            body = body,
            sentNonce = nonce,
            apiKey = "pk_test",
            requestPath = "/v1/payment/identify",
            eTag = "",
            requestBinding = null,
            statusCode = 200,
            httpDateHeader = "Sun, 15 Jun 2025 15:06:40 GMT",
            v1PublicKey = keyPair.publicKey,
        )

        assertEquals(AppActorResponseSignatureVerifier.VerificationResult.Success, result)
        assertEquals(1_750_000_000_000L, AppActorClock.currentTimeMillis())

        // Non-empty body on 304 must fail signature check.
        val tampered304 = AppActorResponseSignatureVerifier.verify(
            headers = AppActorResponseSignatureHeaders(
                requestNonce = nonce,
                signature = signature,
                signatureTimestamp = serverTimestamp,
            ),
            body = body,
            sentNonce = nonce,
            apiKey = "pk_test",
            requestPath = "/v1/payment/identify",
            eTag = "",
            v1PublicKey = keyPair.publicKey,
            rootPublicKey = null,
            nowEpochSeconds = 1750000000.0,
            statusCode = 304,
        )
        assertEquals(AppActorResponseSignatureVerifier.VerificationResult.SignatureInvalid, tampered304)
    }

    @Test
    fun `http client sends X-AppActor-Signature-Status include and treats timestamp skew error as transient`() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody("""{"requestId":"r1","appUserId":"u1","customer":{}}""")
            )
            val client = AppActorHttpBackendClient(
                configuration = AppActorConfiguration(
                    context = context,
                    apiKey = "pk_test",
                    appUserId = "u1",
                    baseUrl = server.url("/").toString(),
                    options = AppActorConfiguration.Options(
                        verifyResponseSignatures = false,
                        requireResponseSignatures = false,
                    ),
                ),
                okHttpClient = OkHttpClient(),
            )
            client.identify(AppActorIdentifyRequestDTO(appUserId = "u1"))
            val recorded = server.takeRequest()
            assertEquals("include", recorded.getHeader("X-AppActor-Signature-Status"))
        }
        assertTrue(AppActorError.SignatureTimestampOutOfRange("skewed").isTransient)
    }

    @Test
    fun `verbose is below debug and is forwarded when enabled`() {
        val levels = mutableListOf<String>()
        val previous = AppActorLogger.logHandler
        try {
            AppActorLogger.logHandler = { level, _, _, _ -> levels += level }
            AppActorLogger.setLevel(AppActorLogLevel.Debug)
            AppActorLogger.log(AppActorLogLevel.Verbose, "filtered")
            AppActorLogger.setLevel(AppActorLogLevel.Verbose)
            AppActorLogger.log(AppActorLogLevel.Verbose, "visible")
            AppActorLogger.debug("debug")
            assertEquals(listOf("verbose", "debug"), levels)
        } finally {
            AppActorLogger.logHandler = previous
        }
    }

    @Test
    fun `logger applyOverride accepts Warn and Error levels and subscription statuses include Paused and OnHold`() {
        AppActorLogger.setLevel(AppActorLogLevel.Debug)
        AppActorLogger.applyOverride(AppActorLogLevel.Warn)
        assertEquals(AppActorLogLevel.Warn, AppActorLogger.level)
        AppActorLogger.applyOverride(AppActorLogLevel.Error)
        assertEquals(AppActorLogLevel.Error, AppActorLogger.level)

        assertEquals(AppActorSubscriptionStatus.Paused, AppActorSubscriptionStatus.fromWireValue("paused"))
        assertEquals(AppActorSubscriptionStatus.OnHold, AppActorSubscriptionStatus.fromWireValue("on_hold"))
        assertFalse(AppActorSubscriptionStatus.Paused.isEntitled)
        assertFalse(AppActorSubscriptionStatus.OnHold.isEntitled)
    }

    @Test
    fun `queryActivePurchases preserves unambiguous basePlanId for subscriptions`() = runBlocking {
        val mockBillingClient = mockk<AppActorGoogleBillingClient>(relaxed = true)
        coEvery { mockBillingClient.queryPurchases(AppActorProductType.Subscription) } returns listOf(
            AppActorBillingPurchasePayload(
                products = listOf("com.appactor.single"),
                productType = AppActorProductType.Subscription,
                purchaseToken = "tok_single_plan",
                purchaseTimeMillis = 1_710_000_000_000,
                purchaseState = AppActorStorePurchaseState.Purchased,
                isAcknowledged = true,
            )
        )
        coEvery { mockBillingClient.queryPurchases(AppActorProductType.NonConsumable) } returns emptyList()
        coEvery { mockBillingClient.queryProductDetails(any()) } returns listOf(
            AppActorBillingProductDetailsPayload(
                productId = "com.appactor.single",
                productType = AppActorProductType.Subscription,
                subscriptionOffers = listOf(
                    AppActorBillingSubscriptionOfferPayload(
                        basePlanId = "only_plan",
                        offerToken = "offer_tok",
                        pricingPhases = listOf(AppActorPricingPhase(priceAmountMicros = 4_990_000, currencyCode = "USD")),
                    )
                ),
            )
        )

        val adapter = GooglePlayStoreAdapter(context, mockBillingClient)
        val purchases = adapter.queryActivePurchases()

        assertEquals("only_plan", purchases.single().basePlanId)
    }

    @Test
    fun `dead lettered consumable never calls consumePurchase and unsigned 4xx stays retryable`() = runBlocking {
        val queueStore = AppActorAtomicJsonReceiptQueueStore(context)
        val storeAdapter = mockk<AppActorStoreAdapter>(relaxed = true)
        val backendClient = mockk<AppActorBackendClient>(relaxed = true)
        val customerManager = mockk<AppActorCustomerManager>(relaxed = true)
        val identityStore = mockk<AppActorSharedPrefsIdentityStore>(relaxed = true)
        every { identityStore.currentAppUserId } returns "user_1"

        val drainer = AppActorReceiptQueueDrainer(
            backendClient = backendClient,
            storeAdapter = storeAdapter,
            queueStore = queueStore,
            customerManager = customerManager,
            identityStore = identityStore,
            offlineCustomerInfoBuilder = com.appactor.android.pipeline.AppActorOfflineCustomerInfoBuilder(
                AppActorConfiguration(
                    context = context,
                    apiKey = "pk_test",
                    options = AppActorConfiguration.Options(
                        verifyResponseSignatures = false,
                        requireResponseSignatures = false,
                    ),
                )
            ),
            onPipelineEvent = {},
            dateProviderMillis = { System.currentTimeMillis() },
            ensureProductEntitlements = { emptyMap() },
            normalizeQueueItemForPosting = { item, _ -> item },
            isPurchasePosted = { false },
            markPurchasePosted = {},
            finalizePostedPurchase = { true },
            resolveDeferredPurchaseCallbackIfNeeded = { _, _, _, _ -> null },
            scheduleNextRetryWake = {},
        )

        val item = AppActorReceiptQueueItem(
            key = "key_consumable_1",
            appUserId = "user_1",
            packageName = "com.appactor.test",
            environment = "production",
            productId = "coins_100",
            productType = "consumable",
            purchaseToken = "tok_coins",
            purchaseTime = "1710000000000",
            purchaseState = "PURCHASED",
            sourceIntent = "purchase",
            idempotencyKey = "idem_1",
            phase = AppActorReceiptQueuePhase.Posting,
            nextRetryAtMillis = 0L,
            createdAtMillis = 1_000L,
            lastUpdatedAtMillis = 1_000L,
        )
        queueStore.upsert(item)

        // Unsigned 403 from Cloudflare/WAF stays retryable instead of dead-lettering or consuming.
        coEvery { backendClient.postGoogleReceipt(any()) } throws AppActorBackendException.Http(
            statusCode = 403,
            signatureVerified = false,
        )
        drainer.processClaimedItem(item, emptyMap())

        val storedAfter403 = requireNotNull(queueStore.get(item.key))
        assertEquals(AppActorReceiptQueuePhase.NeedsPost, storedAfter403.phase)
        coVerify(exactly = 0) { storeAdapter.consumePurchase(any()) }
        coVerify(exactly = 0) { storeAdapter.acknowledgePurchase(any()) }
    }

    @Test
    fun `webhookless sync detects orderId renewal and vanished subscription with authoritativeSnapshot`() = runBlocking {
        val snapshotStore = AppActorPlaySnapshotStore(context)
        val queueStore = AppActorAtomicJsonReceiptQueueStore(context)
        val backendClient = mockk<AppActorBackendClient>(relaxed = true)
        val storeAdapter = mockk<AppActorStoreAdapter>(relaxed = true)
        val customerManager = mockk<AppActorCustomerManager>(relaxed = true)
        val identityStore = AppActorSharedPrefsIdentityStore(context).apply { setAppUserId("user_sync_1") }

        val eTagManager = AppActorETagManager(
            AppActorCacheDiskStore(context, File(context.cacheDir, "tests/sync-${UUID.randomUUID()}")),
            responseVerificationEnabled = false,
        )
        val receiptDrainer = AppActorReceiptQueueDrainer(
            backendClient = backendClient,
            storeAdapter = storeAdapter,
            queueStore = queueStore,
            customerManager = customerManager,
            identityStore = identityStore,
            offlineCustomerInfoBuilder = com.appactor.android.pipeline.AppActorOfflineCustomerInfoBuilder(
                AppActorConfiguration(
                    context = context,
                    apiKey = "pk_test",
                    options = AppActorConfiguration.Options(
                        verifyResponseSignatures = false,
                        requireResponseSignatures = false,
                    ),
                )
            ),
            onPipelineEvent = {},
            dateProviderMillis = { System.currentTimeMillis() },
            ensureProductEntitlements = { emptyMap() },
            normalizeQueueItemForPosting = { item, _ -> item },
            isPurchasePosted = { false },
            markPurchasePosted = {},
            finalizePostedPurchase = { true },
            resolveDeferredPurchaseCallbackIfNeeded = { _, _, _, _ -> null },
            scheduleNextRetryWake = {},
        )
        val coordinator = AppActorRestoreSyncCoordinator(
            backendClient = backendClient,
            storeAdapter = storeAdapter,
            queueStore = queueStore,
            customerManager = customerManager,
            identityStore = identityStore,
            receiptQueueDrainer = receiptDrainer,
            dateProviderMillis = { System.currentTimeMillis() },
            ensureProductEntitlements = { emptyMap() },
            enqueueAndProcess = { _, _, _, _, _ -> com.appactor.android.pipeline.ProcessingOutcome.Queued },
            normalizePurchaseForPosting = { it },
            resolveUnknownOneTimePurchase = { p, _ -> p },
            consumePendingPurchaseUpdateContext = { null },
            resolveDeferredPurchaseCallbackIfNeeded = { _, _, _, _ -> null },
            markPurchasePosted = {},
            finalizePostedPurchase = { true },
            makeQueueItem = { p, u, s -> error("unused") },
            queueItemForIncomingPurchase = { it },
            playSnapshotStore = snapshotStore,
        )

        val initialPurchase = AppActorStorePurchase(
            productId = "com.appactor.pro.monthly",
            productType = AppActorProductType.Subscription,
            purchaseToken = "tok_sub_1",
            orderId = "GPA.0001..0",
            purchaseTimeMillis = 1_710_000_000_000L,
            purchaseState = AppActorStorePurchaseState.Purchased,
            basePlanId = "monthly001",
            isAcknowledged = true,
            isAutoRenewing = true,
            obfuscatedAccountId = appActorGoogleObfuscatedAccountId("user_sync_1"),
        )
        snapshotStore.saveSnapshot("user_sync_1", listOf(initialPurchase))

        coEvery { backendClient.postGoogleSync(any()) } returns AppActorBackendHttpResponse(
            body = AppActorGoogleSyncResponseDTO(
                appUserId = "user_sync_1",
                customer = AppActorCustomerDTO(),
                syncedCount = 1,
                requestId = "req_sync_1",
            ),
            statusCode = 200,
            requestId = "req_sync_1",
            signatureVerified = true,
        )

        // Renewal updates orderId on acknowledged purchase -> must sync!
        coEvery { storeAdapter.queryActivePurchases() } returns listOf(
            initialPurchase.copy(orderId = "GPA.0001..1")
        )
        coordinator.syncLifecyclePurchasesAssumingLocked(
            appUserIdOverride = "user_sync_1",
            trigger = AppActorRestoreSyncCoordinator.LifecycleSyncTrigger.Launch,
        )
        coVerify(exactly = 1) {
            backendClient.postGoogleSync(match { it.purchases.single().orderId == "GPA.0001..1" })
        }

        // Subscription vanishes from Play -> sends authoritativeSnapshot = true with empty purchases!
        coEvery { storeAdapter.queryActivePurchases() } returns emptyList()
        coordinator.syncLifecyclePurchasesAssumingLocked(
            appUserIdOverride = "user_sync_1",
            trigger = AppActorRestoreSyncCoordinator.LifecycleSyncTrigger.Launch,
        )
        coVerify(exactly = 1) {
            backendClient.postGoogleSync(match { it.authoritativeSnapshot == true && it.purchases.isEmpty() })
        }
    }

    @Test
    fun `late onPurchasesUpdated after bridge shutdown does not throw`() {
        var capturedListener: PurchasesUpdatedListener? = null
        val billingClient = mockk<BillingClient>(relaxed = true)
        val bridge = GooglePlayBillingClientBridge(
            context = context,
            billingClientFactory = { _, listener ->
                capturedListener = listener
                billingClient
            },
        )

        bridge.shutdown()

        val latePurchase = mockk<Purchase>(relaxed = true)
        every { latePurchase.products } returns listOf("com.appactor.pro.monthly")
        every { latePurchase.purchaseToken } returns "tok_late_after_shutdown"
        every { latePurchase.pendingPurchaseUpdate } returns null

        val okResult = BillingResult.newBuilder()
            .setResponseCode(BillingClient.BillingResponseCode.OK)
            .build()

        requireNotNull(capturedListener).onPurchasesUpdated(okResult, listOf(latePurchase))
    }

    @Test
    fun `offerings suppress holdouts and report only the alphabetically first override on active reads`() = runBlocking {
        val backendClient = mockk<AppActorBackendClient>(relaxed = true)
        val storeAdapter = mockk<AppActorStoreAdapter>(relaxed = true)
        val cacheDir = File(context.cacheDir, "tests/offerings-${UUID.randomUUID()}")
        val eTagManager = AppActorETagManager(AppActorCacheDiskStore(context, cacheDir), responseVerificationEnabled = false)
        val cacheStore = AppActorOfferingsCacheStore(eTagManager)
        val offlineCatalogStore = AppActorOfflineProductCatalogStore(eTagManager)

        val defaultOffering = AppActorOfferingDTO(
            id = "off_default",
            lookupKey = "default_paywall",
            displayName = "Default",
            isCurrent = true,
            packages = listOf(
                AppActorPackageDTO(
                    id = "pkg_default_monthly",
                    packageType = "monthly",
                    lookupKey = "monthly",
                    products = listOf(
                        AppActorProductReferenceDTO(
                            store = "play_store",
                            productId = "com.appactor.pro.monthly",
                            basePlanId = "monthly001",
                        )
                    ),
                )
            ),
        )
        val experimentOffering = AppActorOfferingDTO(
            id = "off_exp",
            lookupKey = "exp_paywall",
            displayName = "Experiment",
            isCurrent = false,
            packages = listOf(
                AppActorPackageDTO(
                    id = "pkg_exp_annual",
                    packageType = "annual",
                    lookupKey = "annual",
                    products = listOf(
                        AppActorProductReferenceDTO(
                            store = "play_store",
                            productId = "com.appactor.pro.annual",
                            basePlanId = "annual001",
                        )
                    ),
                )
            ),
        )
        coEvery { backendClient.getOfferings(any()) } returns AppActorBackendHttpResponse(
            body = AppActorOfferingsEnvelopeDTO(
                data = AppActorOfferingsPayloadDTO(
                    currentOffering = defaultOffering,
                    offerings = listOf(defaultOffering, experimentOffering),
                    productEntitlements = mapOf("monthly" to listOf("premium")),
                ),
                requestId = "req_off_1",
            ),
            statusCode = 200,
            requestId = "req_off_1",
            signatureVerified = true,
        )
        coEvery { storeAdapter.queryProductDetails(any()) } answers {
            val requests = firstArg<List<AppActorStoreProductRequest>>()
            requests.map { request ->
                AppActorStoreProduct(
                    productId = request.productId,
                    productType = request.productType,
                    basePlanId = request.basePlanId,
                    offerId = request.offerId,
                    localizedPrice = "$9.99",
                    priceAmountMicros = 9_990_000L,
                    currencyCode = "USD",
                    title = request.productId,
                    description = request.productId,
                    sourceRequest = request,
                )
            }
        }

        val experiments = AppActorExperimentManager(
            backendClient, AppActorExperimentCacheStore(eTagManager), { "1" }, { "TR" },
            backgroundScope = CoroutineScope(Dispatchers.Unconfined),
        )
        fun assignment(key: String, id: String, holdout: Boolean = false) = """
            "$key": {
                "inExperiment":true, "assignedAt":"now",
                "experiment":{"id":"$key","key":"$key","exposureMode":"explicit","shouldReportExposure":true},
                "variant":{"id":"v","key":"v","payload":{},"isHoldout":$holdout,
                    "target":{"type":"offering","offeringId":"$id"}}
            }
        """
        suspend fun evaluate(vararg assignments: String) {
            val body = AppActorBackendJson.instance.decodeFromString<AppActorExperimentsEvaluateEnvelopeDTO>(
                """{"data":{"assignments":{${assignments.joinToString()}}}}""",
            )
            coEvery { backendClient.postExperimentsEvaluate(any(), any(), any()) } returns AppActorBackendHttpResponse(body, 200)
            experiments.refresh("user")
        }
        val reports = mutableListOf<String>()
        coEvery { backendClient.postExperimentExposure(any(), any(), any()) } answers {
            reports += arg<AppActorExperimentExposureRequestDTO>(1).experimentId
            AppActorBackendHttpResponse(AppActorExperimentExposureEnvelopeDTO(accepted = true), 200)
        }
        val manager = AppActorOfferingsManager(
            backendClient = backendClient,
            cacheStore = cacheStore,
            offlineProductCatalogStore = offlineCatalogStore,
            storeAdapter = storeAdapter,
            offeringOverrideProvider = { experiments.activeOfferingOverride("user") },
            onOfferingOverrideApplied = { experiments.reportOfferingOverrideExposureIfNeeded("user", it) },
        )

        val baseline = manager.getOfferings()
        assertEquals("default_paywall", baseline.current?.offeringKey)
        val first = assignment("alpha", "off_exp")
        val last = assignment("zulu", "off_default")
        evaluate(first, assignment("holdout", "off_default", holdout = true))
        val suppressed = manager.getOfferings()
        assertNull(suppressed.current)
        assertTrue(suppressed.all.isEmpty())
        assertEquals(mapOf("monthly" to listOf("premium")), suppressed.productEntitlements)
        assertEquals(baseline.verification, suppressed.verification)
        assertEquals(suppressed, manager.cached())
        assertTrue(reports.isEmpty())

        evaluate(last, assignment("beta", "off_exp"), first)
        assertEquals("exp_paywall", manager.cached()?.current?.offeringKey)
        assertTrue(reports.isEmpty())
        val overridden = manager.getOfferings()
        assertEquals(setOf("default_paywall", "exp_paywall"), overridden.all.keys)
        assertEquals("exp_paywall", overridden.current?.offeringKey)
        manager.getOfferings()
        assertEquals(listOf("alpha"), reports)
    }

    @Test
    fun `queryActivePurchases never mislabels multi-plan subscription even when one plan is in resolvedProductsByKey`() = runBlocking {
        val mockBillingClient = mockk<AppActorGoogleBillingClient>(relaxed = true)
        val fullDetails = AppActorBillingProductDetailsPayload(
            productId = "com.appactor.multi",
            productType = AppActorProductType.Subscription,
            subscriptionOffers = listOf(
                AppActorBillingSubscriptionOfferPayload(
                    basePlanId = "monthly",
                    offerToken = "tok_monthly",
                    pricingPhases = listOf(AppActorPricingPhase(priceAmountMicros = 4_990_000, currencyCode = "USD")),
                ),
                AppActorBillingSubscriptionOfferPayload(
                    basePlanId = "annual",
                    offerToken = "tok_annual",
                    pricingPhases = listOf(AppActorPricingPhase(priceAmountMicros = 39_990_000, currencyCode = "USD")),
                ),
            ),
        )
        coEvery { mockBillingClient.queryProductDetails(any()) } returns listOf(fullDetails)
        coEvery { mockBillingClient.queryPurchases(AppActorProductType.Subscription) } returns listOf(
            AppActorBillingPurchasePayload(
                products = listOf("com.appactor.multi"),
                productType = AppActorProductType.Subscription,
                purchaseToken = "tok_unrecorded_annual",
                purchaseTimeMillis = 1_710_000_000_000,
                purchaseState = AppActorStorePurchaseState.Purchased,
                isAcknowledged = true,
            )
        )
        coEvery { mockBillingClient.queryPurchases(AppActorProductType.NonConsumable) } returns emptyList()

        val adapter = GooglePlayStoreAdapter(context, mockBillingClient)
        // Populate resolvedProductsByKey with ONLY one plan ("monthly"), mimicking partial offering config.
        adapter.queryProductDetails(
            listOf(
                AppActorStoreProductRequest(
                    productId = "com.appactor.multi",
                    productType = AppActorProductType.Subscription,
                    basePlanId = "monthly",
                )
            )
        )

        val purchases = adapter.queryActivePurchases()
        assertNull(purchases.single().basePlanId)
    }

    @Test
    fun `syncLifecyclePurchasesAssumingLocked never sets vanishedSubExists when queued active subscription is present`() = runBlocking {
        val snapshotStore = AppActorPlaySnapshotStore(context)
        val queueStore = AppActorAtomicJsonReceiptQueueStore(context)
        val backendClient = mockk<AppActorBackendClient>(relaxed = true)
        val storeAdapter = mockk<AppActorStoreAdapter>(relaxed = true)
        val customerManager = mockk<AppActorCustomerManager>(relaxed = true)
        val identityStore = AppActorSharedPrefsIdentityStore(context).apply { setAppUserId("user_queued_sync") }

        val offlineBuilder = com.appactor.android.pipeline.AppActorOfflineCustomerInfoBuilder(
            AppActorConfiguration(
                context = context,
                apiKey = "pk_test",
                options = AppActorConfiguration.Options(
                    verifyResponseSignatures = false,
                    requireResponseSignatures = false,
                ),
            )
        )
        val receiptDrainer = AppActorReceiptQueueDrainer(
            backendClient = backendClient,
            storeAdapter = storeAdapter,
            queueStore = queueStore,
            customerManager = customerManager,
            identityStore = identityStore,
            offlineCustomerInfoBuilder = offlineBuilder,
            onPipelineEvent = {},
            dateProviderMillis = { System.currentTimeMillis() },
            ensureProductEntitlements = { emptyMap() },
            normalizeQueueItemForPosting = { item, _ -> item },
            isPurchasePosted = { false },
            markPurchasePosted = {},
            finalizePostedPurchase = { true },
            resolveDeferredPurchaseCallbackIfNeeded = { _, _, _, _ -> null },
            scheduleNextRetryWake = {},
        )
        val coordinator = AppActorRestoreSyncCoordinator(
            backendClient = backendClient,
            storeAdapter = storeAdapter,
            queueStore = queueStore,
            customerManager = customerManager,
            identityStore = identityStore,
            receiptQueueDrainer = receiptDrainer,
            dateProviderMillis = { System.currentTimeMillis() },
            ensureProductEntitlements = { emptyMap() },
            enqueueAndProcess = { _, _, _, _, _ -> com.appactor.android.pipeline.ProcessingOutcome.Queued },
            normalizePurchaseForPosting = { it },
            resolveUnknownOneTimePurchase = { p, _ -> p },
            consumePendingPurchaseUpdateContext = { null },
            resolveDeferredPurchaseCallbackIfNeeded = { _, _, _, _ -> null },
            markPurchasePosted = {},
            finalizePostedPurchase = { true },
            makeQueueItem = { _, _, _ -> error("unused") },
            queueItemForIncomingPurchase = { it },
            playSnapshotStore = snapshotStore,
        )

        val activeSub = AppActorStorePurchase(
            productId = "com.appactor.pro.monthly",
            productType = AppActorProductType.Subscription,
            purchaseToken = "tok_queued_sub",
            orderId = "GPA.0002..0",
            purchaseTimeMillis = 1_710_000_000_000L,
            purchaseState = AppActorStorePurchaseState.Purchased,
            basePlanId = "monthly001",
            isAcknowledged = true,
            isAutoRenewing = true,
            obfuscatedAccountId = appActorGoogleObfuscatedAccountId("user_queued_sync"),
        )
        snapshotStore.saveSnapshot("user_queued_sync", listOf(activeSub))
        // Dead-lettered item causes sync to handle activeSub individually and return Queued.
        queueStore.upsert(
            AppActorReceiptQueueItem(
                key = "dl_queued_sub",
                appUserId = "user_queued_sync",
                packageName = "com.appactor.test",
                environment = "production",
                productId = "com.appactor.pro.monthly",
                productType = "subscription",
                purchaseToken = "tok_queued_sub",
                purchaseTime = "1710000000000",
                purchaseState = "PURCHASED",
                sourceIntent = "sync",
                idempotencyKey = "idem_dl_1",
                phase = AppActorReceiptQueuePhase.DeadLettered,
                nextRetryAtMillis = 0L,
                createdAtMillis = 1_000L,
                lastUpdatedAtMillis = 1_000L,
            )
        )
        coEvery { storeAdapter.queryActivePurchases() } returns listOf(activeSub)

        coordinator.syncLifecyclePurchasesAssumingLocked(
            appUserIdOverride = "user_queued_sync",
            trigger = AppActorRestoreSyncCoordinator.LifecycleSyncTrigger.Foreground,
        )

        coVerify(exactly = 0) {
            backendClient.postGoogleSync(match { it.authoritativeSnapshot == true })
        }
    }

    @Test
    fun `retryWakeScheduler skips JobScheduler sync during active OS job drain and schedules afterwards`() {
        val queueStore = AppActorAtomicJsonReceiptQueueStore(context)
        queueStore.upsert(
            AppActorReceiptQueueItem(
                key = "key_wake_1",
                appUserId = "user_wake",
                packageName = "com.appactor.test",
                environment = "production",
                productId = "com.appactor.pro.monthly",
                productType = "subscription",
                purchaseToken = "tok_wake_1",
                purchaseTime = "1710000000000",
                purchaseState = "PURCHASED",
                sourceIntent = "purchase",
                idempotencyKey = "idem_wake_1",
                phase = AppActorReceiptQueuePhase.NeedsPost,
                nextRetryAtMillis = 10_000L,
                createdAtMillis = 1_000L,
                lastUpdatedAtMillis = 1_000L,
            )
        )
        val mockJobScheduler = mockk<JobScheduler>(relaxed = true)
        val mockContext = mockk<Context>(relaxed = true)
        every { mockContext.applicationContext } returns mockContext
        every { mockContext.packageName } returns context.packageName
        every { mockContext.getSystemService(Context.JOB_SCHEDULER_SERVICE) } returns mockJobScheduler
        every { mockContext.getSystemService(Context.CONNECTIVITY_SERVICE) } returns null

        val testScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val scheduler = AppActorRetryWakeScheduler(
            queueStore = queueStore,
            backgroundScope = testScope,
            dateProviderMillis = { 2_000L },
            activeRateLimitCooldown = { null },
            runDrainUnderPipelineLock = {},
            context = mockContext,
        )

        try {
            scheduler.beginOsJobDrain()
            scheduler.scheduleNextRetryWake()
            verify(exactly = 0) { mockJobScheduler.schedule(any()) }
            verify(exactly = 0) { mockJobScheduler.cancel(any()) }

            scheduler.endOsJobDrain(reschedule = true)
            verify(exactly = 1) { mockJobScheduler.schedule(any()) }
        } finally {
            scheduler.shutdown()
            testScope.cancel()
        }
    }

    @Test
    fun `dead letter without shouldAcknowledge leaves finishedOnDevice false and consumes when revived`() = runBlocking {
        val queueStore = AppActorAtomicJsonReceiptQueueStore(context)
        val storeAdapter = mockk<AppActorStoreAdapter>(relaxed = true)
        val backendClient = mockk<AppActorBackendClient>(relaxed = true)
        val customerManager = mockk<AppActorCustomerManager>(relaxed = true)
        val identityStore = mockk<AppActorSharedPrefsIdentityStore>(relaxed = true)
        every { identityStore.currentAppUserId } returns "user_revive_1"
        coEvery { customerManager.cachedInfo("user_revive_1") } returns AppActorCustomerInfo(appUserId = "user_revive_1")

        val drainer = AppActorReceiptQueueDrainer(
            backendClient = backendClient,
            storeAdapter = storeAdapter,
            queueStore = queueStore,
            customerManager = customerManager,
            identityStore = identityStore,
            offlineCustomerInfoBuilder = com.appactor.android.pipeline.AppActorOfflineCustomerInfoBuilder(
                AppActorConfiguration(
                    context = context,
                    apiKey = "pk_test",
                    options = AppActorConfiguration.Options(
                        verifyResponseSignatures = false,
                        requireResponseSignatures = false,
                    ),
                )
            ),
            onPipelineEvent = {},
            dateProviderMillis = { System.currentTimeMillis() },
            ensureProductEntitlements = { emptyMap() },
            normalizeQueueItemForPosting = { item, _ -> item },
            isPurchasePosted = { false },
            markPurchasePosted = {},
            finalizePostedPurchase = { finishItem ->
                if (finishItem.finishedOnDevice) {
                    true
                } else {
                    if (finishItem.shouldConsume) {
                        storeAdapter.consumePurchase(finishItem.purchaseToken)
                    } else if (finishItem.shouldAcknowledge && !finishItem.isAcknowledged) {
                        storeAdapter.acknowledgePurchase(finishItem.purchaseToken)
                    }
                    true
                }
            },
            resolveDeferredPurchaseCallbackIfNeeded = { _, _, _, _ -> null },
            scheduleNextRetryWake = {},
        )

        val item = AppActorReceiptQueueItem(
            key = "key_consumable_revive",
            appUserId = "user_revive_1",
            packageName = "com.appactor.test",
            environment = "production",
            productId = "coins_500",
            productType = "consumable",
            purchaseToken = "tok_coins_revive",
            purchaseTime = "1710000000000",
            purchaseState = "PURCHASED",
            sourceIntent = "purchase",
            idempotencyKey = "idem_revive_1",
            phase = AppActorReceiptQueuePhase.Posting,
            nextRetryAtMillis = 0L,
            createdAtMillis = 1_000L,
            lastUpdatedAtMillis = 1_000L,
        )
        queueStore.upsert(item)

        coEvery { backendClient.postGoogleReceipt(any()) } returns AppActorBackendHttpResponse(
            body = AppActorGoogleReceiptResponseDTO(
                status = "permanent_error",
                requestId = "req_perm_1",
                error = AppActorBackendErrorDTO(code = "UNSUPPORTED_CONFIG", message = "Missing config"),
                acknowledgePurchase = false,
                consumePurchase = false,
            ),
            statusCode = 200,
            requestId = "req_perm_1",
            signatureVerified = true,
        )
        drainer.processClaimedItem(item, emptyMap())

        val deadLettered = requireNotNull(queueStore.get(item.key))
        assertEquals(AppActorReceiptQueuePhase.DeadLettered, deadLettered.phase)
        assertFalse(deadLettered.finishedOnDevice)
        assertTrue(deadLettered.lastError?.contains("not finalized locally") == true)
        coVerify(exactly = 0) { storeAdapter.consumePurchase(any()) }
        coVerify(exactly = 0) { storeAdapter.acknowledgePurchase(any()) }

        // Revive dead letter after backend fix; backend confirms delivery with consumePurchase = true.
        val revived = deadLettered.copy(phase = AppActorReceiptQueuePhase.Posting)
        queueStore.upsert(revived)
        coEvery { backendClient.postGoogleReceipt(any()) } returns AppActorBackendHttpResponse(
            body = AppActorGoogleReceiptResponseDTO(
                status = "ok",
                requestId = "req_ok_revive",
                customer = AppActorCustomerDTO(),
                acknowledgePurchase = true,
                consumePurchase = true,
            ),
            statusCode = 200,
            requestId = "req_ok_revive",
            signatureVerified = true,
        )
        drainer.processClaimedItem(revived, emptyMap())

        coVerify(exactly = 1) { storeAdapter.consumePurchase("tok_coins_revive") }
    }

    @Test
    fun `syncLifecyclePurchasesAssumingLocked preserves vanished snapshot when postGoogleSync returns retryable_error`() = runBlocking {
        var now = 1_710_000_000_000L
        val snapshotStore = AppActorPlaySnapshotStore(context)
        val queueStore = AppActorAtomicJsonReceiptQueueStore(context)
        val backendClient = mockk<AppActorBackendClient>(relaxed = true)
        val storeAdapter = mockk<AppActorStoreAdapter>(relaxed = true)
        val customerManager = mockk<AppActorCustomerManager>(relaxed = true)
        val identityStore = AppActorSharedPrefsIdentityStore(context).apply { setAppUserId("user_retry_sync") }

        val offlineBuilder = com.appactor.android.pipeline.AppActorOfflineCustomerInfoBuilder(
            AppActorConfiguration(
                context = context,
                apiKey = "pk_test",
                options = AppActorConfiguration.Options(
                    verifyResponseSignatures = false,
                    requireResponseSignatures = false,
                ),
            )
        )
        val receiptDrainer = AppActorReceiptQueueDrainer(
            backendClient = backendClient,
            storeAdapter = storeAdapter,
            queueStore = queueStore,
            customerManager = customerManager,
            identityStore = identityStore,
            offlineCustomerInfoBuilder = offlineBuilder,
            onPipelineEvent = {},
            dateProviderMillis = { now },
            ensureProductEntitlements = { emptyMap() },
            normalizeQueueItemForPosting = { item, _ -> item },
            isPurchasePosted = { false },
            markPurchasePosted = {},
            finalizePostedPurchase = { true },
            resolveDeferredPurchaseCallbackIfNeeded = { _, _, _, _ -> null },
            scheduleNextRetryWake = {},
        )
        val coordinator = AppActorRestoreSyncCoordinator(
            backendClient = backendClient,
            storeAdapter = storeAdapter,
            queueStore = queueStore,
            customerManager = customerManager,
            identityStore = identityStore,
            receiptQueueDrainer = receiptDrainer,
            dateProviderMillis = { now },
            ensureProductEntitlements = { emptyMap() },
            enqueueAndProcess = { _, _, _, _, _ -> com.appactor.android.pipeline.ProcessingOutcome.Queued },
            normalizePurchaseForPosting = { it },
            resolveUnknownOneTimePurchase = { p, _ -> p },
            consumePendingPurchaseUpdateContext = { null },
            resolveDeferredPurchaseCallbackIfNeeded = { _, _, _, _ -> null },
            markPurchasePosted = {},
            finalizePostedPurchase = { true },
            makeQueueItem = { p, u, s ->
                AppActorReceiptQueueItem(
                    key = "q_${p.purchaseToken}",
                    appUserId = u ?: "user_retry_sync",
                    packageName = "com.appactor.test",
                    environment = "production",
                    productId = p.productId,
                    productType = p.productType.wireValue,
                    purchaseToken = p.purchaseToken,
                    purchaseTime = p.purchaseTimeMillis.toString(),
                    purchaseState = "PURCHASED",
                    sourceIntent = s,
                    idempotencyKey = "idem_${p.purchaseToken}",
                    phase = AppActorReceiptQueuePhase.NeedsPost,
                    nextRetryAtMillis = 0L,
                    createdAtMillis = 1_000L,
                    lastUpdatedAtMillis = 1_000L,
                )
            },
            queueItemForIncomingPurchase = { it },
            playSnapshotStore = snapshotStore,
        )

        val subA = AppActorStorePurchase(
            productId = "com.appactor.pro.monthly",
            productType = AppActorProductType.Subscription,
            purchaseToken = "tok_sub_vanished_a",
            orderId = "GPA.A..0",
            purchaseTimeMillis = 1_710_000_000_000L,
            purchaseState = AppActorStorePurchaseState.Purchased,
            basePlanId = "monthly001",
            isAcknowledged = true,
            isAutoRenewing = true,
            obfuscatedAccountId = appActorGoogleObfuscatedAccountId("user_retry_sync"),
        )
        val subB = subA.copy(
            productId = "com.appactor.pro.annual",
            purchaseToken = "tok_sub_kept_b",
            orderId = "GPA.B..0",
            basePlanId = "annual001",
        )
        snapshotStore.saveSnapshot("user_retry_sync", listOf(subA, subB))
        coEvery { storeAdapter.queryActivePurchases() } returns listOf(subB)

        // Backend returns HTTP 200 with Loop-1 retryable_error on subB (so absent-token reconciliation was skipped).
        coEvery { backendClient.postGoogleSync(any()) } returns AppActorBackendHttpResponse(
            body = AppActorGoogleSyncResponseDTO(
                appUserId = "user_retry_sync",
                customer = AppActorCustomerDTO(),
                syncedCount = 0,
                results = listOf(
                    AppActorGoogleBatchResultDTO(
                        purchaseToken = "tok_sub_kept_b",
                        productId = "com.appactor.pro.annual",
                        basePlanId = "annual001",
                        status = "retryable_error",
                    )
                ),
                requestId = "req_sync_retryable",
            ),
            statusCode = 200,
            requestId = "req_sync_retryable",
            signatureVerified = true,
        )
        coordinator.syncLifecyclePurchasesAssumingLocked(
            appUserIdOverride = "user_retry_sync",
            trigger = AppActorRestoreSyncCoordinator.LifecycleSyncTrigger.Foreground,
        )
        // Vanished subA must STILL remain in snapshotStore for the next authoritative retry.
        assertTrue(snapshotStore.loadSnapshot("user_retry_sync")?.entries?.containsKey("tok_sub_vanished_a") == true)

        coordinator.syncLifecyclePurchasesAssumingLocked(
            appUserIdOverride = "user_retry_sync",
            trigger = AppActorRestoreSyncCoordinator.LifecycleSyncTrigger.Foreground,
        )
        coVerify(exactly = 1) { backendClient.postGoogleSync(any()) }
        now += 60_001L

        // Next sync succeeds -> authoritativeSnapshot = true still fires cleanly and removes subA.
        coEvery { backendClient.postGoogleSync(any()) } returns AppActorBackendHttpResponse(
            body = AppActorGoogleSyncResponseDTO(
                appUserId = "user_retry_sync",
                customer = AppActorCustomerDTO(),
                syncedCount = 1,
                results = listOf(
                    AppActorGoogleBatchResultDTO(
                        purchaseToken = "tok_sub_kept_b",
                        productId = "com.appactor.pro.annual",
                        basePlanId = "annual001",
                        status = "synced",
                    )
                ),
                requestId = "req_sync_ok",
            ),
            statusCode = 200,
            requestId = "req_sync_ok",
            signatureVerified = true,
        )
        coordinator.syncLifecyclePurchasesAssumingLocked(
            appUserIdOverride = "user_retry_sync",
            trigger = AppActorRestoreSyncCoordinator.LifecycleSyncTrigger.Foreground,
        )
        coVerify(exactly = 2) {
            backendClient.postGoogleSync(match { it.authoritativeSnapshot == true })
        }
        assertFalse(snapshotStore.loadSnapshot("user_retry_sync")?.entries?.containsKey("tok_sub_vanished_a") == true)
    }

    @Test
    fun `billing bridge executeWhenReady and queued drain fail promptly on shutdown without hanging`() = runBlocking {
        val billingClient = mockk<BillingClient>(relaxed = true)
        every { billingClient.isReady } returns false

        // Case 1: calling queryPurchases after shutdown fails promptly without queuing forever.
        val bridgePostShutdown = GooglePlayBillingClientBridge(
            context = context,
            billingClientFactory = { _, _ -> billingClient },
        )
        bridgePostShutdown.shutdown()
        val postError = runCatching {
            withTimeout(1_000L) {
                bridgePostShutdown.queryPurchases(AppActorProductType.Subscription)
            }
        }.exceptionOrNull()
        assertNotNull(postError)
        assertTrue(postError is AppActorError.Unknown)

        // Case 2: queued request racing with shutdown while startConnection is unresolved fails promptly.
        val bridgeInFlight = GooglePlayBillingClientBridge(
            context = context,
            billingClientFactory = { _, _ -> billingClient },
        )
        val pendingCall = async {
            runCatching {
                bridgeInFlight.queryPurchases(AppActorProductType.Subscription)
            }.exceptionOrNull()
        }
        yield()
        bridgeInFlight.shutdown()
        val inFlightError = withTimeout(1_000L) { pendingCall.await() }
        assertNotNull(inFlightError)
    }
}
