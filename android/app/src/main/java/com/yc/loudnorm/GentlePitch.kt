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
        private const val STEP_HOPS = STEP / HOP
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

    /** 保留未修改的前后文，跨块沿用同一读取位置，输出帧数始终等于输入帧数。 */
    fun process(file: File, progress: (Double) -> Unit): Summary {
        PitchDetector().use { detector ->
            RandomAccessFile(file, "rw").use { pcm ->
                val length = pcm.length()
                require(length > 0 && length % FRAME_BYTES == 0L) { "柔和降调未取得完整音频" }
                val total = length / FRAME_BYTES
                val source = FloatArray((STEP + 2 * PAD) * 2)
                val filtered = FloatArray(source.size)
                val renderOut = FloatArray(STEP * 2)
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
                var prevTracks: PitchDetector.Tracks? = null
                var prevHadFullTail = false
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

                    val reuseCount = if (prevTracks != null && prevHadFullTail) {
                        (prevTracks.pitch.size - STEP_HOPS).coerceAtLeast(0)
                    } else 0
                    val tracks = detector.analyse(
                        input = source,
                        frames = frames,
                        reuseFrom = prevTracks,
                        reuseOffset = STEP_HOPS,
                        reuseCount = reuseCount,
                    )
                    prevTracks = tracks
                    prevHadFullTail = (count == STEP) && (buffered + take >= frames)

                    val curves = curves(tracks)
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

                    val activeFrom = ((PAD - 1024 - 2 * HOP) / HOP).coerceAtLeast(0)
                    val activeTo = ((frames - PAD + 1024 - 2 * HOP) / HOP + 2).coerceAtMost(curves.amount.size)
                    var needsSoften = false
                    for (idx in activeFrom until activeTo) {
                        if (curves.amount[idx] > 0.0) {
                            needsSoften = true
                            break
                        }
                    }
                    val renderSource = if (needsSoften) {
                        source.copyInto(filtered, endIndex = frames * 2)
                        soften(filtered, frames, curves, band)
                        filtered
                    } else {
                        source
                    }
                    reader.render(renderSource, count, curves, renderOut)
                    samples.rewind()
                    samples.put(renderOut, 0, count * 2)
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
        val applyStart = PAD - 1024
        val applyEnd = frames - PAD + 1024
        // 3–8 kHz 二阶 Butterworth 脉冲响应在 200 采样内已充分衰减，留 2048 采样热身区即可跳过多余重叠区计算。
        val filtStart = (applyStart - 2048).coerceAtLeast(0)
        val filtEnd = (applyEnd + 2048).coerceAtMost(frames)
        val amount = curves.amount
        val invHop = 1.0 / HOP
        for (channel in 0..1) {
            for (i in filtStart until filtEnd) band[i] = x[2 * i + channel].toDouble()
            for (pass in 0..1) {
                var z1 = 0.0
                var z2 = 0.0
                var z3 = 0.0
                var z4 = 0.0
                if (pass == 0) {
                    for (i in filtStart until filtEnd) {
                        val a = .08315986992995225 * band[i]
                        val b = a + z1
                        z1 = 2 * a + .7789948385871924 * b + z2
                        z2 = a - .5190460192141092 * b
                        val y = b + z3
                        z3 = -2 * b + 1.5150030887393455 * y + z4
                        z4 = b - .7086282831253684 * y
                        band[i] = y
                    }
                } else {
                    for (i in filtEnd - 1 downTo filtStart) {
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
            }
            var hopPos = applyStart - 2 * HOP
            var hopIdx = hopPos / HOP
            var rem = hopPos - hopIdx * HOP
            var g0 = amount[hopIdx]
            var dg = (amount[hopIdx + 1] - g0) * invHop
            for (i in applyStart until applyEnd) {
                val gain = g0 + dg * rem
                val k = 2 * i + channel
                x[k] = (x[k] - .115 * gain * band[i]).toFloat()
                if (++rem == HOP) {
                    rem = 0
                    hopIdx++
                    g0 = amount[hopIdx]
                    dg = (amount[hopIdx + 1] - g0) * invHop
                }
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
            val startK = -width / 2
            // 参考窗能量 aa 与 lag 无关，预先算一次即可省去约 1/3 内层乘加。
            var aa = 1e-18
            var k = startK
            while (k < width) {
                val a = (pos + k) * 2
                val x0 = x[a]
                val x1 = x[a + 1]
                aa += x0 * x0 + x1 * x1
                k += 2
            }
            val invEst = 1.0 / estimate
            fun score(lag: Int): Double {
                val lag2 = lag * 2
                var bb = 1e-18
                var ab = 0.0
                var kk = startK
                while (kk < width) {
                    val a = (pos + kk) * 2
                    val b = a + lag2
                    val ax0 = x[a]; val ax1 = x[a + 1]
                    val bx0 = x[b]; val bx1 = x[b + 1]
                    bb += bx0 * bx0 + bx1 * bx1
                    ab += ax0 * bx0 + ax1 * bx1
                    kk += 2
                }
                val dev = (lag - estimate) * invEst
                return ab / sqrt(aa * bb) - dev * dev
            }
            var best = estimate
            var high = -2.0
            val radius = estimate / 4
            var i = estimate - radius
            val coarseEnd = estimate + radius
            while (i <= coarseEnd) {
                val v = score(i)
                if (v > high) { high = v; best = i }
                i += 3
            }
            val coarse = best
            for (lag in coarse - 3..coarse + 3) {
                val v = score(lag)
                if (v > high) { high = v; best = lag }
            }
            val left = score(best - 1)
            val right = score(best + 1)
            return best + (.5 * (right - left) / max(1e-10, 2 * high - left - right)).coerceIn(-.5, .5)
        }

        fun render(x: FloatArray, count: Int, curves: Curves, output: FloatArray) {
            val rateArr = curves.rate
            val periodArr = curves.period
            val invHop = 1.0 / HOP
            var hopIdx = (PAD - 2 * HOP) / HOP
            var rem = 0
            var r0 = rateArr[hopIdx]
            var dr = (rateArr[hopIdx + 1] - r0) * invHop
            var outIdx = 0

            for (i in 0 until count) {
                val rate = r0 + dr * rem
                val pos = PAD + i + offset
                if (length == 0 && rate < .99999) {
                    val cycleVal = periodArr[hopIdx] + (periodArr[hopIdx + 1] - periodArr[hopIdx]) * rem * invHop
                    val cycle = cycleVal.roundToInt().coerceIn(38, 245)
                    if (offset < -.30 * cycle) {
                        jump = period(x, pos.toInt(), cycle)
                        length = (1.65 * jump).toInt().coerceIn(50, 480)
                        step = 0
                    }
                }
                if (length > 0) {
                    val u = (++step).toDouble() / length
                    val w = (u * u * (3 - 2 * u)).toFloat()
                    val iw = 1f - w
                    output[outIdx++] = iw * sample(x, pos, 0) + w * sample(x, pos + jump, 0)
                    output[outIdx++] = iw * sample(x, pos, 1) + w * sample(x, pos + jump, 1)
                    if (step == length) {
                        offset += jump
                        length = 0
                    }
                } else if (rate == 1.0 && offset == 0.0) {
                    val index = 2 * (PAD + i)
                    output[outIdx++] = x[index]
                    output[outIdx++] = x[index + 1]
                } else {
                    output[outIdx++] = sample(x, pos, 0)
                    output[outIdx++] = sample(x, pos, 1)
                    if (rate >= .99999) offset -= offset.coerceIn(-.03, .03)
                }
                offset += rate - 1
                if (++rem == HOP) {
                    rem = 0
                    hopIdx++
                    if (hopIdx + 1 < rateArr.size) {
                        r0 = rateArr[hopIdx]
                        dr = (rateArr[hopIdx + 1] - r0) * invHop
                    }
                }
            }
        }
    }
}
