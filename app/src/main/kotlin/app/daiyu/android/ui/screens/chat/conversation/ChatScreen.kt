package app.daiyu.android.ui.screens.chat.conversation

import android.util.Log
import app.daiyu.android.diagnostics.ReplayFrameProbe
import android.view.View
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.compose.ui.unit.Density
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imeAnimationSource
import androidx.compose.foundation.layout.imeAnimationTarget
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.statusBarsIgnoringVisibility
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import app.daiyu.android.ui.components.LocalConversationDrawerBlocksIme
import app.daiyu.android.ui.components.chatInputDismissTapModifier
import app.daiyu.android.ui.components.hideChatInputIme
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.positionOnScreen
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.positionInWindow
import app.daiyu.android.diagnostics.ChatGeometryTrace
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.Modifier
import kotlinx.coroutines.delay
import top.yukonga.miuix.kmp.blur.LayerBackdrop
import top.yukonga.miuix.kmp.theme.MiuixTheme

private class NativeChatStatusBarInsets(
    private val view: View,
    private val source: WindowInsets,
) : WindowInsets by source {
    override fun getTop(density: Density): Int {
        // Keep layout invalidation, but bypass Compat's animated synthetic inset objects.
        val composeTop = source.getTop(density)
        return ViewCompat.getRootWindowInsets(view)
            ?.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.statusBars())?.top ?: composeTop
    }
}

private class ChatHeaderGeometry {
    var title: LayoutCoordinates? = null
    var status: LayoutCoordinates? = null
    var messages: LayoutCoordinates? = null

    fun trace(statusVisible: Boolean) {
        if (!ChatGeometryTrace.active) return
        val bar = title?.takeIf { it.isAttached } ?: return
        val list = messages?.takeIf { it.isAttached } ?: return
        val line = status?.takeIf { statusVisible && it.isAttached }
        val barTop = bar.positionInWindow().y
        val barBottom = barTop + bar.size.height
        val listTop = list.positionInWindow().y
        val barBounds = bar.boundsInWindow()
        val listBounds = list.boundsInWindow()
        ChatGeometryTrace.record("chat_header_draw", "title_top_px" to barTop, "title_bottom_px" to barBottom,
            "title_visible_top_px" to barBounds.top, "title_visible_bottom_px" to barBounds.bottom,
            "status_visible" to statusVisible, "status_height_px" to line?.size?.height,
            "status_top_px" to line?.positionInWindow()?.y,
            "messages_top_px" to listTop, "messages_height_px" to list.size.height,
            "messages_visible_top_px" to listBounds.top, "messages_visible_bottom_px" to listBounds.bottom,
            "messages_visible_height_px" to listBounds.height, "messages_top_clip_px" to listBounds.top - listTop,
            "title_to_messages_px" to listTop - barBottom)
    }
}

// Diagnostic input is sampled at pre-draw/draw. Observing it in the whole screen would
// rebuild the chat list on drawer capture even when no media controls are mounted.
private class DrawerTraceInput(var blocked: Boolean = false)

@Composable
private fun BindDrawerTraceInput(input: DrawerTraceInput) {
    val blocked = LocalConversationDrawerBlocksIme.current
    SideEffect { input.blocked = blocked }
}

private class ChatCallAnchorCoordinates {
    var host: LayoutCoordinates? = null
    var composer: LayoutCoordinates? = null
    var voice: LayoutCoordinates? = null
    var reported: DoubaoCallAnchor? = null

    fun read(): DoubaoCallAnchor? {
        val host = host?.takeIf { it.isAttached && it.size.width > 0 } ?: return null
        val composer = composer?.takeIf { it.isAttached && it.size.height > 0 } ?: return null
        val voice = voice?.takeIf { it.isAttached && it.size.width > 0 } ?: return null
        fun bounds(coordinates: LayoutCoordinates): Rect {
            val topLeft = coordinates.positionOnScreen()
            return Rect(topLeft.x, topLeft.y, topLeft.x + coordinates.size.width,
                topLeft.y + coordinates.size.height)
        }
        return DoubaoCallAnchor(bounds(voice), composer.positionOnScreen().y, bounds(host), composerBounds = bounds(composer))
    }
}

/** 聊天界面的操作回调，由宿主执行对应业务。 */
data class ChatScreenActions(
    val onOpenSidebar: () -> Unit = {},
    val onMore: () -> Unit = {},
    val onCompressionSendBlocked: () -> Unit = {},
    val onSend: (String) -> Unit = {},
    val onSupplement: (String) -> Boolean = { false },
    val onEditQueuedSupplement: suspend (String) -> Boolean = { false },
    val onCancelQueuedSupplement: (String) -> Unit = {},
    val onTextChange: (String) -> Unit = {},
    val onSelectionChange: (Int, Int) -> Unit = { _, _ -> },
    val onReferenceShortcut: (ComposerShortcut, String) -> Unit = { _, _ -> },
    val onProjectedDraftEdit: ((String, String, Int, Int) -> Boolean)? = null,
    val onControlPress: () -> Unit = {},
    val onControlRelease: () -> Unit = {},
    val onPrimaryTap: () -> Unit = {},
    val onCancelSend: () -> Unit = {},
    val onTogglePendingSend: () -> Unit = {},
    val onPauseRegeneration: () -> Unit = {},
    val onPrimaryLongPress: () -> Unit = {},
    val onAttach: () -> Unit = {},
    val onVoice: () -> Unit = {},
    val onVoiceLongPress: () -> Boolean = { true },
    val onModelClick: () -> Unit = {},
    val onReasoningClick: () -> Unit = {},
    val onAssistantClick: () -> Unit = {},
    val onOpenReasoning: () -> Unit = onReasoningClick,
    val onCycleGptSpeed: () -> Unit = {},
    val onOpenAssistant: () -> Unit = onAssistantClick,
    val messageActionsEnabled: Boolean = true,
    val messageBranchEnabled: Boolean = true,
    val regenerationPreparing: Boolean = false,
    val regenerationTargetKeys: Set<String>? = null,
    val messageSpeechEnabled: Boolean = true,
    val messageQuoteEnabled: Boolean = true,
    val messageActionsCovered: Boolean = false,
    val historyActionsReadOnly: Boolean = false,
    val regenerationTargetsPending: Boolean = false,
    val onCopy: (String) -> Unit = {},
    val onRegenerate: (String) -> Unit = {},
    val onSpeak: (String) -> Unit = {},
    val onQuote: (String) -> Unit = {},
    val onBranch: (String) -> Unit = {},
    val onEditUser: (String) -> Unit = {},
    val editingMessageKey: String? = null,
    val onCancelMessageEdit: () -> Unit = {},
    val onDeleteTurn: (String) -> Unit = {},
    val onRetryStep: (String) -> Unit = {},
    val onMenuAction: (ChatMenuAction) -> Unit = {},
    val onInteractiveModeChange: (Boolean) -> Unit = {},
    /** Measured visible completed turn keys after a frame, not merely selected/loaded history. */
    val onVisibleCompleted: (Set<String>) -> Unit = {},
    val onOpenWorkspace: () -> Unit = {},
    /** Actual typewriter growth in a visible row, never a network chunk or recomposition. */
    val onVisibleTextAdvance: (String) -> Unit = {},
    val onVisibleToolCard: (String, String) -> Boolean = { _, _ -> false },
    val replyAdmissionRevision: Long? = null,
    val replyAdmissionKeys: Set<String> = emptySet(),
    val workflowClosingKeys: Set<String> = emptySet(),
    val onReplyAdmissionReady: (Long) -> Unit = {},
    val hasCompletionToRead: Boolean = true,
    val onTerminalTextAdvance: (String) -> Unit = onVisibleTextAdvance,
    val readBackgroundReply: (String) -> ChatTurnUi.Assistant? = { null },
    val onBackgroundTextAdvance: (String, Boolean) -> Unit = { _, _ -> },
)

