package app.daiyu.android.model

import app.daiyu.android.diagnostics.ReconnectAttemptLog
import app.daiyu.android.diagnostics.RuntimeDiagnostics
import app.daiyu.android.domain.*
import app.daiyu.android.model.generation.MediaOption
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Run via app_process with the paired APKs and a fresh, private directory. No live model or app data. */
object ItemIdentityDeviceCheck {
    private const val marker = "fixture-not-for-export"
    private fun item(type: String, id: String) = JSONObject().put("type", type).put("id", id).apply {
        if (type == "message") put("content", JSONArray())
    }
    private fun added(type: String, id: String, index: Int?) = JSONObject().put("type", "response.output_item.added")
        .put("item", item(type, id)).put("output_index", index)
    private fun delta(id: String, index: Int?) = JSONObject().put("type", "response.output_text.delta")
        .put("item_id", id).put("output_index", index).put("delta", "$marker-body")
    private fun completed(vararg items: JSONObject) = JSONObject().put("type", "response.completed")
        .put("response", JSONObject().put("status", "completed").put("output", JSONArray(items.toList())))
    private fun decode(trace: ProviderRequestTrace, frames: Array<out JSONObject>): List<String> {
        val sse = frames.joinToString("") { "data: $it\n\n" }
        return trace.reader(sse.byteInputStream()).use { reader ->
            ResponsesStream.readBuffered(reader, { false }, { check(it !is ModelEvent.ToolReady) })
        }
    }
    private fun rejected(vararg frames: JSONObject): ModelRequestException {
        val trace = ProviderRequestTrace()
        trace.headersReceived(200)
        val failure = try { decode(trace, frames); error("accepted invalid stream") }
            catch (failure: ModelRequestException) { providerTransportFailure(failure, false, trace) as ModelRequestException }
        check(failure.failure == ModelFailure.PROTOCOL && !failure.hasUnconfirmedTerminalTools)
        check(marker !in failure.diagnostic.toString() && marker !in failure.detailedMessage)
        check(trace.diagnostic(failure, ModelFailure.NETWORK).itemIdentity == null)
        return failure
    }
    private fun expect(failure: ModelRequestException, stage: ModelStreamStage, kind: ModelTerminalItemKind,
        reason: ModelItemIdentityReason, slot: Int?, previous: Int?, alias: Boolean = false,
        done: Boolean? = previous?.let { false }): ModelItemIdentityDiagnostic {
        val t = checkNotNull(failure.diagnostic?.transport)
        check(t.streamIssue == ModelStreamIssue.ITEM_IDENTITY && t.streamStage == stage)
        val d = checkNotNull(t.itemIdentity)
        check(d.kind == kind && d.reason == reason && d.outputIndex == slot && d.previousIndex == previous &&
            d.viaAlias == alias && d.previousIndexDone == done) { "unexpected closed fields: $d" }
        return d
    }

    private fun start(slot: Int) = added("reasoning", wire, slot)
    private val wire = "rs_$marker".padEnd(39, '0')
    private fun thinking(text: String, id: String = wire) = item("reasoning", id).put("summary",
        JSONArray().put(JSONObject().put("type", "summary_text").put("text", text)))
    private fun close(slot: Int, value: JSONObject) = JSONObject().put("type", "response.output_item.done")
        .put("output_index", slot).put("item", value)
    private fun part(slot: Int?, text: String) = JSONObject().put("type", "response.reasoning_summary_text.delta")
        .put("output_index", slot).put("item_id", wire).put("summary_index", 0).put("delta", text)
    private fun packets(frames: List<JSONObject>) = frames.joinToString("") { "data: $it\n\n" }.reader().buffered()

