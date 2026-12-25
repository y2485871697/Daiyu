package app.daiyu.android.domain

sealed interface ModelEvent {
    data class TextDelta(val itemId: String, val text: String) : ModelEvent
    data class TextFinal(val itemId: String, val text: String) : ModelEvent
    /** An ongoing update; cumulative replaces the public text without completing the item. */
    data class ReasoningDelta(val itemId: String, val text: String, val cumulative: Boolean = false) : ModelEvent
    data class ReasoningFinal(val itemId: String, val text: String) : ModelEvent
    /** Incremental model-generated non-prose output (for example tool names and arguments). */
    data class OutputDelta(val itemId: String, val text: String, val cumulative: Boolean = false) : ModelEvent
    /** Replacement snapshot cumulative within one ModelSession, including submitted outputs, excluding open history. */
    data class ProtocolOutput(val items: List<String>) : ModelEvent
    /** Provider-reported hosted search only; never a locally executable tool. */
    data class NativeSearch(val itemId: String, val phase: NativeSearchPhase) : ModelEvent {
        init { require(itemId.isNotBlank() && itemId.length <= 512) }
    }
    data class ToolReady(val invocation: ToolInvocation) : ModelEvent
    /** Complete provider-reported cumulative snapshot for one request, not a session total or
     * billing receipt. null is unknown, not zero. Cache reads are a subset of total input,
     * not an additional charge. A later snapshot replaces all fields, even null or lower counts.
     * Providers normalize partial wire observations and apply their own upper count bound. */
    data class InputEstimate(val tokens: Long) : ModelEvent {
        init { require(tokens >= 0) }
    }
    data class Usage(val inputTokens: Long?, val outputTokens: Long?, val cachedTokens: Long? = null,
        val cacheCreationTokens: Long? = null) : ModelEvent {
        init {
            require(inputTokens == null || inputTokens >= 0)
            require(outputTokens == null || outputTokens >= 0)
            require(cachedTokens == null || cachedTokens >= 0)
            require(inputTokens == null || cachedTokens == null || cachedTokens <= inputTokens)
            require(cacheCreationTokens == null || cacheCreationTokens >= 0)
            require(inputTokens == null || cacheCreationTokens == null || cacheCreationTokens <= inputTokens)
            require(inputTokens == null || cachedTokens == null || cacheCreationTokens == null ||
                cacheCreationTokens <= inputTokens - cachedTokens)
        }
    }
}
enum class NativeSearchPhase { RUNNING, COMPLETED, FAILED, INCOMPLETE }
data class ToolOutput(val callId: ToolCallId, val output: String)
interface ModelSession {
    /** Applies to the next new request, never to transport resume of an in-flight request. */
    fun updateToolDefinitions(definitions: List<ToolDefinition>) {}
    /** Blocking, ordered delivery. Return only after a successful protocol terminal event. */
    fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit)
    fun cancel()
}
/** A child may request a fresh session only between completed provider requests. */
interface RequestRebindingModelSession : ModelSession {
    fun needsRebind(): Boolean
}

/** Optional transport-only resume capability. Implementations must not repost a model request or
 * tool outputs unless explicitly implementing RequestRetryModelSession. Cursor transports must
 * deliver only events not acknowledged by a successful sink return.
 * If the server cannot resume with those guarantees, canResume must be false. */
interface ResumableModelSession : ModelSession {
    val canResume: Boolean
    fun resume(sink: (ModelEvent) -> Unit)
}
/** Accepted public body since the frozen request boundary. Never includes opaque output,
 * reasoning, incomplete calls, or local tool side effects. Whitespace is significant. */
data class RequestContinuation(val textPrefix: String, val hasAcceptedOutput: Boolean = textPrefix.isNotEmpty()) {
    val instruction: String get() = "Continue the interrupted answer from exactly where the supplied assistant text ends. " +
        "Do not repeat that text. Do not repeat or re-execute completed tool calls; use their supplied results. " +
        "Discard any incomplete tool call from the interrupted response."
}

/** A new POST from the retained request boundary, distinct from cursor transport resume.
 * Submitted tool results are retained, never re-executed locally. */
