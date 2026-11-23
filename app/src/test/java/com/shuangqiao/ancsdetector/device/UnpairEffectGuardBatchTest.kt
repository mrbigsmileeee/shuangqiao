package com.shuangqiao.ancsdetector.device

import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Codex《统一复审结论》要求合并修的两处（本批一次验收）。
 *
 * **第 1 处：新执行入口跳过真正的副作用守卫。**
 * 上一版 `UnpairPendingEffects.execute()` 看到 `CHECK_EFFECT_GUARD` 直接调端口，把
 * 「需要检查」当成「已经检查通过」。本类逐条证明现在是真核对：
 * 目标被取代、用户暂停、读数不确定、证据相反、端口跳过/失败/抛异常 —— 全部不算成功。
 *
 * **第 2 处：共享锁按包装对象而不是按底层存储加锁。**
 * `AndroidStringPreferences` 是薄包装，同一个 `SharedPreferences` 能造出多个包装；
 * 上一版各拿一把锁等于没有互斥。现在按 [StringPreferences.storageIdentity] 共享。
 *
 * 证据边界（不得夸大）：全部 JVM 隔离测试。锁只在**进程内**有效，本类不验证也不声称
 * 跨进程保护；未引入 Robolectric、未改构建、未创建 AVD、未装 APK、未碰手机、
 * 未调用真实 `removeBond`。
 */
class UnpairEffectGuardBatchTest {
    private val addr = "AA:BB:CC:DD:EE:FF"
    private val other = "11:22:33:44:55:66"
    private val op = 7L
    private val t0 = 1_700_000_000_000L

    // ================================================================ 夹具

    private fun accepted(h: IsolatedUnpairHarness) {
        h.fakePort.removal = { _, _ -> RemovalRequestOutcome.ACCEPTED }
        assertTrue(h.coordinator().begin(addr, op, 1L, t0) is UnpairRunOutcome.PROCEEDED)
    }

    private fun removedReading() = BondReading(
        evidence = BondEvidence.NONE_CONFIRMED,
        address = addr,
        operationId = op,
        wishVersion = 1L,
        sampledAtMillis = t0 + 2_000L,
    )

    private fun context(
        active: String? = addr,
        remembered: String? = addr,
        wishVersion: Long = 1L,
        paused: Boolean = false,
    ) = UnpairTargetContext(active, remembered, wishVersion, paused)

    /** 端口对任何读数请求都回一个"就是这一次"的读数。 */
    private fun scriptBond(h: IsolatedUnpairHarness, evidence: BondEvidence) {
        h.fakePort.bond = { request ->
            BondReadResult.Reading(request, evidence, sampledAtMillis = request.requestedAtMillis)
        }
    }

    /** 走真实链路：开窗 → 重建 → 喂"已解绑"读数，拿到一个待清理副作用。 */
    private fun cleanupStep(h: IsolatedUnpairHarness): UnpairStepResult {
        accepted(h)
        val coordinator = h.rebuiltCoordinator()
        coordinator.restore(t0 + 1_000L, 1L, addr)
        return coordinator.feed(removedReading(), t0 + 2_000L, 1L, addr)
    }

    /** 走真实链路：欠账已认领 → 重建 → 拿到一个待补连副作用。 */
    private fun reconnectStep(h: IsolatedUnpairHarness): UnpairStepResult {
        val owed = UnpairState(
            phase = UnpairPhase.BONDED,
            address = addr,
            operationId = op,
            requestWishVersion = 1L,
            openedAtMillis = t0,
            acceptance = RemovalAcceptance.IN_FLIGHT,
            debt = true,
            debtWishVersion = 1L,
            debtClaimPending = true,
            debtClaimWishVersion = 1L,
        )
        assertTrue(h.store().write(owed))
        return h.rebuiltCoordinator().restore(t0 + 1_000L, 1L, addr)
    }

    // ================================================================ 第 1 处：守卫真的被核对

