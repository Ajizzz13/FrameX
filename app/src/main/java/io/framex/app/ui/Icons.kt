package io.framex.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import kotlin.math.cos
import kotlin.math.sin

enum class FrameXIcon {
    VIEWFINDER,
    SUN,
    MOON,
    SYSTEM,
    CHECK,
    DOWNLOAD,
    RECORD,
    STOP,
    WARNING,
}

/** Hand-drawn icon set so the app does not pull in a third-party icon pack. */
@Composable
fun FrameXIcon(
    icon: FrameXIcon,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    tint: Color,
) {
    val semanticModifier = if (contentDescription != null) {
        Modifier.semantics { this.contentDescription = contentDescription }
    } else {
        Modifier
    }
    Canvas(modifier = modifier.then(semanticModifier)) {
        val w = size.width
        val h = size.height
        val stroke = (size.minDimension * 0.085f).coerceAtLeast(1.2f)
        val round = Stroke(width = stroke, cap = StrokeCap.Round, join = StrokeJoin.Round)
        when (icon) {
            FrameXIcon.VIEWFINDER -> {
                val m = 0.12f * w
                val arm = 0.27f * w
                val corners = listOf(
                    Triple(Offset(m, m), Offset(m, m + arm), Offset(m + arm, m)),
                    Triple(Offset(w - m, m), Offset(w - m, m + arm), Offset(w - m - arm, m)),
                    Triple(Offset(m, h - m), Offset(m, h - m - arm), Offset(m + arm, h - m)),
                    Triple(Offset(w - m, h - m), Offset(w - m, h - m - arm), Offset(w - m - arm, h - m)),
                )
                corners.forEach { (corner, vertical, horizontal) ->
                    drawLine(tint, corner, vertical, strokeWidth = stroke, cap = StrokeCap.Round)
                    drawLine(tint, corner, horizontal, strokeWidth = stroke, cap = StrokeCap.Round)
                }
                drawCircle(tint, radius = w * 0.10f, center = Offset(w / 2f, h / 2f))
            }

            FrameXIcon.SUN -> {
                val center = Offset(w / 2f, h / 2f)
                drawCircle(tint, radius = w * 0.20f, center = center, style = Stroke(width = stroke))
                for (i in 0 until 8) {
                    val angle = Math.toRadians((i * 45).toDouble())
                    val dx = cos(angle).toFloat()
                    val dy = sin(angle).toFloat()
                    val inner = w * 0.33f
                    val outer = w * 0.44f
                    drawLine(
                        tint,
                        Offset(center.x + dx * inner, center.y + dy * inner),
                        Offset(center.x + dx * outer, center.y + dy * outer),
                        strokeWidth = stroke,
                        cap = StrokeCap.Round,
                    )
                }
            }

            FrameXIcon.MOON -> {
                val path = Path().apply {
                    moveTo(0.69f * w, 0.14f * h)
                    cubicTo(0.35f * w, 0.20f * h, 0.15f * w, 0.47f * h, 0.24f * w, 0.72f * h)
                    cubicTo(0.33f * w, 0.90f * h, 0.58f * w, 0.95f * h, 0.75f * w, 0.83f * h)
                    cubicTo(0.46f * w, 0.82f * h, 0.27f * w, 0.62f * h, 0.36f * w, 0.40f * h)
                    cubicTo(0.42f * w, 0.28f * h, 0.54f * w, 0.19f * h, 0.69f * w, 0.14f * h)
                    close()
                }
                drawPath(path, tint)
            }

            FrameXIcon.SYSTEM -> {
                val r = 0.36f * w
                val center = Offset(w / 2f, h / 2f)
                drawCircle(tint, radius = r, center = center, style = Stroke(width = stroke))
                drawArc(
                    color = tint,
                    startAngle = 90f,
                    sweepAngle = 180f,
                    useCenter = true,
                    topLeft = Offset(center.x - r, center.y - r),
                    size = Size(r * 2f, r * 2f),
                )
            }

            FrameXIcon.CHECK -> {
                val path = Path().apply {
                    moveTo(0.16f * w, 0.53f * h)
                    lineTo(0.41f * w, 0.76f * h)
                    lineTo(0.85f * w, 0.26f * h)
                }
                drawPath(path, tint, style = round)
            }

            FrameXIcon.DOWNLOAD -> {
                drawLine(
                    tint,
                    Offset(0.5f * w, 0.12f * h),
                    Offset(0.5f * w, 0.62f * h),
                    strokeWidth = stroke,
                    cap = StrokeCap.Round,
                )
                val head = Path().apply {
                    moveTo(0.28f * w, 0.43f * h)
                    lineTo(0.5f * w, 0.65f * h)
                    lineTo(0.72f * w, 0.43f * h)
                }
                drawPath(head, tint, style = round)
                val tray = Path().apply {
                    moveTo(0.16f * w, 0.75f * h)
                    lineTo(0.16f * w, 0.86f * h)
                    lineTo(0.84f * w, 0.86f * h)
                    lineTo(0.84f * w, 0.75f * h)
                }
                drawPath(tray, tint, style = round)
            }

            FrameXIcon.RECORD -> {
                drawCircle(tint, radius = w * 0.29f, center = Offset(w / 2f, h / 2f))
            }

            FrameXIcon.STOP -> {
                drawRoundRect(
                    color = tint,
                    topLeft = Offset(0.2f * w, 0.2f * h),
                    size = Size(0.6f * w, 0.6f * h),
                    cornerRadius = CornerRadius(0.08f * w, 0.08f * h),
                )
            }

            FrameXIcon.WARNING -> {
                val triangle = Path().apply {
                    moveTo(0.5f * w, 0.13f * h)
                    lineTo(0.92f * w, 0.85f * h)
                    lineTo(0.08f * w, 0.85f * h)
                    close()
                }
                drawPath(triangle, tint, style = round)
                drawLine(
                    tint,
                    Offset(0.5f * w, 0.38f * h),
                    Offset(0.5f * w, 0.58f * h),
                    strokeWidth = stroke,
                    cap = StrokeCap.Round,
                )
                drawCircle(tint, radius = 0.05f * w, center = Offset(0.5f * w, 0.72f * h))
            }
        }
    }
}
