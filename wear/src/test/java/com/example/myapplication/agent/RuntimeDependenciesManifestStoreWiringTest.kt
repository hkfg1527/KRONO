package com.example.myapplication.agent

import com.example.myapplication.readProjectFile
import org.junit.Assert.assertTrue
import org.junit.Test

/** Production owner guard for the optional multi-invocation manifest body store. */
class RuntimeDependenciesManifestStoreWiringTest {
    private val dependencies = readProjectFile("src/main/java/com/example/myapplication/agent/RuntimeDependencies.kt")

    @Test
    fun runtimeOwnerCreatesAndPassesTheBoundedManifestStore() {
        assertTrue(
            "RuntimeDependencies must create the manifest store under app.filesDir and pass it to AgentRuntime",
            dependencies.contains("UnresolvedInvocationManifestStore") &&
                dependencies.contains("unresolvedInvocationManifestStore") &&
                dependencies.contains("unresolved-invocation-manifests.tsv"),
        )
    }
}
