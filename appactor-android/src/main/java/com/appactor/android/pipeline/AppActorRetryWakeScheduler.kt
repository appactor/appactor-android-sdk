package com.appactor.android.pipeline

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import com.appactor.android.internal.logging.AppActorLogger
import com.appactor.android.storage.AppActorAtomicJsonReceiptQueueStore
import com.appactor.android.storage.AppActorReceiptQueuePhase
import com.appactor.android.storage.AppActorReceiptQueueStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Owns the retry-wake scheduler for the payment pipeline, pairing an in-process coroutine timer
 * with OS [JobScheduler] and [ConnectivityManager] callbacks so offline receipts still drain
 * reliably before Google Play's 3-day auto-refund window across backgrounding or process death.
 */
internal class AppActorRetryWakeScheduler(
    private val queueStore: AppActorReceiptQueueStore,
    private val backgroundScope: CoroutineScope,
    private val dateProviderMillis: () -> Long,
    private val activeRateLimitCooldown: (nowMillis: Long) -> Long?,
    private val runDrainUnderPipelineLock: suspend (limit: Int) -> Unit,
    context: Context? = null,
    private val priorHeadlessDrainJob: Job? = null,
) {

    private companion object {
        private const val RETRY_JOB_ID = 748219
    }

    private val appContext = context?.applicationContext
    private val retryWakeLock = Any()
    private var retryWakeJob: Job? = null
    private var scheduledRetryAtMillis: Long? = null
    private var drainingJob: Job? = null
    private var activeOsJobCount: Int = 0
    @Volatile
    private var isShutDown: Boolean = false
    private var networkCallbackRegistered: Boolean = false

    private val connectivityManager: ConnectivityManager? = appContext?.let {
        runCatching { it.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager }.getOrNull()
    }

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            if (isShutDown) return
            val pendingDrain = priorHeadlessDrainJob
            if (pendingDrain?.isActive == true) {
                backgroundScope.launch {
                    pendingDrain.join()
                    if (!isShutDown && hasRecoverableWork()) {
                        scheduleNextRetryWake()
                    }
                }
                return
            }
            if (hasRecoverableWork()) {
                scheduleNextRetryWake()
            }
        }
    }

    init {
        registerConnectivityCallbackIfNeeded()
    }

    private fun registerConnectivityCallbackIfNeeded() {
        val manager = connectivityManager ?: return
        synchronized(retryWakeLock) {
            if (isShutDown || networkCallbackRegistered) return
            runCatching {
                manager.registerDefaultNetworkCallback(networkCallback)
                networkCallbackRegistered = true
            }.onFailure { throwable ->
                AppActorLogger.debug("[RetryWake] Network callback unavailable: ${throwable.message}")
            }
        }
    }

    private fun hasRecoverableWork(): Boolean =
        queueStore.snapshot().any { it.phase != AppActorReceiptQueuePhase.DeadLettered }

    private fun nextReadyAtMillis(nowMillis: Long = dateProviderMillis()): Long? {
        val stalePostingThreshold = nowMillis - AppActorAtomicJsonReceiptQueueStore.STALE_CLAIM_THRESHOLD_MILLIS
        val cooldown = activeRateLimitCooldown(nowMillis) ?: nowMillis
        return queueStore.snapshot()
            .mapNotNull { item ->
                when (item.phase) {
                    AppActorReceiptQueuePhase.DeadLettered -> null

                    AppActorReceiptQueuePhase.NeedsPost -> maxOf(item.nextRetryAtMillis, cooldown)
                    AppActorReceiptQueuePhase.NeedsFinish -> item.nextRetryAtMillis

                    AppActorReceiptQueuePhase.Posting -> {
                        val claimedAt = item.claimedAtMillis ?: return@mapNotNull cooldown
                        if (claimedAt <= stalePostingThreshold) {
                            cooldown
                        } else {
                            maxOf(cooldown, claimedAt + AppActorAtomicJsonReceiptQueueStore.STALE_CLAIM_THRESHOLD_MILLIS)
                        }
                    }
                }
            }
            .minOrNull()
    }

    fun beginOsJobDrain() {
        synchronized(retryWakeLock) {
            activeOsJobCount += 1
        }
    }

    fun endOsJobDrain(reschedule: Boolean, limit: Int = 20) {
        synchronized(retryWakeLock) {
            if (activeOsJobCount > 0) {
                activeOsJobCount -= 1
            }
        }
        if (reschedule) {
            scheduleNextRetryWake(limit)
        }
    }

    fun scheduleNextRetryWake(limit: Int = 20) {
        val now = dateProviderMillis()
        synchronized(retryWakeLock) {
            if (isShutDown) return
            if (drainingJob?.isActive == true) {
                nextReadyAtMillis(now)?.let { syncOsRetryJobLocked(maxOf(it - now, 0L)) }
                return
            }
            val nextReadyAt = nextReadyAtMillis(now) ?: run {
                retryWakeJob?.cancel()
                retryWakeJob = null
                scheduledRetryAtMillis = null
                cancelOsRetryJobLocked()
                return
            }

            val delayMillis = if (nextReadyAt <= now) 0L else maxOf(nextReadyAt - now, 250L)
            syncOsRetryJobLocked(delayMillis)

            if (nextReadyAt <= now) {
                val immediateWakeArmed = scheduledRetryAtMillis == null && retryWakeJob?.isActive == true
                if (immediateWakeArmed) {
                    return
                }
                retryWakeJob?.cancel()
                scheduledRetryAtMillis = null
                launchRetryWake(limit, delayMillis = 0L)
                return
            }

            if (scheduledRetryAtMillis == nextReadyAt && retryWakeJob?.isActive == true) {
                return
            }

            retryWakeJob?.cancel()
            scheduledRetryAtMillis = nextReadyAt
            launchRetryWake(limit, delayMillis = delayMillis)
        }
    }

    fun shutdown() {
        val manager = connectivityManager
        synchronized(retryWakeLock) {
            isShutDown = true
            retryWakeJob?.cancel()
            retryWakeJob = null
            scheduledRetryAtMillis = null
            if (networkCallbackRegistered && manager != null) {
                runCatching { manager.unregisterNetworkCallback(networkCallback) }
                networkCallbackRegistered = false
            }
        }
    }

    private fun syncOsRetryJobLocked(minLatencyMillis: Long) {
        if (activeOsJobCount > 0) return
        val ctx = appContext ?: return
        runCatching {
            val scheduler = ctx.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler
                ?: return@runCatching
            val info = JobInfo.Builder(
                RETRY_JOB_ID,
                ComponentName(ctx, AppActorReceiptRetryJobService::class.java),
            )
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setMinimumLatency(minLatencyMillis.coerceAtLeast(0L))
                .build()
            scheduler.schedule(info)
        }.onFailure { throwable ->
            AppActorLogger.debug("[RetryWake] JobScheduler schedule skipped: ${throwable.message}")
        }
    }

    private fun cancelOsRetryJobLocked() {
        if (activeOsJobCount > 0) return
        val ctx = appContext ?: return
        runCatching {
            val scheduler = ctx.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler
                ?: return@runCatching
            scheduler.cancel(RETRY_JOB_ID)
        }
    }

    private fun launchRetryWake(limit: Int, delayMillis: Long) {
        lateinit var thisJob: Job
        thisJob = backgroundScope.launch(start = CoroutineStart.LAZY) {
            if (delayMillis > 0L) {
                delay(delayMillis)
            }
            synchronized(retryWakeLock) {
                if (isShutDown || retryWakeJob !== thisJob) return@launch
                drainingJob = thisJob
            }
            try {
                runDrainUnderPipelineLock(limit)
            } finally {
                synchronized(retryWakeLock) {
                    if (retryWakeJob === thisJob) {
                        retryWakeJob = null
                        scheduledRetryAtMillis = null
                        drainingJob = null
                    }
                }
                if (isActive && !isShutDown) {
                    scheduleNextRetryWake(limit)
                }
            }
        }
        retryWakeJob = thisJob
        thisJob.start()
    }
}
