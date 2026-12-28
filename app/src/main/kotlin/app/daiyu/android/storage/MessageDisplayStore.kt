package app.daiyu.android.storage

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import app.daiyu.android.domain.*
import app.daiyu.android.model.LegacySearchDisplay
import org.json.JSONArray
import org.json.JSONObject

/** Disposable display projection. SQL triggers invalidate it even for import/direct SQL writers. */
internal object MessageDisplayStore {
    // Extra turns are speculative. The latest answered run and its trailing users
    // retain the full page budget even if that run alone is large.
    private const val NEIGHBOR_BYTES = 256L * 1024

    fun install(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS message_display(message_id TEXT PRIMARY KEY NOT NULL REFERENCES messages(id) ON DELETE CASCADE,payload TEXT NOT NULL)")
        db.execSQL("CREATE TRIGGER IF NOT EXISTS message_display_update BEFORE UPDATE ON messages BEGIN DELETE FROM message_display WHERE message_id=OLD.id OR message_id=NEW.id; END")
        db.execSQL("CREATE TRIGGER IF NOT EXISTS message_display_insert AFTER INSERT ON messages BEGIN DELETE FROM message_display WHERE message_id=NEW.id; END")
        db.execSQL("CREATE TRIGGER IF NOT EXISTS message_display_delete BEFORE DELETE ON messages BEGIN DELETE FROM message_display WHERE message_id=OLD.id; END")
    }

