package com.shuangqiao.ancsdetector.device

interface LastDeviceStore {
    fun read(): SavedDevice?
    fun save(device: SavedDevice)
    fun clear()

    /**
     * 保存并返回可靠落盘回执（004249）。调用方必须检查返回值：false 表示未获可靠回执，
     * 不得对用户显示"已配置成功"。默认实现退化为 [save] 并乐观返回 true，兼容纯内存假件。
     */
    fun saveWithResult(device: SavedDevice): Boolean {
        save(device)
        return true
    }

    /**
     * 可靠清除：返回 true 表示设备记忆删除已真正落盘。
     *
     * [clear] 在 Android 上走异步 apply、无回执，清记忆后进程若被杀，旧设备可能复活。
     * 解绑后的设备记忆清理必须走这个入口并检查返回值：false 时上层不得确认 FORGET_DEVICE，
     * 必须保留事务责任以便重试。默认实现退化为 [clear] 并乐观返回 true（兼容纯内存假件）。
     */
    fun clearBlocking(): Boolean {
        clear()
        return true
    }

    /**
     * 当前记住的设备地址是否**可靠落盘**（233521）。
     *
     * 解绑守卫在判断"用户已切到另一台、旧设备清理责任可结束"时，需要区分内存里的新目标
     * 是否已可靠保存：普通 [save] 走异步 apply、无回执，内存有 B 不代表磁盘已用 B 取代 A；
     * 若据此撤销旧 A 的清理责任，进程重建后 A 会复活。false 表示"内存值不可作为可靠证据"。
     * 默认 true：纯内存假件与不跟踪落盘的实现保持兼容，不会误挡。
     */
    val rememberedAddressDurable: Boolean get() = true
}
