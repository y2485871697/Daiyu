package app.daiyu.android.diagnostics

import app.daiyu.android.domain.*
import app.daiyu.android.model.ProviderProtocol
import app.daiyu.android.model.generation.MediaOption
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicLong

/** Local correlation only. No conversation, provider or remote task identifiers. */
class VideoChatTrace internal constructor(
    private val sequence: Long, private val protocol: ProviderProtocol, private val hasImage: Boolean,
    private val option: MediaOption,
    private val persist: (JSONObject) -> Unit,
) {
    private val started = System.nanoTime()
    private val attempts = AtomicLong()
    internal enum class Step { VIDEO_POLL, ACCEPTED, RUN_START, WAITING_USER, RUN_END, RUN_ERROR, NOT_STARTED,
        REQUEST, SENT, HEADERS, FIRST_FRAME, RESPONSE_EVENT, SSE_COMMENT, FIRST_TEXT, STREAM_COMPLETE, REQUEST_FAILURE, REQUEST_CLOSED }

    private fun record(step: Step, fields: JSONObject.() -> Unit) {
        try {
            persist(JSONObject().put("time_ms", System.currentTimeMillis()).put("stage", "VIDEO_CHAT")
                .put("trace", sequence).put("protocol", protocol.name).put("has_image", hasImage)
                .put("step", step.name).put("elapsed_ms", (System.nanoTime() - started) / 1_000_000).apply(fields))
        } catch (_: Exception) { /* Never influence dispatch, cancellation or model delivery. */ }
    }
    internal fun run(step: Step, status: RunStatus? = null, hasText: Boolean? = null) = record(step) {
        if (step == Step.ACCEPTED) {
            // Recheck the narrow UI grammar before letting any selected strings enter diagnostics.
            val checked = MediaOption.read(option.encode(), true, hasImage && option.ratio == MediaOption.FOLLOW_IMAGE)
            put("selected_ratio", checked.ratio).put("selected_resolution", checked.resolution)
            checked.duration?.let { put("selected_seconds", it) }
            checked.size?.let { put("selected_size", it) }
        }
        status?.let { put("run_status", it.name) }
        hasText?.let { put("has_text", it) }
    }

    internal fun videoPoll(number: Int, cost: Long, state: String, progress: Int?, errorCode: Int?) =
        record(Step.VIDEO_POLL) {
            put("poll", number).put("request_elapsed_ms", cost)
            put("poll_state", state.takeIf { it in setOf("queued", "in_progress", "completed", "failed",
                "http_error", "network_error", "cancelled") } ?: "invalid_response")
            progress?.takeIf { it in 0..100 }?.let { put("progress", it) }
            errorCode?.takeIf { it in 100..599 }?.let { put("http_status", it) }
        }

    internal inner class Request(private val kind: ModelRequestKind) {
        private val number = attempts.incrementAndGet()
        private val opened = System.nanoTime()
        private var text = false
        private var status = -1
        private var frames = 0L
        private var terminal = false
        @Volatile private var disconnectMs = -1L
        private var comments = 0L
        private var lastComment = -1L
        private var lastEvent: String? = null
        private var eventSamples = 0
        private var repeated = 0L
        private var unknown = 0L
        private var eventAt = -1L
        private fun elapsed() = (System.nanoTime() - opened) / 1_000_000
        private fun mark(step: Step, extra: JSONObject.() -> Unit = {}) = record(step) {
            put("attempt", number).put("request_kind", kind.name)
            put("request_elapsed_ms", elapsed())
            put("http_status", status).put("sse_frames", frames).put("has_text", text)
            put("completion_received", terminal)
            disconnectMs.takeIf { it >= 0 }?.let { put("local_disconnect_ms", it) }
            if (comments > 0) put("sse_comments", comments).put("last_comment_ms", lastComment)
            lastEvent?.let { put("last_event", it).put("last_event_ms", eventAt) }
            if (repeated > 0) put("sequence_skips", repeated)
            if (unknown > 0) put("unknown_events", unknown)
            extra()
        }
        init { mark(Step.REQUEST) }
        // Inspect only the final user row, not history, instructions or tool schemas. Never hold the payload.
        private var projection: VideoWireCheck? = null
        fun inspect(request: JSONObject) {
            projection = try { VideoWireCheck.read(protocol, request, option) } catch (_: Exception) { null }
        }
        fun sent() = mark(Step.SENT) { projection?.writeTo(this) }
        fun headers(code: Int) { status = code.takeIf { it in 100..599 } ?: -1; mark(Step.HEADERS) }
        fun frame() { if (++frames == 1L) mark(Step.FIRST_FRAME) }
        // Called under the transport lock. Do not log or read stream state on the control thread.
        fun disconnectRequested() { if (disconnectMs < 0) disconnectMs = elapsed() }
        fun comment() {
            lastComment = elapsed()
            comments++
            if (comments == 1L || comments == 3L || comments == 10L || comments == 30L) mark(Step.SSE_COMMENT)
        }
        // Never retain server-supplied event names, text, URLs, task IDs or arbitrary JSON keys.
        fun responseEvent(type: String, event: JSONObject, stage: ModelStreamStage?, skipped: Boolean) {
            val category = when (type) {
                "response.created" -> "CREATED"
                "response.queued" -> "QUEUED"
                "response.in_progress" -> "IN_PROGRESS"
                "response.content_part.added" -> "CONTENT_START"
                "response.content_part.done" -> "CONTENT_END"
                "response.refusal.delta", "response.refusal.done" -> "REFUSAL"
                "response.reasoning_text.delta", "response.reasoning_text.done" -> "REASONING_TEXT"
                "response.video_generation_call.in_progress", "response.video_generation_call.generating",
                "response.video_generation_call.completed", "response.video_generation_call.failed" -> "VIDEO_CALL"
                "ping", "heartbeat", "keepalive" -> "HEARTBEAT"
                else -> stage?.name ?: "UNKNOWN_EVENT"
            }
            val changed = lastEvent != category
            lastEvent = category
            eventAt = elapsed()
            if (skipped) repeated++
            if (category == "UNKNOWN_EVENT") unknown++
            if (eventSamples >= 16 || (eventSamples >= 8 && !changed && !(skipped && repeated == 1L))) return
            eventSamples++
            mark(Step.RESPONSE_EVENT) {
                put("sequence_skipped", skipped)
                val item = event.optJSONObject("item")
                val response = event.optJSONObject("response")
                val delta = event.opt("delta")
                val statusValue = response?.opt("status") ?: item?.opt("status") ?: event.opt("status")
                if (statusValue != null) put("event_status", when (statusValue) {
                    "queued", "pending" -> "PENDING"
                    "in_progress", "processing" -> "IN_PROGRESS"
                    "completed", "done" -> "COMPLETED"
                    "failed", "cancelled", "expired" -> "FAILED_OR_ENDED"
                    else -> "OTHER"
                })
                if (delta != null) put("delta_kind", when {
                    delta !is String -> "NON_TEXT"
                    delta.isBlank() -> "BLANK"
                    else -> "NONBLANK"
                })
                if (item != null) put("item_kind", when (item.opt("type")) {
                    "message" -> "MESSAGE"
                    "reasoning" -> "REASONING"
                    "function_call" -> "FUNCTION_CALL"
                    "video", "video_generation_call" -> "VIDEO"
                    else -> "OTHER"
                })
                put("video_field", listOfNotNull(event, response, item).any {
                    it.has("video") || it.has("video_url") || it.has("output_video") })
                put("task_field", listOfNotNull(event, response, item).any {
                    it.has("task_id") || it.has("request_id") || it.has("job_id") })
            }
        }
        fun decoded(event: ModelEvent) {
            if (!text && ((event is ModelEvent.TextDelta && event.text.isNotBlank()) ||
                    (event is ModelEvent.TextFinal && event.text.isNotBlank()))) {
                text = true
                mark(Step.FIRST_TEXT)
            }
        }
        fun complete() { terminal = true; mark(Step.STREAM_COMPLETE) }
        fun failure(error: Exception) = mark(Step.REQUEST_FAILURE) {
            val problem = error as? ModelRequestException
            put("model_failure", problem?.failure?.name ?: "OTHER")
            problem?.diagnostic?.let { d ->
                put("request_rejection", d.rejection.name).put("request_field", d.field?.name ?: "NONE")
                put("provider_code", d.providerCode?.name ?: "NONE")
                d.transport?.let { t ->
                    put("transport_phase", t.phase.name).put("transport_cause", t.cause.name)
                    put("stream_issue", t.streamIssue?.name ?: "NONE").put("eof_seen", t.eofSeen)
                    putItemIdentity(t)
                    put("socket_detail", t.socketDetail.name).put("last_frame_age_ms", t.lastFrameAgeMs ?: -1)
                }
            }
        }
        fun closed(cancelled: Boolean, deliveryError: Boolean) = mark(Step.REQUEST_CLOSED) {
            put("cancelled", cancelled).put("delivery_error", deliveryError)
        }
    }
}
