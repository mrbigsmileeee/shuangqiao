package com.shuangqiao.ancsdetector.device

import com.shuangqiao.ancsdetector.bluetooth.*
import org.junit.Assert.*
import org.junit.Test

/**
 * 004249: a REAL, product-reachable recovery path for an unconfirmed FORGET_DEVICE duty —
 * no manual poking of the fake's memory field. The user re-selects the remembered device,
 * which goes through the real LastDeviceStore.save(); only when that save durably succeeds
 * does the pending cleanup resume and eventually clear, after which a SECOND unpair can start.
 *
 * EVIDENCE BOUNDARY: split fake backend, deterministic; disk state is a fake assumption.
 */
class RealRecoveryFlowTest {
    private val addrA = "AA:BB:CC:DD:EE:FF"
    private val addrB = "11:22:33:44:55:66"
    private val op = 7L
    private val t0 = 1_700_000_000_000L
    private val factory = BondReadRequestFactory { ticket, now ->
        BondReadRequest(ticket.address, ticket.operationId, ticket.wishVersion, now, 1L, "real-recovery")
    }

    private class Split {
        var disk: String? = "AA:BB:CC:DD:EE:FF"
        var memory: String? = "AA:BB:CC:DD:EE:FF"
        var failWrite = false
        val identity = Any()
        fun prefs() = object : StringPreferences {
            override val storageIdentity: Any get() = identity
            override fun getString(key: String): String? = if (key == "last_device_address") memory else null
            override fun putString(key: String, value: String?) { if (key == "last_device_address") memory = value }
            override fun putStringBlocking(key: String, value: String?): Boolean {
                if (key == "last_device_address") { memory = value; if (!failWrite) disk = value; return !failWrite }
                return true
            }
            override fun putStringsBlocking(entries: Map<String, String?>): Boolean {
                var ok = true
                entries.forEach { (k, v) -> if (k == "last_device_address") { memory = v; if (!failWrite) disk = v; ok = !failWrite } }
                return ok
            }
            override fun remove(vararg keys: String) { if ("last_device_address" in keys) { memory = null; disk = null } }
            override fun removeBlocking(vararg keys: String): Boolean {
                if ("last_device_address" in keys) {
                    memory = null
                    if (!failWrite) disk = null // durable clear only when storage healthy
                    return !failWrite
                }
                return true
            }
        }
        fun rebuildMemoryFromDisk() { memory = disk }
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
        fun coordinator(store: UnpairStateStore) = UnpairTransactionCoordinator(store, port)
        fun context() = UnpairTargetContext(repo.activeConnectionAddress(), deviceStore.read()?.address,
            repo.currentWishVersion(), repo.isAutoConnectPaused(), deviceStore.rememberedAddressDurable)
    }

    private fun removedForget(addr: String, oid: Long) = UnpairState(
        phase = UnpairPhase.REMOVED, address = addr, operationId = oid,
        requestWishVersion = 1L, openedAtMillis = t0, acceptance = RemovalAcceptance.REJECTED,
        deferred = DeferredEffect(PendingEffect.FORGET_DEVICE, oid, addr, 1L, EffectGuard.TARGET_STILL_UNBONDED),
        durableOnDisk = true,
    )

    @Test fun unconfirmedThenUserReselectsDeviceRecoversAndSecondUnpairCanStart() {
        val r = Rig()
        val store = r.store()
        assertTrue(store.write(removedForget(addrA, op)))
        r.harness.fakePort.bond = { req -> BondReadResult.Reading(req, BondEvidence.NONE_CONFIRMED) }
        // port delegates to real ProductionUnpairPort
        r.harness.fakePort.forget = { a, oid, wish -> r.port.forgetDevice(a, oid, wish) }
        r.harness.fakePort.removal = { _, _ -> RemovalRequestOutcome.ACCEPTED }

        // Step 1: clear fails (commit=false) -> duty retained.
        r.split.failWrite = true
        val first = r.harness.coordinatorOver(store).drainPendings({ r.context() }, factory, t0 + 10_000L)
        assertEquals(UnpairEffectStatus.PORT_FAILED, first.status)
        assertEquals(PendingEffect.FORGET_DEVICE, store.read().stateOrNull!!.deferred.effect)

        // Step 2: REAL product recovery — user re-selects device A via save(); storage now succeeds.
        r.split.failWrite = false
        r.deviceStore.save(SavedDevice(addrA, "iPhone")) // real save, durable receipt
        assertTrue("re-select saved durably", r.deviceStore.rememberedAddressDurable)
        // Rebuild simulated: memory reloaded from disk (A still there, now durably confirmed).
        r.split.rebuildMemoryFromDisk()

        // Step 3: next drain clears the duty.
        val second = r.harness.coordinatorOver(store).drainPendings({ r.context() }, factory, t0 + 20_000L)
        val after = store.read().stateOrNull!!.deferred
        assertTrue("recovered duty must be clearable", second.status == UnpairEffectStatus.DONE ||
            (after == null || after.effect == PendingEffect.NONE))

        // Step 4: a SECOND unpair of a different device can proceed.
        val driver = UnpairDriver(
            coordinator = r.harness.coordinatorOver(store),
            port = r.harness.fakePort,
            store = store,
            contextProvider = { r.context() },
            requestFactory = factory,
            nowProvider = { t0 + 30_000L },
        )
        val result = driver.run(addrB, op + 1, r.repo.currentWishVersion())
        assertFalse("second unpair must not be blocked by old duty", result.blocked)
        assertTrue("second unpair reaches a settled outcome",
            result.outcome is UnpairRunOutcome.PROCEEDED || result.outcome is UnpairRunOutcome.SUBMISSION_UNKNOWN)
    }

    @Test fun unconfirmedDutyRetainedAcrossProcessRebuildWithoutManualMemoryPoke() {
        val r = Rig()
        val store = r.store()
        assertTrue(store.write(removedForget(addrA, op)))
        r.harness.fakePort.bond = { req -> BondReadResult.Reading(req, BondEvidence.NONE_CONFIRMED) }
        r.harness.fakePort.forget = { a, oid, wish -> r.port.forgetDevice(a, oid, wish) }
        r.split.failWrite = true
        r.harness.coordinatorOver(store).drainPendings({ r.context() }, factory, t0 + 10_000L)

        // Real process rebuild: memory = disk (fake), new store/coordinator over same backend.
        r.split.rebuildMemoryFromDisk()
        val freshStore = PreferencesUnpairStateStore(r.stateBackend)
        assertEquals("duty survived rebuild", PendingEffect.FORGET_DEVICE, freshStore.read().stateOrNull!!.deferred.effect)
        val freshCoord = r.harness.coordinatorOver(freshStore)
        // Still failWrite=true: the unconfirmed duty must NOT be marked done.
        val again = freshCoord.drainPendings({ r.context() }, factory, t0 + 20_000L)
        assertEquals(UnpairEffectStatus.PORT_FAILED, again.status)
        assertEquals(PendingEffect.FORGET_DEVICE, freshStore.read().stateOrNull!!.deferred.effect)
    }
}
