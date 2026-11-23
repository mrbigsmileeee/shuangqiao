package com.shuangqiao.ancsdetector.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 模拟编排测试（复审 fix10 v4 §一.1 第三步 / v5 §二）：服务生命周期、持久化失败、
 * 旧回执、进程重建，以及本批新增的四条安全条件。
 *
 * 这些场景在真机上极难按顺序复现，但它们的**顺序**才是 bug 的来源：
 * 谁先落盘、谁后调系统、回执迟到多久、进程在哪一步死掉。
 * 这里用 [UnpairSimulatedRuntime] 把顺序固定下来，逐条断言"没人推进的状态"不存在。
 */
class UnpairSimulatedRuntimeTest {
    private val addr = "AA:BB:CC:DD:EE:FF"
    private val other = "11:22:33:44:55:66"
    private val t0 = 1_000_000L
    private val op = 7L

    private fun runtime(
        bond: (BondReadRequest) -> BondReadResult = { request ->
            BondReadResult.Reading(request, BondEvidence.BONDED_CONFIRMED)
        },
        request: RemovalRequestOutcome = RemovalRequestOutcome.ACCEPTED,
    ): Pair<UnpairSimulatedRuntime, FakeUnpairEffectPort> {
        val port = FakeUnpairEffectPort()
        port.bond = bond
        port.removal = { _, _ -> request }
        val rt = UnpairSimulatedRuntime(port)
        // 复审 v6 P1-C：当前设备/设备记忆显式预置，openWindow 只登记解绑目标。
        rt.enterDevice(addr, wishVersion = 1L)
        return rt to port
    }

    // ================================================================ 进程重建

    @Test
    fun `a process death inside the window is revived with a deadline`() {
        val (rt, _) = runtime()
        rt.openWindow(addr, op, 1L, t0)
        assertEquals(UnpairPhase.WINDOW_OPEN, rt.state.phase)

        rt.restart(t0 + 5_000L)
        assertEquals(UnpairPhase.AWAITING_STRONG, rt.state.phase)
        assertEquals(RemovalAcceptance.IN_FLIGHT, rt.state.acceptance)
        assertNotNull(rt.scheduledAt)

        rt.feedReading(rt.reading(BondEvidence.NONE_CONFIRMED, t0 + 6_000L), t0 + 6_000L)
        assertEquals(UnpairPhase.REMOVED, rt.state.phase)
        assertEquals(PendingEffect.FORGET_DEVICE, rt.state.deferred.effect)
    }

    @Test
    fun `a process death does not lose an owed cleanup`() {
        val (rt, port) = runtime(bond = { request ->
            BondReadResult.Reading(request, BondEvidence.NONE_CONFIRMED)
        })
        port.forget = { _, _, _ -> ForgetOutcome.FORGOTTEN }
        rt.openWindow(addr, op, 1L, t0)
        rt.closeWindow(t0 + 1_000L)
        assertEquals(PendingEffect.FORGET_DEVICE, rt.state.deferred.effect)

        rt.restart(t0 + 2_000L)
        assertEquals(PendingEffect.FORGET_DEVICE, rt.state.deferred.effect)
        assertTrue(rt.pending.contains(UnpairAction.CHECK_EFFECT_GUARD))
        assertEquals(GuardOutcome.SATISFIED, rt.resolveGuard(t0 + 3_000L))
        assertEquals(ForgetOutcome.FORGOTTEN, rt.executeForget(t0 + 3_500L))
        assertFalse(rt.state.hasPendingEffect)
    }

    @Test
    fun `a persist failure during cleanup cannot forget the device`() {
        val (rt, port) = runtime(bond = { request ->
            BondReadResult.Reading(request, BondEvidence.NONE_CONFIRMED)
        })
        port.forget = { _, _, _ -> ForgetOutcome.FORGOTTEN }
        rt.openWindow(addr, op, 1L, t0)
        rt.persistFails = true
        rt.closeWindow(t0 + 1_000L)
        // 结论没存住：可以停链路，但绝不许清记忆。
        assertEquals(UnpairPhase.REMOVED, rt.state.phase)
        assertNotNull(rt.lastPersistOutcome)
        assertEquals(false, rt.lastPersistOutcome?.canForgetDevice)
        rt.resolveGuard(t0 + 2_000L)
        assertNull(rt.executeForget(t0 + 2_500L))
        assertTrue(rt.events.contains("forget_blocked_by_persist"))
        assertTrue(rt.state.hasPendingEffect)
        assertEquals(0, port.forgets())
    }

    @Test
    fun `a restart after a persist failure falls back to the last durable state`() {
        val (rt, _) = runtime(request = RemovalRequestOutcome.REJECTED)
        rt.openWindow(addr, op, 1L, t0)
        assertEquals(UnpairPhase.WINDOW_OPEN, rt.state.phase)

        // 结论下出来了，但落盘失败：内存里是 BONDED，存储里还停在 WINDOW_OPEN。
        rt.persistFails = true
        rt.closeWindow(t0 + 1_000L)
        assertEquals(UnpairPhase.BONDED, rt.state.phase)
        assertEquals("persist_failed@BONDED", rt.events.last { it.startsWith("persist_failed") })

        rt.persistFails = false
        rt.restart(t0 + 2_000L)
        assertEquals(UnpairPhase.AWAITING_STRONG, rt.state.phase)
        assertEquals(RemovalAcceptance.IN_FLIGHT, rt.state.acceptance)
        assertNotNull(rt.scheduledAt)
    }

