package app.daiyu.android.storage

import android.database.sqlite.SQLiteDatabase
import app.daiyu.android.memory.Dmr
import app.daiyu.android.memory.DmrArea
import app.daiyu.android.memory.DmrLease
import app.daiyu.android.domain.Message
import app.daiyu.android.domain.MessageBlock
import app.daiyu.android.domain.ConversationId

/** A transactional change witness for each row, including direct SQL writers. */
internal class ChatRowRevision {
    data class Entry(val revision: Long, val message: Message, val wireBytes: Long)
    private var owner: ConversationId? = null
    private var entries = emptyMap<String, Entry>()
    private var pins = emptyMap<String, DmrLease>()
    private var mediaPin: DmrLease? = null
    private var generation = 0L
    private var number = 0L

    // No eviction callback: a trim retires only our pins. A transaction that has
    // already borrowed this exact immutable generation can finish with it.
    internal class Snapshot(val rows: Map<String, Entry>, val generation: Long,
        private val reads: List<DmrLease>) : java.io.Closeable {
        override fun close() = reads.forEach { it.close() }
    }
    @Synchronized fun borrow(id: ConversationId, key: String? = null): Snapshot {
        if (Dmr.pressure() != 0 && owner != null) clear()
        if (owner != id) return Snapshot(emptyMap(), generation, emptyList())
        if (key == null) return Snapshot(entries, generation, pins.values.map { it.share() })
        val entry = entries[key] ?: return Snapshot(emptyMap(), generation, emptyList())
        return Snapshot(mapOf(key to entry), generation, listOf(pins.getValue(key).share()))
    }
    // A validated text-only row can be too expensive to retain, but decoding
    // its full provider history again cannot add any attachment. Retain only
    // its bounded identity and positive physical revision, never a row or file.
    private var withoutMedia = emptyMap<String, Long>()
    @Synchronized fun emptyMediaRevision(id: ConversationId, key: String): Long? =
        if (owner == id) withoutMedia[key] else null

    private fun noMedia(message: Message): Boolean {
        fun absent(blocks: List<MessageBlock>) = blocks !is app.daiyu.android.domain.HistoryLeafList<*> && blocks.all {
            when (it) {
                is MessageBlock.Image, is MessageBlock.Video -> false
                is MessageBlock.Text, is MessageBlock.Tool -> true
            }
        }
        return absent(message.blocks) && message.historySegments.all { absent(it.blocks) }
    }

    @Synchronized fun put(id: ConversationId, rows: Map<String, Entry>, expected: Long) {
        if (expected != generation) return // trim, close, or a newer refresh won
        if (Dmr.pressure() != 0) return clear()
        val nextOwner = if (id == owner) number else Dmr.owner()
        val hints = buildMap {
            for ((key, entry) in rows.entries.asSequence().take(ChatHistoryPayload.MAX_ROWS)) {
                if (entry.revision > 0L && key.length <= 200 && entry.message.conversationId == id &&
                    entry.message.id.value == key && noMedia(entry.message)) put(key, entry.revision)
            }
        }
        val next = linkedMapOf<String, Entry>()
        val nextPins = linkedMapOf<String, DmrLease>()
        var remaining = HistoryMemoryBudget.current().retainedRowBytes
        try {
            for ((key, entry) in rows.entries.asSequence().take(ChatHistoryPayload.MAX_ROWS)) {
                // Do not inflate a cold field just to decide whether to cache it.
                if (lazyPayload(entry.message)) continue
                val charge = ChatHistoryPayload.retained(entry.message)
                if (charge > remaining) continue
                // Transfer only by object identity; revision, wire length and keys
                // alone are not evidence that the same bytes are being held.
                val pin = if (owner == id && entries[key] === entry) pins.getValue(key)
                    else Dmr.cache(DmrArea.HISTORY, charge, nextOwner) ?: continue
                nextPins[key] = pin
                next[key] = entry
                remaining -= charge
            }
        } catch (failure: Throwable) {
            for ((key, lease) in nextPins) if (pins[key] !== lease) lease.close()
            throw failure
        }
        for ((key, lease) in pins) if (nextPins[key] !== lease) lease.close()
        mediaPin?.close()
        mediaPin = if (hints.isEmpty()) null else Dmr.cache(DmrArea.HISTORY,
            hints.keys.sumOf { 96L + 2L * it.length }, nextOwner)
        withoutMedia = if (mediaPin == null) emptyMap() else hints
        owner = id; number = nextOwner; entries = next; pins = nextPins; generation++
    }
    private fun lazyPayload(message: Message): Boolean {
        fun lazy(blocks: List<*>, protocol: List<*>) = blocks is app.daiyu.android.domain.HistoryLeafList<*> ||
            protocol is app.daiyu.android.domain.HistoryLeafList<*> || protocol is app.daiyu.android.context.SharedReceiptProtocol
        return lazy(message.blocks, message.protocolItems) || message.historySegments.any { lazy(it.blocks, it.protocolItems) }
    }
    @Synchronized fun clear() {
        generation++; owner = null; entries = emptyMap(); withoutMedia = emptyMap()
        pins.values.forEach { it.close() }; pins = emptyMap()
        mediaPin?.close(); mediaPin = null
    }

    companion object {
        fun install(db: SQLiteDatabase) {
            db.execSQL("CREATE TABLE IF NOT EXISTS chat_row_revision(message_id TEXT PRIMARY KEY,revision INTEGER NOT NULL)")
            for (change in listOf("INSERT", "UPDATE", "DELETE")) {
                val remove = if (change == "INSERT") "" else "DELETE FROM chat_row_revision WHERE message_id=OLD.id;"
                val add = if (change == "DELETE") "" else "INSERT OR REPLACE INTO chat_row_revision SELECT NEW.id,revision FROM retained_display_revision WHERE id=1;"
                // Increment here independently of trigger ordering; versions cannot be reused on delete/reinsert.
                db.execSQL("CREATE TRIGGER IF NOT EXISTS chat_row_$change AFTER $change ON messages BEGIN UPDATE retained_display_revision SET revision=revision+1 WHERE id=1; $remove $add END")
            }
        }
    }
}
