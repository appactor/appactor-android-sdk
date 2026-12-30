package com.appactor.plugin.infrastructure

import com.appactor.android.api.AppActor
import com.appactor.plugin.AppActorPlugin
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

internal object PluginIdentityTokenBridge {

    internal const val DEFAULT_TIMEOUT_MS: Long = 15_000L

    @Volatile
    internal var timeoutMs: Long = DEFAULT_TIMEOUT_MS

    private sealed interface Outcome {
        class Token(val value: String?) : Outcome {
            override fun toString(): String = "Token([REDACTED])"
        }

        data class Error(val message: String) : Outcome
    }

    @Serializable
    private data class IdentityTokenRequestedPayload(
        @SerialName("call_id") val callId: String,
        @SerialName("force_refresh") val forceRefresh: Boolean,
    )

    private val pending = ConcurrentHashMap<String, CompletableDeferred<Outcome>>()

    fun setEnabled(enabled: Boolean) {
        if (enabled) {
            AppActor.setIdentityTokenProvider { forceRefresh ->
                requestToken(forceRefresh)
            }
        } else {
            AppActor.setIdentityTokenProvider(null)
            cancelAll("Identity token provider disabled.")
        }
    }

    fun complete(callId: String, token: String?, error: String?): Boolean {
        val deferred = pending.remove(callId) ?: return false
        val normalizedError = error?.trim()?.takeIf { it.isNotEmpty() }
        val outcome = if (normalizedError != null) {
            Outcome.Error(normalizedError)
        } else {
            Outcome.Token(token)
        }
        return deferred.complete(outcome)
    }

    fun cancelAll(reason: String = "Identity token request cancelled.") {
        val snapshot = pending.entries.toList()
        for ((callId, deferred) in snapshot) {
            if (pending.remove(callId, deferred)) {
                deferred.complete(Outcome.Error(reason))
            }
        }
    }

    internal fun activeCount(): Int = pending.size

    private suspend fun requestToken(forceRefresh: Boolean): String? {
        val listener = AppActorPlugin.eventListener
            ?: throw IllegalStateException("No identity token listener is attached.")

        val callId = UUID.randomUUID().toString().lowercase(Locale.ROOT)
        val deferred = CompletableDeferred<Outcome>()
        pending[callId] = deferred
        deferred.invokeOnCompletion {
            pending.remove(callId, deferred)
        }

        val payloadJson = PluginCoder.json.encodeToString(
            IdentityTokenRequestedPayload.serializer(),
            IdentityTokenRequestedPayload(
                callId = callId,
                forceRefresh = forceRefresh,
            ),
        )

        val outcome = try {
            listener.onEvent("identity_token_requested", payloadJson)
            withTimeoutOrNull(timeoutMs) { deferred.await() }
        } catch (throwable: Throwable) {
            deferred.cancel()
            throw throwable
        } finally {
            pending.remove(callId, deferred)
        }

        if (outcome == null) {
            throw IllegalStateException("Identity token request timed out.")
        }

        return when (outcome) {
            is Outcome.Token -> outcome.value?.trim()?.takeIf { it.isNotEmpty() }
            is Outcome.Error -> throw IllegalStateException(outcome.message)
        }
    }
}
