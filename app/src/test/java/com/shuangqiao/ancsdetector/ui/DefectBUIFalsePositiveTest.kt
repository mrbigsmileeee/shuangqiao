package com.shuangqiao.ancsdetector.ui

import com.shuangqiao.ancsdetector.device.UnpairOutcomeMessage
import com.shuangqiao.ancsdetector.device.UnpairOutcomeRenderer
import com.shuangqiao.ancsdetector.device.UnpairRunOutcome
import com.shuangqiao.ancsdetector.device.UnpairStringProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 复审 184851：UI 误报修复的源码策略 + 渲染测试。
 *
 * 锁定三件事：
 * - PROCEEDED 成功弹窗后必须 return，不再落到 REFUSED 弹窗；
 * - 系统 REJECTED 与 ACCEPTED 不再合并成 PROCEEDED；
 * - "已提交"文案不再谎称"已删除配对"。
 */
class DefectBUIFalsePositiveTest {
    private fun sourceFile(relativePath: String): File {
        val fromModule = File("src/main/$relativePath")
        return if (fromModule.exists()) fromModule else File("app/src/main/$relativePath")
    }

    @Test
    fun `PROCEEDED success dialog is followed by return before REFUSED prompt`() {
        val src = sourceFile("java/com/shuangqiao/ancsdetector/MainActivity.kt").readText()
        val start = src.indexOf("if (outcome is UnpairRunOutcome.PROCEEDED)")
        val refused = src.indexOf("showUnpairRefused(device)", start)
        assertTrue("PROCEEDED branch must exist", start >= 0)
        assertTrue("REFUSED prompt must exist after PROCEEDED", refused > start)
        val between = src.substring(start, refused)
        assertTrue("PROCEEDED branch must return before the REFUSED prompt", between.contains("return"))
    }

    @Test
    fun `system REJECTED is a distinct outcome mapped to retry not success`() {
        val portSrc = sourceFile("java/com/shuangqiao/ancsdetector/device/UnpairEffectPort.kt").readText()
        assertTrue("SYSTEM_REJECTED outcome must exist", portSrc.contains("SYSTEM_REJECTED"))

        val coordSrc = sourceFile("java/com/shuangqiao/ancsdetector/device/UnpairTransactionCoordinator.kt").readText()
        assertTrue("REJECTED must map to SYSTEM_REJECTED",
            coordSrc.contains("RemovalRequestOutcome.REJECTED -> UnpairRunOutcome.SYSTEM_REJECTED"))
        assertFalse("REJECTED must not be merged into PROCEEDED",
            coordSrc.contains("RemovalRequestOutcome.REJECTED,\n            RemovalRequestOutcome.ACCEPTED"))

        val actSrc = sourceFile("java/com/shuangqiao/ancsdetector/MainActivity.kt").readText()
        assertTrue("SYSTEM_REJECTED must use the retry path", actSrc.contains("is UnpairRunOutcome.SYSTEM_REJECTED"))

        // 渲染：SYSTEM_REJECTED 应给出"未执行可重试"文案，而不是 null（无提示）或成功。
        val text = UnpairOutcomeRenderer.render(
            UnpairRunOutcome.SYSTEM_REJECTED(),
            UnpairStringProvider { name, dev -> "$name:$dev" },
            "iPhone",
        )
        assertTrue("SYSTEM_REJECTED must render the retry message",
            text!!.startsWith(UnpairOutcomeMessage.ABORTED_NO_RECOVERY.resourceName))
    }

    @Test
    fun `done copy no longer falsely claims pairing already removed`() {
        for (locale in listOf("values", "values-en", "values-es", "values-fr")) {
            val s = sourceFile("res/$locale/strings.xml").readText()
            val line = s.lines().first { it.contains("name=\"unpair_device_done\"") }
            assertFalse("$locale must not claim pairing already removed: $line",
                line.contains("已删除与") || line.contains("Removed the pairing") ||
                    line.contains("Se eliminó la vinculación") || line.contains("supprimé"))
            assertTrue("$locale done copy must tell user to confirm in settings",
                line.contains("确认") || line.contains("confirm") ||
                    line.contains("confirme") || line.contains("confirmez"))
        }
    }
}
