package com.shuangqiao.ancsdetector.ancs

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AncsProtocolSourceTest {
    @Test
    fun `derive source delegates to the shared title first resolver`() {
        assertEquals("豆瓣", AncsProtocol.deriveSource("com.apple.MobileSMS", " 豆瓣 "))
        assertEquals("短信", AncsProtocol.deriveSource("com.apple.MobileSMS", ""))
        assertEquals("10086", AncsProtocol.deriveSource("com.apple.MobileSMS", "10086"))
        assertEquals("微信", AncsProtocol.deriveSource("com.tencent.xin", ""))
        assertEquals("now", AncsProtocol.deriveSource("com.unknown.now", ""))
        assertEquals("其他", AncsProtocol.deriveSource("", ""))
    }

    @Test
    fun `known identifiers and labels remain available from one protocol definition`() {
        assertEquals("com.tencent.xin", AncsProtocol.WECHAT_APP_IDENTIFIER)
        assertEquals("com.tencent.mqq", AncsProtocol.QQ_APP_IDENTIFIER)
        assertEquals("短信", AncsProtocol.APP_LABELS[AncsProtocol.MOBILE_SMS_APP_IDENTIFIER])
        assertEquals("微信", AncsProtocol.APP_LABELS[AncsProtocol.WECHAT_APP_IDENTIFIER])
        assertEquals("QQ", AncsProtocol.APP_LABELS[AncsProtocol.QQ_APP_IDENTIFIER])
        assertTrue(AncsProtocol.TRACKED_APP_IDENTIFIERS.containsAll(AncsProtocol.APP_LABELS.keys))
    }
}
