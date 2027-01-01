package com.appactor.android.api

import android.content.Context
import com.appactor.android.pipeline.AppActorRetryConfiguration
import com.appactor.android.billing.AppActorStorePurchase
import com.appactor.android.internal.runtime.canSkipCustomerPoll
import com.appactor.android.internal.runtime.throwIfCancellation
import com.appactor.android.internal.runtime.AppActorLifecycleCoordinator
import com.appactor.android.internal.runtime.AppActorLifecycleCoordinatorHost
import com.appactor.android.internal.runtime.AppActorOperationSnapshot
import com.appactor.android.internal.runtime.debugAttributes
import com.appactor.android.internal.runtime.AppActorRuntimeState
import com.appactor.android.internal.runtime.AppActorStartupCoordinator
import com.appactor.android.internal.runtime.AppActorStartupCoordinatorHost
import com.appactor.android.internal.logging.AppActorLogger
import com.appactor.android.managers.normalizeAlpha2Country
import com.appactor.android.models.AppActorConfiguration
import com.appactor.android.models.AppActorCustomerInfo
import com.appactor.android.models.AppActorDebugCategory
import com.appactor.android.models.AppActorDiagnosticsDataSource
import com.appactor.android.models.AppActorIntegrationEnvironment
import com.appactor.android.models.AppActorOptions
import com.appactor.android.models.AppActorPlatformInfo
import com.appactor.android.models.toLegacyOptions
import com.appactor.android.pipeline.AppActorLifecycleSyncResult
import com.appactor.android.pipeline.AppActorPurchaseUpdateProcessingResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.withLock
import java.io.File

