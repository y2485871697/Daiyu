package app.daiyu.android.model.generation

import android.annotation.SuppressLint
import android.content.Context
import android.view.View
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import app.daiyu.android.GenerationPinnedPublicDns
import app.daiyu.android.GenerationPublicNetworkHttp
import app.daiyu.android.diagnostics.RuntimeDiagnostics.Code
import app.daiyu.android.model.LookupBrowserTrace
import app.daiyu.android.model.LookupBrowserTrace.Attempt
import app.daiyu.android.model.LookupBrowserTrace.AssetReject
import app.daiyu.android.model.LookupBrowserTrace.Page
import app.daiyu.android.model.LookupBrowserTrace.Stage
import app.daiyu.android.model.LookupBrowserTrace.Snapshot
import java.io.IOException
import java.net.Proxy
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONTokener

/** Only ever invoked on the WebView main thread. A listing must not load the profiles.
 * A failed sweep must not be restarted after the current process has created any of its own. */
internal class RetiredDocumentProfiles {
    private var started = false
    private val owned = Regex("doc-[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")
    fun sweep(list: () -> List<String>, drop: (String) -> Unit) {
        if (started) return
        started = true
        val old = try { list().toList() } catch (_: RuntimeException) { return }
        for (name in old) if (owned.matches(name)) {
            try { drop(name) } catch (_: RuntimeException) { /* Defer to another cold process. */ }
        }
    }
}

/** Per-WebView, consumed by the first intercepted request even if it is rejected.
 * Only the app's synchronous loadDataWithBaseURL bootstrap can precede all page code.
 * Never let a navigation, redirect or a subresource use WebView's default handler. */
internal class InitialMemoryDocument {
    private val pending = AtomicBoolean(true)
    fun take(main: Boolean, method: String, scheme: String?, redirect: Boolean, gesture: Boolean) =
        pending.getAndSet(false) && main && method == "GET" && scheme == "data" && !redirect && !gesture
    fun close() { pending.set(false) }
}

/** Call after lookupInput's settings/secret check. Neither the results nor the selected text
 * are trusted instructions. The caller must establish publisher and model identity. */
internal class MediaDocumentBrowser(context: Context) : MediaResearchWeb {
    private val app = context.applicationContext

    override suspend fun search(t: MediaTarget, query: String, progress: () -> Unit): List<MediaSearchResults.Candidate> {
        require(!SECRET.containsMatchIn(query) && !query.contains(t.host, true))
        val trace = currentCoroutineContext()[LookupBrowserTrace]
        return MediaSearchResults.research(t, query, trace) { url, rss, attempt ->
            page(url, t, true, progress, attempt, rss)?.second
        }
    }

    override suspend fun read(t: MediaTarget, url: HttpUrl, visit: (HttpUrl) -> Boolean, progress: () -> Unit): MediaReading {
        require(MediaSearchResults.document(url, t) && visit(url))
        val attempt = currentCoroutineContext()[LookupBrowserTrace]?.researchAttempt(Page.DOCUMENT) ?: Attempt(Page.DOCUMENT)
        val references = MediaReferences(t)
        try {
            val result = page(url, t, false, progress, attempt, references = references, visit = visit) ?: UnavailableDocument.reject(attempt)
            return MediaReading(result.first, result.second, references.results())
        } finally { attempt.finish() }
    }

    suspend fun load(
        t: MediaTarget,
        progress: () -> Unit,
        choose: suspend (List<String>) -> Int,
    ): Pair<String, String> {
        require(t.model.matches(Regex("[\\p{L}0-9][\\p{L}0-9._:/+@-]{0,199}")) &&
            !t.model.contains(t.host, ignoreCase = true) && "://" !in t.model &&
            !SECRET.containsMatchIn(t.model))
        val mode = when {
            t.video && t.hasImage -> "image to video"
            t.video -> "text to video"
            t.hasImage -> "image editing"
            else -> "text to image"
        }
        val query = "${t.model} $mode official API documentation request parameters"
        val trace = currentCoroutineContext()[LookupBrowserTrace]
        val hits = MediaSearchResults.discover(t, query, trace) { search, rss, attempt ->
            page(search, t, searching = true, progress = progress, attempt = attempt, rss = rss)?.second
        }
        val candidates = MediaPageChoice.order(t, hits)
        if (candidates.isEmpty()) fail("公开搜索没有可用的文档候选")
        // Never keep a renderer, connection or search-result URL alive during model selection.
        currentCoroutineContext().ensureActive()
        val index = choose(candidates.map { it.description })
        currentCoroutineContext().ensureActive()
        val selected = candidates.getOrNull(index) ?: fail("未能确定原厂接口文档")
        val attempt = trace?.start(Page.DOCUMENT)
        val result = try {
            page(selected.url, t, searching = false, progress = progress, attempt = attempt)
                ?: fail("无法安全读取所选公开文档")
        } finally {
            attempt?.finish()
        }
        return result.first.toString() to result.second
    }

