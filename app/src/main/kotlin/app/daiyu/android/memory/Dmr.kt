package app.daiyu.android.memory

import java.io.Closeable
import java.lang.ref.ReferenceQueue
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicLong

// Append only: ordinals are part of the working-set flight record.
internal enum class DmrArea { HISTORY, RECEIPT, CONTEXT, SQL, REQUEST, STREAM, CHECKPOINT, PAGE, MARKDOWN, IMAGE, TASK }

/** Operation boundaries only. No requests, SQL transactions or UI callbacks are owned here.
 * A pressure decision can change a scratch size or optional retention, never correctness. */
internal object Dmr {
    private val runtime = Runtime.getRuntime()
    private val book = DmrBook(runtime.maxMemory())
    private val nextSample = AtomicLong(Long.MIN_VALUE)
    private val sequence = AtomicLong()
    fun owner(): Long = sequence.incrementAndGet()
    // Executor threads are reused. Never inherit an earlier slice or hold its object graph.
    private val current = ThreadLocal<Long>()
    fun currentOwner() = current.get() ?: 0L
    fun <T> asOwner(id: Long, work: () -> T): T {
        val before = current.get()
        current.set(id)
        try { return work() } finally { if (before == null) current.remove() else current.set(before) }
    }

    // One sample per process per interval, not per reader. No ART query under the book lock.
    fun pressure(): Int {
        val now = System.nanoTime()
        val due = nextSample.get()
        if (now >= due && nextSample.compareAndSet(due, now + 200_000_000L)) {
            book.sample(now, runtime.totalMemory() - runtime.freeMemory())
        }
        return book.level
    }

    fun chunkBytes(max: Int): Int {
        require(max > 0)
        val level = pressure()
        val cap = when {
            level == 2 || book.bulkReaders >= 8 -> 8 * 1024
            level == 1 || book.bulkReaders >= 3 -> 32 * 1024
            else -> max
        }
        return minOf(max, cap)
    }

    fun track(area: DmrArea, bytes: Long, owner: Long = currentOwner()): DmrLease {
        pressure()
        return book.track(area, bytes, owner)
    }
    fun cache(area: DmrArea, bytes: Long, owner: Long = currentOwner()): DmrLease? {
        pressure()
        return book.cache(area, bytes, owner)
    }
    fun observe(area: DmrArea, bytes: Long, owner: Long = currentOwner()) {
        if (bytes >= 64 * 1024L && book.recording) book.observe(area, bytes, owner)
    }
    fun trim() = book.trim()
    fun heartbeat(blockingCollections: Long) {
        pressure()
        book.heartbeat(blockingCollections)
    }
    fun record(enabled: Boolean) = book.record(enabled)
    fun snapshot(): DmrReport? = book.snapshot()
}

/** Only weak tickets are reachable from the process ledger. No strong references to a
 * resource, caller, screen, context, lazy producer or cancellation scope. A lease is an
 * accounting token, not authority to recycle or mutate what another reader sees. */
internal class DmrLease internal constructor(private val book: DmrBook?) : Closeable {
    internal var ticket: DmrTicket? = null
    fun mark(reason: DmrReason) { book?.mark(this, reason) }
    fun share(): DmrLease = book?.share(this) ?: DmrLease(null)
    fun resize(bytes: Long) { book?.resize(this, bytes) }
    override fun close() { book?.close(this) }
}

internal class DmrTicket(lease: DmrLease, queue: ReferenceQueue<DmrLease>, val block: DmrBlock) :
    WeakReference<DmrLease>(lease, queue)

internal class DmrBlock(val area: DmrArea, var bytes: Long, val owner: Long, val optional: Boolean) {
    val since = System.nanoTime()
    var touched = since
    var reason = if (optional) DmrReason.CACHE else DmrReason.ACTIVE
    var readers = 0
    var prev: DmrBlock? = null
    var next: DmrBlock? = null
}

/** Scalar, short critical sections only. In particular never invoke cache eviction, user
 * code, I/O or diagnostics serialization with this monitor held. Bound metadata even if
 * a client forgets close. Exhaustion rejects caches, NOT mandatory work. */
