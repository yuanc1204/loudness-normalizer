package com.yc.loudnorm

import org.junit.Assert.*
import org.junit.Test

class CompressionConfigTest {

    @Test
    fun targetDimensionsScalesLandscapeAndPortraitWithoutUpscaling() {
        // 4K 横屏 → 720p
        assertEquals(1280 to 720, CompressionConfig.targetDimensions(3840, 2160, 720))
        // 4K 竖屏 → 720p（短边为宽）
        assertEquals(720 to 1280, CompressionConfig.targetDimensions(2160, 3840, 720))
        // 1080p → 540p
        assertEquals(960 to 540, CompressionConfig.targetDimensions(1920, 1080, 540))
        // 已经小于上限时绝不放大
        assertEquals(640 to 480, CompressionConfig.targetDimensions(640, 480, 720))
        // 原画（maxShortSide = 0）保持偶数对齐原尺寸
        assertEquals(1920 to 1080, CompressionConfig.targetDimensions(1921, 1081, 0))
    }

    @Test
    fun targetVideoBitratePreventsBloatAndAppliesHevcSavings() {
        val balanced = CompressionPreset.BALANCED.toConfig(useHevc = false)
        val balancedHevc = CompressionPreset.BALANCED.toConfig(useHevc = true)
        val high = CompressionPreset.HIGH.toConfig(useHevc = false)
        val small = CompressionPreset.SMALL.toConfig(useHevc = false)

        // 常见高码率手机录像：三档码率严格递减，HEVC 比 H.264 明显更省
        val brHigh = CompressionConfig.targetVideoBitrate(1920, 1080, 20_000_000, 30f, high)
        val brBalanced = CompressionConfig.targetVideoBitrate(1280, 720, 20_000_000, 30f, balanced)
        val brBalancedHevc = CompressionConfig.targetVideoBitrate(1280, 720, 20_000_000, 30f, balancedHevc)
        val brSmall = CompressionConfig.targetVideoBitrate(960, 540, 20_000_000, 30f, small)

        assertTrue("high ($brHigh) > balanced ($brBalanced)", brHigh > brBalanced)
        assertTrue("balanced ($brBalanced) > small ($brSmall)", brBalanced > brSmall)
        assertTrue("hevc ($brBalancedHevc) < h264 ($brBalanced)", brBalancedHevc < brBalanced)
        assertTrue(brBalancedHevc.toDouble() / brBalanced.toDouble() in 0.60..0.70)

        // 低码率原视频：绝不超过原视频码率
        val lowSrc = 1_000_000
        val capped = CompressionConfig.targetVideoBitrate(1280, 720, lowSrc, 30f, balanced)
        assertTrue("low source should stay below original: $capped", capped < lowSrc)
        assertTrue("respects minimum floor", capped >= CompressionConfig.MIN_VIDEO_BITRATE)
    }

    @Test
    fun targetAudioBitrateNeverInflatesLowBitrateRecordings() {
        val balanced = CompressionPreset.BALANCED.toConfig()
        assertEquals(96_000, CompressionConfig.targetAudioBitrate(256_000, balanced))
        assertEquals(48_000, CompressionConfig.targetAudioBitrate(48_000, balanced))
        assertEquals(64_000, CompressionConfig.targetAudioBitrate(192_000, CompressionPreset.SMALL.toConfig()))
    }

    @Test
    fun fpsDropOnlyTriggersForHighFpsWhenEnabled() {
        val balanced = CompressionPreset.BALANCED.toConfig()
        val high = CompressionPreset.HIGH.toConfig()
        assertTrue(CompressionConfig.shouldDropTo30Fps(60f, balanced))
        assertFalse(CompressionConfig.shouldDropTo30Fps(30f, balanced))
        assertFalse(CompressionConfig.shouldDropTo30Fps(60f, high))
    }

    @Test
    fun batchSizeEstimateHandlesLargeAndAlreadySmallFiles() {
        val balanced = CompressionPreset.BALANCED.toConfig()
        // 5 分钟 1080p ~450MB 大视频
        val largeVideo = CompressionConfig.FileSpec(
            sizeBytes = 450L * 1024 * 1024,
            durationMs = 300_000L,
            effectiveDurationMs = 300_000L,
            displayWidth = 1920,
            displayHeight = 1080,
            fps = 30f,
            isAudio = false,
        )
        val estLarge = CompressionConfig.estimateBatchSize(listOf(largeVideo), balanced)!!
        assertFalse(estLarge.littleRoomToShrink)
        assertTrue("expected big savings, got ${estLarge.savedPercent}%", estLarge.savedPercent >= 60)
        assertTrue(estLarge.estimatedBytes < estLarge.originalBytes)

        // 已经很小的 48 kbps 语音文件：提示压缩空间不大
        val tinyAudio = CompressionConfig.FileSpec(
            sizeBytes = 1_800_000L,
            durationMs = 300_000L,
            effectiveDurationMs = 300_000L,
            displayWidth = 0,
            displayHeight = 0,
            fps = 0f,
            isAudio = true,
        )
        val estTiny = CompressionConfig.estimateBatchSize(listOf(tinyAudio), balanced)!!
        assertTrue(estTiny.littleRoomToShrink)
    }

    @Test
    fun presetMatchingRecognizesAllPresetsAndCustom() {
        assertEquals(CompressionPreset.HIGH, CompressionPreset.HIGH.toConfig().matchingPreset())
        assertEquals(CompressionPreset.BALANCED, CompressionPreset.BALANCED.toConfig(useHevc = true).matchingPreset())
        assertEquals(CompressionPreset.SMALL, CompressionPreset.SMALL.toConfig().matchingPreset())
        assertNull(CompressionConfig(maxShortSide = 0, qualityPercent = 65).matchingPreset())
    }
}
