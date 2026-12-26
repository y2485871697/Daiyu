package app.daiyu.android.model.generation

/** 显式选择的生成协议，模型支持情况由宿主确认。 */
enum class GenerationProtocol(val kind: GenerationKind, val suffix: String, val label: String) {
    OPENAI_IMAGES_JSON(GenerationKind.IMAGE, "/images/generations", "Images JSON"),
    OPENAI_IMAGE_EDIT_MULTIPART(GenerationKind.IMAGE, "/images/edits", "图片编辑 Multipart"),
    OPENAI_IMAGE_EDIT_JSON(GenerationKind.IMAGE, "/images/edits", "图片编辑 JSON image_url"),
    OPENAI_IMAGE_REFERENCE_JSON(GenerationKind.IMAGE, "/images/generations", "Images JSON 参考图"),
    NOVELAI_IMAGE_JSON(GenerationKind.IMAGE, "/ai/generate-image", "NovelAI 原生"),
    OPENAI_VIDEO_MULTIPART(GenerationKind.VIDEO, "/videos", "Videos Multipart"),
    OPENAI_VIDEO_JSON(GenerationKind.VIDEO, "/videos", "Videos JSON"),
    OPENAI_VIDEOS_GENERATIONS_JSON(GenerationKind.VIDEO, "/videos/generations", "Videos Generations JSON"),
    OPENAI_VIDEO_GENERATIONS_JSON(GenerationKind.VIDEO, "/video/generations", "Video Generations JSON"),
    ARK_CONTENTS_JSON(GenerationKind.VIDEO, "/contents/generations/tasks", "方舟内容生成任务"),
    VIDEO_CHAT_JSON(GenerationKind.VIDEO, "/chat/completions", "视频 Chat Completions");

    val isVideo: Boolean get() = kind == GenerationKind.VIDEO
}

enum class GenerationKind {
    IMAGE, VIDEO;
    internal fun accepts(protocol: GenerationProtocol): Boolean = this == protocol.kind
}

data class GenerationIdentity(val operationId: String, val itemId: String) {
    internal fun validate() {
        require(operationId.matches(Regex("[A-Za-z0-9_-]{1,128}")))
        require(itemId.matches(Regex("[A-Za-z0-9_-]{1,128}")))
    }
}

/** Takes a defensive snapshot; later caller mutation cannot change the submitted reference/mask. */
class GenerationInput(bytes: ByteArray, val mimeType: String) {
    private val snapshot = bytes.copyOf()
    val bytes: ByteArray get() = snapshot.copyOf()
    override fun toString(): String = "GenerationInput(<redacted>)"
}

/** endpoint is the full, exact resource URL, including any parent-configured API prefix. */
class GenerationRequest(
    val identity: GenerationIdentity,
    val protocol: GenerationProtocol,
    val endpoint: String,
    val apiKey: String,
    val model: String,
    val prompt: String,
    references: List<GenerationInput> = emptyList(),
    val mask: GenerationInput? = null,
    parameters: Map<String, String> = emptyMap(),
    val requestBodyJson: String = "",
    headers: Map<String, String> = emptyMap(),
) {
    val references: List<GenerationInput> = references.toList()
    val parameters: Map<String, String> = parameters.toMap()
    val headers: Map<String, String> = headers.toMap()
    override fun toString(): String = "GenerationRequest(protocol=$protocol, payload=<redacted>)"
}

data class GenerationMediaInfo(val mimeType: String, val width: Int = 0, val height: Int = 0)
data class GenerationAssetReceipt(val assetId: String)

/**
 * Parent boundary: inspect must actually decode/validate bytes, MIME, dimensions and resource
 * limits (not trust the declaration). commit must be atomic/idempotent for identity+outputIndex,
 * and must recheck the parent's owner/cancellation fence before publication. No chat DB access.
 */
interface GenerationAssets {
    fun inspect(kind: GenerationKind, bytes: ByteArray, declaredMime: String): GenerationMediaInfo
    fun commit(
        identity: GenerationIdentity,
        outputIndex: Int,
        kind: GenerationKind,
        bytes: ByteArray,
        info: GenerationMediaInfo,
    ): GenerationAssetReceipt
}

enum class GenerationFailure {
    INVALID_REQUEST, UNSUPPORTED_PARAMETER, UNSUPPORTED_REFERENCE, INVALID_MEDIA, INVALID_BATCH,
    CANCELLED, CONFIGURATION_PAUSED, STORE_UNAVAILABLE, IDENTITY_CONFLICT, ALREADY_ATTEMPTED, TRANSPORT,
    HTTP, EMPTY_RESPONSE, PROTOCOL, REMOTE_FAILED, DOWNLOAD_DENIED, ASSET_REJECTED,
}

