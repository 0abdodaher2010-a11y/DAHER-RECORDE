package com.daher.recorder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.util.Random
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class SmoothnessTest {
    /** Frame distances in the video, in steps of the target rate, for a screen with wobbling frame times. */
    private fun steps(screenHz: Double, fps: Int, wobbleMs: Double, seconds: Int = 20): List<Int> {
        val pacer = FramePacer(fps)
        val random = Random(1)
        val placed = (0 until (screenHz * seconds).toInt()).map { i ->
            pacer.place((i * 1e9 / screenHz + random.nextDouble() * wobbleMs * 1e6).toLong() + 5_000_000_000L)
        }.filter { it >= 0 }
        return placed.zipWithNext { a, b -> Math.round((b - a) / (1e9 / fps)).toInt() }
    }

    @Test
    fun everyScreenRateGivesEvenVideo() {
        // Screen rate, video rate, and wobble. Every pair must give one frame on each step.
        val cases = listOf(
            Triple(60.0, 60, 4.0), Triple(120.0, 60, 2.0), Triple(120.0, 30, 2.0), Triple(90.0, 30, 2.0),
            Triple(60.0, 30, 4.0), Triple(90.0, 90, 3.0), Triple(120.0, 120, 2.0), Triple(144.0, 60, 1.0)
        )
        for ((hz, fps, wobble) in cases) {
            val all = steps(hz, fps, wobble)
            val uneven = all.count { it != 1 }
            assertTrue("$hz Hz to $fps fps: $uneven of ${all.size} steps are uneven", uneven <= all.size / 100)
        }
    }

    @Test
    fun ninetyHertzToSixtyLosesNoStep() {
        assertTrue(steps(90.0, 60, 1.0).all { it == 1 })
    }

    @Test
    fun screenThatIsNotExactlySixtyHertzSkipsOnlyNowAndThen() {
        for (hz in listOf(59.94, 60.2, 60.5)) {
            val all = steps(hz, 60, 3.0, seconds = 60)
            assertTrue("$hz Hz: ${all.count { it != 1 }}", all.count { it != 1 } <= 60)
            assertTrue(all.all { it in 1..2 })
        }
    }

    @Test
    fun slowGameKeepsItsRealTiming() {
        val pacer = FramePacer(60)
        val times = (0 until 100).map { it * 25_000_000L } // 40 frames per second
        times.forEach { assertTrue(Math.abs(pacer.place(it) - it) <= 9_000_000) }
    }

    @Test
    fun slowingDownContinuesInOrder() {
        val pacer = FramePacer(60)
        var last = -1L
        for (i in 0 until 240) {
            if (i == 120) pacer.slowTo(30)
            val time = pacer.place(i * 16_666_667L)
            if (time < 0) continue
            assertTrue(time > last)
            if (i > 125) assertEquals(33_333_333.0, (time - last).toDouble(), 2.0)
            last = time
        }
    }

    @Test
    fun loadMonitorOnlyReactsToLastingOverload() {
        fun run(took: (Int) -> Long): Int {
            val monitor = LoadMonitor()
            return (0 until 600).count { monitor.onFrame(it * 16_666_667L, took(it), 16_666_667L) }
        }
        assertEquals(0, run { 4_000_000 })
        assertEquals(0, run { if (it in 100..140) 50_000_000 else 4_000_000 })
        assertTrue(run { 21_000_000 } >= 1)
    }

    @Test
    fun longScreenIsShrunkUntilAFullHdEncoderCanFollow() {
        val fullHd60 = 8_160L * 60 // Blocks of 16x16 per second
        fun ok(s: VideoSpec) = ((s.width + 15) / 16).toLong() * ((s.height + 15) / 16) * s.fps <= fullHd60
        val all = VideoSpecs.candidates(1080, 2400, 1080, 60, VideoOrientation.LANDSCAPE, 2)
        assertTrue("The full screen size is too much for it", !ok(all.first()))
        val chosen = all.first(::ok)
        assertEquals(60, chosen.fps)
        assertTrue("Lost too much detail: $chosen", chosen.height >= 940)
        assertEquals(2400.0 / 1080, chosen.width.toDouble() / chosen.height, 0.01)
    }

    @Test
    fun highProfileLevelsFollowTheStandard() {
        assertEquals(0x2000, AvcLevels.lowestFor(VideoSpec(1920, 1080, 60), 16_000_000)) // 4.2
        assertEquals(0x800, AvcLevels.lowestFor(VideoSpec(1920, 1080, 30), 10_000_000)) // 4
        assertEquals(0x8000, AvcLevels.lowestFor(VideoSpec(1080, 2400, 60), 16_000_000)) // 5.1
    }

    @Test
    fun soundStaysWithThePicture() {
        val chunk = 23_219L
        // The phone clock and the sound clock differ a little, readings are up to 30 ms late,
        // and once half a second of sound is lost.
        val clock = AudioClock(chunk)
        val random = Random(2)
        var real = 0.0
        var worst = 0L
        for (i in 0 until 40_000) {
            if (i == 5_000) real += 500_000
            real += chunk * 1.0002
            val correction = clock.correction(real.toLong() + (random.nextDouble() * 30_000).toLong())
            if (correction < 0) continue
            repeat((correction / chunk).toInt()) { clock.advance() }
            if (i > 5_050) worst = maxOf(worst, Math.abs(clock.timeUs - real.toLong()))
            clock.advance()
        }
        assertTrue("Sound was off by $worst us", worst < 80_000)
    }

    @Test
    fun soundThatIsOnTimeIsNeverTouched() {
        val clock = AudioClock(23_219)
        val random = Random(3)
        for (i in 0 until 10_000) {
            assertEquals(0, clock.correction(i * 23_219L + random.nextInt(35_000)))
            clock.advance()
        }
    }

    @Test
    fun pausesAreLeftOutOfPositions() {
        val timeline = Timeline(1_000)
        timeline.pause(3_000)
        assertEquals(2_000, timeline.positionAt(9_000))
        timeline.resume(10_000)
        assertEquals(3_000, timeline.positionAt(11_000))
        timeline.pause(12_000)
        assertEquals(4_000, timeline.positionAt(50_000))
        assertEquals(2_000, timeline.positionAt(5_000))
    }

    @Test
    fun nothingAfterStoppingIsRecorded() {
        val timeline = Timeline(0)
        timeline.end(5_000_000)
        assertEquals(5_000_000, timeline.map(5_000_000))
        assertEquals(-1, timeline.map(5_100_000))
        assertEquals(5_000_000, timeline.positionAt(5_000_000))
    }

    // ---- last 90 seconds

    private val folder = File(System.getProperty("java.io.tmpdir")!!)

    private fun fill(size: Int, seed: Long) = ByteBuffer.allocate(size).apply {
        while (remaining() >= 8) putLong(seed)
        while (hasRemaining()) put(seed.toByte())
        flip()
    }

    /** One second of video (30 frames, the first one a key frame) with sound in between. */
    private fun ReplayBuffer.addSecond(second: Int, frameBytes: Int = 3_000) {
        for (i in 0 until 30) {
            val us = second * 1_000_000L + i * 33_333
            add(true, fill(if (i == 0) frameBytes * 4 else frameBytes, us), us, i == 0)
            add(false, fill(371, us + 1), us + 1, true)
        }
    }

    private fun check(buffer: ReplayBuffer, clip: ReplayBuffer.Clip) {
        assertTrue(clip.entries.first { it.video }.key)
        val target = ByteBuffer.allocate(20_000)
        for (entry in clip.entries) {
            assertTrue(buffer.read(entry, target))
            assertEquals("Wrong data at ${entry.ptsUs}", fill(entry.size, entry.ptsUs), target)
        }
        listOf(true, false).forEach { kind ->
            val times = clip.entries.filter { it.video == kind }.map { it.ptsUs }
            assertEquals(times.sorted(), times)
        }
    }

    @Test
    fun savesExactlyTheTimeBeforeThePress() {
        val window = 90_000_000L
        ReplayBuffer(folder, ReplayBuffer.capacityFor(30 * 3_800 * 8L, window), window).use { buffer ->
            for (second in 0 until 400) {
                buffer.addSecond(second)
                if (second % 50 != 49) continue
                val pressed = second * 1_000_000L + 500_000
                val clip = buffer.select(pressed)!!
                check(buffer, clip)
                assertTrue("Contains something after the press", clip.entries.all { it.ptsUs <= pressed })
                assertTrue(pressed - clip.entries.last().ptsUs < 40_000)
                if (second < 90) {
                    assertTrue(!clip.complete)
                    assertEquals(0, clip.startUs)
                } else {
                    assertTrue(clip.complete)
                    assertTrue("${pressed - clip.startUs}", pressed - clip.startUs in 90_000_000L..91_000_000L)
                }
            }
        }
    }

    @Test
    fun tooLittleSpaceGivesAShorterButCorrectClip() {
        ReplayBuffer(folder, 1_000_000, 90_000_000).use { buffer ->
            for (second in 0 until 100) buffer.addSecond(second)
            val clip = buffer.select(100_000_000)!!
            assertTrue(!clip.complete)
            check(buffer, clip)
        }
    }

    @Test
    fun nothingIsSavedWithoutAKeyFrame() {
        ReplayBuffer(folder, 1_000_000, 90_000_000).use { buffer ->
            assertNull(buffer.select(1))
            buffer.add(true, fill(100, 5), 5, false)
            assertNull(buffer.select(10))
            buffer.add(true, fill(100, 20), 20, true)
            assertNull(buffer.select(10))
            assertNotNull(buffer.select(30))
        }
    }

    @Test
    fun recordingContinuesWhileClipsAreRead() {
        val window = 10_000_000L
        ReplayBuffer(folder, ReplayBuffer.capacityFor(30 * 3_800 * 8L, window), window).use { buffer ->
            val second = AtomicLong(0)
            val stop = AtomicBoolean(false)
            val writer = Thread {
                while (!stop.get()) {
                    buffer.addSecond(second.getAndIncrement().toInt())
                    Thread.sleep(2) // 500 times faster than a real recording
                }
            }
            writer.start()
            while (second.get() < 20) Thread.sleep(1)
            var good = 0
            var overtaken = 0
            val target = ByteBuffer.allocate(20_000)
            repeat(200) {
                val clip = buffer.select(second.get() * 1_000_000L)!!
                for (entry in clip.entries) {
                    if (!buffer.read(entry, target)) {
                        overtaken++ // Reported, never silently wrong.
                        break
                    }
                    assertEquals(fill(entry.size, entry.ptsUs), target)
                    good++
                }
            }
            stop.set(true)
            writer.join()
            println("read $good samples, overtaken $overtaken times")
            assertTrue(good > 1_000)
        }
    }

    @Test
    fun ringSpaceNeverHandsOutUsedBytes() {
        val ring = RingSpace(1_000)
        val random = Random(4)
        val used = ArrayDeque<LongRange>()
        repeat(50_000) {
            val size = 1 + random.nextInt(300)
            var offset = ring.reserve(size)
            while (offset < 0) {
                ring.freeOldest()
                used.removeFirst()
                offset = ring.reserve(size)
            }
            val piece = offset until offset + size
            assertTrue(piece.last < 1_000 && used.none { it.first <= piece.last && piece.first <= it.last })
            used.addLast(piece)
        }
    }

    @Test
    fun queueKeepsOrderAndReportsWhenItIsFull() {
        val queue = SampleQueue(100_000)
        val reader = Thread {
            for (i in 0 until 20_000) {
                val sample = queue.take()
                check(sample.ptsUs == i.toLong() && sample.data == fill(sample.data.remaining(), i.toLong()))
                queue.done(sample)
            }
        }
        var problem: Throwable? = null
        reader.setUncaughtExceptionHandler { _, e -> problem = e }
        reader.start()
        val random = Random(5)
        for (i in 0 until 20_000) {
            assertTrue(queue.put(true, fill(1 + random.nextInt(9_000), i.toLong()), i.toLong(), false, 5_000))
        }
        reader.join()
        assertNull(problem)
        while (queue.put(true, fill(9_000, 1), 1, false, 0)) Unit
        assertTrue(!queue.put(true, fill(9_000, 1), 1, false, 20))
    }
}
