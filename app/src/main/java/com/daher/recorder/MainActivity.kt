package com.daher.recorder

import android.Manifest
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION
import android.util.DisplayMetrics
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.daher.recorder.RecorderState.Phase
import kotlin.math.roundToInt

class MainActivity : LocalizedActivity() {
    private lateinit var settings: Settings
    private lateinit var pill: TextView
    private lateinit var clockView: TextView
    private lateinit var noteView: TextView
    private lateinit var recordIcon: View
    private lateinit var recordLabel: TextView
    private lateinit var recordButton: LinearLayout
    private lateinit var pauseButton: Tile
    private lateinit var qualityCard: OptionCard<Int>
    private lateinit var fpsCard: OptionCard<Int>
    private lateinit var bitrateCard: OptionCard<Bitrate>
    private lateinit var lightRow: ToggleRow
    private lateinit var deviceValue: TextView
    private lateinit var deviceNote: TextView
    private lateinit var useRecommended: Tile
    private var device: DeviceProfile? = null
    private var question: AlertDialog? = null
    private lateinit var gameRow: ToggleRow
    private lateinit var micRow: ToggleRow
    private lateinit var floatingRow: ToggleRow
    private lateinit var summaryValue: TextView
    private lateinit var summaryBitrate: TextView
    private lateinit var latestRow: VideoRow
    private lateinit var videosNote: TextView
    private lateinit var allVideosTile: Tile
    private lateinit var library: VideoLibrary
    private val loader = Background(this)
    private var fromMark = false

    /** Everything that must not change during a recording. */
    private val optionViews = ArrayList<View>()

    private val handler = Handler(Looper.getMainLooper())
    private val stateListener: () -> Unit = {
        refresh()
        if (RecorderState.phase == Phase.IDLE) {
            loadVideos()
            loadDevice() // The last recording may have shown that the encoder is slower than it claims.
            if (visible) askAboutRecording()
        }
    }
    private val clock = object : Runnable {
        override fun run() {
            showClock()
            handler.postDelayed(this, 500)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settings = Settings(this)
        library = VideoLibrary(this)
        setupUi()
        loadDevice()
        if (savedInstanceState == null) handleMark(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleMark(intent)
    }

    /** Starts a recording when the screen was opened from the mark. */
    private fun handleMark(intent: Intent?) {
        if (intent?.getBooleanExtra(IdleMark.EXTRA_RECORD, false) != true) return
        intent.removeExtra(IdleMark.EXTRA_RECORD)
        if (RecorderState.phase != Phase.IDLE) return
        fromMark = true
        onRecordClicked()
    }

    override fun onStart() {
        super.onStart()
        RecorderState.addListener(stateListener)
        handler.post(clock)
    }

    override fun onResume() {
        super.onResume()
        visible = true
        refresh()
        loadVideos()
        askAboutRecording()
    }

    override fun onPause() {
        visible = false
        super.onPause()
    }

    override fun onDestroy() {
        question?.dismiss()
        super.onDestroy()
    }

    override fun onStop() {
        RecorderState.removeListener(stateListener)
        handler.removeCallbacks(clock)
        super.onStop()
    }

    private fun setupUi() {
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(17f), dp(14f), dp(17f), dp(28f))
        }
        fun add(view: View, option: Boolean = true) {
            if (option) optionViews.add(view)
            page.addView(view, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                bottomMargin = dp(14.5f)
            })
        }

