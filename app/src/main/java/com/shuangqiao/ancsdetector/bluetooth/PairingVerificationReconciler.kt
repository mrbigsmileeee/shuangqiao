package com.shuangqiao.ancsdetector.bluetooth

/**
 * 核对判定需要的副作用端口。
 *
 * 存在的理由：判定（[PairingVerificationPolicy]）与动作（改状态 / 恢复连接）如果分别写在
 * Service 的 Android 回调里，就只能靠真机验证；抽成端口后，[PairingVerificationReconciler]
 * 的动作映射本身可以在 JVM 上用「真仓库 + 假传输」跑完整序列。
 */
internal interface PairingVerificationActions {
    fun hasResponsibility(deviceAddress: String): Boolean

    fun bondNoneObserved(deviceAddress: String): Boolean

    /** 一次读数已经处理完（只记次数/时刻，不改变责任是否存在）。 */
    fun onCheckCompleted(deviceAddress: String)

    /** 核对通过：请求恢复一次；返回是否真的发起了连接。 */
    fun onVerified(deviceAddress: String, observedToken: Long): Boolean

    /** 确认缺失：进入核对终态；返回是否真的切换了状态。 */
    fun onLost(deviceAddress: String, observedToken: Long, bondNoneObserved: Boolean): Boolean
}

/**
 * 把「一次配对表读数」翻译成动作，并回答「还要不要继续有界重查」。
 *
 * 服务只负责 IO 与调度，判定与动作顺序全部收敛在这里，
 * 因此广播 / 恢复 / 重建 / 交错的序列测试覆盖的就是生产实际执行的那段逻辑。
 */
internal object PairingVerificationReconciler {

    /**
     * @return true 表示应继续有界重查（读数不可判定，或核对通过但责任仍未收口）。
     */
    fun onBondTableRead(
        deviceAddress: String,
        observedToken: Long,
        reading: BondTargetLookup,
        tableEmpty: Boolean,
        actions: PairingVerificationActions,
    ): Boolean {
        val decision = PairingVerificationPolicy.decide(
            hasResponsibility = actions.hasResponsibility(deviceAddress),
            reading = reading,
            tableEmpty = tableEmpty,
            bondNoneObserved = actions.bondNoneObserved(deviceAddress),
        )
        actions.onCheckCompleted(deviceAddress)
        return when (decision) {
            PairingVerificationDecision.Resume -> {
                actions.onVerified(deviceAddress, observedToken)
                // 恢复失败通常意味着代次已过期（读表期间世界又变了）；
                // 只要责任还在，就必须继续重查，绝不能停在半路。
                actions.hasResponsibility(deviceAddress)
            }

            PairingVerificationDecision.EnterVerification -> {
                actions.onLost(deviceAddress, observedToken, actions.bondNoneObserved(deviceAddress))
                true
            }

            PairingVerificationDecision.KeepWaiting -> true

            PairingVerificationDecision.NotResponsible -> false
        }
    }
}

/** [PairingVerificationActions] 的真实实现：全部动作交给仓库，服务不自己改状态。 */
internal class RepositoryPairingVerificationActions(
    private val repository: ConnectionRepository,
) : PairingVerificationActions {

    override fun hasResponsibility(deviceAddress: String): Boolean =
        repository.hasPairingVerificationResponsibility(deviceAddress)

    override fun bondNoneObserved(deviceAddress: String): Boolean =
        repository.bondNoneObserved(deviceAddress)

    override fun onCheckCompleted(deviceAddress: String) =
        repository.notePairingVerificationChecked(deviceAddress)

    override fun onVerified(deviceAddress: String, observedToken: Long): Boolean =
        repository.resumeAfterPairingVerified(deviceAddress, observedToken)

    override fun onLost(
        deviceAddress: String,
        observedToken: Long,
        bondNoneObserved: Boolean,
    ): Boolean = repository.onPairingRecordLost(
        deviceAddress = deviceAddress,
        observedToken = observedToken,
        bondNoneObserved = bondNoneObserved,
    )
}
