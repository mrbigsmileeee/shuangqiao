package com.shuangqiao.ancsdetector.bluetooth

/**
 * Abstraction over writing a "Get Notification Attributes" command to the ANCS Control Point.
 *
 * The write is asynchronous: the implementation invokes [ControlPointWriteCallback.onComplete]
 * on completion. The fetcher enters the "waiting for Data Source" state only after the link has
 * truly accepted the command, and retries or rebuilds the session on failure. A false result signals
 * the command could not be sent (e.g. the link is not ready).
 */
fun interface ControlPointSender {
    fun send(command: ByteArray, callback: ControlPointWriteCallback)
}

fun interface ControlPointWriteCallback {
    fun onComplete(success: Boolean)
}
