package com.appactor.android.pipeline

import com.appactor.android.pipeline.AppActorPaymentProcessor.Companion.SOURCE_INTENT_PURCHASE
import com.appactor.android.pipeline.AppActorPaymentProcessor.Companion.SOURCE_INTENT_QUEUE
import com.appactor.android.pipeline.AppActorPaymentProcessor.PurchaseUpdateContext
import com.appactor.android.internal.runtime.throwIfCancellation
import com.appactor.android.backend.dto.AppActorGoogleReceiptResponseDTO
import com.appactor.android.billing.AppActorStorePurchase
import com.appactor.android.billing.AppActorStorePurchaseState
import com.appactor.android.models.AppActorConfiguration
import com.appactor.android.models.AppActorCustomerInfo
import com.appactor.android.models.AppActorEnvironment
import com.appactor.android.models.AppActorProductType
import com.appactor.android.models.AppActorPurchaseInfo
import com.appactor.android.models.AppActorReceiptPipelineEvent
import com.appactor.android.models.AppActorStore
import com.appactor.android.storage.AppActorReceiptQueueItem
import com.appactor.android.storage.AppActorReceiptQueuePhase
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import com.appactor.android.models.appActorPublicReceiptId
import java.time.Instant

internal suspend fun AppActorPaymentProcessor.enqueueAndProcess(
    purchase: AppActorStorePurchase,
    productEntitlements: Map<String, List<String>>,
    appUserIdOverride: String? = null,
    offeringId: String? = null,
    packageId: String? = null,
    sourceIntent: String = SOURCE_INTENT_PURCHASE,
    clientPurchaseContext: AppActorClientPurchaseContext? = null,
): ProcessingOutcome {
    if (purchase.purchaseState != AppActorStorePurchaseState.Purchased) return ProcessingOutcome.Queued
    val normalizedPurchase = normalizePurchaseForPosting(purchase)
    val rawItem = makeQueueItem(
        normalizedPurchase,
        appUserIdOverride,
        offeringId,
        packageId,
        sourceIntent,
        clientPurchaseContext,
    )
    val item = queueItemForIncomingPurchase(rawItem)
    val existing = queueStore.get(item.key)
    if (existing?.phase == AppActorReceiptQueuePhase.DeadLettered) {
        val revived = receiptQueueDrainer.reviveRecoverableDeadLetter(
            existing = existing,
            incoming = item,
            productEntitlements = productEntitlements,
        )
        if (revived != null) {
            queueStore.update(revived)
            onPipelineEvent(
                AppActorReceiptPipelineEvent.RetryScheduled(
                    key = appActorPublicReceiptId(revived.key),
                    productId = revived.productId,
                    retryCount = revived.retryCount,
                    nextRetryAtMillis = revived.nextRetryAtMillis,
                    errorCode = "revived_unknown_product_type",
                    appUserId = revived.appUserId,
                    orderId = revived.orderId,
                )
            )
            return receiptQueueDrainer.processClaimedItem(
                revived.copy(
                    phase = AppActorReceiptQueuePhase.Posting,
                    claimedAtMillis = dateProviderMillis(),
                ),
                productEntitlements,
            )
        }
        onPipelineEvent(
            AppActorReceiptPipelineEvent.DeadLettered(
                key = appActorPublicReceiptId(existing.key),
                productId = existing.productId,
                retryCount = existing.retryCount,
                lastError = existing.lastError,
                appUserId = existing.appUserId,
                orderId = existing.orderId,
            )
        )
        return ProcessingOutcome.PermanentFailure(
            code = "dead_lettered",
            message = existing.lastError,
        )
    }
    queueStore.upsert(item)
    val mergedItem = queueStore.get(item.key) ?: item
    return receiptQueueDrainer.processClaimedItem(mergedItem, productEntitlements)
}

internal suspend fun AppActorPaymentProcessor.finalizePostedPurchase(item: AppActorReceiptQueueItem): Boolean {
    if (item.purchaseState != "PURCHASED") return false
    if (item.finishedOnDevice) return true
    return runCatching {
        if (item.shouldConsume) {
            storeAdapter.consumePurchase(item.purchaseToken)
        } else if (item.shouldAcknowledge && !item.isAcknowledged) {
            storeAdapter.acknowledgePurchase(item.purchaseToken)
        }
        true
    }.getOrElse {
        currentCoroutineContext().ensureActive()
        false
    }
}

/**
 * Resolves the pending entry of [purchaseToken], a purchase made under [receiptAppUserId],
 * telling the host when [emitCallback]. Returns the current user's customer info when it had
 * to fetch it, for the caller to publish.
 */
