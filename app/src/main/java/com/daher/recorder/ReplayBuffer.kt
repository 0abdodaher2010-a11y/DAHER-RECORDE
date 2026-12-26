package com.daher.recorder

import android.util.Log
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer

/**
 * Always holds the newest part of the recording, already encoded, so that a moment can be saved after it
 * happened. The data is in a circular file and only a small index is in memory: 90 seconds of 1080p
 * would otherwise take about 200 MB of RAM away from the game.
 *
 * One thread adds samples. Another one may read at the same time without ever making it wait.
 */
class ReplayBuffer(folder: File, capacity: Long, private val windowUs: Long) : Closeable {
    class Entry(
        val number: Long, val video: Boolean, val offset: Long, val size: Int, val ptsUs: Long, val key: Boolean
    )

    /** What will be saved. [complete] is false if the recording was shorter than the wanted time. */
    class Clip(val entries: List<Entry>, val startUs: Long, val endUs: Long, val complete: Boolean)

    private val file: RandomAccessFile
    private val space = RingSpace(capacity)
    private val entries = ArrayDeque<Entry>()
    private var nextNumber = 0L
    private var newestVideoUs = -1L
    private var newestAudioUs = -1L
    private var failed = false

    init {
        val path = File.createTempFile("replay", ".ring", folder)
        file = RandomAccessFile(path, "rw")
        // The open file keeps working without a name, and the system frees it even if the app is killed.
        path.delete()
    }

    fun add(video: Boolean, data: ByteBuffer, ptsUs: Long, key: Boolean) {
        val size = data.remaining()
        val offset = synchronized(this) {
            if (failed || size == 0) return
            // Old samples stay while there is room, which gives a clip that is being saved more time.
            // Only a still, silent screen would collect too many of them.
            while (entries.isNotEmpty() && entries.first().ptsUs < ptsUs - windowUs - MAX_EXTRA_US) removeOldest()
            var free = space.reserve(size)
            while (free < 0 && entries.isNotEmpty()) {
                removeOldest()
                free = space.reserve(size)
            }
            if (free < 0) return
            free
        }
        try {
            var position = offset
            while (data.hasRemaining()) position += file.channel.write(data, position)
        } catch (e: IOException) {
            // The recording itself is more important and goes on.
            Log.e("ReplayBuffer", "Cannot keep the last seconds", e)
            synchronized(this) { failed = true }
            return
        }
        synchronized(this) {
            entries.addLast(Entry(nextNumber++, video, offset, size, ptsUs, key))
            if (video) newestVideoUs = ptsUs else newestAudioUs = ptsUs
        }
    }

    private fun removeOldest() {
        entries.removeFirst()
        space.freeOldest()
    }

    /** True when everything up to [timeUs] has come out of the encoders. */
    @Synchronized
    fun hasReached(timeUs: Long): Boolean =
        newestVideoUs >= timeUs && (newestAudioUs < 0 || newestAudioUs >= timeUs)

    /** Picks the samples of the time before [endUs], starting at a key frame not before [notBeforeUs]. */
    @Synchronized
    fun select(endUs: Long, notBeforeUs: Long = 0): Clip? {
        if (failed) return null
        val keys = entries.filter { it.key && it.video && it.ptsUs in notBeforeUs..endUs }
        val wantedUs = endUs - windowUs
        val start = keys.lastOrNull { it.ptsUs <= wantedUs } ?: keys.firstOrNull() ?: return null
        val chosen = entries.filter {
            it.ptsUs in start.ptsUs..endUs && (!it.video || it.number >= start.number)
        }
        return Clip(chosen, start.ptsUs, endUs, start.ptsUs <= wantedUs + 1_000_000)
    }

    /** Copies one sample. Returns false if it was overwritten by newer ones in the meantime. */
    fun read(entry: Entry, target: ByteBuffer): Boolean {
        target.clear()
        target.limit(entry.size)
        var position = entry.offset
        while (target.hasRemaining()) {
            val count = file.channel.read(target, position)
            if (count < 0) return false
            position += count
        }
        target.flip()
        return synchronized(this) { entries.isNotEmpty() && entries.first().number <= entry.number }
    }

    override fun close() = file.close()

    companion object {
        /** Room for the distance to the previous key frame and for samples still in the encoders. */
        const val MARGIN_US = 4_000_000L
        private const val MAX_EXTRA_US = 45_000_000L

        /** A quarter more than the average rate needs, because busy scenes take more. */
        fun capacityFor(bitsPerSecond: Long, windowUs: Long): Long =
            maxOf(4_000_000L, bitsPerSecond / 8 * ((windowUs + MARGIN_US) / 1_000_000) * 5 / 4)
    }
}
