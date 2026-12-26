package com.yc.loudnorm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

class AppUpdaterTest {

    @Test fun normalizesVersionsAndComparesSemantically() {
        assertEquals("2.18.7", AppUpdater.normalizeVersion("v2.18.7"))
        assertEquals("2.18.7", AppUpdater.normalizeVersion("2.18.7-test"))
        assertEquals("2.19.0", AppUpdater.normalizeVersion(" V2.19.0+build1 "))

        assertTrue(AppUpdater.isNewerVersion("v2.19.0", "2.18.7"))
        assertTrue(AppUpdater.isNewerVersion("2.18.10", "2.18.7"))
        assertTrue(AppUpdater.isNewerVersion("3.0.0", "2.19.9"))
        assertTrue(AppUpdater.isNewerVersion("2.19.0", "2.18.7-test"))

        assertFalse(AppUpdater.isNewerVersion("2.18.7", "2.18.7"))
        assertFalse(AppUpdater.isNewerVersion("v2.18.7", "2.18.7-test"))
        assertFalse(AppUpdater.isNewerVersion("2.18.6", "2.18.7"))
        assertFalse(AppUpdater.isNewerVersion("invalid", "2.18.7"))
    }

    @Test fun extractsLocalizedReleaseNotesAndCleansMarkdown() {
        val rawBody = """
            ## 中文

            **安装**　下载下方的 `arm64-v7a-v2.19.1.apk`（46.1 MB）。支持 Android 10 及以上的 ARM 设备。

            ### 性能提升

            - 
            **速度翻倍**：处理更快，`alimiter` 生效。

            ## English

            **Installation** — Download `arm64-v7a-v2.19.1.apk` (46.1 MB) below. Supports ARM devices.

            ### Performance

            - 
            Leaner scanning &amp; encoding.
        """.trimIndent()

        val zh = AppUpdater.formatReleaseNotes(rawBody, english = false)
        assertTrue(zh.contains("性能提升"))
        assertTrue(zh.contains("• 速度翻倍：处理更快，alimiter 生效。"))
        assertFalse(zh.contains("安装"))
        assertFalse(zh.contains("English"))

        val en = AppUpdater.formatReleaseNotes(rawBody, english = true)
        assertTrue(en.contains("Performance"))
        assertTrue(en.contains("• Leaner scanning & encoding."))
        assertFalse(en.contains("Installation"))
        assertFalse(en.contains("性能提升"))
    }

    @Test fun resetsDailyAutoCheckAtLocalMidnight() {
        val shanghai = ZoneId.of("Asia/Shanghai")
        val day1Morning = ZonedDateTime.of(2026, 12, 25, 0, 0, 1, 0, shanghai).toInstant().toEpochMilli()
        val day1Late = ZonedDateTime.of(2026, 12, 25, 23, 59, 59, 0, shanghai).toInstant().toEpochMilli()
        val day2Midnight = ZonedDateTime.of(2026, 12, 26, 0, 0, 0, 0, shanghai).toInstant().toEpochMilli()

        assertTrue(AppUpdater.shouldAutoCheckForTimestamps(0L, day1Morning, shanghai))
        assertFalse(AppUpdater.shouldAutoCheckForTimestamps(day1Morning, day1Late, shanghai))
        assertTrue(AppUpdater.shouldAutoCheckForTimestamps(day1Late, day2Midnight, shanghai))
        // UTC 仍为 2026-12-25 15:59:59 -> 16:00:00（同一 UTC 自然日），但在东八区已跨 0 点
        assertFalse(AppUpdater.shouldAutoCheckForTimestamps(day1Late, day2Midnight, ZoneId.of("UTC")))
    }
}
