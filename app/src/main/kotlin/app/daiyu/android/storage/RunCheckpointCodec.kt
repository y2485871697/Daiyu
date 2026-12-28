package app.daiyu.android.storage

import app.daiyu.android.context.ArchiveCodec
import app.daiyu.android.context.Utf8Payload
import app.daiyu.android.domain.*
import app.daiyu.android.domain.runtime.*
import app.daiyu.android.domain.question.ASK_USER_TOOL_NAME
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

/** Local runtime data only; never part of model protocol or a portable backup. */
internal object RunCheckpointCodec {
    internal const val MAX_BYTES = 64 * 1024 * 1024
    internal const val RECOVERY_RESERVE = 4096
    internal fun checkEncodedSize(bytes: Long, running: Boolean) {
        require(bytes <= MAX_BYTES - if (running) RECOVERY_RESERVE else 0)
    }
    fun encode(value: RunCheckpoint, writer: CheckpointJsonWriter? = null,
        historyReceipts: ScreenHistoryReceiptReuse? = null): String =
        buildRoot(value, historyReceipts).let { root -> writer?.write(root) ?: root.toString() }.also {
            checkEncodedSize(Utf8Payload.byteCount(it, Long.MAX_VALUE), value.message.status == RunStatus.RUNNING)
        }

    fun encodeUtf8(value: RunCheckpoint, writer: CheckpointJsonWriter,
        recoverySourceOwner: String? = null, historyReceipts: ScreenHistoryReceiptReuse? = null,
        projection: ProjectedHistoryPrefix.Plan? = null): ByteArray {
        val root = buildRoot(value, historyReceipts, projection)
        if (recoverySourceOwner != null) root.put("recovery_source_owner", recoverySourceOwner)
        val limit = MAX_BYTES - if (value.message.status == RunStatus.RUNNING) RECOVERY_RESERVE else 0
        return writer.writeCheckpointUtf8(root, limit, running = value.message.status == RunStatus.RUNNING, projection = projection)
    }

    internal fun stageRunning(value: RunCheckpoint, writer: CheckpointJsonWriter,
        historyReceipts: ScreenHistoryReceiptReuse, projection: ProjectedHistoryPrefix.Plan?): CheckpointPayload {
        require(value.message.status == RunStatus.RUNNING && value.phase != ExecutionPhase.TERMINAL && value.revision > 1)
        return writer.stageRunning(buildRoot(value, historyReceipts, projection), MAX_BYTES - RECOVERY_RESERVE, projection)
    }

    internal fun stageAppend(value: RunCheckpoint, writer: CheckpointJsonWriter,
        previous: ByteArray, historyReceipts: ScreenHistoryReceiptReuse): CheckpointPayload {
        require(value.message.status == RunStatus.RUNNING && value.phase != ExecutionPhase.TERMINAL)
        return writer.stageAppend(buildRoot(value, historyReceipts), MAX_BYTES - RECOVERY_RESERVE, previous)
    }

    internal class InitialLink(val key: String, val data: ByteArray, val hot: ByteArray,
        val seal: TerminalHistorySeal.Index?)

    // Build and validate the frozen checkpoint exactly once. Replace the array in
    // its original field position before packing, so the hot scan never sees rows.
    internal fun initialLinked(value: RunCheckpoint, writer: CheckpointJsonWriter, window: IntRange,
        keyFor: (ByteArray) -> String): InitialLink? {
        val root = buildRoot(value, null)
        val recorder = TerminalHistorySeal.Recorder()
        val rows = root.getJSONArray("history")
        val data = writer.writeFrameUtf8(rows, window, recorder) ?: return null
        val key = keyFor(data)
        val hot = encodeLink(root, writer, key, data.size) ?: return null
        return InitialLink(key, data, hot, recorder.finish(rows))
    }

    internal fun terminalSeal(value: RunCheckpoint, index: TerminalHistorySeal.Index,
        size: Int, writer: CheckpointJsonWriter, receipts: ScreenHistoryReceiptReuse): TerminalHistorySeal? {
        require(value.phase == ExecutionPhase.TERMINAL && value.context == null)
        return index.prepare(buildRoot(value.copy(history = emptyList()), receipts), size, writer)
    }

