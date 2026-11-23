package com.shuangqiao.ancsdetector.ui

/** Card feedback, not a clipboard-success event. Active stays closed until the card state changes. */
enum class OtpMascotExpression {
    WAITING,
    RECEIVED,
    EXPIRED;

    companion object {
        fun forCard(state: OtpCardState): OtpMascotExpression = when (state) {
            OtpCardState.Empty -> WAITING
            is OtpCardState.Active, is OtpCardState.Available -> RECEIVED
            is OtpCardState.Expired -> EXPIRED
        }
    }
}
