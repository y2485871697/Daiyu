package app.daiyu.android.memory

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class DmrBookTest {
    @Test fun racingCachesCannotSpendTheSameLastBudget() {
        val book = DmrBook(12000)
        book.record(true)
        val pool = Executors.newFixedThreadPool(8)
        val go = CountDownLatch(1)
        try {
            val pending = List(40) { i -> pool.submit<DmrLease?> {
                go.await(); book.cache(if (i % 2 == 0) DmrArea.IMAGE else DmrArea.PAGE, 100L)
            } }
            go.countDown()
            val admitted = pending.mapNotNull { it.get(10, TimeUnit.SECONDS) }
            assertEquals(10, admitted.size)
            val rows = checkNotNull(book.snapshot()).current
            assertEquals(1000L, DmrArea.entries.sumOf { rows[it.ordinal * DmrTrace.AREA_WIDTH + 1] })
            admitted.forEach { it.close() }
            checkNotNull(book.cache(DmrArea.MARKDOWN, 1000L)).close()
        } finally { go.countDown(); pool.shutdownNow() }
    }
    @Test fun highPressureNeverDeniesMandatoryWorkAndRecoversGradually() {
        val book = DmrBook(12000)
        book.sample(1, 11999)
        assertEquals(2, book.level)
        assertNull(book.cache(DmrArea.IMAGE, 1))
        book.track(DmrArea.HISTORY, 4096).use { it.resize(9000) }
        for (t in 2L..4L) book.sample(t, 1000)
        assertEquals(1, book.level)
        book.sample(3, 11999)
        for (t in 5L..7L) book.sample(t, 1000)
        assertEquals(0, book.level)
        book.heartbeat(42); book.heartbeat(48)
        assertEquals(1, book.level)
    }
    @Test fun sharedChargeAndPeakSurviveOwnerRetirement() {
        val book = DmrBook(12000)
        book.record(true)
        val writer = book.track(DmrArea.HISTORY, 700, 12)
        val reader = writer.share()
        writer.close(); writer.close()
        book.sample(1, 9000)
        assertEquals(700L, checkNotNull(book.snapshot()).current[0])
        reader.close()
        val snapshot = checkNotNull(book.snapshot())
        assertEquals(700L, snapshot.peak[0]); assertEquals(0L, snapshot.current[0])
        assertEquals(12L, snapshot.peak[7]); assertEquals(0, book.bulkReaders)
        book.record(false)
        assertNull(book.snapshot())
    }
    @Test fun capAndWrapNeverBlockRequiredWorkOrMixEpochs() {
        val book = DmrBook(12000, 1)
        book.record(true)
        book.track(DmrArea.SQL, 123).use {
            repeat(512) { book.track(DmrArea.STREAM, 2048).close() }
            val data = checkNotNull(book.snapshot())
            assertEquals(512L, data.header[4])
            assertEquals(DmrTrace.WIDTH * DmrTrace.ROWS, data.events.size)
            assertEquals(513L, data.events[data.events.size - DmrTrace.WIDTH])
            book.record(true)
            assertNull(book.snapshot())
        }
        assertEquals(0L, checkNotNull(book.snapshot()).header[4])
    }
    @Test fun unconfirmedOwnerRemainsVisibleWhenItsReaderExits() {
        val book = DmrBook(12000)
        book.record(true)
        val installed = book.track(DmrArea.TASK, 400, 13)
        installed.share().use {
            installed.mark(DmrReason.SLICE)
            val row = checkNotNull(book.snapshot()).holds
            assertEquals(400L, row[2]); assertEquals(2L, row[3])
        }
        installed.mark(DmrReason.UNCONFIRMED)
        val row = checkNotNull(book.snapshot()).holds
        assertEquals(13L, row[1]); assertEquals(1L, row[3])
        assertTrue(row[5] >= row[4]); assertEquals(DmrReason.UNCONFIRMED.ordinal.toLong(), row[7])
        installed.close()
        assertTrue(checkNotNull(book.snapshot()).holds.isEmpty())
    }

    @Test fun reusedWorkerDoesNotInheritFailedSlice() {
        val outer = Dmr.owner()
        val run = DmrRun()
        run.install(10)
        try {
            Dmr.asOwner(outer) {
                assertThrows(IllegalStateException::class.java) {
                    run.slice {
                        assertEquals(run.owner, Dmr.currentOwner())
                        error("slice")
                    }
                }
                assertEquals(outer, Dmr.currentOwner())
            }
            assertEquals(0L, Dmr.currentOwner())
        } finally { run.close() }
    }
}
