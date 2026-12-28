package com.example.myapplication.agent

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ToolAccessPolicyTest {

    @Test
    fun requireRootNeverFallsBackToTheOrdinaryShellRunner() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        var ordinaryRunnerCalls = 0
        val runner = PrivilegedCommandRunner { command, _ ->
            ordinaryRunnerCalls++
            ShellRun(
                command = command,
                exitCode = 0,
                stdout = "uid=1000",
                stderr = "",
                backend = "DIRECT"
            )
        }
        val registry = AgentToolRegistry(
            context = context,
            preferences = AgentPreferences(FakeSharedPreferences()),
            shellRunner = runner
        )

        val result = registry.executeTool(
            ToolCall(
                id = "root-required",
                name = "run_shell",
                arguments = """{"command":"id","requireRoot":true}"""
            )
        )

        assertEquals("requireRoot=true 时普通后端不得收到命令", 0, ordinaryRunnerCalls)
        val payload = JSONObject(result.output)
        assertEquals("root_unavailable", payload.getString("error_type"))
    }

    @Test
    fun requireRootUsesOnlyTheRootRouteWhenItIsExplicitlyAvailable() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        var ordinaryRunnerCalls = 0
        var rootRunnerCalls = 0
        val runner = object : PrivilegedCommandRunner {
            override suspend fun run(command: String, timeoutMs: Long): ShellRun {
                ordinaryRunnerCalls++
                return ShellRun(command, 0, "ordinary", "", "DIRECT")
            }

            override suspend fun runRoot(command: String, timeoutMs: Long): ShellRun {
                rootRunnerCalls++
                return ShellRun(command, 0, "root", "", "ROOT")
            }
        }
        val registry = AgentToolRegistry(
            context = context,
            preferences = AgentPreferences(FakeSharedPreferences()),
            shellRunner = runner
        )

        val result = registry.executeTool(
            ToolCall(
                id = "root-required",
                name = "run_shell",
                arguments = """{"command":"id","requireRoot":true}"""
            )
        )

        assertFalse(result.isError)
        assertEquals(0, ordinaryRunnerCalls)
        assertEquals(1, rootRunnerCalls)
        assertEquals("ROOT", JSONObject(result.output).getString("backend"))
    }

    @Test
    fun fileReadRejectsTraversalOutsideTheWorkspace() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val outsideSecret = "must-not-leak"
        File(context.filesDir, "workspace-secret.txt").writeText(outsideSecret)
        val registry = AgentToolRegistry(context, AgentPreferences(FakeSharedPreferences()))

        val result = registry.executeTool(
            ToolCall(
                id = "path-traversal",
                name = "fs.read",
                arguments = """{"path":"../workspace-secret.txt"}"""
            )
        )

        val payload = JSONObject(result.output)
        assertEquals("path_outside_workspace", payload.getString("error_type"))
        assertFalse("workspace 外的文件内容不能进入工具回执", result.output.contains(outsideSecret))
    }

    @Test
    fun fileWriteCreatesContentOnlyInsideTheWorkspace() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val registry = AgentToolRegistry(context, AgentPreferences(FakeSharedPreferences()))

        val written = registry.executeTool(
            ToolCall(
                id = "workspace-write",
                name = "fs.write",
                arguments = """{"path":"drafts/plan.txt","content":"first line\nsecond line"}"""
            )
        )

        assertFalse("workspace 内的写入应成功: ${written.output}", written.isError)
        val workspaceFile = File(context.filesDir, "workspace/drafts/plan.txt")
        assertEquals("first line\nsecond line", workspaceFile.readText())

        val outside = File(context.filesDir, "workspace-escape.txt")
        val rejected = registry.executeTool(
            ToolCall(
                id = "workspace-write-escape",
                name = "fs.write",
                arguments = """{"path":"../workspace-escape.txt","content":"must not be written"}"""
            )
        )
        assertEquals("path_outside_workspace", JSONObject(rejected.output).getString("error_type"))
        assertFalse("越界写入不能创建 workspace 外文件", outside.exists())
    }

    @Test
    fun workspaceMutationsRequireRiskApprovalWhileReadOnlySearchDoesNot() {
        val registry = AgentToolRegistry(
            ApplicationProvider.getApplicationContext(),
            AgentPreferences(FakeSharedPreferences())
        )

        assertEquals(ToolPermissionRule.ASK, registry.resolveToolApproval("fs.write"))
        assertEquals(ToolPermissionRule.ASK, registry.resolveToolApproval("fs.edit"))
        assertEquals(ToolPermissionRule.ALLOW, registry.resolveToolApproval("fs.read"))
        assertEquals(ToolPermissionRule.ALLOW, registry.resolveToolApproval("fs.grep"))
        assertEquals(ToolPermissionRule.ALLOW, registry.resolveToolApproval("fs.glob"))
    }

    @Test
    fun fileEditReplacesOneExactMatchInsideTheWorkspace() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val workspace = File(context.filesDir, "workspace").apply { mkdirs() }
        val target = File(workspace, "notes.txt").apply { writeText("alpha old phrase omega") }
        val registry = AgentToolRegistry(context, AgentPreferences(FakeSharedPreferences()))

        val result = registry.executeTool(
            ToolCall(
                id = "workspace-edit",
                name = "fs.edit",
                arguments = JSONObject()
                    .put("path", "notes.txt")
                    .put("oldText", "old phrase")
                    .put("newText", "new phrase")
                    .toString()
            )
        )

        assertFalse("唯一匹配的 workspace 文本应可替换: ${result.output}", result.isError)
        assertEquals("alpha new phrase omega", target.readText())
    }

    @Test
    fun fileEditRejectsMissingAndAmbiguousMatchesWithoutChangingTheFile() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val workspace = File(context.filesDir, "workspace").apply { mkdirs() }
        val target = File(workspace, "notes.txt").apply { writeText("repeat repeat") }
        val registry = AgentToolRegistry(context, AgentPreferences(FakeSharedPreferences()))

        val missing = registry.executeTool(
            ToolCall(
                "edit-missing",
                "fs.edit",
                JSONObject().put("path", "notes.txt").put("oldText", "absent").put("newText", "x").toString()
            )
        )
        assertEquals("edit_match_not_found", JSONObject(missing.output).getString("error_type"))
        assertEquals("repeat repeat", target.readText())

        val ambiguous = registry.executeTool(
            ToolCall(
                "edit-ambiguous",
                "fs.edit",
                JSONObject().put("path", "notes.txt").put("oldText", "repeat").put("newText", "once").toString()
            )
        )
        assertEquals("edit_match_ambiguous", JSONObject(ambiguous.output).getString("error_type"))
        assertEquals("repeat repeat", target.readText())
    }

    @Test
    fun fileEditRejectsReplacementThatExceedsTheUtf8ByteLimit() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val workspace = File(context.filesDir, "workspace").apply { mkdirs() }
        val target = File(workspace, "notes.txt").apply { writeText("x") }
        val registry = AgentToolRegistry(context, AgentPreferences(FakeSharedPreferences()))

        val result = registry.executeTool(
            ToolCall(
                "edit-too-large",
                "fs.edit",
                JSONObject()
                    .put("path", "notes.txt")
                    .put("oldText", "x")
                    .put("newText", "字".repeat(11_000))
                    .toString()
            )
        )

        assertEquals("content_too_large", JSONObject(result.output).getString("error_type"))
        assertEquals("x", target.readText())
    }

    @Test
    fun fileGrepSearchesLiteralTextRecursivelyAndReportsLineNumbers() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val workspace = File(context.filesDir, "workspace").apply { mkdirs() }
        File(workspace, "root.txt").writeText("ignore\nA+B token\n")
        File(workspace, "nested").mkdirs()
        File(workspace, "nested/child.txt").writeText("prefix a+b suffix\n")
        val registry = AgentToolRegistry(context, AgentPreferences(FakeSharedPreferences()))

        val result = registry.executeTool(
            ToolCall(
                "grep-literal",
                "fs.grep",
                JSONObject().put("query", "a+b").put("caseSensitive", false).toString()
            )
        )

        assertFalse("workspace 内的递归文本搜索应成功: ${result.output}", result.isError)
        val payload = JSONObject(result.output)
        val matches = payload.getJSONArray("matches")
        assertEquals(2, matches.length())
        assertEquals("root.txt", matches.getJSONObject(0).getString("path"))
        assertEquals(2, matches.getJSONObject(0).getInt("line"))
        assertEquals("nested/child.txt", matches.getJSONObject(1).getString("path"))
        assertEquals(1, matches.getJSONObject(1).getInt("line"))
    }

    @Test
    fun fileGrepRejectsPathsOutsideTheWorkspace() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val outside = File(context.filesDir, "grep-outside-secret.txt").apply { writeText("private token") }
        val registry = AgentToolRegistry(context, AgentPreferences(FakeSharedPreferences()))

        val result = registry.executeTool(
            ToolCall(
                "grep-traversal",
                "fs.grep",
                JSONObject().put("path", "../grep-outside-secret.txt").put("query", "private").toString()
            )
        )

        assertEquals("path_outside_workspace", JSONObject(result.output).getString("error_type"))
        assertFalse(result.output.contains("private token"))
        assertFalse(outside.name in result.output)
    }

    @Test
    fun fileGrepStopsAtTheMatchLimitAndSignalsTruncation() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val workspace = File(context.filesDir, "workspace").apply { mkdirs() }
        repeat(25) { index -> File(workspace, "match-$index.txt").writeText("needle") }
        val registry = AgentToolRegistry(context, AgentPreferences(FakeSharedPreferences()))

        val result = registry.executeTool(
            ToolCall("grep-limit", "fs.grep", JSONObject().put("query", "needle").toString())
        )

        val payload = JSONObject(result.output)
        assertEquals(20, payload.getJSONArray("matches").length())
        assertTrue(payload.getBoolean("truncated"))
    }

    @Test
    fun fileGrepStopsScanningAsSoonAsTheOutputCharacterLimitIsReached() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val searchRoot = File(context.filesDir, "workspace/abcdefghijklmnopqrs").apply { mkdirs() }
        val longMatchingLine = "needle" + "x".repeat(200)
        File(searchRoot, "a.txt").writeText((1..20).joinToString("\n") { longMatchingLine })
        File(searchRoot, "b.txt").writeText("needle in a later file")
        val registry = AgentToolRegistry(context, AgentPreferences(FakeSharedPreferences()))

        val result = registry.executeTool(
            ToolCall(
                "grep-output-character-limit",
                "fs.grep",
                JSONObject().put("path", "abcdefghijklmnopqrs").put("query", "needle").toString()
            )
        )

        val payload = JSONObject(result.output)
        assertTrue("输出字符达到上限时应报告截断", payload.getBoolean("truncated"))
        assertEquals("输出已截断后不得继续读取后续文件", 1, payload.getInt("files_scanned"))
    }

    @Test
    fun fileGlobMatchesWorkspaceRelativePathsRecursively() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val workspace = File(context.filesDir, "workspace").apply { mkdirs() }
        File(workspace, "README.md").writeText("root")
        File(workspace, "nested").mkdirs()
        File(workspace, "nested/guide.md").writeText("nested")
        File(workspace, "nested/ignore.txt").writeText("ignore")
        val registry = AgentToolRegistry(context, AgentPreferences(FakeSharedPreferences()))

        val result = registry.executeTool(
            ToolCall("glob-markdown", "fs.glob", JSONObject().put("pattern", "**/*.md").toString())
        )

        assertFalse("glob 应成功: ${result.output}", result.isError)
        val paths = JSONObject(result.output).getJSONArray("matches")
        assertEquals(listOf("README.md", "nested/guide.md"), (0 until paths.length()).map { paths.getString(it) })
    }

    @Test
    fun fileGlobRejectsTraversalPatternsAndOutsideScopes() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val registry = AgentToolRegistry(context, AgentPreferences(FakeSharedPreferences()))

        val traversalPattern = registry.executeTool(
            ToolCall("glob-pattern-traversal", "fs.glob", JSONObject().put("pattern", "../*.txt").toString())
        )
        assertEquals("invalid_pattern", JSONObject(traversalPattern.output).getString("error_type"))

        val outsideScope = registry.executeTool(
            ToolCall(
                "glob-scope-traversal",
                "fs.glob",
                JSONObject().put("path", "../").put("pattern", "*.txt").toString()
            )
        )
        assertEquals("path_outside_workspace", JSONObject(outsideScope.output).getString("error_type"))
    }

    @Test
    fun fileGlobCapsResultsAndReportsTruncation() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val workspace = File(context.filesDir, "workspace").apply { mkdirs() }
        repeat(110) { index -> File(workspace, "file-${index.toString().padStart(3, '0')}.txt").writeText("") }
        val registry = AgentToolRegistry(context, AgentPreferences(FakeSharedPreferences()))

        val result = registry.executeTool(
            ToolCall("glob-limit", "fs.glob", JSONObject().put("pattern", "*.txt").toString())
        )

        val payload = JSONObject(result.output)
        assertEquals(100, payload.getJSONArray("matches").length())
        assertTrue(payload.getBoolean("truncated"))
    }

    @Test
    fun fileReadReturnsContentForAFileInsideTheWorkspace() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val workspace = File(context.filesDir, "workspace").apply { mkdirs() }
        File(workspace, "notes.txt").writeText("inside workspace")
        val registry = AgentToolRegistry(context, AgentPreferences(FakeSharedPreferences()))

        val result = registry.executeTool(
            ToolCall(
                id = "workspace-read",
                name = "fs.read",
                arguments = """{"path":"notes.txt"}"""
            )
        )

        assertFalse("workspace 内的普通文件应可读: ${result.output}", result.isError)
        assertTrue(JSONObject(result.output).getString("content").contains("inside workspace"))
    }

    @Test
    fun fileReadPagesAtTwoHundredLinesAndRejectsOversizedFiles() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val workspace = File(context.filesDir, "workspace").apply { mkdirs() }
        val registry = AgentToolRegistry(context, AgentPreferences(FakeSharedPreferences()))
        File(workspace, "many-lines.txt").writeText((1..205).joinToString("\n") { "line-$it" })

        val firstPage = registry.executeTool(
            ToolCall("page-1", "fs.read", """{"path":"many-lines.txt"}""")
        )
        val firstPayload = JSONObject(firstPage.output)
        assertEquals(200, firstPayload.getString("content").split('\n').size)
        assertTrue(firstPayload.getBoolean("has_more"))
        assertEquals(201, firstPayload.getInt("next_start_line"))

        val secondPage = registry.executeTool(
            ToolCall("page-2", "fs.read", """{"path":"many-lines.txt","startLine":201}""")
        )
        val secondPayload = JSONObject(secondPage.output)
        assertEquals(listOf("line-201", "line-202", "line-203", "line-204", "line-205"),
            secondPayload.getString("content").split('\n'))
        assertFalse(secondPayload.getBoolean("has_more"))

        File(workspace, "large.bin").writeBytes(ByteArray(32 * 1024 + 1) { 65 })
        val oversized = registry.executeTool(
            ToolCall("large", "fs.read", """{"path":"large.bin"}""")
        )
        assertEquals("file_too_large", JSONObject(oversized.output).getString("error_type"))
    }

    @Test
    fun fileReadRejectsAnInWorkspaceSymlinkThatResolvesOutside() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val workspace = File(context.filesDir, "workspace").apply { mkdirs() }
        val outside = File(context.filesDir, "outside-secret.txt").apply { writeText("outside-only") }
        val link = File(workspace, "outside-link.txt")
        try {
            java.nio.file.Files.createSymbolicLink(link.toPath(), outside.toPath())
        } catch (failure: Exception) {
            org.junit.Assume.assumeNoException("Host does not permit symbolic links in this test environment", failure)
        }
        val registry = AgentToolRegistry(context, AgentPreferences(FakeSharedPreferences()))

        val result = registry.executeTool(
            ToolCall("symlink", "fs.read", """{"path":"outside-link.txt"}""")
        )

        assertEquals("path_outside_workspace", JSONObject(result.output).getString("error_type"))
        assertFalse(result.output.contains("outside-only"))
    }

    @Test
    fun toolAuditRecordsOutcomesWithoutArgumentsPathsOrFileContents() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val auditFile = File.createTempFile("tool-audit", ".jsonl", context.cacheDir).apply { delete() }
        val auditStore = AuditLogStore(auditFile)
        val registry = AgentToolRegistry(context, AgentPreferences(FakeSharedPreferences())).apply {
            bindAuditLogStore(auditStore)
        }
        val privatePath = "private-path-7f31.txt"
        val privateContent = "private-content-9c84"

        val write = registry.executeTool(
            ToolCall(
                id = "audit-write",
                name = "fs.write",
                arguments = JSONObject().put("path", privatePath).put("content", privateContent).toString()
            )
        )
        assertFalse(write.isError)

        val readFailure = registry.executeTool(
            ToolCall(
                id = "audit-read-failure",
                name = "fs.read",
                arguments = JSONObject().put("path", "missing-private-path-42d0.txt").toString()
            )
        )
        assertTrue(readFailure.isError)

        val records = auditStore.readAll().getOrThrow()
        assertEquals(listOf("fs.write", "fs.write", "fs.read", "fs.read"), records.map { it.toolName })
        assertEquals(
            listOf(AuditOutcome.STARTED, AuditOutcome.SUCCEEDED, AuditOutcome.STARTED, AuditOutcome.FAILED),
            records.map { it.outcome }
        )
        val rawAudit = auditFile.readText()
        assertFalse(rawAudit.contains(privatePath))
        assertFalse(rawAudit.contains(privateContent))
        assertFalse(rawAudit.contains("missing-private-path-42d0.txt"))
        assertFalse(rawAudit.contains("arguments"))
        assertFalse(rawAudit.contains("stdout"))
        assertFalse(rawAudit.contains("stderr"))
    }

    @Test
    fun successfulToolReportsUnknownWhenFinalAuditAppendFails() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val records = mutableListOf<AuditRecord>()
        val registry = AgentToolRegistry(context, AgentPreferences(FakeSharedPreferences())).apply {
            bindAuditLogStore(AuditLogSink { record ->
                records += record
                if (record.outcome == AuditOutcome.STARTED) Result.success(Unit)
                else Result.failure(java.io.IOException("simulated final audit failure"))
            })
        }

        val result = registry.executeTool(
            ToolCall("audit-final-success", "fs.write", """{"path":"audit-final.txt","content":"saved"}""")
        )

        val receipt = JSONObject(result.output)
        assertTrue("missing final audit receipt must not look successful", result.isError)
        assertEquals("unknown", receipt.getString("status"))
        assertEquals("tool_audit_unavailable", receipt.getString("error_type"))
        assertEquals("succeeded", receipt.getString("operation_status"))
        assertTrue(File(context.filesDir, "workspace/audit-final.txt").exists())
        assertEquals(listOf(AuditOutcome.STARTED, AuditOutcome.SUCCEEDED), records.map { it.outcome })
    }

    @Test
    fun failedToolKeepsFailureOutcomeWhenFinalAuditAppendFails() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val records = mutableListOf<AuditRecord>()
        val registry = AgentToolRegistry(context, AgentPreferences(FakeSharedPreferences())).apply {
            bindAuditLogStore(AuditLogSink { record ->
                records += record
                if (record.outcome == AuditOutcome.STARTED) Result.success(Unit)
                else Result.failure(java.io.IOException("simulated final audit failure"))
            })
        }

        val result = registry.executeTool(
            ToolCall("audit-final-failure", "fs.read", """{"path":"absent-audit-final.txt"}""")
        )

        val receipt = JSONObject(result.output)
        assertTrue(result.isError)
        assertEquals("unknown", receipt.getString("status"))
        assertEquals("tool_audit_unavailable", receipt.getString("error_type"))
        assertEquals("failed", receipt.getString("operation_status"))
        assertEquals(listOf(AuditOutcome.STARTED, AuditOutcome.FAILED), records.map { it.outcome })
    }
}
