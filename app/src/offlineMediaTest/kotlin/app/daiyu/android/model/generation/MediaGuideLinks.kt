package app.daiyu.android.model.generation

import java.net.URI

/** Rank published links, not search snippets. A normalized name is a routing hint only:
 * the destination still has to contain the exact API id and the requested operation. */
internal object MediaGuideLinks {
    private val link = Regex("""(?i)\[([^\]\n]{1,200})\]\(([^)\s]{1,1024})\)|<a\b[^>]{0,512}href=["']([^"']{1,1024})["'][^>]*>([^<]{1,200})""")
    private val docs = Regex("(?i)API (documentation|reference)|developer docs|接口文档|开发文档|开发者文档")
    private val unrelated = Regex("(?i)\\b(query|list|delete|cancel|status|streaming|billing|tutorial|pricing|callback|webhook|proxy)\\b|查询任务|教程|中转|定价")
    private val create = Regex("(?i)create|generate|submit|创建|生成|提交")
    private val operation = Regex("(?i)(?:image|text)[-_ ]?to[-_ ]?(?:video|image)|[图文]生(?:图|视频)")
    val section = Regex("""(?im)^#{1,6}\s+(?:request (?:body|parameters)|body parameters|请求体|请求参数)\s*$""")
    private val boundary = Regex("""(?im)^#{1,6}\s+(?:response|returns|output|返回|响应|输出)""")
    private fun compact(s: String) = s.lowercase().filter { it.isLetterOrDigit() }

    fun discover(base: URI, page: String, id: String, marker: Regex): List<String> {
        val key = compact(id)
        val ranked = linkedMapOf<String,Int>()
        for (m in link.findAll(page).take(1024)) {
            val label = m.groupValues[1].ifEmpty { m.groupValues[4] }
            val ref = m.groupValues[2].ifEmpty { m.groupValues[3] }.substringBefore('#')
            val uri = runCatching { base.resolve(ref) }.getOrNull() ?: continue
            if (uri.host != base.host || uri.scheme != "https" || uri.rawAuthority != base.rawAuthority ||
                uri.rawQuery != null || uri.normalize() != uri || unrelated.containsMatchIn(m.value)) continue
            val mode = marker.containsMatchIn(m.value)
            val name = key in compact(label) || key in compact(uri.path)
            if (!mode && operation.containsMatchIn(m.value)) continue
            if (mode || name) {
                ranked[uri.toString()] = (if (name) 16 else 0) + (if (mode) 8 else 0) + (if (create.containsMatchIn(m.value)) 4 else 0)
            } else if (uri.path.endsWith("/llms.txt") && Regex("(?i)\\bAPI\\b|接口").containsMatchIn(label)) {
                ranked[uri.toString()] = if (Regex("(?i)reference|参考").containsMatchIn(label)) 7 else 5
            } else if (docs.containsMatchIn(label)) {
                // A documentation link supplies the mount point. Never substitute a known site/path.
                val mount = uri.rawPath.trim('/').substringBefore('/')
                if (mount.matches(Regex("[A-Za-z0-9_-]{1,80}")) && '/' in uri.rawPath.trim('/'))
                    ranked[base.resolve("/$mount/llms.txt").toString()] = 3
                ranked.putIfAbsent(uri.toString(), 1)
            }
        }
        val best = ranked.values.maxOrNull() ?: 0
        // A broad guide may also match a generation verb. Prefer an API reference
        // index over that guide, but never over an exact model or explicit mode link.
        if (best < 16 && ranked.containsValue(7) && ranked.none { (url,rank) -> rank >= 8 && operation.containsMatchIn(url) })
            return ranked.filterValues { it == 7 }.keys.toList()
        if (best >= 24 || best == 12) return ranked.filterValues { it == best }.keys.toList()
        if (best >= 8) return ranked.filterValues { it >= 8 }.keys.sortedByDescending { ranked[it] }
        if (best >= 5) return ranked.filterValues { it == best }.keys.toList()
        if (page.contains("<html",true) && !base.path.substringAfterLast('/').contains('.') && !base.path.endsWith('/'))
            ranked["$base.md"] = 2
        return ranked.keys.sortedByDescending { ranked[it] }
    }

    /** Exclude navigation, authorization examples and response schemas, not just their tags. */
    fun requestSection(main: String, marker: Regex): String? {
        val start = section.find(main) ?: return main
        val intro = main.take(start.range.first)
        val head = intro.lineSequence().filter { it.matches(Regex("^#{1,6} .+")) || it.startsWith("**post**", true) ||
            it.matches(Regex("(?i)^[-* ]*(path|endpoint|接口路径|请求路径)[:：].*")) }.joinToString("\n")
        if (operation.containsMatchIn(head) && !marker.containsMatchIn(head)) return null
        val body = main.substring(start.range.first)
        val fields = body.take(boundary.find(body)?.range?.first ?: body.length)
        val examples = Regex("""(?ims)^#{1,6}[ \t]+(?:request example|请求示例)[^\n]*\n(.*?)(?=^#{1,3}[ \t]|\z)""")
            .findAll(body).take(4).joinToString("\n") { block ->
                block.groupValues[1].lineSequence().filterNot { line ->
                    Regex("(?i)authorization|bearer|api[_-]?key|^\\s*curl |--header").containsMatchIn(line)
                }.joinToString("\n")
            }
        return "$head\n${fields.substringBefore("### Request Example")}\n### Request Example\n$examples"
    }
}