    @Test
    fun `a held reconnect is not read on process rebuild`() {
        // 复审 v8 批次 P1-A：已暂停且有待恢复动作 → 重建 → 自动时钟推进，readBond 不新增。
        val (rt, port) = runtime(request = RemovalRequestOutcome.REJECTED)
        port.restore = { _, _, _ -> RestoreOutcome.TAKEN_OVER }
        rt.openWindow(addr, op, 1L, t0)
        rt.suppressReconnect(wishVersion = 1L)
        rt.pauseAutoConnect()
        rt.closeWindow(t0 + 1_000L)
        assertEquals(GuardOutcome.PAUSED_BY_USER, rt.resolveGuard(t0 + 2_000L))
        assertTrue(rt.state.effectHeldByUser)
        val readsBefore = port.calls.count { it.startsWith("read:") }

        // 进程死亡 + 重启：重建不应主动读。
        rt.restart(t0 + 3_000L)
        assertTrue(rt.state.effectHeldByUser)
        assertTrue(rt.state.hasPendingEffect)
        assertFalse(rt.pending.contains(UnpairAction.CHECK_EFFECT_GUARD))

        // 自动时钟推进若干轮也不读。
        repeat(5) { rt.tick(t0 + 3_000L + it * 1_000L) }
        assertEquals(readsBefore, port.calls.count { it.startsWith("read:") })

        // 用户主动重新核对才允许读取：这里走认领（连接层接管），模型不另起 GATT。
        rt.resumeAutoConnect(addr, wishVersion = 2L)
        rt.userConnect(2L, t0 + 9_000L)
        assertTrue(rt.state.debtClaimPending)
        rt.connectResult(2L, tookOver = true, t0 + 9_100L)
        assertFalse(rt.state.debt)
    }

    // ================================================================ 旧回执

    @Test
    fun `a stale receipt for an older operation is refused`() {
        val (rt, port) = runtime(bond = { request ->
            BondReadResult.Reading(request, BondEvidence.NONE_CONFIRMED)
        })
        port.forget = { _, _, _ -> ForgetOutcome.FORGOTTEN }
        rt.openWindow(addr, op, 1L, t0)
        rt.closeWindow(t0 + 1_000L)
        val ticket = rt.state.deferred.ticket()

        val stale = UnpairStateModel.onEffectApplied(rt.state, ticket.copy(operationId = op + 1))
        assertTrue(stale.refused)
        assertTrue(stale.state.hasPendingEffect)

        val staleGuard = UnpairStateModel.onEffectGuardChecked(
            rt.state,
            ticket.copy(address = other),
            GuardOutcome.SATISFIED,
            t0 + 2_000L,
        )
        assertTrue(staleGuard.refused)
        assertTrue(staleGuard.actions.isEmpty())
    }

    @Test
    fun `a stale guard result cannot release a newly armed action`() {
        // 旧票据过守卫之后，新动作被重新挂上：旧回执不能放行它。
        val (rt, port) = runtime(request = RemovalRequestOutcome.REJECTED)
        port.restore = { _, _, _ -> RestoreOutcome.TAKEN_OVER }
        rt.openWindow(addr, op, 1L, t0)
        rt.suppressReconnect(wishVersion = 1L)
        rt.closeWindow(t0 + 1_000L)
        val oldTicket = rt.state.deferred.ticket()

        // 重新挂一次（模拟重放/重建后同样是这张票，但动作被重新排过）。
        assertEquals(GuardOutcome.SATISFIED, rt.resolveGuard(t0 + 2_000L))
        assertTrue(UnpairStateModel.onEffectApplied(rt.state, oldTicket.copy(operationId = op + 1)).refused)
    }

    // ================================================================ 目标与意愿

    @Test
    fun `a user switching target silently drops the old cleanup`() {
        val (rt, port) = runtime(bond = { request ->
            BondReadResult.Reading(request, BondEvidence.NONE_CONFIRMED)
        })
        port.forget = { _, _, _ -> ForgetOutcome.FORGOTTEN }
        rt.openWindow(addr, op, 1L, t0)
        rt.closeWindow(t0 + 1_000L)

        rt.enterDevice(other, wishVersion = 2L)
        assertEquals(GuardOutcome.TARGET_SUPERSEDED, rt.resolveGuard(t0 + 2_000L))
        assertFalse(rt.state.hasPendingEffect)
        assertEquals(0, port.forgets())
        assertFalse(rt.events.contains("ask_user"))
    }

    @Test
    fun `a paused device keeps its cleanup and does not touch the other device`() {
        // 复审 v5 §二·同批补齐：暂停 A → A 后续确认解绑 → 清 A 的旧记忆，但不误停 B。
        val (rt, port) = runtime(bond = { request ->
            BondReadResult.Reading(request, BondEvidence.NONE_CONFIRMED)
        })
        port.forget = { _, _, _ -> ForgetOutcome.FORGOTTEN }
        rt.openWindow(addr, op, 1L, t0)
        rt.closeWindow(t0 + 1_000L)
        assertEquals(PendingEffect.FORGET_DEVICE, rt.state.deferred.effect)

        // 用户暂停：活动目标为空，但 App 仍记着这台设备。
        rt.pauseAutoConnect()
        assertEquals(GuardOutcome.SATISFIED, rt.resolveGuard(t0 + 2_000L))
        assertEquals(ForgetOutcome.FORGOTTEN, rt.executeForget(t0 + 2_500L))
        assertFalse(rt.state.hasPendingEffect)
        // 只清了 A 这一次，没有顺手动别的设备。
        assertEquals(1, port.forgets())
        assertTrue(port.calls.contains("forget:$addr@$op/1"))
    }

    // ================================================================ v6 上下文与暂停

