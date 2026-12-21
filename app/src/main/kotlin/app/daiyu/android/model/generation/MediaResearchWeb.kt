package app.daiyu.android.model.generation

import app.daiyu.android.model.LookupBrowserTrace.Attempt
import app.daiyu.android.model.LookupBrowserTrace.Stage
import okhttp3.HttpUrl
import org.jsoup.nodes.Document

/** A completed page can be unusable without invalidating earlier pages. Never convert a
 * transport failure, deadline, policy exception or cancellation into a navigation action. */
internal class UnavailableDocument private constructor(val stopHost: Boolean) : Exception() {
    companion object {
        fun reject(a: Attempt): Nothing {
            if (!a.timedOut) when (a.stage) {
                Stage.HTTP -> if (a.status in 201..599)
                    throw UnavailableDocument(a.status !in setOf(404, 410))
                Stage.MIME, Stage.MARKDOWN, Stage.HTML, Stage.REDIRECT, Stage.SNAPSHOT,
                Stage.WEBVIEW, Stage.PROFILE, Stage.SETTINGS, Stage.LOAD, Stage.RENDERER_GONE ->
                    throw UnavailableDocument(false)
                else -> Unit
            }
            MediaSearchResults.failedRead(a)
        }
    }
}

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

    fun results(): List<MediaSearchResults.Candidate> {
        val checked = links.map { MediaSearchResults.Candidate(it.key, it.value) }
        if (checked.size <= 64) return checked
        // A global menu may precede the actual reference. Rank inside the existing
        // bounded scan, not just its first 64 links. Keep the same outbound cap.
        return MediaPageChoice.order(target,checked,links=true).take(64)
    }

    private fun add(base: HttpUrl, ref: String, title: String) {
        if (links.size >= 256 || ref.length !in 1..1024 || ref.startsWith("//") || ref.startsWith('#') ||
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
