package com.shuangqiao.ancsdetector.bluetooth

import org.junit.Assert.assertEquals
import org.junit.Test

class BluetoothPowerStateTest {
    @Test
    fun `maps Android adapter state values without depending on Android SDK`() {
        assertEquals(BluetoothPowerState.On, BluetoothPowerMapper.map(12))
        assertEquals(BluetoothPowerState.TurningOn, BluetoothPowerMapper.map(11))
        assertEquals(BluetoothPowerState.Off, BluetoothPowerMapper.map(10))
        assertEquals(BluetoothPowerState.TurningOff, BluetoothPowerMapper.map(13))
        assertEquals(BluetoothPowerState.Unknown, BluetoothPowerMapper.map(99))
        assertEquals(BluetoothPowerState.Unknown, BluetoothPowerMapper.map(-1))
    }
}
