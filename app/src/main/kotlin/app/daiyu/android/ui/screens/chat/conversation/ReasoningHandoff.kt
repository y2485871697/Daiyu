package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.runtime.Stable
import androidx.compose.runtime.mutableStateMapOf
import app.daiyu.android.MarkdownSourceWindow
import app.daiyu.android.domain.ReportedReasoning

/** 记录已完成展示的思考项，供后续内容按顺序入场。 */
@Stable
internal class ReasoningHandoff(initial: List<ReportedReasoning>) {
    private val completed = mutableStateMapOf<String, Boolean>().apply {
        initial.filter { it.activeSinceNanos == null }.forEach { put(it.itemId, true) }
    }
    private data class BackgroundReceipt(val text: String, val window: MarkdownSourceWindow?, val epoch: Long)
    private val backgroundCompleted = mutableStateMapOf<String, BackgroundReceipt>()
    fun completedInBackground(reported: ReportedReasoning, window: MarkdownSourceWindow?, epoch: Long): Boolean =
        reported.activeSinceNanos == null && backgroundCompleted[reported.itemId]?.let {
            it.text == reported.text && it.window == window && it.epoch == epoch
        } == true

    fun completeInBackground(reported: ReportedReasoning, window: MarkdownSourceWindow?, epoch: Long) {
        if (reported.activeSinceNanos != null) return
        backgroundCompleted[reported.itemId] = BackgroundReceipt(reported.text, window, epoch)
        complete(reported)
    }

    fun ready(reported: ReportedReasoning): Boolean = completed[reported.itemId] == true
    fun ready(reported: List<ReportedReasoning>): Boolean = reported.all(::ready)
    fun complete(reported: ReportedReasoning) { if (!ready(reported)) completed[reported.itemId] = true }
}
