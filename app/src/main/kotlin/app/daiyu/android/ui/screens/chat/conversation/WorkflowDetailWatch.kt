package app.daiyu.android.ui.screens.chat.conversation

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Diagnostic only. A single empty entry frame is normal; a long one merits a fresh sample. */
internal class WorkflowDetailWatch(private val scope: CoroutineScope, private val isInView: () -> Boolean) {
    private var timer: Job? = null
    private var sample: ((String) -> Unit)? = null
    private var reported = false
    val watching: Boolean get() = timer != null

    fun blank(report: (String) -> Unit) {
        sample = report
        if (watching) return
        timer = scope.launch {
            delay(500)
            if (isInView()) {
                sample?.invoke("sustained_blank")
                reported = true
            } else end()
        }
    }

    fun end(visible: Boolean = false, report: ((String) -> Unit)? = null) {
        if (reported && visible && isInView()) report?.invoke("detail_visible_again")
        timer?.cancel()
        timer = null
        sample = null
        reported = false
    }
}
