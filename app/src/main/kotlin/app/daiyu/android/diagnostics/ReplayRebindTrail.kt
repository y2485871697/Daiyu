package app.daiyu.android.diagnostics

import app.daiyu.android.diagnostics.ReplayFrameProbe.Work
import java.lang.ref.WeakReference

/** One private replay, UI writer only. Compare the renderers actually selected by
 * ChatPageVisit, not the last two creations: a covered host can ignore the latter.
 * No payload reads, equals/hashCode, observer registration or identifiers on the wire.
 * A publish is an attempt, not proof of snapshot commit, placement or a drawn frame. */
internal class ReplayRebindTrail(private val ui: Thread, capacity: Int = 2048) {
    /** Additional remember inputs and two context witnesses. A null slot is an
     * observed null. A cleared non-null reference is NOT a null observation. */
    class Inputs(pageState: Any, actions: Any, media: Any?, loader: Any?, assistant: Any?,
        entrance: Any?, gallery: Any, pendingGalleries: Any, request: Any,
        private val draft: Boolean, private val generation: Long, private val live: Boolean,
    ) {
        private fun ref(value: Any?) = value?.let { WeakReference(it) }
        private val refs = arrayOf(ref(pageState), ref(actions), ref(media), ref(loader), ref(assistant),
            ref(entrance), ref(gallery), ref(pendingGalleries), ref(request))

        fun compare(next: Inputs): Int {
            var result = 0
            for (i in refs.indices) result = result or reference(i, refs[i], next.refs[i])
            return result or observed(11, draft != next.draft) or observed(12, generation != next.generation) or
                observed(13, live != next.live)
        }
    }

    private class Capture(body: Any, val active: Boolean, reader: Any, menu: Any, speech: Any, preparing: Any,
        val inputs: Inputs?, val at: Long,
    ) {
        val body = WeakReference(body)
        val reader = WeakReference(reader)
        val menu = WeakReference(menu)
        val speech = WeakReference(speech)
        val preparing = WeakReference(preparing)
    }

    // A miss (including capture before attach or eviction) means unknown, never unchanged.
    private val captures = arrayOfNulls<Capture>(16)
    private var cursor = 0
    private val stamps = LongArray(capacity)
    private val reads = LongArray(capacity)
    private val flags = IntArray(capacity)
    private val comparisons = IntArray(capacity)
    private val selectedAt = LongArray(capacity)
    private var count = 0
    private var lastRebindVisit: WeakReference<Any>? = null
    private var pending: WeakReference<Any>? = null
    val bytes get() = stamps.size * 32L
    var lost = 0
        private set

    fun created(body: Any, active: Boolean, reader: Any, menu: Any, speech: Any, preparing: Any,
        inputs: Inputs? = null, at: Long = System.nanoTime(),
    ) {
        if (Thread.currentThread() !== ui) return
        captures[cursor] = Capture(body, active, reader, menu, speech, preparing, inputs, at)
        cursor = (cursor + 1) % captures.size
    }

    private fun capture(body: Any?): Capture? {
        if (body == null) return null
        for (i in captures.indices) {
            val item = captures[(cursor + captures.lastIndex - i) % captures.size] ?: break
            if (item.body.get() === body) return item
        }
        return null
    }

    private fun changes(a: Capture?, b: Capture?): Int {
        if (a == null || b == null) return 0
        val reader = a.reader.get() ?: return 0
        val menu = a.menu.get() ?: return 0
        val speech = a.speech.get() ?: return 0
        val preparing = a.preparing.get() ?: return 0
        var bits = KNOWN
        if (a.active) bits = bits or OLD_ACTIVE
        if (b.active) bits = bits or NEW_ACTIVE
        if (reader !== (b.reader.get() ?: return 0)) bits = bits or READER
        if (menu !== (b.menu.get() ?: return 0)) bits = bits or MENU
        val nextSpeech = b.speech.get() ?: return 0
        val nextPreparing = b.preparing.get() ?: return 0
        if (speech !== nextSpeech || preparing !== nextPreparing) bits = bits or SPEECH
        return bits
    }

