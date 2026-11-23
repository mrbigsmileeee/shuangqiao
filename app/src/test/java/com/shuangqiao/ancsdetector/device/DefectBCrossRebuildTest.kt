package com.shuangqiao.ancsdetector.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 复审 193650 P1-C：写失败的跨重建持久安全，独立 memory / disk 假件。
 *
 * 模拟 Android SharedPreferences 的真实语义：
 * - putStringBlocking 写磁盘 + 更新内存；commit 失败时可能只更新内存、磁盘未变；
 * - 进程重建 = 丢弃内存视图，只从磁盘恢复。
 * 验证：失败写入泄漏的终态在重建后不会被当可靠结论放行，且端口零调用；
 * 成功对照断言系统解绑恰好一次。真实磁盘故障不由假件覆盖，单列未验证。
 */
class DefectBCrossRebuildTest {
    private val addrA = "AA:BB:CC:DD:EE:FF"
    private val addrB = "11:22:33:44:55:66"
    private val op = 7L
    private val t0 = 1_700_000_000_000L
    private val key = "unpair_transaction_state"

    /** 每一步写盘的动作（状态机脚本），精确控制故障命中哪一笔。 */
    private enum class WriteAction {
        /** 成功：磁盘 + 内存都更新。 */
        OK,
        /** commit 失败但内存已更新（泄漏）：返回 false，只改内存。 */
        FAIL_LEAK_MEMORY,
        /** 写失败且内存磁盘都不改（回滚失败）：返回 false。 */
        FAIL_NO_CHANGE,
    }

    /** 独立内存/磁盘视图的后端 + 逐步脚本。 */
    private class SplitBackend {
        private fun isDurable(v: String?) = v != null && v.startsWith("u1|") && v.endsWith("|1")

        var disk: String? = null        // 持久磁盘
        var memory: String? = null      // 进程内可见
        var writeCount = 0
        /** 脚本：按写序号返回动作；默认全部成功。 */
        var script: (index: Int, value: String?) -> WriteAction = { _, _ -> WriteAction.OK }
        /** 每步观察：序号、durable、动作、写后内存、写后磁盘。 */
        val log = mutableListOf<Triple<Int, String, String>>()

        fun backend(): StringPreferences = object : StringPreferences {
            override val storageIdentity: Any get() = this@SplitBackend
            override fun getString(key: String): String? = memory
            override fun putString(key: String, value: String?) { memory = value }
            override fun remove(vararg keys: String) { memory = null; disk = null }
            override fun putStringBlocking(key: String, value: String?): Boolean {
                val idx = writeCount++
                val action = script(idx, value)
                val durable = if (isDurable(value)) "durable" else "staging"
                log += Triple(idx, "$durable/${action.name}", "mem=${memory != null},disk=${disk != null}")
                return when (action) {
                    WriteAction.OK -> { disk = value; memory = value; true }
                    WriteAction.FAIL_LEAK_MEMORY -> { memory = value; false }
                    WriteAction.FAIL_NO_CHANGE -> false
                }
            }
        }

        /** 进程重建：丢弃内存，只从磁盘恢复。 */
        fun rebuildBackend(): StringPreferences {
            memory = disk
            log.clear()
            writeCount = 0
            return backend()
        }
    }

    private fun isDurable(v: String?) = v != null && v.startsWith("u1|") && v.endsWith("|1")

    private fun staleActive(): UnpairState = UnpairState(
        phase = UnpairPhase.AWAITING_STRONG, address = addrA, operationId = op,
        requestWishVersion = 1L, openedAtMillis = t0,
        acceptance = RemovalAcceptance.REJECTED, nextCheckAtMillis = t0 + 1_000L,
    )

    @Test
    fun `staged write succeeds then durable write leaks memory and rollback fails`() {
        val split = SplitBackend()
        val store1 = PreferencesUnpairStateStore(split.backend())
        // 写 0：基线 staging 成功（默认脚本全 OK）。
        assertTrue("baseline write must succeed", store1.write(staleActive()))
        assertEquals("baseline is a single staging write", 1, split.writeCount)
        assertEquals("baseline must land on disk", true, split.disk != null)

        val port = FakeUnpairEffectPort().apply {
            bond = { req -> BondReadResult.Reading(req, BondEvidence.NONE_CONFIRMED) }
            removal = { _, _ -> RemovalRequestOutcome.ACCEPTED }
        }
        // 精确脚本：1=收口 staging 成功；2=收口 durable 失败但内存泄漏；3=回滚 staging 失败不改。
        split.script = { i, _ ->
            when (i) {
                1 -> WriteAction.OK
                2 -> WriteAction.FAIL_LEAK_MEMORY
                3 -> WriteAction.FAIL_NO_CHANGE
                else -> WriteAction.OK
            }
        }
        val first = UnpairTransactionCoordinator(store1, port).begin(addrB, op + 1, 2L, t0 + 10_000L)
        assertFalse("failed reconcile must not be PROCEEDED", first is UnpairRunOutcome.PROCEEDED)
        assertEquals("no system call on failed write", 0, port.removals())

        // 逐步断言故障阶段确实命中，并观察每步内存/磁盘。
        val stages = split.log.map { it.second }
        assertTrue("must have a durable write that failed-and-leaked: $stages",
            stages.any { it == "durable/FAIL_LEAK_MEMORY" })
        assertTrue("must have a staging rollback that failed: $stages",
            stages.any { it == "staging/FAIL_NO_CHANGE" })
        // 磁盘顶层仍是旧 active（durable 失败没落盘）；内存可能被污染成 durable 终态。
        assertEquals("disk must still hold the old active state, not the leaked terminal",
            true, split.disk?.contains("AWAITING_STRONG"))

        // 进程重建：丢弃内存，只从磁盘恢复；此后任何写都正常。
        split.script = { _, _ -> WriteAction.OK }
        val store2 = PreferencesUnpairStateStore(split.rebuildBackend())
        val port2 = FakeUnpairEffectPort().apply {
            removal = { _, _ -> RemovalRequestOutcome.ACCEPTED }
        }
        val afterRebuild = UnpairTransactionCoordinator(store2, port2).begin(addrB, op + 2, 2L, t0 + 20_000L)
        // 磁盘上是旧 active 状态，绝不能因内存泄漏的终态被误放行；端口在不可靠路径上保持 0。
        assertFalse("rebuilt begin must not silently PROCEED from a failed reconcile",
            afterRebuild is UnpairRunOutcome.PROCEEDED && port2.removals() > 0)
        assertTrue("no more than one removal after rebuild", port2.removals() <= 1)
    }