internal suspend fun AppActorPaymentProcessor.resolveDeferredPurchaseCallbackIfNeeded(
    purchaseToken: String,
    receiptAppUserId: String,
    customerInfo: AppActorCustomerInfo,
    emitCallback: Boolean,
): AppActorCustomerInfo? {
    // Made under the anonymous id a logIn folded into the current user, so [customerInfo] is
    // the anonymous id's, or empty. Fetch the current user's info fresh so it holds the
    // purchase, and return it whether or not the purchase was deferred. Nothing is
    // returned or fired when the fetch fails or the user changed meanwhile; a pending entry
    // then stays, for the app's next syncPurchases() or restore.
    val fold = identityStore.foldedAppUser?.takeIf {
        emitCallback && it.anonymousId == receiptAppUserId && it.into == identityStore.currentAppUserId
    }
    val refreshed = fold?.let {
        val info = try {
            customerManager.getCustomerInfo(it.into, forceRefresh = true)
        } catch (throwable: Throwable) {
            throwIfCancellation(throwable)
            return null
        }
        if (identityStore.currentAppUserId != it.into) return null
        info
    }
    val resolvedProductId = pendingPurchaseRegistry.resolveDeferredEntry(purchaseToken)
    if (resolvedProductId != null && emitCallback) {
        onDeferredPurchaseResolved?.invoke(resolvedProductId, refreshed ?: customerInfo)
    }
    return refreshed
}

internal fun AppActorPaymentProcessor.resolvePurchaseUpdateContext(purchase: AppActorStorePurchase): PurchaseUpdateContext {
    val pendingContext = consumePendingPurchaseUpdateContext(purchase)
    if (pendingContext != null) {
        return pendingContext
    }

    val foregroundContext = pendingPurchaseRegistry.consumeRecentForegroundPurchaseContext(purchase.productId)
    if (foregroundContext != null) {
        return PurchaseUpdateContext(
            sourceIntent = SOURCE_INTENT_PURCHASE,
            clientPurchaseContext = foregroundContext.withDeliverySource(
                AppActorClientDeliverySource.TransactionUpdates,
                observedAtMillis = dateProviderMillis(),
            ),
            appUserId = foregroundContext.appUserId,
        )
    }

    return PurchaseUpdateContext(
        sourceIntent = SOURCE_INTENT_QUEUE,
        clientPurchaseContext = AppActorClientPurchaseContext.transactionUpdates(dateProviderMillis()),
    )
}

internal fun AppActorPaymentProcessor.consumePendingPurchaseUpdateContext(purchase: AppActorStorePurchase): PurchaseUpdateContext? {
    val (entry, now) = pendingPurchaseRegistry.takePendingEntryIfValid(purchase.purchaseToken)
        ?: return null
    return PurchaseUpdateContext(
        sourceIntent = SOURCE_INTENT_PURCHASE,
        clientPurchaseContext = AppActorClientPurchaseContext.fromPendingEntry(entry, observedAtMillis = now),
        appUserId = entry.appUserId,
    )
}

internal suspend fun AppActorPaymentProcessor.ensureProductEntitlements(
    refreshIfMissing: Boolean = true,
): Map<String, List<String>> {
    val existing = offeringsManager.currentProductEntitlements()
    if (existing.isNotEmpty() || !refreshIfMissing) {
        return existing
    }

    runCatching { offeringsManager.getOfferings(forceRefresh = false) }
    return offeringsManager.currentProductEntitlements()
}

internal suspend fun AppActorPaymentProcessor.normalizePurchaseForPosting(
    purchase: AppActorStorePurchase,
): AppActorStorePurchase {
    if (purchase.productType != AppActorProductType.Unknown) {
        return purchase
    }
    return resolveUnknownOneTimePurchase(
        purchase = purchase,
        productEntitlements = ensureProductEntitlements(),
    ) ?: purchase
}

internal suspend fun AppActorPaymentProcessor.normalizeQueueItemForPosting(
    queuedItem: AppActorReceiptQueueItem,
    productEntitlements: Map<String, List<String>>,
): AppActorReceiptQueueItem {
    val item = queuedItem.withCreditableAppUserId()
    if (item.productType != AppActorProductType.Unknown.wireValue) {
        return item
    }
    val resolvedPurchase = resolveUnknownOneTimePurchase(
        purchase = item.toStorePurchase(),
        productEntitlements = productEntitlements,
    ) ?: return item

    return item.copy(
        productType = resolvedPurchase.productType.wireValue,
        basePlanId = resolvedPurchase.basePlanId,
        offerId = resolvedPurchase.offerId,
        priceAmountMicros = resolvedPurchase.priceAmountMicros ?: item.priceAmountMicros,
        currencyCode = resolvedPurchase.currencyCode ?: item.currencyCode,
        obfuscatedAccountId = resolvedPurchase.obfuscatedAccountId ?: item.obfuscatedAccountId,
        isAcknowledged = resolvedPurchase.isAcknowledged,
    )
}

