package com.shuangqiao.ancsdetector.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 统一状态模型 v4 的行为测试。
 *
 * 断言的是 Codex《fix10 v3 模型复审结论》逐条点出的反例，**不是**源码字符串、
 * 也不是某个分支的实现细节：同一条交错走的是同一条转移函数，改实现只要语义不变，测试仍然成立。
 */
class UnpairStateModelTest {
    private val addr = "AA:BB:CC:DD:EE:FF"
    private val other = "11:22:33:44:55:66"
    private val t0 = 1_000_000L
    private val op = 7L

    private fun reading(
        evidence: BondEvidence,
        address: String = addr,
        operationId: Long = op,
        wishVersion: Long = 1L,
        sampledAtMillis: Long = t0 + 1_000L,
        serviceAvailable: Boolean = true,
    ): BondReading = BondReading(evidence, address, operationId, wishVersion, sampledAtMillis, serviceAvailable)

    private fun weak(): List<BondEvidence> = listOf(
        BondEvidence.LIST_ABSENT,
        BondEvidence.LIST_PRESENT,
        BondEvidence.IN_FLIGHT,
        BondEvidence.UNREADABLE,
    )

    private fun opened(
        existing: UnpairState? = null,
        address: String = addr,
        operationId: Long = op,
        wishVersion: Long = 1L,
    ): UnpairState = UnpairStateModel.onRequestRemoval(existing, address, operationId, wishVersion, t0).state

    /** 走到「事务未终结」：窗口以一次弱读数收场。 */
    private fun awaiting(
        request: RemovalRequestOutcome = RemovalRequestOutcome.ACCEPTED,
        debt: Boolean = false,
        debtWishVersion: Long = 1L,
        wishVersion: Long = 1L,
    ): UnpairState {
        val closed = UnpairStateModel.onWindowClosed(
            opened(wishVersion = wishVersion),
            reading(BondEvidence.UNREADABLE, wishVersion = wishVersion, sampledAtMillis = t0),
            request = request,
            currentWishVersion = wishVersion,
            currentAddress = addr,
            nowMillis = t0,
        ).state
        return if (debt) closed.copy(debt = true, debtWishVersion = debtWishVersion) else closed
    }

    /** 收口成「已解绑」，副作用尚未执行。 */
    private fun removed(accepted: Boolean = true): UnpairState = UnpairStateModel.onEvidence(
        awaiting(request = if (accepted) RemovalRequestOutcome.ACCEPTED else RemovalRequestOutcome.REJECTED),
        reading(BondEvidence.NONE_CONFIRMED, sampledAtMillis = t0 + 2_000L),
        currentWishVersion = 1L,
        currentAddress = addr,
        nowMillis = t0 + 2_000L,
    ).state

    // ================================================================ 事务 vs 读数

    @Test
    fun `window closed with an accepted bonded reading leaves the window and waits`() {
        // v3 复审 P1-1：v3 在窗口收场读到"仍配对"时把 WINDOW_OPEN 原样返回，
        // 事务永久卡在窗口状态、也没安排核对。这里必须转入等待。
        val closed = UnpairStateModel.onWindowClosed(
            opened(),
            reading(BondEvidence.BONDED_CONFIRMED, sampledAtMillis = t0),
            request = RemovalRequestOutcome.ACCEPTED,
            currentWishVersion = 1L,
            currentAddress = addr,
            nowMillis = t0,
        )
        assertEquals(UnpairPhase.AWAITING_STRONG, closed.state.phase)
        assertEquals(RemovalAcceptance.IN_FLIGHT, closed.state.acceptance)
        assertTrue(closed.actions.contains(UnpairAction.SCHEDULE_DEADLINE))

        // 之后迟到的 BOND_NONE 仍然能收口——卡死的窗口会让这条证据永远进不来。
        val settled = UnpairStateModel.onEvidence(
            closed.state,
            reading(BondEvidence.NONE_CONFIRMED, sampledAtMillis = t0 + 20_000L),
            currentWishVersion = 1L,
            currentAddress = addr,
            nowMillis = t0 + 20_000L,
        )
        assertEquals(UnpairPhase.REMOVED, settled.state.phase)
    }

    @Test
    fun `window closed with a rejected bonded reading concludes bonded`() {
        val closed = UnpairStateModel.onWindowClosed(
            opened(),
            reading(BondEvidence.BONDED_CONFIRMED, sampledAtMillis = t0),
            request = RemovalRequestOutcome.REJECTED,
            currentWishVersion = 1L,
            currentAddress = addr,
            nowMillis = t0,
        )
        assertEquals(UnpairPhase.BONDED, closed.state.phase)
        assertEquals(RemovalAcceptance.REJECTED, closed.state.acceptance)
    }

    @Test
    fun `an accepted removal that still reads bonded does not conclude`() {
        val after = UnpairStateModel.onEvidence(
            awaiting(),
            reading(BondEvidence.BONDED_CONFIRMED, sampledAtMillis = t0 + 2_000L),
            currentWishVersion = 1L,
            currentAddress = addr,
            nowMillis = t0 + 2_000L,
        )
        assertEquals(UnpairPhase.AWAITING_STRONG, after.state.phase)
        assertTrue(after.actions.isEmpty())
        assertTrue(after.state.deferred.isEmpty)
    }

    @Test
    fun `a rejected removal that still reads bonded does conclude`() {
        val after = UnpairStateModel.onEvidence(
            awaiting(request = RemovalRequestOutcome.REJECTED),
            reading(BondEvidence.BONDED_CONFIRMED, sampledAtMillis = t0 + 2_000L),
            currentWishVersion = 1L,
            currentAddress = addr,
            nowMillis = t0 + 2_000L,
        )
        assertEquals(UnpairPhase.BONDED, after.state.phase)
    }

    @Test
    fun `the accepted bonded sequence survives a process restart`() {
        val restarted = UnpairStateModel.onRestore(awaiting(), 1L, addr, t0 + 20_000L)
        assertEquals(UnpairPhase.AWAITING_STRONG, restarted.state.phase)
        assertEquals(RemovalAcceptance.IN_FLIGHT, restarted.state.acceptance)

        val settled = UnpairStateModel.onEvidence(
            restarted.state,
            reading(BondEvidence.NONE_CONFIRMED, sampledAtMillis = t0 + 25_000L),
            currentWishVersion = 1L,
            currentAddress = addr,
            nowMillis = t0 + 25_000L,
        )
        assertEquals(UnpairPhase.REMOVED, settled.state.phase)
    }

    @Test
    fun `restore mid window treats the request as still in flight`() {
        val restarted = UnpairStateModel.onRestore(opened(), 1L, addr, t0 + 3_000L)
        assertEquals(RemovalAcceptance.IN_FLIGHT, restarted.state.acceptance)
        assertEquals(UnpairPhase.AWAITING_STRONG, restarted.state.phase)
        assertTrue(restarted.state.requestMayHaveBeenSent)
    }

    // ================================================================ 重试不丢事实

