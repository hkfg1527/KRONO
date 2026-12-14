package com.example.myapplication.presentation.ui

import com.example.myapplication.readProjectFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 「底栏三段式让位」的接线守护（先红后绿）。
 *
 * [BottomBarPresenceTest] 已经把纯状态机每个阈值钉到毫秒；但状态机再对，没人往它投事件、
 * 它的 alpha 也没人消费，用户看到的仍然是"没接线"。这里钉的是真实接线本身：
 *  1. 六个事件在 ChatScreen 里各只有一处投递点 —— 多一处，累计滚动时长就翻倍，3 秒收起会提前一半发生；
 *  2. AutoCollapse 在界面代码里零投递点 —— 它是下一轮的扩展点，本轮不许偷偷接上；
 *  3. presenceAlpha 是绘制期读取器，且只被整簇唯一那个 graphicsLayer 消费 —— 布局与热区一个像素都不动；
 *  4. 主键手势里不再有下滑收起分支（该手势已删除），上滑进设置 / 横滑开翼 / 轻触录音 / 审批滑轨全部保留。
 */
class BottomBarPresenceWiringGuardTest {

    private val chat = cleanCode(ChatPath)
    private val block = cleanCode(BottomPath)

    // ================= 1. 六个事件各自的唯一投递点 =================

    @Test
    fun everyPresenceEventHasExactlyOneDispatchPoint() {
        assertEquals("滚动事件只许一处投递（用户滚动收集器）", 1, occurrences(chat, "PresenceEvent.Scroll("))
        assertEquals("首次变淡后只许一处定时收起", 1, occurrences(chat, "PresenceEvent.Idle("))
        assertEquals("新一轮只许一处投递（activeTurnKey 的 LaunchedEffect）", 1, occurrences(chat, "PresenceEvent.TurnStart("))
        assertEquals("内容结尾可见只许一处投递（isContentEndVisible 收集器）", 1, occurrences(chat, "PresenceEvent.ReachedBottom("))
        assertEquals("轻触收起态小白条只许一处投递（onUserExpand 回调）", 1, occurrences(chat, "PresenceEvent.TapStrip("))
        assertEquals("强制态只许一处投递（LaunchedEffect(bottomBarForceExpanded)）", 1, occurrences(chat, "PresenceEvent.Forced("))
    }

    @Test
    fun eachDispatchPointSitsInItsOwnInputSource() {
        val scrollBody = enclosingBody(chat, "PresenceEvent.Scroll(", "LaunchedEffect(")
        assertTrue(
            "滚动投递必须在 isScrollInProgress 收集器里 —— 表冠与手指共用这一个来源，不另起第二个",
            scrollBody.contains("listState.isScrollInProgress"),
        )

        val idleBody = enclosingBody(chat, "PresenceEvent.Idle(", "LaunchedEffect(")
        assertTrue(
            "以首次变淡时间定时，点击或到底后 collectLatest 必须取消旧任务",
            idleBody.contains("snapshotFlow { presence.value.fadedAtMs }") &&
                idleBody.contains("collectLatest") && idleBody.contains("delay(") &&
                idleBody.contains("collapseAfterMs"),
        )
        assertFalse("不许恢复周期轮询或按最后滚动重排到期时间",
            idleBody.contains("while") || idleBody.contains("lastScrollAtMs") || idleBody.contains("idleResetMs"))
        assertTrue("返回设置须重读用户当前的自动收起延时",
            chat.contains("SettingsChangeBus.revision") && chat.contains("preferences.bottomBarAutoHideMs"))

        val turnBody = enclosingBody(chat, "PresenceEvent.TurnStart(", "LaunchedEffect(")
        assertTrue("新一轮投递必须挂在 activeTurnKey 那个 LaunchedEffect 里", turnBody.contains("activeTurnKey"))

        val bottomBody = enclosingBody(chat, "PresenceEvent.ReachedBottom(", "LaunchedEffect(")
        assertTrue("内容结尾可见投递必须挂在 isContentEndVisible 收集器里", bottomBody.contains("isContentEndVisible"))

        val tapBody = enclosingBody(chat, "PresenceEvent.TapStrip(", "onUserExpand")
        assertTrue(
            "轻触投递必须在收起态小白条的展开回调（onUserExpand）里",
            tapBody.contains("onUserExpand") && tapBody.contains("PresenceEvent.TapStrip("),
        )

        val forcedBody = enclosingBody(chat, "PresenceEvent.Forced(", "LaunchedEffect(")
        assertTrue(
            "强制态必须由 LaunchedEffect(bottomBarForceExpanded) 投递：每帧投等于每帧把状态机拉回常亮",
            forcedBody.contains("bottomBarForceExpanded"),
        )
    }

