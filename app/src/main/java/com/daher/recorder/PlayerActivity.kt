package com.daher.recorder

import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import android.widget.VideoView

/** Plays a recording inside the app. A tap shows or hides the controls. */
class PlayerActivity : LocalizedActivity() {
    private lateinit var video: VideoView
    private lateinit var controls: View
    private lateinit var title: View
    private lateinit var playButton: ImageButton
    private lateinit var seekBar: SeekBar
    private lateinit var time: TextView
    private var position = 0
    private var playing = true
    private var seeking = false

    private val handler = Handler(Looper.getMainLooper())
    private val progress = object : Runnable {
        override fun run() {
            if (!seeking) seekBar.progress = video.currentPosition
            showTime(seekBar.progress)
            handler.postDelayed(this, 300)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        position = savedInstanceState?.getInt(STATE_POSITION) ?: 0
        playing = savedInstanceState?.getBoolean(STATE_PLAYING) ?: true
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        video = VideoView(this)
        playButton = ImageButton(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
            setOnClickListener { if (video.isPlaying) pause() else play() }
        }
        seekBar = SeekBar(this).apply {
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar, value: Int, fromUser: Boolean) {
                    if (fromUser) showTime(value)
                }

                override fun onStartTrackingTouch(bar: SeekBar) {
                    seeking = true
                }

                override fun onStopTrackingTouch(bar: SeekBar) {
                    seeking = false
                    video.seekTo(bar.progress)
                }
            })
        }
        time = text("", 13f, Color.WHITE).apply { textDirection = View.TEXT_DIRECTION_LTR }
        controls = LinearLayout(this).apply {
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(0xA0000000.toInt())
            setPadding(dp(6f), dp(4f), dp(14f), dp(4f))
            addView(playButton, dp(48f), dp(48f))
            addView(seekBar, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(time)
        }
        title = text(intent.getStringExtra(EXTRA_TITLE).orEmpty(), 16f, Color.WHITE).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setBackgroundColor(0xA0000000.toInt())
            setPadding(dp(17f), dp(14f), dp(17f), dp(14f))
        }
        setContentView(FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            fitsSystemWindows = true
            addView(video, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT, Gravity.CENTER))
            addView(title, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.TOP))
            addView(controls, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM))
            setOnClickListener { showControls(controls.visibility != View.VISIBLE) }
        })

        video.setOnPreparedListener { player ->
            seekBar.max = video.duration
            if (player.videoWidth > player.videoHeight) {
                requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            }
            // seekTo(1) shows the first frame while paused.
            video.seekTo(maxOf(1, position))
            if (playing) play() else pause()
        }
        video.setOnCompletionListener {
            showPlayIcon(false)
            playing = false
            showControls(true)
        }
        video.setOnErrorListener { _, _, _ ->
            Toast.makeText(this, R.string.play_failed, Toast.LENGTH_LONG).show()
            finish()
            true
        }
        video.setVideoURI(intent.data)
    }

    private fun play() {
        playing = true
        video.start()
        showPlayIcon(true)
    }

    private fun pause() {
        playing = false
        video.pause()
        showPlayIcon(false)
    }

    private fun showPlayIcon(isPlaying: Boolean) {
        playButton.setImageResource(if (isPlaying) R.drawable.ic_pause else R.drawable.ic_play)
        playButton.contentDescription = getString(if (isPlaying) R.string.pause else R.string.open_last)
    }

    private fun showTime(ms: Int) {
        val value = "${durationText(ms.toLong())} / ${durationText(seekBar.max.toLong())}"
        if (time.text.toString() != value) time.text = value
    }

    private fun showControls(visible: Boolean) {
        val state = if (visible) View.VISIBLE else View.GONE
        controls.visibility = state
        title.visibility = state
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = if (visible) 0 else {
            View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        }
    }

    override fun onResume() {
        super.onResume()
        handler.post(progress)
    }

    override fun onPause() {
        handler.removeCallbacks(progress)
        position = video.currentPosition
        video.pause()
        super.onPause()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(STATE_POSITION, position)
        outState.putBoolean(STATE_PLAYING, playing)
    }

    companion object {
        private const val EXTRA_TITLE = "title"
        private const val STATE_POSITION = "position"
        private const val STATE_PLAYING = "playing"

        fun open(context: Context, recording: Recording) = context.startActivity(
            Intent(context, PlayerActivity::class.java)
                .setData(recording.source).putExtra(EXTRA_TITLE, recording.title)
        )
    }
}
