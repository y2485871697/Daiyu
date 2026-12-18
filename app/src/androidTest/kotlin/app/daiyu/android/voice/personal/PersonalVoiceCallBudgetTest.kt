package app.daiyu.android.voice.personal

import app.daiyu.android.UNIVERSAL_PERSONAL_SEGMENT_AUDIO_MS
import app.daiyu.android.UNIVERSAL_PERSONAL_SEGMENT_CODE_POINTS
import app.daiyu.android.VoiceCallPresentationOwner
import app.daiyu.android.personalPlaybackFailure
import app.daiyu.android.universalPersonalVoiceCascadeLimits
import app.daiyu.android.voice.AudioOwnerGate
import app.daiyu.android.voice.SpeechOutput
import app.daiyu.android.voice.VoiceOwner
import app.daiyu.android.voice.control.*
import org.junit.Assert.*
import org.junit.Test

/** Real call controller, segmenter and grants on Android. No microphone, reference or network. */
class PersonalVoiceCallBudgetTest {
    private class Call : VoiceControlPorts {
        var now = 0L
        var binding = PersonalVoiceCascadeBinding("a".repeat(64), "rev", "voice", "b".repeat(64))
        val authorization = PersonalVoiceCallAuthorization(binding, universalPersonalVoiceCascadeLimits(VoiceControlLimits()),
            { binding }, { true }, { now })
        val controller = VoiceCallController(this)
        val submitted = mutableListOf<String>()
        var failOutput = false
        var beforeUpload: () -> Unit = {}
        private val queue = ArrayDeque<() -> Unit>()
        private lateinit var input: VoiceControlPorts.RecognitionEvents
        private lateinit var reply: String
        private val gate = AudioOwnerGate()
        private val profile = VoiceControlProfile("fixture", 0, "fixture")
        private val permit = checkNotNull(controller.start(profile))
        fun say(text: String) {
            reply = text
            input.finalResult("test")
            while (queue.isNotEmpty()) queue.removeFirst().invoke()
        }
        fun stopMessage(): String? {
            val ui = VoiceCallPresentationOwner()
            ui.begin("chat", permit, 0L, null, "gpt")
            ui.update(controller.state.value, false, false, null, now)
            return ui.state?.reason
        }
        override fun dispatch(action: () -> Unit) { queue.addLast(action) }
        override fun nowMillis() = now
        override fun schedule(delayMillis: Long, action: () -> Unit) = VoiceControlCancellation {}
        override fun entrySnapshot(profile: VoiceControlProfile) =
            VoiceEntrySnapshot("chat", "life", setOf(VoiceEntryMode.UNIVERSAL), true, true, microphoneGranted = true)
        override fun admission(permit: VoiceControlPermit) = VoiceAdmission.READY
        override fun requestMicrophonePermission(permit: VoiceControlPermit) = error("unexpected permission")
        override fun recognize(turn: VoiceControlTurn, events: VoiceControlPorts.RecognitionEvents): VoiceControlRecognition {
            input = events
            return object : VoiceControlRecognition { override fun closeAndDrain() {} }
        }
        private fun VoiceAssistantOwner.identity() = PersonalVoiceCascadeOwner(conversationId, runId, messageId)
        override fun submit(turn: VoiceControlTurn, finalText: String, result: (VoiceControlReceipt) -> Unit) {
            val owner = VoiceAssistantOwner("chat", "run-${turn.number}", "msg-${turn.number}")
            authorization.reserve(turn)
            authorization.accepted(turn, owner.identity())
            result(VoiceControlReceipt.Accepted(turn.requestId, "receipt", owner))
        }
        override fun observe(owner: VoiceAssistantOwner, body: (VoiceAssistantBody) -> Unit): VoiceControlCancellation {
            body(VoiceAssistantBody(owner, reply, VoiceBodyStatus.COMPLETE))
            return VoiceControlCancellation {}
        }
        override fun playback(turn: VoiceControlTurn, owner: VoiceAssistantOwner, drained: () -> Unit,
            failed: () -> Unit): VoiceControlPlayback {
            val answer = authorization.answer(turn, owner.identity())
            val output = object : SpeechOutput {
                override fun speak(text: String, events: SpeechOutput.Events) {
                    val id = "segment-${submitted.size}"
                    beforeUpload()
                    val cap = try { answer.consume(id, text, UNIVERSAL_PERSONAL_SEGMENT_AUDIO_MS) }
                    catch (_: IllegalStateException) { events.failed("denied"); return }
                    assertEquals(15_000L, cap)
                    submitted += text
                    events.started()
                    if (failOutput) events.failed("decoder") else events.completed()
                }
                override fun stop() {}
                override fun close() {}
            }
            val playback = AndroidUniversalPlayback(VoiceOwner(owner.conversationId, owner.runId), output,
                answer::current, ::dispatch, drained, failed, gate, UNIVERSAL_PERSONAL_SEGMENT_CODE_POINTS)
            playback.start()
            return object : VoiceControlPlayback by playback {
                override val failureReason get() = personalPlaybackFailure(authorization)
                override fun closeAndDrain() { answer.close(); playback.closeAndDrain() }
            }
        }
        override fun stopAcceptedRun(owner: VoiceAssistantOwner) {}
        override fun revoke(permit: VoiceControlPermit) = authorization.revoke()
    }

