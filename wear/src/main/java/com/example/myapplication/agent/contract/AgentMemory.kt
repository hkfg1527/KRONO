package com.example.myapplication.agent.contract

import android.content.Context
import android.content.SharedPreferences
import com.example.myapplication.agent.AgentPreferences
import com.example.myapplication.agent.contract.MemoryFactBook.Status
import com.example.myapplication.agent.remote.ConsoleJson
import java.util.UUID
import java.io.File
import java.io.RandomAccessFile

/**
 * 长记忆条目的规则（纯 Kotlin，零 Android / 零 org.json 依赖）。
 *
 * 解析、归一化、去重与上限只允许有一份：写入方（remember_fact）、条数统计与系统提示词注入
 * 都走这里，否则「记了 3 条、提示词里只出现 1 条」这类自相矛盾无法复现也无法修。
 */
object MemoryFactBook {

    /** 单条记忆的长度上限：手表上下文极小，一条超长记忆等于把长度预算吃掉大半。 */
    const val MAX_FACT_LENGTH = 120

    /** 设置项可调范围：40（很紧）到 240（宽松）。 */
    const val MIN_FACT_LENGTH = 40
    const val MAX_FACT_LENGTH_LIMIT = 240

    enum class Status { ADDED, DUPLICATE, FULL, INVALID, UNAVAILABLE }

    /**
     * 一次写入的结局：[status] 决定回执，[notes] 是**应当落盘**的内容（没写进去时等于原内容），
     * [count] 是这次之后的条目数。
     */
    data class WriteResult(val status: Status, val fact: String, val notes: String, val count: Int)

    /**
     * 条目视图：一行一条，空白行丢掉。
     *
     * 只认换行这一个分隔符，是因为 [normalize] 已经把条目内部的空白（含换行）折成空格：
     * 写入侧不可能造出带换行的单条，读取侧按行切就永远切不出半条。
     * 若这里再认分号，一条「先看日志；再看电池」会被写成一条、读成两条，条数与注入内容自相矛盾。
     */
    fun facts(notes: String): List<String> = notes.lines().map { normalize(it) }.filter { it.isNotEmpty() }

    /** 归一化：折叠空白并去掉首尾空格 —— 同一条记忆不该因为空格差异变成两条。 */
    fun normalize(raw: String): String = raw.trim().replace(Regex("\\s+"), " ")

    fun render(facts: List<String>): String = facts.joinToString("\n")

    /**
     * 写入判定：空值 / 超长 → INVALID，命中已有条目 → DUPLICATE，清单已满 → FULL，
     * 其余才真的追加。重复与超限都不改动已有清单。
     */
    fun add(
        notes: String,
        raw: String,
        maxFacts: Int,
        /** 单条长度上限，来自设置项 memory_max_fact_length；夹取在设置层完成。 */
        maxLength: Int = MAX_FACT_LENGTH
    ): WriteResult {
        val fact = normalize(raw)
        val current = facts(notes)
        val status = classify(current, fact, maxFacts, maxLength)
        val next = if (status == Status.ADDED) current + fact else current
        return WriteResult(status, fact, render(next), next.size)
    }

    internal fun classify(current: List<String>, fact: String, maxFacts: Int, maxLength: Int): Status {
        if (fact.isBlank() || fact.length > maxLength.coerceIn(MIN_FACT_LENGTH, MAX_FACT_LENGTH_LIMIT)) return Status.INVALID
        val identity = key(fact)
        if (current.any { key(it) == identity }) return Status.DUPLICATE
        return if (current.size >= maxFacts) Status.FULL else Status.ADDED
    }

    /** 近似重复的判据：忽略大小写、空白与标点，只比字母数字 —— 「喜欢 中文回复。」与「喜欢中文回复」是同一条。 */
    internal fun key(text: String): String =
        text.lowercase().filter { it.isLetterOrDigit() }.ifEmpty { normalize(text) }
}

/** 结构化长期记忆条目。分类独立于正文，审批前不把候选内容注入模型。 */
data class MemoryEntry(
    val id: String,
    val content: String,
    val index: Int = 0,
    val createdAt: Long = 0L,
    val updatedAt: Long = createdAt,
    val category: String = ""
)

