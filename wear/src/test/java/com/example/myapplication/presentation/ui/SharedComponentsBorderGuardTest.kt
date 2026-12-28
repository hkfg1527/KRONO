package com.example.myapplication.presentation.ui

import com.example.myapplication.readProjectFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 共享基础组件边框清理守护：
 * - FrostedGlassComponents.kt 与 WearComponents.kt 不得残留 Wear.Palette.Border（#32363E 发丝线）。
 * - 两个文件均不得残留硬编码 1.dp 的 Wear.Palette.Border 描边或 BorderStroke。
 * - 使用 MaterialTheme 的文件必须显式导入 Wear Material 3 的 MaterialTheme，且静态括号配平。
 */
class SharedComponentsBorderGuardTest {

    @Test
    fun sharedComponentsDoNotReferenceLegacyBorderToken() {
        TargetPaths.forEach { path ->
            val code = stripComments(readProjectFile(path))
            assertFalse(
                "$path 不得残留 Wear.Palette.Border 细灰边",
                code.contains("Wear.Palette.Border"),
            )
            assertFalse(
                "$path 不得残留硬编码 1.dp Wear.Palette.Border border/BorderStroke",
                HardcodedLegacyBorder.containsMatchIn(code),
            )
        }
    }

    @Test
    fun frostedComponentsUseTonalSurfacesAndKeepApprovalBorderScoped() {
        val code = stripComments(readProjectFile(FrostedGlassPath))
        val thought = code.substringAfter("fun ThoughtPill(").substringBefore("fun SpringColoredToolPill(")
        assertTrue(
            "ThoughtPill 必须使用 MaterialTheme.colorScheme.surfaceContainerHigh 承载折叠态与展开态",
            thought.contains("MaterialTheme.colorScheme.surfaceContainerHigh"),
        )
        assertFalse(
            "ThoughtPill 不得再保留 .border( 细描边",
            thought.contains(".border("),
        )

        val toolPill = code.substringAfter("fun SpringColoredToolPill(").substringBefore("fun SpringStreamingText(")
        assertTrue(
            "SpringColoredToolPill 展开详情必须使用 MaterialTheme.colorScheme.surfaceContainerHigh",
            toolPill.contains("MaterialTheme.colorScheme.surfaceContainerHigh"),
        )

        val agentBox = code.substringAfter("fun AgentSquareBlurBox(")
        assertTrue(
            "AgentSquareBlurBox 默认边框色不得回到 Wear.Palette.Border，应以 Color.Unspecified 回落到 primary",
            agentBox.contains("borderColor: Color = Color.Unspecified") &&
                agentBox.contains("MaterialTheme.colorScheme.primary"),
        )
        assertTrue(
            "AgentSquareBlurBox 仅在非 NONE 审批态绘制描边",
            agentBox.contains("approvalVisualState == ApprovalVisualState.NONE"),
        )
    }

    @Test
    fun wearComponentsUseTonalBannerAndTranslucentDivider() {
        val code = stripComments(readProjectFile(WearComponentsPath))
        assertFalse("WearComponents 不得残留 .border(", code.contains(".border("))

        val banner = code.substringAfter("fun WearBanner(").substringBefore("fun WearDivider(")
        assertTrue(
            "WearBanner 非危险态必须使用 MaterialTheme.colorScheme.surfaceContainerHigh",
            banner.contains("MaterialTheme.colorScheme.surfaceContainerHigh"),
        )

        val divider = code.substringAfter("fun WearDivider(")
        assertTrue(
            "WearDivider 必须使用低透明 onSurface 分隔而非 Wear.Palette.Border",
            divider.contains("MaterialTheme.colorScheme.onSurface.copy(alpha = 0.12f)"),
        )
    }

