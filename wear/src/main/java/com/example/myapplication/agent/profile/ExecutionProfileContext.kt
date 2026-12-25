package com.example.myapplication.agent.profile

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * Immutable execution policy pinned to one runtime task.
 *
 * This is deliberately a small coroutine-context value: it carries no preference store,
 * resource sampler, or mutable policy owner.  Dispatcher calls outside AgentRuntime may omit
 * it and retain their legacy preference based limits.
 */
class ExecutionProfileContext(
    val snapshot: ProfileSnapshot,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<ExecutionProfileContext>
}
