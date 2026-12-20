package app.daiyu.android.model

import java.io.File
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import java.security.MessageDigest

internal class MediaFilesUnsupported(val audio: Boolean) : Exception()

/** A mutable document must not be sent before its length and digest have been verified.
 * Keep the exact verified bytes on a single unlinked descriptor, never in the conversation. */
internal fun <T> withVerifiedMedia(source: StreamingMedia, active: () -> Unit, send: (StreamingMedia) -> T): T {
    require(source.bytes in 1..DirectMediaRoute.MAX_BYTES)
    active()
    val path = File.createTempFile("daiyu-media-", ".pending")
    try {
        FileChannel.open(path.toPath(), StandardOpenOption.READ, StandardOpenOption.WRITE,
            StandardOpenOption.DELETE_ON_CLOSE).use { channel ->
            if (File.separatorChar != '\\') check(!path.exists() || path.delete())
            val output = Channels.newOutputStream(channel)
            val digest = MessageDigest.getInstance("SHA-256")
            var total = 0L
            source.open().use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    active()
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (count == 0) throw DirectSourceUnavailable()
                    total += count
                    if (total > source.bytes) throw DirectSourceUnavailable()
                    digest.update(buffer, 0, count)
                    output.write(buffer, 0, count)
                }
            }
            val hash = digest.digest().joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
            if (total != source.bytes || hash != source.sha256) throw DirectSourceUnavailable()
            active()
            channel.position(0)
            return send(StreamingMedia(source.bytes, hash) { Channels.newInputStream(channel) })
        }
    } finally { if (path.exists()) path.delete() }
}
