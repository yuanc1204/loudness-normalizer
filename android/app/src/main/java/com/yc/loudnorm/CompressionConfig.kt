package com.yc.loudnorm

import android.media.MediaCodecList
import android.media.MediaFormat
import org.json.JSONObject
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/** 主页面三种处理模式。 */
enum class ProcessingMode {
    LOUDNORM,
    COMPRESS,
    REPAIR,
    ;

    companion object {
        fun fromName(name: String?): ProcessingMode =
            entries.firstOrNull { it.name == name } ?: LOUDNORM
    }
}

/** 面向普通用户的三档压缩预设。 */
enum class CompressionPreset(
    val maxShortSide: Int,
    val qualityPercent: Int,
    val capFps30: Boolean,
    val audioBitrate: Int,
) {
    HIGH(maxShortSide = 1080, qualityPercent = 82, capFps30 = false, audioBitrate = 128_000),
    BALANCED(maxShortSide = 720, qualityPercent = 65, capFps30 = true, audioBitrate = 96_000),
    SMALL(maxShortSide = 540, qualityPercent = 45, capFps30 = true, audioBitrate = 64_000),
    ;

    fun toConfig(useHevc: Boolean = false) = CompressionConfig(
        maxShortSide = maxShortSide,
        qualityPercent = qualityPercent,
        useHevc = useHevc,
        capFps30 = capFps30,
        audioBitrate = audioBitrate,
    )
}

