package com.example.myapplication.presentation.ui.settings

import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.material3.FilledTonalButton
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.LocalContentColor
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.Text

internal data class BarSegment(
    val count: Int,
    val color: Color,
)

private const val MIN_VISIBLE_SEGMENT_WEIGHT = 0.06

/**
 * Computes visual width fractions for a multi-segment proportional bar.
 *
 * Negative values are clamped to 0, zero totals return all zeros, and non-zero
 * tiny slices receive a minimum visual weight without overflowing `1f`.
 */
internal fun computeSegmentFractions(counts: List<Int>): List<Float> {
    if (counts.isEmpty()) return emptyList()
    val clamped = counts.map { it.coerceAtLeast(0).toLong() }
    val total = clamped.sum()
    if (total <= 0L) return List(counts.size) { 0f }

    val activeCount = clamped.count { it > 0L }
    if (activeCount == 1) {
        return clamped.map { if (it > 0L) 1f else 0f }
    }

    val effectiveMin = minOf(MIN_VISIBLE_SEGMENT_WEIGHT, 1.0 / activeCount)
    val adjusted = clamped.map { value ->
        if (value <= 0L) 0.0 else maxOf(value.toDouble() / total.toDouble(), effectiveMin)
    }.toMutableList()

    val excess = adjusted.sum() - 1.0
    if (excess > 0.0) {
        val reducible = adjusted.sumOf { value ->
            if (value > effectiveMin) value - effectiveMin else 0.0
        }
        if (reducible > 0.0) {
            for (index in adjusted.indices) {
                val value = adjusted[index]
                if (value > effectiveMin) {
                    val delta = excess * ((value - effectiveMin) / reducible)
                    adjusted[index] = maxOf(effectiveMin, value - delta)
                }
            }
        }
    }
    return adjusted.map { it.toFloat().coerceIn(0f, 1f) }
}

/**
 * Computes a safe `0f..1f` fill ratio for a quota/progress bar.
 */
internal fun computeQuotaFraction(used: Long, total: Long): Float {
    if (total <= 0L) return 0f
    return (used.coerceAtLeast(0L).toDouble() / total.toDouble()).toFloat().coerceIn(0f, 1f)
}

@Composable
internal fun ProportionalBreakdownBar(
    segments: List<BarSegment>,
    modifier: Modifier = Modifier,
) {
    val fractions = computeSegmentFractions(segments.map { it.count })
    val active = segments.zip(fractions).filter { (_, fraction) -> fraction > 0f }
    val trackColor = MaterialTheme.colorScheme.surfaceContainerHigh
    if (active.isEmpty()) {
        Box(
            modifier = modifier
                .fillMaxWidth()
                .height(6.dp)
                .clip(CircleShape)
                .background(trackColor),
        )
        return
    }
    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(6.dp)
            .clip(CircleShape),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        active.forEach { (segment, fraction) ->
            Box(
                modifier = Modifier
                    .weight(fraction)
                    .fillMaxHeight()
                    .clip(CircleShape)
                    .background(segment.color),
            )
        }
    }
}

@Composable
internal fun QuotaProgressBar(
    used: Long,
    total: Long,
    modifier: Modifier = Modifier,
    fillColor: Color = MaterialTheme.colorScheme.primary,
    trackColor: Color = MaterialTheme.colorScheme.surfaceContainerHigh,
) {
    val fraction = computeQuotaFraction(used, total)
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(5.dp)
            .clip(CircleShape)
            .background(trackColor),
    ) {
        if (fraction > 0f) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(fraction)
                    .fillMaxHeight()
                    .clip(CircleShape)
                    .background(fillColor),
            )
        }
    }
}

/**
 * Centered vertical icon + label content for L3 2x2 Bento tiles.
 */