interface RequestRetryModelSession : ResumableModelSession {
    val retriesCurrentRequest: Boolean get() = true
    /** Called only for a new request, never for an acknowledged cursor resume. */
    fun prepareContinuation(continuation: RequestContinuation) {
        require(!continuation.hasAcceptedOutput && continuation.textPrefix.isEmpty()) { "Session does not support partial-answer continuation" }
    }
    fun disconnectTransport()
}
/** Explicit acknowledgement: a stale gate returning Unit is NOT an acknowledgement. */
enum class ModelDeliveryAck { ACCEPTED, REJECTED }
data class TransportCheckpoint(val responseId: String, val sequence: Long, val decoderState: String) {
    init { require(responseId.matches(Regex("resp_[A-Za-z0-9_-]{1,180}"))); require(sequence >= 0) }
}
data class ModelEventBatch(val events: List<ModelEvent>, val checkpoint: TransportCheckpoint)
class ModelDeliveryRejectedException : IllegalStateException("Provider delivery was not accepted")

/** Only the original process/session may use this interface. The checkpoint is evidence, never
 * authority to open or recover a session after process death. A batch is one wire sequence;
 * terminal batches include Usage AND ProtocolOutput before their cursor is acknowledged. */
interface CheckpointedResumableModelSession : ResumableModelSession {
    fun nextAcknowledged(outputs: List<ToolOutput>, localSink: (ModelEvent) -> Unit,
        sink: (ModelEventBatch) -> ModelDeliveryAck) = nextAcknowledged(outputs, sink)
    fun nextAcknowledged(outputs: List<ToolOutput>, sink: (ModelEventBatch) -> ModelDeliveryAck)
    fun resumeAcknowledged(sink: (ModelEventBatch) -> ModelDeliveryAck)
    /** Interrupt just the current read. Unlike cancel(), this does not revoke the session. */
    fun disconnectTransport()
}
/** No provider request was sent; selection changed after its context was prepared. */
class ModelPreparationChangedException : IllegalStateException("model_preparation_changed")

fun interface ModelPort {
    fun prepareRequest() {}
    fun open(history: List<Message>): ModelSession
    fun open(history: List<Message>, tools: Set<ReadOnlyTool>): ModelSession {
        if (tools.isNotEmpty()) throw UnsupportedOperationException("Model port does not support tools")
        return open(history)
    }
    fun open(history: List<Message>, definitions: List<ToolDefinition>): ModelSession {
        if (definitions.isNotEmpty()) throw UnsupportedOperationException("Model port does not support tool definitions")
        return open(history)
    }
    /** Explicit platform-frozen image input; legacy transports must not silently drop it. */
    fun open(history: List<Message>, definitions: List<ToolDefinition>, images: ModelImagePlan): ModelSession =
        throw UnsupportedOperationException("This model does not accept frozen image input")
}
/** Opaque platform input, with no filesystem or permission API in the domain. */
interface ModelImagePlan
/** parameters is a JSON Schema supplied by the platform tool catalogue. */
data class ToolDefinition(val name: String, val description: String, val parameters: String, val sideEffect: Boolean = false)
fun interface BatteryTool { fun execute(invocation: ToolInvocation): String }
interface CatalogTool : BatteryTool { val definitions: List<ToolDefinition> }
enum class ReadOnlyTool(val toolName: String, val description: String) {
    BATTERY("get_battery_status", "读取当前设备电量和充电状态；无写入能力"),
    DEVICE_STATUS("device_status", "读取设备电量、内存、应用所在存储空间、Android版本与开机时长；无标识和写入能力")
}

interface ConversationStore {
    fun save(message: Message)
    /** Recovery adapters should atomically save RUNNING or verify an identical terminal row.
     * The legacy fallback supports first recovery only; override for crash-safe reconciliation. */
    fun reconcileRecovery(message: Message) = save(message)
}

/** Only fixed messages cross the model boundary; no service body or credentials. */
enum class ModelFailure(val userMessage: String) {
    AUTHENTICATION("鉴权失败（HTTP 401），请检查密钥与服务认证方式"),
    PERMISSION("访问被拒绝（HTTP 403），请检查账户及模型访问权限"),
    ENDPOINT("接口地址未找到或方法不支持，请检查服务地址和请求路径"),
    REDIRECT("接口返回重定向，请填写最终 HTTPS 地址"),
    RATE_LIMIT("请求过于频繁或额度不足（HTTP 429），请检查配额或稍后重试"),
    SERVER("模型服务端发生错误，请检查服务状态"),
    CONFIGURATION("无法准备模型请求，请检查服务地址及请求头设置"),
    REQUEST("服务拒绝了本次请求"),
    CONTEXT_LIMIT("请求超过模型上下文限制，请压缩上下文或调整输出上限"),
    PROTOCOL("服务未返回兼容的事件流，请检查所选接口协议"),
    INCOMPLETE("回复未完整结束"),
    TIMEOUT("请求超时"),
    TLS("HTTPS 安全连接失败，请检查服务证书和网络"),
    NETWORK("网络连接失败，请检查服务地址和网络")
}
enum class RequestRejection(val userMessage: String) {
    UNSPECIFIED(""),
    MODEL_UNAVAILABLE("当前服务无法提供所选模型，请核对模型标识和访问权限"),
    UNSUPPORTED_PARAMETER("服务不支持该请求参数"),
    UNSUPPORTED_VALUE("服务不支持该参数取值"),
    CONTEXT_LIMIT("请求超过模型上下文限制，请压缩上下文或调整输出上限"),
    PAYLOAD_TOO_LARGE("请求内容超过服务大小限制，请缩减附件或输入"),
    ENCRYPTED_REASONING_REJECTED("服务无法验证历史加密推理项"),
}

