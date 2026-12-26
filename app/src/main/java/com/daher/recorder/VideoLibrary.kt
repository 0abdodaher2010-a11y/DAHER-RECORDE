package com.daher.recorder

import android.Manifest
import android.annotation.TargetApi
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import android.util.Size
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** One saved video. Android 10+ identifies it by [uri], older versions by [file]. */
data class Recording(
    val uri: Uri?,
    val file: File?,
    val fileName: String,
    val dateMs: Long,
    val durationMs: Long
) {
    val title get() = fileName.removeSuffix(VideoNames.EXTENSION)
    val key get() = uri?.toString() ?: file!!.path

    /** Where a player can read the video from. */
    val source: Uri get() = uri ?: Uri.fromFile(file)
}

object VideoNames {
    const val EXTENSION = ".mp4"
    private const val MAX_LENGTH = 80
    private const val FORBIDDEN = "\\/:*?\"<>|"

    /** Turns what the user typed into a safe file name, or returns null if nothing usable is left. */
    fun toFileName(typed: String): String? {
        val clean = typed.filterNot { it in FORBIDDEN || it.isISOControl() }
            .trim().removeSuffix(EXTENSION).trim(' ', '.').take(MAX_LENGTH)
            .trimEnd { it == ' ' || it.isHighSurrogate() }
        return if (clean.isEmpty()) null else clean + EXTENSION
    }
}

/**
 * The videos in Movies/DAHER RECORDER. The folder itself is the list, so nothing is lost when the app
 * closes or is updated. All functions read the disk and must not run on the main thread.
 *
 * Changing a video that another installation of the app recorded throws [SecurityException] on
 * Android 10+; the caller then asks the user for permission and tries again.
 */
class VideoLibrary(private val context: Context) {
    enum class RenameResult { DONE, EXISTS, FAILED }

    private val resolver = context.contentResolver

