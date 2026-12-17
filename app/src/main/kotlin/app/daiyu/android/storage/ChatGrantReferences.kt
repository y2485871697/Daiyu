package app.daiyu.android.storage

import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import app.daiyu.android.attachments.OpenedFileStore
import android.provider.DocumentsContract
import app.daiyu.android.context.DatabaseTransactions
import app.daiyu.android.platform.PlatformSafGrants
import app.daiyu.android.references.PromptReferences
import app.daiyu.android.references.TerminalReference
import org.json.JSONArray

/** The committed user messages and both kinds of draft are authoritative, including forks and edits.
 * No provider lookup, URI rewriting, or second copy of private conversation text on disk. */
internal object ChatGrantReferences {
    fun collect(database: ConversationDatabase, grants: PlatformSafGrants,
        initial: Boolean = false, editing: String? = null, store: OpenedFileStore? = null): Boolean = try {
        val copies = store?.candidates().orEmpty()
        val imports = store?.imports?.candidates().orEmpty()
        val managed = copies + imports.values
        var retainedCopies: Set<String>? = null
        fun snapshot(keys: Set<String>): Set<String> {
            check(!database.writableDatabase.inTransaction())
            return DatabaseTransactions { database.writableDatabase }.run { db -> retained(db, keys, editing) }
        }
        val done = grants.collectChatReads(initial) { candidates ->
            snapshot(candidates + managed).also { retainedCopies = it }
        }
        // No SAF candidates (or already organized) must not bypass private copy cleanup.
        if (!done || managed.isEmpty()) done else {
            val retained = retainedCopies ?: snapshot(managed)
            val privateDone = checkNotNull(store).discardUnused(copies - retained)
            store.imports.discard(imports.filterValues { it !in retained }) && privateDone
        }
    } catch (_: Exception) { false } // Never infer absence from a failed or incomplete read.

    private val locator = Regex("content://[^\\s<>\"`]+")
    internal fun retained(db: SQLiteDatabase, candidates: Set<String>, editing: String? = null): Set<String> {
        check(db.inTransaction())
        val keep = mutableSetOf<String>()
        val tags = candidates.associateBy { TerminalReference.tag(it) }
        val trees = candidates.filter { it.startsWith("content:") && DocumentsContract.isTreeUri(Uri.parse(it)) }
        fun reference(raw: String) {
            if (raw in candidates) keep += raw
            // A copied child reference can depend on its exact tree grant.
            for (tree in trees) if (raw.startsWith("$tree/document/")) keep += tree
        }
        fun inspect(text: String) {
            if (!text.contains("/导入文件/") && !text.contains("content://") && !text.contains(TerminalReference.MARK)) return
            for (line in text.lineSequence()) {
                if (line.startsWith(PromptReferences.ATTACHMENT_INFO) && line.contains(TerminalReference.MARK)) {
                    tags[line.substringAfterLast(TerminalReference.MARK).trim()]?.let { keep += it }
                }
                val attachment = PromptReferences.attachment(line, null)
                if (attachment != null) reference(attachment.value)
                else locator.findAll(line).forEach { hit ->
                    reference(hit.value)
                    reference(hit.value.trimEnd('.', ',', ')', ']', '}', '，', '。', '）', '；', '：'))
                }
            }
        }
        editing?.let(::inspect)
        fun scan(table: String, column: String, condition: String = "1") {
            if (keep.size == candidates.size) return
            db.rawQuery("SELECT id FROM $table WHERE $condition AND (instr($column,'content:')>0 OR instr($column,'共享标识：')>0 OR instr($column,'导入文件')>0)", null).use { rows ->
                while (keep.size < candidates.size && rows.moveToNext()) {
                    val value = checkNotNull(SQLiteText.read(db, table, column, "id", rows.getString(0)))
                    if (column == "draft") inspect(value) else {
                        val blocks = JSONArray(value)
                        for (index in 0 until blocks.length()) {
                            val block = blocks.getJSONObject(index)
                            if (block.getString("type") == "text") inspect(block.getString("text"))
                        }
                    }
                }
            }
        }
        scan("composer", "draft")
        scan("conversations", "draft")
        scan("messages", "blocks", "role='user'")
        return keep
    }
}
