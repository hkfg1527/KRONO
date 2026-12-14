package com.example.myapplication.presentation.ui.settings

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp

/** 数值直接显示区间位置。其他图形区分编辑、选择、操作和查看。 */
@Composable
internal fun SettingGlyph(item: SettingItem, background: Color, foreground: Color, accent: Color) {
    Canvas(Modifier.size(22.dp)) {
        val u = size.minDimension / 22f
        val ink = if (item.enabled) foreground else foreground.copy(alpha = 0.42f)
        val bg = if (item.enabled) background else background.copy(alpha = 0.4f)
        fun at(x: Int, y: Int) = Offset(x * u, y * u)
        fun line(x: Int, y: Int, x2: Int, y2: Int) =
            drawLine(ink, at(x, y), at(x2, y2), 1.6f * u, StrokeCap.Round)
        val control = item.control
        if (control is SettingControl.Number) {
            val range = control.max - control.min
            val fraction = if (range > 0) ((control.value - control.min) / range).coerceIn(0f, 1f) else 0f
            val style = Stroke(3 * u, cap = StrokeCap.Round)
            drawArc(bg, 130f, 280f, false, at(2, 2), Size(18 * u, 18 * u), style = style)
            if (fraction > 0f && item.enabled) {
                drawArc(accent, 130f, 280f * fraction, false, at(2, 2), Size(18 * u, 18 * u), style = style)
            }
            drawCircle(if (item.enabled) accent else ink, 1.7f * u)
            return@Canvas
        }
        if (control is SettingControl.Action) drawCircle(bg)
        else drawRoundRect(bg, cornerRadius = CornerRadius(7 * u))
        when {
            item.key == SettingsKey.MODEL -> {
                for (x in 8..14 step 6) for (y in 8..14 step 6) drawCircle(ink, 1.9f * u, at(x, y))
            }
            control is SettingControl.Text && control.secret -> {
                drawArc(ink, 180f, 180f, false, at(8, 5), Size(6 * u, 8 * u), style = Stroke(1.6f * u))
                drawRoundRect(ink, at(6, 9), Size(10 * u, 8 * u), CornerRadius(2 * u))
            }
            control is SettingControl.Text -> {
                line(6, 7, 16, 7)
                line(11, 7, 11, 16)
                line(9, 16, 13, 16)
            }
            control is SettingControl.Choice -> {
                line(6, 8, 16, 8)
                line(6, 14, 16, 14)
                drawCircle(ink, 2 * u, at(9, 8))
                drawCircle(ink, 2 * u, at(13, 14))
            }
            control is SettingControl.Action -> {
                line(6, 11, 16, 11)
                line(12, 7, 16, 11)
                line(12, 15, 16, 11)
            }
            else -> {
                line(6, 7, 16, 7)
                line(6, 11, 16, 11)
                line(6, 15, 12, 15)
            }
        }
    }
}
