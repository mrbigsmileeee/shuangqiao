package com.shuangqiao.ancsdetector.ui

import android.Manifest
import org.junit.Assert.assertEquals
import org.junit.Test

class BluetoothPermissionPolicyTest {
    @Test
    fun `Android 12 and later require only connect permission for bonded devices`() {
        assertEquals(
            listOf(Manifest.permission.BLUETOOTH_CONNECT),
            BluetoothPermissionPolicy.runtimePermissions(apiLevel = 31),
        )
        assertEquals(
            listOf(Manifest.permission.BLUETOOTH_CONNECT),
            BluetoothPermissionPolicy.runtimePermissions(apiLevel = 36),
        )
    }

    @Test
    fun `Android 11 and earlier need no runtime permission for bonded devices`() {
        assertEquals(emptyList<String>(), BluetoothPermissionPolicy.runtimePermissions(apiLevel = 30))
        assertEquals(emptyList<String>(), BluetoothPermissionPolicy.runtimePermissions(apiLevel = 26))
    }
}
