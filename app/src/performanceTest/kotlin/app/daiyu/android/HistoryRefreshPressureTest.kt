package app.daiyu.android

import android.content.pm.ApplicationInfo
import android.database.sqlite.SQLiteDatabase
import android.os.Debug
import android.test.InstrumentationTestCase
import app.daiyu.android.domain.ConversationId
import app.daiyu.android.storage.ChatHistoryIndex
import app.daiyu.android.storage.ChatRowRevision
import app.daiyu.android.storage.IndexReadStats
import app.daiyu.android.storage.RetainedDisplayWindow
import app.daiyu.android.storage.SQLiteText
import app.daiyu.android.ui.screens.chat.conversation.ChatTurnUi
import app.daiyu.android.ui.screens.chat.conversation.IndexedChatHistory
import app.daiyu.android.ui.screens.chat.conversation.MessageContentUi
import app.daiyu.android.ui.screens.chat.conversation.PreparedHistoryCodec
import app.daiyu.android.ui.screens.chat.conversation.PreparedHistoryMarkdown

/** Separate from mixed10_v1. No user DB, controller, network, files or changes to the timed run. */
@Suppress("DEPRECATION")
class HistoryRefreshPressureTest : InstrumentationTestCase() {
    private fun schema(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE messages(seq INTEGER PRIMARY KEY,id TEXT UNIQUE NOT NULL,conversation_id TEXT NOT NULL," +
            "run_id TEXT NOT NULL,role TEXT NOT NULL,history_segments TEXT NOT NULL)")
        RetainedDisplayWindow.install(db)
        ChatRowRevision.install(db)
    }

    private fun payload(id: String, body: String) = """[{"blocks":[{"message_id":"ignored","text":"$body"}],"message_id":"$id","protocol":["$body"]},{"message_id":"$id"}]"""

    private fun insert(db: SQLiteDatabase, owner: String, i: Int, body: String) {
        db.execSQL("INSERT INTO messages(id,conversation_id,run_id,role,history_segments) VALUES(?,?,?,?,?)",
            arrayOf("$owner-$i", owner, "run-$i", "assistant", payload("segment-$i", body)))
    }

    private fun allocated() = checkNotNull(Debug.getRuntimeStat("art.gc.bytes-allocated")).toLong()

    private fun read(db: SQLiteDatabase, owner: String, previous: ChatHistoryIndex?, warm: Boolean): ChatHistoryIndex {
        val stats = IndexReadStats()
        val start = allocated()
        val result = ChatHistoryIndex.read(db, ConversationId(owner), previous, stats)
        val charge = allocated() - start
        check(result.rows.size == 200)
        for ((i, row) in result.rows.withIndex()) {
            check(row.segments == listOf("segment-$i", "segment-$i"))
            check(row.matches("segment-$i", 1, null, result.conversation))
            if (warm) check(row === previous!!.rows[i])
        }
        if (warm) check(stats.reused == 200 && stats.scannedBytes == 0L && stats.reusedBytes > 8_000_000L)
        else check(stats.reused == 0 && stats.scannedBytes > 8_000_000L)
        android.util.Log.i("DaiyuHistoryCheck", "warm=$warm reused=${stats.reused} scan=${stats.scannedBytes} allocated=$charge")
        return result
    }

    private fun display(index: ChatHistoryIndex) {
        var built = 0
        var loaded = 0
        val text = "正文 **排版**".repeat(16)
        fun render(previous: IndexedChatHistory?, changed: Boolean): IndexedChatHistory =
            IndexedChatHistory.prepare(index, 200, {}, load = { row ->
                loaded++
                val source = if (changed && row === index.rows[171]) "更新后的正文" else text
                val block = MessageContentUi.Text("answer", source)
                val turn = ChatTurnUi.Assistant(row.id, finalText = source, content = listOf(block), finalContent = listOf(block))
                val content = IndexedChatHistory.Content(listOf(turn), emptyList(), mapOf(row.id to source), emptyList(), 500)
                PreparedHistoryCodec.decode(PreparedHistoryCodec.encode(content))
            }, prepareMarkdown = { built++; PreparedHistoryMarkdown(it.turns) {} }, previous = previous,
                detail = { _, _ -> error("unexpected detail read") })
        val first = render(null, false)
        val same = render(first, false)
        check(built == 200 && loaded == 400)
        val next = render(same, true)
        check(built == 201 && loaded == 600)
        for (i in 0 until 200) {
            check(first.content(i) === same.content(i) && first.markdown(i) === same.markdown(i))
            check((same.content(i) === next.content(i)) == (i != 171))
            check((same.markdown(i) === next.markdown(i)) == (i != 171))
        }
        check(next.copyText(index.rows[171].id) == "更新后的正文")
        check(same.copyText(index.rows[171].id) == text)
        check(next.markdown(171)!!.projection(listOf("更新后的正文"), emptyList()) != null)
        check(next.markdown(171)!!.projection(listOf(text), emptyList()) == null)
        android.util.Log.i("DaiyuHistoryCheck", "display_loads=$loaded built=$built same=200 changed=1")
    }

