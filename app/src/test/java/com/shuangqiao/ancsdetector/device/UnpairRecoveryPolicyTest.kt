package com.shuangqiao.ancsdetector.device

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 纯模拟测试：不触碰任何真实系统配对。
 * 覆盖成功、明确拒绝、超时、BONDING 状态变化、异步解绑稍后完成、
 * 有界观察窗口，以及动作应用层的实时目标判定与连接意愿版本校验。
 */
class UnpairRecoveryPolicyTest {
    private val activeWish = ConnectionWish(
        pausedByUser = false,
        autoConnectWanted = true,
        wasConnecting = true,
        version = 7L,
    )
    private val pausedWish = ConnectionWish(
        pausedByUser = true,
        autoConnectWanted = false,
        wasConnecting = false,
        version = 7L,
    )

    private class FakePort(
        private val accepted: Boolean = true,
        private val waitState: BondStateSample = BondStateSample.NONE,
        private val presence: BondPresence = BondPresence.STILL_BONDED,
        private val presenceThrows: Boolean = false,
        private val lateState: BondStateSample? = null,
        private val latePresence: BondPresence? = null,
        private val lateAfterCalls: Int = 3,
    ) : BondRemovalPort {
        private var stateCalls = 0
        private var presenceCalls = 0
        var removalRequests = 0
            private set

        override fun requestRemoval(): Boolean {
            removalRequests += 1
            return accepted
        }

        override fun currentBondState(): BondStateSample {
            stateCalls += 1
            return if (lateState != null && stateCalls >= lateAfterCalls) lateState else waitState
        }

        override fun confirmPresence(): BondPresence {
            presenceCalls += 1
            if (presenceThrows) error("bondedDevices unavailable")
            return if (latePresence != null && presenceCalls >= lateAfterCalls) latePresence else presence
        }
    }

    private fun coordinator(
        port: BondRemovalPort,
        wish: ConnectionWish = activeWish,
        timeout: Long = 20L,
        settle: Long = 20L,
    ) = UnpairCoordinator(
        port = port,
        wish = wish,
        timeoutMillis = timeout,
        pollMillis = 5,
        settleWindowMillis = settle,
        settlePollMillis = 5,
    )

    // ---- 策略层：四态口径 ----

    @Test
    fun `confirmed removal clears device memory`() {
        assertEquals(
            UnpairOutcome.REMOVED,
            UnpairRecoveryPolicy.resolve(UnpairAttemptResult.REMOVED, BondPresence.GONE, activeWish),
        )
    }

    @Test
    fun `explicit rejection while still bonded restores the pre operation wish`() {
        assertEquals(
            UnpairOutcome.STILL_BONDED_RESTORED,
            UnpairRecoveryPolicy.resolve(UnpairAttemptResult.REJECTED, BondPresence.STILL_BONDED, activeWish),
        )
    }

    @Test
    fun `user paused connection stays paused after explicit rejection`() {
        assertEquals(
            UnpairOutcome.STILL_BONDED_PAUSED,
            UnpairRecoveryPolicy.resolve(UnpairAttemptResult.REJECTED, BondPresence.STILL_BONDED, pausedWish),
        )
    }

    @Test
    fun `accepted but unfinished removal never claims failure even while still listed`() {
        // P1-2：此刻仍在配对列表不能证明异步解绑失败。
        assertEquals(
            UnpairOutcome.CONFIRMING,
            UnpairRecoveryPolicy.resolve(UnpairAttemptResult.TIMEOUT, BondPresence.STILL_BONDED, activeWish),
        )
        assertEquals(
            UnpairOutcome.CONFIRMING,
            UnpairRecoveryPolicy.resolve(UnpairAttemptResult.TIMEOUT, BondPresence.UNKNOWN, activeWish),
        )
    }

    @Test
    fun `unknown presence awaits confirmation rather than claiming success`() {
        assertEquals(
            UnpairOutcome.CONFIRMING,
            UnpairRecoveryPolicy.resolve(UnpairAttemptResult.REJECTED, BondPresence.UNKNOWN, activeWish),
        )
    }

