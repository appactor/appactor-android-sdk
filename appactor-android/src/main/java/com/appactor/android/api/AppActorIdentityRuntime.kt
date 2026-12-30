package com.appactor.android.api

import android.app.Application
import com.appactor.android.pipeline.AppActorRetryConfiguration
import com.appactor.android.backend.client.AppActorBackendException
import com.appactor.android.backend.client.AppActorResponseSignatureVerifier
import com.appactor.android.internal.runtime.AppActorOperationSnapshot
import com.appactor.android.internal.runtime.throwIfCancellation
import com.appactor.android.internal.runtime.AppActorRuntimeState
import com.appactor.android.internal.logging.AppActorLogger
import com.appactor.android.managers.RECEIPT_FLUSH_TIMEOUT_MS
import com.appactor.android.models.AppActorCustomerInfo
import com.appactor.android.models.AppActorDiagnosticsDataSource
import com.appactor.android.models.AppActorError
import com.appactor.android.models.AppActorValidation
import com.appactor.android.pipeline.AppActorPurchaseUpdateProcessingResult
import com.appactor.android.storage.isAnonymousAppUserId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.withLock

// The wipe must finish even when the caller is cancelled.
internal suspend fun AppActor.resetInternal(): Unit = withContext(NonCancellable + Dispatchers.IO) {
    val wipe = CompletableDeferred<Unit>()
    var earlierWipe: CompletableDeferred<Unit>? = null
    val currentRuntime = transitionMutex.withLock {
        stopHeadlessDrainLocked()
        headlessContext?.let(AppActorRetryConfiguration::clear)
        headlessContext = null
        bumpIdentityEpochLocked()
        identityTokenProviderRef.set(null)
        // Under the lock configureSync and the callback setters take too, so none can observe
        // runtime == null && resetWipe == null or write the runtime back.
        val currentRuntime = synchronized(AppActor) {
            val active = runtime
            if (active != null) {
                runtime = null
                customerInfoStateFlow.value = AppActorCustomerInfo.empty
                resetWipe = wipe
            } else {
                earlierWipe = resetWipe
            }
            active
        } ?: return@withLock null
        currentRuntime.lifecycleCallbacks?.let { callbacks ->
            (currentRuntime.configuration.applicationContext as? Application)
                ?.unregisterActivityLifecycleCallbacks(callbacks)
        }
        currentRuntime
    }
    if (currentRuntime == null) {
        // A reset that finds nothing configured still returns only once an earlier one has
        // finished wiping, so a configure() after it is not skipped or wiped.
        earlierWipe?.await()
        return@withContext
    }

    try {
        val currentAppUserId = currentRuntime.identityStore.currentAppUserId
        currentRuntime.paymentProcessor.onDeferredPurchaseResolved = null
        currentRuntime.paymentProcessor.shutdown()
        currentRuntime.scope.cancel()
        currentRuntime.storeAdapter.shutdown()
        currentRuntime.scope.coroutineContext[Job]?.join()
        currentRuntime.priorHeadlessDrainJob?.cancelAndJoin()
        // A damaged store must not prevent the other stores from forgetting this user.
        var failure: Exception? = null
        suspend fun clearStore(clear: suspend () -> Unit) {
            try {
                clear()
            } catch (error: Exception) {
                if (failure == null) failure = error else failure?.addSuppressed(error)
            }
        }
        clearStore { currentRuntime.remoteConfigManager.clearCache(currentAppUserId) }
        clearStore { currentRuntime.attributesManager.clearQueue() }
        clearStore { currentRuntime.integrationContextManager.wipe() }
        clearStore { currentRuntime.identityStore.clearIdentity() }
        // The session's own stores reject later writes from operations still in flight.
        clearStore { currentRuntime.eTagManager.wipe() }
        clearStore { currentRuntime.receiptQueueStore.wipe() }
        clearStore { currentRuntime.postedLedgerStore.wipe() }
        clearStore { currentRuntime.paymentProcessor.wipePendingPurchases() }
        val resetApiKey = currentRuntime.configuration.apiKey
        notifyScreensResetListeners(resetApiKey, ::clearStore)
        clearStore { deleteScreensStorageForApiKey(currentRuntime.configuration.applicationContext, resetApiKey) }
        failure?.let { throw it }
    } catch (throwable: Throwable) {
        // A reset waiting on this one must not report a wipe that did not happen.
        wipe.completeExceptionally(throwable)
        throw throwable
    } finally {
        transitionMutex.withLock {
            synchronized(AppActor) {
                resetWipe = null
            }
        }
        wipe.complete(Unit)
    }
}

