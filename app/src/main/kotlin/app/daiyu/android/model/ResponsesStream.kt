package app.daiyu.android.model

import app.daiyu.android.domain.*
import app.daiyu.android.memory.DmrArea
import org.json.JSONObject
import java.util.SortedMap
import java.io.BufferedReader

private fun SortedMap<Int, String>.combined(): String =
    if (size == 1) values.first() else values.joinToString("")

internal object ResponsesStream {
    private val outputItemSearchChecks = ModelSearchValidationCheck.entries.associateBy { it.name }
    /** The provider stopped at its output cap after visible text and no tool call; the reply may be continued. */
    class OutputLimitReached(val texts: List<Pair<String, String>>) : ModelRequestException(ModelFailure.INCOMPLETE)
    fun read(reader:BufferedReader, cancelled:()->Boolean, sink:(ModelEvent)->Unit):List<String> {
        var deliveryFailure:Exception?=null
        try {
            return decode(reader,cancelled) {event ->
                if(cancelled()) throw InterruptedException()
                try {sink(event)} catch(failure:Exception) {deliveryFailure=failure;throw failure}
            }
        } catch(failure:org.json.JSONException) {
            if(failure===deliveryFailure) throw failure
            throw ModelRequestException(ModelFailure.PROTOCOL)
        }
    }
    private fun decode(reader:BufferedReader, cancelled:()->Boolean, sink:(ModelEvent)->Unit):List<String> =
        State().read(reader, cancelled, sink)

    fun readBuffered(reader: BufferedReader, cancelled: () -> Boolean, sink: (ModelEvent) -> Unit,
        summaryRequest: Boolean = false, imageOutput: ResponsesImageOutput? = null,
        lookupSources: Boolean = false): List<String> {
        var deliveryFailure: Exception? = null
        try {
            return State(bufferDeltas = !summaryRequest, summaryRequest = summaryRequest, imageOutput = imageOutput,
                lookupSources = lookupSources).read(reader, cancelled, { event ->
                try { sink(event) } catch (failure: Exception) { deliveryFailure = failure; throw failure }
            })
        } catch (failure: org.json.JSONException) {
            if (failure === deliveryFailure) throw failure
            throw ModelRequestException(ModelFailure.PROTOCOL)
        }
    }

    private fun terminalKind(item: JSONObject?): ModelTerminalItemKind = when (item?.optString("type")) {
        null -> ModelTerminalItemKind.MISSING
        "message" -> ModelTerminalItemKind.MESSAGE
        "reasoning" -> ModelTerminalItemKind.REASONING
        "function_call" -> ModelTerminalItemKind.FUNCTION_CALL
        "function_call_output" -> ModelTerminalItemKind.FUNCTION_CALL_OUTPUT
        "web_search_call" -> ModelTerminalItemKind.WEB_SEARCH_CALL
        "custom_tool_call" -> ModelTerminalItemKind.CUSTOM_TOOL_CALL
        "computer_call" -> ModelTerminalItemKind.COMPUTER_CALL
        "file_search_call" -> ModelTerminalItemKind.FILE_SEARCH_CALL
        else -> ModelTerminalItemKind.OTHER
    }

    /** A validated, single-part, append-only run inside ONE unacknowledged batch.
     * The committed prefix remains immutable. Never defer corrections, out-of-order
     * parts or binding changes; only the suffix costs space until the batch barrier. */
    private class DeltaRun(
        private val id: String, private val rawId: String, private val slot: Int?, private val index: Int,
        private val parts: SortedMap<Int, String>, private val reasoning: Boolean, private val first: String,
    ) {
        private val prefix = parts[index].orEmpty()
        private var more: StringBuilder? = null

        // Called only for the SAME event type, raw item ID and batch key. Coercible
        // values must go back through index(), response ID and identity validation.
        fun extend(event: JSONObject, delta: String): Boolean {
            if (event.has("response") || event.opt("item_id") != rawId || event.opt("output_index") != slot) return false
            val content = event.opt("content_index") ?: 0
            if (content !is Int || content < 0) return false
            val part = if (reasoning) event.opt("summary_index") ?: content else content
            if (part !is Int || part != index || prefix.length + first.length + (more?.length ?: 0) + delta.length > 2_000_000) return false
            val suffix = more ?: StringBuilder().also { more = it }
            suffix.append(delta)
            return true
        }

        fun finish(): ModelEvent {
            val suffix = more
            val text = when {
                suffix != null -> buildString(prefix.length + first.length + suffix.length) {
                    append(prefix); append(first); append(suffix)
                }
                prefix.isEmpty() -> first
                else -> prefix + first
            }
            parts[index] = text
            return if (reasoning) ModelEvent.ReasoningDelta(id, text, cumulative = true) else ModelEvent.TextFinal(id, text)
        }
    }