internal fun AppActor.createStartupCoordinator(): AppActorStartupCoordinator =
        AppActorStartupCoordinator(
            host = object : AppActorStartupCoordinatorHost {
                override suspend fun captureOperationSnapshot(
                    resolveAppUserId: Boolean,
                    awaitBootstrapCompletion: Boolean,
                ): AppActorOperationSnapshot {
                    return AppActor.captureOperationSnapshot(
                        resolveAppUserId = resolveAppUserId,
                        awaitBootstrapCompletion = awaitBootstrapCompletion,
                    )
                }

                override suspend fun syncCurrentPurchases(
                    snapshot: AppActorOperationSnapshot,
                ): AppActorCustomerInfo? {
                    return syncCurrentPurchasesWithSnapshot(snapshot).customerInfo
                }

                override suspend fun syncCurrentPurchasesWithSnapshot(
                    snapshot: AppActorOperationSnapshot,
                ): AppActorLifecycleSyncResult {
                    val result = snapshot.runtime.paymentProcessor.syncLifecyclePurchasesWithSnapshot(
                        isLaunch = true,
                        appUserIdOverride = snapshot.appUserId,
                    )
                    val synced = result.customerInfo ?: return result
                    val (reconciledInfo, _) = reconcileCustomerInfoWithQueuedPurchases(
                        snapshot = snapshot,
                        info = synced,
                        defaultSource = AppActorDiagnosticsDataSource.Network,
                        effectiveUserId = synced.appUserId?.takeIf { it.isNotBlank() } ?: snapshot.appUserId,
                    )
                    return result.copy(customerInfo = reconciledInfo)
                }

                override suspend fun retryDeadLetteredItems(
                    snapshot: AppActorOperationSnapshot,
                ): AppActorCustomerInfo? {
                    return snapshot.runtime.paymentProcessor.retryDeadLetteredItems()?.also {
                        snapshot.runtime.purchaseActivityGeneration.incrementAndGet()
                    }
                }

                override suspend fun prefetchOfferings(
                    runtimeState: AppActorRuntimeState,
                ): AppActorDiagnosticsDataSource? {
                    return runtimeState.offeringsManager.prefetchForBootstrap()
                }

                override suspend fun fetchCustomerInfo(
                    snapshot: AppActorOperationSnapshot,
                ): Pair<AppActorCustomerInfo, AppActorDiagnosticsDataSource?> {
                    val runtime = snapshot.runtime
                    val attributes = runtime.attributesManager
                    val launch = attributes.launchFor(snapshot.appUserId, snapshot.epoch)?.takeIf {
                        runtime.backendClient.supportsLaunchIdentify &&
                            runtime.integrationContextManager.freshlyMintedAnonymousAppUserId == it.user &&
                            runtime.receiptQueueStore.pendingCount() == 0 &&
                            runtime.receiptQueueStore.deadLetteredCount() == 0 &&
                            runtime.purchaseActivityGeneration.get() == 0L
                    }
                    val result = try {
                        AppActor.fetchAndReconcileCustomerInfoInternal(snapshot, launch = launch)
                    } catch (error: Exception) {
                        throwIfCancellation(error)
                        if (launch != null) attributes.recordLaunchFailure(launch, error.toPublicAppActorError())
                        throw error
                    }
                    if (launch != null && AppActor.isIdentitySnapshotCurrent(snapshot)) {
                        AppActor.flushAttributesBestEffort("after launch identify") {
                            attributes.acknowledgeLaunch(launch)
                        }
                    }
                    return result
                }

                override suspend fun persistCustomerInfoIfCurrent(
                    snapshot: AppActorOperationSnapshot,
                    info: AppActorCustomerInfo,
                ): Boolean {
                    return AppActor.persistCustomerInfoIfCurrent(snapshot, info)
                }

                override suspend fun publishCustomerInfoIfCurrent(
                    snapshot: AppActorOperationSnapshot,
                    info: AppActorCustomerInfo,
                    source: AppActorDiagnosticsDataSource?,
                ): Boolean {
                    return AppActor.publishCustomerInfoIfCurrent(snapshot, info, source)
                }

                override suspend fun seedOfflineCustomerInfoIfEmpty(
                    snapshot: AppActorOperationSnapshot,
                ): Boolean {
                    return AppActor.seedOfflineCustomerInfoIfEmpty(snapshot)
                }

                override suspend fun seedOfflineCustomerInfoIfEmpty(
                    snapshot: AppActorOperationSnapshot,
                    preloadedActivePurchases: List<AppActorStorePurchase>?,
                ): Boolean {
                    return AppActor.seedOfflineCustomerInfoIfEmpty(
                        snapshot = snapshot,
                        preloadedActivePurchases = preloadedActivePurchases,
                    )
                }

                override suspend fun recordBootstrapCustomerRefreshIfCurrent(
                    snapshot: AppActorOperationSnapshot,
                    info: AppActorCustomerInfo,
                    completedAtNanos: Long,
                ) {
                    AppActor.recordBootstrapCustomerRefreshIfCurrent(
                        snapshot = snapshot,
                        info = info,
                        completedAtNanos = completedAtNanos,
                    )
                }

                override suspend fun persistOfferingsSource(
                    runtimeSessionId: Long,
                    source: AppActorDiagnosticsDataSource?,
                ) {
                    AppActor.persistOfferingsSource(runtimeSessionId, source)
                }

                override suspend fun processPurchaseUpdates(
                    runtimeState: AppActorRuntimeState,
                    purchases: List<AppActorStorePurchase>,
                ): AppActorPurchaseUpdateProcessingResult? {
                    if (purchases.isNotEmpty()) {
                        runtimeState.purchaseActivityGeneration.incrementAndGet()
                    }
                    return runtimeState.paymentProcessor.processLivePurchaseUpdates(
                        purchases = purchases,
                    )?.also {
                        runtimeState.purchaseActivityGeneration.incrementAndGet()
                    }
                }

                override suspend fun publishPurchaseUpdateIfCurrent(
                    runtimeState: AppActorRuntimeState,
                    result: AppActorPurchaseUpdateProcessingResult,
                ): Boolean {
                    return AppActor.publishPurchaseUpdateIfCurrent(runtimeState.sessionId, result)
                }

                override fun deliverOnMain(block: () -> Unit) {
                    AppActor.deliverOnMain(block)
                }

                override fun emitDebugEvent(
                    runtimeSessionId: Long,
                    category: AppActorDebugCategory,
                    level: com.appactor.android.models.AppActorLogLevel,
                    name: String,
                    message: String,
                    requestId: String?,
                    attributes: Map<String, String>,
                ) {
                    AppActor.emitDebugEvent(
                        runtimeSessionId = runtimeSessionId,
                        category = category,
                        level = level,
                        name = name,
                        message = message,
                        requestId = requestId,
                        attributes = attributes,
                    )
                }
            }
        )

