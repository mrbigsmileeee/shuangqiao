package com.shuangqiao.ancsdetector.bluetooth

import com.shuangqiao.ancsdetector.device.ConnectionIntentStore
import com.shuangqiao.ancsdetector.device.PendingBondCertainty
import com.shuangqiao.ancsdetector.device.PendingBondRemoval
import com.shuangqiao.ancsdetector.device.PendingBondRemovalStore
import com.shuangqiao.ancsdetector.device.PendingBondResolution
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * fix7 P1-3：进程被回收后，待核对解绑记录与「欠下的一次重连」必须能跨进程重建。
 *
 * 全部为 JVM 模拟：这里用「新起一个 repository 实例 + 同一份假存储」代表进程重建，
 * 不涉及真实安装/重启，真机未复现。
 */
class ConnectionRepositoryBondPersistenceTest {
    private val address = "AA:BB:CC:DD:EE:FF"
    private val other = "11:22:33:44:55:66"

    private class FakeIntentStore : ConnectionIntentStore {
        var wanted = true
        var paused = false

        override fun isAutoConnectWanted(): Boolean = wanted
        override fun isPausedByUser(): Boolean = paused
        override fun setPausedByUser(paused: Boolean) {
            this.paused = paused
        }
    }

    /** 模拟真实偏好文件：跨 repository 实例共享同一份数据。 */
    private class FakePendingStore(
        /** 注入写盘失败，用来验证「没有可靠恢复记录时不得继续解绑」（fix9 P1-4）。 */
        private val writesSucceed: Boolean = true,
    ) : PendingBondRemovalStore {
        var records: List<PendingBondRemoval> = emptyList()
        var writes = 0
            private set

        override fun read(): List<PendingBondRemoval> = records

        override fun write(records: List<PendingBondRemoval>): Boolean {
            writes += 1
            if (!writesSucceed) return false
            this.records = records
            return true
        }
    }

    private class FakeTransport : AncsTransport {
        val calls = mutableListOf<String>()
        private var listener: (AncsTransportEvent) -> Unit = {}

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

        fun emit(state: AncsConnectionState) {
            listener(AncsTransportEvent.StateChanged(state))
        }
    }

    private class FakeScheduler : RetryScheduler {
        var schedules = 0
            private set
        private val pending = mutableListOf<() -> Unit>()

        override fun schedule(delayMillis: Long, action: () -> Unit): RetryHandle {
            schedules += 1
            val entry = { action() }
            pending += entry
            return RetryHandle { pending.remove(entry) }
        }

        fun runPending() {
            val ready = pending.toList()
            pending.clear()
            ready.forEach { it() }
        }
    }

    private data class Process(
        val repository: ConnectionRepository,
        val intentStore: FakeIntentStore,
        val transport: FakeTransport,
        val scheduler: FakeScheduler,
    )

    /** 每个 Process 都代表一次「新的进程」：内存态全新，只有存储是共享的。 */
    private fun newProcess(
        pendingStore: FakePendingStore,
        intentStore: FakeIntentStore,
        /** 可控时钟：用来验证「广播被错过时不会永久卡住」（fix9 P1-2）。 */
        clock: () -> Long = System::currentTimeMillis,
        confirmTimeoutMillis: Long = 60_000L,
    ): Process {
        val transport = FakeTransport()
        val scheduler = FakeScheduler()
        return Process(
            repository = ConnectionRepository(
                transport = transport,
                backoff = ReconnectBackoff(random = { 0.0 }),
                retryScheduler = scheduler,
                intentStore = intentStore,
                pendingStore = pendingStore,
                nowMillis = clock,
                bondRemovalConfirmTimeoutMillis = confirmTimeoutMillis,
            ),
            intentStore = intentStore,
            transport = transport,
            scheduler = scheduler,
        )
    }

    @Test
    fun `a deferred debt is written to disk as soon as the window ends unsettled`() {
        val store = FakePendingStore()
        val intent = FakeIntentStore()
        val first = newProcess(store, intent)

        first.repository.prepareConnection(address)
        first.transport.emit(AncsConnectionState.Ready)
        first.repository.beginBondRemoval(address)
        first.transport.emit(AncsConnectionState.Disconnected("bond removal"))
        first.repository.endBondRemoval(resumeDeferredReconnect = false)

        // 落盘的不是「有没有开过窗口」，而是「还欠一次重连」。
        val persisted = store.records.single()
        assertEquals(address, persisted.address)
        assertTrue(persisted.deferredReconnect)
    }

