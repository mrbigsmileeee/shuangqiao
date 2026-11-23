package com.shuangqiao.ancsdetector.bluetooth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 迟到回调的会话身份复核（受控并发，JVM 级）。
 *
 * 要挡住的具体交错（复审提出、此处用假传输受控复现）：
 * 1. 旧会话的 GATT 回调通过传输层活动性检查，拿到当时的会话号；
 * 2. 这条事件还没来得及交给仓库；
 * 3. 握手看门狗超时，拆掉旧会话（会话号自增）；
 * 4. 退避重试开出新会话（会话号再自增）；
 * 5. 旧事件此时才被处理 —— 它属于已被拆掉的会话，绝不能被当成新会话的 Ready。
 *
 * 为什么布尔标记不够：`handshakeAbandoned` 只覆盖「同一次尝试内」的迟到事件，
 * 而 [ConnectionRepository.connectNow] 开新会话时会把它重置，第 5 步正好在重置之后。
 * 只有「事件自带发出时的会话号 + 仓库比对实时会话号」能分辨第 5 步。
 *
 * 诚实边界：这里验证的是仓库对会话号的受理规则，以及假传输按真实实现的方式自增会话号。
 * 真实 GATT 回调线程被 OS 挂起多久、真实 `gatt.close()` 之后系统是否还会回调，
 * **都没有在真机或 instrumentation 上验证**。
 */
class ConnectionRepositoryLateSessionCallbackTest {

    private val address = "90:F9:00:00:00:01"

    @Test
    fun readyFromTornDownSessionCannotReviveTheNewSession() {
        val f = fixture()
        f.repository.prepareConnection(address)
        f.repository.beginConnection()

        // 旧会话：连接成功后进入服务发现（会话号 = 本次连接开出来的那一个）
        val staleSession = f.transport.sessionId
        assertTrue(staleSession > 0L)
        f.transport.emit(AncsTransportEvent.StateChanged(AncsConnectionState.DiscoveringServices, staleSession))
        assertEquals(AncsConnectionState.DiscoveringServices, f.repository.state.value)

        // 握手超时：拆掉旧会话（会话号自增），进入退避
        f.scheduler.runActive()
        assertEquals(staleSession + 1, f.transport.sessionId)
        assertTrue(f.repository.state.value is AncsConnectionState.WaitingToRetry)

        // 退避到点，开新会话（会话号再自增，至少落后旧会话两个号）
        val sessionAfterTimeout = f.transport.sessionId
        f.scheduler.runActive()
        assertTrue(f.transport.sessionId > sessionAfterTimeout)
        assertEquals(AncsConnectionState.Connecting, f.repository.state.value)

        // 旧会话的 Ready 此刻才被处理：必须被丢弃
        f.transport.emit(AncsTransportEvent.StateChanged(AncsConnectionState.Ready, staleSession))

        assertFalse(
            "迟到 Ready 不得把新会话标成已连接",
            f.repository.state.value == AncsConnectionState.Ready,
        )
        assertEquals(AncsConnectionState.Connecting, f.repository.state.value)
        // 新会话的握手看门狗必须还在（没被迟到事件取消）
        assertEquals(1, f.scheduler.activeCount)
        assertTrue(f.repository.logs.value.any { it.message.contains("Dropped stale transport state") })
    }

    @Test
    fun readyStampedWithTheLiveSessionIsStillAccepted() {
        val f = fixture()
        f.repository.prepareConnection(address)
        f.repository.beginConnection()

        val live = f.transport.sessionId
        f.transport.emit(AncsTransportEvent.StateChanged(AncsConnectionState.DiscoveringServices, live))
        f.transport.emit(AncsTransportEvent.StateChanged(AncsConnectionState.Subscribing, live))
        f.transport.emit(AncsTransportEvent.StateChanged(AncsConnectionState.Ready, live))

        // 复核不能变成过度拦截：当前会话的 Ready 照常受理。
        assertEquals(AncsConnectionState.Ready, f.repository.state.value)
        assertFalse(f.repository.logs.value.any { it.message.contains("Dropped stale transport state") })
    }

