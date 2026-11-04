package com.shuangqiao.ancsdetector.ui

import com.shuangqiao.ancsdetector.R
import com.shuangqiao.ancsdetector.bluetooth.AncsConnectionState
import com.shuangqiao.ancsdetector.device.SavedDevice
import com.shuangqiao.ancsdetector.startup.DeviceSetupState
import org.junit.Assert.*
import org.junit.Test

class HomeConnectionPresentationTest {
    private val device = SavedDevice("00:00:00:00:00:00", "Test iPhone")
    private val configured = DeviceSetupState.Configured(device)

    @Test fun `ready resolves the automatic-reception strings without repair or connect wording`() {
        val result = HomeConnectionPresentation.forState(configured, AncsConnectionState.Ready)
        assertEquals(R.string.connection_ready, result.titleRes)
        assertEquals(R.string.home_guidance_ready, result.guidanceRes)
        assertEquals(HomeConnectionTone.CONNECTED, result.tone)
        assertFalse(result.busy)
    }

    @Test fun `connection phases are presented as progress instead of failure`() {
        listOf(AncsConnectionState.Connecting, AncsConnectionState.DiscoveringServices,
            AncsConnectionState.Subscribing).forEach { state ->
            val result = HomeConnectionPresentation.forState(configured, state)
            assertEquals(R.string.home_state_connecting, result.titleRes)
            assertTrue(result.busy)
            assertEquals(HomeConnectionTone.NEUTRAL, result.tone)
        }
    }

    @Test fun `retry waiting resolves the automatic-recovery strings, never failure wording`() {
        val result = HomeConnectionPresentation.forState(configured, AncsConnectionState.WaitingToRetry(7, 60000))
        assertEquals(R.string.home_state_retrying, result.titleRes)
        assertEquals(R.string.home_guidance_retrying, result.guidanceRes)
        assertTrue(result.busy)
        assertNotEquals(R.string.home_state_repair, result.titleRes)
        assertNotEquals(R.string.home_guidance_failed, result.guidanceRes)
    }

    @Test fun `only missing system bond gets repair presentation even when old state is ready`() {
        val result = HomeConnectionPresentation.forState(DeviceSetupState.NeedsRepair(device), AncsConnectionState.Ready)
        assertEquals(R.string.home_state_repair, result.titleRes)
        assertEquals(R.string.home_guidance_repair, result.guidanceRes)
        assertEquals(HomeConnectionTone.ATTENTION, result.tone)
        assertFalse(result.busy)
    }

    @Test fun `unconfigured guides setup without pretending to be paired`() {
        val result = HomeConnectionPresentation.forState(DeviceSetupState.Unconfigured, AncsConnectionState.Idle)
        assertEquals(R.string.connection_not_ready, result.titleRes)
        assertEquals(R.string.home_guidance_setup, result.guidanceRes)
    }

    @Test fun `bluetooth off tells the user what to enable`() {
        val result = HomeConnectionPresentation.forState(configured, AncsConnectionState.BluetoothOff)
        assertEquals(R.string.connection_not_ready, result.titleRes)
        assertEquals(R.string.home_guidance_bluetooth_off, result.guidanceRes)
        assertEquals(HomeConnectionTone.ATTENTION, result.tone)
        assertFalse(result.busy)
    }

    @Test fun `missing permission gives a plain permission instruction`() {
        val result = HomeConnectionPresentation.forState(configured, AncsConnectionState.PermissionRequired)
        assertEquals(R.string.connection_not_ready, result.titleRes)
        assertEquals(R.string.home_guidance_permission, result.guidanceRes)
        assertEquals(HomeConnectionTone.ATTENTION, result.tone)
    }

    @Test fun `ordinary failure and paused retries never tell user to repair`() {
        listOf(AncsConnectionState.Failed("GATT 133"), AncsConnectionState.ReconnectPaused).forEach { state ->
            val result = HomeConnectionPresentation.forState(configured, state)
            assertEquals(R.string.connection_not_ready, result.titleRes)
            assertEquals(R.string.home_guidance_failed, result.guidanceRes)
            assertNotEquals(R.string.home_state_repair, result.titleRes)
            assertNotEquals(R.string.home_guidance_repair, result.guidanceRes)
        }
    }

    @Test fun `pairing failure asks the user to re-pair instead of claiming connected`() {
        val result = HomeConnectionPresentation.forState(configured, AncsConnectionState.PairingFailed)
        assertEquals(R.string.home_state_pairing_failed, result.titleRes)
        assertEquals(R.string.home_guidance_pairing_failed, result.guidanceRes)
        assertEquals(HomeConnectionTone.ATTENTION, result.tone)
        assertFalse(result.busy)
        assertNotEquals(R.string.connection_ready, result.titleRes)
    }

    @Test fun `explicit disconnect does not promise automatic reconnection`() {
        val result = HomeConnectionPresentation.forState(configured, AncsConnectionState.Disconnected("requested by user"))
        assertEquals(R.string.connection_not_ready, result.titleRes)
        assertEquals(R.string.home_guidance_disconnected, result.guidanceRes)
        assertFalse(result.busy)
        assertNotEquals(R.string.home_guidance_retrying, result.guidanceRes)
    }

    @Test fun `configured idle waits for existing automatic startup`() {
        val result = HomeConnectionPresentation.forState(configured, AncsConnectionState.Idle)
        assertEquals(R.string.connection_not_ready, result.titleRes)
        assertEquals(R.string.home_guidance_idle, result.guidanceRes)
        assertNotEquals(R.string.home_guidance_retrying, result.guidanceRes)
    }

    @Test fun `sample sets deduplicate and cover every state`() {
        val titles = HomeConnectionPresentation.titleSamples
        val guidances = HomeConnectionPresentation.guidanceSamples
        assertEquals(titles.distinct().size, titles.size)
        assertEquals(guidances.distinct().size, guidances.size)
        assertTrue(titles.contains(R.string.connection_ready))
        assertTrue(titles.contains(R.string.connection_not_ready))
        assertTrue(guidances.contains(R.string.home_guidance_ready))
        assertTrue(guidances.contains(R.string.home_guidance_idle))
    }
}