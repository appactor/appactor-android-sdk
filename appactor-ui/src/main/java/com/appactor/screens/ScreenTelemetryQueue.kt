package com.appactor.screens

import com.appactor.android.spi.AppActorScreensResetListener
import com.appactor.android.spi.AppActorScreensSigningPolicy
import com.appactor.android.spi.AppActorScreensSpi
import com.appactor.android.spi.InternalAppActorScreensApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlin.coroutines.coroutineContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import java.io.File
import java.util.Locale
import java.util.UUID
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.random.Random

/**
 * Flat `screen_shown` telemetry event. Null optional properties are omitted on serialization.
 * Never carries nested attribution objects or user input values.
 */
@Serializable
internal data class ScreenTelemetryEvent(
    internal val eventId: String,
    internal val eventType: String = ScreenTelemetryQueue.EVENT_TYPE_SCREEN_SHOWN,
    internal val environment: String,
    internal val occurredAt: String,
    internal val screenId: String? = null,
    internal val revisionId: String? = null,
    internal val buildId: String? = null,
    internal val placementId: String? = null,
    internal val campaignId: String? = null,
    internal val variantId: String? = null,
    internal val splitVersion: Int? = null,
    internal val presentationId: String? = null,
    internal val appUserId: String? = null,
)

/**
 * Outcome of a [ScreenTelemetryQueue.flush] call.
 */
internal sealed class TelemetryFlushResult {
    internal data object Empty : TelemetryFlushResult()
    internal data object SkippedPreview : TelemetryFlushResult()
    internal data class Deferred(internal val nextAttemptAtMs: Long) : TelemetryFlushResult()
    internal data class Completed(internal val accepted: Int, internal val dropped: Int) : TelemetryFlushResult()
    internal data class RetryScheduled(
        internal val accepted: Int,
        internal val dropped: Int,
        internal val nextAttemptAtMs: Long,
        internal val backoffAttempt: Int,
        internal val reason: String,
    ) : TelemetryFlushResult()
    internal data class Failed(internal val reason: String) : TelemetryFlushResult()
}

