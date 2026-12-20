package app.daiyu.android.storage

import app.daiyu.android.timeline.ArchiveRevisions
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import org.junit.Assert.*
import org.junit.Test

class ChatIsolationTest {
    @Test fun timelineWritesAreScopedAndEvictionCannotReviveOldReads() {
        val revisions = ArchiveRevisions(2)
        val empty = revisions.read("a")
        revisions.changed("b")
        assertEquals(empty, revisions.read("a"))
        revisions.changed("a")
        val current = revisions.read("a")
        revisions.changed("b")
        assertEquals(current, revisions.read("a"))
        revisions.changed("c")
        assertTrue(revisions.read("a") > current)
    }

    @Test fun preparedOwnersAreBoundedFifoAndReleaseAfterFailure() {
        val pool = Executors.newFixedThreadPool(4)
        val gate = CheckpointPreparation(2)
        val concurrency = CountDownLatch(2)
        val release = CountDownLatch(1)
        val order = java.util.Collections.synchronizedList(mutableListOf<Int>())
        fun waitQueued(n: Int) {
            val deadline = System.nanoTime() + SECONDS.toNanos(5)
            while (gate.queued() != n && System.nanoTime() < deadline) Thread.yield()
            assertEquals(n, gate.queued())
        }
        try {
            val first = pool.submit {
                try { gate.run("a", true) {
                    concurrency.countDown(); check(release.await(10, SECONDS)); order.add(1)
                    throw IllegalArgumentException("discard plan")
                } } catch (_: IllegalArgumentException) { }
            }
            val other = pool.submit { gate.run("b", false) {
                concurrency.countDown(); check(release.await(10, SECONDS))
            } }
            assertTrue(concurrency.await(5, SECONDS))
            val second = pool.submit { gate.run("a", true) { order.add(2) } }
            waitQueued(1)
            val third = pool.submit { gate.run("a", false) { order.add(3) } }
            waitQueued(2)
            release.countDown()
            listOf(first, second, third, other).forEach { it.get(5, SECONDS) }
            assertEquals(listOf(1, 2, 3), order)
            assertEquals(0, gate.queued())
        } finally { release.countDown(); pool.shutdownNow() }
    }
}
