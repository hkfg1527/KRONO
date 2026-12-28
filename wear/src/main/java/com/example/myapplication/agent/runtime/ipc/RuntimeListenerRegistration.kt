package com.example.myapplication.agent.runtime.ipc

/**
 * Own the link/unlink pair even if loss of the peer races Binder registration.
 * Neither method calls platform code while holding the entry monitor.
 */
internal class RuntimeListenerRegistration(
    private val link: () -> Unit,
    private val unlink: () -> Unit,
) : AutoCloseable {
    private enum class Phase { NEW, LINKING, LINKED, CLOSED }
    private var phase = Phase.NEW

    fun attach(): Boolean {
        synchronized(this) {
            if (phase != Phase.NEW) return false
            phase = Phase.LINKING
        }
        val linked = try {
            link()
            true
        } catch (_: Exception) {
            false
        }
        val keep = synchronized(this) {
            (linked && phase == Phase.LINKING).also { phase = if (it) Phase.LINKED else Phase.CLOSED }
        }
        if (!keep) dispose()
        return keep
    }

    override fun close() {
        val detach = synchronized(this) {
            (phase == Phase.LINKED).also { phase = Phase.CLOSED }
        }
        if (detach) dispose()
    }

    private fun dispose() {
        try { unlink() } catch (_: Exception) { /* Already dead or not linked. */ }
    }
}
