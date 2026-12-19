package com.example.myapplication.presentation.ui.theme

import android.os.Build
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.myapplication.agent.SettingsChangeBus
import androidx.wear.compose.material3.ColorScheme
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.MotionScheme
import androidx.wear.compose.material3.Shapes
import androidx.wear.compose.material3.Typography
import androidx.wear.compose.material3.dynamicColorScheme
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.abs

/**
 * Wear Material3 配色：每个槽位都映射自 [Wear.Palette] 令牌。
 *
 * 组件显式传色时以传参为准；未传的槽位由此处兜底，保证官方 M3 组件不会漏出库自带色板，
 * 也就不会出现"令牌之外的颜色"。
 */
val WearMaterialColorScheme: ColorScheme = ColorScheme().copy(
    primary = Wear.Palette.Accent,
    primaryDim = Wear.Palette.AccentDim,
    primaryContainer = Wear.Palette.AccentDim,
    onPrimary = Wear.Palette.Bg,
    onPrimaryContainer = Wear.Palette.Accent,
    secondary = Wear.Palette.TextSecondary,
    secondaryDim = Wear.Palette.SurfaceAlt,
    secondaryContainer = Wear.Palette.SurfaceAlt,
    onSecondary = Wear.Palette.Bg,
    onSecondaryContainer = Wear.Palette.TextPrimary,
    tertiary = Wear.Palette.TextMuted,
    tertiaryDim = Wear.Palette.SurfaceAlt,
    tertiaryContainer = Wear.Palette.SurfaceAlt,
    onTertiary = Wear.Palette.Bg,
    onTertiaryContainer = Wear.Palette.TextPrimary,
    surfaceContainerLow = Wear.Palette.Surface,
    surfaceContainer = Wear.Palette.Surface,
    surfaceContainerHigh = Wear.Palette.SurfaceAlt,
    onSurface = Wear.Palette.TextPrimary,
    onSurfaceVariant = Wear.Palette.TextSecondary,
    // outline = 组件边框（OutlinedButton / 选择环 / 单选点）：官方这个槽位的判据是
    // "相对相邻面可辨认"，WCAG 1.4.11 要求 >= 3:1。旧的 Border(#32363E) 只是发丝线
    // （对 surfaceContainer 1.08:1、对 Bg 1.73:1），用来画按钮描边等于没画 —— 真机取色实测：
    // 文字输入卡的「取消/选图」两颗键只有 1.08:1 的边，键面看不出边界。
    // 中间调取 TextMuted(#7C8798)：对 Surface 5.1:1、对 SurfaceAlt 4.4:1、对 Bg 5.7:1。
    // 发丝线保留在 outlineVariant（分隔线、面板描边不参与可辨识性判据）。
    outline = Wear.Palette.TextMuted,
    outlineVariant = Wear.Palette.Border,
    background = Wear.Palette.Bg,
    onBackground = Wear.Palette.TextPrimary,
    error = Wear.Palette.Danger,
    errorDim = Wear.Palette.DangerSurface,
    errorContainer = Wear.Palette.DangerSurface,
    onError = Wear.Palette.Bg,
    onErrorContainer = Wear.Palette.Danger,
)

/**
 * 字号的唯一权威：在官方 M3E Wear 阶梯上显式声明四档。
 *
 * 官方默认阶梯 12 / 14 / 16 / 18 / 30 的相邻差只有 16.7% / 14.3% / 12.5%，
 * 低于"相邻层级字号差 >= 20%"的排版判据，读起来是糊在一起的一片。
 * 这里把页面实际用到的四档拉成 12 / 15 / 18 / 24（差 25% / 20% / 33%），
 * 第五档 displayMedium 取官方 30（与 24 差 25%）。
 * 行高按 1.25~1.33 显式给出，避免只放大字号后中文被行高裁掉。
 *
 * [Wear.TextDisplay] 等令牌只是对这套阶梯的映射，页面不得再自带 sp。
 */
val WearTypography: Typography = Typography().let { official ->
    official.copy(
        bodySmall = official.bodySmall.copy(fontSize = 12.sp, lineHeight = 16.sp),
        bodyMedium = official.bodyMedium.copy(fontSize = 15.sp, lineHeight = 20.sp),
        bodyLarge = official.bodyLarge.copy(fontSize = 18.sp, lineHeight = 24.sp),
        titleMedium = official.titleMedium.copy(fontSize = 18.sp, lineHeight = 24.sp),
        titleLarge = official.titleLarge.copy(fontSize = 24.sp, lineHeight = 30.sp)
    )
}

