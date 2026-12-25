package com.example.myapplication.agent

import com.example.myapplication.readProjectFile
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A06 source guard. The durable store and recorder have their own contract
 * tests, but those tests cannot prove that a real Runtime/Dispatcher sends
 * events to them. The production wiring now exists; these checks only verify
 * that the source-level connection remains present and do not establish that
 * the durable sidecar is the sole authority for every event path.
 */
class HarnessProductionWiringGuardTest {
    private val dependencies = readProjectFile("src/main/java/com/example/myapplication/agent/RuntimeDependencies.kt")
    private val dispatcher = readProjectFile("src/main/java/com/example/myapplication/agent/AgentDispatcher.kt")

    @Test
    fun runtimeDependenciesOwnsTheDurableHarnessStore() {
        assertTrue(
            "RuntimeDependencies must construct a PersistentHarnessEventStore for the runtime owner",
            dependencies.contains("PersistentHarnessEventStore") &&
                dependencies.contains("harnessEventStore") &&
                dependencies.contains("createHarnessEventRecorder")
        )
    }

    @Test
    fun dispatcherPersistsEveryHarnessEventThroughTheDurableRecorder() {
        assertTrue(
            "Dispatcher must use DurableHarnessEventRecorder as the event sink",
            dispatcher.contains("DurableHarnessEventRecorder") &&
                dispatcher.contains("harnessEventRecorder") &&
                dispatcher.contains("harnessEventRecorder.record(")
        )
    }
}
