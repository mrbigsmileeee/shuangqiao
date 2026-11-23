package com.shuangqiao.ancsdetector.ui

import com.shuangqiao.ancsdetector.history.HistorySourceResolver
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 「来自 XXX」来源展示名的纯逻辑单测（不依赖 Android Context）。
 *
 * 覆盖用户报告里点名的场景（闲鱼、QQ邮箱）以及其它常见 iOS 侧 App，
 * 并验证未知来源回落到包名末段、以及前后空白被忽略。
 */
class SourceLabelsTest {

    @Test
    fun `resolves idlefish and qq mail named by the user`() {
        assertEquals("闲鱼", SourceLabels.rawAppName("com.taobao.idlefish"))
        assertEquals("QQ邮箱", SourceLabels.rawAppName("com.tencent.mail"))
    }

    @Test
    fun `resolves the real ios bundle ids reported from a device`() {
        // 真机 ANCS 实际下发的包名与历史假设不同，必须也能解析到中文名而非原始 id
        assertEquals("闲鱼", SourceLabels.rawAppName("com.taobao.fleamarket"))
        assertEquals("QQ邮箱", SourceLabels.rawAppName("com.tencent.qqmail"))
    }

    @Test
    fun `badge chars stay distinct for qq mail versus qq`() {
        // 折叠态单字标志：QQ邮箱=邮，QQ=Q，不能撞成同一个字母
        assertEquals("邮", SourceLabels.presetBadgeChar("com.tencent.qqmail"))
        assertEquals("Q", SourceLabels.presetBadgeChar(HistorySourceResolver.QQ_APP_IDENTIFIER))
        assertEquals("闲", SourceLabels.presetBadgeChar("com.taobao.fleamarket"))
    }

    @Test
    fun `resolves built-in preset identifiers from the display map`() {
        assertEquals("短信", SourceLabels.rawAppName(HistorySourceResolver.MOBILE_SMS_APP_IDENTIFIER))
        assertEquals("QQ", SourceLabels.rawAppName(HistorySourceResolver.QQ_APP_IDENTIFIER))
        assertEquals("微信", SourceLabels.rawAppName(HistorySourceResolver.WECHAT_APP_IDENTIFIER))
    }

    @Test
    fun `resolves other common ios apps`() {
        assertEquals("抖音", SourceLabels.rawAppName("com.ss.iphone.ugc.Aweme"))
        assertEquals("支付宝", SourceLabels.rawAppName("com.alipay.iphoneclient"))
        assertEquals("淘宝", SourceLabels.rawAppName("com.taobao.taobao4iphone"))
        assertEquals("微博", SourceLabels.rawAppName("com.sina.weibo"))
        assertEquals("哔哩哔哩", SourceLabels.rawAppName("tv.danmaku.bili"))
    }

    @Test
    fun `unknown identifier falls back to the last package segment`() {
        assertEquals("unknown", SourceLabels.rawAppName("com.example.unknown"))
    }

    @Test
    fun `surrounding whitespace is ignored`() {
        assertEquals("闲鱼", SourceLabels.rawAppName("  com.taobao.idlefish  "))
    }
}