internal fun AppActor.createLifecycleCoordinator(): AppActorLifecycleCoordinator =
        AppActorLifecycleCoordinator(
            host = object : AppActorLifecycleCoordinatorHost {
                override fun currentRuntimeSnapshot(): AppActorRuntimeState? {
                    return AppActor.currentRuntimeSnapshot()
                }

                override suspend fun awaitStartupIfNeeded(runtimeState: AppActorRuntimeState) {
                    startupCoordinator.awaitStartupIfNeeded(runtimeState)
                }

                override suspend fun drainReceipts(runtimeState: AppActorRuntimeState) {
                    publishDrainedCustomerInfo(runtimeState.sessionId, runtimeState.paymentProcessor.drainAll())
                }

                override suspend fun flushPendingAttributes(runtimeState: AppActorRuntimeState) {
                    runtimeState.attributesManager.flushPendingForAllUsers()
                }

                override suspend fun syncPurchasesOnForeground(runtimeState: AppActorRuntimeState) {
                    AppActor.syncLifecyclePurchasesOnForeground(runtimeState)
                }

                override suspend fun refreshCustomerInfoIfNeeded(runtimeState: AppActorRuntimeState) {
                    AppActor.refreshCustomerInfoOnForeground(runtimeState)
                }

                override fun emitDebugEvent(
                    runtimeSessionId: Long,
                    category: AppActorDebugCategory,
                    level: com.appactor.android.models.AppActorLogLevel,
                    name: String,
                    message: String,
                    requestId: String?,
                    attributes: Map<String, String>,
                ) {
                    AppActor.emitDebugEvent(
                        runtimeSessionId = runtimeSessionId,
                        category = category,
                        level = level,
                        name = name,
                        message = message,
                        requestId = requestId,
                        attributes = attributes,
                    )
                }
            }
        )

@OptIn(com.appactor.android.spi.InternalAppActorScreensApi::class)
internal suspend fun AppActor.notifyScreensResetListeners(
    apiKey: String,
    clearStore: suspend (suspend () -> Unit) -> Unit,
) {
    val listeners = synchronized(screensResetListeners) {
        screensResetListeners.removeAll { it.get() == null }
        screensResetListeners.mapNotNull { it.get() }
    }
    listeners.forEach { listener ->
        clearStore { listener.onAppActorReset(apiKey) }
    }
}

internal fun AppActor.deleteScreensStorageForApiKey(context: Context, apiKey: String) {
    if (apiKey.isBlank()) return
    val digest = java.security.MessageDigest.getInstance("SHA-256")
        .digest(apiKey.toByteArray(Charsets.UTF_8))
    val hash = digest.joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
    val screensDir = File(context.noBackupFilesDir, "appactor/screens/$hash")
    if (screensDir.exists() && !screensDir.deleteRecursively()) {
        AppActorLogger.warn("Failed to delete screens storage directory during reset.")
    }
}

internal suspend fun AppActor.stopHeadlessDrainLocked() {
    // Only the worker owns the stores. Its cleanup never takes transitionMutex.
    val active = synchronized(this) {
        headlessDrain.also { headlessDrain = null }
    }
    active?.cancelAndJoin()
}

