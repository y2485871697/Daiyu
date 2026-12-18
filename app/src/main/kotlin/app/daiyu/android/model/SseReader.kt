package app.daiyu.android.model

import java.io.BufferedReader
import app.daiyu.android.domain.ModelRequestException
import app.daiyu.android.domain.ModelFailure

object SseReader {
    fun read(reader:BufferedReader, consume:(String)->Boolean) = read(reader, null, consume = consume)

    internal fun read(reader: BufferedReader, beforeBlockingRead: (() -> Unit)?,
        frameLimit: Int = 1_048_576, consume: (String) -> Boolean) {
        val trace = (reader as? ProviderRequestTrace.Reader)?.trace
        val data=StringBuilder()
        var firstCharacter = true
        var skipLf = false
        fun boundedLine(): String? {
            val line = StringBuilder()
            trace?.reading()
            while (true) {
                if (beforeBlockingRead != null && !reader.ready()) beforeBlockingRead()
                val next = reader.read()
                if (next == -1) return if (line.isEmpty()) null else line.toString()
                if (firstCharacter) {
                    firstCharacter = false
                    if (next == 0xFEFF) continue
                }
                if (skipLf) {
                    skipLf = false
                    if (next == '\n'.code) continue
                }
                if (next == '\r'.code) { skipLf = true; return line.toString() }
                if (next == '\n'.code) return line.toString()
                if (line.length == frameLimit) {
                    trace?.streamStage = app.daiyu.android.domain.ModelStreamStage.SSE_FRAME
                    trace?.streamIssue = app.daiyu.android.domain.ModelStreamIssue.CONTENT_LIMIT
                    throw ModelRequestException(ModelFailure.PROTOCOL)
                }
                line.append(next.toChar())
            }
        }
        while(true) {
            val line=boundedLine()
            if (line == null) { trace?.endOfStream(data.isNotEmpty()); break }
            if(line.isEmpty()) {
                if(data.isNotEmpty()) {trace?.frameReceived();if (!consume(data.toString().removeSuffix("\n"))) return;data.setLength(0)}
            } else if(line.startsWith("data:")) {
                val value=line.substring(5).removePrefix(" ")
                if(data.length+value.length>frameLimit) {
                    trace?.streamStage = app.daiyu.android.domain.ModelStreamStage.SSE_FRAME
                    trace?.streamIssue = app.daiyu.android.domain.ModelStreamIssue.CONTENT_LIMIT
                    throw ModelRequestException(ModelFailure.PROTOCOL)
                }
                data.append(value).append('\n')
            } else if (line.startsWith(':')) trace?.videoChat?.comment()
        }
        // An unterminated frame is not a confirmed event.
        if(data.isNotEmpty()) throw ModelRequestException(ModelFailure.INCOMPLETE, transportInterrupted = true)
    }
}