    fun read(db: SQLiteDatabase, conversation: ConversationId, before: Long, limit: Int, rebuildWindow: Boolean = true,
        latestRunOnly: Boolean = false, minimumTailRows: Int = 0, newer: Boolean = false,
        timing: RecentReadTiming? = null, verifiedSegments: JSONArray? = null,
        persistCache: Boolean = true, slice: HistoryDisplaySlice.Hit? = null,
        rememberSliceBytes: Long? = null): MessageDisplayWindow {
        check(db.inTransaction())
        val comparison = if (newer) ">" else "<"
        val order = if (newer) "ASC" else "DESC"
        // created_at is physically after protocol/history_segments. Even on a display
        // cache hit, asking SQLite for it can walk the overflow chain for all 50
        // candidates. Decide run membership and byte admission on the same snapshot
        // before touching the trailing fields of the selected rows only.
        val stamp = if (slice == null) "created_at" else slice.stamp?.toString() ?: "NULL"
        val fields = "status,$stamp,error IS NOT NULL,EXISTS(SELECT 1 FROM message_display WHERE message_id=messages.id)"
        // The indexed single-row caller already checked the physical revision in this
        // transaction. Charge its exact byte length, not the smaller display slice.
        // Old SQLite otherwise materializes the entire TEXT just to count it again.
        val measured = slice?.bytes ?: rememberSliceBytes?.takeIf { verifiedSegments != null && it >= 0L }
        val size = if (measured == null) ChatHistoryPayload.displayBytesSql(db) else {
            check(limit == 1 && !newer && !latestRunOnly && (slice == null || verifiedSegments === slice.tree))
            "length(CAST(blocks AS BLOB)) + $measured + coalesce(length(CAST(error AS BLOB)),0) + ${ChatHistoryPayload.ROW_OVERHEAD}"
        }
        val projection = if (latestRunOnly) "'',NULL,0,0,0" else "$fields,$size"
        timing?.startMetadata()
        val metadata = db.rawQuery("SELECT seq,id,run_id,role,$projection FROM messages WHERE conversation_id=? AND seq$comparison? ORDER BY seq $order LIMIT ?",
            arrayOf(conversation.value, before.toString(), limit.toString())).use { c ->
            buildList { while (c.moveToNext()) add(Metadata(c.getLong(0), c.getString(1), c.getString(2),
                c.getString(3), c.getString(4), if (c.isNull(5)) null else c.getLong(5), c.getInt(6) != 0, c.getInt(7) != 0, c.getLong(8))) }.let { if (newer) it else it.asReversed() }
        }
        timing?.scanned(metadata.size)
        // Keep the newest answered run and every later user row, not the entire page for an unanswered tail.
        val inScope = if (!latestRunOnly) metadata else {
            val assistant = metadata.indexOfLast { it.role == Message.ASSISTANT_ROLE }
            if (assistant < 0) metadata.withDisplaySizes(db, timing) else {
                val run = metadata[assistant].run
                var first = assistant
                while (first > 0 && metadata[first - 1].run == run) first--
                val requiredStart = first
                first = minOf(first, (metadata.size - minimumTailRows).coerceAtLeast(0))
                while (first > 0 && metadata[first - 1].run == metadata[first].run) first--
                val candidates = metadata.subList(first, metadata.size)
                val sized = candidates.withDisplaySizes(db, timing)
                // Admit contiguous whole turns from newest to oldest. Never skip a
                // heavy turn to show an older one, or charge the mandatory tail twice.
                var start = requiredStart - first
                var extra = NEIGHBOR_BYTES
                while (start > 0) {
                    var previous = start
                    val priorRun = sized[start - 1].run
                    while (previous > 0 && sized[previous - 1].run == priorRun) {
                        previous--
                        extra -= sized[previous].bytes
                    }
                    if (extra < 0) break
                    start = previous
                }
                sized.subList(start, sized.size)
            }
        }
        val nearest = if (newer) inScope else inScope.asReversed()
        timing?.startAdmission()
        val admitted = ChatHistoryPayload.page(db, nearest, { it.id }, { it.bytes })
            .let { if (newer) it else it.asReversed() }
        timing?.admitted()
        val ids = if (!latestRunOnly || admitted.isEmpty()) admitted else {
            val selected = admitted.associateBy { it.seq }
            val binds = admitted.joinToString(",") { "?" }
            val details = db.rawQuery("SELECT seq,$fields FROM messages WHERE seq IN ($binds)",
                admitted.map { it.seq.toString() }.toTypedArray()).use { cursor ->
                buildMap {
                    while (cursor.moveToNext()) {
                        val seq = cursor.getLong(0)
                        put(seq, selected.getValue(seq).copy(status = cursor.getString(1),
                            time = if (cursor.isNull(2)) null else cursor.getLong(2),
                            hasError = cursor.getInt(3) != 0, cached = cursor.getInt(4) != 0))
                    }
                }
            }
            admitted.map { details.getValue(it.seq) }
        }
        timing?.selected()
        check(ids.isNotEmpty() || inScope.isEmpty()) { "单条消息超出历史页面读取上限" }
        timing?.finishMetadata()
        // Reuse at most one bounded encoding slab for this page. It is never a SQL
        // witness and never attached to a retained window, revision or message.
        var encoder: CheckpointJsonWriter.MessageColumnText? = null
        fun payloadText(value: JSONObject, row: Metadata): String {
            if (row.bytes < SQLiteText.CHUNK_BYTES) return value.toString()
            val writer = encoder ?: CheckpointJsonWriter.MessageColumnText().also { encoder = it }
            return writer.writeDisplay(value)
        }
        val rows = ids.map { row ->
            if (Thread.currentThread().isInterrupted) throw java.util.concurrent.CancellationException()
            fun decodePayload(value: JSONObject): MessageDisplayRow {
                require(value.keys().asSequence().toSet() == setOf("version", "id", "conversation", "run", "blocks", "history", "projections"))
                val version = value.getInt("version")
                require(version in 3..4 && value.getString("id") == row.id &&
                    value.getString("conversation") == conversation.value && value.getString("run") == row.run)
                val history = value.getJSONArray("history")
                repeat(history.length()) { require(history.getJSONObject(it).getJSONArray("protocol").length() == 0) }
                val segments = MessageHistoryCodec.decode(history)
                val projections = value.getJSONArray("projections")
                val encodedBlocks = value.get("blocks")
                val blocks = when (encodedBlocks) {
                    is JSONArray -> {
                        val decoded = decodeBlocks(encodedBlocks)
                        // Oversized replies bypass compactBlocks and the disk cache. Share
                        // the validated history objects only for an exact ordered match;
                        // legacy projections may have separate coordinates for each copy.
                        if (row.bytes > ChatHistoryPayload.pageBudget && row.role == Message.ASSISTANT_ROLE &&
                            projections.length() == 0 && segments.isNotEmpty()) {
                            val ordered = segments.filter { it.role == Message.ASSISTANT_ROLE }.flatMap { it.blocks }
                            if (ordered == decoded) ordered else decoded
                        } else decoded
                    }
                    is String -> {
                        require(version == 4 && encodedBlocks == "assistant-history" && projections.length() == 0 &&
                            row.role == Message.ASSISTANT_ROLE && segments.any { it.role == Message.ASSISTANT_ROLE })
                        segments.filter { it.role == Message.ASSISTANT_ROLE }.flatMap { it.blocks }
                    }
                    else -> error("Invalid display blocks")
                }
                val addresses = mutableSetOf<Pair<Int, Int>>()
                repeat(projections.length()) { index ->
                    val projection = projections.getJSONObject(index)
                    require(projection.keys().asSequence().toSet() == setOf("segment", "block", "text", "boundaries"))
                    val segment = projection.getInt("segment")
                    val ordinal = projection.getInt("block")
                    require(addresses.add(segment to ordinal))
                    val source = if (segment == -1) blocks else segments[segment].blocks
                    require((if (segment == -1) row.role else segments[segment].role) == Message.ASSISTANT_ROLE)
                    val raw = source[ordinal] as MessageBlock.Text
                    require(LegacySearchDisplay.candidate(raw.text))
                    val text = projection.getString("text")
                    val offsets = projection.getJSONArray("boundaries")
                    val coordinates = app.daiyu.android.MarkdownSourceCoordinates.from(
                        (0 until offsets.length()).map { offsets.getInt(it) }, text.length)
                    LegacySearchDisplay.remember(raw, text, coordinates)
                }
                return MessageDisplayRow(MessageId(row.id), conversation, RunId(row.run), row.role,
                    blocks.map(LegacySearchDisplay::display), RunStatus.valueOf(row.status),
                    if (row.hasError) SQLiteText.read(db, "messages", "error", "id", row.id) else null, row.time,
                    segments.map { MessageDisplaySegment(it.messageId, it.role, it.blocks.map(LegacySearchDisplay::display),
                        it.createdAt, it.reportedReasoning, coordinateBlocks = it.blocks) }, coordinateBlocks = blocks)
            }
            // On a failed window validation the second pass must ignore *all* cached
            // rows, even if this snapshot cannot evict them from the database.
            val hit = if (!row.cached || !rebuildWindow) null else try {
                val value = requireNotNull(SQLiteText.withReader(db, "message_display", "payload", "message_id", row.id) { source ->
                    val reader = JsonReader(source).apply { strictness = Strictness.STRICT }
                    (jsonValue(reader) as JSONObject).also { require(reader.peek() == JsonToken.END_DOCUMENT) }
                })
                val projection = decodePayload(value)
                if (persistCache && value.getInt("version") == 3 && compactBlocks(value, projection)) {
                    db.update("message_display", ContentValues().apply { put("payload", payloadText(value, row)) },
                        "message_id=?", arrayOf(row.id))
                }
                projection
            } catch (cancelled: java.util.concurrent.CancellationException) { throw cancelled }
              catch (cancelled: android.os.OperationCanceledException) { throw cancelled }
              catch (_: Exception) {
                  if (persistCache) db.delete("message_display", "message_id=?", arrayOf(row.id))
                  null
              }
            val projection = hit ?: run {
                // Ordinary rows still skip protocols. Only exact legacy candidates need raw evidence.
                val segments = verifiedSegments?.also {
                    check(limit == 1 && ids.size == 1 && row.seq + 1 == before)
                    NearDisplaySegments.onReuse?.invoke()
                }
                    ?: requireNotNull(SQLiteText.readSegments(db, row.id, row.bytes, null) { stripProtocols(it) })
                if (rememberSliceBytes != null && verifiedSegments != null && slice == null && persistCache &&
                    row.status == RunStatus.COMPLETED.name && row.role == Message.ASSISTANT_ROLE) {
                    HistoryDisplaySlice.remember(db, row.id, rememberSliceBytes, row.time, segments)
                }
                val blocks = matchingOwnerBlocks(db, row, segments)
                    ?: JSONArray(requireNotNull(SQLiteText.read(db, "messages", "blocks", "id", row.id)))
                val projections = JSONArray()
                if (hasCandidate(row.role, blocks)) {
                    val raw = SQLiteText.read(db, "messages", "protocol", "id", row.id)
                    val protocol = try { raw?.let(::JSONArray) } catch (_: Exception) { null }
                    if (protocol != null) repairBlocks(row.role, blocks, protocol, projections, -1)
                }
                repairHistory(db, row.id, segments, projections)
                val value = envelope(row.id, conversation.value, row.run, blocks, segments, projections)
                val projection = decodePayload(value)
                // Avoid a second multi-MiB JSON encoding and cache write for
                // an exceptional row. The projected archive headers can still be cached.
                if (!persistCache || row.bytes > ChatHistoryPayload.pageBudget) return@run projection
                compactBlocks(value, projection)
                val payload = payloadText(value, row)
                check(db.insertOrThrow("message_display", null, ContentValues().apply {
                    put("message_id", row.id); put("payload", payload)
                }) != -1L)
                projection
            }
            // Keep frozen reply metadata outside the disposable body cache. Resolve it only for
            // the bounded page and in the same read transaction, without hydrating full messages.
            val identity = if (projection.role == Message.ASSISTANT_ROLE)
                AssistantReplyIdentities.read(db, conversation, projection.runId, projection.id) else null
            timing?.row(hit != null)
            row.seq to if (identity == null) projection else projection.copy(assistantIdentity = identity)
        }
        val earlier = if (!newer && before == Long.MAX_VALUE && (latestRunOnly || limit == ChatHistoryPayload.MAX_ROWS))
            RecentSupplementOrder.display(db, conversation, rows) else emptySet()
        return try { MessageDisplayWindow(rows, deferredRows = metadata.size - ids.size, earlierSupplementKeys = earlier) } catch (invalid: IllegalArgumentException) {
            if (!rebuildWindow) throw invalid
            if (persistCache) ids.forEach { db.delete("message_display", "message_id=?", arrayOf(it.id)) }
            timing?.apply { finishUs += lap() }
            read(db, conversation, before, limit, rebuildWindow = false, latestRunOnly = latestRunOnly,
                minimumTailRows = minimumTailRows, newer = newer, timing = timing, persistCache = persistCache)
        }
    }

