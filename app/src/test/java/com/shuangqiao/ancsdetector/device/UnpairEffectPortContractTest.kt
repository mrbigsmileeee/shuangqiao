package com.shuangqiao.ancsdetector.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [UnpairEffectPort] 的 JVM 契约测试（复审 fix10 v4 §一.1 第一步 / v5 §二）。
 *
 * 验的不是"实现写没写"，而是**返回值语义在模型里各自导致什么**：
 * 结果未知 ≠ 拒绝、处理中 ≠ 读数、跳过 ≠ 完成、重复执行 ≠ 第二次副作用，
 * 以及读数身份必须来自发起时的请求、不能事后贴标签。
 */
class UnpairEffectPortContractTest {
    private val addr = "AA:BB:CC:DD:EE:FF"
    private val other = "11:22:33:44:55:66"
    private val t0 = 1_000_000L
    private val op = 7L

    private fun runtime(
        bond: (BondReadRequest) -> BondReadResult = { request ->
            BondReadResult.Reading(request, BondEvidence.BONDED_CONFIRMED)
        },
        removal: (String, Long) -> RemovalRequestOutcome = { _, _ -> RemovalRequestOutcome.ACCEPTED },
    ): Pair<UnpairSimulatedRuntime, FakeUnpairEffectPort> {
        val port = FakeUnpairEffectPort()
        port.bond = bond
        port.removal = removal
        val rt = UnpairSimulatedRuntime(port)
        // 复审 v6 P1-C：事务目标与"当前设备/设备记忆"是两件事，这里显式预置上下文，
        // 不再依赖 openWindow 顺手改写。
        rt.enterDevice(addr, wishVersion = 1L)
        return rt to port
    }

    // ---------------------------------------------------------------- requestRemoval

    @Test
    fun `an unknown request result is treated as possibly accepted`() {
        val (rt, port) = runtime(removal = { _, _ -> RemovalRequestOutcome.UNKNOWN })
        rt.openWindow(addr, op, 1L, t0)
        // 端口必须拿到这次操作的身份，不能事后由调用方贴标签。
        assertEquals(listOf("removal:$addr@$op"), port.calls)
        assertEquals(RemovalRequestOutcome.UNKNOWN, rt.lastRequestOutcome)

        rt.closeWindow(t0 + 1_000L)
        assertEquals(RemovalAcceptance.IN_FLIGHT, rt.state.acceptance)
        assertEquals(UnpairPhase.AWAITING_STRONG, rt.state.phase)
        assertFalse(rt.lastRefused)
    }

    @Test
    fun `an accepted request is settled only by a later unbonded reading`() {
        val (rt, _) = runtime()
        rt.openWindow(addr, op, 1L, t0)
        rt.closeWindow(t0 + 1_000L)
        assertEquals(UnpairPhase.AWAITING_STRONG, rt.state.phase)
        rt.feedReading(rt.reading(BondEvidence.NONE_CONFIRMED, t0 + 2_000L), t0 + 2_000L)
        assertEquals(UnpairPhase.REMOVED, rt.state.phase)
        assertEquals(PendingEffect.FORGET_DEVICE, rt.state.deferred.effect)
    }

    @Test
    fun `a rejected request settles on the bonded reading`() {
        val (rt, _) = runtime(removal = { _, _ -> RemovalRequestOutcome.REJECTED })
        rt.openWindow(addr, op, 1L, t0)
        rt.closeWindow(t0 + 1_000L)
        assertEquals(UnpairPhase.BONDED, rt.state.phase)
        assertEquals(RemovalAcceptance.REJECTED, rt.state.acceptance)
    }

    @Test
    fun `a request that was never issued leaves the acceptance alone`() {
        val (rt, port) = runtime(removal = { _, _ -> RemovalRequestOutcome.NOT_CALLED })
        rt.openWindow(addr, op, 1L, t0)
        rt.closeWindow(t0 + 1_000L)
        assertEquals(RemovalAcceptance.NOT_SENT, rt.state.acceptance)
        assertEquals(UnpairPhase.BONDED, rt.state.phase)
        assertTrue(port.calls.contains("removal:$addr@$op"))
    }

