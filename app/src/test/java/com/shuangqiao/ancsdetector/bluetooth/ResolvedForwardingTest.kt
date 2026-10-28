package com.shuangqiao.ancsdetector.bluetooth

import com.shuangqiao.ancsdetector.ancs.ResolvedAncsNotification
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ResolvedForwardingTest {
    private class FakeTransport : AncsTransport {
        private var listener: (AncsTransportEvent) -> Unit = {}
        override fun setEventListener(listener: (AncsTransportEvent) -> Unit) {
            this.listener = listener
        }

        override fun connect(deviceAddress: String): Result<Unit> = Result.success(Unit)
        override fun close() {}
        fun emit(event: AncsTransportEvent) = listener(event)
    }

    private class FakeRetryScheduler : RetryScheduler {
        override fun schedule(delayMillis: Long, action: () -> Unit): RetryHandle =
            object : RetryHandle {
                override fun cancel() {}
            }
    }

    @Test
    fun `repository forwards resolved notifications without logging their content`() = runBlocking {
        val transport = FakeTransport()
        val repository = ConnectionRepository(transport, ReconnectBackoff(), FakeRetryScheduler())

        val resolved = ResolvedAncsNotification(42, "com.apple.MobileSMS", "t", "s", "code 123456", "123456")

        val received = withTimeout(10_000) {
            val deferred = async(start = CoroutineStart.UNDISPATCHED) {
                repository.resolvedNotifications.first()
            }
            transport.emit(AncsTransportEvent.NotificationAttributesResolved(resolved))
            deferred.await()
        }
        assertEquals(resolved, received)
        // The resolved content must not appear in the sanitized log stream.
        assertTrue(repository.logs.value.none { it.message.contains("123456") })
    }
}
