package com.shuangqiao.ancsdetector.onboarding

import com.shuangqiao.ancsdetector.BondedDeviceItem

fun BondedDeviceItem.onboardingDisplayName(): String =
    name.trim().takeIf(String::isNotEmpty) ?: "未命名设备"