@Composable
internal fun BentoIconTileContent(
    @DrawableRes iconRes: Int,
    label: String,
    modifier: Modifier = Modifier,
    count: String? = null,
    iconTint: Color = MaterialTheme.colorScheme.primary,
    labelColor: Color = MaterialTheme.colorScheme.onSurface,
    countColor: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    iconSize: Dp = 20.dp,
    maxLines: Int = 2,
) {
    val type = rememberSettingsType()
    val compactLabel = MaterialTheme.typography.labelSmall.copy(
        fontSize = if (type.stackedValue) 11.sp else 11.5.sp,
        lineHeight = if (type.stackedValue) 13.5.sp else 14.sp,
        lineBreak = LineBreak.Heading,
    )
    Column(
        modifier = modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Icon(
            painter = painterResource(iconRes),
            contentDescription = null,
            tint = iconTint,
            modifier = Modifier.size(iconSize),
        )
        if (!count.isNullOrBlank()) {
            Text(
                text = count,
                style = MaterialTheme.typography.labelMedium,
                color = countColor,
                textAlign = TextAlign.Center,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Text(
            text = label,
            style = compactLabel,
            color = labelColor,
            textAlign = TextAlign.Center,
            maxLines = maxLines,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
internal fun BentoActionPair(
    @DrawableRes leftIconRes: Int,
    leftLabel: String,
    @DrawableRes rightIconRes: Int,
    rightLabel: String,
    onLeft: () -> Unit,
    onRight: () -> Unit,
    modifier: Modifier = Modifier,
    leftIconTint: Color = MaterialTheme.colorScheme.primary,
    rightIconTint: Color = MaterialTheme.colorScheme.primary,
    leftContentDescription: String? = null,
    rightContentDescription: String? = null,
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        FilledTonalButton(
            modifier = Modifier
                .weight(1f)
                .heightIn(min = 60.dp)
                .then(
                    if (leftContentDescription != null) {
                        Modifier.semantics { contentDescription = leftContentDescription }
                    } else {
                        Modifier
                    },
                ),
            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp),
            onClick = onLeft,
            shape = RoundedCornerShape(28.dp, 12.dp, 12.dp, 28.dp),
        ) {
            BentoIconTileContent(
                iconRes = leftIconRes,
                label = leftLabel,
                iconTint = leftIconTint,
                labelColor = LocalContentColor.current,
            )
        }
        FilledTonalButton(
            modifier = Modifier
                .weight(1f)
                .heightIn(min = 60.dp)
                .then(
                    if (rightContentDescription != null) {
                        Modifier.semantics { contentDescription = rightContentDescription }
                    } else {
                        Modifier
                    },
                ),
            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp),
            onClick = onRight,
            shape = RoundedCornerShape(12.dp, 28.dp, 28.dp, 12.dp),
        ) {
            BentoIconTileContent(
                iconRes = rightIconRes,
                label = rightLabel,
                iconTint = rightIconTint,
                labelColor = LocalContentColor.current,
            )
        }
    }
}

@Composable
internal fun InlineIconLabel(
    @DrawableRes iconRes: Int,
    label: String,
    modifier: Modifier = Modifier,
    iconTint: Color = LocalContentColor.current,
    textColor: Color = Color.Unspecified,
    style: TextStyle = TextStyle.Default,
    textAlign: TextAlign = TextAlign.Center,
    maxLines: Int = 2,
    iconSize: Dp = 16.dp,
    centered: Boolean = true,
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(
            6.dp,
            if (centered) Alignment.CenterHorizontally else Alignment.Start,
        ),
    ) {
        Icon(
            painter = painterResource(iconRes),
            contentDescription = null,
            tint = iconTint,
            modifier = Modifier.size(iconSize),
        )
        Text(
            text = label,
            style = style,
            color = textColor,
            textAlign = textAlign,
            maxLines = maxLines,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
        )
    }
}

@Composable
internal fun CardHeaderRow(
    @DrawableRes iconRes: Int,
    title: String,
    modifier: Modifier = Modifier,
    iconTint: Color = MaterialTheme.colorScheme.primary,
    titleColor: Color = MaterialTheme.colorScheme.onSurface,
    style: TextStyle = MaterialTheme.typography.titleSmall,
    iconSize: Dp = 18.dp,
    maxLines: Int = 2,
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(
            painter = painterResource(iconRes),
            contentDescription = null,
            tint = iconTint,
            modifier = Modifier.size(iconSize),
        )
        Text(
            text = title,
            style = style,
            color = titleColor,
            maxLines = maxLines,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
    }
}
