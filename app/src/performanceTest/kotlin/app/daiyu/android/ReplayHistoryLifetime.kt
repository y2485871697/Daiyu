package app.daiyu.android

import app.daiyu.android.domain.Message
import app.daiyu.android.domain.MessageBlock
import java.lang.ref.WeakReference
import java.util.IdentityHashMap
import org.json.JSONObject

/** Only records weak liveness, not reachability paths or heap bytes. Count large
 * owner-block strings once per admission, never touch lazy protocol spellings. */
internal class ReplayHistoryLifetime {
    private class Field(text: String, val tool: Boolean, val inBoth: Boolean) {
        val ref = WeakReference(text)
        val units = text.length
    }
    private val readers = ArrayList<WeakReference<Any>>()
    private val fields = ArrayList<Field>()
    private var omitted = 0
    private var indexed = 0
    private var oldIndex = 0L
    private var newIndex = 0L

    @Synchronized fun observe(reader: Any, original: List<Message>, effective: List<Message>) {
        if (readers.size >= 32) { omitted++; return }
        readers.add(WeakReference(reader))
        val sent = IdentityHashMap<String, Boolean>()
        val seen = IdentityHashMap<String, Boolean>()
        fun collect(rows: List<Message>, model: Boolean) {
            for (row in rows) for (block in row.blocks) {
                val value = when (block) {
                    is MessageBlock.Tool -> block.result
                    is MessageBlock.Text -> block.text
                    else -> null
                } ?: continue
                if (value.length < 16384) continue
                if (model) sent[value] = true
                else if (seen.put(value, true) == null) {
                    if (fields.size == 4096) { omitted++; continue }
                    fields.add(Field(value, block is MessageBlock.Tool, sent.containsKey(value)))
                    val spelling = row.protocolItems as? app.daiyu.android.context.SharedReceiptProtocol
                    if (spelling != null && block is MessageBlock.Tool) {
                        val old = spelling.originalIndexBytes(value)
                        if (old > 0) {
                            indexed++; oldIndex += old; newIndex += spelling.escapeIndexBytes
                        }
                    }
                }
            }
        }
        collect(effective, true)
        collect(original, false)
    }

    @Synchronized fun sample(point: String) {
        val result = JSONObject().put("stage", "history_lifetime").put("point", point)
            .put("observed", readers.size).put("readers", readers.count { it.get() != null }).put("omitted", omitted)
            .put("index_rows", indexed).put("index_old_bytes", oldIndex).put("index_bytes", newIndex)
        for (tool in listOf(true, false)) for (shared in listOf(true, false)) {
            val name = (if (tool) "tool" else "text") + if (shared) "_shared" else "_physical"
            var count = 0; var live = 0; var units = 0L; var liveUnits = 0L
            for (field in fields) if (field.tool == tool && field.inBoth == shared) {
                count++; units += field.units
                if (field.ref.get() != null) { live++; liveUnits += field.units }
            }
            result.put(name, org.json.JSONArray().put(count).put(live).put(units).put(liveUnits))
        }
        android.util.Log.i("DaiyuDbReplay", result.toString())
    }
}
