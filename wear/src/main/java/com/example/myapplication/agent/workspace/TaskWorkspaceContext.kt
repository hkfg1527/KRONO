package com.example.myapplication.agent.workspace

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Runtime-owned, process-local capability; never shipped as a path, prompt, or Binder value. */
internal class TaskWorkspaceContext(val lease: TaskWorkspaceLease) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<TaskWorkspaceContext>
}