    @Test
    fun `a settled removal leaves nothing on disk`() {
        val store = FakePendingStore()
        val intent = FakeIntentStore()
        val first = newProcess(store, intent)

        first.repository.prepareConnection(address)
        first.transport.emit(AncsConnectionState.Ready)
        first.repository.beginBondRemoval(address)
        first.repository.endBondRemoval(resumeDeferredReconnect = true)

        assertTrue(store.records.isEmpty())
    }

    @Test
    fun `a new process restores the debt and reconnects exactly once when still bonded`() {
        val store = FakePendingStore()
        val intent = FakeIntentStore()

        // 进程 1：窗口未定论就被回收，磁盘上留下一条带欠账的记录。
        newProcess(store, intent).apply {
            repository.prepareConnection(address)
            transport.emit(AncsConnectionState.Ready)
            repository.beginBondRemoval(address)
            transport.emit(AncsConnectionState.Disconnected("bond removal"))
            repository.endBondRemoval(resumeDeferredReconnect = false)
        }
        assertTrue(store.records.single().deferredReconnect)

        // 进程 2：内存全空，只有存储可用。
        val second = newProcess(store, intent)
        assertEquals(1, second.repository.restorePendingBondRemovals())
        assertEquals(listOf(address), second.repository.pendingBondRemovalAddresses())

        // 启动路径：先恢复记忆设备（不改变意愿代次），再核对系统配对状态。
        assertTrue(second.repository.restoreRememberedConnection(address))
        val before = second.scheduler.schedules

        val resolution = second.repository.resolvePendingBondRemoval(address, stillBonded = true)

        assertEquals(PendingBondResolution.RESTORED, resolution)
        assertEquals(before + 1, second.scheduler.schedules)
        // 记录已消费并同步落盘，不会在下次进程重建时再补一次。
        assertNull(second.repository.pendingBondRemovalAddress())
        assertTrue(store.records.isEmpty())

        // 到点真正发起连接：整条链路恰好一次。
        second.scheduler.runPending()
        assertEquals(1, second.transport.calls.count { it == "connect" })
    }

    @Test
    fun `a restored record does not resurrect a connection the user paused`() {
        val store = FakePendingStore()
        val intent = FakeIntentStore()

        newProcess(store, intent).apply {
            repository.prepareConnection(address)
            transport.emit(AncsConnectionState.Ready)
            repository.beginBondRemoval(address)
            transport.emit(AncsConnectionState.Disconnected("bond removal"))
            repository.endBondRemoval(resumeDeferredReconnect = false)
        }

        // 用户在进程重启前主动断开：这是持久化意愿，跨进程依然有效。
        intent.paused = true

        val second = newProcess(store, intent)
        assertEquals(1, second.repository.restorePendingBondRemovals())
        // 启动协调在暂停时不会恢复设备，意图保持 Idle。
        assertFalse(second.repository.restoreRememberedConnection(address))
        val before = second.scheduler.schedules

        val resolution = second.repository.resolvePendingBondRemoval(address, stillBonded = true)

        assertEquals(PendingBondResolution.SKIPPED_NO_INTENT, resolution)
        assertEquals(before, second.scheduler.schedules)
        assertNull(second.repository.pendingBondRemovalAddress())
        assertTrue(store.records.isEmpty())
    }

    @Test
    fun `a restored record is consumed when the system says the pairing is gone`() {
        val store = FakePendingStore()
        val intent = FakeIntentStore()

        newProcess(store, intent).apply {
            repository.prepareConnection(address)
            transport.emit(AncsConnectionState.Ready)
            repository.beginBondRemoval(address)
            transport.emit(AncsConnectionState.Disconnected("bond removal"))
            repository.endBondRemoval(resumeDeferredReconnect = false)
        }

        val second = newProcess(store, intent)
        second.repository.restorePendingBondRemovals()
        second.repository.restoreRememberedConnection(address)
        val before = second.scheduler.schedules

        val resolution = second.repository.resolvePendingBondRemoval(
            address,
            stillBonded = false,
            bondNoneObserved = true,
        )

        assertEquals(PendingBondResolution.REMOVED, resolution)
        assertEquals(before, second.scheduler.schedules)
        assertEquals(ConnectionIntent.Idle, second.repository.intent.value)
        assertTrue(store.records.isEmpty())
    }