class GenerationPreflightException(val failure: GenerationFailure) : IllegalArgumentException(failure.name)

/** Contains no credential. Poll/content URLs are always derived from the frozen request. */
data class GenerationHandle internal constructor(
    val identity: GenerationIdentity,
    val planFingerprint: String,
    val taskId: String,
    val pollUrl: String,
    val contentUrl: String,
)

sealed class GenerationSource {
    class Inline(bytes: ByteArray, val mimeType: String) : GenerationSource() {
        private val snapshot = bytes.copyOf()
        val bytes: ByteArray get() = snapshot.copyOf()

        // Let the ledger fill its final array without exposing the mutable snapshot.
        internal val byteCount: Int get() = snapshot.size
        internal fun copyBytesInto(destination: ByteArray, offset: Int) {
            snapshot.copyInto(destination, offset)
        }

        override fun toString(): String = "Inline(<redacted>)"
    }
    class Remote internal constructor(val url: String, internal val authenticated: Boolean = false) : GenerationSource() {
        override fun toString(): String = "Remote(<redacted>)"
    }
}

/** Invalid siblings are retained by index instead of causing valid outputs to disappear. */
data class GenerationOutput(
    val index: Int,
    val source: GenerationSource? = null,
    val failure: GenerationFailure? = null,
)

sealed class Submission {
    /** Provider completed; assets still need explicit downloadAndCommit through the parent boundary. */
    data class Completed(val outputs: List<GenerationOutput>) : Submission()
    data class Pending(val handle: GenerationHandle) : Submission()
    /** POST may have been accepted/billed. This result MUST NOT be interpreted as permission to retry. */
    data class Unknown(
        val reason: GenerationFailure,
        val statusCode: Int? = null,
        val handle: GenerationHandle? = null,
    ) : Submission()
    /** No POST was made by this invocation. An earlier attempt may still exist for this identity. */
    data class NotExecuted(val reason: GenerationFailure) : Submission()
}

data class GenerationBatchItem(val identity: GenerationIdentity, val submission: Submission)

/** Only fingerprints/identities/protocol go to the ledger, never prompts, bytes or credentials. */
data class GenerationAttempt(
    val identity: GenerationIdentity,
    val fingerprint: String,
    val protocol: GenerationProtocol,
)

sealed class GenerationReservation {
    object Started : GenerationReservation()
    data class Existing(val fingerprint: String, val submission: Submission? = null) : GenerationReservation()
}

/**
 * 所有客户端和进程共用的持久账本，reserve 原子落盘占位后才能返回 Started。
 * 已有身份在崩溃后也保持占用，finish 只更新原行；迟到结果不能降级 Completed 或抹掉已知输出。
 * 存储结果不明时停止发送；身份在账户内唯一，结果中的签名 URL 和媒体须受保护。
 */
interface GenerationAttemptStore {
    fun reserve(attempt: GenerationAttempt): GenerationReservation
    fun finish(attempt: GenerationAttempt, submission: Submission)
}

sealed class GenerationAssetResult {
    data class Committed(val receipt: GenerationAssetReceipt) : GenerationAssetResult()
    data class Failed(val reason: GenerationFailure) : GenerationAssetResult()
}

/**
 * Injected HTTP implementations must execute at most once: no redirects/auth/transport retries.
 * The one-argument SAM remains source-compatible. Legacy implementations are observable while
 * running but cannot be forcibly aborted; override the cancellation overload to register live I/O.
 */
fun interface GenerationHttp {
    fun execute(request: GenerationHttpRequest): GenerationHttpResponse

    fun execute(request: GenerationHttpRequest, cancellation: GenerationCancellation): GenerationHttpResponse {
        val execution = cancellation.begin()
        try {
            cancellation.throwIfCancelled()
            return execute(request).also { cancellation.throwIfCancelled() }
        } finally {
            execution.finish()
        }
    }
}

class GenerationHttpRequest internal constructor(
    val method: String,
    val url: String,
    headers: Map<String, String>,
    body: ByteArray?,
    val maxResponseBytes: Int,
) {
    val headers: Map<String, String> = headers.toMap()
    private val snapshot = body?.copyOf()
    val body: ByteArray? get() = snapshot?.copyOf()
    override fun toString(): String = "GenerationHttpRequest(method=$method, payload=<redacted>)"
}

class GenerationHttpResponse(val statusCode: Int, bytes: ByteArray, val mimeType: String = "") {
    private val snapshot = bytes.copyOf()
    val bytes: ByteArray get() = snapshot.copyOf()
    override fun toString(): String = "GenerationHttpResponse(status=$statusCode, payload=<redacted>)"
}
