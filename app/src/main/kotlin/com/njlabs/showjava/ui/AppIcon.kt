package com.njlabs.showjava.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.size
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.njlabs.showjava.R

internal enum class AppGlyph(vararg coordinates: IntArray) {
    CODE(line(9, 6, 3, 12, 9, 18), line(15, 6, 21, 12, 15, 18)),
    BRACES(line(9, 4, 7, 4, 6, 6, 6, 10, 4, 12, 6, 14, 6, 18, 7, 20, 9, 20),
        line(15, 4, 17, 4, 18, 6, 18, 10, 20, 12, 18, 14, 18, 18, 17, 20, 15, 20)),
    LOCK(line(8, 10, 8, 7, 9, 4, 12, 3, 15, 4, 16, 7, 16, 10),
        line(5, 10, 19, 10, 19, 21, 5, 21, 5, 10), line(12, 14, 12, 17)),
    EXTERNAL(line(14, 4, 20, 4, 20, 10), line(20, 4, 11, 13), line(10, 5, 4, 5, 4, 20, 19, 20, 19, 14)),
    WARNING(line(12, 3, 22, 21, 2, 21, 12, 3), line(12, 9, 12, 14)),
    FILE(line(6, 3, 14, 3, 19, 8, 19, 21, 6, 21, 6, 3), line(14, 3, 14, 8, 19, 8)),
    FOLDER(line(3, 6, 9, 6, 11, 8, 21, 8, 21, 19, 3, 19, 3, 6)),
    APPS(
        line(4, 4, 9, 4, 9, 9, 4, 9, 4, 4), line(15, 4, 20, 4, 20, 9, 15, 9, 15, 4),
        line(4, 15, 9, 15, 9, 20, 4, 20, 4, 15), line(15, 15, 20, 15, 20, 20, 15, 20, 15, 15),
    ),
    NETWORK(line(8, 18, 8, 6, 4, 10), line(8, 6, 12, 10),
        line(16, 6, 16, 18, 12, 14), line(16, 18, 20, 14)),
    MORE,
    RIGHT(line(9, 6, 15, 12, 9, 18)),
    LEFT(line(15, 6, 9, 12, 15, 18)),
    DOWN(line(6, 9, 12, 15, 18, 9)),
    BACK(line(11, 5, 4, 12, 11, 19), line(4, 12, 20, 12)),
    CHECK(line(5, 12, 10, 17, 20, 7)),
    SHIELD(line(12, 3, 20, 6, 20, 12, 18, 17, 12, 21, 6, 17, 4, 12, 4, 6, 12, 3), line(8, 12, 11, 15, 16, 9)),
    HISTORY(
        line(3, 4, 3, 10, 9, 10),
        line(4, 9, 7, 5, 11, 3, 17, 4, 21, 9, 21, 15, 17, 20, 11, 21, 6, 19, 4, 16),
        line(12, 7, 12, 13, 16, 15),
    ),
    EXPORT(line(9, 10, 12, 13, 15, 10), line(12, 4, 12, 13), line(4, 14, 4, 20, 20, 20, 20, 14)),
    SETTINGS(
        line(3, 6, 8, 6), line(12, 6, 21, 6), line(3, 12, 14, 12), line(18, 12, 21, 12),
        line(3, 18, 6, 18), line(10, 18, 21, 18),
        line(8, 4, 12, 4, 12, 8, 8, 8, 8, 4), line(14, 10, 18, 10, 18, 14, 14, 14, 14, 10),
        line(6, 16, 10, 16, 10, 20, 6, 20, 6, 16),
    ),
    CLOSE(line(6, 6, 18, 18), line(18, 6, 6, 18)),
    INFO(line(12, 10, 12, 17)),
    PLAY(line(8, 5, 19, 12, 8, 19, 8, 5)),
    CLOCK(line(12, 7, 12, 12, 16, 14)),
    SUN(
        line(12, 2, 12, 4), line(12, 20, 12, 22), line(2, 12, 4, 12), line(20, 12, 22, 12),
        line(5, 5, 6, 6), line(18, 18, 19, 19), line(5, 19, 6, 18), line(18, 6, 19, 5),
    ),
    MOON(line(19, 16, 16, 20, 10, 21, 5, 18, 3, 13, 4, 8, 8, 4, 10, 4, 9, 9, 11, 14, 15, 17, 19, 16)),
    PHONE(line(7, 3, 17, 3, 17, 21, 7, 21, 7, 3), line(11, 18, 13, 18)),
    LAYERS(line(3, 8, 12, 3, 21, 8, 12, 13, 3, 8), line(3, 12, 12, 17, 21, 12), line(3, 16, 12, 21, 21, 16)),
    BELL(line(4, 17, 20, 17, 17, 14, 17, 9, 15, 5, 12, 4, 9, 5, 7, 9, 7, 14, 4, 17), line(9, 20, 12, 22, 15, 20)),
    SEARCH(line(15, 15, 21, 21)),
    TRASH(
        line(4, 6, 20, 6), line(9, 6, 9, 3, 15, 3, 15, 6),
        line(6, 6, 7, 21, 17, 21, 18, 6), line(10, 10, 10, 17), line(14, 10, 14, 17),
    ),
    WRAP(
        line(3, 5, 21, 5), line(3, 11, 17, 11, 20, 12, 21, 15, 20, 18, 17, 19, 12, 19),
        line(15, 16, 12, 19, 15, 22), line(3, 17, 8, 17),
    ),
    CONTRAST,
    CHIP(
        line(6, 6, 18, 6, 18, 18, 6, 18, 6, 6), line(10, 10, 14, 10, 14, 14, 10, 14, 10, 10),
        line(9, 3, 9, 6), line(15, 3, 15, 6), line(9, 18, 9, 21), line(15, 18, 15, 21),
        line(3, 9, 6, 9), line(3, 15, 6, 15), line(18, 9, 21, 9), line(18, 15, 21, 15),
    ),
    DATABASE(line(4, 6, 4, 18), line(20, 6, 20, 18));

