package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import app.daiyu.android.balance.BalanceState
import app.daiyu.android.config.ConversationSwitchMode
import app.daiyu.android.ui.components.AssistantDisplay
import top.yukonga.miuix.kmp.blur.LayerBackdrop

// The two legacy widgets still take ChatScreenActions. Adapt only at their call sites:
// neither a mounted bar nor an in-flight control press needs any message callbacks.
internal data class ChatHeaderWrites(
    val onOpenSidebar: () -> Unit,
    val onMore: () -> Unit,
    val onMenuAction: (ChatMenuAction) -> Unit,
) {
    fun asActions() = ChatScreenActions(onOpenSidebar = onOpenSidebar, onMore = onMore, onMenuAction = onMenuAction)
}

internal fun ChatScreenActions.headerWrites() = ChatHeaderWrites(onOpenSidebar, onMore, onMenuAction)

internal data class ChatEditorWrites(
    val onCompressionSendBlocked: () -> Unit,
    val onSend: (String) -> Unit,
    val onSupplement: (String) -> Boolean,
    val onEditQueuedSupplement: suspend (String) -> Boolean,
    val onCancelQueuedSupplement: (String) -> Unit,
    val onTextChange: (String) -> Unit,
    val onSelectionChange: (Int, Int) -> Unit,
    val onReferenceShortcut: (ComposerShortcut, String) -> Unit,
    val onProjectedDraftEdit: ((String, String, Int, Int) -> Boolean)?,
    val onControlPress: () -> Unit,
    val onControlRelease: () -> Unit,
    val onPrimaryTap: () -> Unit,
    val onCancelSend: () -> Unit,
    val onTogglePendingSend: () -> Unit,
    val onPauseRegeneration: () -> Unit,
    val onPrimaryLongPress: () -> Unit,
    val onAttach: () -> Unit,
    val onVoice: () -> Unit,
    val onVoiceLongPress: () -> Boolean,
    val onModelClick: () -> Unit,
    val onOpenReasoning: () -> Unit,
    val onCycleGptSpeed: () -> Unit,
    val onOpenAssistant: () -> Unit,
    val onCancelMessageEdit: () -> Unit,
    val onOpenWorkspace: () -> Unit,
    val onMenuAction: (ChatMenuAction) -> Unit,
) {
    fun asActions(editingMessageKey: String?) = ChatScreenActions(
        editingMessageKey = editingMessageKey,
        onCompressionSendBlocked = onCompressionSendBlocked,
        onSend = onSend,
        onSupplement = onSupplement,
        onEditQueuedSupplement = onEditQueuedSupplement,
        onCancelQueuedSupplement = onCancelQueuedSupplement,
        onTextChange = onTextChange,
        onSelectionChange = onSelectionChange,
        onReferenceShortcut = onReferenceShortcut,
        onProjectedDraftEdit = onProjectedDraftEdit,
        onControlPress = onControlPress,
        onControlRelease = onControlRelease,
        onPrimaryTap = onPrimaryTap,
        onCancelSend = onCancelSend,
        onTogglePendingSend = onTogglePendingSend,
        onPauseRegeneration = onPauseRegeneration,
        onPrimaryLongPress = onPrimaryLongPress,
        onAttach = onAttach,
        onVoice = onVoice,
        onVoiceLongPress = onVoiceLongPress,
        onModelClick = onModelClick,
        onOpenReasoning = onOpenReasoning,
        onCycleGptSpeed = onCycleGptSpeed,
        onOpenAssistant = onOpenAssistant,
        onCancelMessageEdit = onCancelMessageEdit,
        onOpenWorkspace = onOpenWorkspace,
        onMenuAction = onMenuAction,
    )
}

internal fun ChatScreenActions.editorWrites() = ChatEditorWrites(
    onCompressionSendBlocked = onCompressionSendBlocked,
    onSend = onSend,
    onSupplement = onSupplement,
    onEditQueuedSupplement = onEditQueuedSupplement,
    onCancelQueuedSupplement = onCancelQueuedSupplement,
    onTextChange = onTextChange,
    onSelectionChange = onSelectionChange,
    onReferenceShortcut = onReferenceShortcut,
    onProjectedDraftEdit = onProjectedDraftEdit,
    onControlPress = onControlPress,
    onControlRelease = onControlRelease,
    onPrimaryTap = onPrimaryTap,
    onCancelSend = onCancelSend,
    onTogglePendingSend = onTogglePendingSend,
    onPauseRegeneration = onPauseRegeneration,
    onPrimaryLongPress = onPrimaryLongPress,
    onAttach = onAttach,
    onVoice = onVoice,
    onVoiceLongPress = onVoiceLongPress,
    onModelClick = onModelClick,
    onOpenReasoning = onOpenReasoning,
    onCycleGptSpeed = onCycleGptSpeed,
    onOpenAssistant = onOpenAssistant,
    onCancelMessageEdit = onCancelMessageEdit,
    onOpenWorkspace = onOpenWorkspace,
    onMenuAction = onMenuAction,
)

internal data class ChatBarRelays(val header: ChatHeaderWrites, val editor: ChatEditorWrites)

