package com.example.myapplication.presentation

import com.example.myapplication.agent.runtime.RuntimeController
import java.util.WeakHashMap

/** Volatile only: a recreated view over the same runtime inherits its drafts,
 * but draft text and images are not written to disk or sent through Binder. */
internal class SessionDraftVault(private val capacity: Int = 12, private val maxChars: Long = 4L * 1024 * 1024) {
    internal data class Entry(val revision: Long, val draft: TextInputState)
    private var revision = 0L
    private val cached = linkedMapOf<String, Entry>()
    private val external = LinkedHashSet<Long>()

    @Synchronized fun entry(session: String): Entry? = cached[session]

    /** A visible editor keeps its original owner even when the timeline moves. */
    @Synchronized fun project(activeSession: String, owner: String?, draft: TextInputState): TextInputState =
        if (owner != null && draft.isOpen) draft else cached[activeSession]?.draft ?: TextInputState()

    @Synchronized fun save(session: String, draft: TextInputState): Boolean {
        if (draft.text.isEmpty() && draft.attachedImages.isEmpty()) {
            cached.remove(session)
            return true
        }
        if (session !in cached && cached.size >= capacity) return false
        fun size(value: TextInputState) = value.text.length.toLong() + value.attachedImages.sumOf { it.length.toLong() }
        if (size(draft) + cached.entries.filter { it.key != session }.sumOf { size(it.value.draft) } > maxChars)
            return false
        cached[session] = Entry(++revision, draft.copy(isOpen = false, lastSent = null, lastSentImages = emptyList()))
        return true
    }

    @Synchronized fun clearIfSent(session: String, sent: Entry): Boolean {
        if (cached[session] != sent) return false
        cached.remove(session)
        return true
    }

    /** Reserve before enqueuing: a transport-unknown result never replays an
     * external intent from a recreated UI. An explicit new intent uses a new ID. */
    @Synchronized fun releaseUnsent(sequence: Long) { external.remove(sequence) }

    @Synchronized fun claimExternal(sequence: Long): Boolean {
        if (sequence in external) return false
        if (external.size >= 256) return false
        return external.add(sequence)
    }

    companion object {
        private val byOwner = WeakHashMap<RuntimeController, SessionDraftVault>()
        fun forOwner(owner: RuntimeController): SessionDraftVault = synchronized(byOwner) {
            byOwner.getOrPut(owner) { SessionDraftVault() }
        }
    }
}
