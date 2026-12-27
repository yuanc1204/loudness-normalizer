package com.yc.loudnorm

import java.io.File
import kotlin.math.abs

/** 同一条处理时间线上的 EBU R128 累计值。静音和未产生的读数保持为空。 */
data class LoudnessReading(val integrated: Double? = null, val range: Double? = null) {
    companion object {
        private val LOUDNORM_OUTPUT_I = Regex(""""output_i"\s*:\s*"([^"]+)"""")
        private val LOUDNORM_OUTPUT_LRA = Regex(""""output_lra"\s*:\s*"([^"]+)"""")
        private val EBUR128_SUMMARY_I = Regex("""\bI:\s*(-?\d+(?:\.\d+)?)\s+LUFS\b""")
        private val EBUR128_SUMMARY_LRA = Regex("""\bLRA:\s*(-?\d+(?:\.\d+)?)\s+LU\b""")

        fun read(lines: Sequence<String>): LoudnessReading {
            var integrated: Double? = null
            var range: Double? = null
            for (line in lines) {
                when {
                    line.startsWith("lavfi.r128.I=") -> integrated = line.substringAfter('=')
                        .trim().toDoubleOrNull()?.takeIf { it.isFinite() && it > -70.0 }
                    line.startsWith("lavfi.r128.LRA=") -> range = line.substringAfter('=')
                        .trim().toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 }
                }
            }
            return LoudnessReading(integrated, range.takeIf { integrated != null })
        }

        /** 直接从 loudnorm=print_format=json 的输出日志解析成品响度，免去尾部二次 ebur128 扫描与写盘。 */
        fun readLoudnormJson(text: String): LoudnessReading {
            val integrated = LOUDNORM_OUTPUT_I.findAll(text).lastOrNull()
                ?.groupValues?.get(1)?.trim()?.toDoubleOrNull()
                ?.takeIf { it.isFinite() && it > -70.0 }
            val range = LOUDNORM_OUTPUT_LRA.findAll(text).lastOrNull()
                ?.groupValues?.get(1)?.trim()?.toDoubleOrNull()
                ?.takeIf { it.isFinite() && it >= 0.0 }
            return LoudnessReading(integrated, range.takeIf { integrated != null })
        }

        /** 从 ebur128=peak=none:framelog=quiet 结尾的 Summary 日志解析成品响度与动态范围。 */
        fun readEbur128Summary(text: String): LoudnessReading {
            val integrated = EBUR128_SUMMARY_I.findAll(text).lastOrNull()
                ?.groupValues?.get(1)?.toDoubleOrNull()
                ?.takeIf { it.isFinite() && it > -70.0 }
            val range = EBUR128_SUMMARY_LRA.findAll(text).lastOrNull()
                ?.groupValues?.get(1)?.toDoubleOrNull()
                ?.takeIf { it.isFinite() && it >= 0.0 }
            return LoudnessReading(integrated, range.takeIf { integrated != null })
        }
    }
}

enum class SaveLocation { DEFAULT, HIDDEN, CUSTOM }

data class ProcessingReport(
    val location: SaveLocation = SaveLocation.DEFAULT,
    val mode: ProcessingMode = ProcessingMode.LOUDNORM,
    val before: LoudnessReading? = null,
    val after: LoudnessReading? = null,
    val segments: Int = 0,
    val adjusted: Int = 0,
    val maxBoostDb: Double? = null,
    val shiftedPercent: Int? = null,
    val pitchChanged: Boolean = false,
    val compressed: Boolean = false,
    val originalBytes: Long? = null,
    val outputBytes: Long? = null,
    val elapsedMs: Long = 0,
) {
    /** 压缩节省百分比（0..99），未变小或缺少体积数据时返回 null。 */
    val savedPercent: Int?
        get() {
            val orig = originalBytes?.takeIf { it > 0L } ?: return null
            val out = outputBytes?.takeIf { it > 0L } ?: return null
            if (out >= orig) return null
            return (((orig - out).toDouble() / orig.toDouble()) * 100.0).toInt().coerceIn(0, 99)
        }
}

/** 每个输出任务独享一个记录，裁剪、降调、压缩等子阶段共享它。发布成功后才生成不可变的成品快照。 */
internal class JobRecord(
    private val inputs: List<String>,
    location: SaveLocation = SaveLocation.DEFAULT,
    mode: ProcessingMode = ProcessingMode.LOUDNORM,
    compressed: Boolean = false,
    originalBytes: Long? = null,
) {
    private val started = System.nanoTime()
    var report = ProcessingReport(
        location = location,
        mode = mode,
        compressed = compressed,
        originalBytes = originalBytes?.takeIf { it > 0L },
    )
        private set
    var output: ProcessedOutput? = null
        private set

    fun readScan(file: File): List<Engine.Pt> {
        var lastIntegrated: Double? = null
        var lastRange: Double? = null
        val points = file.bufferedReader().useLines { lines ->
            Engine.parseMetadata(lines.onEach { line ->
                when {
                    line.startsWith("frame:") -> {
                        lastIntegrated = null
                        lastRange = null
                    }
                    line.startsWith("lavfi.r128.I=") -> lastIntegrated = line.substringAfter('=')
                        .trim().toDoubleOrNull()?.takeIf { it.isFinite() && it > -70.0 }
                    line.startsWith("lavfi.r128.LRA=") -> lastRange = line.substringAfter('=')
                        .trim().toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 }
                }
            })
        }
        // 流式单遍同时取得时间线和最后一帧的整段累计统计，避免大文件整份读入内存。
        report = report.copy(before = LoudnessReading(lastIntegrated, lastRange.takeIf { lastIntegrated != null }))
        return points
    }

    fun readFinal(file: File): Double? {
        val reading = if (file.exists()) file.useLines { LoudnessReading.read(it) } else null
        report = report.copy(after = reading)
        return reading?.integrated
    }

    fun readFinalLoudnorm(logText: String): Double? {
        val reading = LoudnessReading.readLoudnormJson(logText)
        report = report.copy(after = reading)
        return reading.integrated
    }

    fun readFinalEbur128(logText: String): Double? {
        val reading = LoudnessReading.readEbur128Summary(logText)
        report = report.copy(after = reading)
        return reading.integrated
    }

    fun setPitch(summary: GentlePitch.Summary) {
        report = report.copy(
            shiftedPercent = summary.shiftedPercent,
            pitchChanged = summary.shiftedSeconds >= 0.1 && summary.maxSemitones >= 0.05,
        )
    }

    fun setSegments(segments: List<Engine.Seg>) {
        report = report.copy(
            segments = segments.size,
            adjusted = segments.count { abs(it.g) >= 0.5 },
            maxBoostDb = segments.maxOfOrNull { it.g }?.takeIf { it >= 0.5 },
        )
    }

    fun publish(name: String, uri: String, mimeType: String, outputBytes: Long? = null) {
        output = ProcessedOutput(
            name, uri, mimeType, mimeType.startsWith("audio/"), inputs,
            report.copy(
                outputBytes = outputBytes?.takeIf { it > 0L } ?: report.outputBytes,
                elapsedMs = (System.nanoTime() - started) / 1_000_000,
            ),
        )
    }
}
