package com.yc.loudnorm

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin

class GentlePitchTest {
    @get:Rule val folder = TemporaryFolder()

    private fun tone(hz: Int, frames: Int): ByteArray {
        val bytes = ByteBuffer.allocate(frames * 8).order(ByteOrder.LITTLE_ENDIAN)
        repeat(frames) {
            val sample = (.1 * sin(2 * PI * it * hz / 44100)).toFloat()
            bytes.putFloat(sample).putFloat(-sample)
        }
        return bytes.array()
    }

    @Test fun lowVoiceAndSilenceStayUnchanged() {
        for (hz in listOf(127, 0)) {
            val original = tone(hz, 275000)
            val file = folder.newFile()
            file.writeBytes(original)
            val summary = GentlePitch().process(file) {}
            assertArrayEquals(original, file.readBytes())
            assertEquals(0.0, summary.shiftedSeconds, 0.0)
            assertEquals(0.0, summary.maxSemitones, 0.0)
        }
    }

    @Test fun highToneKeepsStereoAndDurationAcrossBlocks() {
        val file = folder.newFile()
        val frames = 440100
        file.writeBytes(tone(700, frames))
        var progress = 0.0
        val summary = GentlePitch().process(file) {
            assertTrue(it > progress && it <= 1.0)
            progress = it
        }
        assertEquals(1.0, progress, 0.0)
        assertEquals(frames * 8L, file.length())
        assertTrue(summary.shiftedPercent >= 90)
        assertTrue(summary.avgSemitones in 3.5..4.5)
        assertTrue(summary.maxSemitones >= summary.avgSemitones)
        assertTrue(summary.avgSourceHz in 650.0..750.0)
        val data = ByteBuffer.wrap(file.readBytes()).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
        var previous = 0f
        var crossings = 0
        for (i in 0 until frames) {
            val left = data.get()
            val right = data.get()
            assertTrue(left.isFinite() && left == -right)
            // 一秒窗口跨越首个分块边界，检查瞬间跳变和降调后的基频。
            if (i in 197950 until 242050) {
                assertTrue(kotlin.math.abs(left - previous) < .014f)
                if (previous < 0 && left >= 0) crossings++
            }
            previous = left
        }
        assertEquals(559.0, crossings.toDouble(), 2.0)
    }

    @Test fun constantGainIsNeverResetByPlaceholderCommand() {
        val commands = folder.newFile()
        val knots = Engine.makeKnots(listOf(Engine.Seg(0.0, 10.0, 6.0)))
        assertEquals("volume=volume=1.995262", Engine.writeGainCmds(knots, commands))
        assertEquals(0L, commands.length())
    }
}
