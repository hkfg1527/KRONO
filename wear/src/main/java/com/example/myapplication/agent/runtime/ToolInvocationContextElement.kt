package com.example.myapplication.agent.runtime

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Carries the currently executing tool identity into nested tool adapters. */
class ToolInvocationContextElement(
    val invocationId: String,
) : AbstractCoroutineContextElement(Key) {
    init { require(invocationId.isNotBlank()) { "invocationId must not be blank" } }

    companion object Key : CoroutineContext.Key<ToolInvocationContextElement>
}
