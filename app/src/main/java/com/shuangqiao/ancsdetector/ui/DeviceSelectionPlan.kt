package com.shuangqiao.ancsdetector.ui

/** Validate first; close the previous session before preparing its replacement.
 * The foreground service is deliberately NOT stopped during switching: its delayed onDestroy
 * would otherwise abort the newly prepared connection. Activity starts/reuses that service only
 * after this plan succeeds, preserving the existing foreground-before-connect ordering.
 */
object DeviceSelectionPlan {
    fun <T> execute(resolveTarget: () -> T, disconnectCurrent: () -> Unit, prepareTarget: (T) -> Unit): Result<Unit> =
        runCatching {
            val target = resolveTarget()
            disconnectCurrent()
            prepareTarget(target)
        }
}
