package app.daiyu.android.diagnostics

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLongArray

/** Per-code sampling keeps a silent interval visible without tracing every frame. */
internal object HapticTrace {
    private val next = AtomicLongArray(RuntimeDiagnostics.Code.entries.size)
    private val observers = CopyOnWriteArrayList<(RuntimeDiagnostics.Code, Int) -> Unit>()
    internal fun observe(observer: (RuntimeDiagnostics.Code, Int) -> Unit): AutoCloseable {
        observers += observer
        return AutoCloseable { observers -= observer }
    }
    fun mark(code: RuntimeDiagnostics.Code, amount: Int = -1) {
        if (!RuntimeDiagnostics.enabled && observers.isEmpty()) return
        val index = code.ordinal
        val old = next.get(index)
        val now = System.nanoTime()
        if (old != 0L && now - old < 0L || !next.compareAndSet(index, old, now + 250_000_000L)) return
        observers.forEach { it(code, amount) }
        if (RuntimeDiagnostics.enabled)
            RuntimeDiagnostics.event(RuntimeDiagnostics.Stage.REPLY_HAPTIC, code, count = amount.toLong())
    }
}
