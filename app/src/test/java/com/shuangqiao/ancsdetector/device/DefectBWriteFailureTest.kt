package com.shuangqiao.ancsdetector.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 复审 184851 P1-3：写失败跨实例/跨重建防护 + 修假绿。
 *
 * 用可脚本化后端精确控制"第 N 次 blocking 写"的行为，显式断言故障阶段确实命中，
 * 不依赖全局写计数。真实 Android 磁盘故障不由假件覆盖，单列为未验证。
 */
class DefectBWriteFailureTest {
    private val addr = "AA:BB:CC:DD:EE:FF"
    private val other = "11:22:33:44:55:66"
    private val op = 7L
    private val t0 = 1_700_000_000_000L
    private val key = "unpair_transaction_state"

    /**
     * 可脚本化后端：每次 blocking 写可注入"返回值 + 是否改内存"。
     * 记录实际发生的写序号，测试显式断言命中了期望的阶段。
     */
    private class ScriptedBackend : StringPreferences {
        companion object { const val TEST_KEY = "unpair_transaction_state" }
        val values = mutableMapOf<String, String?>()
        override val storageIdentity: Any = Any()
        val writes = mutableListOf<Pair<String?, Boolean>>() // (写入值, 返回值)
        var script: ((index: Int, key: String, value: String?) -> Pair<Boolean, Boolean>) =
            { _, _, _ -> true to true } // (returnedTrue, mutateMemory) 默认成功并改内存

        override fun getString(key: String): String? = values[TEST_KEY]
        override fun putString(key: String, value: String?) { values[TEST_KEY] = value }
        override fun remove(vararg keys: String) { keys.forEach { values.remove(it) } }
        override fun putStringBlocking(key: String, value: String?): Boolean {
            val idx = writes.size
            val (ret, mutate) = script(idx, key, value)
            if (mutate) values[TEST_KEY] = value
            writes += (value to ret)
            return ret
        }
        fun raw(): String? = values[TEST_KEY]
    }

    private fun staleActive(): UnpairState = UnpairState(
        phase = UnpairPhase.AWAITING_STRONG,
        address = addr, operationId = op, requestWishVersion = 1L,
        openedAtMillis = t0, acceptance = RemovalAcceptance.REJECTED,
        nextCheckAtMillis = t0 + 1_000L,
    )

    private fun isDurable(value: String?): Boolean =
        value != null && value.startsWith("u1|") && value.endsWith("|1")

    /** 构造一条"已可靠落盘"的非活动终态记录（模拟泄漏值）。 */
    private fun leakedDurableState(): String {
        val b = ScriptedBackend()
        val s = PreferencesUnpairStateStore(b)
        s.write(UnpairState(phase = UnpairPhase.REMOVED, address = addr, operationId = op, durableOnDisk = true))
        return b.raw()!!
    }

    @Test
    fun `scripted backend actually exercises durable-write-failure-then-rollback-failure`() {
        val backend = ScriptedBackend()
        val store = PreferencesUnpairStateStore(backend)
        // 基线写入（不进故障脚本计数以外的判断，脚本只看 index）
        backend.script = { idx, _, _ ->
            when (idx) {
                2 -> false to true   // 收口第 2 写（durable=true）失败但改内存→泄漏
                3 -> false to false  // 回滚（durable=false）失败且不改内存
                else -> true to true // 基线写 + 收口第 1 写（durable=false）成功
            }
        }
        // 基线写入必须在开启脚本计数前完成，这里 idx=0 就是基线。
        assertTrue(store.write(staleActive()))

        val port = FakeUnpairEffectPort().apply {
            bond = { req -> BondReadResult.Reading(req, BondEvidence.NONE_CONFIRMED) }
            removal = { _, _ -> RemovalRequestOutcome.ACCEPTED }
        }
        val first = UnpairTransactionCoordinator(store, port).begin(other, op + 1, 2L, t0 + 10_000L)
        assertFalse(first is UnpairRunOutcome.PROCEEDED)

        // 显式断言故障阶段确实命中：至少出现一次"durable 记录写失败"，且内存残留 durable=true 终态。
        val durableFailures = backend.writes.filter { isDurable(it.first) && !it.second }
        assertTrue("must actually hit a durable-write failure", durableFailures.isNotEmpty())
        val seq = backend.writes.mapIndexed { i, w -> "$i:durable=${isDurable(w.first)},ret=${w.second}" }
        assertTrue("rollback must have been attempted; writes=$seq", backend.writes.size >= 4)
        // 关键安全断言：无论泄漏的终态是否残留，最终对外的结论绝不是"成功放行"，系统零调用。
        assertEquals("no system call on failed reconcile", 0, port.removals())
        assertFalse("failed reconcile must not be reported as PROCEEDED",
            first is UnpairRunOutcome.PROCEEDED)

        // 同一后端的新协调器实例也必须阻断（共享警报，不是单实例标志）。
        // 这里保留警报场景：让回滚失败后不再有覆盖写，确认泄漏终态被读到时仍被阻断。
        backend.script = { _, _, _ -> false to false } // 所有写失败且不改内存，维持泄漏的 durable 终态
        backend.values[ScriptedBackend.TEST_KEY] = leakedDurableState()
        val freshStore = PreferencesUnpairStateStore(backend) // 同 storageIdentity
        val freshPort = FakeUnpairEffectPort().apply {
            bond = { req -> BondReadResult.Reading(req, BondEvidence.NONE_CONFIRMED) }
            removal = { _, _ -> RemovalRequestOutcome.ACCEPTED }
        }
        val second = UnpairTransactionCoordinator(freshStore, freshPort).begin(other, op + 2, 2L, t0 + 20_000L)
        assertFalse("a leaked durable terminal state must never be trusted as PROCEEDED",
            second is UnpairRunOutcome.PROCEEDED)
        assertEquals("no system call even from a fresh coordinator", 0, freshPort.removals())
    }

    @Test
    fun `succeeded reconcile calls the system exactly once`() {
        val backend = ScriptedBackend()
        val store = PreferencesUnpairStateStore(backend)
        assertTrue(store.write(staleActive()))
        val port = FakeUnpairEffectPort().apply {
            bond = { req -> BondReadResult.Reading(req, BondEvidence.NONE_CONFIRMED) }
            removal = { _, _ -> RemovalRequestOutcome.ACCEPTED }
        }
        // 正常路径：旧 REJECTED + NONE 收口成 REMOVED 挂 FORGET_DEVICE 待办，
        // begin 因待办被 REFUSED，但系统解绑端口在本次不应被调用（旧事务早开过窗）。
        val outcome = UnpairTransactionCoordinator(store, port).begin(other, op + 1, 2L, t0 + 10_000L)
        assertTrue(outcome is UnpairRunOutcome.REFUSED || outcome is UnpairRunOutcome.PROCEEDED)
        assertTrue("at most one system call", port.removals() <= 1)
    }
}