    // A large tool result can occur in both columns. Compare the entire original
    // blocks column (including escapes and EOF) to the one same-owner segment.
    // This tree is only an input to the two independent display decoders. Never
    // use the protocol-stripped segment to prove provider or action history.
    private fun matchingOwnerBlocks(db: SQLiteDatabase, row: Metadata, segments: JSONArray): JSONArray? {
        if (row.bytes < SQLiteText.CHUNK_BYTES || row.role != Message.ASSISTANT_ROLE ||
            row.status == RunStatus.RUNNING.name || segments.length() != 1) return null
        val segment = segments.getJSONObject(0)
        if (segment.opt("role") != row.role || segment.opt("message_id") != row.id) return null
        val blocks = segment.getJSONArray("blocks")
        // A long tool receipt is often surrounded by narration. Don't load a
        // second full String / JSONArray for that column just because the large
        // value isn't the only block. The threshold only selects candidates;
        // equality below is for the entire array including all short siblings.
        if (blocks.length() !in 1..MessageHistoryCodec.MAX_BLOCKS) return null
        var candidate = false
        for (i in 0 until blocks.length()) {
            val block = blocks.optJSONObject(i) ?: return null
            val field = when (block.opt("type")) { "text" -> "text"; "tool" -> "result"; else -> return null }
            if (((block.opt(field) as? String)?.length ?: 0) >= 64 * 1024) candidate = true
        }
        if (!candidate) return null
        fun active() {
            if (CheckpointInterrupt.shouldCancel()) throw java.util.concurrent.CancellationException()
        }
        val writer = CheckpointJsonWriter(maxEntries = 0, retainUtf8Fragments = false)
        val exact = SQLiteText.withUtf8Bytes(db, "messages", "blocks", "id", row.id, ::active) {
            writer.matchesUtf8(blocks, it, ::active)
        }
        active()
        return blocks.takeIf { exact == true }
    }

