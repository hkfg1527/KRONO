package com.example.myapplication.presentation

import android.app.Application
import com.example.myapplication.R
import com.example.myapplication.agent.AgentExecutionState
import com.example.myapplication.agent.AgentGateway
import com.example.myapplication.agent.AgentPreferences
import com.example.myapplication.agent.ApprovalGate
import com.example.myapplication.agent.ChatMessage
import com.example.myapplication.agent.GestureAction
import com.example.myapplication.agent.GestureRequestQueue
import com.example.myapplication.agent.ShellDanger
import com.example.myapplication.agent.ShellPolicy
import com.example.myapplication.agent.ToolDefinition
import com.example.myapplication.agent.contract.ConversationBlock
import com.example.myapplication.agent.contract.RiskAssessment
import com.example.myapplication.agent.contract.RiskLevel
import com.example.myapplication.agent.session.SessionStore
import com.example.myapplication.presentation.ui.BottomBlockMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * 只 mock 外部协作者（AgentGateway）：会话、草稿、审批、底部模式等状态迁移都跑真实 ViewModel。
 */
internal open class FakeAgentGateway : AgentGateway {

    override var onRequireConfirmation: (suspend (toolName: String, actionText: String, risk: RiskAssessment) -> Boolean)? = null

    override var onReasoningEffortIgnored: (() -> Unit)? = null

    val sentPrompts = mutableListOf<String>()
    val sentBlocks = mutableListOf<List<ConversationBlock>>()
    val loadedHistories = mutableListOf<List<ChatMessage>>()
    var storedHistory: List<ChatMessage> = emptyList()
    var stopCount = 0
    var clearSessionCount = 0
    var preferenceWrites = 0

    /** 真实偏好仓库 + 内存后端："记住并放行"的落盘/回读在单测里真的跑一遍。 */
    val preferences = AgentPreferences(FakeSharedPreferences())

    override fun displayPreferences() = com.example.myapplication.agent.AgentDisplayPreferences(
        autoSpeakReplies = preferences.autoSpeakReplies,
        ttsSpeechRate = preferences.ttsSpeechRate,
        ttsVolume = preferences.ttsVolume,
        ttsQueueMode = preferences.ttsQueueMode,
        showThoughtChain = preferences.showThoughtChain,
        autoExpandThought = preferences.autoExpandThought,
        foldThought = preferences.foldThought,
        sessionRetentionDays = preferences.sessionRetentionDays,
        ttsInterruptMode = preferences.ttsInterruptMode,
    )

    private var lastUpdate: ((AgentExecutionState) -> Unit)? = null

    open override suspend fun send(
        prompt: String,
        existingBlocks: List<ConversationBlock>,
        onStateUpdate: (AgentExecutionState) -> Unit
    ) {
        sentPrompts += prompt
        sentBlocks += existingBlocks
        lastUpdate = onStateUpdate
        // 首帧：用户气泡 + 思考中
        onStateUpdate(
            AgentExecutionState(
                prompt = prompt,
                conversationBlocks = existingBlocks + ConversationBlock.Text(
                    id = "user-" + prompt,
                    content = prompt,
                    isUser = true
                ),
                isThinking = true
            )
        )
    }

    /** 模拟引擎的后续流式回调。 */
    fun emit(state: AgentExecutionState) {
        lastUpdate?.invoke(state)
    }

    /** 模拟引擎在工具执行前的审批挂起。 */
    suspend fun requestApproval(toolName: String, risk: RiskAssessment): Boolean =
        onRequireConfirmation?.invoke(toolName, "执行 [" + toolName + "]", risk) ?: true

    override fun stop() {
        stopCount += 1
    }

    override fun clearSession() {
        clearSessionCount += 1
    }

    override fun loadSession(history: List<ChatMessage>) {
        loadedHistories += history
    }

    override fun snapshotHistory(): List<ChatMessage> = storedHistory

    override fun updatePreferences(update: (AgentPreferences) -> Unit) {
        preferenceWrites += 1
        update(preferences)
    }

    override fun registeredTools(): List<ToolDefinition> = emptyList()

    override fun clearLongTermMemory() = Unit

    override fun memoryFactCount(): Int = 0
}

class ChatViewModelTest {
    @Test fun pendingIsDisplayOnlyAndPerTurnChoicesAreRespected() = runTest {
        val gateway = FakeAgentGateway()
        val vm = viewModel(gateway)
        gateway.preferences.showThoughtChain = false
        vm.triggerAgent("one")
        runCurrent()
        assertNull(vm.uiState.value.pendingThought)
        vm.stopAgent()

        gateway.preferences.showThoughtChain = true
        gateway.preferences.autoExpandThought = false
        vm.triggerAgent("two")
        runCurrent()
        val state = vm.uiState.value
        assertEquals("waiting:user-two", state.pendingThought?.id)
        assertFalse(state.activeSession.conversationBlocks.any { it is ConversationBlock.Thought })
        val thought = ConversationBlock.Thought("t", "摘", isStreaming = true)
        gateway.emit(state.agentState.copy(conversationBlocks = state.blocks + thought))
        assertNull(vm.uiState.value.pendingThought)
        assertFalse(vm.uiState.value.isCapsuleExpanded("thought:t"))
        vm.stopAgent()

        gateway.preferences.autoExpandThought = true
        gateway.preferences.foldThought = false
        vm.triggerAgent("three")
        runCurrent()
        val sent = vm.uiState.value.agentState
        val live = sent.conversationBlocks + thought.copy(id = "t3")
        gateway.emit(sent.copy(conversationBlocks = live))
        gateway.emit(finishedState("three", live, "OK"))
        assertTrue(vm.uiState.value.isCapsuleExpanded("thought:t3"))
    }

