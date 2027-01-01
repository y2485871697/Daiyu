package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.referentialEqualityPolicy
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
    // Revoke in the same composition, even if the retained reply body skips. Do not
    // use the old loader as a proxy or hold a second copy after replacement.
    private val lease = mutableStateOf<MessageImageLoader?>(null, referentialEqualityPolicy())
    val images: State<MessageImageLoader?> get() = lease
    fun bindImages(loader: MessageImageLoader?) { lease.value = loader }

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
    rememberSectionDispatchers(actions, onVisibleAdvance, dedicatedTool, toolContent)
}

// An indexed row can contain many turns, but all their host callbacks and the
// media capability are identical. Share only dispatch, never reply/receipt state.
@Composable
internal fun rememberSectionDispatchers(
    actions: ChatScreenActions,
    onVisibleAdvance: () -> Unit,
    dedicatedTool: @Composable (WorkStepUi) -> Boolean,
    toolContent: @Composable (WorkStepUi) -> Unit,
): ReplySectionBindings {
    // Keys scope the dispatchers only. Rendering still receives both exact snapshots.
    val current = rememberUpdatedState(actions)
    val advance = rememberUpdatedState(onVisibleAdvance)
    val dedicated = rememberUpdatedState(dedicatedTool)
    val tool = rememberUpdatedState(toolContent)
    return remember(actions.replyAdmissionKeys, actions.workflowClosingKeys) {
        ReplySectionBindings(actions.replyAdmissionKeys, actions.workflowClosingKeys,
            current, advance, dedicated, tool)
    }
}

// Local to one installed list, not the requested page or an Activity. A lease
// change invalidates the tiny binding scope, not the reconnect partition or
// the entire row. Null is revocation, not a fallback to the previous loader.
@Composable
internal fun rememberListImages(input: NavigationInput<MessageImageLoader?>): State<MessageImageLoader?> {
    val current = remember { mutableStateOf(input.value, referentialEqualityPolicy()) }
    current.value = input.value
    return current
}

@Composable
internal fun BindReplyImages(bindings: ReplySectionBindings, source: State<MessageImageLoader?>) {
    bindings.bindImages(source.value)
}

// Classify the actual rendered list once per immutable publication. A folded card
// has no detail to inspect. A new list, even under the same reply ID, is checked
// again. Only mixed-media renderers subscribe to the actual capability.
@Composable
internal fun State<MessageImageLoader?>.forInlineMedia(items: List<MessageContentUi>): MessageImageLoader? =
    if (remember(NavigationInput(items)) { items.any { it.isInlineMedia() } }) value else null

/** The read must be inside its own restart scope, not the inline Column or section. */
@Composable
internal fun ReplyActionSlot(bindings: ReplySectionBindings, content: @Composable (ChatScreenActions) -> Unit) {
    content(bindings.current.value)
}
