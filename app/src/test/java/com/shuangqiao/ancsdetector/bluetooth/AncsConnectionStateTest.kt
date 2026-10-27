package com.shuangqiao.ancsdetector.bluetooth

import com.shuangqiao.ancsdetector.ancs.AncsUuids
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AncsConnectionStateTest {
    @Test
    fun `failure and disconnected states are terminal and readable`() {
        val failed = AncsConnectionState.Failed("ANCS service not found")
        val disconnected = AncsConnectionState.Disconnected("remote device closed")

        assertTrue(failed.isTerminal)
        assertEquals("Failed: ANCS service not found", failed.label)
        assertTrue(disconnected.isTerminal)
        assertEquals("Disconnected: remote device closed", disconnected.label)
    }

    @Test
    fun `active and recoverable states are not terminal`() {
        val states = listOf(
            AncsConnectionState.Idle,
            AncsConnectionState.Connecting,
            AncsConnectionState.DiscoveringServices,
            AncsConnectionState.Subscribing,
            AncsConnectionState.Ready,
            AncsConnectionState.BluetoothOff,
            AncsConnectionState.PermissionRequired,
            AncsConnectionState.WaitingToRetry(attempt = 3, delayMillis = 4_000),
        )

        assertTrue(states.all { !it.isTerminal })
        assertEquals(
            listOf(
                "Idle",
                "Connecting",
                "Discovering services",
                "Subscribing",
                "Ready",
                "蓝牙已关闭",
                "需要附近设备权限",
                "重连等待中（第 3 次，4s 后）",
            ),
            states.map { it.label },
        )
    }

    @Test
    fun `subscription plan enables notification source before data source`() {
        val plan = AncsSubscriptionPlan()

        assertEquals(AncsUuids.NOTIFICATION_SOURCE, plan.current())
        assertFalse(plan.isComplete)
        assertEquals(AncsUuids.DATA_SOURCE, plan.advanceAfter(AncsUuids.NOTIFICATION_SOURCE))
        assertFalse(plan.isComplete)
        assertEquals(null, plan.advanceAfter(AncsUuids.DATA_SOURCE))
        assertTrue(plan.isComplete)
    }
}
