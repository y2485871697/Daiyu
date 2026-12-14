package app.daiyu.android

import app.daiyu.android.ui.screens.chat.conversation.DoubaoCallPresentation.*
import app.daiyu.android.ui.screens.chat.conversation.DoubaoCallVisualState
import app.daiyu.android.voice.VoiceOwner
import app.daiyu.android.voice.duplex.DUPLEX_PLAYBACK_BUFFER_LIMIT_REASON
import app.daiyu.android.voice.duplex.DuplexPhase
import app.daiyu.android.voice.duplex.DuplexState
import org.junit.Assert.*
import org.junit.Test

class DoubaoCallPresentationOwnerTest {
    private fun snapshot(key: Long = 1, phase: DuplexPhase = DuplexPhase.LISTENING,
        transcript: String = "保留用户字幕", reply: String = "保留回复", muted: Boolean = false,
        endedAtMillis: Long? = null, speaker: Boolean = false) = DuplexCallSnapshot(
        sessionKey = key, conversationId = "chat-A",
        state = DuplexState(VoiceOwner("chat-A", "call-$key"), phase, transcript, reply),
        startedAtMillis = 100, endedAtMillis = endedAtMillis, muted = muted, speaker = speaker,
    )

    @Test fun realtimeCaptionProjectionKeepsDoubaoIdentityAndNeverChangesTheSourceOrUserTranscript() {
        val owner = DoubaoCallPresentationOwner()
        val raw = "可以出门。\n\n \t\n带上水。\n\n来源：\n\n1. [天气](<https://example.org>)"
        val body = snapshot(reply = raw, transcript = "用户网址https://user.example.org")
        val source = body.copy(state = body.state.copy(replySpokenCharacters = 2))
        owner.update(source)
        assertEquals("可以出门。\n带上水。", owner.state!!.reply)
        assertEquals("豆包", owner.state!!.responseLabel)
        assertEquals(2, owner.state!!.replySpokenCharacters)
        assertEquals(source.state.transcript, owner.state!!.transcript)
        assertEquals(raw, source.state.reply)
        assertEquals(source.state.captionEpoch, owner.state!!.captionEpoch)
        assertEquals(source.state.replyTextComplete, owner.state!!.replyTextComplete)
    }

    @Test fun initialConnectionUsesListeningVisualWithoutChangingTheBackendPhase() {
        val owner = DoubaoCallPresentationOwner()
        for (phase in listOf(DuplexPhase.IDLE, DuplexPhase.CONNECTING)) {
            val source = snapshot(phase = phase)
            owner.update(source)
            assertEquals(phase, source.state.phase)
            assertEquals(DoubaoCallVisualState.LISTENING, owner.state!!.visualState)
            assertEquals(100L, owner.state!!.startedAtMillis)
            owner.minimize(1)
            owner.update(source)
            assertEquals(MINI, owner.state!!.presentation)
            assertEquals(DoubaoCallVisualState.LISTENING, owner.state!!.visualState)
            owner.expand(1)
            assertEquals(EXPANDED, owner.state!!.presentation)
        }
    }

    @Test fun mutedConnectionAndConnectionFailureKeepTheirHonestStates() {
        val owner = DoubaoCallPresentationOwner()
        owner.update(snapshot(phase = DuplexPhase.CONNECTING, muted = true))
        assertEquals(DoubaoCallVisualState.MUTED, owner.state!!.visualState)
        owner.update(snapshot(phase = DuplexPhase.FAILED, endedAtMillis = 400))
        assertEquals(DoubaoCallVisualState.ERROR, owner.state!!.visualState)
        assertEquals(400L, owner.state!!.endedAtMillis)
        owner.beginClose(1, 500)
        owner.update(snapshot(phase = DuplexPhase.CONNECTING))
        assertEquals(CLOSING, owner.state!!.presentation)
        assertEquals(DoubaoCallVisualState.ERROR, owner.state!!.visualState)
    }

