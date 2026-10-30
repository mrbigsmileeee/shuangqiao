package com.shuangqiao.ancsdetector.onboarding

enum class BluetoothPermissionDisposition {
    Granted,
    CanRequest,
    MustOpenSettings,
}

data class BluetoothPermissionFacts(
    val permissionApplicable: Boolean,
    val granted: Boolean,
    val requestedBefore: Boolean,
    val canShowRationale: Boolean,
)

object BluetoothPermissionDispositionResolver {
    fun resolve(facts: BluetoothPermissionFacts): BluetoothPermissionDisposition = when {
        !facts.permissionApplicable || facts.granted -> BluetoothPermissionDisposition.Granted
        !facts.requestedBefore || facts.canShowRationale -> BluetoothPermissionDisposition.CanRequest
        else -> BluetoothPermissionDisposition.MustOpenSettings
    }
}
