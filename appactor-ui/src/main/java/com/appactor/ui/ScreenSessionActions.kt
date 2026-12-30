package com.appactor.ui

import android.app.Activity
import android.content.Context
import androidx.compose.ui.hapticfeedback.HapticFeedback
import com.appactor.screens.ActionResultNormalizer
import com.appactor.screens.NavigationAction
import com.appactor.screens.NavigationStateMachine
import com.appactor.screens.NavigationStepResult
import com.appactor.screens.RouteEvaluator
import com.appactor.screens.RouteTarget
import com.appactor.screens.jsonString
import com.appactor.ui.ScreenPresentationSession.ActiveCallToken
import com.google.android.gms.tasks.Task
import com.google.android.play.core.review.ReviewManagerFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put
import java.util.UUID
import kotlin.coroutines.resume

/**
 * Executes purely synchronous built-in actions immediately on the main thread so navigation,
 * carousel paging, package selection, state updates, and haptics have zero coroutine-frame lag.
 * Returns `true` if handled synchronously, or `false` if async dispatch is required.
 */
internal fun ScreenPresentationSession.dispatchSyncTapAction(
    action: JsonObject,
    sourceNodeId: String?,
    waits: Boolean = false,
    localCarouselId: String? = null,
    localPackageKey: String? = null,
    localOfferingKey: String? = null,
    haptics: HapticFeedback? = null,
    onCrossFlowNavigate: ((JsonObject) -> Unit)? = null,
): Boolean {
    if (terminalFlag.get()) return true
    val tapType = action["type"].jsonString() ?: return true
    if (tapType == "close") {
        applyNavigationAction(NavigationAction(type = "close"))
        return true
    }
    if (isStoreBusy && tapType != "purchase" && tapType != "restore") {
        return true
    }
    return when (tapType) {
        "nextPage", "previousPage" -> {
            val targetCarousel = action["carousel"].jsonString()
                ?: action["target"].jsonString()
                ?: localCarouselId
            handleCarouselAction(tapType, targetCarousel)
            true
        }
        "navigate", "openSheet", "dismissSheet", "back" -> {
            val bypassGates = tapType == "navigate" && !waits
            if (tapType == "navigate" && action["routes"] != null) {
                val route = RouteEvaluator.routeTarget(
                    navigateAction = action,
                    store = stateStore,
                    context = conditionContext(),
                )
                if (route is RouteTarget.Flow) {
                    if (!bypassGates && !passesNavigationGates()) {
                        return true
                    }
                    persistActiveScreenDefaults(persistScalars = true)
                    emitEvent(ScreenEvent.FlowRequested(route.id))
                    onCrossFlowNavigate?.invoke(action)
                    return true
                }
                val targetScreen = (route as? RouteTarget.Screen)?.id ?: action["screen"].jsonString()
                applyNavigationAction(
                    action = NavigationAction(
                        type = tapType,
                        screen = targetScreen,
                        flow = action["flow"].jsonString(),
                        stack = action["stack"].jsonString(),
                    ),
                    bypassGates = bypassGates,
                )
                return true
            }
            val targetFlow = action["flow"].jsonString()
            if (tapType == "navigate" && action["screen"].jsonString() == null && !targetFlow.isNullOrBlank()) {
                if (!bypassGates && !passesNavigationGates()) {
                    return true
                }
                persistActiveScreenDefaults(persistScalars = true)
                emitEvent(ScreenEvent.FlowRequested(targetFlow))
                onCrossFlowNavigate?.invoke(action)
                return true
            }
            applyNavigationAction(
                action = NavigationAction(
                    type = tapType,
                    screen = action["screen"].jsonString(),
                    flow = targetFlow,
                    stack = action["stack"].jsonString(),
                ),
                bypassGates = bypassGates,
            )
            true
        }
        "select", "selectPackage" -> {
            val explicitPkgKey = action["package"].jsonString()?.takeIf { it.isNotBlank() }
                ?: action["key"].jsonString()?.takeIf { it.isNotBlank() }
            val pkgKey = explicitPkgKey ?: localPackageKey
            val offeringKey = resolveSelectOfferingKey(action, explicitPkgKey, localPackageKey, localOfferingKey)
            selectPackage(pkgKey, offeringKey)
            syncActiveChoiceGroupStateVars()
            notifyStateChanged()
            lastActionMessage = pkgKey?.let { "Selected package: $it" }
            true
        }
        "setState" -> {
            handleSetStateTap(UUID.randomUUID().toString(), action)
            true
        }
        "haptic" -> {
            haptics?.let { triggerHapticStyle(it, action["haptic"].jsonString()) }
            true
        }
        else -> false
    }
}

