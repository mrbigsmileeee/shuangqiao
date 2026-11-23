package com.shuangqiao.ancsdetector.bluetooth

/**
 * 「一次配对表读数 + 当前是否欠着核对责任」→ 该怎么办。
 *
 * 抽成纯函数是为了能被**行为测试**覆盖（Codex 复审要求）：广播、蓝牙关开、
 * 进程重建、读表与定性交错，本质上都是「在不同时刻拿到不同读数和不同责任」的组合。
 * 服务只负责读表（IO）与执行动作，判定全部收敛到这里，避免这些规则散落在
 * Android 生命周期回调里而无法在 JVM 上验证。
 */
internal sealed interface PairingVerificationDecision {
    /** 目标确实在配对表里：核对通过，可以请求恢复一次（仍需仓库复核代次与意愿）。 */
    data object Resume : PairingVerificationDecision

    /** 读数可靠地表明目标不在配对表里：进入「配对状态需要核对」终态。 */
    data object EnterVerification : PairingVerificationDecision

    /**
     * 读数不可判定（读失败 / 空表但没听过 BOND_NONE）：**不下定性**，
     * 保留待核对线索并安排一次有界重查。
     */
    data object KeepWaiting : PairingVerificationDecision

    /** 本设备根本没有核对责任，什么都不做（绝不凭空发起连接或改状态）。 */
    data object NotResponsible : PairingVerificationDecision
}

internal object PairingVerificationPolicy {

    /**
     * @param hasResponsibility 当前是否欠一次核对（已处于核对终态，或磁盘/内存里有该地址的待核对线索）。
     * @param reading 配对表读数，口径与 [classifyBondTarget] 完全一致。
     * @param tableEmpty 读到的是**空表**（读成功但一条配对都没有）。空表在
     *   [classifyBondTarget] 里属于 UNREADABLE——这是刻意的：单设备场景下空表无法区分
     *   「真没了」与「暂时读不到」，只凭空表永远不得定性。
     * @param bondNoneObserved 是否亲耳听到系统对该地址广播过 BOND_NONE。
     *   只有它才能与空表组成两条独立证据，允许判为缺失。
     */
    fun decide(
        hasResponsibility: Boolean,
        reading: BondTargetLookup,
        tableEmpty: Boolean,
        bondNoneObserved: Boolean,
    ): PairingVerificationDecision {
        if (!hasResponsibility) {
            // 没有责任时，只有「仍在表里」是正常状态；其余一律不主动做事，
            // 免得把一次无关读数变成一条新的核对责任（P1-1 的反向风险）。
            return PairingVerificationDecision.NotResponsible
        }
        return when (reading) {
            BondTargetLookup.FOUND -> PairingVerificationDecision.Resume
            // MISSING 已排除空表（空表走 UNREADABLE），是本机读到「有别的配对、但没有它」，
            // 属于可靠证据。
            BondTargetLookup.MISSING -> PairingVerificationDecision.EnterVerification
            BondTargetLookup.UNREADABLE ->
                // 两条独立证据同时成立才允许判缺失：系统明文广播过该地址 BOND_NONE，
                // 且权限/蓝牙正常下读到空表。缺任何一条都只能继续等。
                if (tableEmpty && bondNoneObserved) {
                    PairingVerificationDecision.EnterVerification
                } else {
                    PairingVerificationDecision.KeepWaiting
                }
        }
    }
}
