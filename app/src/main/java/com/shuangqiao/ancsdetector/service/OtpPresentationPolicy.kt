package com.shuangqiao.ancsdetector.service

import androidx.annotation.StringRes
import com.shuangqiao.ancsdetector.R

object OtpPresentationPolicy {
    fun shouldNotify(otp: String?): Boolean = otp != null

    @StringRes
    fun notificationTextRes(autoCopyEnabled: Boolean): Int =
        if (autoCopyEnabled) R.string.otp_notification_auto_copied else R.string.otp_notification_manual_copy
}
