package app.daiyu.android.attachments

import java.io.InputStream
import java.io.OutputStream
import java.io.IOException
import java.util.concurrent.CancellationException

/** Bounded streaming copy; the caller publishes only after the complete stream has closed. */
internal fun copyOpenedFile(input: InputStream, output: OutputStream, limit: Long,
    beforeWrite: (Long) -> Unit = {}, progress: (Long) -> Unit = {}, cancelled: () -> Boolean): Long {
    require(limit >= 0)
    val buffer = ByteArray(32 * 1024)
    var total = 0L
    while (true) {
        if (cancelled()) throw CancellationException("attachment_cancelled")
        val count = input.read(buffer, 0, minOf(buffer.size.toLong() - 1, limit - total).toInt() + 1)
        if (count < 0) return total
        if (count == 0) continue
        if (count.toLong() > limit - total) throw IOException("attachment_too_large")
        if (cancelled()) throw CancellationException("attachment_cancelled")
        beforeWrite(total + count)
        output.write(buffer, 0, count)
        total += count
        progress(total)
    }
}

internal class InsufficientAttachmentSpace : IOException("attachment_space_low")

/** Re-sample available storage at least every MiB, including for providers with no declared size. */
internal class AttachmentSpace(private val usable: () -> Long) {
    private var nextCheck = 0L
    private var written = 0L
    fun beforeWrite(end: Long) {
        if (end > nextCheck) {
            val free = usable() - 64L * 1024 * 1024
            if (free < end - written) throw InsufficientAttachmentSpace()
            nextCheck = written + minOf(free, 1024L * 1024)
        }
        written = end
    }
}
