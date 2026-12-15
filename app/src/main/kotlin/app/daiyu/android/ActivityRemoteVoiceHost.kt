package app.daiyu.android

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.SystemClock
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.StateFlow
import app.daiyu.android.diagnostics.DiagnosticLogStore
import app.daiyu.android.diagnostics.DictationStartupTrace
import app.daiyu.android.diagnostics.RuntimeDiagnostics.Code
import app.daiyu.android.voice.*
import app.daiyu.android.voice.duplex.*
import app.daiyu.android.voice.network.VoiceNetworkAdapters
import app.daiyu.android.voice.providers.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import java.util.UUID

data class DuplexCallSnapshot(
    val sessionKey: Long,
    val conversationId: String?,
    val state: DuplexState,
    val startedAtMillis: Long,
    val endedAtMillis: Long? = null,
    val muted: Boolean = false,
    val speaker: Boolean = false,
) {
    internal fun advance(next: DuplexState, now: Long, liveSpeaker: Boolean? = null): DuplexCallSnapshot {
        if (endedAtMillis != null || next.owner != state.owner) return this
        return copy(state = next, endedAtMillis = if (next.phase.isCallTerminal()) now else null,
            speaker = if (next.phase in setOf(DuplexPhase.LISTENING, DuplexPhase.THINKING, DuplexPhase.SPEAKING))
                liveSpeaker ?: speaker else speaker)
    }
    internal fun controls(key: Long): Boolean = sessionKey == key && endedAtMillis == null && !state.phase.isCallTerminal()
}

private fun DuplexPhase.isCallTerminal() = this in setOf(DuplexPhase.COMPLETE,
    DuplexPhase.CANCELLED, DuplexPhase.FAILED, DuplexPhase.UNKNOWN)

