package app.daiyu.android.model

import app.daiyu.android.domain.delegation.ChildModelPostObservation
import app.daiyu.android.diagnostics.ModelStreamProgress.Outcome
import app.daiyu.android.diagnostics.ModelStreamProgress.Point
import app.daiyu.android.diagnostics.RuntimeDiagnostics
import app.daiyu.android.diagnostics.DiagnosticEvent
import app.daiyu.android.domain.*
import app.daiyu.android.storage.ModelSettings
import app.daiyu.android.model.images.FrozenMessageImagePlan
import app.daiyu.android.model.sessiongateway.SessionGateway
import app.daiyu.android.model.sessiongateway.SessionGatewayContext
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.HttpsURLConnection

/** Native Chat Completions and Gemini transports. ModelPort/Runner still own the run. Current-request retry is retained by the session. */
class NativeCompletionModel internal constructor(
    private val settings: ModelSettings,
    private val connect: ((URL) -> HttpsURLConnection)?,
    private val instructions: String? = null,
    private val sessionContext: SessionGatewayContext? = null,
    private val imageInputSupported: Boolean? = null,
    private val summaryRequest: Boolean = false,
    private val beforeConnect: () -> Unit = {},
) : ModelPort {
    internal constructor(snapshot: ProviderSnapshot, instructions: String? = null, sessionContext: SessionGatewayContext? = null) :
        this(snapshot.asModelSettings(), null, instructions, sessionContext,
            imageInputSupported = snapshot.imageInputSupported)

    override fun open(history: List<Message>): ModelSession = open(history, settings.enabledTools())
    override fun open(history: List<Message>, tools: Set<ReadOnlyTool>): ModelSession = open(history, NativeCompletionRequest.definitions(tools))
    override fun open(history: List<Message>, definitions: List<ToolDefinition>): ModelSession =
        Session(history, definitions.toList(), null)
    override fun open(history: List<Message>, definitions: List<ToolDefinition>, images: ModelImagePlan): ModelSession =
        Session(history, definitions.toList(), images)

    init { require(settings.protocol in setOf(ProviderProtocol.CHAT_COMPLETIONS, ProviderProtocol.GEMINI)) { "Unsupported native completion protocol" } }

    private class UseFileReferences : Exception()

    private inner class Session(
        history: List<Message>,
        private var tools: List<ToolDefinition>,
        images: ModelImagePlan?,
    ) : RequestRetryModelSession {
        private val endpoint = settings.also { it.validate() }.requestEndpoint()
        private val imagePlan: FrozenMessageImagePlan?
        private var direct: DirectMediaPlan?
        private var fallbackHistory: List<Message>?
        private var transcript: SessionTranscript
        init {
            val snapshot = FrozenMessageImagePlan.snapshot(history)
            imagePlan = ImageRequestPreflight.history(settings, settings.protocol, imageInputSupported, snapshot, images)
            direct = sessionContext?.directMedia?.forHistory(settings, snapshot)
            fallbackHistory = snapshot.takeIf { direct != null }
            transcript = initialRows(snapshot)
        }
        private fun initialRows(snapshot: List<Message>) = SessionTranscript(NativeCompletionRequest.history(settings.protocol,
            snapshot, images = imagePlan, references = sessionContext?.messageReferences, direct = direct))
        private val rows get() = transcript.sourceRows
        private var quotedStreams = sessionContext?.messageReferences?.restoredStreams(rows).orEmpty()
        private val showMessageReader = sessionContext?.messageReferences?.available == true
        private fun visibleTools(definitions: List<ToolDefinition>) = if (showMessageReader) definitions else
            definitions.filterNot { it.name == app.daiyu.android.references.MessageReferenceReader.NAME }
        init { tools = visibleTools(tools) }
        private val cancelled = AtomicBoolean(false)
        @Volatile private var connection: ModelHttpConnection? = null
        @Volatile private var connectionTrace: Pair<ModelHttpConnection, ProviderRequestTrace>? = null
        private val mediaFiles = GeminiMediaFiles(settings, connect, beforeConnect, cancelled::get) { connection = it }
        private var usable = true
        private var started = false
        private var pending = emptyMap<String, String>()
        init { NativeCompletionRequest.preflight(settings, rows, tools, sessionContext?.assistantPrompt?.invoke() ?: instructions) }
        private fun checkCancelled() { if (cancelled.get()) throw InterruptedException() }

        @Synchronized
        override fun updateToolDefinitions(definitions: List<ToolDefinition>) {
            tools = definitions.toList()
            tools = visibleTools(tools)
        }

        private val retry = app.daiyu.android.model.reconnect.ModelRequestRetry()
        override val canResume: Boolean get() = !cancelled.get() && retry.available
        override fun prepareContinuation(continuation: RequestContinuation) = retry.prepare(continuation)
        @Synchronized
        override fun resume(sink: (ModelEvent) -> Unit) = retry.replay { next(it, sink) }
        override fun disconnectTransport() {
            val current = connection
            connectionTrace?.takeIf { it.first === current }?.second?.localDisconnectRequested()
            try { current?.disconnect() } catch (_: Exception) {}
        }

        @Synchronized
        override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
            val firstMedia = !started && !retry.replaying && outputs.isEmpty() && direct != null
            try {
                sendRound(outputs, sink, firstMedia)
            } catch (_: UseFileReferences) {
                checkCancelled()
                // Only before connect, or an explicit unsupported input error on the first POST.
                // Never retry a timeout, interrupted response, or a tool round as a new request.
                if (Thread.currentThread().isInterrupted) throw InterruptedException()
                check(firstMedia)
                retry.completed()
                if (settings.protocol == ProviderProtocol.GEMINI) direct?.record(DiagnosticEvent.GEMINI_MEDIA_REFERENCE_ONLY)
                mediaFiles.closeAsync()
                direct?.useReferences()
                direct = null
                transcript = initialRows(checkNotNull(fallbackHistory))
                fallbackHistory = null
                quotedStreams = sessionContext?.messageReferences?.restoredStreams(rows).orEmpty()
                started = false
                usable = true
                sendRound(outputs, sink, false)
            } finally {
                if (started) fallbackHistory = null
                if (cancelled.get() || (!retry.available && (!usable || pending.isEmpty()))) mediaFiles.closeAsync()
            }
        }

        private fun sendRound(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit, firstMedia: Boolean) {
            checkCancelled()
            check(usable && (!started || pending.isNotEmpty())) { "Model session cannot be replayed" }
            require(outputs.size == pending.size && outputs.map { it.callId.value }.toSet() == pending.keys) {
                "Tool outputs must match all pending tool calls exactly once"
            }
            val savedPending = pending
            val savedStarted = started
            val savedTools = tools
            transcript.capture(retry, outputs) {
                pending = savedPending; started = savedStarted; usable = true; tools = savedTools
            }
            started = true; usable = false
            val resultRows = outputs.map { output ->
                NativeCompletionRequest.result(settings.protocol, output.callId.value, pending.getValue(output.callId.value), output.output)
            }
            NativeCompletionRequest.groupResults(settings.protocol, resultRows).forEach { row ->
                val length = ProtocolJson.length(row)
                require(length <= 1_000_000 || (settings.protocol == ProviderProtocol.CHAT_COMPLETIONS &&
                    ScreenToolImageInput.boundedNativeReceipt(rows, settings.protocol, row))) { "工具结果超过原生历史存储上限" }
                transcript.append(row, length = length)
            }
            val continuation = retry.continuation
            if (continuation.hasAcceptedOutput) {
                val additions = listOfNotNull(
                    ("assistant" to continuation.textPrefix).takeIf { continuation.textPrefix.isNotEmpty() },
                    "user" to continuation.instruction)
                additions.forEach { (role, text) ->
                    val row = if (settings.protocol == ProviderProtocol.GEMINI)
                        org.json.JSONObject().put("role", if (role == "assistant") "model" else role)
                            .put("parts", org.json.JSONArray().put(org.json.JSONObject().put("text", text)))
                    else org.json.JSONObject().put("role", role).put("content", text)
                    transcript.append(row)
                }
            }
            var request = settings.requestOptions.applyToDetachedRequest(NativeCompletionRequest.body(settings, rows, tools, sessionContext?.assistantPrompt?.invoke() ?: instructions), settings.protocol,
                settings.requestOptions.nativeSearchEnabled(settings.protocol, settings.model, settings.endpoint, tools))
            if (settings.protocol == ProviderProtocol.GEMINI) sessionContext?.outputImageRatio?.let { ratio ->
                val config = request.optJSONObject("generationConfig") ?: org.json.JSONObject().also { request.put("generationConfig", it) }
                val image = config.optJSONObject("imageConfig") ?: org.json.JSONObject().also { config.put("imageConfig", it) }
                image.put("aspectRatio", ratio)
                sessionContext.outputImageTier?.let { image.put("imageSize", it) }
            }
            request.remove("daiyu_image_config")
            request.remove("daiyu_media_reasoning")
            val screenInput = ScreenToolImageInput.prepare(request, rows, settings, imageInputSupported,
                (imagePlan?.media.orEmpty() + quotedStreams).map { it.bytes.toInt() }, cancelled::get, sessionContext?.screenImageReader, outputs.map { it.callId.value }.toSet())
            request = TerminalToolResultProjection.request(screenInput.request, settings.protocol)
            if (settings.protocol == ProviderProtocol.CHAT_COMPLETIONS) require(request.opt("model") == settings.model) { "自定义请求体不能替换所选模型" }
            settings.requestOptions.sessionGateway.requireExecutable()
            // Existing session gateway field rules are OpenAI-specific; Gemini uses only owned session headers.
            if (settings.protocol == ProviderProtocol.CHAT_COMPLETIONS)
                SessionGateway.applyResponses(request, endpoint, settings.requestOptions.sessionGateway, sessionContext)
            else require(!settings.requestOptions.sessionGateway.matches(settings.model, endpoint)) { "Gemini 不支持 OpenAI 会话网关请求字段" }
            ReasoningRequestPolicy.validate(request, settings.protocol, if (summaryRequest) null else settings.reasoningOverride,
                if (summaryRequest) null else if (settings.protocol == ProviderProtocol.GEMINI) settings.model else request.opt("model") as? String)
            val headers = SessionGateway.headers(endpoint, sessionContext, settings.requestOptions.sessionGateway)
            sessionContext?.mediaSend?.apply(settings, request)
            val bytes = try {
                val originals = direct
                val inline = originals?.inlineMedia.orEmpty()
                if (originals != null && originals.hostedMedia.isNotEmpty()) {
                    require(settings.protocol == ProviderProtocol.GEMINI)
                    ImageRequestPreflight.prepare(request, settings, imagePlan, cancelled::get,
                        quoted = quotedStreams, direct = inline).use { }
                    mediaFiles.resolve(request, originals)
                }
                screenInput.inspectFileWire(request)
                ImageRequestPreflight.prepare(request, settings, imagePlan, cancelled::get,
                    quoted = quotedStreams, direct = inline)
            } catch (failure: Exception) {
                checkCancelled()
                if (firstMedia && !Thread.currentThread().isInterrupted && (failure is MediaFilesUnsupported || failure is DirectSourceUnavailable ||
                    failure is app.daiyu.android.media.ImageAttachmentException &&
                    failure.failure == app.daiyu.android.media.ImageAttachmentFailure.TOO_LARGE)) throw UseFileReferences()
                throw failure
            }
            bytes.use {
                VoiceSearchRequestTrace.policy(settings.protocol, settings.requestOptions, request)
                var deliveryFailure: Exception? = null
                var voiceSearch: VoiceSearchRequestTrace? = null
                val progress = RuntimeDiagnostics.beginNativeModelStream()
                var requestCompleted = false
                val eventBuffer = StreamEventBuffer({ event ->
                    checkCancelled()
                    try { sink(event) } catch (failure: Exception) { deliveryFailure = failure; throw failure }
                    if (event is ModelEvent.TextDelta) progress?.mark(Point.FIRST_TEXT_DELIVERED)
                }, immediateReasoning = summaryRequest)
                val trace = ProviderRequestTrace(progress = progress).also { it.redactRequest(request) }
                trace.observeVideo(sessionContext?.videoChatTrace)
                val deliver: (ModelEvent) -> Unit = { event ->
                    if (!cancelled.get()) direct?.observe(event)
                    trace.videoChat?.decoded(event)
                    if (progress != null) when (event) {
                        is ModelEvent.ReasoningDelta -> {
                            progress.mark(Point.FIRST_REASONING)
                            progress.mark(Point.LAST_REASONING)
                        }
                        is ModelEvent.TextDelta -> progress.mark(Point.FIRST_TEXT_DECODED)
                        else -> Unit
                    }
                    voiceSearch?.received(event)
                    eventBuffer.accept(event)
                }
                var owned: ModelHttpConnection? = null
                settings.requestOptions.lookupTrace?.wire(request)
                var configuringRequest = true
                try {
                    checkCancelled()
                    val conn = ModelHttpTransport.open(URL(endpoint), connect, beforeConnect, settings.endpoint); owned = conn; connectionTrace = conn to trace; connection = conn
                    checkCancelled()
                    conn.requestMethod = "POST"; conn.doOutput = true; conn.instanceFollowRedirects = false
                    conn.connectTimeout = 20_000; conn.readTimeout = if (summaryRequest) 0 else 600_000
                    conn.setRequestProperty(if (settings.protocol == ProviderProtocol.GEMINI) "x-goog-api-key" else "Authorization",
                        if (settings.protocol == ProviderProtocol.GEMINI) settings.apiKey else "Bearer ${settings.apiKey}")
                    settings.customHeaders.applyTo(conn)
                    conn.setRequestProperty("Content-Type", "application/json")
                    conn.setRequestProperty("Accept", "text/event-stream")
                    headers.forEach { (name, value) -> conn.setRequestProperty(name, value) }
                    configuringRequest = false
                    trace.phase = ModelTransportPhase.SENDING
                    if (settings.requestOptions.voiceTextOnly || settings.requestOptions.nativeSearchEnabled(settings.protocol, settings.model, settings.endpoint, tools)) voiceSearch = VoiceSearchRequestTrace(settings.protocol, request)
                    trace.videoChat?.inspect(request)
                    trace.postBodyBytes = bytes.size
                    val firstPost = sessionContext?.textSendWire?.claim()
                    conn.send(bytes, cancelled::get)
                    checkCancelled()
                    val status = conn.responseCode {
                        screenInput.bodySent()
                        firstPost?.sent()
                        ChildModelPostObservation.sent()
                        trace.phase = ModelTransportPhase.WAITING_HEADERS
                        progress?.mark(Point.SENT)
                        voiceSearch?.sent()
                    }
                    firstPost?.headers()
                    progress?.mark(Point.HEADERS)
                    screenInput.response(status)
                    trace.headersReceived(status); trace.responseHeaders(conn)
                    checkCancelled()
                    if (status !in 200..299) {
                        val rejection = ProviderHttpFailure.nativeInput(conn, status, cancelled::get, request,
                            if (firstMedia) direct else null)
                        if (rejection.unsupportedMedia) throw UseFileReferences()
                        throw rejection.exception
                    }
                    if (conn.contentType?.substringBefore(';')?.trim()?.equals("text/event-stream", true) != true)
                        throw ModelRequestException(ModelFailure.PROTOCOL)
                    trace.phase = ModelTransportPhase.READING_STREAM
                    trace.reader(conn.inputStream).useProviderResponse { reader ->
                        val row = NativeCompletionStream.read(settings.protocol, reader, cancelled::get, deliver,
                            if (settings.requestOptions.nativeSearchEnabled(settings.protocol, settings.model, settings.endpoint, tools)) NativeSearchPolicy.family(endpoint) else null, summaryRequest)
                        trace.completionReceived()
                        progress?.mark(Point.TERMINAL)
                        voiceSearch?.completed()
                        checkCancelled()
                        app.daiyu.android.model.images.FrozenMessageImagePlan.rejectRawImageNode(row)
                        val calls = NativeCompletionRequest.calls(settings.protocol, row)
                        transcript.append(row)
                        deliver(ModelEvent.ProtocolOutput(transcript.protocolItems()))
                        checkCancelled(); pending = calls
                    }
                    checkCancelled()
                    direct?.confirm()
                    requestCompleted = true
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
                        if (failure is ModelDeliveryRejectedException) retry.failed(failure) else retry.completed()
                        throw failure
                    }
                    checkCancelled()
                    val classified = providerTransportFailure(failure, configuringRequest, trace, owned)
                    trace.videoChat?.failure(classified)
                    if (sessionContext?.mediaSend != null) retry.completed() else retry.failed(classified)
                    throw classified
                } finally {
                    trace.videoChat?.closed(cancelled.get() || Thread.currentThread().isInterrupted, deliveryFailure != null)
                    progress?.end(when {
                        requestCompleted -> Outcome.COMPLETED
                        cancelled.get() || Thread.currentThread().isInterrupted -> Outcome.INTERRUPTED
                        else -> Outcome.FAILED
                    })
                    voiceSearch?.close(cancelled.get() || Thread.currentThread().isInterrupted)
                    try { owned?.errorStream?.close() } catch (_: Exception) {}
                    try { owned?.disconnect() } catch (_: Exception) {} finally { connection = null; connectionTrace = null }
                }
            }
            checkCancelled(); usable = true; retry.completed()
        }
        // Deliberately not synchronized: disconnect must interrupt a next() holding the session monitor.
        override fun cancel() {
            cancelled.set(true)
            mediaFiles.closeAsync()
            try { connection?.disconnect() } catch (_: Exception) {}
        }
    }
}
