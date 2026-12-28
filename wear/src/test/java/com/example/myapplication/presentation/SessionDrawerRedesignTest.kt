package com.example.myapplication.presentation

import com.example.myapplication.agent.ApiProtocol
import com.example.myapplication.agent.ModelConfig
import com.example.myapplication.presentation.ui.DrawerCapabilityTag
import com.example.myapplication.presentation.ui.DrawerModelPresenter
import com.example.myapplication.presentation.ui.DrawerTaskState
import com.example.myapplication.presentation.ui.brand.BrandId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionDrawerRedesignTest {

    @Test
    fun resolveBrandPrefersModelIdOverUnrelatedActiveBaseUrl() {
        val brand = DrawerModelPresenter.resolveBrand(
            modelId = "gpt-4o",
            config = null,
            baseUrl = "https://api.deepseek.com/v1",
            isActiveModel = false,
        )
        assertEquals(BrandId.OPENAI, brand)

        val unknownOnOtherHost = DrawerModelPresenter.resolveBrand(
            modelId = "acme-custom-v1",
            config = ModelConfig(id = "acme-custom-v1", protocol = ApiProtocol.OPENAI_CHAT),
            baseUrl = "https://api.deepseek.com/v1",
            isActiveModel = false,
        )
        assertEquals(BrandId.UNKNOWN, unknownOnOtherHost)

        val activeFallback = DrawerModelPresenter.resolveBrand(
            modelId = "acme-custom-v1",
            config = null,
            baseUrl = "https://api.deepseek.com/v1",
            isActiveModel = true,
        )
        assertEquals(BrandId.DEEPSEEK, activeFallback)
    }

    @Test
    fun resolveBrandFallsBackToExplicitNonGenericProtocol() {
        assertEquals(
            BrandId.ANTHROPIC,
            DrawerModelPresenter.resolveBrand(
                modelId = "proxy-sonnet",
                config = ModelConfig(id = "proxy-sonnet", protocol = ApiProtocol.ANTHROPIC_MESSAGES),
            ),
        )
        assertEquals(
            BrandId.GEMINI,
            DrawerModelPresenter.resolveBrand(
                modelId = "proxy-flash",
                config = ModelConfig(id = "proxy-flash", protocol = ApiProtocol.GEMINI_NATIVE),
            ),
        )
        assertEquals(
            BrandId.OPENAI,
            DrawerModelPresenter.resolveBrand(
                modelId = "proxy-resp",
                config = ModelConfig(id = "proxy-resp", protocol = ApiProtocol.OPENAI_RESPONSES),
            ),
        )
    }

    @Test
    fun badgeFallsBackToUppercaseInitialWhenBrandIsUnknown() {
        val unknown = DrawerModelPresenter.badgeOf(modelId = "acme/nova-pro", displayLabel = "Nova Pro")
        assertEquals(BrandId.UNKNOWN, unknown.brand)
        assertFalse(unknown.useBrandMark)
        assertEquals("N", unknown.initial)

        val blank = DrawerModelPresenter.badgeOf(modelId = "", displayLabel = "")
        assertEquals("?", blank.initial)

        val known = DrawerModelPresenter.badgeOf(modelId = "deepseek-reasoner")
        assertEquals(BrandId.DEEPSEEK, known.brand)
        assertTrue(known.useBrandMark)
    }

    @Test
    fun capabilityTagsReflectOnlyExplicitTrueConfigFlags() {
        assertEquals(emptyList<DrawerCapabilityTag>(), DrawerModelPresenter.capabilityTags(null))
        assertEquals(
            emptyList<DrawerCapabilityTag>(),
            DrawerModelPresenter.capabilityTags(ModelConfig(id = "gpt-4o")),
        )
        val full = ModelConfig(
            id = "custom-model",
            supportsVision = true,
            supportsThinking = true,
            supportsToolCall = true,
        )
        assertEquals(
            listOf(DrawerCapabilityTag.VISION, DrawerCapabilityTag.THINKING, DrawerCapabilityTag.TOOLS),
            DrawerModelPresenter.capabilityTags(full),
        )
        val partial = ModelConfig(
            id = "custom-model",
            supportsVision = false,
            supportsThinking = true,
            supportsToolCall = null,
        )
        assertEquals(
            listOf(DrawerCapabilityTag.THINKING),
            DrawerModelPresenter.capabilityTags(partial),
        )
    }

    @Test
    fun formatContextWindowAndProjectModelStayAccurate() {
        assertNull(DrawerModelPresenter.formatContextWindow(null))
        assertNull(DrawerModelPresenter.formatContextWindow(0))
        assertEquals("128K", DrawerModelPresenter.formatContextWindow(128_000))
        assertEquals("1M", DrawerModelPresenter.formatContextWindow(1_000_000))
        assertEquals("1.5M", DrawerModelPresenter.formatContextWindow(1_500_000))

        val meta = DrawerModelPresenter.projectModel(
            modelId = "claude-sonnet-4",
            config = ModelConfig(
                id = "claude-sonnet-4",
                displayName = "Sonnet Fast",
                protocol = ApiProtocol.ANTHROPIC_MESSAGES,
                supportsVision = true,
                contextWindowTokens = 200_000,
            ),
        )
        assertEquals("Sonnet Fast", meta.displayLabel)
        assertTrue(meta.showSecondaryId)
        assertEquals(BrandId.ANTHROPIC, meta.badge.brand)
        assertEquals(listOf(DrawerCapabilityTag.VISION), meta.capabilities)
        assertEquals("200K", meta.contextLabel)
    }

    @Test
    fun heroStatusSummaryPrioritizesWaitingApprovalOverRunningAndIdle() {
        val idle = DrawerModelPresenter.heroStatusSummary(sessionCount = 3, liveTaskCount = 0, waitingApprovalCount = 0)
        assertEquals(DrawerTaskState.IDLE, idle.taskState)
        assertEquals(3, idle.sessionCount)

        val running = DrawerModelPresenter.heroStatusSummary(sessionCount = 4, liveTaskCount = 2, waitingApprovalCount = 0)
        assertEquals(DrawerTaskState.RUNNING, running.taskState)

        val waiting = DrawerModelPresenter.heroStatusSummary(sessionCount = 4, liveTaskCount = 2, waitingApprovalCount = 1)
        assertEquals(DrawerTaskState.WAITING_APPROVAL, waiting.taskState)
    }
}
