package io.framex.app.ui

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.framex.app.R

/** Spacing tokens from the design system. */
object Space {
    val xxs = 4.dp
    val xs = 8.dp
    val sm = 12.dp
    val md = 17.dp
    val lg = 24.dp
    val xl = 32.dp
    val xxl = 48.dp
}

/** Radius tokens. Tiles stay square; interactive elements are pills. */
object Radius {
    val sm = 8.dp
    val md = 11.dp
    val lg = 18.dp
}

val InterFamily = FontFamily(
    Font(R.font.inter_variable, FontWeight.Light),
    Font(R.font.inter_variable, FontWeight.Normal),
    Font(R.font.inter_variable, FontWeight.SemiBold),
    Font(R.font.inter_variable, FontWeight.Bold),
)

object FrameXType {
    val heroDisplay = TextStyle(
        fontFamily = InterFamily,
        fontWeight = FontWeight.SemiBold,
        fontSize = 56.sp,
        lineHeight = 60.sp,
        letterSpacing = (-0.28).sp,
    )
    val displayLg = TextStyle(
        fontFamily = InterFamily,
        fontWeight = FontWeight.SemiBold,
        fontSize = 40.sp,
        lineHeight = 44.sp,
        letterSpacing = 0.sp,
    )
    val displayMd = TextStyle(
        fontFamily = InterFamily,
        fontWeight = FontWeight.SemiBold,
        fontSize = 34.sp,
        lineHeight = 50.sp,
        letterSpacing = (-0.374).sp,
    )
    val lead = TextStyle(
        fontFamily = InterFamily,
        fontWeight = FontWeight.Normal,
        fontSize = 28.sp,
        lineHeight = 32.sp,
        letterSpacing = 0.196.sp,
    )
    val leadAiry = TextStyle(
        fontFamily = InterFamily,
        fontWeight = FontWeight.Light,
        fontSize = 24.sp,
        lineHeight = 36.sp,
        letterSpacing = 0.sp,
    )
    val tagline = TextStyle(
        fontFamily = InterFamily,
        fontWeight = FontWeight.SemiBold,
        fontSize = 21.sp,
        lineHeight = 25.sp,
        letterSpacing = 0.231.sp,
    )
    val bodyStrong = TextStyle(
        fontFamily = InterFamily,
        fontWeight = FontWeight.SemiBold,
        fontSize = 17.sp,
        lineHeight = 21.sp,
        letterSpacing = (-0.374).sp,
    )
    val body = TextStyle(
        fontFamily = InterFamily,
        fontWeight = FontWeight.Normal,
        fontSize = 17.sp,
        lineHeight = 25.sp,
        letterSpacing = (-0.374).sp,
    )
    val numeric = bodyStrong.copy(fontFeatureSettings = "tnum")
    val caption = TextStyle(
        fontFamily = InterFamily,
        fontWeight = FontWeight.Normal,
        fontSize = 14.sp,
        lineHeight = 20.sp,
        letterSpacing = (-0.224).sp,
    )
    val captionStrong = TextStyle(
        fontFamily = InterFamily,
        fontWeight = FontWeight.SemiBold,
        fontSize = 14.sp,
        lineHeight = 18.sp,
        letterSpacing = (-0.224).sp,
    )
    val buttonUtility = TextStyle(
        fontFamily = InterFamily,
        fontWeight = FontWeight.Normal,
        fontSize = 14.sp,
        lineHeight = 18.sp,
        letterSpacing = (-0.224).sp,
    )
    val buttonLarge = TextStyle(
        fontFamily = InterFamily,
        fontWeight = FontWeight.Light,
        fontSize = 18.sp,
        lineHeight = 18.sp,
        letterSpacing = 0.sp,
    )
    val finePrint = TextStyle(
        fontFamily = InterFamily,
        fontWeight = FontWeight.Normal,
        fontSize = 12.sp,
        lineHeight = 16.sp,
        letterSpacing = (-0.12).sp,
    )
}

