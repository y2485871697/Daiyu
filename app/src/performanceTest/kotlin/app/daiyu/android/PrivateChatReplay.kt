package app.daiyu.android

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import app.daiyu.android.domain.Conversation
import app.daiyu.android.domain.ConversationId
import app.daiyu.android.storage.ConversationDatabase
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipInputStream

/** Explicit local-only input. Nothing in the bundle belongs to a build artifact,
 * the regular benchmark, the default database, or an external storage directory. */
internal class PrivateChatReplay(private val digest: String) {
    private val tables = listOf("conversation_folders", "conversations", "messages", "context_archives",
        "context_branches", "context_usage", "chat_timeline_events", "assistant_reply_identities",
        "conversation_output_times", "context_ui_state", "message_display", "child_tasks", "neutral_assets")
    private val roots = setOf("media-message-images", "media-video-assets", "media-screen-images",
        "media-draft-images", "neutral-context-blobs")
    private fun report(stage: String, count: Long) = android.util.Log.i("DyPrivate", "$stage=$count")

    // Count only shifted, shared identities. No estimate of allocated bytes,
    // no materialization of lazy protocol views, and no cross-row retention.
    fun measureSharing(rows: List<app.daiyu.android.domain.Message>) {
        var units = 0L
        var linked = 0L
        for (row in rows) {
            // Never inflate a cold list (or keep all its outputs in the identity map)
            // to measure sharing. Count physical segment entries, not estimated savings.
            var cold = row.protocolItems is app.daiyu.android.storage.ColdHistoryList<*>
            for (segment in row.historySegments) {
                val list = segment.protocolItems as? app.daiyu.android.storage.ColdHistoryList<*> ?: continue
                linked += list.linkedReceipts()
                cold = true
            }
            if (cold) continue
            if (row.protocolItems is app.daiyu.android.context.SharedReceiptProtocol ||
                row.historySegments.any { it.protocolItems is app.daiyu.android.context.SharedReceiptProtocol }) continue
            val leaves = java.util.IdentityHashMap<String, Int>()
            var at = 0
            for (segment in row.historySegments) if (segment.role == app.daiyu.android.domain.Message.ASSISTANT_ROLE) {
                for (item in segment.protocolItems) {
                    if (item.length >= 4096) leaves[item] = at
                    at++
                }
            }
            if (leaves.isEmpty()) continue
            row.protocolItems.forEachIndexed { index, item ->
                val ordinal = leaves[item]
                if (ordinal != null && ordinal != index) units += item.length
            }
        }
        report("linked_segments", linked)
        report("shifted_shared_units", units)
    }

    private fun checkSharing() {
        val a = "Aa".repeat(2048)
        val b = "BB".repeat(2048)
        check(a != b && a.hashCode() == b.hashCode())
        val source = listOf("user", a, "tail")
        val reuse = app.daiyu.android.context.RowProtocolReuse(source)
        val copy = String(a.toCharArray())
        check(copy !== a && reuse.select(0, copy) === a && reuse.select(3, copy) === a)
        check(reuse.select(1, b) === b && reuse.select(0, b) === b)
        check(app.daiyu.android.context.RowProtocolReuse(emptyList()).select(0, copy) === copy)
        report("shared_checked", 1L)
    }

