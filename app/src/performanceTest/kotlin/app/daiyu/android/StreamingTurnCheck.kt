package app.daiyu.android

import app.daiyu.android.storage.CheckpointTurns
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** All waiters queued before release, including a visibility change and interrupt. */
internal fun checkStreamingTurns() {
    val turns = CheckpointTurns()
    val workers = Executors.newFixedThreadPool(5)
    val order = java.util.Collections.synchronizedList(mutableListOf<Int>())
    val queued = AtomicReference<Thread>()
    try {
        turns.enter("owner", false)
        val futures = try {
            listOf("a", "b", "c", "b", "d").mapIndexed { i, key ->
                val future = workers.submit<Unit> {
                    if (i == 0) queued.set(Thread.currentThread())
                    turns.enter(key, i >= 2)
                    try {
                        check(Thread.interrupted() == (i == 0))
                        order.add(i)
                    } finally { turns.leave() }
                }
                val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (turns.queued() != i + 1) {
                    check(System.nanoTime() < until)
                    Thread.sleep(5)
                }
                future
            }.also { queued.get().interrupt() }
        } finally { turns.leave() }
        futures.forEach { it.get(5, TimeUnit.SECONDS) }
        check(order == listOf(2, 0, 1, 3, 4) && turns.queued() == 0)
    } finally { workers.shutdownNow() }
}
