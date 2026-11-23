package com.shuangqiao.ancsdetector.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 复审 193650 P1-A：真实生产编排链的端到端隔离测试（强制假端口）。
 *
 * 模拟 MainViewModel 的驱动：drainPendings（执行时现取 context）→ begin。
 * 不是直接调模型函数——验证"旧事务挂 FORGET 待办 → 无人消费 → 新设备永久 REFUSED"
 * 这个生产死锁确实被统一的 drain 驱动打破。
 */
class DefectBProdChainEndToEndTest {
    private val addrA = "AA:BB:CC:DD:EE:FF"
    private val addrB = "11:22:33:44:55:66"
    private val opA = 7L
    private val t0 = 1_700_000_000_000L
    private val factory = BondReadRequestFactory { ticket, now ->
        BondReadRequest(ticket.address, ticket.operationId, ticket.wishVersion, now, 1L, "e2e")
    }

    /** 旧设备 A 已结案 REMOVED、挂了 FORGET_DEVICE 待办的生产状态。 */
    private fun removedWithForget(): UnpairState = UnpairState(
        phase = UnpairPhase.REMOVED, address = addrA, operationId = opA,
        requestWishVersion = 1L, openedAtMillis = t0,
        acceptance = RemovalAcceptance.REJECTED,
        deferred = DeferredEffect(
            effect = PendingEffect.FORGET_DEVICE, operationId = opA, address = addrA,
            wishVersion = 1L, guard = EffectGuard.TARGET_STILL_UNBONDED,
        ),
        durableOnDisk = true,
    )

    private fun contextFor(wish: Long, active: String?, paused: Boolean = false) =
        UnpairTargetContext(active, active ?: addrA, wish, paused)

    @Test
    fun `pending forget is drained then new device B can open exactly once`() {
        val h = IsolatedUnpairHarness()
        assertTrue(h.store().write(removedWithForget()))
        h.fakePort.bond = { req -> BondReadResult.Reading(req, BondEvidence.NONE_CONFIRMED) }
        h.fakePort.forget = { _, _, _ -> ForgetOutcome.FORGOTTEN }
        h.fakePort.removal = { _, _ -> RemovalRequestOutcome.ACCEPTED }
        val coord = h.coordinator()

        // 生产驱动：执行时现取 context（用户仍记着 A，未切设备）。
        val drained = coord.drainPendings({ contextFor(1L, null) }, factory, t0 + 10_000L)
        assertEquals("FORGET_DEVICE must actually execute via the port", UnpairEffectStatus.DONE, drained.status)
        assertEquals(1, h.fakePort.forgets())

        // 待办清空后，新设备 B 的开窗必须成功，且系统解绑恰好调用一次。
        val begin = coord.begin(addrB, opA + 1, 2L, t0 + 11_000L)
        assertTrue("new device B must be able to open after old pending is drained",
            begin is UnpairRunOutcome.PROCEEDED || begin is UnpairRunOutcome.SUBMISSION_UNKNOWN)
        assertEquals("exactly one removal call for the new device", 1, h.fakePort.removals())
    }

    @Test
    fun `guard blocked keeps the pending and never calls forget`() {
        val h = IsolatedUnpairHarness()
        assertTrue(h.store().write(removedWithForget()))
        // 端口报旧设备又配上了（证据相反）→ 守卫必须挡住，不能清记忆。
        h.fakePort.bond = { req -> BondReadResult.Reading(req, BondEvidence.BONDED_CONFIRMED) }
        val coord = h.coordinator()

        val drained = coord.drainPendings({ contextFor(1L, null) }, factory, t0 + 10_000L)
        assertFalse("guard must block when evidence contradicts", drained.executed)
        assertEquals(0, h.fakePort.forgets())
        // 待办仍在：责任保留。
        assertEquals(PendingEffect.FORGET_DEVICE, h.store().read().stateOrNull!!.deferred.effect)
    }

