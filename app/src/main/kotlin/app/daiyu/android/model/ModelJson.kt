package app.daiyu.android.model

import app.daiyu.android.memory.Dmr
import app.daiyu.android.memory.DmrArea
import org.json.JSONArray
import org.json.JSONObject

/** Compact JSON in platform key order. The same walk serves the POST, receipt length
 * checks and immutable protocol snapshots. A media substitution is a POST-only capability. */
internal abstract class ModelJson(chunkChars: Int = 8192) {
    private val quoteChars = chunkChars.coerceAtLeast(2)
    protected abstract fun append(text: String, start: Int, end: Int)
    protected open fun checkActive() = Unit
    protected open fun mediaField(parent: Any, key: String?, inherited: Boolean) = false
    protected open fun media(value: String) = false

    private fun literal(text: String) = append(text, 0, text.length)

    fun write(node: Any?, attachment: Boolean = false) {
        checkActive()
        when (node) {
            is JSONObject -> {
                literal("{")
                val keys = node.keys()
                var first = true
                while (keys.hasNext()) {
                    val key = keys.next()
                    if (!first) literal(",")
                    first = false
                    quoted(key)
                    literal(":")
                    write(node.get(key), mediaField(node, key, attachment))
                }
                literal("}")
            }
            is JSONArray -> {
                literal("[")
                for (index in 0 until node.length()) {
                    if (index > 0) literal(",")
                    write(node.get(index), mediaField(node, null, attachment))
                }
                literal("]")
            }
            is String -> if (!attachment || !media(node)) quoted(node)
            null, JSONObject.NULL -> literal("null")
            is Number -> literal(JSONObject.numberToString(node))
            is Boolean -> literal(node.toString())
            else -> error("Unsupported JSON value")
        }
    }

    // Retain platform escaping, including its slash policy. Omit only interior
    // quotes and never split a UTF-16 pair or context-sensitive </ sequence.
    private fun quoted(value: String) {
        if (value.length <= quoteChars) {
            literal(JSONObject.quote(value))
            return
        }
        var start = 0
        while (start < value.length) {
            checkActive()
            var end = start + minOf(quoteChars, value.length - start)
            if (end < value.length && (Character.isSurrogatePair(value[end - 1], value[end]) ||
                    value[end - 1] == '<' && value[end] == '/')) end--
            // Plain ASCII chunks need neither a substring nor a quoted copy.
            // Anything with platform-dependent escaping still uses JSONObject.
            var i = start
            while (i < end) {
                val c = value[i]
                if (c !in ' '..'~' || c == '"' || c == '\\' || c == '/') break
                i++
            }
            if (i == end) {
                if (start == 0) literal("\"")
                append(value, start, end)
                if (end == value.length) literal("\"")
            } else {
                val part = JSONObject.quote(value.substring(start, end))
                append(part, if (start == 0) 0 else 1, if (end == value.length) part.length else part.length - 1)
            }
            start = end
        }
    }
}

/** No unquoted shortcuts, hashes or approximate lengths at a history boundary. */
internal object ProtocolJson {
    fun length(row: JSONObject): Long {
        var length = 0L
        object : ModelJson() {
            override fun append(text: String, start: Int, end: Int) { length += end - start }
        }.write(row)
        return length
    }

    // Only materialize a contiguous string when the protocol contract actually requires one.
    // Size large receipts first so builder growth never leaves several large backing arrays live.
    fun encode(row: JSONObject, length: Long = ProtocolJson.length(row),
        area: DmrArea = DmrArea.RECEIPT): String {
        if (length < 8192) return row.toString()
        val owner = Dmr.owner()
        val bytes = length * 2L
        return Dmr.track(area, bytes, owner).use {
            val result = StringBuilder(Math.toIntExact(length))
            object : ModelJson(Dmr.chunkBytes(32 * 1024) / 4) {
                override fun append(text: String, start: Int, end: Int) { result.append(text, start, end) }
            }.write(row)
            check(result.length.toLong() == length)
            Dmr.observe(area, bytes, owner)
            result.toString()
        }
    }
}
