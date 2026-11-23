package com.shuangqiao.ancsdetector.device

import com.shuangqiao.ancsdetector.bluetooth.*
import org.junit.Assert.*
import org.junit.Test

/**
 * 233521 part 1: does a user with NO remembered device, or a null-memory unconfirmed forget,
 * have a clear actionable exit (not an infinite stall)?
 *
 * Uses a REAL UnpairDriver whose contextProvider derives rememberedAddress from the real
 * PreferencesLastDeviceStore, plus a split memory/disk backend. No hardcoded context.
 *
 * EVIDENCE BOUNDARY: split backend is a deterministic fake; real disk faults and real device
 * behavior are not verified here.
 */
class UnconfirmedExitTest {
    private val addrA = "AA:BB:CC:DD:EE:FF"
    private val op = 7L
    private val t0 = 1_700_000_000_000L
    private val factory = BondReadRequestFactory { ticket, now ->
        BondReadRequest(ticket.address, ticket.operationId, ticket.wishVersion, now, 1L, "exit-test")
    }

    private class Split {
        var disk: String? = null
        var memory: String? = null
        fun prefs() = object : StringPreferences {
            override val storageIdentity: Any get() = this@Split
            override fun getString(key: String): String? = if (key == "last_device_address") memory else null
            override fun putString(key: String, value: String?) { if (key == "last_device_address") memory = value }
            override fun remove(vararg keys: String) { if ("last_device_address" in keys) { memory = null; disk = null } }
        }
        fun rebuildFromDisk() { memory = disk }
    }

    private class Rig {
        val split = Split()
        val port = FakeUnpairEffectPort()
        val deviceStore = PreferencesLastDeviceStore(split.prefs())
        fun store() = PreferencesUnpairStateStore(FailingStringPreferences())
        fun driver(store: UnpairStateStore, rf: BondReadRequestFactory, active: () -> String? = { null }, wish: () -> Long = { 1L }, paused: () -> Boolean = { false }) =
            UnpairDriver(
                coordinator = UnpairTransactionCoordinator(store, port),
                port = port,
                store = store,
                contextProvider = { UnpairTargetContext(active(), deviceStore.read()?.address, wish(), paused()) },
                requestFactory = rf,
                nowProvider = { 1_700_000_010_000L },
            )
    }

    private fun removedForget() = UnpairState(
        phase = UnpairPhase.REMOVED, address = addrA, operationId = op,
        requestWishVersion = 1L, openedAtMillis = t0, acceptance = RemovalAcceptance.REJECTED,
        deferred = DeferredEffect(PendingEffect.FORGET_DEVICE, op, addrA, 1L, EffectGuard.TARGET_STILL_UNBONDED),
        durableOnDisk = true,
    )

    @Test fun userWhoNeverRememberedAnyDeviceIsNotBlocked() {
        val r = Rig()
        // No remembered device at all, no prior transaction -> brand-new user.
        r.port.bond = { req -> BondReadResult.Reading(req, BondEvidence.NONE_CONFIRMED) }
        r.port.removal = { _, _ -> RemovalRequestOutcome.ACCEPTED }
        val result = r.driver(r.store(), factory).run(addrA, op + 1, 1L)
        assertFalse("a user with no remembered device must not be blocked", result.blocked)
        assertTrue("must reach a settled outcome",
            result.outcome is UnpairRunOutcome.PROCEEDED || result.outcome is UnpairRunOutcome.SUBMISSION_UNKNOWN)
    }

    @Test fun nullMemoryUnconfirmedForgetHasClearRefusedExitNotInfiniteLoop() {
        val r = Rig()
        val store = r.store()
        assertTrue(store.write(removedForget()))
        // Simulate leaked clear: memory null, but no remembered device in this process.
        r.split.memory = null
        r.port.bond = { req -> BondReadResult.Reading(req, BondEvidence.NONE_CONFIRMED) }
        val result = r.driver(store, factory).run(addrA, op + 1, 1L)

        // Current behavior: guard sees null memory -> INCONCLUSIVE -> drain returns GUARD_BLOCKED
        // -> driver returns REFUSED. This is a CLEAR, ACTIONABLE exit (bounded by maxSteps=16),
        // not an infinite loop. Assert the exit is a terminal refused outcome and the responsibility
        // is retained, so a later storage recovery can still clear it.
        assertTrue("must terminate with a refused outcome, not stall",
            result.outcome is UnpairRunOutcome.REFUSED)
        assertTrue("blocked flag set so UI can act", result.blocked)
        val deferred = store.read().stateOrNull!!.deferred
        assertEquals("unconfirmed responsibility retained for later exit", PendingEffect.FORGET_DEVICE, deferred.effect)
    }

    @Test fun afterStorageRecoversUnconfirmedForgetCanComplete() {
        val r = Rig()
        val store = r.store()
        assertTrue(store.write(removedForget()))
        r.split.memory = null // leaked
        r.driver(store, factory).run(addrA, op + 1, 1L) // refused, retained

        // Storage recovers: remembered device is back (non-null, same address).
        r.split.rebuildFromDisk() // disk still A in a real leak; here we simulate recovery to A
        r.split.memory = addrA
        r.port.forget = { _, _, _ -> ForgetOutcome.FORGOTTEN }
        r.port.bond = { req -> BondReadResult.Reading(req, BondEvidence.NONE_CONFIRMED) }
        val result = r.driver(store, factory).run(addrA, op + 1, 1L)
        assertFalse("after recovery the user must be able to proceed", result.blocked)
        assertTrue("must reach a settled outcome",
            result.outcome is UnpairRunOutcome.PROCEEDED || result.outcome is UnpairRunOutcome.SUBMISSION_UNKNOWN)
    }
}
