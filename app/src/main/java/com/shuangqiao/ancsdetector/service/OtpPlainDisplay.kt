package com.shuangqiao.ancsdetector.service

/**
 * 验证码展示策略（纯函数，两处展示共用，保证新增与已有记录、通知记录与通知栏表现一致）。
 *
 * 产品口径（2026-11-05，用户拍板「优先效率、其次隐私」，且限定「解锁屏幕后可以直接显示」）：
 *  - 解锁后的私有通知正文与通知记录：验证码完整、原样、直接可见，不隐藏/打码/脱敏/截断/占位符。
 *  - 锁屏公开版本仍隐藏验证码（见 [SmsOtpPresenter] 与 [ConnectionNotifications] 的 publicVersion）。
 *  - 发送方 95566 严格显示为「中国银行 95566」（一个空格）；这是产品指定的显式映射，
 *    不是从号码推测品牌，任何其他来源一律原样返回。
 *  - 仅在验证码展示路径调用；非验证码通知内容不受影响。
 */
object OtpPlainDisplay {
    const val BANK_OF_CHINA_SENDER = "95566"
    const val BANK_OF_CHINA_LABEL = "中国银行 95566"

    /** 发送方展示名：仅 95566 按指定文案映射（trim 后精确匹配），其余原样返回，且不截断。 */
    fun source(source: String): String =
        if (source.trim() == BANK_OF_CHINA_SENDER) BANK_OF_CHINA_LABEL else source

    /** 验证码展示文本：原样返回，绝不隐藏、打码、脱敏、截断或替换为占位符。 */
    fun otp(otp: String): String = otp
}