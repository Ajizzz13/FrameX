package io.framex.app.recorder

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import java.util.Locale
import java.util.TimeZone

class FormatTest {
    private lateinit var previousLocale: Locale

    @Before
    fun setUp() {
        previousLocale = Locale.getDefault()
        Locale.setDefault(Locale.US)
    }

    @After
    fun tearDown() {
        Locale.setDefault(previousLocale)
    }

    @Test
    fun durationSwitchesToHoursOnlyWhenNeeded() {
        assertEquals("00:00", formatDuration(0L))
        assertEquals("00:59", formatDuration(59_999L))
        assertEquals("01:00", formatDuration(60_000L))
        assertEquals("59:59", formatDuration(3_599_000L))
        assertEquals("01:01:01", formatDuration(3_661_000L))
        assertEquals("00:00", formatDuration(-5_000L))
    }

    @Test
    fun bitrateUsesMbpsFromOneThousandKbps() {
        assertEquals("0 kbps", formatBitrate(0))
        assertEquals("999 kbps", formatBitrate(999))
        assertEquals("1.0 Mbps", formatBitrate(1000))
        assertEquals("8.0 Mbps", formatBitrate(8000))
        assertEquals("4.5 Mbps", formatBitrate(4500))
    }

    @Test
    fun bufferUsesMegabytesFromTenMebibytes() {
        assertEquals("0 KB / 512 KB", formatBuffer(0L, 512L))
        assertEquals("1023 KB / 2048 KB", formatBuffer(1023L, 2048L))
        assertEquals("10.0 MB / 12.0 MB", formatBuffer(10_240L, 12_288L))
    }

    @Test
    fun fpsKeepsOneDecimal() {
        assertEquals("59.9", formatFps(59.94f))
        assertEquals("0.0", formatFps(-1f))
    }

    @Test
    fun fileNamesUseStablePattern() {
        val stamp = 1_700_000_000_000L
        val zone = TimeZone.getTimeZone("UTC")
        assertEquals("rec_20231114_221320.mp4", recordingFileName(stamp, zone))
        assertEquals("rec_20231114_221320_p2.mp4", recordingFileName(stamp, zone, partIndex = 2))
        assertEquals("replay_20231114_221320.mp4", replayFileName(stamp, zone))
        assertEquals("rec_20231114_221320.mp4", fileNameOf("/storage/emulated/0/rec_20231114_221320.mp4"))
        assertEquals("fallback", fileNameOf("fallback"))
    }

    @Test
    fun publicMediaPathsUseDedicatedFolders() {
        assertEquals(
            "Movies/FrameX/rec_20231114_221320.mp4",
            publicMediaPath(PUBLIC_MOVIES_FOLDER, "rec_20231114_221320.mp4"),
        )
        assertEquals(
            "Download/FrameX/replay_20231114_221320.mp4",
            publicMediaPath("/$PUBLIC_DOWNLOADS_FOLDER/", "/replay_20231114_221320.mp4"),
        )
    }

    @Test
    fun fileSizeUsesReadableUnits() {
        assertEquals("0 B", formatFileSize(-10L))
        assertEquals("512 B", formatFileSize(512L))
        assertEquals("4 KB", formatFileSize(4L * 1024L))
        assertEquals("2.5 MB", formatFileSize((2.5 * 1024 * 1024).toLong()))
        assertEquals("1.50 GB", formatFileSize((1.5 * 1024 * 1024 * 1024).toLong()))
    }
}
