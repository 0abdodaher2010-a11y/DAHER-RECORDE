package com.daher.recorder

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Outline
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import java.text.DateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executor
import java.util.concurrent.Executors

/** Runs slow work off the main thread and gives the result back on it, unless the screen is gone. */
class Background(private val activity: Activity) {
    private val main = Handler(Looper.getMainLooper())

    /** Tasks run one after another, so an older list can never replace a newer one. */
    fun <T> run(work: () -> T, done: (T) -> Unit) = runOn(DISK, work, done)

    /** For thumbnails, which are slow and must not hold up renaming or deleting. */
    fun <T> runLater(work: () -> T, done: (T) -> Unit) = runOn(PICTURES, work, done)

    private fun <T> runOn(executor: Executor, work: () -> T, done: (T) -> Unit) {
        executor.execute {
            val result = work()
            main.post { if (!activity.isDestroyed) done(result) }
        }
    }

    private companion object {
        val DISK: Executor = Executors.newSingleThreadExecutor()
        val PICTURES: Executor = Executors.newSingleThreadExecutor()
    }
}

fun durationText(ms: Long): String {
    val s = ms / 1000
    return if (s >= 3600) {
        "%d:%02d:%02d".format(Locale.US, s / 3600, s / 60 % 60, s % 60)
    } else {
        "%02d:%02d".format(Locale.US, s / 60, s % 60)
    }
}

@Suppress("DEPRECATION") // The replacement needs Android 7.
fun Context.dateText(ms: Long): String = DateFormat
    .getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT, resources.configuration.locale)
    .format(Date(ms))

fun View.roundCorners(radius: Float) {
    clipToOutline = true
    outlineProvider = object : ViewOutlineProvider() {
        override fun getOutline(view: View, outline: Outline) =
            outline.setRoundRect(0, 0, view.width, view.height, view.context.dp(radius).toFloat())
    }
}

/** Thumbnail with the duration, then name and date. */
class VideoRow(
    private val activity: Activity, private val library: VideoLibrary, private val loader: Background
) : LinearLayout(activity) {
    private val picture = ImageView(activity).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
    private val duration = activity.text("", 11f, Color.WHITE).apply {
        background = activity.rounded(0xB0000000.toInt(), Color.TRANSPARENT, 5f, 0f)
        setPadding(activity.dp(5f), activity.dp(3f), activity.dp(5f), activity.dp(3f))
    }
    private val name = activity.text("", 15f, Palette.TITLE).apply {
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
    }
    private val date = activity.text("", 12.5f, Palette.CAPTION)
    private var shownKey: String? = null

    init {
        gravity = Gravity.CENTER_VERTICAL
        val frame = FrameLayout(activity).apply {
            setBackgroundColor(Palette.TILE)
            roundCorners(11f)
            addView(picture, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            addView(ImageView(activity).apply { setImageResource(R.drawable.ic_play) },
                FrameLayout.LayoutParams(activity.dp(30f), activity.dp(30f), Gravity.CENTER))
            addView(duration, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.END)
                .apply { setMargins(activity.dp(5f), 0, activity.dp(5f), activity.dp(5f)) })
        }
        addView(frame, LayoutParams(activity.dp(128f), activity.dp(76f)))
        addView(LinearLayout(activity).apply {
            orientation = VERTICAL
            addView(name, MATCH_PARENT, WRAP_CONTENT)
            addView(date, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = activity.dp(7f) })
        }, LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = activity.dp(13f) })
        isFocusable = true
    }

    fun show(recording: Recording) {
        name.text = recording.title
        date.text = activity.dateText(recording.dateMs)
        duration.text = if (recording.durationMs > 0) durationText(recording.durationMs) else "--:--"
        setOnClickListener { PlayerActivity.open(activity, recording) }
        if (shownKey == recording.key && picture.drawable != null) return
        shownKey = recording.key
        val cached = THUMBNAILS.get(recording.key)
        picture.setImageBitmap(cached)
        if (cached != null) return
        loader.runLater({ library.thumbnail(recording) }) { bitmap ->
            if (bitmap != null) THUMBNAILS.put(recording.key, bitmap)
            // The row may already show another video.
            if (shownKey == recording.key) picture.setImageBitmap(bitmap)
        }
    }

    private companion object {
        val THUMBNAILS = object : LruCache<String, Bitmap>(16 * 1024 * 1024) {
            override fun sizeOf(key: String, value: Bitmap) = value.byteCount
        }
    }
}

/** The app language, applied to every screen. */
abstract class LocalizedActivity : Activity() {
    override fun attachBaseContext(base: Context) = super.attachBaseContext(Settings.localized(base))
}

fun shareIntent(uri: android.net.Uri): Intent = Intent.createChooser(
    Intent(Intent.ACTION_SEND).setType(OutputStore.MIME).putExtra(Intent.EXTRA_STREAM, uri)
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), null
)
