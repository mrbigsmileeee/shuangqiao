package com.shuangqiao.ancsdetector.ui

import androidx.annotation.StringRes
import com.shuangqiao.ancsdetector.R
import com.shuangqiao.ancsdetector.bluetooth.AncsConnectionState
import com.shuangqiao.ancsdetector.startup.DeviceSetupState

enum class HomeConnectionTone { CONNECTED, NEUTRAL, ATTENTION }

/** Display-only projection. Never starts a connection, requests permission, or changes pairing. */
data class HomeConnectionPresentation(
    @StringRes val titleRes: Int,
    @StringRes val guidanceRes: Int,
    val tone: HomeConnectionTone = HomeConnectionTone.NEUTRAL,
    val busy: Boolean = false,
) {
    companion object {
        private val repair = HomeConnectionPresentation(R.string.home_state_repair, R.string.home_guidance_repair, HomeConnectionTone.ATTENTION)
        private val setup = HomeConnectionPresentation(R.string.connection_not_ready, R.string.home_guidance_setup)
        private val ready = HomeConnectionPresentation(R.string.connection_ready, R.string.home_guidance_ready, HomeConnectionTone.CONNECTED)
        private val connecting = HomeConnectionPresentation(R.string.home_state_connecting, R.string.home_guidance_connecting, busy = true)
        private val retrying = HomeConnectionPresentation(R.string.home_state_retrying, R.string.home_guidance_retrying, busy = true)
        private val bluetoothOff = HomeConnectionPresentation(R.string.connection_not_ready, R.string.home_guidance_bluetooth_off, HomeConnectionTone.ATTENTION)
        private val permission = HomeConnectionPresentation(R.string.connection_not_ready, R.string.home_guidance_permission, HomeConnectionTone.ATTENTION)
        private val failed = HomeConnectionPresentation(R.string.connection_not_ready, R.string.home_guidance_failed, HomeConnectionTone.ATTENTION)
        private val disconnected = HomeConnectionPresentation(R.string.connection_not_ready, R.string.home_guidance_disconnected)
        private val idle = HomeConnectionPresentation(R.string.connection_not_ready, R.string.home_guidance_idle)
        private val pairingFailed = HomeConnectionPresentation(
            R.string.home_state_pairing_failed,
            R.string.home_guidance_pairing_failed,
            HomeConnectionTone.ATTENTION,
        )
        private val pairingNeedsVerification = HomeConnectionPresentation(
            R.string.home_state_pairing_needs_verification,
            R.string.home_guidance_pairing_needs_verification,
            HomeConnectionTone.ATTENTION,
        )
        private val presentations = listOf(
            repair, setup, ready, connecting, retrying, bluetoothOff,
            permission, failed, disconnected, idle, pairingFailed, pairingNeedsVerification,
        )

        // The renderer resolves these resource ids in the active locale and measures the tallest
        // resolved case, reserving height rather than clipping large text or shifting cards when
        // the connection state changes. Locale changes recreate the activity, so these resolve
        // against the freshly applied locale.
        val titleSamples: List<Int> get() = presentations.map { it.titleRes }.distinct()
        val guidanceSamples: List<Int> get() = presentations.map { it.guidanceRes }.distinct()

        fun forState(setupState: DeviceSetupState, state: AncsConnectionState): HomeConnectionPresentation {
            if (setupState is DeviceSetupState.NeedsRepair) return repair
            if (setupState is DeviceSetupState.Unconfigured) return setup
            return when (state) {
                AncsConnectionState.Ready -> ready
                AncsConnectionState.Connecting, AncsConnectionState.DiscoveringServices,
                AncsConnectionState.Subscribing -> connecting
                is AncsConnectionState.WaitingToRetry -> retrying
                AncsConnectionState.BluetoothOff -> bluetoothOff
                AncsConnectionState.PermissionRequired -> permission
                AncsConnectionState.ReconnectPaused, is AncsConnectionState.Failed -> failed
                is AncsConnectionState.Disconnected -> disconnected
                AncsConnectionState.PairingFailed -> pairingFailed
                AncsConnectionState.PairingNeedsVerification -> pairingNeedsVerification
                AncsConnectionState.Idle -> idle
            }
        }
    }
}