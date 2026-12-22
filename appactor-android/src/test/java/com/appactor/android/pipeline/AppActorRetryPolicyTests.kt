package com.appactor.android.pipeline

import com.appactor.android.backend.mappers.toInstantOrNull
import org.junit.Assert.assertEquals
import org.junit.Test

class AppActorRetryPolicyTests {
    @Test
    fun `offset timestamps represent the same instant`() {
        val instant = java.time.Instant.EPOCH
        assertEquals(instant, "1970-01-01T00:00:00Z".toInstantOrNull())
        assertEquals(instant, "1970-01-01T00:00:00+00:00".toInstantOrNull())
        assertEquals(instant, "1970-01-01T03:00:00+03:00".toInstantOrNull())
    }

    @Test
    fun `jitter spreads retries and server delay is capped`() {
        assertEquals(1500L, AppActorRetryPolicy.nextRetryAtMillis(0, 1, null) { -0.25 })
        assertEquals(2500L, AppActorRetryPolicy.nextRetryAtMillis(0, 1, null) { 0.25 })
        assertEquals(3600000L, AppActorRetryPolicy.nextRetryAtMillis(0, 1, 999999.0))
    }


    @Test
    fun `retry policy prefers server retry after when it exceeds backoff`() {
        val next = AppActorRetryPolicy.nextRetryAtMillis(
            nowMillis = 1_000L,
            retryCount = 1,
            retryAfterSeconds = 10.0,
        )

        assertEquals(11_000L, next)
    }

    @Test
    fun `retry policy falls back to exponential backoff when server delay is smaller`() {
        val next = AppActorRetryPolicy.nextRetryAtMillis(
            nowMillis = 1_000L,
            retryCount = 3,
            retryAfterSeconds = 1.0,
            jitter = { 0.0 },
        )

        assertEquals(9_000L, next)
    }

    @Test
    fun `retry policy caps exponential backoff at one hour`() {
        val next = AppActorRetryPolicy.nextRetryAtMillis(
            nowMillis = 1_000L,
            retryCount = 20,
            retryAfterSeconds = null,
        )

        assertEquals(3_601_000L, next)
    }
}