/**
 * Launches an async tap action in the session-owned [actionScope] so Activity recreation or
 * rotation cannot cancel an active checkout launch or clear attribution state.
 */
internal fun ScreenPresentationSession.launchTapAction(
    action: JsonObject,
    sourceNodeId: String?,
    buttonKey: String? = null,
    waits: Boolean = false,
    activity: Activity? = null,
    context: Context? = activity,
    localCarouselId: String? = null,
    localPackageKey: String? = null,
    localOfferingKey: String? = null,
    haptics: HapticFeedback? = null,
): Job = actionScope.launch {
    dispatchTapAction(
        action = action,
        sourceNodeId = sourceNodeId,
        buttonKey = buttonKey,
        waits = waits,
        activity = activity,
        context = context,
        localCarouselId = localCarouselId,
        localPackageKey = localPackageKey,
        localOfferingKey = localOfferingKey,
        haptics = haptics,
    )
}

/** Dispatches screen button and tap actions (custom actions, navigation, links, purchase, restore). */
internal suspend fun ScreenPresentationSession.dispatchTapAction(
    action: JsonObject,
    sourceNodeId: String?,
    buttonKey: String? = null,
    waits: Boolean = false,
    activity: Activity? = null,
    context: Context? = activity,
    localCarouselId: String? = null,
    localPackageKey: String? = null,
    localOfferingKey: String? = null,
    haptics: HapticFeedback? = null,
): ScreenActionDeliveryResult {
    val callId = UUID.randomUUID().toString()
    if (terminalFlag.get()) {
        return ScreenActionDeliveryResult(callId, ScreenActionDeliveryStatus.STALE_SUPPRESSED)
    }
    val tapType = action["type"].jsonString()
        ?: return ScreenActionDeliveryResult(callId, ScreenActionDeliveryStatus.IGNORED)

    // `close` is always allowed even while store work is in flight.
    if (tapType == "close") {
        applyNavigationAction(NavigationAction(type = "close"))
        return ScreenActionDeliveryResult(callId, ScreenActionDeliveryStatus.COMPLETED)
    }

    if (isStoreBusy && tapType != "purchase" && tapType != "restore") {
        return ScreenActionDeliveryResult(callId, ScreenActionDeliveryStatus.IGNORED)
    }

    // Single-flight guard per button for async actions.
    val guardButton = buttonKey != null && tapType in setOf(
        "customAction",
        "action",
        "requestPermission",
        "requestReview",
        "openUrl",
        "deepLink",
        "purchase",
        "restore",
        "manageSubscriptions",
    )
    if (guardButton && !tryStartButton(buttonKey!!)) {
        return ScreenActionDeliveryResult(callId, ScreenActionDeliveryStatus.IGNORED)
    }

    return try {
        when (tapType) {
            "nextPage", "previousPage" -> {
                val targetCarousel = action["carousel"].jsonString()
                    ?: action["target"].jsonString()
                    ?: localCarouselId
                val handled = handleCarouselAction(tapType, targetCarousel)
                ScreenActionDeliveryResult(
                    callId,
                    if (handled) ScreenActionDeliveryStatus.COMPLETED else ScreenActionDeliveryStatus.IGNORED,
                )
            }
            "navigate", "openSheet", "dismissSheet", "back" -> handleNavigationTap(callId, tapType, action, sourceNodeId, waits)
            "select", "selectPackage" -> {
                val explicitPkgKey = action["package"].jsonString()?.takeIf { it.isNotBlank() }
                    ?: action["key"].jsonString()?.takeIf { it.isNotBlank() }
                val pkgKey = explicitPkgKey ?: localPackageKey
                val offeringKey = resolveSelectOfferingKey(action, explicitPkgKey, localPackageKey, localOfferingKey)
                selectPackage(pkgKey, offeringKey)
                syncActiveChoiceGroupStateVars()
                notifyStateChanged()
                lastActionMessage = pkgKey?.let { "Selected package: $it" }
                ScreenActionDeliveryResult(callId, ScreenActionDeliveryStatus.COMPLETED, value = pkgKey)
            }
            "setState" -> handleSetStateTap(callId, action)
            "haptic" -> {
                haptics?.let { triggerHapticStyle(it, action["haptic"].jsonString()) }
                ScreenActionDeliveryResult(callId, ScreenActionDeliveryStatus.COMPLETED)
            }
            "openUrl" -> handleExternalUrlTap(callId, action, sourceNodeId, context, isDeepLink = false)
            "deepLink" -> handleExternalUrlTap(callId, action, sourceNodeId, context, isDeepLink = true)
            "requestReview", "requestPermission", "customAction", "action" -> {
                val originatingGeneration = screenGeneration.get()
                val result = when (tapType) {
                    "requestReview" -> handleRequestReviewTap(callId, activity)
                    "requestPermission" -> ScreenActionDeliveryResult(callId, ScreenActionDeliveryStatus.COMPLETED)
                    else -> handleCustomActionTap(callId, buttonKey, action, sourceNodeId)
                }
                if (!terminalFlag.get() && !isDismissed && screenGeneration.get() == originatingGeneration) {
                    val navAction = buildPostActionNavigate(action)
                    if (navAction != null) {
                        return handleNavigationTap(callId, "navigate", navAction, sourceNodeId, waits)
                    }
                }
                result
            }
            "purchase" -> handlePurchaseTap(callId, action, activity, localPackageKey, localOfferingKey)
            "restore" -> handleRestoreTap(callId)
            "manageSubscriptions" -> handleManageSubscriptionsTap(callId, action, sourceNodeId, context)
            "redeemOfferCode" -> {
                emitEvent(ScreenEvent.OfferCodeRedemptionRequested)
                val router = actionRouter
                if (router != null) {
                    router.dispatch(action, sourceNodeId)
                    ScreenActionDeliveryResult(callId, ScreenActionDeliveryStatus.COMPLETED)
                } else if (hasEventListener) {
                    ScreenActionDeliveryResult(callId, ScreenActionDeliveryStatus.COMPLETED)
                } else {
                    ScreenActionDeliveryResult(callId, ScreenActionDeliveryStatus.UNAVAILABLE)
                }
            }
            else -> {
                val router = actionRouter
                if (router != null) {
                    router.dispatch(action, sourceNodeId)
                    ScreenActionDeliveryResult(callId, ScreenActionDeliveryStatus.COMPLETED)
                } else {
                    ScreenActionDeliveryResult(callId, ScreenActionDeliveryStatus.IGNORED)
                }
            }
        }
    } finally {
        if (guardButton) {
            finishButton(buttonKey!!)
        }
    }
}

