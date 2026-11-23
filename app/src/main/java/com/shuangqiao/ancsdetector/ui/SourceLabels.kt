package com.shuangqiao.ancsdetector.ui

import android.content.Context
import androidx.annotation.StringRes
import com.shuangqiao.ancsdetector.R
import com.shuangqiao.ancsdetector.history.AppSource
import com.shuangqiao.ancsdetector.history.FilterBarState
import com.shuangqiao.ancsdetector.history.HistorySourceResolver

/**
 * UI 层的来源显示名映射。
 *
 * 纯 Kotlin 模型（[FilterBarState] / [AppSource]）与持久化格式保持不变，仍以
 * [AppSource.appIdentifier] 作为唯一身份；翻译只影响显示，绝不参与匹配或筛选。
 * 预设来源走字符串资源（四语言），第三方未知来源保留模型里的兜底名。
 */
object SourceLabels {
    @StringRes
    fun presetStringRes(appIdentifier: String): Int? = when (appIdentifier) {
        HistorySourceResolver.MOBILE_SMS_APP_IDENTIFIER -> R.string.source_sms
        HistorySourceResolver.QQ_APP_IDENTIFIER -> R.string.source_qq
        HistorySourceResolver.WECHAT_APP_IDENTIFIER -> R.string.source_wechat
        "com.laiwang.DingTalk" -> R.string.source_dingtalk
        "com.bytedance.lark" -> R.string.source_lark
        "net.whatsapp.WhatsApp" -> R.string.source_whatsapp
        "com.bumptech.instagram" -> R.string.source_instagram
        else -> null
    }

    /** 返回本地化后的展示名；未知来源返回模型兜底名（通常为包名末段）。 */
    fun displayName(
        resolveString: (Int) -> String,
        source: AppSource,
    ): String = presetStringRes(source.appIdentifier)?.let(resolveString) ?: source.label

    /**
     * 常见 App 的展示名（iOS 侧 bundle id → 中文名）。
     * 仅用于「来自 XXX」这类展示场景；匹配/筛选仍以 [AppSource.appIdentifier] 为准。
     * 未知来源回落到 [FilterBarState.labelForApp]（其本身会回落到包名末段）。
     */
    private val DISPLAY_NAMES: Map<String, String> = mapOf(
        HistorySourceResolver.MOBILE_SMS_APP_IDENTIFIER to "短信",
        HistorySourceResolver.QQ_APP_IDENTIFIER to "QQ",
        HistorySourceResolver.WECHAT_APP_IDENTIFIER to "微信",
        "com.tencent.mail" to "QQ邮箱",
        "com.tencent.qqmail" to "QQ邮箱",
        "com.taobao.idlefish" to "闲鱼",
        "com.taobao.fleamarket" to "闲鱼",
        "com.apple.mobilephone" to "电话",
        "com.apple.MobileMail" to "邮件",
        "com.apple.calendar" to "日历",
        "com.apple.reminders" to "提醒事项",
        "com.apple.mobilenotes" to "备忘录",
        "com.apple.MobileAddressBook" to "通讯录",
        "com.alipay.iphoneclient" to "支付宝",
        "com.taobao.taobao4iphone" to "淘宝",
        "com.sina.weibo" to "微博",
        "com.ss.iphone.ugc.Aweme" to "抖音",
        "com.baidu.netdisk" to "百度网盘",
        "tv.danmaku.bili" to "哔哩哔哩",
        "com.douban.frodo" to "豆瓣",
    )

