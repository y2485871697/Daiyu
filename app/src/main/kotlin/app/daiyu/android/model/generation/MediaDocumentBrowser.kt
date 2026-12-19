package app.daiyu.android.model.generation

import android.annotation.SuppressLint
import android.content.Context
import android.util.Base64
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
import app.daiyu.android.model.LookupBrowserTrace.Page
import app.daiyu.android.model.LookupBrowserTrace.Reject
import app.daiyu.android.model.LookupBrowserTrace.Stage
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
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONTokener

/** Call after lookupInput's settings/secret check. Neither the results nor the selected text
 * are trusted instructions. The caller must establish publisher and model identity. */
internal class MediaDocumentBrowser(context: Context) {
    private val app = context.applicationContext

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
        var candidates = emptyList<Candidate>()
        val trace = currentCoroutineContext()[LookupBrowserTrace]
        for (engine in ENGINES) {
            val search = engine.newBuilder().addQueryParameter("q", query).build()
            val attempt = trace?.start(if (engine.host.on("bing.com")) Page.BING else Page.DUCK)
            try {
                val result = page(search, t, searching = true, progress = progress, attempt = attempt) ?: continue
                candidates = parseCandidates(result.second, result.first, t, attempt)
            } finally {
                attempt?.finish()
            }
            if (candidates.isNotEmpty()) break
        }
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

    private data class Candidate(val url: HttpUrl, val description: String)

    private fun parseCandidates(raw: String, search: HttpUrl, t: MediaTarget, attempt: Attempt?): List<Candidate> {
        attempt?.stage = Stage.JSON
        val rows = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        attempt?.stage = Stage.FILTER
        attempt?.rows = rows.length()
        val found = linkedMapOf<HttpUrl, Candidate>()
        for (i in 0 until minOf(rows.length(), 32)) {
            val row = rows.optJSONArray(i) ?: continue
            val url = runCatching { destination(search, row.getString(0)) }.getOrNull()
            if (url == null) { attempt?.reject(Reject.DESTINATION); continue }
            if (!document(url, t, attempt)) continue
            val title = label(row.optString(1), 140)
            if (title.isBlank()) { attempt?.reject(Reject.TITLE); continue }
            val snippet = label(row.optString(2), 260)
            if (found.putIfAbsent(url, Candidate(url, "${url.host}${url.encodedPath} | $title | $snippet")) != null)
                attempt?.reject(Reject.DUPLICATE)
            if (found.size == 8) break
        }
        attempt?.accepted = found.size
        attempt?.stage = Stage.DONE
        return found.values.toList()
    }

    private fun label(value: String, limit: Int): String = value
        .replace(Regex("(?i)https?://\\S+|(?:[?&#]|%3f|%26|%23)\\S+|\\b(?:uddg|msclkid|u|url)=\\S+"), " ")
        .replace(Regex("[\\p{C}\\s|]+"), " ").trim().take(limit)

    // Unwrap known search links locally. Never visit a click tracker, or retain query/fragment.
    private fun destination(search: HttpUrl, href: String): HttpUrl? {
        val link = search.resolve(href) ?: return null
        val target = when {
            link.host.on("duckduckgo.com") && link.encodedPath.trim('/') == "l" ->
                link.queryParameter("uddg")?.toHttpUrlOrNull()
            link.host.on("bing.com") && link.encodedPath == "/ck/a" -> {
                val u = link.queryParameter("u") ?: return null
                if (u.startsWith("a1")) String(Base64.decode(u.drop(2), Base64.URL_SAFE), Charsets.UTF_8)
                    .toHttpUrlOrNull() else u.toHttpUrlOrNull()
            }
            else -> link
        } ?: return null
        return target.newBuilder().query(null).fragment(null).build()
    }

    private fun String.on(domain: String) = this == domain || endsWith(".$domain")

    private fun document(url: HttpUrl, t: MediaTarget, attempt: Attempt? = null): Boolean {
        var reason = Reject.HOST
        val allowed = runCatching {
            if (url.host != GenerationPublicNetworkHttp.checkedHost(url.toString()) || url.port != 443) return@runCatching false
            reason = Reject.SEARCH
            if (url.host.on("duckduckgo.com") || url.host.on("bing.com")) return@runCatching false
            reason = Reject.ACTION
            if (ACTION.containsMatchIn(url.encodedPath)) return@runCatching false
            reason = Reject.SOURCE
            MediaDiscovery.allowed(url.toString(), t)
        }.getOrDefault(false)
        if (!allowed) attempt?.reject(reason)
        return allowed
    }

