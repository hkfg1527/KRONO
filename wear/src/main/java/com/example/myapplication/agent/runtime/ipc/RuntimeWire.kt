package com.example.myapplication.agent.runtime.ipc

import android.os.Bundle
import android.os.ParcelFileDescriptor
import com.example.myapplication.agent.AgentExecutionState
import com.example.myapplication.agent.AttemptCount
import com.example.myapplication.agent.ModelAttemptReceipt
import org.json.JSONArray
import com.example.myapplication.agent.ChatMessage
import com.example.myapplication.agent.TaskStatus
import com.example.myapplication.agent.ApprovalVisualState
import com.example.myapplication.agent.ChatSession
import com.example.myapplication.agent.contract.ConversationBlock
import com.example.myapplication.agent.contract.RiskAssessment
import com.example.myapplication.agent.contract.RiskLevel
import com.example.myapplication.agent.runtime.AgentRuntimeSnapshot
import com.example.myapplication.agent.runtime.RuntimePendingApproval
import com.example.myapplication.agent.runtime.TaskRuntimeState
import com.example.myapplication.agent.runtime.toolResults
import com.example.myapplication.agent.session.SessionCodec
import com.example.myapplication.agent.session.SessionSnapshotLimitException
import com.example.myapplication.agent.session.SessionSaveIssue
import java.io.File
import org.json.JSONObject

internal fun IpcLease.bundle() = Bundle().apply {
    putString("generation", generation)
    putString("token", token)
    putInt("version", version)
    putLong("expiresAt", expiresAtMs)
}

internal fun Bundle.lease() = IpcLease(
    getString("generation").orEmpty(), getString("token").orEmpty(), getInt("version"), getLong("expiresAt")
)

/** Unlinked descriptor: no Binder buffer blow-up or saved conversation copy on disk. */
internal fun writeRuntimePayload(directory: File, bytes: ByteArray): ParcelFileDescriptor {
    val temp = File.createTempFile("runtime-", ".ipc", directory)
    try {
        temp.writeBytes(bytes)
        return ParcelFileDescriptor.open(temp, ParcelFileDescriptor.MODE_READ_ONLY)
    } finally {
        temp.delete()
    }
}

internal fun readRuntimePayload(fd: ParcelFileDescriptor, limit: Int): ByteArray =
    ParcelFileDescriptor.AutoCloseInputStream(fd).use { stream ->
        // Only a sealed-ish regular temporary file is accepted; a peer cannot hold an IPC thread on a pipe.
        val size = fd.statSize
        require(size in 0L..limit.toLong())
        val bytes = ByteArray(size.toInt())
        java.io.DataInputStream(stream).readFully(bytes)
        bytes
    }

internal object RuntimeWire {
    const val MAX_SNAPSHOT = 768 * 1024
    const val MAX_IMAGES = 4 * 1024 * 1024
    private const val MAX_LIVE_TASKS = 3
    private const val MAX_ID_CHARS = 1_024
    private const val MAX_TOOL_NAME = 128
    internal fun approvalDetailsDisplayable(approval: RuntimePendingApproval): Boolean =
        com.example.myapplication.agent.runtime.approvalContentDisplayable(approval)