internal suspend fun AppActorPaymentProcessor.resolveUnknownOneTimePurchase(
    purchase: AppActorStorePurchase,
    productEntitlements: Map<String, List<String>>,
): AppActorStorePurchase? {
    val resolvedType = resolveKnownOneTimeProductType(
        productId = purchase.productId,
        productEntitlements = productEntitlements,
    ) ?: return null

    return purchase.copy(productType = resolvedType)
}

internal fun AppActorPaymentProcessor.resolveKnownOneTimeProductType(
    productId: String,
    productEntitlements: Map<String, List<String>>,
): AppActorProductType? {
    offeringsManager.currentOneTimeProductType(productId)
        ?.let { return it }

    offlineProductCatalogStore.load()
        ?.oneTimeProductType(productId)
        ?.let { return it }

    val keyMatches = productEntitlements.keys
        .asSequence()
        .filter { key -> key == "android:$productId" }
        .mapNotNull { _ ->
            AppActorProductType.NonConsumable
        }
        .distinct()
        .toList()

    return if (keyMatches.size == 1) {
        keyMatches.single()
    } else {
        null
    }
}

internal fun AppActorPaymentProcessor.makeQueueItem(
    purchase: AppActorStorePurchase,
    appUserIdOverride: String? = null,
    offeringId: String? = null,
    packageId: String? = null,
    sourceIntent: String = SOURCE_INTENT_PURCHASE,
    clientPurchaseContext: AppActorClientPurchaseContext? = null,
): AppActorReceiptQueueItem {
    val appUserId = appUserIdOverride?.takeIf { it.isNotBlank() }
        ?: identityStore.currentAppUserId
        ?: identityStore.ensureAppUserId()
    val now = dateProviderMillis()
    return AppActorReceiptQueueItem(
        key = AppActorReceiptQueueItem.makeKey(
            purchaseToken = purchase.purchaseToken,
            productId = purchase.productId,
            basePlanId = purchase.basePlanId,
            orderId = purchase.orderId,
            purchaseTime = purchase.purchaseTimeMillis.toString(),
        ),
        appUserId = appUserId,
        packageName = packageName,
        environment = AppActorReceiptRequestBuilder.environmentWireValue(configuration.environment),
        productId = purchase.productId,
        productType = purchase.productType.wireValue,
        purchaseToken = purchase.purchaseToken,
        purchaseTime = purchase.purchaseTimeMillis.toString(),
        purchaseState = when (purchase.purchaseState) {
            com.appactor.android.billing.AppActorStorePurchaseState.Purchased -> "PURCHASED"
            com.appactor.android.billing.AppActorStorePurchaseState.Pending -> "PENDING"
            com.appactor.android.billing.AppActorStorePurchaseState.Unknown -> "UNKNOWN"
        },
        orderId = purchase.orderId,
        basePlanId = purchase.basePlanId,
        offerId = purchase.offerId,
        priceAmountMicros = purchase.priceAmountMicros,
        currencyCode = purchase.currencyCode,
        isAutoRenewing = purchase.isAutoRenewing,
        obfuscatedAccountId = purchase.obfuscatedAccountId,
        sourceIntent = sourceIntent,
        idempotencyKey = googleReceiptIdempotencyKey(purchase.productId, purchase.basePlanId, purchase.purchaseToken),
        rawPurchaseData = purchase.rawPurchaseData,
        purchaseSignature = purchase.purchaseSignature,
        countryCode = storeAdapter.currentStorefront()?.countryCode,
        clientPurchaseAttemptStartedAt = clientPurchaseContext?.clientPurchaseAttemptStartedAt,
        clientObservedAt = clientPurchaseContext?.clientObservedAt,
        clientDeliverySource = clientPurchaseContext?.clientDeliverySource?.wireValue,
        clientPurchaseAttemptId = clientPurchaseContext?.clientPurchaseAttemptId,
        sdkOriginated = clientPurchaseContext?.sdkOriginated,
        sdkVersion = clientPurchaseContext?.sdkVersion,
        isAcknowledged = purchase.isAcknowledged,
        createdAtMillis = now,
        lastUpdatedAtMillis = now,
        phase = AppActorReceiptQueuePhase.NeedsPost,
        lastError = null,
        offeringId = offeringId,
        packageId = packageId,
        integrationInstallId = integrationInstallIdProvider(),
        screenContext = clientPurchaseContext?.screenContext,
    )
}

