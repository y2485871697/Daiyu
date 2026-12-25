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
            awaitQueued(gate, 1)
            val third = pool.submit { gate.run("a", false) { order.add(3) } }
            awaitQueued(gate, 2)
            release.countDown()
            listOf(first, second, third, other).forEach { it.get(5, SECONDS) }
            assertEquals(listOf(1, 2, 3), order)
            assertEquals(0, gate.queued())
        } finally { release.countDown(); pool.shutdownNow() }
    }

    @Test fun visibleStreamPaysEveryBypassAndCannotJumpItsOwnOlderTicket() {
        val gate = CheckpointPreparation(1)
        val pool = Executors.newFixedThreadPool(6)
        val order = java.util.Collections.synchronizedList(mutableListOf<Int>())
        val tickets = listOf("a", "b", "c", "b", "d", "e")
        try {
            val futures = gate.run("busy", false) {
                tickets.mapIndexed { i, owner ->
                    val future = pool.submit<Unit> {
                        gate.run(owner, false, visible = i >= 2) { order.add(i) }
                    }
                    awaitQueued(gate, i + 1)
                    future
                }
            }
            futures.forEach { it.get(5, SECONDS) }
            // c goes first, then a. The later b cannot promote or pass the earlier b.
            assertEquals(listOf(2, 0, 4, 1, 3, 5), order)
            assertEquals(0, gate.queued())
        } finally { pool.shutdownNow() }
    }

    @Test fun visibleTicketNeverCrossesAnInitialFrameWaitingOnAnotherOwner() {
        val gate = CheckpointPreparation(2)
        val pool = Executors.newFixedThreadPool(3)
        val order = java.util.Collections.synchronizedList(mutableListOf<Int>())
        try {
            val futures = gate.run("framing", true) {
                val first = pool.submit { gate.run("same", true) { order.add(1) } }
                awaitQueued(gate, 1)
                val later = pool.submit { gate.run("same", false, visible = true) { order.add(2) } }
                awaitQueued(gate, 2)
                pool.submit { gate.run("other", false) { order.add(0) } }.get(5, SECONDS)
                assertEquals(listOf(0), order)
                listOf(first, later)
            }
            futures.forEach { it.get(5, SECONDS) }
            assertEquals(listOf(0, 1, 2), order)
        } finally { pool.shutdownNow() }
    }

    private fun awaitQueued(gate: CheckpointPreparation, n: Int) {
        val deadline = System.nanoTime() + SECONDS.toNanos(5)
        while (gate.queued() != n && System.nanoTime() < deadline) Thread.yield()
        assertEquals(n, gate.queued())
    }
}