/** Disk-backed telemetry event queue with bounded storage and retry backoff. */
@OptIn(InternalAppActorScreensApi::class)
internal class ScreenTelemetryQueue internal constructor(
    internal val namespace: ScreenStorageNamespace,
    internal val apiKey: String,
    internal val baseUrl: String,
    internal val environment: ScreenEnvironment,
    okHttpClient: OkHttpClient = OkHttpClient(),
    internal val allowInsecureLocalhost: Boolean = false,
    internal val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    internal val clockMs: () -> Long = { System.currentTimeMillis() },
    internal val randomDouble: () -> Double = { Random.nextDouble() },
    internal val debounceMs: Long = DEFAULT_DEBOUNCE_MS,
    internal val baseBackoffMs: Long = DEFAULT_BASE_BACKOFF_MS,
    internal val maxBackoffMs: Long = DEFAULT_MAX_BACKOFF_MS,
    internal val maxDiskBytes: Int = MAX_DISK_BYTES,
) {
    internal constructor(
        noBackupFilesDir: File,
        apiKey: String,
        baseUrl: String,
        environment: ScreenEnvironment,
        okHttpClient: OkHttpClient = OkHttpClient(),
        allowInsecureLocalhost: Boolean = false,
        scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
        clockMs: () -> Long = { System.currentTimeMillis() },
        randomDouble: () -> Double = { Random.nextDouble() },
        debounceMs: Long = DEFAULT_DEBOUNCE_MS,
        baseBackoffMs: Long = DEFAULT_BASE_BACKOFF_MS,
        maxBackoffMs: Long = DEFAULT_MAX_BACKOFF_MS,
    ) : this(
        namespace = ScreenStorageNamespace(noBackupFilesDir, apiKey, environment),
        apiKey = apiKey,
        baseUrl = baseUrl,
        environment = environment,
        okHttpClient = okHttpClient,
        allowInsecureLocalhost = allowInsecureLocalhost,
        scope = scope,
        clockMs = clockMs,
        randomDouble = randomDouble,
        debounceMs = debounceMs,
        baseBackoffMs = baseBackoffMs,
        maxBackoffMs = maxBackoffMs,
        maxDiskBytes = MAX_DISK_BYTES,
    )

    internal companion object {
        internal const val TELEMETRY_BATCH_PATH: String = "/v1/telemetry/batch"
        internal const val EVENT_TYPE_SCREEN_SHOWN: String = "screen_shown"
        internal const val MAX_BATCH_EVENTS: Int = 25
        internal const val MAX_BATCH_BYTES: Int = 32 * 1024
        internal const val MAX_DISK_BYTES: Int = 512 * 1024
        internal const val DEFAULT_DEBOUNCE_MS: Long = 3_000L
        internal const val DEFAULT_BASE_BACKOFF_MS: Long = 1_000L
        internal const val DEFAULT_MAX_BACKOFF_MS: Long = 60_000L
        internal const val MAX_RETRY_AFTER_SECONDS: Long = 3_600L
        internal const val MAX_BACKOFF_ATTEMPT: Int = 10
        internal const val BATCH_ENVELOPE_OVERHEAD_BYTES: Int = 64
        internal val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    }

    @Serializable
    internal data class PersistedInFlightBatch(
        val batchId: String,
        val eventIds: List<String>,
    )

    @Serializable
    internal data class PersistedTelemetryQueue(
        val version: Int = 1,
        val events: List<ScreenTelemetryEvent> = emptyList(),
        val inFlightBatch: PersistedInFlightBatch? = null,
        val backoffAttempt: Int = 0,
        val nextAttemptAtMs: Long = 0L,
    )

    @Serializable
    internal data class TelemetryBatchRequest(
        val batchId: String,
        val events: List<ScreenTelemetryEvent>,
    )

    internal sealed interface SendResult {
        data object Accepted : SendResult
        data class PermanentInvalid(val statusCode: Int) : SendResult
        data class Retryable(val reason: String, val retryAfterSeconds: Long? = null) : SendResult
    }

    internal data class PreparedBatch(
        val batchId: String,
        val events: List<ScreenTelemetryEvent>,
        val bodyBytes: ByteArray,
    )

    internal val client: OkHttpClient = okHttpClient.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .addNetworkInterceptor { chain ->
            val request = chain.request()
            val builder = request.newBuilder()
            request.headers.names()
                .filter { name ->
                    val lower = name.lowercase(Locale.ROOT)
                    lower == "x-appactor-nonce" || lower.startsWith("x-appactor-signature")
                }
                .forEach(builder::removeHeader)
            chain.proceed(builder.build())
        }
        .build()

    internal val stateLock = ReentrantLock()
    private val flushMutex = Mutex()
    internal var loaded = false
    internal var resetGeneration = 0L
    internal val events = mutableListOf<ScreenTelemetryEvent>()
    internal val eventByteSizes = mutableListOf<Int>()
    internal var inFlightBatch: PersistedInFlightBatch? = null
    internal var backoffAttempt = 0
    internal var nextAttemptAtMs = 0L

    internal val jobLock = Any()
    internal var isClosed = false
    internal var debounceJob: Job? = null
    internal var retryJob: Job? = null
    internal val trackedJobs = mutableSetOf<Job>()

    private val resetListener = AppActorScreensResetListener { resetApiKey ->
        if (resetApiKey == namespace.apiKey) {
            reset()
        }
    }

    init {
        AppActorScreensSpi.registerResetListener(resetListener)
    }

    internal fun reset() {
        val toCancel: List<Job>
        synchronized(jobLock) {
            debounceJob = null
            retryJob = null
            toCancel = trackedJobs.toList()
            trackedJobs.clear()
        }
        toCancel.forEach { it.cancel() }
        stateLock.withLock {
            resetGeneration += 1L
            events.clear()
            eventByteSizes.clear()
            inFlightBatch = null
            backoffAttempt = 0
            nextAttemptAtMs = 0L
            loaded = true
            namespace.telemetryQueueFile.delete()
        }
    }

    /**
     * Enqueues a single committed `screen_shown` exposure.
     * Returns `false` and writes nothing when [environment] is [ScreenEnvironment.PREVIEW] or
     * when [exposure.environment] does not match this queue's environment.
     */
    internal fun enqueue(exposure: ScreenShownExposure): Boolean {
        if (environment == ScreenEnvironment.PREVIEW) return false
        if (exposure.environment != environment.wireValue) return false

        val event = ScreenTelemetryEvent(
            eventId = UUID.randomUUID().toString(),
            eventType = EVENT_TYPE_SCREEN_SHOWN,
            environment = environment.wireValue,
            occurredAt = normalizeOccurredAt(exposure.occurredAt),
            screenId = exposure.screenId.takeIf { it.isNotBlank() },
            revisionId = exposure.revisionId.takeIf { it.isNotBlank() },
            buildId = exposure.buildId.takeIf { it.isNotBlank() },
            placementId = exposure.placementId.takeIf { it.isNotBlank() },
            campaignId = exposure.campaignId?.takeIf { it.isNotBlank() },
            variantId = exposure.variantId?.takeIf { it.isNotBlank() },
            splitVersion = exposure.splitVersion,
            presentationId = exposure.presentationId.takeIf { it.isNotBlank() },
            // Preserve untrimmed appUserId verbatim so server-side validation matches client state.
            appUserId = exposure.appUserId?.takeIf { it.isNotBlank() },
        )

        val shouldFlushImmediately = stateLock.withLock {
            ensureLoadedUnlocked()
            events += event
            eventByteSizes += encodedEventBytes(event)
            persistUnlocked()
            events.size >= MAX_BATCH_EVENTS || headBatchExceedsThresholdUnlocked()
        }

        if (shouldFlushImmediately) {
            triggerFlush()
        } else {
            scheduleDebouncedFlush()
        }
        return true
    }

    /**
     * Schedules an asynchronous flush immediately on the queue's coroutine scope.
     */
    internal fun triggerFlush() {
        flushAsync(bypassBackoff = false)
    }

    /** Schedules an asynchronous flush. */
    internal fun flushAsync(bypassBackoff: Boolean = false) {
        if (environment == ScreenEnvironment.PREVIEW) return
        if (bypassBackoff) {
            launchTrackedJob(JobSlot.NETWORK_RECOVERY) {
                flush(force = true)
            }
        } else {
            launchTrackedJob(JobSlot.FLUSH) {
                flush()
            }
        }
    }

    /** Helper hook invoked when a presented screen is dismissed. */
    internal fun onScreenDismissed() {
        triggerFlush()
    }

    /** Helper hook invoked when the host app moves to the background. */
    internal fun onAppBackgrounded() {
        triggerFlush()
    }

    /** Helper hook invoked when network connectivity recovers; clears backoff and flushes immediately. */
    internal fun onNetworkRecovered() {
        if (environment == ScreenEnvironment.PREVIEW) return
        stateLock.withLock {
            ensureLoadedUnlocked()
            if (events.isEmpty()) return
            backoffAttempt = 0
            nextAttemptAtMs = 0L
            persistUnlocked()
        }
        launchTrackedJob(JobSlot.NETWORK_RECOVERY) {
            flush(force = true)
        }
    }

    /**
     * Cancels all pending debounce, retry, and in-flight flush jobs created by this queue.
     * Does not cancel a caller-supplied [CoroutineScope].
     */
    internal fun close() {
        val toCancel: List<Job>
        synchronized(jobLock) {
            isClosed = true
            debounceJob = null
            retryJob = null
            toCancel = trackedJobs.toList()
            trackedJobs.clear()
        }
        toCancel.forEach { it.cancel() }
    }

    internal fun queuedCount(): Int = stateLock.withLock {
        ensureLoadedUnlocked()
        events.size
    }

    internal fun queuedDiskBytes(): Long = namespace.telemetryQueueFile.takeIf { it.isFile }?.length() ?: 0L

    /**
     * Flushes queued batches sequentially. Respects active retry backoff unless [force] is true.
     * Deletes events only on HTTP `202`.
     */
    internal suspend fun flush(force: Boolean = false): TelemetryFlushResult {
        if (environment == ScreenEnvironment.PREVIEW) return TelemetryFlushResult.SkippedPreview

        val callerJob = coroutineContext[Job]
        val result = flushMutex.withLock {
            val requestUrl = buildTelemetryUrl()
                ?: return@withLock TelemetryFlushResult.Failed("Invalid telemetry base URL")

            val policy = AppActorScreensSpi.signingPolicyForPath(TELEMETRY_BATCH_PATH)
            check(policy == AppActorScreensSigningPolicy.UNSIGNED) {
                "Unexpected signing policy for $TELEMETRY_BATCH_PATH: $policy"
            }

            var acceptedTotal = 0
            var droppedTotal = 0
            var respectBackoff = !force
            val startResetGeneration = stateLock.withLock { resetGeneration }

            while (true) {
                val now = clockMs()
                var droppedOversized = 0
                var wasReset = false
                val deferredUntil = stateLock.withLock {
                    if (resetGeneration != startResetGeneration) {
                        wasReset = true
                        return@withLock null
                    }
                    ensureLoadedUnlocked()
                    if (events.isEmpty()) return@withLock null
                    if (respectBackoff && now < nextAttemptAtMs) nextAttemptAtMs else null
                }
                if (wasReset) {
                    return@withLock TelemetryFlushResult.Empty
                }
                if (deferredUntil != null) {
                    return@withLock TelemetryFlushResult.Deferred(deferredUntil)
                }

                val batch = stateLock.withLock {
                    if (resetGeneration != startResetGeneration) {
                        wasReset = true
                        return@withLock null
                    }
                    ensureLoadedUnlocked()
                    if (events.isEmpty()) return@withLock null
                    val (prepared, dropped) = prepareNextBatchUnlocked()
                    droppedOversized = dropped
                    prepared
                }
                if (wasReset) {
                    return@withLock TelemetryFlushResult.Empty
                }
                droppedTotal += droppedOversized
                if (batch == null) {
                    return@withLock if (acceptedTotal == 0 && droppedTotal == 0) {
                        TelemetryFlushResult.Empty
                    } else {
                        TelemetryFlushResult.Completed(accepted = acceptedTotal, dropped = droppedTotal)
                    }
                }
                respectBackoff = true

                when (val sendResult = sendBatch(requestUrl, batch.bodyBytes)) {
                    SendResult.Accepted -> {
                        val applied = stateLock.withLock {
                            if (resetGeneration != startResetGeneration) return@withLock false
                            ensureLoadedUnlocked()
                            removeEventsByIdUnlocked(batch.events.mapTo(HashSet()) { it.eventId })
                            inFlightBatch = null
                            backoffAttempt = 0
                            nextAttemptAtMs = 0L
                            persistUnlocked()
                            true
                        }
                        if (!applied) return@withLock TelemetryFlushResult.Empty
                        acceptedTotal += batch.events.size
                    }

                    is SendResult.PermanentInvalid -> {
                        if (batch.events.size == 1) {
                            val applied = stateLock.withLock {
                                if (resetGeneration != startResetGeneration) return@withLock false
                                ensureLoadedUnlocked()
                                removeEventsByIdUnlocked(setOf(batch.events.single().eventId))
                                inFlightBatch = null
                                backoffAttempt = 0
                                nextAttemptAtMs = 0L
                                persistUnlocked()
                                true
                            }
                            if (!applied) return@withLock TelemetryFlushResult.Empty
                            droppedTotal += 1
                        } else {
                            val isolation = isolateInvalidBatch(requestUrl, batch.events, startResetGeneration)
                            if (isolation.wasReset) return@withLock TelemetryFlushResult.Empty
                            acceptedTotal += isolation.accepted
                            droppedTotal += isolation.dropped
                            if (isolation.retryResult != null) {
                                return@withLock isolation.retryResult.copy(
                                    accepted = acceptedTotal,
                                    dropped = droppedTotal,
                                )
                            }
                        }
                    }

                    is SendResult.Retryable -> {
                        return@withLock scheduleRetryUnlocked(
                            reason = sendResult.reason,
                            retryAfterSeconds = sendResult.retryAfterSeconds,
                            accepted = acceptedTotal,
                            dropped = droppedTotal,
                            expectedResetGeneration = startResetGeneration,
                        ) ?: TelemetryFlushResult.Empty
                    }
                }
            }
            @Suppress("UNREACHABLE_CODE")
            TelemetryFlushResult.Completed(accepted = acceptedTotal, dropped = droppedTotal)
        }

        when (result) {
            is TelemetryFlushResult.RetryScheduled ->
                scheduleDelayedRetry(
                    delayMs = (result.nextAttemptAtMs - clockMs()).coerceAtLeast(1L),
                    callerJob = callerJob,
                )
            is TelemetryFlushResult.Deferred ->
                ensureDelayedRetry(
                    untilMs = result.nextAttemptAtMs,
                    callerJob = callerJob,
                )
            TelemetryFlushResult.Empty,
            is TelemetryFlushResult.Completed,
            TelemetryFlushResult.SkippedPreview,
            is TelemetryFlushResult.Failed,
            -> cancelRetryJob(excludeJob = callerJob)
        }
        return result
    }

    internal data class IsolationOutcome(
        val accepted: Int,
        val dropped: Int,
        val retryResult: TelemetryFlushResult.RetryScheduled? = null,
        val wasReset: Boolean = false,
    )

    internal enum class JobSlot { DEBOUNCE, RETRY, FLUSH, NETWORK_RECOVERY }
}