private suspend fun ScreenPresentationSession.handleNavigationTap(
    callId: String,
    tapType: String,
    action: JsonObject,
    sourceNodeId: String?,
    waits: Boolean,
): ScreenActionDeliveryResult {
    val bypassGates = tapType == "navigate" && !waits
    if (tapType == "navigate" && action["routes"] != null) {
        val route = RouteEvaluator.routeTarget(
            navigateAction = action,
            store = stateStore,
            context = conditionContext(),
        )
        if (route is RouteTarget.Flow) {
            if (!bypassGates && !passesNavigationGates()) {
                return ScreenActionDeliveryResult(callId, ScreenActionDeliveryStatus.IGNORED)
            }
            persistActiveScreenDefaults(persistScalars = true)
            emitEvent(ScreenEvent.FlowRequested(route.id))
            val router = actionRouter
            if (router != null) {
                router.dispatch(action, sourceNodeId)
                return ScreenActionDeliveryResult(callId, ScreenActionDeliveryStatus.COMPLETED, value = route.id)
            }
            return ScreenActionDeliveryResult(
                callId,
                if (hasEventListener) ScreenActionDeliveryStatus.COMPLETED else ScreenActionDeliveryStatus.UNAVAILABLE,
                value = route.id,
            )
        }
        val targetScreen = (route as? RouteTarget.Screen)?.id ?: action["screen"].jsonString()
        val step = applyNavigationAction(
            action = NavigationAction(
                type = tapType,
                screen = targetScreen,
                flow = action["flow"].jsonString(),
                stack = action["stack"].jsonString(),
            ),
            bypassGates = bypassGates,
        )
        return ScreenActionDeliveryResult(
            callId,
            if (step is NavigationStepResult.Success) ScreenActionDeliveryStatus.COMPLETED else ScreenActionDeliveryStatus.IGNORED,
        )
    }
    val targetFlow = action["flow"].jsonString()
    if (tapType == "navigate" && action["screen"].jsonString() == null && !targetFlow.isNullOrBlank()) {
        if (!bypassGates && !passesNavigationGates()) {
            return ScreenActionDeliveryResult(callId, ScreenActionDeliveryStatus.IGNORED)
        }
        persistActiveScreenDefaults(persistScalars = true)
        emitEvent(ScreenEvent.FlowRequested(targetFlow))
        val router = actionRouter
        if (router != null) {
            router.dispatch(action, sourceNodeId)
            return ScreenActionDeliveryResult(callId, ScreenActionDeliveryStatus.COMPLETED, value = targetFlow)
        }
        return ScreenActionDeliveryResult(
            callId,
            if (hasEventListener) ScreenActionDeliveryStatus.COMPLETED else ScreenActionDeliveryStatus.UNAVAILABLE,
            value = targetFlow,
        )
    }
    val step = applyNavigationAction(
        action = NavigationAction(
            type = tapType,
            screen = action["screen"].jsonString(),
            flow = targetFlow,
            stack = action["stack"].jsonString(),
        ),
        bypassGates = bypassGates,
    )
    return ScreenActionDeliveryResult(
        callId,
        if (step is NavigationStepResult.Success) ScreenActionDeliveryStatus.COMPLETED else ScreenActionDeliveryStatus.IGNORED,
    )
}

