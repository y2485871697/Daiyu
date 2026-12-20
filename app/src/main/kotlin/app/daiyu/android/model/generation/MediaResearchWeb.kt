package app.daiyu.android.model.generation

import okhttp3.HttpUrl
import org.jsoup.nodes.Document

/** Only these two operations cross the public network boundary. No model-supplied URLs. */
internal interface MediaResearchWeb {
    suspend fun search(t: MediaTarget, query: String, progress: () -> Unit): List<MediaSearchResults.Candidate>
    suspend fun read(t: MediaTarget, url: HttpUrl, visit: (HttpUrl) -> Boolean, progress: () -> Unit): MediaReading
}

internal data class MediaReading(val url: HttpUrl, val text: String, val links: List<MediaSearchResults.Candidate>)

/** Collect references from the same download, before navigation is removed from the evidence.
 * Never resolve against <base>, never expand user or model input and never follow automatically. */
internal class MediaReferences(private val target: MediaTarget) {
    private val links = linkedMapOf<HttpUrl, String>()
    fun results() = links.map { MediaSearchResults.Candidate(it.key, it.value) }

    private fun add(base: HttpUrl, ref: String, title: String) {
        if (links.size >= 64 || ref.length !in 1..1024 || ref.startsWith("//") || ref.startsWith('#') ||
            ref.any { it.isWhitespace() || it.isISOControl() || it in "?@%\\" } ||
            ref.split('/').any { it == ".." || it == "." }) return
        val url = base.resolve(ref.substringBefore('#')) ?: return
        if (url.host != base.host || url == base || !MediaSearchResults.document(url, target)) return
        links.putIfAbsent(url, "${url.host}${url.encodedPath} | ${title.take(100)}")
    }

    fun html(base: HttpUrl, doc: Document) {
        if (doc.selectFirst("base") != null) return
        for (a in doc.select("a[href]").take(256)) add(base, a.attr("href"), a.text())
    }

    fun markdown(base: HttpUrl, bytes: ByteArray) {
        if (bytes.size > 512 * 1024) return
        val link = Regex("""\[([^\]\r\n]{1,100})]\(([^()\s]{1,1024})\)""")
        for (hit in link.findAll(bytes.toString(Charsets.UTF_8)).take(256)) add(base,hit.groupValues[2],hit.groupValues[1])
    }
}