    @Test
    fun `a retry keeps the accepted request in flight fact`() {
        // v3 复审 P1-2：第一次已接受、用户重试一次被拒，不能因此断言"解绑没成功"。
        val retried = UnpairStateModel.onRequestRemoval(
            awaiting(),
            addr,
            op + 1,
            1L,
            t0 + 30_000L,
        )
        assertEquals(op, retried.state.operationId)
        assertEquals(RemovalAcceptance.IN_FLIGHT, retried.state.acceptance)

        val closed = UnpairStateModel.onWindowClosed(
            retried.state,
            reading(BondEvidence.BONDED_CONFIRMED, sampledAtMillis = t0 + 31_000L),
            request = RemovalRequestOutcome.REJECTED,
            currentWishVersion = 1L,
            currentAddress = addr,
            nowMillis = t0 + 31_000L,
        )
        assertEquals(UnpairPhase.AWAITING_STRONG, closed.state.phase)
        assertEquals(RemovalAcceptance.IN_FLIGHT, closed.state.acceptance)
    }

    @Test
    fun `a fresh transaction after a rejected attempt starts from not sent`() {
        val bonded = UnpairStateModel.onWindowClosed(
            opened(),
            reading(BondEvidence.BONDED_CONFIRMED, sampledAtMillis = t0),
            request = RemovalRequestOutcome.REJECTED,
            currentWishVersion = 1L,
            currentAddress = addr,
            nowMillis = t0,
        ).state
        val second = UnpairStateModel.onRequestRemoval(bonded, addr, op + 5, 2L, t0 + 10_000L)
        assertEquals(RemovalAcceptance.NOT_SENT, second.state.acceptance)
        assertEquals(op + 5, second.state.operationId)
    }

    @Test
    fun `a retry keeps the operation identity so in flight readings stay valid`() {
        val retried = UnpairStateModel.onRequestRemoval(awaiting(), addr, op + 9, 1L, t0 + 30_000L).state
        assertEquals(op, retried.operationId)
        assertEquals(t0, retried.openedAtMillis)
    }

    // ================================================================ 归属校验

    @Test
    fun `a reading for another device is refused`() {
        val after = UnpairStateModel.onEvidence(
            awaiting(),
            reading(BondEvidence.NONE_CONFIRMED, address = other, sampledAtMillis = t0 + 2_000L),
            currentWishVersion = 1L,
            currentAddress = other,
            nowMillis = t0 + 2_000L,
        )
        assertTrue(after.refused)
        assertEquals(UnpairPhase.AWAITING_STRONG, after.state.phase)
    }

    @Test
    fun `a reading from another operation is refused`() {
        val after = UnpairStateModel.onEvidence(
            awaiting(),
            reading(BondEvidence.NONE_CONFIRMED, operationId = op + 1, sampledAtMillis = t0 + 2_000L),
            currentWishVersion = 1L,
            currentAddress = addr,
            nowMillis = t0 + 2_000L,
        )
        assertTrue(after.refused)
    }

    @Test
    fun `a reading sampled before the operation opened is refused`() {
        val after = UnpairStateModel.onEvidence(
            awaiting(),
            reading(BondEvidence.NONE_CONFIRMED, sampledAtMillis = t0 - 1_000L),
            currentWishVersion = 1L,
            currentAddress = addr,
            nowMillis = t0 + 2_000L,
        )
        assertTrue(after.refused)
    }

    @Test
    fun `a reading issued under an older wish is refused`() {
        val stale = UnpairStateModel.onEvidence(
            awaiting(wishVersion = 2L),
            reading(BondEvidence.NONE_CONFIRMED, wishVersion = 1L, sampledAtMillis = t0 + 2_000L),
            currentWishVersion = 2L,
            currentAddress = addr,
            nowMillis = t0 + 2_000L,
        )
        assertTrue(stale.refused)
    }

    @Test
    fun `window closed with another device reading is refused`() {
        val closed = UnpairStateModel.onWindowClosed(
            opened(),
            reading(BondEvidence.NONE_CONFIRMED, address = other, sampledAtMillis = t0),
            request = RemovalRequestOutcome.ACCEPTED,
            currentWishVersion = 1L,
            currentAddress = other,
            nowMillis = t0,
        )
        assertTrue(closed.refused)
        assertEquals(UnpairPhase.WINDOW_OPEN, closed.state.phase)
    }

    @Test
    fun `window closed with a stale sample is refused`() {
        val closed = UnpairStateModel.onWindowClosed(
            opened(),
            reading(BondEvidence.NONE_CONFIRMED, sampledAtMillis = t0 - 5_000L),
            request = RemovalRequestOutcome.ACCEPTED,
            currentWishVersion = 1L,
            currentAddress = addr,
            nowMillis = t0,
        )
        assertTrue(closed.refused)
        assertEquals(UnpairPhase.WINDOW_OPEN, closed.state.phase)
    }

    @Test
    fun `window closed with a foreign operation is refused`() {
        val closed = UnpairStateModel.onWindowClosed(
            opened(),
            reading(BondEvidence.NONE_CONFIRMED, operationId = op + 3, sampledAtMillis = t0),
            request = RemovalRequestOutcome.ACCEPTED,
            currentWishVersion = 1L,
            currentAddress = addr,
            nowMillis = t0,
        )
        assertTrue(closed.refused)
        assertEquals(UnpairPhase.WINDOW_OPEN, closed.state.phase)
    }

    @Test
    fun `an unbonded reading taken while the bluetooth service is down does not settle`() {
        // AOSP 在服务不可用的路径上也可能返回 BOND_NONE：那不是证据。
        val after = UnpairStateModel.onEvidence(
            awaiting(),
            reading(BondEvidence.NONE_CONFIRMED, sampledAtMillis = t0 + 2_000L, serviceAvailable = false),
            currentWishVersion = 1L,
            currentAddress = addr,
            nowMillis = t0 + 2_000L,
        )
        assertEquals(UnpairPhase.AWAITING_STRONG, after.state.phase)
        assertTrue(after.state.deferred.isEmpty)
    }

    @Test
    fun `a valid window close with strong evidence settles`() {
        val closed = UnpairStateModel.onWindowClosed(
            opened(),
            reading(BondEvidence.NONE_CONFIRMED, sampledAtMillis = t0),
            request = RemovalRequestOutcome.ACCEPTED,
            currentWishVersion = 1L,
            currentAddress = addr,
            nowMillis = t0,
        )
        assertFalse(closed.refused)
        assertEquals(UnpairPhase.REMOVED, closed.state.phase)
        assertTrue(closed.actions.contains(UnpairAction.CHECK_EFFECT_GUARD))
        assertFalse(closed.actions.contains(UnpairAction.FORGET_DEVICE))
    }

    @Test
    fun `a valid window close with weak evidence keeps awaiting`() {
        for (evidence in weak()) {
            val closed = UnpairStateModel.onWindowClosed(
                opened(),
                reading(evidence, sampledAtMillis = t0),
                request = RemovalRequestOutcome.ACCEPTED,
                currentWishVersion = 1L,
                currentAddress = addr,
                nowMillis = t0,
            )
            assertEquals(evidence.name, UnpairPhase.AWAITING_STRONG, closed.state.phase)
        }
    }

    @Test
    fun `window closed with weak evidence cannot forget or restore`() {
        val closed = UnpairStateModel.onWindowClosed(
            opened(existing = awaiting(debt = true)),
            reading(BondEvidence.LIST_ABSENT, sampledAtMillis = t0 + 1_000L),
            request = RemovalRequestOutcome.ACCEPTED,
            currentWishVersion = 1L,
            currentAddress = addr,
            nowMillis = t0 + 1_000L,
        )
        assertFalse(closed.actions.contains(UnpairAction.FORGET_DEVICE))
        assertFalse(closed.actions.contains(UnpairAction.RESTORE_DEBT))
        assertTrue(closed.state.debt)
        assertTrue(closed.actions.contains(UnpairAction.SCHEDULE_DEADLINE))
    }

