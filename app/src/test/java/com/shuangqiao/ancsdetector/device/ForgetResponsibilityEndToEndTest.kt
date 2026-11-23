package com.shuangqiao.ancsdetector.device

import com.shuangqiao.ancsdetector.bluetooth.*
import org.junit.Assert.*
import org.junit.Test

/**
 * 221448 P1: end-to-end proof that a durable-clear failure keeps the FORGET_DEVICE
 * responsibility through the REAL coordinator/drain path (not a direct port call).
 *
 * Chain under test: coordinator.drainPendings -> FakeUnpairEffectPort.forget (lambda)
 *   -> REAL ProductionUnpairPort.forgetDevice -> LastDeviceStore.clearBlocking
 *   -> split memory/disk backend (commit=false leaks memory only).
 *
 * Then: same-process retry, cross-instance rebuild, and final successful clear are driven
 * again through the coordinator, asserting the transaction's deferred effect each time.
 *
 * EVIDENCE BOUNDARY: the split backend is a deterministic fake. SharedPreferences may
 * return false even when a write partly succeeded, so the product treats failure as
 * "unconfirmed" and never assumes the disk state. Real disk faults are NOT verified here.
 */
class ForgetResponsibilityEndToEndTest {
    private val addr = "AA:BB:CC:DD:EE:FF"
    private val op = 7L
    private val t0 = 1_700_000_000_000L
    private val factory = BondReadRequestFactory { ticket, now ->
        BondReadRequest(ticket.address, ticket.operationId, ticket.wishVersion, now, 1L, "e2e-durable")
    }

    /** Independent memory/disk views for the last-device keys. */
    private class SplitLastDevice {
        var diskAddress: String? = "AA:BB:CC:DD:EE:FF"
        var diskLabel: String? = "iPhone"
        var memoryAddress: String? = "AA:BB:CC:DD:EE:FF"
        var memoryLabel: String? = "iPhone"
        var failClear = false
        var removeBlockingCalls = 0

        fun prefs(): StringPreferences = object : StringPreferences {
            override val storageIdentity: Any get() = this@SplitLastDevice
            override fun getString(key: String): String? =
                if (key == "last_device_address") memoryAddress else memoryLabel
            override fun putString(key: String, value: String?) {
                if (key == "last_device_address") memoryAddress = value else memoryLabel = value
            }
            override fun remove(vararg keys: String) {
                keys.forEach {
                    if (it == "last_device_address") { memoryAddress = null; diskAddress = null }
                    else { memoryLabel = null; diskLabel = null }
                }
            }
            override fun removeBlocking(vararg keys: String): Boolean {
                removeBlockingCalls++
                if (failClear) {
                    keys.forEach {
                        if (it == "last_device_address") memoryAddress = null else memoryLabel = null
                    }
                    return false // commit=false, memory leaked cleared, disk untouched
                }
                remove(*keys)
                return true
            }
        }

        fun rebuildFromDisk() { memoryAddress = diskAddress; memoryLabel = diskLabel }
    }

    private fun realPort(split: SplitLastDevice): ProductionUnpairPort {
        val repo = ConnectionRepository(object : AncsTransport {
            override fun setEventListener(listener: (AncsTransportEvent) -> Unit) = Unit
            override fun connect(deviceAddress: String) = Result.success(Unit)
            override fun close() = Unit
        }, ReconnectBackoff(), RetryScheduler { _, _ -> RetryHandle { } })
        return ProductionUnpairPort(null, repo, PreferencesLastDeviceStore(split.prefs())) { }
    }

    private fun removedWithForget(): UnpairState = UnpairState(
        phase = UnpairPhase.REMOVED, address = addr, operationId = op,
        requestWishVersion = 1L, openedAtMillis = t0,
        acceptance = RemovalAcceptance.REJECTED,
        deferred = DeferredEffect(
            effect = PendingEffect.FORGET_DEVICE, operationId = op, address = addr,
            wishVersion = 1L, guard = EffectGuard.TARGET_STILL_UNBONDED,
        ),
        durableOnDisk = true,
    )

    private fun contextFor(wish: Long) = UnpairTargetContext(null, addr, wish, false)

    /** Build the harness with the fake port delegating forget to a REAL ProductionUnpairPort. */
    private fun harness(split: SplitLastDevice): IsolatedUnpairHarness {
        val h = IsolatedUnpairHarness()
        val real = realPort(split)
        h.fakePort.forget = { a, oid, wish -> real.forgetDevice(a, oid, wish) }
        h.fakePort.bond = { req -> BondReadResult.Reading(req, BondEvidence.NONE_CONFIRMED) }
        return h
    }