    @Test
    fun `a refused removal for another device leaves the current context alone`() {
        // 复审 v6 P1-C：删 B 被系统拒绝，不代表用户从 A 切到了 B。
        val (rt, _) = runtime(request = RemovalRequestOutcome.REJECTED)
        assertEquals(UnpairRunOutcome.PROCEEDED, rt.openWindow(other, op + 1, 1L, t0))
        rt.closeWindow(t0 + 1_000L)

        assertEquals(UnpairPhase.BONDED, rt.state.phase)
        assertEquals(other, rt.state.address)
        assertEquals(addr, rt.currentAddress)
        assertEquals(addr, rt.rememberedAddress)
    }

    @Test
    fun `a persist failure for another device leaves the current context alone`() {
        val (rt, port) = runtime()
        rt.persistFails = true
        val outcome = rt.openWindow(other, op + 1, 1L, t0)

        assertTrue(outcome is UnpairRunOutcome.NOT_SAVED)
        assertEquals(addr, rt.currentAddress)
        assertEquals(addr, rt.rememberedAddress)
        assertEquals(0, port.removals())
        assertEquals(UnpairPhase.IDLE, rt.state.phase)
    }

    @Test
    fun `a paused device holds its reconnect until the user comes back`() {
        // 复审 v6 P1-A + v8 批次 P1-B：暂停不执行、不轮询；用户主动连接同一台设备时直接
        // 认领欠账、交给连接层接管，模型不再另外发起第二条 GATT。
        val (rt, port) = runtime(request = RemovalRequestOutcome.REJECTED)
        port.restore = { _, _, _ -> RestoreOutcome.TAKEN_OVER }
        rt.openWindow(addr, op, 1L, t0)
        rt.suppressReconnect(wishVersion = 1L)
        rt.pauseAutoConnect()
        rt.closeWindow(t0 + 1_000L)
        assertEquals(PendingEffect.RESTORE_DEBT, rt.state.deferred.effect)

        assertEquals(GuardOutcome.PAUSED_BY_USER, rt.resolveGuard(t0 + 2_000L))
        assertTrue(rt.state.effectHeldByUser)
        assertNull(rt.executeRestore(t0 + 2_500L))
        assertEquals(0, port.restores())

        // 期限到点也不再自动核对，不打扰用户。
        rt.tick(t0 + 3_000L)
        assertEquals(0L, rt.state.nextCheckAtMillis)
        assertFalse(rt.events.contains("ask_user"))

        // 用户恢复自动连接并主动连接同一台设备 → 认领欠账，连接层接管；模型不再发第二条 GATT。
        rt.resumeAutoConnect(addr, wishVersion = 2L)
        rt.userConnect(2L, t0 + 4_000L)
        assertTrue(rt.state.debtClaimPending)
        assertFalse(rt.state.hasPendingEffect)
        assertFalse(rt.pending.contains(UnpairAction.CHECK_EFFECT_GUARD))
        // 模型不另起 GATT：没有任何补连动作被发出或执行。
        rt.resolveGuard(t0 + 4_500L)
        assertEquals(0, port.restores())
        assertNull(rt.executeRestore(t0 + 5_000L))

        // 连接层回报"已接管" → 欠账结清。
        rt.connectResult(2L, tookOver = true, t0 + 6_000L)
        assertFalse(rt.state.debt)
        assertFalse(rt.state.debtClaimPending)
    }

    @Test
    fun `a window stops polling once the wait exceeds the limit`() {
        // 复审 v6 决策 2：次数与总等待同时约束，任一到上限就停。
        val (rt, _) = runtime(bond = { request -> BondReadResult.InProgress(request) })
        rt.openWindow(addr, op, 1L, t0)
        rt.closeWindow(t0 + 1_000L)
        assertEquals(1, rt.state.windowChecks)

        rt.closeWindow(t0 + 1_000L + UnpairStateModel.MAX_WINDOW_WAIT_MILLIS)
        // 次数还没用完，但等太久了：转等待，不误报成功。
        assertEquals(UnpairPhase.AWAITING_STRONG, rt.state.phase)
        assertEquals(RemovalAcceptance.IN_FLIGHT, rt.state.acceptance)
        assertFalse(rt.state.hasPendingEffect)
    }

    // ================================================================ P1-C 处理中

    @Test
    fun `a window closed while the system keeps processing ends in a bounded wait`() {
        val (rt, _) = runtime(bond = { request -> BondReadResult.InProgress(request) })
        rt.openWindow(addr, op, 1L, t0)

        var now = t0 + 1_000L
        repeat(UnpairStateModel.MAX_WINDOW_CHECKS) {
            rt.closeWindow(now)
            now += UnpairStateModel.STRONG_READ_RETRY_MILLIS
        }
        // 有界：不在窗口里无限空转，也不会误报成功。
        assertEquals(UnpairPhase.AWAITING_STRONG, rt.state.phase)
        assertEquals(RemovalAcceptance.IN_FLIGHT, rt.state.acceptance)
        assertFalse(rt.state.hasPendingEffect)
        assertEquals(UnpairStateModel.MAX_WINDOW_CHECKS, rt.state.windowChecks)
    }

    @Test
    fun `a window read that later completes does settle`() {
        var inProgress = true
        val (rt, _) = runtime(bond = { request ->
            if (inProgress) {
                BondReadResult.InProgress(request)
            } else {
                BondReadResult.Reading(request, BondEvidence.NONE_CONFIRMED)
            }
        })
        rt.openWindow(addr, op, 1L, t0)

        // 第一次：系统说还没定。
        rt.closeWindow(t0 + 1_000L)
        assertEquals(UnpairPhase.WINDOW_OPEN, rt.state.phase)
        assertEquals(1, rt.state.windowChecks)

        // 到点之后模型自己安排了一次窗口读数。
        rt.tick(t0 + 1_000L + UnpairStateModel.STRONG_READ_RETRY_MILLIS)
        assertTrue(rt.pending.contains(UnpairAction.RETRY_WINDOW_READ))

        // 系统给出了确定性结果。
        inProgress = false
        rt.closeWindow(t0 + 12_000L)
        assertEquals(UnpairPhase.REMOVED, rt.state.phase)
        assertEquals(PendingEffect.FORGET_DEVICE, rt.state.deferred.effect)
    }

