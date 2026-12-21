package app.daiyu.android.storage

import app.daiyu.android.diagnostics.CheckpointPressure

/** Immutable in-memory spelling only. SQL still sees and compares every byte, including
 * padding. Fold repeated pages (large embedded data, fills); otherwise accept deflate
 * only when the complete representation fits the caller's hard bound. */
internal class PackedSqlBytes private constructor(
    val size: Int, val charge: Int, private val pages: List<ByteArray>?, private val compressed: ByteArray?,
    private val split: Split? = null,
) {
    internal val deflated: Boolean get() = compressed != null || split != null
    internal val segmented: Boolean get() = split != null
    internal fun sharesHistory(prior: PackedSqlBytes?): Boolean =
        split != null && split.middle === prior?.split?.middle

    // No parent pointer, raw array or previous revision is retained. Each frame
    // pays for the entire compressed history, even on a hit.
    private class Split(val head: ByteArray, val middle: ByteArray, val tail: ByteArray,
        val at: Int, val length: Int)
    // Cold prefixes and receipt bodies are independent streams or folded pages.
    // No revision-relative splits. Never overwrite the surrounding envelope.
    internal fun restoreAt(out: ByteArray, offset: Int) {
        require(offset in 0..(out.size - size))
        if (pages != null) {
            var at = offset
            for (page in pages) { page.copyInto(out, at); at += page.size }
            check(at == offset + size)
            return
        }
        val encoded = checkNotNull(compressed)
        val inflater = java.util.zip.Inflater()
        try {
            inflater.setInput(encoded)
            var written = 0
            while (written < size) {
                val n = inflater.inflate(out, offset + written, size - written)
                check(n > 0)
                written += n
            }
            check(inflater.finished() && inflater.remaining == 0)
        } finally { inflater.end() }
    }

    fun restore(out: ByteArray) = restore(out, null)
    internal fun restore(out: ByteArray, timing: CheckpointPressure?) {
        require(out.size == size)
        restorePrefix(out, timing)
    }
    // For length-bounded consumers only. A larger scratch may contain a
    // previous column past size; never bind, compare or return that suffix.
    internal fun restorePrefix(out: ByteArray) = restorePrefix(out, null)
    private fun restorePrefix(out: ByteArray, timing: CheckpointPressure?) {
        require(out.size >= size)
        if (split == null) restoreAt(out, 0) else {
            val inflater = java.util.zip.Inflater()
            try {
                fun part(bytes: ByteArray, start: Int, end: Int) {
                    if (start != 0) inflater.reset()
                    inflater.setInput(bytes)
                    var at = start
                    while (at < end) {
                        val n = inflater.inflate(out, at, end - at)
                        check(n > 0)
                        at += n
                    }
                    check(inflater.finished() && inflater.remaining == 0)
                }
                part(split.head, 0, split.at)
                val middleStart = timing?.mark() ?: 0L
                part(split.middle, split.at, split.at + split.length)
                timing?.spanInflated(middleStart)
                part(split.tail, split.at + split.length, size)
            } finally { inflater.end() }
        }
    }

    // Only for two independently matched, canonical, lossless string spans.
    // Keep complete immutable middle pages. Copy both ends from this exact
    // column (including padding), never chain snapshots or retain raw buffers.
    internal fun reframe(proof: CheckpointJsonWriter.Accepted, now: CheckpointJsonWriter.Spelling,
        raw: ByteArray, limit: Int): PackedSqlBytes? {
        val parts = pages ?: return null
        val old = proof.old
        if (now.source !== proof.next || old.start < 0 || old.bytes < 4 * PAGE || old.start > size - old.bytes ||
            now.start < 0 || now.bytes < old.bytes || now.start > raw.size - now.bytes ||
            limit !in PAGE..512 * 1024) return null
        var offset = 0
        var start = -1
        var end = -1
        var cost = 64
        val result = ArrayList<ByteArray>(parts.size + 2)
        for (part in parts) {
            val next = offset + part.size
            if (offset >= old.start && next <= old.start + old.bytes && part.size == PAGE) {
                if (start < 0) start = now.start + (offset - old.start)
                if (end >= 0 && end != now.start + (offset - old.start)) break
                if (result.lastOrNull() !== part) cost += part.size + 24
                cost += 16
                result.add(part)
                end = now.start + (next - old.start)
            }
            offset = next
        }
        if (start < 0 || result.size < 4 || start > PAGE * 2 || raw.size - end > PAGE * 3) return null
        cost += start + raw.size - end + 80
        if (cost > limit) return null
        result.add(0, raw.copyOfRange(0, start))
        result.add(raw.copyOfRange(end, raw.size))
        return PackedSqlBytes(raw.size, cost, result, null)
    }

    internal class Encoder {
        private val page = ByteArray(PAGE)
        private var temp = ByteArray(0)
        private val compare by lazy(LazyThreadSafetyMode.NONE) { ByteArray(PAGE) }

        // The serialized writer owns both buffers. Compare full slabs with
        // contentEquals (also on API 26); the final slab may overlap the last.
        private fun equalRange(a: ByteArray, x: Int, b: ByteArray, y: Int, length: Int,
            timing: CheckpointPressure?): Boolean {
            val exact = HistoryRange.compare(a, x, b, y, length)
            timing?.rangeCompared(exact != null)
            if (exact != null) return exact
            var offset = 0
            while (offset < length) {
                val i = minOf(offset, length - PAGE)
                a.copyInto(page, 0, x + i, x + i + PAGE)
                b.copyInto(compare, 0, y + i, y + i + PAGE)
                if (!page.contentEquals(compare)) return false
                offset += PAGE
            }
            return true
        }

        // Input boundaries are the writer's actual output positions, not
        // character counts. Any ineligible or oversized frame falls back.
        fun packHistory(raw: ByteArray, limit: Int, at: Int, length: Int,
            prior: PackedSqlBytes?, restored: ByteArray?, timing: CheckpointPressure? = null): PackedSqlBytes? {
            require(limit in PAGE..(512 * 1024))
            if (length < 256 * 1024 || length < raw.size / 2 || at <= 0 || at >= raw.size - length) return null
            val old = prior?.split
            val compareStart = timing?.mark() ?: 0L
            val shared = if (old != null && old.length == length && restored != null &&
                restored.size == prior?.size && raw !== restored && equalRange(raw, at, restored, old.at, length, timing))
                old.middle else null
            timing?.spanCompared(compareStart)
            if (temp.size < limit) temp = ByteArray(limit)
            var cost = 192
            val deflater = java.util.zip.Deflater(java.util.zip.Deflater.BEST_SPEED)
            try {
                fun compress(offset: Int, bytes: Int): ByteArray? {
                    if (cost >= limit) return null
                    deflater.reset()
                    deflater.setInput(raw, offset, bytes)
                    deflater.finish()
                    val n = deflater.deflate(temp, 0, limit - cost)
                    if (n <= 0 || !deflater.finished()) return null
                    cost += n
                    return temp.copyOf(n)
                }
                val middle = shared?.also { cost += it.size } ?: compress(at, length) ?: return null
                val endsStart = timing?.mark() ?: 0L
                try {
                    val head = compress(0, at) ?: return null
                    val tail = compress(at + length, raw.size - at - length) ?: return null
                    return PackedSqlBytes(raw.size, cost, null, null, Split(head, middle, tail, at, length))
                } finally { timing?.endsPacked(endsStart) }
            } finally { deflater.end() }
        }

        // The scratch prefix is valid for just one cold text chunk. Never copy or
        // compress the suffix, or keep the caller's mutable slab in a packed page.
        internal fun packColdPrefix(raw: ByteArray, size: Int, limit: Int): PackedSqlBytes? {
            require(size in 1..raw.size && limit in PAGE..(512 * 1024))
            if (temp.size < limit) temp = ByteArray(limit)
            val deflater = java.util.zip.Deflater(java.util.zip.Deflater.BEST_SPEED)
            return try {
                deflater.setInput(raw, 0, size)
                deflater.finish()
                val n = deflater.deflate(temp, 0, limit - 64)
                if (n <= 0 || !deflater.finished()) null
                else PackedSqlBytes(size, n + 64, null, temp.copyOf(n))
            } finally { deflater.end() }
        }

        fun pack(raw: ByteArray, limit: Int) = packPrefix(raw, raw.size, limit)

        // A receipt may reuse the largest column's slab. Neither folded pages
        // nor the deflate fallback may observe a byte beyond the current read.
        internal fun packPrefix(raw: ByteArray, size: Int, limit: Int): PackedSqlBytes? {
            require(size in 0..raw.size)
            require(limit in PAGE..(512 * 1024))
            if (size < 4 * PAGE) return null
            val parts = ArrayList<ByteArray>((size - 1) / PAGE + 1)
            val cost = fold(raw, size, parts, 64, limit)
            if (cost != null) return PackedSqlBytes(size, cost, parts, null)
            return packColdPrefix(raw, size, limit)
        }

        // Only consecutive, page-aligned, SQL-matched chunks. An unfinished
        // column has no readable representation. A miss leaves the usual
        // full-column read (including its deflate fallback) authoritative.
        internal inner class MatchedColumn {
            private var parts: ArrayList<ByteArray>? = ArrayList()
            private var cost = 64
            private var length = 0

            fun append(raw: ByteArray, offset: Long, count: Int, last: Boolean): PackedSqlBytes? {
                val pages = parts ?: return null
                parts = null
                if (offset != length.toLong() || count !in 1..raw.size || count > 4194304 - length ||
                    (!last && count % PAGE != 0)) return null
                cost = fold(raw, count, pages, cost, 128 * 1024) ?: return null
                length += count
                if (last) return if (length >= 4 * PAGE) PackedSqlBytes(length, cost, pages, null) else null
                parts = pages
                return null
            }
        }

        private fun fold(raw: ByteArray, size: Int, parts: ArrayList<ByteArray>, initial: Int, limit: Int): Int? {
            var cost = initial + ((size - 1) / PAGE + 1) * 16
            if (cost > limit) return null
            var last = parts.lastOrNull()
            var offset = 0
            while (offset < size) {
                val len = minOf(PAGE, size - offset)
                raw.copyInto(page, 0, offset, offset + len)
                val previous = last
                if (len == PAGE && previous != null && previous.contentEquals(page)) parts.add(previous)
                else {
                    cost += len + 24
                    if (cost > limit || (parts.size == 3 && cost >= 4 * PAGE)) return null
                    val copy = page.copyOf(len)
                    parts.add(copy)
                    last = copy
                }
                offset += len
            }
            return cost
        }
    }
    private companion object { const val PAGE = 8192 }
}