private fun ScreenPresentationSession.handleSetStateTap(callId: String, action: JsonObject): ScreenActionDeliveryResult {
    val key = action["name"].jsonString()
        ?: action["var"].jsonString()
        ?: action["key"].jsonString()
        ?: return ScreenActionDeliveryResult(callId, ScreenActionDeliveryStatus.IGNORED)
    val rawValue = action["value"]
    val typed: Any = when (rawValue) {
        is JsonPrimitive -> {
            rawValue.booleanOrNull
                ?: rawValue.doubleOrNull?.takeIf { !rawValue.isString && it.isFinite() }
                ?: rawValue.contentOrNull
                ?: return ScreenActionDeliveryResult(callId, ScreenActionDeliveryStatus.IGNORED)
        }
        else -> return ScreenActionDeliveryResult(callId, ScreenActionDeliveryStatus.IGNORED)
    }
    val updated = runCatching { stateStore.setVar(key, typed) }.isSuccess
    if (!updated) {
        return ScreenActionDeliveryResult(callId, ScreenActionDeliveryStatus.FAILED, message = "Unknown state variable '$key'.")
    }
    reconcileActiveScreenState()
    notifyStateChanged()
    lastActionMessage = "State updated: $key = $typed"
    return ScreenActionDeliveryResult(callId, ScreenActionDeliveryStatus.COMPLETED, value = typed.toString())
}

