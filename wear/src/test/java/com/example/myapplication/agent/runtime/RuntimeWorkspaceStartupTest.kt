package com.example.myapplication.agent.runtime

import com.example.myapplication.agent.workspace.TaskWorkspaceStore
import com.example.myapplication.agent.workspace.TaskWorkspaceTestWorker
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class RuntimeWorkspaceStartupTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun actualOwnerStartupReapsOnlyDeadKnownChildAndPreservesForeignDirectory() = runTest {
        val folder = tmp.root
        val java = File(File(System.getProperty("java.home"), "bin"),
            if (System.getProperty("os.name").orEmpty().startsWith("Windows", true)) "java.exe" else "java")
        val cp = listOf(TaskWorkspaceTestWorker::class.java, TaskWorkspaceStore::class.java, Unit::class.java)
            .map { File(it.protectionDomain.codeSource.location.toURI()).path }.distinct().joinToString(File.pathSeparator)
        val child = ProcessBuilder(java.absolutePath, "-cp", cp, TaskWorkspaceTestWorker::class.java.name,
            folder.path, "crash").redirectErrorStream(true).redirectOutput(File(folder, "child.log")).start()
        fun openOwner(): AgentRuntime = AgentRuntime(null, { error("Startup must not create a model gateway") },
            scope = backgroundScope, ioDispatcher = StandardTestDispatcher(testScheduler),
            taskWorkspaces = TaskWorkspaceStore(folder))
        try {
            val ready = File(folder, "worker-ready")
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (!ready.isFile && child.isAlive && System.nanoTime() < deadline) Thread.sleep(15)
            assertTrue("child must hold the actual OS lock", ready.isFile)
            val root = File(folder, "task-workspaces-v1")
            val active = checkNotNull(root.listFiles()?.singleOrNull { it.isDirectory && it.name.startsWith("task-") })
            val unknown = File(root, "task-00000000-0000-0000-0000-000000000000").apply { mkdir() }
            File(unknown, "keep").writeText("foreign")
            openOwner().let { try { runCurrent(); assertTrue(active.isDirectory) } finally { it.shutdown() } }
            assertTrue(child.destroyForcibly().waitFor(5, TimeUnit.SECONDS))
            openOwner().let {
                try {
                    runCurrent()
                    assertFalse(active.exists())
                    assertEquals("foreign", File(unknown, "keep").readText())
                } finally { it.shutdown() }
            }
        } finally {
            if (child.isAlive) child.destroyForcibly().waitFor(5, TimeUnit.SECONDS)
        }
    }
}