    @Test fun autoOpenedThoughtClosesAtFirstAnswerAndCanBeReopened() = runTest {
        val gateway = FakeAgentGateway()
        val vm = viewModel(gateway, clock = { 1_000L + testScheduler.currentTime })
        vm.triggerAgent("hi")
        runCurrent()
        val sent = vm.uiState.value.agentState
        val thought = ConversationBlock.Thought("live", "摘要", isStreaming = true)
        gateway.emit(sent.copy(conversationBlocks = sent.conversationBlocks + thought))
        assertTrue(vm.uiState.value.isCapsuleExpanded("thought:live"))
        val answer = ConversationBlock.Text(id = "reply", content = "首", isStreaming = true)
        val reply = sent.copy(conversationBlocks = sent.conversationBlocks +
            thought.copy(isStreaming = false, durationMs = 900L) + answer)
        gateway.emit(reply)
        assertEquals(false, vm.uiState.value.isCapsuleExpanded("thought:live"))
        vm.toggleCapsule("thought:live")
        gateway.emit(reply.copy(isFinished = true))
        assertTrue(vm.uiState.value.isCapsuleExpanded("thought:live"))
        assertFalse((vm.uiState.value.blocks.last() as ConversationBlock.Text).isStreaming)
    }

    @Test fun tappingPendingCapsuleTwiceKeepsFirstSummaryCollapsed() = runTest {
        val gateway = FakeAgentGateway()
        val vm = viewModel(gateway)
        vm.triggerAgent("hi")
        runCurrent()
        val sent = vm.uiState.value.agentState
        repeat(2) { vm.toggleCapsule("thought:waiting:user-hi") }
        gateway.emit(sent.copy(conversationBlocks = sent.conversationBlocks +
            ConversationBlock.Thought("summary", "摘要", isStreaming = true)))
        assertEquals(false, vm.uiState.value.isCapsuleExpanded("thought:summary"))
        vm.stopAgent()
    }

    @Test fun stoppingMidAnswerClearsStreamingInBothCardAndSession() = runTest {
        val gateway = FakeAgentGateway()
        val vm = viewModel(gateway)
        vm.triggerAgent("hi")
        runCurrent()
        val sent = vm.uiState.value.agentState
        gateway.emit(sent.copy(conversationBlocks = sent.conversationBlocks +
            ConversationBlock.Text(id = "reply", content = "首", isStreaming = true)))
        vm.stopAgent()
        assertEquals(false, (vm.uiState.value.blocks.last() as ConversationBlock.Text).isStreaming)
        assertFalse((vm.uiState.value.activeSession.conversationBlocks.last() as ConversationBlock.Text).isStreaming)
    }

    @Test
    fun contentFirstDeltaAndThrottledTailRenderWithoutAnotherNetworkPacket() = runTest {
        val gateway = FakeAgentGateway()
        val vm = viewModel(gateway, clock = { 1_000L + testScheduler.currentTime })
        vm.triggerAgent("问题")
        runCurrent()
        val initial = vm.uiState.value.agentState
        fun text(value: String) = gateway.emit(initial.copy(
            conversationBlocks = initial.conversationBlocks + ConversationBlock.Text(
                id = "stream", content = value, isStreaming = true
            )
        ))
        text("第")
        assertEquals("第", (vm.uiState.value.blocks.last() as ConversationBlock.Text).content)
        text("第一")
        text("第一段")
        advanceTimeBy(220)
        runCurrent()
        assertEquals("第一段", (vm.uiState.value.blocks.last() as ConversationBlock.Text).content)
        assertTrue(vm.uiState.value.isExecuting)
        text("第一段后")
        text("第一段后续")
        gateway.emit(finishedState("问题", initial.conversationBlocks, "最终答案"))
        advanceUntilIdle()
        assertEquals("最终答案", (vm.uiState.value.blocks.last() as ConversationBlock.Text).content)
    }

    @Test
    fun thoughtBurstFlushesBeforeTheReplyAndDoesNotReopenAfterStop() = runTest {
        val gateway = FakeAgentGateway()
        val vm = viewModel(gateway, clock = { 1_000L + testScheduler.currentTime })
        vm.triggerAgent("问题")
        runCurrent()
        val initial = vm.uiState.value.agentState
        fun thought(value: String) = gateway.emit(initial.copy(
            conversationBlocks = initial.conversationBlocks + ConversationBlock.Thought(
                id = "live", reasoning = value, isStreaming = true
            )
        ))
        thought("摘要")
        thought("摘要更新")
        advanceTimeBy(220)
        runCurrent()
        assertEquals("摘要更新", (vm.uiState.value.blocks.last() as ConversationBlock.Thought).reasoning)
        thought("摘要更新二")
        thought("过期回调")
        vm.stopAgent()
        advanceUntilIdle()
        val stopped = vm.uiState.value.blocks.last() as ConversationBlock.Thought
        assertEquals("摘要更新二", stopped.reasoning)
        assertFalse(stopped.isStreaming)
    }

    @Test
    fun liveThoughtAppearsImmediatelyAndHonorsManualCollapseDuringStreaming() = runTest {
        val gateway = FakeAgentGateway()
        var now = 1_000L
        val vm = viewModel(gateway, clock = { now })
        vm.triggerAgent("问题")
        advanceUntilIdle()
        val initial = vm.uiState.value.agentState
        fun stream(text: String, active: Boolean = true) = gateway.emit(initial.copy(
            conversationBlocks = initial.conversationBlocks + ConversationBlock.Thought(
                id = "live", reasoning = text, isStreaming = active
            )
        ))
        now++
        stream("先")
        assertEquals("先", (vm.uiState.value.blocks.last() as? ConversationBlock.Thought)?.reasoning)
        assertEquals(true, vm.uiState.value.isCapsuleExpanded("thought:live"))
        vm.toggleCapsule("thought:live")
        now += 100L
        stream("先确认")
        assertEquals(false, vm.uiState.value.isCapsuleExpanded("thought:live"))
        assertEquals("先确认", (vm.uiState.value.blocks.last() as ConversationBlock.Thought).reasoning)
        vm.toggleCapsule("thought:live")
        now++
        stream("先确认时间", active = false)
        val done = vm.uiState.value.blocks.last() as ConversationBlock.Thought
        assertEquals("先确认时间", done.reasoning)
        assertEquals(false, done.isStreaming)
        assertEquals(true, vm.uiState.value.isCapsuleExpanded("thought:live"))
    }

