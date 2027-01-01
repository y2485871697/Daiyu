package app.daiyu.android.storage

import app.daiyu.android.diagnostics.HeapSite
import app.daiyu.android.diagnostics.heapSite
import app.daiyu.android.memory.Dmr
import app.daiyu.android.memory.DmrArea
import app.daiyu.android.memory.DmrLease
import java.io.Closeable

/** Private to one token, strictly decoded SQL column or SSE frame. No geometric
 * growth, UTF-8 round trip or assumption that a page ends on a code point.
 * Only spill completed runs. A checked hint prefix is a range, not a copy.
 * The input and the final short run are borrowed from the caller. */
internal class DmrHistoryText(
    private val area: DmrArea,
    private val owner: Long,
    private val active: () -> Unit,
) : Closeable {
    private var wire: ColdReceiptWire.CheckedPrefix? = null
    private var prefix: String? = null
    private var prefixUnits = 0
    private val runs = ArrayList<Any>() // ByteArray (Latin-1 units) or CharArray
    private var narrow = true
    private var units = 0
    private var bytes = 0L
    private var held: DmrLease? = null

    fun borrow(value: String, count: Int) {
        check(units == 0 && count in 0..value.length)
        if (count == 0) return
        prefix = value
        prefixUnits = count
        units = count
        // A late miss must not allocate or retain another prefix. Scan only
        // on a miss, never on the normal, completely shared path.
        for (i in 0 until count) {
            if (i % 8192 == 0) active()
            if (value[i].code > 255) { narrow = false; break }
        }
    }

    private fun fits(input: CharArray, start: Int, end: Int): Boolean {
        for (i in start until end) if (input[i].code > 255) return false
        return true
    }

    fun append(input: CharArray, start: Int, end: Int, possibleBody: String? = null) {
        require(start in 0..end && end <= input.size)
        val n = end - start
        if (n == 0) return
        active()
        require(n <= Int.MAX_VALUE - units)
        if (start == 0 && prefix == null && runs.isEmpty()) {
            val prior = wire
            val accepted = if (prior != null) prior.takeIf { it.accept(input, n) }
                else possibleBody?.let { ColdReceiptWire.checkedPrefix(input, n, it) }
            if (accepted != null) {
                wire = accepted
                narrow = accepted.narrow
                units += n
                return
            }
        }
        units += n
        val small = fits(input, start, end)
        if (!small) narrow = false
        // Repeated slabs of padding or identical output are common. Never
        // nominate a run by a digest or copy the unused tail of an input slab.
        val prior = runs.lastOrNull()
        if (small && prior is ByteArray && prior.size == n &&
            prior.indices.all { prior[it] == input[start + it].code.toByte() }) {
            runs.add(prior)
            return
        }
        if (!small && prior is CharArray && start == 0 && n == input.size && prior.contentEquals(input)) {
            runs.add(prior)
            return
        }
        bytes += if (small) n.toLong() else 2L * n
        val lease = held
        if (lease == null) held = Dmr.track(area, bytes, owner) else lease.resize(bytes)
        if (small) runs.add(ByteArray(n) { input[start + it].code.toByte() })
        else runs.add(input.copyOfRange(start, end))
    }

    /** At most one exact contiguous work array. Release the staging pages
     * before constructing the required immutable JVM String. */
    fun finish(tail: CharArray, count: Int): String {
        active()
        require(count in 0..tail.size && count <= Int.MAX_VALUE - units)
        if (units == 0) return String(tail, 0, count).also { active() }
        val size = units + count
        val small = narrow && fits(tail, 0, count)
        val site = when (area) {
            DmrArea.SQL -> HeapSite.WORK_SQL_STRING
            DmrArea.STREAM -> null // Not a history allocation; the stream owner records it below.
            else -> HeapSite.WORK_HISTORY_STRING
        }
        val work = if (small) size.toLong() else 2L * size
        return Dmr.track(area, work, owner).use {
            val output = DmrHistoryOutput(size, small)
            wire?.copyTo(output, active)
            prefix?.let { text ->
                for (i in 0 until prefixUnits) {
                    if (i % 8192 == 0) active()
                    output.put(text[i])
                }
            }
            for (run in runs) {
                active()
                when (run) {
                    is ByteArray -> output.append(run)
                    is CharArray -> output.append(run, run.size)
                    else -> error("Invalid history run")
                }
            }
            output.append(tail, count)
            releaseRuns()
            active()
            val text = if (site == null) output.string() else
                heapSite(site, work.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()) { output.string() }
            text.also {
                Dmr.observe(area, work, owner)
                active()
            }
        }
    }

    private fun releaseRuns() {
        prefix = null
        wire = null
        runs.clear()
        held?.close()
        held = null
    }

    override fun close() = releaseRuns()
}

/** Exact-size destination shared by the SQL/token join and the escaping
 * emitter. Strings never alias either array, even on pre-compact-string VMs. */
internal class DmrHistoryOutput(private val size: Int, narrow: Boolean) {
    private val bytes = if (narrow) ByteArray(size) else null
    private val chars = if (!narrow) CharArray(size) else null
    private var at = 0

    fun put(c: Char) {
        if (bytes != null) {
            check(c.code <= 255)
            bytes[at++] = c.code.toByte()
        } else checkNotNull(chars)[at++] = c
    }

    fun append(run: ByteArray) {
        if (bytes != null) {
            run.copyInto(bytes, at)
            at += run.size
        } else {
            val out = checkNotNull(chars)
            for (b in run) out[at++] = (b.toInt() and 255).toChar()
        }
    }

    fun append(run: CharArray, count: Int) {
        if (chars != null) {
            run.copyInto(chars, at, 0, count)
            at += count
        } else for (i in 0 until count) put(run[i])
    }

    fun string(): String {
        check(at == size)
        return if (bytes != null) String(bytes, Charsets.ISO_8859_1) else String(checkNotNull(chars))
    }
}
