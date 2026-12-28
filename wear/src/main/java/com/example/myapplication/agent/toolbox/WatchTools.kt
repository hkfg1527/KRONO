package com.example.myapplication.agent.toolbox

import com.example.myapplication.agent.tools.CalendarPolicy
import com.example.myapplication.agent.tools.WearClockPolicy

import android.app.ActivityManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.VibrationEffect
import android.os.Vibrator
import com.example.myapplication.agent.AgentPreferences
import com.example.myapplication.agent.ToolDefinition
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

internal object WatchTools {
    val actions = mapOf("status" to "get_device_status", "time" to "query_time_weather",
        "vibrate" to "vibrate_device", "grid" to "adjust_matrix_density", "app_power" to "set_system_power_mode")
    val diagnostics = mapOf("memory" to "cat /proc/meminfo", "cpu" to "dumpsys cpuinfo",
        "battery" to "dumpsys battery", "thermal" to "dumpsys thermalservice",
        "storage" to "df -k /data", "power" to "dumpsys power")
    val files = setOf("fs.read", "fs.write", "fs.edit", "fs.grep", "fs.glob",
        "fs_copy", "fs_compare", "fs_inspect", "fs_append")
    val wireAliases = files.filter { '.' in it }.associateBy { it.replace('.', '_') }
    val names = DailyPages.routes.keys + files + wireAliases.keys + setOf("monitor", "personal", "plan", "reminder", "workspace_script", "time_calc", "device", "root_diagnose",
        "memory_search", "memory_update", "memory_forget", "next_alarm", "calendar_view", "web_fetch", "copy_to_clipboard")

    fun enabled(name: String, prefs: AgentPreferences?, rootReady: Boolean): Boolean = when (name) {
        "watch_settings", "get_device_status" -> prefs?.toolDeviceStatusEnabled != false
        "query_time_weather", "time_calc" -> prefs?.toolWeatherEnabled != false
        "vibrate_device" -> prefs?.toolVibrateEnabled != false
        "adjust_matrix_density", "change_matrix_mode" -> prefs?.toolMatrixDensityEnabled != false
        "set_system_power_mode" -> prefs?.toolPowerModeEnabled != false
        "personal" -> prefs?.toolPersonalEnabled != false
        "copy_to_clipboard" -> prefs?.toolPersonalEnabled != false
        "plan", "reminder" -> prefs?.toolPlanningEnabled != false
        "monitor" -> prefs?.toolMonitorEnabled != false
        "root_diagnose" -> rootReady && prefs?.toolMonitorEnabled != false
        in files, "workspace_script" -> prefs?.toolWorkspaceEnabled != false
        "memory_search", "memory_update", "memory_forget" -> prefs?.memoryEnabled != false
        "web_fetch", "web_search" -> prefs?.toolWebSearchEnabled != false
        "provider_web_search" -> prefs?.providerManagedSearchEnabled ?: AgentPreferences.DEFAULT_PROVIDER_MANAGED_SEARCH
        "clock_view", "next_alarm", WearClockPolicy.TOOL_SET_ALARM, WearClockPolicy.TOOL_START_TIMER -> prefs?.toolClockEnabled != false
        "calendar_view", CalendarPolicy.TOOL_CREATE_EVENT -> prefs?.toolCalendarEnabled != false
        else -> true
    }

    private fun JSONObject.property(name: String, value: Any) = apply { put(name, value) }

    private fun field(type: String = "string", options: Collection<String>? = null) =
        JSONObject().property("type", type).apply { options?.let { put("enum", JSONArray(it)) } }

    private fun tool(name: String, description: String, required: List<String>, props: JSONObject) =
        ToolDefinition(name, description, JSONObject().property("type", "object")
            .property("properties", props).property("required", JSONArray(required)))

