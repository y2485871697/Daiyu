package app.daiyu.android.ui.screens.chat.conversation

import org.junit.Assert.*
import org.junit.Test

class ForegroundComposerStateTest {
    @Test fun unavailableEditTargetBlocksNonemptyTextWithoutDisablingTheEditor() {
        val editor = ComposerUi(text = "kept unsaved text", editingMessageCanSubmit = true, editingMessageBlocked = true)
        assertTrue(editor.enabled)
        assertFalse(editor.textActionEnabled())
        assertTrue(editor.copy(editingMessageBlocked = false).textActionEnabled())
    }
    @Test fun unavailableImageOnlyEditCannotFallThroughToAnotherSendPath() {
        val editor = ComposerUi(editingMessageCanSubmit = true, imageSendAvailable = true, editingMessageBlocked = true)
        assertFalse(editor.textActionEnabled())
    }
    @Test fun unavailableTargetBlocksEverySendAlternativeAndRuntimePhase() {
        val alternatives = listOf(
            ComposerUi(text = "text only"),
            ComposerUi(editingMessageCanSubmit = true),
            ComposerUi(imageSendAvailable = true),
            ComposerUi(videoSendAvailable = true),
        )
        for (phase in ComposerPhase.entries) for (editor in alternatives) {
            assertFalse(editor.copy(phase = phase, supplementAvailable = true,
                editingMessageBlocked = true).textActionEnabled())
        }
    }
    @Test fun mainCompressionAllowsOnlyLiveQueueAndPreservesOtherGuards() {
        val alternatives = listOf(ComposerUi(text = "draft"), ComposerUi(imageSendAvailable = true),
            ComposerUi(videoSendAvailable = true))
        for (phase in ComposerPhase.entries) for (draft in alternatives) {
            val state = draft.copy(phase = phase, supplementAvailable = true, mainContextCompressing = true)
            assertTrue(state.enabled)
            assertEquals(phase != ComposerPhase.IDLE, state.textActionEnabled())
            assertFalse(state.copy(presentationOnly = true).textActionEnabled())
            assertFalse(state.copy(supplementAvailable = false).textActionEnabled())
            assertFalse(state.copy(supplementPending = true).textActionEnabled())
            assertFalse(state.copy(enabled = false).textActionEnabled())
            assertTrue(state.copy(mainContextCompressing = false).textActionEnabled())
        }
        assertFalse(ComposerUi(editingMessageCanSubmit = true, mainContextCompressing = true).textActionEnabled())
    }
    @Test fun ordinaryDraftKeepsExistingSendSemantics() {
        assertTrue(ComposerUi(text = "ordinary").textActionEnabled())
        assertFalse(ComposerUi().textActionEnabled())
    }
}
