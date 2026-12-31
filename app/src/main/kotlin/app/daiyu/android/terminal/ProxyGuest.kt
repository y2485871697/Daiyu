package app.daiyu.android.terminal

import android.os.SystemClock
import app.daiyu.android.ChatApplication
import app.daiyu.android.integration.tools.TerminalPtyLaunch
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Base64
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPOutputStream
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.json.JSONObject

/** Owns exactly one selected generation, through confirmed exit (also on failed startup). */
internal class ProxyGuest(private val app: ChatApplication, private val stage: (String) -> Unit) {
    private var launch: TerminalPtyLaunch.Linux? = null
    private var process: Process? = null
    private var startup: PtyStartupCleanup? = null
    private var probe: BackendProbeCleanup? = null
    private var socket: Socket? = null
    private var bridge: TraeBridge? = null
    private var listener: ServerSocket? = null
    private lateinit var input: InputStream
    private val proof = CompletableDeferred<String>()
    private val loop = InetAddress.getByName("127.0.0.1")

    private fun command(port: Int, control: Int): String {
        fun read(path: String) = app.assets.open("proxy/$path").bufferedReader().use { it.readText() }
        val code = read("linux_gateway.py").replace("@DAIYU_LOCK@", read("requirements.lock"))
            .replace("@DAIYU_MUSL@", read("requirements-musl.lock"))
            .replace("# @DAIYU_AUTH@", read("authorization.py"))
            .replace("# @DAIYU_CREDITS@", read("credits.py"))
            .replace("# @DAIYU_TRAE@", read("trae_policy.py"))
            // Omit standalone Python comments after expansion to fit the 32 KiB command limit.
            .lineSequence().filterNot { it.trimStart().startsWith("# ") }.joinToString("\n")
        val zone = java.util.TimeZone.getDefault().id.takeIf { it.matches(Regex("[A-Za-z0-9_+./:-]+")) } ?: "UTC"
        val bytes = ByteArrayOutputStream()
        GZIPOutputStream(bytes).use { it.write(code.toByteArray()) }
        val payload = Base64.getEncoder().encodeToString(bytes.toByteArray())
        val boot = "import base64,gzip;exec(gzip.decompress(base64.b64decode(\"$payload\")))"
        val script = "export TZ='$zone'; s='$boot'; port=$port; control=$control\n" + read("bootstrap.sh")
        require(script.toByteArray().size <= 32768)
        return script
    }

    suspend fun start(port: Int, scope: CoroutineScope) {
        val state = withTimeoutOrNull(10000) { app.terminalProvider.state.first { it !is TerminalApplicationState.Loading } }
        val linux = (state as? TerminalApplicationState.Ready)?.application ?: error("linux")
        val frozen = linux.freezeSelectedCommandLaunchOnWorker(app.cacheDir, app.filesDir) ?: error("linux")
        launch = frozen
        frozen.revalidate()
        frozen.claim()
        frozen.claimCommandExecution()
        val config = frozen.commandConfiguration()
        check(config.backend == "linux" && config.linux != null)
        val backend = try { BackendSelection.select(app, config) }
            catch (e: BackendUnavailable) { probe = e.cleanup; throw e }
        frozen.revalidate()
        ServerSocket(0, 8, loop).let { server ->
            listener = server
            val script = command(port, server.localPort)
            stage("python")
            val child = try {
                if (backend.rootScope != null) RootScopeCommandProcess.open(app, backend, script, UUID.randomUUID().toString())
                else backend.builder(backend.shell + listOf("-c", script)).redirectErrorStream(true).start()
            } catch (e: PtyStartupFailure) { startup = e.cleanup; throw e }
            process = child
            scope.launch(Dispatchers.IO) {
                try {
                    child.inputStream.bufferedReader().useLines { lines ->
                        for (line in lines) if (!proof.isCompleted && line.startsWith("DY:")) {
                            val part = line.removePrefix("DY:")
                            if (part.matches(Regex("ready:[0-9a-f]{64}"))) proof.complete(part.substringAfter(':'))
                            else stage(part)
                        }
                    }
                } catch (_: Exception) { /* Exit ownership is independent of pipe EOF. */ }
                finally { proof.completeExceptionally(IllegalStateException("guest_exit")) }
            }
            val expected = withTimeout(720000) { proof.await() }
            val deadline = SystemClock.elapsedRealtime() + 10000
            server.soTimeout = 10000
            while (SystemClock.elapsedRealtime() < deadline) {
                val candidate = server.accept()
                try {
                    candidate.soTimeout = 1200
                    val reader = candidate.getInputStream().buffered()
                    if (reader.line(64) == expected) {
                        candidate.soTimeout = 45000
                        socket = candidate
                        input = reader
                        bridge = TraeBridge(server, expected).also { it.start() }
                        return
                    }
                } catch (_: Exception) { /* Ignore unauthenticated local connections. */ }
                finally { if (socket !== candidate) candidate.close() }
            }
            error("control_timeout")
        }
    }

    fun request(action: String, value: String = ""): JSONObject {
        val data = JSONObject().put("action", action).put("value", value).toString() + "\n"
        checkNotNull(socket).getOutputStream().write(data.toByteArray())
        return JSONObject(input.line(1024 * 1024))
    }

    private fun InputStream.line(limit: Int): String {
        val buffer = ByteArrayOutputStream()
        while (buffer.size() <= limit) {
            val b = read()
            check(b >= 0)
            if (b == 10) return buffer.toString("UTF-8")
            buffer.write(b)
        }
        error("oversized_frame")
    }

    suspend fun drain() {
        bridge?.close()
        runCatching { listener?.close() }
        runCatching { socket?.close() }
        runCatching { startup?.requestClose() }
        runCatching { probe?.requestClose() }
        val child = process
        var forced = false
        while (true) {
            try {
                if (child != null && !child.waitFor(6, TimeUnit.SECONDS)) {
                    if (!forced) child.destroy() else child.destroyForcibly()
                    forced = true
                } else if (startup?.awaitTermination(1500) != false && probe?.awaitTermination(1500) != false) {
                    launch?.release()
                    return
                }
            } catch (_: Exception) { /* Keep the pin until the host confirms termination. */ }
            stage("drain")
            delay(1000)
        }
    }
}
