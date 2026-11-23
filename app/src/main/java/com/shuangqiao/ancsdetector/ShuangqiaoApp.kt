package com.shuangqiao.ancsdetector

import android.app.Application
import android.bluetooth.BluetoothManager
import android.content.Intent
import com.shuangqiao.ancsdetector.bluetooth.AncsGattClient
import com.shuangqiao.ancsdetector.bluetooth.ConnectionRepository
import com.shuangqiao.ancsdetector.bluetooth.CoroutineRetryScheduler
import com.shuangqiao.ancsdetector.bluetooth.ReconnectBackoff
import com.shuangqiao.ancsdetector.device.AndroidStringPreferences
import com.shuangqiao.ancsdetector.device.LastDeviceStore
import com.shuangqiao.ancsdetector.device.PreferencesConnectionIntentStore
import com.shuangqiao.ancsdetector.device.PreferencesLastDeviceStore
import com.shuangqiao.ancsdetector.device.PreferencesPairingVerificationClueStore
import com.shuangqiao.ancsdetector.device.PreferencesPendingBondRemovalStore
import com.shuangqiao.ancsdetector.device.AndroidUnpairStringProvider
import com.shuangqiao.ancsdetector.device.PreferencesUnpairStateStore
import com.shuangqiao.ancsdetector.device.ProductionUnpairPort
import com.shuangqiao.ancsdetector.device.UnpairEffectPort
import com.shuangqiao.ancsdetector.device.UnpairStateStore
import com.shuangqiao.ancsdetector.device.UnpairTransactionCoordinator
import com.shuangqiao.ancsdetector.device.UnpairStringProvider
import com.shuangqiao.ancsdetector.service.AncsConnectionService
import com.shuangqiao.ancsdetector.history.FilterBarStore
import com.shuangqiao.ancsdetector.history.HistoryRepository
import com.shuangqiao.ancsdetector.history.PreferencesFilterBarStore
import com.shuangqiao.ancsdetector.history.SystemClockImpl
import com.shuangqiao.ancsdetector.onboarding.OnboardingCoordinator
import com.shuangqiao.ancsdetector.onboarding.PermissionRequestHistory
import com.shuangqiao.ancsdetector.onboarding.PreferencesPermissionRequestHistory
import com.shuangqiao.ancsdetector.privacy.PreferencesAutoCopyPreferencesStore
import com.shuangqiao.ancsdetector.privacy.PreferencesPrivacyPreferencesStore
import com.shuangqiao.ancsdetector.privacy.PreferencesAgreementPreferencesStore
import com.shuangqiao.ancsdetector.privacy.AgreementPreferencesStore
import com.shuangqiao.ancsdetector.privacy.AutoCopyPreferencesStore
import com.shuangqiao.ancsdetector.privacy.PrivacyPreferencesStore
import com.shuangqiao.ancsdetector.selfcheck.ConnectionHealthMonitor
import com.shuangqiao.ancsdetector.service.AndroidClipboardWriter
import com.shuangqiao.ancsdetector.service.ClipboardController
import com.shuangqiao.ancsdetector.service.HandlerScheduler
import com.shuangqiao.ancsdetector.service.OtpVisibilityState
import com.shuangqiao.ancsdetector.startup.StartupCoordinator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

class ShuangqiaoApp : Application() {
    override fun onCreate() {
        super.onCreate()
        historyRepository.loadFromDisk()
        startHealthSignalCollection()
    }

    /**
     * 极薄的观察者：把现有状态流/通知事件流喂给 ConnectionHealthMonitor。
     * 只读不写，不触碰 AncsGattClient 的 LE 链路（G4 守护）。
     */
    private fun startHealthSignalCollection() {
        connectionScope.launch {
            connectionRepository.state.collect { state ->
                connectionHealthMonitor.onConnectionState(state, System.currentTimeMillis())
            }
        }
        connectionScope.launch {
            connectionRepository.logs.collect { logs ->
                connectionHealthMonitor.onTransitLogs(logs)
            }
        }
        connectionScope.launch {
            connectionRepository.resolvedNotifications.collect {
                connectionHealthMonitor.recordAncsEvent(System.currentTimeMillis())
            }
        }
    }

