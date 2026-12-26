package com.daher.recorder

import android.annotation.SuppressLint
import android.annotation.TargetApi
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings.canDrawOverlays
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs

/**
 * Recording controls over the game.
 *
 * Normally only a thin mark on the edge of the screen is visible. Tapping it slides out the timer, pause
 * and stop. They slide back after a few seconds, on a touch in the game, or with the arrow. This is only
 * a view: hiding it never affects the recording. Both forms can be dragged to either side.
 */
@SuppressLint("ClickableViewAccessibility", "RtlHardcoded") // Position is a screen side, not a text direction.
class OverlayControls(
    private val context: Context,
    onPauseResume: () -> Unit,
    onStop: () -> Unit,
    onSaveReplay: () -> Unit
) {
    private val localized = Settings.localized(context)
    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val handler = Handler(Looper.getMainLooper())
    private val autoHide = Runnable { collapse() }
    private var shown = false
    private var canCollapse = false
    private var onRight = true

    /** Vertical position as a part of the screen height, so that it survives rotation. */
    private var heightFraction = 0.3f

    private val timer = TextView(context).apply {
        setTextColor(Color.WHITE)
        textSize = 14f
        gravity = Gravity.CENTER
        minWidth = context.dp(56f)
        minHeight = context.dp(44f)
    }
    private val pauseButton = button(R.drawable.ic_pause, R.string.pause) {
        onPauseResume()
        scheduleHide()
    }
    private val stopButton = button(R.drawable.ic_stop, R.string.stop_short, onStop)
    private val hideButton = button(R.drawable.ic_hide, R.string.hide_controls) { collapse() }

    private val buttons = LinearLayout(context).apply {
        layoutDirection = View.LAYOUT_DIRECTION_LTR
        gravity = Gravity.CENTER_VERTICAL
        addView(timer)
        addView(pauseButton)
        addView(stopButton)
        addView(hideButton)
    }

    private val replayButton = TextView(context).apply {
        text = localized.getString(R.string.save_replay)
        textSize = 11f
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(Color.WHITE)
        gravity = Gravity.CENTER
        maxLines = 1
        background = context.rounded(Palette.RED, Palette.RED, 11f)
        visibility = View.GONE
        setPadding(context.dp(10f), 0, context.dp(10f), 0)
        setOnClickListener {
            onSaveReplay()
            scheduleHide()
        }
    }
    private val resetReplayText = Runnable { replayButton.text = localized.getString(R.string.save_replay) }

    private val bar = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        layoutDirection = View.LAYOUT_DIRECTION_LTR
        background = context.rounded(Palette.CARD, Palette.SELECTED_BORDER, 22f)
        addView(buttons, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        addView(replayButton, LinearLayout.LayoutParams(MATCH_PARENT, context.dp(38f)).apply {
            setMargins(context.dp(9f), 0, context.dp(9f), context.dp(9f))
        })
    }

    /** The visible mark is 4 dp wide; the transparent rest makes it possible to hit with a finger. */
    private val markShape = View(context)
    private val mark = FrameLayout(context).apply {
        contentDescription = localized.getString(R.string.show_controls)
        visibility = View.GONE
        addView(markShape, FrameLayout.LayoutParams(context.dp(4f), context.dp(36f), Gravity.CENTER_VERTICAL))
        minimumWidth = context.dp(18f)
        minimumHeight = context.dp(52f)
        setOnClickListener { expand() }
    }

    private val root = FrameLayout(context).apply {
        addView(bar, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        addView(mark, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        setOnTouchListener { _, event ->
            if (event.actionMasked == MotionEvent.ACTION_OUTSIDE) collapse()
            false
        }
    }

    @Suppress("DEPRECATION")
    private val params = WindowManager.LayoutParams(
        WRAP_CONTENT,
        WRAP_CONTENT,
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            WindowManager.LayoutParams.TYPE_PHONE
        },
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
        PixelFormat.TRANSLUCENT
    )

    init {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            reachScreenEdge()
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            params.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        timer.setOnTouchListener(DragOrTap { collapse() })
        mark.setOnTouchListener(DragOrTap { mark.performClick() })
        applySide()
    }

    /** Beside a camera cutout too, but never under visible navigation buttons. */
    @TargetApi(Build.VERSION_CODES.R)
    private fun reachScreenEdge() {
        params.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        params.fitInsetsTypes = WindowInsets.Type.navigationBars()
    }

    fun show() {
        try {
            windowManager.addView(root, params)
            shown = true
        } catch (e: RuntimeException) {
            // Some systems refuse overlays even when the permission looks granted.
            Log.w("OverlayControls", "Overlay was refused", e)
        }
    }

    fun update(text: String, paused: Boolean, controlsEnabled: Boolean) {
        canCollapse = controlsEnabled
        timer.text = text
        pauseButton.setImageResource(if (paused) R.drawable.ic_play else R.drawable.ic_pause)
        pauseButton.contentDescription = localized.getString(if (paused) R.string.resume else R.string.pause)
        listOf(pauseButton, stopButton, hideButton).forEach { it.isEnabled = controlsEnabled }
    }

    /** Without enough free storage there is nothing to save from, so the button is hidden. */
    fun setReplayAvailable(available: Boolean) {
        replayButton.visibility = if (available) View.VISIBLE else View.GONE
    }

    /** Shows the progress of saving on the button for a moment. */
    fun showReplayState(text: String, final: Boolean) {
        handler.removeCallbacks(resetReplayText)
        replayButton.text = text
        if (final) handler.postDelayed(resetReplayText, 2_500)
    }

    /** Slides the controls off the screen and leaves only the mark. The countdown always stays visible. */
    fun collapse() {
        handler.removeCallbacks(autoHide)
        if (!shown || !canCollapse || bar.visibility != View.VISIBLE) return
        val distance = if (onRight) bar.width else -bar.width
        bar.animate().translationX(distance.toFloat()).setDuration(SLIDE_MS).withEndAction {
            bar.visibility = View.GONE
            mark.visibility = View.VISIBLE
        }.start()
    }

    private fun expand() {
        if (!shown) return
        bar.animate().cancel()
        mark.visibility = View.GONE
        bar.visibility = View.VISIBLE
        val width = if (bar.width > 0) bar.width else context.dp(200f)
        bar.translationX = (if (onRight) width else -width).toFloat()
        bar.animate().translationX(0f).setDuration(SLIDE_MS).withEndAction(null).start()
        scheduleHide()
    }

    private fun scheduleHide() {
        handler.removeCallbacks(autoHide)
        handler.postDelayed(autoHide, autoHideMs)
    }

    /** Call after rotation. */
    fun onScreenChanged() {
        applySide()
        if (shown) windowManager.updateViewLayout(root, params)
    }

    fun hide() {
        handler.removeCallbacks(autoHide)
        handler.removeCallbacks(resetReplayText)
        bar.animate().cancel()
        if (shown) windowManager.removeViewImmediate(root)
        shown = false
    }

    /** Attaches the window and the rounded corners to the current side. */
    private fun applySide() {
        val side = if (onRight) Gravity.RIGHT else Gravity.LEFT
        params.gravity = Gravity.TOP or side
        params.x = 0
        params.y = (heightFraction * screenHeight()).toInt()
        val r = context.dp(4f).toFloat()
        val radii = if (onRight) floatArrayOf(r, r, 0f, 0f, 0f, 0f, r, r) else floatArrayOf(0f, 0f, r, r, r, r, 0f, 0f)
        markShape.background = GradientDrawable().apply {
            setColor(Palette.RED)
            cornerRadii = radii
        }
        markShape.alpha = 0.6f
        (markShape.layoutParams as FrameLayout.LayoutParams).gravity = Gravity.CENTER_VERTICAL or side
        markShape.requestLayout()
        // The arrow is on the outer side and points off the screen.
        buttons.removeView(hideButton)
        buttons.addView(hideButton, if (onRight) buttons.childCount else 0)
        hideButton.rotation = if (onRight) 0f else 180f
    }

    private fun screenHeight() = context.resources.displayMetrics.heightPixels

    private fun button(icon: Int, label: Int, action: () -> Unit) = ImageButton(context).apply {
        setImageResource(icon)
        contentDescription = localized.getString(label)
        setBackgroundColor(Color.TRANSPARENT)
        minimumWidth = context.dp(44f)
        minimumHeight = context.dp(44f)
        setOnClickListener { action() }
    }

    /** Moves the window with the finger and snaps it to the nearer side, or reports a tap. */
    private inner class DragOrTap(private val onTap: () -> Unit) : View.OnTouchListener {
        private val slop = ViewConfiguration.get(context).scaledTouchSlop
        private var downX = 0f
        private var downY = 0f
        private var startY = 0
        private var dragging = false

        override fun onTouch(view: View, event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    handler.removeCallbacks(autoHide)
                    downX = event.rawX
                    downY = event.rawY
                    startY = params.y
                    dragging = false
                }
                MotionEvent.ACTION_MOVE -> follow(event)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    follow(event) // A fast flick can end without any move event.
                    if (dragging) {
                        onRight = event.rawX > context.resources.displayMetrics.widthPixels / 2
                        heightFraction = params.y.toFloat() / screenHeight()
                        onScreenChanged()
                    }
                    if (bar.visibility == View.VISIBLE) scheduleHide()
                    if (!dragging && event.actionMasked == MotionEvent.ACTION_UP) onTap()
                }
            }
            return true
        }

        private fun follow(event: MotionEvent) {
            val dx = event.rawX - downX
            val dy = event.rawY - downY
            if (abs(dx) > slop || abs(dy) > slop) dragging = true
            if (!dragging || !shown) return
            // With right gravity, x is the distance from the right edge.
            params.x = maxOf(0, (if (onRight) -dx else dx).toInt())
            params.y = (startY + dy.toInt()).coerceIn(0, maxOf(0, screenHeight() - root.height))
            windowManager.updateViewLayout(root, params)
        }
    }

    companion object {
        private const val SLIDE_MS = 180L

        /** Tests make this longer because emulators can be slow. */
        internal var autoHideMs = 4_000L

        fun allowed(context: Context) =
            Build.VERSION.SDK_INT < Build.VERSION_CODES.M || canDrawOverlays(context)
    }
}