internal suspend fun AppActor.identifyInternal(): AppActorCustomerInfo {
    cancelStartupBeforeTransition()
    val (info, callback) = lockedTransition("Failed to identify.") {
        val currentRuntime = requireConfiguredRuntime()
        currentRuntime.priorHeadlessDrainJob?.join()
        bumpIdentityEpochLocked()
        val info = currentRuntime.customerManager.identify()
        persistCustomerInfoLocked(currentRuntime, info)
        info to publishCustomerInfoLocked(
            currentRuntime = currentRuntime,
            info = info,
            source = currentRuntime.customerManager.lastLoadSource(),
        )
    }
    deliverOnMain {
        callback?.invoke(info)
    }
    return info
}

internal suspend fun AppActor.logInInternal(newAppUserId: String?): AppActorCustomerInfo {
    cancelStartupBeforeTransition()
    val (info, callbacks, profileContextTarget) = lockedTransition("Failed to log in.") {
        val currentRuntime = requireConfiguredRuntime()
        val prefetchedIdentityToken = if (newAppUserId != null) {
            AppActorValidation.validateAppUserId(newAppUserId)
            null
        } else {
            val provider = identityTokenProviderRef.get()
                ?: throw AppActorError.InvalidConfiguration(
                    "logInWithIdentityToken() requires an identityTokenProvider."
                )
            val token = try {
                provider.getToken(forceRefresh = false)?.trim()?.takeIf { it.isNotEmpty() }
            } catch (throwable: Throwable) {
                throwIfCancellation(throwable)
                if (throwable is AppActorError || throwable is AppActorBackendException) throw throwable
                throw AppActorBackendException.Network(
                    description = "Identity token provider failed.",
                    throwable = throwable,
                )
            }
            token ?: throw AppActorError.InvalidConfiguration(
                "logInWithIdentityToken() requires a non-blank token from identityTokenProvider."
            )
        }
        currentRuntime.priorHeadlessDrainJob?.join()
        bumpIdentityEpochLocked()
        val currentAppUserId = currentRuntime.identityStore.currentAppUserId
            ?: currentRuntime.identityStore.ensureAppUserId()
        val callbacks = mutableListOf<Triple<((AppActorCustomerInfo) -> Unit)?, AppActorCustomerInfo, Long>>()
        var transitionResults = emptyList<AppActorPurchaseUpdateProcessingResult>()
        currentRuntime.paymentProcessor.beginIdentityTransition()
        val (info, targetAppUserId) = try {
            flushOutgoingUserAttributes(currentRuntime, currentAppUserId)
            currentRuntime.paymentProcessor.drainAll(notifyPermanentRejections = false)
            val isCurrentAnonymous = isAnonymousAppUserId(currentAppUserId)
            val info = currentRuntime.customerManager.logIn(
                currentAppUserId = currentAppUserId,
                newAppUserId = newAppUserId,
                prefetchedIdentityToken = prefetchedIdentityToken,
            )
            val source = currentRuntime.customerManager.lastLoadSource()
            val loginTargetUserId = currentRuntime.identityStore.currentAppUserId
                ?: info.appUserId
                ?: newAppUserId
                ?: currentAppUserId
            // Publish the committed identity even if a subsequent cache or queue write fails.
            callbacks += Triple(publishCustomerInfoLocked(currentRuntime, info, source), info, identityEpoch)
            // Only once the login has succeeded: move/reconcile queued writes from an
            // anonymous user into the target identity before any post-login flush runs.
            if (isCurrentAnonymous && loginTargetUserId != currentAppUserId) {
                currentRuntime.attributesManager.moveQueuedMutations(
                    fromAppUserId = currentAppUserId,
                    toAppUserId = loginTargetUserId,
                )
            }
            currentRuntime.integrationContextManager.onLogInTransition(
                previousAppUserId = currentAppUserId,
                newAppUserId = loginTargetUserId,
            )
            // A failed login leaves the user as they were, caches included.
            if (currentAppUserId != currentRuntime.identityStore.currentAppUserId) {
                currentRuntime.customerManager.clearCache(currentAppUserId)
            }
            for (userId in setOf(currentAppUserId, loginTargetUserId)) {
                currentRuntime.remoteConfigManager.clearCache(userId)
            }
            info to loginTargetUserId
        } finally {
            transitionResults = currentRuntime.paymentProcessor.endIdentityTransition()
        }
        transitionResults.forEach { result ->
            purchaseUpdatePublishCallbackIfCurrentLocked(currentRuntime, result)?.let(callbacks::add)
        }
        Triple(info, callbacks, currentRuntime to targetAppUserId)
    }
    callbacks.forEach { (callback, callbackInfo, epoch) ->
        deliverOnMainIfCurrent(profileContextTarget.first.sessionId, epoch) {
            callback?.invoke(callbackInfo)
        }
    }
    scheduleAutomaticProfileContextSyncAfterIdentityTransition(
        runtimeState = profileContextTarget.first,
        appUserId = profileContextTarget.second,
    )
    return info
}

