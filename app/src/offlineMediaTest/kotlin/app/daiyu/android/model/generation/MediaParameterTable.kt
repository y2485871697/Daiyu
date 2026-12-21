package app.daiyu.android.model.generation

import org.json.JSONArray
import org.json.JSONObject

/** Read explicit combination matrices only. One row = one allowed combination, never a Cartesian product.
 * Column labels describe semantics, actual wire names and scalar types come from the table. */
internal object MediaParameterTable {
    private val column = Regex("""(?i)(.+?)\s*[:(（\[]\s*(string|integer|int|字符串|整数)\s*[)）\]]?""")
    fun read(t: MediaTarget, page: MediaPublicGuide): MediaLookupEvidence? {
        val lines = page.excerpt.lineSequence().map { it.trim().trim('|').replace("`", "").split('|').map(String::trim) }.toList()
        val headers = lines.indices.filter { i -> lines[i].size >= 2 && lines[i].all { column.matches(it) } }
        val start = headers.singleOrNull() ?: return null
        val columns = lines[start].map { requireNotNull(column.matchEntire(it)).groupValues }
        val rows = lines.drop(start+1).dropWhile { it.all { cell -> cell.matches(Regex(":?-{2,}:?")) } }.takeWhile { it.size > 1 }
        if (rows.size !in 1..120 || rows.any { it.size != columns.size }) return null
        val fields = linkedMapOf<String, PublisherField>()
        val all = JSONObject()
        val groups = List(rows.size) { JSONObject() }
        for ((i, col) in columns.withIndex()) {
            val values = rows.map { it[i] }
            val type = if (col[2].lowercase() in setOf("integer","int","整数")) "integer" else "string"
            val role = when {
                values.all { it.matches(Regex("[0-9]+:[0-9]+")) } -> "ratio"
                values.all { it.matches(Regex("[0-9]+(?:[.][0-9]+)?K|[0-9]+p")) } -> "resolution"
                t.video && values.all { it.toIntOrNull() != null } && Regex("(?i)duration|seconds|时长|秒").containsMatchIn(col[1]) -> "duration"
                else -> return null
            }
            val path = col[1].substringBefore(' ').trim()
            val field = runCatching { PublisherField(path, type) }.getOrNull() ?: return null
            if (fields.put(role,field) != null) return null
            val axis = role + "s"
            val data = values.map { if (role == "duration") it.toInt() else it }
            all.put(axis,JSONArray(data.distinct()))
            data.forEachIndexed { n, value -> groups[n].put(axis,JSONArray().put(value)) }
        }
        if (fields.keys != (if (t.video) setOf("ratio","resolution","duration") else setOf("ratio","resolution"))) return null
        val root = JSONObject().put("source",page.source).put("parameters",all).put("allow",JSONArray(groups))
        return try {
            val shape = PublisherShape(fields)
            val caps = MediaCapabilities.parse(root.toString(),t)
            MediaLookupEvidence(t,caps,false,document = true,publisher = shape)
        } catch (_: Exception) { null }
    }
}