    // ================================================================ 守卫与回执身份

    @Test
    fun `forget device requires a guard check before it runs`() {
        val settled = removed()
        assertEquals(PendingEffect.FORGET_DEVICE, settled.deferred.effect)
        assertEquals(EffectGuard.TARGET_STILL_UNBONDED, settled.deferred.guard)
        assertEquals(addr, settled.deferred.address)

        val guarded = UnpairStateModel.onEffectGuardChecked(
            settled,
            settled.deferred.ticket(),
            GuardOutcome.SATISFIED,
            t0 + 3_000L,
        )
        assertEquals(listOf(UnpairAction.FORGET_DEVICE), guarded.actions)
    }

    @Test
    fun `a stale guard result cannot release a newer effect`() {
        // v3 复审 P1-3：旧守卫回执迟到时，不许用它放行一个全新的动作。
        val first = removed()
        val staleTicket = first.deferred.ticket()
        val newer = first.copy(deferred = first.deferred.copy(operationId = first.operationId + 1))

        val out = UnpairStateModel.onEffectGuardChecked(newer, staleTicket, GuardOutcome.SATISFIED, t0 + 5_000L)
        assertTrue(out.refused)
        assertTrue(out.actions.isEmpty())
        assertEquals(PendingEffect.FORGET_DEVICE, out.state.deferred.effect)
    }

    @Test
    fun `a stale completion receipt cannot clear a newer effect`() {
        val current = removed()
        val staleTicket = current.deferred.ticket()
        val newer = current.copy(deferred = current.deferred.copy(operationId = current.operationId + 1))

        val out = UnpairStateModel.onEffectApplied(newer, staleTicket)
        assertTrue(out.refused)
        assertEquals(PendingEffect.FORGET_DEVICE, out.state.deferred.effect)
    }

    @Test
    fun `a superseded target silently drops the old action`() {
        // 复审决策 3：旧动作被新意愿取代 → 安全作废，不必打扰用户。
        val state = removed()
        val out = UnpairStateModel.onEffectGuardChecked(
            state,
            state.deferred.ticket(),
            GuardOutcome.TARGET_SUPERSEDED,
            t0 + 5_000L,
        )
        assertTrue(out.state.deferred.isEmpty)
        assertFalse(out.actions.contains(UnpairAction.FORGET_DEVICE))
        assertFalse(out.actions.contains(UnpairAction.ASK_USER))
        assertEquals(UnpairPhase.REMOVED, out.state.phase)
    }

    @Test
    fun `an inconclusive guard keeps the action and asks the user`() {
        val state = removed()
        val out = UnpairStateModel.onEffectGuardChecked(
            state,
            state.deferred.ticket(),
            GuardOutcome.INCONCLUSIVE,
            t0 + 5_000L,
        )
        assertEquals(PendingEffect.FORGET_DEVICE, out.state.deferred.effect)
        assertTrue(out.actions.contains(UnpairAction.ASK_USER))
        assertTrue(out.actions.contains(UnpairAction.SCHEDULE_DEADLINE))
        assertEquals(t0 + 5_000L + UnpairStateModel.DEADLINE_MILLIS, out.state.nextCheckAtMillis)

        // 到点重新核对守卫，而不是重新下结论
        val due = UnpairStateModel.onDeadline(out.state, t0 + 5_000L + UnpairStateModel.DEADLINE_MILLIS)
        assertEquals(listOf(UnpairAction.CHECK_EFFECT_GUARD), due.actions)
    }

    @Test
    fun `a contradicted conclusion stops the cleanup and asks the user`() {
        val state = removed()
        val out = UnpairStateModel.onEffectGuardChecked(
            state,
            state.deferred.ticket(),
            GuardOutcome.CONTRADICTED,
            t0 + 5_000L,
        )
        assertEquals(UnpairPhase.NEEDS_USER, out.state.phase)
        assertTrue(out.state.deferred.isEmpty)
        assertFalse(out.actions.contains(UnpairAction.FORGET_DEVICE))
        assertTrue(out.actions.contains(UnpairAction.ASK_USER))
    }

    @Test
    fun `a contradicted reconnect drops the debt`() {
        val bonded = UnpairStateModel.onEvidence(
            awaiting(request = RemovalRequestOutcome.REJECTED, debt = true),
            reading(BondEvidence.BONDED_CONFIRMED, sampledAtMillis = t0 + 2_000L),
            currentWishVersion = 1L,
            currentAddress = addr,
            nowMillis = t0 + 2_000L,
        ).state
        assertEquals(PendingEffect.RESTORE_DEBT, bonded.deferred.effect)

        val out = UnpairStateModel.onEffectGuardChecked(
            bonded,
            bonded.deferred.ticket(),
            GuardOutcome.CONTRADICTED,
            t0 + 3_000L,
        )
        assertFalse(out.state.debt)
        assertTrue(out.state.deferred.isEmpty)
        assertFalse(out.actions.contains(UnpairAction.RESTORE_DEBT))
    }

    @Test
    fun `a restored pending forget asks for the guard again`() {
        val restored = UnpairStateModel.onRestore(removed(), 1L, addr, t0 + 600_000L)
        assertEquals(listOf(UnpairAction.CHECK_EFFECT_GUARD), restored.actions)
        assertFalse(restored.requiresDurableState)
        assertEquals(PendingEffect.FORGET_DEVICE, restored.state.deferred.effect)
    }

    @Test
    fun `applying the effect clears the marker so the next restore is silent`() {
        val state = removed()
        val applied = UnpairStateModel.onEffectApplied(state, state.deferred.ticket())
        assertTrue(applied.state.deferred.isEmpty)
        assertTrue(UnpairStateModel.onRestore(applied.state, 1L, addr, t0 + 60_000L).actions.isEmpty())
        assertTrue(UnpairStateModel.onEffectApplied(applied.state, state.deferred.ticket()).refused)
    }

    // ================================================================ 新事务不覆盖副作用

    @Test
    fun `a new window is refused while an effect is still owed`() {
        val refused = UnpairStateModel.onRequestRemoval(removed(), addr, op + 1, 2L, t0 + 4_000L)
        assertTrue(refused.refused)
        assertEquals(UnpairPhase.REMOVED, refused.state.phase)
        assertEquals(op, refused.state.operationId)
        assertEquals(listOf(UnpairAction.CHECK_EFFECT_GUARD), refused.actions)
    }

    @Test
    fun `after the effect is applied a new window opens normally`() {
        val state = removed()
        val applied = UnpairStateModel.onEffectApplied(state, state.deferred.ticket())
        val reopened = UnpairStateModel.onRequestRemoval(applied.state, addr, op + 1, 2L, t0 + 5_000L)
        assertFalse(reopened.refused)
        assertEquals(UnpairPhase.WINDOW_OPEN, reopened.state.phase)
        assertEquals(op + 1, reopened.state.operationId)
    }

    // ================================================================ 等待起点

    @Test
    fun `retry keeps the original awaiting start`() {
        val retried = UnpairStateModel.onUserRetry(awaiting(), addr, t0 + 70_000L)
        assertEquals(t0, retried.state.awaitingSinceMillis)
        assertTrue(retried.actions.contains(UnpairAction.READ_STRONG_EVIDENCE))
    }

