package app.daiyu.android.storage

import app.daiyu.android.diagnostics.HeapSite
import app.daiyu.android.diagnostics.heapSite
import java.io.Reader
import java.util.concurrent.CancellationException

/** One SQL row, never cached. Gson still reads the entire grammar, including
 * both quotes of each string. Only a checked prefix of a long quoted token
 * can travel separately. Reattach by ordinal (names included) before any
 * comparison or validation. No sentinel or key can be spoofed by the input.
 * The underlying Reader already enforces strict UTF-8 and SQL cancellation.
 */
internal class HistoryStringReader(private val source: Reader, private val scratch: Scratch = Scratch()) : Reader() {
    // Private to one synchronous history traversal. Not a proof or result cache.
    // Reset before reuse; neither a token ordinal nor a source escapes this reader.
    internal class Scratch(val hint: String? = null, val sendBudget: SendHistoryBudget? = null,
        val checkpoint: CheckpointReadStrings? = null,
        val windowColumn: Boolean = false,
    ) {
        val input = CharArray(8192)
        var spare: StringBuilder? = null
        var completedLongStrings = 0

        // Borrow only immutable leaves already held in the immediately preceding
        // result of this traversal. No row identity, field meaning or validation
        // is inherited. The complete decoded UTF-16 sequence must match.
        private var body: String? = null
        private var item: String? = null
        fun previous(row: app.daiyu.android.domain.Message) {
            val history = row.historySegments.singleOrNull()
            body = when (val block = history?.blocks?.singleOrNull()) {
                is app.daiyu.android.domain.MessageBlock.Tool -> block.result
                is app.daiyu.android.domain.MessageBlock.Text -> block.text
                else -> null
            }?.takeIf { it.length >= 64 * 1024 }
            item = history?.protocolItems?.lastOrNull()?.takeIf { it.length >= 64 * 1024 }
        }

        // A candidate only. No output until tryPlain checks the whole token and closing quote.
        fun candidate(first: Char): String? = hint ?: if (sendBudget == null) null else
            body?.takeIf { it[0] == first } ?: item?.takeIf { it[0] == first }

        fun releaseRow() {
            spare = null
            body = null
            item = null
        }

        fun copyOrShare(text: StringBuilder): String {
            if (text.length >= 64 * 1024) {
                checkpoint?.exact(text)?.let { return it }
                // StringBuilder is private and cannot change during comparison.
                body?.let { if (it.length == text.length && it.contentEquals(text)) return it }
                item?.let { if (it.length == text.length && it.contentEquals(text)) return it }
            }
            sendBudget?.checkSpace()
            val value = heapSite(HeapSite.WORK_HISTORY_STRING, text.length * 2) { text.toString() }
            checkpoint?.add(value)
            return value
        }
    }
    private val input = scratch.input
    private var at = 0
    private var end = 0
    private var quoted = false
    private var escaped = false
    private var opened = 0
    private var consumed = 0
    private var pending = 0
    private var prefix: StringBuilder? = null
    private var matched: String? = null

    private fun fill(): Boolean {
        if (at < end) return true
        if (CheckpointInterrupt.shouldCancel()) throw CancellationException()
        if (end < 0) return false
        at = 0
        do { end = source.read(input, 0, input.size) } while (end == 0)
        return end > 0
    }

    // Keep unread characters, including the first half of an escape, intact.
    // No read-ahead queue: the previous prefix must have been consumed.
    private fun extend() {
        val left = end - at
        input.copyInto(input, 0, at, end)
        at = 0
        end = left
        while (end < 2049) {
            if (CheckpointInterrupt.shouldCancel()) throw CancellationException()
            val n = source.read(input, end, input.size - end)
            if (n < 0) break
            end += n
        }
    }

    private fun longPrefix(): Boolean {
        if (pending != 0) return false
        if (end - at < 2049) {
            // Most of these are short keys. No need to slide the slab if the
            // token clearly ends in the remaining portion.
            var p = at
            while (p < end) {
                val c = input[p++]
                if (c == '"' || c < ' ') return false
                if (c == '\\') p++
            }
            extend()
            if (end < 2048) return false
        }
        var i = at
        while (i < at + 2048) {
            val c = input[i++]
            if (c == '"' || c < ' ') return false
            if (c == '\\' && (i == end || simple(input[i++]) == null)) return false
        }
        return true
    }

    private fun simple(c: Char): Char? = when (c) {
        '"', '\\', '/' -> c
        'b' -> '\b'
        'f' -> '\u000c'
        'n' -> '\n'
        'r' -> '\r'
        't' -> '\t'
        else -> null
    }

    // A write may already own an immutable long string. Compare the decoded
    // input in place, without materializing a second UTF-16 buffer. For sends and checkpoints,
    // consume the same simple escapes as collect(), but only after they match.
    // Leave Unicode escapes, controls and malformed sequences to Gson.
    // A mismatch must give the parser exactly the matched prefix, not a hint
    // suffix, even when the very next character is a backslash or EOF.
    private fun tryPlain(first: String, text: StringBuilder): String? {
        var hint = first
        var n = 0
        while (fill()) {
            val stop = at + minOf(end - at, hint.length - n)
            while (at < stop) {
                val c = input[at]
                if (c == '"' || c == '\\' || c < ' ' || c != hint[n]) break
                n++
                at++
            }
            if (at == end) continue
            val unit = input[at]
            if (unit == '"' && n == hint.length) return hint
            // Do not consume a mismatching unit until either a different exact
            // prefix matches or the original collector takes over. In particular,
            // never skip a backslash on the boundary between input slabs.
            val next = when {
                unit == '"' -> null
                unit < ' ' -> break
                unit == '\\' -> {
                    if (scratch.sendBudget == null && scratch.checkpoint == null) break
                    if (at + 1 == end) extend()
                    if (at + 1 == end) break
                    simple(input[at + 1]) ?: break
                }
                else -> unit
            }
            if (next != null && n < hint.length && next == hint[n]) {
                at += if (unit == '\\') 2 else 1
                n++
            } else {
                hint = scratch.checkpoint?.continuation(hint, n, next) ?: break
                if (next == null) return hint
            }
        }
        if (n > 0) {
            scratch.sendBudget?.checkSpace()
            text.append(hint, 0, n)
        }
        return null
    }

