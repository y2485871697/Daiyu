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

/** Standalone on-device check: exercise the built classes with isolated data, no installation. */
object TerminalShareDeviceCheck {
    @JvmStatic fun main(args: Array<String>) {
        val root = java.io.File(args.single()).canonicalFile
        check(root.isDirectory && root.name.startsWith("dy-share-test-") && root.list()?.isEmpty() == true)
        val paths = app.daiyu.android.references.TerminalReference
        val dir = checkNotNull(paths.checked(root, "项目 + 100%"))
        val child = checkNotNull(paths.checked(root, "项目 + 100%/子目录/子层/原 件.txt"))
        val file = java.io.File(child)
        check(file.parentFile!!.mkdirs())
        file.writeText("original")
        val uri = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3Aexample")
        val other = Uri.parse("content://com.android.externalstorage.documents/document/primary%3Aother")
        val folder = paths.format(uri, dir, true, "项目", true)
        val single = paths.format(other, child, false, "原 件.txt", false)
        check(!folder.contains("content://") && !single.contains("content://"))
        check(single.contains("只读") && folder.contains("读写原件"))
        val document = app.daiyu.android.references.PromptReferences.attachment(single.substringBefore('\n'), null)!!
        check(document.value == child)
        val directory = app.daiyu.android.references.PromptReferences.attachment(folder.substringBefore('\n'), null)!!
        val nested = java.io.File(directory.value, "子目录/子层/原 件.txt")
        nested.writeText("changed"); check(file.readText() == "changed")
        for (bad in listOf("../outside", "/elsewhere", "x/../y", "Android/data/app", "a\nb")) check(paths.checked(root, bad) == null)
        for (tree in listOf(true, false)) {
            val picker = app.daiyu.android.platform.PlatformSettingsAccess.pickerIntent(tree)
            check(picker.flags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION != 0)
            check(picker.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        }
        println("PASS paths, nested write, file, read-only, invalid names, picker flags")
        SQLiteDatabase.create(null).use { db ->
            db.execSQL("CREATE TABLE composer(id INTEGER PRIMARY KEY, draft TEXT)")
            db.execSQL("CREATE TABLE conversations(id TEXT PRIMARY KEY, draft TEXT)")
            db.execSQL("CREATE TABLE messages(id TEXT PRIMARY KEY, role TEXT, blocks TEXT)")
            val keys = setOf(uri.toString(), other.toString())
            fun keep() = DatabaseTransactions { db }.run { ChatGrantReferences.retained(it, keys) }
            db.execSQL("INSERT INTO composer VALUES(1,?)", arrayOf(single))
            val body = JSONArray().put(JSONObject().put("type", "text").put("text", folder)).toString()
            for (owner in listOf("a", "b")) db.execSQL("INSERT INTO messages VALUES(?,'user',?)", arrayOf(owner, body))
            check(keep() == keys)
            db.delete("messages", "id='a'", null); check(keep() == keys)
            db.delete("messages", null, null); check(keep() == setOf(other.toString()))
            db.delete("composer", null, null); check(keep().isEmpty())
            check(file.readText() == "changed")
        }
        println("PASS SQLite draft, shared references, last release, original retained")
    }
}