    @Test
    fun `a second window close does not reset the awaiting start`() {
        val second = UnpairStateModel.onRequestRemoval(awaiting(), addr, op, 1L, t0 + 30_000L)
        assertEquals(t0, second.state.awaitingSinceMillis)

        val closedAgain = UnpairStateModel.onWindowClosed(
            second.state,
            reading(BondEvidence.UNREADABLE, sampledAtMillis = t0 + 30_000L),
            request = RemovalRequestOutcome.REJECTED,
            currentWishVersion = 1L,
            currentAddress = addr,
            nowMillis = t0 + 30_000L,
        )
        assertEquals(t0, closedAgain.state.awaitingSinceMillis)
        assertEquals(t0 + UnpairStateModel.DEADLINE_MILLIS, closedAgain.state.nextCheckAtMillis)
    }

    @Test
    fun `a stale awaiting start fires the deadline immediately`() {
        val stale = awaiting().copy(
            awaitingSinceMillis = t0 - 600_000L,
            nextCheckAtMillis = t0 - 540_000L,
        )
        val due = UnpairStateModel.onDeadline(stale, t0)
        assertTrue(due.actions.contains(UnpairAction.READ_STRONG_EVIDENCE))
        assertEquals(t0 - 600_000L, due.state.awaitingSinceMillis)
    }

    @Test
    fun `retry twice in a row only reads once`() {
        val first = UnpairStateModel.onUserRetry(awaiting(), addr, t0 + 70_000L)
        val second = UnpairStateModel.onUserRetry(first.state, addr, t0 + 70_500L)
        assertTrue(second.actions.isEmpty())
        assertEquals(first.state, second.state)
    }

    @Test
    fun `retry refuses a record for another device`() {
        val retried = UnpairStateModel.onUserRetry(awaiting(), other, t0 + 70_000L)
        assertTrue(retried.refused)
        assertTrue(retried.actions.isEmpty())
    }

    @Test
    fun `the model says when a recheck may be requested`() {
        // 复审决策 2：按钮可用性由模型 + 运行环境派生，不写成持久业务状态。
        val state = awaiting()
        assertTrue(state.canRequestRecheck(t0 + 61_000L))
        val retried = UnpairStateModel.onUserRetry(state, addr, t0 + 61_000L).state
        assertFalse(retried.canRequestRecheck(t0 + 61_500L))
        assertTrue(retried.canRequestRecheck(t0 + 72_000L))
        // v4 复审 P1-D：终态但副作用还没落地时必须允许催一次，否则"请用户处理"是空话。
        val settled = removed()
        assertTrue(settled.canRequestRecheck(t0 + 72_000L))
        val applied = UnpairStateModel.onEffectApplied(settled, settled.deferred.ticket()).state
        assertFalse(applied.canRequestRecheck(t0 + 72_000L))
        // v4 复审 P1-B：窗口内有解绑请求可能还在跑，一律不允许改阶段。
        assertFalse(opened().canRequestRecheck(t0 + 1_000L))
    }

    @Test
    fun `restore re-anchors the deadline from the persisted start`() {
        val persisted = awaiting().copy(awaitingSinceMillis = t0 - 600_000L, nextCheckAtMillis = 0L)
        val restored = UnpairStateModel.onRestore(persisted, 1L, addr, t0)
        assertEquals(t0 - 600_000L, restored.state.awaitingSinceMillis)
        assertEquals(t0 - 540_000L, restored.state.nextCheckAtMillis)
    }

    @Test
    fun `restore does not reset the strong read budget`() {
        val readOnce = UnpairStateModel.onDeadline(awaiting(), t0 + 61_000L).state
        assertEquals(1, readOnce.strongReads)
        val restored = UnpairStateModel.onRestore(readOnce, 1L, addr, t0 + 62_000L)
        assertEquals(1, restored.state.strongReads)
        assertTrue(restored.actions.contains(UnpairAction.SCHEDULE_DEADLINE))
    }

    // ================================================================ 期限与弱证据

    @Test
    fun `the deadline asks for strong evidence and never declares success by time`() {
        var state = awaiting()
        state = UnpairStateModel.onDeadline(state, t0 + 61_000L).state
        state = UnpairStateModel.onDeadline(state, t0 + 71_000L).state
        val gaveUp = UnpairStateModel.onDeadline(state, t0 + 81_000L)

        assertEquals(UnpairPhase.NEEDS_USER, gaveUp.state.phase)
        assertTrue(gaveUp.actions.contains(UnpairAction.ASK_USER))
        assertFalse(gaveUp.actions.contains(UnpairAction.FORGET_DEVICE))
    }

    @Test
    fun `an in flight transaction ends at needs user when nothing settles it`() {
        var state = awaiting()
        repeat(3) { state = UnpairStateModel.onDeadline(state, t0 + 61_000L * (it + 1)).state }
        assertEquals(UnpairPhase.NEEDS_USER, state.phase)
        assertEquals(RemovalAcceptance.IN_FLIGHT, state.acceptance)
        assertEquals(UnpairStateModel.MAX_STRONG_READS, state.strongReads)
    }

    @Test
    fun `weak reads change nothing`() {
        val state = awaiting(debt = true)
        for (evidence in weak()) {
            val after = UnpairStateModel.onEvidence(
                state,
                reading(evidence, sampledAtMillis = t0 + 2_000L),
                currentWishVersion = 1L,
                currentAddress = addr,
                nowMillis = t0 + 2_000L,
            )
            assertEquals(evidence.name, UnpairPhase.AWAITING_STRONG, after.state.phase)
            assertTrue(evidence.name, after.actions.isEmpty())
        }
    }

    // ================================================================ 欠账与用户意愿

    @Test
    fun `a user connect does not clear the debt by itself`() {
        val connected = UnpairStateModel.onUserConnect(awaiting(debt = true), addr, 2L, t0 + 1_000L)
        assertTrue(connected.state.debt)
        assertTrue(connected.state.debtClaimPending)
        assertEquals(2L, connected.state.debtClaimWishVersion)
        assertEquals(UnpairPhase.AWAITING_STRONG, connected.state.phase)
    }

    @Test
    fun `a taken over connect consumes the debt`() {
        val claimed = UnpairStateModel.onUserConnect(awaiting(debt = true), addr, 2L, t0 + 1_000L).state
        val taken = UnpairStateModel.onConnectAttemptResult(claimed, 2L, tookOver = true, nowMillis = t0 + 2_000L)
        assertFalse(taken.state.debt)
        assertFalse(taken.state.debtClaimPending)
    }

    @Test
    fun `a failed connect keeps the debt while the transaction is open`() {
        val claimed = UnpairStateModel.onUserConnect(awaiting(debt = true), addr, 2L, t0 + 1_000L).state
        val failed = UnpairStateModel.onConnectAttemptResult(claimed, 2L, tookOver = false, nowMillis = t0 + 2_000L)
        assertTrue(failed.state.debt)
        assertFalse(failed.state.debtClaimPending)
        assertTrue(failed.state.deferred.isEmpty)
    }

    @Test
    fun `a pending claim keeps the debt until the connection layer answers`() {
        // v3 复审 P1-4：认领未回执时不许把 debt 清成 false，否则进程一死就没人负责了。
        val claimed = UnpairStateModel.onUserConnect(
            awaiting(request = RemovalRequestOutcome.REJECTED, debt = true),
            addr,
            2L,
            t0 + 1_000L,
        ).state
        val bonded = UnpairStateModel.onEvidence(
            claimed,
            reading(BondEvidence.BONDED_CONFIRMED, sampledAtMillis = t0 + 2_000L),
            currentWishVersion = 2L,
            currentAddress = addr,
            nowMillis = t0 + 2_000L,
        ).state
        assertEquals(UnpairPhase.BONDED, bonded.phase)
        assertTrue(bonded.debt)
        assertTrue(bonded.debtClaimPending)
        assertTrue(bonded.deferred.isEmpty)
    }

