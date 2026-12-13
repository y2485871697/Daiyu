package app.daiyu.android.voice.duplex

import app.daiyu.android.diagnostics.DiagnosticEvent
import app.daiyu.android.diagnostics.DiagnosticEvent.*
import app.daiyu.android.voice.ActivityVoiceAudio
import app.daiyu.android.voice.AudioOwnerGate
import app.daiyu.android.voice.VoiceOwner
import app.daiyu.android.voice.VoiceCallOutput
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject

/** Terminal UNKNOWN is deliberately distinct: the caller must NOT automatically retry. */
enum class DuplexPhase { IDLE, CONNECTING, LISTENING, THINKING, SPEAKING, COMPLETE, CANCELLED, FAILED, UNKNOWN }
data class DuplexState(
    val owner: VoiceOwner,
    val phase: DuplexPhase = DuplexPhase.IDLE,
    val transcript: String = "",
    val reply: String = "",
    val reason: String? = null,
    val captionEpoch: Long = 0,
    val replyTextComplete: Boolean = false,
    val transcriptTextComplete: Boolean = false,
    val replySpokenCharacters: Int = 0,
)

/**
 * Single-use direct SeedDuplex call. No submit-to-chat fallback, automatic reconnect,
 * hidden preference lookup or secondary audio gate. Resources are torn down before
 * relinquishing the shared lease. Ports must obey the callback/teardown contracts.
 */