private suspend fun ScreenPresentationSession.handleExternalUrlTap(
    callId: String,
    action: JsonObject,
    sourceNodeId: String?,
    context: Context?,
    isDeepLink: Boolean,
): ScreenActionDeliveryResult {
    val url = action["url"].jsonString()
    val isValid = if (isDeepLink) {
        ActionResultNormalizer.isDeepLinkUrl(url)
    } else {
        ActionResultNormalizer.isHttpsUrl(url)
    }
    if (!isValid || url == null) {
        lastActionMessage = "Blocked invalid URL: ${url.orEmpty()}"
        return ScreenActionDeliveryResult(callId, ScreenActionDeliveryStatus.FAILED, message = "Only valid HTTPS URLs are allowed.")
    }
    val startGen = screenGeneration.get()
    val actionCtx = InternalScreenActionContext(
        presentationId = presentationId,
        callId = callId,
        name = if (isDeepLink) "deepLink" else "openUrl",
        payload = url,
        screenId = NavigationStateMachine.activeScreenOf(navigationState),
        sourceNodeId = sourceNodeId,
    )
    // Excluded from the 15s ordinary custom action timeout (external browser / OAuth handoff).
    val opened = try {
        val opener = actionRegistry.urlOpener
        when {
            opener != null -> opener.open(url, isDeepLink, actionCtx.toPublic())
            actionRouter != null -> {
                actionRouter.dispatch(action, sourceNodeId)
                true
            }
            else -> ScreenActionRegistry.openSystemUrl(context, url, isDeepLink)
        }
    } catch (e: CancellationException) {
        throw e
    } catch (t: Throwable) {
        if (terminalFlag.get() || screenGeneration.get() != startGen) {
            suppressedLateActionCount.incrementAndGet()
            return ScreenActionDeliveryResult(callId, ScreenActionDeliveryStatus.STALE_SUPPRESSED)
        }
        lastActionMessage = "Failed to open URL: ${t.message}"
        return ScreenActionDeliveryResult(callId, ScreenActionDeliveryStatus.FAILED, message = t.message)
    }
    if (terminalFlag.get() || screenGeneration.get() != startGen) {
        suppressedLateActionCount.incrementAndGet()
        return ScreenActionDeliveryResult(callId, ScreenActionDeliveryStatus.STALE_SUPPRESSED)
    }
    lastActionMessage = if (opened) "Opened: $url" else "Unable to open URL."
    return ScreenActionDeliveryResult(
        callId,
        if (opened) ScreenActionDeliveryStatus.COMPLETED else ScreenActionDeliveryStatus.FAILED,
        value = url,
    )
}

private suspend fun ScreenPresentationSession.handleRequestReviewTap(
    callId: String,
    activity: Activity?,
): ScreenActionDeliveryResult {
    val startGen = screenGeneration.get()
    val targetActivity = activity ?: currentHostActivity()
    try {
        reviewRequester(targetActivity)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        // Ignore review prompt failures so flow execution continues cleanly.
    }
    if (terminalFlag.get() || isDismissed || screenGeneration.get() != startGen) {
        suppressedLateActionCount.incrementAndGet()
        return ScreenActionDeliveryResult(callId, ScreenActionDeliveryStatus.STALE_SUPPRESSED)
    }
    return ScreenActionDeliveryResult(callId, ScreenActionDeliveryStatus.COMPLETED)
}

private fun buildPostActionNavigate(action: JsonObject): JsonObject? {
    val targetScreen = action["screen"].jsonString()?.takeIf { it.isNotBlank() }
    val targetFlow = action["flow"].jsonString()?.takeIf { it.isNotBlank() }
    if (targetScreen == null && targetFlow == null) return null
    val stack = action["stack"].jsonString()?.takeIf { it.isNotBlank() } ?: "push"
    return buildJsonObject {
        put("type", "navigate")
        if (targetScreen != null) put("screen", targetScreen)
        if (targetFlow != null) put("flow", targetFlow)
        put("stack", stack)
    }
}

internal suspend fun defaultRequestPlayReview(activity: Activity?) {
    if (activity == null || activity.isFinishing || activity.isDestroyed) return
    try {
        val manager = ReviewManagerFactory.create(activity)
        val reviewInfo = manager.requestReviewFlow().awaitOrNull() ?: return
        if (activity.isFinishing || activity.isDestroyed) return
        manager.launchReviewFlow(activity, reviewInfo).awaitOrNull()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        // Ignore missing Play Services, non-Play devices, or Play review errors.
    }
}

private suspend fun <T> Task<T>.awaitOrNull(): T? = suspendCancellableCoroutine { cont ->
    addOnCompleteListener { task ->
        if (cont.isActive) {
            cont.resume(if (task.isSuccessful) task.result else null)
        }
    }
}

