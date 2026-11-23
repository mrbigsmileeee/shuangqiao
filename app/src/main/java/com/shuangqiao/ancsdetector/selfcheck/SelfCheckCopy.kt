package com.shuangqiao.ancsdetector.selfcheck

/** 自检结果 → 用户语言文案与主操作标签（纯 Kotlin，无技术词）。 */
object SelfCheckCopy {

    fun forResult(result: SelfCheckResult): String = when (result) {
        SelfCheckResult.AllGood ->
            "连接正常。如果暂时没收到通知，多半是 iPhone 正解锁使用、对应 App 在前台，通知不会推过来。可在 iPhone 锁屏时让对方再发一条试试。"
        SelfCheckResult.AdviseEnableBluetooth -> "请打开安卓蓝牙。"
        SelfCheckResult.AdviseGrantPermission -> "需要「附近设备」权限才能连 iPhone。"
        SelfCheckResult.AdviseSetup -> "还没有设置 iPhone，先完成一次设置。"
        SelfCheckResult.AdviseRetry -> "连接暂时遇到困难，正在尝试恢复。"
        SelfCheckResult.AdviseRePair ->
            "需要重新与 iPhone 配对。请在系统蓝牙里先删除与 iPhone 的配对，再由本应用触发重新配对。"
        SelfCheckResult.AdviseCheckIphoneForeground ->
            "连接正常，但最近没收到新通知。iPhone 解锁、且微信/短信在前台时，通知不会推过来。建议锁屏后让对方再发一条试试。"
    }

    fun primaryActionLabel(result: SelfCheckResult): String = when (result) {
        SelfCheckResult.AllGood -> "关闭"
        SelfCheckResult.AdviseEnableBluetooth -> "去打开蓝牙"
        SelfCheckResult.AdviseGrantPermission -> "去授权"
        SelfCheckResult.AdviseSetup -> "去设置"
        SelfCheckResult.AdviseRetry -> "重新尝试"
        SelfCheckResult.AdviseRePair -> "重新配对"
        SelfCheckResult.AdviseCheckIphoneForeground -> "关闭"
    }
}