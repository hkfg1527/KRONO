package com.example.myapplication.presentation.ui.chat

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import com.example.myapplication.R
import com.example.myapplication.presentation.TextInputState
import com.example.myapplication.presentation.ui.settings.LocalAnimationsEnabled
import com.example.myapplication.presentation.ui.theme.WearMaterialTheme
import com.example.myapplication.readProjectFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "zh-rCN-w233dp-h233dp-round-mdpi")
class TextInputDialogOfficialM3Test {

    @get:Rule
    val composeTestRule = createComposeRule()

    private val validPngDataUrl =
        "data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+ip1sAAAAASUVORK5CYII="

    @Test
    fun imageAttachmentPickerSheet_readyState_meets48dpAndTriggersAllCallbacks() {
        var galleryClicked = false
        var attachedPhoneUrl: String? = null
        var attachedSampleUrl: String? = null
        var dismissCount = 0
        var density = 1f
        val labels = mutableMapOf<Int, String>()

        composeTestRule.setContent {
            val context = LocalContext.current
            density = LocalDensity.current.density
            listOf(
                R.string.wearchat_attachment_picker_title,
                R.string.wearchat_attachment_option_gallery,
                R.string.wearchat_attachment_option_phone_push_ready,
                R.string.wearchat_attachment_option_sample,
                R.string.wearchat_dialog_cancel,
            ).forEach { id -> labels[id] = context.getString(id) }

            WearMaterialTheme {
                ImageAttachmentPickerSheet(
                    visible = true,
                    phonePushedImageDataUrl = validPngDataUrl,
                    onPickFromGallery = { galleryClicked = true },
                    onAttachPhonePushImage = { attachedPhoneUrl = it },
                    onAttachSampleImage = { attachedSampleUrl = it },
                    onDismiss = { dismissCount++ },
                )
            }
        }

        val sheet = composeTestRule.onNodeWithTag(MultimodalInputTestTags.PICKER_SHEET)
        sheet.assertIsDisplayed()

        sheet.performScrollToNode(hasTestTag(MultimodalInputTestTags.PICKER_OPTION_GALLERY))
        val galleryNode = composeTestRule.onNodeWithTag(MultimodalInputTestTags.PICKER_OPTION_GALLERY)
        galleryNode.assertIsDisplayed().assert(hasText(labels.getValue(R.string.wearchat_attachment_option_gallery)))
        val galleryHeightDp = galleryNode.fetchSemanticsNode().boundsInRoot.height / density
        assertTrue("Gallery button height must be >= 48dp, actual=$galleryHeightDp", galleryHeightDp >= 48f)
        galleryNode.performClick()

        sheet.performScrollToNode(hasTestTag(MultimodalInputTestTags.PICKER_OPTION_PHONE_PUSH))
        val phonePushNode = composeTestRule.onNodeWithTag(MultimodalInputTestTags.PICKER_OPTION_PHONE_PUSH)
        phonePushNode.assertIsDisplayed()
            .assert(hasText(labels.getValue(R.string.wearchat_attachment_option_phone_push_ready)))
        val phonePushHeightDp = phonePushNode.fetchSemanticsNode().boundsInRoot.height / density
        assertTrue("Phone push button height must be >= 48dp, actual=$phonePushHeightDp", phonePushHeightDp >= 48f)
        phonePushNode.performClick()

        sheet.performScrollToNode(hasTestTag(MultimodalInputTestTags.PICKER_OPTION_SAMPLE))
        val sampleNode = composeTestRule.onNodeWithTag(MultimodalInputTestTags.PICKER_OPTION_SAMPLE)
        sampleNode.assertIsDisplayed().assert(hasText(labels.getValue(R.string.wearchat_attachment_option_sample)))
        val sampleHeightDp = sampleNode.fetchSemanticsNode().boundsInRoot.height / density
        assertTrue("Sample button height must be >= 48dp, actual=$sampleHeightDp", sampleHeightDp >= 48f)
        sampleNode.performClick()

        val cancelLabel = labels.getValue(R.string.wearchat_dialog_cancel)
        sheet.performScrollToNode(hasText(cancelLabel))
        val dismissNode = composeTestRule.onNodeWithText(cancelLabel)
        dismissNode.assertIsDisplayed()
        val dismissHeightDp = dismissNode.fetchSemanticsNode().boundsInRoot.height / density
        assertTrue("Dismiss button height must be >= 48dp, actual=$dismissHeightDp", dismissHeightDp >= 48f)
        dismissNode.performClick()

        assertTrue(galleryClicked)
        assertEquals(validPngDataUrl, attachedPhoneUrl)
        assertTrue(attachedSampleUrl?.startsWith("data:image/") == true)
        assertEquals(1, dismissCount)
    }