    @Test
    fun `a window that stays unreadable never claims success`() {
        val (rt, _) = runtime(bond = { request -> BondReadResult.Unreadable(request, "permission") })
        rt.openWindow(addr, op, 1L, t0)
        rt.closeWindow(t0 + 1_000L)
        assertEquals(UnpairPhase.AWAITING_STRONG, rt.state.phase)
        assertFalse(rt.state.hasPendingEffect)
        assertTrue(rt.state.canRequestRecheck(t0 + 2_000L))
    }

    // ================================================================ P1-D 执行闸门

    @Test
    fun `an effect cannot be executed without passing the guard`() {
        val (rt, port) = runtime(bond = { request ->
            BondReadResult.Reading(request, BondEvidence.NONE_CONFIRMED)
        })
        port.forget = { _, _, _ -> ForgetOutcome.FORGOTTEN }
        rt.openWindow(addr, op, 1L, t0)
        rt.closeWindow(t0 + 1_000L)
        // 跳过 resolveGuard 直接执行：必须被挡住，端口一次都不能被调。
        assertNull(rt.executeForget(t0 + 2_000L))
        assertTrue(rt.events.contains("forget_without_guard"))
        assertEquals(0, port.forgets())
        assertTrue(rt.state.hasPendingEffect)
    }

    @Test
    fun `an inconclusive guard does not authorise an execution`() {
        val (rt, port) = runtime(bond = { request -> BondReadResult.Unreadable(request, "bluetooth off") })
        port.forget = { _, _, _ -> ForgetOutcome.FORGOTTEN }
        rt.openWindow(addr, op, 1L, t0)
        rt.closeWindow(t0 + 1_000L)
        // 走到终态才有待执行副作用：这里用一次强证据收口，再让守卫读不到。
        rt.feedReading(rt.reading(BondEvidence.NONE_CONFIRMED, t0 + 2_000L), t0 + 2_000L)
        assertEquals(PendingEffect.FORGET_DEVICE, rt.state.deferred.effect)

        assertEquals(GuardOutcome.INCONCLUSIVE, rt.resolveGuard(t0 + 3_000L))
        assertNull(rt.executeForget(t0 + 3_500L))
        assertTrue(rt.events.contains("forget_without_guard"))
        assertEquals(0, port.forgets())
        assertTrue(rt.state.hasPendingEffect)
    }

    @Test
    fun `a guard that passed is re-checked before the port is called`() {
        val (rt, port) = runtime(bond = { request ->
            BondReadResult.Reading(request, BondEvidence.NONE_CONFIRMED)
        })
        port.forget = { _, _, _ -> ForgetOutcome.FORGOTTEN }
        rt.openWindow(addr, op, 1L, t0)
        rt.closeWindow(t0 + 1_000L)
        assertEquals(GuardOutcome.SATISFIED, rt.resolveGuard(t0 + 2_000L))

        // 守卫通过之后用户换了目标：执行前必须发现，并且不许清掉任何东西。
        rt.enterDevice(other, wishVersion = 2L)
        assertNull(rt.executeForget(t0 + 2_500L))
        assertTrue(rt.events.any { it.startsWith("forget_recheck:") })
        assertEquals(0, port.forgets())
        assertFalse(rt.state.hasPendingEffect)
    }

    // ================================================================ 欠账与认领

    @Test
    fun `an unanswered claim survives a restart and keeps the responsibility`() {
        val (rt, _) = runtime()
        rt.openWindow(addr, op, 1L, t0)
        rt.suppressReconnect(wishVersion = 1L)
        rt.userConnect(1L, t0 + 500L)
        assertTrue(rt.state.debtClaimPending)

        rt.restart(t0 + 600L)
        assertFalse(rt.state.debtClaimPending)
        assertTrue(rt.state.debt)
        assertEquals(UnpairPhase.AWAITING_STRONG, rt.state.phase)
        assertNotNull(rt.scheduledAt)
    }

    @Test
    fun `a failed takeover re-arms the reconnect after the transaction settles`() {
        val (rt, port) = runtime(request = RemovalRequestOutcome.REJECTED)
        port.restore = { _, _, _ -> RestoreOutcome.TAKEN_OVER }
        rt.openWindow(addr, op, 1L, t0)
        rt.suppressReconnect(wishVersion = 1L)
        rt.userConnect(1L, t0 + 500L)
        rt.connectResult(1L, tookOver = false, nowMillis = t0 + 600L)
        assertFalse(rt.state.debtClaimPending)
        assertTrue(rt.state.debt)

        rt.closeWindow(t0 + 1_000L)
        assertEquals(PendingEffect.RESTORE_DEBT, rt.state.deferred.effect)
        assertEquals(GuardOutcome.SATISFIED, rt.resolveGuard(t0 + 2_000L))
        assertEquals(RestoreOutcome.TAKEN_OVER, rt.executeRestore(t0 + 2_500L))
        assertFalse(rt.state.debt)
    }

