package com.shuangqiao.ancsdetector.bluetooth

import com.shuangqiao.ancsdetector.device.ConnectionIntentStore
import com.shuangqiao.ancsdetector.device.ConnectionWish
import com.shuangqiao.ancsdetector.device.PendingBondResolution
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 验证「解绑失败后连接意愿」的恢复语义、版本校验与解绑窗口重连约束，全部内存模拟。 */
class ConnectionRepositoryUnpairWishTest {
    private val address = "AA:BB:CC:DD:EE:FF"

    private class FakeStore : ConnectionIntentStore {
        var wanted = true
        var paused = false

        override fun isAutoConnectWanted(): Boolean = wanted
        override fun isPausedByUser(): Boolean = paused
        override fun setPausedByUser(paused: Boolean) {
            this.paused = paused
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

        /** 已排队但还没到点的动作；真实 Scheduler 到点会执行它，这里用 runPending() 模拟。 */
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

    private data class Fixture(
        val repository: ConnectionRepository,
        val store: FakeStore,
        val transport: FakeTransport,
        val scheduler: FakeScheduler,
    )

    private fun fixture(): Fixture {
        val store = FakeStore()
        val transport = FakeTransport()
        val scheduler = FakeScheduler()
        return Fixture(
            repository = ConnectionRepository(
                transport = transport,
                backoff = ReconnectBackoff(random = { 0.0 }),
                retryScheduler = scheduler,
                intentStore = store,
            ),
            store = store,
            transport = transport,
            scheduler = scheduler,
        )
    }

    private fun activeWish(f: Fixture): ConnectionWish {
        f.repository.prepareConnection(address)
        return f.repository.captureConnectionWish()
    }

    @Test
    fun `capturing a wish is read only and keeps the persisted flags untouched`() {
        val f = fixture()
        val wish = activeWish(f)

        assertFalse(wish.pausedByUser)
        assertTrue(wish.autoConnectWanted)
        assertTrue(wish.wasConnecting)
        assertFalse(f.store.paused)
        assertEquals(ConnectionIntent.Connecting(address), f.repository.intent.value)
        assertTrue(f.repository.isWishCurrent(wish))
    }

    @Test
    fun `capture reports a previously paused user as paused`() {
        val f = fixture()
        f.repository.disconnectByUser()

        val wish = f.repository.captureConnectionWish()

        assertTrue(wish.pausedByUser)
        assertFalse(wish.autoConnectWanted)
        assertFalse(wish.wasConnecting)
        assertEquals(ConnectionIntent.DisconnectedByUser, f.repository.intent.value)
    }

    @Test
    fun `user disconnect during wait invalidates the captured wish`() {
        val f = fixture()
        val wish = activeWish(f)

        f.repository.disconnectByUser()

        assertFalse(f.repository.isWishCurrent(wish))
    }

    @Test
    fun `switching device during wait invalidates the captured wish`() {
        val f = fixture()
        val wish = activeWish(f)

        f.repository.prepareConnection("11:22:33:44:55:66")

        assertFalse(f.repository.isWishCurrent(wish))
    }

    @Test
    fun `stale wish cannot clear a newer user pause or reconnect the old address`() {
        // P1-4：等待期间用户主动断开，迟到结果不得依据旧快照覆盖暂停标记。
        val f = fixture()
        val wish = activeWish(f)
        f.repository.disconnectByUser()
        f.transport.calls.clear()

        f.repository.restoreConnectionWish(address, wish)

        assertTrue(f.store.paused)
        assertEquals(ConnectionIntent.DisconnectedByUser, f.repository.intent.value)
        assertEquals(emptyList<String>(), f.transport.calls)
    }

    @Test
    fun `restoring a paused wish never reconnects on the user's behalf`() {
        val f = fixture()
        f.repository.disconnectByUser()
        f.transport.calls.clear()
        val wish = f.repository.captureConnectionWish()

        f.repository.restoreConnectionWish(address, wish)

        assertTrue(f.store.paused)
        assertEquals(ConnectionIntent.DisconnectedByUser, f.repository.intent.value)
        assertEquals(emptyList<String>(), f.transport.calls)
    }

    @Test
    fun `restoring an intact connection does not blindly reopen GATT`() {
        val f = fixture()
        val wish = activeWish(f)
        f.transport.calls.clear()

        f.repository.restoreConnectionWish(address, wish)

        assertFalse(f.store.paused)
        assertEquals(ConnectionIntent.Connecting(address), f.repository.intent.value)
        assertEquals(emptyList<String>(), f.transport.calls)
    }

    @Test
    fun `restoring a lost intent reconnects once when the user wish is unchanged`() {
        val f = fixture()
        val wish = activeWish(f)
        // 系统层面丢失意图（非用户主动断开），版本不变，恢复才被允许。
        f.repository.abortConnection("gatt lost")
        f.transport.calls.clear()

        f.repository.restoreConnectionWish(address, wish)

        assertTrue(f.repository.isWishCurrent(wish))
        assertEquals(ConnectionIntent.Connecting(address), f.repository.intent.value)
        assertEquals(listOf("close", "connect"), f.transport.calls)
    }

    @Test
    fun `user disconnect during wait wins over a late restore request`() {
        val f = fixture()
        val wish = activeWish(f)
        f.repository.disconnectByUser()
        f.transport.calls.clear()

        f.repository.restoreConnectionWish(address, wish)

        assertFalse(f.repository.isWishCurrent(wish))
        assertTrue(f.store.paused)
        assertEquals(ConnectionIntent.DisconnectedByUser, f.repository.intent.value)
        assertEquals(emptyList<String>(), f.transport.calls)
    }

    @Test
    fun `forgetting a removed device stops connecting without writing a user pause`() {
        val f = fixture()
        activeWish(f)
        f.transport.calls.clear()

        f.repository.forgetRemovedDevice()

        assertFalse(f.store.paused)
        assertEquals(ConnectionIntent.Idle, f.repository.intent.value)
        assertEquals(listOf("close"), f.transport.calls)
    }

    @Test
    fun `forgetting a removed device keeps an existing user pause intact`() {
        val f = fixture()
        f.repository.disconnectByUser()

        f.repository.forgetRemovedDevice()

        assertTrue(f.store.paused)
        assertEquals(ConnectionIntent.Idle, f.repository.intent.value)
    }

    @Test
    fun `bond removal window defers automatic reconnect for the target address`() {
        // P1-3：解绑期间系统断线不应触发针对该地址的自动退避重连。
        val f = fixture()
        activeWish(f)
        f.repository.beginBondRemoval(address)
        val before = f.scheduler.schedules

        f.transport.emit(AncsConnectionState.Disconnected("bond removal"))

        assertEquals(before, f.scheduler.schedules)
    }

    @Test
    fun `ending bond removal window restores normal reconnect handling`() {
        val f = fixture()
        activeWish(f)
        f.repository.beginBondRemoval(address)
        f.repository.endBondRemoval()
        val before = f.scheduler.schedules

        f.transport.emit(AncsConnectionState.Disconnected("remote closed"))

        assertTrue(f.scheduler.schedules > before)
    }

    @Test
    fun `bond removal window does not block reconnects for a different device`() {
        val f = fixture()
        activeWish(f)
        f.repository.beginBondRemoval("99:99:99:99:99:99")
        val before = f.scheduler.schedules

        f.transport.emit(AncsConnectionState.Disconnected("remote closed"))

        assertTrue(f.scheduler.schedules > before)
    }
    @Test
    fun `a disconnect inside the window is caught up once after the window ends`() {
        // 复审 P1：窗口内的真实断线只到达一次，窗口结束后不会再来，
        // 所以补重连必须在 endBondRemoval() 里发生，不能等第二次断线事件。
        val f = fixture()
        val wish = activeWish(f)
        f.transport.emit(AncsConnectionState.Ready)
        val before = f.scheduler.schedules

        f.repository.beginBondRemoval(address)
        f.transport.emit(AncsConnectionState.Disconnected("bond removal"))
        assertEquals(before, f.scheduler.schedules)

        // 系统明确拒绝解绑，设备仍配对：此时内存意图还是 Active，restore 不会重连。
        f.repository.restoreConnectionWish(address, wish)
        assertEquals(before, f.scheduler.schedules)

        f.repository.endBondRemoval()

        assertEquals(before + 1, f.scheduler.schedules)
        assertFalse(f.repository.state.value == AncsConnectionState.Ready)
    }

    @Test
    fun `a retry timer queued before the window cannot connect inside it`() {
        // 复审 P1：窗口前已排队的定时器到期时仍必须让路，否则会与系统解绑抢链路。
        val f = fixture()
        activeWish(f)
        f.transport.emit(AncsConnectionState.Ready)
        f.transport.emit(AncsConnectionState.Disconnected("remote closed"))
        val before = f.scheduler.schedules
        assertTrue(before > 0)

        f.repository.beginBondRemoval(address)
        f.scheduler.runPending()

        assertTrue(f.transport.calls.none { it == "connect" })

        // 被让路的这一次要在窗口结束后补回来，否则等于永久少一次重连。
        f.repository.endBondRemoval()
        assertEquals(before + 1, f.scheduler.schedules)
    }

    @Test
    fun `an unsettled result does not resume the suppressed reconnect`() {
        // 结论不确定（CONFIRMING）时不敢抢先重连，且窗口标记只能消费一次。
        val f = fixture()
        activeWish(f)
        f.transport.emit(AncsConnectionState.Ready)
        val before = f.scheduler.schedules

        f.repository.beginBondRemoval(address)
        f.transport.emit(AncsConnectionState.Disconnected("bond removal"))
        f.repository.endBondRemoval(resumeDeferredReconnect = false)
        assertEquals(before, f.scheduler.schedules)

        f.repository.endBondRemoval()
        assertEquals(before, f.scheduler.schedules)
    }

    @Test
    fun `ending a window without a suppressed disconnect schedules nothing`() {
        // 不能因为结束窗口就无条件重连：会话健康时一律不动。
        val f = fixture()
        activeWish(f)
        f.transport.emit(AncsConnectionState.Ready)
        val before = f.scheduler.schedules

        f.repository.beginBondRemoval(address)
        f.repository.endBondRemoval()

        assertEquals(before, f.scheduler.schedules)
    }

    @Test
    fun `an unsettled removal keeps the deferred reconnect until reliable evidence arrives`() {
        // 复审 P1-1：CONFIRMING 不重连是对的，但必须保留线索；
        // 系统稍后确认仍配对时，按最新意愿补恰好一次重连。
        val f = fixture()
        activeWish(f)
        f.transport.emit(AncsConnectionState.Ready)
        val before = f.scheduler.schedules

        f.repository.beginBondRemoval(address)
        f.transport.emit(AncsConnectionState.Disconnected("bond removal"))
        f.repository.endBondRemoval(resumeDeferredReconnect = false)
        assertEquals(before, f.scheduler.schedules)
        assertEquals(address, f.repository.pendingBondRemovalAddress())

        assertEquals(
            PendingBondResolution.RESTORED,
            f.repository.resolvePendingBondRemoval(address, stillBonded = true),
        )
        assertEquals(before + 1, f.scheduler.schedules)
        // 只能补一次：记录已消费，重复证据不再触发连接。
        assertEquals(
            PendingBondResolution.NONE,
            f.repository.resolvePendingBondRemoval(address, stillBonded = true),
        )
        assertEquals(before + 1, f.scheduler.schedules)
    }

    @Test
    fun `reliable evidence of removal discards the connection without reconnecting`() {
        val f = fixture()
        activeWish(f)
        f.transport.emit(AncsConnectionState.Ready)
        val before = f.scheduler.schedules

        f.repository.beginBondRemoval(address)
        f.transport.emit(AncsConnectionState.Disconnected("bond removal"))
        f.repository.endBondRemoval(resumeDeferredReconnect = false)

        assertEquals(
            PendingBondResolution.REMOVED,
            f.repository.resolvePendingBondRemoval(
                address,
                stillBonded = false,
                // 系统真正广播的 BOND_NONE 才算可靠证据（fix8 P1-3）。
                bondNoneObserved = true,
            ),
        )
        assertEquals(before, f.scheduler.schedules)
        assertEquals(ConnectionIntent.Idle, f.repository.intent.value)
        assertEquals(AncsConnectionState.Idle, f.repository.state.value)
        assertNull(f.repository.pendingBondRemovalAddress())
    }

    @Test
    fun `later evidence never overrides a wish the user changed during the wait`() {
        // 复审 P1-1 第三条：等待期间用户主动暂停，后续证据不得覆盖新意愿。
        val f = fixture()
        activeWish(f)
        f.transport.emit(AncsConnectionState.Ready)
        val before = f.scheduler.schedules

        f.repository.beginBondRemoval(address)
        f.transport.emit(AncsConnectionState.Disconnected("bond removal"))
        f.repository.endBondRemoval(resumeDeferredReconnect = false)
        f.repository.disconnectByUser()

        assertEquals(
            PendingBondResolution.SKIPPED_STALE_WISH,
            f.repository.resolvePendingBondRemoval(address, stillBonded = true),
        )
        assertEquals(before, f.scheduler.schedules)
        assertEquals(ConnectionIntent.DisconnectedByUser, f.repository.intent.value)
    }

    @Test
    fun `a stale debt cannot touch the device the user switched to`() {
        // 复审 P1-2：A 窗口内欠下的重连，在用户已切到 B、B 尚未 Ready 时结束窗口，
        // 不得按当前意图 B 补重连（那会关掉并重建 B 正在建立的连接）。
        val f = fixture()
        activeWish(f)
        f.transport.emit(AncsConnectionState.Ready)

        f.repository.beginBondRemoval(address)
        f.transport.emit(AncsConnectionState.Disconnected("bond removal"))
        f.repository.prepareConnection("11:22:33:44:55:66")
        val before = f.scheduler.schedules
        val callsBefore = f.transport.calls.size

        f.repository.endBondRemoval(resumeDeferredReconnect = true)

        assertEquals(before, f.scheduler.schedules)
        assertEquals(callsBefore, f.transport.calls.size)
        assertEquals(
            "11:22:33:44:55:66",
            (f.repository.intent.value as ConnectionIntent.Connecting).deviceAddress,
        )
    }

    @Test
    fun `evidence about another device cannot resolve the pending removal`() {
        val f = fixture()
        activeWish(f)
        f.transport.emit(AncsConnectionState.Ready)
        val before = f.scheduler.schedules

        f.repository.beginBondRemoval(address)
        f.transport.emit(AncsConnectionState.Disconnected("bond removal"))
        f.repository.endBondRemoval(resumeDeferredReconnect = false)

        assertEquals(
            PendingBondResolution.NONE,
            f.repository.resolvePendingBondRemoval("11:22:33:44:55:66", stillBonded = false),
        )
        assertEquals(before, f.scheduler.schedules)
        assertEquals(address, f.repository.pendingBondRemovalAddress())
    }

    // ---- fix5 / 复审 P1：跨层确定性行为测试 ----

    @Test
    fun `late removal of A must not stop the service currently serving B`() {
        // P1-1：A 的迟到解绑证据在用户已切到 B 之后到达，仓库只能返回「删的是其他设备」，
        // 绝不能停掉当前 B 的连接/前台服务（服务层仅在 == REMOVED 时停自身）。
        val f = fixture()
        activeWish(f)
        f.transport.emit(AncsConnectionState.Ready)
        f.repository.beginBondRemoval(address) // 创建 A 的待核对记录
        val bAddress = "11:22:33:44:55:66"
        f.repository.prepareConnection(bAddress) // 用户切到 B，A 的解绑仍悬而未决
        assertEquals(bAddress, (f.repository.intent.value as ConnectionIntent.Connecting).deviceAddress)

        // A 的迟到 BOND_NONE 证据到达
        val resolution = f.repository.resolvePendingBondRemoval(address, stillBonded = false)

        // 仓库只宣告「其他设备已删」，不得触碰当前 B 的连接/意图
        assertEquals(PendingBondResolution.REMOVED_OTHER, resolution)
        assertNotEquals(PendingBondResolution.REMOVED, resolution)
        // 服务层契约：仅 REMOVED 会触发 stopSelf；因此此处不会误停 B
        assertEquals(bAddress, (f.repository.intent.value as ConnectionIntent.Connecting).deviceAddress)
        assertFalse(f.repository.state.value is AncsConnectionState.Idle)
        assertNull(f.repository.pendingBondRemovalAddress())
    }

    @Test
    fun `a bond none broadcast during the wait is captured even before the orchestrator ends`() {
        // P1-3：编排结束前（此前待核对记录那时才创建）到达的 BOND_NONE 广播，
        // 现在因 begin 即创建记录而能被处理，不会丢失。
        val f = fixture()
        activeWish(f)
        f.transport.emit(AncsConnectionState.Ready)
        f.repository.beginBondRemoval(address) // 提前创建待核对记录

        // 编排尚未结束，系统就发出了 A 的 BOND_NONE 广播
        val resolution = f.repository.resolvePendingBondRemoval(address, stillBonded = false)

        assertEquals(PendingBondResolution.REMOVED, resolution)
        assertEquals(ConnectionIntent.Idle, f.repository.intent.value)
        assertNull(f.repository.pendingBondRemovalAddress())
    }

    @Test
    fun `an unsettled pending survives a service restart and is still reconcilable`() {
        // P1-3 → fix8 P1-3：结论不确定的记录在重启后仍可闭环，但「列表里读不到」不算新证据，
        // 必须等系统真正广播 BOND_NONE 才允许签收解绑。
        val f = fixture()
        activeWish(f)
        f.transport.emit(AncsConnectionState.Ready)
        f.repository.beginBondRemoval(address)
        f.transport.emit(AncsConnectionState.Disconnected("bond removal"))
        f.repository.endBondRemoval(resumeDeferredReconnect = false)

        // 模拟「服务被系统回收后重建」：repository 单例存活，待核对记录仍在
        assertEquals(address, f.repository.pendingBondRemovalAddress())

        // 重启后的 reconcile 只读到「配对列表里没有它」：矛盾证据，不得据此判成功。
        assertEquals(
            PendingBondResolution.PENDING_CONFLICT,
            f.repository.resolvePendingBondRemoval(address, stillBonded = false),
        )
        assertEquals(address, f.repository.pendingBondRemovalAddress())
        // 冲突期间不得动连接：意图仍是操作前的「已连接」。
        assertTrue(f.repository.intent.value is ConnectionIntent.Active)

        // 系统随后真正广播 BOND_NONE：这时才允许清理。
        assertEquals(
            PendingBondResolution.REMOVED,
            f.repository.resolvePendingBondRemoval(
                address,
                stillBonded = false,
                bondNoneObserved = true,
            ),
        )
        assertNull(f.repository.pendingBondRemovalAddress())
    }

    @Test
    fun `a repeated unpair of the same device hands off the deferred reconnect debt`() {
        // P1-3：A 解绑未闭环（窗口内断线、欠了一次重连）时用户再次发起 A 的解绑，
        // 旧待核对记录的「欠下重连」线索必须显式交接，不能静默丢弃。
        val f = fixture()
        activeWish(f)
        f.transport.emit(AncsConnectionState.Ready)
        f.repository.beginBondRemoval(address)
        f.transport.emit(AncsConnectionState.Disconnected("bond removal"))
        f.repository.endBondRemoval(resumeDeferredReconnect = false)
        assertEquals(address, f.repository.pendingBondRemovalAddress())

        // 用户再次对 A 发起解绑：窗口结束后再次协调前，旧「欠下重连」线索显式交接、带入新记录
        f.repository.beginBondRemoval(address)
        f.repository.endBondRemoval(resumeDeferredReconnect = false)
        assertEquals(address, f.repository.pendingBondRemovalAddress())

        val before = f.scheduler.schedules
        // 可靠证据（仍配对）落定：应补恰好一次重连（债务未丢）
        assertEquals(
            PendingBondResolution.RESTORED,
            f.repository.resolvePendingBondRemoval(address, stillBonded = true),
        )
        assertEquals(before + 1, f.scheduler.schedules)
        assertNull(f.repository.pendingBondRemovalAddress())
    }

    @Test
    fun `bluetooth off keeps the deferred debt instead of dropping it`() {
        // P1-4：读到稳定配对证据（仍配对、窗口内断过线）但蓝牙暂不可用时，
        // 不能提前消费待核对记录；蓝牙恢复后重新协调应补上欠账。
        val f = fixture()
        activeWish(f)
        f.transport.emit(AncsConnectionState.Ready)
        f.repository.beginBondRemoval(address)
        f.transport.emit(AncsConnectionState.Disconnected("bond removal"))
        f.repository.endBondRemoval(resumeDeferredReconnect = false)
        assertEquals(address, f.repository.pendingBondRemovalAddress())

        // 蓝牙暂不可用：不能提前消费待核对记录
        f.repository.onBluetoothPowerStateChanged(BluetoothPowerState.Off)
        val firstResolution = f.repository.resolvePendingBondRemoval(address, stillBonded = true)
        assertEquals(PendingBondResolution.SKIPPED_NO_INTENT, firstResolution)
        // 关键：记录未被消费，债务仍在（否则用户意愿未变却丢了欠账）
        assertEquals(address, f.repository.pendingBondRemovalAddress())

        // 蓝牙恢复：repository 立即安排一次恢复重连（债务由该重连兜底），
        // 随后 reconcile 重新协调应消费记录且不再重复发起。
        f.repository.onBluetoothPowerStateChanged(BluetoothPowerState.On)
        val afterOn = f.scheduler.schedules
        assertTrue(afterOn > 0) // 恢复重连已排队

        val secondResolution = f.repository.resolvePendingBondRemoval(address, stillBonded = true)
        // 已有排队的恢复重连在处理欠账，记录被消费且不再重复发起
        assertEquals(PendingBondResolution.SKIPPED_PENDING_RETRY, secondResolution)
        assertNull(f.repository.pendingBondRemovalAddress())
    }

    @Test
    fun `early still-bonded evidence during the window does not consume the deferred debt`() {
        // fix6 P1-1：窗口内早到的 BOND_BONDED 不能提前消费待核对记录，
        // 否则编排收口为 CONFIRMING 时欠账已无处合并，重连线索再次丢失。
        val f = fixture()
        activeWish(f)
        f.transport.emit(AncsConnectionState.Ready)
        val before = f.scheduler.schedules

        f.repository.beginBondRemoval(address)
        f.transport.emit(AncsConnectionState.Disconnected("bond removal"))

        // 编排仍在进行：窗口内证据只回 WINDOW_ACTIVE，记录保留、不重连。
        assertEquals(
            PendingBondResolution.WINDOW_ACTIVE,
            f.repository.resolvePendingBondRemoval(address, stillBonded = true),
        )
        assertEquals(address, f.repository.pendingBondRemovalAddress())
        assertEquals(before, f.scheduler.schedules)

        // 编排收口为 CONFIRMING：欠账合并进记录。
        f.repository.endBondRemoval(resumeDeferredReconnect = false)
        assertEquals(address, f.repository.pendingBondRemovalAddress())

        // 之后可靠的「仍配对」证据仍应补恰好一次重连。
        assertEquals(
            PendingBondResolution.RESTORED,
            f.repository.resolvePendingBondRemoval(address, stillBonded = true),
        )
        assertEquals(before + 1, f.scheduler.schedules)
    }

    @Test
    fun `multiple pending records are all exposed for reconciliation`() {
        // fix6 P1-4：Map 可能同时留有多台设备的记录，必须全部可被遍历，
        // 否则除第一条外的记录会长期悬空。
        val f = fixture()
        activeWish(f)
        f.transport.emit(AncsConnectionState.Ready)
        val other = "11:22:33:44:55:66"

        f.repository.beginBondRemoval(address)
        f.repository.endBondRemoval(resumeDeferredReconnect = false)
        f.repository.beginBondRemoval(other)
        f.repository.endBondRemoval(resumeDeferredReconnect = false)

        val all = f.repository.pendingBondRemovalAddresses()
        assertEquals(2, all.size)
        assertTrue(all.any { it.equals(address, ignoreCase = true) })
        assertTrue(all.any { it.equals(other, ignoreCase = true) })
    }

    @Test
    fun `auto recovery never connects while a pending record is unresolved`() {
        // fix6 P1-2：蓝牙关→开会先排一次固定恢复；只要待核对记录还没解决，
        // 到点就不得真的发起 GATT，否则会在解绑结果未确认前盲目重连。
        val f = fixture()
        activeWish(f)
        f.transport.emit(AncsConnectionState.Ready)
        f.repository.beginBondRemoval(address)
        f.repository.endBondRemoval(resumeDeferredReconnect = false)
        assertEquals(address, f.repository.pendingBondRemovalAddress())

        f.repository.onBluetoothPowerStateChanged(BluetoothPowerState.Off)
        f.repository.onBluetoothPowerStateChanged(BluetoothPowerState.On)
        val callsBefore = f.transport.calls.size

        // 推进所有已排队的定时器：待核对未解决，绝不能出现 connect。
        f.scheduler.runPending()

        assertEquals(callsBefore, f.transport.calls.size)
        assertEquals(address, f.repository.pendingBondRemovalAddress())
    }

    // ---- fix7：每台设备欠账隔离 / 被拦下的自动恢复如何保留与恢复 ----

    @Test
    fun `a late removal of A never clears the reconnect debt B is waiting for`() {
        // fix7 P1-1：A、B 两条操作上下文并存时，A 的迟到「已解绑」证据只许清 A 自己的欠账，
        // 不能把 B 窗口内欠下的那次重连一起抹掉（此前是全局单值，会被无条件清空）。
        val f = fixture()
        val bAddress = "11:22:33:44:55:66"
        f.repository.prepareConnection(address)
        f.transport.emit(AncsConnectionState.Ready)

        // A 先留下一条待核对记录（尚无欠账）。
        f.repository.beginBondRemoval(address)
        f.repository.endBondRemoval(resumeDeferredReconnect = false)
        assertEquals(address, f.repository.pendingBondRemovalAddress())

        // 用户切到 B，B 的窗口内断线 → B 产生欠账。
        f.repository.prepareConnection(bAddress)
        f.repository.beginBondRemoval(bAddress)
        f.transport.emit(AncsConnectionState.Disconnected("bond removal"))
        val before = f.scheduler.schedules

        // A 的迟到「已解绑」证据到达：只能回「删的是其他设备」，且不得动 B 的欠账。
        assertEquals(
            PendingBondResolution.REMOVED_OTHER,
            f.repository.resolvePendingBondRemoval(
                address,
                stillBonded = false,
                bondNoneObserved = true,
            ),
        )
        assertNull(f.repository.pendingBondRemovalAddress()?.takeIf { it.equals(address, ignoreCase = true) })
        assertEquals(bAddress, (f.repository.intent.value as ConnectionIntent.Connecting).deviceAddress)
        assertEquals(before, f.scheduler.schedules)

        // B 的窗口正常收口：欠账仍在，按最新意愿补恰好一次重连。
        f.repository.endBondRemoval(resumeDeferredReconnect = true)
        assertEquals(before + 1, f.scheduler.schedules)
        assertEquals(bAddress, (f.repository.intent.value as ConnectionIntent.Connecting).deviceAddress)
    }

    @Test
    fun `a blocked auto recovery is remembered and restored exactly once after still-bonded evidence`() {
        // fix7 P1-2：定时器被待核对记录拦下时，必须留下「仍需恢复」的依据；
        // 否则后续确认仍配对时会被判「无需重连」，用户永久漏连。
        val f = fixture()
        activeWish(f)
        f.transport.emit(AncsConnectionState.Ready)

        // 待核对记录先产生，但窗口内没断线（deferredReconnect = false）。
        f.repository.beginBondRemoval(address)
        f.repository.endBondRemoval(resumeDeferredReconnect = false)
        assertEquals(address, f.repository.pendingBondRemovalAddress())

        // 蓝牙关→开：排一次固定恢复；到点被待核对记录拦下。
        f.repository.onBluetoothPowerStateChanged(BluetoothPowerState.Off)
        f.repository.onBluetoothPowerStateChanged(BluetoothPowerState.On)
        val callsBefore = f.transport.calls.size
        f.scheduler.runPending()
        assertEquals(callsBefore, f.transport.calls.size)
        assertEquals(address, f.repository.pendingBondRemovalAddress())

        // 后续可靠证据确认仍配对：按最新用户意愿补回恰好一次重连。
        val schedulesBefore = f.scheduler.schedules
        assertEquals(
            PendingBondResolution.RESTORED,
            f.repository.resolvePendingBondRemoval(address, stillBonded = true),
        )
        assertEquals(schedulesBefore + 1, f.scheduler.schedules)

        // 到点真正连一次，且只有一次。
        f.scheduler.runPending()
        assertEquals(1, f.transport.calls.count { it == "connect" })
    }

    @Test
    fun `a debt blocked while pending is dropped when the user pauses instead`() {
        // 同一条被拦下的欠账，若用户中途暂停，则绝不替用户恢复。
        val f = fixture()
        activeWish(f)
        f.transport.emit(AncsConnectionState.Ready)
        f.repository.beginBondRemoval(address)
        f.repository.endBondRemoval(resumeDeferredReconnect = false)

        f.repository.onBluetoothPowerStateChanged(BluetoothPowerState.Off)
        f.repository.onBluetoothPowerStateChanged(BluetoothPowerState.On)
        f.scheduler.runPending()

        f.repository.disconnectByUser()
        val before = f.scheduler.schedules

        assertEquals(
            PendingBondResolution.SKIPPED_STALE_WISH,
            f.repository.resolvePendingBondRemoval(address, stillBonded = true),
        )
        assertEquals(before, f.scheduler.schedules)
        assertEquals(ConnectionIntent.DisconnectedByUser, f.repository.intent.value)
    }

    @Test
    fun `a debt blocked while pending never reconnects the device the user switched to`() {
        val f = fixture()
        val bAddress = "11:22:33:44:55:66"
        activeWish(f)
        f.transport.emit(AncsConnectionState.Ready)
        f.repository.beginBondRemoval(address)
        f.repository.endBondRemoval(resumeDeferredReconnect = false)

        f.repository.onBluetoothPowerStateChanged(BluetoothPowerState.Off)
        f.repository.onBluetoothPowerStateChanged(BluetoothPowerState.On)
        f.scheduler.runPending()

        // 用户切到 B：意愿代次变化，A 的欠账立即作废，绝不按 B 补 A 的重连。
        f.repository.prepareConnection(bAddress)
        val before = f.scheduler.schedules

        assertEquals(
            PendingBondResolution.SKIPPED_STALE_WISH,
            f.repository.resolvePendingBondRemoval(address, stillBonded = true),
        )
        assertEquals(before, f.scheduler.schedules)
        assertEquals(bAddress, (f.repository.intent.value as ConnectionIntent.Connecting).deviceAddress)
        assertNull(f.repository.pendingBondRemovalAddress())
    }

    // ---- fix8：同设备重试时的继承欠账 / 矛盾证据 ----

    @Test
    fun `a retried unpair still restores the inherited debt when the retry is clearly rejected`() {
        // fix8 P1-2：A 已有欠账时重试解绑，本次窗口内没有再断线，
        // 若只凭本次的 deferred 判断「无需重连」，继承来的旧欠账会被静默吞掉。
        val f = fixture()
        activeWish(f)
        f.transport.emit(AncsConnectionState.Ready)

        f.repository.beginBondRemoval(address)
        f.transport.emit(AncsConnectionState.Disconnected("bond removal"))
        f.repository.endBondRemoval(resumeDeferredReconnect = false)
        assertEquals(address, f.repository.pendingBondRemovalAddress())

        // 用户再次解绑：beginBondRemoval 显式继承欠账。
        f.repository.beginBondRemoval(address)
        f.transport.emit(AncsConnectionState.Ready) // 本窗口内会话恢复，没有新的断线
        val before = f.scheduler.schedules

        // 系统明确拒绝且确认仍配对。
        f.repository.endBondRemoval(resumeDeferredReconnect = true, stillBonded = true)

        assertEquals(before + 1, f.scheduler.schedules)
        assertNull(f.repository.pendingBondRemovalAddress())
    }

    @Test
    fun `a definitive removal never restores the inherited debt`() {
        // 同一条继承欠账，结论是「已解绑」时绝不能再连回去（fix8 P1-2 的反向边界）。
        val f = fixture()
        activeWish(f)
        f.transport.emit(AncsConnectionState.Ready)

        f.repository.beginBondRemoval(address)
        f.transport.emit(AncsConnectionState.Disconnected("bond removal"))
        f.repository.endBondRemoval(resumeDeferredReconnect = false)

        f.repository.beginBondRemoval(address)
        val before = f.scheduler.schedules

        f.repository.endBondRemoval(resumeDeferredReconnect = true, stillBonded = false)

        assertEquals(before, f.scheduler.schedules)
        assertNull(f.repository.pendingBondRemovalAddress())
    }

    @Test
    fun `an inherited debt is dropped when the user paused before the retry settles`() {
        val f = fixture()
        activeWish(f)
        f.transport.emit(AncsConnectionState.Ready)

        f.repository.beginBondRemoval(address)
        f.transport.emit(AncsConnectionState.Disconnected("bond removal"))
        f.repository.endBondRemoval(resumeDeferredReconnect = false)

        f.repository.beginBondRemoval(address)
        f.repository.disconnectByUser()
        val before = f.scheduler.schedules

        f.repository.endBondRemoval(resumeDeferredReconnect = true, stillBonded = true)

        assertEquals(before, f.scheduler.schedules)
        assertEquals(ConnectionIntent.DisconnectedByUser, f.repository.intent.value)
        assertNull(f.repository.pendingBondRemovalAddress())
    }
}
