package app.daiyu.android.model.generation

import app.daiyu.android.diagnostics.RuntimeDiagnostics.Code
import app.daiyu.android.model.LookupBrowserTrace
import app.daiyu.android.model.LookupBrowserTrace.IndexStage
import app.daiyu.android.model.LookupBrowserTrace.IndexEvent
import app.daiyu.android.model.LookupBrowserTrace.Attempt
import app.daiyu.android.model.LookupBrowserTrace.Attempt.Hint
import app.daiyu.android.model.MessagesRequest
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.net.URI
import java.net.URLEncoder
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject

/** Request-local retrieval. Neither search snippets nor model-supplied URLs are document evidence. */
internal class MediaPublicGuide private constructor(val source: String, val excerpt: String) {
    companion object {
        private val pixel = Regex("""[1-9][0-9]{1,4}x[1-9][0-9]{1,4}""")
        private val pixelWord = Regex("""(?<![a-zA-Z0-9_.-])${pixel.pattern}(?![a-zA-Z0-9_.-])""")
        private val typedPath = Regex("""(?im)^[ \t|:`*()-]*([a-z][a-z0-9_.-]{0,95})[ \t|:`*()-]+(?:(?:optional|required)[ \t]+)?(?:string\b|字符串)""")
        private val items = Regex("""(?is)<item\b[^>]*>(.*?)</item>""")
        private val links = Regex("""(?i)<link>\s*(https://[^<\s]{1,1024})\s*</link>""")
        private val blocks = Regex("""(?is)<(script|style|nav|footer|noscript|svg)\b[^>]*>.*?</\1\s*>""")
        private val homeBlocks = Regex("""(?is)<(script|style|noscript|svg)\b[^>]*>.*?</\1\s*>""")
        private val tags = Regex("""<[^<>]{1,2048}>""")
        private val docs = Regex("(?i)documentation|developers?|API reference|official API|开发者|接口文档|官方文档|API 文档")
        private val unrelated = Regex("(?i)tutorial|aggregator|unofficial|compatible with|third.party|proxy|教程|聚合|中转|非官方|第三方")
        private fun exact(word: String) = Regex("(?<![a-zA-Z0-9_.-])${Regex.escape(word)}(?![a-zA-Z0-9_.-])")
        // Digits in a ratio, a version, a tier, or another unit are not seconds.
        internal fun secondsToken(n: Int) = Regex("""(?i)(?<![\w.+:-])$n(?![\w:+-]|\.\d|\s*(?:fps|frames?|px|ms|minutes?|milliseconds?)\b)""")
        private fun fail(why: String): Nothing = throw MediaLookupFailure("$why，未调用查询模型", Code.LOOKUP_DOCUMENT)

        fun relevant(t: MediaTarget, description: String): Boolean {
            val id = t.model.substringAfterLast('/')
            val marker = if (t.video) (if (t.hasImage) imageVideo else textVideo)
                else if (t.hasImage) imageEdit else textImage
            return exact(id.lowercase()).containsMatchIn(description.lowercase()) &&
                marker.containsMatchIn(description) && docs.containsMatchIn(description) &&
                !unrelated.containsMatchIn(description)
        }

        fun printedName(target: MediaTarget): Regex? {
            val name = target.model.substringAfterLast('/')
            // A typographic space can replace a word separator, never a decimal point.
            // Preserve symbols and adjacent numeric components: 1.5, 15 and 1-5 are distinct.
            if (name.none { it.isLetterOrDigit() }) return null
            val printed = buildString {
                for ((i, c) in name.withIndex()) {
                    val left = name.getOrNull(i - 1)
                    val right = name.getOrNull(i + 1)
                    if (c in "-_" && left?.isLetterOrDigit() == true && right?.isLetterOrDigit() == true &&
                        !(left.isDigit() && right.isDigit())) {
                        append("[ _-]{1,3}")
                    } else {
                        if (left != null && (left.isLetter() && c.isDigit() || left.isDigit() && c.isLetter())) append("[ _-]{0,3}")
                        append(Regex.escape(c.toString()))
                    }
                }
            }
            return Regex("""(?i)(?<![a-z0-9_.+@-])$printed(?![a-z0-9_+@-]|\.[a-z0-9])""")
        }

        // Inspect only the bounded search labels. These observations are not document evidence.
        internal fun noteCandidate(attempt: Attempt, target: MediaTarget, heading: String, description: String,
            fullTitle: String, fullSnippet: String) {
            val model = printedName(target) ?: return
            val marker = if (target.video) (if (target.hasImage) imageVideo else textVideo)
                else if (target.hasImage) imageEdit else textImage
            val matches = model.containsMatchIn(description)
            val mode = marker.containsMatchIn(description)
            val document = docs.containsMatchIn(description.replace(" & ", " "))
            if (matches) attempt.hint(Hint.MODEL)
            if (model.containsMatchIn(heading)) attempt.hint(Hint.MODEL_IN_HEADING_OR_PATH)
            if (mode) attempt.hint(Hint.MODE)
            if (document) attempt.hint(Hint.DOCS)
            if (unrelated.containsMatchIn(description)) attempt.hint(Hint.UNRELATED)
            if (matches && mode) attempt.hint(Hint.MODEL_AND_MODE)
            if (matches && mode && document) attempt.hint(Hint.MODEL_MODE_DOCS)
            if (fullTitle.length > 140 || fullSnippet.length > 260) attempt.hint(Hint.CLIPPED)
            if (!matches && (model.containsMatchIn(fullTitle) || model.containsMatchIn(fullSnippet)))
                attempt.hint(Hint.MODEL_BEFORE_CLIP)
        }

        /** A search snippet cannot supply evidence. Narrow the rendered page to request text,
         * retaining nested JSON examples, never headers, links or response payloads. */
        fun rendered(t: MediaTarget, url: String, text: String, sensitive: (String) -> Boolean): MediaPublicGuide {
            fun reject(): Nothing = throw MediaLookupFailure("网页正文无法核实该型号的${mediaInputMode(t.video, t.hasImage)}请求参数", Code.LOOKUP_DOCUMENT)
            if (text.length !in 100..24000 || !MediaDiscovery.allowed(url, t) || sensitive(url)) reject()
            val marker = if (t.video) (if (t.hasImage) imageVideo else textVideo)
                else if (t.hasImage) imageEdit else textImage
            val clean = cleanBody(text, sensitive)
            val name = printedName(t) ?: reject()
            if (clean.length < 100 || !name.containsMatchIn(clean) || sensitive(clean) || clean.contains(t.host,true) ||
                unrelated.containsMatchIn(clean.take(256)) || !supportsMode(marker, clean)) reject()
            return MediaPublicGuide(url, clean)
        }

        fun cleanBody(text: String, sensitive: (String) -> Boolean): String {
            val stop = Regex("""(?im)^[ \t]*(?:#{1,6}[ \t]+)?(?:outputs?|输出|responses?(?: (?:body|parameters|examples?|schema))?|returns|响应(?:体|参数|示例)?|返回参数)[ \t]*[:：]?[ \t]*$""")
            val section = text.take(stop.find(text)?.range?.first ?: text.length)
            val omitted = Regex("""(?i)authorization|\bbearer\s+|api[_-]?key|set-cookie|access[_-]?token|password""")
            return section.lineSequence().filterNot { omitted.containsMatchIn(it) || sensitive(it) }
                .joinToString("\n").replace(Regex("""https?://[^\s"']+"""), "").replace("×", "x").trim()
        }

        // Only for an already selected page. Preserve object membership before the DOM
        // flattens hierarchical properties. Return text, never an approval or a field map.
        fun typedBody(t: MediaTarget, url: String, html: String): String? {
            if (html.length > 512 * 1024 || !MediaDiscovery.allowed(url, t)) return null
            val marker = if (t.video) (if (t.hasImage) imageVideo else textVideo)
                else if (t.hasImage) imageEdit else textImage
            return extract(t.host, t.model.substringAfterLast('/'), marker, html.replace(blocks, " "),
                url, { false }, requireHtml = true)?.excerpt
        }

        suspend fun find(t: MediaTarget, http: GenerationHttp, progress: () -> Unit, sensitive: (String) -> Boolean) =
            find(t, http, progress, sensitive, indexOnly = false)

        suspend fun find(t: MediaTarget, http: GenerationHttp, progress: () -> Unit, sensitive: (String) -> Boolean,
            indexOnly: Boolean): MediaPublicGuide {
            val input = if (t.hasImage) "image" else "text"
            val output = if (t.video) "video" else "image"
            val mode = "$input-to-$output"
            val marker = when {
                t.video -> if (t.hasImage) imageVideo else textVideo
                else -> if (t.hasImage) imageEdit else textImage
            }
            val guides = search(t.model,t.host,mode,marker,http,progress,sensitive, if (indexOnly) t else null)
            if (indexOnly && guides.size > 1) currentCoroutineContext()[LookupBrowserTrace]?.indexStage = IndexStage.AMBIGUOUS
            return (if (indexOnly) guides else guides.distinctBy { it.excerpt }).singleOrNull() ?: fail(if (guides.isEmpty()) "原厂正文无法核实该型号的${mediaInputMode(t.video,t.hasImage)}配置"
                else "多个原厂页面同时匹配，无法确定对应接口")
        }

        // A title from the search engine (or a link in an index) is never an output declaration.
        private val fromText = Regex("(?i)text(?:[-_ ]?to[-_ ]?|2)(?:video|image)|文生(?:图|视频)")
        private val imageEdit = Regex("(?i)image(?:[-_ ]?to[-_ ]?|2)image|图生图|images?\\W{1,8}edit|edit images?")
        private val textImage = Regex("(?i)text(?:[-_ ]?to[-_ ]?|2)image|文生图|(?:create|generate) images?(?! edit)|images?\\W{1,8}generat(?:e|ion)s?")
        private val textVideo = Regex("(?i)text(?:[-_ ]?to[-_ ]?|2)video|文生视频|(?:create|generate) videos?|videos?\\W{1,8}generat(?:e|ion)s?")
        private val imageVideo = Regex("(?i)image(?:[-_ ]?to[-_ ]?|2)video|图生视频")
        private fun supportsMode(marker: Regex, text: String): Boolean {
            if (!marker.containsMatchIn(text)) return false
            val conditioned = when (marker) {
                textVideo -> imageVideo
                textImage -> imageEdit
                else -> return true
            }
            return !conditioned.containsMatchIn(text) || fromText.findAll(text).any { marker.containsMatchIn(it.value) }
        }
        private val generation = Regex(listOf(imageEdit,textImage,textVideo,imageVideo).joinToString("|") { "(?:${it.pattern})" })

        suspend fun identify(model: String, host: String, http: GenerationHttp, sensitive: (String) -> Boolean): Boolean? {
            val id = exact(model.substringAfterLast('/'))
            val outputs = mutableSetOf<Boolean>()
            for (guide in search(model,host,"",generation,http,{},sensitive)) {
                val start = MediaGuideLinks.section.find(guide.excerpt) ?: continue
                val head = guide.excerpt.take(start.range.first)
                if (!id.containsMatchIn(head) && !MediaTypedFields.declares(guide.excerpt, model.substringAfterLast('/'))) continue
                if (imageEdit.containsMatchIn(head) || textImage.containsMatchIn(head)) outputs += false
                if (imageVideo.containsMatchIn(head) || textVideo.containsMatchIn(head)) outputs += true
            }
            return outputs.singleOrNull()
        }

        private suspend fun search(model: String, host: String, mode: String, marker: Regex,
            http: GenerationHttp, progress: () -> Unit, sensitive: (String) -> Boolean,
            indexTarget: MediaTarget? = null): List<MediaPublicGuide> {
            val indexTrace = if (indexTarget != null) currentCoroutineContext()[LookupBrowserTrace] else null
            indexTrace?.indexStage = IndexStage.SEARCH
            val id = model.substringAfterLast('/')
            if (!id.matches(Regex("[a-zA-Z0-9][a-zA-Z0-9_.-]{1,127}")) || sensitive(id) ||
                id.contains(host, true) || id.matches(Regex("(?i)[0-9a-f]{24,}"))) fail("型号不适合公开检索")
            val query = URLEncoder.encode("\"$id\"${if (mode.isEmpty()) "" else " $mode"} official API documentation", "UTF-8")
            val index = MediaLookupDocument.read(http,"https://www.bing.com/search?format=rss&q=$query", 128*1024, "公开检索结果", search = true)
            progress()
            val candidates = linkedSetOf<String>()
            fun safe(url: String) = !sensitive(url) && runCatching {
                MediaDiscovery.allowed(url,host) && (indexTarget == null ||
                    url.toHttpUrlOrNull()?.let { MediaSearchResults.document(it, indexTarget) } == true)
            }.getOrDefault(false)
            val publishers = linkedSetOf<String>()
            if (indexTarget != null) {
                indexTrace?.indexStage = IndexStage.ROOTS
                // A fresh search locates roots only. Never fetch a suggested result path.
                for ((origin, title) in MediaSearchResults.indexRoots(index)) {
                    val label = origin.split('.').dropLast(1).lastOrNull() ?: continue
                    val root = "https://$origin/llms.txt"
                    if (label.length < 3 || unrelated.containsMatchIn(title) || title.contains(host, true) ||
                        !exact(label).containsMatchIn(title.lowercase()) || !safe(root)) continue
                    if (model.split('/', '-', '_', '.').any { it.equals(label, true) }) candidates.add(root)
                }
            } else for (item in items.findAll(index).take(32)) {
                val hit = item.groupValues[1]
                val url = links.find(hit)?.groupValues?.get(1)?.substringBefore('#') ?: continue
                val origin = runCatching { URI(url).host?.lowercase() }.getOrNull() ?: continue
                if (!safe(url.trimEnd('/') + "/llms.txt") || sensitive(url)) continue
                val title = Regex("(?is)<title>(.*?)</title>").find(hit)?.groupValues?.get(1).orEmpty()
                if (unrelated.containsMatchIn(title)) continue
                val label = origin.split('.').dropLast(1).lastOrNull() ?: continue
                val brand = model.split('/', '-', '_', '.').any { it.length >= 3 && it.equals(label,true) }
                val firstParty = docs.containsMatchIn(title) && label.length >= 3 && exact(label).containsMatchIn(title.lowercase())
                // A branded title with a model token can locate a developer portal, never authorize fields.
                if (label.length >= 3 && exact(label).containsMatchIn(title.lowercase()) &&
                    id.split('-', '_', '.').any { it.length >= 3 && Regex("(?i)(?<![a-z0-9])${Regex.escape(it)}(?![a-z0-9])").containsMatchIn(title) })
                    publishers.add(origin.substringAfter("www."))
                if (!(brand || firstParty)) continue
                if (URI(url).path.trim('/').isEmpty()) candidates.add("https://$origin/llms.txt")
                else if (safe(url)) candidates.add(url)
            }
            var budget = 9
            if (candidates.isEmpty()) for (domain in publishers.take(2)) {
                val label = domain.split('.').dropLast(1).last()
                val term = URLEncoder.encode("$label developers", "UTF-8")
                budget--
                val portal = MediaLookupDocument.read(http,"https://www.bing.com/search?format=rss&q=$term",128*1024,"公开检索结果",search=true)
                progress()
                for (hit in items.findAll(portal).take(16)) {
                    val entry = hit.groupValues[1]
                    val url = links.find(entry)?.groupValues?.get(1) ?: continue
                    val title = Regex("(?is)<title>(.*?)</title>").find(entry)?.groupValues?.get(1) ?: continue
                    if (!docs.containsMatchIn(title) || unrelated.containsMatchIn(title) || !safe(url.trimEnd('/')+"/llms.txt")) continue
                    val site = URI(url).host.lowercase()
                    if (site != domain && !site.endsWith(".$domain")) continue
                    if (URI(url).path.trim('/').isEmpty()) candidates.add("https://$site/llms.txt")
                }
                if (candidates.isNotEmpty()) break
            }
            val pending = candidates.sortedByDescending { marker.containsMatchIn(it) || it.contains(id,true) }.take(5).toMutableList()
            val visited = mutableSetOf<String>()
            // Only exact origins derived from admitted RSS root indexes, never document sources.
            val navigationOnly = mutableSetOf<String>()
            val guides = mutableListOf<MediaPublicGuide>()
            while (pending.isNotEmpty() && visited.size < budget) {
                currentCoroutineContext().ensureActive()
                val url = pending.removeAt(0)
                val home = url in navigationOnly
                if ((!home && !safe(url)) || !visited.add(url)) continue
                if (indexTrace != null && indexTrace.indexStage != IndexStage.REQUEST_PAGE) {
                    indexTrace.indexStage = if (home || url.endsWith("/llms.txt")) IndexStage.INDEX else IndexStage.REQUEST_PAGE
                }
                val page = try { MediaLookupDocument.read(http,url,512*1024,"接口文档",guide = true) }
                    catch (_: MediaLookupFailure) {
                        currentCoroutineContext().ensureActive()
                        indexTrace?.indexEvent(IndexEvent.READ_FAILED)
                        // A publisher may expose its documentation only from its public root
                        // page and omit /llms.txt. The root came from a validated RSS origin;
                        // inspect only that exact origin, then follow links it actually publishes.
                        if (indexTarget != null && url in candidates && URI(url).rawPath == "/llms.txt") {
                            val root = url.removeSuffix("llms.txt")
                            if (sensitive(root) || root in visited || root in pending) continue
                            navigationOnly.add(root)
                            pending.add(0, root)
                            indexTrace?.indexEvent(IndexEvent.QUEUED)
                        }
                        continue
                    }
                progress()
                val clean = page.replace(if (home) homeBlocks else blocks," ")
                val indexPage = home || URI(url).path.endsWith("/llms.txt")
                val guide = if (indexPage) null else extract(host,id,marker,clean,url,sensitive)
                if (guide != null) {
                    guides.add(guide)
                    if (mode.isNotEmpty()) pending.removeAll { link -> URI(link).host == URI(url).host && link.endsWith("/llms.txt") }
                    pending.removeAll { link -> URI(link).host == URI(url).host && !marker.containsMatchIn(link) && !link.endsWith(".md") }
                    continue
                }
                if (indexTarget != null && !indexPage) {
                    indexTrace?.indexEvent(IndexEvent.PAGE_REJECTED)
                    continue
                }
                val discovered = MediaGuideLinks.discover(URI(url),clean,id,marker)
                val next = discovered.filter { safe(it) && it !in visited && it !in pending }
                    .take((12 - pending.size).coerceAtLeast(0))
                indexTrace?.indexEvent(when {
                    discovered.isEmpty() -> IndexEvent.NO_LINKS
                    next.isEmpty() -> IndexEvent.FILTERED
                    else -> IndexEvent.QUEUED
                })
                pending.addAll(0, next)
            }
            // A brand homepage may have no developer index. A localised release can link
            // to the publisher's documentation under an unrelated product brand.
            if (indexTarget == null && guides.isEmpty() && (candidates.isEmpty() || candidates.any { it.endsWith("/llms.txt") }) && visited.size + 3 <= budget) {
                val term = URLEncoder.encode("$id 模型 API 文档", "UTF-8")
                val regional = MediaLookupDocument.read(http,
                    "https://www.bing.com/search?format=rss&setlang=zh-cn&mkt=zh-CN&q=$term",128*1024,"公开检索结果",search=true)
                progress()
                suspend fun fetch(url: String): String? {
                    if (visited.size >= budget-1 || !safe(url) || !visited.add(url)) return null
                    val page = try { MediaLookupDocument.read(http,url,512*1024,"接口文档",guide=true) }
                        catch (_: MediaLookupFailure) { return null }
                    progress()
                    return page.replace(blocks," ")
                }
                for (hit in items.findAll(regional).take(16)) {
                    val entry = hit.groupValues[1]
                    val url = links.find(entry)?.groupValues?.get(1) ?: continue
                    val title = Regex("(?is)<title>(.*?)</title>").find(entry)?.groupValues?.get(1) ?: continue
                    if (!safe(url) || unrelated.containsMatchIn(title) || !MediaHtmlRequest.isLaunch(url,title,id)) continue
                    val release = fetch(url) ?: continue
                    for (ref in MediaHtmlRequest.references(url,release,id)) {
                        val html = fetch(ref) ?: continue
                        extract(host,id,marker,html,ref,sensitive,requireHtml=true)?.let(guides::add)
                    }
                }
            }
            if (guides.isEmpty() && candidates.isEmpty()) fail("公开检索未找到可核对的原厂接口页")
            return guides
        }

        private fun extract(host: String, id: String, marker: Regex, page: String, url: String, sensitive: (String) -> Boolean, requireHtml: Boolean = false): MediaPublicGuide? {
            val main = Regex("""(?is)<main\b[^>]*>(.*?)</main>""").find(page)?.groupValues?.get(1) ?: page
            val html = MediaHtmlRequest.read(main,id,marker)
            if (requireHtml && html == null) return null
            val body = html ?: MediaGuideLinks.requestSection(main,marker) ?: return null
            // Normalize numeric inequalities before stripping tags; still reject residual '<'.
            val plain = body.replace(Regex("""<=([ \t]*[0-9])"""), "≤$1")
                .replace(Regex("(?i)</?(?:tr|p|h[1-6]|br)\\b[^>]*>"),"\n")
                .replace(Regex("(?i)</t[hd]>"),"|").replace(tags," ").replace("&nbsp;"," ").replace("&quot;","\"")
                .replace(Regex("""https?://[^\s"']+""")," ").replace("```","").replace("~~~","").replace("×","x")
                .replace(Regex("[ \\t]+")," ").trim()
            // A generic heading such as Video generation is not proof of text input
            // when the page only documents an image-conditioned operation.
            if (!supportsMode(marker, plain)) return null
            val heading = MediaGuideLinks.section.find(plain)
            if (heading != null) {
                val head = plain.take(heading.range.first)
                if (!marker.containsMatchIn(head)) return null
            }
            val first = exact(id).find(plain) ?: return null
            val start = (first.range.first - 6000).coerceIn(0, (plain.length - 16384).coerceAtLeast(0))
            val excerpt = plain.drop(start).take(16384)
            if (!marker.containsMatchIn(excerpt) || excerpt.length < 32 || '<' in excerpt || sensitive(excerpt) ||
                unrelated.containsMatchIn(excerpt.take(256)) || excerpt.contains(host,true) || !exact(id).containsMatchIn(excerpt)) return null
            return MediaPublicGuide(url,excerpt)
        }
    }

