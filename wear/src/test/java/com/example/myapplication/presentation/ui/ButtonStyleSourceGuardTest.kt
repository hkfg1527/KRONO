package com.example.myapplication.presentation.ui

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「按钮配色只有官方默认一套」的源码层守护。
 *
 * 为什么要有这条：文字输入卡曾经自建了一套 MultimodalDialogButtonColors 叠色
 * （禁用态 primaryDim + 强调色@0.65 描边、取消键 primaryContainer + 强调色@0.65 描边），
 * 理由写在 KDoc 里听着都成立，但它等于在官方色板之外另立了一套"禁用/次要"语义 ——
 * 官方 1.7.1 的禁用槽位是 OnSurface@0.12 / @0.38（javap ButtonDefaults.DisabledContainerAlpha 实证），
 * 自叠出来的 0.5 / 0.65 是第 15、第 16 个数值。这类东西编译期不报错，只有下一张真机截图会把它当设计稿。
 *
 * 所以把判据从"某个调色函数的输出"换成"源码里根本不许出现第二个按钮色源"：
 * 1. ui/ 下（主题目录除外）不许手写 ButtonDefaults.*ButtonColors(带参数) / outlinedButtonBorder(带参数)；
 * 2. 每颗按钮的 colors = 只允许三种形态：官方无参默认、主题的唯一危险档、主题的分段选择档；
 * 3. 自建叠色对象必须已退场，且危险档确实只存在于主题里；
 * 4. 零引用的卡片/行原语必须已删（死代码会被人当成"还能用"的选项）。
 */
class ButtonStyleSourceGuardTest {

    @Test
    fun nobodyHandBuildsButtonColorsOutsideTheTheme() {
        val offenders = uiSources().flatMap { file ->
            val text = stripComments(file.readText())
            (HandWrittenButtonColors.findAll(text) + HandWrittenBorder.findAll(text))
                .map { file.name + ": " + it.value.trim().replace(Whitespace, " ") }
                .toList()
        }
        assertEquals(
            "ui/ 下不许手写按钮配色（禁用/次要档一律吃官方默认槽位；危险档只有主题里那一份）：",
            emptyList<String>(),
            offenders,
        )
    }

    @Test
    fun everyButtonColorsArgumentIsEitherTheOfficialDefaultOrAThemeTier() {
        val offenders = uiSources().flatMap { file ->
            val text = stripComments(file.readText())
            ButtonCall.findAll(text).flatMap { call ->
                val body = balancedArguments(text, call.range.last)
                ColorsArgument.findAll(body).mapNotNull { match ->
                    val value = match.groupValues[1].trim().removeSuffix(",").trim()
                    val allowed = value in AllowedColorExpressions ||
                        AllowedThemeTiers.any { value.contains(it) }
                    if (allowed) null else file.name + ": " + match.value.trim().replace(Whitespace, " ")
                }.toList()
            }.toList()
        }
        assertEquals(
            "每颗按钮的 colors = 只允许官方无参默认或主题里的档（" +
                AllowedThemeTiers.joinToString(" / ") + "）：",
            emptyList<String>(),
            offenders,
        )
    }

    @Test
    fun theSelfBuiltOverlayPaletteIsGoneAndTheDangerTierLivesOnlyInTheTheme() {
        val leftovers = uiSources()
            .filter { it.readText().contains("MultimodalDialogButtonColors") }
            .map { it.name }
        assertEquals(
            "自建叠色对象必须彻底退场（它的 0.5/0.65 叠法不在官方槽位上）：",
            emptyList<String>(),
            leftovers,
        )
        val theme = themeSources().map { it.readText() }.joinToString("\n")
        AllowedThemeTiers.forEach { tier ->
            assertTrue(
                "主题里必须提供 " + tier + " —— 否则上面两段的『全仓唯一』无处落脚",
                theme.contains("fun " + tier.removeSuffix("(")),
            )
        }
    }

