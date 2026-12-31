package app.daiyu.android.ui.screens.chat.conversation

import app.daiyu.android.BuildConfig
import app.daiyu.android.diagnostics.ReplayFrameProbe

/** Neither a missing trial nor an explicit group visit may allocate reusable row slots. */
internal fun trialRowShells(trial: ShortTableTrial?, eligible: Int): Int =
    if (trial?.bands == false) eligible else 0

/** Main-thread scope for one isolated visit. Never change strategy on a live grid. */
internal class ShortTableTrial(val bands: Boolean, private val visual: Boolean = false) {
    var rows = 0
        private set
    var groups = 0
        private set

    fun window(individual: Boolean) {
        if (!visual && ReplayFrameProbe.sink == null) return
        if (individual) rows++ else groups++
    }

    fun verify() {
        check(if (bands) groups > 0 && rows == 0 else rows > 0 && groups == 0)
    }

    fun enter() {
        check(BuildConfig.PERF_TABLE_AB && BuildConfig.APPLICATION_ID == "app.daiyu.android.synthetic")
        check(current == null)
        current = this
    }

    fun leave() {
        check(current === this)
        current = null
    }

    companion object {
        var current: ShortTableTrial? = null
            private set
    }
}
