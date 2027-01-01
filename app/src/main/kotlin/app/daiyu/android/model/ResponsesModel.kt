package app.daiyu.android.model

import app.daiyu.android.domain.delegation.ChildModelPostObservation
import app.daiyu.android.domain.*
import app.daiyu.android.storage.ModelSettings
import app.daiyu.android.model.images.FrozenMessageImagePlan
import app.daiyu.android.diagnostics.DiagnosticEvent
import app.daiyu.android.model.sessiongateway.SessionGateway
import app.daiyu.android.model.sessiongateway.SessionGatewayContext
import app.daiyu.android.model.videos.FrozenMessageVideoPlan
import app.daiyu.android.model.videos.OpenRouterVideoCapability
import app.daiyu.android.model.videos.VideoPostApprovalProvider
import app.daiyu.android.model.videos.VideoPostRequest
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.HttpsURLConnection

class ResponsesModel internal constructor(
    private val settings: ModelSettings,
    private val connect: ((URL) -> HttpsURLConnection)?,
    private val imageInputSupported: Boolean?,
    private val assistantInstructions: String? = null,
    private val videoInputCapability: OpenRouterVideoCapability? = null,
    private val videoPostApprovalProvider: VideoPostApprovalProvider? = null,
    private val sessionContext: SessionGatewayContext? = null,
    private val backgroundResume: app.daiyu.android.model.reconnect.FrozenResponsesBackground? = null,
    private val oauthHeaders: (app.daiyu.android.model.oauth.CodexAuth) -> Map<String, String> = app.daiyu.android.model.oauth.CodexOAuthRuntime::headers,
    private val oauthRefresh: (app.daiyu.android.model.oauth.CodexAuth, String) -> Map<String, String> = app.daiyu.android.model.oauth.CodexOAuthRuntime::refreshHeaders,
    private val summaryRequest: Boolean = false,
    private val beforeConnect: () -> Unit = {},
) : ModelPort {
    /** Preserve the assembled model/media/approval context; never bypass its approved open. */
    fun withBackgroundResume(capability: app.daiyu.android.model.reconnect.FrozenResponsesBackground): ResponsesModel {
        capability.requireMatches(settings)
        return ResponsesModel(settings, connect, imageInputSupported, assistantInstructions,
            videoInputCapability, videoPostApprovalProvider, sessionContext, capability, oauthHeaders, oauthRefresh, summaryRequest, beforeConnect)
    }
    private fun exposed(session: Session): ModelSession = if (backgroundResume != null) session else object : RequestRetryModelSession {
        override fun updateToolDefinitions(definitions: List<ToolDefinition>) = session.updateToolDefinitions(definitions)
        override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) = session.next(outputs, sink)
        override fun cancel() = session.cancel()
        override val canResume: Boolean get() = session.canResume
        override fun resume(sink: (ModelEvent) -> Unit) = session.resume(sink)
        override fun prepareContinuation(continuation: RequestContinuation) = session.prepareContinuation(continuation)
        override fun disconnectTransport() = session.disconnectTransport()
    }
    internal constructor(settings: ModelSettings, connect: (URL) -> HttpsURLConnection) : this(settings, connect, null)
    constructor(settings: ModelSettings) : this(settings, null, null)
    internal constructor(snapshot: ProviderSnapshot, assistantInstructions: String? = null,
                         videoInputCapability: OpenRouterVideoCapability? = null,
                         videoPostApprovalProvider: VideoPostApprovalProvider? = null,
                         sessionContext: SessionGatewayContext? = null) : this(snapshot.asModelSettings(),
        null, snapshot.imageInputSupported, assistantInstructions,
        videoInputCapability, videoPostApprovalProvider, sessionContext)
    override fun open(history: List<Message>): ModelSession = open(history, settings.enabledTools())
    override fun open(history: List<Message>, tools: Set<ReadOnlyTool>): ModelSession = open(history, tools.map {
        ToolDefinition(it.toolName, it.description, """{"type":"object","properties":{},"required":[],"additionalProperties":false}""")
    })
    override fun open(history: List<Message>, definitions: List<ToolDefinition>): ModelSession =
        exposed(Session(settings, history, connect, definitions.toList(), imageInputSupported, null, assistantInstructions,
            sessionContext = sessionContext, backgroundResume = backgroundResume, oauthHeaders = oauthHeaders, oauthRefresh = oauthRefresh, summaryRequest = summaryRequest, beforeConnect = beforeConnect))
    override fun open(history: List<Message>, definitions: List<ToolDefinition>, images: ModelImagePlan): ModelSession =
        exposed(Session(settings, history, connect, definitions.toList(), imageInputSupported, images, assistantInstructions,
            sessionContext = sessionContext, backgroundResume = backgroundResume, oauthHeaders = oauthHeaders, oauthRefresh = oauthRefresh, summaryRequest = summaryRequest, beforeConnect = beforeConnect))

    /** OpenRouter 视频入口，构造时传入冻结视频所用的同一运行期授权。
     * 每次 HTTP POST 重新审批；会话是阻塞调用，须在工作线程驱动，审批可等待 UI。
     */
    fun open(history: List<Message>, definitions: List<ToolDefinition>, videos: FrozenMessageVideoPlan,
             images: ModelImagePlan? = null): ModelSession =
        exposed(Session(settings, history, connect, definitions.toList(), imageInputSupported, images,
            assistantInstructions, videoInputCapability, videos, videoPostApprovalProvider, sessionContext, backgroundResume, oauthHeaders, oauthRefresh, summaryRequest, beforeConnect))

    private class UseFileReferences(val reason: DiagnosticEvent) : Exception()

    private class Session(
        private val settings: ModelSettings,
        history: List<Message>,
        private val connect: ((URL) -> HttpsURLConnection)?,
        private var tools: List<ToolDefinition>,
        private val capability: Boolean?,
        images: ModelImagePlan?,
        private val assistantInstructions: String?,
        private val videoCapability: OpenRouterVideoCapability? = null,
        videos: FrozenMessageVideoPlan? = null,
        private val videoPostApprovalProvider: VideoPostApprovalProvider? = null,
        private val sessionContext: SessionGatewayContext? = null,
        private val backgroundResume: app.daiyu.android.model.reconnect.FrozenResponsesBackground? = null,
        private val oauthHeaders: (app.daiyu.android.model.oauth.CodexAuth) -> Map<String, String>,
        private val oauthRefresh: (app.daiyu.android.model.oauth.CodexAuth, String) -> Map<String, String>,
        private val summaryRequest: Boolean = false,
        private val beforeConnect: () -> Unit = {},
    ) : CheckpointedResumableModelSession, RequestRetryModelSession {
        private var decoder = ResponsesStream.State(bufferDeltas = true)
        private var resumeAllowed = false
        // Session-local only. A rejected opaque item stays in saved history and the protocol transcript.
        private var excludedReasoning = emptySet<String>()
        private var requestRedactions: List<String> = emptyList()
        private var hostedImage = false
        private var consumerFailure = false
        private var acknowledgedSink: ((ModelEventBatch) -> ModelDeliveryAck)? = null
        @Synchronized
        override fun updateToolDefinitions(definitions: List<ToolDefinition>) {
            tools = definitions.toList()
            tools = visibleTools(tools)
        }

        private val retry = app.daiyu.android.model.reconnect.ModelRequestRetry()
        private val cursorAvailable: Boolean get() = backgroundResume != null && resumeAllowed && decoder.canResume
        override val retriesCurrentRequest: Boolean get() = !cursorAvailable
        override fun prepareContinuation(continuation: RequestContinuation) = retry.prepare(continuation)
        override val canResume: Boolean get() = !cancelled.get() && (cursorAvailable || retry.available)
        @Synchronized
        override fun nextAcknowledged(outputs: List<ToolOutput>, sink: (ModelEventBatch) -> ModelDeliveryAck) {
            check(backgroundResume != null)
            acknowledgedSink = sink
            try { next(outputs) {} } finally { acknowledgedSink = null }
        }
        @Synchronized
        override fun resume(sink: (ModelEvent) -> Unit) {
            checkCancelled()
            check(backgroundResume == null) { "Background recovery requires acknowledgements" }
            retry.replay { next(it, sink) }
        }
        @Synchronized
        override fun resumeAcknowledged(sink: (ModelEventBatch) -> ModelDeliveryAck) {
            checkCancelled()
            check(canResume) { "Original response cannot be resumed" }
            consumerFailure = false
            if (!cursorAvailable) {
                retry.replay { nextAcknowledged(it, sink) }
                return
            }
            val id = requireNotNull(decoder.responseId)
            val sequence = requireNotNull(decoder.acknowledgedSequence)
            val trace = ProviderRequestTrace(ModelRequestKind.RESUME).also { it.inheritRedactions(requestRedactions) }
            trace.observeVideo(sessionContext?.videoChatTrace)
            var conn: ModelHttpConnection? = null
            var configuringRequest = true
            var voiceSearch: VoiceSearchRequestTrace? = null
            var deliveryFailure: Exception? = null
            val deliver: (ModelEventBatch) -> ModelDeliveryAck = { batch ->
                batch.events.forEach { trace.videoChat?.decoded(it); voiceSearch?.received(it) }
                if (!cancelled.get()) batch.events.forEach { direct?.observe(it) }
                try { sink(batch) } catch (failure: Exception) { deliveryFailure = failure; throw failure }
            }
            try {
                val url = settings.requestEndpoint() + "/$id?stream=true&starting_after=$sequence"
                val authentication = authHeaders()
                conn = ModelHttpTransport.open(URL(url), connect, beforeConnect, settings.endpoint)
                synchronized(postLock) { checkCancelled(); connectionTrace = conn to trace; connection = conn }
                conn.requestMethod = "GET"; conn.doOutput = false; conn.instanceFollowRedirects = false
                conn.connectTimeout = 20_000; conn.readTimeout = 600_000
                settings.customHeaders.applyTo(conn)
                authentication.forEach { (name, value) -> conn.setRequestProperty(name, value) }
                conn.setRequestProperty("Accept", "text/event-stream")
                checkCancelled()
                configuringRequest = false
                if (settings.requestOptions.voiceTextOnly || settings.requestOptions.nativeSearchEnabled(ProviderProtocol.RESPONSES, settings.model, settings.endpoint, tools)) voiceSearch = VoiceSearchRequestTrace(ProviderProtocol.RESPONSES, null)
                val status = conn.responseCode { trace.phase = ModelTransportPhase.WAITING_HEADERS }
                trace.headersReceived(status); trace.responseHeaders(conn)
                voiceSearch?.sent()
                if (status !in 200..299) {
                    // The catch below decides from the classified failure, including 408
                    // and structured transient errors. Never drop a cursor before classification.
                    retryAuthentication(status, authentication)
                    throw ProviderHttpFailure.from(conn, status, cancelled::get, extraRedactions = requestRedactions)
                }
                if (conn.contentType?.substringBefore(';')?.trim()?.equals("text/event-stream", true) != true) {
                    resumeAllowed = false
                    trace.streamStage = ModelStreamStage.HTTP_HEADERS
                    trace.streamIssue = ModelStreamIssue.CONTENT_TYPE
                    throw ModelRequestException(ModelFailure.PROTOCOL)
                }
                trace.phase = ModelTransportPhase.READING_STREAM
                val items = trace.reader(conn.inputStream).useProviderResponse {
                    decoder.readAcknowledged(it, cancelled::get, transcript::protocolItems, deliver)
                }
                trace.completionReceived()
                voiceSearch?.completed()
                acceptItems(items)
                usable = true
                resumeAllowed = false
                retry.completed()
            } catch (failure: Exception) {
                if (failure === deliveryFailure) {
                    if (failure !is ModelDeliveryRejectedException) {
                        consumerFailure = true
                        resumeAllowed = false
                        retry.completed()
                    }
                    throw failure
                }
                checkCancelled()
                val classified = providerTransportFailure(failure, configuringRequest, trace, conn, codex = settings.oauth != null)
                trace.videoChat?.failure(classified)
                if (classified !is ModelDeliveryRejectedException &&
                    (classified as? ModelRequestException)?.isHttpForbidden != true &&
                    (classified as? ModelRequestException)?.failure !in setOf(ModelFailure.NETWORK, ModelFailure.TIMEOUT, ModelFailure.SERVER, ModelFailure.RATE_LIMIT) &&
                    !((classified as? ModelRequestException)?.failure == ModelFailure.AUTHENTICATION && rejectedAuthorization != null)) resumeAllowed = false
                if (refreshFailed) { resumeAllowed = false; retry.completed() }
                else retry.failed(classified, authenticationRetry = classified is ModelRequestException &&
                    classified.failure == ModelFailure.AUTHENTICATION && rejectedAuthorization != null)
                throw classified
            } finally {
                releaseFinishedRead()
                trace.videoChat?.closed(cancelled.get() || Thread.currentThread().isInterrupted, deliveryFailure != null)
                voiceSearch?.close(cancelled.get() || Thread.currentThread().isInterrupted)
                synchronized(postLock) { if (connection === conn) { connection = null; connectionTrace = null } }
                try { conn?.disconnect() } catch (_: Exception) {}
            }
        }
        // A cursor GET still needs both the accepted decoder and the exact redactions.
        // New POST retries instead rebuild them from the retained request boundary.
        private fun releaseFinishedRead() {
            if (cursorAvailable && !cancelled.get()) return
            requestRedactions = emptyList()
            if (backgroundResume != null) decoder = ResponsesStream.State(bufferDeltas = true)
        }
        private fun acceptItems(items: List<String>) {
            val calls = mutableSetOf<String>()
            items.forEach { raw ->
                val item = JSONObject(raw)
                if (item.optString("type") == "function_call") {
                    val id = item.opt("call_id") as? String ?: throw ModelRequestException(ModelFailure.PROTOCOL)
                    if (id.isBlank() || !calls.add(id)) throw ModelRequestException(ModelFailure.PROTOCOL)
                }
                app.daiyu.android.model.images.FrozenMessageImagePlan.rejectRawImageNode(item)
                transcript.append(item, raw)
            }
            pending = calls.toSet()
        }
        override fun disconnectTransport() {
            val current = synchronized(postLock) {
                connectionTrace?.takeIf { it.first === connection }?.second?.localDisconnectRequested()
                connection
            }
            try { current?.disconnect() } catch (_: Exception) {}
        }
        private val cancelled = AtomicBoolean(false)
        private val postLock = Any()
        private val historyIdentity = Any()
        @Volatile private var approvalWait: Job? = null
        @Volatile private var pendingVideoPost: VideoPostRequest? = null
        private var postNumber = 0
        @Volatile private var connection: ModelHttpConnection? = null
        @Volatile private var connectionTrace: Pair<ModelHttpConnection, ProviderRequestTrace>? = null
        private val imagePlan: FrozenMessageImagePlan?
        private val videoPlan = videos
        private val videoHistory: List<Message>?
        private var direct: DirectMediaPlan?
        private var fallbackHistory: List<Message>?
        private var transcript: SessionTranscript
        init {
            val snapshot = FrozenMessageImagePlan.snapshot(history)
            imagePlan = ImageRequestPreflight.history(settings, ProviderProtocol.RESPONSES, capability, snapshot, images)
            videoPlan?.validate(settings, videoCapability, snapshot)
            // Approval is bound to the exact original rows on every video POST.
            videoHistory = snapshot.takeIf { videoPlan != null }
            direct = if (summaryRequest || videoPlan != null || sessionContext?.mediaSend != null) null else
                sessionContext?.directMedia?.let { plan ->
                    plan.forHistory(settings, snapshot).also {
                        if (it == null) plan.record(DiagnosticEvent.RESPONSES_MEDIA_HISTORY_MISMATCH)
                        else if (plan.responseVideos.isNotEmpty()) plan.record(DiagnosticEvent.RESPONSES_VIDEO_HISTORY_BOUND)
                    }
                }
            fallbackHistory = snapshot.takeIf { direct != null }
            transcript = initialInput(snapshot)
        }
        private fun initialInput(snapshot: List<Message>) = SessionTranscript(ResponsesRequest.history(snapshot, imagePlan,
            videoPlan, references = sessionContext?.messageReferences, direct = direct))
        private val input get() = transcript.sourceRows
        private var quotedStreams = sessionContext?.messageReferences?.restoredStreams(input).orEmpty()
        private val showMessageReader = sessionContext?.messageReferences?.available == true
        private fun visibleTools(definitions: List<ToolDefinition>) = if (showMessageReader) definitions else
            definitions.filterNot { it.name == app.daiyu.android.references.MessageReferenceReader.NAME }
        init { tools = visibleTools(tools) }
        private val mediaFiles = OfficialImageFiles(settings, connect, cancelled::get, mediaRegistry = true,
            beforeConnect = beforeConnect) { connection = it }
        private fun releaseFiles() { imageFiles.closeAsync(); mediaFiles.closeAsync() }
        private val imageFiles = OfficialImageFiles(settings, connect, cancelled::get) { connection = it }
        private var usable = true
        private var started = false
        private var pending = emptySet<String>()
        init { settings.validate() }
        private var refreshAttempted = false
        private var refreshFailed = false
        private var rejectedAuthorization: String? = null
        private fun retryAuthentication(status: Int, headers: Map<String, String>): ModelFailure? {
            if (status != 401 || settings.oauth == null || refreshAttempted) return null
            val rejected = headers["Authorization"] ?: return null
            refreshAttempted = true
            rejectedAuthorization = rejected
            return ModelFailure.AUTHENTICATION
        }
        private fun authHeaders(): Map<String, String> {
            settings.validateConnection()
            val result = if (settings.oauth == null) mapOf("Authorization" to "Bearer ${settings.apiKey}")
            else try {
                val rejected = rejectedAuthorization
                if (rejected == null) oauthHeaders(settings.oauth)
                else {
                    rejectedAuthorization = null
                    refreshFailed = true
                    oauthRefresh(settings.oauth, rejected).also { refreshFailed = false }
                }
            }
                catch (cancelled: java.util.concurrent.CancellationException) { throw cancelled }
                catch (failure: app.daiyu.android.model.oauth.CodexOAuthFailure) {
                    throw ModelRequestException(when (failure.reason) {
                        app.daiyu.android.model.oauth.CodexOAuthFailureReason.NETWORK -> ModelFailure.NETWORK
                        app.daiyu.android.model.oauth.CodexOAuthFailureReason.TIMEOUT -> ModelFailure.TIMEOUT
                        app.daiyu.android.model.oauth.CodexOAuthFailureReason.RATE_LIMITED -> ModelFailure.RATE_LIMIT
                        app.daiyu.android.model.oauth.CodexOAuthFailureReason.SERVER -> ModelFailure.SERVER
                        else -> ModelFailure.AUTHENTICATION
                    })
                }
                catch (_: Exception) { throw ModelRequestException(ModelFailure.AUTHENTICATION) }
            checkCancelled()
            return result
        }
        private fun checkCancelled() {
            if (cancelled.get() || Thread.currentThread().isInterrupted) throw InterruptedException()
        }
        @Synchronized
        override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
            val first = !started && outputs.isEmpty() && !retry.replaying && direct != null
            try {
                sendRound(outputs, sink, first)
            } catch (fallback: UseFileReferences) {
                checkCancelled()
                check(first)
                direct?.record(fallback.reason)
                retry.completed()
                direct?.useReferences()
                direct = null
                transcript = initialInput(checkNotNull(fallbackHistory))
                fallbackHistory = null
                quotedStreams = sessionContext?.messageReferences?.restoredStreams(input).orEmpty()
                started = false
                usable = true
                sendRound(outputs, sink, false)
            } finally {
                if (started) fallbackHistory = null
            }
        }
        private fun sendRound(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit, firstMedia: Boolean) {
            checkCancelled()
            if (backgroundResume != null) check(acknowledgedSink != null) { "Background streaming requires an explicit checkpoint consumer" }
            decoder = ResponsesStream.State(bufferDeltas = true)
            resumeAllowed = false
            consumerFailure = false
            check(usable && (!started || pending.isNotEmpty())) { "Responses session cannot be replayed" }
            require(outputs.map { it.callId.value }.toSet() == pending && outputs.size == pending.size) {
                "Tool outputs must match all pending tool calls exactly once"
            }
            val savedPending = pending
            val savedStarted = started
            val savedTools = tools
            val hadReasoningRepair = excludedReasoning.isNotEmpty()
            if (!retry.replaying) { refreshAttempted = false; refreshFailed = false; rejectedAuthorization = null }
            transcript.capture(retry, outputs) {
                pending = savedPending; started = savedStarted; usable = true; tools = savedTools
            }
            started = true
            usable = false
            outputLimit = null; limitRows = null
            try {
                advance(outputs, firstMedia, sink)
                while (limitRows != null) {
                    settings.requestOptions.requireAutomaticContinuationAllowed()
                    advance(emptyList()) { event -> sink(checkNotNull(outputLimit).map(event)) }
                }
                retry.completed()
            } catch (failure: Exception) {
                if (sessionContext?.mediaSend != null || hostedImage || consumerFailure || refreshFailed) retry.completed() else retry.failed(failure,
                    authenticationRetry = failure is ModelRequestException && failure.failure == ModelFailure.AUTHENTICATION && rejectedAuthorization != null,
                    encryptedReasoningRepair = !hadReasoningRepair && excludedReasoning.isNotEmpty() &&
                        (failure as? ModelRequestException)?.diagnostic?.rejection == RequestRejection.ENCRYPTED_REASONING_REJECTED)
                if (!retry.available && !cursorAvailable) releaseFiles()
                throw failure
            }
        }
        private var outputLimit: OutputLimitContinuation? = null
        private var limitRows: List<JSONObject>? = null
        /** Queue the next request with the capped text as assistant history, like Messages pause_turn. */
        private fun continueAfterOutputLimit(limit: ResponsesStream.OutputLimitReached) {
            val next = outputLimit?.next(limit) ?: OutputLimitContinuation(limit)
            if (next.rounds > OUTPUT_LIMIT_ROUNDS) throw ModelRequestException(ModelFailure.INCOMPLETE)
            outputLimit = next
            pending = emptySet()
            val text = limit.texts.joinToString("") { it.second }
            limitRows = listOf(JSONObject().put("role", "assistant").put("content", text),
                JSONObject().put("role", "user").put("content", RequestContinuation(text).instruction))
        }
        private fun advance(outputs: List<ToolOutput>, firstMedia: Boolean = false, sink: (ModelEvent) -> Unit) {
            outputs.forEach {
                val item = JSONObject().put("type", "function_call_output").put("call_id", it.callId.value).put("output", it.output)
                transcript.append(item)
            }
            val continuation = if (limitRows == null) retry.continuation else RequestContinuation("")
            limitRows?.forEach { row -> transcript.append(row) }
            limitRows = null
            if (continuation.hasAcceptedOutput) {
                val additions = listOfNotNull(
                    ("assistant" to continuation.textPrefix).takeIf { continuation.textPrefix.isNotEmpty() },
                    "user" to continuation.instruction)
                additions.forEach { (role, text) ->
                    val row = JSONObject().put("role", role).put("content", text)
                    transcript.append(row)
                }
            }
            var request = ResponsesRequest.withAssistantInstructions(
                settings.requestOptions.applyToDetachedRequest(ResponsesRequest.body(settings.model, transcript.requestRows(), tools, settings.requestOptions.nativeSearchEnabled(ProviderProtocol.RESPONSES, settings.model, settings.endpoint, tools), settings.endpoint), ProviderProtocol.RESPONSES,
                    settings.requestOptions.nativeSearchEnabled(ProviderProtocol.RESPONSES, settings.model, settings.endpoint, tools)),
                sessionContext?.assistantPrompt?.invoke() ?: assistantInstructions,
            )
            // Validate custom-body history before trusted tool-image projection changes it.
            videoPlan?.validateRequest(settings, request, input)
            val screenInput = ScreenToolImageInput.prepare(request, input, settings, capability,
                (imagePlan?.media.orEmpty() + quotedStreams).map { it.bytes.toInt() }, cancelled::get, sessionContext?.screenImageReader, outputs.map { it.callId.value }.toSet())
            request = screenInput.request
            val videoWireInput = if (videoPlan == null) input else
                RequestBodyMerge.copyArray(request.getJSONArray("input"))
            if (java.net.URI(settings.endpoint).host.equals("ark.cn-beijing.volces.com", true)) request.remove("include")
            // Never replay a paid POST to discover capabilities. Video-input grants and
            // Codex have their own exact protocol contracts, not the image-output policy.
            val wireModel = request.optString("model")
            val directImage = videoPlan == null && settings.oauth == null && !summaryRequest &&
                settings.generationOutput == app.daiyu.android.model.catalog.CatalogOutput.IMAGE &&
                !settings.requestOptions.voiceTextOnly
            if (settings.requestOptions.lookupSources && settings.requestOptions.nativeSearchRequested) {
                request.optJSONArray("include")?.put("web_search_call.action.sources")
                // An isolated source lookup cannot use a prose-only answer. Never force a
                // local tool, a normal conversation or the subsequent document reader.
                val hosted = request.optJSONArray("tools")
                if (tools.isEmpty() && hosted != null && hosted.length() == 1 &&
                    hosted.optJSONObject(0)?.opt("type") == "web_search") {
                    request.put("tool_choice", "required")
                }
            }
            if (directImage) request.remove("include")
            // A confirmed registry image uses the Responses image envelope independently of
            // the model name. Replace the chat tools, never append to them or retry another shape.
            val mediaSend = sessionContext?.mediaSend
            hostedImage = directImage && !settings.requestOptions.codex &&
                (mediaSend?.responsesImage ?: ResponsesImageOutput.applies(wireModel))
            val imageOutput = if (hostedImage) {
                ResponsesImageOutput.configure(request)
                if (mediaSend == null) sessionContext?.outputImageSize?.let { size ->
                    request.getJSONArray("tools").getJSONObject(0).put("size", size)
                }
                ResponsesImageOutput(sessionContext?.publishReplyImage)
            } else if (directImage && sessionContext?.mediaSend?.video == false) {
                // Receive an existing terminal image only. Do not configure a hosted tool or change the wire plan.
                sessionContext.publishReplyImage?.let { ResponsesImageOutput(hosted = false, publish = it) }
            } else null
            request.remove("daiyu_image_config")
            request.remove("daiyu_media_reasoning")
            if (backgroundResume != null) {
                backgroundResume.requireMatches(settings)
                request.put("background", true).put("stream", true).put("store", false)
            } else require(!request.has("background") || request.opt("background") == false) { "Background mode requires explicit informed opt-in" }
            if (settings.oauth != null) app.daiyu.android.model.oauth.CodexRequestPolicy.apply(request, settings.requestOptions.speedMode, preserveReasoning = summaryRequest)
            val finalUrl = settings.requestEndpoint()
            SessionGateway.applyResponses(request, finalUrl, settings.requestOptions.sessionGateway, sessionContext)
            ReasoningRequestPolicy.validate(request, ProviderProtocol.RESPONSES, if (summaryRequest) null else settings.reasoningOverride,
                if (summaryRequest) null else request.opt("model") as? String)
            val sessionHeaders = SessionGateway.headers(finalUrl, sessionContext, settings.requestOptions.sessionGateway)
            mediaSend?.apply(settings, request, hostedImage)
            // Video-only allowlist and exact history binding apply to the final merged payload
            // on EVERY round, before serialization/connect. Ordinary provider options stay flexible.
            videoPlan?.validateRequest(settings, request, videoWireInput)
            // Resolve on a small copy: never mutate the session's marker history between rounds.
            val projectedRequest = ResponsesEncryptedReasoningRecovery.omit(
                TerminalToolResultProjection.request(request, settings.protocol), excludedReasoning)
            val wireRequest = RequestBodyMerge.wireCopy(projectedRequest)
            // Some relays emit synthetic on output items but reject it on input. Strip only
            // the item-level marker on the detached wire copy, never text or tool payloads.
            wireRequest.optJSONArray("input")?.let { rows ->
                for (i in 0 until rows.length()) rows.optJSONObject(i)?.remove("synthetic")
            }
            val originals = direct
            val inline = originals?.inlineMedia.orEmpty()
            val requestBytes = try {
                val hostedVideo = originals?.responseVideos?.isNotEmpty() == true
                if (firstMedia && hostedVideo) originals?.record(DiagnosticEvent.RESPONSES_VIDEO_PREFLIGHT)
                // Check the complete merged request and inline streams before any auxiliary POST.
                if (originals?.hostedMedia?.isNotEmpty() == true || (imagePlan != null && OfficialImageFiles.supported(settings) && backgroundResume == null)) {
                    ImageRequestPreflight.prepare(projectedRequest, settings, imagePlan, cancelled::get, videoPlan,
                        quoted = quotedStreams, direct = inline).use { }
                }
                if (originals != null && originals.hostedMedia.isNotEmpty()) mediaFiles.resolveMedia(wireRequest, originals)
                val uploaded = if (backgroundResume == null) imageFiles.resolve(wireRequest, imagePlan) else emptySet()
                screenInput.inspectFileWire(wireRequest)
                ImageRequestPreflight.prepare(wireRequest, settings, imagePlan, cancelled::get, videoPlan, uploaded,
                    quoted = quotedStreams, direct = inline)
            } catch (failure: Exception) {
                checkCancelled()
                if (firstMedia) when {
                    failure is MediaFilesUnsupported -> throw UseFileReferences(if (failure.audio)
                        DiagnosticEvent.RESPONSES_AUDIO_FILES_UNSUPPORTED else DiagnosticEvent.RESPONSES_VIDEO_FILES_UNSUPPORTED)
                    failure is DirectSourceUnavailable || (failure is app.daiyu.android.media.ImageAttachmentException &&
                        failure.failure == app.daiyu.android.media.ImageAttachmentFailure.TOO_LARGE) ->
                        throw UseFileReferences(DiagnosticEvent.RESPONSES_MEDIA_LOCAL_FALLBACK)
                }
                throw failure
            }
            requestBytes.use {
                if (firstMedia && originals != null && originals.responseVideos.isNotEmpty())
                    originals.record(DiagnosticEvent.RESPONSES_VIDEO_REQUEST_READY)
                VoiceSearchRequestTrace.policy(settings.protocol, settings.requestOptions, wireRequest)
                var deliveryFailure: Exception? = null
                var voiceSearch: VoiceSearchRequestTrace? = null
                val eventBuffer = StreamEventBuffer({ event ->
                    checkCancelled()
                    try { sink(event) } catch (failure: Exception) { deliveryFailure = failure; throw failure }
                }, immediateReasoning = summaryRequest)
                var trace = ProviderRequestTrace()
                val deliver: (ModelEvent) -> Unit = { event ->
                    if (!cancelled.get()) direct?.observe(event)
                    trace.videoChat?.decoded(event)
                    voiceSearch?.received(event); eventBuffer.accept(event)
                }
                val deliverAcknowledged = acknowledgedSink?.let { target ->
                    { batch: ModelEventBatch ->
                        batch.events.forEach { trace.videoChat?.decoded(it); voiceSearch?.received(it) }
                        if (!cancelled.get()) batch.events.forEach { direct?.observe(it) }
                        try { target(batch) } catch (failure: Exception) { deliveryFailure = failure; throw failure }
                    }
                }
                var ownedConnection: ModelHttpConnection? = null
                var configuringRequest = false
                var transportStarted = false
                var post: VideoPostRequest? = null
                var completedPost = false
                try {
                    checkCancelled()
                    // The payload and all budgets/allowlists are final before asking the UI. Never
                    // acquire a connection merely to prepare an approval dialog. No default approval.
                    val approval = if (videoPlan != null) {
                        val provider = requireNotNull(videoPostApprovalProvider) {
                            "Original video requires fresh approval for each POST"
                        }
                        val request = VideoPostRequest(settings, videoPlan, checkNotNull(videoHistory),
                            historyIdentity, ++postNumber, requestBytes)
                        post = request
                        val wait = Job()
                        synchronized(postLock) {
                            checkCancelled()
                            pendingVideoPost = request
                            approvalWait = wait
                        }
                        try {
                            // ModelSession is deliberately blocking. This child can suspend while the
                            // parent UI obtains a permit; cancel() also cancels that suspension.
                            runBlocking(wait) { provider.approve(request) }
                        } finally {
                            synchronized(postLock) { if (approvalWait === wait) approvalWait = null }
                            wait.cancel()
                        }
                    } else null
                    val pendingPost = post
                    if (pendingPost != null) {
                        synchronized(postLock) {
                            checkCancelled()
                            check(pendingVideoPost === pendingPost) { "Video POST request expired" }
                        }
                        // Revalidate after the suspension; the host consume operation must also fence
                        // its current run/config/history before spending its one-shot permit.
                        // Neither that external operation nor the connection factory may hold the
                        // control lock: cancel must return even if either waits on DB/another gate.
                        videoPlan?.validate(settings, videoCapability, checkNotNull(videoHistory))
                        videoPlan?.validateRequest(settings, request, videoWireInput)
                        checkCancelled()
                        pendingPost.consume(approval)
                    }
                    checkCancelled()
                    transportStarted = true
                    trace = ProviderRequestTrace()
                    trace.observeVideo(sessionContext?.videoChatTrace)
                    configuringRequest = true
                    val authentication = authHeaders()
                    val conn = ModelHttpTransport.open(URL(finalUrl), connect, beforeConnect, settings.endpoint)
                    // Own the result before checking cancellation so a late factory return is always
                    // disconnected by finally, even when it must never be published or write a body.
                    ownedConnection = conn
                    synchronized(postLock) {
                        checkCancelled()
                        if (pendingPost != null) {
                            check(pendingVideoPost === pendingPost) { "Video POST request expired" }
                        }
                        connectionTrace = conn to trace
                        connection = conn
                    }
                    checkCancelled()
                    conn.requestMethod = "POST"; conn.doOutput = true; conn.instanceFollowRedirects = false
                    conn.connectTimeout = 20_000; conn.readTimeout = if (summaryRequest) 0 else 600_000
                    settings.customHeaders.applyTo(conn)
                    authentication.forEach { (name, value) -> conn.setRequestProperty(name, value) }
                    if (settings.oauth != null) app.daiyu.android.model.oauth.CodexRequestPolicy.routingHint(wireRequest)?.let {
                        conn.setRequestProperty("x-codex-routing-hint", it)
                    }
                    conn.setRequestProperty("Content-Type", "application/json"); conn.setRequestProperty("Accept", "text/event-stream")
                    sessionHeaders.forEach { (name, value) -> conn.setRequestProperty(name, value) }
                    checkCancelled()
                    configuringRequest = false
                    trace.lookupTrace = settings.requestOptions.lookupTrace?.also { it.wire(wireRequest) }
                    trace.redactRequest(wireRequest)
                    trace.inheritRedactions(conn.diagnosticRedactions)
                    requestRedactions = trace.diagnosticRedactions
                    trace.phase = ModelTransportPhase.SENDING
                    if (settings.requestOptions.voiceTextOnly || settings.requestOptions.nativeSearchEnabled(ProviderProtocol.RESPONSES, settings.model, settings.endpoint, tools)) voiceSearch = VoiceSearchRequestTrace(ProviderProtocol.RESPONSES, wireRequest)
                    trace.videoChat?.inspect(wireRequest)
                    trace.postBodyBytes = requestBytes.size
                    val firstPost = sessionContext?.textSendWire?.claim()
                    conn.send(requestBytes, cancelled::get)
                    checkCancelled()
                    val status = conn.responseCode {
                        screenInput.bodySent()
                        if (firstMedia && originals != null) {
                            if (originals.hasAudio) originals.record(DiagnosticEvent.RESPONSES_AUDIO_POSTED)
                            if (originals.responseVideos.isNotEmpty()) originals.record(DiagnosticEvent.RESPONSES_VIDEO_REFERENCED)
                        }
                        firstPost?.sent()
                        ChildModelPostObservation.sent()
                        trace.phase = ModelTransportPhase.WAITING_HEADERS
                        voiceSearch?.sent()
                    }
                    firstPost?.headers()
                    screenInput.response(status)
                    trace.headersReceived(status); trace.responseHeaders(conn)
                    checkCancelled()
                    if (status !in 200..299) {
                        retryAuthentication(status, authentication)
                        val rejection = ProviderHttpFailure.nativeInput(conn, status, cancelled::get, wireRequest,
                            if (firstMedia) originals else null, requestRedactions)
                        if (rejection.unsupportedMedia) throw UseFileReferences(DiagnosticEvent.RESPONSES_MEDIA_REJECTED)
                        val failure = rejection.exception
                        // A pre-stream POST rejection is the only eligible entry point. A capped-output
                        // follow-up is not the retained boundary, and a video POST is bound to exact history.
                        if (excludedReasoning.isEmpty() && outputLimit == null && videoPlan == null && !summaryRequest) {
                            excludedReasoning = ResponsesEncryptedReasoningRecovery.rejected(wireRequest, failure)
                        }
                        throw failure
                    }
                    if (conn.contentType?.substringBefore(';')?.trim()?.equals("text/event-stream", ignoreCase = true) != true) {
                        trace.streamStage = ModelStreamStage.HTTP_HEADERS
                        trace.streamIssue = ModelStreamIssue.CONTENT_TYPE
                        throw ModelRequestException(ModelFailure.PROTOCOL)
                    }
                    trace.phase = ModelTransportPhase.READING_STREAM
                    trace.reader(conn.inputStream).useProviderResponse { reader ->
                        resumeAllowed = backgroundResume != null
                        if (imageOutput != null && backgroundResume != null)
                            decoder = ResponsesStream.State(bufferDeltas = true, imageOutput = imageOutput)
                        val items = if (backgroundResume != null) decoder.readAcknowledged(reader, cancelled::get,
                            transcript::protocolItems, requireNotNull(deliverAcknowledged))
                        else try {
                            ResponsesStream.readBuffered(reader, cancelled::get, deliver, summaryRequest, imageOutput,
                                lookupSources = settings.requestOptions.lookupSources)
                        }
                        catch (limit: ResponsesStream.OutputLimitReached) {
                            eventBuffer.flush()
                            if (hostedImage) throw limit
                            continueAfterOutputLimit(limit)
                            null
                        }
                        if (items == null) { resumeAllowed = false; return@useProviderResponse }
                        trace.completionReceived()
                        voiceSearch?.completed()
                        checkCancelled()
                        acceptItems(items)
                        originals?.confirm()
                        if (videoPlan != null) sessionContext?.approvedVideoAccepted?.invoke()
                        completedPost = true
                        if (backgroundResume == null) deliver(ModelEvent.ProtocolOutput(transcript.protocolItems()))
                        resumeAllowed = false
                        checkCancelled()
                    }
                    checkCancelled()
                } catch (fallback: UseFileReferences) {
                    eventBuffer.discard()
                    throw fallback
                } catch (original: Exception) {
                    var failure = original
                    if (failure !== deliveryFailure && failure !is ModelDeliveryRejectedException && !cancelled.get()) {
                        try { eventBuffer.flush() } catch (delivery: Exception) {
                            failure = delivery
                        }
                    } else eventBuffer.discard()
                    if (failure === deliveryFailure) {
                        if (failure !is ModelDeliveryRejectedException) {
                            consumerFailure = true
                            resumeAllowed = false
                            retry.completed()
                        }
                        throw failure
                    }
                    checkCancelled()
                    if (!transportStarted) throw failure
                    val classified = providerTransportFailure(failure, configuringRequest, trace, ownedConnection, codex = settings.oauth != null)
                    trace.videoChat?.failure(classified)
                    if (classified !is ModelDeliveryRejectedException &&
                        (classified as? ModelRequestException)?.isHttpForbidden != true &&
                        (classified as? ModelRequestException)?.failure !in setOf(ModelFailure.NETWORK, ModelFailure.TIMEOUT, ModelFailure.SERVER, ModelFailure.RATE_LIMIT) &&
                        !((classified as? ModelRequestException)?.failure == ModelFailure.AUTHENTICATION && rejectedAuthorization != null)) resumeAllowed = false
                    throw classified
                } finally {
                    releaseFinishedRead()
                    trace.videoChat?.closed(cancelled.get() || Thread.currentThread().isInterrupted, deliveryFailure != null)
                    voiceSearch?.close(cancelled.get() || Thread.currentThread().isInterrupted)
                    if (completedPost && pending.isEmpty()) releaseFiles()
                    post?.invalidate()
                    synchronized(postLock) {
                        if (pendingVideoPost === post) pendingVideoPost = null
                        if (connection === ownedConnection) { connection = null; connectionTrace = null }
                    }
                    try { ownedConnection?.disconnect() } catch (_: Exception) {}
                }
            }
            checkCancelled()
            usable = true
        }
        override fun cancel() {
            cancelled.set(true)
            val (post, wait, current) = synchronized(postLock) {
                Triple(pendingVideoPost, approvalWait, connection)
            }
            // Revocation, coroutine cancellation handlers and transport cleanup run outside the
            // control lock too. This signals cancellation; it does not drain an in-flight worker.
            post?.invalidate()
            wait?.cancel()
            try { current?.disconnect() } catch (_: Exception) {}
            releaseFiles()
        }
    }
}


private const val OUTPUT_LIMIT_ROUNDS = 8

/** Joins text continued after the provider's output cap onto the reply item the user already sees. */
private class OutputLimitContinuation(limit: ResponsesStream.OutputLimitReached) {
    var rounds = 1
        private set
    private var targetId = limit.texts.last().first
    private var prefix = limit.texts.last().second
    private var sourceId: String? = null
    fun next(limit: ResponsesStream.OutputLimitReached): OutputLimitContinuation {
        val (id, text) = limit.texts.last()
        if (id == sourceId) prefix += text else { targetId = id; prefix = text }
        sourceId = null
        rounds++
        return this
    }
    fun map(event: ModelEvent): ModelEvent = when (event) {
        is ModelEvent.TextFinal -> if (claim(event.itemId)) ModelEvent.TextFinal(targetId, prefix + event.text) else event
        is ModelEvent.TextDelta -> if (claim(event.itemId)) ModelEvent.TextDelta(targetId, event.text) else event
        else -> event
    }
    private fun claim(id: String): Boolean {
        if (sourceId == null) sourceId = id
        return id == sourceId
    }
}
