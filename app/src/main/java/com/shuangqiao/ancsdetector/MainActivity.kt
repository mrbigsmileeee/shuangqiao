package com.shuangqiao.ancsdetector

import android.Manifest
import android.animation.AnimatorSet
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.app.AlertDialog
import android.app.Dialog
import android.bluetooth.BluetoothAdapter
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.content.pm.PackageManager
import android.graphics.Color
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.IntentFilter
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.Editable
import android.text.Layout
import android.text.StaticLayout
import android.text.TextWatcher
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.Window
import android.view.WindowManager
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.LinearInterpolator
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.PopupMenu
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.annotation.StringRes
import com.shuangqiao.ancsdetector.onboarding.DeviceSelectAdapter
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.shuangqiao.ancsdetector.bluetooth.AncsConnectionState
import com.shuangqiao.ancsdetector.device.UnpairFeatureGate
import com.shuangqiao.ancsdetector.device.UnpairOutcomeRenderer
import com.shuangqiao.ancsdetector.device.UnpairRunOutcome
import com.shuangqiao.ancsdetector.history.AppSource
import com.shuangqiao.ancsdetector.history.CustomChipAction
import com.shuangqiao.ancsdetector.history.EmptyHistoryKind
import com.shuangqiao.ancsdetector.history.EmptyHistoryPolicy
import com.shuangqiao.ancsdetector.history.FilterBarState
import com.shuangqiao.ancsdetector.history.FilterSelection
import com.shuangqiao.ancsdetector.history.SourceDialogPolicy
import com.shuangqiao.ancsdetector.localization.LanguageSettings
import com.shuangqiao.ancsdetector.onboarding.BluetoothPermissionDisposition
import com.shuangqiao.ancsdetector.onboarding.BluetoothPermissionDispositionResolver
import com.shuangqiao.ancsdetector.onboarding.BluetoothPermissionFacts
import com.shuangqiao.ancsdetector.onboarding.NotificationPermissionRequestPolicy
import com.shuangqiao.ancsdetector.onboarding.OnboardingChrome
import com.shuangqiao.ancsdetector.onboarding.OnboardingConnectPlan
import com.shuangqiao.ancsdetector.onboarding.OnboardingStep
import com.shuangqiao.ancsdetector.onboarding.PermissionRequestHistory
import com.shuangqiao.ancsdetector.onboarding.onboardingDisplayName
import com.shuangqiao.ancsdetector.privacy.OtpVisibilityPolicy
import com.shuangqiao.ancsdetector.privacy.PrivacyPreferencesStore
import com.shuangqiao.ancsdetector.selfcheck.ConnectionSelfCheck
import com.shuangqiao.ancsdetector.selfcheck.SelfCheckCopy
import com.shuangqiao.ancsdetector.selfcheck.SelfCheckInputs
import com.shuangqiao.ancsdetector.selfcheck.SelfCheckResult
import com.shuangqiao.ancsdetector.service.AncsConnectionService
import com.shuangqiao.ancsdetector.startup.BondedDeviceSnapshot
import com.shuangqiao.ancsdetector.startup.DeviceSetupState
import com.shuangqiao.ancsdetector.startup.StartupAction
import com.shuangqiao.ancsdetector.ui.BluetoothPermissionPolicy
import com.shuangqiao.ancsdetector.ui.ConnectionAction
import com.shuangqiao.ancsdetector.ui.ConnectionToggleAction
import com.shuangqiao.ancsdetector.ui.ConnectionToggleControls
import com.shuangqiao.ancsdetector.ui.ConnectionTogglePolicy
import com.shuangqiao.ancsdetector.ui.DeviceSelectionPolicy
import com.shuangqiao.ancsdetector.ui.HistoryListAdapter
import com.shuangqiao.ancsdetector.ui.HomeConnectionPresentation
import com.shuangqiao.ancsdetector.ui.HomeConnectionTone
import com.shuangqiao.ancsdetector.ui.OtpCardMask
import com.shuangqiao.ancsdetector.ui.OtpCardSource
import com.shuangqiao.ancsdetector.ui.OtpCardState
import com.shuangqiao.ancsdetector.ui.OtpMascotExpression
import com.shuangqiao.ancsdetector.ui.SourceLabels
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val viewModel: MainViewModel by viewModels()
    private val permissionHistory: PermissionRequestHistory
        get() = (application as ShuangqiaoApp).permissionRequestHistory
    private val agreementPreferencesStore
        get() = (application as ShuangqiaoApp).agreementPreferencesStore
    private var agreementFlowStarted = false
    private var agreementsAcceptedForSession = false

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LanguageSettings.wrapBaseContext(newBase))
    }

    private lateinit var onboardingContainer: LinearLayout
    private lateinit var mainContent: LinearLayout
    private lateinit var onboardingMessageText: TextView
    private lateinit var onboardingPrimaryButton: Button
    private lateinit var onboardingSettingsButton: Button
    private lateinit var onboardingDeviceList: ListView
    private lateinit var devicePickerScreen: LinearLayout
    private lateinit var devicePickerList: LinearLayout
    private lateinit var devicePickerEmpty: TextView
    private lateinit var devicePickerBluetoothButton: Button
    private var devicePickerVisible = false
    /** 设备列表来源状态：区分「确认 0 台」与「读不到」，后者不可表述为「没有设备」。 */
    private enum class BondedListState { AVAILABLE, UNAVAILABLE, BLUETOOTH_OFF }
    private var bondedListState: BondedListState = BondedListState.AVAILABLE
    private var devicePickerReturnToOnboarding = false
    private var devicePickerPreviousScreen: View? = null
    private var devicePickerSelectedAddress: String? = null
    private lateinit var statusText: TextView
    private lateinit var selectedDeviceText: TextView
    private lateinit var latestOtpSourceText: TextView
    private lateinit var latestOtpCodeText: TextView
    private lateinit var latestOtpCountdownText: TextView
    private lateinit var latestOtpCopyButton: Button
    private lateinit var otpMascot: ImageView
    private var renderedMascot: OtpMascotExpression? = null
    private lateinit var primaryActionButton: Button
    private lateinit var deviceSelector: LinearLayout
    private lateinit var deviceSelectorText: TextView
    private lateinit var deviceSelectorArrow: ImageView
    private lateinit var filterOtpButton: Button
    private lateinit var filterDynamicArea: LinearLayout
    private lateinit var searchInput: EditText
    private lateinit var searchClearButton: Button
    private lateinit var clearHistoryButton: Button
    private lateinit var moreButton: ImageButton
    private lateinit var connectionGuidanceText: TextView
    private lateinit var connectionStatusIcon: ImageView
    private lateinit var connectionStatusBadge: View
    private lateinit var connectionStatusRing: ImageView
    private lateinit var statusPill: TextView
    private lateinit var statusSubline: TextView
    private lateinit var connectionActionNote: TextView
    private var busyAnimator: AnimatorSet? = null
    /** 连接中转圈动画的防抖：过滤 Failed→WaitingToRetry 同步抖动，避免动画反复重建。 */
    private val busyDebounce = com.shuangqiao.ancsdetector.ui.BusyIndicatorDebounce()
    private lateinit var historyEmptyMessage: View
    private lateinit var historyEmptyText: TextView
    private var notificationSettingsVisible = false
    private lateinit var historyAdapter: HistoryListAdapter
    private lateinit var historyListView: ListView
    private lateinit var historyExpandButton: Button
    /** 用户点过「展开」显示全部后，不再因新记录重新出现「展开」按钮。 */
    private var historyExpandedAll = false

    /** 隐私显示开关（默认开启＝默认打码）；持久化在独立偏好文件中。 */
    private val privacyPreferencesStore: PrivacyPreferencesStore
        get() = (application as ShuangqiaoApp).privacyPreferencesStore
    private val otpVisibility = OtpVisibilityPolicy()
    private val privacyRefreshHandler = Handler(Looper.getMainLooper())

    /**
     * 设备选择页在系统配对返回后的刷新。原因：从「选择设备」跳系统蓝牙设置完成配对后，
     * onResume 触发早于系统绑定表更新，同步读 bondedDevices() 会漏掉刚配好的设备；
     * 同时监听 BOND_STATE_CHANGED 兜住「返回时 picker 已可见」的场景。
     */
    private var bondStateReceiverRegistered = false
    private val bondStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != BluetoothDevice.ACTION_BOND_STATE_CHANGED) return
            onBondStateChangedForPicker()
        }
    }
    // 延迟重读只刷新一次，不再排下一次，避免与 onBondStateChangedForPicker 形成循环。
    private val devicePickerRefreshRunnable = Runnable { refreshDevicePickerOnce() }
    /** 「复制后打码」状态键 = 记录 ID（非验证码文本）：点卡片右下角「复制」成功后，
     *  该记录进入打码态；新记录（含同码新记录）ID 不同自然默认明文；Activity 重建后恢复明文。 */
    private var latestOtpMaskedRecordId: String? = null
    // 到期后重绘最新卡片与历史列表，让明文自动回到打码态。
    private val privacyRefreshRunnable = Runnable {
        renderOtpCard(viewModel.otpCardState.value)
        if (::historyAdapter.isInitialized) historyAdapter.notifyDataSetChanged()
        schedulePrivacyRefresh()
    }
    // 当前显示中的弹窗：返回导航（系统返回键 / 边缘右滑）统一先关闭它。
    private var currentDialog: android.app.Dialog? = null

    private var onboardingPrimaryAction: (() -> Unit)? = null
    private var onboardingCandidates: List<BondedDeviceItem> = emptyList()
    private var pendingBluetoothAction: PendingBluetoothAction? = null
    private var bluetoothPermissionRequestPending = false
    private var bluetoothEnableRequestPending = false
    // 设备下拉当前数据（避免监听器回调时重复查询）
    private var spinnerDevices: List<BondedDeviceItem> = emptyList()

    // 边缘右滑返回手势状态（从左缘起手、水平右滑超过屏宽 1/4 触发返回）
    private var edgeDownX = 0f
    private var edgeDownY = 0f
    private var edgeTracking = false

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
                connectionGuidanceText.text = getString(R.string.bluetooth_permission_denied)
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
        if (agreementPreferencesStore.isCurrentVersionAccepted()) {
            agreementsAcceptedForSession = true
            applyStartupAction()
        } else {
            showFirstRunAgreements()
        }
        // 系统返回键 / 返回手势：逐层关闭中间层（弹窗 → 操作面板），最终落回主页；
        // 仅当已处于主页且无任何中间层（本次为 no-op）时才执行标准退出。
        // 监听绑定状态变化：系统设置里完成配对后返回本页时，及时重建设备列表。
        if (!bondStateReceiverRegistered) {
            val filter = IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(bondStateReceiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                registerReceiver(bondStateReceiver, filter)
            }
            bondStateReceiverRegistered = true
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(enabled = true) {
            override fun handleOnBackPressed() {
                if (!agreementsAcceptedForSession) {
                    finish()
                    return
                }
                val dialog = currentDialog
                if (dialog != null && dialog.isShowing) {
                    dialog.dismiss()
                    currentDialog = null
                    return
                }
                if (devicePickerVisible) {
                    hideDevicePicker()
                    return
                }
                if (::historyAdapter.isInitialized && historyAdapter.hasOpenPanel()) {
                    historyAdapter.closeActive()
                    return
                }
                if (navigateToHome()) finish()
            }
        })
    }

    override fun onResume() {
        super.onResume()
        if (!agreementsAcceptedForSession) {
            if (!agreementFlowStarted && !agreementPreferencesStore.isCurrentVersionAccepted()) {
                showFirstRunAgreements()
            }
            return
        }
        if (devicePickerVisible) {
            if (hasConnectPermission() && viewModel.isBluetoothEnabled) {
                // 回到前台重新核对：读系统列表并同步来源状态，读不到不误报「没有设备」。
                val read = viewModel.readBondedDevices()
                bondedListState = if (read.isFailure) {
                    BondedListState.UNAVAILABLE
                } else {
                    BondedListState.AVAILABLE
                }
                showDevicePickerScreen(read.getOrDefault(emptyList()))
                // 从系统蓝牙设置返回时，绑定表更新可能晚于 onResume，延迟重读一次兜底。
                refreshDevicePickerAfterBondDelay()
            } else {
                bondedListState = if (!viewModel.isBluetoothEnabled) {
                    BondedListState.BLUETOOTH_OFF
                } else {
                    BondedListState.UNAVAILABLE
                }
                showDevicePickerScreen(emptyList())
            }
            return
        }
        val pending = pendingBluetoothAction
        if (pending != null && !bluetoothPermissionRequestPending && !bluetoothEnableRequestPending && hasConnectPermission()) {
            ensureBluetoothReady(pending)
        } else {
            applyStartupAction()
        }
        renderNotificationSettingsEntry()
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        // 不拦截事件，仅观察：左缘起手右滑超过阈值时触发「回主页」（不再走系统返回，
        // 避免在主页上一返回就直接退出 App）。落点在历史列表内则不启动边缘追踪，
        // 让列表行自身的左滑/右滑手势正常工作（修复窗口级边缘手势抢先的冲突）。
        edgeSwipe(event, shouldStart = { !isInsideHistoryList(it) }) { navigateToHome() }
        return super.dispatchTouchEvent(event)
    }

    /** 让弹窗也支持左缘右滑关闭。 */
    private fun AlertDialog.enableEdgeSwipeDismiss() {
        window?.decorView?.setOnTouchListener { _, event ->
            edgeSwipe(event) { dismiss() }
        }
    }

    /** 记录当前显示中的弹窗，供返回导航统一关闭；dismiss 时自动清除引用。 */
    private fun AlertDialog.trackDismiss(): AlertDialog = apply {
        currentDialog = this
        setOnDismissListener {
            if (currentDialog === this) currentDialog = null
        }
    }

    /** 判断事件落点是否在历史列表的屏幕矩形内（矩形含列表头部区域）。 */
    private fun isInsideHistoryList(event: MotionEvent): Boolean {
        if (!::historyListView.isInitialized) return false
        val loc = IntArray(2)
        historyListView.getLocationOnScreen(loc)
        val x = event.rawX
        val y = event.rawY
        return x >= loc[0] && x < loc[0] + historyListView.width &&
            y >= loc[1] && y < loc[1] + historyListView.height
    }

    /**
     * 统一的「回主页」导航：先关闭中间层（弹窗、滑开的操作面板），最终落在主页。
     *
     * @return true 表示调用时已在主页且无任何中间层（本次调用为幂等 no-op）。
     */
    private fun navigateToHome(): Boolean {
        val dialog = currentDialog
        if (dialog?.isShowing == true) dialog.dismiss()
        currentDialog = null
        if (::historyAdapter.isInitialized) historyAdapter.closeActive()
        if (onboardingContainer.visibility == View.VISIBLE) {
            // 引导页可见性由 OnboardingChrome(OnboardingStep) 状态驱动（步骤推导自蓝牙/权限状态），
            // 目前没有安全的「跳过/完成引导」入口；硬切可见性会被下一次状态渲染覆盖，
            // 故保持引导页现状，仅确保弹窗与操作面板已关闭。
            return false
        }
        return true
    }

    /**
     * 左缘右滑手势：ACTION_DOWN 落在屏幕左缘 12% 内开始追踪；右滑超过屏宽 25%、
     * 且横向位移不小于纵向位移时触发回调。返回 true 表示这次事件属于该手势，应被消费。
     * @param shouldStart 额外的启动门控（如列表区域内不启动），默认总是允许。
     */
    private fun edgeSwipe(
        event: MotionEvent,
        shouldStart: (MotionEvent) -> Boolean = { true },
        onTrigger: () -> Unit,
    ): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val edgePx = resources.displayMetrics.widthPixels * EDGE_SWIPE_EDGE_FRACTION
                edgeTracking = event.rawX <= edgePx && shouldStart(event)
                if (edgeTracking) {
                    edgeDownX = event.rawX
                    edgeDownY = event.rawY
                }
                return edgeTracking
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (!edgeTracking) return false
                edgeTracking = false
                val dx = event.rawX - edgeDownX
                val dy = event.rawY - edgeDownY
                val minDx = resources.displayMetrics.widthPixels * EDGE_SWIPE_MIN_FRACTION
                if (dx >= minDx && Math.abs(dy) <= dx) {
                    onTrigger()
                    return true
                }
                return false
            }

            else -> return edgeTracking
        }
    }

    private fun bindViews() {
        onboardingContainer = findViewById(R.id.onboardingContainer)
        mainContent = findViewById(R.id.mainContent)
        onboardingMessageText = findViewById(R.id.onboardingMessageText)
        onboardingPrimaryButton = findViewById(R.id.onboardingPrimaryButton)
        onboardingSettingsButton = findViewById(R.id.onboardingSettingsButton)
        onboardingDeviceList = findViewById(R.id.onboardingDeviceList)
        devicePickerScreen = findViewById(R.id.devicePickerScreen)
        devicePickerList = findViewById(R.id.devicePickerList)
        devicePickerEmpty = findViewById(R.id.devicePickerEmpty)
        devicePickerBluetoothButton = findViewById(R.id.devicePickerBluetoothButton)
        historyListView = findViewById(R.id.historyListView)
        val historyList = historyListView
        // 滚动条常驻：内容超出高度时始终可见，便于拖拽查看更早记录
        historyList.isScrollbarFadingEnabled = false
        // A single scrolling surface keeps history reachable on small screens and large fonts.
        val header = layoutInflater.inflate(R.layout.view_home_header, historyList, false)
        historyList.addHeaderView(header, null, false)
        statusText = header.findViewById(R.id.statusText)
        selectedDeviceText = header.findViewById(R.id.selectedDeviceText)
        latestOtpSourceText = header.findViewById(R.id.latestOtpSourceText)
        latestOtpCodeText = header.findViewById(R.id.latestOtpCodeText)
        latestOtpCountdownText = header.findViewById(R.id.latestOtpCountdownText)
        latestOtpCopyButton = header.findViewById(R.id.latestOtpCopyButton)
        otpMascot = header.findViewById(R.id.otpMascot)
        primaryActionButton = header.findViewById(R.id.primaryActionButton)
        deviceSelector = header.findViewById(R.id.deviceSelector)
        deviceSelectorText = header.findViewById(R.id.deviceSelectorText)
        deviceSelectorArrow = header.findViewById(R.id.deviceSelectorArrow)
        filterOtpButton = header.findViewById(R.id.filterOtpButton)
        filterDynamicArea = header.findViewById(R.id.filterDynamicArea)
        searchInput = header.findViewById(R.id.searchInput)
        searchClearButton = header.findViewById(R.id.searchClearButton)
        // 搜索词是会话级的（ViewModel 持有）：重建界面时回填输入框，但不重新派发状态。
        searchInput.setText(viewModel.searchQuery.value)
        searchClearButton.visibility = visibility(viewModel.searchQuery.value.isNotEmpty())
        clearHistoryButton = header.findViewById(R.id.clearHistoryButton)
        moreButton = findViewById(R.id.moreButton)
        connectionGuidanceText = header.findViewById(R.id.connectionGuidanceText)
        connectionStatusIcon = header.findViewById(R.id.connectionStatusIcon)
        connectionStatusBadge = header.findViewById(R.id.connectionStatusBadge)
        connectionStatusRing = header.findViewById(R.id.connectionStatusRing)
        statusPill = header.findViewById(R.id.statusPill)
        statusSubline = header.findViewById(R.id.statusSubline)
        connectionActionNote = header.findViewById(R.id.connectionActionNote)
        historyEmptyMessage = header.findViewById(R.id.historyEmptyMessage)
        historyEmptyText = header.findViewById(R.id.historyEmptyText)
        // 状态标题不再预留「所有标题样本中最长那条」的高度（fix：已连接时标题与设备名之间
        // 出现一大块空白）。旧写法按首次布局宽度用 StaticLayout 量最长标题（如「配对状态需要核对」，
        // 在窄文字列会折成 2 行），把 minHeight 撑成两行；短标题「已连接」下方就多出一整行空白，
        // 且结果受布局时序影响、时有时无。标题改为按实际内容高度，与设备名保持原有 4dp 间距。
        // 说明文字仍保留预留：它本就是多行段落，预留可避免状态切换时卡片高度跳动。
        reserveStatusTextHeight(connectionGuidanceText, HomeConnectionPresentation.guidanceSamples)

        historyAdapter = HistoryListAdapter(
            context = this,
            onCopyOtp = { record -> showCopyResult(viewModel.copyOtp(record.id)) },
            onDelete = { record ->
                viewModel.deleteHistory(record.id)
                historyAdapter.closeActive()
                Toast.makeText(this, R.string.history_deleted, Toast.LENGTH_SHORT).show()
            },
            onTogglePin = { record ->
                val pin = !record.pinned
                viewModel.setPinned(record.id, pin)
                historyAdapter.closeActive()
                Toast.makeText(
                    this,
                    if (pin) R.string.history_pinned else R.string.history_unpinned,
                    Toast.LENGTH_SHORT,
                ).show()
            },
        )
        val expandDensity = resources.displayMetrics.density
        historyExpandButton = Button(this).apply {
            isAllCaps = false
            minHeight = (48 * expandDensity).toInt()
            setTextColor(getColor(R.color.tonal_button_text))
            background = getDrawable(R.drawable.bg_button_capsule)
            visibility = View.GONE
            setOnClickListener {
                historyExpandedAll = true
                historyAdapter.setVisibleLimit(Int.MAX_VALUE)
                visibility = View.GONE
            }
        }
        historyList.addFooterView(historyExpandButton, null, false)
        historyList.adapter = historyAdapter
        historyList.setOnScrollListener(object : android.widget.AbsListView.OnScrollListener {
            override fun onScrollStateChanged(view: android.widget.AbsListView?, scrollState: Int) {
                if (scrollState != android.widget.AbsListView.OnScrollListener.SCROLL_STATE_IDLE) {
                    historyAdapter.closeActive()
                }
            }

            override fun onScroll(
                view: android.widget.AbsListView?,
                firstVisibleItem: Int,
                visibleItemCount: Int,
                totalItemCount: Int,
            ) = Unit
        })
        onboardingDeviceList.setOnItemClickListener { _, _, position, _ ->
            onboardingCandidates.getOrNull(position)?.let(::connectOnboardingDevice)
        }
    }

    private fun bindActions() {
        onboardingPrimaryButton.setOnClickListener { onboardingPrimaryAction?.invoke() }
        onboardingSettingsButton.setOnClickListener { openBluetoothSettings() }
        devicePickerBluetoothButton.setOnClickListener { openBluetoothSettings() }
        primaryActionButton.setOnClickListener {
            val controls = ConnectionTogglePolicy.controls(viewModel.deviceSetupState.value, viewModel.state.value)
            when (controls.action) {
                ConnectionToggleAction.Disconnect -> disconnectCurrentConnection()
                ConnectionToggleAction.Connect -> performConnectionAction(
                    when (viewModel.deviceSetupState.value) {
                        DeviceSetupState.Unconfigured -> ConnectionAction.SetupIphone
                        is DeviceSetupState.NeedsRepair -> ConnectionAction.RePair
                        is DeviceSetupState.Configured ->
                            // 配对记录已定性消失（BOND_NONE）：主按钮走「检查配对」，
                            // 不走 RetryConnection 的盲连（会撞 MISSING 又翻回 PairingFailed）。
                            if (viewModel.state.value == AncsConnectionState.PairingNeedsVerification) {
                                ConnectionAction.CheckPairing
                            } else {
                                ConnectionAction.RetryConnection
                            }
                    },
                )
            }
        }
        deviceSelector.setOnClickListener { if (deviceSelector.isEnabled) showDevicePicker() }
        moreButton.setOnClickListener { showMoreMenu() }
        clearHistoryButton.setOnClickListener { confirmClearHistory() }
        latestOtpCopyButton.setOnClickListener {
            val record = when (val state = viewModel.otpCardState.value) {
                is OtpCardState.Active -> state.record
                is OtpCardState.Available -> state.record
                is OtpCardState.Expired, OtpCardState.Empty -> return@setOnClickListener
            }
            val copied = viewModel.copyOtp(record.id)
            showCopyResult(copied)
            if (copied) {
                latestOtpCopyButton.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
                latestOtpMaskedRecordId = record.id
                renderOtpCard(viewModel.otpCardState.value)
            }
        }
        // 点击最新验证码：若正处「复制后打码」态，恢复显示明文；默认本就明文。
        latestOtpCodeText.setOnClickListener { revealLatestOtp() }
        filterOtpButton.setOnClickListener { viewModel.setFilterOtp() }
        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit

            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit

            override fun afterTextChanged(s: Editable?) {
                viewModel.setSearchQuery(s?.toString().orEmpty())
                searchClearButton.visibility = visibility(!s.isNullOrEmpty())
            }
        })
        searchInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                dismissSearchKeyboard()
                true
            } else {
                false
            }
        }
        searchClearButton.setOnClickListener {
            searchInput.setText("")
            viewModel.setSearchQuery("")
            searchClearButton.visibility = View.GONE
        }
    }

    private fun observeViewModel() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    viewModel.state.collect {
                        renderConnectionControls()
                    }
                }
                launch {
                    viewModel.deviceSetupState.collect { setupState ->
                        renderSelectedDevice(setupState)
                        // 设备选择页在前台时不要被启动协调流程抢走页面（例如删掉正在用的
                        // 设备后记忆被清空，否则会立刻跳去首次引导页打断选择流程）。
                        if (!devicePickerVisible) applyStartupAction()
                    }
                }
                launch {
                    viewModel.historyRecords.collect { records ->
                        historyAdapter.submitList(records)
                        historyEmptyMessage.visibility = visibility(records.isEmpty())
                        updateHistoryExpand(records.size)
                        historyEmptyText.setText(
                            emptyHistoryTextRes(
                                viewModel.filterBarState.value.selection,
                                viewModel.searchQuery.value,
                            ),
                        )
                    }
                }
                launch { viewModel.unpairResults.collect(::renderUnpairResult) }
                launch { viewModel.filterBarState.collect(::renderFilterRow) }
                launch { viewModel.otpCardState.collect(::renderOtpCard) }
            }
        }
    }

    private fun showFirstRunAgreements() {
        if (agreementFlowStarted || isFinishing) return
        agreementFlowStarted = true
        showAgreementDialog(
            requireAccept = true,
            onAccept = {
                agreementPreferencesStore.acceptCurrentVersion()
                agreementsAcceptedForSession = true
                applyStartupAction()
            },
            onDecline = ::finish,
        )
    }

    private fun agreementContent(): String = buildString {
        append(getString(R.string.user_agreement_title)).append("\n")
        append(getString(R.string.user_agreement_body)).append("\n\n")
        append(getString(R.string.privacy_policy_title)).append("\n")
        append(getString(R.string.privacy_policy_body))
    }

    private fun showAgreementDialog(
        requireAccept: Boolean,
        onAccept: () -> Unit,
        onDecline: (() -> Unit)? = null,
    ) {
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.agreement_title)
            .setMessage(agreementContent())
            .create()
        if (requireAccept) {
            dialog.setCancelable(false)
            dialog.setCanceledOnTouchOutside(false)
            dialog.setButton(AlertDialog.BUTTON_POSITIVE, getString(R.string.agreement_accept)) { _, _ ->
                dialog.dismiss()
                onAccept()
            }
            dialog.setButton(AlertDialog.BUTTON_NEGATIVE, getString(R.string.agreement_decline)) { _, _ ->
                dialog.dismiss()
                onDecline?.invoke()
            }
        } else {
            dialog.setButton(AlertDialog.BUTTON_POSITIVE, getString(android.R.string.ok)) { _, _ ->
                dialog.dismiss()
            }
        }
        dialog.show()
        dialog.trackDismiss()
    }

    private fun showAgreementForReview() {
        AlertDialog.Builder(this)
            .setTitle(R.string.agreement_title)
            .setMessage(agreementContent())
            .setPositiveButton(android.R.string.ok, null)
            .show()
            .trackDismiss()
    }

    private fun applyStartupAction() {
        if (!agreementsAcceptedForSession) return
        val onboardingStep = viewModel.resolveOnboardingStep(resolveBluetoothPermissionDisposition())
        renderOnboarding(onboardingStep)
        if (onboardingStep !is OnboardingStep.NotRequired) return

        if (!viewModel.hasBluetoothAdapter) {
            connectionGuidanceText.text = getString(R.string.bluetooth_unavailable)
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
                onboardingDeviceList.adapter = DeviceSelectAdapter(this, step.candidates)
                onboardingDeviceList.visibility = View.VISIBLE
                onboardingSettingsButton.visibility = View.VISIBLE
                showDevicePickerScreen(step.candidates)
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
            // 用户在引导流程里亲手点选了这台设备：这是明确的新意愿。
            startConnectionService = { startConnectionService(userInitiated = true) },
            requestNotificationPermission = ::requestNotificationPermission,
        )
        outcome.failure?.let(::showConnectionFailure)
    }

    private fun performConnectionAction(action: ConnectionAction) {
        when (action) {
            ConnectionAction.SetupIphone -> ensureBluetoothReady(PendingBluetoothAction.SHOW_DEVICES)
            ConnectionAction.RetryConnection -> retryConnection()
            ConnectionAction.RePair -> openBluetoothSettingsForRepair()
            ConnectionAction.CheckPairing -> openBluetoothSettingsForVerification()
        }
    }

    private fun retryConnection() {
        if (!hasConnectPermission()) {
            pendingBluetoothAction = PendingBluetoothAction.RETRY_CONNECTION
            when (resolveBluetoothPermissionDisposition()) {
                BluetoothPermissionDisposition.MustOpenSettings -> openApplicationSettings()
                BluetoothPermissionDisposition.CanRequest -> requestBluetoothPermission()
                BluetoothPermissionDisposition.Granted -> Unit
            }
            return
        }
        if (!viewModel.isBluetoothEnabled) {
            pendingBluetoothAction = PendingBluetoothAction.RETRY_CONNECTION
            requestBluetoothEnable()
            return
        }
        pendingBluetoothAction = null
        if (viewModel.state.value == AncsConnectionState.ReconnectPaused) {
            viewModel.retryAfterPause()
            return
        }
        viewModel.retryConfiguredConnection()
            .onSuccess { startPreparedConnection(userInitiated = true) }
            .onFailure(::showConnectionFailure)
    }

    private fun ensureBluetoothReady(action: PendingBluetoothAction) {
        if (!viewModel.hasBluetoothAdapter) {
            connectionGuidanceText.text = getString(R.string.bluetooth_unavailable)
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
            PendingBluetoothAction.RETRY_CONNECTION -> retryConnection()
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
        // 每次进入设备页都重新读系统列表；同时刷新来源状态，避免沿用上一次的「确认 0 台」文案。
        val available = hasConnectPermission() && viewModel.isBluetoothEnabled
        val read = if (available) viewModel.readBondedDevices() else null
        bondedListState = when {
            !viewModel.isBluetoothEnabled -> BondedListState.BLUETOOTH_OFF
            read == null || read.isFailure -> BondedListState.UNAVAILABLE
            else -> BondedListState.AVAILABLE
        }
        // bondedDevices() 是 readBondedDevices() 的兼容包装：读不到时同样返回空列表。
        // 状态已由上面的 read 单独标记，空态文案不会把「读不到」误说成「没有设备」。
        val devices = viewModel.bondedDevices()
        showDevicePickerScreen(devices)
    }

    private fun startPreparedConnection(userInitiated: Boolean = false) {
        startConnectionService(userInitiated)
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

    /**
     * 启动连接服务。
     *
     * [userInitiated] 只允许在**用户确实点选设备、或点了重试**时为 true。
     * 冷启动、`onResume` 自动恢复、开机广播与 START_STICKY 重建都是自动路径，
     * 一旦也给 true，仓库里「配对状态未确认前不许自动连接」的守卫就被绕过，
     * 等于把未闭环的解绑当成已解决（fix9 P1-1）。
     */
    private fun startConnectionService(userInitiated: Boolean = false): Result<Unit> = runCatching {
        // 004249 发布阻断：缺 BLUETOOTH_CONNECT 时绝不进入 startForegroundService，
        // 否则 Service 内 stopSelf 后未提升前台，系统约 4-5 秒抛
        // ForegroundServiceDidNotStartInTimeException 杀进程（151746 模拟器双向印证）。
        if (com.shuangqiao.ancsdetector.startup.ForegroundServiceStartPolicy
            .decide(hasConnectPermission()) ==
            com.shuangqiao.ancsdetector.startup.ForegroundServiceStartPolicy.Decision.SKIP_MISSING_PERMISSION
        ) {
            throw IllegalStateException("BLUETOOTH_CONNECT not granted; skip FGS start")
        }
        val intent = Intent(this, AncsConnectionService::class.java)
        if (userInitiated) {
            intent.putExtra(AncsConnectionService.EXTRA_USER_INITIATED, true)
        }
        startForegroundService(intent)
        Unit
    }.onFailure {
        viewModel.abortConnection(getString(R.string.connection_service_start_failed))
    }
    private fun openBluetoothSettingsForRepair() {
        viewModel.clearRememberedDeviceForRepair()
        openBluetoothSettings()
    }

    /**
     * Codex 设计②：「配对状态需要核对」的修复入口。
     * 与 [openBluetoothSettingsForRepair] 刻意不同：**不清除 App 记住的设备**——
     * 用户重新配对后，服务要凭记住的地址做身份匹配（BOND_BONDED 广播）自动接回；
     * 这里也绝不自动「忽略此设备」、不删除任何系统配对。
     */
    private fun openBluetoothSettingsForVerification() {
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
            .trackDismiss()
            .enableEdgeSwipeDismiss()
    }

    private fun showConnectionSelfCheck() {
        val savedDevice = viewModel.savedDevice()
        val snapshots = if (hasConnectPermission()) {
            viewModel.bondedDevices().map { BondedDeviceSnapshot(address = it.address, label = it.name) }
        } else {
            emptyList()
        }
        val health = (application as ShuangqiaoApp).connectionHealthMonitor.snapshot()
        val result = ConnectionSelfCheck.resolve(
            inputs = SelfCheckInputs(
                isBluetoothEnabled = viewModel.isBluetoothEnabled,
                hasBluetoothConnectPermission = hasConnectPermission(),
                savedDevice = savedDevice,
                bondedDevices = snapshots,
                connectionState = viewModel.state.value,
                lastReadyTime = health.lastReadyTime,
                lastAncsEventTime = health.lastAncsEventTime,
                lastGattError = health.lastGattError,
                lastGattErrorTime = health.lastGattErrorTime,
            ),
            nowMillis = System.currentTimeMillis(),
        )

        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.self_check_title)
            .setMessage(SelfCheckCopy.forResult(result))
            .setPositiveButton(SelfCheckCopy.primaryActionLabel(result)) { _, _ ->
                performSelfCheckPrimaryAction(result)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
            .trackDismiss()
        dialog.enableEdgeSwipeDismiss()
    }

    private fun performSelfCheckPrimaryAction(result: SelfCheckResult) {
        when (result) {
            SelfCheckResult.AdviseEnableBluetooth -> requestBluetoothEnable()
            SelfCheckResult.AdviseGrantPermission -> requestBluetoothPermission()
            SelfCheckResult.AdviseSetup -> ensureBluetoothReady(PendingBluetoothAction.SHOW_DEVICES)
            SelfCheckResult.AdviseRetry -> retryConnection()
            SelfCheckResult.AdviseRePair -> openBluetoothSettingsForRepair()
            SelfCheckResult.AllGood,
            SelfCheckResult.AdviseCheckIphoneForeground,
            -> Unit
        }
    }

    private fun showConnectionFailure(error: Throwable) {
        renderConnectionControls()
        connectionGuidanceText.setText(R.string.connection_failed)
    }

    private fun renderSelectedDevice(state: DeviceSetupState) {
        selectedDeviceText.text = when (state) {
            DeviceSetupState.Unconfigured -> getString(R.string.no_device_selected)
            is DeviceSetupState.Configured -> state.device.label ?: getString(R.string.iphone_configured)
            is DeviceSetupState.NeedsRepair -> state.staleDevice.label ?: getString(R.string.iphone_configured)
        }
    }

    private fun renderConnectionControls() {
        val bar = ConnectionTogglePolicy.controls(viewModel.deviceSetupState.value, viewModel.state.value)
        primaryActionButton.setText(
            when {
                bar.action == ConnectionToggleAction.Disconnect -> R.string.home_disconnect
                // Codex 设计②：需要核对态主按钮文案是「检查配对」，不是「尝试连接」。
                viewModel.state.value == AncsConnectionState.PairingNeedsVerification -> R.string.check_pairing
                else -> R.string.try_connection
            },
        )
        primaryActionButton.isEnabled = bar.enabled
        rebindDeviceSpinner(bar.deviceSelectorEnabled)
        renderConnectionPresentation(bar)
        renderNotificationSettingsEntry()
    }

    private fun rebindDeviceSpinner(selectorEnabled: Boolean) {
        val permitted = hasConnectPermission()
        val btOn = viewModel.isBluetoothEnabled
        val read = if (permitted && btOn) viewModel.readBondedDevices() else null
        bondedListState = when {
            !btOn -> BondedListState.BLUETOOTH_OFF
            read == null || read.isFailure -> BondedListState.UNAVAILABLE
            else -> BondedListState.AVAILABLE
        }
        val devices = read?.getOrDefault(emptyList()) ?: emptyList()
        if (devices != spinnerDevices) {
            spinnerDevices = devices
        }
        // 闭合态始终显示「选择设备」占位（保持原 Spinner 首项提示语义），下拉箭头紧跟其后两个字符宽。
        deviceSelectorText.text = getString(R.string.select_device)
        val enabled = selectorEnabled && permitted && btOn
        deviceSelector.isEnabled = enabled
        deviceSelectorArrow.isEnabled = enabled
        deviceSelectorText.alpha = if (enabled) 1f else 0.6f
        deviceSelector.contentDescription = getString(R.string.select_device)
    }

    private fun showDevicePicker() {
        val devices = spinnerDevices
        showDevicePickerScreen(devices)
    }

    /**
     * 从系统公开接口重读并刷新设备页，同步更新列表来源状态。
     * 读取失败/蓝牙关闭不伪装成「没有设备」，也不显示任何未确认设备。
     */
    private fun refreshDevicePickerFromSystem() {
        val read = if (hasConnectPermission() && viewModel.isBluetoothEnabled) {
            viewModel.readBondedDevices()
        } else {
            null
        }
        bondedListState = when {
            !viewModel.isBluetoothEnabled -> BondedListState.BLUETOOTH_OFF
            read == null || read.isFailure -> BondedListState.UNAVAILABLE
            else -> BondedListState.AVAILABLE
        }
        val devices = read?.getOrDefault(emptyList()) ?: emptyList()
        spinnerDevices = devices
        showDevicePickerScreen(devices)
    }

    /**
     * 绑定状态变化时刷新列表：只在设备选择页可见时动作，避免在主界面误触发。
     * 收到 BOND_BONDED 时绑定表可能尚未完全写入，故附带一次有界延迟重读。
     */
    private fun onBondStateChangedForPicker() {
        if (!devicePickerVisible) return
        // 保留公开接口读取与列表重建的字面调用，同时用 readBondedDevices 区分读不到与 0 台。
        val read = if (hasConnectPermission() && viewModel.isBluetoothEnabled) {
            viewModel.readBondedDevices()
        } else null
        bondedListState = when {
            !viewModel.isBluetoothEnabled -> BondedListState.BLUETOOTH_OFF
            read == null || read.isFailure -> BondedListState.UNAVAILABLE
            else -> BondedListState.AVAILABLE
        }
        showDevicePickerScreen(read?.getOrDefault(emptyList()) ?: viewModel.bondedDevices())
        refreshDevicePickerAfterBondDelay()
    }

    /** 有界延迟重读一次：覆盖「广播/onResume 早于系统绑定表更新」的窗口。 */
    private fun refreshDevicePickerAfterBondDelay() {
        privacyRefreshHandler.removeCallbacks(devicePickerRefreshRunnable)
        privacyRefreshHandler.postDelayed(devicePickerRefreshRunnable, 300L)
    }

    /** 只刷新列表，不再排延迟，防止递归。 */
    private fun refreshDevicePickerOnce() {
        if (!devicePickerVisible) return
        refreshDevicePickerFromSystem()
    }

    private fun showDevicePickerScreen(devices: List<BondedDeviceItem>) {
        if (!devicePickerVisible) {
            devicePickerPreviousScreen = when {
                onboardingContainer.visibility == View.VISIBLE -> onboardingContainer
                else -> mainContent
            }
            devicePickerReturnToOnboarding = devicePickerPreviousScreen === onboardingContainer
        }
        devicePickerSelectedAddress = (viewModel.deviceSetupState.value as? DeviceSetupState.Configured)
            ?.device?.address
        devicePickerList.removeAllViews()
        devicePickerList.visibility = if (devices.isEmpty()) View.GONE else View.VISIBLE
        devicePickerEmpty.visibility = if (devices.isEmpty()) View.VISIBLE else View.GONE
        // 空态必须如实区分「读不到」与「确实 0 台」；不把权限不足/蓝牙关闭/读取异常说成没有设备。
        devicePickerEmpty.text = getString(
            when (bondedListState) {
                BondedListState.BLUETOOTH_OFF -> R.string.device_picker_unavailable_bluetooth_off
                BondedListState.UNAVAILABLE -> R.string.device_picker_unavailable_read
                BondedListState.AVAILABLE -> R.string.device_picker_empty_confirmed
            },
        )
        val rowHeight = (90 * resources.displayMetrics.density).toInt()
        val gap = (10 * resources.displayMetrics.density).toInt()
        devices.forEachIndexed { index, device ->
            val row = layoutInflater.inflate(R.layout.item_device_select, devicePickerList, false)
            val selected = device.address == devicePickerSelectedAddress
            row.setBackgroundResource(if (selected) R.drawable.bg_device_picker_selected else R.drawable.bg_surface_card)
            row.minimumHeight = rowHeight
            row.setPadding(dp(20), 0, dp(20), 0)
            val icon = row.findViewById<ImageView>(R.id.deviceIcon)
            icon.layoutParams = LinearLayout.LayoutParams(dp(32), dp(64)).apply {
                marginEnd = dp(20)
            }
            icon.setImageResource(
                if (device.isIphoneNamed) {
                    R.drawable.ic_iphone_dynamic_island
                } else {
                    R.drawable.ic_device_phone
                },
            )
            row.findViewById<TextView>(R.id.deviceName).text = device.onboardingDisplayName()
            val stateLabel = TextView(this).apply {
                text = getString(R.string.bonded_device_status)
                setTextColor(getColor(R.color.text_secondary))
                textSize = 13f
            }
            val textColumn = row.findViewById<LinearLayout>(R.id.deviceTextColumn)
            textColumn.addView(stateLabel)
            val selectedIndicator = row.findViewById<ImageView>(R.id.deviceSelectedIndicator)
            selectedIndicator.visibility = View.VISIBLE
            selectedIndicator.setImageResource(if (selected) R.drawable.ic_device_selected else R.drawable.ic_device_unselected)
            row.setOnClickListener {
                devicePickerSelectedAddress = device.address
                if (devicePickerReturnToOnboarding) {
                    connectOnboardingDevice(device)
                    devicePickerReturnToOnboarding = false
                } else {
                    switchToDevice(device)
                }
                hideDevicePickerAfterSelection()
            }
            // 真实系统解绑未签收（V1 候选版不开放）：整条长按入口不安装，不是装好后弹提示。
            // 只藏按钮不够，业务层与生产端口另有闸门，见 UnpairFeatureGate。
            if (UnpairFeatureGate.entryVisible()) {
                row.setOnLongClickListener {
                    confirmRemoveBond(device)
                    true
                }
            }
            val params = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, rowHeight)
            if (index > 0) params.topMargin = gap
            devicePickerList.addView(row, params)
        }
        devicePickerVisible = true
        mainContent.visibility = View.GONE
        onboardingContainer.visibility = View.GONE
        devicePickerScreen.visibility = View.VISIBLE
    }

    private fun hideDevicePicker() {
        if (!devicePickerVisible) return
        devicePickerVisible = false
        devicePickerScreen.visibility = View.GONE
        if (devicePickerReturnToOnboarding) {
            onboardingContainer.visibility = View.VISIBLE
            mainContent.visibility = View.GONE
        } else {
            mainContent.visibility = View.VISIBLE
        }
        devicePickerPreviousScreen = null
        if (!devicePickerReturnToOnboarding && viewModel.deviceSetupState.value is DeviceSetupState.Unconfigured) {
            // 曾在设备页删掉了当前设备的配对：记忆已清空，重新走一次引导，引导重新配对。
            applyStartupAction()
        }
    }

    private fun hideDevicePickerAfterSelection() {
        devicePickerVisible = false
        devicePickerReturnToOnboarding = false
        devicePickerScreen.visibility = View.GONE
        mainContent.visibility = View.VISIBLE
    }

    /**
     * 自绘的 Material Design 3 消息对话框。
     *
     * 项目没有引入 `com.google.android.material` 依赖（引入会连带替换整套主题），
     * 所以这里按 M3 规范自绘：28dp 圆角白色 surface、标题/正文层级、右对齐文字按钮、
     * 破坏性动作使用错误色，背景 32% 遮罩 + 透明窗口底色避免出现直角底衬。
     */
    private fun showMaterialDialog(
        title: CharSequence,
        message: CharSequence,
        confirmLabel: CharSequence,
        confirmColor: Int,
        showCancel: Boolean = true,
        onConfirm: (() -> Unit)? = null,
    ): Dialog {
        val dialog = Dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setContentView(R.layout.dialog_material_message)
        dialog.setCanceledOnTouchOutside(true)

        dialog.findViewById<TextView>(R.id.dialogTitle).text = title
        dialog.findViewById<TextView>(R.id.dialogMessage).text = message

        val cancelButton = dialog.findViewById<Button>(R.id.dialogCancel)
        cancelButton.text = getString(android.R.string.cancel)
        cancelButton.setTextColor(getColor(R.color.primary))
        cancelButton.setOnClickListener { dialog.dismiss() }
        // 纯告知型弹窗（如解绑成功）不设「取消」：没有可取消的决定，只有确认。
        if (!showCancel) cancelButton.visibility = View.GONE

        val confirmButton = dialog.findViewById<Button>(R.id.dialogConfirm)
        confirmButton.text = confirmLabel
        confirmButton.setTextColor(confirmColor)
        confirmButton.setOnClickListener {
            dialog.dismiss()
            onConfirm?.invoke()
        }

        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setDimAmount(0.32f)
            // 窗口宽度在 show() 之前定稿：让对话框第一帧就是最终宽度。
            // 旧写法在 OnShowListener 里才 setLayout，此时窗口已显示并开始入场动画，
            // 二次 setLayout 触发重新测量/重定位，肉眼看到对话框「往左弹一下」。
            // 只改设置时机，不改宽度值、布局、文案或配色。
            setLayout(dialogWidthPixels(), WindowManager.LayoutParams.WRAP_CONTENT)
        }
        currentDialog = dialog
        dialog.setOnDismissListener { if (currentDialog === dialog) currentDialog = null }
        dialog.show()
        return dialog
    }

    /** M3 对话框宽度：屏宽 86% 与 360dp 取小值，两侧始终留出遮罩边距。 */
    private fun dialogWidthPixels(): Int =
        minOf(dp(360), (resources.displayMetrics.widthPixels * 0.86f).toInt())

    /** 长按设备行：先确认，再在应用内直接删除系统蓝牙配对，不必跳去系统设置。 */
    private fun confirmRemoveBond(device: BondedDeviceItem) {
        showMaterialDialog(
            title = getString(R.string.unpair_device_title),
            message = getString(R.string.unpair_device_message, device.onboardingDisplayName()),
            confirmLabel = getString(R.string.unpair_device_confirm),
            confirmColor = getColor(R.color.action_destructive),
        ) { performRemoveBond(device) }
    }

    private fun performRemoveBond(device: BondedDeviceItem) {
        // 第二道闸门：即使有人从别的路径直接调到确认对话框，也不向系统提交解绑请求。
        if (!UnpairFeatureGate.executionAllowed()) return
        // 只发请求，结果由 viewModel.unpairResults 回传；界面重建不会取消等待。
        viewModel.requestUnpair(device.address)
    }

    private fun renderUnpairResult(event: MainViewModel.UnpairResultEvent) {
        val device = currentBondedDevices()
            .firstOrNull { it.address.equals(event.address, ignoreCase = true) }
            ?: BondedDeviceItem(event.address, event.address)
        if (event.busy) {
            // 并发请求被拒：明确告知，不静默丢弃，也不排队。
            Toast.makeText(this@MainActivity, getString(R.string.unpair_device_busy), Toast.LENGTH_SHORT).show()
            return
        }
        val outcome = event.outcome
        if (outcome == null) {
            // 整次运行失败（异常）。恢复依据没写进磁盘的，配对完好、绝不可让用户去系统设置删。
            if (event.recoveryUnavailable) {
                showUnpairAbortedWithoutRecovery(device)
            } else {
                showRemoveBondFailure(device)
            }
            return
        }
        // 统一渲染：UI 不自己按 outcome 分支猜文案，一律经 UnpairOutcomeRenderer 取四语实际可见文本。
        // PROCEEDED → 成功弹窗（用户 2026-11-17 要求：Toast 只有 2 秒太易错过）；REFUSED → NONE（无提示）；
        // 其余失败态 → 已替换好设备名的真实文案。
        val message = UnpairOutcomeRenderer.render(outcome, viewModel.unpairStringProvider, device.onboardingDisplayName())
        if (message == null) {
            // PROCEEDED：系统解绑请求已提交，成功弹窗明确告知（不再是 2 秒即逝的 Toast）。
            if (outcome is UnpairRunOutcome.PROCEEDED) {
                showMaterialDialog(
                    title = getString(R.string.unpair_device_done_title),
                    message = getString(R.string.unpair_device_done, device.onboardingDisplayName()),
                    confirmLabel = getString(android.R.string.ok),
                    confirmColor = getColor(R.color.primary),
                    showCancel = false,
                )
                // 事件可能迟到（界面旋转/设备切换后）：仅当连接意愿代次未变，才把界面导回设备列表，
                // 避免把用户刚建立的新连接/新设备界面拽走。停服务等副作用已由业务层在结论落定时执行。
                // 弹窗浮在刷新后的设备列表之上，用户点「确定」或触屏外部关闭。
                if (event.requestEpoch == viewModel.connectionEpoch()) {
                    renderConnectionControls()
                    refreshDevicePickerFromSystem()
                }
                // 复审 184851：PROCEEDED 已弹成功/已提交提示，绝不能再落到下面的 REFUSED 弹窗。
                return
            }
            // REFUSED：模型拒绝，未提交系统解绑，配对未被改动。
            // 用户 2026-11-17 裁定（固定产品原则：点了没反应=产品缺陷）：不再静默（旧 NONE 语义），
            // 必须明确告知被拒与当前配对完好，并给出「去蓝牙设置」出口。
            showUnpairRefused(device)
            return
        }
        // 失败态分两类动作，绝不能混为一谈（诚实边界）：
        //  - NOT_SAVED：本次**未提交**系统解绑，配对完好，可在应用内安全重试；
        //  - NOT_DURABLE / SUBMISSION_UNKNOWN / UNREADABLE_STATE：请求**可能已提交**，只能去系统设置确认，不给重试。
        when (outcome) {
            is UnpairRunOutcome.NOT_SAVED,
            is UnpairRunOutcome.SYSTEM_REJECTED, // 系统明确拒绝：配对完好、请求未提交，可安全重试
            -> showUnpairAbortedWithoutRecovery(device)

            else -> showUnpairOutcomePrompt(device, message) // 去系统蓝牙设置确认
        }
    }

    /**
     * 系统解绑请求**可能已提交**、但状态未能可靠保存或结果未知时的提示。
     *
     * 诚实边界：这里绝不给"重试"——请求可能已经在系统侧排队/执行，重复提交会重复解绑。
     * 给的动作是"去系统蓝牙设置确认配对状态"，把最终判定交还给用户所见的事实。
     */
    private fun showUnpairOutcomePrompt(device: BondedDeviceItem, message: String) {
        showMaterialDialog(
            title = getString(R.string.unpair_device_failed_title),
            message = message,
            confirmLabel = getString(R.string.unpair_device_open_settings),
            confirmColor = getColor(R.color.primary),
        ) { openBluetoothSettings() }
    }

    /**
     * 解绑请求被模型拒绝（REFUSED）时的明确提示。
     *
     * 诚实边界：拒绝意味着系统蓝牙**完全没被碰**——没有 removeBond、没有恢复依据写入，
     * 配对保持原样，所以这里可以放心给「去蓝牙设置」出口（手动删配对不会丢失应用内恢复依据
     * 以外的任何东西）。「保留取消键」：用户可以关掉弹窗留在应用内稍后重试。
     */
    private fun showUnpairRefused(device: BondedDeviceItem) {
        showMaterialDialog(
            title = getString(R.string.unpair_device_failed_title),
            message = getString(R.string.unpair_device_refused_message, device.onboardingDisplayName()),
            confirmLabel = getString(R.string.unpair_device_open_settings),
            confirmColor = getColor(R.color.primary),
        ) { openBluetoothSettings() }
    }

    /** 当前系统已配对的全部候选设备；名称只影响图标提示，不作为能否选择的硬条件。 */
    private fun currentBondedDevices(): List<BondedDeviceItem> =
        if (hasConnectPermission() && viewModel.isBluetoothEnabled) {
            viewModel.bondedDevices()
        } else {
            emptyList()
        }

    /**
     * 恢复依据写不进磁盘时，应用在动系统配对**之前**主动取消了解绑。
     *
     * 不能复用「解绑失败，去系统设置」的文案：那会把用户推向手动删除，
     * 而手动删掉之后应用这边就再也没有可用来恢复连接的依据（fix9 P1-4）。
     * 给的动作是「重新尝试」，让用户留在应用内重跑一次完整流程。
     */
    private fun showUnpairAbortedWithoutRecovery(device: BondedDeviceItem) {
        showMaterialDialog(
            title = getString(R.string.unpair_device_failed_title),
            message = getString(
                R.string.unpair_device_aborted_no_recovery,
                device.onboardingDisplayName(),
            ),
            confirmLabel = getString(R.string.retry_connection),
            confirmColor = getColor(R.color.primary),
        ) { viewModel.requestUnpair(device.address) }
    }

    /** 厂商 ROM 拦截 removeBond 时兜底：说明原因并引导去系统蓝牙设置。 */
    private fun showRemoveBondFailure(device: BondedDeviceItem) {
        showMaterialDialog(
            title = getString(R.string.unpair_device_failed_title),
            message = getString(R.string.unpair_device_failed_message, device.onboardingDisplayName()),
            confirmLabel = getString(R.string.unpair_device_open_settings),
            confirmColor = getColor(R.color.primary),
        ) { openBluetoothSettings() }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()

    private fun switchToDevice(device: BondedDeviceItem) {
        val configured = (viewModel.deviceSetupState.value as? DeviceSetupState.Configured)?.device
        if (!DeviceSelectionPolicy.shouldConnect(configured?.address, device.address, viewModel.state.value)) return
        pendingBluetoothAction = null
        viewModel.switchAndPrepareConnection(device)
            .onSuccess { startPreparedConnection(userInitiated = true) }
            .onFailure(::showConnectionFailure)
        renderConnectionControls()
    }

    /** 中断当前连接：回到未连接状态，不再自动重连，之后可重试或切换设备。 */
    private fun disconnectCurrentConnection() {
        pendingBluetoothAction = null
        viewModel.disconnectByUser()
        stopService(Intent(this, AncsConnectionService::class.java))
        renderConnectionControls()
    }

    private fun renderConnectionPresentation(bar: ConnectionToggleControls = ConnectionTogglePolicy.controls(
        viewModel.deviceSetupState.value,
        viewModel.state.value,
    )) {
        val presentation = HomeConnectionPresentation.forState(
            viewModel.deviceSetupState.value,
            viewModel.state.value,
        )
        statusText.text = getString(presentation.titleRes)
        connectionGuidanceText.text = getString(presentation.guidanceRes)
        val icon = when (presentation.tone) {
            HomeConnectionTone.CONNECTED -> R.drawable.ic_status_check
            HomeConnectionTone.ATTENTION -> R.drawable.ic_status_attention
            HomeConnectionTone.NEUTRAL -> R.drawable.ic_status_idle
        }
        val background = when (presentation.tone) {
            HomeConnectionTone.CONNECTED -> R.drawable.bg_status_connected
            HomeConnectionTone.ATTENTION -> R.drawable.bg_status_attention
            HomeConnectionTone.NEUTRAL -> R.drawable.bg_status_neutral
        }
        val tint = when (presentation.tone) {
            HomeConnectionTone.CONNECTED -> R.color.on_primary_container
            HomeConnectionTone.ATTENTION -> R.color.on_attention_container
            HomeConnectionTone.NEUTRAL -> R.color.text_secondary
        }
        connectionStatusIcon.setImageResource(icon)
        connectionStatusBadge.setBackgroundResource(background)
        connectionStatusIcon.imageTintList = ColorStateList.valueOf(getColor(tint))
        val pillFill = when (presentation.tone) {
            HomeConnectionTone.CONNECTED -> R.color.primary_container
            HomeConnectionTone.ATTENTION -> R.color.attention_container
            HomeConnectionTone.NEUTRAL -> R.color.surface_container
        }
        val pillText = when (presentation.tone) {
            HomeConnectionTone.CONNECTED -> R.color.on_primary_container
            HomeConnectionTone.ATTENTION -> R.color.on_attention_container
            HomeConnectionTone.NEUTRAL -> R.color.text_secondary
        }
        statusPill.text = viewModel.state.value.label
        (statusPill.background as? android.graphics.drawable.GradientDrawable)?.setColor(getColor(pillFill))
        statusPill.setTextColor(getColor(pillText))
        val phaseRes = when (viewModel.state.value) {
            AncsConnectionState.DiscoveringServices -> R.string.home_phase_searching
            AncsConnectionState.Connecting, AncsConnectionState.Subscribing -> R.string.home_phase_connecting
            else -> 0
        }
        if (phaseRes != 0) {
            statusSubline.setText(phaseRes)
            statusSubline.visibility = View.VISIBLE
        } else {
            statusSubline.visibility = View.GONE
        }
        applyBusyIndicator(presentation.busy)
        connectionActionNote.visibility = View.INVISIBLE
        connectionActionNote.setText(
            when {
                presentation.tone == HomeConnectionTone.CONNECTED -> R.string.home_ready_note
                presentation.busy -> R.string.home_busy_note
                else -> R.string.home_help_note
            },
        )
    }

    /**
     * Connecting and backoff retries can last up to a minute. Without motion the screen looks
     * frozen, so users tap connect again or kill the app. A rotating ring plus a pulsing icon says
     * "still working" without adding a single technical word to the UI.
     */
    private val busyStopRunnable = Runnable { stopBusyIndicatorNow() }

    private fun applyBusyIndicator(busy: Boolean) {
        val decision = busyDebounce.decide(
            com.shuangqiao.ancsdetector.ui.BusyIndicatorDebounce.Input(
                nowMillis = android.os.SystemClock.uptimeMillis(),
                busy = busy,
                animatorRunning = busyAnimator != null,
            ),
        )
        if (decision.shouldStart || decision.shouldRestart) {
            // 重新启动前撤掉任何待执行的延迟停止，避免刚建好又被旧的 stop 关掉。
            privacyRefreshHandler.removeCallbacks(busyStopRunnable)
        }
        if (decision.shouldStop) {
            // Failed→WaitingToRetry 是同步链里的相邻状态：先别立刻 cancel，
            // 延迟一个宽限期。若期间又变 busy，上面的 shouldStart/restart 会撤掉这次停止，
            // 动画得以连续播放，不再「一卡一卡」。
            privacyRefreshHandler.removeCallbacks(busyStopRunnable)
            privacyRefreshHandler.postDelayed(busyStopRunnable, com.shuangqiao.ancsdetector.ui.BusyIndicatorDebounce.STOP_GRACE_MILLIS)
            return
        }
        if (!decision.shouldStart && !decision.shouldRestart) return
        if (decision.shouldRestart) {
            busyAnimator?.cancel()
            busyAnimator = null
        }
        connectionStatusRing.visibility = View.VISIBLE
        // Honour the system "remove animations" accessibility setting: show the ring, do not move it.
        if (!ValueAnimator.areAnimatorsEnabled()) {
            connectionStatusRing.rotation = 0f
            connectionStatusIcon.alpha = 1f
            return
        }
        val spin = ObjectAnimator.ofFloat(connectionStatusRing, View.ROTATION, 0f, 360f).apply {
            duration = 1100L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
        }
        val pulse = ObjectAnimator.ofFloat(connectionStatusIcon, View.ALPHA, 0.45f, 1f).apply {
            duration = 700L
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            interpolator = AccelerateDecelerateInterpolator()
        }
        busyAnimator = AnimatorSet().apply {
            playTogether(spin, pulse)
            start()
        }
    }

    /** 真正停止转圈并复位视图（由延迟 Runnable 在宽限期后调用）。 */
    private fun stopBusyIndicatorNow() {
        busyAnimator?.cancel()
        busyAnimator = null
        busyDebounce.onStopped()
        connectionStatusRing.visibility = View.GONE
        connectionStatusRing.rotation = 0f
        connectionStatusIcon.alpha = 1f
        connectionStatusIcon.scaleX = 1f
        connectionStatusIcon.scaleY = 1f
    }

    override fun onDestroy() {
        // 配置变更（旋转、切语言、切深浅色）会销毁 Activity；此时必须先关掉弹窗，
        // 否则 Dialog 持有的 Window 会残留在 WindowManager 里并报 WindowLeaked。
        currentDialog?.takeIf { it.isShowing }?.dismiss()
        currentDialog = null
        if (bondStateReceiverRegistered) {
            unregisterReceiver(bondStateReceiver)
            bondStateReceiverRegistered = false
        }
        privacyRefreshHandler.removeCallbacks(devicePickerRefreshRunnable)
        busyAnimator?.cancel()
        busyAnimator = null
        privacyRefreshHandler.removeCallbacks(privacyRefreshRunnable)
        privacyRefreshHandler.removeCallbacks(busyStopRunnable)
        super.onDestroy()
    }

    private fun reserveStatusTextHeight(view: TextView, @StringRes samples: List<Int>) {
        var measuredWidth = -1
        view.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            val available = view.width - view.compoundPaddingLeft - view.compoundPaddingRight
            if (available <= 0 || available == measuredWidth) return@addOnLayoutChangeListener
            measuredWidth = available
            view.minHeight = samples.maxOf { res ->
                val text = getString(res)
                StaticLayout.Builder.obtain(text, 0, text.length, view.paint, available)
                    .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                    .setIncludePad(view.includeFontPadding)
                    .setLineSpacing(view.lineSpacingExtra, view.lineSpacingMultiplier)
                    .setBreakStrategy(view.breakStrategy)
                    .setHyphenationFrequency(view.hyphenationFrequency)
                    .build().height + view.compoundPaddingTop + view.compoundPaddingBottom
            }
        }
    }

    private fun showMoreMenu() {
        renderNotificationSettingsEntry()
        PopupMenu(this, moreButton).apply {
            menu.add(0, 1, 0, R.string.self_check_entry)
            menu.add(0, 2, 1, R.string.iphone_settings_help)
            if (notificationSettingsVisible) menu.add(0, 3, 2, R.string.home_notification_settings)
            menu.add(0, 4, 3, R.string.settings_entry)
            // 版本更新：为将来更新留的入口。当前只展示版本与获取渠道说明，app 不联网。
            menu.add(0, 5, 4, R.string.version_update_entry)
            setOnMenuItemClickListener { item ->
                when (item.itemId) {
                    1 -> showConnectionSelfCheck()
                    2 -> showIphoneSettingsHelp()
                    3 -> openNotificationSettings()
                    4 -> showSettingsDialog()
                    5 -> showVersionDialog()
                }
                true
            }
            show()
        }
    }

    private fun showSettingsDialog() {
        val entries = arrayOf(
            getString(R.string.language_entry),
            getString(R.string.privacy_display_entry),
            getString(R.string.auto_copy_entry),
            getString(R.string.user_agreement_title),
            getString(R.string.privacy_policy_title),
            getString(R.string.version_entry),
        )
        AlertDialog.Builder(this)
            .setTitle(R.string.settings_title)
            .setItems(entries) { _, which ->
                when (which) {
                    0 -> showLanguageDialog()
                    1 -> showPrivacyDisplayDialog()
                    2 -> showAutoCopyDialog()
                    3 -> showAgreementForReview()
                    4 -> showAgreementForReview()
                    5 -> showVersionDialog()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
            .trackDismiss()
    }

    /** 版本信息：只展示当前版本与获取渠道说明，app 不联网、不检查、不下载（隐私底线①）。 */
    private fun showVersionDialog() {
        val raw = try {
            packageManager.getPackageInfo(packageName, 0).versionName
        } catch (ignored: Exception) {
            null
        }
        val version = com.shuangqiao.ancsdetector.ui.VersionInfoPolicy.displayVersion(raw)
        val message = getString(R.string.version_current, version) + "\n\n" +
            getString(R.string.version_update_notice)
        AlertDialog.Builder(this)
            .setTitle(R.string.version_title)
            .setMessage(message)
            .setPositiveButton(android.R.string.ok, null)
            .show()
            .trackDismiss()
    }

    private fun showLanguageDialog() {
        val entries = LanguageSettings.supportedEntries
        val current = LanguageSettings.selectedCode(this)
        val checkedIndex = entries.indexOfFirst { it.first == current }.coerceAtLeast(0)
        AlertDialog.Builder(this)
            .setTitle(R.string.language_title)
            .setSingleChoiceItems(
                entries.map { it.second }.toTypedArray(),
                checkedIndex,
            ) { dialog, which ->
                val (code, _) = entries[which]
                LanguageSettings.setSelectedCode(this, code)
                dialog.dismiss()
                recreate()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
            .trackDismiss()
    }

    private fun renderNotificationSettingsEntry() {
        val show = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
            permissionHistory.wasNotificationPermissionRequested()
        notificationSettingsVisible = show
    }

    /** 历史列表限高：超过默认条数时，在列表底部显示「展开（还有 N 条）」。 */
    private fun updateHistoryExpand(total: Int) {
        if (!::historyExpandButton.isInitialized) return
        if (historyExpandedAll) {
            historyExpandButton.visibility = View.GONE
            return
        }
        val remaining = total - HistoryListAdapter.DEFAULT_VISIBLE_LIMIT
        if (remaining > 0) {
            historyExpandButton.text = getString(R.string.history_expand_more, remaining)
            historyExpandButton.visibility = View.VISIBLE
        } else {
            historyExpandButton.visibility = View.GONE
        }
    }

    private fun renderOtpCard(state: OtpCardState) {
        // 打码隐藏时吉祥物切到欢呼(微笑)态；其余(显示验证码/等待)按状态映射为害羞(闭眼)态。
        val recordId = when (state) {
            is OtpCardState.Active -> state.record.id
            is OtpCardState.Available -> state.record.id
            is OtpCardState.Expired -> state.record.id
            OtpCardState.Empty -> null
        }
        val masked = latestOtpMaskedRecordId != null && latestOtpMaskedRecordId == recordId
        renderOtpMascot(if (masked) OtpMascotExpression.EXPIRED else OtpMascotExpression.forCard(state))
        latestOtpCodeText.textSize = if (state is OtpCardState.Empty) 20f else 34f
        latestOtpCodeText.letterSpacing = if (state is OtpCardState.Empty) 0f else 0.08f
        when (state) {
            OtpCardState.Empty -> {
                latestOtpMaskedRecordId = null
                otpVisibility.hide(OtpVisibilityPolicy.LATEST_KEY)
                latestOtpSourceText.text = getString(R.string.latest_otp_title)
                latestOtpCodeText.text = getString(R.string.no_otp_yet)
                latestOtpCountdownText.text = getString(R.string.auto_copy_hint)
                latestOtpCopyButton.isEnabled = false
            }
            is OtpCardState.Active -> {
                latestOtpSourceText.text = OtpCardSource.displayName(
                    state.record.appIdentifier,
                    state.record.body,
                )
                latestOtpCodeText.text = OtpCardMask.codeText(
                    state.record.otp,
                    state.record.id,
                    latestOtpMaskedRecordId,
                )
                latestOtpCountdownText.text = getString(R.string.otp_remaining_seconds, state.remainingSeconds)
                latestOtpCopyButton.isEnabled = true
            }
            is OtpCardState.Available -> {
                latestOtpSourceText.text = OtpCardSource.displayName(
                    state.record.appIdentifier,
                    state.record.body,
                )
                latestOtpCodeText.text = OtpCardMask.codeText(
                    state.record.otp,
                    state.record.id,
                    latestOtpMaskedRecordId,
                )
                latestOtpCountdownText.text = getString(
                    R.string.otp_manual_copy_available,
                    state.remainingSeconds,
                )
                latestOtpCopyButton.isEnabled = true
            }
            is OtpCardState.Expired -> {
                latestOtpSourceText.text = OtpCardSource.displayName(
                    state.record.appIdentifier,
                    state.record.body,
                )
                latestOtpCodeText.text = OtpCardMask.codeText(
                    state.record.otp,
                    state.record.id,
                    latestOtpMaskedRecordId,
                )
                latestOtpCountdownText.text = getString(R.string.otp_copy_expired)
                latestOtpCopyButton.isEnabled = false
            }
        }
    }

    /** 点击最新验证码卡：若该记录正处「复制后打码」态，则恢复显示明文（仅当次会话；重建后本就明文）。 */
    private fun revealLatestOtp() {
        val record = when (val state = viewModel.otpCardState.value) {
            is OtpCardState.Active -> state.record
            is OtpCardState.Available -> state.record
            is OtpCardState.Expired -> state.record
            OtpCardState.Empty -> null
        } ?: return
        if (latestOtpMaskedRecordId == record.id) {
            latestOtpCodeText.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
            latestOtpMaskedRecordId = null
            renderOtpCard(viewModel.otpCardState.value)
        }
    }

    /** 安排下一次「回打码」重绘；无待刷新窗口时不排程。 */
    private fun schedulePrivacyRefresh() {
        privacyRefreshHandler.removeCallbacks(privacyRefreshRunnable)
        val delayMillis = otpVisibility.millisUntilNextMask(System.currentTimeMillis()) ?: return
        privacyRefreshHandler.postDelayed(privacyRefreshRunnable, delayMillis.coerceAtLeast(16L))
    }

    private fun setPrivacyDisplayEnabled(enabled: Boolean) {
        privacyPreferencesStore.setPrivacyDisplayEnabled(enabled)
        otpVisibility.clear()
        renderOtpCard(viewModel.otpCardState.value)
        historyAdapter.notifyDataSetChanged()
        schedulePrivacyRefresh()
    }

    private fun setAutoCopyEnabled(enabled: Boolean) {
        viewModel.setAutoCopyEnabled(enabled)
        renderOtpCard(viewModel.otpCardState.value)
    }

    private fun showAutoCopyDialog() {
        val density = resources.displayMetrics.density
        val pad = (24 * density).toInt()
        val switch = Switch(this).apply {
            text = getString(R.string.auto_copy_switch_label)
            isChecked = viewModel.autoCopyEnabled
            setPadding(pad, (12 * density).toInt(), pad, 0)
        }
        val hint = TextView(this).apply {
            text = getString(R.string.auto_copy_switch_hint)
            textSize = 13f
            setTextColor(getColor(R.color.text_secondary))
            setPadding(pad, (8 * density).toInt(), pad, 0)
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(switch, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            addView(hint, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.auto_copy_dialog_title)
            .setView(container)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                setAutoCopyEnabled(switch.isChecked)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
            .trackDismiss()
    }

    private fun showPrivacyDisplayDialog() {
        val density = resources.displayMetrics.density
        val pad = (24 * density).toInt()
        val switch = Switch(this).apply {
            text = getString(R.string.privacy_display_switch_label)
            isChecked = privacyPreferencesStore.isPrivacyDisplayEnabled()
            setPadding(pad, (12 * density).toInt(), pad, 0)
        }
        val hint = TextView(this).apply {
            text = getString(R.string.privacy_display_switch_hint)
            textSize = 13f
            setTextColor(getColor(R.color.text_secondary))
            setPadding(pad, (8 * density).toInt(), pad, 0)
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(switch, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            addView(hint, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.privacy_display_dialog_title)
            .setView(container)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                setPrivacyDisplayEnabled(switch.isChecked)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
            .trackDismiss()
    }

    private fun renderOtpMascot(expression: OtpMascotExpression) {
        // Countdown ticks do not restart a transient expression or redraw a static bitmap.
        if (renderedMascot == expression) return
        val (image, description) = when (expression) {
            OtpMascotExpression.WAITING -> R.drawable.ic_mascot_idle to R.string.mascot_waiting
            OtpMascotExpression.RECEIVED -> R.drawable.ic_mascot_received to R.string.mascot_received
            OtpMascotExpression.EXPIRED -> R.drawable.ic_mascot_expired to R.string.mascot_expired
        }
        otpMascot.setImageResource(image)
        otpMascot.contentDescription = getString(description)
        if (expression == OtpMascotExpression.RECEIVED) {
            otpMascot.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        }
        renderedMascot = expression
    }

    private fun renderFilterRow(state: FilterBarState) {
        historyEmptyText.setText(
            emptyHistoryTextRes(state.selection, viewModel.searchQuery.value),
        )
        filterOtpButton.isSelected = state.selection == FilterSelection.Otp
        filterOtpButton.alpha = 1f
        filterDynamicArea.removeAllViews()

        // 「全部」键：清除一切筛选并真实展示全部记录；选中态 = All。
        // 置于行首，避免「全部」只能藏在来源弹窗里、点击后行内仍显示「自定义」的困惑。
        filterDynamicArea.addView(
            filterChip(
                text = getString(R.string.filter_all),
                selected = state.selection == FilterSelection.All,
                onClick = viewModel::selectAll,
            ),
        )

        // 微信键：锁定为「微信」只读——点击仅切换微信筛选（与验证码键行为一致），
        // 长按不打开任何配置入口（longClick=null），彻底移除改绑能力。
        filterDynamicArea.addView(
            filterChip(
                text = SourceLabels.displayName(::getString, FilterBarState.WECHAT_SOURCE),
                selected = state.selection is FilterSelection.Wechat,
                onClick = viewModel::selectWechat,
                longClick = null,
            ),
        )

        // 自定义来源键（A1 方案）：
        //  - 未选中：固定显示「自定义 ▾」，不回显绑定来源名（避免「全部」下残留来源名造成误读）；
        //  - 选中：显示「自定义：短信 ▾」，明确当前只筛该来源；
        //  - 点击三分支：未绑定→选来源；已绑定未选中→直接应用绑定来源（不弹窗）；已选中→改绑。
        //  - 长按始终打开弹窗（改绑/清除），与点击区分。
        val customSource = state.customSource
        val customSelected = state.selection is FilterSelection.Custom
        filterDynamicArea.addView(
            filterChip(
                text = if (customSelected && customSource != null) {
                    getString(
                        R.string.filter_custom_with_source,
                        SourceLabels.displayName(::getString, customSource),
                    )
                } else {
                    getString(R.string.filter_custom)
                },
                selected = customSelected,
                onClick = {
                    when (state.customChipAction()) {
                        CustomChipAction.APPLY_BOUND ->
                            customSource?.let(viewModel::setCustomSource)
                        CustomChipAction.PICK_SOURCE, CustomChipAction.REBIND ->
                            showCustomSourceDialog()
                    }
                },
                longClick = ::showCustomSourceDialog,
            ),
        )
    }

    /** 构建一枚筛选 chip；默认点击=onClick、长按=onClick。 */
    private fun filterChip(text: String, selected: Boolean, onClick: () -> Unit, longClick: (() -> Unit)? = onClick): Button =
        Button(this, null, 0, R.style.Widget_Shuangqiao_Chip).apply {
            this.text = text
            isAllCaps = false
            isSelected = selected
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = (8 * resources.displayMetrics.density).toInt() }
            setBackgroundResource(R.drawable.bg_filter_chip)
            setTextColor(getColorStateList(R.color.chip_text))
            setOnClickListener { onClick() }
            longClick?.let { action ->
                setOnLongClickListener {
                    action()
                    true
                }
            }
        }

    private fun confirmClearHistory() {
        AlertDialog.Builder(this)
            .setTitle(R.string.clear_history_title)
            .setMessage(R.string.clear_history_confirm)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.clear_history_action) { _, _ ->
                viewModel.clearHistory()
                Toast.makeText(this, R.string.clear_history_done, Toast.LENGTH_SHORT).show()
            }
            .show()
            .trackDismiss()
            .enableEdgeSwipeDismiss()
    }

    private fun showCustomSourceDialog() {
        val candidates = viewModel.customCandidates.value
        val bound = viewModel.filterBarState.value.customSource
        // 既无候选又无绑定时，弹窗没有任何有效选项，直接提示而不弹空列表。
        if (candidates.isEmpty() && bound == null) {
            Toast.makeText(this, R.string.filter_no_sources, Toast.LENGTH_SHORT).show()
            return
        }
        showSourceDialog(
            titleRes = R.string.filter_custom_title,
            candidates = candidates,
            showClear = bound != null,
            onClearCustom = viewModel::unsetCustomFilter,
            onPick = viewModel::setCustomSource,
        )
    }

    /**
     * 来源候选弹窗：去掉与行内「全部」重复的选项；仅在已绑定时提供「清除自定义来源」项，
     * 避免与 chip 同名造成「点自定义又变成自定义」的语义混淆。
     * 单选标记按 appIdentifier 回显当前绑定（不用可能重名/翻译后的 label 比较）。
     * 「取消」不触发任何回调，因此不会改变绑定或当前筛选。
     */
    private fun showSourceDialog(
        titleRes: Int,
        candidates: List<AppSource>,
        showClear: Boolean,
        onClearCustom: () -> Unit,
        onPick: (AppSource) -> Unit,
    ) {
        val labels = buildList {
            if (showClear) add(getString(R.string.filter_custom_option))
            addAll(candidates.map { SourceLabels.displayName(::getString, it) })
        }
        val checkedItem = SourceDialogPolicy.checkedItemIndex(
            candidates = candidates,
            bound = viewModel.filterBarState.value.customSource,
            showClear = showClear,
        )
        var dialog: AlertDialog? = null
        val created = AlertDialog.Builder(this)
            .setTitle(titleRes)
            .setSingleChoiceItems(labels.toTypedArray(), checkedItem) { _, which ->
                if (showClear && which == 0) {
                    onClearCustom()
                } else {
                    val index = if (showClear) which - 1 else which
                    candidates.getOrNull(index)?.let(onPick)
                }
                dialog?.dismiss()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
        dialog = created
        created.trackDismiss()
        created.enableEdgeSwipeDismiss()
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

    /** 空态文案：搜索词优先；自定义来源单独说明「该来源暂无记录」。 */
    private fun emptyHistoryTextRes(selection: FilterSelection, searchQuery: String): Int =
        when (EmptyHistoryPolicy.kind(selection, searchQuery)) {
            EmptyHistoryKind.SEARCH -> R.string.history_search_empty
            EmptyHistoryKind.ALL -> R.string.home_history_empty
            EmptyHistoryKind.CUSTOM_SOURCE -> R.string.home_history_empty_custom
            EmptyHistoryKind.FILTERED -> R.string.home_filter_empty
        }

    /** 软键盘「搜索」键：收起键盘并提交，不跳转。 */
    private fun dismissSearchKeyboard() {
        val imm = getSystemService(InputMethodManager::class.java)
        imm?.hideSoftInputFromWindow(searchInput.windowToken, 0)
        searchInput.clearFocus()
    }

    private fun visibility(visible: Boolean): Int = if (visible) View.VISIBLE else View.GONE

    private enum class PendingBluetoothAction {
        SHOW_DEVICES,
        RETRY_CONNECTION,
    }

    private companion object {
        const val EDGE_SWIPE_EDGE_FRACTION = 0.12f
        const val EDGE_SWIPE_MIN_FRACTION = 0.25f
    }
}
