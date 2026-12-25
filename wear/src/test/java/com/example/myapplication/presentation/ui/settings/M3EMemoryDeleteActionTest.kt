package com.example.myapplication.presentation.ui.settings

import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import androidx.wear.compose.material3.MaterialTheme
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
class M3EMemoryDeleteActionTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    @Config(sdk = [35], qualifiers = "en-rUS-w192dp-h192dp-round-mdpi")
    fun deleteActionKeepsAComfortableCircularTapTarget() {
        composeRule.setContent {
            MaterialTheme {
                M3EMemoryDeleteAction(onClick = {})
            }
        }

        val action = composeRule.onNodeWithTag(M3E_MEMORY_DELETE_ACTION_TAG)
            .assertHasClickAction()
            .fetchSemanticsNode()
        assertTrue("删除触控区高度至少为 40dp", action.boundsInRoot.height >= 40.dp.value)
        assertTrue("删除触控区宽度至少为 40dp", action.boundsInRoot.width >= 40.dp.value)
    }
}
