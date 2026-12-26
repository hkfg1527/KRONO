package com.example.myapplication.presentation.ui.settings

import com.example.myapplication.agent.ToolPermissionRule
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolDirectoryQueryTest {
    private val remote = CapabilityDirectoryItem(
        entry = CapabilityCatalogEntry("mcp_123", CapabilityCategory.OTHER, null),
        source = CapabilitySource.MCP,
        remoteToolName = "Calendar_Search",
        inModelCatalog = true,
        runtimeState = CapabilityRuntimeState.RESTRICTED,
        effectiveRule = ToolPermissionRule.ASK,
        requiresApprovalAlways = true,
    )

    @Test fun searchMatchesLocalRemoteAndTranslatedNamesButStillRespectsSource() {
        val query = ToolDirectoryQuery(text = "  calendar ", source = CapabilitySource.MCP)
        assertTrue(query.matches(remote, "日历"))
        assertTrue(query.copy(text = "MCP_12").matches(remote, "日历"))
        assertTrue(query.copy(text = "日历").matches(remote, "日历"))
        assertFalse(query.copy(source = CapabilitySource.BUILTIN).matches(remote, "日历"))
    }

    @Test fun deniedAndConditionalOperationsDoNotLookLikeAlwaysAllowed() {
        val denied = remote.copy(effectiveRule = ToolPermissionRule.DENY)
        val conditional = remote.copy(requiresApprovalAlways = false, conditionalWriteApproval = true,
            effectiveRule = ToolPermissionRule.ALLOW)
        val query = ToolDirectoryQuery(approval = DirectoryApproval.MANDATORY)
        assertTrue(query.matches(remote))
        assertFalse(query.matches(denied))
        assertTrue(query.copy(approval = DirectoryApproval.DENIED).matches(denied))
        assertTrue(query.copy(approval = DirectoryApproval.WRITES).matches(conditional))
        assertFalse(query.copy(approval = DirectoryApproval.PERMITTED).matches(conditional))
    }

    @Test fun directOverrideLookupIncludesStaleNamesButExcludesInheritedRules() {
        val row = ToolRuleRowItem("legacy", CapabilityCategory.OTHER, CapabilitySource.BUILTIN,
            ToolPermissionRule.DENY, ToolPermissionRule.DENY, isExtraSavedRule = true)
        val saved = ToolDirectoryQuery(text = "leg", overrides = SavedRules.DIRECT)
        assertTrue(saved.matches(row))
        assertTrue(saved.copy(overrides = SavedRules.UNLISTED).matches(row))
        assertFalse(saved.matches(row.copy(directRule = null, isExtraSavedRule = false,
            inheritedExplicitRule = ToolPermissionRule.DENY)))
    }
}
