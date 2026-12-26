package com.daher.recorder

import android.annotation.TargetApi
import android.app.ActivityManager
import android.content.Context
import android.hardware.display.DisplayManager
import android.media.MediaCodecInfo
import android.media.MediaCodecInfo.VideoCapabilities
import android.media.MediaCodecInfo.VideoCapabilities.PerformancePoint
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import kotlin.math.roundToInt

/** What the user picks. The recorder turns it into a [VideoSpec] that this device can really keep up with. */
data class VideoChoice(val quality: Int, val fps: Int, val bitrate: Bitrate)

/**
 * What this phone can do, read from its own hardware lists.
 *
 * A codec saying that it supports a size only means that it accepts it, not that it is fast enough for a
 * live screen. Phones also have long screens: "1080p" is 1080x2400 there, a quarter more than Full HD.
 * So the speed promises of the codec are checked as well.
 */
class DeviceProfile private constructor(context: Context) {
    enum class Tier { LOW, MEDIUM, HIGH }

    class Codec(val name: String, val hardware: Boolean, val caps: MediaCodecInfo.CodecCapabilities) {
        val video: VideoCapabilities get() = caps.videoCapabilities
    }

    private val app = context.applicationContext
    private val settings = Settings(app)

    /** H.264 encoders that can take a picture from the GPU, the preferred one first. */
    val encoders: List<Codec> = codecs(encoder = true)

    /** The decoder that players will use. A video it cannot follow would stutter although it is fine. */
    private val decoder: Codec? = codecs(encoder = false).firstOrNull()

    val refreshRate: Int
    val screenShortSide: Int
    val tier: Tier
    val recommended: VideoChoice

    init {
        val display = defaultDisplay(app)
        refreshRate = refreshRateOf(display)
        val screen = sizeOf(display)
        screenShortSide = minOf(screen.widthPixels, screen.heightPixels)

        val manager = app.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val memory = ActivityManager.MemoryInfo().also(manager::getMemoryInfo).totalMem
        val hardware = encoders.any { it.hardware }
        val weak = manager.isLowRamDevice || memory < 2_800_000_000L || !hardware ||
            Runtime.getRuntime().availableProcessors() < 4
        fun canDo(quality: Int, fps: Int): Boolean {
            if (quality > maxOf(screenShortSide, 360) || fps > VideoSpecs.rateFor(refreshRate)) return false
            val codec = encoders.firstOrNull() ?: return false
            return VideoSpecs.scaled(
                screen.widthPixels, screen.heightPixels, quality, fps, VideoOrientation.PORTRAIT, alignment(codec)
            ).any { sustains(codec, it, weak) }
        }
        tier = when {
            weak -> Tier.LOW
            memory > 7_000_000_000L && canDo(minOf(1080, screenShortSide), 60) -> Tier.HIGH
            else -> Tier.MEDIUM
        }
        val goals = if (weak) {
            listOf(720 to 30, 480 to 30)
        } else {
            listOf(1080 to 60, 720 to 60, 1080 to 30, 720 to 30, 480 to 30)
        }
        val (quality, fps) = goals.firstOrNull { canDo(it.first, it.second) } ?: (360 to 30)
        recommended = VideoChoice(quality, fps, Bitrate.AUTO)
        Log.i(TAG, "$tier, $refreshRate Hz, recommended $recommended, encoders ${encoders.map { it.name }}")
    }

    /** Every encoder with the settings to try, best first. The first one should already work. */
    fun attempts(choice: VideoChoice, orientation: VideoOrientation): List<Pair<Codec, VideoSpec>> {
        val screen = sizeOf(defaultDisplay(app))
        val fps = minOf(choice.fps, VideoSpecs.rateFor(refreshRate))
        val all = encoders.flatMap { codec ->
            VideoSpecs.candidates(
                screen.widthPixels, screen.heightPixels, choice.quality, fps, orientation, alignment(codec)
            ).map { codec to it }
        }
        val good = all.filter { (codec, spec) -> sustains(codec, spec, tier == Tier.LOW) }
        // Some devices under-report what they support, so try the rest as a last resort.
        return good + (all - good.toSet()).filter { it.second.fps <= 30 }
    }

