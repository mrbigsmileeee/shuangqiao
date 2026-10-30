package com.shuangqiao.ancsdetector.onboarding

import com.shuangqiao.ancsdetector.BondedDeviceItem
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OnboardingChromeTest {
    @Test fun `normal homepage hides wizard and shows all content`() {
        val chrome = OnboardingChrome.forStep(OnboardingStep.NotRequired)
        assertFalse(chrome.wizard)
        assertTrue(chrome.mainContent)
        assertTrue(chrome.otpCard)
        assertTrue(chrome.filters)
        assertTrue(chrome.history)
    }

    @Test fun `device selection hides homepage content`() = assertWizard(
        OnboardingStep.SelectIphoneDevice(listOf(BondedDeviceItem("iPhone", "A"))),
    )

    @Test fun `pairing help hides homepage content`() = assertWizard(OnboardingStep.PairIphoneInSystemSettings)

    @Test fun `Bluetooth unavailable hides homepage content`() = assertWizard(OnboardingStep.BluetoothUnavailable)

    private fun assertWizard(step: OnboardingStep) {
        val chrome = OnboardingChrome.forStep(step)
        assertTrue(chrome.wizard)
        assertFalse(chrome.mainContent)
        assertFalse(chrome.otpCard)
        assertFalse(chrome.filters)
        assertFalse(chrome.history)
    }
}
