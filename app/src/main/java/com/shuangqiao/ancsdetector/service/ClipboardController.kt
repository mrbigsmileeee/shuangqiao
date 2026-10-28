package com.shuangqiao.ancsdetector.service

import com.shuangqiao.ancsdetector.history.Clock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

sealed interface ClipboardCopyState {
    data object Idle : ClipboardCopyState

    data class Active(
        val generation: Long,
        val copiedValue: String,
        val copiedAtMillis: Long,
        val expiresAtMillis: Long,
    ) : ClipboardCopyState

    data class Expired(
        val generation: Long,
        val expiredAtMillis: Long,
    ) : ClipboardCopyState
}

class ClipboardController(
    private val writer: ClipboardWriter,
    private val scheduler: TaskScheduler,
    private val clock: Clock,
) {
    private var generation = 0L
    private val mutableState = MutableStateFlow<ClipboardCopyState>(ClipboardCopyState.Idle)

    val state: StateFlow<ClipboardCopyState> = mutableState.asStateFlow()

    @Synchronized
    fun write(value: String): Boolean {
        if (value.isEmpty()) return false
        if (runCatching { writer.write(value, isSensitive = true) }.isFailure) return false

        generation += 1L
        val currentGeneration = generation
        val copiedAt = clock.nowMillis()
        mutableState.value = ClipboardCopyState.Active(
            generation = currentGeneration,
            copiedValue = value,
            copiedAtMillis = copiedAt,
            expiresAtMillis = copiedAt + RETENTION_MILLIS,
        )
        runCatching {
            scheduler.schedule(RETENTION_MILLIS) {
                expire(currentGeneration, value)
            }
        }
        return true
    }

    @Synchronized
    private fun expire(expectedGeneration: Long, expectedValue: String) {
        if (generation != expectedGeneration) return
        val currentValue = runCatching { writer.currentText() }.getOrNull()
        if (currentValue == expectedValue) {
            runCatching { writer.clear() }
        }
        mutableState.value = ClipboardCopyState.Expired(
            generation = expectedGeneration,
            expiredAtMillis = clock.nowMillis(),
        )
    }

    companion object {
        const val RETENTION_MILLIS = 120_000L
    }
}
