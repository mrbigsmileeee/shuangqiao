package com.shuangqiao.ancsdetector

import android.Manifest
import android.app.AlertDialog
import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.shuangqiao.ancsdetector.bluetooth.AncsConnectionState
import com.shuangqiao.ancsdetector.service.AncsConnectionService
import com.shuangqiao.ancsdetector.ui.BluetoothPermissionPolicy
import com.shuangqiao.ancsdetector.ui.ConnectionUiPolicy
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

class MainActivity : ComponentActivity() {
    private val viewModel: MainViewModel by viewModels()

    private lateinit var statusText: TextView
    private lateinit var selectedDeviceText: TextView
    private lateinit var logText: TextView
    private lateinit var connectButton: Button
    private lateinit var disconnectButton: Button
    private var selectedAddress: String? = null
    private var pendingBluetoothAction: PendingBluetoothAction? = null
    private var notificationPermissionPending = false

    private val bluetoothPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        val action = pendingBluetoothAction
        pendingBluetoothAction = null
        if (granted && action != null) {
            continueBluetoothAction(action)
        } else if (!granted) {
            if (action == PendingBluetoothAction.CONNECT) {
                viewModel.onPermissionRequired()
            }
            statusText.text = getString(R.string.bluetooth_permission_denied)
        }
    }

    private val enableBluetoothLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) {
        val action = pendingBluetoothAction
        pendingBluetoothAction = null
        if (viewModel.isBluetoothEnabled && action != null) {
            continueBluetoothAction(action)
        } else if (!viewModel.isBluetoothEnabled) {
            statusText.text = getString(R.string.bluetooth_disabled)
        }
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) {
        if (notificationPermissionPending) {
            notificationPermissionPending = false
            startConnectionService()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        statusText = findViewById(R.id.statusText)
        selectedDeviceText = findViewById(R.id.selectedDeviceText)
        logText = findViewById(R.id.logText)
        connectButton = findViewById(R.id.connectButton)
        disconnectButton = findViewById(R.id.disconnectButton)

        findViewById<Button>(R.id.chooseDeviceButton).setOnClickListener {
            ensureBluetoothReady(PendingBluetoothAction.SHOW_DEVICES)
        }
        connectButton.setOnClickListener {
            ensureBluetoothReady(PendingBluetoothAction.CONNECT)
        }
        disconnectButton.setOnClickListener {
            pendingBluetoothAction = null
            notificationPermissionPending = false
            viewModel.disconnectByUser()
            stopService(Intent(this, AncsConnectionService::class.java))
            renderControls(viewModel.state.value)
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    viewModel.state.collect { state ->
                        statusText.text = getString(R.string.connection_state, state.label)
                        renderControls(state)
                    }
                }
                launch {
                    viewModel.logs.collect { entries ->
                        logText.text = entries.joinToString(separator = "\n") { entry ->
                            "${DateFormat.getTimeInstance().format(Date(entry.timestampMillis))}  ${entry.message}"
                        }
                    }
                }
            }
        }
    }

    private fun ensureBluetoothReady(action: PendingBluetoothAction) {
        if (!viewModel.hasBluetoothAdapter) {
            statusText.text = getString(R.string.bluetooth_unavailable)
            return
        }
        if (!hasConnectPermission()) {
            pendingBluetoothAction = action
            bluetoothPermissionLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT)
            return
        }
        if (!viewModel.isBluetoothEnabled) {
            pendingBluetoothAction = action
            enableBluetoothLauncher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
            return
        }
        continueBluetoothAction(action)
    }

    private fun continueBluetoothAction(action: PendingBluetoothAction) {
        when (action) {
            PendingBluetoothAction.SHOW_DEVICES -> showBondedDevicePicker()
            PendingBluetoothAction.CONNECT -> prepareAndStartConnection()
        }
    }

    private fun showBondedDevicePicker() {
        val devices = viewModel.bondedDevices()
        if (devices.isEmpty()) {
            statusText.text = getString(R.string.no_bonded_devices)
            return
        }

        AlertDialog.Builder(this)
            .setTitle(R.string.choose_bonded_device)
            .setItems(devices.map(BondedDeviceItem::label).toTypedArray()) { _, which ->
                val selected = devices[which]
                selectedAddress = selected.address
                selectedDeviceText.text = selected.label
                renderControls(viewModel.state.value)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun prepareAndStartConnection() {
        val address = selectedAddress ?: return
        viewModel.prepareConnection(address).onSuccess {
            renderControls(viewModel.state.value)
            requestNotificationPermissionOrStartService()
        }.onFailure { error ->
            statusText.text = error.message ?: getString(R.string.connection_failed)
        }
    }

    private fun requestNotificationPermissionOrStartService() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionPending = true
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            startConnectionService()
        }
    }

    private fun startConnectionService() {
        try {
            startForegroundService(Intent(this, AncsConnectionService::class.java))
        } catch (_: RuntimeException) {
            viewModel.abortConnection(getString(R.string.connection_service_start_failed))
        }
    }

    private fun renderControls(state: AncsConnectionState) {
        val controls = ConnectionUiPolicy.controls(
            state = state,
            hasSelectedDevice = selectedAddress != null,
        )
        connectButton.isEnabled = controls.connectEnabled
        disconnectButton.isEnabled = controls.disconnectEnabled
    }

    private fun hasConnectPermission(): Boolean {
        val permission = BluetoothPermissionPolicy.runtimePermissions().singleOrNull() ?: return true
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
    }

    private enum class PendingBluetoothAction {
        SHOW_DEVICES,
        CONNECT,
    }
}