    @Test
    fun `a first persist failure calls no system port at all`() {
        // 复审 v5 P1-A：写盘失败不是"被拒绝"，不许拿 refused 间接当"已保存"。
        val (rt, port) = runtime()
        rt.persistFails = true
        rt.openWindow(addr, op, 1L, t0)

        assertEquals(0, port.removals())
        assertFalse(rt.lastRefused)
        assertEquals(UnpairPhase.IDLE, rt.state.phase)
        assertNull(rt.pending.firstOrNull())
        assertTrue(rt.events.contains("request_skipped:state_not_durable"))
    }

    // ---------------------------------------------------------------- readBond

    @Test
    fun `an in progress read does not close the window but does schedule a retry`() {
        // 复审 v5 P1-C：处理中不误报成功，但也不能没人推进。
        val (rt, _) = runtime(bond = { request -> BondReadResult.InProgress(request) })
        rt.openWindow(addr, op, 1L, t0)
        rt.closeWindow(t0 + 1_000L)

        assertEquals(UnpairPhase.WINDOW_OPEN, rt.state.phase)
        assertEquals(1, rt.state.windowChecks)
        assertEquals(RemovalAcceptance.IN_FLIGHT, rt.state.acceptance)
        assertTrue(rt.state.nextCheckAtMillis > t0 + 1_000L)
        assertTrue(rt.pending.contains(UnpairAction.SCHEDULE_DEADLINE))
    }

    @Test
    fun `an unreadable bond closes the window into awaiting without a conclusion`() {
        val (rt, _) = runtime(bond = { request -> BondReadResult.Unreadable(request, "bluetooth off") })
        rt.openWindow(addr, op, 1L, t0)
        rt.closeWindow(t0 + 1_000L)
        assertEquals(UnpairPhase.AWAITING_STRONG, rt.state.phase)
        assertFalse(rt.state.hasPendingEffect)
    }

    @Test
    fun `a reading taken while the service is down is downgraded`() {
        val (rt, _) = runtime(bond = { request ->
            BondReadResult.Reading(request, BondEvidence.NONE_CONFIRMED, serviceAvailable = false)
        })
        rt.openWindow(addr, op, 1L, t0)
        rt.closeWindow(t0 + 1_000L)
        // 服务不可用时的 BOND_NONE 是默认值，不许当成"已解绑"。
        assertEquals(UnpairPhase.AWAITING_STRONG, rt.state.phase)
    }

    @Test
    fun `a reading keeps the identity of the request that produced it`() {
        // 复审 v5 P1-B：身份来自请求，不是调用方事后贴的。
        val (rt, _) = runtime()
        rt.openWindow(addr, op, 1L, t0)
        val request = BondReadRequest(addr, op, 1L, t0 + 500L)
        val reading = BondReadResult.Reading(request, BondEvidence.NONE_CONFIRMED, t0 + 600L).toReading()
        assertEquals(addr, reading?.address)
        assertEquals(op, reading?.operationId)
        assertEquals(1L, reading?.wishVersion)
        assertEquals(t0 + 600L, reading?.sampledAtMillis)
    }

    @Test
    fun `a reading for an older operation cannot be relabelled as the new one`() {
        // 复审 v5 P1-B 场景二 / v9 集成项 1：同一地址、新操作之后，旧读数迟到。
        // 本会话身份（有效 instanceId + 已发出序号）但元数据被替换（operationId=op-1），
        // 属于"序号存在但返回的元数据不匹配"→ 边界直接丢弃，绝不按序号误认。
        // （模型层所有权判定仍由 UnpairStateModelTest 的 another operation/another device 覆盖。）
        val (rt, _) = runtime()
        rt.openWindow(addr, op, 1L, t0)
        rt.closeWindow(t0 + 1_000L)
        val req = rt.currentRequest(t0 + 2_000L).copy(operationId = op - 1)
        val stale = rt.reading(BondEvidence.NONE_CONFIRMED, t0 + 2_000L, request = req)
        rt.feedReading(stale, t0 + 2_000L)
        // 旧操作的读数不能给新事务下结论（被边界丢弃，状态不变）。
        assertEquals(UnpairPhase.AWAITING_STRONG, rt.state.phase)
        assertTrue(rt.events.any { it.startsWith("mismatched_request_identity:") })
    }

