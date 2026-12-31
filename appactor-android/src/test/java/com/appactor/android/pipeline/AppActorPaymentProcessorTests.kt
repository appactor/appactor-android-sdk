package com.appactor.android.pipeline

import com.appactor.android.storage.appActorPreferences
import android.app.Activity
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.appactor.android.backend.client.AppActorBackendClient
import com.appactor.android.backend.client.AppActorBackendException
import com.appactor.android.backend.client.AppActorBackendHttpResponse
import com.appactor.android.backend.client.AppActorBackendJson
import com.appactor.android.backend.dto.AppActorCustomerEnvelopeDTO
import com.appactor.android.backend.dto.AppActorGoogleBatchResultDTO
import com.appactor.android.backend.dto.AppActorGoogleReceiptRequestDTO
import com.appactor.android.backend.dto.AppActorGoogleReceiptResponseDTO
import com.appactor.android.backend.dto.AppActorGoogleRestoreRequestDTO
import com.appactor.android.backend.dto.AppActorGoogleRestoreResponseDTO
import com.appactor.android.backend.dto.AppActorGoogleSyncRequestDTO
import com.appactor.android.backend.dto.AppActorGoogleSyncResponseDTO
import com.appactor.android.backend.dto.AppActorIdentifyRequestDTO
import com.appactor.android.backend.dto.AppActorLoginRequestDTO
import com.appactor.android.backend.dto.AppActorLoginResponseDTO
import com.appactor.android.backend.dto.AppActorOfferingDTO
import com.appactor.android.backend.dto.AppActorOfferingsEnvelopeDTO
import com.appactor.android.billing.AppActorStoreAdapter
import com.appactor.android.billing.AppActorStoreProduct
import com.appactor.android.billing.AppActorStoreProductRequest
import com.appactor.android.billing.AppActorStorePurchase
import com.appactor.android.billing.AppActorStorePurchaseLaunchResult
import com.appactor.android.cache.AppActorCacheDiskStore
import com.appactor.android.cache.AppActorCustomerCacheStore
import com.appactor.android.cache.AppActorETagManager
import com.appactor.android.cache.AppActorOfflineProductCatalogStore
import com.appactor.android.cache.AppActorOfferingsCacheStore
import com.appactor.android.managers.AppActorCustomerManager
import com.appactor.android.managers.AppActorOfferingsManager
import com.appactor.android.models.AppActorBridgeReceiptEvent
import com.appactor.android.models.AppActorConfiguration
import com.appactor.android.models.AppActorEnvironment
import com.appactor.android.models.AppActorError
import com.appactor.android.models.AppActorPackage
import com.appactor.android.models.AppActorPackageType
import com.appactor.android.models.AppActorProductType
import com.appactor.android.models.AppActorPurchaseResult
import com.appactor.android.models.AppActorReceiptPipelineEvent
import com.appactor.android.models.AppActorScreenContext
import com.appactor.android.models.AppActorStore
import com.appactor.android.models.AppActorStorefront
import com.appactor.android.models.AppActorSubscriptionReplacementMode
import com.appactor.android.models.appActorGoogleObfuscatedAccountId
import com.appactor.android.storage.AppActorAtomicJsonPostedLedgerStore
import com.appactor.android.storage.AppActorAtomicJsonReceiptQueueStore
import com.appactor.android.storage.AppActorIdentityStore
import com.appactor.android.storage.AppActorReceiptQueueItem
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
class AppActorPaymentProcessorTests {

    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    @Test
    fun `purchase info uses only nonblank Play order IDs as transaction IDs`() {
        val configuration = AppActorConfiguration(context, "pk_test_123")
        val purchase = planlessMonthlyPurchase()
        for (orderId in listOf(null, "", "  ", "GPA.123")) {
            val info = purchase.copy(orderId = orderId).toPurchaseInfo(configuration)
            assertEquals(if (orderId == "GPA.123") "GPA.123" else null, info.transactionId)
            assertEquals(purchase.purchaseToken, info.originalTransactionId)
        }
    }

    @Test
    fun `automatic sync and live redelivery leave another users recoverable receipt alone`() = runBlocking {
        val item = purchaseFlowReceipt("foreign", "user_a").copy(
            phase = com.appactor.android.storage.AppActorReceiptQueuePhase.DeadLettered,
            productType = "unknown", clientDeliverySource = "transaction_updates",
            clientPurchaseAttemptId = null, clientPurchaseAttemptStartedAt = null,
        )
        val purchase = item.toStorePurchase().copy(productType = AppActorProductType.Subscription)
        val dependencies = createDependencies(
            receiptResponse = AppActorBackendHttpResponse(fixtureReceiptResponse("fixtures/backend/google_receipt_ok.json"), 200),
            activePurchases = listOf(purchase),
        )
        dependencies.queueStore.upsert(item)
        dependencies.processor.syncCurrentPurchases(unfinishedOnly = true)
        dependencies.processor.syncLifecyclePurchases(isLaunch = true)
        dependencies.processor.processLivePurchaseUpdates(listOf(purchase))
        assertTrue(dependencies.postedReceipts.isEmpty())
        assertTrue(dependencies.syncRequests.flatMap { it.purchases }.isEmpty())
        assertEquals(item, dependencies.queueStore.snapshot().single())
    }

    @Test
    fun `posted marker for one user cannot suppress another users receipt`() = runBlocking {
        val dependencies = createDependencies(
            receiptResponse = AppActorBackendHttpResponse(fixtureReceiptResponse("fixtures/backend/google_receipt_ok.json"), 200),
        )
        val purchases = listOf(planlessMonthlyPurchase())
        dependencies.processor.processPurchaseUpdates(purchases, appUserIdOverride = "user_a")
        dependencies.processor.processPurchaseUpdates(purchases, appUserIdOverride = "user_b")
        assertEquals(listOf("user_a", "user_b"), dependencies.postedReceipts.map { it.appUserId })
    }

    @Test
    fun `cache failure after successful post cannot prevent Play finalization`() = runBlocking {
        val response = fixtureReceiptResponse("fixtures/backend/google_receipt_ok.json")
        val dependencies = createDependencies(
            receiptResponse = AppActorBackendHttpResponse(response, 200, signatureVerified = true),
            failCustomerWrite = true,
        )
        val result = dependencies.processor.purchase(Activity(), monthlyPackage()) as AppActorPurchaseResult.Success
        assertTrue(result.customerInfo.hasActiveEntitlement("premium"))
        assertEquals(listOf("token_123"), dependencies.acknowledgedTokens)
        assertTrue(dependencies.queueStore.snapshot().isEmpty())
        val consumable = createDependencies(
            receiptResponse = AppActorBackendHttpResponse(response.copy(acknowledgePurchase = false, consumePurchase = true), 200),
            failCustomerWrite = true,
        )
        consumable.processor.purchase(Activity(), monthlyPackage())
        assertEquals(listOf("token_123"), consumable.consumedTokens)
        assertTrue(consumable.queueStore.snapshot().isEmpty())
    }

    @Test
    fun `sync finalizes confirmed purchases even on customer cache failure`() = runBlocking {
        val receipt = fixtureReceiptResponse("fixtures/backend/google_receipt_ok.json")
        val dependencies = createDependencies(
            receiptResponse = AppActorBackendHttpResponse(receipt, 200),
            activePurchases = listOf(planlessMonthlyPurchase()),
            syncResponse = AppActorBackendHttpResponse(
                AppActorGoogleSyncResponseDTO(customer = requireNotNull(receipt.customer), syncedCount = 1), 200,
            ),
            failCustomerWrite = true,
        )
        val info = dependencies.processor.syncCurrentPurchases()
        assertTrue(info?.hasActiveEntitlement("premium") == true)
        assertEquals(listOf("token_123"), dependencies.acknowledgedTokens)
        assertTrue(dependencies.postedReceipts.isEmpty())
    }

    @Test
    fun `mixed live update only posts the paid purchase`() = runBlocking {
        val response = fixtureReceiptResponse("fixtures/backend/google_receipt_ok.json")
        val dependencies = createDependencies(receiptResponse = AppActorBackendHttpResponse(response, 200))
        val paid = planlessMonthlyPurchase()
        val pending = paid.copy(purchaseToken = "unpaid",
            purchaseState = com.appactor.android.billing.AppActorStorePurchaseState.Pending)
        dependencies.processor.processLivePurchaseUpdates(listOf(pending, paid))
        assertEquals(listOf(paid.purchaseToken), dependencies.postedReceipts.map { it.purchaseToken })
        assertEquals(listOf(paid.purchaseToken), dependencies.acknowledgedTokens)
    }

    @Test
    fun `sync outage queues only paid receipts and coalesces the next drain`() = runBlocking {
        for (failure in listOf(AppActorBackendException.Network("offline"), AppActorBackendException.Http(429))) {
            val paid = (1..20).map { planlessMonthlyPurchase().copy(purchaseToken = "paid_$it") }
            val pending = planlessMonthlyPurchase().copy(purchaseState = com.appactor.android.billing.AppActorStorePurchaseState.Pending)
            val dependencies = createDependencies(
                receiptResponse = AppActorBackendHttpResponse(fixtureReceiptResponse("fixtures/backend/google_receipt_ok.json"), 200),
                activePurchases = paid + pending, syncThrowable = failure, dateProviderMillis = { 12345L },
            )
            dependencies.processor.syncCurrentPurchases()
            dependencies.processor.drainAll()
            assertEquals(20, dependencies.syncRequests.single().purchases.size)
            assertTrue(dependencies.postedReceipts.isEmpty())
            assertEquals(20, dependencies.queueStore.snapshot().size)
            assertTrue(dependencies.acknowledgedTokens.isEmpty())
            dependencies.processor.shutdown()
        }
    }

    @Test
    fun `HTTP 200 with twenty retryable results schedules retries without a receipt burst`() = runBlocking {
        checkBatchRetries(List(20) { "retryable_error" })
    }

    @Test
    fun `mixed batch finalizes successes and only delays retryable results`() = runBlocking {
        checkBatchRetries(listOf("synced", "retryable_error", "permanent_error", "conflict"))
    }

    private suspend fun checkBatchRetries(statuses: List<String>) {
        val purchases = statuses.indices.map { i ->
            planlessMonthlyPurchase().copy(purchaseToken = UUID.randomUUID().toString(), orderId = "GPA.batch.$i")
        }
        val response = fixtureRestoreResponse("fixtures/backend/google_restore_sample.json").copy(
            restoredCount = statuses.count { it == "synced" },
            results = purchases.mapIndexed { i, purchase ->
                AppActorGoogleBatchResultDTO(
                    purchaseToken = purchase.purchaseToken,
                    productId = purchase.productId,
                    basePlanId = purchase.basePlanId,
                    offerId = purchase.offerId,
                    status = statuses[i],
                )
            },
        )
        val deferred = purchases.filterIndexed { i, _ -> statuses[i] == "retryable_error" }
        val immediate = purchases.filterIndexed { i, _ -> statuses[i] in setOf("permanent_error", "conflict") }
        for (restore in listOf(false, true)) {
            var now = 1_710_000_000_000L
            val events = mutableListOf<AppActorReceiptPipelineEvent>()
            val dependencies = createDependencies(
                receiptResponse = AppActorBackendHttpResponse(fixtureReceiptResponse("fixtures/backend/google_receipt_ok.json"), 200),
                activePurchases = purchases,
                restoreResponse = AppActorBackendHttpResponse(response, 200),
                pipelineEvents = events,
                dateProviderMillis = { now },
            )
            try {
                if (restore) dependencies.processor.restorePurchases() else dependencies.processor.syncCurrentPurchases()
                dependencies.processor.drainAll()
                assertEquals(1, dependencies.syncRequests.size + dependencies.restoreRequests.size)
                assertEquals(immediate.map { it.purchaseToken }, dependencies.postedReceipts.map { it.purchaseToken })
                val queued = dependencies.queueStore.snapshot()
                assertEquals(deferred.map { it.purchaseToken }.toSet(), queued.map { it.purchaseToken }.toSet())
                assertTrue(queued.all { it.retryCount == 1 && it.nextRetryAtMillis in (now + 1500)..(now + 2500) })
                assertEquals(deferred.size, events.count { it is AppActorReceiptPipelineEvent.RetryScheduled })
                assertTrue(deferred.none { it.purchaseToken in dependencies.acknowledgedTokens })
                assertTrue(purchases.filterIndexed { i, _ -> statuses[i] == "synced" }
                    .all { it.purchaseToken in dependencies.acknowledgedTokens })
                now += 3000L
                dependencies.processor.drainAll()
                assertTrue(dependencies.queueStore.snapshot().isEmpty())
                assertEquals(immediate.size + deferred.size, dependencies.postedReceipts.size)
            } finally {
                dependencies.processor.shutdown()
            }
        }
    }

    @Test
    fun `purchase success posts receipt acknowledges purchase and clears queue`() = runBlocking {
        val receiptResponse = fixtureReceiptResponse("fixtures/backend/google_receipt_ok.json").copy(requestDateMs = 1710000000000L)
        val dependencies = createDependencies(
            receiptResponse = AppActorBackendHttpResponse(
                body = receiptResponse,
                statusCode = 200,
                requestId = receiptResponse.requestId,
                signatureVerified = true,
            )
        )

        val result = dependencies.processor.purchase(Activity(), monthlyPackage())

        val success = result as AppActorPurchaseResult.Success
        assertEquals(1710000000000L, success.customerInfo.snapshotDate?.toEpochMilli())
        assertTrue(success.customerInfo.hasActiveEntitlement("premium"))
        assertEquals(listOf("token_123"), dependencies.acknowledgedTokens)
        assertTrue(dependencies.consumedTokens.isEmpty())
        assertTrue(dependencies.queueStore.snapshot().isEmpty())
        assertTrue(dependencies.ledgerStore.isPosted("user_android_123:google:com.appactor.pro.monthly:monthly001:token_123"))
        val receipt = dependencies.postedReceipts.single()
        assertEquals("purchase_flow", receipt.clientDeliverySource)
        assertTrue(receipt.clientPurchaseAttemptStartedAt?.isNotBlank() == true)
        assertTrue(receipt.clientObservedAt?.isNotBlank() == true)
        assertTrue(receipt.clientPurchaseAttemptId?.isNotBlank() == true)
        assertEquals(true, receipt.sdkOriginated)
        assertTrue(receipt.sdkVersion?.isNotBlank() == true)
    }

    @Test
    fun `purchase success refreshes observed time at completion`() = runBlocking {
        var now = 1_710_000_000_000L
        val completedAt = 1_710_000_120_000L
        val receiptResponse = fixtureReceiptResponse("fixtures/backend/google_receipt_ok.json")
        val dependencies = createDependencies(
            receiptResponse = AppActorBackendHttpResponse(
                body = receiptResponse,
                statusCode = 200,
                requestId = receiptResponse.requestId,
                signatureVerified = true,
            ),
            dateProviderMillis = { now },
        )
        coEvery { dependencies.storeAdapter.launchPurchase(any(), any()) } coAnswers {
            now = completedAt
            val request: AppActorStoreProductRequest = secondArg()
            AppActorStorePurchaseLaunchResult.Purchased(
                purchases = listOf(
                    AppActorStorePurchase(
                        productId = request.productId,
                        productType = request.productType,
                        purchaseToken = "token_observed_completion",
                        orderId = "GPA.observed.completion",
                        purchaseTimeMillis = completedAt,
                        purchaseState = com.appactor.android.billing.AppActorStorePurchaseState.Purchased,
                        basePlanId = request.basePlanId,
                        offerId = request.offerId,
                        priceAmountMicros = 4_990_000,
                        currencyCode = "USD",
                        isAcknowledged = false,
                        isAutoRenewing = true,
                        obfuscatedAccountId = request.obfuscatedAccountId,
                        rawPurchaseData = "{\"purchaseToken\":\"token_observed_completion\"}",
                        purchaseSignature = "signature_observed_completion",
                    )
                )
            )
        }

        dependencies.processor.purchase(Activity(), monthlyPackage())

        val receipt = dependencies.postedReceipts.single()
        assertEquals(AppActorBridgeReceiptEvent.millisToIso8601(1_710_000_000_000L), receipt.clientPurchaseAttemptStartedAt)
        assertEquals(AppActorBridgeReceiptEvent.millisToIso8601(completedAt), receipt.clientObservedAt)
    }

    @Test
    fun `purchase receipt includes cached storefront country code`() = runBlocking {
        val receiptResponse = fixtureReceiptResponse("fixtures/backend/google_receipt_ok.json")
        val dependencies = createDependencies(
            receiptResponse = AppActorBackendHttpResponse(
                body = receiptResponse,
                statusCode = 200,
                requestId = receiptResponse.requestId,
                signatureVerified = true,
            ),
            storefront = AppActorStorefront(
                store = AppActorStore.PlayStore,
                countryCode = "TR",
            ),
        )

        dependencies.processor.purchase(Activity(), monthlyPackage())

        assertEquals("TR", dependencies.postedReceipts.single().countryCode)
    }

    @Test
    fun `background purchase update posts null placement`() = runBlocking {
        val receiptResponse = fixtureReceiptResponse("fixtures/backend/google_receipt_ok.json")
        val dependencies = createDependencies(
            receiptResponse = AppActorBackendHttpResponse(
                body = receiptResponse,
                statusCode = 200,
                requestId = receiptResponse.requestId,
                signatureVerified = true,
            )
        )
        val purchase = AppActorStorePurchase(
            productId = "com.appactor.pro.monthly",
            productType = AppActorProductType.Subscription,
            purchaseToken = "token_background_update",
            orderId = "GPA.background.update",
            purchaseTimeMillis = 1_710_000_000_000,
            purchaseState = com.appactor.android.billing.AppActorStorePurchaseState.Purchased,
            basePlanId = "monthly001",
            offerId = "intro7d",
            isAcknowledged = false,
            isAutoRenewing = true,
            rawPurchaseData = "{\"purchaseToken\":\"token_background_update\"}",
            purchaseSignature = "signature_background_update",
        )

        dependencies.processor.processPurchaseUpdates(listOf(purchase))

        assertEquals("queue", dependencies.postedReceipts.single().sourceIntent)
        assertEquals("transaction_updates", dependencies.postedReceipts.single().clientDeliverySource)
        assertNull(dependencies.postedReceipts.single().placement)
    }

    @Test
    fun `purchase retryable error keeps queue and returns offline entitlement snapshot`() = runBlocking {
        val receiptResponse = fixtureReceiptResponse("fixtures/backend/google_receipt_retryable.json")
        val dependencies = createDependencies(
            receiptResponse = AppActorBackendHttpResponse(
                body = receiptResponse,
                statusCode = 200,
                requestId = receiptResponse.requestId,
                signatureVerified = true,
            )
        )

        val result = dependencies.processor.purchase(Activity(), monthlyPackage())

        val queued = result as AppActorPurchaseResult.Queued
        assertTrue(queued.customerInfo?.isComputedOffline == true)
        assertTrue(queued.customerInfo?.hasActiveEntitlement("premium") == true)
        assertEquals(1, dependencies.queueStore.pendingCount())
        assertEquals(4_990_000L, dependencies.queueStore.snapshot().single().priceAmountMicros)
        assertEquals("USD", dependencies.queueStore.snapshot().single().currencyCode)
        assertTrue(dependencies.acknowledgedTokens.isEmpty())
    }

    @Test
    fun `purchase permanent error dead letters queue item and throws`() = runBlocking {
        val receiptResponse = fixtureReceiptResponse("fixtures/backend/google_receipt_permanent.json")
        val dependencies = createDependencies(
            receiptResponse = AppActorBackendHttpResponse(
                body = receiptResponse,
                statusCode = 200,
                requestId = receiptResponse.requestId,
                signatureVerified = true,
            )
        )

        val error = runCatching {
            dependencies.processor.purchase(Activity(), monthlyPackage())
        }.exceptionOrNull()

        assertTrue(error is AppActorError.Unknown)
        val snapshot = dependencies.queueStore.snapshot()
        assertEquals(1, snapshot.size)
        assertEquals(com.appactor.android.storage.AppActorReceiptQueuePhase.DeadLettered, snapshot.single().phase)
        assertTrue(snapshot.single().lastError?.isNotBlank() == true)
        assertTrue(dependencies.acknowledgedTokens.isEmpty())
        assertFalse(snapshot.single().finishedOnDevice)
        assertFalse(dependencies.ledgerStore.isPosted("user_android_123:google:com.appactor.pro.monthly:monthly001:token_123"))
    }

    @Test
    fun `retry dead lettered items reposts a dead letter finished on device without finishing it again`() = runBlocking {
        val permanent = fixtureReceiptResponse("fixtures/backend/google_receipt_permanent.json")
        val ok = fixtureReceiptResponse("fixtures/backend/google_receipt_ok.json")
        val dependencies = createDependencies(
            receiptResponse = AppActorBackendHttpResponse(
                body = ok,
                statusCode = 200,
                requestId = ok.requestId,
                signatureVerified = true,
            ),
            receiptResponses = listOf(
                AppActorBackendHttpResponse(
                    body = permanent,
                    statusCode = 200,
                    requestId = permanent.requestId,
                    signatureVerified = true,
                ),
            ),
        )
        runCatching { dependencies.processor.purchase(Activity(), monthlyPackage()) }

        val retried = dependencies.processor.retryDeadLetteredItems()

        assertTrue(retried?.hasActiveEntitlement("premium") == true)
        assertEquals(2, dependencies.postedReceipts.size)
        assertEquals(listOf("token_123"), dependencies.acknowledgedTokens)
        assertTrue(dependencies.queueStore.snapshot().isEmpty())
        // A revived subscription is posted, and so recorded, without its base plan.
        assertTrue(dependencies.ledgerStore.isPosted("user_android_123:google:com.appactor.pro.monthly:token_123"))
    }

