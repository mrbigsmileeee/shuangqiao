package com.shuangqiao.ancsdetector.service

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import androidx.core.content.ContextCompat

/**
 * 隔离测试专用前台 Activity：仅编译进 **debug** 源集（即仅进入 debug 变体 APK）。
 *
 * 它**不会**进入 demo / expb / release 候选包——候选包来自 demo 变体，而 demo 不合并 debug 源集，
 * 因此发售/候选包里不存在这个 Activity，保持生产源码干净。
 *
 * 作用：在 instrumentation（已配置为与目标 App 同进程）内**由系统（而非手动 new）**启动真实
 * [AncsConnectionService]，让 Android 框架依次执行
 *   前台 Activity 发起 → Android 创建 Service → onCreate → onStartCommand(收到 Intent)
 *   → 提升前台服务 → 恢复/核对 → 守卫 → 仓库 beginConnection。
 *
 * 之所以从前台 Activity 发起：手动 instrumentation 直接驱动绕过了系统 attach，且 onStartCommand 的
 * startForeground 在后台 instrumentation 进程会抛 ForegroundServiceStartNotAllowed；从前台 Activity 发起
 * 可让 startForeground 在允许窗口内完成，从而真实跑通整条链（区别于 PairingVerificationEmulatorIsolationTest
 * 的手动驱动方案）。
 *
 * 该 Activity 随目标 App 进程运行（与目标包同 UID），因此可被同进程 instrumentation 以非 exported 方式启动；
 * 若放进 androidTest 源集，则其属于测试 APK 的独立 UID，跨 UID 启动非 exported 组件会被框架拒绝。
 */
class IsoLaunchActivity : Activity() {
    companion object {
        /** 测试在 launch 前设置，决定发给 Service 的 [AncsConnectionService.EXTRA_USER_INITIATED]。 */
        @Volatile var pendingUserInitiated: Boolean = false
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val intent = Intent(this, AncsConnectionService::class.java).apply {
            putExtra(AncsConnectionService.EXTRA_USER_INITIATED, pendingUserInitiated)
        }
        // 从前台 Activity 发起，使 Service 的 startForeground 在允许窗口内被调用。
        ContextCompat.startForegroundService(this, intent)
    }
}
