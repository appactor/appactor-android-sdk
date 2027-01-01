package com.appactor.android.api
import com.appactor.android.billing.AppActorStorePurchase
import com.appactor.android.internal.runtime.AppActorBootstrapCustomerRefresh
import com.appactor.android.internal.runtime.AppActorOperationSnapshot
import com.appactor.android.internal.runtime.throwIfCancellation
import com.appactor.android.internal.runtime.AppActorRuntimeState
import com.appactor.android.managers.AppActorOfflineEntitlementSnapshot
import com.appactor.android.managers.shouldFallbackToCache
import com.appactor.android.models.AppActorCustomerInfo
import com.appactor.android.models.isSnapshotOlderThan
import com.appactor.android.models.AppActorDiagnosticsDataSource
import com.appactor.android.models.AppActorEntitlementInfo
import com.appactor.android.models.AppActorVerificationResult
import com.appactor.android.pipeline.AppActorOfflineCustomerInfoBuilder
import com.appactor.android.pipeline.AppActorPurchaseUpdateProcessingResult
import kotlinx.coroutines.sync.withLock

internal suspend fun AppActor.getCustomerInfoInternal(forceRefresh: Boolean = false): AppActorCustomerInfo {
    val initialRuntime = currentRuntimeSnapshot()
    if (!forceRefresh && initialRuntime != null) {
        val callStartedNanos = System.nanoTime()
        val startEpoch = synchronized(this) { identityEpoch }
        val currentUserId = initialRuntime.identityStore.currentAppUserId
        val awaitedActiveStartup = initialRuntime.bootstrapCompletionJob?.isCompleted == false
        val hasLocalCache = initialRuntime.lastCustomerInfo != AppActorCustomerInfo.empty ||
            (currentUserId != null && initialRuntime.customerManager.cachedInfo(currentUserId) != null)
        if (!hasLocalCache) {
            awaitStartupIfNeeded(initialRuntime)
            if (awaitedActiveStartup) {
                tryReuseFreshBootstrapCustomerRefresh(
                    initialRuntime = initialRuntime,
                    startEpoch = startEpoch,
                    initialUserId = currentUserId,
                    callStartedNanos = callStartedNanos,
                )?.let { return it }
            }
        }
    }
    return executeGuardedRead(resolveAppUserId = true) { snapshot ->
        val fetchGeneration = snapshot.runtime.customerManager.currentGeneration(snapshot.appUserId)
        val (info, source) = fetchAndReconcileCustomerInfo(
            snapshot = snapshot,
            forceRefresh = forceRefresh,
            allowOfflineFallbackOnTransientError = true,
        )
        publishAndResolveCustomerInfoIfCurrent(
            snapshot = snapshot,
            info = info,
            source = source,
            expectedCustomerGeneration = fetchGeneration,
        )
    }
}

internal suspend fun AppActor.tryReuseFreshBootstrapCustomerRefresh(
    initialRuntime: AppActorRuntimeState,
    startEpoch: Long,
    initialUserId: String?,
    callStartedNanos: Long,
): AppActorCustomerInfo? = transitionMutex.withLock {
    val latestRuntime = synchronized(AppActor) { runtime } ?: return@withLock null
    if (latestRuntime.sessionId != initialRuntime.sessionId) return@withLock null
    if (identityEpoch != startEpoch) return@withLock null
    val currentUser = latestRuntime.identityStore.currentAppUserId ?: return@withLock null
    if (initialUserId != null && currentUser != initialUserId) return@withLock null
    latestRuntime.attributesManager.failedLaunchFor(currentUser, startEpoch)?.let { throw it }
    val refresh = latestRuntime.lastBootstrapCustomerRefresh ?: return@withLock null
    if (refresh.appUserId != currentUser ||
        refresh.identityEpoch != startEpoch ||
        refresh.completedAtNanos < callStartedNanos
    ) {
        return@withLock null
    }
    if (refresh.customerInfo.isComputedOffline ||
        latestRuntime.lastCustomerInfo.isComputedOffline ||
        latestRuntime.lastCustomerInfo.appUserId != currentUser
    ) {
        return@withLock null
    }
    if (latestRuntime.receiptQueueStore.pendingCount() != 0) return@withLock null
    if (latestRuntime.customerCacheStore.load(currentUser)?.freshnessReset == true) return@withLock null
    latestRuntime.lastCustomerInfo
}

