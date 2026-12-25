package com.daher.recorder

import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import com.daher.recorder.RecorderState.Phase
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.regex.Pattern
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

/** Drives the real app: opens it, accepts the system dialog, records, and inspects the saved video. */
@RunWith(AndroidJUnit4::class)
class RecordingTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext
    private val device = UiDevice.getInstance(instrumentation)
    private val texts get() = Settings.localized(context)
    private var tone: AudioTrack? = null

    @Before
    fun setUp() {
        device.wakeUp()
        shell("wm dismiss-keyguard")
        val permissions = listOf("RECORD_AUDIO", "POST_NOTIFICATIONS", "WRITE_EXTERNAL_STORAGE")
        if (Build.VERSION.SDK_INT >= 23) {
            permissions.forEach { shell("pm grant ${context.packageName} android.permission.$it") }
            shell("appops set ${context.packageName} SYSTEM_ALERT_WINDOW allow")
        }
        Settings(context).apply {
            quality = 480
            fps = 30
            audio = AudioMode.available.last()
            bitrate = Bitrate.AUTO
            orientation = VideoOrientation.AUTO
            floatingControls = true
            newestFirst = true
        }
    }

    @After
    fun tearDown() {
        tone?.release()
        // A failed test must not leave a recording running for the next one.
        if (onMain { RecorderState.phase } != Phase.IDLE) {
            context.startService(ScreenRecordService.command(context, ScreenRecordService.ACTION_STOP))
            waitUntil(WAIT) { onMain { RecorderState.phase } == Phase.IDLE }
        }
        OverlayControls.autoHideMs = 4_000
    }

    @Test
    fun opensAndSwitchesLanguage() {
        openApp()
        val before = texts.getString(R.string.start)
        device.findObject(By.text(texts.getString(R.string.switch_language))).click()
        instrumentation.waitForIdleSync()
        assertTrue(waitUntil(WAIT) { texts.getString(R.string.start) != before })
        assertNotNull(device.wait(Until.findObject(By.text(texts.getString(R.string.start))), WAIT))
        device.findObject(By.text(texts.getString(R.string.switch_language))).click()
        assertNotNull(device.wait(Until.findObject(By.text(before)), WAIT))
    }

    @Test
    fun recordsPausesResumesAndSaves() {
        startRecording()
        playTone()
        SystemClock.sleep(5_000)
        command(ScreenRecordService.ACTION_PAUSE_RESUME, Phase.PAUSED)
        SystemClock.sleep(4_000)
        command(ScreenRecordService.ACTION_PAUSE_RESUME, Phase.RECORDING)
        SystemClock.sleep(5_000)
        val shownMs = onMain { RecorderState.elapsedMs }
        stopRecording()
        checkVideo(shownMs)
    }

    @Test
    fun recordsLandscapeTwiceInARow() {
        Settings(context).orientation = VideoOrientation.LANDSCAPE
        repeat(2) {
            val before = videos().size
            startRecording()
            SystemClock.sleep(3_000)
            stopRecording()
            assertEquals("Older videos must stay", before + 1, videos().size)
            val (video, _) = tracks()
            assertTrue(video!!.getInteger(MediaFormat.KEY_WIDTH) > video.getInteger(MediaFormat.KEY_HEIGHT))
        }
    }

    private fun openApp() {
        val intent = context.packageManager.getLaunchIntentForPackage(context.packageName)!!
        context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        val shown = device.wait(Until.hasObject(By.pkg(context.packageName)), WAIT)
        assertTrue("App did not open", shown == true)
    }

    private fun startRecording() {
        openApp()
        val start = By.text(texts.getString(R.string.start))
        if (!device.wait(Until.hasObject(start), 5_000)) device.swipe(
            device.displayWidth / 2, device.displayHeight * 3 / 4, device.displayWidth / 2, device.displayHeight / 4, 20
        )
        device.wait(Until.findObject(start), WAIT).click()
        val allow = By.text(Pattern.compile("start now|start|share screen|start recording", Pattern.CASE_INSENSITIVE))
            .pkg(Pattern.compile("com\\.android\\.systemui.*"))
        val button = device.wait(Until.findObject(allow), WAIT)
        assertNotNull("System capture dialog did not appear", button)
        button.click()
        assertTrue("Recording did not start", waitUntil(WAIT) { onMain { RecorderState.phase } == Phase.RECORDING })
        if (Build.VERSION.SDK_INT >= 23) {
            assertTrue("The edge mark did not appear", device.wait(Until.hasObject(mark), WAIT))
            assertTrue("The controls did not hide", device.wait(Until.gone(stopControl), WAIT))
        }
    }

    private val mark get() = By.desc(texts.getString(R.string.show_controls))
    private val stopControl get() = By.desc(texts.getString(R.string.stop_short)).pkg(context.packageName)

    private fun showControls() {
        device.wait(Until.findObject(mark), WAIT).click()
        assertTrue("The controls did not open", device.wait(Until.hasObject(stopControl), WAIT))
    }

    /** The mark hides and shows the controls at the edge, and recording never stops because of it. */
    @Test
    fun edgeMarkHidesAndShowsControls() {
        startRecording()
        val bounds = device.findObject(mark).visibleBounds
        Log.i(TAG, "mark=$bounds screen=${device.displayWidth}x${device.displayHeight}")
        assertTrue("The mark is not at the edge: $bounds", bounds.right == device.displayWidth)
        assertTrue("The mark is too wide: $bounds", bounds.width() <= context.dp(18f) + 1)

        OverlayControls.autoHideMs = 60_000
        showControls()
        device.findObject(By.desc(texts.getString(R.string.pause)).pkg(context.packageName)).click()
        assertTrue(waitUntil(WAIT) { onMain { RecorderState.phase } == Phase.PAUSED })
        device.wait(Until.findObject(By.desc(texts.getString(R.string.resume))), WAIT).click()
        assertTrue(waitUntil(WAIT) { onMain { RecorderState.phase } == Phase.RECORDING })
        device.findObject(By.desc(texts.getString(R.string.hide_controls))).click()
        assertTrue("The arrow did not hide the controls", device.wait(Until.hasObject(mark), WAIT))

        OverlayControls.autoHideMs = 3_000
        device.findObject(mark).click()
        assertTrue("The controls did not hide by themselves", waitUntil(WAIT) { device.hasObject(mark) })
        val before = onMain { RecorderState.elapsedMs }
        SystemClock.sleep(2_000)
        assertTrue("Recording stopped with the controls", onMain { RecorderState.elapsedMs } > before)

        OverlayControls.autoHideMs = 60_000
        showControls()
        device.findObject(stopControl).click()
        assertTrue(waitUntil(WAIT) { onMain { RecorderState.phase } == Phase.IDLE })
        assertTrue("Nothing was saved", videos().first().dateMs > System.currentTimeMillis() - 60_000)
    }

    @Test
    fun edgeMarkFollowsRotationAndDragging() {
        startRecording()
        // Asks the window manager: on Android 6 accessibility loses a window that was moved across the screen.
        fun markBounds(): Rect {
            val window = shell("dumpsys window windows").substringAfter(" ${context.packageName}}:", "")
            val frame = Regex("\\bm?[fF]rame=\\[(-?\\d+),(-?\\d+)]\\[(-?\\d+),(-?\\d+)]").find(window)
                ?: return Rect(-1, -1, -1, -1)
            val (left, top, right, bottom) = frame.destructured
            return Rect(left.toInt(), top.toInt(), right.toInt(), bottom.toInt())
        }
        try {
            device.setOrientationLeft()
            assertTrue("Not at the edge in landscape", waitUntil(WAIT) {
                device.displayWidth > device.displayHeight && markBounds().right == device.displayWidth
            })
            // Android drops touches while it is still rotating, so a swipe may need another try.
            val snapped = (1..5).any { attempt ->
                val from = markBounds()
                val sent = from.left > 0 &&
                    device.swipe(from.centerX(), from.centerY(), 20, from.centerY(), 30)
                val moved = waitUntil(8_000) { markBounds().left == 0 }
                Log.i(TAG, "swipe $attempt from=$from sent=$sent now=${markBounds()}")
                moved
            }
            assertTrue("Did not snap to the left", snapped)
        } finally {
            device.setOrientationNatural()
        }
        assertTrue("Left the edge", waitUntil(WAIT) { markBounds().left == 0 })
        stopRecording()
        device.unfreezeRotation()
    }

    /** Short recordings one after another: stopping must never crash or lose a video. */
    @Test
    fun survivesManyShortRecordings() {
        val before = videos().size
        repeat(8) { round ->
            startRecording()
            SystemClock.sleep(500L * (round % 4 + 1))
            stopRecording()
            Log.i(TAG, "round $round saved, ${videos().first().durationMs} ms")
        }
        assertEquals(before + 8, videos().size)
    }

    @Test
    fun everyVideoHasAThumbnail() {
        val library = VideoLibrary(context)
        // The decoder of Android 6 holds back 17 frames, which is about half a second on a real phone.
        val without = videos().filter { it.durationMs > 0 && videoFrames(it) > 17 && library.thumbnail(it) == null }.map { "${it.fileName} ${it.durationMs} ms" }
        Log.i(TAG, "${videos().size} videos, without thumbnail: $without")
        assertTrue("$without", without.isEmpty())
    }

    private fun videos() = VideoLibrary(context).list(newestFirst = true)

    private fun tap(text: String) {
        val found = device.wait(Until.findObject(By.text(text)), WAIT)
        assertNotNull("Not on the screen: $text", found)
        found.click()
    }

    private fun tap(text: Int) = tap(texts.getString(text))

    /** Plays, renames, shares, sorts and deletes a new recording through the real screens. */
    @Test
    fun manageVideosInLibrary() {
        repeat(2) {
            startRecording()
            SystemClock.sleep(4_000)
            stopRecording()
        }
        val all = videos()
        val video = all[0]
        val older = all[1]
        assertTrue("No duration", video.durationMs > 1_000)
        val size = bytes(video)

        context.startActivity(
            Intent(context, VideosActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
        // Play inside the app.
        tap(video.title)
        assertTrue("Player did not open", device.wait(Until.hasObject(By.clazz("android.widget.SeekBar")), WAIT))
        assertTrue("The video does not advance", waitUntil(WAIT) {
            (device.findObject(By.text(Pattern.compile("\\d\\d:\\d\\d / .*")))?.text ?: "00:00").take(5) > "00:00"
        })
        device.pressBack()

        // An existing name is refused and both videos survive; then a new Arabic name is accepted.
        rename(older.title)
        tap(R.string.cancel)
        assertEquals(all.map { it.fileName }, videos().map { it.fileName })
        val newTitle = "ماتش ببجي " + System.currentTimeMillis() % 100_000
        rename("$newTitle/?")
        assertTrue("Not renamed", waitUntil(WAIT) { videos().any { it.title == newTitle } })
        val renamed = videos().first { it.title == newTitle }
        assertEquals("Renaming changed the video", size, bytes(renamed))
        assertEquals(all.size, videos().size)
        assertTrue("The list shows the old name", device.wait(Until.hasObject(By.text(newTitle)), WAIT))
        renamed.file?.let { assertTrue(it.isFile && !video.file!!.exists()) }

        // Share: the system chooser opens and the URI can be read.
        val uri = VideoLibrary(context).shareableUri(renamed)!!
        assertEquals("content", uri.scheme)
        assertEquals(size, context.contentResolver.openInputStream(uri)!!.use { it.readBytes().size.toLong() })
        tap(R.string.share_last)
        assertTrue("Share sheet did not open", waitUntil(WAIT) {
            device.currentPackageName != null && !device.hasObject(By.text(texts.getString(R.string.sort_oldest)))
        })
        device.pressBack()

        // Sorting.
        tap(R.string.sort_oldest)
        val oldest = videos().last()
        assertTrue("Not sorted", device.wait(Until.hasObject(By.text(oldest.title)), WAIT))
        tap(R.string.sort_newest)
        assertTrue("Not sorted back", device.wait(Until.hasObject(By.text(newTitle)), WAIT))

        // Deleting: cancel keeps the video, confirming removes only this one.
        tap(R.string.delete)
        assertNotNull(device.wait(Until.findObject(By.text(texts.getString(R.string.delete_question))), WAIT))
        tap(R.string.cancel)
        assertEquals(all.size, videos().size)
        tap(R.string.delete)
        assertNotNull(device.wait(Until.findObject(By.text(texts.getString(R.string.delete_question))), WAIT))
        device.findObject(By.res("android:id/button1")).click()
        assertTrue("Not deleted", waitUntil(WAIT) { videos().size == all.size - 1 })
        assertTrue("The wrong video was deleted", videos().any { it.key == older.key })
    }

    /** Opens the dialog of the first video, types [name] and saves. */
    private fun rename(name: String) {
        tap(R.string.rename)
        device.wait(Until.findObject(By.clazz("android.widget.EditText")), WAIT).text = name
        device.wait(Until.findObject(By.res("android:id/button1")), WAIT).click()
        SystemClock.sleep(2_000)
    }

    private fun bytes(recording: Recording): Long =
        context.contentResolver.openFileDescriptor(recording.source, "r")!!.use { it.statSize }

    private fun command(action: String, expected: Phase) {
        context.startService(ScreenRecordService.command(context, action))
        assertTrue("Not $expected", waitUntil(WAIT) { onMain { RecorderState.phase } == expected })
    }

    private fun stopRecording() {
        command(ScreenRecordService.ACTION_STOP, Phase.IDLE)
        assertTrue("Nothing was saved", videos().first().dateMs > System.currentTimeMillis() - 60_000)
    }

    private fun checkVideo(shownMs: Long) {
        val (video, audio) = tracks()
        assertNotNull("No video track", video)
        assertNotNull("No audio track", audio)
        val videoMs = video!!.getLong(MediaFormat.KEY_DURATION) / 1000
        val audioMs = audio!!.getLong(MediaFormat.KEY_DURATION) / 1000
        val peak = audioPeak()
        Log.i(TAG, "shown=$shownMs video=$videoMs audio=$audioMs peak=$peak frames=${videoFrames()} $video")
        // The four paused seconds must not be in the file.
        assertTrue("Video $videoMs ms, expected $shownMs", abs(videoMs - shownMs) < 2_500)
        assertTrue("Audio $audioMs ms, expected $shownMs", abs(audioMs - shownMs) < 2_500)
        assertTrue("Too few frames", videoFrames() > 10)
        if (AudioMode.gameAudioSupported) assertTrue("Playing audio was not captured: $peak", peak > 1_000)
    }

    private fun <T> withExtractor(video: Recording = videos().first(), block: (MediaExtractor) -> T): T {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(context, video.source, null)
            return block(extractor)
        } finally {
            extractor.release()
        }
    }

    private fun tracks(): Pair<MediaFormat?, MediaFormat?> = withExtractor { extractor ->
        val formats = (0 until extractor.trackCount).map(extractor::getTrackFormat)
        fun find(type: String) = formats.firstOrNull { it.getString(MediaFormat.KEY_MIME)!!.startsWith(type) }
        find("video/") to find("audio/")
    }

    private fun select(extractor: MediaExtractor, type: String): MediaFormat {
        val index = (0 until extractor.trackCount).first {
            extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)!!.startsWith(type)
        }
        extractor.selectTrack(index)
        return extractor.getTrackFormat(index)
    }

    private fun videoFrames(video: Recording = videos().first()): Int = withExtractor(video) { extractor ->
        select(extractor, "video/")
        var count = 0
        var last = -1L
        while (extractor.sampleTime >= 0) {
            assertTrue("Frames out of order", extractor.sampleTime > last)
            last = extractor.sampleTime
            count++
            extractor.advance()
        }
        count
    }

    private fun audioPeak(): Int = withExtractor { extractor ->
        val format = select(extractor, "audio/")
        val codec = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
        codec.configure(format, null, null, 0)
        codec.start()
        val info = MediaCodec.BufferInfo()
        var peak = 0
        var fed = false
        while (true) {
            if (!fed) {
                val input = codec.dequeueInputBuffer(10_000)
                if (input >= 0) {
                    val size = extractor.readSampleData(codec.getInputBuffer(input)!!, 0)
                    fed = size < 0
                    val flags = if (fed) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0
                    codec.queueInputBuffer(input, 0, maxOf(size, 0), maxOf(extractor.sampleTime, 0), flags)
                    extractor.advance()
                }
            }
            val output = codec.dequeueOutputBuffer(info, 10_000)
            if (output < 0) continue
            val samples = codec.getOutputBuffer(output)!!.order(java.nio.ByteOrder.nativeOrder()).asShortBuffer()
            while (samples.hasRemaining()) peak = maxOf(peak, abs(samples.get().toInt()))
            codec.releaseOutputBuffer(output, false)
            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
        }
        codec.release()
        peak
    }

    /** Stands in for a game that is playing sound. */
    private fun playTone() {
        val rate = 44_100
        val samples = ShortArray(rate) { (sin(2 * PI * 440 * it / rate) * 12_000).toInt().toShort() }
        tone = AudioTrack(
            AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_GAME).build(),
            AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(rate)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build(),
            samples.size * 2, AudioTrack.MODE_STATIC, AudioManager.AUDIO_SESSION_ID_GENERATE
        ).apply {
            write(samples, 0, samples.size)
            setLoopPoints(0, samples.size, -1)
            play()
        }
    }

    private fun <T> onMain(block: () -> T): T {
        var result: T? = null
        instrumentation.runOnMainSync { result = block() }
        @Suppress("UNCHECKED_CAST")
        return result as T
    }

    private fun waitUntil(timeoutMs: Long, condition: () -> Boolean): Boolean {
        val end = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < end) {
            if (condition()) return true
            SystemClock.sleep(200)
        }
        return false
    }

    private fun shell(command: String): String {
        val output = instrumentation.uiAutomation.executeShellCommand(command)
        return ParcelFileDescriptor.AutoCloseInputStream(output).use { String(it.readBytes()) }
    }

    private companion object {
        const val TAG = "RecordingTest"
        const val WAIT = 60_000L // Emulators without hardware acceleration are very slow.
    }
}
