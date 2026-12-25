package com.daher.recorder

import android.os.SystemClock

/** What the recorder is doing now. Shared by the service, the activity and the overlay; main thread only. */
object RecorderState {
    enum class Phase { IDLE, STARTING, RECORDING, PAUSED, SAVING }

    private val listeners = LinkedHashSet<() -> Unit>()
    private var accumulatedMs = 0L
    private var runningSince = 0L

    var phase = Phase.IDLE
        private set

    val elapsedMs: Long
        get() = accumulatedMs +
            if (phase == Phase.RECORDING) SystemClock.elapsedRealtime() - runningSince else 0L

    val elapsedText: String
        get() {
            val seconds = elapsedMs / 1000
            return if (seconds >= 3600) {
                "%d:%02d:%02d".format(java.util.Locale.US, seconds / 3600, seconds / 60 % 60, seconds % 60)
            } else {
                "%02d:%02d".format(java.util.Locale.US, seconds / 60, seconds % 60)
            }
        }

    /** Always hours, minutes and seconds, for the large clock in the app. */
    val clockText: String
        get() {
            val seconds = elapsedMs / 1000
            return "%02d:%02d:%02d".format(
                java.util.Locale.US, seconds / 3600, seconds / 60 % 60, seconds % 60
            )
        }

    fun moveTo(next: Phase) {
        accumulatedMs = if (next == Phase.STARTING) 0L else elapsedMs
        if (next == Phase.RECORDING) runningSince = SystemClock.elapsedRealtime()
        phase = next
        listeners.toList().forEach { it() }
    }

    fun addListener(listener: () -> Unit) {
        listeners.add(listener)
    }

    fun removeListener(listener: () -> Unit) {
        listeners.remove(listener)
    }
}