    private fun collect() {
        val text = prefix ?: (scratch.spare ?: StringBuilder(8192)).also {
            scratch.spare = null
            prefix = it
        }
        check(text.isEmpty())
        pending = opened
        // Do not take a partial escape. Unicode, control characters, bad
        // escapes, and any oversized suffix remain with the strict parser.
        val limit = CheckpointReadStrings.MAX_CHARS
        val hint = scratch.checkpoint?.candidate(input, at, end) ?: scratch.candidate(input[at])
        if (hint != null && hint.length in (64 * 1024)..limit) {
            matched = tryPlain(hint, text)
            if (matched != null) return
        }
        while (text.length < limit && fill()) {
            val start = at
            val stop = at + minOf(end - at, limit - text.length)
            // The prefix before the first escape is already contiguous. After it,
            // compact only consumed units into this reader's private input slab.
            // In particular, the unread quote, control or non-simple escape must
            // reach Gson unchanged. Never slide the slab before copying this run.
            var read = start
            while (read < stop) {
                val c = input[read]
                if (c == '"' || c == '\\' || c < ' ') break
                read++
            }
            var write = read
            while (read < stop) {
                val c = input[read]
                if (c == '"' || c < ' ') break
                if (c == '\\') {
                    if (read + 1 == end) break
                    val decoded = simple(input[read + 1]) ?: break
                    input[write++] = decoded
                    read += 2
                } else {
                    input[write++] = c
                    read++
                }
            }
            at = read
            val count = write - start
            if (count > 0) {
                if (!scratch.windowColumn && scratch.sendBudget == null && scratch.checkpoint == null &&
                    text.length >= 256 * 1024 && text.capacity() < 1536 * 1024) {
                    heapSite(HeapSite.WORK_HISTORY_CAPACITY, 2 * 1536 * 1024) { text.ensureCapacity(1536 * 1024) }
                }
                if (count > text.capacity() - text.length) scratch.sendBudget?.checkSpace()
                text.append(input, start, count)
            }
            if (at >= stop) continue
            if (input[at] != '\\' || at + 1 < end) break
            // A trailing backslash alone is not a decoded unit. Preserve it at
            // the front of the next slab, or hand it to Gson if already at EOF.
            extend()
            if (at + 1 == end) break
        }
    }

    override fun read(target: CharArray, offset: Int, length: Int): Int {
        if (offset < 0 || length < 0 || offset > target.size - length) throw IndexOutOfBoundsException()
        if (length == 0) return 0
        var n = 0
        while (n < length && fill()) {
            val c = input[at++]
            target[offset + n++] = c
            if (quoted) {
                if (escaped) escaped = false
                else if (c == '\\') escaped = true
                else if (c == '"') {
                    quoted = false
                    if (pending == opened) break
                }
            } else if (c == '"') {
                quoted = true
                opened++
                if (longPrefix()) collect()
            }
        }
        return if (n == 0) -1 else n
    }

    fun restore(suffix: String): String {
        consumed++
        check(consumed <= opened)
        if (pending != consumed) return suffix
        pending = 0
        matched?.let {
            check(suffix.isEmpty())
            matched = null
            if (it.length >= 1024 * 1024) scratch.completedLongStrings++
            return it
        }
        val text = checkNotNull(prefix)
        if (suffix.isNotEmpty()) scratch.sendBudget?.checkSpace()
        val result = when {
            suffix.isEmpty() -> scratch.copyOrShare(text)
            scratch.checkpoint != null && suffix.length <= text.capacity() - text.length -> scratch.copyOrShare(text.append(suffix))
            else -> heapSite(HeapSite.WORK_HISTORY_STRING, (text.length + suffix.length) * 2) {
                if (suffix.length <= text.capacity() - text.length) text.append(suffix).toString()
                else buildString(text.length + suffix.length) { append(text); append(suffix) }
            }
        }
        if (text.length >= 1024 * 1024) scratch.completedLongStrings++
        // The streamed checkpoint may still contain many other fields. Do not keep
        // a multi-megabyte scratch buffer beside the immutable result until EOF.
        // A window may contain dozens of medium fields in the same column.
        // Reuse only the already-grown, emptied builder here. Allow the small
        // growth overhead above 1 Mi chars, not the next doubling. No change to
        // sends, checkpoint readers, or the cross-column scratch ceiling.
        val retain = when {
            scratch.windowColumn -> 1152 * 1024
            scratch.checkpoint != null -> 256 * 1024
            else -> 2 * 1024 * 1024
        }
        if (text.capacity() > retain) prefix = null else text.setLength(0)
        return result
    }

    fun finish() {
        check(!quoted && !escaped && consumed == opened && pending == 0 && matched == null && end < 0)
        prefix?.let {
            check(it.isEmpty())
            if (!scratch.windowColumn || it.capacity() <= 256 * 1024) scratch.spare = it
        }
        prefix = null
    }

    override fun close() = Unit // source owned by the SQL read
}