    @Test
    fun `rate limited receipt stays queued without finishing the purchase`() = runBlocking {
        val receiptResponse = fixtureReceiptResponse("fixtures/backend/google_receipt_ok.json")
        val dependencies = createDependencies(
            receiptResponse = AppActorBackendHttpResponse(
                body = receiptResponse,
                statusCode = 200,
                requestId = receiptResponse.requestId,
                signatureVerified = true,
            )
        )
        coEvery { dependencies.backendClient.postGoogleReceipt(any()) } throws AppActorBackendException.Http(
            statusCode = 429,
            requestId = "req_rate_limited",
            retryAfterSeconds = 30.0,
        )

        val result = dependencies.processor.purchase(Activity(), monthlyPackage())

        val queuedResult = result as AppActorPurchaseResult.Queued
        assertTrue(queuedResult.customerInfo?.isComputedOffline == true)
        val queued = dependencies.queueStore.snapshot().single()
        assertEquals(com.appactor.android.storage.AppActorReceiptQueuePhase.NeedsPost, queued.phase)
        assertTrue(dependencies.acknowledgedTokens.isEmpty())
        assertTrue(dependencies.consumedTokens.isEmpty())
        assertFalse(dependencies.ledgerStore.isPosted("user_android_123:google:com.appactor.pro.monthly:monthly001:token_123"))
        assertTrue((dependencies.queueStore.getRateLimitCooldownMillis() ?: 0L) > System.currentTimeMillis())
    }

    @Test
    fun `retry dead lettered items reposts a dead letter an older version marked posted`() = runBlocking {
        val receiptResponse = fixtureReceiptResponse("fixtures/backend/google_receipt_ok.json")
        val dependencies = createDependencies(
            receiptResponse = AppActorBackendHttpResponse(
                body = receiptResponse,
                statusCode = 200,
                requestId = receiptResponse.requestId,
                signatureVerified = true,
            ),
            identityStore = createMockIdentityStore(initialAppUserId = "appactor-anon-123"),
        )
        val deadLetter = legacyDeadLetterUnderPlaceholderId()
        dependencies.queueStore.upsert(deadLetter)
        // Legacy posted-ledger entry for a dead letter already finished on Play.
        dependencies.ledgerStore.markPosted(deadLetter.key)

        dependencies.processor.retryDeadLetteredItems()

        val posted = dependencies.postedReceipts.single()
        assertEquals("appactor-anon-123", posted.appUserId)
        // Legacy subscription entry carrying a guessed base plan.
        assertNull(posted.basePlanId)
        assertTrue(dependencies.acknowledgedTokens.isEmpty())
        assertTrue(dependencies.queueStore.snapshot().isEmpty())
    }

    @Test
    fun `request timeout on a receipt stays queued without finishing the purchase`() = runBlocking {
        val receiptResponse = fixtureReceiptResponse("fixtures/backend/google_receipt_ok.json")
        val dependencies = createDependencies(
            receiptResponse = AppActorBackendHttpResponse(
                body = receiptResponse,
                statusCode = 200,
                requestId = receiptResponse.requestId,
                signatureVerified = true,
            )
        )
        coEvery { dependencies.backendClient.postGoogleReceipt(any()) } throws AppActorBackendException.Http(statusCode = 408)

        dependencies.processor.purchase(Activity(), monthlyPackage())

        assertEquals(
            com.appactor.android.storage.AppActorReceiptQueuePhase.NeedsPost,
            dependencies.queueStore.snapshot().single().phase,
        )
        assertTrue(dependencies.acknowledgedTokens.isEmpty())
    }

    @Test
    fun `purchase update without a base plan joins the queued purchase flow item`() = runBlocking {
        val receiptResponse = fixtureReceiptResponse("fixtures/backend/google_receipt_ok.json")
        val dependencies = createDependencies(
            receiptResponse = AppActorBackendHttpResponse(
                body = receiptResponse,
                statusCode = 200,
                requestId = receiptResponse.requestId,
                signatureVerified = true,
            )
        )
        coEvery { dependencies.backendClient.postGoogleReceipt(any()) } throws AppActorBackendException.Http(
            statusCode = 429,
            retryAfterSeconds = 30.0,
        )
        dependencies.processor.purchase(Activity(), monthlyPackage())
        val queued = dependencies.queueStore.snapshot().single()

        dependencies.processor.processPurchaseUpdates(
            listOf(planlessMonthlyPurchase())
        )

        assertEquals(listOf(queued.key), dependencies.queueStore.snapshot().map { it.key })
        assertEquals("monthly001", dependencies.queueStore.snapshot().single().basePlanId)
    }

    @Test
    fun `purchase skips repost when duplicate token is already marked posted`() = runBlocking {
        val customerEnvelope = fixtureCustomerEnvelope("fixtures/backend/customer_android_active.json")
        val dependencies = createDependencies(
            receiptResponse = AppActorBackendHttpResponse(
                body = fixtureReceiptResponse("fixtures/backend/google_receipt_ok.json"),
                statusCode = 200,
                requestId = "unused",
                signatureVerified = true,
            ),
            customerResponse = AppActorBackendHttpResponse(
                body = customerEnvelope,
                statusCode = 200,
                requestId = customerEnvelope.requestId,
                signatureVerified = true,
            ),
        )
        dependencies.ledgerStore.markPosted(
            "user_android_123:" + AppActorReceiptQueueItem.makeKey(
                purchaseToken = "token_123",
                productId = "com.appactor.pro.monthly",
                basePlanId = "monthly001",
                orderId = "GPA.1234",
                purchaseTime = "1710000000000",
            )
        )

        val result = dependencies.processor.purchase(Activity(), monthlyPackage())

        val success = result as AppActorPurchaseResult.Success
        assertTrue(success.customerInfo.hasActiveEntitlement("premium"))
        assertEquals(0, dependencies.postedReceipts.size)
        assertEquals(listOf("user_android_123"), dependencies.fetchedCustomers)
        assertTrue(dependencies.queueStore.snapshot().isEmpty())
    }

    @Test
    fun `purchase updates repost same token when order id advances`() = runBlocking {
        val receiptResponse = fixtureReceiptResponse("fixtures/backend/google_receipt_ok.json")
        val dependencies = createDependencies(
            receiptResponse = AppActorBackendHttpResponse(
                body = receiptResponse,
                statusCode = 200,
                requestId = receiptResponse.requestId,
                signatureVerified = true,
            ),
        )
        val original = AppActorStorePurchase(
            productId = "com.appactor.pro.monthly",
            productType = AppActorProductType.Subscription,
            purchaseToken = "token_same_chain_123",
            orderId = "GPA.same.chain.0",
            purchaseTimeMillis = 1_710_000_000_000,
            purchaseState = com.appactor.android.billing.AppActorStorePurchaseState.Purchased,
            basePlanId = "monthly001",
            offerId = "intro7d",
            isAcknowledged = false,
            isAutoRenewing = true,
            rawPurchaseData = "{\"purchaseToken\":\"token_same_chain_123\"}",
            purchaseSignature = "signature_same_chain_0",
        )
        val renewal = original.copy(
            orderId = "GPA.same.chain.1",
            purchaseTimeMillis = 1_710_086_400_000,
            rawPurchaseData = "{\"purchaseToken\":\"token_same_chain_123\",\"renewal\":true}",
            purchaseSignature = "signature_same_chain_1",
        )

        dependencies.processor.processPurchaseUpdates(listOf(original))
        dependencies.processor.processPurchaseUpdates(listOf(renewal))

        assertEquals(2, dependencies.postedReceipts.size)
        assertEquals(listOf("GPA.same.chain.0", "GPA.same.chain.1"), dependencies.postedReceipts.map { it.orderId })
        assertEquals(
            listOf(
                "user_android_123:google:com.appactor.pro.monthly:monthly001:token_same_chain_123",
                "user_android_123:google:com.appactor.pro.monthly:monthly001:token_same_chain_123:orderId=GPA.same.chain.0",
                "user_android_123:google:com.appactor.pro.monthly:monthly001:token_same_chain_123:orderId=GPA.same.chain.1",
            ),
            dependencies.ledgerStore.snapshot().keys.sorted(),
        )
    }

    @Test
    fun `queued same token renewal keeps first unposted event when second arrives`() = runBlocking {
        val retryableResponse = fixtureReceiptResponse("fixtures/backend/google_receipt_retryable.json")
        val dependencies = createDependencies(
            receiptResponse = AppActorBackendHttpResponse(
                body = retryableResponse,
                statusCode = 200,
                requestId = retryableResponse.requestId,
                signatureVerified = true,
            ),
            receiptResponses = listOf(
                AppActorBackendHttpResponse(
                    body = retryableResponse,
                    statusCode = 200,
                    requestId = retryableResponse.requestId,
                    signatureVerified = true,
                ),
                AppActorBackendHttpResponse(
                    body = retryableResponse,
                    statusCode = 200,
                    requestId = retryableResponse.requestId,
                    signatureVerified = true,
                ),
            ),
        )
        val firstRenewal = AppActorStorePurchase(
            productId = "com.appactor.pro.monthly",
            productType = AppActorProductType.Subscription,
            purchaseToken = "token_same_queued_chain_123",
            orderId = "GPA.same.queued.0",
            purchaseTimeMillis = 1_710_000_000_000,
            purchaseState = com.appactor.android.billing.AppActorStorePurchaseState.Purchased,
            basePlanId = "monthly001",
            offerId = "intro7d",
            isAcknowledged = false,
            isAutoRenewing = true,
            rawPurchaseData = "{\"purchaseToken\":\"token_same_queued_chain_123\"}",
            purchaseSignature = "signature_same_queued_0",
        )
        val secondRenewal = firstRenewal.copy(
            orderId = "GPA.same.queued.1",
            purchaseTimeMillis = 1_710_086_400_000,
            rawPurchaseData = "{\"purchaseToken\":\"token_same_queued_chain_123\",\"renewal\":true}",
            purchaseSignature = "signature_same_queued_1",
        )

        dependencies.processor.processPurchaseUpdates(listOf(firstRenewal))
        dependencies.processor.processPurchaseUpdates(listOf(secondRenewal))

        val queued = dependencies.queueStore.snapshot().sortedBy { it.orderId }
        assertEquals(2, dependencies.postedReceipts.size)
        assertEquals(2, queued.size)
        assertEquals(listOf("GPA.same.queued.0", "GPA.same.queued.1"), queued.map { it.orderId })
        assertEquals(
            listOf(firstRenewal, secondRenewal).map { purchase ->
                AppActorReceiptQueueItem.makeKey(
                    purchaseToken = purchase.purchaseToken,
                    productId = purchase.productId,
                    basePlanId = purchase.basePlanId,
                    orderId = purchase.orderId,
                    purchaseTime = purchase.purchaseTimeMillis.toString(),
                )
            },
            queued.map { it.key },
        )
    }

    @Test
    fun `purchase updates post immediately with resolved local identity`() = runBlocking {
        val purchase = AppActorStorePurchase(
            productId = "com.appactor.pro.monthly",
            productType = AppActorProductType.Subscription,
            purchaseToken = "token_gate_123",
            orderId = "GPA.gate.123",
            purchaseTimeMillis = 1_710_000_000_000,
            purchaseState = com.appactor.android.billing.AppActorStorePurchaseState.Purchased,
            basePlanId = "monthly001",
            offerId = "intro7d",
            priceAmountMicros = 4_990_000,
            currencyCode = "USD",
            isAcknowledged = false,
            isAutoRenewing = true,
            obfuscatedAccountId = appActorGoogleObfuscatedAccountId("user_android_123"),
            rawPurchaseData = "{\"purchaseToken\":\"token_gate_123\"}",
            purchaseSignature = "signature_gate_123",
        )
        val dependencies = createDependencies(
            receiptResponse = AppActorBackendHttpResponse(
                body = fixtureReceiptResponse("fixtures/backend/google_receipt_ok.json"),
                statusCode = 200,
                requestId = "req_identity_gate",
                signatureVerified = true,
            ),
        )

        val info = dependencies.processor.processPurchaseUpdates(listOf(purchase))

        assertTrue(info?.hasActiveEntitlement("premium") == true)
        assertEquals(1, dependencies.postedReceipts.size)
        assertEquals("queue", dependencies.postedReceipts.single().sourceIntent)
        assertEquals("transaction_updates", dependencies.postedReceipts.single().clientDeliverySource)
        assertNull(dependencies.postedReceipts.single().clientPurchaseAttemptStartedAt)
        assertEquals(4_990_000L, dependencies.postedReceipts.single().priceAmountMicros)
        assertEquals("USD", dependencies.postedReceipts.single().currency)
    }

    @Test
    fun `purchase updates post merged higher priority source intent`() = runBlocking {
        val purchase = AppActorStorePurchase(
            productId = "com.appactor.pro.monthly",
            productType = AppActorProductType.Subscription,
            purchaseToken = "token_gate_123",
            orderId = "GPA.gate.123",
            purchaseTimeMillis = 1_710_000_000_000,
            purchaseState = com.appactor.android.billing.AppActorStorePurchaseState.Purchased,
            basePlanId = "monthly001",
            offerId = "intro7d",
            priceAmountMicros = 4_990_000,
            currencyCode = "USD",
            isAcknowledged = false,
            isAutoRenewing = true,
            rawPurchaseData = "{\"purchaseToken\":\"token_gate_123\"}",
            purchaseSignature = "signature_gate_123",
        )
        val dependencies = createDependencies(
            receiptResponse = AppActorBackendHttpResponse(
                body = fixtureReceiptResponse("fixtures/backend/google_receipt_ok.json"),
                statusCode = 200,
                requestId = "req_merged_intent",
                signatureVerified = true,
            ),
        )
        dependencies.queueStore.upsert(
            AppActorReceiptQueueItem(
                key = AppActorReceiptQueueItem.makeKey(
                    purchaseToken = purchase.purchaseToken,
                    productId = purchase.productId,
                    basePlanId = purchase.basePlanId,
                ),
                appUserId = "user_android_123",
                packageName = context.packageName,
                environment = "production",
                productId = purchase.productId,
                productType = AppActorProductType.Subscription.wireValue,
                purchaseToken = purchase.purchaseToken,
                purchaseTime = purchase.purchaseTimeMillis.toString(),
                purchaseState = "PURCHASED",
                orderId = purchase.orderId,
                basePlanId = purchase.basePlanId,
                offerId = purchase.offerId,
                sourceIntent = "purchase",
                idempotencyKey = "google:${purchase.productId}:${purchase.basePlanId}:${purchase.purchaseToken}",
                createdAtMillis = 1_710_000_000_000,
                lastUpdatedAtMillis = 1_710_000_000_000,
                phase = com.appactor.android.storage.AppActorReceiptQueuePhase.NeedsPost,
            )
        )

        dependencies.processor.processPurchaseUpdates(listOf(purchase))

        assertEquals(1, dependencies.postedReceipts.size)
        assertEquals("purchase", dependencies.postedReceipts.single().sourceIntent)
        assertNull(dependencies.postedReceipts.single().clientDeliverySource)
        assertNull(dependencies.postedReceipts.single().clientPurchaseAttemptStartedAt)
        assertNull(dependencies.postedReceipts.single().clientPurchaseAttemptId)
        assertNull(dependencies.postedReceipts.single().placement)
    }

    @Test
    fun `pending purchase update keeps original attempt and refreshes observed time`() = runBlocking {
        val pendingPrefs = context.appActorPreferences("com.appactor.android.pending_purchases")
        val attemptStartedAt = 1_710_000_000_000L
        val pendingRecordedAt = 1_710_000_030_000L
        val completedAt = 1_710_003_600_000L
        pendingPrefs.edit()
            .clear()
            .putString(
                "token_pending_modern_123",
                "com.appactor.pro.monthly|$pendingRecordedAt|$attemptStartedAt|attempt-google-pending||${PendingPurchaseEntry.encodePlacement("paywall_pending")}",
            )
            .apply()

        try {
            val receiptResponse = fixtureReceiptResponse("fixtures/backend/google_receipt_ok.json")
            val dependencies = createDependencies(
                receiptResponse = AppActorBackendHttpResponse(
                    body = receiptResponse,
                    statusCode = 200,
                    requestId = receiptResponse.requestId,
                    signatureVerified = true,
                ),
                dateProviderMillis = { completedAt },
            )
            val purchase = AppActorStorePurchase(
                productId = "com.appactor.pro.monthly",
                productType = AppActorProductType.Subscription,
                purchaseToken = "token_pending_modern_123",
                orderId = "GPA.pending.modern.1234",
                purchaseTimeMillis = completedAt,
                purchaseState = com.appactor.android.billing.AppActorStorePurchaseState.Purchased,
                basePlanId = "monthly001",
                offerId = "intro7d",
                isAcknowledged = false,
                isAutoRenewing = true,
                rawPurchaseData = "{\"purchaseToken\":\"token_pending_modern_123\"}",
                purchaseSignature = "signature_pending_modern_123",
            )

            dependencies.processor.processPurchaseUpdates(listOf(purchase))

            val receipt = dependencies.postedReceipts.single()
            assertEquals("purchase", receipt.sourceIntent)
            assertEquals("transaction_updates", receipt.clientDeliverySource)
            assertEquals(AppActorBridgeReceiptEvent.millisToIso8601(attemptStartedAt), receipt.clientPurchaseAttemptStartedAt)
            assertEquals(AppActorBridgeReceiptEvent.millisToIso8601(completedAt), receipt.clientObservedAt)
            assertEquals("attempt-google-pending", receipt.clientPurchaseAttemptId)
            assertNull(receipt.placement)
            assertFalse(pendingPrefs.contains("token_pending_modern_123"))
        } finally {
            pendingPrefs.edit().clear().apply()
        }
    }

    @Test
    fun `pending purchase update posts with captured app user after identity changes`() = runBlocking {
        val pendingPrefs = context.appActorPreferences("com.appactor.android.pending_purchases")
        val attemptStartedAt = 1_710_000_000_000L
        val pendingRecordedAt = 1_710_000_030_000L
        val completedAt = 1_710_003_600_000L
        pendingPrefs.edit()
            .clear()
            .putString(
                "token_pending_identity_123",
                "com.appactor.pro.monthly|$pendingRecordedAt|$attemptStartedAt|attempt-google-pending-identity|${PendingPurchaseEntry.encodeAppUserId("user_old")}",
            )
            .apply()

        try {
            val receiptResponse = fixtureReceiptResponse("fixtures/backend/google_receipt_ok.json")
            val dependencies = createDependencies(
                receiptResponse = AppActorBackendHttpResponse(
                    body = receiptResponse,
                    statusCode = 200,
                    requestId = receiptResponse.requestId,
                    signatureVerified = true,
                ),
                identityStore = createMockIdentityStore(initialAppUserId = "user_new"),
                dateProviderMillis = { completedAt },
            )
            val deferredCallbacks = mutableListOf<Pair<String, String?>>()
            dependencies.processor.onDeferredPurchaseResolved = { productId, customerInfo ->
                deferredCallbacks += productId to customerInfo.appUserId
            }
            val purchase = AppActorStorePurchase(
                productId = "com.appactor.pro.monthly",
                productType = AppActorProductType.Subscription,
                purchaseToken = "token_pending_identity_123",
                orderId = "GPA.pending.identity.1234",
                purchaseTimeMillis = completedAt,
                purchaseState = com.appactor.android.billing.AppActorStorePurchaseState.Purchased,
                basePlanId = "monthly001",
                offerId = "intro7d",
                isAcknowledged = false,
                isAutoRenewing = true,
                rawPurchaseData = "{\"purchaseToken\":\"token_pending_identity_123\"}",
                purchaseSignature = "signature_pending_identity_123",
            )

            val result = dependencies.processor.processLivePurchaseUpdates(listOf(purchase))

            val receipt = dependencies.postedReceipts.single()
            assertEquals("user_old", receipt.appUserId)
            assertEquals("user_old", result?.appUserId)
            assertEquals("purchase", receipt.sourceIntent)
            assertEquals("transaction_updates", receipt.clientDeliverySource)
            assertEquals("attempt-google-pending-identity", receipt.clientPurchaseAttemptId)
            assertTrue(deferredCallbacks.isEmpty())
            assertFalse(pendingPrefs.contains("token_pending_identity_123"))
        } finally {
            pendingPrefs.edit().clear().apply()
        }
    }

    @Test
    fun `legacy pending purchase update keeps purchase intent without synthetic update context`() = runBlocking {
        val pendingPrefs = context.appActorPreferences("com.appactor.android.pending_purchases")
        val pendingRecordedAt = 1_710_000_030_000L
        val completedAt = 1_710_003_600_000L
        pendingPrefs.edit()
            .clear()
            .putString(
                "token_pending_legacy_123",
                "com.appactor.pro.monthly|$pendingRecordedAt",
            )
            .apply()

        try {
            val receiptResponse = fixtureReceiptResponse("fixtures/backend/google_receipt_ok.json")
            val dependencies = createDependencies(
                receiptResponse = AppActorBackendHttpResponse(
                    body = receiptResponse,
                    statusCode = 200,
                    requestId = receiptResponse.requestId,
                    signatureVerified = true,
                ),
                dateProviderMillis = { completedAt },
            )
            val purchase = AppActorStorePurchase(
                productId = "com.appactor.pro.monthly",
                productType = AppActorProductType.Subscription,
                purchaseToken = "token_pending_legacy_123",
                orderId = "GPA.pending.legacy.1234",
                purchaseTimeMillis = completedAt,
                purchaseState = com.appactor.android.billing.AppActorStorePurchaseState.Purchased,
                basePlanId = "monthly001",
                offerId = "intro7d",
                isAcknowledged = false,
                isAutoRenewing = true,
                rawPurchaseData = "{\"purchaseToken\":\"token_pending_legacy_123\"}",
                purchaseSignature = "signature_pending_legacy_123",
            )

            dependencies.processor.processPurchaseUpdates(listOf(purchase))

            val receipt = dependencies.postedReceipts.single()
            assertEquals("purchase", receipt.sourceIntent)
            assertNull(receipt.clientDeliverySource)
            assertNull(receipt.clientPurchaseAttemptStartedAt)
            assertNull(receipt.clientObservedAt)
            assertNull(receipt.clientPurchaseAttemptId)
            assertNull(receipt.sdkOriginated)
            assertNull(receipt.sdkVersion)
            assertFalse(pendingPrefs.contains("token_pending_legacy_123"))
        } finally {
            pendingPrefs.edit().clear().apply()
        }
    }