    @Test
    fun theFadeIsAnimatedInsteadOfASingleFrameJump() {
        assertTrue(
            "变淡必须走动画过渡：直接把 1.0 与 0.55 来回切是一帧跳变，屏幕上像闪一下，" +
                "主人 2026-12-12 明确要「慢慢变淡」",
            chat.contains("animateFloatAsState(") && chat.contains("label = \"presenceFade\""),
        )
        assertTrue(
            "过渡时长必须是一个命名常量（便于调参），且被动画规格真正用上",
            chat.contains("BottomBarPresenceFadeMs") && chat.contains("durationMillis = if (animationsEnabled) BottomBarPresenceFadeMs"),
        )
        assertTrue(
            "绘制期读的必须是动画后的值，不是 reducer 的目标值",
            chat.contains("presenceAlphaAnim.value"),
        )
    }

    @Test
    fun theDeadUserCollapseEntryIsGoneFromTheGate() {
        val gate = cleanCode(BaselinePath)
        assertFalse(
            "主键下滑收起已删除：BottomBarCollapseGate 里不许再留着 onUserCollapse 这个没有手势能触发的入口",
            gate.contains("fun onUserCollapse"),
        )
    }

    @Test
    fun aShortGestureStartsOneTimerAndTheMainKeyRestoresBrightnessAtPress() {
        val scrolling = enclosingBody(chat, "PresenceEvent.Scroll(", "LaunchedEffect(")
        assertTrue("单次手指或表冠手势即可触发，不得等到第二次滚动",
            scrolling.contains("listState.isScrollInProgress") && scrolling.contains("listState.canScrollForward"))
        assertFalse("定时器独立运行，不需要周期滚动采样续期",
            scrolling.contains("delay(") || scrolling.contains("while ("))
        assertTrue("主键尚未收起时的按下同样取消旧计时",
            Regex("""onUserExpand\(\)\s+isOrbPressed = true""").containsMatchIn(block))
    }

    @Test
    fun theTransparentPartOfTheBottomBarDoesNotInterceptTheList() {
        assertTrue("外侧横滑必须在聊天页的父容器上观察，透明区域继续命中列表",
            chat.contains(".observeBottomWingSwipe("))
        assertFalse("底部不再整行拦截触摸", block.contains(".pointerInput(isBusy, mode, isSplitExpanded, isCollapsedNow)"))
        val swipe = enclosingBody(block, "isHorizontalDrag = true", "pointerInput(")
        assertTrue("仅限下方两翼范围", swipe.contains("IdleBlockHeight") && swipe.contains("Wear.Size.Orb"))
        assertTrue("竖滑与点击不得被底栏外侧消费", swipe.contains("if (isHorizontalDrag) change.consume()"))
    }

    // ================= 2. AutoCollapse 本轮不接线 =================

    @Test
    fun autoCollapseStaysUnwiredInTheWholeUiLayer() {
        assertEquals("ChatScreen 不许投递 AutoCollapse（下一轮的扩展点）", 0, occurrences(chat, "PresenceEvent.AutoCollapse("))
        assertEquals("底栏块不许投递 AutoCollapse", 0, occurrences(block, "PresenceEvent.AutoCollapse("))
        val offenders = uiSourceFiles()
            .filter { it.readText().contains("PresenceEvent.AutoCollapse(") }
            .map { it.name }
        assertEquals("界面代码里 AutoCollapse 必须零投递点，实得 $offenders", emptyList<String>(), offenders)
    }