    /** Working deltas are bounded; only an accepted batch advances the resumable cursor. */
    class State(private val bufferDeltas: Boolean = false, private val nanoTime: () -> Long = System::nanoTime,
        private val summaryRequest: Boolean = false, private val imageOutput: ResponsesImageOutput? = null,
        private val lookupSources: Boolean = false) {
        var responseId: String? = null
            private set
        var acknowledgedSequence: Long? = null
            private set
        private var output:List<String>?=null
        private var usage:ModelEvent.Usage?=null
        private val calls=linkedMapOf<String,ToolInvocation>()
        private val callSlots = mutableMapOf<String, Int>()
        private val parts=mutableMapOf<String,SortedMap<Int,String>>()
        private val textIds = linkedMapOf<Int, String>()
        private val textAliases = linkedMapOf<String, String>()
        private val pendingText = linkedMapOf<String, SortedMap<Int, String>>()
        private val summaries=mutableMapOf<String,SortedMap<Int,String>>()
        private val reasoningIds = linkedMapOf<Int, String>()
        private val searchIds = linkedMapOf<Int, String>()
        private val reasoningAliases = linkedMapOf<String, String>()
        // Copy-on-write: an accepted batch owns these bindings, not the next speculative frame.
        private val splitScope by lazy(LazyThreadSafetyMode.NONE) { java.util.UUID.randomUUID().toString() }
        private var otherStarts = emptySet<Int>()
        private var closedReasoning = emptySet<Int>()
        private var reusedReasoning = emptyMap<Int, String>() // additional slot -> original wire ID
        private val pendingReasoning = linkedMapOf<String, String>()
        // Completed items announced while streaming; some gateways close with an empty output list.
        private val doneItems = linkedMapOf<String, Pair<Int?, String>>()
        private var chars=0
        private var poisoned = false
        val canResume: Boolean get() = !poisoned && output == null && responseId != null && acknowledgedSequence != null
        private fun snapshot(sequence: Long): String = JSONObject().apply {
            put("response_id", responseId); put("sequence", sequence); put("chars", chars)
            fun map(source: Map<String, SortedMap<Int,String>>) = JSONObject().apply {
                source.forEach { (id, values) -> put(id, JSONObject().apply { values.forEach { (k,v) -> put(k.toString(),v) } }) }
            }
            put("parts", map(parts)); put("summaries", map(summaries))
            put("text_ids", JSONObject().apply { textIds.forEach { (index, id) -> put(index.toString(), id) } })
            put("text_aliases", JSONObject(textAliases))
            put("pending_text", map(pendingText))
            put("search_ids", JSONObject().apply { searchIds.forEach { (index, id) -> put(index.toString(), id) } })
            put("reasoning_ids", JSONObject().apply { reasoningIds.forEach { (index, id) -> put(index.toString(), id) } })
            put("reasoning_aliases", JSONObject().apply { reasoningAliases.forEach { (raw, id) -> put(raw, id) } })
            if (otherStarts.isNotEmpty()) put("other_starts", org.json.JSONArray(otherStarts.toList()))
            if (closedReasoning.isNotEmpty()) put("closed_reasoning", org.json.JSONArray(closedReasoning.toList()))
            if (reusedReasoning.isNotEmpty()) put("reused_reasoning", JSONObject().apply {
                reusedReasoning.forEach { (slot, raw) -> put(slot.toString(), raw) }
            })
            put("pending_reasoning", JSONObject().apply { pendingReasoning.forEach { (id, item) -> put(id, item) } })
            put("done_items", org.json.JSONArray(doneItems.values.map { (slot, item) -> JSONObject().put("slot", slot ?: JSONObject.NULL).put("item", item) }))
            put("calls", org.json.JSONArray(calls.values.map { call -> JSONObject().put("id",call.id.value).put("name",call.name).put("arguments",call.arguments) }))
            output?.let { put("output",org.json.JSONArray(it)) }
        }.let { ProtocolJson.encode(it, area = DmrArea.STREAM) }

        private data class Memory(val id: String?, val sequence: Long?, val output: List<String>?,
            val usage: ModelEvent.Usage?, val calls: Map<String, ToolInvocation>, val callSlots: Map<String, Int>,
            val parts: Map<String, SortedMap<Int, String>>,
            val textIds: Map<Int, String>, val textAliases: Map<String, String>,
            val pendingText: Map<String, SortedMap<Int, String>>,
            val summaries: Map<String, SortedMap<Int, String>>,
            val searchIds: Map<Int, String>, val reasoningIds: Map<Int, String>, val aliases: Map<String, String>,
            val otherStarts: Set<Int>, val closedReasoning: Set<Int>, val reusedReasoning: Map<Int, String>,
            val pendingReasoning: Map<String, String>, val doneItems: Map<String, Pair<Int?, String>>, val chars: Int)
        private fun capture(): Memory {
            fun copy(values: Map<String, SortedMap<Int, String>>) = values.mapValues { java.util.TreeMap(it.value) }
            return Memory(responseId, acknowledgedSequence, output, usage, LinkedHashMap(calls), HashMap(callSlots), copy(parts),
                LinkedHashMap(textIds), LinkedHashMap(textAliases), copy(pendingText), copy(summaries),
                LinkedHashMap(searchIds), LinkedHashMap(reasoningIds), LinkedHashMap(reasoningAliases),
                otherStarts, closedReasoning, reusedReasoning, LinkedHashMap(pendingReasoning), LinkedHashMap(doneItems), chars)
        }
        private fun restore(saved: Memory) {
            responseId = saved.id; acknowledgedSequence = saved.sequence; output = saved.output; usage = saved.usage
            calls.clear(); calls.putAll(saved.calls)
            callSlots.clear(); callSlots.putAll(saved.callSlots)
            parts.clear(); parts.putAll(saved.parts)
            textIds.clear(); textIds.putAll(saved.textIds)
            textAliases.clear(); textAliases.putAll(saved.textAliases)
            pendingText.clear(); pendingText.putAll(saved.pendingText)
            summaries.clear(); summaries.putAll(saved.summaries)
            searchIds.clear(); searchIds.putAll(saved.searchIds)
            reasoningIds.clear(); reasoningIds.putAll(saved.reasoningIds)
            reasoningAliases.clear(); reasoningAliases.putAll(saved.aliases)
            otherStarts = saved.otherStarts
            closedReasoning = saved.closedReasoning; reusedReasoning = saved.reusedReasoning
            pendingReasoning.clear(); pendingReasoning.putAll(saved.pendingReasoning)
            doneItems.clear(); doneItems.putAll(saved.doneItems)
            chars = saved.chars
        }

        fun read(reader:BufferedReader, cancelled:()->Boolean, legacySink:(ModelEvent)->Unit = {},
                 prefix: List<String>? = null,
                 acknowledgedSink: ((ModelEventBatch)->ModelDeliveryAck)? = null):List<String> =
            StreamWorkingSet(chars.toLong()).use { memory ->
                readFrames(reader, cancelled, legacySink, prefix?.let { items -> { items } }, acknowledgedSink, memory)
            }

        // Don't materialize a transcript just to start (or resume) an SSE read.
        // The terminal ACK must still include the exact protocol snapshot.
        fun readAcknowledged(reader: BufferedReader, cancelled: () -> Boolean, prefix: () -> List<String>,
            sink: (ModelEventBatch) -> ModelDeliveryAck): List<String> = StreamWorkingSet(chars.toLong()).use {
            readFrames(reader, cancelled, {}, prefix, sink, it)
        }

        private fun readFrames(reader: BufferedReader, cancelled: () -> Boolean, legacySink: (ModelEvent) -> Unit,
                 prefix: (() -> List<String>)?, acknowledgedSink: ((ModelEventBatch) -> ModelDeliveryAck)?,
                 memory: StreamWorkingSet): List<String> {
        check(!poisoned && output == null)
        val batch = mutableListOf<ModelEvent>()
        val sink: (ModelEvent)->Unit = batch::add
        val pending = mutableListOf<ModelEvent>()
        var base: Memory? = null
        var tail: Long? = null
        var pendingKey: String? = null
        var pendingCharacters = 0
        var pendingFrames = 0
        var startedNanos = 0L
        var deliveryFailure: Exception? = null
        val trace = (reader as? ProviderRequestTrace.Reader)?.trace
        val lookupDone = if (lookupSources) LookupDoneItems(trace?.lookupTrace) else null
        fun checkProtocol(valid: Boolean, issue: ModelStreamIssue = ModelStreamIssue.VALIDATION) {
            if (!valid) {
                trace?.streamIssue = issue
                throw ModelRequestException(ModelFailure.PROTOCOL)
            }
        }
        fun appendPending(event: ModelEvent) {
            val last = pending.lastOrNull()
            val replacement = when {
                event is ModelEvent.TextFinal && last is ModelEvent.TextFinal && event.itemId == last.itemId &&
                    event.text.startsWith(last.text) -> event
                event is ModelEvent.ReasoningDelta && last is ModelEvent.ReasoningDelta && event.cumulative &&
                    last.cumulative && event.itemId == last.itemId && event.text.startsWith(last.text) -> event
                else -> null
            }
            if (replacement == null) pending.add(event) else pending[pending.lastIndex] = replacement
        }
        var run: DeltaRun? = null
        fun finishRun() {
            val current = run ?: return
            run = null
            appendPending(current.finish())
        }
        fun clearPending() {
            run = null; pending.clear(); base = null; tail = null; pendingKey = null; pendingCharacters = 0; pendingFrames = 0
        }
        fun discardPending() { base?.let(::restore); clearPending() }
        fun flushPending() {
            val saved = base ?: return
            if (cancelled()) { discardPending(); throw InterruptedException() }
            try {
                finishRun()
                if (acknowledgedSink != null) {
                    val sequence = checkNotNull(tail)
                    val checkpoint = TransportCheckpoint(responseId ?: throw ModelRequestException(ModelFailure.PROTOCOL),
                        sequence, snapshot(sequence))
                    if (acknowledgedSink(ModelEventBatch(pending.toList(), checkpoint)) != ModelDeliveryAck.ACCEPTED)
                        throw ModelDeliveryRejectedException()
                } else pending.forEach(legacySink)
                acknowledgedSequence = tail ?: acknowledgedSequence
                clearPending()
            } catch (failure: Exception) {
                deliveryFailure = failure
                if (failure is ModelDeliveryRejectedException) restore(saved) else poisoned = true
                clearPending()
                throw failure
            }
        }
        fun advanceBatch(sequence: Long?, key: String?, deltaChars: Int) {
            tail = sequence
            pendingKey = key
            pendingFrames++
            pendingCharacters += deltaChars
            memory.update(chars.toLong())
            if (key == null || pendingCharacters >= 512 || pendingFrames >= 512 || nanoTime() - startedNanos >= 250_000_000L)
                flushPending()
        }
        fun index(event: JSONObject, key: String, fallback: Int = 0): Int {
            val value = event.opt(key)
            if (value == null || value === JSONObject.NULL) return fallback
            checkProtocol(value is Int || value is Long, ModelStreamIssue.INDEX_VALUE)
            val number = (value as Number).toLong()
            checkProtocol(number in 0..Int.MAX_VALUE.toLong(), ModelStreamIssue.INDEX_VALUE)
            return number.toInt()
        }
        fun done(event: JSONObject, key: String, apply: (String) -> Unit) {
            val value = event.opt(key)
            if (value == null || value === JSONObject.NULL) return
            checkProtocol(value is String, ModelStreamIssue.JSON_SHAPE)
            apply(value as String)
        }
        fun call(item: JSONObject): ToolInvocation {
            checkProtocol(item.optString("status", "completed") == "completed", ModelStreamIssue.TOOL_STATUS)
            val id = item.getString("call_id"); val name = item.getString("name")
            checkProtocol(id.isNotBlank() && name.isNotBlank(), ModelStreamIssue.TOOL_IDENTITY)
            val arguments = item.getString("arguments")
            trace?.streamIssue = ModelStreamIssue.TOOL_ARGUMENTS
            MessagesRequest.jsonObject(arguments)
            trace?.streamIssue = null
            return ToolInvocation(ToolCallId(id), name, arguments)
        }
        // Only collect facts on the failing branch, before the rejected frame is rolled back.
        fun rejectIdentity(kind: ModelTerminalItemKind, reason: ModelItemIdentityReason, rawId: String,
            slot: Int?, previous: Int? = null, viaAlias: Boolean = false): Nothing {
            trace?.itemIdentity = ModelItemIdentityDiagnostic(kind, reason, slot, previous,
                previous?.let { prior -> doneItems.values.any { it.first == prior } },
                viaAlias, rawId.length, rawId.isBlank())
            trace?.streamIssue = ModelStreamIssue.ITEM_IDENTITY
            throw ModelRequestException(ModelFailure.PROTOCOL)
        }
        // A new spelling of a text/reasoning ID can still resolve by slot. Search IDs are exact.
        fun resolveBinding(kind: ModelTerminalItemKind, ids: Map<Int, String>, slot: Int?,
            rawId: String, known: String?): String {
            if (slot == null) return known ?: rawId
            val indexed = ids[slot]
            val id = known ?: indexed ?: rawId
            val previous = ids.entries.firstOrNull { (other, value) -> other != slot && value == id }?.key
            if (known != null && indexed != null && known != indexed) {
                val reason = if (kind == ModelTerminalItemKind.WEB_SEARCH_CALL) ModelItemIdentityReason.INDEX_REBOUND
                    else ModelItemIdentityReason.BINDING_CONFLICT
                rejectIdentity(kind, reason, rawId, slot, previous, rawId != id)
            }
            if (previous != null) rejectIdentity(kind, ModelItemIdentityReason.ID_REUSED, rawId, slot, previous, rawId != id)
            return id
        }
        fun checkTerminalId(kind: ModelTerminalItemKind, seen: MutableMap<String, Int>, id: String, slot: Int) {
            if (id.isBlank()) rejectIdentity(kind, ModelItemIdentityReason.BLANK_ID, id, slot)
            seen.putIfAbsent(id, slot)?.let { prior ->
                rejectIdentity(kind, ModelItemIdentityReason.DUPLICATE_TERMINAL_ID, id, slot, prior)
            }
        }
        fun checkSearchId(id: String, slot: Int?) {
            if (id.isBlank()) rejectIdentity(ModelTerminalItemKind.WEB_SEARCH_CALL, ModelItemIdentityReason.BLANK_ID, id, slot)
            if (id.length > 200) rejectIdentity(ModelTerminalItemKind.WEB_SEARCH_CALL, ModelItemIdentityReason.ID_TOO_LONG, id, slot)
        }
        fun bindSearch(index: Int?, id: String): String {
            checkSearchId(id, index)
            if (index != null) {
                resolveBinding(ModelTerminalItemKind.WEB_SEARCH_CALL, searchIds, index, id, id)
                searchIds[index] = id
            }
            return id
        }
        fun searchEventId(event: JSONObject): String {
            val output = if (event.has("output_index") && !event.isNull("output_index")) index(event, "output_index") else null
            val supplied = if (event.has("item_id")) event.getString("item_id") else null
            return bindSearch(output, supplied ?: output?.let(searchIds::get) ?: throw ModelRequestException(ModelFailure.PROTOCOL))
        }
        fun search(id: String, phase: NativeSearchPhase) {
            checkSearchId(id, null)
            sink(ModelEvent.NativeSearch(id, phase))
        }
        fun searchItem(item: JSONObject) {
            if (item.optString("type") != "web_search_call") return
            val phase = when (item.optString("status")) {
                "in_progress", "searching" -> NativeSearchPhase.RUNNING
                "completed" -> NativeSearchPhase.COMPLETED
                "failed" -> NativeSearchPhase.FAILED
                "incomplete" -> NativeSearchPhase.INCOMPLETE
                else -> return
            }
            search(item.getString("id"), phase)
        }
        fun sameJson(a: Any?, b: Any?): Boolean = when {
            a is JSONObject && b is JSONObject -> a.keys().asSequence().toSet() == b.keys().asSequence().toSet() && a.keys().asSequence().all { sameJson(a.get(it), b.get(it)) }
            a is org.json.JSONArray && b is org.json.JSONArray -> a.length() == b.length() && (0 until a.length()).all { sameJson(a.get(it), b.get(it)) }
            a is Number && b is Number -> a.toString().toBigDecimal().compareTo(b.toString().toBigDecimal()) == 0
            else -> a == b
        }
        fun confirmCall(expected: ToolInvocation, actual: ToolInvocation?) {
            checkProtocol(actual != null && expected.id == actual.id, ModelStreamIssue.TOOL_UNCONFIRMED)
            val confirmed = checkNotNull(actual)
            checkProtocol(expected.name == confirmed.name, ModelStreamIssue.TOOL_NAME_MISMATCH)
            checkProtocol(sameJson(MessagesRequest.jsonObject(expected.arguments), MessagesRequest.jsonObject(confirmed.arguments)),
                ModelStreamIssue.TOOL_ARGUMENT_MISMATCH)
        }
        fun outputIndex(event: JSONObject): Int? =
            if (!event.has("output_index") || event.isNull("output_index")) null else index(event, "output_index")
        fun fullText(item: JSONObject): String {
            val content = item.getJSONArray("content")
            return (0 until content.length()).joinToString("") { j ->
                val part = content.getJSONObject(j)
                when (part.getString("type")) {
                    "output_text" -> part.getString("text")
                    "refusal" -> part.getString("refusal")
                    else -> ""
                }
            }.also { checkProtocol(it.length <= 2_000_000, ModelStreamIssue.CONTENT_LIMIT) }
        }
        fun text(event:JSONObject, value:String, final:Boolean) {
            val rawId = event.getString("item_id")
            val slot = outputIndex(event)
            val index = index(event, "content_index")
            val known = textAliases[rawId] ?: rawId.takeIf(parts::containsKey)
            val id = resolveBinding(ModelTerminalItemKind.MESSAGE, textIds, slot, rawId, known)
            if (slot == null && known == null && final && value.isNotBlank() &&
                parts.values.any { it[index] == value }) {
                // A legacy gateway may rename an item in its closing frame. Wait for the terminal
                // output before treating an identical, unindexed part as a second item.
                pendingText.getOrPut(rawId) { sortedMapOf() }[index] = value
                return
            }
            if (slot != null) {
                textIds[slot] = id
                textAliases[rawId] = id
            }
            val content = parts.getOrPut(id) { sortedMapOf() }
            pendingText.remove(rawId)?.forEach { (part, text) ->
                if (part != index) content.putIfAbsent(part, text)
            }
            if (!final && bufferDeltas && (content.isEmpty() || content.size == 1 && content.containsKey(index))) {
                checkProtocol((content[index]?.length ?: 0) + value.length <= 2_000_000, ModelStreamIssue.CONTENT_LIMIT)
                run = DeltaRun(id, rawId, slot, index, content, false, value)
                return
            }
            content[index] = if (final) value else content.getOrDefault(index, "") + value
            val combined = content.combined()
            checkProtocol(combined.length <= 2_000_000, ModelStreamIssue.CONTENT_LIMIT)
            sink(ModelEvent.TextFinal(id, combined))
        }
        fun resolveTextIds(finalText: Map<Int, Pair<String, String>>): Map<Int, String> {
            val resolved = linkedMapOf<Int, String>()
            val claimed = mutableSetOf<String>()
            // Reserve exact IDs before aliases so terminal items cannot share a display ID.
            for ((slot, entry) in finalText) {
                val id = entry.first
                if (id in parts && claimed.add(id)) resolved[slot] = id
            }
            for ((slot, entry) in finalText) {
                if (slot in resolved) continue
                val id = textAliases[entry.first] ?: textIds[slot]
                if (id != null && claimed.add(id)) resolved[slot] = id
            }
            // Without indexes, only pair one orphan and one final item with unique, exact text.
            val orphan = parts.keys.filterNot(claimed::contains).singleOrNull()
            val unmatched = finalText.keys.filterNot(resolved::containsKey).singleOrNull()
            if (orphan != null && unmatched != null && orphan !in textIds.values) {
                val text = finalText.getValue(unmatched).second
                if (text.isNotBlank() && parts.getValue(orphan).combined() == text &&
                    finalText.values.count { it.second == text } == 1 &&
                    parts.values.count { it.combined() == text } == 1) resolved[unmatched] = orphan
            }
            return resolved
        }
        fun reasoningId(rawId: String, outputIndex: Int?, added: Boolean = false): String {
            val kind = ModelTerminalItemKind.REASONING
            // Never make a local display ID a wire alias, or guess the target of an unindexed delta.
            if (reusedReasoning.isNotEmpty()) {
                if (outputIndex != null && reusedReasoning[outputIndex] == rawId) return reasoningIds.getValue(outputIndex)
                if ((outputIndex == null && rawId in reusedReasoning.values) ||
                    reusedReasoning.keys.any { reasoningIds[it] == rawId })
                    rejectIdentity(kind, ModelItemIdentityReason.BINDING_CONFLICT, rawId, outputIndex)
            }
            val known = reasoningAliases[rawId]
            // Some Responses relays reuse the exact wire ID after a completed reasoning item.
            // Only a later, fresh indexed start can split it. A search/tool done is not evidence.
            if (added && !summaryRequest && imageOutput?.hosted != true &&
                outputIndex != null && known == rawId && rawId.isNotBlank() && rawId !in pendingReasoning &&
                outputIndex !in otherStarts && outputIndex !in reasoningIds && outputIndex !in searchIds && outputIndex !in textIds &&
                outputIndex !in callSlots.values && doneItems.values.none { it.first == outputIndex }) {
                val priorSlots = reasoningIds.filter { (slot, id) -> id == rawId || reusedReasoning[slot] == rawId }.keys
                val previous = priorSlots.firstOrNull { it !in closedReasoning } ?: priorSlots.lastOrNull()
                if (previous != null && previous < outputIndex && previous in closedReasoning) {
                    val local = "local-reasoning@$splitScope:$outputIndex"
                    if (local in reasoningAliases || local in pendingReasoning || local in summaries)
                        rejectIdentity(kind, ModelItemIdentityReason.BINDING_CONFLICT, rawId, outputIndex, previous)
                    reusedReasoning = reusedReasoning + (outputIndex to rawId)
                    reasoningIds[outputIndex] = local
                    return local
                }
                if (previous != null) rejectIdentity(kind, ModelItemIdentityReason.ID_REUSED, rawId, outputIndex, previous)
            }
            val id = resolveBinding(kind, reasoningIds, outputIndex, rawId, known)
            if (outputIndex != null) reasoningIds[outputIndex] = id
            reasoningAliases[rawId] = id
            return id
        }
        fun markReasoningActive(id: String, slot: Int?) {
            if (closedReasoning.isEmpty()) return
            val index = slot ?: reasoningIds.entries.firstOrNull { it.value == id }?.key ?: return
            if (index in closedReasoning) closedReasoning = closedReasoning - index
        }
        fun summary(event:JSONObject, value:String, final:Boolean) {
            val slot = outputIndex(event)
            val rawId = event.getString("item_id")
            val id = reasoningId(rawId, slot)
            markReasoningActive(id, slot)
            val index=index(event, "summary_index", index(event, "content_index"))
            checkProtocol(index>=0, ModelStreamIssue.INDEX_VALUE)
            val content=summaries.getOrPut(id) {sortedMapOf()}
            if (!final && bufferDeltas && (content.isEmpty() || content.size == 1 && content.containsKey(index))) {
                checkProtocol((content[index]?.length ?: 0) + value.length <= 2_000_000, ModelStreamIssue.CONTENT_LIMIT)
                run = DeltaRun(id, rawId, slot, index, content, true, value)
                return
            }
            content[index]=if(final) value.takeUnless { it.isBlank() && content[index]?.isNotBlank() == true }
                ?: content.getValue(index) else content.getOrDefault(index,"")+value
            val combined=content.combined()
            checkProtocol(combined.length<=2_000_000, ModelStreamIssue.CONTENT_LIMIT)
            sink(ModelEvent.ReasoningDelta(id,combined, cumulative = true))
        }
        fun summaryItem(item:JSONObject, outputIndex: Int? = null) {
            if(item.getString("type")!="reasoning") return
            val id = reasoningId(item.getString("id"), outputIndex)
            val parts = if (!item.has("summary") || item.isNull("summary")) null else item.getJSONArray("summary")
            if (parts == null || parts.length() == 0) {
                summaries[id]?.let { sink(ModelEvent.ReasoningFinal(id, it.combined())) }
                return
            }
            val content=sortedMapOf<Int,String>()
            for(i in 0 until parts.length()) {
                val part=parts.getJSONObject(i)
                if (part.optString("type") == "summary_text") content[i]=part.getString("text")
            }
            // Empty/redacted terminal metadata closes the item; it is not a text correction.
            val finalContent = if (content.values.none { it.isNotBlank() }) summaries[id] ?: content else content
            val combined=finalContent.combined()
            checkProtocol(combined.length<=2_000_000, ModelStreamIssue.CONTENT_LIMIT)
            summaries[id]=finalContent
            sink(ModelEvent.ReasoningFinal(id,combined))
        }
        try {
        SseReader.read(reader, beforeBlockingRead = ::flushPending,
            frameLimit = if (imageOutput != null) ResponsesImageOutput.FRAME_LIMIT else 1_048_576) { data ->
            if(cancelled()) throw InterruptedException()
            if(data=="[DONE]") { flushPending(); return@read false }
            trace?.streamStage = ModelStreamStage.JSON_ENVELOPE
            trace?.streamIssue = null
            trace?.itemIdentity = null
            trace?.outputItemDone = null
            val event = try { JSONObject(data) } catch (_: org.json.JSONException) {
                trace?.streamIssue = ModelStreamIssue.JSON_SHAPE
                throw ModelRequestException(ModelFailure.PROTOCOL)
            }
            checkProtocol(event.has("type"), ModelStreamIssue.JSON_SHAPE)
            val type = event.getString("type")
            if (lookupSources) trace?.lookupTrace?.observeResponsesFrame(type,event)
            if (imageOutput != null) {
                if (data.length > 1_048_576) checkProtocol(when (type) {
                    "response.completed" -> event.optJSONObject("response")?.optJSONArray("output")?.let { items ->
                        (0 until items.length()).any { items.optJSONObject(it)?.opt("type") == ResponsesImageOutput.TYPE }
                    } == true
                    "response.output_item.done" -> event.optJSONObject("item")?.opt("type") == ResponsesImageOutput.TYPE
                    "response.image_generation_call.partial_image" -> true
                    else -> false
                }, ModelStreamIssue.CONTENT_LIMIT)
            }
            if (imageOutput?.hosted == true) {
                checkProtocol(!type.startsWith("response.function_call_arguments."))
                if (type == "response.output_item.added" || type == "response.output_item.done")
                    checkProtocol(event.getJSONObject("item").optString("type") in setOf("message", "reasoning", ResponsesImageOutput.TYPE))
            }
            trace?.streamStage = when (type) {
                "response.created", "response.in_progress", "response.queued" -> ModelStreamStage.RESPONSE_START
                "response.output_item.added" -> ModelStreamStage.OUTPUT_ITEM_START
                "response.output_item.done" -> ModelStreamStage.OUTPUT_ITEM_STOP
                "response.output_text.delta", "response.refusal.delta" -> ModelStreamStage.TEXT_DELTA
                "response.output_text.done", "response.refusal.done" -> ModelStreamStage.BLOCK_STOP
                "response.reasoning_summary_text.delta" -> ModelStreamStage.THINKING_DELTA
                "response.function_call_arguments.delta" -> ModelStreamStage.INPUT_JSON_DELTA
                "response.reasoning_summary_text.done", "response.reasoning_summary_part.done" -> ModelStreamStage.REASONING_PART
                "response.completed" -> ModelStreamStage.RESPONSE_COMPLETED
                "response.incomplete" -> ModelStreamStage.RESPONSE_INCOMPLETE
                "response.failed", "error" -> ModelStreamStage.ERROR
                "response.web_search_call.in_progress", "response.web_search_call.searching",
                "response.web_search_call.completed", "response.web_search_call.failed",
                "response.web_search_call.incomplete" -> ModelStreamStage.SEARCH_EVENT
                else -> ModelStreamStage.UNKNOWN_EVENT
            }
            val seq = if(event.has("sequence_number")) {
                val raw = event.get("sequence_number")
                checkProtocol(raw is Int || raw is Long, ModelStreamIssue.SEQUENCE)
                (raw as Number).toLong()
            } else null
            val seen = tail ?: acknowledgedSequence
            val skipped = seq != null && seen != null && seq <= seen
            trace?.videoChat?.responseEvent(type, event, trace.streamStage, skipped)
            if (skipped) return@read true
            if (acknowledgedSink != null) checkProtocol(seq != null && seq >= 0, ModelStreamIssue.SEQUENCE)
            val deltaFrame = bufferDeltas && type in setOf("response.output_text.delta", "response.refusal.delta", "response.reasoning_summary_text.delta", "response.function_call_arguments.delta")
            val key = if (deltaFrame) "$type:${event.optString("item_id")}:${event.optInt("content_index", 0)}:${event.optInt("summary_index", 0)}" else null
            if (!deltaFrame || key != pendingKey) flushPending()
            batch.clear()
            val current = run
            if (current != null) {
                val delta = event.opt("delta")
                if (delta is String && chars + delta.length <= 2_000_000 && current.extend(event, delta)) {
                    // No identity or container mutation, hence no per-token deep rollback copy.
                    chars += delta.length
                    advanceBatch(seq, key, delta.length)
                    return@read true
                }
                // A different/invalid binding needs its own rollback point. Do not
                // publish the previous run early or change the ACK boundary.
                finishRun()
            }
            val saved = capture()
            val response = event.optJSONObject("response")
            if (acknowledgedSink != null && response != null && response.has("id")) {
                val id = response.getString("id")
                checkProtocol(id.matches(Regex("resp_[A-Za-z0-9_-]{1,180}")), ModelStreamIssue.RESPONSE_ID)
                checkProtocol(responseId == null || responseId == id, ModelStreamIssue.RESPONSE_ID)
                responseId = id
            }
            try {
            when(event.getString("type")) {
                "response.output_item.added" -> {
                    val item = event.getJSONObject("item")
                    if (item.optString("type") == "function_call") {
                        val callId = item.optString("id").ifBlank { item.optString("call_id") }
                        val name = item.optString("name")
                        if (callId.isNotBlank() && name.isNotEmpty()) sink(ModelEvent.OutputDelta("responses:$callId:name", name))
                        val initial = item.optString("arguments")
                        if (callId.isNotBlank() && initial.isNotEmpty()) sink(ModelEvent.OutputDelta("responses:$callId:arguments", initial))
                    }
                    if (item.optString("type") == "web_search_call") bindSearch(outputIndex(event), item.getString("id"))
                    searchItem(item)
                    if (item.optString("type") == "reasoning") {
                        outputIndex(event)?.let { markReasoningActive(reasoningId(item.getString("id"), it, added = true), it) }
                    } else {
                        // A message/tool start may precede the first delta or any done record.
                        (event.opt("output_index") as? Int)?.takeIf { it >= 0 }?.let { otherStarts = otherStarts + it }
                    }
                }
                "response.web_search_call.in_progress", "response.web_search_call.searching" ->
                    search(searchEventId(event), NativeSearchPhase.RUNNING)
                "response.web_search_call.completed" -> search(searchEventId(event), NativeSearchPhase.COMPLETED)
                "response.web_search_call.failed" -> search(searchEventId(event), NativeSearchPhase.FAILED)
                "response.web_search_call.incomplete" -> search(searchEventId(event), NativeSearchPhase.INCOMPLETE)
                "response.reasoning_summary_text.delta" -> {
                    val delta=event.getString("delta");chars+=delta.length
                    checkProtocol(chars<=2_000_000, ModelStreamIssue.CONTENT_LIMIT)
                    summary(event,delta,false)
                }
                "response.function_call_arguments.delta" -> {
                    val itemId = event.optString("item_id")
                    val delta = event.get("delta") as? String ?: throw ModelRequestException(ModelFailure.PROTOCOL)
                    checkProtocol(itemId.isNotBlank() && delta.isNotEmpty(), ModelStreamIssue.TOOL_ARGUMENTS)
                    chars += delta.length
                    checkProtocol(chars <= 2_000_000, ModelStreamIssue.CONTENT_LIMIT)
                    sink(ModelEvent.OutputDelta("responses:$itemId:arguments", delta))
                }
                "response.reasoning_summary_text.done" -> done(event,"text") { summary(event,it,true) }
                "response.reasoning_summary_part.done" -> {
                    val part=event.getJSONObject("part")
                    if (part.optString("type") == "summary_text") {
                        checkProtocol(part.opt("text") is String, ModelStreamIssue.JSON_SHAPE)
                        summary(event, part.getString("text"), true)
                    }
                }
                "response.output_text.delta","response.refusal.delta" -> {
                    val delta=event.getString("delta");chars+=delta.length
                    checkProtocol(chars<=2_000_000, ModelStreamIssue.CONTENT_LIMIT)
                    text(event,delta,false)
                }
                "response.output_text.done" -> done(event,"text") { text(event,it,true) }
                "response.refusal.done" -> done(event,"refusal") { text(event,it,true) }
                "response.output_item.done" -> {
                    var check = ModelOutputItemDoneCheck.ITEM_ENVELOPE
                    var searchValidation: LookupSearchTrace? = null
                    try {
                        val item=event.getJSONObject("item")
                        check = ModelOutputItemDoneCheck.TOOL_PREVIEW
                        if (item.optString("type") == "function_call") {
                            val callId = item.optString("id").ifBlank { item.optString("call_id") }
                            val arguments = item.optString("arguments")
                            if (callId.isNotBlank() && arguments.isNotEmpty())
                                sink(ModelEvent.OutputDelta("responses:$callId:arguments", arguments, cumulative = true))
                        }
                        check = ModelOutputItemDoneCheck.TOOL_OUTPUT_ECHO
                        checkProtocol(item.optString("type") != "function_call_output", ModelStreamIssue.TOOL_OUTPUT_ECHO)
                        if (item.optString("type") == "web_search_call") {
                            try {
                                check = ModelOutputItemDoneCheck.SEARCH_PROJECTION
                                if (lookupDone != null) ResponsesSearchProtocol.projectLookupCall(item, trace?.lookupTrace)
                                else ResponsesSearchProtocol.projectChatCall(item)
                                check = ModelOutputItemDoneCheck.SEARCH_VALIDATION
                                if (lookupDone?.deferPartial(item, outputIndex(event)) != true) {
                                    // Regular chat has no lookup trace. Use only the closed validator facts;
                                    // never use the raw-evidence mode or serialize the scratch trace.
                                    searchValidation = trace?.lookupTrace ?: trace?.let { LookupSearchTrace() }
                                    ResponsesSearchProtocol.validateItem(item, searchValidation)
                                    check = ModelOutputItemDoneCheck.SEARCH_IDENTITY
                                    bindSearch(outputIndex(event), item.getString("id"))
                                    searchItem(item)
                                }
                            } catch (_: IllegalArgumentException) { throw ModelRequestException(ModelFailure.PROTOCOL) }
                        }
                        check = ModelOutputItemDoneCheck.REASONING
                        // Reuse the same immutable spelling in both indexes. Never materialize
                        // the raw image item for this purpose.
                        var unindexed: String? = null
                        // Unindexed, renamed summaries need the complete output to prove identity.
                        if (item.optString("type") != "reasoning" || outputIndex(event) != null ||
                            item.optString("id") in reasoningAliases || summaries.isEmpty())
                            summaryItem(item, outputIndex(event))
                        else {
                            val id = item.getString("id")
                            unindexed = ProtocolJson.encode(item, area = DmrArea.STREAM)
                            pendingReasoning[id] = unindexed
                        }
                        check = ModelOutputItemDoneCheck.OUTPUT_INDEX
                        val doneIndex = outputIndex(event)
                        val reasoningSlot = doneIndex?.takeIf { item.optString("type") == "reasoning" }
                        if (reasoningSlot != null) {
                            closedReasoning = if (!item.has("status") || item.opt("status") == "completed")
                                closedReasoning + reasoningSlot else closedReasoning - reasoningSlot
                        }
                        // Keep both raw snapshots when an empty terminal output is rebuilt from done events.
                        val doneKey = if (reasoningSlot != null && reasoningSlot in reusedReasoning) "#reasoning@$reasoningSlot"
                            else item.optString(if (item.optString("type") == "function_call") "call_id" else "id")
                                .takeIf { it.isNotBlank() }?.let { "${item.optString("type")}:$it" } ?: "#${doneItems.size}"
                        if (imageOutput != null && item.opt("type") == ResponsesImageOutput.TYPE) {
                            check = ModelOutputItemDoneCheck.IMAGE_RESULT
                            imageOutput.remember(item)
                        } else {
                            check = ModelOutputItemDoneCheck.ITEM_RETENTION
                            val raw = unindexed ?: ProtocolJson.encode(item, area = DmrArea.STREAM)
                            val entry = doneIndex to raw
                            val previous = doneItems.putIfAbsent(doneKey, entry)
                            lookupDone?.track(entry, previous)
                        }
                        if(item.getString("type")=="function_call") {
                            check = ModelOutputItemDoneCheck.TOOL_CALL
                            val value = call(item)
                            check = ModelOutputItemDoneCheck.TOOL_CONFIRMATION
                            val previous = calls.putIfAbsent(value.id.value, value)
                            if (previous != null) confirmCall(previous, value)
                            val slot = event.opt("output_index")
                            if (slot is Int && slot >= 0) callSlots.putIfAbsent(value.id.value, slot)
                        }
                    } catch (failure: Exception) {
                        if (trace != null && (failure is org.json.JSONException ||
                                failure is ModelRequestException && failure.failure == ModelFailure.PROTOCOL)) {
                            val search = searchValidation.takeIf { check == ModelOutputItemDoneCheck.SEARCH_VALIDATION }
                            val item = event.optJSONObject("item")
                            val fieldSet = search?.lastFieldCheck != null && search.lastFieldCheck == search.check
                            val missing = if (item != null && search?.check == LookupSearchTrace.Check.CALL_FIELDS)
                                ResponsesSearchProtocol.missingCallField(item) else null
                            trace.outputItemDone = ModelOutputItemDoneDiagnostic(terminalKind(item), check,
                                search?.check?.name?.let(outputItemSearchChecks::get),
                                missing?.let { ModelSearchCallField.valueOf(it.name) },
                                search?.missingFields?.takeIf { fieldSet }, search?.extraFields?.takeIf { fieldSet })
                        }
                        throw failure
                    }
                }
                "response.completed" -> {
                    val response=event.getJSONObject("response")
                    checkProtocol(response.getString("status")=="completed", ModelStreamIssue.RESPONSE_STATUS)
                    val reported=response.getJSONArray("output")
                    // An empty terminal list only adopts items that already completed in this stream;
                    // they pass every terminal check below exactly like a provider-supplied list.
                    // Indexed streams keep output_index order; relays may skip slots, but a text or
                    // reasoning item must keep its exact slot because identities are bound by index.
                    // Unindexed streams keep arrival order. Mixed or duplicated slots are not rebuilt.
                    val slots = doneItems.values.map { it.first }
                    val rebuilt = when {
                        lookupDone != null -> lookupDone.recover(reported, doneItems.values, calls.isEmpty(), reusedReasoning)
                        reported.length() != 0 || calls.isEmpty() -> null
                        slots.all { it == null } -> doneItems.values.map { it.second }
                        slots.none { it == null } && slots.distinct().size == slots.size ->
                            doneItems.values.sortedBy { it.first }.takeIf { sorted ->
                                sorted.withIndex().all { (position, entry) -> position == entry.first ||
                                    JSONObject(entry.second).optString("type") !in setOf("message", "reasoning") }
                            }?.map { it.second }
                        else -> null
                    }
                    val out = rebuilt?.let { items -> org.json.JSONArray(items.map(::JSONObject)) } ?: reported
                    val excluded: Set<Int>
                    try {
                        excluded = lookupDone?.excludeUnusableCalls(out, searchIds).orEmpty()
                        val messageIds = mutableMapOf<String, Int>()
                        for (i in 0 until out.length()) {
                            val item = out.getJSONObject(i)
                            if (imageOutput?.hosted == true) checkProtocol(item.optString("type") in setOf("message", "reasoning", ResponsesImageOutput.TYPE))
                            if (item.optString("type") == "message") {
                                checkTerminalId(ModelTerminalItemKind.MESSAGE, messageIds, item.optString("id"), i)
                            }
                            checkProtocol(out.getJSONObject(i).optString("type") != "function_call_output", ModelStreamIssue.TOOL_OUTPUT_ECHO)
                            if (i in excluded) continue
                            if (lookupDone == null && item.opt("type") == "web_search_call")
                                ResponsesSearchProtocol.projectChatCall(item)
                            if (lookupSources && item.opt("type") == "message") {
                                ResponsesSearchProtocol.projectLookupMessage(item, trace?.lookupTrace)
                            } else ResponsesSearchProtocol.validateItem(item, trace?.lookupTrace)
                        }
                    } catch (_: IllegalArgumentException) { throw ModelRequestException(ModelFailure.PROTOCOL) }
                    // Verify even excluded records against their original identities, before filtering.
                    lookupDone?.confirm(out, searchIds, ::sameJson)
                    val confirmed=linkedMapOf<String,ToolInvocation>()
                    for(i in 0 until out.length()) {
                        val item=out.getJSONObject(i)
                        if(item.getString("type")=="function_call") {
                            val value = call(item)
                            checkProtocol(confirmed.put(value.id.value, value) == null, ModelStreamIssue.TOOL_DUPLICATE_ID)
                        }
                    }
                    trace?.announcedToolCalls = calls.size
                    trace?.confirmedToolCalls = confirmed.size
                    trace?.matchedToolCalls = calls.keys.count { it in confirmed }
                    if (trace != null && calls.keys.any { it !in confirmed }) {
                        trace.terminalOutputCount = out.length()
                        val missingSlots = calls.keys.filter { it !in confirmed }.mapNotNull(callSlots::get)
                        trace.announcedSlotMin = missingSlots.minOrNull()
                        trace.announcedSlotMax = missingSlots.maxOrNull()
                        trace.terminalItemKinds = (0 until out.length()).asSequence()
                            .groupingBy { terminalKind(out.optJSONObject(it)) }.eachCount()
                        trace.unconfirmedSlotKinds = calls.keys.asSequence().filter { it !in confirmed }
                            .groupingBy { id -> callSlots[id]?.let { slot ->
                                val item = out.optJSONObject(slot)
                                if (item?.optString("type") == "function_call") ModelTerminalItemKind.DIFFERENT_FUNCTION_CALL
                                else terminalKind(item)
                            } ?: ModelTerminalItemKind.UNINDEXED }.eachCount()
                    }
                    calls.forEach { (id, value) -> confirmCall(value, confirmed[id]) }
                    calls.clear(); calls.putAll(confirmed)
                    usage=ProviderUsage.responses(response)
                    val finalReasoning = (0 until out.length()).map { it to out.getJSONObject(it) }
                        .filter { it.second.optString("type") == "reasoning" }
                    // Read all IDs before checking uniqueness, preserving JSON-shape error precedence.
                    val terminalReasoningIds = finalReasoning.map { it.second.getString("id") }
                    val seenReasoning = mutableMapOf<String, Int>()
                    terminalReasoningIds.forEachIndexed { position, id ->
                        val slot = finalReasoning[position].first
                        // Duplicate terminal IDs alone do not authorize a split. Require both indexed bindings.
                        val first = seenReasoning[id]
                        if (first == null || reusedReasoning[slot] != id ||
                            (reasoningIds[first] != id && reusedReasoning[first] != id))
                            checkTerminalId(ModelTerminalItemKind.REASONING, seenReasoning, id, slot)
                    }
                    // Indexed identities take precedence. For old gateways without indices,
                    // only a unique exact match among unmatched items in this response is usable.
                    finalReasoning.filter { (i, item) -> i in reasoningIds || item.optString("id") in reasoningAliases }
                        .forEach { (i, item) -> reasoningId(item.getString("id"), i) }
                    val unmatched = finalReasoning.filter { (_, item) -> item.getString("id") !in reasoningAliases }
                    val claimed = finalReasoning.mapNotNull { (i, _) -> reasoningIds[i] }.toSet()
                    val available = summaries.filterKeys { it !in claimed }
                    fun finalSummary(item: JSONObject): String? {
                        val values = item.optJSONArray("summary") ?: return null
                        return (0 until values.length()).mapNotNull { j -> values.optJSONObject(j)?.takeIf {
                            it.optString("type") == "summary_text"
                        }?.optString("text") }.joinToString("").takeIf { it.isNotBlank() }
                    }
                    if (unmatched.size == available.size) {
                        val plan = unmatched.map { (i, item) ->
                            val text = finalSummary(item)
                            val matches = available.filterValues { it.combined() == text }
                            val candidate = matches.keys.singleOrNull()?.takeIf { oldId ->
                                text != null && finalReasoning.count { finalSummary(it.second) == text } == 1 &&
                                    summaries.values.count { it.combined() == text } == 1 &&
                                    finalReasoning.none { it.second.getString("id") == oldId } &&
                                    reasoningIds.none { (slot, id) -> id == oldId && slot != i }
                            }
                            Triple(i, item.getString("id"), candidate)
                        }
                        if (plan.all { it.third != null } && plan.map { it.third }.distinct().size == plan.size) {
                            plan.forEach { (i, rawId, displayId) ->
                                reasoningAliases[rawId] = checkNotNull(displayId)
                                reasoningId(rawId, i)
                            }
                        }
                    }
                    val finalText = buildMap {
                        for (i in 0 until out.length()) {
                            val item = out.getJSONObject(i)
                            if (item.optString("type") == "message") put(i, item.getString("id") to fullText(item))
                        }
                    }
                    val displayIds = resolveTextIds(finalText)
                    for(i in 0 until out.length()) {
                        val item=out.getJSONObject(i)
                        if (item.optString("type") == "reasoning" && finalSummary(item) == null)
                            pendingReasoning[item.getString("id")]?.let { summaryItem(JSONObject(it), i) }
                        summaryItem(item, i)
                        if (i !in excluded) searchItem(item)
                        finalText[i]?.let { (id, full) ->
                            pendingText.remove(id)
                            val displayed = if (lookupSources) full else ResponsesSearchProtocol.displayText(item, full)
                            checkProtocol(displayed.length<=2_000_000, ModelStreamIssue.CONTENT_LIMIT)
                            sink(ModelEvent.TextFinal(displayIds[i] ?: id, displayed))
                        }
                    }
                    pendingText.forEach { (id, values) ->
                        val full = values.combined()
                        checkProtocol(full.length <= 2_000_000, ModelStreamIssue.CONTENT_LIMIT)
                        sink(ModelEvent.TextFinal(id, full))
                    }
                    pendingText.clear()
                    val terminalIds = seenReasoning.keys
                    pendingReasoning.filterKeys { it !in terminalIds }.values.forEach { summaryItem(JSONObject(it)) }
                    pendingReasoning.clear()
                    output=(0 until out.length()).mapNotNull {
                        if (it in excluded) return@mapNotNull null
                        val item = out.getJSONObject(it)
                        // Server video reads belong only to this turn. Never journal provider
                        // file handles, extracted frames or audio, nor run them as client tools.
                        if (item.opt("type") in setOf("video_read_call", "video_read_call_output",
                                "video_metadata_call", "video_metadata_call_output")) return@mapNotNull null
                        if (imageOutput != null && item.opt("type") == ResponsesImageOutput.TYPE) return@mapNotNull null
                        app.daiyu.android.model.images.FrozenMessageImagePlan.rejectRawImageNode(item)
                        ProtocolJson.encode(item, area = DmrArea.STREAM)
                    }
                    imageOutput?.finish(out, cancelled, sink)
                    // Tools become executable only after the whole successful terminal is valid.
                    calls.values.forEach { sink(ModelEvent.ToolReady(it)) }
                    // The terminal wire sequence is not ACKed before its derived tail events.
                    usage?.let(sink)
                    if (prefix != null) sink(ModelEvent.ProtocolOutput(prefix() + checkNotNull(output)))
                }
                "response.failed","error" -> {
                    trace?.lookupTrace?.streamExit = if (type == "error") LookupSearchTrace.StreamExit.ERROR
                        else LookupSearchTrace.StreamExit.FAILED
                    throw ProviderHttpFailure.event(
                        event.optJSONObject("response")?.optJSONObject("error") ?: event.optJSONObject("error") ?: event,
                        (reader as? ProviderRequestTrace.Reader)?.trace?.diagnosticRedactions.orEmpty(),
                        event.optString("request_id").takeIf(String::isNotBlank))
                }
                "response.incomplete" -> {
                    val reason = event.optJSONObject("response")?.optJSONObject("incomplete_details")?.optString("reason")
                    trace?.incompleteSignal = when (reason) {
                        "max_output_tokens" -> ModelIncompleteSignal.OUTPUT_LIMIT
                        "content_filter" -> ModelIncompleteSignal.CONTENT_FILTER
                        null, "" -> ModelIncompleteSignal.UNSPECIFIED
                        else -> ModelIncompleteSignal.OTHER
                    }
                    trace?.lookupTrace?.streamExit = when (reason) {
                        "max_output_tokens" -> LookupSearchTrace.StreamExit.OUTPUT_LIMIT
                        "content_filter" -> LookupSearchTrace.StreamExit.CONTENT_FILTER
                        else -> LookupSearchTrace.StreamExit.INCOMPLETE
                    }
                    if (summaryRequest && reason == "max_output_tokens" && calls.isEmpty() && searchIds.isEmpty()) {
                        val terminalItems = event.optJSONObject("response")?.optJSONArray("output")
                        if (terminalItems == null || (0 until terminalItems.length()).all {
                            terminalItems.optJSONObject(it)?.optString("type") in setOf("message", "reasoning")
                        }) throw ModelRequestException(ModelFailure.INCOMPLETE, ModelRequestDiagnostic(confirmedOutputLimit = true))
                    }
                    val texts = (parts + pendingText).map { (id, values) -> id to values.combined() }
                        .filter { it.second.isNotEmpty() }
                    if (!summaryRequest && reason == "max_output_tokens" && calls.isEmpty() && texts.isNotEmpty()) throw OutputLimitReached(texts)
                    throw ModelRequestException(ModelFailure.INCOMPLETE)
                }
            }
            if (base == null) { base = saved; startedNanos = nanoTime() }
            batch.forEach(::appendPending)
            advanceBatch(seq, key, if (deltaFrame) event.getString("delta").length else 0)
            } catch (failure: Exception) {
                if (failure !== deliveryFailure) {
                    restore(saved)
                    if (cancelled() || failure is InterruptedException || failure is java.util.concurrent.CancellationException) discardPending()
                    else {
                        flushPending()
                        poisoned = true
                    }
                }
                throw failure
            }
            output==null
        }
        flushPending()
        } catch (failure: Exception) {
            if (failure !== deliveryFailure) {
                if (failure is org.json.JSONException)
                    trace?.let { if (it.streamIssue == null) it.streamIssue = ModelStreamIssue.JSON_SHAPE }
                else if (failure is ModelRequestException && failure.failure == ModelFailure.PROTOCOL)
                    trace?.let { if (it.streamIssue == null) it.streamIssue = ModelStreamIssue.VALIDATION }
                if (cancelled() || failure is InterruptedException || failure is java.util.concurrent.CancellationException) discardPending()
                else flushPending()
            }
            throw failure
        }
        if(cancelled()) throw InterruptedException()
        return output ?: throw ModelRequestException(if (acknowledgedSink != null) ModelFailure.NETWORK else ModelFailure.INCOMPLETE, transportInterrupted = true)
        }
    }
}