    internal fun requestExamples(): List<JSONObject> {
        val examples = mutableListOf<JSONObject>()
        // Bounded scan of complete JSON objects, including indented multi-line cURL bodies.
        var start = 0
        var depth = 0
        var quoted = false
        var escape = false
        for ((i, c) in excerpt.withIndex()) {
            if (depth == 0) {
                if (c != '{') continue
                start = i
            }
            when {
                escape -> escape = false
                quoted && c == '\\' -> escape = true
                c == '"' -> quoted = !quoted
                quoted -> Unit
                c == '{' -> depth++
                c == '}' && --depth == 0 -> {
                    if (i - start <= 8192) runCatching {
                        MessagesRequest.jsonObject(excerpt.substring(start,i+1), 12, true)
                    }.getOrNull()?.let { examples.add(it) }
                    if (examples.size == 20) break
                }
            }
        }
        return examples
    }

    private fun fieldLines(field: PublisherField): List<String> =
        exact(field.path).findAll(excerpt).take(32).map { hit ->
            val rest = excerpt.substring(hit.range.last+1, minOf(excerpt.length,hit.range.last+4097))
            val first = rest.substringBefore('\n')
            // Only an adjacent, explicitly labelled range can belong to a typed declaration.
            val desc = rest.substringAfter('\n', "").trimStart().substringBefore('\n')
            if (first.trimStart().matches(Regex("""(?i)integer\s*(?:\((?:optional|required|可选|必填)\))?\s*""")) &&
                Regex("""(?i)^(?:范围|range\b|(?:use\s+an\s+integer\s+)?within\b)""").containsMatchIn(desc) && !desc.contains('`'))
                "$first $desc" else first
        }.toList()

