package app.daiyu.android.diagnostics

import org.json.JSONArray
import org.json.JSONObject
import java.util.ArrayDeque

/** Process-local, opt-in receipts. IDs are opaque; neither text nor content hashes are retained. */
internal class ReplyBodyDrawTrace(private val clock: () -> Long = System::currentTimeMillis) {
    private data class Draw(val owner: Long, val chars: Int, val start: Int, val end: Int,
        val cursor: Int?, val drawn: Boolean)
    private data class Receipt(val time: Long, val source: Long, val before: Draw, val after: Draw,
        val sameSpan: Boolean, val backwards: Boolean) {
        fun json() = JSONObject().put("time_ms", time).put("draw_source", source)
            .put("previous_owner", before.owner).put("owner", after.owner)
            .put("previous_source_chars", before.chars).put("source_chars", after.chars)
            .put("same_source_span", sameSpan).put("cursor_backwards", backwards)
            .put("previous_cursor_chars", before.cursor ?: JSONObject.NULL)
            .put("cursor_chars", after.cursor ?: JSONObject.NULL)
            .put("previous_source_drawn", before.drawn).put("source_drawn", after.drawn)
    }

    private val sources = object : LinkedHashMap<Long, Draw>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, Draw>?) = size > 128
    }
    private val receipts = ArrayDeque<Receipt>()
    private var enabled = false

    @Synchronized fun setEnabled(value: Boolean) {
        if (enabled != value) sources.clear()
        enabled = value
    }

    @Synchronized fun observe(source: Long, owner: Long, chars: Int, start: Int, end: Int,
        cursor: Int?, drawn: Boolean) {
        if (!enabled || chars == 0 || owner == 0L || (cursor == null && !drawn)) return
        val after = Draw(owner, chars, start, end, cursor, drawn)
        val before = sources.put(source, after) ?: return
        val sameSpan = before.chars == chars && before.start == start && before.end == end
        val backwards = sameSpan && !drawn && cursor != null &&
            (before.drawn || before.cursor?.let { cursor < it } == true)
        if (before.owner == owner && !backwards) return
        if (receipts.size == MAX_RECEIPTS) receipts.removeFirst()
        receipts.addLast(Receipt(clock(), source, before, after, sameSpan, backwards))
    }

    @Synchronized fun export() = JSONArray().apply { receipts.forEach { put(it.json()) } }

    @Synchronized fun clear() {
        sources.clear()
        receipts.clear()
    }

    companion object { internal const val MAX_RECEIPTS = 48 }
}
