package com.shuangqiao.ancsdetector.bluetooth

import com.shuangqiao.ancsdetector.ancs.AncsProtocol
import com.shuangqiao.ancsdetector.ancs.DataSourceReassembler
import com.shuangqiao.ancsdetector.ancs.GetNotificationAttributesCommand
import com.shuangqiao.ancsdetector.ancs.NotificationSourceEvent
import com.shuangqiao.ancsdetector.ancs.OtpExtractor
import com.shuangqiao.ancsdetector.ancs.ResolvedAncsNotification

/**
 * Coordinates fetching notification attributes over ANCS.
 *
 * Responsibilities (per the P1 contract and review rework 060558 A–E):
 *  - Queue incoming Notification Source events, at most [AncsProtocol.REQUEST_QUEUE_CAPACITY] (contract #6);
 *    when full, drop the oldest pending item and keep the latest (rewrite E).
 *  - Keep only a single request in flight at a time (contract #5).
 *  - De-duplicate only against queued/in-flight UIDs (rewrite E — the permanent session "seen" set is removed).
 *  - Skip `pre-existing` history replays (contract #8).
 *  - Cancel or void a UID when its `Removed` event arrives (contract #7): a Removed hitting the
 *    in-flight request only marks it void and is advanced only when the response is consumed or the
 *    timeout fires (rewrite B).
 *  - Reassemble arbitrarily fragmented Data Source responses with UTF-8 safe decoding (contract #3)
 *    inside an [AncsProtocol.DATA_SOURCE_BUFFER_CAPACITY] byte buffer (contract #4); a response is
 *    Complete only once all four requested attributes are present (rewrite A).
 *  - Wait for the Control Point write callback before tracking the in-flight request, with up to
 *    [MAX_WRITE_ATTEMPTS] attempts; give up and rebuild the session on persistent failure (rewrite D).
 *  - On timeout, truly rebuild the ANCS session (close + reconnect) instead of pumping on the same
 *    GATT, so stale fragments cannot pollute the next request (contract #9, rewrite C).
 *  - Only act on [AncsProtocol.MOBILE_SMS_APP_IDENTIFIER], extracting the OTP in memory (contract #10/#11).
 *
 * Threading: every public method must be called from a single serialized thread (the client routes
 * all calls through a main-thread Handler). The class itself performs no synchronization.
 *
 * @param sender writes the Get Notification Attributes command to the Control Point asynchronously.
 * @param timeoutScheduler schedules the in-flight abandonment timer.
 * @param onResolved invoked with an in-memory [ResolvedAncsNotification] for acted-upon apps.
 * @param onSessionRebuildNeeded invoked when the session must be torn down and re-established.
 */
