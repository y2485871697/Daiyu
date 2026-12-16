package app.daiyu.android.storage

import android.database.sqlite.SQLiteDatabase
import app.daiyu.android.context.ContextMessageColumns
import app.daiyu.android.context.ContextService
import app.daiyu.android.context.DatabaseTransactions
import app.daiyu.android.context.readJsonValue
import app.daiyu.android.domain.*
import app.daiyu.android.media.NativeScreenImage
import app.daiyu.android.model.MessagesRequest
import app.daiyu.android.model.ScreenToolImageInput
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import org.json.JSONObject

/** Host-only, after the soak. Paired single-reader controls, never in a production APK. */
internal class CloudHistoryAllocation(private val count: () -> Long) {
    private val bytes = linkedMapOf<String, Long>()
    private val ns = linkedMapOf<String, Long>()

    private inline fun <T> sample(key: String, work: () -> T): T {
        val before = count()
        val start = System.nanoTime()
        val result = work()
        val elapsed = System.nanoTime() - start
        val delta = count() - before
        check(delta >= 0 && elapsed >= 0)
        bytes[key] = bytes.getOrDefault(key, 0L) + delta
        ns[key] = ns.getOrDefault(key, 0L) + elapsed
        return result
    }

    fun run(db: SQLiteDatabase, id: ConversationId) {
        // Round zero warms the probes. The unmodified service is the reference,
        // not an estimate from the sum of isolated operations.
        for (round in 0..3) {
            bytes.clear(); ns.clear()
            val reference = sample("service") { ContextService.read(db, id) }
            check(reference.size == 6)
            DatabaseTransactions { db }.run {
                val scratch = HistoryStringReader.Scratch()
                val proof = ContextMessageColumns.Proof()
                var previous = emptyList<MessageHistorySegment>()
                val adjacentProof = ContextMessageColumns.Proof()
                val adjacentScratch = HistoryStringReader.Scratch()
                val rebuilt = reference.map { row ->
                    val key = row.id.value
                    val receipt = ScreenHistoryReceiptReuse(maxEntries = 1)
                    val segments = sample("history") {
                        checkNotNull(SQLiteText.withReader(db, "messages", "history_segments", "id", key) {
                            MessageHistoryCodec.read(it, receipt, scratch)
                        })
                    }
                    val copyReceipt = ScreenHistoryReceiptReuse(maxEntries = 1)
                    val actual = sample("adjacent_history") {
                        if (previous.isEmpty()) checkNotNull(SQLiteText.withReader(db, "messages", "history_segments", "id", key) {
                            MessageHistoryCodec.read(it, copyReceipt, adjacentScratch)
                        }) else checkNotNull(ContextMessageColumns(db, key, null, previous, adjacentProof).adjacentHistory(copyReceipt))
                    }
                    check(actual == segments && actual !== previous && copyReceipt.validationCalls == 1L)
                    previous = actual
                    val columns = ContextMessageColumns(db, key, null, segments)
                    val protocol = sample("protocol") { columns.protocol() }
                    val blocks = sample("blocks") { columns.blocks() }
                    val direct = ContextMessageColumns(db, key, null, segments, proof)
                    val proofItems = sample("sql_protocol") { direct.protocol() }
                    val proofBlocks = sample("sql_blocks") { direct.blocks() }
                    check(proofItems == protocol && proofItems.last() === protocol.last())
                    check(proofBlocks == blocks && (proofBlocks.single() as MessageBlock.Tool).result ===
                        (blocks.single() as MessageBlock.Tool).result)
                    val copy = row.copy(historySegments = segments, protocolItems = protocol, blocks = blocks)
                    sample("owner") { MessageHistoryCodec.validate(copy, receipt) }
                    check(copy == row && receipt.validationCalls == 1L && receipt.hits == 1L)
                    check(protocol.last() === segments.single().protocolItems.last())
                    check((blocks.single() as MessageBlock.Tool).result ===
                        (segments.single().blocks.single() as MessageBlock.Tool).result)
                    scratch.previous(copy)
                    copy
                }
                check(rebuilt.zipWithNext().all { (a,b) ->
                    a !== b && a.id != b.id && a.protocolItems !== b.protocolItems &&
                        a.protocolItems.last() === b.protocolItems.last() &&
                        (a.blocks.single() as MessageBlock.Tool).result === (b.blocks.single() as MessageBlock.Tool).result
                })
                sample("sequence") { MessageHistory.validate(rebuilt) }
                check(rebuilt == reference)
                check(scratch.completedLongStrings == 2 * rebuilt.size)
                // Independent, overlapping controls. Do not subtract or add them
                // to the full read. No partially validated result escapes the test.
                reference.forEach { row -> controls(db, row) }
            }
            if (round > 0) check(bytes.getValue("adjacent_history") < bytes.getValue("history"))
            if (round > 0) check(bytes.getValue("history") < bytes.getValue("reference_history"))
            if (round > 0) check(bytes.getValue("metadata") < bytes.getValue("materialized_metadata"))
            if (round > 0) check(bytes.getValue("proven_envelope") < bytes.getValue("envelope"))
            if (round > 0) bytes.forEach { (key, value) ->
                println("HISTORY_PROBE round=$round rows=${reference.size} phase=$key bytes=$value ns=${ns.getValue(key)}")
            }
        }
    }

