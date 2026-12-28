package com.example.myapplication.agent.runtime

import com.example.myapplication.agent.ChatSession
import com.example.myapplication.agent.session.sessionCatalogGeneration

enum class HistoryRecoveryStatus { BACKUP, TOO_LARGE, DAMAGED }

/** Drawer metadata only. Never contains transcripts, image URLs, approvals, or model credentials. */
data class RuntimeHistoryPage(
    val sessions: List<ChatSession>,
    val unavailableSessionIds: Set<String> = emptySet(),
    val offset: Int = 0,
    val previousOffset: Int? = null,
    val nextOffset: Int? = null,
    val limited: Boolean = false,
    val recoveryStatus: Map<String, HistoryRecoveryStatus> = emptyMap(),
    val generation: String? = null,
)

internal object RuntimeHistoryPaging {
    const val PAGE_SIZE = 12
    const val MAX_OFFSET = 1024
    const val MAX_ID_CHARS = 1_024
    const val MAX_TITLE_CHARS = 128

    fun validOffset(offset: Int) = offset in 0..MAX_OFFSET

    fun fromSessions(sessions: List<ChatSession>, offset: Int, activeId: String = ""): RuntimeHistoryPage? {
        if (!validOffset(offset)) return null
        val start = minOf(offset, ((sessions.size - 1).coerceAtLeast(0) / PAGE_SIZE) * PAGE_SIZE)
        return RuntimeHistoryPage(
            sessions.asSequence().drop(start).take(PAGE_SIZE).map(::summary).toList(),
            offset = start,
            previousOffset = previous(start),
            nextOffset = (start + PAGE_SIZE).takeIf { it < sessions.size && validOffset(it) },
            generation = sessionCatalogGeneration(sequence {
                yield(activeId)
                for (session in sessions) {
                    yield(session.id)
                    yield(boundTitle(session.title))
                }
            }),
        )
    }

    const val MAX_QUERY_CHARS = 80

    fun search(sessions: List<ChatSession>, query: String, offset: Int, activeId: String): RuntimeHistoryPage? {
        val text = query.trim()
        if (text.length !in 1..MAX_QUERY_CHARS) return null
        return fromSessions(sessions.filter { it.title.contains(text, ignoreCase = true) }, offset, activeId)
    }

    fun previous(offset: Int) = (offset - PAGE_SIZE).coerceAtLeast(0).takeIf { offset > 0 }

    fun summary(session: ChatSession): ChatSession =
        session.copy(title = boundTitle(session.title), history = emptyList(), conversationBlocks = emptyList())

    fun boundTitle(title: String): String {
        if (title.length <= MAX_TITLE_CHARS) return title
        val end = if (title[MAX_TITLE_CHARS - 1].isHighSurrogate()) MAX_TITLE_CHARS - 1 else MAX_TITLE_CHARS
        return title.substring(0, end)
    }
}
