package app.daiyu.android.model.generation

import app.daiyu.android.model.generation.MediaSearchResults.Candidate
import org.json.JSONArray
import org.json.JSONObject

/** Ranking is navigation only. No score identifies a publisher, authorizes a GET or supplies a value. */
internal object MediaPageChoice {
    private val docs = Regex("""(?i)\b(?:docs?|developers?|documentation|manuals?|help)\b|开发者|文档""")
    private val reference = Regex("""(?i)api[ /_-]*(?:reference|docs?|documentation)|request[ _-]*(?:body|parameters)|接口文档|请求参数|API\s*(?:文档|参考)""")
    private val excluded = Regex("""(?i)\b(?:aggregator|unofficial|proxy|tutorial|third[ -]party)\b|教程|聚合|中转|非官方|第三方""")
    private val secondary = Regex("""(?i)\b(?:news|blog|changelog|announcement|pricing|release notes|model card)\b|新闻|定价|更新日志""")

    fun order(t: MediaTarget, hits: List<Candidate>): List<Candidate> {
        val name = MediaPublicGuide.printedName(t) ?: return emptyList()
        val relevant = hits.filterNot { excluded.containsMatchIn(it.description.substringBeforeLast(" | ")) }
        val related = relevant.filter { name.containsMatchIn(it.description) }.map { it.url.host }.toSet()
        val operation = when {
            t.video -> Regex("""(?i)videos?[ /_-]+generat(?:e|ion)|generate videos?|(?:text|image)[ _-]?to[ _-]?video|视频生成|[图文]生视频""")
            t.hasImage -> Regex("""(?i)images?[ /_-]+edit|edit images?|image[ _-]?to[ _-]?image|图生图|图像编辑""")
            else -> Regex("""(?i)images?[ /_-]+generat(?:e|ion)|generate images?|text[ _-]?to[ _-]?image|图像生成|文生图""")
        }
        return relevant.sortedByDescending { hit ->
            val head = hit.description.substringBeforeLast(" | ")
            var rank = 0
            if (hit.url.host in related) rank += 3
            if (name.containsMatchIn(head)) rank += 2
            if (docs.containsMatchIn(head.replace('_', '-'))) rank += 3
            if (operation.containsMatchIn(head)) rank += 5
            if (reference.containsMatchIn(head)) rank += 5
            if (secondary.containsMatchIn(head)) rank -= 12
            rank
        }
    }

    fun numbered(labels: List<String>) = JSONArray().also { out ->
        labels.forEachIndexed { index, label -> out.put(JSONObject().put("index", index).put("result", label)) }
    }
}