    @Test
    fun stoppingFreezesLiveThoughtAndDoesNotInventOneForPlainText() = runTest {
        val gateway = FakeAgentGateway()
        var now = 1_000L
        val vm = viewModel(gateway, clock = { now })
        vm.triggerAgent("查询")
        advanceUntilIdle()
        val initial = vm.uiState.value.agentState
        assertEquals(true, vm.uiState.value.expandedCapsules.isEmpty())
        now += 100L
        gateway.emit(initial.copy(conversationBlocks = initial.conversationBlocks +
            ConversationBlock.Thought("live", "已收到", isStreaming = true)))
        vm.stopAgent()
        val stopped = vm.uiState.value.blocks.last() as ConversationBlock.Thought
        assertEquals("已收到", stopped.reasoning)
        assertEquals(false, stopped.isStreaming)
    }


    private val matrixDensityRisk = RiskAssessment(
        isHardBlocked = false,
        isHighRisk = true,
        riskSummary = "会修改表盘点阵密度",
        requireCooldownSeconds = 3,
        whatItDoes = "把点阵间距从 16dp 调到 22dp",
        worstCase = "表盘可能短暂空白，需要重启",
        aiRiskLevel = RiskLevel.HIGH
    )

    private fun TestScope.viewModel(
        gateway: FakeAgentGateway,
        clock: () -> Long = { 0L },
        store: SessionStore? = null,
        // 0 = 不设上限：多数用例手动驱动审批，虚拟时钟的 advanceUntilIdle 会立刻烧掉 90s 定时器；
        // 只有审批超时那一条显式给一个有限的虚拟时限
        approvalTimeoutMs: Long = 0L
    ): ChatViewModel = ChatViewModel(
        application = Application(),
        gateway = gateway,
        sessionStore = store,
        // 显式测试调度器：与 runTest 同一个 scheduler，advanceUntilIdle/advanceTimeBy 能推进 ViewModel 内的协程
        scope = CoroutineScope(StandardTestDispatcher(testScheduler)),
        uptimeMs = clock,
        approvalWaitTimeoutMs = approvalTimeoutMs
    )

    private fun finishedState(
        prompt: String,
        blocks: List<ConversationBlock>,
        answer: String
    ): AgentExecutionState = AgentExecutionState(
        prompt = prompt,
        conversationBlocks = blocks + ConversationBlock.Text(
            id = "answer-" + prompt,
            content = answer,
            isStreaming = false
        ),
        isThinking = false,
        isExecutingTool = false,
        isFinished = true
    )

    // ============ 1. 发送 -> 执行 -> 结束 ============

    @Test
    fun `发送后进入执行态并落地首帧`() = runTest {
        val gateway = FakeAgentGateway()
        val vm = viewModel(gateway)
        assertEquals(false, vm.uiState.value.isExecuting)

        vm.triggerAgent("查一下电量")
        advanceUntilIdle()

        assertEquals(listOf("查一下电量"), gateway.sentPrompts)
        val state = vm.uiState.value
        assertEquals(true, state.isExecuting)
        assertEquals(true, state.isThinkingActive)
        assertEquals(false, state.isTaskCompleted)
        assertEquals("查一下电量", (state.blocks.last() as ConversationBlock.Text).content)
        // 标题在首条消息后由"当前对话"改为消息前 12 字
        assertEquals("查一下电量", state.activeSession.title)
    }

    @Test
    fun `流式终态落地后回到闲置底栏`() = runTest {
        val gateway = FakeAgentGateway()
        var now = 0L
        val vm = viewModel(gateway, clock = { now })
        vm.triggerAgent("今天几号")
        advanceUntilIdle()
        // 执行中：形态派生为"停止"胶囊（底栏只读派生值，不再等 300ms 写库）
        assertEquals(BottomBlockMode.THINKING_STOP, vm.uiState.value.deriveBottomBlockMode())

        now = 500L
        val blocks = vm.uiState.value.blocks
        gateway.emit(finishedState("今天几号", blocks, "2026 年 3 月 1 日"))
        advanceUntilIdle()

        val state = vm.uiState.value
        assertEquals(false, state.isExecuting)
        assertEquals(false, state.isThinkingActive)
        assertEquals(true, state.isTaskCompleted)
        assertEquals(BottomBlockMode.IDLE, state.deriveBottomBlockMode())
        assertEquals("2026 年 3 月 1 日", (state.blocks.last() as ConversationBlock.Text).content)
        // 终态必须同步进会话记录，切走再切回才不丢
        assertEquals(state.blocks, state.activeSession.conversationBlocks)
    }

    @Test
    fun `执行中重复发送被忽略`() = runTest {
        val gateway = FakeAgentGateway()
        val vm = viewModel(gateway)
        vm.triggerAgent("第一条")
        advanceUntilIdle()

        vm.triggerAgent("第二条")
        advanceUntilIdle()

        assertEquals(listOf("第一条"), gateway.sentPrompts)
        assertEquals(true, vm.uiState.value.isExecuting)
    }

    // ============ 2. 审批 ============

    @Test
    fun `审批放行在塌缩动画结束后交回 true`() = runTest {
        val gateway = FakeAgentGateway()
        val vm = viewModel(gateway)
        var answer: Boolean? = null

        val approval = launch { answer = gateway.requestApproval("adjust_matrix_density", matrixDensityRisk) }
        advanceUntilIdle()

        val pendingState = vm.uiState.value
        assertEquals("adjust_matrix_density", pendingState.pendingApproval?.toolName)
        assertEquals(RiskLevel.HIGH, pendingState.pendingApproval?.risk?.aiRiskLevel)
        assertEquals(BottomBlockMode.ACTION_ALLOW, pendingState.bottomBlockMode)
        assertTrue(pendingState.isApprovalFocus)
        assertNull(answer)

        vm.approvePending()
        // 先塌缩 220ms，结论此刻还没交回
        assertEquals(true, vm.uiState.value.isApprovalCollapsing)
        assertNull(answer)

        advanceUntilIdle()

        assertEquals("审批结论必须交回放行", true, answer)
        assertEquals(false, vm.uiState.value.isApprovalCollapsing)
        assertEquals(BottomBlockMode.IDLE, vm.uiState.value.bottomBlockMode)
        approval.join()
    }

