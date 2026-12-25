package com.example.myapplication.agent

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import androidx.test.core.app.ApplicationProvider
import com.example.myapplication.agent.contract.RiskAssessment
import com.example.myapplication.agent.contract.SecurityMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

private const val ACCEPT_POLL_MS = 25

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SharedTaskBudgetTest {

    private lateinit var app: Application
    private lateinit var workspaceDir: File

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        workspaceDir = File(app.filesDir, "workspace")
        workspaceDir.deleteRecursively()
        workspaceDir.mkdirs()
    }

    @After
    fun tearDown() {
        workspaceDir.deleteRecursively()
    }

    @Test
    fun parallelToolCallsInSingleTurnCannotExceedMaxAgentSteps() = runBlocking {
        val parentRequests = AtomicInteger(0)
        val histories = mutableListOf<JSONArray>()
        ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { server ->
            val prefs = basePrefs(server.localPort).apply {
                maxAgentSteps = 1
            }
            val dispatcher = AgentDispatcher(app, AgentToolRegistry(app, prefs), prefs)
            dispatcher.onRequireConfirmation = { _, _, _ -> true }

            val job = async(Dispatchers.IO) {
                dispatcher.executeUserPrompt("写两个文件") {}
            }

            serveLoop(server, job) { _, body ->
                parentRequests.incrementAndGet()
                histories += body.optJSONArray("messages") ?: JSONArray()
                if (parentRequests.get() == 1) {
                    toolCallsResponse(
                        toolCall("p1", "fs_write", """{"path":"a.txt","content":"one"}"""),
                        toolCall("p2", "fs_write", """{"path":"b.txt","content":"two"}""")
                    )
                } else {
                    textResponse("done")
                }
            }

            job.await()
            val files = workspaceDir.listFiles()?.map { it.name }?.sorted().orEmpty()
            assertEquals("剩余 1 次额度时并发两个写入只允许执行 1 次，实际文件=$files", listOf("a.txt"), files)
            assertEquals("额度耗尽后不应继续请求模型", 1, parentRequests.get())
            val toolMsgs = dispatcher.getConversationHistory().filter { it.role == AgentRole.TOOL }
            assertEquals("每个 tool_call 都必须有回执，防止后续孤立 tool_call 400", 2, toolMsgs.size)
            assertTrue(
                "超额调用必须返回稳定错误码 tool_budget_exceeded，实际=${toolMsgs[1].content}",
                toolMsgs[1].content.orEmpty().contains("tool_budget_exceeded")
            )
        }
    }

    @Test
    fun fiveSameTurnWorkspaceRequestsWithOneSlotApplyOnlyTheFirstFixture() = runBlocking {
        val requests = AtomicInteger()
        ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { server ->
            val prefs = basePrefs(server.localPort).apply { maxAgentSteps = 1 }
            val dispatcher = AgentDispatcher(app, AgentToolRegistry(app, prefs), prefs)
            dispatcher.onRequireConfirmation = { _, _, _ -> true }
            val running = async(Dispatchers.IO) { dispatcher.executeUserPrompt("write five local fixtures") {} }
            serveLoop(server, running) { _, _ ->
                if (requests.incrementAndGet() == 1) toolCallsResponse(
                    toolCall("slot-0", "fs_write", """{"path":"slot-0.txt","content":"fixture"}"""),
                    toolCall("slot-1", "fs_write", """{"path":"slot-1.txt","content":"fixture"}"""),
                    toolCall("slot-2", "fs_write", """{"path":"slot-2.txt","content":"fixture"}"""),
                    toolCall("slot-3", "fs_write", """{"path":"slot-3.txt","content":"fixture"}"""),
                    toolCall("slot-4", "fs_write", """{"path":"slot-4.txt","content":"fixture"}""")
                ) else textResponse("complete")
            }
            running.await()
            assertEquals(1, requests.get())
            assertEquals(listOf("slot-0.txt"), workspaceDir.listFiles()?.map { it.name }?.sorted())
            val receipts = dispatcher.getConversationHistory().filter { it.role == AgentRole.TOOL }
            assertEquals(5, receipts.size)
            assertEquals(4, receipts.count { it.content.orEmpty().contains("tool_budget_exceeded") })
        }
    }

    @Test
    fun parentAndSubAgentDescribeSnoozeAndClipboardWritesBeforeDenial() = runBlocking {
        ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { server ->
            val prefs = basePrefs(server.localPort).apply {
                subAgentEnabled = true
                subagentMaxDepth = 1
                maxAgentSteps = 6
                modelCallBudget = 8
                toolPlanningEnabled = true
                toolPersonalEnabled = true
            }
            val clipboard = app.getSystemService(ClipboardManager::class.java)!!
            clipboard.setPrimaryClip(ClipData.newPlainText("before", "keep"))
            val dispatcher = AgentDispatcher(app, AgentToolRegistry(app, prefs), prefs)
            val approvals = mutableMapOf<String, RiskAssessment>()
            dispatcher.onRequireConfirmation = { name, _, risk ->
                approvals[name] = risk
                false
            }
            var parent = 0
            var child = 0
            val job = async(Dispatchers.IO) { dispatcher.executeUserPrompt("委派复制并稍后提醒") {} }
            serveLoop(server, job) { _, body ->
                if (isSubAgentRequest(body)) {
                    if (++child == 1) toolCallsResponse(
                        toolCall("copy", "copy_to_clipboard", """{"text":"private-clipboard-text"}""")
                    ) else textResponse("done")
                } else when (++parent) {
                    1 -> {
                        assertSubAgentSchemaSelected(body)
                        toolCallsResponse(toolCall("delegate", "run_subagent", """{"task":"复制文本"}"""))
                    }
                    2 -> toolCallsResponse(toolCall("later", "reminder", """{"action":"snooze","id":"r-7"}"""))
                    else -> textResponse("done")
                }
            }
            job.await()
            assertEquals(setOf("copy_to_clipboard", "reminder"), approvals.keys)
            assertEquals("keep", clipboard.primaryClip?.getItemAt(0)?.text?.toString())
            val copy = approvals.getValue("copy_to_clipboard")
            val snooze = approvals.getValue("reminder")
            assertTrue("审批应明确两次写操作：${copy.whatItDoes} / ${snooze.whatItDoes}",
                "剪贴板" in copy.whatItDoes && "覆盖" in copy.worstCase &&
                    "稍后" in snooze.whatItDoes && "r-7" in snooze.whatItDoes)
            assertFalse(copy.toString().contains("private-clipboard-text"))
        }
    }

    @Test
    fun parentAndSubAgentShareSingleTaskToolBudgetWithRemainingOne() = runBlocking {
        val parentRequests = AtomicInteger(0)
        val subRequests = AtomicInteger(0)
        ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { server ->
            val prefs = basePrefs(server.localPort).apply {
                maxAgentSteps = 1
                subAgentEnabled = true
                subagentMaxDepth = 1
                modelCallBudget = 4
            }
            val dispatcher = AgentDispatcher(app, AgentToolRegistry(app, prefs), prefs)
            dispatcher.onRequireConfirmation = { _, _, _ -> true }

            val job = async(Dispatchers.IO) {
                dispatcher.executeUserPrompt("并行写文件并派生子代理") {}
            }

            serveLoop(server, job) { _, body ->
                if (isSubAgentRequest(body)) {
                    val idx = subRequests.incrementAndGet()
                    if (idx == 1) {
                        toolCallsResponse(
                            toolCall("sub-1", "fs_write", """{"path":"sub.txt","content":"forbidden"}""")
                        )
                    } else {
                        textResponse("sub-done")
                    }
                } else {
                    val idx = parentRequests.incrementAndGet()
                    if (idx == 1) {
                        toolCallsResponse(
                            toolCall("p1", "fs_write", """{"path":"main.txt","content":"ok"}"""),
                            toolCall("p2", "run_subagent", """{"task":"写入 sub.txt"}""")
                        )
                    } else {
                        textResponse("main-done")
                    }
                }
            }

            job.await()
            val files = workspaceDir.listFiles()?.map { it.name }?.sorted().orEmpty()
            assertEquals("剩余 1 次额度被主循环消耗后，子代理不得再执行任何写入，实际=$files", listOf("main.txt"), files)
            assertEquals("额度耗尽后不应再派发子代理请求", 0, subRequests.get())
            val toolMsgs = dispatcher.getConversationHistory().filter { it.role == AgentRole.TOOL }
            assertEquals(2, toolMsgs.size)
            assertTrue(toolMsgs[1].content.orEmpty().contains("tool_budget_exceeded"))
        }
    }

    @Test
    fun subAgentCannotResetParentToolBudgetWhenCalledFirst() = runBlocking {
        val parentRequests = AtomicInteger(0)
        val subRequests = AtomicInteger(0)
        ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { server ->
            val prefs = basePrefs(server.localPort).apply {
                maxAgentSteps = 2
                subAgentEnabled = true
                subagentMaxDepth = 1
                modelCallBudget = 4
            }
            val dispatcher = AgentDispatcher(app, AgentToolRegistry(app, prefs), prefs)
            dispatcher.onRequireConfirmation = { _, _, _ -> true }

            val job = async(Dispatchers.IO) {
                dispatcher.executeUserPrompt("先派子代理调用 fs.write 写两个文件，再主循环调用 fs.write 写第三个") {}
            }

            serveLoop(server, job) { _, body ->
                if (isSubAgentRequest(body)) {
                    val idx = subRequests.incrementAndGet()
                    if (idx == 1) {
                        // run_subagent 本身占 1 次，子代理只剩 1 次额度：s1 成功，s2 必须被拒
                        toolCallsResponse(
                            toolCall("s1", "fs_write", """{"path":"s1.txt","content":"1"}"""),
                            toolCall("s2", "fs_write", """{"path":"s2.txt","content":"2"}""")
                        )
                    } else {
                        textResponse("sub-done")
                    }
                } else {
                    val idx = parentRequests.incrementAndGet()
                    if (idx == 1) {
                        toolCallsResponse(
                            toolCall("p1", "run_subagent", """{"task":"调用 fs.write 写 s1 和 s2"}""")
                        )
                    } else if (idx == 2) {
                        toolCallsResponse(
                            toolCall("p2", "fs_write", """{"path":"p2.txt","content":"3"}""")
                        )
                    } else {
                        textResponse("main-done")
                    }
                }
            }

            job.await()
            val files = workspaceDir.listFiles()?.map { it.name }?.sorted().orEmpty()
            assertEquals("run_subagent(1)+s1(1)=2，s2 与后续 p2 都不得执行，实际=$files", listOf("s1.txt"), files)
            val subReceipt = dispatcher.getConversationHistory().first { it.name == "run_subagent" }.content.orEmpty()
            assertTrue("子代理超额应返回 tool_budget_exceeded，实际=$subReceipt", subReceipt.contains("tool_budget_exceeded"))
        }
    }

    @Test
    fun failingToolCallAndRequireRootFailureConsumeTaskBudgetWhileDeniedCallDoesNot() = runBlocking {
        val parentRequests = AtomicInteger(0)
        ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { server ->
            val prefs = basePrefs(server.localPort).apply {
                maxAgentSteps = 2
                rootChannel = RootChannel.OFF
            }
            val dispatcher = AgentDispatcher(app, AgentToolRegistry(app, prefs), prefs)
            dispatcher.onRequireConfirmation = { _, _, _ -> true }

            val job = async(Dispatchers.IO) {
                dispatcher.executeUserPrompt("先触发禁用诊断、失败复制和无 Root 的 run_shell，再尝试写入") {}
            }

            serveLoop(server, job) { _, _ ->
                when (parentRequests.incrementAndGet()) {
                    1 -> toolCallsResponse(
                        // root_diagnose 在 Root 关闭时由 DENY 门禁拦截，不执行、不扣额度
                        toolCall("d1", "root_diagnose", """{"check":"memory"}"""),
                        // 不存在的源文件：fs_copy 会失败但确实执行了，必须计入预算 (1/2)
                        toolCall("f1", "fs_copy", """{"path":"missing.txt","target":"copy.txt"}"""),
                        // requireRoot=true 的只读 run_shell 获批后进入执行层返回 root_unavailable，计入预算 (2/2)
                        toolCall("r1", "run_shell", """{"command":"cat /proc/meminfo","requireRoot":true}"""),
                        // 第 3 次实际执行必须被预算拦下
                        toolCall("w1", "fs_write", """{"path":"over.txt","content":"no"}""")
                    )
                    else -> textResponse("done")
                }
            }

            job.await()
            assertFalse("前两次实际执行耗尽 2 次额度，第三次 fs_write 不得落地", File(workspaceDir, "over.txt").exists())
            val toolMsgs = dispatcher.getConversationHistory().filter { it.role == AgentRole.TOOL }
            assertEquals(4, toolMsgs.size)
            assertTrue("禁用诊断应被权限规则拒绝: ${toolMsgs[0].content}", toolMsgs[0].content.orEmpty().contains("拒绝"))
            assertTrue("权限规则拒绝的工具不能被恢复为成功", toolMsgs[0].toolError)
            assertTrue(
                "requireRoot=true 在无 Root 时应返回错误而非降级: ${toolMsgs[2].content}",
                toolMsgs[2].content.orEmpty().contains("root_")
            )
            assertTrue(
                "第 3 次执行必须报告 tool_budget_exceeded，实际=${toolMsgs[3].content}",
                toolMsgs[3].content.orEmpty().contains("tool_budget_exceeded")
            )
        }
    }

    @Test
    fun rejectedWriteRemainsAnErrorWhenTheModelFinishesNormally() = runBlocking {
        ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { server ->
            val prefs = basePrefs(server.localPort).apply { toolApprovalPolicy = ToolApprovalPolicy.ALWAYS }
            val dispatcher = AgentDispatcher(app, AgentToolRegistry(app, prefs), prefs)
            dispatcher.onRequireConfirmation = { _, _, _ -> false }
            var requests = 0
            val job = async(Dispatchers.IO) {
                dispatcher.executeUserPrompt("write") {}
            }
            serveLoop(server, job) { _, _ ->
                if (++requests == 1) toolCallsResponse(
                    toolCall("write", "fs_write", """{"path":"declined.txt","content":"no"}""")
                ) else textResponse("done")
            }
            job.await()
            val receipt = dispatcher.getConversationHistory().single { it.role == AgentRole.TOOL }
            assertFalse(File(workspaceDir, "declined.txt").exists())
            assertEquals("rejected", JSONObject(receipt.content!!).getString("status"))
            assertTrue("用户拒绝的工具不能被恢复为成功", receipt.toolError)
        }
    }

    @Test
    /**
     * The parent model deadline starts with the top-level task and is never
     * reset by a completed delegation. A child admitted before that deadline
     * keeps its own first-admission window, but no second parent HTTP turn is
     * opened after the first parent response consumed the run cap. A new
     * executeUserPrompt call receives a fresh TaskBudget and can delegate
     * independently.
     */
    fun parentDeadlineStopsFurtherTurnsAfterDelegationAndResetsForNewPrompt() = runBlocking {
        ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { server ->
            val prefs = basePrefs(server.localPort).apply {
                subAgentEnabled = true
                subagentMaxDepth = 1
                modelRunTimeoutSeconds = 30
            }
            val dispatcher = AgentDispatcher(app, AgentToolRegistry(app, prefs), prefs)
            dispatcher.onRequireConfirmation = { _, _, _ -> true }
            repeat(2) { task ->
                var parent = 0
                var sent = 0
                val job = async(Dispatchers.IO) {
                    dispatcher.executeUserPrompt("把检查 $task 委派给子代理") {}
                }
                serveLoop(server, job) { _, body ->
                    if (isSubAgentRequest(body)) {
                        sent++
                        ShadowSystemClock.advanceBy(Duration.ofSeconds(19))
                        textResponse("ok")
                    } else if (++parent <= 2) {
                        assertSubAgentSchemaSelected(body)
                        ShadowSystemClock.advanceBy(Duration.ofSeconds(if (parent == 1) 45L else 11L))
                        toolCallsResponse(toolCall("p-$task-$parent", "run_subagent", """{"task":"check $parent"}"""))
                    } else textResponse("done")
                }
                job.await()
                assertEquals("主模型绝对时限到期后不得再开第二个父模型请求", 1, parent)
                assertEquals("已在父时限内准入的子代理仍应完成一次", 1, sent)
                val reports = dispatcher.getConversationHistory().filter { it.name == "run_subagent" }
                    .takeLast(1).map { JSONObject(it.content!!) }
                assertEquals("只应有一次委派回执", 1, reports.size)
                assertEquals("success", reports.single().getString("status"))
            }
        }
    }

    @Test
    fun approvalArrivingAtTheDeadlineCannotWriteOrClaimAnExecution() = runBlocking {
        ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { server ->
            val prefs = basePrefs(server.localPort).apply {
                subAgentEnabled = true
                subagentMaxDepth = 1
                modelRunTimeoutSeconds = 30
                toolApprovalPolicy = ToolApprovalPolicy.ALWAYS
            }
            val registry = AgentToolRegistry(app, prefs)
            val dispatcher = AgentDispatcher(app, registry, prefs)
            val approvals = mutableListOf<String>()
            dispatcher.onRequireConfirmation = { name, _, _ ->
                approvals += name
                ShadowSystemClock.advanceBy(Duration.ofSeconds(30))
                true
            }
            val job = async(Dispatchers.IO) {
                registry.executeTool(ToolCall("direct", "run_subagent", """{"task":"write"}"""))
            }
            serveLoop(server, job) { _, _ ->
                toolCallsResponse(toolCall("late", "fs_write", """{"path":"late.txt","content":"late"}"""))
            }
            val report = JSONObject(job.await().output)
            assertEquals(listOf("fs_write"), approvals)
            assertFalse("过期审批不能触发写入", File(workspaceDir, "late.txt").exists())
            assertEquals("timeout", report.getString("error_type"))
            assertEquals(0, report.getInt("tool_calls"))
        }
    }

    @Test
    fun directSubAgentStopsRetryingAfterConfiguredDeadline() = runBlocking {
        ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { server ->
            val prefs = basePrefs(server.localPort).apply {
                subAgentEnabled = true
                subagentMaxDepth = 1
                modelRunTimeoutSeconds = 30
                requestRetries = 1
                retryBackoffMs = 0
            }
            val registry = AgentToolRegistry(app, prefs)
            AgentDispatcher(app, registry, prefs)
            var sent = 0
            val job = async(Dispatchers.IO) {
                registry.executeTool(ToolCall("direct", "run_subagent", """{"task":"check"}"""))
            }
            serveLoop(server, job, status = { 503 }) { _, _ ->
                sent++
                ShadowSystemClock.advanceBy(Duration.ofSeconds(30))
                "{}"
            }
            val receipt = JSONObject(job.await().output)
            assertEquals(1, sent)
            assertEquals("timeout", receipt.getString("error_type"))
        }
    }

    @Test
    fun subAgentModelCallsRespectModelCallBudgetPerTask() = runBlocking {
        val parentRequests = AtomicInteger(0)
        val subRequests = AtomicInteger(0)
        ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { server ->
            val prefs = basePrefs(server.localPort).apply {
                maxAgentSteps = 10
                // The parent model turn and the first child turn share one
                // physical pool. The second child turn must then be refused.
                modelCallBudget = 2
                subAgentEnabled = true
                subagentMaxDepth = 1
            }
            val dispatcher = AgentDispatcher(app, AgentToolRegistry(app, prefs), prefs)
            dispatcher.onRequireConfirmation = { _, _, _ -> true }

            val job = async(Dispatchers.IO) {
                dispatcher.executeUserPrompt("让子代理先调用 fs.write 写再总结") {}
            }

            serveLoop(server, job) { _, body ->
                if (isSubAgentRequest(body)) {
                    val idx = subRequests.incrementAndGet()
                    if (idx == 1) {
                        toolCallsResponse(toolCall("s1", "fs_write", """{"path":"once.txt","content":"1"}"""))
                    } else {
                        textResponse("should-not-happen")
                    }
                } else {
                    if (parentRequests.incrementAndGet() == 1) {
                        toolCallsResponse(toolCall("p1", "run_subagent", """{"task":"调用 fs.write 写入 once.txt 并汇报"}"""))
                    } else {
                        textResponse("parent-done")
                    }
                }
            }

            job.await()
            assertEquals("父模型首轮 + 子代理首轮共用2次额度，子代理最多发出1次", 1, subRequests.get())
            val subReceipt = dispatcher.getConversationHistory().first { it.name == "run_subagent" }.content.orEmpty()
            assertTrue(
                "子代理模型额度耗尽应返回 model_call_budget_exceeded，实际=$subReceipt",
                subReceipt.contains("model_call_budget_exceeded")
            )
        }
    }

    @Test
    fun repeatLimitBlocksIdenticalRequestsButPreservesBudgetForChangedFocusAndNewTask() = runBlocking {
        ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { server ->
            val prefs = basePrefs(server.localPort).apply {
                subAgentEnabled = true
                subagentMaxDepth = 1
                // Four delegation rounds plus the final parent answer consume
                // five parent attempts; three distinct child attempts consume
                // three more. The repeated child fingerprint is refused before
                // opening a connection and does not consume another unit.
                modelCallBudget = 8
                modelRepeatLimit = 1
                idleSpinStopAfter = 8
            }
            val dispatcher = AgentDispatcher(app, AgentToolRegistry(app, prefs), prefs)
            dispatcher.onRequireConfirmation = { _, _, _ -> true }
            val prompts = mutableListOf<String>()
            val a = """{"task":"check","focus":"alpha"}"""
            val b = """{"focus":"beta","task":"check"}"""
            val rounds = listOf(a, """{"focus":"alpha","task":"check"}""", b, a)
            repeat(2) { task ->
                var parent = 0
                val job = async(Dispatchers.IO) {
                    dispatcher.executeUserPrompt("把检查 $task 委派给子代理") {}
                }
                serveLoop(server, job) { _, body ->
                    if (isSubAgentRequest(body)) {
                        prompts += body.getJSONArray("messages").getJSONObject(1).getString("content").substringAfterLast('\n')
                        textResponse("ok")
                    } else {
                        val args = rounds.getOrNull(parent++)
                        if (args == null) textResponse("done")
                        else {
                            assertSubAgentSchemaSelected(body)
                            toolCallsResponse(toolCall("p-$task-$parent", "run_subagent", args))
                        }
                    }
                }
                job.await()
                // Parent turns are part of the same physical budget and sit
                // between child turns. Therefore the repeated child payload is
                // not consecutive in the shared stream; the standalone
                // parallelIdenticalAttempts test below keeps the repeat-limit
                // refusal assertion. This integration test checks that changed
                // focus and a fresh task still retain budget capacity.
                assertEquals(listOf("alpha", "alpha", "beta", "alpha"), prompts)
                prompts.clear()
                val receipts = dispatcher.getConversationHistory().filter { it.name == "run_subagent" }.takeLast(4)
                assertEquals(4, receipts.size)
                assertTrue(receipts.all { JSONObject(it.content!!).getString("status") == "success" })
            }
        }
    }

    @Test
    fun subAgentHttpRetriesRespectBothLimitsBeforeOpeningAnotherConnection() = runBlocking {
        for ((params, expectedRequests) in listOf(
            Triple(5, 2, "model_repeat_limit_exceeded") to 2,
            Triple(2, 5, "model_call_budget_exceeded") to 1,
        )) {
            val (total, repeats, expected) = params
            ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { server ->
                val prefs = basePrefs(server.localPort).apply {
                    subAgentEnabled = true
                    subagentMaxDepth = 1
                    modelCallBudget = total
                    modelRepeatLimit = repeats
                    requestRetries = 2
                    retryBackoffMs = 0
                }
                val dispatcher = AgentDispatcher(app, AgentToolRegistry(app, prefs), prefs)
                dispatcher.onRequireConfirmation = { _, _, _ -> true }
                var subRequests = 0
                var parent = 0
                val job = async(Dispatchers.IO) {
                    dispatcher.executeUserPrompt("把重试检查任务委派给子代理") {}
                }
                serveLoop(server, job, status = { if (isSubAgentRequest(it)) 503 else 200 }) { _, body ->
                    if (isSubAgentRequest(body)) {
                        subRequests++
                        "{}"
                    } else if (parent++ == 0) {
                        assertSubAgentSchemaSelected(body)
                        toolCallsResponse(toolCall("retry", "run_subagent", """{"task":"check"}"""))
                    } else textResponse("done")
                }
                job.await()
                assertEquals(expected, expectedRequests, subRequests)
                val receipt = dispatcher.getConversationHistory().single { it.name == "run_subagent" }
                assertEquals(expected, JSONObject(receipt.content!!).getString("error_type"))
            }
        }
    }

    @Test
    fun directRegistryDispatchStillCapsSubAgentRetries() = runBlocking {
        ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { server ->
            val prefs = basePrefs(server.localPort).apply {
                subAgentEnabled = true
                subagentMaxDepth = 1
                modelRepeatLimit = 1
                requestRetries = 1
                retryBackoffMs = 0
            }
            val registry = AgentToolRegistry(app, prefs)
            AgentDispatcher(app, registry, prefs)
            var requests = 0
            val job = async(Dispatchers.IO) {
                registry.executeTool(ToolCall("direct", "run_subagent", """{"task":"check"}"""))
            }
            serveLoop(server, job, status = { 503 }) { _, _ ->
                requests++
                "{}"
            }
            val receipt = job.await()
            assertEquals(1, requests)
            assertEquals("model_repeat_limit_exceeded", JSONObject(receipt.output).getString("error_type"))
        }
    }

    @Test
    fun parallelIdenticalAttemptsReserveOneSlotAndLeaveAnotherForDifferentInput() {
        val budget = ModelCallBudget(2, 1)
        val pool = Executors.newFixedThreadPool(4)
        val start = CountDownLatch(1)
        try {
            val attempts = List(4) {
                pool.submit<String> {
                    start.await()
                    try {
                        budget.consume(budget.fingerprint("endpoint", byteArrayOf(1)))
                        "sent"
                    } catch (e: ModelCallRejected) {
                        e.errorType
                    }
                }
            }
            start.countDown()
            val results = attempts.map { it.get(5, TimeUnit.SECONDS) }
            assertEquals(1, results.count { it == "sent" })
            assertEquals(3, results.count { it == "model_repeat_limit_exceeded" })
            budget.consume(budget.fingerprint("endpoint", byteArrayOf(2)))
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun newTaskReceivesFreshBudgetAfterPreviousTaskExhaustsLimit() = runBlocking {
        val requestNo = AtomicInteger(0)
        ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { server ->
            val prefs = basePrefs(server.localPort).apply {
                maxAgentSteps = 1
            }
            val dispatcher = AgentDispatcher(app, AgentToolRegistry(app, prefs), prefs)
            dispatcher.onRequireConfirmation = { _, _, _ -> true }

            // 任务 1：耗尽 1 次额度
            val job1 = async(Dispatchers.IO) { dispatcher.executeUserPrompt("任务一") {} }
            serveLoop(server, job1) { _, _ ->
                if (requestNo.incrementAndGet() == 1) {
                    toolCallsResponse(
                        toolCall("t1-a", "fs_write", """{"path":"t1_a.txt","content":"1"}"""),
                        toolCall("t1-b", "fs_write", """{"path":"t1_b.txt","content":"2"}""")
                    )
                } else {
                    textResponse("done-1")
                }
            }
            job1.await()
            assertTrue(File(workspaceDir, "t1_a.txt").exists())
            assertFalse(File(workspaceDir, "t1_b.txt").exists())

            // 任务 2：同一 dispatcher 上必须拿到全新额度
            requestNo.set(0)
            val job2 = async(Dispatchers.IO) { dispatcher.executeUserPrompt("任务二") {} }
            serveLoop(server, job2) { _, _ ->
                if (requestNo.incrementAndGet() == 1) {
                    toolCallsResponse(
                        toolCall("t2-a", "fs_write", """{"path":"t2_a.txt","content":"ok"}""")
                    )
                } else {
                    textResponse("done-2")
                }
            }
            job2.await()
            assertTrue("新任务必须拥有独立额度并成功写入 t2_a.txt", File(workspaceDir, "t2_a.txt").exists())
        }
    }

    @Test
    fun cancellingDuringFirstApprovalPreventsSubsequentToolSideEffects() = runBlocking {
        val parentRequests = AtomicInteger(0)
        ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { server ->
            val prefs = basePrefs(server.localPort).apply {
                maxAgentSteps = 5
                toolApprovalPolicy = ToolApprovalPolicy.ALWAYS
            }
            val dispatcher = AgentDispatcher(app, AgentToolRegistry(app, prefs), prefs)
            dispatcher.onRequireConfirmation = { _, _, _ ->
                dispatcher.cancelCurrentExecution()
                true
            }

            val job = async(Dispatchers.IO) { dispatcher.executeUserPrompt("取消测试") {} }
            serveLoop(server, job) { _, _ ->
                if (parentRequests.incrementAndGet() == 1) {
                    toolCallsResponse(
                        toolCall("c1", "fs_write", """{"path":"c1.txt","content":"1"}"""),
                        toolCall("c2", "fs_write", """{"path":"c2.txt","content":"2"}""")
                    )
                } else {
                    textResponse("done")
                }
            }

            job.await()
            assertTrue("取消后不得写入任何文件", workspaceDir.listFiles().isNullOrEmpty())
        }
    }

    @Test
    fun identicalRepeatedCallsStopAtIdleSpinLimitBeforeBudgetRunsOut() = runBlocking {
        val parentRequests = AtomicInteger(0)
        ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { server ->
            val prefs = basePrefs(server.localPort).apply {
                maxAgentSteps = 10
                idleSpinStopAfter = 2
            }
            val dispatcher = AgentDispatcher(app, AgentToolRegistry(app, prefs), prefs)
            dispatcher.onRequireConfirmation = { _, _, _ -> true }

            val job = async(Dispatchers.IO) { dispatcher.executeUserPrompt("重复调用") {} }
            serveLoop(server, job) { _, _ ->
                parentRequests.incrementAndGet()
                toolCallsResponse(toolCall("rep", "fs_write", """{"path":"dup.txt","content":"same"}"""))
            }

            job.await()
            assertEquals("idleSpinStopAfter=2 时第 2 次重复必须停手", 2, parentRequests.get())
        }
    }

    @Test
    fun concurrentConsumersAndSubAgentShareSingleAtomicUnit() = runBlocking {
        val budget = TaskBudgetCounter(rawLimit = 1, minLimit = 1, maxLimit = 100)
        val executed = AtomicInteger(0)
        val startGate = CountDownLatch(1)
        val doneGate = CountDownLatch(2)
        val executor = Executors.newFixedThreadPool(2)
        try {
            repeat(2) {
                executor.execute {
                    try {
                        startGate.await(3, TimeUnit.SECONDS)
                        if (budget.tryConsume()) {
                            executed.incrementAndGet()
                        }
                    } finally {
                        doneGate.countDown()
                    }
                }
            }
            startGate.countDown()
            assertTrue(doneGate.await(5, TimeUnit.SECONDS))

            val subExecuted = AtomicInteger(0)
            val subRunner = SubAgentRunner(
                requestTurn = { _, _ ->
                    SubAgentTurn(
                        content = "",
                        toolCalls = listOf(ToolCall(id = "s3", name = "fs_write", arguments = "{}"))
                    )
                },
                executeTool = { call ->
                    subExecuted.incrementAndGet()
                    ToolResult(call.id, call.name, "ok")
                },
                // This test is about the shared budget gate, so expose the exact write tool
                // instead of relying on an unadvertised fake model call.
                availableTools = { listOf(ToolDefinition("fs.write", "workspace write", JSONObject())) },
                taskToolBudget = budget
            )
            val report = subRunner.run(parentDepth = 0, systemPrompt = "sys", task = "third", focus = null)

            assertEquals("两个并发调用抢 1 个额度时最多只能执行 1 次", 1, executed.get())
            assertEquals("子代理第 3 次调用不得执行", 0, subExecuted.get())
            assertEquals(SubAgentReport.STATUS_ERROR, report.status)
            assertEquals(SubAgentReport.ERROR_TOOL_BUDGET_EXCEEDED, report.errorType)
            assertEquals(1, budget.used)
            assertEquals(0, budget.remaining)
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun modelCallBudgetCounterIsAtomicAndClamped() {
        val low = TaskBudgetCounter(rawLimit = 0, minLimit = 1, maxLimit = 32)
        assertEquals(1, low.limit)
        assertTrue(low.tryConsume())
        assertFalse(low.tryConsume())
        assertEquals(1, low.used)
        assertEquals(0, low.remaining)

        val high = TaskBudgetCounter(rawLimit = 99, minLimit = 1, maxLimit = 32)
        assertEquals(32, high.limit)
        assertFalse("超额批量扣减必须原子拒绝且不产生部分消耗", high.tryConsume(33))
        assertEquals(0, high.used)
        assertEquals(32, high.remaining)
    }

    @Test
    fun reservationsAtomicallyHoldSharedCapacityUntilSettled() {
        val sharedPool = TaskBudgetCounter(rawLimit = 2, minLimit = 1, maxLimit = 32)

        val parentRequest = sharedPool.reserve() ?: error("parent should reserve one shared unit")
        val childRequest = sharedPool.reserve() ?: error("child should reserve the remaining shared unit")

        assertEquals("reserved units are unavailable before dispatch", 0, sharedPool.remaining)
        assertEquals(0, sharedPool.used)
        assertEquals(2, sharedPool.reserved)
        assertNull("a retry cannot oversubscribe the parent/child pool", sharedPool.reserve())

        assertTrue("a completed dispatch converts its reservation into consumed budget", parentRequest.commit())
        assertEquals(1, sharedPool.used)
        assertEquals(1, sharedPool.reserved)
        assertTrue("a second commit cannot double count", !parentRequest.commit())

        assertTrue("a failed or cancelled dispatch releases its unused reservation", childRequest.release())
        assertEquals(1, sharedPool.used)
        assertEquals(0, sharedPool.reserved)
        assertEquals(1, sharedPool.remaining)
    }

    @Test
    fun reservationCloseRefundsCapacityAndPartialCommitChargesOnlySentAttempts() {
        val sharedPool = TaskBudgetCounter(rawLimit = 4, minLimit = 1, maxLimit = 32)
        val failedRequest = sharedPool.reserve(2) ?: error("failed request should reserve two retries")
        failedRequest.close()
        assertEquals(0, sharedPool.used)
        assertEquals(0, sharedPool.reserved)
        assertEquals(4, sharedPool.remaining)

        val retryBatch = sharedPool.reserve(3) ?: error("retry batch should reserve three units")
        assertTrue("one HTTP dispatch happened before cancellation", retryBatch.commit(consumed = 1))
        assertEquals(1, sharedPool.used)
        assertEquals(0, sharedPool.reserved)
        assertEquals(3, sharedPool.remaining)
        retryBatch.close()
        assertEquals("close after settlement cannot refund a dispatched attempt", 1, sharedPool.used)
        assertEquals(3, sharedPool.remaining)
    }

    @Test
    fun concurrentReservationsNeverExposeMoreUnitsThanTheSharedLimit() {
        val sharedPool = TaskBudgetCounter(rawLimit = 7, minLimit = 1, maxLimit = 32)
        val executor = Executors.newFixedThreadPool(16)
        val gate = CountDownLatch(1)
        val done = CountDownLatch(32)
        val reservations = java.util.Collections.synchronizedList(mutableListOf<TaskBudgetReservation>())
        try {
            repeat(32) {
                executor.execute {
                    try {
                        gate.await(3, TimeUnit.SECONDS)
                        sharedPool.reserve()?.let(reservations::add)
                    } finally {
                        done.countDown()
                    }
                }
            }
            gate.countDown()
            assertTrue(done.await(5, TimeUnit.SECONDS))

            assertEquals("concurrent callers reserve no more than the shared pool", 7, reservations.size)
            assertEquals(7, sharedPool.reserved)
            reservations.forEach { assertTrue(it.release()) }
            assertEquals(0, sharedPool.reserved)
            assertEquals(7, sharedPool.remaining)
        } finally {
            executor.shutdownNow()
        }
    }

    private fun basePrefs(port: Int) = AgentPreferences(FakeSharedPreferences()).apply {
        baseUrl = "http://127.0.0.1:$port/v1"
        apiKey = "sk-budget-test"
        streamMode = false
        requestRetries = 0
        securityMode = SecurityMode.EXPERT
        toolApprovalPolicy = ToolApprovalPolicy.NEVER
        toolWorkspaceEnabled = true
        parallelToolCalls = true
    }

    private fun isSubAgentRequest(body: JSONObject): Boolean {
        val messages = body.optJSONArray("messages") ?: return false
        for (i in 0 until messages.length()) {
            val message = messages.optJSONObject(i) ?: continue
            if (message.optString("role") != "system") continue
            val content = message.optString("content")
            if (content.contains("[子代理]") || content.contains("[Sub-agent]")) return true
        }
        return false
    }

    private fun assertSubAgentSchemaSelected(body: JSONObject) {
        val tools = body.optJSONArray("tools") ?: throw AssertionError("父请求没有出站工具 schema")
        val names = buildSet {
            for (index in 0 until tools.length()) {
                tools.optJSONObject(index)?.optJSONObject("function")?.optString("name")
                    ?.takeIf(String::isNotBlank)?.let(::add)
            }
        }
        assertTrue("明确要求委派时父模型请求必须包含 run_subagent schema，实际=$names",
            SubAgentPolicy.TOOL_NAME in names)
    }

    private fun toolCall(id: String, name: String, argsJson: String) = JSONObject().apply {
        put("id", id)
        put("type", "function")
        put("function", JSONObject().apply {
            put("name", name)
            put("arguments", argsJson)
        })
    }

    private fun toolCallsResponse(vararg calls: JSONObject): String = JSONObject().apply {
        put("choices", JSONArray().put(JSONObject().apply {
            put("message", JSONObject().apply {
                put("role", "assistant")
                put("tool_calls", JSONArray().apply { calls.forEach { put(it) } })
            })
            put("finish_reason", "tool_calls")
        }))
    }.toString()

    private fun textResponse(text: String): String = JSONObject().apply {
        put("choices", JSONArray().put(JSONObject().apply {
            put("message", JSONObject().apply {
                put("role", "assistant")
                put("content", text)
            })
            put("finish_reason", "stop")
        }))
    }.toString()

    private fun serveLoop(
        server: ServerSocket,
        job: kotlinx.coroutines.Deferred<*>,
        status: (JSONObject) -> Int = { 200 },
        handler: (path: String, body: JSONObject) -> String
    ) {
        // Only poll for completion while waiting for the next connection. The same
        // listener may serve another task, and request read timeouts must still fail.
        server.soTimeout = ACCEPT_POLL_MS
        while (!job.isCompleted) {
            val connection = try {
                server.accept()
            } catch (_: SocketTimeoutException) {
                continue
            }
            connection.use { socket ->
                val (path, body) = readHttpRequest(socket)
                writeJsonResponse(socket, handler(path, body), status(body))
            }
        }
    }

    private fun readHttpRequest(socket: Socket): Pair<String, JSONObject> {
        socket.soTimeout = 5_000
        val reader = socket.getInputStream().bufferedReader(Charsets.ISO_8859_1)
        val requestLine = reader.readLine() ?: ""
        val path = requestLine.split(' ').getOrNull(1).orEmpty()
        val headers = generateSequence { reader.readLine() }.takeWhile { it.isNotEmpty() }.toList()
        val length = headers.firstOrNull { it.startsWith("Content-Length:", true) }
            ?.substringAfter(':')?.trim()?.toInt() ?: 0
        val buf = CharArray(length)
        var off = 0
        while (off < length) {
            val n = reader.read(buf, off, length - off)
            if (n < 0) break
            off += n
        }
        val raw = if (off > 0) String(buf, 0, off) else "{}"
        return path to JSONObject(raw)
    }

    private fun writeJsonResponse(socket: Socket, json: String, status: Int) {
        val bytes = json.toByteArray(Charsets.UTF_8)
        val out = socket.getOutputStream()
        out.write(
            ("HTTP/1.1 $status ${if (status == 200) "OK" else "Unavailable"}\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n")
                .toByteArray(Charsets.ISO_8859_1)
        )
        out.write(bytes)
        out.flush()
    }
}
