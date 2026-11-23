package com.shuangqiao.ancsdetector.device

import android.content.SharedPreferences
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method
import java.lang.reflect.Proxy

/**
 * **真实** `android.content.SharedPreferences` 框架接口契约的隔离实现
 * （复审 v9 集成批·批准范围 1）。
 *
 * 它用 JDK 动态代理实现 Android 框架自己的接口，再注入给**真实生产类**
 * [AndroidStringPreferences]。因此这一层验证了生产类到底走没走
 * `edit().putStringBlocking(...).commit()` 的同步写入路径、返回值有没有被正确传播，
 * 以及换一个 [AndroidStringPreferences] 实例（模拟进程重建）能否读回同一份编码。
 *
 * **证据边界（务必写准，Codex 本轮明确要求）**：
 * - 这是接口契约的隔离假件，**不是** Framework 的 `SharedPreferencesImpl`；
 *   磁盘落盘、跨进程文件锁、`apply()` 的异步语义、真机 `commit()` 失败后内存与磁盘是否
 *   都保留旧值 —— 这些**一概没有验证**，须单独记录，不得由本类行为外推。
 * - 本类把"写失败"定义为"不覆盖内存旧值"，这只是**假件的确定性**，不是 Android 的事实。
 *
 * 不引入 Robolectric、不改构建配置、不碰设备；纯 JVM 单元测试即可运行。
 */
class IsolatedAndroidSharedPreferences {

    private val values: MutableMap<String, String?> = mutableMapOf()

    /** 下一次 `commit()` 返回 false（模拟写盘失败），且不改动已有内存值。 */
    var failCommit: Boolean = false

    /** 下一次 `commit()` 抛异常（模拟存储层异常），且不改动已有内存值。 */
    var throwOnCommit: RuntimeException? = null

    /** 下一次 `getString` 抛异常（模拟读取异常）。 */
    var throwOnRead: RuntimeException? = null

    var commitCalls: Int = 0
        private set
    var applyCalls: Int = 0
        private set

    /** 供断言"编码串确实进了框架接口"用。 */
    fun raw(key: String): String? = values[key]

    fun seed(key: String, raw: String?) {
        values[key] = raw
    }

    private val editorHandler = InvocationHandler { _: Any, method: Method, args: Array<out Any?>? ->
        when (method.name) {
            "putString" -> {
                values[args!![0] as String] = args[1] as String?
                editor
            }

            "remove" -> {
                values.remove(args!![0] as String)
                editor
            }

            "clear" -> {
                values.clear()
                editor
            }

            "commit" -> {
                commitCalls += 1
                throwOnCommit?.let { throw it }
                !failCommit
            }

            "apply" -> {
                applyCalls += 1
                null
            }

            "toString" -> "IsolatedEditor"
            "hashCode" -> System.identityHashCode(this)
            "equals" -> false
            else -> defaultValue(method.returnType)
        }
    }

    private val editor: SharedPreferences.Editor by lazy {
        Proxy.newProxyInstance(
            SharedPreferences.Editor::class.java.classLoader,
            arrayOf(SharedPreferences.Editor::class.java),
            editorHandler,
        ) as SharedPreferences.Editor
    }

    val sharedPreferences: SharedPreferences = Proxy.newProxyInstance(
        SharedPreferences::class.java.classLoader,
        arrayOf(SharedPreferences::class.java),
    ) { _: Any, method: Method, args: Array<out Any?>? ->
        when (method.name) {
            "getString" -> {
                throwOnRead?.let { throw it }
                val key = args!![0] as String
                if (values.containsKey(key)) values[key] else args[1] as String?
            }

            "contains" -> values.containsKey(args!![0] as String)
            "edit" -> editor
            "getAll" -> HashMap(values)
            "toString" -> "IsolatedSharedPreferences"
            "hashCode" -> System.identityHashCode(this)
            "equals" -> false
            else -> defaultValue(method.returnType)
        }
    } as SharedPreferences

    private fun defaultValue(type: Class<*>): Any? = when (type) {
        java.lang.Boolean.TYPE -> false
        java.lang.Integer.TYPE -> 0
        java.lang.Long.TYPE -> 0L
        java.lang.Float.TYPE -> 0f
        java.lang.Double.TYPE -> 0.0
        java.lang.Short.TYPE -> 0.toShort()
        java.lang.Byte.TYPE -> 0.toByte()
        else -> null
    }
}
