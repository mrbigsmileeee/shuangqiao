package com.shuangqiao.ancsdetector.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

/**
 * 缺陷 B 责任保留的补充覆盖（任务 2026-11-18-181443）。
 *
 * 覆盖：多设备并发、跨实例读取身份隔离、旧实例迟到读回执、真实解绑零调用。
 * 全部经强制假端口，真实 removeBond 零调用。
 */
class DefectBResponsibilityTest {
    private val addr = "AA:BB:CC:DD:EE:FF"
    private val other = "11:22:33:44:55:66"
    private val op = 7L
    private val t0 = 1_700_000_000_000L

    private fun staleActive(
        address: String = addr,
        acceptance: RemovalAcceptance = RemovalAcceptance.IN_FLIGHT,
    ): UnpairState = UnpairState(
        phase = UnpairPhase.AWAITING_STRONG,
        address = address,
        operationId = op,
        requestWishVersion = 1L,
        openedAtMillis = t0,
        acceptance = acceptance,
        awaitingSinceMillis = t0,
        nextCheckAtMillis = t0 + 1_000L,
    )

    @Test
    fun `old instance late reading cannot reconcile a transaction in a new instance`() {
        val h = IsolatedUnpairHarness()
        assertTrue(h.store().write(staleActive(acceptance = RemovalAcceptance.REJECTED)))
        // 假端口故意返回一个"旧实例"身份的读数——新实例必须拒绝它。
        h.fakePort.bond = { req ->
            BondReadResult.Reading(
                request = req.copy(instanceId = "OLD_INSTANCE", requestId = 999L),
                evidence = BondEvidence.NONE_CONFIRMED,
                serviceAvailable = true,
            )
        }
        val outcome = h.coordinator().begin(other, op + 1, 2L, t0 + 10_000L)
        assertFalse(outcome is UnpairRunOutcome.PROCEEDED)
        assertEquals(0, h.fakePort.removals())
    }

    @Test
    fun `different coordinator instances use different reconcile instanceIds`() {
        val seen = mutableListOf<String>()
        val port = FakeUnpairEffectPort().apply {
            bond = { req ->
                seen += req.instanceId
                BondReadResult.Reading(req, BondEvidence.BONDED_CONFIRMED)
            }
        }
        val backend = FailingStringPreferences()
        val store = PreferencesUnpairStateStore(backend)
        store.write(staleActive())
        val c1 = UnpairTransactionCoordinator(store, port)
        val c2 = UnpairTransactionCoordinator(store, port)
        c1.begin(other, op + 1, 2L, t0 + 10_000L)
        // 重排期限让第二个实例也触发收口
        store.write(store.read().stateOrNull!!.copy(nextCheckAtMillis = t0 + 20_000L))
        c2.begin(other, op + 2, 2L, t0 + 30_000L)

        assertTrue("a read happened in both instances", seen.size >= 2)
        assertFalse("two coordinator instances must not share an instanceId", seen[0] == seen[1])
    }

    @Test
    fun `concurrent begins on shared store never double-call the real port`() {
        val h = IsolatedUnpairHarness()
        // 空存储：两个并发 begin 争一个事务槽。
        val threads = 8
        val latch = CountDownLatch(threads)
        val errors = AtomicInteger(0)
        val store = h.store()
        val portRef = h.fakePort
        val threadsList = (1..threads).map { idx ->
            Thread {
                try {
                    UnpairTransactionCoordinator(store, portRef)
                        .begin("DEV:$idx", op + idx, 1L, t0 + idx)
                } catch (e: Exception) {
                    errors.incrementAndGet()
                } finally {
                    latch.countDown()
                }
            }
        }
        threadsList.forEach { it.start() }
        latch.await()
        assertEquals(0, errors.get())
        assertTrue("port must be called at most once under concurrency", portRef.removals() <= 1)
    }

    @Test
    fun `reconcile never auto-calls removal for a brand new target`() {
        val h = IsolatedUnpairHarness()
        assertTrue(h.store().write(staleActive(acceptance = RemovalAcceptance.REJECTED)))
        h.fakePort.bond = { req -> BondReadResult.Reading(req, BondEvidence.NONE_CONFIRMED) }
        h.fakePort.removal = { _, _ -> RemovalRequestOutcome.ACCEPTED }

        // 只有旧目标地址允许被读；任何对新目标的 removal 都是非预期副作用。
        h.coordinator().begin(other, op + 1, 2L, t0 + 10_000L)
        assertEquals("no new-target removal may be auto-triggered by reconciliation",
            0, h.fakePort.calls.count { it.startsWith("removal:$other") })
    }
}