internal suspend fun AppActor.drainAfterProcessDeathInternal(
    context: Context,
    timeoutMillis: Long = HEADLESS_DRAIN_TIMEOUT_MS,
): Boolean = supervisorScope {
    // Register before starting I/O so configure/reset can always take over the queue.
    val worker = transitionMutex.withLock {
        val created = synchronized(AppActor) {
            if (resetWipe != null || runtime != null || headlessDrain != null) {
                null
            } else {
                headlessContext = context.applicationContext
                async(Dispatchers.IO, start = CoroutineStart.LAZY) {
                    withTimeoutOrNull(timeoutMillis) {
                        val config = AppActorRetryConfiguration.load(context) ?: return@withTimeoutOrNull false
                        // Purge any retired referrer/queue/corrupt files even if no receipts need draining.
                        com.appactor.android.storage.AppActorSharedPrefsIdentityStore(context, config.storageDirectory)
                        com.appactor.android.storage.AppActorSharedPrefsAttributeQueueStore(context, config.apiKey, config.storageDirectory)
                        val queue = com.appactor.android.storage.AppActorAtomicJsonReceiptQueueStore(context, config.storageDirectory)
                        if (queue.snapshot().none { it.phase != com.appactor.android.storage.AppActorReceiptQueuePhase.DeadLettered }) {
                            return@withTimeoutOrNull false
                        }
                        runtimeFactory.drainHeadless(config, queue)
                    } ?: true
                }.also { headlessDrain = it }
            }
        }
        created ?: return@supervisorScope false
    }
    try {
        worker.await()
    } catch (cancelled: CancellationException) {
        currentCoroutineContext().ensureActive()
        false // The SDK took over. Do not overwrite its retry schedule.
    } finally {
        withContext(NonCancellable) {
            worker.join()
            transitionMutex.withLock {
                synchronized(AppActor) {
                    if (headlessDrain === worker) headlessDrain = null
                }
            }
        }
    }
}

internal fun AppActor.configureSync(
    context: Context,
    apiKey: String,
    appUserId: String?,
    options: AppActorOptions,
    integrationEnvironment: AppActorIntegrationEnvironment?,
) {
    throwingPublicErrors("Failed to configure AppActor.") {
        synchronized(this) {
            if (resetWipe != null || runtime != null) return
            val configuration = AppActorConfiguration(
                context = context,
                apiKey = apiKey,
                appUserId = appUserId,
                options = options.toLegacyOptions(),
                integrationEnvironment = integrationEnvironment,
            )
            // Cancel without blocking the caller; startup and queue operations join before touching stores.
            val priorHeadlessDrain = headlessDrain?.also {
                it.cancel()
                headlessDrain = null
            }
            configureRuntimeLocked(
                configuration = configuration,
                priorHeadlessDrainJob = priorHeadlessDrain,
                persistRetryAsync = true,
            )
        }
    }
}

internal suspend fun AppActor.configureInternal(configuration: AppActorConfiguration) {
    if (synchronized(this) { resetWipe != null || runtime != null }) return
    stopHeadlessDrainLocked()
    val retryConfigGeneration = synchronized(this) {
        if (resetWipe != null || runtime != null) return
        configureRuntimeLocked(
            configuration = configuration,
            priorHeadlessDrainJob = null,
            persistRetryAsync = false,
        )
    }
    withContext(Dispatchers.IO) {
        runCatching { AppActorRetryConfiguration.saveIfGeneration(configuration, retryConfigGeneration) }.onFailure {
            AppActorRetryConfiguration.clearIfGeneration(configuration.applicationContext, retryConfigGeneration)
            AppActorLogger.warn("Could not persist receipt retry configuration")
        }
    }
}

