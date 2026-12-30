package com.appactor.android.billing

import com.appactor.android.billing.GooglePlayBillingClientBridge.Companion.BILLING_CONNECT_TIMEOUT_MS
import com.appactor.android.billing.GooglePlayBillingClientBridge.Companion.RECONNECT_DELAY_MAX_MS
import com.appactor.android.billing.GooglePlayBillingClientBridge.Companion.RECONNECT_DELAY_START_MS
import com.appactor.android.billing.GooglePlayBillingClientBridge.Companion.STOREFRONT_QUERY_TIMEOUT_MS
import android.content.Context
import com.android.billingclient.api.BillingClient
import com.android.billingclient.api.BillingClient.BillingResponseCode
import com.android.billingclient.api.BillingResult
import com.android.billingclient.api.GetBillingConfigParams
import com.android.billingclient.api.ProductDetails
import com.android.billingclient.api.Purchase
import com.android.billingclient.api.PurchasesUpdatedListener
import com.android.billingclient.api.PendingPurchasesParams
import com.appactor.android.internal.logging.AppActorLogger
import com.appactor.android.models.AppActorError
import com.appactor.android.models.AppActorPricingPhase
import com.appactor.android.models.AppActorProductType
import com.appactor.android.models.AppActorRecurrenceMode
import com.appactor.android.models.AppActorStore
import com.appactor.android.models.AppActorStoreCapability
import com.appactor.android.models.AppActorStorefront
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import kotlin.math.min

internal suspend fun GooglePlayBillingClientBridge.queryStorefront(): AppActorStorefront? {
    if (!supportsFeature(BillingClient.FeatureType.BILLING_CONFIG)) {
        return null
    }
    return suspendCancellableCoroutine { continuation ->
        billingClient.getBillingConfigAsync(
            GetBillingConfigParams.newBuilder().build(),
        ) { billingResult, billingConfig ->
            if (billingResult.responseCode == BillingResponseCode.OK) {
                continuation.resume(
                    AppActorStorefront(
                        store = AppActorStore.PlayStore,
                        countryCode = billingConfig?.countryCode?.takeIf(String::isNotBlank),
                    ),
                )
            } else {
                continuation.resume(null)
            }
        }
    }
}

internal fun GooglePlayBillingClientBridge.resolveCapabilities(): Set<AppActorStoreCapability> {
    if (!isSetUp) {
        return emptySet()
    }
    return linkedSetOf<AppActorStoreCapability>().apply {
        add(AppActorStoreCapability.Purchases)
        add(AppActorStoreCapability.InAppProducts)
        if (supportsFeature(BillingClient.FeatureType.SUBSCRIPTIONS)) {
            add(AppActorStoreCapability.Subscriptions)
        }
        if (supportsFeature(BillingClient.FeatureType.BILLING_CONFIG)) {
            add(AppActorStoreCapability.Storefront)
        }
    }
}

internal fun GooglePlayBillingClientBridge.supportsFeature(feature: String): Boolean {
    return billingClient.isFeatureSupported(feature).responseCode == BillingResponseCode.OK
}

internal suspend fun GooglePlayBillingClientBridge.awaitConnected(
    scheduleReconnectOnFailure: Boolean,
) {
    // Its scope is cancelled, so an attempt launched now would never complete.
    if (isShutDown) throw shutDownError()
    if (isSetUp) {
        refreshConnectedState()
        return
    }

    val connectionAttempt = connectionMutex.withLock {
        if (isShutDown) throw shutDownError()
        if (isSetUp) {
            null
        } else {
            activeConnectionAttempt?.takeIf { !it.isCancelled } ?: CompletableDeferred<Unit>().also { deferred ->
                activeConnectionAttempt = deferred
                bridgeScope.launch {
                    runCatching { establishConnection() }
                        .onSuccess {
                            deferred.complete(Unit)
                        }
                        .onFailure { throwable ->
                            deferred.completeExceptionally(throwable)
                            if (scheduleReconnectOnFailure && !isBillingUnavailable()) {
                                scheduleReconnect()
                            }
                        }
                    connectionMutex.withLock {
                        if (activeConnectionAttempt === deferred) {
                            activeConnectionAttempt = null
                        }
                    }
                }.invokeOnCompletion { cause ->
                    // A shutdown can cancel the scope before this launch even starts.
                    if (cause != null) deferred.completeExceptionally(shutDownError())
                }
            }
        }
    }

    connectionAttempt?.await()
}

