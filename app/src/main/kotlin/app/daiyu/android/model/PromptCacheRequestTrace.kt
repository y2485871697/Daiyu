package app.daiyu.android.model

import app.daiyu.android.diagnostics.RuntimeDiagnostics
import app.daiyu.android.diagnostics.RuntimeDiagnostics.Code
import org.json.JSONObject

/** Per-POST numeric observations, including usage received before an interrupted terminal. */
internal class PromptCacheRequestTrace(request: JSONObject, retention: DaiyuPromptCacheRetention, bytes: Int) {
    private val markers = DaiyuPromptCaching.wireMarkers(request)
    private val span = RuntimeDiagnostics.begin(RuntimeDiagnostics.Stage.PROMPT_CACHE_WIRE,
        revision = markers.total.toLong(), size = bytes.toLong())

    init {
        span.mark(when (retention) {
            DaiyuPromptCacheRetention.NONE -> Code.CACHE_POLICY_NONE
            DaiyuPromptCacheRetention.FIVE_MINUTES -> Code.CACHE_POLICY_5M
            DaiyuPromptCacheRetention.ONE_HOUR -> Code.CACHE_POLICY_1H
        })
        span.mark(Code.CACHE_MARKERS_5M, count = markers.fiveMinutes.toLong())
        span.mark(Code.CACHE_MARKERS_1H, count = markers.oneHour.toLong())
        span.mark(Code.CACHE_MARKERS_INVALID, count = markers.invalid.toLong())
    }

    fun sent() = span.mark(Code.CACHE_REQUEST_SENT)
    fun status(status: Int) = span.mark(Code.CACHE_HTTP_STATUS, count = status.toLong())

    private var creationFiveMinutes: Long? = null
    private var creationOneHour: Long? = null

    fun usage(input: Long?, cached: Long?, creation: Long?, detail: JSONObject? = null) {
        fun count(key: String, previous: Long?): Long? {
            val observed = when (val value = detail?.opt(key)) {
                is Int -> value.toLong()
                is Long -> value
                else -> return previous
            }
            return observed.takeIf { it in 0..ProviderUsage.MAX_TOKENS } ?: previous
        }
        creationFiveMinutes = count("ephemeral_5m_input_tokens", creationFiveMinutes)
        creationOneHour = count("ephemeral_1h_input_tokens", creationOneHour)
        val reported = (if (input != null) 1L else 0L) or
            (if (cached != null) 2L else 0L) or (if (creation != null) 4L else 0L) or
            (if (creationFiveMinutes != null) 8L else 0L) or (if (creationOneHour != null) 16L else 0L)
        span.mark(Code.CACHE_USAGE, count = reported)
        span.mark(Code.CACHE_INPUT_TOKENS, count = input ?: -1L)
        span.mark(Code.CACHE_READ_TOKENS, count = cached ?: -1L)
        span.mark(Code.CACHE_CREATION_TOKENS, count = creation ?: -1L)
        span.mark(Code.CACHE_CREATION_5M_TOKENS, count = creationFiveMinutes ?: -1L)
        span.mark(Code.CACHE_CREATION_1H_TOKENS, count = creationOneHour ?: -1L)
    }

    fun messageStop(blocks: Int, stopped: Boolean, hasId: Boolean, reason: String?) {
        val flags = (if (stopped) 1L else 0L) or (if (hasId) 2L else 0L) or
            (if (reason != null) 4L else 0L)
        span.mark(Code.CACHE_MESSAGE_STOP, count = flags, size = blocks.toLong())
    }

    fun close(failure: Throwable?) = span.end(failure)
}
