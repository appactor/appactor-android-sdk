package com.appactor.android.storage

import java.io.File
import android.content.Context
import com.appactor.android.backend.client.AppActorBackendJson
import com.appactor.android.billing.AppActorStorePurchase
import com.appactor.android.internal.logging.AppActorLogger
import kotlinx.serialization.Serializable
import java.security.MessageDigest

@Serializable
internal data class AppActorPlayPurchaseSnapshotEntry(
    val purchaseToken: String,
    val productId: String,
    val productType: String,
    val orderId: String? = null,
    val isAutoRenewing: Boolean? = null,
    val basePlanId: String? = null,
)

@Serializable
internal data class AppActorStoredPlaySnapshot(
    val seeded: Boolean = true,
    val entries: Map<String, AppActorPlayPurchaseSnapshotEntry> = emptyMap(),
)

/**
 * Lightweight per-user snapshot of active Google Play purchases used to detect webhook-less
 * lifecycle transitions (renewals via orderId changes, auto-renew cancellations, new purchases,
 * and vanished subscriptions) across launches and foreground transitions.
 */
internal class AppActorPlaySnapshotStore(
    context: Context,
    directory: File = AppActorProjectStorage.root(context),
) {
    private companion object {
        const val PREFS_NAME = "appactor_play_snapshots"
        const val TAG = "PlaySnapshotStore"
    }

    private val lock = Any()
    private val prefs = context.appActorPreferences(PREFS_NAME, directory)
    private var wiped = false

    fun loadSnapshot(appUserId: String): AppActorStoredPlaySnapshot? = synchronized(lock) {
        if (wiped) return null
        val key = storageKey(appUserId)
        val raw = prefs.getString(key, null) ?: return null
        return runCatching {
            AppActorBackendJson.instance.decodeFromString<AppActorStoredPlaySnapshot>(raw)
        }.onFailure {
            AppActorLogger.warn("[$TAG] Failed to decode Play snapshot for user; clearing.")
            runCatching {
                prefs.edit().remove(key).apply()
            }.onFailure { error ->
                AppActorLogger.warn("[$TAG] Failed to clear corrupt Play snapshot: ${error.message}")
            }
        }.getOrNull()
    }

    fun saveSnapshot(
        appUserId: String,
        purchases: Collection<AppActorStorePurchase>,
    ) = synchronized(lock) {
        if (wiped) return
        val snapshot = AppActorStoredPlaySnapshot(
            seeded = true,
            entries = purchases.map { it.toSnapshotEntry() }.associateBy { it.purchaseToken },
        )
        writeSnapshotLocked(appUserId, snapshot)
    }

    fun mergePurchases(
        appUserId: String,
        purchases: Collection<AppActorStorePurchase>,
    ) = synchronized(lock) {
        if (wiped || purchases.isEmpty()) return
        val existingEntries = loadSnapshotUnlocked(appUserId)?.entries.orEmpty().toMutableMap()
        purchases.forEach { purchase ->
            val entry = purchase.toSnapshotEntry()
            existingEntries[entry.purchaseToken] = entry
        }
        writeSnapshotLocked(
            appUserId = appUserId,
            snapshot = AppActorStoredPlaySnapshot(seeded = true, entries = existingEntries),
        )
    }

    fun wipe() = synchronized(lock) {
        wiped = true
        prefs.edit().clear().apply()
    }

    private fun loadSnapshotUnlocked(appUserId: String): AppActorStoredPlaySnapshot? {
        val raw = prefs.getString(storageKey(appUserId), null) ?: return null
        return runCatching {
            AppActorBackendJson.instance.decodeFromString<AppActorStoredPlaySnapshot>(raw)
        }.getOrNull()
    }

    private fun writeSnapshotLocked(appUserId: String, snapshot: AppActorStoredPlaySnapshot) {
        val encoded = runCatching {
            AppActorBackendJson.instance.encodeToString(snapshot)
        }.getOrNull() ?: return
        runCatching {
            prefs.edit().putString(storageKey(appUserId), encoded).apply()
        }.onFailure { error ->
            AppActorLogger.warn("[$TAG] Failed to persist Play snapshot: ${error.message}")
        }
    }

    private fun storageKey(appUserId: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(appUserId.toByteArray(Charsets.UTF_8))
        return "snapshot_" + digest.joinToString("") { "%02x".format(it) }
    }
}

private fun AppActorStorePurchase.toSnapshotEntry(): AppActorPlayPurchaseSnapshotEntry {
    return AppActorPlayPurchaseSnapshotEntry(
        purchaseToken = purchaseToken,
        productId = productId,
        productType = productType.wireValue,
        orderId = orderId,
        isAutoRenewing = isAutoRenewing,
        basePlanId = basePlanId,
    )
}