internal suspend fun GooglePlayBillingClientBridge.establishConnection() {
    // A timeout must not surface as a CancellationException: the caller was not cancelled.
    withTimeoutOrNull(BILLING_CONNECT_TIMEOUT_MS) {
        suspendCancellableCoroutine<Unit> { continuation ->
            billingClient.startConnection(
                object : com.android.billingclient.api.BillingClientStateListener {
                    override fun onBillingSetupFinished(billingResult: BillingResult) {
                        lastSetupResult = billingResult
                        isSetUp = billingResult.responseCode == BillingResponseCode.OK
                        if (!continuation.isActive) {
                            // Late (after the timeout), or forwarded from the library's own
                            // reconnect: nobody else refreshes the capabilities for it.
                            if (isSetUp) bridgeScope.launch { runCatching { refreshConnectedState() } }
                            return
                        }
                        if (isSetUp) {
                            continuation.resume(Unit)
                        } else {
                            continuation.resumeWith(
                                Result.failure(
                                    billingResult.toBillingError("Billing setup failed.")
                                )
                            )
                        }
                    }

                    override fun onBillingServiceDisconnected() {
                        markDisconnected()
                        if (continuation.isActive) {
                            continuation.resumeWith(
                                Result.failure(
                                    AppActorError.Network("Billing service disconnected.")
                                )
                            )
                        } else {
                            scheduleReconnect()
                        }
                    }
                }
            )
        }
    } ?: throw AppActorError.Network("Billing setup timed out.")

    refreshConnectedState()
}

internal fun GooglePlayBillingClientBridge.warmConnectionInBackground() {
    if (isSetUp) return
    bridgeScope.launch {
        runCatching {
            awaitConnected(scheduleReconnectOnFailure = true)
        }
    }
}

internal fun GooglePlayBillingClientBridge.scheduleReconnect() {
    synchronized(reconnectLock) {
        if (reconnectJob?.isActive == true || isSetUp) {
            return
        }
        reconnectJob = bridgeScope.launch {
            var currentDelayMs = reconnectDelayMs
            try {
                while (isActive && !isSetUp) {
                    delay(currentDelayMs)
                    val connected = runCatching {
                        awaitConnected(scheduleReconnectOnFailure = false)
                    }.isSuccess
                    // Where Play billing is unavailable, retrying won't change that; the next
                    // connect() tries again.
                    if (connected || isBillingUnavailable()) {
                        reconnectDelayMs = RECONNECT_DELAY_START_MS
                        return@launch
                    }
                    currentDelayMs = min(currentDelayMs * 2, RECONNECT_DELAY_MAX_MS)
                    reconnectDelayMs = currentDelayMs
                }
            } finally {
                synchronized(reconnectLock) {
                    reconnectJob = null
                }
            }
        }
    }
}

internal fun GooglePlayBillingClientBridge.markDisconnected() {
    isSetUp = false
    capabilities = emptySet()
    storefront = null
}

internal fun GooglePlayBillingClientBridge.shutDownError(): AppActorError = AppActorError.Unknown("Billing bridge was shut down.")

internal fun GooglePlayBillingClientBridge.isBillingUnavailable(): Boolean =
    lastSetupResult?.responseCode == BillingResponseCode.BILLING_UNAVAILABLE

internal suspend fun GooglePlayBillingClientBridge.refreshConnectedState() {
    capabilities = resolveCapabilities()
    storefront = if (supportsFeature(BillingClient.FeatureType.BILLING_CONFIG)) {
        runCatching {
            withTimeout(STOREFRONT_QUERY_TIMEOUT_MS) {
                queryStorefront()
            }
        }.getOrNull()
    } else {
        null
    }
    reconnectDelayMs = RECONNECT_DELAY_START_MS
    drainQueuedRequestsInBackground()
}

