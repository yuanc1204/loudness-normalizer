package com.yc.loudnorm

import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import androidx.appcompat.view.ContextThemeWrapper
import java.util.Locale

/** 应用内语言管理：默认跟随系统语言（中文系统用中文，其他系统用英文），也可在设置中手动切换。 */
object AppLocale {
    private const val PREFS_NAME = "user_settings"
    private const val KEY_LANGUAGE = "app_language"
    const val LANG_SYSTEM = "system"
    const val LANG_ZH = "zh"
    const val LANG_EN = "en"

    fun getLanguage(context: Context): String =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_LANGUAGE, LANG_SYSTEM)
            ?.takeIf { it == LANG_SYSTEM || it == LANG_ZH || it == LANG_EN }
            ?: LANG_SYSTEM

    /** 系统首选语言为中文（含简中/繁中）时使用中文，其余非中文系统回退为英文。 */
    internal fun isEnglishForSystemLocale(languageTag: String?): Boolean {
        val code = languageTag?.trim()?.lowercase(Locale.ROOT).orEmpty()
        return !(code == "zh" || code.startsWith("zh-") || code.startsWith("zh_"))
    }

    fun isEnglish(context: Context): Boolean = when (getLanguage(context)) {
        LANG_EN -> true
        LANG_ZH -> false
        else -> {
            val systemLocale = Resources.getSystem().configuration.locales.let { list ->
                if (!list.isEmpty) list[0] else Locale.getDefault()
            }
            isEnglishForSystemLocale(systemLocale?.language)
        }
    }

    fun setLanguage(context: Context, lang: String) {
        val normalized = when (lang) {
            LANG_ZH -> LANG_ZH
            LANG_EN -> LANG_EN
            else -> LANG_SYSTEM
        }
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
