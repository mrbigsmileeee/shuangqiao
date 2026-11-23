package com.shuangqiao.ancsdetector.device

import com.shuangqiao.ancsdetector.bluetooth.*
import org.junit.Assert.*
import org.junit.Test

/**
 * 225353 P1: REAL same-process memory-leak path. The context provider derives every
 * field from the real store/repository, exactly like MainViewModel.buildTargetContext.
 * No hardcoded address, no rebuildFromDisk, no manual memory restoration between drains.
 *
 * Scenario: first drain hits commit=false (memory cleared, disk still holds the device)
 * -> PORT_FAILED, responsibility retained. Second drain in the SAME process reads the
 * last-device store again; memory now returns null. The pending FORGET_DEVICE must NOT be
 * retired just because the in-memory view is null while the disk result is unconfirmed.
 *
 * EVIDENCE BOUNDARY: split backend is a deterministic fake. commit=false leaving disk
 * unchanged is a fake assumption, not an Android fact; the product must treat failure as
 * unconfirmed and never rely on either disk outcome. Real disk faults remain unverified.
 */
class SameProcessMemoryLeakTest {
    private val addr = "AA:BB:CC:DD:EE:FF"
    private val op = 7L
    private val t0 = 1_700_000_000_000L
    private val factory = BondReadRequestFactory { ticket, now ->
        BondReadRequest(ticket.address, ticket.operationId, ticket.wishVersion, now, 1L, "same-proc")
    }

