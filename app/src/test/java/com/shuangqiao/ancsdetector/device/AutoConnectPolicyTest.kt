package com.shuangqiao.ancsdetector.device

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoConnectPolicyTest {
    @Test
    fun `allows auto connect only when wanted and not paused`() {
        assertTrue(AutoConnectPolicy.shouldAutoConnect(wanted = true, pausedByUser = false))
        assertFalse(AutoConnectPolicy.shouldAutoConnect(wanted = true, pausedByUser = true))
        assertFalse(AutoConnectPolicy.shouldAutoConnect(wanted = false, pausedByUser = false))
        assertFalse(AutoConnectPolicy.shouldAutoConnect(wanted = false, pausedByUser = true))
    }
}