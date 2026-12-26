package com.daher.recorder

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.os.Process
import android.util.Log
import android.view.Surface
import java.io.IOException
import kotlin.math.roundToInt

data class VideoSpec(val width: Int, val height: Int, val fps: Int) {
    val pixelRate: Long get() = width.toLong() * height * fps

    /** Frames above 30 per second are more alike, so they need fewer extra bits. */
    fun bitRate(quality: Bitrate): Int =
        (width.toLong() * height * (30 + (fps - 30) * 0.5) * 0.14 * quality.factor)
            .toLong().coerceIn(1_000_000L, 50_000_000L).toInt()
}

/** Picks sizes and frame rates, best first, so that a weaker encoder still gets one it can handle. */
object VideoSpecs {
    val QUALITIES = listOf(360, 480, 720, 1080, 1440)
    val FRAME_RATES = listOf(24, 30, 60, 90, 120)

    /** Slightly smaller pictures, down to about the next quality. They cost less than a lower frame rate. */
    private val SCALES = listOf(1.0, 0.96, 0.92, 0.88, 0.84, 0.8, 0.76, 0.72, 0.67)

    /** The highest rate that a screen with [refreshRate] can fill. */
    fun rateFor(refreshRate: Int): Int = FRAME_RATES.lastOrNull { it <= refreshRate + 1 } ?: FRAME_RATES.first()

    fun nextLowerRate(fps: Int): Int? = FRAME_RATES.lastOrNull { it < fps }

    /** The same quality and rate in decreasing sizes. */
    fun scaled(
        screenWidth: Int, screenHeight: Int, quality: Int, fps: Int, orientation: VideoOrientation, align: Int
    ): List<VideoSpec> {
        val short = minOf(screenWidth, screenHeight)
        val long = maxOf(screenWidth, screenHeight)
        val landscape = when (orientation) {
            VideoOrientation.AUTO -> screenWidth > screenHeight
            VideoOrientation.LANDSCAPE -> true
            VideoOrientation.PORTRAIT -> false
        }
        return SCALES.map { scale ->
            val size = minOf(quality, short) * scale
            val a = alignTo(size, align)
            val b = alignTo(long * size / short, align)
            if (landscape) VideoSpec(b, a, fps) else VideoSpec(a, b, fps)
        }.distinct()
    }

    /** The chosen quality in all sizes and rates, then the lower qualities. Smoothness comes first. */
    fun candidates(
        screenWidth: Int, screenHeight: Int, quality: Int, fps: Int, orientation: VideoOrientation, align: Int
    ): List<VideoSpec> {
        val rates = (FRAME_RATES.filter { it < fps } + fps).sortedDescending()
        val lower = QUALITIES.filter { it < quality }.sortedDescending()
        return (listOf(quality) + lower).flatMap { q ->
            rates.flatMap { rate -> scaled(screenWidth, screenHeight, q, rate, orientation, align) }
        }.distinct()
    }

    private fun alignTo(value: Double, align: Int) = maxOf(align, (value / align).roundToInt() * align)
}