    // ================= 3. presenceAlpha 只在绘制期读 =================

    @Test
    fun presenceAlphaIsADrawPhaseReaderConsumedByTheClusterLayerOnly() {
        assertTrue(
            "presenceAlpha 参数必须是 () -> Float（绘制期读取器）",
            block.contains("presenceAlpha: () -> Float"),
        )
        assertFalse(
            "presenceAlpha 不许收 Float 连续量（那就是组合期读取的入口）",
            Regex("""presenceAlpha:\s*Float\b""").containsMatchIn(block),
        )
        assertEquals(
            "presenceAlpha() 只许有一处消费点（整簇容器的 graphicsLayer）",
            1,
            occurrences(block, "presenceAlpha()"),
        )
        val layer = enclosingBody(block, "alpha = presenceAlpha()", "graphicsLayer")
        assertTrue("presenceAlpha() 必须在 graphicsLayer 的绘制 lambda 里读", layer.contains("alpha = presenceAlpha()"))
        assertTrue(
            "变淡必须挂在整簇唯一那处纵向位移的同一个 graphicsLayer 上（不许另起一个写 translationY 的节点）",
            layer.contains("translationY = clusterOffsetDpFor()"),
        )
        assertEquals(
            "整簇纵向位移仍然只有一处写者",
            1,
            occurrences(block, "translationY"),
        )
    }

    @Test
    fun chatScreenPassesPresenceAlphaAsAStableReader() {
        assertTrue(
            "ChatScreen 必须以稳定读取器下传（presenceAlpha = presenceAlphaFor）",
            chat.contains("presenceAlpha = presenceAlphaFor"),
        )
        assertFalse(
            "不许把 alpha 在组合期读成 Float 传下去",
            chat.contains("presenceAlpha = presence.value.alpha"),
        )
        assertEquals(
            "presence.value.alpha 全文只许出现一次（算目标值的那一行）",
            1,
            occurrences(chat, "presence.value.alpha"),
        )
        val targetLine = chat.lines().first { it.contains("presence.value.alpha") }
        assertTrue(
            "目标值那一行必须同时照顾两条收起理由：状态机收起与轮末闸收起 —— " +
                "贴边小白条不许被画成半透明，看着像没画上去（实得：$targetLine）",
            targetLine.contains("barModeNow == BottomBarMode.Collapsed") && targetLine.contains("1f"),
        )
        val reader = enclosingBody(chat, "presenceAlphaAnim.value", "remember")
        assertTrue(
            "下传的稳定读取器只许读动画后的值（绘制期读，组合期不读）",
            reader.contains("presenceAlphaAnim.value"),
        )
    }

    // ================= 4. 下滑收起已删除，其余手势全部保留 =================

    @Test
    fun theMainKeyNoLongerCollapsesOnDownSwipe() {
        assertFalse("底栏块不许再有下滑收起的回调（onUserCollapse 已删除）", block.contains("onUserCollapse"))
        assertFalse("ChatScreen 不许再传下滑收起", chat.contains("onUserCollapse"))
        assertFalse(
            "手势里不许再有「下滑超过 28dp 就收起」的分支",
            Regex("""totalDeltaY\s*>\s*28\.dp\.toPx\(\)""").containsMatchIn(block),
        )
        assertTrue(
            "上滑进设置必须保留",
            block.contains("totalDeltaY < -28.dp.toPx()") && block.contains("onSwipeUpSettings()"),
        )
        assertTrue(
            "横向滑开两翼必须保留",
            block.contains("isHorizontalDrag = true") && block.contains("isSplitExpanded = true"),
        )
        assertTrue("主键轻触录音必须保留", block.contains("onVoiceStartRecord()"))
        assertTrue(
            "审批滑轨必须保留",
            block.contains("ApprovalSliderLogic.shouldAllow(") || block.contains("ApprovalSliderLogic.isRejectTap("),
        )
        assertTrue(
            "收起态小白条轻触展开必须保留",
            block.contains("if (isCollapsedNow)") && block.contains("onUserExpand()"),
        )
    }

