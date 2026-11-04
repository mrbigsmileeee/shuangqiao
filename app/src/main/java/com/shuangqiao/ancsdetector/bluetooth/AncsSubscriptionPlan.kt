package com.shuangqiao.ancsdetector.bluetooth

import com.shuangqiao.ancsdetector.ancs.AncsUuids
import java.util.UUID

class AncsSubscriptionPlan {
    // Per the P1 contract the Notification Source CCCD is enabled before the Data Source CCCD, and
    // the Control Point CCCD is never subscribed (it is write-with-response, not notified).
    private val orderedCharacteristics = listOf(
        AncsUuids.NOTIFICATION_SOURCE,
        AncsUuids.DATA_SOURCE,
    )
    private var index = 0

    val isComplete: Boolean
        get() = index >= orderedCharacteristics.size

    /** True when the characteristic currently being subscribed is the last one in the plan. */
    fun isCurrentLast(): Boolean = current() == orderedCharacteristics.last()

    fun current(): UUID? = orderedCharacteristics.getOrNull(index)

    fun advanceAfter(completedCharacteristic: UUID): UUID? {
        require(completedCharacteristic == current()) {
            "Unexpected subscription completion for $completedCharacteristic; expected ${current()}"
        }
        index += 1
        return current()
    }
}
