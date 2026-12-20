package com.example.myapplication.presentation.ui.chat

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.Density
import com.example.myapplication.R
import com.example.myapplication.presentation.TextInputState
import com.example.myapplication.presentation.ui.settings.LocalAnimationsEnabled
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
class BoundDraftRoundTest {
    @get:Rule val rule = createComposeRule()

    @Test @Config(sdk = [35], qualifiers = "zh-rCN-w192dp-h192dp-round-mdpi")
    fun originalDraftWarningDisablesSendOn192() = behavior()

    @Test @Config(sdk = [35], qualifiers = "en-rUS-w233dp-h233dp-round-mdpi")
    fun originalDraftWarningAndSendRemainDistinctOn233LargeFont() = behavior()

    private fun behavior() {
        val requiresOriginal = mutableStateOf(true)
        val labels = mutableMapOf<Int, String>()
        var sends = 0
        rule.setContent {
            val context = LocalContext.current
            val density = LocalDensity.current
            listOf(R.string.ui_draft_bound_to_previous_chat, R.string.wearchat_dialog_send).forEach {
                labels[it] = context.getString(it)
            }
            CompositionLocalProvider(LocalAnimationsEnabled provides false,
                LocalDensity provides Density(density.density, 1.5f)) {
                TextInputDialog(visible = true, draft = TextInputState(isOpen = true,
                    text = "Garden 園林🙂 — synthetic draft"), onChange = {}, onCancel = {},
                    onSubmit = { sends++ }, originalChatRequired = requiresOriginal.value)
            }
        }
        rule.waitForIdle()
        rule.onNodeWithText(labels.getValue(R.string.ui_draft_bound_to_previous_chat)).assertExists()
        rule.onNodeWithText(labels.getValue(R.string.wearchat_dialog_send)).assertIsNotEnabled()
        assertEquals(0, sends)
        rule.runOnIdle { requiresOriginal.value = false }
        rule.onNodeWithText(labels.getValue(R.string.ui_draft_bound_to_previous_chat)).assertDoesNotExist()
        rule.onNodeWithText(labels.getValue(R.string.wearchat_dialog_send)).assertIsEnabled()
    }
}
