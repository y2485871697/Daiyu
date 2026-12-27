package app.daiyu.android

import app.daiyu.android.ReplyVideoLoad.Phase
import app.daiyu.android.ReplyVideoLoad.Reason
import app.daiyu.android.ReplyVideoLoad.Failure
import app.daiyu.android.media.video.AndroidVideoInspector
import app.daiyu.android.media.video.VideoAttachmentLimits
import app.daiyu.android.media.video.VideoMetadata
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
import okhttp3.Dns
import okhttp3.Request
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** One explicitly tapped result, never a provider POST. Only a verified private file reaches playback. */
internal object GeneratedReplyVideo {
    internal fun copyBounded(input: InputStream, output: OutputStream, limit: Int, load: ReplyVideoLoad? = null, cancelled: () -> Boolean) {
        require(limit in 1..GenerationRequestPlan.MAX_VIDEO_BYTES)
        var remaining = limit
        val buffer = ByteArray(32 * 1024)
        while (true) {
            check(!cancelled())
            load?.phase = Phase.READ
            val count = input.read(buffer, 0, minOf(buffer.size, remaining + 1))
            if (count < 0) break
            if (count > remaining) throw Failure(Reason.OVERSIZE)
            if (count == 0) throw Failure(Reason.READ)
            load?.phase = Phase.WRITE
            output.write(buffer, 0, count)
            remaining -= count
            load?.written = (limit - remaining).toLong()
        }
        if (remaining == limit) throw Failure(Reason.EMPTY)
    }

    private suspend fun download(url: String, file: File, load: ReplyVideoLoad) = suspendCancellableCoroutine<Unit> { result ->
        load.phase = Phase.ADDRESS
        val host = GenerationPublicNetworkHttp.checkedHost(url)
        // Same single system lookup inside the existing pinned public DNS policy, no pre-resolution.
        val resolver = object : Dns {
            override fun lookup(hostname: String) = Dns.SYSTEM.lookup(hostname).also { load.resolved = it.isNotEmpty() }
        }
        val client = GenerationPublicNetworkHttp.clientFor(host, resolver, isCancelled = { !result.isActive },
            closeRejectedResponse = { response ->
                // The network interceptor rejects non-2xx before execute() returns.
                try { load.headers(response.code, response.header("Content-Type")) }
                finally { GenerationResponseClose(response).close() }
            })
        val request = Request.Builder().url(url).get().header("Accept-Encoding", "identity").build()
        val call = client.newCall(request)
        result.invokeOnCancellation { call.cancel() }
        try {
            load.phase = Phase.CONNECT
            call.execute().use { response ->
                load.headers(response.code, response.header("Content-Type"))
                if (response.code != 200) throw GenerationHttpStatusException(response.code)
                if (response.header("Content-Encoding")?.equals("identity", true) == false) throw Failure(Reason.ENCODING)
                val body = response.body ?: throw Failure(Reason.EMPTY)
                val limit = GenerationRequestPlan.MAX_VIDEO_BYTES
                load.declared = body.contentLength()
                if (load.declared > limit) throw Failure(Reason.OVERSIZE)
                load.phase = Phase.WRITE
                file.outputStream().use {
                    copyBounded(body.byteStream(), it, limit, load) { !result.isActive }
                    load.phase = Phase.WRITE
                }
                if (load.declared >= 0 && file.length() != load.declared) throw Failure(Reason.INCOMPLETE)
                load.phase = Phase.READ
            }
            result.resume(Unit)
        } catch (error: Exception) {
            result.resumeWithException(load.classify(error))
        } finally {
            call.cancel()
            client.connectionPool.evictAll()
        }
    }

    suspend fun stage(directory: File, source: GeneratedVideoSource, show: suspend (ChatMediaPreviewItem, VideoMetadata, Int?) -> Unit) =
        stageFile(directory, { file, load -> download(source.uri.toString(), file, load) }, show)

    suspend fun stageFile(directory: File, fetch: suspend (File, ReplyVideoLoad) -> Unit,
        show: suspend (ChatMediaPreviewItem, VideoMetadata, Int?) -> Unit) = withContext(Dispatchers.IO) {
            val job = currentCoroutineContext()
            val load = ReplyVideoLoad()
            var temporary: File? = null
            try {
                val file = File.createTempFile("reply-video-", ".media", directory)
                temporary = file
                job.ensureActive()
                fetch(file, load)
                load.phase = Phase.VERIFY
                val inspector = AndroidVideoInspector { load.inspection = it }
                val info = inspector.inspect(file,
                    VideoAttachmentLimits(maxVideoBytes = GenerationRequestPlan.MAX_VIDEO_BYTES.toLong())) { !job.isActive }
                load.phase = Phase.PREVIEW
                val name = "代鱼视频.${GenerationVideoCodec.extensionForMime(info.mime)}"
                val item = ChatMediaPreviewItem(UUID.randomUUID().toString(), info.mime, name, loadImage = { null },
                    openOriginal = {
                        job.ensureActive()
                        ChatMediaPreviewOriginal(file.inputStream(), info.mime, name)
                    })
                job.ensureActive()
                load.record(null, info, inspector.rotationDegrees)
                withContext(Dispatchers.Main) { show(item, info, inspector.rotationDegrees) }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                job.ensureActive()
                val failure = load.classify(error)
                load.record(failure.reason)
                throw failure
            } finally {
                temporary?.delete()
            }
        }
}
