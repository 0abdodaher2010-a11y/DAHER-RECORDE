package com.daher.recorder

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RecorderLogicTest {
    @Test
    fun timelineCutsOutPauses() {
        val timeline = Timeline(1_000)
        timeline.pause(2_000)
        assertEquals(-1, timeline.map(999))
        assertEquals(900, timeline.map(1_900)) // Late frame from before the pause.
        assertEquals(-1, timeline.map(2_500))
        timeline.resume(5_000)
        assertEquals(-1, timeline.map(4_999))
        assertEquals(1_000, timeline.map(5_000))
        timeline.pause(6_000)
        timeline.resume(7_000)
        assertEquals(2_500, timeline.map(7_500))
    }

    @Test
    fun redmiNote14ProScreenKeepsItsShape() {
        val best = VideoSpecs.candidates(1080, 2400, 1080, 60, VideoOrientation.LANDSCAPE, 2).first()
        assertEquals(VideoSpec(2400, 1080, 60), best)
    }

    @Test
    fun candidatesGetEasierAndAreAligned() {
        val specs = VideoSpecs.candidates(1220, 2712, 1440, 120, VideoOrientation.AUTO, 16)
        assertTrue(specs.all { it.width % 16 == 0 && it.height % 16 == 0 && it.width < it.height })
        assertEquals(120, specs.first().fps)
        assertEquals(24, specs.last().fps)
        assertTrue(specs.last().width < specs.first().width)
        assertTrue("never upscale", specs.first().width <= 1232)
    }

    @Test
    fun mixingClipsInsteadOfOverflowing() {
        val stereo = shortArrayOf(100, -100, 32_000, -32_000)
        mixMicInto(stereo, shortArrayOf(50, 5_000), 2)
        assertArrayEquals(shortArrayOf(150, -50, 32_767, -27_000), stereo)
    }

    @Test
    fun bitrateChoicesReallyDiffer() {
        val spec = VideoSpec(2400, 1080, 60)
        val rates = listOf(Bitrate.LOW, Bitrate.MEDIUM, Bitrate.AUTO, Bitrate.HIGH).map(spec::bitRate)
        assertEquals(rates.distinct().sorted(), rates)
    }

    @Test
    fun typedNamesBecomeSafeFileNames() {
        assertEquals("ماتش ببجي.mp4", VideoNames.toFileName("  ماتش ببجي "))
        assertEquals("a.mp4", VideoNames.toFileName("a.mp4"))
        assertEquals("etcpasswd.mp4", VideoNames.toFileName("../etc/passwd"))
        assertEquals(84, VideoNames.toFileName("x".repeat(500))!!.length)
        listOf("", "   ", "..", "///", ".mp4").forEach { assertEquals(null, VideoNames.toFileName(it)) }
    }
}