    @Test
    fun `a restored record never reuses a stale in-process wish generation`() {
        // 落盘的记录读回后必须以当前代次重新锚定；此后用户改意愿，旧记录立即失效，
        // 绝不能拿上个进程的代次去覆盖新意愿。
        val store = FakePendingStore()
        val intent = FakeIntentStore()

        newProcess(store, intent).apply {
            repository.prepareConnection(address)
            transport.emit(AncsConnectionState.Ready)
            repository.beginBondRemoval(address)
            transport.emit(AncsConnectionState.Disconnected("bond removal"))
            repository.endBondRemoval(resumeDeferredReconnect = false)
        }

        val second = newProcess(store, intent)
        second.repository.restorePendingBondRemovals()
        second.repository.restoreRememberedConnection(address)
        // 用户在重启后主动断开：意愿代次 +1。
        second.repository.disconnectByUser()
        val before = second.scheduler.schedules

        val resolution = second.repository.resolvePendingBondRemoval(address, stillBonded = true)

        assertEquals(PendingBondResolution.SKIPPED_STALE_WISH, resolution)
        assertEquals(before, second.scheduler.schedules)
        assertEquals(ConnectionIntent.DisconnectedByUser, second.repository.intent.value)
    }

    @Test
    fun `restoring twice does not duplicate records or overwrite newer evidence`() {
        val store = FakePendingStore()
        val intent = FakeIntentStore()

        newProcess(store, intent).apply {
            repository.prepareConnection(address)
            transport.emit(AncsConnectionState.Ready)
            repository.beginBondRemoval(address)
            transport.emit(AncsConnectionState.Disconnected("bond removal"))
            repository.endBondRemoval(resumeDeferredReconnect = false)
        }

        val second = newProcess(store, intent)
        assertEquals(1, second.repository.restorePendingBondRemovals())
        assertEquals(0, second.repository.restorePendingBondRemovals())
        assertEquals(1, second.repository.pendingBondRemovalAddresses().size)
    }

    @Test
    fun `a restored debt for another device never reconnects the current one`() {
        // 逐条核对多台设备时，B 的欠账不能让 A 的连接被重建一次（fix7 P1-1）。
        val store = FakePendingStore()
        store.records = listOf(PendingBondRemoval(other, wishVersion = 0L, deferredReconnect = true))
        val intent = FakeIntentStore()
        val process = newProcess(store, intent)
        process.repository.restorePendingBondRemovals()
        process.repository.restoreRememberedConnection(address)
        val before = process.scheduler.schedules

        val resolution = process.repository.resolvePendingBondRemoval(other, stillBonded = true)

        assertEquals(PendingBondResolution.SKIPPED_OTHER_DEVICE, resolution)
        assertEquals(before, process.scheduler.schedules)
        assertTrue(store.records.isEmpty())
    }

    // ---- fix8：启动入口 / 继承欠账 / 矛盾证据 / 窗口内被杀 ----

    /** 造出「进程 1 在解绑窗口内断线后被杀」的磁盘态，供后续用例复用。 */
    private fun leavingPendingAfterWindowDeath(store: FakePendingStore, intent: FakeIntentStore) {
        newProcess(store, intent).apply {
            repository.prepareConnection(address)
            transport.emit(AncsConnectionState.Ready)
            repository.beginBondRemoval(address)
            transport.emit(AncsConnectionState.Disconnected("bond removal"))
            repository.endBondRemoval(resumeDeferredReconnect = false)
        }
    }