/**
 * 形状的唯一权威：官方 Wear M3 1.7.1 的 ShapeTokens 五档，逐档原样下发。
 *
 * 取值来源（javap 反编译 androidx.wear.compose.material3.tokens.ShapeTokens 静态初始化块）：
 * - CornerExtraSmall = **4dp**
 * - CornerSmall = **8dp**
 * - CornerMedium = **18dp**
 * - CornerLarge = **26dp**
 * - CornerExtraLarge = **36dp**
 * （另有 CornerFull = CircleShape，即 [Wear.Radius.Pill] 那枚 999dp 的全圆，不在 [Shapes] 五槽里）
 *
 * [androidx.wear.compose.material3.ShapeDefaults] 就是逐档转引这几枚、[Shapes] 的默认值也等于它们，
 * 所以这里下发什么，官方 Card / Button / Dialog 就长什么样。
 *
 * 旧口径把这五档收敛成"控件 12dp / 卡片 24dp"两档，两枚都不在梯队上（12 既不是 8 也不是 18，
 * 24 既不是 18 也不是 26）：官方组件吃 ShapeDefaults、自绘控件吃 [Wear.Radius]，同一屏上两套圆角语言。
 * 归位后页面里读 `MaterialTheme.shapes.large` 拿到的就是官方 26dp，不必再手抄 28dp 这种野值。
 */
val WearShapes: Shapes = Shapes(
    extraSmall = RoundedCornerShape(4.dp),
    small = RoundedCornerShape(8.dp),
    medium = RoundedCornerShape(18.dp),
    large = RoundedCornerShape(26.dp),
    extraLarge = RoundedCornerShape(36.dp)
)

/**
 * 把运行时强调色换上主色槽位，其余槽位仍是令牌映射。
 *
 * 官方 M3 组件（滑轨、开关、按钮、分段开关）拿到的 primary 因此跟随用户选择的强调色；
 * 外观设置只能换"一个"颜色，不能长出第二套配色体系。
 *
 * primaryDim / primaryContainer 也必须跟着重算：它们是强调色的**配套面**，用页面同一份投影
 * （[accentSurfaceOf] 的系数），否则用这两个槽位的官方组件会停在默认档的 AccentDim 上不跟随。
 */
fun ColorScheme.withAccent(accent: Color): ColorScheme {
    val surface = accentSurfaceOf(accent)
    return if (primary == accent && primaryDim == surface && primaryContainer == surface) {
        this
    } else {
        copy(
            primary = accent,
            onPrimaryContainer = accent,
            primaryDim = surface,
            primaryContainer = surface
        )
    }
}

/**
 * 基于 [base] 派生 Monet 配色：保持 OLED 纯黑背景，从 [dynamicScheme]（若可用且同主色）与 [accent]
 * 调和出高饱和度的容器与表面阶梯（替代静态冷灰 `#0D1014`/`#1B212A`）。
 */
