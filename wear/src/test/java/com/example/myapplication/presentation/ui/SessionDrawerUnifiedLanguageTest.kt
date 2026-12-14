package com.example.myapplication.presentation.ui

import com.example.myapplication.R
import com.example.myapplication.agent.ReasoningEffort
import com.example.myapplication.agent.SandboxLevel
import com.example.myapplication.agent.ToolApprovalPolicy
import com.example.myapplication.readProjectFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「抽屉 UI 统一到设置页那一套」的可执行规格（源码守护 + 纯函数）。
 *
 * 为什么需要这层守护：抽屉曾经同时存在 5 套行语言（手写胶囊卡 / FilledTonalButton / 设置行原语 /
 * 官方 RadioButton / 官方开关），形状 2 种、高度 6 档、字号 7 档、内边距 4 套。编译期一条都不会报错，
 * 只有下一张真机截图会把这堆自造档位当成设计稿。所以这里直接扫真实源文件，把"只许有一行人"钉死。
 */
class SessionDrawerUnifiedLanguageTest {

    // ------------------------------------------------------------ A. 唯一行语言

    @Test
    fun drawerRowsComeOnlyFromTheSettingsRowPrimitives() {
        val code = drawerCode()
        assertTrue("入口/会话/值循环行必须是设置页导航行 SettingsNavRow", code.contains("SettingsNavRow("))
        assertTrue("开关行必须是设置页开关行 SettingsToggleRow", code.contains("SettingsToggleRow("))
        assertTrue("hero（当前模型）必须是设置页信息行 SettingsInfoRow", code.contains("SettingsInfoRow("))
        assertTrue("模型候选必须由设置页选项行发射器生成", code.contains("choiceRows("))
        assertTrue("命中下标必须来自共享纯函数", code.contains("selectedChoiceIndex("))
        assertFalse("手写 M3 导航卡必须退场", code.contains("M3DrawerNavCard"))
        assertFalse("手写 hero 卡必须退场", code.contains("M3ModelHeroCard"))
        assertFalse("抽屉里不许再出现自绘按钮卡", code.contains("FilledTonalButton("))
        assertFalse("官方 RadioButton 单选行必须换成设置页选项行（选中打勾）", code.contains("useRadioButton = true"))
        assertFalse("行高只许由设置页行原语自己兜，抽屉不得传 minHeightOverride", code.contains("minHeightOverride"))
    }

    @Test
    fun modelRowsLandOnTheSameOptionRowTheSettingsPageUses() {
        val emitter = readProjectFile(ChoiceSelectionPath)
        assertTrue(
            "choiceRows 的非单选分支必须落到设置页选项行（同一个动作不许可两套形状）",
            emitter.contains("SettingsOptionRow("),
        )
    }

    // -------------------------------------------------- B. 字号/高度只认唯一真源

    @Test
    fun noSelfInventedSizeTierSurvivesInTheDrawer() {
        val forbidden = Regex("(?:^|[^0-9.])(?:42|40|36)\\.dp|(?:^|[^0-9.])(?:11|20)\\.sp")
        val hits = forbidden.findAll(drawerCode()).map { it.value.trim() }.toList()
        assertEquals(
            "抽屉里不许再出现 42dp/40dp/36dp/11sp/20sp 这些自造档位（行高 56dp、字号只走 SettingsType）：" + hits,
            emptyList<String>(),
            hits,
        )
        assertTrue(
            "根页标题必须就是设置页的分区标题 SettingsGroupLabel（抽屉不再自带标题字号）",
            drawerCode().contains("SettingsGroupLabel("),
        )
        assertTrue(
            "子页标题必须用设置页标题条 SettingsHeaderRow",
            drawerCode().contains("SettingsHeaderRow("),
        )
        assertFalse(
            "抽屉不许再自带标题字号（标题带已退场）",
            drawerCode().contains("SessionDrawerHeader."),
        )
    }

    // ------------------------------------------------- 整页菜单：顶部标题带退场

    @Test
    fun theTopTitleBandIsGoneAndTheMenuIsOneWholeList() {
        val code = drawerCode()
        assertFalse("顶部标题带（遮罩/衬底）必须退场", code.contains("SessionDrawerHeaderRow"))
        assertFalse("标题带不许再压 zIndex", code.contains("zIndex(1f)"))
        assertFalse(
            "列表不许再被裁进标题带下面的盒子里（滚动指示器被挤掉一半的根因）",
            code.contains("clipToBounds"),
        )
        assertTrue("骨架必须整屏铺开", code.contains("SettingsScreenScaffold("))
    }

