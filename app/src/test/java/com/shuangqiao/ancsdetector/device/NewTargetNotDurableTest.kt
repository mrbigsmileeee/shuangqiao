package com.shuangqiao.ancsdetector.device

import com.shuangqiao.ancsdetector.bluetooth.*
import org.junit.Assert.*
import org.junit.Test

/**
 * 233521 part 2: a NEW target visible only in memory (not durably saved) must not be treated
 * as proof that the old cleanup obligation is safe to retire. Device-memory save uses apply()
 * with no receipt, so "memory says B, disk may still say A" is a real ambiguous state.
 *
 * EVIDENCE BOUNDARY: split backend is a deterministic fake; its disk state is a fake assumption,
 * not an Android guarantee. Real disk faults / real device are not verified.
 */
class NewTargetNotDurableTest {
    private val addrA = "AA:BB:CC:DD:EE:FF"
    private val addrB = "11:22:33:44:55:66"
    private val op = 7L
    private val t0 = 1_700_000_000_000L
    private val factory = BondReadRequestFactory { ticket, now ->
        BondReadRequest(ticket.address, ticket.operationId, ticket.wishVersion, now, 1L, "new-target")
    }

    /** Memory/disk split. putString (apply semantics) changes ONLY memory, never disk. */
    private class Split {
        var disk: String? = addrADefault
        var memory: String? = addrADefault
        var saveCalls = 0
        /** When true, putStringBlocking writes disk too and reports success (durable save). */
        var durableSave = false
        fun prefs() = object : StringPreferences {
            override val storageIdentity: Any get() = this@Split
            override fun getString(key: String): String? = if (key == "last_device_address") memory else null
            override fun putString(key: String, value: String?) {
                if (key == "last_device_address") { memory = value; saveCalls++ }
            }
            /** apply-style save (default): memory only, no disk, false. Or durable when durableSave. */
            override fun putStringBlocking(key: String, value: String?): Boolean {
                if (key == "last_device_address") {
                    memory = value; saveCalls++
                    if (durableSave) disk = value
                    return durableSave
                }
                return true
            }
            override fun remove(vararg keys: String) { if ("last_device_address" in keys) { memory = null; disk = null } }
            override fun removeBlocking(vararg keys: String): Boolean {
                if ("last_device_address" in keys) { memory = null /* disk untouched: unconfirmed */ ; return false }
                return true
            }
        }
        fun rebuildFromDisk() { memory = disk }
        companion object { const val addrADefault = "AA:BB:CC:DD:EE:FF" }
    }

    private class Rig {
        val split = Split()
        val port = FakeUnpairEffectPort()
        val deviceStore = PreferencesLastDeviceStore(split.prefs())
        val stateBackend = FailingStringPreferences()
        fun store() = PreferencesUnpairStateStore(stateBackend)
        fun coordinator(store: UnpairStateStore) = UnpairTransactionCoordinator(store, port)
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

    @Test fun memoryOnlyNewTargetMustNotRetireOldObligationBeforeDurableSave() {
        val r = Rig()
        val store = r.store()
        assertTrue(store.write(removedForget()))
        // Old cleanup unconfirmed: memory null (leaked clear), disk still A.
        r.split.memory = null
        r.port.forget = { _, _, _ -> ForgetOutcome.FAILED }
        r.port.bond = { req -> BondReadResult.Reading(req, BondEvidence.NONE_CONFIRMED) }
        r.coordinator(store).drainPendings({ r.context(null, 1L) }, factory, t0 + 10_000L)

        // Now device memory "selects B" but only in memory (apply, no durable receipt). Disk still A.
        r.deviceStore.save(SavedDevice(addrB, "NewPhone"))
        assertEquals("B is only in memory", addrB, r.deviceStore.read()?.address)
        assertEquals("disk still holds A (B not durable)", addrA, r.split.disk)

        // Advance wish so the guard would otherwise call this a genuine supersede.
        val second = r.coordinator(store).drainPendings({ r.context(addrB, 2L) }, factory, t0 + 20_000L)

        // Simulated process rebuild: memory is reloaded from disk -> old A comes back.
        r.split.rebuildFromDisk()
        val afterRebuild = r.deviceStore.read()?.address
        assertEquals("disk still holds A after rebuild", addrA, afterRebuild)

        val deferred = store.read().stateOrNull!!.deferred
        assertTrue(
            "must NOT retire the old FORGET_DEVICE obligation while B is not durably saved and " +
                "A can reappear after rebuild. status=${second.status}, deferred=$deferred",
            deferred != null && deferred.effect == PendingEffect.FORGET_DEVICE,
        )
    }

    @Test fun durablySavedNewTargetMayRetireOldObligation() {
        val r = Rig()
        val store = r.store()
        assertTrue(store.write(removedForget()))
        r.split.memory = null
        r.port.forget = { _, _, _ -> ForgetOutcome.FAILED }
        r.port.bond = { req -> BondReadResult.Reading(req, BondEvidence.NONE_CONFIRMED) }
        r.coordinator(store).drainPendings({ r.context(null, 1L) }, factory, t0 + 10_000L)

        // B is saved durably (commit receipt): memory AND disk both become B, durable=true.
        r.split.durableSave = true
        r.deviceStore.save(SavedDevice(addrB, "NewPhone"))
        assertEquals(addrB, r.split.disk)
        assertTrue(r.deviceStore.rememberedAddressDurable)
        val second = r.coordinator(store).drainPendings({ r.context(addrB, 2L) }, factory, t0 + 20_000L)
        r.split.rebuildFromDisk()
        assertEquals("B survives rebuild", addrB, r.deviceStore.read()?.address)
        val deferred = store.read().stateOrNull!!.deferred
        assertTrue("durably saved new target may retire old obligation",
            second.resolvedByGuard && (deferred == null || deferred.effect == PendingEffect.NONE))
    }
}