internal suspend fun AppActor.recordBootstrapCustomerRefreshIfCurrent(
    snapshot: AppActorOperationSnapshot,
    info: AppActorCustomerInfo,
    completedAtNanos: Long,
) {
    if (info.isComputedOffline || info.appUserId != snapshot.appUserId) return
    transitionMutex.withLock {
        synchronized(AppActor) {
            val latestRuntime = runtimeIfCurrentLocked(snapshot) ?: return@withLock
            if (latestRuntime.identityStore.currentAppUserId != snapshot.appUserId) return@withLock
            runtime = latestRuntime.copy(
                lastBootstrapCustomerRefresh = AppActorBootstrapCustomerRefresh(
                    appUserId = snapshot.appUserId,
                    identityEpoch = snapshot.epoch,
                    completedAtNanos = completedAtNanos,
                    customerInfo = info,
                ),
            )
        }
    }
}

internal suspend fun AppActor.fetchAndReconcileCustomerInfoInternal(
    snapshot: AppActorOperationSnapshot,
    forceRefresh: Boolean = false,
    allowOfflineFallbackOnTransientError: Boolean = false,
    launch: com.appactor.android.managers.LaunchProfile? = null,
): Pair<AppActorCustomerInfo, AppActorDiagnosticsDataSource?> {
    val (info, source) = try {
        snapshot.runtime.customerManager.getCustomerInfo(
            appUserId = snapshot.appUserId,
            forceRefresh = forceRefresh,
            launch = launch,
        ) to snapshot.runtime.customerManager.lastLoadSource()
    } catch (throwable: Throwable) {
        throwIfCancellation(throwable)
        if (!allowOfflineFallbackOnTransientError) throw throwable
        val error = throwable.toPublicAppActorError("Failed to fetch customer info.")
        if (!shouldFallbackToCache(error)) throw error
        val offlineSnapshot = snapshot.runtime.customerManager.offlineEntitlementSnapshot(snapshot.appUserId)
        // Only now, since the offline snapshot reads the cache while it is fresh: reset its
        // freshness so the staleness timer retries at once.
        snapshot.runtime.customerManager.resetFreshness(snapshot.appUserId)
        if (offlineSnapshot.offlineKeys.isEmpty()) throw error
        val baseCustomer = snapshot.runtime.lastCustomerInfo
        return buildOfflineCustomerInfo(
            appUserId = snapshot.appUserId,
            baseCustomer = baseCustomer,
            offlineSnapshot = offlineSnapshot,
            offlineBuilder = snapshot.runtime.paymentProcessor.offlineCustomerInfoBuilder,
        ) to AppActorDiagnosticsDataSource.Offline
    }

    return reconcileCustomerInfoWithQueuedPurchases(
        snapshot = snapshot,
        info = info,
        defaultSource = source,
    )
}

internal suspend fun AppActor.reconcileCustomerInfoWithQueuedPurchases(
    snapshot: AppActorOperationSnapshot,
    info: AppActorCustomerInfo,
    defaultSource: AppActorDiagnosticsDataSource?,
    effectiveUserId: String = snapshot.appUserId,
): Pair<AppActorCustomerInfo, AppActorDiagnosticsDataSource?> {
    if (!isSnapshotCurrent(snapshot)) return info to defaultSource
    val currentPublished = currentRuntimeSnapshot()
        ?.takeIf { it.sessionId == snapshot.runtime.sessionId }
        ?.lastCustomerInfo
        ?: AppActorCustomerInfo.empty
    val reconciled = snapshot.runtime.paymentProcessor.reconcileQueuedEntitlementsIfPending(
        serverInfo = info,
        appUserId = effectiveUserId,
        currentPublishedInfo = currentPublished,
    )
    if (reconciled.preservedQueued) {
        if (isSnapshotCurrent(snapshot)) {
            snapshot.runtime.customerManager.resetFreshness(effectiveUserId)
        }
        return reconciled.customerInfo to AppActorDiagnosticsDataSource.Offline
    }
    return info to defaultSource
}