/** H.264 encoder fed by a Surface. */
class VideoEncoder private constructor(
    private val codec: MediaCodec,
    val surface: Surface,
    val spec: VideoSpec,
    val bitRate: Int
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
            // Frames that wait here fill up the encoder, and then new ones get lost.
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY)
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
        var lastKeyNs = lastOutputNs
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
                    val isKey = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                    val complete = codec.getOutputBuffer(index)?.let { sink.write(true, it, info) } ?: true
                    if (isKey) lastKeyNs = lastOutputNs
                    // Encoders count the key frame distance in frames, which on a still screen is long,
                    // and some ignore it. Saving the last seconds needs a key frame close to any moment.
                    if (!complete || lastOutputNs - lastKeyNs > KEY_FRAME_NS) {
                        requestKeyFrame()
                        lastKeyNs = lastOutputNs
                    }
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
            // The software encoder of Android 6 can abort the whole app at the end-of-stream mark,
            // which would lose the video.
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

        private const val KEY_FRAME_NS = 2_000_000_000L

        /** Opens the encoder with the best settings that this device accepts. */
        fun open(profile: DeviceProfile, choice: VideoChoice, orientation: VideoOrientation): VideoEncoder {
            var failure: Exception? = null
            for ((codec, spec) in profile.attempts(choice, orientation)) {
                val bitRate = codec.video.bitrateRange.clamp(spec.bitRate(choice.bitrate))
                val formats = listOfNotNull(detailedFormat(codec, spec, bitRate), basicFormat(spec, bitRate))
                for (format in formats) {
                    try {
                        return tryOpen(codec.name, format, spec, bitRate)
                            .also { Log.i(TAG, "Encoding with ${codec.name}: $format") }
                    } catch (e: Exception) {
                        Log.w(TAG, "${codec.name} rejected $format", e)
                        failure = e
                    }
                }
            }
            throw IOException("No usable H.264 encoder settings", failure)
        }

        private fun basicFormat(spec: VideoSpec, bitRate: Int) =
            MediaFormat.createVideoFormat(MIME, spec.width, spec.height).apply {
                setInteger(
                    MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
                )
                setInteger(MediaFormat.KEY_BIT_RATE, bitRate)
                setInteger(MediaFormat.KEY_FRAME_RATE, spec.fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) setInteger(MediaFormat.KEY_PRIORITY, 0)
            }

        /**
         * High profile looks better at the same file size, and every Android player since version 5 can
         * play it. Older versions may add B-frames to it, which are out of order, so only from Android 10.
         */
        private fun detailedFormat(codec: DeviceProfile.Codec, spec: VideoSpec, bitRate: Int): MediaFormat? {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
            val high = MediaCodecInfo.CodecProfileLevel.AVCProfileHigh
            val best = codec.caps.profileLevels.filter { it.profile == high }.maxOfOrNull { it.level }
            val level = AvcLevels.lowestFor(spec, bitRate)
            return basicFormat(spec, bitRate).apply {
                if (best != null && level != null && level <= best) {
                    setInteger(MediaFormat.KEY_PROFILE, high)
                    setInteger(MediaFormat.KEY_LEVEL, level)
                }
                setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
                setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
                setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
            }
        }

        private fun tryOpen(name: String, format: MediaFormat, spec: VideoSpec, bitRate: Int): VideoEncoder {
            val codec = MediaCodec.createByCodecName(name)
            try {
                codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                return VideoEncoder(codec, codec.createInputSurface(), spec, bitRate)
            } catch (e: Exception) {
                codec.release()
                throw e
            }
        }
    }
}

/** Limits from table A-1 of the H.264 standard, for High profile. */
object AvcLevels {
    private class Level(val id: Int, val blocksPerSecond: Int, val blocks: Int, val bitRate: Int)

    private val LEVELS = listOf(
        Level(MediaCodecInfo.CodecProfileLevel.AVCLevel3, 40_500, 1_620, 12_500_000),
        Level(MediaCodecInfo.CodecProfileLevel.AVCLevel31, 108_000, 3_600, 17_500_000),
        Level(MediaCodecInfo.CodecProfileLevel.AVCLevel4, 245_760, 8_192, 25_000_000),
        Level(MediaCodecInfo.CodecProfileLevel.AVCLevel41, 245_760, 8_192, 62_500_000),
        Level(MediaCodecInfo.CodecProfileLevel.AVCLevel42, 522_240, 8_704, 62_500_000),
        Level(MediaCodecInfo.CodecProfileLevel.AVCLevel5, 589_824, 22_080, 168_750_000),
        Level(MediaCodecInfo.CodecProfileLevel.AVCLevel51, 983_040, 36_864, 300_000_000),
        Level(MediaCodecInfo.CodecProfileLevel.AVCLevel52, 2_073_600, 36_864, 300_000_000)
    )

    fun lowestFor(spec: VideoSpec, bitRate: Int): Int? {
        val blocks = ((spec.width + 15) / 16) * ((spec.height + 15) / 16)
        return LEVELS.firstOrNull {
            blocks <= it.blocks && blocks.toLong() * spec.fps <= it.blocksPerSecond && bitRate <= it.bitRate
        }?.id
    }
}