// The footer can still be seen under another surface. Its appearance is not
// authority to handle input, observe completion or report a foreground draw.
internal data class ChatActionAppearance(
    val editingMessageKey: String?,
    val messageActionsEnabled: Boolean,
    val messageBranchEnabled: Boolean,
    val regenerationPreparing: Boolean,
    val messageSpeechEnabled: Boolean,
    val messageQuoteEnabled: Boolean,
    val historyActionsReadOnly: Boolean,
    val regenerationTargetsPending: Boolean,
    val regenerationTargetKeys: Set<String>?,
) {
    fun covered(
        readBackgroundReply: (String) -> ChatTurnUi.Assistant?,
        onBackgroundTextAdvance: (String, Boolean) -> Unit,
    ) = ChatScreenActions(
        editingMessageKey = editingMessageKey,
        messageActionsEnabled = messageActionsEnabled,
        messageBranchEnabled = messageBranchEnabled,
        regenerationPreparing = regenerationPreparing,
        messageSpeechEnabled = messageSpeechEnabled,
        messageQuoteEnabled = messageQuoteEnabled,
        messageActionsCovered = true,
        historyActionsReadOnly = historyActionsReadOnly,
        regenerationTargetsPending = regenerationTargetsPending,
        regenerationTargetKeys = regenerationTargetKeys,
        hasCompletionToRead = false,
        readBackgroundReply = readBackgroundReply,
        onBackgroundTextAdvance = onBackgroundTextAdvance,
    )
}

private fun actionAppearance(suppliedActions: ChatScreenActions) = ChatActionAppearance(
    editingMessageKey = suppliedActions.editingMessageKey,
    messageActionsEnabled = suppliedActions.messageActionsEnabled,
    messageBranchEnabled = suppliedActions.messageBranchEnabled,
    regenerationPreparing = suppliedActions.regenerationPreparing,
    messageSpeechEnabled = suppliedActions.messageSpeechEnabled,
    messageQuoteEnabled = suppliedActions.messageQuoteEnabled,
    historyActionsReadOnly = suppliedActions.historyActionsReadOnly,
    regenerationTargetsPending = suppliedActions.regenerationTargetsPending,
    regenerationTargetKeys = suppliedActions.regenerationTargetKeys,
)

private fun coveredChatActions(suppliedActions: ChatScreenActions) = actionAppearance(suppliedActions).covered(
    readBackgroundReply = suppliedActions.readBackgroundReply,
    onBackgroundTextAdvance = suppliedActions.onBackgroundTextAdvance,
)

/** Stabilize before the retained page's content key, not just inside the already entered list.
 * Do not redirect active actions or callbacks from an old editor to a new owner. */
@Composable
internal fun rememberRetainedPageActions(active: Boolean, owner: String?, generation: Long,
    supplied: ChatScreenActions): ChatScreenActions {
    return androidx.compose.runtime.key(owner, generation) {
        // A fresh closure isn't a new page. Keep the relay within the exact visit:
        // an outgoing page must never call the next editor's actions.
        if (active) {
            rememberStableChatActions(supplied, retainReadOwner = true)
        } else {
            // Never retain or forward the original bundle. Only these two callbacks
            // can change during a covered visit without changing the page content.
            val read = rememberUpdatedState(supplied.readBackgroundReply)
            val advance = rememberUpdatedState(supplied.onBackgroundTextAdvance)
            val appearance = actionAppearance(supplied)
            remember(appearance) {
                appearance.covered(
                    readBackgroundReply = { key -> read.value(key) },
                    onBackgroundTextAdvance = { key, reasoning -> advance.value(key, reasoning) },
                )
            }
        }
    }
}

