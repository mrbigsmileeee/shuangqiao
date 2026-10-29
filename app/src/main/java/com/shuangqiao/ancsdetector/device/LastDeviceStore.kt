package com.shuangqiao.ancsdetector.device

interface LastDeviceStore {
    fun read(): SavedDevice?
    fun save(device: SavedDevice)
    fun clear()
}