    @Test
    fun `presence gone wins even when the attempt timed out`() {
        assertEquals(
            UnpairOutcome.REMOVED,
            UnpairRecoveryPolicy.resolve(UnpairAttemptResult.TIMEOUT, BondPresence.GONE, activeWish),
        )
    }

    @Test
    fun `paused user never gets an automatic reconnect even after confirmed removal`() {
        assertEquals(
            UnpairOutcome.REMOVED,
            UnpairRecoveryPolicy.resolve(UnpairAttemptResult.REMOVED, BondPresence.GONE, pausedWish),
        )
    }

    // ---- 编排层：模拟结果覆盖成功/失败/超时/状态变化 ----

    @Test
    fun `accepted removal that reaches BOND_NONE is reported as removed`() = runBlocking {
        val port = FakePort(accepted = true, waitState = BondStateSample.NONE)
        assertEquals(UnpairOutcome.REMOVED, coordinator(port).execute())
        assertEquals(1, port.removalRequests)
    }

    @Test
    fun `bond state changes from bonded to bonding to none`() = runBlocking {
        val port = FakePort(
            accepted = true,
            waitState = BondStateSample.BONDING,
            lateState = BondStateSample.NONE,
            lateAfterCalls = 3,
            presence = BondPresence.GONE,
        )
        assertEquals(UnpairOutcome.REMOVED, coordinator(port, timeout = 200).execute())
    }

    @Test
    fun `rejected removal with device still listed restores the connection wish`() = runBlocking {
        val port = FakePort(accepted = false, waitState = BondStateSample.BONDED)
        assertEquals(UnpairOutcome.STILL_BONDED_RESTORED, coordinator(port).execute())
    }

    @Test
    fun `timed out removal with device still listed awaits confirmation`() = runBlocking {
        // P1-2：旧实现误判为 STILL_BONDED_RESTORED，现在必须停在待确认。
        val port = FakePort(accepted = true, waitState = BondStateSample.BONDED)
        assertEquals(UnpairOutcome.CONFIRMING, coordinator(port).execute())
    }

    @Test
    fun `BONDING state that never settles is not reported as a failure`() = runBlocking {
        val port = FakePort(accepted = true, waitState = BondStateSample.BONDING)
        assertEquals(UnpairOutcome.CONFIRMING, coordinator(port).execute())
    }

    @Test
    fun `late system result completes during bounded observation`() = runBlocking {
        // P1-2 / P1-3：系统接受请求后稍后才完成解绑，有界观察期内应升级为 REMOVED。
        val port = FakePort(
            accepted = true,
            waitState = BondStateSample.BONDED,
            presence = BondPresence.STILL_BONDED,
            latePresence = BondPresence.GONE,
            lateAfterCalls = 2,
        )
        assertEquals(UnpairOutcome.REMOVED, coordinator(port, settle = 200).execute())
    }

    @Test
    fun `timed out removal with device gone is treated as confirmed removal`() = runBlocking {
        val port = FakePort(accepted = true, waitState = BondStateSample.BONDED, presence = BondPresence.GONE)
        assertEquals(UnpairOutcome.REMOVED, coordinator(port).execute())
    }

    @Test
    fun `presence lookup failure awaits confirmation without reconnecting`() = runBlocking {
        // 配对状态读取失败且 bondState 未知：有界观察结束仍不确定。
        val port = FakePort(
            accepted = false,
            waitState = BondStateSample.UNKNOWN,
            presenceThrows = true,
        )
        assertEquals(UnpairOutcome.CONFIRMING, coordinator(port).execute())
    }

    @Test
    fun `previously paused user stays paused when removal is rejected`() = runBlocking {
        val port = FakePort(accepted = false, waitState = BondStateSample.BONDED)
        assertEquals(UnpairOutcome.STILL_BONDED_PAUSED, coordinator(port, pausedWish).execute())
    }