/** Same callbacks behind a stable instance: rows skip recomposition while the host rebuilds actions. */
@Composable
internal fun rememberStableChatActions(a: ChatScreenActions, retainReadOwner: Boolean = false): ChatScreenActions {
    val latest = rememberUpdatedState(a)
    // At the page boundary preserve a real receipt token; the list uses its
    // identity to reject a visible-completion callback from the previous visit.
    val readOwner = if (retainReadOwner) a.onVisibleCompleted as? CompletionReadAction else null
    return remember(a.messageActionsEnabled, a.messageBranchEnabled, a.regenerationPreparing, a.regenerationTargetKeys, a.messageSpeechEnabled, a.messageQuoteEnabled, a.messageActionsCovered, a.historyActionsReadOnly, a.regenerationTargetsPending, a.editingMessageKey, a.hasCompletionToRead, a.replyAdmissionRevision, a.replyAdmissionKeys, a.workflowClosingKeys, a.onProjectedDraftEdit == null, readOwner) { ChatScreenActions(
        onOpenSidebar = { latest.value.onOpenSidebar() },
        onMore = { latest.value.onMore() },
        onCompressionSendBlocked = { latest.value.onCompressionSendBlocked() },
        onSend = { p0 -> latest.value.onSend(p0) },
        onSupplement = { p0 -> latest.value.onSupplement(p0) },
        onEditQueuedSupplement = { id -> latest.value.onEditQueuedSupplement(id) },
        onCancelQueuedSupplement = { id -> latest.value.onCancelQueuedSupplement(id) },
        onTextChange = { p0 -> latest.value.onTextChange(p0) },
        onSelectionChange = { p0, p1 -> latest.value.onSelectionChange(p0, p1) },
        onReferenceShortcut = { p0, p1 -> latest.value.onReferenceShortcut(p0, p1) },
        onProjectedDraftEdit = if (a.onProjectedDraftEdit == null) null else { p0, p1, p2, p3 ->
            latest.value.onProjectedDraftEdit?.invoke(p0, p1, p2, p3) ?: false
        },
        onControlPress = { latest.value.onControlPress() },
        onControlRelease = { latest.value.onControlRelease() },
        onPrimaryTap = { latest.value.onPrimaryTap() },
        onCancelSend = { latest.value.onCancelSend() },
        onTogglePendingSend = { latest.value.onTogglePendingSend() },
        onPauseRegeneration = { latest.value.onPauseRegeneration() },
        onPrimaryLongPress = { latest.value.onPrimaryLongPress() },
        onAttach = { latest.value.onAttach() },
        onVoice = { latest.value.onVoice() },
        onVoiceLongPress = { latest.value.onVoiceLongPress() },
        onModelClick = { latest.value.onModelClick() },
        onReasoningClick = { latest.value.onReasoningClick() },
        onAssistantClick = { latest.value.onAssistantClick() },
        onOpenReasoning = { latest.value.onOpenReasoning() },
        onCycleGptSpeed = { latest.value.onCycleGptSpeed() },
        onOpenAssistant = { latest.value.onOpenAssistant() },
        messageActionsEnabled = a.messageActionsEnabled,
        messageBranchEnabled = a.messageBranchEnabled,
        regenerationPreparing = a.regenerationPreparing,
        regenerationTargetKeys = a.regenerationTargetKeys,
        messageSpeechEnabled = a.messageSpeechEnabled,
        messageQuoteEnabled = a.messageQuoteEnabled,
        messageActionsCovered = a.messageActionsCovered,
        historyActionsReadOnly = a.historyActionsReadOnly,
        regenerationTargetsPending = a.regenerationTargetsPending,
        onCopy = { p0 -> latest.value.onCopy(p0) },
        onRegenerate = { p0 -> latest.value.onRegenerate(p0) },
        onSpeak = { p0 -> latest.value.onSpeak(p0) },
        onQuote = { id -> latest.value.onQuote(id) },
        onBranch = { p0 -> latest.value.onBranch(p0) },
        onEditUser = { p0 -> latest.value.onEditUser(p0) },
        editingMessageKey = a.editingMessageKey,
        onCancelMessageEdit = { latest.value.onCancelMessageEdit() },
        onDeleteTurn = { p0 -> latest.value.onDeleteTurn(p0) },
        onRetryStep = { p0 -> latest.value.onRetryStep(p0) },
        onMenuAction = { p0 -> latest.value.onMenuAction(p0) },
        onInteractiveModeChange = { p0 -> latest.value.onInteractiveModeChange(p0) },
        onVisibleCompleted = readOwner ?: { p0 -> latest.value.onVisibleCompleted(p0) },
        onOpenWorkspace = { latest.value.onOpenWorkspace() },
        onVisibleTextAdvance = { p0 -> latest.value.onVisibleTextAdvance(p0) },
        onVisibleToolCard = { key, callId -> latest.value.onVisibleToolCard(key, callId) },
        onTerminalTextAdvance = { key -> latest.value.onTerminalTextAdvance(key) },
        readBackgroundReply = { key -> latest.value.readBackgroundReply(key) },
        onBackgroundTextAdvance = { key, reasoning -> latest.value.onBackgroundTextAdvance(key, reasoning) },
        replyAdmissionRevision = a.replyAdmissionRevision,
        replyAdmissionKeys = a.replyAdmissionKeys,
        workflowClosingKeys = a.workflowClosingKeys,
        onReplyAdmissionReady = { revision -> latest.value.onReplyAdmissionReady(revision) },
        hasCompletionToRead = a.hasCompletionToRead,
    ) }
}

@Composable
internal fun rememberProjectedTurns(state: ChatScreenState): List<ChatTurnUi> =
    remember(TurnSnapshotKey(state.turns), state.submissionPreview, state.acceptedMediaPreviews) {
        val accepted = state.acceptedMediaPreviews.fold(state.turns, ::submissionTurns)
        if (accepted === state.turns) submissionTurns(state.turns, state.submissionPreview)
        else submissionTurns(accepted, state.submissionPreview)
    }

// A retained navigation page is not remounted. Keep only the last committed entry
// snapshot; ordinary streaming recompositions must never move this baseline.
internal class ReplyRouteVisit(var snapshot: ChatTurnUi.Assistant?) {
    var covered = false
    // The visit belongs to one presentation, not to a route name. A cover can
    // interrupt a live reveal: do not turn the unpainted suffix into history
    // just because the page becomes visible again. Don't retain another reply.
    private var applied: java.lang.ref.WeakReference<ChatTurnUi.Assistant>? = null
    fun applied(reply: ChatTurnUi.Assistant?) {
        if (reply == null) applied = null
        else if (applied?.get() !== reply) applied = java.lang.ref.WeakReference(reply)
    }
    fun resumeInPlace(reply: ChatTurnUi.Assistant?, activityReturn: Boolean): Boolean =
        !activityReturn && covered && reply != null && applied?.get() === reply &&
            reply.isStreaming && reply.status == app.daiyu.android.domain.RunStatus.RUNNING &&
            !reply.stopRequested && !reply.workflowPrefixSealed && !reply.cleanupUnconfirmed && reply.reconnectSource == null
}

