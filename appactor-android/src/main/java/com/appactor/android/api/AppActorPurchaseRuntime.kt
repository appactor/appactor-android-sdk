package com.appactor.android.api

import com.appactor.android.api.AppActor.RedemptionRetryKey
import android.app.Activity
import com.appactor.android.backend.dto.AppActorStripeRedemptionRequestDTO
import com.appactor.android.backend.client.AppActorBackendException
import com.appactor.android.backend.mappers.toModel
import com.appactor.android.internal.runtime.AppActorOperationSnapshot
import com.appactor.android.internal.runtime.throwIfCancellation
import com.appactor.android.models.AppActorCustomerInfo
import com.appactor.android.models.AppActorDiagnosticsDataSource
import com.appactor.android.models.AppActorError
import com.appactor.android.models.AppActorPackage
import com.appactor.android.models.AppActorSubscriptionReplacementMode
import com.appactor.android.models.AppActorPurchaseResult
import com.appactor.android.models.AppActorVerificationResult
import com.appactor.android.models.AppActorWebPurchaseRedemption
import com.appactor.android.models.AppActorWebPurchaseRedemptionResult
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.sync.withLock
import java.util.Base64

internal suspend fun AppActor.purchaseInternal(
    activity: Activity,
    appActorPackage: AppActorPackage,
    oldPurchaseToken: String?,
    replacementMode: AppActorSubscriptionReplacementMode?,
    screenContext: com.appactor.android.models.AppActorScreenContext?,
): AppActorPurchaseResult {
    val activityRef = java.lang.ref.WeakReference(activity)
    require(appActorPackage.productId.isNotBlank()) {
        "purchase package must contain a non-blank productId."
    }
    return executeWrite { snapshot ->
        val targetActivity = activityRef.get()
            ?: throw AppActorError.PurchaseFailed("Activity is no longer available to start purchase.")
        snapshot.runtime.purchaseActivityGeneration.incrementAndGet()
        val result = snapshot.runtime.paymentProcessor.purchase(
            activity = targetActivity,
            appActorPackage = appActorPackage,
            appUserIdOverride = snapshot.appUserId,
            oldPurchaseToken = oldPurchaseToken,
            replacementMode = replacementMode,
            operationEpoch = snapshot.epoch,
            screenContext = screenContext,
        )
        if (result !is AppActorPurchaseResult.Cancelled) {
            snapshot.runtime.purchaseActivityGeneration.incrementAndGet()
        }
        handlePurchaseResult(snapshot, result)
    }
}

internal suspend fun AppActor.redeemWebPurchaseInternal(
    redemption: AppActorWebPurchaseRedemption,
): AppActorWebPurchaseRedemptionResult {
    return try {
        executeWrite { snapshot ->
            val stateChangedError = {
                AppActorWebPurchaseRedemptionResult.Error(
                    AppActorError.Network("State changed while redeeming web purchase. Please retry.")
                )
            }
            val retryKey = getOrCreateRedemptionRetryKeyIfCurrent(snapshot, redemption.token)
                ?: return@executeWrite stateChangedError()
            val response = try {
                snapshot.runtime.backendClient.postStripeRedemption(
                    AppActorStripeRedemptionRequestDTO(
                        appUserId = snapshot.appUserId,
                        token = redemption.token,
                        retryKey = retryKey,
                    )
                )
            } catch (http: AppActorBackendException.Http) {
                if (!isRedemptionSnapshotCurrent(snapshot)) {
                    return@executeWrite stateChangedError()
                }
                return@executeWrite when {
                    http.statusCode == 404 &&
                        http.error?.code?.equals("redemption_token_expired", ignoreCase = true) == true ->
                        AppActorWebPurchaseRedemptionResult.Expired
                    http.statusCode == 404 -> AppActorWebPurchaseRedemptionResult.InvalidToken
                    http.statusCode == 409 &&
                        http.error?.code?.equals("already_owned", ignoreCase = true) == true ->
                        AppActorWebPurchaseRedemptionResult.AlreadyOwned
                    http.statusCode == 422 || http.statusCode == 403 ->
                        AppActorWebPurchaseRedemptionResult.Error(
                            AppActorError.Server(
                                description = http.message ?: "Failed to redeem web purchase.",
                                statusCode = http.statusCode,
                                scope = http.error?.scope,
                                retryAfterSeconds = http.retryAfterSeconds,
                                throwable = http,
                            )
                        )
                    else -> AppActorWebPurchaseRedemptionResult.Error(
                        http.toPublicAppActorError("Failed to redeem web purchase.")
                    )
                }
            } catch (throwable: Throwable) {
                throwIfCancellation(throwable)
                if (!isRedemptionSnapshotCurrent(snapshot)) {
                    return@executeWrite stateChangedError()
                }
                return@executeWrite AppActorWebPurchaseRedemptionResult.Error(
                    throwable.toPublicAppActorError("Failed to redeem web purchase.")
                )
            }

            if (!isRedemptionSnapshotCurrent(snapshot)) {
                return@executeWrite stateChangedError()
            }

            val body = response.body
                ?: return@executeWrite AppActorWebPurchaseRedemptionResult.Error(
                    AppActorError.Decoding("Empty web purchase redemption response.")
                )

            val startGeneration = transitionMutex.withLock {
                val currentRuntime = runtimeIfCurrentLocked(snapshot)
                    ?.takeIf { it.identityStore.currentAppUserId == snapshot.appUserId }
                    ?: return@withLock null
                currentRuntime.customerManager.recordMutation(snapshot.appUserId)
                currentRuntime.customerInfoGeneration
            } ?: return@executeWrite stateChangedError()

            val canonicalInfo = try {
                val fresh = snapshot.runtime.customerManager.getCustomerInfo(
                    appUserId = snapshot.appUserId,
                    forceRefresh = true,
                )
                if (!isRedemptionSnapshotCurrent(snapshot)) {
                    return@executeWrite stateChangedError()
                }
                if (persistCustomerInfoIfCurrent(snapshot, fresh)) {
                    publishCustomerInfoIfCurrent(snapshot, fresh, snapshot.runtime.customerManager.lastLoadSource())
                }
                if (!isRedemptionSnapshotCurrent(snapshot)) {
                    return@executeWrite stateChangedError()
                }
                fresh
            } catch (throwable: Throwable) {
                currentCoroutineContext().ensureActive()
                if (!isRedemptionSnapshotCurrent(snapshot)) {
                    return@executeWrite stateChangedError()
                }
                throwIfCancellation(throwable)
                val fallbackEnvelope = body.customerInfo.toCustomerEnvelope(
                    fallbackAppUserId = snapshot.appUserId,
                    requestId = body.requestId ?: response.requestId,
                )
                val fallback = fallbackEnvelope.toModel().copy(
                    verification = if (response.signatureVerified) {
                        AppActorVerificationResult.Verified
                    } else {
                        AppActorVerificationResult.NotRequested
                    },
                )
                val callback = transitionMutex.withLock {
                    val currentRuntime = runtimeIfCurrentLocked(snapshot)
                        ?.takeIf { it.identityStore.currentAppUserId == snapshot.appUserId }
                        ?: return@withLock null
                    if (!currentRuntime.ownsCustomerInfo(fallback) ||
                        currentRuntime.customerInfoGeneration != startGeneration
                    ) {
                        currentRuntime.customerManager.resetFreshness(snapshot.appUserId)
                        return@withLock null
                    }
                    currentRuntime.customerManager.replaceCacheWithFallback(
                        appUserId = snapshot.appUserId,
                        envelope = fallbackEnvelope,
                        verified = response.signatureVerified,
                    )
                    persistCustomerInfoLocked(currentRuntime, fallback)
                    publishCustomerInfoLocked(
                        currentRuntime = currentRuntime,
                        info = fallback,
                        source = AppActorDiagnosticsDataSource.Network,
                        allowUndatedAtGeneration = startGeneration,
                    )
                }
                deliverOnMainIfCurrent(snapshot.runtime.sessionId, snapshot.epoch) {
                    callback?.invoke(fallback)
                }
                if (!isRedemptionSnapshotCurrent(snapshot)) {
                    return@executeWrite stateChangedError()
                }
                fallback
            }
            AppActorWebPurchaseRedemptionResult.Success(canonicalInfo)
        }
    } catch (throwable: Throwable) {
        throwIfCancellation(throwable)
        AppActorWebPurchaseRedemptionResult.Error(
            throwable.toPublicAppActorError("Failed to redeem web purchase.")
        )
    }
}

