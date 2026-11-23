package com.shuangqiao.ancsdetector.device

/**
 * 「补齐 LE 绑定」的触发决策（纯 JVM 逻辑，不碰 Android Framework）。
 *
 * ANCS 只走 LE GATT。若配对只建立了经典(BR/EDR)密钥、缺 LE 长密钥，iOS 不会把设备
 * 识别成通知消费者，也不会弹「共享系统通知」授权。因此 App 要在两种时机都尝试补 LE 绑定：
 *  - [Trigger.BOND_BONDED]：系统报告配对成功（配对可能由魅族侧或 iPhone 侧发起）；
 *  - [Trigger.BEFORE_CONNECT]：App 发起连接前。
 *
 * 设计要点（对应真实事故：13:55 经典配对成功但 LE 密钥仍为 F、iOS 不弹窗）：
 * 1. **前置条件不满足绝不消耗一次性机会**。旧实现在检查权限/适配器/绑定表之前就把地址
 *    加进「已尝试」集合，导致广播早于系统绑定表更新时永久跳过，再也不会补 LE 绑定。
 * 2. **同一地址只请求一次**，避免反复弹窗；BOND_NONE 或显式取消后重新放开。
 * 3. **有界重试**：反射调用未被接受时有限次重试，达到上限就停，不能无限弹窗。
 * 4. 只针对当前目标（记住的地址或活动地址），不碰其它设备。
 *
 * 两阶段用法：先 [evaluate] 得决策 → 真正发起请求 → 用 [onRequestResult] 回填结果。
 * 这样前置条件检查、一次性去重、有界重试三者语义清晰，且全部可在 JVM 测试覆盖。
 *
 * 安全边界：本类只做「是否请求 LE 绑定」的决策，不调用 removeBond、不忽略设备、
 * 不修改系统配对数据库、不伪造配对记录，也不读取任何通知正文或验证码。
 */
class LeBondEnsurePolicy(
    private val maxAttemptsPerAddress: Int = DEFAULT_MAX_ATTEMPTS,
) {
    data class Input(
        val address: String,
        val rememberedAddress: String?,
        val activeAddress: String?,
        val permissionGranted: Boolean,
        val bluetoothEnabled: Boolean,
        val inBondedList: Boolean,
        val bondStateBonded: Boolean,
    )

    enum class Trigger { BOND_BONDED, BEFORE_CONNECT }

    data class Decision(val shouldRequest: Boolean)

    private val attempts = mutableMapOf<String, Int>()

    /** 系统报告配对成功时组装输入（由任一侧发起的配对都会走到这里）。 */
    fun onBondBonded(
        address: String,
        rememberedAddress: String?,
        activeAddress: String?,
        permissionGranted: Boolean,
        bluetoothEnabled: Boolean,
        inBondedList: Boolean,
        bondStateBonded: Boolean,
    ): Decision = evaluate(
        Input(address, rememberedAddress, activeAddress, permissionGranted, bluetoothEnabled, inBondedList, bondStateBonded),
        Trigger.BOND_BONDED,
    )

    /** App 发起连接前的钩子。 */
    fun onBeforeConnect(
        address: String,
        rememberedAddress: String?,
        activeAddress: String?,
        permissionGranted: Boolean,
        bluetoothEnabled: Boolean,
        inBondedList: Boolean,
        bondStateBonded: Boolean,
    ): Decision = evaluate(
        Input(address, rememberedAddress, activeAddress, permissionGranted, bluetoothEnabled, inBondedList, bondStateBonded),
        Trigger.BEFORE_CONNECT,
    )

    /** 只做判定，不产生副作用；前置条件不满足时不记任何账。 */
    fun evaluate(input: Input, trigger: Trigger): Decision {
        val isTarget = input.rememberedAddress?.equals(input.address, ignoreCase = true) == true ||
            input.activeAddress?.equals(input.address, ignoreCase = true) == true
        val prerequisitesOk = isTarget &&
            input.permissionGranted &&
            input.bluetoothEnabled &&
            input.inBondedList &&
            input.bondStateBonded
        if (!prerequisitesOk) return Decision(false)

        val used = attempts[input.address.lowercase()] ?: 0
        return Decision(used < maxAttemptsPerAddress)
    }

    /**
     * 回填底层请求结果。[accepted=true] 视为本次成功发出请求，占掉全部配额（不再重复弹窗）；
     * [accepted=false] 只记一次失败尝试，剩余配额内仍可重试。
     */
    fun onRequestResult(address: String, accepted: Boolean) {
        val key = address.lowercase()
        if (accepted) {
            attempts[key] = maxAttemptsPerAddress
        } else {
            attempts[key] = (attempts[key] ?: 0) + 1
        }
    }

    /** 配对记录消失：放开该地址，下次重新配对时可再次请求。 */
    fun onBondNone(address: String) {
        attempts.remove(address.lowercase())
    }

    /** 显式取消（如用户暂停/切设备）：放开该地址。 */
    fun cancelPending(address: String) {
        attempts.remove(address.lowercase())
    }

    private companion object {
        const val DEFAULT_MAX_ATTEMPTS = 3
    }
}
