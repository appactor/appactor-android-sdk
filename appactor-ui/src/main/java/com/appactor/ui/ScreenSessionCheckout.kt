@file:OptIn(InternalAppActorScreensApi::class)

package com.appactor.ui

import android.app.Activity
import android.content.Context
import com.appactor.android.models.AppActorError
import com.appactor.android.spi.AppActorScreensScreenContext
import com.appactor.android.spi.InternalAppActorScreensApi
import com.appactor.screens.FlowDismissReason
import com.appactor.screens.NavigationStateMachine
import com.appactor.screens.jsonString
import com.appactor.ui.ScreenPresentationSession.PendingCheckoutRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject

/**
 * Confirms a pending price/terms change dialog and launches checkout with the refreshed
 * `expectedPricingPhases`. No-op when no confirmation is pending.
 */
internal fun ScreenPresentationSession.confirmPendingPurchaseImpl(activity: Activity? = null) {
    val pending = pendingCheckoutRequest ?: return
    pendingCheckoutRequest = null
    pendingPriceConfirmation = null
    if (terminalFlag.get() ||
        screenGeneration.get() != pending.screenGeneration ||
        (!pending.isExplicitPackage && !isPackageSelected(pending.packageKey, pending.offeringKey))
    ) {
        storeActionInFlight.set(false)
        busyActionKey = null
        notifyStateChanged()
        return
    }
    // Update cached packages and confirmed terms baseline strictly after explicit confirmation.
    seedResolvedPackages(pending.offeringKey, pending.refreshedMap)
    displayedTermsByKey[pending.offeringKey to pending.packageKey] = pending.refreshedPackage.terms
    checkoutScope.launch(start = CoroutineStart.UNDISPATCHED) {
        executePurchaseNow(
            resolved = pending.refreshedPackage,
            screenContext = pending.screenContext,
            activity = activity,
            pkgKey = pending.packageKey,
        )
    }
}

/**
 * Cancels a pending price/terms confirmation dialog without launching Billing.
 */
internal fun ScreenPresentationSession.dismissPendingPurchaseImpl() {
    val pending = pendingCheckoutRequest
    val packageKey = pending?.packageKey ?: pendingPriceConfirmation?.packageKey ?: return
    val cancelled = ScreenPurchaseOutcome.Cancelled(packageKey, pending?.refreshedPackage?.productId)
    pendingPriceConfirmation = null
    pendingCheckoutRequest = null
    busyActionKey = null
    storeActionInFlight.set(false)
    lastPurchaseOutcome = cancelled
    lastActionMessage = "Purchase cancelled after price change."
    if (!terminalFlag.get()) {
        emitEvent(ScreenEvent.Purchase(cancelled))
    }
}

