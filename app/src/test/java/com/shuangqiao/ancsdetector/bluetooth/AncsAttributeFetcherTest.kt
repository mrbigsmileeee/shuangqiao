package com.shuangqiao.ancsdetector.bluetooth

import com.shuangqiao.ancsdetector.ancs.AncsProtocol
import com.shuangqiao.ancsdetector.ancs.NotificationSourceEvent
import com.shuangqiao.ancsdetector.ancs.ResolvedAncsNotification
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AncsAttributeFetcherTest {
    private val smsApp = AncsProtocol.MOBILE_SMS_APP_IDENTIFIER

    private fun event(eventId: Int, uid: Long, preExisting: Boolean = false): NotificationSourceEvent =
        NotificationSourceEvent(eventId, if (preExisting) 0x04 else 0x00, 4, 1, uid)

    private fun response(uid: Long, appId: String, message: String): ByteArray {
        val out = mutableListOf<Byte>()
        out += AncsProtocol.COMMAND_ID_GET_NOTIFICATION_ATTRIBUTES.toByte()
        out += (uid and 0xFF).toByte()
        out += ((uid ushr 8) and 0xFF).toByte()
        out += ((uid ushr 16) and 0xFF).toByte()
        out += ((uid ushr 24) and 0xFF).toByte()
        fun attr(id: Int, value: String) {
            val bytes = value.toByteArray(Charsets.UTF_8)
            out += id.toByte()
            out += (bytes.size and 0xFF).toByte()
            out += ((bytes.size ushr 8) and 0xFF).toByte()
            out += bytes.toList()
        }
        attr(AncsProtocol.ATTR_APP_IDENTIFIER, appId)
        attr(AncsProtocol.ATTR_TITLE, "")
        attr(AncsProtocol.ATTR_SUBTITLE, "")
        attr(AncsProtocol.ATTR_MESSAGE, message)
        return out.toByteArray()
    }

    /**
     * Async Control Point sender.
     *  - [autoAck] = true (default) acks each write synchronously with [autoAckResult], mimicking a
     *    healthy link so happy-path tests read like before.
     *  - [autoAck] = false captures the callback so the test can drive success/failure explicitly,
     *    which is required to exercise the retry and session-rebuild paths (rewrite D).
     */
    private class FakeSender : ControlPointSender {
        data class Record(val command: ByteArray, val callback: ControlPointWriteCallback)

        val records = mutableListOf<Record>()
        var autoAck = true
        var autoAckResult = true

        override fun send(command: ByteArray, callback: ControlPointWriteCallback) {
            val rec = Record(command.copyOf(), callback)
            records += rec
            if (autoAck) callback.onComplete(autoAckResult)
        }

        fun lastUid(): Long {
            val c = records.last().command
            return (c[1].toLong() and 0xFF) or
                ((c[2].toLong() and 0xFF) shl 8) or
                ((c[3].toLong() and 0xFF) shl 16) or
                ((c[4].toLong() and 0xFF) shl 24)
        }

        /** Acks (or fails) the most recent write. */
        fun ackLast(success: Boolean) {
            records.last().callback.onComplete(success)
        }
    }

    private class FakeTimeoutScheduler : TimeoutScheduler {
        private val tasks = mutableListOf<() -> Unit>()
        override fun schedule(delayMillis: Long, action: () -> Unit): TimeoutHandle {
            tasks += action
            return object : TimeoutHandle {
                override fun cancel() {
                    tasks.remove(action)
                }
            }
        }

        fun fireLast() {
            tasks.lastOrNull()?.invoke()
        }

        fun count(): Int = tasks.size
    }

    private class Harness {
        val sender = FakeSender()
        val scheduler = FakeTimeoutScheduler()
        val resolved = mutableListOf<ResolvedAncsNotification>()
        val rebuilds = mutableListOf<Int>()
        val fetcher = AncsAttributeFetcher(
            sender,
            scheduler,
            onResolved = { resolved += it },
            onSessionRebuildNeeded = { rebuilds += 1 },
        )
    }

    @Test
    fun `live event during subscription is queued until ready and resolved`() {
        val h = Harness()
        h.fetcher.onNotification(event(AncsProtocol.EVENT_ID_ADDED, 321))
        assertEquals(0, h.sender.records.size)
        h.fetcher.setReady(true)
        assertEquals(1, h.sender.records.size)
        assertEquals(321L, h.sender.lastUid())
        h.fetcher.onDataSourceFragment(response(321, smsApp, "code 123456"))
        assertEquals(1, h.resolved.size)
        assertEquals("123456", h.resolved.single().otp)
    }

    @Test
    fun `removed or old history during subscription is not requested`() {
        val h = Harness()
        h.fetcher.onNotification(event(AncsProtocol.EVENT_ID_ADDED, 321))
        h.fetcher.onNotification(event(AncsProtocol.EVENT_ID_REMOVED, 321))
        h.fetcher.onNotification(event(AncsProtocol.EVENT_ID_ADDED, 322, preExisting = true))
        h.fetcher.setReady(true)
        assertEquals(0, h.sender.records.size)
    }

    @Test
    fun `teardown clears events queued before ready`() {
        val h = Harness()
        h.fetcher.onNotification(event(AncsProtocol.EVENT_ID_ADDED, 321))
        h.fetcher.setReady(false)
        h.fetcher.setReady(true)
        assertEquals(0, h.sender.records.size)
    }
    @Test
    fun `same uid across sessions receives a fresh instance identity`() {
        val h = Harness()
        h.fetcher.setReady(true)
        h.fetcher.onNotification(event(AncsProtocol.EVENT_ID_ADDED, 7))
        h.fetcher.onDataSourceFragment(response(7, smsApp, "code 123456"))
        h.fetcher.setReady(false)
        h.fetcher.setReady(true)
        h.fetcher.onNotification(event(AncsProtocol.EVENT_ID_ADDED, 7))
        h.fetcher.onDataSourceFragment(response(7, smsApp, "code 654321"))
        assertEquals(2, h.resolved.size)
        assertTrue(h.resolved[0].notificationInstanceId.isNotBlank())
        assertTrue(h.resolved[0].notificationInstanceId != h.resolved[1].notificationInstanceId)
    }

    @Test
    fun `same uid after removal in one session is a new notification instance`() {
        val h = Harness()
        h.fetcher.setReady(true)
        h.fetcher.onNotification(event(AncsProtocol.EVENT_ID_ADDED, 7))
        h.fetcher.onDataSourceFragment(response(7, smsApp, "code 123456"))
        h.fetcher.onNotification(event(AncsProtocol.EVENT_ID_REMOVED, 7))
        h.fetcher.onNotification(event(AncsProtocol.EVENT_ID_ADDED, 7))
        h.fetcher.onDataSourceFragment(response(7, smsApp, "code 654321"))
        assertEquals(2, h.resolved.size)
        assertTrue(h.resolved[0].notificationInstanceId != h.resolved[1].notificationInstanceId)
    }

    @Test
    fun `removed in-flight uid can be readded without dropping the new notification`() {
        val h = Harness()
        h.fetcher.setReady(true)
        h.fetcher.onNotification(event(AncsProtocol.EVENT_ID_ADDED, 7))
        h.fetcher.onNotification(event(AncsProtocol.EVENT_ID_REMOVED, 7))
        h.fetcher.onNotification(event(AncsProtocol.EVENT_ID_ADDED, 7))
        h.fetcher.onDataSourceFragment(response(7, smsApp, "code 123456"))
        assertEquals(0, h.resolved.size)
        assertEquals(2, h.sender.records.size)
        h.fetcher.onDataSourceFragment(response(7, smsApp, "code 654321"))
        assertEquals(1, h.resolved.size)
        assertEquals("654321", h.resolved.single().otp)
    }
    @Test
    fun `timed out removed uid is not reused on the same poisoned session`() {
        val h = Harness()
        h.fetcher.setReady(true)
        h.fetcher.onNotification(event(AncsProtocol.EVENT_ID_ADDED, 7))
        h.fetcher.onNotification(event(AncsProtocol.EVENT_ID_REMOVED, 7))
        h.fetcher.onNotification(event(AncsProtocol.EVENT_ID_ADDED, 7))
        assertEquals(1, h.sender.records.size)
        h.scheduler.fireLast()
        assertEquals(1, h.rebuilds.size)
        assertEquals(1, h.sender.records.size)
        // Old fragments and new events cannot be processed until the replacement session is ready.
        h.fetcher.onDataSourceFragment(response(7, smsApp, "code 123456"))
        h.fetcher.onNotification(event(AncsProtocol.EVENT_ID_ADDED, 8))
        assertEquals(0, h.resolved.size)
        assertEquals(1, h.sender.records.size)
    }
    @Test
    fun `keeps a single request in flight and sends the next only after a response`() {
        val h = Harness()
        h.fetcher.setReady(true)
        h.fetcher.onNotification(event(AncsProtocol.EVENT_ID_ADDED, 1))
        h.fetcher.onNotification(event(AncsProtocol.EVENT_ID_ADDED, 2))

        assertEquals(1, h.sender.records.size)
        assertEquals(1, h.sender.lastUid())

        h.fetcher.onDataSourceFragment(response(1, smsApp, "code 123456"))

        assertEquals(1, h.resolved.size)
        assertEquals("123456", h.resolved[0].otp)
        assertEquals(2, h.sender.records.size)
        assertEquals(2, h.sender.lastUid())
    }

    @Test
    fun `deduplicates the same notification uid within the session`() {
        val h = Harness()
        h.fetcher.setReady(true)
        h.fetcher.onNotification(event(AncsProtocol.EVENT_ID_ADDED, 1))
        h.fetcher.onNotification(event(AncsProtocol.EVENT_ID_ADDED, 1))

        assertEquals(1, h.sender.records.size)
    }

    @Test
    fun `skips pre existing history replay events`() {
        val h = Harness()
        h.fetcher.setReady(true)
        h.fetcher.onNotification(event(AncsProtocol.EVENT_ID_ADDED, 1, preExisting = true))

        assertEquals(0, h.sender.records.size)
    }

    @Test
    fun `removed event cancels a queued uid`() {
        val h = Harness()
        h.fetcher.setReady(true)
        h.fetcher.onNotification(event(AncsProtocol.EVENT_ID_ADDED, 1))
        h.fetcher.onNotification(event(AncsProtocol.EVENT_ID_ADDED, 2))
        assertEquals(1, h.sender.records.size) // uid1 in flight, uid2 queued

        h.fetcher.onNotification(event(AncsProtocol.EVENT_ID_REMOVED, 2))
        h.fetcher.onDataSourceFragment(response(1, smsApp, "code 123456"))

        assertEquals(1, h.resolved.size)
        assertEquals(1, h.sender.records.size) // uid2 removed, nothing else sent
    }

    @Test
    fun `removed event voids the in flight request and ignores a stale response`() {
        val h = Harness()
        h.fetcher.setReady(true)
        h.fetcher.onNotification(event(AncsProtocol.EVENT_ID_ADDED, 1))
        assertEquals(1, h.sender.records.size)

        h.fetcher.onNotification(event(AncsProtocol.EVENT_ID_REMOVED, 1))
        h.fetcher.onDataSourceFragment(response(1, smsApp, "code 999999"))

        assertEquals(0, h.resolved.size)
    }

    @Test
    fun `timeout with a non empty queue skips the timed out uid and pumps the next`() {
        val h = Harness()
        h.fetcher.setReady(true)
        h.fetcher.onNotification(event(AncsProtocol.EVENT_ID_ADDED, 1))
        h.fetcher.onNotification(event(AncsProtocol.EVENT_ID_ADDED, 2))
        assertEquals(1, h.sender.records.size) // uid1 in flight, uid2 queued

        h.scheduler.fireLast() // in-flight timeout fires

        // Narrowed blast radius: the queue survives; uid1 is skipped and uid2 is pumped.
        assertEquals(0, h.rebuilds.size)
        assertEquals(2, h.sender.records.size)
        assertEquals(2, h.sender.lastUid())
        assertEquals(0, h.resolved.size)

        // The next UID is fetchable and resolves on the same session.
        h.fetcher.onDataSourceFragment(response(2, smsApp, "code 654321"))
        assertEquals(1, h.resolved.size)
        assertEquals(2L, h.resolved[0].notificationUid)
        assertEquals("654321", h.resolved[0].otp)
    }

    @Test
    fun `timeout with an empty queue still triggers session rebuild`() {
        val h = Harness()
        h.fetcher.setReady(true)
        h.fetcher.onNotification(event(AncsProtocol.EVENT_ID_ADDED, 1))
        assertEquals(1, h.sender.records.size) // uid1 in flight, queue now empty

        h.scheduler.fireLast() // in-flight timeout fires

        // Nothing left to salvage: the stall likely means the whole link is dead, rebuild.
        assertEquals(1, h.rebuilds.size)
        assertEquals(1, h.sender.records.size)
        assertEquals(0, h.resolved.size)
    }

    @Test
    fun `timeout clears a stale dirty flag so the next uid is not re fetched`() {
        val h = Harness()
        h.fetcher.setReady(true)
        h.fetcher.onNotification(event(AncsProtocol.EVENT_ID_ADDED, 1))
        h.fetcher.onNotification(event(AncsProtocol.EVENT_ID_MODIFIED, 1)) // dirty while in flight
        h.fetcher.onNotification(event(AncsProtocol.EVENT_ID_ADDED, 2))
        assertEquals(1, h.sender.records.size) // uid1 in flight, uid2 queued

        h.scheduler.fireLast() // timeout skips uid1 and must not leak dirty onto uid2

        assertEquals(2, h.sender.records.size)
        assertEquals(2, h.sender.lastUid()) // uid2 pumped without a stale re-fetch of uid1
        assertEquals(0, h.rebuilds.size)

        h.fetcher.onDataSourceFragment(response(2, smsApp, "code 654321"))
        assertEquals(1, h.resolved.size)
        assertEquals(2, h.sender.records.size) // uid2 fetched exactly once
    }

    @Test
    fun `resolves unknown apps so every real time notification can enter history`() {
        val h = Harness()
        h.fetcher.setReady(true)
        h.fetcher.onNotification(event(AncsProtocol.EVENT_ID_ADDED, 1))
        h.fetcher.onDataSourceFragment(response(1, "com.douban.frodo", "code 123456"))

        assertEquals(1, h.resolved.size)
        assertEquals("com.douban.frodo", h.resolved.single().appIdentifier)
        assertEquals("123456", h.resolved.single().otp)
        assertEquals(1, h.sender.records.size)
    }

    @Test
    fun `resolves ordinary sms even when no otp is extracted`() {
        val h = Harness()
        h.fetcher.setReady(true)
        h.fetcher.onNotification(event(AncsProtocol.EVENT_ID_ADDED, 2))
        h.fetcher.onDataSourceFragment(response(2, smsApp, "这是一条普通短信"))

        assertEquals(1, h.resolved.size)
        assertEquals(smsApp, h.resolved.single().appIdentifier)
        assertEquals(null, h.resolved.single().otp)
    }

    @Test
    fun `extracts otp from sms message body`() {
        val h = Harness()
        h.fetcher.setReady(true)
        h.fetcher.onNotification(event(AncsProtocol.EVENT_ID_ADDED, 5))
        h.fetcher.onDataSourceFragment(response(5, smsApp, "您的验证码是 654321，请勿泄露"))

        assertEquals(1, h.resolved.size)
        assertEquals("654321", h.resolved[0].otp)
        assertEquals(smsApp, h.resolved[0].appIdentifier)
    }

    @Test
    fun `drops oldest pending when queue exceeds capacity`() {
        val h = Harness()
        h.fetcher.setReady(true)
        // uid0 goes in flight; 1..80 enqueued. Capacity 64 -> queue keeps uids 17..80, drops 1..16.
        for (uid in 0..80) {
            h.fetcher.onNotification(event(AncsProtocol.EVENT_ID_ADDED, uid.toLong()))
        }
        // Deliver responses for every uid; only requested ones resolve (strays ignored).
        for (uid in 0..80) {
            h.fetcher.onDataSourceFragment(response(uid.toLong(), smsApp, "code $uid"))
        }

        // Resolved: uid0 + uids 17..80 = 65. uids 1..16 were dropped (never requested).
        assertEquals(65, h.resolved.size)
        val resolvedUids = h.resolved.map { it.notificationUid }.toSet()
        for (dropped in 1..16) {
            assertFalse("uid $dropped should have been dropped", dropped.toLong() in resolvedUids)
        }
        for (kept in 17..80) {
            assertTrue("uid $kept should be kept", kept.toLong() in resolvedUids)
        }
        assertEquals(0L, h.resolved[0].notificationUid)
    }

    // ---- Rewrite D: Control Point async write failure / retry / rebuild ----

    @Test
    fun `retries a failed control point write then proceeds on success`() {
        val h = Harness()
        h.sender.autoAck = false
        h.fetcher.setReady(true)
        h.fetcher.onNotification(event(AncsProtocol.EVENT_ID_ADDED, 1))
        assertEquals(1, h.sender.records.size) // command sent, awaiting ack

        h.sender.ackLast(false) // first attempt fails -> retry
        assertEquals(2, h.sender.records.size)
        assertEquals(0, h.rebuilds.size)

        h.sender.ackLast(true) // second attempt succeeds -> in flight
        assertEquals(0, h.rebuilds.size)
        h.fetcher.onDataSourceFragment(response(1, smsApp, "code 123456"))
        assertEquals(1, h.resolved.size)
        assertEquals("123456", h.resolved[0].otp)
    }

    @Test
    fun `rebuilds session after persistent control point write failure`() {
        val h = Harness()
        h.sender.autoAck = false
        h.fetcher.setReady(true)
        h.fetcher.onNotification(event(AncsProtocol.EVENT_ID_ADDED, 1))
        h.sender.ackLast(false) // fail 1 -> retry
        assertEquals(2, h.sender.records.size)
        assertEquals(0, h.rebuilds.size)

        h.sender.ackLast(false) // fail 2 -> rebuild
        assertEquals(1, h.rebuilds.size)
        assertEquals(2, h.sender.records.size) // no further command sent
    }

    // ---- Rewrite B: Removed / late / dirty edge cases ----

    @Test
    fun `ignores a late response for a different uid without cancelling current in flight`() {
        val h = Harness()
        h.fetcher.setReady(true)
        h.fetcher.onNotification(event(AncsProtocol.EVENT_ID_ADDED, 1)) // in flight uid1
        h.fetcher.onNotification(event(AncsProtocol.EVENT_ID_ADDED, 2)) // queued uid2
        h.fetcher.onDataSourceFragment(response(2, smsApp, "code 654321")) // stray for queued uid

        assertEquals(0, h.resolved.size)
        assertEquals(1, h.sender.records.size) // uid2 not yet sent

        h.fetcher.onDataSourceFragment(response(1, smsApp, "code 123456")) // real uid1 response
        assertEquals(1, h.resolved.size)
        assertEquals("123456", h.resolved[0].otp)
        assertEquals(2, h.sender.records.size) // now uid2 sent
    }

    @Test
    fun `modified while in flight re fetches the same uid after completion`() {
        val h = Harness()
        h.fetcher.setReady(true)
        h.fetcher.onNotification(event(AncsProtocol.EVENT_ID_ADDED, 1)) // in flight uid1
        h.fetcher.onNotification(event(AncsProtocol.EVENT_ID_MODIFIED, 1)) // dirty flag
        h.fetcher.onDataSourceFragment(response(1, smsApp, "code 123456"))
        // First completion resolves; dirty triggers a re-fetch of the same uid.
        assertEquals(1, h.resolved.size)
        assertEquals(2, h.sender.records.size)
        h.fetcher.onDataSourceFragment(response(1, smsApp, "code 654321"))
        assertEquals(2, h.resolved.size)
        assertEquals("654321", h.resolved[1].otp)
    }

    @Test
    fun `ignores a data source fragment when nothing is in flight`() {
        val h = Harness()
        h.fetcher.setReady(true)
        // No notification enqueued: a stray fragment must not resolve or send anything.
        h.fetcher.onDataSourceFragment(response(1, smsApp, "code 123456"))
        assertEquals(0, h.resolved.size)
        assertEquals(0, h.sender.records.size)
    }

    // ---- Issue #2: the pending-write phase is part of "the current request" ----

    @Test
    fun `duplicate added while the control point write is pending is deduplicated`() {
        val h = Harness()
        h.sender.autoAck = false
        h.fetcher.setReady(true)
        h.fetcher.onNotification(event(AncsProtocol.EVENT_ID_ADDED, 1))
        assertEquals(1, h.sender.records.size) // command sent, awaiting write ack (pendingUid set)

        // A repeat Added for the same uid while the write is still pending must not queue a second
        // request (currentUid now covers the pending phase).
        h.fetcher.onNotification(event(AncsProtocol.EVENT_ID_ADDED, 1))
        assertEquals(1, h.sender.records.size)
    }

    @Test
    fun `removed while the control point write is pending voids the request`() {
        val h = Harness()
        h.sender.autoAck = false
        h.fetcher.setReady(true)
        h.fetcher.onNotification(event(AncsProtocol.EVENT_ID_ADDED, 1))
        assertEquals(1, h.sender.records.size) // pending write

        // Removed arrives before the write is acknowledged: the pending request is voided.
        h.fetcher.onNotification(event(AncsProtocol.EVENT_ID_REMOVED, 1))
        h.sender.ackLast(true) // write acknowledged -> in flight, still voided
        h.fetcher.onDataSourceFragment(response(1, smsApp, "code 123456"))

        assertEquals(0, h.resolved.size) // voided body dropped
        assertEquals(1, h.sender.records.size) // no re-fetch
    }

    @Test
    fun `modified while the control point write is pending re fetches after completion`() {
        val h = Harness()
        h.sender.autoAck = false
        h.fetcher.setReady(true)
        h.fetcher.onNotification(event(AncsProtocol.EVENT_ID_ADDED, 1))
        h.fetcher.onNotification(event(AncsProtocol.EVENT_ID_MODIFIED, 1)) // dirty while pending
        h.sender.ackLast(true) // write acknowledged
        h.fetcher.onDataSourceFragment(response(1, smsApp, "code 123456"))
        assertEquals(1, h.resolved.size)
        assertEquals(2, h.sender.records.size) // dirty triggered a re-fetch of the same uid
        h.sender.ackLast(true) // ack the re-fetch write so the next Data Source response matches an in-flight request
        h.fetcher.onDataSourceFragment(response(1, smsApp, "code 654321"))
        assertEquals(2, h.resolved.size)
        assertEquals("654321", h.resolved[1].otp)
    }

    // ---- Issue #4: a Modified-then-Removed must not leak dirty onto the next uid ----

    @Test
    fun `dirty flag is cleared when the request is voided so the next uid is not re fetched`() {
        val h = Harness()
        h.fetcher.setReady(true)
        h.fetcher.onNotification(event(AncsProtocol.EVENT_ID_ADDED, 1))
        h.fetcher.onNotification(event(AncsProtocol.EVENT_ID_MODIFIED, 1)) // dirty
        h.fetcher.onNotification(event(AncsProtocol.EVENT_ID_REMOVED, 1)) // voided
        assertEquals(1, h.sender.records.size) // uid1 in flight

        h.fetcher.onDataSourceFragment(response(1, smsApp, "code 123456")) // voided -> dropped
        assertEquals(0, h.resolved.size)

        // Next notification must be fetched exactly once; the leaked dirty flag must not re-fetch it.
        h.fetcher.onNotification(event(AncsProtocol.EVENT_ID_ADDED, 2))
        assertEquals(2, h.sender.records.size)
        h.fetcher.onDataSourceFragment(response(2, smsApp, "code 654321"))
        assertEquals(1, h.resolved.size)
        assertEquals("654321", h.resolved[0].otp)
        assertEquals(2, h.sender.records.size) // uid2 not re-fetched
    }

    // ---- Issue #6: Overflow / Malformed rebuild the session instead of pumping on same GATT ----

    @Test
    fun `overflow triggers session rebuild instead of advancing the queue on the same gatt`() {
        val h = Harness()
        h.fetcher.setReady(true)
        h.fetcher.onNotification(event(AncsProtocol.EVENT_ID_ADDED, 1))
        h.fetcher.onNotification(event(AncsProtocol.EVENT_ID_ADDED, 2))
        assertEquals(1, h.sender.records.size) // uid1 in flight, uid2 queued

        // An oversized fragment forces Overflow; the session must rebuild, not pump uid2 here.
        h.fetcher.onDataSourceFragment(ByteArray(AncsProtocol.DATA_SOURCE_BUFFER_CAPACITY + 1))
        assertEquals(1, h.rebuilds.size)
        assertEquals(1, h.sender.records.size)
        assertEquals(0, h.resolved.size)
    }

    @Test
    fun `malformed response triggers session rebuild instead of advancing the queue on the same gatt`() {
        val h = Harness()
        h.fetcher.setReady(true)
        h.fetcher.onNotification(event(AncsProtocol.EVENT_ID_ADDED, 1))
        h.fetcher.onNotification(event(AncsProtocol.EVENT_ID_ADDED, 2))
        assertEquals(1, h.sender.records.size) // uid1 in flight, uid2 queued

        // Wrong CommandID (0x01) yields Malformed -> rebuild, not pump uid2 here.
        h.fetcher.onDataSourceFragment(byteArrayOf(0x01, 0x00, 0x00, 0x00, 0x00))
        assertEquals(1, h.rebuilds.size)
        assertEquals(1, h.sender.records.size)
        assertEquals(0, h.resolved.size)
    }
}
