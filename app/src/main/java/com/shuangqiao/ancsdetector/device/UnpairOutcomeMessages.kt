package com.shuangqiao.ancsdetector.device

/**
 * [UnpairRunOutcome] → UI 文案资源的**唯一映射点**（复审 v9 集成批·四语言 UI 映射）。
 *
 * 三种失败必须给用户**不同**的话，误报会造成真实伤害：
 * - [UnpairRunOutcome.NOT_SAVED]：确认系统解绑请求**尚未提交** →
 *   [UnpairOutcomeMessage.ABORTED_NO_RECOVERY]（"本次解绑没有执行，配对仍然完好，请重试"）；
 * - [UnpairRunOutcome.NOT_DURABLE]：写盘失败但系统请求**可能已提交** →
 *   [UnpairOutcomeMessage.NOT_DURABLE]（"请求可能已经提交，但状态未能保存，请确认结果"）；
 * - [UnpairRunOutcome.SUBMISSION_UNKNOWN]：恢复依据**已保存**，但端口结果未知、可能已提交 →
 *   [UnpairOutcomeMessage.SUBMISSION_UNKNOWN]（"请求可能已经提交，结果未确认，请确认配对状态"）。
 * 后两条都**绝不能**显示"本次没有执行解绑"。
 *
 * 纯 Kotlin、无 Android `R` 依赖：这里只给资源**名字**，由 [UnpairStringProvider] 取真实文案；
 * 因此 JVM 单测能渲染四语**实际用户可见文本**（含 `%1$s` 设备名替换），无需 Robolectric。
 * 四语资源位于 `values` / `values-en` / `values-es` / `values-fr` 的 `strings.xml`。
 *
 * **未接线**：生产 UI 目前由 `MainActivity` 按 `UnpairResultEvent` 分支取串；
 * Android 侧 [UnpairStringProvider] 实现（`Context.getString`）须在接线时补，本批不接。
 */
enum class UnpairOutcomeMessage(
    val resourceName: String,
    val requiresDeviceName: Boolean,
) {
    /** 正常推进 / 被模型拒绝：不弹失败提示。 */
    NONE("", false),

    /** 这次请求未提交、配对完好，引导在应用内重试。 */
    ABORTED_NO_RECOVERY("unpair_device_aborted_no_recovery", true),

    NOT_SUBMITTED("unpair_device_not_submitted", true),

    /** 请求可能已提交但状态未保存，引导用户确认结果（不可谎称"未执行"）。 */
    NOT_DURABLE("unpair_device_not_durable", true),

    /** 恢复依据已保存、端口结果未知，引导用户确认配对状态（不可谎称"未执行"）。 */
    SUBMISSION_UNKNOWN("unpair_device_submission_unknown", true),

    /** 上次的状态读不出来；磁盘记录保留，绝不谎称"没有执行解绑"或"可以重来"。 */
    UNREADABLE_STATE("unpair_device_state_unreadable", true),
}

/** 按类型选文案，语言无关（复审 v7 整批·语言）。 */
fun UnpairRunOutcome.message(): UnpairOutcomeMessage = when (this) {
    is UnpairRunOutcome.PROCEEDED -> UnpairOutcomeMessage.NONE
    is UnpairRunOutcome.REFUSED -> UnpairOutcomeMessage.NONE
    // 系统明确拒绝：请求未提交、配对完好，按"未执行可重试"告知，不谎称已提交。
    is UnpairRunOutcome.SYSTEM_REJECTED -> UnpairOutcomeMessage.ABORTED_NO_RECOVERY
    is UnpairRunOutcome.NOT_SAVED -> UnpairOutcomeMessage.ABORTED_NO_RECOVERY
    is UnpairRunOutcome.NOT_SUBMITTED -> UnpairOutcomeMessage.NOT_SUBMITTED
    is UnpairRunOutcome.NOT_DURABLE -> UnpairOutcomeMessage.NOT_DURABLE
    is UnpairRunOutcome.SUBMISSION_UNKNOWN -> UnpairOutcomeMessage.SUBMISSION_UNKNOWN
    is UnpairRunOutcome.UNREADABLE_STATE -> UnpairOutcomeMessage.UNREADABLE_STATE
}

/**
 * 取一条**已按当前语言解析、并替换好设备名占位符**的文案。
 *
 * 生产实现由 Android `Context` 用 `resources.getIdentifier(resourceName, "string", ...)` +
 * `getString(id, deviceName)` 提供；隔离 JVM 测试则注入读四语 `strings.xml` 的实现。
 * 这样测的是"用户真正看到的句子"，而不只是资源名字符串。
 */
fun interface UnpairStringProvider {
    fun get(resourceName: String, deviceName: String): String
}

/**
 * 渲染一次解绑结果的实际 UI 文案。`NONE` 返回 null（不弹提示）。
 *
 * 这是**接线契约**：UI 层不得自己按 outcome 分支猜文案，一律经此函数，
 * 否则"未提交"与"可能已提交"迟早会被误报成同一句。
 */
object UnpairOutcomeRenderer {
    fun render(
        outcome: UnpairRunOutcome,
        strings: UnpairStringProvider,
        deviceName: String,
    ): String? {
        val message = outcome.message()
        if (!message.requiresDeviceName) return null
        return strings.get(message.resourceName, deviceName)
    }
}
