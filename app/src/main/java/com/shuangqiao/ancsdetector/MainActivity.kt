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
import com.shuangqiao.ancsdetector.ui.BluetoothPermissionPolicy
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

class MainActivity : ComponentActivity() {
    private val viewModel: MainViewModel by viewModels()

    private lateinit var statusText: TextView
    private lateinit var selectedDeviceText: TextView
    private lateinit var logText: TextView
    private lateinit var connectButton: Button
    private var selectedAddress: String? = null

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            showBondedDevicePicker()
        } else {
            statusText.text = getString(R.string.bluetooth_permission_denied)
        }
    }

    private val enableBluetoothLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) {
        if (viewModel.isBluetoothEnabled) {
            showBondedDevicePicker()
        } else {
            statusText.text = getString(R.string.bluetooth_disabled)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        statusText = findViewById(R.id.statusText)
        selectedDeviceText = findViewById(R.id.selectedDeviceText)
        logText = findViewById(R.id.logText)
        connectButton = findViewById(R.id.connectButton)

        findViewById<Button>(R.id.chooseDeviceButton).setOnClickListener {
            ensureReadyAndShowDevices()
        }
        connectButton.setOnClickListener {
            val address = selectedAddress ?: return@setOnClickListener
            viewModel.connect(address).onFailure { error ->
                statusText.text = error.message ?: getString(R.string.connection_failed)
            }
        }
        findViewById<Button>(R.id.disconnectButton).setOnClickListener {
            viewModel.disconnect()
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    viewModel.state.collect { state ->
                        statusText.text = getString(R.string.connection_state, state.label)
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

    private fun ensureReadyAndShowDevices() {
        if (!viewModel.hasBluetoothAdapter) {
            statusText.text = getString(R.string.bluetooth_unavailable)
            return
        }
        if (!hasConnectPermission()) {
            permissionLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT)
            return
        }
        if (!viewModel.isBluetoothEnabled) {
            enableBluetoothLauncher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
            return
        }
        showBondedDevicePicker()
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
                connectButton.isEnabled = true
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun hasConnectPermission(): Boolean {
        val permission = BluetoothPermissionPolicy.runtimePermissions().singleOrNull() ?: return true
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
    }
}
