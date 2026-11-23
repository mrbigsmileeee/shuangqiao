package com.shuangqiao.ancsdetector

data class BondedDeviceItem(
    val name: String,
    val address: String,
) {
    val label: String
        get() = "$name\n$address"

    /** 设备列表与图标选择共用同一判据，避免五处重复的字面量过滤。 */
    val isIphoneNamed: Boolean
        get() = name.contains("iphone", ignoreCase = true)
}