    // Only a complete exact-model request or a standalone typed string enum can
    // prove literal wire spelling. A nearby number, example for another model,
    // label in a table, default or recommendation is not a field enum.
    internal fun checkLiteralTiers(t: MediaTarget, field: PublisherField, raw: Set<String>) {
        val samples = exampleValues(field,t,true).filterIsInstance<String>().toSet()
        val declaration = Regex("""(?i)^\s*[|`*-]*\s*`?${Regex.escape(field.path)}`?\s*[|:]?\s*(?:string\b|字符串)""")
        val lines = excerpt.lineSequence().filter(declaration::containsMatchIn).take(2).toList()
        if (lines.isEmpty()) {
            require(samples.containsAll(raw))
            return
        }
        val line = lines.single()
        require(exact(field.path).containsMatchIn(line))
        val suffix = line.substring(declaration.find(line)!!.range.last + 1).trim().trimEnd('|').trim()
        val prefix = Regex("""(?i)^[|:：\s]*(?:enum\b|allowed values\b|可选值|枚举值)[|:：\s]+""")
        if (suffix.isEmpty()) {
            require(samples.containsAll(raw))
            return
        }
        val list = suffix.substring(requireNotNull(prefix.find(suffix)).range.last + 1)
        val tokens = list.split(',', '，', '、').map { item ->
            val word = item.trim().removeSurrounding("`").removeSurrounding("\"")
            require(word in raw)
            word
        }
        require(tokens.size == raw.size && tokens.toSet() == raw)
    }

