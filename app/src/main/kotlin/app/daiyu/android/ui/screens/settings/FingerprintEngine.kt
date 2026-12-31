package app.daiyu.android.ui.screens.settings

import android.annotation.SuppressLint
import android.content.Context
import android.util.Base64
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import kotlin.coroutines.resume

internal data class FingerprintResult(
    val ranking: List<Pair<String, Double>>,
    val accepted: Int,
    val tokenizer: String?,
    val replay: Boolean = false,
)

/** No HTML controls, URL navigation, network, filesystem, JS interface or credentials.
 * Chromium's renderer hosts the bundled upstream JS/Wasm kernel; native code owns all I/O. */
internal class FingerprintEngine(context: Context, private val update: Boolean = true) {
    private val app = context.applicationContext
    private val data = FingerprintData(app)
    private var runtime: WebView? = null
    private var closed = false

    @SuppressLint("SetJavaScriptEnabled")
    suspend fun initialize(): List<String> {
        check(!closed && runtime == null)
        val ready = CompletableDeferred<Unit>()
        val view = WebView(app)
        runtime = view
        view.settings.apply {
            allowFileAccess = false
            allowContentAccess = false
            blockNetworkLoads = true
            javaScriptEnabled = true
        }
        view.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView, url: String?) { ready.complete(Unit) }
            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                if (runtime === view) { runtime = null; view.destroy() }
                ready.completeExceptionally(IllegalStateException("renderer")); return true
            }
        }
        view.loadDataWithBaseURL("https://fingerprint.invalid/", "<!doctype html><meta charset=utf-8>", "text/html", "UTF-8", null)
        checkNotNull(withTimeoutOrNull(15000) { ready.await() })
        val code = withContext(Dispatchers.IO) { app.assets.open("fingerprint/engine.js").bufferedReader().use { it.readText() } }
        eval("$code\n;typeof Finger==='object' && [1]")
        // Never report ready until the three-answer reranker is usable on this WebView.
        checkNotNull(withTimeoutOrNull(15000) {
            while (true) {
                when (eval("globalThis.fingerprintKernel")) {
                    "1" -> break
                    "0" -> delay(40)
                    else -> error("Kernel initialization failed")
                }
            }
        })
        val available = withContext(Dispatchers.IO) { data.cached() }
        for (id in available) {
            try {
                val names = load(id)
                withContext(Dispatchers.IO) { data.accepted(id) }
                if (update) data.refresh()
                return names
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { withContext(Dispatchers.IO) { data.discard(id) } }
        }
        val names = load(null)
        if (update) data.refresh()
        return names
    }

    private suspend fun load(id: String?): List<String> {
        val info = withContext(Dispatchers.IO) {
            fun json(name: String) = data.open(id, name).bufferedReader().use { JSONObject.quote(it.readText()) }
            json("bank.json") to json("tokens.json")
        }
        eval("window.parts=[];window.total=0;true")
        withContext(Dispatchers.IO) {
            data.open(id, "detector.bin").use { input ->
                val block = ByteArray(256 * 1024)
                while (true) {
                    var n = 0
                    while (n < block.size) {
                        val count = input.read(block, n, block.size - n)
                        if (count <= 0) break
                        n += count
                    }
                    if (n == 0) break
                    val bytes = Base64.encodeToString(block, 0, n, Base64.NO_WRAP)
                    withContext(Dispatchers.Main.immediate) {
                        eval("parts.push(atob('$bytes'));total+=$n")
                    }
                }
            }
        }
        val raw = eval("""(()=>{
            const bytes=new Uint8Array(total);let i=0;
            for(const part of parts) for(let j=0;j<part.length;j++) bytes[i++]=part.charCodeAt(j);
            parts=[];return Finger.initialize(JSON.parse(${info.first}),bytes,JSON.parse(${info.second}));
        })()""")
        return strings(raw)
    }

    suspend fun challenges(): List<String> = strings(eval("Finger.challenges()"))

    suspend fun detect(answers: Map<Int, String>, tokenizer: String?): FingerprintResult {
        require(answers.isNotEmpty() && answers.all { (i, text) -> i in 0..2 && text.isNotBlank() && text.length <= 36000 })
        val payload = JSONObject().apply { answers.forEach { (i, text) -> put(i.toString(), text) } }
        val result = JSONObject(eval("Finger.detect(JSON.parse(${JSONObject.quote(payload.toString())}))"))
        val rows = result.getJSONArray("ranking")
        val ranked = List(rows.length()) { index ->
            val row = rows.getJSONArray(index)
            row.getString(0) to if (row.isNull(1)) Double.NaN else row.getDouble(1).also { require(it in 0.0..1.0) }
        }
        return FingerprintResult(ranked, result.getInt("accepted"), tokenizer, result.optBoolean("replay"))
    }

    suspend fun probe(model: String, sample: suspend (String) -> Long?): String {
        val rows = JSONArray()
        repeat(23) {
            val next = JSONObject(eval("Finger.probe(${JSONObject.quote(model)},$rows)"))
            if (next.has("result")) return next.getString("result")
            check(rows.length() < 22)
            val prompt = next.getString("prompt").also { require(it.length in 1..8192) }
            val tokens = sample(prompt)?.takeIf { it > 0 } ?: return "未返回输入用量"
            rows.put(JSONObject().put("probe", next.get("id")).put("tokens", tokens))
        }
        return "未能确认分词器"
    }

    private fun strings(raw: String): List<String> = JSONArray(raw).let { a -> List(a.length()) { a.getString(it) } }
    private suspend fun eval(script: String): String {
        val js = checkNotNull(runtime)
        return checkNotNull(withTimeoutOrNull(30000) {
            suspendCancellableCoroutine<String> { call ->
                js.evaluateJavascript(script) { if (call.isActive) call.resume(it ?: "null") }
            }
        }).also { check(it != "null" && it != "false") }
    }

    fun close() {
        closed = true
        runtime?.destroy()
        runtime = null
    }
}
