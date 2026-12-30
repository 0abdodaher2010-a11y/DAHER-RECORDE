package com.daher.recorder

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle

/** The same controls as during a recording, waiting for the next one. */
@SuppressLint("StaticFieldLeak")
object IdleMark {
    const val EXTRA_RECORD = "record_from_mark"
    private var controls: OverlayControls? = null

    fun show(context: Context) {
        val app = context.applicationContext
        if (controls != null || !Settings(app).floatingControls || !OverlayControls.allowed(app)) return
        val record = {
            app.startActivity(
                Intent(app, RecordAskActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
        val overlay = OverlayControls(app, record, { controls?.collapse() }, {})
        controls = overlay
        overlay.show()
        overlay.update("00:00", paused = true, controlsEnabled = true)
        overlay.collapse()
    }

    fun hide() {
        controls?.hide()
        controls = null
    }
}

/** An invisible screen that only asks for the screen capture permission. */
class RecordAskActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) return
        val needsMic = Settings(this).audio != AudioMode.NONE &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
        if (needsMic) {
            startActivity(Intent(this, MainActivity::class.java).putExtra(EXTRA, true))
            finish()
            return
        }
        val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val request = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            manager.createScreenCaptureIntent()
        }
        @Suppress("DEPRECATION")
        startActivityForResult(request, 1)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode == RESULT_OK && data != null) ScreenRecordService.start(this, data)
        finish()
    }

    private companion object {
        const val EXTRA = IdleMark.EXTRA_RECORD
    }
}
