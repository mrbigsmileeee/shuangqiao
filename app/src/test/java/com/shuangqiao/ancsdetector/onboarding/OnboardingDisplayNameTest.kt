package com.shuangqiao.ancsdetector.onboarding

import com.shuangqiao.ancsdetector.BondedDeviceItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class OnboardingDisplayNameTest {
    @Test fun `named device uses its name`() = assertEquals(
        "My iPhone",
        BondedDeviceItem("My iPhone", ADDRESS).onboardingDisplayName(),
    )

    @Test fun `blank device name uses friendly fallback`() {
        assertEquals("未命名设备", BondedDeviceItem("", ADDRESS).onboardingDisplayName())
        assertEquals("未命名设备", BondedDeviceItem("   ", ADDRESS).onboardingDisplayName())
    }

    @Test fun `display name never includes address`() = assertFalse(
        BondedDeviceItem("My iPhone", ADDRESS).onboardingDisplayName().contains(ADDRESS),
    )

    private companion object { const val ADDRESS = "AA:BB:CC:DD:EE:FF" }
}