private data class MemoryRecords(
    val entries: List<MemoryEntry> = emptyList(),
    val candidates: List<MemoryEntry> = emptyList(),
    val truncated: Boolean = false
) {
    /** 显式保存过的偏好无需再次询问。 */
    fun withEntries(next: List<MemoryEntry>): MemoryRecords {
        if (candidates.isEmpty()) return copy(entries = next)
        val confirmed = next.mapTo(mutableSetOf()) { MemoryFactBook.key(it.content) }
        return copy(entries = next, candidates = candidates.filterNot { MemoryFactBook.key(it.content) in confirmed })
    }

    fun encode(): String = ConsoleJson.write(mapOf(
        "version" to 2,
        "entries" to entries.map(::encodeEntry),
        "candidates" to candidates.map(::encodeEntry)
    ))

    private fun encodeEntry(entry: MemoryEntry) = mapOf(
        "id" to entry.id, "content" to entry.content, "category" to entry.category,
        "createdAt" to entry.createdAt, "updatedAt" to entry.updatedAt
    )

    companion object {
        // 遇到损坏或更高版本时保留原文。忽略坏条目再保存会永久丢失数据。
        fun decode(
            root: Map<String, Any?>,
            maxEntries: Int = AgentMemory.MAX_LEGACY_ENTRIES,
            maxTotalBytes: Int = AgentMemory.MAX_LEGACY_TOTAL_BYTES
        ): MemoryRecords? {
            if (root["version"] !in listOf(1, 2)) return null
            val ids = mutableSetOf<String>()
            var truncated = false
            fun readEntries(value: Any?): List<MemoryEntry>? {
                val items = value as? List<*> ?: return null
                val out = mutableListOf<MemoryEntry>()
                var totalBytes = 0
                for (item in items) {
                    val map = item as? Map<*, *> ?: return null
                    val id = (map["id"] as? String)?.trim().orEmpty()
                    val content = (map["content"] as? String).orEmpty()
                    if (id.isEmpty() || !ids.add(id) || content.isBlank()) return null
                    if (out.size >= maxEntries) {
                        truncated = true
                        break
                    }
                    val entryBytes = if (content.length > maxTotalBytes) {
                        Int.MAX_VALUE
                    } else {
                        content.toByteArray(Charsets.UTF_8).size
                    }
                    if (entryBytes > maxTotalBytes - totalBytes) {
                        truncated = true
                        continue
                    }
                    totalBytes += entryBytes
                    val createdAt = (map["createdAt"] as? Number)?.toLong() ?: 0L
                    out += MemoryEntry(
                        id, content, out.size, createdAt,
                        updatedAt = (map["updatedAt"] as? Number)?.toLong() ?: createdAt,
                        category = (map["category"] as? String).orEmpty()
                    )
                }
                return out
            }
            val entries = readEntries(root["entries"]) ?: return null
            val pending = if ("candidates" in root) readEntries(root["candidates"]) ?: return null else emptyList()
            return MemoryRecords(entries, pending, truncated)
        }
    }
}

