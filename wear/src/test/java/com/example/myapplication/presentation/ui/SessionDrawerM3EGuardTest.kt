package com.example.myapplication.presentation.ui

import com.example.myapplication.readProjectFile
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 会话抽屉 M3E 化的源码守护（M3.5）。
 *
 * 这几条编译期都不报错 —— 抽屉退回 ScalingLazyColumn 或自绘描边胶囊没人会发现，
 * 直到下一张真机截图把它们当成设计稿。所以在这里扫真实源文件钉死：
 * 容器必须走 SettingsScreenScaffold + TransformingLazyColumn 同族骨架；
 * 行必须复用设置页的行原语（不另立一套高度/形状）；
 * 模型选中态必须由共享映射纯函数（selectedChoiceIndex）算出下标后交给设置页选项行的 selected 语义。
 *
 * 本轮变更原因：抽屉原来的"官方 FilledTonalButton + 官方 RadioButton"两套控件与设置页的行语言分叉
 * （形状 24dp 对胶囊、选中态圆点对打勾、行高 42/36/44 对 56）。设计口径统一到设置页后，
 * 这三条实现细节断言换成"必须落在设置行原语上"，守护的对象从"用了哪个官方组件"变成"只有一套行"。
 */
class SessionDrawerM3EGuardTest {

    @Test
    fun drawerRidesTheM3ETransformingLazyColumn() {
        val code = drawerCode()
        assertTrue(
            "抽屉必须用 SettingsScreenScaffold + TransformingLazyColumn 同族骨架",
            code.contains("SettingsScreenScaffold("),
        )
        assertTrue(
            "列表状态必须是 TransformingLazyColumn 家族",
            code.contains("TransformingLazyColumn"),
        )
        assertFalse("ScalingLazyColumn 必须退场", code.contains("ScalingLazyColumn"))
        assertFalse(
            "手搓 rotaryScrollable 必须退场（表冠交骨架内置 silkyRotary，与设置页同一套）",
            code.contains("rotaryScrollable"),
        )
    }

    @Test
    fun modelSelectionStaysSemanticAndShared() {
        val code = drawerCode()
        assertFalse("自绘描边 ModelChip 必须退场", code.contains("ModelChip"))
        assertTrue(
            "模型选中态必须走共享映射纯函数 selectedChoiceIndex",
            code.contains("selectedChoiceIndex("),
        )
        assertTrue(
            "模型列表必须使用 Google 官方 Wear Compose Material 3 RadioButton",
            code.contains("RadioButton("),
        )
        assertFalse(
            "不许再在抽屉里逐项字符串比对选中态",
            code.contains("currentModelName == modelKey"),
        )
    }

    @Test
    fun drawerRowsOnlyUseTheSettingsRowPrimitives() {
        val code = drawerCode()
        assertTrue("入口必须使用官方 FilledTonalButton", code.contains("FilledTonalButton("))
        assertTrue("开关行必须使用官方 SwitchButton", code.contains("SwitchButton("))
        assertTrue("当前模型与会话必须使用官方 TitleCard", code.contains("TitleCard("))
        assertTrue("标题必须使用官方 ListHeader", code.contains("ListHeader("))
        assertFalse(
            "行高统一由 SettingsLayout.RowMinHeight 兜底，抽屉不得自己传 minHeightOverride",
            code.contains("minHeightOverride"),
        )
    }

    @Test
    fun modelSwitcherUsesOfficialM3EMotionAndTheSharedOptionRow() {
        val code = drawerCode()
        assertTrue(
            "抽屉必须接入 WearMaterialTheme 以获取官方 MotionScheme.expressive() 与莫奈动态色",
            code.contains("WearMaterialTheme"),
        )
        assertTrue(
            "模型列表必须使用官方 Wear M3 RadioButton",
            code.contains("RadioButton("),
        )
        assertTrue(
            "动态生成与下移让位必须使用 TransformingLazyColumn 官方 animateItem API",
            code.contains("animateItem("),
        )
        assertFalse(
            "折叠态门控是旧的自绘触发条结构，模型候选现在直接列在同一页",
            code.contains("modelsExpanded"),
        )
    }

    /** 去掉注释：KDoc 里的旧名与示例字面量不该触发守护。 */
    private fun drawerCode(): String =
        readProjectFile(DrawerPath)
            .replace(Regex("/\\*[\\s\\S]*?\\*/"), " ")
            .replace(Regex("//[^\\n]*"), " ")

    private companion object {
        const val DrawerPath =
            "src/main/java/com/example/myapplication/presentation/ui/SessionDrawer.kt"
    }
}
