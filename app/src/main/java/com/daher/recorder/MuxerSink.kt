package com.daher.recorder

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Process
import android.util.Log
import java.nio.ByteBuffer

/**
 * Receives encoded samples from the video and audio threads. Its own thread writes them to MP4 and to the
 * [replay] buffer, so the encoders never wait for the storage or for each other.
 * A new file is started before the 4 GB limit of the platform muxer is reached.
 */
class MuxerSink(
    private val store: OutputStore,
    private val timeline: Timeline,
    private var expectAudio: Boolean,
    private val replay: ReplayBuffer?,
    queueBytes: Int,
    private val onError: (Exception) -> Unit,
    private val maxFileBytes: Long = MAX_FILE_BYTES
) {
    // Used by the encoder threads, under the lock of this object.
    private var needKeyFrame = true
    private var lastVideoUs = -1L
    private var lastAudioUs = -1L
    private var closed = false
    private var droppedSamples = 0

    // Used only by the writer thread.
    private val pending = ArrayList<Sample>()
    private var file: Mp4File? = null
    private var failed = false
    private var finished = false
    private var audioRunning = true

    @Volatile
    var videoFormat: MediaFormat? = null
        private set

    @Volatile
    var audioFormat: MediaFormat? = null
        private set

    /** Library keys of the finished files. Read it after [finish]. */
    val savedFiles = ArrayList<String>()

    private val queue = SampleQueue(queueBytes)
    private val writer = Thread(::writeAll, "file-writer").apply { start() }

    fun setVideoFormat(format: MediaFormat) = queue.post {
        videoFormat = format
        startIfReady()
    }

    fun setAudioFormat(format: MediaFormat) = queue.post {
        if (file == null && expectAudio) audioFormat = format
        startIfReady()
    }

    /** Audio stopped working. If the file has no audio track yet, continue with video only. */
    fun audioEnded() = queue.post {
        audioRunning = false
        if (audioFormat == null) expectAudio = false
        startIfReady()
    }

    /** Called by the encoder threads. Returns false if a key frame is needed to continue the video. */
    fun write(video: Boolean, buffer: ByteBuffer, source: MediaCodec.BufferInfo): Boolean = synchronized(this) {
        if (closed) return true
        val isKey = source.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
        var ptsUs = timeline.map(source.presentationTimeUs)
        if (video) {
            // After a dropped frame the following ones cannot be decoded until the next key frame.
            if (ptsUs < 0) needKeyFrame = true
            if (ptsUs < 0 || (needKeyFrame && !isKey)) return ptsUs < 0
            ptsUs = maxOf(ptsUs, lastVideoUs + 1)
        } else {
            if (ptsUs < 0) return true
            ptsUs = maxOf(ptsUs, lastAudioUs + 1)
        }
        buffer.position(source.offset)
        buffer.limit(source.offset + source.size)
        if (!queue.put(video, buffer, ptsUs, isKey, MAX_WAIT_MS)) {
            if (droppedSamples++ == 0) Log.w(TAG, "The storage is too slow, dropping samples")
            if (video) needKeyFrame = true
            return !video
        }
        if (video) {
            needKeyFrame = false
            lastVideoUs = ptsUs
        } else {
            lastAudioUs = ptsUs
        }
        true
    }

    private fun writeAll() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY)
        while (!finished) {
            val sample = queue.take()
            try {
                if (sample.action != null) sample.action.invoke() else if (!failed) accept(sample)
            } catch (e: Exception) {
                failed = true // Keep emptying the queue so that nobody waits for it.
                onError(e)
            } finally {
                queue.done(sample)
            }
        }
    }

    private fun accept(sample: Sample) {
        if (file == null) {
            val copy = ByteBuffer.allocateDirect(sample.data.remaining())
            copy.put(sample.data)
            copy.flip()
            pending.add(Sample(sample.video, copy, sample.ptsUs, sample.key))
            if (expectAudio && audioFormat == null && sample.ptsUs - pending.first().ptsUs > AUDIO_WAIT_US) {
                Log.w(TAG, "No audio format yet, continuing with video only")
                expectAudio = false
            }
            startIfReady()
            return
        }
        if (sample.video && sample.key && file!!.bytes > maxFileBytes) {
            closeFile(sample.ptsUs)
            openFile(sample.ptsUs)
        }
        writeSample(sample)
    }

    private fun startIfReady() {
        if (file != null || failed || videoFormat == null || (expectAudio && audioFormat == null)) return
        val first = pending.firstOrNull { it.video } ?: return
        openFile(first.ptsUs)
        pending.forEach(::writeSample)
        pending.clear()
    }

    private fun openFile(startUs: Long) {
        // A track without any samples makes the whole file unusable.
        val audio = audioFormat?.takeIf { audioRunning || pending.any { sample -> !sample.video } }
        file = Mp4File.open(store.create(OutputStore.FULL), videoFormat!!, audio, startUs)
    }

    private fun writeSample(sample: Sample) {
        // Each reader moves the position of its own view of the data.
        file!!.write(sample.video, sample.data.duplicate(), sample.ptsUs, sample.key)
        replay?.add(sample.video, sample.data.duplicate(), sample.ptsUs, sample.key)
    }

    private fun closeFile(endUs: Long) {
        file?.close(endUs)?.let(savedFiles::add)
        file = null
    }

    /** Writes everything that is still waiting and closes the file. [endUs] is the time of stopping. */
    fun finish(endUs: Long) {
        synchronized(this) {
            if (closed) return
            closed = true
        }
        queue.post {
            // Audio never produced a format: still save the video that was captured.
            if (audioFormat == null) expectAudio = false
            startIfReady()
            closeFile(timeline.positionAt(endUs))
        }
        queue.post { finished = true }
        writer.join(60_000)
        if (droppedSamples > 0) Log.w(TAG, "$droppedSamples samples were dropped")
    }

    private companion object {
        const val TAG = "MuxerSink"
        const val MAX_FILE_BYTES = 3_500_000_000L
        const val AUDIO_WAIT_US = 5_000_000L
        const val MAX_WAIT_MS = 1_000L
    }
}