    // ================= 5. 形态切换只由状态机在组合外驱动 =================

    @Test
    fun presenceDrivesTheBarModeOnlyFromOutsideComposition() {
        assertEquals(
            "presence 收起时调 applyBarMode(Collapsed) 的位置只许有一处",
            1,
            occurrences(chat, "applyBarMode(BottomBarMode.Collapsed)"),
        )
        val collapseBody = enclosingBody(chat, "applyBarMode(BottomBarMode.Collapsed)", "LaunchedEffect(")
        assertTrue(
            "形态切换必须走 snapshotFlow + collect（组合期直接调用 applyBarMode 会在每次重组里重放）",
            collapseBody.contains("snapshotFlow") && collapseBody.contains("collect"),
        )
        assertTrue(
            "presence 的收起/展开必须由同一个观测点驱动",
            collapseBody.contains("presence.value.presence") && collapseBody.contains("applyBarMode(BottomBarMode.Expanded)"),
        )
        assertEquals(
            "presence 形态观测只许一处（多一处 = 两个观察者对同一状态各写一次底栏形态）",
            1,
            occurrences(chat, "presence.value.presence"),
        )
    }

    // ================= 工具 =================

    private fun occurrences(source: String, needle: String): Int {
        var count = 0
        var index = source.indexOf(needle)
        while (index >= 0) {
            count++
            index = source.indexOf(needle, index + needle.length)
        }
        return count
    }

    /**
     * [needle] 首次出现处所属的那个 lambda 体（含 opener 与匹配的右括号）。
     *
     * 用来断言"这一处投递真的长在它该在的输入源里"，而不是随便写在文件某个角落。
     */
    private fun enclosingBody(code: String, needle: String, opener: String): String {
        val at = code.indexOf(needle)
        assertTrue("源码里找不到 $needle", at >= 0)
        val openAt = code.lastIndexOf(opener, at)
        assertTrue("$needle 之前找不到 $opener", openAt >= 0)
        val braceAt = code.indexOf('{', openAt)
        assertTrue("$opener 之后没有 lambda 体", braceAt >= 0 && braceAt < at)
        var depth = 0
        var i = braceAt
        while (i < code.length) {
            when (code[i]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return code.substring(openAt, i + 1)
                }
            }
            i++
        }
        throw AssertionError("$opener 的 lambda 体没有闭合")
    }

    private fun uiSourceFiles(): List<File> {
        val root = projectPath("src/main/java/com/example/myapplication/presentation/ui")
        assertTrue("找不到界面源码目录", root.isDirectory)
        return root.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .toList()
    }

    private fun projectPath(relative: String): File =
        listOf(File(relative), File("wear", relative)).firstOrNull { it.exists() }
            ?: error("找不到项目路径 $relative（cwd=" + File(".").absolutePath + "）")

    /** 去注释：守护断言不许被实现注释里的字面量骗绿。 */
    private fun cleanCode(path: String): String =
        readProjectFile(path)
            .replace(Regex("""/\*[\s\S]*?\*/"""), " ")
            .replace(Regex("""//[^\n]*"""), " ")

    private companion object {
        const val BottomPath =
            "src/main/java/com/example/myapplication/presentation/ui/BottomInteractiveBlock.kt"
        const val ChatPath =
            "src/main/java/com/example/myapplication/presentation/ui/chat/ChatScreen.kt"

        /** 底栏基线与自动收起闸（纯状态机）。 */
        const val BaselinePath =
            "src/main/java/com/example/myapplication/presentation/ui/BottomBarBaseline.kt"
    }
}
