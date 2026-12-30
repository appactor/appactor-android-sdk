package com.appactor.screens

import com.appactor.screens.ScreenTelemetryQueue.Companion.BATCH_ENVELOPE_OVERHEAD_BYTES
import com.appactor.screens.ScreenTelemetryQueue.Companion.EVENT_TYPE_SCREEN_SHOWN
import com.appactor.screens.ScreenTelemetryQueue.Companion.MAX_BACKOFF_ATTEMPT
import com.appactor.screens.ScreenTelemetryQueue.Companion.MAX_BATCH_BYTES
import com.appactor.screens.ScreenTelemetryQueue.Companion.MAX_BATCH_EVENTS
import com.appactor.screens.ScreenTelemetryQueue.Companion.MAX_RETRY_AFTER_SECONDS
import com.appactor.screens.ScreenTelemetryQueue.Companion.TELEMETRY_BATCH_PATH
import com.appactor.screens.ScreenTelemetryQueue.Companion.jsonMediaType
import com.appactor.screens.ScreenTelemetryQueue.IsolationOutcome
import com.appactor.screens.ScreenTelemetryQueue.JobSlot
import com.appactor.screens.ScreenTelemetryQueue.PersistedInFlightBatch
import com.appactor.screens.ScreenTelemetryQueue.PersistedTelemetryQueue
import com.appactor.screens.ScreenTelemetryQueue.PreparedBatch
import com.appactor.screens.ScreenTelemetryQueue.SendResult
import com.appactor.screens.ScreenTelemetryQueue.TelemetryBatchRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import okhttp3.HttpUrl
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.time.Instant
import java.time.OffsetDateTime
import java.util.ArrayDeque
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.withLock
import kotlin.math.min

internal suspend fun ScreenTelemetryQueue.isolateInvalidBatch(
    requestUrl: HttpUrl,
    invalidBatch: List<ScreenTelemetryEvent>,
    expectedResetGeneration: Long,
): IsolationOutcome {
    val pending = ArrayDeque<List<ScreenTelemetryEvent>>()
    val mid = invalidBatch.size / 2
    pending.addLast(invalidBatch.subList(0, mid))
    pending.addLast(invalidBatch.subList(mid, invalidBatch.size))

    var accepted = 0
    var dropped = 0

    while (pending.isNotEmpty()) {
        val sub = pending.removeFirst()
        if (sub.isEmpty()) continue

        val batchId = UUID.randomUUID().toString()
        val bodyBytes = encodeBatch(batchId, sub)
        val marked = stateLock.withLock {
            if (resetGeneration != expectedResetGeneration) return@withLock false
            ensureLoadedUnlocked()
            inFlightBatch = PersistedInFlightBatch(
                batchId = batchId,
                eventIds = sub.map { it.eventId },
            )
            persistUnlocked()
            true
        }
        if (!marked) return IsolationOutcome(accepted = accepted, dropped = dropped, wasReset = true)

        when (val result = sendBatch(requestUrl, bodyBytes)) {
            SendResult.Accepted -> {
                val applied = stateLock.withLock {
                    if (resetGeneration != expectedResetGeneration) return@withLock false
                    ensureLoadedUnlocked()
                    removeEventsByIdUnlocked(sub.mapTo(HashSet()) { it.eventId })
                    inFlightBatch = null
                    backoffAttempt = 0
                    nextAttemptAtMs = 0L
                    persistUnlocked()
                    true
                }
                if (!applied) return IsolationOutcome(accepted = accepted, dropped = dropped, wasReset = true)
                accepted += sub.size
            }

            is SendResult.PermanentInvalid -> {
                if (sub.size == 1) {
                    val applied = stateLock.withLock {
                        if (resetGeneration != expectedResetGeneration) return@withLock false
                        ensureLoadedUnlocked()
                        removeEventsByIdUnlocked(setOf(sub.single().eventId))
                        inFlightBatch = null
                        backoffAttempt = 0
                        nextAttemptAtMs = 0L
                        persistUnlocked()
                        true
                    }
                    if (!applied) return IsolationOutcome(accepted = accepted, dropped = dropped, wasReset = true)
                    dropped += 1
                } else {
                    val splitMid = sub.size / 2
                    pending.addFirst(sub.subList(splitMid, sub.size))
                    pending.addFirst(sub.subList(0, splitMid))
                }
            }

            is SendResult.Retryable -> {
                val scheduled = scheduleRetryUnlocked(
                    reason = result.reason,
                    retryAfterSeconds = result.retryAfterSeconds,
                    accepted = accepted,
                    dropped = dropped,
                    expectedResetGeneration = expectedResetGeneration,
                ) ?: return IsolationOutcome(accepted = accepted, dropped = dropped, wasReset = true)
                return IsolationOutcome(accepted = accepted, dropped = dropped, retryResult = scheduled)
            }
        }
    }
    return IsolationOutcome(accepted = accepted, dropped = dropped)
}

