package com.shuangqiao.ancsdetector.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 缺陷 B 四项 P1 的隔离验收测试（任务 2026-11-18-181443）。
 *
 * 依据 Codex 2026-11-17-171134 终审，钉死四条安全边界：
 * - P1-1：旧请求 IN_FLIGHT 时，期限到 + 仍 BONDED 不能作为"事务已结束"的凭证；
 * - P1-2：NONE 收口必须保留 FORGET_DEVICE / RESTORE_DEBT 责任，不能抹记忆/欠账；
 * - P1-3：每次收口读数必须核对本次请求身份与采样时序，拒绝旧实例/旧回执；
 * - P1-4：写失败即便改变了内存，也不能在本次/后续/重建后误当可靠终态。
 *
 * 全部为 JVM 纯逻辑测试，经 [IsolatedUnpairHarness] 强制注入假端口，真实 removeBond 零调用。
 */
class DefectBFourP1Test {
    private val addr = "AA:BB:CC:DD:EE:FF"
    private val other = "11:22:33:44:55:66"
    private val op = 7L
    private val t0 = 1_700_000_000_000L

    private fun stuckState(
        address: String = addr,
        acceptance: RemovalAcceptance = RemovalAcceptance.IN_FLIGHT,
        debt: Boolean = false,
    ): UnpairState = UnpairState(
        phase = UnpairPhase.AWAITING_STRONG,
        address = address,
        operationId = op,
        requestWishVersion = 1L,
        openedAtMillis = t0,
        acceptance = acceptance,
        debt = debt,
        debtWishVersion = 1L,
        awaitingSinceMillis = t0,
        nextCheckAtMillis = t0 + 1_000L,
        deferred = DeferredEffect(),
    )

    private fun readingFor(
        request: BondReadRequest,
        evidence: BondEvidence,
        sampledAt: Long = request.requestedAtMillis,
    ): BondReadResult.Reading = BondReadResult.Reading(
        request = request,
        evidence = evidence,
        sampledAtMillis = sampledAt,
        serviceAvailable = true,
    )

    // ---------------------------------------------------------------- P1-1

    @Test
    fun `P1-1 IN_FLIGHT plus still bonded after deadline must NOT be treated as concluded`() {
        // 旧系统解绑请求可能仍在跑，即使期限到、当前仍配对，也不能结案放行新事务。
        val tr = UnpairStateModel.onStaleTransactionSuperseded(
            stuckState(acceptance = RemovalAcceptance.IN_FLIGHT),
            BondReading(
                evidence = BondEvidence.BONDED_CONFIRMED,
                address = addr, operationId = op, wishVersion = 1L,
                sampledAtMillis = t0 + 5_000L, serviceAvailable = true,
                requestId = 1L, instanceId = "inst-a",
            ),
            t0 + 10_000L,
        )
        // 责任不丢：事务仍然 active（拦自动连接、不许新事务覆盖），且保留 IN_FLIGHT 事实。
        assertFalse("must not conclude an IN_FLIGHT old request", tr.refused.not() && !tr.state.isActive)
        assertTrue("old acceptance fact must be preserved", tr.state.acceptance == RemovalAcceptance.IN_FLIGHT)
        assertTrue("must still block / stay active until user resolves", tr.state.isActive)
        assertTrue("must surface ASK_USER rather than silently concluding",
            tr.actions.contains(UnpairAction.ASK_USER))
    }

    @Test
    fun `P1-1 a conclusive REJECTED old request may conclude when still bonded`() {
        // 反例守卫：只有"本事务从未被接受"时，仍配对才能作为结案结论。
        val tr = UnpairStateModel.onStaleTransactionSuperseded(
            stuckState(acceptance = RemovalAcceptance.REJECTED),
            BondReading(
                evidence = BondEvidence.BONDED_CONFIRMED,
                address = addr, operationId = op, wishVersion = 1L,
                sampledAtMillis = t0 + 5_000L, serviceAvailable = true,
                requestId = 1L, instanceId = "inst-a",
            ),
            t0 + 10_000L,
        )
        assertFalse(tr.refused)
        assertFalse("concluded transaction is no longer active", tr.state.isActive)
    }

