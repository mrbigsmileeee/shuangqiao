package com.shuangqiao.ancsdetector.bluetooth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Silence must not tear down a healthy connection; real failures still retry. */
class ConnectionRepositoryStallRecoveryTest {
    private val address = "AA:BB:CC:DD:EE:FF"

    @Test
    fun `quiet ready session never tears down or schedules retry`() {
        val f = fixture()
        connectReady(f)
        val beforeCalls = f.transport.calls.toList()
        f.clock += 24 * 60 * 60 * 1000L
        repeat(3) { assertFalse(f.repository.maybeRebuildStalledSession()) }
        assertEquals(AncsConnectionState.Ready, f.repository.state.value)
        assertEquals(beforeCalls, f.transport.calls)
        assertEquals(0, f.scheduler.activeCount)
    }

    @Test
    fun `real transport failure still schedules and starts reconnect`() {
        val f = fixture()
        connectReady(f)
        f.transport.emit(AncsTransportEvent.StateChanged(AncsConnectionState.Failed("test failure")))
        assertEquals(1, f.scheduler.activeCount)
        assertTrue(f.repository.state.value is AncsConnectionState.WaitingToRetry)
        f.scheduler.runActive()
        assertEquals(listOf("close", "connect", "close", "connect"), f.transport.calls)
    }

    @Test
    fun `user disconnect ignores late failure and does not retry`() {
        val f = fixture()
        connectReady(f)
        f.repository.disconnectByUser()
        val beforeCalls = f.transport.calls.toList()
        f.transport.emit(AncsTransportEvent.StateChanged(AncsConnectionState.Failed("late failure")))
        f.clock += 24 * 60 * 60 * 1000L
        assertFalse(f.repository.maybeRebuildStalledSession())
        assertEquals(0, f.scheduler.activeCount)
        assertEquals(beforeCalls, f.transport.calls)
        assertTrue(f.repository.intent.value is ConnectionIntent.DisconnectedByUser)
    }
    private class Fixtures {
        var clock = 1_000_000L
    }

    private data class Fixture(
        val repository: ConnectionRepository,
        val transport: FakeTransport,
        val scheduler: FakeRetryScheduler,
        val backoff: ReconnectBackoff,
        val state: Fixtures,
    ) {
        var clock: Long
            get() = state.clock
            set(value) {
                state.clock = value
            }
    }

    private fun fixture(
        stallDetector: AncsStallDetector = AncsStallDetector(),
    ): Fixture {
        val transport = FakeTransport()
        val scheduler = FakeRetryScheduler()
        val backoff = ReconnectBackoff(random = { 0.0 })
        val state = Fixtures()
        val repository = ConnectionRepository(
            transport,
            backoff,
            scheduler,
            nowMillis = { state.clock },
            stallDetector = stallDetector,
        )
        return Fixture(repository, transport, scheduler, backoff, state)
    }

    private fun connectReady(f: Fixture) {
        f.repository.prepareConnection(address)
        f.repository.beginConnection()
        f.transport.emit(AncsTransportEvent.StateChanged(AncsConnectionState.Ready))
    }

    private class FakeTransport : AncsTransport {
        private var listener: (AncsTransportEvent) -> Unit = {}
        val calls = mutableListOf<String>()

        override fun setEventListener(listener: (AncsTransportEvent) -> Unit) {
            this.listener = listener
        }

        override fun connect(deviceAddress: String): Result<Unit> {
            calls += "connect"
            return Result.success(Unit)
        }

        override fun close() {
            calls += "close"
        }

        fun emit(event: AncsTransportEvent) {
            listener(event)
        }
    }

    private class FakeRetryScheduler : RetryScheduler {
        private class Task(val delayMillis: Long, val action: () -> Unit) {
            var cancelled = false
            var ran = false
        }

        private val tasks = mutableListOf<Task>()

        val activeCount: Int
            get() = tasks.count { !it.cancelled && !it.ran }

        override fun schedule(delayMillis: Long, action: () -> Unit): RetryHandle {
            val task = Task(delayMillis, action)
            tasks += task
            return RetryHandle { task.cancelled = true }
        }

        fun runActive() {
            tasks.filter { !it.cancelled && !it.ran }.forEach { task ->
                task.ran = true
                task.action()
            }
        }
    }
}