internal fun AppActor.buildOfflineCustomerInfo(
    appUserId: String,
    baseCustomer: AppActorCustomerInfo,
    offlineSnapshot: AppActorOfflineEntitlementSnapshot,
    offlineBuilder: AppActorOfflineCustomerInfoBuilder,
): AppActorCustomerInfo {
    val updatedEntitlements = LinkedHashMap<String, AppActorEntitlementInfo>()
    baseCustomer.entitlements.forEach { (key, existing) ->
        if (key !in offlineSnapshot.offlineKeys) {
            updatedEntitlements[key] = existing.copy(isActive = false)
        }
    }
    offlineSnapshot.offlineKeys.forEach { key ->
        val activeBase = baseCustomer.entitlements[key]?.takeIf { it.isActive }
        val activeCached = offlineSnapshot.cachedCustomer?.entitlements?.get(key)?.takeIf { it.isActive }
        val activeExisting = when {
            activeBase != null && activeCached != null ->
                if (AppActorOfflineCustomerInfoBuilder.shouldReplaceActiveEntitlement(activeCached, activeBase)) {
                    activeCached
                } else {
                    activeBase
                }
            else -> activeBase ?: activeCached
        }
        val playPurchase = offlineSnapshot.playPurchasesByKey[key]
        if (playPurchase != null) {
            val candidate = offlineBuilder.buildEntitlementInfo(
                key = key,
                purchase = playPurchase,
                existingEntitlement = activeExisting,
            )
            val resolved = when {
                activeExisting == null -> candidate
                AppActorOfflineCustomerInfoBuilder.matchesActivePlayEntitlement(activeExisting, playPurchase) ->
                    if (AppActorOfflineCustomerInfoBuilder.shouldRefreshMatchingPlayEntitlement(
                            candidate = candidate,
                            existing = activeExisting,
                            purchase = playPurchase,
                        )
                    ) {
                        candidate
                    } else {
                        activeExisting
                    }
                AppActorOfflineCustomerInfoBuilder.shouldReplaceActiveEntitlement(candidate, activeExisting) -> candidate
                else -> activeExisting
            }
            updatedEntitlements[key] = resolved
        } else if (activeExisting != null) {
            updatedEntitlements[key] = activeExisting
        }
    }
    return AppActorCustomerInfo(
        entitlements = updatedEntitlements,
        subscriptions = baseCustomer.subscriptions,
        nonSubscriptions = baseCustomer.nonSubscriptions,
        consumableBalances = baseCustomer.consumableBalances,
        tokenBalance = baseCustomer.tokenBalance,
        snapshotDate = baseCustomer.snapshotDate,
        appUserId = appUserId,
        requestId = baseCustomer.requestId,
        requestDate = baseCustomer.requestDate,
        firstSeen = baseCustomer.firstSeen,
        lastSeen = baseCustomer.lastSeen,
        managementUrl = baseCustomer.managementUrl,
        duplicateSubscriptionStores = baseCustomer.duplicateSubscriptionStores,
        isComputedOffline = true,
        productEntitlements = baseCustomer.productEntitlements.ifEmpty { offlineSnapshot.productEntitlements },
        verification = AppActorVerificationResult.VerifiedOnDevice,
    )
}

