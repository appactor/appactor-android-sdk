package com.appactor.android.pipeline

import com.appactor.android.backend.client.AppActorBackendClient
import com.appactor.android.backend.client.AppActorBackendException
import com.appactor.android.backend.dto.AppActorCustomerEnvelopeDTO
import com.appactor.android.billing.AppActorStoreAdapter
import com.appactor.android.managers.AppActorCustomerManager
import com.appactor.android.models.AppActorCustomerInfo
import com.appactor.android.models.AppActorProductType
import com.appactor.android.models.AppActorReceiptPipelineEvent
import com.appactor.android.models.appActorPublicReceiptId
import com.appactor.android.storage.AppActorIdentityStore
import com.appactor.android.storage.AppActorAtomicJsonReceiptQueueStore
import com.appactor.android.storage.AppActorReceiptQueueItem
import com.appactor.android.storage.AppActorReceiptQueuePhase
import com.appactor.android.storage.AppActorReceiptQueueStore
import com.appactor.android.storage.isCurrentUsersPurchase
import kotlinx.coroutines.CancellationException

/**
 * Owns the receipt-queue drain / retry / dead-letter engine for the payment
 * pipeline. This is the part of the processor that actually posts queued
 * receipts to the backend, decides whether a failed post should be retried or
 * permanently rejected (dead-lettered), and revives recoverable dead letters.
 *
 * CONCURRENCY (the #1 safety rule): the shared [pipelineMutex] is NOT owned by
 * this collaborator. It STAYS in the orchestrator. The methods here that assume
 * the pipeline lock is already held end in `AssumingLocked`; the orchestrator
 * acquires the mutex and then calls them (e.g.
 * `pipelineMutex.withLock { drainer.drainAllAssumingLocked(limit) }`). This class
 * never touches [pipelineMutex] and therefore can never re-enter it.
 *
 * Shared logic that other (orchestrator-resident) flows also need — entitlement
 * resolution, queue-item normalization, posted-ledger keying, retry-wake
 * rescheduling, deferred-callback resolution — stays in the orchestrator and is
 * supplied here as callbacks so there is exactly one implementation. The
 * rate-limit cooldown check ([activeRateLimitCooldown]) lives here because it is
 * read by the locked drain and [hasReadyWork]; the orchestrator's retry-wake
 * scheduler reuses it via a callback that delegates back to this class.
 */