internal suspend fun AppActor.logOutInternal() {
    cancelStartupBeforeTransition()
    val (callbacks, profileContextTarget, integrationLogout) = lockedTransition("Failed to log out.") {
        val currentRuntime = requireConfiguredRuntime()
        currentRuntime.priorHeadlessDrainJob?.join()
        bumpIdentityEpochLocked()
        val currentAppUserId = currentRuntime.identityStore.currentAppUserId
            ?: currentRuntime.identityStore.ensureAppUserId()
        if (isAnonymousAppUserId(currentAppUserId)) {
            throw AppActorError.InvalidConfiguration(
                "logOut() called on an anonymous user. Use logIn() to switch identity."
            )
        }

        var transitionResults = emptyList<AppActorPurchaseUpdateProcessingResult>()
        currentRuntime.paymentProcessor.beginIdentityTransition()
        val (callbacks, newAppUserId, logoutDispatch) = try {
            flushOutgoingUserAttributes(currentRuntime, currentAppUserId)
            currentRuntime.paymentProcessor.drainAll(notifyPermanentRejections = false)
            val logoutDispatch = try {
                currentRuntime.integrationContextManager.beginLogOut(currentAppUserId)
            } catch (throwable: Throwable) {
                throwIfCancellation(throwable)
                AppActorLogger.warn("Integration logout cleanup failed; continuing local logout.")
                null
            }
            currentRuntime.customerManager.clearCache(currentAppUserId)
            currentRuntime.remoteConfigManager.clearCache(currentAppUserId)
            val callbacks = mutableListOf<Triple<((AppActorCustomerInfo) -> Unit)?, AppActorCustomerInfo, Long>>()
            val newAppUserId = currentRuntime.identityStore.newAnonymousAppUserId()
            callbacks += Triple(
                publishCustomerInfoLocked(
                    currentRuntime,
                    AppActorCustomerInfo.empty,
                    AppActorDiagnosticsDataSource.Unknown,
                ),
                AppActorCustomerInfo.empty,
                identityEpoch,
            )
            Triple(callbacks, newAppUserId, logoutDispatch)
        } finally {
            transitionResults = currentRuntime.paymentProcessor.endIdentityTransition()
        }
        transitionResults.forEach { result ->
            purchaseUpdatePublishCallbackIfCurrentLocked(currentRuntime, result)?.let(callbacks::add)
        }
        Triple(callbacks, currentRuntime to newAppUserId, logoutDispatch)
    }
    integrationLogout?.let { dispatch ->
        withContext(Dispatchers.IO) {
            profileContextTarget.first.integrationContextManager.sendLogoutIfNeeded(dispatch)
        }
    }
    callbacks.forEach { (callback, info, epoch) ->
        deliverOnMainIfCurrent(profileContextTarget.first.sessionId, epoch) {
            callback?.invoke(info)
        }
    }
    scheduleAutomaticProfileContextSyncAfterIdentityTransition(
        runtimeState = profileContextTarget.first,
        appUserId = profileContextTarget.second,
    )
}