internal class DmrBook(val limit: Long, private val ticketLimit: Int = 8192) {
    init { require(limit > 0 && ticketLimit > 0) }
    private class Bucket {
        var first: DmrBlock? = null
        var last: DmrBlock? = null
        var bytes = 0L
        var cache = 0L
        var count = 0L
        var peak = 0L
        var rejected = 0L
        var largest = 0L
        var lost = 0L
    }
    private val buckets = Array(DmrArea.entries.size) { Bucket() }
    private val queue = ReferenceQueue<DmrLease>()
    private val tickets = HashSet<DmrTicket>()
    private var optional = 0L
    private var untracked = 0L
    private var used = 0L
    private var sampled = Long.MIN_VALUE
    private var gc = -1L
    private var stable = 0
    private val cacheLimit = minOf(limit / 12, 48L * 1024 * 1024)
    private val stopAt = limit - limit / 3
    private val urgent = limit - limit / 5
    private var trace: DmrTrace? = null
    @Volatile var level = 0
        private set
    @Volatile var bulkReaders = 0
        private set
    @Volatile var recording = false
        private set

    @Synchronized fun sample(now: Long, bytes: Long) {
        if (now <= sampled) return
        val value = bytes.coerceIn(0, limit)
        val burst = sampled != Long.MIN_VALUE && now - sampled <= 500_000_000L &&
            value >= limit / 2 && value - used >= limit / 12
        used = value; sampled = now
        val desired = when {
            used >= urgent -> 2
            used >= stopAt || burst -> 1
            else -> 0
        }
        when {
            desired >= level -> raise(desired)
            used > (if (level == 2) urgent else stopAt) - limit / 10 -> stable = 0
            ++stable >= 3 -> { level--; stable = 0; event(DmrEvent.PRESSURE) }
        }
        drain(16)
        trace?.let { recorder ->
            if (used > recorder.peak) {
                recorder.peak = used
                recorder.peakTime = now
                fill(recorder.atPeak)
            }
        }
    }

    private fun raise(target: Int) {
        stable = 0
        if (target > level) {
            level = target
            event(DmrEvent.PRESSURE)
        }
    }
    @Synchronized fun trim() { raise(1); event(DmrEvent.TRIM) }
    @Synchronized fun heartbeat(blockingCollections: Long) {
        drain(128)
        if (blockingCollections >= 0) {
            if (gc >= 0 && blockingCollections - gc >= 3) {
                raise(if (used >= stopAt) 2 else 1)
                event(DmrEvent.BLOCKING_GC, bytes = blockingCollections - gc)
            }
            gc = blockingCollections
        }
    }

    @Synchronized fun track(area: DmrArea, bytes: Long, owner: Long = 0L): DmrLease =
        open(area, bytes, owner, false) ?: DmrLease(null)
    @Synchronized fun cache(area: DmrArea, bytes: Long, owner: Long = 0L): DmrLease? =
        open(area, bytes, owner, true)

