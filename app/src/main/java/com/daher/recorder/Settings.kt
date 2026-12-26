package com.daher.recorder

import android.content.Context
import android.content.res.Configuration
import android.os.Build
import java.util.Locale

enum class AudioMode(val mic: Boolean, val game: Boolean) {
    NONE(false, false),
    MIC(true, false),
    GAME(false, true),
    BOTH(true, true);

    companion object {
        fun of(mic: Boolean, game: Boolean) = values().first { it.mic == mic && it.game == game }

        /** Capturing audio from other apps was added in Android 10. */
        val gameAudioSupported get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q

        val available get() = if (gameAudioSupported) values().toList() else listOf(NONE, MIC)
    }
}

/** Video size on disk against detail, relative to the automatic rate for the chosen size and FPS. */
enum class Bitrate(val factor: Double) { AUTO(1.0), LOW(0.5), MEDIUM(0.75), HIGH(1.5) }

enum class VideoOrientation { AUTO, LANDSCAPE, PORTRAIT }

/** User choices, kept between launches. */
class Settings(context: Context) {
    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    var arabic: Boolean
        get() = prefs.getBoolean("arabic", true)
        set(value) = prefs.edit().putBoolean("arabic", value).apply()

    /** False until the user or the device check has picked a quality. */
    val hasVideoChoice get() = prefs.contains("quality") || prefs.contains("fps")

    /** For weak phones, or to save battery and storage. The picked settings return when it is off. */
    var lightMode: Boolean
        get() = prefs.getBoolean("light", false)
        set(value) = prefs.edit().putBoolean("light", value).apply()

    /** What will be recorded, with the light mode taken into account. */
    val choice: VideoChoice
        get() = if (lightMode) {
            VideoChoice(minOf(quality, LIGHT_QUALITY), minOf(fps, LIGHT_FPS), minOf(bitrate, Bitrate.MEDIUM, compareBy { it.factor }))
        } else {
            VideoChoice(quality, fps, bitrate)
        }

    /** Keys of finished recordings that the user has not yet decided to keep or delete. */
    var undecided: Set<String>
        get() = prefs.getStringSet("undecided", null)?.toSet().orEmpty()
        set(value) = prefs.edit().putStringSet("undecided", value).apply()

    /**
     * Pixels per second that the encoder managed when it was too slow once, or 0. It is forgotten after a
     * week, because the reason may have been a hot phone.
     */
    var learnedPixelRate: Long
        get() {
            val age = System.currentTimeMillis() - prefs.getLong("learned_at", 0)
            return if (age in 0..WEEK_MS) prefs.getLong("learned_rate", 0) else 0
        }
        set(value) = prefs.edit().putLong("learned_rate", value)
            .putLong("learned_at", System.currentTimeMillis()).apply()

    /** Length of the short side of the video, e.g. 1080. */
    var quality: Int
        get() = prefs.getInt("quality", 1080)
        set(value) = prefs.edit().putInt("quality", value).apply()

    var fps: Int
        get() = prefs.getInt("fps", 60)
        set(value) = prefs.edit().putInt("fps", value).apply()

    var audio: AudioMode
        get() {
            val name = prefs.getString("audio", null)
            return AudioMode.available.firstOrNull { it.name == name } ?: if (AudioMode.gameAudioSupported) AudioMode.GAME else AudioMode.MIC
        }
        set(value) = prefs.edit().putString("audio", value.name).apply()

    var bitrate: Bitrate
        get() {
            val name = prefs.getString("bitrate", null)
            return Bitrate.values().firstOrNull { it.name == name } ?: Bitrate.AUTO
        }
        set(value) = prefs.edit().putString("bitrate", value.name).apply()

    var orientation: VideoOrientation
        get() {
            val name = prefs.getString("orientation", null)
            return VideoOrientation.values().firstOrNull { it.name == name } ?: VideoOrientation.AUTO
        }
        set(value) = prefs.edit().putString("orientation", value.name).apply()

    var floatingControls: Boolean
        get() = prefs.getBoolean("floating", true)
        set(value) = prefs.edit().putBoolean("floating", value).apply()

    var newestFirst: Boolean
        get() = prefs.getBoolean("newest_first", true)
        set(value) = prefs.edit().putBoolean("newest_first", value).apply()

    companion object {
        const val LIGHT_QUALITY = 720
        const val LIGHT_FPS = 30
        private const val WEEK_MS = 7L * 24 * 60 * 60 * 1000

        /** Returns [base] with the language chosen inside the app applied to its resources. */
        fun localized(base: Context): Context {
            val config = Configuration(base.resources.configuration)
            config.setLocale(Locale(if (Settings(base).arabic) "ar" else "en"))
            return base.createConfigurationContext(config)
        }
    }
}
