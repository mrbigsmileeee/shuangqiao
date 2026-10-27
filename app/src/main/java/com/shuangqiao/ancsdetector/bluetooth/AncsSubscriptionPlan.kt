package com.shuangqiao.ancsdetector.bluetooth

import com.shuangqiao.ancsdetector.ancs.AncsUuids
import java.util.UUID

class AncsSubscriptionPlan {
    private val orderedCharacteristics = listOf(
        AncsUuids.NOTIFICATION_SOURCE,
        AncsUuids.DATA_SOURCE,
    )
    private var index = 0

    val isComplete: Boolean
        get() = index >= orderedCharacteristics.size

    fun current(): UUID? = orderedCharacteristics.getOrNull(index)

    fun advanceAfter(completedCharacteristic: UUID): UUID? {
        require(completedCharacteristic == current()) {
            "Unexpected subscription completion for $completedCharacteristic; expected ${current()}"
        }
        index += 1
        return current()
    }
}
