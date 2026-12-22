package com.yc.loudnorm

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.*

/** voicee 柔和降调。只改写本次任务解码的临时 44.1 kHz 双声道浮点 PCM。 */
internal class GentlePitch {
    companion object {
        private const val HOP = 440
        private const val PAD = 120 * HOP
        private const val STEP = 500 * HOP
        private const val FRAME_BYTES = 8
        private val hz = doubleArrayOf(207.0, 250.0, 350.0, 480.0, 720.0, 1150.0)
        private val semitones = doubleArrayOf(0.0, 1.0, 2.0, 3.0, 4.0, 4.5)
    }

    data class Summary(
        val totalSeconds: Double,
        val shiftedSeconds: Double,
        val avgSemitones: Double,
        val maxSemitones: Double,
        val avgSourceHz: Double,
    ) {
        val shiftedPercent: Int
            get() = if (totalSeconds > 0.0) {
                ((shiftedSeconds / totalSeconds) * 100.0).roundToInt().coerceIn(0, 100)
            } else 0
    }

    private val detector = PitchDetector()

    /** 保留未修改的前后文，跨块沿用同一读取位置，输出帧数始终等于输入帧数。 */
    fun process(file: File, progress: (Double) -> Unit): Summary {
        RandomAccessFile(file, "rw").use { pcm ->
            val length = pcm.length()
            require(length > 0 && length % FRAME_BYTES == 0L) { "柔和降调未取得完整音频" }
            val total = length / FRAME_BYTES
            val source = FloatArray((STEP + 2 * PAD) * 2)
            val filtered = FloatArray(source.size)
            val band = DoubleArray(STEP + 2 * PAD)
            val reader = CycleReader()
            val bytes = ByteBuffer.allocate((STEP + PAD) * FRAME_BYTES).order(ByteOrder.LITTLE_ENDIAN)
            val samples = bytes.asFloatBuffer()
            var position = 0L
            var buffered = PAD
            var shiftedSamples = 0L
            var weightedShiftSum = 0.0
            var weightedLogHzSum = 0.0
            var maxSemitones = 0.0
            while (position < total) {
                val count = min(STEP.toLong(), total - position).toInt()
                val frames = count + 2 * PAD
                val readAt = position + buffered - PAD
                val take = min(total - readAt, (frames - buffered).toLong()).toInt()
                pcm.seek(readAt * FRAME_BYTES)
                pcm.readFully(bytes.array(), 0, take * FRAME_BYTES)
                samples.rewind()
                samples.get(source, buffered * 2, take * 2)
                source.fill(0f, (buffered + take) * 2, frames * 2)

                val curves = curves(detector.analyse(source, frames))
                var sampleIndex = 0
                while (sampleIndex < count) {
                    val stepSamples = min(HOP, count - sampleIndex)
                    val rate = curves.at(curves.rate, sampleIndex)
                    val shiftSemitones = if (rate < 0.99999) -12.0 * log2(rate) else 0.0
                    if (shiftSemitones >= 0.05) {
                        val sourceHz = curves.at(curves.typical, sampleIndex).coerceIn(190.0, 1150.0)
                        shiftedSamples += stepSamples
                        weightedShiftSum += shiftSemitones * stepSamples
                        weightedLogHzSum += ln(sourceHz) * stepSamples
                        if (shiftSemitones > maxSemitones) maxSemitones = shiftSemitones
                    }
                    sampleIndex += stepSamples
                }
                source.copyInto(filtered, endIndex = frames * 2)
                if (curves.amount.any { it > 0 }) soften(filtered, frames, curves, band)
                samples.rewind()
                reader.render(filtered, count, curves, samples)
                pcm.seek(position * FRAME_BYTES)
                pcm.write(bytes.array(), 0, count * FRAME_BYTES)
                position += count
                progress(position.toDouble() / total)
                if (position < total) {
                    buffered = buffered + take - count
                    source.copyInto(source, 0, count * 2, (count + buffered) * 2)
                }
            }
            return Summary(
                totalSeconds = total / 44100.0,
                shiftedSeconds = shiftedSamples / 44100.0,
                avgSemitones = if (shiftedSamples > 0L) weightedShiftSum / shiftedSamples else 0.0,
                maxSemitones = maxSemitones,
                avgSourceHz = if (shiftedSamples > 0L) exp(weightedLogHzSum / shiftedSamples) else 0.0,
            )
        }
    }

