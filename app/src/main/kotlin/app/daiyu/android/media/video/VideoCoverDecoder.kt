package app.daiyu.android.media.video

import android.graphics.Bitmap
import android.os.ParcelFileDescriptor
import java.io.FileInputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Never interrupt the platform frame retriever. The worker owns a duplicate of the
 * verified descriptor, not a path, controller, chat, caller's lease or cache lock.
 * At most two native calls, no backlog; only the caller may publish a result. */
internal object VideoCoverDecoder {
    private val pool = ThreadPoolExecutor(0, 2, 15, TimeUnit.SECONDS, SynchronousQueue<Runnable>(),
        java.util.concurrent.ThreadFactory { task -> Thread(task, "video-cover").apply { isDaemon = true } })

    fun decode(original: FileInputStream, reference: MessageVideoReference, edge: Int,
        cancelled: () -> Boolean): Bitmap {
        checkVideoCancellation(cancelled)
        val fd = ParcelFileDescriptor.dup(original.fd)
        return await(cancelled, 3000L, { fd.close() }) { revoked ->
            ParcelFileDescriptor.AutoCloseInputStream(fd).use { stream ->
                decodeVideoThumbnail(stream, reference, edge, revoked)
            }
        }
    }

    private class Result {
        val done = CountDownLatch(1)
        @Volatile var revoked = false
        private var value: Bitmap? = null
        private var failure: Exception? = null
        @Synchronized fun finish(image: Bitmap?, error: Exception?) {
            if (revoked) image?.recycle() else { value = image; failure = error }
            done.countDown()
        }
        @Synchronized fun take(): Bitmap {
            failure?.let { throw it }
            val image = value ?: videoFail(VideoAttachmentFailure.PREVIEW_UNAVAILABLE)
            value = null
            return image
        }
        @Synchronized fun revoke() { revoked = true; value?.recycle(); value = null }
    }

    internal fun await(cancelled: () -> Boolean, timeoutMs: Long, rejected: () -> Unit,
        decode: (() -> Boolean) -> Bitmap): Bitmap {
        val result = Result()
        try {
            pool.execute {
                var image: Bitmap? = null
                var error: Exception? = null
                try { image = decode { result.revoked } }
                catch (e: Exception) { error = e }
                finally { result.finish(image, error) }
            }
        } catch (_: RejectedExecutionException) {
            rejected(); videoFail(VideoAttachmentFailure.PREVIEW_UNAVAILABLE)
        } catch (failure: Throwable) { rejected(); throw failure }
        try {
            val start = System.nanoTime()
            val budget = TimeUnit.MILLISECONDS.toNanos(timeoutMs)
            while (true) {
                checkVideoCancellation(cancelled)
                val left = budget - (System.nanoTime() - start)
                if (left <= 0L) videoFail(VideoAttachmentFailure.PREVIEW_UNAVAILABLE)
                if (result.done.await(minOf(left, 50_000_000L), TimeUnit.NANOSECONDS)) break
            }
            checkVideoCancellation(cancelled)
            return result.take()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            videoFail(VideoAttachmentFailure.CANCELLED)
        } finally { result.revoke() }
    }
}