    internal fun linked(value: RunCheckpoint, writer: CheckpointJsonWriter, frame: RunningHistoryFrame): ByteArray? =
        encodeLink(buildRoot(value.copy(history = emptyList()), null), writer, frame.key, frame.size)

    private fun encodeLink(root: JSONObject, writer: CheckpointJsonWriter, key: String, size: Int): ByteArray? {
        val limit = MAX_BYTES - RECOVERY_RESERVE - size
        root.put("history", key)
        return try { writer.writeLinkedUtf8(root, limit) }
        catch (_: CheckpointJsonWriter.ByteLimitExceeded) { null } // ordinary full-size checks still apply
    }

    private fun buildRoot(value: RunCheckpoint, historyReceipts: ScreenHistoryReceiptReuse?,
        projection: ProjectedHistoryPrefix.Plan? = null): JSONObject {
        validate(value)
        check(MAX_BYTES.toLong() <= ArchiveCodec.MAX_ARCHIVE_BYTES)
        fun messages(rows: List<Message>) = ArchiveCodec.checkpointArray(rows, historyReceipts)
        fun projectedHistory(rows: List<Message>): JSONArray {
            require(rows.size <= ArchiveCodec.MAX_MESSAGES)
            fun encodeRow(row: Message): JSONObject {
                val item = messages(listOf(row)).getJSONObject(0)
                if (row.reportedReasoning.isNotEmpty()) {
                    validateReportedReasoning(row)
                    item.put("reported_reasoning", JSONArray().apply { row.reportedReasoning.forEach {
                        put(ReportedReasoningCodec.encode(it))
                    } })
                }
                return item
            }
            return JSONArray().apply {
                if (projection != null) projection.populate(value, this, ::encodeRow)
                else rows.forEach { put(encodeRow(it)) }
            }
        }
        // v12 is specifically the no-window logical archive tail. Do not invent
        // a meter, infer provenance from duplicate IDs or relax physical decoding.
        val version = if (value.logicalTail) 12 else if (value.context?.meter != null) 11 else if (value.context?.capacity != null) 10 else if (value.context != null) 9 else if (value.usage.any { it.snapshot.cacheCreationTokens != null }) 8 else if (value.transport == null) 6 else 7
        return JSONObject().put("version", version).put("message", messages(listOf(value.message)))
            // Runtime context is a logical projection: several segments may share one physical message ID.
            .put("history", if (value.usesProjectedHistory) projectedHistory(value.history)
                else projection?.physicalArray(value, ::messages) ?: messages(value.history))
            .put("phase", value.phase.name)
            .put("tools", JSONArray().apply { value.tools.forEach { record -> put(JSONObject()
                .put("id", record.invocation.id.value).put("name", record.invocation.name)
                .put("arguments", record.invocation.arguments).put("disposition", record.disposition.name)
                .put("result", record.result ?: JSONObject.NULL)) } })
            .put("outputs", JSONArray().apply { value.outputs.forEach { put(JSONObject()
                .put("id", it.callId.value).put("output", it.output)) } })
            .put("supplements", messages(value.supplements)).put("round", value.round)
            .put("request_unconfirmed", value.requestUnconfirmed).put("message_reconciled", value.messageReconciled)
            .put("owner", value.owner).put("revision", value.revision)
            .put("request", value.request?.let(::encodeRequest) ?: JSONObject.NULL)
            .apply { value.context?.let { context -> put("context", JSONObject()
                .put("input", context.input?.let(::encodeInput) ?: JSONObject.NULL)
                .put("calibration", context.calibration?.let(::encodeInput) ?: JSONObject.NULL)
                .put("pressure", context.pressure?.let(::encodeRequest) ?: JSONObject.NULL)
                .put("summaries", JSONArray().apply { context.summaries.forEach { put(encodeRequest(it)) } })
                .put("compactions", context.compactions).apply { context.meter?.let { put("meter", encodeMeter(it)) } }.apply { context.capacity?.let { capacity ->
                    put("capacity", JSONObject().put("id", capacity.id).put("created", capacity.created)
                        .put("estimated", capacity.estimatedTokens).put("window", capacity.windowTokens)
                        .put("budget", capacity.budgetTokens).put("segment", capacity.segment))
                } }) } }
            .apply { value.transport?.let { put("transport", JSONObject().put("response_id", it.responseId)
                .put("sequence", it.sequence).put("decoder_state", it.decoderState)) } }
            .put("usage_requests", JSONArray().apply { value.usageRequests.forEach { put(encodeRequest(it)) } })
            .put("usage", JSONArray().apply { value.usage.forEach { record -> put(JSONObject()
                .put("request", encodeRequest(record.request)).put("source", record.source.name)
                .put("input_tokens", record.snapshot.inputTokens ?: JSONObject.NULL)
                .put("output_tokens", record.snapshot.outputTokens ?: JSONObject.NULL)
                .put("cached_tokens", record.snapshot.cachedTokens ?: JSONObject.NULL)
                .apply { if (version >= 8) put("cache_creation_tokens", record.snapshot.cacheCreationTokens ?: JSONObject.NULL) }) } })
            .put("pending", value.pending?.let { JSONObject().put("call_id", it.callId.value) }
                ?: JSONObject.NULL)
    }
    internal data class Decoded(val checkpoint: RunCheckpoint, val recoverySourceOwner: String?)

