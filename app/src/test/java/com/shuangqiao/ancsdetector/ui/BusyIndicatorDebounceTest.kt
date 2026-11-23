package com.shuangqiao.ancsdetector.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 连接中转圈动画的防抖决策（纯 JVM 逻辑）。
 *
 * 现场问题：连接失败重试时，状态机在同步调用链里先发 Failed(busy=false)、
 * 紧接着发 WaitingToRetry(busy=true)。渲染层据此 cancel 动画再重建，
 * 转圈从 0 度重新开始，视觉上就是「一卡一卡」。
 *
 * 修复：对「停止」做一帧防抖——短时间内又收到 busy=true 时，撤销停止、动画继续。
 * 本测试只验证决策逻辑；真实 Choreographer 帧时序属 UI 运行时，不在此覆盖。
 */
class BusyIndicatorDebounceTest {

    private fun input(now: Long, busy: Boolean, animatorRunning: Boolean) =
        BusyIndicatorDebounce.Input(nowMillis = now, busy = busy, animatorRunning = animatorRunning)

    @Test
    fun `stable busy keeps the animator running without restart`() {
        val p = BusyIndicatorDebounce()
        val d = p.decide(input(now = 1000, busy = true, animatorRunning = true))
        assertFalse("动画已在跑且仍忙时不应重建", d.shouldRestart)
        assertFalse("不应停止", d.shouldStop)
    }

    @Test
    fun `busy true with no animator starts it`() {
        val p = BusyIndicatorDebounce()
        val d = p.decide(input(now = 1000, busy = true, animatorRunning = false))
        assertTrue("忙但没动画时应启动", d.shouldStart)
    }

    @Test
    fun `single idle stops the animator`() {
        val p = BusyIndicatorDebounce()
        val d = p.decide(input(now = 1000, busy = false, animatorRunning = true))
        assertTrue("空闲时应停止动画", d.shouldStop)
    }

    @Test
    fun `transient idle followed quickly by busy cancels the stop`() {
        val p = BusyIndicatorDebounce()
        // Failed(busy=false) 到达
        val first = p.decide(input(now = 1000, busy = false, animatorRunning = true))
        assertTrue(first.shouldStop)
        // 同一同步链里紧接着 WaitingToRetry(busy=true)
        val second = p.decide(input(now = 1005, busy = true, animatorRunning = true))
        assertFalse("短暂空闲后立刻又忙，不应重建动画（避免卡顿）", second.shouldRestart)
        assertFalse("也不应停止", second.shouldStop)
    }

    @Test
    fun `idle lasting beyond the grace window really stops`() {
        val p = BusyIndicatorDebounce()
        p.decide(input(now = 1000, busy = false, animatorRunning = true))
        val late = p.decide(input(now = 1000 + BusyIndicatorDebounce.STOP_GRACE_MILLIS + 1, busy = true, animatorRunning = true))
        assertTrue("空闲超过防抖窗口后再忙，说明确实停过，应重建", late.shouldRestart)
    }

    @Test
    fun `idle then busy while nothing running just starts`() {
        val p = BusyIndicatorDebounce()
        p.decide(input(now = 1000, busy = false, animatorRunning = false))
        val d = p.decide(input(now = 1002, busy = true, animatorRunning = false))
        assertTrue("本来没动画，重新忙时应启动而非重建", d.shouldStart)
        assertFalse(d.shouldRestart)
    }
}
