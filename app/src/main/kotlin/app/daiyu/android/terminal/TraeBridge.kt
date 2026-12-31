package app.daiyu.android.terminal

import com.example.traework2api.CancelSignal
import com.example.traework2api.TraeAgentV3Upstream
import com.example.traework2api.TraeAgentV5Upstream
import com.example.traework2api.TraeRegion
import com.example.traework2api.TraeUpstream
import java.io.Closeable
import java.io.DataInputStream
import java.io.IOException
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.*
import okhttp3.OkHttpClient
import org.json.JSONObject

/** The child owns the account pool. Only a validated per-guest connection can submit a chat. */
internal class TraeBridge(private val listener: ServerSocket, proof: String) : Closeable {
    private val key = SecretKeySpec(proof.toByteArray(), "HmacSHA256")
    private val sockets = ConcurrentHashMap.newKeySet<Socket>()
    private val slots = Semaphore(8)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val client = OkHttpClient.Builder().connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(180, TimeUnit.SECONDS).retryOnConnectionFailure(false).build()

    fun start() {
        listener.soTimeout = 0
        scope.launch {
            while (isActive) {
                val socket = try { listener.accept() } catch (_: IOException) { break }
                if (!slots.tryAcquire()) { socket.close(); continue }
                sockets.add(socket)
                if (!isActive) { socket.close(); break }
                launch {
                    val cancel = CancelSignal()
                    try {
                        socket.use { serve(it, cancel) }
                    } catch (_: Exception) {
                        // Don't log exception messages: this connection carries private request data.
                    } finally {
                        cancel.cancel()
                        sockets.remove(socket)
                        slots.release()
                    }
                }
            }
        }
    }

    private fun serve(socket: Socket, cancel: CancelSignal) {
        socket.soTimeout = 5000
        val input = DataInputStream(socket.getInputStream().buffered())
        val output = socket.getOutputStream()
        val nonce = ByteArray(32).also { input.readFully(it) }
        val challenge = ByteArray(32).also { SecureRandom().nextBytes(it) }
        fun mac(prefix: String) = Mac.getInstance("HmacSHA256").run {
            init(key); update(prefix.toByteArray()); update(nonce); doFinal(challenge)
        }
        output.write(challenge)
        val answer = ByteArray(32).also { input.readFully(it) }
        check(MessageDigest.isEqual(answer, mac("guest:")))
        output.write(mac("host:"))
        val length = input.readInt()
        require(length in 1..16 * 1024 * 1024)
        val request = JSONObject(ByteArray(length).also { input.readFully(it) }.toString(Charsets.UTF_8))
        socket.soTimeout = 0
        scope.launch {
            try { input.read() } catch (_: IOException) { } finally { cancel.cancel() }
        }
        val uid = request.getString("uid")
        val token = request.getString("token")
        require(uid.isNotBlank() && token.isNotBlank() && !TraeAgentV3Upstream.isSaasToken(token))
        val body = TraeUpstream.prepareBody(request.getJSONObject("body"), quiet = true)
        var emitted = false
        var failure: String? = "agent:empty"
        val write: (String) -> Unit = { frame ->
            // Only forward choices. Hold DONE until the terminal result is known.
            val data = frame.trim().removePrefix("data:").trim()
            if (data.startsWith("{") && (JSONObject(data).optJSONArray("choices")?.length() ?: 0) > 0) {
                emitted = true
                output.write("data: $data\n\n".toByteArray())
            }
        }
        val finish: (JSONObject?, String?) -> Unit = { _, err -> failure = err ?: if (emitted) null else "agent:empty" }
        TraeAgentV5Upstream.chat(body, token, uid, client, write, cancel, finish)
        if (allowFallback(emitted, cancel.isCancelled, failure) && TraeAgentV3Upstream.eligible(body, token, uid, TraeRegion.CN)) {
            failure = "agent:empty"
            TraeAgentV3Upstream.chat(body, token, uid, client, write, cancel, finish)
        }
        if (cancel.isCancelled) return
        val end = terminalFrame(failure)
        output.write(end.toByteArray())
    }

    override fun close() {
        scope.cancel()
        runCatching { listener.close() }
        sockets.forEach { runCatching { it.close() } }
        client.dispatcher.cancelAll()
        client.connectionPool.evictAll()
    }

    companion object {
        // Only classify the final failure, after any eligible same-account V5 → V3 fallback.
        // A rejected request must not cool a healthy account or fan out to other channels.
        internal fun terminalFrame(failure: String?): String = when (failure) {
            null -> "data: [DONE]\n\n"
            "agent:429", "agent:http:429", "agent:3004", "agent:4017" -> "error:rate\n"
            "agent:4011", "agent:4011_denied", "agent:1001", "agent:1005", "agent:4001", "agent:4023",
            "agent:image_remote", "agent:image_invalid", "agent:image_too_large", "agent:image_too_many",
            "agent:content_security", "agent:access_rejected", "agent:context_too_long", "agent:4026",
            "agent:compaction_required", "agent:http:400", "agent:http:413", "agent:http:422" -> "error:rejected\n"
            "agent:4008", "agent:1008" -> "error:quota\n"
            "agent:401", "agent:http:401" -> "error:auth\n"
            else -> "error:upstream\n"
        }

        internal fun allowFallback(emitted: Boolean, cancelled: Boolean, failure: String?): Boolean =
            !emitted && !cancelled && TraeAgentV5Upstream.shouldFallbackV5ToV3(failure)
    }
}
