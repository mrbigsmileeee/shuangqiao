package com.shuangqiao.ancsdetector.privacy

import com.shuangqiao.ancsdetector.history.Clock
import com.shuangqiao.ancsdetector.history.SystemClockImpl

/**
 * 验证码隐私显示状态机（纯 Kotlin、时钟注入，便于单测）。
 *
 * - 隐私开（默认）：验证码默认打码；用户手动展开后 [revealDurationMillis] 毫秒自动回打码。
 * - 隐私关：直接显示明文，保持现有行为。
 *
 * 每个 key（最新卡片用 [LATEST_KEY]，历史行用 record.id）独立计时。
 * 时间依赖全部经 [Clock] 注入，测试中可自由拨动。
 */
class OtpVisibilityPolicy(
    private val clock: Clock = SystemClockImpl,
    private val revealDurationMillis: Long = DEFAULT_REVEAL_MILLIS,
) {
    private val revealUntilByKey = mutableMapOf<String, Long>()
    private val expandedKeys = mutableSetOf<String>()

    /** 用户手动展开：开始明文窗口。 */
    fun reveal(key: String, nowMillis: Long = clock.nowMillis()) {
        revealUntilByKey[key] = nowMillis + revealDurationMillis
    }

    /** 立即收起（新验证码到达、收起行或关闭隐私模式时调用）。 */
    fun hide(key: String) {
        revealUntilByKey.remove(key)
        expandedKeys.remove(key)
    }

    fun clear() {
        revealUntilByKey.clear()
        expandedKeys.clear()
    }

    /** 查询是否仍在明文窗口内；过期时顺手清理该状态。 */
    fun isRevealed(key: String, nowMillis: Long = clock.nowMillis()): Boolean {
        val until = revealUntilByKey[key] ?: return false
        return if (nowMillis < until) {
            true
        } else {
            revealUntilByKey.remove(key)
            false
        }
    }

    /** 渲染入口：返回该 key 当前应显示的文本（占位或明文）。 */
    fun displayText(
        otp: String?,
        privacyEnabled: Boolean,
        key: String = LATEST_KEY,
        nowMillis: Long = clock.nowMillis(),
    ): String? = when {
        otp.isNullOrEmpty() -> otp
        !privacyEnabled -> otp
        isRevealed(key, nowMillis) -> otp
        else -> MASKED_PLACEHOLDER
    }

    /**
     * 历史行渲染：expanded 为 true 的那一帧自动开启明文窗口，收起即清除。
     * 行保持展开但窗口到期后会自动回打码，不会因重复 bind 重新展开。
     */
    fun displayTextForRow(
        key: String,
        otp: String?,
        expanded: Boolean,
        privacyEnabled: Boolean,
        nowMillis: Long = clock.nowMillis(),
    ): String? {
        if (!expanded) {
            hide(key)
            return displayText(otp, privacyEnabled, key, nowMillis)
        }
        if (expandedKeys.add(key)) reveal(key, nowMillis)
        return displayText(otp, privacyEnabled, key, nowMillis)
    }

    /** 距下一个回打码时刻的毫秒数；无待刷新窗口返回 null。 */
    fun millisUntilNextMask(nowMillis: Long = clock.nowMillis()): Long? =
        revealUntilByKey.values
            .map { it - nowMillis }
            .filter { it > 0L }
            .minOrNull()

    companion object {
        const val DEFAULT_REVEAL_MILLIS = 5_000L
        const val MASKED_PLACEHOLDER = "••••••"
        const val LATEST_KEY = "latest"
    }
}