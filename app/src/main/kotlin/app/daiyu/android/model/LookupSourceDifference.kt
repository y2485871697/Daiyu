package app.daiyu.android.model

import java.net.URI
import java.net.URISyntaxException

/** Diagnostic only, after exact membership failed. Never choose or return a replacement URL. */
internal enum class LookupSourceDifference(val hint: String) {
    FRAGMENT("仅页内锚点不同"), QUERY("查询参数不同"), TRAILING_SLASH("路径末尾斜杠不同"),
    MARKDOWN_SUFFIX("文档后缀不同"), PATH_CASE("路径大小写不同"), HOST_CASE("域名大小写不同"),
    ORIGIN("协议或端口不同"), DIRECTORY("末段相同但上级目录不同"),
    PATH("同域名但文档路径不同"), HOST("回执中没有该域名"),
    INVALID("返回的链接格式无效"), NO_HOST("回执中没有可解析的域名"),
    NO_CITATION("没有正文引用"),
    OTHER_HOST("仅在其他域名下找到相同的路径末段和锚点");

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

        // Only called after zero matches. Compare the claimed trailing segments, not a
        // reconstructed URL. Never use a similar path or a different host as evidence.
        fun diagnosePage(domain: String, suffix: String, fragment: String?, urls: Set<String>,
            trace: LookupSearchTrace?): LookupSourceDifference {
            var sameHost = 0
            var otherHost = 0
            var hosts = 0
            var hostCase = false
            var best = PATH
            val tail = suffix.removeSuffix("/")
            val leaf = tail.substringAfterLast('/')
            for (link in urls) {
                val uri = try { URI(link) } catch (_: URISyntaxException) { continue }
                val host = uri.host ?: continue
                hosts++
                val path = uri.rawPath
                if (host != domain) {
                    if (path.endsWith(suffix) && uri.rawFragment == fragment) {
                        otherHost++
                        if (host.equals(domain, ignoreCase = true)) hostCase = true
                    }
                    continue
                }
                sameHost++
                val plain = path.removeSuffix("/")
                val difference = when {
                    path.endsWith(suffix) -> FRAGMENT
                    uri.rawFragment != fragment -> PATH
                    plain.endsWith(tail) -> TRAILING_SLASH
                    path.removeSuffix(".md").endsWith(suffix.removeSuffix(".md")) -> MARKDOWN_SUFFIX
                    path.endsWith(suffix, ignoreCase = true) -> PATH_CASE
                    plain.substringAfterLast('/') == leaf &&
                        path.endsWith('/') == suffix.endsWith('/') -> DIRECTORY
                    else -> PATH
                }
                if (difference.ordinal < best.ordinal) best = difference
            }
            trace?.sameHostCitations = sameHost
            trace?.otherHostMatches = otherHost
            return when {
                urls.isEmpty() -> NO_CITATION
                hosts == 0 -> NO_HOST
                sameHost > 0 && best != PATH -> best
                hostCase -> HOST_CASE
                otherHost > 0 -> OTHER_HOST
                sameHost == 0 -> HOST
                else -> PATH
            }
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