        add(header())
        add(statusCard(), option = false)
        add(videosCard(), option = false)
        qualityCard = OptionCard(
            this, getString(R.string.quality), VideoSpecs.QUALITIES, settings.quality, ::qualityName
        ) {
            settings.quality = it
            if (it > Settings.LIGHT_QUALITY) leaveLightMode()
            if (it > screenShortSide()) toast(getString(R.string.limit_quality, screenShortSide()))
            refreshSummary()
        }
        add(qualityCard)
        fpsCard = OptionCard(
            this, getString(R.string.frame_rate), VideoSpecs.FRAME_RATES, settings.fps, { "$it FPS" }
        ) {
            settings.fps = it
            if (it > Settings.LIGHT_FPS) leaveLightMode()
            if (it > screenRefreshRate()) toast(getString(R.string.limit_fps, screenRefreshRate()))
            refreshSummary()
        }
        add(fpsCard)
        bitrateCard = OptionCard(
            this, getString(R.string.bitrate), Bitrate.values().toList(), settings.bitrate, ::bitrateName
        ) {
            settings.bitrate = it
            if (it.factor > Bitrate.MEDIUM.factor) leaveLightMode()
            refreshSummary()
        }
        add(bitrateCard)
        add(audioCard())
        add(summaryCard(), option = false)
        add(deviceCard())
        add(OptionCard(
            this, getString(R.string.orientation), VideoOrientation.values().toList(), settings.orientation,
            {
                getString(
                    when (it) {
                        VideoOrientation.AUTO -> R.string.orientation_auto
                        VideoOrientation.LANDSCAPE -> R.string.orientation_landscape
                        VideoOrientation.PORTRAIT -> R.string.orientation_portrait
                    }
                )
            }
        ) { settings.orientation = it })
        add(controlsCard()); add(adBanner(this), option = false)
        page.addView(text(getString(R.string.app_name), 11.5f, Palette.FOOTER).apply {
            textAlignment = View.TEXT_ALIGNMENT_CENTER
            setPadding(0, dp(12f), 0, 0)
        })

