package app.daiyu.android.storage

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update

/**
 * Let a remote dictation result yield to an in-flight checkpoint instead of
 * parking Main in SQLiteConnectionPool. This is not a DB lock: a new writer
 * can still start after the check. Never hold up the checkpoint for a UI job.
 */
internal class CheckpointWriteWindow {
    private val active = MutableStateFlow(0)
    // Advisory only: correctness always relies on a transactional recheck.
    val busy: Boolean get() = active.value != 0

    inline fun <T> writing(block: () -> T): T {
        active.update { it + 1 }
        return try { block() } finally { active.update { it - 1 } }
    }

    suspend fun awaitIdle() {
        if (active.value != 0) active.first { it == 0 }
    }
}
