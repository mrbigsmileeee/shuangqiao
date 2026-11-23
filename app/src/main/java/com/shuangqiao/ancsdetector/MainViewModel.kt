package com.shuangqiao.ancsdetector

import android.annotation.SuppressLint
import android.Manifest
import android.app.Application
import android.bluetooth.BluetoothManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.shuangqiao.ancsdetector.bluetooth.AncsConnectionState
import com.shuangqiao.ancsdetector.device.SavedDevice
import com.shuangqiao.ancsdetector.device.BondReadRequestFactory
import com.shuangqiao.ancsdetector.device.UnpairAction
import com.shuangqiao.ancsdetector.device.UnpairFeatureGate
import com.shuangqiao.ancsdetector.device.UnpairOperationGate
import com.shuangqiao.ancsdetector.device.UnpairPendingEffects
import com.shuangqiao.ancsdetector.device.UnpairRunOutcome
import com.shuangqiao.ancsdetector.device.UnpairStringProvider
import com.shuangqiao.ancsdetector.device.UnpairTargetContext
import com.shuangqiao.ancsdetector.history.AppSource
import com.shuangqiao.ancsdetector.history.FilterBarPreferences
import com.shuangqiao.ancsdetector.history.FilterBarState
import com.shuangqiao.ancsdetector.history.FilterSelection
import com.shuangqiao.ancsdetector.history.HistoryRecord
import com.shuangqiao.ancsdetector.history.matchesSearch
import com.shuangqiao.ancsdetector.onboarding.BluetoothPermissionDisposition
import com.shuangqiao.ancsdetector.onboarding.OnboardingInputs
import com.shuangqiao.ancsdetector.onboarding.OnboardingStep
import com.shuangqiao.ancsdetector.privacy.AutoCopyPreferencesStore
import com.shuangqiao.ancsdetector.service.ClipboardCopyState
import com.shuangqiao.ancsdetector.service.AncsConnectionService
import com.shuangqiao.ancsdetector.startup.BondedDeviceSnapshot
import com.shuangqiao.ancsdetector.startup.DeviceSetupState
import com.shuangqiao.ancsdetector.startup.StartupAction
import com.shuangqiao.ancsdetector.ui.DeviceSelectionPlan
import com.shuangqiao.ancsdetector.ui.OtpCardState
import com.shuangqiao.ancsdetector.ui.cardState
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class MainViewModel(application: Application) : AndroidViewModel(application) {
    private val bluetoothManager = application.getSystemService(BluetoothManager::class.java)
    private val app = application as ShuangqiaoApp
    private val repository = app.connectionRepository
    private val historyRepository = app.historyRepository
    private val lastDeviceStore = app.lastDeviceStore
    private val startupCoordinator = app.startupCoordinator
    private val onboardingCoordinator = app.onboardingCoordinator
    private val filterBarStore = app.filterBarStore
    private val autoCopyPreferencesStore: AutoCopyPreferencesStore = app.autoCopyPreferencesStore
    private val mutableFilterBarState = MutableStateFlow(
        FilterBarState.restore(filterBarStore.read()),
    )
    /** 会话级搜索词：不持久化，重启即清空。 */
    private val mutableSearchQuery = MutableStateFlow("")
    private val mutableDeviceSetupState = MutableStateFlow<DeviceSetupState>(
        lastDeviceStore.read()?.let(DeviceSetupState::Configured) ?: DeviceSetupState.Unconfigured,
    )
    private val nowMillis = MutableStateFlow(System.currentTimeMillis())
    private val mutableAutoCopyEnabled = MutableStateFlow(autoCopyPreferencesStore.isAutoCopyEnabled())

    val state: StateFlow<AncsConnectionState> = repository.state
    val deviceSetupState: StateFlow<DeviceSetupState> = mutableDeviceSetupState.asStateFlow()
    val connectionState: StateFlow<String> = state
        .map { connectionState -> connectionState.label }
        .stateIn(viewModelScope, SharingStarted.Eagerly, state.value.label)
    val filterBarState: StateFlow<FilterBarState> = mutableFilterBarState.asStateFlow()
    val searchQuery: StateFlow<String> = mutableSearchQuery.asStateFlow()
    val historyRecords: StateFlow<List<HistoryRecord>> = combine(
        historyRepository.records,
        filterBarState,
        searchQuery,
    ) { records, bar, query ->
        records.filter { bar.matches(it) && it.matchesSearch(query) }
    }.stateIn(
        viewModelScope,
        SharingStarted.Eagerly,
        historyRepository.records.value.filter {
            mutableFilterBarState.value.matches(it) && it.matchesSearch(mutableSearchQuery.value)
        },
    )
    val customCandidates: StateFlow<List<AppSource>> = combine(
        historyRepository.records,
        filterBarState,
    ) { records, bar ->
        val historySources = records
            .map(HistoryRecord::appIdentifier)
            .distinct()
            .map { AppSource(it, FilterBarState.labelForApp(it)) }
        bar.customCandidates(historySources)
    }.stateIn(
        viewModelScope,
        SharingStarted.Eagerly,
        mutableFilterBarState.value.customCandidates(emptyList()),
    )
    val latestOtp: StateFlow<HistoryRecord?> = historyRepository.records
        .map { records -> records.filter { it.otp != null }.maxByOrNull { it.timestampMillis } }
        .stateIn(
            viewModelScope,
            SharingStarted.Eagerly,
            historyRepository.records.value.filter { it.otp != null }.maxByOrNull { it.timestampMillis },
        )
    val clipboardState: StateFlow<ClipboardCopyState> = app.clipboardController.state
    val otpCardState: StateFlow<OtpCardState> = combine(
        latestOtp,
        clipboardState,
        nowMillis,
        mutableAutoCopyEnabled,
    ) { record, clipboard, now, autoCopyEnabled ->
        cardState(record, clipboard, now, autoCopyEnabled)
    }.stateIn(
        viewModelScope,
        SharingStarted.Eagerly,
        cardState(latestOtp.value, clipboardState.value, nowMillis.value, mutableAutoCopyEnabled.value),
    )

    init {
        viewModelScope.launch {
            while (isActive) {
                nowMillis.value = System.currentTimeMillis()
                delay(CARD_TICK_MILLIS)
            }
        }
    }

    val hasBluetoothAdapter: Boolean
        get() = bluetoothManager?.adapter != null

    @get:SuppressLint("MissingPermission")
    val isBluetoothEnabled: Boolean
        get() = bluetoothManager?.adapter?.isEnabled == true

    @SuppressLint("MissingPermission")
    fun bondedDevices(): List<BondedDeviceItem> = readBondedDevices().getOrDefault(emptyList())

    /**
     * 读取系统公开接口返回的已绑定设备，保留「读不到」与「确实 0 台」的区别。
     *
     * 系统设置里可见、但公开接口未暴露的设备不在此列；调用方据此显示
     * 「列表无法确认」而非「没有设备」，且绝不把未确认项当成可删除的已配对设备。
     */
    @SuppressLint("MissingPermission")
    fun readBondedDevices(): Result<List<BondedDeviceItem>> = runCatching {
        val adapter = bluetoothManager?.adapter
            ?: return Result.failure(IllegalStateException("bluetooth adapter unavailable"))
        if (!adapter.isEnabled) {
            return Result.failure(IllegalStateException("bluetooth is off"))
        }
        adapter.bondedDevices.orEmpty()
            .map { device ->
                BondedDeviceItem(
                    name = device.name?.trim().orEmpty(),
                    address = device.address,
                )
            }
            .sortedWith(compareBy(BondedDeviceItem::name, BondedDeviceItem::address))
    }

    fun resolveOnboardingStep(permission: BluetoothPermissionDisposition): OnboardingStep {
        val permissionGranted = permission == BluetoothPermissionDisposition.Granted
        val enabled = permissionGranted && isBluetoothEnabled
        val devices = if (enabled) bondedDevices() else emptyList()
        return onboardingCoordinator.resolve(
            OnboardingInputs(
                setupState = mutableDeviceSetupState.value,
                bluetoothAdapterPresent = hasBluetoothAdapter,
                bluetoothPermission = permission,
                bluetoothEnabled = enabled,
                bondedDevices = devices,
            ),
        )
    }
    fun resolveStartupAction(hasBluetoothPermission: Boolean): StartupAction = synchronized(repository) {
        val savedDevice = lastDeviceStore.read()
        val existingSetupState = mutableDeviceSetupState.value
        if (savedDevice == null && existingSetupState is DeviceSetupState.NeedsRepair) {
            return@synchronized StartupAction.ShowNeedsRepair(existingSetupState.staleDevice)
        }
        val snapshots = if (hasBluetoothPermission) {
            bondedDevices().map { item ->
                BondedDeviceSnapshot(address = item.address, label = item.name)
            }
        } else {
            emptyList()
        }
        val action = startupCoordinator.resolve(
            savedDevice = savedDevice,
            bondedDevices = snapshots,
            hasBluetoothPermission = hasBluetoothPermission,
            isBluetoothEnabled = hasBluetoothPermission && isBluetoothEnabled,
            connectionIntent = repository.intent.value,
            connectionState = repository.state.value,
            pausedByUser = !repository.shouldAutoConnect(),
        )

        when (action) {
            StartupAction.ShowSetup -> mutableDeviceSetupState.value = DeviceSetupState.Unconfigured
            is StartupAction.RestoreAndConnect -> {
                // 004249: only claim "configured" when the device memory was durably saved.
                if (lastDeviceStore.saveWithResult(action.device)) {
                    mutableDeviceSetupState.value = DeviceSetupState.Configured(action.device)
                }
                // On failure keep the previous setup state; never show Configured for an
                // unconfirmed save. The caller can retry via the normal setup/selection path.
            }
            is StartupAction.ShowNeedsRepair -> {
                // H2 修复：单次 bondedDevices 快照缺失（蓝牙服务瞬断、权限刚授予时的读取时序）
                // 不能直接抹掉用户记住的 iPhone。这里只切到「需要重新配对」展示态，
                // 保留 lastDeviceStore；只有用户明确点击重新配对/清除时才由
                // clearRememberedDeviceForRepair() 清理。
                mutableDeviceSetupState.value = DeviceSetupState.NeedsRepair(action.stale)
            }
            StartupAction.RequestBluetoothPermission,
            StartupAction.RequestBluetoothEnable,
            StartupAction.NoOp,
            -> Unit
        }
        action
    }

    @SuppressLint("MissingPermission")
    fun rememberAndPrepareConnection(item: BondedDeviceItem): Result<Unit> = runCatching {
        val current = requireBondedDevice(item.address)
        val saved = SavedDevice(address = current.address, label = current.name.takeIf(String::isNotBlank))
        // 004249: 磁盘 IO（commit）移到 repository 锁外——持锁写盘会阻塞主线程并放大竞态。
        // 保存前在锁内取一次 generation 快照；回执到达后在锁内比较，丢弃过期/失败回执。
        val gen = synchronized(repository) { repository.currentWishVersion() }
        val savedOk = lastDeviceStore.saveWithResult(saved)
        synchronized(repository) {
            when (com.shuangqiao.ancsdetector.device.DeviceMemorySaveReceiptPolicy.decide(
                savedOk, gen, repository.currentWishVersion()
            )) {
                com.shuangqiao.ancsdetector.device.DeviceMemorySaveReceiptPolicy.Decision.COMMIT -> {
                    mutableDeviceSetupState.value = DeviceSetupState.Configured(saved)
                    repository.prepareConnection(saved.address)
                }
                com.shuangqiao.ancsdetector.device.DeviceMemorySaveReceiptPolicy.Decision.DISCARD_STALE ->
                    throw IllegalStateException("device selection changed during save; receipt discarded")
                com.shuangqiao.ancsdetector.device.DeviceMemorySaveReceiptPolicy.Decision.DISCARD_FAILED ->
                    throw DeviceMemorySaveFailedException(saved.address)
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun switchAndPrepareConnection(item: BondedDeviceItem): Result<Unit> = DeviceSelectionPlan.execute(
        resolveTarget = { requireBondedDevice(item.address) },
        disconnectCurrent = repository::disconnectByUser,
        prepareTarget = { current -> rememberAndPrepareConnection(current).getOrThrow() },
    )

    @SuppressLint("MissingPermission")
    fun prepareRememberedConnection(device: SavedDevice): Result<Unit> = runCatching {
        val current = requireBondedDevice(device.address)
        val refreshed = SavedDevice(address = current.address, label = current.name.takeIf(String::isNotBlank))
        // 004249：与 rememberAndPrepareConnection 同构——锁外写盘、锁内按 generation 提交。
        val gen = synchronized(repository) { repository.currentWishVersion() }
        val savedOk = lastDeviceStore.saveWithResult(refreshed)
        synchronized(repository) {
            when (com.shuangqiao.ancsdetector.device.DeviceMemorySaveReceiptPolicy.decide(
                savedOk, gen, repository.currentWishVersion()
            )) {
                com.shuangqiao.ancsdetector.device.DeviceMemorySaveReceiptPolicy.Decision.COMMIT -> {
                    mutableDeviceSetupState.value = DeviceSetupState.Configured(refreshed)
                    repository.prepareConnection(refreshed.address)
                }
                com.shuangqiao.ancsdetector.device.DeviceMemorySaveReceiptPolicy.Decision.DISCARD_STALE ->
                    throw IllegalStateException("device selection changed during save; receipt discarded")
                com.shuangqiao.ancsdetector.device.DeviceMemorySaveReceiptPolicy.Decision.DISCARD_FAILED ->
                    throw DeviceMemorySaveFailedException(refreshed.address)
            }
        }
    }

    fun retryConfiguredConnection(): Result<Unit> {
        val configured = mutableDeviceSetupState.value as? DeviceSetupState.Configured
            ?: return Result.failure(IllegalStateException("No configured device"))
        return prepareRememberedConnection(configured.device)
    }

    fun retryAfterPause() = repository.retryAfterPause()

    fun clearRememberedDeviceForRepair() = synchronized(repository) {
        lastDeviceStore.clear()
        mutableDeviceSetupState.value = DeviceSetupState.Unconfigured
    }

    /** 一次解绑编排运行的完整结果（统一模型的 [UnpairRunOutcome]，不是旧式的四态 UnpairOutcome）。 */
    data class UnpairAttempt(val outcome: UnpairRunOutcome)

    /**
     * 解绑结果事件：界面重建后仍能收到迟到结果，避免只依赖 Activity 的 lifecycleScope。
     *
     * [requestEpoch] 是发起解绑时的连接意愿代次，供界面消费时复核结果是否仍然适用。
     * [outcome] 为 null 表示整次运行失败（异常），由 [failed]/[recoveryUnavailable] 区分成因。
     */
    data class UnpairResultEvent(
        val address: String,
        val outcome: UnpairRunOutcome?,
        val requestEpoch: Long,
        val failed: Boolean,
        val busy: Boolean = false,
        /**
         * 因为「恢复依据写不进磁盘」而在动系统配对之前主动取消。
         *
         * 必须与普通失败分开报告：普通失败是系统不肯删，用户去系统设置还能删；
         * 这一次是应用自己按住了手，配对完好无损，让用户去系统设置删反而会失去应用侧的恢复依据（fix9 P1-4）。
         */
        val recoveryUnavailable: Boolean = false,
    )

    /** 四语解绑结果文案后端（委托给 [ShuangqiaoApp.unpairStringProvider]）。 */
    val unpairStringProvider: UnpairStringProvider get() = app.unpairStringProvider

    /** 恢复依据未能落盘。此时**没有**任何系统配对被改动。 */
    class RecoveryRecordUnavailableException :
        IllegalStateException("Bond removal recovery record was not persisted")

    /**
     * 设备记忆未能可靠落盘（004249）。调用方据此**不**进入 Configured、**不**发起连接，
     * 也不会把失败伪装成"已配置成功"。用户可重试设备选择。
     */
    class DeviceMemorySaveFailedException(address: String) :
        IllegalStateException("Device memory was not durably saved for $address")

    private val unpairEvents = Channel<UnpairResultEvent>(Channel.BUFFERED)
    val unpairResults = unpairEvents.receiveAsFlow()

    /** 一次只允许一个解绑在跑；共享窗口是单值，并发会让彼此提前解除约束。 */
    private val unpairGate = UnpairOperationGate()

    /** 当前连接意愿代次；界面用它复核迟到的解绑结果是否还适用于当前连接。 */
    fun connectionEpoch(): Long = repository.currentWishVersion()

    /**
     * 从 [viewModelScope] 发起解绑，界面旋转或销毁不会取消等待中的系统解绑。
     * 结果经由 [unpairResults] 回传；并发请求被门闩直接拒绝并回一个 busy 事件，
     * 不排队、不共享窗口，也不会互相覆盖目标设备。
     */
    fun requestUnpair(address: String) {
        // 第三道闸门（业务层）：解绑批次未签收前一律不收单。
        // 界面入口已关闭，这里防的是其他调用路径（失败对话框重试、以后新增的入口）。
        // 不静默：留一条不含地址/验证码的警告，便于现场判断"没反应"是闸门而不是卡死。
        if (!UnpairFeatureGate.executionAllowed()) {
            Log.w(UNPAIR_GATE_TAG, "unpair request refused: feature gate closed")
            return
        }
        val epoch = repository.currentWishVersion()
        if (!unpairGate.tryEnter()) {
            viewModelScope.launch {
                unpairEvents.send(
                    UnpairResultEvent(
                        address = address,
                        outcome = null,
                        requestEpoch = epoch,
                        failed = false,
                        busy = true,
                    ),
                )
            }
            return
        }
        viewModelScope.launch {
            try {
                val result = unpairDevice(address)
                val attempt = result.getOrNull()
                unpairEvents.send(
                    UnpairResultEvent(
                        address = address,
                        outcome = attempt?.outcome,
                        requestEpoch = epoch,
                        failed = result.isFailure,
                        recoveryUnavailable = result.exceptionOrNull() is RecoveryRecordUnavailableException,
                    ),
                )
            } finally {
                unpairGate.leave()
            }
        }
    }

    /**
     * 解除与指定设备的系统蓝牙配对，并按统一事务模型收口（Message C 接线批次·任务 1）。
     *
     * 走统一编排路径：
     *   coordinator.begin → 可靠落盘恢复依据 → 调生产端口 requestRemoval（真实 removeBond）
     *   → pollWindow 读一次系统配对状态收窗 → 若已收口到 REMOVED，则经 UnpairPendingEffects.execute
     *   在**执行副作用前**重新核对当前目标/意愿（任务 2）→ confirmEffect。
     *
     * 关键约束（与旧路径一致、由统一模型强制）：恢复依据先可靠落盘，写不进磁盘就**不碰系统配对**；
     * 本批次只在模拟器/单测注入假端口，绝不触真机、绝不调真实 removeBond、绝不删配对。
     *
     * 真实设备上的「开窗后仍未结案（仍 BONDED → AWAITING_STRONG）」由 Service 的配对状态广播 /
     * 期限调度续推——真实设备路径本批未验证，详见交接说明。
     */
    @SuppressLint("MissingPermission")
    suspend fun unpairDevice(address: String): Result<UnpairAttempt> = runCatching {
        // 第三道闸门（执行层入口）：任何直接调到这里的代码都拿不到真实解绑，
        // 不写恢复依据、不开窗、不碰系统配对，直接给「模型拒绝」结论。
        if (!UnpairFeatureGate.executionAllowed()) {
            Log.w(UNPAIR_GATE_TAG, "unpair execution refused: feature gate closed")
            return@runCatching UnpairAttempt(UnpairRunOutcome.REFUSED("real unpair feature gate is closed"))
        }
        // 复审 201645：生产与 JVM 测试共用同一个 UnpairDriver。
        // driver 内部闭环执行 drain → 重核 active 旧事务 → begin → poll → 再 drain 本次新待办，
        // 直到状态稳定或明确阻断。contextProvider 每次现取最新意愿/目标/暂停态/记忆设备，
        // 杜绝用操作开始时的旧快照放行副作用。
        val driver = com.shuangqiao.ancsdetector.device.UnpairDriver(
            coordinator = app.unpairCoordinator,
            port = app.unpairEffectPort,
            store = app.unpairStateStore,
            contextProvider = { buildTargetContext() },
            requestFactory = BondReadRequestFactory.production(app.unpairInstanceId),
            nowProvider = { System.currentTimeMillis() },
        )
        val wishVersion = repository.currentWishVersion()
        val result = driver.run(address, app.unpairNextOperationId(), wishVersion)

        // 只有确认系统解绑请求尚未发出（恢复依据未落盘）才抛异常报告"本次未执行"。
        // UNREADABLE / 持久化阻断等：旧请求可能已提交，保留结构化结果交 UI 诚实提示。
        if (result.blocked && result.outcome is UnpairRunOutcome.NOT_SAVED) {
            throw RecoveryRecordUnavailableException()
        }

        // 对外结论以「本次编排运行结果」表达（PROCEEDED / SUBMISSION_UNKNOWN / NOT_DURABLE / REFUSED …），
        // UI 经 UnpairOutcomeRenderer 按类型取文案，不自己分支猜串。
        UnpairAttempt(result.outcome)
    }

    /**
     * 执行副作用前重新核对的上下文（任务 2）：活动目标、记住的设备、当前意愿代次、用户暂停态，
     * 三者来源必须分开（见 [UnpairTargetContext]）。在执行期现取，不缓存，
     * 避免用过时的目标/意愿放行动作——这是「传入过时状态导致错误动作」的根因修复。
     */
    private fun buildTargetContext(): UnpairTargetContext {
        // 004249: wish + active must come from ONE synchronized snapshot, otherwise a user
        // switch between two separate reads yields a torn "old wish + new target" context
        // that can mislead the guard. Remembered/durable are read from the same store instance.
        val (wishVersion, currentAddress) = repository.connectionWishSnapshot()
        val remembered = lastDeviceStore.read()?.address
        val durable = lastDeviceStore.rememberedAddressDurable
        val paused = repository.isAutoConnectPaused()
        return UnpairTargetContext(
            activeAddress = currentAddress,
            rememberedAddress = remembered,
            wishVersion = wishVersion,
            autoConnectPaused = paused,
            rememberedAddressDurable = durable,
        )
    }

    /** 点验验证码键：选中/取消。 */
    fun setFilterOtp() = updateFilterBar { it.selectOtp() }

    /** 点击「全部」：清除一切筛选，展示全部历史。 */
    fun selectAll() = updateFilterBar { it.selectAll() }

    /** 点击微信键：互斥选中微信来源（微信键已锁定为微信，只读）；再点一次取消选中。 */
    fun selectWechat() = updateFilterBar { it.selectWechat() }

    /** 设置搜索词（与来源筛选叠加生效，AND）；空串等价于不筛选。 */
    fun setSearchQuery(query: String) {
        mutableSearchQuery.value = query
    }

    /** 自定义键选择来源：绑定并筛选该来源。 */
    fun setCustomSource(source: AppSource) = updateFilterBar { it.pickCustom(source) }

    /** 自定义弹窗选「全部」：清除筛选但保留绑定，下次点击可直接恢复。 */
    fun clearCustomFilter() = updateFilterBar { it.clearCustom() }

    /** 自定义弹窗选「自定义」：解除绑定，回到未绑定态。 */
    fun unsetCustomFilter() = updateFilterBar { it.unsetCustom() }

    /** 应用一次筛选状态变更，并持久化（绑定与选中态各自独立，重启不失）。 */
    private fun updateFilterBar(transform: (FilterBarState) -> FilterBarState) {
        val next = transform(mutableFilterBarState.value)
        mutableFilterBarState.value = next
        persistFilterBar(next)
    }

    private fun persistFilterBar(state: FilterBarState) {
        filterBarStore.write(
            FilterBarPreferences(
                // 绑定独立持久化：切换筛选不会清掉自定义来源，解决"配置后又丢失"。
                customAppIdentifier = state.customSource?.appIdentifier,
                activeFilter = FilterBarState.activeFilterOf(state.selection),
            ),
        )
    }

    fun savedDevice(): SavedDevice? = lastDeviceStore.read()

    fun copyOtp(id: String): Boolean = historyRepository.copyOtp(id)

    val autoCopyEnabled: Boolean
        get() = mutableAutoCopyEnabled.value

    fun setAutoCopyEnabled(enabled: Boolean) {
        autoCopyPreferencesStore.setAutoCopyEnabled(enabled)
        mutableAutoCopyEnabled.value = enabled
    }

    /** 清空此项目的全部历史通知消息。 */
    fun clearHistory() = historyRepository.clearAll()

    /** 删除单条历史记录（列表手势「删除」）。 */
    fun deleteHistory(id: String) = historyRepository.delete(id)

    /** 切换单条记录的置顶状态（列表手势「置顶」）。 */
    fun setPinned(id: String, pinned: Boolean) = historyRepository.setPinned(id, pinned)

    fun abortConnection(message: String) = repository.abortConnection(message)

    fun onPermissionRequired() = repository.onPermissionRequired()

    fun disconnectByUser() = repository.disconnectByUser()

    @SuppressLint("MissingPermission")
    private fun requireBondedDevice(address: String): BondedDeviceItem = bondedDevices()
        .firstOrNull { it.address.equals(address, ignoreCase = true) }
        ?: error("Selected device is no longer bonded")

    private companion object {
        const val CARD_TICK_MILLIS = 1_000L

        /** 解绑闸门日志标签：只记"被闸门挡下"，不记地址、不记验证码。 */
        const val UNPAIR_GATE_TAG = "ShuangqiaoUnpair"

        /** 有界清待办，避免异常状态下无限空转。 */
        const val MAX_PENDING_DRAIN = 4
    }
}
