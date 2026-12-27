package app.daiyu.android.model

import java.io.BufferedReader
import app.daiyu.android.domain.ModelRequestException
import app.daiyu.android.domain.ModelFailure

object SseReader {
    fun read(reader:BufferedReader, consume:(String)->Boolean) = read(reader, null, consume = consume)

    internal fun read(reader: BufferedReader, beforeBlockingRead: (() -> Unit)?,
        frameLimit: Int = 1_048_576, consume: (String) -> Boolean) {
        val trace = (reader as? ProviderRequestTrace.Reader)?.trace
        // A data line used to coexist as a builder, a line String, two slices and
        // a second builder. Match only the field name; stream its value into the
        // single event buffer. Empty data fields still count as pending events.
        var data = StringBuilder()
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
                val frame = data.toString()
                // Do not keep a large image/tool frame live during parsing or the next read.
                if (data.capacity() > 8192) data = StringBuilder() else data.setLength(0)
                pending = false
                if (!consume(frame)) return
            }
        }
        // An unterminated frame is not a confirmed event.
        if (pending) throw ModelRequestException(ModelFailure.INCOMPLETE, transportInterrupted = true)
    }

    private const val DATA = "data:"
}
