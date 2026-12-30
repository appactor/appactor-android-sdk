package com.appactor.screens

import com.appactor.android.spi.AppActorScreensResetListener
import com.appactor.android.spi.AppActorScreensSpi
import com.appactor.android.spi.InternalAppActorScreensApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import java.io.File
import java.io.IOException
import java.lang.ref.WeakReference
import java.util.UUID
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Atomic rolling-window frequency cap store under `noBackupFilesDir` (`frequency.json`).
 * Committed impression timestamps survive process restarts; in-flight reservations stay in
 * memory with a monotonic lease (default `30_000ms`) so process death never burns a cap slot.
 */
@OptIn(InternalAppActorScreensApi::class)
internal class PlacementFrequencyStore internal constructor(
    private val namespace: ScreenStorageNamespace,
    private val nowEpochSecondsProvider: () -> Double = { AppActorScreensSpi.calibratedNowSeconds() },
    private val elapsedMsProvider: () -> Long = { AppActorScreensSpi.elapsedRealtimeMs() },
    internal val reservationLeaseMs: Long = DEFAULT_RESERVATION_LEASE_MS,
) {
    internal constructor(
        noBackupFilesDir: File,
        apiKey: String,
        environment: ScreenEnvironment,
        nowEpochSecondsProvider: () -> Double = { AppActorScreensSpi.calibratedNowSeconds() },
        elapsedMsProvider: () -> Long = { AppActorScreensSpi.elapsedRealtimeMs() },
        reservationLeaseMs: Long = DEFAULT_RESERVATION_LEASE_MS,
    ) : this(
        namespace = ScreenStorageNamespace(noBackupFilesDir, apiKey, environment),
        nowEpochSecondsProvider = nowEpochSecondsProvider,
        elapsedMsProvider = elapsedMsProvider,
        reservationLeaseMs = reservationLeaseMs,
    )

    internal companion object {
        internal const val DEFAULT_RESERVATION_LEASE_MS: Long = 30_000L

        private val stateRegistryLock = Any()
        private val stateRegistry = HashMap<String, WeakReference<StoreState>>()

        private fun sharedStateFor(namespace: ScreenStorageNamespace): StoreState {
            val key = namespace.canonicalRootPath()
            synchronized(stateRegistryLock) {
                stateRegistry.entries.removeAll { it.value.get() == null }
                stateRegistry[key]?.get()?.let { return it }
                return StoreState().also { stateRegistry[key] = WeakReference(it) }
            }
        }
    }

    private class StoreState {
        val lock = ReentrantLock()
        var loaded: Boolean = false
        val committed = LinkedHashMap<String, MutableList<Double>>()
        val reservations = LinkedHashMap<String, Reservation>()
    }

    @Serializable
    private data class PersistedFrequencyFile(
        val version: Int = 1,
        val impressions: Map<String, List<Double>> = emptyMap(),
    )

    private data class Reservation(
        val campaignId: String,
        val windowSeconds: Int,
        val leaseExpiresElapsedMs: Long,
    )

    private val state: StoreState = sharedStateFor(namespace)
    private val lock: ReentrantLock get() = state.lock
    private var loaded: Boolean
        get() = state.loaded
        set(value) { state.loaded = value }
    private val committed: LinkedHashMap<String, MutableList<Double>> get() = state.committed
    private val reservations: LinkedHashMap<String, Reservation> get() = state.reservations

    private val resetListener = AppActorScreensResetListener { resetApiKey ->
        if (resetApiKey == namespace.apiKey) {
            clear()
        }
    }

    init {
        AppActorScreensSpi.registerResetListener(resetListener)
    }

    /**
     * Returns rolling-window counts (`[now - windowSeconds, now]` committed + unexpired
     * in-memory reservations) keyed by `campaignId` for every capped campaign.
     */
    internal fun activeImpressions(
        campaigns: List<PublicScreenManifestCampaign>,
        nowEpochSeconds: Double = nowEpochSecondsProvider(),
    ): Map<String, Int> = lock.withLock {
        ensureLoadedUnlocked()
        pruneExpiredReservationsUnlocked(elapsedMsProvider())
        val counts = LinkedHashMap<String, Int>()
        for (campaign in campaigns) {
            val cap = campaign.frequencyCap ?: continue
            if (cap.maxImpressions <= 0 || cap.windowSeconds <= 0) continue
            counts[campaign.id] = countTotalUnlocked(campaign.id, cap.windowSeconds, nowEpochSeconds)
        }
        counts
    }

    /**
     * Atomically reserves one in-flight impression slot for [campaignId] using a monotonic
     * lease of [reservationLeaseMs]. Returns `null` when capped or given non-positive bounds.
     */
    internal fun reserve(
        campaignId: String,
        frequencyCap: ScreenFrequencyCap,
        reservationId: String = UUID.randomUUID().toString(),
    ): String? {
        if (campaignId.isBlank() || reservationId.isBlank()) return null
        if (frequencyCap.maxImpressions <= 0 || frequencyCap.windowSeconds <= 0) return null
        val safeLeaseMs = reservationLeaseMs.coerceAtLeast(1L)

        return lock.withLock {
            ensureLoadedUnlocked()
            val elapsedNow = elapsedMsProvider()
            val now = nowEpochSecondsProvider()
            pruneExpiredReservationsUnlocked(elapsedNow)

            val existing = reservations[reservationId]
            if (existing != null) {
                return@withLock if (existing.campaignId == campaignId) reservationId else null
            }

            val total = countTotalUnlocked(campaignId, frequencyCap.windowSeconds, now)
            if (total >= frequencyCap.maxImpressions) {
                return@withLock null
            }

            reservations[reservationId] = Reservation(
                campaignId = campaignId,
                windowSeconds = frequencyCap.windowSeconds,
                leaseExpiresElapsedMs = elapsedNow + safeLeaseMs,
            )
            reservationId
        }
    }

    /**
     * Returns whether [reservationId] still exists and its monotonic lease has not expired.
     */
    internal fun isReservationActive(reservationId: String): Boolean = lock.withLock {
        pruneExpiredReservationsUnlocked(elapsedMsProvider())
        reservations.containsKey(reservationId)
    }

    /**
     * Idempotently commits an active, unexpired reservation into `frequency.json`.
     * Returns `false` if already committed, released, unknown, expired, or disk write failed.
     */
    internal fun commit(reservationId: String): Boolean {
        if (reservationId.isBlank()) return false
        return lock.withLock {
            ensureLoadedUnlocked()
            val elapsedNow = elapsedMsProvider()
            pruneExpiredReservationsUnlocked(elapsedNow)
            val reservation = reservations[reservationId] ?: return@withLock false

            val now = nowEpochSecondsProvider()
            val cutoff = now - reservation.windowSeconds.toDouble()
            val nextList = ArrayList<Double>()
            committed[reservation.campaignId]?.forEach { ts ->
                if (ts >= cutoff) {
                    nextList.add(ts)
                }
            }
            nextList.add(now)

            val candidate = LinkedHashMap<String, List<Double>>(committed.size + 1)
            for ((key, value) in committed) {
                candidate[key] = value
            }
            candidate[reservation.campaignId] = nextList

            val encoded = ScreenJson.instance.encodeToString(
                PersistedFrequencyFile(version = 1, impressions = candidate),
            ).toByteArray(Charsets.UTF_8)

            try {
                ScreenStorageNamespace.atomicWriteBytes(namespace.frequencyFile, encoded)
                committed[reservation.campaignId] = nextList
                reservations.remove(reservationId)
                true
            } catch (_: IOException) {
                false
            }
        }
    }

    /**
     * Idempotently releases an uncommitted reservation without burning a cap slot.
     */
    internal fun release(reservationId: String): Boolean {
        if (reservationId.isBlank()) return false
        return lock.withLock {
            reservations.remove(reservationId) != null
        }
    }

    internal fun clear(): Unit = lock.withLock {
        committed.clear()
        reservations.clear()
        loaded = true
        namespace.frequencyFile.delete()
    }

    private fun countTotalUnlocked(campaignId: String, windowSeconds: Int, nowEpochSeconds: Double): Int {
        val cutoff = nowEpochSeconds - windowSeconds.toDouble()
        val committedCount = committed[campaignId]?.count { ts ->
            ts >= cutoff && ts <= nowEpochSeconds
        } ?: 0
        val reservedCount = reservations.values.count { it.campaignId == campaignId }
        return committedCount + reservedCount
    }

    private fun pruneExpiredReservationsUnlocked(elapsedNowMs: Long) {
        val iterator = reservations.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (elapsedNowMs >= entry.value.leaseExpiresElapsedMs) {
                iterator.remove()
            }
        }
    }

    private fun ensureLoadedUnlocked() {
        if (loaded) return
        loaded = true
        val file = namespace.frequencyFile
        if (!file.isFile) return
        val decoded = runCatching {
            ScreenJson.instance.decodeFromString<PersistedFrequencyFile>(file.readText(Charsets.UTF_8))
        }.getOrNull()
        if (decoded == null || decoded.version != 1) {
            file.delete()
            return
        }
        committed.clear()
        for ((campaignId, timestamps) in decoded.impressions) {
            committed[campaignId] = timestamps.toMutableList()
        }
    }
}
