@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package io.framex.app.ui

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
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchColors
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.framex.app.R
import io.framex.app.recorder.RecorderRepository

val PillShape = RoundedCornerShape(percent = 50)
val ControlShape = RoundedCornerShape(Radius.sm)

enum class RecorderTab {
    RECORD,
    GALLERY,
    SETTINGS,
}

@Composable
fun HeaderTile(themeMode: ThemeMode, onCycleTheme: () -> Unit) {
    val colors = LocalFrameXColors.current
    val metrics = LocalFrameXMetrics.current
    val topInsets = WindowInsets.statusBars
        .union(WindowInsets.displayCutout)
        .only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.canvas)
            .windowInsetsPadding(topInsets)
            .padding(
                start = metrics.screenPaddingH,
                end = metrics.screenPaddingH,
                top = if (metrics.isCompact) Space.sm else Space.md,
                bottom = if (metrics.isCompact) Space.sm else Space.md,
            ),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            FrameXIcon(
                icon = FrameXIcon.VIEWFINDER,
                contentDescription = null,
                modifier = Modifier.size(if (metrics.isCompact) 24.dp else 28.dp),
                tint = colors.ink,
            )
            Spacer(Modifier.width(Space.sm))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.app_name),
                    style = metrics.headerTitleStyle,
                    color = colors.ink,
                    maxLines = 1,
                    modifier = Modifier.semantics { heading() },
                )
                Text(
                    text = stringResource(R.string.header_subtitle),
                    style = if (metrics.isCompact) FrameXType.finePrint else FrameXType.caption,
                    color = colors.inkMuted,
                    maxLines = 1,
                )
            }
            Spacer(Modifier.width(Space.sm))
            ThemePill(themeMode = themeMode, onCycleTheme = onCycleTheme)
        }
    }
}

