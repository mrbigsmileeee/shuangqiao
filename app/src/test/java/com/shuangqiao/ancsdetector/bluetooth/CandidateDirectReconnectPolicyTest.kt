package com.shuangqiao.ancsdetector.bluetooth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B 实验候选策略 [CandidateDirectReconnectPolicy] 的纯逻辑单测（无 Android 依赖）：
 * 验证 15s 基础间隔、尝试计数、超过上限后的几何退避与封顶、达到封顶后**维持低频**而非永久停止。
 */
class CandidateDirectReconnectPolicyTest {

    @Test
    fun `基础间隔为15秒且从1开始计数`() {
        val p = CandidateDirectReconnectPolicy()
        val d1 = p.onProbeResult(false) as CandidateDirectReconnectPolicy.Decision.Schedule
        assertEquals(15_000L, d1.delayMillis)
        assertEquals(1, d1.attempt)
        val d2 = p.onProbeResult(false) as CandidateDirectReconnectPolicy.Decision.Schedule
        assertEquals(15_000L, d2.delayMillis)
        assertEquals(2, d2.attempt)
    }

    @Test
    fun `超过上限后按2倍几何退避并封顶5分钟`() {
        val p = CandidateDirectReconnectPolicy(maxProbesBeforeBackoff = 3, backoffCeilingMillis = 5 * 60_000L)
        repeat(3) {
            val d = p.onProbeResult(false) as CandidateDirectReconnectPolicy.Decision.Schedule
            assertEquals(15_000L, d.delayMillis)
        }
        // 退避第 1 步：15s << 1 = 30s
        val d4 = p.onProbeResult(false) as CandidateDirectReconnectPolicy.Decision.Schedule
        assertEquals(30_000L, d4.delayMillis)
        // 第 5 次：15s << 2 = 60s
        val d5 = p.onProbeResult(false) as CandidateDirectReconnectPolicy.Decision.Schedule
        assertEquals(60_000L, d5.delayMillis)
        // 第 6 次：15s << 3 = 120s
        val d6 = p.onProbeResult(false) as CandidateDirectReconnectPolicy.Decision.Schedule
        assertEquals(120_000L, d6.delayMillis)
        // 持续退避最终封顶 5min，且始终返回 Schedule（不再有 Stop）
        var last = d6
        repeat(20) { last = p.onProbeResult(false) as CandidateDirectReconnectPolicy.Decision.Schedule }
        assertEquals(5 * 60_000L, last.delayMillis)
    }

    @Test
    fun `退避封顶后维持低频恢复而非永久停止`() {
        val p = CandidateDirectReconnectPolicy(maxProbesBeforeBackoff = 3, backoffCeilingMillis = 5 * 60_000L)
        repeat(3) { p.onProbeResult(false) } // 基础阶段
        // 退避阶段：延迟几何增长直到封顶
        var d = p.onProbeResult(false) as CandidateDirectReconnectPolicy.Decision.Schedule
        assertEquals(30_000L, d.delayMillis)
        d = p.onProbeResult(false) as CandidateDirectReconnectPolicy.Decision.Schedule
        assertEquals(60_000L, d.delayMillis)
        d = p.onProbeResult(false) as CandidateDirectReconnectPolicy.Decision.Schedule
        assertEquals(120_000L, d.delayMillis)
        // 持续失败：延迟封顶 5min，并且**始终返回 Schedule（不返回 Stop）**，确保不会永久停止
        repeat(20) { d = p.onProbeResult(false) as CandidateDirectReconnectPolicy.Decision.Schedule }
        assertEquals(5 * 60_000L, d.delayMillis)
        // 再多跑也不会变成"停止"——数小时后回来仍有低频恢复入口
        repeat(50) { d = p.onProbeResult(false) as CandidateDirectReconnectPolicy.Decision.Schedule }
        assertEquals(5 * 60_000L, d.delayMillis)
        assertTrue(d is CandidateDirectReconnectPolicy.Decision.Schedule)
    }

    @Test
    fun `成功恢复后计数清零`() {
        val p = CandidateDirectReconnectPolicy()
        p.onProbeResult(false)
        p.onProbeResult(false)
        assertEquals(2, p.probeAttempts)
        val d = p.onProbeResult(true)
        assertEquals(0, p.probeAttempts)
        assertTrue(d is CandidateDirectReconnectPolicy.Decision.Schedule)
    }

    @Test
    fun `resetCount清零后从15秒重新计起`() {
        // 仓库在用户主动重试 / 切换设备 / 蓝牙关开 / 成功连接时调用 resetCount，
        // 让新一轮长断连重新从 1 计起（注意这不保证恢复延迟，只清零计数）。
        val p = CandidateDirectReconnectPolicy()
        p.onProbeResult(false)
        p.onProbeResult(false)
        assertEquals(2, p.probeAttempts)
        p.resetCount()
        assertEquals(0, p.probeAttempts)
        val d = p.onProbeResult(false) as CandidateDirectReconnectPolicy.Decision.Schedule
        assertEquals(1, d.attempt)
        assertEquals(15_000L, d.delayMillis)
    }
}