internal suspend fun <T> GooglePlayBillingClientBridge.executeWhenReady(
    operation: suspend BillingClient.() -> T,
): T {
    if (isShutDown) throw shutDownError()
    val queuedRequest = requestQueueMutex.withLock {
        if (isShutDown) throw shutDownError()
        if (billingClient.isReady && pendingRequests.isEmpty() && requestDrainJob?.isActive != true) {
            null
        } else {
            DeferredBillingRequest(operation).also { pendingRequests.addLast(it) }
        }
    }

    if (queuedRequest == null) {
        if (isShutDown) throw shutDownError()
        return billingClient.operation()
    }

    drainQueuedRequestsInBackground()
    return queuedRequest.await()
}

internal fun GooglePlayBillingClientBridge.drainQueuedRequestsInBackground() {
    if (isShutDown) return
    synchronized(requestDrainLock) {
        if (isShutDown || requestDrainJob?.isActive == true) {
            return
        }
        requestDrainJob = bridgeScope.launch {
            var inFlightRequest: QueuedBillingRequest? = null
            try {
                while (isActive && !isShutDown) {
                    val request = requestQueueMutex.withLock {
                        if (isShutDown || pendingRequests.isEmpty()) null else pendingRequests.removeFirst()
                    } ?: return@launch
                    inFlightRequest = request

                    if (!billingClient.isReady) {
                        val connected = runCatching {
                            awaitConnected(scheduleReconnectOnFailure = true)
                        }.isSuccess
                        if (isShutDown) {
                            inFlightRequest = null
                            request.cancel(shutDownError())
                            return@launch
                        }
                        if (!connected || !billingClient.isReady) {
                            // BILLING_UNAVAILABLE has no reconnect scheduled. Complete all
                            // waiters instead of leaving the head of the queue suspended.
                            val unavailable = lastSetupResult?.takeIf {
                                it.responseCode == BillingResponseCode.BILLING_UNAVAILABLE
                            }
                            if (unavailable != null) {
                                val error = unavailable.toBillingError("Billing unavailable.")
                                inFlightRequest = null
                                request.cancel(error)
                                val pending = requestQueueMutex.withLock {
                                    pendingRequests.toList().also { pendingRequests.clear() }
                                }
                                pending.forEach { it.cancel(error) }
                                return@launch
                            }
                            var cancelledForShutdown = false
                            requestQueueMutex.withLock {
                                if (isShutDown) {
                                    cancelledForShutdown = true
                                } else {
                                    pendingRequests.addFirst(request)
                                }
                            }
                            inFlightRequest = null
                            if (cancelledForShutdown) {
                                request.cancel(shutDownError())
                            }
                            return@launch
                        }
                    }

                    if (isShutDown) {
                        inFlightRequest = null
                        request.cancel(shutDownError())
                        return@launch
                    }
                    inFlightRequest = null
                    request.execute(billingClient)
                }
            } finally {
                inFlightRequest?.let { dangling ->
                    if (isShutDown) {
                        dangling.cancel(shutDownError())
                    } else {
                        runCatching {
                            runBlocking {
                                requestQueueMutex.withLock {
                                    if (isShutDown) {
                                        dangling.cancel(shutDownError())
                                    } else {
                                        pendingRequests.addFirst(dangling)
                                    }
                                }
                            }
                        }.onFailure {
                            dangling.cancel(shutDownError())
                        }
                    }
                }
                synchronized(requestDrainLock) {
                    requestDrainJob = null
                }
                if (!isShutDown) {
                    bridgeScope.launch {
                        val hasPending = requestQueueMutex.withLock { !isShutDown && pendingRequests.isNotEmpty() }
                        if (hasPending && (billingClient.isReady || isBillingUnavailable())) {
                            drainQueuedRequestsInBackground()
                        }
                    }
                }
            }
        }
    }
}

internal fun GooglePlayBillingClientBridge.failPendingRequests(error: Throwable) {
    val pending = runCatching {
        runBlocking {
            requestQueueMutex.withLock {
                pendingRequests.toList().also { pendingRequests.clear() }
            }
        }
    }.getOrDefault(emptyList())
    pending.forEach { it.cancel(error) }
}

