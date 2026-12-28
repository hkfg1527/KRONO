package com.example.myapplication.presentation.ui.settings

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * M3E Monet 富视觉与单胶囊变形的可执行规格（Phase RED）。
 *
 * 覆盖四项约束：
 * a) 变形标题底色与描边在落定后（p=1）仍保持可见轮廓，禁止透明消失（#00000000）；
 * b) 单胶囊收窄数学：宽度从全宽平滑收窄至贴合文本、高度 56dp -> 36dp、标题在收窄盒内平滑居中（无双文本叠层）；
 * c) 8/8 分区全部映射为互不相同的非默认图标与 Monet 色调角色（PRIMARY/SECONDARY/TERTIARY）；
 * d) SettingsHost.kt 使用 WearMaterialTheme 包裹设置页。
 */
class SettingsM3EMonetRichUiTest {

    // ---- a) 标题容器与描边可见性 ----

    @Test
    fun headerContainerAndBorderRemainVisibleAtRest() {
        val bgAtStart = SettingsHeaderMorphMath.containerAlpha(0f)
        val bgAtTop = SettingsHeaderMorphMath.containerAlpha(1f)
        val bgOvershoot = SettingsHeaderMorphMath.containerAlpha(1.2f)
        assertTrue("起点底色透明度应 >= 0.70f，实得 $bgAtStart", bgAtStart >= 0.70f)
        assertTrue("落定后（p=1）底色透明度必须 >= 0.70f，禁止隐形，实得 $bgAtTop", bgAtTop >= 0.70f)
        assertTrue("过冲帧底色透明度仍须 >= 0.70f，实得 $bgOvershoot", bgOvershoot >= 0.70f)

        val borderAtStart = SettingsHeaderMorphMath.borderAlpha(0f)
        val borderAtTop = SettingsHeaderMorphMath.borderAlpha(1f)
        val borderMid = SettingsHeaderMorphMath.borderAlpha(0.5f)
        assertTrue("起点描边透明度必须有限且在 [0,1]，实得 $borderAtStart", borderAtStart.isFinite() && borderAtStart in 0f..1f)
        assertTrue("落定后（p=1）描边透明度必须 >= 0.65f，禁止透明消失，实得 $borderAtTop", borderAtTop >= 0.65f)
        assertTrue("中间帧描边透明度应在 [0,1]，实得 $borderMid", borderMid.isFinite() && borderMid in 0f..1f)
    }

    // ---- b) 单胶囊收窄变形数学 ----

    @Test
    fun pillBoxWidthSmoothlyShrinksFromFullWidthToWrappedTextWidth() {
        val fullWidth = 280f
        val wrappedWidth = 110f

        assertEquals("p=0 必须等于全宽", fullWidth, PillHeaderMorphMath.boxWidthPx(fullWidth, wrappedWidth, 0f), 1e-3f)
        assertEquals("p=1 必须紧贴文字宽度", wrappedWidth, PillHeaderMorphMath.boxWidthPx(fullWidth, wrappedWidth, 1f), 1e-3f)
        assertEquals("p=0.5 应平滑插值", 195f, PillHeaderMorphMath.boxWidthPx(fullWidth, wrappedWidth, 0.5f), 1e-3f)
        assertEquals("过冲不应把胶囊压窄到小于文字包宽", wrappedWidth, PillHeaderMorphMath.boxWidthPx(fullWidth, wrappedWidth, 1.15f), 1e-3f)

        var prev = fullWidth
        var p = 0f
        while (p <= 1f) {
            val w = PillHeaderMorphMath.boxWidthPx(fullWidth, wrappedWidth, p)
            assertTrue("p=$p 宽度必须有限且在 [$wrappedWidth, $fullWidth]，实得 $w", w.isFinite() && w in wrappedWidth..fullWidth)
            assertTrue("p=$p 宽度必须单调不增（$prev -> $w）", w <= prev + 1e-3f)
            prev = w
            p += 0.05f
        }
    }

    @Test
    fun pillBoxWidthHandlesDegenerateAndWideTextBoundaries() {
        assertEquals("文本包宽超出容器时不得撑破全宽", 200f, PillHeaderMorphMath.boxWidthPx(200f, 240f, 1f), 1e-3f)
        assertEquals("非正全宽退回 0", 0f, PillHeaderMorphMath.boxWidthPx(0f, 80f, 0.5f), 1e-3f)
        assertEquals("NaN 输入退回 0", 0f, PillHeaderMorphMath.boxWidthPx(Float.NaN, 80f, 0.5f), 1e-3f)
    }

