package com.shuangqiao.ancsdetector.bluetooth

import com.shuangqiao.ancsdetector.device.PairingVerificationClue
import com.shuangqiao.ancsdetector.device.PairingVerificationClueStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「配对状态需要核对」的仓库层语义（Codex 设计 2026-11-13 + 复审 P1-1～P1-4）。
 *
 * 这里覆盖的是**行为**：进入条件、责任留存、显式恢复出口、代次交错、跨蓝牙关开与跨进程重建。
 * 服务层的 Android 接线（读配对表、注册广播）不在 JVM 覆盖范围，其判定被抽成
 * [PairingVerificationPolicy] 并由 [PairingVerificationPolicyTest] / [PairingVerificationFlowTest]
 * 用序列覆盖。
 */
class ConnectionRepositoryPairingVerificationTest {
    private val address = "AA:BB:CC:DD:EE:FF"
    private val otherAddress = "11:22:33:44:55:66"

    @Test
    fun `pairing record lost switches to needs verification stops timers and keeps target info`() {
        val fixture = fixture()
        fixture.repository.prepareConnection(address)
        fixture.repository.beginConnection()
        // 断线进入退避等待：此刻有 1 个活跃定时器在「空转」。
        fixture.transport.emit(AncsTransportEvent.StateChanged(AncsConnectionState.Disconnected("remote")))
        assertEquals(AncsConnectionState.WaitingToRetry(1, 2_000), fixture.repository.state.value)
        assertEquals(1, fixture.scheduler.activeCount)

        assertTrue(fixture.repository.onPairingRecordLost(address))

        // 定性：终态 + 定时器清零（停止空转）+ 意图保留（目标信息不丢，设计测试①）。
        assertEquals(AncsConnectionState.PairingNeedsVerification, fixture.repository.state.value)
        assertEquals(0, fixture.scheduler.activeCount)
        assertEquals(ConnectionIntent.Connecting(address), fixture.repository.intent.value)
        assertTrue(fixture.transport.calls.contains("close"))
        // 责任同时落盘成线索，供重查与进程重建使用（复审 P1-1/P1-2）。
        assertTrue(fixture.repository.hasPairingVerificationResponsibility(address))
    }

    @Test
    fun `pairing record lost ignores other devices`() {
        val fixture = connectedFixture()

        assertFalse(fixture.repository.onPairingRecordLost(otherAddress))

        assertEquals(AncsConnectionState.Ready, fixture.repository.state.value)
        assertEquals(ConnectionIntent.Active(address), fixture.repository.intent.value)
    }

    @Test
    fun `pairing record lost never overrides explicit user disconnect`() {
        val fixture = connectedFixture()
        fixture.repository.disconnectByUser()

        assertFalse(fixture.repository.onPairingRecordLost(address))

        assertEquals(AncsConnectionState.Disconnected("requested by user"), fixture.repository.state.value)
    }

    @Test
    fun `pairing record lost deferred while unpair window or pending record exists`() {
        val fixture = connectedFixture()

        assertTrue(fixture.repository.beginBondRemoval(address))
        // 编排窗口内（bondRemovalTarget + 未决记录都在）：解绑流程负责收口，BOND_NONE 不抢定性。
        assertFalse(fixture.repository.onPairingRecordLost(address))
        assertEquals(AncsConnectionState.Ready, fixture.repository.state.value)
    }

    @Test
    fun `bluetooth unavailable keeps responsibility instead of forgetting the event`() {
        val fixture = connectedFixture()

        fixture.repository.onBluetoothPowerStateChanged(BluetoothPowerState.Off)

        // 蓝牙关着时配对表读数不可信：暂不可确认，不切换状态（防误报）。
        assertFalse(fixture.repository.onPairingRecordLost(address))
        assertEquals(AncsConnectionState.BluetoothOff, fixture.repository.state.value)
        // 但「欠一次核对」必须留下：否则蓝牙恢复后没有任何入口再检查（复审 P1-1）。
        assertTrue(fixture.repository.hasPairingVerificationResponsibility(address))
    }

