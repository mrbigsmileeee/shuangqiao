package com.shuangqiao.ancsdetector.bluetooth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 握手卡死的有界超时：连接 / 发现服务 / 订阅三阶段各自限时，超时后主动拆链并交给既有退避。
 *
 * 用假传输 + 可控调度器覆盖四类情形：完全不回调、迟到的定时器、正常成功、主动断开。
 * 这里全部是 JVM 级验证：真实 GATT 回调时序、真实后台线程与真实 Handler 时延都未验证。
 */
class ConnectionRepositoryHandshakeTimeoutTest {

    private val address = "90:F9:00:00:00:01"
    private val otherAddress = "90:F9:00:00:00:02"

    // ---------- 1. 完全不回调 ----------

    @Test
    fun connectingWithoutAnyCallbackTimesOutClosesTheStaleSessionAndRetries() {
        val f = fixture()
        f.repository.prepareConnection(address)
        f.repository.beginConnection()

        assertEquals(AncsConnectionState.Connecting, f.repository.state.value)
        assertEquals(15_000L, f.scheduler.activeDelayMillis)

        f.scheduler.runActive()

        // 先主动拆链（否则留下「蓝牙连着、ANCS 不通」的僵尸链路），再进入既有退避重试。
        assertEquals(2, f.transport.closeCount)
        assertTrue(f.repository.state.value is AncsConnectionState.WaitingToRetry)
        assertEquals(2_000L, f.scheduler.activeDelayMillis)
        assertTrue(f.repository.logs.value.any { it.message.contains("Handshake timeout phase=connecting") })
    }

    @Test
    fun stalledServiceDiscoveryTimesOutWithItsOwnBound() {
        val f = connectedTransportInHandshake(AncsConnectionState.DiscoveringServices)

        assertEquals(AncsConnectionState.DiscoveringServices, f.repository.state.value)
        assertEquals(10_000L, f.scheduler.activeDelayMillis)

        f.scheduler.runActive()

        assertEquals(2, f.transport.closeCount)
        assertTrue(f.repository.state.value is AncsConnectionState.WaitingToRetry)
        assertTrue(f.repository.logs.value.any { it.message.contains("phase=discovering_services") })
    }

    @Test
    fun stalledSubscriptionTimesOutWithItsOwnBound() {
        val f = connectedTransportInHandshake(AncsConnectionState.Subscribing)

        assertEquals(AncsConnectionState.Subscribing, f.repository.state.value)
        assertEquals(10_000L, f.scheduler.activeDelayMillis)

        f.scheduler.runActive()

        assertEquals(2, f.transport.closeCount)
        assertTrue(f.repository.state.value is AncsConnectionState.WaitingToRetry)
        assertTrue(f.repository.logs.value.any { it.message.contains("phase=subscribing") })
    }

    @Test
    fun eachPhaseGetsItsOwnBoundInsteadOfOneSharedDeadline() {
        val f = fixture()
        f.repository.prepareConnection(address)
        f.repository.beginConnection()
        assertEquals(15_000L, f.scheduler.activeDelayMillis)

        f.transport.emit(AncsTransportEvent.StateChanged(AncsConnectionState.Connecting))
        assertEquals(15_000L, f.scheduler.activeDelayMillis)

        f.transport.emit(AncsTransportEvent.StateChanged(AncsConnectionState.DiscoveringServices))
        assertEquals(10_000L, f.scheduler.activeDelayMillis)

        f.transport.emit(AncsTransportEvent.StateChanged(AncsConnectionState.Subscribing))
        assertEquals(10_000L, f.scheduler.activeDelayMillis)

        // 每个阶段只保留一个在看守的定时器，不会累积。
        assertEquals(1, f.scheduler.activeCount)
    }

    // ---------- 2. 迟到的定时器 / 迟到的回调 ----------

    @Test
    fun readyCancelsTheWatchdogAndALateTimerCannotCloseTheSession() {
        val f = fixture()
        f.repository.prepareConnection(address)
        f.repository.beginConnection()

        f.transport.emit(AncsTransportEvent.StateChanged(AncsConnectionState.Ready))

        assertEquals(AncsConnectionState.Ready, f.repository.state.value)
        assertEquals(0, f.scheduler.activeCount)

        val closesAfterReady = f.transport.closeCount
        val callsAfterReady = f.transport.calls.size
        f.scheduler.forceRunCancelled()

        // 过期定时器不得拆掉已建立的会话，也不得改状态。
        assertEquals(closesAfterReady, f.transport.closeCount)
        assertEquals(callsAfterReady, f.transport.calls.size)
        assertEquals(AncsConnectionState.Ready, f.repository.state.value)
    }

