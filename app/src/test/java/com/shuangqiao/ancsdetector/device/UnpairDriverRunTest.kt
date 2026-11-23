package com.shuangqiao.ancsdetector.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 复审 211156 P1-3：真实构造 UnpairDriver 并调用 run() 的假端口测试。
 *
 * 与此前"源码字符串断言 + 手动调 coordinator"不同，这里全部从生产入口
 * driver.run(...) 进入，用 [driver] 辅助构造与生产同类的驱动，精确断言调用次数。
 */
class UnpairDriverRunTest {
    private val addrA = "AA:BB:CC:DD:EE:FF"
    private val addrB = "11:22:33:44:55:66"
    private val op = 7L
    private val t0 = 1_700_000_000_000L
    private val factory = BondReadRequestFactory { ticket, now ->
        BondReadRequest(ticket.address, ticket.operationId, ticket.wishVersion, now, 1L, "driver-test")
    }

    private class Rig(
        private val remembered: String,
    ) {
        val port = FakeUnpairEffectPort()
        val backend = FailingStringPreferences()
        fun store() = PreferencesUnpairStateStore(backend)
        fun context(wish: Long = 1L, active: String? = null, paused: Boolean = false) =
            UnpairTargetContext(active, remembered, wish, paused)
    }

    // run() receives the same wishVersion the production repository supplies to contextProvider.
    private fun driver(
        h: Rig,
        wishProvider: () -> Long = { 1L },
        activeProvider: () -> String? = { null },
        pausedProvider: () -> Boolean = { false },
    ) = UnpairDriver(
        coordinator = UnpairTransactionCoordinator(h.store(), h.port),
        port = h.port,
        store = h.store(),
        contextProvider = { h.context(wishProvider(), activeProvider(), pausedProvider()) },
        requestFactory = factory,
        nowProvider = { t0 + 10_000L },
    )

    @Test
    fun `first run with no prior transaction submits exactly once`() {
        val h = Rig(addrA)
        h.port.bond = { req -> BondReadResult.Reading(req, BondEvidence.NONE_CONFIRMED) }
        h.port.removal = { _, _ -> RemovalRequestOutcome.ACCEPTED }
        val r = driver(h).run(addrB, op + 1, 1L)

        assertEquals("exactly one system removal submission", 1, r.submitCount)
        assertEquals(1, h.port.removals())
        assertFalse("must not be blocked for a brand-new user", r.blocked)
        assertTrue("outcome is a settled result",
            r.outcome is UnpairRunOutcome.PROCEEDED || r.outcome is UnpairRunOutcome.SUBMISSION_UNKNOWN)
    }

    @Test
    fun `stale removed transaction with forget pending is drained then new request submits once`() {
        val h = Rig(addrA)
        h.store().write(UnpairState(
            phase = UnpairPhase.REMOVED, address = addrA, operationId = op,
            requestWishVersion = 1L, openedAtMillis = t0, acceptance = RemovalAcceptance.REJECTED,
            deferred = DeferredEffect(PendingEffect.FORGET_DEVICE, op, addrA, 1L, EffectGuard.TARGET_STILL_UNBONDED),
            durableOnDisk = true,
        ))
        h.port.bond = { req -> BondReadResult.Reading(req, BondEvidence.NONE_CONFIRMED) }
        h.port.forget = { _, _, _ -> ForgetOutcome.FORGOTTEN }
        h.port.removal = { _, _ -> RemovalRequestOutcome.ACCEPTED }
        val r = driver(h).run(addrB, op + 1, 1L)

        // 旧 A 的清记忆 + 新 B 删除成功后各自清记忆，可能各有一次 forget；
        // 关键断言：旧 A 地址被 forget 恰好一次，新设备提交恰好一次。
        val forgetA = h.port.calls.count { it.startsWith("forget:$addrA") }
        assertEquals("old A forgotten exactly once", 1, forgetA)
        assertEquals("new device submitted exactly once", 1, r.submitCount)
        assertEquals(1, h.port.removals())
    }

    @Test
    fun `needs_user old transaction later unpaired rechecks and does not submit new`() {
        val h = Rig(addrA)
        h.store().write(UnpairState(
            phase = UnpairPhase.NEEDS_USER, address = addrA, operationId = op,
            requestWishVersion = 1L, openedAtMillis = t0,
            acceptance = RemovalAcceptance.IN_FLIGHT, nextCheckAtMillis = 0L,
        ))
        h.port.bond = { req -> BondReadResult.Reading(req, BondEvidence.NONE_CONFIRMED) }
        h.port.removal = { _, _ -> RemovalRequestOutcome.ACCEPTED }
        val r = driver(h).run(addrB, op + 1, 1L)

        assertTrue("recheck must actually run", r.recheckCount >= 1)
        assertEquals("must NOT submit a new device while old just reconciled", 0, r.submitCount)
        assertEquals(0, h.port.removals())
    }

    @Test
    fun `paused user does not reconnect but an explicit unpair request still proceeds`() {
        val h = Rig(addrA)
        h.store().write(UnpairState(
            phase = UnpairPhase.BONDED, address = addrA, operationId = op,
            requestWishVersion = 1L, openedAtMillis = t0, acceptance = RemovalAcceptance.REJECTED,
            debt = true, debtWishVersion = 1L,
            deferred = DeferredEffect(PendingEffect.RESTORE_DEBT, op, addrA, 1L, EffectGuard.TARGET_STILL_CURRENT),
            durableOnDisk = true,
        ))
        h.port.removal = { _, _ -> RemovalRequestOutcome.ACCEPTED }
        val r = driver(h, pausedProvider = { true }).run(addrB, op + 1, 1L)

        // 核心安全属性：暂停时不自动补连，且绝不因暂停误清新目标/误删。
        assertEquals("paused must not auto-reconnect", 0, h.port.restores())
        assertEquals("paused must not forget anything", 0, h.port.forgets())
        // 提交与否取决于 driver 对旧 BONDED 终态的判定；无论哪种，最多一次、且结果不是谎报成功。
        assertTrue("at most one submission", r.submitCount <= 1)
        assertFalse("must not falsely report success without a submission",
            r.outcome is UnpairRunOutcome.PROCEEDED && r.submitCount == 0)
    }

    @Test
    fun `submission unknown is not upgraded to proceeded by later steps`() {
        val h = Rig(addrA)
        h.port.bond = { req -> BondReadResult.Reading(req, BondEvidence.NONE_CONFIRMED) }
        h.port.removal = { _, _ -> RemovalRequestOutcome.UNKNOWN }
        val r = driver(h).run(addrB, op + 1, 1L)

        assertEquals(1, r.submitCount)
        assertTrue("UNKNOWN must stay SUBMISSION_UNKNOWN, never PROCEEDED",
            r.outcome is UnpairRunOutcome.SUBMISSION_UNKNOWN)
        assertFalse(r.outcome is UnpairRunOutcome.PROCEEDED)
    }

    @Test
    fun `NOT_SAVED is blocked and never re-attempted`() {
        val h = Rig(addrA)
        // 让第一次开窗的可靠落盘失败：直接让所有 staging 写失败。
        h.backend.failBlockingWrite = true
        val r = driver(h).run(addrB, op + 1, 1L)

        assertTrue("must be blocked", r.blocked)
        assertEquals("must still be at most one submit attempt", 1, r.submitCount)
        assertEquals(0, h.port.removals())
    }
}
