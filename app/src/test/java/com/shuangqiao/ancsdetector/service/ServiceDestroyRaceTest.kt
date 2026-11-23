package com.shuangqiao.ancsdetector.service

import com.shuangqiao.ancsdetector.bluetooth.ConnectionIntent
import org.junit.Assert.*
import org.junit.Test

/**
 * A delayed onDestroy of an old service instance must not abort a connection the user
 * has since established for a newer intent. Pure decision logic, no framework/device.
 */
class ServiceDestroyRaceTest {
    private val newDevice = "11:22:33:44:55:66"

    @Test fun idleAndUserPausedNeverAbort() {
        assertFalse(AncsConnectionService.shouldAbortOnDestroy(ConnectionIntent.Idle, 5L, 5L))
        assertFalse(AncsConnectionService.shouldAbortOnDestroy(ConnectionIntent.DisconnectedByUser, 5L, 9L))
    }

    @Test fun sameWishWithActiveConnectionStillAborts() {
        // Preserve original semantics: within the same intent generation, stopping the service
        // must still abort the connection it owned.
        assertTrue(AncsConnectionService.shouldAbortOnDestroy(ConnectionIntent.Connecting(newDevice), 5L, 5L))
        assertTrue(AncsConnectionService.shouldAbortOnDestroy(ConnectionIntent.Active(newDevice), 5L, 5L))
    }

    @Test fun neverStartedInstanceKeepsConservativeAbort() {
        assertTrue(AncsConnectionService.shouldAbortOnDestroy(ConnectionIntent.Active(newDevice), null, 5L))
    }

    @Test fun newerWishIsNotAbortedByOldInstance() {
        // Core race: old service saw wish 5; user switched to a new target (wish 6) and connected.
        // The old instance's delayed onDestroy must not abort that new connection.
        assertFalse(AncsConnectionService.shouldAbortOnDestroy(ConnectionIntent.Connecting(newDevice), 5L, 6L))
        assertFalse(AncsConnectionService.shouldAbortOnDestroy(ConnectionIntent.Active(newDevice), 5L, 6L))
        assertFalse(AncsConnectionService.shouldAbortOnDestroy(ConnectionIntent.Connecting(newDevice), 5L, 100L))
    }

    @Test fun userPauseThenNewTargetStillProtected() {
        // Even if the old instance never saw a start (null), an Idle/paused intent is never aborted.
        assertFalse(AncsConnectionService.shouldAbortOnDestroy(ConnectionIntent.Idle, null, 6L))
    }
}
