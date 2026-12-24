package com.yc.loudnorm

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppLocaleTest {

    @Test fun usesChineseForChineseSystemLocalesAndEnglishOtherwise() {
        assertFalse(AppLocale.isEnglishForSystemLocale("zh"))
        assertFalse(AppLocale.isEnglishForSystemLocale("zh-CN"))
        assertFalse(AppLocale.isEnglishForSystemLocale("zh-TW"))
        assertFalse(AppLocale.isEnglishForSystemLocale("zh_HK"))
        assertFalse(AppLocale.isEnglishForSystemLocale("ZH"))

        assertTrue(AppLocale.isEnglishForSystemLocale("en"))
        assertTrue(AppLocale.isEnglishForSystemLocale("en-US"))
        assertTrue(AppLocale.isEnglishForSystemLocale("ja"))
        assertTrue(AppLocale.isEnglishForSystemLocale("fr"))
        assertTrue(AppLocale.isEnglishForSystemLocale(""))
        assertTrue(AppLocale.isEnglishForSystemLocale(null))
    }
}
