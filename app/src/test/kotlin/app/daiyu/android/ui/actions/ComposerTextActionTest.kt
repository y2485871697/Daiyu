package app.daiyu.android.ui.actions

import app.daiyu.android.ui.screens.chat.conversation.ComposerPhase
import app.daiyu.android.ui.screens.chat.conversation.ComposerUi
import app.daiyu.android.ui.screens.chat.conversation.textActionEnabled
import org.junit.Assert.*
import org.junit.Test

class ComposerTextActionTest {
    private val composer = ComposerUi(text = "new text")
    @Test fun pureImagesEnableIdleSendAndExplicitMediaSupplement() {
        val images = ComposerUi(imageSendAvailable = true)
        assertTrue(images.textActionEnabled())
        assertFalse(images.copy(enabled = false).textActionEnabled())
        assertFalse(images.copy(text = "editable frozen draft", imageSendBlocked = true).textActionEnabled())
        assertFalse(images.copy(supplementPending = true).textActionEnabled())
        assertFalse(images.copy(phase = ComposerPhase.RUNNING).textActionEnabled())
        assertTrue(images.copy(phase = ComposerPhase.PAUSED, supplementAvailable = true).textActionEnabled())
        assertTrue(images.copy(phase = ComposerPhase.RUNNING, supplementAvailable = true).textActionEnabled())
        assertFalse(images.copy(phase = ComposerPhase.PAUSED).textActionEnabled())
        assertTrue(images.copy(text = "append", phase = ComposerPhase.PAUSED,
            supplementAvailable = true).textActionEnabled())
        assertFalse(ComposerUi().textActionEnabled()) // no video/file/path capability inference
    }
    @Test fun videoAvailabilityUsesTheSameSendAndSupplementGatesAndKeepsBlockedDraftsUnsent() {
        val video = ComposerUi(videoSendAvailable = true)
        assertTrue(video.textActionEnabled())
        assertFalse(video.copy(enabled = false).textActionEnabled())
        assertFalse(video.copy(videoSendBlocked = true, text = "caption").textActionEnabled())
        assertFalse(video.copy(imageSendBlocked = true).textActionEnabled())
        assertTrue(video.copy(phase = ComposerPhase.PAUSED, supplementAvailable = true).textActionEnabled())
        assertTrue(video.copy(phase = ComposerPhase.RUNNING, supplementAvailable = true).textActionEnabled())
        assertFalse(video.copy(phase = ComposerPhase.PAUSED).textActionEnabled())
        assertFalse(video.copy(phase = ComposerPhase.RUNNING).textActionEnabled())
    }
    @Test fun pureMediaSupplementsRetainAllSubmissionGuards() {
        for (phase in listOf(ComposerPhase.PAUSED, ComposerPhase.RUNNING)) {
            for (media in listOf(ComposerUi(imageSendAvailable = true), ComposerUi(videoSendAvailable = true))) {
                val ready = media.copy(phase = phase, supplementAvailable = true)
                assertTrue(ready.textActionEnabled())
                assertFalse(ready.copy(supplementAvailable = false).textActionEnabled())
                assertFalse(ready.copy(enabled = false).textActionEnabled())
                assertFalse(ready.copy(supplementPending = true).textActionEnabled())
                assertFalse(ready.copy(preparingSendKey = "ticket").textActionEnabled())
                assertFalse(ready.copy(mediaSubmissionKey = "media").textActionEnabled())
                assertFalse(ready.copy(imageSendBlocked = true).textActionEnabled())
                assertFalse(ready.copy(videoSendBlocked = true).textActionEnabled())
            }
        }
    }
    @Test fun borrowedMessageAttachmentsEnableOnlyExplicitIdleEditSubmission() {
        val edit = ComposerUi(editingMessageCanSubmit = true)
        assertTrue(edit.textActionEnabled())
        assertFalse(edit.imageSendAvailable)
        assertFalse(edit.videoSendAvailable)
        assertFalse(edit.copy(enabled = false).textActionEnabled())
        assertFalse(edit.copy(editingMessageCanSubmit = false).textActionEnabled())
        assertFalse(edit.copy(phase = ComposerPhase.RUNNING, supplementAvailable = true).textActionEnabled())
        assertFalse(edit.copy(phase = ComposerPhase.PAUSED, supplementAvailable = true).textActionEnabled())
    }
    @Test fun preparingTicketNeverEnablesAnotherSendOrSupplement() {
        for (phase in ComposerPhase.entries) {
            val preparing = composer.copy(phase = phase, preparingSendKey = "ticket-a", supplementAvailable = true)
            assertFalse(preparing.textActionEnabled())
            assertTrue(preparing.copy(preparingSendKey = null).textActionEnabled())
        }
    }
    @Test fun idleTextCanSendWithoutSupplementCapability() {
        assertTrue(composer.textActionEnabled())
    }
    @Test fun streamingTextCanAppendOnlyWithLiveAdmissionCapability() {
        assertFalse(composer.copy(phase = ComposerPhase.RUNNING).textActionEnabled())
        assertTrue(composer.copy(phase = ComposerPhase.RUNNING, supplementAvailable = true).textActionEnabled())
    }
    @Test fun pausedTextRequiresExplicitAdmissionAvailability() {
        assertFalse(composer.copy(phase = ComposerPhase.PAUSED).textActionEnabled())
        assertTrue(composer.copy(phase = ComposerPhase.PAUSED, supplementAvailable = true).textActionEnabled())
    }
    @Test fun pendingOrDisabledOrBlankCannotSubmit() {
        for (phase in listOf(ComposerPhase.PAUSED, ComposerPhase.RUNNING)) {
            val ready = composer.copy(phase = phase, supplementAvailable = true)
            assertFalse(ready.copy(supplementPending = true).textActionEnabled())
            assertFalse(ready.copy(enabled = false).textActionEnabled())
            assertFalse(ready.copy(imageSendBlocked = true).textActionEnabled())
            assertFalse(ready.copy(videoSendBlocked = true).textActionEnabled())
            assertFalse(ready.copy(text = " \n").textActionEnabled())
        }
    }
}