    @Test
    fun lateTimerFromPreviousAttemptCannotCloseTheNewConnection() {
        val f = fixture()
        f.repository.prepareConnection(address)
        f.repository.beginConnection()
        // 先造出两个「已被取代、尚未投递」的旧看门狗（15s → 15s → 10s），
        // 否则 forceRunCancelled() 会因为没有可投递的旧任务而变成空转断言。
        f.transport.emit(AncsTransportEvent.StateChanged(AncsConnectionState.Connecting))
        f.transport.emit(AncsTransportEvent.StateChanged(AncsConnectionState.DiscoveringServices))
        assertEquals(10_000L, f.scheduler.activeDelayMillis)

        // 第一次尝试超时 → 排一次重试
        f.scheduler.runActive()
        assertTrue(f.repository.state.value is AncsConnectionState.WaitingToRetry)

        // 重试到期 → 发起第二次连接（新代次的看门狗）
        f.scheduler.runActive()
        assertEquals(AncsConnectionState.Connecting, f.repository.state.value)

        val callsBeforeStale = f.transport.calls.size
        val closesBeforeStale = f.transport.closeCount
        val delivered = f.scheduler.forceRunCancelled()

        // 旧连接迟到的定时器必须被真正投递过，而且必须完全无效。
        assertTrue("应当真的投递了旧定时器，否则本断言无意义", delivered >= 2)
        assertEquals(callsBeforeStale, f.transport.calls.size)
        assertEquals(closesBeforeStale, f.transport.closeCount)
        assertEquals(AncsConnectionState.Connecting, f.repository.state.value)
        assertEquals(1, f.scheduler.activeCount)
    }

    @Test
    fun lateReadyAfterTimeoutCannotFakeConnectedWithoutAnyTimer() {
        val f = fixture()
        f.repository.prepareConnection(address)
        f.repository.beginConnection()

        f.scheduler.runActive() // 超时：拆链 + 排重试
        assertTrue(f.repository.state.value is AncsConnectionState.WaitingToRetry)

        // 迟到（且旧 GATT 已被关闭）的 Ready 不得把状态改写成「已连接」。
        f.transport.emit(AncsTransportEvent.StateChanged(AncsConnectionState.Ready))

        assertTrue(f.repository.state.value is AncsConnectionState.WaitingToRetry)
        assertEquals(1, f.scheduler.activeCount)
    }

    @Test
    fun afterTimeoutAndRetryTheSessionCanStillReachReady() {
        val f = fixture()
        f.repository.prepareConnection(address)
        f.repository.beginConnection()
        f.scheduler.runActive()
        f.scheduler.runActive()

        f.transport.emit(AncsTransportEvent.StateChanged(AncsConnectionState.DiscoveringServices))
        f.transport.emit(AncsTransportEvent.StateChanged(AncsConnectionState.Subscribing))
        f.transport.emit(AncsTransportEvent.StateChanged(AncsConnectionState.Ready))

        assertEquals(AncsConnectionState.Ready, f.repository.state.value)
        assertEquals(0, f.scheduler.activeCount)
    }

    // ---------- 3. 正常成功 ----------

    @Test
    fun successfulHandshakeLeavesNoWatchdogAndNoRetryBehind() {
        val f = fixture()
        f.repository.prepareConnection(address)
        f.repository.beginConnection()
        f.transport.emit(AncsTransportEvent.StateChanged(AncsConnectionState.DiscoveringServices))
        f.transport.emit(AncsTransportEvent.StateChanged(AncsConnectionState.Subscribing))
        f.transport.emit(AncsTransportEvent.StateChanged(AncsConnectionState.Ready))

        assertEquals(AncsConnectionState.Ready, f.repository.state.value)
        assertEquals(0, f.scheduler.activeCount)
        f.scheduler.forceRunCancelled()
        assertEquals(AncsConnectionState.Ready, f.repository.state.value)
        assertEquals(1, f.transport.closeCount)
    }

    // ---------- 4. 主动断开 / 切设备 / 关蓝牙 ----------

    @Test
    fun userDisconnectCancelsTheWatchdog() {
        val f = fixture()
        f.repository.prepareConnection(address)
        f.repository.beginConnection()

        f.repository.disconnectByUser()

        assertEquals(2, f.transport.closeCount)
        assertEquals(0, f.scheduler.activeCount)

        val closes = f.transport.closeCount
        f.scheduler.forceRunCancelled()
        assertEquals(closes, f.transport.closeCount)
        assertTrue(f.repository.state.value is AncsConnectionState.Disconnected)
        assertFalse(f.repository.state.value is AncsConnectionState.WaitingToRetry)
    }

    @Test
    fun switchingDeviceCancelsThePreviousWatchdog() {
        val f = fixture()
        f.repository.prepareConnection(address)
        f.repository.beginConnection()

        f.repository.prepareConnection(otherAddress)

        assertEquals(0, f.scheduler.activeCount)
        val callsBeforeStale = f.transport.calls.size
        f.scheduler.forceRunCancelled()
        // A 的看门狗不能碰 B 正在准备的连接。
        assertEquals(callsBeforeStale, f.transport.calls.size)
        assertEquals(AncsConnectionState.Connecting, f.repository.state.value)
    }