    private fun exampleValues(field: PublisherField, t: MediaTarget, strictModel: Boolean): List<Any> {
        val parts = field.path.split('.')
        return requestExamples().mapNotNull { obj ->
            if ((strictModel || obj.has("model")) && obj.opt("model") != t.model) return@mapNotNull null
            var node: JSONObject? = obj
            for (key in parts.dropLast(1)) node = node?.optJSONObject(key)
            val value = node?.opt(parts.last())
            if (field.type == "integer") value as? Int else value as? String
        }
    }

    private fun listedSizes(t: MediaTarget, field: PublisherField): Set<String> {
        // A first-line summary must not override a conflicting or incomplete child list.
        if (!t.video) MediaFieldLists.read(excerpt,field,t.model,pixel)?.let { return it }
        val label = Regex("""(?i)^(?:allowed(?: values| sizes)?|valid (?:values|sizes)|one of|enum|supported sizes|standard sizes|可选值|枚举|支持的尺寸|标准尺寸)\s*[:：=]?\s*""")
        val header = Regex("""(?i)^\s*[|:` ()*-]*(?:(?:optional|required)\s+)?(?:string\b|字符串)[|:` ()*-]*\s*""")
        val listed = mutableSetOf<String>()
        for (hit in exact(field.path).findAll(excerpt).take(32)) {
            val start = hit.range.last + 1
            val suffix = excerpt.substring(start,minOf(start+4096,excerpt.length))
            val first = suffix.substringBefore('\n')
            val type = header.find(first) ?: continue
            val tail = first.drop(type.value.length).trim()
            val next = tail.ifEmpty { suffix.substringAfter('\n',"").substringBefore('\n').trim() }
            val marker = label.find(next) ?: continue
            val list = next.drop(marker.value.length).trim().trimEnd('.','。','|').trim()
            // Only a literal list. No free prose, min/max bounds, exceptions or foreign fields.
            val words = list.trim('[',']').split(Regex("""\s*[,，、|]\s*""")).map { it.trim(' ','`','"','\'') }
            if (words.size in 1..120 && words.all(pixel::matches)) listed.addAll(words)
        }
        return listed
    }

