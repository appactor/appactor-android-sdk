package com.appactor.android.pipeline

import android.app.Activity
import java.lang.ref.WeakReference
import com.appactor.android.backend.client.AppActorBackendClient
import com.appactor.android.internal.runtime.appActorBackgroundScope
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
import com.appactor.android.models.AppActorError
import com.appactor.android.models.AppActorPackage
import com.appactor.android.models.AppActorProductType
import com.appactor.android.models.AppActorPurchaseResult
import com.appactor.android.models.AppActorReceiptPipelineEvent
import com.appactor.android.models.AppActorScreenContext
import com.appactor.android.models.AppActorSubscriptionReplacementMode
import com.appactor.android.models.AppActorStore
import com.appactor.android.models.AppActorValidation
import com.appactor.android.models.toResolvedPurchaseTarget
import com.appactor.android.storage.AppActorIdentityStore
import com.appactor.android.storage.isAnonymousAppUserId
import com.appactor.android.storage.isCurrentUsersPurchase
import com.appactor.android.storage.AppActorPlaySnapshotStore
import com.appactor.android.storage.AppActorPostedLedgerStore
import com.appactor.android.storage.AppActorReceiptQueueItem
import com.appactor.android.storage.AppActorReceiptQueuePhase
import com.appactor.android.storage.AppActorReceiptQueueStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import com.appactor.android.models.appActorPublicReceiptId

internal data class AppActorPurchaseUpdateProcessingResult(
    val customerInfo: AppActorCustomerInfo?,
    val appUserId: String,
)

internal data class AppActorQueuedReconciliationResult(
    val customerInfo: AppActorCustomerInfo,
    val preservedQueued: Boolean,
)