    @Test
    fun targetFilesHaveBalancedDelimitersAndRequiredMaterialThemeImport() {
        TargetPaths.forEach { path ->
            val raw = readProjectFile(path)
            val code = stripComments(raw)
            if (code.contains("MaterialTheme.")) {
                assertTrue(
                    "$path 使用了 MaterialTheme，必须导入 androidx.wear.compose.material3.MaterialTheme",
                    code.contains("import androidx.wear.compose.material3.MaterialTheme"),
                )
            }
            assertBalancedDelimiters(path, raw)
        }
    }

    private fun assertBalancedDelimiters(path: String, source: String) {
        val stack = ArrayDeque<Char>()
        val templateBraces = ArrayDeque<Pair<Int, Boolean>>()
        var i = 0
        var inLineComment = false
        var blockCommentDepth = 0
        var inString = false
        var inRawString = false
        var inChar = false

        while (i < source.length) {
            val c = source[i]
            val next = source.getOrNull(i + 1)

            when {
                inLineComment -> {
                    if (c == '\n') inLineComment = false
                }
                blockCommentDepth > 0 -> {
                    if (c == '/' && next == '*') {
                        blockCommentDepth++
                        i++
                    } else if (c == '*' && next == '/') {
                        blockCommentDepth--
                        i++
                    }
                }
                inRawString -> {
                    if (c == '"' && next == '"' && source.getOrNull(i + 2) == '"') {
                        inRawString = false
                        i += 2
                    } else if (c == '$' && next == '{') {
                        templateBraces.addLast(stack.size to true)
                        stack.addLast('{')
                        inRawString = false
                        i++
                    }
                }
                inString -> {
                    if (c == '\\') {
                        i++
                    } else if (c == '"') {
                        inString = false
                    } else if (c == '$' && next == '{') {
                        templateBraces.addLast(stack.size to false)
                        stack.addLast('{')
                        inString = false
                        i++
                    }
                }
                inChar -> {
                    if (c == '\\') {
                        i++
                    } else if (c == '\'') {
                        inChar = false
                    }
                }
                c == '/' && next == '/' -> {
                    inLineComment = true
                    i++
                }
                c == '/' && next == '*' -> {
                    blockCommentDepth = 1
                    i++
                }
                c == '"' && next == '"' && source.getOrNull(i + 2) == '"' -> {
                    inRawString = true
                    i += 2
                }
                c == '"' -> inString = true
                c == '\'' -> inChar = true
                c == '(' || c == '{' || c == '[' -> stack.addLast(c)
                c == ')' || c == '}' || c == ']' -> {
                    val expected = when (c) {
                        ')' -> '('
                        '}' -> '{'
                        else -> '['
                    }
                    assertTrue("$path 出现多余的闭分隔符 '$c' (offset=$i)", stack.isNotEmpty())
                    val actual = stack.removeLast()
                    assertEquals("$path 分隔符不匹配 (offset=$i)", expected, actual)
                    if (c == '}' && templateBraces.isNotEmpty() && stack.size == templateBraces.last().first) {
                        val wasRaw = templateBraces.removeLast().second
                        if (wasRaw) inRawString = true else inString = true
                    }
                }
            }
            i++
        }

        assertFalse("$path 存在未闭合的注释", blockCommentDepth > 0)
        assertFalse("$path 存在未闭合的字符串或字符字面量", inString || inRawString || inChar)
        assertTrue("$path 存在未闭合的分隔符: $stack", stack.isEmpty())
    }

    private fun stripComments(source: String): String = source
        .replace(Regex("""/\*[\s\S]*?\*/"""), " ")
        .replace(Regex("""//[^\n]*"""), " ")

    private companion object {
        const val FrostedGlassPath =
            "src/main/java/com/example/myapplication/presentation/ui/FrostedGlassComponents.kt"
        const val WearComponentsPath =
            "src/main/java/com/example/myapplication/presentation/ui/components/WearComponents.kt"
        val TargetPaths = listOf(FrostedGlassPath, WearComponentsPath)
        val HardcodedLegacyBorder = Regex(
            """(?:\.border|BorderStroke)\s*\(\s*1\.dp\s*,\s*Wear\.Palette\.Border\b"""
        )
    }
}
