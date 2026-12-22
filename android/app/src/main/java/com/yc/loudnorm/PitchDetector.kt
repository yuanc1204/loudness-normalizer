package com.yc.loudnorm

import kotlin.math.*

/** 44.1 kHz 双声道，约每 10 ms 用 40 ms 的 Hann 窗估计一次基频。 */
internal class PitchDetector {
    companion object {
        private const val N = 1024
        private const val WINDOW = 441
        private const val RATE = 11025.0

        // voicee 的 resample_poly(1, 4) 对称低通核，从中心向外，省略每四项中的零。
        private val taps = doubleArrayOf(
            .224908143, .158369022, .074135705, -.043494436, -.050471106, -.030033588,
            .022320837, .027647433, .017243085, -.013606373, -.017172134, -.010855772,
            .008698814, .011012871, .006966729, -.005554971, -.006995819, -.004394791,
            .003438490, .004278789, .002651273, -.002006531, -.002447708, -.001483013,
            .001063080, .001254633, .000731629, -.000475417, -.000525792, -.000282649,
        )
        private val window = DoubleArray(WINDOW) { .5 - .5 * cos(2 * PI * it / (WINDOW - 1)) }
        private val windowCorr = DoubleArray(157) { lag ->
            (lag until WINDOW).sumOf { window[it] * window[it - lag] }
        }
        private val penalty = DoubleArray(157) { .06 * log2((it + 1) / 9.0) }
        private val cosTable = DoubleArray(N / 2) { cos(2 * PI * it / N) }
        private val sinTable = DoubleArray(N / 2) { sin(2 * PI * it / N) }
        private val reversed = IntArray(N) { Integer.reverse(it) ushr 22 }
    }

    private val re = DoubleArray(N)
    private val im = DoubleArray(N)

    /** 左右声道分别放在实部与虚部，正负频率的平均功率即两声道功率之和。 */
    private fun fft() {
        for (i in 0 until N) {
            val j = reversed[i]
            if (j <= i) continue
            val a = re[i]
            val b = im[i]
            re[i] = re[j]
            im[i] = im[j]
            re[j] = a
            im[j] = b
        }
        var half = 1
        while (half < N) {
            val stride = N / (2 * half)
            for (start in 0 until N step 2 * half) {
                for (k in 0 until half) {
                    val i = start + k
                    val j = i + half
                    val c = cosTable[k * stride]
                    val s = sinTable[k * stride]
                    val a = c * re[j] + s * im[j]
                    val b = c * im[j] - s * re[j]
                    re[j] = re[i] - a
                    im[j] = im[i] - b
                    re[i] += a
                    im[i] += b
                }
            }
            half *= 2
        }
    }

    private fun downsample(input: FloatArray, frames: Int): DoubleArray {
        val output = DoubleArray((frames + 3) / 4 * 2)
        for (i in output.indices) {
            val center = (i / 2) * 8 + i % 2
            var sample = input[center] * .250159141
            for (j in taps.indices) {
                val d = (j + j / 3 + 1) * 2
                if (center >= d) sample += taps[j] * input[center - d]
                if (center + d < frames * 2) sample += taps[j] * input[center + d]
            }
            output[i] = sample
        }
        return output
    }

    data class Tracks(val pitch: DoubleArray, val upper: DoubleArray, val bass: DoubleArray)

    fun analyse(input: FloatArray, frames: Int): Tracks {
        val samples = downsample(input, frames)
        val count = (samples.size / 2 - WINDOW) / 110 + 1
        val tracks = Tracks(DoubleArray(count), DoubleArray(count), DoubleArray(count))
        for (frame in 0 until count) {
            for (i in window.indices) {
                val p = frame * 220 + i * 2
                re[i] = samples[p] * window[i]
                im[i] = samples[p + 1] * window[i]
            }
            re.fill(0.0, WINDOW)
            im.fill(0.0, WINDOW)
            fft()
            var peak = 0
            var low = 1e-10
            var band = 1e-10
            var energy = 0.0
            for (k in 0..N / 2) {
                val j = (N - k) % N
                val power = (re[k] * re[k] + im[k] * im[k] + re[j] * re[j] + im[j] * im[j]) * .5
                re[k] = power
                re[j] = power
                energy += power
                if (k < 180 && power > re[peak]) peak = k
                if (k in 6..21) low += power
                if (k in 6..184) band += power
            }
            // 对实对称功率谱再次做 FFT 得自相关，补偿窗函数随延迟衰减的影响。
            im.fill(0.0)
            fft()
            val scale = windowCorr[0] / (re[0] + 1e-12 * N)
            for (i in windowCorr.indices) re[i] *= scale / windowCorr[i]
            var best = 0
            var score = Double.NEGATIVE_INFINITY
            for (i in 9..154) {
                if (re[i] < re[i - 1] || re[i] < re[i + 1]) continue
                if (re[i] - penalty[i] > score) {
                    best = i
                    score = re[i] - penalty[i]
                }
            }
            if (best == 0) continue
            val left = re[best - 1]
            val right = re[best + 1]
            val delta = .5 * (left - right) / min(left - 2 * re[best] + right, -1e-8)
            val pitch = RATE / (best + delta.coerceIn(-.5, .5))
            tracks.pitch[frame] = pitch
            // 中值滤波填补短暂的漏检时，仍需使用这一帧的音高估计。
            if (re[best] <= .66 || energy / (windowCorr[0] * N) <= 1.2589254e-6) continue
            val bassDb = 10 * log10(low / band)
            if (pitch > 207 && peak * RATE / N > 200 && (pitch < 320 || bassDb < -9)) {
                tracks.upper[frame] = 1.0
            }
            if (pitch < 185 && bassDb > -15) tracks.bass[frame] = 1.0
        }
        return tracks
    }
}