// Called inside the retained visit, before message appearance/admission keys. Replacing
// those keys must not mint new bar callbacks. The common menu command has its own target:
// forwarding it through either bar would keep that bar's other commands alive in its sibling.
@Composable
internal fun rememberChatBarRelays(a: ChatScreenActions): ChatBarRelays {
    val header = rememberUpdatedState(a.headerWrites())
    val editor = rememberUpdatedState(a.editorWrites())
    val menu = rememberUpdatedState(a.onMenuAction)
    return remember {
        val dispatch: (ChatMenuAction) -> Unit = { menu.value(it) }
        val headerRelay = ChatHeaderWrites(
            onOpenSidebar = { header.value.onOpenSidebar() },
            onMore = { header.value.onMore() },
            onMenuAction = dispatch,
        )
        val editorRelay = ChatEditorWrites(
            onCompressionSendBlocked = { editor.value.onCompressionSendBlocked() },
            onSend = { editor.value.onSend(it) },
            onSupplement = { editor.value.onSupplement(it) },
            onEditQueuedSupplement = { id -> editor.value.onEditQueuedSupplement(id) },
            onCancelQueuedSupplement = { id -> editor.value.onCancelQueuedSupplement(id) },
            onTextChange = { editor.value.onTextChange(it) },
            onSelectionChange = { start, end -> editor.value.onSelectionChange(start, end) },
            onReferenceShortcut = { shortcut, text -> editor.value.onReferenceShortcut(shortcut, text) },
            onProjectedDraftEdit = { source, text, start, end ->
                editor.value.onProjectedDraftEdit?.invoke(source, text, start, end) ?: false
            },
            onControlPress = { editor.value.onControlPress() },
            onControlRelease = { editor.value.onControlRelease() },
            onPrimaryTap = { editor.value.onPrimaryTap() },
            onCancelSend = { editor.value.onCancelSend() },
            onTogglePendingSend = { editor.value.onTogglePendingSend() },
            onPauseRegeneration = { editor.value.onPauseRegeneration() },
            onPrimaryLongPress = { editor.value.onPrimaryLongPress() },
            onAttach = { editor.value.onAttach() },
            onVoice = { editor.value.onVoice() },
            onVoiceLongPress = { editor.value.onVoiceLongPress() },
            onModelClick = { editor.value.onModelClick() },
            onOpenReasoning = { editor.value.onOpenReasoning() },
            onCycleGptSpeed = { editor.value.onCycleGptSpeed() },
            onOpenAssistant = { editor.value.onOpenAssistant() },
            onCancelMessageEdit = { editor.value.onCancelMessageEdit() },
            onOpenWorkspace = { editor.value.onOpenWorkspace() },
            onMenuAction = dispatch,
        )
        ChatBarRelays(headerRelay, editorRelay)
    }
}

internal data class ChatHeaderBinding(
    val title: String,
    val progressText: String?,
    val assistantLabel: String,
    val modelLabel: String,
    val screenControlMode: ConversationSwitchMode,
    val questionCardMode: ConversationSwitchMode,
    val interactiveModeChangeEnabled: Boolean,
    val automaticCompression: Boolean?,
    val automaticCompressionPending: Boolean,
    val readAutomaticCompression: (() -> ChatAutomaticCompressionState)?,
    val menuAvailable: Boolean,
    val writes: ChatHeaderWrites,
)

internal data class ChatEditorBinding(
    val composer: ComposerUi,
    val editingMessageKey: String?,
    val writes: ChatEditorWrites,
    val balance: BalanceState?,
    val assistant: AssistantDisplay?,
    val floatingPanel: MediaParameterState?,
    val mediaLayer: MediaParameterLayer?,
    val callUi: DoubaoCallUi?,
    val callMotion: DoubaoCallMotionState?,
    val callEntryMotion: DoubaoCallMotionState?,
    val callInProgress: Boolean,
    val presentationActive: Boolean,
    val onMinimize: () -> Unit,
    val submittedEdit: Boolean,
    val imageLoader: MessageImageLoader?,
    val quoteLookup: (String) -> MessageImageUi?,
    val attachmentSlot: @Composable () -> Unit,
)

// The reader lives in the image chip, not the editor. A new immutable publication
// must be visible there even if all of its rows compare equal to the previous ones.
@Composable
internal fun rememberChatQuoteLookup(turns: List<ChatTurnUi>, archive: IndexedChatHistory?): (String) -> MessageImageUi? {
    val rows = rememberUpdatedState(TurnSnapshotKey(turns))
    // Keep the lookup stable for this visit. Only a miss in the live rows reads
    // the current archive; publishing an index is not a change of editor controls.
    val history = rememberUpdatedState(archive)
    return remember {
        { source: String ->
            rows.value.turns.firstNotNullOfOrNull { turn ->
                turn.firstQuotedImage()?.takeIf { turn.messageQuoteLocator() == source }
            } ?: history.value?.quoteImage(source)
        }
    }
}

// One reader identity per call site. Write synchronously during composition and read
// only in the bar subcomposition. The layout's backdrop and measured roots stay local
// to ChatConversationLayers; neither the screen nor its measure policy reads this state.
@Composable
internal fun <T> rememberChatBarSlot(
    binding: T,
    content: @Composable (T, LayerBackdrop?) -> Unit,
): @Composable (LayerBackdrop?) -> Unit {
    val current = rememberUpdatedState(binding)
    val render = rememberUpdatedState(content)
    return remember { { backdrop -> render.value(current.value, backdrop) } }
}