    private val connectionScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val persistenceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** 通知验证码可见性的进程级单一状态源：所有通知构建入口都必须通过它判定。 */
    val otpVisibilityState: OtpVisibilityState by lazy { OtpVisibilityState() }

    val clipboardController: ClipboardController by lazy {
        ClipboardController(
            writer = AndroidClipboardWriter(this),
            scheduler = HandlerScheduler(),
            clock = SystemClockImpl,
        )
    }

    val lastDeviceStore: LastDeviceStore by lazy {
        PreferencesLastDeviceStore(
            AndroidStringPreferences(
                getSharedPreferences(LAST_DEVICE_PREFERENCES, MODE_PRIVATE),
            ),
        )
    }

    val permissionRequestHistory: PermissionRequestHistory by lazy {
        PreferencesPermissionRequestHistory(
            AndroidStringPreferences(
                getSharedPreferences(PERMISSION_REQUEST_PREFERENCES, MODE_PRIVATE),
            ),
        )
    }

    val startupCoordinator: StartupCoordinator by lazy { StartupCoordinator() }
    val onboardingCoordinator: OnboardingCoordinator by lazy { OnboardingCoordinator() }

    val connectionHealthMonitor: ConnectionHealthMonitor by lazy { ConnectionHealthMonitor() }

    val filterBarStore: FilterBarStore by lazy {
        PreferencesFilterBarStore(
            AndroidStringPreferences(
                getSharedPreferences(FILTER_PREFERENCES, MODE_PRIVATE),
            ),
        )
    }

    val privacyPreferencesStore: PrivacyPreferencesStore by lazy {
        PreferencesPrivacyPreferencesStore(
            AndroidStringPreferences(
                getSharedPreferences(PRIVACY_PREFERENCES, MODE_PRIVATE),
            ),
        )
    }

    val autoCopyPreferencesStore: AutoCopyPreferencesStore by lazy {
        PreferencesAutoCopyPreferencesStore(
            AndroidStringPreferences(
                getSharedPreferences(AUTO_COPY_PREFERENCES, MODE_PRIVATE),
            ),
        )
    }

    val agreementPreferencesStore: AgreementPreferencesStore by lazy {
        PreferencesAgreementPreferencesStore(
            AndroidStringPreferences(
                getSharedPreferences(AGREEMENT_PREFERENCES, MODE_PRIVATE),
            ),
        )
    }

    val historyRepository: HistoryRepository by lazy {
        HistoryRepository.fromContext(
            context = this,
            otpCopier = clipboardController::write,
            scope = persistenceScope,
        )
    }

    /**
     * 隔离测试注入点（生产代码永不赋值；仅 androidTest 经同模块 internal 访问替换）。
     * 为 null 时 [connectionRepository] 走真实仓库；一旦被设置，所有读取都指向它。
     * 这仅是给隔离 instrumentation 用的可观察替换，**不改变任何生产行为**。
     */
    internal var injectedConnectionRepository: ConnectionRepository? = null

    val connectionRepository: ConnectionRepository
        get() = injectedConnectionRepository ?: connectionRepositoryReal

    private val connectionRepositoryReal by lazy {
        // 解绑记录与连接意愿共用同一份偏好文件：两者必须一起跨进程存活，
        // 否则恢复出的欠账会碰上一条读不到的意愿（fix7 P1-3）。
        val intentPreferences = AndroidStringPreferences(
            getSharedPreferences(
                PreferencesConnectionIntentStore.PREFERENCES_NAME,
                MODE_PRIVATE,
            ),
        )
        ConnectionRepository(
            transport = AncsGattClient(this),
            backoff = ReconnectBackoff(),
            retryScheduler = CoroutineRetryScheduler(connectionScope),
            intentStore = PreferencesConnectionIntentStore(intentPreferences),
            pendingStore = PreferencesPendingBondRemovalStore(intentPreferences),
            verificationStore = PreferencesPairingVerificationClueStore(intentPreferences),
            candidateRecovery = BuildConfig.ENABLE_CANDIDATE_RECOVERY,
        ).also {
            // 新进程的第一件事：把上次没核对完的解绑记录读回来，并以当前（初始）代次重新锚定。
            // 放在这里而不是服务里，是因为界面路径与开机路径都会先取到同一个仓库实例，
            // 谁先触发都能拿到完整记录，不依赖某一条启动顺序（fix7 P1-3）。
            it.restorePendingBondRemovals()
            // 同理恢复「已知需要核对」的责任：没有它，进程重建后会从 Idle 直接 Connecting，
            // 等于把未确认的配对当成没问题（Codex 复审 P1-2）。
            it.restorePairingVerificationClues()
        }
    }

