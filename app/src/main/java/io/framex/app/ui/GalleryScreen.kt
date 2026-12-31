@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package io.framex.app.ui

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.framex.app.R
import io.framex.app.gallery.DeleteOutcome
import io.framex.app.gallery.GalleryFilter
import io.framex.app.gallery.GalleryRepository
import io.framex.app.gallery.GalleryVideo
import io.framex.app.recorder.formatDuration
import io.framex.app.recorder.formatFileSize
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private const val DATE_PATTERN = "dd MMM yyyy, HH:mm"

@Composable
fun GalleryScreen(
    refreshSignal: String?,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val colors = LocalFrameXColors.current
    val scope = rememberCoroutineScope()

    var videos by remember { mutableStateOf<List<GalleryVideo>>(emptyList()) }
    var filter by remember { mutableStateOf(GalleryFilter.ALL) }
    var loading by remember { mutableStateOf(true) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var reloadNonce by remember { mutableIntStateOf(0) }
    var pendingDelete by remember { mutableStateOf<GalleryVideo?>(null) }

    val deletePermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult(),
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            reloadNonce += 1
        } else {
            errorMessage = context.getString(R.string.gallery_error_delete)
        }
    }

    LaunchedEffect(reloadNonce, refreshSignal) {
        loading = true
        val loaded = runCatching {
            withContext(Dispatchers.IO) {
                GalleryRepository.loadVideos(context)
            }
        }
        loaded.onSuccess { items ->
            videos = items
            errorMessage = null
        }.onFailure {
            errorMessage = context.getString(R.string.gallery_error_load)
        }
        loading = false
    }

    val visibleVideos = remember(videos, filter) {
        GalleryRepository.filterVideos(videos, filter)
    }

    val onPlay: (GalleryVideo) -> Unit = { video ->
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(video.uri, "video/mp4")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching { context.startActivity(intent) }
            .onFailure { errorMessage = context.getString(R.string.gallery_error_open) }
    }

    val onShare: (GalleryVideo) -> Unit = { video ->
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = "video/mp4"
            putExtra(Intent.EXTRA_STREAM, video.uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching {
            context.startActivity(Intent.createChooser(shareIntent, video.displayName))
        }.onFailure {
            errorMessage = context.getString(R.string.gallery_error_share)
        }
    }

    val onConfirmDelete: (GalleryVideo) -> Unit = { video ->
        pendingDelete = null
        scope.launch {
            val outcome = withContext(Dispatchers.IO) {
                GalleryRepository.deleteVideo(context, video)
            }
            when (outcome) {
                DeleteOutcome.Deleted -> {
                    videos = videos.filterNot { it.uri == video.uri }
                    errorMessage = null
                }
                is DeleteOutcome.NeedsPermission -> {
                    runCatching {
                        deletePermissionLauncher.launch(
                            IntentSenderRequest.Builder(outcome.intentSender).build(),
                        )
                    }.onFailure {
                        errorMessage = context.getString(R.string.gallery_error_delete)
                    }
                }
                DeleteOutcome.Failed -> {
                    errorMessage = context.getString(R.string.gallery_error_delete)
                }
            }
        }
    }

    val metrics = LocalFrameXMetrics.current
    Column(
        modifier = modifier
            .fillMaxSize()
            .background(colors.canvas)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = metrics.screenPaddingH, vertical = metrics.screenPaddingV),
        verticalArrangement = Arrangement.spacedBy(metrics.sectionGap),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(Space.xs)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.gallery_title),
                    style = metrics.screenTitleStyle,
                    color = colors.ink,
                    modifier = Modifier
                        .weight(1f)
                        .semantics { heading() },
                )
                Spacer(Modifier.width(Space.sm))
                PillButton(
                    text = stringResource(R.string.gallery_refresh),
                    onClick = { reloadNonce += 1 },
                    enabled = !loading,
                    containerColor = Color.Transparent,
                    contentColor = if (!loading) colors.primary else colors.inkMuted,
                    borderColor = if (!loading) colors.primary else colors.controlBorder,
                    focusColor = colors.focusRing,
                    icon = FrameXIcon.REFRESH,
                )
            }
            val subtitle = when (videos.size) {
                1 -> stringResource(R.string.gallery_subtitle_one)
                else -> stringResource(R.string.gallery_subtitle, videos.size)
            }
            Text(
                text = subtitle,
                style = FrameXType.body,
                color = colors.inkMuted,
            )
        }

        FlowRow(
            modifier = Modifier
                .fillMaxWidth()
                .selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(metrics.chipGap),
            verticalArrangement = Arrangement.spacedBy(0.dp),
        ) {
            GalleryFilter.entries.forEach { option ->
                val label = when (option) {
                    GalleryFilter.ALL -> stringResource(R.string.gallery_filter_all)
                    GalleryFilter.RECORDINGS -> stringResource(R.string.gallery_filter_recordings)
                    GalleryFilter.REPLAYS -> stringResource(R.string.gallery_filter_replays)
                }
                FrameXChip(
                    label = label,
                    selected = option == filter,
                    enabled = true,
                    onClick = { filter = option },
                )
            }
        }

        errorMessage?.let { message ->
            ErrorCard(
                message = message,
                onDismiss = { errorMessage = null },
            )
        }

        when {
            loading -> {
                Text(
                    text = stringResource(R.string.gallery_loading),
                    style = FrameXType.body,
                    color = colors.inkMuted,
                )
            }
            videos.isEmpty() -> {
                GalleryEmptyCard(
                    title = stringResource(R.string.gallery_empty_title),
                    description = stringResource(R.string.gallery_empty_desc),
                )
            }
            visibleVideos.isEmpty() -> {
                GalleryEmptyCard(
                    title = stringResource(R.string.gallery_empty_title),
                    description = stringResource(R.string.gallery_empty_filtered),
                )
            }
            else -> {
                Column(verticalArrangement = Arrangement.spacedBy(Space.md)) {
                    visibleVideos.forEach { video ->
                        GalleryVideoCard(
                            video = video,
                            onPlay = { onPlay(video) },
                            onShare = { onShare(video) },
                            onDelete = { pendingDelete = video },
                        )
                    }
                }
            }
        }
    }

    pendingDelete?.let { video ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            containerColor = colors.card,
            titleContentColor = colors.ink,
            textContentColor = colors.inkMuted,
            title = {
                Text(
                    text = stringResource(R.string.gallery_delete_title),
                    style = FrameXType.tagline,
                )
            },
            text = {
                Text(
                    text = stringResource(R.string.gallery_delete_message, video.displayName),
                    style = FrameXType.body,
                )
            },
            confirmButton = {
                TextButton(onClick = { onConfirmDelete(video) }) {
                    Text(
                        text = stringResource(R.string.gallery_delete_confirm),
                        style = FrameXType.captionStrong,
                        color = colors.primary,
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDelete = null }) {
                    Text(
                        text = stringResource(R.string.gallery_delete_cancel),
                        style = FrameXType.caption,
                        color = colors.inkMuted,
                    )
                }
            },
        )
    }
}

