package com.shuangqiao.ancsdetector.bluetooth

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.shuangqiao.ancsdetector.ancs.AncsUuids
import com.shuangqiao.ancsdetector.ancs.NotificationSourceEvent
import com.shuangqiao.ancsdetector.ancs.NotificationSourceParser
import com.shuangqiao.ancsdetector.ancs.ResolvedAncsNotification
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Result of deciding what to do after an ANCS CCCD descriptor write. Kept as a testable pure
 * function ([classifyDescriptorWrite]) so the GATT callback only dispatches side effects.
 */
internal sealed class DescriptorWriteOutcome {
    data object ContinueSubscribing : DescriptorWriteOutcome()
    data object GenericFailure : DescriptorWriteOutcome()
    data object PairingFailed : DescriptorWriteOutcome()
    data object Ready : DescriptorWriteOutcome()
}

/** GATT_CONN_TERMINATE_PEER_USER — peer (the iPhone) terminated the link. */
private const val GATT_CONN_TERMINATE_PEER_USER = 19

@SuppressLint("MissingPermission")
class AncsGattClient(context: Context) : AncsTransport {
    private val appContext = context.applicationContext
    private val bluetoothManager = appContext.getSystemService(BluetoothManager::class.java)
    private val mutableState = MutableStateFlow<AncsConnectionState>(AncsConnectionState.Idle)
    private val mutableLogs = MutableStateFlow<List<AncsLogEntry>>(emptyList())

    val state: StateFlow<AncsConnectionState> = mutableState.asStateFlow()
    val logs: StateFlow<List<AncsLogEntry>> = mutableLogs.asStateFlow()

    private var eventListener: (AncsTransportEvent) -> Unit = {}
    @Volatile
    private var activeGatt: BluetoothGatt? = null

    /**
     * 连接身份：把会话号**绑定在具体的 GATT 实例上**，而不是回调里现读全局计数器。
     *
     * 反例（本类曾经就是这么写的，被复审指出仍可误判）：
     * ```
     * if (!isActive(gatt)) return      // ① 通过活动性检查
     * val session = sessionSequence    // ② 读号 —— 与 ① 不是原子操作
     * ```
     * 旧回调在 ①② 之间被挂起 → 期间旧会话关闭、新会话开始并自增 → 恢复后在 ② 读到**新号**，
     * 这条旧事件就被贴上"新会话"的身份，仓库无法识别。
     *
     * 现在改成一次 volatile 读取拿到 [GattSessionRegistry.Session] 快照：活动性与号同时到手，
     * 之后无论挂起多久，快照里的号都不会变成新会话的号。
     */
    private val sessions = GattSessionRegistry<BluetoothGatt>()

    override fun currentSessionId(): Long = sessions.currentId

    /**
     * 一次会话专属的共享可变状态（notificationSource/dataSource/controlPoint/subscriptionPlan）。
     * 由 [GattSessionRegistry] 在同一把锁内"开会话时绑定、撤会话时清空"；
     * 所有读写都走它的 read/writeIfCurrent，旧会话的迟到回调因此无法污染新会话的状态。
     */
    private val sessionState = SessionScopedState<BluetoothGatt>()
    /**
     * 会话代次：每次 [openWith] 的 onOpened 自增。用于让延迟投递的 `setReady(false)`
     * 能判别「自本次撤销后是否有新会话打开」——若有，则旧会话的收尾不得再动新会话的 fetcher。
     */
    private var readyGeneration = 0L


    /**
     * Pending Control Point write callback; only one write is in flight at a time. Accessed from the
     * Binder (GATT) thread and the serialized fetcher thread, so it is volatile and all read/clear/
     * execute operations are funnelled through [dispatchControlPointWriteResult] on [fetcherHandler]
     * (issue #3).
     */
    @Volatile
    private var pendingWriteCallback: ControlPointWriteCallback? = null

    /**
     * All fetcher interactions are serialized onto [fetcherHandler]'s thread (main looper) to avoid
     * racing with the Binder thread that delivers GATT callbacks.
     */
    private val fetcherHandler = Handler(Looper.getMainLooper())
    private val attributeFetcher = AncsAttributeFetcher(
        sender = ControlPointSender { command, callback -> writeControlPoint(command, callback) },
        timeoutScheduler = HandlerTimeoutScheduler(fetcherHandler),
        onResolved = { resolved -> emitResolved(resolved) },
        onSessionRebuildNeeded = { fetcherHandler.post { rebuildSession() } },
    )