    fun decode(text: String): RunCheckpoint = decodeWithRecovery(text).checkpoint

    internal fun decodeWithRecovery(text: String,
        resolveHistory: ((String, Boolean, Int) -> RunningHistoryFrame.Decoded)? = null): Decoded {
        val bytes = Utf8Payload.byteCount(text, Long.MAX_VALUE)
        require(bytes <= MAX_BYTES)
        return decodeWithRecovery(parseText(text), bytes.toInt(), resolveHistory)
    }

    internal fun parseText(text: String): JSONObject {
        val parser = JSONTokener(text)
        val parsed = parser.nextValue()
        require(parsed is JSONObject && parser.nextClean() == '\u0000')
        return parsed
    }

    // The query owns the strict UTF-8 reader. Close the token reader before
    // resolving any linked rows; a parser failure must not trigger a second read.
    internal fun parseStorage(source: java.io.Reader): JSONObject = parseStorage(source, null)

    internal fun parseStorage(source: java.io.Reader, borrowFrom: Message?): JSONObject {
        val tokens = HistoryStringReader(source, HistoryStringReader.Scratch(checkpoint = CheckpointReadStrings(borrowFrom)))
        return JsonReader(tokens).use { reader ->
            reader.strictness = Strictness.STRICT
            val parsed = app.daiyu.android.context.readJsonValue(reader, 0, Int.MAX_VALUE,
                tokens::restore, preserveInt = true)
            require(parsed is JSONObject && reader.peek() == JsonToken.END_DOCUMENT)
            tokens.finish()
            parsed
        }
    }