fun monetSchemeOf(
    base: ColorScheme,
    accent: Color,
    dynamicScheme: ColorScheme? = null,
): ColorScheme {
    // 默认黑白灰（低饱和度无彩色）走沉稳 OLED 黑灰阶梯，不进行高饱和度彩色染色。
    if (hsvSaturationOf(accent) < 0.05f) {
        return base.copy(
            primary = accent,
            primaryDim = accentSurfaceOf(accent),
            primaryContainer = Color(0xFF2E2E2E),
            onPrimary = Wear.Palette.Bg,
            onPrimaryContainer = accent,
            secondary = Color(0xFFC8C8C8),
            secondaryDim = Color(0xFF222222),
            secondaryContainer = Color(0xFF222222),
            onSecondary = Wear.Palette.Bg,
            onSecondaryContainer = Color(0xFFE2E2E2),
            tertiary = Color(0xFFA0A0A0),
            tertiaryDim = Color(0xFF1D1D1D),
            tertiaryContainer = Color(0xFF1D1D1D),
            onTertiary = Wear.Palette.Bg,
            onTertiaryContainer = Color(0xFFC8C8C8),
            surfaceContainerLow = Color(0xFF121212),
            surfaceContainer = Color(0xFF1A1A1A),
            surfaceContainerHigh = Color(0xFF262626),
            onSurface = Wear.Palette.TextPrimary,
            onSurfaceVariant = Wear.Palette.TextSecondary,
            outline = Wear.Palette.TextMuted,
            outlineVariant = Wear.Palette.Border,
            background = Wear.Palette.Bg,
            onBackground = Wear.Palette.TextPrimary,
        )
    }
    val fallbackPrimaryContainer = tonalAccentColor(accent, value = 0.32f, saturationFloor = 0.46f)
    val fallbackSecondaryContainer = tonalAccentColor(accent, value = 0.30f, saturationFloor = 0.44f, hueShiftDeg = 16f)
    val fallbackTertiaryContainer = tonalAccentColor(accent, value = 0.30f, saturationFloor = 0.44f, hueShiftDeg = 60f)
    val fallbackSecondaryTint = tonalAccentColor(accent, value = 0.84f, saturationFloor = 0.36f, hueShiftDeg = 16f)
    val fallbackTertiaryTint = tonalAccentColor(accent, value = 0.84f, saturationFloor = 0.38f, hueShiftDeg = 60f)
    val fallbackSurfaceLow = tonalAccentColor(accent, value = 0.15f, saturationFloor = 0.45f)
    val fallbackSurface = tonalAccentColor(accent, value = 0.21f, saturationFloor = 0.45f)
    val fallbackSurfaceHigh = tonalAccentColor(accent, value = 0.28f, saturationFloor = 0.45f)

    val activeDynamic = dynamicScheme?.takeIf { it.primary == accent }

    val surfaceLow = if (activeDynamic != null) {
        harmonizeDynamicSlot(activeDynamic.surfaceContainerLow, fallbackSurfaceLow)
    } else {
        fallbackSurfaceLow
    }
    val surfaceMid = if (activeDynamic != null) {
        harmonizeDynamicSlot(activeDynamic.surfaceContainer, fallbackSurface)
    } else {
        fallbackSurface
    }
    val surfaceHigh = if (activeDynamic != null) {
        harmonizeDynamicSlot(activeDynamic.surfaceContainerHigh, fallbackSurfaceHigh)
    } else {
        fallbackSurfaceHigh
    }
    val primaryContainer = if (activeDynamic != null) {
        harmonizeDynamicSlot(activeDynamic.primaryContainer, fallbackPrimaryContainer)
    } else {
        fallbackPrimaryContainer
    }
    val secondaryContainer = if (activeDynamic != null) {
        harmonizeDynamicSlot(activeDynamic.secondaryContainer, fallbackSecondaryContainer)
    } else {
        fallbackSecondaryContainer
    }
    val tertiaryContainer = if (activeDynamic != null) {
        harmonizeDynamicSlot(activeDynamic.tertiaryContainer, fallbackTertiaryContainer)
    } else {
        fallbackTertiaryContainer
    }

    val (orderedLow, orderedMid, orderedHigh) = if (
        surfaceLow.luminance() < surfaceMid.luminance() &&
        surfaceMid.luminance() < surfaceHigh.luminance()
    ) {
        Triple(surfaceLow, surfaceMid, surfaceHigh)
    } else {
        Triple(fallbackSurfaceLow, fallbackSurface, fallbackSurfaceHigh)
    }

    return base.copy(
        primary = accent,
        primaryDim = accentSurfaceOf(accent),
        primaryContainer = primaryContainer,
        onPrimaryContainer = accent,
        secondary = harmonizeDynamicSlot(
            candidate = activeDynamic?.secondary ?: Color.Unspecified,
            fallback = fallbackSecondaryTint
        ),
        secondaryDim = fallbackSecondaryContainer,
        secondaryContainer = secondaryContainer,
        onSecondaryContainer = fallbackSecondaryTint,
        tertiary = harmonizeDynamicSlot(
            candidate = activeDynamic?.tertiary ?: Color.Unspecified,
            fallback = fallbackTertiaryTint
        ),
        tertiaryDim = fallbackTertiaryContainer,
        tertiaryContainer = tertiaryContainer,
        onTertiaryContainer = fallbackTertiaryTint,
        surfaceContainerLow = orderedLow,
        surfaceContainer = orderedMid,
        surfaceContainerHigh = orderedHigh,
        background = Wear.Palette.Bg,
    )
}

private fun harmonizeDynamicSlot(candidate: Color, fallback: Color): Color =
    if (candidate != Color.Unspecified && candidate != Wear.Palette.Bg && hsvSaturationOf(candidate) >= 0.25f) {
        candidate
    } else {
        fallback
    }

private fun hsvSaturationOf(color: Color): Float {
    val max = maxOf(color.red, color.green, color.blue)
    val min = minOf(color.red, color.green, color.blue)
    return if (max <= 0f) 0f else (max - min) / max
}

