package app.daiyu.android.ui.screens.chat.conversation

import app.daiyu.android.diagnostics.RuntimeDiagnostics.ComposerStep
import app.daiyu.android.diagnostics.RuntimeDiagnostics.ComposerSignal as Signal
import app.daiyu.android.diagnostics.RuntimeDiagnostics
import app.daiyu.android.diagnostics.RuntimeDiagnostics.AttachmentKind
import app.daiyu.android.diagnostics.RuntimeDiagnostics.AttachmentPhase
import app.daiyu.android.ui.components.managedInput

import app.daiyu.android.ui.icons.ChatContextMark
import app.daiyu.android.ui.icons.ChatPreviewIcons
import androidx.compose.foundation.layout.height
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.spring
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import app.daiyu.android.ui.components.clearManagedInputFocus
import app.daiyu.android.ui.components.hideChatInputIme
import app.daiyu.android.ui.components.requestChatImeHide
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.updateTransition
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imeAnimationSource
import androidx.compose.foundation.layout.imeAnimationTarget
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import app.daiyu.android.ui.components.AssistantDisplay
import app.daiyu.android.ui.components.AssistantAvatar
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.interaction.MutableInteractionSource
import app.daiyu.android.ui.haptics.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.foundation.border
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.material3.Icon
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.draw.drawWithContent
import app.daiyu.android.diagnostics.ComposerDeleteTrace
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.getValue
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.Modifier
import app.daiyu.android.ui.icons.modelNameOpticalAlignment
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.dp
import app.daiyu.android.ui.icons.ModelBrandIcon
import app.daiyu.android.ui.icons.DaiyuIcons
import app.daiyu.android.ui.icons.daiyuIconColor
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal val ChatComposerVisualTopInset = 10.dp
internal val ChatComposerBottomPadding = 16.dp
internal val ComposerHeaderControlHeight = 26.dp

private enum class ComposerHeaderAction { NONE, QUEUE, CANCEL_EDIT }

private enum class ContextMode(val clickLabel: String) {
    PERCENT("显示上下文实际用量"), TOKENS("显示主模型输出速度"), SPEED("显示上下文百分比");

    fun next() = entries[(ordinal + 1) % entries.size]
}

// The ticker belongs to the visible speed label, not the entire chat or the mode animation.
@Composable
private fun mainSpeedLabel(read: (() -> String)?): String {
    if (read == null) return "0t/s"
    var speed by remember(read) { mutableStateOf(read()) }
    androidx.compose.runtime.LaunchedEffect(read) {
        while (true) {
            kotlinx.coroutines.delay(500L)
            speed = read()
        }
    }
    return speed
}

private class TextActionImeEditor(
    val generation: Long,
    val editingMessageKey: String?,
    val references: ComposerReferences,
    val selectionStart: Int,
    val selectionEnd: Int,
)

