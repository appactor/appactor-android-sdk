package com.appactor.android.api

import android.app.Activity
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.appactor.android.backend.client.AppActorBackendJson
import com.appactor.android.backend.dto.AppActorGoogleReceiptRequestDTO
import com.appactor.android.billing.AppActorStoreAdapter
import com.appactor.android.billing.AppActorStoreProduct
import com.appactor.android.billing.AppActorStoreProductRequest
import com.appactor.android.billing.AppActorStorePurchase
import com.appactor.android.billing.AppActorStorePurchaseHistoryRecord
import com.appactor.android.billing.AppActorStorePurchaseLaunchResult
import com.appactor.android.billing.AppActorStorePurchaseState
import com.appactor.android.models.AppActorConfiguration
import com.appactor.android.models.AppActorError
import com.appactor.android.models.AppActorPackage
import com.appactor.android.models.AppActorPackageType
import com.appactor.android.models.AppActorProductType
import com.appactor.android.models.AppActorPurchaseResult
import com.appactor.android.models.AppActorStore
import com.appactor.android.models.AppActorStoreCapability
import com.appactor.android.models.AppActorStorefront
import com.appactor.android.models.appActorGoogleObfuscatedAccountId
import com.appactor.android.pipeline.AppActorClientPurchaseContext
import com.appactor.android.pipeline.PendingPurchaseEntry
import com.appactor.android.spi.AppActorScreensScreenContext
import com.appactor.android.spi.AppActorScreensSpi
import com.appactor.android.spi.InternalAppActorScreensApi
import com.appactor.android.storage.AppActorAtomicJsonReceiptQueueStore
import com.appactor.android.storage.AppActorProjectStorage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@OptIn(InternalAppActorScreensApi::class)
@RunWith(RobolectricTestRunner::class)
class AppActorScreenAttributionTests {

    @Before
    fun setUp() {
        resetApiTestState()
    }

    private fun testPackage(
        productId: String = "com.appactor.pro.annual",
        lookupKey: String? = "pro_annual",
    ): AppActorPackage = AppActorPackage(
        id = "pkg_annual",
        packageType = AppActorPackageType.Annual,
        store = AppActorStore.PlayStore,
        productId = productId,
        productType = AppActorProductType.Subscription,
        basePlanId = "annual001",
        offerId = null,
        lookupKey = lookupKey,
    )

    private fun fullScreenContext(packageKey: String? = null): AppActorScreensScreenContext =
        AppActorScreensScreenContext(
            placementId = "onboarding",
            campaignId = "11111111-1111-7111-8111-111111111111",
            variantId = "22222222-2222-7222-8222-222222222222",
            splitVersion = 3,
            presentationId = "pres_abc_123",
            screenId = "paywall_main",
            revisionId = "33333333-3333-7333-8333-333333333333",
            buildId = "44444444-4444-7444-8444-444444444444",
            environment = "production",
            packageKey = packageKey,
        )

    private class MutablePurchaseStoreAdapter(
        private val launchHandler: (AppActorStoreProductRequest) -> AppActorStorePurchaseLaunchResult,
        private val activePurchasesProvider: () -> List<AppActorStorePurchase> = { emptyList() },
        val purchaseUpdatesFlow: MutableSharedFlow<List<AppActorStorePurchase>> = MutableSharedFlow(),
    ) : AppActorStoreAdapter {
        @Volatile
        private var connected = false

        override suspend fun connect() { connected = true }
        override fun shutdown() { connected = false }
        override fun isConnected(): Boolean = connected
        override fun currentStorefront(): AppActorStorefront? = null
        override fun currentCapabilities(): Set<AppActorStoreCapability> = setOf(AppActorStoreCapability.Purchases)
        override suspend fun queryProductDetails(requests: List<AppActorStoreProductRequest>): List<AppActorStoreProduct> = emptyList()
        override suspend fun launchPurchase(
            activity: Activity,
            request: AppActorStoreProductRequest,
        ): AppActorStorePurchaseLaunchResult = launchHandler(request)
        override fun purchaseUpdates(): Flow<List<AppActorStorePurchase>> = purchaseUpdatesFlow
        override suspend fun resolveDirectPurchaseRequest(request: AppActorStoreProductRequest): AppActorStoreProductRequest = request
        override suspend fun queryActivePurchases(): List<AppActorStorePurchase> = activePurchasesProvider()
        override suspend fun queryPurchaseHistory(): List<AppActorStorePurchaseHistoryRecord> = emptyList()
        override suspend fun acknowledgePurchase(purchaseToken: String) = Unit
        override suspend fun consumePurchase(purchaseToken: String) = Unit
    }