    private fun open(area: DmrArea, bytes: Long, owner: Long, cache: Boolean): DmrLease? {
        require(bytes >= 0)
        drain(4)
        val bucket = buckets[area.ordinal]
        // Live heap includes installed caches already. Only apply the candidate increment
        // to that sample; the independent optional cap is checked atomically across owners.
        if (tickets.size >= ticketLimit || bytes > Long.MAX_VALUE - bucket.bytes ||
            (cache && (level != 0 || bytes > cacheLimit - optional || bytes >= stopAt - used))) {
            if (cache) bucket.rejected++ else untracked++
            event(if (cache) DmrEvent.MISS else DmrEvent.OVERFLOW, area, bytes, owner)
            return null
        }
        val block = DmrBlock(area, bytes, owner, cache)
        val lease = attach(block)
        block.prev = bucket.last
        if (bucket.last == null) bucket.first = block else bucket.last?.next = block
        bucket.last = block
        bucket.count++
        bucket.bytes += bytes
        if (cache) { optional += bytes; bucket.cache += bytes }
        else if (bytes >= BULK) bulkReaders++
        bucket.peak = maxOf(bucket.peak, bucket.bytes)
        bucket.largest = maxOf(bucket.largest, bytes)
        event(if (cache) DmrEvent.CACHE else DmrEvent.HOLD, area, bytes, owner)
        return lease
    }
    private fun attach(block: DmrBlock): DmrLease {
        val lease = DmrLease(this)
        val ticket = DmrTicket(lease, queue, block)
        tickets.add(ticket)
        block.readers++
        lease.ticket = ticket
        return lease
    }
    @Synchronized fun mark(lease: DmrLease, reason: DmrReason) {
        val block = lease.ticket?.block ?: return
        block.reason = reason
        block.touched = System.nanoTime()
        event(DmrEvent.STATE, block.area, reason.ordinal.toLong(), block.owner)
    }
    @Synchronized fun share(lease: DmrLease): DmrLease {
        val block = checkNotNull(lease.ticket).block
        // Saturation degrades diagnostics, never the actual lifetime of a reader.
        block.touched = System.nanoTime()
        if (tickets.size >= ticketLimit) {
            untracked++
            event(DmrEvent.OVERFLOW, block.area, block.bytes, block.owner)
            return DmrLease(null)
        }
        return attach(block)
    }
    @Synchronized fun resize(lease: DmrLease, bytes: Long) {
        val block = checkNotNull(lease.ticket).block
        require(bytes >= 0 && !block.optional)
        val bucket = buckets[block.area.ordinal]
        val rest = bucket.bytes - block.bytes
        if (bytes > Long.MAX_VALUE - rest) { untracked++; return }
        if (block.bytes < BULK && bytes >= BULK) bulkReaders++
        if (block.bytes >= BULK && bytes < BULK) bulkReaders--
        block.touched = System.nanoTime()
        block.bytes = bytes
        bucket.bytes = rest + bytes
        bucket.peak = maxOf(bucket.peak, bucket.bytes)
        bucket.largest = maxOf(bucket.largest, bytes)
        event(DmrEvent.RESIZE, block.area, bytes, block.owner)
    }
    @Synchronized fun close(lease: DmrLease) {
        val ticket = lease.ticket ?: return
        lease.ticket = null
        release(ticket, false)
    }
    private fun drain(max: Int) {
        repeat(max) { release(queue.poll() as? DmrTicket ?: return, true) }
    }
    private fun release(ticket: DmrTicket, abandoned: Boolean) {
        if (!tickets.remove(ticket)) return
        ticket.clear()
        val block = ticket.block
        block.touched = System.nanoTime()
        if (--block.readers != 0) return
        val bucket = buckets[block.area.ordinal]
        if (block.prev == null) bucket.first = block.next else block.prev?.next = block.next
        if (block.next == null) bucket.last = block.prev else block.next?.prev = block.prev
        block.next = null; block.prev = null
        bucket.bytes -= block.bytes; bucket.count--
        if (block.optional) { bucket.cache -= block.bytes; optional -= block.bytes }
        else if (block.bytes >= BULK) bulkReaders--
        if (abandoned) bucket.lost++
        event(if (abandoned) DmrEvent.COLLECT else DmrEvent.CLOSE, block.area, block.bytes, block.owner)
    }
    @Synchronized fun observe(area: DmrArea, bytes: Long, owner: Long) {
        val bucket = buckets[area.ordinal]
        bucket.largest = maxOf(bucket.largest, bytes)
        event(DmrEvent.OBSERVE, area, bytes, owner)
    }
    private fun event(kind: DmrEvent, area: DmrArea? = null, bytes: Long = 0, owner: Long = 0) {
        trace?.append(kind, area?.ordinal ?: -1, bytes, owner, used, level, optional)
    }
    @Synchronized fun record(enabled: Boolean) {
        recording = false
        trace = if (enabled) DmrTrace() else null
        untracked = 0
        for (b in buckets) { b.peak = b.bytes; b.lost = 0; b.rejected = 0; b.largest = 0 }
        recording = enabled
    }
    private fun fill(out: LongArray) {
        var i = 0
        for (b in buckets) {
            val oldest = b.first
            out[i++] = b.bytes; out[i++] = b.cache; out[i++] = b.count; out[i++] = b.peak
            out[i++] = b.rejected; out[i++] = b.largest; out[i++] = b.lost
            out[i++] = oldest?.owner ?: 0L; out[i++] = oldest?.since ?: 0L
        }
    }
    @Synchronized fun snapshot(): DmrReport? {
        drain(32)
        val recorder = trace ?: return null
        if (recorder.sequence == 0L) return null
        // Bound the walk independently of the ticket limit. Show a few of the oldest
        // outstanding holds in *each* area, including idle or unconfirmed generations.
        val detail = LongArray(buckets.size * DmrTrace.HOLDS_PER_AREA * DmrTrace.HOLD_WIDTH)
        var i = 0
        for (bucket in buckets) {
            var next = bucket.first
            for (n in 0 until DmrTrace.HOLDS_PER_AREA) {
                val block = next ?: break
                detail[i++] = block.area.ordinal.toLong(); detail[i++] = block.owner
                detail[i++] = block.bytes; detail[i++] = block.readers.toLong()
                detail[i++] = block.since; detail[i++] = block.touched
                detail[i++] = if (block.optional) 1L else 0L; detail[i++] = block.reason.ordinal.toLong()
                next = block.next
            }
        }
        return recorder.freeze(limit, used, level, untracked, sampled, detail.copyOf(i)).also { fill(it.current) }
    }
    private companion object { const val BULK = 64 * 1024L }
}
