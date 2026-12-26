package com.example.myapplication.presentation.ui.settings

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import com.example.myapplication.agent.ToolDefinition
import com.example.myapplication.agent.ToolPermissionRule
import com.example.myapplication.agent.contract.SecurityMode
import com.example.myapplication.agent.mcp.McpRegisteredTool
import com.example.myapplication.agent.mcp.McpRemoteTool
import com.example.myapplication.agent.mcp.McpJson
import com.example.myapplication.presentation.ui.theme.WearMaterialTheme
import com.example.myapplication.readProjectFile
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "zh-rCN-w233dp-h233dp-round-mdpi")
class CurrentCapabilitiesPageTest {
    @get:Rule val compose = createComposeRule()

    private fun toolDef(name: String) = ToolDefinition(
        name = name,
        description = "desc",
        parametersSchema = JSONObject().apply { put("type", "object") },
    )

    private val richSnapshot = CurrentCapabilitiesSnapshot(
        detached = false,
        supportsTools = true,
        catalog = listOf(
            CapabilityCatalogEntry("device", CapabilityCategory.DEVICE, ToolPermissionRule.ALLOW),
            CapabilityCatalogEntry("run_shell", CapabilityCategory.OTHER, ToolPermissionRule.ASK),
        ),
        directory = listOf(
            CapabilityDirectoryItem(
                entry = CapabilityCatalogEntry("device", CapabilityCategory.DEVICE, ToolPermissionRule.ALLOW),
                source = CapabilitySource.BUILTIN,
                inModelCatalog = true,
                runtimeState = CapabilityRuntimeState.EXPOSED,
                effectiveRule = ToolPermissionRule.ALLOW,
                requiresApprovalAlways = false,
            ),
            CapabilityDirectoryItem(
                entry = CapabilityCatalogEntry("run_shell", CapabilityCategory.OTHER, ToolPermissionRule.ASK),
                source = CapabilitySource.BUILTIN,
                inModelCatalog = true,
                runtimeState = CapabilityRuntimeState.RESTRICTED,
                effectiveRule = ToolPermissionRule.ASK,
                requiresApprovalAlways = true,
            ),
            CapabilityDirectoryItem(
                entry = CapabilityCatalogEntry("web_search", CapabilityCategory.SEARCH, ToolPermissionRule.DENY),
                source = CapabilitySource.BUILTIN,
                inModelCatalog = false,
                runtimeState = CapabilityRuntimeState.RESTRICTED,
                effectiveRule = ToolPermissionRule.DENY,
                requiresApprovalAlways = false,
                unavailableReason = CapabilityUnavailableReason.POLICY_DENY,
            ),
            CapabilityDirectoryItem(
                entry = CapabilityCatalogEntry("vibrate_device", CapabilityCategory.DEVICE, null),
                source = CapabilitySource.BUILTIN,
                inModelCatalog = false,
                runtimeState = CapabilityRuntimeState.DISABLED,
                effectiveRule = ToolPermissionRule.ALLOW,
                requiresApprovalAlways = false,
                unavailableReason = CapabilityUnavailableReason.TOGGLE_DISABLED,
            ),
        ),
    )

    private fun scrollToTag(tag: String) {
        compose.onNode(hasScrollAction()).performScrollToNode(hasTestTag(tag))
    }

    private fun scrollToText(text: String) {
        compose.onNode(hasScrollAction()).performScrollToNode(hasText(text))
    }

    @Test
    fun exposedToolShowsPolicyRuleAndApprovalRequirement() {
        compose.setContent {
            WearMaterialTheme {
                CurrentCapabilitiesDirectoryContent(
                    uiState = CurrentCapabilitiesUiState(CurrentCapabilitiesLoadPhase.READY, richSnapshot),
                    selectedFilter = CapabilityDirectoryFilter.ALL,
                    onSelectFilter = {},
                    onRefresh = {},
                    onBack = {},
                )
            }
        }

        scrollToTag(CAPABILITIES_SUMMARY_TAG)
        compose.onNodeWithTag(CAPABILITIES_SUMMARY_TAG).assertExists()
        compose.onNodeWithText("已暴露 2 · 受限 2 · 已禁用 1").assertExists()
        scrollToTag(CAPABILITIES_TOOL_CARD_PREFIX + "device")
        compose.onNodeWithTag(CAPABILITIES_TOOL_CARD_PREFIX + "device").assertExists()
        compose.onNodeWithText("当前已暴露 · 可调用").assertExists()
        compose.onNodeWithText("策略：允许覆写 · ALLOW · 按策略放行").assertExists()
        scrollToTag(CAPABILITIES_TOOL_CARD_PREFIX + "run_shell")
        compose.onNodeWithTag(CAPABILITIES_TOOL_CARD_PREFIX + "run_shell").assertExists()
        compose.onNodeWithText("当前已暴露 · 受审批约束").assertExists()
        compose.onNodeWithText("策略：询问覆写 · ASK · 强制每次审批").assertExists()
    }

