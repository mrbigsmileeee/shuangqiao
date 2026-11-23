package com.shuangqiao.ancsdetector.device

import org.junit.Assert.*
import org.junit.Test

class CodexUnpairDriverRegressionTest {
    private val target = "AA:BB:CC:DD:EE:FF"
    private val now = 1_700_000_000_000L
    private val factory = BondReadRequestFactory.production("test-instance")

    private fun driver(h: IsolatedUnpairHarness, paused: Boolean = false) = UnpairDriver(
        coordinator = h.coordinator(), port = h.fakePort, store = h.store(),
        contextProvider = { UnpairTargetContext(target, target, 1L, paused) },
        requestFactory = factory, nowProvider = { now },
    )

    @Test fun `empty store allows exactly one explicitly requested removal`() {
        val h = IsolatedUnpairHarness()
        h.fakePort.removal = { _, _ -> RemovalRequestOutcome.ACCEPTED }
        h.fakePort.bond = { req -> BondReadResult.Reading(req, BondEvidence.BONDED_CONFIRMED) }
        val result = driver(h).run(target, 42, 1)
        assertTrue(result.outcome is UnpairRunOutcome.PROCEEDED)
        assertEquals(1, h.fakePort.removals())
    }

    @Test fun `unknown submission is never rewritten to proceeded`() {
        val h = IsolatedUnpairHarness()
        h.fakePort.removal = { _, _ -> RemovalRequestOutcome.UNKNOWN }
        h.fakePort.bond = { req -> BondReadResult.Reading(req, BondEvidence.BONDED_CONFIRMED) }
        val result = driver(h).run(target, 42, 1)
        assertTrue("unknown must remain unknown", result.outcome is UnpairRunOutcome.SUBMISSION_UNKNOWN)
        assertEquals(1, h.fakePort.removals())
    }

    @Test fun `user pause does not prevent guarded cleanup of a removed device`() {
        val h = IsolatedUnpairHarness()
        val state = UnpairState(
            phase = UnpairPhase.REMOVED, address = target, operationId = 42,
            requestWishVersion = 1, durableOnDisk = true,
            deferred = DeferredEffect(PendingEffect.FORGET_DEVICE, 42, target, 1, EffectGuard.TARGET_STILL_UNBONDED),
        )
        assertTrue(h.store().write(state))
        h.fakePort.bond = { req -> BondReadResult.Reading(req, BondEvidence.NONE_CONFIRMED) }
        h.fakePort.forget = { _, _, _ -> ForgetOutcome.FORGOTTEN }
        val result = h.coordinator().drainPendings(
            { UnpairTargetContext(null, target, 1, true) }, factory, now,
        )
        assertEquals(UnpairEffectStatus.DONE, result.status)
        assertEquals(1, h.fakePort.forgets())
    }

    @Test fun `a superseded old cleanup does not clear the new device or block its explicit removal`() {
        val h = IsolatedUnpairHarness()
        assertTrue(h.store().write(UnpairState(
            phase = UnpairPhase.REMOVED, address = target, operationId = 41,
            requestWishVersion = 1, durableOnDisk = true,
            deferred = DeferredEffect(PendingEffect.FORGET_DEVICE, 41, target, 1, EffectGuard.TARGET_STILL_UNBONDED),
        )))
        val newTarget = "11:22:33:44:55:66"
        h.fakePort.bond = { req -> BondReadResult.Reading(req,
            if (req.address == target) BondEvidence.NONE_CONFIRMED else BondEvidence.BONDED_CONFIRMED) }
        h.fakePort.removal = { _, _ -> RemovalRequestOutcome.ACCEPTED }
        val driver = UnpairDriver(h.coordinator(), h.fakePort, h.store(),
            { UnpairTargetContext(newTarget, newTarget, 2, false) }, factory, { now })
        val result = driver.run(newTarget, 42, 2)
        assertTrue(result.outcome is UnpairRunOutcome.PROCEEDED)
        assertEquals(0, h.fakePort.forgets())
        assertEquals(1, h.fakePort.removals())
    }