    internal fun decodeWithRecovery(parsed: JSONObject, bytes: Int,
        resolveHistory: ((String, Boolean, Int) -> RunningHistoryFrame.Decoded)? = null): Decoded {
        require(bytes in 1..MAX_BYTES)
        val value = CheckpointStringPool.unpack(parsed, MAX_BYTES)
        val version = integer(value, "version")
        require(version in 1L..12L)
        val link = value.opt("history")
        val linkedRows = if (link is String) {
            require((version == 6L || version == 7L || version == 8L || version == 12L) &&
                string(value, "phase") != ExecutionPhase.TERMINAL.name && !value.has("recovery_source_owner"))
            val frame = requireNotNull(resolveHistory)(link, version == 12L, MAX_BYTES - RECOVERY_RESERVE - bytes)
            // Account for the expanded array, not its reference or on-disk spelling.
            // The two brackets are already counted in the empty placeholder.
            value.put("history", JSONArray())
            CheckpointJsonWriter(retainUtf8Fragments = false).measureUtf8(value,
                MAX_BYTES - RECOVERY_RESERVE - (frame.canonicalBytes - 2))
            frame.rows
        } else null
        val keys = arrayOf("version", "message", "history", "phase", "tools", "outputs", "supplements", "round",
            "request_unconfirmed", "message_reconciled", "owner", "revision")
        val recoveryOwner = if (value.has("recovery_source_owner")) string(value, "recovery_source_owner") else null
        if (recoveryOwner != null) require(recoveryOwner.isNotBlank() && recoveryOwner.length <= 200 &&
            string(value, "phase") == "TERMINAL" && boolean(value, "message_reconciled") &&
            integer(value, "revision") >= 2 && value.isNull("pending") &&
            string(value, "owner").startsWith("recovery-") && string(value, "owner") != recoveryOwner)
        fields(value, *((when (version) { 1L -> keys; 2L -> keys + "pending"; 3L -> keys + arrayOf("pending", "request");
            4L, 5L -> keys + arrayOf("pending", "request", "usage")
            6L -> keys + arrayOf("pending", "request", "usage", "usage_requests")
            7L -> keys + arrayOf("pending", "request", "usage", "usage_requests", "transport")
            else -> keys + arrayOf("pending", "request", "usage", "usage_requests") +
                (if (version in 9L..11L) arrayOf("context") else emptyArray()) +
                (if (value.has("transport")) arrayOf("transport") else emptyArray()) }) +
            if (recoveryOwner == null) emptyArray() else arrayOf("recovery_source_owner")))
        val context = if (version !in 9L..11L) null else {
            val row = value.getJSONObject("context")
            fields(row, *(arrayOf("input", "calibration", "pressure", "summaries", "compactions") +
                (if (row.has("capacity")) arrayOf("capacity") else emptyArray()) +
                (if (version >= 11) arrayOf("meter") else emptyArray())))
            // A shard, retry and merge are separate admissions, not completed compactions.
            // The whole wire image is already byte-bounded, including linked history.
            val summaries = row.getJSONArray("summaries")
            val completed = integer(row, "compactions").also { require(it in 0L..summaries.length().toLong()) }
            RunContextCheckpoint(if (row.isNull("input")) null else decodeInput(row.getJSONObject("input")),
                if (row.isNull("calibration")) null else decodeInput(row.getJSONObject("calibration")),
                if (row.isNull("pressure")) null else decodeRequest(row.get("pressure")),
                (0 until summaries.length()).map { decodeRequest(summaries.get(it)) },
                completed.toInt(),
                if (!row.has("capacity")) null else row.getJSONObject("capacity").let { capacity ->
                    fields(capacity, "id", "created", "estimated", "window", "budget", "segment")
                    ContextCapacityCheckpoint(string(capacity, "id"), integer(capacity, "created"),
                        integer(capacity, "estimated"), integer(capacity, "window"), integer(capacity, "budget"),
                        integer(capacity, "segment").also { require(it in 0L..50000L) }.toInt())
                }, if (version >= 11) decodeMeter(row.getJSONObject("meter")) else null)
        }
        val transport = if (version < 7L || !value.has("transport") || value.isNull("transport")) null else {
            val row = value.getJSONObject("transport")
            fields(row, "response_id", "sequence", "decoder_state")
            TransportCheckpoint(string(row, "response_id"), integer(row, "sequence"), string(row, "decoder_state"))
        }
        val pending = if (version == 1L || value.isNull("pending")) null else {
            val p = value.get("pending"); require(p is JSONObject)
            fields(p, "call_id")
            PendingToolCheckpoint(ToolCallId(string(p, "call_id")))
        }
        val request = if (version < 3L || value.isNull("request")) null else decodeRequest(value.get("request"))
        val usageRequests = if (version < 6L) emptyList() else {
            val rows = value.getJSONArray("usage_requests"); require(rows.length() <= 10_000)
            (0 until rows.length()).map { decodeRequest(rows.get(it)) }
        }
        val usage = if (version < 4L) emptyList() else {
            val rows = value.getJSONArray("usage"); require(rows.length() <= 10_000)
            (0 until rows.length()).map { i ->
                val row = rows.getJSONObject(i)
                val usageKeys = arrayOf("request", "input_tokens", "output_tokens", "cached_tokens")
                fields(row, *((if (version < 5L) usageKeys else usageKeys + "source") +
                    if (version >= 8L) arrayOf("cache_creation_tokens") else emptyArray()))
                RequestUsageCheckpoint(decodeRequest(row.get("request")), ModelEvent.Usage(
                    nullableInteger(row, "input_tokens"), nullableInteger(row, "output_tokens"),
                    nullableInteger(row, "cached_tokens"), if (version >= 8L) nullableInteger(row, "cache_creation_tokens") else null),
                    if (version < 5L) UsageRequestSource.MAIN else UsageRequestSource.valueOf(string(row, "source")))
            }
        }
        // A decoder owns one scratch writer. Each array still starts its own size check,
        // including projected rows whose source IDs may legitimately repeat.
        val measure = CheckpointJsonWriter(retainUtf8Fragments = false)
        fun messages(key: String) = ArchiveCodec.decodeCheckpointArray(value.getJSONArray(key), measure)
        fun projectedHistory(): List<Message> {
            val rows = value.getJSONArray("history")
            require(rows.length() <= ArchiveCodec.MAX_MESSAGES)
            return (0 until rows.length()).map { index -> projectedRow(rows.getJSONObject(index), measure) }
        }
        val message = messages("message").single()
        val tools = value.getJSONArray("tools")
        if (recoveryOwner != null) require((0 until tools.length()).none {
            tools.getJSONObject(it).optString("disposition") == ToolDisposition.IN_FLIGHT.name })
        val outputs = value.getJSONArray("outputs")
        require(tools.length() <= 10_000 && outputs.length() <= 10_000)
        val round = integer(value, "round"); require(round in 0..Int.MAX_VALUE.toLong())
        return Decoded(RunCheckpoint(message, linkedRows ?: if (context != null || version == 12L) projectedHistory() else messages("history"), ExecutionPhase.valueOf(string(value, "phase")),
            (0 until tools.length()).map { i -> val t = tools.getJSONObject(i)
                fields(t, "id", "name", "arguments", "disposition", "result")
                ToolRecord(ToolInvocation(ToolCallId(string(t, "id")), string(t, "name"), string(t, "arguments")),
                    ToolDisposition.valueOf(string(t, "disposition")), if (t.isNull("result")) null else string(t, "result")) },
            (0 until outputs.length()).map { i -> val o = outputs.getJSONObject(i)
                fields(o, "id", "output"); ToolOutput(ToolCallId(string(o, "id")), string(o, "output")) },
            messages("supplements"), round.toInt(), boolean(value, "request_unconfirmed"), boolean(value, "message_reconciled"),
            string(value, "owner"), integer(value, "revision"), pending, request, usage, usageRequests, transport, context, logicalTail = version == 12L).also(::validate), recoveryOwner)
    }

