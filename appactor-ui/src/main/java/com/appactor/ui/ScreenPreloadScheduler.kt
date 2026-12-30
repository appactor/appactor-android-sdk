package com.appactor.ui

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.util.UUID

/** Deduplicates concurrent background pack warmups. */
internal class PackWarmupDeduplicator {
    private val lock = Any()
    private val entries = HashMap<String, CompletableDeferred<Boolean>>()

    suspend fun runOrAwait(
        key: String,
        work: suspend () -> Boolean,
    ): Boolean {
        val created: CompletableDeferred<Boolean>?
        val deferred: CompletableDeferred<Boolean>
        synchronized(lock) {
            val existing = entries[key]
            if (existing != null) {
                created = null
                deferred = existing
            } else {
                val fresh = CompletableDeferred<Boolean>()
                entries[key] = fresh
                created = fresh
                deferred = fresh
            }
        }
        if (created == null) {
            return deferred.await()
        }
        var succeeded = false
        return try {
            val result = work()
            succeeded = result
            created.complete(result)
            result
        } catch (e: CancellationException) {
            created.cancel(e)
            throw e
        } catch (_: Throwable) {
            created.complete(false)
            false
        } finally {
            if (!succeeded) {
                synchronized(lock) {
                    if (entries[key] === created) {
                        entries.remove(key)
                    }
                }
            }
        }
    }
}