    @Test
    fun `放行后引擎立刻发起下一次审批时，第二次审批不被清空`() = runTest {
        val gateway = FakeAgentGateway()
        val vm = viewModel(gateway)
        var first: Boolean? = null
        var second: Boolean? = null

        // Unconfined：结论一交回就地继续跑，把"引擎在别的线程上并发继续"的时序固定成可复现的确定顺序
        val approval = launch(Dispatchers.Unconfined) {
            first = gateway.requestApproval("adjust_matrix_density", matrixDensityRisk)
            second = gateway.requestApproval("set_system_power_mode", matrixDensityRisk)
        }
        advanceUntilIdle()
        assertEquals("adjust_matrix_density", vm.uiState.value.pendingApproval?.toolName)

        vm.approvePending()
        advanceUntilIdle()

        assertEquals(true, first)
        assertEquals(
            "第二次审批必须留在屏幕上：清状态晚于交回结论会把新审批连同续体一起抹掉，引擎永远等不到结论",
            "set_system_power_mode",
            vm.uiState.value.pendingApproval?.toolName
        )
        assertEquals(BottomBlockMode.ACTION_ALLOW, vm.uiState.value.bottomBlockMode)

        vm.rejectPending()
        advanceUntilIdle()
        assertEquals(false, second)
        approval.join()
    }

    @Test
    fun `审批拒绝立刻交回 false 且不播塌缩`() = runTest {
        val gateway = FakeAgentGateway()
        val vm = viewModel(gateway)
        var answer: Boolean? = null

        val approval = launch { answer = gateway.requestApproval("set_system_power_mode", matrixDensityRisk) }
        advanceUntilIdle()
        assertEquals(BottomBlockMode.ACTION_ALLOW, vm.uiState.value.bottomBlockMode)

        vm.rejectPending()
        advanceUntilIdle()

        assertEquals("审批结论必须交回拒绝", false, answer)
        assertEquals(false, vm.uiState.value.isApprovalCollapsing)
        assertEquals(BottomBlockMode.IDLE, vm.uiState.value.bottomBlockMode)
        approval.join()
    }

    @Test
    fun `记住并放行在动画期间超时不能留下永久授权`() = runTest {
        val gateway = FakeAgentGateway()
        val vm = viewModel(gateway, approvalTimeoutMs = 100L)
        val risk = matrixDensityRisk.copy(commandText = "getprop ro.build.version.release", rememberable = true)
        var answer: Boolean? = null
        launch { answer = gateway.requestApproval("run_shell", risk) }
        runCurrent()
        assertTrue(vm.uiState.value.pendingApproval?.rememberable == true)
        vm.approvePendingAndRemember()
        advanceUntilIdle()
        assertEquals(false, answer)
        assertTrue("已超时的命令不能绕过下一次审批", gateway.preferences.rememberedShellCommandList().isEmpty())
    }

    @Test
    fun `记住并放行把命令写进持久清单，同一条命令不再弹审批`() = runTest {
        val gateway = FakeAgentGateway()
        val vm = viewModel(gateway)
        var answer: Boolean? = null
        // 故意带多余空白：键必须归一化后再落盘，否则下次命中会因空格差异静默失效
        val command = "  pm   install -r /data/local/tmp/app.apk "
        val risk = matrixDensityRisk.copy(commandText = command, rememberable = true)

        val approval = launch { answer = gateway.requestApproval("run_shell", risk) }
        advanceUntilIdle()

        assertEquals("非破坏性特权命令必须给出记住入口", true, vm.uiState.value.pendingApproval?.rememberable)

        vm.approvePendingAndRemember()
        advanceUntilIdle()

        assertEquals("记住也照样当场放行", true, answer)
        assertEquals(
            "命令必须真的进了持久清单",
            listOf(ShellPolicy.normalize(command)),
            gateway.preferences.rememberedShellCommandList()
        )
        assertEquals(
            "同一条命令再次出现时不再弹审批",
            ApprovalGate.Decision.AUTO_ALLOW,
            ShellPolicy.gate(
                ShellPolicy.dangerOf(command),
                ShellPolicy.isRemembered(command, gateway.preferences.rememberedShellCommandList())
            )
        )
        approval.join()
    }

    @Test
    fun `破坏性命令不出现记住入口，也绝不会被写进清单`() = runTest {
        val gateway = FakeAgentGateway()
        val vm = viewModel(gateway)
        var answer: Boolean? = null
        // 上游把 rememberable 标成 true 也不许给出入口：记忆判定要本地复核破坏性档
        val command = "rm -rf /data"
        val risk = matrixDensityRisk.copy(commandText = command, rememberable = true)

        val approval = launch { answer = gateway.requestApproval("run_shell", risk) }
        advanceUntilIdle()

        assertEquals("破坏性命令永不提供记住入口", false, vm.uiState.value.pendingApproval?.rememberable)

        vm.approvePendingAndRemember()
        advanceUntilIdle()

        assertEquals("没有入口时退化成普通放行", true, answer)
        assertTrue("清单必须仍然是空的", gateway.preferences.rememberedShellCommandList().isEmpty())
        assertEquals(
            "再出现一次照样弹审批",
            ApprovalGate.Decision.REQUIRE_APPROVAL,
            ShellPolicy.gate(
                ShellDanger.DESTRUCTIVE,
                ShellPolicy.isRemembered(command, gateway.preferences.rememberedShellCommandList())
            )
        )
        approval.join()
    }

    @Test
    fun `停止会取消引擎执行并拒绝挂起审批`() = runTest {
        val gateway = FakeAgentGateway()
        val vm = viewModel(gateway)
        var answer: Boolean? = null

        vm.triggerAgent("放一首歌")
        advanceUntilIdle()
        val approval = launch { answer = gateway.requestApproval("vibrate_device", matrixDensityRisk) }
        advanceUntilIdle()

        vm.stopAgent()
        advanceUntilIdle()

        assertEquals(1, gateway.stopCount)
        assertEquals("停止必须把挂起审批按拒绝收口", false, answer)
        assertEquals(false, vm.uiState.value.isExecuting)
        assertEquals(false, vm.uiState.value.isThinkingActive)
        assertEquals(BottomBlockMode.IDLE, vm.uiState.value.bottomBlockMode)
        approval.join()
    }

