package com.example.myapplication.agent

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/** 一次模型轮次的产物：正文 + 思考 + 要执行的工具。子代理与主循环共用这一形状。 */
data class SubAgentTurn(
    val content: String,
    val reasoning: String = "",
    val toolCalls: List<ToolCall> = emptyList(),
    val syntheticToolIds: Boolean = false,
)

/**
 * 子代理的执行回执。纯 Kotlin 结构，落 JSON 只发生在工具层边界（[toJson]）。
 * status 只有 success / error 两档：失败一律走 error + error_type，绝不把异常抛给调用方。
 */
data class SubAgentReport(
    val status: String,
    val summary: String,
    val toolCalls: Int,
    val elapsedMs: Long,
    val errorType: String? = null,
    val message: String? = null
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("status", status)
        put("summary", summary)
        put("tool_calls", toolCalls)
        put("elapsed_ms", elapsedMs)
        errorType?.let { put("error_type", it) }
        message?.let { put("message", it) }
    }

    companion object {
        const val STATUS_SUCCESS = "success"
        const val STATUS_ERROR = "error"

        const val ERROR_CANCELLED = "cancelled"
        const val ERROR_TIMEOUT = "timeout"
        const val ERROR_DEPTH = "depth_exceeded"
        const val ERROR_REQUEST = "request_failed"
        const val ERROR_IDLE_SPIN = "idle_spin"
        const val ERROR_INVALID_TASK = "invalid_task"
        const val ERROR_TOOL_BUDGET_EXCEEDED = StepBudgetGate.ERROR_TOOL_BUDGET_EXCEEDED
        const val ERROR_MODEL_CALL_BUDGET_EXCEEDED = StepBudgetGate.ERROR_MODEL_CALL_BUDGET_EXCEEDED
    }
}

/**
 * 子代理的嵌套 agent 循环。
 *
 * 上下文隔离：自己持有一份 history（system + task），全程不碰主对话的 conversationHistory，
 * 只把最终结论作为 [SubAgentReport] 交回去；工具集由调用方按"去掉 run_subagent"给出。
 * 清单只是"告知"，执行侧另有一道硬拒：模型自造 run_subagent 时不许落到执行层，
 * 否则 [SubAgentPolicy.MAX_DEPTH] 会被执行侧的 parentDepth 常量绕过。
 * 轮数：与主循环共用 [AgentLoopPolicy]，无上限，靠取消 / 能量提示 / 空转检测 / 超时退出。
 */
