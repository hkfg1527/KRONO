package com.example.myapplication.presentation.ui.brand

import com.example.myapplication.agent.ApiProtocol
import com.example.myapplication.agent.ModelConfig
import com.example.myapplication.presentation.ui.DrawerModelPresenter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BrandIdTest {

    @Test
    fun fromModelFirstOverridesProxyHost() {
        assertEquals(BrandId.ANTHROPIC, BrandId.fromModelFirst("claude-3-5", "https://api.deepseek.com/v1"))
        assertEquals(BrandId.OPENAI, BrandId.fromModelFirst("gpt-4o", "https://dashscope.aliyuncs.com/compatible-mode/v1"))
        assertEquals(BrandId.ANTHROPIC, BrandId.fromModelFirst("CLAUDE-3-7-SONNET", "https://API.DEEPSEEK.COM/v1"))
        assertEquals(BrandId.OPENAI, BrandId.fromModelFirst("openai/gpt-4.1", "https://api.moonshot.cn/v1"))
        assertEquals(BrandId.GEMINI, BrandId.fromModelFirst("google/gemini-2.5-pro", "https://api.openai.com/v1"))
        assertEquals(BrandId.QWEN, BrandId.fromModelFirst("qwen2.5-coder", "https://api.deepseek.com/v1"))
    }

    @Test
    fun fromModelFirstFallsBackToHostWhenModelIsBlankOrUnknown() {
        assertEquals(BrandId.DEEPSEEK, BrandId.fromModelFirst("", "https://api.deepseek.com/v1"))
        assertEquals(BrandId.KIMI, BrandId.fromModelFirst("   ", "https://api.moonshot.cn/v1"))
        assertEquals(BrandId.QWEN, BrandId.fromModelFirst("custom-proxy-model", "https://dashscope.aliyuncs.com/v1"))
        assertEquals(BrandId.OLLAMA, BrandId.fromModelFirst("local-ft", "http://127.0.0.1:11434/v1"))
        assertEquals(BrandId.UNKNOWN, BrandId.fromModelFirst("custom", "https://gw.internal/proxy/api.anthropic.com"))
    }

    @Test
    fun fromModelFirstReturnsUnknownWhenNeitherMatches() {
        assertEquals(BrandId.UNKNOWN, BrandId.fromModelFirst("acme-2-turbo", "https://acme.internal/v1"))
        assertEquals(BrandId.UNKNOWN, BrandId.fromModelFirst("", ""))
        assertEquals(BrandId.UNKNOWN, BrandId.fromModelFirst("   ", "   "))
    }

    @Test
    fun endpointMatchingAcceptsOfficialDomainsAndTheirSubdomains() {
        assertEquals(BrandId.OPENAI, BrandId.fromEndpoint("https://api.openai.com/v1"))
        assertEquals(BrandId.OPENAI, BrandId.fromEndpoint("https://tenant.openai.azure.com/v1"))
        assertEquals(BrandId.GEMINI, BrandId.fromEndpoint("https://generativelanguage.googleapis.com/v1beta"))
        assertEquals(BrandId.OLLAMA, BrandId.fromEndpoint("http://localhost:11434/v1"))
        assertEquals(BrandId.OLLAMA, BrandId.fromEndpoint("http://127.0.0.1:11434/v1"))
    }

    @Test
    fun endpointMatchingRejectsLookalikeDomainsAndProviderNamesInPaths() {
        val lookalikes = listOf(
            "https://not-openai.example/v1",
            "https://evil-googleapis.example/v1",
            "https://openai.example/v1",
            "https://gateway.internal/proxy/api.anthropic.com",
            "https://storage.googleapis.com/v1",
            "https://console.google.com/v1",
            "https://console.aliyuncs.com/v1",
        )
        for (endpoint in lookalikes) {
            assertEquals(endpoint, BrandId.UNKNOWN, BrandId.fromEndpoint(endpoint))
            assertEquals(endpoint, BrandId.UNKNOWN, BrandId.fromModelFirst("custom-proxy-model", endpoint))
        }
        assertEquals(
            BrandId.ANTHROPIC,
            BrandId.fromModelFirst("claude-3-5", "https://not-openai.example/v1"),
        )
        assertEquals(
            BrandId.GEMINI,
            BrandId.fromEndpoint("https://us-central1-aiplatform.googleapis.com/v1"),
        )
    }

    @Test
    fun endpointMatchingSupportsRegionalVertexAndDashScopeDomainsWithoutBroadCloudMatches() {
        assertEquals(BrandId.GEMINI, BrandId.fromEndpoint("https://us-central1-aiplatform.googleapis.com/v1"))
        assertEquals(BrandId.QWEN, BrandId.fromEndpoint("https://dashscope-intl.aliyuncs.com/compatible-mode/v1"))
        assertEquals(BrandId.QWEN, BrandId.fromEndpoint("https://dashscope-us.aliyuncs.com/compatible-mode/v1"))
        assertEquals(BrandId.QWEN, BrandId.fromEndpoint("https://cn-hongkong.dashscope.aliyuncs.com/compatible-mode/v1"))
        assertEquals(BrandId.UNKNOWN, BrandId.fromEndpoint("https://ecs.aliyuncs.com/v1"))
    }

    @Test
    fun fromEndpointRemainsHostFirst() {
        assertEquals(BrandId.DEEPSEEK, BrandId.fromEndpoint("https://api.deepseek.com/v1", "claude-3-5"))
        assertEquals(BrandId.OPENAI, BrandId.fromEndpoint("https://my-gw.internal/v1", "gpt-4o"))
    }

    @Test
    fun allKnownBrandsHaveDistinctOfficialResAndPreferredMarkResFallsBackForUnknown() {
        val known = BrandId.entries.filter { it != BrandId.UNKNOWN }
        assertEquals(10, known.size)
        for (brand in known) {
            assertNotEquals("${brand.name} must define officialRes", 0, brand.officialRes)
            assertEquals("${brand.name} preferredMarkRes should use officialRes", brand.officialRes, brand.preferredMarkRes)
        }
        assertEquals(10, known.map { it.officialRes }.toSet().size)
        assertEquals(0, BrandId.UNKNOWN.officialRes)
        assertNotEquals(0, BrandId.UNKNOWN.markRes)
        assertEquals(BrandId.UNKNOWN.markRes, BrandId.UNKNOWN.preferredMarkRes)
    }

    @Test
    fun darkOfficialVectorsFlagLightBackingForContrast() {
        val needsBacking = setOf(BrandId.ANTHROPIC, BrandId.GROK, BrandId.KIMI, BrandId.OLLAMA)
        for (brand in BrandId.entries) {
            assertEquals(
                "${brand.name} light backing expectation mismatch",
                brand in needsBacking,
                brand.officialNeedsLightBacking,
            )
        }
    }

    @Test
    fun badgeOfUsesModelFirstThenDisplayLabelThenProtocolThenHost() {
        val modelWins = DrawerModelPresenter.badgeOf(
            modelId = "claude-3-5",
            displayLabel = "DeepSeek Alias",
            baseUrl = "https://api.deepseek.com/v1",
        )
        assertEquals(BrandId.ANTHROPIC, modelWins.brand)
        assertTrue(modelWins.useBrandMark)

        val labelFallback = DrawerModelPresenter.badgeOf(
            modelId = "custom-proxy",
            displayLabel = "GPT-4o Relay",
            baseUrl = "https://api.deepseek.com/v1",
        )
        assertEquals(BrandId.OPENAI, labelFallback.brand)
        assertTrue(labelFallback.useBrandMark)

        val protocolFallback = DrawerModelPresenter.badgeOf(
            modelId = "custom-proxy",
            displayLabel = "Relay Model",
            config = ModelConfig(id = "custom-proxy", protocol = ApiProtocol.GEMINI_NATIVE),
            baseUrl = "https://api.deepseek.com/v1",
        )
        assertEquals(BrandId.GEMINI, protocolFallback.brand)
        assertTrue(protocolFallback.useBrandMark)

        val hostFallback = DrawerModelPresenter.badgeOf(
            modelId = "custom-proxy",
            displayLabel = "Relay Model",
            baseUrl = "https://api.deepseek.com/v1",
        )
        assertEquals(BrandId.DEEPSEEK, hostFallback.brand)
        assertTrue(hostFallback.useBrandMark)

        val unknown = DrawerModelPresenter.badgeOf(
            modelId = "acme/nova-pro",
            displayLabel = "Nova Pro",
            baseUrl = "",
        )
        assertEquals(BrandId.UNKNOWN, unknown.brand)
        assertFalse(unknown.useBrandMark)
        assertEquals("N", unknown.initial)
    }
}