    @Test
    fun `审批等待超时按拒绝处理，界面不许停在审批态`() = runTest {
        val gateway = FakeAgentGateway()
        val vm = viewModel(gateway, approvalTimeoutMs = 1_000L)
        var answer: Boolean? = null

        val approval = launch { answer = gateway.requestApproval("run_shell", matrixDensityRisk) }
        // runCurrent 只跑已到期任务：不能用 advanceUntilIdle，那会把 1s 的审批定时器一起烧掉
        runCurrent()
        assertEquals(BottomBlockMode.ACTION_ALLOW, vm.uiState.value.bottomBlockMode)
        assertEquals("run_shell", vm.uiState.value.pendingApproval?.toolName)
        assertNull(answer)

        advanceTimeBy(999)
        runCurrent()
        assertEquals("时限内必须继续等", BottomBlockMode.ACTION_ALLOW, vm.uiState.value.bottomBlockMode)
        assertNull(answer)

        advanceTimeBy(2)
        runCurrent()

        assertEquals("超时必须按拒绝交回", false, answer)
        assertNull("超时后审批挂起项必须清掉", vm.uiState.value.pendingApproval)
        assertEquals(BottomBlockMode.IDLE, vm.uiState.value.bottomBlockMode)
        assertEquals("审批焦点必须退出（否则之后每次发送都在入口静默返回）", false, vm.uiState.value.isApprovalFocus)
        assertTrue("超时必须给主人一条错误提示", vm.uiState.value.notice?.isError == true)
        approval.join()
    }

    @Test
    fun `两条审批同时挂起时旧那条按拒绝交回，屏幕只留最新一条`() = runTest {
        val gateway = FakeAgentGateway()
        val vm = viewModel(gateway)
        var first: Boolean? = null
        var second: Boolean? = null

        val job1 = launch(Dispatchers.Unconfined) {
            first = gateway.requestApproval("adjust_matrix_density", matrixDensityRisk)
        }
        runCurrent()
        assertEquals("adjust_matrix_density", vm.uiState.value.pendingApproval?.toolName)

        // 引擎不该并发发起第二条，但真并发时必须有确定结论：旧续体按拒绝收口，绝不死等
        val job2 = launch(Dispatchers.Unconfined) {
            second = gateway.requestApproval("set_system_power_mode", matrixDensityRisk)
        }
        runCurrent()

        assertEquals("旧的那条必须立刻按拒绝交回", false, first)
        assertEquals("set_system_power_mode", vm.uiState.value.pendingApproval?.toolName)
        assertEquals(BottomBlockMode.ACTION_ALLOW, vm.uiState.value.bottomBlockMode)

        vm.rejectPending()
        advanceUntilIdle()
        assertEquals(false, second)
        job1.join()
        job2.join()
    }

    @Test
    fun `审批超时后迟到的放行不许把放行交给下一条审批`() = runTest {
        val gateway = FakeAgentGateway()
        // 150ms 时限：第一条在塌缩动画（220ms）中途超时；第二条的时限要到 300ms，
        // 晚于塌缩结束，于是"迟到的放行被偷给下一条"与"第二条自己也超时"能分开
        val vm = viewModel(gateway, approvalTimeoutMs = 150L)
        var first: Boolean? = null
        var second: Boolean? = null

        // 引擎侧：第一条超时按拒绝交回来后，同一轮工具链里就地再要一条审批
        val engine = launch {
            first = gateway.requestApproval("adjust_matrix_density", matrixDensityRisk)
            second = gateway.requestApproval("set_system_power_mode", matrixDensityRisk)
        }
        runCurrent()
        assertEquals("adjust_matrix_density", vm.uiState.value.pendingApproval?.toolName)

        // 主人点了放行：塌缩动画 220ms 走完才把结论交回
        vm.approvePending()
        assertEquals(true, vm.uiState.value.isApprovalCollapsing)

        // 塌缩还没走完，150ms 的审批时限先到：第一条按拒绝交回，提示条亮起
        advanceTimeBy(200)
        runCurrent()
        assertEquals("超时必须按拒绝交回第一条", false, first)
        assertTrue("超时必须给主人一条错误提示", vm.uiState.value.notice?.isError == true)
        assertEquals(
            "超时拒绝后引擎就地发起第二条",
            "set_system_power_mode",
            vm.uiState.value.pendingApproval?.toolName
        )
        assertNull("第二条还没人应答", second)

        // 让那条"迟到的放行"落地（塌缩 220ms 到点）：它属于已经超时作废的那一次点击
        advanceTimeBy(40)
        runCurrent()

        assertEquals("迟到的放行不许把放行交给下一条审批", null, second)
        assertEquals(
            "迟到的收尾不许把第二条审批从屏幕上抹掉",
            "set_system_power_mode",
            vm.uiState.value.pendingApproval?.toolName
        )
        assertEquals(BottomBlockMode.ACTION_ALLOW, vm.uiState.value.bottomBlockMode)
        assertTrue("迟到的收尾不许覆盖/清掉超时提示", vm.uiState.value.notice?.isError == true)

        // 收尾：第二条按拒绝交回，别把引擎协程留在挂起态
        vm.rejectPending()
        runCurrent()
        assertEquals(false, second)
        engine.join()
    }

    // ============ 3. 会话 ============

    @Test
    fun `新建会话清空引擎上下文并切到新时间线`() = runTest {
        val gateway = FakeAgentGateway()
        val vm = viewModel(gateway)
        vm.triggerAgent("第一条")
        advanceUntilIdle()
        gateway.emit(finishedState("第一条", vm.uiState.value.blocks, "好的"))
        advanceUntilIdle()

        val sessionCountBefore = vm.uiState.value.sessions.size
        vm.createNewSession()
        advanceUntilIdle()

        val state = vm.uiState.value
        assertEquals(sessionCountBefore + 1, state.sessions.size)
        assertEquals(1, gateway.clearSessionCount)
        assertEquals(state.sessions.first().id, state.activeSessionId)
        assertEquals("新对话就绪", state.agentState.prompt)
        assertEquals(DEFAULT_SESSION_PROMPT, (state.blocks.single() as ConversationBlock.Text).content)
        assertEquals(false, state.isSessionDrawerOpen)
    }

