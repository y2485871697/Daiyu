package app.daiyu.android.storage

import app.daiyu.android.domain.Message
import app.daiyu.android.domain.RunStatus
import app.daiyu.android.domain.runtime.RunCheckpoint
import java.lang.ref.WeakReference
import org.json.JSONArray
import org.json.JSONObject

/** A byte range in the owning Packed checkpoint, not another copy of its history.
 * Each projected row is validated independently. Never use for physical arrays, where
 * identities, owners and limits must also be verified across row boundaries. */
internal class ProjectedHistoryPrefix private constructor(
    private val rows: Array<Witness>, val charge: Int, val start: Int, val length: Int,
) {
    // A val of type List need not be immutable. Remember the immutable row AND each
    // immutable leaf by identity. Neither a list reference nor a digest proves this.
    private class Witness(row: Message, snapshot: Message) {
        private val owner = WeakReference(row)
        private val blocks = Array(snapshot.blocks.size) { WeakReference(snapshot.blocks[it]) }
        private val protocol = Array(snapshot.protocolItems.size) { WeakReference(snapshot.protocolItems[it]) }
        private val reasons = Array(snapshot.reportedReasoning.size) { WeakReference(snapshot.reportedReasoning[it]) }
        private fun <T : Any> same(old: Array<WeakReference<T>>, now: List<T>): Boolean {
            if (old.size != now.size) return false
            for (i in old.indices) if ((old[i].get() ?: return false) !== now[i]) return false
            return true
        }
        fun matches(row: Message) = owner.get() === row && row.historySegments.isEmpty() &&
            same(blocks, row.blocks) && same(protocol, row.protocolItems) && same(reasons, row.reportedReasoning)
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
            result = ProjectedHistoryPrefix(checkNotNull(witnesses), cost, begin, at - begin)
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
                    val add = 256 + 64 * leaves.toInt()
                    if (cost + add > 128 * 1024) break
                    val stable = row.copy(blocks = row.blocks.toList(), protocolItems = row.protocolItems.toList(),
                        reportedReasoning = row.reportedReasoning.toList(), historySegments = emptyList())
                    val item = encode(stable)
                    out.put(item)
                    if (!eligible(item, 2)) break
                    proof.add(Witness(row, stable))
                    cost += add
                }
                if (proof.isNotEmpty()) witnesses = proof.toTypedArray()
            }
            for (i in out.length() until history.size) out.put(encode(history[i]))
        }
    }

    private fun matches(history: List<Message>) = rows.size <= history.size &&
        rows.indices.all { rows[it].matches(history[it]) }

    companion object {
        fun plan(input: RunCheckpoint, prior: ProjectedHistoryPrefix?, previous: () -> ByteArray): Plan? {
            if (input.context == null || input.message.status != RunStatus.RUNNING || input.history.size < 8) return null
            if (prior != null && prior.matches(input.history)) {
                val raw = previous()
                if (prior.start >= 0 && prior.length > 0 && prior.start <= raw.size - prior.length)
                    return Plan(input, prior, raw)
            }
            return Plan(input, null, null)
        }
    }
}