    @Test
    fun `duplicate pairing lost events are idempotent`() {
        val fixture = fixture()
        fixture.repository.prepareConnection(address)
        fixture.repository.beginConnection()

        assertTrue(fixture.repository.onPairingRecordLost(address))
        val closeCount = fixture.transport.calls.count { it == "close" }

        assertFalse(fixture.repository.onPairingRecordLost(address))
        assertEquals(closeCount, fixture.transport.calls.count { it == "close" })
        assertEquals(AncsConnectionState.PairingNeedsVerification, fixture.repository.state.value)
    }

    @Test
    fun `ordinary auto connect cannot bypass needs verification`() {
        val fixture = terminalFixture()
        val connectCount = fixture.transport.calls.count { it == "connect" }

        // 自动入口（开机 / 粘性重建 / 界面重试）一律不许绕过核对（复审 P1-3）。
        fixture.repository.beginConnection(userInitiated = false)
        fixture.repository.beginConnection(userInitiated = true)
        fixture.repository.retryNow()

        assertEquals(connectCount, fixture.transport.calls.count { it == "connect" })
        assertEquals(AncsConnectionState.PairingNeedsVerification, fixture.repository.state.value)
    }

    @Test
    fun `resume after verified pairing connects exactly once`() {
        val fixture = terminalFixture()

        assertTrue(fixture.repository.resumeAfterPairingVerified(address))

        assertEquals(AncsConnectionState.Connecting, fixture.repository.state.value)
        assertEquals(address, fixture.transport.lastConnectedAddress)
        val connectCount = fixture.transport.calls.count { it == "connect" }

        // 重复广播 / 重复核对不得开启第二条 GATT（设计测试⑤）。
        assertFalse(fixture.repository.resumeAfterPairingVerified(address))
        assertEquals(connectCount, fixture.transport.calls.count { it == "connect" })
        assertFalse(fixture.repository.hasPairingVerificationResponsibility(address))
    }

    @Test
    fun `resume requires a matching evidence token`() {
        val fixture = terminalFixture()
        val connectsBefore = fixture.transport.calls.count { it == "connect" }
        val staleToken = fixture.repository.pairingEvidenceToken()

        // 读数之后又出现了新证据（例如再次配对）：这份「已核实」不再成立（复审 P1-4）。
        fixture.repository.noteBondedEvidenceObserved(address)
        assertFalse(fixture.repository.resumeAfterPairingVerified(address, staleToken))

        assertEquals(AncsConnectionState.PairingNeedsVerification, fixture.repository.state.value)
        assertEquals(connectsBefore, fixture.transport.calls.count { it == "connect" })
    }

    @Test
    fun `resume never targets another device`() {
        val fixture = terminalFixture()
        val connectsBefore = fixture.transport.calls.count { it == "connect" }

        assertFalse(fixture.repository.resumeAfterPairingVerified(otherAddress))

        assertEquals(AncsConnectionState.PairingNeedsVerification, fixture.repository.state.value)
        assertEquals(connectsBefore, fixture.transport.calls.count { it == "connect" })
    }

    @Test
    fun `stale loss evidence is rejected and responsibility is retained`() {
        val fixture = connectedFixture()
        val staleToken = fixture.repository.pairingEvidenceToken()

        // 读表期间用户完成重新配对（BOND_BONDED 被应用），旧的「缺失」结果随后才到。
        fixture.repository.noteBondedEvidenceObserved(address)
        assertFalse(fixture.repository.onPairingRecordLost(address, staleToken))

        // 不得把已经修好的设备钉在核对态里；但责任要留着等下一次可靠读数（复审 P1-4）。
        assertEquals(AncsConnectionState.Ready, fixture.repository.state.value)
        assertTrue(fixture.repository.hasPairingVerificationResponsibility(address))
    }

    @Test
    fun `bluetooth off then on keeps verification instead of blind retry`() {
        val fixture = terminalFixture()

        fixture.repository.onBluetoothPowerStateChanged(BluetoothPowerState.Off)
        assertEquals(AncsConnectionState.BluetoothOff, fixture.repository.state.value)

        fixture.repository.onBluetoothPowerStateChanged(BluetoothPowerState.On)

        // 关开蓝牙不能让「已知需要核对」退化成「重新开始连一次」（复审 P1-2）。
        assertEquals(AncsConnectionState.PairingNeedsVerification, fixture.repository.state.value)
        assertEquals(0, fixture.scheduler.activeCount)
    }

