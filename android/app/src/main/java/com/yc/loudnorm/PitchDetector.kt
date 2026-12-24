package com.yc.loudnorm

import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.*

/** 44.1 kHz 双声道，约每 10 ms 用 40 ms 的 Hann 窗估计一次基频。 */
internal class PitchDetector : AutoCloseable {
    companion object {
        private const val N = 1024
        private const val WINDOW = 441
        private const val RATE = 11025.0
        private const val CENTER_TAP = .250159141

        // voicee 的 resample_poly(1, 4) 对称低通核，从中心向外，省略每四项中的零。
        private val taps = doubleArrayOf(
            .224908143, .158369022, .074135705, -.043494436, -.050471106, -.030033588,
            .022320837, .027647433, .017243085, -.013606373, -.017172134, -.010855772,
            .008698814, .011012871, .006966729, -.005554971, -.006995819, -.004394791,
            .003438490, .004278789, .002651273, -.002006531, -.002447708, -.001483013,
            .001063080, .001254633, .000731629, -.000475417, -.000525792, -.000282649,
        )
        // 预计算每个抽头在交错立体声数组中的下标偏移，消除内层循环除法。
        private val tapOffsets = IntArray(taps.size) { (it + it / 3 + 1) * 2 }
        private val window = DoubleArray(WINDOW) { .5 - .5 * cos(2 * PI * it / (WINDOW - 1)) }
        private val windowCorr = DoubleArray(157) { lag ->
            (lag until WINDOW).sumOf { window[it] * window[it - lag] }
        }
        private val penalty = DoubleArray(157) { .06 * log2((it + 1) / 9.0) }
        private val cosTable = DoubleArray(N / 2) { cos(2 * PI * it / N) }
        private val sinTable = DoubleArray(N / 2) { sin(2 * PI * it / N) }
        private val reversed = IntArray(N) { Integer.reverse(it) ushr 22 }
    }

    private class Scratch {
        val re = DoubleArray(N)
        val im = DoubleArray(N)

        /** 左右声道分别放在实部与虚部，正负频率的平均功率即两声道功率之和。 */
        fun fft() {
            val re = this.re
            val im = this.im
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
            // half == 1：旋转因子恒为 (1, 0)，免乘法展开。
            var i1 = 0
            while (i1 < N) {
                val r0 = re[i1]; val r1 = re[i1 + 1]
                val m0 = im[i1]; val m1 = im[i1 + 1]
                re[i1] = r0 + r1; re[i1 + 1] = r0 - r1
                im[i1] = m0 + m1; im[i1 + 1] = m0 - m1
                i1 += 2
            }
            // half == 2：旋转因子分别为 (1, 0) 与 (0, 1)，免三角乘法展开。
            var i2 = 0
            while (i2 < N) {
                val r0 = re[i2]; val r2 = re[i2 + 2]
                val m0 = im[i2]; val m2 = im[i2 + 2]
                re[i2] = r0 + r2; re[i2 + 2] = r0 - r2
                im[i2] = m0 + m2; im[i2 + 2] = m0 - m2

                val r1 = re[i2 + 1]; val r3 = re[i2 + 3]
                val m1 = im[i2 + 1]; val m3 = im[i2 + 3]
                re[i2 + 1] = r1 + m3; re[i2 + 3] = r1 - m3
                im[i2 + 1] = m1 - r3; im[i2 + 3] = m1 + r3
                i2 += 4
            }
            var half = 4
            while (half < N) {
                val step = half shl 1
                val stride = N / step
                if (half <= 32) {
                    for (k in 0 until half) {
                        val c = cosTable[k * stride]
                        val s = sinTable[k * stride]
                        var i = k
                        while (i < N) {
                            val j = i + half
                            val rj = re[j]; val ij = im[j]
                            val a = c * rj + s * ij
                            val b = c * ij - s * rj
                            re[j] = re[i] - a
                            im[j] = im[i] - b
                            re[i] += a
                            im[i] += b
                            i += step
                        }
                    }
                } else {
                    var start = 0
                    while (start < N) {
                        for (k in 0 until half) {
                            val i = start + k
                            val j = i + half
                            val c = cosTable[k * stride]
                            val s = sinTable[k * stride]
                            val rj = re[j]; val ij = im[j]
                            val a = c * rj + s * ij
                            val b = c * ij - s * rj
                            re[j] = re[i] - a
                            im[j] = im[i] - b
                            re[i] += a
                            im[i] += b
                        }
                        start += step
                    }
                }
                half = step
            }
        }

