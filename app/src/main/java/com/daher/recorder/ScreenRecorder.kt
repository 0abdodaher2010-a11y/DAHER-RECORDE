package com.daher.recorder

import android.content.Context
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.util.DisplayMetrics
import android.view.Display

/** One recording session: screen -> H.264, audio -> AAC, both -> MP4. Not thread safe. */
class ScreenRecorder(
    private val context: Context,
    private val projection: MediaProjection,
    private val onError: (Exception) -> Unit
) {
    class Result(val files: Int, val inAppFolder: Boolean)

    private val store = OutputStore(context)
    private lateinit var timeline: Timeline
    private lateinit var sink: MuxerSink
    private var video: VideoEncoder? = null
    private var audio: AudioPipeline? = null
    private var display: VirtualDisplay? = null

    /** False if audio was requested but this device could not provide it. */
    var audioWorks = true
        private set

    fun start(settings: Settings, audioMode: AudioMode) {
        val metrics = DisplayMetrics()
        val screen = (context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager)
            .getDisplay(Display.DEFAULT_DISPLAY)
        @Suppress("DEPRECATION")
        screen.getRealMetrics(metrics)

        val encoder = VideoEncoder.open(
            metrics.widthPixels, metrics.heightPixels,
            settings.quality, settings.fps, settings.orientation, settings.bitrate
        )
        video = encoder
        val sound = if (audioMode == AudioMode.NONE) null else AudioPipeline.open(audioMode, projection)
        audio = sound
        audioWorks = audioMode == AudioMode.NONE || sound != null

        timeline = Timeline(nowUs())
        sink = MuxerSink(store, timeline, expectAudio = sound != null)
        encoder.start(sink, onError)
        sound?.start(sink, onError)
        display = projection.createVirtualDisplay(
            "DAHER RECORDER",
            encoder.spec.width, encoder.spec.height, metrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            encoder.surface, null, null
        ) ?: throw IllegalStateException("The system did not create a virtual display")
    }

    fun pause() {
        timeline.pause(nowUs())
        display?.surface = null
    }

    fun resume() {
        timeline.resume(nowUs())
        video?.requestKeyFrame()
        // Attaching the surface again also makes the system draw a fresh frame.
        display?.surface = video?.surface
    }

    /** Stops everything and finishes the file. Also safe after a failed [start]. */
    fun stop(): Result {
        val endUs = nowUs()
        display?.release()
        audio?.stop()
        if (::sink.isInitialized) {
            video?.stop()
            sink.finish(endUs)
            return Result(sink.savedFiles, store.usedAppFolder)
        }
        video?.release()
        return Result(0, false)
    }

    private fun nowUs() = System.nanoTime() / 1000
}