    @Test
    fun theWingIsOnlyTheOriginAndNeverCoversTheList() {
        val code = drawerCode()
        assertTrue(code.contains("WingContainerTransformMath.rightWingStartRectDp"))
        assertFalse(code.contains("WingKeySurface("))
        assertFalse(code.contains("MinimalistLayersIcon("))
        assertFalse(code.contains("key_clearance"))
        assertFalse(code.contains("showEdgeButton = false"))
        assertTrue(code.contains("key(page, quickPageOpen)"))
    }

    // ------------------------------------------------------- D. 关闭/返回只留 snap

    @Test
    fun closingAndGoingBackSnapStraightToTheTarget() {
        val code = drawerCode()
        assertTrue("关闭时位置通道必须直接落位", code.contains("positionProgress.snapTo(0f)"))
        assertTrue("关闭时尺寸通道必须直接落位", code.contains("sizeProgress.snapTo(0f)"))
        assertFalse("不应在不可见的根页继续启动弹簧", code.contains("pageMorph"))
        assertFalse("拖动不应逐帧启动协程", code.contains("dragOffsetX.snapTo"))
        assertFalse("关闭动画的 animateTo(0f) 必须退场", Regex("animateTo\\(\\s*0f").containsMatchIn(code))
        assertFalse("手势回弹的 spring(dampingRatio = 0.72f) 必须退场", code.contains("dampingRatio = 0.72f"))
        assertFalse("关闭相位必须退场", code.contains("DrawerMorphPhase.Closing"))
        assertTrue(
            "打开动画必须保留",
            Regex("positionProgress\\.animateTo\\(\\s*1f").containsMatchIn(code),
        )
    }

    // ------------------------------------------------------------ F. 文案全资源化

    @Test
    fun noChineseLiteralIsLeftInTheDrawer() {
        val literals = Regex("\"[^\"\\n]*[\\u4e00-\\u9fff][^\"\\n]*\"")
            .findAll(drawerCode())
            .map { it.value }
            .toList()
        assertEquals("抽屉里的中文必须全部进 strings.xml（中英各一份）：" + literals, emptyList<String>(), literals)
    }

    @Test
    fun reasoningCopyIsStatedOnceAcrossTheApp() {
        // 与设置页同义的行必须同名：抽屉只留「推理努力」，不再有「推理深度」
        val code = drawerCode()
        assertTrue("推理努力行必须复用设置页标题键", code.contains("R.string.settings_row_reasoning_effort"))
        assertTrue("档位文案必须复用设置页取值键", code.contains("DrawerQuickLabels.reasoningEffortLabel("))
    }

    // ------------------------------------------------------- 手势：根右滑 / 子左滑

    @Test
    fun rightSwipeUsesWearDismiss() {
        val code = drawerCode()
        val host = Regex("SwipeToDismissBox\\(\\s*onDismissed = onBack,").findAll(code).single()
        assertTrue("切换页面不能重建右滑宿主", host.range.first < code.indexOf("key(page, quickPageOpen)"))
        assertTrue("根层必须露出聊天内容", code.contains("backgroundScrimColor = if (atRoot) Color.Transparent"))
        assertTrue("月牙键独占底栏空间", code.contains("pinEdgeButton = true"))
        assertTrue("抽屉关闭当帧移除拦截层", code.indexOf("if (!isOpen) return") in 0 until code.indexOf("SessionDrawerModalHost("))
        assertTrue("系统返回和月牙键共用同一层级判断", code.contains("BackHandler(onBack = onBack)"))
    }

    @Test
    fun onlyHorizontalLeftSwipesAreIntercepted() {
        assertTrue(DrawerGestureMath.isLeftSwipe(-60f, 5f))
        assertFalse(DrawerGestureMath.isLeftSwipe(60f, 0f))
        assertFalse(DrawerGestureMath.isLeftSwipe(-60f, 55f))
    }

    @Test
    fun shortSwipesCancelAndTheThresholdItselfCounts() {
        assertTrue(DrawerGestureMath.progress(-45f, 46f) < 1f)
        assertEquals(1f, DrawerGestureMath.progress(-46f, 46f), 0f)
        assertEquals(1f, DrawerGestureMath.progress(-100f, 46f), 0f)
        assertEquals(0f, DrawerGestureMath.progress(10f, 46f), 0f)
    }

    // ------------------------------------------------- E. 根页瘦身 / 快捷页归属