@OptIn(ExperimentalFoundationApi::class, ExperimentalLayoutApi::class)
@Composable
internal fun ChatComposer(state: ComposerUi, actions: ChatScreenActions, modifier: Modifier = Modifier, assistant: AssistantDisplay? = null,
    balanceState: app.daiyu.android.balance.BalanceState? = null,
    backdrop: top.yukonga.miuix.kmp.blur.LayerBackdrop? = null,
    onInputFocusChanged: (Boolean) -> Unit = {},
    isInputDismissInProgress: () -> Boolean = { false },
    onOpenWorkspace: () -> Unit = actions.onOpenWorkspace,
    onVoiceAnchorBounds: (Rect) -> Unit = {},
    onVoiceAnchorCoordinates: (androidx.compose.ui.layout.LayoutCoordinates) -> Unit = {},
    callUi: DoubaoCallUi? = null,
    callMotion: DoubaoCallMotionState? = null,
    callEntryMotion: DoubaoCallMotionState? = null,
    callInProgress: Boolean = false,
    hideSubmittedEditAttachments: Boolean = false,
    quoteImageLoader: MessageImageLoader? = null, quoteImage: (String) -> MessageImageUi? = { null },
    mediaParameters: MediaParameterState? = null,
    mediaLayer: MediaParameterLayer? = null,
    peerReply: Boolean = false,
    attachmentContent: @Composable () -> Unit = {}) {
    var lifecycleDismissInProgress by remember { mutableStateOf(false) }
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val view = LocalView.current
    val pageActive = app.daiyu.android.ui.navigation.LocalPageContentActive.current && LocalChatPresentationActive.current
    val routeInputOwned = app.daiyu.android.ui.navigation.LocalPageInputOwned.current
    val drawerBlocksInput = app.daiyu.android.ui.components.LocalConversationDrawerBlocksIme.current
    val drawerSearchOwnsIme = app.daiyu.android.ui.components.LocalConversationDrawerSearchOwnsIme.current
    val inputOwned = routeInputOwned && !drawerBlocksInput
    var inputFocused by remember { mutableStateOf(false) }
    val ime = WindowInsets.ime
    val imeSource = WindowInsets.imeAnimationSource
    val imeTarget = WindowInsets.imeAnimationTarget
    val density = LocalDensity.current
    // A final insets dispatch can arrive before the first (or last) animation frame.
    // Keep the connection until the current inset AND the animation endpoints rest.
    val imeStillOnScreen by remember(ime, imeSource, imeTarget, density) {
        derivedStateOf { maxOf(ime.getBottom(density), imeSource.getBottom(density), imeTarget.getBottom(density)) > 0 }
    }
    fun traceEditorIme(event: String, stage: String) {
        val trace = app.daiyu.android.diagnostics.ChatGeometryTrace
        if (!trace.active) return
        val rootIme = androidx.core.view.ViewCompat.getRootWindowInsets(view)
            ?.getInsets(androidx.core.view.WindowInsetsCompat.Type.ime())?.bottom
        trace.record(event, "stage" to stage, "ime_inset_px" to ime.getBottom(density),
            "ime_source_px" to imeSource.getBottom(density), "ime_target_px" to imeTarget.getBottom(density),
            "root_ime_inset_px" to rootIme, "editor_focused" to inputFocused,
            "window_focused" to view.hasWindowFocus())
    }
    // Retain only the already-served editor. Disabling it or making it read-only
    // would switch Gboard to a different layout in the middle of the hide.
    val holdClosingEditor = drawerBlocksInput && routeInputOwned && !drawerSearchOwnsIme &&
        inputFocused && imeStillOnScreen && (state.enabled || state.drawerKeepsComposerAppearance)
    val retainInputConnection = inputOwned || holdClosingEditor
    var exitingTextEditor by remember { mutableStateOf<TextActionImeEditor?>(null) }
    val exitEditor = exitingTextEditor?.takeIf { inputOwned && pageActive && inputFocused }
    val fieldGeneration = exitEditor?.generation ?: state.editorGeneration
    val fieldEditingKey = if (exitEditor != null) exitEditor.editingMessageKey else actions.editingMessageKey
    val editorFocus = remember(fieldGeneration, fieldEditingKey) { FocusRequester() }
    // The real animation endpoints lag the final root-inset dispatch. Keep the exact
    // served field alive until they rest, even if the send replaces the draft generation.
    androidx.compose.runtime.LaunchedEffect(exitingTextEditor, exitEditor, imeStillOnScreen) {
        val pending = exitingTextEditor ?: return@LaunchedEffect
        if (exitEditor == null || !view.hasWindowFocus()) {
            exitingTextEditor = null
        } else if (!imeStillOnScreen) {
            try { clearManagedInputFocus(view, hideIme = {}) { focus.clearFocus(force = true) } }
            finally { if (exitingTextEditor === pending) exitingTextEditor = null }
        }
    }
    // ModalNavigationDrawer requests focus as soon as it opens, including when its
    // motion ends before the keyboard does. Reject that transfer until the IME rests.
    DisposableEffect(editorFocus, holdClosingEditor) {
        val captured = holdClosingEditor && editorFocus.captureFocus()
        onDispose { if (captured) editorFocus.freeFocus() }
    }
    androidx.compose.runtime.LaunchedEffect(retainInputConnection) {
        if (!retainInputConnection && inputFocused) {
            app.daiyu.android.ui.components.InputDismissal.run { focus.clearFocus(force = true) }
        }
    }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val editing = actions.editingMessageKey != null
    val toolEntriesEnabled = pageActive && (state.enabled || state.toolsAvailableDuringSend)
    val toolbarEnabled = toolEntriesEnabled && !editing
    val attachmentEnabled = if (editing) pageActive && state.enabled else toolEntriesEnabled
    val regenerating = state.regenerationPreparingKey != null
    val visualEnabled = state.enabled || state.gptSpeedSaving || regenerating || state.toolsAvailableDuringSend ||
        state.drawerKeepsComposerAppearance
    val colors = MiuixTheme.colorScheme
    val appearance = chatActionColors()
    val chrome = chatChromeColors().copy(accent = conversationColors().accent)
    val contextColor = if (visualEnabled) chatChromeColors().accent else colors.disabledOnSurface
    val dark = colors.background.luminance() < .3f
    val dividerColor = if (dark) Color(0xFFC8B5EB).copy(alpha = .12f) else Color(0xFF9280B5).copy(alpha = .14f)
    val currentEditorGeneration by rememberUpdatedState(state.editorGeneration)
    val currentEditorEnabled by rememberUpdatedState(state.enabled)
    val currentDraft by rememberUpdatedState(state.text)
    var composingSource by remember(state.editorGeneration, actions.editingMessageKey) { mutableStateOf<Pair<String, TextRange>?>(null) }
    val references = remember(state.text, composingSource) {
        ComposerReferences(state.text, composingSource?.takeIf { it.first == state.text }?.second?.let { it.min until it.max })
    }
    // Focus only for a newly added quote, never for a restored draft or a switched conversation.
    val quoteCount = references.references.count { it.quote != null }
    val previousQuotes = remember(state.draftOwnerKey, editorFocus) { intArrayOf(quoteCount) }
    androidx.compose.runtime.LaunchedEffect(previousQuotes, quoteCount) {
        val added = quoteCount > previousQuotes[0]
        previousQuotes[0] = quoteCount
        if (added && inputOwned && pageActive && state.enabled && !editing && exitEditor == null && view.hasWindowFocus()) {
            editorFocus.requestFocus()
            keyboard?.show()
        }
    }
    val textExit = remember { ComposerTextExit() }
    val outgoingText = textExit.outgoing(state, pageActive && !editing)
    fun editReferenceDraft(next: String, start: Int, end: Int): Boolean {
        if (!pageActive) return false
        val edit = actions.onProjectedDraftEdit
        if (edit != null) return edit(references.source, next, start, end)
        actions.onTextChange(next)
        actions.onSelectionChange(start, end)
        return true
    }
    var contextMode by rememberSaveable { mutableStateOf(ContextMode.PERCENT) }
    var attachments by remember(state.editorGeneration, actions.editingMessageKey, attachmentEnabled) { mutableStateOf(false) }
    var voiceModes by remember(state.editorGeneration, toolbarEnabled, state.voiceModes, callUi?.sessionKey) { mutableStateOf(false) }
    val voiceMenuEnabled = toolbarEnabled && state.voiceModes.isNotEmpty()
    var queueOpened by rememberSaveable(state.draftOwnerKey) { mutableStateOf(false) }
    var focusQueuedDraft by remember(state.draftOwnerKey) { mutableStateOf(false) }
    if (queueOpened && pageActive) {
        val scope = rememberCoroutineScope()
        var editingId by remember { mutableStateOf<String?>(null) }
        QueuedMessagesDialog(state.queuedMessages, onCancel = actions.onCancelQueuedSupplement,
            onDismiss = { queueOpened = false }, editingId = editingId, onEdit = { id ->
                if (editingId == null) {
                    editingId = id
                    scope.launch {
                        try {
                            if (actions.onEditQueuedSupplement(id)) {
                                queueOpened = false
                                focusQueuedDraft = true
                            }
                        } finally { editingId = null }
                    }
                }
            })
    }
    androidx.compose.runtime.LaunchedEffect(focusQueuedDraft, editorFocus) {
        if (focusQueuedDraft) {
            androidx.compose.runtime.withFrameNanos { }
            focusQueuedDraft = false
            if (pageActive && inputOwned && state.enabled && !editing && exitEditor == null) {
                editorFocus.requestFocus()
                keyboard?.show()
            }
        }
    }
    val hasText = state.text.isNotBlank() || state.editingMessageCanSubmit || state.imageSendAvailable || state.videoSendAvailable
    val preparingSend = state.preparingSendKey != null
    val mediaSubmitting = state.mediaSubmissionKey != null
    val pendingSendControl = state.pendingSendPaused != null
    val submitting = preparingSend || regenerating || pendingSendControl
    val textAction = hasText && !submitting
    val emptyIdleSend = !hasText && !submitting && state.phase == ComposerPhase.IDLE
    val outputPanel = mediaParameters?.takeIf { !editing && !submitting && !mediaSubmitting &&
        (state.phase == ComposerPhase.IDLE || state.presentationOnly && textAction) }
    val needsParameters = outputPanel != null && !outputPanel.ready
    val compressionBlocked = !needsParameters && !mediaSubmitting && !submitting && state.mainContextCompressing && textAction && state.sendsDirectly
    val primaryEnabled = !needsParameters && (pendingSendControl || !mediaSubmitting && !state.regenerationPausing && (regenerating || preparingSend || if (textAction) state.textActionEnabled() else state.enabled && state.phase != ComposerPhase.IDLE))
    val primaryVisualEnabled = !needsParameters && (pendingSendControl || !mediaSubmitting && (submitting || if (textAction) state.copy(enabled = visualEnabled).textActionEnabled()
        else visualEnabled && state.phase != ComposerPhase.IDLE))
    val primaryIcon = when {
        pendingSendControl -> if (state.pendingSendPaused == true) ChatPreviewIcons.Play else ChatPreviewIcons.Pause
        regenerating -> ChatPreviewIcons.Pause
        preparingSend -> ChatPreviewIcons.Pause
        mediaSubmitting -> ChatPreviewIcons.Send
        state.phase == ComposerPhase.PAUSED && !hasText -> ChatPreviewIcons.Play
        textAction && state.phase != ComposerPhase.IDLE && !state.presentationOnly -> ChatPreviewIcons.Append
        textAction -> ChatPreviewIcons.Send
        state.phase == ComposerPhase.RUNNING -> ChatPreviewIcons.Pause
        else -> ChatPreviewIcons.Send
    }
    val primaryLabel = when {
        pendingSendControl -> if (state.pendingSendPaused == true) "继续" else "暂停"
        regenerating -> if (state.regenerationPausing) "正在暂停" else "暂停"
        mediaSubmitting -> "发送"
        preparingSend && state.waitingForPresentation -> "取消排队发送"
        preparingSend -> "取消发送"
        state.phase == ComposerPhase.PAUSED && !hasText -> "继续"
        textAction && state.supplementPending && !state.presentationOnly -> "等待接入引导"
        textAction && state.phase != ComposerPhase.IDLE && !state.presentationOnly -> "追加消息"
        editing -> "保存并重新生成"
        textAction -> "发送"
        state.phase == ComposerPhase.RUNNING -> "暂停"
        else -> "发送"
    }
    val hasDraftText = state.text.isNotBlank()
    val primaryClickable = pageActive && (primaryEnabled || compressionBlocked)
    fun traceTextAction(tap: Boolean) {
        if (!RuntimeDiagnostics.enabled) return
        val append = state.phase != ComposerPhase.IDLE && !state.presentationOnly
        RuntimeDiagnostics.composerAdmission(when {
            tap -> if (append) ComposerStep.APPEND_TAP else ComposerStep.SEND_TAP
            append -> ComposerStep.APPEND_DISABLED
            else -> ComposerStep.SEND_DISABLED
        }) {
            if (compressionBlocked) add(Signal.COMPRESSION_BLOCK)
            if (exitingTextEditor != null) add(Signal.EXITING_EDITOR)
            if (append && !state.supplementAvailable) add(Signal.APPEND_UNAVAILABLE)
            if (state.supplementPending) add(Signal.APPEND_PENDING)
            if (state.imageSendBlocked || state.videoSendBlocked) add(Signal.MEDIA_BLOCK)
            if (state.dictationPreview) add(Signal.DICTATION)
            if (state.editingMessageBlocked) add(Signal.EDIT_BLOCK)
            if (!state.enabled) add(Signal.EDITOR_DISABLED)
            if (!pageActive) add(Signal.PAGE_INACTIVE)
        }
    }
    androidx.compose.runtime.LaunchedEffect(pageActive, state.phase, primaryLabel, primaryClickable,
        primaryVisualEnabled, hasDraftText, state.editingMessageCanSubmit, state.imageSendAvailable,
        state.videoSendAvailable, compressionBlocked, state.presentationOnly) {
        val trace = app.daiyu.android.diagnostics.ChatGeometryTrace
        if (textAction && !primaryEnabled && !state.drawerKeepsComposerAppearance) traceTextAction(tap = false)
        if (trace.active) trace.sample("chat_composer_primary", "phase" to state.phase.name,
            "action" to primaryLabel, "clickable" to primaryClickable, "visual_enabled" to primaryVisualEnabled,
            "page_active" to pageActive, "draft_present" to hasDraftText,
            "edit_available" to state.editingMessageCanSubmit, "image_available" to state.imageSendAvailable,
            "video_available" to state.videoSendAvailable, "compression_blocked" to compressionBlocked,
            "presentation_only" to state.presentationOnly)
    }
    val headerAction = when {
        editing -> ComposerHeaderAction.CANCEL_EDIT
        state.queuedMessages.isNotEmpty() -> ComposerHeaderAction.QUEUE
        else -> ComposerHeaderAction.NONE
    }
    val headerTransition = updateTransition(headerAction, label = "composer-header-action")
    // Keep both side slots balanced while the outgoing button is still visible.
    val headerActionVisible = headerAction != ComposerHeaderAction.NONE ||
        headerTransition.currentState != ComposerHeaderAction.NONE
    val workspaceGestureEnabled = !peerReply && pageActive && inputOwned && state.text.isEmpty()
    val workspacePointers = remember(state.editorGeneration) { WorkspacePullUpPointers() }
    val openWorkspace = {
        lifecycleDismissInProgress = true
        try { hideChatInputIme(focus, keyboard, view) }
        finally { lifecycleDismissInProgress = false }
        onOpenWorkspace()
    }
    Column(modifier.observeWorkspacePointers(workspacePointers)
        .observeMediaDetach(mediaLayer, workspacePointers).managedInput().fillMaxWidth().padding(start = 9.dp, end = 9.dp, top = ChatComposerVisualTopInset, bottom = ChatComposerBottomPadding)) {
        ChatComposerSurface(backdrop, modifier = Modifier.workspacePullUpGesture(workspacePointers, workspaceGestureEnabled, openWorkspace)) {
        if (!peerReply) ComposerWorkspaceAccessibilityStrip(openWorkspace)
        // Keep the original top inset and the explicit accessibility entry.
        // Include the transparent 1dp CSS border in the composer box model.
        Row(Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, bottom = 4.dp).testTag("chat-composer-header"),
            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            ComposerChip(state.modelLabel.ifBlank { "模型" }, toolEntriesEnabled, actions.onModelClick,
                Modifier.weight(1f).testTag("chat-model"),
                onLongClick = if (editing) null else ({ actions.onMenuAction(ChatMenuAction.COLLABORATION) }), visualEnabled = visualEnabled)
            if (headerActionVisible) headerTransition.AnimatedContent(
                contentAlignment = Alignment.Center,
                transitionSpec = {
                    val enterDelay = if (initialState != ComposerHeaderAction.NONE &&
                        targetState != ComposerHeaderAction.NONE) 70 else 0
                    ((fadeIn(tween(150, delayMillis = enterDelay)) +
                        scaleIn(tween(180, delayMillis = enterDelay, easing = FastOutSlowInEasing), initialScale = .9f))
                        togetherWith (fadeOut(tween(100)) +
                            scaleOut(tween(140, easing = FastOutSlowInEasing), targetScale = .9f)))
                        .using(SizeTransform(clip = false) { _, _ -> tween(180, easing = FastOutSlowInEasing) })
                },
            ) { shown ->
                val active = pageActive && shown == headerAction
                when (shown) {
                    ComposerHeaderAction.CANCEL_EDIT -> ComposerCancelEdit(active && state.enabled) {
                        if (active && state.enabled) actions.onCancelMessageEdit()
                    }
                    ComposerHeaderAction.QUEUE -> ComposerHeaderButton("排队消息", "queued-messages-open", active) {
                        if (active) queueOpened = true
                    }
                    ComposerHeaderAction.NONE -> Unit
                }
            }
            if (peerReply) {
                Text("@${state.assistantLabel}", Modifier.widthIn(max = 128.dp).clip(RoundedCornerShape(12.dp))
                    .background(chrome.accent.copy(alpha = .1f)).testTag("peer-recipient")
                    .combinedClickable(enabled = toolEntriesEnabled, role = Role.Button, onClick = actions.onOpenAssistant)
                    .padding(horizontal = 10.dp, vertical = 4.dp), color = chrome.accent, fontSize = 13.sp,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            } else Row(Modifier.then(if (headerActionVisible) Modifier.weight(1f).wrapContentWidth(Alignment.End) else Modifier)
                .widthIn(max = 120.dp).heightIn(min = 22.dp).testTag("chat-context").clip(RoundedCornerShape(11.dp))
                .border(1.dp, chrome.line, RoundedCornerShape(11.dp))
                .combinedClickable(interactionSource = remember { MutableInteractionSource() }, indication = null,
                    role = Role.Button,
                    onClickLabel = contextMode.clickLabel,
                    onClick = { contextMode = contextMode.next() })
                .padding(1.dp).padding(horizontal = 3.dp, vertical = 2.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                val fraction = state.contextFraction?.takeIf { it.isFinite() }?.coerceIn(0f, 1f)
                ChatContextMark(fraction, contextColor, Modifier.size(15.dp).testTag("chat-context-icon"))
                val contextText = when (contextMode) {
                    ContextMode.PERCENT -> state.contextUsageText
                        ?: if (fraction == null) state.contextLabel else "${(fraction * 100).toInt()}% ${state.contextLabel}"
                    ContextMode.TOKENS -> state.contextTokensText ?: "—/—"
                    ContextMode.SPEED -> null
                }
                val speedReader = if (pageActive && state.phase == ComposerPhase.RUNNING && !state.presentationOnly &&
                    !state.mainContextCompressing) state.mainOutputRate else null
                AnimatedContent(targetState = contextMode to contextText,
                    modifier = Modifier.weight(1f, fill = false), contentAlignment = Alignment.CenterEnd,
                    transitionSpec = {
                        ((fadeIn(tween(180)) + slideInVertically(tween(220, easing = FastOutSlowInEasing)) { it / 3 })
                            togetherWith (fadeOut(tween(120)) + slideOutVertically(tween(180)) { -it / 3 }))
                            .using(SizeTransform { _, _ -> tween(220, easing = FastOutSlowInEasing) })
                    }, label = "context-usage-mode") { (mode, snapshot) ->
                    val showTokens = mode == ContextMode.TOKENS
                    val text = snapshot ?: mainSpeedLabel(speedReader)
                    Text(text,
                        modifier = Modifier.testTag("chat-context-label"),
                        style = MiuixTheme.textStyles.footnote1.copy(fontSize = 10.sp, lineHeight = 14.sp,
                            letterSpacing = if (showTokens) 0.3.sp else MiuixTheme.textStyles.footnote1.letterSpacing,
                            fontWeight = androidx.compose.ui.text.font.FontWeight.Normal,
                            platformStyle = PlatformTextStyle(includeFontPadding = false),
                            lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.None)),
                        color = contextColor, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
                Box(Modifier.fillMaxWidth().padding(horizontal = 13.dp).height(1.dp)
                    .testTag("chat-composer-divider").background(dividerColor))
                val inlineParameters = mediaLayer != null && !mediaLayer.panel.expanded
                if (inlineParameters) {
                    MediaParameterBar(mediaLayer, workspacePointers)
                }
                Column(Modifier.fillMaxWidth()) {
                    if (!hideSubmittedEditAttachments) ComposerAttachmentExit {
                    ComposerReferenceChips(references.references, pageActive && state.enabled, visualEnabled,
                        owner = state.draftOwnerKey ?: state.editorGeneration.toString(), revision = state.draftRevision,
                        imageLoader = quoteImageLoader, quoteImage = quoteImage) { reference ->
                        val before = references.references.map { it.serialized }
                        RuntimeDiagnostics.composerAttachments(AttachmentKind.REFERENCE,
                            AttachmentPhase.REMOVE_REQUEST, state.draftOwnerKey ?: state.editorGeneration.toString(), state.draftRevision,
                            reference.serialized, before, before)
                        val current = state.editorGeneration == currentEditorGeneration && references.source == currentDraft
                        val next = if (current) references.remove(reference) else references.source
                        val projected = ComposerReferences(next)
                        val accepted = current && editReferenceDraft(next,
                            projected.toSource(references.toVisible(state.selectionStart)),
                            projected.toSource(references.toVisible(state.selectionEnd)))
                        RuntimeDiagnostics.composerAttachments(AttachmentKind.REFERENCE,
                            if (accepted) AttachmentPhase.REMOVE_APPLIED else AttachmentPhase.REMOVE_REJECTED,
                            state.draftOwnerKey ?: state.editorGeneration.toString(), state.draftRevision, reference.serialized,
                            before, if (accepted) projected.references.map { it.serialized } else before, accepted = accepted)
                    }
                    attachmentContent()
                    }
                    Column(Modifier.fillMaxWidth().animateContentSize(
                        animationSpec = if (preparingSend || state.text.isEmpty()) tween(180, easing = FastOutSlowInEasing)
                            else spring(dampingRatio = 1f, stiffness = 500f),
                        alignment = Alignment.BottomCenter,
                    )) {
                    key(fieldGeneration, fieldEditingKey) {
                        DisposableEffect(Unit) {
                            if (app.daiyu.android.diagnostics.ChatGeometryTrace.active && imeStillOnScreen) {
                                traceEditorIme("chat_editor_ime_lifecycle", "mounted")
                            }
                            onDispose {
                                if (app.daiyu.android.diagnostics.ChatGeometryTrace.active && imeStillOnScreen) {
                                    traceEditorIme("chat_editor_ime_lifecycle", "disposed")
                                }
                            }
                        }
                        val mountedGeneration = fieldGeneration
                        val fieldReferences = exitEditor?.references ?: references
                        val fieldStart = fieldReferences.toVisible(exitEditor?.selectionStart ?: state.selectionStart)
                        val fieldEnd = fieldReferences.toVisible(exitEditor?.selectionEnd ?: state.selectionEnd)
                        var editingValue by remember {
                            mutableStateOf(TextFieldValue(fieldReferences.text).forComposer(fieldReferences.text, fieldStart, fieldEnd))
                        }
                        val renderedValue = editingValue.forComposer(fieldReferences.text, fieldStart, fieldEnd)
                        val deleteTrace = remember { ComposerDeleteTrace() }
                        val deleteDraw = remember(deleteTrace) {
                            Modifier.drawWithContent { drawContent(); deleteTrace.drawn() }
                        }
                        val pendingDelete = deleteTrace.pending
                        SideEffect {
                            if (pendingDelete != null) deleteTrace.applied(pendingDelete, editingValue.text == renderedValue.text)
                            if (editingValue != renderedValue) editingValue = renderedValue
                        }
                        BasicTextField(
                            value = renderedValue,
                            onTextLayout = { textExit.layout = it },
                            onValueChange = { value ->
                                deleteTrace.observe(value.text.length < editingValue.text.length,
                                    value.composition != null || renderedValue.composition != null) { deletion ->
                                    // Explicit dismissal and ON_STOP must not write back a collapsed selection.
                                    if (((!lifecycleDismissInProgress && !isInputDismissInProgress() && !app.daiyu.android.ui.components.InputDismissal.inProgress) || value.text != references.text) &&
                                        !drawerBlocksInput && pageActive && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) &&
                                        exitingTextEditor == null && mountedGeneration == currentEditorGeneration && state.enabled && currentEditorEnabled) {
                                        val bodyChanged = value.text != references.text
                                        val next = references.edit(value.text)
                                        fun rawOffset(offset: Int) = if (bodyChanged) offset.coerceIn(0, value.text.length) else references.toSource(offset)
                                        val rawComposition = value.composition?.let { TextRange(rawOffset(it.start), rawOffset(it.end)) }
                                        val projected = ComposerReferences(next, rawComposition?.let { it.min until it.max })
                                        val selection = TextRange(projected.toVisible(rawOffset(value.selection.start)),
                                            projected.toVisible(rawOffset(value.selection.end)))
                                        val composition = rawComposition?.let { TextRange(projected.toVisible(it.start), projected.toVisible(it.end)) }
                                        deletion?.hostStart = System.nanoTime()
                                        val accepted = editReferenceDraft(next,
                                            projected.toSource(selection.start), projected.toSource(selection.end))
                                        deletion?.hostEnd = System.nanoTime()
                                        deletion?.accepted = accepted
                                        if (accepted) {
                                            if (deletion == null && bodyChanged) deleteTrace.reset()
                                            composingSource = rawComposition?.let { next to it }
                                            editingValue = TextFieldValue(projected.text, selection, composition)
                                            if (selection.collapsed) {
                                                ComposerShortcut.afterEdit(references.text, projected.text, selection.start,
                                                    composition != null,
                                                    renderedValue.composition != null && composition == null)?.let {
                                                    actions.onReferenceShortcut(it, next)
                                                }
                                            }
                                        }
                                    }
                                }
                            },
                            enabled = state.enabled || holdClosingEditor || exitEditor != null,
                            readOnly = !retainInputConnection,
                            modifier = Modifier.testTag("chat-draft")
                                .onPreviewKeyEvent { drawerBlocksInput || exitingTextEditor != null }
                                .focusRequester(editorFocus)
                                .focusProperties { canFocus = retainInputConnection }
                                .onFocusChanged {
                                    val trace = app.daiyu.android.diagnostics.ChatGeometryTrace
                                    if (trace.active && inputFocused != it.isFocused) {
                                        trace.record("chat_draft_ime_focus", "focused" to it.isFocused,
                                            "ime_inset_px" to ime.getBottom(density),
                                            "ime_source_px" to imeSource.getBottom(density),
                                            "ime_target_px" to imeTarget.getBottom(density),
                                            "drawer_blocks_input" to drawerBlocksInput,
                                            "route_input_owned" to routeInputOwned,
                                            "retaining_input_connection" to retainInputConnection)
                                    }
                                    if (!it.isFocused) deleteTrace.reset()
                                    if (it.isFocused && !inputFocused && mediaParameters?.minimized == false) mediaParameters.fold()
                                    inputFocused = it.isFocused
                                    onInputFocusChanged(it.isFocused)
                                }.fillMaxWidth().heightIn(
                                    min = if (inlineParameters) 45.dp else 53.dp,
                                    max = if (inlineParameters) 164.dp else 176.dp)
                                .padding(start = 14.dp, end = 14.dp, top = if (inlineParameters) 5.dp else 13.dp, bottom = 7.dp)
                                .onSizeChanged { textExit.viewportHeight = it.height }
                                .then(deleteDraw)
                                .then(outgoingText?.draw ?: Modifier),
                            maxLines = 6, textStyle = MiuixTheme.textStyles.body1.copy(color = chrome.text, fontSize = 16.sp, lineHeight = 24.sp),
                            cursorBrush = SolidColor(if (WindowInsets.isImeVisible) chrome.accent else Color.Unspecified),
                            decorationBox = { inner ->
                                Box {
                                    // Keep the served IME node alive, but don't draw or size from its old value.
                                    val hideHeld = exitEditor != null && state.text.isEmpty()
                                    if (hideHeld || fieldReferences.text.isEmpty()) {
                                        val hintStyle = MiuixTheme.textStyles.body1.copy(fontSize = 16.sp, lineHeight = 24.sp)
                                        if (peerReply) {
                                            val hint = if (assistant == null) "选择任务后回复" else "给${assistant.name}发消息"
                                            Text(hint, color = chrome.muted, style = hintStyle,
                                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        } else Text("给代鱼发消息，或使用 @ 和 / 引用", color = chrome.muted, style = hintStyle)
                                    }
                                    Box(if (hideHeld) Modifier.matchParentSize().alpha(0f) else Modifier) { inner() }
                                }
                            },
                        )
                    }
                    }
                }
                Box(Modifier.fillMaxWidth().padding(start = 13.dp, end = 13.dp, bottom = 12.dp).heightIn(min = 36.dp).testTag("chat-composer-bottom"), contentAlignment = Alignment.Center) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            ChatIconButton(ChatPreviewIcons.Attach, "附件", { actions.onAttach(); attachments = true },
                                Modifier.size(32.dp).testTag("chat-attach"), enabled = attachmentEnabled && !peerReply, tint = chrome.toolbar, iconSize = 22.5.dp, visualEnabled = visualEnabled && !peerReply)
                            Box(Modifier.size(32.dp).testTag("chat-reasoning")
                                .combinedClickable(interactionSource = remember { MutableInteractionSource() }, indication = null,
                                    enabled = toolbarEnabled, role = Role.Button,
                                    onClickLabel = "调整思考深度",
                                    onLongClickLabel = if (state.gptSpeedMode != null && state.gptSpeedEnabled) "切换 GPT 速度" else null,
                                    onLongClick = if (state.gptSpeedMode != null && state.gptSpeedEnabled) actions.onCycleGptSpeed else null,
                                    onClick = actions.onOpenReasoning)
                                .semantics { contentDescription = "推理强度，当前为 ${state.reasoningLabel}" },
                                contentAlignment = Alignment.Center) {
                                app.daiyu.android.ui.components.ChatThinkingSpeedIcon(state.gptSpeedMode,
                                    tint = chrome.accent.copy(alpha = if (visualEnabled) 1f else .38f), modifier = Modifier.size(24.dp))
                            }
                            Box(Modifier.size(32.dp).testTag("chat-assistant").clip(CircleShape)
                                .combinedClickable(interactionSource = remember { MutableInteractionSource() }, indication = null, enabled = toolbarEnabled, role = Role.Button,
                                    onClickLabel = "选择助手", onClick = actions.onOpenAssistant)
                                .semantics { contentDescription = "选择助手，当前为 ${state.assistantLabel}" },
                                contentAlignment = Alignment.Center) {
                                AssistantAvatar(assistant, 19.dp, Modifier.testTag("chat-assistant-avatar"))
                            }
                        }
                        val primaryMotion = rememberChatActionMotion()
                        val pressedControlActions = remember { mutableStateOf<ComposerControlPress?>(null) }
                        val controlActions = pressedControlActions.value?.actions ?: actions
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(15.dp)) {
                            val balanceModifier = Modifier.testTag("chat-composer-provider-balance").widthIn(max = 72.dp)
                            val balanceStyle = MiuixTheme.textStyles.footnote1.copy(fontSize = 14.sp, lineHeight = 28.sp)
                            val st = state.stAccount
                            if (st != null && balanceState != null && !app.daiyu.android.stapi.StPickerAccounts.independent(balanceState)) {
                                StComposerBalance(st, balanceModifier, balanceStyle)
                            } else app.daiyu.android.balance.ui.ProviderBalanceIndicator(
                                state = balanceState, modifier = balanceModifier, animateChanges = true, iconSize = 16.dp,
                                textStyle = balanceStyle)
                            ChatIconButton(primaryIcon, primaryLabel, {
                                if (textAction) traceTextAction(tap = true)
                                if (pendingSendControl) actions.onTogglePendingSend()
                                else if (mediaSubmitting) return@ChatIconButton
                                else if (regenerating) actions.onPauseRegeneration()
                                else if (preparingSend) actions.onCancelSend()
                                else if (compressionBlocked) actions.onCompressionSendBlocked()
                                else if (!textAction) controlActions.onPrimaryTap()
                                else {
                                    if (exitingTextEditor != null) return@ChatIconButton
                                    if (!editing) textExit.submit(state, references)
                                    val traceIme = app.daiyu.android.diagnostics.ChatGeometryTrace.active && imeStillOnScreen
                                    if (traceIme) traceEditorIme("chat_text_action_ime", "before_hide")
                                    if (inputOwned && inputFocused && imeStillOnScreen && view.hasWindowFocus() &&
                                        !editing && state.text.isNotBlank() && !state.imageSendAvailable && !state.videoSendAvailable) {
                                        exitingTextEditor = TextActionImeEditor(state.editorGeneration, actions.editingMessageKey,
                                            references, state.selectionStart, state.selectionEnd)
                                        requestChatImeHide(keyboard, view, "chat_action")
                                    } else {
                                        lifecycleDismissInProgress = true
                                        try { hideChatInputIme(focus, keyboard, view) }
                                        finally { lifecycleDismissInProgress = false }
                                    }
                                    if (traceIme) traceEditorIme("chat_text_action_ime", "after_hide_request")
                                    if (state.sendsDirectly) actions.onSend(state.text)
                                    else actions.onSupplement(state.text)
                                    if (traceIme) traceEditorIme("chat_text_action_ime", "after_dispatch")
                                }
                            }, Modifier.size(32.dp).testTag(when {
                                pendingSendControl -> "chat-control"
                                mediaSubmitting -> "chat-send"
                                regenerating -> "regeneration-pause"
                                preparingSend -> "text-send-cancel"
                                textAction || state.phase == ComposerPhase.IDLE -> "chat-send"
                                else -> "chat-control"
                            }).then(if (submitting || mediaSubmitting) Modifier else Modifier.controlGesture(actions, pageActive && primaryEnabled, pressedControlActions)),
                                containerColor = if (needsParameters || compressionBlocked) MiuixTheme.colorScheme.onSurface.copy(alpha = .12f)
                                    else if (emptyIdleSend) appearance.sendContainer
                                    else (if (submitting || textAction || state.phase != ComposerPhase.IDLE) appearance.appendContainer else appearance.sendContainer)
                                        .copy(alpha = if (primaryVisualEnabled) 1f else .4f),
                                enabled = primaryClickable, containerSize = 28.dp, visualEnabled = primaryVisualEnabled, animateChanges = true, motion = primaryMotion, iconCrossfade = !mediaSubmitting && !regenerating,
                                tracePrimaryIcon = true,
                                tint = if (needsParameters || compressionBlocked) MiuixTheme.colorScheme.onSurface
                                    else if (submitting || textAction || state.phase != ComposerPhase.IDLE) appearance.appendContent else appearance.sendContent,
                                iconSize = if (submitting || !textAction && state.phase != ComposerPhase.IDLE) 14.dp else 16.dp,
                                onLongClick = if (pendingSendControl || mediaSubmitting || regenerating) null else if (preparingSend) actions.onCancelSend else if (textAction) ({}) else if (state.phase != ComposerPhase.IDLE) controlActions.onPrimaryLongPress else null)
                        }
                    }
                    Box {
                        val callOwnsIndicator = callUi != null || callEntryMotion != null
                        val callEntryOnly = callOwnsIndicator || state.voiceMode == ChatMenuAction.VOICE_CHAT ||
                            state.voiceMode == ChatMenuAction.VOICE_DOUBAO
                        SpeechMorphButton(
                            // Choosing a call mode changes tap behavior, not the current task status.
                            generating = !callOwnsIndicator && state.showGenerationLoading(),
                            callInProgress = pageActive && (callInProgress || callUi.isLiveForVoiceButton()),
                            listening = !callEntryOnly && state.listening,
                            pressAnimationEnabled = !callEntryOnly,
                            // Closing remains gesture-enabled so a long press can say "请先挂断".
                            enabled = pageActive && (callUi != null || voiceMenuEnabled),
                            description = if (callUi != null) "挂断${callUi.title}"
                                else if (state.voiceMode == ChatMenuAction.VOICE_DOUBAO) "开始豆包实时通话" else null,
                            callMotion = callEntryMotion ?: callMotion.takeIf {
                                callUi?.presentation == DoubaoCallPresentation.EXPANDED ||
                                    callUi?.presentation == DoubaoCallPresentation.CLOSING
                            },
                            modifier = Modifier.onGloballyPositioned {
                                onVoiceAnchorBounds(it.boundsInRoot())
                                onVoiceAnchorCoordinates(it)
                            },
                            onClick = { if (callUi != null || state.voiceMode in state.voiceModes) actions.onVoice() },
                            onLongClick = if (callUi != null || voiceMenuEnabled) ({
                                val admitted = actions.onVoiceLongPress()
                                if (admitted && callUi == null) voiceModes = true
                            }) else null,
                        )
                    }
                }
        }
    }
    if (pageActive && attachments) ChatAttachmentSheet({ attachments = false }, actions.onMenuAction)
    ChatVoiceModeMenu(pageActive && voiceModes && voiceMenuEnabled && callUi == null, { voiceModes = false }, actions.onMenuAction, state.voiceMode, state.voiceModes)
}