    @Test
    fun theMainInputCardOnlyUsesTheTwoOfficialActionTiers() {
        // 依据（wear-compose-material3 1.7.1 字节码）：FilledTonalButtonTokens.ContainerColor = SurfaceContainer，
        // 而文字输入卡的主卡底色也正是 surfaceContainer —— 两层同色，键面在屏幕上根本不存在
        // （真机取色实测：卡片 rgb(47,50,34) 与「选图」键面 rgb(47,50,34) 完全一致）。
        // 所以主卡里只允许两档：主操作 = Button(primary)，次操作 = OutlinedButton(透明 + 描边)。
        // 附件选择面板的底色是 surfaceContainerHigh，tonal 在那里才有可见键面，允许保留。
        // import 行不算调用点（素材面板要用 tonal，import 留着是正常的），所以先把 import 去掉再切窗口。
        val text = stripComments(readUiFile("chat/TextInputDialog.kt"))
            .lines()
            .filterNot { it.trimStart().startsWith("import ") }
            .joinToString("\n")
        val mainCard = text.substringBefore("MultimodalInputTestTags.PICKER_SHEET")
        assertEquals(
            "主卡（surfaceContainer）里不许用 FilledTonalButton —— 官方 tonal 容器与卡片同色，键面会消失：",
            false,
            mainCard.contains("FilledTonalButton"),
        )
        assertTrue(
            "主卡的次要动作必须走 OutlinedButton（透明 + 描边）",
            mainCard.contains("OutlinedButton("),
        )
    }

    @Test
    fun theCrescentBackKeyKeepsItsFilledTier() {
        // 2026-12-12 真机反馈：设置列表的月牙返回键"变成细线了"。
        // 根因是 9492655 把它从 EdgeButton 的官方默认（实心 primary）换成了
        // outlinedButtonColors() + outlinedButtonBorder()：透明容器 + 1dp 描边，在 192dp 圆屏下
        // 整颗键只剩一弯细弧，跟滚动指示器难以区分。
        // 判据：这颗键必须吃官方无参默认（实心档），不许出现描边容器。
        val text = stripComments(readUiFile("settings/SettingsLayout.kt"))
        val start = text.indexOf("fun SettingsEdgeBackButton")
        assertTrue("SettingsLayout.kt 里找不到 SettingsEdgeBackButton", start >= 0)
        val window = text.substring(start, minOf(text.length, start + 1200))
        assertTrue(
            "月牙返回键必须吃官方无参默认（实心 primary 档）：",
            window.contains("ButtonDefaults.buttonColors()"),
        )
        assertEquals(
            "月牙返回键不许再换成描边档（透明容器 + 细描边 = 一弯细线）：",
            false,
            window.contains("outlinedButtonColors(") || window.contains("outlinedButtonBorder("),
        )
    }

    @Test
    fun nobodyExplicitlyOptsIntoTheOutlinedColorTier() {
        // OutlinedButton 本身允许（透明容器 + outline 描边是官方默认），禁的是**显式**去写
        // ButtonDefaults.outlinedButtonColors()：唯一这样写过的是月牙返回键，真机判定为「细线」后已撤回。
        val offenders = uiSources()
            .filter { it.readText().contains("outlinedButtonColors(") }
            .map { it.name }
        assertEquals(
            "不许再显式指定 outlined 色源（官方默认已经够用；要写先说明为什么默认档不够）：",
            emptyList<String>(),
            offenders,
        )
    }

    @Test
    fun theZeroReferenceCardAndRowPrimitivesAreDeleted() {
        val components = stripComments(readUiFile("components/WearComponents.kt"))
        assertEquals("WearCard 全仓零引用，必须删掉（死代码会被人当成还能用的选项）", false, components.contains("fun WearCard("))
        assertEquals("WearRow 全仓零引用，必须删掉", false, components.contains("fun WearRow("))
        assertEquals("WearChevron 只服务 WearRow，随之删除", false, components.contains("WearChevron"))
    }

    // ------------------------------------------------------------------ 源码扫描