    // Only surface literal values on this page. A hint does not choose the role,
    // prove publisher identity or authorize a submission. No field-name dictionary.
    internal fun pixelFieldHints(t: MediaTarget): JSONObject {
        val hints = JSONObject()
        if (t.video) return hints
        val visible = pixelWord.findAll(excerpt).map { it.value }.toSet()
        if (visible.isEmpty()) return hints
        fun add(path: String, values: Collection<String>) {
            if (path.length > 96 || hints.length() >= 4 && !hints.has(path)) return
            val field = runCatching { PublisherField(path,"string") }.getOrNull() ?: return
            for (v in values) {
                if (v !in visible) continue
                val sizes = hints.optJSONArray(field.path) ?: JSONArray().also { hints.put(field.path,it) }
                if (sizes.length() < 12 && (0 until sizes.length()).none { sizes.getString(it) == v }) sizes.put(v)
                if (sizes.length() == 12) break
            }
        }
        fun visit(obj: JSONObject, prefix: String, depth: Int) {
            if (depth > 6) return
            for (key in obj.keys()) {
                if ('.' in key || key.length !in 1..63 || hints.length() >= 4) continue
                val path = prefix + key
                when (val v = obj.opt(key)) {
                    is JSONObject -> visit(v,"$path.",depth+1)
                    is String -> if (pixel.matches(v)) add(path,listOf(v))
                }
            }
        }
        for (obj in requestExamples()) if (obj.opt("model") == t.model) visit(obj,"",1)
        val paths = typedPath.findAll(excerpt).map { it.groupValues[1] }.distinct().take(16)
        for (path in paths) {
            val field = runCatching { PublisherField(path,"string") }.getOrNull() ?: continue
            add(path,listedSizes(t,field))
        }
        return hints
    }