    private class SplitLastDevice {
        var diskAddress: String? = "AA:BB:CC:DD:EE:FF"
        var diskLabel: String? = "iPhone"
        var memoryAddress: String? = "AA:BB:CC:DD:EE:FF"
        var memoryLabel: String? = "iPhone"
        var failClear = false
        var clearCalls = 0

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
                clearCalls++
                if (failClear) {
                    keys.forEach {
                        if (it == "last_device_address") memoryAddress = null else memoryLabel = null
                    }
                    return false // commit=false: memory leaked cleared, disk untouched
                }
                remove(*keys)
                return true
            }
        }
    }

    private class Rig {
        val split = SplitLastDevice()
        val repo = ConnectionRepository(object : AncsTransport {
            override fun setEventListener(listener: (AncsTransportEvent) -> Unit) = Unit
            override fun connect(deviceAddress: String) = Result.success(Unit)
            override fun close() = Unit
        }, ReconnectBackoff(), RetryScheduler { _, _ -> RetryHandle { } })
        val lastDeviceStore: PreferencesLastDeviceStore by lazy { PreferencesLastDeviceStore(split.prefs()) }
        val port by lazy { ProductionUnpairPort(null, repo, lastDeviceStore) { } }
        val harness = IsolatedUnpairHarness()
        val coord by lazy {
            harness.fakePort.forget = { a, oid, wish -> port.forgetDevice(a, oid, wish) }
            harness.fakePort.bond = { req -> BondReadResult.Reading(req, BondEvidence.NONE_CONFIRMED) }
            harness.coordinator()
        }
        /** Real context provider, mirroring MainViewModel.buildTargetContext. */
        fun context(): UnpairTargetContext = UnpairTargetContext(
            repo.activeConnectionAddress(),
            lastDeviceStore.read()?.address,
            repo.currentWishVersion(),
            repo.isAutoConnectPaused(),
        )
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

    @Test fun unconfirmedClearResponsibilitySurvivesSecondDrainInSameProcess() {
        val r = Rig()
        assertTrue(r.harness.store().write(removedWithForget()))
        r.split.failClear = true

        // First drain: commit=false -> PORT_FAILED, responsibility must be retained.
        val first = r.coord.drainPendings({ r.context() }, factory, t0 + 10_000L)
        assertEquals(UnpairEffectStatus.PORT_FAILED, first.status)
        assertEquals(PendingEffect.FORGET_DEVICE, r.harness.store().read().stateOrNull!!.deferred.effect)
        // Simulate the real leak consequence: memory view is now null, disk still holds device.
        assertNull("memory view cleared by leaked commit", r.lastDeviceStore.read())

        // Second drain in the SAME process, NO rebuild, NO memory restoration.
        val second = r.coord.drainPendings({ r.context() }, factory, t0 + 20_000L)
        val after = r.harness.store().read().stateOrNull!!.deferred
        assertTrue(
            "UNCONFIRMED forget responsibility must NOT be dropped just because the in-memory " +
                "view is null while the disk result is unconfirmed. Actual deferred=$after",
            after != null && after.effect == PendingEffect.FORGET_DEVICE,
        )
        // The second drain is guard-blocked (INCONCLUSIVE) because memory is null and the disk
        // result is unconfirmed; it must NOT call the port again. Exactly one clear attempt total.
        assertEquals("unconfirmed responsibility is not re-cleared on memory-null guard", 1, r.split.clearCalls)
    }

    @Test fun reliableClearThenSecondDrainIsNoOp() {
        val r = Rig()
        assertTrue(r.harness.store().write(removedWithForget()))
        // No failure: first drain clears reliably.
        val first = r.coord.drainPendings({ r.context() }, factory, t0 + 10_000L)
        assertEquals(UnpairEffectStatus.DONE, first.status)
        val after = r.harness.store().read().stateOrNull!!.deferred
        assertTrue(after == null || after.effect == PendingEffect.NONE)
        val second = r.coord.drainPendings({ r.context() }, factory, t0 + 20_000L)
        assertEquals("nothing to do after reliable clear", UnpairEffectStatus.NOTHING_TO_DO, second.status)
    }

    @Test fun anotherDeviceReallyReplacedMayRetireObligation() {
        val r = Rig()
        assertTrue(r.harness.store().write(removedWithForget()))
        r.split.failClear = true
        r.coord.drainPendings({ r.context() }, factory, t0 + 10_000L)
        // A genuine new target: memory remembers BOTH a non-null address and a different one,
        // with an advanced wish. This is a real supersede, not a null-memory artifact.
        r.split.memoryAddress = "11:22:33:44:55:66"
        r.split.memoryLabel = "NewPhone"
        val second = r.coord.drainPendings({ r.context() }, factory, t0 + 20_000L)
        val after = r.harness.store().read().stateOrNull!!.deferred
        assertTrue("a genuine different current target may retire the old obligation",
            second.resolvedByGuard && (after == null || after.effect == PendingEffect.NONE))
    }

    @Test fun unconfirmedResponsibilitySurvivesCrossInstanceRebuild() {
        val r = Rig()
        assertTrue(r.harness.store().write(removedWithForget()))
        r.split.failClear = true
        r.coord.drainPendings({ r.context() }, factory, t0 + 10_000L)
        // Fresh coordinator + store over the SAME durable backend (state on disk survives).
        val freshStore = PreferencesUnpairStateStore(r.harness.backend)
        assertEquals(PendingEffect.FORGET_DEVICE, freshStore.read().stateOrNull!!.deferred.effect)
        r.harness.fakePort.forget = { a, oid, wish -> r.port.forgetDevice(a, oid, wish) }
        val freshCoord = r.harness.coordinatorOver(freshStore)
        // Still same-process memory-null (no rebuildFromDisk), disk result unconfirmed.
        val second = freshCoord.drainPendings({ r.context() }, factory, t0 + 20_000L)
        val after = freshStore.read().stateOrNull!!.deferred
        assertTrue("cross-instance unconfirmed responsibility must be kept",
            after != null && after.effect == PendingEffect.FORGET_DEVICE)
        assertEquals(1, r.split.clearCalls)
    }

    @Test fun newWishForDifferentDeviceStillSupersedesSafely() {
        val r = Rig()
        assertTrue(r.harness.store().write(removedWithForget()))
        // User produces a genuinely newer wish targeting a different, non-null remembered device.
        r.split.memoryAddress = "11:22:33:44:55:66"
        r.repo.prepareConnection("11:22:33:44:55:66")
        val second = r.coord.drainPendings({ r.context() }, factory, t0 + 20_000L)
        val after = r.harness.store().read().stateOrNull!!.deferred
        assertTrue("advanced wish to a real different device may retire old obligation",
            second.resolvedByGuard && (after == null || after.effect == PendingEffect.NONE))
    }

    @Test fun unconfirmedResponsibilityNotDroppedWhenUserPaused() {
        val r = Rig()
        assertTrue(r.harness.store().write(removedWithForget()))
        r.split.failClear = true
        r.coord.drainPendings({ r.context() }, factory, t0 + 10_000L)
        // Simulate user pause: active target cleared, but memory view still null from the leak.
        r.repo.disconnectByUser()
        val context = UnpairTargetContext(
            r.repo.activeConnectionAddress(), r.lastDeviceStore.read()?.address,
            r.repo.currentWishVersion(), r.repo.isAutoConnectPaused(),
        )
        val second = r.coord.drainPendings({ context }, factory, t0 + 20_000L)
        val after = r.harness.store().read().stateOrNull!!.deferred
        assertTrue("pause must not become a reason to drop an unconfirmed cleanup",
            after != null && after.effect == PendingEffect.FORGET_DEVICE)
    }
}
