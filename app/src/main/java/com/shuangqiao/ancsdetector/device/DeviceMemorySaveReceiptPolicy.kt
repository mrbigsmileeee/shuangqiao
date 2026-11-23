package com.shuangqiao.ancsdetector.device

/**
 * 异步设备记忆保存的回执决策（纯函数，004249）。
 *
 * 背景：为消除「持 repository 锁同步 commit」，保存改为在锁外异步写盘。异步带来两类竞态：
 *  1. 用户连续选择 A→B：A 的回执晚到，不能覆盖 B 已提交的状态；
 *  2. 保存期间用户暂停/切换：generation 已前进，旧回执不能推进连接。
 *
 * 决策规则：只有「回执成功」且「回执 generation 仍是当前 generation」时，才允许提交 UI 状态
 * 与发起连接；其余情况一律丢弃回执（不伪称成功、不误连新目标）。
 *
 * [generation] 由调用方在每次「用户明确选择/意愿变更」时单调递增（用 repository 的
 * wishVersion 或专用计数器），回执携带发起时的 generation。
 */
object DeviceMemorySaveReceiptPolicy {
    enum class Decision { COMMIT, DISCARD_STALE, DISCARD_FAILED }

    fun decide(saveSucceeded: Boolean, receiptGeneration: Long, currentGeneration: Long): Decision =
        when {
            !saveSucceeded -> Decision.DISCARD_FAILED
            receiptGeneration != currentGeneration -> Decision.DISCARD_STALE
            else -> Decision.COMMIT
        }
}