/** Seeds initial offline entitlements from active Play purchases when no customer state is published yet. */
internal suspend fun AppActor.seedOfflineCustomerInfoIfEmptyInternal(
    snapshot: AppActorOperationSnapshot,
    preloadedActivePurchases: List<AppActorStorePurchase>? = null,
): Boolean {
    // Cheap pre-check to skip the Play Billing query when a value is already published.
    if ((currentRuntimeSnapshot()?.lastCustomerInfo ?: AppActorCustomerInfo.empty) != AppActorCustomerInfo.empty) {
        return false
    }
    val offlineSnapshot = snapshot.runtime.customerManager.offlineEntitlementSnapshot(
        appUserId = snapshot.appUserId,
        preloadedActivePurchases = preloadedActivePurchases,
    )
    if (offlineSnapshot.offlineKeys.isEmpty()) return false

    // Publish from an empty base, re-checking emptiness inside the publish lock (the same
    // lock the concurrent purchase-update publisher uses) so the seed never overwrites a
    // real value that landed while the Play Billing query above was in flight.
    val info = buildOfflineCustomerInfo(
        appUserId = snapshot.appUserId,
        baseCustomer = AppActorCustomerInfo.empty,
        offlineSnapshot = offlineSnapshot,
        offlineBuilder = snapshot.runtime.paymentProcessor.offlineCustomerInfoBuilder,
    )
    return publishCustomerInfoIfCurrent(
        snapshot = snapshot,
        info = info,
        source = AppActorDiagnosticsDataSource.Offline,
        guard = { it.lastCustomerInfo == AppActorCustomerInfo.empty },
    )
}

internal suspend fun AppActor.refreshCurrentUsersCustomerInfo(snapshot: AppActorOperationSnapshot): AppActorCustomerInfo {
    // The call before may have adopted a canonical id, so fetch for whoever is current now.
    val effectiveSnapshot = snapshot.copy(
        appUserId = snapshot.runtime.identityStore.currentAppUserId ?: snapshot.appUserId,
    )
    val fetchGeneration = effectiveSnapshot.runtime.customerManager.currentGeneration(effectiveSnapshot.appUserId)
    val (info, source) = fetchAndReconcileCustomerInfo(
        snapshot = effectiveSnapshot,
        forceRefresh = false,
        allowOfflineFallbackOnTransientError = false,
    )
    return publishAndResolveCustomerInfoIfCurrent(
        snapshot = effectiveSnapshot,
        info = info,
        source = source,
        expectedCustomerGeneration = fetchGeneration,
    )
}

internal suspend fun AppActor.reconcileAndPublishCustomerInfo(
    snapshot: AppActorOperationSnapshot,
    info: AppActorCustomerInfo,
    defaultSource: AppActorDiagnosticsDataSource,
): AppActorCustomerInfo {
    val effectiveUserId = info.appUserId?.takeIf { it.isNotBlank() } ?: snapshot.appUserId
    val effectiveSnapshot = snapshot.copy(appUserId = effectiveUserId)
    val (reconciledInfo, reconciledSource) = reconcileCustomerInfoWithQueuedPurchases(
        snapshot = effectiveSnapshot,
        info = info,
        defaultSource = defaultSource,
        effectiveUserId = effectiveUserId,
    )
    if (reconciledInfo.isComputedOffline && isSnapshotCurrent(effectiveSnapshot)) {
        snapshot.runtime.customerManager.resetFreshness(effectiveUserId)
    }
    return publishAndResolveCustomerInfoIfCurrent(
        snapshot = effectiveSnapshot,
        info = reconciledInfo,
        source = reconciledSource,
    )
}

internal fun AppActor.publishCustomerInfoLocked(
    currentRuntime: AppActorRuntimeState,
    info: AppActorCustomerInfo,
    source: AppActorDiagnosticsDataSource? = null,
    allowUndatedAtGeneration: Long? = null,
): ((AppActorCustomerInfo) -> Unit)? {
    return synchronized(this) {
        val latestRuntime = runtime
        if (latestRuntime?.sessionId != currentRuntime.sessionId) {
            return@synchronized null
        }
        val allowUndated = allowUndatedAtGeneration != null &&
            latestRuntime.customerInfoGeneration == allowUndatedAtGeneration &&
            info.snapshotDate == null &&
            info.requestDate == null
        if (!allowUndated && info.isSnapshotOlderThan(latestRuntime.lastCustomerInfo)) {
            return@synchronized null
        }
        // A 304 refresh returns the same info with only a new requestId: treat it as no
        // change so the flow keeps its value, and a listener that has already been called with
        // this info isn't called again; one that re-fetches would otherwise loop.
        val unchanged = latestRuntime.lastCustomerInfo.isSameInfoAs(info)
        // Recorded only for a listener that is there to be called.
        val listener = latestRuntime.onCustomerInfoChanged
            ?.takeUnless { latestRuntime.notifiedCustomerInfo?.isSameInfoAs(info) == true }
        runtime = latestRuntime.copy(
            lastCustomerInfo = if (unchanged) latestRuntime.lastCustomerInfo else info,
            lastCustomerInfoSource = source ?: latestRuntime.lastCustomerInfoSource,
            notifiedCustomerInfo = if (listener != null) info else latestRuntime.notifiedCustomerInfo,
            customerInfoGeneration = if (unchanged) {
                latestRuntime.customerInfoGeneration
            } else {
                latestRuntime.customerInfoGeneration + 1L
            },
        )
        if (!unchanged) {
            customerInfoStateFlow.value = info
        }
        listener
    }
}

