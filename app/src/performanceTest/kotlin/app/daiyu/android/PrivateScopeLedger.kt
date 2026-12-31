package app.daiyu.android

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.compose.runtime.ExperimentalComposeRuntimeApi
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.RecomposeScope
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.State
import androidx.compose.runtime.snapshots.ObserverHandle
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.tooling.CompositionObserver
import androidx.compose.runtime.tooling.CompositionObserverHandle
import androidx.compose.runtime.tooling.CompositionRegistrationObserver
import androidx.compose.runtime.tooling.ObservableComposition
import androidx.compose.runtime.tooling.observe
import androidx.compose.ui.platform.findViewTreeCompositionContext
import app.daiyu.android.diagnostics.ReplayFrameProbe
import app.daiyu.android.diagnostics.ReplayPathCoverage
import app.daiyu.android.diagnostics.ReplayFrameProbe.Area
import app.daiyu.android.diagnostics.ReplayFrameProbe.Source
import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicInteger

/** Disposable, private ONE fixture only. Identity is used only while joining callbacks, never
 * hashed into logs. Do not read state.value from an observer or invalidate a scope to prime it.
 * A scope enter can be a reread/skip: require a direct compiler entry to count body execution.
 * Global writes and applied changes are distinct observations; derived states may have neither. */
