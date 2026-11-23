package com.shuangqiao.ancsdetector.device

/**
 * 解绑前的「恢复依据」闸门 —— 为后续 Android 集成准备的**可注入隔离边界**
 * （复审 v9 集成批·边界 2）。
 *
 * 铁律（fix9 P1-4）：只有在恢复依据**确实写进磁盘**之后，才允许调用系统解绑。
 * 写失败（返回 false）或写盘抛异常时，必须原地收手：此时系统配对完全没被碰过。
 *
 * 复审 v9 边界 2 补强：**端口异常不许向外传播**。
 * [UnpairEffectPort.requestRemoval] 抛异常不等于"没调用系统"——异常可能发生在
 * 请求已经提交之后。因此异常统一经 [RemovalSubmissionException] 归入四态：
 * 确实未调用 / 明确拒绝 / 已接受 / 可能已提交。最后一态返回
 * [UnpairRunOutcome.SUBMISSION_UNKNOWN]，**绝不能**显示"本次没有执行解绑"，
 * 也**绝不能**丢掉刚落盘的恢复依据。未分类异常一律保守按 `UNKNOWN` 处理。
 *
 * 隔离性：本类只依赖 [PendingBondRemovalStore] 与 [UnpairEffectPort] 两个纯 Kotlin 接口，
 * 没有任何 Android 类型，也不引用 `BondRemover` / `MainViewModel`。
 * 测试注入 `FakeUnpairEffectPort` 与内存后端即可完整验证，绝不误触生产真实解绑路径。
 *
 * 边界说明：本闸门保存的是旧式 `PendingBondRemoval` 记录，**不是**统一状态机事务；
 * 「请求已发出后进程死亡、新进程按统一模型安全恢复」由 [UnpairTransactionCoordinator]
 * + [UnpairStateStore] 承接。本闸门**未接线**到生产真实解绑链路。
 *
 * 证据口径：配合内存后端只能验证「真实 Store 类的编码/解码/失败传播及用新实例读回」，
 * **不是**真实 Android `SharedPreferences` 落盘或真实 Service 重建验证。
 */
class RecoveryRecordGate(
    private val store: PendingBondRemovalStore,
    private val port: UnpairEffectPort,
) {
    /** 最近一次真正发往端口的解绑请求结果；未调用过系统时为 `NOT_CALLED`。 */
    var lastRequestOutcome: RemovalRequestOutcome = RemovalRequestOutcome.NOT_CALLED
        private set

    /**
     * @return [UnpairRunOutcome.NOT_SAVED] 表示恢复依据没存住、系统解绑**尚未提交**
     *         （此时端口零调用）；[UnpairRunOutcome.PROCEEDED] 表示已落盘且请求已接受/明确拒绝；
     *         [UnpairRunOutcome.SUBMISSION_UNKNOWN] 表示已落盘但请求结果未知、可能已提交。
     */
    fun beginUnpair(
        address: String,
        operationId: Long,
        wishVersion: Long,
        nowMillis: Long,
    ): UnpairRunOutcome {
        val persisted = try {
            val records = store.read() + PendingBondRemoval(
                address = address,
                wishVersion = wishVersion,
                deferredReconnect = false,
                uncertainSinceMillis = nowMillis,
            )
            store.write(records)
        } catch (ignored: Exception) {
            // 写盘抛异常与返回 false 等价：恢复依据没存住，绝不能动系统配对。
            // 诊断串固定、不含设备信息，只进日志。
            false
        }
        if (!persisted) {
            lastRequestOutcome = RemovalRequestOutcome.NOT_CALLED
            return UnpairRunOutcome.NOT_SAVED(
                UnpairPhase.IDLE,
                "recovery record not persisted",
            )
        }

        // 端口异常一律收进四态，不许向外传播；恢复依据已在上面落盘，这里绝不清它。
        lastRequestOutcome = try {
            port.requestRemoval(address, operationId)
        } catch (e: RemovalSubmissionException) {
            e.outcome
        } catch (ignored: Exception) {
            // 无法证明系统没收到请求 → 保守判"可能已提交"。
            RemovalRequestOutcome.UNKNOWN
        }

        return when (lastRequestOutcome) {
            RemovalRequestOutcome.NOT_CALLED -> UnpairRunOutcome.NOT_SAVED(
                UnpairPhase.IDLE,
                "system request was not called",
            )

            RemovalRequestOutcome.REJECTED,
            RemovalRequestOutcome.ACCEPTED,
            -> UnpairRunOutcome.PROCEEDED

            RemovalRequestOutcome.UNKNOWN -> UnpairRunOutcome.SUBMISSION_UNKNOWN(
                UnpairPhase.WINDOW_OPEN,
                "submission result unknown; recovery record retained",
            )
        }
    }
}
