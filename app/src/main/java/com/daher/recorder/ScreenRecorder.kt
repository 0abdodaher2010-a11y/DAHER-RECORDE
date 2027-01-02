package com.daher.recorder

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.os.BatteryManager
import android.os.Process
import android.util.Log
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Outcome of saving the last seconds. [complete] is false if the recording was still shorter than that. */
class ReplayResult(val status: Status, val durationMs: Long = 0, val complete: Boolean = false) {
    enum class Status { SAVED, NOTHING_YET, NO_SPACE, FAILED }
}

/**
 * One recording session: screen -> GPU -> H.264, audio -> AAC, both -> MP4 and the buffer of the last
 * seconds. Not thread safe, except [saveReplay].
 */
class ScreenRecorder(
    private val context: Context,
    private val projection: MediaProjection,
    private val onError: (Exception) -> Unit
) {
    /** [files] are library keys. [slowedTo] is the lower frame rate if the encoder could not keep up. */
    class Result(val files: List<String>, val inAppFolder: Boolean, val slowedTo: Int?)

    private val store = OutputStore(context)
    private val settings = Settings(context)
    private lateinit var timeline: Timeline
    private lateinit var sink: MuxerSink
    private var video: VideoEncoder? = null
    private var renderer: FrameRenderer? = null
    private var audio: AudioPipeline? = null
    private var display: VirtualDisplay? = null
    private var replay: ReplayBuffer? = null

    /** Saves clips one after another, with less priority than the game and the recording. */
    private val saver = Executors.newSingleThreadExecutor { work ->
        Thread({
            Process.setThreadPriority(SAVER_PRIORITY)
            work.run()
        }, "replay-saver")
    }

    /** False if audio was requested but this device could not provide it. */
    var audioWorks = true
        private set

    val canSaveReplay get() = replay != null

    /** Lowers the frame rate when the battery is low and the phone is not charging. */
    private val battery = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            val level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
            val charging = i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
            if (!charging && level >= 0 && scale > 0 && level * 100 / scale <= LOW_BATTERY_PERCENT) {
                renderer?.limitForBattery()
            }
        }
    }

    fun start(audioMode: AudioMode) {
        store.removeUnfinished()
        val encoder = VideoEncoder.open(DeviceProfile.of(context), settings.choice, settings.orientation)
        video = encoder
        val gpu = FrameRenderer(encoder.surface, encoder.spec, onError)
        renderer = gpu
        val sound = if (audioMode == AudioMode.NONE) null else AudioPipeline.open(audioMode, projection)
        audio = sound
        audioWorks = audioMode == AudioMode.NONE || sound != null

        val bitsPerSecond = encoder.bitRate + AudioPipeline.BIT_RATE
        replay = openReplay(bitsPerSecond.toLong())
        timeline = Timeline(nowUs())
        val queueBytes = (bitsPerSecond / 8 * 2).coerceIn(1_000_000, 8_000_000)
        sink = MuxerSink(store, timeline, sound != null, replay, queueBytes, onError)
        encoder.start(sink, onError)
        sound?.start(sink, onError)
        display = projection.createVirtualDisplay(
            "DAHER RECORDER",
            encoder.spec.width, encoder.spec.height, DeviceProfile.screenSize(context).densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            gpu.input, null, null
        ) ?: throw IllegalStateException("The system did not create a virtual display")
        context.registerReceiver(battery, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
    }

    /** Uses at most half of the storage that is really free. Without enough of it, only this feature is off. */
    private fun openReplay(bitsPerSecond: Long): ReplayBuffer? {
        val windowUs = replaySeconds * 1_000_000L
        val capacity = minOf(
            ReplayBuffer.capacityFor(bitsPerSecond, windowUs), (OutputStore.freeBytes() - KEEP_FREE_BYTES) / 2
        )
        if (capacity < MIN_REPLAY_BYTES) return null
        return try {
            ReplayBuffer(context.cacheDir, capacity, windowUs)
        } catch (e: java.io.IOException) {
            Log.w(TAG, "No buffer for the last seconds", e)
            null
        }
    }

    fun pause() {
        timeline.pause(nowUs())
        renderer?.pause()
        display?.surface = null
    }

    fun resume() {
        timeline.resume(nowUs())
        renderer?.resume()
        video?.requestKeyFrame()
        // Attaching the surface again also makes the system draw a fresh frame.
        display?.surface = renderer?.input
    }

    /**
     * Saves the time before [pressedNs] (System.nanoTime) as a video of its own. Returns at once; the
     * recording goes on meanwhile. [done] is called on a background thread.
     */
    fun saveReplay(pressedNs: Long, done: (ReplayResult) -> Unit) {
        val buffer = replay ?: return done(ReplayResult(ReplayResult.Status.NO_SPACE))
        val endUs = timeline.positionAt(pressedNs / 1000)
        saver.execute {
            val result = try {
                writeClip(buffer, endUs)
            } catch (e: Exception) {
                Log.e(TAG, "Could not save the last seconds", e)
                ReplayResult(ReplayResult.Status.FAILED)
            }
            done(result)
        }
    }

    private fun writeClip(buffer: ReplayBuffer, endUs: Long): ReplayResult {
        // The last frames before the press are still inside the encoder for a moment.
        val deadline = System.nanoTime() + 3_000_000_000L
        while (!buffer.hasReached(endUs) && System.nanoTime() < deadline) Thread.sleep(20)

        var notBeforeUs = 0L
        repeat(3) {
            val clip = buffer.select(endUs, notBeforeUs)
            val format = sink.videoFormat
            if (clip == null || format == null) return ReplayResult(ReplayResult.Status.NOTHING_YET)
            if (OutputStore.freeBytes() < clip.entries.sumOf { it.size.toLong() } + KEEP_FREE_BYTES / 3) {
                return ReplayResult(ReplayResult.Status.NO_SPACE)
            }
            // A track without any samples makes the whole file unusable.
            val audio = sink.audioFormat?.takeIf { clip.entries.any { entry -> !entry.video } }
            val file = Mp4File.open(store.create(OutputStore.REPLAY), format, audio, clip.startUs)
            val lost = try {
                copy(buffer, clip, file)
            } catch (e: Exception) {
                file.discard()
                throw e
            }
            if (lost == null) {
                file.close(endUs) ?: return ReplayResult(ReplayResult.Status.FAILED)
                return ReplayResult(
                    ReplayResult.Status.SAVED, (endUs - clip.startUs) / 1000, clip.complete && notBeforeUs == 0L
                )
            }
            // A very slow phone: the recording has overwritten the oldest part. Start a little later.
            file.discard()
            notBeforeUs = lost.ptsUs + 5_000_000
        }
        return ReplayResult(ReplayResult.Status.FAILED)
    }

    /** Returns the sample that was overwritten before it could be copied, or null if all went well. */
    private fun copy(buffer: ReplayBuffer, clip: ReplayBuffer.Clip, file: Mp4File): ReplayBuffer.Entry? {
        val data = ByteBuffer.allocateDirect(clip.entries.maxOf { it.size })
        for (entry in clip.entries) {
            if (!buffer.read(entry, data)) return entry
            file.write(entry.video, data, entry.ptsUs, entry.key)
        }
        return null
    }

    /** Stops everything and finishes the files. Also safe after a failed [start]. */
    fun stop(): Result {
        // Fails harmlessly if start() did not get as far as registering it.
        runCatching { context.unregisterReceiver(battery) }
        val endUs = nowUs()
        if (::timeline.isInitialized) timeline.end(endUs)
        display?.release()
        renderer?.finish(endUs * 1000)
        audio?.stop()
        var result = Result(emptyList(), false, null)
        if (::sink.isInitialized) {
            video?.stop()
            sink.finish(endUs)
            result = Result(sink.savedFiles, store.usedAppFolder, learnSpeed())
        } else {
            video?.release()
        }
        saver.shutdown()
        if (!saver.awaitTermination(2, TimeUnit.MINUTES)) Log.e(TAG, "A clip could not be finished")
        replay?.close()
        return result
    }

    /** Remembers what the encoder really managed, so that the next recording is even from the start. */
    private fun learnSpeed(): Int? {
        // A rate lowered for the battery says nothing about what the encoder can do.
        if (renderer?.batteryLimited == true) return null
        val spec = video?.spec ?: return null
        val fps = renderer?.fps ?: return null
        if (fps >= spec.fps) return null
        // It failed at this size with the rate above the final one.
        val rate = spec.width.toLong() * spec.height * (VideoSpecs.FRAME_RATES.first { it > fps }) * 9 / 10
        settings.learnedPixelRate = maxOf(rate, MIN_LEARNED_RATE)
        return fps
    }

    private fun nowUs() = System.nanoTime() / 1000

    companion object {
        private const val TAG = "ScreenRecorder"
        private const val KEEP_FREE_BYTES = 300_000_000L
        private const val MIN_REPLAY_BYTES = 4_000_000L
        private const val MIN_LEARNED_RATE = 1280L * 720 * 30
        private const val LOW_BATTERY_PERCENT = 20

        /** The lowest priority that Android still gives the normal share of the processor. */
        private const val SAVER_PRIORITY = Process.THREAD_PRIORITY_BACKGROUND - 1

        /** Tests make this shorter to see the buffer go around. */
        internal var replaySeconds = 90
    }
}
