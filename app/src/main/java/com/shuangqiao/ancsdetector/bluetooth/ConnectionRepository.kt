package com.shuangqiao.ancsdetector.bluetooth

import com.shuangqiao.ancsdetector.ancs.NotificationSourceEvent
import com.shuangqiao.ancsdetector.ancs.ResolvedAncsNotification
import com.shuangqiao.ancsdetector.device.AutoConnectPolicy
import com.shuangqiao.ancsdetector.device.ConnectionIntentStore
import com.shuangqiao.ancsdetector.device.ConnectionWish
import com.shuangqiao.ancsdetector.device.PairingVerificationClue
import com.shuangqiao.ancsdetector.device.PairingVerificationClueStore
import com.shuangqiao.ancsdetector.device.PendingBondCertainty
import com.shuangqiao.ancsdetector.device.PendingBondRemoval
import com.shuangqiao.ancsdetector.device.PendingBondRemovalStore
import com.shuangqiao.ancsdetector.device.RestoreOutcome
import com.shuangqiao.ancsdetector.device.PendingBondResolution
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

open class ConnectionRepository(
    private val transport: AncsTransport,
    private val backoff: ReconnectBackoff,
    private val retryScheduler: RetryScheduler,
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val maxConsecutiveFailures: Int = DEFAULT_MAX_CONSECUTIVE_FAILURES,
    private val pausedProbeDelayMillis: Long = DEFAULT_PAUSED_PROBE_DELAY_MILLIS,
    private val stallDetector: AncsStallDetector = AncsStallDetector(),
    /** 连接意图持久化；为 null 时保持纯内存语义（既有测试与用法不受影响）。 */
    private val intentStore: ConnectionIntentStore? = null,
    /**
     * 待核对解绑记录的持久化；为 null 时保持纯内存语义。
     * 落盘是为了跨进程重建：进程被回收后再也没有内存里的欠账可查（fix7 P1-3）。
     */
    private val pendingStore: PendingBondRemovalStore? = null,
    /**
     * 「配对记录可能已丢失、但还没定性」的待核对线索的持久化；为 null 时保持纯内存语义。
     *
     * 与 [pendingStore] 分开：那条线回答「系统删配对之后该恢复还是该清理」，
     * 这条线回答「配对到底还在不在」。混用会让两种责任互相消费（Codex 复审 P1-1/P1-2）。
     */
    private val verificationStore: PairingVerificationClueStore? = null,
    /**
     * 「结论不确定」的待核对记录最长保留多久。
     *
     * 必须有上界：BOND_NONE 广播可能被系统合并、也可能在服务没活着时到达而永久错过，
     * 只等广播就会把用户永久卡在「未确认」里（漏连 + 界面无法收口）。到期后按当时的
     * 可靠配对读数收口，下一次核对入口（服务启动 / 蓝牙恢复 / 配对状态变化）会执行到（fix9 P1-2）。
     */
    private val bondRemovalConfirmTimeoutMillis: Long = DEFAULT_BOND_REMOVAL_CONFIRM_TIMEOUT_MILLIS,
    /**
     * 握手三阶段（连接 / 发现服务 / 订阅）的有界超时。
     *
     * 没有它就会出现：蓝牙通道已建立、iPhone 显示已连接，但 GATT 回调停在服务发现之前，
     * 于是状态永久停在「连接中…」且没有任何定时器在跑（长时断连后的现场形态）。
     */
    private val handshakeTimeouts: HandshakeTimeouts = HandshakeTimeouts(),
    /**
     * B 实验候选开关（Codex 2026-11-12 裁决）：true 时长断连恢复改用
     * [CandidateDirectReconnectPolicy]（默认 15 秒直连、单 GATT、带尝试计数与退避上限）。
     * 默认 false —— 交付路径保持原 30 秒探测行为不变，候选仅用于隔离实验，不并入交付版本。
     */
    private val candidateRecovery: Boolean = false,
) {
    /** B 实验候选：长断连恢复阶段的探测尝试次数（仅 [candidateRecovery]=true 时被维护）。 */
    internal var pausedProbeAttempts: Int = 0
        private set

    /**
     * 每次连接发起前的副作用钩子（由 Service 注入）。用于在真正 GATT 连接前补齐 LE 绑定，
     * 使 iOS 在配对/连接时弹出请求并完成 LE 密钥分发。默认空，不影响既有测试与用法。
     */
    var onBeforeConnect: ((address: String) -> Unit)? = null

    /** B 实验候选策略实例（仅 [candidateRecovery]=true 时驱动长断连恢复）。 */
    private val candidatePolicy = CandidateDirectReconnectPolicy()
    private val mutableState = MutableStateFlow<AncsConnectionState>(AncsConnectionState.Idle)
    private val mutableIntent = MutableStateFlow<ConnectionIntent>(ConnectionIntent.Idle)
    private val mutableLogs = MutableStateFlow<List<AncsLogEntry>>(emptyList())
    private val mutableNotificationEvents = MutableSharedFlow<NotificationSourceEvent>(
        extraBufferCapacity = NOTIFICATION_EVENT_BUFFER,
    )
    private val mutableResolvedNotifications = MutableSharedFlow<ResolvedAncsNotification>(
        extraBufferCapacity = RESOLVED_EVENT_BUFFER,
    )

    val state: StateFlow<AncsConnectionState> = mutableState.asStateFlow()
    val intent: StateFlow<ConnectionIntent> = mutableIntent.asStateFlow()
    val logs: StateFlow<List<AncsLogEntry>> = mutableLogs.asStateFlow()
    val notificationEvents: SharedFlow<NotificationSourceEvent> =
        mutableNotificationEvents.asSharedFlow()
    val resolvedNotifications: SharedFlow<ResolvedAncsNotification> =
        mutableResolvedNotifications.asSharedFlow()

    private var bluetoothAvailable = true
    private var retryHandle: RetryHandle? = null
    private var retryGeneration = 0L

    /**
     * 握手看门狗句柄：只在「连接 / 发现服务 / 订阅」这三步生效。
     *
     * 与 [retryHandle] 分开：重试定时器表达「正在等下一次尝试」，语义上会让
     * `canBeginConnection()` 继续拦住自动入口；而握手看门狗表达「这一次尝试已被限时看守」，
     * 两者叠加会造成状态误判，所以必须各自持有句柄。
     */
    private var handshakeHandle: RetryHandle? = null

    /**
     * 握手看门狗代次。每装备或取消一次都 +1；定时器回调携带装备时的代次，
     * 与当前值不一致即视为过期——**旧连接迟到的定时器绝不允许关掉新连接**。
     */
    private var handshakeGeneration = 0L

    /**
     * 本次会话是否已被握手超时判定作废。
     *
     * 用来挡一个很窄但很难自愈的竞态：超时在主线程持锁时拆掉会话并排了重试，而一条
     * 早已通过 `isActive()` 检查的迟到 Ready 正阻塞在同一把锁上；锁一放开它就会
     * cancelRetry() 掉刚排好的重试并把自己标成 Ready，留下「显示已连接、GATT 已关闭、
     * 没有任何定时器」的假成功。下一次 connectNow 会把它清零。
     */
    private var handshakeAbandoned = false

    /**
     * 连接意图版本。每次用户主动改变连接意愿（主动连接、主动断开）都 +1。
     * 解绑要等待数秒，期间用户的操作会让旧快照失效，迟到结果不得覆盖新意愿。
     */
    private var connectionWishVersion = 0L

    /** 解绑进行中的目标地址；非空时不对该地址发起自动重连，避免与系统解绑抢链路。 */
    private var bondRemovalTarget: String? = null

    /** 开窗时的连接意愿代次，用于判断待核对线索是否还对应当前意愿。 */
    private var bondRemovalWishVersion = 0L

    /**
     * 窗口内被抑制的一次自动重连。
     *
     * 必须绑定目标地址与意愿代次：断线事件不会重放，窗口结束时必须凭它补一次；
     * 而窗口结束时用户可能已经换到另一台设备，只凭布尔量会把 A 的欠账用到 B 上，
     * 进而关掉并重建 B 正在建立的连接。
     */
    private data class DeferredReconnect(val address: String, val wishVersion: Long)

    /** 窗口内欠下的重连；null 表示没有欠账。 */
    private var bondRemovalDeferredReconnect: DeferredReconnect? = null

    /**
     * 结论不确定（CONFIRMING）时保留的待核对记录，按地址索引。
     *
     * 直接丢掉欠账会造成「连接已断、意图仍是 Active、却没有任何后续重试」的永久漏连，
     * 所以这里连同目标与代次一起留存，等 [resolvePendingBondRemoval] 拿到可靠证据再处理。
     *
     * 用 Map 而非单值：① 在编排一开始（[beginBondRemoval]）就创建记录，使窗口内的系统广播即可被处理，
     * 不必等到编排结束；② 同一设备重试时继承其「欠下重连」线索（显式交接），避免债务丢失；
     * ③ 与本次无关的其他设备记录不被静默丢弃。key 统一小写以便大小写无关匹配。
     */
    private val pendingBondRemovals = LinkedHashMap<String, PendingBondRemoval>()

    /**
     * 待核对线索，按地址索引（key 小写）。
     *
     * 与 [pendingBondRemovals] 同样必须可落盘：蓝牙关开、进程重建后，
     * 「已知需要核对」这件事不能退回「什么都不记得，于是盲连一次」（Codex 复审 P1-2）。
     */
    private val pairingVerificationClues = LinkedHashMap<String, PairingVerificationClue>()

    /**
     * 配对证据代次：每次**应用**一条可靠的配对证据（判缺失 / 判恢复 / 观测到 BOND_BONDED）都 +1。
     *
     * 服务读配对表和调用仓库是两个独立步骤，中间可能插入一条 BOND_BONDED：
     * 「读到缺失 → 用户已重新配对 → 恢复回调先到 → 旧的缺失结果后到」，
     * 若不校验代次，就会把已经修好的设备钉在「需要核对」里（Codex 复审 P1-4）。
     * 读数方在**读之前**取号，调用时带回，号不一致即视为迟到快照，不应用。
     */
    private var bondEvidenceToken = 0L

    /**
     * 配对核对线索最近一次落盘是否失败。
     *
     * 写盘失败只代表「责任没可靠保存到磁盘」，不代表「责任不存在」——
     * 责任仍在内存里、当前进程照样按有线索处理（Codex 复审 P1-3）。
     * 这个标志把「内存已登记」和「已可靠保存」区分开，供诊断与自检观察，
     * 避免回执谎称「责任已跨重建保留」。
     */
    internal var pairingVerificationPersistFailed: Boolean = false
        private set

    /**
     * 最近一次从磁盘恢复线索是否失败（读抛异常 / 不可恢复）。
     *
     * 失败时不得静默宣称「责任已跨重建恢复」：返回 0 且置此标志，
     * 调用方据此走降级（不进入核对终态、等下一次真实事件重新建立）。
     */
    internal var pairingVerificationRestoreFailed: Boolean = false
        private set

    private var connectionAttemptStarted = false
    private var systemWaitActive = false
    private var consecutiveFailures = 0

    /** 快速重连窗口内已使用的次数；连接成功时由 [resetFailureCycle] 清零。 */
    private var fastRetriesUsed = 0

    /** 最近一次收到 ANCS 通知事件的时间（链路心跳）；0 表示尚未建立基线。 */
    private var lastActivityMillis = 0L

    /** 最近一次因假死而自动重建会话的时间；0 表示从未重建。 */
    private var lastStallRebuildMillis = 0L

    init {
        require(maxConsecutiveFailures > 0) { "maxConsecutiveFailures must be positive" }
        require(pausedProbeDelayMillis > 0) { "pausedProbeDelayMillis must be positive" }
        transport.setEventListener(::onTransportEvent)
    }

    @Synchronized
    fun prepareConnection(deviceAddress: String) {
        require(deviceAddress.isNotBlank()) { "Device address is required" }
        // Only an explicit user connection may clear the persisted pause flag.
        intentStore?.setPausedByUser(false)
        connectionWishVersion += 1
        // 用户明确要求连这台设备＝重新表达了一次连接意愿，非核对态下的旧线索不再代表当前意愿。
        // 但**核对终态下不清**：此时任何「连一下」都必须先经过可靠读数放行，
        // 否则界面里任何残留的「重试」路径都能绕过核对（Codex 复审 P1-3）。
        if (mutableState.value != AncsConnectionState.PairingNeedsVerification) {
            clearPairingVerificationClue(deviceAddress)
        }
        prepareConnectionState(deviceAddress)
    }

    /**
     * Claim one deferred reconnect without rewriting the user's wish or duplicating GATT.
     * FAILED deliberately retains the unpair debt when ownership cannot be proved.
     */
    @Synchronized
    fun claimDeferredReconnect(deviceAddress: String, expectedWishVersion: Long): RestoreOutcome {
        if (mutableIntent.value == ConnectionIntent.DisconnectedByUser || isAutoConnectPaused() || !shouldAutoConnect()) {
            return RestoreOutcome.FAILED
        }
        val target = currentAddress()
        if (connectionWishVersion != expectedWishVersion || target == null ||
            !target.equals(deviceAddress, ignoreCase = true)
        ) return RestoreOutcome.SKIPPED_NEWER_WISH
        // Ready can be stale after a disconnect suppressed by an active removal window.
        // Resolve those responsibilities before treating the state label as a live session.
        if (!bluetoothAvailable || pairingVerificationRestoreFailed || hasPairingVerificationClue(deviceAddress) ||
            bondRemovalTarget?.equals(deviceAddress, ignoreCase = true) == true ||
            pendingBondRemovals.containsKey(deviceAddress.lowercase()) ||
            bondRemovalDeferredReconnect?.address?.equals(deviceAddress, ignoreCase = true) == true ||
            retryHandle != null || handshakeAbandoned ||
            mutableState.value == AncsConnectionState.PermissionRequired ||
            mutableState.value == AncsConnectionState.PairingFailed ||
            mutableState.value == AncsConnectionState.PairingNeedsVerification
        ) return RestoreOutcome.FAILED
        if (mutableState.value == AncsConnectionState.Ready &&
            mutableIntent.value is ConnectionIntent.Active && connectionAttemptStarted
        ) return RestoreOutcome.ALREADY_CONNECTED
        if (connectionAttemptStarted) {
            return when (mutableState.value) {
                AncsConnectionState.Connecting, AncsConnectionState.DiscoveringServices,
                AncsConnectionState.Subscribing -> RestoreOutcome.TAKEN_OVER
                else -> RestoreOutcome.FAILED
            }
        }
        if (retryHandle != null || !canBeginConnection()) return RestoreOutcome.FAILED
        try { beginConnection(userInitiated = false) } catch (_: Exception) { return RestoreOutcome.FAILED }
        // Transport hooks may call back reentrantly; do not acknowledge a handoff against newer state.
        if (connectionWishVersion != expectedWishVersion ||
            currentAddress()?.equals(deviceAddress, ignoreCase = true) != true
        ) return RestoreOutcome.SKIPPED_NEWER_WISH
        if (!bluetoothAvailable || isAutoConnectPaused() || !shouldAutoConnect() ||
            pairingVerificationRestoreFailed || hasPairingVerificationClue(deviceAddress) ||
            bondRemovalTarget?.equals(deviceAddress, ignoreCase = true) == true ||
            pendingBondRemovals.containsKey(deviceAddress.lowercase()) ||
            bondRemovalDeferredReconnect?.address?.equals(deviceAddress, ignoreCase = true) == true ||
            handshakeAbandoned || retryHandle != null
        ) return RestoreOutcome.FAILED
        if (mutableState.value == AncsConnectionState.Ready &&
            mutableIntent.value is ConnectionIntent.Active && connectionAttemptStarted
        ) return RestoreOutcome.ALREADY_CONNECTED
        return if (connectionAttemptStarted && when (mutableState.value) {
            AncsConnectionState.Connecting, AncsConnectionState.DiscoveringServices,
            AncsConnectionState.Subscribing -> true
            else -> false
        }) RestoreOutcome.TAKEN_OVER else RestoreOutcome.FAILED
    }
    /** Restore a remembered device only for a fresh, idle repository; never reset an active attempt. */
    @Synchronized
    fun restoreRememberedConnection(deviceAddress: String): Boolean {
        if (deviceAddress.isBlank() || mutableIntent.value != ConnectionIntent.Idle || !shouldAutoConnect()) {
            return false
        }
        prepareConnectionState(deviceAddress)
        return true
    }

    private fun prepareConnectionState(deviceAddress: String) {
        systemWaitActive = false
        cancelRetry()
        resetFailureCycle()
        connectionAttemptStarted = false
        mutableIntent.value = ConnectionIntent.Connecting(deviceAddress)
        // 有未核实的配对线索时，绝不把状态推进到 Connecting：那会立刻发起 GATT，
        // 而这条链路的前提（配对还在）本身还没确认（Codex 复审 P1-1/P1-2：未确认前不盲目 GATT）。
        mutableState.value = when {
            !bluetoothAvailable -> AncsConnectionState.BluetoothOff
            pairingVerificationRestoreFailed || hasPairingVerificationClue(deviceAddress) ->
                AncsConnectionState.PairingNeedsVerification
            else -> AncsConnectionState.Connecting
        }
        log("Connection prepared")
    }
    @Synchronized
    open fun beginConnection(userInitiated: Boolean = false) {
        // 冷启动、开机、服务重建这些「自动」入口都不经过定时器守卫，
        // 必须在同一处也拦住：配对状态还没确认就发起 GATT，等于把未闭环的解绑当成已解决（fix8 P1-1）。
        // 用户主动点连接不走这条拦法——那是明确的新意愿。
        if (!userInitiated && blockAutoConnectWhilePending()) return
        if (!canBeginConnection()) return
        connectNow()
    }

    /**
     * 存在未解决的待核对记录时拦下自动连接，并把「仍欠一次重连」记进记录。
     *
     * 只拦不记账就等于：这次自动连接被吞了，后续确认仍配对时又被判「无需重连」，用户永久漏连。
     *
     * @return true 表示本次自动连接已被拦下。
     */
    private fun blockAutoConnectWhilePending(): Boolean {
        val address = currentAddress() ?: return false
        val key = address.lowercase()
        val existing = pendingBondRemovals[key] ?: return false
        if (!existing.deferredReconnect) {
            pendingBondRemovals[key] = existing.copy(deferredReconnect = true)
            persistPendingBondRemovals()
        }
        log("Auto connect blocked by unresolved pending bond removal")
        return true
    }

    /**
     * 是否应自动连接（持久化口径，跨进程/重启可判断）。
     * 用户主动断开过（paused_by_user=true）时返回 false；
     * 未配置存储（intentStore 为 null，纯内存测试场景）返回 true。
     */
    fun shouldAutoConnect(): Boolean {
        val store = intentStore ?: return true
        return AutoConnectPolicy.shouldAutoConnect(store.isAutoConnectWanted(), store.isPausedByUser())
    }

    @Synchronized
    fun abortConnection(message: String) {
        systemWaitActive = false
        cancelRetry()
        connectionAttemptStarted = false
        transport.close()
        mutableIntent.value = ConnectionIntent.Idle
        mutableState.value = AncsConnectionState.Failed(message)
        log("Connection aborted reason=${sanitize(message)}")
    }

    /**
     * 旧 Service 延迟 onDestroy 的条件中止：判断与副作用在同一 monitor 内完成。
     *
     * [expectedWishVersion] 是该 Service 实例启动时看到的意愿代次。若代次已前进，
     * 说明当前意图属于用户后来建立的新连接，本方法不执行中止并返回 false。
     * 把判断放进 @Synchronized 是为了消除"锁外判断→用户切换→锁内 abort"的交错窗口：
     * 切换路径必须同样持有本 monitor，因此无法在判断与中止之间插入。
     *
     * 返回 true 表示确实执行了 abort；false 表示检测到新意图/无活跃连接而跳过。
     */
    @Synchronized
    fun abortConnectionIfOwned(message: String, expectedWishVersion: Long?): Boolean {
        val currentIntent = mutableIntent.value
        if (currentIntent == ConnectionIntent.DisconnectedByUser || currentIntent == ConnectionIntent.Idle) {
            return false
        }
        if (expectedWishVersion != null && connectionWishVersion > expectedWishVersion) {
            return false
        }
        abortConnection(message)
        return true
    }

    @Synchronized
    fun onPermissionRequired() {
        systemWaitActive = false
        cancelRetry()
        connectionAttemptStarted = false
        transport.close()
        mutableIntent.value = ConnectionIntent.Idle
        mutableState.value = AncsConnectionState.PermissionRequired
        log("Connection blocked reason=PermissionRequired")
    }

    @Synchronized
    fun retryNow() {
        // 核对终态下重试＝在配对还没确认时发起 GATT：这里必须挡掉，
        // 与 canBeginConnection() 同一口径（Codex 复审 P1-3）。
        if (mutableState.value == AncsConnectionState.PairingNeedsVerification) return
        if (!hasConnectionIntent() || !bluetoothAvailable) return
        cancelRetry()
        connectionAttemptStarted = false
        // B 实验候选：用户主动重试视为新一轮长断连的起点，探测计数清零（不改动既有失败计数/退避语义）。
        candidatePolicy.resetCount()
        pausedProbeAttempts = 0
        connectNow()
    }

    @Synchronized
    fun retryAfterPause() {
        if (mutableState.value != AncsConnectionState.ReconnectPaused) return
        if (!hasConnectionIntent() || !bluetoothAvailable) return

        cancelRetry()
        resetFailureCycle()
        connectionAttemptStarted = false
        connectNow()
    }

    /**
     * 供服务 ticker 调用：Ready 状态下判定链路假死则重建 ANCS 会话。返回是否触发了重建。
     *
     * 假死不是真失败，因此不走 [scheduleBackoffRetry]，不计入失败风暴；
     * 仅复用 [scheduleRetry] 在短暂延迟后重新 [connectNow]（内部会先 close 再 connect）。
     */
    @Synchronized
    fun maybeRebuildStalledSession(): Boolean {
        if (mutableState.value != AncsConnectionState.Ready) return false
        val now = nowMillis()
        if (!stallDetector.shouldRebuild(lastActivityMillis, lastStallRebuildMillis, now)) return false

        cancelRetry()
        connectionAttemptStarted = false
        lastStallRebuildMillis = now
        log("ANCS stall detected; rebuilding session")
        scheduleRetry(STALL_RECOVERY_DELAY_MILLIS, (backoff.attempt + 1).coerceAtLeast(1))
        return true
    }

    @Synchronized
    fun disconnectByUser() {
        // 持久化「用户主动断开」：进程或手机重启后不自动重连，直到用户再次主动连接。
        intentStore?.setPausedByUser(true)
        connectionWishVersion += 1
        // 用户明确表示不要这条连接：核对责任随之作废，否则下次启动还会拿旧线索弹提示。
        clearAllPairingVerificationClues()
        systemWaitActive = false
        mutableIntent.value = ConnectionIntent.DisconnectedByUser
        cancelRetry()
        connectionAttemptStarted = false
        transport.close()
        mutableState.value = AncsConnectionState.Disconnected("requested by user")
        log("Disconnected reason=${DisconnectReason.UserRequested}")
    }

    /**
     * 解绑前的连接意愿快照。调用方必须在尝试 removeBond **之前**取快照，
     * 且解绑尝试本身不得改写意愿，否则失败后会留下持久暂停、用户漏收验证码。
     */
    fun captureConnectionWish(): ConnectionWish = ConnectionWish(
        pausedByUser = intentStore?.isPausedByUser() ?: false,
        autoConnectWanted = shouldAutoConnect(),
        wasConnecting = mutableIntent.value.let {
            it is ConnectionIntent.Connecting || it is ConnectionIntent.Active
        },
        version = connectionWishVersion,
    )

    /** 等待期间用户是否改变了连接意愿。旧快照一旦失效，解绑结果不得再改动连接。 */
    fun isWishCurrent(wish: ConnectionWish): Boolean = wish.version == connectionWishVersion

    /**
     * 当前连接意愿代次。界面消费迟到的解绑结果时用它复核：
     * 结果产生后用户若已换设备或改意愿，代次就不再相等，停止服务等动作必须放弃。
     */
    @Synchronized
    fun currentWishVersion(): Long = connectionWishVersion

    /**
     * 当前**活跃连接目标**地址（供解绑守卫判定「用户是否切换了设备」）。
     *
     * 暂停（[ConnectionIntent.DisconnectedByUser]）时为 null，但这**不等于**换了设备——
     * 解绑守卫据此区分「暂停」与「切换」（见 [UnpairTargetContext] / [UnpairGuardEvaluator]）。
     * 由统一解绑编排层在**执行副作用时**现取，不缓存，避免用过时的目标地址放行动作。
     */
    @Synchronized
    fun activeConnectionAddress(): String? = currentAddress()

    /**
     * 意愿代次 + 活跃目标的一致快照（004249）。
     *
     * 分开调用 [currentWishVersion] 与 [activeConnectionAddress] 会在两次调用之间留下用户
     * 切换目标的窗口，产生"旧意愿 + 新目标"的撕裂快照，供给解绑守卫时会误判。
     * 本方法在同一 monitor 内一次取齐，保证两个字段来自同一时刻。
     */
    @Synchronized
    fun connectionWishSnapshot(): Pair<Long, String?> = connectionWishVersion to currentAddress()

    /** 用户是否主动暂停了自动连接（见 [ConnectionIntentStore.isPausedByUser]）。 */
    @Synchronized
    fun isAutoConnectPaused(): Boolean = intentStore?.isPausedByUser() ?: false

    /**
     * 标记解绑开始。窗口内不对目标地址发起自动重连，避免与系统异步解绑抢链路；
     * 约束只针对该地址，不是全局暂停。
     *
     * @return 恢复依据是否已可靠落盘。**返回 false 时调用方不得继续执行解绑**：
     * 没有这条记录，删除配对之后就没有任何入口能判断「该恢复还是该清理」（fix9 P1-4）。
     */
    @Synchronized
    fun beginBondRemoval(deviceAddress: String): Boolean {
        val key = deviceAddress.lowercase()
        // 同一设备重试时继承旧待核对记录的「欠下重连」线索与它原本所属的代次（显式交接），
        // 避免债务丢失，也避免被当前代次重新包装（fix9 P1-3）。
        val existing = pendingBondRemovals[key]
        bondRemovalTarget = deviceAddress
        bondRemovalWishVersion = connectionWishVersion
        bondRemovalDeferredReconnect = null
        // 提前创建待核对记录：窗口内的系统广播（BOND_NONE / 列表缺失）即可被处理，
        // 不必等到编排结束；否则广播若在此之前到达，receiver 找不到 pending，之后系统也不保证重发。
        pendingBondRemovals[key] = PendingBondRemoval(
            address = deviceAddress,
            wishVersion = bondRemovalWishVersion,
            deferredReconnect = existing?.deferredReconnect ?: false,
            debtWishVersion = existing?.debtWishVersion ?: bondRemovalWishVersion,
        )
        val persisted = persistPendingBondRemovals()
        if (!persisted) {
            // 恢复依据没写进去：撤回窗口与记录，让调用方在「什么都没做」的状态下报错。
            // 之前若有旧记录，必须原样放回——它还在磁盘上，删掉内存副本等于让磁盘与内存打架。
            if (existing != null) {
                pendingBondRemovals[key] = existing
            } else {
                pendingBondRemovals.remove(key)
            }
            bondRemovalTarget = null
            bondRemovalDeferredReconnect = null
            log("Bond removal aborted: failed to persist recovery record")
        }
        return persisted
    }

    /**
     * 结束窗口，并补上窗口内被抑制的那一次重连。
     *
     * 关键约束：真实断线事件在窗口内只到达一次，窗口结束后不会再来，所以补重连只能在这里做。
     * 只在「结果明确、仍是同一设备、同一代意愿、没有排队中的重试」时补一次，绝不重复发起。
     * 结果不确定时不敢抢先重连，但也绝不丢掉欠账：转成待核对记录，等可靠证据闭环。
     */
    @Synchronized
    fun endBondRemoval(
        resumeDeferredReconnect: Boolean = true,
        /**
         * 本次结论是否「确认仍配对」。明确已解绑时必须传 false——那时绝不能补重连。
         * 默认 true 只为兼容既有调用点；服务与界面路径都会显式传入。
         */
        stillBonded: Boolean = true,
        /**
         * 结论不确定的成因；决定后续哪种证据才能收口（fix9 P1-2）。
         * 默认按「矛盾证据」保守处理。
         */
        unsettled: PendingBondCertainty = PendingBondCertainty.CONTRADICTED,
    ) {
        val target = bondRemovalTarget
        val targetKey = target?.lowercase()
        val deferred = bondRemovalDeferredReconnect
        bondRemovalTarget = null
        bondRemovalDeferredReconnect = null

        // 继承来的欠账（上一次未闭环留下的）必须一起看：本次窗口内若没再断线，
        // 只凭 deferred 会误判「无需重连」，把用户的重连意愿丢掉（fix8 P1-2）。
        val hadRecord = targetKey != null && pendingBondRemovals.containsKey(targetKey)
        val record = if (hadRecord) pendingBondRemovals[targetKey] else null

        if (!resumeDeferredReconnect) {
            // 结论不确定：保留待核对记录，记录成因、欠账与「进入不确定的时刻」。
            // 成因决定后续只凭配对列表够不够，时刻决定何时可以按期限收口。
            if (hadRecord && record != null) {
                pendingBondRemovals[targetKey] = record.copy(
                    deferredReconnect = record.deferredReconnect || deferred != null,
                    certainty = unsettled,
                    uncertainSinceMillis = if (record.uncertainSinceMillis == 0L) {
                        nowMillis()
                    } else {
                        record.uncertainSinceMillis
                    },
                )
                persistPendingBondRemovals()
            }
            return
        }

        // 结果已确定（REMOVED / STILL_BONDED）：窗口内广播可能已提前落定并消费了记录；
        // 若仍留存（例如编排期间没有任何广播），这里统一清理，避免遗留死记录。
        if (targetKey != null && pendingBondRemovals.remove(targetKey) != null) {
            persistPendingBondRemovals()
        }

        // 明确已解绑：不补重连。
        if (!stillBonded) return

        // 本次窗口没断线时，用继承来的欠账补——否则同设备重试会静默吞掉旧欠账。
        // 注意代次：必须用欠账原本所属的代次，不能拿当前代次重新包装（fix9 P1-3）。
        val debt = deferred ?: if (record?.deferredReconnect == true && target != null) {
            DeferredReconnect(target, record.debtWishVersion)
        } else {
            null
        }
        if (debt == null) return
        // 只补同一设备、同一代意愿的欠账；用户换设备或改意愿后欠账一律作废。
        val current = currentAddress()
        if (current == null || !current.equals(debt.address, ignoreCase = true)) return
        if (debt.wishVersion != connectionWishVersion) return
        if (!bluetoothAvailable || !hasConnectionIntent() || !shouldAutoConnect()) return
        if (retryHandle != null) return
        // 注意：这里不能用 state == Ready 作为跳过条件。窗口内的断线被抑制时状态会停在
        // 旧的 Ready（假连接），拿它当健康信号就会永久漏掉这次重连。
        connectionAttemptStarted = false
        scheduleBackoffRetry(DisconnectReason.RemoteClosed)
    }

    /** 待核对的目标设备；服务启动时用它补一次状态核对（优先返回当前窗口目标，否则任一留存记录）。 */
    @Synchronized
    fun pendingBondRemovalAddress(): String? {
        val target = bondRemovalTarget
        if (target != null) {
            pendingBondRemovals[target.lowercase()]?.let { return it.address }
        }
        return pendingBondRemovals.values.firstOrNull()?.address
    }

    /**
     * 所有待核对设备地址的快照，供服务启动/蓝牙恢复时逐条核对。
     * 只用 [pendingBondRemovalAddress] 会漏掉其余记录，导致它们长期悬空（fix6 P1-4）。
     */
    @Synchronized
    fun pendingBondRemovalAddresses(): List<String> =
        pendingBondRemovals.values.map { it.address }

    /**
     * 进程重建后把落盘的待核对记录读回内存（fix7 P1-3）。
     *
     * 关键约束：**意愿代次不能跨进程复用**。落盘的记录只带地址与「是否欠一次重连」，
     * 读回时统一以当前进程的代次重新锚定；某台设备「是否还该恢复」由持久化意愿
     * （`paused_by_user` / `auto_connect_wanted`）与现场读到的系统配对状态决定，
     * 而不是拿一个早已失效的旧代次去比对。
     *
     * 返回实际恢复的条数。调用方（服务启动）应在恢复设备记忆之后、核对配对状态之前调用。
     */
    @Synchronized
    fun restorePendingBondRemovals(): Int {
        val store = pendingStore ?: return 0
        val persisted = store.read()
        if (persisted.isEmpty()) {
            if (pendingBondRemovals.isNotEmpty()) persistPendingBondRemovals()
            return 0
        }
        var restored = 0
        persisted.forEach { record ->
            val key = record.address.lowercase()
            // 本进程已存在同设备的更新记录时不覆盖，避免把新证据算出来的结论冲掉。
            if (pendingBondRemovals.containsKey(key)) return@forEach
            pendingBondRemovals[key] = PendingBondRemoval(
                address = record.address,
                wishVersion = connectionWishVersion,
                deferredReconnect = record.deferredReconnect,
                certainty = record.certainty,
                // 欠账同样重新锚定：跨进程的旧代次没有意义。
                debtWishVersion = connectionWishVersion,
                // 「进入不确定的时刻」是 wall clock，必须原样保留，否则重启会把期限重新计时。
                uncertainSinceMillis = record.uncertainSinceMillis,
            )
            restored += 1
        }
        if (restored > 0) {
            persistPendingBondRemovals()
            log("Restored pending bond removals count=$restored")
        }
        return restored
    }

    /**
     * 待核对记录只在进程内增删；每次增删都必须同步落盘，否则跨进程重建会丢欠账。
     *
     * @return 是否写成功；没有配置存储（纯内存测试）时视为成功。
     */
    private fun persistPendingBondRemovals(): Boolean {
        val store = pendingStore ?: return true
        val persisted = store.write(pendingBondRemovals.values.toList())
        if (!persisted) log("Failed to persist pending bond removals")
        return persisted
    }

    /**
     * 新进程启动时把待核对线索读回来，并用**当前**代次重新锚定。
     *
     * 为什么必须落盘（Codex 复审 P1-2）：状态是内存量，进程被回收后「已知需要核对」
     * 就彻底失忆，重建时会从 Idle 直接 Connecting——既有缺口正是这样退回盲连的。
     * 代次不能落盘（写盘再读回只会得到过期数字），所以恢复时统一改成当前代次，
     * 与 [restorePendingBondRemovals] 的口径一致。
     *
     * @return 恢复的线索条数。
     */
    @Synchronized
    fun restorePairingVerificationClues(): Int {
        val store = verificationStore ?: return 0
        // 读盘抛异常（Framework 实现损坏 / 磁盘不可达）必须显式降级：
        // 不得静默宣称「责任已跨重建恢复」。置失败标志并返回 0，调用方据此不进入核对终态。
        val stored = runCatching { store.read() }.getOrElse { ex ->
            pairingVerificationRestoreFailed = true
            log("Failed to read pairing verification clues: ${ex.message}")
            return 0
        }
        if (stored.isEmpty()) return 0
        var restored = 0
        stored.forEach { clue ->
            val address = clue.address.trim()
            if (address.isEmpty()) return@forEach
            val key = address.lowercase()
            // 已有内存记录时不覆盖「听过 BOND_NONE」这条更强的证据。
            val existing = pairingVerificationClues[key]
            pairingVerificationClues[key] = clue.copy(
                address = address,
                wishVersion = connectionWishVersion,
                bondNoneObserved = clue.bondNoneObserved || existing?.bondNoneObserved == true,
            )
            restored += 1
        }
        if (restored > 0) {
            pairingVerificationRestoreFailed = false
            log("Restored pairing verification clues count=$restored")
        }
        return restored
    }

    private fun hasPairingVerificationClue(deviceAddress: String): Boolean =
        pairingVerificationClues.containsKey(deviceAddress.lowercase())

    /**
     * 记下/更新一条待核对线索，并**当场同步落盘**。
     *
     * 首次观测时刻只在新建时写：它是「这条责任已经悬了多久」的锚点，
     * 每次重查都刷新会让有界重查永远显得刚开始。
     */
    private fun upsertPairingVerificationClue(deviceAddress: String, bondNoneObserved: Boolean) {
        val key = deviceAddress.lowercase()
        val now = nowMillis()
        val existing = pairingVerificationClues[key]
        pairingVerificationClues[key] = PairingVerificationClue(
            address = deviceAddress,
            wishVersion = existing?.wishVersion ?: connectionWishVersion,
            firstObservedMillis = existing?.firstObservedMillis?.takeIf { it > 0L } ?: now,
            lastCheckedMillis = existing?.lastCheckedMillis ?: 0L,
            checks = existing?.checks ?: 0,
            bondNoneObserved = bondNoneObserved || existing?.bondNoneObserved == true,
        )
        persistPairingVerificationClues()
    }

    /** 一次有界重查完成：只记次数与时刻，不改变责任是否存在（结论由读数决定）。 */
    @Synchronized
    fun notePairingVerificationChecked(deviceAddress: String) =
        markPairingVerificationChecked(deviceAddress)

    private fun markPairingVerificationChecked(deviceAddress: String) {
        val key = deviceAddress.lowercase()
        val existing = pairingVerificationClues[key] ?: return
        pairingVerificationClues[key] = existing.copy(
            lastCheckedMillis = nowMillis(),
            checks = existing.checks + 1,
        )
        persistPairingVerificationClues()
    }

    private fun clearPairingVerificationClue(deviceAddress: String) {
        if (pairingVerificationClues.remove(deviceAddress.lowercase()) != null) {
            persistPairingVerificationClues()
        }
    }

    private fun clearAllPairingVerificationClues() {
        if (pairingVerificationClues.isEmpty()) return
        pairingVerificationClues.clear()
        persistPairingVerificationClues()
    }

    /**
     * 把内存里的待核对线索落盘。
     *
     * 写失败（返回 false 或抛异常）只代表「没可靠保存」，**绝不**等于「责任不存在」：
     * 责任仍在内存里，当前进程照样按有线索处理（Codex 复审 P1-3）。
     * 用 [pairingVerificationPersistFailed] 把「内存已登记」与「已可靠保存」区分开，
     * 供诊断观察，避免谎称责任已跨进程保留。无存储（纯内存测试）时视为成功。
     */
    private fun persistPairingVerificationClues(): Boolean {
        val store = verificationStore ?: return true
        val result = runCatching { store.write(pairingVerificationClues.values.toList()) }
        return when {
            result.isFailure -> {
                pairingVerificationPersistFailed = true
                log("Failed to persist pairing verification clues: ${result.exceptionOrNull()?.message}")
                false
            }
            result.getOrDefault(false) -> {
                pairingVerificationPersistFailed = false
                true
            }
            else -> {
                pairingVerificationPersistFailed = true
                log("Failed to persist pairing verification clues")
                false
            }
        }
    }

    /**
     * 记下「该地址仍欠一次重连」，并**当场同步落盘**。
     *
     * 原实现要等 endBondRemoval 才把欠账合并写盘；进程若在「断线之后、窗口结束之前」被杀，
     * 磁盘上只剩 deferredReconnect=false，用户的重连意愿就永久丢了（fix8 P1-4）。
     *
     * 同时记下欠账属于**当前**这个代次：之后用户在同一设备上重新发起连接会产生新代次，
     * 那时这份旧欠账必须被认出来作废，不能顺手套到新连接上（fix9 P1-3）。
     */
    private fun rememberDeferredReconnect(address: String) {
        bondRemovalDeferredReconnect = DeferredReconnect(address, connectionWishVersion)
        val key = address.lowercase()
        val existing = pendingBondRemovals[key]
        if (existing != null && (!existing.deferredReconnect || existing.debtWishVersion != connectionWishVersion)) {
            pendingBondRemovals[key] = existing.copy(
                deferredReconnect = true,
                debtWishVersion = connectionWishVersion,
            )
        }
        persistPendingBondRemovals()
    }

    /**
     * 用可靠的配对状态证据处理待核对记录。
     *
     * 证据来源：系统 [android.bluetooth.BluetoothDevice.ACTION_BOND_STATE_CHANGED] 广播，
     * 或服务启动时重新读取配对列表。只处理同一台设备，并在动手前复核意愿代次——
     * 等待期间用户暂停或换设备时，后续证据不得覆盖新意愿。
     *
     * 两种「还没定论」的方向相反，必须分开处理（fix9 P1-2）：
     * - 系统已接受解绑（[PendingBondCertainty.AWAITING]）：**仍在列表里**不能证明解绑没发生，
     *   异步删配对可能稍后才落地，所以不能据此收口；
     * - 系统明确拒绝（[PendingBondCertainty.CONTRADICTED]）：**列表里读不到**就是当初被拒的那份
     *   矛盾证据，换个入口再读一次不算新证据，只认 BOND_NONE。
     * 两者都不能永久悬空：超过 [bondRemovalConfirmTimeoutMillis] 后按当时的可靠读数收口，
     * 下一次核对入口（服务启动 / 蓝牙恢复 / 配对状态变化）就会执行到。
     */
    @Synchronized
    fun resolvePendingBondRemoval(
        deviceAddress: String,
        stillBonded: Boolean,
        /**
         * 本次读到的「不在配对列表里」是否来自系统真正广播的 BOND_NONE。
         *
         * 从 `bondedDevices` 里读不到只是弱证据：当初「系统拒绝解绑 + 列表里又没有它」
         * 正是被判为矛盾、悬而未决的那份状态，换个入口再读一次并不会变成新证据（fix8 P1-3）。
         */
        bondNoneObserved: Boolean = false,
    ): PendingBondResolution {
        val key = deviceAddress.lowercase()
        var pending = pendingBondRemovals[key] ?: return PendingBondResolution.NONE
        if (!pending.address.equals(deviceAddress, ignoreCase = true)) return PendingBondResolution.NONE

        // 不确定的状态要能自己到期：没有时间戳就先补一个（旧记录 / 刚重启），
        // 否则一旦错过 BOND_NONE 广播就会永久卡在「未确认」。
        if (pending.certainty != PendingBondCertainty.SETTLED && pending.uncertainSinceMillis == 0L) {
            pending = pending.copy(uncertainSinceMillis = nowMillis())
            pendingBondRemovals[key] = pending
            persistPendingBondRemovals()
        }
        val expired = pending.certainty != PendingBondCertainty.SETTLED &&
            !bondNoneObserved &&
            nowMillis() - pending.uncertainSinceMillis >= bondRemovalConfirmTimeoutMillis

        if (!stillBonded) {
            // 未定论的记录：只凭「列表读不到」不得再判一次成功，等 BOND_NONE 或期限。
            if (pending.certainty != PendingBondCertainty.SETTLED && !bondNoneObserved && !expired) {
                return PendingBondResolution.PENDING_CONFLICT
            }
            // 确认已解绑：消费该设备的待核对记录。
            pendingBondRemovals.remove(key)
            // 只清属于该设备的欠账。别的设备的迟到解绑证据不得清掉当前窗口的欠账，
            // 否则 A 的结果会把 B 待恢复的重连一起抹掉（fix7 P1-1）。
            if (bondRemovalDeferredReconnect?.address?.equals(deviceAddress, ignoreCase = true) == true) {
                bondRemovalDeferredReconnect = null
            }
            persistPendingBondRemovals()
            // 只有执行时仍确认需要停止的是「当前服务目标」才动连接/停服务；
            // 删的是别的设备时，绝不停掉当前 iPhone 的 GATT 或清它的意图（P1-1）。
            return if (pending.address.equals(currentAddress(), ignoreCase = true)) {
                forgetRemovedDevice()
                PendingBondResolution.REMOVED
            } else {
                PendingBondResolution.REMOVED_OTHER
            }
        }

        // 解绑窗口仍在进行：早到的「仍配对」证据不能提前消费记录，
        // 否则窗口内欠下的重连会因记录已删而无处合并。统一交给 endBondRemoval 收口（fix6 P1-1）。
        if (bondRemovalTarget?.equals(deviceAddress, ignoreCase = true) == true) {
            return PendingBondResolution.WINDOW_ACTIVE
        }

        // 仍配对：可能要补窗口内被抑制的那一次重连。先把欠账标记同步到断线代次。
        if (pending.wishVersion != connectionWishVersion) {
            // 等待期间用户已改变意愿（暂停或换设备）：旧记录作废，绝不能覆盖新意愿。
            pendingBondRemovals.remove(key)
            persistPendingBondRemovals()
            return PendingBondResolution.SKIPPED_STALE_WISH
        }
        // 「系统已接受解绑、结果还没稳定」：此刻**仍在配对列表里**不能证明解绑没发生。
        // 异步删配对可能稍后才落地，据此收口就会把「还在删」当成「删失败」，
        // 从而提前恢复连接、并让那条待核对记录永远消失（fix9 P1-2）。
        // 不消费记录、不恢复连接，等真正的 BOND_NONE 或到期。
        if (pending.certainty == PendingBondCertainty.AWAITING && !expired) {
            return PendingBondResolution.PENDING_IN_FLIGHT
        }
        // [PendingBondCertainty.CONTRADICTED] 走到这里说明「现在可靠地读到仍配对」，
        // 与当初的「系统明确拒绝」一致，矛盾已经消失，可以按正常的仍配对路径收口。
        if (!bluetoothAvailable) {
            // 蓝牙暂不可用：只表明「此刻不能恢复」，不表明「无需恢复」。
            // 消费记录会丢失用户未变的意愿所欠下的重连，所以必须保留待核对记录，
            // 等蓝牙恢复后由 onBluetoothPowerStateChanged / 服务 reconcile 重新协调（P1-4）。
            return PendingBondResolution.SKIPPED_NO_INTENT
        }
        if (!hasConnectionIntent() || !shouldAutoConnect()) {
            // 已无连接意图（如用户主动断开且非自动连接）：债务作废，清理记录。
            pendingBondRemovals.remove(key)
            persistPendingBondRemovals()
            return PendingBondResolution.SKIPPED_NO_INTENT
        }
        // 记录属于另一台设备时，这份欠账在当前场景不适用：只清它自己的记录。
        // 若继续走下去，[scheduleBackoffRetry] 会按「当前设备」补重连，
        // 变成 B 的欠账重建 A 的连接（fix7 P1-1）。
        val current = currentAddress()
        if (current == null || !current.equals(pending.address, ignoreCase = true)) {
            pendingBondRemovals.remove(key)
            persistPendingBondRemovals()
            return PendingBondResolution.SKIPPED_OTHER_DEVICE
        }
        if (!pending.deferredReconnect) {
            // 窗口内没发生断线：会话健康，无需重建，消费记录。
            pendingBondRemovals.remove(key)
            persistPendingBondRemovals()
            return PendingBondResolution.STILL_BONDED_NO_RECONNECT_NEEDED
        }
        if (retryHandle != null) {
            // 已有排队中的重试在处理欠账，消费记录，避免重复发起。
            pendingBondRemovals.remove(key)
            persistPendingBondRemovals()
            return PendingBondResolution.SKIPPED_PENDING_RETRY
        }
        // 按欠账补恰好一次重连，然后消费记录。
        pendingBondRemovals.remove(key)
        bondRemovalDeferredReconnect = null
        persistPendingBondRemovals()
        connectionAttemptStarted = false
        scheduleBackoffRetry(DisconnectReason.RemoteClosed)
        return PendingBondResolution.RESTORED
    }

    /**
     * 确认仍配对时，把连接意愿恢复到解绑前。
     * 用户原本主动暂停则保持暂停，绝不替用户做主连接；
     * 意图仍在（连接本来就没断）时不重复发起 GATT，避免无谓重连；
     * 等待期间用户已改变意愿（版本不一致）时直接返回，绝不覆盖最新操作。
     */
    @Synchronized
    fun restoreConnectionWish(deviceAddress: String, wish: ConnectionWish) {
        if (!isWishCurrent(wish)) return
        if (wish.pausedByUser) return
        intentStore?.setPausedByUser(false)
        if (!wish.wasConnecting) return
        val current = mutableIntent.value
        if (current is ConnectionIntent.Connecting || current is ConnectionIntent.Active) return
        prepareConnectionState(deviceAddress)
        // 有未核实的配对线索时 prepareConnectionState 会停在核对终态，
        // 这里不得再绕过它盲连（Codex 复审 P1-3：普通入口一律不许绕过核对）。
        if (mutableState.value == AncsConnectionState.PairingNeedsVerification) return
        connectNow()
    }

    /**
     * 确认已解绑：停止一切连接尝试并清空内存中的连接意图。
     * 不写「用户主动暂停」持久化标记，避免影响用户日后重新配对后的自动连接口径。
     */
    @Synchronized
    fun forgetRemovedDevice() {
        systemWaitActive = false
        cancelRetry()
        connectionAttemptStarted = false
        transport.close()
        // 配对已被可靠确认删除：核对责任已由「已确认解绑」收口，留着只会重复提示。
        clearAllPairingVerificationClues()
        mutableIntent.value = ConnectionIntent.Idle
        mutableState.value = AncsConnectionState.Idle
        log("Pairing removed; connection discarded")
    }

    @Synchronized
    fun onBluetoothPowerStateChanged(powerState: BluetoothPowerState) {
        when (powerState) {
            BluetoothPowerState.Off,
            BluetoothPowerState.TurningOff,
            -> {
                if (mutableIntent.value == ConnectionIntent.DisconnectedByUser) return
                bluetoothAvailable = false
                systemWaitActive = false
                cancelRetry()
                connectionAttemptStarted = false
                transport.close()
                mutableState.value = AncsConnectionState.BluetoothOff
                log("Bluetooth state=${DisconnectReason.BluetoothOff}")
            }

            BluetoothPowerState.On -> {
                val wasUnavailable = !bluetoothAvailable
                bluetoothAvailable = true
                if (wasUnavailable) {
                    resetFailureCycle()
                    connectionAttemptStarted = false
                    val target = currentAddress()
                    // 关蓝牙前欠着核对责任：这是「已知需要核对」，不是「重新开始」。
                    // 直接排固定恢复重试等于盲连，必须维持核对终态等可靠读数裁决（Codex 复审 P1-2）。
                    val pendingVerification = target != null && hasPairingVerificationClue(target)
                    when {
                        pendingVerification -> {
                            mutableState.value = AncsConnectionState.PairingNeedsVerification
                            log("Bluetooth on; pairing verification still pending")
                        }
                        hasConnectionIntent() -> scheduleFixedRecovery()
                    }
                }
            }

            BluetoothPowerState.TurningOn,
            BluetoothPowerState.Unknown,
            -> Unit
        }
    }

    private fun onTransportEvent(event: AncsTransportEvent) {
        when (event) {
            is AncsTransportEvent.Log -> appendLog(event.entry.copy(message = sanitize(event.entry.message)))
            is AncsTransportEvent.NotificationReceived -> {
                lastActivityMillis = nowMillis()
                mutableNotificationEvents.tryEmit(event.event)
            }
            is AncsTransportEvent.NotificationAttributesResolved -> {
                lastActivityMillis = nowMillis()
                mutableResolvedNotifications.tryEmit(event.data)
            }
            is AncsTransportEvent.StateChanged -> onTransportStateChanged(event.state, event.sessionId)
        }
    }

    @Synchronized
    private fun onTransportStateChanged(newState: AncsConnectionState, sessionId: Long) {
        // 迟到事件作废（会话身份，不是布尔标记）：事件自带它发出时传输层所处的会话号，
        // 与传输层实时会话号不一致，说明它属于**已经被拆掉的旧会话**。
        // 典型现场：GATT 回调线程通过活动性检查后被挂起 → 握手超时拆掉旧会话 →
        // 重试开了新会话 → 这条旧 Ready 才被处理。若不丢弃，会得到一个
        // 「显示已连接、GATT 已关、没有任何定时器」的假连接。
        val liveSession = transport.currentSessionId()
        if (sessionId != liveSession) {
            log("Dropped stale transport state=${phaseName(newState)} sent=$sessionId live=$liveSession")
            return
        }
        // Ignore late callbacks after user disconnect, permission loss, or Bluetooth off.
        if (!hasConnectionIntent() || !bluetoothAvailable) return
        if (systemWaitActive && newState !is AncsConnectionState.Connecting) {
            systemWaitActive = false
            cancelRetry()
        }
        when (newState) {
            AncsConnectionState.Ready -> {
                // 已被握手超时判定作废的会话不许被迟到的 Ready 复活：
                // 那种「已连接」没有 GATT 承载、也没有任何定时器，比卡在连接中更难恢复。
                if (handshakeAbandoned) return
                cancelRetry()
                resetFailureCycle()
                // B 实验候选：成功恢复后清零探测计数，下一次长断连重新从 1 计起。
                candidatePolicy.onProbeResult(true)
                pausedProbeAttempts = 0
                // 窗口内自主恢复成功：没有欠下的重连要补，窗口结束时也不该再动这条会话。
                bondRemovalDeferredReconnect = null
                connectionAttemptStarted = true
                // 刚建立会话时重置心跳基线，避免"刚连上就被判假死"。
                lastActivityMillis = nowMillis()
                currentAddress()?.let { address ->
                    mutableIntent.value = ConnectionIntent.Active(address)
                }
                mutableState.value = AncsConnectionState.Ready
                log("Connection ready")
            }

            is AncsConnectionState.Failed -> {
                cancelHandshakeWatchdog()
                scheduleBackoffRetry(DisconnectReason.GattFailed)
            }
            is AncsConnectionState.Disconnected -> {
                cancelHandshakeWatchdog()
                scheduleBackoffRetry(DisconnectReason.RemoteClosed)
            }
            AncsConnectionState.BluetoothOff,
            AncsConnectionState.PermissionRequired,
            AncsConnectionState.ReconnectPaused,
            is AncsConnectionState.WaitingToRetry,
            AncsConnectionState.Idle,
            // PairingNeedsVerification 只由仓库内部（onPairingRecordLost）设置，
            // 传输层永远不会发出它；这里仅作穷举防御——撤销握手定时器、不改状态。
            AncsConnectionState.PairingNeedsVerification,
            -> {
                // 已离开握手态：即使传输层以后新增这些事件，也不留下空转的握手定时器。
                cancelHandshakeWatchdog()
            }

            // PairingFailed is emitted from the transport (AncsGattClient) when the LE bond /
            // link encryption could not be established. It is terminal: surface it without
            // scheduling the backoff reconnect loop.
            AncsConnectionState.PairingFailed -> enterPairingFailed()

            AncsConnectionState.Connecting,
            AncsConnectionState.DiscoveringServices,
            AncsConnectionState.Subscribing,
            -> {
                mutableState.value = newState
                // 每前进一阶段就重置计时：三个阶段各自有界，不是一路共用同一个期限。
                // 系统等待路径（autoConnect）允许长时间挂在 Connecting，由 SYSTEM_WAIT_WATCHDOG
                // 负责，不能用手握超时去打断它。
                if (newState != AncsConnectionState.Connecting || !systemWaitActive) {
                    armHandshakeWatchdog(newState)
                }
            }
        }
    }

    private fun canBeginConnection(): Boolean {
        if (!bluetoothAvailable || retryHandle != null || connectionAttemptStarted) return false
        if (mutableIntent.value == ConnectionIntent.DisconnectedByUser) return false
        return when (mutableState.value) {
            AncsConnectionState.DiscoveringServices,
            AncsConnectionState.Subscribing,
            AncsConnectionState.Ready,
            AncsConnectionState.ReconnectPaused,
            is AncsConnectionState.WaitingToRetry,
            // 「配对状态需要核对」不是普通可重试状态：配对还在不在尚未确认，
            // 任何自动入口（含粘性重建、开机、界面重试）都不许从这里直连。
            // 唯一出口是核对通过后的显式入口 [resumeAfterPairingVerified]（Codex 复审 P1-3）。
            AncsConnectionState.PairingNeedsVerification,
            -> false

            AncsConnectionState.Idle,
            AncsConnectionState.Connecting,
            AncsConnectionState.BluetoothOff,
            AncsConnectionState.PermissionRequired,
            is AncsConnectionState.Failed,
            is AncsConnectionState.Disconnected,
            AncsConnectionState.PairingFailed,
            -> true
        }
    }

    @Synchronized
    private fun connectNow() {
        val address = currentAddress() ?: return
        if (!bluetoothAvailable || mutableIntent.value == ConnectionIntent.DisconnectedByUser) return
        // 连接发起前的副作用钩子（Service 注入：补齐 LE 绑定，让 iOS 在配对/连接时弹出请求）。
        onBeforeConnect?.invoke(address)

        systemWaitActive = false
        retryHandle = null
        connectionAttemptStarted = true
        // 这是一次全新的会话，之前的作废标记只对被拆掉的旧会话有效。
        handshakeAbandoned = false
        mutableIntent.value = ConnectionIntent.Connecting(address)
        mutableState.value = AncsConnectionState.Connecting
        transport.close()
        log("Connecting to selected paired device")
        val started = transport.connect(address)
        if (started.isSuccess) {
            // 传输层可能永远不回调（蓝牙通道已开、服务发现卡住的现场形态），
            // 必须在这里自带一个有界超时，否则本次尝试没有任何定时器在跑。
            // 若传输层已在 connect() 内同步发出过状态事件，则尊重它装的期限，
            // 不要把已经前进到「发现服务」的期限又退回「连接」的期限。
            if (handshakeHandle == null) armHandshakeWatchdog(AncsConnectionState.Connecting)
        } else if (started.exceptionOrNull() is PairedDeviceUnavailableException) {
            enterPairingFailed()
        } else {
            scheduleBackoffRetry(DisconnectReason.GattFailed)
        }
    }

    private fun enterPairingFailed() {
        systemWaitActive = false
        connectionAttemptStarted = false
        cancelRetry()
        resetFailureCycle()
        mutableState.value = AncsConnectionState.PairingFailed
        log("Pairing failed; awaiting manual re-pair")
    }

    /**
     * 当前配对证据代次。读数方必须在**读配对表之前**取号，调用判定方法时带回；
     * 号不一致说明读表期间又有了新证据，本次读数只是迟到快照（Codex 复审 P1-4）。
     */
    @Synchronized
    fun pairingEvidenceToken(): Long = bondEvidenceToken

    /**
     * 登记「系统对这个地址广播过 BOND_NONE」。
     *
     * 只登记事实、不切换状态：单凭一条广播不足以定性（配对流程本身的 NONE 也会走到这里），
     * 但它是后续把「空表」升级为可靠缺失的必要证据（Codex 复审 P1-1）。
     */
    @Synchronized
    fun noteBondNoneObserved(deviceAddress: String): Boolean {
        if (mutableIntent.value == ConnectionIntent.DisconnectedByUser) return false
        val target = currentAddress() ?: return false
        if (!target.equals(deviceAddress, ignoreCase = true)) return false
        if (bondRemovalTarget?.equals(deviceAddress, ignoreCase = true) == true) return false
        if (pendingBondRemovals.containsKey(deviceAddress.lowercase())) return false
        // 同目标、被接受的 BOND_NONE 是新的配对证据：必须使仍在飞行中的旧读数失效。
        // 否则「读到仍在表里 → 随后收到 BOND_NONE → 旧的'仍在'结果晚到」会被当成有效证据放行，
        // 把已观察到 NONE 的设备又接回（Codex 复审 P1-1）。
        bondEvidenceToken += 1
        upsertPairingVerificationClue(deviceAddress, bondNoneObserved = true)
        return true
    }

    /**
     * 观测到 BOND_BONDED：无论当前状态如何，都让仍在飞行中的旧读数作废。
     *
     * 典型交错（Codex 复审 P1-4）：服务读到「目标不在表里」→ 用户此刻完成重新配对并广播
     * BOND_BONDED → 恢复先执行 → 旧的缺失结果才到达。没有这一步，App 会把已修好的设备
     * 钉死在新状态里，直到下一次外部事件。
     */
    @Synchronized
    fun noteBondedEvidenceObserved(deviceAddress: String) {
        val target = currentAddress() ?: return
        if (target.equals(deviceAddress, ignoreCase = true)) bondEvidenceToken += 1
    }

    /** 该地址是否欠一次配对核对（终态或线索，两者之一即可）。 */
    @Synchronized
    fun hasPairingVerificationResponsibility(deviceAddress: String): Boolean =
        hasPairingVerificationClue(deviceAddress) ||
            (mutableState.value == AncsConnectionState.PairingNeedsVerification &&
                currentAddress()?.equals(deviceAddress, ignoreCase = true) == true)

    /** 当前所有欠核对的地址（供服务在启动/蓝牙恢复时逐个补核对）。 */
    @Synchronized
    fun pairingVerificationClueAddresses(): List<String> =
        pairingVerificationClues.values.map { it.address }

    /** 是否亲耳听过系统对该地址广播 BOND_NONE（决定「空表」能否升级为缺失）。 */
    @Synchronized
    fun bondNoneObserved(deviceAddress: String): Boolean =
        pairingVerificationClues[deviceAddress.lowercase()]?.bondNoneObserved == true

    /**
     * 用可靠的配对表读数定性：目标确实不在配对表里。
     *
     * 服务层负责「读数可靠」这一半（权限、蓝牙、表内容，见 [classifyBondTarget] 与
     * [PairingVerificationPolicy]）；仓库负责身份、意愿、未决解绑与代次这一半。
     *
     * 与 [forgetRemovedDevice] 的关键差异：**不清连接意图、不清记忆、不停服务**——
     * 记住的地址就是 BOND_BONDED 时身份匹配的依据，配对恢复后要凭它自动接回（Codex 设计③）。
     *
     * @param observedToken 读数方在**读表之前**取的 [pairingEvidenceToken]；不一致即迟到快照。
     * @param bondNoneObserved 读数方是否亲耳听过系统对该地址广播 BOND_NONE（只用于如实记录证据）。
     * @return true 表示已切换到 [AncsConnectionState.PairingNeedsVerification]。
     */
    @Synchronized
    fun onPairingRecordLost(
        deviceAddress: String,
        observedToken: Long = bondEvidenceToken,
        bondNoneObserved: Boolean = false,
    ): Boolean {
        // 蓝牙不可用时配对表读数本身不可信：保持「暂不可确认」，但必须留下核对责任，
        // 否则蓝牙恢复后没有任何入口会再检查一次（Codex 复审 P1-1）。
        if (!bluetoothAvailable) {
            retainClueOnly(deviceAddress)
            return false
        }
        if (bondRemovalTarget?.equals(deviceAddress, ignoreCase = true) == true) return false
        if (pendingBondRemovals.containsKey(deviceAddress.lowercase())) return false
        val target = currentAddress() ?: return false
        if (!target.equals(deviceAddress, ignoreCase = true)) return false
        if (mutableIntent.value == ConnectionIntent.DisconnectedByUser) return false
        if (mutableState.value == AncsConnectionState.PairingNeedsVerification) return false
        // 读表期间世界又变了（例如已重新配对）：本次读数作废，只保留待核对责任等下一次可靠读数，
        // 绝不据此把已经修好的设备钉在核对态里（Codex 复审 P1-4）。
        if (observedToken != bondEvidenceToken) {
            retainClueOnly(deviceAddress)
            log("Pairing loss evidence is stale; awaiting a fresh read")
            return false
        }
        // 本次可靠读数已经重新建立了当前目标的核对责任，之前的“恢复记录读失败”熔断可被取代。
        pairingVerificationRestoreFailed = false
        enterPairingNeedsVerification(bondNoneObserved)
        return true
    }

    /**
     * 「配对已核实、请求恢复」的**唯一**出口（Codex 复审 P1-3）。
     *
     * 为什么不能复用 [beginConnection]：那个入口描述的是「想连」，并不知道配对是否核实过；
     * 把它放行就等于让任何自动路径绕过核对。这里把身份、意愿、未决解绑、代次四件事
     * 放在同一个裁决边界里复核，全部满足才建立**一次** GATT。
     */
    @Synchronized
    fun resumeAfterPairingVerified(
        deviceAddress: String,
        observedToken: Long = bondEvidenceToken,
    ): Boolean {
        if (!bluetoothAvailable) return false
        if (!hasConnectionIntent() || !shouldAutoConnect()) return false
        if (mutableIntent.value == ConnectionIntent.DisconnectedByUser) return false
        val target = currentAddress() ?: return false
        if (!target.equals(deviceAddress, ignoreCase = true)) return false
        if (bondRemovalTarget?.equals(deviceAddress, ignoreCase = true) == true) return false
        if (pendingBondRemovals.containsKey(deviceAddress.lowercase())) return false
        // 迟到读数不得放行：读数之后若又有新证据（再次丢失 / 再次配对），本次「已核实」不成立。
        if (observedToken != bondEvidenceToken) return false

        val clue = pairingVerificationClues[deviceAddress.lowercase()]
        val terminal = mutableState.value == AncsConnectionState.PairingNeedsVerification
        // 没有任何核对责任时，这条入口不成立——绝不凭空发起连接。
        if (!terminal && clue == null) return false
        // 等待期间用户已改变意愿（换设备 / 暂停）：旧线索作废，不恢复（Codex 设计③）。
        if (clue != null && clue.wishVersion != connectionWishVersion) {
            clearPairingVerificationClue(deviceAddress)
            log("Pairing verification clue is stale; dropped without resuming")
            return false
        }

        // 可靠读数已经确认当前目标仍在：解除“恢复记录读失败”熔断。
        pairingVerificationRestoreFailed = false
        // 核对通过：责任收口（先消费证据，再决定是否真的需要重建会话）。
        clearPairingVerificationClue(deviceAddress)
        when (mutableState.value) {
            // 会话本身就健康（或正在建立）：核对只需要收口责任，不要拆掉一条好链路。
            AncsConnectionState.Ready,
            AncsConnectionState.Connecting,
            AncsConnectionState.DiscoveringServices,
            AncsConnectionState.Subscribing,
            -> {
                bondEvidenceToken += 1
                log("Pairing verified; existing session kept")
                return false
            }

            else -> Unit
        }

        bondEvidenceToken += 1
        systemWaitActive = false
        cancelRetry()
        resetFailureCycle()
        connectionAttemptStarted = false
        transport.close()
        connectNow()
        log("Pairing verified; resuming connection once")
        return true
    }

    /**
     * 不可判定时只留责任、不动状态：把「欠一次核对」落盘，等可靠读数（服务有界重查 /
     * 蓝牙恢复 / 配对广播 / 进程重建）再裁决。
     */
    private fun retainClueOnly(deviceAddress: String) {
        val target = currentAddress() ?: return
        if (!target.equals(deviceAddress, ignoreCase = true)) return
        if (mutableIntent.value == ConnectionIntent.DisconnectedByUser) return
        if (bondRemovalTarget?.equals(deviceAddress, ignoreCase = true) == true) return
        if (pendingBondRemovals.containsKey(deviceAddress.lowercase())) return
        upsertPairingVerificationClue(deviceAddress, bondNoneObserved = bondNoneObserved(deviceAddress))
    }

    private fun enterPairingNeedsVerification(bondNoneObserved: Boolean = false) {
        systemWaitActive = false
        connectionAttemptStarted = false
        // 停掉退避重试与暂停态探测：配对记录没了，继续 GATT 空转只会反复撞
        // 「Selected device is no longer bonded」（Codex 设计①「停止无意义的自动连接循环」）。
        cancelRetry()
        resetFailureCycle()
        transport.close()
        // 意图保持不变：地址是后续身份匹配的必要目标信息（设计测试①）。
        mutableState.value = AncsConnectionState.PairingNeedsVerification
        currentAddress()?.let { upsertPairingVerificationClue(it, bondNoneObserved = bondNoneObserved) }
        bondEvidenceToken += 1
        log("Pairing record lost for current target; awaiting user verification")
    }

    private fun scheduleBackoffRetry(reason: DisconnectReason) {
        if (!bluetoothAvailable || !hasConnectionIntent() || retryHandle != null) return
        // 解绑窗口内，系统正在删除这条配对时不要自动重连回去；约束仅针对该地址。
        val target = bondRemovalTarget
        if (target != null && target.equals(currentAddress(), ignoreCase = true)) {
            // 记下「这次断线还没被处理」，并绑定目标与代次，窗口结束时由 endBondRemoval() 补一次。
            rememberDeferredReconnect(target)
            log("Reconnect deferred during bond removal reason=$reason")
            return
        }
        // 已处于暂停态：不再走退避序列，仅保持低频探测等待设备回来
        if (mutableState.value == AncsConnectionState.ReconnectPaused) {
            scheduleCandidatePausedProbe()
            return
        }

        connectionAttemptStarted = false
        consecutiveFailures += 1
        if (consecutiveFailures >= maxConsecutiveFailures) {
            mutableState.value = AncsConnectionState.ReconnectPaused
            log("Reconnect paused reason=$reason failures=$consecutiveFailures")
            scheduleCandidatePausedProbe()
            return
        }

        val delayMillis: Long
        val displayAttempt: Int
        if (FastReconnectPolicy.shouldUseFastRetry(fastRetriesUsed)) {
            // 物理断连后的快速窗口：2 秒级重试，使「走开再回来」能在数秒内恢复。
            fastRetriesUsed += 1
            delayMillis = FastReconnectPolicy.FAST_RETRY_DELAY_MILLIS
            displayAttempt = fastRetriesUsed
        } else {
            delayMillis = backoff.nextDelayMillis()
            displayAttempt = backoff.attempt
        }
        scheduleRetry(delayMillis, displayAttempt)
        log("Schedule retry reason=$reason attempt=$displayAttempt delayMs=$delayMillis fastUsed=$fastRetriesUsed")
    }

    /**
     * 暂停态下的低频探测：不改变 [AncsConnectionState.ReconnectPaused] 展示状态，
     * 每 [pausedProbeDelayMillis] 唤醒一次连接尝试。设备回到范围内即可自动恢复，
     * 无需用户手动点击「重新尝试」；连续失败也不会再退回高频风暴。
     */
    private fun schedulePausedProbe(delayMillis: Long = pausedProbeDelayMillis) {
        if (retryHandle != null) return
        if (!bluetoothAvailable || !hasConnectionIntent()) return

        scheduleGuardedRetry(delayMillis) { startSystemWaitOrFallback() }
        log("Paused probe scheduled delayMs=$delayMillis")
    }

    /**
     * 长断连恢复的下一次探测安排：B 实验候选开启时由 [CandidateDirectReconnectPolicy] 决策。
     *
     * 关键接线选择（Codex 2026-11-12 复审）：候选开启时**直接 GATT 直连**（`connectNow`），
     * 不经过 [startSystemWaitOrFallback]（后者会先 `connectWhenAvailable` 走系统后台等待，
     * 在 iPhone / 魅族 autoConnect 不回调的现场会卡住 5 分钟看门狗）。即"先关闭系统等待再直连"，
     * 而非"继续系统等待"。这样即便真实传输 `systemWaitSupported=true`，候选仍按策略节拍直连，
     * 不被系统等待吞掉——这点由"系统等待受支持但不回调"的定向测试保证。
     *
     * 退避封顶后维持低频直连（[CandidateDirectReconnectPolicy] 不再返回 Stop），
     * 保证设备数小时后回来仍有恢复入口，不与最高优先级目标冲突。
     */
    private fun scheduleCandidatePausedProbe() {
        if (!candidateRecovery) {
            schedulePausedProbe()
            return
        }
        val decision = candidatePolicy.onProbeResult(false)
        if (decision is CandidateDirectReconnectPolicy.Decision.Schedule) {
            pausedProbeAttempts = decision.attempt
            // 直接直连：绕过 startSystemWaitOrFallback 的系统等待分支
            scheduleGuardedRetry(decision.delayMillis) { connectNow() }
            log("Candidate paused probe (direct) scheduled delayMs=${decision.delayMillis} attempt=${decision.attempt}")
        }
    }

    /** A single system-managed GATT wait; never run it alongside a direct connection. */
    @Synchronized
    private fun startSystemWaitOrFallback() {
        retryHandle = null
        if (mutableState.value != AncsConnectionState.ReconnectPaused ||
            !bluetoothAvailable || !hasConnectionIntent() || !shouldAutoConnect()
        ) return
        val address = currentAddress() ?: return
        connectionAttemptStarted = true
        systemWaitActive = true
        // 系统等待也是一次全新会话，清掉上一轮被拆掉的旧会话留下的作废标记。
        handshakeAbandoned = false
        mutableIntent.value = ConnectionIntent.Connecting(address)
        mutableState.value = AncsConnectionState.Connecting
        transport.connectWhenAvailable(address).fold(
            onSuccess = { started ->
                if (started) {
                    log("Waiting for paired device to become available")
                    if (systemWaitActive && mutableState.value == AncsConnectionState.Connecting) {
                        scheduleGuardedRetry(SYSTEM_WAIT_WATCHDOG_MILLIS) { onSystemWaitWatchdog() }
                    }
                } else {
                    // Old/fake transports: retain the existing bounded direct probe.
                    systemWaitActive = false
                    connectionAttemptStarted = false
                    connectNow()
                }
            },
            onFailure = { failure ->
                systemWaitActive = false
                connectionAttemptStarted = false
                if (failure is PairedDeviceUnavailableException) {
                    enterPairingFailed()
                } else if (bluetoothAvailable && hasConnectionIntent() && shouldAutoConnect()) {
                    mutableState.value = AncsConnectionState.ReconnectPaused
                    schedulePausedProbe()
                }
            },
        )
    }
    /** A bounded fallback for a connection wait that never delivered any callback. */
    @Synchronized
    private fun onSystemWaitWatchdog() {
        retryHandle = null
        if (!systemWaitActive || !bluetoothAvailable || !hasConnectionIntent() || !shouldAutoConnect()) return
        systemWaitActive = false
        connectionAttemptStarted = false
        connectNow() // closes the waiting GATT before starting a direct attempt
    }
    private fun scheduleFixedRecovery() {
        if (retryHandle != null) return
        val attempt = (backoff.attempt + 1).coerceAtLeast(1)
        scheduleRetry(BLUETOOTH_ON_RECOVERY_DELAY_MILLIS, attempt)
        log("Schedule Bluetooth recovery delayMs=$BLUETOOTH_ON_RECOVERY_DELAY_MILLIS")
    }

    private fun scheduleRetry(delayMillis: Long, attempt: Int) {
        mutableState.value = AncsConnectionState.WaitingToRetry(attempt, delayMillis)
        scheduleGuardedRetry(delayMillis) { connectNow() }
    }

    /** A stale timer cannot clear or start a newer attempt after cancellation. */
    private fun scheduleGuardedRetry(delayMillis: Long, action: () -> Unit) {
        val generation = ++retryGeneration
        retryHandle = retryScheduler.schedule(delayMillis) {
            synchronized(this) {
                if (generation != retryGeneration) return@synchronized
                retryHandle = null
                // 定时器可能在进入解绑窗口之前就已排队；到期时同样必须让路，
                // 否则窗口内仍会发起 GATT 连接、与系统解绑抢链路。
                // 这里只拦自动重连（所有 call site 都是重试/看门狗），用户主动连接不经此路径。
                val deferredTarget = bondRemovalTarget
                if (deferredTarget != null && deferredTarget.equals(currentAddress(), ignoreCase = true)) {
                    rememberDeferredReconnect(deferredTarget)
                    log("Retry timer deferred during bond removal")
                    return@synchronized
                }
                // 存在未解决的待核对记录时，不得在得到可靠结论前自动重连（fix6 P1-2）。
                val pendingAddress = currentAddress()
                if (pendingAddress != null) {
                    val pendingKey = pendingAddress.lowercase()
                    val existing = pendingBondRemovals[pendingKey]
                    if (existing != null) {
                        // 拦下自动恢复的同时必须留下「仍需恢复」的依据，
                        // 否则后续确认仍配对时会因 deferredReconnect=false 被判「无需重连」而永久漏连（fix7 P1-2）。
                        if (!existing.deferredReconnect) {
                            pendingBondRemovals[pendingKey] = existing.copy(deferredReconnect = true)
                            persistPendingBondRemovals()
                        }
                        log("Retry timer blocked by unresolved pending bond removal")
                        return@synchronized
                    }
                }
                action()
            }
        }
    }

    private fun cancelRetry() {
        retryGeneration++
        retryHandle?.cancel()
        retryHandle = null
        // 主动断开 / 切换设备 / 关蓝牙 / 已连上，都必须同时撤掉握手看门狗。
        cancelHandshakeWatchdog()
    }

    /**
     * 装备握手看门狗。重复调用等于重置计时（新一轮装备会让上一轮失效）。
     *
     * 只在握手三阶段生效；[HandshakeTimeouts.timeoutFor] 返回 null 的状态不设看门狗。
     */
    private fun armHandshakeWatchdog(state: AncsConnectionState) {
        val timeoutMillis = handshakeTimeouts.timeoutFor(state) ?: return
        cancelHandshakeWatchdog()
        val generation = handshakeGeneration
        handshakeHandle = retryScheduler.schedule(timeoutMillis) {
            synchronized(this) { onHandshakeTimeout(state, generation) }
        }
        log("Handshake watchdog armed phase=${phaseName(state)} timeoutMs=$timeoutMillis")
    }

    private fun cancelHandshakeWatchdog() {
        handshakeGeneration++
        handshakeHandle?.cancel()
        handshakeHandle = null
    }

    /**
     * 握手超时：先安全关闭旧会话，再交给既有退避重试。
     *
     * 三道复核缺一不可：
     * ① 代次——旧连接迟到的定时器不许关掉新连接；
     * ② 意愿与蓝牙——用户已主动断开或蓝牙已关时不许复活；
     * ③ 阶段——已经前进或已到 Ready 时不许再动这条会话。
     */
    private fun onHandshakeTimeout(state: AncsConnectionState, generation: Long) {
        if (generation != handshakeGeneration) return
        // 让同一次装备的重复投递也失效。
        cancelHandshakeWatchdog()
        if (!bluetoothAvailable || !hasConnectionIntent()) return
        if (mutableState.value != state) return

        val phase = phaseName(state)
        log("Handshake timeout phase=$phase")
        // 这条会话从此作废：之后任何迟到的 Ready 都不许把它复活成「已连接」。
        handshakeAbandoned = true
        // 停在握手态说明这条会话已经无用：先主动拆链（disconnect + close），
        // 否则会留下「蓝牙层连着、ANCS 层不通」的僵尸链路，下一次连接也会被它拖住。
        // 状态先落到 Failed，保证即使退避调度被拦下，也不会回到「连接中…却没有定时器」。
        mutableState.value = AncsConnectionState.Failed("握手超时（$phase）")
        transport.close()
        // 本次尝试已经作废：即便下面的退避调度被解绑窗口拦下，也不能继续占着
        // 「已有尝试在进行」这个名额，否则 canBeginConnection() 会一直把入口挡在外面。
        connectionAttemptStarted = false
        scheduleBackoffRetry(DisconnectReason.Timeout)
    }

    private fun phaseName(state: AncsConnectionState): String = when (state) {
        AncsConnectionState.Connecting -> "connecting"
        AncsConnectionState.DiscoveringServices -> "discovering_services"
        AncsConnectionState.Subscribing -> "subscribing"
        else -> "unknown"
    }

    private fun resetFailureCycle() {
        consecutiveFailures = 0
        fastRetriesUsed = 0
        backoff.reset()
        // B 实验候选：任何"重新开始"语义（切换设备 / 自动重试 / 蓝牙关开 / 成功连接）都清零探测计数，
        // 让新一轮长断连重新从 1 计起。候选开关关闭时 pausedProbeAttempts 本就恒为 0，此为安全重置。
        candidatePolicy.resetCount()
        pausedProbeAttempts = 0
    }

    private fun hasConnectionIntent(): Boolean = when (mutableIntent.value) {
        is ConnectionIntent.Connecting,
        is ConnectionIntent.Active,
        -> true

        ConnectionIntent.Idle,
        ConnectionIntent.DisconnectedByUser,
        -> false
    }

    private fun currentAddress(): String? = when (val current = mutableIntent.value) {
        is ConnectionIntent.Connecting -> current.deviceAddress
        is ConnectionIntent.Active -> current.deviceAddress
        ConnectionIntent.Idle,
        ConnectionIntent.DisconnectedByUser,
        -> null
    }

    private fun log(message: String) {
        appendLog(AncsLogEntry(nowMillis(), sanitize(message)))
    }

    private fun appendLog(entry: AncsLogEntry) {
        mutableLogs.value = (mutableLogs.value + entry).takeLast(MAX_LOG_ENTRIES)
    }

    private fun sanitize(message: String): String = BLUETOOTH_ADDRESS.replace(message, "<device>")

    private companion object {
        const val MAX_LOG_ENTRIES = 200
        const val NOTIFICATION_EVENT_BUFFER = 128
        const val RESOLVED_EVENT_BUFFER = 64
        const val BLUETOOTH_ON_RECOVERY_DELAY_MILLIS = 1_000L

        /** 假死自愈的固定延迟：稍作停顿再重建，避免原地打转。 */
        const val STALL_RECOVERY_DELAY_MILLIS = 1_500L
        const val DEFAULT_MAX_CONSECUTIVE_FAILURES = 24
        /**
         * 暂停态低频探测间隔。此前为 5 分钟一次，导致 iPhone 在范围内却因连接短暂掉线而进入暂停态时，
         * 新短信/验证码最长要等 5 分钟才被同步（即「最新短信未同步 / 同步很慢」）。
         * 改为 30 秒一次轻量探测：设备回到范围内即可在 30 秒内自动恢复并收到最新通知，
         * 同时仍远低于高频风暴节奏（暂停态每次只尝试一次连接，不会雪崩）。
         */
        const val SYSTEM_WAIT_WATCHDOG_MILLIS = 5 * 60_000L
        const val DEFAULT_PAUSED_PROBE_DELAY_MILLIS = 30_000L

        /**
         * 未定论记录的有界期限。取 60 秒：远长于一次系统解绑（编排窗口 4s + 观察 3s）的
         * 异步落地时间，又短到用户不会觉得「一直显示确认中」。
         */
        const val DEFAULT_BOND_REMOVAL_CONFIRM_TIMEOUT_MILLIS = 60_000L
        val BLUETOOTH_ADDRESS = Regex("(?i)\\b(?:[0-9a-f]{2}:){5}[0-9a-f]{2}\\b")
    }
}