    @Test fun playbackLimitExplainsTheLocalBufferInsteadOfBlamingTheConnection() {
        val owner = DoubaoCallPresentationOwner()
        val failed = snapshot(phase = DuplexPhase.FAILED, endedAtMillis = 400)
        owner.update(failed.copy(state = failed.state.copy(
            reason = DUPLEX_PLAYBACK_BUFFER_LIMIT_REASON)))
        assertEquals(DoubaoCallVisualState.ERROR, owner.state!!.visualState)
        assertEquals("语音播放缓冲已满", owner.state!!.errorTitle)
        assertTrue(owner.state!!.reason!!.contains("分段回答"))
        assertEquals(failed.state.reply, owner.state!!.reply)
    }

    @Test fun privateDefaultAndManualSpeakerSurvivePresentationChangesAndFreezeOnClose() {
        val owner = DoubaoCallPresentationOwner()
        owner.update(snapshot()); assertFalse(owner.state!!.speaker)
        owner.update(snapshot(speaker = true)); owner.minimize(1); owner.expand(1)
        assertTrue(owner.state!!.speaker)
        owner.beginClose(1, 300)
        owner.update(snapshot(speaker = false, phase = DuplexPhase.CANCELLED))
        assertTrue(owner.state!!.speaker)
        owner.finishClose(1); owner.update(snapshot(key = 2))
        assertFalse(owner.state!!.speaker)
    }

    @Test fun minimizeAndRestoreKeepTheSameCallAndControls() {
        val owner = DoubaoCallPresentationOwner()
        owner.update(snapshot(muted = true)); owner.toggleCaptions(1); owner.minimize(1)
        owner.update(snapshot(muted = true, reply = "新的字幕"))
        assertEquals(MINI, owner.state!!.presentation)
        assertEquals(100L, owner.state!!.startedAtMillis)
        assertTrue(owner.state!!.muted); assertFalse(owner.state!!.captionsEnabled)
        assertEquals("新的字幕", owner.state!!.reply)
        owner.expand(1)
        assertEquals(EXPANDED, owner.state!!.presentation)
        assertEquals(1L, owner.state!!.sessionKey)
    }

    @Test fun hangupRetainsTheLastPictureBeforeBackendPublishesCancelledOrNull() {
        val owner = DoubaoCallPresentationOwner(); owner.update(snapshot())
        assertTrue(owner.beginClose(1, 900))
        owner.update(snapshot(phase = DuplexPhase.CANCELLED, transcript = "", reply = "", endedAtMillis = 950))
        owner.update(null)
        assertEquals(CLOSING, owner.state!!.presentation)
        assertEquals("保留用户字幕", owner.state!!.transcript)
        assertEquals("保留回复", owner.state!!.reply)
        assertEquals(DoubaoCallVisualState.LISTENING, owner.state!!.visualState)
        assertEquals(900L, owner.state!!.endedAtMillis)
        owner.finishClose(1)
        assertNull(owner.state)
    }

    @Test fun repeatedHangupAndClosingControlsCannotChangeThePicture() {
        val owner = DoubaoCallPresentationOwner(); owner.update(snapshot())
        assertTrue(owner.beginClose(1, 500))
        val frozen = owner.state
        assertFalse(owner.beginClose(1, 600))
        owner.minimize(1); owner.expand(1); owner.toggleCaptions(1)
        assertEquals(frozen, owner.state)
    }

    @Test fun oldCloseCompletionCannotClearANewCallInTheSameConversation() {
        val owner = DoubaoCallPresentationOwner(); owner.update(snapshot())
        owner.beginClose(1, 500); owner.update(snapshot(key = 2)); owner.finishClose(1)
        assertEquals(2L, owner.state!!.sessionKey)
        assertEquals(EXPANDED, owner.state!!.presentation)
        assertNull(owner.state!!.endedAtMillis)
    }

    @Test fun oldOwnerActionsCannotChangeANewCall() {
        val owner = DoubaoCallPresentationOwner(); owner.update(snapshot(key = 2))
        val current = owner.state
        owner.minimize(1); owner.expand(1); owner.toggleCaptions(1)
        assertFalse(owner.beginClose(1, 800)); owner.finishClose(1)
        assertEquals(current, owner.state)
    }

    @Test fun terminalClockIsNotReplacedByHangupTime() {
        val owner = DoubaoCallPresentationOwner()
        owner.update(snapshot(phase = DuplexPhase.FAILED, endedAtMillis = 400))
        assertEquals(DoubaoCallVisualState.ERROR, owner.state!!.visualState)
        owner.beginClose(1, 900)
        assertEquals(400L, owner.state!!.endedAtMillis)
    }

