package com.shuangqiao.ancsdetector.device

import android.content.Context

/**
 * [UnpairStringProvider] 的 Android 实现：经真实资源系统取 `strings.xml` 文案。
 *
 * 纯 Kotlin 的 [UnpairOutcomeRenderer] 只给资源**名字**；本类在 Android 侧把它解析成
 * 当前语言、并替换好 `%1$s` 设备名占位符的实际句子。这样 UI 层永远经
 * `UnpairOutcomeRenderer.render` 统一取文案，不会自己按 outcome 分支猜串。
 *
 * 与 [AndroidStringPreferences] 同处 `device` 包：它是「Android 偏好后端」，
 * 本类是「Android 文案后端」，二者都属于「纯 Kotlin 模型 + Android 适配」的分层。
 */
class AndroidUnpairStringProvider(
    private val context: Context,
) : UnpairStringProvider {
    override fun get(resourceName: String, deviceName: String): String {
        val id = context.resources.getIdentifier(resourceName, "string", context.packageName)
        if (id == 0) return ""
        return try {
            context.getString(id, deviceName)
        } catch (ignored: Exception) {
            // 占位符不匹配等：宁可返回空，不让异常冒泡到解绑结果渲染。
            ""
        }
    }
}