    private fun scalarCount(text: String, limit: Long): Long {
        require(limit >= 0)
        var count = 0L
        var index = 0
        while (index < text.length) {
            val char = text[index++]
            count += when {
                char < '\u0080' -> 1
                char < '\u0800' -> 2
                char.isHighSurrogate() && index < text.length && text[index].isLowSurrogate() -> { index++; 4 }
                char.isSurrogate() -> 1 // UTF-8 encoder replaces an unpaired surrogate with '?'.
                else -> 3
            }
            require(count <= limit) { "备份超过字节上限" }
        }
        return count
    }

    private fun controls(db: SQLiteDatabase, row: Message) {
        val key = row.id.value
        val segment = row.historySegments.single()
        val items = segment.protocolItems
        val tool = segment.blocks.single() as MessageBlock.Tool
        val result = checkNotNull(tool.result)
        val limit = 4L * 1024 * 1024
        val wire = items.last()
        fun baseline() = sample("scalar_count") { scalarCount(result, limit) + scalarCount(wire, limit) }
        fun current() = sample("run_count") {
            app.daiyu.android.context.Utf8Payload.byteCount(result, limit) +
                app.daiyu.android.context.Utf8Payload.byteCount(wire, limit)
        }
        val oldFirst = row.id.value.last().digitToInt() % 2 == 0
        if (oldFirst) check(baseline() == current()) else check(current() == baseline())
        val original = sample("reference_history") {
            checkNotNull(SQLiteText.withReader(db, "messages", "history_segments", "id", key) { input ->
                val reader = JsonReader(input).apply { strictness = Strictness.STRICT }
                reader.beginArray()
                val obj = readJsonValue(reader, 0, Int.MAX_VALUE) as JSONObject
                reader.endArray()
                check(reader.peek() == JsonToken.END_DOCUMENT)
                MessageHistoryCodec.decode(org.json.JSONArray().put(obj), ScreenHistoryReceiptReuse(maxEntries = 1))
            })
        }
        check(original == row.historySegments)
        val parsed = sample("history_json") {
            checkNotNull(SQLiteText.withReader(db, "messages", "history_segments", "id", key) { input ->
                val reader = JsonReader(input).apply { strictness = Strictness.STRICT }
                reader.beginArray()
                val obj = readJsonValue(reader, 0, Int.MAX_VALUE) as JSONObject
                reader.endArray()
                check(reader.peek() == JsonToken.END_DOCUMENT)
                obj
            })
        }
        check(parsed.getJSONArray("protocol").getString(1) == items.last())
        val length = sample("history_stream") {
            checkNotNull(SQLiteText.withReader(db, "messages", "history_segments", "id", key) { input ->
                val buffer = CharArray(8192)
                var chars = 0L
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    chars += n
                }
                chars
            })
        }
        check(length >= items.last().length.toLong() + result.length)
        check(sample("receipt") { ScreenToolImageInput.boundedHistoryReceipt(items, segment.blocks, 1) })
        val objects = sample("envelope") { items.map { MessagesRequest.jsonObject(it) } }
        check(objects.last().getString("output") == result)
        val proven = sample("proven_envelope") {
            items.mapIndexed { i, item ->
                if (i == 1) ScreenToolImageInput.historyResultObject(item, segment.blocks)
                else MessagesRequest.jsonObject(item)
            }
        }
        check(proven.last().getString("output") === result)
        objects.indices.forEach { i ->
            val keys = objects[i].keys().asSequence().toSet()
            check(keys == proven[i].keys().asSequence().toSet())
            check(keys.all { objects[i].get(it) == proven[i].get(it) })
        }
        val metadata = sample("metadata") {
            NativeScreenImage.verifiedInlineMetadata(tool.invocation.name, tool.invocation.arguments, result)
        }
        val materialized = sample("materialized_metadata") {
            NativeScreenImage.materializedInlineMetadata(tool.invocation.name, tool.invocation.arguments, result)
        }
        check(!metadata.isNullOrEmpty() && materialized == metadata)
    }
}