    @Test
    fun `startup sync posts pending purchase with original attempt context`() = runBlocking {
        val pendingPrefs = context.appActorPreferences("com.appactor.android.pending_purchases")
        val attemptStartedAt = 1_710_000_000_000L
        val pendingRecordedAt = 1_710_000_030_000L
        val completedAt = 1_710_003_600_000L
        pendingPrefs.edit()
            .clear()
            .putString(
                "token_pending_startup_sync",
                "com.appactor.pro.monthly|$pendingRecordedAt|$attemptStartedAt|attempt-google-startup-sync",
            )
            .apply()

        try {
            val receiptResponse = fixtureReceiptResponse("fixtures/backend/google_receipt_ok.json")
            val activePurchase = AppActorStorePurchase(
                productId = "com.appactor.pro.monthly",
                productType = AppActorProductType.Subscription,
                purchaseToken = "token_pending_startup_sync",
                orderId = "GPA.pending.startup.sync",
                purchaseTimeMillis = completedAt,
                purchaseState = com.appactor.android.billing.AppActorStorePurchaseState.Purchased,
                basePlanId = "monthly001",
                offerId = "intro7d",
                isAcknowledged = false,
                isAutoRenewing = true,
                rawPurchaseData = "{\"purchaseToken\":\"token_pending_startup_sync\"}",
                purchaseSignature = "signature_pending_startup_sync",
            )
            val dependencies = createDependencies(
                receiptResponse = AppActorBackendHttpResponse(
                    body = receiptResponse,
                    statusCode = 200,
                    requestId = receiptResponse.requestId,
                    signatureVerified = true,
                ),
                activePurchases = listOf(activePurchase),
                dateProviderMillis = { completedAt },
            )

            val info = dependencies.processor.syncCurrentPurchases()

            assertTrue(info?.hasActiveEntitlement("premium") == true)
            assertTrue(dependencies.syncRequests.isEmpty())
            val receipt = dependencies.postedReceipts.single()
            assertEquals("purchase", receipt.sourceIntent)
            assertEquals("transaction_updates", receipt.clientDeliverySource)
            assertEquals(AppActorBridgeReceiptEvent.millisToIso8601(attemptStartedAt), receipt.clientPurchaseAttemptStartedAt)
            assertEquals(AppActorBridgeReceiptEvent.millisToIso8601(completedAt), receipt.clientObservedAt)
            assertEquals("attempt-google-startup-sync", receipt.clientPurchaseAttemptId)
            assertFalse(pendingPrefs.contains("token_pending_startup_sync"))
        } finally {
            pendingPrefs.edit().clear().apply()
        }
    }

    @Test
    fun `startup sync posts pending purchase with captured app user after identity changes`() = runBlocking {
        val pendingPrefs = context.appActorPreferences("com.appactor.android.pending_purchases")
        val attemptStartedAt = 1_710_000_000_000L
        val pendingRecordedAt = 1_710_000_030_000L
        val completedAt = 1_710_003_600_000L
        pendingPrefs.edit()
            .clear()
            .putString(
                "token_pending_startup_identity",
                "com.appactor.pro.monthly|$pendingRecordedAt|$attemptStartedAt|attempt-google-startup-identity|${PendingPurchaseEntry.encodeAppUserId("user_old")}",
            )
            .apply()

        try {
            val receiptResponse = fixtureReceiptResponse("fixtures/backend/google_receipt_ok.json")
            val activePurchase = AppActorStorePurchase(
                productId = "com.appactor.pro.monthly",
                productType = AppActorProductType.Subscription,
                purchaseToken = "token_pending_startup_identity",
                orderId = "GPA.pending.startup.identity",
                purchaseTimeMillis = completedAt,
                purchaseState = com.appactor.android.billing.AppActorStorePurchaseState.Purchased,
                basePlanId = "monthly001",
                offerId = "intro7d",
                isAcknowledged = false,
                isAutoRenewing = true,
                rawPurchaseData = "{\"purchaseToken\":\"token_pending_startup_identity\"}",
                purchaseSignature = "signature_pending_startup_identity",
            )
            val dependencies = createDependencies(
                receiptResponse = AppActorBackendHttpResponse(
                    body = receiptResponse,
                    statusCode = 200,
                    requestId = receiptResponse.requestId,
                    signatureVerified = true,
                ),
                activePurchases = listOf(activePurchase),
                identityStore = createMockIdentityStore(initialAppUserId = "user_new"),
                dateProviderMillis = { completedAt },
            )
            val deferredCallbacks = mutableListOf<Pair<String, String?>>()
            dependencies.processor.onDeferredPurchaseResolved = { productId, customerInfo ->
                deferredCallbacks += productId to customerInfo.appUserId
            }

            dependencies.processor.syncCurrentPurchases()

            val receipt = dependencies.postedReceipts.single()
            assertEquals("user_old", receipt.appUserId)
            assertEquals("purchase", receipt.sourceIntent)
            assertEquals("transaction_updates", receipt.clientDeliverySource)
            assertEquals("attempt-google-startup-identity", receipt.clientPurchaseAttemptId)
            assertTrue(deferredCallbacks.isEmpty())
            assertFalse(pendingPrefs.contains("token_pending_startup_identity"))
        } finally {
            pendingPrefs.edit().clear().apply()
        }
    }

    @Test
    fun `drain posts another user's queued receipt without reporting their customer info`() = runBlocking {
        val receiptResponse = fixtureReceiptResponse("fixtures/backend/google_receipt_ok.json")
        val dependencies = createDependencies(
            receiptResponse = AppActorBackendHttpResponse(
                body = receiptResponse,
                statusCode = 200,
                requestId = receiptResponse.requestId,
                signatureVerified = true,
            ),
            identityStore = createMockIdentityStore(initialAppUserId = "appactor-anon-next"),
        )
        dependencies.queueStore.upsert(purchaseFlowReceipt(token = "token_signed_out_1", appUserId = "user_signed_out"))
        dependencies.queueStore.upsert(purchaseFlowReceipt(token = "token_signed_out_2", appUserId = "user_signed_out"))

        // One item per batch: a batch that reports nothing must not end the drain.
        val drained = dependencies.processor.drainAll(limit = 1)

        assertEquals(listOf("user_signed_out", "user_signed_out"), dependencies.postedReceipts.map { it.appUserId })
        assertNull(drained)
        assertEquals("appactor-anon-next", dependencies.identityStore.currentAppUserId)
    }

    @Test
    fun `a purchase queued by the purchase flow stays with its buyer when seen for another user`() = runBlocking {
        val receiptResponse = fixtureReceiptResponse("fixtures/backend/google_receipt_ok.json")
        val dependencies = createDependencies(
            receiptResponse = AppActorBackendHttpResponse(
                body = receiptResponse,
                statusCode = 200,
                requestId = receiptResponse.requestId,
                signatureVerified = true,
            ),
            identityStore = createMockIdentityStore(initialAppUserId = "user_b"),
        )
        val queued = purchaseFlowReceipt(token = "token_bought_by_a", appUserId = "user_a")
        dependencies.queueStore.upsert(queued.copy(nextRetryAtMillis = System.currentTimeMillis() + 60_000L))

        dependencies.processor.processLivePurchaseUpdates(listOf(queued.toStorePurchase()))

        assertTrue(dependencies.postedReceipts.isEmpty())
        assertEquals("user_a", dependencies.queueStore.get(queued.key)?.appUserId)
    }

    @Test
    fun deferredPlayApprovalStaysWithTheOriginatingProjectBeforeAnyReceiptExists() = runBlocking {
        val config = AppActorConfiguration(context, "pk_test_123")
        val pending = AppActorPendingPurchaseRegistry(config)
        val now = System.currentTimeMillis()
        pending.putPendingEntry("deferred", "monthly|$now")
        pending.putPendingEntry("expired", "monthly|0")
        pending.persist()
        val other = AppActorAtomicJsonReceiptQueueStore(context, File(config.storageDirectory, "projects/other"))
        assertFalse(other.pendingInAnotherProject("expired"))
        assertTrue(other.pendingInAnotherProject("deferred"))
        assertFalse(AppActorAtomicJsonReceiptQueueStore(context, config.storageDirectory).pendingInAnotherProject("deferred"))
        assertTrue(pending.hasPendingEntryForUser("deferred", "alice"))
    }

    @Test
    fun playRedeliveryCannotMoveAnUnfinishedPurchaseToAnotherProject() = runBlocking {
        val root = File(context.noBackupFilesDir, "appactor")
        val original = AppActorAtomicJsonReceiptQueueStore(context, root)
        val queued = purchaseFlowReceipt(token = "paid_by_a", appUserId = "alice")
        original.upsert(queued)
        val purchase = queued.toStorePurchase().copy(isAcknowledged = false)
        val response = fixtureReceiptResponse("fixtures/backend/google_receipt_ok.json")
        val next = createDependencies(
            directory = File(root, "projects/other"),
            activePurchases = listOf(purchase),
            receiptResponse = AppActorBackendHttpResponse(response, 200, signatureVerified = true),
        )

        next.processor.syncCurrentPurchases(unfinishedOnly = true)
        next.processor.syncLifecyclePurchases(isLaunch = true)
        next.processor.processLivePurchaseUpdates(listOf(purchase))

        assertTrue(next.syncRequests.isEmpty())
        assertTrue(next.postedReceipts.isEmpty())
        assertTrue(next.acknowledgedTokens.isEmpty())
        assertTrue(next.queueStore.snapshot().isEmpty())
        assertEquals("paid_by_a", original.snapshot().single().purchaseToken)
    }

    @Test
    fun `unfinished only sync leaves finished and queued purchases out of the bulk sync`() = runBlocking {
        val restoreResponse = fixtureRestoreResponse("fixtures/backend/google_restore_sample.json")
        val receiptResponse = fixtureReceiptResponse("fixtures/backend/google_receipt_ok.json")
        val queued = purchaseFlowReceipt(token = "token_queued", appUserId = "user_signed_out")
        val newPurchase = queued.toStorePurchase().copy(purchaseToken = "token_new", orderId = "GPA.new")
        val dependencies = createDependencies(
            receiptResponse = AppActorBackendHttpResponse(
                body = receiptResponse,
                statusCode = 200,
                requestId = receiptResponse.requestId,
                signatureVerified = true,
            ),
            activePurchases = listOf(
                newPurchase.copy(purchaseToken = "token_finished", orderId = "GPA.finished", isAcknowledged = true),
                queued.toStorePurchase(),
                newPurchase,
            ),
            syncResponse = AppActorBackendHttpResponse(
                body = AppActorGoogleSyncResponseDTO(
                    customer = restoreResponse.customer,
                    syncedCount = 1,
                    requestId = "req_sync_unfinished",
                ),
                statusCode = 200,
                requestId = "req_sync_unfinished",
                signatureVerified = true,
            ),
            identityStore = createMockIdentityStore(initialAppUserId = "appactor-anon-next"),
        )
        dependencies.queueStore.upsert(queued)

        dependencies.processor.syncCurrentPurchases(unfinishedOnly = true)

        assertEquals(listOf("token_new"), dependencies.syncRequests.single().purchases.map { it.purchaseToken })
        assertEquals("user_signed_out", dependencies.postedReceipts.single { it.purchaseToken == "token_queued" }.appUserId)
        assertEquals("appactor-anon-next", dependencies.identityStore.currentAppUserId)
    }

    @Test
    fun `unfinished only sync still syncs the current user's queued purchase waiting out a backoff`() = runBlocking {
        val restoreResponse = fixtureRestoreResponse("fixtures/backend/google_restore_sample.json")
        val receiptResponse = fixtureReceiptResponse("fixtures/backend/google_receipt_ok.json")
        val queued = purchaseFlowReceipt(token = "token_backoff", appUserId = "user_android_123")
        val dependencies = createDependencies(
            receiptResponse = AppActorBackendHttpResponse(
                body = receiptResponse,
                statusCode = 200,
                requestId = receiptResponse.requestId,
                signatureVerified = true,
            ),
            activePurchases = listOf(queued.toStorePurchase()),
            syncResponse = AppActorBackendHttpResponse(
                body = AppActorGoogleSyncResponseDTO(
                    customer = restoreResponse.customer,
                    syncedCount = 1,
                    requestId = "req_sync_backoff",
                ),
                statusCode = 200,
                requestId = "req_sync_backoff",
                signatureVerified = true,
            ),
        )
        dependencies.queueStore.upsert(queued.copy(retryCount = 3, nextRetryAtMillis = System.currentTimeMillis() + 60_000L))

        dependencies.processor.syncCurrentPurchases(unfinishedOnly = true)

        assertEquals(listOf("token_backoff"), dependencies.syncRequests.single().purchases.map { it.purchaseToken })
    }

    @Test
    fun `attributed queued receipt is excluded from bulk sync and drains via receipt endpoint with screenContext intact`() = runBlocking {
        val restoreResponse = fixtureRestoreResponse("fixtures/backend/google_restore_sample.json")
        val receiptResponse = fixtureReceiptResponse("fixtures/backend/google_receipt_ok.json")
        val attributedContext = AppActorScreenContext(
            placementId = "onboarding",
            campaignId = "11111111-1111-7111-8111-111111111111",
            variantId = "22222222-2222-7222-8222-222222222222",
            splitVersion = 2,
            presentationId = "pres_sync_1",
            screenId = "paywall_main",
            revisionId = "33333333-3333-7333-8333-333333333333",
            buildId = "44444444-4444-7444-8444-444444444444",
            environment = "production",
            packageKey = "pro_monthly",
        )
        var now = 1_000_000L
        val attributed = purchaseFlowReceipt(token = "token_attributed", appUserId = "user_android_123").copy(
            retryCount = 1,
            nextRetryAtMillis = now + 60_000L,
            screenContext = attributedContext,
        )
        val unattributed = purchaseFlowReceipt(token = "token_plain", appUserId = "user_android_123").copy(
            orderId = "GPA.plain",
            retryCount = 1,
            nextRetryAtMillis = now + 60_000L,
        )
        val dependencies = createDependencies(
            receiptResponse = AppActorBackendHttpResponse(
                body = receiptResponse,
                statusCode = 200,
                requestId = receiptResponse.requestId,
                signatureVerified = true,
            ),
            activePurchases = listOf(attributed.toStorePurchase(), unattributed.toStorePurchase()),
            syncResponse = AppActorBackendHttpResponse(
                body = AppActorGoogleSyncResponseDTO(
                    customer = restoreResponse.customer,
                    syncedCount = 1,
                    requestId = "req_sync_attributed",
                ),
                statusCode = 200,
                requestId = "req_sync_attributed",
                signatureVerified = true,
            ),
            dateProviderMillis = { now },
        )
        dependencies.queueStore.upsert(attributed)
        dependencies.queueStore.upsert(unattributed)

        dependencies.processor.syncCurrentPurchases(unfinishedOnly = true)
        dependencies.processor.syncLifecyclePurchasesWithSnapshot(isLaunch = false)

        // Only the unattributed item enters bulk /sync/google; attributed item stays queued.
        assertTrue(dependencies.syncRequests.all { req -> req.purchases.none { it.purchaseToken == "token_attributed" } })
        assertTrue(dependencies.syncRequests.any { req -> req.purchases.any { it.purchaseToken == "token_plain" } })
        assertEquals(attributedContext, dependencies.queueStore.get(attributed.key)?.screenContext)
        assertTrue(dependencies.postedReceipts.isEmpty())

        // Once backoff expires, the receipt queue drains it via /v1/payment/receipts/google with all 10 fields intact.
        now += 61_000L
        dependencies.processor.drainAll()
        val posted = dependencies.postedReceipts.single { it.purchaseToken == "token_attributed" }
        assertEquals(attributedContext, posted.screenContext)
    }

    @Test
    fun `cancelled screen purchase strips screenContext so unrelated update in 30s grace never inherits it`() = runBlocking {
        val receiptResponse = fixtureReceiptResponse("fixtures/backend/google_receipt_ok.json")
        val screenContext = AppActorScreenContext(
            placementId = "onboarding",
            campaignId = "11111111-1111-7111-8111-111111111111",
            variantId = "22222222-2222-7222-8222-222222222222",
            splitVersion = 1,
            presentationId = "pres_cancelled",
            screenId = "paywall_main",
            revisionId = "33333333-3333-7333-8333-333333333333",
            buildId = "44444444-4444-7444-8444-444444444444",
            environment = "production",
            packageKey = "pro_monthly",
        )
        val dependencies = createDependencies(
            receiptResponse = AppActorBackendHttpResponse(
                body = receiptResponse,
                statusCode = 200,
                requestId = receiptResponse.requestId,
                signatureVerified = true,
            ),
        )
        coEvery { dependencies.storeAdapter.launchPurchase(any(), any()) } throws CancellationException("purchase cancelled")

        val cancelled = runCatching {
            dependencies.processor.purchase(
                activity = Activity(),
                appActorPackage = monthlyPackage(),
                screenContext = screenContext,
            )
        }.exceptionOrNull()
        assertTrue(cancelled is CancellationException)

        dependencies.processor.processPurchaseUpdates(
            listOf(
                AppActorStorePurchase(
                    productId = "com.appactor.pro.monthly",
                    productType = AppActorProductType.Subscription,
                    purchaseToken = "token_unrelated_after_cancel",
                    orderId = "GPA.unrelated.cancel",
                    purchaseTimeMillis = 1_710_000_000_000,
                    purchaseState = com.appactor.android.billing.AppActorStorePurchaseState.Purchased,
                    basePlanId = "monthly001",
                    offerId = "intro7d",
                    priceAmountMicros = 4_990_000,
                    currencyCode = "USD",
                    isAcknowledged = false,
                    isAutoRenewing = true,
                    rawPurchaseData = "{\"purchaseToken\":\"token_unrelated_after_cancel\"}",
                    purchaseSignature = "signature_unrelated_after_cancel",
                )
            )
        )

        val posted = dependencies.postedReceipts.single()
        assertEquals("purchase", posted.sourceIntent)
        assertNull(posted.screenContext)
    }

    @Test
    fun `purchase update after cancelled foreground purchase remains purchase intent`() = runBlocking {
        val receiptResponse = fixtureReceiptResponse("fixtures/backend/google_receipt_ok.json")
        val dependencies = createDependencies(
            receiptResponse = AppActorBackendHttpResponse(
                body = receiptResponse,
                statusCode = 200,
                requestId = receiptResponse.requestId,
                signatureVerified = true,
            ),
        )
        coEvery { dependencies.storeAdapter.launchPurchase(any(), any()) } throws CancellationException("purchase cancelled")

        val cancelled = runCatching {
            dependencies.processor.purchase(Activity(), monthlyPackage())
        }.exceptionOrNull()
        assertTrue(cancelled is CancellationException)

        dependencies.processor.processPurchaseUpdates(
            listOf(
                AppActorStorePurchase(
                    productId = "com.appactor.pro.monthly",
                    productType = AppActorProductType.Subscription,
                    purchaseToken = "token_cancelled_callback_123",
                    orderId = "GPA.cancelled.callback.123",
                    purchaseTimeMillis = 1_710_000_000_000,
                    purchaseState = com.appactor.android.billing.AppActorStorePurchaseState.Purchased,
                    basePlanId = "monthly001",
                    offerId = "intro7d",
                    priceAmountMicros = 4_990_000,
                    currencyCode = "USD",
                    isAcknowledged = false,
                    isAutoRenewing = true,
                    rawPurchaseData = "{\"purchaseToken\":\"token_cancelled_callback_123\"}",
                    purchaseSignature = "signature_cancelled_callback_123",
                )
            )
        )

        assertEquals(1, dependencies.postedReceipts.size)
        assertEquals("purchase", dependencies.postedReceipts.single().sourceIntent)
    }

    @Test
    fun `purchase update after cancelled foreground grace expires is queue intent`() = runBlocking {
        var now = 1_000L
        val receiptResponse = fixtureReceiptResponse("fixtures/backend/google_receipt_ok.json")
        val dependencies = createDependencies(
            receiptResponse = AppActorBackendHttpResponse(
                body = receiptResponse,
                statusCode = 200,
                requestId = receiptResponse.requestId,
                signatureVerified = true,
            ),
            dateProviderMillis = { now },
        )
        coEvery { dependencies.storeAdapter.launchPurchase(any(), any()) } throws CancellationException("purchase cancelled")

        val cancelled = runCatching {
            dependencies.processor.purchase(Activity(), monthlyPackage())
        }.exceptionOrNull()
        assertTrue(cancelled is CancellationException)

        now += 31_000L
        dependencies.processor.processPurchaseUpdates(
            listOf(
                AppActorStorePurchase(
                    productId = "com.appactor.pro.monthly",
                    productType = AppActorProductType.Subscription,
                    purchaseToken = "token_cancelled_late_123",
                    orderId = "GPA.cancelled.late.123",
                    purchaseTimeMillis = 1_710_000_000_000,
                    purchaseState = com.appactor.android.billing.AppActorStorePurchaseState.Purchased,
                    basePlanId = "monthly001",
                    offerId = "intro7d",
                    priceAmountMicros = 4_990_000,
                    currencyCode = "USD",
                    isAcknowledged = false,
                    isAutoRenewing = true,
                    rawPurchaseData = "{\"purchaseToken\":\"token_cancelled_late_123\"}",
                    purchaseSignature = "signature_cancelled_late_123",
                )
            )
        )

        assertEquals(1, dependencies.postedReceipts.size)
        assertEquals("queue", dependencies.postedReceipts.single().sourceIntent)
    }

