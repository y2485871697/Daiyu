package app.daiyu.android.storage

import android.database.sqlite.SQLiteDatabase
import org.json.JSONArray

/** Small, disposable display index for completed rows. No migration scan and no
 * change to messages. In particular this is not a provider/action receipt.
 * Keep both sides of one large protocol array, including optional later fields.
 * The middle is omitted ONLY if it is a complete list of plain JSON strings.
 * All other shapes take the full strict stream path. */
internal object HistoryDisplaySlice {
    private const val TABLE = "history_display_slice"
    private const val MAX = 8192
    private const val MIN_BYTES = 1048576
    private const val MAX_BYTES = 8388608

    // JsonReader proves syntax, not the segment schema. An extra field after
    // the first closing bracket must not turn an invalid segment into a hit.
    private val fields = setOf("message_id", "role", "blocks", "protocol")
    private fun eligible(tree: JSONArray, id: String): Boolean {
        if (tree.length() != 1) return false
        val segment = tree.getJSONObject(0)
        return segment.opt("message_id") == id && segment.opt("role") == "assistant" &&
            segment.optJSONArray("blocks") != null && segment.optJSONArray("protocol")?.length() == 0 &&
            segment.keys().asSequence().toSet() - "created_at" - "reported_reasoning" == fields
    }

    fun install(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS $TABLE(message_id TEXT PRIMARY KEY NOT NULL REFERENCES messages(id) ON DELETE CASCADE," +
            "bytes INTEGER NOT NULL,head BLOB NOT NULL,tail BLOB NOT NULL,stamp INTEGER)")
        db.execSQL("CREATE TRIGGER IF NOT EXISTS slice_delete BEFORE DELETE ON messages BEGIN DELETE FROM $TABLE WHERE message_id=OLD.id; END")
        db.execSQL("CREATE TRIGGER IF NOT EXISTS slice_update BEFORE UPDATE ON messages BEGIN DELETE FROM $TABLE WHERE message_id IN (OLD.id,NEW.id); END")
        // Byte positions throughout. No JSON extension, pattern matching on the
        // header, or decoding an untrusted tail as a SQL string. Reject NUL before
        // GLOB. Replace complete separators with a non-quote sentinel; any other
        // quote, control, high byte or escape makes the optimization inapplicable.
        val raw = "CAST(NEW.history_segments AS BLOB)"
        val marker = ",\"protocol\":[\""
        val first = "(instr(substr($raw,1,$MAX),CAST('$marker' AS BLOB))+${marker.length})"
        val last = "(length($raw)-$MAX+instr(substr($raw,-$MAX),CAST('\"]' AS BLOB)))"
        val middle = "substr($raw,$first,$last-$first)"
        // Accept escaped quotes and backslashes in JSON receipts as well. Reduce
        // pairs first so an even slash run cannot hide a string delimiter.
        val quoted = "replace(replace(CAST($middle AS TEXT),char(92,92),'.'),char(92,34),'.')"
        for (event in listOf("INSERT", "UPDATE OF history_segments")) {
            val insert = event == "INSERT"
            val invalidate = if (insert) "DELETE FROM $TABLE WHERE message_id=NEW.id;" else ""
            // Avoid scanning on streaming updates. Restrict scratch and disk size
            // independently; never put a large protocol body in a cursor window.
            db.execSQL("""CREATE TRIGGER IF NOT EXISTS slice_fill_${if (insert) "insert" else "update"} AFTER $event ON messages
                BEGIN $invalidate
                INSERT INTO $TABLE(message_id,bytes,head,tail,stamp)
                SELECT NEW.id,length($raw),substr($raw,1,$first-2),substr($raw,$last+1),NEW.created_at
                WHERE NEW.status='COMPLETED' AND NEW.role='assistant' AND typeof(NEW.history_segments)='text'
                  AND length($raw) BETWEEN $MIN_BYTES AND $MAX_BYTES
                  AND $first>${marker.length} AND $last>length($raw)-$MAX
                  AND instr($middle,x'00')=0
                  AND CASE WHEN instr($middle,x'5C')=0 THEN replace(CAST($middle AS TEXT),'","','.') NOT GLOB '*[^ -!#-~]*'
                      ELSE instr($quoted,char(92))=0 AND replace($quoted,'","','.') NOT GLOB '*[^ -!#-~]*' END;
                END""")
        }
    }

    // Existing installations have no slices. Populate only on a successful
    // strict near stream, under the current row revision in the display transaction.
    // Use the same wire reader to check any JSON round trip; a mismatch is a miss.
    fun remember(db: SQLiteDatabase, id: String, bytes: Long, stamp: Long?, tree: JSONArray) {
        check(db.inTransaction())
        if (bytes !in MIN_BYTES.toLong()..MAX_BYTES.toLong() || !eligible(tree, id)) return
        val text = tree.toString() ?: return
        if (text.length > MAX || !text.endsWith("}]")) return
        val data = text.toByteArray()
        if (data.size > MAX || data.decodeToString() != text) return
        val start = text.removeSuffix("}]")
        // Only an already-last empty protocol is eligible. Do not move a field.
        try {
            if (MessageDisplayStore.stripProtocols(text.reader()).toString() != text) return
        } catch (cancelled: java.util.concurrent.CancellationException) { throw cancelled }
        catch (cancelled: android.os.OperationCanceledException) { throw cancelled }
        catch (_: Exception) { return }
        if (!start.endsWith("\"protocol\":[]")) return
        val head = data.copyOf(data.size - 3)
        db.execSQL("INSERT OR IGNORE INTO $TABLE(message_id,bytes,head,tail,stamp) VALUES(?,?,?,?,?)",
            arrayOf(id, bytes, head, "]}]".toByteArray(), stamp))
    }

    class Hit(val bytes: Long, val stamp: Long?, val tree: JSONArray)

    fun read(db: SQLiteDatabase, id: String): Hit? {
        check(db.inTransaction())
        return db.rawQuery("SELECT bytes,head,tail,stamp FROM $TABLE WHERE message_id=? AND bytes BETWEEN $MIN_BYTES AND $MAX_BYTES " +
            "AND length(head) BETWEEN 1 AND $MAX AND length(tail) BETWEEN 1 AND $MAX", arrayOf(id)).use { cursor ->
            if (!cursor.moveToFirst()) return@use null
            val head = cursor.getBlob(1)
            val tail = cursor.getBlob(2)
            // Closing just the current array, segment and root must be valid:
            // a nested protocol field must never be projected out of a block.
            fun parse(bytes: ByteArray) = SQLiteText.readBoundUtf8(bytes) { input ->
                val budget = NearDisplaySegments.Budget(input)
                MessageDisplayStore.stripProtocols(budget, budget)
            }
            try {
                val end = "]}]".toByteArray()
                val first = parse(head + end)
                if (first.length() != 1 || !first.getJSONObject(0).has("protocol")) return@use null
                val tree = if (end.contentEquals(tail)) first else parse(head + tail)
                if (!eligible(tree, id)) return@use null
                Hit(cursor.getLong(0), if (cursor.isNull(3)) null else cursor.getLong(3), tree)
            } catch (cancelled: java.util.concurrent.CancellationException) { throw cancelled }
            catch (cancelled: android.os.OperationCanceledException) { throw cancelled }
            catch (_: Exception) { null }
        }
    }
}
