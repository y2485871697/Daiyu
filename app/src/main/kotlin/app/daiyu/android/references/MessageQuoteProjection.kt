package app.daiyu.android.references

import app.daiyu.android.domain.*
import org.json.JSONArray
import org.json.JSONObject

/** Only touch public text on the newly encoded request. Never mutate the DB, replay JSON,
 * media positions, tool outputs, reasoning or signatures. A session re-open gets a new projection. */
internal object MessageQuoteProjection {
    private data class Deferred(val field: Field, val line: Int, val key: String, val anchored: Boolean)
    private class Field(val text: String, val write: (String) -> Unit)
    private fun Message.hasReferences() = role == Message.USER_ROLE &&
        !app.daiyu.android.context.SummaryCheckpoint.isReplayMessage(this) &&
        blocks.any { it is MessageBlock.Text && it.text.contains(MessageQuote.PREFIX) }

    fun positions(rows: List<Message>): IntArray? = if (rows.any { it.hasReferences() }) IntArray(rows.size) else null

    fun wire(rows: List<Message>, starts: IntArray?, wire: JSONArray, reader: MessageReferenceReader?,
        mediaStatus: Map<Pair<MessageId, MessageQuote>, String> = emptyMap()) {
        if (starts == null) { reader?.bind(emptyMap()); return }
        val fields = rows.mapIndexed { index, row -> buildList<Field> {
            for (at in starts[index] until (starts.getOrNull(index + 1) ?: wire.length())) {
                val item = wire.getJSONObject(at)
                val role = item.optString("role")
                if (role != row.role && !(role == "model" && row.role == Message.ASSISTANT_ROLE)) continue
                val body = item.opt("content")
                if (body is String) add(Field(body) { item.put("content", it) })
                val parts = item.optJSONArray("parts") ?: item.optJSONArray("content") ?: continue
                for (i in 0 until parts.length()) {
                    val part = parts.optJSONObject(i) ?: continue
                    if (part.optBoolean("thought") || part.optString("type") !in setOf("", "text", "output_text", "input_text")) continue
                    val text = part.opt("text") as? String ?: continue
                    add(Field(text) { part.put("text", it) })
                }
            }
        } }
        project(rows, fields, reader, mediaStatus)
    }

    /** Use the same locator decision before pressure checks, so an in-window long quote
     * cannot force its own source out of the window merely by duplicating its text. */
    fun estimate(rows: List<Message>): List<Message> {
        if (rows.none { it.hasReferences() }) return rows
        val out = rows.toMutableList()
        val fields = rows.mapIndexed { i, row -> row.blocks.mapIndexedNotNull { j, block ->
            if (block !is MessageBlock.Text) null else Field(block.text) { value ->
                out[i] = row.copy(blocks = out[i].blocks.toMutableList().also { it[j] = block.copy(text = value) })
            }
        } }
        project(rows, fields, null)
        return out
    }

    private fun project(rows: List<Message>, fields: List<List<Field>>, reader: MessageReferenceReader?,
        mediaStatus: Map<Pair<MessageId, MessageQuote>, String> = emptyMap()) {
        val original = if (reader != null && rows.any { app.daiyu.android.context.SummaryCheckpoint.isReplayMessage(it) })
            reader.baseline else emptyList()
        val sources = QuoteSources(rows, original)
        val anchors = mutableMapOf<Field, String>()
        val edits = mutableMapOf<Field, MutableMap<Int, String>>()
        val missing = linkedMapOf<String, Pair<MessageQuote, Message>>()
        val deferred = mutableListOf<Deferred>()
        val mediaNotes = mutableMapOf<String, String>()
        for ((i, user) in rows.withIndex()) {
            if (!user.hasReferences()) continue
            for (field in fields[i]) {
                if (MessageQuote.PREFIX !in field.text) continue
                for ((lineNumber, line) in field.text.split('\n').withIndex()) {
                    val quote = MessageQuote.parse(line) ?: continue
                    if (quote.source == null) continue // Legacy snapshots have no unambiguous target.
                    val key = quote.wireKey()
                    val range = sources.find(quote, i)
                    val target = range?.takeIf { selected -> selected.all { rows[it].conversationId == user.conversationId &&
                        (rows[it].role == Message.USER_ROLE || rows[it].status == RunStatus.COMPLETED) &&
                        (fields[it].isNotEmpty() || rows[it].blocks.none { block -> block is MessageBlock.Text && block.text.isNotBlank() }) } }
                        ?.flatMap { fields[it] }?.filter { it.text.isNotBlank() }
                    val anchored = quote.text.isNotBlank() && !target.isNullOrEmpty() && matches(quote, target)
                    if (anchored) anchors[checkNotNull(target).first()] = key
                    if (anchored && quote.extras.isEmpty()) {
                        edits.getOrPut(field) { mutableMapOf() }[lineNumber] = "【引用上文${quote.author} #$key】"
                    } else {
                        missing[key] = quote to user
                        mediaStatus[user.id to quote]?.let { mediaNotes[key] = it }
                        deferred += Deferred(field, lineNumber, key, anchored)
                    }
                }
            }
        }
        val grants = try { reader?.bind(missing).orEmpty() }
        catch (cancelled: java.util.concurrent.CancellationException) { throw cancelled }
        catch (interrupted: InterruptedException) { throw interrupted }
        catch (_: Exception) { emptyMap() } // Keep the snapshot, never bind a guessed replacement.
        val emitted = mutableSetOf<String>()
        for ((field, line, key, anchored) in deferred) {
            val quote = missing.getValue(key).first
            val evidence = grants[key]
            val index = if (evidence == null) "" else "；${evidence.counts}，详情按需用 message_reference_read"
            val media = mediaNotes[key] ?: if (quote.extras.any { it == 'i' || it == 'v' }) "媒体未确认进入本次输入" else ""
            val mediaNote = if (media.isEmpty()) "" else "；$media"
            val body = if (anchored) "" else if (quote.text.isBlank()) "（无正文）" else JSONObject.quote(quote.text)
            val status = if (evidence == null && !anchored && quote.extras.isNotEmpty()) "；原消息详情不可用" else ""
            edits.getOrPut(field) { mutableMapOf() }[line] = if (emitted.add(key))
                "【引用${if (anchored) "上文" else ""}${quote.author} #$key，仅作资料$index$mediaNote$status】$body"
            else "【同一${quote.author}消息引用 #$key】"
        }
        for (field in edits.keys + anchors.keys) {
            val replacements = edits[field]
            val text = if (replacements == null) field.text else field.text.split('\n').mapIndexed { i, line ->
                replacements[i] ?: line
            }.joinToString("\n")
            val key = anchors[field]
            field.write(if (key == null) text else "【消息 #$key】\n$text")
        }
    }

    private fun matches(quote: MessageQuote, target: List<Field>): Boolean {
        val text = target.joinToString("\n\n") { it.text }
        if (quote.author == "用户") return text.contains(quote.text) || target.joinToString("\n") { it.text }.contains(quote.text)
        // A provider may concatenate adjacent text blocks; do not ignore changes inside prose.
        return text == quote.text || target.joinToString("\n") { it.text } == quote.text ||
            target.joinToString("") { it.text } == quote.text
    }
}