    @Test
    fun bluetoothOffCancelsTheWatchdog() {
        val f = fixture()
        f.repository.prepareConnection(address)
        f.repository.beginConnection()

        f.repository.onBluetoothPowerStateChanged(BluetoothPowerState.Off)

        assertEquals(AncsConnectionState.BluetoothOff, f.repository.state.value)
        assertEquals(0, f.scheduler.activeCount)
        f.scheduler.forceRunCancelled()
        assertEquals(AncsConnectionState.BluetoothOff, f.repository.state.value)
    }

    // ---------- 5. 不能变成后台无限高频重连 ----------

    @Test
    fun repeatedHandshakeTimeoutsGoThroughBackoffThenPauseInsteadOfHammering() {
        val f = fixture(maxConsecutiveFailures = 2)
        f.repository.prepareConnection(address)
        f.repository.beginConnection()

        // 第 1 次超时：走快速重试（2s），不是立即重连。
        f.scheduler.runActive()
        assertEquals(2_000L, f.scheduler.activeDelayMillis)
        f.scheduler.runActive()

        // 第 2 次超时：达到上限 → 进入暂停态，改用 30s 低频探测。
        f.scheduler.runActive()
        assertEquals(AncsConnectionState.ReconnectPaused, f.repository.state.value)
        assertEquals(30_000L, f.scheduler.activeDelayMillis)
    }

    @Test
    fun systemWaitPathKeepsItsOwnWatchdogInsteadOfTheHandshakeBound() {
        val f = fixture(maxConsecutiveFailures = 1, systemWaitSupported = true)
        f.repository.prepareConnection(address)
        f.repository.beginConnection()

        // 一次超时 → 直接进入暂停态 → 暂停探测 → 系统等待路径（autoConnect）
        f.scheduler.runActive()
        assertEquals(AncsConnectionState.ReconnectPaused, f.repository.state.value)
        f.scheduler.runActive()

        assertTrue(f.transport.calls.contains("system-wait"))
        // 系统等待允许长时间挂着，不能被 15s 握手超时打断。
        assertEquals(300_000L, f.scheduler.activeDelayMillis)
    }

    @Test
    fun connectingEventDuringSystemWaitDoesNotReplaceTheSystemWatchdog() {
        val f = fixture(maxConsecutiveFailures = 1, systemWaitSupported = true)
        f.repository.prepareConnection(address)
        f.repository.beginConnection()
        f.scheduler.runActive() // 超时 → 暂停态
        f.scheduler.runActive() // 暂停探测 → 系统等待
        assertEquals(300_000L, f.scheduler.activeDelayMillis)

        // 真实客户端会在 connectWhenAvailable 内同步发出 Connecting；
        // 这一步不能把 5 分钟系统等待换成 15 秒握手超时。
        f.transport.emit(AncsTransportEvent.StateChanged(AncsConnectionState.Connecting))

        assertEquals(AncsConnectionState.Connecting, f.repository.state.value)
        assertEquals(1, f.scheduler.activeCount)
        assertEquals(300_000L, f.scheduler.activeDelayMillis)
    }

    // ---------- harness ----------

    private fun connectedTransportInHandshake(state: AncsConnectionState): Fixture {
        val f = fixture()
        f.repository.prepareConnection(address)
        f.repository.beginConnection()
        f.transport.emit(AncsTransportEvent.StateChanged(state))
        return f
    }

    private fun fixture(
        maxConsecutiveFailures: Int = 24,
        systemWaitSupported: Boolean = false,
    ): Fixture {
        val transport = FakeTransport().apply { this.systemWaitSupported = systemWaitSupported }
        val scheduler = FakeRetryScheduler()
        return Fixture(
            repository = ConnectionRepository(
                transport = transport,
                backoff = ReconnectBackoff(random = { 0.0 }),
                retryScheduler = scheduler,
                maxConsecutiveFailures = maxConsecutiveFailures,
            ),
            transport = transport,
            scheduler = scheduler,
        )
    }

    private data class Fixture(
        val repository: ConnectionRepository,
        val transport: FakeTransport,
        val scheduler: FakeRetryScheduler,
    )

    private class FakeTransport : AncsTransport {
        private var listener: (AncsTransportEvent) -> Unit = {}
        val calls = mutableListOf<String>()
        var closeCount = 0
        var systemWaitSupported = false

        override fun setEventListener(listener: (AncsTransportEvent) -> Unit) {
            this.listener = listener
        }

        override fun connect(deviceAddress: String): Result<Unit> {
            calls += "connect"
            return Result.success(Unit)
        }

        override fun connectWhenAvailable(deviceAddress: String): Result<Boolean> {
            if (!systemWaitSupported) return Result.success(false)
            calls += "system-wait"
            return Result.success(true)
        }

        override fun close() {
            calls += "close"
            closeCount += 1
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

        /** 模拟「已取消的定时器仍然投递」——验证代次复核能挡住它。返回实际投递条数。 */
        fun forceRunCancelled(): Int {
            val stale = tasks.filter { it.cancelled && !it.ran }
            stale.forEach(Task::forceRun)
            return stale.size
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