    fun snapshot(state: AgentRuntimeSnapshot): ByteArray {
        val active = state.activeSession
        // Required ids must not be truncated: changing an identity could authorize another task.
        val live = state.tasks.values.filter { it.isExecuting || it.pendingApproval != null }
        require(live.size <= MAX_LIVE_TASKS)
        val mandatory = (live.map { it.sessionId } + active.id).toSet()
        // StateFlow and the Binder invalidation channel are conflated on
        // purpose. Retain a fixed number of terminal metadata rows so a
        // sibling finishing between reads is not mistaken for idle history.
        val terminal = ArrayList<TaskRuntimeState>(MAX_LIVE_TASKS)
        for (task in state.tasks.values) {
            if (task.terminalOrder <= 0L || task.sessionId in mandatory) continue
            val before = terminal.indexOfFirst { task.terminalOrder > it.terminalOrder }
            if (before >= 0) terminal.add(before, task)
            else if (terminal.size < MAX_LIVE_TASKS) terminal.add(task)
            if (terminal.size > MAX_LIVE_TASKS) terminal.removeAt(terminal.lastIndex)
        }
        val required = mandatory + terminal.map { it.sessionId }
        val approvalRows = JSONObject()
        val tasks = Projection()

        for (id in required) {
            require(id.length in 1..MAX_ID_CHARS)
            val task = state.tasks[id] ?: continue
            val agent = task.agentState
            val row = JSONObject()
                .put("run", task.isExecuting).put("thinking", task.isThinkingActive)
                .put("done", task.isTaskCompleted).put("collapse", task.isApprovalCollapsing)
                .put("timeoutSeq", task.approvalTimeoutSeq).put("doneSeq", task.completionSeq)
                .put("reasonSeq", task.reasoningIgnoredSeq)
                .put("prompt", tasks.tail(agent.prompt, 2_048)).put("thinkingEngine", agent.isThinking)
                .put("tool", agent.isExecutingTool).put("finish", agent.isFinished)
                .put("visual", agent.approvalVisualState.name)
                .put("error", agent.errorMessage?.let { tasks.tail(it, 1_024) })
                .put("modelAttempts", agent.modelAttempts?.let(::encodeAttempts))
                .put("terminalOrder", task.terminalOrder)
                .put("terminalStatus", task.lastTerminalStatus?.name)
                .put("terminalError", task.lastTerminalError?.let { tasks.tail(it, 256) })
            task.pendingApproval?.let { approval ->
                require(approval.requestId.length in 1..MAX_ID_CHARS)
                // A redacted/partial command cannot be approved. Omit the actionable field
                // entirely so older clients fail closed even if a mixed version is running.
                if (task.approvalDetailsUnavailable || !approvalDetailsDisplayable(approval)) {
                    tasks.limited = true
                    row.put("hiddenApproval", approval.requestId)
                } else {
                    row.put("approval", JSONObject().put("id", approval.requestId)
                        .put("tool", approval.toolName).put("command", approval.command)
                        .put("risk", risk(approval.risk)))
                }
            }
            approvalRows.put(id, row)
        }

        // Outer JSON escapes every field separator in the base64 line codec. Budget for
        // two bytes per codec byte, plus measured JSON task metadata and a fixed envelope.
        val taskBytes = approvalRows.toString().toByteArray(Charsets.UTF_8).size
        val sessionBudget = (MAX_SNAPSHOT - taskBytes - 512) / 2
        require(sessionBudget > 0)

        // Keep the standard drawer window when possible, then yield only archived rows
        // to keep required live task identities and the active session available.
        for ((archiveWindow, contentWindow) in listOf(256 to 60, 256 to 20, 96 to 8, 24 to 4, 0 to 1)) {
            val projection = Projection(tasks.limited || state.projectionLimited)
            val chosen = state.sessions.asSequence().filter { it.id !in required && it.id.length in 1..MAX_ID_CHARS }
                .take((archiveWindow - required.size).coerceAtLeast(0)).map { it.id }.toSet() + required
            if (chosen.size < state.sessions.size) projection.limited = true
            val values = state.sessions.asSequence().filter { it.id in chosen }.map { session ->
                val isActive = session.id == active.id
                if (isActive && (session.history.size > contentWindow ||
                        session.conversationBlocks.size > contentWindow)) projection.limited = true
                session.copy(
                    title = projection.tail(session.title, 128),
                    history = if (isActive) session.history.takeLast(contentWindow).map(projection::history) else emptyList(),
                    conversationBlocks = if (isActive) session.conversationBlocks.takeLast(contentWindow)
                        .map(projection::block) else emptyList()
                )
            }.toList()
            val encoded = try {
                SessionCodec.encode(values, active.id, maxImageChars = 0, maxEncodedBytes = sessionBudget)
            } catch (_: SessionSnapshotLimitException) {
                continue
            }
            val bytes = JSONObject().put("sessions", encoded).put("failed", state.sessionSaveFailed)
                .put("projectionLimited", projection.limited)
                .put("storedImagesLimited", state.storedImagesLimited)
                .put("historyRecoveryActive", state.historyRecoveryActive)
                .put("historyReadOnly", state.historyReadOnly)
                .put("saveIssue", state.saveIssue?.name)
                .put("tasks", approvalRows).toString().toByteArray(Charsets.UTF_8)
            if (bytes.size <= MAX_SNAPSHOT) return bytes
        }
        throw SessionSnapshotLimitException()
    }