    @Test
    fun `drain ready queue finishes already posted receipts without reposting`() = runBlocking {
        val customerEnvelope = fixtureCustomerEnvelope("fixtures/backend/customer_android_active.json")
        val dependencies = createDependencies(
            receiptResponse = AppActorBackendHttpResponse(
                body = fixtureReceiptResponse("fixtures/backend/google_receipt_ok.json"),
                statusCode = 200,
                requestId = "unused",
                signatureVerified = true,
            ),
            customerResponse = AppActorBackendHttpResponse(
                body = customerEnvelope,
                statusCode = 200,
                requestId = customerEnvelope.requestId,
                signatureVerified = true,
            ),
        )
        val queuedItem = AppActorAtomicJsonReceiptQueueStore(context, dependencies.directory).let { _ ->
            com.appactor.android.storage.AppActorReceiptQueueItem(
                key = "google:com.appactor.pro.monthly:monthly001:token_123",
                appUserId = "user_android_123",
                packageName = context.packageName,
                environment = "production",
                productId = "com.appactor.pro.monthly",
                productType = "subscription",
                purchaseToken = "token_123",
                purchaseTime = "1710000000000",
                purchaseState = "PURCHASED",
                orderId = "GPA.1234",
                basePlanId = "monthly001",
                offerId = "intro7d",
                idempotencyKey = "google:com.appactor.pro.monthly:monthly001:token_123",
                createdAtMillis = System.currentTimeMillis(),
                lastUpdatedAtMillis = System.currentTimeMillis(),
                shouldAcknowledge = true,
                phase = com.appactor.android.storage.AppActorReceiptQueuePhase.NeedsFinish,
            )
        }
        dependencies.queueStore.upsert(queuedItem)
        dependencies.ledgerStore.markPosted(
            "user_android_123:" + AppActorReceiptQueueItem.makeKey(
                purchaseToken = queuedItem.purchaseToken,
                productId = queuedItem.productId,
                basePlanId = queuedItem.basePlanId,
                orderId = queuedItem.orderId,
                purchaseTime = queuedItem.purchaseTime,
            )
        )

        dependencies.processor.drainReadyQueue()

        assertEquals(1, dependencies.acknowledgedTokens.size)
        assertTrue(AppActorAtomicJsonReceiptQueueStore(context, dependencies.directory).snapshot().isEmpty())
        assertEquals(0, dependencies.postedReceipts.size)
        assertEquals(1, dependencies.fetchedCustomers.size)
    }

    @Test
    fun `drain ready queue honors legacy posted marker for legacy keyed needs finish item`() = runBlocking {
        val customerEnvelope = fixtureCustomerEnvelope("fixtures/backend/customer_android_active.json")
        val dependencies = createDependencies(
            receiptResponse = AppActorBackendHttpResponse(
                body = fixtureReceiptResponse("fixtures/backend/google_receipt_ok.json"),
                statusCode = 200,
                requestId = "unused",
                signatureVerified = true,
            ),
            customerResponse = AppActorBackendHttpResponse(
                body = customerEnvelope,
                statusCode = 200,
                requestId = customerEnvelope.requestId,
                signatureVerified = true,
            ),
        )
        val legacyKey = AppActorReceiptQueueItem.makeKey(
            purchaseToken = "token_legacy_posted_123",
            productId = "com.appactor.pro.monthly",
            basePlanId = "monthly001",
        )
        val queuedItem = AppActorReceiptQueueItem(
            key = legacyKey,
            appUserId = "user_android_123",
            packageName = context.packageName,
            environment = "production",
            productId = "com.appactor.pro.monthly",
            productType = "subscription",
            purchaseToken = "token_legacy_posted_123",
            purchaseTime = "1710000000000",
            purchaseState = "PURCHASED",
            orderId = "GPA.legacy.posted.1234",
            basePlanId = "monthly001",
            offerId = "intro7d",
            idempotencyKey = "google:com.appactor.pro.monthly:monthly001:token_legacy_posted_123",
            createdAtMillis = System.currentTimeMillis(),
            lastUpdatedAtMillis = System.currentTimeMillis(),
            shouldAcknowledge = true,
            phase = com.appactor.android.storage.AppActorReceiptQueuePhase.NeedsFinish,
        )
        dependencies.queueStore.upsert(queuedItem)
        dependencies.ledgerStore.markPosted(legacyKey)

        dependencies.processor.drainReadyQueue()

        assertEquals(listOf("token_legacy_posted_123"), dependencies.acknowledgedTokens)
        assertTrue(dependencies.queueStore.snapshot().isEmpty())
        assertEquals(0, dependencies.postedReceipts.size)
        assertEquals(listOf("user_android_123"), dependencies.fetchedCustomers)
    }

    @Test
    fun `rate limit cooldown pauses ready queue drain until it expires`() = runBlocking {
        var now = 10_000L
        val receiptResponse = fixtureReceiptResponse("fixtures/backend/google_receipt_ok.json")
        val dependencies = createDependencies(
            receiptResponse = AppActorBackendHttpResponse(
                body = receiptResponse,
                statusCode = 200,
                requestId = receiptResponse.requestId,
                signatureVerified = true,
            ),
            dateProviderMillis = { now },
        )
        val queuedItem = AppActorReceiptQueueItem(
            key = AppActorReceiptQueueItem.makeKey(
                purchaseToken = "token_rate_limit_123",
                productId = "com.appactor.pro.monthly",
                basePlanId = "monthly001",
            ),
            appUserId = "user_android_123",
            packageName = context.packageName,
            environment = "production",
            productId = "com.appactor.pro.monthly",
            productType = AppActorProductType.Subscription.wireValue,
            purchaseToken = "token_rate_limit_123",
            purchaseTime = "1710000000000",
            purchaseState = "PURCHASED",
            orderId = "GPA.rate.limit.123",
            basePlanId = "monthly001",
            offerId = "intro7d",
            idempotencyKey = "google:com.appactor.pro.monthly:monthly001:token_rate_limit_123",
            createdAtMillis = now,
            lastUpdatedAtMillis = now,
            nextRetryAtMillis = now,
            phase = com.appactor.android.storage.AppActorReceiptQueuePhase.NeedsPost,
        )
        dependencies.queueStore.upsert(queuedItem)
        dependencies.queueStore.setRateLimitCooldownMillis(now + 60_000L)
        dependencies.queueStore.upsert(queuedItem.copy(
            key = "finish", purchaseToken = "finish", shouldConsume = true,
            phase = com.appactor.android.storage.AppActorReceiptQueuePhase.NeedsFinish,
        ))

        dependencies.processor.drainReadyQueue(limit = 1)
        assertEquals(listOf("finish"), dependencies.consumedTokens)
        assertTrue(dependencies.fetchedCustomers.isEmpty())

        assertEquals(0, dependencies.postedReceipts.size)
        assertEquals(now + 60_000L, dependencies.queueStore.getRateLimitCooldownMillis())

        now += 61_000L
        dependencies.processor.drainReadyQueue()

        assertEquals(1, dependencies.postedReceipts.size)
        assertNull(dependencies.queueStore.getRateLimitCooldownMillis())
        assertTrue(dependencies.queueStore.snapshot().isEmpty())
    }

    @Test
    fun `drain all retries queued receipt until it succeeds`() = runBlocking {
        val retryableResponse = fixtureReceiptResponse("fixtures/backend/google_receipt_retryable.json")
        val successResponse = fixtureReceiptResponse("fixtures/backend/google_receipt_ok.json")
        val dependencies = createDependencies(
            receiptResponse = AppActorBackendHttpResponse(
                body = successResponse,
                statusCode = 200,
                requestId = successResponse.requestId,
                signatureVerified = true,
            ),
            receiptResponses = listOf(
                AppActorBackendHttpResponse(
                    body = retryableResponse,
                    statusCode = 200,
                    requestId = retryableResponse.requestId,
                    signatureVerified = true,
                ),
                AppActorBackendHttpResponse(
                    body = successResponse,
                    statusCode = 200,
                    requestId = successResponse.requestId,
                    signatureVerified = true,
                ),
            ),
        )

        dependencies.processor.purchase(Activity(), monthlyPackage())
        assertEquals("purchase should leave one queued receipt", 1, dependencies.queueStore.snapshot().size)
        val queued = dependencies.queueStore.snapshot().single()
        assertNull(queued.placement)
        dependencies.queueStore.update(
            queued.copy(
                nextRetryAtMillis = 0L,
                phase = com.appactor.android.storage.AppActorReceiptQueuePhase.NeedsPost,
            )
        )

        val drained = dependencies.processor.drainAll()

        assertTrue("drainAll should return fresh premium customer", drained?.hasActiveEntitlement("premium") == true)
        assertEquals("receipt should be posted once during purchase and once during retry drain", 2, dependencies.postedReceipts.size)
        assertEquals("purchase_flow", dependencies.postedReceipts.first().clientDeliverySource)
        assertEquals("queue_retry", dependencies.postedReceipts.last().clientDeliverySource)
        assertNull(dependencies.postedReceipts.first().placement)
        assertNull(dependencies.postedReceipts.last().placement)
        assertEquals(
            dependencies.postedReceipts.first().clientPurchaseAttemptId,
            dependencies.postedReceipts.last().clientPurchaseAttemptId,
        )
        assertEquals("successful retry should acknowledge purchase", listOf("token_123"), dependencies.acknowledgedTokens)
        assertTrue("queue should be empty after retry succeeds", dependencies.queueStore.snapshot().isEmpty())
    }

    @Test
    fun `deferred pending purchase retry success clears pending state and emits callback`() = runBlocking {
        val pendingPrefs = context.appActorPreferences("com.appactor.android.pending_purchases")
        val token = "token_pending_retry_123"
        val now = 1_710_000_000_000L
        pendingPrefs.edit()
            .clear()
            .putString(token, "com.appactor.pro.monthly|$now|$now|attempt-pending-retry")
            .apply()

        try {
            val retryableResponse = fixtureReceiptResponse("fixtures/backend/google_receipt_retryable.json")
            val successResponse = fixtureReceiptResponse("fixtures/backend/google_receipt_ok.json")
            val dependencies = createDependencies(
                receiptResponse = AppActorBackendHttpResponse(
                    body = successResponse,
                    statusCode = 200,
                    requestId = successResponse.requestId,
                    signatureVerified = true,
                ),
                receiptResponses = listOf(
                    AppActorBackendHttpResponse(
                        body = retryableResponse,
                        statusCode = 200,
                        requestId = retryableResponse.requestId,
                        signatureVerified = true,
                    ),
                    AppActorBackendHttpResponse(
                        body = successResponse,
                        statusCode = 200,
                        requestId = successResponse.requestId,
                        signatureVerified = true,
                    ),
                ),
                dateProviderMillis = { now },
            )
            val callbacks = mutableListOf<Pair<String, String?>>()
            dependencies.processor.onDeferredPurchaseResolved = { productId, customerInfo ->
                callbacks += productId to customerInfo.appUserId
            }
            val purchase = AppActorStorePurchase(
                productId = "com.appactor.pro.monthly",
                productType = AppActorProductType.Subscription,
                purchaseToken = token,
                orderId = "GPA.pending.retry.1234",
                purchaseTimeMillis = now,
                purchaseState = com.appactor.android.billing.AppActorStorePurchaseState.Purchased,
                basePlanId = "monthly001",
                offerId = "intro7d",
                priceAmountMicros = 4_990_000,
                currencyCode = "USD",
                isAcknowledged = false,
                isAutoRenewing = true,
                rawPurchaseData = "{\"purchaseToken\":\"$token\"}",
                purchaseSignature = "signature_pending_retry_123",
            )

            dependencies.processor.processPurchaseUpdates(listOf(purchase))
            assertTrue(callbacks.isEmpty())
            assertTrue(pendingPrefs.contains(token))

            val queued = dependencies.queueStore.snapshot().single()
            dependencies.queueStore.update(
                queued.copy(
                    nextRetryAtMillis = 0L,
                    phase = com.appactor.android.storage.AppActorReceiptQueuePhase.NeedsPost,
                )
            )

            dependencies.processor.drainReadyQueue()

            assertEquals(listOf("com.appactor.pro.monthly"), callbacks.map { it.first })
            assertEquals(listOf("user_android_123"), callbacks.map { it.second })
            assertFalse(pendingPrefs.contains(token))
            assertTrue(dependencies.queueStore.snapshot().isEmpty())
            assertEquals("transaction_updates", dependencies.postedReceipts.first().clientDeliverySource)
            assertEquals("queue_retry", dependencies.postedReceipts.last().clientDeliverySource)
            assertEquals(
                dependencies.postedReceipts.first().clientPurchaseAttemptId,
                dependencies.postedReceipts.last().clientPurchaseAttemptId,
            )
        } finally {
            pendingPrefs.edit().clear().apply()
        }
    }

    @Test
    fun `retry dead lettered items drains revived receipts immediately`() = runBlocking {
        val receiptResponse = fixtureReceiptResponse("fixtures/backend/google_receipt_ok.json")
        val dependencies = createDependencies(
            receiptResponse = AppActorBackendHttpResponse(
                body = receiptResponse,
                statusCode = 200,
                requestId = receiptResponse.requestId,
                signatureVerified = true,
            ),
        )
        val deadLetteredItem = AppActorReceiptQueueItem(
            key = "google:com.appactor.pro.monthly:monthly001:token_dead_123",
            appUserId = "user_android_123",
            packageName = context.packageName,
            environment = "production",
            productId = "com.appactor.pro.monthly",
            productType = "subscription",
            purchaseToken = "token_dead_123",
            purchaseTime = "1710000000000",
            purchaseState = "PURCHASED",
            orderId = "GPA.dead.1234",
            basePlanId = "monthly001",
            offerId = "intro7d",
            idempotencyKey = "google:com.appactor.pro.monthly:monthly001:token_dead_123",
            rawPurchaseData = "{\"purchaseToken\":\"token_dead_123\"}",
            purchaseSignature = "signature_dead_123",
            clientPurchaseAttemptStartedAt = AppActorBridgeReceiptEvent.millisToIso8601(1_710_000_000_000L),
            clientObservedAt = AppActorBridgeReceiptEvent.millisToIso8601(1_710_000_010_000L),
            clientDeliverySource = "purchase_flow",
            clientPurchaseAttemptId = "attempt-dead-letter-retry",
            placement = "paywall_dead_letter",
            sdkOriginated = true,
            sdkVersion = "9.9.9",
            createdAtMillis = System.currentTimeMillis(),
            lastUpdatedAtMillis = System.currentTimeMillis(),
            phase = com.appactor.android.storage.AppActorReceiptQueuePhase.DeadLettered,
            lastError = "temporary outage",
        )
        dependencies.queueStore.upsert(deadLetteredItem)

        val retried = dependencies.processor.retryDeadLetteredItems()

        assertTrue(retried?.hasActiveEntitlement("premium") == true)
        assertEquals(1, dependencies.postedReceipts.size)
        assertEquals("queue_retry", dependencies.postedReceipts.single().clientDeliverySource)
        assertEquals("attempt-dead-letter-retry", dependencies.postedReceipts.single().clientPurchaseAttemptId)
        assertEquals("paywall_dead_letter", dependencies.postedReceipts.single().placement)
        assertEquals(listOf("token_dead_123"), dependencies.acknowledgedTokens)
        assertTrue(dependencies.queueStore.snapshot().isEmpty())
    }

    @Test
    fun `sync current purchases scans active store purchases and posts missing receipts`() = runBlocking {
        val receiptResponse = fixtureReceiptResponse("fixtures/backend/google_receipt_ok.json")
        val activePurchase = AppActorStorePurchase(
            productId = "com.appactor.pro.monthly",
            productType = AppActorProductType.Subscription,
            purchaseToken = "token_sync_123",
            orderId = "GPA.sync.1234",
            purchaseTimeMillis = 1_710_000_000_000,
            purchaseState = com.appactor.android.billing.AppActorStorePurchaseState.Purchased,
            basePlanId = "monthly001",
            offerId = "intro7d",
            priceAmountMicros = 4_990_000,
            currencyCode = "USD",
            isAcknowledged = false,
            isAutoRenewing = true,
            rawPurchaseData = "{\"purchaseToken\":\"token_sync_123\"}",
            purchaseSignature = "signature_sync_123",
        )
        val dependencies = createDependencies(
            receiptResponse = AppActorBackendHttpResponse(
                body = receiptResponse,
                statusCode = 200,
                requestId = receiptResponse.requestId,
                signatureVerified = true,
            ),
            activePurchases = listOf(activePurchase),
        )

        val info = dependencies.processor.syncCurrentPurchases()

        assertTrue(info?.hasActiveEntitlement("premium") == true)
        assertEquals(1, dependencies.syncRequests.size)
        assertEquals("sync", dependencies.syncRequests.single().sourceIntent)
        assertEquals("foreground_sync", dependencies.syncRequests.single().clientDeliverySource)
        assertTrue(dependencies.syncRequests.single().clientObservedAt?.isNotBlank() == true)
        assertEquals("token_sync_123", dependencies.syncRequests.single().purchases.single().purchaseToken)
        assertEquals(4_990_000L, dependencies.syncRequests.single().purchases.single().priceAmountMicros)
        assertEquals("USD", dependencies.syncRequests.single().purchases.single().currency)
        assertFalse(AppActorBackendJson.instance.encodeToString(dependencies.syncRequests.single()).contains("\"placement\""))
    }

    @Test
    fun `sync current purchases only finalizes purchases confirmed by batch sync`() = runBlocking {
        val restoreResponse = fixtureRestoreResponse("fixtures/backend/google_restore_sample.json")
        val successfulPurchase = AppActorStorePurchase(
            productId = "com.appactor.pro.monthly",
            productType = AppActorProductType.Subscription,
            purchaseToken = "token_sync_ok",
            orderId = "GPA.sync.ok",
            purchaseTimeMillis = 1_710_000_000_000,
            purchaseState = com.appactor.android.billing.AppActorStorePurchaseState.Purchased,
            basePlanId = "monthly001",
            offerId = "intro7d",
            priceAmountMicros = 4_990_000,
            currencyCode = "USD",
            isAcknowledged = false,
            isAutoRenewing = true,
        )
        val conflictedPurchase = successfulPurchase.copy(
            purchaseToken = "token_sync_conflict",
            orderId = "GPA.sync.conflict",
            purchaseTimeMillis = 1_710_000_000_001,
        )
        val dependencies = createDependencies(
            receiptResponse = AppActorBackendHttpResponse(
                body = fixtureReceiptResponse("fixtures/backend/google_receipt_ok.json"),
                statusCode = 200,
                requestId = "unused",
                signatureVerified = true,
            ),
            activePurchases = listOf(successfulPurchase, conflictedPurchase),
            syncResponse = AppActorBackendHttpResponse(
                body = AppActorGoogleSyncResponseDTO(
                    customer = restoreResponse.customer,
                    syncedCount = 1,
                    transferred = false,
                    results = listOf(
                        AppActorGoogleBatchResultDTO(
                            purchaseToken = successfulPurchase.purchaseToken,
                            productId = successfulPurchase.productId,
                            basePlanId = successfulPurchase.basePlanId,
                            offerId = successfulPurchase.offerId,
                            status = "synced",
                        ),
                        AppActorGoogleBatchResultDTO(
                            purchaseToken = conflictedPurchase.purchaseToken,
                            productId = conflictedPurchase.productId,
                            basePlanId = conflictedPurchase.basePlanId,
                            offerId = conflictedPurchase.offerId,
                            status = "conflict",
                            message = "owner conflict",
                        ),
                    ),
                    requestId = "req_sync_partial",
                ),
                statusCode = 200,
                requestId = "req_sync_partial",
                signatureVerified = true,
            ),
        )

        val info = dependencies.processor.syncCurrentPurchases()

        assertTrue(info?.hasActiveEntitlement("premium") == true)
        // Conflicted purchases are enqueued individually so they are still acknowledged.
        assertEquals(listOf("token_sync_ok", "token_sync_conflict"), dependencies.acknowledgedTokens)
        assertTrue(dependencies.ledgerStore.isPosted("user_android_123:google:com.appactor.pro.monthly:monthly001:token_sync_conflict"))
    }

    @Test
    fun `sync current purchases adopts canonical app user id from backend response`() = runBlocking {
        val restoreResponse = fixtureRestoreResponse("fixtures/backend/google_restore_sample.json")
        val activePurchase = AppActorStorePurchase(
            productId = "com.appactor.pro.monthly",
            productType = AppActorProductType.Subscription,
            purchaseToken = "token_sync_canonical",
            orderId = "GPA.sync.canonical",
            purchaseTimeMillis = 1_710_000_000_000,
            purchaseState = com.appactor.android.billing.AppActorStorePurchaseState.Purchased,
            basePlanId = "monthly001",
            offerId = "intro7d",
            priceAmountMicros = 4_990_000,
            currencyCode = "USD",
            isAcknowledged = false,
            isAutoRenewing = true,
        )
        val identityStore = createMockIdentityStore(initialAppUserId = "appactor-anon-old")
        val dependencies = createDependencies(
            receiptResponse = AppActorBackendHttpResponse(
                body = fixtureReceiptResponse("fixtures/backend/google_receipt_ok.json"),
                statusCode = 200,
                requestId = "unused",
                signatureVerified = true,
            ),
            activePurchases = listOf(activePurchase),
            syncResponse = AppActorBackendHttpResponse(
                body = AppActorGoogleSyncResponseDTO(
                    appUserId = "user_google_canonical",
                    customer = restoreResponse.customer,
                    syncedCount = 1,
                    transferred = true,
                    results = listOf(
                        AppActorGoogleBatchResultDTO(
                            purchaseToken = activePurchase.purchaseToken,
                            productId = activePurchase.productId,
                            basePlanId = activePurchase.basePlanId,
                            offerId = activePurchase.offerId,
                            status = "synced",
                        ),
                    ),
                    requestId = "req_sync_canonical",
                ),
                statusCode = 200,
                requestId = "req_sync_canonical",
                signatureVerified = true,
            ),
            identityStore = identityStore,
        )

        val info = dependencies.processor.syncCurrentPurchases()

        assertEquals("user_google_canonical", dependencies.identityStore.currentAppUserId)
        assertEquals("user_google_canonical", info?.appUserId)
    }