    @Test
    fun `the cleanup no longer runs without a trustworthy reading`() {
        val h = IsolatedUnpairHarness()
        val step = cleanupStep(h)
        // 端口默认回 Unreadable —— 上一版正是在这种"没有读数"的情况下照样调了端口。
        h.fakePort.bond = { request -> BondReadResult.Unreadable(request, "bluetooth off") }

        val executed = UnpairPendingEffects.execute(step, h.fakePort, context(), h.store(), t0 + 3_000L, BondReadRequestFactory.UNIDENTIFIED)

        assertEquals(UnpairEffectStatus.GUARD_BLOCKED, executed.status)
        assertEquals(GuardOutcome.INCONCLUSIVE, executed.guardOutcome)
        assertFalse(executed.succeeded)
        assertFalse(executed.portCalled)
        assertEquals(0, h.fakePort.forgets())
        assertEquals(0, h.fakePort.restores())
        // 守卫核对必须真的读过一次，而不是"看动作列表里有什么"。
        assertEquals(1, h.fakePort.calls.count { it.startsWith("read:") })
    }

    @Test
    fun `the cleanup is blocked once the device is bonded again`() {
        val h = IsolatedUnpairHarness()
        val step = cleanupStep(h)
        scriptBond(h, BondEvidence.BONDED_CONFIRMED)

        val executed = UnpairPendingEffects.execute(step, h.fakePort, context(), h.store(), t0 + 3_000L, BondReadRequestFactory.UNIDENTIFIED)

        assertEquals(UnpairEffectStatus.GUARD_BLOCKED, executed.status)
        assertEquals(GuardOutcome.CONTRADICTED, executed.guardOutcome)
        assertEquals(0, h.fakePort.forgets())
    }

    @Test
    fun `the cleanup is blocked after the user switched to another device`() {
        val h = IsolatedUnpairHarness()
        val step = cleanupStep(h)
        scriptBond(h, BondEvidence.NONE_CONFIRMED)

        val executed = UnpairPendingEffects.execute(
            step, h.fakePort,
            context(active = other, wishVersion = 2L),
            h.store(), t0 + 3_000L,
            BondReadRequestFactory.UNIDENTIFIED,
        )

        assertEquals(UnpairEffectStatus.GUARD_BLOCKED, executed.status)
        assertEquals(GuardOutcome.TARGET_SUPERSEDED, executed.guardOutcome)
        assertEquals(0, h.fakePort.forgets())
    }

    /**
     * Codex 本轮第 2 处裁定：守卫必须使用**执行时**的最新意愿——
     * 包括检查期间用户推进了连接意愿代次，端口最终也不能执行过时动作。
     *
     * 这里待执行副作用是在第 1 代意愿下生成的，但 `execute` 调用时用户已推进到第 2 代
     * （同一台设备，未切设备）。守卫必须把这次清理作废，绝不许执行一个基于过期意愿的动作。
     */
    @Test
    fun `the guard honours the latest wish even when the deferred effect was set under an older wish`() {
        val h = IsolatedUnpairHarness()
        val step = cleanupStep(h)
        scriptBond(h, BondEvidence.NONE_CONFIRMED)
        // 检查期间用户把连接意愿推进到了第 2 代（同一台设备，未切设备）。
        val executed = UnpairPendingEffects.execute(
            step, h.fakePort, context(active = addr, wishVersion = 2L), h.store(), t0 + 3_000L,
            BondReadRequestFactory.UNIDENTIFIED,
        )
        assertEquals(UnpairEffectStatus.GUARD_BLOCKED, executed.status)
        assertEquals(GuardOutcome.TARGET_SUPERSEDED, executed.guardOutcome)
        assertEquals(0, h.fakePort.forgets())
    }