    @Test
    fun disabledAndUnavailableToolsShowHonestReasons() {
        compose.setContent {
            WearMaterialTheme {
                CurrentCapabilitiesDirectoryContent(
                    uiState = CurrentCapabilitiesUiState(CurrentCapabilitiesLoadPhase.READY, richSnapshot),
                    selectedFilter = CapabilityDirectoryFilter.ALL,
                    onSelectFilter = {},
                    onRefresh = {},
                    onBack = {},
                )
            }
        }

        scrollToTag(CAPABILITIES_TOOL_CARD_PREFIX + "web_search")
        compose.onNodeWithTag(CAPABILITIES_TOOL_CARD_PREFIX + "web_search").assertExists()
        compose.onNodeWithText("不可用 · 已阻断").assertExists()
        compose.onNodeWithText("原因：被单工具策略拒绝（DENY）").assertExists()
        scrollToTag(CAPABILITIES_TOOL_CARD_PREFIX + "vibrate_device")
        compose.onNodeWithTag(CAPABILITIES_TOOL_CARD_PREFIX + "vibrate_device").assertExists()
        compose.onNodeWithText("已禁用").assertExists()
        compose.onNodeWithText("原因：对应设置开关已关闭").assertExists()
    }

    @Test
    fun filterSwitchingHidesNonMatchingTools() {
        compose.setContent {
            WearMaterialTheme {
                var filter by remember { mutableStateOf(CapabilityDirectoryFilter.ALL) }
                CurrentCapabilitiesDirectoryContent(
                    uiState = CurrentCapabilitiesUiState(CurrentCapabilitiesLoadPhase.READY, richSnapshot),
                    selectedFilter = filter,
                    onSelectFilter = { filter = it },
                    onRefresh = {},
                    onBack = {},
                )
            }
        }

        scrollToTag(CAPABILITIES_FILTER_ALL_TAG)
        compose.onNodeWithTag(CAPABILITIES_FILTER_ALL_TAG).assertIsSelected()
        compose.onNodeWithTag(CAPABILITIES_FILTER_EXPOSED_TAG).assertIsNotSelected()

        scrollToTag(CAPABILITIES_FILTER_DISABLED_TAG)
        compose.onNodeWithTag(CAPABILITIES_FILTER_DISABLED_TAG).performClick()
        compose.waitForIdle()
        compose.onNodeWithTag(CAPABILITIES_FILTER_DISABLED_TAG).assertIsSelected()
        scrollToTag(CAPABILITIES_TOOL_CARD_PREFIX + "vibrate_device")
        compose.onNodeWithTag(CAPABILITIES_TOOL_CARD_PREFIX + "vibrate_device").assertExists()
        compose.onNodeWithTag(CAPABILITIES_TOOL_CARD_PREFIX + "device").assertDoesNotExist()
        compose.onNodeWithTag(CAPABILITIES_TOOL_CARD_PREFIX + "run_shell").assertDoesNotExist()
        compose.onNodeWithTag(CAPABILITIES_TOOL_CARD_PREFIX + "web_search").assertDoesNotExist()

        scrollToTag(CAPABILITIES_FILTER_EXPOSED_TAG)
        compose.onNodeWithTag(CAPABILITIES_FILTER_EXPOSED_TAG).performClick()
        compose.waitForIdle()
        compose.onNodeWithTag(CAPABILITIES_FILTER_EXPOSED_TAG).assertIsSelected()
        scrollToTag(CAPABILITIES_TOOL_CARD_PREFIX + "device")
        compose.onNodeWithTag(CAPABILITIES_TOOL_CARD_PREFIX + "device").assertExists()
        scrollToTag(CAPABILITIES_TOOL_CARD_PREFIX + "run_shell")
        compose.onNodeWithTag(CAPABILITIES_TOOL_CARD_PREFIX + "run_shell").assertExists()
        compose.onNodeWithTag(CAPABILITIES_TOOL_CARD_PREFIX + "vibrate_device").assertDoesNotExist()
        compose.onNodeWithTag(CAPABILITIES_TOOL_CARD_PREFIX + "web_search").assertDoesNotExist()

        scrollToTag(CAPABILITIES_FILTER_RESTRICTED_TAG)
        compose.onNodeWithTag(CAPABILITIES_FILTER_RESTRICTED_TAG).performClick()
        compose.waitForIdle()
        scrollToTag(CAPABILITIES_TOOL_CARD_PREFIX + "run_shell")
        compose.onNodeWithTag(CAPABILITIES_TOOL_CARD_PREFIX + "run_shell").assertExists()
        scrollToTag(CAPABILITIES_TOOL_CARD_PREFIX + "web_search")
        compose.onNodeWithTag(CAPABILITIES_TOOL_CARD_PREFIX + "web_search").assertExists()
        compose.onNodeWithTag(CAPABILITIES_TOOL_CARD_PREFIX + "device").assertDoesNotExist()
        compose.onNodeWithTag(CAPABILITIES_TOOL_CARD_PREFIX + "vibrate_device").assertDoesNotExist()
    }

