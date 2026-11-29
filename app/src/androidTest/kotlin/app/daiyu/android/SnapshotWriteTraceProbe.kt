package app.daiyu.android

import android.os.SystemClock
import androidx.compose.runtime.snapshots.Snapshot
import java.util.concurrent.atomic.AtomicLong

internal object SnapshotWriteTraceProbe {
    fun <T> around(action: () -> T): T {
        val lastSample = AtomicLong(Long.MIN_VALUE)
        val samples = java.util.ArrayDeque<String>()
        val probeClass = javaClass.name
        val observer = Snapshot.registerGlobalWriteObserver { state ->
            try {
                val now = SystemClock.elapsedRealtime()
                val previous = lastSample.get()
                if ((previous == Long.MIN_VALUE || now - previous >= 750L) &&
                    lastSample.compareAndSet(previous, now)) {
                    val stack = Thread.currentThread().stackTrace.asSequence()
                        .filter { it.className.startsWith("app.daiyu.android.") && !it.className.startsWith(probeClass) }
                        .take(6).joinToString("\n") { "    at $it" }
                    val sample = "t=${now}ms ${state.javaClass.name}@" +
                        Integer.toHexString(System.identityHashCode(state)) + "\n" + stack
                    synchronized(samples) {
                        if (samples.size == 16) samples.removeFirst()
                        samples.addLast(sample)
                    }
                }
            } catch (_: Throwable) { /* A diagnostic must not fail the state writer. */ }
        }
        var original: Throwable? = null
        try {
            return action()
        } catch (failure: Throwable) {
            original = failure
            runCatching {
                failure.addSuppressed(AssertionError("Global snapshot write samples (750ms, last 16; not exhaustive):\n" +
                    synchronized(samples) { samples.joinToString("\n\n") }))
            }
            throw failure
        } finally {
            val failure = original
            if (failure == null) observer.dispose()
            else try { observer.dispose() } catch (cleanup: Throwable) {
                if (cleanup !== failure) failure.addSuppressed(cleanup)
            }
        }
    }
}
