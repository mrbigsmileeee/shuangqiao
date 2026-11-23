package com.shuangqiao.ancsdetector.device

import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Codex《v9 隔离集成批·整体结论》接线前三处遗留问题，整批一次验收。
 *
 * 1. 空白记录、当前版本必填字段为空 → NEEDS_CONFIRMATION，保留原始记录，端口零调用。
 * 2. 「读旧记录 → 写新记录」的共享互斥边界 + 受控并发测试（最多一次端口调用）。
 * 3. 写失败后经生产编排入口不能调用清理／补连端口（接口已收紧）。
 *
 * 证据边界：全部 JVM 隔离测试；未引入 Robolectric、未改构建、未创建 AVD、
 * 未安装 APK、未操作手机、未调用真实 `removeBond`。
 * 并发测试证明的是**隔离 JVM 中共享同一后端的两个编排器**，不等于真机 Service
 * 并发模型已验证 —— 后者须在隔离 instrumentation 环境单独记录。
 */
class UnpairWiringPreconditionsTest {
    private val addr = "AA:BB:CC:DD:EE:FF"
    private val other = "11:22:33:44:55:66"
    private val op = 7L
    private val t0 = 1_700_000_000_000L
    private val key = "unpair_transaction_state"

    private fun accepted(h: IsolatedUnpairHarness) {
        h.fakePort.removal = { _, _ -> RemovalRequestOutcome.ACCEPTED }
        assertTrue(h.coordinator().begin(addr, op, 1L, t0) is UnpairRunOutcome.PROCEEDED)
    }

    /** 构造一份字段齐全的 u1 记录，再替换指定字段。 */
    private fun u1With(index: Int, replacement: String): String {
        val fields = mutableListOf(
            "WINDOW_OPEN", addr, "$op", "1", "$t0", "NOT_SENT", "0", "1", "0", "0",
            "0", "0", "0", "0", "0", "0", "0", "NONE", "0", "", "0", "TARGET_STILL_CURRENT",
        )
        fields[index] = replacement
        return "u1|" + fields.joinToString("|")
    }

    // ================================================================ 第 1 处：空白/空必填字段

    @Test
    fun `only a truly absent key returns ABSENT`() {
        val h = IsolatedUnpairHarness()
        assertTrue(h.store().read() is UnpairStateRead.ABSENT)

        h.backend.seed(key, null)
        assertTrue(h.store().read() is UnpairStateRead.ABSENT)
    }

    @Test
    fun `blank stored records need confirmation and are never treated as absent`() {
        for (raw in listOf("", " ", "   ", "\t", "\n  \t ")) {
            val h = IsolatedUnpairHarness()
            h.backend.seed(key, raw)

            val read = h.store().read()

            assertTrue("blank ${raw.length} chars must need confirmation", read is UnpairStateRead.NEEDS_CONFIRMATION)
            assertTrue(
                (read as UnpairStateRead.NEEDS_CONFIRMATION).diagnostic.contains("blank transaction record"),
            )
            assertEquals(raw, h.backend.raw(key)) // 原始记录保留
            // 编排层也必须停下，且不碰端口、不覆盖磁盘。
            assertTrue(h.coordinator().begin(addr, op, 1L, t0) is UnpairRunOutcome.UNREADABLE_STATE)
            assertEquals(0, h.fakePort.removals())
            assertEquals(raw, h.backend.raw(key))
        }
    }

    @Test
    fun `an empty mandatory field in the current version needs confirmation`() {
        // 索引 2/4/5/17/21 分别覆盖数值、枚举、flag、deferred 等必填类型。
        for (index in listOf(0, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 20, 21)) {
            val raw = u1With(index, "")
            val h = IsolatedUnpairHarness()
            h.backend.seed(key, raw)

            val read = h.store().read()

            assertTrue("$index must need confirmation", read is UnpairStateRead.NEEDS_CONFIRMATION)
            assertTrue(
                "$index diagnostic must name the empty field",
                (read as UnpairStateRead.NEEDS_CONFIRMATION).diagnostic.contains("empty mandatory field at $index"),
            )
            assertEquals(raw, h.backend.raw(key))
            assertEquals(0, h.fakePort.removals())
        }
    }

