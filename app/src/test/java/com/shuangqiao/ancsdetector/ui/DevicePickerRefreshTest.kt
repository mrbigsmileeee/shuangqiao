package com.shuangqiao.ancsdetector.ui

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 设备选择页在系统配对返回后的刷新接线回归。
 *
 * 现场 bug：从「选择设备」跳系统蓝牙设置完成配对后返回，刚配好的 iPhone 不显示；
 * 退回主界面再进入才出现。根因：MainActivity 未监听 BOND_STATE_CHANGED，
 * 只靠 onResume 同步读 bondedDevices()，而广播/绑定表更新可能晚于 onResume。
 */
class DevicePickerRefreshTest {

    @Test
    fun `device picker listens to bond state broadcasts and refreshes its list`() {
        val source = sourceFile("java/com/shuangqiao/ancsdetector/MainActivity.kt").readText()

        // 必须监听系统绑定状态变化。
        assertTrue("MainActivity 应监听 ACTION_BOND_STATE_CHANGED",
            source.contains("BluetoothDevice.ACTION_BOND_STATE_CHANGED"))

        // 收到绑定变化后必须重建列表（调用 showDevicePickerScreen 并重新读绑定表）。
        // 必须定位到方法定义处，而不是 receiver 里的调用点。
        val refreshStart = source.indexOf("private fun onBondStateChangedForPicker")
        assertTrue("应有专门的绑定变化回调", refreshStart >= 0)
        val refreshEnd = source.indexOf("\n    }", refreshStart)
        val refreshBody = source.substring(refreshStart, refreshEnd)
        assertTrue("绑定变化时必须刷新设备列表", refreshBody.contains("showDevicePickerScreen("))
        assertTrue("刷新必须重新读绑定表", refreshBody.contains("bondedDevices()"))

        // 只在设备选择页可见时刷新，避免在别的界面误触发。
        assertTrue("刷新应受 devicePickerVisible 守卫",
            refreshBody.contains("devicePickerVisible"))
    }

    @Test
    fun `resume refresh retries once to cover late bond table update`() {
        val source = sourceFile("java/com/shuangqiao/ancsdetector/MainActivity.kt").readText()

        // onResume 里刷新时，绑定表可能还没更新完；要有一次有界延迟重读。
        val resumeStart = source.indexOf("override fun onResume()")
        val resumeEnd = source.indexOf("\n    }", resumeStart)
        val resumeBody = source.substring(resumeStart, resumeEnd)
        assertTrue("onResume 刷新应带一次延迟重读以覆盖绑定表晚更新",
            resumeBody.contains("refreshDevicePickerAfterBondDelay"))
    }

    private fun sourceFile(path: String): File {
        val candidates = listOf(
            File("app/src/main", path),
            File("../app/src/main", path),
            File(System.getProperty("user.dir"), "app/src/main/$path"),
        )
        return candidates.firstOrNull { it.exists() }
            ?: error("source file not found: $path (cwd=${System.getProperty("user.dir")})")
    }
}