    // ---------------------------------------------------------------- P1-2

    @Test
    fun `P1-2 NONE confirmed reconciliation keeps FORGET_DEVICE obligation`() {
        val tr = UnpairStateModel.onStaleTransactionSuperseded(
            stuckState(),
            BondReading(
                evidence = BondEvidence.NONE_CONFIRMED,
                address = addr, operationId = op, wishVersion = 1L,
                sampledAtMillis = t0 + 5_000L, serviceAvailable = true,
                requestId = 1L, instanceId = "inst-a",
            ),
            t0 + 10_000L,
        )
        assertFalse(tr.refused)
        assertEquals(PendingEffect.FORGET_DEVICE, tr.state.deferred.effect)
        assertEquals(addr, tr.state.deferred.address)
        assertTrue("pending effect must keep the guard for target/ wish recheck",
            tr.state.deferred.guard == EffectGuard.TARGET_STILL_UNBONDED)
        assertTrue("must ask guard check before actually forgetting",
            tr.actions.contains(UnpairAction.CHECK_EFFECT_GUARD))
    }

    @Test
    fun `P1-2 concluding a bonded transaction with owed debt must keep RESTORE_DEBT`() {
        val tr = UnpairStateModel.onStaleTransactionSuperseded(
            stuckState(acceptance = RemovalAcceptance.REJECTED, debt = true),
            BondReading(
                evidence = BondEvidence.BONDED_CONFIRMED,
                address = addr, operationId = op, wishVersion = 1L,
                sampledAtMillis = t0 + 5_000L, serviceAvailable = true,
                requestId = 1L, instanceId = "inst-a",
            ),
            t0 + 10_000L,
        )
        assertFalse(tr.refused)
        assertEquals("owed reconnect must not be erased", PendingEffect.RESTORE_DEBT, tr.state.deferred.effect)
        assertTrue(tr.actions.contains(UnpairAction.CHECK_EFFECT_GUARD))
    }

    // ---------------------------------------------------------------- P1-3

    @Test
    fun `P1-3 reading from a different instance is rejected for stale reconciliation`() {
        // 旧实例迟到读数（instanceId 不同）不能当作本次收口的强证据。
        val tr = UnpairStateModel.onStaleTransactionSuperseded(
            stuckState(acceptance = RemovalAcceptance.REJECTED),
            BondReading(
                evidence = BondEvidence.NONE_CONFIRMED,
                address = addr, operationId = op, wishVersion = 1L,
                sampledAtMillis = t0 + 5_000L, serviceAvailable = true,
                requestId = 1L, instanceId = "OLD_INSTANCE",
            ),
            t0 + 10_000L,
            expectedInstanceId = "NEW_INSTANCE",
            expectedRequestId = 1L,
        )
        assertTrue("old-instance reading must be refused", tr.refused)
    }

    @Test
    fun `P1-3 reading sampled before the transaction opened is rejected`() {
        val tr = UnpairStateModel.onStaleTransactionSuperseded(
            stuckState(acceptance = RemovalAcceptance.REJECTED),
            BondReading(
                evidence = BondEvidence.NONE_CONFIRMED,
                address = addr, operationId = op, wishVersion = 1L,
                sampledAtMillis = t0 - 1L, // 早于开窗，陈旧采样
                serviceAvailable = true,
                requestId = 1L, instanceId = "inst-a",
            ),
            t0 + 10_000L,
            expectedInstanceId = "inst-a",
            expectedRequestId = 1L,
        )
        assertTrue("stale sampledAt must be refused", tr.refused)
    }

