package com.daher.recorder

/**
 * Converts capture timestamps (microseconds, monotonic clock) to positions in the video,
 * cutting out the time spent paused.
 */
class Timeline(private val startUs: Long) {
    private class Pause(val fromUs: Long, var toUs: Long)

    private val pauses = ArrayList<Pause>()

    @Synchronized
    fun pause(nowUs: Long) {
        if (pauses.lastOrNull()?.toUs != Long.MAX_VALUE) pauses.add(Pause(nowUs, Long.MAX_VALUE))
    }

    @Synchronized
    fun resume(nowUs: Long) {
        pauses.lastOrNull()?.let { if (it.toUs == Long.MAX_VALUE) it.toUs = nowUs }
    }

    /** Position in the video, or -1 if this moment must not be in it. */
    @Synchronized
    fun map(timestampUs: Long): Long {
        if (timestampUs < startUs) return -1
        var skipped = 0L
        for (pause in pauses) {
            if (timestampUs < pause.fromUs) break
            if (timestampUs < pause.toUs) return -1
            skipped += pause.toUs - pause.fromUs
        }
        return timestampUs - startUs - skipped
    }
}