private fun AppActor.configureRuntimeLocked(
    configuration: AppActorConfiguration,
    priorHeadlessDrainJob: Job?,
    persistRetryAsync: Boolean,
): Long {
    val configureStartNanos = System.nanoTime()
    bumpIdentityEpochLocked()
    configuration.options.identityTokenProvider?.let(identityTokenProviderRef::set)
    AppActorLogger.applyOverride(configuration.options.logLevel)
    val runtimeSessionId = nextRuntimeSessionId()
    var newRuntime = installRuntimeLocked(
        runtimeFactory.create(
            configuration = configuration,
            sessionId = runtimeSessionId,
            onPipelineEvent = { event -> publishReceiptPipelineEventInternal(runtimeSessionId, event) },
            priorHeadlessDrainJob = priorHeadlessDrainJob,
        ).copy(priorHeadlessDrainJob = priorHeadlessDrainJob),
    )
    val retryConfigGeneration = AppActorRetryConfiguration.markConfigured()
    if (persistRetryAsync) {
        newRuntime.scope.launch(Dispatchers.IO) {
            runCatching { AppActorRetryConfiguration.saveIfGeneration(configuration, retryConfigGeneration) }.onFailure {
                AppActorRetryConfiguration.clearIfGeneration(configuration.applicationContext, retryConfigGeneration)
                AppActorLogger.warn("Could not persist receipt retry configuration")
            }
        }
    }
    customerInfoStateFlow.value = newRuntime.lastCustomerInfo
    newRuntime.paymentProcessor.onRetryWakeDrained = { info -> publishDrainedCustomerInfo(runtimeSessionId, info) }
    newRuntime.paymentProcessor.onPermanentRejectionDrained = { rejectedAppUserIds ->
        reevaluateOfflineCustomerInfoAfterPermanentRejection(runtimeSessionId, rejectedAppUserIds)
    }
    val lifecycleCallbacks = lifecycleCoordinator.registerLifecycleCallbacksIfNeeded(newRuntime)
    if (lifecycleCallbacks != null) {
        newRuntime = installRuntimeLocked(newRuntime.copy(lifecycleCallbacks = lifecycleCallbacks))
    }
    emitDebugEvent(
        runtimeSessionId = runtimeSessionId,
        category = AppActorDebugCategory.Lifecycle,
        level = com.appactor.android.models.AppActorLogLevel.Info,
        name = "configured",
        message = "AppActor configured.",
        attributes = debugAttributes(
            "environment" to configuration.environment.name,
            "app_user_id" to newRuntime.identityStore.currentAppUserId,
            "platform_flavor" to configuration.options.platformInfo?.flavor,
            "platform_version" to configuration.options.platformInfo?.version,
        ),
    )

    val maskedSuffix = configuration.apiKey.takeIf { it.length >= 4 }?.takeLast(4).orEmpty()
    AppActorLogger.info("AppActor v${AppActor.sdkVersion} configured (key: ...$maskedSuffix)")
    val configureMs = maxOf(0L, (System.nanoTime() - configureStartNanos) / 1_000_000)

    val startupHandles = startupCoordinator.start(
        runtimeState = newRuntime,
        startupStartNanos = configureStartNanos,
        configureMs = configureMs,
    )
    val flushRuntime = installRuntimeLocked(
        newRuntime.copy(
            bootstrapCompletionJob = startupHandles.bootstrapCompletionJob,
            purchaseUpdatesJob = startupHandles.purchaseUpdatesJob,
        ),
    )
    flushRuntime.scope.launch {
        // After bootstrap, whose profile-context phase flushes the current user: run first,
        // this would hold that user's flush lock and hold the startup chain back.
        flushRuntime.bootstrapCompletionJob?.join()
        // Errors here (such as an invalid API key's 401) must not crash the host app.
        flushAttributesBestEffort("after configure") {
            flushRuntime.attributesManager.flushAfterBootstrap()
        }
    }
    return retryConfigGeneration
}

/**
 * Makes [newRuntime] current, with the listeners and fallback offerings as they are now. Under
 * the lock their setters take, so one set while configure() builds the runtime is not lost.
 */
internal fun AppActor.installRuntime(newRuntime: AppActorRuntimeState): AppActorRuntimeState =
    synchronized(this) { installRuntimeLocked(newRuntime) }

internal fun AppActor.installRuntimeLocked(newRuntime: AppActorRuntimeState): AppActorRuntimeState {
    fallbackOfferingsDTO?.let(newRuntime.offeringsManager::setFallbackOfferings)
    val callbacks = preconfiguredCallbacks
    val sessionId = newRuntime.sessionId
    newRuntime.paymentProcessor.onDeferredPurchaseResolved = callbacks.onDeferredPurchaseResolved?.let { callback ->
        { productId, customerInfo ->
            deliverOnMainIfCurrent(sessionId) {
                callback(productId, customerInfo)
            }
        }
    }
    return newRuntime.copy(
        onCustomerInfoChanged = callbacks.onCustomerInfoChanged,
        onReceiptPipelineEvent = callbacks.onReceiptPipelineEvent,
        onDeferredPurchaseResolved = callbacks.onDeferredPurchaseResolved,
        // A new listener hasn't had any info yet.
        notifiedCustomerInfo = newRuntime.notifiedCustomerInfo
            .takeIf { callbacks.onCustomerInfoChanged === newRuntime.onCustomerInfoChanged },
    ).also { runtime = it }
}