    @Test
    fun `a successful takeover consumes the debt without arming a reconnect`() {
        val (rt, port) = runtime(request = RemovalRequestOutcome.REJECTED)
        rt.openWindow(addr, op, 1L, t0)
        rt.suppressReconnect(wishVersion = 1L)
        rt.userConnect(1L, t0 + 500L)
        rt.connectResult(1L, tookOver = true, nowMillis = t0 + 600L)
        assertFalse(rt.state.debt)
        rt.closeWindow(t0 + 1_000L)
        assertFalse(rt.state.hasPendingEffect)
        assertEquals(0, port.restores())
    }

    // ================================================================ 待用户与重试

    @Test
    fun `an inconclusive guard ends with a bounded wait and a working user recheck`() {
        val (rt, port) = runtime(bond = { request -> BondReadResult.Unreadable(request, "bluetooth off") })
        port.forget = { _, _, _ -> ForgetOutcome.FORGOTTEN }
        rt.openWindow(addr, op, 1L, t0)
        rt.closeWindow(t0 + 1_000L)
        rt.feedReading(rt.unreadable("bluetooth off", t0 + 2_000L), t0 + 2_000L)
        assertEquals(UnpairPhase.AWAITING_STRONG, rt.state.phase)

        var now = t0 + 3_000L
        repeat(UnpairStateModel.MAX_STRONG_READS + 2) {
            rt.tick(now)
            now += UnpairStateModel.DEADLINE_MILLIS
        }
        assertEquals(UnpairPhase.NEEDS_USER, rt.state.phase)
        assertTrue(rt.state.canRequestRecheck(now))
        rt.userRetry(now)
        assertTrue(rt.pending.contains(UnpairAction.READ_STRONG_EVIDENCE))
        assertEquals(UnpairPhase.AWAITING_STRONG, rt.state.phase)
    }

    @Test
    fun `a recheck inside the window is refused by the runtime`() {
        val (rt, _) = runtime()
        rt.openWindow(addr, op, 1L, t0)
        rt.userRetry(t0 + 500L)
        assertTrue(rt.lastRefused)
        assertEquals(UnpairPhase.WINDOW_OPEN, rt.state.phase)
        rt.closeWindow(t0 + 1_000L)
        assertEquals(UnpairPhase.AWAITING_STRONG, rt.state.phase)
    }

    // ================================================================ v7 整批 P1-A

    @Test
    fun `a new same device wish supersedes the stale cleanup of that device`() {
        // 复审 v7 整批 P1-A：旧清理待执行 → 用户重新选同一台 A（代次前进）→ 旧守卫/旧证据
        // 不得清掉新意愿对应的设备记忆。与"仅暂停仍可清旧记忆"是两回事。
        val (rt, port) = runtime(bond = { request ->
            BondReadResult.Reading(request, BondEvidence.NONE_CONFIRMED)
        })
        port.forget = { _, _, _ -> ForgetOutcome.FORGOTTEN }
        rt.openWindow(addr, op, 1L, t0)       // 清理 A 的待执行动作，意愿代次 1
        rt.closeWindow(t0 + 1_000L)
        assertEquals(PendingEffect.FORGET_DEVICE, rt.state.deferred.effect)

        // 用户重新选择同一台 A，意愿代次前进到 2（旧读数说"A 已解绑"也拦不住）。
        rt.enterDevice(addr, wishVersion = 2L)
        assertEquals(GuardOutcome.TARGET_SUPERSEDED, rt.resolveGuard(t0 + 2_000L))
        // 待办被作废，设备记忆（rememberedAddress）保留并与新意愿一致；端口一次没被调用。
        assertFalse(rt.state.hasPendingEffect)
        assertEquals(addr, rt.rememberedAddress)
        assertEquals(0, port.forgets())
    }

    // ================================================================ v7 整批 P1-B

    @Test
    fun `a late reading from a previous instance is dropped after restart`() {
        // 复审 v7 整批 P1-B：旧实例的迟到读数在新实例重建后必须被丢弃，
        // 否则地址/操作/意愿/序号全相同的旧读数会被当成新一轮读数。
        val (rt, _) = runtime(bond = { request ->
            BondReadResult.Unreadable(request, "permission")
        })
        rt.openWindow(addr, op, 1L, t0)
        rt.closeWindow(t0 + 1_000L)
        assertEquals(UnpairPhase.AWAITING_STRONG, rt.state.phase)
        assertFalse(rt.state.hasPendingEffect)

        // 模拟旧实例发出的一次读数请求及其迟到读数（已带旧实例的会话标识）。
        val staleRequest = rt.currentRequest(t0 + 1_500L)
        val staleReading = rt.reading(BondEvidence.NONE_CONFIRMED, t0 + 1_600L, request = staleRequest)

        // 进程重建：新实例有全新会话标识、本地序号重置。
        rt.restart(t0 + 2_000L)
        assertEquals(UnpairPhase.AWAITING_STRONG, rt.state.phase)
        rt.feedReading(staleReading, t0 + 2_100L)
        // 旧实例迟到读数：instanceId 不同 → 被丢弃，事务不被它下结论（不会误收口成 REMOVED）。
        assertTrue(rt.events.any { it.startsWith("stale_reading:") })
        assertEquals(UnpairPhase.AWAITING_STRONG, rt.state.phase)
        assertFalse(rt.state.hasPendingEffect)
    }