    @Test
    fun `a restore without the connection answer keeps the recovery responsibility`() {
        val claimed = UnpairStateModel.onUserConnect(
            awaiting(request = RemovalRequestOutcome.REJECTED, debt = true),
            addr,
            2L,
            t0 + 1_000L,
        ).state
        val bonded = UnpairStateModel.onEvidence(
            claimed,
            reading(BondEvidence.BONDED_CONFIRMED, sampledAtMillis = t0 + 2_000L),
            currentWishVersion = 2L,
            currentAddress = addr,
            nowMillis = t0 + 2_000L,
        ).state

        val restored = UnpairStateModel.onRestore(bonded, 2L, addr, t0 + 900_000L)
        assertFalse(restored.state.debtClaimPending)
        assertTrue(restored.state.debt)
        assertEquals(PendingEffect.RESTORE_DEBT, restored.state.deferred.effect)
        assertTrue(restored.actions.contains(UnpairAction.CHECK_EFFECT_GUARD))
    }

    @Test
    fun `a wish version of zero can still carry a debt`() {
        // 代次 0 是合法值，不能当成"没有代次"的哨兵。
        val claimed = UnpairStateModel.onUserConnect(
            awaiting(request = RemovalRequestOutcome.REJECTED, debt = true, debtWishVersion = 0L, wishVersion = 0L),
            addr,
            0L,
            t0 + 1_000L,
        ).state
        assertTrue(claimed.debtClaimPending)

        val bonded = UnpairStateModel.onEvidence(
            claimed,
            reading(BondEvidence.BONDED_CONFIRMED, wishVersion = 0L, sampledAtMillis = t0 + 2_000L),
            currentWishVersion = 0L,
            currentAddress = addr,
            nowMillis = t0 + 2_000L,
        ).state
        val failed = UnpairStateModel.onConnectAttemptResult(bonded, 0L, tookOver = false, nowMillis = t0 + 3_000L)
        assertTrue(failed.state.debt)
        assertEquals(PendingEffect.RESTORE_DEBT, failed.state.deferred.effect)
    }

    @Test
    fun `a failed connect after the conclusion re-arms the owed reconnect`() {
        val claimed = UnpairStateModel.onUserConnect(
            awaiting(request = RemovalRequestOutcome.REJECTED, debt = true),
            addr,
            2L,
            t0 + 1_000L,
        ).state
        val bonded = UnpairStateModel.onEvidence(
            claimed,
            reading(BondEvidence.BONDED_CONFIRMED, sampledAtMillis = t0 + 2_000L),
            currentWishVersion = 2L,
            currentAddress = addr,
            nowMillis = t0 + 2_000L,
        ).state
        val failed = UnpairStateModel.onConnectAttemptResult(bonded, 2L, tookOver = false, nowMillis = t0 + 3_000L)
        assertTrue(failed.state.debt)
        assertEquals(PendingEffect.RESTORE_DEBT, failed.state.deferred.effect)
        assertTrue(failed.actions.contains(UnpairAction.CHECK_EFFECT_GUARD))
    }

    @Test
    fun `a newer wish suppresses the automatic restore`() {
        val bonded = UnpairStateModel.onEvidence(
            awaiting(request = RemovalRequestOutcome.REJECTED, debt = true, debtWishVersion = 1L),
            reading(BondEvidence.BONDED_CONFIRMED, sampledAtMillis = t0 + 2_000L),
            currentWishVersion = 2L,
            currentAddress = addr,
            nowMillis = t0 + 2_000L,
        )
        assertEquals(UnpairPhase.BONDED, bonded.state.phase)
        assertFalse(bonded.actions.contains(UnpairAction.RESTORE_DEBT))
        assertFalse(bonded.state.debt)
    }

    @Test
    fun `a debt is never restored to another device`() {
        val bonded = UnpairStateModel.onEvidence(
            awaiting(request = RemovalRequestOutcome.REJECTED, debt = true),
            reading(BondEvidence.BONDED_CONFIRMED, sampledAtMillis = t0 + 2_000L),
            currentWishVersion = 1L,
            currentAddress = other,
            nowMillis = t0 + 2_000L,
        )
        assertFalse(bonded.actions.contains(UnpairAction.RESTORE_DEBT))
        assertFalse(bonded.state.debt)
    }

    @Test
    fun `an owed debt on the same device is armed with the original wish version`() {
        val bonded = UnpairStateModel.onEvidence(
            awaiting(request = RemovalRequestOutcome.REJECTED, debt = true, debtWishVersion = 1L),
            reading(BondEvidence.BONDED_CONFIRMED, sampledAtMillis = t0 + 2_000L),
            currentWishVersion = 1L,
            currentAddress = addr,
            nowMillis = t0 + 2_000L,
        )
        assertEquals(PendingEffect.RESTORE_DEBT, bonded.state.deferred.effect)
        assertEquals(1L, bonded.state.deferred.wishVersion)
        assertEquals(addr, bonded.state.deferred.address)
        assertEquals(EffectGuard.TARGET_STILL_CURRENT, bonded.state.deferred.guard)
    }

    @Test
    fun `a user connect on another device leaves the record untouched`() {
        val connected = UnpairStateModel.onUserConnect(awaiting(debt = true), other, 2L, t0 + 1_000L)
        assertTrue(connected.state.debt)
        assertFalse(connected.state.debtClaimPending)
        assertTrue(connected.actions.isEmpty())
        assertEquals(UnpairPhase.AWAITING_STRONG, connected.state.phase)
    }

    @Test
    fun `a connection result without a matching claim is refused`() {
        val out = UnpairStateModel.onConnectAttemptResult(awaiting(debt = true), 5L, tookOver = true, nowMillis = t0)
        assertTrue(out.refused)
    }

    // ================================================================ 写盘降级

    @Test
    fun `a persist failure before touching the system aborts the attempt`() {
        val outcome = UnpairPersistPolicy.onFailure(UnpairPhase.WINDOW_OPEN)
        assertFalse(outcome.allowedToProceed)
        assertFalse(outcome.canReportSuccess)
        assertFalse(outcome.canForgetDevice)
        assertFalse(outcome.canStopConnection)
    }

    @Test
    fun `a persist failure while the transaction is open stops the dead link but keeps memory`() {
        for (phase in listOf(UnpairPhase.AWAITING_STRONG, UnpairPhase.NEEDS_USER)) {
            val outcome = UnpairPersistPolicy.onFailure(phase)
            assertTrue(phase.name, outcome.allowedToProceed)
            assertFalse(phase.name, outcome.canReportSuccess)
            assertFalse(phase.name, outcome.canForgetDevice)
            assertTrue(phase.name, outcome.canStopConnection)
        }
    }

    @Test
    fun `a persist failure after a confirmed removal cannot claim success or forget`() {
        val outcome = UnpairPersistPolicy.onFailure(UnpairPhase.REMOVED)
        assertTrue(outcome.allowedToProceed)
        assertFalse(outcome.canReportSuccess)
        assertFalse(outcome.canForgetDevice)
        assertTrue(outcome.canStopConnection)
    }

