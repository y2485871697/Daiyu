package app.daiyu.android.diagnostics

import app.daiyu.android.domain.*
import app.daiyu.android.model.ProviderProtocol
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicLong

/** Local correlation only. No conversation, provider or remote task identifiers. */
class VideoChatTrace internal constructor(
    private val sequence: Long, private val protocol: ProviderProtocol, private val hasImage: Boolean,
    private val persist: (JSONObject) -> Unit,
) {
    private val started = System.nanoTime()
    private val attempts = AtomicLong()
    internal enum class Step { ACCEPTED, RUN_START, WAITING_USER, RUN_END, RUN_ERROR, NOT_STARTED,
        REQUEST, SENT, HEADERS, FIRST_FRAME, FIRST_TEXT, STREAM_COMPLETE, REQUEST_FAILURE, REQUEST_CLOSED }

    private fun record(step: Step, fields: JSONObject.() -> Unit) {
        try {
            persist(JSONObject().put("time_ms", System.currentTimeMillis()).put("stage", "VIDEO_CHAT")
                .put("trace", sequence).put("protocol", protocol.name).put("has_image", hasImage)
                .put("step", step.name).put("elapsed_ms", (System.nanoTime() - started) / 1_000_000).apply(fields))
        } catch (_: Exception) { /* Never influence dispatch, cancellation or model delivery. */ }
    }
    internal fun run(step: Step, status: RunStatus? = null, hasText: Boolean? = null) = record(step) {
        status?.let { put("run_status", it.name) }
        hasText?.let { put("has_text", it) }
    }

    internal inner class Request(private val kind: ModelRequestKind) {
        private val number = attempts.incrementAndGet()
        private val opened = System.nanoTime()
        private var text = false
        private var status = -1
        private var frames = 0L
        private var terminal = false
        private fun mark(step: Step, extra: JSONObject.() -> Unit = {}) = record(step) {
            put("attempt", number).put("request_kind", kind.name)
            put("request_elapsed_ms", (System.nanoTime() - opened) / 1_000_000)
            put("http_status", status).put("sse_frames", frames).put("has_text", text)
            put("completion_received", terminal)
            extra()
        }
        init { mark(Step.REQUEST) }
        fun sent() = mark(Step.SENT)
        fun headers(code: Int) { status = code.takeIf { it in 100..599 } ?: -1; mark(Step.HEADERS) }
        fun frame() { if (++frames == 1L) mark(Step.FIRST_FRAME) }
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
                    put("socket_detail", t.socketDetail.name).put("last_frame_age_ms", t.lastFrameAgeMs ?: -1)
                }
            }
        }
        fun closed(cancelled: Boolean, deliveryError: Boolean) = mark(Step.REQUEST_CLOSED) {
            put("cancelled", cancelled).put("delivery_error", deliveryError)
        }
    }
}
