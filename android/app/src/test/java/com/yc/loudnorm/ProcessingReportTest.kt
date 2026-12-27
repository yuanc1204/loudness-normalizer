package com.yc.loudnorm

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ProcessingReportTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun usesCumulativeEbur128ReadingsAndIsolatesParallelOutputs() {
        val input = folder.newFile().apply {
            writeText("""
                frame:0 pts:0 pts_time:0
                lavfi.r128.I=-70.000
                lavfi.r128.LRA=0.000
                frame:59   pts:260190  pts_time:5.9
                lavfi.r128.M=-21.753
                lavfi.r128.S=-21.753
                lavfi.r128.I=-21.760
                lavfi.r128.LRA=4.200
                lavfi.r128.LRA.high=-20.000
            """.trimIndent())
        }
        val output = folder.newFile().apply {
            writeText("lavfi.r128.I=-25.000\nlavfi.r128.I=-18.230\nlavfi.r128.LRA=3.00")
        }
        val audio = JobRecord(listOf("audio"))
        val video = JobRecord(listOf("clip"))
        assertEquals(2, audio.readScan(input).size)
        audio.setSegments(listOf(Engine.Seg(0.0, 10.0, 3.5), Engine.Seg(10.0, 18.0, -0.2)))
        audio.setPitch(GentlePitch.Summary(18.0, 4.5, 1.5, 3.0, 290.0))
        video.publish("same.mp4", "file:1", "video/mp4")
        assertEquals(-18.23, audio.readFinal(output)!!, 0.001)
        audio.publish("same.m4a", "file:2", "audio/mp4")
        val report = audio.output!!.report
        assertEquals(LoudnessReading(-21.76, 4.2), report.before)
        assertEquals(LoudnessReading(-18.23, 3.0), report.after)
        assertEquals(1, report.adjusted)
        assertEquals(2, report.segments)
        assertEquals(3.5, report.maxBoostDb!!, 0.001)
        assertEquals(25, report.shiftedPercent)
        assertTrue(audio.output!!.isAudio)
        assertFalse(video.output!!.isAudio)
        assertNull(video.output!!.report.before)
        assertNull(video.output!!.report.shiftedPercent)
    }

    @Test fun silenceAndInvalidStatisticsDoNotBecomeFakeMeasurements() {
        for (value in listOf("-70.000", "-inf", "NaN", "Infinity", "")) {
            assertEquals(LoudnessReading(), LoudnessReading.read(sequenceOf(
                "lavfi.r128.I=$value", "lavfi.r128.LRA=0.000",
            )))
            assertEquals(LoudnessReading(), LoudnessReading.readLoudnormJson("""
                {
                    "output_i" : "$value",
                    "output_lra" : "0.00"
                }
            """.trimIndent()))
        }
    }

    @Test fun readsLoudnormJsonOutputAndSamplePeaks() {
        val log = """
            [Parsed_loudnorm_2 @ 0x1] {
                "input_i" : "-24.65",
                "output_i" : "-15.98",
                "output_tp" : "-1.52",
                "output_lra" : "4.30",
                "normalization_type" : "linear"
            }
        """.trimIndent()
        val record = JobRecord(listOf("video"))
        assertEquals(-15.98, record.readFinalLoudnorm(log)!!, 0.001)
        assertEquals(LoudnessReading(-15.98, 4.30), record.report.after)

        val scan = folder.newFile().apply {
            writeText("""
                frame:0 pts:0 pts_time:0.1
                lavfi.r128.M=-20.0
                lavfi.r128.S=-20.0
                lavfi.r128.I=-20.0
                lavfi.r128.LRA=2.5
                lavfi.r128.sample_peaks_ch0=0.100
                lavfi.r128.sample_peak=0.100
            """.trimIndent())
        }
        val pts = record.readScan(scan)
        assertEquals(1, pts.size)
        assertEquals(-19.5, pts[0].tp, 0.01)
        assertEquals(LoudnessReading(-20.0, 2.5), record.report.before)

        val filter = Engine.buildFilter(
            -16.0, "volume=volume=1.0", Engine.Measured("-20.00", "5.00", "-5.00", "-30.00"),
            printJson = true,
        )
        assertTrue(filter.endsWith(":print_format=json"))
    }

    @Test fun appliesLinearOffsetAndReadsEbur128Summary() {
        val baseKnots = Engine.makeKnots(listOf(Engine.Seg(0.0, 10.0, 4.0), Engine.Seg(10.0, 20.0, -2.0)))
        val measured = Engine.Measured("-17.50", "3.20", "-4.00", "-27.50")
        val shifted = Engine.applyLinearOffset(baseKnots, -16.0, measured)
        assertEquals(5.5, shifted.first().second, 0.001)
        assertEquals(-0.5, shifted.last().second, 0.001)

        // 静音不叠加整体偏移
        val silent = Engine.applyLinearOffset(baseKnots, -16.0, Engine.Measured("-70.00", "0.00", "-99.00", "-80.00"))
        assertEquals(baseKnots, silent)

        val linearFilter = Engine.buildLinearFilter("volume=volume=1.5", measureFinal = true)
        assertEquals("volume=volume=1.5,alimiter=limit=0.891:level=false:asc=true,ebur128=peak=none:framelog=quiet", linearFilter)

        val summary = """
            [Parsed_ebur128_2 @ 0x1] Summary:
              Integrated loudness:
                I:         -15.9 LUFS
                Threshold: -25.9 LUFS
              Loudness range:
                LRA:         3.9 LU
                Threshold: -35.9 LUFS
                LRA low:   -18.0 LUFS
                LRA high:  -14.1 LUFS
        """.trimIndent()
        val record = JobRecord(listOf("v"))
        assertEquals(-15.9, record.readFinalEbur128(summary)!!, 0.001)
        assertEquals(LoudnessReading(-15.9, 3.9), record.report.after)
        assertEquals(LoudnessReading(), LoudnessReading.readEbur128Summary("I: -70.0 LUFS\nLRA: 0.0 LU"))
    }

    @Test fun progressNeverRegressesOrShowsCompleteBeforePublication() {
        val a = JobProgress("A", emptyList()).advance(.64)
        val b = JobProgress("B", emptyList()).advance(.24)
        assertSame(a, a.advance(.35))
        assertEquals(64, a.percent)
        assertEquals(24, b.percent)
        assertEquals(99, b.advance(1.2).percent)
        val failed = b.finish(null, false)
        assertSame(failed, failed.advance(1.0))
        assertFalse(failed.success)
        assertFalse(failed.cancelled)
        assertEquals(24, failed.percent)
    }

    @Test fun cancellationKeepsPublishedConcatAndOnlyRetriesUnfinishedInputs() {
        val joined = JobRecord(listOf("a", "b"))
        joined.publish("result.mp4", "file:1", "video/mp4")
        val first = JobProgress("combined", emptyList()).finish(joined.output, true)
        val other = JobProgress("other", emptyList()).advance(.34).finish(null, true)
        assertTrue(first.success)
        assertFalse(first.cancelled)
        assertEquals(100, first.percent)
        assertTrue(other.cancelled)
        assertEquals(34, other.percent)
        val result = BatchResult(false, "", true, listOfNotNull(first.output, other.output))
        assertEquals(listOf("file:1"), result.outputs.map { it.uriText })
        assertEquals(listOf("c"), listOf("a", "b", "c").filterNot { it in result.completedInputs() })
    }

    @Test fun compressionReportTracksOriginalAndOutputSizes() {
        val record = JobRecord(
            inputs = listOf("big.mp4"),
            mode = ProcessingMode.COMPRESS,
            compressed = true,
            originalBytes = 400_000_000L,
        )
        record.publish("big_压缩.mp4", "file:out", "video/mp4", outputBytes = 100_000_000L)
        val report = record.output!!.report
        assertEquals(ProcessingMode.COMPRESS, report.mode)
        assertTrue(report.compressed)
        assertEquals(400_000_000L, report.originalBytes)
        assertEquals(100_000_000L, report.outputBytes)
        assertEquals(75, report.savedPercent)

        val noShrink = ProcessingReport(compressed = true, originalBytes = 10_000L, outputBytes = 12_000L)
        assertNull(noShrink.savedPercent)
    }
}
