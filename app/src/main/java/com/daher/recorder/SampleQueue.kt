package com.daher.recorder

import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** One encoded video frame or piece of audio, or an [action] for the writer thread. */
class Sample(
    val video: Boolean,
    val data: ByteBuffer,
    val ptsUs: Long,
    val key: Boolean,
    val action: (() -> Unit)? = null
)

/**
 * Carries samples from the encoder threads to the thread that writes files, through one block of memory
 * that is allocated once. A slow moment of the storage is absorbed here and never reaches the encoder.
 */
class SampleQueue(capacity: Int) {
    private val memory = ByteBuffer.allocateDirect(capacity)
    private val space = RingSpace(capacity.toLong())
    private val items = ArrayDeque<Sample>()
    private val lock = ReentrantLock()
    private val notEmpty = lock.newCondition()
    private val spaceFreed = lock.newCondition()

    /** Copies the remaining bytes of [source]. Returns false if there was no room for [waitMs]. */
    fun put(video: Boolean, source: ByteBuffer, ptsUs: Long, key: Boolean, waitMs: Long): Boolean = lock.withLock {
        val size = source.remaining()
        var offset = space.reserve(size)
        var left = TimeUnit.MILLISECONDS.toNanos(waitMs)
        while (offset < 0) {
            if (left <= 0) return false
            left = spaceFreed.awaitNanos(left)
            offset = space.reserve(size)
        }
        val piece = memory.duplicate()
        piece.limit(offset.toInt() + size)
        piece.position(offset.toInt())
        val data = piece.slice()
        data.put(source)
        data.flip()
        items.addLast(Sample(video, data, ptsUs, key))
        notEmpty.signal()
        true
    }

    fun post(action: () -> Unit) = lock.withLock {
        items.addLast(Sample(false, EMPTY, 0, false, action))
        notEmpty.signal()
    }

    /** Waits for the next item. Call [done] when its data is no longer needed. */
    fun take(): Sample = lock.withLock {
        while (items.isEmpty()) notEmpty.await()
        items.removeFirst()
    }

    fun done(sample: Sample) = lock.withLock {
        if (sample.action == null) {
            space.freeOldest()
            spaceFreed.signalAll()
        }
    }

    private companion object {
        val EMPTY: ByteBuffer = ByteBuffer.allocate(0)
    }
}