    @Test
    fun `a reading for another device is refused`() {
        // v9 集成项 1：序号存在但地址被替换（返回的请求元数据不匹配）→ 边界直接丢弃；
        // 模型层"另一台设备"所有权判定仍由 UnpairStateModelTest 覆盖。
        val (rt, _) = runtime()
        rt.openWindow(addr, op, 1L, t0)
        rt.closeWindow(t0 + 1_000L)
        val req = rt.currentRequest(t0 + 2_000L).copy(address = other)
        val foreign = rt.reading(BondEvidence.NONE_CONFIRMED, t0 + 2_000L, request = req)
        rt.feedReading(foreign, t0 + 2_000L)
        assertEquals(UnpairPhase.AWAITING_STRONG, rt.state.phase)
        assertTrue(rt.events.any { it.startsWith("mismatched_request_identity:") })
    }

    @Test
    fun `an unverified reading with empty identity is dropped at the boundary`() {
        // 复审 v8 批次 P1-C：空 instanceId / 序号为 0 的读数身份不可验证，
        // 不能当作"当前读取结果"直接喂给模型——未知来源不得自动升级成可信读数。
        val (rt, _) = runtime()
        rt.openWindow(addr, op, 1L, t0)
        rt.closeWindow(t0 + 1_000L)
        val unknown = rt.reading(
            BondEvidence.NONE_CONFIRMED,
            t0 + 2_000L,
            request = BondReadRequest(addr, op, 1L, t0 + 2_000L),
        )
        rt.feedReading(unknown, t0 + 2_000L)
        assertTrue(rt.events.any { it.startsWith("unverified_reading") })
        assertFalse(rt.events.contains("refused"))
        assertEquals(UnpairPhase.AWAITING_STRONG, rt.state.phase)
    }

    // ---------------------------------------------------------------- forgetDevice

    @Test
    fun `forget treats absent the same way as forgotten`() {
        for (outcome in listOf(ForgetOutcome.FORGOTTEN, ForgetOutcome.ABSENT)) {
            val (rt, port) = runtime(bond = { request ->
                BondReadResult.Reading(request, BondEvidence.NONE_CONFIRMED)
            })
            port.forget = { _, _, _ -> outcome }
            rt.openWindow(addr, op, 1L, t0)
            rt.closeWindow(t0 + 1_000L)
            assertEquals(PendingEffect.FORGET_DEVICE, rt.state.deferred.effect)
            assertEquals(GuardOutcome.SATISFIED, rt.resolveGuard(t0 + 2_000L))
            assertEquals(outcome.name, outcome, rt.executeForget(t0 + 2_500L))
            assertFalse(outcome.name, rt.state.hasPendingEffect)
        }
    }

    @Test
    fun `a skipped forget is dropped and not reported as success`() {
        val (rt, port) = runtime(bond = { request ->
            BondReadResult.Reading(request, BondEvidence.NONE_CONFIRMED)
        })
        port.forget = { _, _, _ -> ForgetOutcome.SKIPPED_TARGET_CHANGED }
        rt.openWindow(addr, op, 1L, t0)
        rt.closeWindow(t0 + 1_000L)
        rt.resolveGuard(t0 + 2_000L)
        assertEquals(ForgetOutcome.SKIPPED_TARGET_CHANGED, rt.executeForget(t0 + 2_500L))
        assertFalse(rt.state.hasPendingEffect)
        assertFalse(rt.events.contains("ask_user"))
    }

    @Test
    fun `a failed forget keeps the responsibility`() {
        val (rt, port) = runtime(bond = { request ->
            BondReadResult.Reading(request, BondEvidence.NONE_CONFIRMED)
        })
        port.forget = { _, _, _ -> ForgetOutcome.FAILED }
        rt.openWindow(addr, op, 1L, t0)
        rt.closeWindow(t0 + 1_000L)
        rt.resolveGuard(t0 + 2_000L)
        assertEquals(ForgetOutcome.FAILED, rt.executeForget(t0 + 2_500L))
        assertTrue(rt.state.hasPendingEffect)
        assertTrue(rt.events.contains("forget_failed_kept"))
    }