class SubAgentRunner(
    private val requestTurn: suspend (history: List<ChatMessage>, tools: List<ToolDefinition>) -> SubAgentTurn,
    private val executeTool: suspend (call: ToolCall) -> ToolResult,
    private val availableTools: () -> List<ToolDefinition>,
    private val isCancelled: () -> Boolean = { false },
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
    private val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    /** 空转收口阈值，来自设置项 idle_spin_stop_after；子代理与主循环共用同一份判据。 */
    private val idleSpinStopAfter: Int = AgentLoopPolicy.IDLE_SPIN_STOP_AFTER,
    /** 子代理最大层数，来自设置项 subagent_max_depth。 */
    private val subagentMaxDepth: Int = SubAgentPolicy.MAX_DEPTH,
    /** 与父任务共享的工具调用额度；为空时保持独立运行（供单测兼容）。 */
    private val taskToolBudget: TaskBudgetCounter? = null,
    private val sharedRemainingMs: (() -> Long)? = null,
    private val sharedToolClaim: ((ToolCall, Boolean, Boolean) -> String?)? = null,
) {
    internal val effectiveMaxDepth: Int
        get() = clampMaxDepth(subagentMaxDepth)

    internal val effectiveIdleSpinLimit: Int
        get() = clampIdleSpinLimit(idleSpinStopAfter)
    suspend fun run(
        parentDepth: Int,
        systemPrompt: String,
        task: String,
        focus: String?
    ): SubAgentReport {
        val startedAt = clock()
        if (!SubAgentPolicy.depthAllowed(parentDepth, subagentMaxDepth)) {
            return errorReport(
                type = SubAgentReport.ERROR_DEPTH,
                message = "子代理里不能再开子代理（最大深度 " + SubAgentPolicy.MAX_DEPTH + "）",
                executed = 0,
                startedAt = startedAt
            )
        }
        val trimmedTask = task.trim()
        if (trimmedTask.isEmpty()) {
            return errorReport(
                type = SubAgentReport.ERROR_INVALID_TASK,
                message = "子任务描述不可为空",
                executed = 0,
                startedAt = startedAt
            )
        }

        // 子代理自己的上下文：system + task，主对话一条都不进来
        val history = mutableListOf(
            ChatMessage(role = AgentRole.SYSTEM, content = systemPrompt),
            ChatMessage(role = AgentRole.USER, content = taskPrompt(trimmedTask, focus))
        )
        val tools = availableTools().filter { it.name != SubAgentPolicy.TOOL_NAME }

        val executedCounter = intArrayOf(0)
        val ledger = ToolDispatchLedger()
        val remainingMs = remaining(startedAt)
        return withTimeoutOrNull(remainingMs) { loop(history, tools, startedAt, executedCounter, ledger) }
            ?: timedOut(executedCounter[0], startedAt)
    }

    private fun remaining(startedAt: Long): Long =
        (sharedRemainingMs?.invoke() ?: (timeoutMs - (clock() - startedAt))).coerceAtLeast(0L)

    private fun timedOut(executed: Int, startedAt: Long) = errorReport(
        type = SubAgentReport.ERROR_TIMEOUT,
        message = "本次任务的子代理总时限已到",
        executed = executed,
        startedAt = startedAt
    )

    private suspend fun loop(
        history: MutableList<ChatMessage>,
        tools: List<ToolDefinition>,
        startedAt: Long,
        executedCounter: IntArray,
        ledger: ToolDispatchLedger,
    ): SubAgentReport {
        var executed = 0
        var consecutiveToolTurns = 0
        var energyHinted = false
        var lastNudgeSig: String? = null
        val spinDetector = IdleSpinDetector(idleSpinStopAfter)

        // 同步 I/O 可能跨过截止时间才返回，不能依赖下一次挂起才检查取消。
        suspend fun stopIfNeeded(): SubAgentReport? {
            currentCoroutineContext().ensureActive()
            if (isCancelled()) return cancelled(executed, startedAt)
            if (remaining(startedAt) <= 0L) return timedOut(executed, startedAt)
            return null
        }

        // 无轮数上限：退出只看取消 / 无工具 / 异常 / 提示后空转 / 超时
        while (true) {
            stopIfNeeded()?.let { return it }
            val turn = try {
                requestTurn(history.toList(), tools)
            } catch (e: CancellationException) {
                throw e
            } catch (e: ModelCallRejected) {
                return errorReport(e.errorType, e.message, executed, startedAt)
            } catch (e: Exception) {
                stopIfNeeded()?.let { return it }
                return errorReport(
                    type = SubAgentReport.ERROR_REQUEST,
                    message = e.message ?: "子代理模型请求失败",
                    executed = executed,
                    startedAt = startedAt
                )
            }

            stopIfNeeded()?.let { return it }
            val batch = ledger.normalize(turn.toolCalls)
            val calls = batch.calls
            if (calls.isEmpty()) {
                // 模型不再要工具：这就是子代理的最终结论
                return SubAgentReport(
                    status = SubAgentReport.STATUS_SUCCESS,
                    summary = turn.content.trim().ifEmpty { "子代理已完成任务，但没有给出文字结论" },
                    toolCalls = executed,
                    elapsedMs = clock() - startedAt
                )
            }

            history.add(
                ChatMessage(
                    role = AgentRole.ASSISTANT,
                    content = turn.content.ifBlank { null },
                    toolCalls = calls
                )
            )
            val spin = spinDetector.observe(AgentLoopPolicy.signatureOf(calls))

            for (call in calls) {
                stopIfNeeded()?.let { return it }
                val conflict = call.id in batch.conflictingIds
                val refused = if (sharedToolClaim != null) sharedToolClaim.invoke(call, conflict, turn.syntheticToolIds)
                    else ledger.claim(call, conflict, turn.syntheticToolIds)
                if (refused != null) {
                    history += ChatMessage(AgentRole.TOOL, ToolDispatchLedger.refusal(refused),
                        toolCallId = call.id, name = call.name, toolError = true)
                    continue
                }
                // 深度契约的执行侧兜底：清单里没有 run_subagent 只是"不再告知模型"，
                // 模型自造工具名（或工具回执里夹带的诱导）不会被提示词拦下，而 executeTool
                // 那一侧的子代理没有深度概念 —— 不在这里拒，嵌套派发会以 parentDepth = 0 跑起来。
                if (call.name == SubAgentPolicy.TOOL_NAME) {
                    history.add(
                        ChatMessage(
                            role = AgentRole.TOOL,
                            content = depthRefusalJson(),
                            toolCallId = call.id,
                            name = call.name
                        )
                    )
                    continue
                }
                if (taskToolBudget != null && !taskToolBudget.tryConsume()) {
                    return errorReport(
                        type = SubAgentReport.ERROR_TOOL_BUDGET_EXCEEDED,
                        message = StepBudgetGate.haltMessage(
                            taskToolBudget.used,
                            taskToolBudget.limit
                        ),
                        executed = executed,
                        startedAt = startedAt
                    )
                }
                val result = try {
                    executeTool(call)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: ModelCallRejected) {
                    return errorReport(e.errorType, e.message, executed, startedAt)
                } catch (e: Exception) {
                    // 单个工具炸了不掐死子代理：把错误回执喂回去，让它换路子
                    ToolResult(
                        toolCallId = call.id,
                        toolName = call.name,
                        output = toolFailureJson(e),
                        isError = true
                    )
                }
                executed += 1
                executedCounter[0] = executed
                stopIfNeeded()?.let { return it }
                history.add(
                    ChatMessage(
                        role = AgentRole.TOOL,
                        content = result.output,
                        toolCallId = result.toolCallId,
                        name = result.toolName
                    )
                )
            }

            consecutiveToolTurns += 1
            if (AgentLoopPolicy.shouldInjectEnergyHint(consecutiveToolTurns, energyHinted)) {
                energyHinted = true
                // 与主循环同一注入方式：请求侧只取第一条 system，因此这里用带前缀的 user 消息
                history.add(
                    ChatMessage(
                        role = AgentRole.USER,
                        content = AgentLoopPolicy.energyHintText(consecutiveToolTurns)
                    )
                )
            }
            if (spin == IdleSpinDecision.CONTINUE) {
                lastNudgeSig = null
            } else if (spin == IdleSpinDecision.NUDGE) {
                val sig = AgentLoopPolicy.signatureOf(calls)
                if (lastNudgeSig != sig) {
                    lastNudgeSig = sig
                    history.add(
                        ChatMessage(
                            role = AgentRole.USER,
                            content = AgentLoopPolicy.idleSpinText(
                                calls.first().name,
                                AgentLoopPolicy.IDLE_SPIN_NUDGE_AFTER
                            )
                        )
                    )
                }
            }
            if (spin == IdleSpinDecision.STOP) {
                return errorReport(
                    type = SubAgentReport.ERROR_IDLE_SPIN,
                    message = "子代理连续 " + effectiveIdleSpinLimit + " 次重复同一份调用，已收口",
                    executed = executed,
                    startedAt = startedAt
                )
            }
        }
    }

    private fun cancelled(executed: Int, startedAt: Long) = errorReport(
        type = SubAgentReport.ERROR_CANCELLED,
        message = "任务已被主人终止",
        executed = executed,
        startedAt = startedAt
    )

    private fun errorReport(type: String, message: String, executed: Int, startedAt: Long) =
        SubAgentReport(
            status = SubAgentReport.STATUS_ERROR,
            summary = "",
            toolCalls = executed,
            elapsedMs = clock() - startedAt,
            errorType = type,
            message = message
        )

    /**
     * 子代理企图再开子代理时的结构化回执：明确拒绝并说明原因，不是静默丢弃。
     *
     * 与 [toolFailureJson] 同一条纪律：回执必须是非空文本。序列化拿不到内容（宿主 org.json
     * 退化时）就降级成一行纯文本，绝不把 null 塞进 ChatMessage。
     */
    private fun depthRefusalJson(): String {
        val detail = runCatching {
            JSONObject().apply {
                put("status", "error")
                put("error_type", SubAgentReport.ERROR_DEPTH)
                put("message", "子代理里不能再开子代理（最大深度 " + SubAgentPolicy.MAX_DEPTH + "），本次调用未执行")
                put("recovery_hint", "自己把这件事查清再给结论；确实需要再派一层时，把理由写进结论交回主对话")
            }.toString()
        }.getOrNull()
        return detail?.takeIf { it.isNotBlank() }
            ?: ("tool_refused: " + SubAgentReport.ERROR_DEPTH + " 子代理里不能再开子代理（最大深度 " +
                SubAgentPolicy.MAX_DEPTH + "）")
    }

    private fun taskPrompt(task: String, focus: String?): String {
        val trimmedFocus = focus?.trim().orEmpty()
        return if (trimmedFocus.isEmpty()) task else task + "\n\n[只关注]\n" + trimmedFocus
    }

    private fun toolFailureJson(e: Exception): String {
        val detail = runCatching {
            JSONObject().apply {
                put("status", "error")
                put("error_type", e.javaClass.simpleName)
                put("message", e.message ?: "子代理工具执行故障")
                put("recovery_hint", "换一条路径或直接给出结论")
            }.toString()
        }.getOrNull()
        // 回执必须是非空文本：序列化拿不到内容就降级成一行纯文本，绝不把 null 塞进 ToolResult
        return detail?.takeIf { it.isNotBlank() }
            ?: ("tool_failed: " + e.javaClass.simpleName + " " + (e.message ?: ""))
    }

    companion object {
        /** 单个子代理的整体时限：超时返回结构化错误，不把调用方吊死。 */
        const val DEFAULT_TIMEOUT_MS = 120_000L

        const val MIN_DEPTH = 0
        const val MAX_DEPTH_LIMIT = 3
        const val MIN_IDLE_SPIN_LIMIT = AgentLoopPolicy.MIN_IDLE_SPIN_STOP
        const val MAX_IDLE_SPIN_LIMIT = AgentLoopPolicy.MAX_IDLE_SPIN_STOP

        fun clampMaxDepth(raw: Int): Int = raw.coerceIn(MIN_DEPTH, MAX_DEPTH_LIMIT)

        fun clampIdleSpinLimit(raw: Int): Int = raw.coerceIn(MIN_IDLE_SPIN_LIMIT, MAX_IDLE_SPIN_LIMIT)
    }
}