internal fun ScreenTelemetryQueue.scheduleRetryUnlocked(
    reason: String,
    retryAfterSeconds: Long?,
    accepted: Int,
    dropped: Int,
    expectedResetGeneration: Long,
): TelemetryFlushResult.RetryScheduled? = stateLock.withLock {
    if (resetGeneration != expectedResetGeneration) return@withLock null
    ensureLoadedUnlocked()
    backoffAttempt = (backoffAttempt + 1).coerceAtMost(MAX_BACKOFF_ATTEMPT)
    val delayMs = computeBackoffDelayMs(backoffAttempt, retryAfterSeconds)
    nextAttemptAtMs = clockMs() + delayMs
    persistUnlocked()
    TelemetryFlushResult.RetryScheduled(
        accepted = accepted,
        dropped = dropped,
        nextAttemptAtMs = nextAttemptAtMs,
        backoffAttempt = backoffAttempt,
        reason = reason,
    )
}

internal fun ScreenTelemetryQueue.computeBackoffDelayMs(attempt: Int, retryAfterSeconds: Long?): Long {
    if (retryAfterSeconds != null && retryAfterSeconds > 0L) {
        return retryAfterSeconds.coerceAtMost(MAX_RETRY_AFTER_SECONDS) * 1_000L
    }
    val shift = (attempt - 1).coerceIn(0, 16)
    val multiplier = 1L shl shift
    val exp = min(maxBackoffMs, baseBackoffMs.coerceAtLeast(1L) * multiplier)
    val jitterFactor = 0.5 + 0.5 * randomDouble().coerceIn(0.0, 1.0)
    return (exp * jitterFactor).toLong().coerceAtLeast(1L)
}

internal suspend fun ScreenTelemetryQueue.sendBatch(requestUrl: HttpUrl, bodyBytes: ByteArray): SendResult {
    val request = Request.Builder()
        .url(requestUrl)
        .post(bodyBytes.toRequestBody(jsonMediaType))
        .header("Accept", "application/json")
        .header("Content-Type", "application/json")
        .header("X-API-Key", apiKey)
        .build()

    return withContext(Dispatchers.IO) {
        coroutineScope {
            val call = client.newCall(request)
            val finished = AtomicBoolean(false)
            val canceller = launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    awaitCancellation()
                } finally {
                    if (!finished.get()) call.cancel()
                }
            }
            try {
                call.execute().use { response ->
                    val code = response.code
                    when {
                        code == 202 -> SendResult.Accepted
                        code == 400 || code == 422 || code == 413 -> SendResult.PermanentInvalid(code)
                        code == 429 || code in 500..599 -> {
                            val retryAfter = if (code == 429 || code == 503) {
                                response.header("Retry-After")?.trim()?.toLongOrNull()
                            } else {
                                null
                            }
                            SendResult.Retryable(
                                reason = "http_$code",
                                retryAfterSeconds = retryAfter,
                            )
                        }
                        else -> SendResult.Retryable(reason = "http_$code")
                    }
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (io: IOException) {
                SendResult.Retryable(reason = "network_error:${io.javaClass.simpleName}")
            } finally {
                finished.set(true)
                canceller.cancel()
            }
        }
    }
}