    // Re-evaluate the exact submitted path on the cited page, independently of
    // any displayed hints and without accepting a subset of the submitted values.
    internal fun checkFixedSizes(t: MediaTarget, field: PublisherField, values: List<String>) {
        val samples = exampleValues(field,t,strictModel=true).filterIsInstance<String>().toSet()
        val listed = listedSizes(t,field)
        if (values.isNotEmpty() && values.all { it in listed || it in samples }) return
        val gap = when {
            listed.isEmpty() && samples.isEmpty() -> MediaLookupFailure.SizeGap.NO_FIELD_VALUES
            values.any { it in listed || it in samples } -> MediaLookupFailure.SizeGap.PARTIAL
            else -> MediaLookupFailure.SizeGap.VALUE_MISMATCH
        }
        throw MediaLookupFailure("返回的参数范围或组合不符合格式要求", Code.LOOKUP_OPTIONS, sizeGap=gap)
    }

    // A range is a property of a field on one page, not of the concatenated references.
    // A quoted example key must be checked by traversing its JSON object, never by looking
    // for a matching digit elsewhere on the page or on the same serialized line.
    private fun checkDuration(t: MediaTarget, field: PublisherField, durations: List<Int>, research: Boolean) {
        val samples = exampleValues(field,t,research)
        // A direct legacy guide can end the exact path with a single literal. Only that
        // scalar belongs to the field. The research route still needs typed evidence.
        val literal = Regex("""\s+[1-9][0-9]{0,2}\s*""")
        val declared = fieldLines(field).filter { line ->
            (!research && literal.matches(line)) ||
            Regex("""(?i)^\s*[|:` ()-]*\s*(?:integer\b|string\b|int\b|整数|字符串)""").containsMatchIn(line)
        }
        // A single-document extraction may use an explicit list beside a typed request
        // example. The multi-page agent instead requires the cited field or exact example.
        val labelled = if (research || samples.isEmpty()) emptyList() else excerpt.lineSequence().filter {
            Regex("""(?i)^\s*(?:supported durations?|支持的时长)\s*[:：]""").containsMatchIn(it)
        }.toList()
        val range = Regex("""(?i)(?<![\w.+:-])(\d{1,3})\s*(?:-|–|~|至|to)\s*(\d{1,3})(?![\w:+-]|\.\d)""")
        val interval = Regex("""(?i)(?:范围|\brange\b|\bwithin\b)\s*(?:为|是|is|:|：)?\s*\[\s*(\d{1,3})\s*,\s*(\d{1,3})\s*\]""")
        val unsafe = Regex("""(?i)\b(?:except|not|unsupported|excluding|step|increments?|multiples?|only even|only odd|frames?|fps|ms|milliseconds?|minutes?)\b|不支持|除外|不可|步长|倍数|偶数|奇数|毫秒|分钟""")
        val rows = (declared + labelled).filterNot(unsafe::containsMatchIn)
        val spans = if (field.type != "integer") emptyList() else rows.flatMap { row ->
            (range.findAll(row) + interval.findAll(row)).map { it.groupValues[1].toInt()..it.groupValues[2].toInt() }.toList()
        }
        val missing = durations.firstOrNull { n ->
            val expected: Any = if (field.type == "integer") n else n.toString()
            val seconds = secondsToken(n)
            expected !in samples && spans.none { n in it } && rows.none { seconds.containsMatchIn(it) }
        } ?: return
        val gap = when {
            exact(missing.toString()).containsMatchIn(excerpt) -> MediaLookupFailure.DurationGap.OUTSIDE_FIELD
            spans.isNotEmpty() -> MediaLookupFailure.DurationGap.RANGE_MISS
            else -> MediaLookupFailure.DurationGap.VALUE_ABSENT
        }
        throw MediaLookupFailure("原厂文档未能核实全部所选时长，未采用参数", Code.LOOKUP_OPTIONS, gap)
    }