internal class DoubaoDuplexSession(
    private val owner: VoiceOwner,
    private val config: DoubaoDuplexConfig,
    private val transport: DuplexTransport,
    private val audio: DuplexAudio,
    private val gate: AudioOwnerGate = ActivityVoiceAudio.gate,
    private val recordDiagnostic: (DiagnosticEvent) -> Unit = {},
) : AutoCloseable {
    private val lock = Any()
    private val mutableState = MutableStateFlow(DuplexState(owner))
    val state: StateFlow<DuplexState> = mutableState.asStateFlow()
    private var lease: AudioOwnerGate.Lease? = null
    private var started = false
    @Volatile private var ended = false
    private var closeSent = false
    @Volatile private var microphoneMuted = false
    @Volatile private var microphoneEpoch = 0L
    val muted: Boolean get() = synchronized(lock) { microphoneMuted }
    val speaker: Boolean get() = audio.speaker
    fun setMuted(muted: Boolean): Boolean = synchronized(lock) {
        if (!current()) false else {
            if (microphoneMuted != muted) { microphoneEpoch++; microphoneMuted = muted }
            true
        }
    }
    fun setSpeaker(speaker: Boolean): Boolean = synchronized(lock) {
        current() && audio.setSpeaker(speaker)
    }
    @Volatile private var revokeFailure: Throwable? = null
    private var deadline: java.util.Timer? = null
    private val drained = java.util.concurrent.CountDownLatch(1)
    private var teardownStarted = false
    @Volatile private var teardownThread: Thread? = null
    @Volatile private var drainFailure: Throwable? = null
    private var created = false
    private var opened = false
    private var epoch = 0L
    private var turnBytes = 0L
    private var submittedFrames = 0L // Audible PCM only, since the last audio flush.
    private var responseStartFrame = 0L
    private var captionResponseDone = false
    private val replyClock = DuplexCaptionClock()
    private var playbackGeneration = 0L
    private var tailRequested = false
    private var responseId = ""
    private val discarded = LinkedHashSet<String>()
    private var suppressOutput = false
    private val interruption = DuplexInterruptionGate()
    private val text = DuplexTextStream()

    fun start(admission: () -> Boolean = { true }) {
        synchronized(lock) { check(!started && !ended) { "duplex_single_use" }; started = true }
        val token = try { gate.acquire(owner, { !ended && admission() }) {
            finishAndAwait(DuplexPhase.CANCELLED, "audio_owner_changed")
        } }
        catch (failure: Throwable) {
            synchronized(lock) { if (!ended) { ended = true; update(DuplexPhase.FAILED, "audio_admission_failed") } }
            try { teardown() } catch (cleanup: Throwable) { if (cleanup !== failure) failure.addSuppressed(cleanup) }
            throw failure
        }
        var failure = false
        synchronized(lock) {
            lease = token
            if (!ended && gate.current(token)) {
                try {
                    diagnose(DUPLEX_CONNECTING)
                    update(DuplexPhase.CONNECTING)
                    audio.observePlayback(::onPlaybackPosition)
                    audio.open { finish(DuplexPhase.FAILED, "audio_failed") }
                    deadline = java.util.Timer("doubao-duplex-deadline", true).apply {
                        schedule(object : java.util.TimerTask() {
                            override fun run() {
                                if (synchronized(lock) { current() && !created })
                                    finish(DuplexPhase.UNKNOWN, "connect_timeout_no_retry")
                            }
                        }, 15_000L)
                    }
                    transport.connect(DoubaoDuplexProtocol.request(config), listener)
                } catch (_: Exception) { failure = true }
            }
        }
        if (failure) finish(DuplexPhase.FAILED, "connect_failed")
        // Cancellation may have arrived between acquisition and installing the token.
        if (synchronized(lock) { ended }) gate.releaseAfter(token) { teardown() }
    }

    private fun current(): Boolean = !ended && lease?.let(gate::current) == true
    private fun update(phase: DuplexPhase, reason: String? = null) {
        mutableState.value = mutableState.value.copy(phase = phase, reason = reason)
    }

    // Record only fixed events. Never pass the wire payload or exception to the diagnostics store.
    private fun diagnose(event: DiagnosticEvent) {
        try { recordDiagnostic(event) } catch (_: Exception) { /* Diagnostics must not affect the call. */ }
    }

    private class EventFailure(val diagnostic: DiagnosticEvent) : RuntimeException()
    private inline fun <T> diagnosed(diagnostic: DiagnosticEvent, action: () -> T): T =
        try { action() }
        catch (limit: DuplexPlaybackBufferLimit) { throw limit }
        catch (_: Exception) { throw EventFailure(diagnostic) }

    private class SendFailure(val result: DuplexSendResult) : RuntimeException()
    private fun send(json: String) {
        val result = try { transport.send(json) } catch (_: Exception) { DuplexSendResult.UNKNOWN }
        if (result != DuplexSendResult.ACCEPTED) throw SendFailure(result)
    }

    /** Serialize mutation, but never join audio/transport threads while holding the state lock. */
    private fun event(action: () -> Unit) {
        var terminal: Pair<DuplexPhase, String>? = null
        var diagnostic: DiagnosticEvent? = null
        synchronized(lock) {
            if (!current()) return
            try { action() }
            catch (failure: SendFailure) {
                terminal = when (failure.result) {
                    DuplexSendResult.UNKNOWN -> DuplexPhase.UNKNOWN to "send_outcome_unknown_no_retry"
                    DuplexSendResult.CONNECTION_CLOSED -> DuplexPhase.UNKNOWN to "connection_closed_no_retry"
                    DuplexSendResult.CONNECTION_FAILED -> DuplexPhase.UNKNOWN to "connection_lost_no_retry"
                    DuplexSendResult.BACKPRESSURE -> DuplexPhase.FAILED to "outbound_backpressure"
                    else -> DuplexPhase.FAILED to "send_rejected"
                }
            } catch (_: DuplexPlaybackBufferLimit) {
                diagnostic = DUPLEX_PLAYBACK_BUFFER_LIMIT
                terminal = DuplexPhase.FAILED to DUPLEX_PLAYBACK_BUFFER_LIMIT_REASON
            } catch (failure: Exception) {
                diagnostic = (failure as? EventFailure)?.diagnostic ?: DUPLEX_EVENT_PROCESSING_FAILED
                terminal = DuplexPhase.FAILED to "invalid_event_or_audio"
            }
        }
        terminal?.let { finish(it.first, it.second, diagnostic = diagnostic) }
    }

    private val listener = object : DuplexTransport.Listener {
        override fun opened() = event {
            if (!opened) { opened = true; send(DoubaoDuplexProtocol.sessionCreate(config).toString()) }
        }
        override fun message(json: String) {
            if (json.length > 2_000_000) { finish(DuplexPhase.FAILED, "event_limit"); return }
            var complete = false
            event {
                val e = diagnosed(DUPLEX_EVENT_JSON_INVALID) { JSONObject(json) }
                when (e.optString("type")) {
                    "session.created" -> if (opened && !created) {
                        created = true; deadline?.cancel(); deadline = null; update(DuplexPhase.LISTENING)
                        diagnose(DUPLEX_SESSION_CREATED)
                        diagnosed(DUPLEX_CAPTURE_START_FAILED) {
                            audio.startCapture capture@ { pcm ->
                                val frameEpoch = microphoneEpoch
                                if (microphoneMuted) return@capture
                                event {
                                    // A frame waiting for the event lock across a mute/unmute
                                    // boundary is stale too; muted audio is never buffered/replayed.
                                    if (created && !microphoneMuted && frameEpoch == microphoneEpoch && pcm.isNotEmpty()) {
                                        diagnosed(DUPLEX_INPUT_PCM_INVALID) { check(pcm.size <= 64_000 && pcm.size % 2 == 0) }
                                        send(DoubaoDuplexProtocol.inputAudio(pcm))
                                    }
                                }
                            }
                        }
                    }
                    "conversation.item.input_audio_transcription.started",
                    "conversation.item.input_audio_transcription.failed" -> interruption.started()
                    "conversation.item.input_audio_transcription.delta",
                    "conversation.item.input_audio_transcription.completed" -> {
                        val done = e.optString("type").endsWith(".completed")
                        interruption.transcript(DoubaoDuplexProtocol.eventText(e), done) {
                            retireCurrentResponse()
                            suppressOutput = true; playbackGeneration++; tailRequested = false
                            epoch++; flushPlayback(); turnBytes = 0
                            resetReplyClock()
                            mutableState.value = mutableState.value.copy(transcript = "", reply = "", captionEpoch = state.value.captionEpoch + 1,
                                replyTextComplete = false, transcriptTextComplete = false, replySpokenCharacters = 0)
                        }?.let { recognized ->
                            check(recognized.length <= 100_000)
                            mutableState.value = mutableState.value.copy(
                                transcript = DuplexAsrHypothesis.display(state.value.transcript, recognized, done),
                                transcriptTextComplete = done,
                                phase = if (done) DuplexPhase.THINKING else DuplexPhase.LISTENING)
                        }
                    }
                    "response.output_audio.started" -> if (acceptResponse(e, true)) {
                        if (captionResponseDone && e.optString("response_id").isEmpty()) clearReplyForNextResponse()
                        if (turnBytes == 0L) {
                            playbackGeneration++; tailRequested = false
                            responseStartFrame = submittedFrames
                        }
                        update(DuplexPhase.SPEAKING)
                    }
                    "response.output_text.delta", "response.output_text.done" -> if (acceptResponse(e, false)) {
                        val reply = text.accept(e)
                        val completeText = e.optString("type") == "response.output_text.done"
                        replyClock.updateText(VoiceCallOutput.text(reply, completeText), completeText)
                        mutableState.value = mutableState.value.copy(reply = reply, replyTextComplete = completeText,
                            replySpokenCharacters = replyClock.visible)
                    }
                    "response.output_audio.delta" -> if (acceptResponse(e, false)) {
                        val bytes = diagnosed(DUPLEX_OUTPUT_BASE64_INVALID) {
                            java.util.Base64.getDecoder().decode(DoubaoDuplexProtocol.audioPayload(e).filterNot(Char::isWhitespace))
                        }
                        diagnosed(DUPLEX_OUTPUT_PCM_UNALIGNED) { check(bytes.size % 2 == 0) }
                        if (bytes.isNotEmpty()) {
                            if (tailRequested) {
                                playbackGeneration++; tailRequested = false
                                replyClock.extendAudio()
                            }
                            if (turnBytes == 0L) responseStartFrame = submittedFrames
                            turnBytes += bytes.size
                            diagnosed(DUPLEX_PLAYBACK_ENQUEUE_FAILED) { audio.enqueue(bytes, epoch) }
                            submittedFrames += bytes.size / 2
                            update(DuplexPhase.SPEAKING)
                        }
                    }
                    "response.output_audio.done" -> if (acceptResponse(e, false)) {
                        diagnosed(DUPLEX_OUTPUT_DONE_WITHOUT_PCM) { check(turnBytes > 0) }
                        finishResponsePlayback()
                    }
                    "response.canceled" -> if (acceptResponse(e, false)) {
                        retireCurrentResponse()
                        playbackGeneration++; tailRequested = false
                        epoch++; flushPlayback(); suppressOutput = true; update(DuplexPhase.LISTENING)
                    }
                    "response.done" -> if (acceptResponse(e, false)) {
                        captionResponseDone = true
                        finishResponsePlayback()
                    }
                    "error" -> throw EventFailure(DUPLEX_PROVIDER_ERROR) // Never surface server details.
                    "session.closed" -> complete = true
                    // Unknown extensions are ignored, never resent or translated into OpenAI events.
                }
            }
            if (complete) finish(DuplexPhase.COMPLETE)
        }
        override fun failed() = finish(DuplexPhase.UNKNOWN, "connection_lost_no_retry")
        override fun closed() = finish(DuplexPhase.UNKNOWN, "connection_closed_no_retry")
    }

    private fun flushPlayback() = diagnosed(DUPLEX_PLAYBACK_FLUSH_FAILED) {
        audio.flush(epoch)
        submittedFrames = 0L; responseStartFrame = 0L
    }

    private fun resetReplyClock() {
        text.reset(); replyClock.reset(); captionResponseDone = false
        responseStartFrame = submittedFrames
    }

    private fun clearReplyForNextResponse() {
        resetReplyClock(); turnBytes = 0
        playbackGeneration++; tailRequested = false
        val previous = mutableState.value
        if (previous.reply.isNotEmpty() || previous.replyTextComplete) {
            mutableState.value = previous.copy(reply = "", replyTextComplete = false, replySpokenCharacters = 0)
        }
    }

    private fun publishReplyPosition() {
        val previous = mutableState.value
        val position = replyClock.visible
        if (position != previous.replySpokenCharacters) mutableState.value = previous.copy(replySpokenCharacters = position)
    }

    private fun onPlaybackPosition(audioEpoch: Long, frames: Long) = event {
        if (audioEpoch == epoch && !suppressOutput && turnBytes > 0 && frames > responseStartFrame) {
            replyClock.played((frames - responseStartFrame).coerceAtMost(turnBytes / 2))
            publishReplyPosition()
        }
    }

    private fun finishResponsePlayback() {
        if (tailRequested) return
        if (turnBytes == 0L) {
            // Definitive text-only response has no audio timeline to follow.
            replyClock.finish(); publishReplyPosition(); update(DuplexPhase.LISTENING)
            return
        }
        replyClock.endAudio(turnBytes / 2); publishReplyPosition()
        tailRequested = true
        val generation = playbackGeneration
        val audioEpoch = epoch
        val id = responseId
        diagnosed(DUPLEX_PLAYBACK_TAIL_FAILED) {
            audio.finishPlayback(audioEpoch) {
                event {
                    if (generation == playbackGeneration && audioEpoch == epoch &&
                        (id.isEmpty() || id == responseId) && tailRequested) {
                        replyClock.finish(); publishReplyPosition(); update(DuplexPhase.LISTENING)
                    }
                }
            }
        }
    }

    private fun retireCurrentResponse() {
        if (responseId.isNotEmpty()) {
            discarded.add(responseId)
            check(discarded.size <= 4096) { "response_limit" }
        }
    }

    private fun acceptResponse(e: JSONObject, boundary: Boolean): Boolean {
        val id = e.optString("response_id")
        if (id.isNotEmpty() && id in discarded) return false
        // After truncation, unidentified late deltas cannot be distinguished safely.
        // Resume only at an explicit audio boundary or a distinct identified response.
        if (suppressOutput) {
            if (!boundary && (id.isEmpty() || id == responseId)) return false
            suppressOutput = false
            clearReplyForNextResponse()
        }
        if (id.isNotEmpty()) {
            if (responseId.isNotEmpty() && id != responseId) {
                retireCurrentResponse()
                clearReplyForNextResponse()
            }
            responseId = id
        }
        return created
    }

    override fun close() = finishAndAwait(DuplexPhase.CANCELLED, "stopped")

    private fun finishAndAwait(phase: DuplexPhase, reason: String) {
        finish(phase, reason)
        awaitDrain()
    }

    private fun awaitDrain() {
        if (Thread.currentThread() === teardownThread) return
        check(drained.await(5, java.util.concurrent.TimeUnit.SECONDS)) { "duplex_release_pending" }
        drainFailure?.let { throw it }
    }

    /** Hangup fences callbacks and silences hardware/aborts I/O before returning; never joins. */
    fun stop() = finish(DuplexPhase.CANCELLED, "stopped", asynchronous = true)

    private fun finish(
        phase: DuplexPhase,
        reason: String? = null,
        asynchronous: Boolean = false,
        diagnostic: DiagnosticEvent? = null,
    ) {
        val token: AudioOwnerGate.Lease?
        val sendClose: Boolean
        synchronized(lock) {
            if (ended) return
            ended = true; epoch++; token = lease
            (diagnostic ?: when (reason) {
                "connect_failed" -> DUPLEX_CONNECT_FAILED
                "connect_timeout_no_retry" -> DUPLEX_CONNECT_TIMEOUT
                "connection_closed_no_retry" -> DUPLEX_SOCKET_CLOSED
                "connection_lost_no_retry" -> DUPLEX_SOCKET_FAILED
                "send_outcome_unknown_no_retry" -> DUPLEX_SEND_UNKNOWN
                "send_rejected" -> DUPLEX_SEND_FAILED
                "outbound_backpressure" -> DUPLEX_SEND_BACKPRESSURE
                "audio_failed" -> DUPLEX_AUDIO_WORKER_FAILED
                "event_limit" -> DUPLEX_EVENT_LIMIT
                else -> null
            })?.let(::diagnose)
            update(phase, reason)
            deadline?.cancel(); deadline = null
            sendClose = opened && !closeSent && phase != DuplexPhase.UNKNOWN && !asynchronous
            closeSent = true
        }
        // Do not carry the state lock across any platform operation or worker join.
        try { audio.stopImmediately() } catch (t: Throwable) { revokeFailure = t }
        // Best effort protocol close only on the existing waiting close path; never retry it.
        if (sendClose) try { transport.send(DoubaoDuplexProtocol.sessionClose()) } catch (_: Exception) { }
        try { transport.abort() } catch (t: Throwable) { if (revokeFailure == null) revokeFailure = t }
        val release = {
            // The lease stays held until actual drain. A competing acquire invokes close()
            // and waits for the same drain, so it cannot commit in the scheduling gap.
            if (token == null || !gate.releaseAfter(token) { teardown() }) teardown()
        }
        if (asynchronous) Thread({
            try { release() } catch (_: Throwable) { /* drainFailure + poisoned gate retain failure */ }
        }, "doubao-duplex-drain").apply { isDaemon = true; start() }
        else release()
    }

    private fun teardown() {
        val first = synchronized(lock) {
            if (teardownStarted) false else { teardownStarted = true; teardownThread = Thread.currentThread(); true }
        }
        if (!first) { awaitDrain(); return }
        var failure: Throwable? = revokeFailure
        try {
            try { audio.closeAndDrain() } catch (t: Throwable) { if (failure == null) failure = t }
            try { transport.closeAndDrain() } catch (t: Throwable) { if (failure == null) failure = t }
        } finally {
            drainFailure = failure
            teardownThread = null
            drained.countDown()
        }
        failure?.let { throw it }
    }
}
