package com.appactor.ui.plugin

import android.app.Activity
import com.appactor.android.models.AppActorAttributeValue
import com.appactor.ui.AppActorUI
import com.appactor.ui.ScreenCustomActionHandler
import com.appactor.ui.ScreenCustomActionResult
import com.appactor.ui.ScreenEnvironment
import com.appactor.ui.ScreenEvent
import com.appactor.ui.ScreenOperationResult
import com.appactor.ui.ScreenPluginPresentationHandle
import com.appactor.ui.ScreenUrlOpener
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.UUID

internal interface UiPluginHandle {
    val id: String
    val isDismissed: Boolean
    fun dismiss()
}

private class LiveUiPluginHandle(
    private val handle: ScreenPluginPresentationHandle,
) : UiPluginHandle {
    override val id: String get() = handle.id
    override val isDismissed: Boolean get() = handle.isDismissed
    override fun dismiss() = handle.dismiss()
}

internal interface UiPluginHost {
    fun configure(
        environment: ScreenEnvironment?,
        appId: String?,
        fallbackScreens: Map<String, ByteArray>,
    )

    suspend fun preloadPlacement(
        placementKey: String,
        attributes: Map<String, AppActorAttributeValue>,
        timeoutMs: Long?,
    ): ScreenOperationResult<Unit>

    suspend fun presentPlacement(
        activity: Activity,
        placementKey: String,
        attributes: Map<String, AppActorAttributeValue>,
        timeoutMs: Long?,
        onEvent: (ScreenEvent) -> Unit,
    ): ScreenOperationResult<UiPluginHandle>

    suspend fun presentPreview(
        activity: Activity,
        tokenOrUrl: String,
        timeoutMs: Long?,
        onEvent: (ScreenEvent) -> Unit,
    ): ScreenOperationResult<UiPluginHandle>

    fun registerScreenAction(name: String, handler: ScreenCustomActionHandler): AutoCloseable

    fun registerUrlOpener(opener: ScreenUrlOpener?): AutoCloseable
}

private object LiveAppActorUiHost : UiPluginHost {
    override fun configure(
        environment: ScreenEnvironment?,
        appId: String?,
        fallbackScreens: Map<String, ByteArray>,
    ) {
        AppActorUI.configure(
            environment = environment,
            appId = appId,
            fallbackScreens = fallbackScreens,
        )
    }

    override suspend fun preloadPlacement(
        placementKey: String,
        attributes: Map<String, AppActorAttributeValue>,
        timeoutMs: Long?,
    ): ScreenOperationResult<Unit> = AppActorUI.preloadPlacement(
        placementKey = placementKey,
        attributes = attributes,
        timeoutMs = timeoutMs,
    )

    override suspend fun presentPlacement(
        activity: Activity,
        placementKey: String,
        attributes: Map<String, AppActorAttributeValue>,
        timeoutMs: Long?,
        onEvent: (ScreenEvent) -> Unit,
    ): ScreenOperationResult<UiPluginHandle> {
        return when (
            val result = AppActorUI.presentPlacementForPlugin(
                activity = activity,
                placementKey = placementKey,
                attributes = attributes,
                timeoutMs = timeoutMs,
                dismissOnPurchase = false,
                onEvent = onEvent,
            )
        ) {
            is ScreenOperationResult.Success -> ScreenOperationResult.Success(LiveUiPluginHandle(result.value))
            is ScreenOperationResult.Failure -> result
        }
    }

    override suspend fun presentPreview(
        activity: Activity,
        tokenOrUrl: String,
        timeoutMs: Long?,
        onEvent: (ScreenEvent) -> Unit,
    ): ScreenOperationResult<UiPluginHandle> {
        return when (
            val result = AppActorUI.presentPreviewForPlugin(
                activity = activity,
                tokenOrUrl = tokenOrUrl,
                timeoutMs = timeoutMs,
                dismissOnPurchase = false,
                onEvent = onEvent,
            )
        ) {
            is ScreenOperationResult.Success -> ScreenOperationResult.Success(LiveUiPluginHandle(result.value))
            is ScreenOperationResult.Failure -> result
        }
    }

    override fun registerScreenAction(name: String, handler: ScreenCustomActionHandler): AutoCloseable =
        AppActorUI.registerScreenAction(name, handler)

