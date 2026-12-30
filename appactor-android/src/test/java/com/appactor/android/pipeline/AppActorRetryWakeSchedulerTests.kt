package com.appactor.android.pipeline

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import com.appactor.android.api.queueItem
import com.appactor.android.internal.runtime.appActorBackgroundScope
import com.appactor.android.storage.AppActorReceiptQueueStore
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

// Coverage note: also pin that the completion cleanup clears the fields only while they
// still hold its own job, that the dedup-skip (scheduledRetryAtMillis == nextReadyAt with an active
// job) spawns no second wake, and that a wake replaced after its delay doesn't drain.
class AppActorRetryWakeSchedulerTests {

    @Test
    fun `a drain that re-arms the wake for a failed receipt runs to its end`() = runBlocking {
        val now = 1_000_000L
        val queueStore = mockk<AppActorReceiptQueueStore>()
        every { queueStore.snapshot() } returns listOf(queueItem().copy(nextRetryAtMillis = now))
        val scope = appActorBackgroundScope()
        val drainFinished = CompletableDeferred<Unit>()
        lateinit var scheduler: AppActorRetryWakeScheduler
        scheduler = AppActorRetryWakeScheduler(
            queueStore = queueStore,
            backgroundScope = scope,
            dateProviderMillis = { now },
            activeRateLimitCooldown = { null },
            runDrainUnderPipelineLock = {
                // The first receipt failed and retries in a minute; the drainer re-arms the wake.
                every { queueStore.snapshot() } returns listOf(queueItem().copy(nextRetryAtMillis = now + 60_000))
                scheduler.scheduleNextRetryWake()
                // Posting the next claimed receipt suspends.
                delay(50)
                drainFinished.complete(Unit)
            },
        )

        scheduler.scheduleNextRetryWake()

        withTimeout(5_000) { drainFinished.await() }
        scope.cancel()
    }

    @Test
    fun `onAvailable waits for priorHeadlessDrainJob before reading queueStore`() = runBlocking {
        val now = 1_000_000L
        val queueStore = mockk<AppActorReceiptQueueStore>()
        every { queueStore.snapshot() } returns listOf(queueItem().copy(nextRetryAtMillis = now))
        val callbackSlot = slot<ConnectivityManager.NetworkCallback>()
        val connectivityManager = mockk<ConnectivityManager>(relaxed = true)
        every { connectivityManager.registerDefaultNetworkCallback(capture(callbackSlot)) } answers {}
        val context = mockk<Context>(relaxed = true)
        every { context.applicationContext } returns context
        every { context.getSystemService(Context.CONNECTIVITY_SERVICE) } returns connectivityManager
        every { context.getSystemService(Context.JOB_SCHEDULER_SERVICE) } returns null

        val drainGate = CompletableDeferred<Unit>()
        val priorDrain = async { drainGate.await() }
        val scope = appActorBackgroundScope()
        val wakeRan = CompletableDeferred<Unit>()
        val scheduler = AppActorRetryWakeScheduler(
            queueStore = queueStore,
            backgroundScope = scope,
            dateProviderMillis = { now },
            activeRateLimitCooldown = { null },
            runDrainUnderPipelineLock = { wakeRan.complete(Unit) },
            context = context,
            priorHeadlessDrainJob = priorDrain,
        )

        try {
            callbackSlot.captured.onAvailable(mockk<Network>())
            delay(100)
            verify(exactly = 0) { queueStore.snapshot() }
            assertFalse(wakeRan.isCompleted)

            drainGate.complete(Unit)
            withTimeout(5_000) { wakeRan.await() }
            verify(atLeast = 1) { queueStore.snapshot() }
            assertTrue(wakeRan.isCompleted)
        } finally {
            scheduler.shutdown()
            scope.cancel()
        }
    }
}
