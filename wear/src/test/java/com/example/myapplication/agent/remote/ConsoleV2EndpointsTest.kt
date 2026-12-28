package com.example.myapplication.agent.remote

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import com.example.myapplication.agent.AgentPreferences
import com.example.myapplication.agent.FakeSharedPreferences
import com.example.myapplication.agent.ProviderProfile
import com.example.myapplication.agent.ProviderProfileBook
import com.example.myapplication.agent.contract.AgentMemory
import com.example.myapplication.agent.contract.MemoryEntry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.nio.charset.StandardCharsets

class ConsoleV2EndpointsTest {

    private class MemoryContext(private val store: SharedPreferences) : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = store
    }

    private class FakeMemoryPort : ConsoleMemoryPort {
        private var seq = 0
        val entries = ArrayList<MemoryEntry>()

        override fun list(): List<MemoryEntry> = entries.toList()

        override fun add(content: String): MemoryEntry? {
            val trimmed = content.trim()
            if (trimmed.isEmpty()) return null
            val entry = MemoryEntry(
                id = "mem-" + (++seq),
                content = trimmed,
                index = entries.size,
                createdAt = 1000L + seq,
                updatedAt = 1000L + seq,
            )
            entries.add(entry)
            return entry
        }

        override fun update(id: String, content: String): Boolean {
            val trimmed = content.trim()
            if (trimmed.isEmpty()) return false
            val idx = entries.indexOfFirst { it.id == id }
            if (idx < 0) return false
            entries[idx] = entries[idx].copy(content = trimmed, updatedAt = 2000L)
            return true
        }

        override fun delete(id: String): Boolean {
            val removed = entries.removeAll { it.id == id }
            if (!removed) return false
            for (i in entries.indices) {
                entries[i] = entries[i].copy(index = i)
            }
            return true
        }
    }

    @Before
    fun setUp() {
        ConsoleChatInbox.clear()
    }

    @After
    fun tearDown() {
        ConsoleChatInbox.clear()
    }

    private fun buildApi(
        store: FakeSharedPreferences = FakeSharedPreferences(),
        memory: ConsoleMemoryPort? = FakeMemoryPort(),
    ): ConsoleApi = ConsoleApi(
        settings = AgentPreferencesSettingsPort(AgentPreferences(store)),
        capabilities = { emptyMap() },
        actions = { "" },
        assets = { null },
        token = { TOKEN },
        serverPort = { 8080 },
        uptime = { 0L },
        memory = memory,
    )

    private fun request(
        method: String,
        path: String,
        body: String? = null,
        query: Map<String, String> = mapOf("t" to TOKEN),
        bodyBytes: Int = body?.toByteArray(StandardCharsets.UTF_8)?.size ?: 0,
        bodyTooLarge: Boolean = false,
    ): ConsoleRequest = ConsoleRequest(
        method = method,
        path = path,
        query = query,
        body = body,
        bodyBytes = bodyBytes,
        bodyTooLarge = bodyTooLarge,
    )

    @Suppress("UNCHECKED_CAST")
    private fun jsonObject(response: ConsoleResponse): Map<String, Any?> {
        val parsed = ConsoleJson.parseObject(response.text())
        assertNotNull("响应必须是合法 JSON: " + response.text(), parsed)
        return parsed!!
    }

    // 1. ConsoleFields 新增可写字段往返与边界校验

    @Test
    fun concurrentTaskLimitIsWritableAndBoundedAcrossConsoleReopen() {
        val store = FakeSharedPreferences()
        val api = buildApi(store)
        val valid = api.handle(request("POST", "/api/settings", """{"maxConcurrentTasks":3}"""))
        assertEquals(200, valid.status)
        assertEquals(3, AgentPreferences(store).maxConcurrentTasks)
        for (value in listOf(0, 4)) {
            val result = api.handle(request("POST", "/api/settings", """{"maxConcurrentTasks":$value}"""))
            assertEquals(400, result.status)
        }
        val settings = jsonObject(buildApi(store).handle(request("GET", "/api/state")))["settings"] as Map<*, *>
        assertEquals(3, settings["maxConcurrentTasks"])
    }

    @Test
    fun subModelLimitsPersistAcrossConsoleReopenAndRejectOutOfRangeWrites() {
        val store = FakeSharedPreferences()
        val api = buildApi(store)
        val saved = api.handle(request("POST", "/api/settings", """{"modelCallBudget":32,"modelRepeatLimit":1,"modelRunTimeoutSeconds":600}"""))
        assertEquals(200, saved.status)
        val prefs = AgentPreferences(store)
        assertEquals(32, prefs.modelCallBudget)
        assertEquals(1, prefs.modelRepeatLimit)
        assertEquals(600, prefs.modelRunTimeoutSeconds)
        for (invalid in listOf(
            """{"modelCallBudget":0}""", """{"modelCallBudget":33}""",
            """{"modelRepeatLimit":0}""", """{"modelRepeatLimit":6}""",
            """{"modelRunTimeoutSeconds":29}""", """{"modelRunTimeoutSeconds":601}"""
        )) {
            val result = api.handle(request("POST", "/api/settings", invalid))
            assertEquals(invalid, 400, result.status)
            assertEquals("bad_value", jsonObject(result)["error"])
        }
        val settings = jsonObject(buildApi(store).handle(request("GET", "/api/state")))["settings"] as Map<*, *>
        assertEquals(32, settings["modelCallBudget"])
        assertEquals(1, settings["modelRepeatLimit"])
        assertEquals(600, settings["modelRunTimeoutSeconds"])
    }

    @Test
    fun newWritableFieldsRoundTripThroughConsoleApiAndStorage() {
        val store = FakeSharedPreferences()
        val api = buildApi(store)
        val payload = ConsoleJson.write(
            mapOf(
                "samplingTopP" to 0.85,
                "maxAgentSteps" to 40,
                "contextWindowTokens" to 128000,
                "keepLastTurns" to 12,
                "toolRulesJson" to """{"run_shell":"ask"}""",
                "fontScale" to 1.15,
                "accentPreset" to "VIOLET",
            )
        )
        val postResp = api.handle(request("POST", "/api/settings", body = payload))
        assertEquals(200, postResp.status)
        val postBody = jsonObject(postResp)
        assertEquals(true, postBody["ok"])

        val ignored = (postBody["ignored"] as? List<*>)?.map { it.toString() }.orEmpty()
        for (key in listOf(
            "samplingTopP",
            "maxAgentSteps",
            "contextWindowTokens",
            "keepLastTurns",
            "toolRulesJson",
            "fontScale",
            "accentPreset",
        )) {
            assertFalse("新增字段 $key 不应进入 ignored: $ignored", key in ignored)
        }

        val prefs = AgentPreferences(store)
        assertEquals(0.85f, prefs.samplingTopP, 1e-4f)
        assertEquals(40, prefs.maxAgentSteps)
        assertEquals(128000, prefs.contextWindowTokens)
        assertEquals(12, prefs.keepLastTurns)
        assertEquals("""{"run_shell":"ask"}""", prefs.toolRulesJson)

        val stateBody = jsonObject(api.handle(request("GET", "/api/state")))
        @Suppress("UNCHECKED_CAST")
        val settings = stateBody["settings"] as Map<String, Any?>
        assertEquals(0.85, (settings["samplingTopP"] as Number).toDouble(), 1e-4)
        assertEquals(40, settings["maxAgentSteps"])
        assertEquals(128000, settings["contextWindowTokens"])
        assertEquals(12, settings["keepLastTurns"])
        assertEquals("""{"run_shell":"ask"}""", settings["toolRulesJson"])
        assertEquals(1.15, (settings["fontScale"] as Number).toDouble(), 1e-4)
        assertEquals("VIOLET", settings["accentPreset"])
    }

    @Test
    fun newWritableFieldsEnforceDeclaredBoundsAndEnums() {
        val api = buildApi()
        val invalidPayloads = listOf(
            """{"samplingTopP":0.01}""",
            """{"maxAgentSteps":101}""",
            """{"contextWindowTokens":2048}""",
            """{"keepLastTurns":51}""",
            """{"fontScale":1.8}""",
            """{"accentPreset":"NEON"}""",
        )
        for (body in invalidPayloads) {
            val resp = api.handle(request("POST", "/api/settings", body = body))
            assertEquals("越界或非法枚举必须返回 400: $body", 400, resp.status)
            assertEquals("bad_value", jsonObject(resp)["error"])
        }

        val boundaryOk = api.handle(
            request(
                "POST",
                "/api/settings",
                body = """{"samplingTopP":0.05,"maxAgentSteps":1,"contextWindowTokens":4096,"keepLastTurns":1,"fontScale":0.85,"accentPreset":"MONET"}""",
            )
        )
        assertEquals(200, boundaryOk.status)
        val ignored = (jsonObject(boundaryOk)["ignored"] as? List<*>).orEmpty()
        assertTrue("边界合法字段不得进 ignored: $ignored", ignored.isEmpty())
    }

    // 2. GET / POST / DELETE /api/memory CRUD

    @Test
    fun memoryEndpointSupportsListAddUpdateAndDelete() {
        val memoryPort = FakeMemoryPort()
        val api = buildApi(memory = memoryPort)

        val listEmpty = api.handle(request("GET", "/api/memory"))
        assertEquals(200, listEmpty.status)
        assertEquals(emptyList<Any>(), jsonObject(listEmpty)["entries"])

        val addResp = api.handle(request("POST", "/api/memory", body = """{"content":"喜欢极简中文回复"}"""))
        assertEquals(200, addResp.status)
        val addBody = jsonObject(addResp)
        assertEquals(true, addBody["ok"])
        @Suppress("UNCHECKED_CAST")
        val addedEntry = addBody["entry"] as Map<String, Any?>
        val entryId = addedEntry["id"] as String
        assertEquals("喜欢极简中文回复", addedEntry["content"])

        val updateResp = api.handle(
            request("POST", "/api/memory", body = """{"id":"$entryId","content":"喜欢超简短中文回复"}""")
        )
        assertEquals(200, updateResp.status)
        @Suppress("UNCHECKED_CAST")
        val updatedEntry = jsonObject(updateResp)["entry"] as Map<String, Any?>
        assertEquals("喜欢超简短中文回复", updatedEntry["content"])

        val listAfterUpdate = api.handle(request("GET", "/api/memory"))
        assertEquals(200, listAfterUpdate.status)
        @Suppress("UNCHECKED_CAST")
        val entries = jsonObject(listAfterUpdate)["entries"] as List<Map<String, Any?>>
        assertEquals(1, entries.size)
        assertEquals("喜欢超简短中文回复", entries[0]["content"])

        val deleteResp = api.handle(
            request("DELETE", "/api/memory", query = mapOf("t" to TOKEN, "id" to entryId))
        )
        assertEquals(200, deleteResp.status)
        assertEquals(true, jsonObject(deleteResp)["ok"])

        val listAfterDelete = api.handle(request("GET", "/api/memory"))
        assertEquals(emptyList<Any>(), jsonObject(listAfterDelete)["entries"])
    }

    @Test
    fun memoryEndpointRejectsBlankAddAndMissingDeleteTarget() {
        val api = buildApi(memory = FakeMemoryPort())

        val blankAdd = api.handle(request("POST", "/api/memory", body = """{"content":"   "}"""))
        assertEquals(400, blankAdd.status)

        val missingDelete = api.handle(
            request("DELETE", "/api/memory", query = mapOf("t" to TOKEN, "id" to "non-existent"))
        )
        assertEquals(404, missingDelete.status)
    }

    // 3. POST /api/chat/draft-image 允许 1.5MB 并入队 ConsoleChatInbox；/api/settings 保持 64KB 上限

    @Test
    fun draftImageAcceptsUpTo1Point5MbWhileSettingsRemains64Kb() {
        val largeBase64 = "A".repeat(1_500_000)
        val draftPayload = """{"images":["data:image/jpeg;base64,$largeBase64"],"prompt":"帮我看下这张图"}"""
        val draftBytes = draftPayload.toByteArray(StandardCharsets.UTF_8).size
        assertTrue("测试载荷必须大于 64KB", draftBytes > ConsoleApi.MAX_BODY_BYTES)
        assertTrue(
            "ConsoleServer 必须允许 /api/chat/draft-image 至少 1.5MB",
            ConsoleServer.maxBodyBytesFor("/api/chat/draft-image") >= draftBytes,
        )
        assertEquals(
            "ConsoleServer 对 /api/settings 必须维持 64KB 上限",
            ConsoleApi.MAX_BODY_BYTES,
            ConsoleServer.maxBodyBytesFor("/api/settings"),
        )

        val api = buildApi()
        val draftResp = api.handle(
            request("POST", "/api/chat/draft-image", body = draftPayload, bodyBytes = draftBytes)
        )
        assertEquals(200, draftResp.status)
        val draftBody = jsonObject(draftResp)
        assertEquals(true, draftBody["ok"])

        val packet = ConsoleChatInbox.consumeLatest()
        assertNotNull("提交的图片草稿必须进入 ConsoleChatInbox", packet)
        assertEquals(1, packet!!.imageDataUrls.size)
        assertTrue(packet.imageDataUrls[0].startsWith("data:image/jpeg;base64,"))
        assertEquals("帮我看下这张图", packet.prompt)
        assertNull("consumeLatest 消费后队列应清空", ConsoleChatInbox.consumeLatest())

        val oversizedSettings = api.handle(
            request(
                "POST",
                "/api/settings",
                body = """{"modelName":"m"}""",
                bodyBytes = ConsoleApi.MAX_BODY_BYTES + 1,
            )
        )
        assertEquals(413, oversizedSettings.status)
        assertEquals("body_too_large", jsonObject(oversizedSettings)["error"])
    }

    @Test
    fun draftImageRejectsInvalidPayloadAndBodyOverCap() {
        val api = buildApi()
        val emptyImages = api.handle(request("POST", "/api/chat/draft-image", body = """{"images":[],"prompt":"hi"}"""))
        assertEquals(400, emptyImages.status)

        val notDataUrl = api.handle(
            request("POST", "/api/chat/draft-image", body = """{"images":["https://evil.invalid/a.png"]}""")
        )
        assertEquals(400, notDataUrl.status)

        val overLimit = api.handle(
            request(
                "POST",
                "/api/chat/draft-image",
                body = """{"images":["data:image/png;base64,AAAA"]}""",
                bodyBytes = ConsoleApi.MAX_DRAFT_IMAGE_BODY_BYTES + 1,
            )
        )
        assertEquals(413, overLimit.status)
    }

    // 4. ConsoleBridge clear-memory 不重置偏好 & refresh-models 标记 modelCatalogFromRemote

    @Test
    fun exportedSnapshotOmitsCredentialsWithoutChangingEditableProfiles() {
        val profile = ProviderProfile(
            id = "one", name = "Work", modelName = "model-a", apiProtocol = "gemini_native",
            baseUrl = "https://user:hidden@service.example/v1?key=hidden",
            apiKey = "hidden-primary", apiKeys = listOf("hidden-a", "hidden-b"),
            customHeadersJson = """{"Authorization":"hidden-header"}""",
            proxyUrl = "https://hidden-proxy.example"
        )
        val prefs = AgentPreferences(FakeSharedPreferences()).apply {
            saveProviderProfiles(ProviderProfileBook(listOf(profile, profile.copy(id = "two", name = "Other"))))
            apiKey = "hidden-secret"
            baseUrl = "https://service.example/v1"
            mcpHeadersJson = """{"Cookie":"hidden-mcp"}"""
            mcpEndpoint = "https://mcp.example/path?token=hidden-token#hidden"
        }
        val before = AgentPreferencesSettingsPort(prefs).snapshot()
        val json = ConsoleBridge.exportSettings(MemoryContext(FakeSharedPreferences()), prefs)
        val exported = requireNotNull(ConsoleJson.parseObject(json))
        assertFalse(json.contains("hidden"))
        assertFalse(exported.containsKey("mcpHeadersJson"))
        ConsoleSecrets.KEYS.forEach { assertFalse(exported.containsKey(it)) }
        assertEquals("https://service.example/v1", exported["baseUrl"])
        assertEquals("https://mcp.example/path", exported["mcpEndpoint"])
        val profiles = exported["providerProfiles"] as List<*>
        assertEquals(2, profiles.size)
        for (entry in profiles) {
            val fields = entry as Map<*, *>
            assertEquals(setOf("name", "model", "apiProtocol", "baseUrl"), fields.keys)
            assertEquals("https://service.example/v1", fields["baseUrl"])
            assertEquals("model-a", fields["model"])
        }
        assertEquals(before, AgentPreferencesSettingsPort(prefs).snapshot())
        assertEquals(profile, prefs.providerProfiles().profiles.first())
    }

    @Test
    fun clearMemoryWipesOnlyAgentMemoryWithoutResettingPreferences() {
        val prefsStore = FakeSharedPreferences()
        val prefs = AgentPreferences(prefsStore).apply {
            baseUrl = "https://custom.example.com/v1"
            apiKey = "sk-keep-me"
            modelName = "custom-model"
        }
        val memStore = FakeSharedPreferences()
        val memCtx = MemoryContext(memStore)
        val memory = AgentMemory(memCtx)
        memory.addEntry("记住我喜欢简洁输出")
        memStore.edit().putString("long_term_notes", "旧笔记").apply()
        assertEquals(listOf("记住我喜欢简洁输出", "旧笔记"), memory.listEntries().map { it.content })

        ConsoleBridge.clearMemory(memCtx, prefs)

        assertEquals("清空记忆绝不能抹掉 baseUrl", "https://custom.example.com/v1", prefs.baseUrl)
        assertEquals("清空记忆绝不能抹掉 apiKey", "sk-keep-me", prefs.apiKey)
        assertEquals("清空记忆绝不能抹掉 modelName", "custom-model", prefs.modelName)
        assertTrue("AgentMemory 结构化条目必须清空", AgentMemory(memCtx).listEntries().isEmpty())
        assertEquals("AgentMemory 长笔记必须清空", "", AgentMemory(memCtx).longTermNotes)
    }

    @Test
    fun editRespectsTheConfiguredLengthAndRejectsDuplicatesWithoutReportingAMissingId() {
        val memory = AgentMemory(MemoryContext(FakeSharedPreferences()))
        val prefs = AgentPreferences(FakeSharedPreferences()).apply { memoryMaxFactLength = 40 }
        val api = buildApi(memory = AgentMemoryConsolePort(memory, prefs))
        val saved = memory.addEntry("manual")!!
        memory.rememberFact("tool", AgentPreferences.MAX_MEMORY_FACTS)
        fun edit(id: String, value: String) = api.handle(request("POST", "/api/memory",
            ConsoleJson.write(mapOf("id" to id, "content" to value))))
        assertEquals(400, edit(saved.id, "x".repeat(41)).status)
        assertEquals(400, edit(saved.id, "TOOL!").status)
        assertEquals(404, edit("missing", "short").status)
        assertEquals(listOf("manual", "tool"), memory.facts())
        assertEquals(200, edit(saved.id, "x".repeat(40)).status)
        assertEquals(listOf("x".repeat(40), "tool"), memory.facts())
    }

    @Test
    fun refreshModelsMarksCatalogFromRemoteTrueOnSuccessOnly() {
        val prefs = AgentPreferences(FakeSharedPreferences())
        assertFalse(prefs.modelCatalogFromRemote)

        val failMsg = ConsoleBridge.refreshModels(prefs) { _, _ -> -1L to emptyList() }
        assertTrue(failMsg.contains("失败"))
        assertFalse("拉取失败时不得把内置清单标为远端实拉", prefs.modelCatalogFromRemote)

        val okMsg = ConsoleBridge.refreshModels(prefs) { _, _ -> 25L to listOf("gpt-4o", "o3-mini") }
        assertTrue(okMsg.contains("2"))
        assertEquals("gpt-4o,o3-mini", prefs.cachedRemoteModels)
        assertTrue("拉取成功后必须标记 modelCatalogFromRemote = true", prefs.modelCatalogFromRemote)
    }

    // 5. ConsoleProviderProfiles v2 保留 apiProtocol / apiKeys / customHeadersJson / proxyUrl

    @Test
    fun providerProfilesV2PreservesProtocolKeysHeadersAndProxy() {
        val existing = ProviderProfileBook(
            profiles = listOf(
                ProviderProfile(
                    id = "p1",
                    name = "主站点",
                    baseUrl = "https://old.example.com",
                    apiKey = "sk-old",
                    modelName = "claude-sonnet-4",
                    apiProtocol = "anthropic_messages",
                    apiKeys = listOf("sk-old", "sk-backup"),
                    customHeadersJson = """{"x-app":"wrist"}""",
                    proxyUrl = "http://127.0.0.1:7890",
                )
            ),
            activeProfileId = "p1",
        )

        val updatedFromV2Row = rebuildProviderBookFromWebRows(
            entries = listOf(
                mapOf(
                    "name" to "主站点",
                    "baseUrl" to "https://new.example.com",
                    "model" to "claude-opus-4",
                    "apiProtocol" to "anthropic_messages",
                    "apiKeys" to listOf("sk-k1", "sk-k2"),
                    "customHeadersJson" to """{"x-ver":"2"}""",
                    "proxyUrl" to "http://10.0.0.2:8080",
                ),
                mapOf(
                    "name" to "新站点",
                    "baseUrl" to "https://gemini.example.com",
                    "model" to "gemini-2.5-pro",
                    "apiProtocol" to "gemini_native",
                    "apiKeys" to listOf("gm-1"),
                    "customHeadersJson" to """{"x-g":"1"}""",
                    "proxyUrl" to "socks5://127.0.0.1:1080",
                ),
            ),
            existing = existing,
            newId = { "p-new" },
            fallbackApiKey = "sk-fallback",
        )
        assertNotNull(updatedFromV2Row)
        val first = updatedFromV2Row!!.profiles[0]
        assertEquals("anthropic_messages", first.apiProtocol)
        assertEquals(listOf("sk-k1", "sk-k2"), first.apiKeys)
        assertEquals("""{"x-ver":"2"}""", first.customHeadersJson)
        assertEquals("http://10.0.0.2:8080", first.proxyUrl)

        val second = updatedFromV2Row.profiles[1]
        assertEquals("gemini_native", second.apiProtocol)
        assertEquals(listOf("gm-1"), second.apiKeys)
        assertEquals("""{"x-g":"1"}""", second.customHeadersJson)
        assertEquals("socks5://127.0.0.1:1080", second.proxyUrl)

        // 若网页行未带 v2 字段（兼容旧客户端行），应沿用既有配置而非清零
        val legacyRowBook = rebuildProviderBookFromWebRows(
            entries = listOf(
                mapOf("name" to "主站点", "baseUrl" to "https://old.example.com", "model" to "claude-sonnet-4")
            ),
            existing = existing,
            newId = { "p-new" },
            fallbackApiKey = "sk-fallback",
        )
        assertNotNull(legacyRowBook)
        val kept = legacyRowBook!!.profiles[0]
        assertEquals("anthropic_messages", kept.apiProtocol)
        assertEquals(listOf("sk-old", "sk-backup"), kept.apiKeys)
        assertEquals("""{"x-app":"wrist"}""", kept.customHeadersJson)
        assertEquals("http://127.0.0.1:7890", kept.proxyUrl)
    }

    private companion object {
        const val TOKEN = "1234"
    }
}
