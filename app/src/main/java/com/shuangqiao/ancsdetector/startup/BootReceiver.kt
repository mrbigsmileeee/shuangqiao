package com.shuangqiao.ancsdetector.startup

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import com.shuangqiao.ancsdetector.device.AndroidStringPreferences
import com.shuangqiao.ancsdetector.device.AutoConnectPolicy
import com.shuangqiao.ancsdetector.device.PreferencesConnectionIntentStore
import com.shuangqiao.ancsdetector.service.AncsConnectionService

/**
 * 开机与 App 更新后的自动恢复入口。
 *
 * 只在「用户希望自动连接且未主动断开」时启动前台服务；用户主动断开过则保持安静。
 * 不监听 LOCKED_BOOT_COMPLETED：SharedPreferences 位于凭据加密存储，解锁前不可读，
 * 那时启动服务也读不到设备与意图，反而会白跑一次重连风暴。
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) {
            return
        }

        val store = PreferencesConnectionIntentStore(
            AndroidStringPreferences(
                context.getSharedPreferences(
                    PreferencesConnectionIntentStore.PREFERENCES_NAME,
                    Context.MODE_PRIVATE,
                ),
            ),
        )
        if (!AutoConnectPolicy.shouldAutoConnect(store.isAutoConnectWanted(), store.isPausedByUser())) {
            return
        }
        // 004249：同样受 FGS 超时崩溃约束。Boot 虽属前台启动限制豁免场景，
        // 但缺 BLUETOOTH_CONNECT 时 Service 内 stopSelf 仍会触发系统杀进程。
        // 用与 MainActivity 相同的策略先判权限，缺权限安静跳过（开机路径不弹权限）。
        val permissionGranted = android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.S ||
            context.checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
        if (ForegroundServiceStartPolicy.decide(permissionGranted) ==
            ForegroundServiceStartPolicy.Decision.SKIP_MISSING_PERMISSION
        ) {
            return
        }
        // BOOT_COMPLETED / MY_PACKAGE_REPLACED 属 Android 12+ 前台服务启动限制的豁免场景。
        runCatching {
            ContextCompat.startForegroundService(
                context,
                Intent(context, AncsConnectionService::class.java),
            )
        }
    }
}