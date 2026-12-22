package com.yc.loudnorm

import android.content.Context
import android.content.res.Configuration
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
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

    fun applySaved(context: Context) {
        val tag = if (isEnglish(context)) "en" else "zh-CN"
        AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(tag))
    }

    fun setLanguage(context: Context, lang: String) {
        val normalized = if (lang == LANG_EN) LANG_EN else LANG_ZH
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_LANGUAGE, normalized)
            .apply()
        val tag = if (normalized == LANG_EN) "en" else "zh-CN"
        AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(tag))
    }

    /** 为后台 Service / Worker 创建带目标语言的 Context（兼容 Android 10–12）。 */
    fun wrap(base: Context): Context {
        val locale = if (isEnglish(base)) Locale.ENGLISH else Locale.SIMPLIFIED_CHINESE
        Locale.setDefault(locale)
        val config = Configuration(base.resources.configuration)
        config.setLocale(locale)
        return base.createConfigurationContext(config)
    }
}