/**
 * Flushes the outgoing user's attribute writes before an identity change without blocking the switch
 * (including when a flush is already running).
 */
internal suspend fun AppActor.flushOutgoingUserAttributes(
    currentRuntime: AppActorRuntimeState,
    appUserId: String,
) {
    flushAttributesBestEffort("before the identity change") {
        withTimeoutOrNull(RECEIPT_FLUSH_TIMEOUT_MS) {
            currentRuntime.attributesManager.flushPending(appUserId, waitForRunningFlush = false)
        }
    }
}

/** Runs an attribute flush whose failure only leaves the writes queued for a later flush. */
internal suspend fun AppActor.flushAttributesBestEffort(
    occasion: String,
    flush: suspend () -> Unit,
) {
    try {
        flush()
    } catch (throwable: Throwable) {
        throwIfCancellation(throwable)
        AppActorLogger.warn("Attribute flush $occasion failed; the writes stay queued: ${throwable.message}")
    }
}

internal suspend fun AppActor.setReservedString(
    key: String,
    value: String?,
) {
    executeWrite { snapshot ->
        snapshot.runtime.attributesManager.setReservedString(
            appUserId = snapshot.appUserId,
            key = key,
            value = value,
        )
    }
}

internal fun AppActor.scheduleAutomaticProfileContextSyncAfterIdentityTransition(
    runtimeState: AppActorRuntimeState,
    appUserId: String,
) {
    runtimeState.scope.launch {
        val shouldSync = synchronized(AppActor) {
            runtime?.sessionId == runtimeState.sessionId &&
                runtimeState.identityStore.currentAppUserId == appUserId
        }
        if (!shouldSync) return@launch

        try {
            runtimeState.attributesManager.collectAutomaticProfileContext(appUserId)
        } catch (throwable: Throwable) {
            if (throwable is CancellationException) {
                AppActorLogger.debug("Automatic profile context sync was cancelled after identity transition.")
                return@launch
            }
            AppActorLogger.warn(
                "Automatic profile context sync failed after identity transition; continuing without blocking identity transition."
            )
        }
    }
}

internal fun AppActor.requireConfiguredRuntime(): AppActorRuntimeState {
    return currentRuntimeSnapshot() ?: throw AppActorError.NotConfigured
}

internal fun AppActor.currentRuntimeSnapshot(): AppActorRuntimeState? = synchronized(this) { runtime }

internal fun AppActor.cancelStartupBeforeTransition() {
    currentRuntimeSnapshot()?.bootstrapCompletionJob?.cancel()
}

internal suspend fun AppActor.captureOperationSnapshotInternal(
    resolveAppUserId: Boolean,
    awaitBootstrapCompletion: Boolean = false,
): AppActorOperationSnapshot {
    val currentRuntime = currentRuntimeSnapshot()
    currentRuntime?.priorHeadlessDrainJob?.join()
    if (awaitBootstrapCompletion && currentRuntime != null) {
        awaitStartupIfNeeded(currentRuntime)
    }
    return transitionMutex.withLock {
        val latestRuntime = requireConfiguredRuntime()
        val resolvedUserId = if (resolveAppUserId) {
            latestRuntime.identityStore.currentAppUserId?.takeIf { it.isNotBlank() }
                ?: latestRuntime.identityStore.ensureAppUserId()
        } else {
            latestRuntime.identityStore.currentAppUserId?.takeIf { it.isNotBlank() }
                ?: throw AppActorError.InvalidConfiguration("appUserId is not initialized.")
        }
        AppActorOperationSnapshot(
            runtime = latestRuntime,
            epoch = identityEpoch,
            appUserId = resolvedUserId,
        )
    }
}

