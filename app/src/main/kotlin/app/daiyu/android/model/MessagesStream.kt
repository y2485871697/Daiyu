package app.daiyu.android.model

import app.daiyu.android.domain.*
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.BufferedReader

/** Blank-line framed SSE; tool input is confirmed only after a successful message_stop. */
internal object MessagesStream {
    private fun protocol(valid: Boolean) {
        if (!valid) throw ModelRequestException(ModelFailure.PROTOCOL)
    }
    private class Fragments {
        val text = StringBuilder()
        val json = StringBuilder()
        val signature = StringBuilder()
    }
    private class Block(val wire: JSONObject) {
        private var active: Fragments? = Fragments()
        val text get() = checkNotNull(active).text
        val json get() = checkNotNull(active).json
        val signature get() = checkNotNull(active).signature
        val stopped get() = active == null
        fun stop() { active = null }
    }
    class Envelope(val item: JSONObject, val raw: String)

    fun read(reader: BufferedReader, cancelled: () -> Boolean, sink: (ModelEvent) -> Unit): String =
        readWithStopReason(reader, cancelled, sink, null)

    fun readWithStopReason(reader: BufferedReader, cancelled: () -> Boolean, sink: (ModelEvent) -> Unit,
                           stopReason: ((String) -> Unit)?, summaryRequest: Boolean = false): String =
        readEnvelope(reader, cancelled, sink, stopReason, summaryRequest).raw

    fun readEnvelope(reader: BufferedReader, cancelled: () -> Boolean, sink: (ModelEvent) -> Unit,
                     stopReason: ((String) -> Unit)?, summaryRequest: Boolean): Envelope =
        StreamWorkingSet().use { decode(reader, cancelled, sink, stopReason, summaryRequest, it) }

