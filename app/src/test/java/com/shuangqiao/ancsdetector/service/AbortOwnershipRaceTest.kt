package com.shuangqiao.ancsdetector.service

import com.shuangqiao.ancsdetector.bluetooth.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

/**
 * Behavior tests for the atomic onDestroy abort guard. The check and the abort must be
 * in the same repository monitor so a user switch cannot slip between them.
 * Synthetic transport/repository only: no framework, device, GATT, or removeBond.
 */
class AbortOwnershipRaceTest {
    private val oldDevice = "AA:BB:CC:DD:EE:FF"
    private val newDevice = "11:22:33:44:55:66"

    private class Rig {
        var connects = 0
        var closeCount = 0
        val transport: AncsTransport = object : AncsTransport {
            override fun setEventListener(listener: (AncsTransportEvent) -> Unit) = Unit
            override fun connect(deviceAddress: String): Result<Unit> { connects++; return Result.success(Unit) }
            override fun close() { closeCount++ }
        }
        val repo = ConnectionRepository(transport, ReconnectBackoff(), RetryScheduler { _, _ -> RetryHandle { } })
    }

    private fun Rig.armOldConnection() {
        repo.prepareConnection(oldDevice)
        repo.beginConnection()
    }

    @Test fun sameWishOwnedConnectionIsAborted() {
        val r = Rig(); r.armOldConnection()
        val wish = r.repo.currentWishVersion()
        assertTrue(r.repo.abortConnectionIfOwned("stop", wish))
        assertEquals(AncsConnectionState.Failed("stop"), r.repo.state.value)
        assertEquals(ConnectionIntent.Idle, r.repo.intent.value)
    }

    @Test fun pausedConnectionIsNotAborted() {
        val r = Rig(); r.armOldConnection()
        r.repo.disconnectByUser()
        val wish = r.repo.currentWishVersion()
        assertFalse(r.repo.abortConnectionIfOwned("stop", wish))
        assertEquals(ConnectionIntent.DisconnectedByUser, r.repo.intent.value)
    }

    @Test fun nullSnapshotKeepsConservativeAbort() {
        val r = Rig(); r.armOldConnection()
        assertTrue(r.repo.abortConnectionIfOwned("stop", null))
        assertEquals(ConnectionIntent.Idle, r.repo.intent.value)
    }

    @Test fun advancedWishNewConnectionIsNotAborted() {
        val r = Rig(); r.armOldConnection()
        val oldWish = r.repo.currentWishVersion()
        // User switches to a new target; prepareConnection already sets intent=Connecting(new).
        r.repo.prepareConnection(newDevice)
        assertTrue("new target must be active", r.repo.activeConnectionAddress() == newDevice)
        val closesBefore = r.closeCount
        assertFalse("old instance must not abort the new connection", r.repo.abortConnectionIfOwned("stop", oldWish))
        assertEquals("no new abort side-effect on transport", closesBefore, r.closeCount)
        assertEquals("new connection intent survives", newDevice, r.repo.activeConnectionAddress())
    }

    @Test(timeout = 5000) fun switchCannotSlipBetweenCheckAndAbort() {
        // A: calls abortConnectionIfOwned with old wish. B: tries to switch target via prepareConnection.
        // Both are @Synchronized on the same repository; whichever acquires first completes wholly.
        // If B wins, A sees advanced wish and skips; if A wins, B's new connection is armed after.
        // In no ordering may the final new connection be left aborted.
        val r = Rig(); r.armOldConnection()
        val oldWish = r.repo.currentWishVersion()
        val aEntered = CountDownLatch(1)
        val bDone = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val a = executor.submit<Boolean> {
                aEntered.countDown()
                r.repo.abortConnectionIfOwned("old-stop", oldWish)
            }
            val b = executor.submit {
                aEntered.await(2, TimeUnit.SECONDS)
                r.repo.prepareConnection(newDevice)
                bDone.countDown()
            }
            val aborted = a.get(2, TimeUnit.SECONDS)
            assertTrue(bDone.await(2, TimeUnit.SECONDS))
            // If A aborted under the old wish, B then established a fresh connection (survives).
            // If A skipped after B advanced the wish, B's connection also survives.
            assertEquals("final active connection must survive regardless of ordering", newDevice, r.repo.activeConnectionAddress())
            if (!aborted) assertEquals(newDevice, r.repo.activeConnectionAddress())
        } finally {
            bDone.countDown()
            executor.shutdownNow()
        }
    }

    @Test fun repeatedOnStartUsesLatestWishSnapshot() {
        val r = Rig(); r.armOldConnection()
        val firstWish = r.repo.currentWishVersion()
        // Old Service instance (snapshot=firstWish) must skip after the user switched.
        // A newly started instance (snapshot=latestWish) legitimately owns the new connection
        // and may abort it on its own onDestroy.
        r.repo.prepareConnection(newDevice)
        val latestWish = r.repo.currentWishVersion()
        assertTrue("latest wish advanced past the old instance snapshot", firstWish < latestWish)
        assertFalse("old instance snapshot must skip", r.repo.abortConnectionIfOwned("old-stop", firstWish))
        // Re-arm the connection the old instance left intact, then verify the owning (new) instance aborts.
        r.repo.prepareConnection(newDevice)
        assertTrue("current instance owns and may abort", r.repo.abortConnectionIfOwned("new-stop", r.repo.currentWishVersion()))
    }

    @Test fun newInstanceInterleaveWithOldOwner() {
        val r = Rig(); r.armOldConnection()
        val oldWish = r.repo.currentWishVersion()
        // Old instance with old wish + new instance with new wish both attempt abort.
        r.repo.prepareConnection(newDevice)
        val newWish = r.repo.currentWishVersion()
        assertFalse("old instance skipped", r.repo.abortConnectionIfOwned("old-stop", oldWish))
        // The old instance's skip left the new connection intact; the owning (new) instance
        // is the one allowed to abort it on its own onDestroy.
        assertTrue("owning instance may abort its own connection", r.repo.abortConnectionIfOwned("new-stop", newWish))
        assertEquals(ConnectionIntent.Idle, r.repo.intent.value)
    }
}
