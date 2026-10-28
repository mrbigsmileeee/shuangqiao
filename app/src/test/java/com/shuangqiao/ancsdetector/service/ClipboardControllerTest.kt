package com.shuangqiao.ancsdetector.service

import com.shuangqiao.ancsdetector.history.Clock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ClipboardControllerTest {
    @Test
    fun `write marks the clip sensitive and schedules a two minute cleanup`() {
        val clock = FakeClock(1_000L)
        val writer = FakeClipboardWriter()
        val scheduler = FakeScheduler()
        val controller = ClipboardController(writer, scheduler, clock)

        assertTrue(controller.write("246813"))

        assertEquals(listOf(Write("246813", true)), writer.writes)
        assertEquals(ClipboardController.RETENTION_MILLIS, scheduler.tasks.single().delayMillis)
        assertEquals(
            ClipboardCopyState.Active(generation = 1L, copiedValue = "246813", copiedAtMillis = 1_000L, expiresAtMillis = 121_000L),
            controller.state.value,
        )
    }

    @Test
    fun `same code copied again gets a fresh full timeout and old callback cannot clear it`() {
        val clock = FakeClock(0L)
        val writer = FakeClipboardWriter()
        val scheduler = FakeScheduler()
        val controller = ClipboardController(writer, scheduler, clock)

        controller.write("246813")
        val firstCleanup = scheduler.tasks[0]
        clock.now = 30_000L
        controller.write("246813")
        val secondCleanup = scheduler.tasks[1]

        firstCleanup.action()
        assertEquals(0, writer.clearCount)
        assertEquals(
            ClipboardCopyState.Active(2L, "246813", 30_000L, 150_000L),
            controller.state.value,
        )

        clock.now = 150_000L
        secondCleanup.action()
        assertEquals(1, writer.clearCount)
        assertEquals(ClipboardCopyState.Expired(2L, 150_000L), controller.state.value)
    }

    @Test
    fun `cleanup leaves a newer user clipboard value untouched`() {
        val clock = FakeClock(0L)
        val writer = FakeClipboardWriter()
        val scheduler = FakeScheduler()
        val controller = ClipboardController(writer, scheduler, clock)
        controller.write("246813")
        writer.current = "用户后来复制的内容"

        clock.now = ClipboardController.RETENTION_MILLIS
        scheduler.tasks.single().action()

        assertEquals(0, writer.clearCount)
        assertEquals("用户后来复制的内容", writer.current)
        assertEquals(ClipboardCopyState.Expired(1L, ClipboardController.RETENTION_MILLIS), controller.state.value)
    }

    @Test
    fun `writer failure returns false and does not start a timeout`() {
        val writer = FakeClipboardWriter(throwOnWrite = true)
        val scheduler = FakeScheduler()
        val controller = ClipboardController(writer, scheduler, FakeClock(0L))

        assertFalse(controller.write("246813"))

        assertTrue(scheduler.tasks.isEmpty())
        assertEquals(ClipboardCopyState.Idle, controller.state.value)
    }

    private data class Write(val text: String, val sensitive: Boolean)

    private class FakeClipboardWriter(private val throwOnWrite: Boolean = false) : ClipboardWriter {
        val writes = mutableListOf<Write>()
        var current: String? = null
        var clearCount = 0

        override fun write(text: String, isSensitive: Boolean) {
            if (throwOnWrite) error("injected write failure")
            writes += Write(text, isSensitive)
            current = text
        }

        override fun currentText(): String? = current

        override fun clear() {
            clearCount += 1
            current = null
        }
    }

    private class FakeScheduler : TaskScheduler {
        data class Task(val delayMillis: Long, val action: () -> Unit)
        val tasks = mutableListOf<Task>()

        override fun schedule(delayMillis: Long, action: () -> Unit) {
            tasks += Task(delayMillis, action)
        }
    }

    private class FakeClock(var now: Long) : Clock {
        override fun nowMillis(): Long = now
    }
}
