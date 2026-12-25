package com.daher.recorder

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.util.Log
import android.view.Surface
import java.io.IOException
import kotlin.math.roundToInt

data class VideoSpec(val width: Int, val height: Int, val fps: Int) {
    /** Frames above 30 per second are more alike, so they need fewer extra bits. */
    fun bitRate(quality: Bitrate): Int =
        (width.toLong() * height * (30 + (fps - 30) * 0.5) * 0.14 * quality.factor)
            .toLong().coerceIn(1_000_000L, 50_000_000L).toInt()
}

/** Picks sizes and frame rates, best first, so that a weaker encoder still gets one it can handle. */
object VideoSpecs {
    val QUALITIES = listOf(360, 480, 720, 1080, 1440)
    val FRAME_RATES = listOf(24, 30, 60, 90, 120)

    fun candidates(
        screenWidth: Int,
        screenHeight: Int,
        quality: Int,
        fps: Int,
        orientation: VideoOrientation,
        align: Int
    ): List<VideoSpec> {
        val short = minOf(screenWidth, screenHeight)
        val long = maxOf(screenWidth, screenHeight)
        val landscape = when (orientation) {
            VideoOrientation.AUTO -> screenWidth > screenHeight
            VideoOrientation.LANDSCAPE -> true
            VideoOrientation.PORTRAIT -> false
        }
        val rates = (FRAME_RATES.filter { it < fps } + fps).distinct().sortedDescending()
        val sizes = (QUALITIES.filter { it < quality } + quality).distinct().sortedDescending()
            .map { minOf(it, short) }.distinct()
        return sizes.flatMap { size ->
            val a = alignTo(size.toDouble(), align)
            val b = alignTo(long.toDouble() * size / short, align)
            rates.map { if (landscape) VideoSpec(b, a, it) else VideoSpec(a, b, it) }
        }
    }

    private fun alignTo(value: Double, align: Int) = maxOf(align, (value / align).roundToInt() * align)
}

/** H.264 encoder fed by a Surface. */
class VideoEncoder private constructor(
    private val codec: MediaCodec,
    val surface: Surface,
    val spec: VideoSpec
) {
    @Volatile
    private var deadlineNs = Long.MAX_VALUE

    /** Finish as soon as no more frames come out, without an end-of-stream mark. */
    @Volatile
    private var stopWhenIdle = false
    private var thread: Thread? = null

    fun start(sink: MuxerSink, onError: (Exception) -> Unit) {
        codec.start()
        thread = Thread({
            try {
                drain(sink)
            } catch (e: Exception) {
                onError(e)
            } finally {
                release() // Only here, so the codec is never closed while this thread uses it.
            }
        }, "video-encoder").apply { start() }
    }

    private fun drain(sink: MuxerSink) {
        val info = MediaCodec.BufferInfo()
        var clockShiftUs: Long? = null
        var lastOutputNs = System.nanoTime()
        while (System.nanoTime() < deadlineNs) {
            val index = codec.dequeueOutputBuffer(info, 10_000)
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                sink.setVideoFormat(codec.outputFormat)
            } else if (index >= 0) {
                lastOutputNs = System.nanoTime()
                val config = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                val end = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                if (info.size > 0 && !config) {
                    // Frames should carry the monotonic clock; some encoders count from another zero.
                    val shift = clockShiftUs ?: run {
                        val difference = System.nanoTime() / 1000 - info.presentationTimeUs
                        (if (difference in -CLOCK_TOLERANCE_US..CLOCK_TOLERANCE_US) 0L else difference)
                            .also { clockShiftUs = it }
                    }
                    info.presentationTimeUs += shift
                    codec.getOutputBuffer(index)?.let { sink.write(true, it, info) }
                }
                codec.releaseOutputBuffer(index, false)
                if (end) return
            } else if (stopWhenIdle && System.nanoTime() - lastOutputNs > IDLE_NS) {
                return
            }
        }
    }

    fun requestKeyFrame() {
        val params = android.os.Bundle()
        params.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
        codec.setParameters(params)
    }

    /** Writes the frames still inside the encoder and closes it. The display must be detached already. */
    fun stop() {
        val running = thread ?: return release()
        deadlineNs = System.nanoTime() + 3_000_000_000L
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                codec.signalEndOfInputStream()
            } catch (e: IllegalStateException) {
                Log.w(TAG, "Encoder was already stopped", e)
            }
        } else {
            // The software encoder of Android 6 can abort the whole app when the end-of-stream mark
            // meets a repeated frame, which would lose the video.
            stopWhenIdle = true
        }
        running.join(10_000)
        if (running.isAlive) Log.e(TAG, "Encoder is stuck and will be closed later")
    }

    fun release() {
        try {
            codec.stop()
        } catch (e: IllegalStateException) {
            Log.w(TAG, "Encoder stop failed", e)
        }
        codec.release()
        surface.release()
    }

    companion object {
        private const val TAG = "VideoEncoder"
        private const val MIME = MediaFormat.MIMETYPE_VIDEO_AVC
        private const val CLOCK_TOLERANCE_US = 5_000_000L
        private const val IDLE_NS = 500_000_000L

        /** Opens the encoder with the best settings that this device accepts. */
        fun open(
            screenWidth: Int,
            screenHeight: Int,
            quality: Int,
            fps: Int,
            orientation: VideoOrientation,
            bitrate: Bitrate
        ): VideoEncoder {
            val probe = MediaCodec.createEncoderByType(MIME)
            val caps = try {
                probe.codecInfo.getCapabilitiesForType(MIME).videoCapabilities
            } finally {
                probe.release()
            }
            val align = maxOf(2, caps.widthAlignment, caps.heightAlignment)
            val all = VideoSpecs.candidates(screenWidth, screenHeight, quality, fps, orientation, align)
            val supported = all.filter { caps.areSizeAndRateSupported(it.width, it.height, it.fps.toDouble()) }
            // Some devices under-report what they support, so try the rest as a last resort.
            var failure: Exception? = null
            for (spec in supported + (all - supported.toSet()).filter { it.fps <= 30 }) {
                try {
                    return tryOpen(spec, caps.bitrateRange.clamp(spec.bitRate(bitrate)))
                        .also { Log.i(TAG, "Encoding $spec, $bitrate bitrate, with ${it.codec.name}") }
                } catch (e: Exception) {
                    Log.w(TAG, "Encoder rejected $spec", e)
                    failure = e
                }
            }
            throw IOException("No usable H.264 encoder settings", failure)
        }

        private fun tryOpen(spec: VideoSpec, bitRate: Int): VideoEncoder {
            val format = MediaFormat.createVideoFormat(MIME, spec.width, spec.height).apply {
                setInteger(
                    MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
                )
                setInteger(MediaFormat.KEY_BIT_RATE, bitRate)
                setInteger(MediaFormat.KEY_FRAME_RATE, spec.fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                // A still screen sends no frames; repeat the last one so the video keeps moving.
                setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000L)
                // Without this a 120 Hz screen would push 120 fps into a 30 fps recording.
                // The key is public since Android 10 but works on older versions too.
                setFloat("max-fps-to-encoder", spec.fps.toFloat())
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) setInteger(MediaFormat.KEY_PRIORITY, 0)
            }
            val codec = MediaCodec.createEncoderByType(MIME)
            try {
                codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                return VideoEncoder(codec, codec.createInputSurface(), spec)
            } catch (e: Exception) {
                codec.release()
                throw e
            }
        }
    }
}
