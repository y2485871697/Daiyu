package app.daiyu.android.model

import app.daiyu.android.domain.providerBaseUri
import okhttp3.Headers
import okio.AsyncTimeout
import org.apache.hc.core5.http.ClassicHttpResponse
import org.apache.hc.core5.http.HttpException
import org.apache.hc.core5.http.config.Http1Config
import org.apache.hc.core5.http.impl.io.DefaultBHttpClientConnection
import org.apache.hc.core5.http.io.entity.EntityTemplate
import org.apache.hc.core5.http.message.BasicClassicHttpRequest
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URL
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** One direct HTTP/1.1 exchange under the configured provider base URL.
 * HttpCore owns framing, including chunked SSE. No proxy, cookie jar, redirect or replay.
 * Keep Android's default network policy restrictive for WebView and all other clients. */
internal class ProviderHttpConnection(url: URL, baseUrl: String) : ModelHttpConnection {
    private val target = url.toURI()
    init {
        val base = providerBaseUri(baseUrl)
        require(base.scheme.equals("http", true) && target.scheme.equals("http", true) &&
            target.rawAuthority == base.rawAuthority && target.rawUserInfo == null && target.rawFragment == null)
        val prefix = base.rawPath.orEmpty().trimEnd('/')
        require(target.rawPath == prefix || target.rawPath.startsWith("$prefix/"))
        require(target.path.split('/').none { it == "." || it == ".." })
    }

    override var requestMethod = "GET"
    override var doOutput = false
    override var instanceFollowRedirects = false
    override var connectTimeout = 20_000
    override var readTimeout = 600_000
    private val headers = Headers.Builder()
    private var entity: EntityTemplate? = null
    private val socket = Socket(java.net.Proxy.NO_PROXY)
    private val attempted = AtomicBoolean()
    private var response: ClassicHttpResponse? = null

    override fun setRequestProperty(name: String, value: String) { headers.set(name, value) }
    override val diagnosticRedactions: Collection<String> get() = headers.build().valuesForDiagnostics()
    override fun send(size: Long, write: (OutputStream) -> Unit) {
        require(size >= 0)
        entity = EntityTemplate(size, null, null) { write(it) }
    }

    override fun responseCode(onRequestSent: () -> Unit): Int {
        response?.let { return it.code }
        check(!instanceFollowRedirects && attempted.compareAndSet(false, true))
        check(if (doOutput) requestMethod == "POST" && entity != null else requestMethod == "GET" && entity == null)
        val path = target.toASCIIString().substringAfter("://").substringAfter('/', "")
        val request = BasicClassicHttpRequest(requestMethod, "/$path")
        for ((name, value) in headers.build()) request.setHeader(name, value)
        request.setHeader("Host", target.rawAuthority)
        request.setHeader("Connection", "close")
        request.setHeader("Accept-Encoding", "identity")
        entity?.let {
            request.entity = it
            request.setHeader("Content-Length", it.contentLength.toString())
        }
        val connection = DefaultBHttpClientConnection(Http1Config.custom()
            .setMaxLineLength(16 * 1024).setMaxHeaderCount(128).setMaxEmptyLineCount(8).build())
        try {
            val address = InetSocketAddress(target.host, if (target.port == -1) 80 else target.port)
            // Check the exact resolved socket address, not a separate DNS lookup.
            if (target.host.equals("localhost", true)) require(address.address?.isLoopbackAddress == true) {
                "localhost 未解析为本机回环地址"
            }
            socket.connect(address, connectTimeout)
            socket.soTimeout = readTimeout
            connection.bind(socket)
            val deadline = object : AsyncTimeout() {
                override fun timedOut() = disconnect()
            }
            deadline.timeout(120, TimeUnit.SECONDS)
            deadline.enter()
            try {
                connection.sendRequestHeader(request)
                if (doOutput) connection.sendRequestEntity(request)
                connection.flush()
            } finally {
                if (deadline.exit()) throw SocketTimeoutException("HTTP write timeout")
            }
            onRequestSent()
            var reply = connection.receiveResponseHeader()
            var interim = 0
            while (reply.code < 200) {
                if (reply.code == 101 || ++interim > 8) throw IOException("Unexpected HTTP response")
                reply = connection.receiveResponseHeader()
            }
            if (reply.code != 204 && reply.code != 304) connection.receiveResponseEntity(reply)
            response = reply
            return reply.code
        } catch (_: HttpException) {
            throw IOException("Invalid HTTP response")
        } finally {
            if (response == null) disconnect()
        }
    }

    override fun responseHeader(name: String): String? = response?.getFirstHeader(name)?.value
    override val contentType: String? get() = responseHeader("Content-Type")?.takeIf { it.isNotBlank() }
        ?: headers["Accept"]?.takeIf { it == "text/event-stream" && (response?.code ?: 0) in 200..299 }
    override val inputStream: InputStream get() {
        val body = checkNotNull(response).entity?.content ?: return byteArrayOf().inputStream()
        // No pooling: closing a cancelled or bounded read must not drain an untrusted body.
        return object : FilterInputStream(body) { override fun close() = disconnect() }
    }
    override val errorStream: InputStream? get() = if ((response?.code ?: 0) in 400..599) inputStream else null
    override fun disconnect() { try { socket.close() } catch (_: IOException) {} }
}
