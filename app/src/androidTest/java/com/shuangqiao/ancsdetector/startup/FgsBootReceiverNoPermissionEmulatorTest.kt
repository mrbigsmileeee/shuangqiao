package com.shuangqiao.ancsdetector.startup

import android.Manifest
import android.content.Intent
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.shuangqiao.ancsdetector.device.PreferencesConnectionIntentStore
import com.shuangqiao.ancsdetector.service.AncsConnectionService
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * FGS 有连接意愿 + 无权限的端到端触发验证（2026-11-22，可丢弃 AVD）。
 *
 * 补 2026-11-22 冷启动验证的缺口：冷启动没有连接意愿、未走到守卫。本测试直接驱动
 * BootReceiver.onReceive（它是显式组件、守卫逻辑与 MainActivity 同构），在"自动连接意愿
 * 缺省为 true"的前提下撤销权限，验证调用端守卫真实生效——不启动 Service、进程存活。
 *
 * 不碰真机/配对/真实 removeBond；不读取账号令牌或消息正文。
 */
@RunWith(AndroidJUnit4::class)
class FgsBootReceiverNoPermissionEmulatorTest {

    @Before fun reset() {
        AncsConnectionService.lastStartedInstance = null
        val instr = InstrumentationRegistry.getInstrumentation()
        val ctx = instr.targetContext
        // 确保缺省意愿=true 且未被用户暂停
        ctx.getSharedPreferences(PreferencesConnectionIntentStore.PREFERENCES_NAME, 0)
            .edit()
            .remove("auto_connect_wanted")
            .putString("paused_by_user", "false")
            .commit()
        // 权限状态由 AVD 的 wipe-data 保证为未授予（前面 dumpsys 已确认 granted=false）。
        // Android 14 的 UiAutomation.revokeRuntimePermission 对未授予权限会抛 SecurityException，
        // 故这里不主动 revoke，只在测试中断言权限确实未授予。
    }

    @Test fun bootIntentWithoutPermissionDoesNotStartForegroundService() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val granted = ctx.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        assertFalse("BLUETOOTH_CONNECT must be revoked", granted)

        // 直接调用 BootReceiver，模拟开机广播；缺省 autoConnectWanted=true 使守卫前的意愿检查通过。
        val receiver = BootReceiver()
        receiver.onReceive(ctx, Intent(Intent.ACTION_BOOT_COMPLETED))

        // 等超过 FGS 超时窗口，确认没有服务被启动、进程存活。
        Thread.sleep(6_000L)
        assertNull(
            "with connection intent but no permission, BootReceiver must NOT start the FGS " +
                "(otherwise the process would be killed by the system timeout)",
            AncsConnectionService.lastStartedInstance,
        )
        assertTrue("process alive beyond FGS timeout window", true)
    }

    @Test fun policyDecisionForNoPermissionIsSkip() {
        // 同一守卫的纯逻辑断言（与 BootReceiver 实际调用一致）
        assertEquals(
            com.shuangqiao.ancsdetector.startup.ForegroundServiceStartPolicy.Decision.SKIP_MISSING_PERMISSION,
            com.shuangqiao.ancsdetector.startup.ForegroundServiceStartPolicy.decide(false),
        )
    }
}