internal interface QueuedBillingRequest {
    suspend fun execute(client: BillingClient)
    fun cancel(error: Throwable)
}

internal class DeferredBillingRequest<T>(
    private val operation: suspend BillingClient.() -> T,
) : QueuedBillingRequest {
    private val result = CompletableDeferred<T>()

    override suspend fun execute(client: BillingClient) {
        runCatching { client.operation() }
            .onSuccess { result.complete(it) }
            .onFailure { result.completeExceptionally(it) }
    }

    override fun cancel(error: Throwable) {
        result.completeExceptionally(error)
    }

    suspend fun await(): T = result.await()
}

internal fun createBillingClient(
    applicationContext: Context,
    purchasesUpdatedListener: PurchasesUpdatedListener,
): BillingClient {
    return BillingClient.newBuilder(applicationContext)
        .setListener(purchasesUpdatedListener)
        .enableAutoServiceReconnection()
        .enablePendingPurchases(
            PendingPurchasesParams.newBuilder()
                .enableOneTimeProducts()
                .enablePrepaidPlans()
                .build()
        )
        .build()
}

internal fun logProductDetailsQueryResult(
    products: List<AppActorBillingQueryProduct>,
    billingResult: BillingResult,
) {
    val requestedTypes = products.mapTo(linkedSetOf()) { it.productType.toBillingProductType() }
    val requestedProductIds = products.map { it.productId }.distinct()
    AppActorLogger.info(
        "[Billing] queryProductDetails types=${requestedTypes.joinToString(",")} " +
            "productIds=${requestedProductIds.joinToString(",")} " +
            "responseCode=${billingResult.responseCode} " +
            "debugMessage=${billingResult.debugMessage.ifBlank { "<empty>" }}"
    )
}

internal fun ProductDetails.toPayload(
    requestedType: AppActorProductType?,
): AppActorBillingProductDetailsPayload {
    val oneTimePricing = oneTimePurchaseOfferDetails?.let { offer ->
        AppActorStorePricing(
            formattedPrice = offer.formattedPrice,
            priceAmountMicros = offer.priceAmountMicros,
            currencyCode = offer.priceCurrencyCode,
        )
    }
    val subscriptionOffers = subscriptionOfferDetails.orEmpty().map { offer ->
        AppActorBillingSubscriptionOfferPayload(
            basePlanId = offer.basePlanId,
            offerId = offer.offerId,
            offerToken = offer.offerToken,
            offerTags = offer.offerTags,
            pricingPhases = offer.pricingPhases.pricingPhaseList.map { phase ->
                AppActorPricingPhase(
                    billingPeriod = phase.billingPeriod,
                    formattedPrice = phase.formattedPrice,
                    priceAmountMicros = phase.priceAmountMicros,
                    currencyCode = phase.priceCurrencyCode,
                    billingCycleCount = phase.billingCycleCount.takeIf { it > 0 },
                    recurrenceMode = AppActorRecurrenceMode.fromPlayValue(phase.recurrenceMode),
                )
            },
        )
    }
    return AppActorBillingProductDetailsPayload(
        productId = productId,
        productType = requestedType ?: when (productType) {
            BillingClient.ProductType.SUBS -> AppActorProductType.Subscription
            BillingClient.ProductType.INAPP -> AppActorProductType.Unknown
            else -> AppActorProductType.Unknown
        },
        title = title,
        displayName = name,
        description = description,
        oneTimeOffer = oneTimePricing,
        subscriptionOffers = subscriptionOffers,
        nativeProductDetails = this,
    )
}

internal fun Purchase.toPayload(productType: AppActorProductType): AppActorBillingPurchasePayload {
    val state = when (purchaseState) {
        Purchase.PurchaseState.PURCHASED -> AppActorStorePurchaseState.Purchased
        Purchase.PurchaseState.PENDING -> AppActorStorePurchaseState.Pending
        else -> AppActorStorePurchaseState.Unknown
    }
    return AppActorBillingPurchasePayload(
        products = products,
        productType = productType,
        purchaseToken = purchaseToken,
        orderId = orderId,
        purchaseTimeMillis = purchaseTime,
        purchaseState = state,
        isAcknowledged = isAcknowledged,
        isAutoRenewing = isAutoRenewing,
        obfuscatedAccountId = accountIdentifiers?.obfuscatedAccountId,
        rawPurchaseData = originalJson,
        purchaseSignature = signature,
        quantity = quantity.coerceAtLeast(1),
    )
}