    /** What a recording with [choice] will really use, for showing it to the user. */
    fun plan(choice: VideoChoice, orientation: VideoOrientation): VideoSpec? =
        attempts(choice, orientation).firstOrNull()?.second

    private fun alignment(codec: Codec) = maxOf(2, codec.video.widthAlignment, codec.video.heightAlignment)

    private fun sustains(codec: Codec, spec: VideoSpec, weak: Boolean): Boolean {
        val learned = settings.learnedPixelRate
        return (learned == 0L || spec.pixelRate <= learned) &&
            isFastEnough(codec.video, spec, weak) &&
            (decoder == null || isFastEnough(decoder.video, spec, weak))
    }

    private fun isFastEnough(caps: VideoCapabilities, spec: VideoSpec, weak: Boolean): Boolean {
        if (!caps.areSizeAndRateSupported(spec.width, spec.height, spec.fps.toDouble())) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            coveredByPerformancePoint(caps, spec)?.let { return it }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val measured = try {
                caps.getAchievableFrameRatesFor(spec.width, spec.height)
            } catch (e: IllegalArgumentException) {
                null
            }
            if (measured != null) return measured.lower >= spec.fps
        }
        // No promise at all: assume what phones of this kind usually manage.
        val limit = when {
            weak -> 1280L * 720 * 30
            Build.VERSION.SDK_INT < Build.VERSION_CODES.Q -> 1920L * 1088 * 30
            else -> 1920L * 1088 * 60
        }
        return spec.pixelRate <= limit
    }

    @TargetApi(Build.VERSION_CODES.Q)
    private fun coveredByPerformancePoint(caps: VideoCapabilities, spec: VideoSpec): Boolean? {
        val points = caps.supportedPerformancePoints
        if (points.isNullOrEmpty()) return null
        val needed = PerformancePoint(spec.width, spec.height, spec.fps)
        return points.any { it.covers(needed) }
    }

    companion object {
        private const val TAG = "DeviceProfile"

        /** Reads codec lists, which takes a moment; not for the main thread. */
        fun of(context: Context) = DeviceProfile(context)

        private fun codecs(encoder: Boolean): List<Codec> {
            val mime = MediaFormat.MIMETYPE_VIDEO_AVC
            return MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
                .filter { it.isEncoder == encoder && it.supportedTypes.any { type -> type.equals(mime, true) } }
                .mapNotNull { info ->
                    try {
                        Codec(info.name, isHardware(info), info.getCapabilitiesForType(mime))
                    } catch (e: IllegalArgumentException) {
                        null // A broken entry in the list of this phone.
                    }
                }
                .filter { !encoder || FROM_SURFACE in it.caps.colorFormats }
                .filter { !it.name.endsWith(".secure") }
                .sortedByDescending { it.hardware }
        }

        private const val FROM_SURFACE = MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface

        private fun isHardware(info: MediaCodecInfo) = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            info.isHardwareAccelerated
        } else {
            !info.name.startsWith("OMX.google.") && !info.name.startsWith("c2.android.")
        }

        private fun defaultDisplay(context: Context): Display =
            (context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager)
                .getDisplay(Display.DEFAULT_DISPLAY)

        fun screenSize(context: Context) = sizeOf(defaultDisplay(context))

        @Suppress("DEPRECATION")
        private fun sizeOf(display: Display) = DisplayMetrics().also(display::getRealMetrics)

        private fun refreshRateOf(display: Display): Int {
            val rate = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                display.supportedModes.maxOfOrNull { it.refreshRate } ?: display.refreshRate
            } else {
                display.refreshRate
            }
            return rate.roundToInt()
        }
    }
}