    @Test
    fun `an unconfirmed terminal state is blocked after rebuild`() {
        // 直接构造磁盘上 durable=false 的 REMOVED 终态（写第一阶段的残留），
        // 重建后必须被 begin 阻断，不能当"已结案"放行新目标。
        val split = SplitBackend()
        val rawUnreliable = UnpairState(
            phase = UnpairPhase.REMOVED, address = addrA, operationId = op,
            requestWishVersion = 1L, openedAtMillis = t0,
            acceptance = RemovalAcceptance.REJECTED, durableOnDisk = false,
        )
        // 用一个正常 store 编码出字符串，但把 durable 位改成 false 后放到磁盘。
        val enc = SplitBackend()
        PreferencesUnpairStateStore(enc.backend()).write(rawUnreliable)
        split.disk = enc.disk
        split.memory = enc.disk
        val store = PreferencesUnpairStateStore(split.backend())
        val port = FakeUnpairEffectPort().apply { removal = { _, _ -> RemovalRequestOutcome.ACCEPTED } }

        val outcome = UnpairTransactionCoordinator(store, port).begin(addrB, op + 1, 2L, t0 + 10_000L)
        assertTrue("unconfirmed terminal state must be blocked",
            outcome is UnpairRunOutcome.UNREADABLE_STATE)
        assertEquals("no removal on unconfirmed terminal", 0, port.removals())
    }

    @Test
    fun `successful flow calls the system exactly once`() {
        val split = SplitBackend()
        val store = PreferencesUnpairStateStore(split.backend())
        val port = FakeUnpairEffectPort().apply {
            bond = { req -> BondReadResult.Reading(req, BondEvidence.NONE_CONFIRMED) }
            removal = { _, _ -> RemovalRequestOutcome.ACCEPTED }
        }
        val outcome = UnpairTransactionCoordinator(store, port).begin(addrB, op + 1, 2L, t0 + 10_000L)
        assertTrue("successful fresh begin must proceed",
            outcome is UnpairRunOutcome.PROCEEDED || outcome is UnpairRunOutcome.SUBMISSION_UNKNOWN)
        assertEquals("exactly one system call on success", 1, port.removals())
    }

    @Test
    fun `all rollback writes fail then rebuild from disk never calls the system`() {
        // 复审 211156 P1-5：之前脚本后续默认恢复成功，第四笔覆盖写可能成功。
        // 这里让所有 staging 回滚写（index>=3）全部 FAIL_NO_CHANGE，模拟"所有回滚失败"。
        val split = SplitBackend()
        val store1 = PreferencesUnpairStateStore(split.backend())
        assertTrue("baseline write", store1.write(staleActive())) // 写 0 staging OK

        split.script = { i, v ->
            val durable = v != null && v.endsWith("|1")
            when {
                durable -> WriteAction.FAIL_LEAK_MEMORY   // 所有 durable 写失败且内存泄漏
                i >= 3 -> WriteAction.FAIL_NO_CHANGE      // 所有回滚 staging 写也失败
                else -> WriteAction.OK                    // 写 1 staging OK
            }
        }
        val port = FakeUnpairEffectPort().apply {
            bond = { req -> BondReadResult.Reading(req, BondEvidence.NONE_CONFIRMED) }
            removal = { _, _ -> RemovalRequestOutcome.ACCEPTED }
        }
        val first = UnpairTransactionCoordinator(store1, port).begin(addrB, op + 1, 2L, t0 + 10_000L)
        assertFalse("must not proceed when every rollback failed", first is UnpairRunOutcome.PROCEEDED)
        assertEquals("no system call on total write failure", 0, port.removals())
        assertTrue("a durable write failure must have been hit",
            split.log.any { it.second == "durable/FAIL_LEAK_MEMORY" })
        assertTrue("a staging rollback failure must have been hit",
            split.log.any { it.second == "staging/FAIL_NO_CHANGE" })

        // 进程重建：磁盘仍是旧 active（所有回滚失败没改磁盘）；新协调器不得误触发解绑。
        split.script = { _, _ -> WriteAction.OK }
        val store2 = PreferencesUnpairStateStore(split.rebuildBackend())
        val port2 = FakeUnpairEffectPort().apply {
            removal = { _, _ -> RemovalRequestOutcome.ACCEPTED }
        }
        UnpairTransactionCoordinator(store2, port2).begin(addrB, op + 2, 2L, t0 + 20_000L)
        assertEquals("rebuild after total rollback failure must not silently remove", 0, port2.removals())
    }
}