    @Test
    fun `screen purchase propagates all 10 fields and auto-fills packageKey, while regular external and restore carry null`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val postedReceipts = CopyOnWriteArrayList<AppActorGoogleReceiptRequestDTO>()
        val restoreCalls = AtomicInteger(0)
        val launchResultRef = AtomicReference<AppActorStorePurchaseLaunchResult>()
        val returnRestorePurchase = AtomicBoolean(false)
        val adapter = MutablePurchaseStoreAdapter(
            launchHandler = { launchResultRef.get() },
            activePurchasesProvider = {
                if (!returnRestorePurchase.get()) {
                    emptyList()
                } else {
                    listOf(
                        AppActorStorePurchase(
                            productId = "com.appactor.pro.annual",
                            productType = AppActorProductType.Subscription,
                            purchaseToken = "tok_restore_1",
                            orderId = "GPA.restore.1",
                            purchaseTimeMillis = 1_710_000_000_000L,
                            purchaseState = AppActorStorePurchaseState.Purchased,
                            basePlanId = "annual001",
                            isAcknowledged = false,
                            isAutoRenewing = true,
                            obfuscatedAccountId = appActorGoogleObfuscatedAccountId("user_a"),
                        ),
                    )
                }
            },
        )
        AppActor.storeAdapterFactory = { adapter }