    // ---------------------------------------------------------------- restoreConnection

    @Test
    fun `restore treats already connected as a consumed debt`() {
        for (outcome in listOf(RestoreOutcome.TAKEN_OVER, RestoreOutcome.ALREADY_CONNECTED)) {
            // 解绑被明确拒绝，事务才会终结成"仍配对"，补连才有机会被排上。
            val (rt, port) = runtime(removal = { _, _ -> RemovalRequestOutcome.REJECTED })
            port.restore = { _, _, _ -> outcome }
            rt.openWindow(addr, op, 1L, t0)
            rt.suppressReconnect(wishVersion = 1L)
            rt.closeWindow(t0 + 1_000L)
            assertTrue(outcome.name, rt.state.debt)
            assertEquals(outcome.name, PendingEffect.RESTORE_DEBT, rt.state.deferred.effect)
            assertEquals(GuardOutcome.SATISFIED, rt.resolveGuard(t0 + 2_000L))
            assertEquals(outcome.name, outcome, rt.executeRestore(t0 + 2_500L))
            assertFalse(outcome.name, rt.state.debt)
            assertFalse(outcome.name, rt.state.hasPendingEffect)
        }
    }

    @Test
    fun `a restore skipped for newer intent clears the debt without connecting`() {
        val (rt, port) = runtime(removal = { _, _ -> RemovalRequestOutcome.REJECTED })
        port.restore = { _, _, _ -> RestoreOutcome.SKIPPED_NEWER_WISH }
        rt.openWindow(addr, op, 1L, t0)
        rt.suppressReconnect(wishVersion = 1L)
        rt.closeWindow(t0 + 1_000L)
        assertEquals(GuardOutcome.SATISFIED, rt.resolveGuard(t0 + 2_000L))
        assertEquals(RestoreOutcome.SKIPPED_NEWER_WISH, rt.executeRestore(t0 + 2_500L))
        assertFalse(rt.state.debt)
        assertFalse(rt.state.hasPendingEffect)
        assertFalse(rt.lastRefused)
    }

    // ---------------------------------------------------------------- v6 身份、暂停与上下文

    @Test
    fun `a not saved run returns a message the user can act on`() {
        // 复审 v6 决策 1：不许只记日志。要给出可展示、且不含设备信息的结构化结果。
        val (rt, port) = runtime()
        rt.persistFails = true
        val outcome = rt.openWindow(addr, op, 1L, t0)

        assertTrue(outcome is UnpairRunOutcome.NOT_SAVED)
        val notSaved = outcome as UnpairRunOutcome.NOT_SAVED
        // 这个 phase 是"本想进入、但没存住"的那一步，用于诊断，不是当前状态。
        assertEquals(UnpairPhase.WINDOW_OPEN, notSaved.phase)
        assertEquals(UnpairPhase.IDLE, rt.state.phase)
        assertTrue(notSaved.userMessage.isNotEmpty())
        assertFalse(notSaved.userMessage.contains(addr))
        assertFalse(notSaved.userMessage.contains("验证码"))
        assertEquals(0, port.removals())
    }

    @Test
    fun `a first persist failure leaves the current device untouched`() {
        // 复审 v6 P1-C：写盘失败时连上下文都不许被"解绑目标"顶掉。
        val (rt, port) = runtime()
        rt.persistFails = true
        rt.openWindow(other, op + 1, 1L, t0)

        assertEquals(addr, rt.currentAddress)
        assertEquals(addr, rt.rememberedAddress)
        assertEquals(0, port.removals())
        assertEquals(UnpairPhase.IDLE, rt.state.phase)
    }

