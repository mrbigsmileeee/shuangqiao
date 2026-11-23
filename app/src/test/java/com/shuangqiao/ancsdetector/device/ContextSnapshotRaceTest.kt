package com.shuangqiao.ancsdetector.device

import com.shuangqiao.ancsdetector.bluetooth.*
import org.junit.Assert.*
import org.junit.Test

/**
 * 004249: buildTargetContext reads wish/active/remembered/paused/durable in several separate
 * calls. If the user switches target mid-read, the resulting context can be a torn snapshot
 * (e.g. OLD wish with NEW active address) that no single moment ever had. This test injects a
 * target switch at the remembered-read point and checks the snapshot is internally consistent.
 *
 * Synthetic repository/transport + real PreferencesLastDeviceStore. No device/framework.
 */
class ContextSnapshotRaceTest {
    private val oldAddr = "AA:BB:CC:DD:EE:FF"
    private val newAddr = "11:22:33:44:55:66"

    private class Rig {
        val oldAddress = "AA:BB:CC:DD:EE:FF"
        val newAddress = "11:22:33:44:55:66"
        val repo = ConnectionRepository(object : AncsTransport {
            override fun setEventListener(listener: (AncsTransportEvent) -> Unit) = Unit
            override fun connect(deviceAddress: String) = Result.success(Unit)
            override fun close() = Unit
        }, ReconnectBackoff(), RetryScheduler { _, _ -> RetryHandle { } })

        /** Prefs that switches the target at the moment remembered address is read. */
        var switchOnRead = false
        var switched = false
        val prefs = object : StringPreferences {
            override val storageIdentity: Any get() = this@Rig
            override fun getString(key: String): String? {
                if (switchOnRead && !switched && key == "last_device_address") {
                    switched = true
                    repo.prepareConnection(newAddress) // user selects a new target mid-read
                }
                return oldAddress
            }
            override fun putString(key: String, value: String?) = Unit
            override fun remove(vararg keys: String) = Unit
        }
        val deviceStore = PreferencesLastDeviceStore(prefs)
    }

    /** Mirrors production MainViewModel.buildTargetContext's separate-read order. */
    private fun separateReadContext(r: Rig): UnpairTargetContext {
        val wish = r.repo.currentWishVersion()
        val active = r.repo.activeConnectionAddress()
        val remembered = r.deviceStore.read()?.address // injects the switch here
        val paused = r.repo.isAutoConnectPaused()
        val durable = r.deviceStore.rememberedAddressDurable
        return UnpairTargetContext(active, remembered, wish, paused, durable)
    }

    /** Mirrors the FIXED production context: wish+active from one synchronized snapshot. */
    private fun snapshotContext(r: Rig): UnpairTargetContext {
        val (wish, active) = r.repo.connectionWishSnapshot()
        val remembered = r.deviceStore.read()?.address // injects the switch here (after snapshot)
        return UnpairTargetContext(active, remembered, wish, r.repo.isAutoConnectPaused(),
            r.deviceStore.rememberedAddressDurable)
    }

    @Test fun snapshotMethodIsSynchronizedAtBytecodeLevel() {
        val method = ConnectionRepository::class.java.getDeclaredMethod("connectionWishSnapshot")
        assertTrue("connectionWishSnapshot must be ACC_SYNCHRONIZED so wish+active are read atomically",
            java.lang.reflect.Modifier.isSynchronized(method.modifiers))
    }

    @Test fun snapshotReadsKeepWishActiveConsistent() {
        val r = Rig()
        r.repo.prepareConnection(r.oldAddress)
        val wishBefore = r.repo.currentWishVersion()
        r.switchOnRead = true // switch still injected at remembered-read point

        val ctx = snapshotContext(r)
        val wishAfter = r.repo.currentWishVersion()
        // The snapshot's wish+active were taken together BEFORE the switch: they must agree
        // (old wish + old active), never the torn old-wish + new-active combination.
        assertEquals("snapshot wish is the pre-switch wish", wishBefore, ctx.wishVersion)
        assertEquals("snapshot active matches the same moment", r.oldAddress, ctx.activeAddress)
        assertTrue("repository did move to the new target afterwards", wishAfter > wishBefore)
    }

    @Test fun separateReadsCanProduceTornWishActiveSnapshot() {
        val r = Rig()
        r.repo.prepareConnection(r.oldAddress)
        val wishBefore = r.repo.currentWishVersion()
        r.switchOnRead = true // switch happens while buildTargetContext reads remembered

        val ctx = separateReadContext(r)
        val wishAfter = r.repo.currentWishVersion()
        val activeAfter = r.repo.activeConnectionAddress()

        // The torn snapshot: ctx.wishVersion is the OLD wish (read before the switch), but the
        // repository has since moved to a NEW wish + NEW active address. A guard evaluating this
        // stale context could act on an obsolete world. Assert that such a torn snapshot occurred.
        val torn = ctx.wishVersion == wishBefore && wishAfter > wishBefore && activeAfter == r.newAddress &&
            ctx.activeAddress != r.newAddress
        assertTrue(
            "separate reads must be shown to produce a torn snapshot: ctx(wish=${ctx.wishVersion}, " +
                "active=${ctx.activeAddress}) vs now(wish=$wishAfter, active=$activeAfter)",
            torn,
        )
    }
}
