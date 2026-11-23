package com.shuangqiao.ancsdetector.device

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import com.shuangqiao.ancsdetector.bluetooth.BondRemover
import com.shuangqiao.ancsdetector.bluetooth.ConnectionRepository

/**
 * 统一解绑事务的**生产**端口实现（Message C 接线批次·任务 1）。
 *
 * 这是唯一会触碰真实系统的解绑路径：经 [BondRemover.removeBond] 反射调用隐藏的
 * `BluetoothDevice#removeBond`，并按统一契约把结果翻译成四态
 * [RemovalRequestOutcome] / 三种 [BondReadResult] / 五种 [ForgetOutcome] / 四种 [RestoreOutcome]。
 *
 * **与旧路径的切换点**：旧路径是 `MainViewModel.unpairDevice` 里内联的
 * `object : BondRemovalPort { requestRemoval() = BondRemover.removeBond(target) }`。
 * 本批次把 `MainViewModel.unpairDevice` 整个改成走 `UnpairTransactionCoordinator` + 本端口，
 * 旧路径随之成为死代码（不再有任何调用点调用真实 `removeBond`），杜绝「两套逻辑同时解绑」。
 *
 * **诚实边界（与本轮复审一致，不得夸大）**：
 * - 真实 `removeBond` / 真实配对状态读取 / 真实停前台服务，**仅在真机运行本 App 时才会发生**。
 *   本批次的 JVM 单测与模拟器 instrumentation 一律注入假端口（[FakeUnpairEffectPort] /
 *   `EmulatorFakePort`），**绝不**在本批次内对真机调用真实 `removeBond`、绝不删除任何配对。
 * - 真实磁盘写失败（[UnpairStateStore] 底层 `SharedPreferences` 写入失败）在真实 Framework 上
 *   **无法安全、可重复地注入**，本端口不对此做断言；相关降级由编排层按 [UnpairPersistPolicy] 处理。
 * - `forgetDevice` / `restoreConnection` 执行前的「重新核对目标与意愿」是契约硬要求
 *   （见 [UnpairEffectPort] 顶部约束）；核对不一致一律返回 `SKIPPED_*`，**绝不**当完成。
 *
 * @param bluetoothManager 用于取蓝牙适配器、已配对列表与单设备 `bondState`。
 * @param repository 连接仓库：取当前目标地址、当前意愿代次、暂停态，并执行 `forgetRemovedDevice()` /
 *   重连（[restoreConnection] 内部）。
 * @param lastDeviceStore 应用记住的设备（[UnpairTargetContext.rememberedAddress] 的来源）。
 * @param stopConnectionService 停前台连接服务的回调（清理已解绑设备时调用，对应旧路径的
 *   `MainViewModel.stopConnectionService`）。由 Application 注入
 *   `context.stopService(Intent(context, AncsConnectionService::class.java))`。
 */
