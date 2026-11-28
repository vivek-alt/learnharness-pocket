package ai.learnharness.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * A tiny stroke icon set drawn on Canvas.
 *
 * Why not material-icons: the Android APK ships no icon artifact today, and a
 * hand-drawn 24-unit stroke set keeps the silhouette consistent with the
 * serif/quiet type system while adding zero dependencies. Every icon is a
 * pure function of (size, stroke, tint), so it renders crisply at any density
 * and honours RTL through the call site (Back flips in the bar, not here).
 */
enum class LhIcon {
    Back, Add, Close, Check, ChevronRight, Search, Settings, Sparkle,
    Book, Dumbbell, Graph, Mic, Send, Stop, Trash, Edit, Lock, Palette,
    Info, Sun, Moon, Auto, More, Home, Layers, Shield, Play, ArrowUp, Refresh, Copy,
}

@Composable
fun LhIconView(
    icon: LhIcon,
    modifier: Modifier = Modifier,
    tint: Color = LocalContentColor.current,
    size: Dp = 22.dp,
    stroke: Dp = 1.9.dp,
) {
    Canvas(modifier = modifier.size(size)) {
        val unit = this.size.minDimension / 24f
        val w = stroke.toPx().coerceAtLeast(1f)
        drawIcon(icon, tint, unit, w)
    }
}

private fun DrawScope.line(c: Color, x1: Float, y1: Float, x2: Float, y2: Float, u: Float, w: Float) =
    drawLine(c, Offset(x1 * u, y1 * u), Offset(x2 * u, y2 * u), strokeWidth = w, cap = StrokeCap.Round)

private fun DrawScope.polyline(c: Color, u: Float, w: Float, vararg points: Float) {
    val path = Path()
    path.moveTo(points[0] * u, points[1] * u)
    var i = 2
    while (i + 1 < points.size) {
        path.lineTo(points[i] * u, points[i + 1] * u)
        i += 2
    }
    drawPath(path, c, style = Stroke(w, cap = StrokeCap.Round, join = StrokeJoin.Round))
}

private fun DrawScope.circle(c: Color, x: Float, y: Float, r: Float, u: Float, w: Float, fill: Boolean = false) {
    if (fill) drawCircle(c, r * u, Offset(x * u, y * u))
    else drawCircle(c, r * u, Offset(x * u, y * u), style = Stroke(w))
}