    @Test
    fun `removing another device does not take over the current one`() {
        // 预置"当前/记住 A，删除 B"：B 的配对没了，A 的上下文与连接责任不动。
        val (rt, port) = runtime(bond = { request ->
            BondReadResult.Reading(request, BondEvidence.NONE_CONFIRMED)
        })
        port.forget = { _, _, _ -> ForgetOutcome.FORGOTTEN }
        assertEquals(UnpairRunOutcome.PROCEEDED, rt.openWindow(other, op + 1, 1L, t0))
        rt.closeWindow(t0 + 1_000L)

        assertEquals(UnpairPhase.REMOVED, rt.state.phase)
        assertEquals(other, rt.state.address)
        assertEquals(addr, rt.currentAddress)
        assertEquals(addr, rt.rememberedAddress)

        assertEquals(GuardOutcome.SATISFIED, rt.resolveGuard(t0 + 2_000L))
        assertEquals(ForgetOutcome.FORGOTTEN, rt.executeForget(t0 + 2_500L))
        // 清的是 B，A 一次都没被碰。
        assertEquals(1, port.forgets())
        assertTrue(port.calls.contains("forget:$other@${op + 1}/1"))
    }

    @Test
    fun `a paused user never gets an automatic reconnect`() {
        // 复审 v6 P1-A：暂停 A、仍记住 A → 旧补连不得执行，但欠账要留着。
        val (rt, port) = runtime(removal = { _, _ -> RemovalRequestOutcome.REJECTED })
        port.restore = { _, _, _ -> RestoreOutcome.TAKEN_OVER }
        rt.openWindow(addr, op, 1L, t0)
        rt.suppressReconnect(wishVersion = 1L)
        rt.pauseAutoConnect()
        rt.closeWindow(t0 + 1_000L)
        assertEquals(PendingEffect.RESTORE_DEBT, rt.state.deferred.effect)

        assertEquals(GuardOutcome.PAUSED_BY_USER, rt.resolveGuard(t0 + 2_000L))
        assertNull(rt.executeRestore(t0 + 2_500L))
        assertEquals(0, port.restores())
        // 不是"作废"，只是暂缓：待办与欠账都还在，也不弹窗。
        assertTrue(rt.state.hasPendingEffect)
        assertTrue(rt.state.debt)
        assertFalse(rt.events.contains("ask_user"))
    }

    @Test
    fun `a paused user still gets its stale cleanup done`() {
        // 暂停不影响"清已解绑设备的记忆"：那台设备已经是历史了。
        val (rt, port) = runtime(bond = { request ->
            BondReadResult.Reading(request, BondEvidence.NONE_CONFIRMED)
        })
        port.forget = { _, _, _ -> ForgetOutcome.FORGOTTEN }
        rt.openWindow(addr, op, 1L, t0)
        rt.closeWindow(t0 + 1_000L)
        rt.pauseAutoConnect()
        assertEquals(GuardOutcome.SATISFIED, rt.resolveGuard(t0 + 2_000L))
        assertEquals(ForgetOutcome.FORGOTTEN, rt.executeForget(t0 + 2_500L))
        assertFalse(rt.state.hasPendingEffect)
    }

    @Test
    fun `resuming auto connect claims the held reconnect`() {
        // 复审 v8 批次 P1-B：持有中的补连在用户主动连接同一台设备时直接认领欠账、交连接层接管，
        // 模型不再另排守卫/补连（否则与连接层正在发起的 GATT 并发建立第二条连接）。
        val (rt, port) = runtime(removal = { _, _ -> RemovalRequestOutcome.REJECTED })
        port.restore = { _, _, _ -> RestoreOutcome.TAKEN_OVER }
        rt.openWindow(addr, op, 1L, t0)
        rt.suppressReconnect(wishVersion = 1L)
        rt.pauseAutoConnect()
        rt.closeWindow(t0 + 1_000L)
        assertEquals(GuardOutcome.PAUSED_BY_USER, rt.resolveGuard(t0 + 2_000L))

        // 用户恢复自动连接并主动连接同一台设备 → 认领欠账，连接层接管；模型不再另起 GATT。
        rt.resumeAutoConnect(addr, wishVersion = 2L)
        rt.userConnect(2L, t0 + 3_000L)
        assertTrue(rt.state.debtClaimPending)
        assertFalse(rt.state.hasPendingEffect)
        assertFalse(rt.pending.contains(UnpairAction.CHECK_EFFECT_GUARD))

        // 连接层回报"已接管" → 欠账结清。
        rt.connectResult(2L, tookOver = true, t0 + 3_500L)
        assertFalse(rt.state.debt)
        assertFalse(rt.state.debtClaimPending)
    }

