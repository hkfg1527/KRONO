package com.example.myapplication.agent.session

import com.example.myapplication.agent.AgentRole
import com.example.myapplication.agent.ChatMessage
import com.example.myapplication.agent.ChatSession
import com.example.myapplication.agent.ToolCall
import java.io.File
import java.security.MessageDigest
import java.util.Base64
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LegacyUpgradeCorpusR8Test {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun v1AndV2ReadOnlyCandidatesPreserveBytesSelectionAndImagePlaceholders() {
        for (version in listOf("v1", "v2")) {
            val home = tmp.newFolder(version)
            val source = File(home, "sessions.txt")
            val image = "data:image/png;base64,Zml4dHVyZQ=="
            val text = b64("旧🌱".repeat(260_000))
            source.bufferedWriter().use { out ->
                out.appendLine(version)
                repeat(7) { index ->
                    out.appendLine("S\told-$index\t$index\t${b64("古庭院 é 🌱 $index")}")
                    if (version == "v1") out.appendLine("H\tuser\t$text")
                    else out.appendLine("H\tuser\t$text\t2\t\t${b64(image)}")
                }
                out.appendLine("A\told-6")
            }
            val expectedHash = hash(source)
            val store = SessionStore(source)
            assertTrue(store.recoveryHead().inlineOnly)
            assertEquals("old-6", store.recoveryHead().activeSessionId)
            val from = checkNotNull(store.loadRecovered("old-6"))
            assertEquals("古庭院 é 🌱 6", from.title)
            val plan = checkNotNull(store.legacyMigrationPreflight())
            store.prepareLegacyMigrationBatch(4, plan.fingerprint).getOrThrow()
            SessionStore(source).prepareLegacyMigrationBatch(4, plan.fingerprint).getOrThrow()
            val candidate = SessionStore(File(home, plan.candidateLocation))
            val restored = checkNotNull(candidate.loadRecovered("old-6"))
            assertEquals(from, restored)
            val imageCount = if (version == "v2") 7 else 0
            assertEquals(LegacyCandidateCheck.Verified(7, 0, imageCount, imageCount.toLong()),
                SessionStore(source).verifyLegacyCandidate())
            assertArrayEquals(expectedHash, hash(source))
        }
    }

    @Test fun v3CandidateRetainsPairedToolReceiptStateAfterReopen() {
        val src = File(tmp.newFolder(), "sessions.txt")
        val user = ChatMessage(AgentRole.USER, "旧🌱".repeat(260_000))
        val call = ToolCall("tool-fixture", "fixture.read", "{}")
        val request = ChatMessage(AgentRole.ASSISTANT, toolCalls = listOf(call))
        val response = ChatMessage(AgentRole.TOOL, """{"error_type":"tool_result_unknown"}""",
            toolCallId = call.id, name = call.name, toolError = true)
        val rooms = List(7) { ChatSession(id = "legacy-$it", title = "旧库 $it", createdAt = it.toLong(),
            history = listOf(user, request, response)) }
        src.writeText(SessionCodec.encode(rooms, "legacy-5"))
        val expected = hash(src)
        val store = SessionStore(src)
        val plan = checkNotNull(store.legacyMigrationPreflight())
        store.prepareLegacyMigrationBatch(4, plan.fingerprint).getOrThrow()
        SessionStore(src).prepareLegacyMigrationBatch(4, plan.fingerprint).getOrThrow()
        assertEquals(LegacyCandidateCheck.Verified(7, 14, 0, 0), store.verifyLegacyCandidate())
        val candidate = SessionStore(File(src.parentFile, plan.candidateLocation))
        assertEquals("legacy-5", candidate.recoveryHead().activeSessionId)
        assertEquals(response, candidate.loadRecovered("legacy-5")?.history?.last())
        assertArrayEquals(expected, hash(src))
    }

    private fun b64(text: String) = Base64.getEncoder().encodeToString(text.toByteArray())
    private fun hash(file: File): ByteArray = MessageDigest.getInstance("SHA-256").digest(file.readBytes())
}
