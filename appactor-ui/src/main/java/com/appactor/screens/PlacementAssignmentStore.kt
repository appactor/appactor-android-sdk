package com.appactor.screens

import com.appactor.android.spi.AppActorScreensBucketVariant
import com.appactor.android.spi.AppActorScreensResetListener
import com.appactor.android.spi.AppActorScreensSpi
import com.appactor.android.spi.InternalAppActorScreensApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import java.io.File
import java.io.IOException
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Persists sticky `variantId` keyed by `(campaignId, splitVersion)` under `noBackupFilesDir`
 * (`assignments.json`, atomic write). Never writes during evaluation or preload; callers must
 * invoke [commitAssignment] strictly inside first-visible-frame commit.
 */
@OptIn(InternalAppActorScreensApi::class)
internal class PlacementAssignmentStore internal constructor(
    private val namespace: ScreenStorageNamespace,
) {
    internal constructor(
        noBackupFilesDir: File,
        apiKey: String,
        environment: ScreenEnvironment,
    ) : this(ScreenStorageNamespace(noBackupFilesDir, apiKey, environment))

    @Serializable
    private data class PersistedAssignment(
        val variantId: String,
        val splitVersion: Int,
        val assignedAtEpochSeconds: Double,
    )

    @Serializable
    private data class PersistedAssignmentsFile(
        val version: Int = 1,
        val assignments: Map<String, PersistedAssignment> = emptyMap(),
    )

    private val lock = ReentrantLock()
    private var loaded: Boolean = false
    private val cache = LinkedHashMap<String, PersistedAssignment>()

    private val resetListener = AppActorScreensResetListener { resetApiKey ->
        if (resetApiKey == namespace.apiKey) {
            clear()
        }
    }

    init {
        AppActorScreensSpi.registerResetListener(resetListener)
    }

    /** Resolves a campaign variant deterministically, reusing any valid sticky assignment. */
    internal fun resolveVariant(
        campaign: PublicScreenManifestCampaign,
        installId: String,
    ): PublicScreenManifestVariant? {
        require(installId.isNotBlank()) { "installId must not be blank" }
        val weighted = campaign.variants.filter { it.weightBp > 0 }
        if (weighted.isEmpty()) return null

        val stickyVariantId = lock.withLock {
            ensureLoadedUnlocked()
            val record = cache[campaign.id]
            if (record != null && record.splitVersion == campaign.splitVersion) {
                record.variantId
            } else {
                null
            }
        }

        if (stickyVariantId != null) {
            weighted.firstOrNull { it.id == stickyVariantId }?.let { return it }
        }

        val selectedId = AppActorScreensSpi.selectVariantId(
            installId = installId,
            salt = campaign.salt,
            variants = weighted.map { AppActorScreensBucketVariant(it.id, it.weightBp, it.position) },
            seed = 0,
        ) ?: return null
        return weighted.firstOrNull { it.id == selectedId }
    }

    internal class RollbackToken internal constructor(
        internal val campaignId: String,
        internal val hadPrevious: Boolean,
        internal val previousVariantId: String?,
        internal val previousSplitVersion: Int?,
        internal val previousAssignedAtEpochSeconds: Double?,
    )

    internal sealed interface CommitOutcome {
        data object Failed : CommitOutcome
        data class Committed(val rollbackToken: RollbackToken?) : CommitOutcome
    }

    /**
     * Atomically persists sticky `(campaignId, splitVersion) -> variantId`.
     * Called strictly inside `commitFirstVisibleFrame()`.
     */
    internal fun commitAssignment(
        campaignId: String,
        splitVersion: Int,
        variantId: String,
        nowEpochSeconds: Double = AppActorScreensSpi.calibratedNowSeconds(),
    ): Boolean = commitAssignmentWithRollback(
        campaignId = campaignId,
        splitVersion = splitVersion,
        variantId = variantId,
        nowEpochSeconds = nowEpochSeconds,
    ) is CommitOutcome.Committed

    internal fun commitAssignmentWithRollback(
        campaignId: String,
        splitVersion: Int,
        variantId: String,
        nowEpochSeconds: Double = AppActorScreensSpi.calibratedNowSeconds(),
    ): CommitOutcome {
        if (campaignId.isBlank() || variantId.isBlank()) return CommitOutcome.Failed
        return lock.withLock {
            ensureLoadedUnlocked()
            val previous = cache[campaignId]
            val next = PersistedAssignment(
                variantId = variantId,
                splitVersion = splitVersion,
                assignedAtEpochSeconds = nowEpochSeconds,
            )
            if (previous != null &&
                previous.splitVersion == next.splitVersion &&
                previous.variantId == next.variantId
            ) {
                return@withLock CommitOutcome.Committed(rollbackToken = null)
            }
            val candidate = LinkedHashMap(cache)
            candidate[campaignId] = next
            val encoded = ScreenJson.instance.encodeToString(
                PersistedAssignmentsFile(version = 1, assignments = candidate),
            ).toByteArray(Charsets.UTF_8)
            try {
                ScreenStorageNamespace.atomicWriteBytes(namespace.assignmentsFile, encoded)
                cache[campaignId] = next
                CommitOutcome.Committed(
                    rollbackToken = RollbackToken(
                        campaignId = campaignId,
                        hadPrevious = previous != null,
                        previousVariantId = previous?.variantId,
                        previousSplitVersion = previous?.splitVersion,
                        previousAssignedAtEpochSeconds = previous?.assignedAtEpochSeconds,
                    ),
                )
            } catch (_: IOException) {
                CommitOutcome.Failed
            }
        }
    }

    internal fun rollbackAssignment(token: RollbackToken): Boolean = lock.withLock {
        ensureLoadedUnlocked()
        val candidate = LinkedHashMap(cache)
        if (token.hadPrevious &&
            token.previousVariantId != null &&
            token.previousSplitVersion != null &&
            token.previousAssignedAtEpochSeconds != null
        ) {
            candidate[token.campaignId] = PersistedAssignment(
                variantId = token.previousVariantId,
                splitVersion = token.previousSplitVersion,
                assignedAtEpochSeconds = token.previousAssignedAtEpochSeconds,
            )
        } else {
            candidate.remove(token.campaignId)
        }
        try {
            if (candidate.isEmpty()) {
                if (namespace.assignmentsFile.exists() && !namespace.assignmentsFile.delete()) {
                    return@withLock false
                }
            } else {
                val encoded = ScreenJson.instance.encodeToString(
                    PersistedAssignmentsFile(version = 1, assignments = candidate),
                ).toByteArray(Charsets.UTF_8)
                ScreenStorageNamespace.atomicWriteBytes(namespace.assignmentsFile, encoded)
            }
            cache.clear()
            cache.putAll(candidate)
            true
        } catch (_: IOException) {
            false
        }
    }

    internal fun clear(): Unit = lock.withLock {
        cache.clear()
        loaded = true
        namespace.assignmentsFile.delete()
    }

    private fun ensureLoadedUnlocked() {
        if (loaded) return
        loaded = true
        val file = namespace.assignmentsFile
        if (!file.isFile) return
        val decoded = runCatching {
            ScreenJson.instance.decodeFromString<PersistedAssignmentsFile>(file.readText(Charsets.UTF_8))
        }.getOrNull()
        if (decoded == null || decoded.version != 1) {
            file.delete()
            return
        }
        cache.clear()
        cache.putAll(decoded.assignments)
    }
}
