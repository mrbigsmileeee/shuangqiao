package com.shuangqiao.ancsdetector.bluetooth

import android.util.Log

/**
 * 诊断候选（任务 2026-11-14-184935）：把 ANCS 连接前置检查 / 订阅 / 会话时序的失败分支，
 * 以**固定诊断码**打到 logcat，供受控复现后一眼区分
 * 「ANCS 服务缺失 / 特征不全 / 控制点属性 / 订阅写入失败 / 会话过期或服务变更」。
 *
 * 这是纯诊断埋点，不改变任何连接 / 重试 / 订阅的业务行为与状态机；埋点只是
 * [AncsGattClient] 里既存 fail / 丢弃分支旁的一行附加语句。
 *
 * 隐私边界（硬性）：输出仅含
 *  - 固定码名 [DiagCode]（封闭枚举，不含任何动态文本）；
 *  - gen=<sessionId>（数值，复用 [AncsGattClient] 的快照会话号，不新增持久化）；
 *  - ts=<epochMillis>（数值时间）；
 *  - 数值型字段 [DiagField]（status / cpProps，值为 Int）。
 * 绝不输出 fail(message) 原文、设备地址(MAC)、验证码、通知正文或任何用户内容；
 * 不落盘、不新建持久化、不上传网络、不加 INTERNET 权限。
 *
 * 无全局可变状态：[emit] 只走 [Log.w]；[emitTo] 由调用方显式传入 sink，供 JVM 单测捕获。
 */
internal object ConnectionDiagnostics {
    const val TAG = "ShuangqiaoDiag"

    /** 纯函数：格式化固定结构的一行。gen 为 null（会话已拆）写 -1。这是 logcat 行的唯一来源。 */
    fun line(code: DiagCode, gen: Long?, ts: Long, vararg fields: Pair<DiagField, Int>): String =
        buildString {
            append("diag=").append(code.wire)
            append(" gen=").append(gen ?: -1L)
            append(" ts=").append(ts)
            for ((field, value) in fields) {
                append(' ').append(field.wire).append('=').append(value)
            }
        }

    /** 事件 → 固定码的纯映射（供单测断言「复现某故障 → 对应主码」）。 */
    fun codeOf(event: DiagEvent): DiagCode = when (event) {
        is DiagEvent.AncsServiceMissing -> DiagCode.ANCS_SERVICE_MISSING
        is DiagEvent.CharacteristicsIncomplete -> DiagCode.CHARACTERISTICS_INCOMPLETE
        is DiagEvent.ControlPointNotWritable -> DiagCode.CONTROL_POINT_NOT_WRITABLE
        is DiagEvent.SubscriptionStartOrWriteFailed -> DiagCode.SUBSCRIPTION_START_OR_WRITE_FAILED
        is DiagEvent.SessionStaleOrServiceChanged -> DiagCode.SESSION_STALE_OR_SERVICE_CHANGED
        is DiagEvent.ServiceDiscoveryOk -> DiagCode.SERVICE_DISCOVERY_OK
        is DiagEvent.SubscribeStarted -> DiagCode.SUBSCRIBE_STARTED
        is DiagEvent.SubscriptionReady -> DiagCode.SUBSCRIPTION_READY
    }

    /** 事件 → 数值字段白名单（值一律 Int，无法承载地址 / 正文 / 验证码）。 */
    fun fieldsOf(event: DiagEvent): Array<Pair<DiagField, Int>> = when (event) {
        is DiagEvent.ControlPointNotWritable -> arrayOf(DiagField.CP_PROPS to event.cpProps)
        is DiagEvent.SubscriptionStartOrWriteFailed ->
            event.status?.let { arrayOf(DiagField.STATUS to it) } ?: emptyArray()
        else -> emptyArray()
    }

    /** 可注入出口：生产与 JVM 单测共用；sink 由调用方显式提供，无全局可变状态、不落盘、不上传。 */
    fun emitTo(sink: (String) -> Unit, event: DiagEvent, gen: Long?, ts: Long) {
        sink(line(codeOf(event), gen, ts, *fieldsOf(event)))
    }

    /** 生产唯一出口：把格式化行打到 logcat（[Log.w] 路径，独立 tag [TAG]）。 */
    fun emit(event: DiagEvent, gen: Long?) {
        val logLine = line(codeOf(event), gen, System.currentTimeMillis(), *fieldsOf(event))
        Log.w(TAG, logLine)
    }
}

/** 5 个主码 + 3 个辅助成功码。封闭枚举：诊断码名只能来自这里，无法注入任意文本。 */
internal enum class DiagCode(val wire: String) {
    ANCS_SERVICE_MISSING("ANCS_SERVICE_MISSING"),
    CHARACTERISTICS_INCOMPLETE("CHARACTERISTICS_INCOMPLETE"),
    CONTROL_POINT_NOT_WRITABLE("CONTROL_POINT_NOT_WRITABLE"),
    SUBSCRIPTION_START_OR_WRITE_FAILED("SUBSCRIPTION_START_OR_WRITE_FAILED"),
    SESSION_STALE_OR_SERVICE_CHANGED("SESSION_STALE_OR_SERVICE_CHANGED"),
    SERVICE_DISCOVERY_OK("SERVICE_DISCOVERY_OK"),
    SUBSCRIBE_STARTED("SUBSCRIBE_STARTED"),
    SUBSCRIPTION_READY("SUBSCRIPTION_READY"),
}

/** 数值字段名白名单。值一律为 Int，无法承载地址 / 正文 / 验证码。 */
internal enum class DiagField(val wire: String) {
    STATUS("status"),
    CP_PROPS("cpProps"),
}

/**
 * 一次诊断事件。故障 / 成功 / 会话时序的事实以枚举 + 数值字段描述，结构上不含任何
 * 自由文本，因此 [ConnectionDiagnostics.line] 的输出不可能夹带用户内容。
 * 生产埋点与 JVM 单测共用同一套事件与 [ConnectionDiagnostics.codeOf] / [emitTo] 分发。
 */
internal sealed class DiagEvent {
    object AncsServiceMissing : DiagEvent()
    object CharacteristicsIncomplete : DiagEvent()
    data class ControlPointNotWritable(val cpProps: Int) : DiagEvent()
    data class SubscriptionStartOrWriteFailed(val status: Int?) : DiagEvent()
    object SessionStaleOrServiceChanged : DiagEvent()
    object ServiceDiscoveryOk : DiagEvent()
    object SubscribeStarted : DiagEvent()
    object SubscriptionReady : DiagEvent()
}
