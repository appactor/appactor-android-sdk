package com.appactor.android.internal

import android.os.SystemClock
import com.appactor.android.models.AppActorSubscriptionStatus
import java.time.Instant
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import kotlin.math.roundToLong

/** Monotonic-anchored calibrated clock for verification, expiry, and cache TTL checks. */
internal object AppActorClock {
    internal const val MIN_PLAUSIBLE_EPOCH_SECONDS: Double = 1_577_836_800.0 // 2020-01-01T00:00:00Z
    internal const val MAX_PLAUSIBLE_EPOCH_SECONDS: Double = 4_102_444_800.0 // 2100-01-01T00:00:00Z

    private data class ClockAnchor(
        val serverMillis: Long,
        val elapsedRealtimeMillis: Long,
    )

    @Volatile
    private var monotonicAnchor: ClockAnchor? = null

    @Volatile
    private var deviceNowMillisProvider: () -> Long = System::currentTimeMillis

    @Volatile
    private var elapsedRealtimeMillisProvider: () -> Long = ::defaultElapsedRealtimeMillis

    private fun defaultElapsedRealtimeMillis(): Long = try {
        SystemClock.elapsedRealtime()
    } catch (error: RuntimeException) {
        if (error.message?.contains("not mocked") == true) {
            System.nanoTime() / 1_000_000L
        } else {
            throw error
        }
    }

    internal fun elapsedRealtimeMillis(): Long = elapsedRealtimeMillisProvider()

    internal fun currentTimeMillis(): Long {
        val anchor = monotonicAnchor
        return if (anchor != null) {
            val elapsedDelta = (elapsedRealtimeMillisProvider() - anchor.elapsedRealtimeMillis).coerceAtLeast(0L)
            anchor.serverMillis + elapsedDelta
        } else {
            deviceNowMillisProvider()
        }
    }

    internal fun currentEpochSeconds(): Double = currentTimeMillis() / 1000.0

    internal fun calibratedTimestampMs(): Long = currentTimeMillis()

    internal fun calibratedNowSeconds(): Double = currentEpochSeconds()

    internal fun calibrateToEpochSeconds(serverEpochSeconds: Double): Boolean {
        if (!serverEpochSeconds.isFinite()) return false
        if (serverEpochSeconds !in MIN_PLAUSIBLE_EPOCH_SECONDS..MAX_PLAUSIBLE_EPOCH_SECONDS) {
            return false
        }
        val serverMillis = (serverEpochSeconds * 1000.0).roundToLong()
        monotonicAnchor = ClockAnchor(
            serverMillis = serverMillis,
            elapsedRealtimeMillis = elapsedRealtimeMillisProvider(),
        )
        return true
    }

    internal fun parseHttpDateEpochSeconds(headerValue: String?): Double? {
        val trimmed = headerValue?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return runCatching {
            val instant = ZonedDateTime.parse(trimmed, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant()
            instant.toEpochMilli() / 1000.0
        }.getOrNull()
    }

    internal fun isEntitledAt(
        storedIsActive: Boolean,
        expirationDate: Instant?,
        gracePeriodExpiresAt: Instant? = null,
        subscriptionStatus: AppActorSubscriptionStatus? = null,
        nowMillis: Long = currentTimeMillis(),
    ): Boolean {
        if (!storedIsActive) return false
        val effectiveExpiration = if (subscriptionStatus == AppActorSubscriptionStatus.GracePeriod) {
            if (gracePeriodExpiresAt == null) return true
            maxOf(expirationDate ?: gracePeriodExpiresAt, gracePeriodExpiresAt)
        } else {
            expirationDate
        }
        return effectiveExpiration == null || effectiveExpiration.isAfter(Instant.ofEpochMilli(nowMillis))
    }

    internal fun resetForTests() {
        monotonicAnchor = null
        deviceNowMillisProvider = System::currentTimeMillis
        elapsedRealtimeMillisProvider = ::defaultElapsedRealtimeMillis
    }

    internal fun setClockForTests(
        provider: () -> Long,
        offsetMillis: Long = 0L,
        elapsedRealtimeProvider: () -> Long = ::defaultElapsedRealtimeMillis,
    ) {
        deviceNowMillisProvider = provider
        elapsedRealtimeMillisProvider = elapsedRealtimeProvider
        monotonicAnchor = if (offsetMillis != 0L) {
            ClockAnchor(
                serverMillis = provider() + offsetMillis,
                elapsedRealtimeMillis = elapsedRealtimeProvider(),
            )
        } else {
            null
        }
    }
}
