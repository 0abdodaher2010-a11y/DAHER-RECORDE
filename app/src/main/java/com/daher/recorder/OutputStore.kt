package com.daher.recorder

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaMuxer
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.StatFs
import android.provider.MediaStore
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** A video file being written. Call exactly one of [commit] or [discard] when the muxer is done. */
interface VideoOutput {
    fun openMuxer(): MediaMuxer

    /** Makes the video visible in the library and in the phone's gallery. */
    fun commit()
    fun discard()
}

/** Creates files in Movies/DAHER RECORDER with the method each Android version allows. */
class OutputStore(private val context: Context) {

    /** True if a video could not go to the public Movies folder. */
    var usedAppFolder = false
        private set

    fun create(): VideoOutput {
        val name = "DAHER_" + SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date()) + ".mp4"
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStoreOutput(context, name)
        } else {
            FileOutput(context, File(legacyFolder(), name))
        }
    }

    private fun legacyFolder(): File {
        val (public, private) = legacyFolders(context)
        val granted = context.checkPermission(
            Manifest.permission.WRITE_EXTERNAL_STORAGE,
            android.os.Process.myPid(),
            android.os.Process.myUid()
        ) == PackageManager.PERMISSION_GRANTED
        if (granted && (public.isDirectory || public.mkdirs())) return public
        usedAppFolder = true
        private.mkdirs()
        return private
    }

    private class FileOutput(private val context: Context, private val file: File) : VideoOutput {
        /** Keeps the unfinished video out of the library until it can be played. */
        private val unfinished = File(file.path + ".part")

        init {
            // Left over if the phone switched off while recording. They have no index, so nothing can play them.
            file.parentFile?.listFiles()?.filter { it.name.endsWith(".mp4.part") }?.forEach { it.delete() }
        }

        override fun openMuxer() = MediaMuxer(unfinished.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

        override fun commit() {
            if (!unfinished.renameTo(file)) throw IOException("Cannot finish $file")
            MediaScannerConnection.scanFile(context, arrayOf(file.path), arrayOf(MIME), null)
        }

        override fun discard() {
            unfinished.delete()
        }
    }

    @android.annotation.TargetApi(Build.VERSION_CODES.Q)
    private class MediaStoreOutput(context: Context, name: String) : VideoOutput {
        private val resolver = context.contentResolver
        private val uri: Uri
        private val descriptor: ParcelFileDescriptor

        init {
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, name)
                put(MediaStore.Video.Media.MIME_TYPE, MIME)
                put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/$FOLDER")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                ?: throw IOException("MediaStore rejected the new video")
            descriptor = resolver.openFileDescriptor(uri, "rw") ?: throw IOException("Cannot open $uri")
        }

        override fun openMuxer() =
            MediaMuxer(descriptor.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

        override fun commit() {
            descriptor.close()
            val values = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
            resolver.update(uri, values, null, null)
        }

        override fun discard() {
            descriptor.close()
            resolver.delete(uri, null, null)
        }
    }

    companion object {
        const val FOLDER = "DAHER RECORDER"
        const val MIME = "video/mp4"

        /** Before Android 10: the public folder, and the app folder used without storage permission. */
        @Suppress("DEPRECATION")
        fun legacyFolders(context: Context): List<File> = listOf(
            File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), FOLDER),
            context.getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: context.filesDir
        )

        fun freeBytes(): Long = try {
            @Suppress("DEPRECATION")
            StatFs(Environment.getExternalStorageDirectory().path).availableBytes
        } catch (e: IllegalArgumentException) {
            Long.MAX_VALUE // Unknown; let the write itself fail if the disk is full.
        }
    }
}
