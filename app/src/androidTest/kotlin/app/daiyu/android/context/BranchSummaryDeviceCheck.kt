package app.daiyu.android.context

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import app.daiyu.android.domain.*
import app.daiyu.android.domain.context.CompressionPolicy
import app.daiyu.android.domain.context.ContextRevision
import app.daiyu.android.media.MessageImageAssetStore
import app.daiyu.android.storage.ConversationDatabase
import app.daiyu.android.storage.MessageActionStore
import app.daiyu.android.timeline.ChatTimelineEntry.Compression
import app.daiyu.android.timeline.ChatTimelineStore
import app.daiyu.android.timeline.TimelineAnchor
import java.io.File
import java.lang.reflect.Proxy

/** Standalone, real SQLite + action projection. Never open the installed app's stores. */
object BranchSummaryDeviceCheck {
    @JvmStatic fun main(args: Array<String>) {
        val root = File(args.single()).canonicalFile
        check(root.name.startsWith("dy-branch-test-") && root.list()?.isEmpty() == true)
        val prefs = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SharedPreferences::class.java)) { _, method, values ->
            when (method.name) {
                "getString", "getInt", "getBoolean" -> values!![1]
                else -> error(method.name)
            }
        } as SharedPreferences
        val context = object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir() = root
            override fun getCacheDir() = root
            override fun getNoBackupFilesDir() = root
            override fun getDatabasePath(name: String) = File(root, name)
            override fun getSharedPreferences(name: String, mode: Int) = prefs
        }
        val db = ConversationDatabase(context)
        try {
            val sql = db.writableDatabase
            val service = ContextService(context, db)
            val actions = MessageActionStore(db, service, MessageImageAssetStore(File(root, "images")))
            val parent = ConversationId("parent")
            sql.execSQL("INSERT INTO conversations(id,title,draft,updated) VALUES('parent','fixture','',1)")
            val rows = List(10) { i -> Message(MessageId("source-$i"), parent, RunId("run-${i / 2}"),
                if (i % 2 == 0) "user" else "assistant", listOf(MessageBlock.Text("text", "事实$i".repeat(1000))),
                RunStatus.COMPLETED) }
            rows.forEach { sql.insertOrThrow("messages", null, ContextService.messageValues(it)) }
            fun summary(id: String, cut: Int, at: Int?, time: Long, kind: SummaryReference = SummaryReference.LOGICAL,
                revision: String = kind.revision(rows, cut), locator: String = kind.locator) {
                sql.execSQL("INSERT INTO context_archives VALUES(?,?,?,?,?,?,?,?)", arrayOf<Any>(id, parent.value,
                    cut, revision, id, locator, time, if (id == "third") 1 else 0))
                if (at != null) ChatTimelineStore.write(sql, Compression(id, TimelineAnchor.at(rows, at), time,
                    id, null, 2, 5000, 100))
            }
            summary("first", 2, 3, 10, SummaryReference.PHYSICAL)
            summary("second", 4, 5, 20)
            summary("third", 6, 9, 30)
            summary("invalid", 2, 3, 40, revision = "0".repeat(64))
            summary("beyond", 11, 3, 50, revision = ContextRevision.digest(rows))
            fun fork(owner: ConversationId, index: Int, stable: Boolean = true): ConversationId {
                val row = service.displayHistory(owner)[index]
                return actions.branch(actions.snapshot(owner, branchOnly = stable).targets.getValue(row.id.value)).id
            }
            fun verify(owner: ConversationId, names: List<String>, covered: Int) {
                val history = service.displayHistory(owner)
                val events = service.timeline(owner).filterIsInstance<Compression>()
                check(events.map { it.summary } == names)
                val prepared = service.prepareSend(owner)
                if (names.isEmpty()) {
                    check(prepared.archiveId == null && prepared.messages == history)
                    return
                }
                val id = checkNotNull(prepared.archiveId)
                check(id == events.last().id && id !in names && service.archiveOwner(id) == owner)
                check(service.archivePage(id, expectedOwner = owner).messages == history.take(covered))
                check(prepared.messages.drop(1) == history.drop(covered))
                val text = (prepared.messages.first().blocks.single() as MessageBlock.Text).text
                check(SummaryCheckpoint.body(checkNotNull(SummaryCheckpoint.unframe(text)), id) == names.last())
                check(sql.rawQuery("SELECT count(*),sum(active) FROM context_archives WHERE conversation_id=?",
                    arrayOf(owner.value)).use { it.moveToFirst() && it.getInt(0) == names.size && it.getInt(1) == 1 })
            }
            verify(fork(parent, 2), emptyList(), 0)
            verify(fork(parent, 3), listOf("first"), 2)
            val middle = fork(parent, 7, false)
            verify(middle, listOf("first", "second"), 4)
            check(service.prepareSend(parent).archiveId == "third")
            println("PASS before / exact / between, stale revision, later anchor, outside prefix, independent archive")
            val end = fork(parent, 9)
            verify(end, listOf("first", "second", "third"), 6)
            verify(fork(end, 5), listOf("first", "second"), 4)
            verify(service.branch(parent, rows[4].id), listOf("first"), 2)
            println("PASS multiple prefix digests, nested branch, compatibility path")
            val compressed = service.compress(middle, CompressionPolicy(contextTokens = 32000, tokenTail = true),
                ContextSummarizer { input ->
                    check(SummaryCheckpoint.isReplayMessage(input.originals.first()))
                    check(input.originals.drop(1) == service.displayHistory(middle).drop(4))
                    "resumed"
                }, retainTail = false)
            check(compressed != null && service.prepareSend(middle).archiveId == compressed)
            check(service.prepareSend(parent).archiveId == "third" && service.displayHistory(parent) == rows)
            println("PASS real recompression from previous summary plus tail; parent unchanged")
            val legacy = PrivateBlobs(context).put(ArchiveCodec.encode(rows.take(2)))
            summary("legacy", 2, null, 60, SummaryReference.PHYSICAL, locator = legacy)
            summary("tool-prune-sample", 2, null, 70, SummaryReference.PHYSICAL, locator = legacy)
            verify(fork(parent, 2), listOf("legacy"), 2)
            val size = db.conversations().size
            sql.execSQL("CREATE TRIGGER reject_copy BEFORE INSERT ON context_archives BEGIN SELECT RAISE(IGNORE); END")
            check(runCatching { fork(parent, 5) }.isFailure && db.conversations().size == size)
            println("PASS legacy conversion, tool archive excluded, failed write rolls back")
        } finally { db.close() }
    }
}
