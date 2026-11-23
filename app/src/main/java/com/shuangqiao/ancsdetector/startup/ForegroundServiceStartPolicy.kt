package com.shuangqiao.ancsdetector.startup

/**
 * 前台服务启动决策（纯函数，便于确定性单测）。
 *
 * 根因（151746/151551，模拟器双向日志印证）：无 BLUETOOTH_CONNECT 权限时调用
 * startForegroundService()，服务 onStartCommand 走 stopSelf 后未提升前台，系统约 4-5 秒后
 * 抛 ForegroundServiceDidNotStartInTimeException 杀进程。修复点是**调用端先判权限**：
 * 缺权限根本不进入 FGS 路径，而不是在 Service 内部 stopSelf 后期待系统宽容。
 *
 * [bluetoothPermissionGranted] 必须反映调用时的真实权限状态（API<31 恒 true）。
 */
object ForegroundServiceStartPolicy {
    enum class Decision { START, SKIP_MISSING_PERMISSION }

    fun decide(bluetoothPermissionGranted: Boolean): Decision =
        if (bluetoothPermissionGranted) Decision.START else Decision.SKIP_MISSING_PERMISSION
}