enum class RequestField(val wireName: String) {
    MODEL("model"), TOOLS("tools"), INCLUDE("include"), INPUT("input"), MESSAGES("messages"),
    TOOL_CHOICE("tool_choice"), REASONING("reasoning"), TEMPERATURE("temperature"), TOP_P("top_p"),
    MAX_OUTPUT_TOKENS("max_output_tokens"), MAX_TOKENS("max_tokens"),
    MAX_COMPLETION_TOKENS("max_completion_tokens"), SERVICE_TIER("service_tier"),
    WEB_SEARCH_OPTIONS("web_search_options"),
}

/** Closed reasoning choices used only for safe, exact mismatch diagnostics. */
enum class RequestReasoningEffort(val displayName: String) {
    OFF("关闭"), MINIMAL("最小"), LOW("低"), MEDIUM("中"), HIGH("高"), XHIGH("超高"), MAX("极高");
    val unsupportedMessage: String get() = "模型不支持${displayName}思考"
}

/** Only known wire codes cross the provider boundary; arbitrary provider text stays private. */
enum class ProviderErrorCode(val wireName: String) {
    AUTHENTICATION_ERROR("authentication_error"), INVALID_API_KEY("invalid_api_key"),
    PERMISSION_ERROR("permission_error"), PERMISSION_DENIED("permission_denied"),
    RATE_LIMIT_ERROR("rate_limit_error"), RATE_LIMIT_EXCEEDED("rate_limit_exceeded"),
    INSUFFICIENT_QUOTA("insufficient_quota"), API_ERROR("api_error"),
    SERVER_ERROR("server_error"), OVERLOADED_ERROR("overloaded_error"),
    MODEL_NOT_FOUND("model_not_found"), UNSUPPORTED_PARAMETER("unsupported_parameter"),
    UNSUPPORTED_VALUE("unsupported_value"), CONTEXT_LENGTH_EXCEEDED("context_length_exceeded"),
    INVALID_REQUEST_ERROR("invalid_request_error"), INVALID_VALUE("invalid_value"),
    INVALID_PARAMETER_VALUE("invalid_parameter_value"),
}

/** Closed transport observations only; no host, URL, body, headers or exception text. */
enum class ModelTransportPhase { PREPARING, SENDING, WAITING_HEADERS, READING_STREAM, DECODING }
enum class ModelTransportCause { DNS, CONNECT, TIMEOUT, TLS, SOCKET, IO, PREMATURE_EOF,
    PARTIAL_SSE_FRAME, PROTOCOL, HTTP, PROVIDER_REJECTION, CONFIGURATION }
enum class ModelRequestKind { POST, RESUME }

/** Closed observations for incomplete streams. Not authorization to continue or retry. */
enum class ModelIncompleteSignal { OUTPUT_LIMIT, CONTENT_FILTER, REFUSAL_FIELD, OTHER, UNSPECIFIED }
enum class ModelSocketDetail { UNKNOWN, RESET, CLOSED, ABORTED, BROKEN_PIPE, END_OF_STREAM, NETWORK_UNREACHABLE }

enum class ModelStreamStage { JSON_ENVELOPE, ERROR, MESSAGE_START, BLOCK_START, TEXT_DELTA,
    THINKING_DELTA, SIGNATURE_DELTA, INPUT_JSON_DELTA, CITATIONS_DELTA, UNKNOWN_DELTA,
    BLOCK_STOP, MESSAGE_DELTA, MESSAGE_STOP, UNKNOWN_EVENT, SAVED_ENVELOPE,
    HTTP_HEADERS, SSE_FRAME, RESPONSE_START, OUTPUT_ITEM_START, OUTPUT_ITEM_STOP, REASONING_PART,
    RESPONSE_COMPLETED, RESPONSE_INCOMPLETE, SEARCH_EVENT }