    @Test
    fun `a cold start never auto connects while the pending removal is unresolved`() {
        // fix8 P1-1：冷启动这条链路不经过定时器守卫，必须自己拦住，
        // 否则配对状态还没确认就发起 GATT，等于把未闭环的解绑当成已解决。
        val store = FakePendingStore()
        val intent = FakeIntentStore()
        leavingPendingAfterWindowDeath(store, intent)

        val second = newProcess(store, intent)
        second.repository.restorePendingBondRemovals()
        second.repository.restoreRememberedConnection(address)

        // 服务启动：核对拿不到结论（配对列表读不到），随后照旧走自动连接入口。
        second.repository.beginConnection()

        assertEquals(0, second.transport.calls.count { it == "connect" })
        assertEquals(address, second.repository.pendingBondRemovalAddress())

        // 之后可靠「仍配对」证据到来：恰好恢复一次。
        assertEquals(
            PendingBondResolution.RESTORED,
            second.repository.resolvePendingBondRemoval(address, stillBonded = true),
        )
        second.scheduler.runPending()
        assertEquals(1, second.transport.calls.count { it == "connect" })
    }

    @Test
    fun `an explicit user connect is not blocked by an unresolved pending removal`() {
        // 自动恢复要拦，用户明确点「连接」是新意愿，不能被拦（fix8 P1-1 的分界）。
        val store = FakePendingStore()
        val intent = FakeIntentStore()
        leavingPendingAfterWindowDeath(store, intent)

        val second = newProcess(store, intent)
        second.repository.restorePendingBondRemovals()
        second.repository.restoreRememberedConnection(address)

        second.repository.beginConnection(userInitiated = true)

        assertEquals(1, second.transport.calls.count { it == "connect" })
    }

    @Test
    fun `a contradicted record survives a restart and still refuses weak removal evidence`() {
        // fix8 P1-3 / fix9 P1-2：矛盾结论要跨进程保留，服务重建后读到同一份「列表里没有它」不得签收成功。
        val store = FakePendingStore()
        val intent = FakeIntentStore()
        leavingPendingAfterWindowDeath(store, intent)
        assertEquals(PendingBondCertainty.CONTRADICTED, store.records.single().certainty)

        val second = newProcess(store, intent)
        second.repository.restorePendingBondRemovals()
        second.repository.restoreRememberedConnection(address)

        assertEquals(
            PendingBondResolution.PENDING_CONFLICT,
            second.repository.resolvePendingBondRemoval(address, stillBonded = false),
        )
        assertEquals(address, second.repository.pendingBondRemovalAddress())

        assertEquals(
            PendingBondResolution.REMOVED,
            second.repository.resolvePendingBondRemoval(
                address,
                stillBonded = false,
                bondNoneObserved = true,
            ),
        )
        assertTrue(store.records.isEmpty())
    }

    @Test
    fun `a debt incurred inside the window is already on disk before the window ends`() {
        // fix8 P1-4：欠账原来要等 endBondRemoval 才合并写盘；进程在「断线之后、窗口结束之前」
        // 被杀就丢了。现在断线当场落盘，新进程只凭磁盘记录也能补回。
        val store = FakePendingStore()
        val intent = FakeIntentStore()
        val first = newProcess(store, intent)
        first.repository.prepareConnection(address)
        first.transport.emit(AncsConnectionState.Ready)
        first.repository.beginBondRemoval(address)
        first.transport.emit(AncsConnectionState.Disconnected("bond removal"))

        // 关键：还没调用 endBondRemoval，进程就被杀了。
        assertTrue(store.records.single().deferredReconnect)

        val second = newProcess(store, intent)
        second.repository.restorePendingBondRemovals()
        second.repository.restoreRememberedConnection(address)

        assertEquals(
            PendingBondResolution.RESTORED,
            second.repository.resolvePendingBondRemoval(address, stillBonded = true),
        )
        second.scheduler.runPending()
        assertEquals(1, second.transport.calls.count { it == "connect" })
    }

    // ---- fix9 P1-2 / P1-4：两种不确定分开收口、期限、写盘失败 ----

    /** 造出「系统已接受解绑、但结论未稳定（AWAITING）」的磁盘态。 */
    private fun leavingAwaitingPending(
        store: FakePendingStore,
        intent: FakeIntentStore,
        clock: () -> Long,
    ) {
        newProcess(store, intent, clock).apply {
            repository.prepareConnection(address)
            transport.emit(AncsConnectionState.Ready)
            repository.beginBondRemoval(address)
            transport.emit(AncsConnectionState.Disconnected("bond removal"))
            repository.endBondRemoval(
                resumeDeferredReconnect = false,
                stillBonded = true,
                unsettled = PendingBondCertainty.AWAITING,
            )
        }
    }

