package app.daiyu.android.diagnostics

import app.daiyu.android.domain.ModelFailure
import app.daiyu.android.domain.ModelRequestDiagnostic
import app.daiyu.android.domain.ModelRequestKind
import org.json.JSONObject

/** One error segment, not a conversation. An attached transport is NOT evidence of a send. */
internal class ReconnectAttemptLog(private val segment: String, private val round: Int) {
    private enum class Step { WAITING_RETRY, PREPARING, WAITING_HEADERS, HEADERS_RECEIVED,
        ATTEMPT_FAILED, PAUSED, RESUMED, RECOVERED, DEADLINE, STOPPED, FAILED }

    private var epoch = RuntimeDiagnostics.currentEpoch()
    private var attempt = 0L
    private var sends = 0L
    private var startedNs: Long? = null
    private var sentMs: Long? = null
    private var waitingNs: Long? = null
    private var terminal = false
    private var active: Transport? = null

    @Synchronized fun waiting(reason: ModelFailure, detail: ModelRequestDiagnostic?) {
        waitingNs = System.nanoTime()
        record(Step.WAITING_RETRY, reason, detail)
    }

    /** Runner attaches and closes on the request thread, including preflight failures. */
    @Synchronized fun attach(): AutoCloseable? {
        if (terminal || !RuntimeDiagnostics.enabled) return null
        return try {
            val current = RuntimeDiagnostics.currentEpoch()
            if (epoch != current) {
                epoch = current; attempt = 0; sends = 0; waitingNs = null
            }
            attempt++
            startedNs = System.nanoTime(); sentMs = null
            record(Step.PREPARING)
            waitingNs = null
            val previous = binding.get()
            val transport = Transport(this)
            val scope = AutoCloseable {
                synchronized(this) { if (active === transport) active = null }
                if (previous == null) binding.remove() else binding.set(previous)
            }
            active = transport
            binding.set(transport)
            scope
        } catch (_: Throwable) { null }
    }

    /** Capture the binding at request construction; late callbacks cannot tag another attempt. */
    class Transport internal constructor(private val log: ReconnectAttemptLog) {
        fun sent(kind: ModelRequestKind) = synchronized(log) {
            if (this === log.active && !log.terminal) {
                log.sends++
                log.sentMs = System.currentTimeMillis()
                log.record(Step.WAITING_HEADERS, kind = kind)
            }
        }
        fun headers(kind: ModelRequestKind) = synchronized(log) {
            if (this === log.active && !log.terminal) log.record(Step.HEADERS_RECEIVED, kind = kind)
        }
    }

    @Synchronized fun failure(reason: ModelFailure, detail: ModelRequestDiagnostic?) {
        record(Step.ATTEMPT_FAILED, reason, detail)
        waitingNs = System.nanoTime()
        startedNs = null; sentMs = null
    }

    @Synchronized fun pause(paused: Boolean) = record(if (paused) Step.PAUSED else Step.RESUMED)

    @Synchronized fun finish(status: String, expired: Boolean) {
        record(when {
            expired -> Step.DEADLINE
            status == "succeeded" -> Step.RECOVERED
            status == "stopped" -> Step.STOPPED
            else -> Step.FAILED
        })
        terminal = true
    }

    private fun record(step: Step, reason: ModelFailure? = null, detail: ModelRequestDiagnostic? = null,
        kind: ModelRequestKind? = null) {
        if (terminal || !RuntimeDiagnostics.enabled || epoch != RuntimeDiagnostics.currentEpoch()) return
        try {
            val now = System.nanoTime()
            val row = JSONObject().put("time_ms", System.currentTimeMillis()).put("segment", segment)
                .put("round", round).put("step", step.name).put("attempt", attempt).put("send_count", sends)
            startedNs?.let { row.put("attempt_elapsed_ms", (now - it) / 1_000_000) }
            sentMs?.let { row.put("sent_at_ms", it) }
            if (step == Step.PREPARING) waitingNs?.let { row.put("wait_ms", (now - it) / 1_000_000) }
            kind?.let { row.put("request_kind", it.name) }
            reason?.let { row.put("failure", it.name) }
            detail?.httpStatus?.let { row.put("http_status", it) }
            detail?.transport?.let {
                row.put("phase", it.phase.name).put("transport_cause", it.cause.name)
                    .put("request_elapsed_ms", it.requestElapsedMs).put("headers_seen", it.responseHeadersSeen)
                row.putItemIdentity(it)
                row.putOutputItemDone(it)
            }
            RuntimeDiagnostics.retainReconnect(epoch, row)
        } catch (_: Throwable) { /* Diagnostics must never change delivery or retry policy. */ }
    }

    companion object {
        private val binding = ThreadLocal<Transport>()
        fun current(): Transport? = if (RuntimeDiagnostics.enabled) binding.get() else null
    }
}
