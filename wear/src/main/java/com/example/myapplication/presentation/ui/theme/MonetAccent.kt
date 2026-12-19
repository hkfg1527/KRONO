package com.example.myapplication.presentation.ui.theme

import android.content.Context
import android.os.Build
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.wear.compose.material3.dynamicColorScheme

/**
 * 壁纸/表盘动态取色（Monet）接入：强调色族的动态来源与紫色回退。
 *
 * 官方 API 是 androidx.wear.compose.material3 1.7.1 的
 * `dynamicColorScheme(context: Context): ColorScheme?`（AAR classes.jar javap 实证，非臆造）：
 * 系统关停（`Settings.Global` 的 `dynamic_color_theme_enabled`）时返回 null；
 * 开启时经 ResourceHelper 解析平台动态色资源（system_accent 系）并由 CAM16 组出整套
 * ColorScheme —— 这就是 Wear 平台对"壁纸取色"的官方等价物（颜色源自表盘/系统的
 * Material You 动态色，而非桌面端的 WallpaperManager）。
 *
 * 作用域刻意只有"一枚强调色"：中性色由 PaletteAuditTest 锁着对比度，全盘 dynamic 会把它打红。
 * 强调色产出后仍走 WearTokens 的既有投影（accentSurfaceOf / accentRailOf / withAccent）派生配套面，
 * 页面调用方零改动地跟随。
 *
 * 回退紫留在这个文件而不是 Wear.Palette：调色板上限 14 枚由 PaletteAuditTest 钉死，进 Palette 会顶爆它。
 */

/** 回退强调色：黑白灰中性亮灰（与 [Wear.Palette.Accent] 同值），确保不支持动态取色时不再回退紫色。 */
internal val MonetFallbackAccent = Color(0xFFE4E4E4)

/**
 * 动态取色的尝试门槛：API 33 起。
 * 官方实现自身在 SDK < 35 时一律返回 null，33/34 档会由回退判定自动转紫 ——
 * 这不是本层的豁免条件，只是允许 33 起的设备吃到官方一旦放开的动态色。
 */
internal fun dynamicAccentAvailable(sdkInt: Int): Boolean = sdkInt >= 33

/**
 * 回退判定（纯函数，JVM 单测覆盖）：动态色不可用（null）或退化（半透明叠不出实色）时回退紫，
 * 其余一律透传 —— 不在这里发明对比度闸门，忠于"有动态色就用它"。
 */
internal fun monetAccentOrFallback(dynamicAccent: Color?, fallback: Color = MonetFallbackAccent): Color =
    if (dynamicAccent != null && dynamicAccent.alpha >= 0.999f) dynamicAccent else fallback

/** 平台取色薄层：门槛不足、系统关停（null）、资源缺失（异常）三种情形都归 null。 */
internal fun platformDynamicAccent(context: Context, sdkInt: Int = Build.VERSION.SDK_INT): Color? {
    if (!dynamicAccentAvailable(sdkInt)) return null
    return try {
        dynamicColorScheme(context)?.primary
    } catch (t: Throwable) {
        null
    }
}

/**
 * 进程级记忆：resolveAccent 是 @ReadOnlyComposable（不能 remember）且被逐行读取，
 * 平台取色必须收敛为一次；取值失败同样记忆（紫色），避免逐帧重试。
 * 表盘换色在进程重启后生效 —— 与官方 dynamicColorScheme 的取值粒度一致。
 */
internal object MonetAccent {

    @Volatile
    private var resolved = false

    @Volatile
    private var cached: Color = MonetFallbackAccent

    var revision by mutableIntStateOf(0)
        private set

    fun current(context: Context): Color {
        // 读取 Compose 快照状态以便刷新时全站重组
        @Suppress("UNUSED_VARIABLE")
        val tick = revision
        if (!resolved) {
            refresh(context)
        }
        return cached
    }

    /** 主动使缓存失效并通知所有读取方重取动态取色。 */
    fun invalidate() {
        resolved = false
        revision++
    }

    /** 立即重新查询系统动态取色，表盘/壁纸或偏好变更后实时生效，无需杀进程。 */
    fun refresh(context: Context): Color {
        val next = monetAccentOrFallback(platformDynamicAccent(context.applicationContext))
        val changed = next != cached || !resolved
        synchronized(this) {
            cached = next
            resolved = true
        }
        if (changed) revision++
        return next
    }
}
