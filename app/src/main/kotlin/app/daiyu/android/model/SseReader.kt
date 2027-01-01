package app.daiyu.android.model

import app.daiyu.android.memory.Dmr
import app.daiyu.android.memory.DmrArea
import app.daiyu.android.memory.DmrLease
import app.daiyu.android.storage.DmrHistoryText
import java.io.BufferedReader
import java.io.Closeable
import app.daiyu.android.domain.ModelRequestException
import app.daiyu.android.domain.ModelFailure

object SseReader {
    fun read(reader:BufferedReader, consume:(String)->Boolean) = read(reader, null, consume = consume)

    internal fun read(reader: BufferedReader, beforeBlockingRead: (() -> Unit)?,
        frameLimit: Int = 1_048_576, consume: (String) -> Boolean) {
        val owner = Dmr.owner()
        Dmr.track(DmrArea.STREAM, INITIAL * 2L, owner).use { lease ->
            FrameData(owner, lease).use { data ->
                readFrames(reader, beforeBlockingRead, frameLimit, consume, data)
            }
        }
    }

    private fun readFrames(reader: BufferedReader, beforeBlockingRead: (() -> Unit)?, frameLimit: Int,
        consume: (String) -> Boolean, data: FrameData) {
        val trace = (reader as? ProviderRequestTrace.Reader)?.trace
        // A data line used to coexist as a builder, a line String, two slices and
        // a second builder. Match only the field name; stream its value into the
        // single event buffer. Empty data fields still count as pending events.
        var pending = false
        var firstCharacter = true
        var skipLf = false
        fun appendData(c: Char) {
            // Includes separators between fields, but never a trailing sentinel.
            if (data.length == frameLimit) {
                trace?.streamStage = app.daiyu.android.domain.ModelStreamStage.SSE_FRAME
                trace?.streamIssue = app.daiyu.android.domain.ModelStreamIssue.CONTENT_LIMIT
                throw ModelRequestException(ModelFailure.PROTOCOL)
            }
            data.append(c)
        }
        fun boundedLine(): Int {
            var lineLength = 0
            var matches = true
            var comment = false
            trace?.reading()
            while (true) {
                if (beforeBlockingRead != null && !reader.ready()) beforeBlockingRead()
                val next = reader.read()
                if (next == -1) {
                    if (lineLength == 0) return -1
                    break
                }
                if (firstCharacter) {
                    firstCharacter = false
                    if (next == 0xFEFF) continue
                }
                if (skipLf) {
                    skipLf = false
                    if (next == '\n'.code) continue
                }
                if (next == '\r'.code) { skipLf = true; break }
                if (next == '\n'.code) break
                if (lineLength == frameLimit) {
                    trace?.streamStage = app.daiyu.android.domain.ModelStreamStage.SSE_FRAME
                    trace?.streamIssue = app.daiyu.android.domain.ModelStreamIssue.CONTENT_LIMIT
                    throw ModelRequestException(ModelFailure.PROTOCOL)
                }
                val c = next.toChar()
                if (lineLength == 0) comment = c == ':'
                if (matches) {
                    if (lineLength < DATA.length) {
                        matches = c == DATA[lineLength]
                        if (matches && lineLength == DATA.lastIndex) {
                            if (pending) appendData('\n')
                            pending = true
                        }
                    } else if (lineLength != DATA.length || c != ' ') appendData(c)
                }
                lineLength++
            }
            if (comment) trace?.videoChat?.comment()
            return lineLength
        }
        while (true) {
            val length = boundedLine()
            if (length < 0) { trace?.endOfStream(pending); break }
            if (length == 0 && pending) {
                trace?.frameReceived()
                val large = data.spilled
                val frame = data.finish()
                pending = false
                try {
                    if (!consume(frame)) return
                } finally {
                    if (large) data.releaseFrame()
                }
            }
        }
        // An unterminated frame is not a confirmed event.
        if (pending) throw ModelRequestException(ModelFailure.INCOMPLETE, transportInterrupted = true)
    }

    // The image protocol admits frames much larger than text frames. Grow only a
    // bounded tail; stage complete pages as exact UTF-16 units, never re-encode
    // a split surrogate. The consume callback sees one immutable frame as before.
    private class FrameData(private val owner: Long, private val lease: DmrLease) : Closeable {
        private val limit = Dmr.chunkBytes(16 * 1024) / 2
        private var tail = CharArray(INITIAL)
        private var at = 0
        private var pages: DmrHistoryText? = null
        var length = 0
            private set
        val spilled get() = pages != null

        fun append(c: Char) {
            if (at == tail.size) {
                if (at < limit) {
                    tail = tail.copyOf(minOf(limit, at * 2))
                    lease.resize(tail.size * 2L)
                } else {
                    val runs = pages ?: DmrHistoryText(DmrArea.STREAM, owner) {}.also { pages = it }
                    runs.append(tail, 0, at)
                    at = 0
                }
            }
            tail[at++] = c
            length++
        }

        fun finish(): String {
            val runs = pages
            val frame = if (runs == null) String(tail, 0, at) else {
                pages = null
                runs.use { it.finish(tail, at) }.also { lease.resize(2L * (tail.size + length.toLong())) }
            }
            length = 0
            at = 0
            return frame
        }

        fun releaseFrame() = lease.resize(tail.size * 2L)
        override fun close() { pages?.close(); pages = null }
    }

    private const val INITIAL = 256
    private const val DATA = "data:"
}

/** One reader-local logical payload counter, separate from the framing scratch.
 * Update in steps, not once per token. No data, IDs or transport references escape. */
internal class StreamWorkingSet(initialChars: Long = 0) : Closeable {
    private var recorded = initialChars
    private val lease = Dmr.track(DmrArea.STREAM, initialChars * 2L, Dmr.owner())

    fun update(chars: Long) {
        if (recorded == 0L && chars > 0 || chars - recorded >= 8192 || recorded - chars >= 8192) {
            lease.resize(chars * 2L)
            recorded = chars
        }
    }

    override fun close() = lease.close()
}