    override fun setEventListener(listener: (AncsTransportEvent) -> Unit) {
        eventListener = listener
    }

    override fun connect(deviceAddress: String): Result<Unit> = runCatching {
        val device = findBondedDevice(deviceAddress)
        connect(device, autoConnect = false)
    }

    override fun connectWhenAvailable(deviceAddress: String): Result<Boolean> = runCatching {
        val device = findBondedDevice(deviceAddress)
        connect(device, autoConnect = true)
        true
    }

    private fun findBondedDevice(deviceAddress: String): BluetoothDevice {
        val adapter = checkNotNull(bluetoothManager?.adapter) { "Bluetooth adapter unavailable" }
        check(adapter.isEnabled) { "Bluetooth is disabled" }
        val bondedDevices = checkNotNull(adapter.bondedDevices) { "Bonded device list unavailable" }
        val match = bondedDevices.firstOrNull { it.address.equals(deviceAddress, ignoreCase = true) }
        return when (classifyBondTarget(bondedDevices.map { it.address }, deviceAddress)) {
            BondTargetLookup.FOUND -> checkNotNull(match)
            BondTargetLookup.MISSING -> {
                check(adapter.isEnabled) { "Bluetooth was disabled during bond lookup" }
                throw PairedDeviceUnavailableException()
            }
            // 空集只表示「现在无法可靠读取」，落成普通失败，由仓库走既有退避重试，绝不升级为需要重新配对。
            BondTargetLookup.UNREADABLE ->
                throw IllegalStateException("Bonded device list temporarily empty; treat as unreadable")
        }
    }

    fun connect(device: BluetoothDevice, autoConnect: Boolean = false) {
        closeActiveGatt()
        log(if (autoConnect) "Waiting for paired device" else "Connecting to selected paired device")
        // 创建 gatt 与登记会话在**同一把锁**内完成（复审第二轮提出的时序边界）：
        // `connectGatt()` 一返回、登记还没做的那个窗口里若有回调到达，
        // 它会阻塞在注册表锁上等登记完成，而不是被当成「非活动会话」丢掉、让连接卡在中间态。
        val session = sessions.openWith(
            create = {
                val created = device.connectGatt(
                    appContext,
                    autoConnect,
                    callback,
                    BluetoothDevice.TRANSPORT_LE,
                ) ?: error("Could not create GATT connection")
                // 在锁内就把 activeGatt 挂好：被挡住的那批回调醒来后要用到它。
                activeGatt = created
                created
            },
            // 与"登记会话"同一把锁内绑定本会话的共享状态，杜绝早到回调醒来时状态还没建好。
            onOpened = { sessionState.open(it.gatt, it.id); readyGeneration++ },
        )
        // 会话号与 gatt 同时就位，再发 Connecting：这条事件的号就是这次会话的号。
        transition(AncsConnectionState.Connecting, session.id)
    }

    fun disconnect() {
        closeActiveGatt()
        transition(AncsConnectionState.Disconnected("requested by user"), sessions.currentId)
        log("Disconnected by user")
    }