    @Test fun failedDurableClearKeepsForgetPendingThroughCoordinator() {
        val split = SplitLastDevice()
        val h = harness(split)
        assertTrue(h.store().write(removedWithForget()))
        split.failClear = true
        val coord = h.coordinator()

        val drained = coord.drainPendings({ contextFor(1L) }, factory, t0 + 10_000L)
        assertEquals("coordinator must report PORT_FAILED, not DONE", UnpairEffectStatus.PORT_FAILED, drained.status)
        assertFalse("must not be marked done", drained.executed)
        assertEquals("real forget was attempted exactly once", 1, h.fakePort.forgets())
        assertEquals("clearBlocking was actually reached", 1, split.removeBlockingCalls)
        // The transaction's deferred effect is still FORGET_DEVICE: responsibility retained.
        assertEquals(PendingEffect.FORGET_DEVICE, h.store().read().stateOrNull!!.deferred.effect)
    }

    @Test fun sameProcessRetryThroughCoordinatorEventuallyClears() {
        val split = SplitLastDevice()
        val h = harness(split)
        assertTrue(h.store().write(removedWithForget()))
        split.failClear = true
        val coord = h.coordinator()

        val first = coord.drainPendings({ contextFor(1L) }, factory, t0 + 10_000L)
        assertEquals(UnpairEffectStatus.PORT_FAILED, first.status)
        assertEquals(PendingEffect.FORGET_DEVICE, h.store().read().stateOrNull!!.deferred.effect)

        // Same-process retry after the failure condition clears.
        split.failClear = false
        split.rebuildFromDisk() // memory had leaked clear; disk still held device -> restore memory view
        val second = coord.drainPendings({ contextFor(1L) }, factory, t0 + 20_000L)
        assertEquals("retry must now be DONE", UnpairEffectStatus.DONE, second.status)
        val after = h.store().read().stateOrNull!!.deferred
        assertTrue("pending effect cleared after durable success (NONE or null)",
            after == null || after.effect == PendingEffect.NONE)
        assertNull("device memory cleared on disk too", split.diskAddress)
    }

    @Test fun crossInstanceRebuildRetainsThenClears() {
        val split = SplitLastDevice()
        val h = harness(split)
        assertTrue(h.store().write(removedWithForget()))
        split.failClear = true
        h.coordinator().drainPendings({ contextFor(1L) }, factory, t0 + 10_000L)
        assertEquals(PendingEffect.FORGET_DEVICE, h.store().read().stateOrNull!!.deferred.effect)

        // Simulated process rebuild: fresh state store + coordinator instances over the SAME
        // durable backend (state survives on disk; in-memory-only objects are discarded).
        split.rebuildFromDisk()
        split.failClear = false
        val freshStore = PreferencesUnpairStateStore(h.backend)
        assertEquals("pending must survive rebuild from disk", PendingEffect.FORGET_DEVICE,
            freshStore.read().stateOrNull!!.deferred.effect)
        val freshCoord = h.coordinatorOver(freshStore)
        val drained = freshCoord.drainPendings({ contextFor(1L) }, factory, t0 + 30_000L)
        assertEquals(UnpairEffectStatus.DONE, drained.status)
        val after = freshStore.read().stateOrNull!!.deferred
        assertTrue("pending cleared after rebuilt-instance success (NONE or null)",
            after == null || after.effect == PendingEffect.NONE)
        assertNull("disk cleared after rebuilt-instance success", split.diskAddress)
    }

    @Test fun unconfirmedFailureNeverReportsDone() {
        // Variant: commit keeps failing across repeated drains; responsibility must never be confirmed.
        val split = SplitLastDevice()
        val h = harness(split)
        assertTrue(h.store().write(removedWithForget()))
        split.failClear = true
        val coord = h.coordinator()
        repeat(3) { i ->
            val r = coord.drainPendings({ contextFor(1L) }, factory, t0 + 10_000L + i * 10_000L)
            assertEquals("every unconfirmed attempt stays PORT_FAILED", UnpairEffectStatus.PORT_FAILED, r.status)
            assertEquals(PendingEffect.FORGET_DEVICE, h.store().read().stateOrNull!!.deferred.effect)
        }
        assertEquals("one clear attempt per drain", 3, split.removeBlockingCalls)
    }
}
