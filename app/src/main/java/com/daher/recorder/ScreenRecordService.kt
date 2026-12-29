package com.daher.recorder

import android.Manifest
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import android.widget.Toast
import com.daher.recorder.RecorderState.Phase
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Keeps the recording alive while the user is in the game. */
class ScreenRecordService : Service() {
    private val main = Handler(Looper.getMainLooper())

    /** Starting and stopping encoders is slow, so it never runs on the main thread. */
    private val worker = Executors.newSingleThreadExecutor()
    private lateinit var settings: Settings
    private lateinit var texts: Context

    private var projection: MediaProjection? = null
    private var overlay: OverlayControls? = null
    private var audioMode = AudioMode.NONE
    private var countdown = 0
    private var canSaveReplay = false
    private var lastReplayNs = 0L

    /** Used only on [worker]. */
    private var recorder: ScreenRecorder? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        settings = Settings(this)
        texts = Settings.localized(this)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL, texts.getString(R.string.channel_name), NotificationManager.IMPORTANCE_LOW
            )
            notifications().createNotificationChannel(channel)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> if (RecorderState.phase == Phase.IDLE) begin(intent)
            ACTION_PAUSE_RESUME -> pauseOrResume()
            ACTION_SAVE_REPLAY -> saveReplay()
            ACTION_STOP -> stopRecording(null)
        }
        if (RecorderState.phase == Phase.IDLE) stopSelf()
        return START_NOT_STICKY
    }

    private fun begin(intent: Intent) {
        val audioAllowed = Build.VERSION.SDK_INT < Build.VERSION_CODES.M ||
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        audioMode = if (audioAllowed) settings.audio else AudioMode.NONE
        RecorderState.moveTo(Phase.STARTING)
        IdleMark.hide()
        try {
            // Android 10+ requires the foreground service to be running before the projection is used.
            enterForeground()
            @Suppress("DEPRECATION")
            val data = intent.getParcelableExtra<Intent>(EXTRA_DATA)!!
            val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val granted = manager.getMediaProjection(Activity.RESULT_OK, data)!!
            projection = granted
            // Android 14+ requires a callback before the virtual display is created.
            granted.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() = stopRecording(null)
            }, main)
        } catch (e: Exception) {
            Log.e(TAG, "Cannot start screen capture", e)
            toast(R.string.error_start)
            finish()
            return
        }
        if (settings.floatingControls && OverlayControls.allowed(this)) {
            overlay = OverlayControls(this, ::pauseOrResume, { stopRecording(null) }, ::saveReplay).also { it.show() }
        }
        // Time to switch to the game, so that the first frames and the orientation are the game's.
        countdown = COUNTDOWN_SECONDS
        main.post(tick)
    }

    private fun enterForeground() {
        val notification = notification()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification)
            return
        }
        val screen = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        if (audioMode.mic && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                startForeground(
                    NOTIFICATION_ID, notification, screen or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                )
                return
            } catch (e: SecurityException) {
                Log.w(TAG, "Microphone is not allowed in the background", e)
                audioMode = if (audioMode.game) AudioMode.GAME else AudioMode.NONE
            }
        }
        startForeground(NOTIFICATION_ID, notification, screen)
    }

    /** Runs every half second (every second in the countdown) while the service is active. */
    private val tick = object : Runnable {
        override fun run() {
            when (RecorderState.phase) {
                Phase.STARTING -> {
                    if (countdown == 0) {
                        overlay?.update("…", paused = false, controlsEnabled = false)
                        startRecorder()
                        return
                    }
                    overlay?.update(countdown.toString(), paused = false, controlsEnabled = false)
                    countdown--
                    main.postDelayed(this, 1000)
                }
                Phase.RECORDING, Phase.PAUSED -> {
                    updateOverlay()
                    if (OutputStore.freeBytes() < MIN_FREE_BYTES) {
                        stopRecording(R.string.error_storage)
                    } else {
                        main.postDelayed(this, 500)
                    }
                }
                Phase.IDLE, Phase.SAVING -> Unit
            }
        }
    }

    private fun startRecorder() {
        val source = projection ?: return
        if (OutputStore.freeBytes() < MIN_FREE_BYTES) {
            stopRecording(R.string.error_storage)
            return
        }
        val mode = audioMode
        worker.execute {
            val session = ScreenRecorder(this, source) { error ->
                Log.e(TAG, "Recording failed", error)
                main.post { stopRecording(R.string.error_recording) }
            }
            recorder = session
            try {
                session.start(mode)
                main.post {
                    if (RecorderState.phase != Phase.STARTING) return@post
                    if (!session.audioWorks) toast(R.string.audio_failed)
                    canSaveReplay = session.canSaveReplay
                    overlay?.setReplayAvailable(canSaveReplay)
                    changePhase(Phase.RECORDING)
                    main.post(tick)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Cannot start recorder", e)
                main.post { stopRecording(R.string.error_start) }
            }
        }
    }

    private fun pauseOrResume() {
        when (RecorderState.phase) {
            Phase.RECORDING -> {
                changePhase(Phase.PAUSED)
                control { it.pause() }
            }
            Phase.PAUSED -> {
                changePhase(Phase.RECORDING)
                control { it.resume() }
            }
            else -> Unit
        }
    }

    private fun control(action: (ScreenRecorder) -> Unit) = worker.execute {
        try {
            recorder?.let(action)
        } catch (e: RuntimeException) {
            Log.e(TAG, "Pause or resume failed", e)
            main.post { stopRecording(R.string.error_recording) }
        }
    }

    private fun saveReplay() {
        val pressedNs = System.nanoTime() // First of all, so that nothing after the press gets into the clip.
        val phase = RecorderState.phase
        if (!canSaveReplay || (phase != Phase.RECORDING && phase != Phase.PAUSED)) return
        if (pressedNs - lastReplayNs < DOUBLE_TAP_NS) return
        lastReplayNs = pressedNs
        overlay?.showReplayState(texts.getString(R.string.replay_saving), final = false)
        control { session -> session.saveReplay(pressedNs) { result -> main.post { onReplaySaved(result) } } }
    }

    private fun onReplaySaved(result: ReplayResult) {
        val time = durationText(result.durationMs)
        val message = when (result.status) {
            ReplayResult.Status.SAVED ->
                if (result.complete) {
                    texts.getString(R.string.replay_saved)
                } else {
                    texts.getString(R.string.replay_saved_shorter, time)
                }
            ReplayResult.Status.NOTHING_YET -> texts.getString(R.string.replay_nothing)
            ReplayResult.Status.NO_SPACE -> texts.getString(R.string.error_storage)
            ReplayResult.Status.FAILED -> texts.getString(R.string.replay_failed)
        }
        val saved = result.status == ReplayResult.Status.SAVED
        overlay?.showReplayState(if (saved) "✓ $time" else "✕", final = true)
        toast(message)
    }

    /** Saves what was recorded. [problem] is the message to show if this was not the user's choice. */
    private fun stopRecording(problem: Int?) {
        if (RecorderState.phase == Phase.IDLE || RecorderState.phase == Phase.SAVING) return
        changePhase(Phase.SAVING)
        main.removeCallbacks(tick)
        overlay?.hide()
        overlay = null
        worker.execute {
            val result = save()
            main.post {
                if (problem != null) toast(problem)
                val duration = RecorderState.elapsedText
                finish()
                if (result == null) return@post
                if (result.inAppFolder && result.files.isNotEmpty()) toast(R.string.saved_app_folder)
                if (result.slowedTo != null) toast(texts.getString(R.string.slowed_down, result.slowedTo))
                if (result.files.isNotEmpty()) askAboutRecording(duration)
            }
        }
    }

    private fun askAboutRecording(duration: String) {
        // The open app asks by itself.
        if (MainActivity.visible) return
        if (OverlayControls.allowed(this) && DecisionPrompt.show(this, duration)) return
        val builder = notificationBuilder()
            .setContentTitle(texts.getString(R.string.finished_title, duration))
            .setContentText(texts.getString(R.string.finished_question))
            .setAutoCancel(true)
        notifications().notify(FINISHED_ID, builder.build())
    }

    private fun save(): ScreenRecorder.Result? {
        val session = recorder ?: return null
        recorder = null
        return try {
            session.stop().also {
                // Kept until the user decides, even if the app is closed right now.
                if (it.files.isNotEmpty()) settings.undecided += it.files
            }
        } catch (e: RuntimeException) {
            Log.e(TAG, "Saving failed", e)
            null
        }
    }

    private fun finish() {
        projection?.stop()
        projection = null
        RecorderState.moveTo(Phase.IDLE)
        @Suppress("DEPRECATION")
        stopForeground(true)
        IdleMark.show(this)
        stopSelf()
    }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        overlay?.hide()
        // Normally there is nothing left to do. If the system stops the service early, save the video.
        worker.execute { save() }
        worker.shutdown()
        worker.awaitTermination(4, TimeUnit.SECONDS)
        projection?.stop()
        if (RecorderState.phase != Phase.IDLE) RecorderState.moveTo(Phase.IDLE)
        super.onDestroy()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        overlay?.onScreenChanged()
    }

    private fun changePhase(phase: Phase) {
        val recordingBegins = RecorderState.phase == Phase.STARTING && phase == Phase.RECORDING
        RecorderState.moveTo(phase)
        updateOverlay()
        // From the first second only the thin mark at the edge may be over the game.
        if (recordingBegins) overlay?.collapse()
        notifications().notify(NOTIFICATION_ID, notification())
    }

    private fun updateOverlay() {
        val phase = RecorderState.phase
        overlay?.update(RecorderState.elapsedText, phase == Phase.PAUSED, controlsEnabled = true)
    }

    @Suppress("DEPRECATION")
    private fun notificationBuilder(): Notification.Builder {
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL)
        } else {
            Notification.Builder(this)
        }
        return builder.setSmallIcon(R.drawable.ic_record).setContentIntent(
            PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), pendingFlags())
        )
    }

    private fun notification(): Notification {
        val phase = RecorderState.phase
        val builder = notificationBuilder()
            .setContentTitle(texts.getString(R.string.app_name))
            .setContentText(statusText(texts))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
        if (phase == Phase.RECORDING) {
            builder.setContentText(texts.getString(R.string.state_recording, ""))
                .setUsesChronometer(true)
                .setWhen(System.currentTimeMillis() - RecorderState.elapsedMs)
        }
        if (phase == Phase.RECORDING || phase == Phase.PAUSED) {
            val paused = phase == Phase.PAUSED
            builder.addAction(
                action(
                    ACTION_PAUSE_RESUME,
                    if (paused) R.drawable.ic_play else R.drawable.ic_pause,
                    if (paused) R.string.resume else R.string.pause
                )
            )
            builder.addAction(action(ACTION_STOP, R.drawable.ic_stop, R.string.stop_short))
            if (canSaveReplay) {
                builder.addAction(action(ACTION_SAVE_REPLAY, R.drawable.ic_replay, R.string.save_replay))
            }
        }
        // Android 12+ may otherwise wait 10 seconds before it shows the controls.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        }
        return builder.build()
    }

    @Suppress("DEPRECATION")
    private fun action(action: String, icon: Int, label: Int) = Notification.Action.Builder(
        icon,
        texts.getString(label),
        PendingIntent.getService(this, action.hashCode(), command(this, action), pendingFlags())
    ).build()

    private fun pendingFlags() = PendingIntent.FLAG_UPDATE_CURRENT or
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0

    private fun notifications() = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    private fun toast(text: Int) = toast(texts.getString(text))

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

    companion object {
        private const val TAG = "ScreenRecordService"
        private const val CHANNEL = "recording"
        private const val NOTIFICATION_ID = 1
        private const val FINISHED_ID = 2
        private const val COUNTDOWN_SECONDS = 3
        private const val DOUBLE_TAP_NS = 1_000_000_000L
        private const val MIN_FREE_BYTES = 100_000_000L
        private const val EXTRA_DATA = "data"
        private const val ACTION_START = "com.daher.recorder.START"
        const val ACTION_PAUSE_RESUME = "com.daher.recorder.PAUSE_RESUME"
        const val ACTION_SAVE_REPLAY = "com.daher.recorder.SAVE_REPLAY"
        const val ACTION_STOP = "com.daher.recorder.STOP"

        fun command(context: Context, action: String): Intent =
            Intent(context, ScreenRecordService::class.java).setAction(action)

        /** [data] is the result of the system's screen capture dialog. */
        fun start(context: Context, data: Intent) {
            val intent = command(context, ACTION_START).putExtra(EXTRA_DATA, data)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun statusText(context: Context): String = when (RecorderState.phase) {
            Phase.IDLE -> context.getString(R.string.note_idle)
            Phase.STARTING -> context.getString(R.string.state_starting)
            Phase.RECORDING -> context.getString(R.string.state_recording, RecorderState.elapsedText)
            Phase.PAUSED -> context.getString(R.string.state_paused, RecorderState.elapsedText)
            Phase.SAVING -> context.getString(R.string.state_saving)
        }
    }
}