internal fun BillingResult.toLaunchResult(
    productType: AppActorProductType,
    purchases: List<Purchase> = emptyList(),
    expectedProductId: String? = null,
): AppActorBillingLaunchResult {
    // A pending top-up or change of a prepaid plan comes back as the old subscription's Purchase
    // carrying a PendingPurchaseUpdate. What this flow bought is that update, under its own token,
    // and it stays pending until paid; the old purchase is unchanged.
    val pendingUpdates = purchases.mapNotNull { purchase ->
        purchase.pendingPurchaseUpdate?.let { update -> purchase.toPendingUpdatePayload(update, productType) }
    }
    val paid = purchases.filter { it.purchaseState == Purchase.PurchaseState.PURCHASED && it.pendingPurchaseUpdate == null }
    val pending = purchases.filter { it.purchaseState == Purchase.PurchaseState.PENDING }
    return when {
        responseCode == BillingResponseCode.OK && pendingUpdates.isNotEmpty() ->
            AppActorBillingLaunchResult.Pending(pendingUpdates)
        responseCode == BillingResponseCode.OK && paid.isNotEmpty() &&
            (expectedProductId == null || pending.none { expectedProductId in it.products } ||
                paid.any { expectedProductId in it.products }) ->
            AppActorBillingLaunchResult.Purchased(paid.map { it.toPayload(productType) })
        responseCode == BillingResponseCode.OK && pending.isNotEmpty() ->
            AppActorBillingLaunchResult.Pending(pending.map { it.toPayload(productType) })
        responseCode == BillingResponseCode.USER_CANCELED -> AppActorBillingLaunchResult.Cancelled
        else -> AppActorBillingLaunchResult.Failed(
            error = toBillingError("Billing flow failed.")
        )
    }
}

internal fun Purchase.toPendingUpdatePayload(
    update: Purchase.PendingPurchaseUpdate,
    productType: AppActorProductType,
): AppActorBillingPurchasePayload? {
    val token = update.purchaseToken?.takeIf { it.isNotBlank() } ?: return null
    return toPayload(productType).copy(
        products = update.products.orEmpty(),
        purchaseToken = token,
        orderId = null,
        purchaseState = AppActorStorePurchaseState.Pending,
        isAcknowledged = false,
    )
}

internal fun BillingResult.toBillingError(defaultMessage: String): AppActorError {
    val message = debugMessage.takeIf { it.isNotBlank() } ?: defaultMessage
    return when (responseCode) {
        BillingResponseCode.USER_CANCELED -> AppActorError.Unknown(message)
        BillingResponseCode.SERVICE_DISCONNECTED,
        BillingResponseCode.SERVICE_UNAVAILABLE,
        BillingResponseCode.NETWORK_ERROR,
        BillingResponseCode.ERROR -> AppActorError.Network(message)

        BillingResponseCode.ITEM_UNAVAILABLE -> AppActorError.InvalidOffer(message)
        BillingResponseCode.ITEM_ALREADY_OWNED -> AppActorError.PurchaseIneligible(message)
        BillingResponseCode.BILLING_UNAVAILABLE,
        BillingResponseCode.FEATURE_NOT_SUPPORTED,
        BillingResponseCode.DEVELOPER_ERROR -> AppActorError.InvalidConfiguration(message)

        else -> AppActorError.Unknown(message)
    }
}

internal fun AppActorProductType.toBillingProductType(): String {
    return when (this) {
        AppActorProductType.Subscription -> BillingClient.ProductType.SUBS
        else -> BillingClient.ProductType.INAPP
    }
}

internal fun billingQueryBatches(products: List<AppActorBillingQueryProduct>): List<List<AppActorBillingQueryProduct>> =
    products.groupBy { it.productType.toBillingProductType() }.values.flatMap { group ->
        group.distinctBy { it.productId }.chunked(20)
    }