/** 压缩配置快照，可随 ProcessingRequest 序列化传给后台前台服务。 */
data class CompressionConfig(
    val maxShortSide: Int = CompressionPreset.BALANCED.maxShortSide, // 0 = 保持原清晰度
    val qualityPercent: Int = CompressionPreset.BALANCED.qualityPercent, // 20..95
    val useHevc: Boolean = false,
    val capFps30: Boolean = CompressionPreset.BALANCED.capFps30,
    val audioBitrate: Int = CompressionPreset.BALANCED.audioBitrate,
) {
    fun matchingPreset(): CompressionPreset? = CompressionPreset.entries.firstOrNull {
        it.maxShortSide == maxShortSide &&
            it.qualityPercent == qualityPercent &&
            it.capFps30 == capFps30
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("maxShortSide", maxShortSide)
        put("qualityPercent", qualityPercent.coerceIn(MIN_QUALITY, MAX_QUALITY))
        put("useHevc", useHevc)
        put("capFps30", capFps30)
        put("audioBitrate", audioBitrate.coerceIn(32_000, 192_000))
    }

    companion object {
        const val MIN_QUALITY = 20
        const val MAX_QUALITY = 95
        const val MIN_VIDEO_BITRATE = 350_000
        const val MAX_VIDEO_BITRATE = 14_000_000
        private const val REF_PIXELS_720P = 1280.0 * 720.0
        private const val BASE_BITRATE_720P_30 = 2_200_000.0
        private const val HEVC_BITRATE_FACTOR = 0.65

        fun fromJson(obj: JSONObject?): CompressionConfig? {
            if (obj == null) return null
            val q = obj.optInt("qualityPercent", CompressionPreset.BALANCED.qualityPercent)
                .coerceIn(MIN_QUALITY, MAX_QUALITY)
            val shortSide = obj.optInt("maxShortSide", CompressionPreset.BALANCED.maxShortSide)
                .coerceAtLeast(0)
            return CompressionConfig(
                maxShortSide = shortSide,
                qualityPercent = q,
                useHevc = obj.optBoolean("useHevc", false),
                capFps30 = obj.optBoolean("capFps30", shortSide in 1..720 || q <= 70),
                audioBitrate = obj.optInt("audioBitrate", audioBitrateForQuality(q))
                    .coerceIn(32_000, 192_000),
            )
        }

        fun audioBitrateForQuality(qualityPercent: Int): Int = when {
            qualityPercent >= 78 -> 128_000
            qualityPercent >= 55 -> 96_000
            else -> 64_000
        }

        fun defaultCapFps30(maxShortSide: Int, qualityPercent: Int): Boolean =
            maxShortSide in 1..720 || qualityPercent <= 70

        private fun even(value: Int): Int = (value.coerceAtLeast(2) / 2) * 2

        /**
         * 按短边等比缩小分辨率，绝不放大，并保证输出为偶数像素尺寸。
         * displayWidth / displayHeight 需为已考虑旋转方向后的显示尺寸。
         */
        fun targetDimensions(
            displayWidth: Int,
            displayHeight: Int,
            maxShortSide: Int,
        ): Pair<Int, Int> {
            val safeW = even(displayWidth)
            val safeH = even(displayHeight)
            if (maxShortSide <= 0) return safeW to safeH
            val shortSide = min(safeW, safeH)
            if (shortSide <= maxShortSide) return safeW to safeH
            val scale = maxShortSide.toDouble() / shortSide.toDouble()
            return even((safeW * scale).roundToInt()) to even((safeH * scale).roundToInt())
        }

        /**
         * 计算智能防膨胀目标视频码率：
         * 1. 按目标分辨率像素（次线性 0.82 次幂）、画质偏好、帧率与编码效率计算基准码率；
         * 2. 与原视频真实码率对比封顶，避免低码率片源越压越大。
         */
        fun targetVideoBitrate(
            targetWidth: Int,
            targetHeight: Int,
            sourceBitrate: Int,
            sourceFps: Float,
            config: CompressionConfig,
        ): Int {
            val pixels = (targetWidth.coerceAtLeast(2).toDouble() * targetHeight.coerceAtLeast(2))
            val pixelFactor = (pixels / REF_PIXELS_720P).pow(0.82)
            val q = config.qualityPercent.coerceIn(MIN_QUALITY, MAX_QUALITY)
            val qualityMultiplier = 0.35 + (q / 100.0).pow(1.45) * 1.10
            val cleanFps = if (sourceFps.isFinite() && sourceFps > 1f) sourceFps.coerceIn(15f, 60f) else 30f
            val effectiveFps = if (config.capFps30 && cleanFps > 30f) 30f else cleanFps
            val fpsFactor = if (effectiveFps > 30f) 1.0 + ((effectiveFps - 30f) / 30f) * 0.30 else 1.0
            val codecFactor = if (config.useHevc) HEVC_BITRATE_FACTOR else 1.0

            val desired = (BASE_BITRATE_720P_30 * pixelFactor * qualityMultiplier * fpsFactor * codecFactor)
                .roundToInt()

            val capped = if (sourceBitrate > 0) {
                val ratioCap = if (config.useHevc) 0.62 else 0.85
                val maxAllowed = (sourceBitrate * ratioCap).roundToInt().coerceAtLeast(MIN_VIDEO_BITRATE)
                min(desired, maxAllowed)
            } else {
                desired
            }
            return capped.coerceIn(MIN_VIDEO_BITRATE, MAX_VIDEO_BITRATE)
        }

        /** 目标音频码率：绝不超过原音轨码率，避免低码率录音体积膨胀。 */
        fun targetAudioBitrate(sourceAudioBitrate: Int, config: CompressionConfig): Int {
            val desired = config.audioBitrate.coerceIn(32_000, 192_000)
            return if (sourceAudioBitrate > 0) {
                min(desired, sourceAudioBitrate).coerceIn(32_000, 192_000)
            } else {
                desired
            }
        }

        /** 是否需要对高帧率视频降帧至 30fps。 */
        fun shouldDropTo30Fps(sourceFps: Float, config: CompressionConfig): Boolean =
            config.capFps30 && sourceFps.isFinite() && sourceFps > 33f

        /** 由文件总大小和时长反推视频轨估算码率（当容器缺少 KEY_BIT_RATE 时使用）。 */
        fun estimateSourceVideoBitrate(
            fileSizeBytes: Long,
            durationMs: Long,
            audioBitrate: Int = 128_000,
        ): Int {
            if (fileSizeBytes <= 0L || durationMs <= 0L) return 0
            val totalBps = (fileSizeBytes * 8_000L / durationMs).coerceAtLeast(0L)
            val estAudio = if (audioBitrate > 0) audioBitrate.toLong() else 128_000L
            val videoBps = (totalBps - estAudio).coerceAtLeast(totalBps * 80L / 100L)
            return videoBps.coerceIn(100_000L, 120_000_000L).toInt()
        }

        data class FileSpec(
            val sizeBytes: Long,
            val durationMs: Long,
            val effectiveDurationMs: Long,
            val displayWidth: Int,
            val displayHeight: Int,
            val fps: Float,
            val isAudio: Boolean,
        )

        data class SizeEstimate(
            val originalBytes: Long,
            val estimatedBytes: Long,
            val savedPercent: Int,
            val littleRoomToShrink: Boolean,
        )

        /** 根据已选文件列表实时预估压缩前后总体积与节省比例。 */
        fun estimateBatchSize(files: List<FileSpec>, config: CompressionConfig): SizeEstimate? {
            if (files.isEmpty()) return null
            var totalOriginal = 0L
            var totalEstimated = 0L
            for (f in files) {
                if (f.sizeBytes <= 0L || f.durationMs <= 0L) return null
                val effMs = f.effectiveDurationMs.coerceIn(1L, f.durationMs)
                val keepRatio = effMs.toDouble() / f.durationMs.toDouble()
                val origForKept = (f.sizeBytes * keepRatio).toLong().coerceAtLeast(1L)
                totalOriginal += origForKept

                if (f.isAudio) {
                    val srcBps = (f.sizeBytes * 8_000L / f.durationMs).toInt().coerceAtLeast(32_000)
                    val dstBps = targetAudioBitrate(srcBps, config)
                    val est = (dstBps.toLong() * effMs / 8_000L * 103L / 100L).coerceAtLeast(1L)
                    totalEstimated += min(origForKept, est)
                } else {
                    val w = if (f.displayWidth > 0) f.displayWidth else 1920
                    val h = if (f.displayHeight > 0) f.displayHeight else 1080
                    val (dstW, dstH) = targetDimensions(w, h, config.maxShortSide)
                    val srcAudio = 128_000
                    val srcVideoBps = estimateSourceVideoBitrate(f.sizeBytes, f.durationMs, srcAudio)
                    val dstVideoBps = targetVideoBitrate(dstW, dstH, srcVideoBps, f.fps, config)
                    val dstAudioBps = targetAudioBitrate(srcAudio, config)
                    val est = ((dstVideoBps.toLong() + dstAudioBps.toLong()) * effMs / 8_000L * 103L / 100L)
                        .coerceAtLeast(1L)
                    totalEstimated += min(origForKept, est)
                }
            }
            if (totalOriginal <= 0L) return null
            val savedPct = (((totalOriginal - totalEstimated).toDouble() / totalOriginal.toDouble()) * 100.0)
                .roundToInt()
                .coerceIn(0, 99)
            return SizeEstimate(
                originalBytes = totalOriginal,
                estimatedBytes = totalEstimated,
                savedPercent = savedPct,
                littleRoomToShrink = savedPct < 10,
            )
        }

        @Volatile
        private var cachedHevcSupport: Boolean? = null

        /** 检测本机是否具备硬件 H.265 (HEVC) 视频编码器，结果缓存以零开销复用。 */
        fun supportsHardwareHevc(): Boolean {
            cachedHevcSupport?.let { return it }
            val supported = try {
                val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
                list.codecInfos.any { info ->
                    info.isEncoder &&
                        info.isHardwareAccelerated &&
                        info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, ignoreCase = true) }
                }
            } catch (_: Throwable) {
                false
            }
            cachedHevcSupport = supported
            return supported
        }
    }
}
