package com.example.myapplication.agent.contract

import android.content.ContextWrapper
import android.content.SharedPreferences
import com.example.myapplication.agent.FakeSharedPreferences
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.Properties
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Cross-process fixture: real memory codec and file lock, test-only disk preferences.
 * Only the preferences transport is substituted, not its synchronization. */
class AgentMemoryProcessTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun twoProcessesSerializeWritesAndDeletedOrClearedFactsCannotReturn() {
        val root = temp.newFolder()
        val parent = memory(root)
        val seed = checkNotNull(parent.addEntry("local fixture seed"))
        val classpath = listOf(
            System.getProperty("java.class.path"),
            location(AgentMemoryWriterFixture::class.java), location(AgentMemory::class.java),
            location(FakeSharedPreferences::class.java), location(ContextWrapper::class.java),
            location(kotlin.Unit::class.java)
        ).distinct().joinToString(File.pathSeparator)
        val java = File(System.getProperty("java.home"), "bin/java").path
        val argsFile = File(root, "classpath.args")
        argsFile.writeText("-cp \"" + classpath.replace('\\', '/') + "\"")
        val child = ProcessBuilder(java, "@" + argsFile.path, AgentMemoryWriterFixture::class.java.name, root.path)
            .redirectErrorStream(true).start()
        try {
            repeat(6) { assertNotNull(parent.addEntry("parent fixture $it")) }
            waitMarker(root, "before-delete")
            assertEquals(13, parent.facts().size)
            assertTrue(parent.deleteEntry(seed.id))
            marker(root, "deleted")
            waitMarker(root, "before-clear")
            assertEquals(12, parent.facts().size)
            parent.clearLongTermMemory()
            marker(root, "cleared")
            assertTrue(child.waitFor(10, TimeUnit.SECONDS))
            assertEquals(0, child.exitValue())
            assertTrue(parent.facts().isEmpty())
        } finally {
            child.destroyForcibly()
            child.waitFor(5, TimeUnit.SECONDS)
        }
    }

    private fun location(type: Class<*>) =
        File(checkNotNull(type.protectionDomain.codeSource).location.toURI()).path
}

object AgentMemoryWriterFixture {
    @JvmStatic fun main(args: Array<String>) {
        val dir = File(args.single())
        val store = memory(dir)
        repeat(6) { check(store.addEntry("child fixture $it") != null) }
        val beforeDelete = store.writeEpoch()
        marker(dir, "before-delete")
        waitMarker(dir, "deleted")
        check(store.rememberFact("local fixture seed", 20, expectedWriteEpoch = beforeDelete).status ==
            MemoryFactBook.Status.UNAVAILABLE)
        val beforeClear = store.writeEpoch()
        marker(dir, "before-clear")
        waitMarker(dir, "cleared")
        check(store.rememberFact("late fixture", 20, expectedWriteEpoch = beforeClear).status ==
            MemoryFactBook.Status.UNAVAILABLE)
        check(store.facts().isEmpty())
    }
}

private fun marker(root: File, name: String) { Files.createFile(File(root, name).toPath()) }

private fun waitMarker(root: File, name: String) {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
    while (!File(root, name).exists()) {
        check(System.nanoTime() < deadline) { "memory fixture coordination timeout" }
        Thread.sleep(10)
    }
}

private fun memory(dir: File) =
    AgentMemory(ContextWrapper(null), ProcessDiskPreferences(File(dir, "prefs-test.properties")),
        File(dir, "memory-writer.lock"))

private class ProcessDiskPreferences(private val file: File) : SharedPreferences by FakeSharedPreferences() {
    private fun read() = Properties().also { properties ->
        if (file.isFile) file.inputStream().use { properties.load(it) }
    }
    override fun getString(key: String, defValue: String?): String? = read().getProperty(key, defValue)

    override fun edit(): SharedPreferences.Editor =
        object : SharedPreferences.Editor by FakeSharedPreferences().edit() {
            private val pending = linkedMapOf<String, String?>()
            override fun putString(key: String, value: String?) = apply { pending[key] = value }
            override fun remove(key: String) = apply { pending[key] = null }
            override fun commit(): Boolean {
                val values = read()
                for ((key, value) in pending) if (value == null) values.remove(key) else values.setProperty(key, value)
                val temporary = Files.createTempFile(file.parentFile.toPath(), "prefs-fixture-", ".tmp")
                try {
                    temporary.toFile().outputStream().use { values.store(it, null) }
                    Files.move(temporary, file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
                    return true
                } finally { Files.deleteIfExists(temporary) }
            }
        }
}