    @Test
    fun `an older reading cannot pass the guard for a newer read`() {
        // 复审 v6 P1-B / v9 问题 B：旧实例（instanceId 不同）迟到读数，即使地址/操作/意愿/序号相同，
        // 也绝不许放行新实例的动作——核对边界直接判 stale_reading 丢弃；序列号大小不再是丢弃依据。
        val (rt, _) = runtime(bond = { request ->
            BondReadResult.Reading(request, BondEvidence.NONE_CONFIRMED)
        })
        rt.openWindow(addr, op, 1L, t0)
        rt.closeWindow(t0 + 1_000L)
        assertEquals(PendingEffect.FORGET_DEVICE, rt.state.deferred.effect)

        // 模拟旧实例（不同 sessionId）的一次读数迟到回来。
        val oldInstance = rt.currentRequest(t0 + 2_000L).copy(instanceId = "session-previous")
        val older = rt.reading(BondEvidence.BONDED_CONFIRMED, t0 + 2_000L, request = oldInstance)
        rt.feedReading(older, t0 + 2_600L)

        assertTrue(rt.events.any { it.startsWith("stale_reading:") })
    }

    @Test
    fun `an old in progress reading cannot advance the current window`() {
        // 复审 v6 P1-B：旧操作的"处理中"不许白白消耗窗口的重试预算。
        val (rt, _) = runtime(bond = { request -> BondReadResult.InProgress(request) })
        rt.openWindow(addr, op, 1L, t0)
        rt.closeWindow(t0 + 1_000L)
        assertEquals(1, rt.state.windowChecks)

        // 另一次读取（不是窗口那一次）报"处理中"：Fix B 之后事件带请求序号后缀，
        // 必须按前缀匹配；同一窗口之外的 InProgress 不得消耗窗口重试预算。
        val otherReq = rt.currentRequest(t0 + 2_000L)
        rt.feedReading(rt.inProgress(t0 + 2_000L, request = otherReq), t0 + 2_000L)
        assertEquals(1, rt.state.windowChecks)
        assertTrue(rt.events.any { it.startsWith("in_progress_not_our_window:") })
    }

    @Test
    fun `the port recompares intent when the forget actually runs`() {
        // 复审 v6 决策 3：内存凭证替代不了执行时的条件检查。
        val (rt, port) = runtime(bond = { request ->
            BondReadResult.Reading(request, BondEvidence.NONE_CONFIRMED)
        })
        port.forget = { _, _, _ -> ForgetOutcome.SKIPPED_WISH_CHANGED }
        rt.openWindow(addr, op, 1L, t0)
        rt.closeWindow(t0 + 1_000L)
        assertEquals(GuardOutcome.SATISFIED, rt.resolveGuard(t0 + 2_000L))
        assertEquals(ForgetOutcome.SKIPPED_WISH_CHANGED, rt.executeForget(t0 + 2_500L))
        // 跳过不是完成：不报成功。
        assertFalse(rt.state.hasPendingEffect)
        assertFalse(rt.events.contains("forget:FORGOTTEN"))
    }

    @Test
    fun `a reading from an older request cannot satisfy the guard`() {
        // 复审 v6 P1-B：设备/操作/意愿全对，只有"哪一次读取"不对 —— 仍不许放行。
        // 这一条直接钉住守卫本身，不靠编排层的 stale 检查兜底。
        val ticket = EffectTicket(op, PendingEffect.FORGET_DEVICE, addr, 1L)
        val context = UnpairTargetContext(activeAddress = addr, rememberedAddress = addr, wishVersion = 1L)
        val expected = BondReadRequest(addr, op, 1L, t0, requestId = 2L)

        val stale = BondReading(
            evidence = BondEvidence.NONE_CONFIRMED,
            address = addr,
            operationId = op,
            wishVersion = 1L,
            sampledAtMillis = t0,
            requestId = 1L,
        )
        assertEquals(
            GuardOutcome.INCONCLUSIVE,
            UnpairGuardEvaluator.evaluate(EffectGuard.TARGET_STILL_UNBONDED, ticket, stale, context, expected),
        )

        // 同一次读取才放行。
        val fresh = stale.copy(requestId = 2L)
        assertEquals(
            GuardOutcome.SATISFIED,
            UnpairGuardEvaluator.evaluate(EffectGuard.TARGET_STILL_UNBONDED, ticket, fresh, context, expected),
        )
    }

