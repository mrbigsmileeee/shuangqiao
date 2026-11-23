package com.shuangqiao.ancsdetector.bluetooth

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 判定表：一次配对表读数该怎么读。
 *
 * 关键不变量（Codex 复审 P1-1）：
 * - 没有核对责任时，任何读数都不得凭空造出责任（否则一次无关读数就能把 App 推进核对态）。
 * - 空表**单独**永远不算缺失；只有「系统明文广播过该地址 BOND_NONE」+「空表」两条独立证据
 *   同时成立才允许判缺失（单设备场景下空表无法区分「真没了」与「暂时读不到」）。
 */
class PairingVerificationPolicyTest {

    @Test
    fun `no responsibility never invents one`() {
        assertEquals(
            PairingVerificationDecision.NotResponsible,
            PairingVerificationPolicy.decide(false, BondTargetLookup.FOUND, false, false),
        )
        assertEquals(
            PairingVerificationDecision.NotResponsible,
            PairingVerificationPolicy.decide(false, BondTargetLookup.MISSING, false, true),
        )
        assertEquals(
            PairingVerificationDecision.NotResponsible,
            PairingVerificationPolicy.decide(false, BondTargetLookup.UNREADABLE, true, true),
        )
    }

    @Test
    fun `responsibility plus target still bonded resumes`() {
        assertEquals(
            PairingVerificationDecision.Resume,
            PairingVerificationPolicy.decide(true, BondTargetLookup.FOUND, false, false),
        )
    }

    @Test
    fun `responsibility plus reliable missing enters verification`() {
        assertEquals(
            PairingVerificationDecision.EnterVerification,
            PairingVerificationPolicy.decide(true, BondTargetLookup.MISSING, false, false),
        )
        // 有别的配对但没它：同样属于可靠缺失，不需要 BOND_NONE 佐证。
        assertEquals(
            PairingVerificationDecision.EnterVerification,
            PairingVerificationPolicy.decide(true, BondTargetLookup.MISSING, false, true),
        )
    }

    @Test
    fun `empty table alone is never a conclusion`() {
        assertEquals(
            PairingVerificationDecision.KeepWaiting,
            PairingVerificationPolicy.decide(true, BondTargetLookup.UNREADABLE, true, false),
        )
    }

    @Test
    fun `empty table plus bond none broadcast is a conclusion`() {
        assertEquals(
            PairingVerificationDecision.EnterVerification,
            PairingVerificationPolicy.decide(true, BondTargetLookup.UNREADABLE, true, true),
        )
    }

    @Test
    fun `read failure stays inconclusive even with bond none broadcast`() {
        // 读异常（不是空表）时，BOND_NONE 也不能替代一次成功读数。
        assertEquals(
            PairingVerificationDecision.KeepWaiting,
            PairingVerificationPolicy.decide(true, BondTargetLookup.UNREADABLE, false, true),
        )
    }
}
