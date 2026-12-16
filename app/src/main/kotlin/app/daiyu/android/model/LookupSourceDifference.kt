package app.daiyu.android.model

import java.net.URI
import java.net.URISyntaxException

/** Diagnostic only, after exact membership failed. Never choose or return a replacement URL. */
internal enum class LookupSourceDifference(val hint: String) {
    FRAGMENT("仅页内锚点不同"), QUERY("查询参数不同"), TRAILING_SLASH("路径末尾斜杠不同"),
    MARKDOWN_SUFFIX("文档后缀不同"), PATH_CASE("路径大小写不同"), HOST_CASE("域名大小写不同"),
    ORIGIN("协议或端口不同"), PATH("同域名但文档路径不同"), HOST("回执中没有该域名"),
    INVALID("返回的链接格式无效"), NO_HOST("回执中没有可解析的域名");

    companion object {
        private fun parse(value: String): URI? {
            if (value.length !in 1..2048) return null
            return try { URI(value).takeIf { it.host != null && it.isAbsolute && it.rawUserInfo == null } }
            catch (_: URISyntaxException) { null }
        }

        private fun pathDifference(a: String, b: String): LookupSourceDifference = when {
            a.removeSuffix("/") == b.removeSuffix("/") -> TRAILING_SLASH
            a.removeSuffix(".md") == b.removeSuffix(".md") -> MARKDOWN_SUFFIX
            a.equals(b, true) -> PATH_CASE
            else -> PATH
        }

        // Compare only against same-title citations. The model's path is never turned into a URL.
        fun classifyPath(path: String, citations: List<Pair<String, String>>): LookupSourceDifference {
            val a = try { URI(path) } catch (_: URISyntaxException) { return INVALID }
            if (a.isAbsolute || a.rawAuthority != null || a.rawQuery != null || !path.startsWith('/')) return INVALID
            var best = NO_HOST
            for ((link, _) in citations) {
                val b = parse(link) ?: continue
                val difference = when {
                    b.scheme != "https" || b.rawAuthority != b.host -> ORIGIN
                    a.rawPath != b.rawPath -> pathDifference(a.rawPath, b.rawPath)
                    b.rawQuery != null -> QUERY
                    else -> FRAGMENT
                }
                if (difference.ordinal < best.ordinal) best = difference
            }
            return best
        }

        // Report the closest category, independent of receipt order. No strings leave this call.
        fun classify(answer: String, sources: Set<String>): LookupSourceDifference {
            val a = parse(answer) ?: return INVALID
            var best = NO_HOST
            for (source in sources) {
                val b = parse(source) ?: continue
                val difference = when {
                    !a.host.equals(b.host, true) -> HOST
                    a.scheme != b.scheme || a.port != b.port -> ORIGIN
                    a.rawPath != b.rawPath -> pathDifference(a.rawPath, b.rawPath)
                    a.rawAuthority != b.rawAuthority -> HOST_CASE
                    a.rawQuery != b.rawQuery -> QUERY
                    else -> FRAGMENT
                }
                if (difference.ordinal < best.ordinal) best = difference
            }
            return best
        }
    }
}