    @Test
    fun `removal request throws and presence is unknown then awaits confirmation`() = runBlocking {
        val port = object : BondRemovalPort {
            override fun requestRemoval(): Boolean = error("hidden API blocked")
            override fun currentBondState(): BondStateSample = BondStateSample.UNKNOWN
            override fun confirmPresence(): BondPresence = BondPresence.UNKNOWN
        }
        assertEquals(UnpairOutcome.CONFIRMING, coordinator(port).execute())
    }

    // ---- 动作应用层：P1-1 删除其他设备、P1-4 迟到结果 ----

    private class FakeAccess(
        private val wishCurrent: Boolean = true,
        private val targetIsCurrent: Boolean = true,
    ) : UnpairConnectionAccess {
        var forgetCalls = 0
            private set
        var clearCalls = 0
            private set
        var restoreCalls = 0
            private set

        override fun isWishCurrent(wish: ConnectionWish): Boolean = wishCurrent
        override fun isTargetCurrentDevice(address: String): Boolean = targetIsCurrent
        override fun forgetRemovedDevice() { forgetCalls += 1 }
        override fun clearRememberedDevice() { clearCalls += 1 }
        override fun restoreWish(address: String, wish: ConnectionWish) { restoreCalls += 1 }
    }

    @Test
    fun `removing the current device clears its connection and memory`() {
        val access = FakeAccess(targetIsCurrent = true)
        val action = UnpairOutcomeApplier.apply(UnpairOutcome.REMOVED, "AA:BB", activeWish, access)
        assertEquals(UnpairAppliedAction.APPLIED_REMOVED_CURRENT, action)
        assertEquals(1, access.forgetCalls)
        assertEquals(1, access.clearCalls)
    }

    @Test
    fun `removing another device leaves the current connection untouched`() {
        // P1-1：删除设备 B 成功，绝不能关掉当前 iPhone A 的 GATT。
        val access = FakeAccess(targetIsCurrent = false)
        val action = UnpairOutcomeApplier.apply(UnpairOutcome.REMOVED, "BB:BB", activeWish, access)
        assertEquals(UnpairAppliedAction.LEFT_CURRENT_CONNECTION_UNTOUCHED, action)
        assertEquals(0, access.forgetCalls)
        assertEquals(0, access.clearCalls)
        assertEquals(0, access.restoreCalls)
    }

    @Test
    fun `stale wish skips restore so late result cannot override a newer user action`() {
        // P1-4：等待期间用户断开或切换设备，旧快照失效。
        val access = FakeAccess(wishCurrent = false)
        val action = UnpairOutcomeApplier.apply(
            UnpairOutcome.STILL_BONDED_RESTORED, "AA:BB", activeWish, access,
        )
        assertEquals(UnpairAppliedAction.SKIPPED_STALE_WISH, action)
        assertEquals(0, access.restoreCalls)
        assertEquals(0, access.forgetCalls)
    }

    @Test
    fun `target switched during wait leaves the new device untouched`() {
        val access = FakeAccess(targetIsCurrent = false)
        val action = UnpairOutcomeApplier.apply(
            UnpairOutcome.STILL_BONDED_RESTORED, "AA:BB", activeWish, access,
        )
        assertEquals(UnpairAppliedAction.LEFT_CURRENT_CONNECTION_UNTOUCHED, action)
        assertEquals(0, access.restoreCalls)
    }

    @Test
    fun `current wish and current target restore exactly once`() {
        val access = FakeAccess()
        val action = UnpairOutcomeApplier.apply(
            UnpairOutcome.STILL_BONDED_RESTORED, "AA:BB", activeWish, access,
        )
        assertEquals(UnpairAppliedAction.APPLIED_RESTORE, action)
        assertEquals(1, access.restoreCalls)
    }