        fun analyseRange(samples: DoubleArray, tracks: Tracks, fromFrame: Int, toFrame: Int) {
            val re = this.re
            val im = this.im
            val win = window
            val corr = windowCorr
            val pen = penalty
            val pitchArr = tracks.pitch
            val upperArr = tracks.upper
            val bassArr = tracks.bass
            val corr0 = corr[0]
            val energyFloor = 1.2589254e-6 * corr0 * N

            for (frame in fromFrame until toFrame) {
                var p = frame * 220
                var winEnergy = 0.0
                for (i in 0 until WINDOW) {
                    val w = win[i]
                    val r = samples[p] * w
                    val m = samples[p + 1] * w
                    re[i] = r
                    im[i] = m
                    winEnergy += r * r + m * m
                    p += 2
                }
                // 纯静音帧直接跳过两次 1024 点 FFT，输出与完整计算完全一致。
                if (winEnergy <= 1e-12) continue

                re.fill(0.0, WINDOW)
                im.fill(0.0, WINDOW)
                fft()
                var peak = 0
                var low = 1e-10
                var band = 1e-10
                var energy = 0.0
                for (k in 0..N / 2) {
                    val j = (N - k) and (N - 1)
                    val rk = re[k]; val ik = im[k]
                    val rj = re[j]; val ij = im[j]
                    val power = (rk * rk + ik * ik + rj * rj + ij * ij) * .5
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
                val scale = corr0 / (re[0] + 1e-12 * N)
                for (i in corr.indices) re[i] *= scale / corr[i]
                var best = 0
                var score = Double.NEGATIVE_INFINITY
                for (i in 9..154) {
                    val v = re[i]
                    if (v < re[i - 1] || v < re[i + 1]) continue
                    val candidate = v - pen[i]
                    if (candidate > score) {
                        best = i
                        score = candidate
                    }
                }
                if (best == 0) continue
                val left = re[best - 1]
                val right = re[best + 1]
                val delta = .5 * (left - right) / min(left - 2 * re[best] + right, -1e-8)
                val pitch = RATE / (best + delta.coerceIn(-.5, .5))
                pitchArr[frame] = pitch
                // 中值滤波填补短暂的漏检时，仍需使用这一帧的音高估计。
                if (re[best] <= .66 || energy <= energyFloor) continue
                val bassDb = 10 * log10(low / band)
                if (pitch > 207 && peak * RATE / N > 200 && (pitch < 320 || bassDb < -9)) {
                    upperArr[frame] = 1.0
                }
                if (pitch < 185 && bassDb > -15) bassArr[frame] = 1.0
            }
        }
    }

    private val workerCount = Runtime.getRuntime().availableProcessors().coerceIn(1, 4)
    private val scratches = Array(workerCount) { Scratch() }
    private var pool: ExecutorService? = null
    private var downsampleBuf = DoubleArray(0)

    private fun workerPool(): ExecutorService {
        pool?.let { return it }
        return Executors.newFixedThreadPool(workerCount - 1) { work ->
            Thread(work, "Loudnorm:Pitch").apply { isDaemon = true }
        }.also { pool = it }
    }