    @Test
    fun `process rebuild restores clue and refuses to blind connect`() {
        val store = FakeVerificationStore()
        // 第一个进程：判缺失，线索落盘。
        val first = fixture(verificationStore = store)
        first.repository.prepareConnection(address)
        first.repository.beginConnection()
        assertTrue(first.repository.onPairingRecordLost(address))
        assertTrue(store.records.any { it.address == address })

        // 第二个进程：新仓库 + 同一份存储（模拟进程被回收后重建），代次重新锚定。
        val second = fixture(verificationStore = store)
        assertEquals(1, second.repository.restorePairingVerificationClues())

        assertTrue(second.repository.restoreRememberedConnection(address))

        // 有未核实线索时不得直接 Connecting（复审 P1-2 的核心缺口）。
        assertEquals(AncsConnectionState.PairingNeedsVerification, second.repository.state.value)
        assertEquals(0, second.transport.calls.count { it == "connect" })
    }

    @Test
    fun `needs verification is terminal with user facing label`() {
        val state = AncsConnectionState.PairingNeedsVerification

        assertTrue(state.isTerminal)
        assertEquals("iPhone 配对状态需要核对", state.label)
    }

    // ===== Codex 复审 P1-3：写盘失败只记日志、不能谎称责任已跨重建保留 =====
    // 以下均为 JVM 假后端；真实 Framework SharedPreferences 落盘语义未在此验证（见类注释）。

    @Test
    fun `persist failure is observable and responsibility stays in memory`() {
        val store = FailingWriteStore(FailingWriteStore.Mode.ReturnFalse)
        val fixture = fixture(verificationStore = store)
        fixture.repository.prepareConnection(address)
        fixture.repository.beginConnection()
        assertTrue(fixture.repository.onPairingRecordLost(address))
        // 写盘失败：责任仍在内存（当前进程仍按有线索处理），但不得谎称已可靠落盘。
        assertTrue(fixture.repository.hasPairingVerificationResponsibility(address))
        assertTrue(fixture.repository.pairingVerificationPersistFailed)
    }

    @Test
    fun `persist throw keeps responsibility and flags failure`() {
        val store = FailingWriteStore(FailingWriteStore.Mode.Throw)
        val fixture = fixture(verificationStore = store)
        fixture.repository.prepareConnection(address)
        fixture.repository.beginConnection()
        // 写抛异常不得冒泡到广播处理：责任留在内存，标志置位。
        assertTrue(fixture.repository.onPairingRecordLost(address))
        assertTrue(fixture.repository.hasPairingVerificationResponsibility(address))
        assertTrue(fixture.repository.pairingVerificationPersistFailed)
    }

    @Test
    fun `restore read failure is observable and does not claim recovery`() {
        val store = FailingReadStore()
        val fixture = fixture(verificationStore = store)
        val restored = fixture.repository.restorePairingVerificationClues()
        assertEquals(0, restored)
        // 读失败必须显式降级：不得静默宣称「责任已跨重建恢复」。
        assertTrue(fixture.repository.pairingVerificationRestoreFailed)
        assertFalse(fixture.repository.hasPairingVerificationResponsibility(address))
    }

    @Test
    fun `restore read failure blocks prepare and begin until pairing is verified`() {
        val fixture = fixture(verificationStore = FailingReadStore())
        assertEquals(0, fixture.repository.restorePairingVerificationClues())
        assertTrue(fixture.repository.pairingVerificationRestoreFailed)

        fixture.repository.prepareConnection(address)
        fixture.repository.beginConnection(userInitiated = false)

        assertEquals(AncsConnectionState.PairingNeedsVerification, fixture.repository.state.value)
        assertEquals(0, fixture.transport.calls.count { it == "connect" })
    }