    @Test
    fun rootPageKeepsExactlyTheFourUnifiedRows() {
        assertEquals(
            "根页只剩模型管理、会话管理、Agent 快捷、系统设置（关闭交给系统返回和列表末尾的返回键）",
            listOf(
                DrawerRootRow.Models,
                DrawerRootRow.Sessions,
                DrawerRootRow.AgentQuick,
                DrawerRootRow.Settings,
            ),
            DrawerRootRow.entries.toList(),
        )
    }

    @Test
    fun agentQuickRowsMovedToTheirOwnPage() {
        assertEquals(
            "原来堆在根页的 7 行快捷项必须原样搬进二级页",
            listOf(
                DrawerQuickRow.Thinking,
                DrawerQuickRow.ReasoningEffort,
                DrawerQuickRow.SubAgent,
                DrawerQuickRow.Mcp,
                DrawerQuickRow.Sandbox,
                DrawerQuickRow.Approval,
                DrawerQuickRow.AutoSpeak,
            ),
            DrawerQuickRow.entries.toList(),
        )
        val quickNames = DrawerQuickRow.entries.map { it.name }.toSet()
        assertEquals(
            "根页条目不得与快捷页条目共用任何一项（瘦身就是把它们彻底分开）",
            emptyList<String>(),
            DrawerRootRow.entries.map { it.name }.filter { it in quickNames },
        )
    }

    // -------------------------------------------- 取值档位：文案与循环（三角验证）

    @Test
    fun reasoningLabelsReuseTheSettingsPageCopy() {
        assertEquals(R.string.settings_reasoning_off, DrawerQuickLabels.reasoningEffortLabel(ReasoningEffort.NONE))
        assertEquals(R.string.settings_reasoning_low, DrawerQuickLabels.reasoningEffortLabel(ReasoningEffort.LOW))
        assertEquals(R.string.settings_reasoning_medium, DrawerQuickLabels.reasoningEffortLabel(ReasoningEffort.MEDIUM))
        assertEquals(R.string.settings_reasoning_high, DrawerQuickLabels.reasoningEffortLabel(ReasoningEffort.HIGH))
    }

    @Test
    fun everyValueRowCyclesThroughAllTiersAndReturnsHome() {
        var effort = ReasoningEffort.NONE
        val efforts = buildList {
            repeat(ReasoningEffort.entries.size) {
                effort = DrawerQuickLabels.nextReasoningEffort(effort)
                add(effort)
            }
        }
        assertEquals(ReasoningEffort.entries.size, efforts.distinct().size)
        assertEquals("走满一圈必须回到起点", ReasoningEffort.NONE, effort)

        var sandbox = SandboxLevel.READ_ONLY
        val sandboxes = buildList {
            repeat(SandboxLevel.entries.size) {
                sandbox = DrawerQuickLabels.nextSandbox(sandbox)
                add(sandbox)
            }
        }
        assertEquals(SandboxLevel.entries.size, sandboxes.distinct().size)
        assertEquals(SandboxLevel.READ_ONLY, sandbox)

        var policy = ToolApprovalPolicy.ALWAYS
        val policies = buildList {
            repeat(ToolApprovalPolicy.entries.size) {
                policy = DrawerQuickLabels.nextApproval(policy)
                add(policy)
            }
        }
        assertEquals(ToolApprovalPolicy.entries.size, policies.distinct().size)
        assertEquals(ToolApprovalPolicy.ALWAYS, policy)
    }

    @Test
    fun sandboxAndApprovalCopiesAreDistinctResources() {
        val sandbox = SandboxLevel.entries.map { DrawerQuickLabels.sandboxLabel(it) }
        val approval = ToolApprovalPolicy.entries.map { DrawerQuickLabels.approvalLabel(it) }
        assertEquals("三档执行权限必须是三串不同的文案", 3, sandbox.distinct().size)
        assertEquals("三档工具审批必须是三串不同的文案", 3, approval.distinct().size)
        assertEquals(emptyList<Int>(), sandbox.filter { it == 0 })
        assertEquals(emptyList<Int>(), approval.filter { it == 0 })
    }

    /** 去掉注释：KDoc 里的旧名与示例字面量不该触发守护。 */
    private fun drawerCode(): String =
        readProjectFile(DrawerPath)
            .replace(Regex("/\\*[\\s\\S]*?\\*/"), " ")
            .replace(Regex("//[^\\n]*"), " ")

    private companion object {
        const val DrawerPath =
            "src/main/java/com/example/myapplication/presentation/ui/SessionDrawer.kt"
        const val ChoiceSelectionPath =
            "src/main/java/com/example/myapplication/presentation/ui/settings/ChoiceSelection.kt"
    }
}