    private suspend fun page(start: HttpUrl, t: MediaTarget, searching: Boolean, progress: () -> Unit,
        attempt: Attempt?): Pair<HttpUrl, String>? {
        // Distinguish a page deadline from a completed null result without changing cancellation.
        var completed = false
        val result = withTimeoutOrNull(if (searching) 14_000L else 25_000L) {
            withContext(Dispatchers.IO) {
                val network = PublicReads(start.host, attempt)
                try {
                    var url = start
                    var reply = network.main(url) ?: return@withContext null
                    // Resolve redirects ourselves, before rendering. Selection never authorizes
                    // a different host, a downgrade, a sign-in flow or a query-bearing location.
                    var hops = 0
                    while (reply.location != null) {
                        if (searching || ++hops > 4) return@withContext null
                        val next = url.resolve(requireNotNull(reply.location)) ?: return@withContext null
                        if (next.host != start.host || !document(next, t))
                            return@withContext null
                        url = next
                        reply = network.main(url) ?: return@withContext null
                    }
                    progress()
                    val text = try {
                        val html = reply.bytes.toString(Charsets.UTF_8)
                        if (searching && attempt != null) {
                            attempt.challengeHint = CHALLENGE.containsMatchIn(html)
                            attempt.resultHint = html.contains("result__a") || html.contains("b_algo")
                        }
                        render(network, url, html, searching, attempt)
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

    private data class Reply(val bytes: ByteArray, val location: String? = null)

    /** One host, one pinned DNS snapshot and a private pool. No browser/model headers,
     * referrer, proxy, cookie jar, auth, cache or automatic redirect handling. */
    private class PublicReads(private val host: String, private val attempt: Attempt?) {
        private val closed = AtomicBoolean()
        private val remaining = AtomicInteger(16 * 1024 * 1024)
        private val count = AtomicInteger()
        private val client = OkHttpClient.Builder()
            .dns(GenerationPinnedPublicDns(host, Dns.SYSTEM, closed::get))
            .proxy(Proxy.NO_PROXY).cookieJar(okhttp3.CookieJar.NO_COOKIES).cache(null)
            .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
            .connectTimeout(6, TimeUnit.SECONDS).callTimeout(10, TimeUnit.SECONDS)
            .addInterceptor { chain ->
                if (closed.get()) throw IOException()
                chain.proceed(chain.request())
            }.build()

        fun close() {
            closed.set(true)
            client.dispatcher.cancelAll()
            client.connectionPool.evictAll()
        }

        private fun call(url: HttpUrl): Call {
            require(!closed.get() && url.host == host && url.port == 443 &&
                GenerationPublicNetworkHttp.checkedHost(url.toString()) == host)
            return client.newCall(Request.Builder().url(url).get().header("User-Agent", AGENT).build())
        }

        suspend fun main(url: HttpUrl): Reply? = suspendCancellableCoroutine { continuation ->
            attempt?.stage = Stage.NETWORK
            val call = call(url)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) attempt?.networkError(e)
                    continuation.resume(null)
                }
                override fun onResponse(call: Call, response: Response) {
                    val result = runCatching {
                        response.use {
                            attempt?.status = it.code
                            attempt?.stage = if (it.code in 300..399) Stage.REDIRECT else Stage.HTTP
                            when (it.code) {
                                301, 302, 303, 307, 308 -> Reply(byteArrayOf(), requireNotNull(it.header("Location")))
                                200 -> {
                                    attempt?.stage = Stage.MIME
                                    require(it.header("Content-Type")?.substringBefore(';')?.trim()
                                        .equals("text/html", ignoreCase = true))
                                    attempt?.stage = Stage.READ
                                    val bytes = read(it)
                                    attempt?.bytes = bytes.size
                                    attempt?.stage = Stage.HTML
                                    Reply(bytes)
                                }
                                else -> null
                            }
                        }
                    }.getOrNull()
                    continuation.resume(result)
                }
            })
        }

        private fun read(response: Response): ByteArray {
            val source = requireNotNull(response.body).source()
            val buffer = okio.Buffer()
            while (true) {
                require(!closed.get() && buffer.size <= 4L * 1024 * 1024)
                val n = source.read(buffer, 8192)
                if (n < 0) return buffer.readByteArray()
                require(remaining.addAndGet(-n.toInt()) >= 0)
            }
        }

        // Only relative public rendering assets. Never replay a WebView request or its headers.
        fun asset(request: WebResourceRequest, origin: String): WebResourceResponse? {
            if (request.isForMainFrame || request.method != "GET") return null
            val local = request.url.toString().toHttpUrlOrNull() ?: return null
            if (!local.isHttps || local.host != origin || local.port != 443 || local.username.isNotEmpty() ||
                local.password.isNotEmpty() || !ASSET.matches(local.encodedPath) ||
                ACTION.containsMatchIn(local.encodedPath) || count.incrementAndGet() > 64) return null
            val url = local.newBuilder().host(host).query(null).fragment(null).build()
            val mime = when (url.encodedPath.substringAfterLast('.')) {
                "css" -> "text/css"
                "json" -> "application/json"
                else -> "application/javascript"
            }
            return call(url).execute().use {
                if (it.code != 200) return null
                val type = it.header("Content-Type")?.substringBefore(';')?.trim()?.lowercase()
                if (type != mime && !(mime == "application/javascript" && type == "text/javascript")) return null
                WebResourceResponse(mime, "UTF-8", read(it).inputStream())
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    @Suppress("DEPRECATION")
    private suspend fun render(network: PublicReads, url: HttpUrl, html: String, searching: Boolean, attempt: Attempt?): String? =
        withContext(Dispatchers.Main.immediate) {
            // Never give untrusted HTML an actual site's origin, even on older single-profile WebViews.
            val name = "doc-${UUID.randomUUID()}"
            val origin = "$name.invalid"
            val base = "https://$origin${url.encodedPath}"
            attempt?.stage = Stage.WEBVIEW
            val view = WebView(app)
            var isolated = false
            var gone = false
            try {
                attempt?.stage = Stage.PROFILE
                if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
                    WebViewCompat.setProfile(view, name)
                    isolated = true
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
                    javaScriptEnabled = true // DOM snapshots; search-page scripts forbidden by CSP.
                }
                view.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
                view.setDownloadListener { _, _, _, _, _ -> }
                var ready = false
                view.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true
                    override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse {
                        if (!searching) runCatching { network.asset(request, origin) }.getOrNull()?.let { return it }
                        return WebResourceResponse("text/plain", "UTF-8", 403, "Blocked", emptyMap(), byteArrayOf().inputStream())
                    }
                    override fun onPageFinished(view: WebView, url: String?) { ready = true }
                    override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                        attempt?.stage = Stage.RENDERER_GONE
                        gone = true
                        return true
                    }
                }
                view.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY))
                view.layout(0, 0, 1080, 1920)
                val policy = if (searching) "script-src 'none'" else
                    "script-src 'unsafe-inline' https://$origin; style-src 'unsafe-inline' https://$origin; connect-src https://$origin"
                val prefix = """<!doctype html><meta charset="utf-8"><meta name="referrer" content="no-referrer">
                    <meta http-equiv="x-dns-prefetch-control" content="off">
                    <meta http-equiv="Content-Security-Policy" content="default-src 'none'; base-uri 'none'; form-action 'none'; frame-src 'none'; worker-src 'none'; object-src 'none'; $policy">"""
                attempt?.stage = Stage.LOAD
                view.loadDataWithBaseURL(base, prefix + (if (searching) "" else RESTRICT) + html, "text/html", "UTF-8", base)
                var last: String? = null
                var stable = 0
                while (!ready && !gone) delay(100)
                if (gone) return@withContext null
                attempt?.stage = Stage.SNAPSHOT
                if (searching) return@withContext view.evaluate(RESULTS)
                repeat(24) {
                    delay(350)
                    if (gone || view.url?.substringBefore('#') != base) return@withContext null
                    val raw = view.evaluate(BODY) ?: return@withContext null
                    val text = (JSONTokener(raw).nextValue() as? String)?.trim()?.take(24_000)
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
                try { view.destroy() } finally {
                    if (isolated && WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
                        runCatching { ProfileStore.getInstance().deleteProfile(name) }
                    }
                }
            }
        }