    fun list(newestFirst: Boolean): List<Recording> {
        val all = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) listFromMediaStore() else listFiles()
        val oldestFirst = all.sortedWith(compareBy({ it.dateMs }, { it.fileName }))
        return if (newestFirst) oldestFirst.reversed() else oldestFirst
    }

    @TargetApi(Build.VERSION_CODES.Q)
    private fun listFromMediaStore(): List<Recording> {
        val columns = arrayOf(
            MediaStore.Video.Media._ID,
            MediaStore.Video.Media.DISPLAY_NAME,
            MediaStore.Video.Media.DATE_MODIFIED,
            MediaStore.Video.Media.DURATION
        )
        val found = ArrayList<Recording>()
        resolver.query(
            COLLECTION, columns,
            "${MediaStore.Video.Media.RELATIVE_PATH} = ? AND ${MediaStore.Video.Media.IS_PENDING} = 0",
            arrayOf("${Environment.DIRECTORY_MOVIES}/${OutputStore.FOLDER}/"), null
        )?.use { cursor ->
            while (cursor.moveToNext()) {
                val uri = uriOf(cursor.getLong(0))
                val name = cursor.getString(1) ?: continue
                val duration = cursor.getLong(3).takeIf { it > 0 }
                    ?: readDuration(uri.toString()) { it.setDataSource(context, uri) }
                found.add(Recording(uri, null, name, cursor.getLong(2) * 1000, duration))
            }
        }
        return found
    }

    private fun listFiles(): List<Recording> = OutputStore.legacyFolders(context)
        .flatMap { it.listFiles()?.toList().orEmpty() }
        .filter { it.isFile && it.name.endsWith(VideoNames.EXTENSION, ignoreCase = true) }
        .map { file ->
            val duration = readDuration("${file.path}|${file.lastModified()}") { it.setDataSource(file.path) }
            Recording(null, file, file.name, file.lastModified(), duration)
        }

    /** Returns 0 for a video that cannot be read. */
    private fun readDuration(key: String, open: (MediaMetadataRetriever) -> Unit): Long =
        synchronized(durations) { durations[key] } ?: run {
            val retriever = MediaMetadataRetriever()
            val value = try {
                open(retriever)
                retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            } catch (e: RuntimeException) {
                Log.w(TAG, "Cannot read $key", e)
                0L
            } finally {
                retriever.release()
            }
            synchronized(durations) { durations[key] = value }
            value
        }

    fun thumbnail(recording: Recording): Bitmap? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                return resolver.loadThumbnail(recording.uri!!, Size(THUMBNAIL_PX, THUMBNAIL_PX), null)
            } catch (e: IOException) {
                Log.w(TAG, "No system thumbnail for ${recording.key}", e)
            }
        }
        return readFrame(recording)
    }

    /**
     * ThumbnailUtils picks the largest key frame, and decoding fails if that one is near the end.
     * So take a frame from the first third, then the first frame, and only then the system's choice.
     */
    private fun readFrame(recording: Recording): Bitmap? {
        val retriever = MediaMetadataRetriever()
        try {
            if (recording.uri != null) {
                retriever.setDataSource(context, recording.uri)
            } else {
                retriever.setDataSource(recording.file!!.path)
            }
            val frame = listOf(recording.durationMs * 1000 / 3, 0L, -1L).firstNotNullOfOrNull {
                retriever.getFrameAtTime(it, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            } ?: return null
            val scale = THUMBNAIL_PX.toFloat() / maxOf(frame.width, frame.height)
            if (scale >= 1) return frame
            return Bitmap.createScaledBitmap(
                frame, maxOf(1, (frame.width * scale).toInt()), maxOf(1, (frame.height * scale).toInt()), true
            )
        } catch (e: RuntimeException) {
            Log.w(TAG, "No frame from ${recording.key}", e)
            return null
        } finally {
            retriever.release()
        }
    }

    /** Renames the file itself. The video data is never copied, and an existing video is never replaced. */
    fun rename(recording: Recording, newName: String): RenameResult {
        if (newName == recording.fileName) return RenameResult.DONE
        val taken = list(newestFirst = true).any {
            it.key != recording.key && it.fileName.equals(newName, ignoreCase = true)
        }
        if (taken) return RenameResult.EXISTS
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            renameInMediaStore(recording, newName)
        } else {
            renameFile(recording.file!!, newName)
        }
    }

    private fun renameInMediaStore(recording: Recording, newName: String): RenameResult = try {
        val values = ContentValues().apply { put(MediaStore.Video.Media.DISPLAY_NAME, newName) }
        val changed = resolver.update(recording.uri!!, values, null, null)
        if (changed > 0) RenameResult.DONE else RenameResult.FAILED
    } catch (e: IllegalStateException) {
        // The name belongs to a file that this installation cannot see.
        Log.w(TAG, "Name is in use", e)
        RenameResult.EXISTS
    } catch (e: IllegalArgumentException) {
        Log.w(TAG, "Name was refused", e)
        RenameResult.FAILED
    }

    private fun renameFile(file: File, newName: String): RenameResult {
        val target = File(file.parentFile, newName)
        // renameTo would silently replace an existing file.
        if (target.exists() && !newName.equals(file.name, ignoreCase = true)) return RenameResult.EXISTS
        if (!file.renameTo(target)) return RenameResult.FAILED
        removeFromMediaStore(file)
        scan(target)
        return RenameResult.DONE
    }

    fun find(keys: Set<String>): List<Recording> = list(newestFirst = true).filter { it.key in keys }

    fun delete(recording: Recording): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return resolver.delete(recording.uri!!, null, null) > 0
        }
        val deleted = recording.file!!.delete()
        if (deleted) removeFromMediaStore(recording.file)
        return deleted
    }

    @Suppress("DEPRECATION")
    private fun removeFromMediaStore(file: File) {
        try {
            resolver.delete(COLLECTION, "${MediaStore.Video.Media.DATA} = ?", arrayOf(file.path))
        } catch (e: SecurityException) {
            Log.w(TAG, "Gallery entry could not be removed", e) // Only the gallery is out of date.
        }
    }

    /** A URI that other apps can open, or null if the system does not provide one. */
    fun shareableUri(recording: Recording): Uri? = recording.uri ?: scan(recording.file!!)

    private fun scan(file: File): Uri? {
        var result: Uri? = null
        val done = CountDownLatch(1)
        MediaScannerConnection.scanFile(context, arrayOf(file.path), arrayOf(OutputStore.MIME)) { _, uri ->
            result = uri
            done.countDown()
        }
        done.await(5, TimeUnit.SECONDS)
        return result
    }

    /** Without this permission only videos recorded since the app was last installed are visible. */
    val permission: String
        get() = when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> Manifest.permission.READ_MEDIA_VIDEO
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q -> Manifest.permission.READ_EXTERNAL_STORAGE
            else -> Manifest.permission.WRITE_EXTERNAL_STORAGE
        }

    fun seesAllVideos() = Build.VERSION.SDK_INT < Build.VERSION_CODES.M ||
        context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    companion object {
        fun uriOf(id: Long): Uri = ContentUris.withAppendedId(COLLECTION, id)

        private const val TAG = "VideoLibrary"
        private const val THUMBNAIL_PX = 384
        private val COLLECTION: Uri = MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        private val durations = HashMap<String, Long>()
    }
}