private class ComposerControlPress(val actions: ChatScreenActions)

@Composable
private fun Modifier.controlGesture(actions: ChatScreenActions, enabled: Boolean,
    pressed: androidx.compose.runtime.MutableState<ComposerControlPress?>): Modifier {
    val view = LocalView.current
    val latest by rememberUpdatedState(actions)
    val enabledAtDown by rememberUpdatedState(enabled)
    return pointerInput(Unit) {
        awaitEachGesture {
            awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            if (!enabledAtDown) return@awaitEachGesture
            val press = ComposerControlPress(latest)
            val pressedActions = press.actions
            pressed.value = press
            pressedActions.onControlPress()
            try {
                do { val event = awaitPointerEvent(PointerEventPass.Initial) } while (event.changes.any { it.pressed })
            } finally {
                pressedActions.onControlRelease()
                view.post { if (pressed.value === press) pressed.value = null }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun ComposerChip(label: String, enabled: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier, onLongClick: (() -> Unit)? = null, visualEnabled: Boolean = enabled) {
    val colors = MiuixTheme.colorScheme
    val chrome = chatChromeColors().copy(accent = conversationColors().accent)
    val contentColor = if (visualEnabled) chrome.toolbar else colors.disabledOnSurface
    val modelColor = chrome.accent
    Row(modifier.heightIn(min = ComposerHeaderControlHeight).clip(RoundedCornerShape(12.dp))
        .combinedClickable(interactionSource = remember { MutableInteractionSource() }, indication = null, enabled = enabled, role = Role.Button, onClickLabel = "选择模型",
            onClick = onClick, onLongClick = onLongClick),
        horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
        ModelBrandIcon(label, Modifier.size(13.dp).alpha(if (visualEnabled) 1f else .45f), tint = if (visualEnabled) modelColor else contentColor)
        Text(label, Modifier.weight(1f, fill = false).modelNameOpticalAlignment().testTag("composer-model-label"),
            style = MiuixTheme.textStyles.footnote1.copy(fontSize = 13.sp, lineHeight = 18.sp,
                platformStyle = PlatformTextStyle(includeFontPadding = false),
                lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.None)),
            color = contentColor, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
        Icon(ChatPreviewIcons.Chevron, null, Modifier.size(12.dp), tint = if (visualEnabled) chrome.muted else contentColor)
    }
}