    @Test fun twoRepliesContinueAtSegment25After156Seconds() {
        val call = Call()
        call.say("第一句。".repeat(11))
        call.now = 156_000L
        call.say("第二句。".repeat(13) + "继续。")
        assertEquals(25, call.submitted.size)
        assertEquals("继续。", call.submitted.last())
        assertTrue(call.controller.state.value.active)
        assertEquals(24_000L, call.authorization.remainingMillis())
        call.controller.close()
    }

    @Test fun newCallReservationsMatchAllAllowedSegmentsWithoutExtendingWallClockExpiry() {
        assertEquals(PersonalVoiceCascadeLimits(150, 4_800, 2_250_000L, 180_000L),
            universalPersonalVoiceCascadeLimits(VoiceControlLimits()))
        assertEquals(PersonalVoiceCascadeLimits(50, 1_600, 750_000L, 60_000L),
            universalPersonalVoiceCascadeLimits(VoiceControlLimits(maxTurns = 1, durationMillis = 60_000L)))
        val call = Call()
        val segment = "字".repeat(31) + "😀"
        call.say(segment.repeat(75))
        call.now = 179_999L
        call.say(segment.repeat(75))
        assertEquals(List(150) { segment }, call.submitted)
        assertTrue(call.controller.state.value.active)
        assertEquals(1L, call.authorization.remainingMillis())
        call.now++
        assertFalse(call.authorization.current())
        assertEquals(VoiceControlStopReason.EXPIRED, personalPlaybackFailure(call.authorization))
        call.controller.close()
    }

    @Test fun request151IsBlockedAcrossAnswersAndNotReportedAsDecoderFailure() {
        val call = Call()
        call.say("字。".repeat(149))
        call.say("末段。")
        assertTrue(call.controller.state.value.active)
        assertNull(call.authorization.limitReached)
        call.say("超额。")
        assertEquals(150, call.submitted.size)
        assertEquals("末段。", call.submitted.last())
        assertEquals(VoiceControlStopReason.PERSONAL_VOICE_LIMIT, call.controller.state.value.reason)
        assertEquals("本次个人音色合成已达上限，请重新拨打", call.stopMessage())
        assertFalse(call.authorization.current())
    }

    @Test fun expiryJustBeforeUploadIsNotAPlaybackFailure() {
        val call = Call()
        call.beforeUpload = { call.now = 180_000L }
        call.say("正文。")
        assertTrue(call.submitted.isEmpty())
        assertEquals(VoiceControlStopReason.EXPIRED, call.controller.state.value.reason)
        assertEquals("本次个人音色授权已到期，请重新拨打", call.stopMessage())
    }

    @Test fun playbackFailureStillUsesPlayerMessage() {
        val call = Call()
        call.failOutput = true
        call.say("正文。")
        assertEquals(VoiceControlStopReason.PLAYBACK_FAILED, call.controller.state.value.reason)
        assertEquals("语音播放失败，请重新拨打", call.stopMessage())
        assertNull(call.authorization.limitReached)
    }

    @Test fun staleBindingsRevocationAndDuplicateRequestsDoNotBecomeBudgetFailures() {
        repeat(3) { reason ->
            val call = Call()
            val auth = call.authorization
            val ticket = Any()
            val owner = PersonalVoiceCascadeOwner("chat", "run", "msg")
            auth.reserve(ticket); auth.accepted(ticket, owner)
            val answer = auth.answer(ticket, owner)
            answer.consume("one", "甲", 15_000L)
            when (reason) {
                0 -> call.binding = call.binding.copy(configurationRevision = "changed")
                1 -> auth.revoke()
            }
            try { answer.consume(if (reason == 2) "one" else "two", "乙", 15_000L); fail("expected denial") }
            catch (_: IllegalStateException) {}
            assertFalse(auth.current())
            assertNull(auth.limitReached)
            call.controller.close()
        }
    }
}