internal suspend fun <T> AppActor.executeGuardedRead(
    resolveAppUserId: Boolean,
    operation: suspend (AppActorOperationSnapshot) -> T,
): T {
    var attempts = 0
    while (true) {
        val snapshot = captureOperationSnapshot(resolveAppUserId)
        val result = try {
            withContext(Dispatchers.IO) { operation(snapshot) }
        } catch (throwable: Throwable) {
            // A caller cancelled itself is not re-run; a stale snapshot is retried only for
            // callers still active.
            currentCoroutineContext().ensureActive()
            val snapshotStillCurrent = isSnapshotCurrent(snapshot)
            if (attempts == 0 && !snapshotStillCurrent) {
                attempts += 1
                continue
            }
            if (!snapshotStillCurrent) {
                throw AppActorError.Network(
                    description = "State changed while performing the operation. Please retry.",
                )
            }
            throwIfCancellation(throwable)
            throw throwable.toPublicAppActorError()
        }
        if (isSnapshotCurrent(snapshot)) {
            return result
        }
        if (attempts > 0) {
            throw AppActorError.Network(
                description = "State changed while performing the operation. Please retry.",
            )
        }
        attempts += 1
    }
}

// A write goes to the user current when it starts. Unlike a read it is never re-run after an

// A write goes to the user current when it starts. Unlike a read it is never re-run after an
// identity change, which would copy that user's data onto the next one.
internal suspend fun <T> AppActor.executeWrite(operation: suspend (AppActorOperationSnapshot) -> T): T {
    val snapshot = captureOperationSnapshot(resolveAppUserId = true)
    return withContext(Dispatchers.IO) { operation(snapshot) }
}

// Keep store sync bound to the starting user without re-running after an identity switch.
internal suspend fun <T> AppActor.executeStoreSync(operation: suspend (AppActorOperationSnapshot) -> T): T =
    executeWrite { snapshot ->
        throwingPublicErrors("AppActor request failed.") {
            try {
                operation(snapshot)
            } catch (throwable: Throwable) {
                // A caller cancelled itself is not mapped. A reset() that cut the call short,
                // ending its Play or backend work with a cancellation or a shut-down error, is
                // NotConfigured.
                currentCoroutineContext().ensureActive()
                if (currentRuntimeSnapshot()?.sessionId != snapshot.runtime.sessionId) {
                    throw AppActorError.NotConfigured
                }
                throw throwable
            }
        }
    }

/**
 * Runs [block], turning what it throws into a public [AppActorError], as the Bridge and the
 * plugin already do; the SDK's internal exception types never reach the app.
 */
internal inline fun <T> throwingPublicErrors(defaultMessage: String, block: () -> T): T {
    return try {
        block()
    } catch (throwable: Throwable) {
        throwIfCancellation(throwable)
        throw throwable.toPublicAppActorError(defaultMessage)
    }
}


/** An identity transition, under transitionMutex, whose failure reaches the app as a public error. */
internal suspend fun <T> AppActor.lockedTransition(defaultMessage: String, block: suspend () -> T): T =
    throwingPublicErrors(defaultMessage) {
        transitionMutex.withLock { withContext(Dispatchers.IO) { block() } }
    }

internal suspend fun AppActor.isSnapshotCurrent(snapshot: AppActorOperationSnapshot): Boolean {
    return transitionMutex.withLock { runtimeIfCurrentLocked(snapshot) != null }
}

internal fun AppActor.runtimeIfCurrentLocked(snapshot: AppActorOperationSnapshot): AppActorRuntimeState? =
    runtime?.takeIf { it.sessionId == snapshot.runtime.sessionId && identityEpoch == snapshot.epoch }

internal fun AppActor.isIdentitySnapshotCurrent(snapshot: AppActorOperationSnapshot): Boolean =
    synchronized(this) {
        runtimeIfCurrentLocked(snapshot)?.identityStore?.currentAppUserId == snapshot.appUserId
    }

// A drain or sync also finishes purchases other users left queued; their customer info must
// not reach this user's session.
internal fun AppActorRuntimeState.ownsCustomerInfo(info: AppActorCustomerInfo): Boolean {
    val infoAppUserId = info.appUserId?.takeIf { it.isNotBlank() } ?: return true
    return infoAppUserId == identityStore.currentAppUserId
}

