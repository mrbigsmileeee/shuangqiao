package com.shuangqiao.ancsdetector.ui

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 右上角三个点菜单的"版本更新"入口接线（源码级确定性测试）。
 * 该入口是给将来更新留的口；当前只展示版本与获取渠道说明，app 不联网。
 */
class MoreMenuVersionEntrySourceTest {
    @Test fun moreMenuHasVersionUpdateEntryRoutedToVersionDialog() {
        val source = sourceFile("java/com/shuangqiao/ancsdetector/MainActivity.kt").readText()
        val start = source.indexOf("private fun showMoreMenu")
        val end = source.indexOf("private fun showSettingsDialog", startIndex = start + 1)
        assertTrue("showMoreMenu must exist", start >= 0)
        assertTrue("showSettingsDialog must follow showMoreMenu", end > start)
        val method = source.substring(start, end)
        assertTrue("three-dot menu must add version update entry",
            method.contains("R.string.version_update_entry"))
        assertTrue("version update entry must route to showVersionDialog",
            Regex("5\\s*->\\s*showVersionDialog\\(\\)").containsMatchIn(method))
    }

    @Test fun versionUpdateStringExistsInAllFourLocales() {
        for (locale in listOf("values", "values-en", "values-es", "values-fr")) {
            val strings = sourceFile("res/$locale/strings.xml").readText()
            assertTrue("$locale must define version_update_entry",
                strings.contains("name=\"version_update_entry\""))
        }
    }

    private fun sourceFile(relativePath: String): File {
        val moduleRelative = File("src/main/$relativePath")
        return if (moduleRelative.exists()) moduleRelative else File("app/src/main/$relativePath")
    }
}
