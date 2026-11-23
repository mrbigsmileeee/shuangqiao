package com.shuangqiao.ancsdetector.device

/**
 * 「配对记录可能已经丢了，但还没拿到可靠结论」的待核对线索。
 *
 * 为什么需要它（Codex 复审 P1-1/P1-2）：
 * - 系统广播了目标地址的 BOND_NONE，但当时配对表读不到 / 读到空表 / 还包含目标——
 *   这是「暂不可确认」，**不是**「什么都没发生」。若此刻直接返回，就再没有任何入口
 *   会补一次核对，"发现异常 → 提示 → 修复后恢复" 的闭环断在第一步。
 * - 状态本身只活在内存里，蓝牙关开、进程重建都会把它冲掉。线索落盘，
 *   才谈得上「已知需要核对」这件事跨重启延续。
 *
 * 线索不是结论：它只表达「欠一次可靠核对」，绝不表达「配对已被删除」。
 * 因此界面状态仍只由可靠读数（见 [com.shuangqiao.ancsdetector.bluetooth.PairingVerificationPolicy]）
 * 决定，线索本身不会把 App 切成「需要核对」。
 */
data class PairingVerificationClue(
    val address: String,
    /**
     * 发现线索时的连接意愿代次。
     *
     * **不落盘**：代次是进程内单调量，写盘再读回来只会得到一个过期数字。恢复时由
     * [com.shuangqiao.ancsdetector.bluetooth.ConnectionRepository] 用当前代次重新锚定，
     * 与 [PendingBondRemoval.wishVersion] 的处理口径一致。
     */
    val wishVersion: Long = 0L,
    /** 首次观测到「可能丢失」的时刻。用于判断线索已经悬了多久（诊断与有界重查）。 */
    val firstObservedMillis: Long = 0L,
    /** 最近一次有界重查的时刻；0 表示还没重查过。 */
    val lastCheckedMillis: Long = 0L,
    /** 已执行的有界重查次数。只用于「别无限高频轮询」的自我约束与日志。 */
    val checks: Int = 0,
    /**
     * 是否亲耳听到系统对**这个地址**广播过 BOND_NONE。
     *
     * 这是唯一能让「读到空表」升级为可靠结论的额外证据：单设备场景下，
     * 「设备真的没了」与「表暂时读不到」在空表上无法区分，只凭空表永远不得定性。
     * 但「系统明确对该地址广播 NONE」+「权限与蓝牙正常下读到空表」是两条独立证据，
     * 合起来才允许判为缺失。
     */
    val bondNoneObserved: Boolean = false,
)

/**
 * [PairingVerificationClue] 的持久化。
 *
 * 与 [PendingBondRemovalStore] 分开：解绑记录回答「系统删配对之后该恢复还是该清理」，
 * 线索回答「配对是不是还在」。两者生命周期与消费条件不同，混成一个类型会让
 * “核对配对” 被误当成 “解绑未定” 处理，反之亦然。
 */
interface PairingVerificationClueStore {
    fun read(): List<PairingVerificationClue>

    /**
     * @return 是否确实写成功。写失败时调用方必须按「责任没能落盘」如实处理，
     * 不能假设重启后还在。
     */
    fun write(records: List<PairingVerificationClue>): Boolean
}