@Composable
private fun GalleryEmptyCard(title: String, description: String) {
    val colors = LocalFrameXColors.current
    val shape = RoundedCornerShape(Radius.lg)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(colors.card)
            .border(1.dp, colors.hairline, shape)
            .padding(Space.xl),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(Space.sm),
    ) {
        FrameXIcon(
            icon = FrameXIcon.GALLERY,
            contentDescription = null,
            modifier = Modifier.size(36.dp),
            tint = colors.inkMuted,
        )
        Text(
            text = title,
            style = FrameXType.tagline,
            color = colors.ink,
        )
        Text(
            text = description,
            style = FrameXType.body,
            color = colors.inkMuted,
        )
    }
}

@Composable
private fun GalleryVideoCard(
    video: GalleryVideo,
    onPlay: () -> Unit,
    onShare: () -> Unit,
    onDelete: () -> Unit,
) {
    val context = LocalContext.current
    val colors = LocalFrameXColors.current
    val cardShape = RoundedCornerShape(Radius.lg)
    val thumbShape = RoundedCornerShape(Radius.md)
    var thumbnail by remember(video.uri) { mutableStateOf<Bitmap?>(null) }

    LaunchedEffect(video.uri) {
        thumbnail = withContext(Dispatchers.IO) {
            GalleryRepository.loadThumbnail(context, video.uri)
        }
    }

    val typeLabel = if (video.isReplay) {
        stringResource(R.string.gallery_type_replay)
    } else {
        stringResource(R.string.gallery_type_recording)
    }
    val locale = Locale.getDefault()
    val dateLabel = remember(video.dateAddedMs, locale) {
        if (video.dateAddedMs > 0L) {
            DateTimeFormatter.ofPattern(DATE_PATTERN, locale).format(
                Instant.ofEpochMilli(video.dateAddedMs).atZone(ZoneId.systemDefault()),
            )
        } else {
            ""
        }
    }

    val cardSource = remember { MutableInteractionSource() }
    val cardFocused by cardSource.collectIsFocusedAsState()

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(cardShape)
            .background(colors.card)
            .border(
                width = if (cardFocused) 2.dp else 1.dp,
                color = if (cardFocused) colors.focusRing else colors.hairline,
                shape = cardShape,
            )
            .clickable(
                interactionSource = cardSource,
                indication = LocalIndication.current,
                role = Role.Button,
                onClick = onPlay,
            )
            .padding(Space.md),
        verticalArrangement = Arrangement.spacedBy(Space.sm),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(172.dp)
                .clip(thumbShape)
                .background(colors.hero),
            contentAlignment = Alignment.Center,
        ) {
            val bitmap = thumbnail
            if (bitmap != null) {
                Image(
                    bitmap = bitmap.asImageBitmap(),
                    contentDescription = video.displayName,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                FrameXIcon(
                    icon = FrameXIcon.VIEWFINDER,
                    contentDescription = null,
                    modifier = Modifier.size(36.dp),
                    tint = colors.onDarkMuted,
                )
            }
            Box(
                modifier = Modifier
                    .size(52.dp)
                    .clip(PillShape)
                    .background(colors.hero)
                    .border(1.dp, colors.onDark, PillShape),
                contentAlignment = Alignment.Center,
            ) {
                FrameXIcon(
                    icon = FrameXIcon.PLAY,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp),
                    tint = colors.onDark,
                )
            }
            if (video.durationMs > 0L) {
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(Space.xs)
                        .clip(RoundedCornerShape(Radius.sm))
                        .background(colors.event)
                        .padding(horizontal = Space.xs, vertical = Space.xxs),
                ) {
                    Text(
                        text = formatDuration(video.durationMs),
                        style = FrameXType.captionStrong.copy(fontFeatureSettings = "tnum"),
                        color = colors.onDark,
                    )
                }
            }
        }

        Column(verticalArrangement = Arrangement.spacedBy(Space.xxs)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Space.xs),
            ) {
                Text(
                    text = typeLabel,
                    style = FrameXType.captionStrong,
                    color = colors.primary,
                )
                if (dateLabel.isNotEmpty()) {
                    Text(
                        text = dateLabel,
                        style = FrameXType.caption,
                        color = colors.inkMuted,
                    )
                }
            }
            Text(
                text = video.displayName,
                style = FrameXType.bodyStrong,
                color = colors.ink,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = "${formatFileSize(video.sizeBytes)} · ${video.relativePath}",
                style = FrameXType.caption,
                color = colors.inkMuted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(Space.xs),
        ) {
            GalleryActionButton(
                label = stringResource(R.string.gallery_action_play),
                icon = FrameXIcon.PLAY,
                accent = true,
                onClick = onPlay,
                modifier = Modifier.weight(1f),
            )
            GalleryActionButton(
                label = stringResource(R.string.gallery_action_share),
                icon = FrameXIcon.SHARE,
                accent = false,
                onClick = onShare,
                modifier = Modifier.weight(1f),
            )
            GalleryActionButton(
                label = stringResource(R.string.gallery_action_delete),
                icon = FrameXIcon.TRASH,
                accent = false,
                onClick = onDelete,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun GalleryActionButton(
    label: String,
    icon: FrameXIcon,
    accent: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalFrameXColors.current
    val source = remember { MutableInteractionSource() }
    val focused by source.collectIsFocusedAsState()
    val container = if (accent) colors.primary else Color.Transparent
    val content = if (accent) colors.onPrimary else colors.ink
    val borderColor = when {
        focused && accent -> colors.ink
        focused -> colors.focusRing
        accent -> colors.primary
        else -> colors.controlBorder
    }
    Row(
        modifier = modifier
            .heightIn(min = 48.dp)
            .clip(PillShape)
            .background(container)
            .border(if (focused) 2.dp else 1.dp, borderColor, PillShape)
            .clickable(
                interactionSource = source,
                indication = LocalIndication.current,
                role = Role.Button,
                onClick = onClick,
            )
            .padding(horizontal = Space.sm, vertical = Space.xs),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        FrameXIcon(
            icon = icon,
            contentDescription = null,
            modifier = Modifier.size(16.dp),
            tint = content,
        )
        Spacer(Modifier.width(6.dp))
        Text(
            text = label,
            style = FrameXType.captionStrong,
            color = content,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