    @Test
    fun `a system passive broadcast triggers a fresh authenticated read`() {
        // 复审 v8 批次 P1-C：系统被动广播不能伪造"当前读取身份"，
        // 必须发起一次新的、带真实会话身份的请求，由其回执走正常过滤与守卫流程。
        val (rt, port) = runtime(bond = { request ->
            BondReadResult.Reading(request, BondEvidence.NONE_CONFIRMED)
        })
        rt.openWindow(addr, op, 1L, t0)
        rt.closeWindow(t0 + 1_000L)
        assertEquals(PendingEffect.FORGET_DEVICE, rt.state.deferred.effect)

        val readsBefore = port.calls.count { it.startsWith("read:") }
        // 模拟蓝牙栈广播某设备 Bond 状态变化：走独立事件路径，不伪造当前读取身份。
        rt.onSystemBondEvent(addr, t0 + 1_500L)
        val readsAfter = port.calls.count { it.startsWith("read:") }
        assertTrue("a passive broadcast must issue a fresh read", readsAfter > readsBefore)
        // 新读数的身份是本会话的（instanceId 与序号都有效），经 feedReading 正常过滤后进入模型。
        assertFalse(rt.events.contains("unverified_reading"))
    }

    @Test
    fun `a passive broadcast is ignored while the effect is held`() {
        // 复审 v8 批次 P1-C + P1-A：暂停期间不主动读，被动广播也不伪造身份、不发读取。
        val (rt, port) = runtime(request = RemovalRequestOutcome.REJECTED)
        rt.openWindow(addr, op, 1L, t0)
        rt.suppressReconnect(wishVersion = 1L)
        rt.pauseAutoConnect()
        rt.closeWindow(t0 + 1_000L)
        assertEquals(GuardOutcome.PAUSED_BY_USER, rt.resolveGuard(t0 + 2_000L))
        assertTrue(rt.state.effectHeldByUser)
        val readsBefore = port.calls.count { it.startsWith("read:") }

        rt.onSystemBondEvent(addr, t0 + 3_000L)
        assertEquals(readsBefore, port.calls.count { it.startsWith("read:") })
        assertTrue(rt.events.contains("system_bond_event:$addr"))
    }

    // ================================================================ v8 批次 P1-1 / P1-2

    @Test
    fun `a passive event for another device does not rewrite the current target`() {
        // 复审 v8 批次 P1-1：系统广播某设备 Bond 变化 ≠ 用户连接了它。被动事件只作为该设备
        // 状态的线索，绝不改写用户当前目标 / 设备记忆 / 连接意愿。
        val (rt, port) = runtime()
        port.bond = { request -> BondReadResult.Unreadable(request, "passive probe") }
        // 用户当前连着 B（活动目标与设备记忆都是 B）；解绑事务目标是 A（本测只隔离上下文）。
        rt.enterDevice(other, wishVersion = 2L)
        assertEquals(other, rt.currentAddress)
        assertEquals(other, rt.rememberedAddress)
        assertEquals(false, rt.autoConnectPaused)

        val readsBefore = port.calls.count { it.startsWith("read:") }
        // 蓝牙栈广播 A 的 Bond 状态变化：走独立事件路径，不得改写 currentAddress/rememberedAddress。
        rt.onSystemBondEvent(addr, t0 + 500L)
        assertEquals(other, rt.currentAddress)
        assertEquals(other, rt.rememberedAddress)
        assertEquals(false, rt.autoConnectPaused)
        // 但仍会针对 A 发起一次新鲜读取（被动事件作为线索），且读取身份是本会话的。
        assertTrue("a passive broadcast must issue a fresh read", port.calls.count { it.startsWith("read:") } > readsBefore)
        assertFalse(rt.events.contains("unverified_reading"))
    }

    @Test
    fun `a passive event while paused does not rewrite any context even for another device`() {
        // 复审 v8 批次 P1-1 + P1-A：暂停期间不主动读，被动广播也不伪造身份、不改写任何上下文，
        // 即使广播的是另一台设备 B。
        val (rt, port) = runtime(request = RemovalRequestOutcome.REJECTED)
        port.restore = { _, _, _ -> RestoreOutcome.TAKEN_OVER }
        rt.openWindow(addr, op, 1L, t0)
        rt.suppressReconnect(wishVersion = 1L)
        rt.pauseAutoConnect()
        rt.closeWindow(t0 + 1_000L)
        assertEquals(GuardOutcome.PAUSED_BY_USER, rt.resolveGuard(t0 + 2_000L))
        assertTrue(rt.state.effectHeldByUser)
        assertEquals(null, rt.currentAddress)
        assertEquals(true, rt.autoConnectPaused)
        assertEquals(addr, rt.rememberedAddress)  // 暂停仍记住 A

        val readsBefore = port.calls.count { it.startsWith("read:") }
        // 蓝牙栈广播 B 的 Bond 变化：暂停期间应被忽略，不读、不改写。
        rt.onSystemBondEvent(other, t0 + 3_000L)
        assertEquals(null, rt.currentAddress)            // 没把当前目标改成 B
        assertEquals(true, rt.autoConnectPaused)         // 暂停没被解除
        assertEquals(addr, rt.rememberedAddress)         // 设备记忆没动
        assertEquals(readsBefore, port.calls.count { it.startsWith("read:") })
        assertTrue(rt.events.contains("system_bond_event:$other"))
    }

    @Test
    fun `an unissued but in range reading is rejected as unsolicited`() {
        // 复审 v8 批次 P1-2：序号未过时仍可能是从未登记（伪造/错乱）的请求。必须核对
        // "这个请求确实由本会话发出过"，否则丢弃（unsolicited_reading）。
        val (rt, _) = runtime()
        val probe = rt.currentRequest(t0)  // 用本会话真实 instanceId 发一个请求（登记序号 1）
        // 伪造一个序号在范围内（> 已发出最大值）但本会话从未发出的读数。
        val forged = rt.reading(BondEvidence.NONE_CONFIRMED, t0 + 500L, request = probe.copy(requestId = 999L))
        rt.feedReading(forged, t0 + 500L)
        assertTrue(rt.events.any { it.startsWith("unsolicited_reading:") })
        assertFalse(rt.events.any { it.startsWith("stale_reading:") })
        assertFalse(rt.events.any { it.startsWith("unverified_reading:") })
        // 事务不被伪造读数下结论。
        assertEquals(UnpairPhase.IDLE, rt.state.phase)
    }

