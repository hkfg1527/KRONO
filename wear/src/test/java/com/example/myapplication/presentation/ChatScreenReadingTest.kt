package com.example.myapplication.presentation

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.unit.dp
import com.example.myapplication.R
import com.example.myapplication.agent.AgentPreferences
import com.example.myapplication.agent.contract.ConversationBlock
import com.example.myapplication.presentation.ui.chat.ChatScreen
import com.example.myapplication.presentation.ui.settings.LocalAnimationsEnabled
import com.example.myapplication.voice.VoiceInputManager
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w240dp-h240dp-round")
class ChatScreenReadingTest {
    @get:Rule val compose = createComposeRule()

    @Test fun liveCardIsTappableAndNewTokensDoNotStealHistoryScroll() {
        val app = RuntimeEnvironment.getApplication()
        val engine = FakeAgentGateway()
        val scope = MainScope()
        val vm = ChatViewModel(app, engine, sessionStore = null, scope = scope)
        val prefs = AgentPreferences(app)
        val voice = VoiceInputManager(app)
        try {
            compose.setContent {
                CompositionLocalProvider(LocalAnimationsEnabled provides false) {
                    Box(Modifier.size(240.dp).testTag("chat")) {
                        ChatScreen(vm, prefs, voice, 16f, onOpenSettings = {})
                    }
                }
            }
            compose.runOnIdle { vm.triggerAgent("history") }
            compose.runOnIdle {
                val sent = vm.uiState.value.agentState
                val history = (1..12).flatMap { i ->
                    listOf(ConversationBlock.Text("u$i", "Question $i", isUser = true),
                        ConversationBlock.Text("a$i", "Answer $i"))
                }
                engine.emit(sent.copy(isThinking = false, isFinished = true,
                    conversationBlocks = sent.conversationBlocks + history))
            }
            compose.runOnIdle { vm.triggerAgent("latest") }
            compose.waitForIdle()
            val sent = vm.uiState.value.agentState
            val header = compose.onNodeWithText(app.getString(R.string.ui_thought_thinking), substring = true)
            header.assertIsDisplayed().performTouchInput { click() }
            compose.waitForIdle()
            assertTrue(vm.uiState.value.isCapsuleExpanded("thought:waiting:user-latest"))
            val live = ConversationBlock.Thought("live", "First part", isStreaming = true)
            compose.runOnIdle { engine.emit(sent.copy(conversationBlocks = sent.conversationBlocks + live)) }
            compose.onNodeWithText("First part").assertIsDisplayed()
            val recent = vm.savedCenterItemIndex
            compose.onNodeWithTag("chat").performTouchInput {
                swipe(Offset(width * .45f, height * .32f), Offset(width * .45f, height * .9f))
            }
            compose.waitForIdle()
            val reading = vm.savedCenterItemIndex
            assertTrue("history must move while a reply is live", reading < recent)
            compose.runOnIdle {
                engine.emit(sent.copy(conversationBlocks = sent.conversationBlocks +
                    live.copy(isStreaming = false) +
                    ConversationBlock.Text("body", "new text ".repeat(40), isStreaming = true)))
            }
            compose.waitForIdle()
            assertEquals("stay on the history row", reading, vm.savedCenterItemIndex)
        } finally {
            compose.runOnIdle {
                vm.stopAgent()
                voice.destroy()
                scope.cancel()
            }
        }
    }
}
