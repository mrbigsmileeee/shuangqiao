package com.shuangqiao.ancsdetector.bluetooth

class ReconnectBackoff(
    private val baseDelaysMillis: List<Long> = DEFAULT_DELAYS,
    private val jitterRatio: Double = DEFAULT_JITTER_RATIO,
    private val random: () -> Double = { Math.random() },
) {
    var attempt: Int = 0
        private set

    init {
        require(baseDelaysMillis.isNotEmpty()) { "At least one reconnect delay is required" }
        require(baseDelaysMillis.all { it > 0 }) { "Reconnect delays must be positive" }
        require(jitterRatio in 0.0..1.0) { "Jitter ratio must be between zero and one" }
    }

    fun nextDelayMillis(): Long {
        val index = attempt.coerceAtMost(baseDelaysMillis.lastIndex)
        val baseDelay = baseDelaysMillis[index]
        attempt += 1

        if (index == baseDelaysMillis.lastIndex) return baseDelay

        val sample = random()
        require(sample in 0.0..1.0) { "Random jitter sample must be between zero and one" }
        return (baseDelay * (1.0 + sample * jitterRatio)).toLong()
    }

    fun reset() {
        attempt = 0
    }

    companion object {
        val DEFAULT_DELAYS: List<Long> = listOf(
            1_000L,
            2_000L,
            4_000L,
            8_000L,
            16_000L,
            32_000L,
            60_000L,
        )

        private const val DEFAULT_JITTER_RATIO = 0.20
    }
}
