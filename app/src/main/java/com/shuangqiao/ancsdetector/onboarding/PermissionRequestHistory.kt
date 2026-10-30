package com.shuangqiao.ancsdetector.onboarding

import com.shuangqiao.ancsdetector.device.StringPreferences

interface PermissionRequestHistory {
    fun wasBluetoothPermissionRequested(): Boolean
    fun markBluetoothPermissionRequested()
    fun wasNotificationPermissionRequested(): Boolean
    fun markNotificationPermissionRequested()
}

class PreferencesPermissionRequestHistory(
    private val preferences: StringPreferences,
) : PermissionRequestHistory {
    override fun wasBluetoothPermissionRequested(): Boolean = preferences.getString(BLUETOOTH_KEY) == TRUE
    override fun markBluetoothPermissionRequested() = preferences.putString(BLUETOOTH_KEY, TRUE)
    override fun wasNotificationPermissionRequested(): Boolean = preferences.getString(NOTIFICATION_KEY) == TRUE
    override fun markNotificationPermissionRequested() = preferences.putString(NOTIFICATION_KEY, TRUE)

    private companion object {
        const val BLUETOOTH_KEY = "bluetooth_permission_requested"
        const val NOTIFICATION_KEY = "notification_permission_requested"
        const val TRUE = "true"
    }
}

object NotificationPermissionRequestPolicy {
    fun shouldRequest(
        permissionApplicable: Boolean,
        granted: Boolean,
        requestedBefore: Boolean,
    ): Boolean = permissionApplicable && !granted && !requestedBefore
}