    @Test
    fun `删除当前会话后切到剩余会话`() = runTest {
        val gateway = FakeAgentGateway()
        val vm = viewModel(gateway)
        vm.createNewSession()
        val newSessionId = vm.uiState.value.activeSessionId
        val previousSessionId = vm.uiState.value.sessions.last().id

        vm.deleteSession(newSessionId)
        advanceUntilIdle()

        val state = vm.uiState.value
        assertEquals(listOf(previousSessionId), state.sessions.map { it.id })
        assertEquals(previousSessionId, state.activeSessionId)
        // 切换必然把历史交回引擎，否则续聊就断在旧上下文里
        assertEquals(1, gateway.loadedHistories.size)
    }

    @Test
    fun keyboardAndDrawerNeverStack() = runTest {
        val vm = viewModel(FakeAgentGateway())
        vm.openSessionDrawer()
        vm.openTextInput()
        assertEquals(false, vm.uiState.value.isSessionDrawerOpen)
        vm.changeDraft("draft")
        vm.openSessionDrawer()
        assertEquals(false, vm.uiState.value.isSessionDrawerOpen)
        vm.cancelTextInput()
        vm.openSessionDrawer()
        assertEquals(true, vm.uiState.value.isSessionDrawerOpen)
        assertEquals("draft", vm.uiState.value.draft.text)
    }

    @Test
    fun `切换会话载入历史并替换时间线`() = runTest {
        val gateway = FakeAgentGateway()
        val vm = viewModel(gateway)
        val previous = vm.uiState.value.activeSession
        vm.createNewSession()
        assertEquals(1, gateway.clearSessionCount)

        vm.openSessionDrawer()
        assertEquals(true, vm.uiState.value.isSessionDrawerOpen)

        vm.switchToSession(previous.id)
        advanceUntilIdle()

        val state = vm.uiState.value
        assertEquals(previous.id, state.activeSessionId)
        assertEquals(previous.conversationBlocks, state.blocks)
        assertEquals(false, state.isSessionDrawerOpen)
        assertEquals(false, state.agentState.isThinking)
        assertEquals(true, state.agentState.isFinished)
        assertEquals(1, gateway.loadedHistories.size)
    }

    @Test
    fun `快捷选模型写偏好并收起抽屉`() = runTest {
        val gateway = FakeAgentGateway()
        val vm = viewModel(gateway)
        vm.openSessionDrawer()
        assertEquals(true, vm.uiState.value.isSessionDrawerOpen)

        vm.selectModel("deepseek-reasoner")
        advanceUntilIdle()

        // 快捷选择的唯一副作用：写偏好 + 收抽屉（与设置侧"选完返回"同语义），不动引擎上下文
        assertEquals("deepseek-reasoner", gateway.preferences.modelName)
        assertEquals(1, gateway.preferenceWrites)
        assertEquals(false, vm.uiState.value.isSessionDrawerOpen)
    }

    @Test
    fun openEditorCannotSendItsOriginalTextOrImageIntoAnotherSession() = runTest {
        val gateway = FakeAgentGateway()
        val vm = viewModel(gateway)
        val original = vm.uiState.value.activeSessionId
        vm.openTextInput()
        vm.changeDraft("original draft")
        vm.addDraftImage("synthetic-image")
        vm.createNewSession()
        advanceUntilIdle()
        val other = vm.uiState.value.activeSessionId
        assertTrue(original != other)
        assertEquals(original, vm.uiState.value.draftSessionId)
        assertTrue(vm.uiState.value.draft.isOpen)
        vm.submitDraft()
        advanceUntilIdle()
        assertTrue(gateway.sentPrompts.isEmpty())
        assertEquals(listOf("synthetic-image"), vm.uiState.value.draft.attachedImages)
        vm.cancelTextInput()
        vm.openTextInput()
        vm.addPickedDraftImage(original, "late-synthetic-image")
        assertEquals("", vm.uiState.value.draft.text)
        assertTrue(vm.uiState.value.draft.attachedImages.isEmpty())
        vm.cancelTextInput()
        vm.switchToSession(original)
        advanceUntilIdle()
        vm.openTextInput()
        assertEquals("original draft", vm.uiState.value.draft.text)
        assertEquals(listOf("synthetic-image"), vm.uiState.value.draft.attachedImages)
        vm.submitDraft()
        advanceUntilIdle()
        assertEquals(listOf("original draft"), gateway.sentPrompts)
    }

    // ============ 4. 草稿、语音与提示 ============

    @Test
    fun slashOpensShortcutsLocallyAndKeepsAttachments() = runTest {
        val gateway = FakeAgentGateway()
        val vm = viewModel(gateway)
        vm.openTextInput()
        vm.addDraftImage("synthetic-image")
        vm.changeDraft("/")
        vm.submitDraft()
        advanceUntilIdle()
        assertTrue(gateway.sentPrompts.isEmpty())
        assertTrue(vm.uiState.value.isSessionDrawerOpen)
        assertTrue(vm.uiState.value.openAgentShortcuts)
        vm.startShortcutDraft("目标：")
        assertEquals("目标：", vm.uiState.value.draft.text)
        assertEquals(listOf("synthetic-image"), vm.uiState.value.draft.attachedImages)
        assertTrue(vm.uiState.value.draft.isOpen)
        assertTrue(gateway.sentPrompts.isEmpty())
    }


    @Test
    fun `打一半字收起弹窗再打开，草稿仍在（IME 收起不丢字）`() = runTest {
        val gateway = FakeAgentGateway()
        val vm = viewModel(gateway)

        vm.openTextInput()
        vm.changeDraft("帮我看看电量")
        advanceUntilIdle()
        assertEquals("帮我看看电量", vm.uiState.value.draft.text)

        // 收起弹窗（IME 跟着收起）：草稿是视图状态的所有者，不许被这次收起抹掉
        vm.cancelTextInput()
        advanceUntilIdle()
        assertEquals(false, vm.uiState.value.draft.isOpen)
        assertEquals("收起弹窗不许清草稿", "帮我看看电量", vm.uiState.value.draft.text)

        // 再打开：字还在，光标位置与图片附件也仍在同一份状态里
        vm.openTextInput()
        advanceUntilIdle()
        assertEquals(true, vm.uiState.value.draft.isOpen)
        assertEquals("帮我看看电量", vm.uiState.value.draft.text)
        assertEquals("重新打开不该偷偷发送", emptyList<String>(), gateway.sentPrompts)
    }

