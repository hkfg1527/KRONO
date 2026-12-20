package com.example.myapplication.agent.runtime.ipc

import com.example.myapplication.agent.ChatSession
import com.example.myapplication.agent.TaskStatus
import com.example.myapplication.agent.runtime.HistoryRecoveryStatus
import com.example.myapplication.agent.runtime.RuntimeHistoryPage
import com.example.myapplication.agent.runtime.RuntimeHistoryPaging
import org.json.JSONArray
import org.json.JSONObject

/** Small bounded Binder Bundle field. No FD, full history, approval, or image data. */
internal object RuntimeHistoryWire {
    const val MAX_JSON_CHARS = 96 * 1024
    private val generationPattern = Regex("[A-Za-z0-9_-]{43}")

    fun encode(page: RuntimeHistoryPage): String {
        require(RuntimeHistoryPaging.validOffset(page.offset))
        require(page.sessions.size <= RuntimeHistoryPaging.PAGE_SIZE)
        require(page.generation == null || generationPattern.matches(page.generation))
        val entries = JSONArray()
        val seen = HashSet<String>()
        page.sessions.forEach { session ->
            require(session.id.length in 1..RuntimeHistoryPaging.MAX_ID_CHARS && seen.add(session.id))
            entries.put(JSONObject().put("id", session.id)
                .put("title", RuntimeHistoryPaging.boundTitle(session.title))
                .put("created", session.createdAt).put("status", session.taskStatus.name)
                .put("unavailable", session.id in page.unavailableSessionIds)
                .put("recovery", page.recoveryStatus[session.id]?.name))
        }
        return JSONObject().put("offset", page.offset)
            .put("previous", page.previousOffset ?: -1).put("next", page.nextOffset ?: -1)
            .put("limited", page.limited).put("generation", page.generation).put("rows", entries).toString()
            .also { require(it.length <= MAX_JSON_CHARS) }
    }

    fun decode(text: String): RuntimeHistoryPage? {
        if (text.length !in 2..MAX_JSON_CHARS) return null
        return runCatching {
            val json = JSONObject(text)
            val rows = json.getJSONArray("rows")
            require(rows.length() <= RuntimeHistoryPaging.PAGE_SIZE)
            val offset = json.getInt("offset")
            require(RuntimeHistoryPaging.validOffset(offset))
            val previous = json.getInt("previous").takeIf { it != -1 }
            val next = json.getInt("next").takeIf { it != -1 }
            require(previous == null || (RuntimeHistoryPaging.validOffset(previous) && previous < offset))
            require(next == null || (RuntimeHistoryPaging.validOffset(next) && next > offset))
            val seen = HashSet<String>()
            val unavailable = HashSet<String>()
            val recovery = linkedMapOf<String, HistoryRecoveryStatus>()
            val result = List(rows.length()) {
                val item = rows.getJSONObject(it)
                val id = item.getString("id")
                val title = item.getString("title")
                require(id.length in 1..RuntimeHistoryPaging.MAX_ID_CHARS && seen.add(id))
                require(title.length <= RuntimeHistoryPaging.MAX_TITLE_CHARS)
                if (item.getBoolean("unavailable")) unavailable.add(id)
                item.optString("recovery").takeIf(String::isNotBlank)?.let {
                    recovery[id] = HistoryRecoveryStatus.valueOf(it)
                }
                ChatSession(id = id, title = title, createdAt = item.getLong("created"), conversationBlocks = emptyList(),
                    taskStatus = TaskStatus.valueOf(item.getString("status")))
            }
            val generation = if (json.has("generation")) json.getString("generation") else null
            require(generation == null || generationPattern.matches(generation))
            RuntimeHistoryPage(result, unavailable, offset, previous, next, json.getBoolean("limited"), recovery, generation)
        }.getOrNull()
    }
}
