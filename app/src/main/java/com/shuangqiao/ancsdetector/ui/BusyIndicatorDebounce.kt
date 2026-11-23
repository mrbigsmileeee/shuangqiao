package com.shuangqiao.ancsdetector.ui

/**
 * 连接中转圈动画的防抖决策（纯 JVM 逻辑，不碰 Android View/Animator）。
 *
 * 背景：连接失败重试时，状态机在同步调用链里先发 Failed(busy=false)、紧接着发
 * WaitingToRetry(busy=true)。渲染层若据此立即 cancel 动画再重建，转圈会从 0 度
 * 重新开始，视觉上表现为「一卡一卡」。
 *
 * 策略：对「停止」加一个有界宽限期。收到 idle 时不立刻停，而是记录时间；
 * 若宽限期内又收到 busy，则视为同一重试周期的瞬态抖动，动画保持不变（不重启）。
 * 只有 idle 持续超过宽限期，才真正允许停止后重建。
 *
 * 本类只产出决策，不持有 Animator；真实帧时序由 View 层执行。
 */
class BusyIndicatorDebounce {
    data class Input(
        val nowMillis: Long,
        val busy: Boolean,
        val animatorRunning: Boolean,
    )

    data class Decision(
        val shouldStart: Boolean = false,
        val shouldStop: Boolean = false,
        val shouldRestart: Boolean = false,
    )

    /** 空闲宽限期：Failed→WaitingToRetry 是同步链里的相邻事件，通常在同一毫秒内。 */
    private var idleSinceMillis: Long? = null

    fun decide(input: Input): Decision {
        if (input.busy) {
            val idleSince = idleSinceMillis
            if (idleSince == null) {
                // 一直在忙：没动画就启动，有动画就保持。
                return if (input.animatorRunning) Decision() else Decision(shouldStart = true)
            }
            // 之前收到过 idle：判断是否只是瞬态抖动。
            idleSinceMillis = null
            val idleLasted = input.nowMillis - idleSince
            return if (idleLasted <= STOP_GRACE_MILLIS && input.animatorRunning) {
                // 短暂空闲且动画仍在跑：保持原动画，不重建（消除卡顿）。
                Decision()
            } else {
                // 空闲够久或动画已停：需要重新建一个。
                if (input.animatorRunning) Decision(shouldRestart = true) else Decision(shouldStart = true)
            }
        }

        // 收到 idle：记录起点，由 View 层决定延迟停止。
        if (idleSinceMillis == null) idleSinceMillis = input.nowMillis
        return if (input.animatorRunning) Decision(shouldStop = true) else Decision()
    }

    /** 真正停止后调用，清掉宽限状态，避免影响下一轮。 */
    fun onStopped() {
        idleSinceMillis = null
    }

    companion object {
        /** 1 帧约 16ms，留 2 帧余量覆盖同步链与一次渲染帧。 */
        const val STOP_GRACE_MILLIS = 32L
    }
}
