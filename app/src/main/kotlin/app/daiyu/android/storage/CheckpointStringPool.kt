package app.daiyu.android.storage

import org.json.JSONArray
import org.json.JSONObject

/** Self-contained storage envelope; paths replace only null placeholders, never user JSON. */
internal object CheckpointStringPool {
    internal const val MIN_CHARS = 64 * 1024
    internal const val MAX_ITEMS = 1024
    private const val MAX_DEPTH = 64
    private val envelopeKeys = setOf("checkpoint_storage", "payload", "strings", "references")

    // Fed only JSON values (never object keys) by the expanded UTF-8 sizing pass.
    class Scan {
        private val counts = HashMap<String, Int>()
        private var first: String? = null
        private var occurrences = 0

        fun visit(value: Any?, depth: Int) {
            require(depth <= MAX_DEPTH)
            if (value !is String || value.length < MIN_CHARS) return
            // Owner and history commonly contain exactly one long immutable
            // value. Avoid hashing it at all; a second distinct value promotes
            // the original count to the ordinary map in encounter order.
            if (counts.isEmpty()) {
                val saved = first
                if (saved == null || value == saved) {
                    if (saved == null) first = value
                    occurrences++
                    return
                }
                counts[saved] = occurrences
                first = null
            }
            val count = counts[value]
            if (count != null || counts.size < MAX_ITEMS) counts[value] = (count ?: 0) + 1
        }

        fun mayOverlap(lengths: Set<Int>): Boolean = lengths.isNotEmpty() &&
            (first?.let { it.length in lengths } == true || counts.keys.any { it.length in lengths })

        fun pack(root: JSONObject): JSONObject = if (counts.isEmpty() && occurrences < 2) root
            else packCounted(root, counts, first)
    }

    private fun packCounted(root: JSONObject, counts: Map<String, Int>, single: String?): JSONObject {
        val indices = HashMap<String, Int>()
        val strings = JSONArray()
        counts.forEach { (text, count) -> if (count > 1) { indices[text] = strings.length(); strings.put(text) } }
        if (single != null) strings.put(single)
        if (strings.length() == 0) return root
        fun indexOf(text: String): Int? = when {
            text.length < MIN_CHARS -> null
            single == null -> indices[text]
            text == single -> 0
            else -> null
        }
        val references = JSONArray()
        // Reuse the traversal stack. JSONArray copies the path only for actual references.
        val path = ArrayList<Any>(MAX_DEPTH)
        // Only strings selected for pooling change their immediate parent. Do not
        // copy all key lists or rewrite every unchanged object on each delta.
        fun replace(value: Any?): Boolean {
            require(path.size <= MAX_DEPTH)
            when (value) {
                is String -> indexOf(value)?.let { index ->
                    require(references.length() < MAX_ITEMS)
                    references.put(JSONArray().put(JSONArray(path)).put(index))
                    return true
                }
                is JSONObject -> {
                    var pending: ArrayList<String>? = null
                    val keys = value.keys()
                    while (keys.hasNext()) {
                        val key = keys.next()
                        path.add(key)
                        if (replace(value.get(key))) {
                            val changes = pending ?: ArrayList<String>(2).also { pending = it }
                            changes.add(key)
                        }
                        path.removeAt(path.lastIndex)
                    }
                    pending?.forEach { key -> value.put(key, JSONObject.NULL) }
                }
                is JSONArray -> for (i in 0 until value.length()) {
                    path.add(i)
                    if (replace(value.get(i))) value.put(i, JSONObject.NULL)
                    path.removeAt(path.lastIndex)
                }
            }
            return false
        }
        replace(root)
        return envelope(root, strings, references)
    }

    internal fun envelope(root: JSONObject, strings: JSONArray, references: JSONArray) =
        JSONObject().put("checkpoint_storage", 1).put("payload", root)
            .put("strings", strings).put("references", references)

    fun unpack(value: JSONObject, limit: Int): JSONObject {
        if (!value.has("checkpoint_storage")) return value
        require(value.keys().asSequence().toSet() == envelopeKeys)
        require(value.get("checkpoint_storage") == 1)
        val root = value.getJSONObject("payload")
        val strings = value.getJSONArray("strings")
        val refs = value.getJSONArray("references")
        require(strings.length() in 1..MAX_ITEMS && refs.length() in 2..MAX_ITEMS)
        val pool = (0 until strings.length()).map { strings.get(it).also { text ->
            require(text is String && text.length >= MIN_CHARS)
        } as String }
        require(pool.toSet().size == pool.size)
        val seen = HashSet<String>()
        val uses = IntArray(pool.size)
        for (i in 0 until refs.length()) {
            val ref = refs.getJSONArray(i)
            require(ref.length() == 2 && ref.get(1) is Int)
            val index = ref.getInt(1)
            require(index in pool.indices)
            val path = ref.getJSONArray(0)
            require(path.length() in 1..MAX_DEPTH && seen.add(path.toString()))
            var parent: Any = root
            for (j in 0 until path.length() - 1) parent = child(parent, path.get(j))
            val key = path.get(path.length() - 1)
            require(child(parent, key) === JSONObject.NULL)
            when (parent) {
                is JSONObject -> parent.put(key as String, pool[index])
                is JSONArray -> parent.put(key as Int, pool[index])
                else -> error("invalid_checkpoint_reference")
            }
            uses[index]++
        }
        require(uses.all { it >= 2 })
        CheckpointJsonWriter().measureUtf8(root, limit)
        return root
    }

    private fun child(parent: Any, key: Any): Any = when (parent) {
        is JSONObject -> { require(key is String && parent.has(key)); parent.get(key) }
        is JSONArray -> { require(key is Int && key in 0 until parent.length()); parent.get(key) }
        else -> error("invalid_checkpoint_reference")
    }
}
