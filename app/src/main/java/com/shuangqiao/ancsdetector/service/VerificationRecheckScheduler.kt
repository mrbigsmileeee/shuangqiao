package com.shuangqiao.ancsdetector.service

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 有界重查的协程调度：把「任务归属哪台设备」与「取消动作」绑定，
 * 避免某台设备（例如其他蓝牙外设）的广播把当前 iPhone 已排好的重查一并取消（Codex 复审 P1-2）。
 *
 * - [schedule] 只在目标匹配且已有活跃任务时幂等；目标不同则置换——全局只保留一条重查链，
 *   因为同一时刻只有一台设备处于「需要核对」。
 * - [cancel] 只在目标匹配时生效；传 null 表示「无条件取消」（服务销毁时调用）。
 *
 * 这是从 [AncsConnectionService] 抽出的纯逻辑，便于在 JVM 上直接验证创建/取消的绑定关系，
 * 不必依赖 Android 广播（真实广播时序由隔离测试覆盖）。
 */
internal class VerificationRecheckScheduler(
    private val scope: CoroutineScope,
    private val delaysMillis: LongArray,
) {
    private var job: Job? = null
    private var target: String? = null

    fun schedule(target: String, onTick: () -> Unit) {
        if (job?.isActive == true && target.equals(this.target, ignoreCase = true)) return
        job?.cancel()
        this.target = target
        job = scope.launch {
            delaysMillis.forEach { delayMillis ->
                delay(delayMillis)
                if (job?.isActive != true) return@launch
                onTick()
            }
        }
    }

    fun cancel(target: String?) {
        if (target != null && !target.equals(this.target, ignoreCase = true)) return
        job?.cancel()
        job = null
        this.target = null
    }

    fun isScheduledFor(target: String): Boolean =
        job?.isActive == true && target.equals(this.target, ignoreCase = true)

    /**
     * 仅供隔离 instrumentation 做可观测性：返回当前排定的目标地址与调度器是否仍活跃。
     * 这是审查书允许的**唯一**测试访问器，不改动任何调度/取消/判定逻辑。
     */
    internal fun debugSnapshot(): Pair<String?, Boolean> = target to (job?.isActive == true)
}