internal suspend fun ScreenPresentationSession.handlePurchaseTap(
    callId: String,
    action: JsonObject,
    activity: Activity?,
    localPackageKey: String?,
    localOfferingKey: String?,
): ScreenActionDeliveryResult {
    val explicitPkgKey = action["package"].jsonString()?.takeIf { it.isNotBlank() }
        ?: action["packageKey"].jsonString()?.takeIf { it.isNotBlank() }
    val explicitOfferingKey = action["offering"].jsonString()?.takeIf { it.isNotBlank() }
    val previousSelection: Pair<String?, String>? = selectedPackageKey
        ?.takeIf { it.isNotBlank() }
        ?.let { selectedOfferingKey?.takeIf { off -> off.isNotBlank() } to it }
    val startGeneration = screenGeneration.get()
    val currentScreenId = NavigationStateMachine.activeScreenOf(navigationState)

    fun resolveTargetPackage(forceClearWhenNoEligible: Boolean): Pair<Pair<String?, String>?, Boolean> =
        when {
            explicitPkgKey != null -> {
                val off = explicitOfferingKey ?: if (localPackageKey == explicitPkgKey) {
                    localOfferingKey?.takeIf { it.isNotBlank() }
                } else {
                    null
                }
                (off to explicitPkgKey) to false
            }
            !localPackageKey.isNullOrBlank() -> {
                val off = explicitOfferingKey ?: localOfferingKey?.takeIf { it.isNotBlank() }
                (off to localPackageKey) to false
            }
            else -> {
                val reconciled = reconcileSelectedPackage(forceClearWhenNoEligible = forceClearWhenNoEligible)
                reconciled to (reconciled != previousSelection)
            }
        }

    val gateway = checkoutGateway
    var (resolvedPair, selectionChangedByReconcile) = resolveTargetPackage(
        forceClearWhenNoEligible = gateway == null,
    )
    var normalizedOffering = resolvedPair?.first?.takeIf { it.isNotBlank() }
    var pkgKey = resolvedPair?.second?.takeIf { it.isNotBlank() }

    if (gateway == null) {
        if (pkgKey == null) {
            val failure = ScreenPurchaseOutcome.Failed(null, null, "No package selected.")
            lastPurchaseOutcome = failure
            if (!terminalFlag.get()) emitEvent(ScreenEvent.Purchase(failure))
            return ScreenActionDeliveryResult(callId, ScreenActionDeliveryStatus.FAILED, message = failure.message)
        }
        val router = actionRouter
        if (router != null) {
            router.dispatch(action, pkgKey)
            return ScreenActionDeliveryResult(callId, ScreenActionDeliveryStatus.COMPLETED, value = pkgKey)
        }
        val failure = ScreenPurchaseOutcome.Failed(
            pkgKey, resolvedOfferingPackages[normalizedOffering to pkgKey]?.productId, "Store checkout is unavailable.",
        )
        lastPurchaseOutcome = failure
        if (!terminalFlag.get()) emitEvent(ScreenEvent.Purchase(failure))
        return ScreenActionDeliveryResult(callId, ScreenActionDeliveryStatus.UNAVAILABLE)
    }

    if (!storeActionInFlight.compareAndSet(false, true)) {
        return ScreenActionDeliveryResult(callId, ScreenActionDeliveryStatus.IGNORED)
    }

    val awaitingTargetOffering = if (explicitPkgKey == null && localPackageKey.isNullOrBlank()) {
        hasUnsettledReferencedOfferings(normalizedOffering, pkgKey)
    } else {
        normalizedOffering != null && !isOfferingLoadedOrSettled(normalizedOffering)
    }
    val targetUnresolved = pkgKey == null ||
        awaitingTargetOffering ||
        packageSummary(normalizedOffering, pkgKey) == null
    if (targetUnresolved) {
        busyActionKey = "purchase:${pkgKey ?: "pending"}"
        try {
            awaitOfferingsRetry(extraOfferingKey = normalizedOffering)
        } catch (e: CancellationException) {
            busyActionKey = null
            storeActionInFlight.set(false)
            throw e
        }
        if (terminalFlag.get() || screenGeneration.get() != startGeneration) {
            busyActionKey = null
            storeActionInFlight.set(false)
            notifyStateChanged()
            return ScreenActionDeliveryResult(callId, ScreenActionDeliveryStatus.STALE_SUPPRESSED)
        }
        val retried = resolveTargetPackage(forceClearWhenNoEligible = true)
        resolvedPair = retried.first
        selectionChangedByReconcile = retried.second
        normalizedOffering = resolvedPair?.first?.takeIf { it.isNotBlank() }
        pkgKey = resolvedPair?.second?.takeIf { it.isNotBlank() }
    } else if (explicitPkgKey == null && localPackageKey.isNullOrBlank()) {
        val finalized = resolveTargetPackage(forceClearWhenNoEligible = true)
        resolvedPair = finalized.first
        selectionChangedByReconcile = finalized.second
        normalizedOffering = resolvedPair?.first?.takeIf { it.isNotBlank() }
        pkgKey = resolvedPair?.second?.takeIf { it.isNotBlank() }
    }

    if (pkgKey == null) {
        busyActionKey = null
        storeActionInFlight.set(false)
        val failure = ScreenPurchaseOutcome.Failed(null, null, "No package selected.")
        lastPurchaseOutcome = failure
        if (!terminalFlag.get()) emitEvent(ScreenEvent.Purchase(failure))
        return ScreenActionDeliveryResult(callId, ScreenActionDeliveryStatus.FAILED, message = failure.message)
    }
    val screenContext = prepared?.screenContext(pkgKey, stepId = currentScreenId)
    val target = normalizedOffering to pkgKey
    // A direct purchase targets its own package without changing the selected card.
    if (explicitPkgKey == null) selectPackage(pkgKey, normalizedOffering)
    if (selectionChangedByReconcile) {
        notifyStateChanged()
    }
    busyActionKey = "purchase:$pkgKey"
    pendingPriceConfirmation = null
    pendingCheckoutRequest = null
    // Strictly read the immutable render-time snapshot — never fall back to unrendered package data.
    val displayedTerms = displayedTermsByKey[target]

    val productId = resolvedOfferingPackages[target]?.productId ?: displayedTerms?.storeProductId
    val refreshedMap = try {
        gateway.fetchOfferings(
            forceRefresh = true,
            offeringKey = normalizedOffering,
            language = flow.language,
        )
    } catch (e: CancellationException) {
        storeActionInFlight.set(false)
        busyActionKey = null
        throw e
    } catch (t: Throwable) {
        val failure = ScreenPurchaseOutcome.Failed(
            packageKey = pkgKey,
            productId = productId,
            message = t.message ?: "Unable to refresh store pricing.",
            code = (t as? AppActorError)?.toWireCode(),
        )
        lastPurchaseOutcome = failure
        lastActionMessage = failure.message
        busyActionKey = null
        storeActionInFlight.set(false)
        if (!terminalFlag.get()) emitEvent(ScreenEvent.Purchase(failure))
        return ScreenActionDeliveryResult(callId, ScreenActionDeliveryStatus.FAILED, message = failure.message)
    }

    if (terminalFlag.get() ||
        screenGeneration.get() != startGeneration ||
        (explicitPkgKey == null && !isPackageSelected(pkgKey, normalizedOffering))
    ) {
        busyActionKey = null
        storeActionInFlight.set(false)
        notifyStateChanged()
        return ScreenActionDeliveryResult(callId, ScreenActionDeliveryStatus.STALE_SUPPRESSED)
    }

    val refreshedPkg = refreshedMap[pkgKey]
    if (refreshedPkg == null) {
        val failure = ScreenPurchaseOutcome.Failed(
            pkgKey, productId, "Package '$pkgKey' is no longer available from the store.",
        )
        lastPurchaseOutcome = failure
        lastActionMessage = failure.message
        busyActionKey = null
        storeActionInFlight.set(false)
        if (!terminalFlag.get()) emitEvent(ScreenEvent.Purchase(failure))
        return ScreenActionDeliveryResult(callId, ScreenActionDeliveryStatus.FAILED, message = failure.message)
    }

    // Fresh-price gate: never compare only package.id/lookupKey — require full price, currency, phases & trial match.
    // Missing displayed terms or pre-purchase selection drift also require explicit user confirmation before Billing.
    if (selectionChangedByReconcile || displayedTerms == null || !displayedTerms.matchesTerms(refreshedPkg.terms)) {
        pendingCheckoutRequest = PendingCheckoutRequest(
            packageKey = pkgKey,
            offeringKey = normalizedOffering,
            isExplicitPackage = explicitPkgKey != null,
            refreshedPackage = refreshedPkg,
            refreshedMap = refreshedMap,
            screenContext = screenContext,
            screenGeneration = startGeneration,
        )
        pendingPriceConfirmation = PendingPriceConfirmation(
            packageKey = pkgKey,
            offeringKey = normalizedOffering,
            displayName = refreshedPkg.summary.displayName,
            displayedTerms = if (selectionChangedByReconcile) null else displayedTerms,
            refreshedTerms = refreshedPkg.terms,
        )
        busyActionKey = null
        lastActionMessage = "Price or terms changed — awaiting confirmation."
        return ScreenActionDeliveryResult(callId, ScreenActionDeliveryStatus.CONFIRMATION_REQUIRED, value = "confirmation_required")
    }

    seedResolvedPackages(normalizedOffering, refreshedMap)
    val outcome = checkoutScope.async(start = CoroutineStart.UNDISPATCHED) {
        executePurchaseNow(refreshedPkg, screenContext, activity, pkgKey)
    }.await()
    return ScreenActionDeliveryResult(
        callId = callId,
        status = when (outcome) {
            is ScreenPurchaseOutcome.Success -> ScreenActionDeliveryStatus.COMPLETED
            is ScreenPurchaseOutcome.Queued -> ScreenActionDeliveryStatus.QUEUED
            is ScreenPurchaseOutcome.Pending -> ScreenActionDeliveryStatus.PENDING
            is ScreenPurchaseOutcome.Cancelled -> ScreenActionDeliveryStatus.CANCELLED
            is ScreenPurchaseOutcome.Failed -> ScreenActionDeliveryStatus.FAILED
        },
        value = when (outcome) {
            is ScreenPurchaseOutcome.Success -> "success"
            is ScreenPurchaseOutcome.Queued -> "queued"
            is ScreenPurchaseOutcome.Pending -> "pending"
            is ScreenPurchaseOutcome.Cancelled -> "cancelled"
            is ScreenPurchaseOutcome.Failed -> "failed"
        },
        message = outcome.message,
    )
}