    @Test
    fun pillBoxHeightShrinksFrom56DpTo36Dp() {
        assertEquals("p=0 高度必须为 56dp", 56f, PillHeaderMorphMath.boxHeightDp(0f), 1e-3f)
        assertEquals("p=0.5 高度必须为 46dp", 46f, PillHeaderMorphMath.boxHeightDp(0.5f), 1e-3f)
        assertEquals("p=1 高度必须为 36dp", 36f, PillHeaderMorphMath.boxHeightDp(1f), 1e-3f)
        assertEquals("p<0 夹在 56dp", 56f, PillHeaderMorphMath.boxHeightDp(-0.2f), 1e-3f)
        assertEquals("过冲 p>1 夹在 36dp", 36f, PillHeaderMorphMath.boxHeightDp(1.2f), 1e-3f)
    }

    @Test
    fun pillTitleOffsetCentersSmoothlyInsideShrinkingBox() {
        assertEquals("p=0 标题贴左对齐", 0f, PillHeaderMorphMath.titleOffsetX(280f, 80f, 0f), 1e-3f)
        assertEquals("p=1 标题在收窄盒内精确居中", 20f, PillHeaderMorphMath.titleOffsetX(120f, 80f, 1f), 1e-3f)
        assertEquals("p=0.5 标题居中偏移平滑推进", 25f, PillHeaderMorphMath.titleOffsetX(180f, 80f, 0.5f), 1e-3f)
        assertEquals("文本占满盒宽时偏移恒为 0", 0f, PillHeaderMorphMath.titleOffsetX(120f, 120f, 1f), 1e-3f)
        assertEquals("非法容器宽退回 0", 0f, PillHeaderMorphMath.titleOffsetX(0f, 80f, 1f), 1e-3f)
    }

    // ---- c) 12/12 分区图标与 Monet 色调角色映射 ----

    @Test
    fun allNineSectionsMapToDistinctNonDefaultIconsAndMonetRoles() {
        val sections = SettingsSectionId.entries
        assertEquals("应包含全部 12 个设置分区", 12, sections.size)

        val specs = sections.map { it to sectionVisualSpec(it) }
        val tonalRoles = setOf(
            MonetTonalRole.PRIMARY,
            MonetTonalRole.SECONDARY,
            MonetTonalRole.TERTIARY,
        )

        specs.forEach { (id, spec) ->
            assertNotEquals("分区 $id 不能使用默认图标", SectionIcon.DEFAULT, spec.icon)
            assertTrue(
                "分区 $id 必须映射到 PRIMARY/SECONDARY/TERTIARY，实得 ${spec.tonalRole}",
                spec.tonalRole in tonalRoles,
            )
        }

        val distinctIcons = specs.map { it.second.icon }.distinct()
        assertEquals("9 个分区的图标必须互不相同", sections.size, distinctIcons.size)

        val usedRoles = specs.map { it.second.tonalRole }.toSet()
        assertEquals("PRIMARY/SECONDARY/TERTIARY 三种角色均须被使用", tonalRoles, usedRoles)
    }

    // ---- d) SettingsHost 主题包裹 ----

    @Test
    fun settingsHostWrapsScreensInWearMaterialTheme() {
        val hostFile = listOf(
            File("src/main/java/com/example/myapplication/presentation/ui/settings/SettingsHost.kt"),
            File("wear/src/main/java/com/example/myapplication/presentation/ui/settings/SettingsHost.kt"),
        ).firstOrNull { it.isFile }
        assertNotNull("找不到 SettingsHost.kt", hostFile)

        val codeWithoutComments = hostFile!!.readLines()
            .map { it.trim() }
            .filterNot { it.startsWith("//") || it.startsWith("*") || it.startsWith("/*") }
            .joinToString("\n")

        assertTrue(
            "SettingsHost.kt 必须用 WearMaterialTheme 包裹设置页",
            Regex("""WearMaterialTheme\s*[({]""").containsMatchIn(codeWithoutComments),
        )
    }
}
