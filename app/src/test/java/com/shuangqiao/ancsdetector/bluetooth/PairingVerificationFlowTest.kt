package com.shuangqiao.ancsdetector.bluetooth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「广播 → 读数 → 定性 → 恢复」的**序列**行为测试。
 *
 * 走的是生产同一段映射代码（[PairingVerificationReconciler] + [RepositoryPairingVerificationActions]），
 * 只是把 Android 的配对表读取换成显式传参——因此覆盖的是服务侧真实的判定与动作顺序，
 * 而不是源码字符串断言。仍属 JVM 模拟：真实 Framework 的广播时序与 `bondedDevices`
 * 语义未在此验证（真机受控验证另行进行）。
 */
class PairingVerificationFlowTest {
    private val address = "AA:BB:CC:DD:EE:FF"
    private val otherAddress = "11:22:33:44:55:66"

    @Test
    fun `closed loop from bond none broadcast to recovery`() {
        val h = harness()
        h.repository.prepareConnection(address)
        h.repository.beginConnection()
        val initialConnects = h.connectCount()

        // ① 系统广播 BOND_NONE，但此刻配对表读不出来：只留责任，不定性（复审 P1-1）。
        assertTrue(h.repository.noteBondNoneObserved(address))
        assertTrue(h.read(BondTargetLookup.UNREADABLE, tableEmpty = false))
        assertEquals(AncsConnectionState.Connecting, h.repository.state.value)
        assertTrue(h.repository.hasPairingVerificationResponsibility(address))

        // ② 有界重查：读到空表，且有 BOND_NONE 佐证 → 两条证据成立，进入核对终态。
        assertTrue(h.read(BondTargetLookup.UNREADABLE, tableEmpty = true))
        assertEquals(AncsConnectionState.PairingNeedsVerification, h.repository.state.value)

        // ③ 用户重新配对（BOND_BONDED）后重读：目标回来了 → 恰好恢复一次，责任收口。
        h.repository.noteBondedEvidenceObserved(address)
        assertFalse(h.read(BondTargetLookup.FOUND, tableEmpty = false))

        assertEquals(AncsConnectionState.Connecting, h.repository.state.value)
        assertEquals(initialConnects + 1, h.connectCount())
        assertFalse(h.repository.hasPairingVerificationResponsibility(address))
    }

    @Test
    fun `read miss followed by re-pair never pins the device in verification`() {
        val h = harness()
        h.repository.prepareConnection(address)
        h.repository.beginConnection()
        h.transport.emit(AncsTransportEvent.StateChanged(AncsConnectionState.Ready))
        val baselineConnects = h.connectCount()

        assertTrue(h.repository.noteBondNoneObserved(address))
        assertTrue(h.read(BondTargetLookup.UNREADABLE, tableEmpty = false))

        // 服务开始读表时取号……
        val tokenBeforeRead = h.repository.pairingEvidenceToken()
        // ……读表期间用户完成重新配对，BOND_BONDED 先被应用……
        h.repository.noteBondedEvidenceObserved(address)
        // ……旧的「缺失」结果随后才到：必须拒绝，不能把已修好的设备钉住（复审 P1-4）。
        assertTrue(h.read(BondTargetLookup.MISSING, tableEmpty = false, token = tokenBeforeRead))
        assertEquals(AncsConnectionState.Ready, h.repository.state.value)
        assertTrue(h.repository.hasPairingVerificationResponsibility(address))

        // 下一次重新读数：目标仍在 → 责任收口，会话健康则不多开 GATT。
        assertFalse(h.read(BondTargetLookup.FOUND, tableEmpty = false))
        assertEquals(AncsConnectionState.Ready, h.repository.state.value)
        assertEquals(baselineConnects, h.connectCount())
        assertFalse(h.repository.hasPairingVerificationResponsibility(address))
    }

    @Test
    fun `duplicate bonded broadcasts resume only once`() {
        val h = terminalHarness()
        val baselineConnects = h.connectCount()

        h.repository.noteBondedEvidenceObserved(address)
        assertFalse(h.read(BondTargetLookup.FOUND, tableEmpty = false))
        assertEquals(baselineConnects + 1, h.connectCount())

        // 重复广播：已无责任，什么都不做，也不再开第二条 GATT。
        h.repository.noteBondedEvidenceObserved(address)
        assertFalse(h.read(BondTargetLookup.FOUND, tableEmpty = false))
        assertEquals(baselineConnects + 1, h.connectCount())
    }

    @Test
    fun `user pause wins over any later verified read`() {
        val h = terminalHarness()
        h.repository.disconnectByUser()
        val baselineConnects = h.connectCount()

        assertFalse(h.read(BondTargetLookup.FOUND, tableEmpty = false))

        assertEquals(AncsConnectionState.Disconnected("requested by user"), h.repository.state.value)
        assertEquals(baselineConnects, h.connectCount())
        assertFalse(h.repository.hasPairingVerificationResponsibility(address))
    }

