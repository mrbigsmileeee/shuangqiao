package com.shuangqiao.ancsdetector.history

fun interface Clock {
    fun nowMillis(): Long
}

object SystemClockImpl : Clock {
    override fun nowMillis(): Long = System.currentTimeMillis()
}
