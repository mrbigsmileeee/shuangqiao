package com.shuangqiao.ancsdetector.device

import org.junit.Assert.*
import org.junit.Test

class UnpairSystemBoundaryTest {
    @Test fun securityFailureBeforeSubmissionMeansNotCalled() {
        var submitted = 0
        val outcome = UnpairSystemBoundary.request(
            findTarget = { throw SecurityException("permission denied") },
            submit = { _: String -> submitted++; true },
        )
        assertEquals(RemovalRequestOutcome.NOT_CALLED, outcome)
        assertEquals(0, submitted)
    }

    @Test fun exceptionAfterSubmissionBeginsMustRemainUnknown() {
        var submitted = 0
        val outcome = UnpairSystemBoundary.request(
            findTarget = { "fake" },
            submit = { _: String -> submitted++; throw SecurityException("late failure") },
        )
        assertEquals(RemovalRequestOutcome.UNKNOWN, outcome)
        assertEquals(1, submitted)
    }

    @Test fun missingTargetDoesNotSubmit() {
        var submitted = 0
        val outcome = UnpairSystemBoundary.request(
            findTarget = { null as String? },
            submit = { _: String -> submitted++; true },
        )
        assertEquals(RemovalRequestOutcome.NOT_CALLED, outcome)
        assertEquals(0, submitted)
    }

    @Test fun failedEnabledReadIsUnreadableNotUnbonded() {
        val request = BondReadRequest("AA:BB:CC:DD:EE:FF", 1, 1, 100)
        var stateReads = 0
        val result = UnpairSystemBoundary.read(
            request = request,
            serviceAvailable = { throw SecurityException("permission revoked") },
            evidence = { stateReads++; BondEvidence.NONE_CONFIRMED },
        )
        assertTrue(result is BondReadResult.Unreadable)
        assertEquals(0, stateReads)
    }
    @Test fun coordinatorDistinguishesNotSubmittedFromStorageFailure() {
        val port = FakeUnpairEffectPort().apply { removal = { _, _ -> RemovalRequestOutcome.NOT_CALLED } }
        val store = PreferencesUnpairStateStore(FailingStringPreferences())
        val result = UnpairTransactionCoordinator(store, port).begin("AA:BB:CC:DD:EE:FF", 1, 1, 100)
        assertTrue("not submitting must not claim the recovery record failed to save", result is UnpairRunOutcome.NOT_SUBMITTED)
        assertEquals(1, port.removals())
        assertEquals(UnpairOutcomeMessage.NOT_SUBMITTED, result.message())
    }
    @Test fun driverStopsWithoutRetryWhenSystemRequestNotSubmitted() {
        val h = IsolatedUnpairHarness()
        h.fakePort.removal = { _, _ -> RemovalRequestOutcome.NOT_CALLED }
        val coordinator = h.coordinator()
        val driver = UnpairDriver(coordinator, h.fakePort, h.store(),
            { UnpairTargetContext(null, null, 1, false) },
            BondReadRequestFactory.production("permission-test"), { 100L })
        val result = driver.run("AA:BB:CC:DD:EE:FF", 1, 1)
        assertTrue(result.outcome is UnpairRunOutcome.NOT_SUBMITTED)
        assertNotEquals("not-submitted request must not leave a permanent open window", UnpairPhase.WINDOW_OPEN, coordinator.state.phase)
        assertEquals(1, h.fakePort.removals())
    }
    @Test fun restoredPermissionCanRecheckAndContinueWithoutLosingPriorResponsibility() {
        val h = IsolatedUnpairHarness()
        var granted = false
        val target = "AA:BB:CC:DD:EE:FF"
        val coordinator = h.coordinator()
        h.fakePort.removal = { _, _ -> if (granted) RemovalRequestOutcome.ACCEPTED else RemovalRequestOutcome.NOT_CALLED }
        h.fakePort.bond = { req ->
            if (granted) BondReadResult.Reading(req, BondEvidence.BONDED_CONFIRMED)
            else BondReadResult.Unreadable(req, "permission denied")
        }
        val driver = UnpairDriver(coordinator, h.fakePort, h.store(),
            { UnpairTargetContext(target, target, 1, false) },
            BondReadRequestFactory.production("permission-recovery"), { 1000L })
        val first = driver.run(target, 1, 1)
        assertTrue(first.outcome is UnpairRunOutcome.NOT_SUBMITTED)
        assertEquals(UnpairPhase.AWAITING_STRONG, coordinator.state.phase)
        assertEquals(RemovalAcceptance.NOT_SENT, coordinator.state.acceptance)
        granted = true
        val second = driver.run(target, 2, 1)
        assertTrue("restored permission should permit recheck then submit", second.outcome is UnpairRunOutcome.PROCEEDED)
        assertEquals(2, h.fakePort.removals())
    }
}
