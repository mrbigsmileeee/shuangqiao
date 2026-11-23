package com.shuangqiao.ancsdetector.device

import com.shuangqiao.ancsdetector.bluetooth.*
import org.junit.Assert.*
import org.junit.Test

/**
 * 002335 part 1: the safelySkippedForget branch must not retire the old device's cleanup
 * obligation when the "new target B" is only in memory (save commit=false, disk still A).
 * Otherwise a process rebuild resurrects A after its FORGET_DEVICE debt was retired.
 *
 * Real coordinator + dynamic contextProvider + REAL ProductionUnpairPort delegation +
 * split memory/disk backend. The B save is injected to happen AFTER the guard read A but
 * BEFORE the port runs, reproducing the exact interleaving Codex described.
 *
 * EVIDENCE BOUNDARY: split backend is a deterministic fake; disk state is a fake assumption,
 * not an Android guarantee. Real disk faults / real device are not verified.
 */
class SkippedForgetDurableTest {
    private val addrA = "AA:BB:CC:DD:EE:FF"
    private val addrB = "11:22:33:44:55:66"
    private val op = 7L
    private val t0 = 1_700_000_000_000L
    private val factory = BondReadRequestFactory { ticket, now ->
        BondReadRequest(ticket.address, ticket.operationId, ticket.wishVersion, now, 1L, "skipped-durable")
    }

    private class Split {
        var disk: String? = addrAConst
        var memory: String? = addrAConst
        var durableSave = false
        fun prefs() = object : StringPreferences {
            override val storageIdentity: Any get() = this@Split
            override fun getString(key: String): String? = if (key == "last_device_address") memory else null
            override fun putString(key: String, value: String?) { if (key == "last_device_address") memory = value }
            override fun putStringBlocking(key: String, value: String?): Boolean {
                if (key == "last_device_address") {
                    memory = value
                    if (durableSave) disk = value
                    return durableSave
                }
                return true
            }
            override fun remove(vararg keys: String) { if ("last_device_address" in keys) { memory = null; disk = null } }
            override fun removeBlocking(vararg keys: String): Boolean {
                if ("last_device_address" in keys) { memory = null; return false }
                return true
            }
        }
        fun rebuildFromDisk() { memory = disk }
        companion object { const val addrAConst = "AA:BB:CC:DD:EE:FF" }
    }

    private class Rig {
        val split = Split()
        val repo = ConnectionRepository(object : AncsTransport {
            override fun setEventListener(listener: (AncsTransportEvent) -> Unit) = Unit
            override fun connect(deviceAddress: String) = Result.success(Unit)
            override fun close() = Unit
        }, ReconnectBackoff(), RetryScheduler { _, _ -> RetryHandle { } })
        val deviceStore = PreferencesLastDeviceStore(split.prefs())
        val port = ProductionUnpairPort(null, repo, deviceStore) { }
        val harness = IsolatedUnpairHarness()
        val stateBackend = FailingStringPreferences()
        fun store() = PreferencesUnpairStateStore(stateBackend)
        /** Dynamic context: freshly reads memory and durable flag each call. */
        fun context(active: String?, wish: Long, paused: Boolean = false) =
            UnpairTargetContext(active, deviceStore.read()?.address, wish, paused,
                rememberedAddressDurable = deviceStore.rememberedAddressDurable)
    }

    private fun removedForget() = UnpairState(
        phase = UnpairPhase.REMOVED, address = addrA, operationId = op,
        requestWishVersion = 1L, openedAtMillis = t0, acceptance = RemovalAcceptance.REJECTED,
        deferred = DeferredEffect(PendingEffect.FORGET_DEVICE, op, addrA, 1L, EffectGuard.TARGET_STILL_UNBONDED),
        durableOnDisk = true,
    )

    @Test fun unconfirmedBSaveMustNotRetireOldAThroughSkippedForget() {
        val r = Rig()
        val store = r.store()
        assertTrue(store.write(removedForget()))
        // Guard context at drain time: memory still A (old device), wish unchanged.
        r.harness.fakePort.bond = { req -> BondReadResult.Reading(req, BondEvidence.NONE_CONFIRMED) }
        // Inject the interleaving: right before the port runs, B is saved to MEMORY only
        // (commit=false -> disk still A, durable=false). The port then sees B and skips.
        var injected = false
        r.harness.fakePort.forget = { a, oid, wish ->
            if (!injected) {
                injected = true
                r.deviceStore.save(SavedDevice(addrB, "NewPhone")) // durableSave=false => memory B, disk A
            }
            r.port.forgetDevice(a, oid, wish) // sees memory B -> SKIPPED_TARGET_CHANGED
        }
        val coord = r.harness.coordinatorOver(store)

        // Context snapshot at guard time is A; after the port injected B, latest reads B.
        val guardCtxA = UnpairTargetContext(null, addrA, 1L, false)
        val result = coord.drainPendings({ if (injected) r.context(null, 1L) else guardCtxA }, factory, t0 + 10_000L)

        // Simulated process rebuild: disk still A -> A resurrects.
        r.split.rebuildFromDisk()
        assertEquals("disk still holds A", addrA, r.deviceStore.read()?.address)

        val deferred = store.read().stateOrNull!!.deferred
        val skippedDetail = "status=${result.status} resolvedByGuard=${result.resolvedByGuard} " +
            "executed=${result.executed} injected=$injected durable=${r.deviceStore.rememberedAddressDurable} " +
            "memory=${r.deviceStore.read()?.address} deferred=$deferred"
        assertTrue("safelySkippedForget must NOT retire A's obligation while B is in memory but not durably saved. $skippedDetail",
            deferred != null && deferred.effect == PendingEffect.FORGET_DEVICE)
    }

    @Test fun durableBSaveMayRetireOldA() {
        val r = Rig()
        val store = r.store()
        assertTrue(store.write(removedForget()))
        r.split.durableSave = true // B save will commit to disk too
        r.harness.fakePort.bond = { req -> BondReadResult.Reading(req, BondEvidence.NONE_CONFIRMED) }
        var injected = false
        r.harness.fakePort.forget = { a, oid, wish ->
            if (!injected) { injected = true; r.deviceStore.save(SavedDevice(addrB, "NewPhone")) }
            r.port.forgetDevice(a, oid, wish)
        }
        val coord = r.harness.coordinatorOver(store)
        val guardCtxA = UnpairTargetContext(null, addrA, 1L, false)
        val result = coord.drainPendings({ if (injected) r.context(null, 1L) else guardCtxA }, factory, t0 + 10_000L)

        r.split.rebuildFromDisk()
        assertEquals("B survives rebuild", addrB, r.deviceStore.read()?.address)
        val deferred = store.read().stateOrNull!!.deferred
        assertTrue("durably saved B may retire A's obligation",
            result.resolvedByGuard && (deferred == null || deferred.effect == PendingEffect.NONE))
    }
}
