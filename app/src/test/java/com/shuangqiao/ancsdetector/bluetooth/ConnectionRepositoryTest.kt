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
    fun `pairing failure is terminal and does not schedule a reconnect`() {
        val fixture = connectedFixture()
        fixture.transport.emit(AncsTransportEvent.StateChanged(AncsConnectionState.PairingFailed))

        assertEquals(AncsConnectionState.PairingFailed, fixture.repository.state.value)
        assertEquals(ConnectionIntent.Active(address), fixture.repository.intent.value)
        assertEquals(0, fixture.scheduler.activeCount)
        assertEquals(0, fixture.backoff.attempt)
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

    @Test
    fun `repeated begin connection is idempotent while connection is active or recovering`() {
        val activeStates = listOf(
            AncsConnectionState.Connecting,
            AncsConnectionState.DiscoveringServices,
            AncsConnectionState.Subscribing,
            AncsConnectionState.Ready,
        )

        activeStates.forEach { state ->
            val fixture = fixture()
            fixture.repository.prepareConnection(address)
            fixture.repository.beginConnection()
            fixture.transport.emit(AncsTransportEvent.StateChanged(state))
            val callsBeforeRepeat = fixture.transport.calls.toList()

            fixture.repository.beginConnection()

            assertEquals("state=$state", callsBeforeRepeat, fixture.transport.calls)
        }

        val waiting = connectedFixture()
        waiting.transport.emit(AncsTransportEvent.StateChanged(AncsConnectionState.Failed("retry")))
        val callsBeforeRepeat = waiting.transport.calls.toList()
        val timersBeforeRepeat = waiting.scheduler.activeCount

        waiting.repository.beginConnection()

        assertEquals(callsBeforeRepeat, waiting.transport.calls)
        assertEquals(timersBeforeRepeat, waiting.scheduler.activeCount)
    }

    @Test
    fun `failure twenty three schedules retry and failure twenty four enters low frequency probing`() {
        val fixture = connectedFixture()

        repeat(23) { index ->
            fixture.transport.emit(
                AncsTransportEvent.StateChanged(AncsConnectionState.Failed("failure ${index + 1}")),
            )
            if (index < 22) fixture.scheduler.runActive()
        }

        assertEquals(AncsConnectionState.WaitingToRetry(23, 60_000L), fixture.repository.state.value)
        assertEquals(23, fixture.backoff.attempt)
        assertEquals(1, fixture.scheduler.activeCount)

        fixture.scheduler.runActive()
        fixture.transport.emit(AncsTransportEvent.StateChanged(AncsConnectionState.Failed("failure 24")))

        assertEquals(AncsConnectionState.ReconnectPaused, fixture.repository.state.value)
        assertEquals(23, fixture.backoff.attempt)
        // 暂停态不再是死胡同：低频探测已排入，设备回来即可自动恢复（间隔已从 5 分钟降到 30 秒）
        assertEquals(1, fixture.scheduler.activeCount)
        assertEquals(30_000L, fixture.scheduler.activeDelayMillis)
    }

    @Test
    fun `paused probe automatically reconnects when device is back without user action`() {
        val fixture = pausedFixture()
        val callsBeforeProbe = fixture.transport.calls.size

        fixture.scheduler.runActive()

        assertEquals(AncsConnectionState.Connecting, fixture.repository.state.value)
        assertEquals(callsBeforeProbe + 2, fixture.transport.calls.size)

        fixture.transport.emit(AncsTransportEvent.StateChanged(AncsConnectionState.Ready))

        assertEquals(AncsConnectionState.Ready, fixture.repository.state.value)
        assertEquals(0, fixture.backoff.attempt)
        assertEquals(0, fixture.scheduler.activeCount)
    }

    @Test
    fun `failed paused probe stays paused and schedules the next probe`() {
        val fixture = pausedFixture()

        fixture.scheduler.runActive()
        fixture.transport.emit(AncsTransportEvent.StateChanged(AncsConnectionState.Failed("probe miss")))

        assertEquals(AncsConnectionState.ReconnectPaused, fixture.repository.state.value)
        assertEquals(1, fixture.scheduler.activeCount)
        assertEquals(30_000L, fixture.scheduler.activeDelayMillis)
    }

    @Test
    fun `paused probe never fires after explicit user disconnect`() {
        val fixture = pausedFixture()
        // 断开动作本身会 close 一次，这里只统计 connect 次数
        val connectsBeforeDisconnect = fixture.transport.calls.count { it == "connect" }

        fixture.repository.disconnectByUser()
        fixture.scheduler.runAllIncludingCancelled()

        assertEquals(AncsConnectionState.Disconnected("requested by user"), fixture.repository.state.value)
        assertEquals(connectsBeforeDisconnect, fixture.transport.calls.count { it == "connect" })
    }

    @Test
    fun `ready resets failure count so the next failure starts from attempt one`() {
        val fixture = fixtureAtTwentyThirdScheduledFailure()
        fixture.scheduler.runActive()

        fixture.transport.emit(AncsTransportEvent.StateChanged(AncsConnectionState.Ready))
        fixture.transport.emit(AncsTransportEvent.StateChanged(AncsConnectionState.Failed("new cycle")))

        assertEquals(AncsConnectionState.WaitingToRetry(1, 1_000L), fixture.repository.state.value)
        assertEquals(1, fixture.backoff.attempt)
        assertEquals(1, fixture.scheduler.activeCount)
    }

    @Test
    fun `retry after pause resets counters and immediately starts a new cycle`() {
        val fixture = pausedFixture()
        val callsBeforeRetry = fixture.transport.calls.size

        fixture.repository.retryAfterPause()

        assertEquals(AncsConnectionState.Connecting, fixture.repository.state.value)
        assertEquals(0, fixture.backoff.attempt)
        assertEquals(0, fixture.scheduler.activeCount)
        assertEquals(callsBeforeRetry + 2, fixture.transport.calls.size)

        fixture.transport.emit(AncsTransportEvent.StateChanged(AncsConnectionState.Failed("new cycle")))
        assertEquals(AncsConnectionState.WaitingToRetry(1, 1_000L), fixture.repository.state.value)
    }

    @Test
    fun `bluetooth off then on resets counters before fixed recovery`() {
        val fixture = pausedFixture()

        fixture.repository.onBluetoothPowerStateChanged(BluetoothPowerState.Off)
        fixture.repository.onBluetoothPowerStateChanged(BluetoothPowerState.On)

        assertEquals(0, fixture.backoff.attempt)
        assertEquals(1, fixture.scheduler.activeCount)
        assertEquals(1_000L, fixture.scheduler.activeDelayMillis)

        fixture.scheduler.runActive()
        fixture.transport.emit(AncsTransportEvent.StateChanged(AncsConnectionState.Failed("new cycle")))

        assertEquals(AncsConnectionState.WaitingToRetry(1, 1_000L), fixture.repository.state.value)
        assertEquals(1, fixture.backoff.attempt)
    }

    @Test
    fun `user disconnect and later transport failures never consume reconnect attempts`() {
        val fixture = connectedFixture()

        fixture.repository.disconnectByUser()
        repeat(30) {
            fixture.transport.emit(AncsTransportEvent.StateChanged(AncsConnectionState.Failed("ignored")))
        }

        assertEquals(0, fixture.backoff.attempt)
        assertEquals(0, fixture.scheduler.activeCount)
        assertEquals(ConnectionIntent.DisconnectedByUser, fixture.repository.intent.value)
    }

    private fun fixtureAtTwentyThirdScheduledFailure(): Fixture = connectedFixture().also { fixture ->
        repeat(23) { index ->
            fixture.transport.emit(
                AncsTransportEvent.StateChanged(AncsConnectionState.Failed("failure ${index + 1}")),
            )
            if (index < 22) fixture.scheduler.runActive()
        }
    }

    private fun pausedFixture(): Fixture = fixtureAtTwentyThirdScheduledFailure().also { fixture ->
        fixture.scheduler.runActive()
        fixture.transport.emit(AncsTransportEvent.StateChanged(AncsConnectionState.Failed("failure 24")))
        assertEquals(AncsConnectionState.ReconnectPaused, fixture.repository.state.value)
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
