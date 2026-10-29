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

    override fun save(device: SavedDevice) {
        preferences.putString(ADDRESS_KEY, device.address.trim())
        preferences.putString(LABEL_KEY, device.label?.trim()?.takeIf(String::isNotEmpty))
    }

    override fun clear() {
        preferences.remove(ADDRESS_KEY, LABEL_KEY)
    }

    private companion object {
        const val ADDRESS_KEY = "last_device_address"
        const val LABEL_KEY = "last_device_label"
    }
}
