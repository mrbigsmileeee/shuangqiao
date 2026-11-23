package com.shuangqiao.ancsdetector.ui

import com.shuangqiao.ancsdetector.service.LatestOtpContent

/**
 * 卡片验证码显示决策（纯函数，可单测）。
 *
 * 打码状态键 = **记录 ID**（而非验证码文本）：同一条验证码值出现在不同记录时，
 * 新记录默认明文，不会继承旧记录的打码态；界面重建（Activity 重建）后状态为 null，
 * 同样恢复明文。仅副本「复制按钮复制成功」才把对应记录标记为打码；自动复制不打码。
 */
object OtpCardMask {
    /** 返回该记录当前应显示的文本：仅当该记录被「复制成功」标记打码时显示占位，否则明文。 */
    fun codeText(otp: String?, recordId: String, maskedRecordId: String?): String? =
        if (otp != null && maskedRecordId == recordId) LatestOtpContent.MASKED_OTP else otp
}