    @Test
    fun `startup sync and purchase updates serialize receipt posting for the same token`() = runBlocking {
        val receiptResponse = fixtureReceiptResponse("fixtures/backend/google_receipt_ok.json")
        val purchase = AppActorStorePurchase(
            productId = "com.appactor.pro.monthly",
            productType = AppActorProductType.Subscription,
            purchaseToken = "token_serialized_123",
            orderId = "GPA.serialized.1234",
            purchaseTimeMillis = 1_710_000_000_000,
            purchaseState = com.appactor.android.billing.AppActorStorePurchaseState.Purchased,
            basePlanId = "monthly001",
            offerId = "intro7d",
            isAcknowledged = false,
            isAutoRenewing = true,
            rawPurchaseData = "{\"purchaseToken\":\"token_serialized_123\"}",
            purchaseSignature = "signature_serialized_123",
        )
        val postStarted = CountDownLatch(1)
        val releasePost = CountDownLatch(1)
        val dependencies = createDependencies(
            receiptResponse = AppActorBackendHttpResponse(
                body = receiptResponse,
                statusCode = 200,
                requestId = receiptResponse.requestId,
                signatureVerified = true,
            ),
            activePurchases = listOf(purchase),
            postReceiptStarted = postStarted,
            releasePostedReceipt = releasePost,
        )

        val syncDeferred = async(Dispatchers.Default) { dependencies.processor.syncCurrentPurchases() }
        assertTrue(postStarted.await(5, TimeUnit.SECONDS))

        val updatesDeferred = async(Dispatchers.Default) {
            dependencies.processor.processPurchaseUpdates(listOf(purchase))
        }
        releasePost.countDown()

        syncDeferred.await()
        updatesDeferred.await()

        assertEquals(1, dependencies.syncRequests.size)
        assertEquals(1, dependencies.maxConcurrentReceiptPosts.get())
    }

    @Test
    fun `live updates reject purchases bound to a previous identity`() = runBlocking {
        val receiptResponse = fixtureReceiptResponse("fixtures/backend/google_receipt_ok.json")
        val dependencies = createDependencies(
            receiptResponse = AppActorBackendHttpResponse(
                body = receiptResponse,
                statusCode = 200,
                requestId = receiptResponse.requestId,
                signatureVerified = true,
            ),
            identityStore = createMockIdentityStore(initialAppUserId = "user_new"),
        )
        val purchase = AppActorStorePurchase(
            productId = "com.appactor.pro.monthly",
            productType = AppActorProductType.Subscription,
            purchaseToken = "token_obfuscated_user_123",
            orderId = "GPA.obfuscated.1234",
            purchaseTimeMillis = 1_710_000_000_000,
            purchaseState = com.appactor.android.billing.AppActorStorePurchaseState.Purchased,
            basePlanId = "monthly001",
            offerId = "intro7d",
            isAcknowledged = false,
            isAutoRenewing = true,
            obfuscatedAccountId = appActorGoogleObfuscatedAccountId("user_original"),
            rawPurchaseData = "{\"purchaseToken\":\"token_obfuscated_user_123\"}",
            purchaseSignature = "signature_obfuscated_user_123",
        )

        assertNull(dependencies.processor.processLivePurchaseUpdates(listOf(purchase)))
        assertTrue(dependencies.postedReceipts.isEmpty())
    }

    @Test
    fun `live purchase updates during identity transition are posted with captured old identity`() = runBlocking {
        val receiptResponse = fixtureReceiptResponse("fixtures/backend/google_receipt_ok.json")
        val dependencies = createDependencies(
            receiptResponse = AppActorBackendHttpResponse(
                body = receiptResponse,
                statusCode = 200,
                requestId = receiptResponse.requestId,
                signatureVerified = true,
            ),
            identityStore = createMockIdentityStore(initialAppUserId = "user_old"),
        )
        val purchase = AppActorStorePurchase(
            productId = "com.appactor.pro.monthly",
            productType = AppActorProductType.Subscription,
            purchaseToken = "token_transition_buffer_123",
            orderId = "GPA.transition.1234",
            purchaseTimeMillis = 1_710_000_000_000,
            purchaseState = com.appactor.android.billing.AppActorStorePurchaseState.Purchased,
            basePlanId = "monthly001",
            offerId = "intro7d",
            isAcknowledged = false,
            isAutoRenewing = true,
            rawPurchaseData = "{\"purchaseToken\":\"token_transition_buffer_123\"}",
            purchaseSignature = "signature_transition_buffer_123",
        )

        dependencies.processor.beginIdentityTransition()
        val liveResult = dependencies.processor.processLivePurchaseUpdates(listOf(purchase))
        dependencies.identityStore.setAppUserId("user_new")
        dependencies.processor.endIdentityTransition()

        assertNull(liveResult)
        assertEquals("user_old", dependencies.postedReceipts.single().appUserId)
    }

    @Test
    fun `buffered identity transition purchases do not emit deferred callback for old user`() = runBlocking {
        val pendingPrefs = context.appActorPreferences("com.appactor.android.pending_purchases")
        pendingPrefs.edit()
            .clear()
            .putString("token_transition_buffer_deferred_123", "com.appactor.pro.monthly|${System.currentTimeMillis()}")
            .apply()

        try {
            val receiptResponse = fixtureReceiptResponse("fixtures/backend/google_receipt_ok.json")
            val dependencies = createDependencies(
                receiptResponse = AppActorBackendHttpResponse(
                    body = receiptResponse,
                    statusCode = 200,
                    requestId = receiptResponse.requestId,
                    signatureVerified = true,
                ),
                identityStore = createMockIdentityStore(initialAppUserId = "user_old"),
            )
            val deferredCallbacks = mutableListOf<Pair<String, String?>>()
            dependencies.processor.onDeferredPurchaseResolved = { productId, customerInfo ->
                deferredCallbacks += productId to customerInfo.appUserId
            }
            val purchase = AppActorStorePurchase(
                productId = "com.appactor.pro.monthly",
                productType = AppActorProductType.Subscription,
                purchaseToken = "token_transition_buffer_deferred_123",
                orderId = "GPA.transition.deferred.1234",
                purchaseTimeMillis = 1_710_000_000_000,
                purchaseState = com.appactor.android.billing.AppActorStorePurchaseState.Purchased,
                basePlanId = "monthly001",
                offerId = "intro7d",
                isAcknowledged = false,
                isAutoRenewing = true,
                rawPurchaseData = "{\"purchaseToken\":\"token_transition_buffer_deferred_123\"}",
                purchaseSignature = "signature_transition_buffer_deferred_123",
            )

            dependencies.processor.beginIdentityTransition()
            val liveResult = dependencies.processor.processLivePurchaseUpdates(listOf(purchase))
            dependencies.identityStore.setAppUserId("user_new")
            dependencies.processor.endIdentityTransition()

            assertNull(liveResult)
            assertEquals("user_old", dependencies.postedReceipts.single().appUserId)
            assertEquals("purchase", dependencies.postedReceipts.single().sourceIntent)
            assertTrue(deferredCallbacks.isEmpty())
            assertFalse(pendingPrefs.contains("token_transition_buffer_deferred_123"))
        } finally {
            pendingPrefs.edit().clear().apply()
        }
    }

    @Test
    fun `buffered same user transition purchases emit deferred callback`() = runBlocking {
        val pendingPrefs = context.appActorPreferences("com.appactor.android.pending_purchases")
        pendingPrefs.edit()
            .clear()
            .putString("token_same_user_transition_deferred_123", "com.appactor.pro.monthly|${System.currentTimeMillis()}")
            .apply()

        try {
            val receiptResponse = fixtureReceiptResponse("fixtures/backend/google_receipt_ok.json")
            val dependencies = createDependencies(
                receiptResponse = AppActorBackendHttpResponse(
                    body = receiptResponse,
                    statusCode = 200,
                    requestId = receiptResponse.requestId,
                    signatureVerified = true,
                ),
                identityStore = createMockIdentityStore(initialAppUserId = "user_same"),
            )
            val deferredCallbacks = mutableListOf<Pair<String, String?>>()
            dependencies.processor.onDeferredPurchaseResolved = { productId, customerInfo ->
                deferredCallbacks += productId to customerInfo.appUserId
            }
            val purchase = AppActorStorePurchase(
                productId = "com.appactor.pro.monthly",
                productType = AppActorProductType.Subscription,
                purchaseToken = "token_same_user_transition_deferred_123",
                orderId = "GPA.same.user.transition.1234",
                purchaseTimeMillis = 1_710_000_000_000,
                purchaseState = com.appactor.android.billing.AppActorStorePurchaseState.Purchased,
                basePlanId = "monthly001",
                offerId = "intro7d",
                isAcknowledged = false,
                isAutoRenewing = true,
                rawPurchaseData = "{\"purchaseToken\":\"token_same_user_transition_deferred_123\"}",
                purchaseSignature = "signature_same_user_transition_deferred_123",
            )

            dependencies.processor.beginIdentityTransition()
            val liveResult = dependencies.processor.processLivePurchaseUpdates(listOf(purchase))
            val transitionResults = dependencies.processor.endIdentityTransition()

            assertNull(liveResult)
            assertEquals("user_same", dependencies.postedReceipts.single().appUserId)
            assertEquals("purchase", dependencies.postedReceipts.single().sourceIntent)
            assertEquals(1, transitionResults.size)
            assertEquals("user_same", transitionResults.single().appUserId)
            assertEquals(listOf("com.appactor.pro.monthly"), deferredCallbacks.map { it.first })
            assertFalse(pendingPrefs.contains("token_same_user_transition_deferred_123"))
        } finally {
            pendingPrefs.edit().clear().apply()
        }
    }

    @Test
    fun `identity transition overflow does not emit deferred callback for captured old user`() = runBlocking {
        val pendingPrefs = context.appActorPreferences("com.appactor.android.pending_purchases")
        val overflowToken = "token_transition_overflow_deferred_50"
        val now = System.currentTimeMillis()
        pendingPrefs.edit()
            .clear()
            .putString(overflowToken, "com.appactor.pro.monthly|$now|$now|attempt-overflow")
            .apply()

        try {
            val receiptResponse = fixtureReceiptResponse("fixtures/backend/google_receipt_ok.json")
            val dependencies = createDependencies(
                receiptResponse = AppActorBackendHttpResponse(
                    body = receiptResponse,
                    statusCode = 200,
                    requestId = receiptResponse.requestId,
                    signatureVerified = true,
                ),
                identityStore = createMockIdentityStore(initialAppUserId = "user_old"),
            )
            val callbacks = mutableListOf<Pair<String, String?>>()
            dependencies.processor.onDeferredPurchaseResolved = { productId, customerInfo ->
                callbacks += productId to customerInfo.appUserId
            }
            val purchases = (0..50).map { index ->
                val token = if (index == 50) overflowToken else "token_transition_overflow_$index"
                AppActorStorePurchase(
                    productId = "com.appactor.pro.monthly",
                    productType = AppActorProductType.Subscription,
                    purchaseToken = token,
                    orderId = "GPA.transition.overflow.$index",
                    purchaseTimeMillis = 1_710_000_000_000L + index,
                    purchaseState = com.appactor.android.billing.AppActorStorePurchaseState.Purchased,
                    basePlanId = "monthly001",
                    offerId = "intro7d",
                    isAcknowledged = false,
                    isAutoRenewing = true,
                    rawPurchaseData = "{\"purchaseToken\":\"$token\"}",
                    purchaseSignature = "signature_transition_overflow_$index",
                )
            }

            dependencies.processor.beginIdentityTransition()
            val overflowResult = dependencies.processor.processLivePurchaseUpdates(purchases)

            assertEquals("user_old", overflowResult?.appUserId)
            assertEquals(1, dependencies.postedReceipts.size)
            assertEquals(overflowToken, dependencies.postedReceipts.single().purchaseToken)
            assertTrue(callbacks.isEmpty())
            assertFalse(pendingPrefs.contains(overflowToken))
        } finally {
            pendingPrefs.edit().clear().apply()
        }
    }

    @Test
    fun `sync current purchases uses explicit app user override instead of mutable identity`() = runBlocking {
        val receiptResponse = fixtureReceiptResponse("fixtures/backend/google_receipt_ok.json")
        val activePurchase = AppActorStorePurchase(
            productId = "com.appactor.pro.monthly",
            productType = AppActorProductType.Subscription,
            purchaseToken = "token_snapshot_override_123",
            orderId = "GPA.snapshot.override.1234",
            purchaseTimeMillis = 1_710_000_000_000,
            purchaseState = com.appactor.android.billing.AppActorStorePurchaseState.Purchased,
            basePlanId = "monthly001",
            offerId = "intro7d",
            isAcknowledged = false,
            isAutoRenewing = true,
            rawPurchaseData = "{\"purchaseToken\":\"token_snapshot_override_123\"}",
            purchaseSignature = "signature_snapshot_override_123",
        )
        val dependencies = createDependencies(
            receiptResponse = AppActorBackendHttpResponse(
                body = receiptResponse,
                statusCode = 200,
                requestId = receiptResponse.requestId,
                signatureVerified = true,
            ),
            activePurchases = listOf(activePurchase),
            identityStore = createMockIdentityStore(initialAppUserId = "user_live"),
        )

        dependencies.processor.syncCurrentPurchases(appUserIdOverride = "user_snapshot")

        assertEquals("user_snapshot", dependencies.syncRequests.single().appUserId)
    }

    @Test
    fun `purchase with package reuses cached resolved request without direct store resolution`() = runBlocking {
        val receiptResponse = fixtureReceiptResponse("fixtures/backend/google_receipt_ok.json")
        val dependencies = createDependencies(
            receiptResponse = AppActorBackendHttpResponse(
                body = receiptResponse,
                statusCode = 200,
                requestId = receiptResponse.requestId,
                signatureVerified = true,
            ),
        )

        val result = dependencies.processor.purchase(Activity(), monthlyPackage())

        assertTrue(result is AppActorPurchaseResult.Success)
        assertEquals("com.appactor.pro.monthly", dependencies.postedReceipts.single().productId)
        coVerify(exactly = 0) {
            dependencies.storeAdapter.resolveDirectPurchaseRequest(any())
        }
    }

    @Test
    fun `payment processor emits receipt pipeline events`() = runBlocking {
        val retryableResponse = fixtureReceiptResponse("fixtures/backend/google_receipt_retryable.json")
        val events = mutableListOf<AppActorReceiptPipelineEvent>()
        val dependencies = createDependencies(
            receiptResponse = AppActorBackendHttpResponse(
                body = retryableResponse,
                statusCode = 200,
                requestId = retryableResponse.requestId,
                signatureVerified = true,
            ),
            pipelineEvents = events,
        )

        dependencies.processor.purchase(Activity(), monthlyPackage())

        assertTrue(events.any { it is AppActorReceiptPipelineEvent.RetryScheduled })
    }

    @Test
    fun `retryable receipt remains queued after repeated failures`() = runBlocking {
        val retryableResponse = fixtureReceiptResponse("fixtures/backend/google_receipt_retryable.json")
        val events = mutableListOf<AppActorReceiptPipelineEvent>()
        val dependencies = createDependencies(
            receiptResponse = AppActorBackendHttpResponse(
                body = retryableResponse,
                statusCode = 200,
                requestId = retryableResponse.requestId,
                signatureVerified = true,
            ),
            pipelineEvents = events,
        )

        dependencies.queueStore.upsert(
            AppActorReceiptQueueItem(
                key = AppActorReceiptQueueItem.makeKey(
                    purchaseToken = "token_retry_dead",
                    productId = "com.appactor.pro.monthly",
                    basePlanId = "monthly001",
                ),
                appUserId = "user_android_123",
                packageName = context.packageName,
                environment = "production",
                productId = "com.appactor.pro.monthly",
                productType = "subscription",
                purchaseToken = "token_retry_dead",
                purchaseTime = "1710000000000",
                purchaseState = "PURCHASED",
                orderId = "GPA.retry.dead",
                basePlanId = "monthly001",
                offerId = "intro7d",
                idempotencyKey = "google:com.appactor.pro.monthly:monthly001:token_retry_dead",
                createdAtMillis = 1_710_000_000_000,
                lastUpdatedAtMillis = 1_710_000_000_000,
                retryCount = 2,
                nextRetryAtMillis = 0L,
                phase = com.appactor.android.storage.AppActorReceiptQueuePhase.NeedsPost,
            )
        )

        dependencies.processor.drainReadyQueue()

        val item = dependencies.queueStore.snapshot().single()
        assertEquals(com.appactor.android.storage.AppActorReceiptQueuePhase.NeedsPost, item.phase)
        assertEquals(3, item.retryCount)
        assertTrue(events.any { it is AppActorReceiptPipelineEvent.RetryScheduled })
        assertTrue(dependencies.acknowledgedTokens.isEmpty())
        assertFalse(dependencies.ledgerStore.isPosted(item.key))
    }

    @Test
    fun `sync current purchases resolves unknown inapp purchases from offerings metadata before posting`() = runBlocking {
        val receiptResponse = fixtureReceiptResponse("fixtures/backend/google_receipt_ok.json")
        val activePurchase = AppActorStorePurchase(
            productId = "com.appactor.coins.100",
            productType = AppActorProductType.Unknown,
            purchaseToken = "token_unknown_coins_123",
            orderId = "GPA.unknown.coins.1234",
            purchaseTimeMillis = 1_710_000_000_000,
            purchaseState = com.appactor.android.billing.AppActorStorePurchaseState.Purchased,
            isAcknowledged = false,
            rawPurchaseData = "{\"purchaseToken\":\"token_unknown_coins_123\"}",
            purchaseSignature = "signature_unknown_coins_123",
        )
        val dependencies = createDependencies(
            receiptResponse = AppActorBackendHttpResponse(
                body = receiptResponse,
                statusCode = 200,
                requestId = receiptResponse.requestId,
                signatureVerified = true,
            ),
            activePurchases = listOf(activePurchase),
        )

        dependencies.processor.syncCurrentPurchases()

        assertEquals(1, dependencies.syncRequests.size)
        assertEquals("consumable", dependencies.syncRequests.single().purchases.single().productType)
    }

    @Test
    fun `sync current purchases lazily hydrates offerings metadata when catalog starts empty`() = runBlocking {
        val receiptResponse = fixtureReceiptResponse("fixtures/backend/google_receipt_ok.json")
        val activePurchase = AppActorStorePurchase(
            productId = "com.appactor.coins.100",
            productType = AppActorProductType.Unknown,
            purchaseToken = "token_unknown_lazy_123",
            orderId = "GPA.unknown.lazy.1234",
            purchaseTimeMillis = 1_710_000_000_000,
            purchaseState = com.appactor.android.billing.AppActorStorePurchaseState.Purchased,
            isAcknowledged = false,
            rawPurchaseData = "{\"purchaseToken\":\"token_unknown_lazy_123\"}",
            purchaseSignature = "signature_unknown_lazy_123",
        )
        val dependencies = createDependencies(
            receiptResponse = AppActorBackendHttpResponse(
                body = receiptResponse,
                statusCode = 200,
                requestId = receiptResponse.requestId,
                signatureVerified = true,
            ),
            activePurchases = listOf(activePurchase),
        )

        dependencies.offeringsManager.clearCache()

        dependencies.processor.syncCurrentPurchases()

        assertEquals(1, dependencies.syncRequests.size)
        assertEquals("consumable", dependencies.syncRequests.single().purchases.single().productType)
        coVerify(exactly = 2) { dependencies.backendClient.getOfferings(any()) }
    }

    @Test
    fun `an untyped one time purchase is posted as one and finished as the backend says`() = runBlocking {
        // The backend types it from its own catalog: here a consumable, so it says to consume it.
        val receiptResponse = fixtureReceiptResponse("fixtures/backend/google_receipt_ok.json")
            .copy(acknowledgePurchase = false, consumePurchase = true)
        val purchase = AppActorStorePurchase(
            productId = "com.appactor.coins.100",
            productType = AppActorProductType.Unknown,
            purchaseToken = "token_untyped_coins_123",
            orderId = "GPA.untyped.coins.1234",
            purchaseTimeMillis = 1_710_000_000_000,
            purchaseState = com.appactor.android.billing.AppActorStorePurchaseState.Purchased,
            isAcknowledged = false,
            rawPurchaseData = "{\"purchaseToken\":\"token_untyped_coins_123\"}",
            purchaseSignature = "signature_untyped_coins_123",
        )
        val dependencies = createDependencies(
            receiptResponse = AppActorBackendHttpResponse(
                body = receiptResponse,
                statusCode = 200,
                requestId = receiptResponse.requestId,
                signatureVerified = true,
            ),
            offeringsEnvelope = fixtureOfferingsWithoutProduct("com.appactor.coins.100"),
        )

        dependencies.processor.processPurchaseUpdates(listOf(purchase))

        assertEquals("non_consumable", dependencies.postedReceipts.single().productType)
        assertEquals(listOf("token_untyped_coins_123"), dependencies.consumedTokens)
        assertTrue(dependencies.acknowledgedTokens.isEmpty())
        assertTrue(dependencies.queueStore.snapshot().isEmpty())
    }