    @Test
    fun `P1-3 coordinator allocates a fresh requestId per reconcile and a real instanceId`() {
        val h = IsolatedUnpairHarness()
        val coord = h.coordinator()
        val seenRequests = mutableListOf<BondReadRequest>()
        h.fakePort.bond = { req ->
            seenRequests += req
            readingFor(req, BondEvidence.BONDED_CONFIRMED) // 不结案，便于反复触发收口
        }
        // 用 IN_FLIGHT：每轮都升级为 NEEDS_USER（仍 active），下一次 begin 会再次尝试收口。
        assertTrue(h.store().write(stuckState(acceptance = RemovalAcceptance.IN_FLIGHT)))

        coord.begin(other, op + 1, 2L, t0 + 10_000L)
        // 重置期限让它可再次收口
        h.store().write(h.store().read().stateOrNull!!.copy(nextCheckAtMillis = t0 + 20_000L))
        coord.begin(other, op + 2, 2L, t0 + 30_000L)

        assertTrue("reads must have happened for reconciliation", seenRequests.size >= 2)
        val first = seenRequests[0]
        val second = seenRequests[1]
        assertTrue("requestId must increase per reconcile call, not stay hardcoded",
            second.requestId > first.requestId)
        assertTrue("instanceId must be a real runtime identity", first.instanceId.isNotBlank())
        assertNotEquals("instanceId must not be the literal stale-reconcile", "stale-reconcile", first.instanceId)
        assertEquals("instanceId is stable within one coordinator instance",
            first.instanceId, second.instanceId)
    }

    // ---------------------------------------------------------------- P1-4

    @Test
    fun `P1-4 write failure that mutates memory must not leak a concluded state into next begin`() {
        val h = IsolatedUnpairHarness()
        assertTrue(h.store().write(stuckState(acceptance = RemovalAcceptance.REJECTED)))
        h.fakePort.bond = { req -> readingFor(req, BondEvidence.NONE_CONFIRMED) }
        h.fakePort.removal = { _, _ -> RemovalRequestOutcome.ACCEPTED }

        // 让收口的落盘"写失败但改内存"：首次 begin 不得成功开新事务。
        h.backend.failButMutateInMemory = true
        val first = h.rebuiltCoordinator().begin(other, op + 1, 2L, t0 + 10_000L)
        assertFalse("reconcile write failure must not let new transaction proceed",
            first is UnpairRunOutcome.PROCEEDED)

        // 后续：即使内存里残留了 REMOVED/BONDED 的终态，新 begin 也不能把它当可靠结论放行。
        h.backend.failButMutateInMemory = false
        val after = h.rebuiltCoordinator().begin(other, op + 2, 2L, t0 + 20_000L)
        assertFalse("leaked terminal state must not be trusted by a later begin",
            after is UnpairRunOutcome.PROCEEDED)
    }

    @Test
    fun `P1-4 rollback failure leaves no durable terminal state even after rebuild`() {
        // 最坏情况：第二次 durable=true 写失败且已改内存，回滚也失败。
        val h = IsolatedUnpairHarness()
        assertTrue(h.store().write(stuckState(acceptance = RemovalAcceptance.REJECTED)))
        h.fakePort.bond = { req -> readingFor(req, BondEvidence.NONE_CONFIRMED) }
        h.fakePort.removal = { _, _ -> RemovalRequestOutcome.ACCEPTED }

        h.backend.failDurableWriteThenFailRollback = true
        val first = h.rebuiltCoordinator().begin(other, op + 1, 2L, t0 + 10_000L)
        assertFalse(first is UnpairRunOutcome.PROCEEDED)

        // 重建一个新实例：读回的状态绝不能是"已可靠落盘的终态"。
        h.backend.failDurableWriteThenFailRollback = false
        val rebuilt = h.rebuiltCoordinator().begin(other, op + 2, 2L, t0 + 20_000L)
        assertFalse("a rebuilt instance must not trust a leaked durable terminal state",
            rebuilt is UnpairRunOutcome.PROCEEDED)
        val persisted = h.store().read().stateOrNull!!
        assertFalse("leaked state must not be durableOnDisk=true after a failed reconcile",
            persisted.durableOnDisk && !persisted.isActive && !persisted.hasPendingEffect)
    }