    /** ui/ 主源码（主题目录除外：主题是配色的唯一落点，本来就该在那里定义 ButtonColors）。 */
    private fun uiSources(): List<File> = uiRoot()
        .walkTopDown()
        .filter { it.isFile && it.extension == "kt" }
        .filterNot { it.parentFile.name == "theme" }
        .toList()

    private fun themeSources(): List<File> = File(uiRoot(), "theme")
        .walkTopDown()
        .filter { it.isFile && it.extension == "kt" }
        .toList()

    /** 从开括号扫到配对的闭括号：只看这一颗按钮自己的实参，别把外面的 Card/画刷 colors 算进来。 */
    private fun balancedArguments(text: String, openParenIndex: Int): String {
        var depth = 0
        for (i in openParenIndex until text.length) {
            when (text[i]) {
                '(' -> depth++
                ')' -> {
                    depth--
                    if (depth == 0) return text.substring(openParenIndex, i + 1)
                }
            }
        }
        return text.substring(openParenIndex)
    }

    private fun stripComments(text: String): String =
        text.replace(BlockComment, " ").replace(LineComment, " ")

    private fun readUiFile(relative: String): String {
        val candidates = listOf(File(uiRoot(), relative), File("wear", uiRoot().path + "/" + relative))
        return (candidates.firstOrNull { it.exists() }
            ?: error("找不到 " + relative + "（cwd=" + File(".").absolutePath + "）")).readText()
    }

    private fun uiRoot(): File =
        listOf(
            File("src/main/java/com/example/myapplication/presentation/ui"),
            File("wear/src/main/java/com/example/myapplication/presentation/ui"),
        ).firstOrNull { it.exists() }
            ?: error("找不到 ui 主源码目录（cwd=" + File(".").absolutePath + "）")

    private companion object {
        /**
         * 唯一放行的写法：官方无参默认（与"不传 colors"逐像素等价）。
         *
         * outlinedButtonColors() 曾经放行过一次（月牙返回键，理由是"导航不穿实心"），2026-12-12
         * 真机把它判成「变成细线」—— 透明容器 + 1dp 描边在圆屏上只剩一弯细弧。键收回去吃默认之后
         * 全仓再无显式 outlined 色源，这条允许也一并撤掉：再有人要写，必须先说清为什么官方档不够。
         */
        val AllowedColorExpressions = setOf(
            "ButtonDefaults.buttonColors()",
        )

        /** 主题里的三个档：危险按钮 / 分段选择 / 危险卡片。 */
        val AllowedThemeTiers = listOf(
            "dangerButtonColors()",
            "segmentButtonColors(",
            "dangerCardColors(",
        )

        val Whitespace = Regex("\\s+")
        val BlockComment = Regex("/\\*[\\s\\S]*?\\*/")
        val LineComment = Regex("//[^\\n]*")

        /** 带参数的手写 ButtonColors（无参调用是官方默认，不匹配）。 */
        val HandWrittenButtonColors = Regex("ButtonDefaults\\.\\w*[Bb]uttonColors\\(\\s*[^)\\s]")

        /**
         * 带参数的手写描边。
         *
         * 全仓已没有任何 `outlinedButtonBorder(...)` 调用（月牙返回键撤回实心档后，连 `enabled = …`
         * 这一种也没了）。规则照旧：一旦冒出来并且传了 borderColor / disabledBorderColor / borderWidth，
         * 就是在自叠描边色 —— 那套 0.65 叠法必须退场。
         */
        val HandWrittenBorder = Regex("outlinedButtonBorder\\(\\s*(?!enabled\\s*=)[^)\\s]")

        /** 按钮家族（Button 前面带前缀的变体不会被误伤：\\b 卡在词边界上）。 */
        val ButtonCall = Regex("\\b(?:Button|OutlinedButton|FilledTonalButton|ChildButton|EdgeButton)\\(")

        /** 捕获 `colors = <表达式到行尾>`。 */
        val ColorsArgument = Regex("colors\\s*=\\s*([^\\n]*)")
    }
}