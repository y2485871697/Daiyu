package app.daiyu.android.storage

import java.io.Reader
import java.util.concurrent.CancellationException

/** One SQL row, never cached. Gson still reads the entire grammar, including
 * both quotes of each string. Only a checked prefix of a long quoted token
 * can travel separately. Reattach by ordinal (names included) before any
 * comparison or validation. No sentinel or key can be spoofed by the input.
 * The underlying Reader already enforces strict UTF-8 and SQL cancellation.
 */
internal class HistoryStringReader(private val source: Reader) : Reader() {
    private val input = CharArray(8192)
    private var at = 0
    private var end = 0
    private var quoted = false
    private var escaped = false
    private var opened = 0
    private var consumed = 0
    private var pending = 0
    private var prefix: StringBuilder? = null

    private fun fill(): Boolean {
        if (Thread.currentThread().isInterrupted) throw CancellationException()
        if (at < end) return true
        if (end < 0) return false
        at = 0
        do { end = source.read(input, 0, input.size) } while (end == 0)
        return end > 0
    }

    // Probe only within the current input slab. Small tokens pass unchanged.
    // A quote near the edge simply stays on the normal path. No read-ahead
    // queue: Gson must consume the previous prefix before another can start.
    private fun longPrefix(): Boolean {
        if (pending != 0 || end - at < 2048) return false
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

    private fun collect() {
        val text = prefix ?: StringBuilder(8192).also { prefix = it }
        check(text.isEmpty())
        pending = opened
        // Do not take a partial escape. Unicode, control characters, bad
        // escapes, and any oversized suffix remain with the strict parser.
        val limit = 4 * 1024 * 1024
        while (text.length < limit && fill()) {
            val start = at
            val stop = at + minOf(end - at, limit - text.length)
            while (at < stop) {
                val c = input[at]
                if (c == '"' || c == '\\' || c < ' ') break
                at++
            }
            if (at > start) {
                if (text.length >= 256 * 1024 && text.capacity() < 1536 * 1024) text.ensureCapacity(1536 * 1024)
                text.append(input, start, at - start)
            }
            if (at == stop) continue
            if (input[at] != '\\' || at + 1 == end) break
            val decoded = simple(input[at + 1]) ?: break
            text.append(decoded)
            at += 2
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
        val text = checkNotNull(prefix)
        val result = when {
            suffix.isEmpty() -> text.toString()
            suffix.length <= text.capacity() - text.length -> text.append(suffix).toString()
            else -> buildString(text.length + suffix.length) { append(text); append(suffix) }
        }
        if (text.length > 2 * 1024 * 1024) prefix = null else text.setLength(0)
        return result
    }

    fun finish() {
        check(!quoted && !escaped && consumed == opened && pending == 0 && end < 0)
    }

    override fun close() = Unit // source owned by the SQL read
}
