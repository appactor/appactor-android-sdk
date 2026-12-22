package com.appactor.android.pipeline

import android.app.job.JobParameters
import android.app.job.JobService
import com.appactor.android.api.AppActor
import com.appactor.android.internal.logging.AppActorLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * OS-scheduled background retry service that wakes on any network connection to drain queued
 * Play receipts within Google Play's 3-day auto-refund window even across app process death.
 */
internal class AppActorReceiptRetryJobService : JobService() {

    private data class RunningJob(
        val job: Job,
        val stoppedBySystem: AtomicBoolean = AtomicBoolean(false),
    )

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val runningJobs = ConcurrentHashMap<Int, RunningJob>()

    override fun onStartJob(params: JobParameters): Boolean {
        val stoppedBySystem = AtomicBoolean(false)
        lateinit var runningJob: RunningJob
        val job = serviceScope.launch(start = CoroutineStart.LAZY) {
            val processor = AppActor.captureOsRetryJobProcessor()
            processor?.beginOsJobDrain()
            var needsReschedule = false
            try {
                needsReschedule = if (processor != null) {
                    processor.drainForScheduler()
                } else {
                    AppActor.drainAfterProcessDeath(applicationContext)
                }
            } catch (throwable: Throwable) {
                AppActorLogger.warn("[RetryJobService] Receipt retry job failed: ${throwable.message}")
                needsReschedule = true
            } finally {
                runningJobs.remove(params.jobId, runningJob)
                val stopped = stoppedBySystem.get()
                if (!stopped) {
                    // When the SDK runtime handles rescheduling, release RETRY_JOB_ID first so
                    // JobScheduler.schedule() never self-cancels an active onStartJob execution.
                    jobFinished(params, processor == null && needsReschedule)
                }
                processor?.endOsJobDrain(reschedule = !stopped)
            }
        }
        runningJob = RunningJob(job = job, stoppedBySystem = stoppedBySystem)
        runningJobs[params.jobId] = runningJob
        job.start()
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        runningJobs.remove(params.jobId)?.let { active ->
            active.stoppedBySystem.set(true)
            active.job.cancel()
        }
        return true
    }

    override fun onDestroy() {
        runningJobs.values.forEach { active ->
            active.stoppedBySystem.set(true)
            active.job.cancel()
        }
        runningJobs.clear()
        serviceScope.cancel()
        super.onDestroy()
    }
}
