package com.appactor.ui

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import com.appactor.android.models.AppActorAttributeValue
import com.appactor.screens.ActionResultNormalizer
import java.util.concurrent.ConcurrentHashMap

/**
 * Internal action context carrying correlation fields (`presentationId`, `callId`, `sourceNodeId`).
 * Only [toPublic] is exposed to host-registered handlers.
 */
internal data class InternalScreenActionContext(
    val presentationId: String,
    val callId: String,
    val name: String,
    val payload: String? = null,
    val screenId: String? = null,
    val sourceNodeId: String? = null,
) {
    fun toPublic(
        params: Map<String, AppActorAttributeValue> = emptyMap(),
        answers: Map<String, AppActorAttributeValue> = emptyMap(),
    ): ScreenActionContext = ScreenActionContext(
        name = name,
        screenId = screenId,
        payload = payload,
        params = params,
        answers = answers,
    )
}

/**
 * Internal outcome status produced when a screen action finishes or is suppressed.
 */
internal enum class ScreenActionDeliveryStatus {
    COMPLETED,
    CONFIRMATION_REQUIRED,
    QUEUED,
    PENDING,
    TIMED_OUT,
    CANCELLED,
    DENIED,
    RESTRICTED,
    FAILED,
    IGNORED,
    STALE_SUPPRESSED,
    UNAVAILABLE,
}

/**
 * Internal correlated result of dispatching a screen action.
 */
internal data class ScreenActionDeliveryResult(
    val callId: String,
    val status: ScreenActionDeliveryStatus,
    val value: String? = null,
    val message: String? = null,
)

/**
 * Thread-safe registry backing [AppActorUI.registerScreenAction] and URL opener.
 */
internal class ScreenActionRegistry {
    private val customHandlers = ConcurrentHashMap<String, ScreenCustomActionHandler>()

    @Volatile
    var urlOpener: ScreenUrlOpener? = null

    fun registerCustomAction(name: String, handler: ScreenCustomActionHandler): AutoCloseable {
        val key = name.trim()
        require(key.isNotEmpty()) { "Screen action name must not be blank." }
        customHandlers[key] = handler
        return AutoCloseable {
            customHandlers.remove(key, handler)
        }
    }

    fun unregisterCustomAction(name: String) {
        val key = name.trim()
        if (key.isNotEmpty()) {
            customHandlers.remove(key)
        }
    }

    fun customHandler(name: String): ScreenCustomActionHandler? = customHandlers[name.trim()]

    fun registerUrlOpener(opener: ScreenUrlOpener?): AutoCloseable {
        urlOpener = opener
        return AutoCloseable {
            if (urlOpener === opener) {
                urlOpener = null
            }
        }
    }

    fun clearAll() {
        customHandlers.clear()
        urlOpener = null
    }

    companion object {
        const val CUSTOM_ACTION_TIMEOUT_MS: Long = 15_000L

        /**
         * Launches an external validated URL using `Intent.ACTION_VIEW` with safe error handling.
         * Never throws on missing browser activities or security restrictions.
         */
        fun openSystemUrl(
            context: Context?,
            url: String,
            isDeepLink: Boolean,
        ): Boolean {
            val valid = if (isDeepLink) {
                ActionResultNormalizer.isDeepLinkUrl(url)
            } else {
                ActionResultNormalizer.isHttpsUrl(url)
            }
            if (!valid || context == null) return false
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                addCategory(Intent.CATEGORY_BROWSABLE)
                if (context !is Activity) {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            }
            return try {
                context.startActivity(intent)
                true
            } catch (_: ActivityNotFoundException) {
                false
            } catch (_: SecurityException) {
                false
            } catch (_: Throwable) {
                false
            }
        }
    }
}