    private fun vote(x: DoubleArray, radius: Int, minimum: Int) = DoubleArray(x.size) { i ->
        var sum = 0.0
        for (j in i - radius..i + radius) sum += x[j.coerceIn(0, x.lastIndex)]
        if (sum >= minimum) 1.0 else 0.0
    }

    private fun smooth(x: DoubleArray, sigma: Double): DoubleArray {
        val radius = (4 * sigma).roundToInt()
        val weights = DoubleArray(2 * radius + 1) { exp(-.5 * ((it - radius) / sigma).pow(2)) }
        val norm = weights.sum()
        return DoubleArray(x.size) { i ->
            var sum = 0.0
            for (k in weights.indices) sum += weights[k] * x[(i + k - radius).coerceIn(0, x.lastIndex)]
            sum / norm
        }
    }

    private class Curves(
        val amount: DoubleArray,
        val rate: DoubleArray,
        val period: DoubleArray,
        val typical: DoubleArray,
    ) {
        fun at(values: DoubleArray, sample: Int): Double {
            val pos = sample + PAD - 2 * HOP
            val k = pos / HOP
            return values[k] + (values[k + 1] - values[k]) * (pos % HOP) / HOP
        }
    }

    /** 用慢速基频曲线决定降调量，快速曲线只用于寻找相邻波形周期。 */
    private fun curves(tracks: PitchDetector.Tracks): Curves {
        val active = vote(tracks.upper, 3, 4)
        val voice = vote(active, 9, 1)
        val bass = vote(vote(tracks.bass, 2, 3), 4, 1)
        for (i in voice.indices) voice[i] *= 1 - bass[i]
        val amount = smooth(voice, 4.0)
        val weighted = DoubleArray(active.size) { active[it] * ln(tracks.pitch[it].coerceIn(190.0, 1150.0)) }
        fun center(sigma: Double): DoubleArray {
            val sum = smooth(weighted, sigma)
            val weight = smooth(active, sigma)
            return DoubleArray(sum.size) { exp(sum[it] / max(weight[it], 1e-7)).coerceIn(190.0, 1150.0) }
        }
        val typical = center(25.0)
        val period = center(1.2)
        val rate = DoubleArray(active.size)
        for (i in active.indices) {
            amount[i] = ((amount[i] - .04) / .92).coerceIn(0.0, 1.0)
            period[i] = 44100 / period[i]
            val f = typical[i]
            var j = 1
            while (j < hz.lastIndex && f > hz[j]) j++
            val u = ((f - hz[j - 1]) / (hz[j] - hz[j - 1])).coerceIn(0.0, 1.0)
            val shift = semitones[j - 1] + u * (semitones[j] - semitones[j - 1])
            rate[i] = 2.0.pow(-shift * amount[i] / 12)
        }
        return Curves(amount, rate, period, typical)
    }

