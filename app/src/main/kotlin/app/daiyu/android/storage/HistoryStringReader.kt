package app.daiyu.android.storage

import app.daiyu.android.domain.Message
import app.daiyu.android.domain.MessageBlock
import app.daiyu.android.memory.Dmr
import app.daiyu.android.memory.DmrArea
import com.google.gson.stream.MalformedJsonException
import java.io.Reader
import java.lang.ref.WeakReference
import java.nio.CharBuffer
import java.util.concurrent.CancellationException

/** Gson still reads the grammar, including BOTH physical quotes. A long
 * token travels separately only after checking its JSON spelling through
 * the closing quote. Restore by ordinal (including names), never by key,
 * sentinel, length or hash. Strict UTF-8 is the SQL reader's responsibility. */
internal class HistoryStringReader(private val source: Reader, private val scratch: Scratch = Scratch(),
    private val maxTokenUnits: Int = Int.MAX_VALUE) : Reader() {
    internal class Scratch(val hint: String? = null, val sendBudget: SendHistoryBudget? = null,
        val checkpoint: CheckpointReadStrings? = null,
        val windowColumn: Boolean = false,
    ) {
        val input = CharArray(8192)
        var spare: CharBuffer? = null
        var completedLongStrings = 0
        val owner = Dmr.owner()

        // A bounded nomination list for repeated fields and the independent
        // owner columns. No pin on an expanded row after retention. Checkpoint
        // readers already have a separate bounded dictionary of immutable leaves.
        private var leaves: Array<WeakReference<String>?>? = null
        private var cursor = 0
        private var latest: WeakReference<String>? = null
        fun possibleBody() = latest?.get()

        fun remember(value: String) {
            val minimum = if (checkpoint != null) CheckpointStringPool.RECEIPT_MIN else CheckpointStringPool.MIN_CHARS
            if (value.length !in minimum..CheckpointReadStrings.MAX_CHARS) return
            if (checkpoint != null) {
                checkpoint.rememberDecoded(value)
                latest = WeakReference(value)
                return
            }
            val candidates = leaves ?: arrayOfNulls<WeakReference<String>>(32).also { leaves = it }
            for (entry in candidates) if (entry?.get() === value) { latest = entry; return }
            latest = WeakReference(value)
            candidates[cursor] = latest
            cursor = (cursor + 1) % candidates.size
        }

        fun previous(row: Message) {
            latest = null
            leaves?.fill(null)
            cursor = 0
            val history = row.historySegments.singleOrNull() ?: return
            when (val block = history.blocks.singleOrNull()) {
                is MessageBlock.Tool -> block.result?.let(::remember)
                is MessageBlock.Text -> remember(block.text)
                else -> Unit
            }
            history.protocolItems.lastOrNull()?.let(::remember)
        }

        fun candidate(run: CharArray, n: Int): String? {
            if (checkpoint != null) return checkpoint.candidate(run, 0, n)
            fun possible(text: String): Boolean {
                if (text.length < CheckpointStringPool.MIN_CHARS) return false
                for (i in 0 until minOf(64, n)) if (text[i] != run[i]) return false
                return true
            }
            if (hint != null && possible(hint)) return hint
            val candidates = leaves ?: return null
            for (entry in candidates) {
                val text = entry?.get() ?: continue
                if (possible(text)) return text
            }
            return null
        }

        // Only advance in the candidate array. A different candidate must
        // also prove every previously consumed unit. null denotes the quote.
        fun continuation(old: String, n: Int, next: Char?): String? {
            if (checkpoint != null) return checkpoint.continuation(old, n, next)
            val candidates = leaves ?: return null
            var after = old === hint
            for (entry in candidates) {
                val text = entry?.get() ?: continue
                if (!after) { after = text === old; continue }
                if (text === hint) continue
                if (next == null) {
                    if (text.length != n) continue
                } else if (n >= text.length || text[n] != next) continue
                if (text.regionMatches(0, old, 0, n)) return text
            }
            return null
        }

        fun releaseRow() {
            spare?.array()?.fill('\u0000')
            spare = null
            leaves = null
            latest = null
            cursor = 0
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
    private var matched: String? = null

    private fun active() {
        if (CheckpointInterrupt.shouldCancel() || HistoryReadStop.visitCancelled()) throw CancellationException()
        scratch.sendBudget?.checkSpace()
    }

    private fun fill(): Boolean {
        if (at < end) return true
        if (end < 0) return false
        at = 0
        do {
            active()
            end = source.read(input, 0, input.size)
        } while (end == 0)
        return end > 0
    }

    // Short tokens remain entirely with Gson. Look across the input boundary
    // without consuming any part of an escape. This is a filter, not a parser.
    private fun longPrefix(): Boolean {
        if (pending != 0) return false
        var i = at
        while (i - at < 2048) {
            if (i >= end) {
                val left = end - at
                input.copyInto(input, 0, at, end)
                i -= at
                at = 0
                end = left
                while (end < 2049) {
                    active()
                    val n = source.read(input, end, input.size - end)
                    if (n < 0) return false
                    end += n
                }
            }
            val c = input[i++]
            if (c == '"' || c < ' ') return false
            if (c == '\\') i++
        }
        return true
    }

    private fun required(): Char {
        if (!fill()) throw MalformedJsonException("Incomplete history escape")
        return input[at++]
    }

    // Exactly the JSON escape alphabet. Never use a Unicode-aware digit
    // conversion here. A \u escape denotes ONE UTF-16 unit, paired or not.
    private fun escape(): Char = when (val c = required()) {
        '"', '\\', '/' -> c
        'b' -> '\b'
        'f' -> '\u000c'
        'n' -> '\n'
        'r' -> '\r'
        't' -> '\t'
        'u' -> {
            var value = 0
            repeat(4) {
                val digit = when (val d = required()) {
                    in '0'..'9' -> d - '0'
                    in 'a'..'f' -> d - 'a' + 10
                    in 'A'..'F' -> d - 'A' + 10
                    else -> throw MalformedJsonException("Invalid history Unicode escape")
                }
                value = value * 16 + digit
            }
            value.toChar()
        }
        else -> throw MalformedJsonException("Invalid history escape")
    }

    private fun runInto(run: CharArray): Int {
        var n = 0
        while (n < run.size) {
            if (!fill()) throw MalformedJsonException("Unterminated history string")
            val stop = at + minOf(end - at, run.size - n)
            while (at < stop) {
                val c = input[at]
                if (c == '"') return n
                at++
                if (c == '\\') {
                    run[n++] = escape()
                    break // escape() may have loaded a new input slab
                }
                if (c < ' ') throw MalformedJsonException("Unescaped history control character")
                run[n++] = c
            }
        }
        return n
    }

    private fun collect(): String = DmrHistoryText(DmrArea.HISTORY, scratch.owner, ::active).use { decode(it) }

    private fun decode(text: DmrHistoryText): String {
        val run = (scratch.spare ?: kotlin.run {
            val units = if (scratch.checkpoint != null) 8192 else (Dmr.chunkBytes(16 * 1024) / 2).coerceAtLeast(1)
            CharBuffer.allocate(units).also { scratch.spare = it }
        }).array()
        var used = 0
        var candidate: String? = null
        while (true) {
            active()
            val n = runInto(run)
            require(n <= maxTokenUnits - used) { "历史字段超过大小上限" }
            if (used == 0) candidate = scratch.candidate(run, n)
            var i = 0
            while (i < n) {
                val prior = candidate ?: break
                val stop = minOf(n, prior.length - used)
                while (i < stop && prior[used + i] == run[i]) i++
                if (i == n) break
                candidate = scratch.continuation(prior, used + i, run[i])
                if (candidate == null) {
                    // The first run is still intact. On a shared JSON header
                    // collision try the result spelling against that entire run.
                    if (used == 0) i = 0 else text.borrow(prior, used + i)
                }
            }
            used += n
            if (!fill()) throw MalformedJsonException("Unterminated history string")
            if (input[at] == '"') {
                active()
                val prior = candidate
                if (prior != null) {
                    if (prior.length == used) return prior
                    scratch.continuation(prior, used, null)?.let { return it }
                    text.borrow(prior, used)
                }
                if (i == 0) return text.finish(run, n)
                text.append(run, i, n)
                return text.finish(run, 0)
            }
            if (candidate == null) text.append(run, i, n,
                if (used == n && i == 0) scratch.possibleBody() else null)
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
                if (longPrefix()) {
                    matched = collect()
                    pending = opened
                }
            }
        }
        return if (n == 0) -1 else n
    }

    fun restore(suffix: String): String {
        consumed++
        check(consumed <= opened)
        if (pending != consumed) return suffix
        check(suffix.isEmpty())
        pending = 0
        val value = checkNotNull(matched)
        matched = null
        scratch.remember(value)
        if (value.length >= 1024 * 1024) scratch.completedLongStrings++
        return value
    }

    fun finish() {
        check(!quoted && !escaped && consumed == opened && pending == 0 && matched == null && end < 0)
        active()
    }

    override fun close() {
        // SQL owns the source. No staged run or mutable token state survives
        // even an early return, cancellation or failed strict parse.
        matched = null
        scratch.spare?.array()?.fill('\u0000')
    }
}