    @Test
    fun `提交草稿会触发发送并清空草稿`() = runTest {
        val gateway = FakeAgentGateway()
        val vm = viewModel(gateway)

        vm.openTextInput()
        assertEquals(true, vm.uiState.value.draft.isOpen)
        vm.changeDraft("今晚吃什么")
        assertEquals("今晚吃什么", vm.uiState.value.draft.text)

        vm.submitDraft()
        advanceUntilIdle()

        assertEquals(listOf("今晚吃什么"), gateway.sentPrompts)
        assertEquals(false, vm.uiState.value.draft.isOpen)
        assertEquals("", vm.uiState.value.draft.text)
    }

    @Test
    fun `空白草稿提交不发送且保留弹窗`() = runTest {
        val gateway = FakeAgentGateway()
        val vm = viewModel(gateway)
        vm.openTextInput()
        vm.changeDraft("   ")

        vm.submitDraft()
        advanceUntilIdle()

        assertEquals(emptyList<String>(), gateway.sentPrompts)
        assertEquals(true, vm.uiState.value.draft.isOpen)
    }

    @Test
    fun `瞬时提示到期自动消失`() = runTest {
        val gateway = FakeAgentGateway()
        val vm = viewModel(gateway)

        vm.showNotice(R.string.wearchat_voice_error, isError = true, args = listOf("未识别到有效文字"))
        val shown = vm.uiState.value.notice
        assertEquals(R.string.wearchat_voice_error, shown?.textRes)
        assertEquals(listOf<Any>("未识别到有效文字"), shown?.args)
        assertEquals(true, shown?.isError)

        advanceTimeBy(2599)
        assertEquals(R.string.wearchat_voice_error, vm.uiState.value.notice?.textRes)

        advanceTimeBy(2)
        assertNull(vm.uiState.value.notice)
    }

    @Test
    fun `语音错误转为错误提示并退出录音态`() = runTest {
        val gateway = FakeAgentGateway()
        val vm = viewModel(gateway)

        vm.onVoiceListeningChanged(true)
        assertEquals(true, vm.uiState.value.isRecordingVoice)
        assertEquals(BottomBlockMode.RECORDING, vm.uiState.value.deriveBottomBlockMode())

        vm.onVoiceError("  启动语音录入失败: missing service  ")

        val state = vm.uiState.value
        assertEquals(false, state.isRecordingVoice)
        assertEquals(BottomBlockMode.IDLE, state.deriveBottomBlockMode())
        assertEquals(R.string.wearchat_voice_error, state.notice?.textRes)
        assertEquals(
            listOf<Any>("启动语音录入失败: missing service"),
            state.notice?.args
        )
        assertEquals(true, state.notice?.isError)
    }

    // ============ 4.1 提示通道的资源 id 与参数 ============

    @Test
    fun `瞬时提示携带资源 id 与占位参数`() = runTest {
        val gateway = FakeAgentGateway()
        val vm = viewModel(gateway)

        vm.showNotice(R.string.wearchat_voice_error, isError = true, args = listOf("启动语音录入失败", 2))

        val notice = vm.uiState.value.notice
        assertEquals(R.string.wearchat_voice_error, notice?.textRes)
        assertEquals(listOf<Any>("启动语音录入失败", 2), notice?.args)
        assertEquals(true, notice?.isError)

        // 不带参数的提示必须把上一条的参数清干净，占位符不能串到下一条。
        // 夹具用一条与输入方式无关的既有提示串：测试只验证"提示通道带资源 id + 无参数"，
        // 不该绑死在某条具体文案资源上（否则删文案就会连测试一起拖下水）。
        val noArgNotice = R.string.wearchat_recognizer_prompt
        vm.showNotice(noArgNotice, isError = false)
        val replaced = vm.uiState.value.notice
        assertEquals(noArgNotice, replaced?.textRes)
        assertEquals(emptyList<Any>(), replaced?.args)
        assertEquals(false, replaced?.isError)
    }

    @Test
    fun `空白语音错误不产生提示条`() = runTest {
        val gateway = FakeAgentGateway()
        val vm = viewModel(gateway)

        vm.onVoiceListeningChanged(true)
        vm.onVoiceError("   ")

        assertNull(vm.uiState.value.notice)
        assertEquals(false, vm.uiState.value.isRecordingVoice)
        assertEquals(BottomBlockMode.IDLE, vm.uiState.value.deriveBottomBlockMode())

        vm.onVoiceError(null)
        assertNull(vm.uiState.value.notice)
    }

    // ============ 5. 外部 intent prompt ============

    @Test
    fun `外部 prompt 只消费一次且执行中不消费`() = runTest {
        val gateway = FakeAgentGateway()
        val vm = viewModel(gateway)
        val prompt = ExternalPrompt(seq = 1L, text = " 查一下电量 ")

        assertEquals(true, vm.consumeExternalPrompt(prompt))
        advanceUntilIdle()
        assertEquals(listOf("查一下电量"), gateway.sentPrompts)

        // 同 seq 不重放
        assertEquals(false, vm.consumeExternalPrompt(prompt))
        // 执行中不抢跑
        assertEquals(false, vm.consumeExternalPrompt(ExternalPrompt(seq = 2L, text = "再来一条")))
        assertEquals(listOf("查一下电量"), gateway.sentPrompts)
    }

    // ============ 6. 会话落盘失败必须可观测 ============

    /** 造一个注定写不进去的落盘出口：父路径被一个普通文件占住，mkdirs 与 writeText 都会失败。 */
    private fun brokenStore(): SessionStore {
        val dir = Files.createTempDirectory("wearchat-save-fail").toFile()
        val blocker = File(dir, "blocker").apply { writeText("占位：让父路径不是目录") }
        return SessionStore(File(blocker, "sessions.txt"))
    }

    private fun workingStore(): SessionStore =
        SessionStore(File(Files.createTempDirectory("wearchat-save-ok").toFile(), "sessions.txt"))

    @Test
    fun `写盘连续失败时会话保存状态被置起`() = runTest {
        val vm = viewModel(FakeAgentGateway(), store = brokenStore())

        advanceUntilIdle()

        assertTrue("首次写盘与重试都失败后必须置起会话保存失败", vm.uiState.value.sessionSaveFailed)
    }