    @Test
    fun `paused and confirming outcomes never write connection state`() {
        listOf(UnpairOutcome.STILL_BONDED_PAUSED, UnpairOutcome.CONFIRMING).forEach { outcome ->
            val access = FakeAccess()
            val action = UnpairOutcomeApplier.apply(outcome, "AA:BB", activeWish, access)
            assertTrue(
                action == UnpairAppliedAction.LEFT_PAUSED ||
                    action == UnpairAppliedAction.AWAITING_CONFIRMATION,
            )
            assertEquals(0, access.forgetCalls)
            assertEquals(0, access.clearCalls)
            assertEquals(0, access.restoreCalls)
        }
        assertFalse(UnpairOutcome.CONFIRMING == UnpairOutcome.REMOVED)
    }
    @Test
    fun `only one unpair may run at a time`() {
        // 复审 P1：共享窗口与意愿都是单值，两个解绑并发会互相覆盖目标、提前解除约束。
        val gate = UnpairOperationGate()

        assertTrue(gate.tryEnter())
        assertFalse(gate.tryEnter())
        assertFalse(gate.tryEnter())

        gate.leave()

        assertTrue(gate.tryEnter())
        gate.leave()
    }

    @Test
    fun `a late removal result stops the service only when it still applies`() {
        // 复审 P1：结果排队期间用户换了设备，迟到的「已删除当前设备」不得停掉新连接。
        assertTrue(
            UnpairDeliveryPolicy.isStillApplicable(
                UnpairAppliedAction.APPLIED_REMOVED_CURRENT,
                requestEpoch = 5L,
                currentEpoch = 5L,
            ),
        )
        assertFalse(
            UnpairDeliveryPolicy.isStillApplicable(
                UnpairAppliedAction.APPLIED_REMOVED_CURRENT,
                requestEpoch = 5L,
                currentEpoch = 6L,
            ),
        )
    }

    @Test
    fun `an unreadable bond list is never treated as a confirmed removal`() {
        // 复审 P1-4：蓝牙关闭、无权限、读取失败、空列表都不能签收成「已解绑」。
        val target = "AA:BB:CC:DD:EE:FF"
        assertEquals(
            BondPresence.UNKNOWN,
            BondPresenceReader.resolve(true, false, listOf(target), target),
        )
        assertEquals(
            BondPresence.UNKNOWN,
            BondPresenceReader.resolve(false, true, listOf(target), target),
        )
        assertEquals(
            BondPresence.UNKNOWN,
            BondPresenceReader.resolve(true, true, null, target),
        )
        assertEquals(
            BondPresence.UNKNOWN,
            BondPresenceReader.resolve(true, true, emptyList(), target),
        )
    }

    @Test
    fun `a readable list without the device is a confirmed removal`() {
        val target = "AA:BB:CC:DD:EE:FF"
        assertEquals(
            BondPresence.GONE,
            BondPresenceReader.resolve(true, true, listOf("11:22:33:44:55:66"), target),
        )
        assertEquals(
            BondPresence.STILL_BONDED,
            BondPresenceReader.resolve(true, true, listOf("aa:bb:cc:dd:ee:ff"), target),
        )
    }

    @Test
    fun `unknown presence outranks a vanished device in the outcome policy`() {
        assertEquals(
            UnpairOutcome.CONFIRMING,
            UnpairRecoveryPolicy.resolve(UnpairAttemptResult.REJECTED, BondPresence.UNKNOWN, activeWish),
        )
        assertEquals(
            UnpairOutcome.CONFIRMING,
            UnpairRecoveryPolicy.resolve(UnpairAttemptResult.TIMEOUT, BondPresence.UNKNOWN, activeWish),
        )
    }

    @Test
    fun `a rejected removal whose device vanished stays unconfirmed`() {
        // 系统拒绝了删除请求、列表里却查不到设备：证据矛盾，不能报成功。
        assertEquals(
            UnpairOutcome.CONFIRMING,
            UnpairRecoveryPolicy.resolve(UnpairAttemptResult.REJECTED, BondPresence.GONE, activeWish),
        )
    }

    // ---- fix5 / 复审 P1-2：settle 不能把矛盾结论转成成功 ----

