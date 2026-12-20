package com.example.myapplication.presentation

import org.junit.Assert.*
import org.junit.Test

class SessionDraftVaultTest {
    @Test fun openEditorStaysBoundWithoutReplacingDestinationDraft() {
        val vault = SessionDraftVault()
        val a = TextInputState(isOpen = true, text = "original", attachedImages = listOf("image"))
        val b = TextInputState(text = "destination")
        assertTrue(vault.save("a", a))
        assertTrue(vault.save("b", b))
        assertSame(a, vault.project("b", "a", a))
        assertEquals(b, vault.project("b", null, a.copy(isOpen = false)))
        assertEquals(a.copy(isOpen = false), vault.project("a", null, TextInputState()))
    }
    @Test fun slowReceiptClearsOnlyExactVersionForItsOriginalChat() {
        val vault = SessionDraftVault()
        assertTrue(vault.save("a", TextInputState(text = "older", attachedImages = listOf("fixture-a"))))
        val submitted = checkNotNull(vault.entry("a"))
        assertTrue(vault.save("b", TextInputState(text = "different", attachedImages = listOf("fixture-b"))))
        assertTrue(vault.save("a", submitted.draft.copy(attachedImages = listOf("edited-image"))))
        assertFalse(vault.clearIfSent("a", submitted))
        assertEquals(listOf("edited-image"), vault.entry("a")?.draft?.attachedImages)
        val edited = checkNotNull(vault.entry("a"))
        assertTrue(vault.clearIfSent("a", edited))
        assertNull(vault.entry("a"))
        assertEquals("different", vault.entry("b")?.draft?.text)
    }

    @Test fun noDraftIsEvictedToHideCapacityAndExternalSequenceIsNotReplayable() {
        val vault = SessionDraftVault(2)
        assertTrue(vault.save("a", TextInputState(text = "keep A")))
        assertTrue(vault.save("b", TextInputState(text = "keep B")))
        assertFalse(vault.save("c", TextInputState(text = "do not silently evict")))
        assertEquals("keep A", vault.entry("a")?.draft?.text)
        assertEquals("keep B", vault.entry("b")?.draft?.text)
        assertTrue(vault.claimExternal(1))
        assertTrue(vault.claimExternal(2))
        assertFalse(vault.claimExternal(1))
    }
}
