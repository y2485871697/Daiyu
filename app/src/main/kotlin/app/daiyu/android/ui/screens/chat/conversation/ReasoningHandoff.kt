package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.runtime.Stable
import androidx.compose.runtime.mutableStateMapOf
import app.daiyu.android.MarkdownSourceWindow
import app.daiyu.android.domain.ReportedReasoning

/** 记录已完成展示的思考项，供后续内容按顺序入场。 */
@Stable
internal class ReasoningHandoff private constructor(
    private val completed: MutableMap<String, Boolean>,
    private val backgroundCompleted: MutableMap<String, BackgroundReceipt>,
    private val restored: Map<String, String>,
) {
    private data class BackgroundReceipt(val text: String, val window: MarkdownSourceWindow?, val epoch: Long)
    constructor(initial: List<ReportedReasoning>) : this(mutableStateMapOf<String, Boolean>().apply {
        initial.filter { it.activeSinceNanos == null }.forEach { put(it.itemId, true) }
    }, mutableStateMapOf(), emptyMap())

    // A received thought need not mount and run a SideEffect before its successor
    // can be measured. This view grants order only for the matching publication;
    // it does not manufacture a draw, a background tick or a permanent ID receipt.
    fun forPublication(steps: List<MessageContentUi>, received: Map<String, MessageContentUi.Reasoning>): ReasoningHandoff {
        if (received.isEmpty()) return this
        val ended = buildMap<String, String> {
            for (step in steps) {
                if (step !is MessageContentUi.Reasoning || step.reported.activeSinceNanos != null) continue
                val current = step.reported
                val prior = received[current.itemId] ?: continue
                if (prior.reported.activeSinceNanos == null && prior.reported.text == current.text &&
                    prior.markdownWindow == step.markdownWindow) put(current.itemId, current.text)
            }
        }
        return if (ended.isEmpty()) this else ReasoningHandoff(completed, backgroundCompleted, ended)
    }

    fun completedInBackground(reported: ReportedReasoning, window: MarkdownSourceWindow?, epoch: Long): Boolean =
        reported.activeSinceNanos == null && backgroundCompleted[reported.itemId]?.let {
            it.text == reported.text && it.window == window && it.epoch == epoch
        } == true

    fun completeInBackground(reported: ReportedReasoning, window: MarkdownSourceWindow?, epoch: Long) {
        if (reported.activeSinceNanos != null) return
        backgroundCompleted[reported.itemId] = BackgroundReceipt(reported.text, window, epoch)
        complete(reported)
    }

    fun ready(reported: ReportedReasoning): Boolean = completed[reported.itemId] == true ||
        reported.activeSinceNanos == null && restored[reported.itemId] == reported.text
    fun ready(reported: List<ReportedReasoning>): Boolean = reported.all(::ready)
    fun complete(reported: ReportedReasoning) { if (!ready(reported)) completed[reported.itemId] = true }
}