    @Test
    fun `optional address fields may still be empty in the current version`() {
        val h = IsolatedUnpairHarness()
        // 终态 IDLE、地址为空是 encode 的合法输出。
        val idle = UnpairState(phase = UnpairPhase.IDLE, address = null)
        assertTrue(h.store().write(idle))

        val read = h.store().read()

        assertTrue(read is UnpairStateRead.RESTORED)
        assertEquals(UnpairPhase.IDLE, read.stateOrNull!!.phase)
    }

    @Test
    fun `legacy migration still allows controlled defaults while current version does not`() {
        val h = IsolatedUnpairHarness()
        h.backend.seed(key, "WINDOW_OPEN|$addr|$op|1|$t0|NOT_SENT")

        val legacy = h.store().read()

        assertTrue(legacy is UnpairStateRead.RESTORED)
        assertTrue((legacy as UnpairStateRead.RESTORED).migratedFromLegacy)
        assertEquals(0, legacy.state.strongReads) // 旧格式缺项按受控缺省值迁移

        val current = IsolatedUnpairHarness()
        current.backend.seed(key, u1With(11, ""))
        assertTrue(current.store().read() is UnpairStateRead.NEEDS_CONFIRMATION)
    }

    // ================================================================ 第 2 处：共享互斥 / 受控并发

    @Test
    fun `stores over the same backend share one mutex while a foreign backend does not block`() {
        val h = IsolatedUnpairHarness()
        val first = h.store()
        val second = PreferencesUnpairStateStore(h.backend)
        val foreign = PreferencesUnpairStateStore(FailingStringPreferences())

        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val sameBackendAcquired = CountDownLatch(1)
        val foreignAcquired = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(3)
        try {
            val holder = pool.submit(Callable {
                first.serialized {
                    entered.countDown()
                    release.await(10, TimeUnit.SECONDS)
                }
            })
            assertTrue(entered.await(10, TimeUnit.SECONDS))
            pool.submit(Callable {
                second.serialized { sameBackendAcquired.countDown() }
            })
            pool.submit(Callable {
                foreign.serialized { foreignAcquired.countDown() }
            })

            // 同一后端的第二个 Store 被挡住；不同后端不共享锁，立即进入。
            assertFalse("same backend must share the lock", sameBackendAcquired.await(250, TimeUnit.MILLISECONDS))
            assertTrue("foreign backend must not be blocked", foreignAcquired.await(10, TimeUnit.SECONDS))

            release.countDown()
            holder.get(10, TimeUnit.SECONDS)
            assertTrue("same backend must proceed after release", sameBackendAcquired.await(10, TimeUnit.SECONDS))
        } finally {
            release.countDown()
            pool.shutdownNow()
        }
    }