internal fun ScreenTelemetryQueue.prepareNextBatchUnlocked(): Pair<PreparedBatch?, Int> {
    var dropped = 0
    val existingInFlight = inFlightBatch
    if (existingInFlight != null && existingInFlight.eventIds.isNotEmpty()) {
        val byId = events.associateBy { it.eventId }
        val matched = existingInFlight.eventIds.mapNotNull { byId[it] }
        if (matched.size == existingInFlight.eventIds.size && matched.size <= MAX_BATCH_EVENTS) {
            val bytes = encodeBatch(existingInFlight.batchId, matched)
            if (bytes.size <= MAX_BATCH_BYTES) {
                return PreparedBatch(existingInFlight.batchId, matched, bytes) to 0
            }
        }
        inFlightBatch = null
    }

    while (events.isNotEmpty()) {
        val batchId = UUID.randomUUID().toString()
        val selected = mutableListOf<ScreenTelemetryEvent>()
        var lastValidBytes: ByteArray? = null

        for (candidate in events) {
            if (selected.size >= MAX_BATCH_EVENTS) break
            selected += candidate
            val encoded = encodeBatch(batchId, selected)
            if (encoded.size <= MAX_BATCH_BYTES) {
                lastValidBytes = encoded
            } else {
                selected.removeAt(selected.lastIndex)
                break
            }
        }

        if (selected.isEmpty() || lastValidBytes == null) {
            // Single oversized event cannot fit the 32 KiB wire cap; drop so queue never stalls.
            events.removeAt(0)
            eventByteSizes.removeAt(0)
            dropped += 1
            persistUnlocked()
            continue
        }

        inFlightBatch = PersistedInFlightBatch(
            batchId = batchId,
            eventIds = selected.map { it.eventId },
        )
        persistUnlocked()
        return PreparedBatch(batchId, selected, lastValidBytes) to dropped
    }

    if (dropped > 0) {
        persistUnlocked()
    }
    return null to dropped
}

internal fun ScreenTelemetryQueue.headBatchExceedsThresholdUnlocked(): Boolean {
    if (events.isEmpty()) return false
    var estimate = BATCH_ENVELOPE_OVERHEAD_BYTES
    val count = minOf(events.size, MAX_BATCH_EVENTS)
    for (i in 0 until count) {
        estimate += eventByteSizes[i] + 1
        if (estimate >= MAX_BATCH_BYTES) {
            return encodeBatch(UUID_ZERO, events.subList(0, count)).size >= MAX_BATCH_BYTES
        }
    }
    return false
}

internal fun ScreenTelemetryQueue.removeEventsByIdUnlocked(ids: Set<String>) {
    if (ids.isEmpty()) return
    val iterator = events.listIterator()
    val sizesIterator = eventByteSizes.listIterator()
    while (iterator.hasNext()) {
        val event = iterator.next()
        sizesIterator.next()
        if (event.eventId in ids) {
            iterator.remove()
            sizesIterator.remove()
        }
    }
}

internal fun ScreenTelemetryQueue.trimOldestToFitDiskCapUnlocked() {
    if (events.isEmpty()) return
    // Reserve headroom for inFlightBatch metadata when none is active so starting flush()
    // never exceeds maxDiskBytes or evicts a queued event on disk write.
    val inFlightReserve = if (inFlightBatch == null && maxDiskBytes > MAX_IN_FLIGHT_METADATA_BYTES * 2) {
        MAX_IN_FLIGHT_METADATA_BYTES
    } else {
        0
    }
    val effectiveCap = maxDiskBytes - inFlightReserve
    var totalEstimate = DISK_ENVELOPE_OVERHEAD_BYTES +
        (inFlightBatch?.let { 96 + it.eventIds.sumOf { id -> id.length + 3 } } ?: 0) +
        eventByteSizes.sum() +
        events.size
    var droppedAny = false
    while (events.isNotEmpty() && totalEstimate > effectiveCap) {
        val dropIndex = dropIndexPreferringNonInFlightUnlocked()
        events.removeAt(dropIndex)
        totalEstimate -= eventByteSizes.removeAt(dropIndex) + 1
        droppedAny = true
    }
    if (droppedAny) {
        clearInFlightIfMissingUnlocked()
    }
    // Verify exact byte size against the complete serialized persisted payload (including inFlightBatch metadata).
    while (events.isNotEmpty()) {
        if (encodePersistedStateUnlocked().size <= effectiveCap) break
        val dropIndex = dropIndexPreferringNonInFlightUnlocked()
        events.removeAt(dropIndex)
        eventByteSizes.removeAt(dropIndex)
        clearInFlightIfMissingUnlocked()
    }
}

