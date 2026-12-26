package com.daher.recorder

import kotlin.math.roundToLong

/**
 * Puts captured frames on an even time grid of [fps] steps.
 *
 * A 90 or 120 Hz screen delivers frames at its own rhythm, and even at 60 Hz their times wobble. Encoded
 * as they come, the video stutters although no frame is missing. Here every frame gets the next free step,
 * and frames that do not fit are skipped evenly.
 */
class FramePacer(fps: Int) {
    var fps = fps
        private set
    private var stepNs = 1e9 / fps
    private var originNs = 0L
    private var lastStep = -1L

    /** Returns the time to give this frame, or -1 to skip it. */
    fun place(timeNs: Long): Long {
        if (lastStep < 0) {
            originNs = timeNs
            lastStep = 0
            return timeNs
        }
        val position = (timeNs - originNs) / stepNs
        // The slack lets the screen and the grid drift apart slowly without skip-and-repeat flicker.
        if (position - lastStep < MIN_ADVANCE) return -1
        lastStep = maxOf(lastStep + 1, position.roundToLong())
        return timeOf(lastStep)
    }

    /** Continues with fewer frames per second from the last placed frame on. */
    fun slowTo(newFps: Int) {
        if (lastStep >= 0) {
            originNs = timeOf(lastStep)
            lastStep = 0
        }
        fps = newFps
        stepNs = 1e9 / newFps
    }

    private fun timeOf(step: Long) = originNs + (step * stepNs).roundToLong()

    private companion object {
        /** Between 1/4 and 1/3, the smallest advances of 120 to 30 and 90 to 30 frames per second. */
        const val MIN_ADVANCE = 0.29
    }
}

/**
 * Notices when the encoder cannot keep up. An even 30 frames per second looks better than an uneven 45,
 * so the recording then continues at the next lower rate.
 */
class LoadMonitor(private val windowNs: Long = 2_000_000_000L) {
    private var windowStartNs = -1L
    private var frames = 0
    private var slow = 0
    private var badWindows = 0

    /** Reports how long one frame took to hand over. Returns true when the rate should be lowered. */
    fun onFrame(nowNs: Long, tookNs: Long, stepNs: Long): Boolean {
        if (windowStartNs < 0) windowStartNs = nowNs
        frames++
        if (tookNs > stepNs) slow++
        if (nowNs - windowStartNs < windowNs) return false
        badWindows = if (slow * 4 > frames) badWindows + 1 else 0
        windowStartNs = nowNs
        frames = 0
        slow = 0
        if (badWindows < 2) return false
        badWindows = 0
        return true
    }
}