    @Test
    fun `another device evidence does not consume the clue`() {
        val h = terminalHarness()

        // 别的设备配对回来，不能替我们的 iPhone 作废核对责任。
        h.repository.noteBondedEvidenceObserved(otherAddress)
        assertTrue(h.repository.hasPairingVerificationResponsibility(address))
        assertEquals(AncsConnectionState.PairingNeedsVerification, h.repository.state.value)
    }

    @Test
    fun `stale found reading after bond none does not resume or clear responsibility`() {
        val h = harness()
        h.repository.prepareConnection(address)
        h.repository.beginConnection()
        val initialConnects = h.connectCount()
        // 服务「读表前取号」拿到旧代次（假装读到 FOUND，结果尚未应用）。
        val tokenBeforeRead = h.repository.pairingEvidenceToken()
        // 同目标的新 BOND_NONE 到达：登记线索并推进代次（修复后）。
        assertTrue(h.repository.noteBondNoneObserved(address))
        assertTrue(h.repository.hasPairingVerificationResponsibility(address))
        // 旧的「目标仍在」结果晚到，带着旧代次：必须被拒绝，不能把已观察到 NONE 的设备接回。
        h.read(BondTargetLookup.FOUND, tableEmpty = false, token = tokenBeforeRead)
        // 断言：不清新责任、不发起 GATT（Codex 复审 P1-1）。
        assertTrue(h.repository.hasPairingVerificationResponsibility(address))
        assertEquals(initialConnects, h.connectCount())
    }

    @Test
    fun `other device bond none does not invalidate current target readings`() {
        val h = harness()
        h.repository.prepareConnection(address)
        h.repository.beginConnection()
        // 当前 iPhone 已有核对责任，记录此刻代次。
        assertTrue(h.repository.noteBondNoneObserved(address))
        val token = h.repository.pairingEvidenceToken()
        // 另一设备广播 BOND_NONE：不得影响 iPhone 的读数代次或线索（Codex 复审 P1-1）。
        assertFalse(h.repository.noteBondNoneObserved(otherAddress))
        assertEquals(token, h.repository.pairingEvidenceToken())
        assertTrue(h.repository.hasPairingVerificationResponsibility(address))
    }

    private fun terminalHarness(): Harness {
        val h = harness()
        h.repository.prepareConnection(address)
        h.repository.beginConnection()
        assertTrue(h.repository.noteBondNoneObserved(address))
        assertTrue(h.read(BondTargetLookup.MISSING, tableEmpty = false))
        assertEquals(AncsConnectionState.PairingNeedsVerification, h.repository.state.value)
        return h
    }

    private fun harness(): Harness {
        val transport = FakeTransport()
        val repository = ConnectionRepository(
            transport = transport,
            backoff = ReconnectBackoff(random = { 0.0 }),
            retryScheduler = FakeRetryScheduler(),
        )
        return Harness(
            repository = repository,
            transport = transport,
            actions = RepositoryPairingVerificationActions(repository),
        )
    }

    private class Harness(
        val repository: ConnectionRepository,
        val transport: FakeTransport,
        val actions: RepositoryPairingVerificationActions,
    ) {
        fun connectCount(): Int = transport.calls.count { it == "connect" }

        /** 模拟服务的一次读表 + 判定；[token] 缺省为「此刻取号」。 */
        fun read(
            reading: BondTargetLookup,
            tableEmpty: Boolean,
            token: Long = repository.pairingEvidenceToken(),
        ): Boolean = PairingVerificationReconciler.onBondTableRead(
            deviceAddress = transport.targetAddress,
            observedToken = token,
            reading = reading,
            tableEmpty = tableEmpty,
            actions = actions,
        )
    }

    private class FakeTransport : AncsTransport {
        private var listener: (AncsTransportEvent) -> Unit = {}
        val calls = mutableListOf<String>()
        val targetAddress = ADDRESS

        override fun setEventListener(listener: (AncsTransportEvent) -> Unit) {
            this.listener = listener
        }

        override fun connect(deviceAddress: String): Result<Unit> {
            calls += "connect"
            return Result.success(Unit)
        }

        override fun connectWhenAvailable(deviceAddress: String): Result<Boolean> {
            calls += "system-wait"
            return Result.success(false)
        }

        override fun close() {
            calls += "close"
        }

        fun emit(event: AncsTransportEvent) {
            listener(event)
        }

        private companion object {
            const val ADDRESS = "AA:BB:CC:DD:EE:FF"
        }
    }

    private class FakeRetryScheduler : RetryScheduler {
        override fun schedule(delayMillis: Long, action: () -> Unit): RetryHandle = RetryHandle {}
    }
}
