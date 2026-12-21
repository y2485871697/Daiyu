package app.daiyu.android.model

import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.UnknownHostException
import javax.net.ssl.SSLException
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import org.json.JSONArray
import org.json.JSONObject

/** One lookup, bounded attempt history including multi-page research. No addresses, model,
 * headers, error messages, search results or page text in the diagnostic record. */
internal class LookupBrowserTrace : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<LookupBrowserTrace>
    enum class Page { DUCK, BING, BING_RSS, REFERENCE, BROAD, DOCUMENT }
    enum class Stage { START, NETWORK, DNS_OR_POLICY, CONNECT, TLS, TIMEOUT, IO, HTTP, REDIRECT,
        MIME, READ, XML, HTML, WEBVIEW, PROFILE, SETTINGS, LOAD, RENDERER_GONE, SNAPSHOT, MARKDOWN, JSON, FILTER, DONE }
    // Last observed event for a search-index request, not a cause or a permission to retry.
    enum class SearchPhase { START, DNS, CONNECT, TLS, SEND_HEADERS, WAIT_HEADERS, HEADERS, BODY, BODY_END }
    enum class Body { TYPED, STATIC, MARKDOWN, ALTERNATE, RENDER }
    enum class StaticRead { NO_SINGLE_ROOT, NESTED, SHORT, TOO_LARGE, NO_REQUEST, REJECTED, ACCEPTED }
    enum class AlternateRead { NO_UNIQUE_LINK, READING, UNREADABLE, REJECTED, ACCEPTED }
    enum class AssetReject { REQUEST, ORIGIN, PATH, LIMIT, HTTP, MIME, ERROR }
    enum class Snapshot { NO_RESULT, TOO_LARGE, INVALID, URL_CHANGED, EMPTY, SHORT, TEXT }
    enum class Reject { DESTINATION, HOST, SEARCH, ACTION, SOURCE, TITLE, DUPLICATE }
    enum class Choice { DECLINED, SELECTED, INVALID_INDEX, INVALID_SHAPE }
    enum class IndexStage { SEARCH, ROOTS, INDEX, REQUEST_PAGE, AMBIGUOUS, TABLE, NO_OPTIONS }
    var indexStage: IndexStage? = null
    enum class IndexEvent { READ_FAILED, NO_LINKS, FILTERED, QUEUED, PAGE_REJECTED }
    private val indexEvents = IntArray(IndexEvent.entries.size)
    fun indexEvent(event: IndexEvent) { indexEvents[event.ordinal]++ }
    enum class ReadTarget { SEARCH, ROOT_INDEX, HOME, CHILD_INDEX, DOCUMENT }
    private var inputMode: String? = null
    fun noteInput(video: Boolean, hasImage: Boolean) {
        inputMode = (if (hasImage) "IMAGE" else "TEXT") + (if (video) "_TO_VIDEO" else "_TO_IMAGE")
    }
    enum class ReadReject { HTTP, REDIRECT, EMPTY, TEXT, MIME, SIZE, TRANSPORT }
    private val readFailures = JSONArray()
    fun readFailed(target: ReadTarget, reason: ReadReject, status: Int? = null,
        network: app.daiyu.android.PublicReadFailure? = null) {
        // At most one search and nine public reads; do not accept any free-form strings.
        if (readFailures.length() >= 10) return
        readFailures.put(JSONObject().put("target", target.name).put("reason", reason.name).also { detail ->
            status?.takeIf { it in 100..599 }?.let { detail.put("http", it) }
            network?.let { detail.put("network", it.name) }
        })
    }
    private var choice: Choice? = null
    fun noteChoice(reply: JSONObject, size: Int) {
        val index = reply.opt("index") as? Int
        choice = when {
            reply.length() != 1 || index == null -> Choice.INVALID_SHAPE
            index == -1 -> Choice.DECLINED
            index in 0 until size -> Choice.SELECTED
            else -> Choice.INVALID_INDEX
        }
    }

    var supplementalCandidates: Int? = null
    private val pages = linkedMapOf<Page, Attempt>()
    fun start(page: Page): Attempt? = if (page in pages) null else Attempt(page).also { pages[page] = it }
    private val research = mutableListOf<Attempt>()
    fun researchAttempt(page: Page) = Attempt(page).also {
        if (research.size == 24) research.removeAt(0)
        research.add(it)
    }
    fun appendTo(out: JSONObject) {
        if (research.isNotEmpty()) out.put("research_pages", JSONArray().also { rows -> research.forEach { rows.put(it.json()) } })
        supplementalCandidates?.let { out.put("supplemental_candidates", it) }
        inputMode?.let { out.put("lookup_input_mode", it) }
        indexStage?.let { out.put("index_stage", it.name) }
        if (indexEvents.any { it > 0 }) out.put("index_counts", JSONObject().also { counts ->
            for (event in IndexEvent.entries) counts.put(event.name.lowercase(), indexEvents[event.ordinal])
        })
        if (readFailures.length() > 0) out.put("index_read_failures", readFailures)
        choice?.let { out.put("browser_choice", it.name) }
        if (pages.isNotEmpty()) out.put("browser_pages", JSONArray().also { rows -> pages.values.forEach { rows.put(it.json()) } })
    }

    class Attempt(private val page: Page) {
        private val start = System.nanoTime()
        private var elapsed = -1L
        @Volatile var stage = Stage.START
        @Volatile var status = 0
        @Volatile var bytes = 0
        @Volatile var timedOut = false
        @Volatile var searchPhase: SearchPhase? = null
        var challengeHint = false
        var resultHint = false
        var staticChars: Int? = null
        var staticRead: StaticRead? = null
        var alternateRead: AlternateRead? = null
        private val failedAssets = java.util.concurrent.atomic.AtomicIntegerArray(AssetReject.entries.size)
        fun rejectAsset(reason: AssetReject) { failedAssets.incrementAndGet(reason.ordinal) }
        var body: Body? = null
        var snapshot: Snapshot? = null
        private var samples = 0
        private var peakChars = 0
        private val requested = java.util.concurrent.atomic.AtomicInteger()
        private val served = java.util.concurrent.atomic.AtomicInteger()
        fun asset(success: Boolean) {
            requested.incrementAndGet()
            if (success) served.incrementAndGet()
        }
        fun sampled(text: String?) {
            samples++
            peakChars = maxOf(peakChars, text?.length ?: 0)
            snapshot = when {
                text == null -> Snapshot.INVALID
                text.isEmpty() -> Snapshot.EMPTY
                text.length < 100 -> Snapshot.SHORT
                else -> Snapshot.TEXT
            }
        }
        var rows = -1
        var accepted = 0
        // Aggregate hints only, never retain a candidate or use these counts to rank or accept it.
        enum class Hint { MODEL, MODEL_IN_HEADING_OR_PATH, MODE, DOCS, UNRELATED, MODEL_AND_MODE,
            MODEL_MODE_DOCS, CLIPPED, MODEL_BEFORE_CLIP, REJECT_HOME, REJECT_RELAY, REJECT_MENTION }
        private val hints = IntArray(Hint.entries.size)
        fun hint(kind: Hint) { hints[kind.ordinal]++ }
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
                searchPhase?.let { out.put("search_phase", it.name) }
                body?.let { out.put("body_method", it.name) }
                staticRead?.let { out.put("static_read", it.name) }
                alternateRead?.let { out.put("alternate_read", it.name) }
                for (reason in AssetReject.entries) {
                    val n = failedAssets.get(reason.ordinal)
                    if (n > 0) out.put("asset_reject_${reason.name.lowercase()}", n)
                }
                staticChars?.let { out.put("static_chars", it) }
                snapshot?.let { out.put("snapshot", it.name) }
                if (samples > 0) out.put("samples", samples).put("peak_chars", peakChars)
                if (requested.get() > 0) out.put("asset_requests", requested.get()).put("asset_served", served.get())
                if (rows >= 0) out.put("rows", rows).put("accepted", accepted)
                if (rows >= 0) out.put("candidate_hints", JSONObject().also { counts ->
                    for (kind in Hint.entries) counts.put(kind.name.lowercase(), hints[kind.ordinal])
                })
                for (reason in Reject.entries) if (rejected[reason.ordinal] > 0)
                    out.put("reject_${reason.name.lowercase()}", rejected[reason.ordinal])
            }
    }
}
