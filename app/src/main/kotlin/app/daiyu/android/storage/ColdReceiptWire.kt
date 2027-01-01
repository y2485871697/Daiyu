package app.daiyu.android.storage

import app.daiyu.android.diagnostics.HeapSite
import app.daiyu.android.diagnostics.heapSite
import app.daiyu.android.domain.context.ContextRevision
import app.daiyu.android.memory.Dmr
import app.daiyu.android.memory.DmrArea
import java.lang.ref.WeakReference

/** A leaf, not a parsed receipt. A call ID can only nominate a result from the
 * same physical row. Keep the exact prefix; prove EVERY remaining code unit
 * using the same emitter as reconstruction. Never capture the row or its map. */
internal class ColdReceiptWire private constructor(
    private val prefix: String, private val result: String?, private val cold: ColdText?,
    private val narrow: Boolean, raw: String,
) : ContextRevision.PagedText(raw) {
    internal val units = raw.length
    internal val fieldBytes = MessageHistoryCodec.longFieldBytes(raw)
    internal val pageCapacity get() = cold?.pageCapacity ?: 0
    private var recent = WeakReference(raw)
    @Synchronized override fun invoke(): String = recent.get() ?: rebuild().also { recent = WeakReference(it) }

    private inline fun visit(buffer: ByteArray?, comparing: Boolean, put: (Char) -> Unit) {
        SendHistoryRead.checkInterrupted()
        for (c in prefix) put(c)
        if (cold == null) emit(checkNotNull(result), SendHistoryRead::checkInterrupted, put)
        else {
            cold.visitUnits(checkNotNull(buffer), comparing) { c -> emitUnit(c, put) }
            put('"'); put('}')
        }
    }

    override fun emitRevision(sink: ContextRevision.PageSink) {
        visit(cold?.let { sink.scratch(it.pageCapacity) }, false) { sink.put(it) }
        app.daiyu.android.diagnostics.RuntimeDiagnostics.checkpointPressure?.sendWindow?.revisionPages(units)
    }

    // Never call cold.invoke(): only the destination and one restored page
    // are live here, even for mixed scripts and densely escaped controls.
    internal fun rebuild(): String {
        SendHistoryRead.checkInterrupted()
        val bytes = if (narrow) units.toLong() else 2L * units
        val owner = Dmr.owner()
        return Dmr.track(DmrArea.RECEIPT, bytes + pageCapacity, owner).use {
            heapSite(HeapSite.WORK_COLD_WIRE, bytes.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()) {
                app.daiyu.android.diagnostics.RuntimeDiagnostics.checkpointPressure?.sendWindow?.restoration(units, wire = true)
                val output = DmrHistoryOutput(units, narrow)
                val slab = cold?.let { ByteArray(it.pageCapacity) }
                try { visit(slab, false) { output.put(it) } } finally { slab?.fill(0) }
                SendHistoryRead.checkInterrupted()
                output.string().also {
                    Dmr.observe(DmrArea.RECEIPT, bytes, owner)
                    SendHistoryRead.checkInterrupted()
                }
            }
        }
    }

    internal fun matches(raw: String, buffer: ByteArray): Boolean {
        if (raw.length != units) return false
        var at = 0
        visit(buffer, true) { if (at >= units || raw[at++] != it) return false }
        return at == units
    }

    /** During SQL decode the previous long token is often the actual tool
     * result. Borrow only complete checked runs of its *escaped spelling*.
     * This is not a receipt predicate. A mismatch, even in the middle of
     * an escape, leaves the entire current run with the normal collector. */
    internal class CheckedPrefix(private val head: String, private val body: String) {
        private val escape = CharArray(6)
        private var at = 0
        private var end = 0
        private var from = 0
        private var checked = 0
        var narrow = head.all { it.code <= 255 }
            private set

        fun accept(run: CharArray, count: Int): Boolean {
            var i = if (checked == 0) head.length else 0
            while (i < count) {
                if (at == end) {
                    if (from == body.length) return false
                    val c = body[from++]
                    at = 0
                    end = 0
                    emitUnit(c) { escape[end++] = it }
                }
                val actual = run[i++]
                if (escape[at++] != actual) return false
                if (actual.code > 255) narrow = false
            }
            checked += count
            return true
        }

        fun copyTo(output: DmrHistoryOutput, active: () -> Unit) {
            for (c in head) output.put(c)
            var left = checked - head.length
            for (i in body.indices) {
                if (left == 0) break
                if (i % 8192 == 0) active()
                emitUnit(body[i]) {
                    // The last accepted run may end inside this escape.
                    if (left > 0) { output.put(it); left-- }
                }
            }
            check(left == 0)
        }
    }

    companion object {
        internal const val MIN = 2048
        private const val START = "{\"type\":\"function_call_output\",\"call_id\":\""
        private const val CHAT = "{\"role\":\"tool\",\"tool_call_id\":\""
        private const val HEX = "0123456789abcdef"

        private fun bodyStart(raw: String): Int {
            val head = when {
                raw.startsWith(START) -> START
                raw.startsWith(CHAT) -> CHAT
                else -> return -1
            }
            val field = if (head == START) "\",\"output\":\"" else "\",\"content\":\""
            var end = head.length
            while (end < raw.length && end - head.length <= 200 && raw[end] != '"') end++
            if (end - head.length !in 1..200 || !raw.startsWith(field, end)) return -1
            return end + field.length
        }

        internal fun checkedPrefix(run: CharArray, count: Int, result: String): CheckedPrefix? {
            if (count < 512 || run[0] != '{') return null
            val header = String(run, 0, 512)
            val start = bodyStart(header)
            if (start < 0) return null
            return CheckedPrefix(header.substring(0, start), result).takeIf { it.accept(run, count) }
        }

        /** Try only the two known envelopes. Noncanonical escaping (including
         * a bare slash) or a different field order stays independent. */
        fun match(raw: String, candidates: Map<String, String>, pack: (String) -> ColdText?): ColdReceiptWire? =
            match(raw, candidates, SendHistoryRead::checkInterrupted, pack)

        fun match(raw: String, candidates: Map<String, String>, active: () -> Unit,
            pack: (String) -> ColdText?): ColdReceiptWire? {
            if (candidates.isEmpty() || raw.length < MIN || !raw.endsWith("\"}")) return null
            val start = bodyStart(raw)
            if (start < 0) return null
            val head = if (raw.startsWith(START)) START else CHAT
            val end = raw.indexOf('"', head.length)
            val text = candidates[raw.substring(head.length, end)] ?: return null
            if (text.length < MIN || text.length > raw.length - start - 2) return null
            val prefix = raw.substring(0, start)
            var narrow = prefix.all { it.code <= 255 }
            var at = start
            emit(text, active) {
                if (at >= raw.length || raw[at++] != it) return null
                if (it.code > 255) narrow = false
            }
            if (at != raw.length) return null
            val cold = pack(text)
            return ColdReceiptWire(prefix, if (cold == null) text else null, cold, narrow, raw)
        }

        private inline fun emit(body: String, active: () -> Unit, put: (Char) -> Unit) {
            for (i in body.indices) {
                if (i % 8192 == 0) active()
                emitUnit(body[i], put)
            }
            put('"'); put('}')
        }

        private inline fun emitUnit(c: Char, put: (Char) -> Unit) {
            if (c == '"' || c == '\\' || c == '/') put('\\')
            if (c >= ' ') put(c) else {
                put('\\')
                when (c) {
                    '\b' -> put('b')
                    '\t' -> put('t')
                    '\n' -> put('n')
                    '\u000c' -> put('f')
                    '\r' -> put('r')
                    else -> {
                        put('u'); put('0'); put('0')
                        put(HEX[c.code ushr 4]); put(HEX[c.code and 15])
                    }
                }
            }
        }
    }
}
