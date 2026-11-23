package com.shuangqiao.ancsdetector.bluetooth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FastReconnectPolicyTest {
    @Test
    fun `fast window allows retries up to the configured quota`() {
        assertTrue(FastReconnectPolicy.shouldUseFastRetry(0))
        assertTrue(FastReconnectPolicy.shouldUseFastRetry(FastReconnectPolicy.FAST_RETRY_ATTEMPTS - 1))
    }

    @Test
    fun `fast window closes once the quota is used`() {
        assertFalse(FastReconnectPolicy.shouldUseFastRetry(FastReconnectPolicy.FAST_RETRY_ATTEMPTS))
        assertFalse(FastReconnectPolicy.shouldUseFastRetry(FastReconnectPolicy.FAST_RETRY_ATTEMPTS + 5))
    }

    @Test
    fun `fast retry interval is two seconds so recovery lands inside ten seconds`() {
        assertEquals(2_000L, FastReconnectPolicy.FAST_RETRY_DELAY_MILLIS)
        assertEquals(10, FastReconnectPolicy.FAST_RETRY_ATTEMPTS)
        // 前 5 次快速重试覆盖断连后约 10 秒，满足「10 秒内恢复」的目标。
        assertTrue(FastReconnectPolicy.FAST_RETRY_DELAY_MILLIS * 5 <= 10_000L)
    }
}