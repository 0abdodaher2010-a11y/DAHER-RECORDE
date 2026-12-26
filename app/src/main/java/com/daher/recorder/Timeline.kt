package com.daher.recorder

/**
 * Converts capture timestamps (microseconds, monotonic clock) to positions in the video,
 * cutting out the time spent paused.
 */
class Timeline(private val startUs: Long) {
    private class Pause(val fromUs: Long, var toUs: Long)

    private val pauses = ArrayList<Pause>()
    private var endUs = Long.MAX_VALUE

    /** Leaves out what is captured while the recorder is still shutting down. */
    @Synchronized
    fun end(nowUs: Long) {
        endUs = nowUs + ONE_FRAME_US
    }

    @Synchronized
    fun pause(nowUs: Long) {
        if (pauses.lastOrNull()?.toUs != Long.MAX_VALUE) pauses.add(Pause(nowUs, Long.MAX_VALUE))
    }

    @Synchronized
    fun resume(nowUs: Long) {
        pauses.lastOrNull()?.let { if (it.toUs == Long.MAX_VALUE) it.toUs = nowUs }
    }

    /** Position in the video at a moment; during a pause, the position where it was paused. */
    @Synchronized
    fun positionAt(timestampUs: Long): Long {
        val pause = pauses.lastOrNull { timestampUs >= it.fromUs && timestampUs < it.toUs }
        if (pause != null) return pause.fromUs - startUs - pauses.takeWhile { it !== pause }.sumOf { it.toUs - it.fromUs }
        return maxOf(0, map(timestampUs))
    }

    /** Position in the video, or -1 if this moment must not be in it. */
    @Synchronized
    fun map(timestampUs: Long): Long {
        if (timestampUs < startUs || timestampUs > endUs) return -1
        var skipped = 0L
        for (pause in pauses) {
            if (timestampUs < pause.fromUs) break
            if (timestampUs < pause.toUs) return -1
            skipped += pause.toUs - pause.fromUs
        }
        return timestampUs - startUs - skipped
    }

    private companion object {
        /** The last frame may have been moved forward to its place on the time grid. */
        const val ONE_FRAME_US = 42_000L
    }
}
