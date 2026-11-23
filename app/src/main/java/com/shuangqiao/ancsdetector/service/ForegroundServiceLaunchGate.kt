package com.shuangqiao.ancsdetector.service

/** Preflight only. It cannot prevent permission revocation after the check or OS service restarts. */
internal object ForegroundServiceLaunchGate {
    class MissingBluetoothPermission : SecurityException("Bluetooth connect permission is required")

    fun launch(permissionGranted: Boolean, onMissing: () -> Unit, start: () -> Unit): Result<Unit> = runCatching {
        if (!permissionGranted) {
            onMissing()
            throw MissingBluetoothPermission()
        }
        start()
    }
}
