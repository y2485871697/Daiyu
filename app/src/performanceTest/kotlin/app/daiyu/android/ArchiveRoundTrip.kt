package app.daiyu.android

import android.os.Debug
import android.util.Log
import app.daiyu.android.context.ContextService
import app.daiyu.android.domain.*
import app.daiyu.android.storage.*
import app.daiyu.android.ui.screens.chat.conversation.*
import org.json.JSONObject
import java.util.concurrent.FutureTask

/** Opt-in, independent from the scored run. Same SQLite pool, two extra idle owners.
 * No sample from these owners can satisfy a workflow or original visit assertion. */
internal class ArchiveRoundTrip(private val database: ConversationDatabase) {
    private val db = database.writableDatabase
    private val owners = List(2) { database.create("default") }
    private val variant = "${PreparedHistoryCodec.VERSION}:false:"
    private val runtime = Runtime.getRuntime()
    private var worker: FutureTask<Unit>? = null
    private fun heap() = runtime.totalMemory() - runtime.freeMemory()
    private fun allocated() = checkNotNull(Debug.getRuntimeStat("art.gc.bytes-allocated")).toLong()
    private fun label(slot: Int, i: Int) = "archive-$slot-$i"
    private fun body(slot: Int, i: Int, version: Int) = "**记录 $slot-$i** 版本 $version\n\n" +
        "离线正文与数字 0123456789，分段回放。\n".repeat(if (i == 21) 1950 else 6)

    // Real UTF-8 encoded history, including escaped quotes and CJK. Control byte
    // counts via the protocol field; construct only one row at a time.
    private fun values(slot: Int, i: Int, version: Int): android.content.ContentValues {
        val id = MessageId(label(slot, i))
        val text = listOf(MessageBlock.Text("answer", body(slot, i, version)))
        val role = Message.ASSISTANT_ROLE
        val row = Message(id, owners[slot].id, RunId("run-$slot-$i"), role, text, RunStatus.COMPLETED,
            historySegments = listOf(MessageHistorySegment(id, role, text, listOf("{\"content\":\"@\"}"))))
        val data = ContextService.messageValues(row)
        val template = checkNotNull(data.getAsString("history_segments"))
        val at = template.indexOf('@').also { check(it >= 0 && it == template.lastIndexOf('@')) }
        val bytes = when (i) {
            CHANGE -> 2_084_864
            0 -> 114_531_241 - 2_084_864 - 204 * 548_000
            else -> 548_000
        }
        val count = bytes - template.toByteArray().size + 1
        val field = buildString(template.length + count) {
            append(template, 0, at)
            // Four independently bounded protocol items for the multi-MiB row.
            if (i == CHANGE) {
                val separator = "\\\"}\",\"{\\\"content\\\":\\\""
                val width = (count - 3 * separator.length) / 4
                repeat(3) { append("x".repeat(width)); append(separator) }
                append("y".repeat(count - 3 * (separator.length + width)))
            } else append("z".repeat(count))
            append(template, at + 1, template.length)
        }
        data.put("history_segments", field)
        return data
    }

    private fun save(index: ChatHistoryIndex, slot: Int, i: Int, version: Int) {
        val row = index.rows[i]
        val s = body(slot, i, version)
        val block = MessageContentUi.Text("answer", s)
        val turn = ChatTurnUi.Assistant(row.id, finalText = s, content = listOf(block), finalContent = listOf(block),
            listKey = row.key, workflowPrefixSealed = true)
        val item = IndexedChatHistory.Content(listOf(turn), emptyList(), mapOf(row.key to s), emptyList(), 512L + 6L * s.length)
        PreparedChatDisplayStore.save(db, index, row, variant, PreparedHistoryCodec.encode(item))
    }