    @Test
    fun imageAttachmentPickerSheet_unreadyState_showsFallbackLabelAndMeets48dp() {
        var attachedPhoneUrl: String? = null
        var dismissCount = 0
        var density = 1f
        val labels = mutableMapOf<Int, String>()

        composeTestRule.setContent {
            val context = LocalContext.current
            density = LocalDensity.current.density
            listOf(
                R.string.wearchat_attachment_option_phone_push,
                R.string.wearchat_attachment_option_phone_push_ready,
                R.string.wearchat_dialog_cancel,
            ).forEach { id -> labels[id] = context.getString(id) }

            WearMaterialTheme {
                ImageAttachmentPickerSheet(
                    visible = true,
                    phonePushedImageDataUrl = null,
                    onPickFromGallery = {},
                    onAttachPhonePushImage = { attachedPhoneUrl = it },
                    onAttachSampleImage = {},
                    onDismiss = { dismissCount++ },
                )
            }
        }

        val sheet = composeTestRule.onNodeWithTag(MultimodalInputTestTags.PICKER_SHEET)
        sheet.assertIsDisplayed()
        composeTestRule.onNodeWithText(labels.getValue(R.string.wearchat_attachment_option_phone_push_ready))
            .assertDoesNotExist()

        sheet.performScrollToNode(hasTestTag(MultimodalInputTestTags.PICKER_OPTION_PHONE_PUSH))
        val phonePushNode = composeTestRule.onNodeWithTag(MultimodalInputTestTags.PICKER_OPTION_PHONE_PUSH)
        phonePushNode.assertIsDisplayed()
            .assert(hasText(labels.getValue(R.string.wearchat_attachment_option_phone_push)))
        val heightDp = phonePushNode.fetchSemanticsNode().boundsInRoot.height / density
        assertTrue("Unready phone push button height must be >= 48dp, actual=$heightDp", heightDp >= 48f)
        phonePushNode.performClick()

        val cancelLabel = labels.getValue(R.string.wearchat_dialog_cancel)
        sheet.performScrollToNode(hasText(cancelLabel))
        composeTestRule.onNodeWithText(cancelLabel).assertIsDisplayed().performClick()

        assertEquals("", attachedPhoneUrl)
        assertEquals(1, dismissCount)
    }

    @Test
    fun textInputDialog_rendersInputAttachSendAndPreservesCallbacks() {
        val changedTexts = mutableListOf<String>()
        val removedIndices = mutableListOf<Int>()
        var pickImageCount = 0
        var submitCount = 0
        var cancelCount = 0
        val labels = mutableMapOf<Int, String>()

        composeTestRule.setContent {
            val context = LocalContext.current
            listOf(
                R.string.ui_message_hint,
                R.string.wearchat_dialog_send,
                R.string.wearchat_dialog_cancel,
            ).forEach { id -> labels[id] = context.getString(id) }

            var draft by remember {
                mutableStateOf(
                    TextInputState(
                        isOpen = true,
                        text = "",
                        attachedImages = listOf(validPngDataUrl),
                    )
                )
            }
            CompositionLocalProvider(LocalAnimationsEnabled provides false) {
                TextInputDialog(
                    visible = true,
                    draft = draft,
                    visionEnabled = true,
                    onChange = { next ->
                        changedTexts.add(next)
                        draft = draft.copy(text = next)
                    },
                    onCancel = { cancelCount++ },
                    onSubmit = { submitCount++ },
                    onPickImage = { pickImageCount++ },
                    onRemoveImage = { index ->
                        removedIndices.add(index)
                        draft = draft.copy(attachedImages = draft.attachedImages.filterIndexed { i, _ -> i != index })
                    },
                )
            }
        }

        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText(labels.getValue(R.string.ui_message_hint)).assertExists()
        composeTestRule.onNodeWithTag(MultimodalInputTestTags.THUMBNAIL_STRIP).assertIsDisplayed()
        composeTestRule.onNodeWithTag(MultimodalInputTestTags.ADD_IMAGE_BUTTON).assertIsDisplayed().performClick()
        composeTestRule.onNodeWithTag(MultimodalInputTestTags.removeImageButton(0)).performClick()

        val inputNode = composeTestRule.onNode(hasSetTextAction())
        inputNode.performTextInput("hello")
        composeTestRule.waitForIdle()
        inputNode.performImeAction()
        composeTestRule.waitForIdle()

        composeTestRule.onNodeWithText(labels.getValue(R.string.wearchat_dialog_send))
            .assertIsDisplayed()
            .assertIsEnabled()
            .performClick()
        composeTestRule.onNodeWithText(labels.getValue(R.string.wearchat_dialog_cancel))
            .assertIsDisplayed()
            .performClick()

        assertEquals(listOf("hello"), changedTexts)
        assertEquals(1, pickImageCount)
        assertEquals(listOf(0), removedIndices)
        assertEquals(2, submitCount)
        assertEquals(1, cancelCount)
    }

