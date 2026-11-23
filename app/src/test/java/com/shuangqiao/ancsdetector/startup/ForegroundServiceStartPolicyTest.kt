package com.shuangqiao.ancsdetector.startup

import org.junit.Assert.assertEquals
import org.junit.Test

/** 004249 可发布阻断：FGS 无权限崩溃的调用端守卫，确定性纯策略测试。 */
class ForegroundServiceStartPolicyTest {
    @Test fun missingPermissionMustSkipForegroundServiceStart() {
        // 这是崩溃根因路径：缺权限时绝不能调用 startForegroundService。
        assertEquals(
            "missing BLUETOOTH_CONNECT must skip FGS start, avoiding the system timeout kill",
            ForegroundServiceStartPolicy.Decision.SKIP_MISSING_PERMISSION,
            ForegroundServiceStartPolicy.decide(bluetoothPermissionGranted = false),
        )
    }

    @Test fun permissionGrantedStillStarts() {
        assertEquals(
            "with permission the service must still start normally",
            ForegroundServiceStartPolicy.Decision.START,
            ForegroundServiceStartPolicy.decide(bluetoothPermissionGranted = true),
        )
    }
}