    @Test
    fun emptyErrorLoadingAndDetachedStatesRenderHonestly() {
        val stateHolder = mutableStateOf(CurrentCapabilitiesUiState(CurrentCapabilitiesLoadPhase.LOADING))
        compose.setContent {
            WearMaterialTheme {
                CurrentCapabilitiesDirectoryContent(
                    uiState = stateHolder.value,
                    selectedFilter = CapabilityDirectoryFilter.ALL,
                    onSelectFilter = {},
                    onRefresh = {},
                    onBack = {},
                )
            }
        }

        scrollToText("正在加载本地能力快照……")
        compose.onNodeWithText("正在加载本地能力快照……").assertExists()
        compose.onNodeWithText("刷新快照").assertIsNotEnabled()

        stateHolder.value = reduceCurrentCapabilitiesLoad(null, CurrentCapabilitiesLoadResult.Failure)
        compose.waitForIdle()
        scrollToText("无法加载能力快照。")
        compose.onNodeWithText("无法加载能力快照。").assertExists()
        compose.onNodeWithTag(CAPABILITIES_SUMMARY_TAG).assertDoesNotExist()

        stateHolder.value = reduceCurrentCapabilitiesLoad(
            null,
            CurrentCapabilitiesLoadResult.Success(
                CurrentCapabilitiesSnapshot(detached = false, supportsTools = true, catalog = emptyList()),
            ),
        )
        compose.waitForIdle()
        scrollToText("本地模型快照未暴露工具。")
        compose.onNodeWithText("本地模型快照未暴露工具。").assertExists()

        stateHolder.value = reduceCurrentCapabilitiesLoad(
            null,
            CurrentCapabilitiesLoadResult.Success(
                CurrentCapabilitiesSnapshot(detached = true, supportsTools = false, catalog = emptyList()),
            ),
        )
        compose.waitForIdle()
        scrollToText("本地页面不能读取分离 Worker 的清单，不推断其可用状态。")
        compose.onNodeWithText("本地页面不能读取分离 Worker 的清单，不推断其可用状态。").assertExists()
        compose.onNodeWithTag(CAPABILITIES_FILTER_ALL_TAG).assertDoesNotExist()
    }

