package com.shuangqiao.ancsdetector.ui

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MainActivitySourcePolicyTest {
    @Test
    fun `connection service starts before notification permission is requested`() {
        val source = sourceFile("java/com/shuangqiao/ancsdetector/MainActivity.kt").readText()
        val methodStart = source.indexOf("private fun startPreparedConnection")
        val methodEnd = source.indexOf("private fun", startIndex = methodStart + 1)
        val method = source.substring(methodStart, methodEnd)

        assertTrue(methodStart >= 0)
        assertTrue(method.indexOf("startConnectionService()") >= 0)
        assertTrue(method.indexOf("requestNotificationPermissionIfNeeded()") >= 0)
        assertTrue(
            method.indexOf("startConnectionService()") <
                method.indexOf("requestNotificationPermissionIfNeeded()"),
        )
    }

    @Test
    fun `normal UI has no legacy connect button and never removes system bond`() {
        val source = sourceFile("java/com/shuangqiao/ancsdetector/MainActivity.kt").readText()
        val layout = sourceFile("res/layout/activity_main.xml").readText()

        assertFalse(source.contains("R.id.connectButton"))
        assertFalse(source.contains("lateinit var connectButton"))
        assertFalse(layout.contains("@+id/connectButton"))
        assertFalse(source.contains("removeBond"))
        assertTrue(source.contains("Settings.ACTION_BLUETOOTH_SETTINGS"))
    }

    @Test
    fun `foreground service does not restart an already active repository connection`() {
        val source = sourceFile(
            "java/com/shuangqiao/ancsdetector/service/AncsConnectionService.kt",
        ).readText()

        assertTrue(source.contains("repository.intent.value !is ConnectionIntent.Active"))
    }

    private fun sourceFile(relativePath: String): File {
        val moduleRelative = File("src/main/$relativePath")
        return if (moduleRelative.exists()) moduleRelative else File("app/src/main/$relativePath")
    }
}
