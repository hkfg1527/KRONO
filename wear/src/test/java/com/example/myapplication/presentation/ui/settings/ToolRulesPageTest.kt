package com.example.myapplication.presentation.ui.settings

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ApplicationProvider
import com.example.myapplication.agent.AgentPreferences
import com.example.myapplication.agent.AgentToolRegistry
import com.example.myapplication.agent.FakeSharedPreferences
import com.example.myapplication.agent.SettingsChangeBus
import com.example.myapplication.agent.ToolApprovalPolicy
import com.example.myapplication.agent.ToolCall
import com.example.myapplication.agent.ToolPermissionRule
import com.example.myapplication.agent.contract.SecurityMode
import com.example.myapplication.presentation.ui.theme.WearMaterialTheme
import com.example.myapplication.readProjectFile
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
class ToolRulesPageTest {
    @get:Rule val compose = createComposeRule()

    private fun scrollToTag(tag: String) {
        compose.onNode(hasScrollAction()).performScrollToNode(hasTestTag(tag))
    }

    @Test
    fun updateToolRuleJsonUpdatesRemovesAndPreservesUnknownEntries() {
        assertEquals(ToolPermissionRule.ALLOW, nextToolRule(null))
        assertEquals(ToolPermissionRule.ASK, nextToolRule(ToolPermissionRule.ALLOW))
        assertEquals(ToolPermissionRule.DENY, nextToolRule(ToolPermissionRule.ASK))
        assertNull(nextToolRule(ToolPermissionRule.DENY))

        val initial = """{"unknown_tool":"deny","fs.read":"ask","custom_meta":"keep"}"""
        val added = updateToolRuleJson(initial, "web_search", ToolPermissionRule.ALLOW)
        val afterAdd = parseRawToolRulesMap(added)
        assertEquals("deny", afterAdd["unknown_tool"])
        assertEquals("ask", afterAdd["fs.read"])
        assertEquals("keep", afterAdd["custom_meta"])
        assertEquals("allow", afterAdd["web_search"])

        val updated = updateToolRuleJson(added, "web_search", ToolPermissionRule.DENY)
        val afterUpdate = parseRawToolRulesMap(updated)
        assertEquals("deny", afterUpdate["web_search"])
        assertEquals("deny", afterUpdate["unknown_tool"])
        assertEquals("ask", afterUpdate["fs.read"])
        assertEquals("keep", afterUpdate["custom_meta"])

        val removed = updateToolRuleJson(updated, "web_search", null)
        val afterRemove = parseRawToolRulesMap(removed)
        assertFalse(afterRemove.containsKey("web_search"))
        assertEquals("deny", afterRemove["unknown_tool"])
        assertEquals("ask", afterRemove["fs.read"])
        assertEquals("keep", afterRemove["custom_meta"])
        assertEquals(
            mapOf("unknown_tool" to ToolPermissionRule.DENY, "fs.read" to ToolPermissionRule.ASK),
            parseValidToolRules(removed),
        )
    }

    @Test
    fun cyclingRuleInUiPersistsToAgentPreferencesAndBumpsChangeBus() {
        val prefs = AgentPreferences(FakeSharedPreferences()).apply {
            toolRulesJson = """{"legacy_tool":"deny"}"""
        }
        val revBefore = SettingsChangeBus.revision.value
        val baseSnapshot = ToolRulesSnapshot(
            rows = listOf(
                ToolRuleRowItem(
                    name = "web_search",
                    category = CapabilityCategory.SEARCH,
                    source = CapabilitySource.BUILTIN,
                    directRule = null,
                    effectiveRule = ToolPermissionRule.ALLOW,
                    inModelCatalog = true,
                ),
                ToolRuleRowItem(
                    name = "run_shell",
                    category = CapabilityCategory.OTHER,
                    source = CapabilitySource.BUILTIN,
                    directRule = null,
                    effectiveRule = ToolPermissionRule.ASK,
                    requiresApprovalAlways = true,
                    inModelCatalog = true,
                ),
            ),
            rawRulesJson = prefs.toolRulesJson,
        )

        compose.setContent {
            WearMaterialTheme {
                var snapshot by remember { mutableStateOf(baseSnapshot) }
                ToolRulesContent(
                    snapshot = snapshot,
                    isLoading = false,
                    onCycleRule = { toolName, nextRule ->
                        val updatedJson = persistToolRule(prefs, toolName, nextRule)
                        snapshot = applyLocalToolRuleUpdate(snapshot, updatedJson, toolName, nextRule)
                    },
                    onResetOverrides = {},
                    onBack = {},
                )
            }
        }

        scrollToTag(TOOL_RULES_CYCLE_PREFIX + "web_search")
        compose.onNodeWithTag(TOOL_RULES_CYCLE_PREFIX + "web_search").performClick()
        compose.waitForIdle()
        assertEquals("allow", parseRawToolRulesMap(prefs.toolRulesJson)["web_search"])
        assertEquals("deny", parseRawToolRulesMap(prefs.toolRulesJson)["legacy_tool"])
        assertTrue(SettingsChangeBus.revision.value > revBefore)

        compose.onNodeWithTag(TOOL_RULES_CYCLE_PREFIX + "web_search").performClick()
        compose.waitForIdle()
        assertEquals("ask", parseRawToolRulesMap(prefs.toolRulesJson)["web_search"])

        compose.onNodeWithTag(TOOL_RULES_CYCLE_PREFIX + "web_search").performClick()
        compose.waitForIdle()
        assertEquals("deny", parseRawToolRulesMap(prefs.toolRulesJson)["web_search"])

        compose.onNodeWithTag(TOOL_RULES_CYCLE_PREFIX + "web_search").performClick()
        compose.waitForIdle()
        assertFalse(parseRawToolRulesMap(prefs.toolRulesJson).containsKey("web_search"))
        assertEquals("deny", parseRawToolRulesMap(prefs.toolRulesJson)["legacy_tool"])
    }

