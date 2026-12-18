package app.daiyu.android

import android.database.sqlite.SQLiteDatabase
import android.os.Debug
import app.daiyu.android.domain.*
import app.daiyu.android.domain.runtime.ExecutionPhase
import app.daiyu.android.domain.runtime.RunCheckpoint
import app.daiyu.android.storage.CheckpointCachePressure
import app.daiyu.android.storage.CheckpointJsonWriter
import app.daiyu.android.storage.RunCheckpointCodec
import app.daiyu.android.storage.RuntimeCheckpointReuse
import org.json.JSONArray
import org.json.JSONObject

/** Only in the isolated history check. Inject heap readings, never exhaust the phone. */
internal fun verifyCheckpointPressure() {
    val mib = 1024L * 1024
    var used = 150 * mib
    var probes = 0
    var spike = -1
    val gate = CheckpointCachePressure(512 * mib) {
        probes++
        if (probes == spike) 534177416L else used
    }
    val w = CheckpointJsonWriter(checkpointBuffers = RuntimeCheckpointReuse(), pressure = gate)
    val ref = CheckpointJsonWriter(maxEntries = 0, retainUtf8Fragments = false)
    val text = "z".repeat(657_123) + "中🙂</\"\n\u0000\\"
    val short = "工具\\\n".repeat(1000)
    val column = JSONArray().put(short).put(text)
    val limit = 1_500_000
    val expected = ref.writeRunningColumnUtf8(column, limit)
    fun empty() = check(gate.paused && w.retainedUtf8Bytes == 0L && w.utf8LengthChars == 0L && w.retainedChars == 0L)
    fun allocated() = checkNotNull(Debug.getRuntimeStat("art.gc.bytes-allocated")).toLong()
    val start = allocated()
    val before = w.writeRunningColumnUtf8(column, limit)
    val normal = allocated() - start
    check(before.contentEquals(expected) && w.retainedUtf8Bytes > 650_000 && w.utf8LengthChars > 0)
    val warm = w.retainedUtf8Bytes
    var span: CheckpointJsonWriter.Spelling? = null
    check(w.matchesColumn(column, before, text) { span = it })
    w.write(JSONObject().put("text", short))
    check(w.retainedChars > 0)
    used = 534177416L
    w.trimBeforeCheckpoint()
    empty()
    val t = allocated()
    val hot = w.writeRunningColumnUtf8(column, limit)
    val constrained = allocated() - t
    check(hot.contentEquals(expected) && w.matchesColumn(column, hot))
    empty()
    hot[4096] = (hot[4096].toInt() xor 1).toByte()
    check(!w.matchesColumn(column, hot))
    val next = text + "追加🙂"
    val extra = JSONArray().put(short).put(next)
    w.beginAppend(next, checkNotNull(span), before)
    try {
        val raw = w.writeRunningColumnUtf8(extra, limit)
        check(raw.contentEquals(ref.writeRunningColumnUtf8(extra, limit)) && w.appendedPrefixBytes > 0L)
    } finally { w.endAppend() }
    empty()
    used = 300 * mib
    check(w.writeRunningColumnUtf8(column, limit).contentEquals(expected))
    empty()
    used = 150 * mib
    check(w.writeRunningColumnUtf8(column, limit).contentEquals(expected) && w.retainedUtf8Bytes == warm)
    used = gate.stopAt - 32_768
    check(w.writeRunningColumnUtf8(column, limit).contentEquals(expected))
    empty()
    used = 150 * mib
    // Single field: boundary, new output, admission, then the 64 KiB recheck.
    probes = 0; spike = 4
    val one = JSONArray().put(text)
    check(w.writeRunningColumnUtf8(one, limit).contentEquals(ref.writeRunningColumnUtf8(one, limit)))
    check(probes == 4)
    empty()
    spike = -1; used = 510 * mib
    val small = JSONArray().put(short)
    check(w.writeRunningColumnUtf8(small, limit).contentEquals(ref.writeRunningColumnUtf8(small, limit)))
    empty()
    try {
        w.writeJsonUtf8(column, 8192)
        error("checkpoint byte limit bypassed")
    } catch (_: CheckpointJsonWriter.ByteLimitExceeded) { }
    val msg = Message(MessageId("save"), ConversationId("history"), RunId("active"), Message.ASSISTANT_ROLE,
        listOf(MessageBlock.Text("a", text), MessageBlock.Text("b", short)), RunStatus.RUNNING)
    val cp = RunCheckpoint(msg, emptyList(), ExecutionPhase.STREAMING, owner = "writer", revision = 2L)
    val full = RunCheckpointCodec.encodeUtf8(cp, w)
    check(full.contentEquals(RunCheckpointCodec.encodeUtf8(cp, ref)))
    empty()
    SQLiteDatabase.create(null).use { db ->
        db.execSQL("CREATE TABLE saved(payload TEXT NOT NULL)")
        db.execSQL("INSERT INTO saved VALUES(CAST(? AS TEXT))", arrayOf(full))
        db.rawQuery("SELECT CAST(payload AS BLOB) FROM saved", null).use { rows ->
            check(rows.moveToFirst())
            val raw = rows.getBlob(0)
            check(raw.contentEquals(full))
            val restored = RunCheckpointCodec.decode(String(raw, Charsets.UTF_8))
            check(restored.revision == cp.revision && restored.owner == cp.owner && restored.phase == cp.phase)
            check(restored.message.blocks == msg.blocks && restored.message.id == msg.id)
        }
    }
    used = 150 * mib
    check(w.writeRunningColumnUtf8(column, limit).contentEquals(expected) && w.retainedUtf8Bytes == warm)
    android.util.Log.i("DaiyuHistoryCheck", "checkpoint_pressure=ok warm=$warm paused=0 mid=65536 small=ok append=ok " +
        "limit=ok mismatch=ok resume=ok sqlite_recovered=${full.size} alloc_normal=$normal alloc_pressure=$constrained")
}