        // Android 15 draws apps under the system bars; fitsSystemWindows keeps the content clear of them.
        setContentView(ScrollView(this).apply {
            id = R.id.main_scroll // Keeps the scroll position when the screen is rebuilt.
            fitsSystemWindows = true
            isFillViewport = true
            addView(page, MATCH_PARENT, WRAP_CONTENT)
        })
        refreshSummary()
    }

    /** The unmodified main image. Its empty black top and bottom continue outside of the banner. */
    private fun header() = FrameLayout(this).apply {
        setBackgroundColor(Color.BLACK)
        roundCorners(18f)
        val width = minOf(resources.displayMetrics.widthPixels - dp(34f), dp(420f))
        addView(ImageView(context).apply {
            setImageResource(R.drawable.main_image)
            scaleType = ImageView.ScaleType.CENTER_CROP
            contentDescription = getString(R.string.app_name)
        }, FrameLayout.LayoutParams(width, width * 6 / 10, Gravity.CENTER))
        addView(pill(getString(R.string.switch_language)).apply {
            setOnClickListener {
                settings.arabic = !settings.arabic
                recreate()
            }
        }, FrameLayout.LayoutParams(WRAP_CONTENT, dp(28.5f), Gravity.TOP or Gravity.END).apply {
            setMargins(dp(9f), dp(9f), dp(9f), 0)
        })
    }

    private fun pill(label: String) = text(label, 12f, Palette.TILE_TEXT).apply {
        gravity = Gravity.CENTER
        background = rounded(Palette.PILL, Palette.PILL, 18f)
        setPadding(dp(11.5f), 0, dp(11.5f), 0)
    }

    private fun statusCard() = card().apply {
        val top = LinearLayout(context)
        top.gravity = Gravity.CENTER_VERTICAL
        top.addView(
            context.text(getString(R.string.status_title), 16.5f, Palette.TITLE),
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
        )
        pill = pill("")
        top.addView(pill, WRAP_CONTENT, dp(28.5f))
        addView(top)

        clockView = context.text("", 38f, Color.WHITE).apply {
            textDirection = View.TEXT_DIRECTION_LTR
            textAlignment = View.TEXT_ALIGNMENT_CENTER
            fontFeatureSettings = "tnum" // Digits of equal width, so the clock does not shake.
        }
        addView(clockView, spaced(18f))
        addView(context.text(getString(R.string.capture_caption), 12.5f, Palette.CAPTION).apply {
            textDirection = View.TEXT_DIRECTION_LTR
            textAlignment = View.TEXT_ALIGNMENT_CENTER
        }, spaced(9f))

        recordIcon = View(context)
        recordLabel = context.text("", 16.5f, Color.WHITE)
        recordButton = LinearLayout(context).apply {
            gravity = Gravity.CENTER
            background = rounded(Palette.RED, Palette.RED, 13f)
            isFocusable = true
            addView(recordIcon, dp(12.5f), dp(12.5f))
            addView(recordLabel, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                marginStart = dp(6f)
            })
            setOnClickListener { onRecordClicked() }
        }
        addView(recordButton, spaced(17f, dp(52.5f)))

        pauseButton = Tile(context, "")
        pauseButton.setOnClickListener {
            startService(ScreenRecordService.command(context, ScreenRecordService.ACTION_PAUSE_RESUME))
        }
        addView(pauseButton, spaced(9f, dp(47.5f)))

        noteView = context.text("", 13f, Palette.NOTE).apply { setLineSpacing(dp(4f).toFloat(), 1f) }
        addView(noteView, spaced(15f))
    }

    private fun audioCard() = card().apply {
        addView(context.text(getString(R.string.audio), 16.5f, Palette.TITLE), titleParams())
        gameRow = ToggleRow(context, getString(R.string.audio_game)) { on ->
            if (on && !AudioMode.gameAudioSupported) {
                gameRow.checked = false
                toast(getString(R.string.audio_old_android))
            } else {
                settings.audio = AudioMode.of(mic = settings.audio.mic, game = on)
            }
        }
        micRow = ToggleRow(context, getString(R.string.audio_mic)) { on ->
            settings.audio = AudioMode.of(mic = on, game = settings.audio.game)
        }
        gameRow.checked = settings.audio.game
        micRow.checked = settings.audio.mic
        addView(gameRow)
        addView(View(context).apply { setBackgroundColor(Palette.TILE_BORDER) }, MATCH_PARENT, dp(1f))
        addView(micRow)
    }

    private fun summaryCard() = card(Palette.SUMMARY, Palette.SUMMARY_BORDER).apply {
        addView(context.text(getString(R.string.summary_title), 16.5f, Palette.TITLE))
        summaryValue = context.text("", 20f, Palette.SUMMARY_VALUE)
        summaryValue.textDirection = View.TEXT_DIRECTION_LTR
        addView(summaryValue, spaced(11f))
        summaryBitrate = context.text("", 14f, Palette.NOTE)
        addView(summaryBitrate, spaced(9f))
    }

    private fun controlsCard() = card().apply {
        addView(context.text(getString(R.string.controls_title), 16.5f, Palette.TITLE), titleParams())
        floatingRow = ToggleRow(context, getString(R.string.floating_controls), ::onFloatingToggled)
        addView(floatingRow)
    }

    private fun videosCard() = card().apply {
        addView(context.text(getString(R.string.my_videos), 16.5f, Palette.TITLE), titleParams())
        latestRow = VideoRow(this@MainActivity, library, this@MainActivity.loader)
        latestRow.visibility = View.GONE
        addView(latestRow, MATCH_PARENT, WRAP_CONTENT)
        videosNote = context.text(getString(R.string.no_videos), 13f, Palette.NOTE)
        addView(videosNote)
        allVideosTile = Tile(context, getString(R.string.all_videos))
        allVideosTile.setOnClickListener { startActivity(Intent(context, VideosActivity::class.java)) }
        addView(allVideosTile, spaced(13f, dp(47.5f)))
    }

    private fun loadVideos() = loader.run({ library.list(newestFirst = true) }) { videos ->
        val latest = videos.firstOrNull()
        latestRow.visibility = if (latest != null) View.VISIBLE else View.GONE
        videosNote.visibility = if (latest == null) View.VISIBLE else View.GONE
        latest?.let(latestRow::show)
        allVideosTile.text =
            if (latest == null) getString(R.string.all_videos) else getString(R.string.all_videos_count, videos.size)
    }

    private fun spaced(top: Float, height: Int = WRAP_CONTENT) =
        LinearLayout.LayoutParams(MATCH_PARENT, height).apply { topMargin = dp(top) }

    private fun qualityName(quality: Int) = when (quality) {
        720 -> "720p HD"
        1080 -> "1080p Full HD"
        1440 -> "1440p 2K"
        else -> "${quality}p"
    }

    private fun bitrateName(bitrate: Bitrate) = getString(
        when (bitrate) {
            Bitrate.AUTO -> R.string.bitrate_auto
            Bitrate.LOW -> R.string.bitrate_low
            Bitrate.MEDIUM -> R.string.bitrate_medium
            Bitrate.HIGH -> R.string.bitrate_high
        }
    )

    private fun refreshSummary() {
        val choice = settings.choice
        summaryValue.text = "${qualityName(choice.quality)} • ${choice.fps} FPS"
        summaryBitrate.text = getString(R.string.summary_bitrate, bitrateName(choice.bitrate))
        refreshDevice()
    }

    /** What suits this phone, and what the current choice really records on it. */
    private fun deviceCard() = card().apply {
        addView(context.text(getString(R.string.device_title), 16.5f, Palette.TITLE))
        deviceValue = context.text("…", 20f, Palette.SUMMARY_VALUE)
        deviceValue.textDirection = View.TEXT_DIRECTION_LTR
        addView(deviceValue, spaced(11f))
        deviceNote = context.text("", 13f, Palette.NOTE).apply { setLineSpacing(dp(4f).toFloat(), 1f) }
        addView(deviceNote, spaced(9f))
        useRecommended = Tile(context, getString(R.string.use_recommended))
        useRecommended.setOnClickListener { device?.let { applyChoice(it.recommended) } }
        addView(useRecommended, spaced(13f, dp(47.5f)))
        lightRow = ToggleRow(context, getString(R.string.light_mode)) { on ->
            settings.lightMode = on
            refreshSummary()
        }
        lightRow.checked = settings.lightMode
        addView(lightRow, spaced(9f))
    }

    private fun loadDevice() = loader.run({ DeviceProfile.of(this) }) { profile ->
        device = profile
        if (!settings.hasVideoChoice) applyChoice(profile.recommended) else refreshDevice()
    }

    private fun applyChoice(choice: VideoChoice) {
        settings.quality = choice.quality
        settings.fps = choice.fps
        settings.bitrate = choice.bitrate
        qualityCard.select(choice.quality)
        fpsCard.select(choice.fps)
        bitrateCard.select(choice.bitrate)
        leaveLightMode()
        refreshSummary()
    }

    private fun leaveLightMode() {
        settings.lightMode = false
        lightRow.checked = false
    }

    private fun refreshDevice() {
        val profile = device ?: return
        val best = profile.recommended
        deviceValue.text = "${qualityName(best.quality)} • ${best.fps} FPS"
        val tier = getString(
            when (profile.tier) {
                DeviceProfile.Tier.LOW -> R.string.tier_low
                DeviceProfile.Tier.MEDIUM -> R.string.tier_medium
                DeviceProfile.Tier.HIGH -> R.string.tier_high
            }
        )
        val choice = settings.choice
        val plan = profile.plan(choice, settings.orientation)
        val actual = if (plan == null) "" else getString(
            R.string.device_actual, "${minOf(plan.width, plan.height)}×${maxOf(plan.width, plan.height)}", "${plan.fps}",
            (plan.bitRate(choice.bitrate) / 100_000 / 10.0).toString()
        )
        deviceNote.text = getString(R.string.device_note, tier, "${profile.refreshRate}") + "\n" + actual
        useRecommended.isSelected = !settings.lightMode && choice == best
    }

    /** A finished recording is already saved; the user can keep it or delete it. */
    private fun askAboutRecording() {
        if (RecorderState.phase != Phase.IDLE || question?.isShowing == true) return
        if (settings.undecided.isEmpty()) return
        DecisionPrompt.dismiss()
        question = AlertDialog.Builder(this)
            .setTitle(R.string.finished_app_title)
            .setMessage(R.string.finished_question)
            .setPositiveButton(R.string.keep_full) { _, _ -> FullRecording.keep(this) }
            .setNegativeButton(R.string.delete_full) { _, _ -> confirmDelete() }
            .setCancelable(false)
            .show()
    }

    private fun confirmDelete() {
        question = AlertDialog.Builder(this)
            .setTitle(R.string.delete_question)
            .setMessage(R.string.delete_full_warning)
            .setPositiveButton(R.string.delete) { _, _ -> FullRecording.delete(this) { if (!isDestroyed) loadVideos() } }
            .setNegativeButton(R.string.keep_full) { _, _ -> FullRecording.keep(this) }
            .setCancelable(false)
            .show()
    }

    private fun refresh() {
        val phase = RecorderState.phase
        val active = phase == Phase.RECORDING || phase == Phase.PAUSED
        showClock()
        pill.text = when (phase) {
            Phase.IDLE -> "READY"
            Phase.STARTING -> "STARTING"
            Phase.RECORDING -> "REC"
            Phase.PAUSED -> "PAUSED"
            Phase.SAVING -> "SAVING"
        }
        (pill.background as GradientDrawable).setColor(
            if (phase == Phase.RECORDING) Palette.RED else Palette.PILL
        )
        pill.setTextColor(if (phase == Phase.RECORDING) Color.WHITE else Palette.TILE_TEXT)
        noteView.text = if (active && settings.floatingControls && OverlayControls.allowed(this)) {
            getString(R.string.note_active)
        } else {
            ScreenRecordService.statusText(this)
        }
        noteView.visibility = if (active && !OverlayControls.allowed(this)) View.GONE else View.VISIBLE
        recordLabel.setText(if (active) R.string.stop else R.string.start)
        recordIcon.background = rounded(Color.WHITE, Color.WHITE, if (active) 2f else 7f)
        recordButton.isEnabled = active || phase == Phase.IDLE
        recordButton.alpha = if (recordButton.isEnabled) 1f else 0.5f
        pauseButton.visibility = if (active) View.VISIBLE else View.GONE
        pauseButton.setText(if (phase == Phase.PAUSED) R.string.resume else R.string.pause)
        optionViews.forEach { setEnabledDeep(it, phase == Phase.IDLE) }
        floatingRow.checked = settings.floatingControls && OverlayControls.allowed(this)
    }

    /** Redraws only when the second changes. */
    private fun showClock() {
        val time = RecorderState.clockText
        if (clockView.text.toString() != time) clockView.text = time
    }

    private fun setEnabledDeep(view: View, enabled: Boolean) {
        view.isEnabled = enabled 
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                setEnabledDeep(view.getChildAt(i), enabled)
            }
        }
    }

    private fun onFloatingToggled(enabled: Boolean) {
        if (!enabled) IdleMark.hide()
        settings.floatingControls = enabled
        if (enabled && !OverlayControls.allowed(this) && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            toast(R.string.floating_hint)
            try {
                startActivity(Intent(ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            } catch (e: ActivityNotFoundException) {
                floatingRow.checked = false
            }
        }
    }

    private fun onRecordClicked() {
        if (RecorderState.phase != Phase.IDLE) {
            startService(ScreenRecordService.command(this, ScreenRecordService.ACTION_STOP))
            return
        }
        val missing = wantedPermissions().filterNot(::isGranted)
        if (missing.isNotEmpty() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            requestPermissions(missing.toTypedArray(), REQUEST_PERMISSIONS)
        } else {
            askForScreenCapture()
        }
    }

    private fun wantedPermissions() = buildList {
        if (settings.audio != AudioMode.NONE) add(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) add(Manifest.permission.POST_NOTIFICATIONS)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
    }

    private fun isGranted(permission: String) = Build.VERSION.SDK_INT < Build.VERSION_CODES.M ||
        checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST_PERMISSIONS || grantResults.isEmpty()) return
        if (settings.audio != AudioMode.NONE && !isGranted(Manifest.permission.RECORD_AUDIO)) {
            toast(R.string.mic_denied)
        }
        askForScreenCapture()
    }

    private fun askForScreenCapture() {
        val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
        try {
            val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                manager!!.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
            } else {
                manager!!.createScreenCaptureIntent()
            }
            @Suppress("DEPRECATION")
            startActivityForResult(intent, REQUEST_CAPTURE)
        } catch (e: RuntimeException) {
            toast(R.string.error_start)
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_CAPTURE) return
        if (resultCode == RESULT_OK && data != null) {
            toast(R.string.state_starting)
            ScreenRecordService.start(this, data)
        } else {
            toast(R.string.consent_denied)
        }
        if (fromMark) {
            fromMark = false
            window.decorView.postDelayed({ moveTaskToBack(true) }, 500)
        }
    }

    private fun defaultDisplay(): Display =
        (getSystemService(Context.DISPLAY_SERVICE) as DisplayManager).getDisplay(Display.DEFAULT_DISPLAY)

    @Suppress("DEPRECATION")
    private fun screenShortSide(): Int {
        val metrics = DisplayMetrics()
        defaultDisplay().getRealMetrics(metrics)
        return minOf(metrics.widthPixels, metrics.heightPixels)
    }

    private fun screenRefreshRate(): Int {
        val display = defaultDisplay()
        val rate = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            display.supportedModes.maxOfOrNull { it.refreshRate } ?: display.refreshRate
        } else {
            display.refreshRate
        }
        return rate.roundToInt()
    }

    private fun toast(text: Int) = toast(getString(text))

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

    companion object {
        private const val REQUEST_PERMISSIONS = 1001
        private const val REQUEST_CAPTURE = 1002

        var visible = false
            private set
    }
}
