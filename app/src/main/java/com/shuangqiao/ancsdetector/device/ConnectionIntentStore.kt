package com.shuangqiao.ancsdetector.device

/**
 * 连接意图的持久化（跨进程、跨重启）。
 *
 * 作用：让「是否应该自动连接」在进程被杀、手机重启之后仍然可判断，
 * 从而区分「用户主动断开」与「意外断开」——前者不自动重连，后者自动恢复。
 */
interface ConnectionIntentStore {
    /** 用户是否希望保持自动连接（配对成功后即为 true，作为默认期望）。 */
    fun isAutoConnectWanted(): Boolean

    /** 用户是否主动断开过；为 true 时不自动连接，直到用户再次主动连接。 */
    fun isPausedByUser(): Boolean

    /** 用户主动断开时置 true；用户主动连接时清除。 */
    fun setPausedByUser(paused: Boolean)
}