    @Test
    fun `a persist failure after a confirmed bond keeps the link`() {
        val outcome = UnpairPersistPolicy.onFailure(UnpairPhase.BONDED)
        assertFalse(outcome.canForgetDevice)
        assertFalse(outcome.canStopConnection)
    }

    @Test
    fun `success allows every follow up action`() {
        val outcome = UnpairPersistPolicy.onSuccess()
        assertTrue(outcome.allowedToProceed && outcome.canReportSuccess)
        assertTrue(outcome.canForgetDevice && outcome.canStopConnection)
    }

    // ================================================================ v5 复审 P1-A ~ P1-D

    @Test
    fun `restore of an open transaction with an unanswered claim keeps the deadline`() {
        // v4 复审 P1-A：原实现在清完认领后只要求落盘，AWAITING_STRONG 的期限就再也没人排了。
        val persisted = awaiting(debt = true).copy(
            debtClaimPending = true,
            debtClaimWishVersion = 3L,
            awaitingSinceMillis = t0 - 600_000L,
            nextCheckAtMillis = 0L,
        )
        val restored = UnpairStateModel.onRestore(persisted, 3L, addr, t0)
        assertFalse(restored.state.debtClaimPending)
        assertEquals(UnpairPhase.AWAITING_STRONG, restored.state.phase)
        assertEquals(t0 - 540_000L, restored.state.nextCheckAtMillis)
        assertTrue(restored.actions.contains(UnpairAction.SCHEDULE_DEADLINE))
        assertTrue(restored.actions.contains(UnpairAction.PERSIST))
    }

    @Test
    fun `restore mid window with an unanswered claim still leaves the window`() {
        // v4 复审 P1-A：同一分支下 WINDOW_OPEN 原来原样返回，窗口永远不会再关。
        val persisted = opened().copy(debt = true, debtClaimPending = true, debtClaimWishVersion = 2L)
        val restored = UnpairStateModel.onRestore(persisted, 2L, addr, t0 + 5_000L)
        assertEquals(UnpairPhase.AWAITING_STRONG, restored.state.phase)
        assertEquals(RemovalAcceptance.IN_FLIGHT, restored.state.acceptance)
        assertTrue(restored.actions.contains(UnpairAction.SCHEDULE_DEADLINE))
        // 随后迟到的强证据仍然能收口：不是换个地方卡住。
        val settled = UnpairStateModel.onEvidence(
            restored.state,
            reading(BondEvidence.NONE_CONFIRMED, sampledAtMillis = t0 + 6_000L),
            2L,
            addr,
            t0 + 6_000L,
        )
        assertEquals(UnpairPhase.REMOVED, settled.state.phase)
    }

    @Test
    fun `restore of a settled bond with an unanswered claim arms the reconnect once`() {
        val persisted = awaiting(debt = true, debtWishVersion = 4L).copy(
            phase = UnpairPhase.BONDED,
            debtClaimPending = true,
            debtClaimWishVersion = 4L,
        )
        val restored = UnpairStateModel.onRestore(persisted, 4L, addr, t0)
        assertEquals(PendingEffect.RESTORE_DEBT, restored.state.deferred.effect)
        assertTrue(restored.actions.contains(UnpairAction.CHECK_EFFECT_GUARD))
        assertFalse(restored.state.debtClaimPending)
        assertTrue(restored.state.debt)
    }

    @Test
    fun `a recheck inside the window is refused so the window keeps its conclusion`() {
        // v4 复审 P1-B：窗口内改阶段会让迟到的 onWindowClosed 看不到自己的归属。
        val window = opened()
        val retried = UnpairStateModel.onUserRetry(window, addr, t0 + 3_000L)
        assertTrue(retried.refused)
        assertEquals(UnpairPhase.WINDOW_OPEN, retried.state.phase)
        assertTrue(retried.actions.isEmpty())
        // 窗口照常收场，结论仍然归这个窗口。
        val closed = UnpairStateModel.onWindowClosed(
            retried.state,
            reading(BondEvidence.BONDED_CONFIRMED, sampledAtMillis = t0 + 4_000L),
            RemovalRequestOutcome.REJECTED,
            1L,
            addr,
            t0 + 4_000L,
        )
        assertEquals(UnpairPhase.BONDED, closed.state.phase)
    }

    @Test
    fun `an unknown request result cannot be read as a rejection`() {
        // v4 复审 P1-C：异常/超时只能说"结果未知"，不得凭它判"解绑失败"。
        val unknown = UnpairStateModel.onWindowClosed(
            opened(),
            reading(BondEvidence.BONDED_CONFIRMED, sampledAtMillis = t0 + 1_000L),
            RemovalRequestOutcome.UNKNOWN,
            1L,
            addr,
            t0 + 1_000L,
        )
        assertEquals(RemovalAcceptance.IN_FLIGHT, unknown.state.acceptance)
        assertEquals(UnpairPhase.AWAITING_STRONG, unknown.state.phase)
        // 同一个读数是"明确拒绝"时才可以下结论。
        val rejected = UnpairStateModel.onWindowClosed(
            opened(),
            reading(BondEvidence.BONDED_CONFIRMED, sampledAtMillis = t0 + 1_000L),
            RemovalRequestOutcome.REJECTED,
            1L,
            addr,
            t0 + 1_000L,
        )
        assertEquals(UnpairPhase.BONDED, rejected.state.phase)
    }

    @Test
    fun `a request that was never made leaves the acceptance untouched`() {
        val accepted = UnpairStateModel.onWindowClosed(
            opened(),
            reading(BondEvidence.UNREADABLE, sampledAtMillis = t0 + 1_000L),
            RemovalRequestOutcome.ACCEPTED,
            1L,
            addr,
            t0 + 1_000L,
        ).state
        assertEquals(RemovalAcceptance.IN_FLIGHT, accepted.acceptance)
        val afterwards = UnpairStateModel.onWindowClosed(
            accepted.copy(phase = UnpairPhase.WINDOW_OPEN),
            reading(BondEvidence.BONDED_CONFIRMED, sampledAtMillis = t0 + 2_000L),
            RemovalRequestOutcome.NOT_CALLED,
            1L,
            addr,
            t0 + 2_000L,
        )
        assertEquals(RemovalAcceptance.IN_FLIGHT, afterwards.state.acceptance)
        assertEquals(UnpairPhase.AWAITING_STRONG, afterwards.state.phase)
    }

    @Test
    fun `a rejected retry does not overwrite an earlier accepted request`() {
        val accepted = UnpairStateModel.onWindowClosed(
            opened(),
            reading(BondEvidence.UNREADABLE, sampledAtMillis = t0 + 1_000L),
            RemovalRequestOutcome.ACCEPTED,
            1L,
            addr,
            t0 + 1_000L,
        ).state
        assertEquals(RemovalAcceptance.IN_FLIGHT, accepted.acceptance)
        assertEquals(
            RemovalAcceptance.IN_FLIGHT,
            accepted.acceptance.combineWithNextRequest(RemovalRequestOutcome.REJECTED),
        )
        assertEquals(
            RemovalAcceptance.IN_FLIGHT,
            accepted.acceptance.combineWithNextRequest(RemovalRequestOutcome.NOT_CALLED),
        )
        assertEquals(
            RemovalAcceptance.REJECTED,
            RemovalAcceptance.NOT_SENT.combineWithNextRequest(RemovalRequestOutcome.REJECTED),
        )
        assertEquals(
            RemovalAcceptance.IN_FLIGHT,
            RemovalAcceptance.NOT_SENT.combineWithNextRequest(RemovalRequestOutcome.UNKNOWN),
        )
    }