    private fun fail(message: String): Nothing = throw MediaLookupFailure(message, Code.LOOKUP_DOCUMENT)

    private suspend fun page(start: HttpUrl, t: MediaTarget, searching: Boolean, progress: () -> Unit,
        attempt: Attempt?, rss: Boolean = false, references: MediaReferences? = null,
        visit: (HttpUrl) -> Boolean = { true }): Pair<HttpUrl, String>? {
        // Distinguish a page deadline from a completed null result without changing cancellation.
        var completed = false
        val result = withTimeoutOrNull(if (searching) 14_000L else 25_000L) {
            withContext(Dispatchers.IO) {
                val network = PublicReads(start.host, attempt, searching)
                try {
                    var url = start
                    var reply = network.main(url, rss, !searching) ?: return@withContext null
                    // Resolve redirects ourselves, before rendering. Selection never authorizes
                    // a different host, a downgrade, a sign-in flow or a query-bearing location.
                    var hops = 0
                    while (reply.location != null) {
                        if (searching || ++hops > 4) return@withContext null
                        val next = url.resolve(requireNotNull(reply.location)) ?: return@withContext null
                        if (next.host != start.host || !MediaSearchResults.document(next, t) || !visit(next))
                            return@withContext null
                        url = next
                        reply = network.main(url, document = true) ?: return@withContext null
                    }
                    progress()
                    if (rss) {
                        // Never render feed markup or use it as a document body.
                        require(searching)
                        return@withContext url to reply.bytes.toString(Charsets.UTF_8)
                    }
                    if (reply.markdown) {
                        attempt?.stage = Stage.MARKDOWN
                        attempt?.body = LookupBrowserTrace.Body.MARKDOWN
                        references?.markdown(url, reply.bytes)
                        val text = MediaDocumentText.markdown(reply.bytes) ?: return@withContext null
                        attempt?.stage = Stage.DONE
                        return@withContext url to text
                    }
                    val text = try {
                        val html = reply.bytes.toString(Charsets.UTF_8)
                        if (searching && attempt != null) {
                            attempt.challengeHint = CHALLENGE.containsMatchIn(html)
                            attempt.resultHint = html.contains("result__a") || html.contains("b_algo") ||
                                html.contains("sw-Card Algo") || html.contains("id=\"web\"")
                        }
                        if (searching) MediaSearchHtml.rows(html)
                        else MediaPageBody.read(t, url, html, attempt, references, alternate = alternate@{ link ->
                            if (!visit(link)) return@alternate null
                            network.main(link, document = true, alternate = true)?.takeIf { it.markdown }?.let {
                                references?.markdown(link, it.bytes)
                                MediaDocumentText.markdown(it.bytes)
                            }
                        }) {
                            val rendered = render(url, html, attempt, network::asset)
                            // HTTP succeeded but the JS shell had no readable body. Keep links for navigation only.
                            if (rendered == null && references != null && attempt?.snapshot in setOf(Snapshot.SHORT, Snapshot.EMPTY)) ""
                            else rendered
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        currentCoroutineContext().ensureActive()
                        null // No exception containing page or profile data leaves the renderer.
                    } ?: return@withContext null
                    progress()
                    if (!searching) attempt?.stage = Stage.DONE
                    url to text
                } finally {
                    network.close()
                }
            }.also { completed = true }
        }
        attempt?.timedOut = !completed
        return result
    }

    private data class Reply(val bytes: ByteArray, val location: String? = null, val markdown: Boolean = false)

    /** One host, one pinned DNS snapshot and a private pool. No browser/model headers,
     * referrer, proxy, cookie jar, auth, cache or automatic redirect handling. */
    private class PublicReads(private val host: String, private val attempt: Attempt?, searching: Boolean) {
        private val closed = AtomicBoolean()
        private val remaining = AtomicInteger(16 * 1024 * 1024)
        private val count = AtomicInteger()
        private val client = OkHttpClient.Builder()
            .dns(GenerationPinnedPublicDns(host, Dns.SYSTEM, closed::get))
            .proxy(Proxy.NO_PROXY).cookieJar(okhttp3.CookieJar.NO_COOKIES).cache(null)
            .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
            .connectTimeout(6, TimeUnit.SECONDS).callTimeout(10, TimeUnit.SECONDS)
            .apply {
                // A search client makes one call. Do not observe subsequent document or asset clients.
                if (searching && attempt != null) eventListener(MediaSearchEvents(attempt))
            }
            .addInterceptor { chain ->
                if (closed.get()) throw IOException()
                chain.proceed(chain.request())
            }.build()

        fun close() {
            closed.set(true)
            client.dispatcher.cancelAll()
            client.connectionPool.evictAll()
        }

        private fun call(url: HttpUrl, document: Boolean = false): Call {
            require(!closed.get() && url.host == host && url.port == 443 &&
                GenerationPublicNetworkHttp.checkedHost(url.toString()) == host)
            val request = Request.Builder().url(url).get().header("User-Agent", AGENT)
            if (document) request.header("Accept", MediaDocumentText.ACCEPT)
            return client.newCall(request.build())
        }

        suspend fun main(url: HttpUrl, rss: Boolean = false, document: Boolean = false, alternate: Boolean = false): Reply? = suspendCancellableCoroutine { continuation ->
            val pageTrace = if (alternate) null else this.attempt
            pageTrace?.stage = Stage.NETWORK
            val call = call(url, document)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) pageTrace?.networkError(e)
                    continuation.resume(null)
                }
                override fun onResponse(call: Call, response: Response) {
                    val result = runCatching {
                        response.use {
                            pageTrace?.status = it.code
                            pageTrace?.stage = if (it.code in 300..399) Stage.REDIRECT else Stage.HTTP
                            when (it.code) {
                                301, 302, 303, 307, 308 -> Reply(byteArrayOf(), requireNotNull(it.header("Location")))
                                200 -> {
                                    pageTrace?.stage = Stage.MIME
                                    val mime = it.header("Content-Type")?.substringBefore(';')?.trim()?.lowercase()
                                    require(if (rss) mime in setOf("application/rss+xml", "application/xml", "text/xml")
                                        else mime == "text/html" || document && mime == "text/markdown")
                                    pageTrace?.stage = Stage.READ
                                    if (alternate) require(mime == "text/markdown")
                                    val bytes = when {
                                        rss -> read(it, 128 * 1024L)
                                        alternate -> read(it, 512 * 1024L)
                                        else -> read(it)
                                    }
                                    pageTrace?.bytes = bytes.size
                                    pageTrace?.stage = if (rss) Stage.XML else Stage.HTML
                                    Reply(bytes, markdown = mime == "text/markdown")
                                }
                                else -> null
                            }
                        }
                    }.getOrNull()
                    continuation.resume(result)
                }
            })
        }

        private fun read(response: Response, limit: Long = 4L * 1024 * 1024): ByteArray {
            val source = requireNotNull(response.body).source()
            val buffer = okio.Buffer()
            while (true) {
                require(!closed.get() && buffer.size <= limit)
                val n = source.read(buffer, 8192)
                if (n < 0) return buffer.readByteArray()
                require(remaining.addAndGet(-n.toInt()) >= 0)
            }
        }

        // Only relative public rendering assets. Never replay a WebView request or its headers.
        fun asset(request: WebResourceRequest, origin: String): WebResourceResponse? {
            fun reject(reason: AssetReject): WebResourceResponse? {
                attempt?.rejectAsset(reason)
                return null
            }
            if (request.isForMainFrame || request.method != "GET") return reject(AssetReject.REQUEST)
            val local = request.url.toString().toHttpUrlOrNull() ?: return reject(AssetReject.REQUEST)
            if (!local.isHttps || local.host != origin || local.port != 443 || local.username.isNotEmpty() ||
                local.password.isNotEmpty()) return reject(AssetReject.ORIGIN)
            if (!ASSET.matches(local.encodedPath) || MediaSearchResults.ACTION.containsMatchIn(local.encodedPath))
                return reject(AssetReject.PATH)
            if (count.incrementAndGet() > 64) return reject(AssetReject.LIMIT)
            val url = local.newBuilder().host(host).query(null).fragment(null).build()
            val mime = when (url.encodedPath.substringAfterLast('.')) {
                "css" -> "text/css"
                "json" -> "application/json"
                else -> "application/javascript"
            }
            return call(url).execute().use {
                if (it.code != 200) return reject(AssetReject.HTTP)
                val type = it.header("Content-Type")?.substringBefore(';')?.trim()?.lowercase()
                if (type != mime && !(mime == "application/javascript" && type == "text/javascript")) return reject(AssetReject.MIME)
                WebResourceResponse(mime, "UTF-8", read(it).inputStream())
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    @Suppress("DEPRECATION")
    internal suspend fun render(url: HttpUrl, html: String, attempt: Attempt?,
        loadAsset: (WebResourceRequest, String) -> WebResourceResponse?): String? =
        withContext(Dispatchers.Main.immediate) {
            // Never give untrusted HTML an actual site's origin, even on older single-profile WebViews.
            val name = "doc-${UUID.randomUUID()}"
            val origin = "$name.invalid"
            val base = "https://$origin${url.encodedPath}"
            attempt?.stage = Stage.WEBVIEW
            val view = WebView(app)
            var gone = false
            try {
                attempt?.stage = Stage.PROFILE
                if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
                    // A profile loaded in this process may stay in use even after destroy().
                    // Sweep only our retired document profiles, before this process loads its first one.
                    retiredDocuments.sweep({ ProfileStore.getInstance().allProfileNames }) { old ->
                        ProfileStore.getInstance().deleteProfile(old)
                    }
                    WebViewCompat.setProfile(view, name)
                }
                attempt?.stage = Stage.SETTINGS
                view.settings.apply {
                    userAgentString = AGENT
                    allowFileAccess = false
                    allowContentAccess = false
                    allowFileAccessFromFileURLs = false
                    allowUniversalAccessFromFileURLs = false
                    blockNetworkLoads = true
                    loadsImagesAutomatically = false
                    mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                    cacheMode = WebSettings.LOAD_NO_CACHE
                    domStorageEnabled = false
                    setGeolocationEnabled(false)
                    javaScriptCanOpenWindowsAutomatically = false
                    setSupportMultipleWindows(true) // No WebChromeClient: refuse new windows.
                    javaScriptEnabled = true // Selected documents only.
                }
                view.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
                view.setDownloadListener { _, _, _, _, _ -> }
                var ready = false
                val initial = InitialMemoryDocument()
                view.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                        initial.close()
                        return true
                    }
                    override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                        // Chromium can intercept the initial in-memory data: load, even with an HTTPS base.
                        // Only that load uses the built-in data reader. No network requests pass through.
                        if (initial.take(request.isForMainFrame, request.method, request.url.scheme,
                                request.isRedirect, request.hasGesture())) return null
                        val asset = if (request.isForMainFrame) {
                            attempt?.rejectAsset(AssetReject.REQUEST)
                            null
                        } else runCatching { loadAsset(request, origin) }
                            .onFailure { attempt?.rejectAsset(AssetReject.ERROR) }.getOrNull()
                        attempt?.asset(asset != null)
                        if (asset != null) return asset
                        return WebResourceResponse("text/plain", "UTF-8", 403, "Blocked", emptyMap(), byteArrayOf().inputStream())
                    }
                    override fun onPageFinished(view: WebView, url: String?) {
                        initial.close()
                        ready = true
                    }
                    override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                        attempt?.stage = Stage.RENDERER_GONE
                        gone = true
                        return true
                    }
                }
                view.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY))
                view.layout(0, 0, 1080, 1920)
                val policy = "script-src 'unsafe-inline' https://$origin; style-src 'unsafe-inline' https://$origin; connect-src https://$origin"
                val prefix = """<!doctype html><meta charset="utf-8"><meta name="referrer" content="no-referrer">
                    <meta http-equiv="x-dns-prefetch-control" content="off">
                    <meta http-equiv="Content-Security-Policy" content="default-src 'none'; base-uri 'none'; form-action 'none'; frame-src 'none'; worker-src 'none'; object-src 'none'; $policy">"""
                attempt?.stage = Stage.LOAD
                view.loadDataWithBaseURL(base, prefix + RESTRICT + html, "text/html", "UTF-8", base)
                var last: String? = null
                var stable = 0
                while (!ready && !gone) delay(100)
                if (gone) return@withContext null
                attempt?.stage = Stage.SNAPSHOT
                repeat(24) {
                    delay(350)
                    if (gone) return@withContext null
                    if (view.url?.substringBefore('#') != base) {
                        attempt?.snapshot = Snapshot.URL_CHANGED
                        return@withContext null
                    }
                    val raw = view.evaluate(BODY, attempt) ?: return@withContext null
                    attempt?.snapshot = Snapshot.INVALID
                    val text = (JSONTokener(raw).nextValue() as? String)?.trim()?.take(24_000)
                    attempt?.sampled(text)
                    if (text != null && text.length >= 100) {
                        stable = if (last == text) stable + 1 else 0
                        last = text
                        if (stable >= 4 && text.length >= 400) return@withContext text
                    } else {
                        stable = 0
                        last = null
                    }
                }
                last
            } finally {
                if (!gone) runCatching { view.stopLoading() }
                view.destroy()
            }
        }

    private suspend fun WebView.evaluate(script: String, attempt: Attempt?): String? = suspendCancellableCoroutine { continuation ->
        evaluateJavascript(script) { result ->
            if (result == null) attempt?.snapshot = Snapshot.NO_RESULT
            else if (result.length > 256 * 1024) attempt?.snapshot = Snapshot.TOO_LARGE
            continuation.resume(result?.takeIf { it.length <= 256 * 1024 })
        }
    }

    private companion object {
        private val retiredDocuments = RetiredDocumentProfiles()
        const val AGENT = "Mozilla/5.0 (Linux; Android 12) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Mobile Safari/537.36"
        val CHALLENGE = Regex("(?i)anomaly-modal|challenge-form|verify you are human|人机验证|安全验证|b_captcha")
        val SECRET = Regex("(?i)(?:^|[^a-z0-9])(?:sk-|AIza|bearer[+]|api[_-]?key:|access[_-]?token:)")
        val ASSET = Regex("/[a-zA-Z0-9_./~-]{1,1024}\\.(?:js|mjs|css|json)")

        // No JavaScript bridge. Disable transports not mediated by shouldInterceptRequest.
        const val RESTRICT = """<script>
            for (const key of ['RTCPeerConnection','webkitRTCPeerConnection','WebTransport','WebSocket'])
                Object.defineProperty(window,key,{value:undefined,writable:false,configurable:false});
        </script>"""

        // innerText preserves visible preformatted request examples, table tabs and row breaks.
        // On very long pages reserve space for structured blocks beyond the opening text.
        const val BODY = """(() => {
            const root = document.querySelector('main,[role=main]') || document.querySelector('article') || document.body;
            if (!root) return '';
            const text = root.innerText.trim().replace(/\n{3,}/g,'\n\n');
            if (/^(just a moment|verify (that )?you are human|access denied|checking your browser|安全验证|人机验证)/i.test(text)) return '';
            if (text.length <= 24000) return text;
            const lead = text.slice(0,12000);
            let extra = '';
            for (const selector of ['table,[role=table]','pre,code']) {
                let part = '';
                for (const el of root.querySelectorAll(selector)) {
                    if (!el.getClientRects().length || (el.tagName === 'CODE' && el.closest('pre'))) continue;
                    const block = el.innerText.trim();
                    if (block.length < 24 || lead.includes(block) || part.includes(block)) continue;
                    part += '\n\n' + block;
                    if (part.length >= 6000) break;
                }
                extra += part.slice(0,6000);
            }
            return text.slice(0,24000-extra.length) + extra;
        })()"""
    }
}