@Immutable
data class FrameXMetrics(
    val isCompact: Boolean,
    val screenPaddingH: Dp,
    val screenPaddingV: Dp,
    val sectionGap: Dp,
    val blockGap: Dp,
    val chipGap: Dp,
    val chipPaddingH: Dp,
    val chipPaddingV: Dp,
    val chipVisualHeight: Dp,
    val chipIconSize: Dp,
    val chipIconGap: Dp,
    val chipTextStyle: TextStyle,
    val chipTextStrongStyle: TextStyle,
    val headerTitleStyle: TextStyle,
    val screenTitleStyle: TextStyle,
    val heroDisplayStyle: TextStyle,
)

val RegularFrameXMetrics = FrameXMetrics(
    isCompact = false,
    screenPaddingH = Space.lg,
    screenPaddingV = Space.xl,
    sectionGap = Space.lg,
    blockGap = Space.xl,
    chipGap = Space.xs,
    chipPaddingH = 14.dp,
    chipPaddingV = 7.dp,
    chipVisualHeight = 36.dp,
    chipIconSize = 15.dp,
    chipIconGap = 5.dp,
    chipTextStyle = FrameXType.caption,
    chipTextStrongStyle = FrameXType.captionStrong,
    headerTitleStyle = FrameXType.displayMd,
    screenTitleStyle = FrameXType.displayLg,
    heroDisplayStyle = FrameXType.heroDisplay,
)

val CompactFrameXMetrics = FrameXMetrics(
    isCompact = true,
    screenPaddingH = 16.dp,
    screenPaddingV = 20.dp,
    sectionGap = 18.dp,
    blockGap = 24.dp,
    chipGap = 6.dp,
    chipPaddingH = 10.dp,
    chipPaddingV = 5.dp,
    chipVisualHeight = 34.dp,
    chipIconSize = 13.dp,
    chipIconGap = 4.dp,
    chipTextStyle = FrameXType.finePrint,
    chipTextStrongStyle = FrameXType.finePrint.copy(fontWeight = FontWeight.SemiBold),
    headerTitleStyle = FrameXType.displayMd.copy(fontSize = 26.sp, lineHeight = 32.sp),
    screenTitleStyle = FrameXType.displayLg.copy(fontSize = 30.sp, lineHeight = 34.sp),
    heroDisplayStyle = FrameXType.heroDisplay.copy(fontSize = 44.sp, lineHeight = 48.sp),
)

val ExtraCompactFrameXMetrics = FrameXMetrics(
    isCompact = true,
    screenPaddingH = 12.dp,
    screenPaddingV = 16.dp,
    sectionGap = 14.dp,
    blockGap = 20.dp,
    chipGap = 4.dp,
    chipPaddingH = 8.dp,
    chipPaddingV = 4.dp,
    chipVisualHeight = 32.dp,
    chipIconSize = 12.dp,
    chipIconGap = 3.dp,
    chipTextStyle = FrameXType.finePrint.copy(fontSize = 11.sp, lineHeight = 14.sp),
    chipTextStrongStyle = FrameXType.finePrint.copy(
        fontSize = 11.sp,
        lineHeight = 14.sp,
        fontWeight = FontWeight.SemiBold,
    ),
    headerTitleStyle = FrameXType.displayMd.copy(fontSize = 22.sp, lineHeight = 28.sp),
    screenTitleStyle = FrameXType.displayLg.copy(fontSize = 26.sp, lineHeight = 30.sp),
    heroDisplayStyle = FrameXType.heroDisplay.copy(fontSize = 38.sp, lineHeight = 42.sp),
)

fun frameXMetricsForWidth(width: Dp): FrameXMetrics = when {
    width < 360.dp -> ExtraCompactFrameXMetrics
    width < 420.dp -> CompactFrameXMetrics
    else -> RegularFrameXMetrics
}

val LocalFrameXMetrics = staticCompositionLocalOf { RegularFrameXMetrics }