    @Test
    fun `replayed unknown inapp update revives dead letter once offerings metadata becomes available`() = runBlocking {
        val receiptResponse = fixtureReceiptResponse("fixtures/backend/google_receipt_ok.json")
        val activePurchase = AppActorStorePurchase(
            productId = "com.appactor.coins.100",
            productType = AppActorProductType.Unknown,
            purchaseToken = "token_unknown_replay_123",
            orderId = "GPA.unknown.replay.1234",
            purchaseTimeMillis = 1_710_000_000_000,
            purchaseState = com.appactor.android.billing.AppActorStorePurchaseState.Purchased,
            isAcknowledged = false,
            rawPurchaseData = "{\"purchaseToken\":\"token_unknown_replay_123\"}",
            purchaseSignature = "signature_unknown_replay_123",
        )
        val dependencies = createDependencies(
            receiptResponse = AppActorBackendHttpResponse(
                body = receiptResponse,
                statusCode = 200,
                requestId = receiptResponse.requestId,
                signatureVerified = true,
            ),
            offeringsEnvelope = fixtureOfferingsWithoutProduct("com.appactor.coins.100"),
        )

        dependencies.queueStore.upsert(
            AppActorReceiptQueueItem(
                key = AppActorReceiptQueueItem.makeKey(
                    purchaseToken = activePurchase.purchaseToken,
                    productId = activePurchase.productId,
                ),
                appUserId = "user_android_123",
                packageName = context.packageName,
                environment = "production",
                productId = activePurchase.productId,
                productType = AppActorProductType.Unknown.wireValue,
                purchaseToken = activePurchase.purchaseToken,
                purchaseTime = activePurchase.purchaseTimeMillis.toString(),
                purchaseState = "PURCHASED",
                orderId = activePurchase.orderId,
                idempotencyKey = "google:${activePurchase.productId}:${activePurchase.purchaseToken}",
                createdAtMillis = 1_710_000_000_000,
                lastUpdatedAtMillis = 1_710_000_000_000,
                retryCount = 3,
                phase = com.appactor.android.storage.AppActorReceiptQueuePhase.DeadLettered,
                lastError = "unknown_product_type: Unable to resolve Google Play one-time product type.",
                placement = "coin_paywall",
                rawPurchaseData = activePurchase.rawPurchaseData,
                purchaseSignature = activePurchase.purchaseSignature,
            )
        )

        // Re-stub getOfferings to return the full offerings with the product included
        val fullOfferings = fixtureOfferings()
        coEvery { dependencies.backendClient.getOfferings(any()) } returns AppActorBackendHttpResponse(
            body = fullOfferings,
            statusCode = 200,
            requestId = "req_offerings_refresh_unknown",
            signatureVerified = true,
        )
        dependencies.offeringsManager.clearCache()
        dependencies.offeringsManager.getOfferings(forceRefresh = true)

        val info = dependencies.processor.processPurchaseUpdates(listOf(activePurchase))

        assertTrue(info?.hasActiveEntitlement("premium") == true)
        assertEquals(1, dependencies.postedReceipts.size)
        assertEquals("consumable", dependencies.postedReceipts.single().productType)
        assertEquals("coin_paywall", dependencies.postedReceipts.single().placement)
        assertTrue(dependencies.queueStore.snapshot().isEmpty())
        assertTrue(
            dependencies.ledgerStore.isPosted(
                "user_android_123:" + AppActorReceiptQueueItem.makeKey(
                    purchaseToken = activePurchase.purchaseToken,
                    productId = activePurchase.productId,
                )
            )
        )
    }

    @Test
    fun `pending replay revives unknown dead letter with purchase source and attempt context`() = runBlocking {
        val pendingPrefs = context.appActorPreferences("com.appactor.android.pending_purchases")
        val attemptStartedAt = 1_710_000_000_000L
        val completedAt = 1_710_003_600_000L
        pendingPrefs.edit()
            .clear()
            .putString(
                "token_unknown_pending_replay",
                "com.appactor.coins.100|${attemptStartedAt + 30_000}|$attemptStartedAt|attempt-unknown-pending-replay||${PendingPurchaseEntry.encodePlacement("coin_store")}",
            )
            .apply()

        try {
            val receiptResponse = fixtureReceiptResponse("fixtures/backend/google_receipt_ok.json")
            val activePurchase = AppActorStorePurchase(
                productId = "com.appactor.coins.100",
                productType = AppActorProductType.Unknown,
                purchaseToken = "token_unknown_pending_replay",
                orderId = "GPA.unknown.pending.replay",
                purchaseTimeMillis = completedAt,
                purchaseState = com.appactor.android.billing.AppActorStorePurchaseState.Purchased,
                isAcknowledged = false,
                rawPurchaseData = "{\"purchaseToken\":\"token_unknown_pending_replay\"}",
                purchaseSignature = "signature_unknown_pending_replay",
            )
            val dependencies = createDependencies(
                receiptResponse = AppActorBackendHttpResponse(
                    body = receiptResponse,
                    statusCode = 200,
                    requestId = receiptResponse.requestId,
                    signatureVerified = true,
                ),
                dateProviderMillis = { completedAt },
            )
            dependencies.queueStore.upsert(
                AppActorReceiptQueueItem(
                    key = AppActorReceiptQueueItem.makeKey(
                        purchaseToken = activePurchase.purchaseToken,
                        productId = activePurchase.productId,
                    ),
                    appUserId = "user_android_123",
                    packageName = context.packageName,
                    environment = "production",
                    productId = activePurchase.productId,
                    productType = AppActorProductType.Unknown.wireValue,
                    purchaseToken = activePurchase.purchaseToken,
                    purchaseTime = activePurchase.purchaseTimeMillis.toString(),
                    purchaseState = "PURCHASED",
                    orderId = activePurchase.orderId,
                    sourceIntent = "sync",
                    idempotencyKey = "google:${activePurchase.productId}:${activePurchase.purchaseToken}",
                    createdAtMillis = 1_710_000_000_000,
                    lastUpdatedAtMillis = 1_710_000_000_000,
                    retryCount = 3,
                    phase = com.appactor.android.storage.AppActorReceiptQueuePhase.DeadLettered,
                    lastError = "unknown_product_type: Unable to resolve Google Play one-time product type.",
                    rawPurchaseData = activePurchase.rawPurchaseData,
                    purchaseSignature = activePurchase.purchaseSignature,
                )
            )

            dependencies.processor.processPurchaseUpdates(listOf(activePurchase))

            val receipt = dependencies.postedReceipts.single()
            assertEquals("purchase", receipt.sourceIntent)
            assertEquals("transaction_updates", receipt.clientDeliverySource)
            assertEquals(AppActorBridgeReceiptEvent.millisToIso8601(attemptStartedAt), receipt.clientPurchaseAttemptStartedAt)
            assertEquals("attempt-unknown-pending-replay", receipt.clientPurchaseAttemptId)
            assertNull(receipt.placement)
        } finally {
            pendingPrefs.edit().clear().apply()
        }
    }

    @Test
    fun `app restart style sync can recover previously dead lettered unknown inapp purchase`() = runBlocking {
        val receiptResponse = fixtureReceiptResponse("fixtures/backend/google_receipt_ok.json")
        val sharedDirectory = File(context.filesDir, "tests/payment-restart-${UUID.randomUUID()}").apply { mkdirs() }
        val purchase = AppActorStorePurchase(
            productId = "com.appactor.coins.100",
            productType = AppActorProductType.Unknown,
            purchaseToken = "token_unknown_restart_123",
            orderId = "GPA.unknown.restart.1234",
            purchaseTimeMillis = 1_710_000_000_000,
            purchaseState = com.appactor.android.billing.AppActorStorePurchaseState.Purchased,
            isAcknowledged = false,
            rawPurchaseData = "{\"purchaseToken\":\"token_unknown_restart_123\"}",
            purchaseSignature = "signature_unknown_restart_123",
        )
        // Legacy stored state.
        AppActorAtomicJsonReceiptQueueStore(context, sharedDirectory).upsert(
            AppActorReceiptQueueItem(
                key = AppActorReceiptQueueItem.makeKey(
                    purchaseToken = purchase.purchaseToken,
                    productId = purchase.productId,
                ),
                appUserId = "user_android_123",
                packageName = context.packageName,
                environment = "production",
                productId = purchase.productId,
                productType = AppActorProductType.Unknown.wireValue,
                purchaseToken = purchase.purchaseToken,
                purchaseTime = purchase.purchaseTimeMillis.toString(),
                purchaseState = "PURCHASED",
                orderId = purchase.orderId,
                sourceIntent = "sync",
                idempotencyKey = "google:${purchase.productId}:${purchase.purchaseToken}",
                createdAtMillis = 1_710_000_000_000,
                lastUpdatedAtMillis = 1_710_000_000_000,
                retryCount = 3,
                phase = com.appactor.android.storage.AppActorReceiptQueuePhase.DeadLettered,
                lastError = "unknown_product_type: dead-lettered before restart",
                rawPurchaseData = purchase.rawPurchaseData,
                purchaseSignature = purchase.purchaseSignature,
            )
        )

        val secondBoot = createDependencies(
            receiptResponse = AppActorBackendHttpResponse(
                body = receiptResponse,
                statusCode = 200,
                requestId = "req_restart_recovery",
                signatureVerified = true,
            ),
            offeringsEnvelope = fixtureOfferings(),
            directory = sharedDirectory,
            activePurchases = listOf(purchase),
        )

        val recovered = secondBoot.processor.syncCurrentPurchases()

        assertTrue(recovered?.hasActiveEntitlement("premium") == true)
        assertEquals(1, secondBoot.syncRequests.size)
        assertEquals("consumable", secondBoot.syncRequests.single().purchases.single().productType)
        assertTrue(secondBoot.queueStore.snapshot().isEmpty())
    }

    @Test
    fun `drain ready queue prioritizes immediately ready receipts over delayed retries`() = runBlocking {
        val receiptResponse = fixtureReceiptResponse("fixtures/backend/google_receipt_ok.json")
        val postStarted = CountDownLatch(1)
        val dependencies = createDependencies(
            receiptResponse = AppActorBackendHttpResponse(
                body = receiptResponse,
                statusCode = 200,
                requestId = receiptResponse.requestId,
                signatureVerified = true,
            ),
            postReceiptStarted = postStarted,
        )
        val now = System.currentTimeMillis()
        val delayedKey = AppActorReceiptQueueItem.makeKey(
            purchaseToken = "token_delayed_future_123",
            productId = "com.appactor.pro.monthly",
            basePlanId = "monthly001",
        )
        dependencies.queueStore.upsert(
            AppActorReceiptQueueItem(
                key = delayedKey,
                appUserId = "user_android_123",
                packageName = context.packageName,
                environment = "production",
                productId = "com.appactor.pro.monthly",
                productType = AppActorProductType.Subscription.wireValue,
                purchaseToken = "token_delayed_future_123",
                purchaseTime = "1710000000000",
                purchaseState = "PURCHASED",
                orderId = "GPA.delayed.future",
                basePlanId = "monthly001",
                offerId = "intro7d",
                idempotencyKey = "google:com.appactor.pro.monthly:monthly001:token_delayed_future_123",
                createdAtMillis = now,
                lastUpdatedAtMillis = now,
                nextRetryAtMillis = now + 60_000L,
                phase = com.appactor.android.storage.AppActorReceiptQueuePhase.NeedsPost,
            )
        )

        dependencies.processor.drainReadyQueue()

        dependencies.queueStore.upsert(
            AppActorReceiptQueueItem(
                key = AppActorReceiptQueueItem.makeKey(
                    purchaseToken = "token_waiting_identity_123",
                    productId = "com.appactor.pro.monthly",
                    basePlanId = "monthly001",
                ),
                appUserId = "user_waiting",
                packageName = context.packageName,
                environment = "production",
                productId = "com.appactor.pro.monthly",
                productType = AppActorProductType.Subscription.wireValue,
                purchaseToken = "token_waiting_identity_123",
                purchaseTime = "1710000000000",
                purchaseState = "PURCHASED",
                orderId = "GPA.waiting.identity",
                basePlanId = "monthly001",
                offerId = "intro7d",
                idempotencyKey = "google:com.appactor.pro.monthly:monthly001:token_waiting_identity_123",
                createdAtMillis = now,
                lastUpdatedAtMillis = now,
                phase = com.appactor.android.storage.AppActorReceiptQueuePhase.NeedsPost,
            )
        )

        dependencies.processor.drainReadyQueue()

        assertTrue(postStarted.await(1, TimeUnit.SECONDS))
        assertEquals(1, dependencies.postedReceipts.size)
        assertEquals("token_waiting_identity_123", dependencies.postedReceipts.single().purchaseToken)

        dependencies.queueStore.remove(delayedKey)
        dependencies.processor.drainReadyQueue()
        Unit
    }

    @Test
    fun `restore purchases posts bulk restore and returns customer snapshot`() = runBlocking {
        val restoreResponse = fixtureRestoreResponse("fixtures/backend/google_restore_sample.json").copy(requestDateMs = 1710000000000L)
        val activePurchase = AppActorStorePurchase(
            productId = "com.appactor.pro.monthly",
            productType = AppActorProductType.Subscription,
            purchaseToken = "token_restore_123",
            orderId = "GPA.restore.1234",
            purchaseTimeMillis = 1_710_000_000_000,
            purchaseState = com.appactor.android.billing.AppActorStorePurchaseState.Purchased,
            basePlanId = "monthly001",
            offerId = "intro7d",
            priceAmountMicros = 4_990_000,
            currencyCode = "USD",
            isAcknowledged = false,
            isAutoRenewing = true,
        )
        val dependencies = createDependencies(
            receiptResponse = AppActorBackendHttpResponse(
                body = fixtureReceiptResponse("fixtures/backend/google_receipt_ok.json"),
                statusCode = 200,
                requestId = "unused",
                signatureVerified = true,
            ),
            activePurchases = listOf(activePurchase, activePurchase.copy(
                purchaseToken = "unpaid", purchaseState = com.appactor.android.billing.AppActorStorePurchaseState.Pending,
            )),
            restoreResponse = AppActorBackendHttpResponse(
                body = restoreResponse,
                statusCode = 200,
                requestId = restoreResponse.requestId,
                signatureVerified = true,
            ),
        )

        val info = dependencies.processor.restorePurchases()

        assertEquals(1710000000000L, info.snapshotDate?.toEpochMilli())
        assertTrue(info.hasActiveEntitlement("premium"))
        assertEquals(1, dependencies.restoreRequests.size)
        assertEquals("restore", dependencies.restoreRequests.single().sourceIntent)
        assertEquals("restore_flow", dependencies.restoreRequests.single().clientDeliverySource)
        assertTrue(dependencies.restoreRequests.single().clientObservedAt?.isNotBlank() == true)
        assertEquals("token_restore_123", dependencies.restoreRequests.single().purchases.single().purchaseToken)
        assertEquals(4_990_000L, dependencies.restoreRequests.single().purchases.single().priceAmountMicros)
        assertEquals("USD", dependencies.restoreRequests.single().purchases.single().currency)
        assertFalse(AppActorBackendJson.instance.encodeToString(dependencies.restoreRequests.single()).contains("\"placement\""))
        assertEquals(0, dependencies.postedReceipts.size)
        assertEquals(listOf("token_restore_123"), dependencies.acknowledgedTokens)
        assertTrue(dependencies.queueStore.snapshot().isEmpty())
        assertTrue(dependencies.ledgerStore.isPosted("user_android_123:google:com.appactor.pro.monthly:monthly001:token_restore_123"))
    }

    @Test
    fun `restore purchases clears deferred pending state after successful bulk restore`() = runBlocking {
        val pendingPrefs = context.appActorPreferences("com.appactor.android.pending_purchases")
        val now = 1_710_000_000_000L
        val token = "token_restore_pending_123"
        pendingPrefs.edit()
            .clear()
            .putString(token, "com.appactor.pro.monthly|$now|$now|attempt-restore-pending")
            .apply()
        try {
            val restoreResponse = fixtureRestoreResponse("fixtures/backend/google_restore_sample.json")
            val activePurchase = AppActorStorePurchase(
                productId = "com.appactor.pro.monthly",
                productType = AppActorProductType.Subscription,
                purchaseToken = token,
                orderId = "GPA.restore.pending.1234",
                purchaseTimeMillis = now,
                purchaseState = com.appactor.android.billing.AppActorStorePurchaseState.Purchased,
                basePlanId = "monthly001",
                offerId = "intro7d",
                isAcknowledged = false,
                isAutoRenewing = true,
            )
            val dependencies = createDependencies(
                receiptResponse = AppActorBackendHttpResponse(
                    body = fixtureReceiptResponse("fixtures/backend/google_receipt_ok.json"),
                    statusCode = 200,
                    requestId = "unused",
                    signatureVerified = true,
                ),
                activePurchases = listOf(activePurchase),
                restoreResponse = AppActorBackendHttpResponse(
                    body = restoreResponse,
                    statusCode = 200,
                    requestId = restoreResponse.requestId,
                    signatureVerified = true,
                ),
                dateProviderMillis = { now + 1_000 },
            )
            val deferredCallbacks = mutableListOf<String>()
            dependencies.processor.onDeferredPurchaseResolved = { productId, customerInfo ->
                if (customerInfo.hasActiveEntitlement("premium")) {
                    deferredCallbacks += productId
                }
            }

            dependencies.processor.restorePurchases()

            assertEquals(listOf("com.appactor.pro.monthly"), deferredCallbacks)
            assertFalse(pendingPrefs.contains(token))
        } finally {
            pendingPrefs.edit().clear().apply()
        }
    }

    @Test
    fun `restore purchases only finalizes active purchases confirmed by restore batch`() = runBlocking {
        val restoreResponse = fixtureRestoreResponse("fixtures/backend/google_restore_sample.json")
        val successfulPurchase = AppActorStorePurchase(
            productId = "com.appactor.pro.monthly",
            productType = AppActorProductType.Subscription,
            purchaseToken = "token_restore_ok",
            orderId = "GPA.restore.ok",
            purchaseTimeMillis = 1_710_000_000_000,
            purchaseState = com.appactor.android.billing.AppActorStorePurchaseState.Purchased,
            basePlanId = "monthly001",
            offerId = "intro7d",
            isAcknowledged = false,
            isAutoRenewing = true,
        )
        val conflictedPurchase = successfulPurchase.copy(
            purchaseToken = "token_restore_conflict",
            orderId = "GPA.restore.conflict",
            purchaseTimeMillis = 1_710_000_000_001,
        )
        val dependencies = createDependencies(
            receiptResponse = AppActorBackendHttpResponse(
                body = fixtureReceiptResponse("fixtures/backend/google_receipt_ok.json"),
                statusCode = 200,
                requestId = "unused",
                signatureVerified = true,
            ),
            activePurchases = listOf(successfulPurchase, conflictedPurchase),
            restoreResponse = AppActorBackendHttpResponse(
                body = restoreResponse.copy(
                    restoredCount = 1,
                    results = listOf(
                        AppActorGoogleBatchResultDTO(
                            purchaseToken = successfulPurchase.purchaseToken,
                            productId = successfulPurchase.productId,
                            basePlanId = successfulPurchase.basePlanId,
                            offerId = successfulPurchase.offerId,
                            status = "synced",
                        ),
                        AppActorGoogleBatchResultDTO(
                            purchaseToken = conflictedPurchase.purchaseToken,
                            productId = conflictedPurchase.productId,
                            basePlanId = conflictedPurchase.basePlanId,
                            offerId = conflictedPurchase.offerId,
                            status = "conflict",
                            message = "owner conflict",
                        ),
                    ),
                ),
                statusCode = 200,
                requestId = restoreResponse.requestId,
                signatureVerified = true,
            ),
        )

        val info = dependencies.processor.restorePurchases()

        assertTrue(info.hasActiveEntitlement("premium"))
        // Conflicted purchases are enqueued individually for acknowledgement.
        assertEquals(listOf("token_restore_ok", "token_restore_conflict"), dependencies.acknowledgedTokens)
        assertTrue(dependencies.ledgerStore.isPosted("user_android_123:google:com.appactor.pro.monthly:monthly001:token_restore_conflict"))
    }

    @Test
    fun `restore purchases adopts canonical app user id from backend response`() = runBlocking {
        val restoreResponse = fixtureRestoreResponse("fixtures/backend/google_restore_sample.json")
        val activePurchase = AppActorStorePurchase(
            productId = "com.appactor.pro.monthly",
            productType = AppActorProductType.Subscription,
            purchaseToken = "token_restore_canonical",
            orderId = "GPA.restore.canonical",
            purchaseTimeMillis = 1_710_000_000_000,
            purchaseState = com.appactor.android.billing.AppActorStorePurchaseState.Purchased,
            basePlanId = "monthly001",
            offerId = "intro7d",
            isAcknowledged = false,
            isAutoRenewing = true,
        )
        val identityStore = createMockIdentityStore(initialAppUserId = "appactor-anon-old")
        val dependencies = createDependencies(
            receiptResponse = AppActorBackendHttpResponse(
                body = fixtureReceiptResponse("fixtures/backend/google_receipt_ok.json"),
                statusCode = 200,
                requestId = "unused",
                signatureVerified = true,
            ),
            activePurchases = listOf(activePurchase),
            restoreResponse = AppActorBackendHttpResponse(
                body = restoreResponse.copy(
                    appUserId = "user_google_canonical",
                    restoredCount = 1,
                    transferred = true,
                    results = listOf(
                        AppActorGoogleBatchResultDTO(
                            purchaseToken = activePurchase.purchaseToken,
                            productId = activePurchase.productId,
                            basePlanId = activePurchase.basePlanId,
                            offerId = activePurchase.offerId,
                            status = "synced",
                        ),
                    ),
                ),
                statusCode = 200,
                requestId = restoreResponse.requestId,
                signatureVerified = true,
            ),
            identityStore = identityStore,
        )

        val info = dependencies.processor.restorePurchases()

        assertEquals("user_google_canonical", dependencies.identityStore.currentAppUserId)
        assertEquals("user_google_canonical", info.appUserId)
    }