    @Test
    fun buildDirectoryMarksBlockedDisabledRootAndExpertGatedToolsHonestly() {
        val directory = buildCapabilityDirectory(
            exposedDefinitions = listOf(toolDef("device"), toolDef("fs_read"), toolDef("run_shell")),
            config = CapabilityDirectoryConfig(
                supportsTools = true,
                securityMode = SecurityMode.STANDARD,
                explicitRules = mapOf(
                    "web_search" to ToolPermissionRule.DENY,
                    "monitor" to ToolPermissionRule.DENY,
                    "fs.read" to ToolPermissionRule.ASK,
                ),
                rootAvailable = false,
                toolVibrateEnabled = false,
                providerManagedSearchEnabled = true,
                toolWebSearchEnabled = false,
                subAgentEnabled = true,
                mcpEnabled = true,
                mcpEndpointMatchesSnapshot = true,
                disabledMcpTools = setOf("mcp_echo"),
                cachedMcpTools = listOf(
                    McpRegisteredTool(
                        localName = "mcp_echo",
                        remote = McpRemoteTool(
                            name = "echo",
                            description = "echo",
                            inputSchema = McpJson.Obj(emptyMap()),
                        ),
                    ),
                ),
            ),
        )

        val device = directory.first { it.entry.name == "device" }
        assertTrue(device.inModelCatalog)
        assertEquals(CapabilityRuntimeState.EXPOSED, device.runtimeState)
        assertEquals(ToolPermissionRule.ALLOW, device.effectiveRule)
        assertNull(device.unavailableReason)

        val fsRead = directory.first { it.entry.name == "fs_read" }
        assertTrue(fsRead.inModelCatalog)
        assertEquals(CapabilityRuntimeState.RESTRICTED, fsRead.runtimeState)
        assertEquals(ToolPermissionRule.ASK, fsRead.effectiveRule)

        val runShell = directory.first { it.entry.name == "run_shell" }
        assertTrue(runShell.inModelCatalog)
        assertTrue(runShell.requiresApprovalAlways)
        assertEquals(CapabilityRuntimeState.RESTRICTED, runShell.runtimeState)

        val vibrate = directory.first { it.entry.name == "vibrate_device" }
        assertFalse(vibrate.inModelCatalog)
        assertEquals(CapabilityRuntimeState.DISABLED, vibrate.runtimeState)
        assertEquals(CapabilityUnavailableReason.TOGGLE_DISABLED, vibrate.unavailableReason)

        val webSearch = directory.first { it.entry.name == "web_search" }
        assertFalse(webSearch.inModelCatalog)
        assertEquals(CapabilityUnavailableReason.TOGGLE_DISABLED, webSearch.unavailableReason)

        val monitor = directory.first { it.entry.name == "monitor" }
        assertFalse(monitor.inModelCatalog)
        assertEquals(CapabilityRuntimeState.RESTRICTED, monitor.runtimeState)
        assertEquals(ToolPermissionRule.DENY, monitor.effectiveRule)
        assertEquals(CapabilityUnavailableReason.POLICY_DENY, monitor.unavailableReason)

        val providerSearch = directory.first { it.entry.name == "provider_web_search" }
        assertFalse(providerSearch.inModelCatalog)
        assertEquals(CapabilityUnavailableReason.SEARCH_FALLBACK_DISABLED, providerSearch.unavailableReason)

        val rootDiagnose = directory.first { it.entry.name == "root_diagnose" }
        assertFalse(rootDiagnose.inModelCatalog)
        assertEquals(CapabilityUnavailableReason.ROOT_UNAVAILABLE, rootDiagnose.unavailableReason)

        val subAgent = directory.first { it.entry.name == "run_subagent" }
        assertFalse(subAgent.inModelCatalog)
        assertEquals(CapabilityUnavailableReason.EXPERT_MODE_REQUIRED, subAgent.unavailableReason)

        val mcpEcho = directory.first { it.entry.name == "mcp_echo" }
        assertFalse(mcpEcho.inModelCatalog)
        assertEquals(CapabilitySource.MCP, mcpEcho.source)
        assertEquals(CapabilityRuntimeState.DISABLED, mcpEcho.runtimeState)
        assertEquals(CapabilityUnavailableReason.MCP_TOOL_DISABLED, mcpEcho.unavailableReason)
    }

    @Test
    fun textOnlyModelNeverClaimsAnyToolIsExposed() {
        val directory = buildCapabilityDirectory(
            exposedDefinitions = emptyList(),
            config = CapabilityDirectoryConfig(
                supportsTools = false,
                toolVibrateEnabled = false,
            ),
        )

        assertTrue(directory.none { it.inModelCatalog })
        val vibrate = directory.first { it.entry.name == "vibrate_device" }
        assertEquals(CapabilityUnavailableReason.TOGGLE_DISABLED, vibrate.unavailableReason)
        val runShell = directory.first { it.entry.name == "run_shell" }
        assertEquals(CapabilityUnavailableReason.MODEL_TEXT_ONLY, runShell.unavailableReason)
    }

    @Test
    fun currentCapabilitiesPageUsesOfficialWearM3Only() {
        val source = readProjectFile(
            "src/main/java/com/example/myapplication/presentation/ui/settings/CurrentCapabilitiesPage.kt",
        )
            .replace(Regex("/\\*[\\s\\S]*?\\*/"), " ")
            .replace(Regex("//[^\\n]*"), " ")

        assertFalse("不得使用裸 .clickable()", source.contains(".clickable("))
        assertFalse("不得使用裸 .background()", source.contains(".background("))
        assertFalse("不得使用裸 Surface()", Regex("\\bSurface\\(").containsMatchIn(source))
        assertFalse("不得使用手绘 Canvas()", Regex("\\bCanvas\\(").containsMatchIn(source))
        assertTrue("必须使用官方 TitleCard", source.contains("TitleCard("))
        assertTrue("必须使用官方 FilledTonalButton", source.contains("FilledTonalButton("))
        assertTrue("必须使用官方 OutlinedButton", source.contains("OutlinedButton("))
        assertTrue("必须使用官方 ListHeader", source.contains("ListHeader"))
        assertTrue("必须使用官方 CircularProgressIndicator", source.contains("CircularProgressIndicator("))
    }
}
