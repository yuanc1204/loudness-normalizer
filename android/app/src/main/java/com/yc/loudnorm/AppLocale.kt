package com.yc.loudnorm

import android.content.Context
import android.content.res.Configuration
import androidx.appcompat.view.ContextThemeWrapper
import java.util.Locale

/** 应用内语言管理：默认中文，可在设置中切换为英文。 */
object AppLocale {
    private const val PREFS_NAME = "user_settings"
    private const val KEY_LANGUAGE = "app_language"
    const val LANG_ZH = "zh"
    const val LANG_EN = "en"

    fun getLanguage(context: Context): String =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_LANGUAGE, LANG_ZH)
            ?.takeIf { it == LANG_ZH || it == LANG_EN }
            ?: LANG_ZH

    fun isEnglish(context: Context): Boolean = getLanguage(context) == LANG_EN

    fun setLanguage(context: Context, lang: String) {
        val normalized = if (lang == LANG_EN) LANG_EN else LANG_ZH
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_LANGUAGE, normalized)
            .apply()
    }

    private fun overrideFor(base: Context) = Configuration().apply {
        setLocale(if (isEnglish(base)) Locale.ENGLISH else Locale.SIMPLIFIED_CHINESE)
    }

    /** 只覆盖界面语言，保留 Activity 的主题、窗口和系统配置，避免系统重建窗口。 */
    fun themed(base: Context): Context =
        ContextThemeWrapper(base, R.style.Theme_App).apply {
            applyOverrideConfiguration(overrideFor(base))
        }

    fun wrap(base: Context): Context = base.createConfigurationContext(overrideFor(base))
}