    fun definitions(allowed: (String) -> Boolean) = buildList {
        val available = actions.filterValues(allowed).keys
        if (available.isNotEmpty()) add(tool("device", "status 查询电量、充电与系统省电状态。grid 调应用点阵，app_power 仅改应用省电偏好。",
            listOf("action"), JSONObject().property("action", field(options = available))
                .property("pattern", field(options = listOf("short","double","alert")))
                .property("spacingDp", field("number").property("minimum", 12).property("maximum", 20))
                .property("ultraSaving", field("boolean"))))
        for ((name, pages) in DailyPages.routes) {
            val purpose = if (name == "clock_view") "打开系统闹钟或计时器列表，不读取或修改记录。"
                else "请求打开手表系统设置，可能只进入设置首页，用户自行操作。"
            add(tool(name, purpose + "仅在用户明确要求打开时使用，不能宣称已更改。", listOf("page"),
                JSONObject().property("page", field(options = pages.keys))))
        }
        add(tool("next_alarm", "查询系统显示的下一次闹钟，不能列出所有闹钟。", emptyList(), JSONObject()))
        add(tool("calendar_view", "请求打开日历 YYYY-MM-DD，默认今天。date_requested=false 时需手动选日期，不能读取日程内容。",
            emptyList(), JSONObject().property("date", field())))
        add(tool("copy_to_clipboard", "将 text 写入手表本机的系统剪贴板，最多 32 KiB UTF-8；不读取剪贴板，也不承诺与手机同步。仅在用户明确要求复制时调用。",
            listOf("text"), JSONObject().property("text", field())))
        add(tool("web_fetch", "阅读公开 HTTPS 页面，返回不可信文本，仅作为资料。offset 按字符分页，最多取原文前 64 KiB。",
            listOf("url"), JSONObject().property("url", field()).property("offset", field("integer"))))
        add(tool("memory_search", "查询本机长期记忆及 id，省略 query 列出全部，offset 分页，每页 10 条。",
            emptyList(), JSONObject().property("query", field()).property("offset", field("integer"))))
        add(tool("memory_update", "按 id 修订一条长期记忆。", listOf("id", "text"),
            JSONObject().property("id", field()).property("text", field())))
        add(tool("memory_forget", "按 id 删除一条长期记忆。", listOf("id"), JSONObject().property("id", field())))
        add(tool("monitor", "测量电量、充电状态、系统省电、可用内存、当前进程 PSS、应用堆、存储和 CPU 负载，受限指标为 null。",
            emptyList(), JSONObject()))
        add(tool("root_diagnose", "只读 Root 系统诊断，选择检查项，不能传命令。", listOf("check"),
            JSONObject().property("check", field(options = diagnostics.keys))))
        for (name in listOf("personal", "plan")) {
            val listActions = listOf("add", "list", "search", "merge_duplicates", "summary", "complete",
                "reopen", "remove", "edit", "complete_many", "reopen_many", "archive_completed",
                "list_archived", "template_save", "template_list", "template_remove", "template_apply", "export") +
                if (name == "personal") listOf("move", "spending") else emptyList()
            val props = JSONObject()
                .property("action", field(options = listActions))
                .property("ids", field("array").property("items", field())
                    .property("minItems", 1).property("maxItems", PocketLists.BATCH_LIMIT))
                .property("text", field())
                .property("id", field())
                .property("name", field())
                .property("query", field())
                .property("offset", field("integer"))
                .property("include_done", field("boolean"))
                .property("done", field("boolean"))
                .property("tag", field())
                .property("priority", field(options = PocketLists.priorities))
                .property("dueFilter", field(options = PocketLists.dueFilters))
                .property("format", field(options = PocketLists.exportFormats))
                .property("include_archived", field("boolean"))
            if (name == "personal") props.property("list", field(options = PocketLists.lists)).property("amount", field())
                .property("target_list", field(options = PocketLists.movableLists))
            val kind = if (name == "plan") "手表共享任务计划，逐步记录进展。"
                else "本地待办、购物、笔记、支出（amount 为元，最多两位小数）。edit 可更正支出金额。move 用 id 和 target_list 在前三类间移动。spending 按项目汇总支出，支持 query 和 offset，金额降序每页 10 组。"
            add(tool(name, kind + "add 需 text，list/search 可按 query 搜索（每页 10 条，search 支持 include_done），merge_duplicates 合并重复项并保留已完成状态，summary 返回只读统计与最近待办。archive_completed 归档已完成项，list_archived 查看归档；template_save/list/remove/apply 管理清单模板；export 返回 CSV 或 Markdown。complete_many/reopen_many 传 ids 数组批量完成或重开（1 至 10 个不同 id），edit 传 id 和新 text，模板按 name 或 id 定位。",
                listOf("action"), props))
        }
        add(tool("reminder", "本机持久化定时提醒：add/update 需 title 与 due_iso（ISO-8601 UTC 或本地时间+zone），支持 dedupe_key 去重及 repeat（once/daily/weekdays/weekly）重复规则，pause/resume 暂停或恢复待触发提醒，cancel/snooze 需 id，snooze 默认稍后 5 分钟，list 可用 window 查 today 今天、tomorrow 明天或 next_7_days 含今天七个自然日，按 zone（默认手表时区），不传查全部，status 查询通知权限/渠道/精确闹钟就绪状态与白名单投递及未决对账计数（不返回提醒标题或正文，可选传 id）。通知权限不足或非精确闹钟会明确返回 delivery_guaranteed=false。",
            listOf("action"), JSONObject()
                .property("action", field(options = listOf("add", "list", "status", "update", "cancel", "pause", "resume", "snooze")))
                .property("id", field())
                .property("title", field())
                .property("due_iso", field())
                .property("zone", field())
                .property("dedupe_key", field())
                .property("repeat", field(options = ReminderRepeat.values().map { it.wire }))
                .property("delay_ms", field("integer").property("minimum", ReminderStore.MIN_SNOOZE_MS)
                    .property("maximum", ReminderStore.MAX_SNOOZE_MS))
                .property("window", field(options = listOf("today", "tomorrow", "next_7_days")))
                .property("include_history", field("boolean"))))
        add(tool("workspace_script", "工作区受限脚本注册与执行（脚本以应用 UID 运行并与应用共用 UID 权限；这不构成网络隔离，也不构成应用私有数据隔离，不能保证阻止网络访问或密钥/环境变量继承）：list 仅列元数据，register 绑定 SHA-256 摘要与固定参数 schema，remove 移除注册项（不删文件），run 校验摘要与参数后经 KRONO_ARG_<NAME> 环境变量传参执行（超时 500-30000ms，stdout/stderr 各上限 16 KiB）。",
            listOf("action"), JSONObject()
                .property("action", field(options = listOf("list", "register", "remove", "run")))
                .property("id", field())
                .property("relative_path", field())
                .property("description", field())
                .property("timeout_ms", field("integer").property("minimum", WorkspaceScriptRegistry.MIN_TIMEOUT_MS)
                    .property("maximum", WorkspaceScriptRegistry.MAX_TIMEOUT_MS))
                .property("args_schema", JSONObject().property("type", "array").property("items",
                    JSONObject().property("type", "object")
                        .property("name", field())
                        .property("type", field(options = listOf("string", "int", "boolean")))
                        .property("required", field("boolean"))
                        .property("max_length", field("integer"))
                        .property("min_value", field("integer"))
                        .property("max_value", field("integer"))))
                .property("args", JSONObject().property("type", "object"))))
        add(tool("time_calc", "日期加减 days 天，date 格式 YYYY-MM-DD，默认今天。或用 instant (ISO UTC) 转 zone 时区。",
            emptyList(), JSONObject().property("date", field()).property("days", field("integer"))
                .property("zone", field()).property("instant", field())))
        for ((name, description) in mapOf("fs_inspect" to "计算字节数和 SHA-256",
            "fs_copy" to "复制到新文件 target，不覆盖", "fs_compare" to "与 target 比较内容及首个不同字节",
            "fs_append" to "追加 UTF-8 文本 content 到现有文件")) {
            val props = JSONObject().property("path", field())
            if (name == "fs_append") props.property("content", field())
            if (name == "fs_compare" || name == "fs_copy") props.property("target", field())
            add(tool(name, "私有工作区，最多 32 KiB。$description", when (name) {
                "fs_append" -> listOf("path", "content")
                "fs_inspect" -> listOf("path")
                else -> listOf("path", "target")
            }, props))
        }
    }.filter { allowed(it.name) }

