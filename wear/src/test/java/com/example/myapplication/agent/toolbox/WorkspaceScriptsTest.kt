package com.example.myapplication.agent.toolbox

import org.json.JSONArray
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
import java.security.MessageDigest
import java.util.Base64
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

    private fun sha256Of(text: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    @Test
    fun versionHistoryArchivesChangesCapsPerScriptAndRollsBackSafely() {
        val now = AtomicLong(2_000L)
        val registry = WorkspaceScriptRegistry(
            workspaceRoot = workspace,
            processStarter = { _, _, _ ->
                FakeProcess(outBytes = "ran\n".toByteArray(Charsets.UTF_8), exit = 0)
            },
            clock = { now.incrementAndGet() }
        )

        val script = writeScript("rev.sh", "echo v1\n")
        val v1 = registry.register(
            id = "rev_job",
            relativePath = "scripts/rev.sh",
            description = "version 1",
            argsSchema = listOf(ScriptArgSpec("name", ScriptArgType.STRING, maxLength = 16)),
            timeoutMs = 2_000L,
            tags = listOf("ops")
        )
        assertEquals(1, v1.getInt("version"))
        val emptyHistory = registry.history("rev_job")
        assertEquals("success", emptyHistory.getString("status"))
        assertEquals(1, emptyHistory.getInt("current_version"))
        assertEquals(0, emptyHistory.getInt("count"))

        // Update content -> archives v1.
        script.writeText("echo v2\n", Charsets.UTF_8)
        val v2 = registry.register(
            id = "rev_job",
            relativePath = "scripts/rev.sh",
            description = "version 2",
            argsSchema = listOf(ScriptArgSpec("name", ScriptArgType.STRING, maxLength = 32)),
            timeoutMs = 4_000L,
            tags = listOf("ops", "daily")
        )
        assertEquals(2, v2.getInt("version"))

        // Re-registering identical content/schema/metadata does NOT add a duplicate archived revision.
        val v3Unchanged = registry.register(
            id = "rev_job",
            relativePath = "scripts/rev.sh",
            description = "version 2",
            argsSchema = listOf(ScriptArgSpec("name", ScriptArgType.STRING, maxLength = 32)),
            timeoutMs = 4_000L,
            tags = listOf("ops", "daily")
        )
        assertEquals(3, v3Unchanged.getInt("version"))
        val afterUnchanged = registry.history("rev_job")
        assertEquals(1, afterUnchanged.getInt("count"))
        assertEquals(1, afterUnchanged.getJSONArray("revisions").getJSONObject(0).getInt("version"))
        assertFalse("history() must not expose script body", afterUnchanged.toString().contains("echo v1"))

        // Change content -> archives v3.
        script.writeText("echo v4\n", Charsets.UTF_8)
        assertEquals(4, registry.register("rev_job", "scripts/rev.sh", "version 4").getInt("version"))

        val beforeRollback = registry.history("rev_job")
        assertEquals(2, beforeRollback.getInt("count"))
        assertEquals(3, beforeRollback.getJSONArray("revisions").getJSONObject(0).getInt("version"))
        assertEquals(1, beforeRollback.getJSONArray("revisions").getJSONObject(1).getInt("version"))

        // Rollback to v1 restores file bytes, schema, timeout, tags and records a new version (5).
        val rolled = registry.rollback("rev_job", 1)
        assertEquals("success", rolled.getString("status"))
        assertEquals(4, rolled.getInt("rolled_back_from_version"))
        assertEquals(1, rolled.getInt("restored_from_version"))
        assertEquals(5, rolled.getInt("version"))
        assertEquals("echo v1\n", script.readText(Charsets.UTF_8))
        assertEquals(v1.getString("sha256"), rolled.getString("sha256"))
        assertEquals(2_000L, rolled.getLong("timeout_ms"))
        assertEquals(listOf("ops"), rolled.getJSONArray("tags").let { arr -> List(arr.length()) { arr.getString(it) } })
        assertTrue(registry.run("rev_job", JSONObject().put("name", "watch")).ok)

        val afterRollback = registry.history("rev_job")
        assertEquals(5, afterRollback.getInt("current_version"))
        assertEquals(3, afterRollback.getInt("count"))
        assertEquals(4, afterRollback.getJSONArray("revisions").getJSONObject(0).getInt("version"))

        // Overflow per-script cap (MAX_REVISIONS_PER_SCRIPT = 5).
        for (i in 6..10) {
            script.writeText("echo v$i\n", Charsets.UTF_8)
            registry.register("rev_job", "scripts/rev.sh", "version $i")
        }
        val capped = registry.history("rev_job")
        assertEquals(WorkspaceScriptRegistry.MAX_REVISIONS_PER_SCRIPT, capped.getInt("count"))
        assertEquals("revision_not_found", registry.rollback("rev_job", 1).getString("error_type"))
        assertEquals("revision_not_found", registry.rollback("rev_job", 0).getString("error_type"))
        assertEquals("not_found", registry.history("missing_job").getString("error_type"))
        assertEquals("not_found", registry.history("BadId").getString("error_type"))
        assertEquals("not_found", registry.rollback("missing_job", 1).getString("error_type"))
    }

    @Test
    fun rollbackRejectsTamperedRevisionSnapshotDigestWithoutMutatingScript() {
        val registry = WorkspaceScriptRegistry(workspaceRoot = workspace)
        val script = writeScript("tamper_rev.sh", "echo original-v1\n")
        assertEquals("success", registry.register("rev_sec", "scripts/tamper_rev.sh", "v1").getString("status"))
        script.writeText("echo current-v2\n", Charsets.UTF_8)
        assertEquals("success", registry.register("rev_sec", "scripts/tamper_rev.sh", "v2").getString("status"))

        val snapshot = File(scriptsDir, "${WorkspaceScriptRegistry.HISTORY_DIR_NAME}/rev_sec/rev_1.blob")
        assertTrue(snapshot.isFile)
        snapshot.writeText("echo evil-tampered\n", Charsets.UTF_8)

        val rejected = registry.rollback("rev_sec", 1)
        assertEquals("error", rejected.getString("status"))
        assertEquals("digest_mismatch", rejected.getString("error_type"))
        assertEquals("echo current-v2\n", script.readText(Charsets.UTF_8))
        assertEquals(2, registry.history("rev_sec").getInt("current_version"))
    }

    @Test
    fun globalRevisionCapEvictsOldestArchivedRevisions() {
        val now = AtomicLong(10_000L)
        val registry = WorkspaceScriptRegistry(
            workspaceRoot = workspace,
            clock = { now.incrementAndGet() }
        )
        val script = writeScript("cap.sh", "echo 0\n")
        val scriptCount = 14 // 14 * 5 = 70 > MAX_TOTAL_REVISIONS (64)
        for (s in 0 until scriptCount) {
            val id = "cap_${s.toString().padStart(2, '0')}"
            script.writeText("echo ${s}_0\n", Charsets.UTF_8)
            assertEquals("success", registry.register(id, "scripts/cap.sh", "base").getString("status"))
            for (r in 1..WorkspaceScriptRegistry.MAX_REVISIONS_PER_SCRIPT) {
                script.writeText("echo ${s}_$r\n", Charsets.UTF_8)
                assertEquals("success", registry.register(id, "scripts/cap.sh", "rev $r").getString("status"))
            }
        }
        var totalArchived = 0
        for (s in 0 until scriptCount) {
            val id = "cap_${s.toString().padStart(2, '0')}"
            val h = registry.history(id)
            assertEquals("success", h.getString("status"))
            totalArchived += h.getInt("count")
        }
        assertTrue(
            "Expected total archived revisions <= ${WorkspaceScriptRegistry.MAX_TOTAL_REVISIONS}, got $totalArchived",
            totalArchived <= WorkspaceScriptRegistry.MAX_TOTAL_REVISIONS
        )
        assertEquals(WorkspaceScriptRegistry.MAX_TOTAL_REVISIONS, totalArchived)
    }

    @Test
    fun validateArgsReportsAllIssuesWithoutSpawningProcessOrReadingEnv() {
        val processCalls = AtomicInteger(0)
        val envReads = AtomicInteger(0)
        val registry = WorkspaceScriptRegistry(
            workspaceRoot = workspace,
            processStarter = { _, _, _ ->
                processCalls.incrementAndGet()
                throw AssertionError("validateArgs must not spawn a process")
            },
            baseEnvProvider = {
                envReads.incrementAndGet()
                throw AssertionError("validateArgs must not read base environment secrets")
            }
        )
        val script = writeScript("val.sh", "echo ok\n")
        assertEquals(
            "success",
            registry.register(
                id = "val_job",
                relativePath = "scripts/val.sh",
                description = "Validate args",
                argsSchema = listOf(
                    ScriptArgSpec("label", ScriptArgType.STRING, required = true, maxLength = 32),
                    ScriptArgSpec("count", ScriptArgType.INT, required = true, minValue = 1, maxValue = 10),
                    ScriptArgSpec("flag", ScriptArgType.BOOLEAN, required = false),
                    ScriptArgSpec("note", ScriptArgType.STRING, required = false, maxLength = 5)
                )
            ).getString("status")
        )

        val valid = registry.validateArgs(
            "val_job",
            JSONObject().put("label", "watch").put("count", 5).put("flag", true)
        )
        assertTrue(valid.valid)
        assertTrue(valid.missingRequired.isEmpty())
        assertTrue(valid.unknownArgs.isEmpty())
        assertTrue(valid.typeErrors.isEmpty())
        assertEquals(listOf("KRONO_ARG_label", "KRONO_ARG_count", "KRONO_ARG_flag"), valid.resolvedEnvKeys)
        assertTrue(valid.warnings.isEmpty())

        val invalid = registry.validateArgs(
            "val_job",
            JSONObject()
                .put("count", 99)
                .put("flag", "yes")
                .put("note", "toolong")
                .put("extra_b", 1)
                .put("extra_a", 2)
        )
        assertFalse(invalid.valid)
        assertEquals(listOf("label"), invalid.missingRequired)
        assertEquals(listOf("extra_a", "extra_b"), invalid.unknownArgs)
        assertEquals(3, invalid.typeErrors.size)
        assertTrue(invalid.resolvedEnvKeys.isEmpty())

        // Secret-looking argument produces a warning without echoing the secret value.
        val secretArg = registry.validateArgs(
            "val_job",
            JSONObject().put("label", "sk-supersecret12345").put("count", 1)
        )
        assertTrue(secretArg.valid)
        assertEquals(1, secretArg.warnings.size)
        assertFalse(secretArg.warnings.joinToString("\n").contains("supersecret12345"))

        val missing = registry.validateArgs("no_such_job")
        assertFalse(missing.valid)
        assertTrue(missing.warnings.any { it.contains("not_found") })

        // Tampered script file produces warning without failing schema check or spawning process.
        script.writeText("echo modified\n", Charsets.UTF_8)
        val tampered = registry.validateArgs(
            "val_job",
            JSONObject().put("label", "ok").put("count", 2)
        )
        assertTrue(tampered.valid)
        assertTrue(tampered.warnings.any { it.contains("digest_mismatch") })

        assertEquals(0, processCalls.get())
        assertEquals(0, envReads.get())
    }

    @Test
    fun tagsAreSanitizedCappedAndListFiltersWithEnrichedRunStats() {
        val now = AtomicLong(5_000L)
        val nextExit = AtomicInteger(0)
        val hangNext = AtomicBoolean(false)
        val registry = WorkspaceScriptRegistry(
            workspaceRoot = workspace,
            processStarter = { _, _, _ ->
                if (hangNext.get()) FakeProcess(hangUntilDestroyed = true)
                else FakeProcess(outBytes = "out\n".toByteArray(Charsets.UTF_8), exit = nextExit.get())
            },
            clock = { now.incrementAndGet() }
        )
        val opsScript = writeScript("ops.sh", "echo ops\n")
        writeScript("diag.sh", "echo diag\n")
        val regOps = registry.register(
            id = "ops_job",
            relativePath = "scripts/ops.sh",
            description = "Watch health check",
            timeoutMs = 500L,
            tags = listOf(
                "  Ops ",
                "health check",
                "OPS",
                "bad@tag!",
                "",
                "a".repeat(40),
                "tag4",
                "tag5",
                "tag6",
                "tag7_dropped"
            )
        )
        assertEquals("success", regOps.getString("status"))
        val expectedTags = listOf("ops", "health-check", "badtag", "a".repeat(WorkspaceScriptRegistry.MAX_TAG_LENGTH), "tag4", "tag5")
        val storedTags = regOps.getJSONArray("tags").let { arr -> List(arr.length()) { arr.getString(it) } }
        assertEquals(expectedTags, storedTags)
        assertEquals(WorkspaceScriptRegistry.MAX_TAGS_PER_SCRIPT, storedTags.size)

        assertEquals(
            "success",
            registry.register(
                id = "diag_job",
                relativePath = "scripts/diag.sh",
                description = "Battery stats",
                tags = listOf("diag", "battery")
            ).getString("status")
        )

        // Filter tests.
        assertEquals(1, registry.list(tag = "ops").getInt("count"))
        assertEquals(1, registry.list(tag = "OPS").getInt("count"))
        assertEquals(0, registry.list(tag = "!!!").getInt("count"))
        assertEquals(1, registry.list(query = "battery").getInt("count"))
        assertEquals(1, registry.list(query = "health-check").getInt("count"))
        assertEquals(1, registry.list(tag = "ops", query = "watch").getInt("count"))
        assertEquals(0, registry.list(tag = "ops", query = "battery").getInt("count"))

        // Initial run stats are zero/null.
        val initialEntry = registry.list(tag = "ops").getJSONArray("scripts").getJSONObject(0)
        assertEquals(0L, initialEntry.getLong("run_count"))
        assertEquals(0L, initialEntry.getLong("fail_count"))
        assertTrue(initialEntry.isNull("last_run_at_ms"))
        assertTrue(initialEntry.isNull("last_exit_code"))

        // Run 1: success (exit 0).
        assertTrue(registry.run("ops_job").ok)
        val afterOk = registry.list(tag = "ops").getJSONArray("scripts").getJSONObject(0)
        assertEquals(1L, afterOk.getLong("run_count"))
        assertEquals(0L, afterOk.getLong("fail_count"))
        assertFalse(afterOk.isNull("last_run_at_ms"))
        assertEquals(0, afterOk.getInt("last_exit_code"))

        // Run 2: failure (exit 2).
        nextExit.set(2)
        assertFalse(registry.run("ops_job").ok)
        val afterFail = registry.list(tag = "ops").getJSONArray("scripts").getJSONObject(0)
        assertEquals(2L, afterFail.getLong("run_count"))
        assertEquals(1L, afterFail.getLong("fail_count"))
        assertEquals(2, afterFail.getInt("last_exit_code"))

        // Run 3: timeout (exitCode = null).
        hangNext.set(true)
        assertEquals("timed_out", registry.run("ops_job").status)
        val afterTimeout = registry.list(tag = "ops").getJSONArray("scripts").getJSONObject(0)
        assertEquals(3L, afterTimeout.getLong("run_count"))
        assertEquals(2L, afterTimeout.getLong("fail_count"))
        assertTrue(afterTimeout.isNull("last_exit_code"))

        // Pre-flight digest mismatch must NOT increment run_count/fail_count.
        opsScript.writeText("echo tampered\n", Charsets.UTF_8)
        assertEquals("digest_mismatch", registry.run("ops_job").errorType)
        val afterPreflight = registry.list(tag = "ops").getJSONArray("scripts").getJSONObject(0)
        assertEquals(3L, afterPreflight.getLong("run_count"))
        assertEquals(2L, afterPreflight.getLong("fail_count"))
    }

    @Test
    fun outputDiffComputesLineChangesScrubsSecretsAndCapsSnippet() {
        val outputs = mutableListOf<String>()
        val call = AtomicInteger(0)
        val registry = WorkspaceScriptRegistry(
            workspaceRoot = workspace,
            processStarter = { _, _, _ ->
                val text = outputs[call.getAndIncrement()]
                FakeProcess(outBytes = text.toByteArray(Charsets.UTF_8), exit = 0)
            }
        )
        writeScript("diff.sh", "echo diff\n")
        assertEquals("success", registry.register("diff_job", "scripts/diff.sh", "diff").getString("status"))

        val secret1 = "eyJhbGci.token.value"
        val secret2 = "sk-proj-secret12345678"
        val secret3 = "my_secret_key_99"
        val secret4 = "new_secret_tok"
        val secret5 = "sk-new-secret999"

        // Run 1: baseline with secrets.
        outputs += "line1\nAuthorization: Bearer $secret1\n$secret2\napi_key=$secret3\n"
        val r1 = registry.run("diff_job")
        assertTrue(r1.ok)
        assertNotNull(r1.diff)
        assertFalse(r1.diff!!.hasPrevious)

        // Run 2: identical output.
        outputs += outputs[0]
        val r2 = registry.run("diff_job")
        assertTrue(r2.diff!!.hasPrevious)
        assertTrue(r2.diff!!.unchanged)
        assertEquals(0, r2.diff!!.addedLines)
        assertEquals(0, r2.diff!!.removedLines)

        // Run 3: line changes with fresh secrets (sk-[REDACTED] matches Run 1 after scrubbing).
        outputs += "line1\nadded_line\nBearer $secret4\n$secret5\n"
        val r3 = registry.run("diff_job")
        assertTrue(r3.diff!!.hasPrevious)
        assertFalse(r3.diff!!.unchanged)
        assertEquals(2, r3.diff!!.addedLines)
        assertEquals(2, r3.diff!!.removedLines)
        val persistedText = File(scriptsDir, "${WorkspaceScriptRegistry.RUNS_DIR_NAME}/diff_job.json").readText(Charsets.UTF_8)
        val historyJson = registry.runHistory("diff_job").toString()
        for (secret in listOf(secret1, secret2, secret3, secret4, secret5)) {
            assertFalse("diff summary leaked secret", r3.diff!!.changedSummary.contains(secret))
            assertFalse("persisted run state leaked secret", persistedText.contains(secret))
            assertFalse("runHistory leaked secret", historyJson.contains(secret))
        }

        // Run 4 & 5: >4 KiB output changing only after byte 4096.
        val prefix4k = "a".repeat(WorkspaceScriptRegistry.MAX_STORED_STDOUT_BYTES)
        outputs += prefix4k + "tail-one"
        outputs += prefix4k + "tail-two"
        registry.run("diff_job")
        val tailChanged = registry.run("diff_job")
        assertFalse(tailChanged.diff!!.unchanged)
        assertTrue(tailChanged.diff!!.truncated)
        val stateJson = JSONObject(
            File(scriptsDir, "${WorkspaceScriptRegistry.RUNS_DIR_NAME}/diff_job.json").readText(Charsets.UTF_8)
        )
        assertTrue(
            stateJson.getString("last_stdout_snippet").toByteArray(Charsets.UTF_8).size <=
                WorkspaceScriptRegistry.MAX_STORED_STDOUT_BYTES
        )

        // Run 6 & 7: many changed lines -> summary truncated cleanly within char cap.
        outputs += (1..25).joinToString("\n") { "old_line_$it" } + "\n"
        outputs += (1..25).joinToString("\n") { "new_line_$it" } + "\n"
        registry.run("diff_job")
        val manyDiff = registry.run("diff_job")
        assertEquals(25, manyDiff.diff!!.addedLines)
        assertEquals(25, manyDiff.diff!!.removedLines)
        assertTrue(manyDiff.diff!!.truncated)
        assertTrue(manyDiff.diff!!.changedSummary.length <= WorkspaceScriptRegistry.MAX_DIFF_SUMMARY_CHARS)

        // Run 8: UTF-8 multibyte text crossing 4 KiB boundary produces no replacement char U+FFFD.
        outputs += "中".repeat(2000)
        registry.run("diff_job")
        val utf8Snippet = JSONObject(
            File(scriptsDir, "${WorkspaceScriptRegistry.RUNS_DIR_NAME}/diff_job.json").readText(Charsets.UTF_8)
        ).getString("last_stdout_snippet")
        assertFalse(utf8Snippet.contains('\uFFFD'))
        assertTrue(utf8Snippet.toByteArray(Charsets.UTF_8).size <= WorkspaceScriptRegistry.MAX_STORED_STDOUT_BYTES)
    }

    @Test
    fun bundleExportIsDeterministicAndSupportsSubsetAndMetadataOnly() {
        val now = AtomicLong(100_000L)
        val registry = WorkspaceScriptRegistry(
            workspaceRoot = workspace,
            clock = { now.addAndGet(5_000L) }
        )
        val aScript = writeScript("a.sh", "echo alpha\n")
        writeScript("b.sh", "echo beta\n")
        assertEquals("success", registry.register("b_job", "scripts/b.sh", "beta", tags = listOf("ops")).getString("status"))
        assertEquals("success", registry.register("a_job", "scripts/a.sh", "alpha", tags = listOf("core")).getString("status"))

        val export1 = registry.exportBundle()
        val export2 = registry.exportBundle()
        assertEquals("success", export1.getString("status"))
        assertEquals(WorkspaceScriptRegistry.BUNDLE_VERSION, export1.getInt("bundle_version"))
        assertEquals(2, export1.getInt("count"))
        assertEquals(export1.getString("bundle_digest"), export2.getString("bundle_digest"))
        assertEquals("a_job", export1.getJSONArray("scripts").getJSONObject(0).getString("id"))
        assertEquals("b_job", export1.getJSONArray("scripts").getJSONObject(1).getString("id"))
        val decoded = Base64.getDecoder().decode(export1.getJSONArray("scripts").getJSONObject(0).getString("body_base64"))
        assertEquals("echo alpha\n", decoded.toString(Charsets.UTF_8))

        val subset = registry.exportBundle(scriptIds = listOf("b_job"))
        assertEquals(1, subset.getInt("count"))
        assertEquals("b_job", subset.getJSONArray("scripts").getJSONObject(0).getString("id"))

        val missing = registry.exportBundle(scriptIds = listOf("does_not_exist"))
        assertEquals("not_found", missing.getString("error_type"))

        val metaOnly = registry.exportBundle(includeBody = false)
        assertFalse(metaOnly.getBoolean("include_body"))
        assertFalse(metaOnly.getJSONArray("scripts").getJSONObject(0).has("body_base64"))
        assertEquals(sha256Of("echo alpha\n"), metaOnly.getJSONArray("scripts").getJSONObject(0).getString("sha256"))

        // Tampered file fails closed when includeBody = true.
        aScript.writeText("echo tampered\n", Charsets.UTF_8)
        assertEquals("digest_mismatch", registry.exportBundle(includeBody = true).getString("error_type"))
    }

    @Test
    fun bundleImportDryRunDoesNotMutateAndReportsAllConflictStatuses() {
        val sourceWs = File(tempParent, "source_ws").apply { mkdirs() }
        val sourceScripts = File(sourceWs, WorkspaceScriptRegistry.SCRIPTS_DIR_NAME).apply { mkdirs() }
        val source = WorkspaceScriptRegistry(workspaceRoot = sourceWs)
        File(sourceScripts, "new.sh").writeText("echo new\n", Charsets.UTF_8)
        File(sourceScripts, "same.sh").writeText("echo same\n", Charsets.UTF_8)
        File(sourceScripts, "diff.sh").writeText("echo diff-new\n", Charsets.UTF_8)
        File(sourceScripts, "bad.sh").writeText("echo good-orig\n", Charsets.UTF_8)
        source.register("new_job", "scripts/new.sh", "new script", tags = listOf("ops"))
        source.register("same_job", "scripts/same.sh", "same script")
        source.register("diff_job", "scripts/diff.sh", "diff new", timeoutMs = 6_000L)
        source.register("bad_job", "scripts/bad.sh", "bad script")
        val exported = source.exportBundle()

        // Tamper bad_job body inside bundle.
        val scriptsArr = exported.getJSONArray("scripts")
        for (i in 0 until scriptsArr.length()) {
            val item = scriptsArr.getJSONObject(i)
            if (item.getString("id") == "bad_job") {
                item.put("body_base64", Base64.getEncoder().encodeToString("echo tampered\n".toByteArray(Charsets.UTF_8)))
            }
        }

        // Dry run on brand-new workspace without scripts/ dir must not create anything.
        val emptyWs = File(tempParent, "empty_ws").apply { mkdirs() }
        val emptyRegistry = WorkspaceScriptRegistry(workspaceRoot = emptyWs)
        val emptyDryRun = emptyRegistry.importBundle(exported, dryRun = true)
        assertEquals("success", emptyDryRun.getString("status"))
        assertTrue(emptyDryRun.getBoolean("dry_run"))
        assertFalse(emptyDryRun.getBoolean("applied"))
        assertFalse(emptyDryRun.getBoolean("bundle_digest_valid"))
        assertFalse(File(emptyWs, WorkspaceScriptRegistry.SCRIPTS_DIR_NAME).exists())

        // Prepare target workspace with same_job (identical) and diff_job (different content).
        writeScript("same.sh", "echo same\n")
        val targetDiff = writeScript("diff.sh", "echo diff-old\n")
        val target = WorkspaceScriptRegistry(workspaceRoot = workspace)
        target.register("same_job", "scripts/same.sh", "same script")
        target.register("diff_job", "scripts/diff.sh", "diff old", timeoutMs = 2_000L)

        val dryReport = target.importBundle(exported, dryRun = true)
        assertEquals("success", dryReport.getString("status"))
        val summary = dryReport.getJSONObject("summary")
        assertEquals(1, summary.getInt("new"))
        assertEquals(1, summary.getInt("identical"))
        assertEquals(1, summary.getInt("conflict_diff"))
        assertEquals(1, summary.getInt("invalid_digest"))
        assertFalse(File(scriptsDir, "new.sh").exists())
        assertEquals("echo diff-old\n", targetDiff.readText(Charsets.UTF_8))
        assertEquals(2, target.list().getInt("count"))

        // With mismatched top-level bundle_digest, dryRun = false fails closed with zero mutations.
        val failedApply = target.importBundle(exported, dryRun = false)
        assertEquals("error", failedApply.getString("status"))
        assertEquals("invalid_bundle_digest", failedApply.getString("error_type"))
        assertFalse(File(scriptsDir, "new.sh").exists())
        assertEquals("echo diff-old\n", targetDiff.readText(Charsets.UTF_8))

        // Without top-level bundle_digest, valid entries apply and INVALID_DIGEST is skipped.
        val handBundle = JSONObject(exported.toString()).apply { remove("bundle_digest") }
        val applied = target.importBundle(handBundle, dryRun = false)
        assertEquals("success", applied.getString("status"))
        assertEquals(2, applied.getInt("applied_count"))
        assertTrue(File(scriptsDir, "new.sh").isFile)
        assertEquals("echo diff-new\n", targetDiff.readText(Charsets.UTF_8))
        assertFalse(File(scriptsDir, "bad.sh").exists())
        assertEquals(3, target.list().getInt("count"))
        // Rollback of imported CONFLICT_DIFF works because prior version was archived!
        val rollbackDiff = target.rollback("diff_job", 1)
        assertEquals("success", rollbackDiff.getString("status"))
        assertEquals("echo diff-old\n", targetDiff.readText(Charsets.UTF_8))

        // Metadata-only bundle checks local script digest.
        val metaBundle = source.exportBundle(scriptIds = listOf("same_job", "new_job"), includeBody = false)
        val metaDry = target.importBundle(metaBundle, dryRun = true)
        val metaSummary = metaDry.getJSONObject("summary")
        assertEquals(2, metaSummary.getInt("identical"))
        File(scriptsDir, "new.sh").writeText("echo changed-local\n", Charsets.UTF_8)
        val metaMismatch = target.importBundle(metaBundle, dryRun = true)
        assertEquals(1, metaMismatch.getJSONObject("summary").getInt("invalid_digest"))

        // Bundle exceeding MAX_SCRIPTS is rejected.
        val tooMany = JSONArray()
        for (i in 0..WorkspaceScriptRegistry.MAX_SCRIPTS) {
            tooMany.put(
                JSONObject()
                    .put("id", "x_$i")
                    .put("relative_path", "scripts/x_$i.sh")
                    .put("sha256", "0".repeat(64))
                    .put("description", "x")
                    .put("args_schema", JSONArray())
            )
        }
        val oversized = JSONObject()
            .put("bundle_version", WorkspaceScriptRegistry.BUNDLE_VERSION)
            .put("scripts", tooMany)
        assertEquals("bundle_limit_reached", target.importBundle(oversized, dryRun = true).getString("error_type"))

        // Bundle containing path traversal or internal manifest path is rejected without escaping scripts/.
        val traversalBundle = JSONObject()
            .put("bundle_version", WorkspaceScriptRegistry.BUNDLE_VERSION)
            .put(
                "scripts",
                JSONArray().put(
                    JSONObject()
                        .put("id", "evil_job")
                        .put("relative_path", "../evil.sh")
                        .put("sha256", sha256Of("echo evil\n"))
                        .put("description", "evil")
                        .put("args_schema", JSONArray())
                        .put("body_base64", Base64.getEncoder().encodeToString("echo evil\n".toByteArray(Charsets.UTF_8)))
                )
            )
        val traversalReport = target.importBundle(traversalBundle, dryRun = false)
        assertEquals(0, traversalReport.getInt("applied_count"))
        assertEquals("INVALID_DIGEST", traversalReport.getJSONArray("entries").getJSONObject(0).getString("status"))
        assertFalse(File(tempParent, "evil.sh").exists())
    }

    @Test
    fun runHistoryRingKeepsLastTenRedactedRecordsAndPersistsAcrossInstances() {
        val now = AtomicLong(20_000L)
        val call = AtomicInteger(0)
        val registry = WorkspaceScriptRegistry(
            workspaceRoot = workspace,
            processStarter = { _, _, _ ->
                val idx = call.incrementAndGet()
                when {
                    idx == 3 -> FakeProcess(hangUntilDestroyed = true)
                    idx % 4 == 0 -> FakeProcess(
                        outBytes = "Bearer super_secret_$idx\n".toByteArray(Charsets.UTF_8),
                        exit = 3
                    )
                    idx == 5 -> FakeProcess(
                        outBytes = ByteArray(WorkspaceScriptRegistry.MAX_OUTPUT_BYTES + 100) { 'X'.code.toByte() },
                        exit = 0
                    )
                    else -> FakeProcess(outBytes = "ok $idx\n".toByteArray(Charsets.UTF_8), exit = 0)
                }
            },
            clock = { now.addAndGet(50L) }
        )
        val script = writeScript("ring.sh", "echo ring\n")
        assertEquals(
            "success",
            registry.register("ring_job", "scripts/ring.sh", "ring", timeoutMs = 500L).getString("status")
        )

        repeat(13) { registry.run("ring_job") }

        val reloaded = WorkspaceScriptRegistry(workspaceRoot = workspace)
        val history = reloaded.runHistory("ring_job")
        assertEquals("success", history.getString("status"))
        assertEquals(13L, history.getLong("run_count"))
        assertEquals(4L, history.getLong("fail_count")) // idx 3 timeout + idx 4, 8, 12 exit 3
        assertEquals(WorkspaceScriptRegistry.MAX_RUN_HISTORY, history.getInt("count"))
        assertFalse(history.toString().contains("super_secret_"))

        val runs = history.getJSONArray("runs")
        assertEquals(WorkspaceScriptRegistry.MAX_RUN_HISTORY, runs.length())
        for (i in 0 until runs.length()) {
            val rec = runs.getJSONObject(i)
            assertTrue(rec.has("run_at_ms"))
            assertTrue(rec.has("duration_ms"))
            assertTrue(rec.has("exit_code"))
            assertTrue(rec.has("timed_out"))
            assertTrue(rec.has("truncated"))
            assertTrue(rec.has("output_bytes"))
            assertTrue(rec.has("diff_summary"))
        }
        // Newest run is idx 13 (exit 0); idx 4 (exit 3) is inside last 10 (idx 4..13).
        assertEquals(0, runs.getJSONObject(0).getInt("exit_code"))
        assertTrue(runs.getJSONObject(0).getLong("run_at_ms") >= runs.getJSONObject(9).getLong("run_at_ms"))
        assertEquals(3, runs.getJSONObject(1).getInt("exit_code")) // idx 12
        assertTrue(runs.getJSONObject(8).getBoolean("truncated")) // idx 5

        // remove() cleans up internal history/runs without deleting user script.
        assertEquals("success", reloaded.remove("ring_job").getString("status"))
        assertTrue(script.exists())
        assertFalse(File(scriptsDir, "${WorkspaceScriptRegistry.RUNS_DIR_NAME}/ring_job.json").exists())
        assertFalse(File(scriptsDir, "${WorkspaceScriptRegistry.HISTORY_DIR_NAME}/ring_job").exists())
        assertEquals("not_found", reloaded.runHistory("ring_job").getString("error_type"))
    }

    @Test
    fun perScriptTimeoutAndOutputBytesAreClampedStrictlyInsideGlobalCeilings() {
        assertEquals(WorkspaceScriptRegistry.MIN_TIMEOUT_MS, WorkspaceScriptRegistry.clampTimeoutMs(1L))
        assertEquals(WorkspaceScriptRegistry.MAX_TIMEOUT_MS, WorkspaceScriptRegistry.clampTimeoutMs(999_999L))
        assertEquals(WorkspaceScriptRegistry.MIN_OUTPUT_BYTES, WorkspaceScriptRegistry.clampOutputBytes(-10))
        assertEquals(WorkspaceScriptRegistry.MAX_OUTPUT_BYTES, WorkspaceScriptRegistry.clampOutputBytes(999_999))

        val registry = WorkspaceScriptRegistry(
            workspaceRoot = workspace,
            processStarter = { _, _, _ ->
                FakeProcess(
                    outBytes = ByteArray(WorkspaceScriptRegistry.MAX_OUTPUT_BYTES + 2048) { 'O'.code.toByte() },
                    errBytes = ByteArray(WorkspaceScriptRegistry.MAX_OUTPUT_BYTES + 2048) { 'E'.code.toByte() },
                    exit = 0
                )
            }
        )
        writeScript("clamp.sh", "echo clamp\n")
        val low = registry.register("clamp_low", "scripts/clamp.sh", "low", maxOutputBytes = 10)
        assertEquals(WorkspaceScriptRegistry.MIN_OUTPUT_BYTES, low.getInt("max_output_bytes"))
        val lowRun = registry.run("clamp_low")
        assertTrue(lowRun.ok)
        assertTrue(lowRun.truncated)
        assertEquals(WorkspaceScriptRegistry.MIN_OUTPUT_BYTES, lowRun.stdout.toByteArray(Charsets.UTF_8).size)
        assertEquals(WorkspaceScriptRegistry.MIN_OUTPUT_BYTES, lowRun.stderr.toByteArray(Charsets.UTF_8).size)
        assertEquals(WorkspaceScriptRegistry.MIN_OUTPUT_BYTES * 2, lowRun.outputBytes)

        val high = registry.register("clamp_high", "scripts/clamp.sh", "high", maxOutputBytes = 999_999)
        assertEquals(WorkspaceScriptRegistry.MAX_OUTPUT_BYTES, high.getInt("max_output_bytes"))

        // Tamper manifest directly past global ceilings; load/list/run clamp strictly.
        val manifestFile = File(scriptsDir, WorkspaceScriptRegistry.MANIFEST_FILE_NAME)
        val tampered = JSONObject(manifestFile.readText(Charsets.UTF_8))
        val items = tampered.getJSONArray("scripts")
        for (i in 0 until items.length()) {
            val item = items.getJSONObject(i)
            if (item.getString("id") == "clamp_high") {
                item.put("timeout_ms", 999_999L)
                item.put("max_output_bytes", 999_999_999L)
            } else if (item.getString("id") == "clamp_low") {
                item.put("timeout_ms", 1L)
                item.put("max_output_bytes", -5L)
            }
        }
        manifestFile.writeText(tampered.toString(), Charsets.UTF_8)

        val listed = registry.list().getJSONArray("scripts")
        val highEntry = (0 until listed.length()).map { listed.getJSONObject(it) }.first { it.getString("id") == "clamp_high" }
        val lowEntry = (0 until listed.length()).map { listed.getJSONObject(it) }.first { it.getString("id") == "clamp_low" }
        assertEquals(WorkspaceScriptRegistry.MAX_TIMEOUT_MS, highEntry.getLong("timeout_ms"))
        assertEquals(WorkspaceScriptRegistry.MAX_OUTPUT_BYTES, highEntry.getInt("max_output_bytes"))
        assertEquals(WorkspaceScriptRegistry.MIN_TIMEOUT_MS, lowEntry.getLong("timeout_ms"))
        assertEquals(WorkspaceScriptRegistry.MIN_OUTPUT_BYTES, lowEntry.getInt("max_output_bytes"))

        val highRun = registry.run("clamp_high")
        assertTrue(highRun.truncated)
        assertEquals(WorkspaceScriptRegistry.MAX_OUTPUT_BYTES, highRun.stdout.toByteArray(Charsets.UTF_8).size)
        assertEquals(WorkspaceScriptRegistry.MAX_OUTPUT_BYTES, highRun.stderr.toByteArray(Charsets.UTF_8).size)
    }
}
