package com.shuangqiao.ancsdetector.bluetooth

/** A readable system bond list did not contain the selected address. */
internal class PairedDeviceUnavailableException : IllegalStateException("Selected device is no longer bonded")

internal enum class BondTargetLookup { FOUND, MISSING, UNREADABLE }

/**
 * 只有「列表非空且确实不含目标」才能升级为 MISSING。
 * 空列表 / 读不到一律 UNREADABLE —— 不能据此要求用户重新配对。
 */
internal fun classifyBondTarget(addresses: List<String>, target: String): BondTargetLookup = when {
    addresses.isEmpty() -> BondTargetLookup.UNREADABLE
    addresses.any { it.equals(target, ignoreCase = true) } -> BondTargetLookup.FOUND
    else -> BondTargetLookup.MISSING
}
