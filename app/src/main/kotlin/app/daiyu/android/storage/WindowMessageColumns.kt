package app.daiyu.android.storage

import android.database.sqlite.SQLiteDatabase
import app.daiyu.android.context.readJsonValue
import app.daiyu.android.domain.Message
import app.daiyu.android.domain.MessageBlock
import app.daiyu.android.domain.MessageHistorySegment
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import org.json.JSONObject
import java.util.concurrent.CancellationException

/** Private to one physical chat row. The three arrays have independent contents:
 * owner blocks need not be the concatenated segments. Share only immutable strings
 * after a complete decoded match; never reuse an owner, block, list or validation. */
internal class WindowMessageColumns(displayed: Message? = null) {
    // The UI already owns the previous publication through this read. Only a
    // bounded set of its immutable strings enters this one-row scratch, never
    // the graph or a revision verdict. Both owner columns still go through SQL.
    val scratch = HistoryStringReader.Scratch(checkpoint = CheckpointReadStrings(displayed, skipPacked = true),
        windowColumn = true)

    // A long reply can also be made up of hundreds of medium-sized fields
    // below the token reader's cutoff. Use ordinal only as a candidate lookup.
    fun blocks(db: SQLiteDatabase, id: String, segments: List<MessageHistorySegment>,
        decode: (JSONObject) -> MessageBlock): List<MessageBlock> {
        val prior = segments.asSequence().filter { it.role == Message.ASSISTANT_ROLE }
            .flatMap { it.blocks.asSequence() }.iterator()
        return items(db, id, "blocks") {
            val block = decode(it as? JSONObject ?: error("消息块须为对象"))
            val candidate = if (prior.hasNext()) prior.next() else null
            when {
                candidate is MessageBlock.Text && block is MessageBlock.Text && block == candidate ->
                    block.copy(text = candidate.text)
                candidate is MessageBlock.Tool && block is MessageBlock.Tool && block == candidate ->
                    block.copy(invocation = block.invocation.copy(arguments = candidate.invocation.arguments),
                        result = candidate.result)
                else -> block
            }
        }
    }

    fun protocol(db: SQLiteDatabase, id: String, segments: List<MessageHistorySegment>): List<String> {
        val prior = segments.asSequence().filter { it.role == Message.ASSISTANT_ROLE }
            .flatMap { it.protocolItems.asSequence() }.iterator()
        return items(db, id, "protocol") {
            val stored = it as? String ?: error("协议项须为文本")
            if (prior.hasNext()) prior.next().takeIf { value -> value == stored } ?: stored else stored
        }
    }

    private fun <T> items(db: SQLiteDatabase, id: String, column: String, decode: (Any) -> T): List<T> =
        SQLiteText.readWindowColumn(db, id, column) { source ->
            val input = HistoryStringReader(source, scratch)
            val restore = input::restore
            val reader = JsonReader(input).apply { strictness = Strictness.STRICT }
            reader.beginArray()
            val values = buildList {
                while (reader.hasNext()) {
                    if (CheckpointInterrupt.shouldCancel()) throw CancellationException()
                    add(decode(readJsonValue(reader, 0, Int.MAX_VALUE, restore, preserveInt = true)))
                }
            }
            reader.endArray()
            require(reader.peek() == JsonToken.END_DOCUMENT) { "消息列须为完整 JSON 数组" }
            input.finish()
            values
        }
}
