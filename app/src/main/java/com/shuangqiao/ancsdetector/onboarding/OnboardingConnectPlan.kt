package com.shuangqiao.ancsdetector.onboarding

sealed interface OnboardingConnectStep {
    data object RememberAndPrepareConnection : OnboardingConnectStep
    data object StartConnectionService : OnboardingConnectStep
    data object RequestNotificationPermission : OnboardingConnectStep
}

data class OnboardingConnectOutcome(
    val attemptedSteps: List<OnboardingConnectStep>,
    val failure: Throwable? = null,
) {
    val isSuccess: Boolean get() = failure == null
}

object OnboardingConnectPlan {
    fun execute(
        notificationPermissionNeeded: Boolean,
        rememberAndPrepareConnection: () -> Result<Unit>,
        startConnectionService: () -> Result<Unit>,
        requestNotificationPermission: () -> Unit,
    ): OnboardingConnectOutcome {
        val attempted = mutableListOf<OnboardingConnectStep>()

        attempted += OnboardingConnectStep.RememberAndPrepareConnection
        rememberAndPrepareConnection().exceptionOrNull()?.let {
            return OnboardingConnectOutcome(attempted, it)
        }

        attempted += OnboardingConnectStep.StartConnectionService
        startConnectionService().exceptionOrNull()?.let {
            return OnboardingConnectOutcome(attempted, it)
        }

        if (notificationPermissionNeeded) {
            attempted += OnboardingConnectStep.RequestNotificationPermission
            requestNotificationPermission()
        }
        return OnboardingConnectOutcome(attempted)
    }
}
