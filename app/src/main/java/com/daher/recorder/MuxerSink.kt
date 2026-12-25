package com.daher.recorder

import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Build
import android.util.Log
import java.nio.ByteBuffer

/**
 * Receives encoded samples from the video and audio threads and writes them to MP4.
 * A new file is started before the 4 GB limit of the platform muxer is reached.
 */
class MuxerSink(
    private val store: OutputStore,
    private val timeline: Timeline,
    private var expectAudio: Boolean,
    private val maxFileBytes: Long = MAX_FILE_BYTES
) {
    private class Sample(val video: Boolean, val data: ByteBuffer, val ptsUs: Long, val flags: Int)

    private var videoFormat: MediaFormat? = null
    private var audioFormat: MediaFormat? = null
    private val pending = ArrayList<Sample>()

    private var output: VideoOutput? = null
    private var muxer: MediaMuxer? = null
    private var videoTrack = -1
    private var audioTrack = -1
    private var fileStartUs = 0L
    private var fileBytes = 0L

    private var needKeyFrame = true
    private var lastVideoUs = -1L
    private var lastAudioUs = -1L
    private var finished = false
    private val info = MediaCodec.BufferInfo()

    var savedFiles = 0
        private set

    @Synchronized
    fun setVideoFormat(format: MediaFormat) {
        videoFormat = format
        startIfReady()
    }

    @Synchronized
    fun setAudioFormat(format: MediaFormat) {
        if (muxer == null) audioFormat = format
        startIfReady()
    }

    /** Audio stopped working. If the file has no audio track yet, continue with video only. */
    @Synchronized
    fun audioEnded() {
        if (audioFormat == null) expectAudio = false
        startIfReady()
    }

    @Synchronized
    fun write(video: Boolean, buffer: ByteBuffer, source: MediaCodec.BufferInfo) {
        if (finished) return
        val isKey = source.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
        var ptsUs = timeline.map(source.presentationTimeUs)
        if (video) {
            // After a dropped frame the following ones cannot be decoded until the next key frame.
            if (ptsUs < 0) needKeyFrame = true
            if (ptsUs < 0 || (needKeyFrame && !isKey)) return
            needKeyFrame = false
            ptsUs = maxOf(ptsUs, lastVideoUs + 1)
            lastVideoUs = ptsUs
        } else {
            if (ptsUs < 0) return
            ptsUs = maxOf(ptsUs, lastAudioUs + 1)
            lastAudioUs = ptsUs
        }
        buffer.position(source.offset)
        buffer.limit(source.offset + source.size)

        if (muxer == null) {
            val copy = ByteBuffer.allocateDirect(source.size)
            copy.put(buffer)
            copy.flip()
            pending.add(Sample(video, copy, ptsUs, source.flags))
            if (expectAudio && audioFormat == null && lastVideoUs - pending.first().ptsUs > AUDIO_WAIT_US) {
                Log.w(TAG, "No audio format yet, continuing with video only")
                expectAudio = false
            }
            startIfReady()
            return
        }
        if (video && isKey && fileBytes > maxFileBytes) {
            closeFile(ptsUs)
            openFile(ptsUs)
        }
        writeSample(video, buffer, ptsUs, source.flags)
    }

    private fun startIfReady() {
        if (muxer != null || finished || videoFormat == null || (expectAudio && audioFormat == null)) return
        val first = pending.firstOrNull { it.video } ?: return
        openFile(first.ptsUs)
        pending.forEach { writeSample(it.video, it.data, it.ptsUs, it.flags) }
        pending.clear()
    }

    private fun openFile(startUs: Long) {
        val newOutput = store.create()
        output = newOutput
        val newMuxer = newOutput.openMuxer()
        muxer = newMuxer
        videoTrack = newMuxer.addTrack(videoFormat!!)
        audioTrack = audioFormat?.takeIf { expectAudio }?.let { newMuxer.addTrack(it) } ?: -1
        newMuxer.start()
        fileStartUs = startUs
        fileBytes = 0
    }

    private fun writeSample(video: Boolean, data: ByteBuffer, ptsUs: Long, flags: Int) {
        val track = if (video) videoTrack else audioTrack
        val position = ptsUs - fileStartUs
        if (track < 0 || position < 0) return
        info.set(data.position(), data.remaining(), position, flags and MediaCodec.BUFFER_FLAG_KEY_FRAME)
        fileBytes += info.size
        muxer!!.writeSampleData(track, data, info)
    }

    private fun closeFile(endUs: Long) {
        val oldMuxer = muxer
        val oldOutput = output ?: return
        muxer = null
        output = null
        var complete = false
        if (oldMuxer != null) {
            try {
                // An empty last sample gives the final frame its real duration on a still screen.
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && fileBytes > 0 && endUs > lastVideoUs) {
                    info.set(0, 0, endUs - fileStartUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    oldMuxer.writeSampleData(videoTrack, ByteBuffer.allocateDirect(0), info)
                }
            } catch (e: RuntimeException) {
                Log.w(TAG, "Could not set the last frame duration", e)
            }
            try {
                oldMuxer.stop()
                complete = fileBytes > 0
            } catch (e: RuntimeException) {
                Log.e(TAG, "Muxer could not finish the file", e)
            }
            try {
                oldMuxer.release()
            } catch (e: RuntimeException) {
                Log.w(TAG, "Muxer release failed", e)
            }
        }
        if (complete) {
            oldOutput.commit()
            savedFiles++
        } else {
            oldOutput.discard()
        }
    }

    /** Closes the current file. [endUs] is the capture time at which recording stopped. */
    @Synchronized
    fun finish(endUs: Long) {
        if (finished) return
        // Audio never produced a format: still save the video that was captured.
        if (muxer == null && audioFormat == null) expectAudio = false
        startIfReady()
        finished = true
        closeFile(timeline.map(endUs))
        pending.clear()
    }

    private companion object {
        const val TAG = "MuxerSink"
        const val MAX_FILE_BYTES = 3_500_000_000L
        const val AUDIO_WAIT_US = 5_000_000L
    }
}