    @Test
    fun `a stale reading is not accepted as the one this request asked for`() {
        val h = IsolatedUnpairHarness()
        val step = cleanupStep(h)
        // 端口把读数贴上"另一次读取"的身份：序号对不上，不能拿来放行。
        h.fakePort.bond = { request ->
            BondReadResult.Reading(
                request.copy(requestId = request.requestId + 1),
                BondEvidence.NONE_CONFIRMED,
            )
        }
        var issued = 0L

        val executed = UnpairPendingEffects.execute(
            step, h.fakePort, context(), h.store(), t0 + 3_000L,
            requestFactory = BondReadRequestFactory { ticket, now ->
                issued += 1
                BondReadRequest(ticket.address, ticket.operationId, ticket.wishVersion, now, requestId = issued)
            },
        )

        assertEquals(UnpairEffectStatus.GUARD_BLOCKED, executed.status)
        assertEquals(GuardOutcome.INCONCLUSIVE, executed.guardOutcome)
        assertEquals(0, h.fakePort.forgets())
    }

    /**
     * 用户补充·接线前闭环（b·切设备）：[UnpairPendingEffects.execute] 用的是调用方传入的 [UnpairTargetContext]，
     * 这不自动等于执行时最新状态。交错窗口：取得 context 后、执行前用户切到另一台设备。
     *
     * 调用方若在「执行阶段」重新取得最新 context（active=另一台、wishVersion 前进）→ 守卫拦下
     * （TARGET_SUPERSEDED）。若调用方复用切设备前的旧 context（stale）→ 守卫按旧状态放行（DONE）。
     * 本测试同时覆盖两种走向，证明"执行阶段重取 context"是接线铁律：evaluate 只信任调用方给的 context。
     *
     * 证据边界：JVM 隔离测试，验证的是"传入正确最新 context 时守卫行为正确"；不替代生产接线对
     * 「执行阶段重新取得 context」的实现与隔离验证。
     */
    @Test
    fun `execute honours the context re-fetched at execution time, blocking a mid-flight device switch`() {
        val h = IsolatedUnpairHarness()
        val step = cleanupStep(h)
        scriptBond(h, BondEvidence.NONE_CONFIRMED)
        h.fakePort.forget = { _, _, _ -> ForgetOutcome.FORGOTTEN }

        // 交错前取得的旧 context（切设备前）：active=本机、wishVersion=1。
        val stale = context(active = addr, wishVersion = 1L)
        // 交错后、执行阶段重新取得的最新 context：用户已切到另一台、代次前进到 2。
        val fresh = context(active = other, wishVersion = 2L)

        // 复用旧 context 会让守卫按旧状态放行——这正是接线必须避免的（本断言记录该风险走向）。
        val ranOnStale = UnpairPendingEffects.execute(step, h.fakePort, stale, h.store(), t0 + 3_000L, BondReadRequestFactory.UNIDENTIFIED)
        assertEquals(UnpairEffectStatus.DONE, ranOnStale.status)
        assertEquals(1, h.fakePort.forgets())

        // 执行阶段重新取得最新 context → 守卫拦下。
        val blockedOnFresh = UnpairPendingEffects.execute(step, h.fakePort, fresh, h.store(), t0 + 3_000L, BondReadRequestFactory.UNIDENTIFIED)
        assertEquals(UnpairEffectStatus.GUARD_BLOCKED, blockedOnFresh.status)
        assertEquals(GuardOutcome.TARGET_SUPERSEDED, blockedOnFresh.guardOutcome)
        assertEquals(1, h.fakePort.forgets()) // 第二次未再调用端口
    }

