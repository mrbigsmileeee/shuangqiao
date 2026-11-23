package com.shuangqiao.ancsdetector.service

import com.shuangqiao.ancsdetector.ancs.ResolvedAncsNotification

enum class DispatchStep {
    RECORD,
    COPY,
    NOTIFY,
}

/**
 * Dispatches each resolved notification in the product-defined order while isolating failures.
 *
 * Payloads are never logged here. The optional failure observer receives only the failed step
 * and throwable so callers can add non-sensitive diagnostics if needed.
 */
class ResolvedNotificationDispatcher(
    private val recordStep: (ResolvedAncsNotification) -> Unit,
    private val copyStep: (String) -> Unit,
    private val notifyStep: (ResolvedAncsNotification) -> Unit,
    private val shouldCopyOtp: () -> Boolean = { true },
    private val onFailure: (DispatchStep, Throwable) -> Unit = { _, _ -> },
) {
    fun dispatch(resolved: ResolvedAncsNotification) {
        runStep(DispatchStep.RECORD) { recordStep(resolved) }
        resolved.otp?.let { otp ->
            if (shouldCopyOtp()) runStep(DispatchStep.COPY) { copyStep(otp) }
        }
        runStep(DispatchStep.NOTIFY) { notifyStep(resolved) }
    }

    private inline fun runStep(step: DispatchStep, action: () -> Unit) {
        runCatching(action).onFailure { error ->
            runCatching { onFailure(step, error) }
        }
    }
}
