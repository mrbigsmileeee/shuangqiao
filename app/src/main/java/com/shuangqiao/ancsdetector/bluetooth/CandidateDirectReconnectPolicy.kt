package com.shuangqiao.ancsdetector.bluetooth

/**
 * B 实验候选（Codex 2026-11-12 裁决，实验性质、非交付）：
 * 长断连恢复改用「固定间隔直连」，默认 15 秒作为**实验起点（非最终承诺）**，
 * 单 GATT，带尝试计数与明确退避上限；达到退避上限后**维持封顶低频**而非永久停止，
 * 避免「用户在停止后才带设备回来 → 又必须手动恢复」与最高优先级目标冲突。
 *
 * 纯逻辑、无 Android 依赖，便于在 JVM 单测中直接验证调度决策；
 * 由 [ConnectionRepository] 在 `candidateRecovery = true` 时驱动，默认路径（false）不受影响。
 *
 * 重要边界（Codex 明示，本类只证明**调度逻辑**，不证明真机行为）：
 *  - 15 秒只是给 30 秒验收窗口留出握手余量的实验起点，并未证明 iPhone / 魅族 / 电池都接受此频率。
 *  - 功耗、Flyme 后台行为、iPhone 是否可连接仍需真机测量；30 秒恢复目标也不能仅靠 15 秒间隔保证。
 *  - 测试假设握手固定约 2 秒，不是 iPhone 真机保证；握手更长时恢复延迟会相应增大。
 *  - 长时失败只降频控电（低频封顶），不放弃恢复；低频阶段恢复延迟上限=封顶值，30 秒目标在该阶段可能无法保证。
 *  - 「维持低频」只说明本策略**仍会按封顶间隔排定下一次探测**（不返回停止），并不等于
 *    "设备回来后一定在 ≤ 封顶延迟内恢复"：握手/调度/蓝牙权限/设备可连接性都会额外消耗时间或失败，
 *    故封顶间隔只是实验条件下的上界近似，不是向用户承诺的恢复时限。
 */
class CandidateDirectReconnectPolicy(
    private val probeIntervalMillis: Long = 15_000L,
    private val maxProbesBeforeBackoff: Int = 20,
    private val backoffCeilingMillis: Long = 5 * 60_000L,
) {
    /**
     * 进入长断连恢复后的探测尝试次数（直连尝试）。成功恢复后清零。
     * 注意：这是实验候选的内部计数，不代表真实已发出的系统等待次数。
     */
    var probeAttempts: Int = 0
        private set

    sealed interface Decision {
        /**
         * 按给定延迟安排下一次探测；[attempt] 为累计尝试序号（成功重置后为 0）。
         * 达到退避上限后延迟封顶 [backoffCeilingMillis] 并**维持该低频**，不会返回停止——
         * 仅说明本策略仍会按封顶间隔排定下一次探测，不等于"设备回来后一定在 ≤ 封顶延迟内恢复"；
         * 握手/调度/蓝牙权限/设备可连接性都可能额外消耗时间或失败，封顶间隔只是实验条件下的上界近似。
         */
        data class Schedule(val delayMillis: Long, val attempt: Int) : Decision
    }

    /**
     * 重置尝试计数：用户主动重试 / 切换设备 / 蓝牙关开 / 成功连接等"重新开始"语义时由
     * [ConnectionRepository.resetFailureCycle] 调用。注意这**不保证**恢复延迟——只是把计数归零，
     * 让新一轮长断连重新从 1 计起；真正的恢复延迟仍受探测间隔、握手、设备可连接性约束。
     */
    fun resetCount() {
        probeAttempts = 0
    }

    /**
     * 上报一次探测结果，返回下一次如何安排。
     * - 成功：清零计数，按基础间隔继续（实际仓库会停留在 Ready，不再探测）。
     * - 失败：计数 +1；
     *   - 未达 [maxProbesBeforeBackoff]：按基础间隔继续；
     *   - 超过后：按 2 倍几何退避，封顶 [backoffCeilingMillis]；
     *   - 封顶后**维持该低频恢复路径**，不返回停止——仅表示本策略仍会按封顶间隔排定下一次探测，
     *     不等于"设备回来后一定在 ≤ 封顶延迟内恢复"：握手/调度/蓝牙权限/设备可连接性都可能额外消耗时间或失败，
     *     封顶间隔只是实验条件下的上界近似，不是向用户承诺的恢复时限。
     *
     * 返回的是「下一次探测的延迟」，不是「是否停止」。长时失败只降频控电，不放弃恢复。
     * 30 秒恢复目标在退避/低频阶段可能无法保证（延迟上限=封顶值），需如实说明。
     */
    fun onProbeResult(success: Boolean): Decision {
        if (success) {
            probeAttempts = 0
            return Decision.Schedule(probeIntervalMillis, 0)
        }
        probeAttempts += 1
        if (probeAttempts <= maxProbesBeforeBackoff) {
            return Decision.Schedule(probeIntervalMillis, probeAttempts)
        }
        // 进入退避：2 倍几何增长，封顶 backoffCeilingMillis，之后维持封顶低频（不返回 Stop）。
        // steps 限制在 31 以内，避免超大位移导致的位运算歧义；封顶由 coerceAtMost 保证。
        val steps = (probeAttempts - maxProbesBeforeBackoff).toLong().coerceAtMost(31)
        val backed = (probeIntervalMillis shl steps.toInt()).coerceAtMost(backoffCeilingMillis)
        return Decision.Schedule(backed, probeAttempts)
    }
}