    // Same synthetic input on both APKs. No provider traffic or captured payloads.
    private fun compare(baseline: Boolean) {
        val first = thinking("first"); val second = thinking("second")
        val middle = (1..5).map { item("web_search_call", "web-$it").put("status", "completed")
            .put("action", JSONObject().put("type", "search").put("query", marker)) }
        val answer = item("message", "body").put("role", "assistant").put("content",
            JSONArray().put(JSONObject().put("type", "output_text").put("text", "answer")))
        val frames = listOf(start(0), part(0, "first"), close(0, first)) +
            middle.mapIndexed { i, value -> close(i + 1, value) } +
            listOf(start(6), part(6, "second"), close(6, second), completed(first, *middle.toTypedArray(), second, answer))
        if (baseline) {
            val info = expect(rejected(*frames.toTypedArray()), ModelStreamStage.OUTPUT_ITEM_START,
                ModelTerminalItemKind.REASONING, ModelItemIdentityReason.ID_REUSED, 6, 0, done = true)
            check(!info.idBlank && info.idLength == 39)
            return
        }
        val events = mutableListOf<ModelEvent>()
        val raw = ResponsesStream.readBuffered(packets(frames), { false }, events::add)
        val ticks = events.filterIsInstance<ModelEvent.ReasoningDelta>()
        check(ticks.map { it.text } == listOf("first", "second") && ticks.map { it.itemId }.distinct().size == 2)
        val finals = events.filterIsInstance<ModelEvent.ReasoningFinal>().takeLast(2)
        check(finals.map { it.itemId } == ticks.map { it.itemId } && finals.map { it.text } == ticks.map { it.text })
        check(events.filterIsInstance<ModelEvent.TextFinal>().single().text == "answer")
        check(events.none { it is ModelEvent.ToolReady })
        check(raw.size == 8 && listOf(0, 6).all { JSONObject(raw[it]).getString("id") == wire })
        check(raw.none { ticks.last().itemId in it })
    }

    private fun verifySplits() {
        val first = thinking("first"); val second = thinking("second")
        val begin = listOf(start(0), close(0, first), start(1))
        val call = item("function_call", "fc").put("call_id", "call").put("name", "fixture").put("arguments", "{}")
        val events = mutableListOf<ModelEvent>()
        val raw = ResponsesStream.readBuffered(packets(begin + listOf(part(1, "second"), close(1, second),
            close(2, call), completed())), { false }, events::add)
        check(raw.map { JSONObject(it).getString("id") } == listOf(wire, wire, "fc"))
        check(events.filterIsInstance<ModelEvent.ToolReady>().single().invocation.id.value == "call")
        events.clear()
        val repeated = begin + listOf(part(1, "second"), close(1, second), start(2), part(2, "third"),
            completed(first, thinking("", "renamed"), thinking("third")))
        ResponsesStream.readBuffered(packets(repeated), { false }, events::add)
        val finals = events.filterIsInstance<ModelEvent.ReasoningFinal>().takeLast(3)
        check(finals.map { it.itemId }.distinct().size == 3 && finals.map { it.text } == listOf("first", "second", "third"))
        val invalid = listOf(listOf(start(0), start(1)), begin + start(2), begin + part(null, "ambiguous"),
            listOf(start(0), close(0, first), part(1, "no start")), listOf(start(1), close(1, first), start(0)),
            listOf(start(0), close(0, first), part(null, "reopened"), start(1)),
            listOf(start(0), close(0, thinking("partial").put("status", "incomplete")), start(1)),
            listOf(start(0), close(0, first), added("web_search_call", "web", 1), start(1)),
            listOf(start(0), close(0, first), added("function_call", "fc", 1), start(1)),
            listOf(start(0), close(0, first), added("message", "body", 1), start(1)),
            listOf(start(0), close(0, first), start(2), completed(first, second)),
            begin + listOf(close(2, call), completed(first, second, thinking("unexpected"), call)))
        for (input in invalid) check(rejected(*input.toTypedArray()).diagnostic?.transport?.streamIssue == ModelStreamIssue.ITEM_IDENTITY)
    }

    private fun verifyReplay() {
        val first = thinking("first"); val second = thinking("second")
        val frames = listOf(start(0).put("response", JSONObject().put("id", "resp_fixture")), close(0, first),
            start(1), part(1, "second"), close(1, second), completed(first, second))
            .onEachIndexed { index, value -> value.put("sequence_number", index + 1) }
        for (rejectedSequence in listOf(2L, 3L, 4L, 5L, 6L)) {
            val state = ResponsesStream.State(bufferDeltas = true)
            val events = mutableListOf<ModelEvent>()
            try {
                state.read(packets(frames), { false }, acknowledgedSink = { batch ->
                    if (batch.checkpoint.sequence == rejectedSequence) ModelDeliveryAck.REJECTED
                    else { events += batch.events; ModelDeliveryAck.ACCEPTED }
                })
                error("batch should have been rejected")
            } catch (_: ModelDeliveryRejectedException) { check(state.acknowledgedSequence == rejectedSequence - 1) }
            var saved: TransportCheckpoint? = null
            state.read(packets(frames), { false }, acknowledgedSink = { batch ->
                events += batch.events; saved = batch.checkpoint; ModelDeliveryAck.ACCEPTED
            })
            val snapshot = JSONObject(checkNotNull(saved).decoderState)
            check(state.acknowledgedSequence == 6L && snapshot.getJSONArray("done_items").length() == 2)
            check(snapshot.getJSONObject("reused_reasoning").getString("1") == wire)
            val id = events.filterIsInstance<ModelEvent.ReasoningDelta>().single().itemId
            check(id != wire && events.filterIsInstance<ModelEvent.ReasoningFinal>().map { it.itemId } == listOf(wire, id, wire, id))
        }
    }

