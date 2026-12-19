package app.daiyu.android.model.generation

import app.daiyu.android.diagnostics.RuntimeDiagnostics.Code
import app.daiyu.android.model.MessagesRequest
import java.net.URI
import java.net.URLEncoder
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONObject

/** Request-local retrieval. Neither search snippets nor model-supplied URLs are document evidence. */
internal class MediaPublicGuide private constructor(val source: String, val excerpt: String) {
    companion object {
        private val items = Regex("""(?is)<item\b[^>]*>(.*?)</item>""")
        private val links = Regex("""(?i)<link>\s*(https://[^<\s]{1,1024})\s*</link>""")
        private val blocks = Regex("""(?is)<(script|style|nav|footer|noscript|svg)\b[^>]*>.*?</\1\s*>""")
        private val tags = Regex("""<[^<>]{1,2048}>""")
        private val docs = Regex("(?i)documentation|developers?|API reference|official API|开发者|接口文档|官方文档|API 文档")
        private val unrelated = Regex("(?i)tutorial|aggregator|unofficial|compatible with|third.party|proxy|教程|聚合|中转|非官方|第三方")
        private fun exact(word: String) = Regex("(?<![a-zA-Z0-9_.-])${Regex.escape(word)}(?![a-zA-Z0-9_.-])")
        private fun fail(why: String): Nothing = throw MediaLookupFailure("$why，未调用查询模型", Code.LOOKUP_DOCUMENT)

        suspend fun find(t: MediaTarget, http: GenerationHttp, progress: () -> Unit, sensitive: (String) -> Boolean): MediaPublicGuide {
            val id = t.model.substringAfterLast('/')
            if (!id.matches(Regex("[a-zA-Z0-9][a-zA-Z0-9_.-]{1,127}")) || sensitive(id) ||
                id.contains(t.host, true) || id.matches(Regex("(?i)[0-9a-f]{24,}"))) fail("型号不适合公开检索")
            val input = if (t.hasImage) "image" else "text"
            val output = if (t.video) "video" else "image"
            val mode = "$input-to-$output"
            val marker = Regex("(?i)$input[-_ ]?to[-_ ]?$output|${input}2$output|${mediaInputMode(t.video,t.hasImage)}" +
                if (t.hasImage && !t.video) "|image edit(?:ing)?" else "")
            val query = URLEncoder.encode("\"$id\" $mode official API documentation", "UTF-8")
            val index = MediaLookupDocument.read(http,"https://www.bing.com/search?format=rss&q=$query", 128*1024, "公开检索结果", search = true)
            progress()
            val candidates = linkedSetOf<String>()
            fun safe(url: String) = !sensitive(url) && runCatching { MediaDiscovery.allowed(url,t) }.getOrDefault(false)
            for (item in items.findAll(index).take(32)) {
                val hit = item.groupValues[1]
                val url = links.find(hit)?.groupValues?.get(1)?.substringBefore('#') ?: continue
                val origin = runCatching { URI(url).host?.lowercase() }.getOrNull() ?: continue
                if (!safe(url.trimEnd('/') + "/llms.txt") || sensitive(url)) continue
                val title = Regex("(?is)<title>(.*?)</title>").find(hit)?.groupValues?.get(1).orEmpty()
                if (unrelated.containsMatchIn(title)) continue
                val label = origin.split('.').dropLast(1).lastOrNull() ?: continue
                val brand = t.model.split('/', '-', '_', '.').any { it.length >= 3 && it.equals(label,true) }
                val firstParty = docs.containsMatchIn(title) && label.length >= 3 && exact(label).containsMatchIn(title.lowercase())
                if (!(brand || firstParty)) continue
                if (URI(url).path.trim('/').isEmpty()) candidates.add("https://$origin/llms.txt")
                else if (safe(url)) candidates.add(url)
            }
            if (candidates.isEmpty()) fail("公开检索未找到可核对的原厂接口页")
            val pending = candidates.sortedByDescending { marker.containsMatchIn(it) || it.contains(id,true) }.take(5).toMutableList()
            val visited = mutableSetOf<String>()
            val guides = mutableListOf<MediaPublicGuide>()
            while (pending.isNotEmpty() && visited.size < 9) {
                currentCoroutineContext().ensureActive()
                val url = pending.removeAt(0)
                if (!safe(url) || !visited.add(url)) continue
                val page = try { MediaLookupDocument.read(http,url,512*1024,"接口文档",guide = true) }
                    catch (_: MediaLookupFailure) { continue }
                progress()
                val clean = page.replace(blocks," ")
                val guide = extract(t,id,marker,clean,url,sensitive)
                if (guide != null) { guides.add(guide); continue }
                // Read only published same-origin links, never follow a form, arbitrary redirect or external URL.
                val base = URI(url)
                val related = Regex("""(?i)\[([^\]\n]{1,200})\]\(([^)\s]{1,1024})\)|<a\b[^>]{0,512}href=["']([^"']{1,1024})["'][^>]*>([^<]{1,200})""")
                for (link in related.findAll(clean).take(1024)) {
                    if (!marker.containsMatchIn(link.value) && !link.value.contains(id,true)) continue
                    val ref = link.groupValues[2].ifEmpty { link.groupValues[3] }.substringBefore('#')
                    val next = runCatching { base.resolve(ref) }.getOrNull() ?: continue
                    if (next.host == base.host && safe(next.toString()) && pending.size < 12) pending.add(next.toString())
                }
                if (clean.contains("<html",true) && !base.path.substringAfterLast('/').contains('.') && !base.path.endsWith('/'))
                    pending.add(0,"$url.md")
            }
            return guides.distinctBy { it.excerpt }.singleOrNull() ?: fail(if (guides.isEmpty()) "原厂正文无法核实该型号的${mediaInputMode(t.video,t.hasImage)}配置"
                else "多个原厂页面同时匹配，无法确定对应接口")
        }

        private fun extract(t: MediaTarget, id: String, marker: Regex, page: String, url: String, sensitive: (String) -> Boolean): MediaPublicGuide? {
            val main = Regex("""(?is)<main\b[^>]*>(.*?)</main>""").find(page)?.groupValues?.get(1) ?: page
            val plain = main.replace(Regex("(?i)</?(?:tr|p|h[1-6]|br)\\b[^>]*>"),"\n")
                .replace(Regex("(?i)</t[hd]>"),"|").replace(tags," ").replace("&nbsp;"," ").replace("&quot;","\"")
                .replace(Regex("""https?://\S+""")," ").replace("```","").replace("~~~","").replace("×","x")
                .replace(Regex("[ \\t]+")," ").trim()
            val first = exact(id).find(plain) ?: return null
            val start = (first.range.first - 6000).coerceIn(0, (plain.length - 16384).coerceAtLeast(0))
            val excerpt = plain.drop(start).take(16384)
            if (!marker.containsMatchIn(excerpt) || excerpt.length < 32 || '<' in excerpt || sensitive(excerpt) ||
                unrelated.containsMatchIn(excerpt.take(256)) || excerpt.contains(t.host,true) || !exact(id).containsMatchIn(excerpt)) return null
            return MediaPublicGuide(url,excerpt)
        }
    }