internal fun ScreenTelemetryQueue.dropIndexPreferringNonInFlightUnlocked(): Int {
    val current = inFlightBatch ?: return 0
    if (current.eventIds.isEmpty()) return 0
    val inFlightIds = current.eventIds.toHashSet()
    return events.indexOfFirst { it.eventId !in inFlightIds }.takeIf { it >= 0 } ?: 0
}

internal fun ScreenTelemetryQueue.clearInFlightIfMissingUnlocked() {
    val current = inFlightBatch ?: return
    val present = events.mapTo(HashSet()) { it.eventId }
    if (!current.eventIds.all { it in present }) {
        inFlightBatch = null
    }
}

internal fun ScreenTelemetryQueue.launchTrackedJob(
    slot: JobSlot,
    excludeJob: Job? = null,
    block: suspend () -> Unit,
) {
    val job: Job
    synchronized(jobLock) {
        if (isClosed) return
        when (slot) {
            JobSlot.DEBOUNCE -> {
                debounceJob?.takeIf { it !== excludeJob }?.cancel()
                debounceJob = null
            }
            JobSlot.RETRY -> {
                retryJob?.takeIf { it !== excludeJob }?.cancel()
                retryJob = null
            }
            JobSlot.FLUSH -> {
                debounceJob?.takeIf { it !== excludeJob }?.cancel()
                debounceJob = null
            }
            JobSlot.NETWORK_RECOVERY -> {
                debounceJob?.takeIf { it !== excludeJob }?.cancel()
                debounceJob = null
                retryJob?.takeIf { it !== excludeJob }?.cancel()
                retryJob = null
            }
        }
        job = scope.launch(start = CoroutineStart.LAZY) {
            block()
        }
        trackedJobs += job
        when (slot) {
            JobSlot.DEBOUNCE -> debounceJob = job
            JobSlot.RETRY -> retryJob = job
            JobSlot.FLUSH, JobSlot.NETWORK_RECOVERY -> Unit
        }
        job.invokeOnCompletion {
            synchronized(jobLock) {
                trackedJobs.remove(job)
                if (debounceJob === job) debounceJob = null
                if (retryJob === job) retryJob = null
            }
        }
    }
    job.start()
}

internal fun ScreenTelemetryQueue.scheduleDebouncedFlush() {
    launchTrackedJob(JobSlot.DEBOUNCE) {
        if (debounceMs > 0L) {
            delay(debounceMs)
        }
        flush()
    }
}

internal fun ScreenTelemetryQueue.scheduleDelayedRetry(delayMs: Long, callerJob: Job?) {
    val safeDelayMs = delayMs.coerceAtLeast(1L)
    launchTrackedJob(JobSlot.RETRY, excludeJob = callerJob) {
        delay(safeDelayMs)
        flush()
    }
}

internal fun ScreenTelemetryQueue.ensureDelayedRetry(untilMs: Long, callerJob: Job?) {
    val shouldSchedule = synchronized(jobLock) {
        !isClosed && (retryJob == null || retryJob?.isActive != true || retryJob === callerJob)
    }
    if (shouldSchedule) {
        scheduleDelayedRetry(
            delayMs = (untilMs - clockMs()).coerceAtLeast(1L),
            callerJob = callerJob,
        )
    }
}

internal fun ScreenTelemetryQueue.cancelRetryJob(excludeJob: Job?) {
    val toCancel = synchronized(jobLock) {
        val current = retryJob
        retryJob = null
        current?.takeIf { it !== excludeJob }
    }
    toCancel?.cancel()
}

internal fun ScreenTelemetryQueue.buildTelemetryUrl(): HttpUrl? {
    val base = ScreenPackValidator.validatePackBaseUrl(baseUrl, allowInsecureLocalhost) ?: return null
    return base.newBuilder()
        .encodedPath(TELEMETRY_BATCH_PATH)
        .build()
}