    // Called only AFTER the exact path and typed request-example checks both failed.
    // These observations explain a refusal. None is an alternative source of evidence.
    private fun missingField(t: MediaTarget, field: PublisherField, strictModel: Boolean): MediaLookupFailure.FieldGap {
        val parts = field.path.split('.')
        var differentModel = false
        for (sample in requestExamples()) {
            var parent: JSONObject? = sample
            for (part in parts.dropLast(1)) parent = parent?.optJSONObject(part)
            if (parent?.has(parts.last()) != true) continue
            if ((strictModel || sample.has("model")) && sample.opt("model") != t.model) differentModel = true
            else return MediaLookupFailure.FieldGap.SAMPLE_TYPE
        }
        if (differentModel) return MediaLookupFailure.FieldGap.SAMPLE_MODEL
        if (exact(field.path.lowercase()).containsMatchIn(excerpt.lowercase())) return MediaLookupFailure.FieldGap.CASE_ONLY
        if (parts.size > 1 && exact(parts.last()).containsMatchIn(excerpt)) {
            if (parts.dropLast(1).all { exact(it).containsMatchIn(excerpt) }) return MediaLookupFailure.FieldGap.PARTS_ONLY
            return MediaLookupFailure.FieldGap.LEAF_ONLY
        }
        return MediaLookupFailure.FieldGap.ABSENT
    }

