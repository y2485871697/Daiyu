package app.daiyu.android

import android.graphics.Bitmap
import app.daiyu.android.media.video.VideoAttachmentException
import app.daiyu.android.media.video.VideoAttachmentFailure
import app.daiyu.android.media.video.VideoThumbnailCache
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Separate from the timed replay. Both waiters must exit BEFORE the decoder is released. */
internal fun checkThumbnailQueue(parent: File) {
    val root = File(parent, "queue-check-${UUID.randomUUID()}")
    check(root.mkdir())
    val workers = Executors.newFixedThreadPool(2)
    val holding = CountDownLatch(1)
    val release = CountDownLatch(1)
    val key = "a".repeat(64)
    try {
        val first = workers.submit<Unit> {
            VideoThumbnailCache(root).loadDerivative(key, 96, { false }) {
                holding.countDown()
                check(release.await(20, SECONDS))
                Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
            }.recycle()
        }
        check(holding.await(5, SECONDS))
        for (interrupt in listOf(false, true)) {
            val waiting = CountDownLatch(1)
            val revoked = AtomicBoolean()
            val worker = AtomicReference<Thread>()
            val second = workers.submit<Unit> {
                worker.set(Thread.currentThread())
                try {
                    VideoThumbnailCache(root).loadDerivative(key, 96, {
                        waiting.countDown(); revoked.get()
                    }) { error("cancelled_decode") }.recycle()
                    error("cancelled_hit")
                } catch (e: VideoAttachmentException) {
                    check(e.failure == VideoAttachmentFailure.CANCELLED)
                    check(Thread.currentThread().isInterrupted == interrupt)
                } finally { Thread.interrupted() }
            }
            check(waiting.await(5, SECONDS))
            if (interrupt) worker.get().interrupt() else revoked.set(true)
            second.get(5, SECONDS)
            check(!first.isDone)
        }
        release.countDown()
        first.get(5, SECONDS)
        checkCoverRevocation()
        workers.submit<Unit> {
            VideoThumbnailCache(root).loadDerivative(key, 96, { false }) { error("missing_cover") }.recycle()
        }.get(5, SECONDS)
    } finally {
        release.countDown()
        workers.shutdownNow()
        check(workers.awaitTermination(10, SECONDS))
        check(root.deleteRecursively())
    }
}

// A late worker cannot strand the next cover or publish after cancellation.
private fun checkCoverRevocation() {
    val decoder = app.daiyu.android.media.video.VideoCoverDecoder
    val started = CountDownLatch(1)
    val release = CountDownLatch(1)
    val late = AtomicReference<Bitmap>()
    try {
        try {
            decoder.await({ started.count == 0L }, 3000L, {}) {
                started.countDown()
                check(release.await(10, SECONDS))
                Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888).also { late.set(it) }
            }
            error("late frame delivered")
        } catch (failure: VideoAttachmentException) {
            check(failure.failure == VideoAttachmentFailure.CANCELLED)
        }
        decoder.await({ false }, 3000L, {}) {
            Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
        }.recycle()
    } finally { release.countDown() }
    val start = System.nanoTime()
    while (late.get()?.isRecycled != true) {
        check(System.nanoTime() - start < SECONDS.toNanos(5))
        Thread.sleep(10L)
    }
}