    fun decode(bytes: ByteArray): AgentRuntimeSnapshot? = runCatching {
        require(bytes.size <= MAX_SNAPSHOT)
        val root = JSONObject(bytes.toString(Charsets.UTF_8))
        val sessions = checkNotNull(SessionCodec.decode(root.getString("sessions")))
        val encodedTasks = root.getJSONObject("tasks")
        val tasks = sessions.sessions.mapNotNull { session ->
            val row = encodedTasks.optJSONObject(session.id) ?: return@mapNotNull null
            val hiddenId = row.optString("hiddenApproval").takeIf(String::isNotBlank)
            val approval = if (hiddenId != null) RuntimePendingApproval(session.id, "",
                RiskAssessment(rememberable = false), requestId = hiddenId)
            else row.optJSONObject("approval")?.let {
                RuntimePendingApproval(session.id, it.getString("tool"), risk(it.getJSONObject("risk")),
                    it.getString("command"), it.getString("id"))
            }
            session.id to TaskRuntimeState(
                sessionId = session.id,
                agentState = AgentExecutionState(
                    prompt = row.getString("prompt"),
                    completedToolResults = session.toolResults(),
                    finalResponse = (session.conversationBlocks.lastOrNull() as? ConversationBlock.Text)
                        ?.takeUnless { it.isUser }?.content.orEmpty(),
                    conversationBlocks = session.conversationBlocks,
                    approvalVisualState = ApprovalVisualState.valueOf(row.getString("visual")),
                    pendingRiskAssessment = approval?.risk,
                    isThinking = row.getBoolean("thinkingEngine"),
                    isExecutingTool = row.getBoolean("tool"),
                    isFinished = row.getBoolean("finish"),
                    errorMessage = row.optString("error").takeIf(String::isNotBlank),
                    modelAttempts = row.optJSONArray("modelAttempts")?.let(::decodeAttempts),
                ),
                isExecuting = row.getBoolean("run"),
                isThinkingActive = row.getBoolean("thinking"),
                isTaskCompleted = row.getBoolean("done"),
                pendingApproval = approval,
                isApprovalCollapsing = row.getBoolean("collapse"),
                approvalTimeoutSeq = row.getLong("timeoutSeq"),
                completionSeq = row.getLong("doneSeq"),
                reasoningIgnoredSeq = row.getLong("reasonSeq"),
                approvalDetailsUnavailable = hiddenId != null,
                terminalOrder = row.optLong("terminalOrder"),
                lastTerminalStatus = row.optString("terminalStatus").let { name -> TaskStatus.entries.firstOrNull { it.name == name } },
                lastTerminalError = row.optString("terminalError").takeIf(String::isNotBlank),
            )
        }.toMap()
        AgentRuntimeSnapshot(sessions.sessions, sessions.activeSessionId, tasks, root.getBoolean("failed"),
            projectionLimited = root.optBoolean("projectionLimited"),
            storedImagesLimited = root.optBoolean("storedImagesLimited"),
            historyRecoveryActive = root.optBoolean("historyRecoveryActive"),
            historyReadOnly = root.optBoolean("historyReadOnly"),
            saveIssue = root.optString("saveIssue").let { code -> SessionSaveIssue.entries.firstOrNull { it.name == code } })
    }.getOrNull()