    /** 常见 App 的展示名（iOS 侧 bundle id → 本地化字符串资源）。
     *  仅用于「来自 XXX」这类展示场景；匹配/筛选仍以 [AppSource.appIdentifier] 为准。
     *  走字符串资源以便随语言切换（不再写死中文，避免出现 From 电话 / flow market 之类）。 */
    private val APP_NAME_RES: Map<String, Int> = mapOf(
        "com.taobao.idlefish" to R.string.app_xianyu,
        "com.taobao.fleamarket" to R.string.app_xianyu,
        "com.tencent.mail" to R.string.app_qqmail,
        "com.tencent.qqmail" to R.string.app_qqmail,
        "com.apple.mobilephone" to R.string.app_phone,
        "com.apple.MobileMail" to R.string.app_mail,
        "com.apple.calendar" to R.string.app_calendar,
        "com.apple.reminders" to R.string.app_reminders,
        "com.apple.mobilenotes" to R.string.app_notes,
        "com.apple.MobileAddressBook" to R.string.app_contacts,
        "com.alipay.iphoneclient" to R.string.app_alipay,
        "com.taobao.taobao4iphone" to R.string.app_taobao,
        "com.sina.weibo" to R.string.app_weibo,
        "com.ss.iphone.ugc.Aweme" to R.string.app_douyin,
        "com.baidu.netdisk" to R.string.app_baidunetdisk,
        "tv.danmaku.bili" to R.string.app_bilibili,
        "com.douban.frodo" to R.string.app_douban,
    )

    /** 由 appIdentifier 解析出适合展示、随语言切换的 App 名；未知来源返回包名末段。
     *  预设来源与常见 App 走字符串资源以适配多语言，故需要 [Context]；
     *  其余兜底逻辑与 Context 无关，抽成 [rawAppName] 便于纯 JVM 单测。 */
    fun appName(context: Context, appIdentifier: String): String {
        presetStringRes(appIdentifier)?.let { return context.getString(it) }
        APP_NAME_RES[appIdentifier.trim()]?.let { return context.getString(it) }
        return rawAppName(appIdentifier)
    }

    /** 不依赖 [Context] 的来源展示名解析：覆盖 DISPLAY_NAMES 中的常见 App 与兜底回落。 */
    internal fun rawAppName(appIdentifier: String): String =
        DISPLAY_NAMES[appIdentifier.trim()] ?: FilterBarState.labelForApp(appIdentifier)

    /** 折叠态来源标志用的单字（如闲鱼→「闲」）。优先取预设单字，未命中则取展示名首字符。 */
    private val BADGE_CHARS: Map<String, String> = mapOf(
        "com.taobao.idlefish" to "闲",
        "com.taobao.fleamarket" to "闲",
        "com.tencent.mail" to "邮",
        "com.tencent.qqmail" to "邮",
        HistorySourceResolver.WECHAT_APP_IDENTIFIER to "微",
        HistorySourceResolver.QQ_APP_IDENTIFIER to "Q",
        HistorySourceResolver.MOBILE_SMS_APP_IDENTIFIER to "信",
        "com.apple.mobilephone" to "电",
        "com.apple.MobileMail" to "邮",
        "com.apple.calendar" to "历",
        "com.apple.reminders" to "提",
        "com.apple.mobilenotes" to "备",
        "com.apple.MobileAddressBook" to "讯",
        "com.alipay.iphoneclient" to "支",
        "com.taobao.taobao4iphone" to "淘",
        "com.sina.weibo" to "博",
        "com.ss.iphone.ugc.Aweme" to "抖",
        "com.baidu.netdisk" to "百",
        "tv.danmaku.bili" to "哔",
        "com.douban.frodo" to "豆",
    )

    /** 不依赖 [Context] 的预设单字标志查询；命中返回单字，未命中返回 null（交由 [badgeChar] 用展示名兜底）。 */
    internal fun presetBadgeChar(appIdentifier: String): String? = BADGE_CHARS[appIdentifier.trim()]

    /** 折叠态来源标志字符（如闲鱼→「闲」）；未知来源取展示名首字符，再不行回退「?」。 */
    fun badgeChar(context: Context, appIdentifier: String): String =
        presetBadgeChar(appIdentifier)
            ?: appName(context, appIdentifier).firstOrNull()?.toString()
            ?: "?"
}