    @Test fun respondingAndIdleShareTheSameStateAcrossPanelAndCapsule() {
        val owner = DoubaoCallPresentationOwner()
        owner.update(snapshot(phase = DuplexPhase.SPEAKING))
        assertEquals(DoubaoCallVisualState.RESPONDING, owner.state!!.visualState)
        owner.minimize(1)
        owner.update(snapshot(phase = DuplexPhase.SPEAKING))
        assertEquals(MINI, owner.state!!.presentation)
        assertEquals(DoubaoCallVisualState.RESPONDING, owner.state!!.visualState)
        for (phase in listOf(DuplexPhase.LISTENING, DuplexPhase.THINKING)) {
            owner.update(snapshot(phase = phase))
            assertEquals(DoubaoCallVisualState.LISTENING, owner.state!!.visualState)
            owner.expand(1)
            assertEquals(DoubaoCallVisualState.LISTENING, owner.state!!.visualState)
            owner.minimize(1)
        }
        owner.update(snapshot(phase = DuplexPhase.SPEAKING, muted = true))
        assertEquals(DoubaoCallVisualState.RESPONDING, owner.state!!.visualState)
        owner.update(snapshot(phase = DuplexPhase.THINKING, muted = true))
        assertEquals(DoubaoCallVisualState.MUTED, owner.state!!.visualState)
    }

    @Test fun clearingOnOwnerOrLifecycleChangeDropsEvenAClosingPicture() {
        val owner = DoubaoCallPresentationOwner(); owner.update(snapshot()); owner.beginClose(1, 500)
        owner.clear(); owner.finishClose(1)
        assertNull(owner.state)
    }

    @Test fun endedAndUnknownDoNotSilentlyCreateAReplacementSession() {
        val owner = DoubaoCallPresentationOwner()
        for (phase in listOf(DuplexPhase.COMPLETE, DuplexPhase.CANCELLED, DuplexPhase.UNKNOWN)) {
            owner.update(snapshot(phase = phase, endedAtMillis = 500))
            assertEquals(1L, owner.state!!.sessionKey)
            assertEquals(500L, owner.state!!.endedAtMillis)
        }
    }

    @Test fun typingAfterRestoreMinimizesEvenWhenInputNeverLostFocus() {
        val owner = DoubaoCallPresentationOwner(); owner.update(snapshot())
        assertTrue(owner.onDraftChanged("chat-A", duplexActive = true))
        assertEquals(MINI, owner.state!!.presentation)
        owner.expand(1)
        assertTrue(owner.onDraftChanged("chat-A", duplexActive = true))
        assertEquals(MINI, owner.state!!.presentation)
        assertEquals(100L, owner.state!!.startedAtMillis)
        assertEquals("保留回复", owner.state!!.reply)
    }

    @Test fun typingAfterBusinessHasStoppedRetainsClosingUntilMatchingCompletion() {
        val owner = DoubaoCallPresentationOwner(); owner.update(snapshot())
        owner.beginClose(1, 500)
        owner.update(snapshot(phase = DuplexPhase.CANCELLED, endedAtMillis = 500))
        val picture = owner.state
        assertTrue(owner.onDraftChanged("chat-A", duplexActive = false))
        assertEquals(picture, owner.state)
        owner.finishClose(2); assertEquals(picture, owner.state)
        owner.finishClose(1); assertNull(owner.state)
    }

    @Test fun ordinaryDraftPolicyDoesNotRetainAnotherConversationOrTerminalPicture() {
        val owner = DoubaoCallPresentationOwner()
        assertFalse(owner.onDraftChanged("chat-A", duplexActive = false))
        assertTrue(owner.onDraftChanged("chat-A", duplexActive = true))
        owner.update(snapshot())
        val prior = owner.state
        assertFalse(owner.onDraftChanged("chat-B", duplexActive = true))
        assertEquals(prior, owner.state)
        owner.update(snapshot(phase = DuplexPhase.COMPLETE, endedAtMillis = 500))
        assertFalse(owner.onDraftChanged("chat-A", duplexActive = false))
    }

}
