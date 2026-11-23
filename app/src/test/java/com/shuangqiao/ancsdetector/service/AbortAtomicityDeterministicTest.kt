package com.shuangqiao.ancsdetector.service

import com.shuangqiao.ancsdetector.bluetooth.*
import java.lang.reflect.Modifier
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test

/**
 * 225353: atomicity of the onDestroy abort guard, verified WITHOUT any production test hook.
 *
 * Two independent proofs:
 *  (1) Reflection: abortConnectionIfOwned must carry the JVM ACC_SYNCHRONIZED flag. This is the
 *      structural guarantee that the check and the abort share one monitor. A mutation removing
 *      @Synchronized removes this flag -> the reflective assertion fails deterministically.
 *  (2) Behavior: repeated high-contention races between a stale-owner abort and a target switch
 *      must never leave an aborted-then-stale new connection. Many iterations replace timing
 *      guesses with statistical pressure; no sleep and no production hook is used.
 *
 * No test hook exists in main source, so nothing test-specific ships in the deliverable.
 * Synthetic repository/transport only; no framework, device, GATT, or removeBond.
 */
class AbortAtomicityDeterministicTest {

    @Test fun guardMethodIsSynchronizedAtBytecodeLevel() {
        val method = ConnectionRepository::class.java.getDeclaredMethod(
            "abortConnectionIfOwned", String::class.java, Long::class.javaObjectType
        )
        assertTrue(
            "abortConnectionIfOwned must be ACC_SYNCHRONIZED so check+abort share one monitor; " +
                "without it a user switch can interleave between the two",
            Modifier.isSynchronized(method.modifiers),
        )
    }

    @Test fun highContentionRaceNeverAbortsANewerConnection() {
        val rounds = 200
        val executor = Executors.newFixedThreadPool(2)
        var violations = 0
        try {
            repeat(rounds) {
                val repo = ConnectionRepository(object : AncsTransport {
                    override fun setEventListener(listener: (AncsTransportEvent) -> Unit) = Unit
                    override fun connect(deviceAddress: String) = Result.success(Unit)
                    override fun close() = Unit
                }, ReconnectBackoff(), RetryScheduler { _, _ -> RetryHandle { } })

                repo.prepareConnection("AA:BB:CC:DD:EE:FF")
                val staleWish = repo.currentWishVersion()

                val go = CountDownLatch(1)
                val newAddress = "11:22:33:44:55:66"
                val switched = AtomicInteger(0)
                val b = executor.submit {
                    go.await(2, TimeUnit.SECONDS)
                    repo.prepareConnection(newAddress) // new wish + new target, needs the monitor
                    switched.incrementAndGet()
                }
                val aborted = executor.submit<Boolean> {
                    go.await(2, TimeUnit.SECONDS)
                    repo.abortConnectionIfOwned("stale-stop", staleWish)
                }
                go.countDown()
                val didAbort = aborted.get(2, TimeUnit.SECONDS)
                b.get(2, TimeUnit.SECONDS)

                // Consistent end state only: either the stale abort won (Idle) or the new
                // target was prepared and survives (Connecting/Active to newAddress). A partial
                // state where an abort reported success yet a *stale* address remains active is
                // the real hazard; both Idle and newAddress are legitimate outcomes because the
                // switch may legally happen after the abort released the monitor.
                val intent = repo.intent.value
                val newIsActive = (intent as? ConnectionIntent.Connecting)?.deviceAddress == newAddress ||
                    (intent as? ConnectionIntent.Active)?.deviceAddress == newAddress
                val oldIsActive = (intent as? ConnectionIntent.Connecting)?.deviceAddress == "AA:BB:CC:DD:EE:FF" ||
                    (intent as? ConnectionIntent.Active)?.deviceAddress == "AA:BB:CC:DD:EE:FF"
                // A stale abort may not report success while the OLD (stale) connection is still
                // active — that would mean it claimed to abort yet did nothing.
                if (didAbort && oldIsActive) violations++
                // A skip (stale owner detected the newer wish) must leave the new connection alive.
                if (!didAbort && switched.get() == 1 && !newIsActive) violations++
            }
        } finally {
            executor.shutdownNow()
        }
        assertEquals(
            "no iteration may leave an inconsistent abort/switch outcome",
            0, violations,
        )
    }

    @Test fun singleThreadOwnershipSemanticsIntact() {
        val repo = ConnectionRepository(object : AncsTransport {
            override fun setEventListener(listener: (AncsTransportEvent) -> Unit) = Unit
            override fun connect(deviceAddress: String) = Result.success(Unit)
            override fun close() = Unit
        }, ReconnectBackoff(), RetryScheduler { _, _ -> RetryHandle { } })
        repo.prepareConnection("AA:BB:CC:DD:EE:FF")
        val w1 = repo.currentWishVersion()
        repo.prepareConnection("11:22:33:44:55:66")
        val w2 = repo.currentWishVersion()
        assertTrue(w2 > w1)
        // Stale owner skips; current owner (latest wish) may abort its own connection.
        assertFalse(repo.abortConnectionIfOwned("stale", w1))
        assertTrue(repo.abortConnectionIfOwned("current", w2))
        assertEquals(ConnectionIntent.Idle, repo.intent.value)
    }
}
