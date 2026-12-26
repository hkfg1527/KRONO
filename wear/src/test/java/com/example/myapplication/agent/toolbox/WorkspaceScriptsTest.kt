package com.example.myapplication.agent.toolbox

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Unit tests for [WorkspaceScriptRegistry].
 *
 * Uses Robolectric only so Android's `org.json` classes are real instead of Gradle stub defaults;
 * no Android Context is used.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WorkspaceScriptsTest {

    private lateinit var tempParent: File
    private lateinit var workspace: File
    private lateinit var scriptsDir: File

    @Before
    fun setUp() {
        tempParent = Files.createTempDirectory("krono-ws-scripts-").toFile().canonicalFile
        workspace = File(tempParent, "workspace").apply { mkdirs() }
        scriptsDir = File(workspace, WorkspaceScriptRegistry.SCRIPTS_DIR_NAME).apply { mkdirs() }
    }

    @After
    fun tearDown() {
        tempParent.deleteRecursively()
    }

    private class FakeProcess(
        outBytes: ByteArray = ByteArray(0),
        errBytes: ByteArray = ByteArray(0),
        private val exit: Int = 0,
        private val hangUntilDestroyed: Boolean = false
    ) : Process() {
        private val alive = AtomicBoolean(true)
        private val latch = CountDownLatch(1)
        val destroyCalls = AtomicInteger(0)
        val destroyForciblyCalls = AtomicInteger(0)
        private val outStream = ByteArrayInputStream(outBytes)
        private val errStream = ByteArrayInputStream(errBytes)
        private val inStream = ByteArrayOutputStream()

        override fun getOutputStream(): OutputStream = inStream
        override fun getInputStream(): InputStream = outStream
        override fun getErrorStream(): InputStream = errStream

        override fun waitFor(): Int {
            if (hangUntilDestroyed) latch.await()
            alive.set(false)
            return exit
        }

        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
            if (!hangUntilDestroyed) {
                alive.set(false)
                return true
            }
            val finished = latch.await(timeout, unit)
            if (finished) alive.set(false)
            return finished
        }

        override fun exitValue(): Int = exit
        override fun isAlive(): Boolean = alive.get()

        override fun destroy() {
            destroyCalls.incrementAndGet()
            alive.set(false)
            latch.countDown()
        }

        override fun destroyForcibly(): Process {
            destroyForciblyCalls.incrementAndGet()
            alive.set(false)
            latch.countDown()
            return this
        }
    }

    private fun writeScript(relativeUnderScripts: String, content: String = "echo ok\n"): File =
        File(scriptsDir, relativeUnderScripts).apply {
            parentFile?.mkdirs()
            writeText(content, Charsets.UTF_8)
        }

    @Test
    fun registerListRunRemoveLifecycleBumpsVersionAndKeepsScriptFile() {
        val now = AtomicLong(1_000L)
        val invocations = AtomicInteger(0)
        var capturedArgv: List<String>? = null
        var capturedCwd: File? = null
        val registry = WorkspaceScriptRegistry(
            workspaceRoot = workspace,
            processStarter = { argv, cwd, _ ->
                invocations.incrementAndGet()
                capturedArgv = argv
                capturedCwd = cwd
                FakeProcess(outBytes = "hello\n".toByteArray(Charsets.UTF_8), exit = 0)
            },
            clock = { now.incrementAndGet() }
        )

        val script = writeScript("sub/hello.sh", "echo v1\n")
        val first = registry.register(
            id = "hello_job",
            relativePath = "scripts/sub/hello.sh",
            description = "Greet user",
            argsSchema = listOf(ScriptArgSpec("target", ScriptArgType.STRING, maxLength = 32)),
            timeoutMs = 2_000L
        )
        assertEquals("success", first.getString("status"))
        assertEquals("hello_job", first.getString("id"))
        assertEquals("scripts/sub/hello.sh", first.getString("relative_path"))
        assertEquals(64, first.getString("sha256").length)
        assertEquals(1, first.getInt("version"))
        assertEquals(2_000L, first.getLong("timeout_ms"))

        // Re-registering bumps version and updates digest.
        script.writeText("echo v2\n", Charsets.UTF_8)
        val second = registry.register(
            id = "hello_job",
            relativePath = "scripts/sub/hello.sh",
            description = "Greet user v2",
            argsSchema = listOf(ScriptArgSpec("target", ScriptArgType.STRING, maxLength = 32)),
            timeoutMs = 3_000L
        )
        assertEquals(2, second.getInt("version"))
        assertFalse(first.getString("sha256") == second.getString("sha256"))

        val listed = registry.list()
        assertEquals("success", listed.getString("status"))
        assertEquals(1, listed.getInt("count"))
        val item = listed.getJSONArray("scripts").getJSONObject(0)
        assertEquals("hello_job", item.getString("id"))
        assertEquals(2, item.getInt("version"))
        assertFalse("list() must return metadata only", item.toString().contains("echo v2"))

        val runResult = registry.run("hello_job", JSONObject().put("target", "watch"))
        assertTrue(runResult.ok)
        assertEquals("completed", runResult.status)
        assertEquals(0, runResult.exitCode)
        assertEquals("hello\n", runResult.stdout)
        assertEquals("", runResult.stderr)
        assertFalse(runResult.truncated)
        assertNull(runResult.errorType)
        assertEquals(1, invocations.get())
        assertEquals(listOf(WorkspaceScriptRegistry.SHELL_BINARY, script.canonicalPath), capturedArgv)
        assertEquals(workspace.canonicalFile, capturedCwd)

        val removed = registry.remove("hello_job")
        assertEquals("success", removed.getString("status"))
        assertTrue(removed.getBoolean("removed"))
        assertTrue("remove() must not delete user script file", script.exists())
        assertEquals(0, registry.list().getInt("count"))
        assertEquals("not_found", registry.run("hello_job").errorType)
        assertEquals("not_found", registry.remove("hello_job").getString("error_type"))
        assertEquals(1, invocations.get())
    }

    @Test
    fun pathTraversalAndUnsafePathsAreRejectedOnRegisterAndRun() {
        val invocations = AtomicInteger(0)
        val registry = WorkspaceScriptRegistry(
            workspaceRoot = workspace,
            processStarter = { _, _, _ ->
                invocations.incrementAndGet()
                FakeProcess()
            }
        )
        writeScript("ok.sh", "echo ok\n")
        File(workspace, "outside_scripts.sh").writeText("echo nope\n", Charsets.UTF_8)
        File(tempParent, "evil.sh").writeText("echo evil\n", Charsets.UTF_8)

        val badPaths = listOf(
            "../evil.sh",
            "scripts/../../evil.sh",
            "scripts/../outside_scripts.sh",
            "/etc/passwd",
            "C:\\a.sh",
            "scripts/ok.sh\u0000.txt",
            "scripts/ok.sh:stream",
            "outside_scripts.sh",
            "scripts",
            "scripts/.registry.json"
        )

        for ((index, badPath) in badPaths.withIndex()) {
            val reg = registry.register(
                id = "bad_$index",
                relativePath = badPath,
                description = "bad"
            )
            assertEquals("Expected error for $badPath", "error", reg.getString("status"))
        }

        // Also tamper the manifest directly to prove run() re-validates every path.
        val valid = registry.register("safe_one", "scripts/ok.sh", "safe")
        assertEquals("success", valid.getString("status"))
        val manifestFile = File(scriptsDir, WorkspaceScriptRegistry.MANIFEST_FILE_NAME)
        val originalManifest = manifestFile.readText(Charsets.UTF_8)
        for (badPath in badPaths) {
            val tampered = JSONObject(originalManifest)
            tampered.getJSONArray("scripts").getJSONObject(0).put("relative_path", badPath)
            manifestFile.writeText(tampered.toString(), Charsets.UTF_8)
            val result = registry.run("safe_one")
            assertFalse("run() must reject tampered path $badPath", result.ok)
            assertEquals("error", result.status)
            assertNotNull(result.errorType)
        }
        assertEquals(0, invocations.get())
    }

    @Test
    fun digestMismatchFailsClosedWithoutLaunchingProcess() {
        val invocations = AtomicInteger(0)
        val registry = WorkspaceScriptRegistry(
            workspaceRoot = workspace,
            processStarter = { _, _, _ ->
                invocations.incrementAndGet()
                FakeProcess(outBytes = "must not run".toByteArray(Charsets.UTF_8))
            }
        )
        val script = writeScript("check.sh", "echo original\n")
        assertEquals("success", registry.register("check_job", "scripts/check.sh", "check").getString("status"))

        script.writeText("echo tampered\n", Charsets.UTF_8)
        val result = registry.run("check_job")
        assertFalse(result.ok)
        assertEquals("error", result.status)
        assertEquals("digest_mismatch", result.errorType)
        assertFalse(result.stdout.contains("must not run"))
        assertEquals(0, invocations.get())

        // Restore original bytes, then tamper manifest digest to non-matching hex.
        script.writeText("echo original\n", Charsets.UTF_8)
        val manifestFile = File(scriptsDir, WorkspaceScriptRegistry.MANIFEST_FILE_NAME)
        val tampered = JSONObject(manifestFile.readText(Charsets.UTF_8))
        tampered.getJSONArray("scripts").getJSONObject(0).put("sha256", "0".repeat(64))
        manifestFile.writeText(tampered.toString(), Charsets.UTF_8)

        val badDigest = registry.run("check_job")
        assertFalse(badDigest.ok)
        assertEquals("digest_mismatch", badDigest.errorType)
        assertEquals(0, invocations.get())
    }

    @Test
    fun schemaValidationRejectsBadArgumentsWithoutLaunchingProcess() {
        val invocations = AtomicInteger(0)
        var lastEnv: Map<String, String> = emptyMap()
        val registry = WorkspaceScriptRegistry(
            workspaceRoot = workspace,
            processStarter = { _, _, env ->
                invocations.incrementAndGet()
                lastEnv = env
                FakeProcess(exit = 0)
            }
        )
        writeScript("typed.sh", "echo typed\n")
        val reg = registry.register(
            id = "typed_job",
            relativePath = "scripts/typed.sh",
            description = "Typed args",
            argsSchema = listOf(
                ScriptArgSpec("name", ScriptArgType.STRING, required = true, maxLength = 5),
                ScriptArgSpec("count", ScriptArgType.INT, required = true, minValue = 1, maxValue = 10),
                ScriptArgSpec("dryRun", ScriptArgType.BOOLEAN, required = false)
            )
        )
        assertEquals("success", reg.getString("status"))

        val invalidCases = listOf(
            JSONObject().put("name", "ok").put("count", 5).put("extra", "nope") to "unknown_arg",
            JSONObject().put("name", "ok") to "missing_arg",
            JSONObject().put("name", 123).put("count", 5) to "invalid_arg_type",
            JSONObject().put("name", "ok").put("count", "5") to "invalid_arg_type",
            JSONObject().put("name", "ok").put("count", 5.5) to "invalid_arg_type",
            JSONObject().put("name", "ok").put("count", 5).put("dryRun", 1) to "invalid_arg_type",
            JSONObject().put("name", "ok").put("count", 5).put("dryRun", JSONObject.NULL) to "invalid_arg_type",
            JSONObject().put("name", "abcdef").put("count", 5) to "arg_too_long",
            JSONObject().put("name", "a\u0000b").put("count", 5) to "invalid_arg_value",
            JSONObject().put("name", "ok").put("count", 0) to "arg_out_of_range",
            JSONObject().put("name", "ok").put("count", 11) to "arg_out_of_range"
        )
        for ((args, expectedError) in invalidCases) {
            val result = registry.run("typed_job", args)
            assertFalse("Expected rejection for $args", result.ok)
            assertEquals("Wrong error for $args", expectedError, result.errorType)
        }
        assertEquals(0, invocations.get())

        // Valid call omitting optional arg succeeds; boundary values pass.
        val valid = registry.run("typed_job", JSONObject().put("name", "12345").put("count", 10))
        assertTrue(valid.ok)
        assertEquals(1, invocations.get())
        assertEquals("12345", lastEnv["KRONO_ARG_name"])
        assertEquals("10", lastEnv["KRONO_ARG_count"])
        assertFalse(lastEnv.containsKey("KRONO_ARG_dryRun"))
    }

    @Test
    fun environmentContainsOnlyAllowlistAndValidatedArgsAndNeverLeaksSecrets() {
        var capturedEnv: Map<String, String> = emptyMap()
        val registry = WorkspaceScriptRegistry(
            workspaceRoot = workspace,
            processStarter = { _, _, env ->
                capturedEnv = env
                FakeProcess(exit = 0)
            },
            baseEnvProvider = {
                mapOf(
                    "PATH" to "/system/bin",
                    "TMPDIR" to "/data/local/tmp",
                    "LANG" to "C.UTF-8",
                    "LC_ALL" to "C.UTF-8",
                    "OPENAI_API_KEY" to "sk-openai-secret",
                    "ANTHROPIC_API_KEY" to "sk-anthropic-secret",
                    "ROOT_TOKEN" to "root-secret",
                    "HTTP_PROXY" to "http://user:pass@proxy",
                    "ANDROID_DATA" to "/data",
                    "HOME" to "/data/user/0"
                )
            }
        )
        writeScript("env_check.sh", "echo env\n")
        assertEquals(
            "success",
            registry.register(
                id = "env_job",
                relativePath = "scripts/env_check.sh",
                description = "Env check",
                argsSchema = listOf(
                    ScriptArgSpec("label", ScriptArgType.STRING, maxLength = 16),
                    ScriptArgSpec("verbose", ScriptArgType.BOOLEAN)
                )
            ).getString("status")
        )

        val result = registry.run(
            "env_job",
            JSONObject().put("label", "watch").put("verbose", true)
        )
        assertTrue(result.ok)
        assertEquals(
            setOf("PATH", "TMPDIR", "LANG", "LC_ALL", "KRONO_ARG_label", "KRONO_ARG_verbose"),
            capturedEnv.keys
        )
        assertEquals("/system/bin", capturedEnv["PATH"])
        assertEquals("watch", capturedEnv["KRONO_ARG_label"])
        assertEquals("true", capturedEnv["KRONO_ARG_verbose"])
        assertFalse(capturedEnv.containsKey("OPENAI_API_KEY"))
        assertFalse(capturedEnv.containsKey("ANTHROPIC_API_KEY"))
        assertFalse(capturedEnv.containsKey("ROOT_TOKEN"))
        assertFalse(capturedEnv.containsKey("HTTP_PROXY"))
        assertFalse(capturedEnv.containsKey("ANDROID_DATA"))
        assertFalse(capturedEnv.containsKey("HOME"))
    }

    @Test
    fun outputIsIndependentlyCappedAtSixteenKilobytesWithTruncationFlag() {
        val overOut = ByteArray(WorkspaceScriptRegistry.MAX_OUTPUT_BYTES + 2048) { 'A'.code.toByte() }
        val overErr = ByteArray(WorkspaceScriptRegistry.MAX_OUTPUT_BYTES + 1024) { 'E'.code.toByte() }
        val exactOut = ByteArray(WorkspaceScriptRegistry.MAX_OUTPUT_BYTES) { 'Z'.code.toByte() }
        val call = AtomicInteger(0)
        val registry = WorkspaceScriptRegistry(
            workspaceRoot = workspace,
            processStarter = { _, _, _ ->
                if (call.incrementAndGet() == 1) {
                    FakeProcess(outBytes = overOut, errBytes = overErr, exit = 0)
                } else {
                    FakeProcess(outBytes = exactOut, errBytes = ByteArray(0), exit = 0)
                }
            }
        )
        writeScript("noisy.sh", "echo noisy\n")
        assertEquals("success", registry.register("noisy_job", "scripts/noisy.sh", "noisy").getString("status"))

        val truncated = registry.run("noisy_job")
        assertTrue(truncated.ok)
        assertTrue(truncated.truncated)
        assertEquals(WorkspaceScriptRegistry.MAX_OUTPUT_BYTES, truncated.stdout.toByteArray(Charsets.UTF_8).size)
        assertEquals(WorkspaceScriptRegistry.MAX_OUTPUT_BYTES, truncated.stderr.toByteArray(Charsets.UTF_8).size)

        val exact = registry.run("noisy_job")
        assertTrue(exact.ok)
        assertFalse(exact.truncated)
        assertEquals(WorkspaceScriptRegistry.MAX_OUTPUT_BYTES, exact.stdout.toByteArray(Charsets.UTF_8).size)
        assertEquals("", exact.stderr)
    }

    @Test
    fun timeoutCallsDestroyForciblyAndReturnsTimedOutStatus() {
        val hung = FakeProcess(hangUntilDestroyed = true)
        val registry = WorkspaceScriptRegistry(
            workspaceRoot = workspace,
            processStarter = { _, _, _ -> hung }
        )
        writeScript("hang.sh", "sleep 60\n")
        assertEquals(
            "success",
            registry.register("hang_job", "scripts/hang.sh", "hang", timeoutMs = 500L).getString("status")
        )

        val result = registry.run("hang_job")
        assertFalse(result.ok)
        assertEquals("timed_out", result.status)
        assertEquals("timeout", result.errorType)
        assertNull(result.exitCode)
        assertTrue("destroyForcibly must be invoked on timeout", hung.destroyForciblyCalls.get() >= 1)
    }

    @Test
    fun symlinkEscapeOutsideScriptsDirectoryIsRejectedOnRegisterAndRun() {
        val outsideSecret = File(tempParent, "secret.sh").apply { writeText("echo secret\n", Charsets.UTF_8) }
        val link = File(scriptsDir, "escape.sh")
        try {
            Files.createSymbolicLink(link.toPath(), outsideSecret.toPath())
        } catch (failure: Exception) {
            Assume.assumeNoException("Host does not permit symbolic links in this test environment", failure)
        }

        val invocations = AtomicInteger(0)
        val registry = WorkspaceScriptRegistry(
            workspaceRoot = workspace,
            processStarter = { _, _, _ ->
                invocations.incrementAndGet()
                FakeProcess(outBytes = "leaked".toByteArray(Charsets.UTF_8))
            }
        )

        val reg = registry.register("symlink_job", "scripts/escape.sh", "escape")
        assertEquals("error", reg.getString("status"))
        assertEquals("path_outside_workspace", reg.getString("error_type"))

        // Also test when a previously valid script path is swapped for an escaping symlink before run().
        val swapped = writeScript("swapped.sh", "echo safe\n")
        assertEquals("success", registry.register("swap_job", "scripts/swapped.sh", "swap").getString("status"))
        assertTrue(swapped.delete())
        Files.createSymbolicLink(swapped.toPath(), outsideSecret.toPath())

        val runRes = registry.run("swap_job")
        assertFalse(runRes.ok)
        assertEquals("path_outside_workspace", runRes.errorType)
        assertEquals(0, invocations.get())
    }

    @Test
    fun registrationValidatesIdTimeoutSchemaSizeAndMaxScriptCount() {
        val registry = WorkspaceScriptRegistry(workspaceRoot = workspace)
        val script = writeScript("valid.sh", "echo hi\n")

        assertEquals("invalid_id", registry.register("BadId", "scripts/valid.sh", "x").getString("error_type"))
        assertEquals("invalid_id", registry.register("a", "scripts/valid.sh", "x").getString("error_type"))
        assertEquals("invalid_timeout", registry.register("ok_id", "scripts/valid.sh", "x", timeoutMs = 499L).getString("error_type"))
        assertEquals("invalid_timeout", registry.register("ok_id", "scripts/valid.sh", "x", timeoutMs = 30_001L).getString("error_type"))
        assertEquals(
            "invalid_arg_name",
            registry.register(
                "ok_id",
                "scripts/valid.sh",
                "x",
                argsSchema = listOf(ScriptArgSpec("1bad", ScriptArgType.STRING))
            ).getString("error_type")
        )
        assertEquals(
            "duplicate_arg_name",
            registry.register(
                "ok_id",
                "scripts/valid.sh",
                "x",
                argsSchema = listOf(
                    ScriptArgSpec("dup", ScriptArgType.STRING),
                    ScriptArgSpec("DUP", ScriptArgType.STRING)
                )
            ).getString("error_type")
        )

        val oversized = writeScript("big.sh", "a".repeat(WorkspaceScriptRegistry.MAX_SCRIPT_BYTES + 1))
        assertTrue(oversized.exists())
        assertEquals("script_too_large", registry.register("big_job", "scripts/big.sh", "big").getString("error_type"))

        for (i in 0 until WorkspaceScriptRegistry.MAX_SCRIPTS) {
            val id = "s_${i.toString().padStart(2, '0')}"
            assertEquals("success", registry.register(id, "scripts/valid.sh", "s$i").getString("status"))
        }
        assertEquals(
            "registry_limit_reached",
            registry.register("s_overflow", "scripts/valid.sh", "overflow").getString("error_type")
        )
        // Updating an existing entry still succeeds at the cap.
        assertEquals(
            "success",
            registry.register("s_00", "scripts/valid.sh", "updated").getString("status")
        )
        assertTrue(script.exists())
    }
}