    @Test
    fun resetOverridesConfirmsViaAlertDialogAndClearsOnlyToolRulesJson() {
        val prefs = AgentPreferences(FakeSharedPreferences()).apply {
            modelName = "custom-model"
            toolWebSearchEnabled = false
            toolRulesJson = """{"web_search":"deny","unknown_key":"keep"}"""
        }
        val revBefore = SettingsChangeBus.revision.value
        val baseSnapshot = ToolRulesSnapshot(
            rows = listOf(
                ToolRuleRowItem(
                    name = "web_search",
                    category = CapabilityCategory.SEARCH,
                    source = CapabilitySource.BUILTIN,
                    directRule = ToolPermissionRule.DENY,
                    effectiveRule = ToolPermissionRule.DENY,
                    inModelCatalog = false,
                ),
            ),
            rawRulesJson = prefs.toolRulesJson,
        )

        compose.setContent {
            WearMaterialTheme {
                var snapshot by remember { mutableStateOf(baseSnapshot) }
                ToolRulesContent(
                    snapshot = snapshot,
                    isLoading = false,
                    onCycleRule = { _, _ -> },
                    onResetOverrides = {
                        val cleared = resetToolRuleOverrides(prefs)
                        snapshot = snapshot.copy(
                            rows = snapshot.rows.map { it.copy(directRule = null, effectiveRule = ToolPermissionRule.ALLOW) },
                            extraRows = emptyList(),
                            rawRulesJson = cleared,
                        )
                    },
                    onBack = {},
                )
            }
        }

        scrollToTag(TOOL_RULES_RESET_BUTTON_TAG)
        compose.onNodeWithTag(TOOL_RULES_RESET_BUTTON_TAG).performClick()
        compose.waitForIdle()
        compose.onNodeWithTag(TOOL_RULES_RESET_DIALOG_TITLE_TAG).assertExists()

        // Dismiss preserves toolRulesJson.
        compose.onNodeWithTag(TOOL_RULES_RESET_DISMISS_TAG).performClick()
        compose.waitForIdle()
        assertEquals("""{"web_search":"deny","unknown_key":"keep"}""", prefs.toolRulesJson)

        // Confirm clears only toolRulesJson.
        compose.onNodeWithTag(TOOL_RULES_RESET_BUTTON_TAG).performClick()
        compose.waitForIdle()
        compose.onNodeWithTag(TOOL_RULES_RESET_CONFIRM_TAG).performClick()
        compose.waitForIdle()

        assertEquals(AgentPreferences.DEFAULT_TOOL_RULES_JSON, prefs.toolRulesJson)
        assertEquals("custom-model", prefs.modelName)
        assertFalse(prefs.toolWebSearchEnabled)
        assertTrue(SettingsChangeBus.revision.value > revBefore)
        compose.onNodeWithTag(TOOL_RULES_RESET_BUTTON_TAG).assertIsNotEnabled()
    }

    @Test
    fun pocketListsReadOnlyAndDestructiveActionsMatchRegistryPolicy() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val prefs = AgentPreferences(FakeSharedPreferences()).apply {
            securityMode = SecurityMode.STANDARD
            toolApprovalPolicy = ToolApprovalPolicy.RISKY
            toolPersonalEnabled = true
            toolPlanningEnabled = true
            toolRulesJson = """{"personal":"allow","plan":"allow"}"""
        }
        val registry = AgentToolRegistry(app, prefs)

        fun call(tool: String, action: String) =
            ToolCall("c-$tool-$action", tool, """{"action":"$action"}""")

        assertEquals(ToolPermissionRule.ALLOW, registry.resolveToolApproval(call("personal", "list")))
        assertEquals(ToolPermissionRule.ALLOW, registry.resolveToolApproval(call("personal", "search")))
        assertEquals(ToolPermissionRule.ALLOW, registry.resolveToolApproval(call("personal", "summary")))
        assertEquals(ToolPermissionRule.ASK, registry.resolveToolApproval(call("personal", "add")))
        assertEquals(ToolPermissionRule.ASK, registry.resolveToolApproval(call("personal", "remove")))
        assertEquals(ToolPermissionRule.ASK, registry.resolveToolApproval(call("personal", "merge_duplicates")))

