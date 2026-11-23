package com.shuangqiao.ancsdetector.device

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「补齐 LE 绑定」触发策略的 JVM 级回归测试。
 *
 * ANCS 只走 LE GATT。若配对只建了经典(BR/EDR)密钥、缺 LE 长密钥，
 * iOS 不会把设备识别成通知消费者，也不会弹「共享系统通知」。
 * App 必须在「任一侧配对成功」和「发起连接前」都可靠地请求一次 LE 绑定。
 *
 * 本测试是纯 JVM 决策验证：真实 BluetoothDevice#createBond(int) 反射、
 * 真实 iOS 弹窗、真实 GATT 时序**不在**这里验证（属真机/instrumentation 范畴）。
 */
class LeBondEnsurePolicyTest {

    private val target = "90:F9:00:00:00:01"
    private val other = "11:22:33:44:55:66"

    private fun input(
        address: String = target,
        remembered: String? = target,
        active: String? = null,
        permission: Boolean = true,
        enabled: Boolean = true,
        inList: Boolean = true,
        bonded: Boolean = true,
    ) = LeBondEnsurePolicy.Input(address, remembered, active, permission, enabled, inList, bonded)

    // ---------- 1. 任一侧触发 ----------

    @Test
    fun bondBondedEventForTargetRequestsLeBond() {
        val d = LeBondEnsurePolicy().onBondBonded(target, target, null, true, true, true, true)
        assertTrue("配对成功后必须请求 LE 绑定", d.shouldRequest)
    }

    @Test
    fun beforeConnectHookForTargetAlsoRequestsLeBond() {
        val d = LeBondEnsurePolicy().onBeforeConnect(target, target, null, true, true, true, true)
        assertTrue("连接发起前也必须请求 LE 绑定", d.shouldRequest)
    }

    @Test
    fun nonTargetDeviceNeverRequestsLeBond() {
        val p = LeBondEnsurePolicy()
        assertFalse(p.onBondBonded(other, target, null, true, true, true, true).shouldRequest)
    }

    @Test
    fun activeAddressAlsoQualifiesAsTarget() {
        val p = LeBondEnsurePolicy()
        assertTrue("无记忆地址但为当前活动设备也应触发",
            p.onBondBonded(target, null, target, true, true, true, true).shouldRequest)
    }

    // ---------- 2. 前置条件不满足不消耗机会（核心回归） ----------

    @Test
    fun unavailablePrerequisiteDoesNotConsumeTheOneShot() {
        val p = LeBondEnsurePolicy()
        // 第一次：设备还没进绑定表（广播早于系统表更新）——不请求，也不能记账
        assertFalse("前置条件不满足不应请求",
            p.onBondBonded(target, target, null, true, true, inBondedList = false, bondStateBonded = false).shouldRequest)

        // 第二次：同一地址条件齐备——必须仍能请求（旧实现在这里被集合永久挡死）
        assertTrue("前置条件恢复后必须仍可请求 LE 绑定",
            p.onBondBonded(target, target, null, true, true, true, true).shouldRequest)
    }

    @Test
    fun missingPermissionOrDisabledBluetoothDoesNotRequest() {
        val p = LeBondEnsurePolicy()
        assertFalse(p.onBondBonded(target, target, null, false, true, true, true).shouldRequest)
        assertFalse(p.onBondBonded(target, target, null, true, false, true, true).shouldRequest)
        // 这些失败都不记账，权限恢复后仍可触发
        assertTrue(p.onBondBonded(target, target, null, true, true, true, true).shouldRequest)
    }

    // ---------- 3. 一次性与有界重试 ----------

    @Test
    fun acceptedRequestIsOneShotUntilBondNone() {
        val p = LeBondEnsurePolicy()
        val args = input()
        assertTrue(p.evaluate(args, LeBondEnsurePolicy.Trigger.BOND_BONDED).shouldRequest)

        p.onRequestResult(target, accepted = true)
        assertFalse("成功发出请求后不得重复弹窗",
            p.evaluate(args, LeBondEnsurePolicy.Trigger.BOND_BONDED).shouldRequest)

        p.onBondNone(target)
        assertTrue("BOND_NONE 后重新配对必须能再次请求",
            p.evaluate(args, LeBondEnsurePolicy.Trigger.BOND_BONDED).shouldRequest)
    }

    @Test
    fun rejectedRequestsAreBounded() {
        val p = LeBondEnsurePolicy(maxAttemptsPerAddress = 2)
        val args = input()
        assertTrue(p.evaluate(args, LeBondEnsurePolicy.Trigger.BOND_BONDED).shouldRequest)
        p.onRequestResult(target, accepted = false)

        assertTrue("底层未受理时允许有界重试",
            p.evaluate(args, LeBondEnsurePolicy.Trigger.BEFORE_CONNECT).shouldRequest)
        p.onRequestResult(target, accepted = false)

        assertFalse("达到上限后必须停止，不能无限弹窗",
            p.evaluate(args, LeBondEnsurePolicy.Trigger.BEFORE_CONNECT).shouldRequest)
    }

    @Test
    fun cancelPendingClearsTheAttempt() {
        val p = LeBondEnsurePolicy()
        val args = input()
        p.evaluate(args, LeBondEnsurePolicy.Trigger.BOND_BONDED)
        p.onRequestResult(target, accepted = true)
        p.cancelPending(target)
        assertTrue("取消后同一地址应可重新请求",
            p.onBeforeConnect(target, target, null, true, true, true, true).shouldRequest)
    }
}
