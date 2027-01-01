package app.daiyu.android.model

import app.daiyu.android.domain.delegation.ChildModelPostObservation
import app.daiyu.android.domain.*
import app.daiyu.android.storage.ModelSettings
import app.daiyu.android.model.images.FrozenMessageImagePlan
import app.daiyu.android.model.sessiongateway.SessionGateway
import app.daiyu.android.model.sessiongateway.SessionGatewayContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.HttpsURLConnection

/** Anthropic Messages transport; selected through the frozen provider configuration. */
class MessagesModel internal constructor(
    private val settings: ModelSettings,
    private val maxTokens: Int,
    private val connect: ((URL) -> HttpsURLConnection)?,
    private val imageInputSupported: Boolean?,
    private val assistantInstructions: String? = null,
    private val sessionContext: SessionGatewayContext? = null,
    private val summaryRequest: Boolean = false,
    private val beforeConnect: () -> Unit = {},
) : ModelPort {
    internal constructor(settings: ModelSettings, maxTokens: Int, connect: (URL) -> HttpsURLConnection) :
        this(settings, maxTokens, connect, null)
    constructor(settings: ModelSettings, maxTokens: Int = MessagesRequest.DEFAULT_MAX_TOKENS) :
        this(settings, maxTokens, null, null)
    internal constructor(settings: ModelSettings, connect: (URL) -> HttpsURLConnection) : this(settings, MessagesRequest.DEFAULT_MAX_TOKENS, connect)
    internal constructor(snapshot: ProviderSnapshot, assistantInstructions: String? = null,
                         sessionContext: SessionGatewayContext? = null) : this(snapshot.asModelSettings(), MessagesRequest.DEFAULT_MAX_TOKENS,
        null, snapshot.imageInputSupported, assistantInstructions, sessionContext)

    override fun open(history: List<Message>): ModelSession = open(history, settings.enabledTools())
    override fun open(history: List<Message>, tools: Set<ReadOnlyTool>): ModelSession =
        open(history, MessagesRequest.definitions(tools))
    override fun open(history: List<Message>, definitions: List<ToolDefinition>): ModelSession =
        Session(settings, maxTokens, history, definitions.toList(), connect, imageInputSupported, null, assistantInstructions, sessionContext, summaryRequest, beforeConnect)
    override fun open(history: List<Message>, definitions: List<ToolDefinition>, images: ModelImagePlan): ModelSession =
        Session(settings, maxTokens, history, definitions.toList(), connect, imageInputSupported, images, assistantInstructions, sessionContext, summaryRequest, beforeConnect)

    private class Session(
        private val settings: ModelSettings,
        private val maxTokens: Int,
        history: List<Message>,
        private var tools: List<ToolDefinition>,
        private val connect: ((URL) -> HttpsURLConnection)?,
        private val capability: Boolean?,
        images: ModelImagePlan?,
        private val assistantInstructions: String?,
        private val sessionContext: SessionGatewayContext?,
        private val summaryRequest: Boolean,
        private val beforeConnect: () -> Unit,
    ) : RequestRetryModelSession {
        private val endpoint = MessagesRequest.endpoint(settings)
        private val imagePlan: FrozenMessageImagePlan?
        private val transcript: SessionTranscript
        init {
            val snapshot = FrozenMessageImagePlan.snapshot(history)
            imagePlan = ImageRequestPreflight.history(settings, ProviderProtocol.MESSAGES, capability, snapshot, images)
            transcript = SessionTranscript(MessagesRequest.history(snapshot, imagePlan, references = sessionContext?.messageReferences))
        }
        private val messages get() = transcript.sourceRows
        private val quotedStreams = sessionContext?.messageReferences?.restoredStreams(messages).orEmpty()
        private val showMessageReader = sessionContext?.messageReferences?.available == true
        private fun visibleTools(definitions: List<ToolDefinition>) = if (showMessageReader) definitions else
            definitions.filterNot { it.name == app.daiyu.android.references.MessageReferenceReader.NAME }
        init { tools = visibleTools(tools) }
        private val cancelled = AtomicBoolean(false)
        @Volatile private var connection: ModelHttpConnection? = null
        @Volatile private var connectionTrace: Pair<ModelHttpConnection, ProviderRequestTrace>? = null
        private var usable = true
        private var started = false
        private var pending = emptySet<String>()
        private var serverContinuation = false
        private var lastServerPause: String? = null

        init { MessagesRequest.body(settings.model, messages, tools, maxTokens,
            settings.requestOptions.nativeSearchEnabled(ProviderProtocol.MESSAGES, settings.model, settings.endpoint, tools), settings.endpoint) }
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
        override fun resume(sink: (ModelEvent) -> Unit) {
            retry.replay { nextRequest(it, sink) }
            while (serverContinuation) nextRequest(emptyList(), sink)
        }
        override fun disconnectTransport() {
            val current = connection
            connectionTrace?.takeIf { it.first === current }?.second?.localDisconnectRequested()
            try { current?.disconnect() } catch (_: Exception) {}
        }

        @Synchronized
        override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
            var supplied = outputs
            do {
                nextRequest(supplied, sink)
                supplied = emptyList()
            } while (serverContinuation)
        }

        private fun nextRequest(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
            checkCancelled()
            if (serverContinuation) settings.requestOptions.requireAutomaticContinuationAllowed()
            check(usable && (!started || pending.isNotEmpty() || serverContinuation)) { "Messages session cannot be replayed" }
            require(outputs.map { it.callId.value }.toSet() == pending && outputs.size == pending.size) {
                "Tool outputs must match all pending tool calls exactly once"
            }
            val savedPending = pending
            val savedPause = lastServerPause
            val savedContinuation = serverContinuation
            val savedStarted = started
            val savedTools = tools
            transcript.capture(retry, outputs) {
                pending = savedPending; lastServerPause = savedPause; serverContinuation = savedContinuation; started = savedStarted; usable = true; tools = savedTools
            }
            started = true
            // Retain the exact request boundary; only an explicitly enabled Runner may replay it.
            usable = false; serverContinuation = false
            if (outputs.isNotEmpty()) {
                val content = JSONArray()
                outputs.forEach { content.put(MessagesRequest.result(it.callId.value, it.output)) }
                val item = MessagesRequest.message("user", content)
                transcript.append(item)
            }
            val continuation = retry.continuation
            if (continuation.hasAcceptedOutput) {
                val additions = listOfNotNull(
                    ("assistant" to continuation.textPrefix).takeIf { continuation.textPrefix.isNotEmpty() },
                    "user" to continuation.instruction)
                additions.forEach { (role, text) ->
                    val row = MessagesRequest.message(role, JSONArray().put(JSONObject().put("type", "text").put("text", text)))
                    transcript.append(row)
                }
            }
            var request = MessagesRequest.withAssistantInstructions(
                settings.requestOptions.applyToDetachedRequest(MessagesRequest.body(settings.model, transcript.requestRows(), tools, maxTokens,
                    settings.requestOptions.nativeSearchEnabled(ProviderProtocol.MESSAGES, settings.model, settings.endpoint, tools), settings.endpoint), ProviderProtocol.MESSAGES,
                    settings.requestOptions.nativeSearchEnabled(ProviderProtocol.MESSAGES, settings.model, settings.endpoint, tools)),
                sessionContext?.assistantPrompt?.invoke() ?: assistantInstructions,
            )
            val screenInput = ScreenToolImageInput.prepare(request, messages, settings, capability,
                (imagePlan?.media.orEmpty() + quotedStreams).map { it.bytes.toInt() }, cancelled::get, sessionContext?.screenImageReader, outputs.map { it.callId.value }.toSet())
            request = TerminalToolResultProjection.request(screenInput.request, settings.protocol)
            ReasoningRequestPolicy.validate(request, ProviderProtocol.MESSAGES, if (summaryRequest) null else settings.reasoningOverride,
                if (summaryRequest) null else request.opt("model") as? String)
            settings.requestOptions.sessionGateway.requireExecutable()
            SessionGateway.applyAnthropic(request, sessionContext, settings.requestOptions.sessionGateway)
            val sessionHeaders = SessionGateway.headers(endpoint, sessionContext, settings.requestOptions.sessionGateway)
            request = DaiyuPromptCaching.apply(request, settings.requestOptions.promptCacheRetention)
            sessionContext?.mediaSend?.apply(settings, request)
            screenInput.inspectFileWire(request)
            val requestBytes = ImageRequestPreflight.prepare(request, settings, imagePlan, cancelled::get, quoted = quotedStreams)
            requestBytes.use {
                var deliveryFailure: Exception? = null
                val eventBuffer = StreamEventBuffer({ event ->
                    checkCancelled()
                    try { sink(event) } catch (failure: Exception) { deliveryFailure = failure; throw failure }
                }, immediateReasoning = summaryRequest)
                var ownedConnection: ModelHttpConnection? = null
                settings.requestOptions.lookupTrace?.wire(request)
                val trace = ProviderRequestTrace().also { it.redactRequest(request) }
                trace.observeVideo(sessionContext?.videoChatTrace)
                val deliver: (ModelEvent) -> Unit = { event ->
                    trace.videoChat?.decoded(event)
                    eventBuffer.accept(event)
                }
                val cacheTrace = PromptCacheRequestTrace(request, settings.requestOptions.promptCacheRetention, requestBytes.size)
                trace.promptCache = cacheTrace
                var cacheFailure: Throwable? = null
                var configuringRequest = true
                try {
                    checkCancelled()
                    val conn = ModelHttpTransport.open(URL(endpoint), connect, beforeConnect, settings.endpoint)
                    ownedConnection = conn; connectionTrace = conn to trace; connection = conn
                    checkCancelled()
                    conn.requestMethod = "POST"; conn.doOutput = true; conn.instanceFollowRedirects = false
                    conn.connectTimeout = 20_000; conn.readTimeout = if (summaryRequest) 0 else 600_000
                    setMessagesCredential(URI(endpoint), settings.apiKey, conn::setRequestProperty)
                    conn.setRequestProperty("anthropic-version", settings.requestOptions.anthropicVersion ?: "2023-06-01")
                    settings.customHeaders.applyTo(conn)
                    conn.setRequestProperty("Content-Type", "application/json")
                    conn.setRequestProperty("Accept", "text/event-stream")
                    sessionHeaders.forEach { (name, value) -> conn.setRequestProperty(name, value) }
                    configuringRequest = false
                    trace.phase = ModelTransportPhase.SENDING
                    trace.videoChat?.inspect(request)
                    trace.postBodyBytes = requestBytes.size
                    val firstPost = sessionContext?.textSendWire?.claim()
                    conn.send(requestBytes, cancelled::get)
                    checkCancelled()
                    val status = conn.responseCode {
                        screenInput.bodySent()
                        cacheTrace.sent()
                        firstPost?.sent()
                        ChildModelPostObservation.sent()
                        trace.phase = ModelTransportPhase.WAITING_HEADERS
                    }
                    firstPost?.headers()
                    cacheTrace.status(status)
                    screenInput.response(status)
                    trace.headersReceived(status); trace.responseHeaders(conn)
                    checkCancelled()
                    if (status !in 200..299) throw ProviderHttpFailure.from(conn, status, cancelled::get, request = request)
                    if (conn.contentType?.substringBefore(';')?.trim()?.equals("text/event-stream", ignoreCase = true) != true)
                        throw ModelRequestException(ModelFailure.PROTOCOL)
                    trace.phase = ModelTransportPhase.READING_STREAM
                    trace.reader(conn.inputStream).useProviderResponse { reader ->
                        val envelope = MessagesStream.readEnvelope(reader, cancelled::get, deliver,
                            if (settings.requestOptions.nativeSearchEnabled(ProviderProtocol.MESSAGES, settings.model, settings.endpoint, tools))
                                { reason: String -> serverContinuation = reason == "pause_turn" } else null, summaryRequest)
                        trace.completionReceived()
                        checkCancelled()
                        val raw = envelope.raw
                        if (serverContinuation) {
                            if (raw == lastServerPause) throw ModelRequestException(ModelFailure.INCOMPLETE)
                            lastServerPause = raw
                        } else lastServerPause = null
                        val item = RequestBodyMerge.wireCopy(envelope.item)
                        app.daiyu.android.model.images.FrozenMessageImagePlan.rejectRawImageNode(item)
                        val content = item.getJSONArray("content")
                        val calls = mutableSetOf<String>()
                        for (i in 0 until content.length()) {
                            val block = content.getJSONObject(i)
                            if (block.getString("type") == "tool_use") calls.add(block.getString("id"))
                        }
                        transcript.append(item, raw)
                        deliver(ModelEvent.ProtocolOutput(transcript.protocolItems()))
                        checkCancelled()
                        pending = calls
                    }
                    checkCancelled()
                } catch (original: Exception) {
                    cacheFailure = original
                    var failure = original
                    if (failure !== deliveryFailure && failure !is ModelDeliveryRejectedException && !cancelled.get()) {
                        try { eventBuffer.flush() } catch (delivery: Exception) {
                            failure = delivery
                        }
                    } else eventBuffer.discard()
                    // Caller failures retain identity even when the sink also cancels the session.
                    if (failure === deliveryFailure) {
                        if (failure is ModelDeliveryRejectedException) retry.failed(failure) else retry.completed()
                        throw failure
                    }
                    checkCancelled()
                    val classified = providerTransportFailure(failure, configuringRequest, trace, ownedConnection)
                    trace.videoChat?.failure(classified)
                    if (sessionContext?.mediaSend != null) retry.completed() else retry.failed(classified)
                    throw classified
                } finally {
                    trace.videoChat?.closed(cancelled.get() || Thread.currentThread().isInterrupted, deliveryFailure != null)
                    cacheTrace.close(cacheFailure)
                    // Do not read or expose provider error bodies. Close any already available error stream.
                    try { ownedConnection?.errorStream?.close() } catch (_: Exception) {}
                    try { ownedConnection?.disconnect() } catch (_: Exception) {} finally { connection = null; connectionTrace = null }
                }
            }
            checkCancelled()
            usable = true
            retry.completed()
        }

        override fun cancel() {
            cancelled.set(true)
            try { connection?.disconnect() } catch (_: Exception) { /* Best effort; cancellation stays primary. */ }
        }
    }
}