    /**
     * 用户补充·接线前闭环（b·暂停）：交错窗口内用户暂停自动连接。调用方在执行阶段重新取得最新
     * context（paused=true）→ 守卫拦下（PAUSED_BY_USER，留待办不补连）。复用暂停前的旧 context
     * （paused=false）→ 守卫按旧状态放行补连（DONE）。同样要求「执行阶段重取 context」。
     */
    @Test
    fun `execute honours the context re-fetched at execution time, blocking a mid-flight pause`() {
        val h = IsolatedUnpairHarness()
        val step = reconnectStep(h)
        scriptBond(h, BondEvidence.BONDED_CONFIRMED)
        h.fakePort.restore = { _, _, _ -> RestoreOutcome.TAKEN_OVER }

        val stale = context(active = addr, paused = false)
        val fresh = context(active = addr, paused = true)

        // 复用旧 context（未暂停）会按旧状态放行补连——接线必须避免。
        val ranOnStale = UnpairPendingEffects.execute(step, h.fakePort, stale, h.store(), t0 + 3_000L, BondReadRequestFactory.UNIDENTIFIED)
        assertEquals(UnpairEffectStatus.DONE, ranOnStale.status)
        assertEquals(1, h.fakePort.restores())

        // 执行阶段重新取得最新 context（已暂停）→ 守卫拦下。
        val blockedOnFresh = UnpairPendingEffects.execute(step, h.fakePort, fresh, h.store(), t0 + 3_000L, BondReadRequestFactory.UNIDENTIFIED)
        assertEquals(UnpairEffectStatus.GUARD_BLOCKED, blockedOnFresh.status)
        assertEquals(GuardOutcome.PAUSED_BY_USER, blockedOnFresh.guardOutcome)
        assertEquals(1, h.fakePort.restores())
    }

    @Test
    fun `a paused user never gets the owed reconnect`() {
        val h = IsolatedUnpairHarness()
        val step = reconnectStep(h)
        scriptBond(h, BondEvidence.BONDED_CONFIRMED)
        h.fakePort.restore = { _, _, _ -> RestoreOutcome.TAKEN_OVER }

        val executed = UnpairPendingEffects.execute(
            step, h.fakePort, context(paused = true), h.store(), t0 + 3_000L,
            BondReadRequestFactory.UNIDENTIFIED,
        )

        assertEquals(UnpairEffectStatus.GUARD_BLOCKED, executed.status)
        assertEquals(GuardOutcome.PAUSED_BY_USER, executed.guardOutcome)
        assertEquals(0, h.fakePort.restores())
    }

    @Test
    fun `the owed reconnect runs only with a bonded reading`() {
        val h = IsolatedUnpairHarness()
        val step = reconnectStep(h)
        assertEquals(PendingEffect.RESTORE_DEBT, step.deferred.effect)
        scriptBond(h, BondEvidence.BONDED_CONFIRMED)
        h.fakePort.restore = { _, _, _ -> RestoreOutcome.TAKEN_OVER }

        val executed = UnpairPendingEffects.execute(step, h.fakePort, context(), h.store(), t0 + 3_000L, BondReadRequestFactory.UNIDENTIFIED)

        assertEquals(UnpairEffectStatus.DONE, executed.status)
        assertTrue(executed.succeeded)
        assertEquals(1, h.fakePort.restores())
        assertEquals(0, h.fakePort.forgets())
    }

    @Test
    fun `the owed reconnect is dropped when the bond is already gone`() {
        val h = IsolatedUnpairHarness()
        val step = reconnectStep(h)
        scriptBond(h, BondEvidence.NONE_CONFIRMED)
        h.fakePort.restore = { _, _, _ -> RestoreOutcome.TAKEN_OVER }

        val executed = UnpairPendingEffects.execute(step, h.fakePort, context(), h.store(), t0 + 3_000L, BondReadRequestFactory.UNIDENTIFIED)

        assertEquals(UnpairEffectStatus.GUARD_BLOCKED, executed.status)
        assertEquals(GuardOutcome.CONTRADICTED, executed.guardOutcome)
        assertEquals(0, h.fakePort.restores())
    }

    // ================================================================ 第 1 处：端口失败/跳过不算成功

    @Test
    fun `a failing cleanup port is never reported as success`() {
        val h = IsolatedUnpairHarness()
        val step = cleanupStep(h)
        scriptBond(h, BondEvidence.NONE_CONFIRMED)
        h.fakePort.forget = { _, _, _ -> ForgetOutcome.FAILED }

        val executed = UnpairPendingEffects.execute(step, h.fakePort, context(), h.store(), t0 + 3_000L, BondReadRequestFactory.UNIDENTIFIED)

        assertEquals(UnpairEffectStatus.PORT_FAILED, executed.status)
        assertFalse(executed.succeeded)
        assertTrue(executed.portCalled)
        assertEquals(1, h.fakePort.forgets())
    }

