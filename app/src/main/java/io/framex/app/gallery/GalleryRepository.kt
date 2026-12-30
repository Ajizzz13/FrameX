package io.framex.app.gallery

import android.app.RecoverableSecurityException
import android.content.ContentUris
import android.content.Context
import android.content.IntentSender
import android.database.Cursor
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.Size
import io.framex.app.recorder.PUBLIC_DOWNLOADS_FOLDER
import io.framex.app.recorder.PUBLIC_MOVIES_FOLDER
import io.framex.app.recorder.publicMediaPath

enum class GalleryFilter {
    ALL,
    RECORDINGS,
    REPLAYS,
}

data class GalleryVideo(
    val id: Long,
    val uri: Uri,
    val displayName: String,
    val relativePath: String,
    val sizeBytes: Long,
    val durationMs: Long,
    val dateAddedMs: Long,
    val isReplay: Boolean,
) {
    val publicPath: String
        get() = publicMediaPath(relativePath, displayName)
}

sealed interface DeleteOutcome {
    data object Deleted : DeleteOutcome
    data class NeedsPermission(val intentSender: IntentSender) : DeleteOutcome
    data object Failed : DeleteOutcome
}

object GalleryRepository {
    private const val MIME_VIDEO_MP4 = "video/mp4"

    private data class Source(
        val collection: Uri,
        val folderPrefix: String,
        val filterMp4Mime: Boolean,
    )

    fun filterVideos(videos: List<GalleryVideo>, filter: GalleryFilter): List<GalleryVideo> =
        when (filter) {
            GalleryFilter.ALL -> videos
            GalleryFilter.RECORDINGS -> videos.filter { !it.isReplay }
            GalleryFilter.REPLAYS -> videos.filter { it.isReplay }
        }

    fun loadVideos(context: Context): List<GalleryVideo> {
        val resolver = context.contentResolver
        val sources = listOf(
            Source(
                collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                folderPrefix = PUBLIC_MOVIES_FOLDER,
                filterMp4Mime = false,
            ),
            Source(
                collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                folderPrefix = PUBLIC_DOWNLOADS_FOLDER,
                filterMp4Mime = true,
            ),
        )
        val projection = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.RELATIVE_PATH,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DURATION,
            MediaStore.MediaColumns.DATE_ADDED,
            MediaStore.MediaColumns.MIME_TYPE,
        )
        val seenUris = HashSet<String>()
        val results = mutableListOf<GalleryVideo>()

        var succeeded = 0
        var lastError: Throwable? = null

        for (source in sources) {
            val selection = buildString {
                append("${MediaStore.MediaColumns.IS_PENDING} = 0")
                append(" AND ${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?")
                if (source.filterMp4Mime) {
                    append(" AND ${MediaStore.MediaColumns.MIME_TYPE} = ?")
                }
            }
            val args = if (source.filterMp4Mime) {
                arrayOf("${source.folderPrefix}%", MIME_VIDEO_MP4)
            } else {
                arrayOf("${source.folderPrefix}%")
            }
            val sortOrder = "${MediaStore.MediaColumns.DATE_ADDED} DESC"
            try {
                resolver.query(source.collection, projection, selection, args, sortOrder)?.use { cursor ->
                    succeeded += 1
                    while (cursor.moveToNext()) {
                        val id = cursor.columnLong(MediaStore.MediaColumns._ID) ?: continue
                        val uri = ContentUris.withAppendedId(source.collection, id)
                        if (!seenUris.add(uri.toString())) continue
                        val name = cursor.columnText(MediaStore.MediaColumns.DISPLAY_NAME) ?: continue
                        if (!name.endsWith(".mp4", ignoreCase = true)) continue
                        val folder = cursor.columnText(MediaStore.MediaColumns.RELATIVE_PATH)
                            ?.trim('/')
                            .orEmpty()
                            .ifEmpty { source.folderPrefix }
                        val size = (cursor.columnLong(MediaStore.MediaColumns.SIZE) ?: 0L).coerceAtLeast(0L)
                        val duration = (cursor.columnLong(MediaStore.MediaColumns.DURATION) ?: 0L).coerceAtLeast(0L)
                        val dateAddedSec = (cursor.columnLong(MediaStore.MediaColumns.DATE_ADDED) ?: 0L).coerceAtLeast(0L)
                        results += GalleryVideo(
                            id = id,
                            uri = uri,
                            displayName = name,
                            relativePath = folder,
                            sizeBytes = size,
                            durationMs = duration,
                            dateAddedMs = dateAddedSec * 1_000L,
                            isReplay = name.startsWith("replay_", ignoreCase = true),
                        )
                    }
                }
            } catch (t: Throwable) {
                lastError = t
            }
        }
        if (succeeded == 0 && lastError != null) {
            throw lastError
        }
        return results.sortedByDescending { it.dateAddedMs }
    }

    fun loadThumbnail(context: Context, uri: Uri, width: Int = 320, height: Int = 180): Bitmap? =
        runCatching {
            context.contentResolver.loadThumbnail(uri, Size(width, height), null)
        }.getOrNull()

    fun deleteVideo(context: Context, video: GalleryVideo): DeleteOutcome {
        val resolver = context.contentResolver
        return try {
            val removed = resolver.delete(video.uri, null, null)
            if (removed > 0) DeleteOutcome.Deleted else DeleteOutcome.Failed
        } catch (security: SecurityException) {
            when {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.R -> {
                    val sender = runCatching {
                        MediaStore.createDeleteRequest(resolver, listOf(video.uri)).intentSender
                    }.getOrNull()
                    if (sender != null) DeleteOutcome.NeedsPermission(sender) else DeleteOutcome.Failed
                }
                security is RecoverableSecurityException -> {
                    DeleteOutcome.NeedsPermission(security.userAction.actionIntent.intentSender)
                }
                else -> DeleteOutcome.Failed
            }
        } catch (_: Throwable) {
            DeleteOutcome.Failed
        }
    }

    private fun Cursor.columnText(column: String): String? {
        val index = getColumnIndex(column)
        if (index < 0 || isNull(index)) return null
        return getString(index)?.takeIf { it.isNotBlank() }
    }

    private fun Cursor.columnLong(column: String): Long? {
        val index = getColumnIndex(column)
        if (index < 0 || isNull(index)) return null
        return getLong(index)
    }
}
