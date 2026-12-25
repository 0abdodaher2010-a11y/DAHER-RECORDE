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
        /** Returns [base] with the language chosen inside the app applied to its resources. */
        fun localized(base: Context): Context {
            val config = Configuration(base.resources.configuration)
            config.setLocale(Locale(if (Settings(base).arabic) "ar" else "en"))
            return base.createConfigurationContext(config)
        }
    }
}
