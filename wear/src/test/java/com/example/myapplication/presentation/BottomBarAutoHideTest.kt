package com.example.myapplication.presentation

import com.example.myapplication.presentation.ui.AUTO_COLLAPSE_DELAY_MS
import com.example.myapplication.presentation.ui.MAX_AUTO_COLLAPSE_MS
import com.example.myapplication.presentation.ui.MIN_AUTO_COLLAPSE_MS
import com.example.myapplication.readProjectFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 底栏收起延时从首次变淡开始计时。 */
class BottomBarAutoHideTest {

    @Test
    fun theWindowRangeIsTheOneTheSettingsPageShows() {
        assertEquals(1_000L, MIN_AUTO_COLLAPSE_MS)
        assertEquals(8_000L, MAX_AUTO_COLLAPSE_MS)
        assertEquals(3_000L, AUTO_COLLAPSE_DELAY_MS)
    }

    @Test
    fun theChatScreenReadsThePreferenceInsteadOfTheConstant() {
        val chat = readProjectFile("src/main/java/com/example/myapplication/presentation/ui/chat/ChatScreen.kt")
        assertTrue("设置有变更时重读主键延时", chat.contains("SettingsChangeBus.revision.collectAsState()") &&
            chat.contains("remember(presenceRevision, preferences)"))
        assertTrue("主键收起策略直接读取传入的偏好", chat.contains("PresencePolicy(collapseAfterMs = preferences.bottomBarAutoHideMs)"))
        assertFalse("不许再直接用常量当延时", chat.contains("delay(AUTO_COLLAPSE_DELAY_MS)"))
    }
}
