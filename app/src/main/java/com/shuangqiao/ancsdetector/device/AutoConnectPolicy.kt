package com.shuangqiao.ancsdetector.device

/**
 * 自动连接决策（纯函数，便于单测）。
 *
 * 仅当「用户希望自动连接」且「未主动断开」时才允许开机自启、后台兜底等自动发起连接；
 * 用户主动断开后保持不动，直到用户重新主动连接。
 */
object AutoConnectPolicy {
    fun shouldAutoConnect(wanted: Boolean, pausedByUser: Boolean): Boolean = wanted && !pausedByUser
}