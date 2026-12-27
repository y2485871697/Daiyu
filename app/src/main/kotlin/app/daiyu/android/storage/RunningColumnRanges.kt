package app.daiyu.android.storage

import android.database.sqlite.SQLiteDatabase
import app.daiyu.android.domain.Message
import app.daiyu.android.domain.RunStatus

/** Disjoint portions of ONE already verified, uncacheable checkpoint. Only bind the
 * measured ranges, never the stale suffix. This is not evidence for a later read. */
internal class RunningColumnRanges(private val bytes: ByteArray, private val body: Int, private val history: Int) {
    init {
        require(body >= 0 && history > CommitMessageDecodeReuse.MAX_WITNESS_BYTES && body <= bytes.size - history)
    }
    val size get() = body + history
    val count get() = if (body > 0) 2 else 1

    @android.annotation.TargetApi(35)
    fun update(db: SQLiteDatabase, message: Message, protocol: ByteArray?) {
        check(db.inTransaction() && message.status == RunStatus.RUNNING && message.error == null)
        val blocks = if (body == 0) "" else ",blocks=CAST(? AS TEXT)"
        val items = if (protocol == null) "" else ",protocol=CAST(? AS TEXT)"
        val sql = "UPDATE messages SET status=?,error=?$blocks$items,history_segments=CAST(? AS TEXT) " +
            "WHERE id=? AND conversation_id=? AND run_id=? AND role='assistant' AND status='RUNNING'"
        db.createRawStatement(sql).use { statement ->
            statement.bindText(1, message.status.name)
            statement.bindNull(2)
            var i = 3
            if (body != 0) statement.bindBlob(i++, bytes, 0, body)
            if (protocol != null) statement.bindBlob(i++, protocol, 0, protocol.size)
            statement.bindBlob(i++, bytes, body, history)
            statement.bindText(i++, message.id.value)
            statement.bindText(i++, message.conversationId.value)
            statement.bindText(i, message.runId.value)
            check(!statement.step())
            check(db.lastChangedRowCount.toLong() == 1L) { "运行消息已结束，拒绝迟到检查点" }
        }
    }
}
