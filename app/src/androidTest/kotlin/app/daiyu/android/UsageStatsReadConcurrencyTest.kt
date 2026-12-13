package app.daiyu.android

import android.os.Build
import android.test.InstrumentationTestCase
import app.daiyu.android.context.ContextService
import app.daiyu.android.storage.ConversationDatabase
import app.daiyu.android.ui.RetainedConversationData
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@Suppress("DEPRECATION")
class UsageStatsReadConcurrencyTest : InstrumentationTestCase() {
    fun testStatsSeesCommittedSnapshotWithoutWaitingForWalWriter() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) return
        val context = testContext(instrumentation.targetContext, "stats-read-${UUID.randomUUID()}-")
        val store = ConversationDatabase(context)
        val reader = Executors.newSingleThreadExecutor()
        try {
            val stats = RetainedConversationData(store, ContextService(context, store))
            val owner = store.create()
            val db = store.writableDatabase
            assertTrue(db.isWriteAheadLoggingEnabled)
            assertEquals(1, stats.stats().currentConversations)

            db.beginTransaction()
            try {
                store.draft(owner.id, "draft awaiting commit")
                store.create()
                // The writer remains open for the entire read. Asking for its connection
                // would block here; the read snapshot must not see its uncommitted changes.
                val pending = reader.submit<Int> { stats.stats().currentConversations }
                assertEquals(1, pending.get(4, TimeUnit.SECONDS))
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
            assertEquals(2, stats.stats().currentConversations)
        } finally {
            reader.shutdown()
            try {
                assertTrue(reader.awaitTermination(8, TimeUnit.SECONDS))
            } finally {
                store.close()
                context.deleteDatabase("conversations.db")
            }
        }
    }
}