class AncsAttributeFetcher(
    private val sender: ControlPointSender,
    private val timeoutScheduler: TimeoutScheduler,
    private val onResolved: (ResolvedAncsNotification) -> Unit,
    private val onSessionRebuildNeeded: () -> Unit = {},
) {
    private val queue = ArrayDeque<Long>()
    private var inFlightUid: Long? = null
    private var pendingUid: Long? = null   // awaiting Control Point write acknowledgement
    private var voidedInFlight = false     // Removed hit the in-flight request
    private var dirty = false              // Modified arrived while the request was in flight
    private var writeAttempts = 0
    private var timeoutHandle: TimeoutHandle? = null
    private val reassembler = DataSourceReassembler()
    private var ready = false
    private var sessionId = 0L

    private val MAX_WRITE_ATTEMPTS = 2

    fun setReady(ready: Boolean) {
        this.ready = ready
        if (!ready) {
            // Session torn down: drop everything in flight so a later reconnect starts clean.
            teardownSession()
        } else {
            sessionId++   // new session; stale callbacks/fragments from the old one are ignored
            pump()
        }
    }

    fun onNotification(event: NotificationSourceEvent) {
        if (!ready) return
        when (event.eventId) {
            AncsProtocol.EVENT_ID_REMOVED -> voidUid(event.notificationUid)
            AncsProtocol.EVENT_ID_ADDED -> {
                if (event.isPreExisting) return // skip history replays (contract #8)
                enqueue(event.notificationUid)
            }
            AncsProtocol.EVENT_ID_MODIFIED -> {
                if (event.isPreExisting) return
                if (event.notificationUid == currentUid) {
                    // Modified for the request currently being fetched (including the pending-write
                    // phase): re-fetch once it completes (issue #2).
                    dirty = true
                } else {
                    enqueue(event.notificationUid)
                }
            }
        }
    }

    /**
     * The UID currently being processed: either the one whose Data Source response is awaited
     * ([inFlightUid]) or the one whose Control Point write acknowledgement is still pending
     * ([pendingUid]). Both phases are "the current request" and must be covered by Removed/Modified
     * handling (issue #2).
     */
    private val currentUid: Long? get() = inFlightUid ?: pendingUid

    fun onDataSourceFragment(bytes: ByteArray) {
        if (!ready) return
        when (val outcome = reassembler.append(bytes)) {
            is DataSourceReassembler.Outcome.Complete -> {
                handleResponse(outcome.response)
                // Always clear the buffer after a complete response, even a stray one that did not
                // match the in-flight UID, so a late fragment cannot be concatenated onto a stale
                // buffer and corrupt the next parse (contract #3).
                reassembler.reset()
            }
            is DataSourceReassembler.Outcome.Incomplete -> Unit
            // Overflow / Malformed: the in-flight response is unrecoverable, and stale Data Source
            // fragments may still arrive on the current GATT and pollute the next request. Rebuild
            // the whole session (teardown + onSessionRebuildNeeded) rather than pumping on the same
            // GATT (issue #6, contract #9).
            is DataSourceReassembler.Outcome.Overflow -> abandonSession()
            is DataSourceReassembler.Outcome.Malformed -> abandonSession()
        }
    }

    private fun onWriteResult(uid: Long, sid: Long, success: Boolean) {
        if (sid != sessionId) return            // stale session
        if (pendingUid != uid) return           // superseded or cleared
        if (success) {
            pendingUid = null
            inFlightUid = uid
            writeAttempts = 0
            timeoutHandle = timeoutScheduler.schedule(AncsProtocol.IN_FLIGHT_TIMEOUT_MILLIS) { onTimeout() }
        } else {
            onWriteFailure(uid, sid)
        }
    }

    private fun onWriteFailure(uid: Long, sid: Long) {
        writeAttempts++
        if (writeAttempts >= MAX_WRITE_ATTEMPTS) {
            // Persistent write failure: give up on this request and rebuild the session.
            pendingUid = null
            writeAttempts = 0
            abandonSession()
        } else {
            sendCommand(uid, sid)
        }
    }

    private fun enqueue(uid: Long) {
        if (uid == currentUid) return
        if (queue.contains(uid)) return
        if (queue.size >= AncsProtocol.REQUEST_QUEUE_CAPACITY) {
            queue.removeFirst()   // drop oldest pending, keep the latest (rewrite E)
        }
        queue += uid
        pump()
    }

    private fun voidUid(uid: Long) {
        queue.remove(uid)
        if (currentUid == uid) {
            // Removed hit the current request (in flight or pending write): mark void, do NOT pump
            // immediately (rewrite B). The response, once consumed (or the timeout), advances the
            // queue. Covers the pending-write phase too (issue #2).
            voidedInFlight = true
        }
    }

    private fun pump() {
        if (!ready || inFlightUid != null || pendingUid != null) return
        val uid = queue.removeFirstOrNull() ?: return
        pendingUid = uid
        writeAttempts = 0
        sendCommand(uid, sessionId)
    }

    private fun sendCommand(uid: Long, sid: Long) {
        val command = GetNotificationAttributesCommand.build(uid)
        sender.send(command) { success -> onWriteResult(uid, sid, success) }
    }

    private fun onTimeout() {
        timeoutHandle = null
        // Contract #9: rebuild the session so stale fragments cannot pollute the next request.
        abandonSession()
    }

    /** Tears the session down completely (used on setReady(false) and before a rebuild). */
    private fun teardownSession() {
        timeoutHandle?.cancel()
        timeoutHandle = null
        inFlightUid = null
        pendingUid = null
        voidedInFlight = false
        dirty = false
        writeAttempts = 0
        queue.clear()
        reassembler.reset()
    }

    /** Rebuilds the session: the transport closes and reconnects, then setReady(true) resumes. */
    private fun abandonSession() {
        teardownSession()
        onSessionRebuildNeeded()
        // Do NOT pump here; pump only after the new Ready (rewrite C).
    }

    private fun handleResponse(response: com.shuangqiao.ancsdetector.ancs.DataSourceResponse) {
        val current = inFlightUid ?: return   // no in-flight: ignore late/stray (rewrite B)
        if (current != response.notificationUid) {
            // UID mismatch: a late response for a different request must NOT cancel the current
            // timeout or in-flight (rewrite B). Ignore it entirely.
            return
        }
        timeoutHandle?.cancel()
        timeoutHandle = null
        inFlightUid = null
        val wasVoided = voidedInFlight
        voidedInFlight = false

        if (wasVoided) {
            // Removed cancelled this one (contract #7); drop the body and advance. Also clear the
            // dirty flag: a Modified-then-Removed sequence must not cause the next UID to be
            // re-fetched (issue #4).
            dirty = false
            pump()
            return
        }

        val appId = response.appIdentifier()
        if (appId == AncsProtocol.MOBILE_SMS_APP_IDENTIFIER) {
            val title = response.stringOf(AncsProtocol.ATTR_TITLE).orEmpty()
            val subtitle = response.stringOf(AncsProtocol.ATTR_SUBTITLE).orEmpty()
            val message = response.stringOf(AncsProtocol.ATTR_MESSAGE).orEmpty()
            val otp = OtpExtractor.extract(message)
                ?: OtpExtractor.extract(subtitle)
                ?: OtpExtractor.extract(title)
            onResolved(
                ResolvedAncsNotification(
                    notificationUid = response.notificationUid,
                    appIdentifier = appId,
                    title = title,
                    subtitle = subtitle,
                    message = message,
                    otp = otp,
                ),
            )
        }

        if (dirty) {
            dirty = false
            enqueue(response.notificationUid)   // Modified arrived while in flight: re-fetch
        }
        pump()
    }
}
