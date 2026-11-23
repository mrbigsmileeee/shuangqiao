package com.shuangqiao.ancsdetector.selfcheck

import com.shuangqiao.ancsdetector.bluetooth.AncsConnectionState
import com.shuangqiao.ancsdetector.device.SavedDevice
import com.shuangqiao.ancsdetector.startup.BondedDeviceSnapshot

/** 自检输入：由 Android 层采集后传入，判定逻辑不在 Activity 内。 */
data class SelfCheckInputs(
    val isBluetoothEnabled: Boolean,
    val hasBluetoothConnectPermission: Boolean,
    val savedDevice: SavedDevice?,
    val bondedDevices: List<BondedDeviceSnapshot>,
    val connectionState: AncsConnectionState,
    val lastReadyTime: Long?,
    val lastAncsEventTime: Long?,
    val lastGattError: GattFailureKind?,
    val lastGattErrorTime: Long?,
)

/** 自检输出：单一结果，界面据其选择文案与主操作。 */
sealed interface SelfCheckResult {
    data object AllGood : SelfCheckResult
    data object AdviseEnableBluetooth : SelfCheckResult
    data object AdviseGrantPermission : SelfCheckResult
    data object AdviseSetup : SelfCheckResult
    data object AdviseRetry : SelfCheckResult
    data object AdviseRePair : SelfCheckResult
    data object AdviseCheckIphoneForeground : SelfCheckResult
}