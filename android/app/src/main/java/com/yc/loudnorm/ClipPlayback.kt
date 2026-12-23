package com.yc.loudnorm

/**
 * 播放器异步定位时仍可能上报跳转前的位置，甚至落在切点前一帧。
 * 同一时间只提交一次定位，等回调后再推进时间线，已跨过的切点不再触发跳转。
 */
internal class ClipPlayback {
    var playing = false
        private set
    var positionMs = 0L
        private set
    private var seekingTo: Long? = null

    fun play(ranges: List<ClipRange>, fromMs: Long): Long? {
        val range = ranges.firstOrNull { fromMs < it.endMs - 100L }
        positionMs = if (range == null) ranges.first().startMs else maxOf(fromMs, range.startMs)
        playing = true
        return requestSeek()
    }

    private fun requestSeek(): Long? {
        if (seekingTo != null) return null
        seekingTo = positionMs
        return positionMs
    }

    /** 旧定位结束时，若用户已暂停、拖动又点播放，只补发最后一次请求。 */
    fun seekCompleted(): Long? {
        val target = seekingTo ?: return null
        seekingTo = null
        return if (playing && positionMs != target) requestSeek() else null
    }

    fun advance(ranges: List<ClipRange>, playerMs: Long): Long? {
        if (!playing || seekingTo != null || playerMs < positionMs) return null
        val range = ranges.firstOrNull { it.endMs > playerMs }
        if (range == null) {
            positionMs = ranges.last().endMs
            pause()
        } else if (playerMs < range.startMs) {
            positionMs = range.startMs
            return requestSeek()
        } else {
            positionMs = playerMs
        }
        return null
    }

    fun pause() {
        playing = false
    }

    fun reset() {
        pause()
        seekingTo = null
    }
}
