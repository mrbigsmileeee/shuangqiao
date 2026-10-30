package com.shuangqiao.ancsdetector.onboarding

data class OnboardingChrome(
    val wizard: Boolean,
    val mainContent: Boolean,
    val otpCard: Boolean,
    val filters: Boolean,
    val history: Boolean,
) {
    companion object {
        fun forStep(step: OnboardingStep): OnboardingChrome {
            val showMain = step is OnboardingStep.NotRequired
            return OnboardingChrome(
                wizard = !showMain,
                mainContent = showMain,
                otpCard = showMain,
                filters = showMain,
                history = showMain,
            )
        }
    }
}
