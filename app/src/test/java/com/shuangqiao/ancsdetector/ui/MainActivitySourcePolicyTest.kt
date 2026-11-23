package com.shuangqiao.ancsdetector.ui

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MainActivitySourcePolicyTest {
    @Test
    fun `connection service starts before notification permission is requested`() {
        val source = sourceFile("java/com/shuangqiao/ancsdetector/MainActivity.kt").readText()
        val methodStart = source.indexOf("private fun startPreparedConnection")
        val methodEnd = source.indexOf("private fun", startIndex = methodStart + 1)
        val method = source.substring(methodStart, methodEnd)

        assertTrue(methodStart >= 0)
        assertTrue(method.indexOf("startConnectionService(") >= 0)
        assertTrue(method.indexOf("requestNotificationPermissionIfNeeded()") >= 0)
        assertTrue(
            method.indexOf("startConnectionService(") <
                method.indexOf("requestNotificationPermissionIfNeeded()"),
        )
    }

    @Test
    fun `only explicit user actions mark the connection start as user initiated`() {
        // fix9 P1-1：EXTRA_USER_INITIATED 原先无条件为 true，使冷启动/onResume 自动恢复
        // 也被伪装成用户主动操作，直接绕过「配对状态未确认前不许自动连接」的守卫。
        val activity = sourceFile("java/com/shuangqiao/ancsdetector/MainActivity.kt").readText()

        val start = activity.indexOf("private fun startConnectionService")
        val end = activity.indexOf("private fun openBluetoothSettingsForRepair")
        assertTrue(start >= 0)
        assertTrue(end > start)
        val body = activity.substring(start, end)

        // 默认必须是自动路径。
        assertTrue(body.contains("userInitiated: Boolean = false"))
        // 标记只在显式为 true 时才带。
        assertTrue(body.contains("if (userInitiated)"))
        assertTrue(body.contains("putExtra(AncsConnectionService.EXTRA_USER_INITIATED, true)"))

        // 自动恢复链路（StartupAction.RestoreAndConnect）不得带标记。
        val restoreStart = activity.indexOf("is StartupAction.RestoreAndConnect")
        val restoreEnd = activity.indexOf("\n    }", restoreStart)
        assertTrue(restoreStart >= 0)
        assertTrue(restoreEnd > restoreStart)
        assertFalse(activity.substring(restoreStart, restoreEnd).contains("userInitiated = true"))

        // 用户点「重试」或点选设备时才是主动操作。
        assertTrue(activity.contains("startPreparedConnection(userInitiated = true)"))
    }

    @Test
    fun `normal UI has no legacy connect button`() {
        val source = sourceFile("java/com/shuangqiao/ancsdetector/MainActivity.kt").readText()
        val layout = sourceFile("res/layout/activity_main.xml").readText()

        assertFalse(source.contains("R.id.connectButton"))
        assertFalse(source.contains("lateinit var connectButton"))
        assertFalse(layout.contains("@+id/connectButton"))
        assertTrue(source.contains("Settings.ACTION_BLUETOOTH_SETTINGS"))
    }

    @Test
    fun `system bond removal entry stays behind the feature gate`() {
        val activity = sourceFile("java/com/shuangqiao/ancsdetector/MainActivity.kt").readText()
        val viewModel = sourceFile("java/com/shuangqiao/ancsdetector/MainViewModel.kt").readText()
        val port = sourceFile("java/com/shuangqiao/ancsdetector/device/ProductionUnpairPort.kt").readText()

        // 界面层不得直接解绑系统配对：既不在 Activity 也不在 ViewModel 里调 BondRemover；
        // 真正触碰系统的 BondRemover.removeBond 只许出现在生产端口（统一编排器的唯一出口）。
        assertFalse(activity.contains("BondRemover"))
        assertFalse(viewModel.contains("BondRemover"))

        // V1 候选版：长按入口整体不安装，且必须被 UnpairFeatureGate 包住。
        // 以前这里断言"必须有 setOnLongClickListener"，那记录的是旧行为；
        // 现在真实解绑未签收，入口的存在本身就是缺陷，断言随之反转为"必须被闸门挡住"。
        assertTrue(activity.contains("if (UnpairFeatureGate.entryVisible())"))
        val gateIndex = activity.indexOf("if (UnpairFeatureGate.entryVisible())")
        val longPressIndex = activity.indexOf("row.setOnLongClickListener {")
        assertTrue(longPressIndex > gateIndex)
        // 长按监听只能出现一次，且必须紧跟在门禁判断之后（中间不许再插入别的入口）。
        assertEquals(activity.indexOf("row.setOnLongClickListener {"), activity.lastIndexOf("row.setOnLongClickListener {"))
        assertTrue(longPressIndex - gateIndex < 200)

        val confirmStart = activity.indexOf("private fun confirmRemoveBond")
        val confirmEnd = activity.indexOf("private fun performRemoveBond")
        assertTrue(confirmStart >= 0)
        assertTrue(confirmEnd > confirmStart)
        val confirmBody = activity.substring(confirmStart, confirmEnd)
        assertTrue(confirmBody.contains("R.string.unpair_device_message"))
        assertTrue(confirmBody.contains("R.string.unpair_device_confirm"))
        assertTrue(confirmBody.contains("performRemoveBond(device)"))

        // 解绑统一走事务编排器（coordinator.begin → pollWindow → UnpairPendingEffects.execute）；
        // 真正解绑以系统状态变成 BOND_NONE 作为「已解绑」的强证据，且仅在生产端口里发生。
        val unpairStart = viewModel.indexOf("suspend fun unpairDevice")
        assertTrue(unpairStart >= 0)
        // 复审 201645：编排（begin/poll/副作用）抽到共享 UnpairDriver，生产与测试共用。
        val unpairBody = viewModel.substring(unpairStart)
        assertTrue(unpairBody.contains("UnpairDriver("))
        assertTrue(unpairBody.contains("driver.run("))
        val driver = sourceFile("java/com/shuangqiao/ancsdetector/device/UnpairDriver.kt").readText()
        assertTrue(driver.contains("coordinator.begin("))
        assertTrue(driver.contains("drainPendings("))
        assertTrue(port.contains("BondRemover.removeBond(target)"))
        assertTrue(port.contains("BluetoothDevice.BOND_NONE"))
    }

    @Test
    fun `unpair attempt never pauses the connection before the result is confirmed`() {
        val viewModel = sourceFile("java/com/shuangqiao/ancsdetector/MainViewModel.kt").readText()
        val start = viewModel.indexOf("suspend fun unpairDevice")
        assertTrue(start >= 0)
        val bodyEnd = viewModel.indexOf("\n    /** 点验验证码键", startIndex = start)
        val body = viewModel.substring(start, bodyEnd)

        // 旧缺陷：解绑前先 disconnectByUser 写持久暂停，失败后用户漏收验证码。
        // 新路径在结论落定前不写暂停、不动连接状态。
        assertFalse(body.contains("disconnectByUser()"))
        // 新路径：先可靠落盘恢复依据（写不进磁盘就抛异常、根本不碰系统配对），
        // 再经统一编排器开窗、读数关窗、并在执行副作用前重新核对当前目标/意愿。
        assertTrue(body.contains("repository.currentWishVersion()"))
        // 复审 201645：编排抽到共享 UnpairDriver（生产与 JVM 测试共用），
        // 开窗/关窗/副作用兑现都在 driver 内闭环，MainViewModel 只构造 driver 并 run。
        assertTrue(body.contains("UnpairDriver("))
        assertTrue(body.contains("driver.run("))
        assertTrue(body.contains("buildTargetContext("))
        val driver = sourceFile("java/com/shuangqiao/ancsdetector/device/UnpairDriver.kt").readText()
        assertTrue("driver must call recheck/begin/poll and drain pending",
            driver.contains("recheckStale(") && driver.contains("coordinator.begin(") &&
                driver.contains("coordinator.pollWindow(") && driver.contains("drainPendings("))
        // fix9 P1-4（新表述）：恢复依据没落盘就不许动系统配对，直接抛异常中止。
        assertTrue(body.contains("RecoveryRecordUnavailableException"))
        // 结论落定才触发后续清理，不是拿旧结论直接动手；确认在共享 driver 内完成。
        assertTrue("cleanup confirmation lives in the shared driver",
            driver.contains("drainPendings("))
    }

    @Test
    fun `unpair coroutine lives in viewModelScope so activity recreation cannot cancel it`() {
        val viewModel = sourceFile("java/com/shuangqiao/ancsdetector/MainViewModel.kt").readText()
        val activity = sourceFile("java/com/shuangqiao/ancsdetector/MainActivity.kt").readText()

        assertTrue(viewModel.contains("fun requestUnpair(address: String)"))
        assertTrue(viewModel.contains("viewModelScope.launch"))
        assertTrue(viewModel.contains("unpairEvents.send("))
        assertTrue(activity.contains("viewModel.unpairResults.collect(::renderUnpairResult)"))
        assertTrue(activity.contains("viewModel.requestUnpair(device.address)"))
    }

    @Test
    fun `bond removal does not stop the foreground service for another device`() {
        val activity = sourceFile("java/com/shuangqiao/ancsdetector/MainActivity.kt").readText()

        // 复审 P1：迟到达的结果必须用当前连接意愿代次复核，不能拿排队时的旧结论直接动手。
        // 新实现用事件自带的 requestEpoch 与当前连接意愿代次比对；旧的 UnpairDeliveryPolicy /
        // UnpairAppliedAction 等价物已从界面层移除，杜绝「两套判定逻辑同时解绑」。
        assertFalse(activity.contains("UnpairDeliveryPolicy"))
        assertFalse(activity.contains("UnpairAppliedAction"))
        assertTrue(activity.contains("event.requestEpoch == viewModel.connectionEpoch()"))
        assertTrue(activity.contains("viewModel.connectionEpoch()"))
        assertTrue(activity.contains("R.string.unpair_device_busy"))
    }

    @Test
    fun `concurrent unpair requests are rejected instead of sharing one window`() {
        val viewModel = sourceFile("java/com/shuangqiao/ancsdetector/MainViewModel.kt").readText()

        assertTrue(viewModel.contains("UnpairOperationGate()"))
        assertTrue(viewModel.contains("unpairGate.tryEnter()"))
        assertTrue(viewModel.contains("unpairGate.leave()"))
        assertTrue(viewModel.contains("busy = true"))
        // 结果自带动作，不再依赖共享的 lastUnpairAction。
        assertFalse(viewModel.contains("lastUnpairAction"))
    }

    @Test
    fun `paired device candidates are not filtered by device name`() {
        val activity = sourceFile("java/com/shuangqiao/ancsdetector/MainActivity.kt").readText()
        val item = sourceFile("java/com/shuangqiao/ancsdetector/BondedDeviceItem.kt").readText()

        // 名称只能用于图标提示，不能决定设备能否出现在候选列表里。
        assertFalse(activity.contains("filter(BondedDeviceItem::isIphoneNamed)"))
        assertTrue(activity.contains("val devices = viewModel.bondedDevices()"))
        assertTrue(activity.contains("showDevicePickerScreen(devices)"))
        assertTrue(activity.contains("if (device.isIphoneNamed)"))
        assertTrue(item.contains("isIphoneNamed"))
    }

    @Test
    fun `foreground service does not restart an already active repository connection`() {
        val source = sourceFile(
            "java/com/shuangqiao/ancsdetector/service/AncsConnectionService.kt",
        ).readText()

        assertTrue(source.contains("repository.intent.value !is ConnectionIntent.Active"))
    }

    @Test
    fun `unpair cleanup is driven by the settled outcome, not by an activity consuming it`() {
        val activity = sourceFile("java/com/shuangqiao/ancsdetector/MainActivity.kt").readText()
        val viewModel = sourceFile("java/com/shuangqiao/ancsdetector/MainViewModel.kt").readText()

        // 复审 P1-3：界面在后台时没人消费结果事件，停服务不能挂在 Activity 上。
        val renderStart = activity.indexOf("private fun renderUnpairResult")
        assertTrue(renderStart >= 0)
        val renderEnd = activity.indexOf("\n    private fun", renderStart + 1)
        val renderBody = activity.substring(renderStart, if (renderEnd > renderStart) renderEnd else activity.length)
        // 界面只渲染结果，绝不自己停服务（停服务是业务层在结论落定时做的事）。
        assertFalse(renderBody.contains("stopService("))

        // 业务清理（停前台服务）由统一编排器在「结论 settled」后、经生产端口的对账后驱动，
        // 不挂在 Activity 消费事件上。生产端口的 forgetDevice 先重新核对目标/意愿，通过才停服务。
        val port = sourceFile("java/com/shuangqiao/ancsdetector/device/ProductionUnpairPort.kt").readText()
        assertTrue(port.contains("stopConnectionService()"))
        assertTrue(port.contains("SKIPPED_TARGET_CHANGED"))

        // 复审 201645：清待办确认（confirmEffect）在共享 UnpairDriver 内，只有 DONE 才确认。
        val driver = sourceFile("java/com/shuangqiao/ancsdetector/device/UnpairDriver.kt").readText()
        assertTrue("cleanup confirmation must be driven by the shared driver's drain",
            driver.contains("drainPendings("))
    }

    @Test
    fun `an unsettled removal keeps a targeted debt and resolves it on later evidence`() {
        val repository = sourceFile("java/com/shuangqiao/ancsdetector/bluetooth/ConnectionRepository.kt").readText()
        val service = sourceFile("java/com/shuangqiao/ancsdetector/service/AncsConnectionService.kt").readText()
        val policy = sourceFile("java/com/shuangqiao/ancsdetector/device/UnpairRecoveryPolicy.kt").readText()

        // 复审 P1-1/P1-2：欠账必须带目标地址与意愿代次，不能再用无身份布尔量。
        assertFalse(repository.contains("bondRemovalRetryDeferred"))
        assertTrue(repository.contains("PendingBondRemoval("))
        assertTrue(repository.contains("DeferredReconnect("))
        assertTrue(repository.contains("fun resolvePendingBondRemoval("))
        assertTrue(policy.contains("data class PendingBondRemoval("))
        assertTrue(policy.contains("wishVersion"))

        // 待核对状态要有可靠后续证据入口：系统配对状态变化 + 服务启动补核对。
        assertTrue(service.contains("BluetoothDevice.ACTION_BOND_STATE_CHANGED"))
        assertTrue(service.contains("reconcilePendingBondRemoval()"))
        assertTrue(service.contains("applyBondStateEvidence("))
        assertTrue(service.contains("resolvePendingBondRemoval("))
    }

    @Test
    fun `an unreadable bond list can never be signed off as a confirmed removal`() {
        val viewModel = sourceFile("java/com/shuangqiao/ancsdetector/MainViewModel.kt").readText()
        val policy = sourceFile("java/com/shuangqiao/ancsdetector/device/UnpairRecoveryPolicy.kt").readText()

        // 复审 P1-4（新表述）：读不到配对状态（无适配器 / 读取异常）必须折叠成「不可读/不确定」，
        // 绝不能当作「已解绑」（BOND_NONE）。这层判定现在在生产端口的 readBond 里，而非旧 ViewModel。
        val port = sourceFile("java/com/shuangqiao/ancsdetector/device/ProductionUnpairPort.kt").readText()
        val readStart = port.indexOf("override fun readBond")
        assertTrue(readStart >= 0)
        val readEnd = port.indexOf("\n    override fun forgetDevice", readStart)
        val readBody = port.substring(readStart, if (readEnd > readStart) readEnd else port.length)
        // 无适配器 → 明确不可读（不是 NONE_CONFIRMED，即不能谎称已解绑）。
        assertTrue(readBody.contains("BondReadResult.Unreadable(request, \"bluetooth adapter unavailable\")"))
        // 读到的 BOND_NONE 才映射成「已确认无配对」；且必须走 Reading 路径，绝不从 Unreadable 谎称已解绑。
        assertTrue(readBody.contains("BluetoothDevice.BOND_NONE -> BondEvidence.NONE_CONFIRMED"))
        // 「不可读」判定必须早于「BOND_NONE → 已解绑」，否则会用「读不到」签收成功。
        val unreadableIndex = readBody.indexOf("adapter == null")
        val noneIndex = readBody.indexOf("BluetoothDevice.BOND_NONE -> BondEvidence.NONE_CONFIRMED")
        assertTrue(unreadableIndex >= 0)
        assertTrue(noneIndex > unreadableIndex)
        // 异常也折叠为 UNREADABLE，而非 NONE_CONFIRMED。
        assertTrue(readBody.contains("BondEvidence.UNREADABLE"))

        // 旧路径的 BondPresenceReader 仍保留在 UnpairRecoveryPolicy（尚未删除），其 UNKNOWN 早于 GONE 的约束不变。
        assertTrue(policy.contains("object BondPresenceReader"))
        assertTrue(policy.contains("bondedAddresses.isEmpty() -> BondPresence.UNKNOWN"))
        assertTrue(policy.contains("bondedAddresses == null -> BondPresence.UNKNOWN"))
        val policyObject = policy.indexOf("object UnpairRecoveryPolicy")
        assertTrue(policyObject >= 0)
        val resolveBody = policy.substring(policyObject)
        val unknownIndex = resolveBody.indexOf("presence == BondPresence.UNKNOWN -> UnpairOutcome.CONFIRMING")
        val goneIndex = resolveBody.indexOf("presence == BondPresence.GONE ->")
        assertTrue(unknownIndex >= 0)
        assertTrue(goneIndex > unknownIndex)
    }

    @Test
    fun `real unpair is authorized and gated across entry orchestration and execution layers`() {
        val activity = sourceFile("java/com/shuangqiao/ancsdetector/MainActivity.kt").readText()
        val viewModel = sourceFile("java/com/shuangqiao/ancsdetector/MainViewModel.kt").readText()
        val port = sourceFile("java/com/shuangqiao/ancsdetector/device/ProductionUnpairPort.kt").readText()
        val gate = sourceFile("java/com/shuangqiao/ancsdetector/device/UnpairFeatureGate.kt").readText()

        // 闸门已按用户 2026-11-15 明确授权打开（绊线；UnpairFeatureGateTest 另有一层同义断言）。
        // 但闸门“存在且位于各层最前”的结构与开关值无关，仍须沿调用链保留，故下面继续钉住。
        assertTrue(gate.contains("const val REAL_UNPAIR_ENABLED: Boolean = true"))

        // ① 界面层：确认对话框到发请求之间必须有闸门，且闸门在 requestUnpair 之前。
        val performStart = activity.indexOf("private fun performRemoveBond")
        assertTrue(performStart >= 0)
        val performEnd = activity.indexOf("private fun renderUnpairResult", performStart)
        val performBody = activity.substring(performStart, if (performEnd > performStart) performEnd else activity.length)
        val entryGateIndex = performBody.indexOf("UnpairFeatureGate.executionAllowed()")
        val requestIndex = performBody.indexOf("viewModel.requestUnpair(")
        assertTrue(entryGateIndex >= 0)
        assertTrue(requestIndex > entryGateIndex)

        // ② 业务层：requestUnpair 开头就拒收，早于 tryEnter 与协程启动。
        val requestStart = viewModel.indexOf("fun requestUnpair(address: String)")
        val requestGateIndex = viewModel.indexOf("UnpairFeatureGate.executionAllowed()", requestStart)
        val gateEnterIndex = viewModel.indexOf("unpairGate.tryEnter()", requestStart)
        assertTrue(requestGateIndex > requestStart)
        assertTrue(gateEnterIndex > requestGateIndex)

        // ③ 编排入口：unpairDevice 在调用共享 driver 之前就返回 REFUSED，绝不写恢复依据。
        val unpairStart = viewModel.indexOf("suspend fun unpairDevice")
        val orchestrationGateIndex = viewModel.indexOf("UnpairFeatureGate.executionAllowed()", unpairStart)
        val driverRunIndex = viewModel.indexOf("driver.run(", unpairStart)
        assertTrue(orchestrationGateIndex > unpairStart)
        assertTrue(driverRunIndex > orchestrationGateIndex)
        assertTrue(
            viewModel.substring(orchestrationGateIndex, driverRunIndex).contains("UnpairRunOutcome.REFUSED"),
        )
        // ④ 执行层：唯一调用真实 removeBond 的生产端口，三个副作用入口都要先过闸门，
        // 且闸门必须在 BondRemover.removeBond 之前出现。
        val removalStart = port.indexOf("override fun requestRemoval")
        // 从 requestRemoval 之后找：文件顶部 KDoc 里也有同样的调用示例，不能算数。
        val removeBondIndex = port.indexOf("BondRemover.removeBond(target)", removalStart)
        assertTrue(removalStart >= 0)
        assertTrue(removeBondIndex > removalStart)
        assertTrue(
            port.substring(removalStart, removeBondIndex).contains("UnpairFeatureGate.executionAllowed()"),
        )
        assertEquals(3, Regex("UnpairFeatureGate\\.executionAllowed\\(\\)").findAll(port).count())
    }

    @Test
    fun `transport session id is stamped on every production state event`() {
        val client = sourceFile("java/com/shuangqiao/ancsdetector/bluetooth/AncsGattClient.kt").readText()
        val repository = sourceFile("java/com/shuangqiao/ancsdetector/bluetooth/ConnectionRepository.kt").readText()

        // 生产传输层必须覆盖 currentSessionId，身份与 gatt 实例绑定（不是全局计数器现读）；
        // 每个 GATT 回调只做一次快照读取，随事件发出。
        assertTrue(client.contains("override fun currentSessionId(): Long = sessions.currentId"))
        // 登记与 connectGatt 在同一把锁内（openWith），不是"先创建、再 open"。
        assertTrue(client.contains("sessions.openWith("))
        assertEquals(0, Regex("sessions\\.open\\(gatt\\)").findAll(client).count())
        assertEquals(3, Regex("val session = sessions\\.snapshotFor\\(gatt\\)\\?\\.id \\?: return").findAll(client).count())
        assertTrue(client.contains("StateChanged(state, sessionId)"))

        // 仓库必须比对事件会话号与实时会话号，不一致丢弃，且丢弃发生在处理任何状态之前。
        val handlerStart = repository.indexOf("private fun onTransportStateChanged")
        val liveIndex = repository.indexOf("transport.currentSessionId()", handlerStart)
        val intentIndex = repository.indexOf("if (!hasConnectionIntent()", handlerStart)
        assertTrue(liveIndex > handlerStart)
        assertTrue(intentIndex > liveIndex)
        assertTrue(repository.substring(liveIndex, intentIndex).contains("return"))
    }

    @Test
    fun `remembered device survives transient missing bonded devices`() {
        val source = sourceFile("java/com/shuangqiao/ancsdetector/MainViewModel.kt").readText()
        // H2 invariant: the only place that wipes the remembered device must be the explicit
        // repair action. A transient empty bonded-devices snapshot (Bluetooth service blip, or the
        // read race right after permission is granted) must keep the stored device so it can be
        // transparently restored, never silently dropped.
        assertEquals(1, source.split("lastDeviceStore.clear()").size - 1)
        val repairFn = source.indexOf("fun clearRememberedDeviceForRepair")
        assertTrue(repairFn >= 0)
        assertTrue(source.indexOf("lastDeviceStore.clear()") > repairFn)

        val branchStart = source.indexOf("is StartupAction.ShowNeedsRepair -> {")
        val branchEnd = source.indexOf("StartupAction.RequestBluetoothPermission,")
        assertTrue(branchStart >= 0 && branchEnd > branchStart)
        val branch = source.substring(branchStart, branchEnd)
        assertFalse("ShowNeedsRepair branch must not clear the remembered device", branch.contains("lastDeviceStore.clear()"))
    }

    private fun sourceFile(relativePath: String): File {
        val moduleRelative = File("src/main/$relativePath")
        return if (moduleRelative.exists()) moduleRelative else File("app/src/main/$relativePath")
    }
}