    @Test
    fun `two coordinators starting at once over a shared store call the port at most once`() {
        val h = IsolatedUnpairHarness()
        h.fakePort.removal = { _, _ -> RemovalRequestOutcome.ACCEPTED }
        val coordinatorA = h.coordinator()
        val coordinatorB = h.rebuiltCoordinator()
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val tasks = listOf(
                Callable { start.await(); coordinatorA.begin(addr, op, 1L, t0) },
                Callable { start.await(); coordinatorB.begin(other, op + 1, 2L, t0 + 1_000L) },
            )
            val futures = tasks.map { pool.submit(it) }
            start.countDown()
            val outcomes = futures.map { it.get(10, TimeUnit.SECONDS) }

            assertEquals(2, outcomes.size)
            assertEquals(1, outcomes.count { it is UnpairRunOutcome.PROCEEDED })
            assertEquals(1, outcomes.count { it is UnpairRunOutcome.REFUSED })
            assertEquals(1, h.fakePort.removals()) // 最多一次端口调用
            // 恢复依据没被后写入者覆盖：仍属于先到的那台设备。
            val persisted = h.store().read().stateOrNull
            assertNotNull(persisted)
            assertEquals(UnpairPhase.WINDOW_OPEN, persisted!!.phase)
            assertEquals(RemovalAcceptance.IN_FLIGHT, persisted.acceptance)
            assertTrue(persisted.address == addr || persisted.address == other)
            // 只有一条事务记录（Store 是单值），且没有被后写入者覆盖成空/损坏。
            assertFalse(h.backend.raw(key).isNullOrBlank())
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `concurrent begin never loses the recovery basis even when repeated`() {
        for (round in 1..12) {
            val h = IsolatedUnpairHarness()
            h.fakePort.removal = { _, _ -> RemovalRequestOutcome.ACCEPTED }
            val a = h.coordinator()
            val b = h.rebuiltCoordinator()
            val start = CountDownLatch(1)
            val pool = Executors.newFixedThreadPool(2)
            try {
                val f1 = pool.submit(Callable { start.await(); a.begin(addr, op, 1L, t0) })
                val f2 = pool.submit(Callable { start.await(); b.begin(addr, op, 1L, t0) })
                start.countDown()
                f1.get(10, TimeUnit.SECONDS)
                f2.get(10, TimeUnit.SECONDS)

                assertEquals("round $round: port must be called once", 1, h.fakePort.removals())
                val persisted = h.store().read().stateOrNull
                assertNotNull("round $round: recovery basis must survive", persisted)
                assertEquals(RemovalAcceptance.IN_FLIGHT, persisted!!.acceptance)
            } finally {
                pool.shutdownNow()
            }
        }
    }

    // ================================================================ 第 3 处：写失败不调用清理/补连端口

    private fun removedReading() = BondReading(
        evidence = BondEvidence.NONE_CONFIRMED,
        address = addr,
        operationId = op,
        wishVersion = 1L,
        sampledAtMillis = t0 + 2_000L,
    )

    /** 目标与意愿都还指向这台设备。 */
    private fun context() = UnpairTargetContext(
        activeAddress = addr,
        rememberedAddress = addr,
        wishVersion = 1L,
    )

    /** 让端口对任何读数请求都回一个"就是这一次"的读数。 */
    private fun scriptBond(h: IsolatedUnpairHarness, evidence: BondEvidence) {
        h.fakePort.bond = { request ->
            BondReadResult.Reading(request, evidence, sampledAtMillis = request.requestedAtMillis)
        }
    }

    @Test
    fun `a failed write never invokes the cleanup or reconnect port through the production entry`() {
        val h = IsolatedUnpairHarness()
        accepted(h)
        val coordinator = h.rebuiltCoordinator()
        coordinator.restore(t0 + 1_000L, 1L, addr)
        h.backend.failBlockingWrite = true

        val step = coordinator.feed(removedReading(), t0 + 2_000L, 1L, addr)

        assertEquals(UnpairStepPersistence.NOT_DURABLE, step.persistence)
        assertTrue(step.executableActions.isEmpty())
        val executed = UnpairPendingEffects.execute(
            step, h.fakePort, context(), h.store(), t0 + 2_000L,
            BondReadRequestFactory.UNIDENTIFIED,
        )
        assertEquals(UnpairEffectStatus.NOT_DURABLE, executed.status)
        assertFalse(executed.succeeded)
        assertFalse(executed.portCalled)
        assertEquals(0, h.fakePort.forgets())
        assertEquals(0, h.fakePort.restores())
        // 待执行副作用仍在内存态，恢复责任不丢。
        assertEquals(PendingEffect.FORGET_DEVICE, step.deferred.effect)
    }

    @Test
    fun `a throwing write also never invokes cleanup or reconnect`() {
        val h = IsolatedUnpairHarness()
        accepted(h)
        val coordinator = h.rebuiltCoordinator()
        coordinator.restore(t0 + 1_000L, 1L, addr)
        h.backend.throwOnBlockingWrite = IllegalStateException("disk gone")

        val step = coordinator.feed(removedReading(), t0 + 2_000L, 1L, addr)
        UnpairPendingEffects.execute(step, h.fakePort, context(), h.store(), t0 + 2_000L, BondReadRequestFactory.UNIDENTIFIED)

        assertEquals(UnpairStepPersistence.NOT_DURABLE, step.persistence)
        assertEquals(0, h.fakePort.forgets())
        assertEquals(0, h.fakePort.restores())
    }

    @Test
    fun `a successful write executes the cleanup through the production entry`() {
        val h = IsolatedUnpairHarness()
        accepted(h)
        val coordinator = h.rebuiltCoordinator()
        coordinator.restore(t0 + 1_000L, 1L, addr)
        // 守卫通过需要一次可信读数；上一版测试没给读数也"通过"了，正是因为守卫没被核对。
        scriptBond(h, BondEvidence.NONE_CONFIRMED)
        // 端口也要真的报成功：默认的 FAILED 现在会被判成"不算成功"，这是刻意的收紧。
        h.fakePort.forget = { _, _, _ -> ForgetOutcome.FORGOTTEN }

        val step = coordinator.feed(removedReading(), t0 + 2_000L, 1L, addr)
        val executed = UnpairPendingEffects.execute(
            step, h.fakePort, context(), h.store(), t0 + 2_000L,
            BondReadRequestFactory.UNIDENTIFIED,
        )

        assertEquals(UnpairStepPersistence.SAVED, step.persistence)
        assertEquals(UnpairEffectStatus.DONE, executed.status)
        assertTrue(executed.succeeded)
        assertEquals(1, h.fakePort.forgets())
        assertEquals(0, h.fakePort.restores())
    }

    /**
     * Codex 本轮第 1 处裁定：先前写失败的事务，即使后来内存读回相同票据，
     * 也不能仅凭 `NOT_REQUIRED` 放行副作用。
     *
     * 这里直接种入一条"从未可靠落盘"的事务（带 FORGET 副作用，但 [UnpairState.durableOnDisk]
     * 为 false）。这对应 Android `commit()` 写文件失败却已更新内存 Map 的真实情况——
     * 一次"写失败"的事务可能"内存读得回、磁盘上没有"。再把它包装成一个 `NOT_REQUIRED`
     * 步骤交给 [UnpairPendingEffects.execute]：必须认出它从未可靠落盘，拒绝放行副作用。
     */
    @Test
    fun `a recovered transaction that was never durably committed must not run side effects`() {
        val h = IsolatedUnpairHarness()
        // 种入一条"从未可靠落盘"的事务：带着 FORGET 副作用，但 durableOnDisk=false。
        assertTrue(
            h.store().write(
                UnpairState(
                    phase = UnpairPhase.REMOVED,
                    address = addr,
                    operationId = op,
                    requestWishVersion = 1L,
                    openedAtMillis = t0,
                    deferred = DeferredEffect(
                        effect = PendingEffect.FORGET_DEVICE,
                        operationId = op,
                        address = addr,
                        wishVersion = 1L,
                        guard = EffectGuard.TARGET_STILL_UNBONDED,
                    ),
                    durableOnDisk = false,
                ),
            ),
        )

        val read = h.store().read()
        assertTrue("seeded record must decode", read is UnpairStateRead.RESTORED)
        // 关键不变量：这条记录明确标记"未可靠落盘"。
        assertFalse((read as UnpairStateRead.RESTORED).state.durableOnDisk)

        // 把它包装成一个 NOT_REQUIRED 步骤（这正是本批要堵的口子）。
        val step = UnpairStepResult(
            state = read.state,
            rawReason = "restored a never-committed transaction",
            rawRefused = false,
            persistence = UnpairStepPersistence.NOT_REQUIRED,
            executableActions = listOf(UnpairAction.CHECK_EFFECT_GUARD),
        )
        scriptBond(h, BondEvidence.NONE_CONFIRMED)
        h.fakePort.forget = { _, _, _ -> ForgetOutcome.FORGOTTEN }

        val executed = UnpairPendingEffects.execute(
            step, h.fakePort, context(), h.store(), t0 + 3_000L,
            BondReadRequestFactory.UNIDENTIFIED,
        )
        assertEquals(UnpairEffectStatus.NOT_DURABLE, executed.status)
        assertFalse(executed.succeeded)
        assertFalse(executed.portCalled)
        assertEquals(0, h.fakePort.forgets())
    }

    /**
     * Codex 本轮第 1 处裁定要求用「可注入写失败但内存值变化」的后端覆盖。
     *
     * 这里注入 [FailingStringPreferences.failButMutateInMemory]：它精确模拟 Android
     * `SharedPreferencesImpl.commit()` 的失败语义——写文件失败却已更新内存 Map，于是
     * `store.write()` 返回 false、**但**同样的键值已落到后端内存里。`execute()` 必须认出
     * 这条"内存读得回、却从未可靠落盘"的事务（[UnpairState.durableOnDisk] 为 false），
     * 即便把它包成 `NOT_REQUIRED` 步骤也绝不放行副作用。
     */
    @Test
    fun `an injected write failure that still mutates memory is treated as not durable by the guard`() {
        val h = IsolatedUnpairHarness()
        h.backend.failButMutateInMemory = true

        // 后端内存被改写成带 FORGET 副作用的记录，但 store.write 报告失败（提交未成功）。
        assertFalse(
            "injected backend must report the commit as failed",
            h.store().write(
                UnpairState(
                    phase = UnpairPhase.REMOVED,
                    address = addr,
                    operationId = op,
                    requestWishVersion = 1L,
                    openedAtMillis = t0,
                    deferred = DeferredEffect(
                        effect = PendingEffect.FORGET_DEVICE,
                        operationId = op,
                        address = addr,
                        wishVersion = 1L,
                        guard = EffectGuard.TARGET_STILL_UNBONDED,
                    ),
                    durableOnDisk = false,
                ),
            ),
        )

        // 即便能从后端"读回"这条带 FORGET 副作用的事务，它也必须标记为未可靠落盘。
        val read = h.store().read()
        assertTrue("record must be readable from the mutated backend", read is UnpairStateRead.RESTORED)
        val recovered = (read as UnpairStateRead.RESTORED).state
        assertFalse(recovered.durableOnDisk)
        assertEquals(PendingEffect.FORGET_DEVICE, recovered.deferred.effect)

        // 包成 NOT_REQUIRED 步骤（本批要堵的口子），交给生产执行入口。
        val step = UnpairStepResult(
            state = recovered,
            rawReason = "recovered a never-committed transaction",
            rawRefused = false,
            persistence = UnpairStepPersistence.NOT_REQUIRED,
            executableActions = listOf(UnpairAction.CHECK_EFFECT_GUARD),
        )
        scriptBond(h, BondEvidence.NONE_CONFIRMED)
        h.fakePort.forget = { _, _, _ -> ForgetOutcome.FORGOTTEN }

        val executed = UnpairPendingEffects.execute(
            step, h.fakePort, context(), h.store(), t0 + 3_000L,
            BondReadRequestFactory.UNIDENTIFIED,
        )
        assertEquals(UnpairEffectStatus.NOT_DURABLE, executed.status)
        assertFalse(executed.succeeded)
        assertFalse(executed.portCalled)
        assertEquals(0, h.fakePort.forgets())
    }

    /**
     * 用户复审第 1 处裁定：writeDurably 第二次写入（durableOnDisk=true）的结果必须被检查。
     *
     * 注入 [FailingStringPreferences.failDurableWriteButMutateInMemory]：第一次写入
     * （durableOnDisk=false）正常成功并写进内存；第二次写入（durableOnDisk=true）失败却已把
     * durableOnDisk=true 写进内存——模拟 Android commit() 文件写入失败时仍更新内存的真实行为。
     *
     * 修复前 writeDurably 忽略第二次写入的返回值、无条件返回 true，begin 会误判"已可靠落盘"、
     * 调用端口并回报 PROCEEDED；修复后必须回报 NOT_SAVED、端口零调用，且 store.read() 读回的
     * durableOnDisk 仍为 false（回滚生效）——绝不把"内存读得回"误当成"已可靠落盘"。
     */
    @Test
    fun `the second durable write failing but mutating memory must not be treated as committed`() {
        val h = IsolatedUnpairHarness()
        h.backend.failDurableWriteButMutateInMemory = true
        h.fakePort.removal = { _, _ -> RemovalRequestOutcome.ACCEPTED }

        val outcome = h.coordinator().begin(addr, op, 1L, t0)

        assertTrue(
            "begin must report NOT_SAVED when the durable (second) write failed",
            outcome is UnpairRunOutcome.NOT_SAVED,
        )
        assertEquals(0, h.fakePort.removals()) // 端口零调用：绝不在未可靠落盘时动手
        // 即便第二次写入已把 durableOnDisk=true 写进内存，回滚也必须把它压回 false。
        val read = h.store().read()
        assertTrue("record must still decode", read is UnpairStateRead.RESTORED)
        assertFalse((read as UnpairStateRead.RESTORED).state.durableOnDisk)
        assertEquals(0, h.fakePort.removals()) // 仍未碰端口
    }

    /**
     * 用户补充·接线前闭环（a）：writeDurably 第二次写入（durableOnDisk=true）失败且回滚也失败时，
     * 内存里残留的 durableOnDisk=true 不得被后续回放当作可靠依据。
     *
     * [FailingStringPreferences.failDurableWriteThenFailRollback] 精确模拟最坏情况：第一次
     * （durable=false）成功；第二次（durable=true）失败却已把 durableOnDisk=true 写进内存；
     * 回滚（durable=false）失败且不改内存，于是泄漏的 true 残留。begin 必须回报 NOT_SAVED、
     * 端口零调用；并且即便 store.read() 读回残留的 durableOnDisk=true，随后的 restore→feed→execute
     * 也绝不以它为可靠依据放行副作用——决定闸门的是当次 [UnpairPendingEffects.execute] 拿到的
     * step.isDurable（来自当次 writeDurably 的真实返回值），不是被泄漏的存储标记。
     *
     * 证据边界：JVM 假后端模拟"写失败但内存泄漏"语义；真实 Android `commit()` 磁盘写失败仍无稳定
     * 注入手段，标为未验证。
     */
    @Test
    fun `a leaked durableOnDisk true after a failed rollback is never honoured as the reliable basis`() {
        val h = IsolatedUnpairHarness()
        h.backend.failDurableWriteThenFailRollback = true
        h.fakePort.removal = { _, _ -> RemovalRequestOutcome.ACCEPTED }
        // 即便守卫本会放行，也要证明是"可靠性闸门"拦下，而不是"守卫恰好拒绝"。
        h.fakePort.forget = { _, _, _ -> ForgetOutcome.FORGOTTEN }
        scriptBond(h, BondEvidence.NONE_CONFIRMED)

        // 第二次写失败 + 回滚失败：begin 必须当成"没可靠落盘"。
        val outcome = h.coordinator().begin(addr, op, 1L, t0)
        assertTrue(
            "begin must report NOT_SAVED when the durable write and its rollback both failed",
            outcome is UnpairRunOutcome.NOT_SAVED,
        )
        assertEquals(0, h.fakePort.removals())

        // 泄漏确实发生了：内存里残留 durableOnDisk=true。
        val leaked = h.store().read()
        assertTrue("record must still decode", leaked is UnpairStateRead.RESTORED)
        assertTrue(
            "durableOnDisk=true must be the leaked value in memory",
            (leaked as UnpairStateRead.RESTORED).state.durableOnDisk,
        )

        // 后续回放：同一份后端（同一 SharedPreferences 内存）重建并喂数，当次 writeDurably 仍失败
        // → step.isDurable=false → 副作用不被放行。
        val coordinator = h.rebuiltCoordinator()
        coordinator.restore(t0 + 1_000L, 1L, addr)
        val step = coordinator.feed(removedReading(), t0 + 2_000L, 1L, addr)
        val executed = UnpairPendingEffects.execute(
            step, h.fakePort, context(), h.store(), t0 + 2_000L,
            BondReadRequestFactory.UNIDENTIFIED,
        )
        assertEquals(UnpairEffectStatus.NOT_DURABLE, executed.status)
        assertFalse(executed.succeeded)
        assertFalse(executed.portCalled)
        assertEquals(0, h.fakePort.forgets())
    }

    /**
     * 用户补充·接线前闭环（a）的"其他恢复路径"延伸：writeDurably 第二次写失败 + 回滚也失败会在
     * 存储里泄漏 durableOnDisk=true，但 [UnpairTransactionCoordinator.restore] 这条恢复路径必须
     * 重新可靠落盘（每个转移都是 requiresDurableState=true），绝不能把残留的存储标志当成"已可靠落盘"
     * 的依据。本测试聚焦 restore 入口本身的诚实性（区别于同文件已覆盖的 restore→feed→execute 回放）。
     *
     * 若本测试失败，说明存在某条转移是 requiresDurableState=false、restore 会把泄漏标志当成可靠依据——
     * 那正是需要修的缺口，而不是测试写错。
     *
     * 证据边界：JVM 假后端模拟"写失败但内存泄漏"语义；真实 Android 磁盘写失败仍无稳定注入手段，标未验证。
     */
    @Test
    fun `restore does not treat a leaked durableOnDisk true as the reliable basis`() {
        val h = IsolatedUnpairHarness()
        h.backend.failDurableWriteThenFailRollback = true
        h.fakePort.removal = { _, _ -> RemovalRequestOutcome.ACCEPTED }
        h.fakePort.forget = { _, _, _ -> ForgetOutcome.FORGOTTEN }
        scriptBond(h, BondEvidence.NONE_CONFIRMED)

        // 第二次写失败 + 回滚失败：begin 当成"没可靠落盘"，端口零调用，但存储里泄漏 durableOnDisk=true。
        val outcome = h.coordinator().begin(addr, op, 1L, t0)
        assertTrue(
            "begin must report NOT_SAVED when the durable write and its rollback both failed",
            outcome is UnpairRunOutcome.NOT_SAVED,
        )
        assertEquals(0, h.fakePort.removals())

        // 泄漏确实发生了：存储记录带着 durableOnDisk=true。
        val leaked = h.store().read()
        assertTrue("record must still decode", leaked is UnpairStateRead.RESTORED)
        assertTrue(
            "durableOnDisk=true must be the leaked value in the store",
            (leaked as UnpairStateRead.RESTORED).state.durableOnDisk,
        )

        // 恢复路径：新实例从同一后端 restore。它必须重新可靠落盘，而不是信任泄漏标志。
        val coordinator = h.rebuiltCoordinator()
        val step = coordinator.restore(t0 + 1_000L, 1L, addr)

        // 关键不变量：restore 的 durability 结论来自当次 writeDurably 的真实返回值（失败），
        // 不是被泄漏的存储标志。因此 step 不是"已可靠落盘"，待执行副作用也未被执行。
        assertFalse(
            "restore must not treat the leaked durableOnDisk=true as reliably committed",
            step.isDurable,
        )
        assertEquals(UnpairStepPersistence.NOT_DURABLE, step.persistence)

        // 端到端防御：即便守卫本会放行，可靠性闸门也必须拦下（step.isDurable=false → NOT_DURABLE）。
        val executed = UnpairPendingEffects.execute(
            step, h.fakePort, context(), h.store(), t0 + 2_000L,
            BondReadRequestFactory.UNIDENTIFIED,
        )
        assertEquals(UnpairEffectStatus.NOT_DURABLE, executed.status)
        assertFalse(executed.succeeded)
        assertFalse(executed.portCalled)
        assertEquals(0, h.fakePort.forgets())
    }

    /**
     * 用户补充·接线前闭环（b·契约，明确非闭环）：evaluate() 使用调用方传入的 context，不自动等于
     * 执行时最新状态。本测试锁定这个事实，并明确它**不是**对生产接线的签收。
     *
     * 它证明：同一份待执行副作用、同一个端口，仅仅因为调用方传入的 context 不同，结果就不同——
     *   · 传入"切设备前"的旧 context → 守卫按旧状态放行（DONE），这是接线必须避免的危险走向；
     *   · 传入"执行阶段重取"的最新 context（已切设备/代次前进）→ 守卫拦下（GUARD_BLOCKED）。
     * 即系统**没有**自动检测 context 过期的能力，是否拿到最新状态完全依赖调用方在执行阶段重取。
     *
     * 诚实边界：单元测试只能演示"传入不同 context 得不同结果"，**无法约束调用方实际传什么**。
     * Gap-2 仍取决于后续生产接线（调用方须在 execute 前重取最新 wish/address/paused），
     * 本测试不代表该依赖已闭环，也不替代生产接线的评审与隔离验证。
     */
    @Test
    fun `the guard is driven entirely by the caller-supplied context, so a stale context is not self-corrected (wiring contract, not a closure)`() {
        val h = IsolatedUnpairHarness()
        h.fakePort.removal = { _, _ -> RemovalRequestOutcome.ACCEPTED }
        h.fakePort.forget = { _, _, _ -> ForgetOutcome.FORGOTTEN }
        scriptBond(h, BondEvidence.NONE_CONFIRMED)

        // 开窗 → 重建 → 喂"已解绑"读数，拿到一个待清理副作用。
        assertTrue(h.coordinator().begin(addr, op, 1L, t0) is UnpairRunOutcome.PROCEEDED)
        val coordinator = h.rebuiltCoordinator()
        coordinator.restore(t0 + 1_000L, 1L, addr)
        val step = coordinator.feed(removedReading(), t0 + 2_000L, 1L, addr)

        // 取得 context 后、真正执行前，用户切到另一台设备且代次前进到 2。
        val staleBeforeSwitch = UnpairTargetContext(activeAddress = addr, rememberedAddress = addr, wishVersion = 1L)
        val freshAfterSwitch = UnpairTargetContext(activeAddress = other, rememberedAddress = other, wishVersion = 2L)

        // 危险走向：调用方若复用切设备前的旧 context，守卫按旧状态放行——这正说明系统不会自纠过期。
        val ranOnStale = UnpairPendingEffects.execute(step, h.fakePort, staleBeforeSwitch, h.store(), t0 + 3_000L, BondReadRequestFactory.UNIDENTIFIED)
        assertEquals(UnpairEffectStatus.DONE, ranOnStale.status)
        assertEquals(1, h.fakePort.forgets())

        // 正确走向：调用方在执行阶段重取最新 context → 守卫拦下。两条走向证明闸门完全由 context 驱动。
        val blockedOnFresh = UnpairPendingEffects.execute(step, h.fakePort, freshAfterSwitch, h.store(), t0 + 3_000L, BondReadRequestFactory.UNIDENTIFIED)
        assertEquals(UnpairEffectStatus.GUARD_BLOCKED, blockedOnFresh.status)
        assertEquals(GuardOutcome.TARGET_SUPERSEDED, blockedOnFresh.guardOutcome)
        assertEquals(1, h.fakePort.forgets()) // 第二次未再调用端口
    }

    @Test
    fun `the step result no longer exposes raw transition or raw actions`() {
        val h = IsolatedUnpairHarness()
        accepted(h)
        val coordinator = h.rebuiltCoordinator()
        coordinator.restore(t0 + 1_000L, 1L, addr)
        val step = coordinator.feed(removedReading(), t0 + 2_000L, 1L, addr)

        val methods = UnpairStepResult::class.java.declaredMethods.map { it.name }.toSet()
        assertFalse("raw transition must not be reachable", methods.contains("getTransition"))
        assertFalse("raw actions must not be reachable", methods.contains("getActions"))
        assertTrue("executable actions is the only action outlet", methods.contains("getExecutableActions"))
        assertFalse("refused/reason are diagnostics, not actions", methods.contains("getRawRefused"))
    }
}
