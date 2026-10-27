package com.shuangqiao.ancsdetector.bluetooth

enum class BluetoothPowerState {
    On,
    TurningOn,
    Off,
    TurningOff,
    Unknown,
}

object BluetoothPowerMapper {
    // Mirrors BluetoothAdapter STATE_* values while keeping this model free of Android SDK types.
    private const val STATE_OFF = 10
    private const val STATE_TURNING_ON = 11
    private const val STATE_ON = 12
    private const val STATE_TURNING_OFF = 13

    fun map(adapterState: Int): BluetoothPowerState = when (adapterState) {
        STATE_ON -> BluetoothPowerState.On
        STATE_TURNING_ON -> BluetoothPowerState.TurningOn
        STATE_OFF -> BluetoothPowerState.Off
        STATE_TURNING_OFF -> BluetoothPowerState.TurningOff
        else -> BluetoothPowerState.Unknown
    }
}
