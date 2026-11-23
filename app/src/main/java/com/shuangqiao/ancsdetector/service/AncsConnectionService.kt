package com.shuangqiao.ancsdetector.service

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationManager
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.annotation.VisibleForTesting
import android.os.IBinder
import com.shuangqiao.ancsdetector.ShuangqiaoApp
import com.shuangqiao.ancsdetector.bluetooth.AncsConnectionState
import com.shuangqiao.ancsdetector.bluetooth.BluetoothPowerMapper
import com.shuangqiao.ancsdetector.bluetooth.BondTargetLookup
import com.shuangqiao.ancsdetector.bluetooth.ConnectionIntent
import com.shuangqiao.ancsdetector.bluetooth.PairingVerificationReconciler
import com.shuangqiao.ancsdetector.bluetooth.RepositoryPairingVerificationActions
import com.shuangqiao.ancsdetector.bluetooth.classifyBondTarget
import com.shuangqiao.ancsdetector.device.PendingBondResolution
import com.shuangqiao.ancsdetector.history.HistoryRecord
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

class AncsConnectionService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val app by lazy { application as ShuangqiaoApp }
    private val repository get() = app.connectionRepository

    /**
     * 本实例在最后一次 onStartCommand 看到的意愿代次。onDestroy 只在这个代次尚未前进时
     * 才允许 abort——否则当前 intent 属于用户后来建立的新连接，旧实例的延迟销毁不得中止它。
     * null 表示实例从未收到 start（例如仅 onCreate 后被系统回收），此时不做代次判断。
     */
    @Volatile private var startWishVersion: Long? = null
    /** 判定→动作的真实端口：所有状态改动都经仓库，服务不自己写状态。 */
    private val verificationActions by lazy { RepositoryPairingVerificationActions(repository) }
    private val otpPresenter by lazy {
        SmsOtpPresenter(
            context = applicationContext,
            hideOnLockScreen = { isLockScreenActive() },
            autoCopyEnabled = app.autoCopyPreferencesStore::isAutoCopyEnabled,
        )
    }
    private val resolvedDispatcher by lazy {
        ResolvedNotificationDispatcher(
            recordStep = app.historyRepository::record,
            copyStep = { otp ->
                app.clipboardController.write(otp)
                Unit
            },
            notifyStep = otpPresenter::onResolved,
            shouldCopyOtp = app.autoCopyPreferencesStore::isAutoCopyEnabled,
        )
    }
    private var notificationJob: Job? = null
    private var otpJob: Job? = null
    private var receiverRegistered = false
    private var lockStateReceiverRegistered = false
    private var bondStateReceiverRegistered = false

    /**
     * 隔离测试可观测性：记录本实例实际经过的生命周期/守卫节点（仅 androidTest 读取，不改动任何判定逻辑）。
     * 与 [lastStartedInstance]/[debugRecheckState] 同属审查批准的测试访问器，用于证明「框架确实跑通了全链」
     * 而不只是「服务对象存在」。
     */
    internal val lifecycleTrace = mutableListOf<String>()

    /**
     * 有界重查的协程调度：把「任务归属哪台设备」与「取消动作」绑定，
     * 避免某台设备（例如其他蓝牙外设）的广播把当前 iPhone 已排好的重查一并取消（Codex 复审 P1-2）。
     */
    internal val verificationRecheckScheduler = VerificationRecheckScheduler(serviceScope, VERIFICATION_RECHECK_DELAYS_MILLIS)

    private val keyguardManager by lazy {
        getSystemService(android.app.KeyguardManager::class.java)
    }

    /**
     * 仅供隔离 instrumentation 做可观测性：暴露有界重查调度器的当前目标与是否仍排定中
     * （[VerificationRecheckScheduler.debugSnapshot]）。这是审查书允许的**唯一**测试访问器，
     * 不改动任何调度/判定逻辑——调用方据此断言「另一台设备的广播不会取消/替换当前 iPhone 的重查」。
     */
    @VisibleForTesting
    internal fun debugRecheckState(): Pair<String?, Boolean> = verificationRecheckScheduler.debugSnapshot()

    private val bluetoothStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
            val adapterState = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
            onBluetoothStateChanged(adapterState)
        }
    }

    /**
     * 与 [bluetoothStateReceiver] 同构的隔离测试驱动入口：接受适配器状态，避免构造系统广播。
     * 生产代码不调用；仅 androidTest 用于驱动真实 Service 的「蓝牙恢复 → 重新协调核对」链路。
     */
    internal fun onBluetoothStateChanged(adapterState: Int) {
        repository.onBluetoothPowerStateChanged(BluetoothPowerMapper.map(adapterState))
        // 蓝牙恢复后重新协调被保留的待核对记录：蓝牙暂不可用期间不能消费欠账，
        // 恢复后必须由这里主动补一次核对，而不是依赖另一条碰巧到来的事件（P1-4）。
        if (adapterState == BluetoothAdapter.STATE_ON) {
            reconcilePendingBondRemoval()
            // 配对核对入口（Codex 设计）：蓝牙恢复时凭记忆地址重读配对表，
            // 已回来就接回、仍缺失就维持「需要核对」，读不到不下定性。
            reconcilePairingVerification()
            // 仍不可判定时排一次有界重查（蓝牙刚开、配对表短暂读不出来正是常见形态）。
            scheduleVerificationRecheck()
            // 兜底：蓝牙关过再开时状态可能已由 onBluetoothPowerStateChanged 推进，
            // 不满足 PairingFailed 就自然不动；满足则补一次自动恢复尝试。
            resumeConnectionAfterRepair(null)
        }
    }

    /**
     * 复审 P1-1：解绑结论不确定时，仓库会保留「待核对记录」。
     * 系统配对状态变化就是那条可靠的后续证据；没有它，欠下的重连永远没有闭环入口。
     */
    private val bondStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != BluetoothDevice.ACTION_BOND_STATE_CHANGED) return
            val device = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
            } ?: return
            val bondState = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.ERROR)
            onBondStateChanged(device.address, bondState)
        }
    }

    /**
     * 补齐 LE 绑定的触发决策。前置条件不满足不消耗机会、BOND_NONE 后重新放开，
     * 确保任一侧配对成功或 App 发起连接时都能可靠触发 iOS 弹出共享通知授权。
     * 决策细节见 [com.shuangqiao.ancsdetector.device.LeBondEnsurePolicy]。
     */
    private val leBondEnsurePolicy = com.shuangqiao.ancsdetector.device.LeBondEnsurePolicy()

    /**
     * 与 [bondStateReceiver] 同构的隔离测试驱动入口：接受字符串地址与配对状态，
     * 避免构造系统 [android.bluetooth.BluetoothDevice]（其构造函数在 SDK 中不可见）。
     * 生产代码不调用；仅 androidTest 用于驱动真实 Service 的「广播 → 证据判定 → 排期/取消」整条链。
     */
    internal fun onBondStateChanged(deviceAddress: String, bondState: Int) {
        val resolution = applyBondStateEvidence(deviceAddress, bondState)
        when (bondState) {
            BluetoothDevice.BOND_BONDED -> {
                // 先让仍在飞行中的旧读数作废（复审 P1-4），再决定能否接回。
                repository.noteBondedEvidenceObserved(deviceAddress)
                if (repository.hasPairingVerificationResponsibility(deviceAddress)) {
                    // 已经欠着核对责任：BOND_BONDED 本身就是「已回来」的证据，
                    // 立刻按可靠读数收口，而不是绕过核对直接连（复审 P1-3）。
                    reconcilePairingVerification()
                } else {
                    resumeConnectionAfterRepair(deviceAddress)
                }
                // 无论配对由哪一侧（魅族或 iPhone）发起，配对成功后都补齐 LE 绑定：
                // ANCS 走 LE GATT，若只有经典(BR/EDR)密钥、缺 LE 长密钥，iOS 不会建立
                // ANCS 会话、也不会弹出连接/共享请求。主动确保 LE 绑定可触发 iOS 弹出
                // 配对请求并完成 LE 密钥分发，使 ANCS 可用（fix：重配后 ANCS 不通）。
                ensureLeBondAfterPairing(
                    deviceAddress,
                    com.shuangqiao.ancsdetector.device.LeBondEnsurePolicy.Trigger.BOND_BONDED,
                )
            }
            BluetoothDevice.BOND_NONE -> {
                // 配对记录消失了：允许下次重新配对后再次补齐 LE 绑定。
                leBondEnsurePolicy.onBondNone(deviceAddress)
                // 用户主动解绑被证据确认（REMOVED / REMOVED_OTHER）或编排窗口仍在
                // （WINDOW_ACTIVE）时，既有解绑流程负责收口，这里绝不抢定性（Codex 设计①守卫）；
                // 其余 BOND_NONE 才可能是「配对记录异常消失」，交给仓库核对。
                if (resolution != PendingBondResolution.REMOVED &&
                    resolution != PendingBondResolution.REMOVED_OTHER &&
                    resolution != PendingBondResolution.WINDOW_ACTIVE
                ) {
                    // 先如实登记这条广播（它也是「空表可判缺失」的第二条证据），再读表裁决。
                    repository.noteBondNoneObserved(deviceAddress)
                    verifyPairingRecordLost(deviceAddress)
                }
            }
        }
    }

    /**
     * 配对成功后补齐 LE 绑定。ANCS 依赖 LE GATT；若系统只建了经典(BR/EDR)密钥
     * （例如由魅族侧发起的 createBond 完成静默、iOS 未弹连接请求），LE 长密钥缺失会导致
     * App 反复连不上 ANCS。这里对目标设备在 BOND_BONDED 时显式请求 LE 绑定，
     * 由 Android BLE 栈发起 LE SMP 配对，iOS 随之弹出配对/连接请求并完成密钥分发。
     *
     * 只针对已配置的目标设备；本进程内同地址只触发一次（集满即跳过，BOND_NONE 时再放开）。
     * 反射调用隐藏 API BluetoothDevice#createBond(int)（TRANSPORT_LE）与 [BondRemover] 同模式。
     */
    @SuppressLint("MissingPermission")
    private fun ensureLeBondAfterPairing(
        deviceAddress: String,
        trigger: com.shuangqiao.ancsdetector.device.LeBondEnsurePolicy.Trigger =
            com.shuangqiao.ancsdetector.device.LeBondEnsurePolicy.Trigger.BOND_BONDED,
    ) {
        val remembered = app.lastDeviceStore.read()?.address
        val active = repository.activeConnectionAddress()
        val adapter = getSystemService(android.bluetooth.BluetoothManager::class.java)?.adapter
        val device = adapter?.bondedDevices
            ?.firstOrNull { it.address.equals(deviceAddress, ignoreCase = true) }

        val decision = leBondEnsurePolicy.evaluate(
            com.shuangqiao.ancsdetector.device.LeBondEnsurePolicy.Input(
                address = deviceAddress,
                rememberedAddress = remembered,
                activeAddress = active,
                permissionGranted = hasBluetoothConnectPermission(),
                bluetoothEnabled = adapter?.isEnabled == true,
                inBondedList = device != null,
                bondStateBonded = device?.bondState == BluetoothDevice.BOND_BONDED,
            ),
            trigger,
        )
        if (!decision.shouldRequest) return
        val target = device ?: return
        val accepted = ensureLeBond(target)
        leBondEnsurePolicy.onRequestResult(deviceAddress, accepted)
    }

    /** 反射调用隐藏 API BluetoothDevice#createBond(int transport)，请求 LE 绑定。 */
    private fun ensureLeBond(device: BluetoothDevice): Boolean = runCatching {
        val method = BluetoothDevice::class.java.getMethod("createBond", Int::class.javaPrimitiveType)
        method.isAccessible = true
        method.invoke(device, BluetoothDevice.TRANSPORT_LE) as? Boolean ?: false
    }.getOrDefault(false)

    private val lockStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                // 只更新单一状态源，随后所有通知构建入口统一从它读判定。
                Intent.ACTION_SCREEN_OFF -> app.otpVisibilityState.onScreenOff()
                Intent.ACTION_USER_PRESENT -> app.otpVisibilityState.onUserPresent()
                Intent.ACTION_SCREEN_ON -> {
                    app.otpVisibilityState.onScreenOn()
                    // 部分 ROM 面部/指纹认证成功后不发 USER_PRESENT（画面仍停留在通知栏）。
                    // 亮屏后延迟复查设备认证状态：isDeviceLocked 已为 false 即视为认证完成。
                    scheduleAuthenticatedRecheck()
                }
                else -> return
            }
            refreshNotificationsForLockState()
        }
    }

    /** 亮屏后延迟复查认证状态，弥补部分 ROM 不发送 USER_PRESENT 的缺口。 */
    private fun scheduleAuthenticatedRecheck() {
        serviceScope.launch {
            delay(AUTH_RECHECK_DELAY_MILLIS)
            if (!isDeviceStillLocked()) {
                app.otpVisibilityState.onUserPresent()
                refreshNotificationsForLockState()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        ConnectionNotifications.createChannels(this)
        registerBluetoothStateReceiver()
        registerBondStateReceiver()
        // 连接发起前补齐 LE 绑定：覆盖「已在配对但仅经典密钥、在 App 内点连接」这一侧路径，
        // 与 onBondStateChanged 的 BOND_BONDED 分支共同保证「任意一侧点连接都触发 iOS 弹窗」。
        repository.onBeforeConnect = {
            ensureLeBondAfterPairing(
                it,
                com.shuangqiao.ancsdetector.device.LeBondEnsurePolicy.Trigger.BEFORE_CONNECT,
            )
        }
        registerLockStateReceiver()
        // 隔离测试持有入口：androidTest 经同模块 internal 访问最近一次由系统创建的实例。
        // 生产代码不读取此字段。
        lastStartedInstance = this
        lifecycleTrace += "onCreate"
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lifecycleTrace += "onStartCommand"
        // 记录本实例启动时看到的意愿代次，供延迟 onDestroy 判断是否属于同一连接意图。
        startWishVersion = repository.currentWishVersion()
        if (!hasBluetoothConnectPermission()) {
            repository.onPermissionRequired()
            stopSelf(startId)
            return START_NOT_STICKY
        }

        val initialNotification = connectionNotification(repository.state.value)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    ConnectionNotifications.NOTIFICATION_ID,
                    initialNotification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
                )
            } else {
                startForeground(ConnectionNotifications.NOTIFICATION_ID, initialNotification)
            }
            lifecycleTrace += "startForeground"
        } catch (_: SecurityException) {
            repository.onPermissionRequired()
            stopSelf(startId)
            return START_NOT_STICKY
        }

        observeStateForNotification()
        observeResolvedNotifications()
        restoreRememberedDeviceIfAllowed()
        lifecycleTrace += "restoreRemembered"
        reconcilePendingBondRemoval()
        lifecycleTrace += "reconcileBond"
        reconcilePairingVerification()
        lifecycleTrace += "reconcileVerify"
        // 启动时若仍欠核对（例如进程重建后读表又失败），安排一次有界重查，别让它悬着等运气。
        scheduleVerificationRecheck()
        lifecycleTrace += "scheduleRecheck"
        // 开机 / 粘性重建 / 用户主动启动的自动连接守卫（抽出为 internal 方法，隔离测试可直接驱动同一段逻辑）。
        // 用户主动点连接/重试/切换设备时 MainActivity 会带 EXTRA_USER_INITIATED=true，必须原样透传，
        // 不能硬编码 false：否则用户主动操作会被误判为自动连接，并触发仅针对自动连接的未决解绑拦截。
        val userInitiated = intent?.getBooleanExtra(EXTRA_USER_INITIATED, false) == true
        autoBeginConnectionIfAllowed(userInitiated)
        // 正常路径返回 START_STICKY：服务被系统回收后由系统重建，
        // 与开机广播一起支撑「跨重启、跨长时间断开」的自动恢复。
        return START_STICKY
    }

    /**
     * 开机 / 粘性重建 / 用户主动启动时的自动连接守卫（onStartCommand 调用的同一段逻辑，零行为差异）。
     *
     * [userInitiated] 透传给 [ConnectionRepository.beginConnection]：用户主动点连接/重试/切换设备时
     * MainActivity 会在启动 Intent 带上 [EXTRA_USER_INITIATED]=true，这里必须原样透传——
     * 它只决定 beginConnection 内部是否绕过「未决解绑拦截」(blockAutoConnectWhilePending)，
     * 不影响本守卫的配对安全判定（PairingNeedsVerification / 读盘失败标志仍然拦住两条路径）。
     *
     * 抽出为 internal 方法供隔离测试驱动：手动驱动的 instrumentation 无法安全触发 onStartCommand 内的
     * startForeground（后台进程会抛 SecurityException 使 onStartCommand 提前返回、守卫根本跑不到），
     * 故测试直接调用本方法——它即 onStartCommand 真实使用的守卫与自动入口，零行为差异。
     */
    internal fun autoBeginConnectionIfAllowed(userInitiated: Boolean) {
        lifecycleTrace += "guardEval"
        if (repository.intent.value !is ConnectionIntent.Active &&
            // 「配对状态需要核对」是已定性的终态：粘性重建/开机/用户主动都不许盲目发起 GATT
            // 把状态改写成 PairingFailed；核对入口由 reconcilePairingVerification 负责（Codex 设计）。
            repository.state.value != AncsConnectionState.PairingNeedsVerification &&
            // 读盘失败：核对责任无法跨重建恢复，但绝不许据此盲目发起 GATT 把「未确认」当「已解决」
            // （隔离测试 evidenceC_failedRestoreMustNotBlindConnect 捕获的盲连缺陷）。
            // 必须等一次可靠读数（reconcilePairingVerification）或有界重查放行，或用户主动点连接。
            !repository.pairingVerificationRestoreFailed
        ) {
            // userInitiated 透传：仅决定 beginConnection 内部是否绕过未决解绑拦截，绝不绕过上面的配对安全守卫。
            lifecycleTrace += "guardPass.beginConnection"
            repository.beginConnection(userInitiated = userInitiated)
        }
    }

    override fun onDestroy() {
        if (receiverRegistered) {
            unregisterReceiver(bluetoothStateReceiver)
            receiverRegistered = false
        }
        if (lockStateReceiverRegistered) {
            unregisterReceiver(lockStateReceiver)
            lockStateReceiverRegistered = false
        }
        if (bondStateReceiverRegistered) {
            unregisterReceiver(bondStateReceiver)
            bondStateReceiverRegistered = false
        }
        notificationJob?.cancel()
        otpJob?.cancel()
        cancelVerificationRecheck()
        serviceScope.cancel()
        // Drop any pending OTP tokens so a stopped session cannot surface a stale code (rewrite H).
        OtpTokenStore.clearAll()
        // 判断与 abort 在同一 repository monitor 内完成，消除"锁外判断→用户切换→abort"的交错窗口。
        // 代次已前进（用户为新目标建立连接）时跳过 abort；Idle/用户暂停同样跳过。
        repository.abortConnectionIfOwned("连接服务已停止", startWishVersion)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun observeStateForNotification() {
        if (notificationJob != null) return
        val manager = getSystemService(NotificationManager::class.java)
        notificationJob = serviceScope.launch {
            combine(repository.state, app.historyRepository.records) { state, records ->
                state to records
            }.collectLatest { (state, records) ->
                manager.notify(
                    ConnectionNotifications.NOTIFICATION_ID,
                    connectionNotification(state, records),
                )
            }
        }
    }

    private fun connectionNotification(
        state: AncsConnectionState,
        records: List<HistoryRecord> = app.historyRepository.records.value,
    ): Notification {
        val latestOtp = records
            .asSequence()
            .mapNotNull { record ->
                record.otp?.let { otp ->
                    LatestOtpSnapshot(otp, record.source, record.timestampMillis)
                }
            }
            .maxByOrNull { it.timestampMillis }
        return ConnectionNotifications.build(
            context = this,
            state = state,
            latestOtp = latestOtp,
            hideOnLockScreen = isLockScreenActive(),
        )
    }

    private fun observeResolvedNotifications() {
        if (otpJob != null) return
        otpJob = serviceScope.launch {
            repository.resolvedNotifications.collect { resolved ->
                resolvedDispatcher.dispatch(resolved)
            }
        }
    }

    private fun registerLockStateReceiver() {
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(lockStateReceiver, filter, RECEIVER_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(lockStateReceiver, filter)
        }
        lockStateReceiverRegistered = true
    }

    private fun refreshNotificationsForLockState() {
        val hideOtp = shouldHideOtp()
        otpPresenter.refreshForLockState(hideOtp)
        val state = repository.state.value
        val latestOtp = ConnectionNotifications.latestOtpSnapshot(app.historyRepository.records.value)
        val notification = ConnectionNotifications.build(
            context = this,
            state = state,
            latestOtp = latestOtp,
            hideOnLockScreen = hideOtp,
        )
        getSystemService(NotificationManager::class.java)?.notify(
            ConnectionNotifications.NOTIFICATION_ID,
            notification,
        )
    }

    /**
     * 新进程/服务重启后的自动恢复：从持久化的自记忆设备恢复目标设备。
     * 遵守持久化暂停标记（用户主动断开过则不恢复）；无自记忆设备则保持原状，
     * 由既有 beginConnection 逻辑兜底。
     */
    private fun restoreRememberedDeviceIfAllowed() {
        val saved = app.lastDeviceStore.read() ?: return
        repository.restoreRememberedConnection(saved.address)
    }

    private fun isDeviceStillLocked(): Boolean =
        keyguardManager?.isDeviceLocked == true

    /** 所有通知构建入口共用的唯一判定：持久状态源 + 当前瞬时设备锁定状态。 */
    private fun shouldHideOtp(): Boolean =
        app.otpVisibilityState.shouldHideOtp(isDeviceStillLocked())

    private fun isLockScreenActive(): Boolean = shouldHideOtp()

    /**
     * 系统重新配对成功后，把「因找不到配对目标」的 PairingFailed 终态重新拉回连接流程。
     * 用自动路径（userInitiated=false），保留 blockAutoConnectWhilePending() 的解绑欠账守卫。
     * 只在 PairingFailed 且目标就是记住的设备时触发；身份不确定时不自动另选设备。
     *
     * 「配对状态需要核对」**不**走这里：它有专门的核对出口 [reconcilePairingVerification]，
     * 必须凭一次可靠读数放行，任何普通恢复入口都不许绕过（Codex 复审 P1-3）。
     *
     * @param deviceAddress 广播里的设备地址；传 null 表示「用记住的地址」（蓝牙重新打开时的兜底），
     *   此时不做地址比对——比对同一个值恒真，没有意义。
     */
    private fun resumeConnectionAfterRepair(deviceAddress: String?) {
        if (repository.state.value != AncsConnectionState.PairingFailed) return
        // 权限缺失时读配对表会抛 SecurityException 并被当成普通连接失败静默退避，
        // 这里必须先给用户一个明确状态，不能让「权限掉了」表现成「一直在重试」。
        if (!hasBluetoothConnectPermission()) {
            repository.onPermissionRequired()
            return
        }
        val remembered = app.lastDeviceStore.read()?.address ?: return
        if (deviceAddress != null && !remembered.equals(deviceAddress, ignoreCase = true)) return
        repository.beginConnection(userInitiated = false)
    }

    /** 只接受已稳定的配对状态；BONDING/ERROR 还在变化，等下一次可靠证据。 */
    private fun applyBondStateEvidence(deviceAddress: String, bondState: Int): PendingBondResolution = when (bondState) {
        BluetoothDevice.BOND_BONDED -> handlePendingBondResolution(deviceAddress, stillBonded = true)
        // 系统真正广播了 BOND_NONE：这是唯一能把「矛盾证据」提升为已解绑的可靠来源。
        BluetoothDevice.BOND_NONE ->
            handlePendingBondResolution(deviceAddress, stillBonded = false, bondNoneObserved = true)

        else -> PendingBondResolution.NONE
    }

    /**
     * 把证据交给仓库裁决。确认已解绑时由服务层自己收尾（清记忆 + 停自身），
     * 不等界面消费任何事件——否则解绑发生在后台时前台服务会一直留着。
     */
    private fun handlePendingBondResolution(
        deviceAddress: String,
        stillBonded: Boolean,
        /** 「不在列表里」是否来自 BOND_NONE 广播；从配对列表推断出来的一律为 false。 */
        bondNoneObserved: Boolean = false,
    ): PendingBondResolution = synchronized(repository) {
        val resolution = repository.resolvePendingBondRemoval(deviceAddress, stillBonded, bondNoneObserved)
        // Serialize old-device cleanup with new selection and connection intent updates.
        if (resolution != PendingBondResolution.REMOVED &&
            resolution != PendingBondResolution.REMOVED_OTHER
        ) return@synchronized resolution
        val remembered = app.lastDeviceStore.read()
        if (remembered?.address?.equals(deviceAddress, ignoreCase = true) == true) {
            app.lastDeviceStore.clear()
        }
        if (resolution != PendingBondResolution.REMOVED) return@synchronized resolution
        stopSelf()
        resolution
    }

    /**
     * 广播可能被系统合并或错过：服务启动时用当前配对列表补一次核对。
     * 列表为空/读不到时直接放弃，绝不据此签收解绑。
     */
    // 已显式检查 BLUETOOTH_CONNECT（hasBluetoothConnectPermission）并包在 runCatching 里，
    // 读不到就当作没有证据放弃，lint 静态检查无法推断这条保护链。
    @SuppressLint("MissingPermission")
    private fun reconcilePendingBondRemoval() {
        val pendings = repository.pendingBondRemovalAddresses()
        if (pendings.isEmpty()) return
        if (!hasBluetoothConnectPermission()) return
        val adapter = getSystemService(android.bluetooth.BluetoothManager::class.java)?.adapter ?: return
        if (!adapter.isEnabled) return
        val bonded = runCatching { adapter.bondedDevices }.getOrNull() ?: return
        if (bonded.isEmpty()) return
        // 逐条处理所有待核对记录，避免「只核第一条、其余长期悬空」（fix6 P1-4）。
        pendings.forEach { pending ->
            val stillBonded = bonded.any { it.address.equals(pending, ignoreCase = true) }
            handlePendingBondResolution(pending, stillBonded)
        }
    }

    /**
     * Codex 设计（2026-11-13）+ 复审 P1-1/P1-4：把 BOND_NONE 升级为「配对状态需要核对」前，
     * 必须先自证证据可靠。这里只做两件**不可合并**的事：
     * ① 读表（IO）；② 把读数与「是否欠核对」交给纯判定 [PairingVerificationPolicy]。
     *
     * 读表失败 / 权限缺失 / 蓝牙关闭 → 保留待核对线索（由 [noteBondNoneObserved] 侧的
     * [scheduleVerificationRecheck] 有界重查），绝不当成「什么都没发生」（复审 P1-1）。
     * 读数在**读之前**取配对证据代次，判定时校验：读表期间若已重新配对，本次读数作废（复审 P1-4）。
     */
    @SuppressLint("MissingPermission")
    private fun verifyPairingRecordLost(deviceAddress: String) {
        val token = repository.pairingEvidenceToken()
        val read = readBondTable(deviceAddress) ?: run {
            // 读数不可用：责任已在 noteBondNoneObserved 里落盘，这里只安排重查。
            scheduleVerificationRecheck()
            return
        }
        applyPairingVerificationDecision(deviceAddress, token, read)
    }

    /** 一次配对表读数：读数口径 + 是否为「读成功但空表」（两者含义不同，见判定器注释）。 */
    private data class BondTableRead(
        val reading: BondTargetLookup,
        val tableEmpty: Boolean,
    )

    @SuppressLint("MissingPermission")
    private fun readBondTable(deviceAddress: String): BondTableRead? {
        if (!hasBluetoothConnectPermission()) return null
        val adapter = getSystemService(android.bluetooth.BluetoothManager::class.java)?.adapter ?: return null
        if (!adapter.isEnabled) return null
        val bonded = runCatching { adapter.bondedDevices }.getOrNull() ?: return null
        return BondTableRead(
            reading = classifyBondTarget(bonded.map { it.address }, deviceAddress),
            tableEmpty = bonded.isEmpty(),
        )
    }

    private fun applyPairingVerificationDecision(
        deviceAddress: String,
        observedToken: Long,
        read: BondTableRead,
    ) {
        // 判定与动作顺序都不在这里写死：统一交给 PairingVerificationReconciler，
        // 这样「服务侧动作映射」本身也能被 JVM 序列测试覆盖（Codex 复审要求）。
        val needsRecheck = PairingVerificationReconciler.onBondTableRead(
            deviceAddress = deviceAddress,
            observedToken = observedToken,
            reading = read.reading,
            tableEmpty = read.tableEmpty,
            actions = verificationActions,
        )
        if (needsRecheck) {
            scheduleVerificationRecheck(deviceAddress)
        } else {
            cancelVerificationRecheck(deviceAddress)
        }
    }

    /**
     * 有界重查：只在一段时间内做有限次（见 [VERIFICATION_RECHECK_DELAYS_MILLIS]），
     * 不是为了轮询而轮询——它覆盖的是「广播已到、但当时表读不出来」的窗口。
     * 次数用完仍不可判定时，责任留在持久化线索里，由下一次真实事件
     * （服务重建 / 蓝牙恢复 / 配对广播 / 用户点检查配对）继续，绝不无限高频读表。
     */
    private fun scheduleVerificationRecheck(target: String? = null) {
        val address = target ?: app.lastDeviceStore.read()?.address
            ?: repository.activeConnectionAddress()
            ?: return
        if (!repository.hasPairingVerificationResponsibility(address)) return
        verificationRecheckScheduler.schedule(address) { reconcilePairingVerification(address) }
    }

    private fun cancelVerificationRecheck(target: String? = null) {
        verificationRecheckScheduler.cancel(target)
    }

    /**
     * Codex 复审 P1-1/P1-2：只要还欠一次核对——已处于核对终态，或磁盘/内存里有该地址的线索——
     * 就必须按「可靠读数」裁决，而不是只看当前状态是不是核对终态。
     * 凭记忆地址重读配对表：仍在 → 核对通过并接回一次；确认缺失 → 进入核对终态；
     * 不可判定 → 维持责任等有界重查，绝不下定性。
     */
    private fun reconcilePairingVerification(target: String? = null) {
        val remembered = target ?: app.lastDeviceStore.read()?.address
            ?: repository.activeConnectionAddress()
            ?: return
        val terminal = repository.state.value == AncsConnectionState.PairingNeedsVerification
        if (!terminal && !repository.hasPairingVerificationResponsibility(remembered)) return
        val token = repository.pairingEvidenceToken()
        val read = readBondTable(remembered) ?: return
        applyPairingVerificationDecision(remembered, token, read)
    }

    private fun registerBluetoothStateReceiver() {
        val filter = IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(bluetoothStateReceiver, filter, RECEIVER_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(bluetoothStateReceiver, filter)
        }
        receiverRegistered = true
    }

    private fun registerBondStateReceiver() {
        val filter = IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(bondStateReceiver, filter, RECEIVER_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(bondStateReceiver, filter)
        }
        bondStateReceiverRegistered = true
    }

    private fun hasBluetoothConnectPermission(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    companion object {
        /**
         * 延迟 onDestroy 是否应中止当前连接。
         *
         * 旧服务实例的 onDestroy 可能晚于用户为新目标建立的连接：那时 currentIntent 已是新意图，
         * 若仍按"非 Idle 就 abort"处理，会把新连接误杀。用意愿代次区分：代次已前进说明当前
         * intent 属于更新的意愿，旧实例不得中止。Idle/DisconnectedByUser 与从未 start 的实例
         * 保持原有保守语义。
         */
        internal fun shouldAbortOnDestroy(
            currentIntent: ConnectionIntent,
            startWishVersion: Long?,
            currentWishVersion: Long,
        ): Boolean {
            if (currentIntent == ConnectionIntent.DisconnectedByUser || currentIntent == ConnectionIntent.Idle) {
                return false
            }
            if (startWishVersion == null) return true
            // 意愿代次已前进：当前 intent 属于用户后来建立的新连接，旧实例不得中止。
            if (currentWishVersion > startWishVersion) return false
            return true
        }

        /**
         * 隔离测试持有入口：最近一次由系统创建的实例。生产代码不读取。
         */
        @Volatile internal var lastStartedInstance: AncsConnectionService? = null

        /**
         * 由界面主动启动服务时带上的标记：用户点「连接/重试」是明确的新意愿，
         * 不受「解绑未确认就不许自动连接」的限制。开机广播与粘性重建不带它。
         */
        const val EXTRA_USER_INITIATED = "extra_user_initiated"

        /** 亮屏后复查认证状态的延迟：给面部/指纹识别留出完成时间。 */
        private const val AUTH_RECHECK_DELAY_MILLIS = 800L

        /**
         * 核对不可判定时的**有界**重查节奏：5s / 20s / 60s / 180s，共 4 次。
         *
         * 它覆盖的是「广播已到、但当时配对表读不出来」的短暂窗口；用完即止，
         * 责任留在持久化线索里，等真实事件（服务重建 / 蓝牙恢复 / 配对广播 / 用户点检查配对）
         * 继续处理。绝不无限高频读表（Codex 复审 P1-1）。
         */
        private val VERIFICATION_RECHECK_DELAYS_MILLIS = longArrayOf(5_000L, 20_000L, 60_000L, 180_000L)
    }
}
