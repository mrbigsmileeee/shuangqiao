package com.shuangqiao.ancsdetector.localization

import android.content.Context
import android.content.res.Configuration
import java.util.Locale

/**
 * Per-app language selection for the native (non-AppCompat) activity.
 *
 * Supported codes: "zh" (Simplified Chinese), "en", "es", "fr".
 * `null` or blank means "follow system" (default).
 */
object LanguageSettings {

    private const val PREFERENCES_NAME = "shuangqiao_language"
    private const val KEY_LANGUAGE_CODE = "language_code"

    const val CODE_ZH = "zh"
    const val CODE_EN = "en"
    const val CODE_ES = "es"
    const val CODE_FR = "fr"

    /** Display names in each language's own script, plus the "follow system" entry. */
    val supportedEntries: List<Pair<String?, String>> = listOf(
        null to "跟随系统",
        CODE_ZH to "中文",
        CODE_EN to "English",
        CODE_ES to "Español",
        CODE_FR to "Français",
    )

    fun selectedCode(context: Context): String? {
        val prefs = context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
        return prefs.getString(KEY_LANGUAGE_CODE, null)?.takeIf(String::isNotBlank)
    }

    fun setSelectedCode(context: Context, code: String?) {
        context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_LANGUAGE_CODE, code)
            .apply()
    }

    /** Wraps [base] so its resources resolve in the user-selected language. */
    fun wrapBaseContext(base: Context): Context {
        val code = selectedCode(base) ?: return base
        val locale = Locale.forLanguageTag(code)
        val config = Configuration(base.resources.configuration)
        config.setLocale(locale)
        Locale.setDefault(locale)
        return base.createConfigurationContext(config)
    }

    /** Whether [context] currently resolves resources in the given code. */
    fun isActive(context: Context, code: String?): Boolean {
        if (code == null) return selectedCode(context) == null
        val current = context.resources.configuration.locales[0] ?: Locale.getDefault()
        return current.language.equals(Locale.forLanguageTag(code).language, ignoreCase = true)
    }
}