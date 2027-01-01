package app.daiyu.android.diagnostics

import app.daiyu.android.diagnostics.ReplayFrameProbe.Work
import java.lang.ref.WeakReference

/** One private replay, UI writer only. Compare the renderers actually selected by
 * ChatPageVisit, not the last two creations: a covered host can ignore the latter.
 * No payload reads, equals/hashCode, observer registration or identifiers on the wire.
 * A publish is an attempt, not proof of snapshot commit, placement or a drawn frame. */
internal class ReplayRebindTrail(private val ui: Thread, capacity: Int = 2048) {
    private class Capture(body: Any, val active: Boolean, reader: Any, menu: Any, speech: Any, preparing: Any) {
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
    private var count = 0
    private var lastRebindVisit: WeakReference<Any>? = null
    private var pending: WeakReference<Any>? = null
    val bytes get() = stamps.size * 20L
    var lost = 0
        private set

    fun created(body: Any, active: Boolean, reader: Any, menu: Any, speech: Any, preparing: Any) {
        if (Thread.currentThread() !== ui) return
        captures[cursor] = Capture(body, active, reader, menu, speech, preparing)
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

    private fun changes(before: Any?, next: Any): Int {
        val a = capture(before) ?: return 0
        val b = capture(next) ?: return 0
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
        flags[count++] = prior or changes(before, next)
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
    fun appendTo(line: StringBuilder, from: Long, until: Long, expected: Int) {
        var low = 0
        var high = count
        while (low < high) {
            val mid = (low + high) ushr 1
            if (stamps[mid] < from) low = mid + 1 else high = mid
        }
        var n = 0
        while (low < count && stamps[low] < until) {
            val mask = if (reads[low] < until) flags[low] else flags[low] and (READ or REQUESTED or AUTHORIZED).inv()
            line.append(" rb").append(n++).append('=').append(mask)
            low++
        }
        check(n == expected)
    }

    private companion object {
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