    init {
        check(BuildConfig.APPLICATION_ID == "app.daiyu.android.synthetic")
        for (slot in 0..1) {
            db.beginTransaction()
            try {
                repeat(206) { db.insertOrThrow("messages", null, values(slot, it, 0)) }
                val index = ChatHistoryIndex.read(db, owners[slot].id)
                check(index.rows.size == 206 && index.rows.all { it.segments == listOf(it.id) })
                check(index.rows.sumOf { it.segmentBytes } == 114_531_241L)
                repeat(204) { save(index, slot, it, 0) }
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
        }
    }

    private fun load(slot: Int, visit: Int, phase: String, previous: IndexedChatHistory?, version: Int): IndexedChatHistory {
        val stats = IndexReadStats()
        val started = System.nanoTime()
        val startBytes = allocated()
        val before = heap()
        val index = database.chatHistoryIndex(owners[slot].id, previous?.index, stats)
        val indexEnd = System.nanoTime()
        val indexHeap = heap()
        val indexBytes = allocated() - startBytes
        check(index.rows.size == 206 && stats.scannedBytes + stats.reusedBytes == 114_531_241L)
        check(index.rows.all { it.segments == listOf(it.id) })
        val pass = PreparedDisplayPass(index, variant, previous)
        var built = 0
        var hits = 0
        var begin = -1L
        val result = IndexedChatHistory.prepare(index, index.prefixSize(index.rows[204].seq), {}, load = { row ->
            val (item, hit) = database.preparedChatDisplay(pass, row, {}) { error("archive_cache_missing") }
            begin = maxOf(begin, pass.lastBeginUs)
            if (hit) hits++
            checkNotNull(item)
        }, prepareMarkdown = { built++; PreparedHistoryMarkdown(it.turns) {} }, previous = previous,
            displayReceipts = pass.receipts, detail = { _, _ -> error("archive_detail") })
        val end = System.nanoTime()
        Log.i("DaiyuDbReplay", JSONObject().put("stage", "archive_round_trip").put("visit", visit).put("slot", slot)
            .put("phase", phase).put("from_ns", started).put("until_ns", end).put("index_us", (indexEnd - started) / 1000)
            .put("total_us", (end - started) / 1000).put("heap_before", before).put("heap_index", indexHeap).put("heap_end", heap())
            .put("alloc_index", indexBytes).put("alloc_total", allocated() - startBytes).put("scan_bytes", stats.scannedBytes)
            .put("reused", stats.reused).put("disk_hit", hits).put("built", built).put("exact", pass.exactHits)
            .put("inline", pass.decoded).put("tx", pass.transactional).put("begin_max_us", begin).toString())
        check(hits == 204 && result.content(204) == null)
        check(result.copyText(index.rows[CHANGE].key) == body(slot, CHANGE, version))
        check(built == when (phase) { "open" -> 204; "hot" -> 0; else -> 1 })
        if (phase == "hot") check(stats.reused == 206 && stats.scannedBytes == 0L)
        if (phase == "update") check(stats.reused == 205 && stats.scannedBytes == 2_084_864L)
        return result
    }

    private fun trip(visit: Int) {
        val slot = visit % 2
        val version = visit / 2
        val opened = load(slot, visit, "open", null, version)
        val hot = load(slot, visit, "hot", opened, version)
        val update = values(slot, CHANGE, version + 1)
        val row = hot.index.rows[CHANGE]
        db.beginTransaction()
        try {
            check(db.update("messages", update, "id=?", arrayOf(row.id)) == 1)
            val revision = db.compileStatement("SELECT revision FROM chat_row_revision WHERE message_id=?").use {
                it.bindString(1, row.id); it.simpleQueryForLong()
            }
            check(revision != row.revision)
            val rows = hot.index.rows.toMutableList()
            rows[CHANGE] = row.copy(revision = revision)
            save(ChatHistoryIndex(owners[slot].id, rows), slot, CHANGE, version + 1)
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        val updated = load(slot, visit, "update", hot, version + 1)
        check(updated.content(CHANGE) !== hot.content(CHANGE) && hot.copyText(row.key) == body(slot, CHANGE, version))
    }

    fun start(round: Int) {
        if (round !in listOf(0, 4, 7)) return
        check(worker == null)
        val task = FutureTask<Unit> { trip(when (round) { 0 -> 0; 4 -> 1; else -> 2 }) }
        worker = task
        Thread(task, "archive-round-trip").start()
    }
    fun join() { val task = worker; worker = null; task?.get() }
    fun panes(motion: ComplexMotionReplay, verify: () -> Unit) {
        repeat(3) { visit ->
            verify()
            motion.switchPane(owners[visit % 2], 10 + visit, resend = false, archive = true)
            verify()
        }
    }
    companion object { private const val CHANGE = 171 }
}
