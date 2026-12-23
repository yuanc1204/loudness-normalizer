package com.yc.loudnorm

import java.io.File
import kotlin.math.abs

/** 同一条处理时间线上的 EBU R128 累计值。静音和未产生的读数保持为空。 */
data class LoudnessReading(val integrated: Double? = null, val range: Double? = null) {
    companion object {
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
    }
}

enum class SaveLocation { DEFAULT, HIDDEN, CUSTOM }

data class ProcessingReport(
    val location: SaveLocation = SaveLocation.DEFAULT,
    val before: LoudnessReading? = null,
    val after: LoudnessReading? = null,
    val segments: Int = 0,
    val adjusted: Int = 0,
    val maxBoostDb: Double? = null,
    val shiftedPercent: Int? = null,
    val pitchChanged: Boolean = false,
    val rendered: Boolean = false,
    val elapsedMs: Long = 0,
)

/** 每个输出任务独享一个记录，裁剪、降调等子阶段共享它。发布成功后才生成不可变的成品快照。 */
internal class JobRecord(
    private val inputs: List<String>,
    location: SaveLocation = SaveLocation.DEFAULT,
) {
    private val started = System.nanoTime()
    var report = ProcessingReport(location = location)
        private set
    var output: ProcessedOutput? = null
        private set

    fun readScan(file: File): List<Engine.Pt> {
        val text = file.readText()
        // 最后一帧已有整段累计统计，直接复用扫描结果。
        report = report.copy(before = LoudnessReading.read(text.substringAfterLast("frame:").lineSequence()))
        return Engine.parseMetadata(text)
    }

    fun readFinal(file: File): Double? {
        val reading = if (file.exists()) file.useLines { LoudnessReading.read(it) } else null
        report = report.copy(after = reading)
        return reading?.integrated
    }

    fun markRendered() {
        report = report.copy(rendered = true)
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

    fun publish(name: String, uri: String, mimeType: String) {
        output = ProcessedOutput(
            name, uri, mimeType, mimeType.startsWith("audio/"), inputs,
            report.copy(elapsedMs = (System.nanoTime() - started) / 1_000_000),
        )
    }
}