@Composable
fun ThemePill(themeMode: ThemeMode, onCycleTheme: () -> Unit) {
    val colors = LocalFrameXColors.current
    val metrics = LocalFrameXMetrics.current
    val source = remember { MutableInteractionSource() }
    val focused by source.collectIsFocusedAsState()
    val modeLabel = when (themeMode) {
        ThemeMode.SYSTEM -> stringResource(R.string.theme_system)
        ThemeMode.LIGHT -> stringResource(R.string.theme_light)
        ThemeMode.DARK -> stringResource(R.string.theme_dark)
    }
    val icon = when (themeMode) {
        ThemeMode.SYSTEM -> FrameXIcon.SYSTEM
        ThemeMode.LIGHT -> FrameXIcon.SUN
        ThemeMode.DARK -> FrameXIcon.MOON
    }
    val description = stringResource(R.string.theme_label, modeLabel)
    val changeLabel = stringResource(R.string.theme_change)
    val shape = PillShape
    Row(
        modifier = Modifier
            .heightIn(min = 48.dp)
            .clip(shape)
            .background(colors.chipSurface)
            .then(
                if (focused) {
                    Modifier.border(2.dp, colors.focusRing, shape)
                } else {
                    Modifier.border(1.dp, colors.controlBorder, shape)
                },
            )
            .clickable(
                interactionSource = source,
                indication = LocalIndication.current,
                onClickLabel = changeLabel,
                role = Role.Button,
                onClick = onCycleTheme,
            )
            .semantics { contentDescription = description }
            .padding(
                horizontal = if (metrics.isCompact) 10.dp else 14.dp,
                vertical = if (metrics.isCompact) 8.dp else 10.dp,
            ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        FrameXIcon(
            icon = icon,
            contentDescription = null,
            modifier = Modifier.size(if (metrics.isCompact) 16.dp else 18.dp),
            tint = colors.ink,
        )
        Spacer(Modifier.width(if (metrics.isCompact) 4.dp else 6.dp))
        Text(
            text = modeLabel,
            style = if (metrics.isCompact) metrics.chipTextStrongStyle else FrameXType.captionStrong,
            color = colors.ink,
            maxLines = 1,
            softWrap = false,
            modifier = Modifier.clearAndSetSemantics {},
        )
    }
}

@Composable
fun FrameXBottomBar(
    selectedTab: RecorderTab,
    onSelectTab: (RecorderTab) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalFrameXColors.current
    val bottomInsets = WindowInsets.navigationBars
        .union(WindowInsets.displayCutout)
        .only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal)
    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(colors.card)
            .windowInsetsPadding(bottomInsets),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(1.dp)
                .background(colors.hairline),
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .selectableGroup()
                .padding(horizontal = Space.xs, vertical = Space.xs),
            horizontalArrangement = Arrangement.spacedBy(Space.xxs),
        ) {
            BottomNavItem(
                label = stringResource(R.string.nav_record),
                icon = FrameXIcon.RECORD,
                selected = selectedTab == RecorderTab.RECORD,
                onClick = { onSelectTab(RecorderTab.RECORD) },
                modifier = Modifier.weight(1f),
            )
            BottomNavItem(
                label = stringResource(R.string.nav_gallery),
                icon = FrameXIcon.GALLERY,
                selected = selectedTab == RecorderTab.GALLERY,
                onClick = { onSelectTab(RecorderTab.GALLERY) },
                modifier = Modifier.weight(1f),
            )
            BottomNavItem(
                label = stringResource(R.string.nav_settings),
                icon = FrameXIcon.SETTINGS,
                selected = selectedTab == RecorderTab.SETTINGS,
                onClick = { onSelectTab(RecorderTab.SETTINGS) },
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun BottomNavItem(
    label: String,
    icon: FrameXIcon,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalFrameXColors.current
    val source = remember { MutableInteractionSource() }
    val focused by source.collectIsFocusedAsState()
    val tint = if (selected) colors.primary else colors.inkMuted
    val shape = RoundedCornerShape(Radius.md)
    Column(
        modifier = modifier
            .heightIn(min = 56.dp)
            .clip(shape)
            .background(if (selected) colors.canvas else Color.Transparent)
            .then(
                if (focused) {
                    Modifier.border(2.dp, colors.focusRing, shape)
                } else {
                    Modifier
                },
            )
            .selectable(
                selected = selected,
                interactionSource = source,
                indication = LocalIndication.current,
                role = Role.Tab,
                onClick = onClick,
            )
            .padding(horizontal = Space.xs, vertical = Space.xs),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        FrameXIcon(
            icon = icon,
            contentDescription = null,
            modifier = Modifier.size(22.dp),
            tint = tint,
        )
        Spacer(Modifier.height(4.dp))
        Text(
            text = label,
            style = if (selected) FrameXType.captionStrong else FrameXType.caption,
            color = tint,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
fun PillButton(
    text: String,
    onClick: () -> Unit,
    enabled: Boolean,
    containerColor: Color,
    contentColor: Color,
    focusColor: Color,
    modifier: Modifier = Modifier,
    borderColor: Color? = null,
    icon: FrameXIcon? = null,
) {
    val source = remember { MutableInteractionSource() }
    val focused by source.collectIsFocusedAsState()
    val shape = PillShape
    Row(
        modifier = modifier
            .heightIn(min = 52.dp)
            .clip(shape)
            .background(containerColor)
            .then(
                when {
                    focused -> Modifier.border(2.dp, focusColor, shape)
                    borderColor != null -> Modifier.border(1.dp, borderColor, shape)
                    else -> Modifier
                },
            )
            .clickable(
                interactionSource = source,
                indication = LocalIndication.current,
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
            )
            .padding(horizontal = Space.lg, vertical = 13.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) {
            FrameXIcon(
                icon = icon,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
                tint = contentColor,
            )
            Spacer(Modifier.width(Space.xs))
        }
        Text(
            text = text,
            style = FrameXType.body,
            color = contentColor,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
fun ErrorCard(
    message: String,
    modifier: Modifier = Modifier,
    onDismiss: () -> Unit = { RecorderRepository.dismissError() },
) {
    val colors = LocalFrameXColors.current
    val shape = RoundedCornerShape(Radius.lg)
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .background(colors.card)
            .border(1.dp, colors.controlBorder, shape)
            .padding(Space.lg)
            .semantics { liveRegion = LiveRegionMode.Assertive },
        verticalArrangement = Arrangement.spacedBy(Space.sm),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            FrameXIcon(
                icon = FrameXIcon.WARNING,
                contentDescription = null,
                modifier = Modifier.size(20.dp),
                tint = colors.ink,
            )
            Spacer(Modifier.width(Space.xs))
            Text(
                text = stringResource(R.string.error_title),
                style = FrameXType.bodyStrong,
                color = colors.ink,
            )
        }
        Text(text = message, style = FrameXType.body, color = colors.ink)
        PillButton(
            text = stringResource(R.string.error_dismiss),
            onClick = onDismiss,
            enabled = true,
            containerColor = Color.Transparent,
            contentColor = colors.primary,
            borderColor = colors.primary,
            focusColor = colors.focusRing,
        )
    }
}

@Composable
fun <T> OptionChips(
    label: String,
    options: List<T>,
    selected: T,
    enabled: Boolean,
    optionText: @Composable (T) -> String,
    onSelect: (T) -> Unit,
    optionEnabled: (T) -> Boolean = { true },
) {
    val colors = LocalFrameXColors.current
    val metrics = LocalFrameXMetrics.current
    val tight = metrics.isCompact && options.size >= 5
    val chipGap = if (tight) (metrics.chipGap - 2.dp).coerceAtLeast(3.dp) else metrics.chipGap
    Column(verticalArrangement = Arrangement.spacedBy(if (metrics.isCompact) 2.dp else 4.dp)) {
        Text(text = label, style = FrameXType.captionStrong, color = colors.inkMuted)
        FlowRow(
            modifier = Modifier
                .fillMaxWidth()
                .selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(chipGap),
            verticalArrangement = Arrangement.spacedBy(0.dp),
        ) {
            options.forEach { option ->
                FrameXChip(
                    label = optionText(option),
                    selected = option == selected,
                    enabled = enabled && optionEnabled(option),
                    tight = tight,
                    onClick = { onSelect(option) },
                )
            }
        }
    }
}

@Composable
fun FrameXChip(
    label: String,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    tight: Boolean = false,
) {
    val colors = LocalFrameXColors.current
    val metrics = LocalFrameXMetrics.current
    val source = remember { MutableInteractionSource() }
    val focused by source.collectIsFocusedAsState()
    val shape = PillShape
    val borderColor = when {
        focused -> colors.focusRing
        selected -> colors.primary
        !enabled -> colors.hairline
        else -> colors.controlBorder
    }
    val borderWidth = if (focused || selected) 2.dp else 1.dp
    val padH = if (tight) (metrics.chipPaddingH - 3.dp).coerceAtLeast(6.dp) else metrics.chipPaddingH
    val iconSize = if (tight) (metrics.chipIconSize - 1.dp).coerceAtLeast(11.dp) else metrics.chipIconSize
    val iconGap = if (tight) (metrics.chipIconGap - 1.dp).coerceAtLeast(2.dp) else metrics.chipIconGap
    val touchPadV = ((48.dp - metrics.chipVisualHeight).coerceAtLeast(0.dp)) / 2
    Box(
        modifier = Modifier
            .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
            .clip(shape)
            .selectable(
                selected = selected,
                interactionSource = source,
                indication = LocalIndication.current,
                enabled = enabled,
                role = Role.RadioButton,
                onClick = onClick,
            )
            .padding(vertical = touchPadV),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            modifier = Modifier
                .heightIn(min = metrics.chipVisualHeight)
                .clip(shape)
                .background(colors.chipSurface)
                .border(borderWidth, borderColor, shape)
                .padding(horizontal = padH, vertical = metrics.chipPaddingV),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (selected) {
                FrameXIcon(
                    icon = FrameXIcon.CHECK,
                    contentDescription = null,
                    modifier = Modifier.size(iconSize),
                    tint = colors.primary,
                )
                Spacer(Modifier.width(iconGap))
            }
            Text(
                text = label,
                style = if (selected) metrics.chipTextStrongStyle else metrics.chipTextStyle,
                color = if (enabled) colors.ink else colors.inkMuted,
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}

@Composable
fun ToggleRow(
    title: String,
    description: String,
    checked: Boolean,
    enabled: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    val colors = LocalFrameXColors.current
    val source = remember { MutableInteractionSource() }
    val focused by source.collectIsFocusedAsState()
    val shape = ControlShape
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clip(shape)
            .then(if (focused) Modifier.border(2.dp, colors.focusRing, shape) else Modifier)
            .toggleable(
                value = checked,
                interactionSource = source,
                indication = LocalIndication.current,
                enabled = enabled,
                role = Role.Switch,
                onValueChange = onCheckedChange,
            )
            .padding(vertical = Space.xs, horizontal = Space.xxs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = FrameXType.bodyStrong,
                color = if (enabled) colors.ink else colors.inkMuted,
            )
            Spacer(Modifier.height(2.dp))
            Text(text = description, style = FrameXType.caption, color = colors.inkMuted)
        }
        Spacer(Modifier.width(Space.sm))
        Switch(
            checked = checked,
            onCheckedChange = null,
            enabled = enabled,
            colors = frameXSwitchColors(colors),
        )
    }
}

@Composable
fun frameXSwitchColors(colors: FrameXColors): SwitchColors = SwitchDefaults.colors(
    checkedThumbColor = colors.switchThumbOn,
    checkedTrackColor = colors.primary,
    checkedBorderColor = colors.primary,
    uncheckedThumbColor = Color.White,
    uncheckedTrackColor = colors.switchOffTrack,
    uncheckedBorderColor = colors.switchOffTrack,
    disabledCheckedThumbColor = colors.onPrimary,
    disabledCheckedTrackColor = colors.primary,
    disabledCheckedBorderColor = colors.primary,
    disabledUncheckedThumbColor = colors.disabledContent,
    disabledUncheckedTrackColor = colors.disabledContainer,
    disabledUncheckedBorderColor = colors.disabledOutline,
)
