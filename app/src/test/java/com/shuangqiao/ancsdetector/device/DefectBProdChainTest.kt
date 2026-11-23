package com.shuangqiao.ancsdetector.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 复审 184851 P1-1/P1-2：生产链缺失的"重核/责任兑现"入口的隔离行为测试。
 *
 * 这里只测协调器层（recheckStale + 欠账推进），假端口强制注入。
 * 生产 MainViewModel 的实际接线属 Android 层，另在报告里列为需真机/instrumentation 覆盖的边界。
 */
class DefectBProdChainTest {
    private val addr = "AA:BB:CC:DD:EE:FF"
    private val other = "11:22:33:44:55:66"
    private val op = 7L
    private val t0 = 1_700_000_000_000L

    private fun needsUserStale(acceptance: RemovalAcceptance = RemovalAcceptance.IN_FLIGHT): UnpairState =
        UnpairState(
            phase = UnpairPhase.NEEDS_USER,
            address = addr, operationId = op, requestWishVersion = 1L,
            openedAtMillis = t0, acceptance = acceptance,
            awaitingSinceMillis = t0, nextCheckAtMillis = 0L,
        )

    private val factory = BondReadRequestFactory { ticket, nowMillis ->
        BondReadRequest(
            address = ticket.address, operationId = ticket.operationId,
            wishVersion = ticket.wishVersion, requestedAtMillis = nowMillis,
            requestId = 1L, instanceId = "recheck-instance",
        )
    }

    @Test
    fun `P1-1 NEEDS_USER with actually-unpaired device is rechecked and concluded`() {
        // 旧事务停在 NEEDS_USER（nextCheck=0），但设备实际已解绑：真实重核必须能收口。
        val h = IsolatedUnpairHarness()
        assertTrue(h.store().write(needsUserStale()))
        h.fakePort.bond = { req ->
            BondReadResult.Reading(req, BondEvidence.NONE_CONFIRMED, serviceAvailable = true)
        }
        val coord = h.coordinator()
        val step = coord.recheckStale(t0 + 10_000L, 1L, null, factory) { req -> h.fakePort.readBond(req) }

        assertFalse("recheck must not be refused", step.refused)
        assertEquals("must settle to REMOVED after a real NONE reading", UnpairPhase.REMOVED, step.phase)
        assertEquals("must retain FORGET_DEVICE obligation", PendingEffect.FORGET_DEVICE, step.deferred.effect)
        assertTrue("must surface CHECK_EFFECT_GUARD to actually carry out the obligation",
            step.executableActions.contains(UnpairAction.CHECK_EFFECT_GUARD))
    }

    @Test
    fun `P1-1 NEEDS_USER still bonded stays unresolved, never auto-concluded by time`() {
        val h = IsolatedUnpairHarness()
        assertTrue(h.store().write(needsUserStale()))
        h.fakePort.bond = { req ->
            BondReadResult.Reading(req, BondEvidence.BONDED_CONFIRMED, serviceAvailable = true)
        }
        val step = h.coordinator().recheckStale(t0 + 10_000L, 1L, null, factory) { req -> h.fakePort.readBond(req) }

        // IN_FLIGHT + 仍配对 → 保持未终结，不谎称成功、不因时间结案。
        assertTrue("still-bonded IN_FLIGHT must remain active", step.state.isActive)
        assertFalse("must not be REMOVED", step.phase == UnpairPhase.REMOVED)
        assertFalse("must not be BONDED terminal either", step.phase == UnpairPhase.BONDED)
        assertEquals(0, h.fakePort.removals())
    }

    @Test
    fun `P1-1 unreadable recheck keeps the transaction intact`() {
        val h = IsolatedUnpairHarness()
        assertTrue(h.store().write(needsUserStale()))
        h.fakePort.bond = { req -> BondReadResult.Unreadable(req, "off") }
        val rawBefore = h.backend.raw("unpair_transaction_state")
        val step = h.coordinator().recheckStale(t0 + 10_000L, 1L, null, factory) { req -> h.fakePort.readBond(req) }

        assertTrue("unreadable recheck must not change the state to a conclusion", step.state.isActive)
        assertEquals(rawBefore, h.backend.raw("unpair_transaction_state"))
        assertEquals(0, h.fakePort.removals())
    }

    @Test
    fun `P1-2 recheck produces a durable ticket that effects can consume`() {
        val h = IsolatedUnpairHarness()
        assertTrue(h.store().write(needsUserStale()))
        h.fakePort.bond = { req ->
            BondReadResult.Reading(req, BondEvidence.NONE_CONFIRMED, serviceAvailable = true)
        }
        h.fakePort.forget = { _, _, _ -> ForgetOutcome.FORGOTTEN }
        val coord = h.coordinator()
        val step = coord.recheckStale(t0 + 10_000L, 1L, null, factory) { req -> h.fakePort.readBond(req) }

        assertTrue("step must be durable before effect may run", step.isDurable)
        assertEquals(PendingEffect.FORGET_DEVICE, step.deferred.effect)
        // 兑现欠账：守卫核对 + 端口执行，执行时最新上下文确认目标未被新意愿取代。
        val context = UnpairTargetContext(
            activeAddress = addr, rememberedAddress = addr, wishVersion = 1L, autoConnectPaused = false,
        )
        val exec = UnpairPendingEffects.execute(
            step, h.fakePort, context, h.store(), t0 + 11_000L, factory,
        )
        assertEquals(UnpairEffectStatus.DONE, exec.status)
        assertEquals(1, h.fakePort.forgets())
    }

    @Test
    fun `P1-2 new wish version skips the pending forget instead of clearing new device`() {
        val h = IsolatedUnpairHarness()
        assertTrue(h.store().write(needsUserStale()))
        h.fakePort.bond = { req ->
            BondReadResult.Reading(req, BondEvidence.NONE_CONFIRMED, serviceAvailable = true)
        }
        val coord = h.coordinator()
        val step = coord.recheckStale(t0 + 10_000L, 1L, null, factory) { req -> h.fakePort.readBond(req) }

        // 用户已切到新设备、意愿代次前进：执行侧守卫必须跳过旧 FORGET_DEVICE，不误清新目标。
        val context = UnpairTargetContext(
            activeAddress = other, rememberedAddress = other, wishVersion = 2L, autoConnectPaused = false,
        )
        val exec = UnpairPendingEffects.execute(
            step, h.fakePort, context, h.store(), t0 + 11_000L, factory,
        )
        assertFalse("old forget must not be reported DONE under a newer wish", exec.status == UnpairEffectStatus.DONE)
        assertEquals(0, h.fakePort.forgets())
    }
}