    fun publish(at: Long, visit: Any, before: Any?, next: Any, work: Work) {
        if (Thread.currentThread() !== ui) return
        // Any intervening publication (including CONTENT_KEPT) supersedes the
        // read witness. SAME_VISIT means successive publishes are both rebounds.
        pending = null
        if (work != Work.CONTENT_REBOUND) {
            lastRebindVisit = null
            return
        }
        val adjacent = lastRebindVisit?.get() === visit
        if (count == stamps.size || (count > 0 && at < stamps[count - 1])) { lost++; return }
        stamps[count] = at
        val prior = if (adjacent) PRIOR or SAME_VISIT else if (count > 0) PRIOR else 0
        val a = capture(before)
        val b = capture(next)
        flags[count] = prior or changes(a, b)
        if (a?.inputs != null && b?.inputs != null) {
            comparisons[count] = a.inputs.compare(b.inputs) or reference(9, a.speech, b.speech) or
                reference(10, a.preparing, b.preparing)
        }
        if (b != null && b.at <= at) {
            comparisons[count] = comparisons[count] or CREATED_KNOWN
            selectedAt[count] = b.at
        }
        count++
        if (!adjacent) lastRebindVisit = WeakReference(visit)
        pending = WeakReference(next)
    }

    // Only the first exact subsequent body read can count. A different visit,
    // superseding binding or stale body cannot supply this witness. Like the
    // publish, an observed read can belong to a composition that never commits.
    fun read(at: Long, visit: Any, body: Any, requested: Boolean, authorized: Boolean) {
        if (Thread.currentThread() !== ui || pending == null) return
        if (lastRebindVisit?.get() !== visit) return
        val match = pending?.get() === body
        pending = null
        val i = count - 1
        if (!match || at < stamps[i]) return
        reads[i] = at
        flags[i] = flags[i] or READ or (if (requested) REQUESTED else 0) or (if (authorized) AUTHORIZED else 0)
    }

    /** Post-drain only. The UI slice is half-open. Never borrow from pre-input or the next frame. */
    fun appendTo(line: StringBuilder, from: Long, until: Long, expected: Int, includeKeys: Boolean = false) {
        var low = 0
        var high = count
        while (low < high) {
            val mid = (low + high) ushr 1
            if (stamps[mid] < from) low = mid + 1 else high = mid
        }
        var n = 0
        while (low < count && stamps[low] < until) {
            val mask = if (reads[low] < until) flags[low] else flags[low] and (READ or REQUESTED or AUTHORIZED).inv()
            line.append(" rb").append(n).append('=').append(mask)
            if (includeKeys) {
                val keys = comparisons[low]
                val createdHere = keys and CREATED_KNOWN != 0 && selectedAt[low] >= from
                line.append(" rk").append(n).append('=').append(if (createdHere) keys or CREATED_HERE else keys)
            }
            n++
            low++
        }
        check(n == expected)
    }

    private companion object {
        const val CREATED_KNOWN = 1 shl 28
        const val CREATED_HERE = 1 shl 29

        // Low 14 bits: different. Next 14: comparison witnessed for this key.
        fun observed(index: Int, changed: Boolean) = (1 shl (index + 14)) or (if (changed) 1 shl index else 0)
        fun reference(index: Int, before: WeakReference<Any>?, next: WeakReference<Any>?): Int {
            val a = before?.get()
            val b = next?.get()
            if ((before != null && a == null) || (next != null && b == null)) return 0
            return observed(index, a !== b)
        }

        const val PRIOR = 1
        const val SAME_VISIT = 2
        const val KNOWN = 4
        const val OLD_ACTIVE = 8
        const val NEW_ACTIVE = 16
        const val READER = 32
        const val MENU = 64
        const val SPEECH = 128
        const val READ = 256
        const val REQUESTED = 512
        const val AUTHORIZED = 1024
    }
}
