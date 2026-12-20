package app.daiyu.android.storage

import app.daiyu.android.context.SharedReceiptProtocol
import app.daiyu.android.domain.Message
import app.daiyu.android.domain.MessageHistory
import app.daiyu.android.domain.MessageHistorySegment
import app.daiyu.android.domain.RunStatus
import app.daiyu.android.domain.runtime.RunCheckpoint
import java.lang.ref.WeakReference
import org.json.JSONArray
import org.json.JSONObject

/** A byte range in the owning Packed checkpoint, not another copy of its history.
 * A projected prefix can change its tail. Physical arrays are all-or-nothing:
 * their cross-row identity and supplement checks are never separable. */
internal class ProjectedHistoryPrefix private constructor(
    private val physical: Boolean, private val rows: Array<Witness>, val charge: Int, val start: Int, val length: Int,
) {
    // Plan reuses the witness array only after matching the old history
    // again at encode time and emitting the prior byte range in full.
    fun emittedFrom(prior: ProjectedHistoryPrefix?): Boolean = prior != null &&
        rows === prior.rows && physical == prior.physical && length == prior.length

    // A val of type List need not be immutable. Remember the immutable row AND each
    // immutable leaf by identity. Neither a list reference nor a digest proves this.
    // One weak vector, not three wrappers plus three arrays per row. Keep
    // both boundaries: moving a leaf between fields is never a match.
    private class Leaves(blocks: List<Any>, protocol: List<Any>, reasons: List<Any>) {
        // A final ColdHistoryList owns its immutable contents, but each get()
        // can create a fresh block. Witness the actual sealed list once instead
        // of its transient decoded objects. No other List has this privilege.
        private fun slots(items: List<Any>) = if (items is ColdHistoryList<*>) 1 else items.size
        private fun token(items: List<Any>, index: Int): Any =
            if (items is ColdHistoryList<*>) items else items[index]
        private val first = slots(blocks)
        private val second = first + slots(protocol)
        private val old = Array(second + slots(reasons)) { i ->
            WeakReference(when {
                i < first -> token(blocks, i)
                i < second -> token(protocol, i - first)
                else -> token(reasons, i - second)
            })
        }
        val charge: Int get() = 64 * old.size
        private fun same(items: List<Any>, start: Int, end: Int): Boolean {
            if (items is ColdHistoryList<*>) return end - start == 1 && old[start].get() === items
            if (items.size != end - start) return false
            for (i in start until end) if ((old[i].get() ?: return false) !== items[i - start]) return false
            return true
        }
        fun matches(blocks: List<Any>, protocol: List<Any>, reasons: List<Any>): Boolean =
            same(blocks, 0, first) && same(protocol, first, second) && same(reasons, second, old.size)
    }
    private class Segment(row: MessageHistorySegment, stable: MessageHistorySegment, parent: Leaves) {
        private val owner = WeakReference(row)
        // Only share immutable proof storage, never a verdict. The two source
        // lists can mutate independently even if they started with identical leaves.
        private val leaves = if (parent.matches(stable.blocks, stable.protocolItems, stable.reportedReasoning))
            parent else Leaves(stable.blocks, stable.protocolItems, stable.reportedReasoning)
        fun charge(parent: Leaves) = if (leaves === parent) 128 else 256 + leaves.charge
        fun matches(row: MessageHistorySegment) = owner.get() === row &&
            leaves.matches(row.blocks, row.protocolItems, row.reportedReasoning)
    }
    private class Witness(row: Message, private val leaves: Leaves, private val segments: Array<Segment>,
        val charge: Int) {
        private val owner = WeakReference(row)
        fun matches(row: Message) = owner.get() === row &&
            leaves.matches(row.blocks, row.protocolItems, row.reportedReasoning) &&
            segments.size == row.historySegments.size && segments.indices.all { segments[it].matches(row.historySegments[it]) }
    }

    /** Single encode only. The previous byte array is the lease's restored SQL witness.
     * A new range is publishable only with the actual output of this encode. */
    internal class Plan(private val input: RunCheckpoint, private val old: ProjectedHistoryPrefix?,
        private val source: ByteArray?) {
        private var witnesses: Array<Witness>? = null
        private var cost = 0
        private var array: JSONArray? = null
        private var begin = -1
        var result: ProjectedHistoryPrefix? = null
            private set
        var reused = source != null
            private set
        fun countFor(value: JSONArray): Int = if (array === value) witnesses?.size ?: 0 else 0
        fun skipped(value: JSONArray) = if (reused) countFor(value) else 0
        fun sourceLength() = checkNotNull(old).length
        fun emit(slab: Int, append: (ByteArray, Int, Int) -> Unit) {
            val prior = checkNotNull(old)
            val raw = checkNotNull(source)
            var pos = prior.start
            val end = pos + prior.length
            while (pos < end) {
                val n = minOf(slab, end - pos)
                append(raw, pos, n)
                pos += n
            }
        }
        fun start(at: Int) { begin = at }
        fun finish(at: Int) {
            check(begin >= 0 && at > begin)
            if (reused) check(at - begin == checkNotNull(old).length)
            result = ProjectedHistoryPrefix(!input.usesProjectedHistory, checkNotNull(witnesses), cost, begin, at - begin)
        }
        // Only cold candidates are inspected. Long strings can affect the global pool
        // and its reference paths, even if this particular revision has no duplicates.
        private fun eligible(value: Any?, depth: Int): Boolean {
            if (depth > 64) return false
            when (value) {
                is String -> return value.length < CheckpointStringPool.MIN_CHARS
                is JSONArray -> for (i in 0 until value.length()) if (!eligible(value.opt(i), depth + 1)) return false
                is JSONObject -> {
                    val keys = value.keys()
                    while (keys.hasNext()) if (!eligible(value.opt(keys.next()), depth + 1)) return false
                }
            }
            return true
        }
        // Only unprojected histories have a complete physical array. Cache only
        // the exact validated array, not a prefix. Any new row, reordered supplement,
        // nested mutation, changing elapsed time or pool-eligible string disqualifies it.
        fun physicalArray(checkpoint: RunCheckpoint, encode: (List<Message>) -> JSONArray): JSONArray {
            check(checkpoint === input && !checkpoint.usesProjectedHistory && array == null)
            val history = input.history
            if (reused && old != null && old.matches(history)) {
                MessageHistory.validate(history)
                witnesses = old.rows
                cost = old.charge
                return JSONArray().also { out ->
                    repeat(history.size) { out.put(JSONObject.NULL) }
                    array = out
                }
            }
            reused = false
            if (history.size > 256) return encode(history)
            cost = 256
            fun reserve(n: Long): Boolean {
                if (n > 1024) return false
                cost += 384 + 64 * n.toInt()
                return cost <= 256 * 1024
            }
            for (row in history) {
                if (row.protocolItems is SharedReceiptProtocol || row.blocks is SharedReceiptProtocol.ToolList ||
                    !reserve(row.blocks.size.toLong() + row.protocolItems.size + row.reportedReasoning.size) ||
                    row.reportedReasoning.any { it.activeSinceNanos != null }) return encode(history)
                for (segment in row.historySegments) {
                    if (segment.protocolItems is SharedReceiptProtocol || segment.blocks is SharedReceiptProtocol.ToolList ||
                        !reserve(segment.blocks.size.toLong() + segment.protocolItems.size + segment.reportedReasoning.size) ||
                        segment.reportedReasoning.any { it.activeSinceNanos != null }) return encode(history)
                }
            }
            // Bind witnesses to exactly the leaf references presented to the archive
            // codec. Scalar fields come from the original immutable row/segment.
            val proof = ArrayList<Witness>(history.size)
            val stable = history.map { row ->
                // The physical preflight already checked every segment and the total.
                capture(row, proof, cost) { true } ?: return encode(history)
            }
            val out = encode(stable)
            if (out.length() == history.size && eligible(out, 1)) {
                array = out
                keep(proof)
            }
            return out
        }
        // Preserve the original cold admission ceiling. Account only the
        // retained layout, using the exact snapshots that went to encode.
        private fun keep(proof: List<Witness>) {
            val retained = 256L + proof.sumOf { it.charge.toLong() }
            if (retained <= cost) {
                witnesses = proof.toTypedArray()
                cost = retained.toInt()
            }
        }
        fun populate(checkpoint: RunCheckpoint, out: JSONArray, encode: (Message) -> JSONObject) {
            check(checkpoint === input && array == null)
            array = out
            val history = input.history
            // A mutable collection may have changed between selection and serialization.
            if (reused && (old == null || !old.matches(history))) reused = false
            if (reused) {
                val prior = checkNotNull(old)
                witnesses = prior.rows
                cost = prior.charge
                // Keep absolute array indices intact for any pooled tail strings.
                repeat(prior.rows.size) { out.put(JSONObject.NULL) }
            } else {
                val proof = ArrayList<Witness>()
                cost = 256
                for (row in history) {
                    if (row.id == input.message.id || row.historySegments.isNotEmpty() || proof.size == 256) break
                    val leaves = row.blocks.size.toLong() + row.protocolItems.size + row.reportedReasoning.size
                    if (leaves > 1024 || row.reportedReasoning.any { it.activeSinceNanos != null }) break
                    val add = 384 + 64 * leaves.toInt()
                    if (cost + add > 128 * 1024) break
                    val stable = snapshot(row, emptyList())
                    val item = encode(stable)
                    out.put(item)
                    if (!eligible(item, 2)) break
                    val leavesProof = Leaves(stable.blocks, stable.protocolItems, stable.reportedReasoning)
                    proof.add(Witness(row, leavesProof, noSegments, 256 + leavesProof.charge))
                    cost += add
                }
                if (proof.isNotEmpty()) keep(proof)
            }
            for (i in out.length() until history.size) out.put(encode(history[i]))
        }
    }

    internal fun matchesEntire(history: List<Message>) = rows.size == history.size && matches(history)

    private fun matches(history: List<Message>) = (if (physical) rows.size == history.size else rows.size <= history.size) &&
        rows.indices.all { rows[it].matches(history[it]) }

    companion object {
        private fun <T> stableLeaves(values: List<T>): List<T> =
            if (values is ColdHistoryList<*>) values else values.toList()

        private val noSegments = emptyArray<Segment>()

        private fun snapshot(row: Message, segments: List<MessageHistorySegment>) = row.copy(
            blocks = stableLeaves(row.blocks), protocolItems = stableLeaves(row.protocolItems),
            reportedReasoning = stableLeaves(row.reportedReasoning), historySegments = segments)

        // Freeze each original segment and witness its actual snapshot together. Never
        // materialize a second list of originals or a whole over-budget row of weak refs.
        private inline fun capture(row: Message, proof: MutableList<Witness>, available: Int,
            eligible: (MessageHistorySegment) -> Boolean): Message? {
            val count = row.historySegments.size
            if (available < 256 || count > (available - 256) / 128) return null
            val parts = if (count == 0) null else ArrayList<MessageHistorySegment>(count)
            val stable = snapshot(row, parts.orEmpty())
            val leaves = Leaves(stable.blocks, stable.protocolItems, stable.reportedReasoning)
            // Fixed allowance covers owner, weak ref, vector and segment array headers.
            var charge = 256 + leaves.charge
            if (charge > available) return null
            val segments = if (parts == null) noSegments else {
                val originals = row.historySegments.iterator()
                val result = Array(count) {
                    val original = originals.next()
                    if (!eligible(original)) return null
                    val part = original.copy(blocks = stableLeaves(original.blocks),
                        protocolItems = stableLeaves(original.protocolItems),
                        reportedReasoning = stableLeaves(original.reportedReasoning))
                    val segment = Segment(original, part, leaves)
                    charge += segment.charge(leaves)
                    if (charge > available) return null
                    parts.add(part)
                    segment
                }
                check(!originals.hasNext())
                result
            }
            proof.add(Witness(row, leaves, segments, charge))
            return stable
        }

        // Snapshot before encoding: never treat a collection reference as immutable.
        fun freezeEntire(rows: List<Message>): Pair<List<Message>, ProjectedHistoryPrefix>? {
            if (rows.size > 512) return null
            val proof = ArrayList<Witness>(rows.size)
            var charge = 256
            fun eligible(blocks: List<*>, protocol: List<*>, reasons: Int): Boolean =
                blocks !is SharedReceiptProtocol.ToolList && protocol !is SharedReceiptProtocol &&
                    blocks.size.toLong() + protocol.size + reasons <= 2048
            val stable = rows.map { row ->
                if (!eligible(row.blocks, row.protocolItems, row.reportedReasoning.size) ||
                    row.reportedReasoning.any { it.activeSinceNanos != null } || row.historySegments.size > 1024) return null
                val snapshot = capture(row, proof, 192 * 1024 - charge) { part ->
                    eligible(part.blocks, part.protocolItems, part.reportedReasoning.size) &&
                        part.reportedReasoning.none { it.activeSinceNanos != null }
                } ?: return null
                charge += proof.last().charge
                snapshot
            }
            return stable to ProjectedHistoryPrefix(true, proof.toTypedArray(), charge, 0, 0)
        }

        fun plan(input: RunCheckpoint, prior: ProjectedHistoryPrefix?, previous: () -> ByteArray): Plan? {
            if (input.message.status != RunStatus.RUNNING || input.history.size < 8) return null
            if (prior != null && prior.physical == (!input.usesProjectedHistory) && prior.matches(input.history)) {
                val raw = previous()
                if (prior.start >= 0 && prior.length > 0 && prior.start <= raw.size - prior.length)
                    return Plan(input, prior, raw)
            }
            return Plan(input, null, null)
        }
    }
}