private fun DrawScope.drawIcon(icon: LhIcon, c: Color, u: Float, w: Float) {
    when (icon) {
        LhIcon.Back -> {
            line(c, 19f, 12f, 5.5f, 12f, u, w)
            polyline(c, u, w, 11.5f, 6f, 5.5f, 12f, 11.5f, 18f)
        }
        LhIcon.Add -> {
            line(c, 12f, 5.5f, 12f, 18.5f, u, w)
            line(c, 5.5f, 12f, 18.5f, 12f, u, w)
        }
        LhIcon.Close -> {
            line(c, 6.5f, 6.5f, 17.5f, 17.5f, u, w)
            line(c, 17.5f, 6.5f, 6.5f, 17.5f, u, w)
        }
        LhIcon.Check -> polyline(c, u, w, 4.5f, 12.5f, 9.5f, 17.5f, 19.5f, 6.5f)
        LhIcon.ChevronRight -> polyline(c, u, w, 9f, 5.5f, 15.5f, 12f, 9f, 18.5f)
        LhIcon.Search -> {
            circle(c, 11f, 11f, 6f, u, w)
            line(c, 15.6f, 15.6f, 20f, 20f, u, w)
        }
        LhIcon.Settings -> {
            line(c, 4f, 7f, 20f, 7f, u, w)
            line(c, 4f, 12f, 20f, 12f, u, w)
            line(c, 4f, 17f, 20f, 17f, u, w)
            circle(c, 9f, 7f, 2f, u, w, fill = true)
            circle(c, 15f, 12f, 2f, u, w, fill = true)
            circle(c, 7.5f, 17f, 2f, u, w, fill = true)
        }
        LhIcon.Sparkle -> {
            val path = Path().apply {
                moveTo(12f * u, 3f * u)
                lineTo(14.2f * u, 9.8f * u)
                lineTo(21f * u, 12f * u)
                lineTo(14.2f * u, 14.2f * u)
                lineTo(12f * u, 21f * u)
                lineTo(9.8f * u, 14.2f * u)
                lineTo(3f * u, 12f * u)
                lineTo(9.8f * u, 9.8f * u)
                close()
            }
            drawPath(path, c, style = Stroke(w, join = StrokeJoin.Round))
        }
        LhIcon.Book -> {
            drawRoundRect(
                c,
                topLeft = Offset(4.5f * u, 4f * u),
                size = Size(15f * u, 16f * u),
                cornerRadius = androidx.compose.ui.geometry.CornerRadius(2.5f * u, 2.5f * u),
                style = Stroke(w),
            )
            line(c, 9f, 4f, 9f, 20f, u, w)
        }
        LhIcon.Dumbbell -> {
            line(c, 8.5f, 12f, 15.5f, 12f, u, w)
            line(c, 6f, 8.5f, 6f, 15.5f, u, w)
            line(c, 18f, 8.5f, 18f, 15.5f, u, w)
            line(c, 3.5f, 10f, 3.5f, 14f, u, w)
            line(c, 20.5f, 10f, 20.5f, 14f, u, w)
        }
        LhIcon.Graph -> {
            line(c, 6.5f, 16.5f, 12f, 8f, u, w)
            line(c, 12f, 8f, 18f, 14f, u, w)
            line(c, 6.5f, 16.5f, 18f, 14f, u, w)
            circle(c, 6.5f, 16.5f, 2.2f, u, w, fill = true)
            circle(c, 12f, 8f, 2.2f, u, w, fill = true)
            circle(c, 18f, 14f, 2.2f, u, w, fill = true)
        }
        LhIcon.Mic -> {
            drawRoundRect(
                c,
                topLeft = Offset(9f * u, 3f * u),
                size = Size(6f * u, 10.5f * u),
                cornerRadius = androidx.compose.ui.geometry.CornerRadius(3f * u, 3f * u),
                style = Stroke(w),
            )
            drawArc(
                c, startAngle = 0f, sweepAngle = 180f, useCenter = false,
                topLeft = Offset(6f * u, 8f * u), size = Size(12f * u, 10f * u),
                style = Stroke(w, cap = StrokeCap.Round),
            )
            line(c, 12f, 18f, 12f, 21f, u, w)
        }
        LhIcon.Send -> {
            val path = Path().apply {
                moveTo(3.5f * u, 20f * u)
                lineTo(21f * u, 12f * u)
                lineTo(3.5f * u, 4f * u)
                lineTo(6.5f * u, 12f * u)
                close()
            }
            drawPath(path, c, style = Stroke(w, join = StrokeJoin.Round))
            line(c, 6.5f, 12f, 21f, 12f, u, w)
        }
        LhIcon.Stop -> drawRoundRect(
            c,
            topLeft = Offset(7f * u, 7f * u),
            size = Size(10f * u, 10f * u),
            cornerRadius = androidx.compose.ui.geometry.CornerRadius(2f * u, 2f * u),
        )
        LhIcon.Trash -> {
            line(c, 4.5f, 7f, 19.5f, 7f, u, w)
            polyline(c, u, w, 9.5f, 7f, 9.5f, 4.5f, 14.5f, 4.5f, 14.5f, 7f)
            polyline(c, u, w, 6.5f, 7f, 7.5f, 20f, 16.5f, 20f, 17.5f, 7f)
            line(c, 10.5f, 10.5f, 10.8f, 16.5f, u, w)
            line(c, 13.5f, 10.5f, 13.2f, 16.5f, u, w)
        }
        LhIcon.Edit -> {
            polyline(c, u, w, 4.5f, 19.5f, 4.5f, 15.5f, 15.5f, 4.5f, 19.5f, 8.5f, 8.5f, 19.5f, 4.5f, 19.5f)
            line(c, 13.5f, 6.5f, 17.5f, 10.5f, u, w)
        }
        LhIcon.Lock -> {
            drawRoundRect(
                c,
                topLeft = Offset(5f * u, 10.5f * u),
                size = Size(14f * u, 9.5f * u),
                cornerRadius = androidx.compose.ui.geometry.CornerRadius(2.5f * u, 2.5f * u),
                style = Stroke(w),
            )
            drawArc(
                c, startAngle = 180f, sweepAngle = 180f, useCenter = false,
                topLeft = Offset(8f * u, 4f * u), size = Size(8f * u, 10f * u),
                style = Stroke(w, cap = StrokeCap.Round),
            )
        }
        LhIcon.Palette -> {
            circle(c, 12f, 12f, 8f, u, w)
            circle(c, 8.5f, 9.5f, 1.4f, u, w, fill = true)
            circle(c, 14f, 7.5f, 1.4f, u, w, fill = true)
            circle(c, 16.5f, 13f, 1.4f, u, w, fill = true)
            circle(c, 10f, 15.5f, 1.4f, u, w, fill = true)
        }
        LhIcon.Info -> {
            circle(c, 12f, 12f, 8.5f, u, w)
            line(c, 12f, 11f, 12f, 16.5f, u, w)
            circle(c, 12f, 7.8f, 1f, u, w, fill = true)
        }
        LhIcon.Sun -> {
            circle(c, 12f, 12f, 4f, u, w)
            line(c, 12f, 2.5f, 12f, 5f, u, w)
            line(c, 12f, 19f, 12f, 21.5f, u, w)
            line(c, 2.5f, 12f, 5f, 12f, u, w)
            line(c, 19f, 12f, 21.5f, 12f, u, w)
            line(c, 5.2f, 5.2f, 7f, 7f, u, w)
            line(c, 17f, 17f, 18.8f, 18.8f, u, w)
            line(c, 18.8f, 5.2f, 17f, 7f, u, w)
            line(c, 5.2f, 18.8f, 7f, 17f, u, w)
        }
        LhIcon.Moon -> {
            drawArc(
                c, startAngle = 60f, sweepAngle = 240f, useCenter = false,
                topLeft = Offset(5f * u, 3f * u), size = Size(16f * u, 18f * u),
                style = Stroke(w, cap = StrokeCap.Round),
            )
            drawArc(
                c, startAngle = 300f, sweepAngle = 80f, useCenter = false,
                topLeft = Offset(9f * u, 5f * u), size = Size(11f * u, 13f * u),
                style = Stroke(w, cap = StrokeCap.Round),
            )
        }
        LhIcon.Auto -> {
            circle(c, 12f, 12f, 8f, u, w)
            drawArc(
                c, startAngle = 90f, sweepAngle = 180f, useCenter = true,
                topLeft = Offset(4f * u, 4f * u), size = Size(16f * u, 16f * u),
            )
        }
        LhIcon.More -> {
            circle(c, 12f, 5f, 1.6f, u, w, fill = true)
            circle(c, 12f, 12f, 1.6f, u, w, fill = true)
            circle(c, 12f, 19f, 1.6f, u, w, fill = true)
        }
        LhIcon.Home -> {
            polyline(c, u, w, 4f, 11f, 12f, 4f, 20f, 11f)
            polyline(c, u, w, 6.5f, 10f, 6.5f, 20f, 17.5f, 20f, 17.5f, 10f)
        }
        LhIcon.Layers -> {
            polyline(c, u, w, 12f, 3.5f, 21f, 8.5f, 12f, 13.5f, 3f, 8.5f, 12f, 3.5f)
            polyline(c, u, w, 3f, 13f, 12f, 18f, 21f, 13f)
        }
        LhIcon.Shield -> {
            polyline(c, u, w, 12f, 3f, 20f, 6.5f, 20f, 11f, 20f, 16f, 12f, 21f, 4f, 16f, 4f, 11f, 4f, 6.5f, 12f, 3f)
            polyline(c, u, w, 8.5f, 12f, 11f, 14.5f, 15.5f, 9.5f)
        }
        LhIcon.Play -> {
            val path = Path().apply {
                moveTo(8f * u, 5f * u)
                lineTo(19f * u, 12f * u)
                lineTo(8f * u, 19f * u)
                close()
            }
            drawPath(path, c, style = Stroke(w, join = StrokeJoin.Round))
        }
        LhIcon.ArrowUp -> {
            line(c, 12f, 19f, 12f, 5.5f, u, w)
            polyline(c, u, w, 6.5f, 11f, 12f, 5.5f, 17.5f, 11f)
        }
        LhIcon.Copy -> {
            drawRoundRect(
                c,
                topLeft = Offset(8f * u, 8f * u),
                size = Size(12f * u, 12f * u),
                cornerRadius = androidx.compose.ui.geometry.CornerRadius(2.5f * u, 2.5f * u),
                style = Stroke(w),
            )
            polyline(c, u, w, 16f, 8f, 16f, 5.5f, 13.5f, 4f, 6f, 4f, 4f, 6f, 4f, 16f)
        }
        LhIcon.Refresh -> {
            drawArc(
                c, startAngle = 40f, sweepAngle = 280f, useCenter = false,
                topLeft = Offset(4f * u, 4f * u), size = Size(16f * u, 16f * u),
                style = Stroke(w, cap = StrokeCap.Round),
            )
            polyline(c, u, w, 17.5f, 3.5f, 20f, 8f, 15.2f, 8.2f)
        }
    }
}
