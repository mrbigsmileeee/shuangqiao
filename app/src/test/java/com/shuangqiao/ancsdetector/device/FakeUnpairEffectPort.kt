package com.shuangqiao.ancsdetector.device

/**
 * 假端口：所有系统交互都可编程，并记下**被调用的身份**。
 *
 * 记录身份是契约测试的重点之一：端口必须拿到这次操作的目标与操作身份，
 * 而不是在执行完之后由调用方"贴标签"。
 */
class FakeUnpairEffectPort : UnpairEffectPort {
    var removal: (String, Long) -> RemovalRequestOutcome = { _, _ -> RemovalRequestOutcome.UNKNOWN }

    /**
     * 注入一次端口异常（复审 v9 集成批·边界 2）。
     *
     * 两种语义必须分得清：
     * - `RemovalSubmissionException(NOT_CALLED)`：异常发生在真正调用系统**之前**；
     * - `RemovalSubmissionException(UNKNOWN)`：异常发生在请求**可能已提交之后**；
     * - 普通 [RuntimeException]：未分类异常，编排层须保守按"可能已提交"处理。
     * 优先级高于 [removal] lambda；抛异常前同样记一条调用流水，便于断言"端口确实被调用过"。
     */
    var removalError: Throwable? = null

    /** 读数结果必须沿用传入的 [BondReadRequest]（身份由端口原样带回）。 */
    var bond: (BondReadRequest) -> BondReadResult = { request ->
        BondReadResult.Unreadable(request, "not scripted")
    }

    var forget: (String, Long, Long) -> ForgetOutcome = { _, _, _ -> ForgetOutcome.FAILED }
    var restore: (String, Long, Long) -> RestoreOutcome = { _, _, _ -> RestoreOutcome.FAILED }

    /** 调用流水，形如 `removal:AA:BB@7`。用来断言"重放不会多造一次副作用"。 */
    val calls: MutableList<String> = mutableListOf()

    override fun requestRemoval(address: String, operationId: Long): RemovalRequestOutcome {
        calls += "removal:$address@$operationId"
        removalError?.let { throw it }
        return removal(address, operationId)
    }

    override fun readBond(request: BondReadRequest): BondReadResult {
        calls += "read:${request.address}@${request.operationId}/${request.wishVersion}"
        return bond(request)
    }

    override fun forgetDevice(address: String, operationId: Long, wishVersion: Long): ForgetOutcome {
        calls += "forget:$address@$operationId/$wishVersion"
        return forget(address, operationId, wishVersion)
    }

    override fun restoreConnection(address: String, operationId: Long, wishVersion: Long): RestoreOutcome {
        calls += "restore:$address@$operationId/$wishVersion"
        return restore(address, operationId, wishVersion)
    }

    fun removals(): Int = calls.count { it.startsWith("removal:") }
    fun forgets(): Int = calls.count { it.startsWith("forget:") }
    fun restores(): Int = calls.count { it.startsWith("restore:") }
}
