package com.appactor.ui.plugin

import kotlinx.coroutines.CompletableDeferred
import java.util.concurrent.ConcurrentHashMap

/**
 * Thread-safe single-completion coordinator for pending host callbacks correlated by `call_id`
 * and optional `action_id`. Duplicate, mismatched, or late replies return `false`.
 */
internal class UiPluginPendingCalls<T>(
    private val defaultOnCancel: T,
) {
    private class Entry<T>(
        val actionId: String?,
        val group: String?,
        val deferred: CompletableDeferred<T>,
    )

    private val pending = ConcurrentHashMap<String, Entry<T>>()

    fun register(
        callId: String,
        actionId: String? = null,
        group: String? = null,
    ): CompletableDeferred<T> {
        val deferred = CompletableDeferred<T>()
        val entry = Entry(actionId = actionId, group = group, deferred = deferred)
        pending[callId] = entry
        deferred.invokeOnCompletion {
            pending.remove(callId, entry)
        }
        return deferred
    }

    fun complete(callId: String, result: T, expectedActionId: String? = null): Boolean {
        val entry = pending[callId] ?: return false
        if (expectedActionId != null && entry.actionId != expectedActionId) {
            return false
        }
        if (!pending.remove(callId, entry)) {
            return false
        }
        return entry.deferred.complete(result)
    }

    fun cancel(callId: String) {
        val entry = pending.remove(callId) ?: return
        entry.deferred.complete(defaultOnCancel)
    }

    fun cancelGroup(group: String, value: T = defaultOnCancel) {
        val snapshot = pending.entries.toList()
        for ((callId, entry) in snapshot) {
            if (entry.group == group && pending.remove(callId, entry)) {
                entry.deferred.complete(value)
            }
        }
    }

    fun cancelAll() {
        val snapshot = pending.entries.toList()
        for ((callId, entry) in snapshot) {
            if (pending.remove(callId, entry)) {
                entry.deferred.complete(defaultOnCancel)
            }
        }
    }

    fun activeCount(): Int = pending.size
}