enum class ModelStreamIssue { VALIDATION, JSON_SHAPE, JSON_VALUE, EMPTY_RESPONSE, MISSING_STOP_REASON, UNCLOSED_BLOCK, TOOL_STOP_MISMATCH,
    CONTENT_TYPE, CONTENT_LIMIT, INDEX_VALUE, ITEM_IDENTITY, TOOL_ARGUMENTS, TOOL_STATUS, TOOL_IDENTITY,
    TOOL_CONFIRMATION, TOOL_OUTPUT_ECHO, TOOL_DUPLICATE_ID, TOOL_UNCONFIRMED,
    TOOL_NAME_MISMATCH, TOOL_ARGUMENT_MISMATCH, RESPONSE_STATUS, SEQUENCE, RESPONSE_ID }

enum class ModelTerminalItemKind { MESSAGE, REASONING, FUNCTION_CALL, FUNCTION_CALL_OUTPUT, WEB_SEARCH_CALL,
    CUSTOM_TOOL_CALL, COMPUTER_CALL, FILE_SEARCH_CALL, OTHER, MISSING, UNINDEXED, DIFFERENT_FUNCTION_CALL }

/** Closed observations only: neither wire IDs nor their hashes leave the decoder. */
enum class ModelItemIdentityReason {
    BLANK_ID, ID_TOO_LONG, INDEX_REBOUND, ID_REUSED, BINDING_CONFLICT, DUPLICATE_TERMINAL_ID,
}

data class ModelItemIdentityDiagnostic(
    val kind: ModelTerminalItemKind,
    val reason: ModelItemIdentityReason,
    val outputIndex: Int?,
    // Index of this (resolved) ID, not the old ID occupying outputIndex. Null if not indexed.
    val previousIndex: Int?,
    // A done item was retained at that slot before rejection; not proof of a completed response.
    val previousIndexDone: Boolean?,
    val viaAlias: Boolean,
    val idLength: Int,
    val idBlank: Boolean,
)

/** Failure-only, fixed classifications for a Responses output_item.done frame. */
enum class ModelOutputItemDoneCheck {
    ITEM_ENVELOPE, TOOL_PREVIEW, TOOL_OUTPUT_ECHO, SEARCH_PROJECTION, SEARCH_VALIDATION,
    SEARCH_IDENTITY, REASONING, OUTPUT_INDEX, IMAGE_RESULT, ITEM_RETENTION, TOOL_CALL, TOOL_CONFIRMATION,
}
enum class ModelSearchValidationCheck {
    CALL_FIELDS, KIND, PAGE_FIELDS, PAGE_URL, PAGE_METADATA, SIGNATURE, ERROR, ID, STATUS,
    ACTION_TYPE, ACTION_FIELDS, QUERY, SOURCES, SOURCE_FIELDS, SOURCE_TYPE, SOURCE_URL,
    SOURCE_TITLE, SNIPPET, SITE_NAME, PUBLISHED_AT, SITE_ICON, PAGE_ACTION, PAGE_ACTION_URL,
}
enum class ModelSearchCallField { ID, STATUS, ACTION }
data class ModelOutputItemDoneDiagnostic(
    val kind: ModelTerminalItemKind,
    val check: ModelOutputItemDoneCheck,
    val searchCheck: ModelSearchValidationCheck? = null,
    val missingCallField: ModelSearchCallField? = null,
    val missingFields: Int? = null,
    val extraFields: Int? = null,
)

enum class ModelTlsStage { UNKNOWN, HANDSHAKE, ESTABLISHED, REUSED }
enum class ModelTlsIssue { UNKNOWN, CERTIFICATE_EXPIRED, CERTIFICATE_NOT_YET_VALID, UNTRUSTED_CHAIN,
    CERTIFICATE, PEER_IDENTITY, RESET, CLOSED, TIMEOUT, PROTOCOL, HANDSHAKE }
data class ModelTlsDiagnostic(val stage: ModelTlsStage, val issue: ModelTlsIssue, val codex: Boolean)

