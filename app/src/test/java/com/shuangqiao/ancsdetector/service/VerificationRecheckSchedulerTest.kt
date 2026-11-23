package com.shuangqiao.ancsdetector.service

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [VerificationRecheckScheduler] 的目标绑定：覆盖 Codex 复审 P1-2——
 * 某台设备（例如其他蓝牙外设）的广播不能把当前 iPhone 已排好的重查一并取消。
 *
 * 纯 JVM 协程测试，不依赖 Android 广播（真实广播时序由隔离测试覆盖）。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class VerificationRecheckSchedulerTest {

    @Test
    fun `unrelated device cancel does not stop current target recheck`() = runTest {
        val scheduler = VerificationRecheckScheduler(this, longArrayOf(0L))
        val ticks = mutableListOf<String>()
        scheduler.schedule("iPhone") { ticks += "iPhone" }
        // 另一设备广播 BOND_NONE → 服务对该地址 reconcile 后 cancel(该地址)
        scheduler.cancel("11:22:33:44:55:66")
        // 取消前：iPhone 的重查仍挂着（未被无关取消波及）
        assertTrue(scheduler.isScheduledFor("iPhone"))
        // 推进协程：iPhone 的重查执行
        advanceUntilIdle()
        assertEquals(listOf("iPhone"), ticks)
    }

    @Test
    fun `cancel only affects matching target`() = runTest {
        val scheduler = VerificationRecheckScheduler(this, longArrayOf(0L))
        val ticks = mutableListOf<String>()
        scheduler.schedule("iPhone") { ticks += "iPhone" }
        scheduler.cancel("iPhone")
        advanceUntilIdle()
        assertEquals(emptyList<String>(), ticks)
        assertFalse(scheduler.isScheduledFor("iPhone"))
    }

    @Test
    fun `reschedule same target does not duplicate`() = runTest {
        val scheduler = VerificationRecheckScheduler(this, longArrayOf(0L))
        var count = 0
        scheduler.schedule("iPhone") { count++ }
        scheduler.schedule("iPhone") { count++ }
        advanceUntilIdle()
        assertEquals(1, count)
    }
}
