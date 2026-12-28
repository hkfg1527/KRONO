package com.example.myapplication.agent

import com.example.myapplication.agent.toolbox.DailyPages

import com.example.myapplication.agent.mcp.McpClient
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import com.example.myapplication.agent.toolbox.PocketLists
import com.example.myapplication.agent.toolbox.PageReader
import com.example.myapplication.agent.toolbox.ReminderReceiver
import com.example.myapplication.agent.toolbox.WatchTools
import com.example.myapplication.agent.toolbox.WorkspaceScriptRegistry
import com.example.myapplication.agent.toolbox.WebSearchService
import com.example.myapplication.agent.privilege.ShellJobManager
import com.example.myapplication.agent.privilege.ShellJobStartResult
import com.example.myapplication.agent.contract.AgentMemory
import com.example.myapplication.agent.contract.MemoryFactBook
import com.example.myapplication.agent.contract.SecurityMode
import com.example.myapplication.agent.capability.ScopedToolCapability
import com.example.myapplication.agent.runtime.AgentRunIdentity
import com.example.myapplication.agent.runtime.ToolInvocationContextElement
import com.example.myapplication.agent.mcp.McpToolBinding
import com.example.myapplication.agent.tools.CalendarIntents
import com.example.myapplication.agent.tools.CalendarPolicy
import com.example.myapplication.agent.tools.PlanResult
import com.example.myapplication.agent.tools.WearClockIntents
import com.example.myapplication.agent.tools.WearClockPolicy
import com.example.myapplication.agent.remote.ConsoleJson
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runInterruptible
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.util.regex.Pattern
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * 单工具权限覆写规则：优先于全局 [ToolApprovalPolicy]。
 */
enum class ToolPermissionRule {
    ALLOW,
    ASK,
    DENY;

    companion object {
        fun fromStorage(raw: String?): ToolPermissionRule? =
            values().firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) }
    }
}

/**
 * 手表原生 Agent 工具注册表
 */
