package app.daiyu.android.model.generation

import java.net.URI

/** A product launch page is only a route to its own documentation, never evidence.
 * Follow explicit API links from a www/apex site to a single documentation subdomain.
 * Do not infer a registrable domain by dropping arbitrary labels. */
internal object MediaHtmlRequest {
    private val anchor = Regex("""(?is)<a\b[^>]{0,1024}?\shref=["'](https://[^"']{1,1024})["'][^>]{0,1024}>(.{1,256}?)</a>""")
    private val title = Regex("""(?is)<title\b[^>]*>(.{1,300}?)</title>""")
    private val tags = Regex("""<[^<>]{1,2048}>""")
    private val api = Regex("(?i)API\\s*(?:文档|参考|documentation|reference|docs)|接口文档")
    private val release = Regex("(?i)发布|推出|上线|introducing|announce(?:s|d)?|launch(?:es|ed)?")
    private val apex = Regex("[a-z0-9-]{3,63}\\.[a-z]{2,63}")
    private fun name(id: String) = Regex("(?i)(?<![a-z0-9_.-])${Regex.escape(id)}(?![a-z0-9_.-])")
    fun isLaunch(url: String, label: String, id: String): Boolean =
        apex.matches(URI(url).host.removePrefix("www.")) && name(id).containsMatchIn(label) && release.containsMatchIn(label)

    fun references(url: String, html: String, id: String): List<String> {
        val label = title.find(html)?.groupValues?.get(1) ?: return emptyList()
        if (!isLaunch(url,label,id)) return emptyList()
        val parent = URI(url).host.removePrefix("www.")
        return anchor.findAll(html).take(256).mapNotNull { a ->
            if (!api.containsMatchIn(a.groupValues[2].replace(tags," "))) return@mapNotNull null
            val uri = runCatching { URI(a.groupValues[1]) }.getOrNull() ?: return@mapNotNull null
            val site = uri.host ?: return@mapNotNull null
            if (site !in setOf(parent,"www.$parent","docs.$parent","help.$parent","developer.$parent","developers.$parent","api.$parent")) return@mapNotNull null
            if (uri.rawAuthority != site || uri.rawQuery != null || uri.fragment != null || uri.normalize() != uri ||
                !Regex("(?i)(?<![a-z0-9])${Regex.escape(id)}(?![a-z0-9])").containsMatchIn(uri.path)) return@mapNotNull null
            uri.toString()
        }.distinct().take(2).toList()
    }

    private val h1 = Regex("""(?is)<h1\b[^>]*>(.{1,512}?)</h1>""")
    private val heading = Regex("""(?is)<h[1-6]\b[^>]*>(.{1,512}?)</h[1-6]>""")
    private val body = Regex("""(?i)(?:请求体\s*(?:[（(]request body[）)])?|request body|body parameters)""")
    private val field = Regex("""(?is)<(?:strong|b)>\s*([a-z][a-z0-9_.-]{0,79})\s*</(?:strong|b)>\s*<code>\s*([a-z]+)\s*</code>""")
    private val enum = Regex("""(?is)<li\b[^>]*>\s*<code>\s*([a-zA-Z0-9._-]{1,128})\s*</code>""")
    private fun text(s: String) = s.replace(tags," ").replace(Regex("\\s+")," ").trim()

    // A section labelled Properties belongs only to its immediately preceding object.
    // Never promote children of an array or of an unlabelled section to root fields.
    private val structure = Regex(field.pattern + """|</?section\b[^>]{0,512}>""")
    private val properties = Regex("""(?is)^\s*<p[^>]*>\s*(?:属性|properties|fields|子字段)\s*</p>""")
    private fun paths(raw: String): String? {
        val stack = mutableListOf<String?>("")
        var pending: String? = null
        val out = StringBuilder()
        var at = 0
        for (token in structure.findAll(raw)) {
            out.append(raw, at, token.range.first)
            at = token.range.last + 1
            when {
                token.value.startsWith("</") -> {
                    if (stack.size == 1) return null
                    stack.removeAt(stack.lastIndex)
                    pending = null
                    out.append(token.value)
                }
                token.value.startsWith("<section", true) -> {
                    if (stack.size > 6) return null
                    stack.add(pending?.takeIf { properties.containsMatchIn(raw.substring(at, minOf(at + 256, raw.length))) })
                    pending = null
                    out.append(token.value)
                }
                else -> {
                    val key = token.groupValues[1]
                    val type = token.groupValues[2]
                    val path = stack.last()?.let { if (it.isEmpty()) key else "$it.$key" }
                    pending = path?.takeIf { type.equals("object",true) }
                    if (path == null || stack.size == 1) out.append(token.value)
                    else out.append("$path $type ")
                }
            }
        }
        if (stack.size != 1) return null
        return out.append(raw,at,raw.length).toString()
    }

    /** Use only the first operation, no credentials, request examples or response section.
     * Model names must be literal enum members of the typed model field, not title substrings. */
    fun read(main: String, id: String, marker: Regex): String? {
        val h = h1.find(main) ?: return null
        val topic = text(h.groupValues[1])
        if (!api.containsMatchIn(topic)) return null
        val rest = main.substring(h.range.last+1)
        val headings = heading.findAll(rest).take(64).toList()
        val intro = text(rest.take(headings.firstOrNull()?.range?.first ?: return null)).take(1024)
        if (!marker.containsMatchIn("$topic $intro")) return null
        val pos = headings.indexOfFirst { body.matches(text(it.groupValues[1])) }
        if (pos < 0 || headings.take(pos).any { text(it.groupValues[1]).matches(Regex("(?i)(?:response|响应|返回|output).*")) }) return null
        val before = rest.take(headings[pos].range.first)
        if (!Regex("(?i)\\bPOST\\s+(?:https://|/)").containsMatchIn(before)) return null
        val raw = rest.substring(headings[pos].range.last+1, headings.getOrNull(pos+1)?.range?.first ?: rest.length)
            .substringBefore("</td>").substringBefore("<pre")
        if (raw.length !in 1..65536) return null
        val fields = field.findAll(raw).take(129).toList()
        if (fields.size !in 2..128) return null
        val model = fields.indices.singleOrNull { fields[it].groupValues[1] in setOf("model","model_id","modelId") } ?: return null
        val declaration = fields[model]
        if (!declaration.groupValues[2].equals("string",true)) return null
        val options = raw.substring(declaration.range.last+1,fields.getOrNull(model+1)?.range?.first ?: raw.length)
        if (!Regex("(?i)可选值|枚举|allowed values|valid values|one of|enum").containsMatchIn(text(options)) ||
            enum.findAll(options).none { it.groupValues[1] == id }) return null
        val typed = raw.replaceRange(declaration.range, "\n- `${declaration.groupValues[1]}: ${declaration.groupValues[2]}`\n")
        val normalized = enum.replace(paths(typed) ?: return null) { "\n- `${it.groupValues[1]}` " }
        return "# $topic\n$intro\n### Request Body\n$normalized"
    }
}