// Standalone hosts publish directly in composition. The production Activity owns
// its stop and post-refresh snapshot independently of the measured child's lifecycle.
@Composable
private fun returnedFromStop(visit: ReplyRouteVisit, owner: String, ready: Boolean): ReplyReturn? {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var pending by remember(lifecycle, visit, owner) { mutableStateOf<ReplyReturn?>(null) }
    DisposableEffect(lifecycle, visit, owner) {
        var stopped = false
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_STOP -> {
                    stopped = true
                    pending = null
                }
                Lifecycle.Event.ON_RESUME -> if (stopped) {
                    stopped = false
                    pending = ReplyReturn(0L, null)
                }
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    val entry = pending ?: return null
    if (!ready) return null
    SideEffect { if (pending === entry) pending = null }
    return entry
}

// The global call window supplies only status, not callbacks to this page. In the
// Android build a default constructor creates distinct no-op functions. They are
// not new editor input. Never share or relay a real call owner's callbacks.
private val IdleChatCallActions = DoubaoCallActions()

internal fun chatCallActions(active: Boolean, ui: DoubaoCallUi?, supplied: DoubaoCallActions): DoubaoCallActions =
    if (active && ui != null) supplied else IdleChatCallActions

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
internal fun DaiyuChatScreen(
    state: ChatScreenState,
    actions: ChatScreenActions,
    modifier: Modifier = Modifier,
    turnExtras: @Composable (ReplySnapshotKey) -> Unit = {},
    imageLoader: MessageImageLoader? = null,
    assistant: app.daiyu.android.ui.components.AssistantDisplay? = null,
    dedicatedTool: @Composable (WorkStepUi) -> Boolean = { false },
    toolContent: @Composable (WorkStepUi) -> Unit = {},
    composerAttachments: @Composable () -> Unit = {},
    speechMessageId: String? = null,
    callUi: DoubaoCallUi? = null,
    callActions: DoubaoCallActions = IdleChatCallActions,
    callEntryMotion: DoubaoCallMotionState? = null,
    callInProgress: Boolean = false,
    onCallAnchorChanged: (DoubaoCallAnchor) -> Unit = {},
    readAutomaticCompression: (() -> ChatAutomaticCompressionState)? = null,
    speechPreparingMessageId: String? = null,
    menuAvailable: Boolean = true,
    onPresentationReady: (Boolean) -> Unit = {},
    onHistoryHitDraw: (Long) -> Unit = {},
    hasTurnExtras: (ChatTurnUi.Assistant) -> Boolean = { true },
    deliveryCard: @Composable (String, WorkStepUi) -> Unit = { _, _ -> },
    suppliedUserMessageEntrance: UserMessageEntranceMotion? = null,
    presentationRetention: ChatReplyPresentationRetention? = null,
    onViewportCheckpoint: ((ChatViewportAnchor?) -> Unit)? = null,
    mediaParameters: MediaParameterState? = null,
    modelPickerVisible: () -> Boolean = { false },
    activityReturns: ChatActivityReturns? = null,
    historyMotionStream: HistoryMotionStream? = null,
) {
    val screenStart = ReplayFrameProbe.beginSample()
    val routeActive = app.daiyu.android.ui.navigation.LocalPageContentActive.current
    val presentationActive = LocalChatPresentationActive.current && routeActive
    val actions = if (presentationActive) actions else remember(actions) { coveredChatActions(actions) }
    val callActions = chatCallActions(presentationActive, callUi, callActions)
    val drawerSearchOwnsIme = app.daiyu.android.ui.components.LocalConversationDrawerSearchOwnsIme.current
    // Opening the drawer clears chat focus, but the composer keeps following the platform IME to rest.
    val conversationInsets = if (drawerSearchOwnsIme) WindowInsets.navigationBars
        else WindowInsets.navigationBars.union(WindowInsets.ime)
    val motionState = remember(callUi?.sessionKey) { DoubaoCallMotionState() }
    var voiceAnchor by remember(state.conversationKey) { mutableStateOf(Rect.Zero) }
    var composerBounds by remember(state.conversationKey) { mutableStateOf(Rect.Zero) }
    var overlayOrigin by remember { mutableStateOf(Offset.Zero) }
    val callCoordinates = remember(state.conversationKey) { ChatCallAnchorCoordinates() }
    val latestCallAnchorChanged by rememberUpdatedState(onCallAnchorChanged)
    val submittedEdit = state.submissionPreview?.isEdit == true
    val revision = androidx.compose.runtime.key(state.conversationKey) {
        // An attachment edit takes the bubble slot immediately; ordinary revisions retain the exit.
        rememberMessageRevisionExit(state.turns, state.submissionPreview?.takeUnless { it.editMedia != null }, presentationActive)
    }
    val revisionExit = revision?.takeUnless { it.finished }
    val projectedTurns = rememberProjectedTurns(state)
    val displayedTurns = revisionExit?.original ?: projectedTurns
    val presentationTurns = when {
        revision?.regeneration == true -> projectedTurns
        // A preview can hide the previous reply, but only the committed replacement retires it.
        state.submissionPreview?.isEdit == true -> state.turns
        else -> displayedTurns
    }
    val reply = presentationReply(presentationTurns)
    val runtimePhase = state.composer.phase
    var hasPresentedPage by remember(state.conversationKey) { mutableStateOf(false) }
    SideEffect { if (presentationActive) hasPresentedPage = true }
    val (presentation, priorPresentation, mountedRunningReply) = remember(state.conversationKey, reply?.listKey, presentationRetention) {
        val retained = presentationRetention?.find(state.conversationKey, reply?.listKey)
        // A retired row may seed idle history, never a live cursor or a draw receipt.
        val idleHistory = retained == null && runtimePhase == ComposerPhase.IDLE && state.historyReady &&
            state.submissionPreview == null && presentationRetention?.historyHint(state.conversationKey, reply?.listKey) == true
        val canRestoreSnapshot = (retained != null && !retained.stopped && !retained.pauseRequested || idleHistory) &&
            reply != null && !reply.stopRequested && !reply.reasoningStopped
        // The cache holds one row per conversation. A replacement reply can start offscreen,
        // so a committed candidate with history may already contain ink even on a cache miss.
        val enteringWithHistory = retained == null && !presentationActive && !hasPresentedPage &&
            state.historyReady && state.conversationKey != null && state.submissionPreview == null
        // A fresh control for an idle history page has no live cursor to drain. Leaving it
        // unfinished would mount a completed workflow one section per handoff after first draw.
        val coldTerminal = enteringWithHistory && reply != null && !reply.isStreaming &&
            (reply.status == app.daiyu.android.domain.RunStatus.COMPLETED && !reply.stopRequested ||
                reply.status == app.daiyu.android.domain.RunStatus.STOPPED)
        // A request can fail while this page is away. Its retained live cursor may be
        // several sections behind the saved reply; don't resume that cursor on re-entry.
        val failedHistory = reply?.status == app.daiyu.android.domain.RunStatus.FAILED &&
            !reply.isStreaming && !reply.stopRequested && (enteringWithHistory || canRestoreSnapshot)
        val restoreTerminal = runtimePhase == ComposerPhase.IDLE && (coldTerminal || failedHistory ||
            canRestoreSnapshot && reply?.status == app.daiyu.android.domain.RunStatus.COMPLETED)
        val control = if (restoreTerminal) ReplyPresentationControl(reply?.listKey, initiallyLive = false).apply { finish() }
            else retained ?: ReplyPresentationControl(reply?.listKey, reply?.status == app.daiyu.android.domain.RunStatus.RUNNING)
        val reopening = reply?.takeIf { (canRestoreSnapshot || enteringWithHistory) &&
            runtimePhase == ComposerPhase.RUNNING && it.status == app.daiyu.android.domain.RunStatus.RUNNING &&
            !it.stopRequested && !it.reasoningStopped }
        // Do not pin the displaced controller through the remembered mount itself.
        Triple(control, retained?.let { java.lang.ref.WeakReference(it) }, reopening)
    }
    val reusedPresentation = priorPresentation != null
    // A covering route takes both input and content. Activity pauses retain input;
    // sidebar candidates lose authorization without leaving the chat route.
    val ownsInput = app.daiyu.android.ui.navigation.LocalPageInputOwned.current
    val visit = remember(presentation) { ReplyRouteVisit(mountedRunningReply) }
    val readyToReturn = presentationActive && ownsInput && state.historyReady
    // Route coverage has its own handoff. Dropping ownership, changing the live
    // row or entering an edit also discards any unconsumed lifecycle signal.
    val activityEntry = if (activityReturns != null) {
        activityReturns.bind(state, reply, readyToReturn)
    } else if (routeActive && ownsInput && runtimePhase == ComposerPhase.RUNNING &&
        reply != null && state.submissionPreview == null && state.conversationKey != null)
        returnedFromStop(visit, reply.ownerMessageId, readyToReturn) else null
    val activityReturn = activityEntry != null
    val routeReturn = visit.covered && readyToReturn
    val returning = routeReturn || activityReturn
    // If a live delta overtook the measured binding, seed only the prefix already
    // published at resume. The newer rows still render and enter normally.
    // A real activity stop, replaced owner, changed publication or pending
    // submission still takes the complete receive/restore path. The final
    // authoritative refresh is independent of this presentation-only decision.
    val sameBinding = routeReturn && state.submissionPreview == null && state.conversationKey != null &&
        runtimePhase == ComposerPhase.RUNNING && !presentation.pauseRequested && !presentation.stopped &&
        !presentation.finished && visit.resumeInPlace(reply, activityReturn)
    // Only the Activity's matched stop ticket can retire an unplayed backlog
    // on failure. A foreground failure must still drain and fold normally.
    val failedWhileStopped = activityReturn && runtimePhase == ComposerPhase.IDLE &&
        reply?.status == app.daiyu.android.domain.RunStatus.FAILED && !reply.isStreaming
    val returnedWorkflow = if (!returning || sameBinding) null else (activityEntry?.snapshot ?: reply)?.takeIf {
        state.submissionPreview == null && state.conversationKey != null && reply != null &&
            it.status == reply.status && (failedWhileStopped || runtimePhase == ComposerPhase.RUNNING &&
                it.status == app.daiyu.android.domain.RunStatus.RUNNING) &&
            !it.stopRequested && !it.reasoningStopped && !presentation.pauseRequested &&
            !reply.stopRequested && !reply.reasoningStopped &&
            !presentation.stopped && !presentation.finished && it.hasSourceSteps()
    }
    val reopenedRunningReply = returnedWorkflow ?: visit.snapshot
    SideEffect {
        if (returning) {
            visit.snapshot = reopenedRunningReply
            visit.covered = false
        } else if (!routeActive && !ownsInput && hasPresentedPage) visit.covered = true
        if (readyToReturn) visit.applied(reply?.takeIf {
            runtimePhase == ComposerPhase.RUNNING && state.submissionPreview == null && !presentation.pauseRequested &&
                !presentation.stopped && !presentation.finished
        })
    }
    // Read the exact receipt in composition: the final draw can be the only
    // change after an idle, detached reply comes back to the viewport.
    val releaseHistory = presentationActive && ownsInput && state.historyReady && runtimePhase == ComposerPhase.IDLE &&
        state.submissionPreview == null && revisionExit == null && reply != null &&
        reply.status != app.daiyu.android.domain.RunStatus.RUNNING &&
        (presentation.finished || presentation.hasTerminalDrawReceipt(reply))
    SideEffect {
        val conversation = state.conversationKey
        if (presentationActive && conversation != null && reply != null) {
            if (reply.status == app.daiyu.android.domain.RunStatus.RUNNING)
                presentationRetention?.retain(conversation, reply.listKey, presentation)
            else if (releaseHistory)
                presentationRetention?.releaseToHistory(conversation, reply, presentation, priorPresentation?.get())
        }
    }
    val conversationKey = state.conversationKey
    val previousKey = reply?.listKey
    val submittedSuccessor = rememberUpdatedState(conversationKey to TurnSnapshotKey(displayedTurns))
    val replayScreenId = remember { ChatGeometryTrace.newId() }
    // Project before creating the effects: even their setup lambdas can outlive this screen snapshot.
    val bindingStatus = reply?.status?.name
    val bindingHistoryReady = state.historyReady
    val bindingRetentionId = presentationRetention?.diagnosticId
    if (ChatGeometryTrace.active) {
        // The same control can survive the candidate becoming the owning page. Mount-only
        // flags cannot tell when its already-mounted workflow was allowed to play.
        val reopenSnapshotCaptured = reopenedRunningReply != null
        val resumeRevision = activityEntry?.revision
        val boundRevision = state.contentRevision
        val boundParts = reply?.content?.size
        DisposableEffect(presentation, presentationActive, state.historyReady, reply?.status, runtimePhase, activityReturn) {
            if (ChatGeometryTrace.active) ChatGeometryTrace.sample("reply_presentation_state",
                "screen" to replayScreenId,
                "conversation" to ChatGeometryTrace.replayOwnerId(conversationKey),
                "row" to ChatGeometryTrace.replayOwnerId(previousKey), "reply" to presentation.diagnosticId,
                "scope" to presentation.workflowScope.diagnosticId, "status" to bindingStatus,
                "active" to presentationActive, "history_ready" to bindingHistoryReady,
                "runtime_phase" to runtimePhase.name, "retained_route_return" to routeReturn,
                "activity_return" to activityReturn, "resume_revision" to resumeRevision,
                "content_revision" to boundRevision, "parts" to boundParts,
                "reopen_snapshot_captured" to reopenSnapshotCaptured)
            onDispose { }
        }
    }
    DisposableEffect(presentation) {
        val bindingReplyId = presentation.diagnosticId
        val bindingScopeId = presentation.workflowScope.diagnosticId
        val bindingRuntimePhase = runtimePhase.name
        fun traceBinding(phase: String) {
            if (ChatGeometryTrace.active) ChatGeometryTrace.sample("reply_presentation_binding",
                "phase" to phase, "screen" to replayScreenId, "retention" to bindingRetentionId,
                "conversation" to ChatGeometryTrace.replayOwnerId(conversationKey),
                "row" to ChatGeometryTrace.replayOwnerId(previousKey), "reply" to bindingReplyId,
                "scope" to bindingScopeId, "retention_hit" to reusedPresentation,
                "status_at_mount" to bindingStatus, "runtime_phase_at_mount" to bindingRuntimePhase,
                "active_at_mount" to presentationActive, "history_ready_at_mount" to bindingHistoryReady)
        }
        traceBinding("mount")
        onDispose {
            traceBinding("unmount")
            val (conversation, snapshot) = submittedSuccessor.value
            val rows = snapshot.turns
            if (conversation == conversationKey && previousKey != null && presentationReply(rows)?.listKey != previousKey &&
                rows.any { it.listKey == previousKey }) presentation.finish()
        }
    }
    SideEffect {
        if (reply?.status == app.daiyu.android.domain.RunStatus.RUNNING)
            presentation.observeLive(runtimeOwnsRun = presentationActive && runtimePhase != ComposerPhase.IDLE)
        if (reply?.reasoningStopped == true) presentation.stopAtVisible()
        if (state.composer.preparingSendKey != null) presentation.pause(false)
        when (runtimePhase) {
            ComposerPhase.PAUSED -> presentation.pause(true)
            ComposerPhase.RUNNING -> presentation.pause(false)
            ComposerPhase.IDLE -> Unit
        }
    }
    val playback = remember(presentation, runtimePhase) { ReplyPlayback(presentation, runtimePhase == ComposerPhase.PAUSED) }
    val presentationOnly = presentationActive && runtimePhase == ComposerPhase.IDLE && reply?.let(presentation::needsComposerControls) == true
    val composerPhase = if (!presentationOnly) runtimePhase else if (playback.paused) ComposerPhase.PAUSED else ComposerPhase.RUNNING
    val terminalReplyHoldingPause = presentationActive && composerPhase == ComposerPhase.RUNNING &&
        reply?.status == app.daiyu.android.domain.RunStatus.COMPLETED
    val latestReply by remember { mutableStateOf(reply, androidx.compose.runtime.referentialEqualityPolicy()) }
        .apply { value = reply }
    val latestRuntimePhase by rememberUpdatedState(runtimePhase)
    LaunchedEffect(presentation, terminalReplyHoldingPause) {
        if (!terminalReplyHoldingPause) return@LaunchedEffect
        // A short handoff is normal. Record only a sustained mismatch, with no chat identifiers or text.
        delay(2_000)
        val terminal = latestReply ?: return@LaunchedEffect
        val runtime = latestRuntimePhase
        if (terminal.status != app.daiyu.android.domain.RunStatus.COMPLETED ||
            runtime != ComposerPhase.RUNNING && !(runtime == ComposerPhase.IDLE && presentation.needsComposerControls(terminal))) {
            return@LaunchedEffect
        }
        Log.w("DaiyuReplyControl", "completed_reply_holds_pause runtime=${runtime.name} " +
            "presentationPending=${presentation.pending(terminal)} " +
            "terminalDrawReceipt=${presentation.hasTerminalDrawReceipt(terminal)} " +
            "gates=${presentation.terminalGates(terminal) ?: "not_observed"}")
    }
    SideEffect {
        reply?.let(presentation::updateFeedback)
        if (app.daiyu.android.diagnostics.ChatGeometryTrace.active && reply != null)
            app.daiyu.android.diagnostics.ChatGeometryTrace.record("reply_presentation",
                "runtime_phase" to runtimePhase.name, "composer_phase" to composerPhase.name,
                "presentation_only" to presentationOnly, "status" to reply.status.name,
                "active" to presentationActive, "pending" to presentation.pending(reply),
                "terminal_draw_receipt" to presentation.hasTerminalDrawReceipt(reply),
                "finished" to presentation.finished, "paused" to playback.paused,
                "stopped" to presentation.stopped,
                "terminal_feedback" to presentation.permitsTerminalFeedback(reply))
    }
    // The editor, its action wrapper and the header do not own the row snapshot.
    // Preserve every appearance/control input, including a changed completion owner.
    val controlKey = if (presentationOnly) "presentation:${state.conversationKey}:${reply?.actionKey}"
        else state.composer.controlOwnerKey
    val composer = remember(state.composer, composerPhase, presentationOnly, controlKey) {
        state.composer.copy(phase = composerPhase, presentationOnly = presentationOnly, controlOwnerKey = controlKey)
    }
    val composerActions = remember(actions, runtimePhase, playback, presentation) {
        actions.copy(
            onPrimaryTap = {
                if (runtimePhase == ComposerPhase.IDLE) presentation.pause(!playback.paused)
                else actions.onPrimaryTap()
            },
            onPrimaryLongPress = {
                if (runtimePhase == ComposerPhase.IDLE) presentation.stopAtVisible()
                else actions.onPrimaryLongPress()
            },
        )
    }
    val userMessageEntrance = suppliedUserMessageEntrance ?:
        rememberUserMessageEntrance(state.userMessageEntrance, presentationActive, awaitPlacement = true)
    SideEffect { userMessageEntrance?.request?.revisionReady = revisionExit == null }
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val view = LocalView.current
    val density = LocalDensity.current
    val ime = WindowInsets.ime
    val imeSource = WindowInsets.imeAnimationSource
    val imeTarget = WindowInsets.imeAnimationTarget
    val navigationBars = WindowInsets.navigationBars
    val latestCallIme by rememberUpdatedState {
        fun effective(insets: WindowInsets): Int = if (drawerSearchOwnsIme) 0 else
            (insets.getBottom(density) - navigationBars.getBottom(density)).coerceAtLeast(0)
        DoubaoCallImeInsets(effective(ime), effective(imeSource), effective(imeTarget))
    }
    val drawerTraceInput = remember(view) { DrawerTraceInput() }
    BindDrawerTraceInput(drawerTraceInput)
    val drawerImeTrace = remember(view) { DrawerImeGeometryTrace() }
    val drawnDrawerImeTrace = remember(view) { DrawerImeGeometryTrace("drawer_ime_draw") }
    val traceDrawerIme by rememberUpdatedState { trace: DrawerImeGeometryTrace ->
        if (ChatGeometryTrace.active && presentationActive && !drawerSearchOwnsIme) {
            trace.record(view, callCoordinates.composer, drawerTraceInput.blocked,
                ime.getBottom(density), imeSource.getBottom(density), imeTarget.getBottom(density),
                navigationBars.getBottom(density), with(density) { ChatComposerBottomPadding.roundToPx() })
        } else trace.reset()
    }
    DisposableEffect(view, presentationActive, callCoordinates) {
        callCoordinates.reported = null
        if (presentationActive) {
            val observer = view.viewTreeObserver
            val listener = android.view.ViewTreeObserver.OnPreDrawListener {
                traceDrawerIme(drawerImeTrace)
                true
            }
            observer.addOnPreDrawListener(listener)
            onDispose {
                if (observer.isAlive) observer.removeOnPreDrawListener(listener)
                else view.viewTreeObserver.removeOnPreDrawListener(listener)
            }
        } else {
            // Reset once at cover time; a retained hidden page must not keep a pre-draw callback.
            traceDrawerIme(drawerImeTrace)
            onDispose { }
        }
    }
    val statusBars = WindowInsets.statusBarsIgnoringVisibility
    val stableStatusBars = remember(view, statusBars) { NativeChatStatusBarInsets(view, statusBars) }
    var draftFocused by remember { mutableStateOf(false) }
    var inputDismissInProgress by remember { mutableStateOf(false) }
    val dismissInputOnTap = chatInputDismissTapModifier {
        if (presentationActive && draftFocused && !app.daiyu.android.ui.components.InputDismissal.insideInput) {
            inputDismissInProgress = true
            try {
                hideChatInputIme(focus, keyboard, view, source = "chat_outside_tap")
            } finally {
                inputDismissInProgress = false
            }
        }
    }
    val headerGeometry = remember { ChatHeaderGeometry() }
    val floatingPanel = mediaParameters?.takeIf { actions.editingMessageKey == null &&
        composer.preparingSendKey == null && composer.regenerationPreparingKey == null &&
        composer.pendingSendPaused == null && composer.mediaSubmissionKey == null &&
        (composer.phase == ComposerPhase.IDLE || composer.presentationOnly) }
    val mediaLayer = mediaParameterLayer(state.conversationKey, floatingPanel, modelPickerVisible,
        presentationActive && composer.enabled)
    val floatingContent = mediaLayer?.takeIf { it.panel.expanded }?.floating
    val assistantLabel = state.composer.assistantLabel
    val modelLabel = state.composer.modelLabel
    val balance = state.balanceState
    val title = state.title
    val screenControlMode = state.screenControlMode
    val questionCardMode = state.questionCardMode
    val interactiveModeChangeEnabled = state.interactiveModeChangeEnabled
    val automaticCompressionPending = state.automaticCompressionPending
    val automaticCompression = state.automaticCompression
    val progressText = state.progressText
    val statusVisible = progressText != null
    // Only an image reference chip subscribes to this lookup. A new immutable
    // publication must be visible even when the old and new rows compare equal.
    val quoteRows = rememberUpdatedState(TurnSnapshotKey(state.turns))
    val quoteArchive = state.indexedHistory
    val quoteLookup = remember(quoteRows, quoteArchive) {
        { source: String ->
            quoteRows.value.turns.firstNotNullOfOrNull { turn ->
                turn.firstQuotedImage()?.takeIf { turn.messageQuoteLocator() == source }
            } ?: quoteArchive?.quoteImage(source)
        }
    }
    ChatMenuLayer(modifier.fillMaxSize()) {
    Box(Modifier.fillMaxSize().traceChatTextSelection(ChatSelectionSurface.CHAT).onGloballyPositioned {
        overlayOrigin = it.positionInRoot()
        callCoordinates.host = it
    }) {
    Column(
        Modifier.fillMaxSize().background(MiuixTheme.colorScheme.background),
    ) {
        // The draw node reads the latest callbacks and the live insets. A new row
        // snapshot alone must not replace the modifier on the subcomposition host.
        val layerFrame = remember(conversationInsets, callCoordinates, drawnDrawerImeTrace, presentationActive) {
            Modifier.windowInsetsPadding(conversationInsets).drawWithContent {
                // Compose may finish an insets-driven layout after Android's pre-draw callback.
                // Publish only the coordinates of the frame the user is about to see.
                if (presentationActive) callCoordinates.read()?.copy(imeInsets = latestCallIme())?.let { anchor ->
                    if (anchor != callCoordinates.reported) {
                        callCoordinates.reported = anchor
                        latestCallAnchorChanged(anchor)
                    }
                }
                traceDrawerIme(drawnDrawerImeTrace)
                drawContent()
            }
        }
        // Keep message publication out of both fixed slots. The editor reads the
        // current rows through quoteLookup only when it needs a quoted message.
        val headerSlot: @Composable (LayerBackdrop?) -> Unit = remember(
            stableStatusBars, title, actions, dismissInputOnTap, headerGeometry, assistantLabel, modelLabel,
            screenControlMode, questionCardMode, interactiveModeChangeEnabled, automaticCompression,
            automaticCompressionPending, readAutomaticCompression, menuAvailable, progressText,
        ) {
            { backdrop ->
                val headerStart = ReplayFrameProbe.beginSample()
                // Reserve the status bar only for the fixed controls; the scrolling backdrop reaches the window edge.
                Column(Modifier.windowInsetsPadding(stableStatusBars)) {
                    ChatTopBar(title, actions, dismissImeOnTap = dismissInputOnTap, backdrop = backdrop,
                        modifier = Modifier.onGloballyPositioned { headerGeometry.title = it },
                        assistantLabel = assistantLabel, modelLabel = modelLabel,
                        screenControlMode = screenControlMode,
                        questionCardMode = questionCardMode,
                        interactiveModeChangeEnabled = interactiveModeChangeEnabled,
                        automaticCompression = automaticCompression, automaticCompressionPending = automaticCompressionPending,
                        readAutomaticCompression = readAutomaticCompression, menuAvailable = menuAvailable)
                    progressText?.let { progress ->
                        top.yukonga.miuix.kmp.basic.Text(progress,
                            modifier = dismissInputOnTap.testTag("chat-status").fillMaxWidth()
                                .onGloballyPositioned { headerGeometry.status = it }
                                .background(MiuixTheme.colorScheme.background).padding(horizontal = 16.dp, vertical = 4.dp)
                                .semantics { liveRegion = LiveRegionMode.Polite },
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            style = MiuixTheme.textStyles.footnote1)
                    }
                }
                ReplayFrameProbe.finishSample(ReplayFrameProbe.Work.HEADER_SLOT, headerStart)
            }
        }
        // Only the attachment lane needs a replacement panel callback. Draft
        // ownership, permissions and the current editor are read inside it.
        val attachmentSlot = rememberChatSlot(composerAttachments)
        val editorSlot: @Composable (LayerBackdrop?) -> Unit = remember(
            composer, composerActions, floatingPanel, mediaLayer, assistant, balance, callCoordinates,
            callUi, motionState, callEntryMotion, callInProgress, presentationActive, callActions,
            submittedEdit, imageLoader, quoteLookup, attachmentSlot,
        ) {
            { backdrop ->
                val editorStart = ReplayFrameProbe.beginSample()
                ChatComposer(composer, composerActions, mediaParameters = floatingPanel, mediaLayer = mediaLayer, assistant = assistant, balanceState = balance, backdrop = backdrop,
                    modifier = Modifier.onGloballyPositioned {
                        composerBounds = it.boundsInRoot()
                        callCoordinates.composer = it
                    },
                    onVoiceAnchorBounds = { voiceAnchor = it },
                    onVoiceAnchorCoordinates = { callCoordinates.voice = it }, callUi = callUi, callMotion = motionState.takeIf { callUi != null }, callEntryMotion = callEntryMotion,
                    callInProgress = callInProgress,
                    onInputFocusChanged = { focused ->
                        draftFocused = focused
                        if (presentationActive && focused && callUi?.presentation == DoubaoCallPresentation.EXPANDED) callActions.onMinimize()
                    }, isInputDismissInProgress = { inputDismissInProgress },
                    hideSubmittedEditAttachments = submittedEdit, quoteImageLoader = imageLoader,
                    quoteImage = quoteLookup, attachmentContent = attachmentSlot)
                ReplayFrameProbe.finishSample(ReplayFrameProbe.Work.EDITOR_SLOT, editorStart)
            }
        }
        ChatConversationLayers(Modifier.weight(1f).then(layerFrame), header = headerSlot,
            floatingContent = floatingContent, composer = editorSlot, messages = { topInset, bottomInset, messageBackdrop ->
            val messageStart = ReplayFrameProbe.beginSample()
            androidx.compose.runtime.key(state.conversationKey) {
                // The message slot has a single measured root. Never insert a welcome row into
                // the indexed list or let the animation intercept taps, scrolling or send.
                Box(Modifier.fillMaxSize()) {
                androidx.compose.runtime.CompositionLocalProvider(LocalDeliveryCard provides deliveryCard,
                    LocalHistoryMotionStream provides historyMotionStream) {
                ChatMessageList(displayedTurns, actions, Modifier.fillMaxSize().then(dismissInputOnTap)
                    .traceChatTextSelection(ChatSelectionSurface.LIST)
                    .onGloballyPositioned { headerGeometry.messages = it }
                    .drawWithContent { headerGeometry.trace(statusVisible); drawContent() },
                    state.scrollRequest, turnExtras, imageLoader, dedicatedTool, toolContent, bottomInset, state.timeline, state.compressionActivity,
                    speechMessageId = speechMessageId, speechPreparingMessageId = speechPreparingMessageId, compressionActivities = state.compressionActivities,
                    onPresentationReady = onPresentationReady, onHistoryHitDraw = onHistoryHitDraw, historyReady = state.historyReady,
                    indexedHistory = state.indexedHistory, indexedPrefixSize = state.indexedPrefixSize,
                    retainUnconfirmedRows = !state.historyReady, userMessageEntrance = userMessageEntrance,
                    hasTurnExtras = hasTurnExtras, replyPlayback = playback, submissionPreview = state.submissionPreview,
                    revisionExit = revisionExit, regeneration = revision?.takeIf { it.regeneration },
                    reopenedRunningReply = reopenedRunningReply, localSendFailure = state.localSendFailure,
                    awaitingActivityPage = activityReturns?.placementGuard(state, reply),
                    alignActivityReturn = activityReturn && returnedWorkflow != null,
                    onViewportCheckpoint = onViewportCheckpoint, headerTopInset = topInset, messageBackdrop = messageBackdrop)
                }
                EmptyChatWelcome(visible = state.showChatWelcome() && displayedTurns.isEmpty(),
                    topInset = topInset, bottomInset = bottomInset)
                }
            }
            ReplayFrameProbe.finishSample(ReplayFrameProbe.Work.MESSAGE_SLOT, messageStart)
        })
    }
    if (callUi != null && voiceAnchor.width > 0f) {
        DoubaoCallOverlay(callUi, callActions,
            anchorBounds = voiceAnchor.translate(-overlayOrigin),
            composerTop = composerBounds.takeIf { it.height > 0f }?.top?.minus(overlayOrigin.y),
            motion = motionState)
    }
    }
    }
    ReplayFrameProbe.finishSample(ReplayFrameProbe.Work.SCREEN, screenStart)
}