    @JvmStatic fun main(args: Array<String>) {
        val root = File(args.first()).canonicalFile
        check(root.name.startsWith("dy-identity-") && root.list()?.isEmpty() == true)
        val baseline = args.size == 2 && args[1] == "baseline"
        check(baseline || args.size == 1)
        compare(baseline)
        if (baseline) {
            root.resolve("result.txt").writeText("PASS baseline: REASONING ID_REUSED 0->6 prior done")
            return
        }
        verifySplits()
        verifyReplay()
        val start = ModelStreamStage.OUTPUT_ITEM_START
        val terminal = ModelStreamStage.RESPONSE_COMPLETED
        val rs = ModelTerminalItemKind.REASONING
        val web = ModelTerminalItemKind.WEB_SEARCH_CALL
        val msg = ModelTerminalItemKind.MESSAGE
        val a = "$marker-a"; val b = "$marker-b"; val c = "$marker-c"
        fun reasoning(id: String, i: Int) = added("reasoning", id, i)
        fun search(id: String, i: Int?) = added("web_search_call", id, i)
        // The diagnostic reports any done at that slot. Only a reasoning done permits reuse.
        val done = close(0, item("message", "other"))
        val tool = added("function_call", c, 1).apply {
            getJSONObject("item").put("name", "$marker-name").put("arguments", "$marker-arguments")
        }
        val primary = rejected(reasoning(a, 0), done, tool, delta(c, 2), reasoning(a, 3))
        val detail = expect(primary, start, rs, ModelItemIdentityReason.ID_REUSED, 3, 0, done = true)
        check(detail.idLength == a.length && !detail.idBlank)
        expect(rejected(reasoning(a, 1), reasoning(b, 1), reasoning(b, 3)), start, rs,
            ModelItemIdentityReason.ID_REUSED, 3, 1, alias = true)
        expect(rejected(reasoning(a, 0), reasoning(b, 1), reasoning(a, 1)), start, rs,
            ModelItemIdentityReason.BINDING_CONFLICT, 1, 0)
        expect(rejected(reasoning("", 0), reasoning("", 1)), start, rs,
            ModelItemIdentityReason.ID_REUSED, 1, 0).also { check(it.idBlank && it.idLength == 0) }
        expect(rejected(search(a, 2), search(b, 2)), start, web, ModelItemIdentityReason.INDEX_REBOUND, 2, null)
        expect(rejected(search(a, 2), search(a, 5)), start, web, ModelItemIdentityReason.ID_REUSED, 5, 2)
        expect(rejected(search(" ", null)), start, web, ModelItemIdentityReason.BLANK_ID, null, null)
        expect(rejected(search("x".repeat(201), 0)), start, web, ModelItemIdentityReason.ID_TOO_LONG, 0, null)
            .also { check(it.idLength == 201) }
        expect(rejected(search(a, 1), JSONObject().put("type", "response.web_search_call.searching")
            .put("item_id", b).put("output_index", 1)), ModelStreamStage.SEARCH_EVENT, web,
            ModelItemIdentityReason.INDEX_REBOUND, 1, null)
        expect(rejected(delta(a, 1), delta(a, 3)), ModelStreamStage.TEXT_DELTA, msg,
            ModelItemIdentityReason.ID_REUSED, 3, 1)
        expect(rejected(delta(a, null), delta(b, 1), delta(a, 1)), ModelStreamStage.TEXT_DELTA, msg,
            ModelItemIdentityReason.BINDING_CONFLICT, 1, null)
        for ((type, kind) in listOf("message" to msg, "reasoning" to rs)) {
            expect(rejected(completed(item(type, ""))), terminal, kind, ModelItemIdentityReason.BLANK_ID, 0, null)
            expect(rejected(completed(item(type, a), item("message", b), item(type, a))), terminal, kind,
                ModelItemIdentityReason.DUPLICATE_TERMINAL_ID, 2, 0)
        }
        val other = rejected(reasoning(a, -1))
        check(other.diagnostic?.transport?.streamIssue == ModelStreamIssue.INDEX_VALUE)
        check(other.diagnostic?.transport?.itemIdentity == null)
        val valid = ProviderRequestTrace()
        check(decode(valid, arrayOf(reasoning(a, 0), reasoning(b, 0), reasoning(b, 0),
            completed(item("reasoning", b)))).size == 1)
        check(valid.itemIdentity == null && valid.streamIssue == null)
        println("PASS identity: 15 classified failures, unrelated index failure and valid same-slot aliases")
        RuntimeDiagnostics.install(root)
        RuntimeDiagnostics.enabled = true
        try {
            RuntimeDiagnostics.begin(RuntimeDiagnostics.Stage.MODEL_REQUEST).end(primary)
            RuntimeDiagnostics.awaitWrites()
            RuntimeDiagnostics.begin(RuntimeDiagnostics.Stage.MODEL_REQUEST).end(other)
            RuntimeDiagnostics.awaitWrites()
            val reconnect = ReconnectAttemptLog("00000000-0000-0000-0000-000000000001", 0)
            reconnect.waiting(primary.failure, primary.diagnostic)
            reconnect.attach()!!.use {
                ReconnectAttemptLog.current()!!.sent(ModelRequestKind.POST)
                reconnect.failure(primary.failure, primary.diagnostic)
            }
            val video = checkNotNull(RuntimeDiagnostics.beginVideoChat(ProviderProtocol.RESPONSES, false,
                MediaOption("16:9", "720p", 5)))
            video.Request(ModelRequestKind.POST).failure(primary)
            RuntimeDiagnostics.awaitWrites()
            val retained = root.resolve("tool-unconfirmed.jsonl").readLines().map { JSONObject(it) }
            check(retained.size == 2 && !retained[1].has("item_identity"))
            fun rows(data: JSONArray) = (0 until data.length()).map { data.getJSONObject(it) }.filter { it.has("item_identity") }
            val runtime = rows(RuntimeDiagnostics.export()).single()
            val retries = rows(RuntimeDiagnostics.exportReconnects())
            check(retries.map { it.getString("step") } == listOf("WAITING_RETRY", "ATTEMPT_FAILED"))
            val videoFailure = rows(RuntimeDiagnostics.exportVideoChat()).single()
            for (row in listOf(retained.first(), runtime, videoFailure) + retries) {
                check(row.getString("stream_stage") == "OUTPUT_ITEM_START" && row.getString("stream_issue") == "ITEM_IDENTITY")
                val d = row.getJSONObject("item_identity")
                check(d.length() == 8 && d.getString("kind") == "REASONING" && d.getString("reason") == "ID_REUSED")
                check(d.getInt("output_index") == 3 && d.getInt("previous_index") == 0 && d.getBoolean("previous_index_done"))
                check(!d.getBoolean("via_alias") && !d.getBoolean("id_blank") && d.getInt("id_length") == a.length)
            }
            check(root.listFiles()!!.filter { it.isFile }.none { marker in it.readText() })
            RuntimeDiagnostics.enabled = false
            RuntimeDiagnostics.begin(RuntimeDiagnostics.Stage.MODEL_REQUEST).end(primary)
            RuntimeDiagnostics.awaitWrites()
            check(root.resolve("tool-unconfirmed.jsonl").readLines().size == 2)
            println("PASS retained/export/reconnect/video, disabled diagnostics and no fixture data in files")
        } finally {
            RuntimeDiagnostics.enabled = false
            RuntimeDiagnostics.clear()
        }
        root.resolve("result.txt").writeText("PASS split 0->6, same wire IDs, separate summaries, answer, " +
            "terminal rebuild, 3-way split, 12 guards, 5 ACK replays, 15 diagnostics, export/reconnect/video/privacy")
    }
}