    /** 3–8 kHz 二阶 Butterworth 带通，正反向各滤一次，轻微削弱高音中的刺耳部分。 */
    private fun soften(x: FloatArray, frames: Int, curves: Curves, band: DoubleArray) {
        for (channel in 0..1) {
            for (i in 0 until frames) band[i] = x[2 * i + channel].toDouble()
            for (pass in 0..1) {
                var z1 = 0.0
                var z2 = 0.0
                var z3 = 0.0
                var z4 = 0.0
                for (index in 0 until frames) {
                    val i = if (pass == 0) index else frames - 1 - index
                    val a = .08315986992995225 * band[i]
                    val b = a + z1
                    z1 = 2 * a + .7789948385871924 * b + z2
                    z2 = a - .5190460192141092 * b
                    val y = b + z3
                    z3 = -2 * b + 1.5150030887393455 * y + z4
                    z4 = b - .7086282831253684 * y
                    band[i] = y
                }
            }
            for (i in PAD - 1024 until frames - PAD + 1024) {
                val gain = curves.at(curves.amount, i - PAD)
                val k = 2 * i + channel
                x[k] = (x[k] - .115 * gain * band[i]).toFloat()
            }
        }
    }

    /** 两声道共用周期和交叉淡化位置，避免立体声漂移。 */
    private class CycleReader {
        private var offset = 0.0
        private var jump = 0.0
        private var step = 0
        private var length = 0

        private fun sample(x: FloatArray, t: Double, channel: Int): Float {
            val n = t.toInt()
            val u = (t - n).toFloat()
            val a = 2 * n + channel
            val d = x[a + 2] - x[a]
            val bend = (1 - u) * (x[a] - x[a - 2] - d) + u * (d - x[a + 4] + x[a + 2])
            return x[a] + u * (d + (1 - u) * .5f * bend)
        }

        private fun period(x: FloatArray, pos: Int, estimate: Int): Double {
            val width = estimate.coerceIn(64, 220)
            fun score(lag: Int): Double {
                var aa = 1e-18
                var bb = 1e-18
                var ab = 0.0
                for (k in -width / 2 until width step 2) {
                    val a = (pos + k) * 2
                    val b = a + 2 * lag
                    aa += x[a] * x[a] + x[a + 1] * x[a + 1]
                    bb += x[b] * x[b] + x[b + 1] * x[b + 1]
                    ab += x[a] * x[b] + x[a + 1] * x[b + 1]
                }
                val dev = (lag - estimate).toDouble() / estimate
                return ab / sqrt(aa * bb) - dev * dev
            }
            var best = estimate
            var high = -2.0
            val radius = estimate / 4
            for (i in estimate - radius..estimate + radius step 3) {
                val v = score(i)
                if (v > high) { high = v; best = i }
            }
            val coarse = best
            for (i in coarse - 3..coarse + 3) {
                val v = score(i)
                if (v > high) { high = v; best = i }
            }
            val left = score(best - 1)
            val right = score(best + 1)
            return best + (.5 * (right - left) / max(1e-10, 2 * high - left - right)).coerceIn(-.5, .5)
        }

        fun render(x: FloatArray, count: Int, curves: Curves, output: java.nio.FloatBuffer) {
            for (i in 0 until count) {
                val rate = curves.at(curves.rate, i)
                val pos = PAD + i + offset
                if (length == 0 && rate < .99999) {
                    val cycle = curves.at(curves.period, i).roundToInt().coerceIn(38, 245)
                    if (offset < -.30 * cycle) {
                        jump = period(x, pos.toInt(), cycle)
                        length = (1.65 * jump).toInt().coerceIn(50, 480)
                        step = 0
                    }
                }
                if (length > 0) {
                    val u = (++step).toDouble() / length
                    val w = (u * u * (3 - 2 * u)).toFloat()
                    for (c in 0..1) {
                        output.put((1 - w) * sample(x, pos, c) + w * sample(x, pos + jump, c))
                    }
                    if (step == length) {
                        offset += jump
                        length = 0
                    }
                } else if (rate == 1.0 && offset == 0.0) {
                    val index = 2 * (PAD + i)
                    output.put(x[index]).put(x[index + 1])
                } else {
                    for (c in 0..1) output.put(sample(x, pos, c))
                    if (rate >= .99999) offset -= offset.coerceIn(-.03, .03)
                }
                offset += rate - 1
            }
        }
    }
}
