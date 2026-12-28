package com.example.myapplication.presentation.ui.metrics

import com.example.myapplication.readProjectFile
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「屏幕尺寸只有一个真源」的源码守护。
 *
 * 光有 ScreenMetrics 这个类不算数 —— 只要还有人在自己那儿读 LocalConfiguration.screenWidthDp，
 * 双真源就立刻回来了，而且编译一样通过、真机一样只差几 dp 看不出来。所以这里直接在源码里钉死：
 * 除 metrics 包自己之外，任何文件都不许再读屏幕宽高。
 *
 * 三类违规：
 * 1. 直接读窗口/配置的屏幕尺寸（第一个用例，改造前是 9 个文件，改造后必须归零）；
 * 2. 从 LocalConfiguration 里读任何东西却没进白名单（第二个用例，白名单每条都带理由）；
 * 3. 该消费真源的文件里根本不出现 ScreenMetrics（第三个用例，防止"改了 import 却没真接上"）。
 */
class ScreenMetricsSourceGuardTest {

    /** 改造前直读屏幕尺寸的文件，改造后必须全部消失。 */
    @Test
    fun onlyTheMetricsProviderReadsTheScreenSize() {
        val violations = mainSources()
            .filterNot { moduleRelative(it).startsWith("metrics/") }
            .mapNotNull { file ->
                val hits = screenSizeRead.findAll(stripComments(file.readText())).count()
                if (hits == 0) null else moduleRelative(file) to hits
            }
            .toMap()
        assertEquals(
            "屏幕尺寸只允许 metrics/ScreenMetricsProvider.kt 读；其他文件请改用 rememberScreenMetrics()/ScreenMetrics。" +
                "下面每多一个文件，就是一处会和真源漂移的私有口径。",
            emptyMap<String, Int>(),
            violations,
        )
    }

    /**
     * LocalConfiguration 的**显式白名单**：只允许出现在下面这些文件里，一条一条都写着为什么。
     *
     * 这条与上一个用例互补：上一个按"读尺寸的写法"抓（screenWidthDp / screenHeightDp / containerSize），
     * 这一个按"谁 import 了 LocalConfiguration"抓。尺寸读取由第一个用例单独封锁；
     * 这里也允许明确列出的 locale-only 读取，避免把本地化误判成屏幕尺寸真源。
     */
    @Test
    fun localConfigurationIsOnlyReadWhereTheAllowlistSaysSo() {
        val actual = mainSources()
            .filter { stripComments(it.readText()).contains("LocalConfiguration") }
            .map { moduleRelative(it) }
            .sorted()
        assertEquals(
            "LocalConfiguration 的白名单必须显式列出屏幕尺寸真源、主题缓存键和 locale-only 读取。",
            AllowlistedLocalConfigurationReaders,
            actual,
        )
    }

    /** 上面那份清单之外，还要保证这些文件真的接上了真源，而不是留着旧口径。 */
    @Test
    fun everyConsumerFileConsumesTheSingleSource() {
        val missing = Consumers.filter { path ->
            val code = stripComments(readProjectFile(ComponentRoot + path))
            !code.contains("ScreenMetrics")
        }
        assertEquals(
            "这些文件必须从 ScreenMetrics / rememberScreenMetrics 取屏幕尺寸派生值，不许再各读各的配置",
            emptyList<String>(),
            missing,
        )
    }

    /** 密度不是断点：算 dp↔px 可以用 LocalDensity，但它不许参与档位判定。 */
    @Test
    fun densityNeverDecidesATier() {
        val offenders = mainSources()
            .filterNot { moduleRelative(it).startsWith("metrics/") }
            .filter { file ->
                val code = stripComments(file.readText())
                tierOnDensity.containsMatchIn(code)
            }
            .map { moduleRelative(it) }
        assertEquals(
            "档位判定只许用 dp（ScreenMetrics），不许拿 density 当断点",
            emptyList<String>(),
            offenders,
        )
    }

    private fun stripComments(source: String): String = source
        .replace(Regex("/\\*[\\s\\S]*?\\*/"), " ")
        .replace(Regex("//[^\\n]*"), " ")

    private fun mainSources(): List<File> {
        val root = listOf(File(MainJavaRoot), File("wear", MainJavaRoot))
            .firstOrNull { it.isDirectory }
            ?: error("找不到主源码目录 " + MainJavaRoot + "（cwd=" + File(".").absolutePath + "）")
        return root.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
    }

    private fun moduleRelative(file: File): String = file.path
        .replace('\\', '/')
        .substringAfter("presentation/ui/")

    private companion object {
        const val MainJavaRoot = "src/main/java"
        const val ComponentRoot = "src/main/java/com/example/myapplication/presentation/ui/"

        /**
         * 直读屏幕尺寸的写法：**任何接收者**上的 .screenWidthDp / .screenHeightDp，以及窗口容器尺寸。
         *
         * 早先按接收者名字枚举（configuration|cfg|config），换个变量名就能绕过；这里一刀切，
         * 只认属性名。函数参数（screenWidthDp: Float）和小写局部量没有前导点，不会误伤。
         */
        val screenSizeRead = Regex(
            "\\.screen(?:Width|Height)Dp\\b" +
                "|\\bLocalWindowInfo\\.current\\.containerSize\\b"
        )

        /** 把 density 当断点用的写法（改造清单里一处都不该有）。 */
        val tierOnDensity = Regex("\\bdensity\\s*(?:>=|<=|>|<)\\s*[0-9]")

        /**
         * LocalConfiguration 白名单（相对 presentation/ui/）。每一条都必须回答"为什么它不是第二条真源"：
         *
         * - metrics/ScreenMetricsProvider.kt：迁移后**唯一**读屏幕宽高的地方，整个改造的目的地；
         * - theme/WearMaterialTheme.kt：只把 configuration 当作 remember 的 **key**（动态取色 / M3 配色随配置
         *   变化重算），从不读 screenWidthDp / screenHeightDp —— 它拿不到任何尺寸口径，所以不构成第二真源。
         *   真要动它得连带 M3 动态配色的缓存键，超出本次"屏幕尺寸单真源"的范围。
         * - settings/CurrentCapabilitiesPage.kt、settings/M3EDetailPages.kt、settings/RemindersPage.kt、
         *   settings/ToolRulesPage.kt：只读取 configuration.locales 选择本地化文案；尺寸读取仍由上一个
         *   用例约束为只能发生在 metrics/ScreenMetricsProvider.kt。
         */
        val AllowlistedLocalConfigurationReaders = listOf(
            "metrics/ScreenMetricsProvider.kt",
            "settings/CurrentCapabilitiesPage.kt",
            "settings/M3EDetailPages.kt",
            "settings/RemindersPage.kt",
            "settings/ToolRulesPage.kt",
            "theme/WearMaterialTheme.kt",
        )

        /** 必须消费真源的文件（相对 presentation/ui/）。 */
        val Consumers = listOf(
            "BottomBarBaseline.kt",
            "BottomInteractiveBlock.kt",
            "SessionDrawer.kt",
            "OnboardingScreen.kt",
            "VoxelMatrixEffect.kt",
            "scroll/SilkyScroll.kt",
            "chat/ApprovalOverlay.kt",
            "chat/ConversationList.kt",
            "chat/EmptyStateLayout.kt",
            "chat/TextInputDialog.kt",
            "chat/WingContainerTransformMath.kt",
            "chat/WingDialogCardMetrics.kt",
            "settings/SettingsContainerTransform.kt",
            "settings/SettingsLayout.kt",
            "settings/SettingsType.kt",
            "settings/TerminalSettingsScreen.kt",
        )
    }
}
