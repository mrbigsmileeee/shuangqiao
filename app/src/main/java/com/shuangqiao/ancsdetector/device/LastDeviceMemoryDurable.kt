package com.shuangqiao.ancsdetector.device

import java.util.concurrent.ConcurrentHashMap

/**
 * 004249: process-wide, backend-scoped durability receipts for the last-device memory.
 *
 * Keyed by [StringPreferences.storageIdentity] so that ALL store wrappers over the same
 * underlying storage share one durability view. A failed save (commit=false) records false;
 * a NEW [PreferencesLastDeviceStore] instance over the same backend must then still see false,
 * otherwise an unconfirmed in-memory B would pose as a durable supersede of A and A could
 * resurrect after a rebuild.
 *
 * SCOPE: in-process only. A genuine process restart clears this map; on restart the store
 * re-reads from disk, so an unconfirmed memory value is not present (disk still holds A).
 * This registry is NOT a cross-process guarantee and must not be advertised as one.
 */
object LastDeviceMemoryDurable {
    private val receipts = ConcurrentHashMap<Any, Boolean>()

    fun mark(identity: Any, durable: Boolean) {
        receipts[identity] = durable
    }

    /** Unknown (never written in this process) is treated as NOT durable: fail-closed. */
    fun isDurable(identity: Any): Boolean = receipts[identity] == true
}