    @Test
    fun `a user recheck resolves the pending guard with the same ticket`() {
        // v4 复审 P1-D：终态 + 守卫不可判定时提示了用户，就必须让这次点击真的能推进。
        val stuck = UnpairStateModel.onEffectGuardChecked(
            removed(),
            removed().deferred.ticket(),
            GuardOutcome.INCONCLUSIVE,
            t0 + 3_000L,
        ).state
        assertTrue(stuck.hasPendingEffect)
        assertEquals(1, stuck.guardChecks)
        assertTrue(stuck.canRequestRecheck(t0 + 3_500L))

        val retried = UnpairStateModel.onUserRetry(stuck, addr, t0 + 4_000L)
        assertTrue(retried.actions.contains(UnpairAction.CHECK_EFFECT_GUARD))
        assertEquals(0, retried.state.guardChecks)
        assertEquals(UnpairPhase.REMOVED, retried.state.phase)
        // 回喂必须带同一个票据；换一个票据一律拒绝。
        val ticket = retried.state.deferred.ticket()
        val stale = ticket.copy(operationId = ticket.operationId + 1)
        assertTrue(UnpairStateModel.onEffectGuardChecked(retried.state, stale, GuardOutcome.SATISFIED, t0 + 4_100L).refused)
        val applied = UnpairStateModel.onEffectGuardChecked(retried.state, ticket, GuardOutcome.SATISFIED, t0 + 4_100L)
        assertTrue(applied.actions.contains(UnpairAction.FORGET_DEVICE))
    }

    @Test
    fun `automatic guard rechecks are bounded`() {
        // v4 复审 P1-D：蓝牙或权限长期不可用时，自动核对不许无限自我排期。
        var state = removed()
        var now = t0 + 3_000L
        repeat(UnpairStateModel.MAX_EFFECT_RECHECKS) {
            val checked = UnpairStateModel.onEffectGuardChecked(
                state,
                state.deferred.ticket(),
                GuardOutcome.INCONCLUSIVE,
                now,
            )
            state = checked.state
            now += UnpairStateModel.DEADLINE_MILLIS
        }
        assertEquals(UnpairStateModel.MAX_EFFECT_RECHECKS, state.guardChecks)
        assertEquals(0L, state.nextCheckAtMillis)
        val deadline = UnpairStateModel.onDeadline(state, now)
        assertTrue(deadline.actions.isEmpty())
        assertTrue(deadline.reason.contains("exhausted"))
        // 但用户主动重新核对仍然可用，并且能重新排期。
        val retried = UnpairStateModel.onUserRetry(state, addr, now)
        assertTrue(retried.actions.contains(UnpairAction.CHECK_EFFECT_GUARD))
        assertEquals(0, retried.state.guardChecks)
        assertTrue(retried.state.nextCheckAtMillis > now)
    }

    @Test
    fun `an inconclusive guard at a terminal phase still schedules one recheck`() {
        val checked = UnpairStateModel.onEffectGuardChecked(
            removed(),
            removed().deferred.ticket(),
            GuardOutcome.INCONCLUSIVE,
            t0 + 3_000L,
        )
        assertEquals(t0 + 3_000L + UnpairStateModel.DEADLINE_MILLIS, checked.state.nextCheckAtMillis)
        assertTrue(checked.actions.contains(UnpairAction.SCHEDULE_DEADLINE))
        assertTrue(checked.actions.contains(UnpairAction.ASK_USER))
    }

    @Test
    fun `a superseded guard drops the action without bothering the user`() {
        val removedState = removed()
        val checked = UnpairStateModel.onEffectGuardChecked(
            removedState,
            removedState.deferred.ticket(),
            GuardOutcome.TARGET_SUPERSEDED,
            t0 + 3_000L,
        )
        assertFalse(checked.state.hasPendingEffect)
        assertFalse(checked.actions.contains(UnpairAction.ASK_USER))
        assertTrue(checked.actions.contains(UnpairAction.PERSIST))
    }

    @Test
    fun `window open refuses a new episode while an effect is owed`() {
        val owed = removed()
        val again = UnpairStateModel.onRequestRemoval(owed, addr, 99L, 5L, t0 + 9_000L)
        assertTrue(again.refused)
        assertEquals(PendingEffect.FORGET_DEVICE, again.state.deferred.effect)
        assertEquals(owed.operationId, again.state.operationId)
    }

    // ================================================================ v6 复审（端口/编排批次）

    @Test
    fun `a window that keeps reporting progress ends in awaiting not in the window`() {
        // v5 复审 P1-C：处理中必须有人推进，但推进只到"等待"，绝不误报成功。
        var state = opened()
        var now = t0 + 1_000L
        repeat(UnpairStateModel.MAX_WINDOW_CHECKS) {
            state = UnpairStateModel.onWindowReadInProgress(state, now).state
            now += 1_000L
        }
        assertEquals(UnpairPhase.AWAITING_STRONG, state.phase)
        assertEquals(RemovalAcceptance.IN_FLIGHT, state.acceptance)
        assertFalse(state.hasPendingEffect)
        assertEquals(UnpairStateModel.MAX_WINDOW_CHECKS, state.windowChecks)
    }

    @Test
    fun `a pending window retry is actually scheduled`() {
        val first = UnpairStateModel.onWindowReadInProgress(opened(), t0 + 1_000L)
        assertEquals(UnpairPhase.WINDOW_OPEN, first.state.phase)
        assertTrue(first.state.nextCheckAtMillis > t0 + 1_000L)
        assertTrue(first.actions.contains(UnpairAction.SCHEDULE_DEADLINE))

        val due = UnpairStateModel.onDeadline(first.state, first.state.nextCheckAtMillis)
        assertTrue(due.actions.contains(UnpairAction.RETRY_WINDOW_READ))
        val early = UnpairStateModel.onDeadline(first.state, t0 + 1_500L)
        assertFalse(early.actions.contains(UnpairAction.RETRY_WINDOW_READ))
    }

    @Test
    fun `a paused app keeps the owed reconnect when the transaction settles`() {
        // v5 复审：活动目标为空表示暂停，不等于用户换了设备。
        val state = awaiting(debt = true).copy(acceptance = RemovalAcceptance.REJECTED)
        val settled = UnpairStateModel.onEvidence(
            state,
            reading(BondEvidence.BONDED_CONFIRMED, sampledAtMillis = t0 + 2_000L),
            currentWishVersion = 1L,
            currentAddress = null,
            nowMillis = t0 + 2_000L,
        )
        assertEquals(UnpairPhase.BONDED, settled.state.phase)
        assertTrue(settled.state.debt)
        assertEquals(PendingEffect.RESTORE_DEBT, settled.state.deferred.effect)
    }

    @Test
    fun `switching to another device still drops the owed reconnect`() {
        val state = awaiting(debt = true).copy(acceptance = RemovalAcceptance.REJECTED)
        val settled = UnpairStateModel.onEvidence(
            state,
            reading(BondEvidence.BONDED_CONFIRMED, sampledAtMillis = t0 + 2_000L),
            currentWishVersion = 2L,
            currentAddress = other,
            nowMillis = t0 + 2_000L,
        )
        assertEquals(UnpairPhase.BONDED, settled.state.phase)
        assertFalse(settled.state.debt)
        assertFalse(settled.state.hasPendingEffect)
    }

