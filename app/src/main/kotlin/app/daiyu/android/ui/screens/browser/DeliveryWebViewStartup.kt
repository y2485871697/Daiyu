package app.daiyu.android.ui.screens.browser

import android.content.Context
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewOutcomeReceiver
import androidx.webkit.WebViewStartUpConfig
import androidx.webkit.WebViewStartUpResult
import androidx.webkit.WebViewStartupException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.Executor

/** Called on Main only after a preview is requested. No Activity, document, URL or WebView
 * is retained here. Cancelling a sheet cancels its wait, not the process-wide provider startup. */
internal object DeliveryWebViewStartup {
    private var pending: CompletableDeferred<Boolean>? = null
    var ready = false
        private set

    suspend fun awaitReady(context: Context): Boolean {
        if (ready) return true
        val request = pending ?: CompletableDeferred<Boolean>().also {
            pending = it
            start(context.applicationContext, it)
        }
        val ok = withTimeoutOrNull(8_000L) { request.await() } == true
        if (pending === request) {
            ready = ok
            pending = null
        }
        return ok
    }

    private fun start(app: Context, request: CompletableDeferred<Boolean>) {
        val io = Dispatchers.IO.asExecutor()
        // Older providers may throw from the executor task before invoking the receiver.
        val executor = Executor { task ->
            io.execute {
                try { task.run() }
                catch (_: RuntimeException) { request.complete(false) }
                catch (_: LinkageError) { request.complete(false) }
            }
        }
        try {
            WebViewCompat.startUpWebView(app, WebViewStartUpConfig.Builder(executor).build(),
                object : WebViewOutcomeReceiver<WebViewStartUpResult, WebViewStartupException> {
                    override fun onResult(result: WebViewStartUpResult) { request.complete(true) }
                    override fun onError(error: WebViewStartupException) { request.complete(false) }
                })
        } catch (_: RuntimeException) { request.complete(false) }
        catch (_: LinkageError) { request.complete(false) }
    }
}
