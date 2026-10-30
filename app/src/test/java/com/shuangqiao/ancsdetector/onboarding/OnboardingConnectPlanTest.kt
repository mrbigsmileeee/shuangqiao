package com.shuangqiao.ancsdetector.onboarding

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OnboardingConnectPlanTest {
    @Test fun `notification request is last when needed`() {
        val calls = mutableListOf<OnboardingConnectStep>()
        val result = execute(true, calls)
        assertTrue(result.isSuccess)
        assertEquals(
            listOf(
                OnboardingConnectStep.RememberAndPrepareConnection,
                OnboardingConnectStep.StartConnectionService,
                OnboardingConnectStep.RequestNotificationPermission,
            ),
            calls,
        )
    }

    @Test fun `notification step is omitted when not needed`() {
        val calls = mutableListOf<OnboardingConnectStep>()
        execute(false, calls)
        assertEquals(
            listOf(
                OnboardingConnectStep.RememberAndPrepareConnection,
                OnboardingConnectStep.StartConnectionService,
            ),
            calls,
        )
    }

    @Test fun `notification denial does not roll back prepared connection`() {
        val calls = mutableListOf<OnboardingConnectStep>()
        val result = OnboardingConnectPlan.execute(
            notificationPermissionNeeded = true,
            rememberAndPrepareConnection = { calls += OnboardingConnectStep.RememberAndPrepareConnection; Result.success(Unit) },
            startConnectionService = { calls += OnboardingConnectStep.StartConnectionService; Result.success(Unit) },
            requestNotificationPermission = { calls += OnboardingConnectStep.RequestNotificationPermission },
        )
        assertTrue(result.isSuccess)
        assertEquals(3, calls.size)
    }

    @Test fun `notification permission is always the final attempted step`() {
        val calls = mutableListOf<OnboardingConnectStep>()
        execute(true, calls)
        assertEquals(OnboardingConnectStep.RequestNotificationPermission, calls.last())
    }

    @Test fun `successful execution attempts each real action once`() {
        val calls = mutableListOf<OnboardingConnectStep>()
        val result = execute(true, calls)
        assertEquals(result.attemptedSteps, calls)
        assertEquals(3, calls.distinct().size)
    }

    @Test fun `prepare failure stops before service and notification`() {
        val error = IllegalStateException("prepare failed")
        var serviceCalled = false
        var notificationCalled = false
        val result = OnboardingConnectPlan.execute(
            notificationPermissionNeeded = true,
            rememberAndPrepareConnection = { Result.failure(error) },
            startConnectionService = { serviceCalled = true; Result.success(Unit) },
            requestNotificationPermission = { notificationCalled = true },
        )
        assertFalse(result.isSuccess)
        assertEquals(error, result.failure)
        assertFalse(serviceCalled)
        assertFalse(notificationCalled)
    }

    @Test fun `service failure stops before notification`() {
        val error = IllegalStateException("service failed")
        var notificationCalled = false
        val result = OnboardingConnectPlan.execute(
            notificationPermissionNeeded = true,
            rememberAndPrepareConnection = { Result.success(Unit) },
            startConnectionService = { Result.failure(error) },
            requestNotificationPermission = { notificationCalled = true },
        )
        assertFalse(result.isSuccess)
        assertEquals(error, result.failure)
        assertFalse(notificationCalled)
    }

    private fun execute(
        notificationPermissionNeeded: Boolean,
        calls: MutableList<OnboardingConnectStep>,
    ): OnboardingConnectOutcome = OnboardingConnectPlan.execute(
        notificationPermissionNeeded = notificationPermissionNeeded,
        rememberAndPrepareConnection = { calls += OnboardingConnectStep.RememberAndPrepareConnection; Result.success(Unit) },
        startConnectionService = { calls += OnboardingConnectStep.StartConnectionService; Result.success(Unit) },
        requestNotificationPermission = { calls += OnboardingConnectStep.RequestNotificationPermission },
    )
}
