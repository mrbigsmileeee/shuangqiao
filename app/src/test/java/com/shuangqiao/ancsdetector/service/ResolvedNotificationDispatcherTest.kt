package com.shuangqiao.ancsdetector.service

import com.shuangqiao.ancsdetector.ancs.ResolvedAncsNotification
import org.junit.Assert.assertEquals
import org.junit.Test

class ResolvedNotificationDispatcherTest {
    @Test
    fun `dispatch order is record then one automatic copy then notification`() {
        val calls = mutableListOf<String>()
        val dispatcher = ResolvedNotificationDispatcher(
            recordStep = { calls += "record" },
            copyStep = { calls += "copy:$it" },
            notifyStep = { calls += "notify" },
        )

        dispatcher.dispatch(resolved(otp = "246813"))

        assertEquals(listOf("record", "copy:246813", "notify"), calls)
    }

    @Test
    fun `disabled automatic copying still records and notifies`() {
        val calls = mutableListOf<String>()
        val dispatcher = ResolvedNotificationDispatcher(
            recordStep = { calls += "record" },
            copyStep = { calls += "copy:$it" },
            notifyStep = { calls += "notify" },
            shouldCopyOtp = { false },
        )

        dispatcher.dispatch(resolved(otp = "246813"))

        assertEquals(listOf("record", "notify"), calls)
    }

    @Test
    fun `record failure does not block copy or notification`() {
        val calls = mutableListOf<String>()
        val dispatcher = ResolvedNotificationDispatcher(
            recordStep = {
                calls += "record"
                error("injected record failure")
            },
            copyStep = { calls += "copy" },
            notifyStep = { calls += "notify" },
        )

        dispatcher.dispatch(resolved())

        assertEquals(listOf("record", "copy", "notify"), calls)
    }

    @Test
    fun `copy failure does not block notification`() {
        val calls = mutableListOf<String>()
        val dispatcher = ResolvedNotificationDispatcher(
            recordStep = { calls += "record" },
            copyStep = {
                calls += "copy"
                error("injected copy failure")
            },
            notifyStep = { calls += "notify" },
        )

        dispatcher.dispatch(resolved())

        assertEquals(listOf("record", "copy", "notify"), calls)
    }

    @Test
    fun `notification failure is swallowed`() {
        val calls = mutableListOf<String>()
        val dispatcher = ResolvedNotificationDispatcher(
            recordStep = { calls += "record" },
            copyStep = { calls += "copy" },
            notifyStep = {
                calls += "notify"
                error("injected notification failure")
            },
        )

        dispatcher.dispatch(resolved())

        assertEquals(listOf("record", "copy", "notify"), calls)
    }

    @Test
    fun `notifications without otp are recorded and notified but not copied`() {
        val calls = mutableListOf<String>()
        val dispatcher = ResolvedNotificationDispatcher(
            recordStep = { calls += "record" },
            copyStep = { calls += "copy" },
            notifyStep = { calls += "notify" },
        )

        dispatcher.dispatch(resolved(otp = null))

        assertEquals(listOf("record", "notify"), calls)
    }

    @Test
    fun `failure observer receives only step names and errors`() {
        val failures = mutableListOf<DispatchStep>()
        val dispatcher = ResolvedNotificationDispatcher(
            recordStep = { error("record") },
            copyStep = { error("copy") },
            notifyStep = { error("notify") },
            onFailure = { step, _ -> failures += step },
        )

        dispatcher.dispatch(resolved())

        assertEquals(listOf(DispatchStep.RECORD, DispatchStep.COPY, DispatchStep.NOTIFY), failures)
    }

    private fun resolved(otp: String? = "246813") = ResolvedAncsNotification(
        notificationUid = 1L,
        appIdentifier = "com.apple.MobileSMS",
        title = "豆瓣",
        subtitle = "",
        message = "测试通知",
        otp = otp,
    )
}
