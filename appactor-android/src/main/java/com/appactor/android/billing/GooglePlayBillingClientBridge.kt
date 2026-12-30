package com.appactor.android.billing

import android.app.Activity
import android.content.Context
import com.android.billingclient.api.AcknowledgePurchaseParams
import com.android.billingclient.api.BillingClient
import com.android.billingclient.api.BillingClient.BillingResponseCode
import com.android.billingclient.api.BillingFlowParams
import com.android.billingclient.api.BillingResult
import com.android.billingclient.api.ConsumeParams
import com.android.billingclient.api.ProductDetails
import com.android.billingclient.api.Purchase
import com.android.billingclient.api.PurchasesUpdatedListener
import com.android.billingclient.api.QueryProductDetailsParams
import com.android.billingclient.api.QueryPurchasesParams
import com.appactor.android.internal.logging.AppActorLogger
import com.appactor.android.internal.runtime.appActorBackgroundExceptionHandler
import com.appactor.android.internal.runtime.throwIfCancellation
import com.appactor.android.models.AppActorError
import com.appactor.android.models.AppActorProductType
import com.appactor.android.models.AppActorStoreCapability
import com.appactor.android.models.AppActorStorefront
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import java.lang.ref.WeakReference
import kotlin.coroutines.resume

internal class GooglePlayBillingClientBridge(
    context: Context,
    private val billingClientFactory: (Context, PurchasesUpdatedListener) -> BillingClient = ::createBillingClient,
    private val purchaseFlowTimeoutMillis: Long = PURCHASE_FLOW_TIMEOUT_MS,
) : AppActorGoogleBillingClient {

    internal companion object {
        const val BILLING_CONNECT_TIMEOUT_MS = 4_000L
        const val STOREFRONT_QUERY_TIMEOUT_MS = 1_500L
        const val PURCHASE_FLOW_TIMEOUT_MS = 10L * 60L * 1_000L
        const val RECONNECT_DELAY_START_MS = 1_000L
        const val RECONNECT_DELAY_MAX_MS = 60_000L
    }

    private val applicationContext = context.applicationContext
    internal val bridgeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + appActorBackgroundExceptionHandler)
    internal val connectionMutex = Mutex()
    internal val requestQueueMutex = Mutex()
    internal val reconnectLock = Any()
    internal val requestDrainLock = Any()
    private val purchaseUpdatesChannel = Channel<AppActorBillingPurchaseUpdate>(capacity = Channel.UNLIMITED)
    private val purchaseSlotLock = Any()
    private var activePurchaseSlot: PendingPurchaseSlot? = null
    private val purchasesUpdatedListener = PurchasesUpdatedListener { billingResult, purchases ->
        val purchaseList = purchases.orEmpty()
        val matchedSlot = takeMatchingPurchaseSlot(billingResult, purchaseList)
        val resolvedProductType = matchedSlot?.productType ?: AppActorProductType.Unknown
        val launched = matchedSlot?.let { purchaseList.filter(it::matches) }.orEmpty()
        val launch = billingResult.toLaunchResult(
            productType = resolvedProductType,
            purchases = launched,
            expectedProductId = matchedSlot?.expectedProductId,
        )
        val handled = resumePurchaseContinuationIfActive(matchedSlot?.continuation, launch)
        // Play can combine a checkout and unrelated renewals in the same callback. Forward
        // only paid purchases that were not delivered to the waiting flow.
        val purchasePayloads = purchaseList
            .filter { it.pendingPurchaseUpdate == null && it.purchaseState == Purchase.PurchaseState.PURCHASED }
            .filterNot { handled && launch is AppActorBillingLaunchResult.Purchased && it in launched }
            .map { it.toPayload(if (it in launched) resolvedProductType else AppActorProductType.Unknown) }
        if (purchasePayloads.isNotEmpty() && !isShutDown) {
            val sent = purchaseUpdatesChannel.trySend(
                AppActorBillingPurchaseUpdate(
                    purchaseTokens = purchasePayloads.mapTo(linkedSetOf()) { it.purchaseToken },
                    purchases = purchasePayloads,
                )
            )
            if (sent.isFailure && !sent.isClosed && !isShutDown) {
                AppActorLogger.warn("[Billing] Dropped purchase update before delivery.")
            }
        }
    }
    internal val billingClient: BillingClient = billingClientFactory(applicationContext, purchasesUpdatedListener)

    @Volatile
    internal var activeConnectionAttempt: CompletableDeferred<Unit>? = null

    // Whether startConnection() last reported a working setup. With automatic service
    // reconnection billingClient.isReady is always true, so it can't tell a device whose Play
    // billing is unavailable, or a service connection that died, from a working one.
    @Volatile
    internal var isSetUp: Boolean = false

    @Volatile
    internal var lastSetupResult: BillingResult? = null

    @Volatile
    internal var isShutDown: Boolean = false

    @Volatile
    internal var reconnectJob: Job? = null

    @Volatile
    internal var requestDrainJob: Job? = null

    @Volatile
    internal var reconnectDelayMs: Long = RECONNECT_DELAY_START_MS

    @Volatile
    internal var storefront: AppActorStorefront? = null
    @Volatile
    internal var capabilities: Set<AppActorStoreCapability> = emptySet()
    internal val pendingRequests = ArrayDeque<QueuedBillingRequest>()

    private class PendingPurchaseSlot(
        val expectedProductId: String,
        val productType: AppActorProductType,
        val accountId: String?,
        val existingTokens: Set<String>,
        val deferredProducts: List<String>,
        val continuation: CancellableContinuation<AppActorBillingLaunchResult>,
        var timeoutJob: Job? = null,
    ) {
        fun matches(purchase: Purchase): Boolean {
            val account = purchase.accountIdentifiers?.obfuscatedAccountId
            if (!accountId.isNullOrBlank() && !account.isNullOrBlank() && account != accountId) return false
            purchase.pendingPurchaseUpdate?.let { return expectedProductId in it.products.orEmpty() }
            if (purchase.purchaseToken in existingTokens) return false
            if (expectedProductId in purchase.products) return true
            return purchase.purchaseToken.isNotBlank() && purchase.products.any { it in deferredProducts }
        }
    }

    @OptIn(InternalCoroutinesApi::class)
    private fun resumePurchaseContinuationIfActive(
        continuation: CancellableContinuation<AppActorBillingLaunchResult>?,
        result: AppActorBillingLaunchResult,
    ): Boolean {
        if (continuation == null) return false
        val resumeToken = continuation.tryResume(result, null) ?: return false
        continuation.completeResume(resumeToken)
        return true
    }

    private fun takeMatchingPurchaseSlot(
        billingResult: BillingResult,
        purchases: List<Purchase>,
    ): PendingPurchaseSlot? = synchronized(purchaseSlotLock) {
        val current = activePurchaseSlot ?: return@synchronized null
        val matchesPurchase = billingResult.responseCode != BillingResponseCode.OK ||
            purchases.isEmpty() ||
            purchases.any(current::matches)
        if (!matchesPurchase) return@synchronized null
        activePurchaseSlot = null
        current.timeoutJob?.cancel()
        current
    }

    private fun takeActivePurchaseSlot(): PendingPurchaseSlot? = synchronized(purchaseSlotLock) {
        activePurchaseSlot?.also {
            activePurchaseSlot = null
            it.timeoutJob?.cancel()
        }
    }

    // Clears the waiting purchase only while it is still [slot].
    private fun releasePurchaseSlot(slot: PendingPurchaseSlot?) {
        if (slot == null) return
        synchronized(purchaseSlotLock) {
            if (activePurchaseSlot === slot) {
                activePurchaseSlot = null
            }
        }
        slot.timeoutJob?.cancel()
    }

    private fun shutDownPurchaseResult(): AppActorBillingLaunchResult =
        AppActorBillingLaunchResult.Failed(error = AppActorError.NotConfigured)

	override suspend fun connect() {
        if (isShutDown) return
        if (isSetUp) {
            refreshConnectedState()
            return
        }
        // Best effort, as before: the call that follows still runs when the setup fails, and the
        // library reconnects for it. The setup result feeds isConnected() and the capabilities.
        try {
            awaitConnected(scheduleReconnectOnFailure = true)
        } catch (throwable: Throwable) {
            currentCoroutineContext().ensureActive()
            AppActorLogger.debug("Billing setup failed: ${throwable.message}")
        }
    }

    override fun shutdown() {
        isShutDown = true
        markDisconnected()
        // A purchase waiting on the Play sheet would otherwise never return: nothing resumes it
        // once the listener is gone. What the user still buys there, the next session syncs.
        resumePurchaseContinuationIfActive(takeActivePurchaseSlot()?.continuation, shutDownPurchaseResult())
        synchronized(requestDrainLock) {
            requestDrainJob?.cancel()
            requestDrainJob = null
        }
        synchronized(reconnectLock) {
            reconnectJob?.cancel()
            reconnectJob = null
        }
        // Failed rather than cancelled: whoever awaits it was not cancelled.
        activeConnectionAttempt?.completeExceptionally(shutDownError())
        activeConnectionAttempt = null
        purchaseUpdatesChannel.close()
        bridgeScope.cancel()
        failPendingRequests(shutDownError())
        billingClient.endConnection()
    }

    override fun isConnected(): Boolean = isSetUp

    override fun currentStorefront(): AppActorStorefront? = storefront

    override fun currentCapabilities(): Set<AppActorStoreCapability> = capabilities

    override suspend fun queryProductDetails(
        products: List<AppActorBillingQueryProduct>,
    ): List<AppActorBillingProductDetailsPayload> {
        return billingQueryBatches(products).flatMap { queryBatch(it) }
    }

    private suspend fun queryBatch(
        products: List<AppActorBillingQueryProduct>,
    ): List<AppActorBillingProductDetailsPayload> {
        return executeWhenReady {
            val queryProducts = products
                .map { product ->
                    QueryProductDetailsParams.Product.newBuilder()
                        .setProductId(product.productId)
                        .setProductType(product.productType.toBillingProductType())
                        .build()
                }

            suspendCancellableCoroutine { continuation ->
                val params = QueryProductDetailsParams.newBuilder()
                    .setProductList(queryProducts)
                    .build()

                queryProductDetailsAsync(params) { billingResult, queryResult ->
                    logProductDetailsQueryResult(
                        products = products,
                        billingResult = billingResult,
                    )
                    if (billingResult.responseCode != BillingResponseCode.OK) {
                        continuation.resumeWith(
                            Result.failure(
                                billingResult.toBillingError("Failed to query product details.")
                            )
                        )
                        return@queryProductDetailsAsync
                    }

                    queryResult.unfetchedProductList.orEmpty().forEach { unfetchedProduct ->
                        AppActorLogger.info(
                            "[Billing] queryProductDetails unfetched productId=${unfetchedProduct.productId} " +
                                "productType=${unfetchedProduct.productType} statusCode=${unfetchedProduct.statusCode} " +
                                "serializedDocid=${unfetchedProduct.serializedDocid ?: "null"}"
                        )
                    }

                    continuation.resume(
                        queryResult.productDetailsList.orEmpty().map { productDetails ->
                            val requestedType = products.firstOrNull { product ->
                                product.productId == productDetails.productId &&
                                    product.productType.toBillingProductType() == productDetails.productType
                            }?.productType
                            productDetails.toPayload(requestedType)
                        }
                    )
                }
            }
        }
    }

    override suspend fun launchPurchase(
        activity: Activity,
        productDetails: ProductDetails?,
        productType: AppActorProductType,
        offerToken: String?,
        obfuscatedAccountId: String?,
        oldPurchaseToken: String?,
        replacementMode: Int?,
    ): AppActorBillingLaunchResult {
        val activityRef = WeakReference(activity)
        connect()
        val resolvedProductDetails = productDetails ?: throw AppActorError.InvalidConfiguration(
            "Billing product details are unavailable for purchase launch."
        )

        val productDetailsParamsBuilder = BillingFlowParams.ProductDetailsParams.newBuilder()
            .setProductDetails(resolvedProductDetails)

        if (!offerToken.isNullOrBlank()) {
            productDetailsParamsBuilder.setOfferToken(offerToken)
        }

        val paramsBuilder = BillingFlowParams.newBuilder()
            .setProductDetailsParamsList(listOf(productDetailsParamsBuilder.build()))

        if (!obfuscatedAccountId.isNullOrBlank()) {
            paramsBuilder.setObfuscatedAccountId(obfuscatedAccountId)
        }

        if (!oldPurchaseToken.isNullOrBlank()) {
            val subscriptionUpdateParams = BillingFlowParams.SubscriptionUpdateParams.newBuilder()
                .setOldPurchaseToken(oldPurchaseToken)
            if (replacementMode != null) {
                subscriptionUpdateParams.setSubscriptionReplacementMode(replacementMode)
            }
            paramsBuilder.setSubscriptionUpdateParams(subscriptionUpdateParams.build())
        }
        val params = paramsBuilder.build()

        // DEFERRED can report a new token still carrying the old product until renewal.
        val active = if (!oldPurchaseToken.isNullOrBlank() &&
            replacementMode == BillingFlowParams.SubscriptionUpdateParams.ReplacementMode.DEFERRED
        ) {
            queryPurchases(AppActorProductType.Subscription)
        } else emptyList()
        val existingTokens = active.mapTo(mutableSetOf()) { it.purchaseToken }
        oldPurchaseToken?.let { existingTokens.add(it) }
        val deferredProducts = active.firstOrNull { it.purchaseToken == oldPurchaseToken }?.products.orEmpty()

        // Google requires launchBillingFlow on the main thread. There the failure the library also
        // posts to the listener runs after this returns, instead of racing it.
        return withContext(Dispatchers.Main.immediate) {
            val targetActivity = activityRef.get()
                ?: throw AppActorError.PurchaseFailed("Activity is no longer available to launch purchase flow.")
            suspendCancellableCoroutine { continuation ->
                val slot = PendingPurchaseSlot(
                    expectedProductId = resolvedProductDetails.productId,
                    productType = productType,
                    accountId = obfuscatedAccountId,
                    existingTokens = existingTokens,
                    deferredProducts = deferredProducts,
                    continuation = continuation,
                )
                val replacedConflict = synchronized(purchaseSlotLock) {
                    if (isShutDown) {
                        null
                    } else if (activePurchaseSlot != null) {
                        true
                    } else {
                        activePurchaseSlot = slot
                        false
                    }
                }
                if (replacedConflict == null) {
                    resumePurchaseContinuationIfActive(continuation, shutDownPurchaseResult())
                    return@suspendCancellableCoroutine
                }
                if (replacedConflict) {
                    resumePurchaseContinuationIfActive(
                        continuation,
                        AppActorBillingLaunchResult.Failed(AppActorError.PurchaseAlreadyInProgress),
                    )
                    return@suspendCancellableCoroutine
                }
                slot.timeoutJob = bridgeScope.launch {
                    delay(purchaseFlowTimeoutMillis)
                    val expired = synchronized(purchaseSlotLock) {
                        if (activePurchaseSlot === slot) {
                            activePurchaseSlot = null
                            true
                        } else {
                            false
                        }
                    }
                    if (expired) {
                        resumePurchaseContinuationIfActive(
                            slot.continuation,
                            AppActorBillingLaunchResult.Failed(
                                AppActorError.Network("Google Play purchase flow timed out.")
                            ),
                        )
                    }
                }
                continuation.invokeOnCancellation { releasePurchaseSlot(slot) }
                val launchResult = billingClient.launchBillingFlow(targetActivity, params)
                if (launchResult.responseCode != BillingResponseCode.OK) {
                    releasePurchaseSlot(slot)
                    var failure = launchResult
                    if (launchResult.responseCode == BillingResponseCode.SERVICE_DISCONNECTED) {
                        markDisconnected()
                        scheduleReconnect()
                        lastSetupResult?.takeIf { isBillingUnavailable() }?.let { failure = it }
                    }
                    resumePurchaseContinuationIfActive(continuation, failure.toLaunchResult(productType = productType))
                }
            }
        }
    }

    override fun purchaseUpdates(): Flow<AppActorBillingPurchaseUpdate> {
        return purchaseUpdatesChannel.receiveAsFlow()
            .onStart {
                warmConnectionInBackground()
            }
    }

    override suspend fun queryPurchases(productType: AppActorProductType): List<AppActorBillingPurchasePayload> {
        if (productType == AppActorProductType.Unknown) return emptyList()

        return executeWhenReady {
            suspendCancellableCoroutine { continuation ->
                val params = QueryPurchasesParams.newBuilder()
                    .setProductType(productType.toBillingProductType())
                    .build()

                queryPurchasesAsync(params) { billingResult, purchases ->
                    if (billingResult.responseCode != BillingResponseCode.OK) {
                        continuation.resumeWith(
                            Result.failure(
                                billingResult.toBillingError("Failed to query purchases.")
                            )
                        )
                        return@queryPurchasesAsync
                    }

                    continuation.resume(
                        purchases.orEmpty().filter { it.purchaseState == Purchase.PurchaseState.PURCHASED }.map { purchase ->
                            purchase.toPayload(productType = productType)
                        }
                    )
                }
            }
        }
    }

    // Returns active/owned purchases mapped to history payloads. Expired subscriptions
    // and consumed one-time products are NOT included — the backend is authoritative for
    // full history via RTDN.
    override suspend fun queryPurchaseHistory(
        productType: AppActorProductType,
    ): List<AppActorBillingPurchaseHistoryPayload> {
        return queryPurchases(productType).map { it.toHistoryPayload() }
    }

    override suspend fun acknowledgePurchase(purchaseToken: String) {
        executeWhenReady {
            suspendCancellableCoroutine<Unit> { continuation ->
                val params = AcknowledgePurchaseParams.newBuilder()
                    .setPurchaseToken(purchaseToken)
                    .build()

                acknowledgePurchase(params) { billingResult ->
                    if (billingResult.responseCode == BillingResponseCode.OK) {
                        continuation.resume(Unit)
                    } else {
                        continuation.resumeWith(
                            Result.failure(
                                billingResult.toBillingError("Failed to acknowledge purchase.")
                            )
                        )
                    }
                }
            }
        }
    }

    override suspend fun consumePurchase(purchaseToken: String) {
        val billingResult = executeWhenReady {
            suspendCancellableCoroutine<BillingResult> { continuation ->
                val params = ConsumeParams.newBuilder()
                    .setPurchaseToken(purchaseToken)
                    .build()

                consumeAsync(params) { billingResult, _ -> continuation.resume(billingResult) }
            }
        }
        if (billingResult.responseCode == BillingResponseCode.OK || isConsumedAlready(billingResult, purchaseToken)) {
            return
        }
        throw billingResult.toBillingError("Failed to consume purchase.")
    }

    // After a bulk sync or restore the backend has consumed the purchase. ITEM_NOT_OWNED refreshes
    // Play's cache; Google: "if you are trying to consume an item and if the updated purchase
    // information says it is already consumed, you can ignore the error now."
    private suspend fun isConsumedAlready(billingResult: BillingResult, purchaseToken: String): Boolean {
        if (billingResult.responseCode != BillingResponseCode.ITEM_NOT_OWNED) return false
        val owned = runCatching { queryPurchases(AppActorProductType.Consumable) }
            .onFailure(::throwIfCancellation)
            .getOrNull() ?: return false
        return owned.none { it.purchaseToken == purchaseToken }
    }
}