internal class AppActorPaymentProcessor(
    internal val configuration: AppActorConfiguration,
    internal val backendClient: AppActorBackendClient,
    internal val storeAdapter: AppActorStoreAdapter,
    internal val queueStore: AppActorReceiptQueueStore,
    internal val postedLedgerStore: AppActorPostedLedgerStore,
    internal val customerManager: AppActorCustomerManager,
    internal val identityStore: AppActorIdentityStore,
    internal val offeringsManager: AppActorOfferingsManager,
    internal val offlineProductCatalogStore: AppActorOfflineProductCatalogStore,
    internal val packageName: String,
    internal val onPipelineEvent: (AppActorReceiptPipelineEvent) -> Unit = {},
    internal val dateProviderMillis: () -> Long = { System.currentTimeMillis() },
    private val backgroundScope: CoroutineScope = appActorBackgroundScope(),
    private val headless: Boolean = false,
    beforeReceipt: suspend (String) -> Unit = {},
    internal val integrationInstallIdProvider: () -> String? = { null },
    private val priorHeadlessDrainJob: Job? = null,
) {

    private val purchaseMutex = Mutex()
    // Keep receipt reconciliation single-flight so purchase updates, startup sync,
    // restore, and foreground drains can't race each other.
    internal val pipelineMutex = Mutex()
    // Owns pending-purchase token persistence + recent-foreground-purchase
    // markers. The maps inside are ConcurrentHashMaps (no extra lock); its
    // methods are synchronous and lock-free, so they're safe to call while
    // holding pipelineMutex.
    internal val pendingPurchaseRegistry = AppActorPendingPurchaseRegistry(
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
    internal val drainRejectedAppUserIds = linkedSetOf<String>()

    // Identity transition buffering — prevents wrong-user attribution
    // when purchases arrive between drainAll() and identity switch. The
    // collaborator owns its own dedicated transitionMutex + buffer state.
    private val identityTransitionBuffer = AppActorIdentityTransitionBuffer(
        identityStore = identityStore,
    )

    // Schedules background receipt retries under the pipeline mutex.
    private val retryWakeScheduler: AppActorRetryWakeScheduler = AppActorRetryWakeScheduler(
        queueStore = queueStore,
        backgroundScope = backgroundScope,
        dateProviderMillis = dateProviderMillis,
        activeRateLimitCooldown = { nowMillis -> receiptQueueDrainer.activeRateLimitCooldown(nowMillis) },
        runDrainUnderPipelineLock = { limit ->
            priorHeadlessDrainJob?.join()
            val (drained, rejected) = runLockedCollectingRejections {
                receiptQueueDrainer.drainAllAssumingLocked(limit)
            }
            drained?.let { onRetryWakeDrained?.invoke(it) }
            notifyPermanentRejectionsIfNeeded(drained, rejected)
        },
        context = configuration.applicationContext.takeUnless { headless },
        priorHeadlessDrainJob = priorHeadlessDrainJob,
    )

    // Drains queued receipts under the caller-held pipeline mutex.
    internal val receiptQueueDrainer: AppActorReceiptQueueDrainer = AppActorReceiptQueueDrainer(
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

    // Plans restore and foreground purchase sync under the caller-held pipeline mutex.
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
        hasAnyPendingEntry = pendingPurchaseRegistry::hasAnyPendingEntry,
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
        oldPurchaseToken: String? = null,
        replacementMode: AppActorSubscriptionReplacementMode? = null,
        forceRefresh: Boolean = false,
        operationEpoch: Long? = null,
        screenContext: AppActorScreenContext? = null,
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
            val effectiveScreenContext = screenContext
                ?.takeUnless { it.environment.equals("preview", ignoreCase = true) }
                ?.let { ctx ->
                    if (ctx.packageKey.isNullOrBlank()) {
                        ctx.copy(packageKey = appActorPackage.lookupKey?.trim()?.takeIf { it.isNotEmpty() })
                    } else {
                        ctx
                    }
                }
            return purchaseWithTarget(
                activity = activity,
                target = appActorPackage.toResolvedPurchaseTarget(
                    appUserId = appUserId,
                    oldPurchaseToken = oldPurchaseToken,
                    replacementMode = replacementMode,
                ),
                appUserIdOverride = appUserId,
                forceRefresh = forceRefresh,
                operationEpoch = operationEpoch,
                screenContext = effectiveScreenContext,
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
        if (purchases.isEmpty()) return null
        priorHeadlessDrainJob?.join()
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
        priorHeadlessDrainJob?.join()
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
        forceRefresh: Boolean = false,
        operationEpoch: Long? = null,
        screenContext: AppActorScreenContext? = null,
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
            appUserId = appUserId,
            operationEpoch = operationEpoch,
            screenContext = screenContext,
        )
        var keepForegroundMarker = false
        pendingPurchaseRegistry.markForegroundPurchaseProduct(foregroundProductId, clientPurchaseContext = clientPurchaseContext)
        try {
            val targetActivity = activityRef.get()
                ?: throw AppActorError.PurchaseFailed("Activity is no longer available to launch purchase flow.")
            val launchResult = if (forceRefresh) {
                storeAdapter.launchPurchase(targetActivity, resolvedRequest, forceRefresh = true)
            } else {
                storeAdapter.launchPurchase(targetActivity, resolvedRequest)
            }
            return when (launchResult) {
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
	                    priorHeadlessDrainJob?.join()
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
	                                clientPurchaseContext = if (isPrimary) {
	                                    completedContext
	                                } else {
	                                    completedContext.copy(screenContext = null)
	                                },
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
                clientPurchaseContext = clientPurchaseContext.copy(
                    appUserId = null,
                    screenContext = null,
                ),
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
        priorHeadlessDrainJob?.join()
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
        priorHeadlessDrainJob?.join()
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
        priorHeadlessDrainJob?.join()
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

    suspend fun drainReadyQueue(
        limit: Int = 20,
        notifyPermanentRejections: Boolean = true,
    ): AppActorCustomerInfo? {
        priorHeadlessDrainJob?.join()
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
        priorHeadlessDrainJob?.join()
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
        priorHeadlessDrainJob?.join()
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

    /** Re-enqueues recoverable dead-lettered receipts for a fresh retry cycle. */
    suspend fun retryDeadLetteredItems(
        limit: Int = 20,
    ): AppActorCustomerInfo? {
        priorHeadlessDrainJob?.join()
        val items = queueStore.consumeDeadLettered()
        if (items.isEmpty()) return null
        val now = dateProviderMillis()
        val revived = items.map { item ->
            item.withoutGuessedSubscriptionPlan().copy(
                // Preserve completion state when already recorded in the posted ledger.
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

    internal companion object {
        const val FOREGROUND_PURCHASE_CANCELLATION_GRACE_MILLIS: Long = 30 * 1_000L // 30 seconds
        const val SOURCE_INTENT_PURCHASE = "purchase"
        const val SOURCE_INTENT_QUEUE = "queue"
    }

    // Reconciles queued receipts that belong to the signed-out or current user.
    internal suspend fun reconcileQueuedEntitlementsIfPending(
        serverInfo: AppActorCustomerInfo,
        appUserId: String,
        currentPublishedInfo: AppActorCustomerInfo,
    ): AppActorQueuedReconciliationResult = reconcileQueuedEntitlementsIfPendingInternal(
        serverInfo = serverInfo,
        appUserId = appUserId,
        currentPublishedInfo = currentPublishedInfo,
    )

    internal fun AppActorReceiptQueueItem.withCreditableAppUserId(): AppActorReceiptQueueItem {
        if (AppActorValidation.isValidAppUserId(appUserId)) return this
        val anonymousAppUserId = identityStore.currentAppUserId?.takeIf(::isAnonymousAppUserId) ?: return this
        return copy(appUserId = anonymousAppUserId)
    }
}