internal fun AppActorPaymentProcessor.isPurchasePosted(item: AppActorReceiptQueueItem): Boolean {
    if (postedLedgerStore.isPosted(postedLedgerKey(item))) return true
    if (!isLegacyKeyedQueueItem(item)) return false
    return postedLedgerStore.isPosted(postedLedgerKey(item, legacyQueueKey(item)))
}

internal fun AppActorPaymentProcessor.markPurchasePosted(item: AppActorReceiptQueueItem) {
    val primaryKey = postedLedgerKey(item)
    val legacyKey = postedLedgerKey(item, legacyQueueKey(item))
    postedLedgerStore.markPosted(primaryKey)
    if (legacyKey != primaryKey) {
        postedLedgerStore.markPosted(legacyKey)
    }
    val queueKey = postedLedgerKey(item, item.key)
    if (queueKey != primaryKey && queueKey != legacyKey) {
        postedLedgerStore.markPosted(queueKey)
    }
}

internal fun AppActorPaymentProcessor.queueItemForIncomingPurchase(item: AppActorReceiptQueueItem): AppActorReceiptQueueItem {
    if (queueStore.get(item.key) != null) return item
    // A subscription seen outside the purchase flow has no base plan, so its key misses the
    // purchase-flow item queued for the same purchase; join that item instead of adding one.
    if (item.basePlanId == null && item.productType == AppActorProductType.Subscription.wireValue) {
        val purchaseFlowItem = queueStore.snapshot().firstOrNull { queued ->
            queued.phase != AppActorReceiptQueuePhase.DeadLettered &&
                queued.clientDeliverySource == AppActorClientDeliverySource.PurchaseFlow.wireValue &&
                queued.basePlanId != null &&
                queued.purchaseToken == item.purchaseToken &&
                queued.productId == item.productId &&
                queuedEconomicRevision(queued) == queuedEconomicRevision(item)
        }
        if (purchaseFlowItem != null) {
            return item.copy(
                key = purchaseFlowItem.key,
                basePlanId = purchaseFlowItem.basePlanId,
                idempotencyKey = purchaseFlowItem.idempotencyKey,
            )
        }
    }
    val legacyKey = legacyQueueKey(item)
    if (legacyKey == item.key) return item
    val legacyItem = queueStore.get(legacyKey) ?: return item
    return if (representsSameQueuedEconomicEvent(legacyItem, item)) {
        item.copy(key = legacyItem.key)
    } else {
        item
    }
}

internal fun AppActorPaymentProcessor.representsSameQueuedEconomicEvent(
    existing: AppActorReceiptQueueItem,
    incoming: AppActorReceiptQueueItem,
): Boolean {
    if (existing.purchaseToken != incoming.purchaseToken) return false
    if (existing.productId != incoming.productId) return false
    if (existing.basePlanId != incoming.basePlanId) return false
    val existingRevision = queuedEconomicRevision(existing)
    val incomingRevision = queuedEconomicRevision(incoming)
    return if (existingRevision != null && incomingRevision != null) {
        existingRevision == incomingRevision
    } else {
        true
    }
}

internal fun AppActorPaymentProcessor.queuedEconomicRevision(item: AppActorReceiptQueueItem): String? {
    return item.orderId
        ?.takeIf { it.isNotBlank() }
        ?.let { "orderId=$it" }
        ?: item.purchaseTime
            .takeIf { it.isNotBlank() }
            ?.let { "purchaseTime=$it" }
}

internal fun AppActorPaymentProcessor.legacyQueueKey(item: AppActorReceiptQueueItem): String {
    return AppActorReceiptQueueItem.makeKey(
        purchaseToken = item.purchaseToken,
        productId = item.productId,
        basePlanId = item.basePlanId,
    )
}

internal fun AppActorPaymentProcessor.isLegacyKeyedQueueItem(item: AppActorReceiptQueueItem): Boolean {
    return item.key == legacyQueueKey(item)
}

internal fun AppActorPaymentProcessor.postedLedgerKey(item: AppActorReceiptQueueItem, key: String = item.keyFromFields()): String =
    "${item.appUserId}:$key"

