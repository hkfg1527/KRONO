package com.example.myapplication.presentation.ui

import com.example.myapplication.readProjectFile
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * M2.5 缺陷修复的源码守护（仓库既有守护风格）。
 *
 * 缺陷 A：左翼点击 = 打开键盘对话框，不再折叠翼膀。对话框打开期间 ChatScreen 会
 * 卸载底栏（`if (!state.draft.isOpen)`），关闭后重挂载 —— 展开状态必须经
 * rememberSaveable 还原、翼进度以还原值初始化，翼才能"保持展开"回原位。
 * 旧实现（翼点击先坍缩再开对话框）在这三条断言上全是红的。
 *
 * 缺陷 B：卡片尺寸必须来自官方比例（WingDialogCardMetrics），不许退回自包裹旧尺寸。
 */
class BottomWingDraftRemountGuardTest {

    @Test
    fun theLeftWingOpensTheKeyboardDialogWithoutCollapsingTheWings() {
        val leftWing = leftWingSection(cleanCode(BottomPath))
        assertTrue(
            "左翼必须还在调用 onLeftKeyboardClick() 打开键盘对话框",
            leftWing.contains("onLeftKeyboardClick()")
        )
        assertFalse(
            "缺陷 A：左翼点击不许折叠翼膀 —— 对话框关闭重挂载后翼才能回原位（主键的坍缩行为不动）",
            leftWing.contains("launchWingMotion(false)")
        )
        assertFalse(
            "缺陷 A：左翼点击不许把展开状态写回 false",
            leftWing.contains("isSplitExpanded = false")
        )
    }

    @Test
    fun theRightWingOpensTheDrawerWithoutCollapsingTheWings() {
        // 与左翼同一条规矩：抽屉是整屏浮层，关掉后翼必须还在原展开位。
        // 旧实现在右翼点击里先 isSplitExpanded = false 再开抽屉 —— 这条断言对它是红的。
        val rightWing = rightWingSection(cleanCode(BottomPath))
        assertTrue(
            "右翼必须还在调用 onRightActionClick() 打开会话抽屉",
            rightWing.contains("onRightActionClick()")
        )
        assertFalse(
            "右翼点击不许折叠翼膀",
            rightWing.contains("launchWingMotion(false)")
        )
        assertFalse(
            "右翼点击不许把展开状态写回 false",
            rightWing.contains("isSplitExpanded = false")
        )
    }

    @Test
    fun wingExpansionSurvivesTheDraftUnmountAndRemount() {
        val code = cleanCode(BottomPath)
        assertTrue(
            "翼展开状态必须 rememberSaveable：draft.isOpen 卸载本块后，对话框关闭重挂载要还原展开",
            code.contains("var isSplitExpanded by rememberSaveable")
        )
        assertTrue(
            "两条翼进度必须用还原后的展开状态初始化，重挂载首帧翼就位（不播入场动画）",
            code.contains("Animatable(if (isSplitExpanded) 1f else 0f)")
        )
    }

    @Test
    fun theScreenHoldsTheBlockStateAcrossTheDraftUnmount() {
        // 光有 rememberSaveable 不够：本块离开组合时值就失效了（provider 被注销），
        // 必须有上层 SaveableStateHolder 在卸载时接住、重挂载时还原。少了这条，缺陷 A 会复发。
        val chat = cleanCode(ChatPath)
        assertTrue(
            "ChatScreen 必须持有 rememberSaveableStateHolder()：寄存底栏跨卸载的可保存状态",
            chat.contains("rememberSaveableStateHolder()")
        )
        assertTrue(
            "底栏必须以固定键包进 SaveableStateProvider：卸载存、重挂载还原两翼展开态",
            chat.contains("SaveableStateProvider(BottomBlockStateKey)")
        )
        assertTrue(
            "寄存键必须是常量，不许在调用处拼字符串",
            chat.contains("private const val BottomBlockStateKey")
        )
    }

    @Test
    fun theDialogCardTakesItsSizeFromTheOfficialRatioMetrics() {
        val dialog = cleanCode(DialogPath)
        assertTrue(
            "卡片尺寸必须来自 WingDialogCardMetrics.safeCardSizeDp（保留官方比例并内接圆屏安全圆）",
            dialog.contains("WingDialogCardMetrics.safeCardSizeDp")
        )
        assertTrue(
            "卡片初始 rect 必须来自 WingDialogCardMetrics.safeCardRectDp",
            dialog.contains("WingDialogCardMetrics.safeCardRectDp")
        )
        // 旧断言是「输入行最小行高必须走 48dp 硬约束令牌」。那条 48dp 封顶正是把 37.6dp 空白
        // 堆在卡片中间的根因（192dp 卡实测），已随布局契约改为「输入框吃满卡内剩余高度」而移除；
        // 新契约由 MultimodalDialogLayoutPolicyTest 钉住。这里改为守护它不许回来。
        assertFalse(
            "输入行高度不许再被 48dp 令牌封顶（否则卡片中间又会堆出空白）",
            dialog.contains("WingDialogCardMetrics.MinInputRowHeightDp")
        )
    }

    /** 左翼代码段：键盘资源名到会话抽屉资源名之间，恰好只覆盖左翼。 */
    private fun leftWingSection(source: String): String {
        val start = source.indexOf("ui_bottom_open_keyboard")
        val end = source.indexOf("ui_bottom_open_sessions")
        assertTrue("左翼代码段定位失败（键盘/会话资源名缺失）", start >= 0 && end > start)
        return source.substring(start, end)
    }

    /** 右翼代码段：会话抽屉资源名到主键形状求值之前，恰好只覆盖右翼。 */
    private fun rightWingSection(source: String): String {
        val start = source.indexOf("ui_bottom_open_sessions")
        // 锚点随"收展进度改绘制期读取"从 val collapseProgressRaw（已删除的组合期连续量）
        // 换成 val wingsMustRetract：仍在右翼之后、主键手势之前；它下面的 LaunchedEffect
        // 本就会写 isSplitExpanded = false（收起判定），必须留在段外，段界才与旧锚点一致。
        val end = source.indexOf("val wingsMustRetract")
        assertTrue("右翼代码段定位失败（会话资源名/主键坍缩求值缺失）", start >= 0 && end > start)
        return source.substring(start, end)
    }

    /** 去注释：守护断言不许被实现注释里的字面量骗绿。 */
    private fun cleanCode(path: String): String =
        readProjectFile(path)
            .replace(Regex("/\\*[\\s\\S]*?\\*/"), " ")
            .replace(Regex("//[^\\n]*"), " ")

    private companion object {
        const val BottomPath =
            "src/main/java/com/example/myapplication/presentation/ui/BottomInteractiveBlock.kt"
        const val DialogPath =
            "src/main/java/com/example/myapplication/presentation/ui/chat/TextInputDialog.kt"
        const val ChatPath =
            "src/main/java/com/example/myapplication/presentation/ui/chat/ChatScreen.kt"
    }
}
