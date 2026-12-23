package com.appactor.android.pipeline

import android.app.Activity
import java.lang.ref.WeakReference
import com.appactor.android.backend.client.AppActorBackendClient
import com.appactor.android.internal.logging.AppActorLogger
import com.appactor.android.internal.runtime.appActorBackgroundScope
import com.appactor.android.internal.runtime.throwIfCancellation
import com.appactor.android.backend.dto.AppActorGoogleReceiptResponseDTO
import com.appactor.android.billing.AppActorStoreAdapter
import com.appactor.android.billing.AppActorStorePurchase
import com.appactor.android.billing.AppActorStorePurchaseState
import com.appactor.android.billing.AppActorStorePurchaseLaunchResult
import com.appactor.android.cache.AppActorOfflineProductCatalogStore
import com.appactor.android.managers.AppActorCustomerManager
import com.appactor.android.managers.AppActorOfferingsManager
import com.appactor.android.models.AppActorResolvedPurchaseTarget
import com.appactor.android.models.AppActorConfiguration
import com.appactor.android.models.AppActorCustomerInfo
import com.appactor.android.models.AppActorEntitlementInfo
import com.appactor.android.models.AppActorEntitlementKeyResolver
import com.appactor.android.models.AppActorEnvironment
import com.appactor.android.models.AppActorError
import com.appactor.android.models.AppActorPackage
import com.appactor.android.models.AppActorProductType
import com.appactor.android.models.AppActorPurchaseInfo
import com.appactor.android.models.AppActorPurchaseResult
import com.appactor.android.models.AppActorReceiptPipelineEvent
import com.appactor.android.models.AppActorSubscriptionReplacementMode
import com.appactor.android.models.AppActorStore
import com.appactor.android.models.AppActorValidation
import com.appactor.android.models.AppActorVerificationResult
import com.appactor.android.models.toResolvedPurchaseTarget
import com.appactor.android.storage.AppActorFoldedAppUser
import com.appactor.android.storage.AppActorIdentityStore
import com.appactor.android.storage.isAnonymousAppUserId
import com.appactor.android.storage.isCurrentUsersPurchase
import com.appactor.android.storage.AppActorAtomicJsonReceiptQueueStore
import com.appactor.android.storage.AppActorPlaySnapshotStore
import com.appactor.android.storage.AppActorPostedLedgerStore
import com.appactor.android.storage.AppActorReceiptQueueItem
import com.appactor.android.storage.AppActorReceiptQueuePhase
import com.appactor.android.storage.AppActorReceiptQueueStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import com.appactor.android.models.appActorPublicReceiptId
import java.time.Instant

internal data class AppActorPurchaseUpdateProcessingResult(
    val customerInfo: AppActorCustomerInfo?,
    val appUserId: String,
)

internal data class AppActorQueuedReconciliationResult(
    val customerInfo: AppActorCustomerInfo,
    val preservedQueued: Boolean,
)