    private fun envelope(id: String, conversation: String, run: String, blocks: JSONArray, history: JSONArray,
        projections: JSONArray) = JSONObject().put("version", 4).put("id", id).put("conversation", conversation).put("run", run)
            .put("blocks", blocks).put("history", history).put("projections", projections)

    private fun compactBlocks(value: JSONObject, row: MessageDisplayRow): Boolean {
        if (row.role != Message.ASSISTANT_ROLE || value.getJSONArray("projections").length() != 0 ||
            row.segments.none { it.role == Message.ASSISTANT_ROLE }) return false
        val historyBlocks = row.segments.filter { it.role == Message.ASSISTANT_ROLE }.flatMap { it.coordinateBlocks }
        if (row.coordinateBlocks != historyBlocks) return false
        // A validated exact duplicate can refer to the already stored, ordered assistant history.
        value.put("version", 4).put("blocks", "assistant-history")
        return true
    }

    private data class Metadata(val seq: Long, val id: String, val run: String, val role: String,
        val status: String, val time: Long?, val hasError: Boolean, val cached: Boolean, val bytes: Long)

    private fun List<Metadata>.withDisplaySizes(db: SQLiteDatabase, timing: RecentReadTiming?): List<Metadata> {
        if (isEmpty()) return this
        timing?.startSizes()
        val placeholders = joinToString(",") { "?" }
        val bytes = db.rawQuery("SELECT id,${ChatHistoryPayload.displayBytesSql(db)} FROM messages WHERE id IN ($placeholders)",
            map { it.id }.toTypedArray()).use { c ->
            buildMap { while (c.moveToNext()) put(c.getString(0), c.getLong(1)) }
        }
        timing?.sized(bytes.size)
        return map { it.copy(bytes = bytes.getValue(it.id)) }
    }

