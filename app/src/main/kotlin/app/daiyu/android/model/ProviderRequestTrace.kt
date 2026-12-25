package app.daiyu.android.model

import app.daiyu.android.domain.*
import app.daiyu.android.diagnostics.ModelStreamProgress
import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader

/** 记录单次请求的耗时、阶段和传输状态，排除原始内容。 */
internal class ProviderRequestTrace(
    private val kind: ModelRequestKind = ModelRequestKind.POST,
    private val now: () -> Long = System::nanoTime,
    private val progress: ModelStreamProgress.Request? = null,
) {
    var videoChat: app.daiyu.android.diagnostics.VideoChatTrace.Request? = null
        private set
    fun observeVideo(owner: app.daiyu.android.diagnostics.VideoChatTrace?) {
        videoChat = owner?.Request(kind)
    }
    private val retry = app.daiyu.android.diagnostics.ReconnectAttemptLog.current()
    private val redactions = mutableListOf<String>()
    val diagnosticRedactions: List<String> get() = redactions.toList()
    fun inheritRedactions(values: Collection<String>) { redactions += values }
    private var requestId: String? = null
    fun responseHeaders(connection: ModelHttpConnection) {
        redactions += connection.diagnosticRedactions
        requestId = ProviderHttpFailure.requestId(connection::responseHeader)
    }
    fun redactRequest(request: org.json.JSONObject) { redactions += providerRequestRedactions(request) }
    fun providerDetail(detail: ModelProviderDetail?): ModelProviderDetail? = ModelProviderDetail.sanitized(
        detail?.code, detail?.type, detail?.message, detail?.requestId ?: requestId, redactions)
    private val started = now()
    private var streamStarted: Long? = null
    private var lastFrame: Long? = null
    private var frames = 0L
    private var headersSeen = false
    private var partialFrame = false
    private var eof = false
    private var completed = false
    @Volatile private var locallyDisconnected = false
    var phase = ModelTransportPhase.PREPARING
        set(value) {
            field = value
            if (value == ModelTransportPhase.WAITING_HEADERS) { retry?.sent(kind); videoChat?.sent() }
        }
    var lookupTrace: LookupSearchTrace? = null
    var postBodyBytes: Int? = null
    var incompleteSignal: ModelIncompleteSignal? = null
    var outputItemDone: ModelOutputItemDoneDiagnostic? = null
    var streamStage: ModelStreamStage? = null
    var streamIssue: ModelStreamIssue? = null
    var itemIdentity: ModelItemIdentityDiagnostic? = null
    var announcedToolCalls: Int? = null
    var confirmedToolCalls: Int? = null
    var matchedToolCalls: Int? = null
    var terminalItemKinds: Map<ModelTerminalItemKind, Int> = emptyMap()
    var unconfirmedSlotKinds: Map<ModelTerminalItemKind, Int> = emptyMap()
    var terminalOutputCount: Int? = null
    var announcedSlotMin: Int? = null
    var announcedSlotMax: Int? = null
    var promptCache: PromptCacheRequestTrace? = null

    fun localDisconnectRequested() { locallyDisconnected = true; videoChat?.disconnectRequested() }
    fun headersReceived(status: Int = -1) { headersSeen = true; retry?.headers(kind); videoChat?.headers(status) }
    fun reader(input: InputStream): BufferedReader {
        streamStarted = now()
        phase = ModelTransportPhase.READING_STREAM
        return Reader(input, this)
    }
    fun frameReceived() {
        frames++
        progress?.frame()
        videoChat?.frame()
        lastFrame = now()
        phase = ModelTransportPhase.DECODING
    }
    fun reading() { phase = ModelTransportPhase.READING_STREAM }
    fun endOfStream(partial: Boolean) { eof = true; partialFrame = partial }
    fun completionReceived() { completed = true; phase = ModelTransportPhase.DECODING; videoChat?.complete() }

    fun diagnostic(failure: Exception, reason: ModelFailure, tls: ModelTlsDiagnostic? = null): ModelTransportDiagnostic {
        val at = now()
        fun elapsed(from: Long) = ((at - from) / 1_000_000).coerceAtLeast(0)
        val cause = when {
            partialFrame -> ModelTransportCause.PARTIAL_SSE_FRAME
            eof && !completed -> ModelTransportCause.PREMATURE_EOF
            failure is java.net.UnknownHostException -> ModelTransportCause.DNS
            failure is java.net.ConnectException -> ModelTransportCause.CONNECT
            failure is java.net.SocketTimeoutException -> ModelTransportCause.TIMEOUT
            failure is javax.net.ssl.SSLException -> ModelTransportCause.TLS
            failure is java.net.SocketException -> ModelTransportCause.SOCKET
            failure is java.io.IOException -> ModelTransportCause.IO
            failure is ModelRequestException && failure.diagnostic?.httpStatus != null -> ModelTransportCause.HTTP
            failure is ModelRequestException && failure.diagnostic?.providerCode != null -> ModelTransportCause.PROVIDER_REJECTION
            reason == ModelFailure.PROTOCOL -> ModelTransportCause.PROTOCOL
            reason == ModelFailure.CONFIGURATION -> ModelTransportCause.CONFIGURATION
            failure is ModelRequestException && failure.transportInterrupted -> ModelTransportCause.PREMATURE_EOF
            else -> ModelTransportCause.PROVIDER_REJECTION
        }
        return ModelTransportDiagnostic(phase, cause, kind, elapsed(started), streamStarted?.let(::elapsed),
            frames, lastFrame?.let(::elapsed), headersSeen, completed, eofSeen = eof, partialFrame = partialFrame,
            localDisconnectRequested = locallyDisconnected, socketDetail = socketDetail(failure), tls = tls,
            incompleteSignal = incompleteSignal.takeIf { reason == ModelFailure.INCOMPLETE && !eof && !completed },
            streamStage = streamStage.takeIf { reason == ModelFailure.PROTOCOL },
            outputItemDone = outputItemDone.takeIf { reason == ModelFailure.PROTOCOL && streamStage == ModelStreamStage.OUTPUT_ITEM_STOP },
            streamIssue = streamIssue.takeIf { reason == ModelFailure.PROTOCOL },
            itemIdentity = itemIdentity.takeIf { reason == ModelFailure.PROTOCOL && streamIssue == ModelStreamIssue.ITEM_IDENTITY },
            announcedToolCalls = announcedToolCalls.takeIf { reason == ModelFailure.PROTOCOL },
            confirmedToolCalls = confirmedToolCalls.takeIf { reason == ModelFailure.PROTOCOL },
            matchedToolCalls = matchedToolCalls.takeIf { reason == ModelFailure.PROTOCOL },
            terminalItemKinds = terminalItemKinds.takeIf { streamIssue == ModelStreamIssue.TOOL_UNCONFIRMED }.orEmpty(),
            unconfirmedSlotKinds = unconfirmedSlotKinds.takeIf { streamIssue == ModelStreamIssue.TOOL_UNCONFIRMED }.orEmpty(),
            terminalOutputCount = terminalOutputCount.takeIf { streamIssue == ModelStreamIssue.TOOL_UNCONFIRMED },
            announcedSlotMin = announcedSlotMin.takeIf { streamIssue == ModelStreamIssue.TOOL_UNCONFIRMED },
            announcedSlotMax = announcedSlotMax.takeIf { streamIssue == ModelStreamIssue.TOOL_UNCONFIRMED })
    }

    private fun socketDetail(failure: Throwable): ModelSocketDetail {
        val seen = java.util.IdentityHashMap<Throwable, Boolean>()
        var current: Throwable? = failure
        repeat(8) {
            val cause = current ?: return ModelSocketDetail.UNKNOWN
            if (seen.put(cause, true) != null) return ModelSocketDetail.UNKNOWN
            if (cause is java.net.SocketException || cause is java.io.EOFException) {
                // Inspect fixed symptoms locally; no exception text or chain leaves this function.
                val message = cause.message?.take(512)?.lowercase(java.util.Locale.ROOT).orEmpty()
                val detail = when {
                    "connection reset" in message -> ModelSocketDetail.RESET
                    "socket closed" in message || "socket is closed" in message -> ModelSocketDetail.CLOSED
                    "connection abort" in message -> ModelSocketDetail.ABORTED
                    "broken pipe" in message -> ModelSocketDetail.BROKEN_PIPE
                    "unexpected end of stream" in message -> ModelSocketDetail.END_OF_STREAM
                    "network is unreachable" in message -> ModelSocketDetail.NETWORK_UNREACHABLE
                    else -> ModelSocketDetail.UNKNOWN
                }
                if (detail != ModelSocketDetail.UNKNOWN) return detail
            }
            current = cause.cause
        }
        return ModelSocketDetail.UNKNOWN
    }

    internal class Reader(input: InputStream, val trace: ProviderRequestTrace) :
        BufferedReader(InputStreamReader(input, Charsets.UTF_8))
}