    override fun close() {
        closeActiveGatt()
    }

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            // 一次 volatile 读取同时拿到「是不是当前会话」和「它是几号」：
            // 不再有「先检查、后读号」之间的窗口，旧回调恢复后读到的仍是旧号。
            val session = sessions.snapshotFor(gatt)?.id ?: return
            Log.w(CONNECTION_TRACE_TAG, "callback status=$status state=$newState")
            if (status != BluetoothGatt.GATT_SUCCESS) {
                val reason = gattStatusText(status)
                // Remote disconnect alone is not proof of pairing failure. Only a missing
                // system bond is sufficient evidence for this pairing-specific path.
                if (isPeerTerminatedPairingFailure(status, runCatching { gatt.device.bondState }.getOrNull())) {
                    pairingFailed(gatt, "Link terminated by iPhone (status $status=${gattStatusText(status)}) — LE bonding/encryption failed")
                    return
                }
                // 记录断线原因码（0x08=超时 / 0x3e=建立失败 等），便于日后诊断链路抖动。
                // 不打印任何验证码或通知正文。
                fail(gatt, "BLE link down status=$status ($reason)")
                return
            }

            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    transition(AncsConnectionState.DiscoveringServices, session)
                    log("Connected; discovering services")
                    if (!gatt.discoverServices()) {
                        ConnectionDiagnostics.emit(
                            DiagEvent.SubscriptionStartOrWriteFailed(status = null),
                            session,
                        )
                        fail(gatt, "Could not start service discovery")
                        return
                    }
                    // EXPERIMENTAL: request a tighter LE connection interval / lower slave latency
                    // (CONNECTION_PRIORITY_HIGH). Hypothesis only — NOT proven to stop idle link
                    // timeouts. Android documents HIGH for bulk data transfer and recommends
                    // restoring BALANCED afterwards; continuous idle use benefit/power is TBD.
                    val priOk = runCatching {
                        gatt.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
                    }.getOrDefault(false)
                    log("Requested CONNECTION_PRIORITY_HIGH after connect: priOk=$priOk")
                }

                BluetoothProfile.STATE_DISCONNECTED -> {
                    val liveId = revokeIfCurrent(gatt)
                    gatt.close()
                    if (liveId == null) {
                        // 诊断埋点：旧会话迟到的断线被丢弃。
                        ConnectionDiagnostics.emit(DiagEvent.SessionStaleOrServiceChanged, session)
                        // 这条断线来自已经被拆掉的旧 gatt：不许推进会话号，更不许替新会话改状态。
                        // 若照发一次，仓库会接受它 → 取消新会话的握手看门狗 + 多排一次重连。
                        log("Ignored disconnect from a torn-down session")
                        return
                    }
                    // 收尾已把会话号推进：用撤销后的实时号发事件，仓库才认它是当前会话的断线；
                    // 之后任何旧快照事件（号更小）都会被仓库丢弃。
                    transition(AncsConnectionState.Disconnected("remote device closed", statusCode = status), liveId)
                    log("Remote device disconnected status=$status (${gattStatusText(status)})")
                }
            }
        }

        override fun onServiceChanged(gatt: BluetoothGatt) {
            // 诊断埋点：服务变更回调到达（实装 expB 现场 logcat 从未出现 gatt_service_changed）。
            ConnectionDiagnostics.emit(
                DiagEvent.SessionStaleOrServiceChanged,
                sessions.snapshotFor(gatt)?.id,
            )
            scheduleServiceChangedRecovery(
                isCurrent = { isActive(gatt) },
                post = { action -> fetcherHandler.post { action() }; Unit },
                recover = {
                    Log.w(CONNECTION_TRACE_TAG, "gatt_service_changed")
                    rebuildSession()
                },
            )
        }
        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            val session = sessions.snapshotFor(gatt)?.id ?: return
            Log.w(CONNECTION_TRACE_TAG, "service_discovery status=$status")
            // 入口快照只挡住"到达时已过期"的回调。这里再核一次：若此刻已不是当前会话（旧回调迟到），
            // readIfCurrent 返回 null，直接丢弃。返回的是"那一刻的 payload 引用"——
            // 即使之后会话被撤、新会话新建了另一个 payload，旧回调后续写它也只改到一个已脱离
            // sessionState 的孤立对象，**不会污染新会话**（新会话读写的是 open 新建的那个 payload）。
            // 故意在锁外（拿到 p 之后）再调用 fail：fail→revokeIfCurrent 会拿注册表锁，
            // 避免在持有 sessionState 锁时再反向拿注册表锁造成锁序反转死锁。
            // 诊断埋点：会话已切换、本回调即将被 readIfCurrent 丢弃（旧会话迟到）。
            if (!sessionState.isCurrent(gatt, session)) {
                ConnectionDiagnostics.emit(DiagEvent.SessionStaleOrServiceChanged, session)
            }
            val p = sessionState.readIfCurrent(gatt, session) { it } ?: return

            if (status != BluetoothGatt.GATT_SUCCESS) {
                fail(gatt, "Service discovery status $status")
                return
            }
            ConnectionDiagnostics.emit(DiagEvent.ServiceDiscoveryOk, session)

            val service = gatt.getService(AncsUuids.SERVICE)
            if (service == null) {
                ConnectionDiagnostics.emit(DiagEvent.AncsServiceMissing, session)
                fail(gatt, "ANCS service not found")
                return
            }

            p.notificationSource = service.getCharacteristic(AncsUuids.NOTIFICATION_SOURCE)
            p.dataSource = service.getCharacteristic(AncsUuids.DATA_SOURCE)
            p.controlPoint = service.getCharacteristic(AncsUuids.CONTROL_POINT)
            val ns = p.notificationSource as? BluetoothGattCharacteristic
            val ds = p.dataSource as? BluetoothGattCharacteristic
            val cp = p.controlPoint as? BluetoothGattCharacteristic
            if (ns == null || ds == null || cp == null) {
                ConnectionDiagnostics.emit(DiagEvent.CharacteristicsIncomplete, session)
                fail(gatt, "ANCS characteristics are incomplete")
                return
            }
            // The Control Point must be writable *with response* (PROPERTY_WRITE) before we declare
            // Ready: the request state machine depends on the onCharacteristicWrite() acknowledgement
            // callback, which is only delivered for write-with-response. Accepting
            // WRITE_NO_RESPONSE would leave in-flight requests waiting for a callback that never
            // comes (issue #5).
            val writableWithResponse = cp.properties and BluetoothGattCharacteristic.PROPERTY_WRITE != 0
            if (!writableWithResponse) {
                ConnectionDiagnostics.emit(
                    DiagEvent.ControlPointNotWritable(cpProps = cp.properties),
                    session,
                )
                fail(gatt, "ANCS Control Point is not writable with response")
                return
            }

            p.subscriptionPlan = AncsSubscriptionPlan()
            transition(AncsConnectionState.Subscribing, session)
            log("ANCS discovered; subscribing to characteristics")
            ConnectionDiagnostics.emit(DiagEvent.SubscribeStarted, session)
            subscribeCurrent(gatt, p)
        }

        override fun onDescriptorWrite(
            gatt: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int,
        ) {
            // 订阅完成到 Ready 这段是最危险的迟到窗口。先核一次会话身份：旧回调迟到时 readIfCurrent
            // 返回 null，直接丢弃。同样地，拿到 p 之后在锁外再调用 fail（避免锁序反转死锁）。
            // setReady(true) 是延迟投递，执行那一刻还要 isCurrent 再核一次，否则旧回调会把 fetcher 标成 ready。
            val session = sessions.snapshotFor(gatt)?.id ?: return
            // 诊断埋点：会话已切换、本回调即将被 readIfCurrent 丢弃（旧会话迟到）。
            if (!sessionState.isCurrent(gatt, session)) {
                ConnectionDiagnostics.emit(DiagEvent.SessionStaleOrServiceChanged, session)
            }
            val p = sessionState.readIfCurrent(gatt, session) { it } ?: return

            val plan = p.subscriptionPlan as? AncsSubscriptionPlan
            val subscriptionComplete = plan?.isCurrentLast()
            when (classifyDescriptorWrite(status, subscriptionComplete, gatt.device.bondState)) {
                DescriptorWriteOutcome.GenericFailure -> {
                    ConnectionDiagnostics.emit(
                        DiagEvent.SubscriptionStartOrWriteFailed(status = status),
                        session,
                    )
                    fail(gatt, "CCCD write status $status for ${descriptor.characteristic.uuid}")
                }

                DescriptorWriteOutcome.PairingFailed -> {
                    ConnectionDiagnostics.emit(
                        DiagEvent.SubscriptionStartOrWriteFailed(status = status),
                        session,
                    )
                    pairingFailed(
                        gatt,
                        "ANCS requires an encrypted LE link; bonding/encryption failed (CCCD status $status)",
                    )
                }

                DescriptorWriteOutcome.ContinueSubscribing -> {
                    runCatching { plan?.advanceAfter(descriptor.characteristic.uuid) }
                        .onFailure { fail(gatt, it.message ?: "Unexpected CCCD callback"); return }
                    subscribeCurrent(gatt, p)
                }

                DescriptorWriteOutcome.Ready -> {
                    runCatching { plan?.advanceAfter(descriptor.characteristic.uuid) }
                        .onFailure { fail(gatt, it.message ?: "Unexpected CCCD callback"); return }
                    // Only declare Ready once the subscription is complete AND the device is actually
                    // LE-bonded. Without a verified bond the iPhone will terminate the link and no
                    // ANCS events ever arrive, so do not falsely report 已连接.
                    transition(AncsConnectionState.Ready, session)
                    // setReady(true) 是延迟投递：执行那一刻还要再核一次，避免旧回调把 fetcher 标成 ready。
                    fetcherHandler.post {
                        if (sessionState.isCurrent(gatt, session)) attributeFetcher.setReady(true)
                    }
                    Log.w(CONNECTION_TRACE_TAG, "ancs_subscriptions_ready")
                    ConnectionDiagnostics.emit(DiagEvent.SubscriptionReady, session)
                    log("ANCS subscriptions ready")
                    // Re-affirm tight connection parameters now that the link is bonded+encrypted.
                    // The peripheral (iPhone) may have overridden the initial request during bonding,
                    // so ask again while the encrypted channel is up.
                    val priOk = runCatching {
                        gatt.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
                    }.getOrDefault(false)
                    log("Requested CONNECTION_PRIORITY_HIGH after Ready: priOk=$priOk")
                }
            }
        }

        @Deprecated("Deprecated in Android 13")
        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
        ) {
            handleCharacteristicChanged(gatt, characteristic.uuid, characteristic.value ?: return)
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
        ) {
            handleCharacteristicChanged(gatt, characteristic.uuid, value)
        }

        @Deprecated("Deprecated in Android 13")
        @Suppress("OVERRIDE_DEPRECATION", "DEPRECATION")
        override fun onCharacteristicWrite(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int,
        ) {
            handleControlPointWrite(gatt, characteristic, status)
        }
    }

    private fun handleControlPointWrite(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        status: Int,
    ) {
        if (!isActive(gatt)) return
        if (characteristic.uuid != AncsUuids.CONTROL_POINT) return
        // Hand the entire callback bookkeeping to the serialized fetcher thread (issue #3): the read,
        // clear, and invocation of the pending callback all happen on fetcherHandler, so no Binder
        // thread races a writeControlPoint running on that thread.
        val success = status == BluetoothGatt.GATT_SUCCESS
        fetcherHandler.post { dispatchControlPointWriteResult(success) }
    }

    private fun dispatchControlPointWriteResult(success: Boolean) {
        val callback = pendingWriteCallback
        pendingWriteCallback = null
        callback?.onComplete(success)
    }

    private fun subscribeCurrent(gatt: BluetoothGatt, p: SessionScopedState.Payload) {
        // 取完 p 之后到真正写 CCCD 之间仍可能有极短窗口；再核一次，避免对已被撤销的旧 gatt 写订阅。
        if (!isActive(gatt)) return
        // 诊断埋点：订阅所属会话号（只读，复用既有快照，不新增持久化）。
        val diagGen = sessions.snapshotFor(gatt)?.id
        val plan = p.subscriptionPlan as? AncsSubscriptionPlan
        val uuid = plan?.current()
        val characteristic = when (uuid) {
            AncsUuids.NOTIFICATION_SOURCE -> p.notificationSource as? BluetoothGattCharacteristic
            AncsUuids.DATA_SOURCE -> p.dataSource as? BluetoothGattCharacteristic
            else -> null
        }
        if (characteristic == null) {
            ConnectionDiagnostics.emit(DiagEvent.SubscriptionStartOrWriteFailed(status = null), diagGen)
            fail(gatt, "Missing characteristic for subscription $uuid")
            return
        }
        if (!gatt.setCharacteristicNotification(characteristic, true)) {
            ConnectionDiagnostics.emit(DiagEvent.SubscriptionStartOrWriteFailed(status = null), diagGen)
            fail(gatt, "Could not enable local notification for $uuid")
            return
        }

        val descriptor = characteristic.getDescriptor(AncsUuids.CLIENT_CHARACTERISTIC_CONFIGURATION)
        if (descriptor == null) {
            ConnectionDiagnostics.emit(DiagEvent.SubscriptionStartOrWriteFailed(status = null), diagGen)
            fail(gatt, "CCCD not found for $uuid")
            return
        }
        if (!writeEnableNotificationDescriptor(gatt, descriptor)) {
            ConnectionDiagnostics.emit(DiagEvent.SubscriptionStartOrWriteFailed(status = null), diagGen)
            fail(gatt, "Could not start CCCD write for $uuid")
        }
    }

    private fun writeEnableNotificationDescriptor(
        gatt: BluetoothGatt,
        descriptor: BluetoothGattDescriptor,
    ): Boolean = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        gatt.writeDescriptor(
            descriptor,
            BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE,
        ) == BluetoothStatusCodes.SUCCESS
    } else {
        @Suppress("DEPRECATION")
        descriptor.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
        @Suppress("DEPRECATION")
        gatt.writeDescriptor(descriptor)
    }

    private fun handleCharacteristicChanged(
        gatt: BluetoothGatt,
        characteristicUuid: java.util.UUID,
        value: ByteArray,
    ) {
        if (!isActive(gatt)) return
        when (characteristicUuid) {
            AncsUuids.NOTIFICATION_SOURCE -> handleNotificationSource(gatt, value)
            AncsUuids.DATA_SOURCE -> fetcherHandler.post {
                if (isActive(gatt)) attributeFetcher.onDataSourceFragment(value)
            }
        }
    }

    private fun handleNotificationSource(gatt: BluetoothGatt, value: ByteArray) {
        Log.w(CONNECTION_TRACE_TAG, "notification_source bytes=${value.size}")
        NotificationSourceParser.parse(value)
            .onSuccess { event ->
                eventListener(AncsTransportEvent.NotificationReceived(event))
                log(
                    "Notification event=${event.eventId} flags=${event.eventFlags} " +
                        "category=${event.categoryId} count=${event.categoryCount} " +
                        "uid=${event.notificationUid}",
                )
                // Feed every Added/Modified/Removed event to the attribute fetcher. It decides what
                // to fetch, void, or skip based on the P1 contract.
                // A callback queued by an old GATT must not enter the next session.
                fetcherHandler.post { if (isActive(gatt)) attributeFetcher.onNotification(event) }
            }
            .onFailure { error -> log("Ignored malformed Notification Source packet: ${error.message}") }
    }

    private fun isActive(gatt: BluetoothGatt): Boolean = sessions.snapshotFor(gatt) != null

    private fun fail(gatt: BluetoothGatt, message: String) {
        Log.w(CONNECTION_TRACE_TAG, "gatt_failure")
        // 先原子收尾拿到「撤销后的实时号」，再发终态事件。
        // 反过来（先发事件、后收尾）会自相矛盾：收尾把号推进了，而事件带的是推进前的旧号，
        // 仓库比对后判定它属于"已被拆掉的旧会话"直接丢弃 —— 这条失败永远排不进重试，
        // 于是又得到一次「界面还在已连接、GATT 已关、没有定时器」的假 Ready。
        val liveId = revokeIfCurrent(gatt)
        gatt.close()
        if (liveId == null) {
            // 诊断埋点：已被拆掉的旧 gatt 触发的失败，属会话过期/变更语义。
            ConnectionDiagnostics.emit(
                DiagEvent.SessionStaleOrServiceChanged,
                sessions.snapshotFor(gatt)?.id,
            )
            // 这条失败来自早已被拆掉的旧 gatt：不许代表当前会话失败、不许动共享状态。
            log("Ignored failure from a torn-down session")
            return
        }
        transition(AncsConnectionState.Failed(message), liveId)
        log(message)
    }

    private fun pairingFailed(gatt: BluetoothGatt, message: String) {
        Log.w(CONNECTION_TRACE_TAG, "pairing_failure")
        val liveId = revokeIfCurrent(gatt)
        gatt.close()
        if (liveId == null) {
            log("Ignored pairing failure from a torn-down session")
            return
        }
        transition(AncsConnectionState.PairingFailed, liveId)
        log(message)
    }

    /**
     * 原子收尾一个具体 gatt：**核对归属 → 推进会话号 → 清共享状态**三步在注册表的同一把锁内完成。
     *
     * 为什么必须原子（复审第二轮提出）：旧回调可能在「确认它还是当前会话」之后被挂起，
     * 期间新会话已经开出来并写好自己的特征值；恢复后若无条件 [clearCharacteristics] 并
     * `setReady(false)`，擦掉的正是**新会话**的订阅状态——而新会话的 `onDescriptorWrite`
     * 又会因为本会话的共享状态（payload）已被清空而误判成「订阅已完成」。
     *
     * @return 撤销后的实时号；`null` 表示这个 gatt 早已不是当前会话（此时共享状态一个字节都没动）。
     *         `gatt.close()` 刻意放在锁外，避免在持锁期间做 Binder 调用。
     */
    private fun revokeIfCurrent(gatt: BluetoothGatt): Long? =
        sessions.closeIfCurrent(gatt) {
            activeGatt = null
            val gen = readyGeneration
            clearCharacteristics()
            // 延迟投递 setReady(false) 也须复核代次：若撤销后已开新会话，旧会话的收尾不得
            // 再把新会话的 fetcher 标成未就绪（共享 fetcher 的跨会话污染）。
            fetcherHandler.post { if (readyGeneration == gen) attributeFetcher.setReady(false) }
        }

    private fun closeActiveGatt() {
        // 先作废旧会话（自增号 + 摘掉活动位 + 清共享状态，同一把锁内），再拆链路：
        // 此后任何属于旧会话的迟到回调，拿到的快照号都小于实时号，仓库会直接丢弃。
        // 链路的 disconnect/close 放在锁外，避免持锁期间做 Binder 调用。
        var detached: BluetoothGatt? = null
        sessions.revokeCurrent {
            detached = activeGatt
            activeGatt = null
            val gen = readyGeneration
            clearCharacteristics()
            fetcherHandler.post { if (readyGeneration == gen) attributeFetcher.setReady(false) }
        }
        detached?.let { gatt ->
            Log.w(CONNECTION_TRACE_TAG, "active_gatt_closed")
            gatt.disconnect()
            gatt.close()
        }
    }

    private fun clearCharacteristics() {
        // Drop any pending Control Point write callback so a stale callback from a closed GATT cannot
        // block the next session's write (issue #3).
        pendingWriteCallback = null
        // 清空本次会话专属的共享状态；之后任何旧回调的 writeIfCurrent 都会因校验失败而被拒绝。
        sessionState.close()
    }

    private fun writeControlPoint(command: ByteArray, callback: ControlPointWriteCallback): Unit {
        val gatt = activeGatt ?: return run { callback.onComplete(false) }
        // 控制点特征值也属会话专属状态：只在仍是当前会话时才允许使用，否则视作会话已失效。
        val cp = sessionState.readIfCurrent(gatt, sessions.currentId) { it.controlPoint as? BluetoothGattCharacteristic }
        if (cp == null) {
            callback.onComplete(false)
            return
        }
        if (pendingWriteCallback != null) {
            // A previous write has not completed; refuse to overlap.
            callback.onComplete(false)
            return
        }
        pendingWriteCallback = callback
        val accepted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            gatt.writeCharacteristic(
                cp,
                command,
                BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT,
            ) == BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            cp.setValue(command)
            @Suppress("DEPRECATION")
            gatt.writeCharacteristic(cp)
        }
        if (!accepted) {
            pendingWriteCallback = null
            callback.onComplete(false)
        }
        // Success path: wait for onCharacteristicWrite to deliver the result.
    }

    /**
     * Triggered by the fetcher when the session must be rebuilt (e.g. an in-flight timeout, a
     * persistent Control Point write failure, or an unrecoverable Data Source error). Tearing the
     * GATT down is not enough on its own: the repository only schedules a reconnect on a terminal
     * [AncsConnectionState.Failed]/[AncsConnectionState.Disconnected] transition, so without an
     * explicit Failed the app could hang in a fake Ready state forever (issue #1). Emitting Failed
     * lets the repository's backoff retry re-establish the link and call setReady(true) again with a
     * fresh session id.
     */
    private fun rebuildSession() {
        Log.w(CONNECTION_TRACE_TAG, "attribute_session_rebuild")
        closeActiveGatt()
        transition(AncsConnectionState.Failed("ANCS session rebuild requested"))
    }

    private fun emitResolved(resolved: ResolvedAncsNotification) {
        eventListener(AncsTransportEvent.NotificationAttributesResolved(resolved))
    }

    private fun transition(state: AncsConnectionState, sessionId: Long = sessions.currentId) {
        mutableState.value = state
        eventListener(AncsTransportEvent.StateChanged(state, sessionId))
    }

    private fun log(message: String) {
        val entry = AncsLogEntry(System.currentTimeMillis(), message)
        mutableLogs.value = (mutableLogs.value + entry).takeLast(MAX_LOG_ENTRIES)
        eventListener(AncsTransportEvent.Log(entry))
    }

    companion object {
        /** Dispatch only for the current GATT, rechecking after crossing threads. */
        internal fun scheduleServiceChangedRecovery(
            isCurrent: () -> Boolean,
            post: (() -> Unit) -> Unit,
            recover: () -> Unit,
        ) {
            if (!isCurrent()) {
                // 诊断埋点：服务变更恢复因会话已过期（旧会话）被丢弃。纯函数无会话上下文，gen=-1。
                ConnectionDiagnostics.emit(DiagEvent.SessionStaleOrServiceChanged, null)
                return
            }
            post { if (isCurrent()) recover() }
        }

        private const val CONNECTION_TRACE_TAG = "ShuangqiaoConn"
        const val MAX_LOG_ENTRIES = 200

        /**
         * 将底层 HCI/GATT 断线/连接原因码翻译成可读文本，便于日志与诊断。
         * 覆盖本次抖动最常见的原因：0x08 监督超时、0x3e 建立失败、0x13 对端掐断、0x16 本地断开。
         * 不承载任何验证码或通知正文。
         */
        internal fun gattStatusText(status: Int): String = when (status) {
            BluetoothGatt.GATT_SUCCESS -> "GATT_SUCCESS"
            GATT_CONN_TERMINATE_PEER_USER -> "PEER_USER_TERMINATE(0x13)"
            0x08 -> "CONNECTION_TIMEOUT(0x08)"
            0x3e -> "CONNECTION_FAILED_ESTABLISHMENT(0x3e)"
            0x16 -> "LOCAL_HOST_TERMINATED(0x16)"
            BluetoothGatt.GATT_INSUFFICIENT_AUTHENTICATION -> "INSUFFICIENT_AUTHENTICATION(0x05)"
            BluetoothGatt.GATT_INSUFFICIENT_ENCRYPTION -> "INSUFFICIENT_ENCRYPTION(0x0F)"
            133 -> "GATT_ERROR(133)"
            else -> "0x%02X".format(status)
        }

        /**
         * Pure decision for an ANCS CCCD write result. Surfaces [DescriptorWriteOutcome.PairingFailed]
         * when iOS rejects the write due to a missing encrypted LE link (status 5 / 15), or when the
         * subscription completes but the device is not actually bonded. Tested directly in
         * [AncsGattClientTest].
         */
        internal fun classifyDescriptorWrite(
            status: Int,
            subscriptionComplete: Boolean?,
            bondState: Int,
        ): DescriptorWriteOutcome = when {
            status != BluetoothGatt.GATT_SUCCESS -> when (status) {
                BluetoothGatt.GATT_INSUFFICIENT_ENCRYPTION,
                BluetoothGatt.GATT_INSUFFICIENT_AUTHENTICATION,
                -> DescriptorWriteOutcome.PairingFailed
                else -> DescriptorWriteOutcome.GenericFailure
            }

            subscriptionComplete == null -> DescriptorWriteOutcome.GenericFailure
            !subscriptionComplete -> DescriptorWriteOutcome.ContinueSubscribing
            bondState == BluetoothDevice.BOND_BONDED -> DescriptorWriteOutcome.Ready
            else -> DescriptorWriteOutcome.PairingFailed
        }

        /** A remote disconnect is pairing-specific only when the system bond is absent. */
        internal fun isPeerTerminatedPairingFailure(gattStatus: Int, bondState: Int?): Boolean =
            gattStatus == GATT_CONN_TERMINATE_PEER_USER && bondState == BluetoothDevice.BOND_NONE
    }
}
