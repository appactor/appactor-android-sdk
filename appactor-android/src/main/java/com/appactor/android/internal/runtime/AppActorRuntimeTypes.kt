package com.appactor.android.internal.runtime

import com.appactor.android.api.AppActorLifecycleCallbacks
import com.appactor.android.backend.client.AppActorHttpBackendClient
import com.appactor.android.billing.AppActorStoreAdapter
import com.appactor.android.cache.AppActorCustomerCacheStore
import com.appactor.android.cache.AppActorETagManager
import com.appactor.android.cache.AppActorExperimentCacheStore
import com.appactor.android.cache.AppActorOfflineProductCatalogStore
import com.appactor.android.cache.AppActorOfferingsCacheStore
import com.appactor.android.cache.AppActorRemoteConfigsCacheStore
import com.appactor.android.internal.logging.AppActorLogger
import com.appactor.android.managers.AppActorCustomerManager
import com.appactor.android.managers.AppActorAttributesManager
import com.appactor.android.managers.AppActorExperimentManager
import com.appactor.android.managers.AppActorIntegrationContextManager
import com.appactor.android.managers.AppActorOfferingsManager
import com.appactor.android.managers.AppActorRemoteConfigManager
import com.appactor.android.models.AppActorConfiguration
import com.appactor.android.models.AppActorCustomerInfo
import com.appactor.android.models.AppActorDiagnosticsDataSource
import com.appactor.android.models.AppActorReceiptPipelineEvent
import com.appactor.android.pipeline.AppActorPaymentProcessor
import com.appactor.android.storage.AppActorIdentityStore
import com.appactor.android.storage.AppActorPostedLedgerStore
import com.appactor.android.storage.AppActorReceiptQueueStore
import com.appactor.android.models.AppActorError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.completeWith
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class AppActorBootstrapCustomerRefresh(
    val appUserId: String,
    val identityEpoch: Long,
    val completedAtNanos: Long,
    val customerInfo: AppActorCustomerInfo,
)

internal data class AppActorRuntimeState(
    val sessionId: Long,
    val configuration: AppActorConfiguration,
    val identityStore: AppActorIdentityStore,
    val eTagManager: AppActorETagManager,
    val backendClient: AppActorHttpBackendClient,
    val storeAdapter: AppActorStoreAdapter,
    val offeringsCacheStore: AppActorOfferingsCacheStore,
    val offlineProductCatalogStore: AppActorOfflineProductCatalogStore,
    val customerCacheStore: AppActorCustomerCacheStore,
    val receiptQueueStore: AppActorReceiptQueueStore,
    val postedLedgerStore: AppActorPostedLedgerStore,
    val offeringsManager: AppActorOfferingsManager,
    val customerManager: AppActorCustomerManager,
    val attributesManager: AppActorAttributesManager,
    val integrationContextManager: AppActorIntegrationContextManager,
    val paymentProcessor: AppActorPaymentProcessor,
    val scope: CoroutineScope,
    val bootstrapCompletionJob: kotlinx.coroutines.Job? = null,
    val purchaseUpdatesJob: kotlinx.coroutines.Job? = null,
    val lifecycleCallbacks: AppActorLifecycleCallbacks? = null,
    val remoteConfigManager: AppActorRemoteConfigManager,
    val experimentManager: AppActorExperimentManager,
    val onCustomerInfoChanged: ((AppActorCustomerInfo) -> Unit)? = null,
    val onReceiptPipelineEvent: ((AppActorReceiptPipelineEvent) -> Unit)? = null,
    val onDeferredPurchaseResolved: ((productId: String, customerInfo: AppActorCustomerInfo) -> Unit)? = null,
    val lastCustomerInfo: AppActorCustomerInfo = AppActorCustomerInfo.empty,
    val customerInfoGeneration: Long = 0L,
    // The last info handed to onCustomerInfoChanged since the identity last changed.
    val notifiedCustomerInfo: AppActorCustomerInfo? = null,
    val lastCustomerInfoSource: AppActorDiagnosticsDataSource? = null,
    val lastOfferingsSource: AppActorDiagnosticsDataSource? = null,
    val lastRemoteConfigSource: AppActorDiagnosticsDataSource? = null,
    val lastBootstrapCustomerRefresh: AppActorBootstrapCustomerRefresh? = null,
    val purchaseActivityGeneration: java.util.concurrent.atomic.AtomicLong = java.util.concurrent.atomic.AtomicLong(0L),
)

internal data class AppActorOperationSnapshot(
    val runtime: AppActorRuntimeState,
    val epoch: Long,
    val appUserId: String,
)

internal data class AppActorCallbackState(
    val onCustomerInfoChanged: ((AppActorCustomerInfo) -> Unit)? = null,
    val onReceiptPipelineEvent: ((AppActorReceiptPipelineEvent) -> Unit)? = null,
    val onDeferredPurchaseResolved: ((productId: String, customerInfo: AppActorCustomerInfo) -> Unit)? = null,
)

internal data class AppActorStartupHandles(
    val bootstrapCompletionJob: kotlinx.coroutines.Job? = null,
    val purchaseUpdatesJob: kotlinx.coroutines.Job? = null,
)

/**
 * Backstop for the SDK's own background scopes: an exception that escapes a launch is logged
 * instead of crashing the host app. Each launch should still catch what it expects.
 */
internal val appActorBackgroundExceptionHandler: CoroutineExceptionHandler =
    CoroutineExceptionHandler { _, throwable ->
        AppActorLogger.error("Unexpected error in an AppActor background task: $throwable", throwable)
    }

/**
 * Runs a fetch several callers share in this scope, runs [cleanup], then completes [request] with
 * the fetch's outcome. Not in the first caller's coroutine: that caller being cancelled would fail the
 * others, or answer the cancelled caller from a cache. Started ATOMIC so [request] completes even
 * when reset() cancelled the scope before the launch began; a cancelled scope fails it with
 * NotConfigured, since the callers awaiting it were not cancelled themselves.
 */
internal fun <T> CoroutineScope.launchSharedRequest(
    request: CompletableDeferred<T>,
    cleanup: suspend () -> Unit,
    block: suspend () -> T,
): kotlinx.coroutines.Job {
    return launch(start = CoroutineStart.ATOMIC) {
        val result = try {
            Result.success(block())
        } catch (throwable: Throwable) {
            Result.failure(throwable.forSharedAwaiters())
        }
        // Cleaned up first, so a caller that calls again once this returns starts a new request.
        try {
            withContext(NonCancellable) { cleanup() }
        } finally {
            request.completeWith(result)
        }
    }
}

/**
 * What callers awaiting a shared request get when it fails: they were not cancelled themselves,
 * so a cancellation of the request (its scope cancelled by reset()) reaches them as NotConfigured.
 */
internal fun Throwable.forSharedAwaiters(): Throwable =
    if (this is CancellationException) AppActorError.NotConfigured else this

/** The scope a manager runs its shared fetches in when none is given (tests). */
internal fun appActorBackgroundScope(): CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

internal fun throwIfCancellation(throwable: Throwable) {
    if (throwable is kotlinx.coroutines.CancellationException) {
        throw throwable
    }
}

internal fun debugAttributes(vararg pairs: Pair<String, String?>): Map<String, String> {
    return pairs.mapNotNull { (key, value) ->
        value?.takeIf { it.isNotBlank() }?.let { key to it }
    }.toMap(linkedMapOf())
}