    fun testSendCopyBoundaries() {
        val target = instrumentation.targetContext
        check(target.packageName == "app.daiyu.android.synthetic" && instrumentation.context.packageName == "${target.packageName}.test")
        check(target.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE == 0)
        verifyParallelStreamInput()
        verifyHistoryOnlyRotation(target)
        verifyCheckpointPressure()
        verifyPagedRevision()
        verifyLargeSendRead(target)
        if (android.os.Build.VERSION.SDK_INT >= 35) return
        SQLiteDatabase.create(null).use { db ->
            db.execSQL("CREATE TABLE messages(id TEXT PRIMARY KEY,blocks BLOB)")
            db.beginTransaction()
            try {
                val prefix = 8 * SQLiteText.CHUNK_BYTES
                db.execSQL("INSERT INTO messages VALUES('x',CAST(zeroblob($prefix)||x'205C2200E7958C20' AS BLOB))")
                val size = prefix + 8L
                var escaped: ((ByteArray, Int, Int) -> Int)? = null
                val mapped = SQLiteText.rawMessageCopy(db, "x", "blocks", null, {}) { n, load ->
                    check(n.toLong() == size)
                    val end = ByteArray(9)
                    check(load(end, prefix - 1, end.size) == end.size)
                    check(end.contentEquals(byteArrayOf(0, 32, 92, 34, 0, -25, -107, -116, 32)))
                    escaped = load
                    true
                }
                if (mapped == true) {
                    check(runCatching { checkNotNull(escaped)(ByteArray(1), 0, 1) }.exceptionOrNull() is IllegalStateException)
                    check(SQLiteText.rawMessageCopy(db, "x", "blocks", size - 1, {}) { _, _ -> true } == null)
                }
                check(SQLiteText.rawMessageCopy(db, "x", "blocks", 32L * SQLiteText.CHUNK_BYTES + 1, {}) { _, _ -> true } == null)
                var calls = 0
                val absent: Int? = SQLiteText.withReader(db, "messages", "blocks", "id", "x") { calls++; null }
                check(absent == null && calls == 1)
                db.execSQL("UPDATE messages SET blocks=CAST(zeroblob($prefix)||x'FF' AS BLOB)")
                val error = runCatching {
                    SQLiteText.withReader(db, "messages", "blocks", "id", "x") { source ->
                        val buf = CharArray(4096)
                        while (source.read(buf) != -1) Unit
                    }
                }.exceptionOrNull()
                check(error is java.io.IOException)
                android.util.Log.i("DaiyuHistoryCheck", "raw_mapped=${if (mapped == true) 1 else 0} strict_tail=1")
            } finally { db.endTransaction() }
        }
    }

    fun testTwoLongHistories() {
        val target = instrumentation.targetContext
        check(target.packageName == "app.daiyu.android.synthetic" && instrumentation.context.packageName == "${target.packageName}.test")
        check(target.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE == 0)
        verifyCheckpointPressure()
        verifyLargeSendRead(target)
        SQLiteDatabase.create(null).use { db ->
            schema(db)
            val long = """多字节\n\"\\\u0041""".repeat(70_000)
            for (owner in listOf("one", "two")) repeat(200) { insert(db, owner, it, if (it % 50 == 0) long else "short") }
            val a = read(db, "one", null, false)
            val b = read(db, "two", a, false)
            val warm = read(db, "one", a, true)
            read(db, "two", b, true)
            display(warm)
            verifyPreparedDisplayPass(db, warm)
            verifyMeasuredWrap(target)
            val cache = app.daiyu.android.storage.RecentHistoryIndexes()
            val first = cache.read(db, a.conversation, a, null)
            cache.read(db, b.conversation, b, null)
            val returned = cache.read(db, a.conversation, null, IndexReadStats())
            check(returned.rows.indices.all { returned.rows[it] === first.rows[it] })
            db.beginTransaction()
            try {
                db.execSQL("UPDATE messages SET history_segments='[]' WHERE id='one-0'")
                check(cache.read(db, a.conversation, null, null).rows.first().segments.isEmpty())
            } finally { db.endTransaction() }
            check(cache.read(db, a.conversation, null, null).rows.first() === first.rows.first())
            cache.clear()
            check(cache.read(db, a.conversation, null, null).rows.first() !== first.rows.first())
            android.util.Log.i("DaiyuHistoryCheck", "cache_return=200 cache_nested=ok cache_trim=ok")
            db.beginTransaction()
            try {
                db.execSQL("UPDATE messages SET history_segments=? WHERE id='one-0'", arrayOf(payload("rollback", "short")))
                val nested = ChatHistoryIndex.read(db, warm.conversation, warm)
                check(nested.rows[0].segments.first() == "rollback" && nested.rows[1] !== warm.rows[1])
            } finally { db.endTransaction() }
            check(ChatHistoryIndex.read(db, warm.conversation, warm).rows[0] === warm.rows[0])
            db.execSQL("UPDATE messages SET history_segments=? WHERE id='one-0'", arrayOf(payload("new", "short")))
            db.execSQL("UPDATE messages SET history_segments='[{]' WHERE id='one-1'")
            val changed = ChatHistoryIndex.read(db, warm.conversation, warm)
            check(changed.rows[0].segments.first() == "new" && changed.rows[1].segments.isEmpty())
            check(changed.rows[2] === warm.rows[2])
            val retry = ChatHistoryIndex.read(db, warm.conversation, changed)
            check(retry.rows[1] !== changed.rows[1])
            SQLiteDatabase.create(null).use { other ->
                schema(other)
                insert(other, "one", 0, "short")
                val row = ChatHistoryIndex.read(other, warm.conversation, warm).rows.single()
                check(row.revision == warm.rows[0].revision && row !== warm.rows[0])
            }
            android.util.Log.i("DaiyuHistoryCheck", "rollback=true update=true corrupt=true other_db=true")
        }
    }
}
