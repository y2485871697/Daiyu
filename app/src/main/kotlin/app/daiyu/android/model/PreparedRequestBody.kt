package app.daiyu.android.model

import app.daiyu.android.media.ImageAttachmentException
import app.daiyu.android.media.ImageAttachmentFailure
import app.daiyu.android.memory.Dmr
import app.daiyu.android.memory.DmrArea
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedWriter
import java.io.OutputStreamWriter
import java.io.Closeable
import java.io.File
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import java.io.FilterOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID

/** A typed, run-local placeholder. Only the exact plan may resolve it; it is never persisted. */
internal class StreamingMedia(val bytes: Long, val sha256: String, val open: () -> InputStream) {
    val token = "daiyu-media-${UUID.randomUUID()}"
    fun writeBase64(output: OutputStream, cancelled: () -> Boolean) = writeBase64(output, Dmr.owner(), cancelled)

    internal fun writeBase64(output: OutputStream, owner: Long, cancelled: () -> Boolean) {
        val size = Dmr.chunkBytes(48 * 1024)
        Dmr.track(DmrArea.REQUEST, size.toLong(), owner).use { encode(output, size, cancelled) }
    }

    private fun encode(output: OutputStream, size: Int, cancelled: () -> Boolean) {
        val digest = MessageDigest.getInstance("SHA-256")
        var copied = 0L
        val encoder = Base64.getEncoder().wrap(object : FilterOutputStream(output) {
            override fun write(buffer: ByteArray, offset: Int, length: Int) { out.write(buffer, offset, length) }
            override fun close() { flush() }
        })
        encoder.use { encoded -> open().use { input ->
            val buffer = ByteArray(size)
            while (true) {
                checkRequestCancellation(cancelled)
                var count = input.read(buffer)
                if (count < 0) break
                if (count == 0) {
                    val next = input.read()
                    if (next < 0) break
                    buffer[0] = next.toByte(); count = 1
                }
                copied = Math.addExact(copied, count.toLong())
                if (copied > bytes) throw ImageAttachmentException(ImageAttachmentFailure.CORRUPT)
                digest.update(buffer, 0, count)
                encoded.write(buffer, 0, count)
            }
        } }
        if (copied != bytes || requestHex(digest.digest()) != sha256) throw ImageAttachmentException(ImageAttachmentFailure.CORRUPT)
        checkRequestCancellation(cancelled)
    }
}

/** The exact bounded POST is frozen on disk before connection/approval, not as a giant heap array.
 * Android/POSIX unlinks its pathname before writing; Windows uses delete-on-close.
 * close releases the only retained descriptor. */
