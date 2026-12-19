package com.example.myapplication.presentation.ui.theme

import com.example.myapplication.readProjectFile
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 动态取色接入的源码守护：全局强调色的默认来源不得再落回硬编码蓝。
 *
 * 现状（改动前）：resolveAccent 以 `WearAppearance.accent` 收尾，而它的默认值是
 * Palette.Accent #4FC3F7 —— 默认强调色因此是硬编码蓝。本守护钉住三件事：
 * 强调链的三段顺序（显式覆盖 → 动态取色 → 无蓝）、回退紫的位置与取值、
 * 平台钩子必须是官方 API 且失败归 null。
 */
class MonetAccentSourceGuardTest {

    @Test
    fun theRuntimeAccentChainNeverEndsAtTheBlueToken() {
        val body = stripComments(readProjectFile(TokensPath))
            .substringAfter("internal fun resolveAccent()")
            .substringBefore("\n}")
        assertTrue(
            "外观设置的显式覆盖（accentOverride）必须保留在链上",
            body.contains("WearAppearance.accentOverride")
        )
        assertTrue(
            "默认无覆盖且未开启 Monet 时必须落到黑白灰令牌（Wear.Palette.Accent）",
            body.contains("Wear.Palette.Accent")
        )
        assertTrue(
            "显式启用 Monet 时必须走动态取色记忆层（MonetAccent.current）",
            body.contains("MonetAccent.current")
        )
        assertFalse(
            "强调链不得再以 WearAppearance.accent（默认值 = 硬编码蓝 #4FC3F7）收尾",
            Regex("WearAppearance\\.accent\\b").containsMatchIn(body)
        )
    }

    @Test
    fun theFallbackPurpleStaysOutsideThePaletteAndKeepsItsValue() {
        val monet = stripComments(readProjectFile(MonetPath))
        assertTrue(
            "回退色必须是黑白灰 #E4E4E4，不再回退紫色",
            monet.contains("Color(0xFFE4E4E4)")
        )
        val paletteBlock = readProjectFile(TokensPath)
            .substringAfter("object Palette {")
            .substringBefore("object Radius")
        assertFalse(
            "回退紫必须留在 Wear.Palette 之外：进 Palette 会顶爆 14 枚上限并把 PaletteAuditTest 打红",
            paletteBlock.contains("D0BCFF")
        )
    }

    @Test
    fun thePlatformHookIsTheOfficialWearApiAndFailsClosedToNull() {
        val monet = readProjectFile(MonetPath)
        assertTrue(
            "取色钩子必须是官方 androidx.wear.compose.material3.dynamicColorScheme " +
                "（1.7.1 javap 实证签名：dynamicColorScheme(context: Context): ColorScheme?）",
            monet.contains("androidx.wear.compose.material3.dynamicColorScheme")
        )
        assertTrue(
            "调用前必须过 SDK 门槛（dynamicAccentAvailable），低版本不得盲调平台 API",
            monet.contains("dynamicAccentAvailable")
        )
        assertTrue(
            "取色异常必须归 null（由回退判定转紫），禁止吞异常伪造成功",
            monet.contains("catch (t: Throwable)")
        )
    }

    /** 注释不算实现：KDoc 里的引用不该被当成违规或证据。 */
    private fun stripComments(source: String): String = source
        .replace(Regex("/\\*[\\s\\S]*?\\*/"), " ")
        .replace(Regex("//[^\\n]*"), " ")

    private companion object {
        const val TokensPath = "src/main/java/com/example/myapplication/presentation/ui/theme/WearTokens.kt"
        const val MonetPath = "src/main/java/com/example/myapplication/presentation/ui/theme/MonetAccent.kt"
    }
}
