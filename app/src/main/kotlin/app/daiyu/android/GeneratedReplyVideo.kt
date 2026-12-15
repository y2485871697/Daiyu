package app.daiyu.android

import app.daiyu.android.media.video.AndroidVideoInspector
import app.daiyu.android.media.video.VideoAttachmentLimits
import app.daiyu.android.model.generation.GenerationRequestPlan
import app.daiyu.android.model.generation.GenerationVideoCodec
import app.daiyu.android.ui.media.ChatMediaPreviewItem
import app.daiyu.android.ui.media.ChatMediaPreviewOriginal
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Request
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** One explicitly tapped result, never a provider POST. Only a verified private file reaches playback. */
internal object GeneratedReplyVideo {
    internal fun copyBounded(input: InputStream, output: OutputStream, limit: Int, cancelled: () -> Boolean) {
        require(limit in 1..GenerationRequestPlan.MAX_VIDEO_BYTES)
        var remaining = limit
        val buffer = ByteArray(32 * 1024)
        while (true) {
            check(!cancelled())
            val count = input.read(buffer, 0, minOf(buffer.size, remaining + 1))
            if (count < 0) break
            require(count in 1..remaining)
            output.write(buffer, 0, count)
            remaining -= count
        }
        require(remaining < limit)
    }

    private suspend fun download(url: String, file: File) = suspendCancellableCoroutine<Unit> { result ->
        val host = GenerationPublicNetworkHttp.checkedHost(url)
        val client = GenerationPublicNetworkHttp.clientFor(host, isCancelled = { !result.isActive })
        val request = Request.Builder().url(url).get().header("Accept-Encoding", "identity").build()
        val call = client.newCall(request)
        result.invokeOnCancellation { call.cancel() }
        try {
            call.execute().use { response ->
                require(response.code == 200)
                require(response.header("Content-Encoding").let { it == null || it.equals("identity", true) })
                val body = requireNotNull(response.body)
                val limit = GenerationRequestPlan.MAX_VIDEO_BYTES
                require(body.contentLength() <= limit)
                file.outputStream().use { copyBounded(body.byteStream(), it, limit) { !result.isActive } }
                if (body.contentLength() >= 0) require(file.length() == body.contentLength())
            }
            result.resume(Unit)
        } catch (_: Exception) {
            result.resumeWithException(java.io.IOException("video_unavailable"))
        } finally {
            call.cancel()
            client.connectionPool.evictAll()
        }
    }

    suspend fun stage(directory: File, source: GeneratedVideoSource, show: suspend (ChatMediaPreviewItem, Float) -> Unit) =
        withContext(Dispatchers.IO) {
            val file = File.createTempFile("reply-video-", ".media", directory)
            try {
                val job = currentCoroutineContext()
                job.ensureActive()
                download(source.uri.toString(), file)
                val info = AndroidVideoInspector().inspect(file,
                    VideoAttachmentLimits(maxVideoBytes = GenerationRequestPlan.MAX_VIDEO_BYTES.toLong())) { !job.isActive }
                val name = "代鱼视频.${GenerationVideoCodec.extensionForMime(info.mime)}"
                val item = ChatMediaPreviewItem(UUID.randomUUID().toString(), info.mime, name, loadImage = { null },
                    openOriginal = {
                        job.ensureActive()
                        ChatMediaPreviewOriginal(file.inputStream(), info.mime, name)
                    })
                withContext(Dispatchers.Main) { show(item, info.width.toFloat() / info.height) }
            } finally {
                file.delete()
            }
        }
}