    @Test fun `old active unpaired target is settled before the new request is submitted once`() {
        val h = IsolatedUnpairHarness()
        assertTrue(h.store().write(UnpairState(
            phase = UnpairPhase.NEEDS_USER, address = target, operationId = 41,
            requestWishVersion = 1, openedAtMillis = now - 1000,
            acceptance = RemovalAcceptance.IN_FLIGHT, durableOnDisk = true,
        )))
        val newTarget = "11:22:33:44:55:66"
        h.fakePort.bond = { req -> BondReadResult.Reading(req,
            if (req.address == target) BondEvidence.NONE_CONFIRMED else BondEvidence.BONDED_CONFIRMED) }
        h.fakePort.forget = { _, _, _ -> ForgetOutcome.FORGOTTEN }
        h.fakePort.removal = { _, _ -> RemovalRequestOutcome.ACCEPTED }
        val result = driver(h).run(newTarget, 42, 1)
        assertTrue(result.outcome is UnpairRunOutcome.PROCEEDED)
        assertEquals(1, h.fakePort.forgets())
        assertEquals(1, h.fakePort.removals())
    }

    @Test fun `shared storage alarm blocks rechecking until durable state is recovered`() {
        val h = IsolatedUnpairHarness()
        assertTrue(h.store().write(UnpairState(
            phase = UnpairPhase.AWAITING_STRONG, address = target, operationId = 41,
            requestWishVersion = 1, openedAtMillis = now - 1000,
            acceptance = RemovalAcceptance.IN_FLIGHT, durableOnDisk = true,
        )))
        val identity = h.store().storageIdentity
        UnpairReconcileAlarms.mark(identity)
        try {
            val result = driver(h).run(target, 42, 1)
            assertTrue(result.outcome is UnpairRunOutcome.UNREADABLE_STATE)
            assertEquals(0, h.fakePort.calls.count { it.startsWith("read:") })
            assertEquals(0, h.fakePort.removals())
        } finally {
            UnpairReconcileAlarms.clear(identity)
        }
    }

    @Test fun `effect guard rejects a sample taken before the current request`() {
        val ticket = EffectTicket(42, PendingEffect.FORGET_DEVICE, target, 1)
        val request = BondReadRequest(target, 42, 1, now, 9, "current")
        val oldReading = BondReading(BondEvidence.NONE_CONFIRMED, target, 42, 1,
            now - 1, true, 9, "current")
        val result = UnpairGuardEvaluator.evaluate(
            EffectGuard.TARGET_STILL_UNBONDED, ticket, oldReading,
            UnpairTargetContext(target, target, 1, false), request,
        )
        assertEquals(GuardOutcome.INCONCLUSIVE, result)
    }

    @Test fun `paused reconnect has no bond reads or side effects`() {
        val h = IsolatedUnpairHarness()
        assertTrue(h.store().write(UnpairState(
            phase = UnpairPhase.BONDED, address = target, operationId = 42,
            requestWishVersion = 1, debt = true, debtWishVersion = 1, durableOnDisk = true,
            deferred = DeferredEffect(PendingEffect.RESTORE_DEBT, 42, target, 1, EffectGuard.TARGET_STILL_CURRENT),
        )))
        val result = h.coordinator().drainPendings(
            { UnpairTargetContext(null, target, 1, true) }, factory, now,
        )
        assertTrue(result.heldByUser)
        assertEquals(0, h.fakePort.calls.count { it.startsWith("read:") })
        assertEquals(0, h.fakePort.restores())
        assertEquals(0, h.fakePort.forgets())
    }

    @Test fun `separate read factories in one process never reuse a request identity`() {
        val ticket = EffectTicket(42, PendingEffect.FORGET_DEVICE, target, 1)
        val first = BondReadRequestFactory.production("same-process").create(ticket, now)
        val second = BondReadRequestFactory.production("same-process").create(ticket, now + 1)
        assertFalse("a later factory must not reuse the old instance and request id",
            first.instanceId == second.instanceId && first.requestId == second.requestId)
    }