private suspend fun ScreenPresentationSession.handleCustomActionTap(
    callId: String,
    buttonKey: String?,
    action: JsonObject,
    sourceNodeId: String?,
): ScreenActionDeliveryResult {
    val name = (action["name"].jsonString() ?: action["action"].jsonString())
        ?.trim()
        ?.takeIf { it.isNotEmpty() }
        ?: return ScreenActionDeliveryResult(callId, ScreenActionDeliveryStatus.IGNORED)
    val payload = action["payload"]?.let { elem ->
        if (elem is JsonPrimitive) elem.contentOrNull else elem.toString()
    }
    val actionCtx = InternalScreenActionContext(
        presentationId = presentationId,
        callId = callId,
        name = name,
        payload = payload,
        screenId = NavigationStateMachine.activeScreenOf(navigationState),
        sourceNodeId = sourceNodeId,
    )
    val handler = actionRegistry.customHandler(name)
    val router = actionRouter
    if (handler == null && router == null) {
        if (terminalFlag.get() || isDismissed) {
            return ScreenActionDeliveryResult(callId, ScreenActionDeliveryStatus.IGNORED)
        }
        emitEvent(ScreenEvent.CustomAction(name = name, payload = payload))
        if (hasEventListener) {
            lastCustomActionStatus = ScreenActionDeliveryStatus.COMPLETED
            lastActionMessage = "customAction $name"
            return ScreenActionDeliveryResult(callId, ScreenActionDeliveryStatus.COMPLETED, value = payload)
        }
        lastCustomActionStatus = ScreenActionDeliveryStatus.UNAVAILABLE
        lastActionMessage = "No handler registered for '$name'."
        return ScreenActionDeliveryResult(callId, ScreenActionDeliveryStatus.UNAVAILABLE)
    }
    val prevBusy = busyActionKey
    val actionBusy = buttonKey?.let { "action:$it" }
    if (actionBusy != null && prevBusy == null) {
        busyActionKey = actionBusy
    }
    return try {
        executeCustomActionWithTimeout(
            callId = callId,
            actionCtx = actionCtx,
            timeoutMs = ScreenActionRegistry.CUSTOM_ACTION_TIMEOUT_MS,
        ) {
            if (handler != null) {
                handler.handle(actionCtx.toPublic())
            } else {
                router!!.dispatch(action, sourceNodeId)
                ScreenCustomActionResult.Completed()
            }
        }
    } finally {
        if (actionBusy != null && busyActionKey == actionBusy) {
            busyActionKey = null
        }
    }
}

private suspend fun ScreenPresentationSession.executeCustomActionWithTimeout(
    callId: String,
    actionCtx: InternalScreenActionContext,
    timeoutMs: Long,
    invoke: suspend () -> ScreenCustomActionResult,
): ScreenActionDeliveryResult {
    val outcome = CompletableDeferred<ScreenActionDeliveryResult>()
    val token = ActiveCallToken(
        presentationId = actionCtx.presentationId,
        callId = callId,
        screenGeneration = screenGeneration.get(),
        outcome = outcome,
    )
    activeCustomCalls[callId] = token

    val workJob = actionScope.launch {
        try {
            val raw = invoke()
            if (!token.active.compareAndSet(true, false)) {
                suppressedLateActionCount.incrementAndGet()
                lastActionMessage = "Late result suppressed (${actionCtx.name})"
                return@launch
            }
            activeCustomCalls.remove(callId, token)
            val result = if (isCallTokenValid(token)) {
                mapCustomActionResult(callId, raw)
            } else {
                suppressedLateActionCount.incrementAndGet()
                ScreenActionDeliveryResult(callId, ScreenActionDeliveryStatus.STALE_SUPPRESSED)
            }
            outcome.complete(result)
        } catch (_: CancellationException) {
            if (token.active.compareAndSet(true, false)) {
                activeCustomCalls.remove(callId, token)
                outcome.complete(ScreenActionDeliveryResult(callId, ScreenActionDeliveryStatus.CANCELLED))
            }
        } catch (t: Throwable) {
            if (!token.active.compareAndSet(true, false)) {
                suppressedLateActionCount.incrementAndGet()
                return@launch
            }
            activeCustomCalls.remove(callId, token)
            val result = if (isCallTokenValid(token)) {
                ScreenActionDeliveryResult(callId, ScreenActionDeliveryStatus.FAILED, message = t.message)
            } else {
                suppressedLateActionCount.incrementAndGet()
                ScreenActionDeliveryResult(callId, ScreenActionDeliveryStatus.STALE_SUPPRESSED)
            }
            outcome.complete(result)
        }
    }

    val timeoutJob = actionScope.launch {
        delay(timeoutMs)
        if (token.active.compareAndSet(true, false)) {
            activeCustomCalls.remove(callId, token)
            workJob.cancel()
            outcome.complete(
                ScreenActionDeliveryResult(
                    callId = callId,
                    status = ScreenActionDeliveryStatus.TIMED_OUT,
                    message = "Action '${actionCtx.name}' timed out after ${timeoutMs}ms.",
                ),
            )
        }
    }

    val finalResult = try {
        outcome.await()
    } finally {
        timeoutJob.cancel()
        workJob.cancel()
        if (token.active.compareAndSet(true, false)) {
            activeCustomCalls.remove(callId, token)
        }
    }

    if (finalResult.status != ScreenActionDeliveryStatus.STALE_SUPPRESSED && !terminalFlag.get()) {
        lastCustomActionStatus = finalResult.status
        lastActionMessage = when (finalResult.status) {
            ScreenActionDeliveryStatus.COMPLETED -> "Action '${actionCtx.name}' completed${finalResult.value?.let { ": $it" }.orEmpty()}"
            ScreenActionDeliveryStatus.CONFIRMATION_REQUIRED -> "Action '${actionCtx.name}' requires confirmation"
            ScreenActionDeliveryStatus.QUEUED -> "Action '${actionCtx.name}' queued"
            ScreenActionDeliveryStatus.PENDING -> "Action '${actionCtx.name}' pending"
            ScreenActionDeliveryStatus.TIMED_OUT -> "Action '${actionCtx.name}' timed out (15s cap)"
            ScreenActionDeliveryStatus.CANCELLED -> "Action '${actionCtx.name}' cancelled"
            ScreenActionDeliveryStatus.FAILED -> "Action '${actionCtx.name}' failed: ${finalResult.message.orEmpty()}"
            ScreenActionDeliveryStatus.IGNORED -> "Action '${actionCtx.name}' ignored"
            ScreenActionDeliveryStatus.UNAVAILABLE -> "Action '${actionCtx.name}' unavailable"
            ScreenActionDeliveryStatus.STALE_SUPPRESSED -> lastActionMessage
        }
        when (finalResult.status) {
            ScreenActionDeliveryStatus.COMPLETED ->
                emitEvent(ScreenEvent.CustomActionCompleted(actionCtx.name, finalResult.value))
            ScreenActionDeliveryStatus.FAILED, ScreenActionDeliveryStatus.TIMED_OUT ->
                emitEvent(ScreenEvent.CustomActionFailed(actionCtx.name, finalResult.message))
            else -> Unit
        }
    }
    return finalResult
}

