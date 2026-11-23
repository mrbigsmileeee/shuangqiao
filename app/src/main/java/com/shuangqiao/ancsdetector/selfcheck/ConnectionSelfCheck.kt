package com.shuangqiao.ancsdetector.selfcheck

import com.shuangqiao.ancsdetector.bluetooth.AncsConnectionState
import com.shuangqiao.ancsdetector.device.SavedDevice
import com.shuangqiao.ancsdetector.startup.BondedDeviceSnapshot

/**
 * 纯 Kotlin 自检决策器：综合七类信号分层诊断，命中即返回。
 * 只有「系统配对记录确实缺失」或「明确绑定/认证失效证据」才建议重新配对。
 */
object ConnectionSelfCheck {

    /** ANCS 静默阈值：只用于显示信息性建议，绝不触发重配对。 */
    const val ANCS_QUIET_THRESHOLD_MILLIS = 30 * 60_000L

    /** Ready 后短时间内由对端掐断视为绑定失效特征（项目历史"坏绑定"签名约 3 分钟）。 */
    const val PEER_USER_WINDOW_MILLIS = 3 * 60_000L

    /** lastReadyTime 距今多远仍视为"较新"。 */
    const val READY_FRESH_WINDOW_MILLIS = 30 * 60_000L

    fun resolve(inputs: SelfCheckInputs, nowMillis: Long): SelfCheckResult {
        // 1. 蓝牙开关优先门控
        if (!inputs.isBluetoothEnabled) return SelfCheckResult.AdviseEnableBluetooth
        // 2. 附近设备权限
        if (!inputs.hasBluetoothConnectPermission) return SelfCheckResult.AdviseGrantPermission
        // 3. 无保存设备：属设置问题，交回向导
        val saved = inputs.savedDevice ?: return SelfCheckResult.AdviseSetup
        // 4. 系统配对记录确实缺失
        if (saved.address !in inputs.bondedDevices.map(BondedDeviceSnapshot::address)) {
            return SelfCheckResult.AdviseRePair
        }

        val terminalFailure = inputs.connectionState is AncsConnectionState.Failed ||
            inputs.connectionState == AncsConnectionState.ReconnectPaused
        // Remote termination alone does not establish that the pairing is broken.
        if (inputs.connectionState == AncsConnectionState.PairingFailed) return SelfCheckResult.AdviseRePair
        if (terminalFailure) return SelfCheckResult.AdviseRetry

        if (inputs.connectionState == AncsConnectionState.Ready ||
            inputs.connectionState == AncsConnectionState.DiscoveringServices ||
            inputs.connectionState == AncsConnectionState.Subscribing
        ) {
            val lastAncs = inputs.lastAncsEventTime ?: return SelfCheckResult.AllGood
            if (nowMillis - lastAncs > ANCS_QUIET_THRESHOLD_MILLIS) {
                val readyRecent = inputs.lastReadyTime != null &&
                    nowMillis - inputs.lastReadyTime!! <= READY_FRESH_WINDOW_MILLIS
                // 7. 已连接但 ANCS 长时间静默：信息性提示；从无 Ready 证据则回落到重试分支
                return if (readyRecent) {
                    SelfCheckResult.AdviseCheckIphoneForeground
                } else {
                    SelfCheckResult.AdviseRetry
                }
            }
        }
        // 8. 其余 → 一切正常
        return SelfCheckResult.AllGood
    }

}