    @Test
    fun textInputDialog_slashShortcutSwitchesSubmitLabelToMenu() {
        var submitCount = 0
        val labels = mutableMapOf<Int, String>()

        composeTestRule.setContent {
            val context = LocalContext.current
            listOf(
                R.string.ui_agent_menu,
                R.string.wearchat_dialog_send,
            ).forEach { id -> labels[id] = context.getString(id) }

            CompositionLocalProvider(LocalAnimationsEnabled provides false) {
                TextInputDialog(
                    visible = true,
                    draft = TextInputState(isOpen = true, text = "/"),
                    onChange = {},
                    onCancel = {},
                    onSubmit = { submitCount++ },
                )
            }
        }

        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText(labels.getValue(R.string.wearchat_dialog_send)).assertDoesNotExist()
        composeTestRule.onNodeWithText(labels.getValue(R.string.ui_agent_menu))
            .assertIsDisplayed()
            .assertIsEnabled()
            .performClick()
        assertEquals(1, submitCount)
    }

    @Test
    fun textInputDialogSourceGuard_noLegacyBorderOrCrampedPickerButtons() {
        val code = readProjectFile(
            "src/main/java/com/example/myapplication/presentation/ui/chat/TextInputDialog.kt"
        )
            .replace(Regex("/\\*[\\s\\S]*?\\*/"), " ")
            .replace(Regex("//[^\\n]*"), " ")

        assertFalse("TextInputDialog.kt must not use Wear.Palette.Border", code.contains("Wear.Palette.Border"))
        assertFalse("TextInputDialog.kt must not use cramped height(34.dp)", code.contains("height(34.dp)"))
        assertFalse("TextInputDialog.kt must not use cramped height(30.dp)", code.contains("height(30.dp)"))

        val dialogSection = code.substringBefore("internal fun ImageAttachmentPickerSheet(")
        val pickerSection = code
            .substringAfter("internal fun ImageAttachmentPickerSheet(")
            .substringBefore("private fun MinimalistAddImageIcon(")

        assertFalse("Dialog and thumbnails must not draw outlineVariant borders", dialogSection.contains("outlineVariant"))
        assertFalse("Picker sheet must not draw hardcoded borders", pickerSection.contains(".border("))
        assertFalse("Picker sheet must not use raw clickable modifiers", pickerSection.contains(".clickable"))
        assertTrue("Picker sheet must use ScreenScaffold", pickerSection.contains("ScreenScaffold("))
        assertTrue("Picker sheet must use TransformingLazyColumn", pickerSection.contains("TransformingLazyColumn("))
        assertTrue("Picker sheet must use ListHeader", pickerSection.contains("ListHeader("))
        assertTrue("Picker sheet must use FilledTonalButton", pickerSection.contains("FilledTonalButton("))
        assertTrue("Picker sheet must use OutlinedButton", pickerSection.contains("OutlinedButton("))
        assertTrue("Picker sheet buttons must enforce >= 48dp height", pickerSection.contains("heightIn(min = 48.dp)"))
    }
}
