package com.shuangqiao.ancsdetector.device

interface StringPreferences {
    fun getString(key: String): String?
    fun putString(key: String, value: String?)
    fun remove(vararg keys: String)

    /**
     * 底层存储的**稳定身份**（Codex 本轮第 2 处）。
     *
     * 「指向同一份底层数据」的所有包装对象必须返回相等（最好是同一）的身份。
     * 否则按后端共享的互斥边界会被绕过：`AndroidStringPreferences` 是薄包装，
     * 同一个 `SharedPreferences` 可以造出多个包装实例，各拿一把锁就等于没有锁。
     *
     * 默认返回本对象：纯内存/互不相干的后端本就该各自一把锁。
     * 实现方**必须**在存在"多包装同一存储"可能时覆写它。
     */
    val storageIdentity: Any get() = this

    /**
     * 同步写入：返回 `true` 表示数据确实已落盘。
     *
     * 进程随时可能被杀，而普通 [putString] 在 Android 上走 `apply()`（异步提交），
     * 调用返回时数据可能还在内存里。需要抵抗「写完立刻被杀」的状态必须走这个入口，
     * 并且**必须检查返回值**：写失败时上层不能假装自己已经存住了恢复依据。
     * 默认实现退化为 [putString] 并乐观返回 true，纯内存实现不必关心差异。
     */
    fun putStringBlocking(key: String, value: String?): Boolean {
        putString(key, value)
        return true
    }

    /**
     * 同步删除：返回 `true` 表示删除确实已落盘。
     *
     * 与普通 [remove]（Android 上走 `apply()`，异步、无回执）不同，这个入口必须在
     * 删除**真正提交**后才返回 true。设备记忆清理这类"清掉后进程被杀也不能复活旧设备"
     * 的动作必须走这里并检查结果：返回 false 时上层不得报告"已清除"。
     *
     * 默认实现退化为 [remove] 并乐观返回 true，纯内存实现不必关心差异。
     */
    fun removeBlocking(vararg keys: String): Boolean {
        remove(*keys)
        return true
    }

    /**
     * 单 editor 原子写入多组 key 并同步提交（002335）。返回 true 表示这一整批都落盘成功。
     *
     * 设备记忆的"地址 + 名称"必须同批次写入：两次单独 commit 之间若异常/进程退出，会留下
     * 地址与名称不匹配的半批次。默认实现退化为逐个 [putStringBlocking] 并要求全部成功，
     * 纯内存实现不必关心原子性差异；真正需要批次原子的实现（Android SharedPreferences）
     * 必须用同一个 editor 一次 commit。不得把 commit=false 说成"磁盘一定没写"——只表示
     * 本次提交未获可靠回执，调用方按"未确认"保守处理。
     */
    fun putStringsBlocking(entries: Map<String, String?>): Boolean {
        var ok = true
        entries.forEach { (k, v) -> ok = putStringBlocking(k, v) && ok }
        return ok
    }
}