    @Test
    fun `restore purchases can restore from history without active purchases`() = runBlocking {
        val restoreResponse = fixtureRestoreResponse("fixtures/backend/google_restore_sample.json")
        val historyPurchase = com.appactor.android.billing.AppActorStorePurchaseHistoryRecord(
            productId = "com.appactor.pro.monthly",
            productType = AppActorProductType.Subscription,
            purchaseToken = "token_history_restore_123",
            purchaseTimeMillis = 1_710_000_000_000,
            basePlanId = "monthly001",
            offerId = "intro7d",
        )
        val dependencies = createDependencies(
            receiptResponse = AppActorBackendHttpResponse(
                body = fixtureReceiptResponse("fixtures/backend/google_receipt_ok.json"),
                statusCode = 200,
                requestId = "unused",
                signatureVerified = true,
            ),
            historyPurchases = listOf(historyPurchase),
            restoreResponse = AppActorBackendHttpResponse(
                body = restoreResponse,
                statusCode = 200,
                requestId = restoreResponse.requestId,
                signatureVerified = true,
            ),
        )

        val info = dependencies.processor.restorePurchases()

        assertTrue(info.hasActiveEntitlement("premium"))
        assertEquals(1, dependencies.restoreRequests.size)
        assertEquals("token_history_restore_123", dependencies.restoreRequests.single().purchases.single().purchaseToken)
        assertTrue(dependencies.acknowledgedTokens.isEmpty())
        assertTrue(dependencies.consumedTokens.isEmpty())
    }

    @Test
    fun `restore purchases dedupes history and active candidates while finalizing only active purchases`() = runBlocking {
        val restoreResponse = fixtureRestoreResponse("fixtures/backend/google_restore_sample.json")
        val activePurchase = AppActorStorePurchase(
            productId = "com.appactor.pro.monthly",
            productType = AppActorProductType.Subscription,
            purchaseToken = "token_restore_dupe_123",
            orderId = "GPA.restore.dupe.1234",
            purchaseTimeMillis = 1_710_000_000_000,
            purchaseState = com.appactor.android.billing.AppActorStorePurchaseState.Purchased,
            basePlanId = "monthly001",
            offerId = "intro7d",
            isAcknowledged = false,
            isAutoRenewing = true,
        )
        val duplicateHistory = com.appactor.android.billing.AppActorStorePurchaseHistoryRecord(
            productId = activePurchase.productId,
            productType = AppActorProductType.Subscription,
            purchaseToken = activePurchase.purchaseToken,
            purchaseTimeMillis = activePurchase.purchaseTimeMillis,
            basePlanId = activePurchase.basePlanId,
            offerId = activePurchase.offerId,
        )
        val historyOnly = com.appactor.android.billing.AppActorStorePurchaseHistoryRecord(
            productId = "com.appactor.pro.yearly",
            productType = AppActorProductType.Subscription,
            purchaseToken = "token_history_only_123",
            purchaseTimeMillis = 1_710_000_100_000,
            basePlanId = "yearly001",
        )
        val dependencies = createDependencies(
            receiptResponse = AppActorBackendHttpResponse(
                body = fixtureReceiptResponse("fixtures/backend/google_receipt_ok.json"),
                statusCode = 200,
                requestId = "unused",
                signatureVerified = true,
            ),
            activePurchases = listOf(activePurchase),
            historyPurchases = listOf(duplicateHistory, historyOnly),
            restoreResponse = AppActorBackendHttpResponse(
                body = restoreResponse,
                statusCode = 200,
                requestId = restoreResponse.requestId,
                signatureVerified = true,
            ),
        )

        dependencies.processor.restorePurchases()

        val requestPurchases = dependencies.restoreRequests.single().purchases
        assertEquals(2, requestPurchases.size)
        assertTrue(requestPurchases.any { it.purchaseToken == "token_restore_dupe_123" })
        assertTrue(requestPurchases.any { it.purchaseToken == "token_history_only_123" })
        assertEquals(listOf("token_restore_dupe_123"), dependencies.acknowledgedTokens)
        assertFalse(dependencies.ledgerStore.isPosted("user_android_123:google:com.appactor.pro.yearly:yearly001:token_history_only_123"))
    }

    @Test
    fun `restore purchases posts untyped active purchases as receipts without reposting restored ones`() = runBlocking {
        val restoreResponse = fixtureRestoreResponse("fixtures/backend/google_restore_sample.json")
        val restoredSubscription = AppActorStorePurchase(
            productId = "com.appactor.pro.monthly",
            productType = AppActorProductType.Subscription,
            purchaseToken = "token_restore_followup_123",
            orderId = "GPA.restore.followup.1234",
            purchaseTimeMillis = 1_710_000_000_000,
            purchaseState = com.appactor.android.billing.AppActorStorePurchaseState.Purchased,
            basePlanId = "monthly001",
            offerId = "intro7d",
            isAcknowledged = false,
            isAutoRenewing = true,
            rawPurchaseData = "{\"purchaseToken\":\"token_restore_followup_123\"}",
            purchaseSignature = "signature_restore_followup_123",
        )
        val unresolvedInApp = AppActorStorePurchase(
            productId = "com.appactor.coins.100",
            productType = AppActorProductType.Unknown,
            purchaseToken = "token_restore_followup_coins_123",
            orderId = "GPA.restore.followup.coins.1234",
            purchaseTimeMillis = 1_710_000_100_000,
            purchaseState = com.appactor.android.billing.AppActorStorePurchaseState.Purchased,
            isAcknowledged = false,
            rawPurchaseData = "{\"purchaseToken\":\"token_restore_followup_coins_123\"}",
            purchaseSignature = "signature_restore_followup_coins_123",
        )
        val dependencies = createDependencies(
            receiptResponse = AppActorBackendHttpResponse(
                body = fixtureReceiptResponse("fixtures/backend/google_receipt_ok.json"),
                statusCode = 200,
                requestId = "req_receipt_followup",
                signatureVerified = true,
            ),
            offeringsEnvelope = fixtureOfferingsWithoutProduct("com.appactor.coins.100"),
            activePurchases = listOf(restoredSubscription, unresolvedInApp),
            restoreResponse = AppActorBackendHttpResponse(
                body = restoreResponse,
                statusCode = 200,
                requestId = restoreResponse.requestId,
                signatureVerified = true,
            ),
        )

        val info = dependencies.processor.restorePurchases()

        assertTrue(info.hasActiveEntitlement("premium"))
        val restorePurchases = dependencies.restoreRequests.single().purchases
        assertEquals(1, restorePurchases.size)
        assertEquals("token_restore_followup_123", restorePurchases.single().purchaseToken)
        // The backend types the coins from its catalog.
        val coinsReceipt = dependencies.postedReceipts.single()
        assertEquals("token_restore_followup_coins_123", coinsReceipt.purchaseToken)
        assertEquals("non_consumable", coinsReceipt.productType)
        assertTrue(dependencies.syncRequests.isEmpty())
        assertEquals(
            listOf("token_restore_followup_123", "token_restore_followup_coins_123"),
            dependencies.acknowledgedTokens,
        )
        assertTrue(dependencies.queueStore.snapshot().isEmpty())
        assertTrue(dependencies.ledgerStore.isPosted("user_android_123:google:com.appactor.pro.monthly:monthly001:token_restore_followup_123"))
    }

    @Test
    fun `restore purchases sends history candidates in multiple batches without dropping overflow`() = runBlocking {
        val restoreResponse = fixtureRestoreResponse("fixtures/backend/google_restore_sample.json")
        val historyPurchases = (0 until 1001).map { index ->
            com.appactor.android.billing.AppActorStorePurchaseHistoryRecord(
                productId = "com.appactor.pro.monthly",
                productType = AppActorProductType.Subscription,
                purchaseToken = "token_history_batch_$index",
                purchaseTimeMillis = 1_710_000_000_000L + index,
                basePlanId = "monthly001",
                offerId = "intro7d",
            )
        }
        val dependencies = createDependencies(
            receiptResponse = AppActorBackendHttpResponse(
                body = fixtureReceiptResponse("fixtures/backend/google_receipt_ok.json"),
                statusCode = 200,
                requestId = "unused",
                signatureVerified = true,
            ),
            historyPurchases = historyPurchases,
            restoreResponse = AppActorBackendHttpResponse(
                body = restoreResponse,
                statusCode = 200,
                requestId = restoreResponse.requestId,
                signatureVerified = true,
            ),
        )

        val info = dependencies.processor.restorePurchases()

        assertTrue(info.hasActiveEntitlement("premium"))
        // Maximum 20 purchases per restore request.
        assertEquals(51, dependencies.restoreRequests.size)
        assertEquals(List(50) { 20 } + 1, dependencies.restoreRequests.map { it.purchases.size })
        assertEquals(1001, dependencies.restoreRequests.sumOf { it.purchases.size })
        assertEquals("token_history_batch_0", dependencies.restoreRequests.first().purchases.first().purchaseToken)
        assertEquals("token_history_batch_1000", dependencies.restoreRequests.last().purchases.last().purchaseToken)
        assertTrue(dependencies.acknowledgedTokens.isEmpty())
    }

    @Test
    fun `restore purchases fails fast when purchase history query fails`() = runBlocking {
        val dependencies = createDependencies(
            receiptResponse = AppActorBackendHttpResponse(
                body = fixtureReceiptResponse("fixtures/backend/google_receipt_ok.json"),
                statusCode = 200,
                requestId = "unused",
                signatureVerified = true,
            ),
            historyQueryError = AppActorError.Network(
                description = "Failed to query Google Play purchase history.",
                throwable = IllegalStateException("history down"),
            ),
        )

        val error = runCatching {
            dependencies.processor.restorePurchases()
        }.exceptionOrNull()

        assertTrue(error is AppActorError.Network)
        assertTrue(dependencies.restoreRequests.isEmpty())
        assertTrue(dependencies.postedReceipts.isEmpty())
        assertTrue(dependencies.fetchedCustomers.isEmpty())
    }

    @Test
    fun `restore purchases fails when a later history batch leaves remaining records unrecovered`() = runBlocking {
        val restoreResponse = fixtureRestoreResponse("fixtures/backend/google_restore_sample.json")
        val customerEnvelope = fixtureCustomerEnvelope("fixtures/backend/customer_android_active.json")
        val historyPurchases = (0 until 1001).map { index ->
            historyRecord(
                productId = "com.appactor.pro.monthly",
                purchaseToken = "token_history_partial_$index",
                purchaseTimeMillis = 1_710_000_000_000L + index,
            )
        }
        val dependencies = createDependencies(
            receiptResponse = AppActorBackendHttpResponse(
                body = fixtureReceiptResponse("fixtures/backend/google_receipt_ok.json"),
                statusCode = 200,
                requestId = "unused",
                signatureVerified = true,
            ),
            customerResponse = AppActorBackendHttpResponse(
                body = customerEnvelope,
                statusCode = 200,
                requestId = customerEnvelope.requestId,
                signatureVerified = true,
            ),
            historyPurchases = historyPurchases,
            restoreOutcomes = listOf(
                RestoreOutcome.Success(
                    AppActorBackendHttpResponse(
                        body = restoreResponse,
                        statusCode = 200,
                        requestId = restoreResponse.requestId,
                        signatureVerified = true,
                    )
                ),
                RestoreOutcome.Failure(
                    AppActorError.Network(
                        description = "restore batch failed",
                        throwable = IllegalStateException("batch two down"),
                    )
                ),
            ),
        )

        val error = runCatching {
            dependencies.processor.restorePurchases()
        }.exceptionOrNull()

        assertTrue(error is AppActorError.Network)
        assertEquals(2, dependencies.restoreRequests.size)
        assertEquals(listOf(20, 20), dependencies.restoreRequests.map { it.purchases.size })
        assertEquals(1, dependencies.fetchedCustomers.size)
        assertTrue(dependencies.postedReceipts.isEmpty())
    }

    @Test
    fun `a restore failed by a server error reports the transient server error`() = runBlocking {
        val restoreResponse = fixtureRestoreResponse("fixtures/backend/google_restore_sample.json")
        val customerEnvelope = fixtureCustomerEnvelope("fixtures/backend/customer_android_active.json")
        val historyPurchases = (0 until 21).map { index ->
            historyRecord(
                productId = "com.appactor.pro.monthly",
                purchaseToken = "token_history_503_$index",
                purchaseTimeMillis = 1_710_000_000_000L + index,
            )
        }
        val dependencies = createDependencies(
            receiptResponse = AppActorBackendHttpResponse(
                body = fixtureReceiptResponse("fixtures/backend/google_receipt_ok.json"),
                statusCode = 200,
                requestId = "unused",
                signatureVerified = true,
            ),
            customerResponse = AppActorBackendHttpResponse(
                body = customerEnvelope,
                statusCode = 200,
                requestId = customerEnvelope.requestId,
                signatureVerified = true,
            ),
            historyPurchases = historyPurchases,
            restoreOutcomes = listOf(
                RestoreOutcome.Success(
                    AppActorBackendHttpResponse(
                        body = restoreResponse,
                        statusCode = 200,
                        requestId = restoreResponse.requestId,
                        signatureVerified = true,
                    )
                ),
                RestoreOutcome.Failure(AppActorBackendException.Http(statusCode = 503, retryAfterSeconds = 30.0)),
            ),
        )

        val error = runCatching {
            dependencies.processor.restorePurchases()
        }.exceptionOrNull()

        val serverError = error as AppActorError.Server
        assertEquals(503, serverError.statusCode)
        assertEquals(30.0, serverError.retryAfterSeconds)
        assertTrue(serverError.isTransient)
    }

    @Test
    fun `restore purchases falls back to single receipt pipeline when bulk restore fails`() = runBlocking {
        val customerEnvelope = fixtureCustomerEnvelope("fixtures/backend/customer_android_active.json")
        val activePurchase = AppActorStorePurchase(
            productId = "com.appactor.pro.monthly",
            productType = AppActorProductType.Subscription,
            purchaseToken = "token_restore_fallback_123",
            orderId = "GPA.restore.fallback.1234",
            purchaseTimeMillis = 1_710_000_000_000,
            purchaseState = com.appactor.android.billing.AppActorStorePurchaseState.Purchased,
            basePlanId = "monthly001",
            offerId = "intro7d",
            isAcknowledged = false,
            isAutoRenewing = true,
            rawPurchaseData = "{\"purchaseToken\":\"token_restore_fallback_123\"}",
            purchaseSignature = "signature_restore_fallback_123",
        )
        val dependencies = createDependencies(
            receiptResponse = AppActorBackendHttpResponse(
                body = fixtureReceiptResponse("fixtures/backend/google_receipt_ok.json"),
                statusCode = 200,
                requestId = "req_receipt_fallback",
                signatureVerified = true,
            ),
            customerResponse = AppActorBackendHttpResponse(
                body = customerEnvelope,
                statusCode = 200,
                requestId = customerEnvelope.requestId,
                signatureVerified = true,
            ),
            activePurchases = listOf(activePurchase),
            restoreThrowable = IllegalStateException("restore down"),
        )

        val info = dependencies.processor.restorePurchases()

        assertTrue(info.hasActiveEntitlement("premium"))
        assertEquals(1, dependencies.restoreRequests.size)
        assertEquals(1, dependencies.syncRequests.size)
        assertEquals("restore", dependencies.syncRequests.single().sourceIntent)
        assertEquals("user_restore", dependencies.syncRequests.single().source)
        assertEquals("restore_flow", dependencies.syncRequests.single().clientDeliverySource)
        assertTrue(dependencies.postedReceipts.isEmpty())
        assertTrue(dependencies.fetchedCustomers.isEmpty())
    }

    @Test
    fun `restore fallback returns canonical customer resolved by sync`() = runBlocking {
        val receiptResponse = fixtureReceiptResponse("fixtures/backend/google_receipt_ok.json")
        val activePurchase = AppActorStorePurchase(
            productId = "com.appactor.pro.monthly",
            productType = AppActorProductType.Subscription,
            purchaseToken = "token_restore_fallback_canonical_123",
            orderId = "GPA.restore.fallback.canonical.1234",
            purchaseTimeMillis = 1_710_000_000_000,
            purchaseState = com.appactor.android.billing.AppActorStorePurchaseState.Purchased,
            basePlanId = "monthly001",
            offerId = "intro7d",
            isAcknowledged = false,
            isAutoRenewing = true,
            rawPurchaseData = "{\"purchaseToken\":\"token_restore_fallback_canonical_123\"}",
            purchaseSignature = "signature_restore_fallback_canonical_123",
        )
        val identityStore = createMockIdentityStore(initialAppUserId = "appactor-anon-old")
        val dependencies = createDependencies(
            receiptResponse = AppActorBackendHttpResponse(
                body = receiptResponse,
                statusCode = 200,
                requestId = receiptResponse.requestId,
                signatureVerified = true,
            ),
            activePurchases = listOf(activePurchase),
            syncResponse = AppActorBackendHttpResponse(
                body = AppActorGoogleSyncResponseDTO(
                    appUserId = "user_google_canonical",
                    customer = requireNotNull(receiptResponse.customer),
                    syncedCount = 1,
                    transferred = true,
                    results = listOf(
                        AppActorGoogleBatchResultDTO(
                            purchaseToken = activePurchase.purchaseToken,
                            productId = activePurchase.productId,
                            basePlanId = activePurchase.basePlanId,
                            offerId = activePurchase.offerId,
                            status = "synced",
                        ),
                    ),
                    requestId = "req_restore_fallback_sync",
                ),
                statusCode = 200,
                requestId = "req_restore_fallback_sync",
                signatureVerified = true,
            ),
            restoreThrowable = IllegalStateException("restore down"),
            identityStore = identityStore,
        )

        val info = dependencies.processor.restorePurchases()

        assertEquals("user_google_canonical", dependencies.identityStore.currentAppUserId)
        assertEquals("user_google_canonical", info.appUserId)
        assertEquals("appactor-anon-old", dependencies.syncRequests.single().appUserId)
        assertEquals("restore", dependencies.syncRequests.single().sourceIntent)
        assertEquals("user_restore", dependencies.syncRequests.single().source)
        assertTrue(dependencies.fetchedCustomers.isEmpty())
    }

    // region — MockK Identity Store Factory

    private fun createMockIdentityStore(
        initialAppUserId: String? = "user_android_123",
    ): AppActorIdentityStore {
        var storedAppUserId: String? = initialAppUserId
        var storedLastRequestId: String? = null

        val mock = mockk<AppActorIdentityStore>(relaxed = true)
        every { mock.currentAppUserId } answers { storedAppUserId }
        every { mock.installId } returns "install_123"
        every { mock.lastRequestId } answers { storedLastRequestId }
        every { mock.ensureAppUserId() } answers {
            storedAppUserId ?: "user_android_123".also { storedAppUserId = it }
        }
        every { mock.setAppUserId(any()) } answers { storedAppUserId = firstArg() }
        every { mock.replaceAppUserId(any(), any()) } answers {
            if (storedAppUserId == firstArg<String>()) storedAppUserId = secondArg()
        }
        every { mock.setLastRequestId(any()) } answers { storedLastRequestId = firstArg() }
        every { mock.clearIdentity() } answers {
            storedAppUserId = null
            storedLastRequestId = null
        }
        return mock
    }

    // endregion

    // region — MockK Backend Client Factory