internal sealed interface ProcessingOutcome {
    data class Success(val customerInfo: AppActorCustomerInfo) : ProcessingOutcome
    data object Queued : ProcessingOutcome
    data class PermanentFailure(
        val code: String?,
        val message: String?,
    ) : ProcessingOutcome

    data class AlreadyPosted(
        val customerInfo: AppActorCustomerInfo,
    ) : ProcessingOutcome
}

/** The customer info of a purchase the backend has recorded, or null while it is not. */
internal val ProcessingOutcome.finishedCustomerInfo: AppActorCustomerInfo?
    get() = when (this) {
        is ProcessingOutcome.Success -> customerInfo
        is ProcessingOutcome.AlreadyPosted -> customerInfo
        is ProcessingOutcome.Queued,
        is ProcessingOutcome.PermanentFailure -> null
    }

internal fun AppActorGoogleReceiptResponseDTO.toPipelineStatus(): AppActorPaymentProcessor.ReceiptPipelineStatus {
    return when (status) {
        "ok" -> AppActorPaymentProcessor.ReceiptPipelineStatus.Success(
            requestId = requestId,
            acknowledgePurchase = acknowledgePurchase ?: false,
            consumePurchase = consumePurchase ?: false,
        )

        "retryable_error" -> AppActorPaymentProcessor.ReceiptPipelineStatus.RetryableError(
            requestId = requestId,
            errorCode = error?.code,
            errorMessage = error?.message,
            retryAfterSeconds = retryAfterSeconds,
        )

        else -> AppActorPaymentProcessor.ReceiptPipelineStatus.PermanentError(
            requestId = requestId,
            errorCode = error?.code,
            errorMessage = error?.message,
            acknowledgePurchase = acknowledgePurchase ?: false,
            consumePurchase = consumePurchase ?: false,
        )
    }
}

internal fun AppActorStorePurchase.toPurchaseInfo(
    configuration: AppActorConfiguration,
): AppActorPurchaseInfo {
    return AppActorPurchaseInfo(
        store = AppActorStore.PlayStore,
        productId = productId,
        transactionId = orderId?.takeIf { it.isNotBlank() },
        originalTransactionId = purchaseToken,
        purchaseDate = purchaseInstant(),
        isSandbox = configuration.environment == AppActorEnvironment.Sandbox,
        quantity = quantity,
    )
}

internal fun AppActorReceiptQueueItem.toStorePurchase(): AppActorStorePurchase {
    return AppActorStorePurchase(
        productId = productId,
        productType = AppActorProductType.fromWireValue(productType),
        purchaseToken = purchaseToken,
        orderId = orderId,
        purchaseTimeMillis = purchaseTime.toLongOrNull() ?: 0L,
        purchaseState = when (purchaseState) {
            "PURCHASED" -> com.appactor.android.billing.AppActorStorePurchaseState.Purchased
            "PENDING" -> com.appactor.android.billing.AppActorStorePurchaseState.Pending
            else -> com.appactor.android.billing.AppActorStorePurchaseState.Unknown
        },
        basePlanId = basePlanId,
        offerId = offerId,
        priceAmountMicros = priceAmountMicros,
        currencyCode = currencyCode,
        isAcknowledged = isAcknowledged,
        isAutoRenewing = isAutoRenewing,
        obfuscatedAccountId = obfuscatedAccountId,
        rawPurchaseData = rawPurchaseData,
        purchaseSignature = purchaseSignature,
    )
}

internal fun AppActorStorePurchase.purchaseInstant(): Instant = Instant.ofEpochMilli(purchaseTimeMillis)

internal fun googleReceiptIdempotencyKey(productId: String, basePlanId: String?, purchaseToken: String): String =
    "google:$productId:${basePlanId.orEmpty()}:$purchaseToken"

internal fun AppActorReceiptQueueItem.keyFromFields(): String = AppActorReceiptQueueItem.makeKey(
    purchaseToken = purchaseToken,
    productId = productId,
    basePlanId = basePlanId,
    orderId = orderId,
    purchaseTime = purchaseTime,
)

// Clears guessed subscription plan fields so revived out-of-flow items resolve their plan server-side.
internal fun AppActorReceiptQueueItem.withoutGuessedSubscriptionPlan(): AppActorReceiptQueueItem {
    if (productType != AppActorProductType.Subscription.wireValue || basePlanId == null) return this
    val planless = copy(basePlanId = null, offerId = null, priceAmountMicros = null, currencyCode = null)
    return planless.copy(
        key = planless.keyFromFields(),
        idempotencyKey = googleReceiptIdempotencyKey(productId, basePlanId = null, purchaseToken = purchaseToken),
    )
}
