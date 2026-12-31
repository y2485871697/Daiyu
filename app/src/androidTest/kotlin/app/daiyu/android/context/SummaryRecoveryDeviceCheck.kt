package app.daiyu.android.context

import app.daiyu.android.domain.*
import app.daiyu.android.model.ProviderProtocol
import app.daiyu.android.model.ProviderSnapshot
import app.daiyu.android.storage.ModelSettings
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.URL
import java.security.cert.Certificate
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.HttpsURLConnection

/** Standalone Android check using the paired release and test APKs. No network or installed stores. */
object SummaryRecoveryDeviceCheck {
    private val binding = SummaryModelBinding("fixture", "summary")
    private fun input() = CompressionInput((1..3).map { i ->
        Message(MessageId("source-$i"), ConversationId("owner"), RunId("run-$i"), Message.USER_ROLE,
            listOf(MessageBlock.Text("text", "row-$i" + "a".repeat(9_000))), RunStatus.COMPLETED)
    }, "frozen")
    private fun failure(status: Int? = null, retry: Long? = null): ModelRequestException {
        val stream = status == null
        val reason = when (status) { null -> ModelFailure.NETWORK; 429 -> ModelFailure.RATE_LIMIT; else -> ModelFailure.SERVER }
        val obs = ModelTransportDiagnostic(
            if (stream) ModelTransportPhase.READING_STREAM else ModelTransportPhase.WAITING_HEADERS,
            if (stream) ModelTransportCause.PREMATURE_EOF else ModelTransportCause.HTTP,
            ModelRequestKind.POST, 5L, if (stream) 4L else null, if (stream) 9L else 0L, null, true, false, eofSeen = stream)
        return ModelRequestException(reason, ModelRequestDiagnostic(status, transport = obs, retryAfterMillis = retry))
    }
    private fun simulated(usage: BoundSummaryUsagePort, budget: Long,
        action: (String, (ModelEvent) -> Unit) -> Unit): BoundSummaryModel {
        val transport = SummaryModelTransport { history, _ ->
            usage.claim()
            val body = (history.single().blocks.single() as MessageBlock.Text).text
            object : ModelSession {
                override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
                    check(outputs.isEmpty())
                    action(body, sink)
                }
                override fun cancel() = Unit
            }
        }
        return BoundSummaryModel(binding, transport, 32_000, 20_000, { SummaryRequestDeadline(10_000) },
            requireCheckpointFormat = true, inputLimitBytes = budget).also { it.rebind = { next -> simulated(next, budget, action) } }
    }

    private fun shards(failAt: Int, error: Int? = null, twice: Boolean = false) {
        val cancellation = ContextPreparationCancellation()
        val opens = AtomicInteger()
        fun port() = BoundSummaryUsagePort("owner", { opens.incrementAndGet() }) {}
        val calls = ConcurrentHashMap<String, Int>()
        val together = CyclicBarrier(3)
        val first = resolveSummaryQueue(listOf("a", "b"), port(), cancellation::check) { route, usage ->
            simulated(checkNotNull(usage), if (route == "a") 15_000 else 32_000) { body, sink ->
                val i = if ("合并按时间排序" in body) 0 else (1..3).single { "row-$it" in body }
                val n = calls.merge("$route$i", 1) { a, b -> a + b }!!
                if (route == "a" && i > 0 && n == 1) together.await(4, TimeUnit.SECONDS)
                if (route == "a" && i == failAt && (n == 1 || twice)) {
                    sink(ModelEvent.TextDelta("damaged", "NOT_A_CHECKPOINT"))
                    throw failure(error)
                }
                if (i == 0) {
                    check("NOT_A_CHECKPOINT" !in body && "row-" !in body)
                    val order = (1..3).map { body.indexOf("fact-$it") }
                    check(order.first() >= 0 && order.zipWithNext().all { (a, b) -> a < b })
                }
                sink(ModelEvent.TextFinal("ok", summaryCheckpointFixture() + "\n- fact-$i"))
            }
        }
        val text = OrderedSummary(first, cancellation::check, ::port) { model, next ->
            HarnessContextSummarizer(model, cancellation, nextModel = next)
        }.summarize(input())
        check("fact-0" in text && "NOT_A_CHECKPOINT" !in text)
        val fallback = twice || error != null
        val expected = mutableMapOf("a1" to 1, "a2" to 1, "a3" to 1)
        if (failAt == 0 || !fallback) expected["a0"] = 1
        if (error == null) expected["a$failAt"] = 2
        if (fallback) { expected["b$failAt"] = 1; expected["b0"] = 1 }
        check(calls == expected && opens.get() == calls.values.sum()) { "$calls expected $expected claims=$opens" }
        println("PASS layer=$failAt http=$error twice=$twice actual=$calls")
    }

    private class Wire(val status: Int, val response: String) : HttpsURLConnection(URL("https://example.invalid/fixture")) {
        var posts = 0
        var closed = false
        override fun connect() {}
        override fun disconnect() { closed = true }
        override fun usingProxy() = false
        override fun getCipherSuite() = "fixture"
        override fun getLocalCertificates(): Array<Certificate>? = null
        override fun getServerCertificates(): Array<Certificate> = emptyArray()
        override fun getOutputStream() = ByteArrayOutputStream().also { posts++ }
        override fun getResponseCode() = status
        override fun getContentType() = "text/event-stream"
        override fun getErrorStream() = if (status == 200) null else "{}".byteInputStream()
        override fun getInputStream() = response.byteInputStream()
    }

    private fun wire() {
        val text = JSONObject.quote(summaryCheckpointFixture())
        val partial = """data: {"type":"response.output_text.delta","item_id":"speculative","content_index":0,"delta":"incomplete"}"""
        val terminal = """data: {"type":"response.completed","response":{"status":"completed","output":[{"type":"message","id":"final","role":"assistant","content":[{"type":"output_text","text":$text}]}],"usage":{"input_tokens":10,"output_tokens":20}}}"""
        val wires = listOf(Wire(429, ""), Wire(503, ""), Wire(200, "$partial\n\n"), Wire(200, "$terminal\n\n"))
        val provider = ProviderSnapshot.capture(ModelSettings("https://example.invalid/v1", binding.modelId,
            "fixture-not-a-credential", true, protocol = ProviderProtocol.RESPONSES))
        val config = SummaryProviderConfiguration(binding, provider, binding.modelId, 24_000, 23_104, 256, 128, 512, 60_000)
        val scheduler = SummaryDeadlineScheduler { _, _ -> AutoCloseable {} }
        val ids = mutableListOf<Int>()
        val reported = mutableListOf<Int>()
        val ports = mutableListOf<BoundSummaryUsagePort>()
        var index = 0
        fun port(): BoundSummaryUsagePort {
            val id = ports.size
            return BoundSummaryUsagePort("owner", { ids += id }) { reported += id }.also { ports += it }
        }
        val cancellation = ContextPreparationCancellation()
        val first = resolveSummaryQueue(listOf(1, 2, 3), port(), cancellation::check) { _, usage ->
            ProviderSummaryModelResolver({ config }, {
                check(index == 0 || wires[index - 1].closed)
                wires[index++]
            }, scheduler, usage).resolve(binding)!!
        }
        val result = OrderedSummary(first, cancellation::check, ::port) { model, next ->
            ModelContextSummarizer(model, cancellation, next)
        }.summarize(input())
        check("incomplete" !in result && "retained summary fact" in result)
        check(ids == listOf(0, 1, 2, 3) && reported.isNotEmpty() && reported.all { it == 3 }) { "$ids $reported" }
        check(ports.map { it.failed } == listOf(true, true, true, false))
        check(wires.all { it.posts == 1 && it.closed })
        println("PASS provider 429 -> 503 -> partial SSE EOF -> complete, claims=$ids reported=$reported")
    }

    private fun formatRepair() {
        for (repairWorks in listOf(true, false)) {
            val cancellation = ContextPreparationCancellation()
            val calls = mutableListOf<String>()
            var claims = 0
            fun port() = BoundSummaryUsagePort("owner", { claims++ }) {}
            val first = resolveSummaryQueue(listOf("a", "b"), port(), cancellation::check) { route, usage ->
                simulated(checkNotNull(usage), 64_000) { body, sink ->
                    val repairing = "校验失败：" in body
                    check(repairing == ("row-1" !in body))
                    calls += if (repairing) "$route-repair" else route
                    val valid = route == "b" || (repairing && repairWorks)
                    sink(ModelEvent.TextFinal("summary", if (valid) summaryCheckpointFixture() else "## 无效标题"))
                }
            }
            val result = OrderedSummary(first, cancellation::check, ::port, automatic = true) { model, next ->
                ModelContextSummarizer(model, cancellation, next)
            }.summarize(input())
            check("retained summary fact" in result)
            check(calls == if (repairWorks) listOf("a", "a-repair") else listOf("a", "a-repair", "b"))
            check(claims == calls.size)
        }
    }

    private fun stopped() {
        val cancellation = ContextPreparationCancellation()
        val started = CountDownLatch(1)
        val count = AtomicInteger()
        val result = AtomicReference<Throwable>()
        fun model() = simulated(BoundSummaryUsagePort("owner", { count.incrementAndGet() }) {}, 32_000) { _, _ ->
            started.countDown(); throw failure(503, 5_000)
        }
        val worker = Thread {
            result.set(runCatching { ModelContextSummarizer(model(), cancellation, ::model).summarize(input()) }.exceptionOrNull())
        }
        worker.start()
        check(started.await(4, TimeUnit.SECONDS))
        Thread.sleep(150)
        cancellation.cancel()
        worker.join(2_000)
        check(!worker.isAlive && count.get() == 1 && result.get() is CancellationException) { "${result.get()}" }
        println("PASS cancelled in backoff without a second claim")
    }

    private fun limits() {
        val e = failure()
        val d = checkNotNull(e.diagnostic)
        val t = checkNotNull(d.transport)
        for (blocked in listOf(t.copy(localDisconnectRequested = true), t.copy(completionReceived = true),
            t.copy(cause = ModelTransportCause.TLS), t.copy(phase = ModelTransportPhase.DECODING))) {
            check(!ModelRequestException(e.failure, d.copy(transport = blocked)).reconnectableSummary())
        }
        check(!ModelRequestException(ModelFailure.RATE_LIMIT, failure(429).diagnostic!!
            .copy(providerCode = ProviderErrorCode.INSUFFICIENT_QUOTA)).reconnectableSummary())
        val n = AtomicInteger()
        fun model() = simulated(BoundSummaryUsagePort("owner", { n.incrementAndGet() }) {}, 32_000) { _, _ -> throw failure(503) }
        val caught = runCatching { ModelContextSummarizer(model(), ContextPreparationCancellation(), ::model).summarize(input()) }.exceptionOrNull()
        check(caught is ModelRequestException && caught.diagnostic?.httpStatus == 503 && n.get() == 3)
        val state = SummaryRecovery()
        state.bind(model())
        state.advance(listOf("one", "two"))
        state.parts(listOf("finished", "unresolved")).results.set(0, "first")
        check(state.reusable { _, _, _ -> false } == null && state.previous == listOf("one", "two"))
        check(state.reusable { i, _, _ -> i == 1 } != null)
        state.bind(model().copy(requireCheckpointFormat = false))
        check(!state.hasProgress && state.layer == 0)
        println("PASS retry ceiling, transport exclusions, budget and format boundaries")
    }

    @JvmStatic fun main(args: Array<String>) {
        check(args.isEmpty())
        wire()
        formatRepair()
        shards(2)
        shards(2, twice = true)
        shards(0, twice = true)
        shards(2, 429)
        shards(0, 503)
        stopped()
        limits()
    }
}
