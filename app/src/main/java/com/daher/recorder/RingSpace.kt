package com.daher.recorder

/**
 * Hands out pieces of a fixed space in a circle. Pieces are freed in the order in which they were
 * handed out, so nothing has to be moved or allocated while recording.
 */
class RingSpace(val capacity: Long) {
    private val offsets = ArrayDeque<Long>()
    private var end = 0L

    /** Returns the offset of a free piece of [size] bytes, or -1 if older pieces must be freed first. */
    fun reserve(size: Int): Long {
        require(size > 0)
        val first = offsets.firstOrNull()
        val offset = when {
            size > capacity -> -1L
            first == null -> 0L
            end > first -> if (capacity - end >= size) end else if (first >= size) 0L else -1L
            else -> if (first - end >= size) end else -1L // Also covers a completely full space.
        }
        if (offset >= 0) {
            offsets.addLast(offset)
            end = offset + size
        }
        return offset
    }

    fun freeOldest() {
        offsets.removeFirst()
    }
}
