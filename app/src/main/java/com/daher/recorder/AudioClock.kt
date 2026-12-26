package com.daher.recorder

/**
 * Keeps sound and picture together. Sound is counted in samples, which is smooth but drifts and loses its
 * place when a busy phone drops samples. This compares the count with the real capture time and says how
 * much silence to insert or whether to leave out a piece. It jumps over long gaps.
 */
class AudioClock(private val chunkUs: Long) {
    private val errors = LongArray(WINDOW)
    private var count = 0
    private var nextUs = -1L

    /** Time of the next piece in the recording. */
    val timeUs get() = nextUs

    /**
     * [measuredUs] is when the piece was captured. Returns the silence to insert before it in
     * microseconds, 0 for none, or -1 to leave this piece out.
     */
    fun correction(measuredUs: Long): Long {
        if (nextUs < 0) nextUs = measuredUs
        errors[count % WINDOW] = measuredUs - nextUs
        count++
        if (count < WINDOW) return 0
        // One late reading means nothing. Only an error that all recent pieces share is real.
        val least = errors.min()
        val most = errors.max()
        if (least <= TOLERANCE_US && most >= -TOLERANCE_US) return 0
        count = 0
        if (least < 0) return -1
        if (least <= MAX_SILENCE_US) return least
        // Encoding much silence would set a slow phone back even more. Players handle a long gap well.
        nextUs += least
        return 0
    }

    fun advance() {
        nextUs += chunkUs
    }

    private companion object {
        const val WINDOW = 16
        const val TOLERANCE_US = 40_000L
        const val MAX_SILENCE_US = 200_000L
    }
}
