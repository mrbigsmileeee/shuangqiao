package com.shuangqiao.ancsdetector.device

class PreferencesLastDeviceStore(
    private val preferences: StringPreferences,
) : LastDeviceStore {
    override fun read(): SavedDevice? {
        val address = preferences.getString(ADDRESS_KEY)?.trim().orEmpty()
        if (address.isEmpty()) return null

        return SavedDevice(
            address = address,
            label = preferences.getString(LABEL_KEY)?.trim()?.takeIf(String::isNotEmpty),
        )
    }

    /**
     * 单 editor 原子写入地址+名称并一次 commit（002335）。fail-closed：写入前先把自己置为
     * false，只有整批 commit 返回 true 才置回 true；任何异常、返回 false 或半途失败都保持
     * false，绝不沿用上一次的旧 true。地址与名称同批次落盘，不会留下不匹配的半批次。
     * 不把 commit=false 说成"磁盘一定没写"——只表示本次未获可靠回执，守卫按未确认保守处理。
     */
    override fun save(device: SavedDevice) {
        // Fail-closed: mark the SHARED backend receipt as unconfirmed before writing.
        LastDeviceMemoryDurable.mark(preferences.storageIdentity, false)
        try {
            val entries = mapOf(
                ADDRESS_KEY to device.address.trim(),
                LABEL_KEY to device.label?.trim()?.takeIf(String::isNotEmpty),
            )
            LastDeviceMemoryDurable.mark(preferences.storageIdentity, preferences.putStringsBlocking(entries))
        } catch (ignored: Exception) {
            LastDeviceMemoryDurable.mark(preferences.storageIdentity, false)
        }
    }

    override fun saveWithResult(device: SavedDevice): Boolean {
        save(device)
        return rememberedAddressDurable
    }

    override fun clear() {
        preferences.remove(ADDRESS_KEY, LABEL_KEY)
    }

    /** 单 editor 原子 commit 删除两个 key；写盘失败返回 false，调用方不得确认已清除。 */
    override fun clearBlocking(): Boolean = try {
        val ok = preferences.removeBlocking(ADDRESS_KEY, LABEL_KEY)
        // 清除成功后没有记忆设备；durable 语义对 null 无意义，标记 true 让守卫走既有 null 分支。
        LastDeviceMemoryDurable.mark(preferences.storageIdentity, ok)
        ok
    } catch (ignored: Exception) {
        LastDeviceMemoryDurable.mark(preferences.storageIdentity, false)
        false
    }

    /**
     * 从共享后端收据读取，而非实例字段——同一后端的新实例必须看到上一次保存是否可靠
     * （004249）。收据缺省 true：表示本进程从未对该后端写过（值来自磁盘/首次加载），
     * 兼容纯内存假件与首次安装；一旦本进程 Save 过，收据就是那次写入的真实结果。
     */
    override val rememberedAddressDurable: Boolean
        get() = LastDeviceMemoryDurable.isDurable(preferences.storageIdentity)

    private companion object {
        const val ADDRESS_KEY = "last_device_address"
        const val LABEL_KEY = "last_device_label"
    }
}