    @Test
    fun `a skipped cleanup port is never reported as success`() {
        val h = IsolatedUnpairHarness()
        val step = cleanupStep(h)
        scriptBond(h, BondEvidence.NONE_CONFIRMED)
        h.fakePort.forget = { _, _, _ -> ForgetOutcome.SKIPPED_WISH_CHANGED }

        val executed = UnpairPendingEffects.execute(step, h.fakePort, context(), h.store(), t0 + 3_000L, BondReadRequestFactory.UNIDENTIFIED)

        assertEquals(UnpairEffectStatus.PORT_SKIPPED, executed.status)
        assertFalse(executed.succeeded)
        assertEquals(1, h.fakePort.forgets())
    }

    @Test
    fun `a throwing cleanup port is never reported as success`() {
        val h = IsolatedUnpairHarness()
        val step = cleanupStep(h)
        scriptBond(h, BondEvidence.NONE_CONFIRMED)
        h.fakePort.forget = { _, _, _ -> throw IllegalStateException("binder died") }

        val executed = UnpairPendingEffects.execute(step, h.fakePort, context(), h.store(), t0 + 3_000L, BondReadRequestFactory.UNIDENTIFIED)

        // 异常不得向外传播，也不得被当成"做完了"。
        assertEquals(UnpairEffectStatus.PORT_FAILED, executed.status)
        assertFalse(executed.succeeded)
        assertEquals(1, h.fakePort.forgets())
    }

    @Test
    fun `a failing reconnect port is never reported as success`() {
        val h = IsolatedUnpairHarness()
        val step = reconnectStep(h)
        scriptBond(h, BondEvidence.BONDED_CONFIRMED)
        h.fakePort.restore = { _, _, _ -> RestoreOutcome.FAILED }

        val executed = UnpairPendingEffects.execute(step, h.fakePort, context(), h.store(), t0 + 3_000L, BondReadRequestFactory.UNIDENTIFIED)

        assertEquals(UnpairEffectStatus.PORT_FAILED, executed.status)
        assertFalse(executed.succeeded)
    }

    @Test
    fun `a reconnect skipped for a newer wish is never reported as success`() {
        val h = IsolatedUnpairHarness()
        val step = reconnectStep(h)
        scriptBond(h, BondEvidence.BONDED_CONFIRMED)
        h.fakePort.restore = { _, _, _ -> RestoreOutcome.SKIPPED_NEWER_WISH }

        val executed = UnpairPendingEffects.execute(step, h.fakePort, context(), h.store(), t0 + 3_000L, BondReadRequestFactory.UNIDENTIFIED)

        assertEquals(UnpairEffectStatus.PORT_SKIPPED, executed.status)
        assertFalse(executed.succeeded)
    }

    // ================================================================ 第 1 处：迟到票据不许借新状态执行

    @Test
    fun `a pending effect from a superseded transaction does not run`() {
        val h = IsolatedUnpairHarness()
        val step = cleanupStep(h)
        scriptBond(h, BondEvidence.NONE_CONFIRMED)
        // 磁盘上的可靠事务已被换掉：旧票据不再属于它。这条取代记录必须标成已可靠落盘，
        // 否则 execute() 的 durableOnDisk 闸门会先在"从未可靠落盘"处拦下、到不了身份核对。
        assertTrue(h.store().write(UnpairState(phase = UnpairPhase.IDLE, durableOnDisk = true)))

        val executed = UnpairPendingEffects.execute(step, h.fakePort, context(), h.store(), t0 + 3_000L, BondReadRequestFactory.UNIDENTIFIED)

        assertEquals(UnpairEffectStatus.IDENTITY_MISMATCH, executed.status)
        assertFalse(executed.portCalled)
        assertEquals(0, h.fakePort.forgets())
        // 身份核对失败时连读数都不该发起。
        assertEquals(0, h.fakePort.calls.count { it.startsWith("read:") })
    }