    // ================================================================ v7 整批 P1-C

    @Test
    fun `a later persist failure after the removal was already issued is reported distinctly`() {
        // 复审 v7 整批 P1-C：首次落盘成功（系统解绑请求已发出）→ 后续落盘失败。
        // 不得复用"本次没有执行解绑"，也不得报"已可靠保存"；恢复责任仍可见。
        val (rt, port) = runtime(bond = { request ->
            BondReadResult.Reading(request, BondEvidence.NONE_CONFIRMED)
        })
        port.forget = { _, _, _ -> ForgetOutcome.FORGOTTEN }
        // 第一次：写盘成功，系统解绑请求已发出。
        assertEquals(UnpairRunOutcome.PROCEEDED, rt.openWindow(addr, op, 1L, t0))
        assertEquals(1, port.removals())

        // 之后写盘失败。
        rt.persistFails = true
        rt.closeWindow(t0 + 1_000L)
        // 既非"已可靠保存"也非"本次没有执行解绑"：是第三种状态。
        assertTrue(rt.lastRunOutcome is UnpairRunOutcome.NOT_DURABLE)
        assertFalse(rt.lastRunOutcome is UnpairRunOutcome.PROCEEDED)
        assertFalse(rt.lastRunOutcome is UnpairRunOutcome.NOT_SAVED)
        // 内存态仍推进到 REMOVED，恢复责任（清记忆待执行）仍可见。
        assertEquals(UnpairPhase.REMOVED, rt.state.phase)
        assertEquals(PendingEffect.FORGET_DEVICE, rt.state.deferred.effect)
    }

    // ================================================================ v9（Phase D）问题 A

    @Test
    fun `a passive event while paused but not yet held does not read or rewrite context`() {
        // 复审 v9 问题 A：用户已暂停（autoConnectPaused=true）但事务还没走到把 effectHeldByUser
        // 置真的守卫分支。此时收到被动广播，绝不能主动读、不能补连、不能改写当前目标/设备记忆。
        val (rt, port) = runtime()
        rt.openWindow(addr, op, 1L, t0)
        rt.pauseAutoConnect()                  // autoConnectPaused=true，currentAddress=null
        // 关键：不调用 resolveGuard，所以 effectHeldByUser 仍是 false；
        // 但暂停分支（autoConnectPaused）已经生效，被动事件应被挡下。
        assertEquals(false, rt.state.effectHeldByUser)
        assertEquals(true, rt.autoConnectPaused)
        assertEquals(null, rt.currentAddress)
        assertEquals(addr, rt.rememberedAddress)

        val readsBefore = port.calls.count { it.startsWith("read:") }
        rt.onSystemBondEvent(addr, t0 + 3_000L)
        // 暂停但未 held：不主动读、不改写任何上下文。
        assertEquals(readsBefore, port.calls.count { it.startsWith("read:") })
        assertTrue(rt.events.contains("system_bond_event:$addr"))
        assertEquals(null, rt.currentAddress)
        assertEquals(true, rt.autoConnectPaused)
        assertEquals(addr, rt.rememberedAddress)

        // 主动核对（closeWindow 走主动读数路径，不受暂停分支影响）仍会发起读取。
        rt.closeWindow(t0 + 4_000L)
        assertTrue(port.calls.count { it.startsWith("read:") } > readsBefore)
    }

    // ================================================================ v9（Phase D）问题 B

    @Test
    fun `a duplicate in-progress for the same request does not re-advance the window budget`() {
        // 复审 v9 问题 B：同一在途请求的 InProgress 重复回执不得重复推进窗口检查次数。
        val (rt, _) = runtime(bond = { request -> BondReadResult.InProgress(request) })
        rt.openWindow(addr, op, 1L, t0)
        rt.closeWindow(t0 + 1_000L)            // 第一次 InProgress：windowChecks=1，windowRequest 固定
        assertEquals(1, rt.state.windowChecks)

        val req = rt.windowRequest!!           // 这次窗口那一次读取的请求身份
        // 同一请求的 InProgress 重复送达（例如系统回调重发）。
        rt.feedReading(rt.inProgress(t0 + 1_500L, request = req), t0 + 1_500L)
        assertEquals(1, rt.state.windowChecks) // 不应再次推进
        assertTrue(rt.events.any { it.startsWith("in_progress_already_counted:${req.requestId}") })
    }

    @Test
    fun `a duplicate final reading for an already settled request is dropped`() {
        // 复审 v9 问题 B：已结算请求再次回执不得重复消费。
        val (rt, _) = runtime(bond = { request ->
            BondReadResult.Reading(request, BondEvidence.NONE_CONFIRMED)
        })
        rt.openWindow(addr, op, 1L, t0)
        val req = rt.currentRequest(t0 + 500L)  // 登记一个在途请求（地址 addr）
        rt.feedReading(rt.reading(BondEvidence.NONE_CONFIRMED, t0 + 600L, request = req), t0 + 600L)
        assertFalse(rt.events.any { it.startsWith("duplicate_settled_reading:") })

        // 同一请求的读数再次送达：应判定重复丢弃，不再处理。
        rt.feedReading(rt.reading(BondEvidence.NONE_CONFIRMED, t0 + 1_000L, request = req), t0 + 1_000L)
        assertTrue(rt.events.any { it.startsWith("duplicate_settled_reading:${req.requestId}") })
    }

