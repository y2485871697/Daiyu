package app.daiyu.android.workspace

import android.content.Context
import android.content.Intent
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.test.InstrumentationTestCase
import app.daiyu.android.context.DatabaseTransactions
import app.daiyu.android.platform.PlatformSafGrants
import app.daiyu.android.storage.ChatGrantReferences
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

@Suppress("DEPRECATION")
class ChatGrantLifecycleTest : InstrumentationTestCase() {
    private val tree = Uri.parse("content://test/tree/primary%3ADownload%2Ba")
    private val file = Uri.parse("content://test/document/primary%3ADownload%2Babc.json")
    private fun pick(uri: Uri) = Intent().setData(uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or
        Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)

    private inner class Fixture : AutoCloseable {
        val context = instrumentation.targetContext
        val name = "chat-grants-${UUID.randomUUID()}"
        val prefs = context.getSharedPreferences(name, Context.MODE_PRIVATE)
        val reads = mutableSetOf<Uri>()
        val registry = PlatformSafGrants(prefs, { reads.toList() }, { reads.add(it) }, { reads.remove(it) })
        val workspace = WorkspaceFilesAccess(registry) { _, _ -> error("provider must not be queried") }
        val db = SQLiteDatabase.create(null)
        init {
            db.execSQL("CREATE TABLE composer(id INTEGER PRIMARY KEY, draft TEXT)")
            db.execSQL("CREATE TABLE conversations(id TEXT PRIMARY KEY, draft TEXT)")
            db.execSQL("CREATE TABLE messages(id TEXT PRIMARY KEY, role TEXT, blocks TEXT)")
        }
        fun collect(initial: Boolean = false) = registry.collectChatReads(initial) { keys ->
            DatabaseTransactions { db }.run { ChatGrantReferences.retained(it, keys) }
        }
        override fun close() { db.close(); context.deleteSharedPreferences(name) }
    }

    fun testPreReleaseGrantsAndSharedReferencesSurviveUntilLastOwner() {
        Fixture().use { f ->
            val orphan = Uri.parse("content://test/document/orphan")
            val unrelated = Uri.parse("content://test/document/other")
            f.reads.addAll(listOf(tree, file, orphan, unrelated))
            assertTrue(f.prefs.edit().putStringSet("exact-read-uris", setOf("$tree", "$file", "$orphan")).commit())
            val blocks = JSONArray().put(JSONObject().put("type", "text").put("text", "请读\n文件引用（未读取）：$file\n目录引用（未读取）：$tree")).toString()
            for (id in listOf("a", "b")) f.db.execSQL("INSERT INTO messages VALUES(?,'user',?)", arrayOf(id, blocks))
            f.db.execSQL("INSERT INTO messages VALUES('reply','assistant',?)", arrayOf(blocks))
            assertTrue(f.collect(initial = true))
            assertEquals(setOf(tree, file, unrelated), f.reads)
            assertTrue(f.workspace.grants().isEmpty())
            f.db.delete("messages", "id='a'", null)
            assertTrue(f.collect()); assertEquals(setOf(tree, file, unrelated), f.reads)
            f.db.delete("messages", "id='b'", null)
            assertTrue(f.collect()); assertEquals(setOf(unrelated), f.reads)
        }
    }

    fun testNewAndExistingDraftAndCopiedChildKeepExactPermissions() {
        Fixture().use { f ->
            assertTrue(f.registry.acceptChat(pick(tree), true))
            assertTrue(f.registry.acceptChat(pick(file), false))
            f.db.execSQL("INSERT INTO composer VALUES(1,?)", arrayOf("文件引用（未读取）：$file"))
            f.db.execSQL("INSERT INTO conversations VALUES('c',?)", arrayOf("$tree/document/child"))
            assertTrue(f.collect()); assertEquals(setOf(tree, file), f.reads)
            f.db.execSQL("UPDATE composer SET draft=?", arrayOf("文件引用（未读取）：${file}x"))
            assertTrue(f.collect()); assertEquals(setOf(tree), f.reads)
            f.db.delete("conversations", null, null)
            assertTrue(f.collect()); assertTrue(f.reads.isEmpty())
        }
    }

    fun testManualShareWinsOverChatAndStaleCleanup() {
        Fixture().use { f ->
            assertTrue(f.registry.acceptChat(pick(tree), true))
            assertTrue(f.workspace.grants().isEmpty())
            assertFalse(f.registry.collectChatReads { assertTrue(f.workspace.accept(pick(tree), true)); emptySet() })
            assertTrue(f.registry.acceptChat(pick(tree), true))
            assertTrue(f.collect()); assertEquals(listOf(tree), f.workspace.grants())
            f.workspace.revoke(tree); assertTrue(f.reads.isEmpty())
        }
    }

    fun testIncomingGrantIsHiddenPinnedAndPromotedOnlyByManualPick() {
        Fixture().use { f ->
            assertFalse(f.registry.beginIncoming(file, Intent.FLAG_GRANT_READ_URI_PERMISSION))
            assertTrue(f.registry.beginIncoming(file, pick(file).flags))
            assertTrue(f.registry.beginIncoming(file, 0))
            f.registry.endIncoming(file, false)
            assertTrue(f.collect()); assertEquals(setOf(file), f.reads)
            assertTrue(f.workspace.grants().isEmpty())
            f.db.execSQL("INSERT INTO composer VALUES(1, ?)", arrayOf("文件引用（未读取）：$file"))
            f.registry.endIncoming(file, true)
            assertTrue(f.collect()); assertEquals(setOf(file), f.reads)
            f.db.delete("composer", null, null)
            assertTrue(f.collect()); assertTrue(f.reads.isEmpty())
            assertTrue(f.registry.beginIncoming(file, pick(file).flags))
            assertTrue(f.workspace.accept(pick(file), false))
            f.registry.endIncoming(file, false)
            assertTrue(f.registry.beginIncoming(file, 0))
            f.registry.endIncoming(file, true)
            assertTrue(f.collect()); assertEquals(listOf(file), f.workspace.grants())
        }
    }
}