    // ---------------------------------------------------------------- v6 暂停 / 双约束

    private fun bondedWithDebt(held: Boolean = false): UnpairState = UnpairState(
        phase = UnpairPhase.BONDED,
        address = addr,
        operationId = op,
        requestWishVersion = 1L,
        debt = true,
        debtWishVersion = 1L,
        effectHeldByUser = held,
        deferred = DeferredEffect(
            effect = PendingEffect.RESTORE_DEBT,
            operationId = op,
            address = addr,
            wishVersion = 1L,
            guard = EffectGuard.TARGET_STILL_CURRENT,
        ),
    )

    @Test
    fun `a paused user holds the reconnect instead of dropping it`() {
        // 复审 v6 P1-A：暂停 ≠ 作废。待办和欠账都留着，但不执行、不排期、不弹窗。
        val state = bondedWithDebt()
        val ticket = state.deferred.ticket()
        val held = UnpairStateModel.onEffectGuardChecked(state, ticket, GuardOutcome.PAUSED_BY_USER, t0)

        assertFalse(held.refused)
        assertTrue(held.state.hasPendingEffect)
        assertTrue(held.state.debt)
        assertTrue(held.state.effectHeldByUser)
        assertEquals(0L, held.state.nextCheckAtMillis)
        assertFalse(held.actions.contains(UnpairAction.ASK_USER))
        // 用户仍然可以主动催一次（不是"卡死"）。
        assertTrue(held.state.canRequestRecheck(t0))
    }

    @Test
    fun `a held reconnect is not polled on the deadline`() {
        val state = bondedWithDebt(held = true).copy(nextCheckAtMillis = t0 + 1_000L)
        val late = UnpairStateModel.onDeadline(state, t0 + 999_999L)

        assertTrue(late.actions.isEmpty())
        assertEquals(state, late.state)
    }

    @Test
    fun `a held reconnect is claimed when the user actively connects the same device`() {
        // v8 批次 P1-B：持有中的补连在用户主动连接同一台设备时直接认领欠账（连接层接管），
        // 不再另排守卫/补连，避免与连接层正在发起的 GATT 并发建立第二条连接。
        val state = bondedWithDebt(held = true)
        val claimed = UnpairStateModel.onUserConnect(state, addr, 2L, t0 + 5_000L)

        assertFalse(claimed.state.hasPendingEffect)
        assertTrue(claimed.state.debtClaimPending)
        assertEquals(2L, claimed.state.debtClaimWishVersion)
        assertFalse(claimed.state.effectHeldByUser)
        assertFalse(claimed.actions.contains(UnpairAction.CHECK_EFFECT_GUARD))

        // 连接层接管 → 欠账结清。
        val consumed = UnpairStateModel.onConnectAttemptResult(claimed.state, 2L, tookOver = true, nowMillis = t0 + 6_000L)
        assertFalse(consumed.state.debt)
        assertFalse(consumed.state.debtClaimPending)
    }

    @Test
    fun `a held non-debt effect still re-arms its guard on resume`() {
        // v8 批次 P1-B 的补集：只有"同设备 RESTORE_DEBT"才走认领；
        // 其它被暂停的待执行动作（这里是 FORGET_DEVICE）仍按原语义在用户恢复时重排核对。
        val held = UnpairState(
            phase = UnpairPhase.AWAITING_STRONG,
            address = addr,
            operationId = op,
            requestWishVersion = 1L,
            effectHeldByUser = true,
            deferred = DeferredEffect(
                effect = PendingEffect.FORGET_DEVICE,
                operationId = op,
                address = addr,
                wishVersion = 1L,
                guard = EffectGuard.TARGET_STILL_UNBONDED,
            ),
        )
        val resumed = UnpairStateModel.onUserConnect(held, addr, 2L, t0 + 5_000L)

        assertTrue(resumed.state.hasPendingEffect)
        assertFalse(resumed.state.effectHeldByUser)
        assertTrue(resumed.actions.contains(UnpairAction.CHECK_EFFECT_GUARD))
    }

    @Test
    fun `a window stops retrying once the total wait is too long`() {
        // 复审 v6 决策 2：次数还没用完，但等太久了也必须停。
        val opened = UnpairState(
            phase = UnpairPhase.WINDOW_OPEN,
            address = addr,
            operationId = op,
            requestWishVersion = 1L,
            openedAtMillis = t0,
        )
        val first = UnpairStateModel.onWindowReadInProgress(opened, t0 + 1_000L)
        assertEquals(1, first.state.windowChecks)
        assertEquals(t0 + 1_000L, first.state.windowFirstCheckAtMillis)

        val late = UnpairStateModel.onWindowReadInProgress(
            first.state,
            t0 + 1_000L + UnpairStateModel.MAX_WINDOW_WAIT_MILLIS,
        )
        // 转等待，绝不因为超时就宣称"解绑成功"。
        assertEquals(UnpairPhase.AWAITING_STRONG, late.state.phase)
        assertEquals(RemovalAcceptance.IN_FLIGHT, late.state.acceptance)
        assertFalse(late.state.hasPendingEffect)
    }

    // ================================================================ v8 批次 P1-A

    @Test
    fun `a held pending effect is restored without an active read`() {
        // 复审 v8 批次 P1-A：暂停期重建不主动读。重建后不排守卫、不读、不弹窗，等用户回来主动核对。
        val held = bondedWithDebt(held = true)
        val restored = UnpairStateModel.onRestore(held, 2L, addr, t0 + 9_000_000L)

        assertTrue(restored.state.effectHeldByUser)
        assertTrue(restored.state.hasPendingEffect)
        assertFalse(restored.actions.contains(UnpairAction.CHECK_EFFECT_GUARD))
    }

    @Test
    fun `a failed connect keeps the owed reconnect and re-arms it`() {
        // 复审 v8 批次 P1-B：连接层接管失败 → 欠账留在原地，事务未终结时重新挂起带守卫的补连。
        val state = bondedWithDebt(held = true)
        val claimed = UnpairStateModel.onUserConnect(state, addr, 2L, t0 + 5_000L)
        assertTrue(claimed.state.debtClaimPending)

        // 连接层回报"没接管"。
        val failed = UnpairStateModel.onConnectAttemptResult(claimed.state, 2L, tookOver = false, nowMillis = t0 + 6_000L)
        assertTrue(failed.state.debt)
        assertFalse(failed.state.debtClaimPending)
        // 仍是同一台 A 的补连：重新挂起带守卫的补连动作。
        assertEquals(PendingEffect.RESTORE_DEBT, failed.state.deferred.effect)
        assertTrue(failed.actions.contains(UnpairAction.CHECK_EFFECT_GUARD))
    }

    @Test
    fun `a user switching to another device keeps the owed reconnect`() {
        // 复审 v8 批次 P1-B：用户切换到 B，A 的补连欠账保留（责任不丢），但绝不替 A 发起 GATT（不误连）。
        val state = bondedWithDebt(held = true)
        val switched = UnpairStateModel.onUserConnect(state, other, 2L, t0 + 5_000L)

        assertTrue(switched.state.debt)            // 责任不丢
        assertTrue(switched.state.hasPendingEffect) // 仍是同一台 A 的补连，未丢失
        assertFalse(switched.actions.contains(UnpairAction.CHECK_EFFECT_GUARD)) // 不误连
    }
}