internal fun shouldAutoDismiss(outcome: ScreenPurchaseOutcome): Boolean = when (outcome) {
    is ScreenPurchaseOutcome.Success,
    is ScreenPurchaseOutcome.Queued,
    -> true
    is ScreenPurchaseOutcome.Pending,
    is ScreenPurchaseOutcome.Cancelled,
    is ScreenPurchaseOutcome.Failed,
    -> false
}

internal fun shouldAutoDismiss(outcome: ScreenRestoreOutcome): Boolean =
    outcome is ScreenRestoreOutcome.Success && outcome.activeEntitlementKeys.isNotEmpty()

private fun ScreenPresentationSession.releaseStoreLock() {
    busyActionKey = null
    storeActionInFlight.set(false)
    if (!terminalFlag.get()) notifyStateChanged()
}

private suspend fun ScreenPresentationSession.executePurchaseNow(
    resolved: ResolvedCheckoutPackage,
    screenContext: AppActorScreensScreenContext?,
    activity: Activity?,
    pkgKey: String,
): ScreenPurchaseOutcome {
    busyActionKey = "purchase:$pkgKey"
    val deliver = captureStoreListeners()
    val outcome = try {
        val attachedHost = currentHostActivity()
        val resolvedActivity = attachedHost?.takeUnless { it.isFinishing || it.isDestroyed }
            ?: activity?.takeUnless { it.isFinishing || it.isDestroyed }
        if (resolvedActivity == null && (attachedHost != null || activity != null)) {
            resolved.purchaseFailure("An active Activity is required to launch Google Play Billing.")
        } else {
            checkoutGateway?.purchase(
                activity = resolvedActivity,
                resolved = resolved,
                expectedPricingPhases = resolved.expectedPricingPhases,
                screenContext = screenContext,
            ) ?: resolved.purchaseFailure("Store checkout is unavailable.")
        }
    } catch (e: CancellationException) {
        throw e
    } catch (t: Throwable) {
        resolved.purchaseFailure(t.message ?: "Purchase failed.", t)
    } finally {
        releaseStoreLock()
    }
    if (!terminalFlag.get()) {
        if (shouldAutoDismiss(outcome)) checkoutDismissReason = FlowDismissReason.PURCHASED
        lastPurchaseOutcome = outcome
        lastActionMessage = when (outcome) {
            is ScreenPurchaseOutcome.Success -> "Purchase succeeded ($pkgKey)"
            is ScreenPurchaseOutcome.Queued -> "Purchase queued ($pkgKey)"
            is ScreenPurchaseOutcome.Pending -> "Purchase pending approval ($pkgKey)"
            is ScreenPurchaseOutcome.Cancelled -> "Purchase cancelled"
            is ScreenPurchaseOutcome.Failed -> "Purchase failed: ${outcome.message}"
        }
    }
    deliver(ScreenEvent.Purchase(outcome))
    if (dismissOnPurchase && !terminalFlag.get() && shouldAutoDismiss(outcome)) dismiss()
    return outcome
}