        TestBackendServer { request ->
            val path = request.path?.substringBefore("?") ?: ""
            when {
                path == "/v1/payment/identify" -> jsonResponse(customerEnvelope("req_id", "user_a"))
                path == "/v1/payment/offerings" -> jsonResponse("""{"requestId":"req_off","data":{"offerings":[],"productEntitlements":{}}}""")
                path == "/v1/payment/receipts/google" -> {
                    val dto = AppActorBackendJson.instance.decodeFromString<AppActorGoogleReceiptRequestDTO>(request.body.readUtf8())
                    postedReceipts += dto
                    jsonResponse(googleReceiptEnvelope("req_rcpt_${postedReceipts.size}", dto.appUserId))
                }
                path == "/v1/payment/sync/google" -> jsonResponse(
                    """{"requestId":"req_sync","syncedCount":0,"customer":{"entitlements":{},"subscriptions":{},"nonSubscriptions":{}}}""",
                )
                path == "/v1/payment/restore/google" -> {
                    restoreCalls.incrementAndGet()
                    jsonResponse(googleRestoreEnvelope("req_restore", "user_a"))
                }
                path.startsWith("/v1/customers/") -> jsonResponse(customerEnvelope("req_cust", path.substringAfterLast('/')))
                else -> jsonResponse("{}", 404)
            }
        }.use { backend ->
            AppActor.configure(
                AppActorConfiguration(
                    context = context,
                    apiKey = "pk_test_attr",
                    appUserId = "user_a",
                    baseUrl = backend.baseUrl,
                    options = testOptionsForLocalBackend(),
                ),
            )
            AppActor.awaitBootstrapForTests()
            withTimeout(5_000L) { adapter.purchaseUpdatesFlow.subscriptionCount.first { it > 0 } }

            // 1. Screen purchase with packageKey=null populates packageKey from AppActorPackage.lookupKey.
            val screenPurchase = AppActorStorePurchase(
                productId = "com.appactor.pro.annual",
                productType = AppActorProductType.Subscription,
                purchaseToken = "tok_screen_1",
                orderId = "GPA.screen.1",
                purchaseTimeMillis = 1_710_000_001_000L,
                purchaseState = AppActorStorePurchaseState.Purchased,
                basePlanId = "annual001",
                isAcknowledged = false,
                isAutoRenewing = true,
                obfuscatedAccountId = appActorGoogleObfuscatedAccountId("user_a"),
            )
            launchResultRef.set(AppActorStorePurchaseLaunchResult.Purchased(listOf(screenPurchase)))
            val result1 = AppActorScreensSpi.purchasePackageForScreens(
                activity = Activity(),
                appActorPackage = testPackage(lookupKey = "pro_annual"),
                screenContext = fullScreenContext(packageKey = null),
            )
            assertTrue("Expected Success, got $result1", result1 is AppActorPurchaseResult.Success)
            val screenDto = postedReceipts.single { it.purchaseToken == "tok_screen_1" }
            assertEquals("user_a", screenDto.appUserId)
            val ctx = requireNotNull(screenDto.screenContext)
            assertEquals("onboarding", ctx.placementId)
            assertEquals("11111111-1111-7111-8111-111111111111", ctx.campaignId)
            assertEquals("22222222-2222-7222-8222-222222222222", ctx.variantId)
            assertEquals(3, ctx.splitVersion)
            assertEquals("pres_abc_123", ctx.presentationId)
            assertEquals("paywall_main", ctx.screenId)
            assertEquals("33333333-3333-7333-8333-333333333333", ctx.revisionId)
            assertEquals("44444444-4444-7444-8444-444444444444", ctx.buildId)
            assertEquals("production", ctx.environment)
            assertEquals("pro_annual", ctx.packageKey)

            // 2. Cancelled screen purchase clears attempt marker.
            launchResultRef.set(AppActorStorePurchaseLaunchResult.Cancelled)
            val cancelled = AppActorScreensSpi.purchasePackageForScreens(
                activity = Activity(),
                appActorPackage = testPackage(lookupKey = "pro_annual"),
                screenContext = fullScreenContext(packageKey = "explicit_override"),
            )
            assertTrue(cancelled is AppActorPurchaseResult.Cancelled)

            // 3. Regular public purchase immediately after screen + cancelled screen purchases carries screenContext == null.
            launchResultRef.set(
                AppActorStorePurchaseLaunchResult.Purchased(
                    listOf(screenPurchase.copy(purchaseToken = "tok_regular_1", orderId = "GPA.regular.1")),
                ),
            )
            val regularResult = AppActor.purchase(Activity(), testPackage(lookupKey = "pro_annual"))
            assertTrue(regularResult is AppActorPurchaseResult.Success)
            val regularDto = postedReceipts.single { it.purchaseToken == "tok_regular_1" }
            assertNull(regularDto.screenContext)

            // 4. Failed screen purchase also clears attempt marker.
            launchResultRef.set(AppActorStorePurchaseLaunchResult.Failed(AppActorError.PurchaseFailed("store error")))
            val failed = runCatching {
                AppActorScreensSpi.purchasePackageForScreens(
                    activity = Activity(),
                    appActorPackage = testPackage(lookupKey = "pro_annual"),
                    screenContext = fullScreenContext(packageKey = "should_not_leak"),
                )
            }
            assertTrue(failed.isFailure)

            // 5. External Google Play transaction update carries screenContext == null.
            adapter.purchaseUpdatesFlow.emit(
                listOf(screenPurchase.copy(purchaseToken = "tok_external_1", orderId = "GPA.external.1")),
            )
            val waitExt = System.currentTimeMillis() + 3_000L
            while (postedReceipts.none { it.purchaseToken == "tok_external_1" } && System.currentTimeMillis() < waitExt) {
                Thread.sleep(10)
            }
            val externalDto = postedReceipts.single { it.purchaseToken == "tok_external_1" }
            assertNull(externalDto.screenContext)

            // 6. restorePurchases() carries screenContext == null.
            returnRestorePurchase.set(true)
            AppActor.restorePurchases()
            val restoreDto = postedReceipts.firstOrNull { it.purchaseToken == "tok_restore_1" }
            if (restoreDto != null) {
                assertNull(restoreDto.screenContext)
            } else {
                assertTrue(restoreCalls.get() > 0)
            }
        }
    }

    @Test
    fun `pending purchase and receipt queue retry preserve original user and all 10 screenContext fields across logIn`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val storageDir = AppActorProjectStorage.open(context, "pk_test_pending_attr")
        val postedReceipts = CopyOnWriteArrayList<AppActorGoogleReceiptRequestDTO>()
        val receiptAttempts = AtomicInteger(0)
        val firstFailureLatch = CountDownLatch(1)
        val retrySuccessLatch = CountDownLatch(1)
        val launchResultRef = AtomicReference<AppActorStorePurchaseLaunchResult>()
        val adapter = MutablePurchaseStoreAdapter(launchHandler = { launchResultRef.get() })
        AppActor.storeAdapterFactory = { adapter }

        TestBackendServer { request ->
            val path = request.path?.substringBefore("?") ?: ""
            when {
                path == "/v1/payment/identify" -> jsonResponse(customerEnvelope("req_id", "user_a"))
                path == "/v1/payment/login" -> jsonResponse(loginEnvelope("req_login", "user_b"))
                path == "/v1/payment/offerings" -> jsonResponse("""{"requestId":"req_off","data":{"offerings":[],"productEntitlements":{}}}""")
                path == "/v1/payment/receipts/google" -> {
                    val dto = AppActorBackendJson.instance.decodeFromString<AppActorGoogleReceiptRequestDTO>(request.body.readUtf8())
                    postedReceipts += dto
                    val attempt = receiptAttempts.incrementAndGet()
                    if (attempt == 1) {
                        firstFailureLatch.countDown()
                        MockResponse().setResponseCode(500).setBody("""{"error":{"code":"INTERNAL","message":"boom"}}""")
                    } else {
                        retrySuccessLatch.countDown()
                        jsonResponse(googleReceiptEnvelope("req_rcpt_retry", dto.appUserId))
                    }
                }
                path.startsWith("/v1/customers/") -> jsonResponse(customerEnvelope("req_cust", path.substringAfterLast('/')))
                else -> jsonResponse("{}", 404)
            }
        }.use { backend ->
            AppActor.configure(
                AppActorConfiguration(
                    context = context,
                    apiKey = "pk_test_pending_attr",
                    appUserId = "user_a",
                    baseUrl = backend.baseUrl,
                    options = testOptionsForLocalBackend(),
                ),
            )
            AppActor.awaitBootstrapForTests()
            withTimeout(5_000L) { adapter.purchaseUpdatesFlow.subscriptionCount.first { it > 0 } }

            // Start a screen-attributed purchase under user_a that enters Google Play Pending state.
            val pendingPurchase = AppActorStorePurchase(
                productId = "com.appactor.pro.annual",
                productType = AppActorProductType.Subscription,
                purchaseToken = "tok_pending_attr",
                orderId = "GPA.pending.attr",
                purchaseTimeMillis = 1_710_000_002_000L,
                purchaseState = AppActorStorePurchaseState.Pending,
                basePlanId = "annual001",
                isAcknowledged = false,
                isAutoRenewing = true,
                obfuscatedAccountId = appActorGoogleObfuscatedAccountId("user_a"),
            )
            launchResultRef.set(AppActorStorePurchaseLaunchResult.Pending(listOf(pendingPurchase)))
            val pendingResult = AppActorScreensSpi.purchasePackageForScreens(
                activity = Activity(),
                appActorPackage = testPackage(lookupKey = "pro_annual"),
                screenContext = fullScreenContext(packageKey = "explicit_pkg_key"),
            )
            assertTrue(pendingResult is AppActorPurchaseResult.Pending)

            // Switch identity to user_b (screen already dismissed).
            AppActor.logIn("user_b")
            assertEquals("user_b", AppActor.appUserId)

            // Complete the pending purchase via Play updates; first POST fails 500 and queues to receipt store.
            adapter.purchaseUpdatesFlow.emit(
                listOf(pendingPurchase.copy(purchaseState = AppActorStorePurchaseState.Purchased)),
            )
            assertTrue(firstFailureLatch.await(5, TimeUnit.SECONDS))

            // Wait for the failed attempt to finish persisting to receipt_queue.json.
            val persistDeadline = System.currentTimeMillis() + 5_000L
            var queued = AppActorAtomicJsonReceiptQueueStore(context, storageDir).snapshot()
                .firstOrNull { it.purchaseToken == "tok_pending_attr" }
            while (queued == null && System.currentTimeMillis() < persistDeadline) {
                Thread.sleep(20)
                queued = AppActorAtomicJsonReceiptQueueStore(context, storageDir).snapshot()
                    .firstOrNull { it.purchaseToken == "tok_pending_attr" }
            }
            val persisted = requireNotNull(queued)
            assertEquals("user_a", persisted.appUserId)
            val queuedCtx = requireNotNull(persisted.screenContext)
            assertEquals("onboarding", queuedCtx.placementId)
            assertEquals("explicit_pkg_key", queuedCtx.packageKey)
            assertEquals("production", queuedCtx.environment)
            assertEquals("44444444-4444-7444-8444-444444444444", queuedCtx.buildId)

            // Wait past the retry backoff window and drain retry under user_b -> still posts as user_a with exact snapshot.
            val retryDeadline = maxOf(persisted.nextRetryAtMillis, System.currentTimeMillis()) + 5_000L
            while (retrySuccessLatch.count > 0 && System.currentTimeMillis() < retryDeadline) {
                AppActor.drainReceiptQueueAndRefreshCustomer()
                if (retrySuccessLatch.count > 0) Thread.sleep(150)
            }
            assertTrue(retrySuccessLatch.await(1, TimeUnit.SECONDS))

            assertEquals(2, postedReceipts.size)
            postedReceipts.forEach { dto ->
                assertEquals("user_a", dto.appUserId)
                assertEquals(queuedCtx, dto.screenContext)
            }
            assertNotNull(postedReceipts[1].screenContext)
            assertEquals("user_b", AppActor.appUserId)
        }
    }

    @Test
    fun `pending entry encoding round-trips screenContext and operationEpoch while keeping legacy 5-field format when null`() {
        val attempt = AppActorClientPurchaseContext.purchaseAttempt(startedAtMillis = 1_710_000_000_000L)
        val legacyRaw = attempt.toPendingEntry(productId = "prod_1", recordedAtMillis = 1_710_000_001_000L, appUserId = "user_a")
        assertEquals(5, legacyRaw.split("|").size)
        val parsedLegacy = requireNotNull(PendingPurchaseEntry.parse(legacyRaw))
        assertNull(parsedLegacy.screenContext)
        assertNull(parsedLegacy.operationEpoch)
        assertEquals("user_a", parsedLegacy.appUserId)

        val attributedAttempt = AppActorClientPurchaseContext.purchaseAttempt(
            startedAtMillis = 1_710_000_000_000L,
            appUserId = "user_a",
            operationEpoch = 42L,
            screenContext = fullScreenContext(packageKey = "pro_annual").copy(
                environment = "production",
            ).let {
                com.appactor.android.models.AppActorScreenContext(
                    placementId = it.placementId,
                    campaignId = it.campaignId,
                    variantId = it.variantId,
                    splitVersion = it.splitVersion,
                    presentationId = it.presentationId,
                    screenId = it.screenId,
                    revisionId = it.revisionId,
                    buildId = it.buildId,
                    environment = it.environment,
                    packageKey = it.packageKey,
                )
            },
        )
        val raw = attributedAttempt.toPendingEntry(productId = "prod_1", recordedAtMillis = 1_710_000_001_000L)
        val parsed = requireNotNull(PendingPurchaseEntry.parse(raw))
        assertEquals("user_a", parsed.appUserId)
        assertEquals(42L, parsed.operationEpoch)
        assertEquals(attributedAttempt.screenContext, parsed.screenContext)

        val restored = requireNotNull(AppActorClientPurchaseContext.fromPendingEntry(parsed, observedAtMillis = 1_710_000_005_000L))
        assertEquals("user_a", restored.appUserId)
        assertEquals(42L, restored.operationEpoch)
        assertEquals(attributedAttempt.screenContext, restored.screenContext)
    }

    @Test
    fun `preview screenContext is stripped to null and never sent on receipt POST`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val postedReceipts = CopyOnWriteArrayList<AppActorGoogleReceiptRequestDTO>()
        val launchResultRef = AtomicReference<AppActorStorePurchaseLaunchResult>()
        val adapter = MutablePurchaseStoreAdapter(launchHandler = { launchResultRef.get() })
        AppActor.storeAdapterFactory = { adapter }

        TestBackendServer { request ->
            val path = request.path?.substringBefore("?") ?: ""
            when {
                path == "/v1/payment/identify" -> jsonResponse(customerEnvelope("req_id", "user_preview"))
                path == "/v1/payment/offerings" -> jsonResponse("""{"requestId":"req_off","data":{"offerings":[],"productEntitlements":{}}}""")
                path == "/v1/payment/receipts/google" -> {
                    val dto = AppActorBackendJson.instance.decodeFromString<AppActorGoogleReceiptRequestDTO>(request.body.readUtf8())
                    postedReceipts += dto
                    jsonResponse(googleReceiptEnvelope("req_rcpt_preview", dto.appUserId))
                }
                path.startsWith("/v1/customers/") -> jsonResponse(customerEnvelope("req_cust", path.substringAfterLast('/')))
                else -> jsonResponse("{}", 404)
            }
        }.use { backend ->
            AppActor.configure(
                AppActorConfiguration(
                    context = context,
                    apiKey = "pk_test_preview_attr",
                    appUserId = "user_preview",
                    baseUrl = backend.baseUrl,
                    options = testOptionsForLocalBackend(),
                ),
            )
            AppActor.awaitBootstrapForTests()
            val purchase = AppActorStorePurchase(
                productId = "com.appactor.pro.annual",
                productType = AppActorProductType.Subscription,
                purchaseToken = "tok_preview_1",
                orderId = "GPA.preview.1",
                purchaseTimeMillis = 1_710_000_003_000L,
                purchaseState = AppActorStorePurchaseState.Purchased,
                basePlanId = "annual001",
                isAcknowledged = false,
                isAutoRenewing = true,
                obfuscatedAccountId = appActorGoogleObfuscatedAccountId("user_preview"),
            )
            launchResultRef.set(AppActorStorePurchaseLaunchResult.Purchased(listOf(purchase)))

            val result = AppActorScreensSpi.purchasePackageForScreens(
                activity = Activity(),
                appActorPackage = testPackage(lookupKey = "pro_annual"),
                screenContext = fullScreenContext(packageKey = "pro_annual").copy(environment = "PREVIEW"),
            )
            assertTrue("Expected Success, got $result", result is AppActorPurchaseResult.Success)
            val dto = postedReceipts.single { it.purchaseToken == "tok_preview_1" }
            assertNull(dto.screenContext)
        }
    }

    @Test
    fun `cancelled screen purchase clears buyer identity and screenContext across logIn for unrelated Play update`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val postedReceipts = CopyOnWriteArrayList<AppActorGoogleReceiptRequestDTO>()
        val postedLatch = CountDownLatch(1)
        val adapter = MutablePurchaseStoreAdapter(
            launchHandler = { throw CancellationException("purchase cancelled") },
        )
        AppActor.storeAdapterFactory = { adapter }

        TestBackendServer { request ->
            val path = request.path?.substringBefore("?") ?: ""
            when {
                path == "/v1/payment/identify" -> jsonResponse(customerEnvelope("req_id", "user_a"))
                path == "/v1/payment/login" -> jsonResponse(loginEnvelope("req_login", "user_b"))
                path == "/v1/payment/offerings" -> jsonResponse("""{"requestId":"req_off","data":{"offerings":[],"productEntitlements":{}}}""")
                path == "/v1/payment/receipts/google" -> {
                    val dto = AppActorBackendJson.instance.decodeFromString<AppActorGoogleReceiptRequestDTO>(request.body.readUtf8())
                    postedReceipts += dto
                    postedLatch.countDown()
                    jsonResponse(googleReceiptEnvelope("req_rcpt_cancel", dto.appUserId))
                }
                path.startsWith("/v1/customers/") -> jsonResponse(customerEnvelope("req_cust", path.substringAfterLast('/')))
                else -> jsonResponse("{}", 404)
            }
        }.use { backend ->
            AppActor.configure(
                AppActorConfiguration(
                    context = context,
                    apiKey = "pk_test_cancel_switch_attr",
                    appUserId = "user_a",
                    baseUrl = backend.baseUrl,
                    options = testOptionsForLocalBackend(),
                ),
            )
            AppActor.awaitBootstrapForTests()
            withTimeout(5_000L) { adapter.purchaseUpdatesFlow.subscriptionCount.first { it > 0 } }

            val cancelled = runCatching {
                AppActorScreensSpi.purchasePackageForScreens(
                    activity = Activity(),
                    appActorPackage = testPackage(lookupKey = "pro_annual"),
                    screenContext = fullScreenContext(packageKey = "pro_annual"),
                )
            }.exceptionOrNull()
            assertTrue("Expected CancellationException, got $cancelled", cancelled is CancellationException)

            AppActor.logIn("user_b")
            assertEquals("user_b", AppActor.appUserId)

            // Unrelated same-product Play update with no obfuscatedAccountId arrives inside the 30s grace window.
            adapter.purchaseUpdatesFlow.emit(
                listOf(
                    AppActorStorePurchase(
                        productId = "com.appactor.pro.annual",
                        productType = AppActorProductType.Subscription,
                        purchaseToken = "tok_unrelated_after_cancel_login",
                        orderId = "GPA.unrelated.cancel.login",
                        purchaseTimeMillis = 1_710_000_004_000L,
                        purchaseState = AppActorStorePurchaseState.Purchased,
                        basePlanId = "annual001",
                        isAcknowledged = false,
                        isAutoRenewing = true,
                        obfuscatedAccountId = null,
                    ),
                ),
            )
            assertTrue(postedLatch.await(5, TimeUnit.SECONDS))
            val dto = postedReceipts.single { it.purchaseToken == "tok_unrelated_after_cancel_login" }
            assertEquals("user_b", dto.appUserId)
            assertNull(dto.screenContext)
        }
    }

    @Test
    fun `attributed queued receipt survives restorePurchases and posts via receipts endpoint while ordinary restore stays unattributed`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val apiKey = "pk_test_restore_preserves_attr"
        val postedReceipts = CopyOnWriteArrayList<AppActorGoogleReceiptRequestDTO>()
        val restoreRequestBodies = CopyOnWriteArrayList<String>()
        val restorePhase = AtomicBoolean(false)

        val attributedPurchase = AppActorStorePurchase(
            productId = "com.appactor.pro.annual",
            productType = AppActorProductType.Subscription,
            purchaseToken = "tok_attr_queued",
            orderId = "GPA.attr.queued",
            purchaseTimeMillis = 1_710_000_010_000L,
            purchaseState = AppActorStorePurchaseState.Purchased,
            basePlanId = "annual001",
            isAcknowledged = false,
            isAutoRenewing = true,
            obfuscatedAccountId = appActorGoogleObfuscatedAccountId("user_a"),
        )
        val ordinaryPurchase = AppActorStorePurchase(
            productId = "com.appactor.pro.monthly",
            productType = AppActorProductType.Subscription,
            purchaseToken = "tok_ordinary_restore",
            orderId = "GPA.ordinary.restore",
            purchaseTimeMillis = 1_710_000_011_000L,
            purchaseState = AppActorStorePurchaseState.Purchased,
            basePlanId = "monthly001",
            isAcknowledged = false,
            isAutoRenewing = true,
            obfuscatedAccountId = appActorGoogleObfuscatedAccountId("user_a"),
        )

        val expectedScreenContext = com.appactor.android.models.AppActorScreenContext(
            placementId = "onboarding",
            campaignId = "11111111-1111-7111-8111-111111111111",
            variantId = "22222222-2222-7222-8222-222222222222",
            splitVersion = 3,
            presentationId = "pres_restore_1",
            screenId = "paywall_main",
            revisionId = "33333333-3333-7333-8333-333333333333",
            buildId = "44444444-4444-7444-8444-444444444444",
            environment = "production",
            packageKey = "pro_annual",
        )
        val adapter = MutablePurchaseStoreAdapter(
            launchHandler = { AppActorStorePurchaseLaunchResult.Cancelled },
            activePurchasesProvider = {
                if (restorePhase.get()) listOf(attributedPurchase, ordinaryPurchase) else emptyList()
            },
        )
        AppActor.storeAdapterFactory = { adapter }

        TestBackendServer { request ->
            val path = request.path?.substringBefore("?") ?: ""
            when {
                path == "/v1/payment/identify" -> jsonResponse(customerEnvelope("req_id", "user_a"))
                path == "/v1/payment/offerings" -> jsonResponse("""{"requestId":"req_off","data":{"offerings":[],"productEntitlements":{}}}""")
                path == "/v1/payment/sync/google" -> jsonResponse(
                    """{"requestId":"req_sync","syncedCount":0,"customer":{"entitlements":{},"subscriptions":{},"nonSubscriptions":{}}}""",
                )
                path == "/v1/payment/restore/google" -> {
                    val body = request.body.readUtf8()
                    restoreRequestBodies += body
                    jsonResponse(googleRestoreEnvelope("req_restore", "user_a"))
                }
                path == "/v1/payment/receipts/google" -> {
                    val dto = AppActorBackendJson.instance.decodeFromString<AppActorGoogleReceiptRequestDTO>(request.body.readUtf8())
                    postedReceipts += dto
                    jsonResponse(googleReceiptEnvelope("req_rcpt_${postedReceipts.size}", dto.appUserId))
                }
                path.startsWith("/v1/customers/") -> jsonResponse(customerEnvelope("req_cust", path.substringAfterLast('/')))
                else -> jsonResponse("{}", 404)
            }
        }.use { backend ->
            AppActor.configure(
                AppActorConfiguration(
                    context = context,
                    apiKey = apiKey,
                    appUserId = "user_a",
                    baseUrl = backend.baseUrl,
                    options = testOptionsForLocalBackend(),
                ),
            )
            AppActor.awaitBootstrapForTests()

            val runtimeField = AppActor::class.java.getDeclaredField("runtime").apply { isAccessible = true }
            val runtime = requireNotNull(runtimeField.get(AppActor)) as com.appactor.android.internal.runtime.AppActorRuntimeState
            runtime.receiptQueueStore.upsert(
                com.appactor.android.storage.AppActorReceiptQueueItem(
                    key = com.appactor.android.storage.AppActorReceiptQueueItem.makeKey(
                        purchaseToken = attributedPurchase.purchaseToken,
                        productId = attributedPurchase.productId,
                        basePlanId = attributedPurchase.basePlanId,
                        orderId = attributedPurchase.orderId,
                        purchaseTime = attributedPurchase.purchaseTimeMillis.toString(),
                    ),
                    appUserId = "user_a",
                    packageName = context.packageName,
                    environment = "production",
                    productId = attributedPurchase.productId,
                    productType = attributedPurchase.productType.wireValue,
                    purchaseToken = attributedPurchase.purchaseToken,
                    purchaseTime = attributedPurchase.purchaseTimeMillis.toString(),
                    purchaseState = "PURCHASED",
                    orderId = attributedPurchase.orderId,
                    basePlanId = attributedPurchase.basePlanId,
                    idempotencyKey = "google:purchase:${attributedPurchase.purchaseToken}",
                    createdAtMillis = System.currentTimeMillis() - 1_000L,
                    lastUpdatedAtMillis = System.currentTimeMillis() - 1_000L,
                    nextRetryAtMillis = 0L,
                    phase = com.appactor.android.storage.AppActorReceiptQueuePhase.NeedsPost,
                    screenContext = expectedScreenContext,
                ),
            )
            restorePhase.set(true)

            AppActor.restorePurchases()

            assertTrue("Expected bulk restore call for ordinary purchase", restoreRequestBodies.isNotEmpty())
            assertTrue(
                "Ordinary purchase must be in bulk restore request",
                restoreRequestBodies.any { it.contains("tok_ordinary_restore") },
            )
            assertTrue(
                "Attributed queued receipt must be excluded from bulk restore",
                restoreRequestBodies.none { it.contains("tok_attr_queued") },
            )
            val attrDto = postedReceipts.single { it.purchaseToken == "tok_attr_queued" }
            assertEquals("user_a", attrDto.appUserId)
            assertEquals(expectedScreenContext, attrDto.screenContext)
            assertTrue(
                "Ordinary restored purchase must not be posted as attributed receipt",
                postedReceipts.none { it.purchaseToken == "tok_ordinary_restore" && it.screenContext != null },
            )
        }
    }

    @Test
    fun `AppActor reset wipes screens storage for apiKey, preserves installId and other keys, and notifies reset listeners`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val apiKey = "pk_test_reset_screens"
        val otherApiKey = "pk_test_reset_other_project"
        fun sha256(text: String): String =
            java.security.MessageDigest.getInstance("SHA-256")
                .digest(text.toByteArray(Charsets.UTF_8))
                .joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }

        val targetProdDir = File(context.noBackupFilesDir, "appactor/screens/${sha256(apiKey)}/production").apply { mkdirs() }
        val otherProdDir = File(context.noBackupFilesDir, "appactor/screens/${sha256(otherApiKey)}/production").apply { mkdirs() }
        val telemetryFile = File(targetProdDir, "telemetry-queue.json").apply {
            writeText("""{"version":1,"events":[{"eventId":"e1","eventType":"screen_shown","environment":"production","occurredAt":"2026-12-01T00:00:00Z","appUserId":"old_user"}]}""")
        }
        val assignmentsFile = File(targetProdDir, "assignments.json").apply { writeText("""{"version":1,"assignments":{}}""") }
        val frequencyFile = File(targetProdDir, "frequency.json").apply { writeText("""{"version":1,"impressions":{}}""") }
        val manifestFile = File(targetProdDir, "manifest.json").apply { writeText("{}") }
        val otherSentinel = File(otherProdDir, "keep.txt").apply { writeText("intact") }

        val resetKeys = CopyOnWriteArrayList<String>()
        val listener = com.appactor.android.spi.AppActorScreensResetListener { key -> resetKeys += key }
        val registration = AppActorScreensSpi.registerResetListener(listener)
        try {
            AppActor.storeAdapterFactory = { MutablePurchaseStoreAdapter(launchHandler = { AppActorStorePurchaseLaunchResult.Cancelled }) }
            TestBackendServer { request ->
                val path = request.path?.substringBefore("?") ?: ""
                when {
                    path == "/v1/payment/identify" -> jsonResponse(customerEnvelope("req_id", "old_user"))
                    path == "/v1/payment/offerings" -> jsonResponse("""{"requestId":"req_off","data":{"offerings":[],"productEntitlements":{}}}""")
                    path.startsWith("/v1/customers/") -> jsonResponse(customerEnvelope("req_cust", path.substringAfterLast('/')))
                    else -> jsonResponse("{}", 404)
                }
            }.use { backend ->
                AppActor.configure(
                    AppActorConfiguration(
                        context = context,
                        apiKey = apiKey,
                        appUserId = "old_user",
                        baseUrl = backend.baseUrl,
                        options = testOptionsForLocalBackend(),
                    ),
                )
                AppActor.awaitBootstrapForTests()
                val installIdBefore = requireNotNull(AppActorScreensSpi.installId)

                AppActor.reset()

                assertEquals(listOf(apiKey), resetKeys)
                assertTrue("telemetry-queue.json must be wiped", !telemetryFile.exists())
                assertTrue("assignments.json must be wiped", !assignmentsFile.exists())
                assertTrue("frequency.json must be wiped", !frequencyFile.exists())
                assertTrue("manifest.json must be wiped", !manifestFile.exists())
                assertTrue("other project screens dir must remain intact", otherSentinel.isFile)

                AppActor.configure(
                    AppActorConfiguration(
                        context = context,
                        apiKey = apiKey,
                        appUserId = "new_user",
                        baseUrl = backend.baseUrl,
                        options = testOptionsForLocalBackend(),
                    ),
                )
                AppActor.awaitBootstrapForTests()
                assertEquals(installIdBefore, AppActorScreensSpi.installId)
                assertTrue(!telemetryFile.exists())
                assertTrue(!assignmentsFile.exists())
                assertTrue(!frequencyFile.exists())
            }
        } finally {
            registration.close()
        }
    }

    @Test
    fun `pending Play purchase by user A recovers under original buyer A with screenContext on automatic lifecycle sync after logOut and user B`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val apiKey = "pk_test_pending_logout_lifecycle"
        val postedReceipts = CopyOnWriteArrayList<AppActorGoogleReceiptRequestDTO>()
        val syncRequests = CopyOnWriteArrayList<String>()
        val launchResultRef = AtomicReference<AppActorStorePurchaseLaunchResult>()
        val approvedForLifecycle = AtomicBoolean(false)
        val pendingPurchase = AppActorStorePurchase(
            productId = "com.appactor.pro.annual",
            productType = AppActorProductType.Subscription,
            purchaseToken = "tok_pending_logout_1",
            orderId = "GPA.pending.logout.1",
            purchaseTimeMillis = 1_710_000_020_000L,
            purchaseState = AppActorStorePurchaseState.Pending,
            basePlanId = "annual001",
            isAcknowledged = false,
            isAutoRenewing = true,
            obfuscatedAccountId = appActorGoogleObfuscatedAccountId("user_a"),
        )
        val adapter = MutablePurchaseStoreAdapter(
            launchHandler = { launchResultRef.get() },
            activePurchasesProvider = {
                if (approvedForLifecycle.get()) {
                    listOf(pendingPurchase.copy(purchaseState = AppActorStorePurchaseState.Purchased))
                } else {
                    emptyList()
                }
            },
        )
        AppActor.storeAdapterFactory = { adapter }

        TestBackendServer { request ->
            val path = request.path?.substringBefore("?") ?: ""
            when {
                path == "/v1/payment/identify" -> jsonResponse(customerEnvelope("req_id", "user_a"))
                path == "/v1/payment/logout" -> jsonResponse(logoutEnvelope("req_logout"))
                path == "/v1/payment/login" -> jsonResponse(loginEnvelope("req_login", "user_b"))
                path == "/v1/payment/offerings" -> jsonResponse("""{"requestId":"req_off","data":{"offerings":[],"productEntitlements":{}}}""")
                path == "/v1/payment/receipts/google" -> {
                    val dto = AppActorBackendJson.instance.decodeFromString<AppActorGoogleReceiptRequestDTO>(request.body.readUtf8())
                    postedReceipts += dto
                    jsonResponse(googleReceiptEnvelope("req_rcpt_logout", dto.appUserId))
                }
                path == "/v1/payment/sync/google" -> {
                    syncRequests += request.body.readUtf8()
                    jsonResponse(
                        """{"requestId":"req_sync","syncedCount":0,"customer":{"entitlements":{},"subscriptions":{},"nonSubscriptions":{}}}""",
                    )
                }
                path.startsWith("/v1/customers/") -> jsonResponse(customerEnvelope("req_cust", path.substringAfterLast('/')))
                else -> jsonResponse("{}", 404)
            }
        }.use { backend ->
            AppActor.configure(
                AppActorConfiguration(
                    context = context,
                    apiKey = apiKey,
                    appUserId = "user_a",
                    baseUrl = backend.baseUrl,
                    options = testOptionsForLocalBackend(),
                ),
            )
            AppActor.awaitBootstrapForTests()

            launchResultRef.set(AppActorStorePurchaseLaunchResult.Pending(listOf(pendingPurchase)))
            val pendingResult = AppActorScreensSpi.purchasePackageForScreens(
                activity = Activity(),
                appActorPackage = testPackage(lookupKey = "pro_annual"),
                screenContext = fullScreenContext(packageKey = "explicit_logout_pkg"),
            )
            assertTrue(pendingResult is AppActorPurchaseResult.Pending)

            // Log out user A and switch to user B before Play approves the pending purchase.
            AppActor.logOut()
            AppActor.logIn("user_b")
            assertEquals("user_b", AppActor.appUserId)

            approvedForLifecycle.set(true)
            val runtimeField = AppActor::class.java.getDeclaredField("runtime").apply { isAccessible = true }
            val runtime = requireNotNull(runtimeField.get(AppActor)) as com.appactor.android.internal.runtime.AppActorRuntimeState
            runtime.paymentProcessor.syncLifecyclePurchases(isLaunch = true)

            val recovered = postedReceipts.single { it.purchaseToken == "tok_pending_logout_1" }
            assertEquals("user_a", recovered.appUserId)
            val ctx = requireNotNull(recovered.screenContext)
            assertEquals("onboarding", ctx.placementId)
            assertEquals("explicit_logout_pkg", ctx.packageKey)
            assertEquals("production", ctx.environment)
            assertEquals("44444444-4444-7444-8444-444444444444", ctx.buildId)
            assertTrue(
                "Pending purchase must not be posted through /sync/google as user_b",
                syncRequests.none { it.contains("tok_pending_logout_1") },
            )
            assertEquals("user_b", AppActor.appUserId)
        }
    }
}