private fun ScreenPresentationSession.isCallTokenValid(token: ActiveCallToken): Boolean =
    !terminalFlag.get() &&
        token.presentationId == presentationId &&
        token.screenGeneration == screenGeneration.get()

internal fun ScreenPresentationSession.invalidateActiveCustomCalls() {
    screenGeneration.incrementAndGet()
    val pending = activeCustomCalls.values.toList()
    activeCustomCalls.clear()
    for (token in pending) {
        if (token.active.compareAndSet(true, false)) {
            suppressedLateActionCount.incrementAndGet()
            token.outcome.complete(
                ScreenActionDeliveryResult(token.callId, ScreenActionDeliveryStatus.STALE_SUPPRESSED),
            )
        }
    }
}

private fun mapCustomActionResult(
    callId: String,
    raw: ScreenCustomActionResult,
): ScreenActionDeliveryResult = when (raw) {
    is ScreenCustomActionResult.Completed -> ScreenActionDeliveryResult(
        callId,
        ScreenActionDeliveryStatus.COMPLETED,
        value = raw.value,
    )
    ScreenCustomActionResult.Cancelled -> ScreenActionDeliveryResult(
        callId,
        ScreenActionDeliveryStatus.CANCELLED,
    )
    is ScreenCustomActionResult.Failed -> ScreenActionDeliveryResult(
        callId,
        ScreenActionDeliveryStatus.FAILED,
        message = raw.message,
    )
    ScreenCustomActionResult.Ignored -> ScreenActionDeliveryResult(
        callId,
        ScreenActionDeliveryStatus.IGNORED,
    )
    ScreenCustomActionResult.Denied -> ScreenActionDeliveryResult(
        callId,
        ScreenActionDeliveryStatus.IGNORED,
        message = "denied",
    )
    ScreenCustomActionResult.Restricted -> ScreenActionDeliveryResult(
        callId,
        ScreenActionDeliveryStatus.IGNORED,
        message = "restricted",
    )
    ScreenCustomActionResult.Unavailable -> ScreenActionDeliveryResult(
        callId,
        ScreenActionDeliveryStatus.UNAVAILABLE,
    )
}