    fun load(base: Context, context: Context, store: ConversationDatabase) {
        report("step", 1L)
        check(base.packageName == "app.daiyu.android.synthetic" && context.filesDir != base.filesDir)
        ProjectedHistoryCheck.verifyLogicalTail()
        report("logical_checked", 1L)
        ArchivedDetailBatchCheck.verify()
        report("detail_checked", 1L)
        CompactPassCheck.verify()
        report("compact_checked", 1L)
        RunningFrameCheck.verify()
        report("frame_checked", 1L)
        checkSharing()
        val encoder = app.daiyu.android.storage.PackedSqlBytes.Encoder()
        val raw = ByteArray(17 * 1024) { (it % 128).toByte() }
        val page = checkNotNull(encoder.packColdPrefix(raw, raw.size, 14 * 1024))
        val both = ByteArray(2 * raw.size + 2) { -1 }
        page.restoreAt(both, 1)
        page.restoreAt(both, 1 + raw.size)
        check(both.first().toInt() == -1 && both.last().toInt() == -1)
        check(String(both, 1, 2 * raw.size, Charsets.US_ASCII) == String(raw, Charsets.US_ASCII).repeat(2))
        check(runCatching { page.restoreAt(both, raw.size + 3) }.exceptionOrNull() is IllegalArgumentException)
        report("cold_verified", 1L)
        report("step", 2L)
        check(digest.matches(Regex("[0-9a-f]{64}")))
        // Android may expose different absolute names for the same user-0 data root.
        // Resolve that root only. No redirected descendants (including the bundle).
        val root = base.dataDir.canonicalFile
        val inbox = File(root, "no_backup")
        check(inbox == base.noBackupFilesDir.canonicalFile && inbox.isDirectory)
        val bundle = File(inbox, "private-$digest.zip")
        report("step", 3L)
        report("regular", if (bundle.isFile) 1L else 0L)
        report("readable", if (bundle.canRead()) 1L else 0L)
        report("canonical", if (bundle.canonicalFile == bundle.absoluteFile) 1L else 0L)
        check(bundle.isFile && bundle.canonicalFile == bundle.absoluteFile)
        report("step", 4L)
        val bytes = ByteArray(128 * 1024)
        val sha = MessageDigest.getInstance("SHA-256")
        bundle.inputStream().use { input -> while (true) {
            val n = input.read(bytes); if (n < 0) break; sha.update(bytes, 0, n)
        } }
        report("step", 5L)
        check(sha.digest().joinToString("") { "%02x".format(it) } == digest)
        report("step", 6L)
        val cache = File(root, "cache")
        check(cache == base.cacheDir.canonicalFile)
        val isolated = checkNotNull(context.cacheDir.parentFile)
        check(isolated.name.matches(Regex("performance-fixture-[0-9a-f-]{36}")))
        val fixture = File(cache, isolated.name)
        check(fixture == isolated.canonicalFile)
        val scratch = File(fixture, "cache")
        val files = File(fixture, "files")
        check(scratch == context.cacheDir.canonicalFile && files == context.filesDir.canonicalFile)
        val source = File(scratch, "private.sqlite")
        var entries = 0L; var total = 0L
        report("step", 7L)
        ZipInputStream(bundle.inputStream().buffered(131072)).use { zip -> while (true) {
            if (entries % 256L == 0L) report("entries", entries)
            val entry = zip.nextEntry ?: break
            val name = entry.name
            check(!entry.isDirectory && ++entries <= 100000 && name.length <= 512)
            val file = if (name == "history.sqlite") source else {
                check(name.substringBefore('/') in roots && name.split('/').all {
                    it != "." && it != ".." && it.matches(Regex("[A-Za-z0-9_.-]+")) })
                File(files, name)
            }
            check(file.canonicalFile == file.absoluteFile && !file.exists())
            val parent = checkNotNull(file.parentFile); check(parent.isDirectory || parent.mkdirs())
            check(file.canonicalFile == file && file.createNewFile())
            file.outputStream().use { out -> while (true) {
                val n = zip.read(bytes); if (n < 0) break
                total += n; check(total <= 16L * 1024 * 1024 * 1024); out.write(bytes, 0, n)
            } }
            zip.closeEntry()
        } }
        report("step", 8L)
        check(source.isFile); report("files", entries - 1)
        report("step", 9L)
        val db = store.writableDatabase
        fun scalar(sql: String) = db.compileStatement(sql).use { it.simpleQueryForLong() }
        check(scalar("SELECT count(*) FROM conversations") == 0L)
        // Only attach a data-only snapshot prepared locally. No secrets/config,
        // tool dispatch ledger, pending sends or checkpoints enter the test DB.
        report("step", 10L)
        db.execSQL("ATTACH DATABASE ? AS incoming", arrayOf(source.path))
        try {
            check(scalar("PRAGMA incoming.user_version") == 36L)
            check(scalar("SELECT count(*) FROM incoming.sqlite_master WHERE type NOT IN ('table','index')") == 0L)
            report("step", 11L)
            db.beginTransaction()
            try {
                for (table in tables) {
                    val fields = db.rawQuery("PRAGMA incoming.table_info($table)", null).use { cursor ->
                        buildList { while (cursor.moveToNext()) add(cursor.getString(1)) }
                    }
                    check(fields.isNotEmpty() && fields.all { it.matches(Regex("[a-z0-9_]+")) })
                    val names = fields.joinToString(",") { "`$it`" }
                    val copy = "INSERT OR REPLACE INTO main.$table ($names) SELECT $names FROM incoming.$table"
                    if (table == "messages") {
                        // Destination triggers can cause SQLite to materialize the entire SELECT.
                        // Bind one source key at a time. Never return a payload via CursorWindow.
                        // Keep the same transaction, triggers, count and byte-for-byte check below.
                        var copied = 0L
                        db.compileStatement("$copy WHERE seq=?").use { insert ->
                            db.rawQuery("SELECT seq FROM incoming.messages ORDER BY seq", null).use { keys ->
                                while (keys.moveToNext()) {
                                    insert.bindLong(1, keys.getLong(0))
                                    check(insert.executeUpdateDelete() == 1)
                                    copied++
                                    if (copied % 100L == 0L) report("import_rows", copied)
                                }
                            }
                        }
                        check(copied == scalar("SELECT count(*) FROM incoming.messages"))
                        report("import_copied", copied)
                    } else db.execSQL(copy)
                    val count = scalar("SELECT count(*) FROM main.$table")
                    check(count == scalar("SELECT count(*) FROM incoming.$table")); report(table, count)
                }
                report("step", 12L)
                check(scalar("SELECT count(*) FROM main.messages a JOIN incoming.messages b ON a.id=b.id WHERE a.seq=b.seq AND a.conversation_id=b.conversation_id AND a.role=b.role AND a.run_id=b.run_id AND a.status=b.status AND a.created_at IS b.created_at AND a.error IS b.error AND CAST(a.blocks AS BLOB)=CAST(b.blocks AS BLOB) AND CAST(a.protocol AS BLOB)=CAST(b.protocol AS BLOB) AND CAST(a.history_segments AS BLOB)=CAST(b.history_segments AS BLOB)") == scalar("SELECT count(*) FROM incoming.messages"))
                report("step", 13L)
                check(scalar("SELECT count(*) FROM child_tasks WHERE status NOT IN ('COMPLETED','FAILED','STOPPED','UNKNOWN','INTERRUPTED')") == 0L)
                check(scalar("SELECT count(*) FROM conversations WHERE workspace_binding IS NOT NULL OR assistant_id IS NOT 'default'") == 0L)
                // Never resume a physical owner from the source device.
                report("step", 14L)
                report("interrupted", db.compileStatement("UPDATE messages SET status='INTERRUPTED' WHERE status='RUNNING'").use { it.executeUpdateDelete() }.toLong())
                check(scalar("SELECT count(*) FROM runtime_checkpoints") == 0L)
                report("step", 15L)
                db.rawQuery("PRAGMA main.foreign_key_check", null).use { check(!it.moveToFirst()) }
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
        } finally { store.close() }
        report("step", 16L)
        check(source.delete()); report("import_ok", 1)
    }

    // The real imported owner, with a deliberately exhausted *local* admission budget.
    // Never fill the process heap or change the live gate to exercise rejection.
    fun verifyPressureGuard(store: ConversationDatabase, owner: ConversationId) {
        val db = store.writableDatabase
        val cap = 512L * 1024 * 1024
        val empty = app.daiyu.android.storage.HistoryMemoryBudget(cap, cap - 2_601_312L)
        val window = app.daiyu.android.diagnostics.CheckpointPressure.SendWindow()
        fun state() = db.rawQuery("SELECT draft,(SELECT count(*) FROM messages WHERE conversation_id=?) " +
            "FROM conversations WHERE id=?", arrayOf(owner.value, owner.value)).use {
            check(it.moveToFirst() && it.getLong(1) > 0L)
            it.getString(0) to it.getLong(1)
        }
        val before = state()
        db.beginTransaction()
        try {
            val budget = app.daiyu.android.storage.SendHistoryBudget({ false }, empty)
            val failure = runCatching {
                app.daiyu.android.context.ContextHistoryRows(db, owner, send = window, sendBudget = budget).all()
            }.exceptionOrNull()
            check(failure is app.daiyu.android.storage.SendHistoryPressureException)
            check(window.rows.get() == 0 && state() == before)
        } finally { db.endTransaction() }
        check(state() == before)
    }

    fun owners(store: ConversationDatabase): List<Conversation> {
        val ids = store.readableDatabase.rawQuery("SELECT conversation_id FROM messages GROUP BY conversation_id ORDER BY sum(length(CAST(blocks AS BLOB))+length(CAST(protocol AS BLOB))+length(CAST(history_segments AS BLOB))) DESC, conversation_id LIMIT 20", null).use { cursor ->
            buildList { while (cursor.moveToNext()) add(ConversationId(cursor.getString(0))) }
        }
        check(ids.distinct().size == 20)
        return ids.map { checkNotNull(store.visibleConversation(it)) }
    }
}
