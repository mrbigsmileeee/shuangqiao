package com.shuangqiao.ancsdetector.bluetooth

import com.shuangqiao.ancsdetector.ancs.NotificationSourceEvent
import com.shuangqiao.ancsdetector.device.ConnectionIntentStore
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
    fun `disconnectByUser persists paused intent so restarts stay quiet`() {
        val store = FakeIntentStore()
        val fixture = fixture(intentStore = store)

        fixture.repository.prepareConnection(address)
        fixture.repository.disconnectByUser()

        assertTrue(store.paused)
    }

    @Test
    fun `prepareConnection clears paused intent on explicit user action`() {
        val store = FakeIntentStore().apply { paused = true }
        val fixture = fixture(intentStore = store)

        fixture.repository.prepareConnection(address)

        assertFalse(store.paused)
    }

    @Test
    fun `shouldAutoConnect reflects persisted paused intent across restart`() {
        // 缺口②回归：进程重启后内存态为 Idle，持久化 paused=true 必须仍阻止自动连接。
        val pausedStore = FakeIntentStore().apply { paused = true }
        assertFalse(fixture(intentStore = pausedStore).repository.shouldAutoConnect())

        val wantedStore = FakeIntentStore().apply { wanted = false; paused = false }
        assertFalse(fixture(intentStore = wantedStore).repository.shouldAutoConnect())

        val okStore = FakeIntentStore().apply { wanted = true; paused = false }
        assertTrue(fixture(intentStore = okStore).repository.shouldAutoConnect())
    }

    @Test
    fun `shouldAutoConnect defaults to true without a persisted store`() {
        // 纯内存场景（intentStore=null）：保持既有行为，允许自动连接。
        assertTrue(fixture().repository.shouldAutoConnect())
    }

    @Test
    fun `service restore only prepares idle repository and does not clear pause intent`() {
        val store = FakeIntentStore()
        val fixture = fixture(intentStore = store)
        assertTrue(fixture.repository.restoreRememberedConnection(address))
        fixture.repository.beginConnection()
        assertEquals(listOf("close", "connect"), fixture.transport.calls)
        assertFalse(fixture.repository.restoreRememberedConnection(address))
        fixture.repository.beginConnection()
        assertEquals(listOf("close", "connect"), fixture.transport.calls)
        assertFalse(store.paused)
    }

    @Test
    fun `service restore respects paused or unwanted intent and missing address`() {
        val paused = FakeIntentStore().apply { this.paused = true }
        val pausedFixture = fixture(intentStore = paused)
        assertFalse(pausedFixture.repository.restoreRememberedConnection(address))
        pausedFixture.repository.beginConnection()
        assertTrue(paused.paused)
        assertTrue(pausedFixture.transport.calls.isEmpty())
        val unwanted = FakeIntentStore().apply { wanted = false }
        assertFalse(fixture(intentStore = unwanted).repository.restoreRememberedConnection(address))
        assertFalse(fixture().repository.restoreRememberedConnection(""))
    }
    @Test
    fun `ready marks intent active and resets retry attempts`() {
        val fixture = fixture()
        fixture.repository.prepareConnection(address)
        fixture.repository.beginConnection()
        fixture.transport.emit(AncsTransportEvent.StateChanged(AncsConnectionState.Failed("first")))
        assertEquals(0, fixture.backoff.attempt)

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

        assertEquals(AncsConnectionState.WaitingToRetry(1, 2_000), fixture.repository.state.value)
        assertEquals(ConnectionIntent.Active(address), fixture.repository.intent.value)
        assertEquals(1, fixture.scheduler.activeCount)
        assertEquals(0, fixture.backoff.attempt)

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
        assertEquals(0, fixture.backoff.attempt)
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

        assertEquals(AncsConnectionState.WaitingToRetry(1, 2_000), fixture.repository.state.value)
        assertTrue(fixture.repository.logs.value.isNotEmpty())
        assertFalse(fixture.repository.logs.value.any { it.message.contains(address) })
    }

    @Test
    fun `missing paired target stops direct reconnect without forgetting the target`() {
        val f = connectedFixture()
        f.transport.connectResult = Result.failure(PairedDeviceUnavailableException())
        f.transport.emit(AncsTransportEvent.StateChanged(AncsConnectionState.Disconnected("remote closed")))
        f.scheduler.runActive()

        assertEquals(AncsConnectionState.PairingFailed, f.repository.state.value)
        assertEquals(ConnectionIntent.Connecting(address), f.repository.intent.value)
        assertEquals(0, f.scheduler.activeCount)
    }

    @Test
    fun `missing paired target stops system wait without starting a direct fallback`() {
        val f = pausedFixture()
        val directCalls = f.transport.calls.count { it == "connect" }
        f.transport.systemWaitSupported = true
        f.transport.systemWaitResult = Result.failure(PairedDeviceUnavailableException())
        f.scheduler.runActive()

        assertEquals(1, f.transport.calls.count { it == "system-wait" })
        assertEquals(directCalls, f.transport.calls.count { it == "connect" })
        assertEquals(AncsConnectionState.PairingFailed, f.repository.state.value)
        assertEquals(0, f.scheduler.activeCount)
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

        assertEquals(AncsConnectionState.WaitingToRetry(13, 60_000L), fixture.repository.state.value)
        assertEquals(13, fixture.backoff.attempt)
        assertEquals(1, fixture.scheduler.activeCount)

        fixture.scheduler.runActive()
        fixture.transport.emit(AncsTransportEvent.StateChanged(AncsConnectionState.Failed("failure 24")))

        assertEquals(AncsConnectionState.ReconnectPaused, fixture.repository.state.value)
        assertEquals(13, fixture.backoff.attempt)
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

        assertEquals(AncsConnectionState.WaitingToRetry(1, 2_000L), fixture.repository.state.value)
        assertEquals(0, fixture.backoff.attempt)
        assertEquals(1, fixture.scheduler.activeCount)
    }

    @Test
    fun `retry after pause resets counters and immediately starts a new cycle`() {
        val fixture = pausedFixture()
        val callsBeforeRetry = fixture.transport.calls.size

        fixture.repository.retryAfterPause()

        assertEquals(AncsConnectionState.Connecting, fixture.repository.state.value)
        assertEquals(0, fixture.backoff.attempt)
        // 直连一开始就有握手看门狗在看守，成功后才会空闲；这里唯一在跑的定时器就是它。
        assertEquals(1, fixture.scheduler.activeCount)
        assertEquals(15_000L, fixture.scheduler.activeDelayMillis)
        assertEquals(callsBeforeRetry + 2, fixture.transport.calls.size)

        fixture.transport.emit(AncsTransportEvent.StateChanged(AncsConnectionState.Failed("new cycle")))
        assertEquals(AncsConnectionState.WaitingToRetry(1, 2_000L), fixture.repository.state.value)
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

        assertEquals(AncsConnectionState.WaitingToRetry(1, 2_000L), fixture.repository.state.value)
        assertEquals(0, fixture.backoff.attempt)
    }

    @Test
    fun `first retries after disconnect use the two second fast window`() {
        // 物理断连后回来要尽快恢复：前若干次重试固定在 2 秒，而不是直接进入 4/8/16 秒退避。
        val fixture = connectedFixture()

        fixture.transport.emit(AncsTransportEvent.StateChanged(AncsConnectionState.Failed("out of range")))

        assertEquals(AncsConnectionState.WaitingToRetry(1, 2_000L), fixture.repository.state.value)
        assertEquals(2_000L, fixture.scheduler.activeDelayMillis)

        fixture.scheduler.runActive()
        fixture.transport.emit(AncsTransportEvent.StateChanged(AncsConnectionState.Failed("still away")))

        assertEquals(AncsConnectionState.WaitingToRetry(2, 2_000L), fixture.repository.state.value)
        // 快速窗口内不推进退避档位，回到常规退避时仍从 1 秒档开始。
        assertEquals(0, fixture.backoff.attempt)
    }

    @Test
    fun `fast window ends and falls back to the normal backoff after the quota`() {
        val fixture = connectedFixture()

        repeat(FastReconnectPolicy.FAST_RETRY_ATTEMPTS) { index ->
            fixture.transport.emit(AncsTransportEvent.StateChanged(AncsConnectionState.Failed("miss ${index + 1}")))
            if (index < FastReconnectPolicy.FAST_RETRY_ATTEMPTS - 1) fixture.scheduler.runActive()
        }

        // 快速窗口用尽后，下一次失败进入常规退避（1 秒档）。
        fixture.scheduler.runActive()
        fixture.transport.emit(AncsTransportEvent.StateChanged(AncsConnectionState.Failed("after window")))

        assertEquals(1, fixture.backoff.attempt)
        assertEquals(1_000L, fixture.scheduler.activeDelayMillis)
    }

    @Test
    fun `successful reconnect resets the fast window for the next disconnect`() {
        val fixture = connectedFixture()

        repeat(3) { index ->
            fixture.transport.emit(AncsTransportEvent.StateChanged(AncsConnectionState.Failed("miss ${index + 1}")))
            fixture.scheduler.runActive()
        }
        fixture.transport.emit(AncsTransportEvent.StateChanged(AncsConnectionState.Ready))
        fixture.transport.emit(AncsTransportEvent.StateChanged(AncsConnectionState.Failed("new disconnect")))

        // 新断连应重新获得完整快速窗口，而不是残留上一次的用量。
        assertEquals(AncsConnectionState.WaitingToRetry(1, 2_000L), fixture.repository.state.value)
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

    @Test
    fun `after repeated failures system wait keeps one pending connection and recovers`() {
        val f = pausedFixture()
        f.transport.systemWaitSupported = true
        val directCalls = f.transport.calls.count { it == "connect" }
        f.scheduler.runActive()
        assertEquals(1, f.transport.calls.count { it == "system-wait" })
        assertEquals(directCalls, f.transport.calls.count { it == "connect" })
        assertEquals(AncsConnectionState.Connecting, f.repository.state.value)
        assertEquals(1, f.scheduler.activeCount)
        assertEquals(300_000L, f.scheduler.activeDelayMillis)
        f.repository.beginConnection()
        assertEquals(1, f.transport.calls.count { it == "system-wait" })
        f.transport.emit(AncsTransportEvent.StateChanged(AncsConnectionState.Ready))
        assertEquals(AncsConnectionState.Ready, f.repository.state.value)
        assertEquals(0, f.scheduler.activeCount)
    }

    @Test
    fun `explicit disconnect cancels system wait and rejects late ready`() {
        val f = pausedFixture()
        f.transport.systemWaitSupported = true
        f.scheduler.runActive()
        f.repository.disconnectByUser()
        val afterDisconnect = f.transport.calls.toList()
        f.transport.emit(AncsTransportEvent.StateChanged(AncsConnectionState.Ready))
        assertEquals(ConnectionIntent.DisconnectedByUser, f.repository.intent.value)
        assertTrue(f.repository.state.value is AncsConnectionState.Disconnected)
        assertEquals(afterDisconnect, f.transport.calls)
        assertEquals(0, f.scheduler.activeCount)
    }

    @Test
    fun `failed system wait is rate limited before another attempt`() {
        val f = pausedFixture()
        f.transport.systemWaitSupported = true
        f.scheduler.runActive()
        f.transport.emit(AncsTransportEvent.StateChanged(AncsConnectionState.Failed("wait failed")))
        assertEquals(AncsConnectionState.ReconnectPaused, f.repository.state.value)
        assertEquals(1, f.scheduler.activeCount)
        assertEquals(30_000L, f.scheduler.activeDelayMillis)
        assertEquals(1, f.transport.calls.count { it == "system-wait" })
        f.scheduler.runActive()
        assertEquals(2, f.transport.calls.count { it == "system-wait" })
    }

    @Test
    fun `unresponsive system wait is closed before bounded direct fallback`() {
        val f = pausedFixture()
        f.transport.systemWaitSupported = true
        f.scheduler.runActive()
        assertEquals(300_000L, f.scheduler.activeDelayMillis)
        val before = f.transport.calls.toList()
        f.scheduler.runActive()
        assertEquals(before + listOf("close", "connect"), f.transport.calls)
        assertEquals(AncsConnectionState.Connecting, f.repository.state.value)
    }
    @Test
    fun `manual retry cancels system wait before direct connection`() {
        val f = pausedFixture()
        f.transport.systemWaitSupported = true
        f.scheduler.runActive()
        assertEquals(1, f.scheduler.activeCount)
        val before = f.transport.calls.toList()
        f.repository.retryNow()
        assertEquals(before + listOf("close", "connect"), f.transport.calls)
        // 系统等待已被取消；此刻唯一在看守的是本次直连的握手看门狗。
        assertEquals(1, f.scheduler.activeCount)
        assertEquals(15_000L, f.scheduler.activeDelayMillis)
        assertEquals(AncsConnectionState.Connecting, f.repository.state.value)
    }
    @Test
    fun `late cancelled watchdog cannot erase a newer retry handle`() {
        val f = pausedFixture()
        f.transport.systemWaitSupported = true
        f.scheduler.runActive() // system wait and watchdog
        f.repository.retryNow() // cancels old watchdog, starts direct connection
        f.transport.emit(AncsTransportEvent.StateChanged(AncsConnectionState.Failed("direct failed")))
        assertEquals(1, f.scheduler.activeCount)
        f.scheduler.forceRunCancelled() // simulate a cancellation race
        f.repository.disconnectByUser()
        assertEquals(0, f.scheduler.activeCount)
        val afterDisconnect = f.transport.calls.toList()
        f.scheduler.runActive()
        assertEquals(afterDisconnect, f.transport.calls)
    }
    @Test
    fun `bluetooth off closes pending system wait and rejects late ready`() {
        val f = pausedFixture()
        f.transport.systemWaitSupported = true
        f.scheduler.runActive()
        f.repository.onBluetoothPowerStateChanged(BluetoothPowerState.Off)
        val afterOff = f.transport.calls.toList()
        f.transport.emit(AncsTransportEvent.StateChanged(AncsConnectionState.Ready))
        assertEquals(AncsConnectionState.BluetoothOff, f.repository.state.value)
        assertEquals(afterOff, f.transport.calls)
        assertEquals(0, f.scheduler.activeCount)
    }

    @Test
    fun `empty bond list keeps retrying instead of entering pairing failed`() {
        val fixture = fixture()
        fixture.transport.connectResult = Result.failure(
            IllegalStateException("Bonded device list temporarily empty; treat as unreadable")
        )
        fixture.repository.prepareConnection(address)

        fixture.repository.beginConnection()

        assertTrue(fixture.repository.state.value != AncsConnectionState.PairingFailed)
        assertEquals(AncsConnectionState.WaitingToRetry(1, 2_000), fixture.repository.state.value)
        assertEquals(1, fixture.scheduler.activeCount)
    }

    @Test
    fun `pairing failed state can be resumed by an automatic beginConnection`() {
        val f = connectedFixture()
        f.transport.connectResult = Result.failure(PairedDeviceUnavailableException())
        f.transport.emit(AncsTransportEvent.StateChanged(AncsConnectionState.Disconnected("remote closed")))
        f.scheduler.runActive()
        assertEquals(AncsConnectionState.PairingFailed, f.repository.state.value)
        val connectsBeforeResume = f.transport.calls.count { it == "connect" }

        f.transport.connectResult = Result.success(Unit)
        f.repository.beginConnection(userInitiated = false)

        assertEquals(connectsBeforeResume + 1, f.transport.calls.count { it == "connect" })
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

    private fun fixture(intentStore: ConnectionIntentStore? = null): Fixture {
        val transport = FakeTransport()
        val scheduler = FakeRetryScheduler()
        val backoff = ReconnectBackoff(random = { 0.0 })
        return Fixture(
            repository = ConnectionRepository(transport, backoff, scheduler, intentStore = intentStore),
            transport = transport,
            scheduler = scheduler,
            backoff = backoff,
        )
    }

    private class FakeIntentStore : ConnectionIntentStore {
        var wanted = true
        var paused = false

        override fun isAutoConnectWanted(): Boolean = wanted
        override fun isPausedByUser(): Boolean = paused
        override fun setPausedByUser(paused: Boolean) {
            this.paused = paused
        }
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
        var systemWaitSupported = false
        var systemWaitResult: Result<Boolean> = Result.success(true)

        override fun setEventListener(listener: (AncsTransportEvent) -> Unit) {
            this.listener = listener
        }

        override fun connect(deviceAddress: String): Result<Unit> {
            calls += "connect"
            lastConnectedAddress = deviceAddress
            return connectResult
        }

        override fun connectWhenAvailable(deviceAddress: String): Result<Boolean> {
            if (!systemWaitSupported) return Result.success(false)
            calls += "system-wait"
            lastConnectedAddress = deviceAddress
            return systemWaitResult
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

        fun forceRunCancelled() {
            tasks.filter { it.cancelled && !it.ran }.forEach(Task::forceRun)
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

            fun forceRun() {
                if (!ran) {
                    ran = true
                    action()
                }
            }
        }
    }
}