    private fun decode(reader: BufferedReader, cancelled: () -> Boolean, sink: (ModelEvent) -> Unit,
                       stopReason: ((String) -> Unit)?, summaryRequest: Boolean, memory: StreamWorkingSet): Envelope {
        val trace = (reader as? ProviderRequestTrace.Reader)?.trace
        var deliveryFailure: Exception? = null
        fun deliver(event: ModelEvent) {
            if (cancelled()) throw InterruptedException()
            try { sink(event) } catch (failure: Exception) { deliveryFailure = failure; throw failure }
        }
        try {
            var id: String? = null
            val blocks = sortedMapOf<Int, Block>()
            val callIds = mutableSetOf<String>()
            var terminal = false
            var reason: String? = null
            var input: Long? = null
            var output: Long? = null
            var cached: Long? = null
            var creation: Long? = null
            var chars = 0L
            fun usage(value: JSONObject) {
                fun tokens(key: String, previous: Long?): Long? {
                    if (!value.has(key) || value.isNull(key)) return previous
                    return ProviderUsage.count(value, key, previous)
                }
                input = tokens("input_tokens", input)
                output = tokens("output_tokens", output)
                cached = tokens("cache_read_input_tokens", cached)
                creation = tokens("cache_creation_input_tokens", creation)
                trace?.promptCache?.usage(input, cached, creation, value.optJSONObject("cache_creation"))
            }
            SseReader.read(reader) frame@ { data ->
                if (cancelled()) throw InterruptedException()
                trace?.streamStage = ModelStreamStage.JSON_ENVELOPE
                val event = MessagesRequest.jsonObject(data)
                val type = event.getString("type")
                trace?.streamStage = when (type) {
                    "ping" -> null
                    "error" -> ModelStreamStage.ERROR
                    "message_start" -> ModelStreamStage.MESSAGE_START
                    "content_block_start" -> ModelStreamStage.BLOCK_START
                    "content_block_delta" -> ModelStreamStage.UNKNOWN_DELTA
                    "content_block_stop" -> ModelStreamStage.BLOCK_STOP
                    "message_delta" -> ModelStreamStage.MESSAGE_DELTA
                    "message_stop" -> ModelStreamStage.MESSAGE_STOP
                    else -> ModelStreamStage.UNKNOWN_EVENT
                }
                when (type) {
                    "ping" -> Unit
                    "error" -> {
                        val error = event.getJSONObject("error")
                        throw ProviderHttpFailure.event(error,
                            (reader as? ProviderRequestTrace.Reader)?.trace?.diagnosticRedactions.orEmpty(),
                            event.optString("request_id").takeIf(String::isNotBlank))
                    }
                    "message_start" -> {
                        protocol(id == null)
                        val message = event.getJSONObject("message")
                        protocol(message.getString("role") == "assistant")
                        val messageId = message.getString("id")
                        protocol(messageId.isNotBlank() && message.getJSONArray("content").length() == 0)
                        id = messageId
                        if (message.has("usage")) usage(message.getJSONObject("usage"))
                    }
                    "content_block_start" -> {
                        protocol(id != null && reason == null)
                        val index = event.getInt("index")
                        protocol(index == blocks.size && index < 1024 && blocks.values.all { it.stopped })
                        val wire = event.getJSONObject("content_block")
                        val block = Block(wire)
                        when (wire.getString("type")) {
                            "text" -> {
                                val text = wire.getString("text")
                                block.text.append(text)
                                chars += text.length
                                protocol(chars <= 2_000_000)
                                if (text.isNotEmpty()) deliver(ModelEvent.TextDelta("$id:$index", text))
                            }
                            "thinking" -> {
                                val text = wire.get("thinking") as? String ?: throw ModelRequestException(ModelFailure.PROTOCOL)
                                block.text.append(text)
                                if (wire.has("signature")) block.signature.append(wire.get("signature") as? String
                                    ?: throw ModelRequestException(ModelFailure.PROTOCOL))
                                chars += text.length + block.signature.length
                                protocol(chars <= 2_000_000)
                                if (text.isNotEmpty()) deliver(ModelEvent.ReasoningDelta("$id:$index", text))
                            }
                            "redacted_thinking" -> {
                                val opaque = wire.get("data") as? String ?: throw ModelRequestException(ModelFailure.PROTOCOL)
                                protocol(opaque.isNotBlank())
                                chars += opaque.length
                                protocol(chars <= 2_000_000)
                                // Opaque signed/redacted material is replay data, never public prose.
                            }
                            "tool_use" -> {
                                val callId = wire.getString("id")
                                protocol(callId.isNotBlank() && callIds.add(callId) && wire.getString("name").isNotBlank())
                                val initialInput = MessagesRequest.validateObject(wire.getJSONObject("input"),
                                    MessagesRequest.MAX_TOOL_INPUT_CONTAINER_DEPTH)
                                val arguments = initialInput.toString()
                                chars += arguments.length
                                protocol(chars <= 2_000_000)
                                val toolId = "$id:$index"
                                wire.optString("name").takeIf { it.isNotEmpty() }?.let {
                                    deliver(ModelEvent.OutputDelta("$toolId:name", it))
                                }
                                if (initialInput.length() > 0) deliver(ModelEvent.OutputDelta("$toolId:arguments", arguments))
                            }
                            else -> {
                                if (MessagesRequest.isServerToolUse(wire.optString("type")) && !wire.has("input"))
                                    wire.put("input", JSONObject())
                                MessagesRequest.validateServerBlock(wire, "assistant")
                                if (MessagesRequest.isServerToolUse(wire.optString("type")) &&
                                    wire.optString("name") in setOf("web_search", "deepseek_web_search"))
                                    deliver(ModelEvent.NativeSearch(wire.getString("id"), NativeSearchPhase.RUNNING))
                                chars += ProtocolJson.length(wire)
                                protocol(chars <= 2_000_000)
                            }
                        }
                        blocks[index] = block
                    }
                    "content_block_delta" -> {
                        protocol(id != null && reason == null)
                        val index = event.getInt("index")
                        val block = blocks[index] ?: throw ModelRequestException(ModelFailure.PROTOCOL)
                        protocol(!block.stopped)
                        val delta = event.getJSONObject("delta")
                        val deltaType = delta.getString("type")
                        trace?.streamStage = when (deltaType) {
                            "text_delta" -> ModelStreamStage.TEXT_DELTA
                            "thinking_delta" -> ModelStreamStage.THINKING_DELTA
                            "signature_delta" -> ModelStreamStage.SIGNATURE_DELTA
                            "input_json_delta" -> ModelStreamStage.INPUT_JSON_DELTA
                            "citations_delta" -> ModelStreamStage.CITATIONS_DELTA
                            else -> ModelStreamStage.UNKNOWN_DELTA
                        }
                        when (deltaType) {
                            "text_delta" -> {
                                protocol(block.wire.getString("type") == "text")
                                val text = delta.getString("text")
                                chars += text.length
                                protocol(chars <= 2_000_000)
                                block.text.append(text)
                                deliver(ModelEvent.TextDelta("$id:$index", text))
                            }
                            "citations_delta" -> {
                                protocol(block.wire.getString("type") == "text")
                                val citation = delta.getJSONObject("citation")
                                chars += ProtocolJson.length(citation)
                                protocol(chars <= 2_000_000)
                                val list = block.wire.optJSONArray("citations") ?: JSONArray().also { block.wire.put("citations", it) }
                                list.put(citation)
                                NativeSearchSources().claude(list)
                            }
                            "thinking_delta" -> {
                                protocol(block.wire.getString("type") == "thinking")
                                val text = delta.get("thinking") as? String ?: throw ModelRequestException(ModelFailure.PROTOCOL)
                                chars += text.length
                                protocol(chars <= 2_000_000)
                                block.text.append(text)
                                deliver(ModelEvent.ReasoningDelta("$id:$index", text))
                            }
                            "signature_delta" -> {
                                protocol(block.wire.getString("type") == "thinking")
                                val signature = delta.get("signature") as? String ?: throw ModelRequestException(ModelFailure.PROTOCOL)
                                chars += signature.length
                                protocol(chars <= 2_000_000)
                                block.signature.append(signature)
                            }
                            "input_json_delta" -> {
                                protocol(block.wire.getString("type") == "tool_use" || MessagesRequest.isServerToolUse(block.wire.getString("type")))
                                // Android getString coerces other JSON types; fragments must be strings.
                                val fragment = delta.get("partial_json") as? String
                                    ?: throw ModelRequestException(ModelFailure.PROTOCOL)
                                chars += fragment.length
                                protocol(chars <= 2_000_000)
                                block.json.append(fragment)
                                if (fragment.isNotEmpty()) deliver(ModelEvent.OutputDelta("$id:$index:arguments", fragment))
                            }
                            else -> throw ModelRequestException(ModelFailure.PROTOCOL)
                        }
                    }
                    "content_block_stop" -> {
                        protocol(id != null && reason == null)
                        val block = blocks[event.getInt("index")] ?: throw ModelRequestException(ModelFailure.PROTOCOL)
                        protocol(!block.stopped)
                        when (block.wire.getString("type")) {
                            "text" -> block.wire.put("text", block.text.toString())
                            // Relays that strip signatures still show the text; the unsigned block is never replayed.
                            "thinking" -> block.wire.put("thinking", block.text.toString()).put("signature", block.signature.toString())
                            else -> if ((block.wire.getString("type") == "tool_use" || MessagesRequest.isServerToolUse(block.wire.getString("type"))) && block.json.isNotEmpty())
                                block.wire.put("input", MessagesRequest.jsonObject(block.json.toString(), MessagesRequest.MAX_TOOL_INPUT_CONTAINER_DEPTH))
                        }
                        // Wire strings now own the finished block. Never retain its large
                        // delta builders until the end of the whole response.
                        block.stop()
                    }
                    "message_delta" -> {
                        protocol(id != null && blocks.values.all { it.stopped })
                        val delta = event.getJSONObject("delta")
                        if (delta.has("stop_reason") && !delta.isNull("stop_reason")) {
                            val nextReason = delta.get("stop_reason")
                            protocol(nextReason is String && nextReason.isNotBlank())
                            protocol(reason == null || reason == nextReason)
                            reason = nextReason as String
                        }
                        if (event.has("usage")) usage(event.getJSONObject("usage"))
                    }
                    "message_stop" -> {
                        trace?.promptCache?.messageStop(blocks.size, blocks.values.all { it.stopped }, id != null, reason)
                        // Some Messages-compatible servers omit message_delta's stop_reason.
                        // Only a closed, nonempty prose response can infer end_turn; a tool
                        // still needs explicit authorization and complete replayable input.
                        if (reason == null && id != null && blocks.values.all { it.stopped } &&
                            blocks.values.all { it.wire.getString("type") in setOf("text", "thinking", "redacted_thinking") } &&
                            blocks.values.any { it.wire.getString("type") == "text" && it.wire.getString("text").isNotBlank() }) reason = "end_turn"
                        trace?.streamIssue = when {
                            blocks.values.any { !it.stopped } -> ModelStreamIssue.UNCLOSED_BLOCK
                            reason == null -> ModelStreamIssue.MISSING_STOP_REASON
                            blocks.isEmpty() -> ModelStreamIssue.EMPTY_RESPONSE
                            else -> null
                        }
                        protocol(id != null && reason != null && blocks.isNotEmpty() && blocks.values.all { it.stopped })
                        if (summaryRequest && reason == "max_tokens" && blocks.values.all {
                            it.wire.getString("type") in setOf("text", "thinking", "redacted_thinking")
                        }) throw ModelRequestException(ModelFailure.INCOMPLETE, ModelRequestDiagnostic(confirmedOutputLimit = true))
                        if (reason !in setOf("end_turn", "tool_use", "stop_sequence") && !(reason == "pause_turn" && stopReason != null))
                            throw ModelRequestException(ModelFailure.INCOMPLETE)
                        val toolsMatch = (reason == "tool_use") == blocks.values.any { it.wire.getString("type") == "tool_use" }
                        if (!toolsMatch) trace?.streamIssue = ModelStreamIssue.TOOL_STOP_MISMATCH
                        protocol(toolsMatch)
                        terminal = true
                        return@frame false
                    }
                    else -> throw ModelRequestException(ModelFailure.PROTOCOL)
                }
                memory.update(chars)
                true
            }
            if (cancelled()) throw InterruptedException()
            if (!terminal) throw ModelRequestException(ModelFailure.INCOMPLETE, transportInterrupted = true)
            trace?.streamStage = ModelStreamStage.SAVED_ENVELOPE
            val content = JSONArray()
            blocks.values.filterNot { it.wire.optString("type") == "thinking" && it.wire.getString("signature").isBlank() }
                .forEach { content.put(it.wire) }
            // Validate the complete saved envelope (including unknown retained wire fields)
            // before confirming any tool; it must fit both history replay and the next POST.
            val item = MessagesRequest.message("assistant", content)
            val saved = ProtocolJson.encode(item)
            val confirmedUsage = ProviderUsage.messages(input, output, cached, creation)
            val sourceBlocks = blocks.values.filter { it.wire.optString("type") == "text" }
            val sources = NativeSearchSources()
            sourceBlocks.forEach { block -> block.wire.optJSONArray("citations")?.let(sources::claude) }
            blocks.values.filter { it.wire.optString("type") == "web_search_tool_result" }.forEach { block ->
                block.wire.optJSONArray("content")?.let { results ->
                    protocol(results.length() <= 128)
                    repeat(results.length()) {
                        val result = results.getJSONObject(it)
                        if (result.optString("type") == "web_search_result") sources.add(result.getString("url"), result.optString("title"))
                    }
                }
            }
            stopReason?.invoke(requireNotNull(reason))
            blocks.forEach { (index, block) ->
                when (block.wire.getString("type")) {
                    "text" -> {
                        val text = block.wire.getString("text")
                        deliver(ModelEvent.TextFinal("$id:$index", if (block === sourceBlocks.lastOrNull())
                            sources.display(text) else text))
                    }
                    "thinking" -> deliver(ModelEvent.ReasoningFinal("$id:$index", block.wire.getString("thinking")))
                    "tool_use" -> deliver(ModelEvent.ToolReady(ToolInvocation(ToolCallId(block.wire.getString("id")),
                        block.wire.getString("name"), block.wire.getJSONObject("input").toString())))
                }
            }
            blocks.values.filter { it.wire.optString("type") == "web_search_tool_result" }.forEach { block ->
                val result = block.wire.opt("content")
                val failed = result is JSONObject && result.optString("type") == "web_search_tool_result_error"
                deliver(ModelEvent.NativeSearch(block.wire.getString("tool_use_id"),
                    if (failed) NativeSearchPhase.FAILED else NativeSearchPhase.COMPLETED))
            }
            // Anthropic input_tokens excludes both cache categories; expose total input and cache reads.
            confirmedUsage?.let(::deliver)
            if (cancelled()) throw InterruptedException()
            return Envelope(item, saved)
        } catch (failure: JSONException) {
            if (failure === deliveryFailure) throw failure
            trace?.streamIssue = ModelStreamIssue.JSON_SHAPE
            throw ModelRequestException(ModelFailure.PROTOCOL)
        } catch (failure: IllegalArgumentException) {
            if (failure === deliveryFailure) throw failure
            trace?.streamIssue = ModelStreamIssue.JSON_VALUE
            throw ModelRequestException(ModelFailure.PROTOCOL)
        } catch (failure: ModelRequestException) {
            if (failure !== deliveryFailure && failure.failure == ModelFailure.PROTOCOL)
                trace?.let { if (it.streamIssue == null) it.streamIssue = ModelStreamIssue.VALIDATION }
            throw failure
        }
    }
}
