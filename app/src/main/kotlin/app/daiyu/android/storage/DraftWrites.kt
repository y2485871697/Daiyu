package app.daiyu.android.storage

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import app.daiyu.android.domain.ConversationId
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** FIFO per helper; workers use the already opened connection pool, never the
 * helper monitor, UI, runtime lease or controller. A fence captures a finite
 * prefix. Do not wait for the writer from inside an existing transaction. */
internal class DraftWrites {
    private val worker = ThreadPoolExecutor(1, 1, 10L, TimeUnit.SECONDS, ArrayBlockingQueue<Runnable>(128),
        java.util.concurrent.ThreadFactory { task -> Thread(task, "draft-storage") }).apply {
        allowCoreThreadTimeOut(true)
    }
    private class Ticket(val db: SQLiteDatabase) { val done = CountDownLatch(1) }
    private var tail: Ticket? = null
    private var pendingChars = 0L
    @Synchronized fun enqueue(db: SQLiteDatabase, owner: ConversationId?, text: String, failed: () -> Unit) {
        check(!db.inTransaction() && db.isOpen && !db.isReadOnly)
        check(pendingChars == 0L || pendingChars + text.length <= 4L * 1024 * 1024) { "草稿写入队列已满" }
        val ticket = Ticket(db)
        worker.execute {
            try {
                val values = ContentValues().apply { put("draft", text) }
                val count = if (owner == null) db.update("composer", values, "id=1", null)
                    else db.update("conversations", values, "id=?", arrayOf(owner.value))
                check(count == 1)
            } catch (_: Exception) {
                failed()
            } finally {
                synchronized(this) {
                    pendingChars -= text.length
                    if (tail === ticket) tail = null
                }
                ticket.done.countDown()
            }
        }
        tail = ticket
        pendingChars += text.length
    }
    fun await() {
        val last = synchronized(this) { tail } ?: return
        check(!last.db.inTransaction()) { "草稿仍在保存，请稍后重试" }
        try { last.done.await() } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            throw interrupted
        }
    }
}