class AgentToolRegistry(
    private val context: Context,
    preferences: AgentPreferences? = null,
    private var shellRunner: PrivilegedCommandRunner? = null,
    private val sharedShellJobManager: ShellJobManager? = null,
    private val uiHost: AgentToolRegistry? = null
) {

    private var workspaceScriptRegistryOverride: WorkspaceScriptRegistry? = null

    internal constructor(
        context: Context,
        preferences: AgentPreferences?,
        workspaceScriptRegistry: WorkspaceScriptRegistry,
    ) : this(context, preferences) {
        workspaceScriptRegistryOverride = workspaceScriptRegistry
    }

    private val workspaceScriptRegistry by lazy {
        workspaceScriptRegistryOverride ?: WorkspaceScriptRegistry(File(context.filesDir, WORKSPACE_DIRECTORY))
    }

    private val shellJobManager by lazy {
        val manager = sharedShellJobManager ?: ShellJobManager(
            workspaceRoot = File(context.filesDir, WORKSPACE_DIRECTORY),
            rootAvailable = {
                preferences?.rootChannel != RootChannel.OFF &&
                    (shellRunner as? PrivilegeShellRunner)?.rootAvailable == true
            },
            rootExecutor = { command, timeoutMs ->
                val runner = shellRunner ?: return@ShellJobManager ShellRun(
                    command = command,
                    exitCode = -1,
                    stdout = "",
                    stderr = "特权执行层尚未接线",
                    backend = "UNAVAILABLE"
                )
                runner.runRoot(command, timeoutMs)
            },
        )
        manager.openSession()
    }

    internal fun closeShellSession() = shellJobManager.close()

    /**
     * 偏好与特权执行器都支持后接：MainActivity 先造注册表再交给调度器，
     * 调度器拿到真实 AgentPreferences 后一次绑上，工具清单与审批链路才完整。
     */
    private var preferences: AgentPreferences? = preferences

    /** Shared metadata-only audit ledger. Standalone registries can bind a test or host-owned store. */
    private var auditLogStore: AuditLogSink? = null
    private var toolInvocationJournal: ToolInvocationJournal? = null
    private val preparedInvocationPermits = ConcurrentHashMap<String, PreparedToolInvocationPermit>()

    fun bindAuditLogStore(value: AuditLogSink) {
        auditLogStore = value
        toolInvocationJournal = value as? ToolInvocationJournal
    }

    fun bindPreferences(value: AgentPreferences) {
        preferences = value
    }

    fun bindShellRunner(runner: PrivilegedCommandRunner) {
        shellRunner = runner
    }

    /**
     * 长期记忆仓储由调度器注入：写入方与系统提示词的重建必须落在**同一个**仓储上，
     * 否则 remember_fact 写进去的内容要等冷启动才会进上下文。
     */
    private var memory: AgentMemory? = null

    fun bindMemory(value: AgentMemory) {
        memory = value
    }

    /**
     * run_subagent 的执行体由调度器注入：嵌套循环需要网络层与工具执行层，注册表自己不具备。
     * 参数 parentDepth 由调用方给（顶层循环恒为 0），子代理能否再下钻由 SubAgentPolicy 判定。
     */
    private var subAgentRunner: (suspend (task: String, focus: String?, parentDepth: Int) -> JSONObject)? = null
    private var subAgentRunnerWithIdentity:
        (suspend (task: String, focus: String?, parentDepth: Int, parentInvocationId: String?) -> JSONObject)? = null

    fun bindSubAgentRunner(runner: suspend (task: String, focus: String?, parentDepth: Int) -> JSONObject) {
        subAgentRunner = runner
    }

    fun bindSubAgentRunnerWithIdentity(
        runner: suspend (task: String, focus: String?, parentDepth: Int, parentInvocationId: String?) -> JSONObject,
    ) {
        subAgentRunnerWithIdentity = runner
    }

    /**
     * MCP 远端工具：开关关闭时清单里一个都没有，也不会发起任何连接；
     * 开关打开时后台做一次 initialize + tools/list，远端工具以 mcp_ 前缀进本地清单。
     * 懒建：绑定前 preferences 还是空，构造顺序不影响这里的判定。
     */
    internal val mcpTools: McpToolBinding by lazy {
        McpToolBinding(
            endpointSource = { preferences?.mcpEndpoint ?: "" },
            enabledSource = { preferences?.isMcpEnabled ?: false },
            maxToolPages = preferences?.mcpMaxToolPages ?: McpClient.MAX_TOOL_PAGES,
            extraHeadersSource = {
                com.example.myapplication.agent.net.NetworkGate.parseHeadersJson(preferences?.mcpHeadersJson)
            },
            wifiAllowedSource = {
                preferences?.wifiOnlyRequests != true ||
                    com.example.myapplication.agent.net.NetworkGate.hasWifiNetwork(context)
            },
            maxToolPagesSource = { preferences?.mcpMaxToolPages ?: McpClient.MAX_TOOL_PAGES },
            disabledToolsSource = { parseDisabledMcpTools() }
        )
    }

    // 观察外部配置或 UI 变化的回调
    @Volatile var onMatrixDensityChange: ((spacingDp: Float) -> Unit)? = null
        get() = field ?: uiHost?.onMatrixDensityChange
    @Volatile var onPowerModeChange: ((ultraSaving: Boolean) -> Unit)? = null
        get() = field ?: uiHost?.onPowerModeChange

    /**
     * 把 intent 交给系统界面（闹钟 / 倒计时）的通道。
     *
     * 注册表只拿到 applicationContext，而 `startActivity` 必须主线程且最好有 Activity 栈，
     * 所以由 MainActivity 注入：返回 null = 已派发；返回非 null = 失败原因原文。
     * 不注入时工具回 `ui_unavailable`，而不是假装成功 —— 谎报成功会让模型以为闹钟建好了。
     */
    @Volatile var onLaunchIntent: ((Intent) -> String?)? = null
        get() = field ?: uiHost?.onLaunchIntent

    /**
     * 获取所有支持导出的工具列表 (符合 OpenAI / LLM JSON Schema)
     */
    fun getToolDefinitions(refreshRemote: Boolean = true): List<ToolDefinition> {
        val all = mutableListOf<ToolDefinition>()
        all.add(workspaceReadToolDefinition())
        all.add(workspaceWriteToolDefinition())
        all.add(workspaceEditToolDefinition())
        all.add(workspaceGrepToolDefinition())
        all.add(workspaceGlobToolDefinition())

        val rules = parseToolRules()
        all.addAll(WatchTools.definitions { enabled(it) && rules[it] != ToolPermissionRule.DENY &&
            (it != "root_diagnose" || rules[ShellPolicy.TOOL_RUN_SHELL] != ToolPermissionRule.DENY) })
        // Compatibility metadata for legacy clients. Only device goes to the model.
        if (enabled("get_device_status")) {
            all.add(ToolDefinition("get_device_status", "读取电池状态",
                JSONObject().apply { put("type", "object"); put("properties", JSONObject()) }))
        }
        all.removeAll { !enabled(it.name) }

        // 检索工具按两个独立开关裁剪：本地检索与 Provider 托管检索各管各的
        val searches = SearchToolGate.exposedSearches(
            localEnabled = preferences?.toolWebSearchEnabled ?: true,
            providerManagedEnabled = preferences?.providerManagedSearchEnabled
                ?: AgentPreferences.DEFAULT_PROVIDER_MANAGED_SEARCH
        )

        if (SearchToolGate.TOOL_LOCAL_SEARCH in searches) {
            all.add(
                ToolDefinition(
                    name = "web_search",
                    description = "查询 DuckDuckGo 即时答案和相关主题，返回可用来源链接。无摘要时不代表没有相关网页。",
                    parametersSchema = JSONObject().apply {
                        put("type", "object")
                        val props = JSONObject()
                        val queryProp = JSONObject().apply {
                            put("type", "string")
                            put("description", "精确简练的搜索关键词")
                        }
                        props.put("query", queryProp)
                        props.put("fetch_top", JSONObject().apply {
                            put("type", "integer")
                            put("description", "可选，0..2，顺带按公开 HTTPS 安全规则抓取前 N 条去重来源的可读摘要")
                        })
                        put("properties", props)
                        put("required", JSONArray(listOf("query")))
                    }
                )
            )
        }

        if (SearchToolGate.TOOL_PROVIDER_SEARCH in searches) {
            all.add(
                ToolDefinition(
                    name = SearchToolGate.TOOL_PROVIDER_SEARCH,
                    description = "Provider 托管检索。当前没有托管端点，仅在允许本地检索时使用本地检索兜底，" +
                        "否则返回不可用。回执中的 search_route 标明实际路径。",
                    parametersSchema = JSONObject().apply {
                        put("type", "object")
                        val props = JSONObject()
                        props.put(
                            "query",
                            JSONObject().apply {
                                put("type", "string")
                                put("description", "精确简练的搜索关键词")
                            }
                        )
                        put("properties", props)
                        put("required", JSONArray(listOf("query")))
                    }
                )
            )
        }

        // 闹钟 / 倒计时：真正的"谁负责响"是系统时钟应用，本应用只提交一次 intent。
        // 参数在 WearClockPolicy 里校验成数字，这里只拼 schema；替身与失败路径见 executeSetAlarm。
        if (preferences?.toolClockEnabled ?: true) {
            all.add(
                ToolDefinition(
                    name = WearClockPolicy.TOOL_SET_ALARM,
                    description = "给手表设定闹钟：交给系统时钟应用创建，默认跳过确认界面直接建；是否真的响由系统时钟负责，本工具只保证已提交。",
                    parametersSchema = JSONObject().apply {
                        put("type", "object")
                        val props = JSONObject()
                        props.put("hour", JSONObject().apply {
                            put("type", "integer")
                            put("minimum", 0)
                            put("maximum", 23)
                            put("description", "24 小时制的时，0~23")
                        })
                        props.put("minute", JSONObject().apply {
                            put("type", "integer")
                            put("minimum", 0)
                            put("maximum", 59)
                            put("description", "分，0~59")
                        })
                        props.put("label", JSONObject().apply {
                            put("type", "string")
                            put("description", "闹钟标签，显示在闹铃界面；超过 40 字截断")
                        })
                        props.put("repeatWeekdays", JSONObject().apply {
                            put("type", "array")
                            put("description", "可选。按周重复：ISO 星期，1=周一 … 7=周日；不传=只响一次")
                            put("items", JSONObject().apply {
                                put("type", "integer")
                                put("minimum", 1)
                                put("maximum", 7)
                            })
                        })
                        props.put("skipUi", JSONObject().apply {
                            put("type", "boolean")
                            put("description", "可选，默认 true：要求时钟应用跳过确认界面直接建")
                        })
                        props.put("vibrate", JSONObject().apply {
                            put("type", "boolean")
                            put("description", "可选，默认 false")
                        })
                        put("properties", props)
                        put("required", JSONArray(listOf("hour", "minute")))
                    }
                )
            )
            all.add(
                ToolDefinition(
                    name = WearClockPolicy.TOOL_START_TIMER,
                    description = "起一个倒计时（煮面、番茄钟、小睡），交给系统时钟应用；时长可以用秒数，也可以用 duration 传人话（如 5分钟 / 1h30m）。",
                    parametersSchema = JSONObject().apply {
                        put("type", "object")
                        val props = JSONObject()
                        props.put("durationSeconds", JSONObject().apply {
                            put("type", "integer")
                            put("minimum", 1)
                            put("maximum", 86400)
                            put("description", "倒计时秒数，1~86400；与 duration 二选一")
                        })
                        props.put("duration", JSONObject().apply {
                            put("type", "string")
                            put("description", "人话时长，如 90s / 5m / 5分钟 / 1h30m；解析不了会回 invalid_duration")
                        })
                        props.put("label", JSONObject().apply {
                            put("type", "string")
                            put("description", "可选标签，如「煮面」")
                        })
                        props.put("skipUi", JSONObject().apply {
                            put("type", "boolean")
                            put("description", "可选，默认 true")
                        })
                        put("properties", props)
                        put("required", JSONArray())
                    }
                )
            )
        }

        // 日程：本机只有"转发给日历应用"这条路（框架日历库 0 行，直写无处可挂），
        // 所以它不是"创建日程"，而是"打开日历新建界面并预填" —— 回执里说清这一点。
        if (preferences?.toolCalendarEnabled ?: true) {
            all.add(
                ToolDefinition(
                    name = CalendarPolicy.TOOL_CREATE_EVENT,
                    description = "在手表上新建一条日程：打开日历应用的新建界面并预填标题、起止、全天、地点、备注；" +
                        "用户在日历里点保存后才真正落库。时间格式固定 yyyy-MM-dd HH:mm（本地时区）。",
                    parametersSchema = JSONObject().apply {
                        put("type", "object")
                        val props = JSONObject()
                        props.put("title", JSONObject().apply {
                            put("type", "string")
                            put("description", "日程标题，超过 200 字截断")
                        })
                        props.put("beginLocal", JSONObject().apply {
                            put("type", "string")
                            put("description", "开始时间，格式 yyyy-MM-dd HH:mm（本地时区）")
                        })
                        props.put("durationMinutes", JSONObject().apply {
                            put("type", "integer")
                            put("minimum", 1)
                            put("maximum", 1440)
                            put("description", "可选，默认 30；与 endLocal 二选一（endLocal 优先）")
                        })
                        props.put("endLocal", JSONObject().apply {
                            put("type", "string")
                            put("description", "可选，结束时间 yyyy-MM-dd HH:mm")
                        })
                        props.put("allDay", JSONObject().apply {
                            put("type", "boolean")
                            put("description", "可选，全天日程；开启后忽略时分与时长")
                        })
                        props.put("location", JSONObject().apply {
                            put("type", "string")
                            put("description", "可选地点")
                        })
                        props.put("description", JSONObject().apply {
                            put("type", "string")
                            put("description", "可选备注")
                        })
                        props.put("reminderMinutes", JSONObject().apply {
                            put("type", "integer")
                            put("minimum", 0)
                            put("maximum", CalendarPolicy.MAX_REMINDER_MINUTES)
                            put("description", "可选，提前多少分钟提醒；日历应用是否采纳取决于它自己，回执会说明")
                        })
                        put("properties", props)
                        put("required", JSONArray(listOf("title", "beginLocal")))
                    }
                )
            )
        }

        // 长期记忆写入方：总开关关掉时连入口都不给（关掉的开关不能指望模型自觉），
        // 真被旧清单里残留的调用打到，executeRememberFact 还会再拒一次
        if (preferences?.memoryEnabled ?: AgentPreferences.DEFAULT_MEMORY_ENABLED) {
            all.add(memoryToolDefinition())
        }

        // 特权工具常驻：能力面不靠设置开关裁剪，靠执行前的审批闸门约束
        all.addAll(privilegedToolDefinitions())
        // 自写工具每次现读账本：define_tool 落盘后下一轮请求立刻出现在清单里
        selfDefinedTools().forEach { all.add(it.toToolDefinition()) }
        // MCP 远端工具：只读缓存，后台刷新；与内置工具重名的一律让位（前缀 mcp_ 兜住来源区分）
        val disabledMcp = parseDisabledMcpTools()
        all.addAll(
            mcpTools.toolDefinitions(all.map { it.name }.toSet(), refreshWhenStale = refreshRemote)
                .filterNot { mcpTools.isDisabled(it.name, disabledMcp) }
        )

        // 子代理：只有专家模式 + 开关打开才整条出现；其余模式下不是灰显，而是根本不在清单里
        all.addAll(
            SubAgentPolicy.toolDefinitions(
                mode = preferences?.securityMode ?: SecurityMode.STANDARD,
                enabled = preferences?.subAgentEnabled ?: false
            )
        )

        // 注册数在这里落盘：每轮构建清单都会刷新，界面读到的永远是最新值。
        preferences?.registeredToolCount = all.count { it.name != "get_device_status" }
        return all
    }

    fun parseToolRules(json: String? = preferences?.toolRulesJson): Map<String, ToolPermissionRule> {
        if (json.isNullOrBlank()) return emptyMap()
        val parsed = ConsoleJson.parseObject(json) ?: return emptyMap()
        val out = LinkedHashMap<String, ToolPermissionRule>()
        for ((key, value) in parsed) {
            val name = key.trim()
            if (name.isEmpty()) continue
            val rule = ToolPermissionRule.fromStorage(value as? String) ?: continue
            out[name] = rule
        }
        return out
    }

    fun parseDisabledMcpTools(json: String? = preferences?.mcpDisabledToolsJson): Set<String> {
        val trimmed = json?.trim().orEmpty()
        if (trimmed.isEmpty() || trimmed == "[]") return emptySet()
        val wrapped = ConsoleJson.parseObject("{\"items\":$trimmed}") ?: return emptySet()
        val items = wrapped["items"] as? List<*> ?: return emptySet()
        return items.mapNotNull { (it as? String)?.trim()?.takeIf { name -> name.isNotEmpty() } }.toSet()
    }

    fun resolveToolApproval(
        toolName: String,
        policy: ToolApprovalPolicy = preferences?.toolApprovalPolicy ?: AgentPreferences.DEFAULT_TOOL_APPROVAL_POLICY,
        rules: Map<String, ToolPermissionRule> = parseToolRules()
    ): ToolPermissionRule {
        rules[toolName]?.let { return it }
        return when (policy) {
            ToolApprovalPolicy.ALWAYS -> ToolPermissionRule.ASK
            ToolApprovalPolicy.NEVER -> ToolPermissionRule.ALLOW
            ToolApprovalPolicy.RISKY -> {
                val mode = preferences?.securityMode ?: SecurityMode.STANDARD
                if (requiresApprovalAlways(toolName) ||
                    mode == SecurityMode.NOVICE ||
                    toolName in RISK_REQUIRING_BUILTIN_TOOLS
                ) {
                    ToolPermissionRule.ASK
                } else {
                    ToolPermissionRule.ALLOW
                }
            }
        }
    }

    private fun enabled(name: String) = WatchTools.enabled(name, preferences,
        preferences?.rootChannel != RootChannel.OFF && (shellRunner as? PrivilegeShellRunner)?.rootAvailable == true)

    internal fun policyName(call: ToolCall): String = when (call.name) {
        "change_matrix_mode" -> "adjust_matrix_density"
        "device" -> WatchTools.actions[call.parseArgs().optString("action")] ?: "device"
        else -> WatchTools.wireAliases[call.name] ?: call.name
    }

    fun resolveToolApproval(call: ToolCall): ToolPermissionRule {
        val name = policyName(call)
        val rules = parseToolRules()
        val group = when (name) {
            in WatchTools.actions.values -> "device"
            "root_diagnose" -> ShellPolicy.TOOL_RUN_SHELL
            else -> name
        }
        val aliases = listOf(name, group, call.name, portableName(name))
        if (!enabled(name) || aliases.any { rules[it] == ToolPermissionRule.DENY }) return ToolPermissionRule.DENY
        if (mcpTools.isMcpToolName(name) && selfDefinedTool(name) == null &&
            mcpTools.isDisabled(name, parseDisabledMcpTools())) return ToolPermissionRule.DENY
        if (name == SearchToolGate.TOOL_PROVIDER_SEARCH &&
            rules[SearchToolGate.TOOL_LOCAL_SEARCH] == ToolPermissionRule.ASK) return ToolPermissionRule.ASK
        if (aliases.any { rules[it] == ToolPermissionRule.ASK }) return ToolPermissionRule.ASK
        if (name == "copy_to_clipboard") return ToolPermissionRule.ASK
        if (name == "personal" && call.parseArgs().optString("action") !in setOf("list", "search", "summary", "spending") ||
            name == "plan" && call.parseArgs().optString("action") in setOf("remove", "merge_duplicates", "edit", "complete_many", "reopen_many") ||
            name == "reminder" && call.parseArgs().optString("action") !in setOf("list", "status")) return ToolPermissionRule.ASK
        return resolveToolApproval(name, rules = rules)
    }

    private fun portableName(name: String) = if (name in WatchTools.files) name.replace('.', '_') else name

    internal fun currentModelDefinitions(
        supportsToolCall: Boolean = true,
        selectedNames: Set<String>? = null,
        refreshRemote: Boolean = true,
    ): List<ToolDefinition> {
        if (!supportsToolCall) return emptyList()
        val current = activeDefinitions(baseDefinitions = getToolDefinitions(refreshRemote))
        // The provider toggle can remain visible in settings, but there is
        // no independent hosted resolver. Never tell models the fallback works
        // when local search is disabled or explicitly denied.
        val hiddenRoutes = if (current.none { it.name == SearchToolGate.TOOL_LOCAL_SEARCH })
            setOf(SearchToolGate.TOOL_PROVIDER_SEARCH) else emptySet()
        return modelDefinitions(projectCurrentToolCatalog(current, selectedNames, supportsToolCall, hiddenRoutes))
    }

    internal fun modelDefinitions(definitions: List<ToolDefinition>): List<ToolDefinition> =
        definitions.map { tool ->
            val portable = portableName(tool.name)
            if (portable == tool.name) tool else tool.copy(name = portable)
        }

    fun activeDefinitions(
        supportsToolCall: Boolean = true,
        disabledTools: Set<String> = parseDisabledMcpTools(),
        baseDefinitions: List<ToolDefinition> = getToolDefinitions()
    ): List<ToolDefinition> {
        if (!supportsToolCall) return emptyList()
        val rules = parseToolRules()
        return baseDefinitions.filter { def ->
            enabled(def.name) && rules[def.name] != ToolPermissionRule.DENY &&
                !(mcpTools.isMcpToolName(def.name) && selfDefinedTool(def.name) == null &&
                    mcpTools.isDisabled(def.name, disabledTools)) &&
                rules[portableName(def.name)] != ToolPermissionRule.DENY &&
                (def.name != "root_diagnose" || rules[ShellPolicy.TOOL_RUN_SHELL] != ToolPermissionRule.DENY) &&
                (def.name != "get_device_status" || baseDefinitions.none { it.name == "device" })
        }
    }

    /**
     * 执行指定工具
     */
    suspend fun executeTool(call: ToolCall): ToolResult = executeCheckedTool(call, null)

    internal fun preparedToolPolicy(call: ToolCall): LiveToolPolicyStamp {
        val name = policyName(call)
        val shell = shellCommandOf(call)
        val remote = mcpTools.isMcpToolName(name) && selfDefinedTool(name) == null
        val requiresDurableAudit = remote || shell != null || requiresApprovalAlways(name) ||
            name in setOf("root_diagnose", "web_fetch", "web_search", SearchToolGate.TOOL_PROVIDER_SEARCH)
        fun stamp(value: String): String {
            val hash = java.security.MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
            return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(hash)
        }
        val settings = preferences?.let {
            buildList {
                addAll(listOf(it.securityMode.name, it.toolApprovalPolicy.name, it.rootChannel.name,
                    it.sandboxLevel.name, it.cliExtensionEnabled.toString(), it.pythonExtensionEnabled.toString()))
                if (remote) addAll(listOf(stamp(it.mcpEndpoint), stamp(it.mcpHeadersJson)))
                if (name in setOf("web_fetch", "web_search", SearchToolGate.TOOL_PROVIDER_SEARCH)) {
                    addAll(listOf(it.toolWebSearchEnabled.toString(), it.providerManagedSearchEnabled.toString(),
                        stamp(it.baseUrl), it.modelName))
                }
            }
        }.orEmpty()
        val identity = shell?.let(::stamp).orEmpty()
        return LiveToolPolicyStamp(resolveToolApproval(call).name,
            if (remote) "$name:mcp" else name, identity, settings, requiresDurableAudit,
            memoryWriteEpoch = if (name == ShellPolicy.TOOL_REMEMBER_FACT) memory?.writeEpoch() else null)
    }

    internal suspend fun executePreparedTool(call: ToolCall, prepared: LiveToolPolicyStamp): ToolResult =
        executeCheckedTool(call, prepared)

    /** Stable run-scoped path. The identity-aware overload refuses to dispatch without a durable journal. */
    internal suspend fun executePreparedTool(
        call: ToolCall,
        prepared: LiveToolPolicyStamp,
        runIdentity: AgentRunIdentity,
        invocationId: String,
        approvalRef: String? = null,
    ): ToolResult {
        return when (val preparation = prepareToolInvocation(call, prepared, runIdentity, invocationId, approvalRef)) {
            is ToolInvocationPreparation.Ready -> executePreparedTool(call, prepared, preparation.permit)
            is ToolInvocationPreparation.PreviouslyRecorded -> ToolResult(
                call.id, call.name, errorJson(
                    "tool_invocation_already_recorded",
                    "该逻辑调用已有持久终态回执；为避免重复副作用，不会再次执行。",
                ).put("recorded_outcome", preparation.state.receipt?.outcome?.name ?: "UNKNOWN")
                    .put("receipt_digest", preparation.state.receipt?.receiptDigest ?: JSONObject.NULL).toString(),
                isError = true,
            )
            ToolInvocationPreparation.Unresolved -> ToolResult(
                call.id, call.name, errorJson(
                    "tool_result_unknown",
                    "该调用已有持久 intent 但没有终态回执。为避免重复副作用，本次不重放；请先核对原结果。",
                ).toString(), isError = true,
            )
            ToolInvocationPreparation.Conflict -> ToolResult(
                call.id, call.name, errorJson("tool_invocation_conflict", "调用身份与已记录操作冲突，工具没有执行。").toString(),
                isError = true,
            )
            ToolInvocationPreparation.JournalUnavailable -> ToolResult(
                call.id, call.name, errorJson(
                    "tool_execution_journal_unavailable", "执行账本不可用，工具没有执行。",
                ).toString(), isError = true,
            )
            is ToolInvocationPreparation.Rejected -> ToolResult(
                call.id, call.name, errorJson(preparation.errorType, preparation.message).toString(), isError = true,
            )
        }
    }

    /** Persist the intent before showing an approval surface; the permit cannot survive process death. */
    internal suspend fun prepareToolInvocation(
        call: ToolCall,
        prepared: LiveToolPolicyStamp,
        runIdentity: AgentRunIdentity,
        invocationId: String,
        approvalRef: String? = null,
    ): ToolInvocationPreparation {
        if (!hasCompleteToolArguments(call)) {
            return ToolInvocationPreparation.Rejected("tool_arguments_incomplete", "工具参数不完整，没有执行。")
        }
        liveToolRefusal(prepared, preparedToolPolicy(call))?.let {
            return ToolInvocationPreparation.Rejected(it, "当前权限状态不允许提交该工具意图。")
        }
        val journal = toolInvocationJournal ?: return ToolInvocationPreparation.JournalUnavailable
        val intent = ToolInvocationIntent(
            runId = runIdentity.runId,
            requestId = runIdentity.requestId,
            ownerEpoch = runIdentity.ownerEpoch,
            invocationId = invocationId,
            toolName = call.name,
            argumentDigest = AuditLogStore.digestArguments(call.arguments),
            approvalRef = approvalRef,
        )
        val admission = withContext(Dispatchers.IO) { journal.beginToolInvocation(intent).getOrNull() }
            ?: return ToolInvocationPreparation.JournalUnavailable
        return when (admission) {
            ToolInvocationAdmission.CLAIMED -> {
                val nonce = UUID.randomUUID().toString()
                val capability = issueScopedCapability(intent)
                    ?: run {
                        val persisted = withContext(Dispatchers.IO + kotlinx.coroutines.NonCancellable) {
                            journal.recordToolInvocationReceipt(
                                ToolInvocationReceipt(
                                    intent = intent,
                                    outcome = ToolInvocationOutcome.NOT_RUN,
                                    receiptDigest = AuditLogStore.digestArguments("capability-issue-failed"),
                                )
                            ).getOrDefault(false)
                        }
                        return if (persisted) {
                            ToolInvocationPreparation.Rejected(
                                "tool_capability_rejected",
                                "工具作用域授权无法安全签发，工具没有执行。",
                            )
                        } else {
                            ToolInvocationPreparation.JournalUnavailable
                        }
                    }
                val permit = PreparedToolInvocationPermit(intent, nonce, capability)
                preparedInvocationPermits[nonce] = permit
                ToolInvocationPreparation.Ready(permit)
            }
            ToolInvocationAdmission.UNRESOLVED -> ToolInvocationPreparation.Unresolved
            ToolInvocationAdmission.CONFLICT -> ToolInvocationPreparation.Conflict
            ToolInvocationAdmission.ALREADY_RECORDED -> {
                val state = withContext(Dispatchers.IO) {
                    journal.findToolInvocation(intent.runId, intent.invocationId).getOrNull()
                } ?: return ToolInvocationPreparation.JournalUnavailable
                if (state.intent == intent && state.receipt != null) {
                    ToolInvocationPreparation.PreviouslyRecorded(state)
                } else {
                    ToolInvocationPreparation.Conflict
                }
            }
        }
    }

    /** Seal an approved-but-not-run intent after approval refusal, cancellation or preflight rejection. */
    internal suspend fun completePreparedToolInvocation(
        permit: PreparedToolInvocationPermit,
        outcome: ToolInvocationOutcome,
        detail: String,
    ): Boolean {
        require(outcome in setOf(
            ToolInvocationOutcome.NOT_RUN,
            ToolInvocationOutcome.DECLINED,
            ToolInvocationOutcome.UNKNOWN,
            ToolInvocationOutcome.NEEDS_USER_CONFIRMATION,
        )) { "pre-dispatch completion cannot claim a reported tool result" }
        if (!consumePreparedPermit(permit)) return false
        val journal = toolInvocationJournal ?: return false
        val receipt = ToolInvocationReceipt(permit.intent, outcome, AuditLogStore.digestArguments(detail))
        return withContext(Dispatchers.IO + kotlinx.coroutines.NonCancellable) {
            journal.recordToolInvocationReceipt(receipt).getOrDefault(false)
        }
    }

    /** Consume a prepared permit exactly once before crossing into the tool executor. */
    internal suspend fun executePreparedTool(
        call: ToolCall,
        prepared: LiveToolPolicyStamp,
        permit: PreparedToolInvocationPermit,
    ): ToolResult {
        val matchesIntent = call.name == permit.intent.toolName &&
            AuditLogStore.digestArguments(call.arguments) == permit.intent.argumentDigest
        if (!matchesIntent) {
            completePreparedToolInvocation(permit, ToolInvocationOutcome.NOT_RUN, "permit-call-mismatch")
            return ToolResult(
                call.id,
                call.name,
                errorJson("tool_invocation_conflict", "批准的调用身份或参数与执行请求不一致，工具没有执行。").toString(),
                isError = true,
            )
        }
        return executeCheckedTool(call, prepared, permit.intent, permit.nonce, permit.capability)
    }

    private fun consumePreparedPermit(permit: PreparedToolInvocationPermit): Boolean =
        preparedInvocationPermits.remove(permit.nonce) == permit

    private fun issueScopedCapability(intent: ToolInvocationIntent): ScopedToolCapability? {
        val permission = capabilityPermissionFor(intent.toolName)
        return ScopedToolCapability.issue(
            scope = ScopedToolCapability.Scope(
                runId = intent.runId,
                requestId = intent.requestId,
                ownerEpoch = intent.ownerEpoch,
                toolName = intent.toolName,
                invocationId = intent.invocationId,
            ),
            permissions = setOf(permission),
            // The ceiling is explicit and finite for every registered tool. It is deliberately
            // equal to the one permission issued here, so a capability cannot widen the live
            // registry/approval decision or borrow authority from another tool category.
            permissionCeiling = setOf(permission),
            issuedAtElapsedMs = SystemClock.elapsedRealtime(),
            ttlMs = ScopedToolCapability.MAX_TTL_MS,
        )
    }

    private fun capabilityPermissionFor(toolName: String): String = when {
        toolName in setOf(TOOL_FS_READ, TOOL_FS_GREP, TOOL_FS_GLOB) -> "workspace_read"
        toolName in setOf(TOOL_FS_WRITE, TOOL_FS_EDIT, "fs_copy", "fs_append") -> "workspace_write"
        toolName == "copy_to_clipboard" -> "clipboard_write"
        toolName in setOf("web_search", "web_fetch", SearchToolGate.TOOL_PROVIDER_SEARCH) ||
            toolName.startsWith("mcp_") -> "network_read"
        toolName == ShellPolicy.TOOL_REMEMBER_FACT || toolName == "memory_forget" -> "memory_write"
        toolName == SubAgentPolicy.TOOL_NAME -> "delegate"
        toolName == ShellPolicy.TOOL_RUN_SHELL || toolName == "root_diagnose" ||
            toolName == "workspace_script" || selfDefinedTool(toolName) != null -> "root_execute"
        toolName in setOf(
            "device", "get_device_status", "vibrate_device", "adjust_matrix_density",
            "change_matrix_mode", "set_system_power_mode", "query_time_weather",
            WearClockPolicy.TOOL_SET_ALARM, WearClockPolicy.TOOL_START_TIMER,
            CalendarPolicy.TOOL_CREATE_EVENT,
        ) -> "device_control"
        else -> "tool_dispatch"
    }

    private class LiveAdmissionChanged(val reason: String) : IllegalStateException(reason)

    private suspend fun executeCheckedTool(
        call: ToolCall,
        prepared: LiveToolPolicyStamp?,
        invocationIntent: ToolInvocationIntent? = null,
        reservedPermitNonce: String? = null,
        reservedCapability: ScopedToolCapability? = null,
    ): ToolResult {
        // Legacy direct callers still get a fresh starting policy. A standalone
        // diagnostic/test registry without a sink retains its no-audit contract;
        // dispatchers and compatibility calls with a bound sink fail closed.
        val captured = prepared ?: preparedToolPolicy(call)
        val bareCompatibility = prepared == null && auditLogStore == null
        var permitConsumed = false
        fun executeRememberFact(args: JSONObject) =
            this@AgentToolRegistry.executeRememberFact(args, captured.memoryWriteEpoch)
        suspend fun reject(code: String): ToolResult {
            appendToolAudit(call, AuditOutcome.DENIED)
            val message = when (code) {
                "tool_arguments_incomplete" -> "工具参数不完整或文字编码无效，没有执行该操作。"
                "tool_audit_unavailable" -> "审计记录未保存，工具没有执行。请检查存储空间。"
                "tool_execution_journal_unavailable" -> "执行账本不可用，工具没有执行。请先检查存储空间并核对任务状态。"
                "tool_permission_changed" -> "准备操作期间权限已变化，工具没有执行。请核对权限后重新发起。"
                "tool_invocation_conflict" -> "调用身份与已记录操作冲突，工具没有执行。请核对原任务。"
                "tool_capability_rejected" -> "工具作用域授权已撤销、过期或不匹配，工具没有执行。"
                else -> "工具已被权限规则禁用。"
            }
            return ToolResult(call.id, call.name, errorJson(code, message).toString(), isError = true)
        }
        suspend fun recordInvocationReceipt(outcome: ToolInvocationOutcome, receiptText: String): Boolean {
            val intent = invocationIntent ?: return true
            val journal = toolInvocationJournal ?: return false
            val receipt = ToolInvocationReceipt(
                intent = intent,
                outcome = outcome,
                receiptDigest = AuditLogStore.digestArguments(receiptText),
            )
            return withContext(kotlinx.coroutines.Dispatchers.IO + kotlinx.coroutines.NonCancellable) {
                journal.recordToolInvocationReceipt(receipt).getOrDefault(false)
            }
        }
        fun unknownJournalReceipt(errorType: String, message: String, operation: ToolResult? = null): ToolResult =
            ToolOutputPolicy.boundedStoredReceipt(ToolResult(
                toolCallId = call.id,
                toolName = call.name,
                output = JSONObject().apply {
                    put("status", "unknown")
                    put("error_type", errorType)
                    put("message", message)
                    put("operation_status", operation?.let { if (it.isError) "failed_or_unknown" else "reported_ok" }
                        ?: JSONObject.NULL)
                    put("operation_receipt", operation?.output ?: JSONObject.NULL)
                }.toString(),
                isError = true,
            ))
        suspend fun rejectAfterIntent(code: String): ToolResult {
            if (reservedPermitNonce != null && !permitConsumed) {
                val intent = invocationIntent ?: return reject(code)
                val capability = reservedCapability ?: return reject("tool_capability_rejected")
                val permit = PreparedToolInvocationPermit(intent, reservedPermitNonce, capability)
                if (!consumePreparedPermit(permit)) return reject("tool_invocation_conflict")
                permitConsumed = true
            }
            val refused = reject(code)
            if (invocationIntent == null || recordInvocationReceipt(ToolInvocationOutcome.NOT_RUN, refused.output)) {
                return refused
            }
            return unknownJournalReceipt(
                "tool_audit_unavailable",
                "工具未派发，但拒绝回执未持久化。请核对任务后再决定下一步。",
                refused,
            )
        }
        if (!hasCompleteToolArguments(call)) {
            return if (reservedPermitNonce != null) rejectAfterIntent("tool_arguments_incomplete")
            else reject("tool_arguments_incomplete")
        }
        liveToolRefusal(captured, preparedToolPolicy(call))?.let {
            return if (invocationIntent != null) rejectAfterIntent(it) else reject(it)
        }
        if (invocationIntent != null) {
            val journal = toolInvocationJournal ?: return rejectAfterIntent("tool_execution_journal_unavailable")
            if (reservedPermitNonce != null) {
                val capability = reservedCapability ?: return rejectAfterIntent("tool_capability_rejected")
                val permit = PreparedToolInvocationPermit(invocationIntent, reservedPermitNonce, capability)
                if (!consumePreparedPermit(permit)) return reject("tool_invocation_conflict")
                permitConsumed = true
            } else {
                val admission = withContext(Dispatchers.IO) {
                    journal.beginToolInvocation(invocationIntent).getOrNull()
                } ?: return reject("tool_execution_journal_unavailable")
                when (admission) {
                    ToolInvocationAdmission.CLAIMED -> Unit
                    ToolInvocationAdmission.UNRESOLVED -> return unknownJournalReceipt(
                        "tool_result_unknown",
                        "该调用已有持久 intent 但没有终态回执。为避免重复副作用，本次不重放；请先核对原结果。",
                    )
                    ToolInvocationAdmission.ALREADY_RECORDED -> {
                        val state = withContext(Dispatchers.IO) {
                            journal.findToolInvocation(invocationIntent.runId, invocationIntent.invocationId).getOrNull()
                        }
                        return ToolOutputPolicy.boundedStoredReceipt(ToolResult(
                            toolCallId = call.id,
                            toolName = call.name,
                            output = JSONObject().apply {
                                put("status", "unknown")
                                put("error_type", "tool_invocation_already_recorded")
                                put("message", "该逻辑调用已有持久终态回执；为避免重复副作用，不会再次执行。请读取原任务回执。")
                                put("recorded_outcome", state?.receipt?.outcome?.name ?: "UNKNOWN")
                                put("receipt_digest", state?.receipt?.receiptDigest ?: JSONObject.NULL)
                                put("verified", false)
                            }.toString(),
                            isError = true,
                        ))
                    }
                    ToolInvocationAdmission.CONFLICT -> return reject("tool_invocation_conflict")
                }
            }
        }
        val auditOk = if (bareCompatibility) null else appendToolAudit(call, AuditOutcome.STARTED)
        try {
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            if (invocationIntent != null) recordInvocationReceipt(ToolInvocationOutcome.NOT_RUN, "cancelled-before-dispatch")
            throw cancelled
        }
        // The durable append suspends and may have raced a permission change.
        liveToolRefusal(captured, preparedToolPolicy(call), auditOk)?.let { return rejectAfterIntent(it) }
        if (invocationIntent != null) {
            val capability = reservedCapability
                ?: return rejectAfterIntent("tool_capability_rejected")
            val expectedScope = ScopedToolCapability.Scope(
                runId = invocationIntent.runId,
                requestId = invocationIntent.requestId,
                ownerEpoch = invocationIntent.ownerEpoch,
                toolName = invocationIntent.toolName,
                invocationId = invocationIntent.invocationId,
            )
            if (!capability.consume(
                    expectedScope = expectedScope,
                    requiredPermissions = setOf(capabilityPermissionFor(call.name)),
                    nowElapsedMs = SystemClock.elapsedRealtime(),
                )) {
                return rejectAfterIntent("tool_capability_rejected")
            }
        }
        var effectAdmissionStarted = false
        // MCP 远端工具走独立分支：失败已经被翻译成结构化回执，不经过内置工具这条链路。
        // 同名的自写工具优先：define_tool 允许 mcp_ 开头的名字，注册表里已有它就按已有处理。
        var executionThrewAfterAdmission = false
        val isStructuredDelegation =
            !mcpTools.isMcpToolName(call.name) &&
                selfDefinedTool(call.name) == null &&
                (WatchTools.wireAliases[call.name] ?: call.name) == SubAgentPolicy.TOOL_NAME
        val executeWork: suspend () -> ToolResult = {
            // A scheduled slot is not permission; check again on the actual dispatch thread.
            liveToolRefusal(captured, preparedToolPolicy(call), auditOk)?.let { throw LiveAdmissionChanged(it) }
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            effectAdmissionStarted = true
            // Write only the local name after the live admission gates.
            preferences?.recordToolCall(call.name)
                if (mcpTools.isMcpToolName(call.name) && selfDefinedTool(call.name) == null) {
                    mcpTools.toolResult(call.id, call.name, call.arguments)
                } else {
                    val args = call.parseArgs()
                    val resultJson = when (WatchTools.wireAliases[call.name] ?: call.name) {
                        "copy_to_clipboard" -> WatchTools.copyToClipboard(context, args.opt("text") as? String ?: "")
                        "device", "get_device_status", "vibrate_device", "adjust_matrix_density",
                        "change_matrix_mode", "set_system_power_mode", "query_time_weather" ->
                            executeDevice(policyName(call), args)
                        "time_calc" -> WatchTools.date(args)
                        "personal", "plan" -> withContext(Dispatchers.IO) {
                            PocketLists.execute(context, call.name == "plan", args)
                        }
                        "reminder" -> withContext(Dispatchers.IO) { executeReminder(args) }
                        "workspace_script" -> withContext(Dispatchers.IO) { executeWorkspaceScript(args) }
                        "monitor" -> withContext(Dispatchers.IO) { WatchTools.monitor(context) }
                        "root_diagnose" -> {
                            val command = shellCommandOf(call) ?: error("未知诊断项")
                            executeRunShell(JSONObject().put("command", command).put("requireRoot", true))
                        }
                        "fs_inspect", "fs_copy", "fs_compare", "fs_append" -> withContext(Dispatchers.IO) {
                            synchronized(workspaceLock) { workspaceOperation(call.name, args) }
                        }
                        "web_fetch" -> withContext(Dispatchers.IO) { PageReader.fetch(context, preferences, args) }
                        "web_search" -> executeWebSearch(args.optString("query", ""), args.optInt("fetch_top", 0))
                        in DailyPages.routes -> {
                            val page = args.optString("page")
                            val dest = DailyPages.target(call.name, page)
                            if (dest == null || args.length() != 1) {
                                errorJson("invalid_page", "请选择所列的手表页面")
                            } else dispatchClockIntent(Intent(dest.action), "unsupported", "此设备没有可用的页面入口") { target ->
                                JSONObject().put("status", "requested").put("verified", false)
                                    .put("page", page).put("target_package", target)
                                    .put("summary", "已请求打开${dest.label}，请在手表上确认")
                            }
                        }
                        "next_alarm" -> {
                            val manager = context.getSystemService(android.app.AlarmManager::class.java)
                                ?: error("无法访问系统闹钟")
                            val alarm = manager.nextAlarmClock
                            JSONObject().put("status", "success").put("scheduled", alarm != null)
                                .put("trigger_ms", alarm?.triggerTime ?: JSONObject.NULL)
                                .put("summary", alarm?.let {
                                    java.time.Instant.ofEpochMilli(it.triggerTime).atZone(java.time.ZoneId.systemDefault()).toString()
                                } ?: "系统未报告下一次闹钟")
                        }
                        "calendar_view" -> {
                            val date = if (args.has("date")) java.time.LocalDate.parse(args.getString("date"))
                                else java.time.LocalDate.now()
                            val ms = date.atStartOfDay(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
                            val uri = android.provider.CalendarContract.CONTENT_URI.buildUpon()
                                .appendPath("time").appendPath(ms.toString()).build()
                            val dated = Intent(Intent.ACTION_VIEW, uri)
                            val supportsDate = dated.resolveActivity(context.packageManager) != null
                            val intent = if (supportsDate) dated else
                                Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_CALENDAR)
                            dispatchClockIntent(intent, "calendar_app_unavailable", "没有可用的日历应用") { target ->
                                val summary = if (supportsDate) "已请求查看 $date 的日历"
                                    else "已请求打开日历首页，请手动选择 $date"
                                JSONObject().put("status", "requested").put("target_package", target)
                                    .put("date_requested", supportsDate).put("date", date.toString())
                                    .put("summary", summary).put("verified", false)
                            }
                        }
                        "memory_search", "memory_update", "memory_forget" -> memoryOperation(call.name, args)
                        SearchToolGate.TOOL_PROVIDER_SEARCH -> executeProviderWebSearch(
                            args.optString("query", ""),
                            args.optInt("fetch_top", 0)
                        )
                        WearClockPolicy.TOOL_SET_ALARM -> executeSetAlarm(args)
                        CalendarPolicy.TOOL_CREATE_EVENT -> executeCreateCalendarEvent(args)
                        WearClockPolicy.TOOL_START_TIMER -> executeStartTimer(args)
                        ShellPolicy.TOOL_REMEMBER_FACT -> executeRememberFact(args)
                        ShellPolicy.TOOL_RUN_SHELL -> executeRunShell(args)
                        TOOL_FS_READ -> executeWorkspaceRead(args)
                        TOOL_FS_WRITE -> synchronized(workspaceLock) { executeWorkspaceWrite(args) }
                        TOOL_FS_EDIT -> synchronized(workspaceLock) { executeWorkspaceEdit(args) }
                        TOOL_FS_GREP -> executeWorkspaceGrep(args)
                        TOOL_FS_GLOB -> executeWorkspaceGlob(args)
                        ShellPolicy.TOOL_DEFINE_TOOL -> executeDefineTool(args)
                        ShellPolicy.TOOL_LIST_TOOLS -> executeListTools()
                        ShellPolicy.TOOL_REMOVE_TOOL -> executeRemoveTool(args)
                        SubAgentPolicy.TOOL_NAME -> executeRunSubAgent(args)
                        else -> {
                            val selfTool = selfDefinedTool(call.name)
                            if (selfTool != null) {
                                executeSelfDefinedTool(selfTool, args)
                            } else {
                                errorJson("unknown_tool", "未注册的工具函数: ${call.name}")
                            }
                        }
                    }
                    val resultStatus = resultJson.optString("status", "")
                    ToolResult(
                        toolCallId = call.id,
                        toolName = call.name,
                        output = resultJson.toString(),
                        isError = resultStatus == "error" || resultStatus == "http_error" ||
                            resultStatus == "rejected" || resultStatus == "failed"
                    )
                }
        }
        val result = try {
            val executed = if (isStructuredDelegation) {
                // Keep subagent delegation structured so cancellation waits for the
                // child's pre-dispatch receipt cleanup before the parent unwinds, and
                // avoid occupying one of BoundedToolReceiptRunner's child-tool slots.
                kotlinx.coroutines.withTimeoutOrNull(ToolOutputPolicy.DEFAULT_RECEIPT_DEADLINE_MS) {
                    executeWork()
                }
            } else {
                BoundedToolReceiptRunner.shared.await(
                    ToolOutputPolicy.DEFAULT_RECEIPT_DEADLINE_MS,
                    executeWork,
                )
            }
            executed ?: ToolResult(call.id, call.name,
                errorJson("tool_result_unknown", "等待工具回执超时，不能确认结果。请先核对，不要自动重试。").toString(),
                isError = true)
        } catch (denied: LiveAdmissionChanged) {
            return rejectAfterIntent(denied.reason)
        } catch (_: ToolReceiptSlotsBusy) {
            ToolResult(call.id, call.name, errorJson("tool_receipt_capacity",
                "工具执行容量已满，这次没有派发。请先核对尚未确认的操作。").toString(), isError = true)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            if (invocationIntent != null) {
                val outcome = if (effectAdmissionStarted) ToolInvocationOutcome.UNKNOWN else ToolInvocationOutcome.NOT_RUN
                recordInvocationReceipt(
                    outcome,
                    if (effectAdmissionStarted) "cancelled-after-dispatch-admission" else "cancelled-before-dispatch",
                )
            }
            throw cancelled
        } catch (e: Exception) {
            executionThrewAfterAdmission = effectAdmissionStarted
            // 错误回执自己不许再炸：宿主 org.json 退化（单测桩 / 极端裁剪）时 toString() 会返回 null，
            // 那会把"工具执行失败"升级成"调度器抛异常"。兜底成一行纯文本，语义与结构化回执一致。
            val detail = runCatching {
                JSONObject().apply {
                    put("status", "error")
                    put("message", e.localizedMessage ?: "执行异常")
                }.toString()
            }.getOrNull()
            ToolResult(
                toolCallId = call.id,
                toolName = call.name,
                output = detail?.takeIf { it.isNotBlank() }
                    ?: ("tool_failed: " + e.javaClass.simpleName + " " + (e.localizedMessage ?: "执行异常")),
                isError = true
            )
        }
        val rawBounded = ToolOutputPolicy.boundedStoredReceipt(result)
        val annotatedOutput = com.example.myapplication.agent.runtime.ToolOutcomeVerifier.annotateReceipt(
            rawBounded.toolName,
            rawBounded.output,
        )
        val bounded = if (
            annotatedOutput !== rawBounded.output && (
                annotatedOutput.length <= ToolOutputPolicy.MAX_STORED_RECEIPT_BYTES / 4 ||
                    annotatedOutput.toByteArray(Charsets.UTF_8).size <= ToolOutputPolicy.MAX_STORED_RECEIPT_BYTES
                )
        ) {
            rawBounded.copy(output = annotatedOutput)
        } else {
            rawBounded
        }
        if (invocationIntent != null) {
            val status = runCatching { JSONObject(bounded.output).optString("status") }.getOrDefault("")
            val errorType = runCatching { JSONObject(bounded.output).optString("error_type") }.getOrDefault("")
            val durableOutcome = when {
                executionThrewAfterAdmission -> ToolInvocationOutcome.UNKNOWN
                status == "unknown" || errorType == "tool_result_unknown" -> ToolInvocationOutcome.UNKNOWN
                status == "needs_user_confirmation" -> ToolInvocationOutcome.NEEDS_USER_CONFIRMATION
                status == "rejected" || status == "declined" -> ToolInvocationOutcome.DECLINED
                errorType in setOf("tool_receipt_capacity", "tool_permission_changed", "tool_audit_unavailable") ->
                    ToolInvocationOutcome.NOT_RUN
                status == "not_run" -> ToolInvocationOutcome.NOT_RUN
                bounded.isError -> ToolInvocationOutcome.FAILED
                else -> ToolInvocationOutcome.REPORTED_OK
            }
            if (!recordInvocationReceipt(durableOutcome, bounded.output)) {
                return unknownJournalReceipt(
                    "tool_audit_unavailable",
                    "工具已返回或可能已产生影响，但耐久终态回执未保存。请先核对结果，不要重试。",
                    bounded,
                )
            }
        }
        if (!bareCompatibility && !appendToolAudit(
                call,
                if (bounded.isError) AuditOutcome.FAILED else AuditOutcome.SUCCEEDED,
            )
        ) {
            // The operation may already have changed external state. Preserve its bounded
            // receipt for reconciliation, but never let a missing durable outcome look final.
            return ToolOutputPolicy.boundedStoredReceipt(ToolResult(
                toolCallId = bounded.toolCallId,
                toolName = bounded.toolName,
                output = JSONObject().apply {
                    put("status", "unknown")
                    put("error_type", "tool_audit_unavailable")
                    put("message", "工具操作已返回，但最终审计回执未保存。请先核对结果，不要直接重试。")
                    put("operation_status", if (bounded.isError) "failed" else "succeeded")
                    put("operation_receipt", bounded.output)
                }.toString(),
                isError = true,
            ))
        }
        return bounded
    }

    /** Audit includes only the tool name, risk, and lifecycle result. */
    private suspend fun appendToolAudit(call: ToolCall, outcome: AuditOutcome): Boolean {
        val store = auditLogStore ?: return false
        val risk = auditRisk(call)
        return withContext(Dispatchers.IO) {
            store.append(
                AuditRecord(
                    operation = AuditOperation.TOOL_CALL,
                    toolName = call.name,
                    risk = risk,
                    outcome = outcome,
                )
            ).isSuccess
        }
    }

    internal suspend fun recordDenial(call: ToolCall) { appendToolAudit(call, AuditOutcome.DENIED) }

    private fun auditRisk(call: ToolCall): ShellDanger? {
        if (call.name == "root_diagnose") return shellCommandOf(call)?.let { ShellPolicy.dangerOf(it) }
        val shellTool = selfDefinedTool(call.name)
        if (call.name != ShellPolicy.TOOL_RUN_SHELL && shellTool == null) return null
        val args = runCatching { call.parseArgs() }.getOrNull() ?: return null
        val command = if (call.name == ShellPolicy.TOOL_RUN_SHELL) {
            args.optString("command", "")
        } else {
            shellTool?.bind(stringArray(args)).orEmpty()
        }
        return ShellPolicy.dangerOf(command)
    }

    private fun executeDevice(action: String, args: JSONObject): JSONObject = when (action) {
        "get_device_status" -> WatchTools.status(context)
        "query_time_weather" -> executeQueryTimeWeather(args.optString("location", "本地"))
        "vibrate_device" -> executeVibrate(args.optString("pattern", "short"))
        "adjust_matrix_density" -> {
            val spacing = args.getDouble("spacingDp").toFloat()
            require(spacing in 12f..20f) { "应用点阵间距须在 12 至 20 dp 之间" }
            val update = onMatrixDensityChange ?: error("当前界面不能调整点阵")
            update(spacing)
            JSONObject().put("status", "success").put("scope", "app").put("applied_spacing_dp", spacing)
        }
        "set_system_power_mode" -> {
            val value = args.opt("ultraSaving") as? Boolean ?: error("缺少应用省电开关值")
            val update = onPowerModeChange ?: error("当前界面不能修改应用省电偏好")
            update(value)
            JSONObject().put("status", "success").put("scope", "app").put("ultra_saving_enabled", value)
                .put("message", "仅更新应用省电偏好，未更改系统电源模式")
        }
        else -> error("未知设备操作")
    }

    private fun executeVibrate(pattern: String): JSONObject {
        val vibrator = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                context.getSystemService(VibratorManager::class.java)?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                context.getSystemService(Vibrator::class.java)
            }
        } catch (e: Exception) {
            return JSONObject().apply {
                put("status", "error")
                put("pattern", pattern)
                put("message", "读取振动服务失败：${e.javaClass.simpleName}")
            }
        }

        if (vibrator == null || !vibrator.hasVibrator()) {
            return JSONObject().apply {
                put("status", "unavailable")
                put("pattern", pattern)
                put("message", "当前设备不支持振动马达")
            }
        }

        return try {
            val scale = preferences?.hapticStrength?.coerceIn(
                AgentPreferences.MIN_HAPTIC_STRENGTH,
                AgentPreferences.MAX_HAPTIC_STRENGTH,
            ) ?: AgentPreferences.DEFAULT_HAPTIC_STRENGTH
            val hasAmplitudeControl = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && vibrator.hasAmplitudeControl()
            val amplitude = if (hasAmplitudeControl) {
                (scale * 255f).toInt().coerceIn(1, 255)
            } else {
                VibrationEffect.DEFAULT_AMPLITUDE
            }
            when (pattern) {
                "short" -> vibrator.vibrate(VibrationEffect.createOneShot(25, amplitude))
                "double" -> {
                    val timings = longArrayOf(0, 28, 55, 28)
                    val effect = if (hasAmplitudeControl) {
                        VibrationEffect.createWaveform(timings, intArrayOf(0, amplitude, 0, amplitude), -1)
                    } else {
                        VibrationEffect.createWaveform(timings, -1)
                    }
                    vibrator.vibrate(effect)
                }
                "alert" -> vibrator.vibrate(VibrationEffect.createOneShot(180, amplitude))
                else -> error("不支持的振动模式")
            }
            JSONObject().apply {
                put("status", "requested")
                put("pattern", pattern)
                put("message", "已请求 $pattern 触觉反馈；硬件回执不代表实际振感已验证")
            }
        } catch (e: Exception) {
            JSONObject().apply {
                put("status", "error")
                put("pattern", pattern)
                put("message", "触发振动失败：${e.javaClass.simpleName}")
            }
        }
    }

    private fun executeQueryTimeWeather(location: String): JSONObject {
        val sdf = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
        val dateSdf = SimpleDateFormat("yyyy年M月d日 EEEE", Locale.getDefault())
        val now = Date()
        val timeZone = java.util.TimeZone.getDefault().id
        return JSONObject().apply {
            put("location", location)
            put("current_time", sdf.format(now))
            put("current_date", dateSdf.format(now))
            put("timezone", timeZone)
            put("weather_status", "unavailable_without_sensor_or_api")
            put("summary", "当前手表本地时间为 ${dateSdf.format(now)} ${sdf.format(now)} (${timeZone})。手表端暂无环境气象传感器且未配置外部天气服务。")
        }
    }

    private fun memoryOperation(name: String, args: JSONObject): JSONObject {
        val book = memory ?: error("长期记忆未连接")
        val out = JSONObject().put("status", "success")
        if (name == "memory_search") {
            val query = args.optString("query")
            val offset = args.optInt("offset", 0)
            require(offset >= 0)
            val hits = book.listEntries().filter { it.content.contains(query, ignoreCase = true) }
            val items = JSONArray()
            hits.drop(offset).take(10).forEach {
                items.put(JSONObject().put("id", it.id).put("text", it.content).put("category", it.category))
            }
            return out.put("items", items).put("count", hits.size).put("summary", "找到 ${hits.size} 条记忆")
        }
        val id = args.getString("id")
        val changed = if (name == "memory_forget") book.deleteEntry(id)
            else book.updateEntry(id, args.opt("text") as? String ?: error("缺少记忆内容"))
        check(changed) { "未修改记忆，请核对 id 和内容" }
        return out.put("id", id).put("summary", if (name == "memory_forget") "已删除记忆" else "已更新记忆")
    }

    private fun executeWebSearch(query: String, fetchTop: Int = 0): JSONObject {
        val trimmedQuery = query.trim()
        if (trimmedQuery.isBlank()) {
            return JSONObject().apply {
                put("status", "error")
                put("message", "搜索关键词不可为空")
            }
        }

        if (preferences?.wifiOnlyRequests == true &&
            !com.example.myapplication.agent.net.NetworkGate.hasWifiNetwork(context)
        ) {
            return JSONObject().apply {
                put("status", "wifi_only")
                put("message", com.example.myapplication.agent.net.NetworkGate.WIFI_ONLY_ERROR)
            }
        }

        var conn: java.net.HttpURLConnection? = null
        return try {
            val encoded = java.net.URLEncoder.encode(trimmedQuery, "UTF-8")
            val url = java.net.URL("https://api.duckduckgo.com/?q=$encoded&format=json&no_html=1&skip_disambig=1")
            val proxyUrl = preferences?.providerProfiles()?.active()?.proxyUrl
                ?.ifBlank { preferences?.proxyUrl }
                ?: preferences?.proxyUrl
            conn = com.example.myapplication.agent.net.NetworkGate.openConnection(url, proxyUrl).apply {
                requestMethod = "GET"
                connectTimeout = 5000
                readTimeout = 7000
                setRequestProperty("User-Agent", "KRONO/1.0 (Android Wear OS)")
            }

            conn.instanceFollowRedirects = false
            val responseCode = conn.responseCode
            if (responseCode in 200..299) {
                val body = conn.inputStream.bufferedReader().use { it.readTextBounded() }
                WebSearchService.parseAndEnrich(
                    query = trimmedQuery,
                    rawJson = body,
                    fetchTop = fetchTop,
                    pageFetcher = { targetUrl ->
                        PageReader.fetch(context, preferences, JSONObject().put("url", targetUrl).put("offset", 0))
                    }
                )
            } else {
                JSONObject().apply {
                    put("status", "http_error")
                    put("query", trimmedQuery)
                    put("message", "检索服务器响应异常: HTTP $responseCode")
                }
            }
        } catch (e: Exception) {
            WebSearchService.errorResult(trimmedQuery, e)
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    private fun java.io.Reader.readTextBounded(): String {
        val buffer = CharArray(2048)
        val text = StringBuilder()
        while (true) {
            val n = read(buffer)
            if (n < 0) return text.toString()
            check(text.length + n <= 131072) { "搜索响应过大，请缩小查询范围" }
            text.append(buffer, 0, n)
        }
    }

    /** 尚无单独的托管端点，回执标记实际来源与不支持状态。 */
    private fun executeProviderWebSearch(query: String, fetchTop: Int = 0): JSONObject {
        val local = SearchToolGate.TOOL_LOCAL_SEARCH
        if (!enabled(local) || parseToolRules()[local] == ToolPermissionRule.DENY) {
            return errorJson("hosted_search_unavailable", "未配置托管搜索端点，本地检索已禁用，未发送查询")
                .put("hosted_search_supported", false)
                .put("search_route", "unavailable")
        }
        return WebSearchService.providerFallback(executeWebSearch(query, fetchTop))
    }

    private suspend fun executeWorkspaceScript(args: JSONObject): JSONObject {
        return when (args.optString("action")) {
            "list" -> synchronized(workspaceLock) { workspaceScriptRegistry.list() }
            "remove" -> {
                val id = args.optString("id", "").trim()
                if (id.isEmpty()) errorJson("invalid_script_id", "id 不可为空")
                else synchronized(workspaceLock) { workspaceScriptRegistry.remove(id) }
            }
            "register" -> {
                val id = args.optString("id", "").trim()
                val relativePath = args.optString("relative_path", "").trim()
                val description = args.optString("description", "")
                val timeoutMs = if (args.has("timeout_ms")) args.optLong("timeout_ms", -1L)
                    else com.example.myapplication.agent.toolbox.WorkspaceScriptRegistry.DEFAULT_TIMEOUT_MS
                val schemaArray = args.optJSONArray("args_schema")
                val schema = mutableListOf<com.example.myapplication.agent.toolbox.ScriptArgSpec>()
                if (args.has("args_schema") && schemaArray == null) {
                    return errorJson("invalid_arg_schema", "args_schema 必须是数组")
                }
                if (schemaArray != null) {
                    for (i in 0 until schemaArray.length()) {
                        val item = schemaArray.optJSONObject(i)
                            ?: return errorJson("invalid_arg_schema", "args_schema 项必须是对象")
                        val name = item.optString("name", "").trim()
                        val type = when (item.optString("type", "").lowercase()) {
                            "string" -> com.example.myapplication.agent.toolbox.ScriptArgType.STRING
                            "int" -> com.example.myapplication.agent.toolbox.ScriptArgType.INT
                            "boolean" -> com.example.myapplication.agent.toolbox.ScriptArgType.BOOLEAN
                            else -> return errorJson("invalid_arg_schema", "不支持的参数类型")
                        }
                        val maxLength = if (!item.has("max_length") || item.isNull("max_length")) {
                            128
                        } else {
                            strictIntegerValue(item.opt("max_length"), Int.MIN_VALUE, Int.MAX_VALUE)
                                ?: return errorJson("invalid_arg_schema", "max_length 必须是整数")
                        }
                        val minValue = if (!item.has("min_value") || item.isNull("min_value")) {
                            null
                        } else {
                            strictSchemaLongValue(item.opt("min_value"))
                                ?: return errorJson("invalid_arg_schema", "min_value 必须是精确整数")
                        }
                        val maxValue = if (!item.has("max_value") || item.isNull("max_value")) {
                            null
                        } else {
                            strictSchemaLongValue(item.opt("max_value"))
                                ?: return errorJson("invalid_arg_schema", "max_value 必须是精确整数")
                        }
                        schema += com.example.myapplication.agent.toolbox.ScriptArgSpec(
                            name = name,
                            type = type,
                            required = item.optBoolean("required", true),
                            maxLength = maxLength,
                            minValue = minValue,
                            maxValue = maxValue,
                        )
                    }
                }
                synchronized(workspaceLock) {
                    workspaceScriptRegistry.register(id, relativePath, description, schema, timeoutMs)
                }
            }
            "run" -> {
                val id = args.optString("id", "").trim()
                if (id.isEmpty()) return errorJson("invalid_script_id", "id 不可为空")
                val scriptArgs = when {
                    !args.has("args") || args.isNull("args") -> JSONObject()
                    else -> args.optJSONObject("args")
                        ?: return errorJson("invalid_args", "args 必须是对象")
                }
                runInterruptible(Dispatchers.IO) { workspaceScriptRegistry.run(id, scriptArgs).toJson() }
            }
            else -> errorJson("invalid_action", "未知 workspace_script 操作")
        }
    }

    private fun executeReminder(args: JSONObject): JSONObject {
        val store = ReminderReceiver.createReminderStore(context)
        val zone = args.optString("zone", java.time.ZoneId.systemDefault().id)
            .ifBlank { java.time.ZoneId.systemDefault().id }
        fun parseDueMs(raw: String): Long? {
            if (raw.isBlank()) return null
            return runCatching { java.time.Instant.parse(raw).toEpochMilli() }.getOrElse {
                runCatching {
                    java.time.LocalDateTime.parse(raw)
                        .atZone(java.time.ZoneId.of(zone))
                        .toInstant()
                        .toEpochMilli()
                }.getOrNull()
            }
        }
        return when (args.optString("action")) {
            "list" -> store.list(args.optBoolean("include_history", false),
                if (args.has("window")) args.optString("window") else null, zone)
            "status" -> {
                val id = args.optString("id", "").trim().ifEmpty { null }
                val summary = store.statusSummary(id)
                if (summary.optString("status") != "ok") return summary
                val readiness = com.example.myapplication.agent.toolbox.AndroidReminderNotifier.readiness(context)
                summary.put("notification_permission_granted", readiness.postNotificationsGranted)
                summary.put("app_notifications_enabled", readiness.appNotificationsEnabled)
                summary.put("reminder_channel_exists", readiness.channelExists)
                summary.put("reminder_channel_importance", readiness.channelImportance)
                summary.put("notifications_ready", readiness.notificationsReady)
                summary.put("exact_alarm_allowed", readiness.exactAlarmAllowed)
                val notes = mutableListOf<String>()
                if (!readiness.notificationsReady) {
                    if (!readiness.postNotificationsGranted) notes += "缺少通知权限"
                    if (!readiness.appNotificationsEnabled) notes += "应用通知总开关已关闭"
                    if (readiness.channelImportance == "none") notes += "提醒通知渠道已静音关闭"
                }
                if (!readiness.exactAlarmAllowed) notes += "未授权精确闹钟，触发可能延迟"
                val pending = summary.optInt("pending_reconciliation_count", 0)
                if (pending > 0) notes += "存在 $pending 条未决对账回执"
                summary.put(
                    "message",
                    if (notes.isEmpty()) "提醒通知与精确闹钟就绪；未返回提醒标题或正文。"
                    else "提醒投递受限：" + notes.joinToString("，") + "。未返回提醒标题或正文。"
                )
            }
            "add" -> {
                val dueMs = parseDueMs(args.optString("due_iso", ""))
                    ?: return errorJson("invalid_due_time", "due_iso 必须是 ISO-8601 UTC 或本地时间")
                val dedupe = args.optString("dedupe_key", "").ifBlank { null }
                val repeat = if (args.has("repeat") && !args.isNull("repeat") && args.optString("repeat").isNotBlank()) {
                    args.optString("repeat")
                } else com.example.myapplication.agent.toolbox.ReminderRepeat.ONCE.wire
                store.add(args.optString("title", ""), dueMs, zone, dedupe, repeat)
            }
            "update" -> {
                val id = args.optString("id", "").trim()
                if (id.isEmpty()) return errorJson("invalid_id", "id 不可为空")
                val dueMs = if (args.has("due_iso") && !args.isNull("due_iso") && args.optString("due_iso").isNotBlank()) {
                    parseDueMs(args.optString("due_iso"))
                        ?: return errorJson("invalid_due_time", "due_iso 格式无效")
                } else null
                val title = if (args.has("title") && !args.isNull("title")) args.optString("title") else null
                val zoneArg = if (args.has("zone") && !args.isNull("zone") && args.optString("zone").isNotBlank()) {
                    args.optString("zone")
                } else null
                val repeatArg = if (args.has("repeat") && !args.isNull("repeat") && args.optString("repeat").isNotBlank()) {
                    args.optString("repeat")
                } else null
                store.update(id, title, dueMs, zoneArg, repeatArg)
            }
            "pause" -> {
                val id = args.optString("id", "").trim()
                if (id.isEmpty()) return errorJson("invalid_id", "id 不可为空")
                store.pause(id)
            }
            "resume" -> {
                val id = args.optString("id", "").trim()
                if (id.isEmpty()) return errorJson("invalid_id", "id 不可为空")
                store.resume(id)
            }
            "cancel" -> {
                val id = args.optString("id", "").trim()
                if (id.isEmpty()) return errorJson("invalid_id", "id 不可为空")
                store.cancel(id)
            }
            "snooze" -> {
                val id = args.optString("id", "").trim()
                if (id.isEmpty()) return errorJson("invalid_id", "id 不可为空")
                if (!args.has("delay_ms")) return store.snooze(id)
                val delay = args.opt("delay_ms")
                if (delay !is Number || delay.toDouble() % 1.0 != 0.0) {
                    return errorJson("invalid_snooze", "稍后时间必须是整数毫秒")
                }
                store.snooze(id, delay.toLong())
            }
            else -> errorJson("invalid_action", "未知提醒操作")
        }
    }

    // ==================== 特权 shell 与自写工具 ====================

    /** 自写工具账本快照：每次现读，不缓存，避免定义与执行看到两份真值。 */
    fun selfDefinedTools(): List<SelfDefinedTool> = preferences?.selfDefinedToolList().orEmpty()

    fun selfDefinedToolNames(): Set<String> = selfDefinedTools().map { it.name }.toSet()

    fun selfDefinedTool(name: String): SelfDefinedTool? = selfDefinedTools().firstOrNull { it.name == name }

    /** run_shell 与全部自写工具：执行前必须过审批闸门。 */
    fun isPrivilegedTool(toolName: String): Boolean =
        toolName == "root_diagnose" || ShellPolicy.isPrivilegedTool(toolName, selfDefinedToolNames())

    /**
     * run_shell、自写工具、define_tool 与 **MCP 远端工具**一律强制审批；元数据类工具回到通用分级闸门。
     *
     * MCP 为什么也算特权：远端 server 暴露什么能力本地完全不可知 —— 它可以是 shell、文件系统、数据库。
     * 而 `assessTool` 对这种名字一律判"安全只读"，STANDARD/EXPERT 下会 AUTO_ALLOW，
     * 于是"接了个 MCP"就等于"把远端能力接到无人值守通道上"。审批是唯一能让人看见"这次要动远端什么"的地方。
     */
    fun requiresApprovalAlways(toolName: String): Boolean =
        toolName in setOf("root_diagnose", "memory_update", "memory_forget", "copy_to_clipboard", "workspace_script") ||
        ShellPolicy.requiresApprovalAlways(toolName, selfDefinedToolNames()) ||
            (mcpTools.isMcpToolName(toolName) && selfDefinedTool(toolName) == null)

    /** 真正要执行的命令原文：run_shell 取 command 参数，自写工具按 $1..$9 绑定；其余返回 null。 */
    fun shellCommandOf(call: ToolCall): String? {
        val args = call.parseArgs()
        if (call.name == "root_diagnose") return WatchTools.diagnostics[args.optString("check")]
        if (call.name == ShellPolicy.TOOL_RUN_SHELL) {
            return args.optString("command", "")
        }
        val tool = selfDefinedTool(call.name) ?: return null
        return tool.bind(stringArray(args))
    }

    private fun privilegedToolDefinitions(): List<ToolDefinition> = listOf(
        ToolDefinition(
            name = ShellPolicy.TOOL_RUN_SHELL,
            description = "执行 shell 命令：默认选择可用的 Root / Shizuku / 本进程后端。" +
                "requireRoot=true 时只允许 Root 后端，Root 未启用或不可用就拒绝，不会降级。" +
                "调用按风险策略审批，破坏性命令不可被记住",
            parametersSchema = JSONObject().apply {
                put("type", "object")
                val props = JSONObject()
                props.put(
                    "command",
                    JSONObject().apply {
                        put("type", "string")
                        put("description", "action 为 exec（默认）时必填：要执行的 shell 命令原文，原样交给特权层执行；list/poll/stop 无需填写")
                    }
                )
                props.put(
                    "timeout",
                    JSONObject().apply {
                        put("type", "integer")
                        put(
                            "description",
                            "可选，超时毫秒数，默认 " + ShellPolicy.DEFAULT_TIMEOUT_MS +
                                "，允许 " + ShellPolicy.MIN_TIMEOUT_MS + "~" + ShellPolicy.MAX_TIMEOUT_MS
                        )
                    }
                )
                props.put(
                    "purpose",
                    JSONObject().apply {
                        put("type", "string")
                        put("description", "可选，一句话说明为什么跑这条命令，审批页会显示")
                    }
                )
                props.put(
                    "requireRoot",
                    JSONObject().apply {
                        put("type", "boolean")
                        put("description", "可选，true 表示必须由 Root 执行；Root 未启用或不可用时拒绝，不回退到其他后端")
                    }
                )
                props.put("action", JSONObject().apply {
                    put("type", "string")
                    put("enum", JSONArray(listOf("exec", "poll", "stop", "list")))
                    put("description", "可选，默认 exec；exec 执行命令，poll/stop/list 管理本进程内的后台任务")
                })
                props.put("cwd", JSONObject().apply {
                    put("type", "string")
                    put("description", "可选，相对应用私有 workspace 的工作目录")
                })
                props.put("background", JSONObject().apply {
                    put("type", "boolean")
                    put("description", "可选，true 表示后台启动并返回 job_id")
                })
                props.put("job_id", JSONObject().apply {
                    put("type", "string")
                    put("description", "action 为 poll 或 stop 时必填的任务 ID")
                })
                props.put("stdout_offset", JSONObject().apply {
                    put("type", "integer")
                    put("description", "poll 时可选，标准输出读取偏移")
                })
                props.put("stderr_offset", JSONObject().apply {
                    put("type", "integer")
                    put("description", "poll 时可选，错误输出读取偏移")
                })
                put("properties", props)
            }
        ),
        ToolDefinition(
            name = ShellPolicy.TOOL_DEFINE_TOOL,
            description = "给自己造一个新工具：命令模板里 \$1..\$9 是参数占位符，" +
                "定义会持久化并立刻出现在下一轮工具清单里。定义动作本身要审批",
            parametersSchema = JSONObject().apply {
                put("type", "object")
                val props = JSONObject()
                props.put(
                    "name",
                    JSONObject().apply {
                        put("type", "string")
                        put(
                            "description",
                            "工具名：小写字母开头，" + SelfDefinedToolBook.MinNameLength +
                                "~" + SelfDefinedToolBook.MaxNameLength + " 位，只含 a-z0-9_"
                        )
                    }
                )
                props.put(
                    "description",
                    JSONObject().apply {
                        put("type", "string")
                        put("description", "给自己看的能力说明，写清它做什么")
                    }
                )
                props.put(
                    "shellTemplate",
                    JSONObject().apply {
                        put("type", "string")
                        put("description", "命令模板，例如 getprop \$1；参数按序填进 \$1..\$9")
                    }
                )
                props.put(
                    "dangerLevel",
                    JSONObject().apply {
                        put("type", "string")
                        put("enum", JSONArray(listOf("safe", "risky", "destructive")))
                        put("description", "自评危险档位；实际执行时仍按渲染后的命令重新分档")
                    }
                )
                put("properties", props)
                put("required", JSONArray(listOf("name", "description", "shellTemplate", "dangerLevel")))
            }
        ),
        ToolDefinition(
            name = ShellPolicy.TOOL_LIST_TOOLS,
            description = "列出当前所有自写工具（名称、描述、命令模板与危险档位）",
            parametersSchema = JSONObject().apply {
                put("type", "object")
                put("properties", JSONObject())
                put("required", JSONArray())
            }
        ),
        ToolDefinition(
            name = ShellPolicy.TOOL_REMOVE_TOOL,
            description = "删除一个自写工具，释放名额",
            parametersSchema = JSONObject().apply {
                put("type", "object")
                val props = JSONObject()
                props.put(
                    "name",
                    JSONObject().apply {
                        put("type", "string")
                        put("description", "要删除的自写工具名")
                    }
                )
                put("properties", props)
                put("required", JSONArray(listOf("name")))
            }
        )
    )

    // ==================== 长期记忆写入方 ====================

    /**
     * remember_fact 的工具声明：显式记住一条长期偏好。
     *
     * 做成显式工具而不是后台隐式抽取，理由是模型记了什么必须**可解释、可撤销**：
     * 每一次写入都过审批页（[ShellPolicy.requiresApprovalAlways] 的强制档），
     * 主人当场就能看见要记住的原文并拒绝；记住的内容也能在设置里一键清空。
     */
    private fun memoryToolDefinition(): ToolDefinition = ToolDefinition(
        name = ShellPolicy.TOOL_REMEMBER_FACT,
        description = "把一条长期偏好/固定设定写进长期记忆库：写进去的内容之后每一轮请求都会" +
            "出现在系统提示词里，不需要主人重复交代。单条不超过 " + MemoryFactBook.MAX_FACT_LENGTH +
            " 字，重复的条目会被去重，清单上限 " + AgentPreferences.MAX_MEMORY_FACTS +
            " 条。每次写入都会弹审批页，要记住的原文给主人过目并可由主人当场拒绝",
        parametersSchema = JSONObject().apply {
            put("type", "object")
            val props = JSONObject()
            props.put(
                "fact",
                JSONObject().apply {
                    put("type", "string")
                    put("description", "要记住的一条事实，写成陈述句，例如「主人偏好中文回复，讨厌客套话」")
                }
            )
            put("properties", props)
            put("required", JSONArray(listOf("fact")))
        }
    )

    /** remember_fact 要落盘的那条内容：审批页与工具小胶囊都读它，避免两处各解析一遍入参。 */
    fun memoryFactOf(call: ToolCall): String {
        if (call.name != ShellPolicy.TOOL_REMEMBER_FACT) return ""
        return MemoryFactBook.normalize(call.parseArgs().optString("fact", ""))
    }

    /**
     * 真正落盘：去重与上限都在 [MemoryFactBook] 里，这里只负责把结局翻成结构化回执。
     * 失败形状与其它工具一致（status=error + error_type + message），isError 恒为 false。
     */
    private fun executeRememberFact(args: JSONObject, expectedWriteEpoch: String? = null): JSONObject {
        if (!(preferences?.memoryEnabled ?: AgentPreferences.DEFAULT_MEMORY_ENABLED)) {
            return errorJson("memory_disabled", "长期记忆总开关已关闭，先打开再记")
        }
        val store = memory ?: return errorJson("memory_unavailable", "长期记忆仓储尚未接线")
        val result = store.rememberFact(
            args.optString("fact", ""),
            AgentPreferences.MAX_MEMORY_FACTS,
            preferences?.memoryMaxFactLength ?: MemoryFactBook.MAX_FACT_LENGTH,
            expectedWriteEpoch = expectedWriteEpoch,
        )
        return when (result.status) {
            MemoryFactBook.Status.ADDED -> JSONObject().apply {
                put("status", "success")
                put("fact", result.fact)
                put("count", result.count)
                put("max", AgentPreferences.MAX_MEMORY_FACTS)
                put("message", "已写入长期记忆，下一轮请求的系统提示词里就会带上它")
            }

            MemoryFactBook.Status.DUPLICATE -> JSONObject().apply {
                put("status", "duplicate")
                put("fact", result.fact)
                put("count", result.count)
                put("max", AgentPreferences.MAX_MEMORY_FACTS)
                put("message", "这条已经在长期记忆里，未重复写入")
            }

            MemoryFactBook.Status.FULL -> errorJson(
                "memory_full",
                "长期记忆已达上限 " + AgentPreferences.MAX_MEMORY_FACTS + " 条，先清空或删旧条目再记"
            )

            MemoryFactBook.Status.UNAVAILABLE -> errorJson(
                "memory_unavailable", "无法读取长期记忆，原始数据已保留"
            )

            MemoryFactBook.Status.INVALID -> errorJson(
                "invalid_fact",
                "记忆内容不可为空，且单条不超过 " + MemoryFactBook.MAX_FACT_LENGTH + " 字"
            )
        }
    }

    private suspend fun executeRunShell(args: JSONObject): JSONObject {
        val action = args.optString("action", "exec").trim().ifEmpty { "exec" }
        when (action) {
            "list" -> return shellJobManager.list()
            "poll" -> {
                val jobId = args.optString("job_id", "").trim()
                if (jobId.isEmpty()) return errorJson("invalid_job_id", "job_id 不可为空")
                val snap = shellJobManager.poll(
                    jobId = jobId,
                    stdoutOffset = args.optInt("stdout_offset", 0),
                    stderrOffset = args.optInt("stderr_offset", 0)
                ) ?: return errorJson("job_not_found", "找不到该命令任务（可能已随应用重启失效）")
                return snap.toPollJson()
            }
            "stop" -> {
                val jobId = args.optString("job_id", "").trim()
                if (jobId.isEmpty()) return errorJson("invalid_job_id", "job_id 不可为空")
                return shellJobManager.stop(jobId)
            }
            "exec" -> Unit
            else -> return errorJson("invalid_action", "未知 shell 操作: $action")
        }

        val command = args.optString("command", "")
        ShellPolicy.validate(command)?.let { return errorJson("invalid_command", it) }
        val requested = if (args.has("timeout") && !args.isNull("timeout")) args.optLong("timeout") else null
        // 模型没给超时时用设置项 shell_command_timeout_ms，而不是出厂常量
        val timeoutMs = ShellPolicy.clampTimeout(requested, shellTimeoutFallbackMs())
        val requireRoot = args.optBoolean("requireRoot", false)
        val cwd = args.optString("cwd", "").trim().ifEmpty { null }
        val background = args.optBoolean("background", false)

        if (cwd != null || background) {
            if (requireRoot && shellRunner == null) {
                return errorJson("privilege_unavailable", "特权执行层尚未接线")
            }
            val started = if (background) {
                shellJobManager.start(command, cwd, timeoutMs, requireRoot)
            } else {
                shellJobManager.runToCompletion(command, cwd, timeoutMs, requireRoot)
            }
            return when (started) {
                is ShellJobStartResult.Rejected -> errorJson(started.errorType, started.message)
                is ShellJobStartResult.Started -> started.snapshot.toPollJson()
            }
        }

        val runner = shellRunner ?: return errorJson("privilege_unavailable", "特权执行层尚未接线")
        val run = if (requireRoot) {
            runner.runRoot(command, timeoutMs)
        } else {
            runner.run(command, timeoutMs)
        }
        if (requireRoot && run.backend != "ROOT") {
            val rejection = ToolAccessPolicy.rootAccessRejection(rootAvailable = false)
                ?: return errorJson("root_unavailable", "requireRoot=true 时只接受 Root 后端执行")
            return errorJson(rejection.errorType, run.stderr.ifBlank { rejection.message })
        }
        return shellResultJson(run)
    }

    private fun workspaceReadToolDefinition(): ToolDefinition = ToolDefinition(
        name = TOOL_FS_READ,
        description = "读取应用私有 workspace 内的文本文件。路径必须位于 workspace 内，支持按行分页。",
        parametersSchema = JSONObject().apply {
            put("type", "object")
            val properties = JSONObject()
            properties.put("path", JSONObject().apply {
                put("type", "string")
                put("description", "相对 workspace 的文件路径")
            })
            properties.put("startLine", JSONObject().apply {
                put("type", "integer")
                put("description", "可选，起始行号，从 1 开始，默认第 1 行")
            })
            properties.put("endLine", JSONObject().apply {
                put("type", "integer")
                put("description", "可选，结束行号，最多读取 200 行")
            })
            put("properties", properties)
            put("required", JSONArray(listOf("path")))
        }
    )

    private fun workspaceWriteToolDefinition(): ToolDefinition = ToolDefinition(
        name = TOOL_FS_WRITE,
        description = "在应用私有 workspace 内创建或替换 UTF-8 文本文件，单次内容最多 " +
            MAX_WORKSPACE_READ_BYTES + " 字节；路径不能逃出 workspace。",
        parametersSchema = JSONObject().apply {
            put("type", "object")
            val properties = JSONObject()
            properties.put("path", JSONObject().apply {
                put("type", "string")
                put("description", "相对 workspace 的目标文件路径")
            })
            properties.put("content", JSONObject().apply {
                put("type", "string")
                put("description", "要写入的 UTF-8 文本，最多 " + MAX_WORKSPACE_READ_BYTES + " 字节")
            })
            put("properties", properties)
            put("required", JSONArray(listOf("path", "content")))
        }
    )

    private fun workspaceEditToolDefinition(): ToolDefinition = ToolDefinition(
        name = TOOL_FS_EDIT,
        description = "仅在 workspace 文本文件中替换唯一匹配的原文，避免误改多个位置；文件和结果最多 " +
            MAX_WORKSPACE_READ_BYTES + " 字节。",
        parametersSchema = JSONObject().apply {
            put("type", "object")
            val properties = JSONObject()
            properties.put("path", JSONObject().apply {
                put("type", "string")
                put("description", "相对 workspace 的目标文件路径")
            })
            properties.put("oldText", JSONObject().apply {
                put("type", "string")
                put("description", "要精确匹配的非空原文，必须在文件中恰好出现一次")
            })
            properties.put("newText", JSONObject().apply {
                put("type", "string")
                put("description", "替换后的文本，可以为空")
            })
            put("properties", properties)
            put("required", JSONArray(listOf("path", "oldText", "newText")))
        }
    )

    private fun workspaceGrepToolDefinition(): ToolDefinition = ToolDefinition(
        name = TOOL_FS_GREP,
        description = "在 workspace 内递归查找字面文本，不执行正则表达式。最多扫描 " +
            MAX_WORKSPACE_GREP_FILES + " 个 UTF-8 文件并返回有限匹配。",
        parametersSchema = JSONObject().apply {
            put("type", "object")
            val properties = JSONObject()
            properties.put("query", JSONObject().apply {
                put("type", "string")
                put("description", "要查找的字面文本，1 到 " + MAX_WORKSPACE_GREP_QUERY_LENGTH + " 个字符")
            })
            properties.put("path", JSONObject().apply {
                put("type", "string")
                put("description", "可选，workspace 内的起始文件或目录，默认整个 workspace")
            })
            properties.put("caseSensitive", JSONObject().apply {
                put("type", "boolean")
                put("description", "是否区分大小写，默认 true")
            })
            put("properties", properties)
            put("required", JSONArray(listOf("query")))
        }
    )

    private fun workspaceGlobToolDefinition(): ToolDefinition = ToolDefinition(
        name = TOOL_FS_GLOB,
        description = "在 workspace 内按 glob 查找文件名，支持 *、? 和 **。扫描深度与结果数有上限。",
        parametersSchema = JSONObject().apply {
            put("type", "object")
            val properties = JSONObject()
            properties.put("pattern", JSONObject().apply {
                put("type", "string")
                put("description", "相对起始目录的 glob 模式，例如 **/*.txt")
            })
            properties.put("path", JSONObject().apply {
                put("type", "string")
                put("description", "可选，workspace 内的起始目录或文件，默认整个 workspace")
            })
            put("properties", properties)
            put("required", JSONArray(listOf("pattern")))
        }
    )

    private fun executeWorkspaceRead(args: JSONObject): JSONObject {
        val path = args.optString("path", "")
        val access = ToolAccessPolicy.resolveWorkspacePath(
            workspaceRoot = File(context.filesDir, WORKSPACE_DIRECTORY),
            requestedPath = path
        )
        val rejection = access.rejection
        if (rejection != null) return errorJson(rejection.errorType, rejection.message)
        val file = access.resolvedFile ?: return errorJson("invalid_path", "无法解析 workspace 文件路径")
        if (!file.isFile) return errorJson("file_not_found", "workspace 中没有这个普通文件")

        val startLine = if (args.has("startLine") && !args.isNull("startLine")) {
            args.optInt("startLine", -1)
        } else {
            1
        }
        val requestedEndLine = if (args.has("endLine") && !args.isNull("endLine")) {
            args.optInt("endLine", -1)
        } else {
            null
        }
        if (startLine < 1 || requestedEndLine?.let { it < startLine } == true) {
            return errorJson("invalid_line_range", "行号必须从 1 开始，结束行不能早于起始行")
        }
        if (requestedEndLine != null && requestedEndLine - startLine + 1 > MAX_WORKSPACE_READ_LINES) {
            return errorJson("line_range_too_large", "单次最多读取 " + MAX_WORKSPACE_READ_LINES + " 行")
        }

        val bytes = try {
            readWorkspaceBytes(file)
        } catch (_: WorkspaceFileTooLargeException) {
            return errorJson("file_too_large", "文件超过单次读取上限 " + MAX_WORKSPACE_READ_BYTES + " 字节")
        } catch (_: IOException) {
            return errorJson("file_read_failed", "读取 workspace 文件失败")
        } catch (_: SecurityException) {
            return errorJson("file_read_denied", "系统拒绝读取 workspace 文件")
        }

        val lines = String(bytes, Charsets.UTF_8).split('\n')
        val startIndex = startLine - 1
        val endExclusive = minOf(
            lines.size.toLong(),
            (requestedEndLine?.toLong() ?: (startIndex.toLong() + MAX_WORKSPACE_READ_LINES))
        ).toInt()
        val selected = if (startIndex >= lines.size) emptyList() else lines.subList(startIndex, endExclusive)
        return JSONObject().apply {
            put("status", "success")
            put("path", path)
            put("start_line", startLine)
            put("end_line", if (selected.isEmpty()) startLine - 1 else startLine + selected.size - 1)
            put("content", selected.joinToString("\n"))
            val hasMore = endExclusive < lines.size
            put("has_more", hasMore)
            if (hasMore) put("next_start_line", endExclusive + 1)
        }
    }

    private fun readWorkspaceBytes(file: File): ByteArray {
        val output = ByteArrayOutputStream(minOf(file.length(), MAX_WORKSPACE_READ_BYTES.toLong()).toInt())
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(4096)
            var total = 0
            while (true) {
                val remainingWithOverflowByte = MAX_WORKSPACE_READ_BYTES + 1 - total
                val count = input.read(buffer, 0, minOf(buffer.size, remainingWithOverflowByte))
                if (count < 0) break
                total += count
                if (total > MAX_WORKSPACE_READ_BYTES) throw WorkspaceFileTooLargeException()
                output.write(buffer, 0, count)
            }
        }
        return output.toByteArray()
    }

    private class WorkspaceFileTooLargeException : IOException()

    private data class WorkspaceFileEntry(val file: File, val relativePath: String)
    private data class WorkspaceDirectory(val file: File, val depth: Int)
    private data class WorkspaceTraversal(
        val entries: List<WorkspaceFileEntry>,
        val truncated: Boolean = false,
        val skippedEntries: Int = 0,
    )

    private fun executeWorkspaceWrite(args: JSONObject): JSONObject {
        val path = args.optString("path", "")
        val contentValue = args.opt("content")
        if (contentValue !is String) return errorJson("invalid_content", "content 必须是文本")
        val contentBytes = contentValue.toByteArray(Charsets.UTF_8)
        if (contentBytes.size > MAX_WORKSPACE_READ_BYTES) {
            return errorJson("content_too_large", "单次写入最多 " + MAX_WORKSPACE_READ_BYTES + " 字节")
        }

        return writeWorkspaceContent(path, contentBytes)
    }

    private fun executeWorkspaceEdit(args: JSONObject): JSONObject {
        val path = args.optString("path", "")
        val oldTextValue = args.opt("oldText")
        val newTextValue = args.opt("newText")
        if (oldTextValue !is String || oldTextValue.isEmpty() || newTextValue !is String) {
            return errorJson("invalid_edit", "oldText 必须是非空文本，newText 必须是文本")
        }

        val access = ToolAccessPolicy.resolveWorkspacePath(File(context.filesDir, WORKSPACE_DIRECTORY), path)
        access.rejection?.let { return errorJson(it.errorType, it.message) }
        val file = access.resolvedFile ?: return errorJson("invalid_path", "无法解析 workspace 文件路径")
        if (!file.isFile) return errorJson("file_not_found", "workspace 中没有这个普通文件")

        val bytes = try {
            readWorkspaceBytes(file)
        } catch (_: WorkspaceFileTooLargeException) {
            return errorJson("file_too_large", "文件超过单次编辑上限 " + MAX_WORKSPACE_READ_BYTES + " 字节")
        } catch (_: IOException) {
            return errorJson("file_read_failed", "读取 workspace 文件失败")
        } catch (_: SecurityException) {
            return errorJson("file_read_denied", "系统拒绝读取 workspace 文件")
        }
        val original = decodeWorkspaceText(bytes)
            ?: return errorJson("invalid_text_file", "fs.edit 只支持有效的 UTF-8 文本文件")

        var matchIndex = -1
        var searchFrom = 0
        while (searchFrom <= original.length - oldTextValue.length) {
            val foundAt = original.indexOf(oldTextValue, searchFrom)
            if (foundAt < 0) break
            if (matchIndex >= 0) return errorJson("edit_match_ambiguous", "原文出现多次，未修改文件")
            matchIndex = foundAt
            searchFrom = foundAt + 1
        }
        if (matchIndex < 0) return errorJson("edit_match_not_found", "原文未找到，未修改文件")

        val updated = buildString(original.length - oldTextValue.length + newTextValue.length) {
            append(original, 0, matchIndex)
            append(newTextValue)
            append(original, matchIndex + oldTextValue.length, original.length)
        }
        val updatedBytes = updated.toByteArray(Charsets.UTF_8)
        if (updatedBytes.size > MAX_WORKSPACE_READ_BYTES) {
            return errorJson("content_too_large", "编辑结果最多 " + MAX_WORKSPACE_READ_BYTES + " 字节")
        }
        return writeWorkspaceContent(path, updatedBytes)
    }

    private fun executeWorkspaceGrep(args: JSONObject): JSONObject {
        val queryValue = args.opt("query")
        if (queryValue !is String || queryValue.isEmpty() ||
            queryValue.length > MAX_WORKSPACE_GREP_QUERY_LENGTH || queryValue.indexOf('\u0000') >= 0
        ) {
            return errorJson(
                "invalid_query",
                "query 必须是 1 到 " + MAX_WORKSPACE_GREP_QUERY_LENGTH + " 个字符的有效文本"
            )
        }
        val requestedPath = args.optString("path", ".").ifBlank { "." }
        val root = File(context.filesDir, WORKSPACE_DIRECTORY)
        val access = ToolAccessPolicy.resolveWorkspacePath(root, requestedPath)
        access.rejection?.let { return errorJson(it.errorType, it.message) }
        val start = access.resolvedFile ?: return errorJson("invalid_path", "无法解析 workspace 搜索路径")
        if (!start.exists()) return errorJson("file_not_found", "workspace 中没有这个文件或目录")
        if (!start.isFile && !start.isDirectory) {
            return errorJson("not_regular_file", "搜索路径必须是普通文件或目录")
        }

        val files = collectWorkspaceFiles(root, start)
        val caseSensitive = args.optBoolean("caseSensitive", true)
        val matches = JSONArray()
        var filesScanned = 0
        var skippedLargeFiles = 0
        var skippedNonTextFiles = 0
        var skippedUnreadableFiles = 0
        var resultCharacters = 0
        var truncated = files.truncated
        val scanCount = minOf(files.entries.size, MAX_WORKSPACE_GREP_FILES)
        if (files.entries.size > scanCount) truncated = true

        scan@ for (entry in files.entries.take(scanCount)) {
            filesScanned++
            val bytes = try {
                readWorkspaceBytes(entry.file)
            } catch (_: WorkspaceFileTooLargeException) {
                skippedLargeFiles++
                continue
            } catch (_: IOException) {
                skippedUnreadableFiles++
                continue
            } catch (_: SecurityException) {
                skippedUnreadableFiles++
                continue
            }
            val text = decodeWorkspaceText(bytes)
            if (text == null) {
                skippedNonTextFiles++
                continue
            }

            var lineNumber = 0
            for (line in text.lineSequence()) {
                lineNumber++
                if (!line.contains(queryValue, ignoreCase = !caseSensitive)) continue

                val displayPath = entry.relativePath.take(MAX_WORKSPACE_GREP_PATH_CHARS)
                    .let { if (entry.relativePath.length > it.length) "$it…" else it }
                val item = JSONObject().apply {
                    put("path", displayPath)
                    put("line", lineNumber)
                    put("text", line.take(MAX_WORKSPACE_GREP_SNIPPET_CHARS).let {
                        if (line.length > it.length) "$it…" else it
                    })
                }
                val encodedLength = item.toString().length
                if (matches.length() >= MAX_WORKSPACE_GREP_MATCHES ||
                    resultCharacters + encodedLength > MAX_WORKSPACE_GREP_RESULT_CHARS
                ) {
                    truncated = true
                    break@scan
                }
                matches.put(item)
                resultCharacters += encodedLength
                if (matches.length() >= MAX_WORKSPACE_GREP_MATCHES ||
                    resultCharacters >= MAX_WORKSPACE_GREP_RESULT_CHARS) {
                    truncated = true
                    break@scan
                }
            }
        }

        return JSONObject().apply {
            put("status", "success")
            put("files_scanned", filesScanned)
            put("matches", matches)
            put("truncated", truncated)
            put("skipped_large_files", skippedLargeFiles)
            put("skipped_non_text_files", skippedNonTextFiles)
            put("skipped_unreadable_files", skippedUnreadableFiles + files.skippedEntries)
        }
    }

    private fun executeWorkspaceGlob(args: JSONObject): JSONObject {
        val rawPattern = args.opt("pattern")
        if (rawPattern !is String || rawPattern.isBlank() ||
            rawPattern.length > MAX_WORKSPACE_GLOB_PATTERN_LENGTH || rawPattern.indexOf('\u0000') >= 0
        ) {
            return errorJson(
                "invalid_pattern",
                "pattern 必须是 1 到 " + MAX_WORKSPACE_GLOB_PATTERN_LENGTH + " 个字符的有效 glob"
            )
        }
        val normalizedPattern = rawPattern.replace('\\', '/')
        if (normalizedPattern.startsWith('/') || normalizedPattern.split('/').any { it == ".." }) {
            return errorJson("invalid_pattern", "glob 模式不能使用绝对路径或 .. 跳转")
        }
        val matcher = try {
            Pattern.compile(globToRegex(normalizedPattern))
        } catch (_: java.util.regex.PatternSyntaxException) {
            return errorJson("invalid_pattern", "glob 模式无法解析")
        }

        val requestedPath = args.optString("path", ".").ifBlank { "." }
        val root = File(context.filesDir, WORKSPACE_DIRECTORY)
        val access = ToolAccessPolicy.resolveWorkspacePath(root, requestedPath)
        access.rejection?.let { return errorJson(it.errorType, it.message) }
        val start = access.resolvedFile ?: return errorJson("invalid_path", "无法解析 workspace 搜索路径")
        if (!start.exists()) return errorJson("file_not_found", "workspace 中没有这个文件或目录")
        if (!start.isFile && !start.isDirectory) {
            return errorJson("not_regular_file", "搜索路径必须是普通文件或目录")
        }

        val startRelative = workspaceRelativePath(root, start)
            ?: return errorJson("path_outside_workspace", "文件路径必须位于 workspace 目录内")
        val traversal = collectWorkspaceFiles(root, start)
        val matches = JSONArray()
        var resultCharacters = 0
        var truncated = traversal.truncated
        for (entry in traversal.entries) {
            val scopedPath = when {
                start.isFile -> entry.file.name
                startRelative == "." -> entry.relativePath
                entry.relativePath.startsWith("$startRelative/") ->
                    entry.relativePath.removePrefix("$startRelative/")
                else -> continue
            }
            if (!matcher.matcher(scopedPath).matches()) continue

            val displayPath = entry.relativePath.take(MAX_WORKSPACE_GLOB_PATH_CHARS)
                .let { if (entry.relativePath.length > it.length) "$it…" else it }
            val encodedLength = JSONArray().put(displayPath).toString().length - 2
            if (matches.length() >= MAX_WORKSPACE_GLOB_MATCHES ||
                resultCharacters + encodedLength > MAX_WORKSPACE_GLOB_RESULT_CHARS
            ) {
                truncated = true
                break
            }
            matches.put(displayPath)
            resultCharacters += encodedLength
        }

        return JSONObject().apply {
            put("status", "success")
            put("matches", matches)
            put("truncated", truncated)
            put("skipped_entries", traversal.skippedEntries)
        }
    }

    private fun globToRegex(glob: String): String {
        val regex = StringBuilder("^")
        var index = 0
        while (index < glob.length) {
            when (glob[index]) {
                '*' -> {
                    if (glob.getOrNull(index + 1) == '*') {
                        if (glob.getOrNull(index + 2) == '/') {
                            regex.append("(?:.*/)?")
                            index += 3
                        } else {
                            regex.append(".*")
                            index += 2
                        }
                    } else {
                        regex.append("[^/]*")
                        index++
                    }
                }
                '?' -> {
                    regex.append("[^/]")
                    index++
                }
                else -> {
                    val character = glob[index]
                    if (character in "\\.^$|()[]{}+") regex.append('\\')
                    regex.append(character)
                    index++
                }
            }
        }
        return regex.append('$').toString()
    }

    private fun workspaceRelativePath(workspaceRoot: File, file: File): String? = try {
        val root = workspaceRoot.canonicalFile.toPath()
        val canonicalFile = file.canonicalFile.toPath()
        if (!canonicalFile.startsWith(root)) null
        else root.relativize(canonicalFile).toString()
            .replace(File.separatorChar, '/')
            .ifEmpty { "." }
    } catch (_: IOException) {
        null
    } catch (_: SecurityException) {
        null
    }

    private fun collectWorkspaceFiles(workspaceRoot: File, start: File): WorkspaceTraversal {
        val root = workspaceRoot.canonicalFile
        fun entry(file: File): WorkspaceFileEntry? = try {
            val canonical = file.canonicalFile
            val relative = root.toPath().relativize(canonical.toPath()).toString()
                .replace(File.separatorChar, '/')
            if (relative.isEmpty() || relative == ".." || relative.startsWith("../")) null
            else WorkspaceFileEntry(canonical, relative)
        } catch (_: IOException) {
            null
        } catch (_: SecurityException) {
            null
        }

        if (start.isFile) {
            val single = entry(start)
            return WorkspaceTraversal(entries = listOfNotNull(single))
        }

        val directories = java.util.ArrayDeque<WorkspaceDirectory>()
        directories.add(WorkspaceDirectory(start.canonicalFile, 0))
        val visitedDirectories = mutableSetOf<String>()
        val visitedFiles = mutableSetOf<String>()
        val result = mutableListOf<WorkspaceFileEntry>()
        var visitedEntries = 0
        var skippedEntries = 0
        var truncated = false
        var entryLimitReached = false

        while (directories.isNotEmpty() && !entryLimitReached) {
            val current = directories.removeFirst()
            val canonicalDirectory = try {
                current.file.canonicalFile
            } catch (_: IOException) {
                skippedEntries++
                continue
            } catch (_: SecurityException) {
                skippedEntries++
                continue
            }
            if (!visitedDirectories.add(canonicalDirectory.path)) continue

            val capacity = MAX_WORKSPACE_TRAVERSE_ENTRIES - visitedEntries
            if (capacity <= 0) {
                truncated = true
                break
            }
            val children = mutableListOf<File>()
            var directoryUnreadable = false
            try {
                Files.newDirectoryStream(canonicalDirectory.toPath()).use { stream ->
                    for (childPath in stream) {
                        if (children.size >= capacity) {
                            truncated = true
                            entryLimitReached = true
                            break
                        }
                        children.add(childPath.toFile())
                    }
                }
            } catch (_: IOException) {
                directoryUnreadable = true
            } catch (_: SecurityException) {
                directoryUnreadable = true
            } catch (_: java.nio.file.DirectoryIteratorException) {
                directoryUnreadable = true
            }
            if (directoryUnreadable) {
                skippedEntries++
                continue
            }

            children.sortWith(Comparator<File> { left, right ->
                val insensitive = String.CASE_INSENSITIVE_ORDER.compare(left.name, right.name)
                if (insensitive != 0) insensitive else left.name.compareTo(right.name)
            })
            for (child in children) {
                if (visitedEntries >= MAX_WORKSPACE_TRAVERSE_ENTRIES) {
                    truncated = true
                    entryLimitReached = true
                    break
                }
                visitedEntries++
                val logicalRelative = try {
                    root.toPath().relativize(child.absoluteFile.toPath()).toString()
                        .replace(File.separatorChar, '/')
                } catch (_: IllegalArgumentException) {
                    skippedEntries++
                    continue
                }
                val checked = ToolAccessPolicy.resolveWorkspacePath(workspaceRoot, logicalRelative)
                if (!checked.isAllowed) {
                    skippedEntries++
                    continue
                }
                val resolved = checked.resolvedFile ?: continue
                if (resolved.isDirectory) {
                    if (current.depth >= MAX_WORKSPACE_TRAVERSE_DEPTH) {
                        truncated = true
                    } else {
                        directories.add(WorkspaceDirectory(resolved, current.depth + 1))
                    }
                } else if (resolved.isFile && visitedFiles.add(resolved.canonicalPath)) {
                    entry(resolved)?.let(result::add) ?: run { skippedEntries++ }
                }
            }
        }
        return WorkspaceTraversal(result, truncated, skippedEntries)
    }

    private fun decodeWorkspaceText(bytes: ByteArray): String? = try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()
    } catch (_: CharacterCodingException) {
        null
    }

    private fun workspaceOperation(name: String, args: JSONObject): JSONObject {
        fun read(path: String): ByteArray {
            val access = ToolAccessPolicy.resolveWorkspacePath(File(context.filesDir, WORKSPACE_DIRECTORY), path)
            val file = access.resolvedFile ?: error(access.rejection?.message ?: "路径无效")
            require(file.isFile) { "工作区文件不存在" }
            return readWorkspaceBytes(file)
        }
        val path = args.getString("path")
        val bytes = read(path)
        val result = JSONObject().put("status", "success").put("bytes", bytes.size)
        return when (name) {
            "fs_inspect" -> {
                val digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
                result.put("sha256", digest.joinToString("") { "%02x".format(it) })
            }
            "fs_compare" -> {
                val other = read(args.getString("target"))
                val size = minOf(bytes.size, other.size)
                val difference = (0 until size).firstOrNull { bytes[it] != other[it] }
                    ?: size.takeIf { bytes.size != other.size }
                result.put("equal", difference == null).put("first_different_byte", difference ?: JSONObject.NULL)
                    .put("target_bytes", other.size)
            }
            "fs_copy" -> writeWorkspaceContent(args.getString("target"), bytes, replace = false)
            else -> {
                require(decodeWorkspaceText(bytes) != null) { "仅能追加 UTF-8 文本" }
                val content = args.opt("content") as? String ?: error("缺少追加内容")
                require(content.isNotEmpty() && content.length <= MAX_WORKSPACE_READ_BYTES)
                val extra = content.toByteArray()
                require(bytes.size + extra.size <= MAX_WORKSPACE_READ_BYTES) { "追加结果超过 32 KiB" }
                writeWorkspaceContent(path, bytes + extra)
            }
        }
    }

    private fun writeWorkspaceContent(path: String, contentBytes: ByteArray, replace: Boolean = true): JSONObject {
        val workspaceRoot = File(context.filesDir, WORKSPACE_DIRECTORY)
        val access = ToolAccessPolicy.resolveWorkspacePath(workspaceRoot, path)
        access.rejection?.let { return errorJson(it.errorType, it.message) }
        val target = access.resolvedFile ?: return errorJson("invalid_path", "无法解析 workspace 文件路径")
        val parent = target.parentFile ?: return errorJson("invalid_path", "目标文件缺少父目录")
        if (!parent.exists() && !parent.mkdirs() && !parent.isDirectory) {
            return errorJson("workspace_unavailable", "无法创建 workspace 子目录")
        }

        val refreshed = ToolAccessPolicy.resolveWorkspacePath(workspaceRoot, path)
        refreshed.rejection?.let { return errorJson(it.errorType, it.message) }
        val resolvedTarget = refreshed.resolvedFile
            ?: return errorJson("invalid_path", "无法解析 workspace 文件路径")
        if (resolvedTarget.isDirectory || (resolvedTarget.exists() && !resolvedTarget.isFile)) {
            return errorJson("not_regular_file", "目标路径必须是普通文件")
        }

        val temporary = try {
            File.createTempFile(".krono-", ".tmp", resolvedTarget.parentFile)
        } catch (_: IOException) {
            return errorJson("file_write_failed", "无法创建 workspace 临时文件")
        } catch (_: SecurityException) {
            return errorJson("file_write_denied", "系统拒绝写入 workspace 文件")
        }

        return try {
            temporary.outputStream().use { it.write(contentBytes) }
            val finalCheck = ToolAccessPolicy.resolveWorkspacePath(workspaceRoot, path)
            finalCheck.rejection?.let { return errorJson(it.errorType, it.message) }
            if (finalCheck.resolvedFile?.path != resolvedTarget.path) {
                return errorJson("path_changed", "写入期间目标路径发生变化")
            }
            if (!replace) {
                Files.move(temporary.toPath(), resolvedTarget.toPath())
            } else try {
                Files.move(
                    temporary.toPath(),
                    resolvedTarget.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temporary.toPath(), resolvedTarget.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            JSONObject().apply {
                put("status", "success")
                put("path", path)
                put("bytes_written", contentBytes.size)
                put("message", "workspace 文件已写入")
            }
        } catch (_: IOException) {
            errorJson("file_write_failed", "写入 workspace 文件失败")
        } catch (_: SecurityException) {
            errorJson("file_write_denied", "系统拒绝写入 workspace 文件")
        } finally {
            if (temporary.exists()) temporary.delete()
        }
    }

    private fun executeDefineTool(args: JSONObject): JSONObject {
        val prefs = preferences
            ?: return errorJson("prefs_unavailable", "偏好存储未接线，工具定义无法持久化")
        val name = args.optString("name", "").trim()
        val description = args.optString("description", "")
        val template = args.optString("shellTemplate", args.optString("template", ""))
        val danger = SelfToolDanger.fromStorage(args.optString("dangerLevel", SelfToolDanger.RISKY.storage))
        SelfDefinedToolBook.validate(name, description, template)
            ?.let { return errorJson("invalid_tool", it) }

        val current = prefs.selfDefinedToolList()
        val next = SelfDefinedToolBook.upsert(
            current,
            SelfDefinedTool(name = name, description = description.trim(), shellTemplate = template, danger = danger)
        )
        val isNewTool = current.none { it.name == name }
        if (isNewTool && next.size == current.size) {
            return errorJson(
                "too_many_tools",
                "自写工具已达上限 " + SelfDefinedToolBook.MaxTools + " 个，先 remove_tool 再定义"
            )
        }
        prefs.saveSelfDefinedTools(next)
        return JSONObject().apply {
            put("status", "success")
            put("name", name)
            put("total", next.size)
            put("replaced", !isNewTool)
            put("message", "工具已注册，下一轮工具清单立即生效；调用它同样要审批")
        }
    }

    private fun executeListTools(): JSONObject {
        val tools = selfDefinedTools()
        val array = JSONArray()
        tools.forEach { tool ->
            array.put(
                JSONObject().apply {
                    put("name", tool.name)
                    put("description", tool.description)
                    put("shell_template", tool.shellTemplate)
                    put("danger", tool.danger.storage)
                }
            )
        }
        return JSONObject().apply {
            put("status", "success")
            put("count", tools.size)
            put("max", SelfDefinedToolBook.MaxTools)
            put("tools", array)
        }
    }

    private fun executeRemoveTool(args: JSONObject): JSONObject {
        val prefs = preferences
            ?: return errorJson("prefs_unavailable", "偏好存储未接线，工具定义无法持久化")
        val name = args.optString("name", "").trim()
        if (name.isEmpty()) return errorJson("invalid_tool", "工具名不可为空")
        val current = prefs.selfDefinedToolList()
        val next = SelfDefinedToolBook.remove(current, name)
        if (next.size == current.size) return errorJson("not_found", "没有名为 " + name + " 的自写工具")
        prefs.saveSelfDefinedTools(next)
        return JSONObject().apply {
            put("status", "success")
            put("removed", name)
            put("count", next.size)
            put("message", "工具已删除，下一轮工具清单不再包含它")
        }
    }

    /**
     * run_subagent：清单里有它才可能被调用，但会话中途改安全模式/开关仍可能让它失效，
     * 所以执行前按策略再核一次，失效就返回结构化错误而不是硬跑。
     */
    private suspend fun executeRunSubAgent(args: JSONObject): JSONObject {
        val task = args.optString("task", "").trim()
        if (task.isEmpty()) return errorJson("invalid_task", "子任务描述不可为空")
        val focus = args.optString("focus", "").trim().ifEmpty { null }
        // New dispatchers bind the identity-aware runner only.  Do not let the
        // legacy nullable binding short-circuit that path before it is tried.
        // Keep the legacy runner as a compatibility fallback for older hosts.
        val identityRunner = subAgentRunnerWithIdentity
        val legacyRunner = subAgentRunner
        if (identityRunner == null && legacyRunner == null) {
            return errorJson("subagent_unavailable", "子代理执行层尚未接线")
        }
        val mode = preferences?.securityMode ?: SecurityMode.STANDARD
        if (!SubAgentPolicy.isEffective(mode, preferences?.subAgentEnabled ?: false)) {
            return errorJson("subagent_disabled", "子代理模式需要专家模式与非空开关同时打开")
        }
        val parentInvocationId = currentCoroutineContext()[ToolInvocationContextElement]?.invocationId
        return identityRunner?.invoke(task, focus, 0, parentInvocationId)
            ?: legacyRunner!!.invoke(task, focus, 0)
    }

    private suspend fun executeSelfDefinedTool(tool: SelfDefinedTool, args: JSONObject): JSONObject {
        val command = tool.bind(stringArray(args))
        ShellPolicy.validate(command)?.let { return errorJson("invalid_command", it) }
        val runner = shellRunner ?: return errorJson("privilege_unavailable", "特权执行层尚未接线")
        val run = runner.run(command, ShellPolicy.clampTimeout(null, shellTimeoutFallbackMs()))
        return shellResultJson(run).apply { put("tool", tool.name) }
    }

    /** 执行上限的兜底值：设置项存在就用它，注册表没接线时退回出厂常量。 */
    private fun shellTimeoutFallbackMs(): Long =
        preferences?.shellCommandTimeoutMs ?: ShellPolicy.DEFAULT_TIMEOUT_MS

    private fun shellResultJson(run: ShellRun): JSONObject = JSONObject().apply {
        val auditFailed = run.auditFailed ||
            (run.backend == "ROOT" &&
                run.stderr.contains(com.example.myapplication.agent.privilege.ROOT_FINAL_AUDIT_FAILURE_MESSAGE))
        val originalExitCode = if (auditFailed) {
            run.originalExitCode
                ?: com.example.myapplication.agent.privilege.parseRootAuditFailureExitCode(run.stderr)
                ?: run.exitCode.takeIf { it != -1 }
        } else {
            null
        }
        put("status", if (auditFailed) "error" else if (run.isSuccess) "success" else "failed")
        if (auditFailed) {
            put("error_type", "audit_error")
            if (originalExitCode != null) put("original_exit_code", originalExitCode)
        }
        put("backend", run.backend)
        put("exit_code", if (auditFailed) -1 else run.exitCode)
        put("stdout", run.stdout.take(MaxOutputChars))
        put("stderr", run.stderr.take(MaxOutputChars))
        if (run.timedOut) put("timed_out", true)
        put(
            "summary",
            if (auditFailed) {
                "audit_error · exit=" + (originalExitCode ?: -1) + " · 后端 " + run.backend
            } else {
                "exit=" + run.exitCode + " · 后端 " + run.backend
            }
        )
    }

    private fun stringArray(args: JSONObject): List<String> {
        val array = args.optJSONArray("args") ?: return emptyList()
        return (0 until array.length()).map { index -> array.optString(index, "") }
    }

    /**
     * set_alarm：校验参数 → 拼系统闹钟 intent → 交给 [onLaunchIntent] 派发。
     *
     * 回执里的 `verified=false` 是刻意的：intent 只保证"已提交给时钟应用"，
     * 时钟应用有没有真的把闹钟写进它的库，本进程看不到（系统闹钟库是 signature 保护，见调研报告 §2.4）。
     */
    private fun executeSetAlarm(args: JSONObject): JSONObject {
        val weekdays = if (args.has("repeatWeekdays") && !args.isNull("repeatWeekdays")) {
            val array = args.optJSONArray("repeatWeekdays")
                ?: return errorJson("invalid_alarm", "repeatWeekdays 必须是 1~7 的整数数组")
            val values = mutableListOf<Int>()
            for (index in 0 until array.length()) {
                val value = strictIntegerValue(array.get(index), 1, 7)
                    ?: return errorJson("invalid_alarm", "repeatWeekdays 只能包含 1~7 的整数")
                values += value
            }
            values
        } else emptyList()
        val hour = strictIntegerArgument(args, "hour", 0, 23)
            ?: return errorJson("invalid_alarm", "hour 必须是 0~23 的整数")
        val minute = strictIntegerArgument(args, "minute", 0, 59)
            ?: return errorJson("invalid_alarm", "minute 必须是 0~59 的整数")
        val planned = WearClockPolicy.planAlarm(
            hour = hour,
            minute = minute,
            label = if (args.has("label") && !args.isNull("label")) args.optString("label", "") else null,
            repeatWeekdays = weekdays,
            skipUi = args.optBoolean("skipUi", true),
            vibrate = args.optBoolean("vibrate", false),
        )
        val plan = when (planned) {
            is PlanResult.Fail -> return errorJson(planned.code, planned.message)
            is PlanResult.Ok -> planned.value
        }
        return dispatchClockIntent(
            intent = WearClockIntents.alarmIntent(plan),
            unavailableCode = "alarm_app_unavailable",
            unavailableMessage = "设备上没有能处理 SET_ALARM 的时钟应用",
        ) { targetPackage ->
            JSONObject().apply {
                put("status", "success")
                put("hour", plan.hour)
                put("minute", plan.minute)
                plan.label?.let { put("label", it) }
                put("repeat_weekdays", JSONArray(plan.repeatWeekdays))
                put("target_package", targetPackage)
                put("skip_ui", plan.skipUi)
                put("verified", false)
                put("summary", WearClockIntents.summaryOf(plan) + " · " + targetPackage)
            }
        }
    }

    /** start_timer：秒数与"人话时长"二选一；两个都给时以秒数为准（更精确的那个）。 */
    private fun executeStartTimer(args: JSONObject): JSONObject {
        val seconds = if (args.has("durationSeconds") && !args.isNull("durationSeconds")) {
            strictIntegerArgument(args, "durationSeconds", 1, 86400)
                ?: return errorJson("invalid_duration", "durationSeconds 必须是 1~86400 的整数")
        } else {
            WearClockPolicy.parseDurationSeconds(args.optString("duration", ""))
                ?: return errorJson("invalid_duration", "解析不了这个时长：" + args.optString("duration", "") + "；请改用秒数或 5m / 1h30m 这类写法")
        }
        val planned = WearClockPolicy.planTimer(
            seconds = seconds,
            label = if (args.has("label") && !args.isNull("label")) args.optString("label", "") else null,
            skipUi = args.optBoolean("skipUi", true),
        )
        val plan = when (planned) {
            is PlanResult.Fail -> return errorJson(planned.code, planned.message)
            is PlanResult.Ok -> planned.value
        }
        return dispatchClockIntent(
            intent = WearClockIntents.timerIntent(plan),
            unavailableCode = "timer_app_unavailable",
            unavailableMessage = "设备上没有能处理 SET_TIMER 的应用",
        ) { targetPackage ->
            JSONObject().apply {
                put("status", "success")
                put("duration_seconds", plan.seconds)
                plan.label?.let { put("label", it) }
                put("target_package", targetPackage)
                put("skip_ui", plan.skipUi)
                put("verified", false)
                put("summary", WearClockIntents.summaryOf(plan) + " · " + targetPackage)
            }
        }
    }

    /**
     * create_calendar_event：校验成 [CalendarDraft] → 交给日历应用的新建界面。
     *
     * 回执是 `needs_user_confirmation` 而不是 `success`：本工具只打开界面并预填，
     * 用户在日历里点保存之前什么都没落库。写成 success 会让模型对用户说"日程已经建好了"。
     */
    private fun executeCreateCalendarEvent(args: JSONObject): JSONObject {
        val zone = java.util.TimeZone.getDefault().toZoneId()
        val durationMinutes = if (args.has("durationMinutes") && !args.isNull("durationMinutes")) {
            strictIntegerArgument(args, "durationMinutes", 1, 1440)
                ?: return errorJson("invalid_event", "durationMinutes 必须是 1~1440 的整数")
        } else null
        val reminderMinutes = if (args.has("reminderMinutes") && !args.isNull("reminderMinutes")) {
            strictIntegerArgument(args, "reminderMinutes", 0, CalendarPolicy.MAX_REMINDER_MINUTES)
                ?: return errorJson("invalid_event", "reminderMinutes 必须是 0~${CalendarPolicy.MAX_REMINDER_MINUTES} 的整数")
        } else null
        val planned = CalendarPolicy.draftFrom(
            title = args.optString("title", ""),
            beginLocal = args.optString("beginLocal", ""),
            durationMinutes = durationMinutes,
            endLocal = if (args.has("endLocal")) args.optString("endLocal", "") else null,
            allDay = args.optBoolean("allDay", false),
            location = if (args.has("location")) args.optString("location", "") else null,
            description = if (args.has("description")) args.optString("description", "") else null,
            reminderMinutes = reminderMinutes,
            zone = zone,
        )
        val draft = when (planned) {
            is PlanResult.Fail -> return errorJson(planned.code, planned.message)
            is PlanResult.Ok -> planned.value
        }
        val result = dispatchClockIntent(
            intent = CalendarIntents.insertIntent(draft),
            unavailableCode = "calendar_app_unavailable",
            unavailableMessage = "设备上没有能新建日程的日历应用",
        ) { targetPackage ->
            JSONObject().apply {
                put("status", "needs_user_confirmation")
                put("delivery", "intent_ui")
                put("title", draft.title)
                put("begin_ms", draft.beginMs)
                put("end_ms", draft.endMs)
                put("all_day", draft.allDay)
                draft.location?.let { put("location", it) }
                put("target_package", targetPackage)
                put("verified", false)
                put("reminder_applied", false)
                val reminderNote = if (draft.reminderMinutes != null) {
                    "；提醒需在日历应用里手动设置并确认保存"
                } else {
                    "（需在日历里确认保存）"
                }
                put("summary", CalendarIntents.summaryOf(draft, targetPackage) + reminderNote)
            }
        }
        return result
    }

    /**
     * 响应方预检 + 消除歧义 + 派发。
     *
     * 真机上 SET_ALARM 有 2 个响应方（Google 时钟 + Sleep as Android），直接 startActivity
     * 会被系统弹选择框；这里用 resolveActivity 的结果 `setPackage` 定死一个，并把包名回报给模型。
     * 不写死 `com.google.android.deskclock`：OEM 手表可能换包名。
     */
    private inline fun dispatchClockIntent(
        intent: Intent,
        unavailableCode: String,
        unavailableMessage: String,
        success: (targetPackage: String) -> JSONObject,
    ): JSONObject {
        val resolved = intent.resolveActivity(context.packageManager)
            ?: return errorJson(unavailableCode, unavailableMessage)
        intent.setPackage(resolved.packageName)
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val launcher = onLaunchIntent
            ?: return errorJson("ui_unavailable", "没有可用的前台界面，无法请求打开系统页面")
        val failure = launcher(intent)
        if (failure != null) return errorJson("launch_failed", failure)
        return success(resolved.packageName)
    }

    private fun errorJson(code: String, message: String): JSONObject = JSONObject().apply {
        put("status", "error")
        put("error_type", code)
        put("message", message)
    }

    private fun strictIntegerArgument(args: JSONObject, key: String, minimum: Int, maximum: Int): Int? {
        if (!args.has(key) || args.isNull(key)) return null
        return strictIntegerValue(args.get(key), minimum, maximum)
    }

    private fun strictIntegerValue(value: Any?, minimum: Int, maximum: Int): Int? {
        val number = value as? Number ?: return null
        val numericValue = number.toDouble()
        if (!numericValue.isFinite() || numericValue % 1.0 != 0.0) return null
        if (numericValue < minimum.toDouble() || numericValue > maximum.toDouble()) return null
        return numericValue.toInt()
    }

    private fun strictSchemaLongValue(value: Any?): Long? {
        val number = value as? Number ?: return null
        return when (number) {
            is Int, is Long, is Short, is Byte -> number.toLong()
            is Double, is Float -> {
                val numericValue = number.toDouble()
                if (!numericValue.isFinite() ||
                    numericValue < -9_007_199_254_740_991.0 ||
                    numericValue > 9_007_199_254_740_991.0 ||
                    numericValue % 1.0 != 0.0
                ) {
                    null
                } else {
                    numericValue.toLong()
                }
            }
            else -> null
        }
    }

    private fun SelfDefinedTool.toToolDefinition(): ToolDefinition = ToolDefinition(
        name = name,
        description = description + "（自写工具，调用必弹审批）",
        parametersSchema = JSONObject().apply {
            put("type", "object")
            val props = JSONObject()
            props.put(
                "args",
                JSONObject().apply {
                    put("type", "array")
                    put("description", "按顺序填入命令模板的参数，对应模板里的 \$1..\$9")
                    put("items", JSONObject().apply { put("type", "string") })
                }
            )
            put("properties", props)
            put("required", JSONArray())
        }
    )

    internal companion object {
        val workspaceLock = Any()
        /** 回给模型的输出上限：手表上下文小，超长输出截断但保留退出码与错误。 */
        const val MaxOutputChars = 4000
        const val TOOL_FS_READ = "fs.read"
        const val TOOL_FS_WRITE = "fs.write"
        const val TOOL_FS_EDIT = "fs.edit"
        const val TOOL_FS_GREP = "fs.grep"
        const val TOOL_FS_GLOB = "fs.glob"
        const val WORKSPACE_DIRECTORY = "workspace"
        const val MAX_WORKSPACE_READ_BYTES = 32 * 1024
        const val MAX_WORKSPACE_READ_LINES = 200
        const val MAX_WORKSPACE_GREP_QUERY_LENGTH = 256
        const val MAX_WORKSPACE_GREP_FILES = 40
        const val MAX_WORKSPACE_GREP_MATCHES = 20
        const val MAX_WORKSPACE_GREP_RESULT_CHARS = 3000
        const val MAX_WORKSPACE_GREP_PATH_CHARS = 256
        const val MAX_WORKSPACE_GREP_SNIPPET_CHARS = 160
        const val MAX_WORKSPACE_GLOB_PATTERN_LENGTH = 256
        const val MAX_WORKSPACE_GLOB_MATCHES = 100
        const val MAX_WORKSPACE_GLOB_RESULT_CHARS = 3000
        const val MAX_WORKSPACE_GLOB_PATH_CHARS = 256
        const val MAX_WORKSPACE_TRAVERSE_ENTRIES = 256
        const val MAX_WORKSPACE_TRAVERSE_DEPTH = 8

        val RISK_REQUIRING_BUILTIN_TOOLS = setOf(
            "set_system_power_mode",
            "adjust_matrix_density",
            ShellPolicy.TOOL_REMOVE_TOOL,
            TOOL_FS_WRITE,
            "fs_copy", "fs_append",
            "web_fetch", "calendar_view", "clock_view", "watch_settings",
            TOOL_FS_EDIT
        )
    }
}