data class ModelTransportDiagnostic(
    val phase: ModelTransportPhase,
    val cause: ModelTransportCause,
    val requestKind: ModelRequestKind,
    val requestElapsedMs: Long,
    val streamElapsedMs: Long?,
    val sseFrames: Long,
    val lastFrameAgeMs: Long?,
    val responseHeadersSeen: Boolean,
    val completionReceived: Boolean,
    val eofSeen: Boolean = false,
    val partialFrame: Boolean = false,
    val localDisconnectRequested: Boolean = false,
    val socketDetail: ModelSocketDetail = ModelSocketDetail.UNKNOWN,
    val streamStage: ModelStreamStage? = null,
    val streamIssue: ModelStreamIssue? = null,
    val announcedToolCalls: Int? = null,
    val confirmedToolCalls: Int? = null,
    val matchedToolCalls: Int? = null,
    val terminalItemKinds: Map<ModelTerminalItemKind, Int> = emptyMap(),
    val unconfirmedSlotKinds: Map<ModelTerminalItemKind, Int> = emptyMap(),
    val terminalOutputCount: Int? = null,
    val announcedSlotMin: Int? = null,
    val announcedSlotMax: Int? = null,
    val tls: ModelTlsDiagnostic? = null,
    val itemIdentity: ModelItemIdentityDiagnostic? = null,
    val incompleteSignal: ModelIncompleteSignal? = null,
    val outputItemDone: ModelOutputItemDoneDiagnostic? = null,
) {
    init {
        require(requestElapsedMs >= 0 && sseFrames >= 0)
        require(streamElapsedMs == null || streamElapsedMs >= 0)
        require(lastFrameAgeMs == null || lastFrameAgeMs >= 0)
        require(announcedToolCalls == null || announcedToolCalls >= 0)
        require(confirmedToolCalls == null || confirmedToolCalls >= 0)
        require(matchedToolCalls == null || matchedToolCalls >= 0)
    }
}

/** Closed classification plus bounded, redacted provider diagnostics; never raw bodies or headers. */
data class ModelRequestDiagnostic(
    val httpStatus: Int? = null,
    val rejection: RequestRejection = RequestRejection.UNSPECIFIED,
    val field: RequestField? = null,
    val unsupportedReasoningEffort: RequestReasoningEffort? = null,
    val reasoningLevelRejected: Boolean = false,
    val providerCode: ProviderErrorCode? = null,
    val transport: ModelTransportDiagnostic? = null,
    val providerDetail: ModelProviderDetail? = null,
    val confirmedOutputLimit: Boolean = false,
    val retryAfterMillis: Long? = null,
    val rejectedReasoningInputIndex: Int? = null,
    /** Entire encoded POST size, not necessarily the provider-limited field. */
    val postBodyBytes: Int? = null,
) {
    init {
        require(httpStatus == null || httpStatus in 300..599)
        require(unsupportedReasoningEffort == null ||
            rejection == RequestRejection.UNSUPPORTED_VALUE && field == RequestField.REASONING)
    }
}

open class ModelRequestException(
    val failure: ModelFailure,
    val diagnostic: ModelRequestDiagnostic? = null,
    val transportInterrupted: Boolean = false,
) : RuntimeException("Model request failed") {
    // A local SecurityException or an SSE permission error has no HTTP rejection status.
    val isHttpForbidden: Boolean get() = failure == ModelFailure.PERMISSION && diagnostic?.httpStatus == 403
    val hasUnconfirmedTerminalTools: Boolean get() =
        failure == ModelFailure.PROTOCOL && diagnostic?.transport?.streamIssue == ModelStreamIssue.TOOL_UNCONFIRMED

    val detailedMessage: String get() = modelFailureDetails(failure, diagnostic)
    // The compression timeline stores one string for its existing detail sheet.
    val compressionMessage: String get() = if (diagnostic?.providerDetail != null || diagnostic?.reasoningLevelRejected == true)
        detailedMessage else userMessage
    val userMessage: String get() {
        val detail = diagnostic ?: return failure.userMessage
        detail.unsupportedReasoningEffort?.let { return it.unsupportedMessage }
        val base = if (detail.rejection == RequestRejection.UNSPECIFIED) failure.userMessage else detail.rejection.userMessage
        val status = detail.httpStatus?.takeUnless { base.contains("HTTP $it") }?.let { "（HTTP $it）" }.orEmpty()
        val field = detail.field?.let { "，涉及字段：${it.wireName}" }.orEmpty()
        return base + status + field
    }
}

/** Local reconnect budget exhausted, distinct from provider/network failures. */
open class TransportReconnectDeadlineException(lateSuccess: Boolean = false, private val failureDetails: String? = null) : RuntimeException(
    if (lateSuccess) "错误重连期限已到，未接纳迟到的响应；此前正文和工具结果已保留。"
    else "错误重连期限已到，模型请求仍未恢复；此前正文和工具结果已保留。"
) {
    val userMessage: String = checkNotNull(message)
    val detailedMessage: String get() = userMessage + failureDetails?.let { "\n\n$it" }.orEmpty()
}
