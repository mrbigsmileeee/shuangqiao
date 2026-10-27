package com.shuangqiao.ancsdetector.bluetooth

import com.shuangqiao.ancsdetector.ancs.NotificationSourceEvent
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectionRepositoryTest {
    private val address = "AA:BB:CC:DD:EE:FF"

    @Test
    fun `prepared connection waits for foreground service before opening transport`() {
        val fixture = fixture()

        fixture.repository.prepareConnection(address)

        assertEquals(ConnectionIntent.Connecting(address), fixture.repository.intent.value)
        assertEquals(AncsConnectionState.Connecting, fixture.repository.state.value)
        assertTrue(fixture.transport.calls.isEmpty())

        fixture.repository.beginConnection()

        assertEquals(listOf("close", "connect"), fixture.transport.calls)
        assertEquals(address, fixture.transport.lastConnectedAddress)
        assertFalse(fixture.repository.logs.value.any { it.message.contains(address) })
    }

    @Test
    fun `ready marks intent active and resets retry attempts`() {
        val fixture = fixture()
        fixture.repository.prepareConnection(address)
        fixture.repository.beginConnection()
        fixture.transport.emit(AncsTransportEvent.StateChanged(AncsConnectionState.Failed("first")))
        assertEquals(1, fixture.backoff.attempt)

        fixture.transport.emit(AncsTransportEvent.StateChanged(AncsConnectionState.Ready))

        assertEquals(ConnectionIntent.Active(address), fixture.repository.intent.value)
        assertEquals(AncsConnectionState.Ready, fixture.repository.state.value)
        assertEquals(0, fixture.backoff.attempt)
        assertEquals(0, fixture.scheduler.activeCount)
    }

    @Test
    fun `unexpected disconnect schedules one retry and duplicate callbacks do not stack timers`() {
        val fixture = connectedFixture()

        fixture.transport.emit(AncsTransportEvent.StateChanged(AncsConnectionState.Disconnected("remote")))
        fixture.transport.emit(AncsTransportEvent.StateChanged(AncsConnectionState.Disconnected("remote again")))

        assertEquals(AncsConnectionState.WaitingToRetry(1, 1_000), fixture.repository.state.value)
        assertEquals(ConnectionIntent.Active(address), fixture.repository.intent.value)
        assertEquals(1, fixture.scheduler.activeCount)
        assertEquals(1, fixture.backoff.attempt)

        fixture.scheduler.runActive()

        assertEquals(listOf("close", "connect", "close", "connect"), fixture.transport.calls)
        assertEquals(AncsConnectionState.Connecting, fixture.repository.state.value)
    }

    @Test
    fun `user disconnect cancels retry closes transport and never reconnects`() {
        val fixture = connectedFixture()
        fixture.transport.emit(AncsTransportEvent.StateChanged(AncsConnectionState.Disconnected("remote")))

        fixture.repository.disconnectByUser()
        fixture.scheduler.runAllIncludingCancelled()

        assertEquals(ConnectionIntent.DisconnectedByUser, fixture.repository.intent.value)
        assertEquals(AncsConnectionState.Disconnected("requested by user"), fixture.repository.state.value)
        assertEquals(0, fixture.scheduler.activeCount)
        assertEquals(listOf("close", "connect", "close"), fixture.transport.calls)
    }

    @Test
    fun `bluetooth off cancels retry and ignores later transport disconnect`() {
        val fixture = connectedFixture()
        fixture.transport.emit(AncsTransportEvent.StateChanged(AncsConnectionState.Disconnected("remote")))

        fixture.repository.onBluetoothPowerStateChanged(BluetoothPowerState.Off)
        fixture.transport.emit(AncsTransportEvent.StateChanged(AncsConnectionState.Disconnected("adapter died")))

        assertEquals(AncsConnectionState.BluetoothOff, fixture.repository.state.value)
        assertEquals(ConnectionIntent.Active(address), fixture.repository.intent.value)
        assertEquals(0, fixture.scheduler.activeCount)
        assertEquals(1, fixture.backoff.attempt)
    }

    @Test
    fun `bluetooth on schedules one fixed one-second recovery without duplicate timers`() {
        val fixture = connectedFixture()
        fixture.repository.onBluetoothPowerStateChanged(BluetoothPowerState.Off)

        fixture.repository.onBluetoothPowerStateChanged(BluetoothPowerState.On)
        fixture.repository.onBluetoothPowerStateChanged(BluetoothPowerState.On)

        assertEquals(1, fixture.scheduler.activeCount)
        assertEquals(1_000L, fixture.scheduler.activeDelayMillis)

        fixture.scheduler.runActive()

        assertEquals(AncsConnectionState.Connecting, fixture.repository.state.value)
        assertEquals(listOf("close", "connect", "close", "close", "connect"), fixture.transport.calls)
    }

    @Test
    fun `bluetooth on does not reconnect after explicit user disconnect`() {
        val fixture = connectedFixture()
        fixture.repository.disconnectByUser()

        fixture.repository.onBluetoothPowerStateChanged(BluetoothPowerState.Off)
        fixture.repository.onBluetoothPowerStateChanged(BluetoothPowerState.On)

        assertEquals(0, fixture.scheduler.activeCount)
        assertEquals(ConnectionIntent.DisconnectedByUser, fixture.repository.intent.value)
    }

    @Test
    fun `unknown bluetooth state leaves state and timers unchanged`() {
        val fixture = connectedFixture()
        val before = fixture.repository.state.value

        fixture.repository.onBluetoothPowerStateChanged(BluetoothPowerState.Unknown)

        assertEquals(before, fixture.repository.state.value)
        assertEquals(0, fixture.scheduler.activeCount)
    }

    @Test
    fun `transport failures use the same retry path and sanitize bluetooth addresses`() {
        val fixture = fixture()
        fixture.transport.connectResult = Result.failure(IllegalStateException("device $address unavailable"))
        fixture.repository.prepareConnection(address)

        fixture.repository.beginConnection()
        fixture.transport.emit(AncsTransportEvent.Log(AncsLogEntry(1L, "Connecting to $address")))

        assertEquals(AncsConnectionState.WaitingToRetry(1, 1_000), fixture.repository.state.value)
        assertTrue(fixture.repository.logs.value.isNotEmpty())
        assertFalse(fixture.repository.logs.value.any { it.message.contains(address) })
    }

    @Test
    fun `raw notification events cross the transport boundary`() = runBlocking {
        val fixture = fixture()
        val expected = NotificationSourceEvent(0, 0x10, 4, 1, 22)
        val received = async(start = CoroutineStart.UNDISPATCHED) {
            fixture.repository.notificationEvents.first()
        }

        fixture.transport.emit(AncsTransportEvent.NotificationReceived(expected))

        assertEquals(expected, received.await())
    }

    private fun connectedFixture(): Fixture = fixture().also { fixture ->
        fixture.repository.prepareConnection(address)
        fixture.repository.beginConnection()
        fixture.transport.emit(AncsTransportEvent.StateChanged(AncsConnectionState.Ready))
    }

    private fun fixture(): Fixture {
        val transport = FakeTransport()
        val scheduler = FakeRetryScheduler()
        val backoff = ReconnectBackoff(random = { 0.0 })
        return Fixture(
            repository = ConnectionRepository(transport, backoff, scheduler),
            transport = transport,
            scheduler = scheduler,
            backoff = backoff,
        )
    }

    private data class Fixture(
        val repository: ConnectionRepository,
        val transport: FakeTransport,
        val scheduler: FakeRetryScheduler,
        val backoff: ReconnectBackoff,
    )

    private class FakeTransport : AncsTransport {
        private var listener: (AncsTransportEvent) -> Unit = {}
        val calls = mutableListOf<String>()
        var lastConnectedAddress: String? = null
        var connectResult: Result<Unit> = Result.success(Unit)

        override fun setEventListener(listener: (AncsTransportEvent) -> Unit) {
            this.listener = listener
        }

        override fun connect(deviceAddress: String): Result<Unit> {
            calls += "connect"
            lastConnectedAddress = deviceAddress
            return connectResult
        }

        override fun close() {
            calls += "close"
        }

        fun emit(event: AncsTransportEvent) {
            listener(event)
        }
    }

    private class FakeRetryScheduler : RetryScheduler {
        private val tasks = mutableListOf<Task>()

        val activeCount: Int
            get() = tasks.count { !it.cancelled && !it.ran }

        val activeDelayMillis: Long?
            get() = tasks.lastOrNull { !it.cancelled && !it.ran }?.delayMillis

        override fun schedule(delayMillis: Long, action: () -> Unit): RetryHandle {
            val task = Task(delayMillis, action)
            tasks += task
            return RetryHandle { task.cancelled = true }
        }

        fun runActive() {
            tasks.firstOrNull { !it.cancelled && !it.ran }?.run()
        }

        fun runAllIncludingCancelled() {
            tasks.toList().forEach(Task::run)
        }

        private class Task(
            val delayMillis: Long,
            private val action: () -> Unit,
        ) {
            var cancelled = false
            var ran = false

            fun run() {
                if (!cancelled && !ran) {
                    ran = true
                    action()
                }
            }
        }
    }
}