internal class AppActorReceiptQueueDrainer(
    private val backendClient: AppActorBackendClient,
    private val storeAdapter: AppActorStoreAdapter,
    private val queueStore: AppActorReceiptQueueStore,
    private val customerManager: AppActorCustomerManager,
    private val identityStore: AppActorIdentityStore,
    private val offlineCustomerInfoBuilder: AppActorOfflineCustomerInfoBuilder,
    private val onPipelineEvent: (AppActorReceiptPipelineEvent) -> Unit,
    private val dateProviderMillis: () -> Long,
    private val ensureProductEntitlements: suspend () -> Map<String, List<String>>,
    private val normalizeQueueItemForPosting: suspend (
        item: AppActorReceiptQueueItem,
        productEntitlements: Map<String, List<String>>,
    ) -> AppActorReceiptQueueItem,
    private val isPurchasePosted: (AppActorReceiptQueueItem) -> Boolean,
    private val markPurchasePosted: (AppActorReceiptQueueItem) -> Unit,
    private val finalizePostedPurchase: suspend (AppActorReceiptQueueItem) -> Boolean,
    // Returns the current user's customer info when it fetched it.
    private val resolveDeferredPurchaseCallbackIfNeeded: suspend (
        purchaseToken: String,
        receiptAppUserId: String,
        customerInfo: AppActorCustomerInfo,
        emitCallback: Boolean,
    ) -> AppActorCustomerInfo?,
    private val scheduleNextRetryWake: () -> Unit,
    private val beforeReceipt: suspend (String) -> Unit = {},
) {

    suspend fun drainReadyQueueAssumingLocked(limit: Int = 20): AppActorCustomerInfo? =
        drainReadyBatchAssumingLocked(limit).customerInfo

    suspend fun drainAllAssumingLocked(
        limit: Int = 20,
    ): AppActorCustomerInfo? {
        var latestCustomer: AppActorCustomerInfo? = null
        while (true) {
            val batch = drainReadyBatchAssumingLocked(limit)
            batch.customerInfo?.let { latestCustomer = it }
            if (!batch.finishedAny || !hasReadyWork()) {
                break
            }
        }
        return latestCustomer
    }

    // A batch that finished only other users' purchases reports no customer info, yet more of
    // theirs may still be ready.
    private class DrainedBatch(val finishedAny: Boolean = false, val customerInfo: AppActorCustomerInfo? = null)

    private suspend fun drainReadyBatchAssumingLocked(limit: Int): DrainedBatch {
        val now = dateProviderMillis()
        activeRateLimitCooldown(now)
        val claimed = queueStore.claimReady(limit = limit, nowMillis = now)
        if (claimed.isEmpty()) return DrainedBatch()

        var catalog: Map<String, List<String>>? = null
        var finishedAny = false
        var latestCustomer: AppActorCustomerInfo? = null
        claimed.forEach { item ->
            if (item.phase != AppActorReceiptQueuePhase.NeedsFinish && catalog == null && activeRateLimitCooldown() == null) {
                catalog = ensureProductEntitlements()
            }
            val customerInfo = processClaimedItem(item, catalog ?: emptyMap()).finishedCustomerInfo ?: return@forEach
            finishedAny = true
            // The queue also holds purchases other users left behind (a logout or an account
            // switch); only the current user's customer info goes back to the caller.
            if (customerInfo.appUserId == identityStore.currentAppUserId) {
                latestCustomer = customerInfo
            }
            resolveDeferredPurchaseCallbackIfNeeded(
                item.purchaseToken,
                item.appUserId,
                customerInfo,
                identityStore.isCurrentUsersPurchase(item.appUserId),
            )?.let { latestCustomer = it }
        }
        return DrainedBatch(finishedAny, latestCustomer)
    }

    suspend fun reviveRecoverableDeadLetter(
        existing: AppActorReceiptQueueItem,
        incoming: AppActorReceiptQueueItem,
        productEntitlements: Map<String, List<String>>,
    ): AppActorReceiptQueueItem? {
        if (!existing.isRecoverableDeadLetter || existing.ownerAfterSighting(incoming) != incoming.appUserId) {
            return null
        }

        val now = dateProviderMillis()
        val adoptClientContext = shouldAdoptDeadLetterClientPurchaseContext(existing, incoming)
        val baseline = existing.copy(
            appUserId = incoming.appUserId,
            environment = incoming.environment,
            purchaseState = incoming.purchaseState,
            orderId = incoming.orderId ?: existing.orderId,
            obfuscatedAccountId = incoming.obfuscatedAccountId ?: existing.obfuscatedAccountId,
            rawPurchaseData = incoming.rawPurchaseData ?: existing.rawPurchaseData,
            purchaseSignature = incoming.purchaseSignature ?: existing.purchaseSignature,
            isAutoRenewing = incoming.isAutoRenewing ?: existing.isAutoRenewing,
            priceAmountMicros = incoming.priceAmountMicros ?: existing.priceAmountMicros,
            currencyCode = incoming.currencyCode ?: existing.currencyCode,
            offeringId = incoming.offeringId ?: existing.offeringId,
            packageId = incoming.packageId ?: existing.packageId,
            sourceIntent = mergeDeadLetterSourceIntent(existing, incoming),
            clientPurchaseAttemptStartedAt = if (adoptClientContext) {
                incoming.clientPurchaseAttemptStartedAt
            } else {
                existing.clientPurchaseAttemptStartedAt
            },
            clientObservedAt = if (adoptClientContext) incoming.clientObservedAt else existing.clientObservedAt,
            clientDeliverySource = if (adoptClientContext) incoming.clientDeliverySource else existing.clientDeliverySource,
            clientPurchaseAttemptId = if (adoptClientContext) incoming.clientPurchaseAttemptId else existing.clientPurchaseAttemptId,
            placement = existing.placement ?: incoming.placement,
            sdkOriginated = if (adoptClientContext) incoming.sdkOriginated else existing.sdkOriginated,
            sdkVersion = if (adoptClientContext) incoming.sdkVersion else existing.sdkVersion,
            isAcknowledged = existing.isAcknowledged || incoming.isAcknowledged,
            retryCount = 0,
            nextRetryAtMillis = 0L,
            claimedAtMillis = null,
            phase = AppActorReceiptQueuePhase.NeedsPost,
            lastUpdatedAtMillis = now,
            lastError = null,
        )

        val resolved = if (incoming.productType != AppActorProductType.Unknown.wireValue) {
            baseline.copy(
                productType = incoming.productType,
                basePlanId = incoming.basePlanId,
                offerId = incoming.offerId,
            )
        } else {
            normalizeQueueItemForPosting(baseline, productEntitlements)
        }

        return resolved.takeIf { it.productType != AppActorProductType.Unknown.wireValue }
    }

    private fun mergeDeadLetterSourceIntent(
        existing: AppActorReceiptQueueItem,
        incoming: AppActorReceiptQueueItem,
    ): String {
        val priority = mapOf(
            SOURCE_INTENT_QUEUE to 0,
            SOURCE_INTENT_SYNC to 1,
            SOURCE_INTENT_RESTORE to 2,
            SOURCE_INTENT_PURCHASE to 3,
        )
        val existingPriority = priority[existing.sourceIntent] ?: 0
        val incomingPriority = priority[incoming.sourceIntent] ?: 0
        return if (incomingPriority > existingPriority) incoming.sourceIntent else existing.sourceIntent
    }

    private fun shouldAdoptDeadLetterClientPurchaseContext(
        existing: AppActorReceiptQueueItem,
        incoming: AppActorReceiptQueueItem,
    ): Boolean {
        val incomingHasAttempt = incoming.hasPurchaseAttempt
        val incomingHasAnyContext = incoming.clientDeliverySource != null ||
            incoming.clientPurchaseAttemptStartedAt != null ||
            incoming.clientPurchaseAttemptId != null ||
            incoming.clientObservedAt != null
        if (!incomingHasAnyContext) return false

        val existingHasAnyContext = existing.clientDeliverySource != null ||
            existing.clientPurchaseAttemptStartedAt != null ||
            existing.clientPurchaseAttemptId != null ||
            existing.clientObservedAt != null
        if (!existingHasAnyContext) {
            return incomingHasAttempt || incoming.clientDeliverySource != AppActorClientDeliverySource.TransactionUpdates.wireValue
        }

        if (incomingHasAttempt && !existing.hasPurchaseAttempt) return true
        return incomingHasAttempt &&
            incoming.clientDeliverySource == AppActorClientDeliverySource.PurchaseFlow.wireValue &&
            existing.clientDeliverySource != AppActorClientDeliverySource.PurchaseFlow.wireValue
    }

    suspend fun processClaimedItem(
        item: AppActorReceiptQueueItem,
        productEntitlements: Map<String, List<String>>,
    ): ProcessingOutcome {
        if (item.purchaseState != "PURCHASED") {
            // Old clients could queue an unpaid purchase. Play will redeliver it once purchased.
            queueStore.remove(item.key)
            return ProcessingOutcome.Queued
        }
        if (item.phase == AppActorReceiptQueuePhase.NeedsFinish) {
            return finishAlreadyPostedItem(item, productEntitlements)
        }
        val cooldown = activeRateLimitCooldown()
        if (cooldown != null) {
            queueStore.update(item.copy(phase = AppActorReceiptQueuePhase.NeedsPost, claimedAtMillis = null,
                nextRetryAtMillis = maxOf(item.nextRetryAtMillis, cooldown)))
            return ProcessingOutcome.Queued
        }
        // Still Unknown here is a one-time purchase the catalog doesn't type; it is posted anyway
        // (see AppActorReceiptRequestBuilder).
        val normalizedItem = normalizeQueueItemForPosting(item, productEntitlements)
        if (normalizedItem != item) {
            queueStore.update(normalizedItem)
        }

        if (isRecordedByBackend(normalizedItem)) {
            return finishAlreadyPostedItem(normalizedItem, productEntitlements)
        }

        var accepted = false
        return try {
            beforeReceipt(normalizedItem.appUserId)
            val response = backendClient.postGoogleReceipt(
                AppActorReceiptRequestBuilder.buildGoogleReceiptRequest(normalizedItem)
            )
            val body = requireNotNull(response.body) { "Google receipt response body was null." }
            when (val result = body.toPipelineStatus()) {
                is AppActorPaymentProcessor.ReceiptPipelineStatus.Success -> {
                    val customerDTO = requireNotNull(body.customer) {
                        "Receipt response success was missing customer info."
                    }
                    val finishItem = normalizedItem.copy(
                        shouldAcknowledge = result.acknowledgePurchase,
                        shouldConsume = result.consumePurchase,
                        phase = AppActorReceiptQueuePhase.NeedsFinish,
                        nextRetryAtMillis = 0L,
                        claimedAtMillis = null,
                        lastUpdatedAtMillis = dateProviderMillis(),
                    )
                    // Commit Play's instructions before the ledger or any cache I/O.
                    queueStore.update(finishItem)
                    accepted = true
                    markPurchasePosted(finishItem)
                    val finished = finalizePostedPurchase(finishItem)
                    if (finished) {
                        queueStore.remove(normalizedItem.key)
                    } else {
                        scheduleRetryOrDeadLetter(finishItem, null, "finish_failed", "Play finalization failed")
                    }
                    val envelope = AppActorCustomerEnvelopeDTO(
                        snapshotDate = body.snapshotDate,
                        requestDate = body.requestDate, requestDateMs = body.requestDateMs,
                        requestId = result.requestId, appUserId = normalizedItem.appUserId, customer = customerDTO,
                    )
                    val customerInfo = customerManager.seedEnvelope(
                        normalizedItem.appUserId, envelope, null, response.signatureVerified, productEntitlements,
                    )
                    onPipelineEvent(
                        AppActorReceiptPipelineEvent.PostedOk(
                            key = appActorPublicReceiptId(normalizedItem.key),
                            productId = normalizedItem.productId,
                            requestId = result.requestId,
                            appUserId = normalizedItem.appUserId,
                            orderId = normalizedItem.orderId,
                        )
                    )
                    ProcessingOutcome.Success(customerInfo = customerInfo)
                }

                is AppActorPaymentProcessor.ReceiptPipelineStatus.RetryableError -> {
                    scheduleRetryOrDeadLetter(
                        item = normalizedItem,
                        retryAfterSeconds = result.retryAfterSeconds,
                        errorCode = result.errorCode,
                        errorMessage = result.errorMessage,
                    )
                }

                is AppActorPaymentProcessor.ReceiptPipelineStatus.PermanentError -> {
                    val flaggedItem = normalizedItem.copy(
                        shouldAcknowledge = result.acknowledgePurchase,
                        shouldConsume = result.consumePurchase,
                    )
                    deadLetter(
                        item = flaggedItem,
                        code = result.errorCode,
                        message = result.errorMessage,
                    )
                    ProcessingOutcome.PermanentFailure(
                        code = result.errorCode,
                        message = result.errorMessage,
                    )
                }
            }
        } catch (throwable: Throwable) {
            if (throwable is CancellationException) throw throwable
            // After acceptance the durable finish state (or its removal) must win.
            if (accepted) throw throwable
            val httpError = throwable as? AppActorBackendException.Http
            val isRateLimited = httpError?.statusCode == 429
            // A 429 is the backend's rate limiter answering `retryable_error`, a 408 its
            // request timeout, and an unsigned 4xx came from an intermediary (Cloudflare/WAF/proxy).
            // Never dead-letter, acknowledge, or consume a purchase on an unverified 4xx.
            val isTransient = isRateLimited ||
                httpError?.statusCode == 408 ||
                (httpError != null && !httpError.signatureVerified)
            if (httpError != null && httpError.statusCode in 400..499 && !isTransient) {
                val rejectedItem = normalizedItem.copy(
                    shouldAcknowledge = false,
                    shouldConsume = false,
                )
                deadLetter(
                    item = rejectedItem,
                    code = httpError.error?.code ?: httpError.statusCode.toString(),
                    message = httpError.error?.message ?: httpError.message,
                )
                ProcessingOutcome.PermanentFailure(
                    code = httpError.error?.code,
                    message = httpError.error?.message ?: httpError.message,
                )
            } else {
                scheduleRetryOrDeadLetter(
                    item = normalizedItem,
                    retryAfterSeconds = httpError?.retryAfterSeconds,
                    errorCode = httpError?.error?.code,
                    errorMessage = throwable.message,
                    rateLimited = isRateLimited,
                )
            }
        }
    }

    private suspend fun finishAlreadyPostedItem(
        item: AppActorReceiptQueueItem,
        productEntitlements: Map<String, List<String>>,
    ): ProcessingOutcome {
        val finished = finalizePostedPurchase(item)
        if (finished) {
            queueStore.remove(item.key)
        } else {
            scheduleRetryOrDeadLetter(
                item = item,
                retryAfterSeconds = null,
                errorCode = "finish_failed",
                errorMessage = "Failed to finalize an already-posted purchase.",
            )
        }

        // Another user's info is never reported, so it is not worth a fetch.
        val fetched = if (activeRateLimitCooldown() == null && item.appUserId == identityStore.currentAppUserId) {
            runCatching {
                customerManager.getCustomerInfo(
                    item.appUserId,
                    forceRefresh = true,
                )
            }.getOrNull()
        } else {
            null
        }
        val authoritative = fetched
            ?: customerManager.cachedInfo(item.appUserId)
            ?: offlineCustomerInfoBuilder.buildOfflineCustomerInfo(
                purchase = item.toStorePurchase(),
                appUserId = item.appUserId,
                productEntitlements = productEntitlements,
            )
            ?: AppActorCustomerInfo.empty

        onPipelineEvent(
            AppActorReceiptPipelineEvent.DuplicateSkipped(
                key = appActorPublicReceiptId(item.key),
                productId = item.productId,
                appUserId = item.appUserId,
            )
        )

        return ProcessingOutcome.AlreadyPosted(authoritative)
    }

    // Called under the same pipeline mutex as the drain. Merge a re-sighting
    // with the original purchase context without reviving a terminal receipt.
    suspend fun deferBatchRetry(incoming: AppActorReceiptQueueItem) {
        val existing = queueStore.get(incoming.key)
        if (existing != null) {
            if (existing.phase == AppActorReceiptQueuePhase.DeadLettered ||
                existing.phase == AppActorReceiptQueuePhase.NeedsFinish
            ) return
            queueStore.upsert(incoming)
        }
        val item = queueStore.get(incoming.key) ?: incoming
        scheduleRetryOrDeadLetter(
            item, null, "retryable_error", null,
            // The processor schedules one wake after the complete batch leaves the mutex.
            batchRetry = true,
        )
    }

    private suspend fun scheduleRetryOrDeadLetter(
        item: AppActorReceiptQueueItem,
        retryAfterSeconds: Double?,
        errorCode: String?,
        errorMessage: String?,
        rateLimited: Boolean = false,
        batchRetry: Boolean = false,
    ): ProcessingOutcome {
        val now = dateProviderMillis()
        val nextRetryCount = item.retryCount + 1
        val lastError = buildLastError(errorCode, errorMessage, nextRetryCount)
        val nextRetryAt = AppActorRetryPolicy.nextRetryAtMillis(
            nowMillis = now,
            retryCount = nextRetryCount,
            retryAfterSeconds = retryAfterSeconds,
        ).coerceAtLeast(if (batchRetry) item.nextRetryAtMillis else now)
        if (rateLimited || errorCode == "RATE_LIMIT" || errorCode == "RATE_LIMIT_EXCEEDED") {
            queueStore.setRateLimitCooldownMillis(nextRetryAt)
        }
        val updated = item.copy(
            retryCount = nextRetryCount,
            nextRetryAtMillis = nextRetryAt,
            claimedAtMillis = null,
            phase = if (isRecordedByBackend(item)) {
                AppActorReceiptQueuePhase.NeedsFinish
            } else {
                AppActorReceiptQueuePhase.NeedsPost
            },
            lastUpdatedAtMillis = now,
            lastError = lastError,
        )
        queueStore.update(updated)
        onPipelineEvent(
            AppActorReceiptPipelineEvent.RetryScheduled(
                key = appActorPublicReceiptId(updated.key),
                productId = updated.productId,
                retryCount = updated.retryCount,
                nextRetryAtMillis = updated.nextRetryAtMillis,
                errorCode = errorCode,
                appUserId = updated.appUserId,
                orderId = updated.orderId,
            )
        )
        if (!batchRetry) scheduleNextRetryWake()
        return ProcessingOutcome.Queued
    }

    private suspend fun deadLetter(
        item: AppActorReceiptQueueItem,
        code: String?,
        message: String?,
    ) {
        // The posted ledger stays untouched: the backend never recorded this purchase, and the
        // startup revival must post it again once the backend accepts it.
        val finalized = finalizeDeadLetteredPurchase(item)
        val localFinalizationSkipped = !finalized && !item.shouldAcknowledge
        val now = dateProviderMillis()
        val updated = item.copy(
            finishedOnDevice = finalized,
            deadLetteredAtMillis = item.deadLetteredAtMillis ?: now,
            phase = AppActorReceiptQueuePhase.DeadLettered,
            claimedAtMillis = null,
            nextRetryAtMillis = 0L,
            lastUpdatedAtMillis = now,
            lastError = buildDeadLetterError(
                code = code,
                message = message,
                retryCount = item.retryCount,
                finalized = finalized,
                localFinalizationSkipped = localFinalizationSkipped,
            ),
        )
        queueStore.update(updated)
        onPipelineEvent(
            AppActorReceiptPipelineEvent.PermanentlyRejected(
                key = appActorPublicReceiptId(updated.key),
                productId = updated.productId,
                code = code,
                message = message,
                appUserId = updated.appUserId,
                orderId = updated.orderId,
            )
        )
        onPipelineEvent(
            AppActorReceiptPipelineEvent.DeadLettered(
                key = appActorPublicReceiptId(updated.key),
                productId = updated.productId,
                retryCount = updated.retryCount,
                lastError = updated.lastError,
                appUserId = updated.appUserId,
                orderId = updated.orderId,
            )
        )
        scheduleNextRetryWake()
    }

    // A dead letter finished on Play was refused by the backend, so a posted-ledger entry for it
    // (written by older versions) does not mean the backend recorded it.
    private fun isRecordedByBackend(item: AppActorReceiptQueueItem): Boolean =
        item.phase == AppActorReceiptQueuePhase.NeedsFinish || (!item.finishedOnDevice && isPurchasePosted(item))

    // A dead-lettered purchase was NOT confirmed delivered by the backend, so consumables must NEVER
    // be consumed and Play ack/consume flags are respected strictly (never inferred from productType).
    // Returns true ONLY when the purchase is actually finalized on Play so revived items do not skip
    // acknowledgePurchase / consumePurchase when later accepted by the backend.
    private suspend fun finalizeDeadLetteredPurchase(item: AppActorReceiptQueueItem): Boolean {
        if (item.finishedOnDevice) return true
        if (item.isAcknowledged && item.productType != AppActorProductType.Consumable.wireValue) {
            return true
        }
        if (!item.shouldAcknowledge) {
            return false
        }

        return runCatching {
            storeAdapter.acknowledgePurchase(item.purchaseToken)
            true
        }.getOrElse { false }
    }

    private fun buildLastError(
        code: String?,
        message: String?,
        retryCount: Int,
    ): String? {
        val resolved = listOfNotNull(code?.takeIf { it.isNotBlank() }, message?.takeIf { it.isNotBlank() })
            .joinToString(": ")
            .ifBlank { null }
        return when {
            resolved == null -> null
            else -> resolved
        }
    }

    private fun buildDeadLetterError(
        code: String?,
        message: String?,
        retryCount: Int,
        finalized: Boolean,
        localFinalizationSkipped: Boolean,
    ): String? {
        val base = buildLastError(code, message, retryCount)
        return when {
            base == null && finalized -> "dead-letter finalized locally"
            base == null && localFinalizationSkipped -> "dead-letter not finalized locally"
            base == null -> "dead-letter finalization failed"
            finalized -> "$base (finalized locally)"
            localFinalizationSkipped -> "$base (not finalized locally)"
            else -> "$base (local finalization failed)"
        }
    }

    fun hasReadyWork(nowMillis: Long = dateProviderMillis()): Boolean {
        val coolingDown = activeRateLimitCooldown(nowMillis) != null
        val stalePostingThreshold = nowMillis - AppActorAtomicJsonReceiptQueueStore.STALE_CLAIM_THRESHOLD_MILLIS
        return queueStore.snapshot().any { item ->
            if (coolingDown && item.phase != AppActorReceiptQueuePhase.NeedsFinish) return@any false
            when (item.phase) {
                AppActorReceiptQueuePhase.NeedsPost -> item.nextRetryAtMillis <= nowMillis
                AppActorReceiptQueuePhase.Posting -> (item.claimedAtMillis ?: 0L) <= stalePostingThreshold
                AppActorReceiptQueuePhase.NeedsFinish -> item.nextRetryAtMillis <= nowMillis
                AppActorReceiptQueuePhase.DeadLettered -> false
            }
        }
    }

    fun activeRateLimitCooldown(nowMillis: Long = dateProviderMillis()): Long? {
        val cooldown = queueStore.getRateLimitCooldownMillis() ?: return null
        if (cooldown <= nowMillis) {
            queueStore.setRateLimitCooldownMillis(null)
            return null
        }
        return cooldown
    }

    private companion object {
        const val SOURCE_INTENT_PURCHASE = "purchase"
        const val SOURCE_INTENT_RESTORE = "restore"
        const val SOURCE_INTENT_SYNC = "sync"
        const val SOURCE_INTENT_QUEUE = "queue"
    }
}
