package app.daiyu.android

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import app.daiyu.android.voice.*
import app.daiyu.android.diagnostics.DiagnosticEvent
import app.daiyu.android.diagnostics.DiagnosticLogStore
import app.daiyu.android.diagnostics.RuntimeDiagnostics
import app.daiyu.android.voice.network.VoiceNetworkAdapters
import app.daiyu.android.voice.providers.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

/** Explicit automatic personal-voice reservations use the prepared track, not text estimates. */
internal object RemoteVoicePlaybackBudget {
    fun accepts(durationMs: Long, limitMs: Long): Boolean = durationMs > 0 && limitMs > 0 && durationMs <= limitMs
}

/** Existing VoiceHost owns the ONLY audio lease. All media commands/callbacks are main-confined. */
internal class RemoteVoiceHostPlayer(
    private val context: Context,
    private val scope: CoroutineScope,
    private val runtime: ControllerVoiceRuntime,
    private val frozen: FrozenVoiceSpeech,
    transport: VoiceHttpTransport? = null,
    private val diagnostics: DiagnosticLogStore? = null,
    private val pcmFactory: (AudioAttributes, () -> Unit) -> StreamingPcmPlayer = ::androidStreamingPcmPlayer,
    private val temporaryVoiceOwner: String? = null,
    private val previewRate: Float = 1f,
    private val previewWaveform: app.daiyu.android.voice.PreviewWaveform? = null,
    private val previewAttempt: MimoPreviewTrace.Attempt? = null,
) : VoiceHostPlayer {
    private val transport = transport ?: VoiceNetworkAdapters.speechHttp(frozen.configuration.speech().engine, diagnostics)
    private val mutable = MutableStateFlow(SpeechPlaybackState())
    override val state = mutable.asStateFlow()
    private var owner: String? = null
    private var job: Job? = null
    private var deadline: Job? = null
    private var progressJob: Job? = null
    private var meter: PreviewAudioMeter? = null
    private var pcm: StreamingPcmPlayer? = null
    private var player: MediaPlayer? = null
    private var focus: SpeechAudioFocus? = null
    private var releasing = false
    private var file: File? = null
    @Volatile private var closed = false
    private var releaseFailure: Throwable? = null
    private val handler = Handler(Looper.getMainLooper())
    private val unobserve: () -> Unit = runtime.observeInvalidation { profile ->
        if (profile == null || profile == frozen.profile) releaseOnMain(handler) { closeStrict() }
    }
    override fun bindOwner(owner: String): Unit = releaseOnMain(handler) {
        check(!closed)
        if (this.owner != null && this.owner != owner) releaseMedia()
        this.owner = owner
    }
    override fun play(owner: String, requestId: String, text: String): Boolean {
        var accepted = false
        releaseOnMain(handler) { accepted = playOnMain(owner, requestId, text) }
        return accepted
    }
    private fun speechCurrent(): Boolean = runtime.current(frozen) && frozen.upload?.current() != false
    private fun playOnMain(owner: String, requestId: String, text: String): Boolean {
        if (closed || !scope.isActive || releaseFailure != null || this.owner != owner || !speechCurrent()) return false
        val config = frozen.configuration
        if (config.voice.startsWith("mimo-local-") && frozen.reference == null) return false
        releaseMedia()
        mutable.value = SpeechPlaybackState(owner, requestId, SpeechPhase.QUEUED)
        diagnostics?.recordAsync(DiagnosticEvent.SPEECH_PLAYER_QUEUED)
        deadline = scope.launch(Dispatchers.Main.immediate) {
            delay(VoiceNetworkAdapters.speechTimeoutMillis(config.speech().engine))
            if (!closed && mutable.value.requestId == requestId && mutable.value.phase == SpeechPhase.QUEUED && player == null) {
                finish(owner, requestId, false, SpeechError.SYNTHESIS_TIMEOUT)
            }
        }
        val synthesisJob = scope.launch(Dispatchers.Main.immediate) {
            try {
                // Telephone captions need the complete track duration before playback starts.
                if (temporaryVoiceOwner == null && config.speech().engine == SpeechEngine.DOUBAO && !DoubaoSpeech.usesCreate(config.model) &&
                    frozen.upload == null && transport is VoiceHttpStreamingTransport) {
                    streamPcm(owner, requestId, text, transport)
                    return@launch
                }
                var cap = frozen.playbackLimitMs
                val bytes = withContext(Dispatchers.IO) {
                    check(speechCurrent())
                    val reference = frozen.reference?.let { value -> PersonalVoiceReference { id, provider ->
                        check(id == config.voice && provider == config.referenceOwner() && speechCurrent())
                        value
                    } }
                    // This wrapper is the last application boundary before actual HTTP execute.
                    // Each attempt consumes one grant, including failures and UNKNOWN results.
                    val guarded = VoiceHttpTransport { request, maxBytes ->
                        ensureActive()
                        check(!closed && runtime.referenceStillCurrent(frozen))
                        cap = try {
                            frozen.upload?.consume(requestId, text) ?: frozen.playbackLimitMs
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            throw VoiceProviderException("个人声音授权已失效", SpeechSynthesisFailureKind.AUTHORIZATION)
                        }
                        check(cap in 1..frozen.playbackLimitMs)
                        check(!closed && speechCurrent())
                        diagnostics?.recordAsync(DiagnosticEvent.SPEECH_HTTP_STARTED)
                        try {
                            previewAttempt?.sending(text, request.body)
                            transport.execute(request, maxBytes).also {
                                diagnostics?.recordAsync(DiagnosticEvent.SPEECH_HTTP_COMPLETED)
                            }
                        } catch (cancelled: CancellationException) {
                            diagnostics?.recordAsync(DiagnosticEvent.SPEECH_HTTP_CANCELLED)
                            throw cancelled
                        } catch (failure: Exception) {
                            diagnostics?.recordAsync(DiagnosticEvent.SPEECH_HTTP_FAILED)
                            throw failure
                        }
                    }
                    val account = if (frozen.doubaoResolver != null) frozen.doubaoResolver.invoke() else frozen.doubaoPersonal
                    SpeechSynthesisClient(guarded, reference, onFailure = { failure ->
                        previewAttempt?.mark(RuntimeDiagnostics.Code.MIMO_SYNTHESIS_FAILED)
                        val code = when (failure.kind) {
                            SpeechSynthesisFailureKind.REQUEST -> RuntimeDiagnostics.Code.SPEECH_REQUEST_INVALID
                            SpeechSynthesisFailureKind.AUTHORIZATION -> RuntimeDiagnostics.Code.SPEECH_AUTHORIZATION_DENIED
                            SpeechSynthesisFailureKind.TRANSPORT -> RuntimeDiagnostics.Code.SPEECH_TRANSPORT_FAILED
                            SpeechSynthesisFailureKind.HTTP_STATUS -> RuntimeDiagnostics.Code.SPEECH_HTTP_REJECTED
                            SpeechSynthesisFailureKind.RESPONSE_SIZE -> RuntimeDiagnostics.Code.SPEECH_RESPONSE_TOO_LARGE
                            SpeechSynthesisFailureKind.EMPTY_RESPONSE -> RuntimeDiagnostics.Code.SPEECH_RESPONSE_EMPTY
                            SpeechSynthesisFailureKind.AUDIO_DECODE -> RuntimeDiagnostics.Code.SPEECH_AUDIO_REJECTED
                            SpeechSynthesisFailureKind.AUDIO_SIZE -> RuntimeDiagnostics.Code.SPEECH_AUDIO_SIZE_INVALID
                        }
                        RuntimeDiagnostics.event(RuntimeDiagnostics.Stage.SPEECH_SYNTHESIS, code,
                            size = failure.responseBytes.toLong(), count = failure.httpStatus?.toLong() ?: -1)
                    }).synthesize(config.speech(), text, config.voice, account).also { previewAttempt?.decoded(it) }
                }
                diagnostics?.recordAsync(DiagnosticEvent.SPEECH_AUDIO_DECODED)
                ensureActive()
                if (closed || mutable.value.requestId != requestId) return@launch
                if (!speechCurrent()) {
                    finish(owner, requestId, false)
                    return@launch
                }
                deadline?.cancel(); deadline = null
                // The original player starts manual read-aloud after native preparation.
                file = temporaryVoiceOwner?.let { app.daiyu.android.voice.control.VoiceCallTempFiles.audio(context.cacheDir, it) }
                    ?: File.createTempFile("voice-", ".audio", context.cacheDir)
                checkNotNull(file).writeBytes(SpeechAudioFile.normalize(bytes))
                diagnostics?.recordAsync(DiagnosticEvent.SPEECH_AUDIO_STORED)
                val next = MediaPlayer()
                player = next
                val attributes = AudioAttributes.Builder().setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .setUsage(AudioAttributes.USAGE_MEDIA).build()
                next.setAudioAttributes(attributes)
                next.setVolume(1f, 1f)
                next.isLooping = false
                next.setOnPreparedListener { source ->
                    if (closed || player !== source || !speechCurrent()) {
                        if (player === source) finish(owner, requestId, false)
                    } else try {
                        diagnostics?.recordAsync(DiagnosticEvent.SPEECH_NATIVE_PREPARED)
                        deadline?.cancel(); deadline = null
                        // Manual read-aloud starts unknown/long tracks as in the original player.
                        // Only an explicit automatic personal-voice grant reserves audio duration.
                        if (frozen.upload != null) {
                            val duration = source.duration.toLong()
                            if (!RemoteVoicePlaybackBudget.accepts(duration, cap)) {
                                diagnostics?.recordAsync(if (duration <= 0) DiagnosticEvent.SPEECH_PERSONAL_AUDIO_DURATION_INVALID
                                    else DiagnosticEvent.SPEECH_PERSONAL_AUDIO_CAP_EXCEEDED)
                                finish(owner, requestId, false)
                                return@setOnPreparedListener
                            }
                        }
                        val lease = SpeechAudioFocus(context,
                            attributes, handler) {
                            if (!closed && player === source) finish(owner, requestId, false, SpeechError.AUDIO_FOCUS_LOST)
                        }
                        focus = lease
                        if (!lease.acquire()) {
                            diagnostics?.recordAsync(DiagnosticEvent.SPEECH_FOCUS_DENIED)
                            finish(owner, requestId, false, SpeechError.AUDIO_FOCUS_DENIED)
                            return@setOnPreparedListener
                        }
                        diagnostics?.recordAsync(DiagnosticEvent.SPEECH_FOCUS_GRANTED)
                        if (closed || player !== source || !speechCurrent()) {
                            if (player === source) finish(owner, requestId, false)
                            return@setOnPreparedListener
                        }
                        if (previewRate != 1f) source.playbackParams = android.media.PlaybackParams().setSpeed(previewRate.coerceIn(.75f, 2f))
                        source.start()
                        previewAttempt?.started()
                        previewWaveform?.let { wave ->
                            meter = PreviewAudioMeter(wave).also { it.start(scope, checkNotNull(file), source) }
                        }
                        diagnostics?.recordAsync(DiagnosticEvent.SPEECH_NATIVE_STARTED)
                        mutable.value = SpeechPlaybackState(owner, requestId, SpeechPhase.SPEAKING)
                        progressJob = scope.launch(Dispatchers.Main.immediate) {
                            while (!closed && player === source && mutable.value.requestId == requestId) {
                                val shown = speechProgressCharacters(text, source.currentPosition.toLong(), source.duration.toLong())
                                if (shown > mutable.value.spokenCharacters) mutable.value = mutable.value.copy(spokenCharacters = shown)
                                delay(40)
                            }
                        }
                        // Secondary wall-clock cutoff as well as rejecting over-limit media durations.
                        if (closed || player !== source) return@setOnPreparedListener
                        deadline = scope.launch(Dispatchers.Main.immediate) {
                            delay(cap)
                            if (!closed && player === source) finish(owner, requestId, false)
                        }
                    } catch (_: Exception) { finish(owner, requestId, false) }
                }
                next.setOnCompletionListener { if (!closed && player === it) finish(owner, requestId, true) }
                next.setOnErrorListener { source, _, _ ->
                    if (!closed && player === source) finish(owner, requestId, false)
                    true
                }
                next.setDataSource(checkNotNull(file).absolutePath)
                deadline = scope.launch(Dispatchers.Main.immediate) {
                    delay(PREPARATION_TIMEOUT_MS)
                    if (!closed && player === next && mutable.value.phase == SpeechPhase.QUEUED) {
                        finish(owner, requestId, false, SpeechError.PREPARATION_TIMEOUT)
                    }
                }
                diagnostics?.recordAsync(DiagnosticEvent.SPEECH_NATIVE_PREPARING)
                next.prepareAsync()
            } catch (cancelled: CancellationException) {
                diagnostics?.recordAsync(DiagnosticEvent.SPEECH_PLAYER_CANCELLED)
                throw cancelled
            }
            catch (_: Exception) {
                if (!closed && mutable.value.requestId == requestId) finish(owner, requestId, false)
            }
        }
        job = synthesisJob
        synthesisJob.invokeOnCompletion { cause ->
            if (cause is CancellationException) releaseOnMain(handler) {
                if (!closed && job === synthesisJob && mutable.value.requestId == requestId &&
                    mutable.value.phase in setOf(SpeechPhase.QUEUED, SpeechPhase.SPEAKING)) finish(owner, requestId, false)
            }
        }
        return true
    }
    private suspend fun streamPcm(owner: String, requestId: String, text: String, stream: VoiceHttpStreamingTransport) {
        val attributes = AudioAttributes.Builder().setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .setUsage(AudioAttributes.USAGE_MEDIA).build()
        var output: StreamingPcmPlayer? = null
        var receivedAudio = false
        try {
            withContext(Dispatchers.IO) {
                val account = if (frozen.doubaoResolver != null) frozen.doubaoResolver.invoke() else frozen.doubaoPersonal
                DoubaoPcmSynthesis(stream).synthesize(frozen.configuration.speech(), text, frozen.configuration.voice, account,
                    beforeSend = {
                        check(!closed && runtime.referenceStillCurrent(frozen) && speechCurrent())
                        diagnostics?.recordAsync(DiagnosticEvent.SPEECH_HTTP_STARTED)
                    }) { bytes ->
                    ensureActive()
                    check(!closed && speechCurrent())
                    if (!receivedAudio) {
                        receivedAudio = true
                        diagnostics?.recordAsync(DiagnosticEvent.SPEECH_STREAM_AUDIO_RECEIVED)
                        withContext(Dispatchers.Main.immediate) {
                            check(!closed && mutable.value.requestId == requestId && speechCurrent())
                            var leasedOutput: StreamingPcmPlayer? = null
                            val lease = SpeechAudioFocus(context, attributes, handler) {
                                if (!closed && leasedOutput != null && pcm === leasedOutput) {
                                    finish(owner, requestId, false, SpeechError.AUDIO_FOCUS_LOST)
                                }
                            }
                            focus = lease
                            if (!lease.acquire()) {
                                diagnostics?.recordAsync(DiagnosticEvent.SPEECH_FOCUS_DENIED)
                                finish(owner, requestId, false, SpeechError.AUDIO_FOCUS_DENIED)
                                throw CancellationException("speech_focus_denied")
                            }
                            diagnostics?.recordAsync(DiagnosticEvent.SPEECH_FOCUS_GRANTED)
                            lateinit var created: StreamingPcmPlayer
                            created = pcmFactory(attributes) {
                                handler.post {
                                    if (!closed && pcm === created && mutable.value.requestId == requestId && speechCurrent()) {
                                        diagnostics?.recordAsync(DiagnosticEvent.SPEECH_STREAM_PLAYBACK_STARTED)
                                        mutable.value = SpeechPlaybackState(owner, requestId, SpeechPhase.SPEAKING)
                                        if (closed || pcm !== created) return@post
                                        deadline?.cancel()
                                        deadline = scope.launch(Dispatchers.Main.immediate) {
                                            delay(frozen.playbackLimitMs)
                                            if (!closed && pcm === created) finish(owner, requestId, false)
                                        }
                                    }
                                }
                            }
                            leasedOutput = created
                            pcm = created
                            output = created
                        }
                    }
                    checkNotNull(output).write(bytes)
                }
                diagnostics?.recordAsync(DiagnosticEvent.SPEECH_HTTP_COMPLETED)
                checkNotNull(output).drain()
                diagnostics?.recordAsync(DiagnosticEvent.SPEECH_STREAM_DRAINED)
            }
            currentCoroutineContext().ensureActive()
            if (!closed && pcm === output && mutable.value.requestId == requestId && speechCurrent()) {
                finish(owner, requestId, true)
            }
        } catch (cancelled: CancellationException) {
            diagnostics?.recordAsync(DiagnosticEvent.SPEECH_HTTP_CANCELLED)
            throw cancelled
        } catch (failure: Exception) {
            diagnostics?.recordAsync(DiagnosticEvent.SPEECH_HTTP_FAILED)
            throw failure
        }
    }

    private fun finish(owner: String, requestId: String, success: Boolean,
        error: SpeechError = SpeechError.PLAYBACK_FAILED) {
        diagnostics?.recordAsync(if (success) DiagnosticEvent.SPEECH_PLAYER_COMPLETED else DiagnosticEvent.SPEECH_PLAYER_FAILED)
        // Fence callbacks before strict release. Release failures propagate to the existing poisoned gate.
        try { releaseMedia() } catch (_: Throwable) { /* Latched; closeStrict MUST report this to the gate. */ }
        mutable.value = if (success && releaseFailure == null) SpeechPlaybackState(owner, requestId, SpeechPhase.COMPLETED)
            else SpeechPlaybackState(owner, requestId, SpeechPhase.ERROR,
                if (releaseFailure == null) error else SpeechError.PLAYBACK_FAILED)
    }
    override fun stop(owner: String): Boolean {
        if (this.owner != owner) return false
        closeStrict(); return true
    }
    override fun closeStrict(): Unit = releaseOnMain(handler) {
        check(!releasing) { "voice_release_in_progress" }
        if (!closed) {
            closed = true
            unobserve()
            diagnostics?.recordAsync(DiagnosticEvent.SPEECH_PLAYER_CLOSED)
            val previous = mutable.value
            try { releaseMedia() } finally {
                previewAttempt?.mark(if (releaseFailure == null) RuntimeDiagnostics.Code.MIMO_PLAYER_CLOSED else RuntimeDiagnostics.Code.MIMO_RELEASE_FAILED)
                // Publish only after strict release: a collector can synchronously close us again.
                if (previous.phase == SpeechPhase.QUEUED || previous.phase == SpeechPhase.SPEAKING) {
                    mutable.value = previous.copy(
                        phase = if (releaseFailure == null) SpeechPhase.STOPPED else SpeechPhase.ERROR,
                        error = if (releaseFailure == null) null else SpeechError.STOP_FAILED,
                    )
                }
            }
        }
        releaseFailure?.let { throw it }
    }
    private fun releaseMedia() {
        check(!releasing) { "voice_release_in_progress" }
        val oldFocus = focus; focus = null
        val oldJob = job; job = null
        val oldDeadline = deadline; deadline = null
        meter?.stop(); meter = null
        val oldProgress = progressJob; progressJob = null
        val oldPcm = pcm; pcm = null
        val p = player; player = null
        val oldFile = file; file = null
        // No control lock is held across cancellation or native reset/release.
        releasing = true
        try {
            try {
                oldJob?.cancel(); oldDeadline?.cancel(); oldProgress?.cancel()
                try { oldPcm?.closeStrict() } finally {
                    try { p?.reset() } finally {
                        try { p?.release() } finally {
                            check(oldFile == null || !oldFile.exists() || oldFile.delete()) { "voice_temp_delete_failed" }
                        }
                    }
                }
            } finally { oldFocus?.closeStrict() }
            if (oldPcm != null || p != null || oldFile != null || oldFocus != null) diagnostics?.recordAsync(DiagnosticEvent.SPEECH_MEDIA_RELEASED)
        } catch (failure: Throwable) {
            diagnostics?.recordAsync(DiagnosticEvent.SPEECH_MEDIA_RELEASE_FAILED)
            releaseFailure = releaseFailure ?: failure
            throw failure
        } finally { releasing = false }
    }
    override fun close() = closeStrict()
    companion object { internal const val PREPARATION_TIMEOUT_MS = 120_000L }
}
