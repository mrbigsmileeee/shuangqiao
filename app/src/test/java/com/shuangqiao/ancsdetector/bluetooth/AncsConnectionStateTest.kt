package com.shuangqiao.ancsdetector.bluetooth

import com.shuangqiao.ancsdetector.ancs.AncsUuids
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AncsConnectionStateTest {
    @Test
    fun `terminal states use simple user-facing Chinese labels`() {
        val failed = AncsConnectionState.Failed("ANCS service not found")
        val disconnected = AncsConnectionState.Disconnected("remote device closed")
        val paused = AncsConnectionState.ReconnectPaused

        assertTrue(failed.isTerminal)
        assertEquals("连接遇到困难", failed.label)
        assertTrue(disconnected.isTerminal)
        assertEquals("已断开", disconnected.label)
        assertTrue(paused.isTerminal)
        assertEquals("连接遇到困难", paused.label)
    }

    @Test
    fun `pairing failure is a terminal state with a user-facing label`() {
        val pairingFailed = AncsConnectionState.PairingFailed

        assertTrue(pairingFailed.isTerminal)
        assertEquals("配对失败，请重新配对", pairingFailed.label)
    }

    @Test
    fun `active and recoverable states use simple user-facing Chinese labels`() {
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
                "未连接",
                "连接中…",
                "连接中…",
                "连接中…",
                "已连接",
                "蓝牙已关闭",
                "需要附近设备权限",
                "正在尝试恢复连接",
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