internal suspend fun ScreenPresentationSession.handleRestoreTap(callId: String): ScreenActionDeliveryResult {
    val gateway = checkoutGateway
    if (gateway == null) {
        val failure = ScreenRestoreOutcome.Failed("Store restore is unavailable.")
        lastRestoreOutcome = failure
        if (!terminalFlag.get()) emitEvent(ScreenEvent.Restore(failure))
        return ScreenActionDeliveryResult(callId, ScreenActionDeliveryStatus.UNAVAILABLE)
    }
    if (!storeActionInFlight.compareAndSet(false, true)) {
        return ScreenActionDeliveryResult(callId, ScreenActionDeliveryStatus.IGNORED)
    }
    busyActionKey = "restore"
    return checkoutScope.async(start = CoroutineStart.UNDISPATCHED) {
        val deliver = captureStoreListeners()
        val outcome = try {
            gateway.restore()
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            t.toRestoreFailure()
        } finally {
            releaseStoreLock()
        }
        if (!terminalFlag.get()) {
            if (shouldAutoDismiss(outcome) && checkoutDismissReason == null) {
                checkoutDismissReason = FlowDismissReason.RESTORED
            }
            lastRestoreOutcome = outcome
            lastActionMessage = when (outcome) {
                is ScreenRestoreOutcome.Success -> "Restored (${outcome.activeEntitlementKeys.size} active entitlements)"
                is ScreenRestoreOutcome.Failed -> "Restore failed: ${outcome.message}"
            }
        }
        deliver(ScreenEvent.Restore(outcome))
        if (dismissOnPurchase && !terminalFlag.get() && shouldAutoDismiss(outcome)) dismiss()
        ScreenActionDeliveryResult(
            callId,
            if (outcome is ScreenRestoreOutcome.Success) ScreenActionDeliveryStatus.COMPLETED else ScreenActionDeliveryStatus.FAILED,
            message = (outcome as? ScreenRestoreOutcome.Failed)?.message,
        )
    }.await()
}

