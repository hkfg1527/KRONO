package com.example.myapplication.presentation.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.wear.compose.material3.MaterialTheme
import com.example.myapplication.presentation.ui.theme.Wear

/** 语义色调，供 [WearBadge] 与 [WearBanner] 使用。 */
enum class Tone { ACCENT, DANGER, MUTED }

/** 分组标题：Caption 级小标题，上下各留 Sm 间距。 */
@Composable
fun WearSectionHeader(text: String, modifier: Modifier = Modifier) {
    BasicText(
        text = text,
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = Wear.Space.Sm),
        style = Wear.TextCaption.copy(textAlign = TextAlign.Left),
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

/** 小徽标：固定高度的小圆角标签，色调由 [Tone] 决定；[horizontalPadding] 供窄徽章收紧内边距。 */
@Composable
fun WearBadge(
    text: String,
    tone: Tone,
    modifier: Modifier = Modifier,
    horizontalPadding: Dp = Wear.Space.Sm,
) {
    val shape = RoundedCornerShape(Wear.Space.Xs)
    val container = when (tone) {
        Tone.ACCENT -> Wear.AccentSurface
        Tone.DANGER -> Wear.Palette.DangerSurface
        Tone.MUTED -> Wear.Palette.SurfaceAlt
    }
    val content = when (tone) {
        Tone.ACCENT -> Wear.Accent
        Tone.DANGER -> Wear.Palette.Danger
        Tone.MUTED -> Wear.Palette.TextSecondary
    }

    Box(
        modifier = modifier
            .height(Wear.Size.BadgeHeight)
            .clip(shape)
            .background(container)
            .padding(horizontal = horizontalPadding),
        contentAlignment = Alignment.Center,
    ) {
        BasicText(
            text = text,
            style = Wear.TextCaption.copy(color = content),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** 单条提示条：纯色容器 + 按 [Tone] 上色的说明文字，最多两行。 */
@Composable
fun WearBanner(text: String, tone: Tone, modifier: Modifier = Modifier) {
    val shape = RoundedCornerShape(Wear.Radius.Control)
    val container = if (tone == Tone.DANGER) {
        Wear.Palette.DangerSurface
    } else {
        MaterialTheme.colorScheme.surfaceContainerHigh
    }
    val content = when (tone) {
        Tone.ACCENT -> Wear.Accent
        Tone.DANGER -> Wear.Palette.Danger
        Tone.MUTED -> Wear.Palette.TextSecondary
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .background(container)
            .padding(horizontal = Wear.Space.Md, vertical = Wear.Space.Sm),
    ) {
        BasicText(
            text = text,
            style = Wear.TextCaption.copy(color = content),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** 1dp 分隔线，左右内缩 Sm。 */
@Composable
fun WearDivider(modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = Wear.Space.Sm)
            .height(1.dp)
            .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.12f)),
    )
}