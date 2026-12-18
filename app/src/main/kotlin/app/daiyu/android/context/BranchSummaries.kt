package app.daiyu.android.context

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import app.daiyu.android.domain.Message
import app.daiyu.android.domain.MessageHistory
import app.daiyu.android.domain.context.ContextRevision
import app.daiyu.android.domain.context.isCompleteContextPrefix
import app.daiyu.android.timeline.ChatTimelineEntry.Compression
import app.daiyu.android.timeline.ChatTimelineStore
import app.daiyu.android.timeline.TimelineAnchor
import org.json.JSONObject
import java.util.UUID

/** A verified legacy file may include physical rows beyond the logical cut. Never copy
 * its locator or those extra rows into the branch. */
internal data class BranchSummaryCut(val kind: SummaryReference, val count: Int, val revision: String) {
    companion object {
        fun legacy(document: ArchiveCodec.Document): BranchSummaryCut {
            val rows = document.inlineMessages()
            val cut = document.logicalPrefixCount
            val kind = if (cut == null) SummaryReference.PHYSICAL else SummaryReference.LOGICAL
            val count = cut ?: rows.size
            return BranchSummaryCut(kind, count, kind.revision(rows, count))
        }
    }
}

private data class Candidate(val cut: BranchSummaryCut, val body: String, val created: Long,
    val event: Compression?, val anchor: TimelineAnchor)

/** Inside the branch transaction. A compression's display position and the end of the
 * summarized prefix are different: both must be retained. Inactive older checkpoints are
 * needed when the user branches again further back. Never adopt a parent ID or tool receipt. */
internal fun inheritBranchSummaries(db: SQLiteDatabase, source: List<Message>, destination: List<Message>,
    legacy: Map<String, BranchSummaryCut>, readSource: (Int) -> Message, readDestination: (Int) -> Message,
    frozen: Map<String, JSONObject>? = null) {
    check(db.inTransaction())
    val parent = source.first().conversationId.value
    val owner = destination.first().conversationId.value
    val entries by lazy { MessageHistory.expandWithSources(source) }
    val logical by lazy { entries.map { it.message } }
    val mapped by lazy { MessageHistory.expand(destination) }
    val positions by lazy {
        val occurrences = mutableMapOf<Pair<String, String>, Int>()
        logical.indices.associateBy { index ->
            val m = logical[index]
            val key = m.runId.value to m.id.value
            val segment = occurrences[key] ?: 0
            occurrences[key] = segment + 1
            TimelineAnchor(parent, key.first, key.second, segment)
        }
    }
    val candidates = mutableListOf<Candidate>()
    db.rawQuery("SELECT a.id,a.prefix_count,a.revision,a.blob_hash,a.summary,a.created,t.created,t.payload " +
        "FROM context_archives a LEFT JOIN chat_timeline_events t ON t.conversation_id=a.conversation_id AND t.id=a.id " +
        "WHERE a.conversation_id=? AND a.id NOT LIKE 'tool-prune-%' ORDER BY a.created,a.id", arrayOf(parent)).use { c ->
        while (c.moveToNext()) {
            val id = c.getString(0)
            val count = c.getLong(1)
            if (count !in 1L..Int.MAX_VALUE.toLong()) continue
            if (frozen != null) {
                // A running source may append an unrelated summary or change active flags.
                val row = frozen[id] ?: continue
                if (row.getLong("prefix_count") != count || row.getString("revision") != c.getString(2) ||
                    row.getString("blob_hash") != c.getString(3) || row.getString("summary") != c.getString(4) ||
                    row.getLong("created") != c.getLong(5)) continue
            }
            val kind = SummaryReference.from(c.getString(3))
            val cut = if (kind == null) legacy[id] ?: continue else BranchSummaryCut(kind, count.toInt(), c.getString(2))
            if (cut.count <= 0) continue
            val covered = when (cut.kind) {
                SummaryReference.PHYSICAL -> {
                    if (cut.count > source.size || !isCompleteContextPrefix(source, cut.count)) continue
                    MessageHistory.expand(source.take(cut.count)).size
                }
                SummaryReference.LOGICAL -> {
                    if (cut.count > logical.size || !TokenTailCompression.isSafeCut(logical, cut.count)) continue
                    cut.count
                }
            }
            val body = SummaryCheckpoint.body(c.getString(4), id)
            if (body.isBlank()) continue
            val event = if (c.isNull(7)) null else
                ChatTimelineStore.decode(id, c.getLong(6), JSONObject(c.getString(7))) as? Compression ?: continue
            if (event?.failure != null) continue
            val index = if (event == null) covered - 1 else positions[event.anchor] ?: continue
            candidates += Candidate(cut, body, c.getLong(5), event, TimelineAnchor.at(mapped, index))
        }
    }
    if (candidates.isEmpty()) return

    // The authorized projections omit text. Stream real row contents and expand each
    // physical owner once, skipping duplicate standalone supplements just like MessageHistory.
    fun revisions(items: List<Candidate>, read: (Int) -> Message) = items.groupBy { it.cut.kind }.mapValues { (kind, group) ->
        ContextRevision.prefixDigests(group.mapTo(mutableSetOf()) { it.cut.count }) {
            if (kind == SummaryReference.PHYSICAL) source.indices.asSequence().map(read)
            else sequence {
                var index = 0
                while (index < entries.size) {
                    val position = entries[index].sourcePhysicalIndex
                    for (row in MessageHistory.expand(listOf(read(position)))) {
                        check(entries[index++].sourcePhysicalIndex == position)
                        yield(row)
                    }
                }
            }
        }
    }
    val before = revisions(candidates, readSource)
    val valid = candidates.filter { before.getValue(it.cut.kind).getValue(it.cut.count) == it.cut.revision }
    val after = revisions(valid, readDestination)
    // Preserve source order even for equal millisecond timestamps, without sharing IDs.
    val ids = List(valid.size) { UUID.randomUUID().toString() }.sorted()
    val expected = valid.mapIndexed { index, item ->
        val id = ids[index]
        val cut = item.cut
        val revision = after.getValue(cut.kind).getValue(cut.count)
        val active = if (index == valid.lastIndex) 1 else 0
        check(db.insertOrThrow("context_archives", null, ContentValues().apply {
            put("id", id); put("conversation_id", owner); put("prefix_count", cut.count)
            put("revision", revision); put("summary", item.body); put("blob_hash", cut.kind.locator)
            put("created", item.created); put("active", active)
        }) != -1L)
        val event = item.event?.copy(id = id, anchor = item.anchor, summary = item.body)
        if (event != null) ChatTimelineStore.write(db, event)
        Triple(revision, active, event)
    }
    db.rawQuery("SELECT id,prefix_count,revision,summary,blob_hash,created,active FROM context_archives " +
        "WHERE conversation_id=? ORDER BY created,id", arrayOf(owner)).use { c ->
        valid.forEachIndexed { i, item ->
            check(c.moveToNext() && c.getString(0) == ids[i] && c.getLong(1) == item.cut.count.toLong() &&
                c.getString(2) == expected[i].first && c.getString(3) == item.body && c.getString(4) == item.cut.kind.locator &&
                c.getLong(5) == item.created && c.getInt(6) == expected[i].second) { "分支摘要读回不匹配" }
        }
        check(!c.moveToNext())
    }
    check(ChatTimelineStore.read(db, owner).toSet() == expected.mapNotNull { it.third }.toSet()) { "分支摘要位置读回不匹配" }
}