    /**
     * 统一解绑事务状态的持久化后端（独立偏好文件，不与其他存储混用，避免锁/迁移互相干扰）。
     * 与 [connectionRepository] 共用 `intentPreferences` 的「同一份偏好」方案不同，
     * 这里单独给一份文件：解绑事务状态有自己的生命周期与编码（`u1|` 定长字段），
     * 不需要和连接意愿写在一起，分开反而降低迁移耦合。
     */
    val unpairStateStore: UnpairStateStore by lazy {
        PreferencesUnpairStateStore(
            AndroidStringPreferences(
                getSharedPreferences(UNPAIR_TRANSACTION_PREFERENCES, MODE_PRIVATE),
            ),
        )
    }

    /**
     * 生产解绑端口：唯一会触碰真实系统的解绑实现
     * （反射 `removeBond` / 真实配对读取 / 停前台服务）。JVM 单测与模拟器 instrumentation
     * 一律注入假端口，本端口只在真机运行本 App 时才会真正调用系统——本批次不触真机。
     */
    val unpairEffectPort: UnpairEffectPort by lazy {
        ProductionUnpairPort(
            bluetoothManager = getSystemService(BluetoothManager::class.java),
            repository = connectionRepository,
            lastDeviceStore = lastDeviceStore,
            stopConnectionService = { stopService(Intent(this, AncsConnectionService::class.java)) },
        )
    }

    /** 统一解绑编排器（单例，复用 [UnpairStateStore] 底层身份共享进程内互斥）。 */
    val unpairCoordinator: UnpairTransactionCoordinator by lazy {
        UnpairTransactionCoordinator(unpairStateStore, unpairEffectPort)
    }

    /** 四语 UI 文案后端（[UnpairOutcomeRenderer] 经它取真实资源句子）。 */
    val unpairStringProvider: UnpairStringProvider by lazy { AndroidUnpairStringProvider(this) }

    /**
     * 统一解绑事务的执行实例标识：进程内稳定、进程重建时随机制造
     * （见 [com.shuangqiao.ancsdetector.device.BondReadRequestFactory.production]）。
     * 旧实例迟到的读数凭它一律被守卫拒成 INCONCLUSIVE，绝不混进新实例的结论。
     */
    val unpairInstanceId: String by lazy { UUID.randomUUID().toString() }

    /**
     * 每次开窗分配一个单调递增的操作身份（[com.shuangqiao.ancsdetector.device.UnpairState.operationId]），
     * 跨读取可区分「这一轮」与「上一轮」。以当前时间做初值，之后只增。
     */
    private val unpairOperationCounter = AtomicLong(System.currentTimeMillis())
    fun unpairNextOperationId(): Long = unpairOperationCounter.incrementAndGet()

    private companion object {
        const val LAST_DEVICE_PREFERENCES = "shuangqiao_last_device"
        const val UNPAIR_TRANSACTION_PREFERENCES = "shuangqiao_unpair_transaction"
        const val PERMISSION_REQUEST_PREFERENCES = "shuangqiao_permission_requests"
        const val FILTER_PREFERENCES = "shuangqiao_history_filter"
        const val PRIVACY_PREFERENCES = "shuangqiao_privacy"
        const val AUTO_COPY_PREFERENCES = "shuangqiao_auto_copy"
        const val AGREEMENT_PREFERENCES = "shuangqiao_agreement"
    }
}
