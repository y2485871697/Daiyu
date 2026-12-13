package app.daiyu.android.diagnostics

import android.os.SystemClock

/** Opt-in elapsed times only: no speech, draft content, owner IDs or provider credentials. */
internal class DictationStartupTrace private constructor(
    private val trace: Long,
    private val epoch: Long,
    private val startedAtMs: Long,
) {
    fun mark(code: RuntimeDiagnostics.Code) {
        RuntimeDiagnostics.dictationStartup(code, trace, SystemClock.elapsedRealtime() - startedAtMs, epoch)
    }

    companion object {
        fun begin(): DictationStartupTrace? {
            if (!RuntimeDiagnostics.enabled) return null
            return DictationStartupTrace(RuntimeDiagnostics.nextDictationStartupTrace(),
                RuntimeDiagnostics.currentEpoch(), SystemClock.elapsedRealtime()).also {
                it.mark(RuntimeDiagnostics.Code.DICTATION_TAP)
            }
        }
    }
}