    @Test
    fun `写盘成功时会话保存状态保持关闭`() = runTest {
        val store = workingStore()
        val vm = viewModel(FakeAgentGateway(), store = store)

        advanceUntilIdle()

        assertFalse("写盘成功不得误报失败", vm.uiState.value.sessionSaveFailed)
        assertTrue("三角验证：这份出口确实写出了文件，否则上面的断言只是没跑", store.load() != null)
    }

    // ============ 7. 并发取消、切会话安全与手势急停 ============

    @Test
    fun `stopAgent 后立刻重发必须先等上一轮执行结束不得并发重叠`() = runTest {
        val overlapCount = java.util.concurrent.atomic.AtomicInteger(0)
        val concurrentMax = java.util.concurrent.atomic.AtomicInteger(0)
        val firstGate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val firstEntered = kotlinx.coroutines.CompletableDeferred<Unit>()
        val gateway = object : FakeAgentGateway() {
            var calls = 0
            override suspend fun send(
                prompt: String,
                existingBlocks: List<ConversationBlock>,
                onStateUpdate: (AgentExecutionState) -> Unit
            ) {
                calls += 1
                val cur = overlapCount.incrementAndGet()
                concurrentMax.updateAndGet { maxOf(it, cur) }
                try {
                    if (calls == 1) {
                        firstEntered.complete(Unit)
                        try {
                            firstGate.await()
                        } finally {
                            // 取消后慢速收尾，不得污染第二轮
                            onStateUpdate(
                                AgentExecutionState(
                                    prompt = prompt,
                                    conversationBlocks = existingBlocks,
                                    isFinished = true
                                )
                            )
                        }
                    } else {
                        onStateUpdate(
                            AgentExecutionState(
                                prompt = prompt,
                                conversationBlocks = existingBlocks + ConversationBlock.Text("ok", "second"),
                                isFinished = true
                            )
                        )
                    }
                } finally {
                    overlapCount.decrementAndGet()
                }
            }
        }
        val vm = viewModel(gateway)
        assertTrue(vm.triggerAgent("第一轮"))
        // 推进协程直到第一轮挂在 firstGate.await()
        testScheduler.runCurrent()
        assertTrue(firstEntered.isCompleted)

        vm.stopAgent()
        assertTrue(vm.triggerAgent("第二轮"))
        // 放行第一轮慢速退出前，第二轮不应该并行闯入 send()
        testScheduler.runCurrent()
        assertEquals("绝不允许两个 send() 同时并发运行", 1, concurrentMax.get())
        firstGate.complete(Unit)
        advanceUntilIdle()
        assertEquals(2, gateway.calls)
        assertEquals("最终停留在第二轮完成态", false, vm.uiState.value.isExecuting)
    }

    @Test
    fun `停止后取消才迟到的收尾回调不许改写已停止的状态`() = runTest {
        val lateAnswer = ConversationBlock.Text("late-answer", "迟到的答案")
        val gateway = object : FakeAgentGateway() {
            override suspend fun send(
                prompt: String,
                existingBlocks: List<ConversationBlock>,
                onStateUpdate: (AgentExecutionState) -> Unit
            ) {
                onStateUpdate(
                    AgentExecutionState(
                        prompt = prompt,
                        conversationBlocks = existingBlocks + ConversationBlock.Text(
                            id = "user-" + prompt,
                            content = "查电量",
                            isUser = true
                        ),
                        isThinking = true
                    )
                )
                try {
                    // 一直挂到被取消：模拟引擎里真实的长时间请求
                    kotlinx.coroutines.awaitCancellation()
                } finally {
                    // 收尾回调：停止之后才回来，正文与终态都在这里
                    onStateUpdate(
                        AgentExecutionState(
                            prompt = prompt,
                            conversationBlocks = existingBlocks + lateAnswer,
                            isFinished = true
                        )
                    )
                }
            }
        }
        val vm = viewModel(gateway)
        vm.triggerAgent("查电量")
        testScheduler.runCurrent()
        val running = vm.uiState.value
        assertEquals(true, running.isExecuting)

        vm.stopAgent()
        // 取消必须真的收尾：advanceUntilIdle 能正常结束就说明没被 join 死锁
        advanceUntilIdle()

        val stopped = vm.uiState.value
        assertEquals("取消后迟到的回调不许改写正文", running.blocks, stopped.blocks)
        assertEquals(
            "取消后迟到的回调不许把旧一轮正文写回会话",
            running.activeSession.conversationBlocks,
            stopped.activeSession.conversationBlocks
        )
        assertEquals("停止后必须仍在非执行态", false, stopped.isExecuting)
        assertEquals("被停掉的这一轮不许标记成任务完成", false, stopped.isTaskCompleted)
    }

    @Test
    fun `执行中切换会话必须先停止当前任务并清审批状态`() = runTest {
        val gateway = FakeAgentGateway()
        val vm = viewModel(gateway)
        val originalId = vm.uiState.value.activeSessionId
        vm.createNewSession()
        val secondId = vm.uiState.value.activeSessionId

        vm.triggerAgent("执行中任务")
        testScheduler.runCurrent()
        assertTrue(vm.uiState.value.isExecuting)

        vm.switchToSession(originalId)
        assertEquals("切换会话前必须调用 gateway.stop() 中止旧任务", 1, gateway.stopCount)
        assertFalse("切过去后新会话不得残留执行态", vm.uiState.value.isExecuting)
        assertFalse(secondId == vm.uiState.value.activeSessionId)
    }

    @Test
    fun `手势 STOP_TURN 入口必须立即触发 stopAgent 打断当前执行`() = runTest {
        GestureRequestQueue.clear()
        val gateway = FakeAgentGateway()
        val vm = viewModel(gateway)
        vm.triggerAgent("跑起来")
        testScheduler.runCurrent()

        vm.onGestureAction(GestureAction.STOP_TURN)
        assertEquals("STOP_TURN 必须立即停掉正在执行的任务", 1, gateway.stopCount)
        assertFalse(vm.uiState.value.isExecuting)
        GestureRequestQueue.clear()
    }
}