        assertEquals(ToolPermissionRule.ALLOW, registry.resolveToolApproval(call("plan", "list")))
        assertEquals(ToolPermissionRule.ALLOW, registry.resolveToolApproval(call("plan", "search")))
        assertEquals(ToolPermissionRule.ALLOW, registry.resolveToolApproval(call("plan", "summary")))
        assertEquals(ToolPermissionRule.ASK, registry.resolveToolApproval(call("plan", "remove")))
        assertEquals(ToolPermissionRule.ASK, registry.resolveToolApproval(call("plan", "merge_duplicates")))
        for (action in listOf("edit", "complete_many", "reopen_many")) {
            assertEquals(ToolPermissionRule.ASK, registry.resolveToolApproval(call("plan", action)))
            assertEquals(ToolPermissionRule.ASK, registry.resolveToolApproval(call("personal", action)))
        }
        assertEquals(ToolPermissionRule.ASK, registry.resolveToolApproval(call("personal", "move")))
        assertEquals(ToolPermissionRule.ALLOW, registry.resolveToolApproval(call("personal", "spending")))

        // DENY always wins even for read-only actions.
        prefs.toolRulesJson = """{"personal":"deny","plan":"deny"}"""
        assertEquals(ToolPermissionRule.DENY, registry.resolveToolApproval(call("personal", "spending")))
        assertEquals(ToolPermissionRule.DENY, registry.resolveToolApproval(call("personal", "search")))
        assertEquals(ToolPermissionRule.DENY, registry.resolveToolApproval(call("personal", "summary")))
        assertEquals(ToolPermissionRule.DENY, registry.resolveToolApproval(call("plan", "list")))
    }

    @Test
    fun toolRulesPageDisplaysRiskNoteAndUsesOfficialWearM3Only() {
        val snapshot = ToolRulesSnapshot(
            rows = listOf(
                ToolRuleRowItem(
                    name = "run_shell",
                    category = CapabilityCategory.OTHER,
                    source = CapabilitySource.BUILTIN,
                    directRule = ToolPermissionRule.ALLOW,
                    effectiveRule = ToolPermissionRule.ASK,
                    requiresApprovalAlways = true,
                    inModelCatalog = true,
                ),
            ),
            rawRulesJson = """{"run_shell":"allow"}""",
        )
        compose.setContent {
            WearMaterialTheme {
                ToolRulesContent(
                    snapshot = snapshot,
                    isLoading = false,
                    onCycleRule = { _, _ -> },
                    onResetOverrides = {},
                    onBack = {},
                )
            }
        }
        scrollToTag(TOOL_RULES_RISK_NOTE_TAG)
        compose.onNodeWithTag(TOOL_RULES_RISK_NOTE_TAG).assertExists()
        scrollToTag(TOOL_RULES_ITEM_PREFIX + "run_shell")
        compose.onNodeWithText("强制审批 · 设为 ALLOW 仍会询问").assertExists()

        val source = readProjectFile(
            "src/main/java/com/example/myapplication/presentation/ui/settings/ToolRulesPage.kt",
        )
            .replace(Regex("/\\*[\\s\\S]*?\\*/"), " ")
            .replace(Regex("//[^\\n]*"), " ")

        assertFalse("不得使用裸 .clickable()", source.contains(".clickable("))
        assertFalse("不得使用裸 .background()", source.contains(".background("))
        assertFalse("不得使用裸 .border()", source.contains(".border("))
        assertFalse("不得使用手绘 Canvas()", Regex("\\bCanvas\\(").containsMatchIn(source))
        assertFalse("不得使用 Wear.Palette.Border", source.contains("Wear.Palette.Border"))
        assertTrue("本地化文案必须读取配置的 locale", source.contains("LocalConfiguration.current.locales"))
        assertFalse("不得把屏幕宽高作为局部布局真源", Regex("\\.screen(?:Width|Height)Dp\\b").containsMatchIn(source))
        assertTrue("必须使用 SettingsScreenScaffold", source.contains("SettingsScreenScaffold("))
        assertTrue("必须使用官方 ListHeader", source.contains("ListHeader"))
        assertTrue("必须使用官方 TitleCard", source.contains("TitleCard("))
        assertTrue("必须使用官方 Card", source.contains("Card("))
        assertTrue("必须使用官方 FilledTonalButton", source.contains("FilledTonalButton("))
        assertTrue("必须使用官方 OutlinedButton", source.contains("OutlinedButton("))
        assertTrue("必须使用官方 AlertDialog", source.contains("AlertDialog("))
        assertTrue("必须使用官方 AlertDialogDefaults.ConfirmButton", source.contains("AlertDialogDefaults.ConfirmButton("))
        assertTrue("必须使用官方 AlertDialogDefaults.DismissButton", source.contains("AlertDialogDefaults.DismissButton("))
    }
}
