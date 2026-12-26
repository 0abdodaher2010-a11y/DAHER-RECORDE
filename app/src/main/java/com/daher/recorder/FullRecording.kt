package com.daher.recorder

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.Toast

/**
 * After a recording the user decides whether to keep it. The file is already safe in the library when the
 * question is asked, so an unanswered question or a closed app never loses a video.
 */
object FullRecording {
    fun keep(context: Context) {
        Settings(context).undecided = emptySet()
        toast(context, R.string.saved)
    }

    fun delete(context: Context, done: () -> Unit = {}) {
        val app = context.applicationContext
        val settings = Settings(app)
        val keys = settings.undecided
        settings.undecided = emptySet()
        Thread {
            val library = VideoLibrary(app)
            val deleted = try {
                library.find(keys).map(library::delete).all { it }
            } catch (e: SecurityException) {
                Log.w("FullRecording", "Could not delete", e)
                false
            }
            Handler(Looper.getMainLooper()).post {
                toast(app, if (deleted) R.string.deleted else R.string.change_failed)
                done()
            }
        }.start()
    }

    private fun toast(context: Context, text: Int) =
        Toast.makeText(context.applicationContext, Settings.localized(context).getString(text), Toast.LENGTH_LONG).show()
}

/** Asks the question on top of the game. If it is not answered, the app asks when it is opened. */
@SuppressLint("StaticFieldLeak") // Only holds the application context.
object DecisionPrompt {
    private const val VISIBLE_MS = 30_000L
    private val handler = Handler(Looper.getMainLooper())
    private var view: View? = null
    private val timeout = Runnable { dismiss() }

    /** Returns false if the system does not let the app show it. */
    fun show(context: Context, duration: String): Boolean {
        dismiss()
        val app = context.applicationContext
        val texts = Settings.localized(app)
        val card = texts.card(border = Palette.SELECTED_BORDER)
        card.layoutDirection = texts.resources.configuration.layoutDirection
        card.addView(texts.text(texts.getString(R.string.finished_title, duration), 16.5f, Palette.TITLE))
        card.addView(
            texts.text(texts.getString(R.string.finished_question), 13.5f, Palette.NOTE),
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                topMargin = app.dp(9f)
                bottomMargin = app.dp(13f)
            }
        )
        val keep = Tile(texts, texts.getString(R.string.keep_full)).apply { isSelected = true }
        keep.setOnClickListener {
            dismiss()
            FullRecording.keep(app)
        }
        val delete = Tile(texts, texts.getString(R.string.delete_full))
        delete.setOnClickListener {
            if (delete.isSelected) {
                dismiss()
                FullRecording.delete(app)
            } else {
                // Deleting cannot be undone, so one accidental tap is not enough.
                delete.isSelected = true
                delete.text = texts.getString(R.string.tap_again)
            }
        }
        listOf(keep, delete).forEach { it.textSize = 14f }
        texts.addTileRows(card, listOf(keep, delete))

        @Suppress("DEPRECATION")
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            WindowManager.LayoutParams.TYPE_PHONE
        }
        val params = WindowManager.LayoutParams(
            minOf(app.dp(360f), app.resources.displayMetrics.widthPixels - app.dp(24f)), WRAP_CONTENT, type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.CENTER }
        try {
            windowManager(app).addView(card, params)
        } catch (e: RuntimeException) {
            Log.w("DecisionPrompt", "Overlay was refused", e)
            return false
        }
        view = card
        handler.postDelayed(timeout, VISIBLE_MS)
        return true
    }

    fun dismiss() {
        handler.removeCallbacks(timeout)
        view?.let { windowManager(it.context).removeViewImmediate(it) }
        view = null
    }

    private fun windowManager(context: Context) =
        context.applicationContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
}
