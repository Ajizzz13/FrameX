package io.framex.app.recorder

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.provider.MediaStore
import java.io.File
import java.io.FileInputStream
import java.io.IOException

/**
 * Copies a finished MP4 from app private storage into a public MediaStore
 * collection. `Movies/FrameX` is preferred and `Download/FrameX` is used when
 * the video collection rejects the insert or copy.
 */
object MediaStorePublisher {
    private const val MIME_TYPE = "video/mp4"
    private const val COPY_BUFFER_BYTES = 256 * 1024

    private data class Destination(val collection: Uri, val folder: String)

    fun publishVideo(context: Context, source: File, displayName: String): String {
        if (!source.isFile || source.length() <= 0L) {
            throw IOException("the rendered video file is missing or empty")
        }
        val resolver = context.contentResolver
        val destinations = listOf(
            Destination(
                MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                PUBLIC_MOVIES_FOLDER,
            ),
            Destination(
                MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                PUBLIC_DOWNLOADS_FOLDER,
            ),
        )
        var lastFailure: Throwable? = null
        for (destination in destinations) {
            var uri: Uri? = null
            try {
                val pending = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
                    put(MediaStore.MediaColumns.MIME_TYPE, MIME_TYPE)
                    put(MediaStore.MediaColumns.RELATIVE_PATH, destination.folder)
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                uri = resolver.insert(destination.collection, pending)
                    ?: throw IOException("MediaStore rejected ${destination.folder}")
                resolver.openOutputStream(uri, "w")?.use { output ->
                    FileInputStream(source).use { input ->
                        input.copyTo(output, COPY_BUFFER_BYTES)
                    }
                    output.flush()
                } ?: throw IOException("MediaStore did not open an output stream for ${destination.folder}")
                val complete = ContentValues().apply {
                    put(MediaStore.MediaColumns.IS_PENDING, 0)
                }
                if (resolver.update(uri, complete, null, null) <= 0) {
                    throw IOException("MediaStore did not finalize the entry in ${destination.folder}")
                }
                return savedPublicPath(resolver, uri, destination.folder, displayName)
            } catch (t: Throwable) {
                lastFailure = t
                if (uri != null) {
                    runCatching { resolver.delete(uri, null, null) }
                }
            }
        }
        throw IOException(
            lastFailure?.message ?: "no public media collection is available",
            lastFailure,
        )
    }

    private fun savedPublicPath(
        resolver: ContentResolver,
        uri: Uri,
        fallbackFolder: String,
        fallbackName: String,
    ): String {
        val projection = arrayOf(
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.RELATIVE_PATH,
        )
        return try {
            resolver.query(uri, projection, null, null, null)?.use { cursor ->
                if (!cursor.moveToFirst()) {
                    return@use publicMediaPath(fallbackFolder, fallbackName)
                }
                val name = cursor.columnText(MediaStore.MediaColumns.DISPLAY_NAME) ?: fallbackName
                val folder = cursor.columnText(MediaStore.MediaColumns.RELATIVE_PATH) ?: fallbackFolder
                publicMediaPath(folder, name)
            } ?: publicMediaPath(fallbackFolder, fallbackName)
        } catch (_: Throwable) {
            publicMediaPath(fallbackFolder, fallbackName)
        }
    }

    private fun Cursor.columnText(column: String): String? {
        val index = getColumnIndex(column)
        if (index < 0 || isNull(index)) return null
        return getString(index)?.takeIf { it.isNotBlank() }
    }
}