/** 所有记忆读写都经过同一份结构化记录。 */
class AgentMemory(
    context: Context,
    private val prefs: SharedPreferences = context.getSharedPreferences("wear_agent_memory", Context.MODE_PRIVATE),
    private val transactionFile: File? = null,
) {

    companion object {
        internal const val MAX_LEGACY_ENTRIES = AgentPreferences.MAX_MEMORY_FACTS * 2
        internal const val MAX_LEGACY_TOTAL_BYTES = 64 * 1024
        private const val KEY_LONG_TERM_NOTES = "long_term_notes"
        private const val KEY_MEMORY_ENTRIES = "memory_entries_json"
        private const val KEY_WRITE_EPOCH = "memory_write_epoch"
        private const val KEY_SHORTCUT_INTENTS = "shortcut_intents"
        // 序列化同一进程内的迁移和读改写，避免同时到达的网页与工具写入相互覆盖。
        private val lock = Any()
    }

    private inline fun <T> guarded(action: () -> T): T = synchronized(lock) {
        val path = transactionFile
        if (path == null) action() else RandomAccessFile(path, "rw").use { file ->
            file.channel.lock().use { action() }
        }
    }

    // Privacy invalidation stores an opaque generation, never the deleted fact.
    internal fun writeEpoch(): String = guarded { rawEpoch() }
    private fun rawEpoch(): String = prefs.getString(KEY_WRITE_EPOCH, null) ?: "initial"

    /** 兼容旧的整份笔记接口。仅提供投影视图，不再单独存储。 */
    var longTermNotes: String
        get() = MemoryFactBook.render(facts())
        set(value) = guarded {
            val current = checkNotNull(load()) { "Memory storage unavailable" }
            if (value == MemoryFactBook.render(current.entries.map { it.content })) return@guarded
            val entries = MemoryFactBook.facts(value).distinctBy(MemoryFactBook::key).mapIndexed { index, fact ->
                newEntry(fact, index)
            }
            save(current.withEntries(entries), invalidatePendingWrites = true)
        }

    var shortcutIntents: String
        get() = prefs.getString(KEY_SHORTCUT_INTENTS, "") ?: ""
        set(value) = prefs.edit().putString(KEY_SHORTCUT_INTENTS, value).apply()

    fun facts(): List<String> = listEntries().map { it.content }

    fun listEntries(): List<MemoryEntry> = guarded { load()?.entries.orEmpty() }

    fun listCandidates(): List<MemoryEntry> = guarded { load()?.candidates.orEmpty() }

    fun proposeCandidate(
        rawText: String,
        category: String = "",
        maxLength: Int = MemoryFactBook.MAX_FACT_LENGTH
    ): MemoryEntry? = guarded {
        val records = load() ?: return null
        if (records.candidates.size >= AgentPreferences.MAX_MEMORY_FACTS) return null
        val content = rawText.trim()
        val all = (records.entries + records.candidates).map { it.content }
        if (MemoryFactBook.classify(all, content, Int.MAX_VALUE, maxLength) != Status.ADDED) return null
        val created = newEntry(content, records.candidates.size).copy(category = category.trim())
        save(records.copy(candidates = records.candidates + created))
        created
    }

    /** 复核时重新检查容量与长度。限制变化时保留未通过的候选，供用户处理。 */
    fun reviewCandidate(
        id: String,
        approve: Boolean,
        maxFacts: Int = AgentPreferences.MAX_MEMORY_FACTS,
        maxLength: Int = MemoryFactBook.MAX_FACT_LENGTH
    ): Boolean = guarded {
        val records = load() ?: return false
        val item = records.candidates.firstOrNull { it.id == id.trim() } ?: return false
        val entries = records.entries
        val next = if (approve) {
            val status = MemoryFactBook.classify(entries.map { it.content }, item.content, maxFacts, maxLength)
            if (status != Status.ADDED) return false
            entries + item.copy(index = entries.size, updatedAt = System.currentTimeMillis())
        } else entries
        save(MemoryRecords(next, records.candidates.filterNot { it.id == item.id }))
        true
    }

    fun addEntry(
        rawText: String,
        maxFacts: Int = AgentPreferences.MAX_MEMORY_FACTS,
        maxLength: Int = MemoryFactBook.MAX_FACT_LENGTH
    ): MemoryEntry? = guarded {
        val records = load() ?: return null
        val content = rawText.trim()
        val current = records.entries
        if (MemoryFactBook.classify(current.map { it.content }, content, maxFacts, maxLength) != Status.ADDED) return null
        val created = newEntry(content, current.size)
        save(records.withEntries(current + created))
        created
    }

    fun updateEntry(id: String, newText: String, maxLength: Int = MemoryFactBook.MAX_FACT_LENGTH): Boolean = guarded {
        val records = load() ?: return false
        val content = newText.trim()
        val current = records.entries
        val index = current.indexOfFirst { it.id == id.trim() }
        if (index < 0) return false
        val others = current.filterIndexed { i, _ -> i != index }.map { it.content }
        if (MemoryFactBook.classify(others, content, current.size, maxLength) != Status.ADDED) return false
        val next = current.toMutableList()
        next[index] = current[index].copy(content = content, updatedAt = System.currentTimeMillis())
        save(records.withEntries(next))
        true
    }

    fun deleteEntry(id: String): Boolean = guarded {
        val records = load() ?: return false
        val remaining = records.entries.filterNot { it.id == id.trim() }
        if (remaining.size == records.entries.size) return false
        save(records.copy(entries = remaining), invalidatePendingWrites = true)
        true
    }

    fun clearLongTermMemory() = guarded { save(MemoryRecords(), invalidatePendingWrites = true) }

    fun rememberFact(
        raw: String,
        maxFacts: Int,
        maxLength: Int = MemoryFactBook.MAX_FACT_LENGTH,
        expectedWriteEpoch: String? = null,
    ): MemoryFactBook.WriteResult = guarded {
        val fact = MemoryFactBook.normalize(raw)
        if (expectedWriteEpoch != null && expectedWriteEpoch != rawEpoch()) {
            return MemoryFactBook.WriteResult(Status.UNAVAILABLE, fact, "", 0)
        }
        val records = load() ?: return MemoryFactBook.WriteResult(Status.UNAVAILABLE, fact, "", 0)
        val current = records.entries
        val status = MemoryFactBook.classify(current.map { it.content }, fact, maxFacts, maxLength)
        val next = if (status == Status.ADDED) {
            (current + newEntry(fact, current.size)).also { save(records.withEntries(it)) }
        } else current
        MemoryFactBook.WriteResult(status, fact, MemoryFactBook.render(next.map { it.content }), next.size)
    }

    private fun newEntry(content: String, index: Int) = MemoryEntry(
        id = UUID.randomUUID().toString().replace("-", "").take(12),
        content = content,
        index = index,
        createdAt = System.currentTimeMillis()
    )

    private fun load(): MemoryRecords? {
        val raw = prefs.getString(KEY_MEMORY_ENTRIES, null)
        val root = if (raw != null) ConsoleJson.parseObject(raw) ?: return null else null
        val current = if (root != null) MemoryRecords.decode(root) ?: return null else MemoryRecords()
        val legacy = prefs.getString(KEY_LONG_TERM_NOTES, null)
        if (legacy == null && root?.get("version") != 1 && !current.truncated) return current
        // 保留已有条目及元数据，允许旧库略超新上限（如迁移重叠的 51 条）以继续读取/清理，但限制异常膨胀的总条数与总字节数。
        val entries = current.entries.toMutableList()
        val keys = entries.mapTo(mutableSetOf()) { MemoryFactBook.key(it.content) }
        var totalBytes = entries.sumOf { utf8Size(it.content) }
        if (legacy != null) {
            for (rawLine in legacy.lineSequence()) {
                if (entries.size >= MAX_LEGACY_ENTRIES || totalBytes >= MAX_LEGACY_TOTAL_BYTES) break
                if (rawLine.isBlank() || rawLine.length > MAX_LEGACY_TOTAL_BYTES) continue
                val fact = MemoryFactBook.normalize(rawLine)
                if (fact.isEmpty()) continue
                val factBytes = utf8Size(fact)
                if (factBytes > MAX_LEGACY_TOTAL_BYTES - totalBytes) continue
                if (keys.add(MemoryFactBook.key(fact))) {
                    entries += newEntry(fact, entries.size)
                    totalBytes += factBytes
                }
            }
        }
        return current.copy(truncated = false).withEntries(entries).also(::save)
    }

    private fun utf8Size(text: String): Int = text.toByteArray(Charsets.UTF_8).size

    private fun save(records: MemoryRecords, invalidatePendingWrites: Boolean = false) {
        val editor = prefs.edit().remove(KEY_LONG_TERM_NOTES)
        if (invalidatePendingWrites) editor.putString(KEY_WRITE_EPOCH, UUID.randomUUID().toString())
        if (records.entries.isEmpty() && records.candidates.isEmpty()) editor.remove(KEY_MEMORY_ENTRIES)
        else editor.putString(KEY_MEMORY_ENTRIES, records.encode())
        check(editor.commit()) { "Memory write could not be committed" }
    }

    /**
     * 生成注入 System 提示词顶部的固定记忆块
     */
    fun buildSystemMemoryHeader(): String {
        val sb = StringBuilder()
        sb.append("【宿主平台与长记忆核心约束】\n")
        val combinedNotes = facts()
        if (combinedNotes.isNotEmpty()) {
            sb.append("- 持久用户偏好 (长记忆): ").append(combinedNotes.joinToString("\n")).append("\n")
        }
        val shortcuts = shortcutIntents.trim()
        if (shortcuts.isNotEmpty()) {
            sb.append("- 手表常驻快捷能力: ").append(shortcuts).append("\n")
        }
        return sb.toString()
    }
}