internal suspend fun ScreenPresentationSession.handleManageSubscriptionsTap(
    callId: String,
    action: JsonObject,
    sourceNodeId: String?,
    context: Context?,
): ScreenActionDeliveryResult {
    if (!manageSubscriptionsInFlight.compareAndSet(false, true)) {
        return ScreenActionDeliveryResult(callId, ScreenActionDeliveryStatus.IGNORED)
    }
    return try {
        val router = actionRouter
        if (router != null) {
            router.dispatch(action, sourceNodeId)
            return ScreenActionDeliveryResult(callId, ScreenActionDeliveryStatus.COMPLETED)
        }
        val url = "https://play.google.com/store/account/subscriptions"
        val opener = actionRegistry.urlOpener
        val actionCtx = InternalScreenActionContext(
            presentationId = presentationId,
            callId = callId,
            name = "manageSubscriptions",
            payload = url,
            screenId = NavigationStateMachine.activeScreenOf(navigationState),
            sourceNodeId = sourceNodeId,
        )
        val opened = if (opener != null) {
            runCatching { opener.open(url, false, actionCtx.toPublic()) }.getOrElse {
                if (it is CancellationException) throw it
                false
            }
        } else {
            ScreenActionRegistry.openSystemUrl(context, url, isDeepLink = false)
        }
        if (!opened && !terminalFlag.get()) {
            emitEvent(ScreenEvent.ManageSubscriptionsRequested)
        }
        ScreenActionDeliveryResult(
            callId,
            if (opened || hasEventListener) ScreenActionDeliveryStatus.COMPLETED else ScreenActionDeliveryStatus.FAILED,
        )
    } finally {
        manageSubscriptionsInFlight.set(false)
    }
}