private fun tonalAccentColor(
    accent: Color,
    value: Float,
    saturationFloor: Float,
    hueShiftDeg: Float = 0f,
): Color {
    val r = accent.red
    val g = accent.green
    val b = accent.blue
    val max = maxOf(r, g, b)
    val min = minOf(r, g, b)
    val delta = max - min
    val v = value.coerceIn(0.05f, 0.95f)
    if (delta < 1e-4f || max <= 0f) {
        return Color(red = v, green = v, blue = v, alpha = 1f)
    }
    val rawHue = when (max) {
        r -> 60f * (((g - b) / delta) + (if (g < b) 6f else 0f))
        g -> 60f * (((b - r) / delta) + 2f)
        else -> 60f * (((r - g) / delta) + 4f)
    }
    val hue = ((rawHue + hueShiftDeg) % 360f + 360f) % 360f
    val sat = maxOf(delta / max, saturationFloor).coerceIn(0f, 0.88f)
    return hsvToRgbColor(hue, sat, v)
}

private fun hsvToRgbColor(hue: Float, saturation: Float, value: Float): Color {
    val c = value * saturation
    val hp = hue / 60f
    val x = c * (1f - abs(hp % 2f - 1f))
    val m = value - c
    val (r1, g1, b1) = when {
        hp < 1f -> Triple(c, x, 0f)
        hp < 2f -> Triple(x, c, 0f)
        hp < 3f -> Triple(0f, c, x)
        hp < 4f -> Triple(0f, x, c)
        hp < 5f -> Triple(x, 0f, c)
        else -> Triple(c, 0f, x)
    }
    return Color(
        red = (r1 + m).coerceIn(0f, 1f),
        green = (g1 + m).coerceIn(0f, 1f),
        blue = (b1 + m).coerceIn(0f, 1f),
        alpha = 1f,
    )
}

/**
 * 设置页的 M3 主题壳：把令牌配色、官方字号阶梯与官方 ShapeTokens 五档圆角一并灌进 [MaterialTheme]，
 * 并把运行时强调色 / 字号档作为可覆盖点下发（[LocalAccentColor] / [LocalFontScale]）。
 *
 * 这两个 local 是"主题内的覆盖点"：没有主题包裹的地方（主界面、引导页）读到的仍是
 * [WearAppearance] 的运行时值，所以外观设置在整台表上都生效，而不是只在设置页里生效。
 */
@Composable
fun WearMaterialTheme(content: @Composable () -> Unit) {
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val settingsRevision by SettingsChangeBus.revision.collectAsState()
    val monetRevision = MonetAccent.revision

    DisposableEffect(lifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                MonetAccent.refresh(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val dynamicScheme = remember(context, configuration, settingsRevision, monetRevision) {
        if (dynamicAccentAvailable(Build.VERSION.SDK_INT)) {
            try {
                MonetAccent.refresh(context)
                dynamicColorScheme(context)
            } catch (_: Throwable) {
                null
            }
        } else {
            null
        }
    }
    val accent = resolveAccent()
    val fontScale = resolveFontScale()
    CompositionLocalProvider(
        LocalAccentColor provides accent,
        LocalFontScale provides fontScale
    ) {
        // 纸感档已随旧设置页 UI 删除，这里不再按风格切色板：全局只有一套暗色 scheme。
        MaterialTheme(
            colorScheme = remember(accent, dynamicScheme, settingsRevision, monetRevision) {
                monetSchemeOf(WearMaterialColorScheme, accent, dynamicScheme)
            },
            typography = WearTypography,
            shapes = WearShapes,
            //
            // 官方动效体系（Wear M3 自带 MotionScheme）：组件内部（SwitchButton、Slider、Picker…）
            // 的时间曲线从此由这套令牌统一决定，而不是各组件自己拍脑袋。
            //
            // P-M3E M1（用户"全量 UI 转 M3 Expressive"指令）起改用 expressive：expressive 的
            // spatial 档带过冲（M0 javap 实证 1.7.1 = spring(0.75/350, 0.7/800, 0.8/200)），
            // 品牌与弹性时刻由此拿到官方弹性；effect 档 spring(1.0/500/1400/260) 不过冲。
            // 过冲分流：凡是 scale 路径（行边缘缩放、CircleFit、坍缩里的尺寸分量）不得依赖本
            // scheme 的默认档 —— 由 Wear.Motion.scaleSafe() / micro() 显式锁稳（决策表 =
            // M3eMotionRouting，纯函数已测）。依据是"凡是改变 scale 的动画必须不过冲"这条用户
            // 硬约束（见 WearTokens.kt:104 注释）；standard() 整树锁稳的旧做法就此退役。
            motionScheme = MotionScheme.expressive(),
            content = content
        )
    }
}
