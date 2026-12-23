package com.yc.loudnorm

import org.junit.Assert.*
import org.junit.Test

class ClipPlaybackTest {
    private val kept = listOf(ClipRange(0, 900), ClipRange(3145, 4700), ClipRange(5400, 6000))

    @Test fun playImmediatelyAfterDeletingMiddleIgnoresOldFrames() {
        val playback = ClipPlayback()
        assertEquals(3145L, playback.play(kept, 3145))
        // 异步定位完成之前，播放器还在上报删掉的片段。
        assertNull(playback.advance(kept, 1550))
        assertNull(playback.seekCompleted())
        for (position in listOf(1550L, 3110L, 3133L, 3145L, 3190L)) {
            assertNull(playback.advance(kept, position))
        }
        assertEquals(3190L, playback.positionMs)
        assertTrue(playback.playing)
    }

    @Test fun seeksOnlyOnceAcrossEachGapThenStopsAtLastKeptFrame() {
        val playback = ClipPlayback()
        assertEquals(0L, playback.play(kept, 0))
        playback.seekCompleted()
        assertEquals(3145L, playback.advance(kept, 900))
        assertNull(playback.advance(kept, 944))
        playback.seekCompleted()
        assertNull(playback.advance(kept, 3130))
        assertEquals(5400L, playback.advance(kept, 4720))
        playback.seekCompleted()
        assertNull(playback.advance(kept, 6012))
        assertFalse(playback.playing)
        assertEquals(6000L, playback.positionMs)
        assertEquals(0L, playback.play(kept, playback.positionMs))
    }

    @Test fun repeatedPauseAndPlayWhileSeekingUsesLatestTarget() {
        val playback = ClipPlayback()
        assertEquals(3145L, playback.play(kept, 1900))
        playback.pause()
        assertNull(playback.play(kept, 3800))
        playback.pause()
        assertNull(playback.play(kept, 5600))
        assertEquals(5600L, playback.seekCompleted())
        playback.pause()
        assertNull(playback.seekCompleted())
        assertFalse(playback.playing)
        assertEquals(350L, playback.play(kept, 350))
    }

    @Test fun adjacentSplitsAreContinuousAndDeletedIntroIsSkipped() {
        val ranges = listOf(ClipRange(1670, 2200), ClipRange(2200, 3000))
        val playback = ClipPlayback()
        assertEquals(1670L, playback.play(ranges, 0))
        playback.seekCompleted()
        assertNull(playback.advance(ranges, 1650))
        assertNull(playback.advance(ranges, 2200))
        assertEquals(2200L, playback.positionMs)
        playback.reset()
        assertFalse(playback.playing)
        assertEquals(1670L, playback.play(ranges, 3000))
    }
}
