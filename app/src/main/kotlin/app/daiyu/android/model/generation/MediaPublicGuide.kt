package app.daiyu.android.model.generation

import app.daiyu.android.diagnostics.RuntimeDiagnostics.Code
import java.net.URLEncoder
import org.json.JSONObject

/** When native search is off the app, not the query model, locates a public document.
 * No browser cookies, user conversation, relay address, API credentials or tools. */
internal class MediaPublicGuide private constructor(val source: String, val excerpt: String) {
    companion object {
        private val links = Regex("""(?i)<link>\s*(https://[^<\s]{1,1024})\s*</link>""")
        private val blocks = Regex("""(?is)<(script|style|nav|footer|noscript|svg)\b[^>]*>.*?</\1\s*>""")
        private val tags = Regex("""<[^<>]{1,2048}>""")
        private fun exact(word: String) = Regex("(?<![a-zA-Z0-9_.-])${Regex.escape(word)}(?![a-zA-Z0-9_.-])")
        private fun fail(why: String): Nothing = throw MediaLookupFailure("$why，未调用查询模型", Code.LOOKUP_DOCUMENT)

        suspend fun find(t: MediaTarget, http: GenerationHttp, progress: () -> Unit, sensitive: (String) -> Boolean): MediaPublicGuide {
            val id = t.model.substringAfterLast('/')
            if (!id.matches(Regex("[a-zA-Z0-9][a-zA-Z0-9_.-]{1,127}")) || sensitive(id) ||
                id.contains(t.host, true) || id.matches(Regex("(?i)[0-9a-f]{24,}"))) fail("型号不适合公开检索")
            val input = if (t.hasImage) "image" else "text"
            val output = if (t.video) "video" else "image"
            val mode = "$input-to-$output"
            val query = URLEncoder.encode("\"$id\" $mode official API documentation", "UTF-8")
            val index = MediaLookupDocument.read(http,"https://www.bing.com/search?format=rss&q=$query", 128*1024, "公开检索结果", search = true)
            progress()
            val urls = links.findAll(index).take(32).map { it.groupValues[1].substringBefore('#') }.distinct()
                .filter { !sensitive(it) && runCatching { MediaDiscovery.allowed(it,t) }.getOrDefault(false) }.toList()
            val specific = urls.filter { it.contains(mode,true) || it.contains("${input}2$output",true) || it.contains(id,true) }
            val url = specific.singleOrNull() ?: urls.singleOrNull() ?: fail(if (urls.isEmpty()) "公开检索未找到可信原厂接口页" else "检索到多个原厂页面，无法确定对应接口")
            val page = MediaLookupDocument.read(http,url,512*1024,"接口文档", guide = true)
            progress()
            val main = Regex("""(?is)<main\b[^>]*>(.*?)</main>""").find(page)?.groupValues?.get(1) ?: page
            val plain = main.replace(blocks," ").replace(tags," ").replace("&nbsp;"," ").replace("&quot;","\"")
                .replace(Regex("""https?://\S+""")," ").replace("```","").replace("~~~","").replace("×","x")
                .replace(Regex("[ \\t]+")," ").trim()
            val ids = exact(id).findAll(plain).take(65).toList()
            if (ids.isEmpty() || ids.size > 64) fail("原厂页面未能明确定位该型号")
            val start = (ids.first().range.first - 6000).coerceIn(0, (plain.length - 16384).coerceAtLeast(0))
            val excerpt = plain.drop(start).take(16384)
            val marker = Regex("(?i)$input[-_ ]?to[-_ ]?$output|${input}2$output|${mediaInputMode(t.video,t.hasImage)}" +
                if (t.hasImage && !t.video) "|image edit(?:ing)?" else "")
            if (!marker.containsMatchIn(excerpt) || excerpt.length < 32 || '<' in excerpt || sensitive(excerpt) ||
                excerpt.contains(t.host,true) || !exact(id).containsMatchIn(excerpt)) fail("原厂正文无法核实该型号的${mediaInputMode(t.video,t.hasImage)}配置")
            return MediaPublicGuide(url,excerpt)
        }
    }

    fun check(root: JSONObject, caps: MediaCapabilities, shape: PublisherShape, t: MediaTarget) {
        fun present(word: String) = exact(word).containsMatchIn(excerpt)
        require(shape.types.keys.all(::present) && shape.path.split('.').filter(String::isNotBlank).all(::present))
        val axes = caps.parameters
        require(axes.ratios.all { if (it == MediaOption.FOLLOW_IMAGE)
            t.hasImage && Regex("(?i)跟随原图|matches the input image|same aspect ratio as the input").containsMatchIn(excerpt) else present(it) })
        require(axes.resolutions.all { res ->
            val label = shape.tiers[res]
            val matches = exact(res).findAll(excerpt)
            matches.any { hit -> label == null || exact(label).containsMatchIn(excerpt.substring(
                (hit.range.first - 80).coerceAtLeast(0), (hit.range.last + 81).coerceAtMost(excerpt.length))) }
        })
        val rules = MediaCapabilityRules.read(root,t.video,t.hasImage)
        require(rules.allowed.all { it.size?.let(::present) != false })
        if (t.video) {
            val key = shape.types.keys.single { it in MediaFields.durations }
            val windows = exact(key).findAll(excerpt).take(32).map { excerpt.drop(it.range.last+1).take(160).substringBefore('\n') }.toList()
            val range = Regex("""(?i)\b(\d{1,3})\s*(?:-|–|~|至|to)\s*(\d{1,3})\b""")
            require(axes.durations.all { n -> windows.any { text -> exact(n.toString()).containsMatchIn(text) ||
                range.findAll(text).any { n in it.groupValues[1].toInt()..it.groupValues[2].toInt() } } })
        }
    }
}
