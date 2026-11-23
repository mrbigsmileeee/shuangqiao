package com.shuangqiao.ancsdetector.device

/** Distinguishes a failure before system submission from one after it may have begun. */
internal object UnpairSystemBoundary {
    fun <T : Any> request(findTarget: () -> T?, submit: (T) -> Boolean): RemovalRequestOutcome {
        val target = try { findTarget() } catch (_: Exception) { return RemovalRequestOutcome.NOT_CALLED }
            ?: return RemovalRequestOutcome.NOT_CALLED
        return try {
            if (submit(target)) RemovalRequestOutcome.ACCEPTED else RemovalRequestOutcome.UNKNOWN
        } catch (_: Exception) {
            RemovalRequestOutcome.UNKNOWN
        }
    }

    fun read(
        request: BondReadRequest,
        serviceAvailable: () -> Boolean,
        evidence: () -> BondEvidence,
    ): BondReadResult = try {
        val available = serviceAvailable()
        BondReadResult.Reading(request, evidence(), request.requestedAtMillis, available)
    } catch (_: Exception) {
        BondReadResult.Unreadable(request, "bond state or Bluetooth availability unavailable")
    }
}
