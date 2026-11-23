package com.shuangqiao.ancsdetector.bluetooth

/**
 * ANCS notifications are event-driven: silence alone is not evidence of a stalled link.
 * Kept as a compatibility seam for callers while passive-idle recovery is disabled.
 * Real GATT disconnects and failures are handled by ConnectionRepository's retry path.
 */
@Suppress("UNUSED_PARAMETER")
class AncsStallDetector(
    stallThresholdMillis: Long = DEFAULT_STALL_THRESHOLD_MILLIS,
    rebuildCooldownMillis: Long = DEFAULT_REBUILD_COOLDOWN_MILLIS,
) {
    fun shouldRebuild(lastActivityMillis: Long, lastRebuildMillis: Long, nowMillis: Long): Boolean = false

    companion object {
        const val DEFAULT_STALL_THRESHOLD_MILLIS = 10 * 60 * 1000L
        const val DEFAULT_REBUILD_COOLDOWN_MILLIS = 60 * 1000L
    }
}