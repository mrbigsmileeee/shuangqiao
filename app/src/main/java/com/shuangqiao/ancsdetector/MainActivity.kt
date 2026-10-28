package com.shuangqiao.ancsdetector

import android.Manifest
import android.app.AlertDialog
import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.shuangqiao.ancsdetector.bluetooth.AncsConnectionState
import com.shuangqiao.ancsdetector.history.HistoryFilter
import com.shuangqiao.ancsdetector.service.AncsConnectionService
import com.shuangqiao.ancsdetector.ui.BluetoothPermissionPolicy
import com.shuangqiao.ancsdetector.ui.ConnectionUiPolicy
import com.shuangqiao.ancsdetector.ui.HistoryListAdapter
import com.shuangqiao.ancsdetector.ui.OtpCardState
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val viewModel: MainViewModel by viewModels()

    private lateinit var statusText: TextView
    private lateinit var selectedDeviceText: TextView
    private lateinit var latestOtpSourceText: TextView
    private lateinit var latestOtpCodeText: TextView
    private lateinit var latestOtpCountdownText: TextView
    private lateinit var latestOtpCopyButton: Button
    private lateinit var connectButton: Button
    private lateinit var disconnectButton: Button
    private lateinit var filterAllButton: Button
    private lateinit var filterOtpButton: Button
    private lateinit var filterWechatButton: Button
    private lateinit var filterQqButton: Button
    private lateinit var historyAdapter: HistoryListAdapter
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
        bindViews()
        bindActions()
        observeViewModel()
    }

    private fun bindViews() {
        statusText = findViewById(R.id.statusText)
        selectedDeviceText = findViewById(R.id.selectedDeviceText)
        latestOtpSourceText = findViewById(R.id.latestOtpSourceText)
        latestOtpCodeText = findViewById(R.id.latestOtpCodeText)
        latestOtpCountdownText = findViewById(R.id.latestOtpCountdownText)
        latestOtpCopyButton = findViewById(R.id.latestOtpCopyButton)
        connectButton = findViewById(R.id.connectButton)
        disconnectButton = findViewById(R.id.disconnectButton)
        filterAllButton = findViewById(R.id.filterAllButton)
        filterOtpButton = findViewById(R.id.filterOtpButton)
        filterWechatButton = findViewById(R.id.filterWechatButton)
        filterQqButton = findViewById(R.id.filterQqButton)

        historyAdapter = HistoryListAdapter(this) { record ->
            showCopyResult(viewModel.copyOtp(record.id))
        }
        findViewById<ListView>(R.id.historyListView).apply {
            adapter = historyAdapter
            emptyView = findViewById(R.id.historyEmptyText)
        }
    }

    private fun bindActions() {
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
        latestOtpCopyButton.setOnClickListener {
            val active = viewModel.otpCardState.value as? OtpCardState.Active ?: return@setOnClickListener
            showCopyResult(viewModel.copyOtp(active.record.id))
        }
        filterAllButton.setOnClickListener { viewModel.setFilter(HistoryFilter.ALL) }
        filterOtpButton.setOnClickListener { viewModel.setFilter(HistoryFilter.OTP) }
        filterWechatButton.setOnClickListener { viewModel.setFilter(HistoryFilter.WECHAT) }
        filterQqButton.setOnClickListener { viewModel.setFilter(HistoryFilter.QQ) }
    }

    private fun observeViewModel() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    viewModel.state.collect { state ->
                        statusText.text = getString(R.string.connection_state, state.label)
                        renderControls(state)
                    }
                }
                launch {
                    viewModel.historyRecords.collect(historyAdapter::submitList)
                }
                launch {
                    viewModel.selectedFilter.collect(::renderFilter)
                }
                launch {
                    viewModel.otpCardState.collect(::renderOtpCard)
                }
            }
        }
    }

    private fun renderOtpCard(state: OtpCardState) {
        when (state) {
            OtpCardState.Empty -> {
                latestOtpSourceText.text = getString(R.string.latest_otp_title)
                latestOtpCodeText.text = getString(R.string.no_otp_yet)
                latestOtpCountdownText.text = getString(R.string.auto_copy_hint)
                latestOtpCopyButton.isEnabled = false
            }
            is OtpCardState.Active -> {
                latestOtpSourceText.text = state.record.source
                latestOtpCodeText.text = state.record.otp.orEmpty()
                latestOtpCountdownText.text = getString(R.string.otp_remaining_seconds, state.remainingSeconds)
                latestOtpCopyButton.isEnabled = true
            }
            is OtpCardState.Expired -> {
                latestOtpSourceText.text = state.record.source
                latestOtpCodeText.text = state.record.otp.orEmpty()
                latestOtpCountdownText.text = getString(R.string.otp_copy_expired)
                latestOtpCopyButton.isEnabled = false
            }
        }
    }

    private fun renderFilter(selected: HistoryFilter) {
        filterAllButton.isEnabled = selected != HistoryFilter.ALL
        filterOtpButton.isEnabled = selected != HistoryFilter.OTP
        filterWechatButton.isEnabled = selected != HistoryFilter.WECHAT
        filterQqButton.isEnabled = selected != HistoryFilter.QQ
    }

    private fun showCopyResult(copied: Boolean) {
        Toast.makeText(
            this,
            if (copied) R.string.otp_copied else R.string.otp_copy_failed,
            Toast.LENGTH_SHORT,
        ).show()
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