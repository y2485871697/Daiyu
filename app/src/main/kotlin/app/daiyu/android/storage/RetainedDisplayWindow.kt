package app.daiyu.android.storage

import android.database.sqlite.SQLiteDatabase
import app.daiyu.android.domain.ConversationId
import app.daiyu.android.domain.MessageBlock
import app.daiyu.android.domain.RunStatus

/** One bounded, process-local chat tail. Metadata, media witnesses and runtime actions are read separately. */
internal class RetainedDisplayWindow {
    data class Key(val owner: ConversationId, val before: Long, val limit: Int, val minimumTailRows: Int)
    private data class Entry(val key: Key, val revision: Long, val window: MessageDisplayWindow)
    private var latest: Entry? = null

    @Synchronized fun get(key: Key, revision: Long): MessageDisplayWindow? =
        latest?.takeIf { it.key == key && it.revision == revision }?.window

    @Synchronized fun put(key: Key, revision: Long, window: MessageDisplayWindow) {
        latest = if (cacheable(window)) Entry(key, revision, window) else null
    }

    @Synchronized fun clear() { latest = null }

    private fun cacheable(window: MessageDisplayWindow): Boolean {
        // Bound retained text and object count. Active runs still use the live runtime, never this cache.
        var budget = ChatCacheBudget.TAIL_BYTES
        fun spend(block: MessageBlock): Boolean {
            budget -= 128L + when (block) {
                is MessageBlock.Text -> block.itemId.length.toLong() + block.text.length
                is MessageBlock.Tool -> block.invocation.id.value.length.toLong() + block.invocation.name.length +
                    block.invocation.arguments.length + (block.result?.length ?: 0)
                is MessageBlock.Video, is MessageBlock.Image -> 256L
            }
            return budget >= 0
        }
        return window.rows.all { (_, row) ->
            budget -= 128L + (row.error?.length ?: 0)
            row.assistantIdentity?.let { budget -= 48L + it.assistantId.length + it.name.length + (it.avatarPng?.length ?: 0) }
            row.status != RunStatus.RUNNING && budget >= 0 && row.blocks.all(::spend) && row.coordinateBlocks.all(::spend) &&
                row.segments.all { segment ->
                    budget -= 128L
                    budget >= 0 && segment.blocks.all(::spend) && segment.coordinateBlocks.all(::spend) &&
                        segment.reportedReasoning.all { reasoning ->
                            budget -= 128L + reasoning.itemId.length + reasoning.text.length
                            budget >= 0
                        }
                }
        }
    }

    companion object {
        fun install(db: SQLiteDatabase) {
            db.execSQL("CREATE TABLE IF NOT EXISTS retained_display_revision(id INTEGER PRIMARY KEY CHECK(id=1), revision INTEGER NOT NULL)")
            db.execSQL("INSERT OR IGNORE INTO retained_display_revision(id,revision) VALUES(1,0)")
            // The witness changes in the same transaction for every writer, including import and direct SQL.
            for (change in listOf("INSERT", "UPDATE", "DELETE")) {
                db.execSQL("CREATE TRIGGER IF NOT EXISTS retained_display_$change AFTER $change ON messages " +
                    "BEGIN UPDATE retained_display_revision SET revision=revision+1 WHERE id=1; END")
            }
        }

        fun revision(db: SQLiteDatabase): Long {
            check(db.inTransaction())
            return db.rawQuery("SELECT revision FROM retained_display_revision WHERE id=1", null).use {
                check(it.moveToFirst())
                it.getLong(0)
            }
        }
    }
}
