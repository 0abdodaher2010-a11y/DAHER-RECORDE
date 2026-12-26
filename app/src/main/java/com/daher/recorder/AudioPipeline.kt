package com.daher.recorder

import android.annotation.SuppressLint
import android.annotation.TargetApi
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.os.Build
import android.util.Log
import java.nio.ByteOrder

/** Mixes mono microphone samples into interleaved stereo game audio, clipping instead of overflowing. */
fun mixMicInto(stereo: ShortArray, mic: ShortArray, frames: Int) {
    for (i in 0 until frames) {
        for (c in 0..1) {
            val sum = stereo[i * 2 + c] + mic[i]
            stereo[i * 2 + c] = sum.coerceIn(-32768, 32767).toShort()
        }
    }
}

/** Records the microphone and/or audio of other apps, mixes them and encodes AAC on its own thread. */
class AudioPipeline private constructor(
    private val mic: AudioRecord?,
    private val game: AudioRecord?,
    private val codec: MediaCodec
) {
    @Volatile
    private var running = true
    private var thread: Thread? = null
    private val info = MediaCodec.BufferInfo()

    private val mixed = ShortArray(FRAMES * 2)
    private val micChunk = ShortArray(FRAMES)
    private val gameChunk = ShortArray(FRAMES * 2)
    private var gameFilled = 0
    private var framesRead = 0L
    private val timestamp by lazy(LazyThreadSafetyMode.NONE) { AudioTimestamp() }
    private var gameStalled = false

    fun start(sink: MuxerSink, onError: (Exception) -> Unit) {
        thread = Thread({
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)
            try {
                run(sink)
            } catch (e: Exception) {
                onError(e)
            } finally {
                sink.audioEnded()
                release() // Only here, so nothing is closed while this thread uses it.
            }
        }, "audio-encoder").apply { start() }
    }

    private fun run(sink: MuxerSink) {
        val clock = AudioClock(CHUNK_US)
        val silence = ShortArray(FRAMES * 2)
        while (running) {
            if (!readChunk()) {
                Log.w(TAG, "Audio source stopped, continuing without it")
                break
            }
            val correction = clock.correction(captureTimeUs())
            if (correction < 0) continue
            repeat((correction / CHUNK_US).toInt()) {
                encode(silence, clock.timeUs, sink)
                clock.advance()
            }
            encode(mixed, clock.timeUs, sink)
            clock.advance()
        }
        finishEncoding(maxOf(0, clock.timeUs), sink)
    }

    /** When the piece just read was heard. The hardware knows it exactly on Android 7 and newer. */
    private fun captureTimeUs(): Long {
        val nowUs = System.nanoTime() / 1000
        val startFrame = framesRead - FRAMES
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            val source = mic ?: game!!
            val result = source.getTimestamp(timestamp, AudioTimestamp.TIMEBASE_MONOTONIC)
            if (result == AudioRecord.SUCCESS && timestamp.framePosition > 0) {
                val time = timestamp.nanoTime / 1000 +
                    (startFrame - timestamp.framePosition) * 1_000_000L / SAMPLE_RATE
                if (nowUs - time in 0..1_000_000L) return time
            }
        }
        return nowUs - CHUNK_US
    }

    private fun readChunk(): Boolean {
        framesRead += FRAMES
        if (mic == null) return readFully(game!!, mixed)
        if (!readFully(mic, micChunk)) return false
        if (game != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && readGame(game)) {
            gameChunk.copyInto(mixed)
        } else {
            mixed.fill(0)
        }
        mixMicInto(mixed, micChunk, FRAMES)
        return true
    }

    private fun readFully(record: AudioRecord, target: ShortArray): Boolean {
        var filled = 0
        while (filled < target.size) {
            val count = record.read(target, filled, target.size - filled)
            if (count < 0 || (count == 0 && !running)) return false
            if (count == 0) Thread.sleep(5)
            filled += count
        }
        return true
    }

    /** Fills [gameChunk], but never lets a silent or stuck game hold up the microphone. */
    @TargetApi(Build.VERSION_CODES.M)
    private fun readGame(record: AudioRecord): Boolean {
        val deadline = System.nanoTime() + if (gameStalled) 0L else 60_000_000L
        while (true) {
            val count = record.read(
                gameChunk, gameFilled, gameChunk.size - gameFilled, AudioRecord.READ_NON_BLOCKING
            )
            if (count > 0) gameFilled += count
            if (gameFilled == gameChunk.size) {
                gameFilled = 0
                gameStalled = false
                return true
            }
            if (count < 0 || System.nanoTime() >= deadline) {
                gameStalled = true
                return false
            }
            Thread.sleep(2)
        }
    }

    private fun encode(samples: ShortArray, startUs: Long, sink: MuxerSink) {
        var offset = 0
        while (offset < samples.size) {
            val index = codec.dequeueInputBuffer(10_000)
            if (index >= 0) {
                val buffer = codec.getInputBuffer(index)!!
                buffer.clear()
                val shorts = buffer.order(ByteOrder.nativeOrder()).asShortBuffer()
                val count = minOf(shorts.remaining(), samples.size - offset)
                shorts.put(samples, offset, count)
                val ptsUs = startUs + offset / 2 * 1_000_000L / SAMPLE_RATE
                codec.queueInputBuffer(index, 0, count * 2, ptsUs, 0)
                offset += count
            }
            drain(sink, 0)
        }
    }

    private fun finishEncoding(ptsUs: Long, sink: MuxerSink) {
        val deadline = System.nanoTime() + 2_000_000_000L
        var queued = false
        while (System.nanoTime() < deadline) {
            if (!queued) {
                val index = codec.dequeueInputBuffer(10_000)
                if (index >= 0) {
                    codec.queueInputBuffer(index, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    queued = true
                }
            }
            if (drain(sink, 10_000)) return
        }
    }

    /** Returns true at the end of the stream. */
    private fun drain(sink: MuxerSink, timeoutUs: Long): Boolean {
        while (true) {
            val index = codec.dequeueOutputBuffer(info, timeoutUs)
            if (index == MediaCodec.INFO_TRY_AGAIN_LATER) return false
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) sink.setAudioFormat(codec.outputFormat)
            if (index < 0) continue
            val config = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
            if (info.size > 0 && !config) codec.getOutputBuffer(index)?.let { sink.write(false, it, info) }
            val end = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
            codec.releaseOutputBuffer(index, false)
            if (end) return true
        }
    }

    fun stop() {
        running = false
        val worker = thread ?: return release()
        worker.join(10_000)
        if (worker.isAlive) Log.e(TAG, "Audio is stuck and will be closed later")
    }

    private fun release() {
        listOfNotNull(mic, game).forEach(::release)
        try {
            codec.stop()
        } catch (e: IllegalStateException) {
            Log.w(TAG, "Audio encoder stop failed", e)
        }
        codec.release()
    }

    companion object {
        private const val TAG = "AudioPipeline"
        const val BIT_RATE = 160_000
        private const val SAMPLE_RATE = 44_100
        private const val FRAMES = 1024
        private const val CHUNK_US = FRAMES * 1_000_000L / SAMPLE_RATE

        /** Returns null if none of the requested sources can be used. */
        fun open(mode: AudioMode, projection: MediaProjection): AudioPipeline? {
            val mic = if (mode.mic) startOrNull("microphone") { openMic() } else null
            val game = if (mode.game && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startOrNull("game audio") { openGame(projection) }
            } else {
                null
            }
            if (mic == null && game == null) return null
            var codec: MediaCodec? = null
            try {
                val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, SAMPLE_RATE, 2)
                format.setInteger(
                    MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC
                )
                format.setInteger(MediaFormat.KEY_BIT_RATE, BIT_RATE)
                format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, FRAMES * 4)
                codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
                codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                codec.start()
                return AudioPipeline(mic, game, codec)
            } catch (e: Exception) {
                Log.e(TAG, "No AAC encoder", e)
                codec?.release()
                listOfNotNull(mic, game).forEach(::release)
                return null
            }
        }

        private fun startOrNull(name: String, open: () -> AudioRecord): AudioRecord? {
            var record: AudioRecord? = null
            try {
                record = open()
                check(record.state == AudioRecord.STATE_INITIALIZED) { "not initialized" }
                record.startRecording()
                check(record.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "not recording" }
                return record
            } catch (e: Exception) {
                Log.w(TAG, "Cannot record $name", e)
                record?.release()
                return null
            }
        }

        private fun bufferBytes(channelMask: Int, channels: Int) = maxOf(
            AudioRecord.getMinBufferSize(SAMPLE_RATE, channelMask, AudioFormat.ENCODING_PCM_16BIT) * 2,
            SAMPLE_RATE * 2 * channels / 4
        )

        @SuppressLint("MissingPermission") // The service checks RECORD_AUDIO before choosing the mode.
        private fun openMic() = AudioRecord(
            MediaRecorder.AudioSource.MIC,
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            bufferBytes(AudioFormat.CHANNEL_IN_MONO, 1)
        )

        @SuppressLint("MissingPermission")
        @TargetApi(Build.VERSION_CODES.Q)
        private fun openGame(projection: MediaProjection): AudioRecord {
            val capture = AudioPlaybackCaptureConfiguration.Builder(projection)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()
            val format = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .build()
            return AudioRecord.Builder()
                .setAudioFormat(format)
                .setBufferSizeInBytes(bufferBytes(AudioFormat.CHANNEL_IN_STEREO, 2))
                .setAudioPlaybackCaptureConfig(capture)
                .build()
        }

        private fun release(record: AudioRecord) {
            try {
                record.stop()
            } catch (e: IllegalStateException) {
                Log.w(TAG, "AudioRecord stop failed", e)
            }
            record.release()
        }
    }
}