    fun check(root: JSONObject, caps: MediaCapabilities, shape: PublisherShape, t: MediaTarget,
        durationPage: MediaPublicGuide? = null, tables: MediaTableEvidence? = null, research: Boolean = false) {
        fun present(word: String) = exact(word).containsMatchIn(excerpt)
        for ((role, field) in shape.fields) {
            val page = if (role == "duration" && durationPage != null && tables == null) durationPage else this
            val strictModel = durationPage != null && role == "duration"
            val found = exact(field.path).containsMatchIn(page.excerpt) || page.exampleValues(field,t,strictModel).isNotEmpty()
            if (research && !found) MediaLookupFailure.fieldFailure(role,field,
                page.missingField(t,field,strictModel),root.has("allow"))
            require(found)
            val lines = fieldLines(field)
            val types = lines.mapNotNull { Regex("""(?i)^\s*[|:` ()-]*\s*(integer|string|int\b|整数|字符串)""").find(it)?.groupValues?.get(1)?.lowercase() }
            val typeMatches = types.all { (it in setOf("int","integer","整数")) == (field.type == "integer") }
            if (research && !typeMatches) MediaLookupFailure.fieldFailure(role,field,
                MediaLookupFailure.FieldGap.DECLARED_TYPE,root.has("allow"))
            require(typeMatches)
            if (role == "duration") {
                if (tables != null) require(tables.documents(caps.parameters))
                else page.checkDuration(t,field,caps.parameters.durations,durationPage != null)
            }
        }
        val axes = caps.parameters
        fun documented(value: String, code: String?) = if (code != null && value.equals(code, true)) present(code)
            else exact(value).findAll(excerpt).any { hit -> code == null ||
            exact(code).containsMatchIn(excerpt.substring((hit.range.first - 80).coerceAtLeast(0), (hit.range.last + 81).coerceAtMost(excerpt.length))) }
        require(axes.ratios.all { if (it == MediaOption.FOLLOW_IMAGE)
            t.hasImage && Regex("(?i)跟随原图|matches the input image|same aspect ratio as the input").containsMatchIn(excerpt) &&
                shape.ratioCodes[it]?.let(::present) != false else documented(it,shape.ratioCodes[it]) })
        require(axes.resolutions.all { documented(it,shape.tiers[it]) })
        require(MediaCapabilityRules.read(root,t.video,t.hasImage).allowed.all { it.size?.let(::present) != false })
        root.optJSONObject("defaults")?.let { defaults ->
            for (key in defaults.keys()) {
                val value = defaults.get(key).toString()
                val wire = when (key) {
                    "resolution" -> shape.tiers[value]
                    "ratio" -> shape.ratioCodes[value]
                    else -> null
                }
                require(excerpt.lineSequence().any { line ->
                    Regex("(?i)default|默认").containsMatchIn(line) && (exact(value).containsMatchIn(line.replace(Regex("""\.(?=\s|$)"""), " ")) ||
                        wire != null && value.equals(wire, true) && exact(wire).containsMatchIn(line))
                })
            }
        }
    }
}
