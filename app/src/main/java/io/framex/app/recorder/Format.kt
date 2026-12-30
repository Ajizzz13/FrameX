package io.framex.app.recorder

import java.text.SimpleDateFormat
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Date
import java.util.Locale
import java.util.TimeZone

private val CLOCK_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss")

fun formatDuration(ms: Long): String {
    val totalSeconds = ms.coerceAtLeast(0L) / 1000L
    val hours = totalSeconds / 3600L
    val minutes = (totalSeconds % 3600L) / 60L
    val seconds = totalSeconds % 60L
    return if (hours > 0L) {
        String.format(Locale.US, "%02d:%02d:%02d", hours, minutes, seconds)
    } else {
        String.format(Locale.US, "%02d:%02d", minutes, seconds)
    }
}

fun formatBitrate(kbps: Int): String {
    val safe = kbps.coerceAtLeast(0)
    return if (safe >= 1000) {
        String.format(Locale.getDefault(), "%.1f Mbps", safe / 1000.0)
    } else {
        String.format(Locale.getDefault(), "%d kbps", safe)
    }
}

fun formatBuffer(usedKb: Long, capacityKb: Long): String {
    fun part(kb: Long): String {
        val safe = kb.coerceAtLeast(0L)
        return if (safe >= 10_240L) {
            String.format(Locale.getDefault(), "%.1f MB", safe / 1024.0)
        } else {
            String.format(Locale.getDefault(), "%d KB", safe)
        }
    }
    return "${part(usedKb)} / ${part(capacityKb)}"
}

fun formatFps(value: Float): String = String.format(Locale.getDefault(), "%.1f", value.coerceAtLeast(0f))

fun formatClock(timestampMs: Long): String =
    CLOCK_FORMATTER.format(Instant.ofEpochMilli(timestampMs).atZone(ZoneId.systemDefault()))

fun formatFileTimestamp(epochMs: Long, timeZone: TimeZone = TimeZone.getDefault()): String {
    val formatter = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
    formatter.timeZone = timeZone
    return formatter.format(Date(epochMs))
}

fun recordingFileName(
    epochMs: Long,
    timeZone: TimeZone = TimeZone.getDefault(),
    partIndex: Int = 1,
): String {
    val stamp = formatFileTimestamp(epochMs, timeZone)
    return if (partIndex <= 1) "rec_${stamp}.mp4" else "rec_${stamp}_p${partIndex}.mp4"
}

fun replayFileName(epochMs: Long, timeZone: TimeZone = TimeZone.getDefault()): String =
    "replay_${formatFileTimestamp(epochMs, timeZone)}.mp4"

fun fileNameOf(path: String): String = path.substringAfterLast('/').ifEmpty { path }

const val PUBLIC_MOVIES_FOLDER = "Movies/FrameX"
const val PUBLIC_DOWNLOADS_FOLDER = "Download/FrameX"

fun publicMediaPath(folder: String, displayName: String): String =
    "${folder.trim('/')}/${displayName.trimStart('/')}"

fun formatFileSize(bytes: Long): String {
    val safe = bytes.coerceAtLeast(0L)
    return when {
        safe >= 1024L * 1024L * 1024L ->
            String.format(Locale.getDefault(), "%.2f GB", safe / (1024.0 * 1024.0 * 1024.0))
        safe >= 1024L * 1024L ->
            String.format(Locale.getDefault(), "%.1f MB", safe / (1024.0 * 1024.0))
        safe >= 1024L ->
            String.format(Locale.getDefault(), "%d KB", safe / 1024L)
        else ->
            String.format(Locale.getDefault(), "%d B", safe)
    }
}
