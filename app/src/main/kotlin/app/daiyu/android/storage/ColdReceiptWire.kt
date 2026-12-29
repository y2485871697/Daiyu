package app.daiyu.android.storage

import app.daiyu.android.diagnostics.HeapSite
import app.daiyu.android.diagnostics.heapSite
import app.daiyu.android.domain.context.ContextRevision
import java.lang.ref.WeakReference

/** A leaf, not a parsed receipt. A call ID can only nominate a result from the
 * same physical row. Keep the exact prefix; prove EVERY remaining code unit
 * using the same emitter as reconstruction. Never capture the row or its map. */
internal class ColdReceiptWire private constructor(
    private val prefix: String, private val result: String?, private val cold: ColdText?, raw: String,
) : ContextRevision.PagedText(raw) {
    override fun emitRevision(sink: ContextRevision.PageSink) {
        SendHistoryRead.checkInterrupted()
        for (c in prefix) sink.put(c)
        if (cold == null) emit(checkNotNull(result)) { sink.put(it) }
        else {
            cold.visitUnits(sink.scratch(cold.pageCapacity), comparing = false) { c ->
                emitUnit(c) { sink.put(it) }
            }
            sink.put('"'); sink.put('}')
        }
        app.daiyu.android.diagnostics.RuntimeDiagnostics.checkpointPressure?.sendWindow?.revisionPages(units)
    }

    internal val units = raw.length
    private var recent = WeakReference(raw)
    @Synchronized override fun invoke(): String = recent.get() ?: rebuild().also { recent = WeakReference(it) }

    internal fun rebuild(): String = heapSite(HeapSite.WORK_COLD_WIRE, units * 2) {
        buildString(units) {
            app.daiyu.android.diagnostics.RuntimeDiagnostics.checkpointPressure?.sendWindow?.restoration(units, wire = true)
            append(prefix)
            emit(result ?: checkNotNull(cold).invoke()) { append(it) }
            check(length == units)
        }
    }

    internal fun matches(raw: String, buffer: ByteArray): Boolean {
        if (raw.length != units || !raw.startsWith(prefix) || !raw.endsWith("\"}")) return false
        var at = prefix.length
        if (cold == null) {
            emit(checkNotNull(result)) { if (at >= units || raw[at++] != it) return false }
            return at == units
        }
        cold.visitUnits(buffer) { unit ->
            emitUnit(unit) { if (at >= units - 2 || raw[at++] != it) return false }
        }
        return at == units - 2
    }

    companion object {
        internal const val MIN = 2048
        private const val START = "{\"type\":\"function_call_output\",\"call_id\":\""
        private const val FIELD = "\",\"output\":\""
        private const val HEX = "0123456789abcdef"

        /** Noncanonical output, different field order or escaping? Keep the independent leaf. */
        fun match(raw: String, candidates: Map<String, String>, pack: (String) -> ColdText?): ColdReceiptWire? {
            if (candidates.isEmpty() || raw.length < MIN || !raw.startsWith(START) || !raw.endsWith("\"}")) return null
            val end = raw.indexOf('"', START.length)
            if (end !in (START.length + 1)..(START.length + 200) || !raw.startsWith(FIELD, end)) return null
            val text = candidates[raw.substring(START.length, end)] ?: return null
            val start = end + FIELD.length
            if (text.length < MIN || text.length > raw.length - start - 2) return null
            var at = start
            emit(text) { if (at >= raw.length || raw[at++] != it) return null }
            if (at != raw.length) return null
            val cold = pack(text)
            return ColdReceiptWire(raw.substring(0, start), if (cold == null) text else null, cold, raw)
        }

        private inline fun emit(body: String, put: (Char) -> Unit) {
            for (i in body.indices) emitUnit(body[i], put)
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