    @Test
    fun `new wish skips the pending forget instead of clearing new device`() {
        val h = IsolatedUnpairHarness()
        assertTrue(h.store().write(removedWithForget()))
        h.fakePort.bond = { req -> BondReadResult.Reading(req, BondEvidence.NONE_CONFIRMED) }
        val coord = h.coordinator()

        // 执行时现取：用户已切到 B、意愿代次前进 → 旧 FORGET 被安全跳过。
        val drained = coord.drainPendings({ contextFor(2L, addrB) }, factory, t0 + 10_000L)
        assertFalse("old forget must not execute under a newer wish", drained.executed)
        assertEquals(0, h.fakePort.forgets())
    }

    @Test
    fun `paused user keeps the pending restore and does not reconnect`() {
        val h = IsolatedUnpairHarness()
        val restoreState = UnpairState(
            phase = UnpairPhase.BONDED, address = addrA, operationId = opA,
            requestWishVersion = 1L, openedAtMillis = t0,
            acceptance = RemovalAcceptance.REJECTED, debt = true, debtWishVersion = 1L,
            deferred = DeferredEffect(
                effect = PendingEffect.RESTORE_DEBT, operationId = opA, address = addrA,
                wishVersion = 1L, guard = EffectGuard.TARGET_STILL_CURRENT,
            ),
            durableOnDisk = true,
        )
        assertTrue(h.store().write(restoreState))
        h.fakePort.bond = { req -> BondReadResult.Reading(req, BondEvidence.BONDED_CONFIRMED) }
        val coord = h.coordinator()

        val drained = coord.drainPendings({ contextFor(1L, addrA, paused = true) }, factory, t0 + 10_000L)
        assertFalse("paused user must not trigger reconnect", drained.executed)
        assertEquals(0, h.fakePort.restores())
        assertEquals(PendingEffect.RESTORE_DEBT, h.store().read().stateOrNull!!.deferred.effect)
    }

    @Test
    fun `recheck rejects a late receipt with wrong request identity`() {
        val h = IsolatedUnpairHarness()
        assertTrue(h.store().write(UnpairState(
            phase = UnpairPhase.AWAITING_STRONG, address = addrA, operationId = opA,
            requestWishVersion = 1L, openedAtMillis = t0,
            acceptance = RemovalAcceptance.REJECTED, nextCheckAtMillis = t0 + 1_000L,
        )))
        // 端口返回旧实例的回执：身份不匹配。
        h.fakePort.bond = { req ->
            BondReadResult.Reading(
                req.copy(instanceId = "OLD", requestId = 999L),
                BondEvidence.NONE_CONFIRMED,
            )
        }
        val coord = h.coordinator()
        val step = coord.recheckStale(t0 + 10_000L, 1L, null, factory) { req -> h.fakePort.readBond(req) }
        // 旧回执不能被用于收口：状态仍 active。
        assertTrue("late receipt must be rejected, transaction stays active", step.state.isActive)
        assertEquals(0, h.fakePort.removals())
    }

    @Test
    fun `belongsTo request checks operation and wish version not just address and requestId`() {
        val req = BondReadRequest(addrA, 7L, 3L, 1_000L, 1L, "inst")
        fun reading(op: Long, wish: Long, rid: Long, inst: String) = BondReading(
            BondEvidence.NONE_CONFIRMED, addrA, op, wish, 1_000L, true, rid, inst,
        )
        assertTrue("exact match", reading(7L, 3L, 1L, "inst").belongsTo(req))
        assertFalse("wrong operationId", reading(8L, 3L, 1L, "inst").belongsTo(req))
        assertFalse("wrong wishVersion", reading(7L, 4L, 1L, "inst").belongsTo(req))
        assertFalse("wrong requestId", reading(7L, 3L, 2L, "inst").belongsTo(req))
        assertFalse("wrong instanceId", reading(7L, 3L, 1L, "other").belongsTo(req))
    }
}
