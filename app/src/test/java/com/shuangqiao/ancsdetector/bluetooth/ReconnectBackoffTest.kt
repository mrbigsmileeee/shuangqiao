package com.shuangqiao.ancsdetector.bluetooth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ReconnectBackoffTest {
    @Test
    fun `advances through exponential delays and caps at sixty seconds`() {
        val backoff = ReconnectBackoff(random = { 0.0 })

        assertEquals(
            listOf(1_000L, 2_000L, 4_000L, 8_000L, 16_000L, 32_000L, 60_000L),
            List(7) { backoff.nextDelayMillis() },
        )
        assertEquals(7, backoff.attempt)
        assertEquals(60_000L, backoff.nextDelayMillis())
        assertEquals(60_000L, backoff.nextDelayMillis())
        assertEquals(9, backoff.attempt)
    }

    @Test
    fun `adds up to twenty percent jitter before the capped attempt`() {
        val backoff = ReconnectBackoff(random = { 1.0 })

        assertEquals(1_200L, backoff.nextDelayMillis())
        assertEquals(2_400L, backoff.nextDelayMillis())
        assertEquals(4_800L, backoff.nextDelayMillis())
        assertEquals(9_600L, backoff.nextDelayMillis())
        assertEquals(19_200L, backoff.nextDelayMillis())
        assertEquals(38_400L, backoff.nextDelayMillis())
        assertEquals(60_000L, backoff.nextDelayMillis())
    }

    @Test
    fun `uses deterministic midpoint jitter`() {
        val backoff = ReconnectBackoff(random = { 0.5 })

        assertEquals(1_100L, backoff.nextDelayMillis())
    }

    @Test
    fun `jittered values stay inside the configured range`() {
        for (sample in 0..100) {
            val randomValue = sample / 100.0
            val delay = ReconnectBackoff(random = { randomValue }).nextDelayMillis()

            assertTrue("delay=$delay sample=$sample", delay in 1_000L..1_200L)
        }
    }

    @Test
    fun `reset returns the state to the first attempt`() {
        val backoff = ReconnectBackoff(random = { 0.0 })
        backoff.nextDelayMillis()
        backoff.nextDelayMillis()

        backoff.reset()

        assertEquals(0, backoff.attempt)
        assertEquals(1_000L, backoff.nextDelayMillis())
        assertEquals(1, backoff.attempt)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `rejects an empty delay schedule`() {
        ReconnectBackoff(baseDelaysMillis = emptyList())
    }

    @Test(expected = IllegalArgumentException::class)
    fun `rejects jitter ratios outside zero to one`() {
        ReconnectBackoff(jitterRatio = 1.01)
    }
}