internal suspend fun AppActor.getOrCreateRedemptionRetryKeyIfCurrentInternal(
    snapshot: AppActorOperationSnapshot,
    token: String,
): String? = transitionMutex.withLock {
    if (runtimeIfCurrentLocked(snapshot)?.identityStore?.currentAppUserId != snapshot.appUserId) {
        return@withLock null
    }
    val key = RedemptionRetryKey(
        sessionId = snapshot.runtime.sessionId,
        epoch = snapshot.epoch,
        appUserId = snapshot.appUserId,
        token = token,
    )
    synchronized(redemptionRetryKeys) {
        redemptionRetryKeys[key]?.let { return@withLock it }
        val bytes = ByteArray(32)
        retryKeyRandom.nextBytes(bytes)
        Base64.getUrlEncoder().withoutPadding().encodeToString(bytes).also {
            redemptionRetryKeys[key] = it
        }
    }
}

internal fun AppActor.clearRedemptionRetryKeys() {
    synchronized(redemptionRetryKeys) {
        redemptionRetryKeys.clear()
    }
}

internal suspend fun AppActor.isRedemptionSnapshotCurrent(snapshot: AppActorOperationSnapshot): Boolean {
    return transitionMutex.withLock {
        runtimeIfCurrentLocked(snapshot)?.identityStore?.currentAppUserId == snapshot.appUserId
    }
}

internal suspend fun AppActor.handlePurchaseResult(
    snapshot: AppActorOperationSnapshot,
    result: AppActorPurchaseResult,
): AppActorPurchaseResult {
    return when (result) {
        is AppActorPurchaseResult.Success -> {
            val resolvedInfo = reconcileAndPublishCustomerInfo(
                snapshot = snapshot,
                info = result.customerInfo,
                defaultSource = AppActorDiagnosticsDataSource.Network,
            )
            if (resolvedInfo === result.customerInfo) result else result.copy(customerInfo = resolvedInfo)
        }

        is AppActorPurchaseResult.Queued -> {
            val info = result.customerInfo ?: return result
            if (info == AppActorCustomerInfo.empty) return result
            val resolvedInfo = reconcileAndPublishCustomerInfo(
                snapshot = snapshot,
                info = info,
                defaultSource = if (info.isComputedOffline) {
                    AppActorDiagnosticsDataSource.Offline
                } else {
                    AppActorDiagnosticsDataSource.Cache
                },
            )
            if (resolvedInfo === result.customerInfo) result else result.copy(customerInfo = resolvedInfo)
        }

        AppActorPurchaseResult.Pending, AppActorPurchaseResult.Cancelled -> result
    }
}