    private suspend fun WebView.evaluate(script: String): String? = suspendCancellableCoroutine { continuation ->
        evaluateJavascript(script) { result -> continuation.resume(result?.takeIf { it.length <= 256 * 1024 }) }
    }

    private companion object {
        val ENGINES = listOf("https://html.duckduckgo.com/html/", "https://www.bing.com/search").map { it.toHttpUrl() }
        const val AGENT = "Mozilla/5.0 (Linux; Android 12) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Mobile Safari/537.36"
        val CHALLENGE = Regex("(?i)anomaly-modal|challenge-form|verify you are human|人机验证|安全验证|b_captcha")
        val ACTION = Regex("(?i)/(?:logout|login|sign-?in|sign-?out|oauth|delete|unsubscribe|redirect|track|click|confirm|activate|revoke|remove)(?:/|$)")
        val SECRET = Regex("(?i)(?:^|[^a-z0-9])(?:sk-|AIza|bearer[+]|api[_-]?key:|access[_-]?token:)")
        val ASSET = Regex("/[a-zA-Z0-9_./~-]{1,1024}\\.(?:js|mjs|css|json)")

        // No JavaScript bridge. Disable transports not mediated by shouldInterceptRequest.
        const val RESTRICT = """<script>
            for (const key of ['RTCPeerConnection','webkitRTCPeerConnection','WebTransport','WebSocket'])
                Object.defineProperty(window,key,{value:undefined,writable:false,configurable:false});
        </script>"""

        const val RESULTS = """(() => {
            const out = [];
            for (const a of document.querySelectorAll('a.result__a,li.b_algo h2 a,h2 a[href],h3 a[href]')) {
                const href = a.getAttribute('href') || '';
                if (!href || href.length > 4096 || a.closest('.result--ad,.b_ad')) continue;
                const box = a.closest('.result,li.b_algo,article,li') || a.parentElement.parentElement;
                const s = box && box.querySelector('.result__snippet,.b_caption p,p');
                out.push([href, a.textContent.slice(0,220), s ? s.textContent.slice(0,400) : '']);
                if (out.length === 32) break;
            }
            return out;
        })()"""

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
