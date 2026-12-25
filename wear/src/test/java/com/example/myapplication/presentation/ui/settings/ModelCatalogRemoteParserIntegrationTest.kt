package com.example.myapplication.presentation.ui.settings

import com.example.myapplication.agent.ApiProtocol
import com.example.myapplication.agent.ModelConfig
import com.example.myapplication.agent.ModelConfigBook
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ModelCatalogRemoteParserIntegrationTest {

    @Test
    fun defaultFetcherParsesOpenAiDataWithCapabilitiesAndLimits() = runTest {
        val body = """
            {
              "data": [
                {
                  "id": "gpt-4o-mini",
                  "context_length": 128000,
                  "capabilities": {
                    "tool_call": true,
                    "vision": true,
                    "thinking": false,
                    "thinking_budget_tokens": 2048
                  }
                }
              ]
            }
        """.trimIndent()
        val fetcher = ModelCatalogFetcher(
            transport = ModelListTransport { _, _, _ ->
                ModelListResponse(200, "application/json", body)
            },
            clock = { 10L },
        )

        val outcome = fetcher.fetch("https://api.openai.com", "sk-test") as ModelFetchOutcome.Success

        assertEquals(listOf("gpt-4o-mini"), outcome.modelIds)
        assertEquals(1, outcome.modelEntries.size)
        val caps = outcome.modelEntries.single().capabilities
        assertNotNull(caps)
        assertTrue(caps!!.supportsToolCall)
        assertTrue(caps.supportsVision)
        assertFalse(caps.supportsThinking)
        assertEquals(128_000, caps.contextWindowTokens)
        assertEquals(2_048, caps.thinkingBudgetTokens)
    }

    @Test
    fun defaultFetcherParsesGeminiNativeModelsArrayAndStripsPrefix() = runTest {
        val body = """
            {
              "models": [
                {
                  "name": "models/gemini-2.5-pro",
                  "inputTokenLimit": 1048576
                },
                {
                  "name": "models/gemini-2.5-flash",
                  "inputTokenLimit": 1048576,
                  "supports_thinking": true
                }
              ]
            }
        """.trimIndent()
        val fetcher = ModelCatalogFetcher(
            transport = ModelListTransport { _, _, _ ->
                ModelListResponse(200, "application/json", body)
            },
            clock = { 0L },
        )

        val outcome = fetcher.fetch("https://generativelanguage.googleapis.com/v1beta#", "k") as ModelFetchOutcome.Success

        assertEquals(listOf("gemini-2.5-pro", "gemini-2.5-flash"), outcome.modelIds)
        assertEquals(outcome.modelIds, JsonModelListParser.parse(body))
        val proCaps = outcome.modelEntries.first().capabilities!!
        assertTrue(proCaps.supportsVision)
        assertTrue(proCaps.supportsToolCall)
        assertEquals(1_048_576, proCaps.contextWindowTokens)
        assertTrue(outcome.modelEntries[1].capabilities!!.supportsThinking)
    }

    @Test
    fun defaultFetcherParsesSupportedParametersAndArchitectureModalities() = runTest {
        val body = """
            {
              "data": [
                {
                  "id": "custom/omni-model",
                  "supported_parameters": ["tools", "reasoning"],
                  "architecture": {"input_modalities": ["text", "image"]},
                  "context_window": 65536,
                  "thinking_budget": 4096
                }
              ]
            }
        """.trimIndent()
        val fetcher = ModelCatalogFetcher(
            transport = ModelListTransport { _, _, _ ->
                ModelListResponse(200, "application/json", body)
            },
            clock = { 0L },
        )

        val outcome = fetcher.fetch("https://openrouter.ai/api/v1", "k") as ModelFetchOutcome.Success
        val caps = outcome.modelEntries.single().capabilities!!

        assertTrue(caps.supportsToolCall)
        assertTrue(caps.supportsVision)
        assertTrue(caps.supportsThinking)
        assertEquals(65_536, caps.contextWindowTokens)
        assertEquals(4_096, caps.thinkingBudgetTokens)
    }

    @Test
    fun malformedJsonProducesEmptyParseAndNonJsonFailure() = runTest {
        assertTrue(JsonModelListParser.parse("{not-json").isEmpty())
        val fetcher = ModelCatalogFetcher(
            transport = ModelListTransport { _, _, _ ->
                ModelListResponse(200, "application/json", "{not-json")
            },
            clock = { 0L },
        )

        val outcome = fetcher.fetch("https://api.example.com", "k") as ModelFetchOutcome.Failure

        assertEquals(ModelFetchFailure.NON_JSON, outcome.reason)
    }

    @Test
    fun mergeFetchedCapabilitiesFillsNullsWithoutOverwritingExplicitUserValues() {
        val body = """
            {
              "data": [
                {
                  "id": "existing-model",
                  "context_length": 200000,
                  "capabilities": {
                    "tool_call": true,
                    "vision": true,
                    "thinking": true,
                    "thinking_budget_tokens": 8192
                  }
                },
                {
                  "id": "new-model",
                  "context_length": 32768,
                  "capabilities": {
                    "tool_call": true,
                    "vision": false,
                    "thinking": true,
                    "thinking_budget_tokens": 2048
                  }
                }
              ]
            }
        """.trimIndent()
        val entries = RemoteModelCatalogParser.parse(body)
        val initial = ModelConfigBook(
            configs = listOf(
                ModelConfig(
                    id = "existing-model",
                    displayName = "My Model",
                    protocol = ApiProtocol.ANTHROPIC_MESSAGES,
                    supportsToolCall = false,
                    supportsVision = null,
                    supportsThinking = false,
                    thinkingBudgetTokens = 1024,
                    contextWindowTokens = null,
                    maxOutputTokensOverride = 4096,
                    temperatureOverride = 0.3,
                ),
            ),
        )

        val merged = mergeFetchedCapabilities(initial, entries)
        val existing = merged.findById("existing-model")!!
        val created = merged.findById("new-model")!!

        assertEquals("My Model", existing.displayName)
        assertEquals(ApiProtocol.ANTHROPIC_MESSAGES, existing.protocol)
        assertEquals(false, existing.supportsToolCall)
        assertEquals(true, existing.supportsVision)
        assertEquals(false, existing.supportsThinking)
        assertEquals(1024, existing.thinkingBudgetTokens)
        assertEquals(200_000, existing.contextWindowTokens)
        assertEquals(4096, existing.maxOutputTokensOverride)
        assertEquals(0.3, existing.temperatureOverride!!, 1e-6)

        assertEquals(true, created.supportsToolCall)
        assertEquals(false, created.supportsVision)
        assertEquals(true, created.supportsThinking)
        assertEquals(2048, created.thinkingBudgetTokens)
        assertEquals(32_768, created.contextWindowTokens)
    }
}