/** Coordinates foreground preloading and background placement warmup. */
internal class ScreenPreloadScheduler(
    internal val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) {
    internal data class OperationToken(
        val id: String,
        val generation: Long,
    )

    internal data class BackgroundWarmupTask(
        val loadManifestKeys: suspend () -> Pair<Int, List<String>>?,
        val warmPlacement: suspend (placementKey: String, dedupPacks: PackWarmupDeduplicator) -> Boolean,
    )

    private class TrackedJob(
        val job: Job,
        val ownedByFinish: Boolean = false,
    )

    private val lock = Any()
    private var generation: Long = 0L
    private val activeHighPriorityIds = LinkedHashSet<String>()
    private val highPriorityJobs = HashMap<String, TrackedJob>()
    private var backgroundJob: Job? = null
    private var warmedManifestGeneration: Int? = null
    private val warmedPlacementKeys = HashSet<String>()

    fun beginHighPriorityOperation(): OperationToken {
        val jobToCancel: Job?
        val token: OperationToken
        synchronized(lock) {
            val opId = UUID.randomUUID().toString()
            token = OperationToken(id = opId, generation = generation)
            activeHighPriorityIds.add(opId)
            jobToCancel = backgroundJob
            backgroundJob = null
        }
        jobToCancel?.cancel()
        return token
    }

    fun trackHighPriorityJob(token: OperationToken, job: Job) {
        val shouldCancel: Boolean
        var previousToCancel: Job? = null
        var trackedEntry: TrackedJob? = null
        synchronized(lock) {
            if (token.generation != generation || token.id !in activeHighPriorityIds) {
                shouldCancel = true
            } else {
                shouldCancel = false
                val existing = highPriorityJobs[token.id]
                if (existing != null && existing.job === job) {
                    return
                }
                if (job.isActive) {
                    previousToCancel = existing?.job
                    val entry = TrackedJob(job = job, ownedByFinish = false)
                    highPriorityJobs[token.id] = entry
                    trackedEntry = entry
                }
            }
        }
        previousToCancel?.cancel()
        if (shouldCancel) {
            job.cancel()
            return
        }
        val entry = trackedEntry ?: return
        job.invokeOnCompletion {
            synchronized(lock) {
                if (token.generation == generation &&
                    highPriorityJobs[token.id] === entry &&
                    !entry.ownedByFinish
                ) {
                    highPriorityJobs.remove(token.id)
                }
            }
        }
    }

    fun finishHighPriorityOperation(
        token: OperationToken,
        continuationJob: Job? = null,
        warmedPlacementKey: String? = null,
        manifestGeneration: Int? = null,
        scheduleBackgroundWhenIdle: Boolean = false,
        backgroundTask: BackgroundWarmupTask? = null,
    ) {
        var shouldCancelContinuation = false
        var previousToCancel: Job? = null
        var finishEntry: TrackedJob? = null
        var shouldScheduleBackground = false
        synchronized(lock) {
            if (token.generation != generation || token.id !in activeHighPriorityIds) {
                shouldCancelContinuation = true
            } else {
                val previous = highPriorityJobs[token.id]
                if (continuationJob != null && continuationJob.isActive) {
                    if (previous != null && previous.job !== continuationJob) {
                        previousToCancel = previous.job
                    }
                    // Keep active until continuation finishes.
                    val entry = TrackedJob(job = continuationJob, ownedByFinish = true)
                    highPriorityJobs[token.id] = entry
                    finishEntry = entry
                } else {
                    activeHighPriorityIds.remove(token.id)
                    highPriorityJobs.remove(token.id)
                    if (previous != null && previous.job !== continuationJob) {
                        previousToCancel = previous.job
                    }
                    if (continuationJob == null || !continuationJob.isCancelled) {
                        recordWarmedPlacementLocked(warmedPlacementKey, manifestGeneration)
                    }
                    shouldScheduleBackground = scheduleBackgroundWhenIdle &&
                        backgroundTask != null &&
                        activeHighPriorityIds.isEmpty() &&
                        backgroundJob == null
                }
            }
        }
        previousToCancel?.cancel()
        if (shouldCancelContinuation) {
            continuationJob?.cancel()
            return
        }
        if (finishEntry != null && continuationJob != null) {
            continuationJob.invokeOnCompletion { cause ->
                val resumeBackground = synchronized(lock) {
                    if (token.generation != generation || highPriorityJobs[token.id] !== finishEntry) {
                        return@synchronized false
                    }
                    highPriorityJobs.remove(token.id)
                    activeHighPriorityIds.remove(token.id)
                    if (cause == null) {
                        recordWarmedPlacementLocked(warmedPlacementKey, manifestGeneration)
                    }
                    scheduleBackgroundWhenIdle &&
                        backgroundTask != null &&
                        activeHighPriorityIds.isEmpty() &&
                        backgroundJob == null
                }
                if (resumeBackground && backgroundTask != null) {
                    scheduleBackgroundWarmup(
                        debounceMs = 0L,
                        task = backgroundTask,
                    )
                }
            }
            return
        }
        if (shouldScheduleBackground && backgroundTask != null) {
            scheduleBackgroundWarmup(
                debounceMs = 0L,
                task = backgroundTask,
            )
        }
    }

    fun cancelHighPriorityOperation(
        token: OperationToken,
        scheduleBackgroundWhenIdle: Boolean = false,
        backgroundTask: BackgroundWarmupTask? = null,
    ) {
        val jobToCancel: Job?
        val shouldScheduleBackground: Boolean
        synchronized(lock) {
            if (token.generation != generation || !activeHighPriorityIds.remove(token.id)) return
            jobToCancel = highPriorityJobs.remove(token.id)?.job
            shouldScheduleBackground = scheduleBackgroundWhenIdle &&
                backgroundTask != null &&
                activeHighPriorityIds.isEmpty() &&
                backgroundJob == null
        }
        jobToCancel?.cancel()
        if (shouldScheduleBackground && backgroundTask != null) {
            scheduleBackgroundWarmup(
                debounceMs = 0L,
                task = backgroundTask,
            )
        }
    }

    fun scheduleBackgroundWarmup(
        debounceMs: Long,
        task: BackgroundWarmupTask,
    ) {
        val job: Job
        synchronized(lock) {
            if (activeHighPriorityIds.isNotEmpty() || backgroundJob != null) return
            val expectedGen = generation
            job = scope.launch(start = CoroutineStart.LAZY) {
                try {
                    if (debounceMs > 0L) {
                        delay(debounceMs)
                    }
                    if (!canContinueBackground(expectedGen)) return@launch

                    val loaded = task.loadManifestKeys() ?: return@launch
                    val (manifestGen, rawKeys) = loaded
                    if (!canContinueBackground(expectedGen)) return@launch

                    val remainingKeys = synchronized(lock) {
                        if (generation != expectedGen || activeHighPriorityIds.isNotEmpty()) {
                            return@synchronized emptyList()
                        }
                        if (warmedManifestGeneration != manifestGen) {
                            warmedManifestGeneration = manifestGen
                            warmedPlacementKeys.clear()
                        }
                        val unique = LinkedHashSet<String>(rawKeys.size)
                        for (key in rawKeys) {
                            if (key.isNotBlank() && key !in warmedPlacementKeys) {
                                unique.add(key)
                            }
                        }
                        unique.toList()
                    }
                    if (remainingKeys.isEmpty()) return@launch

                    val dedupPacks = PackWarmupDeduplicator()
                    val semaphore = Semaphore(MAX_CONCURRENT_BACKGROUND_PLACEMENTS)
                    coroutineScope {
                        for (placementKey in remainingKeys) {
                            launch {
                                semaphore.withPermit {
                                    if (!canContinueBackground(expectedGen)) return@withPermit
                                    val succeeded = try {
                                        task.warmPlacement(placementKey, dedupPacks)
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (_: Throwable) {
                                        false
                                    }
                                    if (succeeded) {
                                        currentCoroutineContext().ensureActive()
                                        synchronized(lock) {
                                            if (generation == expectedGen) {
                                                recordWarmedPlacementLocked(placementKey, manifestGen)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                } finally {
                    val self = coroutineContext[Job]
                    synchronized(lock) {
                        if (backgroundJob === self) {
                            backgroundJob = null
                        }
                    }
                }
            }
            backgroundJob = job
        }
        job.start()
    }

    fun cancelAll() {
        val bgToCancel: Job?
        val hpToCancel: List<Job>
        synchronized(lock) {
            generation += 1L
            bgToCancel = backgroundJob
            backgroundJob = null
            hpToCancel = highPriorityJobs.values.map { it.job }
            highPriorityJobs.clear()
            activeHighPriorityIds.clear()
            warmedManifestGeneration = null
            warmedPlacementKeys.clear()
        }
        bgToCancel?.cancel()
        hpToCancel.forEach { it.cancel() }
    }

    private fun canContinueBackground(expectedGen: Long): Boolean = synchronized(lock) {
        generation == expectedGen && activeHighPriorityIds.isEmpty()
    }

    private fun recordWarmedPlacementLocked(placementKey: String?, manifestGeneration: Int?) {
        if (placementKey == null || manifestGeneration == null) return
        if (warmedManifestGeneration != manifestGeneration) {
            warmedManifestGeneration = manifestGeneration
            warmedPlacementKeys.clear()
        }
        warmedPlacementKeys.add(placementKey)
    }

    internal companion object {
        internal const val MAX_CONCURRENT_BACKGROUND_PLACEMENTS = 3
        internal const val DEFAULT_IDLE_DEBOUNCE_MS = 300L
    }
}
