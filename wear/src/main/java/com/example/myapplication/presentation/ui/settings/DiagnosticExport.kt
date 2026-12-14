package com.example.myapplication.presentation.ui.settings

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

/** 应用内脱敏诊断日志环形缓冲区（只存最近 warn/error 级别摘要，不申请 READ_LOGS 权限）。 */
object DiagnosticLogBuffer {
    private const val MAX_LINES = 40
    private val buffer = ArrayDeque<String>(MAX_LINES)
    private val bearerRegex = Regex("""(?i)(Bearer\s+)[^\s,;\"']+""")
    private val skRegex = Regex("""\bsk-[A-Za-z0-9_-]{6,}""")
    private val tokenParamRegex = Regex("""([?&](?:token|key|secret|t)=)[^&\s]+""", RegexOption.IGNORE_CASE)
    private val timeFmt = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue(): SimpleDateFormat = SimpleDateFormat("HH:mm:ss", Locale.US)
    }

    @Synchronized
    fun record(level: String, tag: String, message: String) {
        val clean = sanitize(message)
        if (clean.isEmpty()) return
        val stamp = timeFmt.get()!!.format(Date())
        val line = "$stamp ${level.trim().take(1).uppercase()}/${tag.trim()}: ${clean.take(180)}"
        while (buffer.size >= MAX_LINES) buffer.removeFirst()
        buffer.addLast(line)
    }

    @Synchronized
    fun recentLines(limit: Int = DIAG_LOG_TAIL_LIMIT): List<String> {
        if (limit <= 0 || buffer.isEmpty()) return emptyList()
        val list = buffer.toList()
        return if (list.size <= limit) list else list.takeLast(limit)
    }

    @Synchronized
    fun clear() {
        buffer.clear()
    }

    fun sanitize(raw: String): String = raw.trim()
        .replace('\n', ' ')
        .replace('\r', ' ')
        .replace(bearerRegex, "$1[redacted]")
        .replace(skRegex, "sk-[redacted]")
        .replace(tokenParamRegex, "$1[redacted]")
}

/** 摘要末尾最多带多少条日志占位行。 */
const val DIAG_LOG_TAIL_LIMIT: Int = 20

/** 诊断摘要需要的事实。全部由调用方（`SettingsStore`）现取，纯函数不碰 Android API。 */
data class DiagnosticFacts(
    val versionName: String,
    val versionCode: Int,
    val deviceModel: String,
    val sdkInt: Int,
    /**
     * 本进程堆上限（Runtime.maxMemory()）：进程最多能涨到这么多，不是设备总内存。
     * 曾经把 totalMemory() 当上限写出去，那个值只是"当前已向系统要到的配额"，会随 GC 缩小，
     * 交给别人看会被读成"这台表只有这么多内存"。
     */
    val heapMaxMb: Long,
    /** 本进程堆已用（totalMemory() - freeMemory()）：此刻占着多少。 */
    val heapUsedMb: Long,
    val modelName: String,
    /**
     * 最近的日志行（越靠后越新）。当前恒为空列表 —— 应用内还没有日志环形缓冲，
     * 而 `logcat` 需要 READ_LOGS 权限，本项**不申请新权限**，所以这里只留占位。
     */
    val recentLogLines: List<String> = emptyList(),
)

/** 取值为空时写进摘要的占位（ASCII：诊断文件可能被贴进任何终端）。 */
private const val DIAG_EMPTY_VALUE = "(unset)"

/** 导出子目录：应用私有 `filesDir` 下，不占外部存储、不需要任何权限。 */
private const val DIAG_DIR_NAME = "diagnostics"

/** 文件名里的时间戳图案（固定 Locale.US：避免某些地区把时分写成别的分隔符）。 */
private const val DIAG_FILE_STAMP = "yyyyMMdd-HHmmss"

/**
 * 纯函数：把事实拼成诊断摘要文本。无 IO、无权限、无 Android API，因此可在 JVM 里直接断言。
 *
 * 只写**能自证的事实**：版本号、设备型号、SDK、内存、当前模型名，加上最近日志的占位段。
 * 不写 API Key、不写地址、不写会话内容 —— 这份文件是**要交出去**的，少写一个字段就少一条泄露路径。
 *
 * 日志段永远取最后 [DIAG_LOG_TAIL_LIMIT] 条：多给的输入被截尾，一条都没有时写占位说明，
 * 而不是让摘要里出现一个空标题（空标题会被读成"日志丢失"）。
 */
fun buildDiagnosticReport(facts: DiagnosticFacts): String {
    val model = facts.modelName.trim().ifEmpty { DIAG_EMPTY_VALUE }
    val device = facts.deviceModel.trim().ifEmpty { DIAG_EMPTY_VALUE }
    val usedMb = facts.heapUsedMb.coerceAtLeast(0L)
    val tail = facts.recentLogLines.takeLast(DIAG_LOG_TAIL_LIMIT)
    return buildString {
        appendLine("WristAgent diagnostic summary")
        appendLine("version: " + facts.versionName + " (" + facts.versionCode + ")")
        appendLine("device: " + device)
        appendLine("sdk: " + facts.sdkInt)
        appendLine("memory: heap max " + facts.heapMaxMb + " MB / used " + usedMb + " MB")
        appendLine("model: " + model)
        appendLine("recent logs (last " + DIAG_LOG_TAIL_LIMIT + "):")
        if (tail.isEmpty()) {
            appendLine("- [placeholder] no in-app log buffer yet; would list the last " + DIAG_LOG_TAIL_LIMIT + " error/warn lines")
        } else {
            tail.forEach { appendLine("- " + it) }
        }
    }
}

/**
 * 把摘要写进应用私有目录，返回写入文件的绝对路径；失败返回 null。
 *
 * 目录是 `filesDir/diagnostics`：**不需要任何权限**，也不会被其它应用读到。
 * 同一秒内导出两次会覆盖同一个文件名 —— 内容是同一份摘要，覆盖无害。
 */
fun writeDiagnosticExport(context: Context, report: String, now: Long): String? = runCatching {
    val dir = File(context.filesDir, DIAG_DIR_NAME)
    dir.mkdirs()
    val stamp = SimpleDateFormat(DIAG_FILE_STAMP, Locale.US).format(Date(now))
    val file = File(dir, "diag-" + stamp + ".txt")
    file.writeText(report, Charsets.UTF_8)
    file.absolutePath
}.getOrNull()