internal suspend fun AppActor.persistLastRequestIdIfCurrent(
    snapshot: AppActorOperationSnapshot,
    requestId: String?,
): Boolean {
    return transitionMutex.withLock {
        val currentRuntime = runtimeIfCurrentLocked(snapshot) ?: return@withLock false
        currentRuntime.identityStore.setLastRequestId(requestId)
        true
    }
}


internal fun AppActor.bumpIdentityEpochLocked(): Long {
    identityEpoch += 1
    clearRedemptionRetryKeys()
    // A delivery queued before the change is dropped, so the listener is owed the next info.
    synchronized(this) {
        runtime = runtime?.copy(notifiedCustomerInfo = null)
    }
    return identityEpoch
}

internal fun AppActor.nextRuntimeSessionId(): Long = synchronized(this) {
    val sessionId = nextRuntimeSessionId
    nextRuntimeSessionId += 1
    sessionId
}

internal suspend fun AppActor.persistOfferingsSource(
    runtimeSessionId: Long,
    source: AppActorDiagnosticsDataSource?,
) {
    transitionMutex.withLock {
        // Under the lock the listener setters take too, so neither write loses the other.
        synchronized(this) {
            val currentRuntime = runtime ?: return@withLock
            if (currentRuntime.sessionId != runtimeSessionId) {
                return@withLock
            }
            runtime = currentRuntime.copy(
                lastOfferingsSource = source ?: currentRuntime.lastOfferingsSource,
            )
        }
    }
}

internal suspend fun AppActor.persistRemoteConfigSource(
    snapshot: AppActorOperationSnapshot,
    source: AppActorDiagnosticsDataSource?,
) {
    transitionMutex.withLock {
        synchronized(this) {
            val currentRuntime = runtimeIfCurrentLocked(snapshot) ?: return@withLock
            runtime = currentRuntime.copy(
                lastRemoteConfigSource = source ?: currentRuntime.lastRemoteConfigSource,
            )
        }
    }
}

internal fun Throwable.toPublicAppActorError(
    defaultMessage: String = "AppActor request failed.",
): AppActorError {
    return when (this) {
        is AppActorError -> this
        is AppActorBackendException.Network -> AppActorError.Network(description, throwable)
        is AppActorBackendException.Decoding -> AppActorError.Unknown(description, throwable)
        is AppActorBackendException.Signature -> when (result) {
            AppActorResponseSignatureVerifier.VerificationResult.SignatureMissing ->
                AppActorError.SignatureMissing(message ?: defaultMessage, this)
            AppActorResponseSignatureVerifier.VerificationResult.TimestampOutOfRange ->
                AppActorError.SignatureTimestampOutOfRange(message ?: defaultMessage, this)
            AppActorResponseSignatureVerifier.VerificationResult.NonceMismatch ->
                AppActorError.NonceMismatch(message ?: defaultMessage, this)
            AppActorResponseSignatureVerifier.VerificationResult.IntermediateCertInvalid ->
                AppActorError.IntermediateCertInvalid(message ?: defaultMessage, this)
            AppActorResponseSignatureVerifier.VerificationResult.IntermediateKeyExpired ->
                AppActorError.IntermediateKeyExpired(message ?: defaultMessage, this)
            else -> AppActorError.SignatureVerificationFailed(message ?: defaultMessage, this)
        }
        is AppActorBackendException.CustomerNotFound -> AppActorError.CustomerNotFound(
            appUserId = appUserId,
            description = message ?: defaultMessage,
            requestId = requestId,
        )
        is AppActorBackendException.Http -> {
            if (statusCode >= 500 || statusCode == 429) {
                AppActorError.Server(
                    description = message ?: defaultMessage,
                    statusCode = statusCode,
                    scope = error?.scope,
                    retryAfterSeconds = retryAfterSeconds,
                    throwable = this,
                )
            } else {
                AppActorError.Unknown(message ?: defaultMessage, this)
            }
        }

        is IllegalArgumentException -> AppActorError.InvalidConfiguration(message ?: defaultMessage)
        else -> AppActorError.Unknown(message ?: defaultMessage, this)
    }
}