    @Test
    fun `an unreadable stored transaction blocks every effect`() {
        val h = IsolatedUnpairHarness()
        val step = cleanupStep(h)
        scriptBond(h, BondEvidence.NONE_CONFIRMED)
        h.backend.seed("unpair_transaction_state", "   ")

        val executed = UnpairPendingEffects.execute(step, h.fakePort, context(), h.store(), t0 + 3_000L, BondReadRequestFactory.UNIDENTIFIED)

        assertEquals(UnpairEffectStatus.NOT_DURABLE, executed.status)
        assertFalse(executed.portCalled)
        assertEquals(0, h.fakePort.forgets())
    }

    // ================================================================ 第 2 处：按底层存储身份共享锁

    /** 持锁期间竞争者必须进不来；释放后必须能进。 */
    private fun assertMutuallyExclusive(holder: UnpairStateStore, contender: UnpairStateStore) {
        val attempting = CountDownLatch(1)
        val entered = CountDownLatch(1)
        val pool = Executors.newSingleThreadExecutor()
        try {
            val future = pool.submit(
                Callable {
                    attempting.countDown()
                    contender.serialized { entered.countDown(); true }
                },
            )
            holder.serialized {
                assertTrue("contender must attempt while the lock is held", attempting.await(5, TimeUnit.SECONDS))
                assertFalse(
                    "contender reached the critical section while the lock was held",
                    entered.await(300, TimeUnit.MILLISECONDS),
                )
            }
            assertTrue("contender must proceed after release", entered.await(5, TimeUnit.SECONDS))
            future.get(5, TimeUnit.SECONDS)
        } finally {
            pool.shutdownNow()
        }
    }

    private fun assertNotMutuallyExclusive(first: UnpairStateStore, second: UnpairStateStore) {
        val entered = CountDownLatch(1)
        first.serialized {
            // 不同底层存储不该互相阻塞：这里不做线程等待，直接在持锁时进第二个。
            assertTrue(second.serialized { entered.countDown(); true })
        }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
    }

    @Test
    fun `two wrappers over one underlying preferences share a single lock`() {
        val prefs = IsolatedAndroidSharedPreferences()
        val first = AndroidStringPreferences(prefs.sharedPreferences)
        val second = AndroidStringPreferences(prefs.sharedPreferences)

        // 身份不是包装对象，而是底层 SharedPreferences 本身。
        assertSame(prefs.sharedPreferences, first.storageIdentity)
        assertSame(first.storageIdentity, second.storageIdentity)

        assertMutuallyExclusive(
            PreferencesUnpairStateStore(first),
            PreferencesUnpairStateStore(second),
        )
    }

    @Test
    fun `separate underlying preferences still get separate locks`() {
        val a = PreferencesUnpairStateStore(
            AndroidStringPreferences(IsolatedAndroidSharedPreferences().sharedPreferences),
        )
        val b = PreferencesUnpairStateStore(
            AndroidStringPreferences(IsolatedAndroidSharedPreferences().sharedPreferences),
        )

        assertNotMutuallyExclusive(a, b)
    }

    @Test
    fun `the shared lock only serialises, it does not hide writes`() {
        // 两个包装指向同一份底层偏好时，一个写的记录另一个必须读得到（同一份数据 + 同一把锁）。
        val prefs = IsolatedAndroidSharedPreferences()
        val writer = PreferencesUnpairStateStore(AndroidStringPreferences(prefs.sharedPreferences))
        val reader = PreferencesUnpairStateStore(AndroidStringPreferences(prefs.sharedPreferences))
        val state = UnpairState(phase = UnpairPhase.BONDED, address = addr, operationId = op)

        assertTrue(writer.write(state))
        val read = reader.read()
        assertTrue(read is UnpairStateRead.RESTORED)
        assertEquals(op, (read as UnpairStateRead.RESTORED).state.operationId)
    }
}
