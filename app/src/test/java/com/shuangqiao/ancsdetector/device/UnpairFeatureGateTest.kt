package com.shuangqiao.ancsdetector.device

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 真实系统解绑闸门的**绊线测试**（开放态）。
 *
 * 系统配对不是每个 App 各有一份：删掉之后同一台 iPhone 在别的版本、甚至系统
 * 蓝牙里都不再配对，所以这个闸门无论开或关都必须被显式钉住。
 *
 * 用户（设备主人）已于 2026-11-15 在充分知情（删除系统配对不可逆、会删掉当前
 * 已连上的 iPhone）后明确授权开放「在应用内删除系统蓝牙配对」，闸门据此置为
 * true。本测试现在断言"已开放"：谁把 [UnpairFeatureGate.REAL_UNPAIR_ENABLED]
 * 改回 false（撤销用户对已授权功能的开放），必须先让这里变红，从而在版本记录里
 * 留下"收回了已授权删配对功能"的痕迹，而不是让它混在一堆改动里悄悄发生。
 *
 * 注意：运行时返回 true 只说明闸门在这一层已打开，不代表真机 Framework 的
 * `BluetoothDevice#removeBond` 反射行为已被验证；真机相关边界见取证报告。
 */
class UnpairFeatureGateTest {

    @Test
    fun realSystemUnpairIsOpened() {
        assertTrue("用户已授权开放真实系统解绑", UnpairFeatureGate.REAL_UNPAIR_ENABLED)
    }

    @Test
    fun bothEntryAndExecutionAreOpenedTogether() {
        assertTrue("界面入口必须开放", UnpairFeatureGate.entryVisible())
        assertTrue("业务/执行层必须开放", UnpairFeatureGate.executionAllowed())
    }
}
