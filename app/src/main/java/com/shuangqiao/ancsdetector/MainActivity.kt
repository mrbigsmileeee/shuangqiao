package com.shuangqiao.ancsdetector

import android.Manifest
import android.app.AlertDialog
import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.LinearLayout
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
import com.shuangqiao.ancsdetector.onboarding.BluetoothPermissionDisposition
import com.shuangqiao.ancsdetector.onboarding.BluetoothPermissionDispositionResolver
import com.shuangqiao.ancsdetector.onboarding.BluetoothPermissionFacts
import com.shuangqiao.ancsdetector.onboarding.NotificationPermissionRequestPolicy
import com.shuangqiao.ancsdetector.onboarding.OnboardingChrome
import com.shuangqiao.ancsdetector.onboarding.OnboardingConnectPlan
import com.shuangqiao.ancsdetector.onboarding.OnboardingStep
import com.shuangqiao.ancsdetector.onboarding.PermissionRequestHistory
import com.shuangqiao.ancsdetector.onboarding.onboardingDisplayName
import com.shuangqiao.ancsdetector.service.AncsConnectionService
import com.shuangqiao.ancsdetector.startup.DeviceSetupState
import com.shuangqiao.ancsdetector.startup.StartupAction
import com.shuangqiao.ancsdetector.ui.BluetoothPermissionPolicy
import com.shuangqiao.ancsdetector.ui.ConnectionAction
import com.shuangqiao.ancsdetector.ui.ConnectionUiPolicy
import com.shuangqiao.ancsdetector.ui.HistoryListAdapter
import com.shuangqiao.ancsdetector.ui.OtpCardState
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val viewModel: MainViewModel by viewModels()
    private val permissionHistory: PermissionRequestHistory
        get() = (application as ShuangqiaoApp).permissionRequestHistory

    private lateinit var onboardingContainer: LinearLayout
    private lateinit var mainContent: LinearLayout
    private lateinit var onboardingMessageText: TextView
    private lateinit var onboardingPrimaryButton: Button
    private lateinit var onboardingSettingsButton: Button
    private lateinit var onboardingDeviceList: ListView
    private lateinit var statusText: TextView
    private lateinit var selectedDeviceText: TextView
    private lateinit var latestOtpSourceText: TextView
    private lateinit var latestOtpCodeText: TextView
    private lateinit var latestOtpCountdownText: TextView
    private lateinit var latestOtpCopyButton: Button
    private lateinit var primaryActionButton: Button
    private lateinit var secondaryActionButton: Button
    private lateinit var disconnectButton: Button
    private lateinit var filterAllButton: Button
    private lateinit var filterOtpButton: Button
    private lateinit var filterWechatButton: Button
    private lateinit var filterQqButton: Button
    private lateinit var iphoneSettingsHelpButton: Button
    private lateinit var notificationSettingsButton: Button
    private lateinit var historyAdapter: HistoryListAdapter

    private var primaryAction: ConnectionAction? = null
    private var secondaryAction: ConnectionAction? = null
    private var onboardingPrimaryAction: (() -> Unit)? = null
    private var onboardingCandidates: List<BondedDeviceItem> = emptyList()
    private var pendingBluetoothAction: PendingBluetoothAction? = null
    private var bluetoothPermissionRequestPending = false
    private var bluetoothEnableRequestPending = false

    private val bluetoothPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        bluetoothPermissionRequestPending = false
        if (granted) {
            pendingBluetoothAction?.let(::ensureBluetoothReady) ?: applyStartupAction()
        } else {
            pendingBluetoothAction = null
            viewModel.onPermissionRequired()
            if (viewModel.deviceSetupState.value is DeviceSetupState.Unconfigured) {
                applyStartupAction()
            } else {
                statusText.text = getString(R.string.bluetooth_permission_denied)
                renderConnectionControls()
            }
        }
    }

    private val enableBluetoothLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) {
        bluetoothEnableRequestPending = false
        if (viewModel.isBluetoothEnabled) {
            pendingBluetoothAction?.let(::ensureBluetoothReady) ?: applyStartupAction()
        } else {
            applyStartupAction()
        }
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) {
        renderNotificationSettingsEntry()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        bindViews()
        bindActions()
        observeViewModel()
        applyStartupAction()
    }

    override fun onResume() {
        super.onResume()
        applyStartupAction()
        renderNotificationSettingsEntry()
    }

    private fun bindViews() {
        onboardingContainer = findViewById(R.id.onboardingContainer)
        mainContent = findViewById(R.id.mainContent)
        onboardingMessageText = findViewById(R.id.onboardingMessageText)
        onboardingPrimaryButton = findViewById(R.id.onboardingPrimaryButton)
        onboardingSettingsButton = findViewById(R.id.onboardingSettingsButton)
        onboardingDeviceList = findViewById(R.id.onboardingDeviceList)
        statusText = findViewById(R.id.statusText)
        selectedDeviceText = findViewById(R.id.selectedDeviceText)
        latestOtpSourceText = findViewById(R.id.latestOtpSourceText)
        latestOtpCodeText = findViewById(R.id.latestOtpCodeText)
        latestOtpCountdownText = findViewById(R.id.latestOtpCountdownText)
        latestOtpCopyButton = findViewById(R.id.latestOtpCopyButton)
        primaryActionButton = findViewById(R.id.primaryActionButton)
        secondaryActionButton = findViewById(R.id.secondaryActionButton)
        disconnectButton = findViewById(R.id.disconnectButton)
        filterAllButton = findViewById(R.id.filterAllButton)
        filterOtpButton = findViewById(R.id.filterOtpButton)
        filterWechatButton = findViewById(R.id.filterWechatButton)
        filterQqButton = findViewById(R.id.filterQqButton)
        iphoneSettingsHelpButton = findViewById(R.id.iphoneSettingsHelpButton)
        notificationSettingsButton = findViewById(R.id.notificationSettingsButton)

        historyAdapter = HistoryListAdapter(this) { record ->
            showCopyResult(viewModel.copyOtp(record.id))
        }
        findViewById<ListView>(R.id.historyListView).apply {
            adapter = historyAdapter
            emptyView = findViewById(R.id.historyEmptyText)
        }
        onboardingDeviceList.setOnItemClickListener { _, _, position, _ ->
            onboardingCandidates.getOrNull(position)?.let(::connectOnboardingDevice)
        }
    }

    private fun bindActions() {
        onboardingPrimaryButton.setOnClickListener { onboardingPrimaryAction?.invoke() }
        onboardingSettingsButton.setOnClickListener { openBluetoothSettings() }
        primaryActionButton.setOnClickListener { primaryAction?.let(::performConnectionAction) }
        secondaryActionButton.setOnClickListener { secondaryAction?.let(::performConnectionAction) }
        disconnectButton.setOnClickListener {
            pendingBluetoothAction = null
            viewModel.disconnectByUser()
            stopService(Intent(this, AncsConnectionService::class.java))
            renderConnectionControls()
        }
        iphoneSettingsHelpButton.setOnClickListener { showIphoneSettingsHelp() }
        notificationSettingsButton.setOnClickListener { openNotificationSettings() }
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
                        renderConnectionControls()
                    }
                }
                launch {
                    viewModel.deviceSetupState.collect { setupState ->
                        renderSelectedDevice(setupState)
                        applyStartupAction()
                    }
                }
                launch { viewModel.historyRecords.collect(historyAdapter::submitList) }
                launch { viewModel.selectedFilter.collect(::renderFilter) }
                launch { viewModel.otpCardState.collect(::renderOtpCard) }
            }
        }
    }

    private fun applyStartupAction() {
        val onboardingStep = viewModel.resolveOnboardingStep(resolveBluetoothPermissionDisposition())
        renderOnboarding(onboardingStep)
        if (onboardingStep !is OnboardingStep.NotRequired) return

        if (!viewModel.hasBluetoothAdapter) {
            statusText.text = getString(R.string.bluetooth_unavailable)
            return
        }

        when (val action = viewModel.resolveStartupAction(hasConnectPermission())) {
            StartupAction.ShowSetup,
            is StartupAction.ShowNeedsRepair,
            StartupAction.NoOp,
            -> renderConnectionControls()

            StartupAction.RequestBluetoothPermission -> {
                if (permissionHistory.wasBluetoothPermissionRequested()) {
                    viewModel.onPermissionRequired()
                    renderConnectionControls()
                } else {
                    requestBluetoothPermission()
                }
            }
            StartupAction.RequestBluetoothEnable -> requestBluetoothEnable()
            is StartupAction.RestoreAndConnect -> {
                viewModel.prepareRememberedConnection(action.device)
                    .onSuccess { startPreparedConnection() }
                    .onFailure(::showConnectionFailure)
            }
        }
    }

    private fun resolveBluetoothPermissionDisposition(): BluetoothPermissionDisposition {
        val permission = BluetoothPermissionPolicy.runtimePermissions().singleOrNull()
        val applicable = permission != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
        return BluetoothPermissionDispositionResolver.resolve(
            BluetoothPermissionFacts(
                permissionApplicable = applicable,
                granted = !applicable || checkSelfPermission(permission!!) == PackageManager.PERMISSION_GRANTED,
                requestedBefore = permissionHistory.wasBluetoothPermissionRequested(),
                canShowRationale = applicable && shouldShowRequestPermissionRationale(permission!!),
            ),
        )
    }

    private fun renderOnboarding(step: OnboardingStep) {
        val chrome = OnboardingChrome.forStep(step)
        onboardingContainer.visibility = visibility(chrome.wizard)
        mainContent.visibility = visibility(chrome.mainContent)
        if (!chrome.wizard) return

        onboardingPrimaryAction = null
        onboardingCandidates = emptyList()
        onboardingPrimaryButton.visibility = View.GONE
        onboardingSettingsButton.visibility = View.GONE
        onboardingDeviceList.visibility = View.GONE

        when (step) {
            OnboardingStep.NotRequired -> Unit
            OnboardingStep.BluetoothUnavailable -> {
                onboardingMessageText.setText(R.string.onboarding_unavailable_message)
            }
            OnboardingStep.GrantBluetoothPermission -> {
                onboardingMessageText.setText(R.string.onboarding_bluetooth_permission_message)
                showOnboardingPrimary(R.string.onboarding_allow_bluetooth, ::requestBluetoothPermission)
            }
            OnboardingStep.BluetoothPermissionPermanentlyDenied -> {
                onboardingMessageText.setText(R.string.onboarding_permission_settings_message)
                showOnboardingPrimary(R.string.onboarding_open_app_settings, ::openApplicationSettings)
            }
            OnboardingStep.EnableBluetooth -> {
                onboardingMessageText.setText(R.string.onboarding_enable_bluetooth_message)
                showOnboardingPrimary(R.string.onboarding_enable_bluetooth, ::requestBluetoothEnable)
            }
            OnboardingStep.PairIphoneInSystemSettings -> {
                onboardingMessageText.setText(R.string.onboarding_pair_message)
                showOnboardingPrimary(R.string.onboarding_open_bluetooth_settings, ::openBluetoothSettings)
            }
            is OnboardingStep.SelectIphoneDevice -> {
                onboardingMessageText.setText(R.string.onboarding_select_message)
                onboardingCandidates = step.candidates
                onboardingDeviceList.adapter = ArrayAdapter(
                    this,
                    android.R.layout.simple_list_item_1,
                    step.candidates.map(BondedDeviceItem::onboardingDisplayName),
                )
                onboardingDeviceList.visibility = View.VISIBLE
                onboardingSettingsButton.visibility = View.VISIBLE
            }
        }
    }

    private fun showOnboardingPrimary(textRes: Int, action: () -> Unit) {
        onboardingPrimaryAction = action
        onboardingPrimaryButton.setText(textRes)
        onboardingPrimaryButton.visibility = View.VISIBLE
    }

    private fun connectOnboardingDevice(device: BondedDeviceItem) {
        val outcome = OnboardingConnectPlan.execute(
            notificationPermissionNeeded = shouldRequestNotificationPermission(),
            rememberAndPrepareConnection = { viewModel.rememberAndPrepareConnection(device) },
            startConnectionService = ::startConnectionService,
            requestNotificationPermission = ::requestNotificationPermission,
        )
        outcome.failure?.let(::showConnectionFailure)
    }

    private fun performConnectionAction(action: ConnectionAction) {
        when (action) {
            ConnectionAction.SetupIphone -> ensureBluetoothReady(PendingBluetoothAction.SHOW_DEVICES)
            ConnectionAction.RetryConnection -> retryConnection()
            ConnectionAction.RePair -> openBluetoothSettingsForRepair()
        }
    }

    private fun retryConnection() {
        if (!hasConnectPermission()) {
            when (resolveBluetoothPermissionDisposition()) {
                BluetoothPermissionDisposition.MustOpenSettings -> openApplicationSettings()
                BluetoothPermissionDisposition.CanRequest -> requestBluetoothPermission()
                BluetoothPermissionDisposition.Granted -> Unit
            }
            return
        }
        if (!viewModel.isBluetoothEnabled) {
            requestBluetoothEnable()
            return
        }
        if (viewModel.state.value == AncsConnectionState.ReconnectPaused) {
            viewModel.retryAfterPause()
            return
        }
        viewModel.retryConfiguredConnection()
            .onSuccess { startPreparedConnection() }
            .onFailure(::showConnectionFailure)
    }

    private fun ensureBluetoothReady(action: PendingBluetoothAction) {
        if (!viewModel.hasBluetoothAdapter) {
            statusText.text = getString(R.string.bluetooth_unavailable)
            return
        }
        if (!hasConnectPermission()) {
            pendingBluetoothAction = action
            requestBluetoothPermission()
            return
        }
        if (!viewModel.isBluetoothEnabled) {
            pendingBluetoothAction = action
            requestBluetoothEnable()
            return
        }
        pendingBluetoothAction = null
        when (action) {
            PendingBluetoothAction.SHOW_DEVICES -> showBondedDevicePicker()
        }
    }

    private fun requestBluetoothPermission() {
        if (bluetoothPermissionRequestPending) return
        bluetoothPermissionRequestPending = true
        permissionHistory.markBluetoothPermissionRequested()
        bluetoothPermissionLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT)
    }

    private fun requestBluetoothEnable() {
        if (bluetoothEnableRequestPending) return
        bluetoothEnableRequestPending = true
        enableBluetoothLauncher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
    }

    private fun showBondedDevicePicker() {
        val devices = viewModel.bondedDevices()
        if (devices.isEmpty()) {
            statusText.text = getString(R.string.no_bonded_devices)
            openBluetoothSettings()
            return
        }

        AlertDialog.Builder(this)
            .setTitle(R.string.choose_bonded_device)
            .setItems(devices.map(BondedDeviceItem::onboardingDisplayName).toTypedArray()) { _, which ->
                viewModel.rememberAndPrepareConnection(devices[which])
                    .onSuccess { startPreparedConnection() }
                    .onFailure(::showConnectionFailure)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun startPreparedConnection() {
        startConnectionService()
            .onSuccess { requestNotificationPermissionIfNeeded() }
            .onFailure(::showConnectionFailure)
    }

    private fun shouldRequestNotificationPermission(): Boolean = NotificationPermissionRequestPolicy.shouldRequest(
        permissionApplicable = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU,
        granted = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED,
        requestedBefore = permissionHistory.wasNotificationPermissionRequested(),
    )

    private fun requestNotificationPermissionIfNeeded() {
        if (shouldRequestNotificationPermission()) requestNotificationPermission()
    }

    private fun requestNotificationPermission() {
        permissionHistory.markNotificationPermissionRequested()
        notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    private fun startConnectionService(): Result<Unit> = runCatching {
        startForegroundService(Intent(this, AncsConnectionService::class.java))
        Unit
    }.onFailure {
        viewModel.abortConnection(getString(R.string.connection_service_start_failed))
    }
    private fun openBluetoothSettingsForRepair() {
        viewModel.clearRememberedDeviceForRepair()
        openBluetoothSettings()
    }

    private fun openBluetoothSettings() {
        startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
    }

    private fun openApplicationSettings() {
        startActivity(
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:$packageName")
            },
        )
    }

    private fun openNotificationSettings() {
        startActivity(
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
            },
        )
    }

    private fun showIphoneSettingsHelp() {
        AlertDialog.Builder(this)
            .setTitle(R.string.iphone_settings_help)
            .setMessage(R.string.iphone_settings_help_message)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun showConnectionFailure(error: Throwable) {
        statusText.text = error.message ?: getString(R.string.connection_failed)
    }

    private fun renderSelectedDevice(state: DeviceSetupState) {
        selectedDeviceText.text = when (state) {
            DeviceSetupState.Unconfigured -> getString(R.string.no_device_selected)
            is DeviceSetupState.Configured -> state.device.label ?: getString(R.string.iphone_configured)
            is DeviceSetupState.NeedsRepair -> getString(R.string.device_needs_repair)
        }
    }

    private fun renderConnectionControls() {
        val controls = ConnectionUiPolicy.controls(
            setupState = viewModel.deviceSetupState.value,
            connectionState = viewModel.state.value,
        )
        primaryAction = controls.primaryAction
        secondaryAction = controls.secondaryAction
        renderActionButton(primaryActionButton, controls.primaryAction)
        renderActionButton(secondaryActionButton, controls.secondaryAction)
        disconnectButton.visibility = visibility(controls.disconnectVisible)
        renderNotificationSettingsEntry()
    }

    private fun renderNotificationSettingsEntry() {
        val show = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
            permissionHistory.wasNotificationPermissionRequested()
        notificationSettingsButton.visibility = visibility(show)
    }

    private fun renderActionButton(button: Button, action: ConnectionAction?) {
        button.visibility = visibility(action != null)
        button.text = when (action) {
            ConnectionAction.SetupIphone -> getString(R.string.setup_iphone)
            ConnectionAction.RetryConnection -> getString(R.string.retry_connection)
            ConnectionAction.RePair -> getString(R.string.repair_iphone)
            null -> ""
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

    private fun hasConnectPermission(): Boolean {
        val permission = BluetoothPermissionPolicy.runtimePermissions().singleOrNull() ?: return true
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
    }

    private fun visibility(visible: Boolean): Int = if (visible) View.VISIBLE else View.GONE

    private enum class PendingBluetoothAction {
        SHOW_DEVICES,
    }
}
