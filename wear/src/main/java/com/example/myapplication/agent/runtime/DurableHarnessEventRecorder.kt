package com.example.myapplication.agent.runtime

/**
 * Adapter for events returned by [HarnessEventLog.append]. It makes the persistence
 * result part of the caller's control flow: an append failure is thrown, and source
 * sequence state advances only after the durable store confirms the write.
 *
 * Production task execution uses this adapter from `AgentDispatcher`: the dispatcher obtains
 * the owner-scoped instance through `RuntimeDependencies.createHarnessEventRecorder(...)` and
 * records every task/tool Harness event after the in-memory source append succeeds.  The
 * adapter remains independently testable with a fake [HarnessEventStore].
 */
class DurableHarnessEventRecorder(
    private val store: HarnessEventStore,
    initialSourceSequence: Long = 0L,
) {
    private var lastSourceSequence = initialSourceSequence.also {
        require(it >= 0L) { "initial source sequence must be non-negative" }
    }

    /** Persist the next exact event emitted by the source log or throw on any gap/failure. */
    @Synchronized
    fun record(event: HarnessEvent): StoredHarnessEvent {
        val expected = lastSourceSequence + 1L
        require(event.sequence == expected) {
            "harness source sequence must be $expected, received ${event.sequence}"
        }
        val stored = store.append(event).getOrElse { failure ->
            throw IllegalStateException("Unable to durably append harness event", failure)
        }
        lastSourceSequence = event.sequence
        return stored
    }

    /** Durable query errors are propagated to the caller without synthesizing an empty trace. */
    fun readRun(runId: String, afterCursor: Long = 0L, limit: Int = HarnessEventStore.DEFAULT_PAGE_SIZE):
        StoredHarnessEventPage = store.readRun(runId, afterCursor, limit).getOrThrow()

    /** Explicit compatibility lookup for legacy events emitted without a run ID. */
    fun readLegacyTask(taskId: String, afterCursor: Long = 0L, limit: Int = HarnessEventStore.DEFAULT_PAGE_SIZE):
        StoredHarnessEventPage = store.readLegacyTask(taskId, afterCursor, limit).getOrThrow()
}
