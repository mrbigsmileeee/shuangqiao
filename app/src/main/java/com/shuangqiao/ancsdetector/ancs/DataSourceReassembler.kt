package com.shuangqiao.ancsdetector.ancs

/**
 * Accumulates Data Source GATT notification fragments into one logical response.
 *
 * ANCS delivers a single Get Notification Attributes response potentially split across several
 * GATT "characteristic changed" callbacks. Multi-byte UTF-8 characters may straddle a fragment
 * boundary, so reassembly works purely on raw bytes and only decodes once a value is complete
 * (contract #3). The buffer is capped at [capacity] bytes; exceeding it yields [Overflow]
 * (contract #4) so a runaway stream cannot exhaust memory.
 *
 * A [Malformed] outcome is surfaced when the accumulated bytes form an invalid response
 * (e.g. a wrong CommandID); the caller abandons the in-flight request instead of waiting forever.
 */
class DataSourceReassembler(
    private val capacity: Int = AncsProtocol.DATA_SOURCE_BUFFER_CAPACITY,
) {
    private val buffer = mutableListOf<Byte>()
    private var overflowed = false

    sealed interface Outcome {
        data class Complete(val response: DataSourceResponse) : Outcome
        object Incomplete : Outcome
        object Overflow : Outcome
        object Malformed : Outcome
    }

    fun append(fragment: ByteArray): Outcome {
        if (overflowed) return Outcome.Overflow
        if (buffer.size + fragment.size > capacity) {
            overflowed = true
            buffer.clear()
            return Outcome.Overflow
        }
        buffer += fragment.toList()
        return tryParse()
    }

    /**
     * Forces a reset, e.g. when the in-flight request is abandoned or the session is rebuilt. Any
     * partially buffered bytes are discarded so the next response cannot be polluted by stale
     * fragments (contract #9).
     */
    fun reset() {
        buffer.clear()
        overflowed = false
    }

    fun isEmpty(): Boolean = buffer.isEmpty()

    private fun tryParse(): Outcome {
        val bytes = buffer.toByteArray()
        return when (val result = DataSourceParser.parse(bytes)) {
            is DataSourceParser.Result.Complete -> Outcome.Complete(result.response)
            is DataSourceParser.Result.Incomplete -> Outcome.Incomplete
            is DataSourceParser.Result.Malformed -> Outcome.Malformed
        }
    }
}
