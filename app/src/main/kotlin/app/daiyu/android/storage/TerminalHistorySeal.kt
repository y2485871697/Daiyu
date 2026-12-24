package app.daiyu.android.storage

import org.json.JSONArray
import org.json.JSONObject
import java.io.InputStream
import java.security.MessageDigest

/** A linked history is retired by the terminal UPDATE. Reconstitute the ordinary
 * self-contained checkpoint without inflating the cold message lists again.
 * Only the small layout survives between writes; no JSON tree, text or frame bytes.
 * Source offsets include JSON quotes and are observed at the actual writer, never
 * searched for in strings. Pooled values are moved, not expanded in the final row. */
internal class TerminalHistorySeal private constructor(
    val payload: CheckpointPayload, private val index: Index, private val frameSize: Int, private val spans: List<Span>,
) {
    fun belongsTo(expected: Index?, size: Int) = index === expected && size == frameSize

    private class Span(val offset: Int, val length: Int, val destination: Int?)

    // Read even the portions replaced by null. Only the complete frame digest
    // and EOF in the writer transaction authorize publishing any output bytes.
    fun fill(source: InputStream, target: ByteArray): ByteArray {
        check(target.size == payload.size)
        val hash = MessageDigest.getInstance("SHA-256")
        val scratch = if (spans.any { it.destination == null }) ByteArray(32 * 1024) else null
        var at = 0
        for (span in spans) {
            check(span.offset == at)
            var done = 0
            while (done < span.length) {
                val bytes = if (span.destination == null) checkNotNull(scratch) else target
                val start = if (span.destination == null) 0 else span.destination + done
                val count = source.read(bytes, start, minOf(bytes.size - start, span.length - done))
                check(count > 0)
                hash.update(bytes, start, count)
                done += count
            }
            at += done
        }
        check(at == frameSize && source.read() == -1)
        return hash.digest()
    }

    // Used by a private first-write encoder only. No values escape finish().
    class Recorder {
        private class Token(val value: String, val offset: Int, val length: Int)
        private val tokens = ArrayList<Token>()
        private var full = false
        fun record(value: String, start: Int, end: Int) {
            if (tokens.size == 64) full = true
            else tokens.add(Token(value, start, end - start))
        }
        fun finish(rows: JSONArray): Index? {
            if (full) return null
            val lengths = tokens.mapTo(HashSet()) { it.value.length }
            val scan = CheckpointStringPool.Scan()
            for (token in tokens) scan.visit(token.value, 0)
            // The normal packer owns all path generation. It only mutates the
            // private cold tree after the frame has been emitted, before unlinking it.
            val root = JSONObject().put("history", rows)
            val packed = scan.pack(root)
            if (packed === root) return Index(lengths, emptyList(), 0)
            val strings = packed.getJSONArray("strings")
            val refs = packed.getJSONArray("references")
            val slots = (0 until strings.length()).associateBy { strings.getString(it) }
            var next = 0
            val holes = tokens.mapNotNull { token ->
                val slot = slots[token.value] ?: return@mapNotNull null
                val ref = refs.getJSONArray(next++)
                check(slot == ref.getInt(1))
                val path = ref.getJSONArray(0)
                if (path.length() > 16) return null
                Hole(token.offset, token.length, slot, List(path.length()) { path.get(it) })
            }
            check(next == refs.length())
            return Index(lengths, holes, strings.length())
        }
    }

    internal class Hole(val offset: Int, val length: Int, val slot: Int, val path: List<Any>)
    internal class Index(private val lengths: Set<Int>, private val holes: List<Hole>, private val slots: Int) {
        fun prepare(root: JSONObject, size: Int, writer: CheckpointJsonWriter): TerminalHistorySeal? {
            val history = root.getJSONArray("history")
            check(history.length() == 0)
            val scan = CheckpointStringPool.Scan()
            val hot = writer.measureUtf8(root, RunCheckpointCodec.MAX_BYTES, scan)
            // Keep the small template bounded. If pools could overlap, let the
            // general encoder compare actual strings across both sources.
            if (hot > 2 * 1024 * 1024 || scan.mayOverlap(lengths)) return null
            RunCheckpointCodec.checkEncodedSize(hot.toLong() + size - 2, running = false)
            val packed = scan.pack(root)
            val template = if (slots == 0 || packed !== root) packed else
                CheckpointStringPool.envelope(root, JSONArray(), JSONArray())
            val placeholders = List(slots) { JSONArray() }
            if (slots != 0) {
                val strings = template.getJSONArray("strings")
                val refs = template.getJSONArray("references")
                val base = strings.length()
                if (refs.length() + holes.size > CheckpointStringPool.MAX_ITEMS) return null
                for (marker in placeholders) strings.put(marker)
                for (hole in holes) refs.put(JSONArray().put(JSONArray(hole.path)).put(base + hole.slot))
            }
            // Observe actual positions, not key iteration order or a search for [] in data.
            // The strings array may precede payload on a different JSON implementation.
            var historyAt = -1
            val pooledAt = IntArray(slots) { -1 }
            val bytes = writer.writeTemplate(template) { array, at ->
                if (array === history) historyAt = at
                else if (array.length() == 0) {
                    val index = placeholders.indexOfFirst { it === array }
                    if (index >= 0) pooledAt[index] = at
                }
            }
            val poolSizes = IntArray(slots)
            var bodySize = size
            for (hole in holes) {
                bodySize -= hole.length - 4 // null
                poolSizes[hole.slot] = hole.length
            }
            val total = bytes.size + bodySize - 2 + poolSizes.sum() - 2 * slots
            if (total !in 1..RunCheckpointCodec.MAX_BYTES) return null
            val result = ByteArray(total)
            var position = 0
            var dest = 0
            fun reserve(marker: Int, count: Int): Int {
                check(marker >= position && bytes[marker] == 91.toByte() && bytes[marker + 1] == 93.toByte())
                bytes.copyInto(result, dest, position, marker)
                dest += marker - position
                position = marker + 2
                return dest.also { dest += count }
            }
            val pool = arrayOfNulls<Int>(slots)
            fun reservePool() {
                for (slot in pooledAt.indices) pool[slot] = reserve(pooledAt[slot], poolSizes[slot])
            }
            val poolFirst = slots != 0 && pooledAt[0] < historyAt
            if (poolFirst) reservePool()
            var body = reserve(historyAt, bodySize)
            if (!poolFirst) reservePool()
            check(dest + bytes.size - position == total)
            bytes.copyInto(result, dest, position)
            val spans = ArrayList<Span>()
            var source = 0
            fun copyTo(end: Int) {
                check(end >= source)
                spans.add(Span(source, end - source, body))
                body += end - source
                source = end
            }
            for (hole in holes) {
                copyTo(hole.offset)
                NULL.copyInto(result, body)
                body += 4
                spans.add(Span(source, hole.length, pool[hole.slot]))
                pool[hole.slot] = null
                source += hole.length
            }
            copyTo(size)
            check(pool.all { it == null })
            return TerminalHistorySeal(CheckpointPayload(result), this, size, spans)
        }
    }
    private companion object { val NULL = "null".toByteArray() }
}