internal fun AppActorCustomerInfo.isSameInfoAs(other: AppActorCustomerInfo): Boolean =
    copy(requestId = other.requestId) == other

internal suspend fun AppActor.persistCustomerInfoIfCurrent(
    snapshot: AppActorOperationSnapshot,
    info: AppActorCustomerInfo,
    guard: (AppActorRuntimeState) -> Boolean = { true },
): Boolean {
    return transitionMutex.withLock {
        val currentRuntime = runtimeIfCurrentLocked(snapshot)?.takeIf { it.ownsCustomerInfo(info) }
            ?: return@withLock false
        if (!guard(currentRuntime)) {
            return@withLock false
        }
        persistCustomerInfoLocked(currentRuntime, info)
        true
    }
}

// Customer info never moves the identity: logIn, identify and canonical-id adoption set it
// before their info arrives here.
internal fun AppActor.persistCustomerInfoLocked(
    currentRuntime: AppActorRuntimeState,
    info: AppActorCustomerInfo,
) {
    currentRuntime.identityStore.setLastRequestId(info.requestId)
    if (!info.isComputedOffline && info != AppActorCustomerInfo.empty) {
        info.appUserId?.let(currentRuntime.integrationContextManager::clearFreshlyMintedAnonymousUser)
    }
}

internal suspend fun AppActor.publishAndResolveCustomerInfoIfCurrent(
    snapshot: AppActorOperationSnapshot,
    info: AppActorCustomerInfo,
    source: AppActorDiagnosticsDataSource? = null,
    expectedCustomerGeneration: Long? = null,
): AppActorCustomerInfo {
    var callback: ((AppActorCustomerInfo) -> Unit)? = null
    val resolved = transitionMutex.withLock {
        val currentRuntime = runtimeIfCurrentLocked(snapshot)?.takeIf { it.ownsCustomerInfo(info) }
            ?: return@withLock info
        val preLatest = synchronized(AppActor) { runtime }
        if (expectedCustomerGeneration != null &&
            !currentRuntime.customerManager.isGenerationCurrent(snapshot.appUserId, expectedCustomerGeneration)
        ) {
            return@withLock preLatest?.takeIf { it.sessionId == currentRuntime.sessionId }?.lastCustomerInfo
                ?: currentRuntime.lastCustomerInfo
        }
        if (preLatest != null &&
            preLatest.sessionId == currentRuntime.sessionId &&
            info.isSnapshotOlderThan(preLatest.lastCustomerInfo)
        ) {
            return@withLock preLatest.lastCustomerInfo
        }
        persistCustomerInfoLocked(currentRuntime, info)
        callback = publishCustomerInfoLocked(currentRuntime, info, source)
        val postLatest = synchronized(AppActor) { runtime }
        if (postLatest != null &&
            postLatest.sessionId == currentRuntime.sessionId &&
            info.isSnapshotOlderThan(postLatest.lastCustomerInfo)
        ) {
            postLatest.lastCustomerInfo
        } else {
            info
        }
    }
    deliverOnMainIfCurrent(snapshot.runtime.sessionId, snapshot.epoch) {
        callback?.invoke(resolved)
    }
    return resolved
}

