package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState

/** Only admission and workflow closing affect section content. The drawer, page ownership,
 * edit state and speech controls change the footer, not every section in a long reply.
 * Keep the original actions (including covered no-ops), never forward a saved click to
 * another editor. Read the other callbacks only where they are actually consumed. */
internal class ReplySectionBindings(
    val replyAdmissionKeys: Set<String>,
    val workflowClosingKeys: Set<String>,
    val current: State<ChatScreenActions>,
    advance: State<() -> Unit>,
    dedicated: State<@Composable (WorkStepUi) -> Boolean>,
    tool: State<@Composable (WorkStepUi) -> Unit>,
) {
    val onVisibleAdvance: () -> Unit = { advance.value() }
    val dedicatedTool: @Composable (WorkStepUi) -> Boolean = { step -> dedicated.value(step) }
    val toolContent: @Composable (WorkStepUi) -> Unit = { step -> tool.value(step) }
}

@Composable
internal fun rememberReplySectionBindings(
    replies: SectionReplies,
    actions: ChatScreenActions,
    onVisibleAdvance: () -> Unit,
    dedicatedTool: @Composable (WorkStepUi) -> Boolean,
    toolContent: @Composable (WorkStepUi) -> Unit,
): ReplySectionBindings = key(replies.section.listKey, replies.owner.listKey) {
    // Keys scope the dispatchers only. Rendering still receives both exact snapshots.
    val current = rememberUpdatedState(actions)
    val advance = rememberUpdatedState(onVisibleAdvance)
    val dedicated = rememberUpdatedState(dedicatedTool)
    val tool = rememberUpdatedState(toolContent)
    remember(actions.replyAdmissionKeys, actions.workflowClosingKeys) {
        ReplySectionBindings(actions.replyAdmissionKeys, actions.workflowClosingKeys,
            current, advance, dedicated, tool)
    }
}

/** The read must be inside its own restart scope, not the inline Column or section. */
@Composable
internal fun ReplyActionSlot(bindings: ReplySectionBindings, content: @Composable (ChatScreenActions) -> Unit) {
    content(bindings.current.value)
}