internal suspend fun AppActor.syncLifecyclePurchasesOnForeground(runtimeState: AppActorRuntimeState) {
    val snapshot = captureOperationSnapshot(
        resolveAppUserId = true,
        awaitBootstrapCompletion = false,
    )
    if (snapshot.runtime.sessionId != runtimeState.sessionId) return
    val synced = snapshot.runtime.paymentProcessor.syncLifecyclePurchases(
        isLaunch = false,
        appUserIdOverride = snapshot.appUserId,
    )
    snapshot.runtime.purchaseActivityGeneration.incrementAndGet()
    if (synced == null) return
    val (reconciledInfo, reconciledSource) = reconcileCustomerInfoWithQueuedPurchases(
        snapshot = snapshot,
        info = synced,
        defaultSource = AppActorDiagnosticsDataSource.Network,
        effectiveUserId = synced.appUserId?.takeIf { it.isNotBlank() } ?: snapshot.appUserId,
    )
    if (persistCustomerInfoIfCurrent(snapshot, reconciledInfo)) {
        publishCustomerInfoIfCurrent(
            snapshot = snapshot,
            info = reconciledInfo,
            source = reconciledSource,
        )
    }
}

internal suspend fun AppActor.refreshCustomerInfoOnForeground(runtimeState: AppActorRuntimeState) {
    executeGuardedRead(resolveAppUserId = true) { snapshot ->
        if (snapshot.runtime.sessionId != runtimeState.sessionId) {
            return@executeGuardedRead null
        }
        if (snapshot.runtime.canSkipCustomerPoll(snapshot.appUserId)) {
            return@executeGuardedRead null
        }
        val fetchGeneration = snapshot.runtime.customerManager.currentGeneration(snapshot.appUserId)
        val (info, source) = fetchAndReconcileCustomerInfo(
            snapshot = snapshot,
            forceRefresh = false,
            allowOfflineFallbackOnTransientError = false,
        )
        publishAndResolveCustomerInfoIfCurrent(
            snapshot = snapshot,
            info = info,
            source = source,
            expectedCustomerGeneration = fetchGeneration,
        )
    }
}

internal suspend fun AppActor.awaitStartupIfNeeded(currentRuntime: AppActorRuntimeState) {
    startupCoordinator.awaitStartupIfNeeded(currentRuntime)
}

internal fun AppActor.emitDebugEvent(
    runtimeSessionId: Long,
    category: AppActorDebugCategory,
    level: com.appactor.android.models.AppActorLogLevel,
    name: String,
    message: String,
    requestId: String? = null,
    attributes: Map<String, String> = emptyMap(),
) {
    val formattedMessage = synchronized(this) {
        val currentRuntime = runtime ?: return
        if (currentRuntime.sessionId != runtimeSessionId) {
            return
        }
        buildDebugEventMessage(
            name = name,
            message = message,
            requestId = requestId,
            attributes = attributes,
        )
    }
    AppActorLogger.log(
        level = level,
        category = category.name,
        message = formattedMessage,
    )
}

internal fun AppActor.buildDebugEventMessage(
    name: String,
    message: String,
    requestId: String?,
    attributes: Map<String, String>,
): String {
    return buildString {
        append(name)
        append(": ")
        append(message)
        requestId?.takeIf { it.isNotBlank() }?.let {
            append(" requestId=")
            append(it)
        }
        if (attributes.isNotEmpty()) {
            append(" attributes=")
            append(
                attributes.entries.joinToString(",") { (key, value) ->
                    "$key=${redactDebugAttribute(key, value)}"
                }
            )
        }
    }
}

internal fun AppActor.redactDebugAttribute(key: String, value: String): String {
    return if (key.contains("user_id", ignoreCase = true)) {
        "<redacted>"
    } else {
        value
    }
}

internal fun AppActor.platformDebugAttributes(platformInfo: AppActorPlatformInfo?): Map<String, String> {
    return debugAttributes(
        "platform_flavor" to platformInfo?.flavor,
        "platform_version" to platformInfo?.version,
    )
}

internal fun currentAppVersion(context: Context): String? {
    return runCatching {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName
    }.getOrNull()
}

// Backend requires an ISO alpha-2 country code, so a region like "419" is left out.
internal fun currentCountryCode(): String? {
    return runCatching { normalizeAlpha2Country(java.util.Locale.getDefault().country) }.getOrNull()
}