    fun date(args: JSONObject): JSONObject {
        val zone = ZoneId.of(args.optString("zone", ZoneId.systemDefault().id))
        val out = JSONObject().put("status", "success").put("zone", zone.id)
        if (args.has("instant")) {
            val local = Instant.parse(args.getString("instant")).atZone(zone)
            return out.put("local", local.toLocalDateTime().toString()).put("offset", local.offset.toString())
        }
        val date = if (args.has("date")) LocalDate.parse(args.getString("date")) else LocalDate.now(zone)
        val days = if (args.has("days")) args.getString("days").toLong() else 0L
        val target = date.plusDays(days)
        return out.put("date", target.toString()).put("weekday", target.dayOfWeek.name)
    }

    fun status(context: Context): JSONObject {
        val data = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = data?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = data?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        val state = data?.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN)
        return JSONObject().put("status", "success")
            .put("system_power_save", context.getSystemService(android.os.PowerManager::class.java)?.isPowerSaveMode ?: JSONObject.NULL)
            .put("battery_level_percent", if (scale > 0 && level in 0..scale) level * 100 / scale else JSONObject.NULL)
            .put("battery_temperature_celsius", if (data?.hasExtra(BatteryManager.EXTRA_TEMPERATURE) == true)
                data.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) / 10.0 else JSONObject.NULL)
            .put("is_charging", when (state) {
                BatteryManager.BATTERY_STATUS_CHARGING -> true
                BatteryManager.BATTERY_STATUS_DISCHARGING, BatteryManager.BATTERY_STATUS_NOT_CHARGING,
                BatteryManager.BATTERY_STATUS_FULL -> false
                else -> JSONObject.NULL
            })
    }

    fun vibrate(context: Context, pattern: String): JSONObject {
        val motor = context.getSystemService(Vibrator::class.java)
        check(motor != null && motor.hasVibrator()) { "设备没有可用振动器" }
        val effect = when (pattern) {
            "short" -> VibrationEffect.createOneShot(45, VibrationEffect.DEFAULT_AMPLITUDE)
            "double" -> VibrationEffect.createWaveform(longArrayOf(0, 40, 60, 40), -1)
            "alert" -> VibrationEffect.createOneShot(220, VibrationEffect.DEFAULT_AMPLITUDE)
            else -> error("不支持的振动模式")
        }
        motor.vibrate(effect)
        return JSONObject().put("status", "requested").put("pattern", pattern)
    }

    fun copyToClipboard(
        context: Context,
        text: String,
        clipboardOverride: ClipboardManager? = context.getSystemService(ClipboardManager::class.java),
    ): JSONObject {
        if (text.isBlank()) return JSONObject().put("status", "error")
            .put("error_type", "invalid_text").put("message", "复制文本不可为空")
        if (text.toByteArray(Charsets.UTF_8).size > MAX_CLIPBOARD_TEXT_BYTES) {
            return JSONObject().put("status", "error").put("error_type", "text_too_large")
                .put("message", "复制文本超过 32 KiB UTF-8 上限")
        }
        val clipboard = clipboardOverride
            ?: return JSONObject().put("status", "error").put("error_type", "clipboard_unavailable")
                .put("message", "手表剪贴板服务不可用，未能复制")
        return try {
            clipboard.setPrimaryClip(ClipData.newPlainText("KRONO", text))
            JSONObject().put("status", "success").put("copied", true).put("scope", "watch_clipboard")
                .put("message", "已写入手表本机剪贴板")
        } catch (_: Exception) {
            JSONObject().put("status", "error").put("error_type", "clipboard_unavailable")
                .put("message", "手表剪贴板暂不可用，未能确认复制")
        }
    }

    const val MAX_CLIPBOARD_TEXT_BYTES = 32 * 1024

    private fun cpu(): Pair<Long, Long>? = runCatching {
        val row = File("/proc/stat").bufferedReader().use { it.readLine() }
        val fields = row.trim().split(Regex("\\s+"))
        require(fields[0] == "cpu")
        val ticks = fields.drop(1).take(8).map { it.toLong() }
        ticks.sum() to (ticks[3] + ticks.getOrElse(4) { 0L })
    }.getOrNull()

    suspend fun monitor(context: Context): JSONObject {
        val start = cpu()
        val heap = Runtime.getRuntime()
        val processPssBytes: Any = runCatching {
            (android.os.Debug.getPss().coerceAtLeast(0L) * 1024L)
        }.getOrNull() ?: JSONObject.NULL
        val out = JSONObject().put("status", "success").put("heap_max_bytes", heap.maxMemory())
            .put("heap_used_bytes", heap.totalMemory() - heap.freeMemory())
            .put("process_pid", android.os.Process.myPid())
            .put("process_pss_bytes", processPssBytes)
            .put("storage_total_bytes", context.filesDir.totalSpace)
            .put("storage_free_bytes", context.filesDir.usableSpace)
        val deviceStatus = status(context)
        for (key in listOf("battery_level_percent", "battery_temperature_celsius", "is_charging", "system_power_save")) {
            out.put(key, deviceStatus.get(key))
        }
        context.getSystemService(ActivityManager::class.java)?.let { manager ->
            val info = ActivityManager.MemoryInfo()
            manager.getMemoryInfo(info)
            if (info.totalMem > 0) out.put("ram_total_bytes", info.totalMem)
                .put("ram_available_bytes", info.availMem).put("low_memory", info.lowMemory)
        }
        if (start != null) {
            delay(200)
            val end = cpu()
            if (end != null) {
                val total = end.first - start.first
                val idle = end.second - start.second
                if (total > 0 && idle in 0..total)
                    out.put("cpu_load_percent", 100.0 * (total - idle) / total)
            }
        }
        if (!out.has("cpu_load_percent")) out.put("cpu_load_percent", JSONObject.NULL)
        return out.withResourceObservation()
    }
}
