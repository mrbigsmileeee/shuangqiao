package com.shuangqiao.ancsdetector.onboarding

import org.junit.Assert.assertEquals
import org.junit.Test

class BluetoothPermissionDispositionResolverTest {
    @Test fun `permission not applicable is granted`() = assertEquals(
        BluetoothPermissionDisposition.Granted,
        resolve(applicable = false, granted = false, requested = true, rationale = false),
    )

    @Test fun `granted permission wins over request history`() = assertEquals(
        BluetoothPermissionDisposition.Granted,
        resolve(granted = true, requested = true, rationale = false),
    )

    @Test fun `never requested permission can be requested`() = assertEquals(
        BluetoothPermissionDisposition.CanRequest,
        resolve(granted = false, requested = false, rationale = false),
    )

    @Test fun `requested permission with rationale can be requested again`() = assertEquals(
        BluetoothPermissionDisposition.CanRequest,
        resolve(granted = false, requested = true, rationale = true),
    )

    @Test fun `requested permission without rationale requires settings`() = assertEquals(
        BluetoothPermissionDisposition.MustOpenSettings,
        resolve(granted = false, requested = true, rationale = false),
    )

    @Test fun `request history distinguishes first request from permanent denial`() {
        assertEquals(BluetoothPermissionDisposition.CanRequest, resolve(requested = false, rationale = false))
        assertEquals(BluetoothPermissionDisposition.MustOpenSettings, resolve(requested = true, rationale = false))
    }

    private fun resolve(
        applicable: Boolean = true,
        granted: Boolean = false,
        requested: Boolean = false,
        rationale: Boolean = false,
    ) = BluetoothPermissionDispositionResolver.resolve(
        BluetoothPermissionFacts(applicable, granted, requested, rationale),
    )
}
