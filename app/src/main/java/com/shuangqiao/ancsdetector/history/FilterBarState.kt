package com.shuangqiao.ancsdetector.history

/** 一个可筛选的 App 来源（iOS 侧 bundle id → 展示名）。 */
data class AppSource(
    val appIdentifier: String,
    val label: String,
)

/**
 * 筛选行的选中态。
 *
 * - All：全部历史
 * - Otp：验证码键选中
 * - Wechat：微信键选中（来源固定为微信，只读、不可改绑）
 * - Custom(source)：自定义来源键选中
 */
sealed interface FilterSelection {
    data object All : FilterSelection
    data object Otp : FilterSelection
    data object Wechat : FilterSelection
    data class Custom(val source: AppSource) : FilterSelection
}

/** 自定义来源键的点击意图：三种状态对应三种行为，避免「每次切回都弹窗重选」。 */
enum class CustomChipAction {
    /** 尚未绑定来源：点击应打开选择弹窗。 */
    PICK_SOURCE,

    /** 已绑定但当前未选中：点击应直接应用绑定来源（不弹窗）。 */
    APPLY_BOUND,

    /** 已绑定且已选中：点击应打开弹窗改绑/清除。 */
    REBIND,
}

/**
 * 筛选行的持久化偏好。
 * 自定义来源键的绑定独立于当前选中态持久化，切换筛选后不丢失。
 */
data class FilterBarPreferences(
    val customAppIdentifier: String? = null,
    /** null=全部、"otp"=验证码、"wechat"=微信、"custom"=自定义来源。 */
    val activeFilter: String? = null,
)

/**
 * 筛选行模型。
 * 行内键：全部 / 验证码 / 微信（固定）/ 自定义来源（可配置）。
 */
data class FilterBarState(
    /** 自定义来源键的绑定；与 selection 解耦，保证重启后仍展示。 */
    val customSource: AppSource? = null,
    val selection: FilterSelection = FilterSelection.All,
) {
    fun selectOtp(): FilterBarState =
        copy(selection = if (selection == FilterSelection.Otp) FilterSelection.All else FilterSelection.Otp)

    fun selectAll(): FilterBarState = copy(selection = FilterSelection.All)

    fun selectWechat(): FilterBarState =
        copy(selection = if (selection == FilterSelection.Wechat) FilterSelection.All else FilterSelection.Wechat)

    /** 选择并绑定自定义来源，同时进入该来源筛选。 */
    fun pickCustom(source: AppSource): FilterBarState =
        if (source.appIdentifier == WECHAT_SOURCE.appIdentifier) this
        else copy(customSource = source, selection = FilterSelection.Custom(source))

    /** 清除自定义筛选但保留绑定，便于下次快速恢复。 */
    fun clearCustom(): FilterBarState = copy(selection = FilterSelection.All)

    /**
     * 解除自定义来源绑定。
     * 仅当当前正在筛该自定义来源时回到全部；若用户正在筛验证码、微信或全部，
     * 解除绑定不得意外切换当前筛选。
     */
    fun unsetCustom(): FilterBarState = copy(
        customSource = null,
        selection = if (selection is FilterSelection.Custom) FilterSelection.All else selection,
    )

    /** 自定义来源键的点击意图（纯逻辑，UI 据此分派，便于单测）。 */
    fun customChipAction(): CustomChipAction = when {
        customSource == null -> CustomChipAction.PICK_SOURCE
        selection is FilterSelection.Custom -> CustomChipAction.REBIND
        else -> CustomChipAction.APPLY_BOUND
    }

    fun matches(record: HistoryRecord): Boolean = when (selection) {
        FilterSelection.All -> true
        FilterSelection.Otp -> record.otp != null
        FilterSelection.Wechat -> record.appIdentifier == WECHAT_SOURCE.appIdentifier
        is FilterSelection.Custom -> record.appIdentifier == selection.source.appIdentifier
    }

    fun customCandidates(historySources: List<AppSource>): List<AppSource> =
        (PRESET_SOURCES + historySources.filterNot { it.appIdentifier == WECHAT_SOURCE.appIdentifier })
            .distinctBy { it.appIdentifier }

    companion object {
        val WECHAT_SOURCE = AppSource(HistorySourceResolver.WECHAT_APP_IDENTIFIER, "微信")

        val PRESET_SOURCES: List<AppSource> = listOf(
            AppSource(HistorySourceResolver.MOBILE_SMS_APP_IDENTIFIER, "短信"),
            AppSource(HistorySourceResolver.QQ_APP_IDENTIFIER, "QQ"),
            AppSource("com.laiwang.DingTalk", "钉钉"),
            AppSource("com.bytedance.lark", "飞书"),
            AppSource("net.whatsapp.WhatsApp", "WhatsApp"),
            AppSource("com.bumptech.instagram", "Instagram"),
        )

        fun labelForApp(appIdentifier: String): String =
            when (appIdentifier) {
                HistorySourceResolver.WECHAT_APP_IDENTIFIER -> "微信"
                else -> PRESET_SOURCES.firstOrNull { it.appIdentifier == appIdentifier }?.label
                    ?: appIdentifier.substringAfterLast('.')
            }

        fun default(): FilterBarState = FilterBarState()

        fun restore(preferences: FilterBarPreferences): FilterBarState {
            val customSource = preferences.customAppIdentifier
                ?.let { AppSource(it, labelForApp(it)) }
                ?.takeIf { it.appIdentifier != WECHAT_SOURCE.appIdentifier }
            val selection = when {
                preferences.activeFilter == ACTIVE_FILTER_WECHAT -> FilterSelection.Wechat
                preferences.activeFilter == ACTIVE_FILTER_OTP -> FilterSelection.Otp
                preferences.activeFilter == ACTIVE_FILTER_CUSTOM && customSource != null ->
                    FilterSelection.Custom(customSource)
                else -> FilterSelection.All
            }
            return FilterBarState(customSource = customSource, selection = selection)
        }

        const val ACTIVE_FILTER_OTP = "otp"
        const val ACTIVE_FILTER_WECHAT = "wechat"
        const val ACTIVE_FILTER_CUSTOM = "custom"

        fun activeFilterOf(selection: FilterSelection): String? = when (selection) {
            FilterSelection.All -> null
            FilterSelection.Otp -> ACTIVE_FILTER_OTP
            FilterSelection.Wechat -> ACTIVE_FILTER_WECHAT
            is FilterSelection.Custom -> ACTIVE_FILTER_CUSTOM
        }
    }
}