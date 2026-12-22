package com.appactor.android.storage

import android.content.Context
import android.util.AtomicFile
import com.appactor.android.cache.AppActorCacheResource
import com.appactor.android.internal.logging.AppActorLogger
import java.io.File
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** Only the first key may claim the old files. Its root is stable across key changes and reset. */
internal object AppActorProjectStorage {
    fun root(context: Context) = File(context.noBackupFilesDir, "appactor")

    @Synchronized
    fun open(context: Context, apiKey: String): File {
        val root = root(context)
        val scope = AppActorCacheResource.apiKeyScopeHash(apiKey)
        val marker = AtomicFile(File(root, "legacy_scope"))
        val owner = try {
            marker.readFully().decodeToString()
        } catch (missing: java.io.FileNotFoundException) {
            if (marker.baseFile.exists()) throw missing
            marker.writeAtomically(scope.encodeToByteArray(), verify = true)
            scope
        }
        if (owner != scope) {
            // A damaged marker cannot prove who owns the legacy identity or receipts.
            if (!owner.matches(Regex("[0-9a-f]{16}"))) {
                AppActorLogger.warn("Invalid legacy project marker. Keeping legacy data isolated.")
            }
            return File(root, "projects/$scope")
        }
        migrateReceipts(context)
        // Also migrate stores that the host might not use until a later session.
        context.appActorPreferences(
            name = "appactor_identity",
            directory = root,
            shouldMigrateKey = { it != "appactor_billing_install_referrer" },
            quarantineCorrupt = false,
        )
        for (name in listOf("appactor_play_snapshots", "appactor_token_plans",
            "appactor_experiment_exposures", "com.appactor.android.pending_purchases")) {
            context.appActorPreferences(name, root)
        }
        return root
    }

    @Synchronized
    fun migrateReceipts(context: Context): File {
        val root = root(context)
        val legacy = File(context.filesDir, "appactor")
        for (name in listOf("receipt_queue.json", "receipt_queue.json.corrupt", "posted_ledger.json")) {
            val source = File(legacy, name)
            if (!source.isFile) continue
            root.mkdirs()
            val destination = File(root, name)
            if (destination.exists()) {
                // A copy interrupted before deletion must not reappear after reset.
                // Keep a divergent legacy file for recovery, outside the backup path.
                val bytes = source.readBytes()
                if (!destination.readBytes().contentEquals(bytes)) {
                    AtomicFile(File(root, "$name.legacy")).writeAtomically(bytes, verify = true)
                }
            } else {
                try {
                    Files.move(source.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE)
                    continue
                } catch (_: AtomicMoveNotSupportedException) {
                    AtomicFile(destination).writeAtomically(source.readBytes(), verify = true)
                }
            }
            Files.delete(source.toPath())
        }
        return root
    }
}

/** Never clear an upgrade source until its durable replacement has been read back. */
internal fun AtomicFile.writeAtomically(bytes: ByteArray, verify: Boolean) {
    baseFile.parentFile?.mkdirs()
    val stream = startWrite()
    try {
        stream.write(bytes)
        finishWrite(stream)
    } catch (failure: Throwable) {
        failWrite(stream)
        throw failure
    }
    val pendingNewFile = File(baseFile.parentFile, baseFile.name + ".new")
    if (!baseFile.isFile || pendingNewFile.exists() || (verify && !readFully().contentEquals(bytes))) {
        throw IOException("AppActor storage verification failed")
    }
}
