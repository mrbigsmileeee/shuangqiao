package com.shuangqiao.ancsdetector

data class BondedDeviceItem(
    val name: String,
    val address: String,
) {
    val label: String
        get() = "$name\n$address"
}
