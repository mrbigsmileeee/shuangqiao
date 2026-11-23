package com.shuangqiao.ancsdetector.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 版本信息展示的确定性测试：不联网、不读凭据，只验证格式化逻辑。 */
class VersionInfoPolicyTest {
    @Test fun normalVersionIsShownAsIs() {
        assertEquals("0.9.4", VersionInfoPolicy.displayVersion("0.9.4"))
        assertEquals("0.9.4-demo", VersionInfoPolicy.displayVersion(" 0.9.4-demo "))
    }

    @Test fun blankVersionGetsSafePlaceholder() {
        assertEquals("unknown", VersionInfoPolicy.displayVersion(null))
        assertEquals("unknown", VersionInfoPolicy.displayVersion("   "))
    }

    @Test fun offlineNoticeAlwaysPresentForDisplay() {
        assertTrue(VersionInfoPolicy.includeOfflineNotice(VersionInfoPolicy.displayVersion("0.9.4")))
        assertTrue(VersionInfoPolicy.includeOfflineNotice(VersionInfoPolicy.displayVersion(null)))
    }
}