    private fun hasCandidate(role: String, blocks: JSONArray): Boolean = role == Message.ASSISTANT_ROLE &&
        (0 until blocks.length()).any { index -> blocks.getJSONObject(index).let {
            it.optString("type") == "text" && LegacySearchDisplay.candidate(it.optString("text"))
        } }

    private fun repairBlocks(role: String, blocks: JSONArray, protocol: JSONArray, projections: JSONArray, segment: Int) {
        try {
            val original = decodeBlocks(blocks)
            LegacySearchDisplay.project(role, original, (0 until protocol.length()).map { protocol.getString(it) })
            original.forEachIndexed { index, block ->
                LegacySearchDisplay.projection(block)?.let { projection ->
                    projections.put(JSONObject().put("segment", segment).put("block", index)
                        .put("text", projection.display.text).put("boundaries", JSONArray(projection.coordinates.values())))
                }
            }
        } catch (cancelled: java.util.concurrent.CancellationException) { throw cancelled }
          catch (_: Exception) { /* Unprovable legacy records retain their stored display. */ }
    }

    private fun repairHistory(db: SQLiteDatabase, id: String, segments: JSONArray, projections: JSONArray) {
        val candidates = (0 until segments.length()).filter { index -> segments.getJSONObject(index).let {
            hasCandidate(it.getString("role"), it.getJSONArray("blocks"))
        } }.toSet()
        if (candidates.isEmpty()) return
        SQLiteText.withReader(db, "messages", "history_segments", "id", id) { source ->
            val reader = JsonReader(source).apply { strictness = Strictness.STRICT }
            reader.beginArray()
            var index = 0
            while (reader.hasNext()) {
                if (index !in candidates) reader.skipValue() else {
                    reader.beginObject()
                    while (reader.hasNext()) {
                        if (reader.nextName() == "protocol") {
                            val protocol = jsonValue(reader) as? JSONArray
                            val segment = segments.getJSONObject(index)
                            if (protocol != null) repairBlocks(segment.getString("role"), segment.getJSONArray("blocks"), protocol, projections, index)
                        } else reader.skipValue()
                    }
                    reader.endObject()
                }
                index++
            }
            reader.endArray()
            require(reader.peek() == JsonToken.END_DOCUMENT)
        }
    }

