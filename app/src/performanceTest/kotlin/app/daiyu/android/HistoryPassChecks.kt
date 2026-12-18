package app.daiyu.android

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.os.Debug
import android.util.Log
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.createFontFamilyResolver
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.sp
import app.daiyu.android.storage.ChatHistoryIndex
import app.daiyu.android.storage.PreparedChatDisplayStore
import app.daiyu.android.storage.PreparedDisplayPass
import app.daiyu.android.ui.screens.chat.conversation.ChatTurnUi
import app.daiyu.android.ui.screens.chat.conversation.IndexedChatHistory
import app.daiyu.android.ui.screens.chat.conversation.MessageContentUi
import app.daiyu.android.ui.screens.chat.conversation.PreparedHistoryCodec
import app.daiyu.android.ui.screens.chat.conversation.StreamingWordWrap

private const val TAG = "DaiyuHistoryCheck"

/** Exercise production SQL, UTF-8, triggers, codec, receipts, and publication against
 * the two-owner fixture. Do not warm the separate mixed20 process or modify its load. */
internal fun verifyPreparedDisplayPass(db: SQLiteDatabase, index: ChatHistoryIndex) {
    for (name in listOf("runtime_checkpoints", "checkpoint_display_header", "checkpoint_display_tools"))
        db.execSQL("CREATE TABLE $name(message_id TEXT)")
    db.execSQL("CREATE TABLE child_tasks(parent_message_id TEXT)")
    db.execSQL("CREATE TABLE chat_timeline_events(conversation_id TEXT)")
    PreparedChatDisplayStore.install(db)
    val variant = "${PreparedHistoryCodec.VERSION}:false:"
    fun save(i: Int, s: String) {
        val row = index.rows[i]
        val block = MessageContentUi.Text("answer", s)
        val turn = ChatTurnUi.Assistant(row.id, finalText = s, content = listOf(block), finalContent = listOf(block))
        val item = IndexedChatHistory.Content(listOf(turn), emptyList(), mapOf(row.id to s), emptyList(), 500)
        PreparedChatDisplayStore.save(db, index, row, variant, PreparedHistoryCodec.encode(item))
    }
    repeat(200) { i -> save(i, when (i) {
        0 -> "多字节😀\n".repeat(3300)
        1 -> "另一个布局".repeat(900)
        else -> "row-$i-A"
    }) }
    fun allocated() = checkNotNull(Debug.getRuntimeStat("art.gc.bytes-allocated")).toLong()
    fun render(previous: IndexedChatHistory?, expected: Int, phase: String): IndexedChatHistory {
        val next = ChatHistoryIndex.read(db, index.conversation, previous?.index ?: index)
        val before = allocated()
        val start = System.nanoTime()
        val pass = PreparedDisplayPass(next, variant, previous)
        val archive = IndexedChatHistory.prepare(next, 200, {}, load = { row ->
            checkNotNull(pass.read(db, row, {}) { error("unexpected fallback") }.first)
        }, previous = previous, displayReceipts = pass.receipts, detail = { _, _ -> error("unexpected detail") })
        val us = (System.nanoTime() - start) / 1000
        val charge = allocated() - before
        Log.i(TAG, "pass=$phase exact=${pass.exactHits} inline=${pass.decoded} tx=${pass.transactional} " +
            "verified_bytes=${pass.provenBytes} decoded_bytes=${pass.decodedBytes} kept=${pass.receipts.charge} allocated=$charge us=$us")
        check(pass.transactional == 0 && pass.exactHits == expected && pass.decoded == 200 - expected)
        check(pass.receipts.charge in 1..1024 * 1024)
        return archive
    }
    val first = render(null, 0, "read")
    val same = render(first, 200, "same")
    // Same physical revision and length; payload and variant cannot be inferred from them.
    save(171, "row-171-B")
    val next = render(same, 199, "changed")
    for (i in 0 until 200) {
        check(first.content(i) === same.content(i))
        check((next.content(i) === same.content(i)) == (i != 171))
    }
    check(next.copyText(index.rows[171].id) == "row-171-B")
    check(first.copyText(index.rows[171].id) == "row-171-A")
    fun miss(i: Int, key: String = variant) {
        val pass = PreparedDisplayPass(next.index, key, next)
        check(pass.read(db, next.index.rows[i], {}) { null to false }.first == null)
        check(pass.transactional == 1 && pass.exactHits == 0 && pass.decoded == 0)
    }
    miss(1, "different-zone")
    db.beginTransaction()
    try { miss(0) } finally { db.endTransaction() }
    db.execSQL("UPDATE prepared_chat_display SET payload=payload||' ' WHERE message_id='one-1'")
    render(next, 199, "trailing")
    db.execSQL("UPDATE prepared_chat_display SET payload=x'80' WHERE message_id='one-2'")
    miss(2)
    db.execSQL("INSERT INTO child_tasks VALUES('one-3')")
    miss(3)
    save(4, "x".repeat(100_000))
    check(PreparedChatDisplayStore.read(db, index.rows[4], variant)!!.length > 256 * 1024)
    miss(4)
    val pass = PreparedDisplayPass(index, variant, first)
    try {
        pass.read(db, index.rows[5], { throw java.util.concurrent.CancellationException() }) { error("cancel fell through") }
        error("cancellation was swallowed")
    } catch (_: java.util.concurrent.CancellationException) { check(pass.transactional == 0) }
    db.execSQL("INSERT INTO chat_timeline_events VALUES('one')")
    miss(5)
    Log.i(TAG, "pass_guards=variant,nested,trailing,corrupt,child,oversize,cancel,timeline")
}

internal fun verifyMeasuredWrap(target: Context) {
    val measurer = TextMeasurer(createFontFamilyResolver(target), Density(1f), LayoutDirection.Ltr, cacheSize = 0)
    val style = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 16.sp)
    val first = AnnotatedString("Actually i")
    val width = measurer.measure(first, style).size.width
    val plan = StreamingWordWrap()
    val inputs = mutableListOf<AnnotatedString>()
    fun wrap(body: AnnotatedString, painted: Int): AnnotatedString {
        inputs.clear()
        return plan.plan(body, painted) {
            inputs.add(it)
            measurer.measure(it, style, constraints = Constraints(maxWidth = width))
        }
    }
    check(wrap(first, 0) === first && inputs.single() === first)
    val whole = AnnotatedString("Actually if she broke it")
    wrap(whole, first.length)
    check(inputs.size == 2 && inputs.first() === whole)
    check(inputs.last().paragraphStyles.single().end == first.length)
    val replacement = AnnotatedString.Builder("新😀").apply {
        addStyle(SpanStyle(color = Color.Blue), 0, 1)
    }.toAnnotatedString()
    check(wrap(replacement, whole.length) === replacement && inputs.single() === replacement)
    check(wrap(whole, 0).paragraphStyles.isNotEmpty() && inputs.single() === whole)
    Log.i(TAG, "wrap=single,lock,styled,multiline")
}