internal fun ScreenTelemetryQueue.ensureLoadedUnlocked() {
    if (loaded) return
    val file = namespace.telemetryQueueFile
    if (!file.isFile) {
        loaded = true
        return
    }
    val raw = try {
        file.readText(Charsets.UTF_8)
    } catch (_: IOException) {
        // Preserve the queue file on transient filesystem read errors; retry on next access.
        return
    }
    loaded = true
    val decoded = try {
        ScreenJson.instance.decodeFromString<PersistedTelemetryQueue>(raw)
    } catch (_: SerializationException) {
        file.delete()
        return
    } catch (_: IllegalArgumentException) {
        file.delete()
        return
    }
    if (decoded.version != 1) {
        file.delete()
        return
    }
    val bufferedEvents = events.toList()
    val seenIds = HashSet<String>()
    events.clear()
    eventByteSizes.clear()
    decoded.events
        .filter { it.eventType == EVENT_TYPE_SCREEN_SHOWN && it.environment == environment.wireValue }
        .forEach { event ->
            if (seenIds.add(event.eventId)) {
                events += event
                eventByteSizes += encodedEventBytes(event)
            }
        }
    var mergedBuffered = false
    bufferedEvents
        .filter { it.eventType == EVENT_TYPE_SCREEN_SHOWN && it.environment == environment.wireValue }
        .forEach { event ->
            if (seenIds.add(event.eventId)) {
                events += event
                eventByteSizes += encodedEventBytes(event)
                mergedBuffered = true
            }
        }
    inFlightBatch = decoded.inFlightBatch
    clearInFlightIfMissingUnlocked()
    backoffAttempt = decoded.backoffAttempt.coerceIn(0, MAX_BACKOFF_ATTEMPT)
    nextAttemptAtMs = decoded.nextAttemptAtMs.coerceAtLeast(0L)
    trimOldestToFitDiskCapUnlocked()
    if (mergedBuffered) {
        persistUnlocked()
    }
}

internal fun ScreenTelemetryQueue.persistUnlocked() {
    if (!loaded) return
    val file = namespace.telemetryQueueFile
    if (events.isEmpty() && inFlightBatch == null && backoffAttempt == 0 && nextAttemptAtMs == 0L) {
        file.delete()
        return
    }
    trimOldestToFitDiskCapUnlocked()
    var bytes = encodePersistedStateUnlocked()
    if (bytes.size > maxDiskBytes && inFlightBatch != null) {
        inFlightBatch = null
        trimOldestToFitDiskCapUnlocked()
        bytes = encodePersistedStateUnlocked()
    }
    runCatching {
        ScreenStorageNamespace.atomicWriteBytes(file, bytes)
    }
}

internal fun ScreenTelemetryQueue.encodePersistedStateUnlocked(): ByteArray =
    ScreenJson.instance.encodeToString(
        PersistedTelemetryQueue(
            version = 1,
            events = events,
            inFlightBatch = inFlightBatch,
            backoffAttempt = backoffAttempt,
            nextAttemptAtMs = nextAttemptAtMs,
        ),
    ).toByteArray(Charsets.UTF_8)

internal fun ScreenTelemetryQueue.encodeBatch(batchId: String, batchEvents: List<ScreenTelemetryEvent>): ByteArray =
    ScreenJson.instance.encodeToString(
        TelemetryBatchRequest(
            batchId = batchId,
            events = batchEvents,
        ),
    ).toByteArray(Charsets.UTF_8)

internal fun ScreenTelemetryQueue.encodedEventBytes(event: ScreenTelemetryEvent): Int =
    ScreenJson.instance.encodeToString(event).toByteArray(Charsets.UTF_8).size

internal fun ScreenTelemetryQueue.normalizeOccurredAt(raw: String): String {
    val trimmed = raw.trim()
    val parsed = runCatching { OffsetDateTime.parse(trimmed) }.getOrNull()
    return if (parsed != null) trimmed else Instant.ofEpochMilli(clockMs()).toString()
}

internal const val DISK_ENVELOPE_OVERHEAD_BYTES: Int = 128
internal const val MAX_IN_FLIGHT_METADATA_BYTES: Int = 96 + ScreenTelemetryQueue.MAX_BATCH_EVENTS * 40
internal const val UUID_ZERO: String = "00000000-0000-0000-0000-000000000000"
