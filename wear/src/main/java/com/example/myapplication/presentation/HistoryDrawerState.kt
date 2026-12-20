package com.example.myapplication.presentation

import com.example.myapplication.agent.runtime.HistoryRecoveryStatus
import com.example.myapplication.agent.runtime.RuntimeHistoryPage

/** One bounded, summary-only page. Conversation contents stay on the runtime owner. */
data class HistoryDrawerState(
    val page: RuntimeHistoryPage? = null,
    val requestedOffset: Int = 0,
    val loading: Boolean = false,
    val pageFailed: Boolean = false,
    val openingId: String? = null,
    val selectionFailed: Boolean = false,
    val query: String = "",
)

internal fun RuntimeHistoryPage.isUnavailable(sessionId: String): Boolean =
    sessionId in unavailableSessionIds || when (recoveryStatus[sessionId]) {
        HistoryRecoveryStatus.TOO_LARGE, HistoryRecoveryStatus.DAMAGED -> true
        else -> false
    }

/** Retain only offset breadcrumbs, never prior page rows or message data. */
internal class HistoryDrawerOffsets {
    private val preceding = ArrayDeque<Int>()
    private var current: Int? = null
    private var generation: String? = null

    fun generationChanged(page: RuntimeHistoryPage): Boolean =
        current != null && page.generation != generation

    fun reset() {
        preceding.clear()
        current = null
        generation = null
    }

    fun record(page: RuntimeHistoryPage): RuntimeHistoryPage {
        current?.let { prior ->
            when {
                page.offset > prior -> preceding.addLast(prior)
                page.offset < prior -> while (preceding.lastOrNull()?.let { it >= page.offset } == true) {
                    preceding.removeLast()
                }
            }
        }
        current = page.offset
        generation = page.generation
        return page.copy(previousOffset = preceding.lastOrNull() ?: page.previousOffset)
    }
}

/** Consumer-side race barrier; owner-side selection ordering must not depend on this. */
internal class HistoryDrawerRequests {
    private var epoch = 0L
    private var opened = false
    private var pageRequest = 0L
    private var selectionRequest = 0L

    data class Token(val epoch: Long, val sequence: Long)

    fun open() {
        invalidate()
        opened = true
    }

    fun invalidate() {
        opened = false
        epoch++
    }

    fun currentPageRequest(): Token? = if (opened) Token(epoch, pageRequest) else null

    fun requestPage(): Token? = if (opened) Token(epoch, ++pageRequest) else null

    fun cancelSelection() { selectionRequest++ }
    fun requestSelection(): Token? = if (opened) Token(epoch, ++selectionRequest) else null

    fun acceptsPage(token: Token): Boolean =
        opened && token.epoch == epoch && token.sequence == pageRequest

    fun acceptsSelection(token: Token): Boolean =
        opened && token.epoch == epoch && token.sequence == selectionRequest
}
