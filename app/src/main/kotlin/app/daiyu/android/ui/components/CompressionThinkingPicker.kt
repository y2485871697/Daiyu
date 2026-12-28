package app.daiyu.android.ui.components

import androidx.compose.runtime.Composable
import app.daiyu.android.delegation.ReasoningEffort
import app.daiyu.android.model.SummaryReasoningLevel
import app.daiyu.android.ui.components.subagent.SubAgentThinkingEffortPickerDialog

private val compressionEfforts = SummaryReasoningLevel.entries.map { ReasoningEffort.valueOf(it.name) }

/** Preview while dragging, commit only the final stop. Never change the conversation's effort. */
@Composable
internal fun CompressionThinkingPicker(level: SummaryReasoningLevel, onDismiss: () -> Unit,
    onSelected: (SummaryReasoningLevel) -> Unit) {
    SubAgentThinkingEffortPickerDialog(true, ReasoningEffort.valueOf(level.name), compressionEfforts,
        onDismiss = onDismiss, onEffortChange = { onSelected(SummaryReasoningLevel.valueOf(it.name)) })
}