    private fun createMockBackendClient(
        offeringsResponse: AppActorBackendHttpResponse<AppActorOfferingsEnvelopeDTO>,
        receiptResponse: AppActorBackendHttpResponse<AppActorGoogleReceiptResponseDTO>,
        receiptResponses: List<AppActorBackendHttpResponse<AppActorGoogleReceiptResponseDTO>> = emptyList(),
        customerResponse: AppActorBackendHttpResponse<AppActorCustomerEnvelopeDTO>? = null,
        restoreResponse: AppActorBackendHttpResponse<AppActorGoogleRestoreResponseDTO>? = null,
        syncResponse: AppActorBackendHttpResponse<AppActorGoogleSyncResponseDTO>? = null,
        restoreThrowable: Throwable? = null,
        syncThrowable: Throwable? = null,
        restoreOutcomes: List<RestoreOutcome> = emptyList(),
        postReceiptStarted: CountDownLatch? = null,
        releasePostedReceipt: CountDownLatch? = null,
        postedReceipts: MutableList<AppActorGoogleReceiptRequestDTO>,
        fetchedCustomers: MutableList<String>,
        restoreRequests: MutableList<AppActorGoogleRestoreRequestDTO>,
        syncRequests: MutableList<AppActorGoogleSyncRequestDTO>,
        maxConcurrentReceiptPosts: AtomicInteger,
    ): AppActorBackendClient {
        val queuedReceiptResponses = ArrayDeque(receiptResponses)
        val queuedRestoreOutcomes = ArrayDeque(restoreOutcomes)
        val activeGooglePosts = AtomicInteger(0)
        var currentOfferingsResponse = offeringsResponse

        val mock = mockk<AppActorBackendClient>()

        coEvery { mock.identify(any()) } throws IllegalStateException("Unused in payment processor tests.")
        coEvery { mock.login(any()) } throws IllegalStateException("Unused in payment processor tests.")

        coEvery { mock.getOfferings(any()) } coAnswers { currentOfferingsResponse }

        coEvery { mock.getCustomer(any(), any()) } coAnswers {
            val appUserId: String = firstArg()
            fetchedCustomers += appUserId
            customerResponse ?: error("No fake customer response configured.")
        }

        coEvery { mock.getRemoteConfigs(any(), any(), any(), any()) } throws IllegalStateException("Unused in payment processor tests.")

        coEvery { mock.postGoogleReceipt(any()) } coAnswers {
            val request: AppActorGoogleReceiptRequestDTO = firstArg()
            val inFlight = activeGooglePosts.incrementAndGet()
            maxConcurrentReceiptPosts.updateAndGet { current -> maxOf(current, inFlight) }
            try {
                postReceiptStarted?.countDown()
                releasePostedReceipt?.await(5, TimeUnit.SECONDS)
                postedReceipts += request
                if (queuedReceiptResponses.isNotEmpty()) {
                    queuedReceiptResponses.removeFirst()
                } else {
                    receiptResponse
                }
            } finally {
                activeGooglePosts.decrementAndGet()
            }
        }

        coEvery { mock.postGoogleRestore(any()) } coAnswers {
            val request: AppActorGoogleRestoreRequestDTO = firstArg()
            restoreRequests += request
            if (queuedRestoreOutcomes.isNotEmpty()) {
                when (val outcome = queuedRestoreOutcomes.removeFirst()) {
                    is RestoreOutcome.Success -> outcome.response
                    is RestoreOutcome.Failure -> throw outcome.throwable
                }
            } else {
                restoreThrowable?.let { throw it }
                restoreResponse ?: error("No fake restore response configured.")
            }
        }

        coEvery { mock.postGoogleSync(any()) } coAnswers {
            val request: AppActorGoogleSyncRequestDTO = firstArg()
            val inFlight = activeGooglePosts.incrementAndGet()
            maxConcurrentReceiptPosts.updateAndGet { current -> maxOf(current, inFlight) }
            try {
                postReceiptStarted?.countDown()
                releasePostedReceipt?.await(5, TimeUnit.SECONDS)
                syncRequests += request
                syncThrowable?.let { throw it }
                syncResponse?.let { return@coAnswers it }
                restoreResponse?.let {
                    return@coAnswers AppActorBackendHttpResponse(
                        body = AppActorGoogleSyncResponseDTO(
                            customer = it.body?.customer ?: error("No fake restore customer configured."),
                            syncedCount = it.body?.restoredCount ?: request.purchases.size,
                            transferred = it.body?.transferred ?: false,
                            results = it.body?.results ?: emptyList(),
                            requestId = it.body?.requestId,
                        ),
                        statusCode = it.statusCode,
                        requestId = it.requestId,
                        eTag = it.eTag,
                        isNotModified = it.isNotModified,
                        signatureHeaders = it.signatureHeaders,
                        signatureVerified = it.signatureVerified,
                    )
                }
                val receiptCustomer = receiptResponse.body?.customer
                if (receiptCustomer != null) {
                    return@coAnswers AppActorBackendHttpResponse(
                        body = AppActorGoogleSyncResponseDTO(
                            customer = receiptCustomer,
                            syncedCount = request.purchases.size,
                            transferred = false,
                            results = request.purchases.map { purchase ->
                                AppActorGoogleBatchResultDTO(
                                    purchaseToken = purchase.purchaseToken,
                                    productId = purchase.productId,
                                    basePlanId = purchase.basePlanId,
                                    offerId = purchase.offerId,
                                    status = "synced",
                                )
                            },
                            requestId = receiptResponse.body?.requestId,
                        ),
                        statusCode = receiptResponse.statusCode,
                        requestId = receiptResponse.requestId,
                        eTag = receiptResponse.eTag,
                        isNotModified = receiptResponse.isNotModified,
                        signatureHeaders = receiptResponse.signatureHeaders,
                        signatureVerified = receiptResponse.signatureVerified,
                    )
                }
                error("No fake sync response configured.")
            } finally {
                activeGooglePosts.decrementAndGet()
            }
        }

        return mock
    }

    // endregion

    // region — MockK Store Adapter Factory

    private fun createMockStoreAdapter(
        activePurchases: List<AppActorStorePurchase> = emptyList(),
        historyPurchases: List<com.appactor.android.billing.AppActorStorePurchaseHistoryRecord> = emptyList(),
        historyQueryError: Throwable? = null,
        storefront: AppActorStorefront? = null,
        acknowledgedTokens: MutableList<String>,
        consumedTokens: MutableList<String>,
    ): AppActorStoreAdapter {
        val mock = mockk<AppActorStoreAdapter>()

        coEvery { mock.connect() } returns Unit
        every { mock.shutdown() } returns Unit

        coEvery { mock.queryProductDetails(any()) } coAnswers {
            val requests: List<AppActorStoreProductRequest> = firstArg()
            requests.map { request ->
                AppActorStoreProduct(
                    productId = request.productId,
                    productType = request.productType,
                    basePlanId = request.basePlanId,
                    offerId = request.offerId,
                    localizedPrice = if (request.productType == AppActorProductType.Subscription) "$4.99" else "$1.99",
                    priceAmountMicros = if (request.productType == AppActorProductType.Subscription) 4_990_000 else 1_990_000,
                    currencyCode = "USD",
                )
            }
        }
        coEvery { mock.queryProductDetails(any(), any()) } coAnswers {
            mock.queryProductDetails(firstArg())
        }

        coEvery { mock.launchPurchase(any(), any()) } coAnswers {
            val request: AppActorStoreProductRequest = secondArg()
            AppActorStorePurchaseLaunchResult.Purchased(
                purchases = listOf(
                    AppActorStorePurchase(
                        productId = request.productId,
                        productType = request.productType,
                        purchaseToken = "token_123",
                        orderId = "GPA.1234",
                        purchaseTimeMillis = 1_710_000_000_000,
                        purchaseState = com.appactor.android.billing.AppActorStorePurchaseState.Purchased,
                        basePlanId = request.basePlanId,
                        offerId = request.offerId,
                        priceAmountMicros = if (request.productType == AppActorProductType.Subscription) 4_990_000 else 1_990_000,
                        currencyCode = "USD",
                        isAcknowledged = false,
                        isAutoRenewing = true,
                        obfuscatedAccountId = request.obfuscatedAccountId,
                        rawPurchaseData = "{\"purchaseToken\":\"token_123\"}",
                        purchaseSignature = "signature_123",
                    )
                )
            )
        }

        every { mock.purchaseUpdates() } returns emptyFlow()
        every { mock.currentStorefront() } returns storefront

        coEvery { mock.queryActivePurchases() } returns activePurchases

        coEvery { mock.queryPurchaseHistory() } coAnswers {
            historyQueryError?.let { throw it }
            historyPurchases
        }

        coEvery { mock.acknowledgePurchase(any()) } coAnswers {
            acknowledgedTokens += firstArg<String>()
        }

        coEvery { mock.consumePurchase(any()) } coAnswers {
            consumedTokens += firstArg<String>()
        }

        return mock
    }

    // endregion

    @Test
    fun `drainForScheduler waits for priorHeadlessDrainJob before reading queue`() = runBlocking {
        val drainGate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val priorDrain = async { drainGate.await() }
        val deps = createDependencies(
            receiptResponse = AppActorBackendHttpResponse(fixtureReceiptResponse("fixtures/backend/google_receipt_ok.json"), 200),
            priorHeadlessDrainJob = priorDrain,
        )
        deps.queueStore.upsert(
            purchaseFlowReceipt("tok_wait_headless", "user_android_123").copy(
                nextRetryAtMillis = 0L,
            ),
        )

        val drainDeferred = async(Dispatchers.IO) { deps.processor.drainForScheduler() }
        kotlinx.coroutines.delay(100)
        assertTrue(deps.postedReceipts.isEmpty())
        assertFalse(drainDeferred.isCompleted)

        drainGate.complete(Unit)
        val hasPending = kotlinx.coroutines.withTimeout(5_000) { drainDeferred.await() }
        assertFalse(hasPending)
        assertEquals(1, deps.postedReceipts.size)
        deps.processor.shutdown()
    }

    // region — Dependencies

    private fun createDependencies(
        failCustomerWrite: Boolean = false,
        receiptResponse: AppActorBackendHttpResponse<AppActorGoogleReceiptResponseDTO>,
        customerResponse: AppActorBackendHttpResponse<AppActorCustomerEnvelopeDTO>? = null,
        activePurchases: List<AppActorStorePurchase> = emptyList(),
        historyPurchases: List<com.appactor.android.billing.AppActorStorePurchaseHistoryRecord> = emptyList(),
        restoreResponse: AppActorBackendHttpResponse<AppActorGoogleRestoreResponseDTO>? = null,
        syncResponse: AppActorBackendHttpResponse<AppActorGoogleSyncResponseDTO>? = null,
        restoreThrowable: Throwable? = null,
        syncThrowable: Throwable? = null,
        restoreOutcomes: List<RestoreOutcome> = emptyList(),
        receiptResponses: List<AppActorBackendHttpResponse<AppActorGoogleReceiptResponseDTO>> = emptyList(),
        historyQueryError: Throwable? = null,
        storefront: AppActorStorefront? = null,
        pipelineEvents: MutableList<AppActorReceiptPipelineEvent>? = null,
        offeringsEnvelope: AppActorOfferingsEnvelopeDTO = fixtureOfferings(),
        directory: File? = null,
        identityStore: AppActorIdentityStore = createMockIdentityStore(),
        postReceiptStarted: CountDownLatch? = null,
        releasePostedReceipt: CountDownLatch? = null,
        dateProviderMillis: () -> Long = { System.currentTimeMillis() },
        priorHeadlessDrainJob: kotlinx.coroutines.Job? = null,
    ): Dependencies {
        val actualDirectory = directory ?: File(context.filesDir, "tests/payment-${UUID.randomUUID()}").apply { mkdirs() }
        val postedReceipts = mutableListOf<AppActorGoogleReceiptRequestDTO>()
        val fetchedCustomers = mutableListOf<String>()
        val restoreRequests = mutableListOf<AppActorGoogleRestoreRequestDTO>()
        val syncRequests = mutableListOf<AppActorGoogleSyncRequestDTO>()
        val maxConcurrentReceiptPosts = AtomicInteger(0)
        val acknowledgedTokens = mutableListOf<String>()
        val consumedTokens = mutableListOf<String>()

        val backendClient = createMockBackendClient(
            offeringsResponse = AppActorBackendHttpResponse(
                body = offeringsEnvelope,
                statusCode = 200,
                requestId = offeringsEnvelope.requestId,
                signatureVerified = true,
            ),
            receiptResponse = receiptResponse,
            receiptResponses = receiptResponses,
            customerResponse = customerResponse,
            restoreResponse = restoreResponse,
            syncResponse = syncResponse,
            restoreThrowable = restoreThrowable,
            syncThrowable = syncThrowable,
            restoreOutcomes = restoreOutcomes,
            postReceiptStarted = postReceiptStarted,
            releasePostedReceipt = releasePostedReceipt,
            postedReceipts = postedReceipts,
            fetchedCustomers = fetchedCustomers,
            restoreRequests = restoreRequests,
            syncRequests = syncRequests,
            maxConcurrentReceiptPosts = maxConcurrentReceiptPosts,
        )
        val storeAdapter = createMockStoreAdapter(
            activePurchases = activePurchases,
            historyPurchases = historyPurchases,
            historyQueryError = historyQueryError,
            storefront = storefront,
            acknowledgedTokens = acknowledgedTokens,
            consumedTokens = consumedTokens,
        )
        val offlineProductCatalogStore = AppActorOfflineProductCatalogStore(
            AppActorETagManager(
                diskStore = AppActorCacheDiskStore(context, File(context.cacheDir, "tests/offline-product-${UUID.randomUUID()}")),
                responseVerificationEnabled = false,
            )
        )
        val offeringsManager = AppActorOfferingsManager(
            backendClient = backendClient,
            cacheStore = AppActorOfferingsCacheStore(
                AppActorETagManager(
                    diskStore = AppActorCacheDiskStore(context, File(context.cacheDir, "tests/off-${UUID.randomUUID()}")),
                    responseVerificationEnabled = false,
                )
            ),
            offlineProductCatalogStore = offlineProductCatalogStore,
            storeAdapter = storeAdapter,
        )
        runBlocking { offeringsManager.getOfferings() }
        val customerCacheStore = if (failCustomerWrite) mockk<AppActorCustomerCacheStore> {
            every { save(any(), any(), any(), any()) } throws java.io.IOException("Full disk")
        } else AppActorCustomerCacheStore(
            AppActorETagManager(
                diskStore = AppActorCacheDiskStore(context, File(context.cacheDir, "tests/customer-${UUID.randomUUID()}")),
                responseVerificationEnabled = false,
            )
        )
        val customerManager = AppActorCustomerManager(
            configuration = AppActorConfiguration(
                context = context,
                apiKey = "pk_test_123",
                appUserId = "user_android_123",
                environment = AppActorEnvironment.Production,
            ),
            backendClient = backendClient,
            cacheStore = customerCacheStore,
            identityStore = identityStore,
            offeringsManager = offeringsManager,
            offlineProductCatalogStore = offlineProductCatalogStore,
            storeAdapter = storeAdapter,
        )
        val queueStore = AppActorAtomicJsonReceiptQueueStore(context, actualDirectory)
        val ledgerStore = AppActorAtomicJsonPostedLedgerStore(context, actualDirectory)
        val processor = AppActorPaymentProcessor(
            configuration = AppActorConfiguration(
                context = context,
                apiKey = "pk_test_123",
                appUserId = "user_android_123",
                environment = AppActorEnvironment.Production,
            ),
            backendClient = backendClient,
            storeAdapter = storeAdapter,
            queueStore = queueStore,
            postedLedgerStore = ledgerStore,
            customerManager = customerManager,
            identityStore = identityStore,
            offeringsManager = offeringsManager,
            offlineProductCatalogStore = offlineProductCatalogStore,
            packageName = context.packageName,
            onPipelineEvent = { event -> pipelineEvents?.add(event) },
            dateProviderMillis = dateProviderMillis,
            priorHeadlessDrainJob = priorHeadlessDrainJob,
        )

        return Dependencies(
            processor = processor,
            backendClient = backendClient,
            storeAdapter = storeAdapter,
            queueStore = queueStore,
            ledgerStore = ledgerStore,
            offeringsManager = offeringsManager,
            directory = actualDirectory,
            identityStore = identityStore,
            postedReceipts = postedReceipts,
            fetchedCustomers = fetchedCustomers,
            restoreRequests = restoreRequests,
            syncRequests = syncRequests,
            maxConcurrentReceiptPosts = maxConcurrentReceiptPosts,
            acknowledgedTokens = acknowledgedTokens,
            consumedTokens = consumedTokens,
        )
    }

    // endregion

    // region — Helpers

    private fun purchaseFlowReceipt(token: String, appUserId: String): AppActorReceiptQueueItem {
        val now = System.currentTimeMillis()
        return AppActorReceiptQueueItem(
            key = AppActorReceiptQueueItem.makeKey(
                purchaseToken = token,
                productId = "com.appactor.pro.monthly",
                basePlanId = "monthly001",
                orderId = "GPA.$token",
            ),
            appUserId = appUserId,
            packageName = context.packageName,
            environment = "production",
            productId = "com.appactor.pro.monthly",
            productType = AppActorProductType.Subscription.wireValue,
            purchaseToken = token,
            purchaseTime = "1710000000000",
            purchaseState = "PURCHASED",
            orderId = "GPA.$token",
            basePlanId = "monthly001",
            idempotencyKey = "google:com.appactor.pro.monthly:monthly001:$token",
            clientPurchaseAttemptStartedAt = AppActorBridgeReceiptEvent.millisToIso8601(now),
            clientDeliverySource = "purchase_flow",
            clientPurchaseAttemptId = "attempt-$token",
            createdAtMillis = now,
            lastUpdatedAtMillis = now,
        )
    }

    private fun legacyDeadLetterUnderPlaceholderId(): AppActorReceiptQueueItem {
        val now = System.currentTimeMillis()
        return AppActorReceiptQueueItem(
            key = "google:com.appactor.pro.monthly:monthly001:token_legacy_dead",
            appUserId = "null",
            packageName = context.packageName,
            environment = "production",
            productId = "com.appactor.pro.monthly",
            productType = AppActorProductType.Subscription.wireValue,
            purchaseToken = "token_legacy_dead",
            purchaseTime = "1710000000000",
            purchaseState = "PURCHASED",
            basePlanId = "monthly001",
            idempotencyKey = "google:com.appactor.pro.monthly:monthly001:token_legacy_dead",
            isAcknowledged = true,
            createdAtMillis = now,
            lastUpdatedAtMillis = now,
            phase = com.appactor.android.storage.AppActorReceiptQueuePhase.DeadLettered,
            lastError = "MALFORMED_PAYLOAD (finalized locally)",
        )
    }

    private fun planlessMonthlyPurchase(): AppActorStorePurchase {
        return AppActorStorePurchase(
            productId = "com.appactor.pro.monthly",
            productType = AppActorProductType.Subscription,
            purchaseToken = "token_123",
            orderId = "GPA.1234",
            purchaseTimeMillis = 1_710_000_000_000,
            purchaseState = com.appactor.android.billing.AppActorStorePurchaseState.Purchased,
            isAcknowledged = false,
            isAutoRenewing = true,
        )
    }

    private fun monthlyPackage(): AppActorPackage {
        return AppActorPackage(
            id = "pkg_pro_monthly",
            packageType = AppActorPackageType.Monthly,
            store = AppActorStore.PlayStore,
            productId = "com.appactor.pro.monthly",
            productType = AppActorProductType.Subscription,
            basePlanId = "monthly001",
            offerId = "intro7d",
        )
    }

    private fun historyRecord(
        productId: String = "com.appactor.pro.monthly",
        purchaseToken: String = "token_history_123",
        purchaseTimeMillis: Long = 1_710_000_000_000L,
        productType: AppActorProductType = AppActorProductType.Subscription,
        basePlanId: String? = "monthly001",
        offerId: String? = "intro7d",
    ): com.appactor.android.billing.AppActorStorePurchaseHistoryRecord {
        return com.appactor.android.billing.AppActorStorePurchaseHistoryRecord(
            productId = productId,
            productType = productType,
            purchaseToken = purchaseToken,
            orderId = "GPA.history.${purchaseToken.takeLast(6)}",
            purchaseTimeMillis = purchaseTimeMillis,
            basePlanId = basePlanId,
            offerId = offerId,
            isAutoRenewing = productType == AppActorProductType.Subscription,
            rawPurchaseData = "{\"purchaseToken\":\"$purchaseToken\"}",
            purchaseSignature = "signature_$purchaseToken",
        )
    }

    private fun fixtureOfferings(): AppActorOfferingsEnvelopeDTO {
        val payload = requireNotNull(
            javaClass.classLoader?.getResource("fixtures/backend/offerings_android_sample.json")
        ).readText()
        return AppActorBackendJson.instance.decodeFromString(payload)
    }

    private fun fixtureOfferingsWithoutProduct(productId: String): AppActorOfferingsEnvelopeDTO {
        val base = fixtureOfferings()
        fun AppActorOfferingDTO.filtered(): AppActorOfferingDTO {
            return copy(
                packages = packages.mapNotNull { pkg ->
                    val filteredProducts = pkg.products.filterNot { it.productId == productId }
                    if (filteredProducts.isEmpty()) {
                        null
                    } else {
                        pkg.copy(products = filteredProducts)
                    }
                }
            )
        }

        return base.copy(
            data = base.data.copy(
                currentOffering = base.data.currentOffering?.filtered(),
                offerings = base.data.offerings.map { it.filtered() },
                productEntitlements = base.data.productEntitlements.filterKeys { key ->
                    !key.contains(productId)
                },
            )
        )
    }

    private fun fixtureReceiptResponse(path: String): AppActorGoogleReceiptResponseDTO {
        val payload = requireNotNull(javaClass.classLoader?.getResource(path)).readText()
        return AppActorBackendJson.instance.decodeFromString(payload)
    }

    private fun fixtureCustomerEnvelope(path: String): AppActorCustomerEnvelopeDTO {
        val payload = requireNotNull(javaClass.classLoader?.getResource(path)).readText()
        return AppActorBackendJson.instance.decodeFromString(payload)
    }

    private fun fixtureRestoreResponse(path: String): AppActorGoogleRestoreResponseDTO {
        val payload = requireNotNull(javaClass.classLoader?.getResource(path)).readText()
        return AppActorBackendJson.instance.decodeFromString(payload)
    }

    // endregion

    // region — Data Classes

    private data class Dependencies(
        val processor: AppActorPaymentProcessor,
        val backendClient: AppActorBackendClient,
        val storeAdapter: AppActorStoreAdapter,
        val queueStore: AppActorAtomicJsonReceiptQueueStore,
        val ledgerStore: AppActorAtomicJsonPostedLedgerStore,
        val offeringsManager: AppActorOfferingsManager,
        val directory: File,
        val identityStore: AppActorIdentityStore,
        val postedReceipts: MutableList<AppActorGoogleReceiptRequestDTO>,
        val fetchedCustomers: MutableList<String>,
        val restoreRequests: MutableList<AppActorGoogleRestoreRequestDTO>,
        val syncRequests: MutableList<AppActorGoogleSyncRequestDTO>,
        val maxConcurrentReceiptPosts: AtomicInteger,
        val acknowledgedTokens: MutableList<String>,
        val consumedTokens: MutableList<String>,
    )

    private sealed interface RestoreOutcome {
        data class Success(
            val response: AppActorBackendHttpResponse<AppActorGoogleRestoreResponseDTO>,
        ) : RestoreOutcome

        data class Failure(
            val throwable: Throwable,
        ) : RestoreOutcome
    }

    // endregion
}