    internal fun projectedRow(original: JSONObject, measure: CheckpointJsonWriter): Message {
        val hasReported = original.has("reported_reasoning")
        val item = if (!hasReported) original else JSONObject().apply {
            original.keys().forEach { if (it != "reported_reasoning") put(it, original.get(it)) }
        }
        val reported = if (!hasReported) emptyList() else {
            val parts = original.getJSONArray("reported_reasoning")
            require(parts.length() in 1..1024)
            (0 until parts.length()).map { i ->
                ReportedReasoningCodec.decode(parts.getJSONObject(i))
            }
        }
        return ArchiveCodec.decodeCheckpointArray(JSONArray().put(item), measure)
            .single().copy(reportedReasoning = reported).also(::validateReportedReasoning)
    }

    private fun validate(value: RunCheckpoint) {
        require(value.owner.isNotBlank() && value.owner.length <= 200 && value.revision in 1 until Long.MAX_VALUE)
        require(value.round >= 0 && value.messageReconciled)
        value.transport?.let { transport ->
            val request = value.request
            require(request != null && request.operation != RequestOperation.OPEN)
            require(transport.decoderState.length in 2..16_000_000)
            val parser = JSONTokener(transport.decoderState)
            val state = parser.nextValue()
            require(state is JSONObject && parser.nextClean() == '\u0000')
            require(string(state, "response_id") == transport.responseId && integer(state, "sequence") == transport.sequence)
        }
        val m = value.message
        require(m.role == Message.ASSISTANT_ROLE)
        value.request?.let { require(value.phase == ExecutionPhase.TERMINAL || it.owner == value.owner) }
        require(value.usageRequests.size <= 10_000)
        // Build each identity index at most once per revision, not a mapped
        // list, its distinct copy and a second index over the same requests.
        val main = HashSet<Pair<String, String>>()
        value.usageRequests.forEach {
            require(main.add(it.owner to it.requestId))
            require(it.operation != RequestOperation.OPEN)
            require(value.phase == ExecutionPhase.TERMINAL || it.owner == value.owner)
        }
        value.context?.let { state ->
            state.capacity?.let { capacity ->
                require(capacity.segment < MessageHistory.expand(listOf(m)).count {
                    it.conversationId == m.conversationId && it.runId == m.runId && it.id == m.id
                })
            }
            require(state.compactions in 0..state.summaries.size)
            listOfNotNull(state.input, state.calibration).forEach { input ->
                require(input.request in value.usageRequests)
            }
            state.pressure?.let { require(it in value.usageRequests) }
            // One pass; a matching ID alone must not authorize a different attempt.
            val admissions = HashMap<Pair<String, String>, RequestCheckpoint>()
            for (request in state.summaries) {
                val key = request.owner to request.requestId
                require(request.operation != RequestOperation.OPEN &&
                    (value.phase == ExecutionPhase.TERMINAL || request.owner == value.owner) && key !in main)
                require(admissions.put(key, request) == null)
            }
            for (record in value.usage) {
                val request = record.request
                if (record.source == UsageRequestSource.SUMMARY && request.owner == value.owner)
                    require(admissions[request.owner to request.requestId] == request)
            }
        }
        require(value.usage.size <= 10_000)
        if (value.usage.size > 1) {
            val seen = HashSet<Pair<String, String>>()
            for (record in value.usage) require(seen.add(record.request.owner to record.request.requestId))
        }
        value.usage.forEach {
            require(value.phase == ExecutionPhase.TERMINAL || it.request.owner == value.owner ||
                it.source == UsageRequestSource.SUMMARY)
            require(it.request.operation != RequestOperation.OPEN)
        }
        require((m.status == RunStatus.RUNNING) == (value.phase != ExecutionPhase.TERMINAL))
        require(value.history.all { it.conversationId == m.conversationId })
        if (value.logicalTail) {
            require(value.context == null)
            MessageHistory.validate(value.history)
            // Repeated IDs are legal only for flattened assistant occurrences.
            val seen = HashMap<Pair<RunId, MessageId>, Boolean>()
            for (row in value.history) {
                val flat = row.role == Message.ASSISTANT_ROLE && row.historySegments.isEmpty()
                val prior = seen.put(row.runId to row.id, flat)
                require(prior == null || (prior && flat))
            }
        }
        if (value.supplements.size > 1) {
            val seen = HashSet<MessageId>()
            for (row in value.supplements) require(seen.add(row.id))
        }
        require(value.supplements.all { it.conversationId == m.conversationId && it.runId == m.runId &&
            it.id != m.id && it.role == Message.USER_ROLE && it.status == RunStatus.COMPLETED &&
            it.error == null && it.historySegments.isEmpty() && it.blocks.none { block -> block is MessageBlock.Tool } })
        require(value.tools.size <= 10_000 && value.outputs.size <= 10_000)
        val records = HashMap<ToolCallId, ToolRecord>()
        value.tools.forEach {
            require(records.put(it.invocation.id, it) == null)
            require(it.invocation.id.value.isNotBlank() && it.invocation.id.value.length <= 200 &&
                it.invocation.name.isNotBlank() && it.invocation.name.length <= 200)
            require(hasResult(it.disposition) == (it.result != null))
        }
        require((value.phase == ExecutionPhase.WAITING_USER) == (value.pending != null))
        value.pending?.let { pending ->
            val record = records[pending.callId]
            require(record != null && record.invocation.name == ASK_USER_TOOL_NAME &&
                record.disposition == ToolDisposition.IN_FLIGHT)
            require(value.tools.count { it.disposition == ToolDisposition.IN_FLIGHT } == 1)
        }
        // Consume a local record exactly once. Missing records and duplicate
        // outputs both reject. Only an UNKNOWN output needs a report lookup.
        var reports: Map<ToolCallId, MessageBlock.Tool>? = null
        value.outputs.forEach { out ->
            val record = requireNotNull(records.remove(out.callId))
            require(if (record.disposition == ToolDisposition.UNKNOWN) {
                val index = reports ?: HashMap<ToolCallId, MessageBlock.Tool>().also { byId ->
                    for (item in m.blocks) if (item is MessageBlock.Tool && ModelHistory.isUnknownToolResult(item.result))
                        byId[item.invocation.id] = item
                    reports = byId
                }
                val block = index[out.callId]
                block != null && block.invocation == record.invocation && block.result == out.output
            } else hasResult(record.disposition) && record.result == out.output)
        }
    }
    private fun validateReportedReasoning(row: Message) = MessageHistory.validateSegment(
        MessageHistorySegment(row.id, row.role, row.blocks, row.protocolItems, row.createdAt, row.reportedReasoning))
    private fun hasResult(disposition: ToolDisposition) = when (disposition) {
        ToolDisposition.SUCCEEDED, ToolDisposition.FAILED, ToolDisposition.NOT_EXECUTED -> true
        else -> false
    }
    internal fun encodeMeter(value: ContextMeterCheckpoint): JSONObject = JSONObject()
        .put("anchor_header", value.anchorHeader ?: JSONObject.NULL)
        .put("anchor_estimate", value.anchorEstimate ?: JSONObject.NULL)
        .put("anchor_surface", value.anchorSurface ?: JSONObject.NULL)
        .put("anchor_usage", value.anchorUsageTotal ?: JSONObject.NULL)
        .put("pressure", value.pressureTokens ?: JSONObject.NULL)
        .put("sampled_surface", value.sampledSurfaceTokens ?: JSONObject.NULL)
        .put("surface", value.surfaceTokens)
        .put("input_fixed_surface", value.inputFixedSurfaceTokens ?: JSONObject.NULL).put("overflow_retries", value.overflowRetries)
        .put("cloud_input", value.cloudInputTokens ?: JSONObject.NULL)
        .put("cloud_compaction_attempted", value.cloudCompactionAttempted)
    internal fun decodeMeter(value: JSONObject): ContextMeterCheckpoint {
        val legacy = arrayOf("anchor_header", "anchor_estimate", "anchor_surface", "anchor_usage", "pressure",
            "sampled_surface", "surface", "input_fixed_surface", "overflow_retries")
        val hasCloud = value.has("cloud_input") || value.has("cloud_compaction_attempted")
        fields(value, *(if (hasCloud) legacy + arrayOf("cloud_input", "cloud_compaction_attempted") else legacy))
        return ContextMeterCheckpoint(if (value.isNull("anchor_header")) null else string(value, "anchor_header"),
            nullableInteger(value, "anchor_estimate"), nullableInteger(value, "anchor_surface"),
            nullableInteger(value, "anchor_usage"), nullableInteger(value, "pressure"),
            nullableInteger(value, "sampled_surface"), integer(value, "surface"), nullableInteger(value, "input_fixed_surface"), integer(value, "overflow_retries").also { require(it in 0..Int.MAX_VALUE.toLong()) }.toInt(),
            nullableInteger(value, "cloud_input"),
            if (hasCloud) value.get("cloud_compaction_attempted") as Boolean else false)
    }
    private fun encodeInput(value: RequestInputCheckpoint) = JSONObject()
        .put("request", encodeRequest(value.request)).put("local", value.localTokens)
        .put("billed", value.billedTokens ?: JSONObject.NULL).put("history_local", value.historyTokens)
    private fun decodeInput(value: JSONObject): RequestInputCheckpoint {
        fields(value, "request", "local", "billed", "history_local")
        return RequestInputCheckpoint(decodeRequest(value.get("request")), integer(value, "local"), nullableInteger(value, "billed"), integer(value, "history_local"))
    }
    private fun encodeRequest(value: RequestCheckpoint) = JSONObject()
        .put("request_id", value.requestId).put("attempt_id", value.attemptId)
        .put("owner", value.owner).put("operation", value.operation.name)
    private fun decodeRequest(raw: Any): RequestCheckpoint {
        require(raw is JSONObject)
        fields(raw, "request_id", "attempt_id", "owner", "operation")
        return RequestCheckpoint(string(raw, "request_id"), string(raw, "attempt_id"),
            string(raw, "owner"), RequestOperation.valueOf(string(raw, "operation")))
    }
    private fun nullableInteger(value: JSONObject, key: String): Long? =
        if (value.isNull(key)) null else integer(value, key)
    private fun fields(value: JSONObject, vararg keys: String) { require(value.keys().asSequence().toSet() == keys.toSet()) }
    private fun string(value: JSONObject, key: String) = (value.get(key) as? String) ?: error("checkpoint text required")
    private fun integer(value: JSONObject, key: String): Long {
        val n = value.get(key); require(n is Int || n is Long); return (n as Number).toLong()
    }
    private fun boolean(value: JSONObject, key: String) = (value.get(key) as? Boolean) ?: error("checkpoint boolean required")
}
