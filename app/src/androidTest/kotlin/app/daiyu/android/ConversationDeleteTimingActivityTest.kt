package app.daiyu.android

import android.database.sqlite.SQLiteDatabase
import android.os.SystemClock
import android.util.Log
import androidx.compose.ui.test.*
import app.daiyu.android.diagnostics.RuntimeDiagnostics
import app.daiyu.android.domain.Message
import app.daiyu.android.domain.RunStatus
import app.daiyu.android.storage.ConversationSpaceReclaim
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class ConversationDeleteTimingActivityTest : WiredActivityTestCase() {
    fun testStoragePhasesByPayloadAndWriterContention() {
        val previous = RuntimeDiagnostics.enabled
        RuntimeDiagnostics.enabled = true
        try {
            val db = fixture.database.writableDatabase
            fun pragma(name: String) = db.rawQuery("PRAGMA $name", null).use {
                check(it.moveToFirst()); it.getString(0)
            }
            val mode = pragma("journal_mode")
            Log.i("DaiyuDeleteProbe", "mode=$mode sync=${pragma("synchronous")} page=${pragma("page_size")} " +
                "auto=${pragma("wal_autocheckpoint")} secure=${pragma("secure_delete")}")
            val survivor = fixture.database.create("default")
            fun runCase(label: String, rows: Int, bytes: Int, holdWriter: Boolean = false) {
                val id = fixture.database.create("default").id
                // Fixed row count, varying overflow pages. Only storage is exercised, never model input.
                val payload = "[\"" + "x".repeat(bytes) + "\"]"
                db.beginTransaction()
                try {
                    repeat(rows) { n ->
                        db.execSQL("INSERT INTO messages(id,conversation_id,run_id,role,blocks,status,protocol,history_segments) " +
                            "VALUES(?,?,?,?,?,?,?,?)", arrayOf("$label-$n", id.value, "r$n", Message.USER_ROLE,
                                "[]", RunStatus.COMPLETED.name, "[]", payload))
                    }
                    db.setTransactionSuccessful()
                } finally { db.endTransaction() }
                val start = SystemClock.elapsedRealtime()
                val entered = CountDownLatch(1)
                val result = AtomicReference<Boolean?>()
                val finished = CountDownLatch(1)
                val times = LongArray(4)
                if (holdWriter) db.beginTransaction()
                try {
                    mainThread {
                        fixture.controller.mutateGenerationOwners(setOf(id.value), completed = { ok ->
                            times[3] = SystemClock.elapsedRealtime()
                            result.set(ok)
                            finished.countDown()
                        }) {
                            times[0] = SystemClock.elapsedRealtime()
                            entered.countDown()
                            fixture.database.deleteConversations(setOf(id))
                            times[1] = SystemClock.elapsedRealtime()
                        }
                    }
                    check(entered.await(10, TimeUnit.SECONDS))
                    if (holdWriter) {
                        Thread.sleep(800)
                        assertTrue(fixture.controller.dataBusy)
                    }
                } finally { if (holdWriter) db.endTransaction() }
                check(finished.await(60, TimeUnit.SECONDS))
                assertEquals(true, result.get())
                assertFalse(fixture.controller.dataBusy)
                val events = RuntimeDiagnostics.export()
                val stages = (0 until events.length()).map { events.getJSONObject(it) }
                    .filter { it.optString("stage") == "CONVERSATION_DELETE" }
                val end = stages.last { it.optString("code") == "DELETE_COMMIT_RETURNED" }
                val marks = stages.filter { it.optLong("span") == end.getLong("span") &&
                    it.optLong("process_started_ns") == end.getLong("process_started_ns") }.associateBy { it.getString("code") }
                val enteredTx = marks.getValue("DELETE_TX_ENTERED")
                val commit = marks.getValue("DELETE_COMMIT_BEGIN")
                val wait = enteredTx.getLong("elapsed_ms")
                val work = commit.getLong("elapsed_ms") - wait
                val commitMs = end.getLong("elapsed_ms") - commit.getLong("elapsed_ms")
                val cpu = end.getLong("revision_or_count") - commit.getLong("revision_or_count")
                val cleanup = stages.last { it.optString("code") == "DELETE_CLEANUP_FINISHED" }
                val cleared = stages.last { it.optString("code") == "DELETE_COMPLETED" }
                times[2] = cleanup.getLong("time_ms") - cleared.getLong("time_ms")
                Log.i("DaiyuDeleteProbe", "case=$label bytes=${rows.toLong()*bytes} rows=$rows " +
                    "workerMs=${times[0]-start} waitMs=$wait deleteMs=$work commitMs=$commitMs commitCpuMs=$cpu " +
                    "walBefore=${marks.getValue("DELETE_TX_WAIT").getLong("bytes_or_size")} " +
                    "walAtCommit=${commit.getLong("bytes_or_size")} walAfter=${end.getLong("bytes_or_size")} " +
                    "cleanupMs=${times[2]} tailMs=${times[3]-times[1]} totalMs=${times[3]-start}")
                assertTrue(fixture.database.conversations().none { it.id == id })
                assertTrue(fixture.database.conversations().any { it.id == survivor.id })
                if (holdWriter) assertTrue("writer contention must precede COMMIT", wait >= 500L)
            }
            runCase("small", 128, 256)
            runCase("medium", 128, 64 * 1024)
            runCase("large", 128, 512 * 1024)
            runCase("smallAfterLarge", 128, 256)
            runCase("writerHeld", 128, 256, holdWriter = true)
        } finally { RuntimeDiagnostics.enabled = previous }
    }

    fun testLargeDeleteDefersOnlyCompactionAndResumesAfterReopen() {
        val file = java.io.File.createTempFile("delete-trim", ".db", instrumentation.targetContext.cacheDir)
        fun open() = SQLiteDatabase.openOrCreateDatabase(file, null).also { it.enableWriteAheadLogging() }
        fun SQLiteDatabase.number(sql: String) = rawQuery(sql, null).use { check(it.moveToFirst()); it.getLong(0) }
        try {
            open().use { db ->
                db.execSQL("PRAGMA main.auto_vacuum=FULL")
                db.execSQL("CREATE TABLE probe(id INTEGER PRIMARY KEY, body BLOB)")
                db.execSQL("INSERT INTO probe VALUES(1,zeroblob(20971520)), (2,zeroblob(1048576))")
                val secure = db.number("PRAGMA secure_delete")
                val sync = db.number("PRAGMA synchronous")
                for (commit in listOf(false, true)) {
                    db.beginTransaction()
                    try {
                        db.execSQL("DELETE FROM probe WHERE id=1")
                        ConversationSpaceReclaim.deferLargeTrim(db)
                        assertEquals(2L, db.number("PRAGMA auto_vacuum"))
                        if (commit) db.setTransactionSuccessful()
                    } finally { db.endTransaction() }
                    assertEquals(if (commit) 1L else 2L, db.number("SELECT count(*) FROM probe"))
                    if (!commit) {
                        assertEquals(1L, db.number("PRAGMA auto_vacuum"))
                        assertFalse(ConversationSpaceReclaim.step(db))
                    }
                }
                assertEquals(secure, db.number("PRAGMA secure_delete"))
                assertEquals(sync, db.number("PRAGMA synchronous"))
            }
            open().use { db ->
                val initial = db.number("PRAGMA freelist_count")
                assertTrue(initial > 256L)
                assertTrue(ConversationSpaceReclaim.step(db))
                assertTrue(initial - db.number("PRAGMA freelist_count") in 1L..256L)
                db.execSQL("INSERT INTO probe VALUES(3,zeroblob(1048576))")
                var turns = 0
                while (ConversationSpaceReclaim.step(db)) check(++turns < 128)
                assertEquals(0L, db.number("PRAGMA freelist_count"))
                assertEquals(1L, db.number("PRAGMA auto_vacuum"))
                assertEquals(2L, db.number("SELECT count(*) FROM probe WHERE id IN (2,3) AND length(body)=1048576"))
                assertEquals("ok", db.rawQuery("PRAGMA quick_check", null).use { check(it.moveToFirst()); it.getString(0) })
            }
        } finally { SQLiteDatabase.deleteDatabase(file) }
    }

    fun testBusyDrawerAndChatStaySilentThenSwitchWithoutLosingDraft() {
        val source = fixture.database.create("default")
        val destination = fixture.database.create("default")
        val deleted = fixture.database.create("default")
        fixture.database.draft(source.id, "preserve")
        mainThread { activity.select(source) }
        ui.onNodeWithContentDescription("打开侧边栏").performClick()
        val tag = "drawer-conversation:${destination.id.value}"
        awaitUniqueTag(tag)
        val release = CountDownLatch(1)
        val result = AtomicReference<Boolean?>()
        val start = SystemClock.elapsedRealtime()
        try {
            mainThread {
                fixture.controller.mutateGenerationOwners(setOf(deleted.id.value), completed = { result.set(it) }) {
                    check(release.await(30, TimeUnit.SECONDS))
                    fixture.database.deleteConversations(setOf(deleted.id))
                }
            }
            ui.waitForIdle()
            assertTrue(fixture.controller.dataBusy)
            assertTrue(fixture.controller.dataStatus.orEmpty().contains("正在删除会话"))
            assertNull(fixture.controller.dataStatusForDisplay)
            node("drawer-data-progress").assertDoesNotExist()
            ui.onNodeWithText("正在删除会话", substring = true, useUnmergedTree = true).assertDoesNotExist()
            ui.onNodeWithTag("chat-status").assertDoesNotExist()
            node(tag).performClick()
            assertEquals(source.id.value, fixture.controller.preferences.getString("selected", null))
            assertTrue(fixture.controller.dataBusy)
        } finally { release.countDown() }
        val released = SystemClock.elapsedRealtime()
        awaitControl("delete result received") { result.get() != null && !fixture.controller.dataBusy }
        assertEquals(true, result.get())
        val ready = SystemClock.elapsedRealtime()
        ui.waitForIdle()
        node("drawer-data-progress").assertDoesNotExist()
        node(tag).performClick()
        awaitControl("sidebar accepted after deletion") {
            fixture.controller.preferences.getString("selected", null) == destination.id.value
        }
        assertEquals("preserve", fixture.database.visibleConversation(source.id)?.draft)
        Log.i("DaiyuDeleteProbe", "busyUiMs=${released-start} releaseToReadyMs=${ready-released} " +
            "readyThroughSwitchMs=${SystemClock.elapsedRealtime()-ready}")
    }
}