@OptIn(ExperimentalComposeRuntimeApi::class)
internal class PrivateScopeLedger(private val owner: ReplayFrameProbe.Sink) :
    CompositionRegistrationObserver, CompositionObserver {
    private val ui = Looper.getMainLooper().thread
    private val foreign = AtomicInteger()
    private var errors = 0
    private var lost = 0
    private var installed = 0
    private var registered = 0
    private var disposed = 0
    private var reads = 0
    private var priorReads = 0
    private var entries = 0
    private var invalidations = 0
    private var pendingAtClose = 0
    private var tooMany = 0
    private var bootLost = 0
    private var registration: CompositionObserverHandle? = null
    private var writes: ObserverHandle? = null
    private var applies: ObserverHandle? = null
    private val handles = IdentityHashMap<ObservableComposition, CompositionObserverHandle>()
    private class Mark(var kind: Source) {
        var write = 0L
        var applied = 0L
        var beforeApply = 0L
    }
    private class Seen {
        val marks = IdentityHashMap<Mark, Long>()
        var pending: Edge? = null
    }
    private class Edge(val source: Int, val invalid: Long, val read: Long, val write: Long, val apply: Long) {
        var enter = 0L
        var body = 0L
        var end = 0L
        var group = -1
        var more = 0
        var others = 0L
        var removed = false
    }
    private val states = IdentityHashMap<Any, Mark>()
    private val scopes = IdentityHashMap<RecomposeScope, Seen>()
    private val edges = ArrayList<Edge>(4096)
    private val active = arrayOfNulls<Edge>(512)
    private val stack = arrayOfNulls<RecomposeScope>(active.size)
    private val compositions = LongArray(128)
    private var depth = 0
    private var level = 0
    private var pairs = 0
    private var maxPairs = 0
    // Store one aggregate per composition for high-frequency enters/reads. Only individual
    // changes and invalidations have point timestamps; do not back-date batched counts.
    private val visits = IntArray(64)
    private val times = LongArray(196608)
    private val kinds = IntArray(times.size)
    private var used = 0
    private fun main(): Boolean {
        if (Thread.currentThread() === ui) return true
        foreign.incrementAndGet()
        return false
    }
    private fun event(time: Long, kind: Int, amount: Int = 1) {
        if (used == times.size || amount !in 1..0x7fffff) { lost++; return }
        if (used != 0 && times[used - 1] > time) { errors++; return }
        times[used] = time
        kinds[used++] = (amount shl 8) or kind
    }
    private fun kind(value: Any?) = when (value) {
        null -> Source.DIRECT
        is MutableState<*> -> Source.MUTABLE
        is State<*> -> Source.DERIVED // unnamed State, not proof of a dependency on any particular write
        else -> Source.UNKNOWN
    }
    private fun mark(value: Any): Mark? {
        states[value]?.let { return it }
        if (states.size >= 32768) { tooMany++; return null }
        return Mark(kind(value)).also { states[value] = it }
    }
    fun source(source: Source, state: Any) {
        if (main()) mark(state)?.kind = source
    }
    private fun seen(scope: RecomposeScope): Seen? {
        scopes[scope]?.let { return it }
        if (scopes.size >= 32768) { tooMany++; return null }
        return Seen().also { scopes[scope] = it }
    }
    fun attach(decor: View) {
        bootLost = ReplayFrameProbe.bootstrap(owner)
        val content = decor.findViewById<ViewGroup>(android.R.id.content)
        val recomposer = (content?.getChildAt(0)?.findViewTreeCompositionContext()
            ?: content?.findViewTreeCompositionContext()) as? Recomposer ?: return
        registration = recomposer.observe(this)
        writes = Snapshot.registerGlobalWriteObserver { state ->
            if (main()) mark(state)?.let { m ->
                val now = System.nanoTime()
                if (m.write == 0L) m.write = now
                event(now, WRITE + m.kind.ordinal)
            }
        }
        applies = Snapshot.registerApplyObserver { values, _ ->
            if (main()) {
                val now = System.nanoTime()
                for (value in values) mark(value)?.let { m ->
                    m.applied = now; m.beforeApply = m.write; m.write = 0L
                    event(now, APPLY + m.kind.ordinal)
                }
            }
        }
        installed = 1
    }
    fun detach() {
        applies?.dispose(); writes?.dispose(); registration?.dispose()
        handles.values.toList().forEach { it.dispose() }; handles.clear()
        if (depth != 0 || level != 0) errors++
        pendingAtClose = scopes.values.count { it.pending != null }
        states.clear(); scopes.clear(); stack.fill(null); active.fill(null)
    }
    override fun onCompositionRegistered(composition: ObservableComposition) {
        if (!main()) return
        if (handles.containsKey(composition)) { errors++; return }
        handles[composition] = composition.setObserver(this)
        registered++
    }
    override fun onCompositionUnregistered(composition: ObservableComposition) {
        if (main()) handles.remove(composition)?.dispose()
    }
    override fun onBeginComposition(composition: ObservableComposition) {
        if (!main()) return
        if (level < compositions.size) compositions[level] = System.nanoTime() else errors++
        level++
    }
    override fun onEndComposition(composition: ObservableComposition) {
        if (!main()) return
        if (level <= 0) { errors++; return }
        val now = System.nanoTime()
        if (--level < compositions.size) owner.region(Area.COMPOSITION, compositions[level], now)
        for (k in visits.indices) if (visits[k] != 0) { event(now, k, visits[k]); visits[k] = 0 }
    }
    override fun onReadInScope(scope: RecomposeScope, value: Any) {
        if (!main()) return
        reads++
        val m = states[value]
        visits[(m?.kind ?: kind(value)).ordinal]++
        // Only join registered or previously mutated values. A cold read is not proof of reuse.
        if (m == null) return
        val info = seen(scope) ?: return
        if (pairs >= 65536 && !info.marks.containsKey(m)) { tooMany++; return }
        if (info.marks.put(m, System.nanoTime()) == null) { pairs++; maxPairs = maxOf(maxPairs, pairs) }
    }
    override fun onScopeInvalidated(scope: RecomposeScope, value: Any?) {
        if (!main()) return
        val now = System.nanoTime()
        invalidations++
        val m = value?.let { mark(it) }
        val k = (m?.kind ?: kind(value)).ordinal
        event(now, INVALID + k)
        val info = seen(scope) ?: return
        val read = if (m == null) 0L else info.marks[m] ?: 0L
        if (read > 0) priorReads++
        info.pending?.let { it.more++; it.others = it.others or (1L shl k); return } // first cause only, count competing causes
        if (edges.size >= 65536) { lost++; return }
        val open = m?.write ?: 0L
        val write = if (open != 0L) open else m?.beforeApply ?: 0L
        val applied = if (open != 0L) 0L else m?.applied ?: 0L
        // Never carry a mutation from before a known subsequent read to a new invalidation.
        val edge = Edge(k, now, read, if (read > 0 && write >= read) write else 0L,
            if (read > 0 && applied >= read) applied else 0L)
        info.pending = edge; edges.add(edge)
    }
    override fun onScopeEnter(scope: RecomposeScope) {
        if (!main()) return
        entries++; visits[ENTER]++
        if (depth < stack.size) {
            stack[depth] = scope
            val info = scopes[scope]
            val edge = info?.pending
            active[depth] = edge
            if (edge != null) edge.enter = System.nanoTime()
            if (info != null) {
                info.pending = null
                // Each pass replaces the scope's dependency set, including reread-only passes.
                pairs -= info.marks.size
                info.marks.clear()
            }
        } else errors++
        depth++
    }
    val needsGroup: Boolean get() = depth in 1..active.size && active[depth - 1]?.body == 0L
    fun executing(group: Area?) {
        if (depth !in 1..active.size) return
        val e = active[depth - 1] ?: return
        if (e.body == 0L) { e.body = System.nanoTime(); e.group = group?.ordinal ?: 99 }
    }
    override fun onScopeExit(scope: RecomposeScope) {
        if (!main()) return
        if (depth == 0) { errors++; return }
        if (--depth >= stack.size) return
        if (scope !== stack[depth]) errors++
        active[depth]?.end = System.nanoTime()
        active[depth] = null; stack[depth] = null
    }
    override fun onScopeDisposed(scope: RecomposeScope) {
        if (!main()) return
        val old = scopes.remove(scope) ?: return
        pairs -= old.marks.size
        old.pending?.removed = true
        disposed++
    }
    fun prepare(emit: (String) -> Unit) {
        emit("pc_version=1 pc_path=1 pc_installed=$installed pc_registered=$registered pc_disposed=$disposed" +
            " pc_entries=$entries pc_reads=$reads pc_invalidations=$invalidations pc_seen=$priorReads" +
            " pc_pending=$pendingAtClose pc_capacity=$tooMany pc_pairs=$maxPairs pc_boot_lost=$bootLost" +
            " pc_edges=${edges.size} pc_abandoned=${edges.count { it.removed }} pc_events=$used pc_lost=$lost pc_errors=$errors pc_other_thread=${foreign.get()}" +
            " pc_unflushed=${visits.sum()} pc_fixed_bytes=${times.size * 12L}")
        edges.sortBy { it.enter }
    }
    // One independent detail line; all times relative to the app frame, in us. A negative
    // value is an earlier-frame observation. Missing fields never imply a zero-latency write.
    fun frame(index: Int, from: Long, input: Long, end: Long, winnerAt: (Long) -> Int,
        emit: (String) -> Unit) {
        val line = StringBuilder("pc_i=$index")
        val counts = IntArray(256)
        var i = times.binarySearch(from, 0, used).let { if (it < 0) it.inv() else it }
        while (i > 0 && times[i - 1] >= from) i--
        while (i < used && times[i] < end) {
            val value = kinds[i]; val code = value and 255
            counts[code] += value ushr 8
            if (times[i] < input && code >= WRITE) counts[BEFORE] += value ushr 8
            i++
        }
        for (k in counts.indices) if (counts[k] > 0) line.append(" c$k=${counts[k]}")
        var l = 0; var r = edges.size
        while (l < r) { val mid = (l + r) ushr 1; if (edges[mid].enter < from) l = mid + 1 else r = mid }
        var first: Edge? = null; var started = 0; var ran = 0; var cold = 0; var prior = 0
        var written = 0; var applied = 0; var multi = 0; var pre = 0
        val groups = linkedMapOf<Int, Int>()
        val uiEdges = ArrayList<Edge>()
        while (l < edges.size && edges[l].enter < end) {
            val e = edges[l++]
            started++
            if (e.enter < input) pre++
            if (e.body == 0L || e.end < e.body) continue
            ran++
            if (e.enter >= input && e.body < end && e.end > e.body) uiEdges.add(e)
            if (e.more > 0) multi++
            if (e.read != 0L) prior++ else cold++
            if (e.write != 0L) written++
            if (e.apply != 0L) applied++
            val code = e.source * 100 + e.group
            groups[code] = (groups[code] ?: 0) + 1
            val onset = first
            if (onset == null || firstTime(e) < firstTime(onset)) first = e
        }
        line.append(" ce=$started cr=$ran cb=$pre cc=$cold cp=$prior cw=$written ca=$applied cm=$multi")
        for ((k, n) in groups) line.append(" g$k=$n")
        first?.let { e ->
            line.append(" cf=${e.source} cg=${e.group} cx=${e.more}")
            fun point(k: String, v: Long) { if (v != 0L) line.append(" $k=${(v - from) / 1000}") }
            point("fr", e.read); point("fw", e.write); point("fa", e.apply); point("fi", e.invalid)
            point("fe", e.enter); point("fb", e.body); point("fz", e.end)
        }
        appendPath(line, uiEdges, input, end, winnerAt)
        emit(if (line.length <= 3400) line.toString() else "pc_i=$index pc_overflow=1")
    }
    // All sorting, joins and formatting are after drain. Keep the previous pc_i fields
    // untouched: they include pre-input, whereas these entries must start in this UI slice.
    private fun appendPath(out: StringBuilder, items: ArrayList<Edge>, input: Long, end: Long,
        winnerAt: (Long) -> Int) {
        val path = ReplayPathCoverage(input, end)
        items.sortWith(compareBy<Edge> { it.body }.thenByDescending { it.end })
        var named: Edge? = null
        var largest: Edge? = null
        var tags = 0L
        var competing = 0L
        fun length(e: Edge?) = if (e == null) 0L else minOf(e.end, end) - e.body
        for (e in items) {
            path.add(e.source, e.body, e.end)
            tags = tags or (1L shl e.source)
            competing = competing or e.others
            if (length(e) > length(largest)) largest = e
            if (e.source != Source.UNKNOWN.ordinal && e.source != Source.DIRECT.ordinal &&
                e.source != Source.DERIVED.ordinal && e.source != Source.MUTABLE.ordinal &&
                length(e) > length(named)) named = e
        }
        out.append(" jn=${items.size} jx=${path.nested} jt=${path.total} jm=$tags jo=$competing")
        for (s in path.occupied.indices) if (path.occupied[s] > 0L) out.append(" j$s=${path.occupied[s]}")
        // The winning site at invalidation is temporal context, not necessarily the writer.
        fun witness(k: String, e: Edge) {
            out.append(" ${k}s=${e.source} ${k}g=${e.group} ${k}h=${winnerAt(e.invalid)} ${k}m=${e.others}")
            out.append(" ${k}i=${e.invalid - input} ${k}e=${e.enter - input} ${k}b=${e.body - input} ${k}z=${minOf(end, e.end) - input}")
            if (e.read != 0L) out.append(" ${k}r=${e.read - input}")
            if (e.write != 0L) out.append(" ${k}w=${e.write - input}")
            if (e.apply != 0L) out.append(" ${k}a=${e.apply - input}")
        }
        largest?.let { witness("jl", it) }
        named?.let { witness("jk", it) }
    }
    private fun firstTime(e: Edge) = if (e.write != 0L) e.write else if (e.apply != 0L) e.apply else e.invalid
    private companion object {
        const val ENTER = 32
        const val WRITE = 64
        const val APPLY = 96
        const val INVALID = 128
        const val BEFORE = 200
    }
}