    override fun registerUrlOpener(opener: ScreenUrlOpener?): AutoCloseable =
        AppActorUI.registerUrlOpener(opener)
}

internal class UiPluginRouter(
    private val activityProvider: () -> Activity?,
    private val listenerProvider: () -> UiPluginEventListener?,
    private val host: UiPluginHost = LiveAppActorUiHost,
) {
    private val stateLock = Any()
    private val activeHandles = LinkedHashMap<String, UiPluginHandle>()
    private val dismissedIds = LinkedHashSet<String>()

    private val handlerLock = Any()
    private val actionRegistrations = HashMap<String, AutoCloseable>()
    private var urlOpenerRegistration: AutoCloseable? = null

    private val pendingActions = UiPluginPendingCalls<ScreenCustomActionResult>(
        defaultOnCancel = ScreenCustomActionResult.Unavailable,
    )
    private val pendingUrlOpens = UiPluginPendingCalls(defaultOnCancel = false)

    suspend fun route(method: String, rawJson: String): String {
        if (method !in UiPluginModels.METHODS) {
            return UiPluginResult.error(
                code = UiPluginModels.ERROR_UNKNOWN_METHOD,
                message = "Unknown UI bridge method '$method'.",
            )
        }
        val params = try {
            UiPluginModels.parseObject(rawJson)
        } catch (error: UiPluginDecodeException) {
            return UiPluginResult.error(
                code = UiPluginModels.ERROR_DECODING_FAILED,
                message = "Invalid request payload.",
                detail = error.detail,
            )
        }

        val requiredCapabilities = try {
            UiPluginModels.optionalStringArray(params, "required_capabilities")
        } catch (error: UiPluginDecodeException) {
            return UiPluginResult.error(
                code = UiPluginModels.ERROR_DECODING_FAILED,
                message = "Invalid required_capabilities field.",
                detail = error.detail,
            )
        }
        if (requiredCapabilities != null) {
            val missing = requiredCapabilities.filterNot { it in UiPluginModels.CAPABILITY_SET }.distinct()
            if (missing.isNotEmpty()) {
                return UiPluginResult.error(
                    code = UiPluginModels.ERROR_UNSUPPORTED_CAPABILITY,
                    message = "Required UI capabilities are not supported.",
                    detail = missing.joinToString(", "),
                )
            }
        }

        return try {
            when (method) {
                "get_ui_bridge_info" -> UiPluginResult.success(UiPluginModels.encodeBridgeInfo())
                "check_ui_capabilities" -> handleCheckCapabilities(params)
                "configure_ui" -> handleConfigureUi(params)
                "preload_placement" -> handlePreloadPlacement(params)
                "present_placement" -> handlePresentPlacement(params)
                "present_preview" -> handlePresentPreview(params)
                "dismiss_screen" -> handleDismissScreen(params)
                "register_screen_action" -> handleRegisterScreenAction(params)
                "unregister_screen_action" -> handleUnregisterScreenAction(params)
                "complete_screen_action" -> handleCompleteScreenAction(params)
                "set_permission_handler_enabled" -> handleSetPermissionHandlerEnabled(params)
                "complete_permission_request" -> handleCompletePermissionRequest(params)
                "set_url_opener_enabled" -> handleSetUrlOpenerEnabled(params)
                "complete_url_open" -> handleCompleteUrlOpen(params)
                "recover_presentation" -> handleRecoverPresentation(params)
                else -> UiPluginResult.error(
                    code = UiPluginModels.ERROR_UNKNOWN_METHOD,
                    message = "Unknown UI bridge method '$method'.",
                )
            }
        } catch (error: UiPluginDecodeException) {
            UiPluginResult.error(
                code = UiPluginModels.ERROR_DECODING_FAILED,
                message = "Invalid request payload.",
                detail = error.detail,
            )
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            UiPluginResult.error(
                code = UiPluginModels.ERROR_SCREEN_FAILED,
                message = error.message ?: "UI bridge operation failed.",
                detail = error.javaClass.simpleName,
            )
        }
    }

    private fun handleCheckCapabilities(params: JsonObject): String {
        val required = UiPluginModels.requireStringArray(params, "required")
        val missing = required.filterNot { it in UiPluginModels.CAPABILITY_SET }.distinct()
        return UiPluginResult.success(
            buildJsonObject {
                put("supported", missing.isEmpty())
                put("missing", JsonArray(missing.map(::JsonPrimitive)))
            },
        )
    }

    private fun handleConfigureUi(params: JsonObject): String {
        val environmentRaw = UiPluginModels.optionalString(params, "environment")
        val environment = when (environmentRaw) {
            null -> null
            "production" -> ScreenEnvironment.PRODUCTION
            "sandbox" -> ScreenEnvironment.SANDBOX
            else -> throw UiPluginDecodeException("Field 'environment' must be 'production' or 'sandbox'.")
        }
        val appId = UiPluginModels.optionalString(params, "app_id")
        val fallbackScreens = UiPluginModels.parseFallbackScreens(params)
        host.configure(environment = environment, appId = appId, fallbackScreens = fallbackScreens)
        return UiPluginResult.successVoid()
    }

    private suspend fun handlePreloadPlacement(params: JsonObject): String {
        val placementKey = UiPluginModels.requireNonBlankString(params, "placement_key")
        val attributes = UiPluginModels.parseAttributes(params)
        val timeoutMs = UiPluginModels.optionalTimeoutMs(params, "timeout_ms")
        return when (val result = host.preloadPlacement(placementKey, attributes, timeoutMs)) {
            is ScreenOperationResult.Success -> UiPluginResult.successVoid()
            is ScreenOperationResult.Failure -> UiPluginResult.fromScreenError(result.error)
        }
    }

    private suspend fun handlePresentPlacement(params: JsonObject): String {
        val placementKey = UiPluginModels.requireNonBlankString(params, "placement_key")
        val attributes = UiPluginModels.parseAttributes(params)
        val timeoutMs = UiPluginModels.optionalTimeoutMs(params, "timeout_ms")
        UiPluginModels.optionalBoolean(params, "animated")

        val activity = liveActivity()
            ?: return UiPluginResult.error(
                code = UiPluginModels.ERROR_MISSING_ACTIVITY,
                message = "No live Activity available. Call AppActorUIPlugin.setActivity() first.",
            )

        return presentWithEventBuffer { onEvent ->
            host.presentPlacement(
                activity = activity,
                placementKey = placementKey,
                attributes = attributes,
                timeoutMs = timeoutMs,
                onEvent = onEvent,
            )
        }
    }

    private suspend fun handlePresentPreview(params: JsonObject): String {
        val tokenOrUrl = UiPluginModels.requireNonBlankString(params, "token_or_url")
        val timeoutMs = UiPluginModels.optionalTimeoutMs(params, "timeout_ms")
        UiPluginModels.optionalBoolean(params, "animated")

        val activity = liveActivity()
            ?: return UiPluginResult.error(
                code = UiPluginModels.ERROR_MISSING_ACTIVITY,
                message = "No live Activity available. Call AppActorUIPlugin.setActivity() first.",
            )

        return presentWithEventBuffer { onEvent ->
            host.presentPreview(
                activity = activity,
                tokenOrUrl = tokenOrUrl,
                timeoutMs = timeoutMs,
                onEvent = onEvent,
            )
        }
    }

    private suspend fun presentWithEventBuffer(
        launch: suspend ((ScreenEvent) -> Unit) -> ScreenOperationResult<UiPluginHandle>,
    ): String {
        val bufferLock = Any()
        var resolvedId: String? = null
        val bufferedEvents = mutableListOf<ScreenEvent>()

        val result = launch { event ->
            val targetId = synchronized(bufferLock) {
                val id = resolvedId
                if (id == null) {
                    bufferedEvents.add(event)
                }
                id
            }
            if (targetId != null) {
                processScreenEvent(targetId, event)
            }
        }

        return when (result) {
            is ScreenOperationResult.Failure -> UiPluginResult.fromScreenError(result.error)
            is ScreenOperationResult.Success -> {
                val handle = result.value
                val pendingEvents: List<ScreenEvent>
                synchronized(bufferLock) {
                    resolvedId = handle.id
                    pendingEvents = bufferedEvents.toList()
                    bufferedEvents.clear()
                }
                val alreadyDismissed = handle.isDismissed || pendingEvents.any { it is ScreenEvent.Dismissed }
                val shouldCancelPending = synchronized(stateLock) {
                    if (alreadyDismissed) {
                        activeHandles.remove(handle.id)
                        recordDismissedLocked(handle.id)
                        activeHandles.isEmpty()
                    } else {
                        dismissedIds.remove(handle.id)
                        activeHandles[handle.id] = handle
                        false
                    }
                }
                if (shouldCancelPending) {
                    cancelAllPendingCalls()
                }
                for (event in pendingEvents) {
                    processScreenEvent(handle.id, event)
                }
                UiPluginResult.success(
                    buildJsonObject {
                        put("presentation_id", handle.id)
                    },
                )
            }
        }
    }

    private fun handleDismissScreen(params: JsonObject): String {
        val presentationId = UiPluginModels.optionalNonBlankString(params, "presentation_id")
        val target: UiPluginHandle?
        val alreadyDismissed: Boolean
        val shouldCancelPending: Boolean
        synchronized(stateLock) {
            val resolvedKey = presentationId ?: activeHandles.keys.lastOrNull()
            target = if (resolvedKey != null) activeHandles.remove(resolvedKey) else null
            if (target != null) {
                alreadyDismissed = target.isDismissed
                recordDismissedLocked(target.id)
                shouldCancelPending = activeHandles.isEmpty()
            } else {
                alreadyDismissed = false
                shouldCancelPending = false
            }
        }
        if (shouldCancelPending) {
            cancelAllPendingCalls()
        }
        if (target == null || alreadyDismissed) {
            return UiPluginResult.success(
                buildJsonObject {
                    put("dismissed", false)
                },
            )
        }
        target.dismiss()
        return UiPluginResult.success(
            buildJsonObject {
                put("dismissed", true)
            },
        )
    }

    private fun handleRegisterScreenAction(params: JsonObject): String {
        val name = UiPluginModels.requireNonBlankString(params, "name").trim()
        val registration = host.registerScreenAction(name) { context ->
            val listener = listenerProvider() ?: return@registerScreenAction ScreenCustomActionResult.Unavailable
            val callId = UUID.randomUUID().toString()
            val actionId = UUID.randomUUID().toString()
            val deferred = pendingActions.register(callId, actionId, group = name)
            val eventJson = UiPluginModels.encodeScreenActionRequested(
                callId = callId,
                actionId = actionId,
                name = context.name,
                screenId = context.screenId,
                payload = context.payload,
            )
            try {
                listener.onEvent(UiPluginModels.EVENT_SCREEN_ACTION_REQUESTED, eventJson)
            } catch (error: CancellationException) {
                pendingActions.cancel(callId)
                throw error
            } catch (error: Throwable) {
                pendingActions.cancel(callId)
                return@registerScreenAction ScreenCustomActionResult.Failed(error.message)
            }
            try {
                deferred.await()
            } finally {
                pendingActions.cancel(callId)
            }
        }
        val previous = synchronized(handlerLock) {
            actionRegistrations.put(name, registration)
        }
        previous?.close()
        return UiPluginResult.successVoid()
    }

    private fun handleUnregisterScreenAction(params: JsonObject): String {
        val name = UiPluginModels.requireNonBlankString(params, "name").trim()
        val previous = synchronized(handlerLock) {
            actionRegistrations.remove(name)
        }
        previous?.close()
        pendingActions.cancelGroup(name, ScreenCustomActionResult.Unavailable)
        return UiPluginResult.successVoid()
    }

    private fun handleCompleteScreenAction(params: JsonObject): String {
        val callId = UiPluginModels.requireNonBlankString(params, "call_id")
        val actionId = UiPluginModels.optionalNonBlankString(params, "action_id")
        val status = UiPluginModels.requireNonBlankString(params, "status")
        val value = UiPluginModels.optionalString(params, "value")
        val message = UiPluginModels.optionalString(params, "message")
        val result = UiPluginModels.parseCustomActionResult(status, value, message)
        val accepted = pendingActions.complete(callId, result, expectedActionId = actionId)
        return UiPluginResult.success(
            buildJsonObject {
                put("accepted", accepted)
            },
        )
    }

    private fun handleSetPermissionHandlerEnabled(params: JsonObject): String {
        UiPluginModels.requireBoolean(params, "enabled")
        return UiPluginResult.successVoid()
    }

    private fun handleCompletePermissionRequest(params: JsonObject): String {
        UiPluginModels.requireNonBlankString(params, "call_id")
        UiPluginModels.parsePermissionStatus(
            UiPluginModels.requireNonBlankString(params, "status"),
        )
        return UiPluginResult.success(
            buildJsonObject {
                put("accepted", false)
            },
        )
    }

    private fun handleSetUrlOpenerEnabled(params: JsonObject): String {
        val enabled = UiPluginModels.requireBoolean(params, "enabled")
        var toClose: AutoCloseable? = null
        synchronized(handlerLock) {
            if (enabled) {
                if (urlOpenerRegistration == null) {
                    urlOpenerRegistration = host.registerUrlOpener { url, isDeepLink, context ->
                        val listener = listenerProvider() ?: return@registerUrlOpener false
                        val callId = UUID.randomUUID().toString()
                        val deferred = pendingUrlOpens.register(callId)
                        val eventJson = UiPluginModels.encodeScreenUrlOpenRequested(
                            callId = callId,
                            url = url,
                            isDeepLink = isDeepLink,
                            screenId = context.screenId,
                        )
                        try {
                            listener.onEvent(UiPluginModels.EVENT_SCREEN_URL_OPEN_REQUESTED, eventJson)
                        } catch (error: CancellationException) {
                            pendingUrlOpens.cancel(callId)
                            throw error
                        } catch (_: Throwable) {
                            pendingUrlOpens.cancel(callId)
                            return@registerUrlOpener false
                        }
                        try {
                            deferred.await()
                        } finally {
                            pendingUrlOpens.cancel(callId)
                        }
                    }
                }
            } else {
                toClose = urlOpenerRegistration
                urlOpenerRegistration = null
            }
        }
        if (!enabled) {
            toClose?.close()
            pendingUrlOpens.cancelAll()
        }
        return UiPluginResult.successVoid()
    }

    private fun handleCompleteUrlOpen(params: JsonObject): String {
        val callId = UiPluginModels.requireNonBlankString(params, "call_id")
        val opened = UiPluginModels.requireBoolean(params, "opened")
        val accepted = pendingUrlOpens.complete(callId, opened)
        return UiPluginResult.success(
            buildJsonObject {
                put("accepted", accepted)
            },
        )
    }

    private fun handleRecoverPresentation(params: JsonObject): String {
        val presentationId = UiPluginModels.requireNonBlankString(params, "presentation_id")
        val state = synchronized(stateLock) {
            val handle = activeHandles[presentationId]
            when {
                handle != null && !handle.isDismissed -> "active"
                handle != null -> {
                    activeHandles.remove(presentationId)
                    recordDismissedLocked(presentationId)
                    "dismissed"
                }
                presentationId in dismissedIds -> "dismissed"
                else -> "process_lost"
            }
        }
        return UiPluginResult.success(
            buildJsonObject {
                put("presentation_id", presentationId)
                put("state", state)
            },
        )
    }

    private fun processScreenEvent(presentationId: String, event: ScreenEvent) {
        if (event is ScreenEvent.Dismissed) {
            val shouldCancelPending = synchronized(stateLock) {
                activeHandles.remove(presentationId)
                recordDismissedLocked(presentationId)
                activeHandles.isEmpty()
            }
            if (shouldCancelPending) {
                cancelAllPendingCalls()
            }
        }
        val listener = listenerProvider() ?: return
        val eventJson = UiPluginModels.encodeScreenEvent(presentationId, event)
        listener.onEvent(UiPluginModels.EVENT_SCREEN_EVENT, eventJson)
    }

    internal fun cancelAllPendingCalls() {
        pendingActions.cancelAll()
        pendingUrlOpens.cancelAll()
    }

    private fun recordDismissedLocked(presentationId: String) {
        dismissedIds.remove(presentationId)
        dismissedIds.add(presentationId)
        while (dismissedIds.size > MAX_DISMISSED_IDS) {
            val iterator = dismissedIds.iterator()
            if (iterator.hasNext()) {
                iterator.next()
                iterator.remove()
            }
        }
    }

    private fun liveActivity(): Activity? =
        activityProvider()?.takeIf { !it.isFinishing && !it.isDestroyed }

    private companion object {
        const val MAX_DISMISSED_IDS: Int = 64
    }
}
