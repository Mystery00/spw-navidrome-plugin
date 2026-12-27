package vip.mystery0.spw.navidrome.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

internal enum class LibraryIcon {
    Disc,
    Artist,
    Playlist,
    Heart,
    Search,
    Close,
    Back,
    Refresh,
    Play,
    Pause,
    Wave,
    Account,
    Chevron,
    Warning,
    Eye,
    EyeOff,
    Lock,
    Check,
    Submit,
    Note,
}

/** 图标采用 24 单位坐标，交互名称由所在按钮向辅助技术提供。 */
@Composable
internal fun LibraryGlyph(icon: LibraryIcon, tint: Color, size: Dp = 18.dp) {
    Canvas(Modifier.size(size)) {
        val unit = this.size.minDimension / 24f
        val stroke = 1.7f * unit
        fun point(x: Float, y: Float) = Offset(x * unit, y * unit)
        fun line(x1: Float, y1: Float, x2: Float, y2: Float) {
            drawLine(tint, point(x1, y1), point(x2, y2), stroke, StrokeCap.Round)
        }
        fun ring(x: Float, y: Float, radius: Float) {
            drawCircle(tint, radius * unit, point(x, y), style = Stroke(stroke))
        }
        fun arc(x: Float, y: Float, width: Float, height: Float, start: Float, sweep: Float) {
            drawArc(
                tint,
                start,
                sweep,
                false,
                point(x, y),
                Size(width * unit, height * unit),
                style = Stroke(stroke, cap = StrokeCap.Round),
            )
        }
        when (icon) {
            LibraryIcon.Disc -> {
                ring(12f, 12f, 9f)
                ring(12f, 12f, 2.1f)
                arc(6f, 6f, 12f, 12f, 202f, 62f)
                arc(6f, 6f, 12f, 12f, 22f, 62f)
            }
            LibraryIcon.Artist,
            LibraryIcon.Account -> {
                ring(12f, 8f, 3.4f)
                arc(4.5f, 13f, 15f, 12f, 185f, 170f)
            }
            LibraryIcon.Playlist -> {
                line(3f, 6f, 20f, 6f)
                line(3f, 11f, 13f, 11f)
                line(3f, 16f, 9f, 16f)
                line(18f, 10f, 18f, 18f)
                drawCircle(tint, 2.5f * unit, point(16f, 18f))
            }
            LibraryIcon.Heart -> {
                val path =
                    Path().apply {
                        moveTo(12 * unit, 20 * unit)
                        cubicTo(-4 * unit, 9 * unit, 6 * unit, -1 * unit, 12 * unit, 7 * unit)
                        cubicTo(18 * unit, -1 * unit, 28 * unit, 9 * unit, 12 * unit, 20 * unit)
                        close()
                    }
                drawPath(path, tint, style = Stroke(stroke))
            }
            LibraryIcon.Search -> {
                ring(10f, 10f, 6f)
                line(14.5f, 14.5f, 20f, 20f)
            }
            LibraryIcon.Close -> {
                line(6f, 6f, 18f, 18f)
                line(18f, 6f, 6f, 18f)
            }
            LibraryIcon.Back,
            LibraryIcon.Submit -> {
                val tip = if (icon == LibraryIcon.Back) 4f else 20f
                val wing = if (icon == LibraryIcon.Back) 11f else 13f
                line(4f, 12f, 20f, 12f)
                line(wing, 5f, tip, 12f)
                line(wing, 19f, tip, 12f)
            }
            LibraryIcon.Refresh -> {
                arc(4f, 4f, 16f, 16f, -47f, 290f)
                line(19f, 3f, 19f, 9f)
                line(13f, 9f, 19f, 9f)
            }
            LibraryIcon.Play -> {
                val path =
                    Path().apply {
                        moveTo(7 * unit, 4 * unit)
                        lineTo(20 * unit, 12 * unit)
                        lineTo(7 * unit, 20 * unit)
                        close()
                    }
                drawPath(path, tint)
            }
            LibraryIcon.Pause -> {
                line(9f, 5f, 9f, 19f)
                line(15f, 5f, 15f, 19f)
            }
            LibraryIcon.Wave -> {
                line(4f, 10f, 4f, 14f)
                line(9f, 5f, 9f, 19f)
                line(14f, 8f, 14f, 16f)
                line(19f, 3f, 19f, 21f)
            }
            LibraryIcon.Chevron -> {
                line(5f, 9f, 12f, 16f)
                line(12f, 16f, 19f, 9f)
            }
            LibraryIcon.Warning -> {
                line(12f, 3f, 22f, 20f)
                line(22f, 20f, 2f, 20f)
                line(2f, 20f, 12f, 3f)
                line(12f, 9f, 12f, 14f)
                drawCircle(tint, unit, point(12f, 17f))
            }
            LibraryIcon.Eye,
            LibraryIcon.EyeOff -> {
                arc(2f, 6f, 20f, 16f, 204f, 132f)
                arc(2f, 2f, 20f, 16f, 24f, 132f)
                ring(12f, 12f, 2.5f)
                if (icon == LibraryIcon.EyeOff) line(3f, 3f, 21f, 21f)
            }
            LibraryIcon.Lock -> {
                arc(7f, 3f, 10f, 14f, 180f, 180f)
                drawRoundRect(
                    tint,
                    point(5f, 10f),
                    Size(14f * unit, 11f * unit),
                    androidx.compose.ui.geometry.CornerRadius(2f * unit),
                    style = Stroke(stroke),
                )
            }
            LibraryIcon.Check -> {
                line(3f, 12f, 9f, 18f)
                line(9f, 18f, 21f, 6f)
            }
            LibraryIcon.Note -> {
                line(10f, 16f, 10f, 6f)
                line(10f, 6f, 19f, 4f)
                line(19f, 4f, 19f, 14f)
                drawCircle(tint, 3f * unit, point(7.5f, 17f))
                drawCircle(tint, 3f * unit, point(16.5f, 15f))
            }
        }
    }
}
