package com.shuangqiao.ancsdetector.ui
import org.junit.Assert.*
import org.junit.Test
class DeviceSelectionPlanTest {
    @Test fun `validated target disconnects old session before preparing new one`() {
        val events=mutableListOf<String>()
        val result=DeviceSelectionPlan.execute(
            resolveTarget={events+="validate";"new-device"},
            disconnectCurrent={events+="disconnect"},
            prepareTarget={events+="prepare:$it"},
        )
        assertTrue(result.isSuccess)
        assertEquals(listOf("validate","disconnect","prepare:new-device"),events)
    }
    @Test fun `invalid or no longer paired target leaves current session alone`() {
        val events=mutableListOf<String>()
        val result=DeviceSelectionPlan.execute<String>(
            resolveTarget={error("no longer paired")},
            disconnectCurrent={events+="disconnect"}, prepareTarget={events+="prepare"},
        )
        assertTrue(result.isFailure); assertTrue(events.isEmpty())
    }
    @Test fun `prepare failure is returned so service is not started with fake success`() {
        var started=false
        DeviceSelectionPlan.execute(resolveTarget={"target"},disconnectCurrent={},prepareTarget={error("cannot prepare")})
            .onSuccess { started=true }
        assertFalse(started)
    }
}
