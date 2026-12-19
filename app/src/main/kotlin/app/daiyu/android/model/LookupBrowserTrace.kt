package app.daiyu.android.model

import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.UnknownHostException
import javax.net.ssl.SSLException
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import org.json.JSONArray
import org.json.JSONObject

/** One lookup, up to three search responses and one selected document at most. No addresses, model,
 * headers, error messages, search results or page text in the diagnostic record. */
internal class LookupBrowserTrace : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<LookupBrowserTrace>
    enum class Page { DUCK, BING, BING_RSS, DOCUMENT }
    enum class Stage { START, NETWORK, DNS_OR_POLICY, CONNECT, TLS, TIMEOUT, IO, HTTP, REDIRECT,
        MIME, READ, XML, HTML, WEBVIEW, PROFILE, SETTINGS, LOAD, RENDERER_GONE, SNAPSHOT, JSON, FILTER, DONE }
    enum class Reject { DESTINATION, HOST, SEARCH, ACTION, SOURCE, TITLE, DUPLICATE }
    private val pages = mutableListOf<Attempt>()
    fun start(page: Page): Attempt? = if (pages.size < 4) Attempt(page).also { pages.add(it) } else null
    fun appendTo(out: JSONObject) {
        if (pages.isNotEmpty()) out.put("browser_pages", JSONArray().also { rows -> pages.forEach { rows.put(it.json()) } })
    }

    class Attempt(private val page: Page) {
        private val start = System.nanoTime()
        private var elapsed = -1L
        @Volatile var stage = Stage.START
        @Volatile var status = 0
        @Volatile var bytes = 0
        @Volatile var timedOut = false
        var challengeHint = false
        var resultHint = false
        var rows = -1
        var accepted = 0
        private val rejected = IntArray(Reject.entries.size)
        fun reject(reason: Reject) { rejected[reason.ordinal]++ }
        fun networkError(e: Exception) {
            stage = when (e) {
                is UnknownHostException -> Stage.DNS_OR_POLICY
                is ConnectException -> Stage.CONNECT
                is SSLException -> Stage.TLS
                is InterruptedIOException -> Stage.TIMEOUT
                else -> Stage.IO
            }
        }
        fun finish() { elapsed = (System.nanoTime() - start) / 1_000_000L }
        fun json() = JSONObject().put("page", page.name).put("stage", stage.name)
            .put("elapsed_ms", elapsed).put("page_timeout", timedOut).put("http", status).put("bytes", bytes)
            .put("challenge_hint", challengeHint).put("result_hint", resultHint).also { out ->
                if (rows >= 0) out.put("rows", rows).put("accepted", accepted)
                for (reason in Reject.entries) if (rejected[reason.ordinal] > 0)
                    out.put("reject_${reason.name.lowercase()}", rejected[reason.ordinal])
            }
    }
}