    // ------------------------------------------------- 复审第二轮 P1-4 / P1-5

    @Test
    fun `P1-4 a sample after open but before this reconcile request is rejected even with matching ids`() {
        val requestedAt = t0 + 10_000L
        val tr = UnpairStateModel.onStaleTransactionSuperseded(
            stuckState(acceptance = RemovalAcceptance.REJECTED),
            BondReading(
                evidence = BondEvidence.NONE_CONFIRMED,
                address = addr, operationId = op, wishVersion = 1L,
                sampledAtMillis = requestedAt - 1L, // 开窗后、但本次请求发起前
                serviceAvailable = true,
                requestId = 5L, instanceId = "inst-a",
            ),
            nowMillis = requestedAt + 1_000L,
            expectedInstanceId = "inst-a", expectedRequestId = 5L,
            expectedRequestedAtMillis = requestedAt,
        )
        assertTrue("a pre-request sample must be rejected", tr.refused)
    }

    @Test
    fun `P1-4 a sample at or after this reconcile request is accepted`() {
        val requestedAt = t0 + 10_000L
        val tr = UnpairStateModel.onStaleTransactionSuperseded(
            stuckState(acceptance = RemovalAcceptance.REJECTED),
            BondReading(
                evidence = BondEvidence.NONE_CONFIRMED,
                address = addr, operationId = op, wishVersion = 1L,
                sampledAtMillis = requestedAt, // 恰好等于本次请求时刻
                serviceAvailable = true,
                requestId = 5L, instanceId = "inst-a",
            ),
            nowMillis = requestedAt + 1_000L,
            expectedInstanceId = "inst-a", expectedRequestId = 5L,
            expectedRequestedAtMillis = requestedAt,
        )
        assertFalse("a fresh sample must be accepted", tr.refused)
    }

    @Test
    fun `P1-5 forget device uses the open wish version not the debt version`() {
        val tr = UnpairStateModel.onStaleTransactionSuperseded(
            stuckState(acceptance = RemovalAcceptance.REJECTED).copy(
                debt = true, debtWishVersion = 999L, requestWishVersion = 1L,
            ),
            BondReading(
                evidence = BondEvidence.NONE_CONFIRMED,
                address = addr, operationId = op, wishVersion = 1L,
                sampledAtMillis = t0 + 5_000L, serviceAvailable = true,
                requestId = 1L, instanceId = "inst-a",
            ),
            t0 + 10_000L,
            expectedInstanceId = "inst-a", expectedRequestId = 1L,
        )
        assertFalse(tr.refused)
        assertEquals(PendingEffect.FORGET_DEVICE, tr.state.deferred.effect)
        assertEquals("FORGET_DEVICE must use the open wish version",
            1L, tr.state.deferred.wishVersion)
    }

    @Test
    fun `P1-5 restore debt keeps a legitimate zero debt wish version`() {
        // 0 是合法代次：不能被当哨兵替换成 requestWishVersion，否则绕过 newerWish 守卫。
        val tr = UnpairStateModel.onStaleTransactionSuperseded(
            stuckState(acceptance = RemovalAcceptance.REJECTED).copy(
                debt = true, debtWishVersion = 0L, requestWishVersion = 5L,
            ),
            BondReading(
                evidence = BondEvidence.BONDED_CONFIRMED,
                address = addr, operationId = op, wishVersion = 5L,
                sampledAtMillis = t0 + 5_000L, serviceAvailable = true,
                requestId = 1L, instanceId = "inst-a",
            ),
            t0 + 10_000L,
            expectedInstanceId = "inst-a", expectedRequestId = 1L,
        )
        assertFalse(tr.refused)
        assertEquals(PendingEffect.RESTORE_DEBT, tr.state.deferred.effect)
        assertEquals("legitimate zero debt wish version must be preserved",
            0L, tr.state.deferred.wishVersion)
    }
}