    // ---------------------------------------------------------------- 纯函数表

    @Test
    fun `the guard table maps readings to the four outcomes`() {
        val ticket = EffectTicket(op, PendingEffect.FORGET_DEVICE, addr, 1L)
        fun reading(evidence: BondEvidence, operationId: Long = op) =
            BondReading(evidence, addr, operationId, 1L, t0)
        val paused = UnpairTargetContext(activeAddress = null, rememberedAddress = addr, wishVersion = 1L)
        // 复审 v6 P1-B：守卫要的是"这一次读取"的请求身份，不能事后随手造一个。
        val expected = BondReadRequest(addr, op, 1L, t0)

        assertEquals(
            GuardOutcome.SATISFIED,
            UnpairGuardEvaluator.evaluate(EffectGuard.TARGET_STILL_UNBONDED, ticket, reading(BondEvidence.NONE_CONFIRMED), paused, expected),
        )
        assertEquals(
            GuardOutcome.CONTRADICTED,
            UnpairGuardEvaluator.evaluate(EffectGuard.TARGET_STILL_UNBONDED, ticket, reading(BondEvidence.BONDED_CONFIRMED), paused, expected),
        )
        assertEquals(
            GuardOutcome.INCONCLUSIVE,
            UnpairGuardEvaluator.evaluate(EffectGuard.TARGET_STILL_UNBONDED, ticket, reading(BondEvidence.UNREADABLE), paused, expected),
        )
        assertEquals(
            GuardOutcome.INCONCLUSIVE,
            UnpairGuardEvaluator.evaluate(EffectGuard.TARGET_STILL_UNBONDED, ticket, null, paused, expected),
        )
        // 旧操作的读数：身份不符 → 不可判定，绝不放行。
        assertEquals(
            GuardOutcome.INCONCLUSIVE,
            UnpairGuardEvaluator.evaluate(
                EffectGuard.TARGET_STILL_UNBONDED,
                ticket,
                reading(BondEvidence.NONE_CONFIRMED, operationId = op - 1),
                paused,
                expected,
            ),
        )
        assertEquals(
            GuardOutcome.TARGET_SUPERSEDED,
            UnpairGuardEvaluator.evaluate(
                EffectGuard.TARGET_STILL_UNBONDED,
                ticket,
                reading(BondEvidence.NONE_CONFIRMED),
                UnpairTargetContext(activeAddress = other, rememberedAddress = other, wishVersion = 2L),
                expected,
            ),
        )
        // App 已经不记得这台设备 → 作废。
        assertEquals(
            GuardOutcome.TARGET_SUPERSEDED,
            UnpairGuardEvaluator.evaluate(
                EffectGuard.TARGET_STILL_UNBONDED,
                ticket,
                reading(BondEvidence.NONE_CONFIRMED),
                UnpairTargetContext(activeAddress = null, rememberedAddress = null, wishVersion = 1L),
                expected,
            ),
        )

        val restore = EffectTicket(op, PendingEffect.RESTORE_DEBT, addr, 1L)
        val restoreExpected = BondReadRequest(addr, op, 1L, t0)
        assertEquals(
            GuardOutcome.SATISFIED,
            UnpairGuardEvaluator.evaluate(EffectGuard.TARGET_STILL_CURRENT, restore, reading(BondEvidence.BONDED_CONFIRMED), paused, restoreExpected),
        )
        assertEquals(
            GuardOutcome.CONTRADICTED,
            UnpairGuardEvaluator.evaluate(EffectGuard.TARGET_STILL_CURRENT, restore, reading(BondEvidence.NONE_CONFIRMED), paused, restoreExpected),
        )
    }