    @Test
    fun `a late reading for an in-flight request is not dropped for having a smaller sequence`() {
        // 复审 v9 问题 B：跨设备/并发在途请求不能因另一请求序号更大而被互相丢弃。
        // 旧实现用 requestId < lastIssuedRequestId 判迟到，会把"序号较小但仍在途"的读数误丢。
        val (rt, _) = runtime()
        val r1 = rt.currentRequest(t0)                                  // 在途请求 1（地址 addr）
        val r2 = rt.currentRequest(t0 + 1).copy(address = other)        // 在途请求 2（地址 other，序号更大）
        assertEquals(2, r2.requestId)

        // 序号更小（1）但仍在途的读数送达：必须被处理，不得判成 stale_reading / reading_not_in_flight。
        rt.feedReading(rt.reading(BondEvidence.NONE_CONFIRMED, t0 + 2_000L, request = r1), t0 + 2_000L)
        assertFalse(rt.events.any { it.startsWith("stale_reading:") })
        assertFalse(rt.events.any { it.startsWith("reading_not_in_flight:") })
        assertFalse(rt.events.any { it.startsWith("duplicate_settled_reading:") })
    }

    @Test
    fun `a reading whose request metadata does not match the issued request is dropped`() {
        // 复审 v9 集成项 1：在途记录不能只按序号认，必须核对完整请求身份；
        // 序号存在但返回的元数据（地址/操作/意愿/实例）被替换 → 丢弃，不按序号误认。
        val (rt, _) = runtime()
        rt.openWindow(addr, op, 1L, t0)
        val issued = rt.currentRequest(t0 + 1_000L)
        val forged = issued.copy(address = other)
        rt.feedReading(
            rt.reading(BondEvidence.NONE_CONFIRMED, t0 + 2_000L, request = forged),
            t0 + 2_000L,
        )
        assertTrue(rt.events.any { it.startsWith("mismatched_request_identity:${issued.requestId}") })
    }

    // ================================================================ v9（Phase D）四项决定 · 资源

    @Test
    fun `the save-failure prompt exists in all four locales`() {
        // 复审 v9 决定 4：NOT_DURABLE 必须映射到明确说"状态保存失败"的资源，四语齐备。
        var dir = File(checkNotNull(System.getProperty("user.dir")) { "user.dir not set" })
        var base: File? = null
        repeat(4) {
            val candidate = File(dir, "app/src/main/res")
            if (candidate.exists()) { base = candidate; return@repeat }
            val c2 = File(dir, "src/main/res")
            if (c2.exists()) { base = c2; return@repeat }
            dir = dir.parentFile ?: dir
        }
        assertNotNull("could not locate res dir", base)
        val locales = listOf("values", "values-en", "values-es", "values-fr")
        for (locale in locales) {
            val file = File(base!!, "$locale/strings.xml")
            assertTrue("missing resource file: $locale", file.exists())
            val text = file.readText()
            assertTrue("$locale must define unpair_device_not_durable", text.contains("name=\"unpair_device_not_durable\""))
            assertTrue("$locale must define unpair_device_aborted_no_recovery", text.contains("name=\"unpair_device_aborted_no_recovery\""))
            val value = Regex("""<string name="unpair_device_not_durable">([\s\S]*?)</string>""")
                .find(text)?.groupValues?.get(1) ?: ""
            // 文案必须明确说明"保存失败"，不能只是"正在执行"。
            assertTrue(
                "$locale unpair_device_not_durable must mention save failure",
                value.contains("保存") || value.contains("saved") ||
                    value.contains("guardar") || value.contains("enregistr"),
            )
        }
    }

    // ================================================================ v9（Phase D）整合：存储失败 + 重建

    @Test
    fun `not-durable outcome keeps the cleanup pending and survives a restart without executing effects`() {
        // 复审 v9 整合：存储失败（NOT_DURABLE）+ Service 重建，使用假解绑端口，
        // 任何清记忆/补连副作用都不许在内存未可靠落盘时执行（真实 removeBond 由接线层在恰当时候才调用，本批次不接）。
        val (rt, port) = runtime(bond = { request ->
            BondReadResult.Reading(request, BondEvidence.NONE_CONFIRMED)
        })
        port.forget = { _, _, _ -> ForgetOutcome.FORGOTTEN }
        rt.openWindow(addr, op, 1L, t0)
        rt.persistFails = true
        rt.closeWindow(t0 + 1_000L)
        assertTrue(rt.lastRunOutcome is UnpairRunOutcome.NOT_DURABLE)
        // 内存态推进到 REMOVED，但清记忆待执行且被写盘失败挡下：假端口的 forget 一次都不许被调。
        assertEquals(UnpairPhase.REMOVED, rt.state.phase)
        assertEquals(PendingEffect.FORGET_DEVICE, rt.state.deferred.effect)
        rt.resolveGuard(t0 + 2_000L)
        assertNull(rt.executeForget(t0 + 2_500L))
        assertEquals(0, port.forgets())

        // Service 重建：最后一个可靠快照是 openWindow 时落盘的 WINDOW_OPEN（closeWindow 那次
        // 因写盘失败没存住）；reviveAfterRestore 把读回的 WINDOW_OPEN 接回 AWAITING_STRONG 轨道。
        rt.persistFails = false
        rt.restart(t0 + 3_000L)
        assertEquals(UnpairPhase.AWAITING_STRONG, rt.state.phase)
        // 重建后未引入任何清记忆/补连副作用。
        assertEquals(0, port.forgets())
        assertEquals(0, port.restores())
    }
}
