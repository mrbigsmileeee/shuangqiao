package com.shuangqiao.ancsdetector.ui

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 设备列表诚实性策略测试（任务 2026-11-17-174758）。
 *
 * 背景：三星系统设置可见 3 台、公开 API getBondedDevices() 只返回 1 台，差异根因未知。
 * 本测试钉住的安全边界：
 * - 只把公开接口可信返回的设备标为「当前已配对」；
 * - 读不到 / 蓝牙关闭 / 权限不足时，不显示成「没有设备」；
 * - 不凭数据库名称或标签虚构设备，也不让虚构设备触发删除配对；
 * - 不重复造「查看系统蓝牙设置」入口。
 *
 * 全部为 JVM 源码策略测试，不调用真实蓝牙，不操作设备。
 */
class BondedListHonestyPolicyTest {
    private fun sourceFile(relativePath: String): File {
        val moduleRelative = File("src/main/$relativePath")
        return if (moduleRelative.exists()) moduleRelative else File("app/src/main/$relativePath")
    }

    private fun activity(): String =
        sourceFile("java/com/shuangqiao/ancsdetector/MainActivity.kt").readText()

    private fun viewModel(): String =
        sourceFile("java/com/shuangqiao/ancsdetector/MainViewModel.kt").readText()

    @Test
    fun `bonded device read keeps failure distinct from empty list`() {
        val vm = viewModel()
        assertTrue(vm.contains("fun readBondedDevices(): Result<List<BondedDeviceItem>>"))
        // 读不到时明确失败，不再静默降级成空集合。
        assertTrue(vm.contains("bluetooth adapter unavailable"))
        assertTrue(vm.contains("bluetooth is off"))
        // getOrDefault 只允许出现在兼容旧调用点的包装里，不允许出现在读取函数内部。
        val readStart = vm.indexOf("fun readBondedDevices")
        val readEnd = vm.indexOf("\n    fun ", readStart + 1)
        val readBody = vm.substring(readStart, if (readEnd > readStart) readEnd else vm.length)
        assertFalse(readBody.contains("getOrDefault(emptyList())"))
    }

    @Test
    fun `device picker distinguishes unavailable from confirmed empty`() {
        val a = activity()
        assertTrue(a.contains("enum class BondedListState"))
        assertTrue(a.contains("BondedListState.UNAVAILABLE"))
        assertTrue(a.contains("BondedListState.BLUETOOTH_OFF"))
        assertTrue(a.contains("BondedListState.AVAILABLE"))
        // 空态按状态选文案，而不是恒定一句「没有设备」。
        assertTrue(a.contains("when (bondedListState)"))
    }

    @Test
    fun `empty state messages never claim no devices when read failed`() {
        val zh = sourceFile("res/values/strings.xml").readText()
        assertTrue(zh.contains("device_picker_unavailable_read"))
        assertTrue(zh.contains("device_picker_unavailable_bluetooth_off"))
        // 中文文案明确不把读不到说成没有设备。
        val readLine = zh.lineSequence().first { it.contains("device_picker_unavailable_read") }
        assertTrue(readLine.contains("不代表没有设备"))
    }

    @Test
    fun `all four locales define honest empty state messages`() {
        for (locale in listOf("values", "values-en", "values-es", "values-fr")) {
            val s = sourceFile("res/$locale/strings.xml").readText()
            assertTrue("$locale must define device_picker_empty_confirmed", s.contains("device_picker_empty_confirmed"))
            assertTrue("$locale must define device_picker_unavailable_read", s.contains("device_picker_unavailable_read"))
            assertTrue("$locale must define device_picker_unavailable_bluetooth_off", s.contains("device_picker_unavailable_bluetooth_off"))
        }
    }

    @Test
    fun `system settings entry is reused not duplicated`() {
        val a = activity()
        // 已存在的系统蓝牙设置入口必须保留。
        assertTrue(a.contains("Settings.ACTION_BLUETOOTH_SETTINGS"))
        // 设备页的按钮仍接这个入口，不另造一套跳转。
        assertTrue(a.contains("devicePickerBluetoothButton.setOnClickListener { openBluetoothSettings() }"))
    }

    @Test
    fun `long press delete is attached only to confirmed bonded devices`() {
        val a = activity()
        val pickerStart = a.indexOf("private fun showDevicePickerScreen")
        val pickerEnd = a.indexOf("\n    private fun ", pickerStart + 1)
        val pickerBody = a.substring(pickerStart, if (pickerEnd > pickerStart) pickerEnd else a.length)
        // 长按入口只挂在传入的已确认设备行上，且仍受闸门约束。
        assertTrue(pickerBody.contains("row.setOnLongClickListener"))
        assertTrue(pickerBody.contains("confirmRemoveBond(device)"))
        assertTrue(pickerBody.contains("UnpairFeatureGate.entryVisible()"))
        // 不允许从系统设置可见但 API 未返回的名称构造 BondedDeviceItem。
        assertFalse(pickerBody.contains("BondedDeviceItem("))
    }

    @Test
    fun `layout empty text is a resource not a hardcoded claim`() {
        val xml = sourceFile("res/layout/activity_main.xml").readText()
        assertTrue(xml.contains("android:text=\"@string/device_picker_empty_confirmed\""))
        assertFalse(xml.contains("尚未配对 iPhone"))
    }
}
