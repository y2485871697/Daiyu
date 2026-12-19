package app.daiyu.android.model.generation

import org.json.JSONArray
import org.json.JSONObject

/** Typed Markdown lists. Only literal standard dimensions from one string field, not
 * arbitrary numbers, response samples, bounds or the union of legacy model enums. */
internal object MediaTypedFields {
    private val item = Regex("""(?m)^[-*] `([A-Za-z][A-Za-z0-9._-]*):[ \t]*([^`\n]+)`""")
    private val standard = Regex("(?i)\\b(?:standard|recommended) (?:sizes?|dimensions?)\\b|标准尺寸|推荐尺寸")
    private val pixels = Regex("""`([1-9][0-9]{1,4}x[1-9][0-9]{1,4})`""")
    private fun fields(text: String): List<Pair<MatchResult,String>> {
        val section = MediaGuideLinks.section.findAll(text).singleOrNull() ?: return emptyList()
        val request = text.substring(section.range.last+1).substringBefore("\n### ")
        val rows = item.findAll(request).take(129).toList()
        if (rows.size > 128) return emptyList()
        return rows.mapIndexed { i,m -> m to request.substring(m.range.last+1,rows.getOrNull(i+1)?.range?.first ?: request.length) }
    }
    fun declares(text: String, id: String): Boolean = fields(text).any { (header, block) ->
        Regex("(?i)^(?:model|model_id|modelId|模型)$").matches(header.groupValues[1]) &&
            (header.groupValues[2].contains("\"$id\"") || block.contains("\"$id\"") || block.contains("`$id`"))
    }
    fun read(t: MediaTarget, page: MediaPublicGuide): MediaLookupEvidence? {
        if (t.video || !declares(page.excerpt,t.model.substringAfterLast('/'))) return null
        val (path, values) = fields(page.excerpt).mapNotNull { (header, block) ->
            if (!header.groupValues[2].matches(Regex("(?i)(?:optional |required )?string\\b.*"))) return@mapNotNull null
            val lines = block.lineSequence().filter { standard.containsMatchIn(it) }.map { line ->
                pixels.findAll(line.substring(standard.find(line)!!.range.last+1)).map { it.groupValues[1] }.distinct().toList()
            }.distinct().toList()
            val sizes = lines.singleOrNull()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            header.groupValues[1] to sizes
        }.singleOrNull() ?: return null
        return runCatching {
            val shape = PublisherShape(mapOf("size" to PublisherField(path,"string")))
            val root = JSONObject().put("source",page.source).put("parameters",JSONObject().put("resolutions",JSONArray(values)))
            val caps = MediaCapabilities.parse(root.toString(),t)
            require(caps.fixedSizeOnly)
            MediaLookupEvidence(t,caps,false,document=true,publisher=shape)
        }.getOrNull()
    }
}