    @Test
    fun `rejected removal with persistently missing list never falsely succeeds`() = runBlocking {
        // P1-2：系统明确拒绝 + 列表持续缺失（GONE）自相矛盾。即便下一轮读取相同信息，
        // settle 复用同一套策略也应维持 CONFIRMING，绝不能签收成 REMOVED。
        val port = FakePort(
            accepted = false,
            waitState = BondStateSample.BONDED,
            presence = BondPresence.GONE,
        )
        assertEquals(UnpairOutcome.CONFIRMING, coordinator(port, settle = 200).execute())
    }

    @Test
    fun `rejected removal later backed by reliable BOND_NONE settles as removed`() = runBlocking {
        // P1-2 覆盖：明确拒绝 + 列表缺失先维持不确定；后续拿到可靠 BOND_NONE 证据再落定 REMOVED。
        // lateAfterCalls 设大，保证 waitForRemoval 阶段（~4 次轮询）仍读到 BONDED（attempt 保持 REJECTED），
        // 真正的 BOND_NONE 只在 settle 阶段出现，从而真正走 settle 路径。
        val port = FakePort(
            accepted = false,
            waitState = BondStateSample.BONDED,
            presence = BondPresence.GONE,
            lateState = BondStateSample.NONE,
            lateAfterCalls = 10,
        )
        assertEquals(UnpairOutcome.REMOVED, coordinator(port, settle = 300).execute())
    }

    // ---- fix9 P1-2：把「已接受但未定」和「明确拒绝仍配对」分开建模 ----

    @Test
    fun `the two kinds of uncertainty are modelled separately`() {
        // 这两种不确定方向相反：前者不能因「还在列表里」收口，后者不能因「列表里读不到」收口。
        // 混成一个布尔量，后续就判不出该等哪一种证据。
        assertEquals(
            PendingBondCertainty.CONTRADICTED,
            UnpairRecoveryPolicy.certaintyOf(UnpairAttemptResult.REJECTED, BondPresence.GONE),
        )
        assertEquals(
            PendingBondCertainty.AWAITING,
            UnpairRecoveryPolicy.certaintyOf(UnpairAttemptResult.TIMEOUT, BondPresence.STILL_BONDED),
        )
        // 读不到（无权限 / 蓝牙关 / 读取异常）只是「没有可靠读数」，任何可靠读数都能收口。
        assertEquals(
            PendingBondCertainty.SETTLED,
            UnpairRecoveryPolicy.certaintyOf(UnpairAttemptResult.TIMEOUT, BondPresence.UNKNOWN),
        )
        assertEquals(
            PendingBondCertainty.SETTLED,
            UnpairRecoveryPolicy.certaintyOf(UnpairAttemptResult.REJECTED, BondPresence.UNKNOWN),
        )
        // 结论已确定时不需要额外证据。
        assertEquals(
            PendingBondCertainty.SETTLED,
            UnpairRecoveryPolicy.certaintyOf(UnpairAttemptResult.REMOVED, BondPresence.GONE),
        )
    }

    @Test
    fun `the coordinator reports why an unsettled result is unsettled`() = runBlocking {
        val acceptedButPending = coordinator(
            FakePort(
                accepted = true,
                waitState = BondStateSample.BONDED,
                presence = BondPresence.STILL_BONDED,
            ),
            settle = 20,
        )
        assertEquals(UnpairOutcome.CONFIRMING, acceptedButPending.execute())
        assertEquals(PendingBondCertainty.AWAITING, acceptedButPending.lastCertainty)

        val contradicted = coordinator(
            FakePort(
                accepted = false,
                waitState = BondStateSample.BONDED,
                presence = BondPresence.GONE,
            ),
            settle = 20,
        )
        assertEquals(UnpairOutcome.CONFIRMING, contradicted.execute())
        assertEquals(PendingBondCertainty.CONTRADICTED, contradicted.lastCertainty)

        val cleanRemoval = coordinator(FakePort(accepted = true, waitState = BondStateSample.NONE))
        assertEquals(UnpairOutcome.REMOVED, cleanRemoval.execute())
        assertEquals(PendingBondCertainty.SETTLED, cleanRemoval.lastCertainty)
    }
}