internal suspend fun AppActor.publishCustomerInfoIfCurrent(
    snapshot: AppActorOperationSnapshot,
    info: AppActorCustomerInfo,
    source: AppActorDiagnosticsDataSource? = null,
    guard: (AppActorRuntimeState) -> Boolean = { true },
    allowUndatedAtGeneration: Long? = null,
): Boolean {
    val callback = transitionMutex.withLock {
        val currentRuntime = runtimeIfCurrentLocked(snapshot)?.takeIf { it.ownsCustomerInfo(info) }
            ?: return@withLock null
        if (!guard(currentRuntime)) {
            return@withLock null
        }
        publishCustomerInfoLocked(
            currentRuntime = currentRuntime,
            info = info,
            source = source,
            allowUndatedAtGeneration = allowUndatedAtGeneration,
        )
    }
    deliverOnMainIfCurrent(snapshot.runtime.sessionId, snapshot.epoch) {
        callback?.invoke(info)
    }
    return callback != null
}

internal suspend fun AppActor.publishPurchaseUpdateIfCurrent(
    runtimeSessionId: Long,
    result: AppActorPurchaseUpdateProcessingResult,
    source: AppActorDiagnosticsDataSource = AppActorDiagnosticsDataSource.Network,
): Boolean {
    val rawInfo = result.customerInfo ?: return false
    val preSnapshot = synchronized(this) {
        val currentRuntime = runtime ?: return@synchronized null
        if (currentRuntime.sessionId != runtimeSessionId) return@synchronized null
        val currentAppUserId = currentRuntime.identityStore.currentAppUserId ?: return@synchronized null
        val infoAppUserId = rawInfo.appUserId?.takeIf { it.isNotBlank() }
        if (currentAppUserId != result.appUserId || (infoAppUserId != null && infoAppUserId != result.appUserId)) {
            return@synchronized null
        }
        AppActorOperationSnapshot(
            runtime = currentRuntime,
            epoch = identityEpoch,
            appUserId = result.appUserId,
        )
    } ?: return false
    val (reconciledInfo, reconciledSource) = reconcileCustomerInfoWithQueuedPurchases(
        snapshot = preSnapshot,
        info = rawInfo,
        defaultSource = source,
        effectiveUserId = result.appUserId,
    )
    val reconciledResult = if (reconciledInfo === rawInfo) result else result.copy(customerInfo = reconciledInfo)
    val effectiveSource = reconciledSource ?: source
    val callbackAndInfo = transitionMutex.withLock {
        val currentRuntime = runtime ?: return@withLock null
        if (currentRuntime.sessionId != runtimeSessionId || identityEpoch != preSnapshot.epoch) {
            return@withLock null
        }
        purchaseUpdatePublishCallbackIfCurrentLocked(currentRuntime, reconciledResult, effectiveSource)
    } ?: return false
    val (callback, info, epoch) = callbackAndInfo
    deliverOnMainIfCurrent(runtimeSessionId, epoch) {
        callback?.invoke(info)
    }
    return callback != null
}

/**
 * Publishes what a background drain (the foreground or retry-wake one) got back for the current
 * user. It seeds the customer cache, so the next refresh would wait for that to go stale.
 */
internal suspend fun AppActor.publishDrainedCustomerInfo(
    runtimeSessionId: Long,
    info: AppActorCustomerInfo?,
) {
    val appUserId = info?.appUserId ?: return
    publishPurchaseUpdateIfCurrent(
        runtimeSessionId = runtimeSessionId,
        result = AppActorPurchaseUpdateProcessingResult(customerInfo = info, appUserId = appUserId),
    )
}

