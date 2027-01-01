package app.daiyu.android.diagnostics

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executor
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal enum class DiagnosticEvent {
    DATA_STARTED, DATA_COMPLETED, DATA_FAILED,
    RUN_SLICE_STARTED, RUN_WAITING_USER, RUN_COMPLETED, RUN_INTERRUPTED, RUN_FAILED,
    SPEECH_REQUEST_ACCEPTED, SPEECH_REQUEST_STALE, SPEECH_CONFIGURATION_READY, SPEECH_CONFIGURATION_FAILED,
    SPEECH_ENGINE_SYSTEM, SPEECH_ENGINE_DOUBAO, SPEECH_ENGINE_OTHER,
    SPEECH_HOST_REQUESTED, SPEECH_HOST_QUEUED, SPEECH_HOST_SPEAKING, SPEECH_HOST_TERMINAL,
    SPEECH_HOST_RELEASED, SPEECH_HOST_RELEASE_FAILED,
    SPEECH_OBSERVER_CANCELLED, SPEECH_OBSERVER_FAILED, SPEECH_OBSERVER_ENDED,
    SPEECH_PLAYER_QUEUED, SPEECH_HTTP_STARTED, SPEECH_HTTP_COMPLETED, SPEECH_HTTP_FAILED, SPEECH_HTTP_CANCELLED,
    SPEECH_CALL_SUBMITTED, SPEECH_RESPONSE_HEADERS, SPEECH_RESPONSE_FIRST_BYTES, SPEECH_RESPONSE_BODY_COMPLETED,
    SPEECH_CALL_FAILED, SPEECH_CALL_CANCELLED,
    SPEECH_AUDIO_DECODED, SPEECH_AUDIO_STORED, SPEECH_NATIVE_PREPARING, SPEECH_NATIVE_PREPARED,
    SPEECH_FOCUS_GRANTED, SPEECH_FOCUS_DENIED, SPEECH_NATIVE_STARTED,
    SPEECH_PERSONAL_AUDIO_DURATION_INVALID, SPEECH_PERSONAL_AUDIO_CAP_EXCEEDED, SPEECH_PERSONAL_AUTHORIZATION_DENIED,
    SPEECH_STREAM_AUDIO_RECEIVED, SPEECH_STREAM_PLAYBACK_STARTED, SPEECH_STREAM_DRAINED,
    SPEECH_PLAYER_COMPLETED, SPEECH_PLAYER_FAILED, SPEECH_PLAYER_CANCELLED, SPEECH_PLAYER_CLOSED,
    SPEECH_MEDIA_RELEASED, SPEECH_MEDIA_RELEASE_FAILED,
    SPEECH_UI_PREPARING, SPEECH_UI_PLAYING, SPEECH_UI_TERMINAL,
    DUPLEX_CONNECTING, DUPLEX_SESSION_CREATED, DUPLEX_CONNECT_FAILED, DUPLEX_CONNECT_TIMEOUT,
    DUPLEX_SOCKET_CLOSED, DUPLEX_SOCKET_FAILED, DUPLEX_SEND_FAILED, DUPLEX_SEND_UNKNOWN, DUPLEX_SEND_BACKPRESSURE,
    DUPLEX_AUDIO_WORKER_FAILED, DUPLEX_CAPTURE_START_FAILED, DUPLEX_INPUT_PCM_INVALID,
    DUPLEX_EVENT_LIMIT, DUPLEX_EVENT_JSON_INVALID, DUPLEX_EVENT_PROCESSING_FAILED, DUPLEX_PROVIDER_ERROR,
    DUPLEX_OUTPUT_BASE64_INVALID, DUPLEX_OUTPUT_PCM_UNALIGNED, DUPLEX_OUTPUT_DONE_WITHOUT_PCM,
    DUPLEX_PLAYBACK_ENQUEUE_FAILED, DUPLEX_PLAYBACK_FLUSH_FAILED, DUPLEX_PLAYBACK_TAIL_FAILED, DUPLEX_PLAYBACK_BUFFER_LIMIT,
    RESPONSES_MEDIA_REFERENCE_ONLY, RESPONSES_MEDIA_HISTORY_MISMATCH,
    RESPONSES_MEDIA_NO_SESSION, RESPONSES_MEDIA_GENERATION, RESPONSES_MEDIA_VOICE,
    RESPONSES_MEDIA_GUI, RESPONSES_MEDIA_REVISION, RESPONSES_MEDIA_INVALID_USER,
    RESPONSES_MEDIA_ROUTE_DISABLED, RESPONSES_MEDIA_APPROVAL_ONLY, RESPONSES_MEDIA_FILE_SKIPPED,
    RESPONSES_VIDEO_COUNT_LIMIT, RESPONSES_VIDEO_OWNER_MISMATCH, RESPONSES_VIDEO_SIZE_LIMIT,
    RESPONSES_VIDEO_FORMAT, RESPONSES_VIDEO_CATALOG_DISABLED, RESPONSES_VIDEO_FILES_ROUTE,
    RESPONSES_VIDEO_PLAN_READY, RESPONSES_VIDEO_HISTORY_BOUND, RESPONSES_VIDEO_PREFLIGHT,
    RESPONSES_VIDEO_VERIFYING, RESPONSES_VIDEO_UPLOAD_STARTED, RESPONSES_VIDEO_UPLOAD_SENT,
    RESPONSES_VIDEO_FILES_DENIED, RESPONSES_VIDEO_FILES_TOO_LARGE, RESPONSES_VIDEO_FILES_INVALID,
    RESPONSES_VIDEO_FILES_RATE_LIMIT, RESPONSES_VIDEO_FILES_SERVER_ERROR, RESPONSES_VIDEO_FILES_HTTP_ERROR,
    RESPONSES_VIDEO_FILES_HTTP_400, RESPONSES_VIDEO_FILES_HTTP_422,
    RESPONSES_VIDEO_FILES_FIELD_FILE, RESPONSES_VIDEO_FILES_FIELD_PURPOSE, RESPONSES_VIDEO_FILES_FIELD_EXPIRY,
    RESPONSES_VIDEO_FILES_REASON_PRESENT, RESPONSES_VIDEO_FILES_REASON_UNAVAILABLE,
    RESPONSES_VIDEO_FILES_RECEIPT_INVALID, RESPONSES_VIDEO_FILES_TRANSPORT_FAILED,
    RESPONSES_VIDEO_FILES_RECEIPT, RESPONSES_VIDEO_REQUEST_READY,
    RESPONSES_VIDEO_UPLOADED, RESPONSES_VIDEO_FILES_UNSUPPORTED, RESPONSES_AUDIO_POSTED,
    RESPONSES_VIDEO_REFERENCED, RESPONSES_MEDIA_REJECTED, RESPONSES_MEDIA_LOCAL_FALLBACK,
    VIDEO_FILES_DRAFT_PREPARATION_FAILED, VIDEO_FILES_HISTORY_PREFLIGHT_FAILED,
    VIDEO_FILES_WORKSPACE_SETUP_FAILED, VIDEO_FILES_COPY_OR_VERIFY_FAILED, VIDEO_FILES_PUBLISH_FAILED,
    VIDEO_FILES_ORIGINAL_FAILED, VIDEO_FILES_CANCELLED,
    VIDEO_FILES_ROUTE_STALE, VIDEO_FILES_ADMISSION_CANCELLED,
    VIDEO_ROUTE_INVALIDATED_UI_ATTACH, VIDEO_ROUTE_INVALIDATED_UI_DETACH,
    VIDEO_ROUTE_INVALIDATED_SIDEBAR, VIDEO_ROUTE_INVALIDATED_PAGE_CHANGE,
    VIDEO_ROUTE_INVALIDATED_EDITOR_REPLACED, VIDEO_ROUTE_INVALIDATED_DRAFT_EDIT,
    VIDEO_ROUTE_INVALIDATED_ACTIVITY_PAUSE, VIDEO_ROUTE_INVALIDATED_ACTIVITY_STOP, VIDEO_ROUTE_INVALIDATED_ACTIVITY_DESTROY,
    VIDEO_ROUTE_INVALIDATED_CONFIGURATION,
    DIAGNOSTIC_EVENTS_DROPPED,
    RESPONSES_AUDIO_UPLOAD_STARTED, RESPONSES_AUDIO_UPLOADED, RESPONSES_AUDIO_FILES_UNSUPPORTED,
    GEMINI_MEDIA_UPLOAD_STARTED, GEMINI_MEDIA_ACTIVE, GEMINI_MEDIA_REFERENCE_ONLY,
}
internal data class DiagnosticEntry(val timeMs: Long, val event: DiagnosticEvent)
internal data class DiagnosticLogState(val loaded: Boolean = false, val enabled: Boolean = false,
    val count: Int = 0, val unavailable: Boolean = false)

