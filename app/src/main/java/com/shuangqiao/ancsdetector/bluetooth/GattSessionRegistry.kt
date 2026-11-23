package com.shuangqiao.ancsdetector.bluetooth

import java.util.concurrent.locks.ReentrantLock

/**
 * 把「连接身份」绑定在具体的 GATT 实例上，并且让**会话的建立、撤销与共享状态清理**都在同一把锁内完成。
 *
 * ### 一、为什么不能先查活动性、再读全局号
 * ```
 * if (isActive(gatt)) return          // ① 通过检查
 * val session = sessionSequence       // ② 读号 —— 这两步不是原子的
 * ```
 * 旧回调在这两步之间被挂起 → 期间旧会话被关闭、新会话开始并自增 → 恢复后在 ② 读到**新会话号**，
 * 于是这条旧事件被贴上「新会话」的身份，仓库再怎么比对也分辨不出来。
 * 修法是把号和 gatt 绑在同一个不可分的对象里：回调只做一次读取拿到 [Session] 快照，
 * 快照里的 [Session.id] 就是那次会话的号，之后无论被挂起多久都不会变。
 *
 * ### 二、为什么撤销也必须原子（复审第二轮提出）
 * ```
 * val owns = snapshotFor(gatt) != null   // ① 确认它还是当前会话
 * close()                                // ② 推进号
 * clearCharacteristics()                 // ③ 清共享状态 ← ①②③ 之间都可能被挂起
 * ```
 * 旧线程在 ① 之后被挂起，期间新会话已经开出来并写好自己的特征值；恢复后 ③ 擦掉的正是**新会话**的
 * 订阅状态（`subscriptionPlan` 被清 → 新会话的 `onDescriptorWrite` 会走 `?: true` 误判「订阅完成」）。
 * 所以 [closeIfCurrent] 把「核对归属 → 推进号 → 调 [onRevoked] 清共享状态」整段放进同一把锁，
 * 而 [openWith] 也在同一把锁内，两者互斥：清理不可能越过一个已经开始的新会话。
 *
 * ### 三、为什么登记必须和创建 gatt 同锁（复审第二轮提出）
 * `connectGatt()` 返回之后、登记之前若已有回调到达，这条回调会被当成「非活动会话」丢掉，
 * 连接就卡在没有任何定时器的中间态。生产路径用 [openWith] 把**创建 + 登记**包在同一把锁里：
 * 早到的回调会阻塞在 [snapshotFor] 上，等登记完成后再继续，而不是被丢弃。
 *
 * 诚实边界：
 * - 锁只能覆盖**跨线程**的早到回调。若某个系统栈在 `connectGatt()` 内部**同线程内联**回调，
 *   任何锁都挡不住（那一刻 gatt 还没交给我们）。AOSP 自己用 `runOrQueueCallback` 把这类回调
 *   推迟到 connect 处理完之后才派发，这也是我们不额外缓存回调的理由。此点未在真机验证。
 * - 持锁期间会调一次 `connectGatt()`（同步返回的 Binder 调用，窗口很短）。
 *
 * 纯 Kotlin（对 gatt 用泛型 `T`），所以上述交错可以在 JVM 里用受控线程直接复现。
 */
internal class GattSessionRegistry<T : Any> {

    /** 一次会话的快照：gatt 与它的号成对绑定，脱离注册表后依然携带正确的号。 */
    class Session<T : Any> internal constructor(val gatt: T, val id: Long)

    /**
     * 会话生命周期的唯一互斥边界。
     * 用 [ReentrantLock] 而不是 `@Synchronized`，是为了让「锁内的清理回调」可以再调回注册表的只读方法
     * 而不自锁（重入是显式契约，不是巧合）。
     */
    private val lock = ReentrantLock()

    @Volatile
    private var current: Session<T>? = null

    @Volatile
    private var sequence: Long = 0L

    /** 实时号：有活动会话取它的号，否则取计数器当前值（拆会话后已自增，旧号一律对不上）。 */
    val currentId: Long
        get() = current?.id ?: sequence

    private fun <R> locked(block: () -> R): R {
        lock.lock()
        return try {
            block()
        } finally {
            lock.unlock()
        }
    }

    /** 只是把一个已经存在的 gatt 登记成新会话（测试与小工具用）；生产路径必须用 [openWith]。 */
    fun open(gatt: T): Session<T> = openWith(create = { gatt })

    /**
     * 在**同一把锁**内完成「创建 gatt + 登记会话」，并返回这次会话的快照。
     *
     * `create` 里创建出来的 gatt 立刻就能被看见：任何在这个窗口里到达的回调会阻塞在 [snapshotFor]，
     * 等登记完成后拿到正常的会话号，而不是被判成旧会话丢弃。
     *
     * `onOpened` 在锁内、设置好 `current` 之后被调用，用来把"会话专属的共享状态"与这次会话原子地绑在一起
     * （见 [SessionScopedState]）：这样早到的回调醒来后，既能拿到会话号，也能拿到已就绪的共享状态。
     *
     * `create` 抛异常时锁正常释放、计数器不推进（没有会话被开出来）。
     */
    fun openWith(create: () -> T, onOpened: (Session<T>) -> Unit = {}): Session<T> = locked {
        val gatt = create()
        sequence += 1
        val session = Session(gatt, sequence)
        current = session
        onOpened(session)
        session
    }

    /**
     * 原子地「确认归属 + 撤销该会话 + 清理它自己的共享状态」。
     *
     * @param onRevoked 仅在**这个 gatt 确实是当前会话**时、且在锁内被调用一次；
     *        放在锁内是为了保证这段清理不可能越过一个已经开始的新会话。
     * @return 撤销后的实时号（终态事件必须用它，否则仓库会把它判成旧会话事件而丢弃）；
     *         返回 `null` 表示这个 gatt 早已不是当前会话——此时共享状态一个字节都不许动。
     */
    fun closeIfCurrent(gatt: T, onRevoked: () -> Unit): Long? = locked {
        val live = current
        if (live == null || live.gatt !== gatt) return@locked null
        sequence += 1
        current = null
        onRevoked()
        sequence
    }

    /**
     * 无条件撤销当前会话（用户断开、重建会话、切换设备），返回撤销后的实时号。
     * 没有活动会话时也会推进号：这保证此前所有快照立刻过期。
     */
    fun revokeCurrent(onRevoked: () -> Unit): Long = locked {
        sequence += 1
        current = null
        onRevoked()
        sequence
    }

    /** 兼容旧调用点：等价于 [revokeCurrent]，不清理任何共享状态。 */
    fun close(): Long = revokeCurrent {}

    /**
     * 一次读取完成「它是不是当前活动会话」+「它是几号」。
     * 返回 null 表示这不是当前会话的 gatt（旧会话的迟到回调）。
     */
    fun snapshotFor(gatt: T): Session<T>? = locked {
        val live = current
        if (live != null && live.gatt === gatt) live else null
    }
}
