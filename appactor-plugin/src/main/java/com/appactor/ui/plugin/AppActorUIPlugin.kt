package com.appactor.ui.plugin

import android.app.Activity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.lang.ref.WeakReference

/** Cross-platform bridge entry point for presenting and controlling AppActor screens. */
public object AppActorUIPlugin {

    @Volatile
    internal var activityRef: WeakReference<Activity>? = null
        private set

    @Volatile
    private var _eventListener: UiPluginEventListener? = null

    /** Listener receiving serialized UI bridge events. */
    public var eventListener: UiPluginEventListener?
        get() = _eventListener
        set(value) {
            _eventListener = value
            if (value == null) {
                router.cancelAllPendingCalls()
            }
        }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    @Volatile
    internal var router: UiPluginRouter = UiPluginRouter(
        activityProvider = { activityRef?.get() },
        listenerProvider = { _eventListener },
    )

    /** Sets the current host [Activity] using a weak reference. */
    public fun setActivity(activity: Activity?) {
        activityRef = activity?.let { WeakReference(it) }
    }

    /** Executes a UI bridge method with a JSON payload and returns a JSON response envelope. */
    public suspend fun execute(method: String, json: String): String {
        return router.route(method, json)
    }

    /** Callback-based entry point for platform channels. */
    @JvmStatic
    public fun execute(method: String, json: String, callback: (String) -> Unit) {
        scope.launch {
            val result = try {
                execute(method, json)
            } catch (failure: Throwable) {
                val error = UiPluginResult.error(
                    code = UiPluginModels.ERROR_SCREEN_FAILED,
                    message = failure.message ?: "Request failed",
                    detail = failure.javaClass.simpleName,
                )
                callback(error)
                if (failure is CancellationException && !scope.isActive) throw failure
                return@launch
            }
            callback(result)
        }
    }
}