    fun check(root: JSONObject, caps: MediaCapabilities, shape: PublisherShape, t: MediaTarget) {
        fun present(word: String) = exact(word).containsMatchIn(excerpt)
        val examples = Regex("""(?s)\{[^\n]{2,4096}\}""").findAll(excerpt).take(20).mapNotNull {
            runCatching { MessagesRequest.jsonObject(it.value, 12, true) }.getOrNull()
        }.toList()
        for ((role, field) in shape.fields) {
            val parts = field.path.split('.')
            val example = examples.any { obj ->
                var node: JSONObject? = obj
                for (key in parts.dropLast(1)) node = node?.optJSONObject(key)
                val value = node?.opt(parts.last())
                if (field.type == "integer") value is Int else value is String
            }
            require(present(field.path) || example)
            val lines = exact(field.path).findAll(excerpt).take(32).map { excerpt.drop(it.range.last+1).take(260).substringBefore('\n') }.toList()
            val types = lines.mapNotNull { Regex("""(?i)^\s*[|:` ()-]*\s*(integer|string|int\b|整数|字符串)""").find(it)?.groupValues?.get(1)?.lowercase() }
            require(types.all { (it in setOf("int","integer","整数")) == (field.type == "integer") })
            if (role == "duration") {
                val range = Regex("""(?i)\b(\d{1,3})\s*(?:-|–|~|至|to)\s*(\d{1,3})\b""")
                require(caps.parameters.durations.all { n -> lines.any { text -> exact(n.toString()).containsMatchIn(text) ||
                    range.findAll(text).any { n in it.groupValues[1].toInt()..it.groupValues[2].toInt() } } || example && present(n.toString()) })
            }
        }
        val axes = caps.parameters
        fun documented(value: String, code: String?) = exact(value).findAll(excerpt).any { hit -> code == null ||
            exact(code).containsMatchIn(excerpt.substring((hit.range.first - 80).coerceAtLeast(0), (hit.range.last + 81).coerceAtMost(excerpt.length))) }
        require(axes.ratios.all { if (it == MediaOption.FOLLOW_IMAGE)
            t.hasImage && Regex("(?i)跟随原图|matches the input image|same aspect ratio as the input").containsMatchIn(excerpt) &&
                shape.ratioCodes[it]?.let(::present) != false else documented(it,shape.ratioCodes[it]) })
        require(axes.resolutions.all { documented(it,shape.tiers[it]) })
        require(MediaCapabilityRules.read(root,t.video,t.hasImage).allowed.all { it.size?.let(::present) != false })
        root.optJSONObject("defaults")?.let { defaults ->
            for (key in defaults.keys()) require(excerpt.lineSequence().any { line ->
                Regex("(?i)default|默认").containsMatchIn(line) && exact(defaults.get(key).toString()).containsMatchIn(line)
            })
        }
    }
}