    @Test fun `failed settlement cannot leak a pending effect into another driver or restart`() {
        class FaultyPrefs : StringPreferences {
            val disk = mutableMapOf<String, String?>()
            val memory = mutableMapOf<String, String?>()
            var armed = false
            var attempt = 0
            override val storageIdentity: Any get() = this
            override fun getString(key: String) = memory[key]
            override fun putString(key: String, value: String?) { memory[key] = value }
            override fun remove(vararg keys: String) { keys.forEach { memory.remove(it); disk.remove(it) } }
            override fun putStringBlocking(key: String, value: String?): Boolean {
                if (!armed) { memory[key] = value; disk[key] = value; return true }
                return when (++attempt) {
                    1 -> { memory[key] = value; disk[key] = value; true }
                    2 -> { memory[key] = value; false }
                    else -> false
                }
            }
            fun restart() { memory.clear(); memory.putAll(disk) }
        }
        val prefs = FaultyPrefs()
        val store = PreferencesUnpairStateStore(prefs)
        assertTrue(store.write(UnpairState(
            phase = UnpairPhase.AWAITING_STRONG, address = target, operationId = 41,
            requestWishVersion = 1, openedAtMillis = now - 5000,
            nextCheckAtMillis = now - 1000, acceptance = RemovalAcceptance.REJECTED,
            durableOnDisk = true,
        )))
        val port = FakeUnpairEffectPort()
        port.bond = { req -> BondReadResult.Reading(req, BondEvidence.NONE_CONFIRMED) }
        port.forget = { _, _, _ -> ForgetOutcome.FORGOTTEN }
        port.removal = { _, _ -> RemovalRequestOutcome.ACCEPTED }
        prefs.armed = true
        val first = UnpairTransactionCoordinator(store, port).begin("11:22:33:44:55:66", 42, 1, now)
        assertTrue(first is UnpairRunOutcome.REFUSED)
        assertTrue("both the durable write and rollback must actually fail", prefs.attempt >= 4)
        val leaked = store.read().stateOrNull!!
        assertTrue("failed durable write must really have leaked", leaked.durableOnDisk && leaked.hasPendingEffect)
        try {
            val other = UnpairDriver(UnpairTransactionCoordinator(store, port), port, store,
                { UnpairTargetContext(target, target, 1, false) }, factory, { now })
            assertTrue(other.run("11:22:33:44:55:66", 43, 1).outcome is UnpairRunOutcome.UNREADABLE_STATE)
            assertEquals(0, port.forgets())
            assertEquals(0, port.removals())
        } finally {
            // Simulate a new process: the in-process alarm and memory cache disappear.
            UnpairReconcileAlarms.clear(prefs.storageIdentity)
        }
        prefs.armed = false
        prefs.restart()
        val recovered = store.read().stateOrNull!!
        assertFalse("the staged disk record was not confirmed", recovered.durableOnDisk)
        val rebuilt = UnpairDriver(UnpairTransactionCoordinator(store, port), port, store,
            { UnpairTargetContext(target, target, 1, false) }, factory, { now })
        assertFalse(rebuilt.run("11:22:33:44:55:66", 44, 1).outcome is UnpairRunOutcome.PROCEEDED)
        assertEquals(0, port.forgets())
        assertEquals(0, port.removals())
    }

    @Test fun `user switching target during guard read never clears the old or new device`() {
        val h = IsolatedUnpairHarness()
        assertTrue(h.store().write(UnpairState(
            phase = UnpairPhase.REMOVED, address = target, operationId = 41,
            requestWishVersion = 1, durableOnDisk = true,
            deferred = DeferredEffect(PendingEffect.FORGET_DEVICE, 41, target, 1, EffectGuard.TARGET_STILL_UNBONDED),
        )))
        val newTarget = "11:22:33:44:55:66"
        var context = UnpairTargetContext(target, target, 1, false)
        h.fakePort.bond = { req ->
            context = UnpairTargetContext(newTarget, newTarget, 2, false)
            BondReadResult.Reading(req, BondEvidence.NONE_CONFIRMED)
        }
        h.fakePort.forget = { _, _, _ -> ForgetOutcome.FORGOTTEN }
        val result = h.coordinator().drainPendings({ context }, factory, now)
        assertFalse(result.executed)
        assertEquals("a stale context must never call forget", 0, h.fakePort.forgets())
        assertTrue(h.store().read().stateOrNull!!.hasPendingEffect)
    }

    @Test fun `forget skipped for a different remembered device safely retires old cleanup`() {
        val h = IsolatedUnpairHarness()
        val old = "11:22:33:44:55:66"
        val new = "22:33:44:55:66:77"
        assertTrue(h.store().write(UnpairState(
            phase = UnpairPhase.REMOVED, address = old, operationId = 41,
            requestWishVersion = 1, durableOnDisk = true,
            deferred = DeferredEffect(PendingEffect.FORGET_DEVICE, 41, old, 1, EffectGuard.TARGET_STILL_UNBONDED),
        )))
        h.fakePort.bond = { req -> BondReadResult.Reading(req,
            if (req.address == old) BondEvidence.NONE_CONFIRMED else BondEvidence.BONDED_CONFIRMED) }
        h.fakePort.forget = { _, _, _ -> ForgetOutcome.SKIPPED_TARGET_CHANGED }
        h.fakePort.removal = { _, _ -> RemovalRequestOutcome.ACCEPTED }
        val result = driver(h).run(new, 42, 1)
        assertTrue("a safe skip must not block a new explicit request", result.outcome is UnpairRunOutcome.PROCEEDED)
        assertEquals(1, h.fakePort.forgets())
        assertEquals(1, h.fakePort.removals())
    }
}