/** Activity-bound product entry. Never starts on load/resume, never retries UNKNOWN. */
internal class ActivityRemoteVoiceHost(
    private val context: Context,
    private val scope: CoroutineScope,
    private val runtime: ControllerVoiceRuntime,
    private val isEditorCurrent: (DictationDraftTarget) -> Boolean,
    private val applyDraft: (DictationDraftTarget, String) -> Unit,
    private val applyPartialDraft: (DictationDraftTarget, String) -> Unit,
    private val awaitDraftWindow: suspend () -> Unit,
    private val requestPermission: () -> Unit,
    private val diagnostics: DiagnosticLogStore? = null,
) : AutoCloseable {
    private val gate = ActivityVoiceAudio.gate
    private val mutable = MutableStateFlow("")
    val status = mutable.asStateFlow()
    // Published only after the owned Android capture has actually started, never on a tap/connect.
    private val mutableListeningTarget = MutableStateFlow<DictationDraftTarget?>(null)
    val listeningTarget = mutableListeningTarget.asStateFlow()
    private val mutablePreview = MutableStateFlow<Pair<DictationDraftTarget, String>?>(null)
    val preview = mutablePreview.asStateFlow()
    private var attempt: Attempt? = null
    internal val dictationTarget: DictationDraftTarget? get() = attempt?.target
    private var duplex: DoubaoDuplexSession? = null
    private val mutableDuplexSnapshot = MutableStateFlow<DuplexCallSnapshot?>(null)
    val duplexSnapshot: StateFlow<DuplexCallSnapshot?> = mutableDuplexSnapshot.asStateFlow()
    private var observation: Job? = null
    private var epoch = 0L
    internal val operationToken: Long get() = epoch
    private fun permission(): Boolean {
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) return true
        mutable.value = "需要麦克风权限；授权后请再次点击开始"
        requestPermission(); return false
    }
    fun dictate(target: DictationDraftTarget, startupTrace: DictationStartupTrace? = null) {
        val prior = attempt
        if (prior != null) {
            try {
                if (prior.target == target) {
                    prior.input.repeatClick {
                        invalidate() // Explicit stop keeps the live draft; do not flush or accept a late final.
                    }
                } else invalidate()
            } catch (_: Exception) {
                try { invalidate() } catch (_: Exception) { /* The shared gate retains failed release. */ }
                mutable.value = "语音资源释放未确认"
            }
            return
        }
        try {
            val config = runtime.snapshot()
            check(config.dictation == "DOUBAO" && config.asrKey.isNotBlank() && config.asrResource in DoubaoAsrProtocol.resources)
            check(isEditorCurrent(target))
            if (!permission()) return
            invalidate()
            val next = Attempt(target, config, startupTrace)
            attempt = next
            next.start()
        } catch (_: Exception) {
            try { invalidate() } catch (_: Exception) { /* gate remains poisoned on unconfirmed release */ }
            mutable.value = "豆包听写未启动：检查独立语音设置或音频占用"
        }
    }
    val duplexActive: Boolean get() = duplex?.state?.value?.phase?.isCallTerminal() == false
    fun startDuplex(conversationId: String? = null, admission: () -> Boolean = { true }) {
        try {
            val config = runtime.snapshot()
            check(VoiceSettingsPreferences(context).enabled("realtime"))
            check(config.duplexKey.isNotBlank() && admission())
            if (!permission()) return
            invalidate()
            val token = ++epoch
            val key = callKeys.incrementAndGet()
            val next = DoubaoDuplexSession(VoiceOwner(conversationId ?: "unsaved-call-$key", UUID.randomUUID().toString()),
                runtime.prepareDuplex(config),
                VoiceNetworkAdapters.duplex(), AndroidDuplexAudio(context), gate,
                recordDiagnostic = { diagnostics?.recordAsync(it) })
            duplex = next
            mutableDuplexSnapshot.value = DuplexCallSnapshot(key, conversationId, next.state.value,
                SystemClock.elapsedRealtime())
            observation = scope.launch {
                next.state.collect { value ->
                    if (epoch == token && duplex === next && mutableDuplexSnapshot.value?.sessionKey == key) {
                        publishDuplex(next, value)
                        mutable.value = when (value.phase) {
                            DuplexPhase.UNKNOWN -> "双工结果未确认"
                            DuplexPhase.FAILED -> "双工失败，已停止；检查独立配置后手动重试"
                            else -> "双工 ${value.phase}\n${value.transcript}\n${value.reply}"
                        }
                    }
                }
            }
            next.start { admission() && runtime.current(config) && epoch == token }
        } catch (_: Exception) {
            val failed = duplex
            if (failed != null) {
                try { failed.stop() } finally { publishDuplex(failed, failed.state.value) }
            }
            mutable.value = "双工未启动：检查独立密钥、麦克风权限或音频占用"
        }
    }
    private fun publishDuplex(call: DoubaoDuplexSession, state: DuplexState) {
        if (duplex !== call) return
        val prior = mutableDuplexSnapshot.value ?: return
        mutableDuplexSnapshot.value = prior.advance(state, SystemClock.elapsedRealtime(),
            call.speaker.takeUnless { call.state.value.phase.isCallTerminal() })
    }
    fun stopDuplex(sessionKey: Long) {
        val call = duplex ?: return
        publishDuplex(call, call.state.value)
        if (mutableDuplexSnapshot.value?.controls(sessionKey) != true) return
        call.stop() // Hardware stop/flush + network abort happen now, not after a UI animation.
        publishDuplex(call, call.state.value)
    }
    fun setDuplexMuted(sessionKey: Long, muted: Boolean): Boolean {
        val call = duplex ?: return false
        publishDuplex(call, call.state.value)
        val prior = mutableDuplexSnapshot.value ?: return false
        if (!prior.controls(sessionKey) || !call.setMuted(muted)) return false
        mutableDuplexSnapshot.value = prior.copy(muted = call.muted)
        return true
    }
    fun setDuplexSpeaker(sessionKey: Long, speaker: Boolean): Boolean {
        val call = duplex ?: return false
        publishDuplex(call, call.state.value)
        val prior = mutableDuplexSnapshot.value ?: return false
        if (!prior.controls(sessionKey) || !call.setSpeaker(speaker)) return false
        mutableDuplexSnapshot.value = prior.copy(speaker = call.speaker)
        return true
    }
    fun invalidate() {
        mutablePreview.value = null
        mutableListeningTarget.value = null // Fence before cancelling/draining old callbacks.
        mutable.value = ""
        epoch++
        observation?.cancel(); observation = null
        val prior = attempt; attempt = null
        val call = duplex; duplex = null
        mutableDuplexSnapshot.value = null
        // Both close paths fence callbacks before synchronously draining Android audio.
        try { prior?.cancel() } finally { call?.close() }
    }
    override fun close() = invalidate()

    private inner class Attempt(val target: DictationDraftTarget, val config: VoiceConfiguration,
        private val startupTrace: DictationStartupTrace?) {
        val owner = VoiceOwner(target.conversationId ?: "unsaved-draft", UUID.randomUUID().toString())
        val audio = AndroidDuplexAudio()
        val frames = Channel<ByteArray>(64)
        var lease: AudioOwnerGate.Lease? = null
        var job: Job? = null
        val input = DictationInputState()
        val ended get() = input.ended
        fun current() = !ended && attempt === this && isEditorCurrent(target) && runtime.current(config) &&
            lease?.let(gate::current) == true
        fun start() {
            lease = gate.acquire(owner, { !ended && isEditorCurrent(target) && runtime.current(config) }) { cleanup() }
            startupTrace?.mark(Code.DICTATION_REMOTE)
            mutable.value = "正在连接豆包听写…"
            job = scope.launch {
                try {
                    withTimeout(120_000) {
                        withContext(Dispatchers.IO) {
                            startupTrace?.mark(Code.DICTATION_CONNECT_BEGIN)
                            val connection = DoubaoAsrProtocol.open(DoubaoAsrConfig(config.asrKey, config.asrResource), VoiceNetworkAdapters.asr())
                            try {
                                startupTrace?.mark(Code.DICTATION_CONNECT_READY)
                                // Native recorder setup can block for many frames. Stay on the
                                // connection's IO dispatcher for open, but never start capture
                                // before rechecking the editor and the lease on Main. The same
                                // single-use audio lock serializes open with cleanup on cancel.
                                withContext(Dispatchers.Main.immediate) { check(current()) }
                                currentCoroutineContext().ensureActive()
                                audio.open { scope.launch { fail() } }
                                withContext(Dispatchers.Main.immediate) {
                                    check(current())
                                    var firstPcm = true
                                    audio.startCapture { pcm ->
                                        if (firstPcm) {
                                            firstPcm = false
                                            startupTrace?.mark(Code.DICTATION_FIRST_PCM)
                                        }
                                        if (!frames.trySend(pcm).isSuccess && !ended)
                                            scope.launch { fail() }
                                    }
                                    startupTrace?.mark(Code.DICTATION_MIC_READY)
                                    input.capturing()
                                    if (current()) mutableListeningTarget.value = target
                                    mutable.value = "正在豆包听写；再次点击停止，保留已识别文字"
                                }
                                coroutineScope {
                                    val sender = launch {
                                        for (frame in frames) connection.sendPcm(frame)
                                        connection.sendPcm(ByteArray(0), last = true)
                                    }
                                    try {
                                        var firstText = true
                                        while (true) {
                                            val result = connection.receive() ?: error("asr_closed")
                                            check(result.text.length <= 100_000) { "asr_text_limit" }
                                            withContext(Dispatchers.Main.immediate) {
                                                check(current())
                                                // Keep receive order. Do not advance the cursor, show a preview
                                                // or mutate the saved draft until the lease is checked again.
                                                if (result.text.isNotBlank()) {
                                                    awaitDraftWindow()
                                                    currentCoroutineContext().ensureActive()
                                                    check(current())
                                                }
                                                if (firstText && result.text.isNotBlank()) {
                                                    firstText = false
                                                    startupTrace?.mark(Code.DICTATION_FIRST_TEXT)
                                                }
                                                mutable.value = "豆包听写：${result.text}"
                                                if (!result.final && result.text.isNotBlank()) {
                                                    applyPartialDraft(target, result.text)
                                                    if (current()) mutablePreview.value = target to result.text
                                                }
                                                if (result.final) {
                                                    complete()
                                                    // complete() fences audio/callbacks first. Its ended flag must not
                                                    // hide a rejected editor commit in the outer coroutine catch.
                                                    mutable.value = finalDraftStatus(result.text,
                                                        isCurrent = { isEditorCurrent(target) },
                                                        commit = { applyDraft(target, result.text) })
                                                }
                                            }
                                            if (result.final) break
                                        }
                                    } finally { sender.cancelAndJoin() }
                                }
                            } finally { connection.close() }
                        }
                    }
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { if (!ended) fail() }
                finally { if (!ended) complete() }
            }
        }
        fun fail() {
            if (ended) return
            complete(); mutable.value = "豆包听写失败或超时"
        }
        fun complete() {
            if (ended) return
            val token = lease
            if (token == null || !gate.releaseAfter(token) { cleanup() }) cleanup()
        }
        fun cancel() {
            val token = lease
            if (token == null || !gate.cancel(owner)) cleanup()
        }
        fun cleanup() {
            if (ended) return
            input.end()
            if (attempt === this) {
                mutablePreview.value = null
                mutableListeningTarget.value = null
                attempt = null
            }
            frames.cancel(); job?.cancel()
            audio.closeAndDrain()
        }
    }

    /** Local input lifecycle only; ownership remains exclusively with ActivityVoiceAudio.gate. */
    internal class DictationInputState {
        private enum class Phase { CONNECTING, CAPTURING, ENDED }
        @Volatile private var phase = Phase.CONNECTING
        val ended get() = phase == Phase.ENDED

        fun capturing() {
            check(phase == Phase.CONNECTING)
            phase = Phase.CAPTURING
        }
        fun repeatClick(cancel: () -> Unit) {
            if (phase != Phase.ENDED) cancel()
        }
        fun end() { phase = Phase.ENDED }
    }

    internal companion object {
        private val callKeys = AtomicLong()
        /** Unit callback contract: the editor must throw if it cannot confirm the draft commit. */
        fun finalDraftStatus(text: String, isCurrent: () -> Boolean, commit: () -> Unit): String {
            if (text.isBlank()) return "未识别到有效内容"
            return try {
                check(isCurrent()) { "dictation_editor_changed" }
                commit()
                ""
            } catch (_: Exception) {
                // The draft may already be saved when the editor loses its receipt.
                "听写草稿保存失败"
            }
        }
    }
}
