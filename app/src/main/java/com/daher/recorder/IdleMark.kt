package com.daher.recorder

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.os.Build
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout

@SuppressLint("StaticFieldLeak", "RtlHardcoded")
object IdleMark {
    const val EXTRA_RECORD = "record_from_mark"
    private var view: View? = null

    fun show(context: Context) {
        val app = context.applicationContext
        if (view != null || !Settings(app).floatingControls || !OverlayControls.allowed(app)) return
        val mark = FrameLayout(app).apply {
            contentDescription = Settings.localized(app).getString(R.string.start)
            val shape = View(app).apply {
                setBackgroundColor(Palette.RED)
                alpha = 0.6f
            }
            addView(shape, FrameLayout.LayoutParams(app.dp(4f), app.dp(36f), Gravity.CENTER_VERTICAL or Gravity.RIGHT))
            setOnClickListener {
                app.startActivity(
                    Intent(app, MainActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        .putExtra(EXTRA_RECORD, true)
                )
            }
        }
        @Suppress("DEPRECATION")
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            WindowManager.LayoutParams.TYPE_PHONE
        }
        val params = WindowManager.LayoutParams(
            app.dp(18f), app.dp(52f), type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT
        )
        params.gravity = Gravity.TOP or Gravity.RIGHT
        params.y = (app.resources.displayMetrics.heightPixels * 0.3f).toInt()
        try {
            manager(app).addView(mark, params)
            view = mark
        } catch (e: RuntimeException) {
            Log.w("IdleMark", "Overlay was refused", e)
        }
    }

    fun hide() {
        view?.let { manager(it.context).removeView(it) }
        view = null
    }

    private fun manager(context: Context) =
        context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
}