    @Test
    fun `reliable verification clears restore failure and resumes exactly once`() {
        val fixture = fixture(verificationStore = FailingReadStore())
        assertEquals(0, fixture.repository.restorePairingVerificationClues())
        fixture.repository.prepareConnection(address)
        val token = fixture.repository.pairingEvidenceToken()

        assertTrue(fixture.repository.resumeAfterPairingVerified(address, token))
        assertFalse(fixture.repository.pairingVerificationRestoreFailed)
        assertEquals(1, fixture.transport.calls.count { it == "connect" })
        assertFalse(fixture.repository.resumeAfterPairingVerified(address, fixture.repository.pairingEvidenceToken()))
        assertEquals(1, fixture.transport.calls.count { it == "connect" })
    }
    @Test
    fun `failed persist means rebuild finds nothing and does not claim recovery`() {
        val store = FailingWriteStore(FailingWriteStore.Mode.ReturnFalse)
        val first = fixture(verificationStore = store)
        first.repository.prepareConnection(address)
        first.repository.beginConnection()
        assertTrue(first.repository.onPairingRecordLost(address))
        assertTrue(first.repository.pairingVerificationPersistFailed)

        // 进程重建：新仓库读同一份（空）存储——写失败意味着磁盘上没有线索可恢复。
        val second = fixture(verificationStore = store)
        assertEquals(0, second.repository.restorePairingVerificationClues())
        assertFalse(second.repository.hasPairingVerificationResponsibility(address))
    }

    private fun terminalFixture(): Fixture {
        val fixture = fixture()
        fixture.repository.prepareConnection(address)
        fixture.repository.beginConnection()
        assertTrue(fixture.repository.onPairingRecordLost(address))
        return fixture
    }

    private fun connectedFixture(): Fixture = fixture().also { fixture ->
        fixture.repository.prepareConnection(address)
        fixture.repository.beginConnection()
        fixture.transport.emit(AncsTransportEvent.StateChanged(AncsConnectionState.Ready))
    }

    private fun fixture(verificationStore: PairingVerificationClueStore? = null): Fixture {
        val transport = FakeTransport()
        val scheduler = FakeRetryScheduler()
        val backoff = ReconnectBackoff(random = { 0.0 })
        return Fixture(
            repository = ConnectionRepository(
                transport = transport,
                backoff = backoff,
                retryScheduler = scheduler,
                verificationStore = verificationStore,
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

    /** 模拟真实偏好文件：跨 repository 实例共享同一份数据。 */
    private class FakeVerificationStore : PairingVerificationClueStore {
        var records: List<PairingVerificationClue> = emptyList()
            private set
        var writes = 0
            private set

        override fun read(): List<PairingVerificationClue> = records

        override fun write(records: List<PairingVerificationClue>): Boolean {
            writes += 1
            this.records = records
            return true
        }
    }

    /** 写盘失败注入：用于验证「写失败不得谎称责任已落盘」（Codex 复审 P1-3）。 */
    private class FailingWriteStore(private val mode: Mode) : PairingVerificationClueStore {
        enum class Mode { ReturnFalse, Throw }

        override fun read(): List<PairingVerificationClue> = emptyList()

        override fun write(records: List<PairingVerificationClue>): Boolean {
            if (mode == Mode.Throw) throw IllegalStateException("disk unavailable")
            return false
        }
    }

    /** 读盘失败注入：用于验证「读异常必须显式降级、不得谎称已恢复」（Codex 复审 P1-3）。 */
    private class FailingReadStore : PairingVerificationClueStore {
        override fun read(): List<PairingVerificationClue> = throw IllegalStateException("disk unavailable")

        override fun write(records: List<PairingVerificationClue>): Boolean = true
    }

    private class FakeTransport : AncsTransport {
        private var listener: (AncsTransportEvent) -> Unit = {}
        val calls = mutableListOf<String>()
        var lastConnectedAddress: String? = null

        override fun setEventListener(listener: (AncsTransportEvent) -> Unit) {
            this.listener = listener
        }

        override fun connect(deviceAddress: String): Result<Unit> {
            calls += "connect"
            lastConnectedAddress = deviceAddress
            return Result.success(Unit)
        }

        override fun connectWhenAvailable(deviceAddress: String): Result<Boolean> {
            calls += "system-wait"
            lastConnectedAddress = deviceAddress
            return Result.success(false)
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

        override fun schedule(delayMillis: Long, action: () -> Unit): RetryHandle {
            val task = Task(delayMillis, action)
            tasks += task
            return RetryHandle { task.cancelled = true }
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
