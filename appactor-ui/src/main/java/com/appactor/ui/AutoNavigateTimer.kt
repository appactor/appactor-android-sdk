package com.appactor.ui

import com.appactor.screens.ResolvedAutoNavigate

/**
 * Pure monotonic pause/resume timer controller for `<AutoNavigate>`.
 * Pauses when the screen is backgrounded or covered, cancels on exit/navigation, and fires strictly once.
 */
internal class AutoNavigateController(
    totalDelayMs: Long,
    private val elapsedMsProvider: () -> Long,
) {
    private var remainingMs: Long = totalDelayMs.coerceAtLeast(0L)
    private var activeSinceElapsedMs: Long? = null
    private var paused: Boolean = true
    private var cancelled: Boolean = false
    private var fired: Boolean = false

    val isCancelled: Boolean
        get() = cancelled

    val hasFired: Boolean
        get() = fired

    fun remainingDelayMs(): Long {
        if (cancelled || fired) return 0L
        val since = activeSinceElapsedMs
        if (paused || since == null) return remainingMs
        val delta = (elapsedMsProvider() - since).coerceAtLeast(0L)
        return (remainingMs - delta).coerceAtLeast(0L)
    }

    fun resume() {
        if (cancelled || fired || !paused) return
        paused = false
        activeSinceElapsedMs = elapsedMsProvider()
    }

    fun pause() {
        if (cancelled || fired || paused) return
        val since = activeSinceElapsedMs
        if (since != null) {
            val delta = (elapsedMsProvider() - since).coerceAtLeast(0L)
            remainingMs = (remainingMs - delta).coerceAtLeast(0L)
        }
        activeSinceElapsedMs = null
        paused = true
    }

    fun cancel() {
        cancelled = true
        paused = true
        activeSinceElapsedMs = null
    }

    /**
     * Advances remaining time from the monotonic clock and marks fired strictly once when elapsed.
     */
    fun checkAndFire(): Boolean {
        if (cancelled || fired || paused) return false
        val now = elapsedMsProvider()
        val since = activeSinceElapsedMs ?: now
        val delta = (now - since).coerceAtLeast(0L)
        remainingMs = (remainingMs - delta).coerceAtLeast(0L)
        activeSinceElapsedMs = now
        if (remainingMs <= 0L) {
            fired = true
            paused = true
            activeSinceElapsedMs = null
            return true
        }
        return false
    }

    companion object {
        fun delayMsOf(autoNavigate: ResolvedAutoNavigate): Long? {
            autoNavigate.afterMs?.let { return it.toLong().coerceAtLeast(0L) }
            val seconds = autoNavigate.after ?: return null
            if (!seconds.isFinite() || seconds < 0.0) return null
            return (seconds * 1_000.0).toLong().coerceAtLeast(0L)
        }
    }
}
