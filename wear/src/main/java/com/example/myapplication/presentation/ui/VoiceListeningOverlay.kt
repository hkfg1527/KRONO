package com.example.myapplication.presentation.ui

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.OutlinedButton
import androidx.wear.compose.material3.Text
import com.example.myapplication.R
import com.example.myapplication.presentation.ui.settings.LocalAnimationsEnabled
import com.example.myapplication.presentation.ui.theme.Wear
import com.example.myapplication.presentation.ui.theme.WearMaterialTheme

/**
 * 语音倾听悬浮层（Material You 渐变脉冲环 + 柔波涟漪，遵守动画总开关）。
 */
@Composable
fun VoiceListeningOverlay(
    onCancel: () -> Unit
) {
    val animationsEnabled = LocalAnimationsEnabled.current
    val waveScaleState: State<Float>
    val ringAlphaState: State<Float>
    val secondaryPhaseState: State<Float>
    if (animationsEnabled) {
        val infiniteTransition = rememberInfiniteTransition(label = "voicePulse")
        waveScaleState = infiniteTransition.animateFloat(
            initialValue = 0.88f,
            targetValue = 1.24f,
            animationSpec = infiniteRepeatable(
                animation = tween(720, easing = FastOutSlowInEasing),
                repeatMode = RepeatMode.Reverse
            ),
            label = "waveScale"
        )
        ringAlphaState = infiniteTransition.animateFloat(
            initialValue = 0.52f,
            targetValue = 0.14f,
            animationSpec = infiniteRepeatable(
                animation = tween(720, easing = LinearEasing),
                repeatMode = RepeatMode.Reverse
            ),
            label = "ringAlpha"
        )
        secondaryPhaseState = infiniteTransition.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(1400, easing = LinearEasing),
                repeatMode = RepeatMode.Restart
            ),
            label = "secondaryPhase"
        )
    } else {
        waveScaleState = remember { mutableFloatStateOf(1f) }
        ringAlphaState = remember { mutableFloatStateOf(0.36f) }
        secondaryPhaseState = remember { mutableFloatStateOf(0f) }
    }

    val cancelLabel = stringResource(R.string.ui_listening_cancel)
    WearMaterialTheme {
        val primary = MaterialTheme.colorScheme.primary
        val tertiary = MaterialTheme.colorScheme.tertiary
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Wear.Palette.Bg.copy(alpha = 0.94f))
                .clickable(onClickLabel = cancelLabel, onClick = onCancel),
            contentAlignment = Alignment.Center
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(Wear.Space.Sm)
            ) {
                Box(
                    modifier = Modifier
                        .size(84.dp)
                        .drawWithCache {
                            val baseRadius = size.minDimension / 2f
                            val haloBrush = Brush.radialGradient(
                                colors = listOf(
                                    primary.copy(alpha = 0.28f),
                                    tertiary.copy(alpha = 0.12f),
                                    Color.Transparent
                                ),
                                center = Offset(size.width / 2f, size.height / 2f),
                                radius = baseRadius
                            )
                            val ringBrush = Brush.linearGradient(
                                colors = listOf(primary, tertiary),
                                start = Offset.Zero,
                                end = Offset(size.width, size.height)
                            )
                            onDrawBehind {
                                val waveScale = waveScaleState.value
                                val ringAlpha = ringAlphaState.value
                                val harmonicPhase = secondaryPhaseState.value
                                // 绘制期读取并缩放缓存画刷，避免逐帧重建对象与整页重组
                                drawCircle(
                                    brush = haloBrush,
                                    radius = baseRadius * waveScale,
                                    alpha = (0.55f + ringAlpha).coerceIn(0f, 1f)
                                )
                                drawCircle(
                                    color = primary.copy(alpha = ringAlpha),
                                    radius = baseRadius * 0.72f * waveScale,
                                    style = Stroke(width = 1.8.dp.toPx())
                                )
                                if (animationsEnabled) {
                                    for (harmonicIndex in 0..1) {
                                        val phase = (harmonicPhase + harmonicIndex * 0.5f) % 1f
                                        val outerRadius = baseRadius * (0.58f + 0.42f * phase)
                                        val outerAlpha = (1f - phase) * (1f - phase) * 0.40f
                                        if (outerAlpha > 0.01f) {
                                            drawCircle(
                                                brush = ringBrush,
                                                radius = outerRadius,
                                                alpha = outerAlpha,
                                                style = Stroke(width = 1.4.dp.toPx())
                                            )
                                        }
                                    }
                                }
                            }
                        },
                    contentAlignment = Alignment.Center
                ) {

                    // 核心麦克风圆球（渐变与动态声波波形）
                    Box(
                        modifier = Modifier
                            .size(50.dp)
                            .clip(CircleShape)
                            .background(
                                Brush.linearGradient(
                                    colors = listOf(primary, tertiary)
                                )
                            ),
                        contentAlignment = Alignment.Center
                    ) {
                        MinimalistSoundwaveIcon(
                            tint = MaterialTheme.colorScheme.onPrimary,
                            isRecording = true,
                            modifier = Modifier.size(22.dp)
                        )
                    }
                }

                Text(
                    text = stringResource(R.string.ui_listening),
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1
                )

                Text(
                    text = stringResource(R.string.ui_listening_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1
                )

                // 取消是次操作，不是破坏动作：官方 OutlinedButton 默认（透明 + outline 描边 + onSurface），
                // 以前那身 errorContainer 实心把危险色用在"停下录音"上，读起来像"要删掉什么"。
                OutlinedButton(
                    onClick = onCancel,
                    shape = CircleShape,
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
                    modifier = Modifier
                        .padding(top = Wear.Space.Xs)
                        .heightIn(min = Wear.Size.Touch)
                ) {
                    Text(
                        text = stringResource(R.string.ui_common_cancel),
                        style = MaterialTheme.typography.labelMedium,
                        maxLines = 1
                    )
                }
            }
        }
    }
}
