package app.daiyu.android

import app.daiyu.android.diagnostics.CheckpointPressure
import app.daiyu.android.domain.*
import app.daiyu.android.model.AdjacentStreamInput
import app.daiyu.android.model.ParallelStreamInput
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Isolated release: verify the emitted stream, not just concurrent watermarks. */
internal fun verifyParallelStreamInput() {
    val output = mutableListOf<ModelEvent>()
    val alarms = mutableListOf<Pair<Long, Runnable>>()
    var front = true
    var requestCount = 3
    var clock = 0L
    val metrics = CheckpointPressure()
    fun buffer(write: (ModelEvent) -> Unit = { output.add(it) }) = AdjacentStreamInput(
        write, { requestCount }, { front }, counters = metrics, now = { clock }, schedule = { ms, action ->
            alarms.add(ms to action)
            Runnable {} // Deliberately deliver stale callbacks to test the ticket fence.
        })
    fun text(s: String, id: String = "a") = ModelEvent.TextDelta(id, s)
    fun thought(s: String) = ModelEvent.ReasoningDelta("b", s)
    val combined = buffer()
    val tool = ModelEvent.ToolReady(ToolInvocation(ToolCallId("call-1"), "read_text_file", "{}"))
    val replace = ModelEvent.ReasoningDelta("b", "changed", cumulative = true)
    val usage = ModelEvent.Usage(8L, 5L)
    val done = ModelEvent.TextFinal("a", "end")
    val big = "中".repeat(2048)
    val inputs = listOf(text("甲"), text("a"), text("🙂"), text("b", "b"), text("c", "b"),
        thought("d"), thought("e"), thought("f"), replace, thought("g"), thought("h"), tool,
        text("t"), text("1"), text("2"), usage, text("3"), text("4"), text(""), text("5"), text(big),
        text("6"), done, text("7"), text("\uD83D"), text("\uDE42"))
    inputs.forEach(combined::accept)
    check(output.last() == text("7"))
    combined.finish(); combined.finish(); alarms.forEach { it.second.run() }
    check(output == listOf(text("甲"), text("a🙂"), text("b", "b"), text("c", "b"),
        thought("d"), thought("ef"), replace, thought("g"), thought("h"), tool, text("t"), text("12"),
        usage, text("3"), text("4"), text(""), text("5"), text(big), text("6"), done, text("7"), text("🙂")))
    check(metrics.streamUnits.get() == metrics.streamEmitUnits.get())
    check(metrics.streamPieces.get() == (inputs.size - 4).toLong())
    check(metrics.streamEmits.get() == (output.size - 4).toLong())
    output.clear()
    val timed = buffer()
    timed.accept(text("1")); check(output.size == 1)
    timed.accept(text("2")); check(alarms.last().first == 224L)
    clock += 144_000_000L
    timed.accept(text("3")); check(output.last() == text("23"))
    timed.accept(text("4")); val stale = alarms.last().second
    front = false; requestCount = 20
    val beforeBackground = alarms.size
    timed.accept(text("5")); timed.accept(text("6")); stale.run()
    check(output.takeLast(3) == listOf(text("4"), text("5"), text("6")))
    check(alarms.size == beforeBackground && metrics.streamIdle.get() == 0L)
    front = true
    timed.accept(text("7")); check(output.last() == text("7"))
    timed.accept(text("8")); check(output.last() == text("7") && alarms.last().first == 224L)
    alarms.last().second.run(); check(output.last() == text("8") && metrics.streamIdle.get() == 1L)
    timed.accept(text(big.drop(1))); timed.accept(text("中")); check(output.last() == text(big))
    timed.accept(text(big.drop(1))); timed.accept(text("78")); check(output.last() == text(big.drop(1)))
    requestCount = 2; timed.accept(text("9")); timed.accept(text("10"))
    check(output.takeLast(3) == listOf(text("78"), text("9"), text("10")))
    requestCount = 3; timed.accept(text("visible")); timed.accept(text("discard"))
    timed.close(); alarms.last().second.run(); timed.finish()
    check(output.last() == text("visible"))
    // One foreground, nineteen hidden streams. A producer checks the exact
    // return boundary, not just equality after finish(). No wall-clock sleeps.
    output.clear()
    requestCount = 20
    val lanes = List(20) { buffer() }
    val delivered = List(20) { mutableListOf<ModelEvent>() }
    val directStart = metrics.streamDirect.get()
    val unitStart = metrics.streamUnits.get() - metrics.streamEmitUnits.get()
    val beforeWave = alarms.size
    for (i in 0 until 12) for (lane in lanes.indices) {
        front = lane == 0
        val event = if (i < 6) text("$i") else thought("$i")
        lanes[lane].accept(event)
        if (!front) check(output.single() == event)
        delivered[lane].addAll(output); output.clear()
    }
    lanes.forEachIndexed { index, batch ->
        batch.finish(); delivered[index].addAll(output); output.clear()
    }
    check(metrics.streamDirect.get() - directStart == 19L * 12)
    check(metrics.streamUnits.get() - metrics.streamEmitUnits.get() == unitStart)
    check(alarms.size == beforeWave + 2)
    check(delivered.first() == listOf(text("0"), text("12345"), thought("6"), thought("7891011")))
    check(delivered.drop(1).all { it.size == 12 })
    alarms.forEach { it.second.run() }; check(output.isEmpty())
    front = true
    val failed = IllegalStateException("commit")
    var writes = 0
    val reject = buffer { if (++writes > 1) throw failed }
    reject.accept(text("a")); reject.accept(text("b")); alarms.last().second.run()
    check(runCatching { reject.accept(tool) }.exceptionOrNull() === failed)
    check(runCatching { reject.finish() }.exceptionOrNull() === failed && writes == 2)
    val idle = CountDownLatch(1)
    val real = AdjacentStreamInput({ if (it == text("tail")) idle.countDown() }, { 3 }, { true })
    try {
        real.accept(text("head")); real.accept(text("tail"))
        check(idle.await(3, TimeUnit.SECONDS)); real.finish()
    } finally { real.close() }

    val mux = ParallelStreamInput()
    fun plain(block: ((ModelEvent) -> Unit) -> Unit) = object : ModelSession {
        override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) = block(sink)
        override fun cancel() = Unit
    }
    fun wrap(session: ModelSession) = mux.wrap(ModelPort { session }) { true }.open(emptyList())
    val cursor = object : ResumableModelSession {
        override val canResume = true
        override fun resume(sink: (ModelEvent) -> Unit) = error("not reached")
        override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) = error("not reached")
        override fun cancel() = Unit
    }
    check(wrap(cursor) === cursor)
    val rebind = object : RequestRebindingModelSession, ModelSession by plain({}) {
        override fun needsRebind() = true
    }
    check(wrap(rebind) === rebind)
    val transport = java.io.IOException("transport")
    fun nested(run: () -> Unit) = wrap(plain { wrap(plain { run() }).next(emptyList()) {} }).next(emptyList()) {}
    nested {
        output.clear()
        val stream = wrap(plain { sink -> sink(text("first")); sink(text("a")); sink(text("b")); throw transport })
        check(runCatching { stream.next(emptyList()) { output.add(it) } }.exceptionOrNull() === transport)
        check(output == listOf(text("first"), text("ab")))
        writes = 0
        check(runCatching { stream.next(emptyList()) { if (++writes == 2) throw failed } }.exceptionOrNull() === failed)
        check(writes == 2 && failed.suppressed.any { it === transport })
        output.clear()
        lateinit var session: ModelSession
        session = wrap(plain { sink -> sink(text("head")); sink(text("not admitted")); session.cancel() })
        session.next(emptyList()) { output.add(it) }
        check(output == listOf(text("head")))
    }
    output.clear()
    wrap(plain { it(text("1")); it(text("2")); it(text("3")) }).next(emptyList()) { output.add(it) }
    check(output.size == 3)
    android.util.Log.i("DaiyuHistoryCheck", "stream_front=1 background_sync=19 direct=228 reentry=1")
    android.util.Log.i("DaiyuHistoryCheck", "stream_units=1 order=1 idle=1 failure=1 cancel=1 capabilities=1")
}