internal suspend fun AppActor.reevaluateOfflineCustomerInfoAfterPermanentRejection(
    runtimeSessionId: Long,
    rejectedAppUserIds: Set<String>,
) {
    if (rejectedAppUserIds.isEmpty()) return
    val (snapshot, currentPublished) = synchronized(this) {
        val currentRuntime = runtime ?: return
        if (currentRuntime.sessionId != runtimeSessionId) return
        val published = currentRuntime.lastCustomerInfo
        if (!published.isComputedOffline) return
        val currentUserId = currentRuntime.identityStore.currentAppUserId ?: return
        val foldedAnonymousId = currentRuntime.identityStore.foldedAppUser
            ?.takeIf { it.into == currentUserId }
            ?.anonymousId
        val affectsCurrentUser = currentUserId in rejectedAppUserIds ||
            (foldedAnonymousId != null && foldedAnonymousId in rejectedAppUserIds)
        if (!affectsCurrentUser) return
        AppActorOperationSnapshot(
            runtime = currentRuntime,
            epoch = identityEpoch,
            appUserId = currentUserId,
        ) to published
    }

    val cachedServer = snapshot.runtime.customerManager.cachedInfo(snapshot.appUserId)
    val baseServer = cachedServer ?: AppActorCustomerInfo.empty.copy(
        appUserId = snapshot.appUserId,
        productEntitlements = currentPublished.productEntitlements,
    )
    val reconciled = snapshot.runtime.paymentProcessor.reconcileQueuedEntitlementsIfPending(
        serverInfo = baseServer,
        appUserId = snapshot.appUserId,
        currentPublishedInfo = currentPublished,
    )
    val minSnapshotDate = listOfNotNull(
        currentPublished.snapshotDate,
        currentPublished.requestDate,
        java.time.Instant.ofEpochMilli(com.appactor.android.internal.AppActorClock.currentTimeMillis()),
    ).maxOrNull()
    val offlineBuilder = snapshot.runtime.paymentProcessor.offlineCustomerInfoBuilder
    val (updatedInfo, source) = if (reconciled.preservedQueued) {
        reconciled.customerInfo.copy(
            snapshotDate = listOfNotNull(reconciled.customerInfo.snapshotDate, minSnapshotDate).maxOrNull(),
        ) to AppActorDiagnosticsDataSource.Offline
    } else {
        val offlineSnapshot = snapshot.runtime.customerManager.offlineEntitlementSnapshot(snapshot.appUserId)
        when {
            offlineSnapshot.playPurchasesByKey.isNotEmpty() -> {
                val rebuilt = buildOfflineCustomerInfo(
                    appUserId = snapshot.appUserId,
                    baseCustomer = baseServer,
                    offlineSnapshot = offlineSnapshot,
                    offlineBuilder = offlineBuilder,
                )
                rebuilt.copy(
                    snapshotDate = listOfNotNull(rebuilt.snapshotDate, minSnapshotDate).maxOrNull(),
                ) to AppActorDiagnosticsDataSource.Offline
            }
            cachedServer != null -> cachedServer to AppActorDiagnosticsDataSource.Cache
            else -> {
                val revoked = buildOfflineCustomerInfo(
                    appUserId = snapshot.appUserId,
                    baseCustomer = currentPublished,
                    offlineSnapshot = offlineSnapshot,
                    offlineBuilder = offlineBuilder,
                )
                revoked.copy(
                    snapshotDate = listOfNotNull(revoked.snapshotDate, minSnapshotDate).maxOrNull(),
                ) to AppActorDiagnosticsDataSource.Offline
            }
        }
    }
    publishCustomerInfoIfCurrent(
        snapshot = snapshot,
        info = updatedInfo,
        source = source,
        guard = {
            it.lastCustomerInfo.isComputedOffline &&
                it.identityStore.currentAppUserId == snapshot.appUserId
        },
    )
}

internal fun AppActor.purchaseUpdatePublishCallbackIfCurrentLocked(
    currentRuntime: AppActorRuntimeState,
    result: AppActorPurchaseUpdateProcessingResult,
    source: AppActorDiagnosticsDataSource = AppActorDiagnosticsDataSource.Network,
): Triple<((AppActorCustomerInfo) -> Unit)?, AppActorCustomerInfo, Long>? {
    val info = result.customerInfo ?: return null
    val currentAppUserId = currentRuntime.identityStore.currentAppUserId
        ?: return null
    val infoAppUserId = info.appUserId?.takeIf { it.isNotBlank() }
    if (currentAppUserId != result.appUserId || (infoAppUserId != null && infoAppUserId != result.appUserId)) {
        return null
    }
    persistCustomerInfoLocked(currentRuntime, info)
    return Triple(publishCustomerInfoLocked(currentRuntime, info, source), info, identityEpoch)
}
