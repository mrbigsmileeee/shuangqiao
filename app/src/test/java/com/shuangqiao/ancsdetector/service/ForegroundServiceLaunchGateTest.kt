package com.shuangqiao.ancsdetector.service

import org.junit.Assert.*
import org.junit.Test

class ForegroundServiceLaunchGateTest {
    @Test fun deniedPermissionDoesNotStartService() {
        var denied = 0
        var started = 0
        val result = ForegroundServiceLaunchGate.launch(false, { denied++ }, { started++ })
        assertTrue(result.exceptionOrNull() is ForegroundServiceLaunchGate.MissingBluetoothPermission)
        assertEquals(1, denied)
        assertEquals(0, started)
    }
    @Test fun grantedPermissionStartsServiceExactlyOnce() {
        var denied = 0
        var started = 0
        val result = ForegroundServiceLaunchGate.launch(true, { denied++ }, { started++ })
        assertTrue(result.isSuccess)
        assertEquals(0, denied)
        assertEquals(1, started)
    }
    @Test fun launchExceptionIsNotReportedAsSuccessfulStart() {
        var denied = 0
        val result = ForegroundServiceLaunchGate.launch(true, { denied++ }, { throw SecurityException("synthetic") })
        assertTrue(result.exceptionOrNull() is SecurityException)
        assertFalse(result.exceptionOrNull() is ForegroundServiceLaunchGate.MissingBluetoothPermission)
        assertEquals(0, denied)
    }
}
