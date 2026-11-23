package com.shuangqiao.ancsdetector.bluetooth

import java.util.concurrent.locks.ReentrantLock

/**
 * 一次会话专属的**共享可变状态**：`notificationSource` / `dataSource` / `controlPoint` /
 * `subscriptionPlan`（即由 GATT 回调写入、又会被其它路径读取的那几个字段）。
 *
 * 为什么需要（复审第三轮提出）：
 * [GattSessionRegistry] 的快照只能挡住「**到达时**已经过期」的回调。但它挡不住这样一种交错——
 * 1. 旧回调先 `snapshotFor(gatt)?.id` 拿到旧会话号，通过入口检查；
 * 2. 它在写共享状态之前被挂起；
 * 3. 旧会话被撤销、新会话建立并写好自己的特征值；
 * 4. 旧回调恢复，继续把 `notificationSource` 等写进**共享字段**。
 * 仓库可以丢弃带旧号的**状态事件**，但删不掉这条回调已经在传输层留下的共享状态副作用。
 *
 * 修法：把这几个字段集中到一个对象里，**只有 `writeIfCurrent`/`readIfCurrent` 校验通过
 * （gatt 仍是当前会话、且号一致）时才允许读写**。旧会话的迟到回调即使手里握着旧号，
 * 也会因为校验失败被拒绝，从而不会污染新会话的状态。
 *
 * 纯 Kotlin（对 gatt 用泛型 `T`），所以这种交错可以在 JVM 里用受控线程直接复现并验证。
 */
internal class SessionScopedState<T : Any> {

    /**
     * 当前会话的状态容器。只在 [open] 之后、`close` 之前非 null。
     * 字段用 `Any?` 是为了让本类保持纯 Kotlin、可在 JVM 单测里脱离 Android 验证；
     * 生产侧按真实类型强转（`BluetoothGattCharacteristic` / `AncsSubscriptionPlan`）。
     */
    data class Payload(
        var notificationSource: Any? = null,
        var dataSource: Any? = null,
        var controlPoint: Any? = null,
        var subscriptionPlan: Any? = null,
    )

    private val lock = ReentrantLock()

    @Volatile
    private var payload: Payload? = null
    private var boundGatt: T? = null
    private var boundId: Long = -1L

    private fun <R> locked(block: () -> R): R {
        lock.lock()
        return try {
            block()
        } finally {
            lock.unlock()
        }
    }

    /** 开新会话：绑定 gatt 与号，并新建一个空状态。必须与 [GattSessionRegistry] 的登记在同一把锁内完成。 */
    fun open(gatt: T, id: Long) = locked {
        payload = Payload()
        boundGatt = gatt
        boundId = id
    }

    /** 撤会话：清空状态，让所有后续读写都因校验失败而被拒绝。 */
    fun close() = locked {
        payload = null
        boundGatt = null
        boundId = -1L
    }

    /** 是否仍属当前会话（gatt 一致 + 号一致 + 状态还在）。用于延迟投递（如 setReady）前的复核。 */
    fun isCurrent(gatt: T, id: Long): Boolean = locked {
        boundGatt === gatt && boundId == id && payload != null
    }

    /**
     * 仍属当前会话才读取；否则返回 null。
     * 读也走同一校验，避免读到已不属于当前会话的残留状态。
     */
    fun <R> readIfCurrent(gatt: T, id: Long, block: (Payload) -> R): R? = locked {
        if (boundGatt !== gatt || boundId != id || payload == null) return@locked null
        block(payload!!)
    }

    /**
     * 仍属当前会话才写入；返回 `false` 表示这条回调已经不是当前会话，调用方应**丢弃**这次写入。
     */
    fun <R> writeIfCurrent(gatt: T, id: Long, block: (Payload) -> R): Boolean = locked {
        if (boundGatt !== gatt || boundId != id || payload == null) return@locked false
        block(payload!!)
        true
    }
}