@SuppressLint("MissingPermission")
class ProductionUnpairPort(
    private val bluetoothManager: BluetoothManager?,
    private val repository: ConnectionRepository,
    private val lastDeviceStore: LastDeviceStore,
    private val stopConnectionService: () -> Unit,
) : UnpairEffectPort {

    /**
     * 请求系统解绑。
     *
     * 映射（与 [UnpairEffectPort] / [RemovalSubmissionException] 语义一致）：
     * - 取不到适配器或设备在已配对列表里找不到 → [RemovalRequestOutcome.NOT_CALLED]
     *   （系统确实一次都没被调用）；
     * - `BondRemover.removeBond` 返回 true（调用被接受，不代表已解绑）→ [RemovalRequestOutcome.ACCEPTED]；
     * - 返回 false / 抛异常 → [RemovalRequestOutcome.UNKNOWN]
     *   （调用可能已发出、结果未知，**绝不**谎称「未执行」）。
     */
    override fun requestRemoval(address: String, operationId: Long): RemovalRequestOutcome {
        // 第三道闸门（执行层·唯一触碰系统的地方）：闸门关闭时系统一次都没被调用，
        // 因此只能报 NOT_CALLED —— 不许报 UNKNOWN，否则会把"根本没试"说成"可能已提交"。
        if (!UnpairFeatureGate.executionAllowed()) {
            return RemovalRequestOutcome.NOT_CALLED
        }
        return UnpairSystemBoundary.request(
            findTarget = {
                bluetoothManager?.adapter?.bondedDevices
                    ?.firstOrNull { it.address.equals(address, ignoreCase = true) }
            },
            submit = { target -> BondRemover.removeBond(target) },
        )
    }

    /**
     * 读该地址当前配对状态，身份由传入的 [BondReadRequest] 原样带回。
     *
     * 用 `adapter.getRemoteDevice(address).bondState` 直读单设备状态，给出**强证据**
     * （[BondEvidence.NONE_CONFIRMED] / [BondEvidence.BONDED_CONFIRMED] / [BondEvidence.IN_FLIGHT]）。
     * 取不到适配器 → [BondReadResult.Unreadable]（此时「未配对」不作数）。
     * `serviceAvailable` 取真实蓝牙开关状态：关掉时读到的 `BOND_NONE` 被模型降级为
     * [BondEvidence.UNREADABLE]（AOSP 服务不可用路径会返回 BOND_NONE，不是事实）。
     */
    override fun readBond(request: BondReadRequest): BondReadResult {
        val adapter = try {
            bluetoothManager?.adapter
        } catch (_: Exception) {
            null
        }
        if (adapter == null) return BondReadResult.Unreadable(request, "bluetooth adapter unavailable")
        return UnpairSystemBoundary.read(
            request = request,
            serviceAvailable = { adapter.isEnabled },
            evidence = {
                val device: BluetoothDevice? = adapter.getRemoteDevice(request.address)
                when (device?.bondState) {
                    BluetoothDevice.BOND_NONE -> BondEvidence.NONE_CONFIRMED
                    BluetoothDevice.BOND_BONDED -> BondEvidence.BONDED_CONFIRMED
                    BluetoothDevice.BOND_BONDING -> BondEvidence.IN_FLIGHT
                    else -> BondEvidence.UNREADABLE
                }
            },
        )
    }

    /**
     * 清设备记忆（系统配对记录 + 应用内设备条目）。
     *
     * 执行前**先重新核对**：目标地址必须是应用仍记住的那台、且当前意愿代次未前进，
     * 否则返回 `SKIPPED_*`（绝不当完成）。核对通过后：
     * `repository.forgetRemovedDevice()`（停连接尝试、清空内存连接意图，
     * **不**写暂停标记、**不**停前台服务）+ `lastDeviceStore.clear()`（清应用记住的设备）
     * + `stopConnectionService()`（停前台服务，对应旧路径的业务清理）。
     */
    override fun forgetDevice(address: String, operationId: Long, wishVersion: Long): ForgetOutcome {
        // 闸门关闭：清记忆/停服务这类副作用一律不做。报 FAILED 而不报 SKIPPED_*，
        // 因为跳过原因是"能力被关掉"，不是目标或意愿变了——不许用 SKIPPED 冒充"已处理"。
        if (!UnpairFeatureGate.executionAllowed()) {
            return ForgetOutcome.FAILED
        }
        // Selection writes + connection intent update use this same monitor.
        return synchronized(repository) {
            val remembered = lastDeviceStore.read()?.address
            if (remembered != null && !remembered.equals(address, ignoreCase = true)) {
                return@synchronized ForgetOutcome.SKIPPED_TARGET_CHANGED
            }
            val active = repository.activeConnectionAddress()
            if (active != null && !active.equals(address, ignoreCase = true)) {
                return@synchronized ForgetOutcome.SKIPPED_TARGET_CHANGED
            }
            if (repository.currentWishVersion() > wishVersion) {
                return@synchronized ForgetOutcome.SKIPPED_WISH_CHANGED
            }
            try {
                // 停止连接尝试后才清记忆；清记忆必须可靠落盘，否则进程被杀后旧设备会复活。
                repository.forgetRemovedDevice()
                if (!lastDeviceStore.clearBlocking()) {
                    // 写盘失败：即便内存值已被 commit 语义删掉（fail-but-mutate），也不能报
                    // FORGOTTEN——磁盘没删，责任必须保留给下次 drain 重试。
                    // 连接意图已改为 Idle，但事务待办未清，下一轮会重新尝试清记忆。
                    return@synchronized ForgetOutcome.FAILED
                }
                stopConnectionService()
                ForgetOutcome.FORGOTTEN
            } catch (ignored: Exception) {
                ForgetOutcome.FAILED
            }
        }
    }

    /**
     * 补一次被解绑窗口抑制的重连（仅当该设备**仍是当前目标、意愿代次未前进**时）。
     *
     * 执行前重核对：代次前进或当前目标已不是它 → 返回 `SKIPPED_NEWER_WISH`。
     * 核对通过后用 `repository.prepareConnection(address)` 重挂连接意图并触发连接；
     * 若连接层显示该地址**已经是有效会话**（幂等）→ [RestoreOutcome.ALREADY_CONNECTED]。
     *
     * **未验证**：真实设备上的重连时序（与 [AncsConnectionService] 生命周期、用户暂停态的交互）
     * 本批次未做真机验证，仅结构上正确；真机行为与边界待用户真机清单复核。
     */
    override fun restoreConnection(address: String, operationId: Long, wishVersion: Long): RestoreOutcome {
        // 闸门关闭：不补重连、不动连接状态。报 FAILED（责任保留），不报 SKIPPED_*（那是"被取代"）。
        if (!UnpairFeatureGate.executionAllowed()) {
            return RestoreOutcome.FAILED
        }
        return try {
            repository.claimDeferredReconnect(address, wishVersion)
        } catch (ignored: Exception) {
            RestoreOutcome.FAILED
        }
    }
}
