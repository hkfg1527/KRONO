package com.example.myapplication.presentation.ui.settings

import com.example.myapplication.readProjectFile
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Keeps the accepted settings home and second-level menu surfaces isolated from
 * third-level detail-only presentation code.
 */
class SettingsSurfaceProtectionGuardTest {

    @Test
    fun settingsHomeDoesNotImportDetailOnlyPresentationPrimitives() {
        val source = clean("src/main/java/com/example/myapplication/presentation/ui/settings/M3ESettingsScreen.kt")
        assertFalse("设置主页不得直接依赖三级详情页标题组件", source.contains("M3EDetailHeader"))
        assertFalse("设置主页不得包含三级详情页展开测试标签", source.contains("M3E_MEMORY_ENTRY_"))
        assertTrue("设置主页仍由 M3E 分区页入口组成", source.contains("M3ESectionsPage("))
    }

    @Test
    fun secondLevelDrawerKeepsSharedSettingsRowsWithoutDetailPageCoupling() {
        val source = clean("src/main/java/com/example/myapplication/presentation/ui/SessionDrawer.kt")
        assertFalse("二级菜单不得直接引用三级详情页实现", source.contains("M3EDetailPages"))
        assertFalse("二级菜单不得复制三级详情页展开交互", source.contains("animateContentSize"))
        assertTrue("二级菜单使用官方 FilledTonalButton", source.contains("FilledTonalButton("))
        assertTrue("二级菜单使用官方 TitleCard", source.contains("TitleCard("))
        assertTrue("二级菜单使用官方 RadioButton", source.contains("RadioButton("))
        assertTrue("二级菜单使用官方 SwitchButton", source.contains("SwitchButton("))
    }

    @Test
    fun thirdLevelDetailsOwnTheNewDetailHeaderAndExpandableContent() {
        val source = clean("src/main/java/com/example/myapplication/presentation/ui/settings/M3EDetailPages.kt")
        assertTrue("三级详情页必须拥有统一详情标题", source.contains("M3EDetailHeader("))
        assertTrue("三级详情页必须保留按需展开能力", source.contains("animateContentSize("))
    }

    private fun clean(path: String): String =
        readProjectFile(path)
            .replace(Regex("/\\*[\\s\\S]*?\\*/"), " ")
            .replace(Regex("//[^\\n]*"), " ")
}