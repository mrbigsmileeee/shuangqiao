package com.shuangqiao.ancsdetector.service

object OtpPresentationPolicy {
    fun shouldNotify(otp: String?): Boolean = otp != null

    fun notificationText(): String = "验证码已自动复制"
}