    // Keep the provider strings out of the display tree. The platform reader can
    // still materialize long escaped values while skipping them. Use the same
    // strict streaming reader as the archive index, including on cache rebuilds.
    internal fun stripProtocols(source: java.io.Reader, budget: NearDisplaySegments.Budget? = null): JSONArray {
        val reader = JsonReader(source).apply { strictness = Strictness.STRICT }
        val result = JSONArray()
        reader.beginArray()
        while (reader.hasNext()) {
            val segment = JSONObject()
            reader.beginObject()
            while (reader.hasNext()) {
                val name = reader.nextName()
                if (budget != null) require(!segment.has(name))
                if (name == "protocol") {
                    if (budget == null) reader.skipValue() else budget.protocol { reader.skipValue() }
                    segment.put(name, JSONArray())
                }
                else segment.put(name, jsonValue(reader))
            }
            reader.endObject()
            result.put(segment)
        }
        reader.endArray()
        require(reader.peek() == JsonToken.END_DOCUMENT)
        return result
    }

    private fun jsonValue(reader: JsonReader, depth: Int = 0): Any {
        if (Thread.currentThread().isInterrupted) throw java.util.concurrent.CancellationException()
        require(depth <= 16) { "Invalid display JSON depth" }
        return when (reader.peek()) {
            JsonToken.BEGIN_ARRAY -> JSONArray().apply {
                reader.beginArray(); while (reader.hasNext()) put(jsonValue(reader, depth + 1)); reader.endArray()
            }
            JsonToken.BEGIN_OBJECT -> JSONObject().apply {
                reader.beginObject(); while (reader.hasNext()) put(reader.nextName(), jsonValue(reader, depth + 1)); reader.endObject()
            }
            JsonToken.STRING -> reader.nextString()
            JsonToken.NUMBER -> reader.nextString().let { it.toLongOrNull() ?: it.toDouble() }
            JsonToken.BOOLEAN -> reader.nextBoolean()
            JsonToken.NULL -> { reader.nextNull(); JSONObject.NULL }
            else -> error("Invalid display JSON")
        }
    }

    private fun decodeBlocks(value: JSONArray): List<MessageBlock> = (0 until value.length()).map { index ->
        val block = value.getJSONObject(index)
        fun text(name: String) = block.get(name) as? String ?: error("Invalid display text")
        when (text("type")) {
            "text" -> {
                require(block.keys().asSequence().toSet() == setOf("type", "item", "text"))
                MessageBlock.Text(text("item"), text("text"))
            }
            "video" -> MessageVideoBlockCodec.decodeBlock(block)
            "image" -> MessageImageReferenceCodec.decodeBlock(block)
            "tool" -> {
                require(block.keys().asSequence().toSet() == setOf("type", "id", "name", "arguments", "result"))
                MessageBlock.Tool(ToolInvocation(ToolCallId(text("id")), text("name"), text("arguments")),
                    if (block.isNull("result")) null else text("result"))
            }
            else -> error("Unknown display block")
        }
    }
}