internal class AppActorPaymentProcessor(
    private val configuration: AppActorConfiguration,
    private val backendClient: AppActorBackendClient,
    private val storeAdapter: AppActorStoreAdapter,
    private val queueStore: AppActorReceiptQueueStore,
    private val postedLedgerStore: AppActorPostedLedgerStore,
    private val customerManager: AppActorCustomerManager,
    private val identityStore: AppActorIdentityStore,
    private val offeringsManager: AppActorOfferingsManager,
    private val offlineProductCatalogStore: AppActorOfflineProductCatalogStore,
    private val packageName: String,
    private val onPipelineEvent: (AppActorReceiptPipelineEvent) -> Unit = {},
    private val dateProviderMillis: () -> Long = { System.currentTimeMillis() },
    private val backgroundScope: CoroutineScope = appActorBackgroundScope(),
    private val headless: Boolean = false,
    beforeReceipt: suspend (String) -> Unit = {},
    private val integrationInstallIdProvider: () -> String? = { null },
) {

    private val purchaseMutex = Mutex()
    // Keep receipt reconciliation single-flight so purchase updates, startup sync,
    // restore, and foreground drains can't race each other.
    private val pipelineMutex = Mutex()
    // Owns pending-purchase token persistence + recent-foreground-purchase
    // markers. The maps inside are ConcurrentHashMaps (no extra lock); its
    // methods are synchronous and lock-free, so they're safe to call while
    // holding pipelineMutex.
    private val pendingPurchaseRegistry = AppActorPendingPurchaseRegistry(
        configuration = configuration,
        dateProviderMillis = dateProviderMillis,
    )
    private val playSnapshotStore = AppActorPlaySnapshotStore(configuration.applicationContext, configuration.storageDirectory)

    internal val offlineCustomerInfoBuilder = AppActorOfflineCustomerInfoBuilder(
        configuration = configuration,
    )

    @Volatile
    var onDeferredPurchaseResolved: ((productId: String, customerInfo: AppActorCustomerInfo) -> Unit)? = null

    // Gets the current user's customer info from a retry-wake drain, which nothing else publishes.
    @Volatile
    var onRetryWakeDrained: (suspend (AppActorCustomerInfo) -> Unit)? = null

    @Volatile
    var onPermanentRejectionDrained: (suspend (Set<String>) -> Unit)? = null

    // Accessed only while holding pipelineMutex.
    private val drainRejectedAppUserIds = linkedSetOf<String>()

    // Identity transition buffering — prevents wrong-user attribution
    // when purchases arrive between drainAll() and identity switch. The
    // collaborator owns its own dedicated transitionMutex + buffer state.
    private val identityTransitionBuffer = AppActorIdentityTransitionBuffer(
        identityStore = identityStore,
    )

    // Owns the retry-wake scheduler state: retryWakeJob, scheduledRetryAtMillis,
    // drainingJob, and its exclusive retryWakeLock (audit android-6). The drain it triggers
    // runs under the shared pipelineMutex via the supplied callback — the
    // orchestrator keeps the mutex; the scheduler never touches it. The
    // rate-limit cooldown check lives in the receipt-queue drainer (shared with
    // hasReadyWork and the locked drain) and is supplied as a synchronous
    // callback that delegates to it. Both callbacks are evaluated lazily at
    // runtime, so the mutual reference with receiptQueueDrainer is safe despite
    // declaration order.
    private val retryWakeScheduler: AppActorRetryWakeScheduler = AppActorRetryWakeScheduler(
        queueStore = queueStore,
        backgroundScope = backgroundScope,
        dateProviderMillis = dateProviderMillis,
        activeRateLimitCooldown = { nowMillis -> receiptQueueDrainer.activeRateLimitCooldown(nowMillis) },
        runDrainUnderPipelineLock = { limit ->
            val (drained, rejected) = runLockedCollectingRejections {
                receiptQueueDrainer.drainAllAssumingLocked(limit)
            }
            drained?.let { onRetryWakeDrained?.invoke(it) }
            notifyPermanentRejectionsIfNeeded(drained, rejected)
        },
        context = configuration.applicationContext.takeUnless { headless },
    )

    // Owns the receipt-queue drain / retry / dead-letter engine. The shared
    // pipelineMutex is NOT moved here — it STAYS in this orchestrator. The
    // drainer's *AssumingLocked methods assume the caller already holds
    // pipelineMutex; this orchestrator acquires the mutex and then calls them.
    // Shared logic (entitlement resolution, queue-item normalization, posted-
    // ledger keying, retry-wake rescheduling, deferred-callback resolution)
    // stays in this orchestrator and is supplied as callbacks so there is a
    // single implementation.
    private val receiptQueueDrainer: AppActorReceiptQueueDrainer = AppActorReceiptQueueDrainer(
        beforeReceipt = beforeReceipt,
        backendClient = backendClient,
        storeAdapter = storeAdapter,
        queueStore = queueStore,
        customerManager = customerManager,
        identityStore = identityStore,
        offlineCustomerInfoBuilder = offlineCustomerInfoBuilder,
        onPipelineEvent = { event ->
            if (event is AppActorReceiptPipelineEvent.PermanentlyRejected) {
                event.appUserId.takeIf { it.isNotBlank() }?.let { drainRejectedAppUserIds += it }
            }
            onPipelineEvent(event)
        },
        dateProviderMillis = dateProviderMillis,
        ensureProductEntitlements = { ensureProductEntitlements() },
        normalizeQueueItemForPosting = { item, productEntitlements ->
            normalizeQueueItemForPosting(item, productEntitlements)
        },
        isPurchasePosted = { item -> isPurchasePosted(item) },
        markPurchasePosted = { item -> markPurchasePosted(item) },
        finalizePostedPurchase = { item -> finalizePostedPurchase(item) },
        resolveDeferredPurchaseCallbackIfNeeded = { purchaseToken, receiptAppUserId, customerInfo, emitCallback ->
            resolveDeferredPurchaseCallbackIfNeeded(
                purchaseToken = purchaseToken,
                receiptAppUserId = receiptAppUserId,
                customerInfo = customerInfo,
                emitCallback = emitCallback,
            )
        },
        scheduleNextRetryWake = { if (!headless) retryWakeScheduler.scheduleNextRetryWake() },
    )

    // Owns restore + startup/foreground-sync PLANNING (bulk-restore batch builder,
    // foreground-sync orchestration, finalize/enqueue helpers). Same pipelineMutex
    // rule as the drainer: the shared lock STAYS in this orchestrator; the
    // coordinator's *AssumingLocked entry points assume the caller already holds
    // pipelineMutex, and the orchestrator acquires it before calling them. Shared
    // logic (entitlement resolution, enqueue-and-process, queue-item construction,
    // posted-ledger finalization, deferred-callback resolution) stays here and is
    // supplied as callbacks so there is a single implementation. The post-lock
    // retry-wake scheduling also stays in this orchestrator.
    private val restoreSyncCoordinator: AppActorRestoreSyncCoordinator = AppActorRestoreSyncCoordinator(
        beforeReceipt = beforeReceipt,
        backendClient = backendClient,
        storeAdapter = storeAdapter,
        queueStore = queueStore,
        customerManager = customerManager,
        identityStore = identityStore,
        receiptQueueDrainer = receiptQueueDrainer,
        dateProviderMillis = dateProviderMillis,
        ensureProductEntitlements = { refreshIfMissing ->
            ensureProductEntitlements(refreshIfMissing = refreshIfMissing)
        },
        enqueueAndProcess = { purchase, productEntitlements, appUserIdOverride, sourceIntent, clientPurchaseContext ->
            enqueueAndProcess(
                purchase = purchase,
                productEntitlements = productEntitlements,
                appUserIdOverride = appUserIdOverride,
                sourceIntent = sourceIntent,
                clientPurchaseContext = clientPurchaseContext,
            )
        },
        normalizePurchaseForPosting = { purchase -> normalizePurchaseForPosting(purchase) },
        resolveUnknownOneTimePurchase = { purchase, productEntitlements ->
            resolveUnknownOneTimePurchase(
                purchase = purchase,
                productEntitlements = productEntitlements,
            )
        },
        consumePendingPurchaseUpdateContext = { purchase -> consumePendingPurchaseUpdateContext(purchase) },
        resolveDeferredPurchaseCallbackIfNeeded = { purchaseToken, receiptAppUserId, customerInfo, emitCallback ->
            resolveDeferredPurchaseCallbackIfNeeded(
                purchaseToken = purchaseToken,
                receiptAppUserId = receiptAppUserId,
                customerInfo = customerInfo,
                emitCallback = emitCallback,
            )
        },
        markPurchasePosted = { item -> markPurchasePosted(item) },
        finalizePostedPurchase = { item -> finalizePostedPurchase(item) },
        makeQueueItem = { purchase, appUserIdOverride, sourceIntent ->
            makeQueueItem(
                purchase = purchase,
                appUserIdOverride = appUserIdOverride,
                sourceIntent = sourceIntent,
            )
        },
        queueItemForIncomingPurchase = { item -> queueItemForIncomingPurchase(item) },
        playSnapshotStore = playSnapshotStore,
        hasPendingEntryForUser = pendingPurchaseRegistry::hasPendingEntryForUser,
    )

    internal data class PurchaseUpdateContext(
        val sourceIntent: String,
        val clientPurchaseContext: AppActorClientPurchaseContext?,
        val appUserId: String? = null,
    )

    suspend fun beginIdentityTransition() {
        identityTransitionBuffer.begin()
    }

    suspend fun endIdentityTransition(): List<AppActorPurchaseUpdateProcessingResult> {
        return identityTransitionBuffer.end { userId, purchases, contextOverrides, emitDeferredPurchaseCallback ->
            processPurchaseUpdatesInternal(
                purchases = purchases,
                appUserIdOverride = userId,
                purchaseUpdateContextOverrides = contextOverrides,
                emitDeferredPurchaseCallback = emitDeferredPurchaseCallback,
                // Called from logIn/logOut while transitionMutex is held; re-evaluating offline
                // customer info here would re-enter transitionMutex and deadlock.
                notifyPermanentRejections = false,
            )
        }
    }

    suspend fun purchase(
        activity: Activity,
        appActorPackage: AppActorPackage,
        appUserIdOverride: String? = null,
        placement: String? = null,
        oldPurchaseToken: String? = null,
        replacementMode: AppActorSubscriptionReplacementMode? = null,
    ): AppActorPurchaseResult {
        if (!purchaseMutex.tryLock()) {
            throw AppActorError.PurchaseAlreadyInProgress
        }

        try {
            require(appActorPackage.store == AppActorStore.PlayStore) {
                "Android purchases require a Play Store package."
            }
            val appUserId = appUserIdOverride
                ?.takeIf { it.isNotBlank() }
                ?: identityStore.currentAppUserId
                ?: identityStore.ensureAppUserId()
            return purchaseWithTarget(
                activity = activity,
                target = appActorPackage.toResolvedPurchaseTarget(
                    appUserId = appUserId,
                    oldPurchaseToken = oldPurchaseToken,
                    replacementMode = replacementMode,
                ),
                appUserIdOverride = appUserId,
                placement = placement,
            )
        } finally {
            purchaseMutex.unlock()
        }
    }

    suspend fun processPurchaseUpdates(
        purchases: List<AppActorStorePurchase>,
        appUserIdOverride: String? = null,
    ): AppActorCustomerInfo? {
        return processPurchaseUpdatesInternal(
            purchases = purchases,
            appUserIdOverride = appUserIdOverride,
        )?.customerInfo
    }

    suspend fun processLivePurchaseUpdates(
        purchases: List<AppActorStorePurchase>,
    ): AppActorPurchaseUpdateProcessingResult? {
        return processPurchaseUpdatesInternal(
            purchases = purchases.filterNot { queueStore.pendingInAnotherProject(it.purchaseToken) },
            appUserIdOverride = null,
        )
    }

    private suspend fun processPurchaseUpdatesInternal(
        purchases: List<AppActorStorePurchase>,
        appUserIdOverride: String? = null,
        purchaseUpdateContextOverrides: Map<String, PurchaseUpdateContext> = emptyMap(),
        emitDeferredPurchaseCallback: Boolean = true,
        notifyPermanentRejections: Boolean = true,
    ): AppActorPurchaseUpdateProcessingResult? {
        val paid = purchases.filter { it.purchaseState == AppActorStorePurchaseState.Purchased }
        if (paid.isEmpty()) return null
        if (appUserIdOverride == null) {
            val overflow = identityTransitionBuffer.bufferIfTransitioning(
                purchases = paid,
                purchaseUpdateContextOverrides = purchaseUpdateContextOverrides,
                resolveContext = { purchase -> resolvePurchaseUpdateContext(purchase) },
            )
            if (overflow == null) {
                // Fall through — no identity transition active.
            } else if (overflow.isEmpty()) {
                return null
            } else {
                return processPurchaseUpdatesInternal(
                    purchases = overflow.map { it.purchase },
                    appUserIdOverride = overflow.first().capturedAppUserId,
                    purchaseUpdateContextOverrides = overflow.associate { it.purchase.purchaseToken to it.purchaseUpdateContext },
                    emitDeferredPurchaseCallback = false,
                    notifyPermanentRejections = notifyPermanentRejections,
                )
            }
        }
        var processedAppUserId: String? = null
        val (result, rejected) = runLockedCollectingRejections {
            val defaultAppUserId = appUserIdOverride
                ?.takeIf { it.isNotBlank() }
                ?: identityStore.currentAppUserId
                ?: identityStore.ensureAppUserId()
            val queue = queueStore.snapshot()
            val otherUserQueuedTokens = queue.otherUserQueuedTokens(defaultAppUserId)
            val allowedIds = identityStore.allowedObfuscatedAccountIds(defaultAppUserId)
            val productEntitlements = ensureProductEntitlements()
            var latestCustomer: AppActorCustomerInfo? = null
            paid.forEach { purchase ->
                val updateContext = purchaseUpdateContextOverrides[purchase.purchaseToken]
                    ?: resolvePurchaseUpdateContext(purchase)
                // A pending attempt can carry its own buyer across an identity transition.
                val receiptAppUserId = updateContext.appUserId?.takeIf { it.isNotBlank() } ?: defaultAppUserId
                val defaultBuyer = receiptAppUserId == defaultAppUserId
                val excluded = if (defaultBuyer) otherUserQueuedTokens else queue.otherUserQueuedTokens(receiptAppUserId)
                if (purchase.purchaseToken in excluded) return@forEach
                val account = purchase.obfuscatedAccountId?.takeIf(String::isNotBlank)
                if (account != null) {
                    val buyerIds = if (defaultBuyer) allowedIds else identityStore.allowedObfuscatedAccountIds(receiptAppUserId)
                    if (account !in buyerIds) return@forEach
                }
                if (processedAppUserId == null || processedAppUserId == defaultAppUserId) {
                    processedAppUserId = receiptAppUserId
                }
                val shouldEmitDeferredCallback =
                    emitDeferredPurchaseCallback && identityStore.isCurrentUsersPurchase(receiptAppUserId)
                val customerInfo = enqueueAndProcess(
                    purchase = purchase,
                    productEntitlements = productEntitlements,
                    appUserIdOverride = receiptAppUserId,
                    sourceIntent = updateContext.sourceIntent,
                    clientPurchaseContext = updateContext.clientPurchaseContext,
                ).finishedCustomerInfo ?: return@forEach
                // A pending purchase is posted for the user who started it, and one already queued
                // by the purchase flow for its buyer; only the current user's info is reported.
                if (customerInfo.appUserId == identityStore.currentAppUserId) {
                    latestCustomer = customerInfo
                }
                resolveDeferredPurchaseCallbackIfNeeded(
                    purchaseToken = purchase.purchaseToken,
                    receiptAppUserId = receiptAppUserId,
                    customerInfo = customerInfo,
                    emitCallback = shouldEmitDeferredCallback,
                )?.let { latestCustomer = it }
            }
            latestCustomer
        }
        retryWakeScheduler.scheduleNextRetryWake()
        if (notifyPermanentRejections) {
            notifyPermanentRejectionsIfNeeded(result, rejected)
        }
        return AppActorPurchaseUpdateProcessingResult(
            customerInfo = result,
            appUserId = result?.appUserId ?: processedAppUserId ?: return null,
        )
    }

    private suspend fun purchaseWithTarget(
        activity: Activity,
        target: AppActorResolvedPurchaseTarget,
        appUserIdOverride: String? = null,
        placement: String? = null,
    ): AppActorPurchaseResult {
        val activityRef = WeakReference(activity)
        val appUserId = appUserIdOverride
            ?.takeIf { it.isNotBlank() }
            ?: identityStore.currentAppUserId
            ?: identityStore.ensureAppUserId()
        val resolvedRequest = target.request
        val foregroundProductId = resolvedRequest.productId
        val clientPurchaseContext = AppActorClientPurchaseContext.purchaseAttempt(
            startedAtMillis = dateProviderMillis(),
            placement = placement,
        )
        var keepForegroundMarker = false
        pendingPurchaseRegistry.markForegroundPurchaseProduct(foregroundProductId, clientPurchaseContext = clientPurchaseContext)
        try {
            val targetActivity = activityRef.get()
                ?: throw AppActorError.PurchaseFailed("Activity is no longer available to launch purchase flow.")
            return when (val launchResult = storeAdapter.launchPurchase(targetActivity, resolvedRequest)) {
                is AppActorStorePurchaseLaunchResult.Cancelled -> AppActorPurchaseResult.Cancelled
                is AppActorStorePurchaseLaunchResult.Pending -> {
                    val now = dateProviderMillis()
                    launchResult.purchases.forEach { purchase ->
                        pendingPurchaseRegistry.putPendingEntry(
                            purchase.purchaseToken,
                            clientPurchaseContext.toPendingEntry(
                                productId = purchase.productId,
                                recordedAtMillis = now,
                                appUserId = appUserId,
                            ),
                        )
                    }
                    pendingPurchaseRegistry.persist()
                    AppActorPurchaseResult.Pending
                }
                is AppActorStorePurchaseLaunchResult.Failed -> throw when (launchResult.error) {
                    is AppActorError -> launchResult.error
                    else -> AppActorError.Network(
                        description = "Purchase failed.",
                        throwable = launchResult.error,
                    )
                }

	                is AppActorStorePurchaseLaunchResult.Purchased -> {
                    val paid = launchResult.purchases.filter { it.purchaseState == AppActorStorePurchaseState.Purchased }
                    if (paid.isEmpty()) return AppActorPurchaseResult.Pending
	                    val completedContext = clientPurchaseContext.withDeliverySource(
	                        AppActorClientDeliverySource.PurchaseFlow,
	                        observedAtMillis = dateProviderMillis(),
	                    )
	                    val purchaseResult = pipelineMutex.withLock {
                        val productEntitlements = ensureProductEntitlements()
                        val primaryPurchase = paid.firstOrNull { purchase ->
                            target.matches(purchase)
                        } ?: paid.first()
                        var primaryOutcome: ProcessingOutcome? = null
                        paid.forEach { purchase ->
                            val isPrimary = purchase.purchaseToken == primaryPurchase.purchaseToken
                            val outcome = enqueueAndProcess(
                                purchase = purchase,
                                productEntitlements = productEntitlements,
	                                appUserIdOverride = appUserId,
	                                offeringId = if (isPrimary) target.offeringId else null,
	                                packageId = if (isPrimary) target.packageId else null,
	                                clientPurchaseContext = completedContext,
	                            )
                            if (purchase.purchaseToken == primaryPurchase.purchaseToken) {
                                primaryOutcome = outcome
                            }
                        }

                        when (val outcome = requireNotNull(primaryOutcome)) {
                            is ProcessingOutcome.Success -> {
                                playSnapshotStore.mergePurchases(appUserId, paid)
                                AppActorPurchaseResult.Success(
                                    customerInfo = outcome.customerInfo,
                                    purchaseInfo = primaryPurchase.toPurchaseInfo(configuration),
                                )
                            }

                            is ProcessingOutcome.Queued -> {
                                val cached = customerManager.cachedInfo(appUserId)
                                val offline = if (primaryPurchase.productType != AppActorProductType.Consumable) {
                                    offlineCustomerInfoBuilder.buildOfflineCustomerInfo(
                                        purchase = primaryPurchase,
                                        appUserId = appUserId,
                                        productEntitlements = productEntitlements,
                                        baseCustomer = cached,
                                    )
                                } else {
                                    null
                                } ?: cached
                                AppActorPurchaseResult.Queued(
                                    customerInfo = offline,
                                    purchaseInfo = primaryPurchase.toPurchaseInfo(configuration),
                                )
                            }

                            is ProcessingOutcome.PermanentFailure -> throw AppActorError.Unknown(
                                description = outcome.message ?: "Receipt post failed permanently.",
                            )

                            is ProcessingOutcome.AlreadyPosted -> {
                                playSnapshotStore.mergePurchases(appUserId, paid)
                                AppActorPurchaseResult.Success(
                                    customerInfo = outcome.customerInfo,
                                    purchaseInfo = primaryPurchase.toPurchaseInfo(configuration),
                                )
                            }
                        }
                    }
                    retryWakeScheduler.scheduleNextRetryWake()
                    purchaseResult
                }
            }
        } catch (error: CancellationException) {
            pendingPurchaseRegistry.markForegroundPurchaseProduct(
                productId = foregroundProductId,
                ttlMillis = FOREGROUND_PURCHASE_CANCELLATION_GRACE_MILLIS,
            )
            keepForegroundMarker = true
            throw error
        } finally {
            if (!keepForegroundMarker) {
                pendingPurchaseRegistry.clearForegroundPurchaseProduct(foregroundProductId)
            }
        }
    }

    suspend fun syncCurrentPurchases(
        limit: Int = 20,
        appUserIdOverride: String? = null,
        refreshEntitlementsIfMissing: Boolean = true,
        unfinishedOnly: Boolean = false,
    ): AppActorCustomerInfo? {
        val (result, rejected) = runLockedCollectingRejections {
            restoreSyncCoordinator.syncCurrentPurchasesAssumingLocked(
                limit = limit,
                appUserIdOverride = appUserIdOverride,
                refreshEntitlementsIfMissing = refreshEntitlementsIfMissing,
                unfinishedOnly = unfinishedOnly,
            )
        }
        retryWakeScheduler.scheduleNextRetryWake(limit)
        notifyPermanentRejectionsIfNeeded(result, rejected)
        return result
    }

    suspend fun syncLifecyclePurchasesWithSnapshot(
        isLaunch: Boolean,
        appUserIdOverride: String? = null,
        limit: Int = 20,
    ): AppActorLifecycleSyncResult {
        val (result, rejected) = runLockedCollectingRejections {
            restoreSyncCoordinator.syncLifecyclePurchasesWithSnapshotAssumingLocked(
                limit = limit,
                appUserIdOverride = appUserIdOverride,
                trigger = if (isLaunch) {
                    AppActorRestoreSyncCoordinator.LifecycleSyncTrigger.Launch
                } else {
                    AppActorRestoreSyncCoordinator.LifecycleSyncTrigger.Foreground
                },
            )
        }
        retryWakeScheduler.scheduleNextRetryWake(limit)
        notifyPermanentRejectionsIfNeeded(result.customerInfo, rejected)
        return result
    }

    suspend fun syncLifecyclePurchases(
        isLaunch: Boolean,
        appUserIdOverride: String? = null,
        limit: Int = 20,
    ): AppActorCustomerInfo? = syncLifecyclePurchasesWithSnapshot(
        isLaunch = isLaunch,
        appUserIdOverride = appUserIdOverride,
        limit = limit,
    ).customerInfo

    suspend fun restorePurchases(
        maxPurchases: Int = 500,
        appUserIdOverride: String? = null,
    ): AppActorCustomerInfo {
        val result = pipelineMutex.withLock {
            restoreSyncCoordinator.restorePurchasesAssumingLocked(
                maxPurchases = maxPurchases,
                appUserIdOverride = appUserIdOverride,
            )
        }
        retryWakeScheduler.scheduleNextRetryWake()
        return result
    }

    /** For reset(): wipes pending purchase markers and Play lifecycle snapshots. */
    fun wipePendingPurchases() {
        pendingPurchaseRegistry.wipe()
        playSnapshotStore.wipe()
    }

    private fun isQueuedItemEligibleForOfflineGrant(
        item: AppActorReceiptQueueItem,
        appUserId: String,
        allowedObfuscatedIds: Set<String>,
    ): Boolean =
        (item.phase == AppActorReceiptQueuePhase.NeedsPost || item.phase == AppActorReceiptQueuePhase.Posting) &&
            item.deadLetteredAtMillis == null &&
            item.purchaseState == "PURCHASED" &&
            !queueStore.pendingInAnotherProject(item.purchaseToken) &&
            (item.appUserId == appUserId || identityStore.foldedAppUser == AppActorFoldedAppUser(item.appUserId, appUserId)) &&
            !isPurchasePosted(item) &&
            item.productType != AppActorProductType.Consumable.wireValue &&
            (item.obfuscatedAccountId.isNullOrBlank() || item.obfuscatedAccountId in allowedObfuscatedIds)

    private fun isQueuedItemStillEligibleForOfflineGrant(
        item: AppActorReceiptQueueItem,
        appUserId: String,
        allowedObfuscatedIds: Set<String>,
    ): Boolean =
        queueStore.get(item.key)?.let {
            isQueuedItemEligibleForOfflineGrant(it, appUserId, allowedObfuscatedIds)
        } == true

    internal suspend fun reconcileQueuedEntitlementsIfPending(
        serverInfo: AppActorCustomerInfo,
        appUserId: String,
        currentPublishedInfo: AppActorCustomerInfo,
    ): AppActorQueuedReconciliationResult {
        val allowedObfuscatedIds = identityStore.allowedObfuscatedAccountIds(appUserId)
        val candidates = queueStore.snapshot().filter { item ->
            isQueuedItemEligibleForOfflineGrant(item, appUserId, allowedObfuscatedIds)
        }
        if (candidates.isEmpty()) {
            return AppActorQueuedReconciliationResult(serverInfo, preservedQueued = false)
        }

        val productEntitlements = offeringsManager.currentProductEntitlements()
            .ifEmpty { offlineProductCatalogStore.load()?.productEntitlements.orEmpty() }
            .ifEmpty { serverInfo.productEntitlements }
            .ifEmpty { currentPublishedInfo.productEntitlements }
        if (productEntitlements.isEmpty()) {
            return AppActorQueuedReconciliationResult(serverInfo, preservedQueued = false)
        }

        val mappedCandidates = candidates.mapNotNull { item ->
            if (item.productType == AppActorProductType.Unknown.wireValue &&
                resolveKnownOneTimeProductType(item.productId, productEntitlements) == AppActorProductType.Consumable
            ) {
                return@mapNotNull null
            }
            val keys = AppActorEntitlementKeyResolver.entitlementKeysForProduct(
                productId = item.productId,
                basePlanId = item.basePlanId,
                offerId = item.offerId,
                productEntitlements = productEntitlements,
            )
            if (keys.isEmpty()) null else item to keys
        }
        if (mappedCandidates.isEmpty()) {
            return AppActorQueuedReconciliationResult(serverInfo, preservedQueued = false)
        }

        val verifiedPurchases = try {
            val activeByToken = storeAdapter.queryActivePurchases()
                .filter { purchase ->
                    purchase.purchaseState == AppActorStorePurchaseState.Purchased &&
                        !queueStore.pendingInAnotherProject(purchase.purchaseToken) &&
                        (purchase.obfuscatedAccountId.isNullOrBlank() || purchase.obfuscatedAccountId in allowedObfuscatedIds)
                }
                .associateBy { it.purchaseToken }
            mappedCandidates.mapNotNull { (item, keys) ->
                if (!isQueuedItemStillEligibleForOfflineGrant(item, appUserId, allowedObfuscatedIds)) {
                    return@mapNotNull null
                }
                val livePurchase = activeByToken[item.purchaseToken] ?: return@mapNotNull null
                if (livePurchase.productId != item.productId) {
                    return@mapNotNull null
                }
                val verified = item.toStorePurchase().copy(
                    isAcknowledged = livePurchase.isAcknowledged || item.isAcknowledged,
                    isAutoRenewing = livePurchase.isAutoRenewing ?: item.isAutoRenewing,
                    obfuscatedAccountId = livePurchase.obfuscatedAccountId ?: item.obfuscatedAccountId,
                )
                verified to keys
            }
        } catch (throwable: Throwable) {
            throwIfCancellation(throwable)
            val canUsePublishedBasis = currentPublishedInfo.appUserId == appUserId &&
                currentPublishedInfo.isComputedOffline &&
                currentPublishedInfo.verification == AppActorVerificationResult.VerifiedOnDevice
            if (!canUsePublishedBasis) {
                emptyList()
            } else {
                mappedCandidates.mapNotNull { (item, keys) ->
                    if (!isQueuedItemStillEligibleForOfflineGrant(item, appUserId, allowedObfuscatedIds)) {
                        return@mapNotNull null
                    }
                    val hasActivePublishedGrant = currentPublishedInfo.entitlements.values.any { entitlement ->
                        entitlement.isActive &&
                            entitlement.store == AppActorStore.PlayStore &&
                            entitlement.productIdentifier == item.productId &&
                            (item.basePlanId == null || entitlement.basePlanId == item.basePlanId)
                    }
                    if (hasActivePublishedGrant) item.toStorePurchase() to keys else null
                }
            }
        }
        if (verifiedPurchases.isEmpty()) {
            return AppActorQueuedReconciliationResult(serverInfo, preservedQueued = false)
        }

        val bestByKey = LinkedHashMap<String, Triple<AppActorEntitlementInfo, AppActorStorePurchase, Instant>>()
        verifiedPurchases.forEach { (purchase, keys) ->
            val purchaseInstant = purchase.purchaseInstant()
            keys.forEach { key ->
                val existingForKey = serverInfo.entitlements[key]
                    ?: currentPublishedInfo.entitlements[key]?.takeIf {
                        currentPublishedInfo.appUserId == appUserId &&
                            AppActorOfflineCustomerInfoBuilder.matchesActivePlayEntitlement(it, purchase)
                    }
                val candidate = offlineCustomerInfoBuilder.buildEntitlementInfo(
                    key = key,
                    purchase = purchase,
                    existingEntitlement = existingForKey,
                )
                val currentBest = bestByKey[key]
                if (currentBest == null ||
                    AppActorOfflineCustomerInfoBuilder.shouldReplaceActiveEntitlement(
                        incoming = candidate,
                        existing = currentBest.first,
                    ) ||
                    (!AppActorOfflineCustomerInfoBuilder.shouldReplaceActiveEntitlement(
                        incoming = currentBest.first,
                        existing = candidate,
                    ) && purchaseInstant.isAfter(currentBest.third))
                ) {
                    bestByKey[key] = Triple(candidate, purchase, purchaseInstant)
                }
            }
        }

        val mergedEntitlements = LinkedHashMap(serverInfo.entitlements)
        var preservedAny = false
        bestByKey.forEach { (key, candidateTriple) ->
            val (candidate, purchase, _) = candidateTriple
            val activeServer = serverInfo.entitlements[key]?.takeIf { it.isActive }
            val shouldRefreshSamePlay = activeServer != null &&
                AppActorOfflineCustomerInfoBuilder.matchesActivePlayEntitlement(activeServer, purchase) &&
                AppActorOfflineCustomerInfoBuilder.shouldRefreshMatchingPlayEntitlement(
                    candidate = candidate,
                    existing = activeServer,
                    purchase = purchase,
                )
            if (activeServer == null ||
                shouldRefreshSamePlay ||
                AppActorOfflineCustomerInfoBuilder.shouldReplaceActiveEntitlement(
                    incoming = candidate,
                    existing = activeServer,
                )
            ) {
                mergedEntitlements[key] = candidate
                preservedAny = true
            }
        }
        if (!preservedAny) {
            return AppActorQueuedReconciliationResult(serverInfo, preservedQueued = false)
        }

        val latestPurchaseInstant = verifiedPurchases.maxOf { (purchase, _) -> purchase.purchaseInstant() }
        return AppActorQueuedReconciliationResult(
            customerInfo = serverInfo.copy(
                entitlements = mergedEntitlements,
                appUserId = serverInfo.appUserId ?: appUserId,
                snapshotDate = listOfNotNull(serverInfo.snapshotDate, serverInfo.requestDate, latestPurchaseInstant).maxOrNull(),
                requestDate = serverInfo.requestDate ?: latestPurchaseInstant,
                isComputedOffline = true,
                productEntitlements = serverInfo.productEntitlements.ifEmpty { productEntitlements },
                verification = AppActorVerificationResult.VerifiedOnDevice,
            ),
            preservedQueued = true,
        )
    }

    private suspend fun <T> runLockedCollectingRejections(
        block: suspend () -> T,
    ): Pair<T, Set<String>> = pipelineMutex.withLock {
        drainRejectedAppUserIds.clear()
        try {
            val value = block()
            val rejected = if (drainRejectedAppUserIds.isEmpty()) emptySet() else drainRejectedAppUserIds.toSet()
            value to rejected
        } finally {
            drainRejectedAppUserIds.clear()
        }
    }

    private suspend fun notifyPermanentRejectionsIfNeeded(
        drained: AppActorCustomerInfo?,
        rejectedAppUserIds: Set<String>,
    ) {
        if (rejectedAppUserIds.isNotEmpty() && (drained == null || drained.isComputedOffline)) {
            onPermanentRejectionDrained?.invoke(rejectedAppUserIds)
        }
    }

    suspend fun drainReadyQueue(
        limit: Int = 20,
        notifyPermanentRejections: Boolean = true,
    ): AppActorCustomerInfo? {
        val (result, rejected) = runLockedCollectingRejections {
            receiptQueueDrainer.drainReadyQueueAssumingLocked(limit)
        }
        retryWakeScheduler.scheduleNextRetryWake(limit)
        if (notifyPermanentRejections) {
            notifyPermanentRejectionsIfNeeded(result, rejected)
        }
        return result
    }

    suspend fun drainAll(
        limit: Int = 20,
        notifyPermanentRejections: Boolean = true,
    ): AppActorCustomerInfo? {
        val (result, rejected) = runLockedCollectingRejections {
            receiptQueueDrainer.drainAllAssumingLocked(limit)
        }
        retryWakeScheduler.scheduleNextRetryWake(limit)
        if (notifyPermanentRejections) {
            notifyPermanentRejectionsIfNeeded(result, rejected)
        }
        return result
    }

    fun beginOsJobDrain() {
        retryWakeScheduler.beginOsJobDrain()
    }

    fun endOsJobDrain(reschedule: Boolean, limit: Int = 20) {
        retryWakeScheduler.endOsJobDrain(reschedule = reschedule, limit = limit)
    }

    suspend fun drainForScheduler(limit: Int = 20): Boolean {
        val (drained, rejected) = runLockedCollectingRejections {
            receiptQueueDrainer.drainAllAssumingLocked(limit)
        }
        drained?.let { onRetryWakeDrained?.invoke(it) }
        notifyPermanentRejectionsIfNeeded(drained, rejected)
        if (!headless) retryWakeScheduler.scheduleNextRetryWake(limit)
        return queueStore.snapshot().any { it.phase != AppActorReceiptQueuePhase.DeadLettered }
    }

    fun shutdown() {
        retryWakeScheduler.shutdown()
        if (!headless) AppActorRetryConfiguration.clear(configuration.applicationContext)
    }

    /**
     * Re-enqueues dead-lettered receipts whose product type has been resolved,
     * giving them a fresh retry cycle. Called once per session at startup so
     * that transient backend failures from a previous session get another chance
     * when conditions may have changed (network restored, backend fixed, etc.).
     */
    suspend fun retryDeadLetteredItems(
        limit: Int = 20,
    ): AppActorCustomerInfo? {
        val items = queueStore.consumeDeadLettered()
        if (items.isEmpty()) return null
        val now = dateProviderMillis()
        val revived = items.map { item ->
            item.withoutGuessedSubscriptionPlan().copy(
                // Older versions wrote a dead letter they finished on Play into the
                // posted ledger instead of flagging it.
                finishedOnDevice = item.finishedOnDevice || isPurchasePosted(item),
                deadLetteredAtMillis = item.deadLetterRetentionStartMillis,
                phase = AppActorReceiptQueuePhase.NeedsPost,
                retryCount = 0,
                nextRetryAtMillis = now,
                claimedAtMillis = null,
                lastUpdatedAtMillis = now,
                lastError = null,
                clientDeliverySource = if (item.clientDeliverySource != null) {
                    AppActorClientDeliverySource.QueueRetry.wireValue
                } else {
                    null
                },
            )
        }
        queueStore.upsertAll(revived)
        revived.forEach { item ->
            onPipelineEvent(
                AppActorReceiptPipelineEvent.RetryScheduled(
                    key = appActorPublicReceiptId(item.key),
                    productId = item.productId,
                    retryCount = 0,
                    nextRetryAtMillis = now,
                    errorCode = "launch_retry",
                    appUserId = item.appUserId,
                    orderId = item.orderId,
                )
            )
        }
        val (result, rejected) = runLockedCollectingRejections {
            receiptQueueDrainer.drainAllAssumingLocked(limit)
        }
        retryWakeScheduler.scheduleNextRetryWake(limit)
        notifyPermanentRejectionsIfNeeded(result, rejected)
        return result
    }

    private suspend fun enqueueAndProcess(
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

    private suspend fun finalizePostedPurchase(item: AppActorReceiptQueueItem): Boolean {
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
    private suspend fun resolveDeferredPurchaseCallbackIfNeeded(
        purchaseToken: String,
        receiptAppUserId: String,
        customerInfo: AppActorCustomerInfo,
        emitCallback: Boolean,
    ): AppActorCustomerInfo? {
        // Made under the anonymous id a logIn folded into the current user, so [customerInfo] is
        // the anonymous id's, or empty. As on iOS, the current user's is fetched fresh, so it
        // holds the purchase, and returned whether or not the purchase was deferred. Nothing is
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

    private fun resolvePurchaseUpdateContext(purchase: AppActorStorePurchase): PurchaseUpdateContext {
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
            )
        }

        return PurchaseUpdateContext(
            sourceIntent = SOURCE_INTENT_QUEUE,
            clientPurchaseContext = AppActorClientPurchaseContext.transactionUpdates(dateProviderMillis()),
        )
    }

    private fun consumePendingPurchaseUpdateContext(purchase: AppActorStorePurchase): PurchaseUpdateContext? {
        val (entry, now) = pendingPurchaseRegistry.takePendingEntryIfValid(purchase.purchaseToken)
            ?: return null
        return PurchaseUpdateContext(
            sourceIntent = SOURCE_INTENT_PURCHASE,
            clientPurchaseContext = AppActorClientPurchaseContext.fromPendingEntry(entry, observedAtMillis = now),
            appUserId = entry.appUserId,
        )
    }

    private suspend fun ensureProductEntitlements(
        refreshIfMissing: Boolean = true,
    ): Map<String, List<String>> {
        val existing = offeringsManager.currentProductEntitlements()
        if (existing.isNotEmpty() || !refreshIfMissing) {
            return existing
        }

        runCatching { offeringsManager.getOfferings(forceRefresh = false, reportExposure = false) }
        return offeringsManager.currentProductEntitlements()
    }

    private suspend fun normalizePurchaseForPosting(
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

    private suspend fun normalizeQueueItemForPosting(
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

    // A purchase queued under an id the backend rejects (e.g. "null", stored by older versions)
    // was made signed out, so it can only be credited to the signed-out user, anonymous now.
    private fun AppActorReceiptQueueItem.withCreditableAppUserId(): AppActorReceiptQueueItem {
        if (AppActorValidation.isValidAppUserId(appUserId)) return this
        val anonymousAppUserId = identityStore.currentAppUserId?.takeIf(::isAnonymousAppUserId) ?: return this
        return copy(appUserId = anonymousAppUserId)
    }

    private suspend fun resolveUnknownOneTimePurchase(
        purchase: AppActorStorePurchase,
        productEntitlements: Map<String, List<String>>,
    ): AppActorStorePurchase? {
        val resolvedType = resolveKnownOneTimeProductType(
            productId = purchase.productId,
            productEntitlements = productEntitlements,
        ) ?: return null

        return purchase.copy(productType = resolvedType)
    }

    private fun resolveKnownOneTimeProductType(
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

    private fun makeQueueItem(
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
            placement = clientPurchaseContext?.placement.normalizePlacement(),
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
        )
    }

    private fun isPurchasePosted(item: AppActorReceiptQueueItem): Boolean {
        if (postedLedgerStore.isPosted(postedLedgerKey(item))) return true
        if (!isLegacyKeyedQueueItem(item)) return false
        return postedLedgerStore.isPosted(postedLedgerKey(item, legacyQueueKey(item)))
    }

    private fun markPurchasePosted(item: AppActorReceiptQueueItem) {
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

    private fun queueItemForIncomingPurchase(item: AppActorReceiptQueueItem): AppActorReceiptQueueItem {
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

    private fun representsSameQueuedEconomicEvent(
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

    private fun queuedEconomicRevision(item: AppActorReceiptQueueItem): String? {
        return item.orderId
            ?.takeIf { it.isNotBlank() }
            ?.let { "orderId=$it" }
            ?: item.purchaseTime
                .takeIf { it.isNotBlank() }
                ?.let { "purchaseTime=$it" }
    }

    private fun legacyQueueKey(item: AppActorReceiptQueueItem): String {
        return AppActorReceiptQueueItem.makeKey(
            purchaseToken = item.purchaseToken,
            productId = item.productId,
            basePlanId = item.basePlanId,
        )
    }

    private fun isLegacyKeyedQueueItem(item: AppActorReceiptQueueItem): Boolean {
        return item.key == legacyQueueKey(item)
    }

    private fun postedLedgerKey(item: AppActorReceiptQueueItem, key: String = item.keyFromFields()): String =
        "${item.appUserId}:$key"

    sealed interface ReceiptPipelineStatus {
        val requestId: String?

        data class Success(
            override val requestId: String?,
            val acknowledgePurchase: Boolean,
            val consumePurchase: Boolean,
        ) : ReceiptPipelineStatus

        data class RetryableError(
            override val requestId: String?,
            val errorCode: String?,
            val errorMessage: String?,
            val retryAfterSeconds: Double?,
        ) : ReceiptPipelineStatus

        data class PermanentError(
            override val requestId: String?,
            val errorCode: String?,
            val errorMessage: String?,
            val acknowledgePurchase: Boolean = false,
            val consumePurchase: Boolean = false,
        ) : ReceiptPipelineStatus
    }

    private companion object {
        const val FOREGROUND_PURCHASE_CANCELLATION_GRACE_MILLIS: Long = 30 * 1_000L // 30 seconds
        const val SOURCE_INTENT_PURCHASE = "purchase"
        const val SOURCE_INTENT_QUEUE = "queue"
    }
}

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

private fun AppActorStorePurchase.toPurchaseInfo(
    configuration: AppActorConfiguration,
): AppActorPurchaseInfo {
    return AppActorPurchaseInfo(
        store = AppActorStore.PlayStore,
        productId = productId,
        transactionId = orderId ?: purchaseToken,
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

private fun googleReceiptIdempotencyKey(productId: String, basePlanId: String?, purchaseToken: String): String =
    "google:$productId:${basePlanId.orEmpty()}:$purchaseToken"

private fun AppActorReceiptQueueItem.keyFromFields(): String = AppActorReceiptQueueItem.makeKey(
    purchaseToken = purchaseToken,
    productId = productId,
    basePlanId = basePlanId,
    orderId = orderId,
    purchaseTime = purchaseTime,
)

// Older versions labelled a subscription seen outside the purchase flow with a base plan guessed
// from the catalog, which the backend rejects when it is wrong. The backend accepts a subscription
// without one and reads it from Google, so a revived subscription is posted without it, under the
// key a base-plan-less sighting of the same purchase gets.
private fun AppActorReceiptQueueItem.withoutGuessedSubscriptionPlan(): AppActorReceiptQueueItem {
    if (productType != AppActorProductType.Subscription.wireValue || basePlanId == null) return this
    val planless = copy(basePlanId = null, offerId = null, priceAmountMicros = null, currencyCode = null)
    return planless.copy(
        key = planless.keyFromFields(),
        idempotencyKey = googleReceiptIdempotencyKey(productId, basePlanId = null, purchaseToken = purchaseToken),
    )
}