    @Test
    fun `a paused app is not treated as having switched to another device`() {
        // 复审 v5 §二·同批补齐：暂停时活动目标为空，但 App 仍记着这台设备。
        val ticket = EffectTicket(op, PendingEffect.FORGET_DEVICE, addr, 1L)
        val reading = BondReading(BondEvidence.NONE_CONFIRMED, addr, op, 1L, t0)
        // 仅暂停：代次不变（仍是 1），只是 active 为空、autoConnectPaused=true。
        // 旧清理仍能执行——A 已是历史，清干净才对。
        val paused = UnpairTargetContext(activeAddress = null, rememberedAddress = addr, wishVersion = 1L, autoConnectPaused = true)
        val expected = BondReadRequest(addr, op, 1L, t0)
        assertEquals(
            GuardOutcome.SATISFIED,
            UnpairGuardEvaluator.evaluate(EffectGuard.TARGET_STILL_UNBONDED, ticket, reading, paused, expected),
        )
    }

    @Test
    fun `a new same device wish supersedes the stale cleanup of that device`() {
        // 复审 v7 整批 P1-A：用户重新选择同一台 A、意愿代次前进 → 旧的清记忆动作作废，
        // 不得把新意愿依赖的设备记忆也抹掉。与"仅暂停仍可清旧记忆"是两回事。
        val ticket = EffectTicket(op, PendingEffect.FORGET_DEVICE, addr, 1L)
        val reading = BondReading(BondEvidence.NONE_CONFIRMED, addr, op, 1L, t0)
        val reSelected = UnpairTargetContext(activeAddress = addr, rememberedAddress = addr, wishVersion = 5L)
        val expected = BondReadRequest(addr, op, 1L, t0)
        assertEquals(
            GuardOutcome.TARGET_SUPERSEDED,
            UnpairGuardEvaluator.evaluate(EffectGuard.TARGET_STILL_UNBONDED, ticket, reading, reSelected, expected),
        )
    }

    @Test
    fun `a reading from a previous instance cannot satisfy the guard after a rebuild`() {
        // 复审 v7 整批 P1-B：旧实例（instanceId 不同）迟到读数，即使地址/操作/意愿/序号相同，
        // 也绝不许放行新实例的动作。
        val ticket = EffectTicket(op, PendingEffect.FORGET_DEVICE, addr, 1L)
        val oldInstance = "session-previous"
        val newInstance = "session-current"
        val stale = BondReading(
            evidence = BondEvidence.NONE_CONFIRMED,
            address = addr,
            operationId = op,
            wishVersion = 1L,
            sampledAtMillis = t0,
            requestId = 1L,
            instanceId = oldInstance,
        )
        val expected = BondReadRequest(addr, op, 1L, t0, requestId = 1L, instanceId = newInstance)
        val context = UnpairTargetContext(activeAddress = addr, rememberedAddress = addr, wishVersion = 1L)
        assertEquals(
            GuardOutcome.INCONCLUSIVE,
            UnpairGuardEvaluator.evaluate(EffectGuard.TARGET_STILL_UNBONDED, ticket, stale, context, expected),
        )
    }

    @Test
    fun `only a real reading survives the translation`() {
        val request = BondReadRequest(addr, op, 1L, t0)
        assertNull(BondReadResult.InProgress(request).toReading())
        assertEquals(
            BondEvidence.UNREADABLE,
            BondReadResult.Unreadable(request, "boom").toReading()?.evidence,
        )
        val downgraded = BondReadResult
            .Reading(request, BondEvidence.NONE_CONFIRMED, serviceAvailable = false)
            .toReading()
        assertEquals(BondEvidence.UNREADABLE, downgraded?.effectiveEvidence)
    }

    @Test
    fun `a reading only belongs to the ticket it was requested for`() {
        val ticket = EffectTicket(op, PendingEffect.FORGET_DEVICE, addr, 1L)
        val request = BondReadRequest(addr, op, 1L, t0)
        val reading = BondReadResult.Reading(request, BondEvidence.NONE_CONFIRMED).toReading()
        assertTrue(reading!!.belongsTo(ticket))
        assertFalse(reading.belongsTo(ticket.copy(operationId = op + 1)))
        assertFalse(reading.belongsTo(ticket.copy(address = other)))
        assertFalse(reading.belongsTo(ticket.copy(wishVersion = 9L)))
    }
}
