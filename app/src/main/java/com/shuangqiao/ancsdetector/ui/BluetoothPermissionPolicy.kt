package com.shuangqiao.ancsdetector.ui

import android.Manifest
import android.os.Build

object BluetoothPermissionPolicy {
    fun runtimePermissions(apiLevel: Int = Build.VERSION.SDK_INT): List<String> =
        if (apiLevel >= Build.VERSION_CODES.S) {
            listOf(Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            emptyList()
        }
}