    @Test
    fun staleDisconnectedDoesNotReplaceTheBackoffAlreadyScheduled() {
        val f = fixture()
        f.repository.prepareConnection(address)
        f.repository.beginConnection()
        val staleSession = f.transport.sessionId
        f.transport.emit(AncsTransportEvent.StateChanged(AncsConnectionState.DiscoveringServices, staleSession))

        f.scheduler.runActive()
        assertTrue(f.repository.state.value is AncsConnectionState.WaitingToRetry)
        val delayBefore = f.scheduler.activeDelayMillis

        // 旧会话的断线事件迟到：不许再排一次重试、也不许把退避期限改掉
        f.transport.emit(AncsTransportEvent.StateChanged(AncsConnectionState.Disconnected("remote closed"), staleSession))
        assertEquals(delayBefore, f.scheduler.activeDelayMillis)
        assertEquals(1, f.scheduler.activeCount)
        assertTrue(f.repository.state.value is AncsConnectionState.WaitingToRetry)
    }

    @Test
    fun terminalFailureStampedAfterTeardownStillSchedulesTheRetry() {
        val f = fixture()
        f.repository.prepareConnection(address)
        f.repository.beginConnection()
        val live = f.transport.sessionId
        f.transport.emit(AncsTransportEvent.StateChanged(AncsConnectionState.DiscoveringServices, live))

        // 传输层的收尾顺序：先拆会话（号自增），再用拆之后的实时号发终态事件。
        // 若反过来（先发事件、后拆），事件带的是拆之前的旧号，仓库会把它当旧会话事件丢弃，
        // 这条失败就永远排不进重试 —— 界面停在「已连接」、GATT 已关、没有定时器。
        f.transport.close()
        f.transport.emit(
            AncsTransportEvent.StateChanged(AncsConnectionState.Failed("BLE link down"), f.transport.sessionId),
        )

        assertTrue(
            "撤销后带实时号的 Failed 必须被受理",
            f.repository.state.value is AncsConnectionState.WaitingToRetry,
        )
        assertEquals(1, f.scheduler.activeCount)
        assertFalse(f.repository.logs.value.any { it.message.contains("Dropped stale transport state") })
    }

    private fun fixture(): Fixture {
        val transport = SessionAwareTransport()
        val scheduler = FakeRetryScheduler()
        // 仓库在 init 里自行绑定传输监听（ConnectionRepository.kt:149），这里不再重复绑定。
        val repository = ConnectionRepository(
            transport = transport,
            backoff = ReconnectBackoff(random = { 0.0 }),
            retryScheduler = scheduler,
            maxConsecutiveFailures = 24,
        )
        return Fixture(repository, transport, scheduler)
    }

    private data class Fixture(
        val repository: ConnectionRepository,
        val transport: SessionAwareTransport,
        val scheduler: FakeRetryScheduler,
    )

    /**
     * 假传输：模拟 [AncsGattClient] 的会话号规则——**开新会话与拆会话都自增**，
     * 并且 connect() 就是一次「先拆后开」。事件可显式指定发出时的会话号，
     * 用来构造"旧会话事件在新会话开始之后才被处理"。
     */
    private class SessionAwareTransport : AncsTransport {
        private var listener: (AncsTransportEvent) -> Unit = {}

        @Volatile
        var sessionId: Long = 0L
            private set

        override fun setEventListener(listener: (AncsTransportEvent) -> Unit) {
            this.listener = listener
        }

        override fun currentSessionId(): Long = sessionId

        override fun connect(deviceAddress: String): Result<Unit> {
            sessionId += 1
            // 与真实实现一致：Connecting 事件带上刚刚开出来的会话号。
            emit(AncsTransportEvent.StateChanged(AncsConnectionState.Connecting, sessionId))
            return Result.success(Unit)
        }

        override fun close() {
            sessionId += 1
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
    }

    private class Task(val delayMillis: Long, private val action: () -> Unit) {
        var cancelled = false
        var ran = false

        fun run() {
            if (cancelled || ran) return
            ran = true
            action()
        }
    }
}