    @Test
    fun `being still bonded cannot settle an accepted but unfinished removal`() {
        // fix9 P1-2：系统已接受解绑（窗口超时），此刻「仍在列表里」不能证明解绑没发生。
        // 据此收口就会抢先重连，并让那条待核对记录永远消失。
        var clock = 1_000L
        val store = FakePendingStore()
        val intent = FakeIntentStore()
        leavingAwaitingPending(store, intent) { clock }
        assertEquals(PendingBondCertainty.AWAITING, store.records.single().certainty)

        val second = newProcess(store, intent, clock = { clock })
        second.repository.restorePendingBondRemovals()
        second.repository.restoreRememberedConnection(address)
        val before = second.scheduler.schedules

        clock += 3_000L
        assertEquals(
            PendingBondResolution.PENDING_IN_FLIGHT,
            second.repository.resolvePendingBondRemoval(address, stillBonded = true),
        )
        assertEquals(before, second.scheduler.schedules)
        assertEquals(address, second.repository.pendingBondRemovalAddress())
        assertTrue(store.records.single().deferredReconnect)

        // 稍后系统真的删完了：只有 BOND_NONE 才收口，且绝不补重连（设备已经没了）。
        clock += 1_000L
        assertEquals(
            PendingBondResolution.REMOVED,
            second.repository.resolvePendingBondRemoval(
                address,
                stillBonded = false,
                bondNoneObserved = true,
            ),
        )
        assertEquals(before, second.scheduler.schedules)
        assertTrue(store.records.isEmpty())
    }

    @Test
    fun `a missed broadcast cannot strand an awaiting record forever`() {
        // fix9 P1-2：BOND_NONE 广播可能被系统合并，或在服务没活着时到达而永久错过。
        // 只等广播就会把用户永久卡在「未确认」（漏连 + 界面无法收口），所以必须有界期限。
        var clock = 1_000L
        val store = FakePendingStore()
        val intent = FakeIntentStore()
        leavingAwaitingPending(store, intent) { clock }

        val second = newProcess(store, intent, clock = { clock }, confirmTimeoutMillis = 60_000L)
        second.repository.restorePendingBondRemovals()
        second.repository.restoreRememberedConnection(address)

        // 期限内：维持未定，不提前收口。
        clock += 36_000L
        assertEquals(
            PendingBondResolution.PENDING_IN_FLIGHT,
            second.repository.resolvePendingBondRemoval(address, stillBonded = true),
        )
        assertEquals(address, second.repository.pendingBondRemovalAddress())

        // 超过期限：按当时可靠读数（仍配对）收口，并补回窗口内欠下的那一次重连。
        clock += 25_000L
        assertEquals(
            PendingBondResolution.RESTORED,
            second.repository.resolvePendingBondRemoval(address, stillBonded = true),
        )
        second.scheduler.runPending()
        assertEquals(1, second.transport.calls.count { it == "connect" })
        assertTrue(store.records.isEmpty())
    }

    @Test
    fun `a failed recovery record write aborts the removal before any system change`() {
        // fix9 P1-4：恢复依据没落盘就不能继续——删掉配对比「没删成」严重得多。
        // 失败时必须把窗口与内存记录一起撤回，让调用方在「什么都没做」的状态下报错。
        val store = FakePendingStore(writesSucceed = false)
        val intent = FakeIntentStore()
        val process = newProcess(store, intent)
        process.repository.prepareConnection(address)
        process.transport.emit(AncsConnectionState.Ready)

        assertFalse(process.repository.beginBondRemoval(address))

        assertTrue(process.repository.pendingBondRemovalAddresses().isEmpty())
        assertTrue(store.records.isEmpty())
        // 内存里也不该留下任何待核对记录，否则这条「根本没写进磁盘」的记录会拦住自动连接。
        assertEquals(
            PendingBondResolution.NONE,
            process.repository.resolvePendingBondRemoval(address, stillBonded = true),
        )
    }
}
