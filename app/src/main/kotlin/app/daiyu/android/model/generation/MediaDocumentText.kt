package app.daiyu.android.model.generation

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException

/** The document GET may negotiate Markdown, never interpret it as executable HTML.
 * Preserve prose, tables and POST request bodies, not arbitrary SDK or response code. */
internal object MediaDocumentText {
    const val ACCEPT = "text/markdown, text/html;q=0.9"
    private val fence = Regex("^[ \\t]*(`{3,}|~{3,}).*$")
    private val heading = Regex("""^ {0,3}(#{1,6})[ \t]+(.+?)\s*$""")
    private val response = Regex("""(?i)^(?:outputs?|responses?(?: (?:body|parameters|examples?|schema))?|returns|响应(?:体|参数|示例)?|返回参数|输出)[:：]?$""")
    private val requestSection = Regex("""(?i)^(?:request (?:parameters|body|configuration|options|examples?)|configuration(?: options)?|请求(?:参数|体|配置|示例)|参数配置|配置选项)[:：]?$""")
    private val post = Regex("""(?i)\bcurl\b.*\bPOST\b""")
    private val data = Regex("""^\s*(?:-d|--data(?:-raw|-binary)?|--json)\s+'(\{.*)$""")
    private val secret = Regex("""(?i)authorization|\bbearer\s|api[_-]?key|password|set-cookie|access[_-]?token""")
    private val url = Regex("""https?://[^\s"')]+""")

    fun markdown(bytes: ByteArray): String? {
        if (bytes.size !in 1..512 * 1024) return null
        val raw = try { Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString() }
            catch (_: CharacterCodingException) { return null }
        if ('\u0000' in raw || raw.trimStart().startsWith('<')) return null
        val out = StringBuilder()
        var delimiter: String? = null
        var request = false
        var level = 0
        var skipResponse = 0
        val body = StringBuilder()
        for (line in raw.lineSequence()) {
            val marker = fence.matchEntire(line)?.groupValues?.get(1)
            if (marker != null) {
                if (delimiter == null) delimiter = marker else if (line.trim() == delimiter) delimiter = null
                request = false
                body.clear()
                continue
            }
            // A standalone response label can occur between a request and a later
            // configuration chapter. Never resume inside its examples or subsections.
            if (delimiter == null) {
                val title = heading.matchEntire(line)
                if (title != null) level = title.groupValues[1].length
                val label = title?.groupValues?.get(2) ?: line.trim()
                if (skipResponse != 0) {
                    if (title == null || level > skipResponse) continue
                    if (!requestSection.matches(label)) {
                        skipResponse = minOf(skipResponse,level)
                        continue
                    }
                    skipResponse = 0
                }
                if (response.matches(label)) {
                    skipResponse = if (level == 0) 1 else level
                    continue
                }
            }
            if (skipResponse != 0) continue
            if (secret.containsMatchIn(line)) {
                if (body.isNotEmpty()) { request = false; body.clear() }
                continue
            }
            val clean = if (delimiter == null) line.replace(url, "").trimEnd() else {
                if (post.containsMatchIn(line)) { request = true; body.clear(); continue }
                if (!request) continue
                val part = if (body.isEmpty()) data.matchEntire(line)?.groupValues?.get(1) ?: continue else line
                val close = part.indexOf("}'")
                body.appendLine(if (close < 0) part else part.take(close + 1))
                if (body.length > 8192) { request = false; body.clear(); continue }
                if (close < 0) continue
                request = false
                val json = body.toString().replace(url, "").trim()
                body.clear()
                if (runCatching { app.daiyu.android.model.MessagesRequest.jsonObject(json, 12, true) }.isFailure) continue
                json
            }
            if (out.length + clean.length + 1 > 24000) break
            out.appendLine(clean)
        }
        return out.toString().trim().takeIf { it.length >= 100 }
    }
}