    private class Projection(var limited: Boolean = false) {
        fun tail(value: String, max: Int): String {
            if (value.length <= max) return value
            limited = true
            var first = value.length - max
            if (Character.isLowSurrogate(value[first])) first++
            return value.substring(first)
        }

        fun history(msg: ChatMessage): ChatMessage {
            val calls = msg.toolCalls.orEmpty()
            if (msg.imageDataUrls.isNotEmpty() || msg.reasoningContent != null || calls.size > 8) limited = true
            // Timeline-only preview. Strip an overlong tool identity/arguments atomically
            // rather than manufacturing a different receipt association.
            val selectedCalls = calls.take(8).mapNotNull { call ->
                if (call.id.length > MAX_ID_CHARS || call.name.length > MAX_TOOL_NAME ||
                    call.arguments.length > 1_024) {
                    limited = true
                    null
                } else call
            }.takeIf { msg.toolCalls != null }
            val selectedId = msg.toolCallId?.takeIf { it.length <= MAX_ID_CHARS }
            if (selectedId != msg.toolCallId) limited = true
            return msg.copy(
                role = tail(msg.role, 64), content = msg.content?.let { tail(it, 2_048) },
                imageDataUrls = emptyList(), imageCount = maxOf(msg.imageCount, msg.imageDataUrls.size),
                reasoningContent = null, toolCalls = selectedCalls, toolCallId = selectedId,
                name = msg.name?.let { tail(it, MAX_TOOL_NAME) }, finishReason = msg.finishReason?.let { tail(it, 64) }
            )
        }

        fun block(block: ConversationBlock) = when (block) {
            is ConversationBlock.Text -> block.copy(id = tail(block.id, MAX_ID_CHARS),
                content = if (block.id.startsWith("owner-review:") && block.content.length > 4_096) {
                    // Preserve the review outcome / completed-round and attempt lines.
                    val prefix = block.content.take(1_024).let {
                        if (it.lastOrNull()?.let(Character::isHighSurrogate) == true) it.dropLast(1) else it
                    }
                    prefix + "\n…\n" + tail(block.content, 4_096 - prefix.length - 3)
                } else tail(block.content, 4_096))
            is ConversationBlock.Thought -> block.copy(id = tail(block.id, MAX_ID_CHARS), reasoning = tail(block.reasoning, 2_048))
            is ConversationBlock.ToolCall -> block.copy(id = tail(block.id, MAX_ID_CHARS),
                toolName = tail(block.toolName, MAX_TOOL_NAME), argsJson = tail(block.argsJson, 2_048),
                resultSummary = block.resultSummary?.let { tail(it, 2_048) })
        }
    }

    private fun encodeAttempts(receipt: ModelAttemptReceipt) = JSONArray().apply {
        for (count in listOf(receipt.primary, receipt.subAgent, receipt.riskNarration,
            receipt.ownerReview, receipt.controlledWorker)) {
            put(count.initial)
            put(count.retry)
        }
    }

    private fun decodeAttempts(values: JSONArray): ModelAttemptReceipt? {
        if (values.length() != 10) return null
        val counts = List(10) { values.optInt(it, -1) }
        if (counts.any { it < 0 }) return null
        fun count(index: Int) = AttemptCount(counts[index], counts[index + 1])
        return ModelAttemptReceipt(count(0), count(2), count(4), count(6), count(8))
    }

    private fun risk(r: RiskAssessment) = JSONObject()
        .put("hard", r.isHardBlocked).put("high", r.isHighRisk).put("summary", r.riskSummary)
        .put("cooldown", r.requireCooldownSeconds).put("what", r.whatItDoes)
        .put("worst", r.worstCase).put("level", r.aiRiskLevel.name)
        .put("command", r.commandText).put("remember", r.rememberable)

    private fun risk(r: JSONObject) = RiskAssessment(
        r.getBoolean("hard"), r.getBoolean("high"), r.getString("summary"), r.getInt("cooldown"),
        r.getString("what"), r.getString("worst"), RiskLevel.valueOf(r.getString("level")),
        r.getString("command"), r.getBoolean("remember")
    )
}