    private fun downsample(input: FloatArray, frames: Int, fromOutFrame: Int): DoubleArray {
        val outFrames = (frames + 3) / 4
        val needed = outFrames * 2
        if (downsampleBuf.size < needed) downsampleBuf = DoubleArray(needed)
        val output = downsampleBuf
        val limit = frames * 2
        val offsets = tapOffsets
        val weights = taps
        val tapCount = weights.size

        val safeStart = max(fromOutFrame, min(outFrames, 10))
        val safeEnd = max(safeStart, min(outFrames, (frames - 40) / 4 + 1))

        fun boundary(f: Int) {
            val cL = f * 8
            val cR = cL + 1
            var sL = input[cL] * CENTER_TAP
            var sR = input[cR] * CENTER_TAP
            for (j in 0 until tapCount) {
                val d = offsets[j]
                val w = weights[j]
                if (cL >= d) {
                    sL += w * input[cL - d]
                    sR += w * input[cR - d]
                }
                if (cR + d < limit) {
                    sL += w * input[cL + d]
                    sR += w * input[cR + d]
                }
            }
            val outIdx = f * 2
            output[outIdx] = sL
            output[outIdx + 1] = sR
        }

        for (f in fromOutFrame until safeStart) boundary(f)
        // 内部区域无越界检查，左右声道同循环且利用核对称性减半乘法次数。
        for (f in safeStart until safeEnd) {
            val cL = f * 8
            val cR = cL + 1
            var sL = input[cL] * CENTER_TAP
            var sR = input[cR] * CENTER_TAP
            for (j in 0 until tapCount) {
                val d = offsets[j]
                val w = weights[j]
                sL += w * (input[cL - d] + input[cL + d])
                sR += w * (input[cR - d] + input[cR + d])
            }
            val outIdx = f * 2
            output[outIdx] = sL
            output[outIdx + 1] = sR
        }
        for (f in safeEnd until outFrames) boundary(f)
        return output
    }

    data class Tracks(val pitch: DoubleArray, val upper: DoubleArray, val bass: DoubleArray)

    fun analyse(
        input: FloatArray,
        frames: Int,
        reuseFrom: Tracks? = null,
        reuseOffset: Int = 0,
        reuseCount: Int = 0,
    ): Tracks {
        val outFrames = (frames + 3) / 4
        val count = (outFrames - WINDOW) / 110 + 1
        val tracks = Tracks(DoubleArray(count), DoubleArray(count), DoubleArray(count))
        val reused = if (reuseFrom != null && reuseCount > 0) {
            min(reuseCount, min(count, reuseFrom.pitch.size - reuseOffset)).coerceAtLeast(0)
        } else 0
        if (reused > 0 && reuseFrom != null) {
            reuseFrom.pitch.copyInto(tracks.pitch, 0, reuseOffset, reuseOffset + reused)
            reuseFrom.upper.copyInto(tracks.upper, 0, reuseOffset, reuseOffset + reused)
            reuseFrom.bass.copyInto(tracks.bass, 0, reuseOffset, reuseOffset + reused)
        }
        val remaining = count - reused
        if (remaining <= 0) return tracks

        val samples = downsample(input, frames, reused * 110)
        if (workerCount <= 1 || remaining < 128) {
            scratches[0].analyseRange(samples, tracks, reused, count)
            return tracks
        }

        val executor = workerPool()
        val latch = CountDownLatch(workerCount - 1)
        val failure = AtomicReference<Throwable?>(null)
        val chunk = (remaining + workerCount - 1) / workerCount
        for (w in 1 until workerCount) {
            val from = reused + w * chunk
            val to = min(count, from + chunk)
            if (from >= to) {
                latch.countDown()
                continue
            }
            executor.execute {
                try {
                    scratches[w].analyseRange(samples, tracks, from, to)
                } catch (t: Throwable) {
                    failure.compareAndSet(null, t)
                } finally {
                    latch.countDown()
                }
            }
        }
        scratches[0].analyseRange(samples, tracks, reused, min(count, reused + chunk))
        latch.await()
        failure.get()?.let { throw it }
        return tracks
    }

    override fun close() {
        pool?.shutdownNow()
        pool = null
    }
}