/** Dedicated, bounded metadata only. No free-form text, exception, credential or business ledger. */
internal class DiagnosticLogStore(
    private val file: File,
    private val clock: () -> Long = System::currentTimeMillis,
    private val write: (File, ByteArray) -> Unit = ::writeDiagnosticFile,
    private val executor: Executor = diagnosticEventExecutor,
) {
    val frames = FramePerformanceLog(File(file.parentFile, "page-frames"))
    private val lock = Any()
    private var entries = emptyList<DiagnosticEntry>()
    private var initialized = false
    private var readable = true
    private class AsyncGeneration { val dropped = AtomicBoolean() }
    @Volatile private var asyncGeneration = AsyncGeneration()
    private val submissionLock = Any()
    private val mutableState = MutableStateFlow(DiagnosticLogState())
    val state = mutableState.asStateFlow()

    fun load(): DiagnosticLogState = synchronized(lock) {
        try { readOnce(); mutableState.value }
        catch (_: Exception) { markUnavailable(); mutableState.value }
    }

    fun setEnabled(enabled: Boolean) = synchronized(lock) {
        requireReadable()
        persist(enabled, entries)
        asyncGeneration = AsyncGeneration()
        frames.setEnabled(enabled)
        RuntimeDiagnostics.enabled = enabled
    }

    /** Worker-only. Diagnostics failure does not determine a request or persistence outcome. */
    fun record(event: DiagnosticEvent) {
        try { recordEntry(DiagnosticEntry(clock(), event)) }
        catch (_: Throwable) { try { synchronized(lock) { markUnavailable() } } catch (_: Throwable) { } }
    }

    /** Capture occurrence time before the ordered, bounded worker queue; never perform UI-thread I/O. */
    fun recordAsync(event: DiagnosticEvent) {
        val generation = asyncGeneration
        try {
            synchronized(submissionLock) {
                val entry = DiagnosticEntry(clock(), event)
                executor.execute {
                    synchronized(lock) {
                        if (generation !== asyncGeneration) return@synchronized
                        if (generation.dropped.getAndSet(false)) recordEntry(entry.copy(event = DiagnosticEvent.DIAGNOSTIC_EVENTS_DROPPED), generation)
                        recordEntry(entry, generation)
                    }
                }
            }
        } catch (_: Throwable) { generation.dropped.set(true) }
    }

    private fun recordEntry(entry: DiagnosticEntry, generation: AsyncGeneration? = null) = synchronized(lock) {
        try {
            if (generation != null && generation !== asyncGeneration) return@synchronized
            requireReadable()
            require(entry.timeMs >= 0)
            if (mutableState.value.enabled) persist(true, (entries + entry).takeLast(MAX_ENTRIES))
        } catch (_: Throwable) { try { markUnavailable() } catch (_: Throwable) { } }
    }

    fun clear() = synchronized(lock) {
        // An explicit clear can recover an unreadable file; unknown enablement resets to off.
        val enabled = try { readOnce(); if (readable) mutableState.value.enabled else false }
            catch (_: Exception) { false }
        frames.clear()
        RuntimeDiagnostics.clear()
        persist(enabled, emptyList())
        asyncGeneration = AsyncGeneration()
    }

    fun exportSnapshot(): ByteArray = ByteArrayOutputStream().also { writeSnapshot(it) }.toByteArray()

    internal fun writeSnapshot(output: java.io.OutputStream) = synchronized(lock) {
        requireReadable()
        DiagnosticDocument(output.bufferedWriter(Charsets.UTF_8)).put("format", "daiyu-diagnostics").put("version", 2)
            .put("enabled", mutableState.value.enabled).put("events", encodeEntries(entries))
            .put("frame_performance", frames.export())
            .put("message_delete_trace", RuntimeDiagnostics.exportMessageDeletes())
            .put("regeneration_trace", RuntimeDiagnostics.exportRegeneration())
            .put("runtime_trace", RuntimeDiagnostics.export())
            .put("heap_pressure", RuntimeDiagnostics.exportHeapPeaks())
            .put("memory_runtime", RuntimeDiagnostics.exportDmr())
            .put("summary_attempts", RuntimeDiagnostics.exportSummaries())
            .put("reconnect_attempts", RuntimeDiagnostics.exportReconnects())
            .put("linux_install_attempts", RuntimeDiagnostics.exportLinuxInstalls())
            .put("child_task_trace", RuntimeDiagnostics.exportChildTasks())
            .put("video_chat_attempts", RuntimeDiagnostics.exportVideoChat())
            .put("native_model_streams", RuntimeDiagnostics.exportModelStreams())
            .put("reply_body_draw_transitions", RuntimeDiagnostics.exportReplyBodyDraws())
            .put("privacy", "Includes bounded answers and web source URLs/titles from recent failed media-parameter lookups when diagnostic logging is enabled. Configured API keys and common credential fields are redacted; review before sharing. No request headers, prompts, tool arguments or device identifiers.")
            .finish()
    }

    private fun requireReadable() {
        try { check(readable) { "diagnostic_store_unavailable" }; readOnce() }
        catch (_: Exception) { markUnavailable(); throw IllegalStateException("diagnostic_store_unavailable") }
    }
    private fun readOnce() {
        if (initialized) return
        if (!file.exists()) {
            initialized = true
            mutableState.value = DiagnosticLogState(loaded = true)
            RuntimeDiagnostics.enabled = false
            return
        }
        val bytes = file.inputStream().use { input ->
            val output = ByteArrayOutputStream()
            val block = ByteArray(8192)
            while (true) {
                val count = input.read(block)
                if (count < 0) break
                require(output.size() + count <= MAX_BYTES)
                output.write(block, 0, count)
            }
            output.toByteArray()
        }
        val text = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
        val tokens = JSONTokener(text)
        val json = tokens.nextValue() as? JSONObject ?: error("invalid_diagnostics")
        require(tokens.nextClean() == '\u0000')
        require(json.keys().asSequence().toSet() == setOf("version", "enabled", "events"))
        require(json.get("version") == 1)
        val enabled = json.get("enabled") as? Boolean ?: error("invalid_diagnostics")
        val rows = json.get("events") as? JSONArray ?: error("invalid_diagnostics")
        require(rows.length() <= MAX_ENTRIES)
        val loaded = (0 until rows.length()).map { index ->
            val row = rows.getJSONObject(index)
            require(row.keys().asSequence().toSet() == setOf("time_ms", "event"))
            val time = when (val raw = row.get("time_ms")) {
                is Long -> raw
                is Int -> raw.toLong()
                else -> error("invalid_diagnostics")
            }
            require(time >= 0)
            DiagnosticEntry(time, DiagnosticEvent.valueOf(row.get("event") as? String ?: error("invalid_diagnostics")))
        }
        entries = loaded; initialized = true; readable = true
        mutableState.value = DiagnosticLogState(true, enabled, loaded.size)
        frames.setEnabled(enabled)
        RuntimeDiagnostics.enabled = enabled
    }
    private fun persist(enabled: Boolean, next: List<DiagnosticEntry>) {
        val bytes = JSONObject().put("version", 1).put("enabled", enabled)
            .put("events", encodeEntries(next)).toString().toByteArray(Charsets.UTF_8)
        require(bytes.size <= MAX_BYTES)
        try { write(file, bytes) }
        catch (_: Exception) { markUnavailable(); throw IllegalStateException("diagnostic_store_unavailable") }
        entries = next; initialized = true; readable = true
        mutableState.value = DiagnosticLogState(true, enabled, next.size)
    }
    private fun markUnavailable() {
        frames.setEnabled(false)
        RuntimeDiagnostics.enabled = false
        readable = false
        mutableState.value = mutableState.value.copy(loaded = true, unavailable = true)
    }
    private fun encodeEntries(values: List<DiagnosticEntry>) = JSONArray().also { array ->
        values.forEach { array.put(JSONObject().put("time_ms", it.timeMs).put("event", it.event.name)) }
    }
    companion object {
        internal const val MAX_ENTRIES = 1024
        internal const val MAX_BYTES = 512 * 1024
    }
}

private val diagnosticEventExecutor: Executor by lazy {
    ThreadPoolExecutor(1, 1, 5, TimeUnit.SECONDS, ArrayBlockingQueue(64),
        { action -> Thread(action, "daiyu-speech-diagnostics").apply { isDaemon = true } },
        ThreadPoolExecutor.AbortPolicy()).apply { allowCoreThreadTimeOut(true) }
}

@Synchronized
private fun writeDiagnosticFile(file: File, bytes: ByteArray) {
    val parent = checkNotNull(file.parentFile)
    check(parent.isDirectory || parent.mkdirs())
    // A fixed sibling bounds crash leftovers; serialize writers before reusing it.
    val pending = File(parent, "${file.name}.pending")
    try {
        FileOutputStream(pending).use { it.write(bytes); it.fd.sync() }
        Files.move(pending.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    } finally { pending.delete() }
}
