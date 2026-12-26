package com.daher.recorder

import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Build
import android.util.Log
import java.nio.ByteBuffer

/** One MP4 file. Positions are given in recording time; the file itself starts at zero. */
class Mp4File private constructor(
    private val output: VideoOutput,
    private val muxer: MediaMuxer,
    private val videoTrack: Int,
    private val audioTrack: Int,
    private val startUs: Long
) {
    private val info = MediaCodec.BufferInfo()
    private var lastVideoUs = startUs
    var bytes = 0L
        private set

    fun write(video: Boolean, data: ByteBuffer, ptsUs: Long, key: Boolean) {
        val track = if (video) videoTrack else audioTrack
        if (track < 0 || ptsUs < startUs) return
        val flags = if (key) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
        info.set(data.position(), data.remaining(), ptsUs - startUs, flags)
        bytes += info.size
        muxer.writeSampleData(track, data, info)
        if (video) lastVideoUs = ptsUs
    }

    /** Finishes the file and adds it to the library. Returns its key there, or null if it is unusable. */
    fun close(endUs: Long): String? {
        try {
            // An empty last sample gives the final frame its real duration on a still screen.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && bytes > 0 && endUs > lastVideoUs) {
                info.set(0, 0, endUs - startUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                muxer.writeSampleData(videoTrack, ByteBuffer.allocateDirect(0), info)
            }
        } catch (e: RuntimeException) {
            Log.w(TAG, "Could not set the last frame duration", e)
        }
        val complete = try {
            muxer.stop()
            bytes > 0
        } catch (e: RuntimeException) {
            Log.e(TAG, "Muxer could not finish the file", e)
            false
        }
        release(muxer)
        if (complete) return output.commit()
        output.discard()
        return null
    }

    fun discard() {
        release(muxer)
        output.discard()
    }

    companion object {
        private const val TAG = "Mp4File"

        fun open(output: VideoOutput, video: MediaFormat, audio: MediaFormat?, startUs: Long): Mp4File {
            var muxer: MediaMuxer? = null
            try {
                muxer = output.openMuxer()
                val videoTrack = muxer.addTrack(video)
                val audioTrack = if (audio != null) muxer.addTrack(audio) else -1
                muxer.start()
                return Mp4File(output, muxer, videoTrack, audioTrack, startUs)
            } catch (e: Exception) {
                muxer?.let(::release)
                output.discard()
                throw e
            }
        }

        private fun release(muxer: MediaMuxer) {
            try {
                muxer.release()
            } catch (e: RuntimeException) {
                Log.w(TAG, "Muxer release failed", e)
            }
        }
    }
}