internal class PreparedRequestBody private constructor(
    private val source: FileChannel,
    val size: Int,
    val sha256: String,
    private val owner: Long,
) : Closeable {
    @Synchronized fun writeTo(output: OutputStream, cancelled: () -> Boolean) {
        source.position(0)
        val input = Channels.newInputStream(source)
        val chunk = Dmr.chunkBytes(minOf(64 * 1024, size))
        Dmr.track(DmrArea.REQUEST, chunk.toLong(), owner).use {
            val buffer = ByteArray(chunk)
            var copied = 0
            while (true) {
                checkRequestCancellation(cancelled)
                val count = input.read(buffer)
                if (count < 0) break
                output.write(buffer, 0, count); copied += count
            }
            check(copied == size)
        }
    }
    override fun close() = source.close()
    override fun toString() = "PreparedRequestBody(<payload redacted>)"

    companion object {
        fun prepare(request: JSONObject, media: Collection<StreamingMedia>, cancelled: () -> Boolean): PreparedRequestBody =
            prepareBound(request, media, false, cancelled)

        internal fun prepareBound(request: JSONObject, media: Collection<StreamingMedia>, arkImage: Boolean,
            cancelled: () -> Boolean): PreparedRequestBody {
            checkRequestCancellation(cancelled)
            val tokens = media.associateBy { it.token }
            require(tokens.size == media.size)
            val used = mutableSetOf<String>()
            val path = File.createTempFile("daiyu-request-", ".pending")
            var retained: FileChannel? = null
            var transferred = false
            try {
                val input = FileChannel.open(path.toPath(), StandardOpenOption.READ,
                    StandardOpenOption.WRITE, StandardOpenOption.DELETE_ON_CLOSE).also { retained = it }
                Channels.newOutputStream(input).let { destination ->
                    if (File.separatorChar != '\\') {
                        check(!path.exists() || path.delete()) { "Cannot unlink private request spool" }
                    }
                    val digest = MessageDigest.getInstance("SHA-256")
                    var count = 0L
                    val output = object : OutputStream() {
                        override fun write(value: Int) = write(byteArrayOf(value.toByte()), 0, 1)
                        override fun write(buffer: ByteArray, offset: Int, length: Int) {
                            checkRequestCancellation(cancelled)
                            count += length
                            if (count > ImageRequestPreflight.MAX_REQUEST_BYTES) {
                                throw ImageAttachmentException(ImageAttachmentFailure.TOO_LARGE)
                            }
                            digest.update(buffer, offset, length)
                            destination.write(buffer, offset, length)
                        }
                    }
                    val owner = Dmr.owner()
                    val budget = Dmr.chunkBytes(32 * 1024)
                    // The request lives on disk, not on the heap. Charge the live writer and
                    // bounded quoting workspace only; neither survives into an approval wait.
                    Dmr.track(DmrArea.REQUEST, 8192L + budget + budget / 2, owner).use {
                        val writer = BufferedWriter(OutputStreamWriter(output, Charsets.UTF_8), (budget / 4).coerceAtLeast(2))
                        object : ModelJson(budget / 4) {
                            override fun checkActive() = checkRequestCancellation(cancelled)
                            override fun append(text: String, start: Int, end: Int) {
                                writer.write(text, start, end - start)
                            }
                            override fun mediaField(parent: Any, key: String?, inherited: Boolean): Boolean {
                                if (tokens.isEmpty()) return false
                                if (parent is JSONArray) return arkImage && inherited && parent === request.optJSONArray("image")
                                if (arkImage && parent === request && key == "image") return true
                                val node = parent as JSONObject
                                return when (node.optString("type")) {
                                    "input_image" -> key == "image_url"
                                    "input_audio" -> key == "audio_url"
                                    "input_video" -> key == "video_url"
                                    "base64" -> key == "data" && node.optString("media_type").startsWith("image/")
                                    else -> (key == "url" && node.length() == 1) ||
                                        (key == "data" && node.length() == 2 &&
                                            (node.optString("format") in DirectMediaRoute.audioFormats.values ||
                                                node.optString("mimeType").let { it.startsWith("video/") || it.startsWith("audio/") }))
                                }
                            }
                            override fun media(value: String): Boolean {
                                // An inline data URL can itself be very large. Only slice a
                                // suffix the size of an opaque token, never a base64 payload.
                                val at = value.indexOf("base64,").let { if (it < 0) 0 else it + 7 }
                                if (value.length - at != tokens.keys.first().length) return false
                                val token = value.substring(at)
                                val source = tokens[token] ?: return false
                                require(used.add(token)) { "Duplicate attachment placeholder" }
                                writer.write("\"")
                                if (at != 0) writer.write(value, 0, at)
                                writer.flush()
                                source.writeBase64(output, owner, cancelled)
                                writer.write("\"")
                                return true
                            }
                        }.write(request)
                        writer.flush()
                    }
                    require(used == tokens.keys) { "Frozen attachments were removed from the request" }
                    input.force(true)
                    checkRequestCancellation(cancelled)
                    return PreparedRequestBody(input, count.toInt(), requestHex(digest.digest()), owner).also { transferred = true }
                }
            } finally {
                if (!transferred) {
                    try { retained?.close() }
                    finally { if (path.exists()) path.delete() }
                }
            }
        }
    }
}

private fun checkRequestCancellation(cancelled: () -> Boolean) {
    if (cancelled() || Thread.currentThread().isInterrupted) throw InterruptedException()
}
private fun requestHex(bytes: ByteArray) = bytes.toHexString()
