package com.example.myapplication.agent

import com.example.myapplication.agent.privilege.PrivilegeBackend
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.ConcurrentHashMap

enum class AuditOperation { TOOL_CALL, SHELL_COMMAND }
enum class AuditOutcome { STARTED, SUCCEEDED, FAILED, DENIED }

/** Metadata-only entry. Command arguments, tool output, prompts, and credentials have no fields here. */
data class AuditRecord(
    val timestampMs: Long = System.currentTimeMillis(),
    val operation: AuditOperation,
    val toolName: String? = null,
    val backend: PrivilegeBackend? = null,
    val risk: ShellDanger? = null,
    val outcome: AuditOutcome,
    val exitCode: Int? = null,
)

/** Append-only JSONL ledger shared by the application runtime and privileged execution paths. */
class AuditLogStore(private val file: File) {
    fun append(record: AuditRecord): Result<Unit> = runCatching {
        require(record.timestampMs >= 0L)
        require(record.toolName == null || TOOL_NAME.matches(record.toolName))
        synchronized(processLock(file)) {
            file.parentFile?.let { parent ->
                if (!parent.isDirectory && !parent.mkdirs() && !parent.isDirectory) {
                    throw java.io.IOException("无法创建审计目录")
                }
            }
            RandomAccessFile(file, "rw").use { output ->
                output.channel.lock().use {
                    output.seek(output.length())
                    output.write((encode(record).toString() + "\n").toByteArray(Charsets.UTF_8))
                    output.fd.sync()
                }
            }
        }
    }

    fun readAll(): Result<List<AuditRecord>> = runCatching {
        synchronized(processLock(file)) {
            if (!file.isFile) return@synchronized emptyList()
            // A detached runtime may append in another process. Readers must not
            // decode an intermediate JSONL line while that writer is committing.
            RandomAccessFile(file, "r").use { input ->
                input.channel.lock(0L, Long.MAX_VALUE, true).use {
                    file.readLines(Charsets.UTF_8).filter(String::isNotBlank).map(::decode)
                }
            }
        }
    }

    private fun encode(record: AuditRecord) = JSONObject().apply {
        put("timestampMs", record.timestampMs)
        put("operation", record.operation.name)
        put("toolName", record.toolName ?: JSONObject.NULL)
        put("backend", record.backend?.name ?: JSONObject.NULL)
        put("risk", record.risk?.name ?: JSONObject.NULL)
        put("outcome", record.outcome.name)
        put("exitCode", record.exitCode ?: JSONObject.NULL)
    }

    private fun decode(raw: String): AuditRecord {
        val json = JSONObject(raw)
        fun <T : Enum<T>> enumValue(type: Class<T>, key: String): T? =
            if (json.opt(key) == JSONObject.NULL) null else java.lang.Enum.valueOf(type, json.getString(key))
        return AuditRecord(
            timestampMs = json.getLong("timestampMs"),
            operation = enumValue(AuditOperation::class.java, "operation")
                ?: throw IllegalArgumentException("审计操作缺失"),
            toolName = if (json.opt("toolName") == JSONObject.NULL) null else json.getString("toolName"),
            backend = enumValue(PrivilegeBackend::class.java, "backend"),
            risk = enumValue(ShellDanger::class.java, "risk"),
            outcome = enumValue(AuditOutcome::class.java, "outcome")
                ?: throw IllegalArgumentException("审计结果缺失"),
            exitCode = if (json.opt("exitCode") == JSONObject.NULL) null else json.getInt("exitCode"),
        )
    }

    private fun processLock(file: File): Any =
        processLocks.computeIfAbsent(file.absoluteFile.path) { Any() }

    private companion object {
        val processLocks = ConcurrentHashMap<String, Any>()
        val TOOL_NAME = Regex("^[A-Za-z][A-Za-z0-9_.:-]{0,127}$")
    }
}
