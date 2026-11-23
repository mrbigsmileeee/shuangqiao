package com.shuangqiao.ancsdetector.bluetooth

import android.bluetooth.BluetoothDevice

/**
 * 解除系统蓝牙配对。
 *
 * Android SDK 未把 BluetoothDevice#removeBond 暴露为公开 API，只能反射调用隐藏的
 * 系统接口。个别厂商 ROM 会拦截反射或直接拒绝，因此：
 * 1. 返回值只代表「调用是否被接受」，不代表配对已经消失；
 * 2. 调用方必须再读取 [BluetoothDevice.getBondState]，确认真的回到 BOND_NONE；
 * 3. 失败时由界面兜底提示并引导用户去系统蓝牙设置。
 */
internal object BondRemover {

    fun removeBond(device: BluetoothDevice): Boolean = runCatching {
        val method = BluetoothDevice::class.java.getMethod("removeBond")
        method.isAccessible = true
        method.invoke(device) as? Boolean ?: false
    }.getOrDefault(false)
}
