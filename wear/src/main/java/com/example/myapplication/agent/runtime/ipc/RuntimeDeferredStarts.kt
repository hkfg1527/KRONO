package com.example.myapplication.agent.runtime.ipc

/** Reserves only preparation, not permission. A stopped ticket occupies its slot
 * until the preparer actually unwinds, so blocked readers cannot accumulate. */
internal class RuntimeDeferredStarts(private val limit: Int = 2) {
    class Ticket internal constructor(val sessionId: String) {
        internal var cancelled = false
    }
    private val active = mutableMapOf<String, Ticket>()

    @Synchronized fun reserve(sessionId: String): Ticket? {
        if (sessionId.isBlank() || active.size >= limit || sessionId in active) return null
        return Ticket(sessionId).also { active[sessionId] = it }
    }

    @Synchronized fun cancel(sessionId: String) { active[sessionId]?.cancelled = true }

    @Synchronized fun release(ticket: Ticket) {
        if (active[ticket.sessionId] === ticket) active.remove(ticket.sessionId)
    }

    @Synchronized fun commit(ticket: Ticket, admit: () -> Boolean): Boolean {
        if (active[ticket.sessionId] !== ticket || ticket.cancelled) return false
        ticket.cancelled = true // one commit even if the caller receives no result
        return admit()
    }
}