    internal val path = Path().apply {
        for (points in coordinates) {
            moveTo(points[0].toFloat(), points[1].toFloat())
            for (index in 2 until points.size step 2) {
                lineTo(points[index].toFloat(), points[index + 1].toFloat())
            }
        }
    }
}

private fun line(vararg points: Int): IntArray = points

@Composable
internal fun BrandMark(modifier: Modifier = Modifier) {
    Image(painterResource(R.drawable.show_java_mark), contentDescription = null, modifier = modifier.size(32.dp))
}

@Composable
internal fun AppIcon(
    icon: AppGlyph,
    modifier: Modifier = Modifier,
    contentDescription: String? = null,
    tint: Color = LocalContentColor.current,
) {
    val semantics = if (contentDescription == null) Modifier else Modifier.semantics {
        this.contentDescription = contentDescription
    }
    Canvas(modifier.then(semantics).size(20.dp)) {
        scale(size.width / 24, size.height / 24, Offset.Zero) {
            val stroke = Stroke(width = 1.65f, cap = StrokeCap.Round, join = StrokeJoin.Round)
            drawPath(icon.path, tint, style = stroke)
            when (icon) {
                AppGlyph.MORE -> for (y in 5..19 step 7) drawCircle(tint, 1.25f, Offset(12f, y.toFloat()))
                AppGlyph.INFO, AppGlyph.CLOCK -> {
                    drawCircle(tint, 9f, Offset(12f, 12f), style = stroke)
                    if (icon == AppGlyph.INFO) drawCircle(tint, 0.95f, Offset(12f, 6.5f))
                }
                AppGlyph.SEARCH -> drawCircle(tint, 6f, Offset(10.5f, 10.5f), style = stroke)
                AppGlyph.SUN -> drawCircle(tint, 5f, Offset(12f, 12f), style = stroke)
                AppGlyph.WARNING -> drawCircle(tint, 0.9f, Offset(12f, 17f))
                AppGlyph.CONTRAST -> {
                    drawCircle(tint, 8f, Offset(12f, 12f), style = stroke)
                    drawArc(tint, -90f, 180f, true, Offset(4f, 4f), Size(16f, 16f))
                }
                AppGlyph.DATABASE -> {
                    drawOval(tint, Offset(4f, 3f), Size(16f, 6f), style = stroke)
                    drawArc(tint, 0f, 180f, false, Offset(4f, 9f), Size(16f, 6f), style = stroke)
                    drawArc(tint, 0f, 180f, false, Offset(4f, 15f), Size(16f, 6f), style = stroke)
                }
                else -> Unit
            }
        }
    }
}
