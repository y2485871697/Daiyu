package app.daiyu.android

import app.daiyu.android.diagnostics.ReplayFrameProbe
import app.daiyu.android.diagnostics.ReplayRebindTrail
import app.daiyu.android.diagnostics.NavigationWork.Stage as NavigationStage
import app.daiyu.android.diagnostics.NavigationFrameWork
import app.daiyu.android.diagnostics.NavigationFrameWork.Phase as NavigationPhase
import app.daiyu.android.diagnostics.RuntimeDiagnostics.DeleteStep
import app.daiyu.android.diagnostics.RuntimeDiagnostics.messageDelete
import app.daiyu.android.ui.screens.chat.conversation.retainedChatActionRoute
import app.daiyu.android.ui.screens.chat.conversation.traceDeleteDown
import app.daiyu.android.diagnostics.RuntimeDiagnostics.AttachmentEntryPhase as EntryPhase
import app.daiyu.android.diagnostics.RuntimeDiagnostics.AttachmentEntryRoute as EntryRoute
import app.daiyu.android.attachments.AttachmentAttempt
import app.daiyu.android.diagnostics.RuntimeDiagnostics.AttachmentEntryReason as EntryReason
import app.daiyu.android.ChatController.VideoRouteInvalidation
import app.daiyu.android.storage.ChatHistoryPayload
import app.daiyu.android.storage.RecentSupplementOrder
import app.daiyu.android.storage.videoAssets
import app.daiyu.android.diagnostics.HapticTrace
import app.daiyu.android.diagnostics.RuntimeDiagnostics.Code as HC


import app.daiyu.android.ui.RetainedToolOutcomes.ReadKey as ToolReceiptKey

import app.daiyu.android.diagnostics.DictationStartupTrace
import app.daiyu.android.diagnostics.ChatGeometryTrace
import app.daiyu.android.diagnostics.ComposerDeleteTrace
import app.daiyu.android.diagnostics.RuntimeDiagnostics
import app.daiyu.android.diagnostics.sidebarInputSample
import android.view.MotionEvent
import app.daiyu.android.diagnostics.RuntimeDiagnostics.UiOperationStep
import app.daiyu.android.ui.components.materialImeCursorColor
import app.daiyu.android.ui.components.managedInput

import app.daiyu.android.ui.haptics.setHapticNegativeButton
import app.daiyu.android.ui.haptics.setHapticPositiveButton
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import app.daiyu.android.ui.navigation.PageBackHandler as BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.layout.layout
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.unit.dp
import app.daiyu.android.ui.screens.chat.attachments.ImageAttachments
import app.daiyu.android.ui.screens.chat.attachments.ImageAttachmentItem
import app.daiyu.android.ui.screens.chat.attachments.ImageAttachmentsUiState
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import app.daiyu.android.ui.screens.chat.conversation.InMemoryChatVisitState
import app.daiyu.android.ui.components.dialogEnterMotion
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.core.view.WindowCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import app.daiyu.android.ui.navigation.RootExitConfirmation
import app.daiyu.android.ui.navigation.rememberRetainedRootContent
import androidx.lifecycle.lifecycleScope
import app.daiyu.android.tasksurface.*
import app.daiyu.android.timeline.ChatTimelineRows
import app.daiyu.android.timeline.TimelinePrefix
import app.daiyu.android.timeline.DisplayTimelineRows
import app.daiyu.android.domain.question.ASK_USER_TOOL_NAME
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import app.daiyu.android.voice.AndroidSpeechPlayer
import app.daiyu.android.voice.AudioOwnerGate
import app.daiyu.android.voice.VoiceOwner
import app.daiyu.android.voice.ActivityVoiceAudio
import app.daiyu.android.voice.control.*
import app.daiyu.android.voice.releaseOnMain
import app.daiyu.android.voice.ComposerDictationHost
import app.daiyu.android.voice.DictationDraftTarget
import app.daiyu.android.voice.SpeechError
import app.daiyu.android.voice.SpeechPhase
import app.daiyu.android.voice.SpeechPlaybackState
import app.daiyu.android.diagnostics.DiagnosticEvent
import app.daiyu.android.diagnostics.DiagnosticLogStore
import app.daiyu.android.diagnostics.SidebarSwitchListDrawObserver
import app.daiyu.android.diagnostics.SidebarSwitchTrace
import app.daiyu.android.diagnostics.ChatPresentationObserver
import app.daiyu.android.diagnostics.ChatPresentationPhase
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import app.daiyu.android.storage.HistoryReadStop
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.ensureActive
import app.daiyu.android.model.LegacySearchDisplay
import app.daiyu.android.model.catalog.CatalogModelParameters
import app.daiyu.android.assistants.AssistantSkill
import app.daiyu.android.assistants.assistantSkills
import app.daiyu.android.assistants.AssistantSelectionOwner
import app.daiyu.android.context.ContextService
import app.daiyu.android.context.ContextManagementOwner
import app.daiyu.android.context.ContextManagementControllerAdapter
import app.daiyu.android.ui.screens.chat.context.CompressionDialogSeed
import app.daiyu.android.context.ManualCompressionSettingsStore
import app.daiyu.android.ui.screens.chat.context.ContextManagementRoute
import app.daiyu.android.data.model.AppearanceSettings
import app.daiyu.android.data.model.AppearanceSettingsStore
import app.daiyu.android.delegation.ConversationSubAgentPreferences
import app.daiyu.android.delegation.ReasoningEffort
import app.daiyu.android.domain.*
import app.daiyu.android.appearance.DaiyuIconResources
import app.daiyu.android.appearance.MainThreadIconNotifications
import app.daiyu.android.domain.appearance.IconSyncResult
import app.daiyu.android.domain.runtime.ExecutionPhase
import app.daiyu.android.domain.runtime.ReplyAdmissionGate
import app.daiyu.android.domain.runtime.SupplementAdmission
import app.daiyu.android.ui.actions.ConversationExportSelection
import app.daiyu.android.ui.actions.SupplementEditor
import app.daiyu.android.storage.ProviderEditorSlot
import app.daiyu.android.storage.EditingSettings
import app.daiyu.android.storage.ModelSettings
import app.daiyu.android.ui.FeatureRoute
import app.daiyu.android.ui.RetainedConversationData
import app.daiyu.android.ui.BrowserApprovalHost
import app.daiyu.android.ui.ChildBrowserApprovalHost
import app.daiyu.android.ui.ShizukuApprovalHost
import app.daiyu.android.ui.screens.shizuku.ShizukuScreen
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import app.daiyu.android.ui.SubAgentSettingsScreen
import app.daiyu.android.ui.app.AgentAppTheme
import app.daiyu.android.ui.app.colorContentColor
import app.daiyu.android.ui.components.*
import app.daiyu.android.ui.components.subagent.SubAgentThinkingEffortPickerDialog
import app.daiyu.android.ui.screens.chat.conversation.ComposerReferences
import app.daiyu.android.ui.model.ConversationPaneUiState
import app.daiyu.android.ui.model.ConversationSummaryUi
import app.daiyu.android.ui.model.MessageSearchHit
import app.daiyu.android.ui.screens.assistants.AssistantEditScreen
import app.daiyu.android.ui.screens.assistants.AssistantPickerDialog
import app.daiyu.android.assistants.create
import app.daiyu.android.ui.screens.chat.ManageChatsScreen
import app.daiyu.android.ui.screens.chat.FirstChatModeDialog
import app.daiyu.android.ui.screens.chat.FirstGestureGuide
import app.daiyu.android.ui.screens.chat.conversation.*
import app.daiyu.android.diagnostics.ScrollTextTiming.Motion as HistoryMotionEvent
import app.daiyu.android.ui.screens.settings.*
import app.daiyu.android.ui.screens.search.ConversationSearchScreen
import app.daiyu.android.ui.app.SearchHistoryDialog
import app.daiyu.android.ui.screens.search.MessageSearchScreen
import app.daiyu.android.ui.screens.stats.UsageStatsScreen
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicBoolean
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.runtime.snapshotFlow
import app.daiyu.android.ui.screens.chat.conversation.StComposerAccount

internal val RetainedPausedResumeAction = androidx.compose.ui.semantics.SemanticsPropertyKey<() -> Unit>("RetainedPausedResumeAction")

class MainActivity : ComponentActivity() {
    private val controller get() = (application as ChatApplication).controller
    private class ComposerBalances(val runtime: app.daiyu.android.balance.BalanceRuntime, val st: StComposerAccount?)
    private var balanceRuntime by mutableStateOf<app.daiyu.android.balance.BalanceRuntime?>(null)
    private var stComposerAccount by mutableStateOf<StComposerAccount?>(null)
    private val runningModes by lazy { app.daiyu.android.runningmode.AndroidRunningModeStore.get(this) }
    private val onboarding by lazy { ChatOnboarding(controller.startupContext) }
    private var needsModeChoice = false
    private var guidePending by mutableStateOf(false)
    private var pendingSetupIntent: Intent? = null
    private var waitingForSetup = true
    private val pets get() = (application as ChatApplication).pets
    private val openPetSettings: () -> Unit = {
        if (activityUsable() && !waitingForSetup) { dismissSidebar(); retainedPage = "pet-settings" }
    }
    private val terminalProvider get() = (application as ChatApplication).terminalProvider
    private var linuxSettingsVisit: Any? = null
    private var linuxSettingsPageOwner by mutableStateOf<app.daiyu.android.terminal.LinuxSettingsPageOwner?>(null)
    private var terminalPageOwner by mutableStateOf<Any?>(null)
    private var terminalReturnPage = "settings"
    private var linuxSettingsReturnPage = "settings"
    private var deliveryWorkspaceLocation: app.daiyu.android.delivery.DeliveryWorkspaceLocation? = null
    private val mcpSettings by lazy { app.daiyu.android.mcp.McpSettingsStore(applicationContext) }
    private var mcpSettingsPageOwner: app.daiyu.android.mcp.McpSettingsOwner? = null
    private val engineeringUi get() = (application as ChatApplication).engineeringUiForTests
    private val browserSettings get() = controller.browserSettings
    private var titleSettingsPageOwner: app.daiyu.android.title.TitleModelSettingsEditor? = null
    private var compressionSettingsPageOwner: app.daiyu.android.context.CompressionSettingsEditor? = null
    private class GenerationSettingsVisit(val editor: GenerationSettingsEditor) {
        val active = AtomicBoolean(true)
    }
    private var generationSettingsVisit by mutableStateOf<GenerationSettingsVisit?>(null)
    private var browserSettingsPageOwner: app.daiyu.android.browser.BrowserSettingsSaveOwner? = null
    private var reconnectSettingsPageOwner by mutableStateOf<app.daiyu.android.model.reconnect.ReconnectSettingsSaveOwner?>(null)
    private var platformSettingsPageOwner: Any? = null
    private var platformSettingsRevision by mutableStateOf(0)
    private val platformSaf by lazy { app.daiyu.android.platform.PlatformSafGrants(applicationContext) }
    private var platformPermissionOwner: Any? = null
    private var platformSafRequest: Pair<Any, Boolean>? = null
    private fun platformPageCurrent(owner: Any?) = owner != null && platformSettingsPageOwner === owner &&
        activityUsable() && retainedPage == "platform-settings"
    private val platformPermissionRequest = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        val owner = platformPermissionOwner; platformPermissionOwner = null
        if (platformPageCurrent(owner)) {
            platformSettingsRevision++
            toast("系统授权结果已更新")
        }
    }
    private val platformSafPicker = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val request = platformSafRequest; platformSafRequest = null
        if (request != null && platformPageCurrent(request.first) && result.resultCode == RESULT_OK) {
            val accepted = result.data?.let { platformSaf.accept(it, request.second) } == true
            platformSettingsRevision++
            toast(if (accepted) "文件只读授权已保存" else "文件只读授权未确认")
        }
    }
    private fun requestPlatformPermission(tool: app.daiyu.android.platform.PlatformReadTool, permission: String) {
        val owner = platformSettingsPageOwner
        if (!platformPageCurrent(owner) || platformPermissionOwner != null || platformSafRequest != null) return
        if (tool in setOf(app.daiyu.android.platform.PlatformReadTool.CROSS_APP_NOTIFICATIONS,
                app.daiyu.android.platform.PlatformReadTool.NOTIFICATION_HISTORY) && permission.isEmpty()) {
            startActivity(Intent(android.provider.Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        } else if (tool == app.daiyu.android.platform.PlatformReadTool.PERMISSIONS && permission.isEmpty()) {
            startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        } else {
            val permissions = app.daiyu.android.platform.PlatformSettingsAccess.permissionRequest(tool, permission)
            platformPermissionOwner = owner
            try { platformPermissionRequest.launch(permissions) }
            catch (failure: Exception) { platformPermissionOwner = null; throw failure }
        }
    }
    private fun pickPlatformSaf(tree: Boolean) {
        val owner = platformSettingsPageOwner
        if (!platformPageCurrent(owner) || platformPermissionOwner != null || platformSafRequest != null) return
        platformSafRequest = checkNotNull(owner) to tree
        try { platformSafPicker.launch(app.daiyu.android.platform.PlatformSettingsAccess.pickerIntent(tree)) }
        catch (failure: Exception) { platformSafRequest = null; throw failure }
    }
    private var hapticsHost: app.daiyu.android.haptics.HapticsActivityHost? = null
    private fun syncHaptics() {
        // A covered chat has no foreground glyphs. Keep its retained cursor,
        // never the transport queue, as the source of generation feedback.
        val chatSurface = retainedPage == "chat" && !sidebarVisible
        hapticsHost?.sync(selected?.id?.value, chatSurface, retainedPage == "haptics")
        hapticsHost?.pacedOutput(selected?.id?.value, true)
    }
    private val retainedData by lazy { RetainedConversationData(controller.database, ContextService(applicationContext, controller.database)) }
    private val assistantStore get() = controller.assistantStore
    private val assistantAssets get() = controller.assistantAssets
    private val reasoningPreference get() = controller.reasoningPreference
    private val subAgentModelSource = app.daiyu.android.delegation.SavedCatalogSubAgentModelSource()
    private var subAgentSourceRevision by mutableStateOf(0)
    private val subAgentRepository by lazy {
        ConversationSubAgentPreferences(getSharedPreferences("subagent_configuration", MODE_PRIVATE))
    }
    // The host is cheap; its Android player (and system TTS) exist only after an explicit click.
    // Process-lifetime gate survives recreation, including an unconfirmed Android release.
    private val audioGate = ActivityVoiceAudio.gate
    private val voiceRuntime get() = controller.voiceRuntime
    private class UniversalSend(val turn: VoiceControlTurn, val expected: ChatController.TextSendOwner,
        val result: (VoiceControlReceipt) -> Unit) {
        val retained = mutableSetOf<VoiceAssistantOwner>()
    }
    private val universalTickets = java.util.IdentityHashMap<ChatController.TextSendTicket, UniversalSend>()
    private val universalAssistants = mutableMapOf<VoiceAssistantOwner, Message>()
    private val universalLifecycleKey = java.util.UUID.randomUUID().toString()
    @Volatile private var universalAdmissionSnapshot = VoiceAdmission.REVOKED
    @Volatile private var universalFrozen: FrozenVoiceSpeech? = null
    @Volatile private var universalOffline = false
    private var universalEditor: ChatController.TextSendOwner? = null
    private var universalOwnMutation = false
    private var universalPermissionPermit: String? = null
    private var universalUnobserve: (() -> Unit)? = null
    private var voiceCompressionObservation: AutoCloseable? = null
    private var accountPreviewRevoke: (() -> Unit)? = null
    private val universalMicrophonePermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val original = universalPermissionPermit
        universalPermissionPermit = null
        refreshUniversalAdmission()
        if (original != null && universalVoiceDelegate.isInitialized()) universalVoice.permissionResult(original, granted)
    }
    private val voiceCallPresentation = VoiceCallPresentationOwner()
    private var voiceCallModelPicker = false
    private var voiceCallConversation: Conversation? = null
    private var voiceCallStarting: Any? = null
    private var voiceCallPermitId: String? = null
    private var voiceCallAnchor: String? = null
    private var voiceCallHasDialogue = false
    private var voiceCallModelResume: (() -> Unit)? = null
    private var voiceCallModelSelectionReady = false
    private var voiceCallModelName = "模型"
    private var voiceThinkingPicker by mutableStateOf<ChatController.VoiceCallReasoning?>(null)
    private var voiceThinkingVisit: Any? = null
    private fun openVoiceThinking(key: Long) {
        val owner = voiceCallConversation?.id ?: return
        val visit = Any()
        voiceThinkingVisit = visit
        lifecycleScope.launch {
            val loaded = withContext(Dispatchers.IO) { runCatching { controller.voiceCallReasoning(owner) } }
            if (activityUsable() && voiceThinkingVisit === visit && voiceCallConversation?.id == owner &&
                voiceCallPresentation.state?.let { it.sessionKey == key && it.presentation != DoubaoCallPresentation.CLOSING } == true) {
                loaded.onSuccess { voiceThinkingPicker = it }.onFailure { voiceConfigurationToast("思考配置读取失败，请重新打开") }
            }
        }
    }
    private var chatModelConversation: ConversationId? = null
    private fun chatModelVisitCurrent(conversation: ConversationId?): Boolean =
        chatModelConversation == conversation &&
            (if (voiceCallModelPicker) voiceCallConversation?.id else selected?.id) == conversation
    private fun clearVoiceCallConversation() {
        voiceCallModelResume = null
        voiceCallModelSelectionReady = false
        voiceThinkingVisit = null
        voiceThinkingPicker = null
        if (voiceCallModelPicker) dismissChatModels()
        voiceCallStarting = null
        voiceCallPermitId = null
        val temporary = voiceCallConversation
        voiceCallConversation = null
        if (temporary != null) {
            universalAssistants.keys.removeAll { it.conversationId == temporary.id.value }
            controller.discardVoiceCall(temporary.id)
        }
    }
    @Volatile private var voiceCallServiceReady = false
    private var voiceCallPermissionContinuation: ((Boolean) -> Unit)? = null
    private val callMicrophonePermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val continuation = voiceCallPermissionContinuation
        voiceCallPermissionContinuation = null
        if (granted && activityUsable() && voiceForeground) ensureVoiceCallService(continuation ?: {})
        else continuation?.invoke(false)
    }
    private fun requireCallOverlayPermission(): Boolean {
        if (android.provider.Settings.canDrawOverlays(applicationContext)) return true
        voiceConfigurationToast("请开启悬浮窗权限后重新发起通话")
        try {
            startActivity(Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")))
        } catch (_: RuntimeException) { voiceConfigurationToast("请在系统设置中允许代鱼显示悬浮窗") }
        return false
    }
    private fun ensureVoiceCallService(started: (Boolean) -> Unit) {
        if (!activityUsable() || !voiceForeground || !android.provider.Settings.canDrawOverlays(applicationContext)) {
            started(false)
            return
        }
        if (!microphoneGranted()) {
            if (voiceCallPermissionContinuation != null) { started(false); return }
            voiceCallPermissionContinuation = started
            callMicrophonePermission.launch(android.Manifest.permission.RECORD_AUDIO)
            return
        }
        app.daiyu.android.voice.control.VoiceCallService.start(applicationContext, stop = {
            voiceCallServiceReady = false
            invalidateConfiguredVoice()
        }, started = { ready ->
            voiceCallServiceReady = ready
            if (ready && activityUsable() && voiceForeground) started(true)
            else { started(false); refreshVoiceCallService() }
        })
    }
    private fun refreshVoiceCallService() {
        if (voiceCallConversation != null || voiceCallStarting != null || remoteVoice.duplexActive) return
        voiceCallServiceReady = false
        app.daiyu.android.voice.control.VoiceCallService.release(applicationContext)
    }
    private fun continuingVoiceCall(): Boolean = voiceCallServiceReady &&
        (remoteVoice.duplexActive || (voiceCallConversation != null && universalVoiceDelegate.isInitialized() &&
            universalVoice.state.value.active))

    private fun pauseNonCallVoice() = pauseNonCallVoice(keepDictation = false)

    private fun pauseNonCallVoice(keepDictation: Boolean) {
        accountPreviewRevoke?.invoke()
        if (keepDictation && dictationDraft?.first?.let(::voiceEditorCurrent) == true) {
            voiceRequestEpoch++
            voiceConsent?.dismiss(); voiceConsent = null; preparedSpeech = null
            return
        }
        invalidatePreparedSpeech()
        if (!continuingVoiceCall()) invalidateConfiguredVoice()
        else if (!remoteVoice.duplexActive) remoteVoice.invalidate()
    }
    private val universalVoiceDelegate: Lazy<ActivityUniversalVoiceHost> = lazy {
        universalUnobserve = voiceRuntime.observeInvalidation { profile ->
            if (profile == null || profile == VoiceProfile.CONVERSATION) {
                universalAdmissionSnapshot = VoiceAdmission.REVOKED
                releaseOnMain(android.os.Handler(android.os.Looper.getMainLooper())) { revokeUniversalVoice() }
            }
        }
        val bodies = AndroidUniversalOwnerObserver(controller, ::universalQuestionWaiting)
        ActivityUniversalVoiceHost(applicationContext, voiceRuntime,
            entrySnapshot = { profile ->
                val config = voiceRuntime.conversationConfiguration.value
                universalOffline = profile.id.endsWith(":offline")
                universalEditor = ChatController.TextSendOwner(selected?.id, editorGeneration, draftRevision)
                refreshUniversalAdmission()
                val owner = voiceCallConversation?.id
                val active = owner?.let(controller::activeFor)
                VoiceEntrySnapshot(owner?.value, universalLifecycleKey, setOf(VoiceEntryMode.UNIVERSAL),
                    profileReady = config != null && profile.id == "${config.revision}:${if (universalOffline) "offline" else "configured"}" &&
                        owner != null && active == null && universalPermissionPermit == null &&
                        universalAdmissionSnapshot in setOf(VoiceAdmission.READY, VoiceAdmission.PERMISSION_REQUIRED),
                    foreground = activityUsable() && voiceForeground && retainedPage == "chat" && !sidebarVisible,
                    questionWaiting = active?.let(::universalQuestionWaiting) == true,
                    microphoneGranted = microphoneGranted())
            },
            admission = { universalAdmissionSnapshot },
            prepareConversationSpeech = {
                checkNotNull(universalFrozen).also { check(voiceRuntime.current(it)) { "voice_configuration_changed" } }
            },
            current = {
                val frozen = universalFrozen
                frozen != null && voiceRuntime.current(frozen) &&
                    (!universalOffline || app.daiyu.android.voice.offline.OfflineSpeechPack.state.value.ready)
            },
            recognitionConfiguration = {
                val cfg = checkNotNull(universalFrozen).configuration
                when {
                    universalOffline -> UniversalRecognitionConfiguration.Offline
                    cfg.dictation == "DOUBAO" -> UniversalRecognitionConfiguration.Doubao(cfg.asrKey, cfg.asrResource)
                    cfg.dictation == "SYSTEM" -> UniversalRecognitionConfiguration.Offline
                    else -> error("universal_recognition_not_configured")
                }
            },
            requestMicrophonePermission = { permit ->
                check(universalPermissionPermit == null)
                universalPermissionPermit = permit.id
                universalMicrophonePermission.launch(android.Manifest.permission.RECORD_AUDIO)
            },
            submit = { turn, text, result ->
                refreshUniversalAdmission()
                val target = voiceCallConversation
                if (universalAdmissionSnapshot != VoiceAdmission.READY || target?.id?.value != turn.permit.conversationId) {
                    result(VoiceControlReceipt.Rejected(turn.requestId))
                } else {
                    submitAdmittedVoiceTurn(target, turn, text, result)
                }
            },
            observe = { owner, body ->
                val source = bodies.observe(owner) { snapshot ->
                    if (snapshot.status == VoiceBodyStatus.QUESTION_WAITING) {
                        universalAdmissionSnapshot = VoiceAdmission.QUESTION_WAITING
                        revokeUniversalVoice()
                    }
                    body(snapshot)
                }
                // Keep the accepted owner recognizable until its Controller run has drained.
                VoiceControlCancellation { source.cancel() }
            },
            stopAcceptedRun = { owner -> universalAssistants.remove(owner)?.let { controller.stop(it) }; Unit },
            submissionReady = { voiceCallConversation?.id?.let(controller::voiceCallSubmissionAvailable) == true },
            diagnostics = controller.diagnostics,
            revokePendingTicket = { permit ->
                universalTickets.entries.filter { it.value.turn.permit.id == permit.id }.map { it.key }
                    .forEach { controller.cancelTextSend(it) }
                // The write may have committed, so retain its callback association.
            }).also { host ->
                voiceCompressionObservation = controller.observeMainCompression { notice ->
                    if (voiceCallConversation?.id?.value == notice.conversationId && host.state.value.active) {
                        host.setCompressing(notice.running)
                        voiceCallPresentation.update(host.state.value, host.speaker, notice.running,
                            notice.completion, SystemClock.elapsedRealtime())
                        publishChat()
                    }
                }
                lifecycleScope.launch {
                    host.state.collect { value ->
                        voiceCallPresentation.update(value, host.speaker, controller.isMainContextCompressing(voiceCallConversation?.id),
                            controller.completedMainCompression(voiceCallConversation?.id), SystemClock.elapsedRealtime())
                        if (value.phase == VoiceControlPhase.STOPPED && value.permitId != null && value.permitId == voiceCallPermitId) {
                            clearVoiceCallConversation()
                            refreshVoiceCallService()
                        }
                        publishChat()
                    }
                }
            }
    }
    private val universalVoice: ActivityUniversalVoiceHost get() = universalVoiceDelegate.value
    private fun submitAdmittedVoiceTurn(target: Conversation, turn: VoiceControlTurn, text: String,
        result: (VoiceControlReceipt) -> Unit) {
        voiceCallHasDialogue = true
        val ticket = ChatController.TextSendTicket()
        val expected = ChatController.TextSendOwner(target.id, 0, turn.number.toLong())
        val sending = UniversalSend(turn, expected, result)
        universalTickets[ticket] = sending
        val queued = controller.sendText(target, 0, turn.number.toLong(), text, ticket, voiceConversation = true) { receipt ->
            controller.acknowledgeTextSend(ticket)
            val mapped = productionUniversalReceipt(turn, expected, receipt) { owner, exact ->
                if (sending.retained.add(owner)) {
                    if (voiceCallConversation?.id == exact.conversationId) {
                        // The same call cannot admit a second turn before its previous run drains.
                        universalAssistants.keys.removeAll { it.conversationId == owner.conversationId }
                        universalAssistants[owner] = exact
                    } else controller.stop(exact) // Late acceptance still owes its original run a stop.
                }
            }
            if (receipt !is ChatController.TextSendResult.Unknown) universalTickets.remove(ticket)
            result(mapped)
            refreshUniversalAdmission()
            finishPaneSendWait(ticket, composerMediaOwner())
        }
        if (!queued) { universalTickets.remove(ticket); result(VoiceControlReceipt.Rejected(turn.requestId)) }
    }

    private fun migrateUniversalEditor(before: ChatController.TextSendOwner, after: ChatController.TextSendOwner) {
        universalEditor = after
        if (voiceConversationDialogOwner == before) voiceConversationDialogOwner = after
    }
    private fun microphoneGranted() = checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED
    private fun universalQuestionWaiting(message: Message): Boolean = controller.questionWaiting(message)
    private fun revokeUniversalVoice() {
        if (voiceCallPresentation.state?.presentation != DoubaoCallPresentation.CLOSING) voiceCallPresentation.clear()
        universalAdmissionSnapshot = VoiceAdmission.REVOKED // Fence BEFORE drain/old callbacks.
        if (universalVoiceDelegate.isInitialized()) universalVoice.state.value.permitId?.let { universalVoice.revoke(it) }
        if (voiceCallModelPicker) dismissChatModels()
        clearVoiceCallConversation()
        refreshVoiceCallService()
    }
    private fun refreshUniversalAdmission() {
        if (universalOwnMutation) return // Only the exact original send may migrate its own editor.
        val owner = voiceCallConversation?.id
        val active = owner?.let(controller::activeFor)
        val call = if (universalVoiceDelegate.isInitialized()) universalVoice.state.value else null
        // Only the call's original ticket can bridge publication of its run to its durable receipt.
        val exactActive = active == null || universalAssistants.keys.any {
            it.messageId == active.id.value && it.runId == active.runId.value && it.conversationId == active.conversationId.value
        } || (call?.phase == VoiceControlPhase.SUBMITTING && universalTickets.values.any {
            it.turn.permit.id == call.permitId && it.turn.permit.conversationId == active.conversationId.value
        })
        val continuing = voiceCallServiceReady && owner != null && call?.active == true
        // Editor and route identity are launch preconditions, not owners of an established call.
        val navigationExcluded = retainedPage != "chat" || sidebarVisible || !selectionReady ||
            universalEditor != ChatController.TextSendOwner(selected?.id, editorGeneration, draftRevision)
        val excluded = owner == null || !activityUsable() || (!voiceForeground && !continuing) || !controller.ready ||
            (controller.dataBusy && !voiceCallModelPicker) || !exactActive || (!continuing && navigationExcluded)
        universalAdmissionSnapshot = when {
            excluded -> VoiceAdmission.REVOKED
            active?.let(::universalQuestionWaiting) == true -> VoiceAdmission.QUESTION_WAITING
            !microphoneGranted() -> if (continuing) VoiceAdmission.REVOKED else VoiceAdmission.PERMISSION_REQUIRED
            else -> VoiceAdmission.READY
        }
        if (universalVoiceDelegate.isInitialized()) {
            val compressing = controller.isMainContextCompressing(voiceCallConversation?.id)
            universalVoice.setCompressing(compressing)
            voiceCallPresentation.update(universalVoice.state.value, universalVoice.speaker, compressing,
                controller.completedMainCompression(voiceCallConversation?.id), SystemClock.elapsedRealtime())
        }
        if (universalAdmissionSnapshot == VoiceAdmission.REVOKED || universalAdmissionSnapshot == VoiceAdmission.QUESTION_WAITING) {
            if (universalVoiceDelegate.isInitialized() && universalVoice.state.value.active) revokeUniversalVoice()
        }
    }
    private fun voiceConfigurationToast(text: String) { Toast.makeText(this, text, Toast.LENGTH_SHORT).show() }
    private fun chatVoiceConfigurationProblem(mode: ChatMenuAction): String? {
        val missing = when (mode) {
            ChatMenuAction.VOICE_INPUT -> "请先配置语音输入"
            ChatMenuAction.VOICE_DOUBAO -> "请先配置豆包实时通话"
            else -> "请先配置语音对话"
        }
        val config = try {
            if (mode == ChatMenuAction.VOICE_CHAT) voiceRuntime.prepareSpeech(VoiceProfile.CONVERSATION).configuration
            else voiceRuntime.snapshot()
        } catch (_: Exception) { return missing }
        if (mode == ChatMenuAction.VOICE_DOUBAO) return missing.takeIf { config.duplexKey.isBlank() }
        val offlineReady = if (mode == ChatMenuAction.VOICE_INPUT) offlineSpeechReady()
            else app.daiyu.android.voice.offline.OfflineSpeechPack.state.value.ready
        return when (config.dictation) {
            "DOUBAO" -> missing.takeIf {
                config.asrKey.isBlank() || config.asrResource !in app.daiyu.android.voice.providers.DoubaoAsrProtocol.resources
            }
            "SYSTEM" -> if (offlineReady) null
                else "请先下载离线语音包"
            else -> missing
        }
    }
    private fun startUniversalVoice(profile: VoiceControlProfile, limits: VoiceControlLimits) {
        if (!VoiceSettingsPreferences(applicationContext).enabled("conversation")) { toast("请先在语音设置中启用语音对话"); return }
        if (!activityUsable() || !voiceForeground || retainedPage != "chat" || sidebarVisible || !selectionReady) return
        if (!admitVoiceModePicker()) return
        if (!controller.voiceCallCreationAvailable()) { toast("当前任务尚未结束"); return }
        if (!requireCallOverlayPermission()) return
        stopCascadeVoice(); invalidateConfiguredVoice(); dictationHost.invalidate(); offlineHost.invalidate()
        speechHost.stop(speechHost.owner)
        val visit = Any()
        voiceCallStarting = visit
        val source = selected?.id
        voiceCallAnchor = source?.value
        val generation = editorGeneration
        lifecycleScope.launch {
            val speech = try {
                val prepared = voiceRuntime.prepareSpeech(VoiceProfile.CONVERSATION)
                if (prepared.configuration.engine == "MIMO" && prepared.isPersonal) voiceRuntime.authorizeReference(prepared)
                else prepared
            } catch (_: Exception) {
                if (voiceCallStarting === visit) {
                    voiceCallStarting = null
                    voiceConfigurationToast("请检查语音对话的朗读配置")
                }
                return@launch
            }
            if (voiceCallStarting !== visit || !activityUsable() || !voiceForeground || retainedPage != "chat" ||
                sidebarVisible || editorGeneration != generation || !voiceRuntime.current(speech)) {
                if (voiceCallStarting === visit) { voiceCallStarting = null; refreshVoiceCallService() }
                return@launch
            }
            universalFrozen = speech
            controller.createVoiceCall(source) { created ->
                val temporary = created?.conversation
                if (voiceCallStarting !== visit || !activityUsable() || !voiceForeground || retainedPage != "chat" ||
                    sidebarVisible || editorGeneration != generation) {
                    temporary?.let { controller.discardVoiceCall(it.id) }
                    if (voiceCallStarting === visit) { voiceCallStarting = null; refreshVoiceCallService() }
                    return@createVoiceCall
                }
                voiceCallStarting = null
                if (temporary == null) { refreshVoiceCallService(); toast("当前任务尚未结束"); return@createVoiceCall }
                voiceCallConversation = temporary
                voiceCallHasDialogue = false
                voiceCallModelName = checkNotNull(created).modelName
                val beginCall: () -> Unit = {
                    ensureVoiceCallService {
                    if (voiceCallConversation?.id != temporary.id || !activityUsable() || !voiceForeground ||
                        retainedPage != "chat" || sidebarVisible || editorGeneration != generation) {
                        refreshVoiceCallService()
                        return@ensureVoiceCallService
                    }
                    if (!it || !android.provider.Settings.canDrawOverlays(applicationContext)) {
                        clearVoiceCallConversation(); refreshVoiceCallService()
                        voiceConfigurationToast("通话权限或后台服务不可用，请重新发起通话")
                        return@ensureVoiceCallService
                    }
                    try {
                        val permit = universalVoice.start(profile, limits)
                        if (permit != null && universalVoice.state.value.active) {
                            voiceCallPermitId = permit
                            voiceCallPresentation.begin(voiceCallAnchor, permit, SystemClock.elapsedRealtime(), null, voiceCallModelName)
                            refreshUniversalAdmission()
                            publishChat()
                        } else {
                            val reason = universalVoice.state.value.reason
                            clearVoiceCallConversation(); refreshVoiceCallService()
                            voiceConfigurationToast(when (reason) {
                                VoiceControlStopReason.RECOGNITION_FAILED -> "语音识别未启动，请检查麦克风或识别配置"
                                VoiceControlStopReason.RELEASE_FAILED -> "语音资源释放未确认，请稍后重拨"
                                VoiceControlStopReason.PERMISSION_DENIED -> "请允许麦克风权限"
                                VoiceControlStopReason.CONFIGURATION_CHANGED -> "语音对话配置不可用或已更改"
                                else -> "语音对话未启动，请稍后重拨"
                            })
                        }
                    } catch (_: Exception) { revokeUniversalVoice(); toast("语音对话未启动，请检查配置或音频占用") }
                    }
                }
                if (created.needsModelSelection) {
                    openChatModels(forVoiceCall = true)
                    voiceCallModelSelectionReady = false
                    voiceCallModelResume = beginCall
                    voiceConfigurationToast("已记住的通话模型不可用，请重新选择")
                } else beginCall()
            }
        }
    }
    private var preparedSpeech: FrozenVoiceSpeech? = null
    private var messageSpeechAttempt by mutableStateOf(0L)
    private var reportedMessageSpeechError: Pair<Long, SpeechPlaybackState>? = null
    private var voiceConsent: android.app.AlertDialog? = null
    private var voiceConversationDialogOwner by mutableStateOf<ChatController.TextSendOwner?>(null)
    private var voiceRequestEpoch = 0L
    private val speechHost by lazy {
        VoiceHost(lifecycleScope, audioGate, controller.diagnostics) {
            val frozen = checkNotNull(preparedSpeech) { "voice_not_prepared" }
            check(voiceRuntime.current(frozen.configuration)) { "voice_configuration_changed" }
            preparedSpeech = null
            if (frozen.configuration.engine == "SYSTEM") AndroidVoiceHostPlayer(AndroidSpeechPlayer(applicationContext))
            else RemoteVoiceHostPlayer(applicationContext, lifecycleScope, voiceRuntime, frozen, diagnostics = controller.diagnostics)
        }
    }
    private fun voiceEditorCurrent(target: DictationDraftTarget) =
        activityUsable() && voiceForeground &&
            selectionReady && controller.ready && !controller.dataBusy &&
            !imageHost.sending && !shizukuWritesBlocked && terminalEditor == null &&
            !videoSending && pendingTextSend == null &&
            controller.textSendState() == null &&
            target.conversationId == selected?.id?.value &&
            target.editorGeneration == editorGeneration &&
            (target.draftRevision == draftRevision ||
                (dictationDraft?.first == target && dictationDraftRevision == draftRevision))
    private var applyingDictationDraft = false
    private var dictationDraftRevision: Long? = null
    private var dictationDraft: Pair<DictationDraftTarget, app.daiyu.android.voice.offline.SpeechDraft>? = null
    private fun captureDictationDraft(target: DictationDraftTarget) {
        dictationDraftRevision = draftRevision
        val projection = ComposerReferences(draft)
        dictationDraft = target to app.daiyu.android.voice.offline.SpeechDraft(projection.text,
            projection.toVisible(selectionStart), projection.toVisible(selectionEnd))
    }
    private data class DictationProjection(
        val target: DictationDraftTarget, val text: String, val cursor: Int,
    )
    private fun currentDictationProjection(
        offline: app.daiyu.android.voice.offline.OfflineComposerHost.State = offlineHost.state.value,
        system: app.daiyu.android.voice.ComposerDictationState = dictationHost.state.value,
        remote: Pair<DictationDraftTarget, String>? = remoteVoice.preview.value,
    ): DictationProjection? {
        if (inlineMessageEditor != null) return null
        val captured = dictationDraft ?: return null
        val target = captured.first
        if (!voiceEditorCurrent(target)) return null
        val text = when {
            offline.target == target -> offline.preview
            system.target == target -> system.preview
            remote?.first == target -> remote.second
            else -> return null
        }
        if (text.isEmpty()) return null
        val original = ComposerReferences(draft)
        val preview = captured.second.preview(original.text, text) ?: return null
        val next = original.edit(preview.text)
        return DictationProjection(target, next, ComposerReferences(next).toSource(preview.cursor))
    }
    private fun applyRecognizedPartial(target: DictationDraftTarget, recognized: String) {
        if (recognized.isBlank()) return
        val captured = dictationDraft?.takeIf { it.first == target }?.second
        check(voiceEditorCurrent(target) && captured != null) { "dictation_editor_changed" }
        val projection = ComposerReferences(draft)
        val body = checkNotNull(captured.accept(projection.text, recognized)) { "dictation_draft_changed" }
        val next = projection.edit(body)
        // Only this owned recognition write may advance the draft without cancelling its recorder.
        applyingDictationDraft = true
        try { updateDraft(next, ownedRecognition = true) } finally { applyingDictationDraft = false }
        check(draft == next) { "dictation_draft_not_saved" }
        selectionStart = ComposerReferences(next).toSource(captured.cursor); selectionEnd = selectionStart
        publishChat(rowsChanged = false)
    }
    private fun applyRecognizedDraft(target: DictationDraftTarget, recognized: String) {
        val captured = dictationDraft?.takeIf { it.first == target }?.second
        check(voiceEditorCurrent(target) && captured != null) { "dictation_editor_changed" }
        val projection = ComposerReferences(draft)
        val body = checkNotNull(captured.accept(projection.text, recognized)) { "dictation_draft_changed" }
        val next = projection.edit(body)
        dictationDraft = null
        dictationDraftRevision = null
        updateDraft(next, ownedRecognition = true)
        check(draft == next) { "dictation_draft_not_saved" }
        selectionStart = ComposerReferences(next).toSource(captured.cursor); selectionEnd = selectionStart
        publishChat()
    }
    private val doubaoCallPresentation = DoubaoCallPresentationOwner()
    private val remoteVoice by lazy {
        ActivityRemoteVoiceHost(applicationContext, lifecycleScope, voiceRuntime, ::voiceEditorCurrent,
            awaitDraftWindow = { controller.database.checkpointWrites.awaitIdle() },
            applyDraft = ::applyRecognizedDraft, applyPartialDraft = ::applyRecognizedPartial,
            requestPermission = { microphonePermission.launch(android.Manifest.permission.RECORD_AUDIO) },
            diagnostics = controller.diagnostics).also { host ->
                lifecycleScope.launch {
                    host.duplexSnapshot.collect { snapshot ->
                        doubaoCallPresentation.update(snapshot)
                        if (snapshot?.endedAtMillis != null) refreshVoiceCallService()
                        refreshFloatingCall()
                    }
                }
            }
    }
    private val cascadeVoice by lazy {
        ActivityCascadeVoiceHost(applicationContext, voiceRuntime) {
            activityUsable() && voiceForeground && retainedPage == "chat" && !sidebarVisible &&
                controller.ready && !controller.dataBusy
        }
    }
    private fun stopCascadeVoice() {
        try { cascadeVoice.close() } catch (_: Exception) { toast("级联音频释放未确认") }
    }
    private fun invalidatePreparedSpeech() {
        voiceRequestEpoch++
        dictationDraft = null
        dictationDraftRevision = null
        voiceConsent?.dismiss(); voiceConsent = null; preparedSpeech = null
    }
    private fun invalidateEditorVoice() {
        accountPreviewRevoke?.invoke()
        invalidatePreparedSpeech()
        // Sending/editing a chat draft may end its dictation, not a separately owned call.
        if (!remoteVoice.duplexActive) {
            try { remoteVoice.invalidate() } catch (_: Exception) { toast("语音资源释放未确认") }
        }
    }
    private fun invalidateConfiguredVoice() {
        doubaoCallPresentation.clear()
        accountPreviewRevoke?.invoke()
        if (!universalOwnMutation) revokeUniversalVoice()
        invalidatePreparedSpeech()
        try { remoteVoice.invalidate() } catch (_: Exception) { toast("语音资源释放未确认") }
        refreshVoiceCallService()
    }
    private fun requestConfiguredSpeech(expectedOwner: String?, id: String, text: String) {
        if (!activityUsable() || !voiceForeground || retainedPage != "chat" || sidebarVisible ||
            speechHost.owner != expectedOwner || voiceHostText(chatState.turns, id) != text) return
        controller.diagnostics?.recordAsync(DiagnosticEvent.SPEECH_REQUEST_ACCEPTED)
        invalidateConfiguredVoice()
        val epoch = voiceRequestEpoch
        val frozen = try { voiceRuntime.prepareSpeech() } catch (_: Exception) {
            controller.diagnostics?.recordAsync(DiagnosticEvent.SPEECH_CONFIGURATION_FAILED)
            toast("语音未配置或凭据不可用，请打开语音设置"); return
        }
        controller.diagnostics?.recordAsync(DiagnosticEvent.SPEECH_CONFIGURATION_READY)
        controller.diagnostics?.recordAsync(when (frozen.configuration.engine) {
            "SYSTEM" -> DiagnosticEvent.SPEECH_ENGINE_SYSTEM
            "DOUBAO" -> DiagnosticEvent.SPEECH_ENGINE_DOUBAO
            else -> DiagnosticEvent.SPEECH_ENGINE_OTHER
        })
        fun current() = activityUsable() && voiceForeground && retainedPage == "chat" && !sidebarVisible &&
            speechHost.owner == expectedOwner && epoch == voiceRequestEpoch &&
            voiceRuntime.current(frozen.configuration) && voiceHostText(chatState.turns, id) == text
        fun play(value: FrozenVoiceSpeech) {
            if (!current()) {
                controller.diagnostics?.recordAsync(DiagnosticEvent.SPEECH_REQUEST_STALE)
                return
            }
            preparedSpeech = value
            messageSpeechAttempt++
            try { speechHost.speak(expectedOwner, id, text) } finally { preparedSpeech = null }
        }
        val config = frozen.configuration
        if (!config.voice.startsWith(app.daiyu.android.voice.personal.MimoPersonalVoices.PREFIX)) {
            play(frozen); return
        }
        val reference = voiceRuntime.personal.state.value.firstOrNull {
            it.id == config.voice && it.providerId == config.referenceOwner()
        }
        if (config.engine != "MIMO" || reference == null) { toast("参考录音已删除或账户已更换，请重新选择"); return }
        if (current()) lifecycleScope.launch {
            try { play(voiceRuntime.authorizeReference(frozen)) }
            catch (_: Exception) { if (current()) toast("参考录音或配置已失效") }
        }
    }
    private var voiceForeground = false
    private val microphonePermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        dictationHost.permissionResult(granted)
        // A permission sheet may pause/invalidate its editor token. Report only the app-level
        // permission outcome in that case; never resurrect that token or start a recognizer.
        if (activityUsable()) toast(if (granted) "麦克风权限已授予，请再次点击语音开始听写"
            else "麦克风权限被拒绝")
    }
    private val dictationHost: ComposerDictationHost by lazy {
        ComposerDictationHost(applicationContext, audioGate,
            isEditorCurrent = ::voiceEditorCurrent,
            requestPermission = { microphonePermission.launch(android.Manifest.permission.RECORD_AUDIO) },
            applyDraft = ::applyRecognizedDraft, applyPartialDraft = ::applyRecognizedPartial)
    }
    @Volatile private var offlineSpeechReady: () -> Boolean = {
        app.daiyu.android.voice.offline.OfflineSpeechPack.state.value.ready
    }
    private var offlineSpeechSessionFactory: (
        VoiceOwner, () -> Boolean, app.daiyu.android.voice.offline.OfflineSpeechSession.Events,
    ) -> app.daiyu.android.voice.offline.OfflineSpeechAttempt = { owner, allowed, events ->
        app.daiyu.android.voice.offline.OfflineSpeechSession(audioGate, owner, allowed,
            app.daiyu.android.voice.offline.AndroidOfflineSpeechDevice(applicationContext), events)
    }
    private var offlineMicrophonePermissionOwner: app.daiyu.android.voice.offline.OfflineComposerHost? = null
    private val offlineMicrophonePermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val original = offlineMicrophonePermissionOwner
        offlineMicrophonePermissionOwner = null
        original?.permissionResult(granted)
        if (activityUsable()) toast(if (granted) "麦克风权限已授予，请再次点击离线语音" else "麦克风权限被拒绝")
    }
    private val offlineHost: app.daiyu.android.voice.offline.OfflineComposerHost by lazy {
        app.daiyu.android.voice.offline.OfflineComposerHost(applicationContext,
            requestPermission = {
                check(offlineMicrophonePermissionOwner == null)
                offlineMicrophonePermissionOwner = offlineHost
                try { offlineMicrophonePermission.launch(android.Manifest.permission.RECORD_AUDIO) }
                catch (failure: Exception) { offlineMicrophonePermissionOwner = null; throw failure }
            },
            ready = { offlineSpeechReady() },
            sessionFactory = { owner, allowed, events -> offlineSpeechSessionFactory(owner, allowed, events) },
            current = ::voiceEditorCurrent,
            inputEnabled = { VoiceSettingsPreferences(applicationContext).enabled("input") &&
                voiceRuntime.configuration.value?.dictation != "DOUBAO" },
            currentText = { ComposerReferences(draft).text },
            applyPartialDraft = ::applyRecognizedPartial,
            applyDraft = { target, text, cursor ->
                check(voiceEditorCurrent(target)) { "dictation_editor_changed" }
                dictationDraft = null
                dictationDraftRevision = null
                val next = ComposerReferences(draft).edit(text)
                updateDraft(next, ownedRecognition = true)
                check(draft == next) { "offline_dictation_draft_not_saved" }
                selectionStart = ComposerReferences(next).toSource(cursor); selectionEnd = selectionStart
                publishChat()
            })
    }
    private fun startOfflineDictation(startupTrace: DictationStartupTrace? = null) {
        if (offlineHost.state.value.target?.let(::voiceEditorCurrent) == true) {
            offlineHost.invalidate()
            invalidatePreparedSpeech()
            return
        }
        invalidateConfiguredVoice()
        dictationHost.invalidate()
        val projection = ComposerReferences(draft)
        val target = DictationDraftTarget(selected?.id?.value, editorGeneration, draftRevision)
        captureDictationDraft(target)
        offlineHost.start(target, projection.text, projection.toVisible(selectionStart), projection.toVisible(selectionEnd), startupTrace)
    }
    private val imageHost by lazy { ImageChatHost.obtain(controller, { if (activityUsable()) publishChat() },
        { if (activityUsable()) toast(it) }, ::settleImageReceipt) }
    private var videoPickerBinding by mutableStateOf<app.daiyu.android.ui.screens.chat.attachments.VideoPickerBinding?>(null)
    private var videoComposerControls by mutableStateOf<app.daiyu.android.ui.screens.chat.attachments.VideoComposerControls?>(null)
    private data class VideoPickEntry(val owner: ChatController.TextSendOwner, val epoch: Long)
    private var videoPickEntry by mutableStateOf<VideoPickEntry?>(null)
    private var videoSending by mutableStateOf(false)
    private var submittedVideoCovers: Pair<VideoDraftRequest,
        Map<app.daiyu.android.media.video.VideoAttachment, androidx.compose.ui.graphics.ImageBitmap>>? = null
    private var acceptedVideoCovers: Pair<String,
        Map<app.daiyu.android.media.video.MessageVideoReference, androidx.compose.ui.graphics.ImageBitmap>>? = null
    private var videoReceiptRequest: VideoDraftRequest? = null
    private var videoReceiptEditor: ControllerVideoEditor? = null
    private var videoDialog: android.app.AlertDialog? = null
    private val draftVideos by retainedComposerVideoState { videoHost.state }
    private val emptyVideoBlocked by derivedStateOf(structuralEqualityPolicy()) { videoComposerControls?.blocked == true }
    private val videoHost get() = controller.videoHost
    private val videoUi = object : ControllerVideoUi {
        override fun editor() = ControllerVideoEditor(selected?.id?.value, editorGeneration, draftRevision,
            inlineMessageEditor?.text ?: draft,
            activityUsable() && voiceForeground && retainedPage == "chat" && !sidebarVisible, inlineMessageEditor?.target)

        override fun showResubmission(prompt: app.daiyu.android.model.videos.VideoApprovalGate.Prompt,
            text: String, decision: (Boolean) -> Unit) {
            videoDialog?.dismiss()
            var answered = false
            fun answer(approved: Boolean) { if (!answered) { answered = true; decision(approved) } }
            videoDialog = android.app.AlertDialog.Builder(this@MainActivity)
                .setTitle("重新上传原视频")
                .setMessage(prompt.disclosure)
                .setHapticPositiveButton("允许本次上传") { _, _ -> answer(true) }
                .setHapticNegativeButton("取消") { _, _ -> answer(false) }
                .setOnCancelListener { answer(false) }.create().also { dialog ->
                    dialog.setOnDismissListener {
                        answer(false)
                        if (videoDialog === dialog) videoDialog = null
                    }
                    dialog.show()
                }
        }
    }
    private var toolLocationDialog: android.app.AlertDialog? = null
    private var toolLocationQuestion: RunScreenLocation.Question? = null
    private val toolLocationUi = object : RunScreenLocationUi {
        override fun show(question: RunScreenLocation.Question) {
            fun available() = activityUsable() && voiceForeground && retainedPage == "chat" && !sidebarVisible && selectionReady
            if (!available()) { question.answer(null); return }
            toolLocationDialog?.dismiss()
            toolLocationQuestion = question
            toolLocationDialog = android.app.AlertDialog.Builder(this@MainActivity)
                .setTitle("选择本次运行的执行位置")
                .setMessage("只选择执行位置。后台不可用时不会改用前台；取消后本次运行不再询问。")
                .setHapticPositiveButton("本次使用前台") { _, _ -> question.answer(if (available()) TaskSurface.FOREGROUND else null) }
                .setHapticNegativeButton("本次使用后台") { _, _ -> question.answer(if (available()) TaskSurface.BACKGROUND else null) }
                .setOnCancelListener { question.answer(null) }.create().also { dialog ->
                    dialog.setOnDismissListener {
                        question.answer(null)
                        if (toolLocationDialog === dialog) { toolLocationDialog = null; toolLocationQuestion = null }
                    }
                    dialog.show()
                }
        }
        override fun dismiss(question: RunScreenLocation.Question) {
            if (toolLocationQuestion === question) { toolLocationDialog?.dismiss(); toolLocationDialog = null; toolLocationQuestion = null }
        }
    }
    private var commandDialog: android.app.AlertDialog? = null
    private var commandRequest: app.daiyu.android.integration.tools.CommandApprovalRequest? = null
    private val commandApprovalUi = object : app.daiyu.android.integration.tools.CommandApprovalUi {
        override fun show(request: app.daiyu.android.integration.tools.CommandApprovalRequest, answer: (Boolean) -> Unit) {
            fun available() = activityUsable() && lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED) &&
                retainedPage == "chat" && !sidebarVisible && selectionReady &&
                selected?.id == request.owner.conversationId
            if (!available()) { answer(false); return }
            commandDialog?.dismiss()
            commandRequest = request
            val decided = AtomicBoolean(false)
            fun decide(value: Boolean) {
                if (decided.compareAndSet(false, true)) answer(value && available() && commandRequest === request)
            }
            commandDialog = android.app.AlertDialog.Builder(this@MainActivity)
                .setTitle("批准本次终端命令").setMessage(request.disclosure)
                .setHapticPositiveButton("仅允许本次") { _, _ -> decide(true) }
                .setHapticNegativeButton("拒绝") { _, _ -> decide(false) }
                .setOnCancelListener { decide(false) }.create().also { dialog ->
                    dialog.setOnDismissListener {
                        decide(false)
                        if (commandDialog === dialog) { commandDialog = null; commandRequest = null }
                    }
                    dialog.show()
                }
        }
        override fun dismiss(request: app.daiyu.android.integration.tools.CommandApprovalRequest) {
            if (commandRequest === request) { commandDialog?.dismiss(); commandDialog = null; commandRequest = null }
        }
    }
    private fun revokeCommandApproval() {
        controller.revokeCommandApproval()
        toolLocationQuestion?.answer(null)
        toolLocationDialog?.dismiss()
        commandDialog?.dismiss(); commandDialog = null; commandRequest = null
    }

    private fun fenceVideoRoute(source: VideoRouteInvalidation, detachHost: Boolean = true) {
        videoPickEntry = null
        controller.invalidateVideo(videoUi, source) // Fence the unaccepted editor before dismissing; accepted runs keep their owner.
        videoDialog?.dismiss(); videoDialog = null
        if (detachHost && controller.ownsVideoUi(videoUi)) videoHost.detach()
    }
    private fun videoComposerAvailable(mixedHandoff: Boolean = false) = terminalEditor == null &&
        shizukuEditor == null && mcpApproval == null && !mcpPreparing && browserApproval == null && generationApproval == null &&
        pendingTextSend == null && controller.textSendState() == null &&
        (mixedHandoff || !imageHost.busy) && !imageHost.selecting && !shizukuWritesBlocked &&
        (!imageHost.hasAttachments || imageHost.session.attachments.state.value.canSubmit)
    @Composable private fun VideoComposerPanel(hideDraft: Boolean,
        composerStrip: @Composable ((@Composable () -> Unit)?) -> Unit) {
        val picker = videoPickerBinding
        if (picker == null) {
            if (!hideDraft) composerStrip(null)
            return
        }
        val pick = videoPickEntry
        app.daiyu.android.ui.screens.chat.attachments.VideoAttachments(videoHost, selected?.id?.value,
            app.daiyu.android.ui.screens.chat.attachments.VideoDraftText(draft, editorGeneration, draftRevision),
            onHandoff = { request, text, settle ->
                handoffVideo(request, ControllerVideoEditor(request.conversation, text.editorGeneration,
                    text.revision, text.text, true), settle)
            }, enabled = videoComposerAvailable(),
            parentBusy = videoSending || !controller.parallelTextAvailable(selected?.id),
            selectionBusy = videoSending || !controller.ready || controller.dataBusy,
            compact = true, manageLifecycle = false, pickerBinding = picker, pickRequest = pick, hideDraft = hideDraft,
            composerStrip = composerStrip, onControls = { controls ->
                videoComposerControls = controls
                if (controls != null && pick != null && videoPickEntry === pick) {
                    val current = activityUsable() && voiceForeground && retainedPage == "chat" && !sidebarVisible &&
                        pick.owner == ChatController.TextSendOwner(selected?.id, editorGeneration, draftRevision) &&
                        pick.epoch == contextManagementEntryEpoch
                    if (!current) videoPickEntry = null
                    else if (controls.canSelect) {
                        val launched = controls.select()
                        if (launched && videoPickEntry === pick) videoPickEntry = null
                        if (!launched) toast("视频选择器未打开，请重试")
                    }
                }
            }, onControlsDisposed = { disposed ->
                if (videoComposerControls === disposed) videoComposerControls = null
            })
    }
    private fun handoffVideo(request: VideoDraftRequest, original: ControllerVideoEditor,
        settle: (VideoDraftReceipt) -> Boolean) {
        if (videoSending || videoUi.editor() != original || !videoComposerAvailable(mixedHandoff = request.images != null) ||
            (request.images != null) != imageHost.hasAttachments) {
            settle(VideoDraftReceipt(request.conversation, request.owner, request.revision,
                request.videos, VideoDraftOutcome.REJECTED)); return }
        videoSending = true
        userEntranceVideoRequest = request
        videoReceiptRequest = request; videoReceiptEditor = original
        submittedVideoCovers = request to videoHost.draftCoversFor(request)
        acceptedVideoCovers = null
        val previewKey = "video:${request.owner}:${request.revision}"
        val optimistic = pendingComposerMedia?.takeIf { it.videoRequest === request }
        if (optimistic == null) userMessageEntrance = UserMessageEntrance(previewKey, waitForIme = true)
        publishChat(rowsChanged = false, scrollRequest = if (optimistic == null) ChatScrollRequest(++scrollSerial) else chatState.scrollRequest)
        val queued = controller.sendVideos(selected, request, original, onPreparedUser = { userId ->
            if (activityUsable() && userEntranceVideoRequest === request && videoUi.editor() == original) {
                if (optimistic != null) optimistic.preview = optimistic.preview.copy(settledUserId = userId.value)
                userMessageEntrance?.takeIf { it.key == previewKey || it.key == optimistic?.preview?.key }?.messageId = userId.value
                publishChat(rowsChanged = false)
            }
        }, pauseControl = optimistic?.pauseControl) { receipt, _ ->
            // Settle the retained host even when the originating Activity has been destroyed.
            settle(receipt)
            if (activityUsable()) { settleRetainedVideoReceipt(); publishChat() }
        }
        if (!queued) {
            userEntranceVideoRequest = null
            if (userMessageEntrance?.key == previewKey) userMessageEntrance = null
            videoSending = false
            videoReceiptRequest = null; videoReceiptEditor = null
            submittedVideoCovers = null
            settle(VideoDraftReceipt(request.conversation, request.owner, request.revision, request.videos,
                VideoDraftOutcome.REJECTED))
            publishChat(rowsChanged = false)
        }
    }
    private fun settleRetainedVideoReceipt() {
        if (!activityUsable() || !selectionReady) return
        val sending = controller.videoSendState() ?: return
        val request = sending.request
        val liveSubmission = userEntranceVideoRequest === request
        val now = videoUi.editor()
        videoSending = sending.receipt == null
        if (videoReceiptRequest !== request) {
            if (!now.visible) return
            // A replacement Activity adopts once, after its initial DB draft has loaded. A route
            // departure in this Activity keeps its old captured editor and cannot re-adopt it.
            videoReceiptRequest = request
            if (now.conversation == request.conversation &&
                (now.text == request.text || now.text == sending.pauseControl?.draft?.text ||
                    sending.receipt?.outcome == VideoDraftOutcome.ACCEPTED && now.text.isEmpty())) {
                videoReceiptEditor = now
            } else videoReceiptEditor = null
        }
        videoSending = sending.receipt == null
        val receipt = sending.receipt ?: return
        if (receipt.outcome == VideoDraftOutcome.ACCEPTED) messageMediaCommitRevision++
        videoHost.settle(receipt)
        val original = videoReceiptEditor
        val accepted = original != null && (
            videoEditorReceiptMatches(original, now, request, receipt) ||
                // The recreated editor may have loaded the already-consumed empty DB draft.
                original == now && original.visible && (original.text.isEmpty() || original.text == sending.pauseControl?.draft?.text) &&
                original.conversation == request.conversation && videoReceiptMatches(request, receipt) &&
                receipt.outcome == VideoDraftOutcome.ACCEPTED)
        val conversation = sending.conversation
        val covers = submittedVideoCovers?.takeIf { it.first === request }?.second.orEmpty()
        submittedVideoCovers = null
        controller.acknowledgeVideoSend(request)
        if (userEntranceVideoRequest === request) userEntranceVideoRequest = null
        videoSending = false
        if (accepted && conversation != null) {
            val optimistic = pendingComposerMedia?.takeIf { it.videoRequest === request }
            val entry = userMessageEntrance?.takeIf { liveSubmission &&
                (it.key == "video:${request.owner}:${request.revision}" || it.key == optimistic?.preview?.key) &&
                it.messageId != it.key }
            if (optimistic != null) {
                optimistic.preview.settledUserId?.let { acceptComposerMedia(optimistic, conversation.id, it) }
                if (pendingComposerMedia === optimistic) pendingComposerMedia = null
            }
            if (entry != null && covers.isNotEmpty()) {
                val owner = app.daiyu.android.media.video.MessageVideoOwner(conversation.id.value, entry.messageId)
                acceptedVideoCovers = entry.messageId to covers.mapKeys { (video, _) ->
                    app.daiyu.android.media.video.MessageVideoReference(owner, video.id, video.mime, video.bytes,
                        video.sha256, video.durationMs, video.width, video.height)
                }
            }
            val source = selected?.id
            selected = conversation; editorGeneration++; draftRevision++
            finishComposerSuccessor(sending.pauseControl?.draft, conversation, source)
            controller.preferences.edit().putString("selected", conversation.id.value).apply()
            controlOwner = controller.activeFor(conversation.id)?.takeIf { it.status == RunStatus.RUNNING }
            publishChat(); loadAcceptedHistory(conversation, animateUserMessage = liveSubmission,
                mediaRevision = request.revision, positionedAtSend = liveSubmission)
        } else {
            if (liveSubmission && userMessageEntrance?.key == "video:${request.owner}:${request.revision}") userMessageEntrance = null
            pendingComposerMedia?.takeIf { it.videoRequest === request }?.let(::discardComposerMedia)
        }
    }
    // A mount is an editor capability, never saved across Activity recreation or A -> A entry.
    private class ShizukuEditor(val conversation: Conversation?, val generation: Long,
        val revision: Long, val text: String) {
        var preview: ControllerShizukuPreparation? = null
    }
    private var shizukuEditor by mutableStateOf<ShizukuEditor?>(null)
    private var shizukuInFlight by mutableStateOf<ControllerShizukuPreparation?>(null)
    private val shizukuWritesBlocked: Boolean get() = shizukuInFlight != null ||
        controller.shizukuPreparation()?.isSubmitted() == true || controller.generationSubmissionPending() ||
        controller.guiBlocksConversation(selected?.id)
    private val imagePicker = registerForActivityResult(ActivityResultContracts.GetMultipleContents()) { uris ->
        imageHost.picked(if (videoSending || videoHost.state.fenced) emptyList() else uris)
    }
    private class EditImagePick(val visit: Any, val host: MessageEditImageDraft,
        val selection: app.daiyu.android.ui.screens.chat.attachments.ImageAttachmentSelection) {
        var live = true
        var firstPickerHop = true
        var pickerAway = false
        var returned = false
        var uris: List<Uri> = emptyList()
    }
    private var editImagePick: EditImagePick? = null
    private val editImagePicker = registerForActivityResult(ActivityResultContracts.GetMultipleContents()) { uris ->
        editImagePick?.let { request ->
            request.returned = true; request.uris = uris
            settleEditImages()
        }
    }
    private fun pickEditImages() {
        val editor = inlineMessageEditor ?: return
        if (!chatReferenceAvailable() || !generationResumed() || !voiceForeground || editImagePick != null) return
        val selection = editor.additions.select() ?: return
        val request = EditImagePick(editor.visit, editor.additions, selection)
        editImagePick = request
        try { editImagePicker.launch("image/*") }
        catch (_: Exception) {
            editImagePick = null; editor.additions.cancelSelection(selection)
            toast("无法打开图片选择器；编辑内容保留")
        }
    }
    private fun settleEditImages() {
        val request = editImagePick ?: return
        if (!request.returned) return
        if (!request.live || inlineMessageEditor?.visit !== request.visit) {
            request.host.cancelSelection(request.selection); editImagePick = null; return
        }
        if (!generationResumed() || !voiceForeground) return
        editImagePick = null
        if (chatReferenceAvailable()) request.host.picked(request.selection, request.uris)
        else request.host.cancelSelection(request.selection)
    }
    private class ComposerShortcutPick(
        val trigger: app.daiyu.android.ui.screens.chat.conversation.ComposerShortcut,
        val text: String, val owner: ChatController.TextSendOwner,
    ) {
        var choices by mutableStateOf<List<app.daiyu.android.ui.screens.chat.conversation.ComposerShortcutChoice>?>(null)
        var error by mutableStateOf<String?>(null)
    }
    private var composerShortcutPick by mutableStateOf<ComposerShortcutPick?>(null)
    private fun composerShortcutAvailable() = activityUsable() && selectionReady && retainedPage == "chat" &&
        !sidebarVisible && inlineMessageEditor == null && controller.ready && !controller.dataBusy && chatState.composer.enabled &&
        pendingTextSend == null && controller.textSendState() == null && !imageHost.sending && !videoSending &&
        !shizukuWritesBlocked && terminalEditor == null && guiEditor == null
    private fun shortcutPickPresented(pick: ComposerShortcutPick) = composerShortcutPick === pick &&
        composerShortcutAvailable() && selected?.id == pick.owner.conversationId &&
        editorGeneration == pick.owner.editorGeneration && draftRevision == pick.owner.draftRevision && draft == pick.text
    private fun shortcutPickCurrent(pick: ComposerShortcutPick) = shortcutPickPresented(pick) && voiceForeground && generationResumed()

    private fun openComposerShortcut(trigger: app.daiyu.android.ui.screens.chat.conversation.ComposerShortcut, expected: String) {
        if (!composerShortcutAvailable() || !voiceForeground || !generationResumed() || draft != expected) return
        val pick = ComposerShortcutPick(trigger, expected,
            ChatController.TextSendOwner(selected?.id, editorGeneration, draftRevision))
        composerShortcutPick = pick
        lifecycleScope.launch {
            try {
                val choices = withContext(Dispatchers.IO) {
                    if (trigger.kind == app.daiyu.android.ui.screens.chat.conversation.ComposerShortcutKind.CONVERSATION) {
                        val attached = app.daiyu.android.references.PromptReferences.conversations(listOf(expected)).map { it.id }.toSet()
                        controller.database.readableDatabase.rawQuery(
                            "SELECT id,title FROM conversations ORDER BY updated DESC,id", null).use { cursor ->
                            buildList {
                                while (cursor.moveToNext()) {
                                    val id = cursor.getString(0)
                                    if (id != pick.owner.conversationId?.value && id !in attached)
                                        add(app.daiyu.android.ui.screens.chat.conversation.ComposerShortcutChoice(id,
                                            cursor.getString(1).ifBlank { "新会话" }))
                                }
                            }
                        }
                    } else {
                        val state = controller.skillManagement().snapshot()
                        val selected = app.daiyu.android.references.PromptReferences.skillIds(expected)
                        val conversation = pick.owner.conversationId
                        val assistantId = if (conversation == null) assistantStore.selectedId.value
                            else controller.database.assistantId(conversation)
                        val enabled = assistantId?.let { assistantStore.forConversation(conversation).read(it) }?.enabledSkillIds.orEmpty().toSet()
                        state.assistantSkills().filter { it.id !in selected && it.selectedBy(enabled) }
                            .map { app.daiyu.android.ui.screens.chat.conversation.ComposerShortcutChoice(
                                it.id, it.name, it.description) }
                    }
                }
                if (shortcutPickPresented(pick)) pick.choices = choices
            } catch (_: Exception) { if (shortcutPickPresented(pick)) pick.error = "读取失败，请重新选择" }
        }
    }
    private fun chooseComposerShortcut(pick: ComposerShortcutPick,
        choice: app.daiyu.android.ui.screens.chat.conversation.ComposerShortcutChoice) {
        if (!shortcutPickCurrent(pick) || pick.choices?.none { it.id == choice.id } != false) return
        val projection = ComposerReferences(pick.text)
        val trigger = pick.trigger
        if (trigger.start !in 0..trigger.end || trigger.end > projection.text.length) return
        val conversation = trigger.kind == app.daiyu.android.ui.screens.chat.conversation.ComposerShortcutKind.CONVERSATION
        if (conversation && projection.references.count { it.kind == "会话" } >= 16) { toast("最多引用16个会话"); return }
        val replacement = if (conversation) "" else "/skill:${choice.id} "
        val body = projection.text.replaceRange(trigger.start, trigger.end, replacement)
        var next = projection.edit(body)
        if (conversation) next = next + (if (next.isEmpty()) "" else "\n") +
            app.daiyu.android.references.PromptReferences.encode(choice.id, choice.title)
        composerShortcutPick = null
        updateDraft(next)
        if (draft == next) {
            selectionStart = ComposerReferences(next).toSource(trigger.start + replacement.length)
            selectionEnd = selectionStart
            publishChat(rowsChanged = false)
        }
    }

    private class ChatReferencePick(val tree: Boolean, val owner: ChatController.TextSendOwner, val text: String,
        val editVisit: Any? = null) {
        var live = true
        var firstPickerHop = true
        var pickerAway = false
        var returned = false
        var uri: Uri? = null
        var resultData: Intent? = null
        var settling = false
        val signal = android.os.CancellationSignal()
        var panel: app.daiyu.android.attachments.ImportPanel? = null
    }
    private var chatReferencePick: ChatReferencePick? = null
    private val chatReferencePicker = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val request = chatReferencePick
        referenceTrace(request?.tree, when {
            request == null -> EntryPhase.RESULT_WITHOUT_OWNER
            result.resultCode == RESULT_OK -> EntryPhase.RESULT_OK
            else -> EntryPhase.RESULT_CANCELLED
        }, if (request?.live == false) EntryReason.REVOKED else null)
        if (request != null && !request.returned) {
            request.returned = true
            request.uri = if (request.live && result.resultCode == RESULT_OK) result.data?.let {
                app.daiyu.android.platform.PlatformSettingsAccess.readableUri(it, request.tree)
            } else null
            request.resultData = if (request.uri != null) result.data else null
            if (request.live && result.resultCode == RESULT_OK && request.uri == null)
                referenceTrace(request.tree, EntryPhase.RESULT_REJECTED, EntryReason.INVALID_URI)
            settleChatReference()
        }
    }
    private fun referenceTrace(tree: Boolean?, phase: EntryPhase, reason: EntryReason? = null) {
        val route = EntryRoute.picker(tree)
        RuntimeDiagnostics.attachmentEntry(route, phase, reason)
        android.util.Log.i("DaiyuReference", "${route.name} ${phase.name}${reason?.let { " reason=${it.name}" }.orEmpty()}")
    }
    // Draft references and media can coexist; only a media submission or an unresolved receipt owns the draft.
    private fun composerMediaOwnsDraft(): Boolean {
        val videos = videoHost.state
        return pendingComposerMedia != null || imageHost.busy || videos.submitting || videos.fenced || videos.recovering
    }

    // A picker writes only to the draft, even while that conversation has a live reply.
    private fun chatReferenceBlocker(): EntryReason? = when {
        !activityUsable() -> EntryReason.ACTIVITY_UNUSABLE
        !selectionReady -> EntryReason.SELECTION_NOT_READY
        retainedPage != "chat" || sidebarVisible -> EntryReason.CHAT_NOT_VISIBLE
        !controller.ready || controller.dataBusy -> EntryReason.CONTROLLER_BUSY
        pendingTextSend != null || controller.textSendState() != null -> EntryReason.TEXT_SEND_PENDING
        (inlineMessageEditor?.uncertain ?: composerMediaOwnsDraft()) -> EntryReason.EDITOR_OR_MEDIA_BUSY
        videoSending || shizukuWritesBlocked -> EntryReason.WRITE_IN_PROGRESS
        terminalEditor != null ||
            guiEditor != null || shizukuEditor != null || browserApproval != null || browserPreparing ||
            generationApproval != null || generationRequest != null || mcpApproval != null || mcpPreparing || prompt != null -> EntryReason.ANOTHER_ENTRY_PENDING
        else -> null
    }
    private fun chatReferenceAvailable() = chatReferenceBlocker() == null
    private fun editReferencePending(editor: InlineMessageEditor) =
        chatReferencePick?.let { it.live && it.editVisit === editor.visit } == true
    private fun chatReferenceMatches(request: ChatReferencePick) =
        request.owner == ChatController.TextSendOwner(selected?.id, editorGeneration, draftRevision) &&
            request.editVisit === inlineMessageEditor?.visit && request.text == (inlineMessageEditor?.text ?: draft)
    private fun revokeChatReferencePick(preserveShortcut: Boolean = false) {
        if (!preserveShortcut) composerShortcutPick = null
        val request = chatReferencePick ?: return
        request.live = false; request.uri = null; request.panel?.stop()
        // Keep an unreturned slot reserved so its ActivityResult cannot enter a newer request.
        if (request.returned && !request.settling) chatReferencePick = null
    }
    private fun pickChatReference(tree: Boolean) {
        val blocker = when {
            !generationResumed() || !voiceForeground -> EntryReason.NOT_RESUMED
            else -> chatReferenceBlocker() ?: if (chatReferencePick != null) EntryReason.PICKER_PENDING else null
        }
        if (blocker != null) { referenceTrace(tree, EntryPhase.LAUNCH_BLOCKED, blocker); return }
        val request = ChatReferencePick(tree, ChatController.TextSendOwner(selected?.id, editorGeneration, draftRevision),
            inlineMessageEditor?.text ?: draft, inlineMessageEditor?.visit)
        chatReferencePick = request
        referenceTrace(tree, EntryPhase.LAUNCH_REQUESTED)
        try { chatReferencePicker.launch(app.daiyu.android.platform.PlatformSettingsAccess.pickerIntent(tree)) }
        catch (_: Exception) {
            referenceTrace(tree, EntryPhase.LAUNCH_FAILED)
            if (chatReferencePick === request) chatReferencePick = null
            toast("无法打开文件选择器")
        }
    }
    private fun settleChatReference() {
        val request = chatReferencePick ?: return
        if (!request.returned || request.settling) return
        if (!request.live) { chatReferencePick = null; return }
        if (!generationResumed() || !voiceForeground) return
        val uri = request.uri ?: run { chatReferencePick = null; return }
        val blocker = chatReferenceBlocker() ?: if (!chatReferenceMatches(request)) EntryReason.OWNER_CHANGED else null
        if (blocker != null) { referenceTrace(request.tree, EntryPhase.RESULT_BLOCKED, blocker); chatReferencePick = null; return }
        val raw = uri.toString()
        if (raw.any { it.code < 0x20 || it.code == 0x7f }) {
            referenceTrace(request.tree, EntryPhase.RESULT_REJECTED, EntryReason.INVALID_URI)
            chatReferencePick = null; return
        }
        val data = request.resultData
        request.settling = true
        if (request.editVisit != null) publishChat(rowsChanged = false)
        lifecycleScope.launch {
            val panel = app.daiyu.android.attachments.ImportPanel(this@MainActivity, request.signal)
            request.panel = panel
            val store = app.daiyu.android.attachments.OpenedFileStore(applicationContext)
            val received = mutableListOf<app.daiyu.android.attachments.OpenedFileStore.Document>()
            var accepted = false
            try {
                if (data == null) return@launch
                var details: String? = null
                var child: Uri? = null
                while (details == null) {
                    request.signal.throwIfCanceled()
                    panel.loading()
                    val attempt = AttachmentAttempt()
                    try {
                        if (request.tree && child == null) {
                            details = withContext(Dispatchers.IO) {
                                attempt.step = AttachmentAttempt.Step.TREE_RESOLVE
                                val path = app.daiyu.android.references.TerminalReference.resolve(applicationContext,
                                    uri, true, request.signal) ?: return@withContext null
                                attempt.step = AttachmentAttempt.Step.TREE_GRANT
                                if (!platformSaf.acceptChat(data, true)) return@withContext null
                                val label = app.daiyu.android.references.ChatReferenceMetadata.describe(contentResolver, uri, true)
                                app.daiyu.android.references.TerminalReference.format(uri, path, true, label, platformSaf.canWrite(uri))
                            }
                            if (details != null) break
                            attempt.step = AttachmentAttempt.Step.TREE_LIST
                            child = panel.choose(uri) ?: return@launch
                        }
                        details = withContext(Dispatchers.IO) {
                            val doc = store.import(child ?: uri, data.type, request.signal, platformSaf, data.flags,
                                workspace = { controller.freezeConversationWorkspaceOnWorker(request.owner.conversationId) },
                                fromTree = if (request.tree) uri else null, attempt = attempt, progress = panel::report)
                            attempt.step = AttachmentAttempt.Step.FORMAT
                            received.add(doc)
                            doc.reference()
                        }
                    } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
                    catch (failure: Exception) {
                        val report = attempt.failure(failure)
                        val route = EntryRoute.picker(request.tree)
                        RuntimeDiagnostics.attachmentEntry(route, EntryPhase.SOURCE_FAILED, report.reason, failure = report)
                        android.util.Log.i("DaiyuReference", "${route.name} SOURCE_FAILED $report")
                        if (!panel.retry(failure)) return@launch
                    }
                }
                request.signal.throwIfCanceled()
                if (chatReferencePick !== request || !request.live || !generationResumed() || !voiceForeground ||
                    !chatReferenceAvailable() || !chatReferenceMatches(request)) {
                    val reason = when {
                        chatReferencePick !== request || !request.live -> EntryReason.REVOKED
                        !generationResumed() || !voiceForeground -> EntryReason.NOT_RESUMED
                        else -> chatReferenceBlocker() ?: EntryReason.OWNER_CHANGED
                    }
                    referenceTrace(request.tree, EntryPhase.APPLY_BLOCKED, reason); return@launch
                }
                val next = if (request.text.isEmpty()) checkNotNull(details) else "${request.text}\n$details"
                val editor = inlineMessageEditor
                if (request.editVisit != null && editor?.visit === request.editVisit) {
                    inlineMessageEditor = editor.copy(text = next, selectionStart = next.length, selectionEnd = next.length)
                    accepted = true
                    referenceTrace(request.tree, EntryPhase.DRAFT_ADDED)
                    publishChat(rowsChanged = false)
                } else if (request.editVisit == null && editor == null) {
                    updateDraft(next)
                    if (draft == next) {
                        accepted = true
                        referenceTrace(request.tree, EntryPhase.DRAFT_ADDED)
                        selectionStart = next.length; selectionEnd = next.length; publishChat(rowsChanged = false)
                    } else { referenceTrace(request.tree, EntryPhase.DRAFT_NOT_SAVED); toast("引用未加入") }
                }
            } catch (_: android.os.OperationCanceledException) {
                referenceTrace(request.tree, EntryPhase.RECEIVER_CANCELLED)
            } finally {
                panel.close(); request.panel = null
                withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) { store.finish(received, accepted, platformSaf) }
                if (chatReferencePick === request) {
                    chatReferencePick = null
                    if (request.editVisit != null && activityUsable()) publishChat(rowsChanged = false)
                }
            }
        }
    }
    private val rootExitConfirmation = RootExitConfirmation()
    private var rootExitToast: Toast? = null

    private fun resetRootExitConfirmation() {
        rootExitConfirmation.reset()
        rootExitToast?.cancel()
        rootExitToast = null
    }

    private fun handleRootBack(hideIme: () -> Unit) {
        if (!activityUsable() || !lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED) ||
            retainedPage != "chat" || sidebarVisible) return
        if (ViewCompat.getRootWindowInsets(window.decorView)?.isVisible(WindowInsetsCompat.Type.ime()) == true) {
            resetRootExitConfirmation()
            hideIme()
            return
        }
        if (rootExitConfirmation.shouldExit(SystemClock.elapsedRealtime())) {
            resetRootExitConfirmation()
            finish()
        } else {
            rootExitToast?.cancel()
            rootExitToast = Toast.makeText(this, "再按一次返回退出应用", Toast.LENGTH_SHORT).also { it.show() }
        }
    }

    private var sidebarVisibleState by mutableStateOf(false)
    private var sidebarVisible: Boolean
        get() = sidebarVisibleState
        set(value) {
            if (value != sidebarVisibleState) resetRootExitConfirmation()
            // Opening revokes even without a visit; closing cannot revive clicks rendered behind it.
            if (value != sidebarVisibleState) revokeContextManagementEntry()
            if (value && !sidebarVisibleState) revokeCommandApproval()
            if (value && !sidebarVisibleState) { revokeChatReferencePick(); voiceConversationDialogOwner = null; revokePlatformActionVisit(); cancelBrowserDownloadVisit(); revokeTerminalJobsVisit(); stopCascadeVoice(); pauseNonCallVoice(keepDictation = true); fenceVideoRoute(VideoRouteInvalidation.SIDEBAR); cancelGenerationEditor(); cancelGenerationOutputs(); cancelTerminalEditor(); leaveGuiEditor(); cancelMcpEditor() }
            sidebarVisibleState = value
            refreshFloatingCall()
        }
    private class ContextManagementVisit(val owner: ContextManagementOwner,
        val adapter: ContextManagementControllerAdapter)
    private var contextManagementVisit by mutableStateOf<ContextManagementVisit?>(null)
    private class ContextManagementPage(val conversation: ConversationId, val generation: Long) {
        val presentation = app.daiyu.android.ui.screens.chat.context.ContextManagementPresentation()
    }
    private var contextManagementPage by mutableStateOf<ContextManagementPage?>(null)
    // Entry authority is separate from the shared editor generation and is never restored/saved.
    private var contextManagementEntryEpoch by mutableStateOf(0L)
    // Revoke BEFORE navigation/lifecycle changes, including when no route has been opened yet.
    private fun revokeContextManagementEntry(closeRoute: Boolean = true, preservePresentation: Boolean = false): Boolean {
        contextManagementEntryEpoch++
        val visit = contextManagementVisit
        contextManagementVisit = null
        val submitted = visit?.adapter?.state?.value?.compressionAccepted == true
        if (visit != null) controller.invalidateContextManagement(visit.adapter)
        if (!preservePresentation || submitted) contextManagementPage = null
        if ((closeRoute || submitted) && retainedPage == "context-management") retainedPage = "chat"
        return visit != null
    }
    private class BrowserResumeTarget(val conversationId: ConversationId?, val owner: WorkStepOwnerUi?) {
        var presentation = app.daiyu.android.browser.BrowserSheetUiState()
    }
    private var browserResumeTarget by mutableStateOf<BrowserResumeTarget?>(null)
    private var browserVisualEpoch by mutableStateOf(0L)
    private var browserVisualVisit by mutableStateOf<BrowserVisualVisit?>(null)
    private var deliveryHtmlVisit by mutableStateOf<app.daiyu.android.delivery.DeliveryHtmlDocument?>(null)
    private val humanBrowsers = mutableMapOf<ConversationId?, LocalBrowserVisual>()
    private fun closeBrowserVisualVisit(clearTarget: Boolean = true) {
        browserVisualEpoch++
        val original = browserVisualVisit
        browserVisualVisit = null
        if (clearTarget) {
            browserResumeTarget = null
            deliveryHtmlVisit = null
        }
        original?.close()
    }
    private fun browserVisualPageCurrent(original: BrowserVisualVisit): Boolean =
        activityUsable() && voiceForeground && generationResumed() && retainedPage == "browser" &&
            !sidebarVisible && browserVisualVisit === original && selected?.id == original.conversationId

    private fun showBrowserTakeoverToast() {
        Toast.makeText(this, R.string.browser_takeover_confirmed, Toast.LENGTH_SHORT).show()
    }

    private fun openBrowserVisualPage(expectedOwner: WorkStepOwnerUi? = null) {
        if (!activityUsable() || !voiceForeground || retainedPage != "chat" || sidebarVisible ||
            !selectionReady || !controller.ready || controller.dataBusy || pendingTextSend != null ||
            controller.textSendState() != null) return
        closeBrowserVisualVisit()
        val original = selected?.id?.let { controller.openBrowserVisual(it, expectedOwner, ::showBrowserTakeoverToast) }
        if (expectedOwner != null && original == null) return
        retainedPage = "browser"
        browserResumeTarget = BrowserResumeTarget(selected?.id, original?.owner?.let {
            WorkStepOwnerUi(it.conversationId.value, it.runId.value, it.id.value)
        })
        browserVisualVisit = original ?: openHumanBrowserVisit()
    }

    private fun openHumanBrowserVisit(): BrowserVisualVisit? = humanBrowsers.getOrPut(selected?.id) {
        LocalBrowserVisual(applicationContext, selected?.id)
    }.let { human ->
        if (human.needsReplacement) {
            browserResumeTarget?.presentation = app.daiyu.android.browser.BrowserSheetUiState()
            human.close()
            LocalBrowserVisual(applicationContext, selected?.id).also {
                humanBrowsers[selected?.id] = it
            }.openVisit()
        } else human.openVisit()
    }

    private fun resumeBrowserVisualPage(target: BrowserResumeTarget?, epoch: Long) {
        if (target == null || browserResumeTarget !== target || epoch != browserVisualEpoch ||
            !activityUsable() || !voiceForeground || !generationResumed() || retainedPage != "browser" ||
            sidebarVisible || selected?.id != target.conversationId || !selectionReady ||
            !controller.ready || controller.dataBusy || pendingTextSend != null ||
            controller.textSendState() != null || browserVisualVisit != null) return
        val next = if (target.owner != null) {
            controller.openBrowserVisual(checkNotNull(target.conversationId), target.owner, ::showBrowserTakeoverToast)
        } else openHumanBrowserVisit()
        if (next == null) toast("原浏览器任务已结束或不可用；请返回会话后重新打开")
        else { browserVisualEpoch++; browserVisualVisit = next }
    }

    private fun resumeContextManagementPage(page: ContextManagementPage?, epoch: Long) {
        if (page == null || contextManagementPage !== page || selected?.id != page.conversation ||
            editorGeneration != page.generation || contextManagementEntryEpoch != epoch ||
            contextManagementVisit != null || !activityUsable() || !voiceForeground ||
            !generationResumed() || sidebarVisible || retainedPage != "context-management") return
        val conversation = page.conversation
        val owner = ContextManagementOwner(conversation, epoch)
        val adapter = controller.openContextManagement(owner) ?: return
        contextManagementEntryEpoch++
        contextManagementVisit = ContextManagementVisit(owner, adapter)
    }

    // A deferred refresh request is not an interaction lock on the retained chat.
    private class ChatReturnRefresh(val conversation: ConversationId?, val editor: Long, var full: Boolean)
    private val chatActivityReturns = ChatActivityReturns()
    private var chatReturnRefresh by ReplayFrameProbe.tag(ReplayFrameProbe.Source.RETURN, mutableStateOf<ChatReturnRefresh?>(null))
    private val releaseDialogs = ReleaseDialogs()
    private var retainedPageState by ReplayFrameProbe.tag(ReplayFrameProbe.Source.ROUTE, mutableStateOf("chat"))
    // Covered settings routes all have the same retained-chat ownership.
    private val chatRouteSelected by ReplayFrameProbe.tag(ReplayFrameProbe.Source.ROUTE, derivedStateOf(structuralEqualityPolicy()) { retainedPageState == "chat" })
    private val chatActionRoute by retainedChatActionRoute({ retainedPageState }, { contextManagementEntryEpoch })
    private var offlineSpeechReturnPage = "chat"
    private var usageReturnPage = "chat"
    private var providersReturnPage = "chat"
    private var skillsReturnPage = "chat"
    private var retainedPage: String
        get() = retainedPageState
        set(value) {
            val routeWork = app.daiyu.android.diagnostics.WindowFramePerformance.forContext(this@MainActivity)?.navigationWork?.begin(NavigationStage.ROUTE)
            app.daiyu.android.diagnostics.synchronousTrace("daiyu.back.route-change") { NavigationFrameWork.timed(NavigationPhase.ROUTE_CHANGE) {
            if (value != "chat") chatReturnRefresh = null
            if (value != "chat") chatActivityReturns.clear()
            if (value != retainedPageState) {
                revokeWorkspaceVisit()
                resetRootExitConfirmation()
                revokeCommandApproval()
                revokeTerminalJobsVisit()
                childStatusVisit = null
                usageVisit = null
                revokeBackupExportPage()
                if (value == "chat") {
                    ReplayFrameProbe.timed(ReplayFrameProbe.Area.ROUTE_MODEL) {
                        refreshConfirmedModelLabel()
                        refreshAutomaticCompression()
                    }
                }
            }
            if (value != "browser") closeBrowserVisualVisit()
            // Revoke before any navigation work, not a later Compose disposal or IO callback.
            if (value != retainedPageState) revokeContextManagementEntry(closeRoute = false)
            if (value != retainedPageState) { revokeChatReferencePick(); voiceConversationDialogOwner = null; revokePlatformActionVisit(); cancelDeferredOpenedBackup() }
            if (value != retainedPageState) { gptSpeedSaveOwner?.revoke(); gptSpeedSaveOwner = null }
            if (value != "chat") cancelBrowserDownloadVisit()
            if (value != "reconnect-settings") {
                reconnectSettingsPageOwner?.revoke()
                reconnectSettingsPageOwner = null
            }
            if (value != retainedPageState) { stopCascadeVoice(); pauseNonCallVoice(keepDictation = true); fenceVideoRoute(VideoRouteInvalidation.PAGE_CHANGE); cancelGenerationOutputs(); leaveGuiEditor() }
            if (value != "models") { modelSaveOwner?.revoke(); modelSaveOwner = null }
            if (value != "session-gateway") {
                gatewayOwner?.revoke(); gatewayOwner = null
                gatewayEditing = null; gatewayProviderEditor = null; gatewayDraft = null
                gatewayReplacementAuthorized = false; gatewayReloadPending = false; gatewayError = null
            }
            if (value != "generation-settings") {
                generationSettingsVisit?.active?.set(false)
                generationSettingsVisit = null
            }
            if (value != "title-model-settings") {
                titleSettingsPageOwner?.revoke()
                titleSettingsPageOwner = null
            }
            if (value == "compression-settings" && value != retainedPageState) {
                automaticCompressionRevision++
            }
            if (value != "compression-settings") {
                compressionSettingsPageOwner?.revoke()
                compressionSettingsPageOwner = null
            }
            if (value == "platform-settings") {
                if (platformSettingsPageOwner == null) platformSettingsPageOwner = Any()
            } else {
                platformSettingsPageOwner = null
                // Retain outstanding request tokens until their callback consumes them. Otherwise a
                // late result could be confused with a second picker opened on a newer page visit.
            }
            if (value != "backup") { if (prompt?.backup == true) prompt = null; backupImportPickerHopPending = false; backupImportVisit = null; pendingBackupImportResult = null; cancelRestorePreview() }
            if (value != "terminal") { terminalPageOwner = null; terminalHistoryFeed = null }
            if (value != "linux-settings" && value != "chat-workspace") {
                linuxSettingsVisit = null
                deliveryWorkspaceLocation = null
                linuxSettingsPageOwner?.close()
                linuxSettingsPageOwner = null
            }
            if (value != "mcp-settings") {
                mcpSettingsPageOwner?.revoke(); mcpSettingsPageOwner = null
            }
            if (value != "browser-settings") {
                browserSettingsPageOwner?.revoke()
                browserSettingsPageOwner = null
            }
            if (value != "chat") {
                historyHitLanding = null
                cancelPaneConversationSelection(); cancelShizukuEditor(); cancelBrowserEditor()
            }
            ReplayFrameProbe.timed(ReplayFrameProbe.Area.ROUTE_MEDIA) {
                speechHost.setVisible(value == "chat" && !sidebarVisible)
                // Chat sheets (including the browser) cover chat without replacing its rendered history.
                // Only thumbnails survive; the original-preview and picker leases still end.
                imageHost.setVisible(value == "chat" && !sidebarVisible, selected?.id?.value,
                    keepThumbnails = retainsChatThumbnails(value))
            }
            retainedPageState = value
            // Routes that bypass returnToChat (including external intents) must also
            // reconcile the newest committed version once the transition is idle.
            if (value == "chat" && streamPending() && voiceForeground && chatReturnRefresh == null)
                chatReturnRefresh = ChatReturnRefresh(selected?.id, editorGeneration, true)
            refreshFloatingCall()
            syncHaptics()
            } }
            routeWork?.finish()
        }
    private var paneState by mutableStateOf(ConversationPaneUiState(emptyList(), null, "", conversationsLoaded = false))
    private var paneConversationsByFolder: Map<String?, List<ConversationSummaryUi>> = emptyMap()
    private data class PaneRevision(val data: Long, val title: Long,
        val active: Set<Triple<ConversationId, MessageId, RunId>>)
    private var paneSnapshotRevision: PaneRevision? = null
    private fun currentPaneRevision() = PaneRevision(controller.dataRevision, controller.titleRevision,
        controller.activeRunOwners())
    // Same rows as paneState.historyConversations, replaced only on accepted publication.
    @Volatile private var publishedPane: RetainedConversationData.PaneSnapshot? = null
    internal var paneSnapshotReader: (ConversationId?) -> RetainedConversationData.PaneSnapshot =
        { activeConversationId -> retainedData.paneSnapshot(activeConversationId, publishedPane) }
    internal data class PaneConversationSnapshot(
        val conversation: Conversation,
        val messages: List<Pair<Long, Message>>,
        val display: app.daiyu.android.storage.MessageDisplayWindow? = null,
        val presentations: app.daiyu.android.ui.screens.chat.conversation.ToolPresentationCache? = null,
        val timeline: RefreshTimeline? = null,
        val modelSelection: ChatGptSpeedSelection? = null,
        val toolReceipts: app.daiyu.android.ui.RetainedToolOutcomes.Snapshot? = null,
        val receiptKey: ToolReceiptKey? = null,
        val preparedThumbnails: ImageChatHost.QueuedThumbnails? = null,
        val indexedHistory: app.daiyu.android.ui.screens.chat.conversation.IndexedChatHistory? = null,
        val scrollTarget: ChatScrollRequest? = null,
        val sidebarSwitch: Boolean = false,
        val readTiming: app.daiyu.android.storage.RecentReadTiming? = null,
    )
    internal var paneConversationReader: (String) -> PaneConversationSnapshot? = { id ->
        val timing = if (ChatGeometryTrace.active || app.daiyu.android.diagnostics.ScrollTextTiming.replay != null)
            app.daiyu.android.storage.RecentReadTiming() else null
        controller.database.visibleConversation(ConversationId(id), timing)?.let { conversation ->
            timing?.apply { conversationUs = lap() }
            PaneConversationSnapshot(conversation, emptyList(),
                controller.database.initialChatDisplay(conversation.id, timing), readTiming = timing)
        }
    }
    internal var paneHistoryIndexReader: (ConversationId, Long?, Boolean, ((IndexedChatHistory) -> Unit)?) ->
        IndexedChatHistory = ::createHistoryIndex
    internal var paneHistoryMetadataReader: (ConversationId, app.daiyu.android.storage.ChatHistoryIndex?,
        app.daiyu.android.storage.IndexReadStats?) -> app.daiyu.android.storage.ChatHistoryIndex =
        { id, previous, stats -> controller.database.chatHistoryIndex(id, previous, stats) }
    internal var paneDisplayWindowReader: (ConversationId) -> app.daiyu.android.storage.MessageDisplayWindow =
        { id -> controller.database.paneDisplayMessages(id) }
    internal var panePresentationPreparer: (String, PaneConversationSnapshot, () -> Unit) ->
        app.daiyu.android.ui.screens.chat.conversation.ToolPresentationCache = { id, snapshot, checkActive ->
        app.daiyu.android.ui.screens.chat.conversation.prepareHistoryPresentations(
            id, snapshot.messages.map { it.second }, snapshot.display, checkActive = checkActive)
    }
    private var paneSelectionJob: Job? = null
    private var sidebarSwitchTrace: SidebarSwitchTrace? = null
    private var paneSelectionRequest: Any? = null
    private var pendingPaneConversationId: String? = null
    private var paneRefreshSerial = 0L
    private var paneRefreshPending = false
    private var paneRefreshRunning = false
    private var paneRefreshClosed = false
    private var paneReadFailureReported = false
    // A row publication already changed a field of ChatScreenState. Check it before
    // data-class equality walks turns (including long tool results) to reach that field.
    // For equal revisions retain the normal structural policy, including chrome updates.
    private var chatState by ReplayFrameProbe.tag(ReplayFrameProbe.Source.CHAT, mutableStateOf(ChatScreenState("代鱼", composer = ComposerUi(enabled = false), historyReady = false),
        object : androidx.compose.runtime.SnapshotMutationPolicy<ChatScreenState> {
            override fun equivalent(a: ChatScreenState, b: ChatScreenState) =
                a.contentRevision == b.contentRevision && a == b
        }))
    // The diagnostic route depends on identity, not every streamed token.
    private val frameChatOwner by derivedStateOf(structuralEqualityPolicy()) { chatState.conversationKey }
    private var initialChatReadFailed = false
    private var lastChatProblemNotice: String? = null
    private var questionCardsSetting by mutableStateOf(app.daiyu.android.config.ConversationSwitch(paused = true))
    private var interactiveModeObservation: AutoCloseable? = null
    @Volatile private var selected: Conversation? = null
        set(value) {
            if (field?.id != value?.id) {
                revokeWorkspaceVisit()
                closeBrowserVisualVisit()
                if (retainedPage == "browser") retainedPage = "chat"
            }
            if (field?.id != value?.id && revokeContextManagementEntry()) editorGeneration++
            if (field?.id != value?.id) { revokePlatformActionVisit(); cancelBrowserDownloadVisit(); cancelStaticGenerationVisit() }
            field = value
        }
    private var draft by mutableStateOf("")
    private var selectionStart = 0
    private var selectionEnd = 0
    @Volatile private var selectionReady = false
    private data class InlineMessageEditor(val key: String, val text: String,
        val target: app.daiyu.android.storage.MessageActionTarget,
        val baseline: app.daiyu.android.storage.MessageActionSnapshot,
        val images: List<app.daiyu.android.ui.screens.chat.conversation.MessageContentUi.Image>,
        val videos: List<app.daiyu.android.media.video.MessageVideoReference>,
        val additions: MessageEditImageDraft,
        val uncertain: Boolean = false,
        val selectionStart: Int = text.length, val selectionEnd: Int = text.length,
        val visit: Any = Any()) {
        val retainedImages get() = images.map { it.image.reference }
        val canSubmit: Boolean get() = !uncertain && !additions.blocked &&
            (text.isNotBlank() || images.isNotEmpty() || videos.isNotEmpty() || additions.ready.isNotEmpty())
    }
    private var inlineMessageEditor by mutableStateOf<InlineMessageEditor?>(null)
    private var submittedEditMedia: Pair<String, ChatEditPreviewMedia>? = null
    private val messageActionHost by lazy { ControllerMessageActionHost(controller) }
    private var messageActionVisit = Any()
    private var messageActionSnapshot: app.daiyu.android.storage.MessageActionSnapshot? = null
    private data class MessageActionRenderKey(val conversation: ConversationId, val editor: Long,
        val rows: List<Message>, val data: Long)
    // Always compare all displayed values in order, including nested lists. Never
    // cache a match against the mutable window or materialize it for every rebind.
    private fun MessageActionRenderKey.matchesShown(): Boolean =
        rows.size == shown.size && rows.indices.all { index -> rows[index] == shown[index].second }

    private var messageActionKey: MessageActionRenderKey? = null
    // Verification may finish without changing a single message. Observe the busy
    // edge in Compose without publishing the entire render key (including its rows).
    private var checkingActionTargets by mutableStateOf(false)
    // Worker observes identity only, never Compose state or a mutable window.
    @Volatile private var messageActionLoading: MessageActionRenderKey? = null
        set(value) {
            field = value
            checkingActionTargets = value != null
        }
    private var messageActionAttempted: MessageActionRenderKey? = null
    private val messageActionRenderedRevision = MessageActionRenderedRevision(
        matcher = { snapshot, rows ->
            app.daiyu.android.diagnostics.synchronousTrace("daiyu.chat.action-match") {
                snapshot.matchesRendered(rows)
            }
        },
    )
    private fun clearInlineMessageEditor() {
        inlineMessageEditor?.additions?.close()
        inlineMessageEditor = null
        editImagePick?.live = false
        if (editImagePick?.returned == true) editImagePick = null
        if (chatReferencePick?.editVisit != null) revokeChatReferencePick()
    }
    private fun suspendMessageActionEditor() {
        messageActionHost.invalidate()
        messageActionVisit = Any()
        messageActionSnapshot = null; messageActionKey = null
        messageActionLoading = null; messageActionAttempted = null
        messageActionRenderedRevision.clear()
    }
    // Presentation only. The worker verified these detached rows before publishing the
    // snapshot/key pair. A fresh edit action must still check the live content below.
    private fun messageEditTargetForDisplay(editor: InlineMessageEditor): Boolean {
        val snapshot = messageActionSnapshot ?: return false
        val key = messageActionKey ?: return false
        return key.conversation == selected?.id && key.conversation == snapshot.conversationId &&
            key.editor == editorGeneration && key.data == controller.dataRevision &&
            editor.target == (snapshot.renderedTargets[editor.key] ?: snapshot.targets[editor.key]) &&
            key.rows.size == shown.size && key.rows.indices.all { key.rows[it] == shown[it].second }
    }
    private fun messageEditTargetCurrent(editor: InlineMessageEditor): Boolean =
        messageEditTargetForDisplay(editor) && messageActionSnapshot?.let { snapshot ->
            snapshot.matchesRendered(shown.map { it.second })
        } == true
    private fun retainUncertainMessageEdit() {
        val editor = inlineMessageEditor ?: return
        inlineMessageEditor = editor.copy(uncertain = true)
        // This edit already preserved the normal draft; consume its revision without revoking its temporary attachments.
        dataRevision = controller.dataRevision
    }
    private fun invalidateMessageActionEditor() {
        clearInlineMessageEditor()
        suspendMessageActionEditor()
    }
    private fun prepareMessageActionSnapshot() {
        val owner = selected?.id ?: run { invalidateMessageActionEditor(); return }
        if (!activityUsable() || !voiceForeground || !selectionReady || displayWindow != null ||
            !controller.messageMutationsAvailable(owner)) return
        // Keep hashing and verification on the action worker. Paging only freezes list structure.
        val requested = messageActionRenderedRevision.rows(owner, currentShownWindow().messages)
        val key = MessageActionRenderKey(owner, editorGeneration, requested, controller.dataRevision)
        if (messageActionKey == key || messageActionLoading == key || messageActionAttempted == key) return
        messageActionSnapshot = null; messageActionKey = null
        // Admitted failures and mismatches consume the key; a busy rejection has not read anything.
        messageActionAttempted = key; messageActionLoading = key
        val visit = messageActionVisit
        val admitted = controller.loadMessageActionSnapshot(owner,
            obsolete = { messageActionLoading !== key },
            accept = { snapshot ->
                app.daiyu.android.diagnostics.synchronousTrace("daiyu.chat.action-revision") {
                    snapshot.conversationId == owner && snapshot.matchesRendered(requested)
                }
            }) { candidate ->
            if (messageActionVisit === visit && messageActionLoading === key) {
                messageActionLoading = null
                if (activityUsable() && voiceForeground && selected?.id == key.conversation && editorGeneration == key.editor &&
                    controller.dataRevision == key.data &&
                    key.matchesShown() && candidate != null && candidate.conversationId == owner) {
                    messageActionSnapshot = candidate; messageActionKey = key
                    inlineMessageEditor?.let { editor ->
                        candidate.refreshedEditTarget(editor.key, editor.target, editor.baseline)?.let { target ->
                            if (target != editor.target) inlineMessageEditor = editor.copy(
                                target = target, baseline = candidate, visit = Any())
                        }
                    }
                    publishChat(rowsChanged = false)
                }
            }
        }
        if (!admitted) {
            messageActionLoading = null
            messageActionAttempted = null
        }
    }
    @Volatile private var editorGeneration = 0L
        set(value) {
            if (field != value) { chatReturnRefresh = null; chatActivityReturns.clear(); closeBrowserVisualVisit() }
            if (field != value) { revokeChatReferencePick(); revokePlatformActionVisit(); cancelBrowserDownloadVisit(); cancelStaticGenerationVisit(); revokeTerminalJobsVisit(); revokeContextManagementEntry(); cancelGenerationEditor(); invalidateMessageActionEditor(); pauseNonCallVoice(); dictationHost.invalidate(); offlineHost.invalidate() }
            field = value
        }
    @Volatile private var draftRevision = 0L
        set(value) {
            if (field != value) {
                revokeChatReferencePick(); revokePlatformActionVisit(); cancelGenerationEditor(); messageActionHost.invalidate()
                if (!applyingDictationDraft && !doubaoCallPresentation.onDraftChanged(selected?.id?.value, remoteVoice.duplexActive)) {
                    pauseNonCallVoice(); dictationHost.invalidate(); offlineHost.invalidate()
                }
            }
            field = value
            if (applyingDictationDraft) dictationDraftRevision = value
        }
    private data class PendingTextSend(val owner: ChatController.TextSendOwner, val text: String,
        val ticket: ChatController.TextSendTicket = ChatController.TextSendTicket(),
        val editorOwner: ChatController.TextSendOwner = owner,
        val positionsOnQueue: Boolean = false)
    private var pendingTextSend by mutableStateOf<PendingTextSend?>(null)
    private class PendingComposerMedia(val editor: ChatController.TextSendOwner, val text: String,
        val imageSession: ImageChatHost.Session, val slots: ComposerMediaSlots, val appendTo: Message?,
        val data: Long, var preview: ChatSubmissionPreview, output: app.daiyu.android.model.generation.MediaSelection?) {
        val pauseControl = if (appendTo == null) ChatController.ComposerSendPause(output) else null
        val successor = pauseControl?.draft ?: ComposerSuccessorDraft()
        var videoRequest: VideoDraftRequest? = null
        var imageUserId: String? = null
    }
    private var pendingComposerMedia by mutableStateOf<PendingComposerMedia?>(null)
    private var queuedComposerSuccessor: Pair<MessageId, PendingComposerMedia>? = null

    private fun currentComposerSuccessor(): ComposerSuccessorDraft? {
        if (inlineMessageEditor != null) return null
        val owner = composerMediaOwner()
        return pendingComposerMedia?.takeIf { it.editor == owner }?.successor
            ?: queuedComposerSuccessor?.second?.takeIf { it.editor == owner }?.successor
            ?: pendingTextSend?.takeIf { it.editorOwner == owner }?.ticket?.pauseControl?.draft
    }

    private fun finishComposerSuccessor(successor: ComposerSuccessorDraft?, accepted: Conversation? = null,
        source: ConversationId? = selected?.id) {
        val next = successor?.text
        if (next != null || accepted != null) {
            // The successor is already on disk. For provisional chats move it only if both
            // draft slots still match; otherwise leave it in its original durable slot.
            if (next != null && next.isNotEmpty() && source == null && accepted != null) {
                if (!runCatching { controller.database.moveComposerSuccessor(accepted.id, next) }.getOrDefault(false)) {
                    draft = accepted.draft
                    selectionStart = 0; selectionEnd = 0
                    return
                }
            }
            draft = next.orEmpty()
            if (next == null) { selectionStart = 0; selectionEnd = 0 }
            else { selectionStart = selectionStart.coerceIn(0, next.length); selectionEnd = selectionEnd.coerceIn(0, next.length) }
        }
    }

    private val acceptedMediaPreviews = linkedMapOf<String, Pair<ConversationId, ChatSubmissionPreview>>()
    private var acceptedTextPreview: Pair<ConversationId, app.daiyu.android.ui.screens.chat.conversation.ChatSubmissionPreview>? = null
    private var userMessageEntrance: UserMessageEntrance? = null
    private var userEntranceVideoRequest: VideoDraftRequest? = null
    private val queuedSupplementEntrances = mutableSetOf<String>()
    private val queuedSupplementThumbnails = linkedMapOf<String, ImageChatHost.QueuedThumbnails>()
    private class TerminalEditor(val conversation: Conversation?, val draft: TerminalDraftSnapshot) {
        var command by mutableStateOf("")
        var linux by mutableStateOf<app.daiyu.android.terminal.LinuxGenerationRef?>(null)
        var preparing by mutableStateOf(false)
        var choosing by mutableStateOf(false)
        var confirmed by mutableStateOf(false)
        var preparation by mutableStateOf<ControllerTerminalPreparation?>(null)
        var jobMode by mutableStateOf<String?>(null) // null is existing PTY; never silently reroute it.
        var jobPreparation by mutableStateOf<ControllerTerminalJobPreparation?>(null)
    }
    private var terminalEditor by mutableStateOf<TerminalEditor?>(null)
    private class TaskLocationVisit(val owner: Any, val surface: ControllerTaskSurface,
        val current: () -> Boolean, val proceed: () -> Unit, val cancel: () -> Unit) {
        // These closures retain the exact leaf question identity, not a lookup of the latest one.
        var questionUi by mutableStateOf<(@Composable () -> Unit)?>(null)
        var cancelQuestion: (() -> Unit)? = null
    }
    private var taskLocationVisit by mutableStateOf<TaskLocationVisit?>(null)
    private var guiEditor by mutableStateOf<ControllerGuiEntry?>(null)
    private var mcpApproval by mutableStateOf<ControllerMcpPreparation?>(null)
    private var mcpPreparing by mutableStateOf(false)
    private var mcpRequest: Any? = null
    // One-way visit identity: returning to chat/resuming never restores an old input or preview.
    private var mcpVisit: Any? = null
    private var mcpInput: InputPrompt? = null
    private var browserApproval by mutableStateOf<ControllerBrowserPreparation?>(null)
    private var browserPreparing by mutableStateOf(false)
    private var browserRequest: Any? = null
    private var generationApproval by mutableStateOf<ChatController.GenerationEntry?>(null)
    private var generationForm by mutableStateOf(app.daiyu.android.ui.GenerationApprovalForm())
    private var generationFormRevision by mutableStateOf(0L)
    private var generationRequest: Any? = null
    private var generationVisit: Any? = null
    private var generationKind: app.daiyu.android.model.generation.GenerationKind? = null
    private var generationInputPending by mutableStateOf(false)
    private val generationInputsDelegate = lazy {
        // A blocked provider must not retain this Activity across recreation.
        val resolver = applicationContext.contentResolver
        GenerationInputHost(current = ::generationInputIdentity,
            read = { source, request ->
                val cancellation = android.os.CancellationSignal()
                request.onCancel { cancellation.cancel() }
                try {
                    GenerationInputImport.read(source, open = {
                        val uri = Uri.parse(source)
                        check(uri.scheme == "content")
                        cancellation.throwIfCanceled()
                        val descriptor = resolver.openAssetFileDescriptor(uri, "r", cancellation)
                            ?: error("generation_input_unavailable")
                        val stream = try { descriptor.createInputStream() }
                        catch (failure: Exception) { descriptor.close(); throw failure }
                        // Registration also closes a stream returned AFTER logical cancellation.
                        request.onCancel { stream.close() }
                        stream
                    }, inspector = app.daiyu.android.media.AndroidImageInspector(),
                        protocol = request.protocol, target = request.target, reference = request.reference,
                        cancelled = { request.cancelled.get() || Thread.currentThread().isInterrupted })
                } finally { request.clearCancellation() }
            }, dispatch = { action -> runOnUiThread { action() } },
            changed = { generationInputPending = it }, finished = { request, result ->
                if (generationInputIdentity() == request.identity && generationResumed()) {
                    result.fold(onSuccess = { input ->
                        val replacedMask = request.target == GenerationInputTarget.REFERENCE && generationForm.mask != null
                        generationForm = if (request.target == GenerationInputTarget.REFERENCE)
                            generationForm.copy(references = listOf(input), mask = null)
                        else generationForm.copy(mask = input)
                        generationFormRevision++
                        if (replacedMask) toast("原图已更新，请重新选择同尺寸 mask")
                    }, onFailure = { toast("原图或 mask 无效、过大或不可读取") })
                }
            })
    }
    private val generationInputs get() = generationInputsDelegate.value
    private val generationInputPicker = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (generationInputsDelegate.isInitialized()) {
            generationInputs.deliver(uri?.toString())
            if (generationResumed()) generationInputs.resume()
        }
    }

    private fun generationResumed() = activityUsable() &&
        lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)

    private fun generationInputIdentity(): GenerationInputIdentity? {
        val entry = generationApproval ?: return null
        val visit = generationVisit ?: return null
        val profile = generationForm.profileId ?: return null
        if (entry.submitted || entry.abandoned || controller.currentGenerationEntry() !== entry ||
            retainedPage != "chat" || sidebarVisible || !selectionReady ||
            selected?.id != entry.conversation?.id || editorGeneration != entry.editorGeneration ||
            draftRevision != entry.initialEditor.revision || draft != entry.initialEditor.text ||
            imageHost.hasAttachments || videoHost.state.items.isNotEmpty() || pendingTextSend != null) return null
        return GenerationInputIdentity(entry, visit, selected?.id?.value, editorGeneration,
            draftRevision, draft, generationFormRevision, profile,
            GenerationFormInputs.ids(generationForm.references, generationForm.mask))
    }

    private fun pickGenerationInput(target: GenerationInputTarget) {
        if (!generationResumed() || generationInputPending) return
        val identity = generationInputIdentity() ?: return toast("请先选择本次生成专用配置")
        val entry = generationApproval ?: return
        val protocol = entry.settings.profiles.singleOrNull { it.id == identity.profileId }?.protocol ?: return
        generationInputs.resume()
        // Opening/cancelling a selection also invalidates any retained old preview callback.
        generationFormRevision++
        val frozen = generationInputIdentity() ?: return
        val request = generationInputs.begin(frozen, protocol, target, generationForm.references.singleOrNull())
            ?: return toast("协议不支持此输入，或文件选择尚未结束")
        try { generationInputPicker.launch(if (protocol == app.daiyu.android.model.generation.GenerationProtocol.OPENAI_IMAGE_EDIT_MULTIPART) "image/png" else "image/*") }
        catch (_: Exception) { generationInputs.launchFailed(request); toast("无法打开图片选择器；表单保留") }
    }

    private fun generationFormEditor() = GenerationEditorSnapshot(generationFormRevision, draft,
        GenerationFormInputs.ids(generationForm.references, generationForm.mask))
    private var generationOutputs by mutableStateOf<List<ChatController.GenerationAssetDisplay>?>(null)
    private var historicalGenerationOutputs by mutableStateOf<List<ChatController.HistoricalGenerationAssetDisplay>?>(null)
    private var pendingHistoricalOriginal: app.daiyu.android.backup.HistoricalGenerationOutput? = null
    private var staticGenerationOutputs by mutableStateOf<List<ChatController.StaticGenerationAssetDisplay>?>(null)
    private var staticGenerationVisit: java.util.concurrent.atomic.AtomicBoolean? = null
    private data class StaticSaveSelection(val requestCode: Int,
        val output: app.daiyu.android.storage.StaticGenerationOutput,
        val active: java.util.concurrent.atomic.AtomicBoolean, var pickerHopPending: Boolean = true)
    private var pendingStaticOriginal: StaticSaveSelection? = null
    private var unknownBranchOutcome by mutableStateOf<MessageActionResult.Unknown?>(null)
    private var childStopChoice by mutableStateOf<ChatController.ChildStopChoice?>(null)
    private fun refreshUnknownBranchOutcome() {
        if (activityUsable() && voiceForeground) unknownBranchOutcome = controller.pendingBranchOutcome()
    }
    private fun dismissUnknownBranchOutcome(receipt: MessageActionResult.Unknown) {
        if (!activityUsable() || !voiceForeground || unknownBranchOutcome !== receipt) return
        controller.dismissBranchOutcome(receipt)
        refreshUnknownBranchOutcome()
    }
    // Memory-only, one-way capability for a chat/editor visit. Workers only read its
    // atomic cancellation flag, never route/sidebar/Compose state that can undergo ABA.
    private class BrowserDownloadVisit(val conversation: ConversationId, val generation: Long) {
        val active = AtomicBoolean(true)
    }
    private var browserDownloadVisit: BrowserDownloadVisit? = null
    private data class BrowserDownloadListing(val visit: BrowserDownloadVisit,
        val references: List<app.daiyu.android.browser.download.BrowserCompletedDownload>)
    private var browserDownloadOutputs by mutableStateOf<BrowserDownloadListing?>(null)
    private data class BrowserSaveSelection(val requestCode: Int, val visit: BrowserDownloadVisit,
        val reference: app.daiyu.android.browser.download.BrowserCompletedDownload)
    private var pendingBrowserDownload: BrowserSaveSelection? = null
    private var nextBrowserSaveRequestCode = 14000
    private var generationMediaVisit: AtomicBoolean? = null
    private var generationMediaDialog: android.app.Dialog? = null
    private data class GenerationMediaSave(val requestCode: Int,
        val binding: app.daiyu.android.storage.GenerationAttemptBinding, val assetKey: String,
        val active: AtomicBoolean, var pickerHopPending: Boolean = true)
    private var pendingGenerationMediaOriginal: GenerationMediaSave? = null

    private fun cancelGenerationMedia() {
        generationMediaVisit?.set(false); generationMediaVisit = null
        generationMediaDialog?.dismiss(); generationMediaDialog = null
        pendingGenerationMediaOriginal?.let { if (pendingBackupRequest == it.requestCode) pendingBackupRequest = null }
        pendingGenerationMediaOriginal = null
    }

    @Suppress("DEPRECATION") private fun generationMediaAction(step: WorkStepUi, request: ToolCardActionRequest) {
        val owner = step.owner ?: return
        val browser = step.toolName in setOf("browser_read", "browser_write") && step.hasBrowserScreenshot
        val assetKey = if (browser && request.assetKey == null)
            app.daiyu.android.media.BrowserScreenshotStore.MEDIA_KEY else request.assetKey ?: return toast("未找到原件")
        if (browser) {
            if (assetKey != app.daiyu.android.media.BrowserScreenshotStore.MEDIA_KEY ||
                request.action !in setOf(ToolCardAction.OPEN_IMAGE, ToolCardAction.SAVE_MEDIA)) return toast("未找到原件")
        } else if (step.toolName !in setOf("generate_images", "generate_videos") || GenerationMediaKey.parse(assetKey) == null)
            return toast("未找到原件")
        cancelGenerationMedia()
        val active = AtomicBoolean(true).also { generationMediaVisit = it }
        val editor = editorGeneration
        val visit = contextManagementEntryEpoch
        val binding = app.daiyu.android.storage.GenerationAttemptBinding(owner.conversationId, owner.messageId,
            owner.runId, step.toolCallId, step.toolName)
        fun current() = active.get() && generationMediaVisit === active && activityUsable() && voiceForeground &&
            retainedPage == "chat" && !sidebarVisible && selected?.id?.value == owner.conversationId &&
            editorGeneration == editor && contextManagementEntryEpoch == visit && resolveToolCardAction(chatState.turns, request) != null
        val accepted = controller.loadGenerationMediaOriginal(binding, assetKey, active) { original ->
            if (!current()) { original?.close(); return@loadGenerationMediaOriginal }
            if (original == null) { cancelGenerationMedia(); toast("原件读取失败"); return@loadGenerationMediaOriginal }
            val metadata = original.metadata
            when (request.action) {
                ToolCardAction.SAVE_MEDIA -> {
                    original.close()
                    backupGuard {
                        check(pendingBackupRequest == null) { "文件选择尚未返回" }
                        val extension = when (metadata.mimeType) {
                            "image/png" -> "png"; "image/jpeg" -> "jpg"; "image/webp" -> "webp"
                            "video/mp4" -> "mp4"; "video/webm" -> "webm"; else -> error("不支持的原件类型")
                        }
                        val selection = GenerationMediaSave(allocateOriginalSaveRequestCode(), binding, assetKey, active)
                        pendingGenerationMediaOriginal = selection; pendingBackupRequest = selection.requestCode
                        try { startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                            addCategory(Intent.CATEGORY_OPENABLE); type = metadata.mimeType
                            putExtra(Intent.EXTRA_TITLE, "daiyu-original.$extension")
                        }, selection.requestCode) } catch (failure: Exception) { cancelGenerationMedia(); throw failure }
                    }
                }
                ToolCardAction.OPEN_IMAGE -> {
                    if (metadata.kind != app.daiyu.android.model.generation.GenerationKind.IMAGE) {
                        original.close(); cancelGenerationMedia(); toast("原件不是图片")
                    } else lifecycleScope.launch {
                        val bitmap = try { withContext(Dispatchers.IO) {
                            original.use {
                                it.requireActive()
                                android.graphics.BitmapFactory.decodeStream(it.stream, null,
                                    android.graphics.BitmapFactory.Options().apply {
                                        var sample = 1
                                        while (metadata.width.toLong() * metadata.height / sample / sample > 8_000_000) sample *= 2
                                        inSampleSize = sample
                                    })
                            }
                        } } catch (cancelled: kotlinx.coroutines.CancellationException) { original.close(); throw cancelled }
                        catch (_: Exception) { null }
                        if (!current()) { bitmap?.recycle(); return@launch }
                        if (bitmap == null) { cancelGenerationMedia(); toast("图片读取失败") }
                        else try {
                            generationMediaDialog = app.daiyu.android.ui.GenerationMediaDialog.image(this@MainActivity, bitmap) {
                                active.set(false)
                            }.also { it.show() }
                        } catch (_: Exception) { bitmap.recycle(); cancelGenerationMedia(); toast("图片打开失败") }
                    }.invokeOnCompletion { original.close() }
                }
                ToolCardAction.PLAY_VIDEO -> {
                    if (metadata.kind != app.daiyu.android.model.generation.GenerationKind.VIDEO) {
                        original.close(); cancelGenerationMedia(); toast("原件不是视频")
                    } else try {
                        generationMediaDialog = app.daiyu.android.ui.GenerationMediaDialog.video(this, original, audioGate, VoiceOwner(owner.conversationId, owner.runId)) {
                            active.set(false)
                        }.also { it.show() }
                    } catch (_: Exception) { original.close(); cancelGenerationMedia(); toast("视频播放失败") }
                }
                else -> original.close()
            }
        }
        if (!accepted) { cancelGenerationMedia(); toast("原件暂不可读") }
    }

    private var generationOutputsRequest: Any? = null
    private var generationOutputsOwner: Pair<ConversationId, Long>? = null
    private fun generationOutputsPresented() = activityUsable() && retainedPage == "chat" && !sidebarVisible &&
        generationOutputsOwner != null && generationOutputsOwner == selected?.id?.let { it to editorGeneration }
    private var generationReceiptNotice by mutableStateOf<ChatController.GenerationReceiptNotice?>(null)
    private val supplementDraft get() = controller.supplementDraft
    private var restoredSupplementEditor: SupplementEditor? = null
    private var supplementMountEditor: SupplementEditor? = null
    private val selections get() = controller.selections
    // Main-thread publications replace the list; they never edit a published row in place.
    // A disjoint terminal prefix is owned here, not in the physical list passed to
    // IO. A reload, different slot or new visit cannot inherit it by business id.
    private class ShownWindow private constructor(val rows: List<Pair<Long, Message>>, val owners: ChatPhysicalOwners,
        private val fixed: StreamingRunInputs?) {
        constructor(rows: List<Pair<Long, Message>>) : this(rows, ChatPhysicalOwners(rows), null)
        val messages: List<Message> = if (rows is StreamingMessageRows) rows.messages else rows.map { it.second }
        val timelinePrefix get() = fixed?.timeline
        // Extract each current block exactly once. The read key always sees every
        // owner; a proven local map can use the identical suffix objects on their own.
        val runSources by lazy(LazyThreadSafetyMode.NONE) {
            val current = if (fixed == null) messages else messages.subList(fixed.timeline.physicalSize, messages.size)
            app.daiyu.android.ui.RetainedToolOutcomes.sources(current)
        }
        val receiptSources by lazy(LazyThreadSafetyMode.NONE) {
            fixed?.withEarlierSources(runSources) ?: runSources
        }
        fun questionRows(history: List<Message>) = fixed?.questionRows(history) ?: history
        val token = Any() // A composition key must not keep a retired physical window alive.
        var mappedRun: MappedRun? = null

        fun replace(active: Message): ShownWindow? {
            val next = StreamingMessageRows.replace(rows, active) ?: return null
            if (rows === next) return this
            val prefix = if (next.sharesSlot(rows)) fixed else
                TimelinePrefix.from(next.messages, active)?.let(::StreamingRunInputs)
            // Retire the publication proof even for a structurally equal new message.
            return ShownWindow(next, owners, prefix)
        }
    }

    private class StreamOverlay(val previous: MappedRun, val target: Any)
    private var chatPublishSerial = 0L
    private var shownEarlierSupplements: Set<String> = emptySet()
    private var shownWindow: ShownWindow? = null
    private var shown: List<Pair<Long, Message>> = emptyList()
        set(value) {
            shownWindow = null
            field = value
        }
    private fun currentShownWindow(): ShownWindow = shownWindow?.takeIf { it.rows === shown }
        ?: ShownWindow(shown).also { shownWindow = it }

    // The loaded window can be all history, or already carry this exact live instance.
    // Copy once on the first replacement only. An equal but newer snapshot still wins.
    private fun overlayLiveRows(rows: List<Pair<Long, Message>>, active: Message?): MutableList<Pair<Long, Message>>? {
        if (active == null) return null
        var changed: MutableList<Pair<Long, Message>>? = null
        rows.forEachIndexed { index, (sequence, message) ->
            if (message !== active && message.conversationId == active.conversationId &&
                message.id == active.id && message.runId == active.runId) {
                val result = changed ?: rows.toMutableList().also { changed = it }
                result[index] = sequence to active
            }
        }
        return changed
    }
    private var displayWindow by mutableStateOf<app.daiyu.android.storage.MessageDisplayWindow?>(null)
    private data class ReplyIdentityKey(val owners: Set<ChatPhysicalOwners.Reply>, val dataRevision: Long)
    private var replyIdentityKey: ReplyIdentityKey? = null
    private var replyIdentityRequest: ReplyIdentityKey? = null
    private var replyIdentityJob: Job? = null
    private var replyIdentities = emptyMap<String, app.daiyu.android.assistants.AssistantReplyIdentity>()
    private fun refreshReplyIdentities() {
        val owners = currentShownWindow().owners
        val key = ReplyIdentityKey(owners.replies, controller.dataRevision)
        if (replyIdentityRequest != null && replyIdentityRequest != key) {
            replyIdentityJob?.cancel()
            replyIdentityRequest = null
        }
        if (key == replyIdentityKey || key == replyIdentityRequest) return
        replyIdentityRequest = key
        // Preserve physical order and last non-null wins, even for repeated ids.
        // The SQL reader needs only the three scalar ids, never an assistant body.
        val requested = owners.orderedReplies
        replyIdentityJob = lifecycleScope.launch {
            val result: Map<String, app.daiyu.android.assistants.AssistantReplyIdentity> = try {
                withContext(Dispatchers.IO) {
                    buildMap {
                        for (owner in requested) {
                            controller.database.replyIdentity(owner.conversation, owner.run, owner.message)?.let {
                                put(owner.message.value, it)
                            }
                        }
                    }
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (_: Exception) { emptyMap() }
            if (replyIdentityRequest === key) {
                replyIdentityKey = key
                replyIdentityRequest = null
                // Retain mounted identities for pending writes, then prefer this read's result.
                val previous = replyIdentities
                replyIdentities = buildMap {
                    for (owner in key.owners) previous[owner.message.value]?.let { put(owner.message.value, it) }
                    putAll(result)
                }
                publishChat()
            }
        }
    }
    private data class QuestionRowUi(val message: Message, val retryCleanup: Boolean)
    private var questionRows by mutableStateOf<Map<String, QuestionRowUi>>(emptyMap())
    private var questionCards by mutableStateOf<Map<Pair<WorkStepOwnerUi, ToolInvocation>, ChatController.QuestionProjection>>(emptyMap())
    private var titleRevision = -1L
    private var modelDeletionRevision = -1L
    private var dataRevision = -1L
    private var scrollSerial = 0L
    private var historyRequestSerial = 0L
    private var controlOwner: Message? = null
    private var controlTouchOwner: Message? = null
    private var controlTouchActive = false
    private var controlTouchGeneration = 0L
    // One invalidation, not a queue of Messages. Never retain the covered run graph.
    private class DeferredStream(val owner: ConversationId, val editor: Long, val version: Long)
    private var deferredStream: DeferredStream? = null
    private var playbackRevision by mutableStateOf(0L)
    private var readingStream: HistoryMotionStream? = null
    // A stop, tool, selection or other full publication supersedes the deferred
    // delta. A cancelled effect must not flush a newer gesture or another editor.
    private fun bindReadingStream(source: HistoryMotionStream, active: Boolean) {
        if (active) {
            if (source.conversation == selected?.id?.value && source.editor == editorGeneration)
                readingStream = source
            return
        }
        if (readingStream !== source) return
        readingStream = null
        val batch = deferredStream ?: return
        if (batch.owner.value != source.conversation || batch.editor != source.editor) return
        window.decorView.post {
            // A returning page already owns a catch-up at transition idle.
            if (chatReturnRefresh != null || readingStream != null || deferredStream !== batch) return@post
            if (activityUsable() && voiceForeground && retainedPage == "chat" && streamPending() && selectionReady) {
                app.daiyu.android.diagnostics.ScrollTextTiming.replay?.noteMotion(HistoryMotionEvent.FLUSH)
                refresh(batch)
            }
        }
    }
    private fun offerReadingStream(owner: ConversationId): Boolean {
        val stream = readingStream ?: return false
        app.daiyu.android.diagnostics.ScrollTextTiming.replay?.noteMotion(HistoryMotionEvent.OFFER)
        if (retainedPage != "chat" || sidebarVisible || !selectionReady || !voiceForeground ||
            chatReturnRefresh != null || pendingTextSend != null || continuingVoiceCall() ||
            controller.dataBusy || !controller.ready || inlineMessageEditor != null ||
            chatState.submissionPreview != null || chatState.conversationKey != owner.value) return false
        val before = controlOwner ?: return false
        val next = controller.activeFor(owner) ?: return false
        if (!controller.isRunUnfenced(next) || controller.runState(next)?.pauseRequested == true) return false
        return stream.offer(owner.value, editorGeneration, chatState.turns.lastOrNull(), before, next)
    }
    private fun chatBodyVisibleOn(route: String) = when (route) {
        "balance-settings", "pet-settings", "pet-model-settings", "vision-settings", "manage",
        "conversation-search", "message-search", "usage", "permission-check",
        "shizuku-settings", "terminal", "linux-settings", "chat-workspace", "generation-settings",
        "title-model-settings", "compression-settings", "reconnect-settings", "mcp-settings",
        "browser-settings", "gui-settings", "skills", "voice-settings", "session-gateway",
        "platform-settings", "settings", "offline-speech", "haptics", "providers", "models",
        "backup", "appearance", "subagents" -> false
        else -> true
    }
    private fun streamPending(): Boolean = deferredStream?.let {
        it.owner == selected?.id && it.editor == editorGeneration
    } == true
    private fun streamChanged(batch: Map<ConversationId, Long>) {
        ReplayFrameProbe.timed(ReplayFrameProbe.Area.STREAM) { applyStreamBatch(batch) }
    }
    private fun applyStreamBatch(batch: Map<ConversationId, Long>) {
        val owner = selected?.id ?: return
        val revision = batch[owner] ?: return
        playbackRevision++
        if (!activityUsable()) return
        val route = if (retainedPage == "assistant-edit") assistantEditReturnPage else retainedPage
        // Keep the live drawer, sheets, accessibility and active voice surfaces current.
        if ((!voiceForeground || !chatBodyVisibleOn(route) || chatReturnRefresh != null) &&
            !continuingVoiceCall() && pendingTextSend == null && selectionReady) {
            if (!streamPending() || revision > (deferredStream?.version ?: -1L))
                deferredStream = DeferredStream(owner, editorGeneration, revision)
            return
        }
        if (offerReadingStream(owner)) {
            app.daiyu.android.diagnostics.ScrollTextTiming.replay?.noteMotion(HistoryMotionEvent.HELD)
            if (!streamPending() || revision > (deferredStream?.version ?: -1L))
                deferredStream = DeferredStream(owner, editorGeneration, revision)
            return
        }
        refresh(DeferredStream(owner, editorGeneration, revision))
    }
    private val listener: () -> Unit = { refresh() }
    @Volatile private var activityCallbacksAllowed = false
    private var refreshRateWindowResumed = false
    private var refreshRateRequestRelinquished = false
    private var previousPreferredRefreshRate: Float? = null
    private var requestedPreferredRefreshRate: Float? = null
    private val refreshRateRequest = Runnable { applyPreferredRefreshRate() }

    // Prompts are one-shot capabilities, not saved state. A replaced/dismissed prompt cannot commit.
    private sealed interface Prompt { val backup: Boolean }
    private class InputPrompt(val title: String, val initial: String, val hint: String,
        val confirm: String, val action: (String) -> Unit, override val backup: Boolean = false,
        val nameStyle: Boolean = false) : Prompt
    private class FolderPrompt(val folders: List<app.daiyu.android.ui.model.ConversationFolderUi>,
        val initialFolderId: String?, val action: (String?) -> Unit, override val backup: Boolean = false) : Prompt
    private class ChoicePrompt(val title: String, val options: List<String>, val action: (Int) -> Unit,
        override val backup: Boolean = false) : Prompt
    private class ConfirmPrompt(val title: String, val message: String, val confirm: String,
        val destructive: Boolean = false, val action: () -> Unit, override val backup: Boolean = false,
        val showCloseButton: Boolean = true, val secondaryCancel: Boolean = false,
        val deletionAppearance: Boolean = false, val regenerationAppearance: Boolean = false,
        val messageDeletion: Boolean = false) : Prompt
    private var prompt by mutableStateOf<Prompt?>(null)
    private var lastOpenedBackupUri: String? = null
    // One validated, bounded URI only: never an Intent/ClipData, descriptor, saved state or grant.
    // Recovery completion may offer the normal manual choice, but must not read/import a file.
    private class DeferredOpenedBackup(val uri: Uri, val waitingPrompt: Prompt)
    private var deferredOpenedBackup: DeferredOpenedBackup? = null
    private var pendingBackupRequest: Int? = null
    private var backupExportPageOwner by mutableStateOf<Any>(Any())
    private var pendingBackupExportOwner: Any? = null
    private var pendingBackupIncludeLinux = false
    private var backupExportPickerHopPending = false
    private fun backupExportPageCurrent(owner: Any?) = owner != null && backupExportPageOwner === owner &&
        activityUsable() && retainedPage == "backup"
    private fun revokeBackupExportPage() {
        backupExportPageOwner = Any()
        pendingBackupExportOwner = null
        pendingBackupIncludeLinux = false
        backupExportPickerHopPending = false
        // Keep the outstanding request slot until its result is consumed.
    }
    private var exportPickerPending by mutableStateOf(false)
    private var conversationExport = ConversationExportSelection()
    // Frozen entry context. Readers run on IO and must not inspect mutable Compose/host state.
    private class SearchPage(
        val route: String, val returnPage: String, val conversationId: String?,
        val active: Message?, val folderId: String?,
    )
    private var searchPage by mutableStateOf<SearchPage?>(null)
    private class HistoryHitLanding(val page: SearchPage, val serial: Long) {
        var drawPosted = false
        var drawTraced = false
    }
    private var historyHitLanding by mutableStateOf<HistoryHitLanding?>(null)
    private var historySearchEpoch by mutableLongStateOf(0L)
    private var configurationRestorePreview by mutableStateOf<ChatController.ConfigurationRestorePreview?>(null)
    private var restorePreviewText by mutableStateOf("")
    private var backupImportVisit: Any? = null
    private var backupImportPickerHopPending = false
    private data class BackupImportResult(val visit: Any, val uri: Uri, val outcome: ChatController.BackupImportOutcome)
    private var pendingBackupImportResult: BackupImportResult? = null
    private var backupBusy by mutableStateOf(false)
    private var backupStatus by mutableStateOf<String?>(null)
    private var editingSettings: EditingSettings? = null
    private var modelDraft by mutableStateOf<ModelSettingsDraftUi?>(null)
    private var modelError by mutableStateOf<String?>(null)
    private var editingCatalogIdentity by mutableStateOf<String?>(null)
    private var modelEditingOwner by mutableStateOf<Any?>(null)
    private var modelSaveOwner: ModelSettingsSaveOwner? = null
    private var gatewayOwner by mutableStateOf<ModelSettingsSaveOwner?>(null)
    private var gatewayProviderEditor: ProviderEditorSlot? = null
    private var gatewayEditing: EditingSettings? = null
    private var gatewayDraft by mutableStateOf<app.daiyu.android.model.sessiongateway.SessionGatewayRule?>(null)
    private var gatewayError by mutableStateOf<String?>(null)
    private var gatewayReplacementAuthorized by mutableStateOf(false)
    private var gatewayReloadPending by mutableStateOf(false)
    private var chatModelPicker by mutableStateOf<ChatModelPickerState?>(null)
    private val chatModelPickerVisible by derivedStateOf(structuralEqualityPolicy()) { chatModelPicker != null }
    private var chatModelProviderEditor: ProviderEditorSlot? = null
    private var chatModelSettings: ModelSettings? = null
    private data class ChatModelProviderChoice(val editor: ProviderEditorSlot, val settings: ModelSettings?,
        val catalog: app.daiyu.android.model.catalog.SavedModelCatalogSnapshot<CatalogModelParameters>?)
    private data class ChatModelCatalogLoad(val activeEditor: ProviderEditorSlot?,
        val choices: Map<String, ChatModelProviderChoice>, val groups: List<ChatModelProviderUi>)
    private var chatModelProviderChoices: Map<String, ChatModelProviderChoice> = emptyMap()
    private var chatModelSession: LocalCatalogChatModelPickerSession? = null
    private var chatModelSelectionFailed = false
    private var chatModelCancelled = AtomicBoolean(false)
    private var chatModelOwner: Any? = null
    private fun allowTaskConfigurationChange(): Boolean {
        if (!controller.taskConfigurationBusy()) return true
        toast("任务占用中")
        return false
    }
    private fun allowTaskConfigurationChange(conversation: ConversationId?): Boolean {
        if (!controller.taskConfigurationBusy(conversation)) return true
        toast("任务占用中")
        return false
    }
    private fun allowAssistantSelection(owner: AssistantSelectionOwner): Boolean =
        if (owner.global) allowTaskConfigurationChange(null)
        else allowTaskConfigurationChange(ConversationId(checkNotNull(owner.conversationId)))
    private var assistantPicker by mutableStateOf(false)
    private var assistantSelectionOwner by mutableStateOf<AssistantSelectionOwner?>(null)
    // Only the isolated instrumentation build can arm a visit. Never select or mutate a binding.
    internal var replayPickerProbe: app.daiyu.android.ui.components.PickerPaintProbe? = null
    internal fun replayOpenPicker(assistant: Boolean) {
        check(BuildConfig.APPLICATION_ID.endsWith(".synthetic") && replayPickerProbe != null)
        check(replayPickerAvailable())
        if (assistant) openAssistantPicker() else guard { openChatModels() }
        check(if (assistant) assistantPicker && assistantSelectionOwner?.conversationId == selected?.id?.value
              else chatModelPicker != null && chatModelConversation == selected?.id)
    }
    // A boolean only, for attribution after a failed synthetic gesture. No path or editor state.
    internal fun replayWorkspacePresented() = BuildConfig.APPLICATION_ID.endsWith(".synthetic") &&
        workspaceVisit?.let { workspacePresented(it) } == true
    internal fun replayPickerAvailable() = activityUsable() && hasWindowFocus() && retainedPage == "chat" &&
        composerPageAvailable() && selected != null && !controller.dataBusy && replayPickersClosed()
    internal fun replayPickerContentReady(assistant: Boolean) = if (assistant) {
        assistantSelectionOwner?.let { !it.global && assistantOwnerMatches(it) } == true
    } else chatModelVisitCurrent(selected?.id) && chatModelSession != null && chatModelPicker?.loading == false
    internal fun replayPickersClosed() = !assistantPicker && assistantSelectionOwner == null &&
        chatModelPicker == null && chatModelOwner == null

    private fun openAssistantPicker(global: Boolean = false) {
        guard {
            if(!controller.ready) return@guard
            val owner=selected?.id
            assistantSelectionOwner=AssistantSelectionOwner(owner?.value,editorGeneration,
                if(global || owner==null) assistantStore.selectedId.value else controller.database.assistantId(owner), global || owner==null)
            app.daiyu.android.diagnostics.WindowFramePerformance.forContext(this)?.requestPopup(
                app.daiyu.android.diagnostics.PopupPerformanceCapture.Type.ASSISTANT_PICKER)
            assistantPicker=true
        }
    }
    private fun selectCurrentConversationAssistant(id: String, conversation: ConversationId?, generation: Long) {
        if (!activityUsable() || selected?.id != conversation || editorGeneration != generation) return
        if (!allowTaskConfigurationChange(conversation)) return
        val current = selected
        if (current == null) assistantStore.select(id)
        else {
            val expected = controller.database.assistantId(current.id)
            check(controller.bindConversationAssistant(current.id, expected, id)) { "助手绑定已变化；请重新打开选择器" }
            selected = current.copy(assistantId = id)
        }
        refresh()
    }
    private fun assistantOwnerMatches(owner: AssistantSelectionOwner): Boolean = activityUsable() &&
        owner.accepts(assistantSelectionOwner,selected?.id?.value,editorGeneration,assistantPicker)
    private var assistantEditingId by mutableStateOf<String?>(null)
    private var assistantEditReturnPage = "chat"
    private var assistantEditReturnToSidebar = false
    private fun closeAssistantEditor() {
        assistantEditingId = null
        retainedPage = assistantEditReturnPage
        if (assistantEditReturnToSidebar) openSidebar()
        assistantEditReturnToSidebar = false
    }
    private fun dismissAssistantFlow() {
        val returnPage = if (retainedPage == "assistant-edit") assistantEditReturnPage else retainedPage
        assistantEditingId = null
        assistantPicker = false
        assistantSelectionOwner = null
        assistantEditReturnPage = "chat"
        assistantEditReturnToSidebar = false
        if (returnPage == "chat") returnToChat() else {
            dismissSidebar()
            retainedPage = returnPage
        }
    }
    private var assistantAvatarRevision by mutableStateOf(0L)
    private var collaborationOwner by mutableStateOf<String?>(null)
    private var collaborationVisible by mutableStateOf(false)
    private data class WorkspaceVisit(val token: Any, val conversation: ConversationId?, val generation: Long,
        val editor: app.daiyu.android.workspace.ConversationWorkspaceEditor,
        val source: String, val path: String, val busy: Boolean = false, val error: String? = null,
        val choosing: Boolean = false, val listing: Boolean = false,
        val selectionMode: Boolean = false, val selectedWorkspaces: Set<Int> = emptySet(),
        val editingWorkspaceIndex: Int? = null, val creatingFolder: Boolean = false,
        val directory: app.daiyu.android.workspace.ConversationWorkspaceDirectory? = null,
        val managingEntry: app.daiyu.android.workspace.PrivateWorkspaceFiles.Entry? = null,
        val writeCancellation: java.util.concurrent.atomic.AtomicBoolean = java.util.concurrent.atomic.AtomicBoolean(false))
    private var ordinaryDialogLease by mutableStateOf<app.daiyu.android.ui.components.DialogActionLease?>(null)
    private fun dialogActionsCurrent(lease: app.daiyu.android.ui.components.DialogActionLease?) =
        lease != null && lease.isActive && ordinaryDialogLease === lease && voiceForeground && activityUsable()
    private fun suspendOrdinaryDialogActions() {
        ordinaryDialogLease?.revoke()
        ordinaryDialogLease = null
        chatModelCancelled.set(true)
    }
    private fun resumeOrdinaryDialogActions() {
        ordinaryDialogLease?.revoke()
        ordinaryDialogLease = app.daiyu.android.ui.components.DialogActionLease()
        revalidateWorkspacePresentation()
        chatModelOwner?.let { reloadChatModels(it, retainPresentation = true) }
        resumeOutputPresentations()
    }
    private var workspaceVisit by mutableStateOf<WorkspaceVisit?>(null)
    private var workspaceOpenToken: Any? = null
    private fun revokeWorkspaceVisit() { workspaceOpenToken = null; workspaceVisit?.writeCancellation?.set(true); workspaceVisit = null }
    private fun workspacePresented(visit: WorkspaceVisit) = activityUsable() &&
        retainedPage == "chat" && !sidebarVisible && selected?.id == visit.conversation &&
        workspaceVisit?.token === visit.token && editorGeneration == visit.generation
    private fun workspaceCurrent(visit: WorkspaceVisit) = workspacePresented(visit) && voiceForeground
    internal val deliveryActions = app.daiyu.android.delivery.DeliveryActions(this, { controller },
        current = { owner -> activityUsable() && selected?.id?.value == owner && retainedPage == "chat" && !sidebarVisible },
        openLocation = { location -> openLinuxSettings(filesOnly = true, initialDelivery = location) },
        openHtml = { document ->
            closeBrowserVisualVisit()
            retainedPage = "browser"
            deliveryHtmlVisit = document
        })

    private fun openConversationWorkspace() {
        if (!activityUsable() || !voiceForeground || retainedPage != "chat" || sidebarVisible ||
            workspaceOpenToken != null || workspaceVisit != null) return
        val owner = selected?.id
        val generation = editorGeneration
        val token = Any()
        workspaceOpenToken = token
        fun current() = workspaceOpenToken === token && activityUsable() &&
            retainedPage == "chat" && !sidebarVisible && selected?.id == owner && editorGeneration == generation
        lifecycleScope.launch {
            try {
                val editor = withContext(Dispatchers.IO) { controller.workspaceEditorOnWorker(owner) }
                if (current()) {
                    val visit = WorkspaceVisit(token, owner, generation, editor, editor.selectedSourceId, editor.path)
                    workspaceVisit = visit
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (_: Exception) { if (current()) toast("工作区信息读取失败") }
            finally { if (workspaceOpenToken === token) workspaceOpenToken = null }
        }
    }
    private fun revalidateWorkspacePresentation() {
        val visit = workspaceVisit ?: return
        if (!workspaceCurrent(visit) || visit.busy || visit.listing) return
        val loading = visit.copy(busy = true, managingEntry = null)
        workspaceVisit = loading
        lifecycleScope.launch {
            try {
                val (editor, directory) = withContext(Dispatchers.IO) {
                    val editor = controller.workspaceEditorOnWorker(visit.conversation)
                    editor to if (visit.choosing && editor.binding == visit.editor.binding)
                        controller.workspaceDirectoryOnWorker(visit.source, visit.path) else null
                }
                if (workspacePresented(loading) && workspaceVisit === loading) {
                    workspaceVisit = if (editor.binding == visit.editor.binding) visit.copy(editor = editor, managingEntry = null,
                        directory = directory ?: visit.directory)
                    else loading.copy(editor = editor, source = editor.selectedSourceId, path = editor.path,
                        busy = false, choosing = false, listing = false, directory = null,
                        selectionMode = false, selectedWorkspaces = emptySet(), editingWorkspaceIndex = null,
                        error = "工作区绑定已变化，请重新选择")
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (_: Exception) {
                if (workspacePresented(loading) && workspaceVisit === loading) workspaceVisit = visit.copy(
                    directory = visit.directory?.copy(selectable = false), error = "工作区暂不可用，请重新选择")
            }
        }
    }
    private fun browseConversationWorkspace(visit: WorkspaceVisit, source: String = visit.source, path: String = visit.path,
        editingIndex: Int? = visit.editingWorkspaceIndex) {
        if (!workspaceCurrent(visit) || workspaceVisit !== visit || visit.busy || visit.listing) return
        val loading = visit.copy(source = source, path = path, choosing = true, listing = true, error = null,
            editingWorkspaceIndex = editingIndex)
        workspaceVisit = loading
        lifecycleScope.launch {
            try {
                val directory = withContext(Dispatchers.IO) { controller.workspaceDirectoryOnWorker(source, path) }
                if (workspacePresented(loading) && workspaceVisit === loading) {
                    workspaceVisit = loading.copy(source = source, path = directory.path, directory = directory, listing = false)
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (_: Exception) {
                if (workspacePresented(loading) && workspaceVisit === loading) {
                    workspaceVisit = loading.copy(listing = false, directory = loading.directory?.copy(selectable = false),
                        error = "目录读取失败，请重新选择")
                }
            }
        }
    }
    private fun manageConversationWorkspaceEntry(visit: WorkspaceVisit, name: String) {
        if (!workspaceCurrent(visit) || workspaceVisit !== visit || !visit.choosing || visit.busy || visit.listing) return
        val entry = visit.directory?.entries?.singleOrNull { it.name == name } ?: return
        workspaceVisit = visit.copy(managingEntry = entry)
    }
    private fun modifyConversationWorkspaceEntry(visit: WorkspaceVisit, name: String?) {
        val entry = visit.managingEntry ?: return
        if (!workspaceCurrent(visit) || workspaceVisit !== visit || !visit.choosing || visit.busy || visit.listing) return
        val lease = ordinaryDialogLease ?: return
        val changing = visit.copy(busy = true, managingEntry = null, error = null)
        workspaceVisit = changing
        fun cancelled() = !lease.isActive || !workspaceCurrent(changing) || workspaceVisit !== changing
        lifecycleScope.launch {
            try {
                val directory = withContext(Dispatchers.IO) {
                    controller.modifyWorkspaceEntryOnWorker(visit.source, visit.path, entry, name, ::cancelled)
                    controller.workspaceDirectoryOnWorker(visit.source, visit.path)
                }
                if (workspacePresented(changing) && workspaceVisit === changing) workspaceVisit = changing.copy(busy = false, directory = directory)
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (_: ChatController.TerminalWorkspaceInUse) {
                if (workspacePresented(changing) && workspaceVisit === changing) workspaceVisit = changing.copy(
                    busy = false, error = "此目录或条目仍由后台终端任务使用，暂不能修改")
            }
            catch (_: Exception) {
                val refreshed = try { withContext(Dispatchers.IO) { controller.workspaceDirectoryOnWorker(visit.source, visit.path) } }
                catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                catch (_: Exception) { null }
                if (workspacePresented(changing) && workspaceVisit === changing) workspaceVisit = changing.copy(busy = false,
                    directory = refreshed ?: visit.directory?.copy(selectable = false),
                    error = if (name == null) "删除未完成；部分内容可能已移除，请检查列表" else "重命名失败；名称可能已存在或条目已变更")
            }
        }
    }
    private fun editConversationWorkspace(visit: WorkspaceVisit, index: Int) {
        if (visit.selectionMode || visit.choosing) return
        val binding = visit.editor.workspaces.bindings.getOrNull(index) ?: return
        val source = visit.editor.sources.firstOrNull { it.id == "private" } ?: return
        val path = (binding as? app.daiyu.android.workspace.ConversationWorkspaceBinding.Private)?.path ?: source.initialPath
        browseConversationWorkspace(visit, source.id, path, editingIndex = index)
    }
    private fun createWorkspaceFolder(visit: WorkspaceVisit, name: String,
        lease: app.daiyu.android.ui.components.DialogActionLease?) {
        if (!dialogActionsCurrent(lease) || !workspaceCurrent(visit) || workspaceVisit !== visit ||
            !visit.choosing || !visit.creatingFolder || visit.busy || visit.listing || visit.directory?.selectable != true) return
        val saving = visit.copy(creatingFolder = false, busy = true, error = null)
        workspaceVisit = saving
        lifecycleScope.launch {
            try {
                val directory = withContext(Dispatchers.IO) {
                    controller.createWorkspaceDirectoryOnWorker(visit.source, visit.directory.path, name) {
                        !lease!!.isActive || visit.writeCancellation.get()
                    }
                    controller.workspaceDirectoryOnWorker(visit.source, visit.directory.path)
                }
                if (workspacePresented(saving) && workspaceVisit === saving)
                    workspaceVisit = saving.copy(busy = false, directory = directory, path = directory.path)
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (failure: Exception) {
                if (workspacePresented(saving) && workspaceVisit === saving) workspaceVisit = saving.copy(busy = false,
                    error = when (failure.message) {
                        "workspace_directory_exists" -> "同名文件或文件夹已存在"
                        "workspace_invalid_directory_name" -> "文件夹名称无效"
                        else -> "新建文件夹未完成，请刷新检查目录"
                    })
            }
        }
    }
    private fun copyWorkspacePath(visit: WorkspaceVisit, path: String) {
        if (!workspaceCurrent(visit) || workspaceVisit !== visit || !visit.choosing || visit.busy || visit.listing ||
            path != (visit.directory?.path ?: visit.path)) return
        getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("工作区路径", path))
        toast("已复制路径")
    }
    private fun cancelWorkspaceSelection(visit: WorkspaceVisit) {
        if (workspaceCurrent(visit) && workspaceVisit === visit && !visit.busy) {
            workspaceVisit = visit.copy(source = visit.editor.selectedSourceId, path = visit.editor.path,
                choosing = false, listing = false, directory = null, error = null, editingWorkspaceIndex = null, creatingFolder = false)
        }
    }
    private fun saveConversationWorkspace(visit: WorkspaceVisit) {
        if (!workspaceCurrent(visit) || workspaceVisit !== visit || visit.busy || visit.listing ||
            !visit.choosing || visit.directory?.selectable != true) return
        persistConversationWorkspaces(visit) {
            controller.saveWorkspaceOnWorker(visit.conversation, visit.editor.binding, visit.source, visit.path,
                replaceIndex = visit.editingWorkspaceIndex)
        }
    }
    private fun selectConversationWorkspace(visit: WorkspaceVisit, index: Int) {
        if (visit.choosing || index == visit.editor.workspaces.activeIndex) return
        persistConversationWorkspaces(visit) {
            controller.selectWorkspaceOnWorker(visit.conversation, visit.editor.binding, index)
        }
    }
    private fun removeConversationWorkspaces(visit: WorkspaceVisit, indices: Set<Int>) {
        if (visit.choosing || indices.isEmpty()) return
        persistConversationWorkspaces(visit) {
            controller.removeWorkspacesOnWorker(visit.conversation, visit.editor.binding, indices)
        }
    }
    private fun persistConversationWorkspaces(visit: WorkspaceVisit, change: () -> Boolean) {
        if (!workspaceCurrent(visit) || workspaceVisit !== visit || visit.busy || visit.listing) return
        val lease = ordinaryDialogLease ?: return
        val saving = visit.copy(busy = true, error = null)
        workspaceVisit = saving
        lifecycleScope.launch {
            try {
                val editor = withContext(Dispatchers.IO) {
                    check(lease.isActive) { "workspace_visit_paused" }
                    check(change()) { "workspace_binding_changed" }
                    controller.workspaceEditorOnWorker(visit.conversation)
                }
                if (workspacePresented(saving) && workspaceVisit === saving) {
                    workspaceVisit = saving.copy(editor = editor, source = editor.selectedSourceId, path = editor.path,
                        busy = false, choosing = false, listing = false, directory = null,
                        selectionMode = false, selectedWorkspaces = emptySet(), editingWorkspaceIndex = null)
                    refresh()
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (failure: Exception) {
                val message = when (failure.message) {
                    "workspace_visit_paused" -> "操作已暂停，请返回前台后重新选择"
                    "workspace_binding_changed" -> "会话正在运行或绑定已变化，请稍后重新打开"
                    "workspace_duplicate" -> "这个目录已在工作区列表中，请直接切换到该工作区"
                    "workspace_collection_too_large" -> "已保存的工作区路径过多，请先移除不需要的工作区"
                    "workspace_rootfs_changed" -> "Rootfs 已更换或不可用，请重新选择"
                    "workspace_private_root_required", "workspace_selection_root_required" -> "只能选择工作区及其子目录"
                    "workspace_symlink_not_supported" -> "工作区不支持符号链接，请选择实际目录"
                    else -> "工作区路径不可用，请选择已存在的目录"
                }
                if (workspacePresented(saving) && workspaceVisit === saving) workspaceVisit = visit.copy(error = message)
            }
        }
    }

    private var childStatusVisit by mutableStateOf<Pair<Any, String?>?>(null)
    private data class UsageVisit(val token: Any, val conversation: ConversationId?)
    private var usageVisit by mutableStateOf<UsageVisit?>(null)
    private var automaticCompression by mutableStateOf<Boolean?>(null)
    private var automaticCompressionPending by mutableStateOf(false)
    private var manualCompressionSeed by mutableStateOf<CompressionDialogSeed?>(null)
    private var manualCompressionLoading by mutableStateOf(false)
    private var manualCompressionWrite: Job? = null
    private var automaticCompressionRevision = 0L
    private var confirmedModelLabel by mutableStateOf("模型")
    private var confirmedReasoningModel by mutableStateOf("")
    private var confirmedGptSpeed by mutableStateOf<ChatGptSpeedSelection?>(null)
    private var gptSpeedSaveOwner: ModelSettingsSaveOwner? = null
    private var contextModelRevision by mutableStateOf(0L)
    private var contextReceiptRevision by mutableStateOf(0L)
    private var conversationUsageRevision by mutableStateOf(0L)
    private var modelLabelRead: Any? = null
    private val voiceEntryPreferences by lazy { getSharedPreferences("chat-voice-entry", MODE_PRIVATE) }
    private var voiceEntryMode by mutableStateOf(ChatMenuAction.VOICE_INPUT)
    private var thinkingPicker by mutableStateOf(false)
    private val appearanceStore by lazy { AppearanceSettingsStore(this) }
    private var appearance by mutableStateOf(AppearanceSettings())
    private val iconNotifications = MainThreadIconNotifications { entry ->
        DaiyuIconResources.refreshActive(applicationContext, entry)
    }

    private fun reportAutomaticIconSync(result: Result<IconSyncResult>) {
        val failure = app.daiyu.android.appearance.iconSyncFailureMessage(result)
        if (failure != null && activityUsable()) toast("图标同步未完成：$failure")
    }

    private fun activityUsable() = activityCallbacksAllowed && !isFinishing && !isDestroyed
    private fun requireActivityUsable() { check(activityUsable()) { "页面已关闭" } }

    private val lifecycleTraceId = System.nanoTime()
    // Keep a content-free lifecycle breadcrumb even when the optional profiler is off.
    private fun logChatRestore(phase: String, detail: String = "") {
        android.util.Log.i("DaiyuChatRestore", "mount=$lifecycleTraceId phase=$phase $detail")
    }
    override fun onCreate(state: Bundle?) {
        logChatRestore("create", "savedState=${state != null} heapUsed=${Runtime.getRuntime().let { it.totalMemory() - it.freeMemory() }}")
        RuntimeDiagnostics.event(RuntimeDiagnostics.Stage.ACTIVITY_CREATE, RuntimeDiagnostics.Code.BEGIN,
            count = lifecycleTraceId, size = if (state == null) 0 else 1)
        super.onCreate(state)
        lifecycleScope.launch {
            androidx.compose.runtime.snapshotFlow { shownVoiceCall() }.collect { refreshFloatingCall() }
        }
        restoredSupplementEditor = state?.getString("supplement-editor-conversation")?.let { conversation ->
            SupplementEditor(conversation, state.getLong("supplement-editor-generation"),
                state.getLong("supplement-editor-revision"), state.getString("supplement-editor-text") ?: "")
        }
        enableEdgeToEdge()
        voiceEntryMode = when (voiceEntryPreferences.getString("mode", null)) {
            ChatMenuAction.VOICE_CHAT.name -> ChatMenuAction.VOICE_CHAT
            ChatMenuAction.VOICE_DOUBAO.name -> ChatMenuAction.VOICE_DOUBAO
            else -> ChatMenuAction.VOICE_INPUT
        }
        refreshAutomaticCompression()
        app.daiyu.android.stapi.StPickerAccounts.start(applicationContext, this, controller.providers, controller.providerBalances)
        controller.providerBalances.start(lifecycleScope, controller.providers::providerIdsFlow,
            { controller.providers.snapshot().providers.map { it.slotId } })
        refreshConfirmedModelLabel()
        nextBrowserSaveRequestCode = state?.getInt("browser-save-next", 14000) ?: 14000
        if (state?.getBoolean("balance-page", false) == true) retainedPageState = "balance-settings"
        // An Activity mount never inherits an approval capability from an older mount.
        controller.guiEntry()?.let(controller::cancelGui)
        app.daiyu.android.voice.offline.OfflineSpeechPack.initialize(applicationContext)
        val voiceController = controller
        lifecycleScope.launch {
            try { withContext(Dispatchers.IO) { voiceController.voiceAccounts.voices.load() } }
            catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (_: Exception) { /* Personal account voices fail closed; settings reports local recovery. */ }
        }
        lifecycleScope.launch {
            try { voiceController.voiceRuntime.load() }
            catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (_: Exception) { /* Settings page offers explicit repair. */ }
        }
        linuxSettingsReturnPage = state?.getString("linux-settings-return-page")
            ?.takeIf { it in setOf("settings", "chat", "terminal") } ?: "settings"
        if (state?.getBoolean("terminal-page", false) == true) {
            terminalPageOwner = Any()
            terminalReturnPage = state.getString("terminal-return-page")
                ?.takeIf { it in setOf("settings", "chat", "linux-settings", "chat-workspace") } ?: "settings"
            retainedPageState = "terminal"
        }
        hapticsHost = app.daiyu.android.haptics.HapticsActivityHost(
            (application as ChatApplication).hapticsRuntime, window.decorView, this, controller)
        interactiveModeObservation = controller.interactiveMode.observeSettings { questionCardsSetting = it }
        appearance = loadAppearance()
        activityCallbacksAllowed = true
        pendingBackupRequest = state?.getInt("pending-backup-request", 0)?.takeIf {
            it != 0 && it != 101 && it != 103 && it != 107 && it !in 12000..65534
        }
        conversationExport = ConversationExportSelection(
            (state?.getStringArrayList("pending-conversation-exports")
                ?: state?.getString("pending-conversation-export")?.let(::listOf))
                .takeIf { pendingBackupRequest == 105 })
        exportPickerPending = pendingBackupRequest == 105
        if (retainedPage == "child-tasks" || state?.containsKey("task-records-conversation") == true) retainedPage = "chat"
        needsModeChoice = onboarding.needsMode(runningModes.hasSelection.value)
        // Retain the currently open page on recreation, not on a subsequent launch.
        guidePending = onboarding.needsGuide || state?.getBoolean("gesture-guide-open") == true
        waitingForSetup = needsModeChoice || guidePending
        if (waitingForSetup) {
            retainedPageState = "chat"
            if (state == null) pendingSetupIntent = intent
        } else if (intent?.action == ChatApplication.OPEN_PET_SETTINGS) retainedPage = "pet-settings"
        else if (state != null && retainedPage == "chat" && (intent?.action == Intent.ACTION_MAIN || intent?.action == null)) {
            releaseDialogs.restore(state)
            if (releaseDialogs.settingsPage() != null) retainedPageState = "settings"
        }
        app.daiyu.android.diagnostics.WindowFramePerformance.install(this, controller.diagnostics)
        val decor = window.decorView
        app.daiyu.android.diagnostics.ChatViewPresentationTrace(decor, this, lifecycleTraceId)
        decor.viewTreeObserver.addOnDrawListener(object : android.view.ViewTreeObserver.OnDrawListener {
            private var first = true
            override fun onDraw() {
                if (!first) return
                first = false
                RuntimeDiagnostics.event(RuntimeDiagnostics.Stage.ACTIVITY_FIRST_DRAW, RuntimeDiagnostics.Code.END,
                    count = lifecycleTraceId, size = if (selectionReady) 1 else 0)
                decor.post { if (decor.viewTreeObserver.isAlive) decor.viewTreeObserver.removeOnDrawListener(this) }
            }
        })
        setContent { InMemoryChatVisitState { chatPageState ->
            app.daiyu.android.ui.screens.settings.ApplicationPetMount(pets, this@MainActivity, Modifier.fillMaxSize(), activityVisit = lifecycleTraceId) {
            AgentAppTheme(appearance, applyInterfaceScale = true) {
                val barBackground = top.yukonga.miuix.kmp.theme.MiuixTheme.colorScheme.background
                val transparentChatStatus = retainedPage == "chat"
                val modeChosen by runningModes.hasSelection.collectAsState()
                val showModeChoice = needsModeChoice && !modeChosen
                if (!showModeChoice && !guidePending) app.daiyu.android.ui.screens.settings.StartupReleaseReminder(transparentChatStatus && !sidebarVisible, releaseDialogs, controller.startupContext)
                LaunchedEffect(barBackground, transparentChatStatus) {
                    updateSystemBars(barBackground, transparentChatStatus)
                }
                val iconCoordinator = rememberIconAppearanceCoordinator(iconNotifications, ::reportAutomaticIconSync)
                val focus = LocalFocusManager.current
                val keyboard = LocalSoftwareKeyboardController.current
                val view = LocalView.current
                val balanceState = balanceRuntime?.let { runtime ->
                    key(runtime) { runtime.state.collectAsStateWithLifecycle().value }
                }
                if (retainedPage == "chat") app.daiyu.android.diagnostics.ObserveFrameContext(
                    "chat-session", if (frameChatOwner == null) "new" else "selected", frameChatOwner)
                val settingsHomeKey = "settings-home"
                val settingsPageState = rememberSaveableStateHolder()
                val settingsScrollBehavior = top.yukonga.miuix.kmp.basic.MiuixScrollBehavior()
                val assistantProfiles by assistantStore.assistants.collectAsState()
                val activeAssistant by assistantStore.selectedId.collectAsState()
                val renderedAssistantConversation = selected?.id
                val renderedAssistantGeneration = editorGeneration
                var projectedAssistants by remember { mutableStateOf<List<AssistantDisplay>>(emptyList()) }
                LaunchedEffect(assistantProfiles, assistantAvatarRevision) {
                    val profiles = assistantProfiles
                    val revision = assistantAvatarRevision
                    val assets = assistantAssets
                    val projected = withContext(Dispatchers.IO) { profiles.toAssistantDisplays(assets) }
                    if (activityUsable() && assistantAvatarRevision == revision &&
                        assistantStore.assistants.value == profiles) projectedAssistants = projected
                }
                LaunchedEffect(assistantProfiles, activeAssistant) { if (activityUsable()) publishChat() }
                LaunchedEffect(retainedPage == "subagents" || collaborationVisible, subAgentSourceRevision, backupBusy) {
                    if ((retainedPage == "subagents" || collaborationVisible) && !backupBusy &&
                        lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) {
                        subAgentModelSource.refreshAll(controller::savedSubAgentProviders)
                    } else subAgentModelSource.clear()
                }
                LaunchedEffect(sidebarVisible, retainedPage) {
                    if (sidebarVisible || retainedPage != "chat") focus.clearFocus()
                }
                if (retainedPage == "chat" && !sidebarVisible) {
                    // The composer unmounts on pause; the result receiver belongs to the real route.
                    DisposableEffect(videoHost, this@MainActivity, selected?.id, editorGeneration) {
                        val picker = app.daiyu.android.ui.screens.chat.attachments.VideoPickerBinding(videoHost, activityResultRegistry)
                        videoPickerBinding = picker
                        onDispose {
                            if (videoPickerBinding === picker) videoPickerBinding = null
                            picker.close()
                        }
                    }
                    DisposableEffect(videoHost, this@MainActivity) {
                        val binding = videoHost.bindLifecycle(this@MainActivity)
                        onDispose { binding.close() }
                    }
                }
                androidx.activity.compose.BackHandler(enabled = retainedPage == "chat" && !sidebarVisible) {
                    handleRootBack { hideChatInputIme(focus, keyboard, view) }
                }
                val conversationDrawerListState = androidx.compose.foundation.lazy.rememberLazyListState()
                val conversationDrawerControlsState = rememberConversationDrawerControlsState()
                val rootBodyRoute = if (retainedPage == "assistant-edit") assistantEditReturnPage else retainedPage
                val chatBodyVisible = chatBodyVisibleOn(rootBodyRoute)
                // Route names are not chat inputs. Keep the live state delegates, but
                // replace captured values when the owner, editor or presentation changes.
                val rootChatContent: @Composable (Boolean) -> Unit = rememberRetainedRootContent(
                    conversationDrawerControlsState, conversationDrawerListState, settingsPageState, settingsHomeKey,
                    renderedAssistantConversation, renderedAssistantGeneration, balanceState, chatPageState, chatBodyVisible,
                ) { { routeActive ->
                    val rootWork = app.daiyu.android.diagnostics.WindowFramePerformance.forContext(this@MainActivity)?.navigationWork?.begin(NavigationStage.ROOT)
                    ConversationSidePaneScaffold(
                        controlsState = conversationDrawerControlsState,
                        dataProgress = if (backupBusy) backupStatus else null,
                        listState = conversationDrawerListState,
                        state = paneState, visible = chatRouteSelected && sidebarVisible, backHandlerEnabled = routeActive,
                        assistants = projectedAssistants, selectedAssistantId = if (selected == null) activeAssistant else selected?.assistantId.orEmpty(),
                        // snapTo(Closed) also reports a close through snapshotFlow. After a page
                        // action the drawer has already been dismissed; the old composition's
                        // visible flag may still be true. Only a live chat owns a close refresh.
                        onOpen = { openSidebar() }, onDismiss = { if (chatRouteSelected) onDrawerDismissed() },
                        onSearchChange = { paneState = paneState.copy(searchQuery = it) },
                        onConversationSelected = { id -> selectPaneConversation(id) },
                        onConversationRename = { item -> editRetainedConversation(item, false) },
                        onConversationDelete = { item -> confirmDelete(item.id) },
                        onConversationsDelete = { ids -> confirmDeleteConversations(ids) },
                        onMoveConversationToFolder = { item -> editRetainedConversation(item, true) },
                        onConversationTogglePin = { item -> guard { toggleRetainedPin(item.id) } },
                        onConversationExport = { item -> backupGuard { pickConversationExports(listOf(item.id)) } },
                        onConversationsExport = { ids -> backupGuard { pickConversationExports(ids) } },
                        exportEnabled = sidebarVisible && retainedPage == "chat" && controller.ready && controller.active == null && !controller.hasLiveChildTasks() &&
                            controller.problem?.startsWith("会话恢复失败") != true && !backupBusy && !exportPickerPending && pendingBackupRequest == null,
                        onNewConversation = { guard { createNewConversation(); dismissSidebar() } },
                        onSelectFolder = ::selectPaneFolder,
                        onCreateFolder = { name -> guard { retainedData.createFolder(name); updatePane() } },
                        onRenameFolder = { old, name -> guard {
                            retainedData.changeFolder(old, name)
                            if (paneState.selectedFolderId == old) paneState = paneState.copy(selectedFolderId = name)
                            updatePane()
                        } },
                        onDeleteFolder = { name -> guard {
                            retainedData.changeFolder(name, null)
                            if (paneState.selectedFolderId == name) paneState = paneState.copy(selectedFolderId = null)
                            updatePane()
                        } },
                        onSelectAssistant = { id -> guard {
                            if (sidebarVisible) selectCurrentConversationAssistant(id, renderedAssistantConversation, renderedAssistantGeneration)
                        } },
                        onEditAssistant = { id -> guard {
                            if (!sidebarVisible || controller.dataBusy || selected?.id != renderedAssistantConversation ||
                                editorGeneration != renderedAssistantGeneration) return@guard
                            checkNotNull(assistantStore.read(id)) { "助手已不存在" }
                            assistantEditReturnPage = retainedPage
                            assistantEditReturnToSidebar = true
                            dismissSidebarState(); assistantEditingId = id; retainedPage = "assistant-edit"
                        } },
                        onOpenAssistants = { dismissSidebarState(); openAssistantPicker(global = true) },
                        onOpenSettings = {
                            dismissSidebarState()
                            // A sidebar entry starts at the top; child-page returns keep the current viewport.
                            settingsPageState.removeState(settingsHomeKey)
                            retainedPage = "settings"
                        },
                        onOpenModelProviders = { dismissSidebarState(); guard { modelSettings() } },
                        onOpenUsageStats = { dismissSidebarState(); openUsagePage("chat") },
                        onOpenSkills = { dismissSidebarState(); guard { openSkillManagement() } },
                        onOpenPermissions = { dismissSidebarState(); retainedPage = "permission-check" },
                    ) {
                            val work = app.daiyu.android.diagnostics.WindowFramePerformance.forContext(this@MainActivity)?.navigationWork
                            val bindingStart = ReplayFrameProbe.beginSample()
                            val bindingWork = work?.begin(NavigationStage.BIND)
                            val messageSpeech by speechHost.state.collectAsStateWithLifecycle()
                            val playingId = messageSpeech.requestId.takeIf {
                                messageSpeech.owner == speechHost.owner && messageSpeech.phase == SpeechPhase.SPEAKING
                            }
                            val preparingId = messageSpeech.requestId.takeIf {
                                messageSpeech.owner == speechHost.owner && voiceHostIsPreparing(messageSpeech)
                            }
                            LaunchedEffect(routeActive, messageSpeechAttempt, messageSpeech) {
                                if (!routeActive) return@LaunchedEffect
                                if (messageSpeech.requestId != null && messageSpeech.owner == speechHost.owner) {
                                    controller.diagnostics?.recordAsync(when {
                                        voiceHostIsPreparing(messageSpeech) -> DiagnosticEvent.SPEECH_UI_PREPARING
                                        messageSpeech.phase == SpeechPhase.SPEAKING -> DiagnosticEvent.SPEECH_UI_PLAYING
                                        else -> DiagnosticEvent.SPEECH_UI_TERMINAL
                                    })
                                }
                                val event = messageSpeechAttempt to messageSpeech
                                if (messageSpeech == speechHost.state.value && messageSpeech.owner == speechHost.owner &&
                                    messageSpeech.phase in setOf(SpeechPhase.UNAVAILABLE, SpeechPhase.ERROR) &&
                                    reportedMessageSpeechError != event) {
                                    reportedMessageSpeechError = event
                                    voiceHostStatusResource(messageSpeech)?.let { voiceConfigurationToast(getString(it)) }
                                }
                            }
                            val contextUsage = app.daiyu.android.ui.screens.chat.conversation.rememberChatContextUsage(
                                controller, selected?.id, contextReceiptRevision, controller.dataRevision,
                                contextModelRevision, ready = controller.ready && selectionReady, active = routeActive && !sidebarVisible)
                            val usageConfiguration = androidx.compose.ui.platform.LocalConfiguration.current
                            val usageLocale = remember(usageConfiguration) { java.util.Locale.getDefault() }
                            val contextUsageLabels = app.daiyu.android.ui.screens.chat.conversation.rememberChatContextUsageLabels(contextUsage, usageLocale)
                            val images by imageHost.session.attachments.state.collectAsStateWithLifecycle()
                            // Images and pending previews need the exact visit even for an empty video draft.
                            val videos = if (images.items.isNotEmpty() || chatState.submissionPreview != null ||
                                chatState.acceptedMediaPreviews.isNotEmpty()) videoHost.state else draftVideos
                            val hasVideos = videos != null && videos.items.isNotEmpty()
                            val canSendMedia = videos != null && mediaCanSend(images, videos)
                            val screenControl by controller.screenControl.state.collectAsStateWithLifecycle()
                            val pageState = chatState.copy(questionCardMode = questionCardsSetting.mode(chatState.conversationKey),
                                        balanceState = balanceState,
                                        screenControlMode = screenControl.mode(chatState.conversationKey),
                                        composer = projectedVoiceComposer().copy(voiceMode = voiceEntryMode, modelLabel = confirmedModelLabel,
                                            stAccount = stComposerAccount,
                                            contextFraction = contextUsage.fraction, contextUsageText = contextUsageLabels.first,
                                            contextTokensText = contextUsageLabels.second,
                                            voiceModes = buildSet {
                                                val voiceSettings = VoiceSettingsPreferences(applicationContext)
                                                if (voiceSettings.enabled("input")) add(ChatMenuAction.VOICE_INPUT)
                                                if (voiceSettings.enabled("conversation")) add(ChatMenuAction.VOICE_CHAT)
                                                if (voiceSettings.enabled("realtime")) add(ChatMenuAction.VOICE_DOUBAO)
                                            },
                                            imageSendAvailable = images.items.isNotEmpty() && canSendMedia,
                                            imageSendBlocked = if (inlineMessageEditor != null) chatState.composer.imageSendBlocked
                                                else imageHost.busy || images.items.isNotEmpty() && !canSendMedia,
                                            videoSendAvailable = hasVideos && canSendMedia,
                                            videoSendBlocked = inlineMessageEditor == null && (videoSending ||
                                                if (hasVideos) !canSendMedia else emptyVideoBlocked),
                                            supplementAvailable = if (canSendMedia) currentControlOwner()?.let(controller::canSupplement) == true
                                                else chatState.composer.supplementAvailable))
                            // A return reload toggles pending even if the setting is unchanged.
                            // Only the menu reads the value. Never redirect the previous frozen
                            // visit's reader when the requested conversation/editor changes.
                            val pageCompression = remember(pageState.conversationKey, editorGeneration, routeActive) {
                                mutableStateOf(ChatAutomaticCompressionState(enabled = null, pending = true))
                            }
                            BindPageCompression(pageCompression)
                            val mediaParameters = rememberMediaParameters(confirmedGptSpeed,
                                pageState.conversationKey, editorGeneration, images.items.isNotEmpty(),
                                active = routeActive && selectionReady && pageState.conversationKey == chatState.conversationKey)
                            val actionStart = ReplayFrameProbe.beginSample()
                            val actionWork = work?.begin(NavigationStage.ACTIONS)
                            val pageGeneration = editorGeneration
                            val pageActions = rememberRetainedPageActions(routeActive, pageState.conversationKey,
                                pageGeneration, chatActions(completionReadAction(), mediaParameters))
                            actionWork?.finish()
                            ReplayFrameProbe.finishSample(ReplayFrameProbe.Work.ACTIONS, actionStart)
                            val switchDrawOwner = pageState.conversationKey
                            val reportSwitchDraw: () -> Unit = remember(switchDrawOwner, pageGeneration) {
                                { reportSidebarSwitchDraw(switchDrawOwner, pageGeneration) }
                            }
                            val reportSwitchProgress: ChatPresentationObserver = remember(switchDrawOwner, pageGeneration) {
                                val report: ChatPresentationObserver = { phase, snapshot ->
                                    sidebarSwitchTrace?.presentation(switchDrawOwner, pageGeneration, phase, snapshot)
                                    if (phase == ChatPresentationPhase.LIST && pageGeneration == editorGeneration) {
                                        (paneSelectionRequest as? SidebarHistoryLanding)?.takeIf { it.owner == switchDrawOwner }
                                            ?.measure(snapshot.historyGap)
                                    }
                                }
                                sidebarSwitchTrace?.bindWork(switchDrawOwner, pageGeneration, report) ?: report
                            }
                            val reportSwitchListDraw: SidebarSwitchListDrawObserver = remember(switchDrawOwner, pageGeneration) {
                                SidebarSwitchListDrawObserver { describe ->
                                    androidx.compose.runtime.snapshots.Snapshot.withoutReadObservation {
                                        // The first list drag normally starts AFTER the drawer closes.
                                        // listDraw enforces the visit, time and sample limits itself.
                                        if (retainedPage == "chat") {
                                            sidebarSwitchTrace?.listDraw(switchDrawOwner, pageGeneration, describe)
                                        }
                                    }
                                }
                            }
                            val pageImageLoader = imageHost.historyLoader
                            val pageAssistant = projectedAssistants.firstOrNull {
                                it.id == (if (selected == null) activeAssistant else selected?.assistantId)
                            }
                            val mediaLease = imageHost.mediaPreviews
                            val archive = chatState.indexedHistory
                            val prefix = chatState.indexedPrefixSize
                            // Keep text out of the streaming gallery key. The lease, video proof,
                            // preview window, loader and archive range still invalidate separately.
                            val publishedTurns = chatState.turns
                            val galleryOpen = mediaLease?.isOpen() == true
                            val galleryKey = rememberGalleryCandidates(publishedTurns, galleryOpen)
                            val tailMedia = if (galleryOpen && displayWindow == null) messageMediaSnapshot else null
                            val archivedMedia = remember(archive, prefix, galleryOpen) {
                                if (!galleryOpen) emptyList() else {
                                    val archived = archive?.mediaTurns(prefix).orEmpty()
                                    messageMediaSequence(archived)
                                }
                            }
                            // Group physical bindings once per source window. Never infer authorization
                            // from a matching sequence. A new snapshot/lease/loader still gets new readers.
                            val bindings = if (!galleryOpen) null else remember(mediaLease, tailMedia, displayWindow,
                                pageImageLoader, archive, prefix) {
                                val indexedBindings = archive?.mediaBindings(prefix).orEmpty()
                                tailMedia?.withBindings(indexedBindings) ?: archive?.let {
                                    ControllerMessageMediaSnapshot(it.index.conversation, indexedBindings)
                                }
                            }
                            val mediaGallery = remember(galleryKey, mediaLease, tailMedia, displayWindow, pageImageLoader,
                                archive, prefix, galleryOpen, archivedMedia, bindings) {
                                if (!galleryOpen) emptyList() else
                                    bindChatMediaGallery(galleryKey, mediaLease, bindings, pageImageLoader, archivedMedia)
                            }
                            val pendingMediaGalleries = remember(pageState.submissionPreview, pageState.acceptedMediaPreviews,
                                images, videos, mediaLease) {
                                (listOfNotNull(pageState.submissionPreview) + pageState.acceptedMediaPreviews).distinctBy { it.key }
                                    .mapNotNull { row ->
                                        row.draftMedia.mapNotNull { tile -> tile.preview?.takeIf { it.available() }?.item }
                                            .takeIf { it.isNotEmpty() }
                                    }
                            }
                            // The drawer covers input, not the whole list. A queued row can become visible behind it.
                            val pageUserMessageEntrance = app.daiyu.android.ui.screens.chat.conversation.rememberUserMessageEntrance(
                                pageState.userMessageEntrance, routeActive, awaitPlacement = true)
                            // The page wrapper owns the editor and media gates, not the live rows.
                            val display = rememberChatDisplay(ChatPageSnapshotKey(pageState),
                                pageGeneration, live = routeActive && chatBodyVisible && retainedPage == "chat")
                            val pagePublication = display.publication
                            val liveSpeech = routeActive && chatBodyVisible && retainedPage == "chat"
                            val speechMessageId = rememberChatSpeechKey(display.window.request, liveSpeech, playingId)
                            val speechPreparingMessageId = rememberChatSpeechKey(display.window.request, liveSpeech, preparingId)
                            val draftAvailable = pageState.composer.mediaSubmissionKey == null
                            bindingWork?.finish(if (routeActive) 0 else 1)
                            ReplayFrameProbe.finishSample(ReplayFrameProbe.Work.BIND, bindingStart)
                            app.daiyu.android.ui.screens.chat.conversation.ChatPageHost(
                                owner = pageState.conversationKey, modifier = Modifier.fillMaxSize(), routeVisible = routeActive && retainedPage == "chat",
                                activityVisit = lifecycleTraceId,
                                coveredEditor = if (chatBodyVisible) null else pageGeneration,
                                exposeInitialChrome = !pageState.historyReady && pageState.conversationKey == null,
                                window = display.window,
                                onPresentedDraw = reportSwitchDraw,
                                onPresentationProgress = reportSwitchProgress,
                                onSidebarSwitchListDraw = reportSwitchListDraw,
                                content = remember(
                                    chatPageState, pagePublication, draftAvailable, pageCompression, pageActions, pageGeneration, mediaParameters,
                                    pageImageLoader, pageAssistant, pageUserMessageEntrance,
                                    mediaLease, mediaGallery, pendingMediaGalleries, speechMessageId, speechPreparingMessageId, routeActive,
                                ) {
                                ReplayFrameProbe.point(ReplayFrameProbe.Work.NEW_CONTENT);
                                app.daiyu.android.ui.screens.chat.conversation.ChatPageContent { presented, onReady ->
                            // Observe owner changes here, not the streaming payload of another visit.
                            val pageCurrent = switchDrawOwner == frameChatOwner && pageGeneration == editorGeneration
                            if (mediaParameters != null && mediaParameters.target.hasImage && routeActive && pageCurrent &&
                                presented && !sidebarVisible && inlineMessageEditor == null && draftAvailable) {
                                val first = images.items.firstOrNull() as? ImageAttachmentItem.Ready
                                if (first != null) DisposableEffect(mediaParameters, imageHost.session, first) {
                                    val preview = imageHost.actions(::launchImagePicker).onPreview
                                    val reference = MediaReference(first, imageHost.draftLoader) { preview(first.key) }
                                    mediaParameters.reference = reference
                                    onDispose { if (mediaParameters.reference === reference) mediaParameters.reference = null }
                                }
                            }
                            chatPageState.SaveableStateProvider(switchDrawOwner ?: "new-chat") {
                            Box(Modifier.fillMaxSize()) {
                                Column(Modifier.fillMaxSize()) {
                                    app.daiyu.android.ui.media.ChatMediaPreviewHost(gallery = mediaGallery, previewOwner = mediaLease,
                                        pendingGalleries = pendingMediaGalleries) {
                                    // A token publication changes pageState, not the attachment lane.
                                    // Keep its actual inputs (including the live editor gate) in that slot.
                                    val pageState = pagePublication.value
                                    val hideDraft = pageState.composer.mediaSubmissionKey != null
                                    DaiyuChatScreen(pageState, pageActions, modifier = Modifier.weight(1f), mediaParameters = mediaParameters,
                                        modelPickerVisible = { chatModelPickerVisible }, turnExtras = { turn ->
                                        if (routeActive && pageCurrent && presented && turn.segmentIndex == 0) {
                                            QuestionCleanup(turn.id)
                                        }
                                    }, deliveryCard = { turnKey, step ->
                                        // Prepare the requested page's files without waiting for page handoff.
                                        val prepareDelivery = routeActive && pageCurrent
                                        DeliveryCard(turnKey, step, switchDrawOwner, deliveryActions,
                                            loadFilePresentation = prepareDelivery,
                                            active = prepareDelivery && presented && !sidebarVisible)
                                    }, hasTurnExtras = { turn ->
                                        hasDeliveries(turn) || (turn.segmentIndex == 0 && questionRows[turn.id]?.retryCleanup == true)
                                    }, speechMessageId = speechMessageId, speechPreparingMessageId = speechPreparingMessageId,
                                        onPresentationReady = onReady,
                                        onHistoryHitDraw = ::reportHistoryHitDraw,
                                        suppliedUserMessageEntrance = pageUserMessageEntrance,
                                        presentationRetention = controller.replyPresentationRetention,
                                        activityReturns = chatActivityReturns,
                                        historyMotionStream = remember(switchDrawOwner, pageGeneration) {
                                            switchDrawOwner?.let { HistoryMotionStream(it, pageGeneration, ::bindReadingStream) }
                                        },
                                        onViewportCheckpoint = { bookmark ->
                                            val owner = switchDrawOwner
                                            if (owner != null && routeActive && presented && !sidebarVisible &&
                                                retainedPage == "chat" && activityUsable() && voiceForeground &&
                                                owner == chatState.conversationKey && pageGeneration == editorGeneration)
                                                controller.viewportJournal.offer(owner, bookmark)
                                        },
                                        // The global window owns presentation; the composer only needs live status.
                                        callInProgress = shownVoiceCall().isLiveForVoiceButton(),
                                        callEntryMotion = floatingCallButtonMotion.takeIf {
                                            shownVoiceCall()?.let { call -> call.sessionKey == floatingCallMotionKey &&
                                                (call.presentation == DoubaoCallPresentation.EXPANDED ||
                                                    call.presentation == DoubaoCallPresentation.CLOSING) } == true
                                        },
                                        onCallAnchorChanged = { anchor ->
                                            if (routeActive && pageCurrent && presented && !sidebarVisible && floatingCallAnchor != anchor) {
                                                floatingCallAnchor = anchor
                                                refreshFloatingCall()
                                            }
                                        },
                                        menuAvailable = chatRouteSelected && retainedPage == "chat" && !sidebarVisible,
                                        readAutomaticCompression = { pageCompression.value },
                                        dedicatedTool = { step -> DedicatedQuestion(step, routeActive && pageCurrent && presented) },
                                        toolContent = { step -> ToolTrustedContent(step, routeActive && pageCurrent && presented) },
                                        imageLoader = pageImageLoader,
                                        assistant = pageAssistant,
                                        composerAttachments = { if (routeActive && !sidebarVisible) key(editorGeneration) {
                                            val editor = inlineMessageEditor
                                            if (editor == null) {
                                                if (pageCurrent && presented) {
                                                    VideoComposerPanel(hideDraft) { videoChips -> ImageComposerPanel(videoChips) }
                                                } else if (!hideDraft) ImageComposerPanel()
                                            } else {
                                                val removalGeneration = editorGeneration
                                                val removalRevision = draftRevision
                                                val removalDataRevision = controller.dataRevision
                                                val removalVisit = messageActionVisit
                                                fun editImageRemovalAllowed(): Boolean =
                                                    inlineMessageEditor === editor && !editor.uncertain &&
                                                        activityUsable() && voiceForeground && selectionReady &&
                                                        retainedPage == "chat" && !sidebarVisible &&
                                                        selected?.id == editor.target.conversationId &&
                                                        editorGeneration == removalGeneration &&
                                                        draftRevision == removalRevision &&
                                                        controller.dataRevision == removalDataRevision &&
                                                        messageActionVisit === removalVisit &&
                                                        pendingTextSend == null && controller.textSendState() == null &&
                                                        !controller.dataBusy && controller.active == null &&
                                                        terminalEditor == null &&
                                                        !videoSending && !imageHost.sending && !shizukuWritesBlocked &&
                                                        chatState.composer.enabled
                                                fun editImageRemovalCurrent(): Boolean =
                                                    editImageRemovalAllowed() && messageEditTargetCurrent(editor)
                                                val removalEnabled = editImageRemovalAllowed() && messageEditTargetForDisplay(editor)
                                                val videoOwner = app.daiyu.android.media.video.MessageVideoOwner(
                                                    editor.target.conversationId.value, editor.target.messageId.value)
                                                app.daiyu.android.ui.screens.chat.conversation.ComposerEditAttachments(
                                                    editor.images, editor.videos.map {
                                                        app.daiyu.android.ui.screens.chat.conversation.MessageVideoUi(videoOwner, it)
                                                    }, imageHost.historyLoader,
                                                    enabled = removalEnabled,
                                                    onRemoveImage = { item ->
                                                        if (editImageRemovalCurrent() && item in editor.images) {
                                                            val retained = editor.images.filterNot { it == item }
                                                            editor.additions.setRetainedImageCount(retained.size)
                                                            inlineMessageEditor = editor.copy(images = retained)
                                                            publishChat(rowsChanged = false)
                                                        }
                                                    }, onRemoveVideo = { item ->
                                                        val video = item.reference
                                                        if (editImageRemovalCurrent() && video in editor.videos) {
                                                            inlineMessageEditor = editor.copy(videos = editor.videos.filterNot { it == video })
                                                            publishChat(rowsChanged = false)
                                                        }
                                                    })
                                                val additions by editor.additions.attachments.state.collectAsStateWithLifecycle()
                                                val additionActions = editor.additions.actions
                                                ImageAttachments(additions, additionActions.copy(onRemove = { key ->
                                                    if (editImageRemovalCurrent()) additionActions.onRemove(key)
                                                }), editor.additions.loader, enabled = removalEnabled, compact = true,
                                                    numberOffset = editor.images.size)
                                                if (editor.uncertain) top.yukonga.miuix.kmp.basic.Text(
                                                    "保存结果未知，请先核对消息记录",
                                                    modifier = Modifier.testTag("message-edit-unknown"))
                                            }
                                        } })
                                    }
                                    // The screen is weighted. This is the only unweighted child, so its
                                    // incoming maximum is the full page height. Keep the original dp
                                    // rounding without subcomposing the whole visit for this one limit.
                                    Column(Modifier.fillMaxWidth().layout { child, bounds ->
                                        val limit = if (bounds.hasBoundedHeight)
                                            minOf(200.dp, bounds.maxHeight.toDp() * 0.35f) else 200.dp
                                        val measured = child.measure(bounds.copy(maxHeight =
                                            limit.roundToPx().coerceIn(bounds.minHeight, bounds.maxHeight)))
                                        layout(measured.width, measured.height) { measured.placeRelative(0, 0) }
                                    }
                                        .verticalScroll(rememberScrollState()).testTag("chat-extra-actions")) {
                                        if (routeActive && pageCurrent && presented) {
                                            DictationComposerEntry()
                                            ShizukuComposerEntry()
                                        }
                                    }
                                }
                            }
                        }
                                }.also { renderer ->
                                    if (BuildConfig.APPLICATION_ID == "app.daiyu.android.synthetic") {
                                        ReplayFrameProbe.sink?.rebinds?.created(renderer, routeActive, pagePublication,
                                            pageCompression, speechMessageId, speechPreparingMessageId,
                                            ReplayRebindTrail.Inputs(chatPageState, pageActions, mediaParameters,
                                                pageImageLoader, pageAssistant, pageUserMessageEntrance, mediaGallery,
                                                pendingMediaGalleries, display.window.request, draftAvailable,
                                                pageGeneration, liveSpeech))
                                    }
                                }
                                },
                            )
                    }
                    rootWork?.finish(if (routeActive) 0 else 1)
                } }
                val returnRefreshRequest = chatReturnRefresh
                app.daiyu.android.ui.navigation.PageBackGestureHost(
                    routeKey = if (retainedPage == "chat" && sidebarVisible) "chat-sidebar" else retainedPage,
                    contentKey = when (retainedPage) {
                        "assistant-edit" -> assistantEditReturnPage
                        "context-management" -> "chat"
                        "history-search" -> "chat"
                        "browser" -> "chat"
                        else -> retainedPage
                    },
                    captureFromContent = retainedPage == "chat" && !sidebarVisible,
                    animateBackEnabled = retainedPage != "assistant-edit" && retainedPage != "history-search" &&
                        retainedPage != "context-management" && retainedPage != "browser",
                    canNavigateBack = retainedPage != "chat",
                    swipeDismissEnabled = appearance.swipeDismissEnabled,
                    predictiveBackEnabled = appearance.predictiveBackEnabled,
                    dispatchBack = { onBackPressedDispatcher.onBackPressed() },
                    backTargetKey = pageBackPreviewTarget(),
                    previewScopeKey = selected?.id,
                    retainedRootKey = "chat",
                    retainedRootVisible = chatBodyVisible,
                    retainedRootActive = retainedPage == "chat",
                    idleRequestKey = returnRefreshRequest,
                    onTransitionIdle = { finishChatReturn(returnRefreshRequest) },
                    retainedRootScopeKey = appearance,
                    retainedRootIdentityKey = "chat",
                    retainedRootContent = rootChatContent,
                    // Linux can originate in the local system-access stack, not the home list.
                    retainedParentKey = if (retainedPage == "linux-settings") null else "settings",
                    retainedParentContent = {
                        settingsPageState.SaveableStateProvider(settingsHomeKey) {
                            Column(Modifier.fillMaxSize()) {
                                if (engineeringUi) app.daiyu.android.ui.haptics.miuix.TextButton(text = "保留会话网关",
                                    modifier = Modifier.testTag("open-session-gateway"), onClick = { if (retainedPage == "settings") guard { openSessionGateway() } })
                                Box(Modifier.weight(1f)) {
                                    DaiyuSettingsScreen(
                                        fingerprintSource = remember(controller.providers) {
                                            app.daiyu.android.ui.screens.settings.SettingsModelSource(applicationContext, controller.providers)
                                        },
                                        releaseDialogs = releaseDialogs,
                                        scrollBehavior = settingsScrollBehavior,
                                        diagnostics = controller.diagnostics,
                                        engineeringUi = engineeringUi,
                                        onBack = { returnToChat(refreshState = false) }, onRoute = { route -> openSettingsFromPage(route) },
                                        onOpenSubAgents = { retainedPage = "subagents" },
                                        onOpenAssistants = { openAssistantPicker(global = true) },
                                        onOpenAppearance = { retainedPage = "appearance" },
                                        onOpenHaptics = {
                                            if (activityUsable() && retainedPage == "settings") retainedPage = "haptics"
                                        },
                                        onOpenVoice = {
                                            if (activityUsable() && retainedPage == "settings") retainedPage = "voice-settings"
                                        },
                                        onOpenPlatformTools = {
                                            if (activityUsable() && retainedPage == "settings") retainedPage = "platform-settings"
                                        },
                                    )
                                }
                            }
                        }
                    },
                ) {
                BackHandler(enabled = retainedPage != "chat") {
                    when (retainedPage) {
                        "backup", "subagents", "appearance", "haptics", "voice-settings", "browser-settings", "mcp-settings", "gui-settings", "compression-settings", "reconnect-settings", "pet-settings", "vision-settings", "session-gateway", "balance-settings", "title-model-settings", "platform-settings" -> retainedPage = "settings"
                        "linux-settings", "chat-workspace" -> closeLinuxSettingsPage()
                        "generation-settings" -> retainedPage = "settings"
                        "legacy-library" -> retainedPage = "backup"
                        "terminal" -> closeTerminalPage()
                        "usage" -> closeUsagePage()
                        "settings", "permission-check" -> returnToChat(refreshState = false)
                        "providers" -> closeProvidersPage()
                        "skills" -> closeSkillsPage()
                        "offline-speech" -> retainedPage = offlineSpeechReturnPage
                        "pet-model-settings" -> retainedPage = "pet-settings"
                        "assistant-edit" -> closeAssistantEditor()
                        "conversation-search", "message-search", "history-search" -> searchPage?.let(::closeSearch)
                        else -> returnToChat()
                    }
                }
                when (if (retainedPage == "assistant-edit") assistantEditReturnPage else retainedPage) {
                    "balance-settings" -> {
                        val runtime = balanceRuntime
                        if (runtime != null) app.daiyu.android.balance.ui.BalanceSettingsScreen(
                            runtime = runtime, onBack = { retainedPage = "settings" },
                            modifier = Modifier.fillMaxSize())
                        else Column(Modifier.fillMaxSize().padding(16.dp)) {
                            app.daiyu.android.ui.haptics.miuix.TextButton(text = "返回", onClick = { retainedPage = "settings" })
                            top.yukonga.miuix.kmp.basic.Text("请先选择提供商，再配置其独立余额")
                        }
                    }
                    "pet-settings" -> app.daiyu.android.ui.screens.settings.PetSettingsScreen(
                        host = pets.host, modifier = Modifier.fillMaxSize(),
                        onBack = { retainedPage = "settings" },
                        models = controller.independentModels,
                        source = remember(pets.host) { app.daiyu.android.ui.screens.settings.SettingsModelSource(applicationContext, controller.providers) },
                        assistants = assistantProfiles, pets = pets,
                        onOverlayAllowedChange = { pets.setOverlayAllowed(it) },
                        onOpenOverlayPermission = {
                            startActivity(Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                Uri.parse("package:$packageName")))
                        },
                    )
                    "pet-model-settings", "vision-settings" -> key(retainedPage) {
                        val petModel = retainedPage == "pet-model-settings"
                        app.daiyu.android.ui.screens.settings.IndependentModelScreen(controller.independentModels,
                            source = remember(retainedPage) { app.daiyu.android.ui.screens.settings.SettingsModelSource(applicationContext, controller.providers) },
                            slot = if (petModel) app.daiyu.android.storage.IndependentModelSettings.Slot.PET
                            else app.daiyu.android.storage.IndependentModelSettings.Slot.VISION,
                            assistants = assistantProfiles, pets = pets,
                            onBack = { retainedPage = if (petModel) "pet-settings" else "settings" },
                            modifier = Modifier.fillMaxSize())
                    }
                    "manage" -> ManageChatsScreen(
                        conversations = paneState.historyConversations,
                        onBack = { returnToChat() },
                        onOpenConversation = { id -> guard { dismissSidebar(); returnToChat(); selectPaneConversation(id) } },
                        onTogglePin = { id -> guard { toggleRetainedPin(id) } },
                        onDeleteConversation = { item -> guard { deleteRetainedConversation(item.id) } },
                        onDeleteAll = { guard {
                            check(controller.active == null) { "请先停止当前运行" }
                            controller.mutateGenerationOwners(completed = { success ->
                                if (activityUsable() && success) { select(null); updatePane() }
                            }, mutation = { retainedData.deleteAll() })
                        } },
                        onOpenMessageSearch = { guard { openSearch("message-search") } },
                        onOpenConversationSearch = { guard { searchConversations() } },
                    )
                    "conversation-search", "message-search" -> searchPage?.let { page ->
                        key(page) {
                            if (page.route == "conversation-search") ConversationSearchScreen(
                                loadConversations = { retainedData.summaries(page.active) },
                                folders = paneState.folders, initialFolderId = page.folderId,
                                onOpenConversation = { id ->
                                    if (searchPage === page && retainedPage == page.route) guard { dismissSidebar(); returnToChat(); selectPaneConversation(id) }
                                },
                                onBack = { closeSearch(page) },
                            ) else MessageSearchScreen(
                                onSearchPage = { request, cursor, signal ->
                                    check(request.conversationId == null || request.conversationId == page.conversationId) {
                                        "搜索范围已改变"
                                    }
                                    retainedData.searchPage(request.query, request.conversationId, cursor,
                                        cancellationSignal = signal, publish = this::publish)
                                },
                                currentConversationId = page.conversationId,
                                supportsCurrentConversation = true,
                                onOpenHit = { hit ->
                                    if (searchPage === page && retainedPage == page.route) guard { openHistoryHit(hit) }
                                },
                                onBack = { closeSearch(page) },
                            )
                        }
                    }
                    "usage" -> UsageStatsScreen(onBack = { closeUsagePage() }) { publish ->
                        val context = kotlinx.coroutines.currentCoroutineContext()
                        retainedData.pageStats(publish) { context.ensureActive() }
                    }
                    "permission-check" -> app.daiyu.android.ui.screens.settings.PermissionCheckScreen(
                        onBack = { returnToChat(refreshState = false) },
                    )
                    "shizuku-settings" -> ShizukuScreen(
                        authorization = (application as ChatApplication).shizuku, session = null,
                        onBack = { returnToChat() },
                        onReady = { _, commands -> commands.close() }, // No run is owned by this permission page.
                    )
                    "terminal" -> terminalPageOwner?.let { page ->
                        val state by terminalProvider.state.collectAsStateWithLifecycle()
                        val ready = state as? app.daiyu.android.terminal.TerminalApplicationState.Ready
                        if (ready == null) TerminalLoadingPage(state, onBack = {
                            if (activityUsable() && retainedPage == "terminal" && terminalPageOwner === page)
                                closeTerminalPage()
                        }, compactTitle = true) else {
                            val workspace = ready.application.terminalSessions
                            app.daiyu.android.ui.screens.terminal.TerminalScreen(
                                workspace = workspace,
                                isCurrent = { terminalPageCurrent(page) },
                                onOpenTasks = { openTerminalTasks(page) },
                                onCreateSession = { createTerminalSession(page) },
                                onSend = { id, text -> if (terminalPageCurrent(page)) {
                                    if (id == null) createTerminalSession(page, text) else workspace.send(id, text, selected?.id)
                                } },
                                onOpenEnvironment = { if (terminalPageCurrent(page)) openLinuxSettings() },
                                onBack = {
                                    if (activityUsable() && retainedPage == "terminal" && terminalPageOwner === page)
                                        closeTerminalPage()
                                },
                            )
                        }
                    }
                    "linux-settings", "chat-workspace" -> {
                        val route = retainedPage
                        val state by terminalProvider.state.collectAsStateWithLifecycle()
                        val ready = state as? app.daiyu.android.terminal.TerminalApplicationState.Ready
                        val page = linuxSettingsPageOwner
                        val visit = linuxSettingsVisit
                        val leave: () -> Unit = {
                            if (activityUsable() && retainedPage == route && linuxSettingsVisit === visit && linuxSettingsPageOwner === page) {
                                closeLinuxSettingsPage()
                            }
                        }
                        if (ready == null || page == null) TerminalLoadingPage(state, onBack = leave,
                            title = if (route == "chat-workspace") "工作区" else "Linux 工具环境", compactTitle = true, settingsStyle = true)
                        else key(page) {
                            LinuxSettingsScreen(ready.application.settings, page, host = ready.application.terminalOwner.host,
                                filesOnly = route == "chat-workspace", initialDelivery = deliveryWorkspaceLocation, createRootfsDirectory = { installation, directory, name, cancelled ->
                                    ready.application.createRootfsDirectoryOnWorker(filesDir, installation, directory, name) {
                                        page.state.value.revoked || cancelled()
                                    }
                                }, onOpenTerminal = {
                                    if (activityUsable() && retainedPage == route && linuxSettingsPageOwner === page)
                                        openTerminal()
                                }, onBack = leave)
                        }
                    }
                    "generation-settings" -> generationSettingsVisit?.let { visit -> key(visit) {
                        app.daiyu.android.ui.GenerationSettingsHost(
                            editor = visit.editor,
                            ownerCurrent = { visit.active.get() },
                            onBack = {
                                if (activityUsable() && generationSettingsVisit === visit && retainedPage == "generation-settings")
                                    retainedPage = "settings"
                            },
                        )
                    } }
                    "title-model-settings" -> titleSettingsPageOwner?.let { page -> key(page) {
                        app.daiyu.android.title.TitleModelSettingsScreen(page, source = remember(page) {
                            app.daiyu.android.ui.screens.settings.SettingsModelSource(applicationContext, controller.providers)
                        }, ownerCurrent = {
                            activityUsable() && titleSettingsPageOwner === page && retainedPage == "title-model-settings"
                        }, onBack = { retainedPage = "settings" })
                    } }
                    "compression-settings" -> compressionSettingsPageOwner?.let { page -> key(page) {
                        CompressionSettingsScreen(page, source = remember(page) {
                            app.daiyu.android.ui.screens.settings.SettingsModelSource(applicationContext, controller.providers)
                        }, onBack = {
                            if (activityUsable() && compressionSettingsPageOwner === page && retainedPage == "compression-settings")
                                retainedPage = "settings"
                        }, ownerCurrent = {
                            activityUsable() && compressionSettingsPageOwner === page && retainedPage == "compression-settings"
                        })
                    } }
                    "reconnect-settings" -> reconnectSettingsPageOwner?.let { page -> key(page) {
                        ReconnectSettingsScreen(controller.reconnectSettings,
                            onBack = {
                                if (activityUsable() && reconnectSettingsPageOwner === page && retainedPage == "reconnect-settings")
                                    retainedPage = "settings"
                            }, ownerCurrent = {
                                activityUsable() && reconnectSettingsPageOwner === page && retainedPage == "reconnect-settings"
                            }, saveOwner = page)
                    } }
                    "mcp-settings" -> mcpSettingsPageOwner?.let { page -> key(page) {
                        app.daiyu.android.ui.screens.settings.McpSettingsScreen(mcpSettings, page,
                            ownerCurrent = { activityUsable() && mcpSettingsPageOwner === page && retainedPage == "mcp-settings" },
                            onBack = { if (mcpSettingsPageOwner === page) retainedPage = "settings" })
                    } }
                    "browser-settings" -> browserSettingsPageOwner?.let { page -> key(page) {
                        BrowserSettingsScreen(browserSettings,
                            onBack = {
                                if (activityUsable() && browserSettingsPageOwner === page && retainedPage == "browser-settings")
                                    retainedPage = "settings"
                            },
                            ownerCurrent = {
                                activityUsable() && browserSettingsPageOwner === page && retainedPage == "browser-settings"
                            }, saveOwner = page)
                    } }
                    "gui-settings" -> app.daiyu.android.ui.screens.settings.GuiSettingsPanel(
                        onBack = { if (activityUsable() && retainedPage == "gui-settings") retainedPage = "settings" },
                        session = null,
                        ownerCurrent = { activityUsable() && retainedPage == "gui-settings" },
                    )
                    "skills" -> SkillManagementScreen(
                        engineeringUi = engineeringUi,
                        managementFactory = { controller.skillManagement() },
                        onBack = { closeSkillsPage() },
                    )
                    "voice-settings" -> VoiceSettingsPanel(voiceRuntime, remoteVoice, controller.voiceAccounts,
                        modelSource = remember { app.daiyu.android.ui.screens.settings.SettingsModelSource(applicationContext, controller.providers) },
                        installPreviewRevoke = { revoke ->
                            accountPreviewRevoke = revoke
                            val unregister: () -> Unit = { if (accountPreviewRevoke === revoke) accountPreviewRevoke = null }
                            unregister
                        },
                        isCurrent = { activityUsable() && voiceForeground && retainedPage == "voice-settings" },
                        invalidate = { invalidateConfiguredVoice(); speechHost.stop(speechHost.owner); dictationHost.invalidate() },
                        onBack = { if (activityUsable()) retainedPage = "settings" })
                    "session-gateway" -> {
                        val owner = gatewayOwner
                        val value = gatewayDraft
                        if (owner != null && value != null) {
                            SessionGatewaySettingsScreen(
                                draft = value,
                                onDraftChange = { if (gatewayCurrent(owner) && !controller.dataBusy) gatewayDraft = it },
                                onSave = { saveSessionGateway(owner, it) },
                                onBack = { if (gatewayCurrent(owner)) retainedPage = "settings" },
                                errorText = gatewayError,
                                enabled = !gatewayReloadPending && gatewayEditing != null && controller.ready && controller.active == null && !controller.dataBusy,
                                requestOptionsUnavailable = gatewayEditing?.requestOptionsUnavailable == true,
                                replacementAuthorized = gatewayReplacementAuthorized,
                                onReplacementAuthorization = {
                                    if (gatewayCurrent(owner) && !controller.dataBusy) gatewayReplacementAuthorized = it
                                },
                            )
                        } else Column {
                            app.daiyu.android.ui.haptics.miuix.TextButton(text = "返回", onClick = { retainedPage = "settings" })
                            top.yukonga.miuix.kmp.basic.Text(gatewayError ?: "正在加载会话网关设置")
                        }
                    }
                    "platform-settings" -> platformSettingsPageOwner?.let { owner -> key(owner) {
                        PlatformToolSettingsScreen(applicationContext, controller.platformSettings, platformSettingsRevision,
                            grants = { platformSaf.grants() }, ownerCurrent = { platformPageCurrent(owner) },
                            onBack = { if (platformPageCurrent(owner)) retainedPage = "settings" },
                            onPermission = ::requestPlatformPermission, onPick = ::pickPlatformSaf,
                            onCopy = { uri ->
                                if (platformPageCurrent(owner)) {
                                    getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("SAF URI", uri.toString()))
                                    toast("已复制 URI")
                                }
                            }, onRevoke = { uri ->
                                if (platformPageCurrent(owner)) { platformSaf.revoke(uri); platformSettingsRevision++ }
                            })
                    } }
                    "offline-speech" -> app.daiyu.android.ui.screens.settings.OfflineSpeechSettingsScreen(
                        applicationContext, onBack = { if (activityUsable() && retainedPage == "offline-speech") retainedPage = offlineSpeechReturnPage },
                        ownerCurrent = { activityUsable() && retainedPage == "offline-speech" })
                    "haptics" -> hapticsHost?.let { host ->
                        host.settingsOwner?.let { owner -> key(owner) {
                            HapticsSettingsScreen(host.runtime, owner.feedback,
                                onBack = {
                                    if (host.isCurrentSettings(owner) && retainedPage == "haptics") {
                                        retainedPage = "settings"
                                    }
                                },
                                ownerCurrent = { host.isCurrentSettings(owner) && retainedPage == "haptics" })
                        } }
                    }
                    "providers" -> ProviderManagementRoute(controller,
                        conversationId = selected?.id,
                        ownerCurrent = { activityUsable() && voiceForeground && retainedPage == "providers" && !sidebarVisible },
                        onBack = { closeProvidersPage() },
                        onDetailBack = { if (activityUsable() && retainedPage == "providers") returnToChat() },
                        engineeringUi = engineeringUi)
                    "models" -> modelDraft?.let { value ->
                        val connectionTest: app.daiyu.android.ui.screens.settings.ModelConnectionTester? = modelEditingOwner?.let { owner ->
                            { draft, cancelled, deliver -> requestModelConnectionTest(owner, draft, cancelled, deliver) }
                        }
                        val identity = editingCatalogIdentity
                        val localModelOwner = modelEditingOwner
                        val localModelEditing = editingSettings
                        val localModelCurrent = { activityUsable() && retainedPage == "models" && !sidebarVisible &&
                            localModelOwner != null && modelEditingOwner === localModelOwner && editingSettings === localModelEditing }
                        if (identity == null) ModelSettingsScreen(
                            engineeringUi = engineeringUi,
                            testConnection = connectionTest,
                            draft = value, onDraftChange = { changeModelDraft(it) },
                            onSave = { saveModelSettings(it) }, onFetchCatalog = {},
                            onBack = { returnToChat() }, errorText = modelError,
                            credentialUnavailable = editingSettings?.credentialUnavailable == true,
                            requestOptionsUnavailable = editingSettings?.requestOptionsUnavailable == true,
                            catalogEnabled = false, enabled = !controller.dataBusy,
                        ) else key(modelEditingOwner) { ProviderCatalogSettingsScreen(
                            engineeringUi = engineeringUi,
                            testConnection = connectionTest,
                            draft = value, onDraftChange = { changeModelDraft(it) },
                            onSave = { saveModelSettings(it) }, onBack = { returnToChat() },
                            providerIdentity = identity, persistence = controller.settings.modelCatalog,
                            localModelActions = app.daiyu.android.ui.screens.settings.LocalCatalogModelActions(
                                currentModelId = editingSettings?.settings?.model.orEmpty(),
                                rename = { ticket, name, cancelled, completed ->
                                    if (localModelCurrent() && !cancelled())
                                        controller.renameConfiguredCatalogModel(ticket, name, cancelled) { result ->
                                            if (localModelCurrent() && !cancelled()) completed(result)
                                        }
                                    else completed(app.daiyu.android.model.catalog.CatalogLocalEditResult.CANCELLED)
                                },
                                delete = { ticket, cancelled, completed ->
                                    if (localModelCurrent() && !cancelled())
                                        controller.deleteConfiguredCatalogModel(ticket, cancelled) { result ->
                                            if (localModelCurrent() && !cancelled()) completed(result)
                                        }
                                    else completed(app.daiyu.android.model.catalog.CatalogLocalEditResult.CANCELLED)
                                },
                                deleteSelected = { tickets, cancelled, completed ->
                                    if (localModelCurrent() && !cancelled())
                                        controller.deleteConfiguredCatalogModels(tickets, cancelled, completed)
                                    else completed(app.daiyu.android.model.catalog.CatalogLocalEditResult.CANCELLED)
                                },
                            ),
                            createModel = { CatalogModelParameters.newModel(it) },
                            fetchCatalog = ::requestSettingsCatalog,
                            canPruneCatalog = controller::providerMaintenanceAvailable,
                            isRemoteModel = { it.settings.source == app.daiyu.android.model.catalog.CatalogModelSource.REMOTE },
                            catalogConnectionSaved = editingSettings?.settings?.let { saved ->
                                runCatching { value.toSettings(saved) == saved }.getOrDefault(false)
                            } ?: false,
                            enabled = controller.ready && controller.active == null && !controller.dataBusy,
                            modelDeletionEnabled = controller.ready && !controller.dataBusy,
                            errorText = modelError,
                            credentialUnavailable = editingSettings?.credentialUnavailable == true,
                            requestOptionsUnavailable = editingSettings?.requestOptionsUnavailable == true,
                        ) }
                    }
                    "backup" -> {
                        val exportOwner = backupExportPageOwner
                        BackupScreen(
                        engineeringUi = engineeringUi,
                        onImport = { backupGuard { pickBackupAuto() } },
                        onExport = { includeLinux -> if (backupExportPageCurrent(exportOwner)) backupGuard {
                            pickBackup(true, true, includeLinux)
                        } },
                        onBack = { if (activityUsable() && retainedPage == "backup") retainedPage = "settings" },
                        onExportCompact = { if (backupExportPageCurrent(exportOwner)) backupGuard { pickBackup(true, false) } },
                        onExportComplete = { if (backupExportPageCurrent(exportOwner)) backupGuard { pickBackup(true, true) } },
                        onImportCompact = { backupGuard { pickBackup(false, false) } },
                        onImportComplete = { backupGuard { pickBackup(false, true) } },
                        restorePreviewText = restorePreviewText,
                        onPreviewRestore = { backupGuard { previewConfigurationRestore() } },
                        onRestoreConfiguration = { confirmConfigurationRestore() },
                        canRestoreConfiguration = configurationRestorePreview?.plan?.isNoOp == false,
                        busy = backupBusy,
                        statusText = backupStatus,
                    )
                    }
                    "appearance" -> AppearanceSettingsScreen(
                        state = appearance,
                        onChange = { saveAppearance(it) },
                        onBack = { retainedPage = "settings" },
                        iconContent = { expanded, close ->
                            IconAppearanceEditor(iconCoordinator, expanded, close,
                                ownerCurrent = { activityUsable() && retainedPage == "appearance" })
                        },
                    )
                    "subagents" -> SubAgentSettingsScreen(onBack = { if (activityUsable() && retainedPage == "subagents") retainedPage = "settings" },
                        repositoryFactory = { subAgentRepository }, isCurrentRoute = retainedPage == "subagents",
                        modelSource = subAgentModelSource)
                    else -> Unit
                }
                if (retainedPage == "assistant-edit") assistantEditingId?.let { id ->
                    var skills by remember(id) { mutableStateOf(emptyList<AssistantSkill>()) }
                    LaunchedEffect(id) {
                        skills = withContext(Dispatchers.IO) {
                            try { controller.skillManagement().snapshot().assistantSkills() }
                            catch (_: Exception) { emptyList() }
                        }
                    }
                    AssistantEditScreen(assistantId = id, onBack = { closeAssistantEditor() },
                        store = remember(id, assistantStore) { assistantStore.forConversation(selected?.id) },
                        assets = assistantAssets, installedSkills = skills,
                        onOutsideDismiss = {
                            if (retainedPage == "assistant-edit" && assistantEditingId == id) dismissAssistantFlow()
                        },
                        onSaved = { savedId ->
                            if (activityUsable()) {
                                assistantAvatarRevision++
                                if (retainedPage == "assistant-edit" && assistantEditingId == savedId) refresh()
                            }
                        })
                }
                (historyHitLanding?.page ?: searchPage?.takeIf { retainedPage == "history-search" })?.let { page ->
                    key(page) {
                        SearchHistoryDialog(conversationId = page.conversationId,
                            onSearchPage = { request, cursor, signal ->
                                check(request.conversationId == null || request.conversationId == page.conversationId)
                                retainedData.searchPage(request.query, request.conversationId, cursor,
                                    cancellationSignal = signal, publish = this::publish)
                            }, ownerCurrent = {
                                activityUsable() && searchPage === page && retainedPage == page.route &&
                                    selected?.id?.value == page.conversationId
                            }, onOpenHit = historySearchHitAction(page), onDismiss = { closeSearch(page) },
                            landing = historyHitLanding?.page === page)
                    }
                }
                if (retainedPage == "context-management") {
                    val page = contextManagementPage
                    val visit = contextManagementVisit
                    val epoch = contextManagementEntryEpoch
                    if (page != null) key(page) {
                        ContextManagementRoute(visit?.adapter,
                            source = remember(page) {
                                app.daiyu.android.ui.screens.settings.SettingsModelSource(applicationContext, controller.providers)
                            }, onClose = {
                                if (contextManagementPage === page) returnToChat()
                            }, presentation = page.presentation, isCurrent = {
                                contextManagementPage === page && contextManagementVisit === visit &&
                                    contextManagementEntryEpoch == epoch && selected?.id == page.conversation &&
                                    editorGeneration == page.generation && retainedPage == "context-management" &&
                                    !sidebarVisible && voiceForeground && generationResumed()
                            }, onResume = { resumeContextManagementPage(page, epoch) }, seed = manualCompressionSeed,
                            seedLoading = manualCompressionLoading, reloadSeed = ::loadManualCompression,
                            onPreferenceChanged = ::rememberManualCompression)
                    }
                }
                if (retainedPage == "browser") {
                    val original = browserVisualVisit
                    val document = deliveryHtmlVisit
                    if (document != null) key(document) {
                        app.daiyu.android.ui.screens.browser.DeliveryHtmlBrowser(document, onDismiss = {
                            if (activityUsable() && retainedPage == "browser" && deliveryHtmlVisit === document) returnToChat()
                        })
                    } else if (original != null) key(original) {
                        app.daiyu.android.ui.screens.browser.BrowserVisualScreen(original,
                            ownerCurrent = { browserVisualPageCurrent(original) },
                            uiState = browserResumeTarget?.presentation,
                            onBack = { if (activityUsable() && browserVisualVisit === original && retainedPage == "browser") returnToChat() })
                    } else {
                        val target = browserResumeTarget
                        val epoch = browserVisualEpoch
                        val closePaused: () -> Unit = {
                            if (retainedPage == "browser" && browserVisualVisit == null &&
                                browserResumeTarget === target && browserVisualEpoch == epoch) returnToChat()
                        }
                        app.daiyu.android.ui.components.UsageGlassDialog("浏览器", onDismiss = closePaused) {
                            top.yukonga.miuix.kmp.basic.Text("浏览器已暂停，点击「继续查看」重新连接。任务需单独恢复。",
                                modifier = Modifier.testTag("browser-paused"))
                            val resume = { resumeBrowserVisualPage(target, epoch) }
                            app.daiyu.android.ui.components.UsageAction("继续查看", resume,
                                modifier = Modifier.testTag("browser-resume").semantics {
                                    this[RetainedPausedResumeAction] = resume
                                })
                            app.daiyu.android.ui.components.UsageAction("返回", closePaused)
                        }
                    }
                }
                }
                TerminalTasksSurface()
                PromptSurface()
                UnknownBranchSurface()
                ChildStopChoiceSurface()
                taskLocationVisit?.let { visit -> key(visit) { visit.questionUi?.invoke() } }
                generationReceiptNotice?.let { notice ->
                    androidx.compose.ui.window.Popup(alignment = androidx.compose.ui.Alignment.TopCenter) {
                        androidx.compose.material3.Surface(modifier = Modifier.dialogEnterMotion(), tonalElevation = 8.dp) {
                            app.daiyu.android.ui.haptics.material.TextButton(
                                modifier = Modifier.testTag("generation-receipt-ack"),
                                onClick = {
                                    if (activityUsable() && controller.acknowledgeGenerationReceipt(notice)) {
                                        generationReceiptNotice = null
                                        refresh()
                                    }
                                }) {
                                androidx.compose.material3.Text("生成消息已保存，确认收件（保留当前草稿）")
                            }
                        }
                    }
                }
                ChatModelPickerSurface()
                composerShortcutPick?.let { pick ->
                    val lease = ordinaryDialogLease
                    app.daiyu.android.ui.screens.chat.conversation.ComposerShortcutPicker(
                        pick.trigger.kind, pick.trigger.query, pick.choices, pick.error,
                        onChoose = { if (dialogActionsCurrent(lease)) chooseComposerShortcut(pick, it) },
                        onDismiss = { if (dialogActionsCurrent(lease) && composerShortcutPick === pick) composerShortcutPick = null })
                }
                assistantSelectionOwner?.let { owner -> key(owner) {
                var confirmedAssistantId by remember(owner) { mutableStateOf(owner.expectedAssistantId) }
                val editAssistant = { id: String ->
                    if (assistantOwnerMatches(owner) && retainedPage != "assistant-edit") {
                        assistantEditReturnPage = retainedPage
                        assistantEditReturnToSidebar = false
                        assistantEditingId = id; retainedPage = "assistant-edit"
                    }
                }
                AssistantPickerDialog(show = assistantPicker, store = assistantStore, assets = assistantAssets,
                        selectedId = confirmedAssistantId, useGlobalSelection = false,
                        editing = retainedPage == "assistant-edit",
                        canMutate = { assistantOwnerMatches(owner) && !controller.dataBusy },
                        canInteract = { assistantOwnerMatches(owner) && !controller.dataBusy },
                        canSelect = { assistantOwnerMatches(owner) && allowAssistantSelection(owner) },
                        onDelete = { id -> guard {
                            if (!assistantOwnerMatches(owner) || !allowTaskConfigurationChange()) return@guard
                            controller.deleteAssistant(id)
                        } },
                        onSelect = { id -> guard {
                            check(assistantOwnerMatches(owner)) { "选择器所属页面已变化；未改变绑定" }
                            if (!allowAssistantSelection(owner)) return@guard
                            if(owner.global) assistantStore.select(id)
                            else {
                                val conversationId=ConversationId(checkNotNull(owner.conversationId))
                                check(controller.bindConversationAssistant(conversationId,confirmedAssistantId,id)) { "当前正在准备或运行，或绑定已变化；未改变绑定" }
                                selected=selected?.copy(assistantId=id)
                            }
                            confirmedAssistantId = id
                            refresh()
                        } },
                        onEdit = { id -> if (!controller.dataBusy) editAssistant(id) },
                        onCreate = { guard {
                            if (assistantOwnerMatches(owner) && retainedPage != "assistant-edit") {
                                editAssistant(assistantStore.create().id)
                            }
                        } },
                        onDismiss = { if(assistantSelectionOwner===owner) {
                            assistantPicker = false
                            assistantSelectionOwner = null
                        } },
                        onOutsideDismiss = { if(assistantSelectionOwner===owner) dismissAssistantFlow() })
                } }
                usageVisit?.let { visit ->
                    if (retainedPage == "chat" && !sidebarVisible && selected?.id == visit.conversation) {
                        key(visit.token) { ChatUsageDialog(controller, visit.conversation,
                            onDismiss = { if (usageVisit === visit) usageVisit = null },
                            usageRevision = conversationUsageRevision) }
                    } else LaunchedEffect(visit) { if (usageVisit === visit) usageVisit = null }
                }
                childStatusVisit?.let { visit ->
                    if (retainedPage == "chat" && !sidebarVisible && selected?.id?.value == visit.second) {
                        key(visit.first) {
                            SubAgentStatusHost(controller, visit.second,
                                onDismiss = { if (childStatusVisit === visit) childStatusVisit = null })
                        }
                    } else LaunchedEffect(visit) { if (childStatusVisit === visit) childStatusVisit = null }
                }
                workspaceVisit?.let { visit ->
                    val lease = ordinaryDialogLease
                    if (workspacePresented(visit)) {
                        app.daiyu.android.ui.components.ConversationWorkspaceSheet(
                            visible = true, path = visit.path, busy = visit.busy, error = visit.error,
                            workspaceRoots = visit.editor.privateWorkspaceRoots,
                            onCopyPath = { if (dialogActionsCurrent(lease)) copyWorkspacePath(visit, it) },
                            onCreateFolder = {
                                if (dialogActionsCurrent(lease) && workspaceCurrent(visit) && workspaceVisit === visit &&
                                    visit.choosing && !visit.busy && !visit.listing && visit.directory?.selectable == true)
                                    workspaceVisit = visit.copy(creatingFolder = true)
                            },
                            workspaces = visit.editor.workspacePaths.map {
                                app.daiyu.android.ui.components.WorkspaceItemOption(it)
                            }, activeWorkspaceIndex = visit.editor.workspaces.activeIndex,
                            onSelectWorkspace = { if (dialogActionsCurrent(lease)) selectConversationWorkspace(visit, it) },
                            onEditWorkspace = { if (dialogActionsCurrent(lease)) editConversationWorkspace(visit, it) },
                            editingWorkspace = visit.editingWorkspaceIndex != null,
                            onDeleteWorkspaces = { if (dialogActionsCurrent(lease)) removeConversationWorkspaces(visit, it) },
                            selectionMode = visit.selectionMode, selectedWorkspaces = visit.selectedWorkspaces,
                            onSelectionChange = { mode, indices ->
                                if (dialogActionsCurrent(lease) && workspaceCurrent(visit) && workspaceVisit === visit && !visit.busy && !visit.listing) {
                                    workspaceVisit = visit.copy(selectionMode = mode, selectedWorkspaces = indices)
                                }
                            },
                            choosing = visit.choosing, listing = visit.listing,
                            directory = visit.directory?.let { directory ->
                                app.daiyu.android.ui.components.WorkspaceDirectoryOption(directory.path, directory.parentPath,
                                    directory.folders, directory.selectable,
                                    directory.entries.map { app.daiyu.android.ui.components.WorkspaceFileOption(it.name, it.directory) }, directory.truncated)
                            },
                            onBrowse = {
                                visit.editor.sources.firstOrNull { it.id == "private" }?.takeIf { dialogActionsCurrent(lease) }?.let { source ->
                                    browseConversationWorkspace(visit, source.id, source.initialPath, editingIndex = null)
                                }
                            },
                            onLongPressFile = { if (dialogActionsCurrent(lease)) manageConversationWorkspaceEntry(visit, it) },
                            onNavigate = { path -> if (dialogActionsCurrent(lease)) browseConversationWorkspace(visit, path = path) }, onCancel = { if (dialogActionsCurrent(lease)) cancelWorkspaceSelection(visit) },
                            onSave = { if (dialogActionsCurrent(lease)) saveConversationWorkspace(visit) },
                            onDismiss = { if (dialogActionsCurrent(lease) && workspaceVisit === visit) {
                                if (visit.selectionMode && !visit.busy) {
                                    workspaceVisit = visit.copy(selectionMode = false, selectedWorkspaces = emptySet())
                                } else revokeWorkspaceVisit()
                            } })
                        visit.managingEntry?.let { entry -> key(visit.token, entry, lease) {
                            app.daiyu.android.ui.components.WorkspaceEntryDialogs(entry.name, entry.directory,
                                enabled = { dialogActionsCurrent(lease) && workspaceCurrent(visit) && workspaceVisit === visit && !visit.busy && !visit.listing },
                                onRename = { if (dialogActionsCurrent(lease)) modifyConversationWorkspaceEntry(visit, it) },
                                onDelete = { if (dialogActionsCurrent(lease)) modifyConversationWorkspaceEntry(visit, null) },
                                onDismiss = { if (dialogActionsCurrent(lease) && workspaceVisit === visit) workspaceVisit = visit.copy(managingEntry = null) })
                        } }
                        if (visit.creatingFolder) app.daiyu.android.ui.components.WorkspaceCreateFolderDialog(
                            onConfirm = { createWorkspaceFolder(visit, it, lease) },
                            onDismiss = { if (workspaceVisit === visit) workspaceVisit = visit.copy(creatingFolder = false) })
                    } else LaunchedEffect(visit.token) { if (workspaceVisit?.token === visit.token) workspaceVisit = null }
                }
                val owner = collaborationOwner
                var inCollaborationRoom by remember(owner, collaborationVisible) { mutableStateOf(false) }
                val closeCollaboration = { collaborationVisible = false; collaborationOwner = null }
                val collaborationCurrent = { activityUsable() && selected?.id?.value == owner && retainedPage == "chat" && !controller.dataBusy }
                if (collaborationVisible && inCollaborationRoom && owner != null && collaborationCurrent()) {
                    app.daiyu.android.ui.screens.chat.conversation.CollaborationChatHost(controller, owner,
                        subAgentRepository, subAgentModelSource, closeCollaboration,
                        current = { collaborationVisible && collaborationOwner == owner && collaborationCurrent() && !backupBusy })
                } else ConversationCollaborationDialog(show = collaborationVisible, conversationId = owner,
                    onDismiss = closeCollaboration, taskRunning = backupBusy,
                    ownerMatches = collaborationCurrent,
                    repositoryFactory = { subAgentRepository }, modelSource = subAgentModelSource,
                    onOpenRoom = { if (collaborationCurrent() && !backupBusy) inCollaborationRoom = true })
                voiceThinkingPicker?.let { voice ->
                    androidx.compose.runtime.CompositionLocalProvider(
                        app.daiyu.android.ui.components.LocalPreviewOverlayWindow provides true) {
                    SubAgentThinkingEffortPickerDialog(show = true, mainChat = true,
                        effort = ReasoningEffort.textPreference(voice.effort, model = voice.requestModel),
                        options = ReasoningEffort.textChoices(voice.requestModel),
                        onDismiss = { voiceThinkingVisit = null; voiceThinkingPicker = null },
                        onEffortChange = { effort ->
                            if (activityUsable() && voiceCallConversation?.id == voice.owner && voiceThinkingPicker == voice &&
                                voiceCallPresentation.state?.presentation != DoubaoCallPresentation.CLOSING) {
                                try {
                                    if (controller.setVoiceCallReasoning(voice, effort)) voiceThinkingPicker = voice.copy(effort = effort)
                                    else { voiceThinkingPicker = null; voiceConfigurationToast("通话模型已更改，请重新打开") }
                                } catch (_: Exception) { voiceConfigurationToast("思考偏好保存未确认") }
                            }
                        })
                    }
                }
                ChatThinkingPickerSurface()
                // Keep one window above the live chat, outside replaceable conversation hosts.
                if (showModeChoice) FirstChatModeDialog(runningModes)
                else if (guidePending) FirstGestureGuide(onShown = onboarding::guideShown) {
                    onboarding.guideShown()
                    guidePending = false
                }
                else if (waitingForSetup) LaunchedEffect(Unit) {
                    waitingForSetup = false
                    val open = pendingSetupIntent
                    pendingSetupIntent = null
                    if (open?.action == ChatApplication.OPEN_PET_SETTINGS) retainedPage = "pet-settings"
                    else offerOpenedBackup(open)
                    consumeOpenedAttachments()
                }
            }
        }
        } }
        controller.observeChat(listener, ::streamChanged)
        refresh()
        // External VIEW/import confirmations belong to the original Activity instance.
        if (state == null && !waitingForSetup) offerOpenedBackup(intent)
        consumeOpenedAttachments()
    }

    // Keep catalog and selection changes local to this restart scope, not the page host.
    @Composable private fun ChatModelPickerSurface() {
        chatModelPicker?.let { picker ->
            val lease = ordinaryDialogLease
            val owner = chatModelOwner
            val session = chatModelSession
            val dismiss = { if (dialogActionsCurrent(lease) && chatModelOwner === owner) dismissChatModels() }
            androidx.compose.runtime.CompositionLocalProvider(
                app.daiyu.android.ui.components.LocalPreviewOverlayWindow provides voiceCallModelPicker) {
                ChatModelPicker(picker,
                    onSelect = { id ->
                        if (session != null && dialogActionsCurrent(lease) && picker.enabled && !picker.loading && !picker.switching) {
                            session.selectionFor(id)?.let { selectChatModel(it, owner, session) }
                        }
                    },
                    onSelectOtherProvider = { providerId, id ->
                        if (session != null && dialogActionsCurrent(lease) && picker.enabled && !picker.loading && !picker.switching) {
                            session.selectionFor(providerId, id)?.let { selectChatModel(it, owner, session, providerId) }
                        }
                    },
                    onDismiss = dismiss)
            }
        }
    }

    @Composable private fun ChatThinkingPickerSurface() {
        if (!thinkingPicker) return
        // Saved independently for the standalone composer or this conversation.
        // The preparation worker freezes it once; edits never mutate an active request.
        val thinkingOwner = chatState.conversationKey
        val thinkingSpeed = confirmedGptSpeed
        SubAgentThinkingEffortPickerDialog(show = thinkingPicker, effort = ReasoningEffort.textPreference(reasoningPreference.get(thinkingOwner), model = confirmedReasoningModel),
            mainChat = true, speedMode = chatState.composer.gptSpeedMode,
            speedEnabled = chatState.composer.gptSpeedEnabled,
            onCycleSpeed = { cycleChatGptSpeed(thinkingSpeed, thinkingOwner) },
            options = ReasoningEffort.textChoices(confirmedReasoningModel),
            onDismiss = { thinkingPicker = false }, onEffortChange = { effort ->
                if (activityUsable() && selected?.id?.value == thinkingOwner) {
                    if (allowTaskConfigurationChange(thinkingOwner?.let(::ConversationId))) try {
                        if (controller.setChatReasoning(thinkingOwner, effort)) publishChat()
                        else toast("任务占用中")
                    } catch (_: Exception) { toast("思考偏好保存未确认") }
                }
            })
    }

    @Suppress("DEPRECATION")
    private fun updateSystemBars(background: Color, transparentChatStatus: Boolean) {
        val lightBars = colorContentColor(background) == Color.Black
        window.statusBarColor = (if (transparentChatStatus) Color.Transparent else background).toArgb()
        if (transparentChatStatus && android.os.Build.VERSION.SDK_INT >= 29) window.isStatusBarContrastEnforced = false
        window.navigationBarColor = background.toArgb()
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.isAppearanceLightStatusBars = lightBars
        controller.isAppearanceLightNavigationBars = lightBars
    }

    // Restart just this publisher, not chatActions / ChatPageHost. Like
    // rememberUpdatedState, publish in the same snapshot before composing readers.
    @Composable
    private fun BindPageCompression(output: MutableState<ChatAutomaticCompressionState>) {
        val pageCompression = app.daiyu.android.ui.screens.chat.conversation.ChatAutomaticCompressionState(
            automaticCompression, automaticCompressionPending)
        output.value = pageCompression
    }

    @Composable private fun chatActions(onVisibleCompleted: (Set<String>) -> Unit, mediaParameters: MediaParameterState?): ChatScreenActions {
        val visibleConversation = selected?.id?.takeIf { completionPageReadable() }
        SideEffect {
            if (voiceForeground && lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED))
                controller.replyAdmission.surface(this@MainActivity, visibleConversation)
            else controller.replyAdmission.detach(this@MainActivity)
        }
        DisposableEffect(controller) { onDispose { controller.replyAdmission.detach(this@MainActivity) } }
        val state = chatState
        val turns = state.turns
        // PageRetainedContent supplies the same active flag to the root and this
        // local. Covered actions keep the background cursor but discard foreground
        // receipts. Keep an existing index through a cover; don't build a new one
        // just to discard it. The sidebar alone does not deactivate the page.
        val foreground = app.daiyu.android.ui.navigation.LocalPageContentActive.current
        val renderedRevealTurns = remember(TurnSnapshotKey(turns)) {
            lazy(LazyThreadSafetyMode.NONE) { indexRevealTurns(turns) }
        }
        val conversation = state.conversationKey
        val generation = editorGeneration
        val cursor = remember(conversation, generation) { backgroundCursor(conversation, generation) }
        return buildChatActions(onVisibleCompleted, if (foreground) renderedRevealTurns.value else emptyMap(),
            mediaParameters, prepareForegroundActions = foreground, cursor = cursor)
    }

    // The cursor captures a visit, not its messages or its input callbacks. Always
    // look up the latest tail, including on the first tick after an Activity pause.
    internal class BackgroundCursor(
        val readBackgroundReply: (String) -> ChatTurnUi.Assistant?,
        val onBackgroundTextAdvance: (String, Boolean) -> Unit,
    )

    private fun backgroundCursor(renderedConversation: String?, renderedEditorGeneration: Long): BackgroundCursor {
        // Hidden stream notifications intentionally defer the expensive page refresh.
        // Project just the selected live reply, once per revision, not once per tick.
        // A covered cursor advances text and workflow order. It never displays,
        // copies or publishes a detail card. Keep its headers out of the page cache.
        val playback by lazy(LazyThreadSafetyMode.NONE) { ChatTurnMapper.BackgroundTail() }
        var cachedRevision = -1L
        var cachedMessage: Message? = null
        var cachedTail: ChatTurnUi.Assistant? = null
        fun current(key: String): ChatTurnUi.Assistant? {
            if (!activityUsable() || voiceForeground && retainedPage == "chat" && !sidebarVisible ||
                selected?.id?.value != renderedConversation || editorGeneration != renderedEditorGeneration) return null
            val revision = playbackRevision
            val active = controller.activeForKey(renderedConversation)
            if (active != null && (controller.runState(active)?.pauseRequested == true || !controller.isRunUnfenced(active))) return null
            val shownTail = chatState.turns.lastOrNull() as? ChatTurnUi.Assistant ?: return null
            if (shownTail.listKey != key || shownTail.stopRequested) return null
            if (active == null || active.status != RunStatus.RUNNING) return shownTail.takeIf { it.status == RunStatus.COMPLETED }
            if (active.id.value != shownTail.ownerMessageId) return null
            if (cachedRevision != revision || active !== cachedMessage) {
                cachedTail = playback.project(active, cachedMessage, cachedTail)
                cachedMessage = active
                cachedRevision = revision
            }
            return cachedTail?.takeIf { it.listKey == key && !it.stopRequested }
        }
        return BackgroundCursor(::current) { key, reasoning ->
            if (current(key) != null) hapticsHost?.backgroundAdvance(renderedConversation, reasoning)
                ?: HapticTrace.mark(HC.BINDING_GONE)
            else HapticTrace.mark(HC.BACKGROUND_HOST_REJECTED)
        }
    }

    private fun indexRevealTurns(turns: List<ChatTurnUi>) = StreamingTurns.replies(turns)

    private fun showsReply(target: ReplyAdmissionGate.Target): Boolean =
        (shown as? StreamingMessageRows)?.matchesLive(target) ?: shown.any { target.matches(it.second) }

    internal fun buildChatActions(
        onVisibleCompleted: (Set<String>) -> Unit,
        renderedRevealTurns: Map<String, ChatTurnUi.Assistant> = indexRevealTurns(chatState.turns),
        mediaParameters: MediaParameterState? = null,
        prepareForegroundActions: Boolean = true,
        cursor: BackgroundCursor = backgroundCursor(chatState.conversationKey, editorGeneration),
    ): ChatScreenActions {
        val renderedConversation = chatState.conversationKey
        val renderedMessageOwner = selected?.id?.takeIf { it.value == renderedConversation }
        val renderedRegeneration = controller.regenerationPreview(renderedMessageOwner)
        val renderedEditorGeneration = editorGeneration
        // Do not subscribe the retained conversation to every settings push/pop. The callbacks
        // below still check the live page and revocation epoch, not this presentation snapshot.
        val actionRoute = chatActionRoute
        // The read-only window outlives the drawer. Keep its appearance until durable
        // rows actually replace it, without enabling actions against preview rows.
        val historyDisplayPreview = chatRouteSelected && displayWindow != null
        val historyActionsReadyForAppearance = displayWindow == null || historyDisplayPreview
        val renderedActionSnapshot = messageActionSnapshot?.takeIf {
            chatRouteSelected && messageActionKey?.data == controller.dataRevision &&
                it.conversationId.value == renderedConversation && messageActionKey?.matchesShown() == true
        }
        val actionSnapshot = renderedActionSnapshot.takeUnless { sidebarVisible }
        fun quoteAvailable(ignoreSidebar: Boolean = false): Boolean {
            val composer = chatState.composer
            // The drawer blocks input, not the appearance of an otherwise available quote.
            val composerAvailable = if (ignoreSidebar && (sidebarVisible || historyDisplayPreview))
                composerPageAvailable(ignoreSidebar = true) && composerProjectionCurrent(composer) && composerInputIdle()
            else composer.enabled
            return (displayWindow == null || ignoreSidebar && historyDisplayPreview) && composerAvailable && inlineMessageEditor == null &&
                currentComposerSuccessor() == null && !videoSending && !shizukuWritesBlocked && dictationDraft == null
        }
        val behindCompressionDialog = actionRoute.behindCompressionDialog
        fun renderedAppearance() = app.daiyu.android.ui.screens.chat.conversation.ChatActionAppearance(
            messageActionsEnabled = controller.messageMutationsAvailable(renderedMessageOwner, behindCompressionDialog),
            historyActionsReadOnly = historyDisplayPreview,
            // Target verification can finish after the durable rows. Keep the icon's tint,
            // but retain an empty target set until the matching snapshot actually arrives.
            regenerationTargetsPending = checkingActionTargets && renderedActionSnapshot == null && messageActionLoading?.let {
                it.conversation == renderedMessageOwner && it.editor == renderedEditorGeneration && it.data == controller.dataRevision
            } == true,
            regenerationTargetKeys = if (historyDisplayPreview) null else renderedActionSnapshot?.regenerationTargetKeys ?: emptySet(),
            messageBranchEnabled = controller.messageBranchAvailable(behindCompressionDialog) && historyActionsReadyForAppearance,
            regenerationPreparing = renderedRegeneration != null && (controlOwner == null || controller.dataBusy),
            messageSpeechEnabled = historyActionsReadyForAppearance && controller.ready,
            messageQuoteEnabled = quoteAvailable(ignoreSidebar = true),
            editingMessageKey = inlineMessageEditor?.key?.takeUnless {
                renderedRegeneration?.let { it.editedText != null && it.target == inlineMessageEditor?.target } == true
            },
        )
        // Keep the same lease transition without constructing input callbacks or
        // observing their send, draft and speech state. A drawer alone stays active.
        if (!prepareForegroundActions) {
            messageActionHost.bindCovered(actionSnapshot, renderedMessageOwner)
            return renderedAppearance().covered(cursor.readBackgroundReply, cursor.onBackgroundTextAdvance)
        }
        val dictationProjection = currentDictationProjection()
        val renderedOwner = controlOwner
        val renderedTextSend = pendingTextSend
        val renderedMediaSend = pendingComposerMedia
        val renderedSendPause = renderedMediaSend?.pauseControl ?: renderedTextSend?.ticket?.pauseControl
        val renderedPendingSendPaused = chatState.composer.pendingSendPaused
        val renderedSuccessor = currentComposerSuccessor()
        val renderedRevealOwner = controller.activeForKey(renderedConversation)
        val renderedRevealAdvance = hapticsHost?.revealAdvance(renderedConversation)
        val renderedContextEntryEpoch = actionRoute.entryEpoch
        val renderedDraftRevision = draftRevision
        val renderedInlineVisit = inlineMessageEditor?.visit
        val renderedActionVisit = messageActionVisit
        val renderedSpeechOwner = speechHost.owner
        fun mountedEditorMatches() = activityUsable() && voiceForeground && messageActionVisit === renderedActionVisit &&
            selectionReady && selected?.id?.value == renderedConversation && editorGeneration == renderedEditorGeneration &&
            inlineMessageEditor?.visit === renderedInlineVisit
        fun editorOwnerMatches() = mountedEditorMatches() && pendingTextSend == null && controller.textSendState() == null
        fun editorMatches() = editorOwnerMatches() && dataRevision == controller.dataRevision
        fun inputEditorMatches() = if (renderedSuccessor == null) editorMatches() && currentComposerSuccessor() == null
            else mountedEditorMatches() && dataRevision == controller.dataRevision && currentComposerSuccessor() === renderedSuccessor
        fun gestureOwner() = currentControlOwner()?.takeIf {
            editorMatches() && currentChatControlAvailable() && renderedOwner != null && it.id == renderedOwner.id && it.runId == renderedOwner.runId && it.conversationId == renderedOwner.conversationId
        }
        fun actionUnavailable() { toast("操作未完成，请稍后再试") }
        fun messageActionOwnerCurrent() = displayWindow == null && editorOwnerMatches() && draftRevision == renderedDraftRevision &&
            voiceForeground && retainedPage == "chat" && !sidebarVisible &&
            terminalEditor == null && !videoSending &&
            !imageHost.sending && !shizukuWritesBlocked
        val messageCallbacks = messageActionHost.bind(actionSnapshot, owner = renderedMessageOwner,
            isCurrent = { messageActionOwnerCurrent() && dataRevision == controller.dataRevision },
            isResultCurrent = ::messageActionOwnerCurrent,
            result = { outcome -> guard {
                when (outcome) {
                    is MessageActionResult.EditDraft -> {
                        outcome.target?.let { target ->
                            val key = app.daiyu.android.timeline.TimelineAnchor(target.conversationId.value,
                                target.runId.value, target.messageId.value, target.segmentIndex).listKey
                            fun edit(loaded: ChatTurnUi) {
                                val turn = loaded as? ChatTurnUi.User ?: return
                                if (!messageActionOwnerCurrent() || dataRevision != controller.dataRevision ||
                                    turn.listKey != key || actionSnapshot !== messageActionSnapshot) return
                                invalidateEditorVoice(); dictationHost.invalidate(); offlineHost.invalidate()
                                composerShortcutPick = null
                                clearInlineMessageEditor()
                                inlineMessageEditor = InlineMessageEditor(key, outcome.text, target,
                                    checkNotNull(actionSnapshot), turn.content.filterIsInstance<app.daiyu.android.ui.screens.chat.conversation.MessageContentUi.Image>(),
                                    outcome.videos, MessageEditImageDraft(target.conversationId.value,
                                        turn.content.count { it is app.daiyu.android.ui.screens.chat.conversation.MessageContentUi.Image },
                                        controller.imageAttachments, lifecycleScope,
                                        { if (activityUsable()) publishChat(rowsChanged = false) },
                                        { if (activityUsable()) toast(it) }))
                                publishChat(rowsChanged = false)
                            }
                            val current = chatState.turns.firstOrNull { it.listKey == key }
                            if (current != null) edit(current) else resolveArchivedTurn(key, ::edit)
                        }
                    }
                    is MessageActionResult.Branch -> openCommittedBranch(outcome.conversation)
                    MessageActionResult.Deleted -> {
                        messageDelete(DeleteStep.REFRESH_REQUESTED)
                        clearInlineMessageEditor(); refresh()
                    }
                    is MessageActionResult.Regenerated -> {
                        if (outcome.outcome == RegenerationSendOutcome.ACCEPTED) {
                            clearInlineMessageEditor()
                            refreshHistoryTailConversation = outcome.conversation.id
                            streamingHistoryRefresh.invalidate()
                            refresh()
                        } else if (outcome.outcome == RegenerationSendOutcome.UNKNOWN) {
                            retainUncertainMessageEdit()
                        }
                        when (outcome.outcome) {
                            RegenerationSendOutcome.ACCEPTED -> Unit
                            RegenerationSendOutcome.NOT_SENT -> {
                                if (outcome.tailCut) refreshMessageActionHistory()
                                publishChat(rowsChanged = false)
                            }
                            RegenerationSendOutcome.UNKNOWN -> {
                                refreshMessageActionHistory()
                                publishChat(rowsChanged = false)
                            }
                        }
                    }
                    is MessageActionResult.Rejected -> {
                        if (actionSnapshot == null && messageActionLoading != null) {
                            toast("正在准备消息操作，请稍后再试")
                        } else if (actionSnapshot == null) {
                            prompt = ChoicePrompt("消息操作快照不可用", listOf("重新获取消息操作", "取消"), { choice ->
                                if (choice == 0 && editorMatches() && draftRevision == renderedDraftRevision &&
                                    retainedPage == "chat" && !sidebarVisible && messageActionLoading == null) guard {
                                    messageActionSnapshot = null; messageActionKey = null; messageActionAttempted = null
                                    refreshMessageActionHistory()
                                }
                            })
                        } else toast(outcome.reason)
                    }
                    is MessageActionResult.Unknown -> {
                        retainUncertainMessageEdit()
                        refreshMessageActionHistory(); refreshUnknownBranchOutcome(); toast(outcome.reason)
                    }
                }
            } })
        fun currentChat() = editorMatches() && draftRevision == renderedDraftRevision && controller.ready &&
            !controller.dataBusy && voiceForeground && retainedPage == "chat" && !sidebarVisible
        fun pickMenuReference(tree: Boolean, checkContextEpoch: Boolean) {
            if (!currentChat()) referenceTrace(tree, EntryPhase.MENU_BLOCKED, chatReferenceBlocker() ?: EntryReason.STALE_EDITOR)
            else if (checkContextEpoch && renderedContextEntryEpoch != contextManagementEntryEpoch)
                referenceTrace(tree, EntryPhase.MENU_BLOCKED, EntryReason.ENTRY_CHANGED)
            else pickChatReference(tree)
        }
        fun guardMenuAction(action: ChatMenuAction, run: () -> Unit) {
            val tree = when (action) {
                ChatMenuAction.ATTACH_FILE -> false
                ChatMenuAction.ATTACH_FOLDER -> true
                else -> return guard(action = run)
            }
            if (!activityUsable()) referenceTrace(tree, EntryPhase.MENU_BLOCKED, EntryReason.ACTIVITY_UNUSABLE)
            guard(onDataBusy = { referenceTrace(tree, EntryPhase.MENU_BLOCKED, EntryReason.CONTROLLER_BUSY) }, action = run)
        }
        fun currentComposerTools() = currentChat() || (
            chatState.composer.toolsAvailableDuringSend && composerPageAvailable() && activityUsable() && voiceForeground &&
                retainedPage == "chat" && !controller.dataBusy && dataRevision == controller.dataRevision &&
                selected?.id?.value == renderedConversation && editorGeneration == renderedEditorGeneration &&
                draftRevision == renderedDraftRevision && inlineMessageEditor?.visit === renderedInlineVisit &&
                messageActionVisit === renderedActionVisit)
        fun requestDictation(startupTrace: DictationStartupTrace?) {
            if (!VoiceSettingsPreferences(applicationContext).enabled("input")) { toast("请先在语音设置中启用语音输入"); return }
            if (editorMatches() && terminalEditor == null && !videoSending &&
                draftRevision == renderedDraftRevision && voiceForeground &&
                retainedPage == "chat" && !sidebarVisible &&
                controller.ready && !controller.dataBusy && !imageHost.sending && !shizukuWritesBlocked) {
                run {
                    val target = DictationDraftTarget(selected?.id?.value, editorGeneration, draftRevision)
                    val config = try { voiceRuntime.snapshot() } catch (_: Exception) { null }
                    when (config?.dictation) {
                        "SYSTEM" -> {
                            if (offlineSpeechReady()) startOfflineDictation(startupTrace)
                            else voiceConfigurationToast("请先下载离线语音包")
                        }
                        "DOUBAO" -> {
                            val ownedTarget = remoteVoice.dictationTarget?.takeIf(::voiceEditorCurrent)
                            if (ownedTarget != null) remoteVoice.dictate(ownedTarget)
                            else {
                                revokeUniversalVoice(); invalidatePreparedSpeech(); dictationHost.invalidate(); offlineHost.invalidate()
                                captureDictationDraft(target); remoteVoice.dictate(target, startupTrace)
                            }
                        }
                        else -> toast("听写未配置或凭据不可用，请打开语音设置")
                    }
                }
            }
        }
        fun openContextPage() {
            val conversation = selected
            if (editorMatches() && voiceForeground && retainedPage == "chat" && !sidebarVisible &&
                renderedContextEntryEpoch != null && renderedContextEntryEpoch == contextManagementEntryEpoch && conversation != null &&
                !renderedConversation.isNullOrBlank() && conversation.id.value == renderedConversation &&
                editorGeneration == renderedEditorGeneration) {
                val owner = ContextManagementOwner(conversation.id, renderedContextEntryEpoch)
                val adapter = controller.openContextManagement(owner)
                if (adapter == null) toast("当前有任务正在准备或运行，请稍后再试")
                else {
                    if (manualCompressionSeed == null) loadManualCompression()
                    retainedPage = "context-management"
                    contextManagementPage = ContextManagementPage(conversation.id, renderedEditorGeneration)
                    contextManagementVisit = ContextManagementVisit(owner, adapter)
                }
            }
        }
        val appearance = renderedAppearance()
        val renderedSpeed = confirmedGptSpeed
        val renderedSpeedConversation = selected?.id?.value
        // Target matching expands the exact message sources. Never cache the
        // result across bindings or treat background progress as a painted row.
        val replyTarget = controller.replyAdmission.displayTarget()?.takeIf { target ->
            target.conversation.value == renderedConversation && showsReply(target)
        }
        val replyTurns = if (replyTarget == null) emptyList() else
            StreamingTurns.repliesFor(renderedRevealTurns, replyTarget.message.value)
        val replyKeys: Set<String> = if (replyTurns.isEmpty()) emptySet() else replyTurns.mapTo(linkedSetOf()) { it.listKey }
        return ChatScreenActions(
        replyAdmissionRevision = replyTarget?.revision,
        replyAdmissionKeys = replyKeys,
        workflowClosingKeys = if (replyTarget?.closeWorkflow == true) {
            setOfNotNull(replyTurns.lastOrNull { it.workProcess != null }?.listKey)
        } else emptySet(),
        onReplyAdmissionReady = { revision ->
            if (replyTarget != null && revision == replyTarget.revision &&
                selected?.id == replyTarget.conversation && editorGeneration == renderedEditorGeneration &&
                showsReply(replyTarget) && controller.replyAdmission.complete(revision))
                publishChat(rowsChanged = false)
        },
        messageActionsEnabled = appearance.messageActionsEnabled,
        historyActionsReadOnly = appearance.historyActionsReadOnly,
        regenerationTargetsPending = appearance.regenerationTargetsPending,
        regenerationTargetKeys = appearance.regenerationTargetKeys,
        messageBranchEnabled = appearance.messageBranchEnabled,
        regenerationPreparing = appearance.regenerationPreparing,
        messageSpeechEnabled = appearance.messageSpeechEnabled,
        messageQuoteEnabled = appearance.messageQuoteEnabled,
        messageActionsCovered = !chatRouteSelected || sidebarVisible,
        onOpenWorkspace = { if (currentChat()) openConversationWorkspace() },
        onReferenceShortcut = { trigger, expected ->
            if (editorMatches() && inlineMessageEditor == null && chatState.composer.enabled && draft == expected)
                openComposerShortcut(trigger, expected)
        },
        onCycleGptSpeed = { cycleChatGptSpeed(renderedSpeed, renderedSpeedConversation) },
        onVisibleCompleted = onVisibleCompleted,
        hasCompletionToRead = onVisibleCompleted !== noCompletionToRead,
        onVisibleTextAdvance = { key ->
            val active = controller.activeForKey(renderedConversation)
            val turn = renderedRevealTurns[key]
            val live = active != null && renderedRevealOwner != null && active.id == renderedRevealOwner.id &&
                active.runId == renderedRevealOwner.runId && active.conversationId == renderedRevealOwner.conversationId &&
                active.id.value == turn?.ownerMessageId && active.status == RunStatus.RUNNING && controller.isRunUnfenced(active)
            if (activityUsable() && voiceForeground && retainedPage == "chat" && !sidebarVisible &&
                selected?.id?.value == renderedConversation && editorGeneration == renderedEditorGeneration &&
                turn != null && live) {
                HapticTrace.mark(if (renderedRevealAdvance == null) HC.BINDING_GONE else HC.HOST_FORWARD)
                renderedRevealAdvance?.invoke()
            } else HapticTrace.mark(HC.HOST_REJECT)
        },
        onVisibleToolCard = { key, callId ->
            val active = controller.activeForKey(renderedConversation)
            val turn = renderedRevealTurns[key]
            val accepted = if (activityUsable() && voiceForeground && retainedPage == "chat" && !sidebarVisible &&
                selected?.id?.value == renderedConversation && editorGeneration == renderedEditorGeneration &&
                active != null && renderedRevealOwner != null && active.id == renderedRevealOwner.id && active.runId == renderedRevealOwner.runId &&
                active.conversationId.value == renderedConversation && active.id.value == turn?.ownerMessageId &&
                active.status == RunStatus.RUNNING && controller.isRunUnfenced(active)) {
                hapticsHost?.toolCardDrawn(renderedConversation, active.runId.value, active.id.value, callId) == true
            } else false
            HapticTrace.mark(if (accepted) HC.TOOL_CARD_PAINT_ACCEPTED else HC.TOOL_CARD_PAINT_REJECTED)
            accepted
        },
        onTerminalTextAdvance = { key ->
            val tail = chatState.turns.lastOrNull() as? ChatTurnUi.Assistant
            if (tail != null && tail.listKey == key && tail.status == RunStatus.COMPLETED && !tail.stopRequested &&
                controller.activeForKey(renderedConversation) == null && activityUsable() && voiceForeground && retainedPage == "chat" && !sidebarVisible &&
                selected?.id?.value == renderedConversation && editorGeneration == renderedEditorGeneration) {
                HapticTrace.mark(if (renderedRevealAdvance == null) HC.BINDING_GONE else HC.HOST_FORWARD)
                renderedRevealAdvance?.invoke()
            } else HapticTrace.mark(HC.HOST_REJECT)
        },
        readBackgroundReply = cursor.readBackgroundReply,
        onBackgroundTextAdvance = cursor.onBackgroundTextAdvance,
        onInteractiveModeChange = { enabled -> if (currentChat()) controller.interactiveMode.setEnabled(enabled) },
        onMore = { if (currentChat()) {
            refreshAutomaticCompression()
            if (manualCompressionSeed == null) loadManualCompression()
        } },
        onVoiceLongPress = { admitVoiceModePicker() && currentComposerTools() },
        onVoice = voice@{
            // A retained call picture wins over mode/settings/preflight, even after remote termination.
            if (!activityUsable() || !voiceForeground || retainedPage != "chat" || sidebarVisible ||
                selected?.id?.value != renderedConversation) return@voice
            val ordinaryCall = voiceCallPresentation.state
            if (ordinaryCall != null) {
                if (ordinaryCall.presentation != DoubaoCallPresentation.CLOSING) closeVoiceCall(ordinaryCall.sessionKey)
                return@voice
            }
            val shownCall = doubaoCallPresentation.state
            when (callEntryAction(shownCall != null, shownCall?.presentation == DoubaoCallPresentation.CLOSING)) {
                CallEntryAction.HANG_UP -> { closeDoubaoCall(shownCall!!.sessionKey); return@voice }
                CallEntryAction.IGNORE_CLOSING -> return@voice
                CallEntryAction.START -> Unit
            }
            val feature = when (voiceEntryMode) {
                ChatMenuAction.VOICE_INPUT -> "input"
                ChatMenuAction.VOICE_DOUBAO -> "realtime"
                else -> "conversation"
            }
            if (!VoiceSettingsPreferences(applicationContext).enabled(feature)) return@voice
            if (!currentChat()) return@voice
            if (!admitVoiceModePicker()) return@voice
            val dictationStartup = if (voiceEntryMode == ChatMenuAction.VOICE_INPUT) DictationStartupTrace.begin() else null
            chatVoiceConfigurationProblem(voiceEntryMode)?.let { voiceConfigurationToast(it); return@voice }
            when (voiceEntryMode) {
                ChatMenuAction.VOICE_INPUT -> requestDictation(dictationStartup)
                ChatMenuAction.VOICE_DOUBAO -> if (currentChat() && requireCallOverlayPermission()) {
                    stopCascadeVoice(); invalidateConfiguredVoice(); dictationHost.invalidate(); offlineHost.invalidate()
                    speechHost.stop(speechHost.owner)
                    ensureVoiceCallService { ready ->
                        if (ready && android.provider.Settings.canDrawOverlays(applicationContext) && currentChat() &&
                            selected?.id?.value == renderedConversation && editorGeneration == renderedEditorGeneration && admitVoiceModePicker()) {
                            remoteVoice.startDuplex(conversationId = renderedConversation) {
                                activityUsable() && (voiceForeground || voiceCallServiceReady) && microphoneGranted()
                            }
                            refreshVoiceCallService()
                        } else { refreshVoiceCallService(); voiceConfigurationToast("后台通话服务未启动") }
                    }
                }
                else -> if (currentChat()) {
                    val config = voiceRuntime.conversationConfiguration.value
                    if (config != null) startUniversalVoice(
                        VoiceControlProfile("${config.revision}:configured", 0, "语音对话"), VoiceControlLimits())
                }
            }
        },
        onRegenerate = regenerate@{ id ->
            regenerationTrace(RuntimeDiagnostics.Code.REGEN_TAP)
            if (!controller.messageMutationsAvailable(renderedMessageOwner)) {
                regenerationTrace(RuntimeDiagnostics.Code.REGEN_BUSY)
                return@regenerate
            }
            if (prompt != null) {
                regenerationTrace(HC.REGEN_PROMPT_BLOCKED)
                return@regenerate
            }
            if (!messageActionOwnerCurrent()) {
                regenerationTrace(HC.REGEN_OWNER_CHANGED)
                return@regenerate
            }
            if (actionSnapshot == null || actionSnapshot !== messageActionSnapshot) {
                regenerationTrace(HC.REGEN_SNAPSHOT_CHANGED)
                return@regenerate
            }
            val firstSourceKey = chatState.turns.firstOrNull { it.matchesKey(id) }?.listKey ?: id
            val target = actionSnapshot.renderedTargets[firstSourceKey] ?: actionSnapshot.targets[firstSourceKey]
            if (target?.role != Message.ASSISTANT_ROLE || target.branchPrefixSize != null) {
                regenerationTrace(HC.REGEN_NO_TARGET)
                return@regenerate
            }
            prompt = ConfirmPrompt("重新生成将删除后续所有消息", "", "确认",
                action = confirm@{
                    regenerationTrace(HC.REGEN_CONFIRM_DISPATCH)
                    if (!messageActionOwnerCurrent()) {
                        regenerationTrace(HC.REGEN_OWNER_CHANGED)
                        return@confirm
                    }
                    val stale = when {
                        actionSnapshot !== messageActionSnapshot -> HC.REGEN_SNAPSHOT_CHANGED
                        dataRevision != controller.dataRevision || messageActionKey?.data != controller.dataRevision -> HC.REGEN_REVISION_CHANGED
                        else -> null
                    }
                    if (stale != null) {
                        regenerationTrace(stale)
                        toast("消息已更新，请重新确认要生成的回复")
                        return@confirm
                    }
                    messageCallbacks.onConfirmRegenerate(firstSourceKey)
                    if (controller.regenerationPreview(renderedMessageOwner) != null) {
                        publishChat(rowsChanged = false)
                        regenerationTrace(HC.REGEN_PREVIEW_PUBLISHED)
                    } else regenerationTrace(HC.REGEN_NO_PREVIEW)
                }, showCloseButton = false, regenerationAppearance = true)
            regenerationTrace(HC.REGEN_PROMPT_CREATED)
        }, onSpeak = speak@{ id ->
            if (displayWindow != null || !activityUsable() || !voiceForeground || retainedPage != "chat" || sidebarVisible ||
                speechHost.owner != renderedSpeechOwner || selected?.id?.value != renderedConversation ||
                editorGeneration != renderedEditorGeneration) return@speak
            val playback = speechHost.state.value
            if (playback.owner == renderedSpeechOwner && playback.requestId == id && voiceHostIsActive(playback)) {
                invalidatePreparedSpeech()
                speechHost.stop(renderedSpeechOwner, id)
            } else if (editorMatches() && controller.ready && !controller.dataBusy) {
                // Resolve the current reply prose, never a captured stream/tool payload.
                val text = voiceHostText(chatState.turns, id)
                if (text != null) requestConfiguredSpeech(renderedSpeechOwner, id, text)
                else resolveArchivedTurn(id) { turn ->
                    if (editorMatches() && displayWindow == null && speechHost.owner == renderedSpeechOwner &&
                        playback === speechHost.state.value) voiceHostText(listOf(turn), id)?.let {
                        requestConfiguredSpeech(renderedSpeechOwner, id, it)
                    }
                }
            }
        },
        onQuote = quote@{ id ->
            if (!currentChat() || !quoteAvailable() || chatState.composer.text != draft) return@quote
            fun insertQuote(turn: ChatTurnUi) {
                if (!currentChat() || !quoteAvailable() || chatState.composer.text != draft) return
                val snapshot = turn.locatedMessageQuote()
                if (snapshot == null) {
                    toast("这条消息没有可引用的内容")
                    return
                }
                val next = ComposerReferences(draft).withQuote(snapshot)
                if (next == draft) toast("已引用这条消息") else updateDraft(next)
            }
            val turn = chatState.turns.firstOrNull { it.matchesKey(id) }
            if (turn != null) insertQuote(turn) else resolveArchivedTurn(id, ::insertQuote)
        },
        onBranch = branch@{ id ->
            if (!controller.messageBranchAvailable() || !editorMatches() || !voiceForeground ||
                retainedPage != "chat" || sidebarVisible || displayWindow != null) return@branch
            val exactTarget = actionSnapshot?.let { it.renderedTargets[id] ?: it.targets[id] }
            if (exactTarget != null && controller.messageMutationsAvailable(renderedMessageOwner)) messageCallbacks.onBranch(id)
            else {
                val owner = selected?.id ?: return@branch
                val rows = shown.map { it.second }
                fun branchOwnerCurrent() = editorOwnerMatches() && activityUsable() && selectionReady &&
                    selected?.id == owner && messageActionVisit === renderedActionVisit &&
                    editorGeneration == renderedEditorGeneration && draftRevision == renderedDraftRevision &&
                    inlineMessageEditor?.visit === renderedInlineVisit && retainedPage == "chat" &&
                    !sidebarVisible && voiceForeground && displayWindow == null
                val admitted = controller.loadMessageBranchSnapshot(owner) { snapshot ->
                    if (!branchOwnerCurrent()) return@loadMessageBranchSnapshot
                    if (snapshot == null) {
                        toast("无法读取分支来源，请稍后再试")
                        return@loadMessageBranchSnapshot
                    }
                    val target = snapshot.renderedTargets[id] ?: snapshot.targets[id]
                    if (target == null) {
                        // A live supplement may be displayed but still belong to the mutable run.
                        // Do not redirect this click to another message or fabricate a branch target.
                        toast("这条消息不在可分支的已保存历史中，请选择更早的消息或等当前运行结束")
                        return@loadMessageBranchSnapshot
                    }
                    if (!snapshot.matchesRendered(rows.filter { it.id.value in snapshot.rowRevisions })) {
                        toast("分支来源消息已变化，请重新选择")
                        return@loadMessageBranchSnapshot
                    }
                    messageActionHost.bind(snapshot, isCurrent = ::branchOwnerCurrent,
                        result = { outcome -> guard {
                            when (outcome) {
                                is MessageActionResult.Branch -> openCommittedBranch(outcome.conversation)
                                is MessageActionResult.Unknown -> { refreshUnknownBranchOutcome(); toast(outcome.reason) }
                                is MessageActionResult.Rejected -> toast(outcome.reason)
                                else -> Unit
                            }
                        } }).onBranch(id)
                }
                if (!admitted) toast("暂时不能读取分支来源，请稍后再试")
            }
        }, onEditUser = messageCallbacks.onEditUser,
        editingMessageKey = appearance.editingMessageKey,
        onCancelMessageEdit = { if (currentChat() && editorMatches() && renderedInlineVisit != null &&
            inlineMessageEditor?.visit === renderedInlineVisit) {
            clearInlineMessageEditor(); publishChat(rowsChanged = false)
        } },
        onDeleteTurn = delete@{ id ->
            messageDelete(DeleteStep.TAP)
            if (!messageActionOwnerCurrent()) {
                messageDelete(DeleteStep.OWNER_CHANGED)
                return@delete
            }
            if (!controller.messageMutationsAvailable(renderedMessageOwner)) {
                messageDelete(DeleteStep.MUTATION_BUSY)
                return@delete
            }
            if (actionSnapshot == null) messageDelete(DeleteStep.SNAPSHOT_ABSENT)
            val firstSourceKey = chatState.turns.firstOrNull { it.matchesKey(id) }?.listKey ?: id
            prompt = ConfirmPrompt("删除这条消息及后面的内容？", "", "删除", true,
                action = {
                    messageDelete(DeleteStep.CONFIRM_DISPATCH)
                    messageCallbacks.onDeleteTurn(firstSourceKey)
                }, showCloseButton = false, deletionAppearance = true, messageDeletion = true)
            messageDelete(DeleteStep.PROMPT_CREATED)
        }, onRetryStep = messageCallbacks.onRetryStep,
        onOpenSidebar = { openSidebar() }, onTextChange = { text -> if (inputEditorMatches() && currentDictationProjection() == null) {
            val editor = inlineMessageEditor
            if (renderedSuccessor != null) {
                editComposerSuccessor(renderedSuccessor, text, text.length, text.length)
            } else if (editor == null) updateDraft(text)
            else if (!controller.dataBusy) {
                inlineMessageEditor = editor.copy(text = text); publishChat(rowsChanged = false)
            }
        } },
        onProjectedDraftEdit = { expected, next, start, end ->
            val editor = inlineMessageEditor
            if (renderedSuccessor != null) {
                inputEditorMatches() && renderedSuccessor.text.orEmpty() == expected &&
                    editComposerSuccessor(renderedSuccessor, next, start, end)
            } else if (!inputEditorMatches() || controller.dataBusy || renderedDraftRevision != draftRevision ||
                currentDictationProjection() != dictationProjection ||
                (dictationProjection?.text ?: editor?.text ?: draft) != expected) false
            else if (dictationProjection != null) {
                if (next == expected) {
                    if (start != dictationProjection.cursor || end != dictationProjection.cursor) {
                        invalidateEditorVoice(); dictationHost.invalidate(); offlineHost.invalidate()
                        selectionStart = start.coerceIn(0, draft.length)
                        selectionEnd = end.coerceIn(0, draft.length)
                        publishChat(rowsChanged = false)
                    }
                    true
                } else {
                    invalidateEditorVoice(); dictationHost.invalidate(); offlineHost.invalidate()
                    updateDraft(next)
                    if (draft != next) false else {
                        selectionStart = start.coerceIn(0, next.length)
                        selectionEnd = end.coerceIn(0, next.length)
                        publishChat(rowsChanged = false)
                        true
                    }
                }
            }
            else if (editor != null) {
                inlineMessageEditor = editor.copy(text = next, selectionStart = start.coerceIn(0, next.length),
                    selectionEnd = end.coerceIn(0, next.length))
                publishChat(rowsChanged = false)
                true
            } else {
                updateDraft(next)
                if (draft != next) false else {
                    if (selectionStart != start || selectionEnd != end) {
                        offlineHost.invalidate()
                        if (dictationDraft != null) { dictationHost.invalidate(); invalidateEditorVoice() }
                    }
                    selectionStart = start.coerceIn(0, next.length)
                    selectionEnd = end.coerceIn(0, next.length)
                    publishChat(rowsChanged = false)
                    true
                }
            }
        },
        onSelectionChange = { start, end ->
            val editor = inlineMessageEditor
            if (renderedSuccessor != null && inputEditorMatches()) {
                editComposerSuccessor(renderedSuccessor, renderedSuccessor.text.orEmpty(), start, end)
            } else if (editorMatches() && currentDictationProjection() == null && editor != null && !controller.dataBusy) {
                inlineMessageEditor = editor.copy(selectionStart = start.coerceIn(0, editor.text.length),
                    selectionEnd = end.coerceIn(0, editor.text.length))
                publishChat(rowsChanged = false)
            } else if (inputEditorMatches() && currentDictationProjection() == null && voiceForeground && retainedPage == "chat" && !sidebarVisible &&
                chatState.composer.enabled && !imageHost.sending && (selectionStart != start || selectionEnd != end)) {
                offlineHost.invalidate()
                if (dictationDraft != null) { dictationHost.invalidate(); invalidateEditorVoice() }
                if (BuildConfig.DEBUG && selectionStart != selectionEnd && start == end) {
                    android.util.Log.d("DaiyuSelection", "collapse host=${System.identityHashCode(this)} " +
                        "editor=$editorGeneration lifecycle=${lifecycle.currentState} " +
                        "windowFocused=${window.decorView.hasWindowFocus()} " +
                        "old=($selectionStart,$selectionEnd) next=($start,$end)",
                        Throwable("selection-collapse-origin"))
                }
                selectionStart = start; selectionEnd = end
                chatState = chatState.copy(composer = chatState.composer.copy(
                    selectionStart = start, selectionEnd = end))
            }
        },
        onCompressionSendBlocked = { toast("正在压缩上下文") },
        onSend = send@{ text ->
            if (!currentChat()) return@send
            if (compressionSendBlocked()) return@send
            if (currentDictationProjection() != null) return@send
            val editor = inlineMessageEditor
            if (editor != null) {
                if (currentChat() && editorMatches() && !controller.dataBusy && text == editor.text && editor.canSubmit && !editReferencePending(editor) &&
                    editor.target == (actionSnapshot?.renderedTargets?.get(editor.key) ?: actionSnapshot?.targets?.get(editor.key))) {
                    val added = editor.additions.ready
                    messageCallbacks.onSaveEditMedia(editor.key, text, added, editor.retainedImages, editor.videos)
                    controller.regenerationPreview(editor.target.conversationId)?.takeIf { it.target == editor.target && it.editedText == text }?.let { preview ->
                        val originals = editor.images + editor.videos.map { reference ->
                            MessageContentUi.Video(MessageVideoUi(
                                app.daiyu.android.media.video.MessageVideoOwner(editor.target.conversationId.value, editor.target.messageId.value),
                                reference))
                        }
                        if (originals.isNotEmpty() || added.isNotEmpty()) {
                            submittedEditMedia = preview.key to ChatEditPreviewMedia(originals, added, editor.additions.loader)
                        }
                        publishChat(rowsChanged = false)
                    }
                }
                return@send
            }
            val output = mediaParameters?.let { if (it.ready) it.confirmed else return@send }
            if (editorMatches() && terminalEditor == null && !mcpPreparing && mcpApproval == null && text == draft && pendingTextSend == null && !shizukuWritesBlocked) guard {
            invalidateEditorVoice()
            dictationHost.invalidate()
            offlineHost.invalidate()
            cancelShizukuEditor()
            cancelBrowserEditor()
            if (pendingComposerMedia != null) return@guard
            if (imageHost.hasAttachments || videoHost.state.items.isNotEmpty()) {
                stopCascadeVoice()
                startComposerMedia(text, output = output)
            } else if (videoComposerControls?.blocked != true && !imageHost.busy && !videoSending) sendDraft(text, output = output)
        } },
        onEditQueuedSupplement = { id ->
            editQueuedSupplement(MessageId(id)) { currentChat() && quoteAvailable() }
        },
        onCancelQueuedSupplement = { id ->
            if (currentChat()) guard {
                selected?.id?.let { conversation ->
                    if (controller.cancelQueuedSupplement(conversation, MessageId(id))) {
                        queuedSupplementEntrances.remove(id)
                        queuedSupplementThumbnails.remove(id)
                    } else toast("消息可能已发出，无法取消")
                    publishChat()
                }
            }
        },
        onSupplement = supplement@{ text ->
            if (!currentChat()) return@supplement false
            if (currentDictationProjection() != null) return@supplement false
            var queued = false
            if (editorMatches() && text == draft && !imageHost.sending && !shizukuWritesBlocked) guard {
                offlineHost.invalidate()
                queued = pendingComposerMedia == null && gestureOwner()?.let { owner ->
                    if (imageHost.hasAttachments || videoHost.state.items.isNotEmpty()) startComposerMedia(text, owner)
                    else submitSupplement(owner, text)
                } == true
            }
            queued
        },
        onCancelSend = { renderedTextSend?.let(::cancelPendingTextSend) },
        onTogglePendingSend = {
            if (renderedPendingSendPaused != null && currentChatControlAvailable() && activityUsable() &&
                selectionReady && !controller.dataBusy && dataRevision == controller.dataRevision &&
                selected?.id?.value == renderedConversation && editorGeneration == renderedEditorGeneration &&
                pendingTextSend === renderedTextSend && pendingComposerMedia === renderedMediaSend &&
                chatState.composer.pendingSendPaused == renderedPendingSendPaused) {
                val paused = !renderedPendingSendPaused
                if (renderedSendPause != null) {
                    if (controller.setComposerSendPaused(renderedSendPause, paused)) publishChat(rowsChanged = false)
                } else if (renderedMediaSend?.appendTo != null || chatState.composer.supplementPending) {
                    gestureOwner()?.let { owner ->
                        if (if (paused) controller.pause(owner) else controller.resume(owner)) refresh()
                    }
                }
            }
        },
        onPauseRegeneration = {
            if (renderedRegeneration != null && editorOwnerMatches() && currentChatControlAvailable()) {
                if (controller.pauseRegeneration(renderedRegeneration)) publishChat(rowsChanged = false)
            }
        },
        onPrimaryTap = { guard {
            gestureOwner()?.let { owner -> controller.runState(owner)?.let { state ->
                val accepted = if (state.pauseRequested) controller.resume(owner) else controller.pause(owner)
                if (accepted) refresh()
            } }
        } },
        onPrimaryLongPress = { guard { gestureOwner()?.let { owner -> controller.stopMain(owner); refresh() } } },
        onControlPress = {
            controlTouchGeneration++; controlTouchActive = true; controlTouchOwner = controlOwner
        },
        onControlRelease = {
            val generation = controlTouchGeneration
            window.decorView.post { if (controlTouchGeneration == generation) { controlTouchActive = false; controlTouchOwner = null } }
        },
        onModelClick = { guard { if (currentComposerTools()) openChatModels() } },
        onReasoningClick = { if (currentComposerTools()) thinkingPicker = true },
        onAssistantClick = { if (currentComposerTools()) openAssistantPicker() }, onCopy = { id -> copyMessage(id) },
        onMenuAction = { action -> guardMenuAction(action) {
            if (action == ChatMenuAction.ATTACH_FILE || action == ChatMenuAction.ATTACH_FOLDER) {
                pickMenuReference(action == ChatMenuAction.ATTACH_FOLDER, checkContextEpoch = inlineMessageEditor == null)
            } else if (inlineMessageEditor != null) {
                if (currentChat()) when (action) {
                    ChatMenuAction.ATTACH_IMAGE -> pickEditImages()
                    ChatMenuAction.ATTACH_VIDEO -> toast("编辑时暂不支持新增视频；已有视频会保留，重新上传时单独确认")
                    else -> Unit
                }
            } else when (action) {
            ChatMenuAction.ATTACH_IMAGE -> {
                if (editorMatches()) {
                    pickImages()
                }
            }
            ChatMenuAction.ATTACH_VIDEO -> {
                if (currentChat() && pendingComposerMedia == null && renderedContextEntryEpoch == contextManagementEntryEpoch &&
                    videoComposerAvailable() && !videoSending && !videoHost.state.fenced) {
                    cancelShizukuEditor(); cancelBrowserEditor(); cancelGenerationEditor()
                    videoPickEntry = VideoPickEntry(ChatController.TextSendOwner(selected?.id, editorGeneration, draftRevision),
                        contextManagementEntryEpoch)
                }
            }
            ChatMenuAction.ATTACH_FILE, ChatMenuAction.ATTACH_FOLDER -> Unit
            ChatMenuAction.SCREEN_CONTROL -> if (currentChat()) controller.cycleScreenControl(selected?.id)
            ChatMenuAction.INTERACTIVE_MODE -> if (currentChat())
                controller.interactiveMode.cycle(selected?.id?.value)
            ChatMenuAction.CONTEXT_STATS -> if (currentChat()) usageVisit = UsageVisit(Any(), selected?.id)
            ChatMenuAction.COMPRESS_CONTEXT -> openContextPage()
            ChatMenuAction.AUTO_COMPRESS -> if (currentChat()) toggleAutomaticCompression()
            ChatMenuAction.VOICE_INPUT, ChatMenuAction.VOICE_CHAT, ChatMenuAction.VOICE_DOUBAO -> if (currentComposerTools() &&
                VoiceSettingsPreferences(applicationContext).enabled(when (action) {
                    ChatMenuAction.VOICE_INPUT -> "input"; ChatMenuAction.VOICE_DOUBAO -> "realtime"; else -> "conversation"
                })) {
                // A previously opened picker must not switch modes after a call has appeared.
                if (admitVoiceModePicker()) {
                    if (voiceEntryPreferences.edit().putString("mode", action.name).commit()) voiceEntryMode = action
                    else toast("语音入口保存失败")
                }
            }
            ChatMenuAction.NEW_CHAT -> if (currentChat()) createNewConversation()
            ChatMenuAction.RENAME -> selected?.let { conversation ->
                editConversation(conversation.id.value, false)
            }
            ChatMenuAction.SUB_AGENT -> if (currentChat()) childStatusVisit = Any() to selected?.id?.value
            ChatMenuAction.COLLABORATION -> { collaborationOwner = selected?.id?.value; collaborationVisible = true }
            ChatMenuAction.LOAD_EARLIER -> if (currentChat()) jumpToHistoryStart()
            ChatMenuAction.LOCATE_USER -> chooseUserMessage()
            ChatMenuAction.BOTTOM -> jumpToBottom()
            ChatMenuAction.SEARCH -> if (currentChat()) openSearch("history-search")
            ChatMenuAction.SETTINGS -> retainedPage = "settings"
            ChatMenuAction.BROWSER_TOOLS -> if (currentChat()) openBrowserApproval()
            ChatMenuAction.GUI_TOOLS -> if (currentChat()) openGuiPreparation()
            ChatMenuAction.MCP_TOOLS -> if (currentChat()) openMcpApproval()
            ChatMenuAction.TERMINAL_TOOLS -> if (currentChat() && draft.isNotBlank() && controller.active == null) {
                cancelBrowserEditor(); cancelShizukuEditor(); dictationHost.invalidate()
                terminalEditor = TerminalEditor(selected, terminalDraft())
            }
            ChatMenuAction.GENERATE_IMAGE -> if (currentChat()) openGenerationApproval(app.daiyu.android.model.generation.GenerationKind.IMAGE)
            ChatMenuAction.GENERATE_VIDEO -> if (currentChat()) openGenerationApproval(app.daiyu.android.model.generation.GenerationKind.VIDEO)
            ChatMenuAction.GENERATION_SETTINGS -> if (currentChat()) openGenerationSettings()
            ChatMenuAction.OPEN_TERMINAL -> openTerminal()
            ChatMenuAction.OPEN_BROWSER -> if (currentChat() && renderedContextEntryEpoch == contextManagementEntryEpoch) openBrowserVisualPage()
            ChatMenuAction.OPEN_WORKSPACE -> if (currentChat()) openLinuxSettings(filesOnly = true)
            ChatMenuAction.CONVERSATION_ID -> selected?.let {
                (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("会话 ID", it.id.value))
            }
            else -> actionUnavailable()
        } } },
        )
    }

    private fun admitVoiceModePicker(): Boolean {
        val admitted = voiceModePickerAdmitted(doubaoCallPresentation.state != null || voiceCallPresentation.state != null,
            voiceCallStarting != null || voiceCallConversation != null || remoteVoice.duplexActive ||
                (universalVoiceDelegate.isInitialized() && universalVoice.state.value.active))
        if (!admitted) voiceConfigurationToast("请先挂断")
        return admitted
    }

    private var floatingCallAnchor: DoubaoCallAnchor? = null
    private var floatingCallMotionKey: Long? = null
    private var floatingCallButtonMotion by mutableStateOf<DoubaoCallMotionState?>(null)
    private val floatingCallDelegate = lazy {
        VoiceCallFloatingWindow(applicationContext, onUnavailable = {
            if (!floatingCallClosed && shownVoiceCall() != null) {
                invalidateConfiguredVoice()
                voiceConfigurationToast("悬浮窗权限已关闭，通话已结束")
            }
        })
    }
    private val floatingCall get() = floatingCallDelegate.value
    private var floatingCallClosed = false
    private var pendingFloatingCallAction: Pair<Long, () -> Unit>? = null

    private fun refreshFloatingCall() {
        if (floatingCallClosed) return
        val shown = shownVoiceCall()
        if (shown != null && activityUsable()) {
            val actions = if (voiceCallPresentation.state != null) voiceCallActions() else doubaoCallActions()
            if (floatingCallMotionKey != shown.sessionKey) {
                floatingCallMotionKey = shown.sessionKey
                floatingCallButtonMotion = DoubaoCallMotionState()
            }
            if (!floatingCall.update(shown, actions, floatingCallAnchor, floatingCallButtonMotion,
                    inApp = voiceForeground) && shown.presentation != DoubaoCallPresentation.CLOSING) {
                invalidateConfiguredVoice()
                voiceConfigurationToast("通话悬浮窗不可用，请检查悬浮窗权限")
            }
        } else if (floatingCallDelegate.isInitialized()) floatingCall.dismiss()
    }

    private fun returnToVoiceCall(key: Long, action: () -> Unit) {
        if (!floatingCall.isShowing(key)) return
        if (voiceForeground) {
            sidebarVisible = false
            retainedPage = "chat"
            action()
        } else {
            pendingFloatingCallAction = key to action
            try {
                startActivity(android.content.Intent(this, MainActivity::class.java)
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP))
            } catch (_: RuntimeException) {
                pendingFloatingCallAction = null
                voiceConfigurationToast("请返回代鱼调整通话设置")
            }
        }
    }

    private fun shownVoiceCall(): DoubaoCallUi? = voiceCallPresentation.state ?: doubaoCallPresentation.state

    private fun closeVoiceCall(key: Long) {
        if (voiceCallPresentation.beginClose(key, SystemClock.elapsedRealtime())) {
            if (pendingFloatingCallAction?.first == key) pendingFloatingCallAction = null
            if (universalVoiceDelegate.isInitialized()) universalVoice.state.value.permitId?.let(universalVoice::stop)
            if (voiceCallModelPicker) dismissChatModels()
            clearVoiceCallConversation()
            refreshVoiceCallService()
            publishChat()
        }
    }

    private fun voiceCallActions(): DoubaoCallActions {
        val shown = voiceCallPresentation.state ?: return DoubaoCallActions()
        val key = shown.sessionKey
        fun current() = activityUsable() &&
            (voiceCallServiceReady || shown.endedAtMillis != null) && floatingCall.isShowing(key) && voiceCallPresentation.state?.let {
                it.sessionKey == key && it.presentation != DoubaoCallPresentation.CLOSING
            } == true
        return DoubaoCallActions(
            onExpand = { if (current()) voiceCallPresentation.present(key, DoubaoCallPresentation.EXPANDED) },
            onMinimize = { if (current()) voiceCallPresentation.present(key, DoubaoCallPresentation.MINI) },
            onHangUp = { if (current()) closeVoiceCall(key) },
            onSelectModel = {
                if (current() && !voiceCallHasDialogue) returnToVoiceCall(key) { openVoiceCallModelPicker(key) }
                else if (current() && voiceCallHasDialogue) voiceConfigurationToast("仅对话前可更改")
            },
            onModelLongPress = { if (current()) {
                returnToVoiceCall(key) { openVoiceThinking(key) }
            } },
            onToggleMute = { if (current()) universalVoice.setMuted(!universalVoice.state.value.muted) },
            onToggleSpeaker = {
                if (current()) {
                    if (!universalVoice.setSpeaker(!universalVoice.speaker)) voiceConfigurationToast("当前音频输出不可切换")
                    refreshUniversalAdmission()
                }
            },
            onToggleCaptions = { if (current()) voiceCallPresentation.toggleCaptions(key) },
            onCloseAnimationFinished = { voiceCallPresentation.finishClose(it) },
        )
    }

    private fun openVoiceCallModelPicker(key: Long) {
        if (!activityUsable() || !voiceForeground || retainedPage != "chat" || sidebarVisible || voiceCallHasDialogue ||
            voiceCallPresentation.state?.let { it.sessionKey == key && it.presentation != DoubaoCallPresentation.CLOSING } != true ||
            !universalVoice.state.value.active || universalVoice.state.value.phase == VoiceControlPhase.SUBMITTING ||
            controller.isMainContextCompressing(voiceCallConversation?.id)) return
        universalVoice.setModelPicker(true)
        openChatModels(forVoiceCall = true)
    }

    private fun closeDoubaoCall(key: Long) {
        // Freeze the departing UI BEFORE stop can synchronously publish cancellation/empty text.
        if (doubaoCallPresentation.beginClose(key, SystemClock.elapsedRealtime())) {
            if (pendingFloatingCallAction?.first == key) pendingFloatingCallAction = null
            try { remoteVoice.stopDuplex(key) } catch (_: Exception) { voiceConfigurationToast("语音资源释放未确认") }
            refreshFloatingCall()
        }
    }

    private fun doubaoCallActions(): DoubaoCallActions {
        val shown = doubaoCallPresentation.state ?: return DoubaoCallActions()
        val key = shown.sessionKey
        fun current() = activityUsable() &&
            (voiceCallServiceReady || shown.endedAtMillis != null) && floatingCall.isShowing(key) && doubaoCallPresentation.state?.let {
                it.sessionKey == key && it.presentation != DoubaoCallPresentation.CLOSING
            } == true
        return DoubaoCallActions(
            onExpand = { if (current()) doubaoCallPresentation.expand(key) },
            onMinimize = { if (current()) doubaoCallPresentation.minimize(key) },
            onHangUp = { if (current()) closeDoubaoCall(key) },
            onToggleMute = {
                if (current() && !remoteVoice.setDuplexMuted(key, !remoteVoice.duplexSnapshot.value.let { it?.muted ?: shown.muted }))
                    voiceConfigurationToast("麦克风状态未改变")
            },
            onToggleSpeaker = {
                if (current() && !remoteVoice.setDuplexSpeaker(key, !remoteVoice.duplexSnapshot.value.let { it?.speaker ?: shown.speaker }))
                    voiceConfigurationToast("当前音频输出不可切换")
            },
            onToggleCaptions = { if (current()) doubaoCallPresentation.toggleCaptions(key) },
            onCloseAnimationFinished = { completedKey -> doubaoCallPresentation.finishClose(completedKey) },
        )
    }

    @Composable private fun projectedVoiceComposer(): ComposerUi {
        val voiceStart = ReplayFrameProbe.beginSample()
        val system by dictationHost.state.collectAsStateWithLifecycle()
        val offline by offlineHost.state.collectAsStateWithLifecycle()
        val remote by remoteVoice.listeningTarget.collectAsStateWithLifecycle()
        val remotePreview by remoteVoice.preview.collectAsStateWithLifecycle()
        val universal by universalVoice.state.collectAsStateWithLifecycle()
        val projection = currentDictationProjection(offline, system, remotePreview)
        val base = chatState.composer
        val listening = composerListening(system, offline, remote, universal)
        val projected = if (projection == null && !base.dictationPreview && base.listening == listening) base
        else base.copy(
            text = projection?.text ?: base.text,
            selectionStart = projection?.cursor ?: base.selectionStart,
            selectionEnd = projection?.cursor ?: base.selectionEnd,
            dictationPreview = projection != null,
            listening = listening)
        ReplayFrameProbe.finishSample(ReplayFrameProbe.Work.VOICE, voiceStart)
        return projected
    }

    private fun composerListening(
        system: app.daiyu.android.voice.ComposerDictationState,
        offline: app.daiyu.android.voice.offline.OfflineComposerHost.State,
        remote: DictationDraftTarget?,
        universal: VoiceControlState,
    ): Boolean {
        if (!activityUsable() || !voiceForeground || !chatRouteSelected || sidebarVisible) return false
        fun current(target: DictationDraftTarget?) = target != null && voiceEditorCurrent(target)
        return (system.listening && dictationHost.state.value == system && current(system.target)) ||
            (offline.listening && offlineHost.state.value == offline && current(offline.target)) ||
            (remoteVoice.listeningTarget.value == remote && current(remote)) ||
            (universalVoice.state.value == universal && universal.phase == VoiceControlPhase.LISTENING && universal.permitId != null &&
                universalAdmissionSnapshot == VoiceAdmission.READY &&
                universalEditor == ChatController.TextSendOwner(selected?.id, editorGeneration, draftRevision))
    }

    private val completionWrites = app.daiyu.android.ui.screens.chat.conversation.CompletionReadWrites()
    private val noCompletionToRead: (Set<String>) -> Unit = {}
    @Composable private fun completionReadAction(): (Set<String>) -> Unit {
        val generation = editorGeneration
        val revision = controller.dataRevision
        val id = selected?.id
        val readable = id != null && completionPageReadable()
        val window = if (readable) currentShownWindow() else null
        // Covering the page retires the read below, not the immutable membership
        // of this physical window. Reopening still requests a fresh receipt.
        val completed = if (window != null && id != null) window.owners.completedIn(id) else emptySet()
        val owner = if (id != null && completed.isNotEmpty())
            app.daiyu.android.ui.screens.chat.conversation.CompletionReadOwner(id, generation, revision, completed) else null
        // Capture the exact event off the UI thread, before the measured-frame callback.
        val receiptState = app.daiyu.android.ui.screens.chat.conversation.rememberCompletionReceipt(owner) { conversation ->
            app.daiyu.android.storage.ConversationCompletionMarkers.read(controller.database.readableDatabase, conversation)
        }
        // Only a display candidate. acknowledgeCompletion rechecks the actual rows and page.
        val receipt = receiptState.value?.takeIf {
            id?.value == it.conversationId && (it.messageId to it.runId) in completed
        }
        // An earlier segment of the same physical owner is not its newly completed final segment.
        val finalKey = receipt?.let { expected ->
            // A validated run cut cannot split an owner. Search the immutable
            // earlier list once, not the entire chat on every new live token.
            val published = chatState.turns
            val turns = when {
                published !is StreamingTurns -> published
                published.runOwner.conversationId == expected.conversationId &&
                    published.runOwner.runId == expected.runId -> published.runRows
                else -> published.earlierRows
            }
            remember(TurnSnapshotKey(turns), expected) {
                turns.lastOrNull {
                    it is ChatTurnUi.Assistant && it.ownerMessageId == expected.messageId && it.status == RunStatus.COMPLETED &&
                        it.listKey == app.daiyu.android.timeline.TimelineAnchor(expected.conversationId,
                            expected.runId, it.id, it.segmentIndex).listKey
                }?.listKey
            }
        }
        if (receipt == null || finalKey == null) return noCompletionToRead
        // Keep the callback identity stable across text deltas, but never redirect
        // an observation in flight to a different token, editor or final segment.
        return remember(receiptState, receipt, finalKey, generation, revision) {
            CompletionReadAction { visibleKeys ->
                if (finalKey in visibleKeys && receiptState.value == receipt) {
                    acknowledgeCompletion(receipt, generation, revision)?.let { pending ->
                        lifecycleScope.launch {
                            if (pending.await() && receiptState.value == receipt) receiptState.value = null
                        }
                    }
                }
            }
        }
    }
    private fun completionPageReadable() = chatRouteSelected && activityUsable() && voiceForeground &&
        !sidebarVisible && selectionReady && controller.ready && !controller.dataBusy &&
        controller.problem?.startsWith("会话恢复失败") != true
    private fun completionShown(receipt: app.daiyu.android.storage.ConversationCompletionMarkers.Receipt) =
        selected?.id?.value == receipt.conversationId && shown.any { (_, message) ->
            message.conversationId.value == receipt.conversationId && message.id.value == receipt.messageId &&
                message.runId.value == receipt.runId && message.role == Message.ASSISTANT_ROLE &&
                message.status == RunStatus.COMPLETED
        }
    private fun acknowledgeCompletion(receipt: app.daiyu.android.storage.ConversationCompletionMarkers.Receipt,
        generation: Long, revision: Long): kotlinx.coroutines.Deferred<Boolean>? {
        // Admit only a measured, visible receipt on main. Never read Activity state from IO.
        if (!completionPageReadable() || editorGeneration != generation || controller.dataRevision != revision ||
            !completionShown(receipt)) return null
        val controller = this.controller
        return completionWrites.submit(lifecycleScope, receipt, write = {
            controller.ready && !controller.dataBusy && controller.dataRevision == revision &&
                controller.acknowledgeCompletion(receipt)
        }, onSuccess = {
            if (activityUsable() && controller.dataRevision == revision) updatePane()
        }, onFailure = { failure ->
            RuntimeDiagnostics.uiOperationFailure(UiOperationStep.GUARD_ACTION, failure)
            if (completionPageReadable() && editorGeneration == generation && controller.dataRevision == revision &&
                completionShown(receipt)) toast("操作或保存失败")
        })
    }

    @Composable private fun DictationComposerEntry() {
        val pack by app.daiyu.android.voice.offline.OfflineSpeechPack.state.collectAsStateWithLifecycle()
        val offline by offlineHost.state.collectAsStateWithLifecycle()
        val capturedGeneration = editorGeneration
        val capturedRevision = draftRevision
        val capturedConversation = selected?.id?.value
        val capturedVoiceEpoch = voiceRequestEpoch
        val capturedCascadeToken = cascadeVoice.operationToken
        val capturedRemoteToken = remoteVoice.operationToken
        val capturedSpeechOwner = speechHost.owner
        fun currentEditor() = activityUsable() && voiceForeground && retainedPage == "chat" &&
            !sidebarVisible && editorGeneration == capturedGeneration && draftRevision == capturedRevision &&
            selected?.id?.value == capturedConversation
        fun currentVoiceControls() = currentEditor() && voiceRequestEpoch == capturedVoiceEpoch &&
            cascadeVoice.operationToken == capturedCascadeToken && remoteVoice.operationToken == capturedRemoteToken &&
            speechHost.owner == capturedSpeechOwner
        if (engineeringUi) app.daiyu.android.ui.haptics.miuix.TextButton(text = "离线语音设置", modifier = Modifier.testTag("offline-speech-open"),
            onClick = { if (activityUsable() && retainedPage == "chat" && !sidebarVisible) {
                offlineSpeechReturnPage = "chat"
                retainedPage = "offline-speech"
            } })
        if (engineeringUi && pack.enabled) app.daiyu.android.ui.haptics.miuix.TextButton(
            text = if (offline.listening) "取消离线听写" else "离线听写（本机麦克风）",
            modifier = Modifier.testTag("offline-speech-microphone"),
            onClick = {
                if (activityUsable() && retainedPage == "chat" && !sidebarVisible && voiceForeground &&
                    editorGeneration == capturedGeneration && draftRevision == capturedRevision &&
                    selected?.id?.value == capturedConversation) startOfflineDictation()
            })
        app.daiyu.android.ui.components.DictationStatusNotice(
            app.daiyu.android.voice.ComposerDictationState(offline.target, offline.listening, status = offline.status),
            engineeringUi, tag = "offline-speech-status")
        if (engineeringUi && offline.preview.isNotEmpty()) top.yukonga.miuix.kmp.basic.Text(text = "离线听写（已保留在草稿）：${offline.preview}",
            modifier = Modifier.testTag("offline-speech-preview"))
        val cascadeStatus by cascadeVoice.status.collectAsStateWithLifecycle()
        val conversationVoiceConfig by voiceRuntime.conversationConfiguration.collectAsStateWithLifecycle()
        val dialogOwner = voiceConversationDialogOwner
        val showConversationDialog = currentEditor() && dialogOwner != null &&
            dialogOwner == ChatController.TextSendOwner(selected?.id, capturedGeneration, capturedRevision)
        if (engineeringUi) ProductionUniversalVoicePanel(universalVoice, conversationVoiceConfig,
            configure = { if (currentEditor()) retainedPage = "voice-settings" },
            start = { profile, limits ->
                if (currentEditor() && voiceRequestEpoch == capturedVoiceEpoch && controller.ready && !controller.dataBusy)
                    startUniversalVoice(profile, limits)
            },
            openRequested = false,
            onCloseRequest = { if (voiceConversationDialogOwner == dialogOwner) voiceConversationDialogOwner = null },
            showEntry = engineeringUi,
            cascadeEntry = {
        ProductionPersonalCascadeConsent(
            host = cascadeVoice,
            isCurrent = {
                currentEditor() && voiceRequestEpoch == capturedVoiceEpoch &&
                    remoteVoice.operationToken == capturedRemoteToken && speechHost.owner == capturedSpeechOwner &&
                    controller.active == null && !universalVoice.state.value.active && voiceEditorCurrent(
                        DictationDraftTarget(capturedConversation, capturedGeneration, capturedRevision))
            },
            onFailure = { toast(it) },
        )
            })
        if (cascadeStatus.isNotEmpty()) {
            top.yukonga.miuix.kmp.basic.Text(cascadeStatus,
                modifier = Modifier.testTag("voice-cascade-status").semantics { liveRegion = LiveRegionMode.Polite })
            app.daiyu.android.ui.haptics.miuix.TextButton(text = "停止级联", modifier = Modifier.testTag("voice-cascade-stop"), onClick = {
                if (currentVoiceControls()) {
                    stopCascadeVoice(); invalidateConfiguredVoice(); dictationHost.invalidate(); offlineHost.invalidate()
                }
            })
        }
        val remoteStatus by remoteVoice.status.collectAsStateWithLifecycle()
        val remoteCallSnapshot by remoteVoice.duplexSnapshot.collectAsStateWithLifecycle()
        // Realtime status belongs to the call panel, NOT dictation Toasts (including terminal states).
        val dictationNoticeStatus = remoteDictationNoticeStatus(remoteStatus, remoteCallSnapshot != null)
        if (!engineeringUi) app.daiyu.android.ui.components.DictationStatusNotice(
            app.daiyu.android.voice.ComposerDictationState(target = remoteVoice.dictationTarget, status = dictationNoticeStatus), false)
        if (remoteStatus.isNotEmpty() && engineeringUi) {
            top.yukonga.miuix.kmp.basic.Text(remoteStatus,
                modifier = Modifier.testTag("remote-voice-status").semantics { liveRegion = LiveRegionMode.Polite })
            app.daiyu.android.ui.haptics.miuix.TextButton(text = "停止云端语音", modifier = Modifier.testTag("remote-voice-stop"), onClick = {
                if (currentVoiceControls()) {
                    stopCascadeVoice(); invalidateConfiguredVoice(); speechHost.stop(capturedSpeechOwner)
                }
            })
        }
        val state by dictationHost.state.collectAsStateWithLifecycle()
        app.daiyu.android.ui.components.DictationStatusNotice(state, engineeringUi)
        if (engineeringUi && state.preview.isNotEmpty()) {
            top.yukonga.miuix.kmp.basic.Text(text = "识别预览（非最终草稿）：${state.preview}",
                modifier = Modifier.testTag("dictation-partial"))
        }
        if (engineeringUi && state.listening) {
            val target = state.target
            app.daiyu.android.ui.haptics.miuix.TextButton(text = "停止听写", modifier = Modifier.testTag("dictation-stop"),
                onClick = { if (dictationHost.state.value.target == target) dictationHost.invalidate() })
        }
    }

    @Composable private fun ShizukuComposerEntry() {
        val images by imageHost.session.attachments.state.collectAsStateWithLifecycle()
        val hasImages = images.items.isNotEmpty() || videoHost.state.items.isNotEmpty() || videoSending
        val generation = editorGeneration
        val revision = draftRevision
        val editorAvailable = chatState.composer.enabled && activityUsable() && retainedPage == "chat" && !sidebarVisible && selectionReady &&
            controller.ready && !controller.dataBusy && !imageHost.busy && !shizukuWritesBlocked &&
            !hasImages && draft.isNotBlank() && terminalEditor == null
        val available = editorAvailable && controller.active == null
        val parallelAvailable = editorAvailable && controller.parallelTextAvailable(selected?.id)
        Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
            if (engineeringUi) Row(Modifier.fillMaxWidth()) {
                app.daiyu.android.ui.haptics.miuix.TextButton(
                    text = if (hasImages) "Shizuku 仅限无附件文本" else "Shizuku 文本",
                    enabled = available && shizukuEditor == null,
                    modifier = Modifier.weight(1f).testTag("shizuku-text-entry").heightIn(min = 48.dp),
                    onClick = {
                        if (available && generation == editorGeneration && revision == draftRevision &&
                            !imageHost.hasAttachments && controller.shizukuPreparation() == null) {
                            shizukuEditor = ShizukuEditor(selected, generation, revision, draft)
                        }
                    })
                app.daiyu.android.ui.haptics.miuix.TextButton(text = "Shizuku 权限设置",
                    modifier = Modifier.weight(1f).testTag("shizuku-settings-entry").heightIn(min = 48.dp),
                    onClick = { if (activityUsable()) retainedPage = "shizuku-settings" })
            }
            if (engineeringUi) app.daiyu.android.ui.haptics.miuix.TextButton(
                text = if (mcpPreparing) "正在冻结 MCP 本轮范围" else "MCP 调用",
                enabled = parallelAvailable && !mcpPreparing && mcpApproval == null && pendingTextSend == null,
                modifier = Modifier.testTag("mcp-approval-entry").heightIn(min = 48.dp),
                onClick = ::openMcpApproval)
            mcpApproval?.let { pending ->
                val visit = mcpVisit
                app.daiyu.android.ui.McpApprovalHost(pending,
                    onCancel = { if (mcpVisit === visit && mcpApproval === pending) cancelMcpEditor() })
            }
            if (engineeringUi) app.daiyu.android.ui.haptics.miuix.TextButton(
                text = if (browserPreparing) "正在准备浏览器" else "浏览器操作",
                enabled = parallelAvailable && !browserPreparing && browserApproval == null && pendingTextSend == null,
                modifier = Modifier.testTag("browser-approval-entry").heightIn(min = 48.dp),
                onClick = ::openBrowserApproval)
            if (engineeringUi) app.daiyu.android.ui.haptics.miuix.TextButton(
                text = "图片 / 视频生成",
                enabled = available && pendingTextSend == null && generationApproval == null &&
                    !controller.generationSubmissionPending(),
                modifier = Modifier.testTag("generation-approval-entry").heightIn(min = 48.dp),
                onClick = { openGenerationApproval() })
            if (engineeringUi) app.daiyu.android.ui.haptics.miuix.TextButton(text = "GUI 精确动作审批（前台屏幕）",
                enabled = parallelAvailable && pendingTextSend == null && guiEditor == null && controller.guiEntry() == null,
                modifier = Modifier.testTag("gui-prepare-entry").heightIn(min = 48.dp),
                onClick = ::openGuiPreparation)
            if (engineeringUi) app.daiyu.android.ui.haptics.miuix.TextButton(text = "GUI 系统无障碍设置",
                modifier = Modifier.testTag("gui-settings-entry").heightIn(min = 48.dp),
                onClick = { if (activityUsable()) {
                    when (val result = app.daiyu.android.gui.GuiSystemSettings.openFromUser(this@MainActivity)) {
                        is app.daiyu.android.gui.GuiResult.Value -> Unit
                        is app.daiyu.android.gui.GuiResult.Rejected -> toast("无法打开系统无障碍设置：${result.code}")
                        is app.daiyu.android.gui.GuiResult.Unknown -> toast("系统设置结果未确认：${result.code}")
                    }
                } })
            guiEditor?.let { entry ->
                androidx.compose.material3.Text(if (entry.submitted) "本次任务已获得屏幕操作权限，释放后可再次授权。"
                    else "请切换到目标应用，在无障碍浮层读取并确认唯一真实目标。返回聊天或取消可撤销。")
                app.daiyu.android.ui.haptics.miuix.TextButton(text = "撤销 GUI 准备 / 停止原任务",
                    modifier = Modifier.testTag("gui-cancel"), onClick = { cancelGuiEditor(entry); publishChat() })
            }
            if (engineeringUi) app.daiyu.android.ui.haptics.miuix.TextButton(text = "读取本会话生成资产",
                modifier = Modifier.testTag("generation-output-entry").heightIn(min = 48.dp),
                onClick = ::openGenerationOutputs)
            if (engineeringUi) app.daiyu.android.ui.haptics.miuix.TextButton(text = "保存本会话浏览器下载原件",
                modifier = Modifier.testTag("browser-download-output-entry").heightIn(min = 48.dp),
                onClick = ::openBrowserDownloadOutputs)
            BrowserDownloadOutputsSurface()
            TerminalComposerEntry()
            // 用户主动发起的系统动作入口，不默认向模型开放写操作。
            PlatformActionComposerEntry(available && !hasImages)
            GenerationSurfaces()
            browserApproval?.let { pending ->
                val observedState by produceState(pending.state, pending) {
                    while (true) {
                        value = pending.state
                        kotlinx.coroutines.delay(100)
                    }
                }
                val childApprovalReady by produceState(pending.childPlan?.confirmed != false, pending) {
                    while (true) {
                        value = pending.childPlan?.confirmed != false
                        kotlinx.coroutines.delay(100)
                    }
                }
                BrowserApprovalHost(
                    draft = BrowserDraftSnapshot(BrowserDraftOwner(selected?.id, editorGeneration, draftRevision), draft),
                    assistant = pending.assistant, settings = pending.settings,
                    preparation = pending, state = observedState,
                    onPrepare = { _, _ -> false },
                    onConfirm = { confirmed, displayed, current ->
                        if (!activityUsable() || browserApproval !== confirmed || current != confirmed.draft ||
                            imageHost.hasAttachments || videoHost.state.items.isNotEmpty() || pendingTextSend != null || !confirmed.confirm(displayed, current)) false
                        else {
                            val owner = ChatController.TextSendOwner(selected?.id, editorGeneration, draftRevision)
                            val submitted = PendingTextSend(owner, draft)
                            pendingTextSend = submitted
                            val queued = controller.sendBrowser(confirmed, current, submitted.ticket) { result ->
                                if (browserApproval === confirmed) browserApproval = null
                                completeTextSend(submitted, result)
                            }
                            if (!queued) { pendingTextSend = null; controller.rejectBrowser(confirmed) }
                            queued
                        }
                    }, onCancel = { if (browserApproval === it) cancelBrowserEditor() },
                    problem = controller.problem,
                    childApprovalReady = childApprovalReady,
                    childApproval = { ChildBrowserApprovalHost(pending, controller::prepareBrowserChild) })
            }
            if (controller.browserChildPlans().isNotEmpty()) {
                app.daiyu.android.ui.haptics.miuix.TextButton(text = "停止工具型浏览器子任务（UNKNOWN 保留）",
                    modifier = Modifier.testTag("child-browser-stop"), onClick = controller::stopBrowserChildren)
            }
            val editor = shizukuEditor
            if (editor != null && !hasImages) key(editor) {
                Column(Modifier.testTag("shizuku-text-panel")) {
                    ShizukuApprovalHost(controller, editor.conversation, editor.text,
                        isCurrent = { shizukuEditorCurrent(editor) },
                        onAccepted = { preview, saved -> acceptShizuku(editor, preview, saved) })
                    app.daiyu.android.ui.haptics.miuix.TextButton(text = "取消 Shizuku 命令",
                        modifier = Modifier.testTag("shizuku-text-cancel"), onClick = ::cancelShizukuEditor)
                }
            }
        }
    }

    // 批准动作和清空编辑器前都要核对原始 owner/revision；
    // sendPrepared 通过数据库 CAS 消费对应草稿。
    private var platformActionVisit by mutableStateOf(Any())
    private fun revokePlatformActionVisit() {
        platformActionVisit = Any()
        controller.platformActionPreparation()?.let(controller::rejectPlatformAction)
    }
    private fun platformActionCurrent(visit: Any, expected: ChatController.TextSendOwner, text: String): Boolean =
        platformActionVisit === visit && voiceForeground && activityUsable() && retainedPage == "chat" && !sidebarVisible && selectionReady &&
            ChatController.TextSendOwner(selected?.id, editorGeneration, draftRevision) == expected &&
            draft == text && !imageHost.hasAttachments && videoHost.state.items.isEmpty() &&
            !videoSending && pendingTextSend == null && shizukuEditor == null &&
            browserApproval == null && generationApproval == null && terminalEditor == null &&
            mcpApproval == null && !mcpPreparing && guiEditor == null

    @Composable private fun PlatformActionComposerEntry(available: Boolean) {
        val visit = platformActionVisit
        val owner = ChatController.TextSendOwner(selected?.id, editorGeneration, draftRevision)
        val originalText = draft
        val current: (ChatController.TextSendOwner, String) -> Boolean = remember(visit) {
            { expected, value -> platformActionCurrent(visit, expected, value) }
        }
        app.daiyu.android.ui.PlatformActionApprovalHost(controller, selected, originalText, owner, visit,
            enabled = available && current(owner, originalText), isCurrent = current, showEntry = engineeringUi,
            onAccepted = { preview, saved ->
                if (current(owner, originalText) && preview.conversation?.id == owner.conversationId &&
                    preview.text == originalText && saved.id == preview.conversationId) {
                    selected = saved; editorGeneration++; draftRevision++
                    draft = ""; selectionStart = 0; selectionEnd = 0
                    controller.preferences.edit().putString("selected", saved.id.value).apply()
                    publishChat(); loadAcceptedHistory(saved, animateUserMessage = true)
                }
            })
    }

    private fun terminalDraft() = TerminalDraftSnapshot(
        TerminalDraftOwner(selected?.id, editorGeneration, draftRevision), draft)

    private fun terminalEditorCurrent(editor: TerminalEditor): Boolean = activityUsable() &&
        terminalEditor === editor && retainedPage == "chat" && !sidebarVisible && selectionReady &&
        terminalDraft() == editor.draft && !imageHost.hasAttachments &&
        videoHost.state.items.isEmpty() && !videoSending && pendingTextSend == null &&
        shizukuEditor == null && browserApproval == null && generationApproval == null

    private fun terminalInputEditable(editor: TerminalEditor) = terminalEditorCurrent(editor) &&
        !editor.preparing && !editor.choosing && editor.preparation == null && editor.jobPreparation == null

    private fun cancelTerminalEditor() {
        val editor = terminalEditor
        terminalEditor = null
        editor?.preparation?.let(controller::rejectTerminal)
        editor?.jobPreparation?.let(controller::rejectTerminalJob)
        // A late prepare completion still belongs to this editor and rejects itself in finally.
    }

    @Composable private fun TerminalComposerEntry() {
        val appState by terminalProvider.state.collectAsStateWithLifecycle()
        val application = (appState as? app.daiyu.android.terminal.TerminalApplicationState.Ready)?.application
        val canEnter = activityUsable() && retainedPage == "chat" && !sidebarVisible && selectionReady &&
            controller.ready && !controller.dataBusy && controller.active == null && !imageHost.busy &&
            !imageHost.hasAttachments && videoHost.state.items.isEmpty() && !videoSending &&
            !shizukuWritesBlocked && pendingTextSend == null && controller.textSendState() == null && draft.isNotBlank() && terminalEditor == null &&
            shizukuEditor == null && browserApproval == null && !browserPreparing && generationApproval == null
        val renderedDraft = terminalDraft()
        if (engineeringUi) app.daiyu.android.ui.haptics.miuix.TextButton(text = "终端命令",
            enabled = canEnter, modifier = Modifier.testTag("terminal-chat-entry"), onClick = {
                if (canEnter && activityUsable() && retainedPage == "chat" && !sidebarVisible &&
                    renderedDraft == terminalDraft() && terminalEditor == null && !imageHost.hasAttachments &&
                    videoHost.state.items.isEmpty() && !videoSending && pendingTextSend == null && shizukuEditor == null && browserApproval == null && generationApproval == null) {
                    cancelBrowserEditor(); cancelShizukuEditor(); dictationHost.invalidate()
                    terminalEditor = TerminalEditor(selected, terminalDraft())
                }
            })
        val editor = terminalEditor ?: return
        key(editor) {
            Column(Modifier.fillMaxWidth().testTag("terminal-chat-editor")) {
                androidx.compose.material3.Text(if (editor.jobMode == null)
                    "聊天草稿不是 shell。PTY仅发送下面独立输入区的 UTF-8 字节；不补回车。需要执行时请在输入中明确换行。点击运行后准备并提交任务。"
                    else "固定命令 job：独立 shell 使用私有 stdin 脚本（末尾补换行），不保留跨命令变量或 cwd；聊天草稿不是命令。async 随 run 关闭请求停止；daemon 仅 Android 应用身份通过 setsid，在同 app 进程内独立于 run，不承诺跨重启、后代退出或长期存活。")
                Row {
                    listOf(null to "PTY", "async" to "async job", "daemon" to "daemon job").forEach { (mode, label) ->
                        app.daiyu.android.ui.haptics.material.TextButton(enabled = terminalInputEditable(editor) &&
                            (mode != "daemon" || editor.linux == null), onClick = {
                            if (terminalInputEditable(editor) && (mode != "daemon" || editor.linux == null)) editor.jobMode = mode
                        }, modifier = Modifier.testTag("terminal-mode-${mode ?: "pty"}")) {
                            androidx.compose.material3.Text("${if (editor.jobMode == mode) "已选 " else ""}$label")
                        }
                    }
                }
                androidx.compose.material3.OutlinedTextField(value = editor.command,
                    onValueChange = { if (terminalInputEditable(editor)) editor.command = it },
                    enabled = terminalInputEditable(editor),
                    label = { androidx.compose.material3.Text("精确终端命令（包含所需换行）") },
                    modifier = Modifier.managedInput().fillMaxWidth().testTag("terminal-exact-command"),
                    colors = androidx.compose.material3.OutlinedTextFieldDefaults.colors(cursorColor = materialImeCursorColor(androidx.compose.material3.MaterialTheme.colorScheme.primary), errorCursorColor = materialImeCursorColor(androidx.compose.material3.MaterialTheme.colorScheme.error)),
                )
                val canChoose = terminalInputEditable(editor)
                app.daiyu.android.ui.haptics.material.TextButton(enabled = canChoose, onClick = {
                    if (terminalInputEditable(editor)) editor.linux = null
                }, modifier = Modifier.testTag("terminal-chat-android")) {
                    androidx.compose.material3.Text(if (editor.linux == null) "已选 Android（应用 UID）" else "选择 Android（应用 UID）")
                }
                if (application != null) {
                    val host = application.terminalOwner.host
                    val status by host.state.collectAsStateWithLifecycle()
                    LaunchedEffect(application) { host.refreshLinux() }
                    status.linux.choices.forEach { choice ->
                        app.daiyu.android.ui.haptics.material.TextButton(enabled = canChoose && editor.jobMode != "daemon", onClick = {
                            if (terminalInputEditable(editor) && editor.jobMode != "daemon") {
                                // Explicit selection only; prepare itself never changes environment.
                                editor.choosing = true
                                host.selectLinux(choice.reference).whenComplete { result, failure ->
                                    runOnUiThread {
                                        if (terminalEditor === editor) {
                                            editor.choosing = false
                                            if (failure == null && result?.ok == true) editor.linux = choice.reference
                                            else toast("Linux 环境选择未确认")
                                        }
                                    }
                                }
                            }
                        }) { androidx.compose.material3.Text(
                            "${if (editor.linux == choice.reference) "已选" else "选择"}可信 Linux：${choice.label}") }
                    }
                    if (status.linux.choices.isEmpty()) androidx.compose.material3.Text("尚未安装可信的 Linux 环境。")
                }
                val pending = editor.preparation
                val jobPending = editor.jobPreparation
                if (pending == null && jobPending == null) {
                    app.daiyu.android.ui.haptics.material.Button(enabled = terminalInputEditable(editor) && editor.command.isNotEmpty(),
                        modifier = Modifier.testTag("terminal-prepare"), onClick = { prepareTerminal(editor) }) {
                        androidx.compose.material3.Text(if (editor.preparing) "准备中" else "运行终端任务")
                    }
                } else {
                    androidx.compose.material3.Text("正在提交终端任务")
                }
                app.daiyu.android.ui.haptics.material.TextButton(onClick = { if (terminalEditor === editor) cancelTerminalEditor() },
                    modifier = Modifier.testTag("terminal-chat-cancel")) { androidx.compose.material3.Text("取消终端任务") }
            }
        }
    }

    private fun prepareTerminalJob(editor: TerminalEditor) {
        val mode = editor.jobMode ?: return
        val command = editor.command
        val linux = editor.linux
        editor.preparing = true
        lifecycleScope.launch {
            var prepared: ControllerTerminalJobPreparation? = null
            var retained = false
            try {
                withContext(Dispatchers.IO + kotlinx.coroutines.NonCancellable) {
                    prepared = controller.prepareTerminalJobSend(editor.conversation, editor.draft, command, mode, linux)
                }
                if (terminalEditorCurrent(editor) && editor.command == command && editor.linux == linux && editor.jobMode == mode) {
                    editor.jobPreparation = prepared
                    retained = prepared != null
                    if (!retained) toast(controller.problem ?: "job 准备未受理")
                    else sendTerminalJob(editor, checkNotNull(prepared))
                }
            } finally {
                if (!retained) prepared?.let(controller::rejectTerminalJob)
                editor.preparing = false
            }
        }
    }
    private fun sendTerminalJob(editor: TerminalEditor, pending: ControllerTerminalJobPreparation) {
        if (!terminalEditorCurrent(editor) || editor.jobPreparation !== pending) return
        val submitted = PendingTextSend(ChatController.TextSendOwner(selected?.id, editorGeneration, draftRevision), draft)
        pendingTextSend = submitted
        val queued = controller.sendTerminalJob(pending, terminalDraft(), submitted.ticket) { result ->
            if (terminalEditor === editor) terminalEditor = null
            completeTextSend(submitted, result)
        }
        if (!queued) { pendingTextSend = null; cancelTerminalEditor(); toast("job 发送未受理") }
        publishChat()
    }

    // One reply can dispatch multiple jobs. The plan's per-job scope stays stable even
    // before a jobId arrives; the prefix separates live UI state from history UUIDs.
    private val app.daiyu.android.integration.tools.TerminalJobSession.taskRowKey: String
        get() = "live:${plan.transportScope}"

    // Prepared for this terminal page only. A second opening needs neither a directory
    // traversal nor a copy of the history. Logs and control handles are never cached here.
    private class TerminalHistoryFeed(val page: Any, val conversation: ConversationId?) {
        val rows = mutableStateListOf<app.daiyu.android.terminal.TerminalJobHistoryReader.Record>()
        var scanning by mutableStateOf(conversation != null)
        var error by mutableStateOf<String?>(null)
    }
    private var terminalHistoryFeed: TerminalHistoryFeed? = null
    private fun historyForPage(page: Any, conversation: ConversationId?): TerminalHistoryFeed =
        terminalHistoryFeed?.takeIf { it.page === page && it.conversation == conversation }
            ?: TerminalHistoryFeed(page, conversation).also { terminalHistoryFeed = it }

    @Composable private fun PrepareTerminalHistory(page: Any, conversation: ConversationId?) {
        val lease = ordinaryDialogLease
        LaunchedEffect(page, conversation, lease, sidebarVisible) {
            if (conversation == null || lease == null || !dialogActionsCurrent(lease) || !terminalPageCurrent(page))
                return@LaunchedEffect
            val feed = historyForPage(page, conversation)
            fun current() = terminalHistoryFeed === feed && terminalPageCurrent(page) &&
                selected?.id == conversation && dialogActionsCurrent(lease)
            feed.scanning = true
            feed.error = null
            try {
                withContext(Dispatchers.IO) {
                    var replace = true
                    controller.terminalHistoryBatchesOnWorker(conversation, { lease.isActive && selected?.id == conversation }) { records ->
                        withContext(Dispatchers.Main) {
                            check(current())
                            if (replace) feed.rows.clear()
                            feed.rows.addAll(records)
                            replace = false
                        }
                    }
                    if (replace) withContext(Dispatchers.Main) { if (current()) feed.rows.clear() }
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (current()) feed.error = "无法读取任务记录"
            } finally {
                if (current()) feed.scanning = false
            }
        }
    }

    private class TerminalJobsVisit(val conversation: ConversationId?, val editorGeneration: Long,
        sessions: List<app.daiyu.android.integration.tools.TerminalJobSession>, val terminalPage: Any,
        val feed: TerminalHistoryFeed) {
        var sessions by mutableStateOf(sessions)
        val history get() = feed.rows
        val listing get() = feed.scanning
        var historyError by mutableStateOf<String?>(null)
        var historyPage by mutableStateOf<app.daiyu.android.terminal.TerminalJobHistoryReader.Record?>(null)
        var nextOffset by mutableStateOf(0L)
        var hasMore by mutableStateOf(false)
        var output by mutableStateOf("")
        var outputId by mutableStateOf<String?>(null)
        var taskStatus by mutableStateOf(emptyMap<String, String>())
        private var acting by mutableStateOf(false)
        var busy: Boolean
            get() = acting || (listing && sessions.isEmpty() && history.isEmpty())
            set(value) { acting = value }
        val revoked = java.util.concurrent.atomic.AtomicBoolean(false)
    }
    private var terminalJobsVisit by mutableStateOf<TerminalJobsVisit?>(null)
    private fun revokeTerminalJobsVisit() {
        terminalJobsVisit?.revoked?.set(true)
        terminalJobsVisit = null
    }
    private fun terminalJobsPresented(visit: TerminalJobsVisit) = activityUsable() &&
        retainedPage == "terminal" && terminalPageOwner === visit.terminalPage && !sidebarVisible &&
        terminalJobsVisit === visit && !visit.revoked.get() &&
        selected?.id == visit.conversation && editorGeneration == visit.editorGeneration
    private fun terminalJobsCurrent(visit: TerminalJobsVisit) = terminalJobsPresented(visit) && voiceForeground
    private fun openTerminalTasks(page: Any) {
        val conversation = selected?.id
        if (!terminalPageCurrent(page)) return
        revokeTerminalJobsVisit()
        val visit = TerminalJobsVisit(conversation, editorGeneration, conversation?.let(controller::terminalJobRuns).orEmpty(), page,
            historyForPage(page, conversation))
        terminalJobsVisit = visit
    }
    @Composable private fun TerminalTasksSurface() {
        terminalPageOwner?.let { page -> PrepareTerminalHistory(page, selected?.id) }
        val visit = terminalJobsVisit?.takeIf { terminalJobsPresented(it) } ?: return
        val lease = ordinaryDialogLease
        key(visit) {
            LaunchedEffect(visit, lease) {
                val conversation = visit.conversation ?: return@LaunchedEffect
                if (lease == null || !dialogActionsCurrent(lease)) return@LaunchedEffect
                val live = controller.terminalJobRuns(conversation)
                visit.taskStatus = emptyMap()
                visit.sessions = live
                if (live.isNotEmpty()) launch {
                    val statuses = withContext(Dispatchers.IO) {
                        live.associate { session -> session.taskRowKey to
                            runCatching { controller.inspectTerminalJobOnWorker(conversation, session).optString("state") }
                                .getOrDefault("") }
                    }
                    if (terminalJobsCurrent(visit) && dialogActionsCurrent(lease)) visit.taskStatus = statuses + visit.taskStatus
                }
            }
            if (!visit.listing || visit.sessions.isNotEmpty() || visit.history.isNotEmpty() || visit.feed.error != null) {
                app.daiyu.android.ui.screens.terminal.TerminalTasksDialog(
                    busy = visit.busy,
                    rows = visit.sessions.map { session ->
                        val state = visit.taskStatus[session.taskRowKey]
                        app.daiyu.android.ui.screens.terminal.TerminalTaskRow(
                            session.plan.command, terminalTaskSummary(session, state),
                            id = session.taskRowKey,
                            onRead = { if (dialogActionsCurrent(lease) && terminalJobsCurrent(visit)) terminalJobAction(visit, session, false) },
                            onStop = if (session.jobId == null) null else ({ if (dialogActionsCurrent(lease) && terminalJobsCurrent(visit)) terminalJobAction(visit, session, true) }),
                            hasExited = state == "exited" || state == "stopped")
                    }, history = visit.history.toList(), historyRow = { record ->
                        app.daiyu.android.ui.screens.terminal.TerminalTaskRow(
                        record.command ?: record.jobId, app.daiyu.android.ui.screens.terminal.terminalTaskHistorySummary(record.exitCode), id = record.jobId,
                        onRead = { if (dialogActionsCurrent(lease) && terminalJobsCurrent(visit)) terminalHistoryPage(visit, record, 0) }) },
                    output = app.daiyu.android.ui.screens.terminal.terminalTaskOutput(visit.output),
                    outputId = visit.outputId,
                    error = visit.historyError ?: visit.feed.error,
                    onDismiss = { if (dialogActionsCurrent(lease) && terminalJobsVisit === visit) revokeTerminalJobsVisit() })
            }
        }
    }
    private fun terminalTaskSummary(session: app.daiyu.android.integration.tools.TerminalJobSession, state: String?): String {
        val environment = session.plan.configuration.linux?.label ?: "Android"
        val identity = if (session.plan.configuration.root) "root" else "user"
        val label = when (state) { "running" -> "运行中"; "exited", "stopped" -> "已退出"; else -> "状态未知" }
        return "$environment · $identity · $label"
    }
    private fun terminalHistoryPage(visit: TerminalJobsVisit,
        record: app.daiyu.android.terminal.TerminalJobHistoryReader.Record, offset: Long) {
        if (!terminalJobsCurrent(visit) || visit.busy || record !in visit.history) return
        val conversation = visit.conversation ?: return
        visit.outputId = record.jobId; visit.output = ""
        val lease = ordinaryDialogLease ?: return
        visit.busy = true
        lifecycleScope.launch(Dispatchers.Main) {
            try {
                val result = withContext(Dispatchers.IO) {
                    val head = controller.terminalJobHistoryPageOnWorker(conversation, record, offset, 1) { lease.isActive && !visit.revoked.get() }
                    if (!head.optBoolean("ok")) head else controller.terminalJobHistoryPageOnWorker(conversation, record,
                        (head.optLong("total_bytes") - 65536).coerceAtLeast(0), 65536) { lease.isActive && !visit.revoked.get() }
                }
                if (terminalJobsPresented(visit)) {
                    visit.output = result.toString(2) // Replace one bounded page; never accumulate the whole log.
                    visit.outputId = record.jobId
                    val confirmedExit = if (result.optBoolean("ok") && result.optString("state") == "exited" &&
                        result.optString("execution") == "executed") result.opt("exit_code") as? Int else null
                    val updated = if (confirmedExit != null) record.copy(exitCode = confirmedExit) else record
                    visit.history.indexOf(record).takeIf { it >= 0 }?.let { visit.history[it] = updated }
                    visit.historyPage = updated
                    visit.nextOffset = result.optLong("next_offset", offset)
                    visit.hasMore = result.optBoolean("ok") && result.optBoolean("has_more")
                }
            } catch (_: Exception) {
                if (terminalJobsPresented(visit)) {
                    visit.output = "无法读取日志"
                    visit.hasMore = false
                }
            } finally { visit.busy = false }
        }
    }
    private fun terminalJobAction(visit: TerminalJobsVisit,
        session: app.daiyu.android.integration.tools.TerminalJobSession, stop: Boolean) {
        if (!terminalJobsCurrent(visit) || visit.busy || session !in visit.sessions) return
        val conversation = visit.conversation ?: return
        visit.historyPage = null; visit.hasMore = false; visit.nextOffset = 0
        if (!stop) { visit.outputId = session.taskRowKey; visit.output = "" }
        val lease = ordinaryDialogLease ?: return
        visit.busy = true
        lifecycleScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    // Recheck UI capability before worker admission; the original session/owner is immutable.
                    if (stop) controller.stopTerminalJobOnWorker(conversation, session) { lease.isActive && !visit.revoked.get() }
                    else {
                        check(lease.isActive && !visit.revoked.get())
                        controller.terminalJobLogOnWorker(conversation, session)
                    }
                }
                if (terminalJobsPresented(visit)) {
                    if (!stop) visit.output = result.toString(2)
                    else if (!result.optBoolean("ok") || !result.optBoolean("stopped")) visit.historyError =
                        result.optString("error").ifBlank { "任务尚未确认停止" }
                    visit.taskStatus = visit.taskStatus + (session.taskRowKey to result.optString("state"))
                }
            } catch (_: Exception) {
                if (terminalJobsPresented(visit)) {
                    if (stop) visit.historyError = "任务操作未确认" else visit.output = "任务操作未确认"
                }
            } finally {
                visit.busy = false
            }
        }
    }

    private fun prepareTerminal(editor: TerminalEditor) {
        if (!terminalInputEditable(editor)) return
        if (editor.jobMode != null) return prepareTerminalJob(editor)
        val command = editor.command
        val linux = editor.linux
        editor.preparing = true
        lifecycleScope.launch {
            var prepared: ControllerTerminalPreparation? = null
            var retained = false
            try {
                withContext(Dispatchers.IO + kotlinx.coroutines.NonCancellable) {
                    prepared = controller.prepareTerminalSend(editor.conversation, editor.draft, command, linux)
                }
                if (terminalEditorCurrent(editor) && editor.command == command && editor.linux == linux) {
                    editor.preparation = prepared
                    retained = prepared != null
                    if (!retained) toast(controller.problem ?: "终端准备未受理")
                    else sendTerminal(editor, checkNotNull(prepared))
                }
            } finally {
                if (!retained) prepared?.let(controller::rejectTerminal)
                editor.preparing = false
            }
        }
    }

    private fun sendTerminal(editor: TerminalEditor, pending: ControllerTerminalPreparation) {
        if (!terminalEditorCurrent(editor) || editor.preparation !== pending) return
        val configuration = runCatching { controller.terminalConfiguration(editor.conversation) }.getOrNull()
            ?: return cancelTerminalEditor()
        val current = terminalDraft()
        val submitted = PendingTextSend(ChatController.TextSendOwner(selected?.id, editorGeneration, draftRevision), draft)
        pendingTextSend = submitted
        val queued = controller.sendTerminal(pending, pending.preview, current, configuration.first,
            configuration.second, submitted.ticket) { result ->
            if (terminalEditor === editor) terminalEditor = null
            completeTextSend(submitted, result)
        }
        if (!queued) { pendingTextSend = null; cancelTerminalEditor(); toast("终端发送未受理") }
        publishChat()
    }

    private fun cancelGenerationEditor() {
        if (generationInputsDelegate.isInitialized()) generationInputs.invalidate()
        generationVisit = null
        generationRequest = null
        val entry = generationApproval
        generationApproval = null
        if (entry != null && !entry.submitted) controller.abandonGeneration(entry)
    }

    private fun openGenerationApproval(kind: app.daiyu.android.model.generation.GenerationKind? = null) {
        if (videoHost.state.items.isNotEmpty() || videoSending) return
        if (!activityUsable() || retainedPage != "chat" || sidebarVisible || !selectionReady ||
            pendingTextSend != null || imageHost.hasAttachments || draft.isBlank() ||
            controller.generationSubmissionPending()) return
        cancelGenerationEditor(); cancelBrowserEditor(); cancelShizukuEditor()
        val request = Any()
        generationRequest = request
        val generation = editorGeneration
        val revision = draftRevision
        val text = draft
        val conversation = selected
        lifecycleScope.launch {
            var entry: ChatController.GenerationEntry? = null
            var retained = false
            try {
                withContext(Dispatchers.IO + kotlinx.coroutines.NonCancellable) {
                    entry = controller.prepareGeneration(conversation, generation,
                        GenerationEditorSnapshot(revision, text))
                }
                if (activityUsable() && generationRequest === request && generation == editorGeneration &&
                    revision == draftRevision && text == draft && conversation?.id == selected?.id &&
                    retainedPage == "chat" && !sidebarVisible && !imageHost.hasAttachments && videoHost.state.items.isEmpty()) {
                    generationKind = kind
                    generationApproval = entry
                    generationVisit = Any()
                    generationForm = app.daiyu.android.ui.GenerationApprovalForm(prompt = text,
                        maxPolls = entry?.settings?.maxPolls?.toString() ?: "4")
                    generationFormRevision = revision
                    retained = entry != null
                    if (!retained) toast(controller.problem ?: "生成入口未受理")
                }
            } finally {
                if (!retained) entry?.let(controller::abandonGeneration)
                if (generationRequest === request) generationRequest = null
            }
        }
    }

    // Mount outside chat/composer surfaces: a replacement foreground can inspect the exact
    // locator without returning to the original conversation, draft or approval editor.
    @Composable private fun ChildStopChoiceSurface() {
        val choice = childStopChoice ?: return
        if (!voiceForeground || !choice.hasRunningChildren) return
        fun finish(disposition: app.daiyu.android.domain.delegation.ChildTaskStopDisposition) {
            if (!activityUsable()) return
            controller.finishChildStopChoice(choice, disposition)
            refresh()
        }
        app.daiyu.android.ui.components.ChildStopChoiceSheet(
            onDismiss = { finish(app.daiyu.android.domain.delegation.ChildTaskStopDisposition.PAUSE) },
            onContinue = { finish(app.daiyu.android.domain.delegation.ChildTaskStopDisposition.CONTINUE) },
            onPause = { finish(app.daiyu.android.domain.delegation.ChildTaskStopDisposition.PAUSE) },
            onStop = { finish(app.daiyu.android.domain.delegation.ChildTaskStopDisposition.STOP) })
    }

    @Composable private fun UnknownBranchSurface() {
        unknownBranchOutcome?.takeIf { voiceForeground }?.let { receipt ->
            val locator = checkNotNull(receipt.locator)
            // Back/outside clicks do not silently consume a controller-owned UNKNOWN receipt.
            app.daiyu.android.ui.components.DaiyuAlertDialog(onDismissRequest = {},
                title = { androidx.compose.material3.Text("分支结果未确认") },
                text = { androidx.compose.material3.Text("目标会话：${locator.conversationId.value}\n静态身份：${locator.staticIdentities.joinToString()}\n请先核对历史记录。重启后此提示将消失。") },
                confirmButton = { app.daiyu.android.ui.haptics.material.TextButton(modifier = Modifier.testTag("branch-unknown-inspect"), onClick = {
                    if (activityUsable() && voiceForeground && controller.pendingBranchOutcome() === receipt) {
                        if (!controller.inspectBranch(locator) { verified ->
                            if (activityUsable() && voiceForeground && unknownBranchOutcome === receipt) toast(if (verified)
                                "目标会话及原件已核实" else "目标会话或原件尚未核实")
                        }) toast("请等待当前数据操作完成")
                    }
                }) { androidx.compose.material3.Text("只读核实") } },
                dismissButton = { app.daiyu.android.ui.haptics.material.TextButton(modifier = Modifier.testTag("branch-unknown-dismiss"),
                    onClick = { dismissUnknownBranchOutcome(receipt) }) {
                    androidx.compose.material3.Text("关闭")
                } })
        }
    }

    @Composable private fun GenerationSurfaces() {
        generationApproval?.let { entry ->
            app.daiyu.android.ui.components.DaiyuDialog(onDismissRequest = ::cancelGenerationEditor) {
                androidx.compose.material3.Surface {
                    Column(Modifier.fillMaxWidth().heightIn(max = 620.dp)
                        .verticalScroll(rememberScrollState()).padding(16.dp)) {
                        androidx.compose.material3.Text(ControllerGenerationResources.DOWNLOAD_STATUS)
                        androidx.compose.material3.Text("原图 / mask 仅本地导入原字节（最多20MiB）；选择文件或保存配置不会发送请求。")
                        if (generationInputPending) {
                            androidx.compose.material3.Text("正在选择或校验输入；本次没有可执行的付费确认，请返回后重新完整预览。")
                        } else app.daiyu.android.ui.GenerationApprovalHost(
                            identity = entry.identity,
                            editor = generationFormEditor(),
                            profiles = entry.settings.profiles.filter { generationKind?.accepts(it.protocol) != false },
                            mediaKind = generationKind,
                            downloads = entry.settings.downloads,
                            form = generationForm,
                            confirmationHandoff = entry.handoff,
                            onFormChange = { value ->
                                if (!entry.submitted && generationResumed()) {
                                    if (generationInputsDelegate.isInitialized()) generationInputs.invalidate()
                                    generationForm = value; generationFormRevision++
                                }
                            },
                            onPickReference = { pickGenerationInput(GenerationInputTarget.REFERENCE) },
                            onPickMask = { pickGenerationInput(GenerationInputTarget.MASK) },
                            onConfirmed = {
                                val valid = generationResumed() && !generationInputPending &&
                                    generationInputIdentity()?.entry === entry
                                val profile = entry.settings.profiles.singleOrNull { it.id == generationForm.profileId }
                                val accepted = valid && profile != null && generationKind?.accepts(profile.protocol) != false &&
                                    controller.sendGeneration(entry, generationFormEditor())
                                generationVisit = null
                                generationApproval = null
                                if (!accepted) controller.abandonGeneration(entry)
                                if (accepted) publishChat()
                                else toast("生成未受理，请重新预览")
                                accepted
                            },
                            onCancelled = ::cancelGenerationEditor)
                        app.daiyu.android.ui.haptics.material.TextButton(onClick = ::cancelGenerationEditor) {
                            androidx.compose.material3.Text("关闭生成表单")
                        }
                    }
                }
            }
        }
        generationOutputs?.takeIf { generationOutputsPresented() }?.let { outputs ->
            val lease = ordinaryDialogLease
            val request = generationOutputsRequest
            val close = { if (dialogActionsCurrent(lease) && generationOutputsRequest === request) cancelGenerationOutputs() }
            val originalStaticVisit = staticGenerationVisit
            app.daiyu.android.ui.components.DaiyuAlertDialog(onDismissRequest = close,
                title = { androidx.compose.material3.Text("生成产物") },
                text = {
                    Column(Modifier.heightIn(max = 520.dp).verticalScroll(rememberScrollState())) {
                        if (outputs.isEmpty()) androidx.compose.material3.Text("暂无产物")
                        outputs.forEach { output ->
                            val meta = output.metadata
                            androidx.compose.material3.Text("${meta.kind} · ${meta.mimeType} · ${meta.bytes} bytes · ${meta.width}×${meta.height}")
                            output.thumbnail?.let { bitmap ->
                                androidx.compose.foundation.Image(
                                    bitmap = bitmap.asImageBitmap(),
                                    contentDescription = "已校验的生成图片", modifier = Modifier.fillMaxWidth())
                            }
                        }
                        androidx.compose.material3.Text("分支产物")
                        if (staticGenerationOutputs == null) androidx.compose.material3.Text("正在加载…")
                        staticGenerationOutputs?.forEach { display ->
                            val source = display.output.source
                            androidx.compose.material3.Text("静态 ${source.kind} · ${source.mimeType} · ${source.bytes} bytes · ${source.width}×${source.height}")
                            display.thumbnail?.let { bitmap -> androidx.compose.foundation.Image(bitmap = bitmap.asImageBitmap(),
                                contentDescription = "分支静态生成图片", modifier = Modifier.fillMaxWidth()) }
                            app.daiyu.android.ui.haptics.material.TextButton(onClick = { if (dialogActionsCurrent(lease)) backupGuard { pickStaticGenerationOriginal(display.output, originalStaticVisit) } }) {
                                androidx.compose.material3.Text("保存静态原件")
                            }
                        }
                        androidx.compose.material3.Text("历史产物")
                        val historical = historicalGenerationOutputs
                        if (historical == null) androidx.compose.material3.Text("正在加载…")
                        else if (historical.isEmpty()) androidx.compose.material3.Text("暂无历史产物")
                        historical?.forEach { display ->
                            val history = display.history
                            androidx.compose.material3.Text("历史 ${history.kind} · ${history.mimeType} · ${history.bytes} bytes · ${history.width}×${history.height}")
                            display.thumbnail?.let { bitmap ->
                                androidx.compose.foundation.Image(bitmap = bitmap.asImageBitmap(),
                                    contentDescription = "备份中的历史生成图片", modifier = Modifier.fillMaxWidth())
                            }
                            app.daiyu.android.ui.haptics.material.TextButton(onClick = {
                                if (dialogActionsCurrent(lease)) backupGuard { pickHistoricalGenerationOriginal(history) }
                            }) { androidx.compose.material3.Text("保存历史原件") }
                        }
                    }
                }, confirmButton = { app.daiyu.android.ui.haptics.material.TextButton(onClick = close) {
                    androidx.compose.material3.Text("关闭")
                } })
        }
    }

    private fun cancelBrowserDownloadVisit(preservePresentation: Boolean = false) {
        browserDownloadVisit?.active?.set(false)
        browserDownloadVisit = null
        if (!preservePresentation) browserDownloadOutputs = null
        pendingBrowserDownload?.let { selection ->
            // Do not clear another feature's picker or recycle this request code.
            if (pendingBackupRequest == selection.requestCode) pendingBackupRequest = null
        }
        pendingBrowserDownload = null
    }

    private fun browserDownloadPresented(listing: BrowserDownloadListing) = activityUsable() &&
        retainedPage == "chat" && !sidebarVisible && selected?.id == listing.visit.conversation &&
        editorGeneration == listing.visit.generation
    private fun resumeOutputPresentations() {
        if (generationOutputsOwner != null) {
            if (generationOutputsPresented()) reloadGenerationOutputs() else cancelGenerationOutputs()
        }
        browserDownloadOutputs?.let { listing ->
            if (browserDownloadPresented(listing)) openBrowserDownloadOutputs() else cancelBrowserDownloadVisit()
        }
    }
    private fun browserDownloadVisitCurrent(visit: BrowserDownloadVisit) =
        visit.active.get() && browserDownloadVisit === visit && activityUsable() &&
            selected?.id == visit.conversation && editorGeneration == visit.generation &&
            selectionReady && retainedPage == "chat" && !sidebarVisible

    private fun openBrowserDownloadOutputs() {
        val conversation = selected?.id ?: return
        if (!activityUsable() || !selectionReady || retainedPage != "chat" || sidebarVisible) return
        val visit = browserDownloadVisit?.takeIf(::browserDownloadVisitCurrent) ?: run {
            cancelBrowserDownloadVisit()
            BrowserDownloadVisit(conversation, editorGeneration).also { browserDownloadVisit = it }
        }
        browserDownloadOutputs = BrowserDownloadListing(visit, controller.completedBrowserDownloads(conversation))
    }

    @Composable private fun BrowserDownloadOutputsSurface() {
        browserDownloadOutputs?.takeIf(::browserDownloadPresented)?.let { listing ->
            val lease = ordinaryDialogLease
            val close = { if (dialogActionsCurrent(lease) && browserDownloadOutputs === listing) cancelBrowserDownloadVisit() }
            app.daiyu.android.ui.components.DaiyuAlertDialog(onDismissRequest = close,
                title = { androidx.compose.material3.Text("浏览器已完成下载原件") },
                text = {
                    Column(Modifier.heightIn(max = 520.dp).verticalScroll(rememberScrollState())) {
                        if (listing.references.isEmpty()) androidx.compose.material3.Text("暂无下载")
                        listing.references.forEach { reference ->
                            androidx.compose.material3.Text("${reference.lease.owner.kind} · ${reference.size} bytes · SHA-256 ${reference.sha256}")
                            app.daiyu.android.ui.haptics.material.TextButton(
                                enabled = dialogActionsCurrent(lease) && browserDownloadVisitCurrent(listing.visit) && controller.active == null && !controller.dataBusy,
                                modifier = Modifier.testTag("browser-download-save:${reference.id}"),
                                onClick = { if (dialogActionsCurrent(lease)) backupGuard { pickBrowserDownloadOriginal(listing, reference) } }
                            ) { androidx.compose.material3.Text("另存为原文件") }
                        }
                    }
                }, confirmButton = { app.daiyu.android.ui.haptics.material.TextButton(onClick = close) {
                    androidx.compose.material3.Text("关闭")
                } })
        }
    }

    @Suppress("DEPRECATION") private fun pickBrowserDownloadOriginal(listing: BrowserDownloadListing,
        reference: app.daiyu.android.browser.download.BrowserCompletedDownload) {
        check(pendingBackupRequest == null && pendingBrowserDownload == null) { "请先完成或取消文件选择" }
        check(browserDownloadVisitCurrent(listing.visit) && browserDownloadOutputs === listing) {
            "原会话已变化；请重新打开下载原件"
        }
        controller.browserDownloads.assertOwned(listing.visit.conversation.value, reference)
        val selection = BrowserSaveSelection(allocateOriginalSaveRequestCode(), listing.visit, reference)
        pendingBrowserDownload = selection
        pendingBackupRequest = selection.requestCode
        try {
            startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "application/octet-stream"
                putExtra(Intent.EXTRA_TITLE, "daiyu-browser-${reference.id}.download")
            }, selection.requestCode)
        } catch (failure: Exception) {
            pendingBrowserDownload = null; pendingBackupRequest = null; throw failure
        }
    }

    private fun assertBrowserSaveOwner(selection: BrowserSaveSelection) {
        check(browserDownloadVisitCurrent(selection.visit)) { "会话已变化，请重新选择保存位置" }
    }

    // Shared with browser originals: never recycle a code or restore an original's authority.
    // Only the monotonic next value is saved; legacy backup/input request ranges stay untouched.
    private fun allocateOriginalSaveRequestCode(): Int {
        check(nextBrowserSaveRequestCode in 14000..65534) { "文件选择次数已达上限；请重启应用" }
        return nextBrowserSaveRequestCode++
    }
    private fun cancelStaticGenerationVisit() {
        staticGenerationVisit?.set(false); staticGenerationVisit = null
        pendingStaticOriginal?.let { if (pendingBackupRequest == it.requestCode) pendingBackupRequest = null }
        pendingStaticOriginal = null
    }
    private fun cancelGenerationOutputs() = clearGenerationOutputs(false)
    private fun clearGenerationOutputs(preserveStaticSelection: Boolean, preserveMediaSelection: Boolean = false,
        preservePresentation: Boolean = false) {
        if (!preserveMediaSelection) cancelGenerationMedia()
        if (!preserveStaticSelection) cancelStaticGenerationVisit()
        generationOutputsRequest = null
        if (!preservePresentation) {
            generationOutputsOwner = null
            generationOutputs = null
            historicalGenerationOutputs = null
            staticGenerationOutputs = null
        }
    }

    private fun openGenerationOutputs() {
        val conversation = selected ?: return
        if (!activityUsable() || !selectionReady || retainedPage != "chat" || sidebarVisible) return
        cancelGenerationOutputs()
        generationOutputsOwner = conversation.id to editorGeneration
        reloadGenerationOutputs()
    }
    private fun reloadGenerationOutputs() {
        val conversation = selected ?: return
        if (!generationOutputsPresented() || !voiceForeground) return
        val request = Any().also { generationOutputsRequest = it }
        val visit = staticGenerationVisit?.takeIf { it.get() }
            ?: java.util.concurrent.atomic.AtomicBoolean(true).also { staticGenerationVisit = it }
        val generation = editorGeneration
        if (!controller.loadGenerationOutputs(conversation.id) { outputs ->
            if (activityUsable() && generationOutputsRequest === request && retainedPage == "chat" &&
                !sidebarVisible && selected?.id == conversation.id && editorGeneration == generation) {
                if (outputs == null) toast("活动生成资产读取失败或授权已撤销")
                generationOutputs = outputs ?: emptyList()
            }
        }) {
            if (generationOutputsRequest === request) generationOutputsRequest = null
            toast("请等待当前数据操作完成")
            return
        }
        if (!controller.loadHistoricalGenerationOutputs(conversation.id) { outputs ->
            if (activityUsable() && generationOutputsRequest === request && retainedPage == "chat" &&
                !sidebarVisible && selected?.id == conversation.id && editorGeneration == generation) {
                historicalGenerationOutputs = outputs
                if (outputs == null) toast("历史原件校验失败")
            }
        }) toast("历史原件暂不可读；请等待当前数据操作完成")
        if (!controller.loadStaticGenerationOutputs(conversation.id) { outputs ->
            if (visit.get() && activityUsable() && generationOutputsRequest === request && retainedPage == "chat" &&
                !sidebarVisible && selected?.id == conversation.id && editorGeneration == generation) {
                staticGenerationOutputs = outputs
                if (outputs == null) toast("静态原件校验失败")
            }
        }) toast("静态原件暂不可读；请等待当前数据操作完成")
    }

    @Suppress("DEPRECATION") private fun pickStaticGenerationOriginal(output: app.daiyu.android.storage.StaticGenerationOutput,
        expectedVisit: java.util.concurrent.atomic.AtomicBoolean?) {
        check(pendingBackupRequest == null) { "文件选择尚未返回" }
        val active = checkNotNull(expectedVisit)
        check(active === staticGenerationVisit && active.get() && activityUsable() && retainedPage == "chat" && !sidebarVisible &&
            selected?.id?.value == output.destination.conversationId) { "原会话访问已失效" }
        val extension = when (output.source.mimeType) {
            "image/png" -> "png"; "image/jpeg" -> "jpg"; "image/webp" -> "webp"
            "video/mp4" -> "mp4"; "video/webm" -> "webm"
            else -> error("不支持的原件类型")
        }
        val selection = StaticSaveSelection(allocateOriginalSaveRequestCode(), output, active)
        pendingStaticOriginal = selection; pendingBackupRequest = selection.requestCode
        try { startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE); type = output.source.mimeType
            putExtra(Intent.EXTRA_TITLE, "daiyu-static-original.$extension")
        }, selection.requestCode) } catch (failure: Exception) {
            pendingStaticOriginal = null; pendingBackupRequest = null; throw failure
        }
    }

    @Suppress("DEPRECATION") private fun pickHistoricalGenerationOriginal(
        history: app.daiyu.android.backup.HistoricalGenerationOutput) {
        check(pendingBackupRequest == null) { "请先完成或取消文件选择" }
        check(selected?.id?.value == history.conversationId && activityUsable()) { "原会话已变化；请重新打开历史" }
        val extension = when (history.mimeType) {
            "image/png" -> "png"; "image/jpeg" -> "jpg"; "image/webp" -> "webp"
            "video/mp4" -> "mp4"; "video/webm" -> "webm"
            else -> throw IllegalArgumentException("不支持的历史原件类型")
        }
        pendingHistoricalOriginal = history; pendingBackupRequest = 106
        try {
            startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE); type = history.mimeType
                putExtra(Intent.EXTRA_TITLE, "daiyu-historical-original.$extension")
            }, 106)
        } catch (failure: Exception) {
            pendingHistoricalOriginal = null; pendingBackupRequest = null; throw failure
        }
    }

    private fun settleGenerationReceipt() {
        generationReceiptNotice = controller.pendingGenerationReceiptNotice()
        val notice = generationReceiptNotice ?: return
        val entry = notice.entry
        if (!entry.submitted || selected?.id != entry.conversation?.id ||
            editorGeneration != entry.editorGeneration || draftRevision != entry.initialEditor.revision ||
            draft != entry.initialEditor.text || imageHost.hasAttachments) return
        val accepted = controller.consumeGenerationReceipt(entry, editorGeneration,
            GenerationEditorSnapshot(draftRevision, draft)) { conversation ->
            selected = conversation
            editorGeneration++; draftRevision++
            draft = ""; selectionStart = 0; selectionEnd = 0
            controller.preferences.edit().putString("selected", conversation.id.value).apply()
        }
        if (accepted) {
            generationReceiptNotice = null
            publishChat(); selected?.let { loadAcceptedHistory(it, animateUserMessage = true) }
        }
    }

    private fun taskLocationCurrent(visit: TaskLocationVisit): Boolean =
        taskLocationVisit === visit && activityUsable() && voiceForeground && visit.current()

    private fun clearTaskLocation(owner: Any) {
        val visit = taskLocationVisit?.takeIf { it.owner === owner } ?: return
        visit.cancelQuestion?.invoke() // Deny the ORIGINAL question before unmounting.
        visit.cancelQuestion = null
        visit.questionUi = null
        taskLocationVisit = null
    }

    private fun cancelTaskLocation(visit: TaskLocationVisit) {
        visit.cancelQuestion?.invoke()
        visit.cancelQuestion = null
        visit.cancel() // Controller admission fence precedes hiding the location UI.
        if (taskLocationVisit === visit) {
            visit.questionUi = null
            taskLocationVisit = null
        }
    }

    private fun startTaskLocation(owner: Any, surface: ControllerTaskSurface,
        current: () -> Boolean, proceed: () -> Unit, cancel: () -> Unit) {
        taskLocationVisit?.let(::cancelTaskLocation)
        val visit = TaskLocationVisit(owner, surface, current, proceed, cancel)
        taskLocationVisit = visit // Retain before disk read; pause/navigation can fence this read.
        lifecycleScope.launch {
            try { withContext(Dispatchers.IO + kotlinx.coroutines.NonCancellable) { surface.freezeOnWorker() } }
            catch (_: Exception) {
                if (taskLocationCurrent(visit)) toast("任务位置读取失败")
                cancelTaskLocation(visit)
                return@launch
            }
            if (!taskLocationCurrent(visit)) cancelTaskLocation(visit) else continueTaskLocation(visit)
            publishChat()
        }
    }

    private fun taskLocationResolved(visit: TaskLocationVisit, answer: TaskSurface?) {
        // The dialog already answered its retained original question. A stale callback cannot
        // supply a default foreground answer or resurrect a cancelled/replaced visit.
        if (answer == null || !taskLocationCurrent(visit)) cancelTaskLocation(visit)
        else continueTaskLocation(visit)
        publishChat()
    }

    private fun continueTaskLocation(visit: TaskLocationVisit) {
        if (!taskLocationCurrent(visit)) { cancelTaskLocation(visit); return }
        when (val decision = visit.surface.decision()) {
            is TaskSurfaceDecision.Ready -> {
                if (decision.surface != TaskSurface.FOREGROUND) {
                    toast("所选执行位置不支持此任务")
                    cancelTaskLocation(visit)
                    return
                }
                // Resolving location is not the end of the run. Keep its snapshot through drain.
                visit.cancelQuestion = null
                visit.questionUi = null
                taskLocationVisit = null
                visit.proceed()
            }
            TaskSurfaceDecision.AskRequired -> {
                if (visit.questionUi != null) return
                val adapter = checkNotNull(visit.surface.adapter)
                val request = visit.surface.request
                val question = adapter.askFromUser(request) ?: run { cancelTaskLocation(visit); return }
                visit.cancelQuestion = { adapter.answerFromUser(request, question, null); Unit }
                visit.questionUi = {
                    app.daiyu.android.ui.screens.settings.TaskSurfaceLocationDialog(adapter, request, question) { answer ->
                        taskLocationResolved(visit, answer)
                    }
                }
            }
            TaskSurfaceDecision.AskPending -> Unit // Keep the existing question, never create another entry.
            is TaskSurfaceDecision.NotExecuted -> {
                toast(decision.message)
                cancelTaskLocation(visit)
            }
        }
    }

    private fun guiOwnerCurrent(entry: ControllerGuiEntry): Boolean = activityUsable() &&
        guiEditor === entry && controller.guiEntry() === entry && !entry.revoked &&
        retainedPage == "chat" && !sidebarVisible && selectionReady &&
        controller.ready && !controller.dataBusy && selected?.id == entry.conversation?.id &&
        entry.editor == ChatController.TextSendOwner(selected?.id, editorGeneration, draftRevision) &&
        entry.text == draft && !imageHost.busy && !imageHost.hasAttachments && videoHost.state.items.isEmpty() && !videoSending

    private fun openGuiPreparation() {
        if (!controller.screenControl.enabled(selected?.id?.value)) { toast("请先在右上角菜单开启屏幕控制"); return }
        if (!activityUsable() || retainedPage != "chat" || sidebarVisible || !selectionReady ||
            pendingTextSend != null || imageHost.busy || imageHost.hasAttachments ||
            videoHost.state.items.isNotEmpty() || videoSending || shizukuWritesBlocked || draft.isBlank()) return
        val editor = ChatController.TextSendOwner(selected?.id, editorGeneration, draftRevision)
        val text = draft
        prompt = InputPrompt("本次 GUI 精确动作", "{\"operation\":\"tap\"}",
            "operation：tap、long_press、scroll_forward、scroll_backward、input、back、home、recents、notifications。" +
                "仅 input 必须带完整 text（最多 4096 字符）；不接受坐标。可选 target_package 填写你明确选择的完整目标包名；" +
                "缺省按普通外部目标选择任务位置。前台仍须在真实目标应用浮层选择节点并最终确认。",
            "打开真实目标确认", { raw ->
                if (!activityUsable() || retainedPage != "chat" || sidebarVisible || !selectionReady ||
                    editor != ChatController.TextSendOwner(selected?.id, editorGeneration, draftRevision) ||
                    text != draft || shizukuWritesBlocked || pendingTextSend != null || imageHost.hasAttachments ||
                    videoHost.state.items.isNotEmpty() || videoSending) return@InputPrompt
                val parsed = try { app.daiyu.android.gui.GuiUserActionRequest.parse(raw) }
                catch (_: Exception) { toast("GUI 参数无效"); return@InputPrompt }
                cancelBrowserEditor(); cancelShizukuEditor(); dictationHost.invalidate()
                val entry = controller.prepareGuiSend(selected, editor, text, parsed.operation, parsed.text, parsed.targetPackage)
                if (entry == null) { toast("GUI 服务不可用或资源正在释放"); return@InputPrompt }
                guiEditor = entry // Retain before location routing, screen lease or overlay attachment.
                startTaskLocation(entry, entry.taskSurface, current = { guiOwnerCurrent(entry) && !entry.submitted },
                    proceed = { attachPreparedGui(entry) }, cancel = {
                        if (guiEditor === entry) cancelGuiEditor(entry) else controller.cancelGui(entry)
                    })
                publishChat()
            })
    }

    private fun attachPreparedGui(entry: ControllerGuiEntry) {
        if (!guiOwnerCurrent(entry) || !controller.openPreparedGui(entry)) {
            cancelGuiEditor(entry); toast("GUI 服务不可用或执行位置已失效")
            return
        }
        val result = try { checkNotNull(entry.session).prepareExactActionWithProductDefaults(entry.operation, entry.input,
                    ownerCurrent = { guiOwnerCurrent(entry) },
                    onNotExecuted = { code ->
                        if (guiEditor === entry) { cancelGuiEditor(entry); toast("GUI：$code"); publishChat() }
                    }, onRevoked = {
                        if (entry.submitted && guiEditor === entry) cancelGuiEditor(entry)
                        else controller.cancelGui(entry)
                    }, onConfirmed = { delivery ->
                        if (!guiOwnerCurrent(entry) || entry.submitted || pendingTextSend != null) false else {
                            try {
                                if (selected == null) controller.database.draft(entry.text)
                                else controller.database.draft(checkNotNull(selected).id, entry.text)
                                val pending = PendingTextSend(entry.editor, entry.text)
                                pendingTextSend = pending
                                controller.sendGui(entry, delivery, pending.ticket) { receipt ->
                                    completeTextSend(pending, receipt)
                                }.also { accepted -> if (!accepted) {
                                    pendingTextSend = null
                                    toast("GUI 任务未受理")
                                } }
                            } catch (_: Exception) { pendingTextSend = null; false }
                        }
                    }) } catch (_: Exception) { app.daiyu.android.gui.GuiResult.Rejected("GUI_OVERLAY_UNAVAILABLE") }
        if (result !is app.daiyu.android.gui.GuiResult.Value) {
            cancelGuiEditor(entry)
            toast(if (result is app.daiyu.android.gui.GuiResult.Unknown)
                "GUI 操作结果未确认" else "GUI 目标不可用")
        }
        publishChat()
    }

    private fun cancelGuiEditor(original: ControllerGuiEntry) {
        if (guiEditor !== original) return
        controller.cancelGui(original) // fence before hiding; retain Controller resource until real release
        clearTaskLocation(original)
        guiEditor = null
    }
    private fun cancelGuiEditor() { guiEditor?.let(::cancelGuiEditor) }

    // Retire the editor visit, not a run already handed off to its original conversation.
    private fun leaveGuiEditor() {
        val entry = guiEditor ?: return
        if (controller.guiRunInstalled(entry)) {
            clearTaskLocation(entry)
            guiEditor = null
        } else cancelGuiEditor(entry)
    }

    private fun mcpVisitCurrent(visit: Any?): Boolean = visit != null && mcpVisit === visit &&
        activityUsable() && voiceForeground && retainedPage == "chat" && !sidebarVisible

    private fun cancelMcpEditor() {
        // Revoke BEFORE hiding UI/rejecting preparation; no callback may resurrect this visit.
        mcpVisit = null
        if (prompt === mcpInput) prompt = null
        mcpInput = null
        mcpRequest = null; mcpPreparing = false
        val pending = mcpApproval
        mcpApproval = null
        pending?.let(controller::rejectMcp)
    }

    private fun approveMcp(pending: ControllerMcpPreparation, visit: Any?) {
        // Both identities come from the rendered preview, never from whichever visit is current later.
        if (!mcpVisitCurrent(visit) || mcpApproval !== pending) return
        val owner = ChatController.TextSendOwner(selected?.id, editorGeneration, draftRevision)
        if (!imageHost.hasAttachments && videoHost.state.items.isEmpty() && !videoSending && pendingTextSend == null &&
            owner == pending.editor && draft == pending.text && pending.scope.isCurrent()) {
            val submitted = PendingTextSend(owner, draft)
            pendingTextSend = submitted
            if (!controller.sendMcp(pending, owner, draft, submitted.ticket) { result ->
                if (mcpApproval === pending && mcpVisit === visit) { mcpApproval = null; mcpVisit = null }
                completeTextSend(submitted, result)
            }) {
                pendingTextSend = null; cancelMcpEditor()
                toast("MCP 发送未受理")
            } else if (mcpApproval === pending && mcpVisit === visit) { mcpApproval = null; mcpVisit = null }
        } else { cancelMcpEditor(); toast("MCP 批准或草稿已过期") }
    }

    private fun openMcpApproval() {
        if (videoHost.state.items.isNotEmpty() || videoSending || imageHost.hasAttachments ||
            !activityUsable() || !voiceForeground || pendingTextSend != null || draft.isBlank() || retainedPage != "chat" || sidebarVisible) return
        // Cancel competing editors BEFORE issuing the token; submission must not revoke/reissue it.
        cancelShizukuEditor(); cancelBrowserEditor()
        val visit = Any(); mcpVisit = visit
        val owner = ChatController.TextSendOwner(selected?.id, editorGeneration, draftRevision)
        val original = draft
        val conversation = selected
        val input = InputPrompt("本轮 MCP 服务器、工具与完整参数", "{\"server\":\"my_server\",\"tool\":\"tool_name\",\"arguments\":{}}",
            "先在 MCP 设置保存服务器。填写一个完整 JSON 对象；本次只使用这个服务器/工具/参数，未知工具默认有副作用。提交后按默认许可运行。",
            "运行 MCP 调用", { raw ->
                if (!mcpVisitCurrent(visit) || mcpInput == null ||
                    owner != ChatController.TextSendOwner(selected?.id, editorGeneration, draftRevision) ||
                    draft != original || imageHost.hasAttachments || videoHost.state.items.isNotEmpty() || videoSending || pendingTextSend != null) return@InputPrompt
                mcpInput = null // Input is single-use even if its original action is retained.
                val intent = try {
                    app.daiyu.android.mcp.McpJson.objectValue(raw).also {
                        require(it.keys().asSequence().toSet() == setOf("server", "tool", "arguments"))
                        require(it.get("server") is String && it.get("tool") is String && it.get("arguments") is org.json.JSONObject)
                    }
                } catch (_: Exception) { cancelMcpEditor(); toast("MCP JSON 无效"); return@InputPrompt }
                if (conversation == null) controller.database.draft(original) else controller.database.draft(conversation.id, original)
                val request = Any(); mcpRequest = request; mcpPreparing = true
                lifecycleScope.launch {
                    var prepared: ControllerMcpPreparation? = null
                    var retained = false
                    try {
                        withContext(Dispatchers.IO + kotlinx.coroutines.NonCancellable) {
                            prepared = controller.prepareMcpSend(conversation, owner, original,
                                intent.getString("server"), intent.getString("tool"), intent.getJSONObject("arguments").toString())
                        }
                        if (mcpVisitCurrent(visit) && mcpRequest === request &&
                            owner == ChatController.TextSendOwner(selected?.id, editorGeneration, draftRevision) && draft == original) {
                            mcpApproval = prepared; retained = prepared != null
                            prepared?.let { approveMcp(it, visit) }
                            if (prepared == null) toast(controller.problem ?: "MCP 准备失败")
                        }
                    } finally {
                        if (!retained) prepared?.let(controller::rejectMcp)
                        if (mcpRequest === request) {
                            mcpRequest = null; mcpPreparing = false
                            if (!retained && mcpVisit === visit) mcpVisit = null
                        }
                    }
                }
            })
        mcpInput = input; prompt = input
    }

    private fun cancelBrowserEditor(preserveGenerationSelection: Boolean = false, preserveStaticSelection: Boolean = false,
        preserveMediaSelection: Boolean = false, preserveOutputPresentation: Boolean = false) {
        cancelMcpEditor()
        cancelTerminalEditor()
        if (!preserveGenerationSelection) cancelGenerationEditor()
        clearGenerationOutputs(preserveStaticSelection, preserveMediaSelection, preservePresentation = preserveOutputPresentation)
        browserRequest = null
        browserPreparing = false
        val pending = browserApproval
        browserApproval = null
        pending?.let(controller::rejectBrowser)
    }

    private fun openBrowserApproval() {
        if (videoHost.state.items.isNotEmpty() || videoSending || !activityUsable() ||
            retainedPage != "chat" || sidebarVisible || pendingTextSend != null ||
            imageHost.hasAttachments || draft.isBlank()) return
        val snapshot = BrowserDraftSnapshot(BrowserDraftOwner(selected?.id, editorGeneration, draftRevision), draft)
        val conversation = selected
        if (snapshot.owner.conversationId == null) controller.database.draft(snapshot.text)
        else controller.database.draft(checkNotNull(snapshot.owner.conversationId), snapshot.text)
        cancelShizukuEditor()
        cancelBrowserEditor()
        val request = Any()
        browserRequest = request
        browserPreparing = true
        lifecycleScope.launch {
            var prepared: ControllerBrowserPreparation? = null
            var retained = false
            try {
                withContext(Dispatchers.IO + kotlinx.coroutines.NonCancellable) {
                    prepared = controller.prepareBrowserSend(conversation, snapshot, emptyList())
                }
                val matches = activityUsable() && browserRequest === request && retainedPage == "chat" &&
                    !sidebarVisible && !imageHost.hasAttachments && videoHost.state.items.isEmpty() &&
                    !videoSending && pendingTextSend == null && snapshot == BrowserDraftSnapshot(
                        BrowserDraftOwner(selected?.id, editorGeneration, draftRevision), draft)
                if (matches) {
                    val pending = prepared
                    if (pending == null) toast(controller.problem ?: "浏览器准备未受理")
                    else {
                        browserApproval = pending
                        val owner = ChatController.TextSendOwner(snapshot.owner.conversationId,
                            snapshot.owner.editorGeneration, snapshot.owner.draftRevision)
                        val submitted = PendingTextSend(owner, snapshot.text)
                        pendingTextSend = submitted
                        retained = controller.sendBrowser(pending, snapshot, submitted.ticket) { result ->
                            if (browserApproval === pending) browserApproval = null
                            completeTextSend(submitted, result)
                        }
                        if (!retained) {
                            pendingTextSend = null
                            if (browserApproval === pending) browserApproval = null
                            toast("浏览器任务未受理")
                        }
                    }
                }
            } finally {
                if (!retained) prepared?.let(controller::rejectBrowser)
                if (browserRequest === request) { browserPreparing = false; browserRequest = null }
            }
        }
    }

    private fun trackShizukuPreparation() {
        val pending = controller.shizukuPreparation()
        shizukuEditor?.let { editor ->
            if (pending != null && pending.conversation?.id == editor.conversation?.id && pending.text == editor.text) {
                editor.preview = pending
            }
        }
        if (pending?.isSubmitted() == true) shizukuInFlight = pending
        val settling = shizukuInFlight
        if (settling != null && pending !== settling) {
            // Controller posts its receipt immediately after the change notification. Keep all
            // editors frozen through that receipt, including a different selected conversation.
            window.decorView.post {
                if (shizukuInFlight === settling && controller.shizukuPreparation() !== settling) {
                    // A cancelled prepare may have won the DB gate before this Activity (or
                    // its replacement) left. No writes were admitted while the gate was held:
                    // settle from the authoritative current-owner draft before enabling edits.
                    if (activityUsable() && selectionReady) {
                        val persisted = runCatching {
                            selected?.id?.let { id -> controller.database.conversations().first { it.id == id }.draft }
                                ?: controller.database.draft()
                        }.getOrNull() ?: return@post
                        if (draft != persisted) {
                            draft = persisted; editorGeneration++; draftRevision++
                            selectionStart = draft.length; selectionEnd = draft.length
                        }
                    }
                    shizukuInFlight = null
                    if (activityUsable()) refresh()
                }
            }
        }
    }

    private fun cancelShizukuEditor() {
        trackShizukuPreparation()
        val editor = shizukuEditor
        shizukuEditor = null
        controller.shizukuPreparation()?.takeIf {
            editor != null && it.conversation?.id == editor.conversation?.id && it.text == editor.text
        }?.let(controller::rejectShizuku) // Includes submitted prepare/connect; never stops another run.
    }

    private fun shizukuEditorCurrent(editor: ShizukuEditor): Boolean =
        activityUsable() && retainedPage == "chat" && !sidebarVisible && shizukuEditor === editor &&
            editorGeneration == editor.generation && draftRevision == editor.revision && draft == editor.text &&
            selected?.id == editor.conversation?.id && !imageHost.hasAttachments && videoHost.state.items.isEmpty()

    private fun acceptShizuku(editor: ShizukuEditor, preview: ControllerShizukuPreparation, saved: Conversation) {
        if (!shizukuEditorCurrent(editor) || editor.preview !== preview || !preview.isSubmitted() ||
            preview.conversation?.id != editor.conversation?.id || preview.text != editor.text ||
            saved.id != preview.conversationId) return
        shizukuEditor = null
        selected = saved; editorGeneration++; draftRevision++
        draft = ""; selectionStart = 0; selectionEnd = 0
        // Controller already atomically consumed exactly the submitted DB draft. Never write it again.
        controller.preferences.edit().putString("selected", saved.id.value).apply()
        publishChat(); loadAcceptedHistory(saved, animateUserMessage = true)
    }

    @Composable private fun ImageComposerPanel(videoChips: (@Composable () -> Unit)? = null) {
        val session = imageHost.session
        val images by session.attachments.state.collectAsStateWithLifecycle()
        val ownerGeneration = editorGeneration
        val enabled = activityUsable() && retainedPage == "chat" && !sidebarVisible && selectionReady &&
            controller.ready && !controller.dataBusy && !imageHost.busy
        Column(Modifier.fillMaxWidth()) {
            ImageAttachments(images, imageHost.actions(::launchImagePicker), imageHost.draftLoader,
                enabled = enabled, compact = true, trailingChips = videoChips)
            if (imageHost.fenced) {
                top.yukonga.miuix.kmp.basic.Text(
                    "消息可能已发出，请先核对聊天记录", modifier = Modifier.testTag("image-host-unknown"))
                app.daiyu.android.ui.haptics.miuix.TextButton(text = "只读核实原发送结果", enabled = imageHost.canRecover,
                    modifier = Modifier.heightIn(min = 48.dp).testTag("image-host-recover"), onClick = {
                        if (editorGeneration == ownerGeneration && imageHost.session === session) imageHost.recover(session)
                    })
            }
        }
    }

    private fun launchImagePicker() { imagePicker.launch("image/*") }
    private fun pickImages() {
        if (pendingComposerMedia != null || videoSending || videoHost.state.fenced || videoPickEntry != null || videoPickerBinding?.selecting == true) return
        if (!selectionReady || sidebarVisible || retainedPage != "chat" || imageHost.busy) return
        if (shizukuWritesBlocked) return
        cancelShizukuEditor()
        cancelBrowserEditor()
        imageHost.requestSelection(imageHost.session.attachments.state.value.draft, ::launchImagePicker)
    }
    private fun sendImageDraft(text: String, pending: PendingComposerMedia) {
        if (videoHost.state.items.isNotEmpty() || videoSending) return
        if (!selectionReady || retainedPage != "chat" || sidebarVisible ||
            !controller.parallelTextAvailable(selected?.id) || text != draft) return
        val generation = editorGeneration
        val revision = draftRevision
        val owner = imageHost.session
        val attemptBefore = owner.attempt
        val conversation = selected
        RuntimeDiagnostics.event(RuntimeDiagnostics.Stage.IMAGE_SEND_UI, RuntimeDiagnostics.Code.IMAGE_SEND_TAP, count = revision)
        imageHost.send(conversation, revision, text, pauseControl = pending.pauseControl, stillCurrent = {
            activityUsable() && imageHost.session === owner && editorGeneration == generation &&
                draftRevision == revision && selected?.id == conversation?.id && draft == text
        })
        owner.frozen?.takeIf { owner.attempt != null && owner.attempt !== attemptBefore }?.let { frozen ->
            pending.imageUserId = frozen.identity.userId.value
            pending.preview = pending.preview.copy(settledUserId = frozen.identity.userId.value,
                settledAssistantId = frozen.identity.assistantId.value)
            publishChat(rowsChanged = false)
        }
    }

    private fun settleImageReceipt(receipt: ImageSendResult.Accepted, text: String): (() -> Unit)? {
        // Host withholds this callback if the editor was replaced while UNKNOWN (durably,
        // even across numeric revision reuse). Reconcile only the exact unchanged current view.
        if (!activityUsable() || !selectionReady || imageHost.session.owner != receipt.owner ||
            imageHost.session.attachments.state.value.draft.revision != receipt.revision || draftRevision != receipt.revision ||
            (selected != null && selected?.id != receipt.conversation.id) || draft != text) return null
        val media = pendingComposerMedia?.takeIf { it.imageUserId == receipt.userId.value }
        val source = selected?.id
        media?.let { acceptComposerMedia(it, receipt.conversation.id, receipt.userId.value) }
        selected = receipt.conversation; editorGeneration++; draftRevision++
        finishComposerSuccessor(media?.successor, receipt.conversation, source)
        controller.preferences.edit().putString("selected", receipt.conversation.id.value).apply()
        controlOwner = controller.activeFor(receipt.conversation.id)?.takeIf { it.status == RunStatus.RUNNING }
        messageMediaCommitRevision++
        if (userMessageEntrance?.messageId != receipt.userId.value && shown.none { it.second.id == receipt.userId }) {
            userMessageEntrance = UserMessageEntrance(receipt.userId.value)
        }
        if (RuntimeDiagnostics.enabled) {
            userMessageEntrance?.takeIf { it.messageId == receipt.userId.value }
                ?.trackImageSend(receipt.revision, receipt.assistantId.value)
            RuntimeDiagnostics.event(RuntimeDiagnostics.Stage.IMAGE_SEND_UI,
                RuntimeDiagnostics.Code.IMAGE_SEND_EDITOR_SETTLED, count = receipt.revision,
                size = if (controlOwner?.id == receipt.assistantId) 1L else 0L)
        }
        // ImageChatHost publishes this state after releasing the exact submission fence.
        return { loadAcceptedHistory(receipt.conversation, animateUserMessage = true,
            mediaRevision = receipt.revision, positionedAtSend = media != null) }
    }

    private val streamingHistoryRefresh = app.daiyu.android.ui.screens.chat.conversation.StreamingHistoryRefresh()
    private var historyWindowReady = false
    private var indexedHistory: app.daiyu.android.ui.screens.chat.conversation.IndexedChatHistory? = null
    private var historyIndexJob: Job? = null
    private var indexedHistoryData: Long = -1L
    private var indexedHistoryTimeline: Long = -1L
    private var indexedHistoryTimestamps = false
    private data class HistoryIndexRequest(val owner: ConversationId, val data: Long, val before: Long,
        val last: Long?, val timeline: Long, val timestamps: Boolean)
    private var historyIndexRequest: HistoryIndexRequest? = null

    private fun createHistoryIndex(id: ConversationId, before: Long?, timestamps: Boolean,
        onPreview: ((IndexedChatHistory) -> Unit)? = null): IndexedChatHistory {
        return prepareHistoryIndex(id, before, timestamps, onPreview, null)
    }

    // Instrument the actual interruptible worker without changing the injectable reader's contract.
    private val sidebarArchiveTrace = ThreadLocal<SidebarArchiveTrace>()

    private class SidebarArchiveTrace(private val trace: SidebarSwitchTrace, private val attempt: Int) {
        operator fun invoke(stage: SidebarSwitchTrace.HistoryWork, rows: Int?,
            stats: app.daiyu.android.storage.IndexReadStats? = null) = trace.historyWork(stage, attempt, rows, stats)
    }

    // A cancelled reader may still be unwinding a blocking decode. Wait before
    // allocating the next archive, never on Main or inside a database transaction.
    private val archivePreparation = java.util.concurrent.locks.ReentrantLock(true)
    private fun prepareHistoryIndex(id: ConversationId, before: Long?, timestamps: Boolean,
        onPreview: ((IndexedChatHistory) -> Unit)?, previous: IndexedChatHistory?): IndexedChatHistory {
        val probe = RuntimeDiagnostics.checkpointPressure?.visitProbe
        val waiting = app.daiyu.android.diagnostics.CheckpointPressure.VisitProbe.Work.ARCHIVE_WAIT
        probe?.work(waiting, 1)
        sidebarArchiveTrace.get()?.invoke(SidebarSwitchTrace.HistoryWork.LOCK_WAIT, null)
        try { archivePreparation.lockInterruptibly() }
        catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw kotlinx.coroutines.CancellationException()
        } finally { probe?.work(waiting, -1) }
        return try { buildHistoryIndex(id, before, timestamps, onPreview, previous) }
        finally { archivePreparation.unlock() }
    }

    // Preserve the first four-row preview. On an unsegmented reading edge,
    // amortize repeated SQL boundaries, immutable suffix copies and offers.
    // Return to the small step at segmented edges. Never widen the per-row
    // projection budget, publish an unverified prefix or delay the first offer.
    private fun buildHistoryIndex(id: ConversationId, before: Long?, timestamps: Boolean,
        onPreview: ((IndexedChatHistory) -> Unit)?, previous: IndexedChatHistory?): IndexedChatHistory {
        val tracing = ChatGeometryTrace.active
        val archiveTrace = sidebarArchiveTrace.get()
        app.daiyu.android.diagnostics.ScrollTextTiming.replay?.noteMotion(when {
            onPreview != null -> HistoryMotionEvent.PANE
            previous != null -> HistoryMotionEvent.PRIOR
            else -> HistoryMotionEvent.FRESH
        })
        val zone = java.time.ZoneId.systemDefault()
        var near: IndexedChatHistory? = null
        // Keep four-row transfer/transaction bounds. Between offers prepare only
        // the new slice, not a fresh gallery, slot plan and vectors for the whole
        // suffix on every pass. The final full-index comparison remains mandatory.
        var physical: app.daiyu.android.storage.ChatHistoryIndex? = null
        // One bounded sharing pool per worker build, rather than per SQL page.
        // The returned rows and detail callbacks never retain this pool.
        val sharedSources = ArchiveSources()
        val parts = ArrayList<IndexedChatHistory>()
        fun flushNear() {
            if (parts.isEmpty()) return
            val complete = checkNotNull(physical)
            val checkActive = { HistoryReadStop.checkActive() }
            val details = archiveDetails(complete, timestamps, zone, checkActive)
            val joined = IndexedChatHistory.joinNear(complete, parts, checkActive, details::load)
            parts.clear()
            near = joined
            app.daiyu.android.diagnostics.RuntimeDiagnostics.checkpointPressure?.visitProbe?.prepared(
                app.daiyu.android.diagnostics.CheckpointPressure.VisitProbe.Kind.INDEX, joined, complete.rows.size.toLong())
            onPreview?.invoke(joined)
        }
        if (onPreview != null && before != null) while (true) {
            HistoryReadStop.checkActive()
            val suffix = physical
            val boundary = if (suffix == null) before else suffix.nearLowerBound ?: break
            archiveTrace?.invoke(SidebarSwitchTrace.HistoryWork.NEAR_INDEX_SCAN, null)
            val prepared = try {
                val ready = suffix?.rows
                val step = if (ready != null && ready.size >= 4 &&
                    (0 until 4).all { ready[it].segmentBytes in 0L..2L }) 24 else 4
                val limit = ((ready?.size ?: 0) / 32).coerceAtLeast(step)
                val transfer = app.daiyu.android.storage.NearDisplaySegments(traceFirst = suffix == null && archiveTrace != null)
                val sample = app.daiyu.android.storage.NearDisplaySegments.onPhase
                val started = if (sample != null) System.nanoTime() else 0L
                val cpu = if (sample != null) android.os.Debug.threadCpuTimeNanos() else 0L
                val page = controller.database.nearChatHistoryIndex(id, boundary, limit, transfer)
                transfer.boundary?.let { reason ->
                    archiveTrace?.invoke(when (reason) {
                        app.daiyu.android.storage.NearDisplaySegments.Boundary.EMPTY -> SidebarSwitchTrace.HistoryWork.NEAR_EMPTY
                        app.daiyu.android.storage.NearDisplaySegments.Boundary.AMBIGUOUS -> SidebarSwitchTrace.HistoryWork.NEAR_AMBIGUOUS
                        app.daiyu.android.storage.NearDisplaySegments.Boundary.ALIGNED -> SidebarSwitchTrace.HistoryWork.NEAR_ALIGNED
                    }, page?.rows?.size)
                }
                page?.let { slice ->
                    if (sample != null) {
                        sample("index", (System.nanoTime() - started) / 1000, (android.os.Debug.threadCpuTimeNanos() - cpu) / 1000)
                        sample("display_slices", transfer.sliceHits.toLong(), 0L)
                        transfer.timing?.diagnosticFields()?.forEach { (phase, value) -> sample(phase, (value as Number).toLong(), 0L) }
                    }
                    HistoryReadStop.checkActive()
                    archiveTrace?.invoke(SidebarSwitchTrace.HistoryWork.NEAR_INDEX_READY, slice.rows.size, if (suffix == null) transfer.timing else null)
                    val combined = if (suffix == null) slice else suffix.prependNear(slice) ?: run {
                        archiveTrace?.invoke(SidebarSwitchTrace.HistoryWork.NEAR_DISCONTINUOUS, null)
                        return@let null
                    }
                    val prior = near
                    val due = IndexedChatHistory.offerNear(prior?.index?.rows?.size ?: 0, combined.rows.size, combined.nearExhausted)
                    val direct = due && parts.isEmpty()
                    val pageResult = prepareHistoryRows(if (direct) combined else slice, before, timestamps,
                        zone, null, null, if (direct) prior else null, previewOnly = true,
                        transfer = transfer, sharing = sharedSources)
                    physical = combined
                    if (!direct) {
                        if (parts.isEmpty()) parts.add(checkNotNull(prior))
                        parts.add(pageResult)
                    }
                    sample?.invoke("batch", (System.nanoTime() - started) / 1000, (android.os.Debug.threadCpuTimeNanos() - cpu) / 1000)
                    pageResult
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (cancelled: android.os.OperationCanceledException) { throw cancelled }
            catch (_: Exception) {
                archiveTrace?.invoke(SidebarSwitchTrace.HistoryWork.NEAR_FAILURE, null)
                null
            }
            HistoryReadStop.checkActive()
            if (prepared == null) {
                archiveTrace?.invoke(SidebarSwitchTrace.HistoryWork.NEAR_UNAVAILABLE, null)
                break
            }
            val current = checkNotNull(physical)
            if (parts.isEmpty()) {
                near = prepared
                onPreview(prepared)
            } else if (IndexedChatHistory.offerNear(near?.index?.rows?.size ?: 0, current.rows.size, current.nearExhausted)) {
                flushNear()
            }
            if (current.nearExhausted) break
        }
        // A short final group, ambiguous older owner or read miss still leaves a
        // contiguous validated prefix. Do not re-decode it in the full pass.
        flushNear()
        val stats = if (tracing) app.daiyu.android.storage.IndexReadStats(timing = archiveTrace != null) else null
        val runtime = Runtime.getRuntime()
        fun used() = runtime.totalMemory() - runtime.freeMemory()
        val start = if (tracing) used() else 0L
        HistoryReadStop.checkActive()
        archiveTrace?.invoke(SidebarSwitchTrace.HistoryWork.INDEX_SCAN, null)
        val index = paneHistoryMetadataReader(id, near?.index ?: previous?.index, stats)
        HistoryReadStop.checkActive()
        archiveTrace?.invoke(SidebarSwitchTrace.HistoryWork.INDEX_READY, index.rows.size, stats)
        if (stats != null) ChatGeometryTrace.sample("history_index_scan",
            "rows" to index.rows.size, "reused_rows" to stats.reused, "scan_bytes" to stats.scannedBytes,
            "reused_bytes" to stats.reusedBytes, "cached_bytes" to stats.cachedBytes, "heap_before" to start, "heap_after" to used())
        return prepareHistoryRows(index, before, timestamps, zone, if (near == null) onPreview else null, previous, near,
            beforeMedia = onPreview, sharing = sharedSources)
    }

    private fun archiveDetails(index: app.daiyu.android.storage.ChatHistoryIndex, timestamps: Boolean,
        zone: java.time.ZoneId, checkActive: () -> Unit): ArchivedDetailBatch {
        val database = controller.database
        val id = index.conversation
        return ArchivedDetailBatch { position, keys ->
            try { runInterruptible(Dispatchers.IO) {
                val row = index.rows[position]
                val display = database.indexedHistoryDisplay(index, row) ?: return@runInterruptible emptyMap<String, WorkStepUi>()
                val turns = mapArchivedDisplay(id, display, timestamps, zone, checkActive).first
                turns.archivedToolDetails(keys)
            } } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (_: Exception) { emptyMap() }
        }
    }

    private fun prepareHistoryRows(index: app.daiyu.android.storage.ChatHistoryIndex, before: Long?, timestamps: Boolean,
        zone: java.time.ZoneId, onPreview: ((IndexedChatHistory) -> Unit)?, previous: IndexedChatHistory?,
        near: IndexedChatHistory?, previewOnly: Boolean = false,
        transfer: app.daiyu.android.storage.NearDisplaySegments? = null,
        beforeMedia: ((IndexedChatHistory) -> Unit)? = null, sharing: ArchiveSources): IndexedChatHistory {
        val database = controller.database
        val id = index.conversation
        val tracing = ChatGeometryTrace.active
        val archiveTrace = sidebarArchiveTrace.get()
        val checkActive = { HistoryReadStop.checkActive() }
        val variant = "${PreparedHistoryCodec.VERSION}:$timestamps:${if (timestamps) zone.id else ""}"
        val count = index.prefixSize(before)
        var computed = 0
        val pass = app.daiyu.android.storage.PreparedDisplayPass(index, variant, previous, transfer)
        val details = archiveDetails(index, timestamps, zone, checkActive)
        val work = app.daiyu.android.diagnostics.RuntimeDiagnostics.checkpointPressure?.visitProbe
        val archive = app.daiyu.android.diagnostics.CheckpointPressure.VisitProbe.Work.ARCHIVE
        work?.work(archive, 1)
        val sharedBefore = sharing.sharedChars
        fun readContent(row: app.daiyu.android.storage.ChatHistoryIndex.Row): IndexedChatHistory.Content {
            val started = System.nanoTime()
            val cpuStart = if (tracing) android.os.Debug.threadCpuTimeNanos() else 0L
            val hitsBefore = pass.exactHits
            val (item, reused) = database.preparedChatDisplay(pass, row, checkActive) { display ->
                val (turns, timeline) = mapArchivedDisplay(id, display, timestamps, zone, checkActive, headersOnly = true)
                val headers = turns.map(ChatTurnUi::archiveSummary)
                val copyText = headers.associate { turn -> turn.listKey to when (turn) {
                    is ChatTurnUi.User -> turn.text
                    is ChatTurnUi.Assistant -> turn.finalText
                } }
                val videoBindings = messageMediaSequence(headers).filterIsInstance<MessageContentUi.Video>().map {
                    MessageMediaVideoBinding(row.id, row.run, it.video)
                }
                IndexedChatHistory.Content(headers, timeline, copyText, videoBindings,
                    indexedHistoryRenderBytes(headers, timeline, copyText, videoBindings))
            }
            val content = checkNotNull(item) { "历史记录在准备期间已变更" }
            app.daiyu.android.diagnostics.RuntimeDiagnostics.checkpointPressure?.visitProbe?.prepared(
                app.daiyu.android.diagnostics.CheckpointPressure.VisitProbe.Kind.HEADER, content, 1L)
            if (app.daiyu.android.diagnostics.ChatGeometryTrace.active) {
                app.daiyu.android.diagnostics.ChatGeometryTrace.sample("history_display_prepared",
                    "disk_hit" to reused, "elapsed_us" to ((System.nanoTime() - started) / 1000), "display_bytes" to content.bytes,
                    "begin_tx_us" to pass.lastBeginUs,
                    "thread_cpu_us" to if (cpuStart > 0) (android.os.Debug.threadCpuTimeNanos() - cpuStart) / 1000 else -1L)
            }
            return if (pass.exactHits > hitsBefore) content else sharing.share(content)
        }
        val result = try {
            val added = count - (near?.prefixSize(before) ?: 0)
            // Growing near reads used to fall off the four-row fast path entirely.
            // Commit each proven subrange independently; never widen the write lock.
            var groupStart = 0
            var groupEnd = 0
            var group: List<IndexedChatHistory.Content>? = null
            var nextRow = 0
            IndexedChatHistory.prepare(index, count, checkActive, previous = previous,
            displayReceipts = pass.receipts, load = { row ->
                val at = nextRow++
                if (!previewOnly || transfer == null || at !in 0 until added || index.rows[at] !== row) {
                    readContent(row)
                } else {
                    if (at >= groupEnd) {
                        groupStart = at
                        groupEnd = minOf(added, at + 4)
                        group = if (groupEnd - at < 2) null else
                            database.coldNearGroup(pass, index.rows.subList(at, groupEnd), ::readContent)
                    }
                    group?.get(at - groupStart) ?: readContent(row)
                }
            },
            prepareMarkdown = {
                val sample = app.daiyu.android.storage.NearDisplaySegments.onPhase
                val started = if (sample != null) System.nanoTime() else 0L
                computed++
                PreparedHistoryMarkdown(it.turns, sharing, checkActive).also { document ->
                    sample?.invoke("markdown", (System.nanoTime() - started) / 1000, 0L)
            app.daiyu.android.diagnostics.RuntimeDiagnostics.checkpointPressure?.visitProbe?.prepared(
                app.daiyu.android.diagnostics.CheckpointPressure.VisitProbe.Kind.MARKDOWN, document, 1L)
        } },
            prepareMedia = { rows -> prepareArchivedMedia(id, rows, checkActive, previous?.media) },
            onPreview = onPreview, readySuffix = near, previewOnly = previewOnly, beforeMedia = beforeMedia, onBatchPhase = archiveTrace?.let { report -> { near, older, phase, rows ->
                val stage = when (phase) {
                    IndexedChatHistory.Companion.BatchPhase.CONTENT -> if (near) SidebarSwitchTrace.HistoryWork.NEAR_CONTENT
                        else if (older) SidebarSwitchTrace.HistoryWork.OLDER_CONTENT else SidebarSwitchTrace.HistoryWork.FULL_CONTENT
                    IndexedChatHistory.Companion.BatchPhase.MARKDOWN -> if (near) SidebarSwitchTrace.HistoryWork.NEAR_MARKDOWN
                        else if (older) SidebarSwitchTrace.HistoryWork.OLDER_MARKDOWN else SidebarSwitchTrace.HistoryWork.FULL_MARKDOWN
                    IndexedChatHistory.Companion.BatchPhase.MEDIA -> if (near) SidebarSwitchTrace.HistoryWork.NEAR_MEDIA
                        else if (older) SidebarSwitchTrace.HistoryWork.OLDER_MEDIA else SidebarSwitchTrace.HistoryWork.FULL_MEDIA
                }
                report(stage, rows)
            } }, detail = details::load)
        } finally { work?.work(archive, -1) }
        app.daiyu.android.diagnostics.RuntimeDiagnostics.checkpointPressure?.visitProbe?.prepared(
                app.daiyu.android.diagnostics.CheckpointPressure.VisitProbe.Kind.INDEX, result, count.toLong())
        if (tracing) ChatGeometryTrace.sample(if (previewOnly) "history_near_prepared" else "history_index_prepared",
            "rows" to count, "source_bytes" to result.sourceBytes(), "shared_chars" to sharing.sharedChars - sharedBefore,
            "markdown_reused" to result.preparedDocumentCount() - computed, "markdown_built" to computed,
            "heap_after" to Runtime.getRuntime().let { it.totalMemory() - it.freeMemory() },
            "display_exact" to pass.exactHits, "display_proven_bytes" to pass.provenBytes,
            "display_inline" to pass.decoded, "display_inline_bytes" to pass.decodedBytes,
            "display_tx" to pass.transactional, "display_receipt_charge" to pass.receipts.charge)
        return result
    }

    private fun prepareArchivedMedia(id: ConversationId, rows: List<IndexedChatHistory.Content>,
        checkActive: () -> Unit, previous: ImageChatHost.QueuedThumbnails?): ImageChatHost.QueuedThumbnails {
        val images = linkedMapOf<app.daiyu.android.domain.MessageImageReference, androidx.compose.ui.graphics.ImageBitmap>()
        val videos = linkedMapOf<app.daiyu.android.media.video.MessageVideoReference, androidx.compose.ui.graphics.ImageBitmap>()
        val edge = 96
        var remaining = app.daiyu.android.storage.ChatCacheBudget.THUMBNAIL_BYTES
        val cancelled = { HistoryReadStop.cancelled() }
        for (row in rows.asReversed()) for (media in messageMediaSequence(row.turns)) {
            checkActive()
            if (remaining < edge * edge * 4 || controller.isMainContextCompressing(id)) break
            try {
                when (media) {
                    is MessageContentUi.Image -> {
                        val image = media.image
                        if (image.reference in images || image.expectedOwner != image.reference.owner ||
                            image.expectedOwner.conversationId != id.value) continue
                        val ref = image.reference
                        val cached = previous?.images?.get(ref)?.takeUnless { it.asAndroidBitmap().isRecycled }
                        if (cached != null) {
                            remaining -= cached.asAndroidBitmap().allocationByteCount
                            images[ref] = cached
                            continue
                        }
                        val owner = app.daiyu.android.media.MessageImageOwner(image.expectedOwner.conversationId, image.expectedOwner.messageId)
                        val bitmap = controller.messageImageThumbnail(id, owner,
                            app.daiyu.android.media.MessageImageReference(owner, ref.id, ref.mime, ref.bytes, ref.sha256, ref.width, ref.height),
                            edge, cancelled)
                        remaining -= bitmap.allocationByteCount
                        images[ref] = bitmap.asImageBitmap()
                        app.daiyu.android.diagnostics.RuntimeDiagnostics.checkpointPressure?.visitProbe?.prepared(
                app.daiyu.android.diagnostics.CheckpointPressure.VisitProbe.Kind.BITMAP, bitmap, bitmap.allocationByteCount.toLong())
                    }
                    is MessageContentUi.Video -> {
                        val video = media.video
                        if (video.reference in videos || video.expectedOwner != video.reference.owner ||
                            video.expectedOwner.conversationId != id.value) continue
                        val cached = previous?.videos?.get(video.reference)?.takeUnless { it.asAndroidBitmap().isRecycled }
                        if (cached != null) {
                            remaining -= cached.asAndroidBitmap().allocationByteCount
                            videos[video.reference] = cached
                            continue
                        }
                        val bitmap = controller.messageVideoThumbnail(id, video, edge, cancelled)
                        remaining -= bitmap.allocationByteCount
                        videos[video.reference] = bitmap.asImageBitmap()
                        app.daiyu.android.diagnostics.RuntimeDiagnostics.checkpointPressure?.visitProbe?.prepared(
                app.daiyu.android.diagnostics.CheckpointPressure.VisitProbe.Kind.BITMAP, bitmap, bitmap.allocationByteCount.toLong())
                    }
                    else -> Unit
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (_: Exception) { checkActive() }
        }
        return ImageChatHost.QueuedThumbnails(images, videos).also { media ->
            app.daiyu.android.diagnostics.RuntimeDiagnostics.checkpointPressure?.visitProbe?.prepared(
                app.daiyu.android.diagnostics.CheckpointPressure.VisitProbe.Kind.MEDIA, media, (images.size + videos.size).toLong())
        }
    }

    private fun mapArchivedDisplay(id: ConversationId, display: app.daiyu.android.storage.MessageDisplayWindow,
        timestamps: Boolean, zone: java.time.ZoneId, checkActive: () -> Unit, headersOnly: Boolean = false): Pair<List<ChatTurnUi>, List<app.daiyu.android.timeline.ChatTimelineEntry>> {
        val database = controller.database
        checkActive()
        app.daiyu.android.diagnostics.RuntimeDiagnostics.checkpointPressure?.visitProbe?.prepared(
                app.daiyu.android.diagnostics.CheckpointPressure.VisitProbe.Kind.MAPPED, display, display.rows.size.toLong())
        val displayRows = DisplayTimelineRows(display)
        val timeline = displayRows.withStoppedRuns(controller.archivedTimelineHistory(id, displayRows))
        val cache = if (headersOnly) ToolPresentationCache(ToolCardPresentations::presentArchiveHeader) else ToolPresentationCache()
        val presentations = prepareHistoryPresentations(id.value, emptyList(), display, cache, checkActive)
        val reconnects = timeline.filterIsInstance<app.daiyu.android.timeline.ChatTimelineEntry.Reconnect>()
        val source = app.daiyu.android.ui.RetainedToolOutcomes.sources(emptyList(), display)
        val key = ToolReceiptKey(id, 0L, 0L, source, null)
        val storedReceipts = app.daiyu.android.ui.RetainedToolOutcomes.Snapshot.read(database, emptyList(), display)
        checkActive()
        val receipt = storedReceipts.displayRowReader(key, key, liveState = { null }, stopping = { false })
        val turns = ChatTurnMapper.mapDisplay(display, toolReceipt = receipt, presentations = presentations,
            displayRows = displayRows, timestamp = { time -> MessageTimestampFormatter.timestamp(time, timestamps, zone) }, reconnects = reconnects,
            boundariesAfter = app.daiyu.android.timeline.workflowBoundaries(timeline), childTaskNames = storedReceipts.childAgentNames)
            .map { turn ->
                if (turn is ChatTurnUi.Assistant && turn.status != RunStatus.RUNNING)
                    turn.copy(workflowPrefixSealed = true) else turn
            }
        return turns to timeline
    }

    private fun orderedRecentTurns(turns: List<ChatTurnUi>, earlier: Set<String>): List<ChatTurnUi> {
        if (earlier.isEmpty()) return turns
        return turns.filterNot { it is ChatTurnUi.User && !it.pending && it.ownerMessageId == it.id && it.listKey in earlier }
    }

    private fun ensureHistoryIndex() {
        val id = selected?.id ?: return
        val tail = displayWindow?.rows ?: shown
        val before = tail.firstOrNull()?.first ?: return
        val existing = indexedHistory
        // The pane owns its staged read until it releases the selection request.
        if (paneTail?.admitted == true && paneDisplayPreparationPending(id)) return
        if (existing?.preview != false && displayWindow != null && paneDisplayPreparationPending(id)) return
        val last = existing?.index?.rows?.lastOrNull()?.seq
        val timeline = controller.timelineVersion(id)
        val timestamps = appearance.messageTimestampsEnabled
        if (existing?.index?.conversation == id && !existing.preview && indexedHistoryData == controller.dataRevision &&
            indexedHistoryTimeline == timeline && indexedHistoryTimestamps == timestamps && existing.prefixSize(before) == existing.index.prefixSize(before) &&
            (last == null || before <= last)) return
        val request = HistoryIndexRequest(id, controller.dataRevision, before, tail.lastOrNull()?.first, timeline, timestamps)
        if (historyIndexRequest == request || historyIndexJob?.isActive == true) return
        historyIndexRequest = request
        val generation = editorGeneration
        historyIndexJob = lifecycleScope.launch {
            val prior = existing?.takeIf { it.index.conversation == id && !it.preview && indexedHistoryTimestamps == timestamps }
            val next = try {
                if (prior == null) runInterruptible(Dispatchers.IO) { createHistoryIndex(id, before, timestamps) }
                else runInterruptible(Dispatchers.IO) { prepareHistoryIndex(id, before, timestamps, null, prior) }
            }
            catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (_: Exception) {
                // Retry a transient read or stale derived snapshot once, without reusing it.
                // Keep the mounted tail; cancellation and visit changes must still win.
                kotlinx.coroutines.delay(150)
                if (historyIndexRequest !== request) return@launch
                if (!activityUsable() || selected?.id != id || editorGeneration != generation) null
                else try { runInterruptible(Dispatchers.IO) { createHistoryIndex(id, before, timestamps) } }
                catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                catch (_: Exception) { null }
            }
            if (historyIndexRequest !== request) return@launch
            historyIndexJob = null
            historyIndexRequest = null
            if (next != null && activityUsable() && selected?.id == id && editorGeneration == generation &&
                request.timestamps == appearance.messageTimestampsEnabled &&
                request.data == controller.dataRevision && timeline == controller.timelineVersion(id) &&
                before == (displayWindow?.rows ?: shown).firstOrNull()?.first) {
                indexedHistory = next
                indexedHistoryData = request.data
                indexedHistoryTimeline = timeline
                indexedHistoryTimestamps = timestamps
                publishChat(rowsChanged = false)
            } else if (activityUsable() && selected?.id == id && editorGeneration == generation && next != null) {
                historyIndexRequest = null
                ensureHistoryIndex()
            }
        }
    }

    private fun clearHistoryIndex(next: app.daiyu.android.ui.screens.chat.conversation.IndexedChatHistory? = null) {
        historyIndexJob?.cancel(); historyIndexJob = null; historyIndexRequest = null
        indexedHistory = next
        indexedHistoryData = if (next == null) -1 else controller.dataRevision
        indexedHistoryTimeline = if (next == null) -1 else controller.timelineVersion(next.index.conversation)
        indexedHistoryTimestamps = appearance.messageTimestampsEnabled
    }
    private var refreshHistoryLoading = false
    private var refreshHistoryPending = false
    private var refreshHistoryRequestSerial = 0L
    private var refreshHistoryTailConversation: ConversationId? = null
    private var lastHistoryDecisionSignature: String? = null
    private var lastReplyControlProjection: Pair<String?, Int>? = null
    private val databaseWindowReader: (ConversationId, Long, Int) -> List<Pair<Long, Message>> = ::readLoadedWindow
    private var loadedWindowReader = databaseWindowReader

    private fun loadedHistoryOwner(id: ConversationId) = controller.activeFor(id)
        ?.let { Triple(it.conversationId, it.id, it.runId) }

    private fun refreshMessageActionHistory() {
        refreshHistoryTailConversation = selected?.id
        refresh()
    }

    private data class DrawerRunSettlement(val generation: Long, val data: Long, val history: Long,
        val first: Long, val end: Long, val pending: List<Pair<MessageId, RunId>>, val active: Pair<MessageId, RunStatus>?)
    private var drawerRunSettlement: DrawerRunSettlement? = null
    private var drawerRunSettlementJob: Job? = null

    private fun refreshDrawerTerminalDisplay(id: ConversationId, active: Message?) {
        val window = displayWindow ?: return
        if (!sidebarVisible || retainedPage != "chat" || drawerRunSettlementJob != null ||
            paneDisplayPreparationPending(id)) return
        fun Message.owns(row: app.daiyu.android.storage.MessageDisplayRow) =
            conversationId == row.conversationId && runId == row.runId && this.id == row.id
        val pending = window.rows.filter { (_, row) ->
            row.role == Message.ASSISTANT_ROLE && row.status == RunStatus.RUNNING &&
                !(active?.status == RunStatus.RUNNING && active.owns(row))
        }
        if (pending.isEmpty()) return
        val first = window.rows.first().first
        val end = window.rows.last().first
        val attempt = DrawerRunSettlement(editorGeneration, controller.dataRevision, historyRequestSerial, first, end,
            pending.map { it.second.id to it.second.runId }, active?.let { it.id to it.status })
        if (drawerRunSettlement == attempt) return
        drawerRunSettlement = attempt
        // The drawer still owns an inert display window. Refresh only that range, not message authority.
        drawerRunSettlementJob = lifecycleScope.launch {
            try {
                val prepared = withContext(Dispatchers.IO) {
                    val refreshed = runInterruptible { controller.database.paneDisplayMessages(id, before = end + 1,
                        limit = window.rows.size) }
                    val rows = refreshed.rows.filter { it.first >= first }
                    val next = window.copy(rows = rows, deferredRows = window.deferredRows + refreshed.deferredRows)
                    val context = coroutineContext
                    val presentations = try { prepareHistoryPresentations(id.value, emptyList(), next,
                        checkActive = { context.ensureActive() }) }
                    catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                    catch (_: Exception) { null }
                    next to presentations
                }
                if (!sidebarVisible || retainedPage != "chat" || !paneRefreshAllowed() || selected?.id != id ||
                    editorGeneration != attempt.generation || controller.dataRevision != attempt.data ||
                    historyRequestSerial != attempt.history || displayWindow !== window) return@launch
                val (next, presentations) = prepared
                val settled = next.withTerminalPresentation(controller.activeFor(id))
                if (settled != window) {
                    displayWindow = settled
                    if (presentations != null) toolPresentations = presentations
                    publishChat()
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (_: Exception) { /* Keep the last intact display; closing the drawer still hydrates history. */ }
            finally {
                drawerRunSettlementJob = null
                if (paneRefreshAllowed()) selected?.id?.let {
                    refreshDrawerTerminalDisplay(it, controller.activeFor(it))
                }
            }
        }
    }

    private data class RefreshReceipts(val key: ToolReceiptKey,
        val snapshot: app.daiyu.android.ui.RetainedToolOutcomes.Snapshot)

    // The read's version, exact lookup keys and result travel together. No expanded rows
    // or live capabilities are shared with the next main-thread publication.
    internal data class RefreshTimeline(val revision: Long, val anchors: Set<String>,
        val entries: List<app.daiyu.android.timeline.ChatTimelineEntry>)

    private data class RefreshedWindow(val rows: List<Pair<Long, Message>>, val presentations: ToolPresentationCache?,
        val receipts: RefreshReceipts?, val timeline: RefreshTimeline?)

    // UI thread, one sidebar selection. Do not let a large prefix block live output after
    // drawer dismissal. The display never supplies authority, only the exact cut for SQL.
    private class PaneTail(val request: SidebarHistoryLanding, val editor: Long, val serial: Long,
        val revision: PaneRevision, val timeline: Long, val window: app.daiyu.android.storage.MessageDisplayWindow) {
        var read: Long? = null
        var admitted = false
        // A worker can return one dispatch after the final prefix. Only the
        // exact final archive of this request may receive that outstanding read.
        var releasedTo: IndexedChatHistory? = null
    }
    private var paneTail: PaneTail? = null
    private fun startingPaneTail(id: ConversationId): PaneTail? {
        val tail = paneTail ?: return null
        if (sidebarVisible || retainedPage != "chat" || tail.read != null || !paneRefreshAllowed() ||
            paneSelectionRequest !== tail.request || pendingPaneConversationId != id.value || selected?.id != id ||
            editorGeneration != tail.editor || historyRequestSerial != tail.serial || displayWindow !== tail.window ||
            currentPaneRevision() != tail.revision || controller.timelineVersion(id) != tail.timeline ||
            refreshHistoryTailConversation == id || controller.regenerationPreview(id) != null ||
            loadedWindowReader !== databaseWindowReader || !tail.window.matchesRunningTail(controller.activeFor(id))) return null
        return tail
    }

    // A range hint only, never a source of messages, receipts or actions. The
    // underlying index remains installed for scrolling and archive detail lookup.
    private fun indexedLiveTail(id: ConversationId, window: app.daiyu.android.storage.MessageDisplayWindow): Boolean {
        val history = indexedHistory ?: return false
        if (selected?.id != id || displayWindow !== window || history !== chatState.indexedHistory ||
            indexedHistoryData != controller.dataRevision || indexedHistoryTimeline != controller.timelineVersion(id) ||
            indexedHistoryTimestamps != appearance.messageTimestampsEnabled ||
            chatState.indexedPrefixSize != history.index.rows.size - window.rows.size) return false
        return history.coversStreamingTail(window, controller.activeFor(id))
    }

    private fun loadRefreshedHistory(conversation: Conversation) {
        refreshHistoryPending = true
        val landing = startingPaneTail(conversation.id)
        if (refreshHistoryLoading || !activityUsable() || !controller.ready || controller.dataBusy ||
            (displayWindow != null && (sidebarVisible || landing == null && paneDisplayPreparationPending(conversation.id))) || controller.problem?.startsWith("会话恢复失败") == true) return
        refreshHistoryLoading = true
        refreshHistoryPending = false
        val id = conversation.id
        val generation = editorGeneration
        val request = ++refreshHistoryRequestSerial
        val acceptedRequest = historyRequestSerial
        RuntimeDiagnostics.event(RuntimeDiagnostics.Stage.HISTORY_RECEIPT, RuntimeDiagnostics.Code.CHAT_HISTORY_READ,
            count = request, size = shown.size.toLong())
        val capturedWindow = shown
        val capturedDisplay = displayWindow
        val content = chatState.contentRevision
        val data = controller.dataRevision
        val owner = loadedHistoryOwner(id)
        val reloadTail = refreshHistoryTailConversation == id ||
            controller.regenerationPreview(id) != null
        landing?.read = request
        val indexedTail = landing != null || (!reloadTail && retainedPage == "chat" && paneRefreshAllowed() &&
            loadedWindowReader === databaseWindowReader &&
            capturedDisplay != null && capturedDisplay.deferredRows > 0 &&
            indexedLiveTail(id, capturedDisplay))
        val first = if (!indexedTail && (capturedDisplay?.deferredRows ?: 0) > 0) null
            else capturedDisplay?.rows?.firstOrNull()?.first ?: shown.firstOrNull()?.first
        val last = capturedDisplay?.rows?.lastOrNull()?.first ?: shown.lastOrNull()?.first
        val count = capturedDisplay?.let { if (indexedTail) it.rows.size else it.rows.size + it.deferredRows } ?: shown.size
        val newOwner = owner != null && shown.none { (_, message) ->
            message.conversationId == owner.first && message.id == owner.second && message.runId == owner.third
        }
        val read = loadedWindowReader
        val readReceipts = toolReceiptReader
        val previousReceipts = toolReceiptKey
        val previousAnchors = timelineReadAnchors.takeIf { timelineConversation == id }
        val previousTimelineRevision = timelineReadRevision
        // Snapshot mounted projections only. The worker prunes them against the actual read;
        // the live cache may still be receiving streaming updates until admission below.
        val presentationSeed = toolPresentations.copyForRefresh()
        lifecycleScope.launch {
            try {
                val prepared = try {
                    withContext(Dispatchers.IO) {
                        val rows = runInterruptible { if (reloadTail) readAcceptedWindow(id, first)
                        else {
                            val before = if (newOwner || last == null || last == Long.MAX_VALUE) Long.MAX_VALUE else last + 1
                            val limit = if (count == 0) 50 else (count + if (newOwner) 2 else 0).coerceAtMost(ChatHistoryPayload.MAX_ROWS)
                            if (first != null && read === databaseWindowReader)
                                controller.database.chatMessages(id, before, limit, first = first, displayed = capturedWindow)
                            else read(id, before, limit).filter { first == null || it.first >= first }
                        } }
                        val context = coroutineContext
                        // Admission below re-reads the latest live reply. Never mutate the stored rows.
                        val live = controller.activeFor(id)
                        val messages = rows.map { it.second.forHistoryPresentation(live) }
                        // This worker's expansion never crosses the suspension back to the UI.
                        val workerRows = ChatTimelineRows(messages)
                        val presentations = try {
                            prepareHistoryPresentations(id.value, workerRows,
                                presentations = presentationSeed, checkActive = { context.ensureActive() })
                        } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                        catch (_: Exception) { null }
                        // The indexed prefix already includes its file cards. When replacing it with
                        // hydrated rows, do not publish a shorter, receipt-less copy during a fling.
                        val receipts = if (capturedDisplay != null) {
                            val sources = app.daiyu.android.ui.RetainedToolOutcomes.sources(messages)
                            val key = ToolReceiptKey(id, data, generation, sources, null)
                            if (sources.any { source -> source.tools.any { it.invocation.name == app.daiyu.android.delivery.DELIVERY_TOOL } } &&
                                previousReceipts?.canDisplayFor(key) != true) {
                                try {
                                    val snapshot = runInterruptible { ChatHistoryPayload.readOne { readReceipts(messages, null) } }
                                    RefreshReceipts(key, snapshot)
                                } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                                catch (_: Exception) { null } // Keep intact history and the ordinary async retry.
                            } else null
                        } else null
                        // An indexed reply already has its reconnect cuts and compression boundaries.
                        // Do not replace it with an unsplit copy while refreshTimeline reads the wider window.
                        val timeline = if (capturedDisplay != null) {
                            val revision = controller.timelineVersion(id)
                            val anchors = workerRows.anchorKeys()
                            if (revision == previousTimelineRevision && anchors == previousAnchors) null
                            else try {
                                val entries = runInterruptible { controller.timelineHistory(id, anchors) }
                                RefreshTimeline(revision, anchors, entries)
                            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                            catch (_: Exception) { null } // The normal timeline reader can retry independently.
                        } else null
                        RefreshedWindow(rows, presentations, receipts, timeline)
                    }
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (_: Exception) { null }
                if (!activityUsable() || !controller.ready || controller.dataBusy ||
                    controller.problem?.startsWith("会话恢复失败") == true || selected?.id != id ||
                    editorGeneration != generation || request != refreshHistoryRequestSerial ||
                    acceptedRequest != historyRequestSerial) return@launch
                val active = controller.activeFor(id)
                if (indexedTail) {
                    val window = checkNotNull(capturedDisplay)
                    val released = landing != null && paneSelectionRequest == null && paneTail == null &&
                        landing.releasedTo != null && landing.releasedTo === indexedHistory && indexedLiveTail(id, window)
                    val stale = landing != null && (!(paneTail === landing && paneSelectionRequest === landing.request || released) ||
                        currentPaneRevision() != landing.revision || controller.timelineVersion(id) != landing.timeline)
                    val changedCut = prepared != null && !window.matchesRunningTail(active, prepared.rows)
                    if (stale || sidebarVisible || retainedPage != "chat" || !paneRefreshAllowed() ||
                        loadedWindowReader !== databaseWindowReader || controller.regenerationPreview(id) != null ||
                        refreshHistoryTailConversation == id || changedCut || (landing != null && prepared == null)) {
                        // A budget cut must not publish an uncovered gap. Fall back to
                        // an ordinary latest-window read without this physical floor.
                        if (changedCut && capturedDisplay === displayWindow) refreshHistoryTailConversation = id
                        streamingHistoryRefresh.invalidate()
                        refreshHistoryPending = true
                        return@launch
                    }
                }
                if (refreshHistoryPending || capturedDisplay !== displayWindow || data != controller.dataRevision ||
                    owner != loadedHistoryOwner(id) || (landing == null && indexedTail && !indexedLiveTail(id, checkNotNull(capturedDisplay))) ||
                    (capturedDisplay == null && content != chatState.contentRevision &&
                        !app.daiyu.android.ui.screens.chat.conversation.canOverlayLiveHistory(capturedWindow, shown, active))) {
                    RuntimeDiagnostics.event(RuntimeDiagnostics.Stage.HISTORY_RECEIPT, RuntimeDiagnostics.Code.CHAT_HISTORY_STALE,
                        count = request, size = controller.dataRevision)
                    if (owner != loadedHistoryOwner(id)) {
                        refreshHistoryTailConversation = id
                        streamingHistoryRefresh.invalidate()
                    }
                    refreshHistoryPending = true
                    return@launch
                }
                if (prepared == null) {
                    RuntimeDiagnostics.event(RuntimeDiagnostics.Stage.HISTORY_RECEIPT, RuntimeDiagnostics.Code.CHAT_HISTORY_ERROR,
                        count = request, size = controller.dataRevision)
                    streamingHistoryRefresh.invalidate(); toast("历史读取失败"); return@launch
                }
                val (rows, presentations, receipts, timeline) = prepared
                val cutPreview = controller.regenerationPreview(id)?.takeIf { reloadTail && it.cutWithoutReply }
                if (reloadTail) refreshHistoryTailConversation = null
                cutPreview?.let(controller::acknowledgeRegenerationPreview)
                val overlaid = overlayLiveRows(rows, active)
                val refreshed = overlaid ?: rows
                val changed = !historyWindowReady || capturedDisplay != null || refreshed != shown || cutPreview != null
                val admitted = TimelinePublication()
                if (changed) {
                    if (indexedTail) {
                        val probe = RuntimeDiagnostics.checkpointPressure?.visitProbe
                        val kind = if (landing != null) app.daiyu.android.diagnostics.CheckpointPressure.VisitProbe.Kind.EARLY_TAIL
                            else app.daiyu.android.diagnostics.CheckpointPressure.VisitProbe.Kind.INDEX_TAIL
                        probe?.prepared(kind, rows, rows.size.toLong())
                    }
                    landing?.admitted = true
                    displayWindow = null
                    if (presentations != null) {
                        toolPresentations.scope(id.value)
                        toolPresentations.adoptPrepared(presentations)
                    }
                    historyWindowReady = true
                    shownEarlierSupplements = (rows as? RecentSupplementOrder)?.deferred.orEmpty()
                    shown = overlaid ?: rows.toMutableList()
                    // The live overlay may have changed segments without changing the run owner.
                    if (timeline != null && timelineConversation == id && timeline.revision == controller.timelineVersion(id) &&
                        timeline.anchors == admitted.currentTimelineAnchors()) {
                        timelineRead?.cancel(); timelineRead = null
                        timelineEntries = timeline.entries
                        timelineReadRevision = timeline.revision
                        timelineReadAnchors = timeline.anchors
                    }
                    if (receipts != null) {
                        // Keep the actual read key. If live tools advanced, displayReader will
                        // retain only matching terminal evidence and prepareToolReceipts refreshes it.
                        toolReceiptRead?.cancel()
                        toolReceiptRead = null; toolReceiptRequested = null; toolReceiptRequest = null
                        toolReceiptKey = receipts.key
                        toolReceiptSnapshot = receipts.snapshot
                    }
                    RuntimeDiagnostics.event(RuntimeDiagnostics.Stage.HISTORY_RECEIPT, RuntimeDiagnostics.Code.CHAT_HISTORY_APPLY,
                        count = request, size = refreshed.size.toLong())
                }
                // The durable window has settled, including an unchanged reload after explicit retry.
                prepareMessageActionSnapshot()
                if (changed) publishChat(rowsChanged = true, projection = admitted)
                else ensureHistoryIndex()
            } finally {
                refreshHistoryLoading = false
                if (refreshHistoryPending && activityUsable()) selected?.let(::loadRefreshedHistory)
            }
        }
    }

    private fun loadAcceptedHistory(conversation: Conversation, animateUserMessage: Boolean = false,
        mediaRevision: Long? = null, positionedAtSend: Boolean = false) {
        val generation = editorGeneration
        val request = ++historyRequestSerial
        val content = chatState.contentRevision
        val capturedWindow = shown
        val capturedDisplay = displayWindow
        val first = shown.firstOrNull()?.first
        val data = controller.dataRevision
        val acceptedTitleRevision = controller.titleRevision
        val owner = loadedHistoryOwner(conversation.id)
        // Copy only presentation entries for the captured rows; the worker must never mutate
        // the activity cache while the current chat is still rendering or streaming.
        val presentationSeed = toolPresentations.copyForHistoryPage(capturedWindow.asSequence()
            .flatMap { (_, message) ->
                if (message.historySegments.isEmpty()) message.blocks.asSequence()
                else message.historySegments.asSequence().flatMap { it.blocks.asSequence() }
            })
        lifecycleScope.launch {
            val prepared = try {
                withContext(Dispatchers.IO) {
                    val rows = runInterruptible {
                        if (mediaRevision == null) readAcceptedWindow(conversation.id, first)
                        else RuntimeDiagnostics.measure(RuntimeDiagnostics.Stage.MEDIA_SEND_HISTORY_READ, revision = mediaRevision) {
                            readAcceptedWindow(conversation.id, first)
                        }
                    }
                    val context = coroutineContext
                    val presentations = try {
                        prepareHistoryPresentations(conversation.id.value, rows.map { it.second },
                            presentations = presentationSeed, checkActive = { context.ensureActive() })
                    } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                    catch (_: Exception) { null }
                    // A fast title job may save and publish before the accepted-send UI adopts its
                    // older conversation snapshot, so reconcile the title in this existing IO read.
                    val storedTitle = if (conversation.title == "新会话" && acceptedTitleRevision > 0L)
                        runCatching { controller.database.readConversationTitle(conversation.id) }.getOrNull() else null
                    Triple(rows, presentations, storedTitle)
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) { null }
            if (!activityUsable() || !controller.ready || controller.dataBusy ||
                selected?.id != conversation.id || editorGeneration != generation || request != historyRequestSerial) return@launch
            if (data != controller.dataRevision || owner != loadedHistoryOwner(conversation.id)) {
                if (mediaRevision != null) RuntimeDiagnostics.event(RuntimeDiagnostics.Stage.MEDIA_SEND_HISTORY_APPLY,
                    RuntimeDiagnostics.Code.CHAT_HISTORY_STALE, count = mediaRevision, size = 1L)
                loadAcceptedHistory(conversation, animateUserMessage, mediaRevision, positionedAtSend)
                return@launch
            }
            val active = controller.activeFor(conversation.id)
            // canOverlayLiveHistory already checks every non-live row for exact equality.
            if (capturedDisplay !== displayWindow || (chatState.contentRevision != content && capturedWindow !== shown &&
                    !(if (active == null) capturedWindow == shown else
                        app.daiyu.android.ui.screens.chat.conversation.canOverlayLiveHistory(capturedWindow, shown, active)))) {
                if (mediaRevision != null) RuntimeDiagnostics.event(RuntimeDiagnostics.Stage.MEDIA_SEND_HISTORY_APPLY,
                    RuntimeDiagnostics.Code.CHAT_HISTORY_STALE, count = mediaRevision, size = 2L)
                loadAcceptedHistory(conversation, animateUserMessage, mediaRevision, positionedAtSend)
                return@launch
            }
            if (acceptedTitleRevision == controller.titleRevision) {
                val current = selected
                val storedTitle = prepared?.third
                if (current != null && current.title == conversation.title && storedTitle != null && storedTitle != current.title)
                    selected = current.copy(title = storedTitle)
            }
            val rows = prepared?.first
            if (animateUserMessage) rows?.lastOrNull { it.second.role == Message.USER_ROLE }?.second?.let { user ->
                if (userMessageEntrance?.messageId != user.id.value && shown.none { it.second.id == user.id }) {
                    userMessageEntrance = UserMessageEntrance(user.id.value)
                }
            }
            val currentRevision = chatState.contentRevision
            val presentations = prepared?.second
            if (mediaRevision == null) applyAcceptedHistory(conversation, generation, request, currentRevision, rows, presentations, positionedAtSend)
            else RuntimeDiagnostics.measure(RuntimeDiagnostics.Stage.MEDIA_SEND_HISTORY_APPLY,
                revision = mediaRevision, size = rows?.size?.toLong() ?: -1L) {
                applyAcceptedHistory(conversation, generation, request, currentRevision, rows, presentations, positionedAtSend)
            }
        }
    }

    private fun readAcceptedWindow(id: ConversationId, first: Long?): List<Pair<Long, Message>> {
        if (first == null) return loadedWindowReader(id, Long.MAX_VALUE, 50)
        // Custom readers own their snapshots. The production reader can apply both
        // edges in a single transaction without hydrating discarded archive rows.
        if (loadedWindowReader === databaseWindowReader)
            return controller.database.chatMessages(id, Long.MAX_VALUE, ChatHistoryPayload.MAX_ROWS, first = first)
        return loadedWindowReader(id, Long.MAX_VALUE, ChatHistoryPayload.MAX_ROWS)
            .filter { it.first >= first }
    }

    private fun applyAcceptedHistory(conversation: Conversation, generation: Long, request: Long,
        content: Long, rows: List<Pair<Long, Message>>?, presentations: ToolPresentationCache?, positionedAtSend: Boolean) {
        if (!activityUsable() || selected?.id != conversation.id || editorGeneration != generation ||
            request != historyRequestSerial) return
        // Any intervening stream/final refresh, earlier-window expansion or scroll publication
        // invalidates this snapshot. Never replace a newer loaded range with an older IO result.
        if (chatState.contentRevision != content) {
            loadAcceptedHistory(conversation, positionedAtSend = positionedAtSend)
            return
        }
        if (rows == null) { toast("消息已保存，但历史加载失败"); return }
        val active = controller.activeFor(conversation.id)
        displayWindow = null
        shownEarlierSupplements = (rows as? RecentSupplementOrder)?.deferred.orEmpty()
        shown = overlayLiveRows(rows, active) ?: rows.toMutableList()
        if (presentations != null) {
            toolPresentations.scope(conversation.id.value)
            toolPresentations.adoptPrepared(presentations)
        }
        prepareMessageActionSnapshot(); publishChat()
        // A preview already asked for the bottom. Keep its serial, even after the user's
        // fling settles. Sends without a preview still need their first positioning here.
        if (!positionedAtSend) jumpToBottom()
    }

    @Composable private fun PromptSurface() {
        val current = prompt ?: return
        if (current is ConfirmPrompt && current.messageDeletion) androidx.compose.runtime.LaunchedEffect(current) {
            messageDelete(DeleteStep.PROMPT_MOUNTED)
        }
        fun valid() = activityUsable() && prompt === current
        when (current) {
            is InputPrompt -> DaiyuTextInputDialog(current.title, current.initial, current.hint, current.confirm,
                preview = retainedPage == "chat", nameStyle = current.nameStyle,
                onConfirm = { value -> confirmInputPrompt(current, value) },
                onDismiss = { if (valid()) { if (current === mcpInput) cancelMcpEditor() else prompt = null } })
            is FolderPrompt -> ConversationFolderPicker(current.folders, current.initialFolderId,
                onConfirm = { folderId -> if (valid()) { prompt = null; current.action(folderId) } },
                onDismiss = { if (valid()) prompt = null })
            is ChoicePrompt -> DaiyuChoiceSheet(current.title, current.options, preview = retainedPage == "chat",
                onSelect = { index -> if (valid()) { prompt = null; current.action(index) } }, onDismiss = { if (valid()) prompt = null })
            is ConfirmPrompt -> DaiyuConfirmDialog(current.title, current.message, current.confirm, current.destructive,
                preview = retainedPage == "chat", showCloseButton = current.showCloseButton, secondaryCancel = current.secondaryCancel,
                deletionAppearance = current.deletionAppearance, regenerationAppearance = current.regenerationAppearance,
                deleteConfirmModifier = if (current.messageDeletion) Modifier.traceDeleteDown(DeleteStep.CONFIRM_DOWN) else Modifier,
                onConfirm = { confirmPrompt(current) }, onDismiss = { if (valid()) dismissPrompt(current) })
        }
    }

    private fun dismissPrompt(expected: Prompt) {
        if (prompt !== expected) return
        if (expected is ConfirmPrompt && expected.messageDeletion) messageDelete(DeleteStep.DISMISSED)
        if (expected is ConfirmPrompt && expected.regenerationAppearance) regenerationTrace(HC.REGEN_PROMPT_DISMISSED)
        if (deferredOpenedBackup?.waitingPrompt === expected) cancelDeferredOpenedBackup()
        prompt = null
    }
    private fun confirmInputPrompt(expected: InputPrompt, value: String) {
        if (activityUsable() && prompt === expected) { prompt = null; expected.action(value) }
    }
    private fun confirmPrompt(expected: ConfirmPrompt) {
        if (expected.messageDeletion) messageDelete(DeleteStep.CONFIRM_CLICK)
        if (expected.regenerationAppearance) regenerationTrace(HC.REGEN_CONFIRM_CLICK)
        if (activityUsable() && prompt === expected) { prompt = null; expected.action() }
        else if (expected.regenerationAppearance) regenerationTrace(HC.REGEN_CONFIRM_IGNORED)
        else if (expected.messageDeletion) messageDelete(DeleteStep.CONFIRM_IGNORED)
    }
    private fun openSettingsFromPage(route: FeatureRoute) {
        if (activityUsable() && retainedPage == "settings") guard { openSettingsRoute(route) }
    }

    private fun controlChildTaskFromCard(step: WorkStepUi, request: ToolCardActionRequest) {
        if (!controller.ready || controller.dataBusy) return
        val owner = step.owner ?: return
        val editor = editorGeneration
        val visit = contextManagementEntryEpoch
        fun current() = activityUsable() && voiceForeground && selectionReady && retainedPage == "chat" &&
            !sidebarVisible && editorGeneration == editor && contextManagementEntryEpoch == visit &&
            selected?.id?.value == owner.conversationId && controller.ready && !controller.dataBusy &&
            resolveToolCardAction(chatState.turns, request) != null
        lifecycleScope.launch {
            val records = try {
                withContext(Dispatchers.IO) {
                    app.daiyu.android.storage.SQLiteChildTaskStore(controller.database).forCall(
                        owner.conversationId, owner.runId, owner.messageId, step.toolName, step.toolCallId)
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (_: Exception) {
                if (current()) toast("任务记录读取失败")
                return@launch
            }
            if (!current()) return@launch
            val target = resolveChildTaskControlTarget(step, request, records)
            val live = try { controller.liveChildTasks(app.daiyu.android.domain.ConversationId(owner.conversationId)) }
                catch (_: Exception) { emptyList() }
            val task = target?.let { app.daiyu.android.ui.screens.conversation.controllableChildTask(it, live) }
            if (target == null || task == null) {
                toast("任务已结束或状态已变化")
                return@launch
            }
            try {
                when (request.action) {
                    ToolCardAction.PAUSE_TASK -> {
                        val receipt = controller.pauseChildTask(target)
                        toast(getString(app.daiyu.android.ui.screens.conversation.childTaskControlMessage(receipt)))
                    }
                    ToolCardAction.RESUME_TASK -> {
                        val receipt = controller.resumeChildTask(target)
                        toast(getString(app.daiyu.android.ui.screens.conversation.childTaskControlMessage(receipt,
                            task.pauseState == app.daiyu.android.domain.delegation.ChildTaskPauseState.PENDING)))
                    }
                    ToolCardAction.STOP_TASK -> {
                        val receipt = controller.stopChildTask(target)
                        toast(if (receipt == app.daiyu.android.domain.delegation.ChildTaskStop.REQUESTED)
                            "已请求停止，等待退出回执" else "任务已结束或已变化")
                    }
                    else -> Unit
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (_: Exception) {
                if (current()) toast("操作结果未确认，请查看任务状态")
            }
        }
    }

    private fun handleToolCardAction(request: ToolCardActionRequest) {
        if (!activityUsable() || !selectionReady || displayWindow != null || !voiceForeground || retainedPage != "chat" || sidebarVisible) return
        val step = resolveToolCardAction(chatState.turns, request)
        if (step == null || step.owner?.conversationId != selected?.id?.value) {
            toast("记录已变化，请重新打开")
            return
        }
        if (step.categoryDetails?.rich?.bodyRestricted == true) return
        val owner = step.owner ?: return
        when (request.action) {
            ToolCardAction.PAUSE_TASK, ToolCardAction.RESUME_TASK, ToolCardAction.STOP_TASK ->
                controlChildTaskFromCard(step, request)
            ToolCardAction.OPEN_IMAGE, ToolCardAction.PLAY_VIDEO, ToolCardAction.SAVE_MEDIA -> generationMediaAction(step, request)
            ToolCardAction.VIEW_ASSETS -> openGenerationOutputs()
            else -> toast("操作未完成，请稍后再试")
        }
    }

    @Composable private fun ToolTrustedContent(step: WorkStepUi, active: Boolean) {
        if (displayWindow != null) return
        val editor = editorGeneration
        val visit = contextManagementEntryEpoch
        val currentActive by rememberUpdatedState(active)
        val action: (ToolCardActionRequest) -> Unit = remember(editor, visit) {
            { request ->
                if (currentActive && editorGeneration == editor && contextManagementEntryEpoch == visit) handleToolCardAction(request)
            }
        }
        if ((step.hasScreenScreenshot || step.hasBrowserScreenshot) && step.state == WorkStepState.OK &&
            step.owner?.conversationId == selected?.id?.value) {
            app.daiyu.android.ui.screens.chat.conversation.ToolScreenshotContent(controller, step, active = active && activityUsable() && voiceForeground)
        }
        if (step.category == "generation") {
            app.daiyu.android.ui.screens.chat.conversation.GenerationToolContent(controller, step, action, active = active)
        }
        if (step.toolName in setOf("run_child_models", "start_child_tasks", "direct_child_task")) {
            app.daiyu.android.ui.screens.chat.conversation.ChildTaskToolContent(controller, step, active = active)
        }
    }

    @Composable private fun DedicatedQuestion(step: WorkStepUi, active: Boolean): Boolean {
        if (step.toolName != "ask_user") return false
        val owner = step.owner ?: return false
        val dedicatedKey = step.dedicatedKey ?: return false
        val question = questionCards.entries.firstOrNull { (key, value) ->
            key.first == owner && key.second.id.value == step.toolCallId && value.identity.storageKey == dedicatedKey
        }?.value ?: return false
        val canAnswer = active && !sidebarVisible && displayWindow == null && question.canAnswer
        key(question.identity) {
            QuestionCard(question.identity, question.record, canAnswer, question.binding)
        }
        return true
    }

    @Composable private fun QuestionCleanup(id: String) {
        val row = questionRows[id] ?: return
        if (row.retryCleanup) {
            app.daiyu.android.ui.haptics.miuix.TextButton(text = "重试停止清理",
                modifier = Modifier.testTag("question-retry-cleanup"),
                onClick = { guard { controller.stop(row.message) } })
        }
    }

    override fun onSaveInstanceState(state: Bundle) {
        cancelDeferredOpenedBackup() // A recreated visit must require a fresh external open.
        state.putInt("browser-save-next", nextBrowserSaveRequestCode)
        val supplementEditor = receiptSupplementEditor()
        if (supplementDraft.pending?.editor == supplementEditor) {
            state.putString("supplement-editor-conversation", supplementEditor.conversationId)
            state.putLong("supplement-editor-generation", supplementEditor.generation)
            state.putLong("supplement-editor-revision", supplementEditor.revision)
            state.putString("supplement-editor-text", supplementEditor.text)
        }

        state.putBoolean("gesture-guide-open", guidePending)
        releaseDialogs.save(state, retainedPage)
        state.putBoolean("terminal-page", retainedPage == "terminal")
        state.putString("terminal-return-page", terminalReturnPage)
        state.putString("linux-settings-return-page", linuxSettingsReturnPage)
        state.putBoolean("balance-page", retainedPage == "balance-settings") // Route only, no balance credentials.
        state.putInt("pending-backup-request", pendingBackupRequest?.takeUnless { it == 101 || it == 103 } ?: 0)
        state.putStringArrayList("pending-conversation-exports", conversationExport.pendingConversationIds?.let { ArrayList(it) })
        super.onSaveInstanceState(state)
        ComposeSavedStateBudget.trim(state)
    }
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent); setIntent(intent)
        revokeBackupExportPage()
        cancelDeferredOpenedBackup() // Replacement, including invalid VIEW/other actions, revokes.
        if (waitingForSetup) {
            pendingSetupIntent = intent
            return
        }
        pendingSetupIntent = null
        if (intent.action == ChatApplication.OPEN_PET_SETTINGS) {
            dismissSidebar(); retainedPage = "pet-settings"
        } else offerOpenedBackup(intent)
        consumeOpenedAttachments()
    }
    private var searchWarmJob: Job? = null
    private var searchWarmSignal: android.os.CancellationSignal? = null

    private fun prepareSearchText() {
        // Earlier frameworks would hold the database writer during a large JSON read.
        // There we only populate the index from searches the user already requested.
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.VANILLA_ICE_CREAM) return
        val signal = android.os.CancellationSignal()
        searchWarmSignal = signal
        searchWarmJob = lifecycleScope.launch {
            delay(5000)
            var before = Long.MAX_VALUE
            try {
                while (isActive) {
                    if (retainedPage == "chat" && searchPage == null) {
                        before = withContext(Dispatchers.IO) { retainedData.prepareSearchBatch(before, signal) } ?: break
                    }
                    delay(250)
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (_: Exception) { /* A foreground search validates the source and reports errors. */ }
        }
    }

    override fun onResume() {
        releaseDialogs.forgetSnapshot()
        logChatRestore("resume", "selectionReady=$selectionReady controllerReady=${controller.ready} dataBusy=${controller.dataBusy}")
        RuntimeDiagnostics.event(RuntimeDiagnostics.Stage.ACTIVITY_RESUME, RuntimeDiagnostics.Code.BEGIN,
            count = lifecycleTraceId, size = if (selectionReady) 1 else 0)
        super.onResume(); chatReturnRefresh = null; suspendMessageActionEditor(); voiceForeground = true; speechHost.setForeground(true)
        initialChatReadFailed = false
        controller.replyAdmission.surface(this, selected?.id?.takeIf { completionPageReadable() })
        if (continuingVoiceCall() && !microphoneGranted()) invalidateConfiguredVoice()
        val pendingCall = pendingFloatingCallAction
        pendingFloatingCallAction = null
        val returnToCall = pendingCall != null && voiceCallServiceReady && floatingCall.isShowing(pendingCall.first) &&
            shownVoiceCall()?.let { it.sessionKey == pendingCall.first && it.presentation != DoubaoCallPresentation.CLOSING } == true
        refreshFloatingCall()
        resumeOrdinaryDialogActions()
        if (returnToCall && pendingCall != null) {
            sidebarVisible = false
            retainedPage = "chat"
            pendingCall.second()
        }
        if (retainedPage == "session-gateway" && gatewayReloadPending) loadSessionGateway(restore = true)
        chatReferencePick?.pickerAway = false
        editImagePick?.pickerAway = false
        settleEditImages()
        subAgentSourceRevision++
        refreshUnknownBranchOutcome()
        // Re-render fresh entry callbacks; none captured while backgrounded gains authority here.
        contextManagementEntryEpoch++
        val contextPage = contextManagementPage
        val contextEpoch = contextManagementEntryEpoch
        window.decorView.post { resumeContextManagementPage(contextPage, contextEpoch) }
        browserVisualEpoch++
        controller.providerBalances.onResume(lifecycleScope, android.os.SystemClock.uptimeMillis())
        prepareSearchText()
        if (retainedPage == "chat") refreshConfirmedModelLabel()
        RuntimeDiagnostics.event(RuntimeDiagnostics.Stage.HISTORY_RECEIPT, RuntimeDiagnostics.Code.CHAT_HISTORY_RESUME,
            count = controller.dataRevision, size = historyRequestSerial)
        if (selectionReady && displayWindow == null && !streamPending()) {
            // Resuming is not a new message snapshot. Keep stable workflow rows and scroll state;
            // actual controller/history changes publish a remapped snapshot through refresh().
            publishChat(rowsChanged = false)
        } else refresh() // Resume an initial read cancelled by onPause.
        if (retainedPage == "chat" && selected?.id?.value == chatState.conversationKey)
            chatActivityReturns.resumed(chatState)
        else chatActivityReturns.clear()
        prepareMessageActionSnapshot()
        if (retainedPage == "platform-settings") platformSettingsRevision++
        controller.attachVideoUi(videoUi)
        settleRetainedVideoReceipt()
        controller.recoverVideos { if (activityUsable()) publishChat() }
        (application as ChatApplication).petSettingsNavigator = openPetSettings
        pets.refreshOverlayPermission()
        refreshRateWindowResumed = true; applyPreferredRefreshRate()
        window.decorView.post(refreshRateRequest)
        RuntimeDiagnostics.event(RuntimeDiagnostics.Stage.ACTIVITY_RESUME, RuntimeDiagnostics.Code.END,
            count = lifecycleTraceId, size = if (selectionReady) 1 else 0)
    }
    private fun applyPreferredRefreshRate() {
        if (!refreshRateWindowResumed || refreshRateRequestRelinquished || isFinishing || isDestroyed) return
        val attributes = window.attributes
        if (requestedPreferredRefreshRate != null && attributes.preferredRefreshRate != requestedPreferredRefreshRate) {
            refreshRateRequestRelinquished = true
            return
        }
        val rate = highestSupportedRefreshRate(window.decorView.display?.supportedModes?.map { it.refreshRate }.orEmpty())
        if (rate <= 0f) return
        if (attributes.preferredRefreshRate == rate) {
            requestedPreferredRefreshRate = rate
            return
        }
        if (previousPreferredRefreshRate == null) previousPreferredRefreshRate = attributes.preferredRefreshRate
        requestedPreferredRefreshRate = rate; attributes.preferredRefreshRate = rate; window.attributes = attributes
    }
    private fun releasePreferredRefreshRate() {
        val previous = previousPreferredRefreshRate
        if (previous != null && window.attributes.preferredRefreshRate == requestedPreferredRefreshRate) {
            val attributes = window.attributes; attributes.preferredRefreshRate = previous; window.attributes = attributes
        }
        previousPreferredRefreshRate = null; requestedPreferredRefreshRate = null
    }
    override fun onPostResume() {
        super.onPostResume()
        controller.attachCommandApprovalUi(commandApprovalUi)
        controller.attachToolLocationUi(toolLocationUi)
        // ActivityResult can arrive before RESUMED. Do not open a provider until then.
        val browserTarget = browserResumeTarget
        val browserEpoch = browserVisualEpoch
        window.decorView.post {
            if (browserTarget != null && browserTarget.owner == null) {
                resumeBrowserVisualPage(browserTarget, browserEpoch)
            }
            if (generationResumed() && generationInputsDelegate.isInitialized()) generationInputs.resume()
            presentBackupImportResult()
            settleChatReference()
            settleEditImages()
            consumeOpenedAttachments()
        }
    }
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ChatGeometryTrace.active && sidebarVisible) {
            val phase = when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> "down"
                MotionEvent.ACTION_UP -> "up"
                MotionEvent.ACTION_CANCEL -> "cancel"
                else -> null
            }
            if (phase != null) sidebarInputSample("window", phase, "down_uptime_ms" to ev.downTime)
        }
        return super.dispatchTouchEvent(ev)
    }

    override fun onPause() {
        searchWarmSignal?.cancel(); searchWarmSignal = null
        searchWarmJob?.cancel(); searchWarmJob = null
        controller.replyAdmission.detach(this)
        voiceForeground = false
        if (voiceCallModelPicker) dismissChatModels()
        voiceThinkingVisit = null
        voiceThinkingPicker = null
        refreshFloatingCall()
        chatReturnRefresh = null
        suspendMessageActionEditor()
        suspendOrdinaryDialogActions()
        resetRootExitConfirmation()
        cancelPaneConversationSelection()
        controller.detachCommandApprovalUi(commandApprovalUi)
        controller.detachToolLocationUi(toolLocationUi)
        toolLocationQuestion?.answer(null)
        toolLocationDialog?.dismiss()
        revokeCommandApproval()
        if (retainedPage == "session-gateway") {
            gatewayOwner?.revoke()
            gatewayReloadPending = true; gatewayReplacementAuthorized = false
        }
        revokeContextManagementEntry(closeRoute = false, preservePresentation = true)
        historySearchEpoch++
        val mediaPicker = pendingGenerationMediaOriginal
        val preserveMedia = mediaPicker != null && mediaPicker.pickerHopPending && mediaPicker.active.get() &&
            generationMediaVisit === mediaPicker.active && pendingBackupRequest == mediaPicker.requestCode &&
            retainedPage == "chat" && !sidebarVisible && selected?.id?.value == mediaPicker.binding.conversationId
        mediaPicker?.pickerHopPending = false

        closeBrowserVisualVisit(clearTarget = false)
        chatReferencePick?.let { request ->
            val preserve = request.live && request.firstPickerHop && !request.returned &&
                chatReferenceAvailable() && chatReferenceMatches(request)
            referenceTrace(request.tree, if (preserve) EntryPhase.PICKER_LEFT else EntryPhase.PICKER_REVOKED_ON_PAUSE)
            request.firstPickerHop = false; request.pickerAway = preserve
            if (!preserve) revokeChatReferencePick(preserveShortcut = true)
        }
        editImagePick?.let { request ->
            val preserve = request.live && request.firstPickerHop && !request.returned &&
                request.visit === inlineMessageEditor?.visit && chatReferenceAvailable()
            request.firstPickerHop = false; request.pickerAway = preserve
            if (!preserve) { request.live = false; request.host.cancelSelection(request.selection) }
        }
        modelSaveOwner?.revoke(); modelSaveOwner = null
        gptSpeedSaveOwner?.revoke(); gptSpeedSaveOwner = null
        subAgentModelSource.clear()
        revokePlatformActionVisit()
        // Pending location UI cannot survive backgrounding. An already handed-off external GUI
        // overlay MUST survive this pause so the user can switch to the actual target app.
        taskLocationVisit?.let(::cancelTaskLocation)
        // The outstanding DocumentsUI needs this pause to return its one-shot result.
        // Once consumed, a copy owns only this visit's atomic flag: backgrounding
        // revokes it, even if a blocked provider has not returned (not a drain).
        val picker = pendingBrowserDownload
        if (picker == null || pendingBackupRequest != picker.requestCode ||
            !browserDownloadVisitCurrent(picker.visit)) cancelBrowserDownloadVisit(preservePresentation = true)
        controller.invalidateVideo(videoUi, VideoRouteInvalidation.ACTIVITY_PAUSE)
        videoDialog?.dismiss(); videoDialog = null
        (application as ChatApplication).let { app ->
            if (app.petSettingsNavigator === openPetSettings) app.petSettingsNavigator = null
        }
        voiceConversationDialogOwner = null
        unknownBranchOutcome = null // unmount only; the controller receipt is not consumed
        stopCascadeVoice()
        pauseNonCallVoice()
        dictationHost.invalidate()
        offlineHost.invalidate()
        cancelShizukuEditor()
        // Exempt ONLY the exact first external-picker hop. The approval UI is unmounted;
        // all unrelated editors still revoke, and worker/background pauses cannot resume it.
        val selectionOnly = generationInputsDelegate.isInitialized() && generationInputs.pause()
        val staticPicker = pendingStaticOriginal
        val preserveStatic = staticPicker != null && staticPicker.pickerHopPending &&
            pendingBackupRequest == staticPicker.requestCode && staticPicker.active.get() &&
            staticGenerationVisit === staticPicker.active && retainedPage == "chat" && !sidebarVisible &&
            selected?.id?.value == staticPicker.output.destination.conversationId
        // Only the first DocumentsUI hop survives. A later unrelated pause must revoke even
        // when the picker never returned; a consumed save keeps only its original atomic visit.
        staticPicker?.pickerHopPending = false
        cancelBrowserEditor(preserveGenerationSelection = selectionOnly, preserveStaticSelection = preserveStatic,
            preserveMediaSelection = preserveMedia, preserveOutputPresentation = true)
        speechHost.setForeground(false)
        refreshRateWindowResumed = false; window.decorView.removeCallbacks(refreshRateRequest)
        if (selectionReady) selections[selected?.id] = selectionStart to selectionEnd
        // A returned backup URI may show a one-shot confirmation. Unlike the external
        // DocumentsUI hop itself, that approval must not survive a background transition.
        // A fresh foreground visit must choose the file again.
        val preserveExportPicker = pendingBackupRequest in setOf(101, 103) && backupExportPickerHopPending &&
            backupExportPageCurrent(pendingBackupExportOwner)
        backupExportPickerHopPending = false
        if (!preserveExportPicker) revokeBackupExportPage()
        val preserveBackupPicker = pendingBackupRequest == 107 && backupImportPickerHopPending &&
            backupImportVisit != null && retainedPage == "backup"
        backupImportPickerHopPending = false
        if (!preserveBackupPicker) {
            backupImportVisit = null
            pendingBackupImportResult = null
            if (prompt?.backup == true) prompt = null
            cancelRestorePreview()
        }
        super.onPause()
    }
    override fun onStop() {
        if (retainedPage == "chat" && selected?.id?.value == chatState.conversationKey)
            chatActivityReturns.stop(chatState)
        else chatActivityReturns.clear()
        RuntimeDiagnostics.event(RuntimeDiagnostics.Stage.ACTIVITY_STOP, RuntimeDiagnostics.Code.BEGIN, count = lifecycleTraceId)
        closeBrowserVisualVisit(clearTarget = false)
        if (chatReferencePick?.pickerAway != true) revokeChatReferencePick(preserveShortcut = true)
        revokePlatformActionVisit()
        revokeContextManagementEntry(closeRoute = false, preservePresentation = true)
        suspendMessageActionEditor()
        gatewayOwner?.revoke()
        controller.invalidateVideo(videoUi, VideoRouteInvalidation.ACTIVITY_STOP)
        // Idempotent fallback as well as the earlier onPause cancellation.
        voiceForeground = false
        refreshFloatingCall()
        voiceConversationDialogOwner = null
        stopCascadeVoice()
        pauseNonCallVoice()
        dictationHost.invalidate()
        offlineHost.invalidate()
        speechHost.setForeground(false)
        super.onStop()
    }
    override fun onDestroy() {
        sidebarSwitchTrace?.finish("destroyed")
        sidebarSwitchTrace = null
        logChatRestore("destroy", "selectionReady=$selectionReady changingConfigurations=$isChangingConfigurations finishing=$isFinishing")
        controller.replyAdmission.detach(this)
        RuntimeDiagnostics.event(RuntimeDiagnostics.Stage.ACTIVITY_DESTROY, RuntimeDiagnostics.Code.BEGIN,
            count = lifecycleTraceId, size = if (isChangingConfigurations) 1 else 0)
        floatingCallClosed = true
        pendingFloatingCallAction = null
        chatReturnRefresh = null
        toolPresentations.clear()
        suspendOrdinaryDialogActions()
        humanBrowsers.values.forEach { it.close() }
        humanBrowsers.clear()
        cancelGenerationMedia()
        revokeBackupExportPage()
        closeBrowserVisualVisit()
        revokeChatReferencePick(); chatReferencePick = null
        modelSaveOwner?.revoke(); modelSaveOwner = null
        gptSpeedSaveOwner?.revoke(); gptSpeedSaveOwner = null
        paneRefreshClosed = true
        paneRefreshSerial++
        paneRefreshPending = false
        revokePlatformActionVisit()
        taskLocationVisit?.let(::cancelTaskLocation)
        if (revokeContextManagementEntry()) editorGeneration++
        cancelDeferredOpenedBackup()
        revokeTerminalJobsVisit()
        cancelBrowserDownloadVisit()

        invalidateMessageActionEditor()
        reconnectSettingsPageOwner?.revoke()
        reconnectSettingsPageOwner = null
        gatewayOwner?.revoke(); gatewayOwner = null
        gatewayEditing = null; gatewayProviderEditor = null; gatewayDraft = null
        cancelGuiEditor()
        fenceVideoRoute(VideoRouteInvalidation.ACTIVITY_DESTROY)
        controller.detachVideoUi(videoUi)
        pendingTextSend?.let { controller.detachTextSendUi(it.ticket) }
        linuxSettingsVisit = null
        linuxSettingsPageOwner?.close()
        linuxSettingsPageOwner = null
        generationSettingsVisit?.active?.set(false)
        generationSettingsVisit = null
        titleSettingsPageOwner?.revoke()
        titleSettingsPageOwner = null
        compressionSettingsPageOwner?.revoke()
        compressionSettingsPageOwner = null
        mcpSettingsPageOwner?.revoke()
        mcpSettingsPageOwner = null
        browserSettingsPageOwner?.revoke()
        browserSettingsPageOwner = null
        hapticsHost?.close(); hapticsHost = null
        voiceForeground = false
        refreshFloatingCall()
        voiceConversationDialogOwner = null
        revokeUniversalVoice()
        if (universalVoiceDelegate.isInitialized()) universalVoice.close()
        universalUnobserve?.invoke(); universalUnobserve = null
        voiceCompressionObservation?.close(); voiceCompressionObservation = null
        try { cascadeVoice.dispose() } catch (_: Exception) { toast("级联音频释放未确认") }
        invalidateConfiguredVoice()
        if (floatingCallDelegate.isInitialized()) floatingCall.close()
        dictationHost.close()
        offlineHost.close()
        interactiveModeObservation?.close()
        interactiveModeObservation = null
        cancelShizukuEditor()
        cancelBrowserEditor()
        if (generationInputsDelegate.isInitialized()) generationInputs.close()
        imageHost.close()
        speechHost.close()
        activityCallbacksAllowed = false; refreshRateWindowResumed = false
        window.decorView.removeCallbacks(refreshRateRequest); releasePreferredRefreshRate(); dismissChatModels()
        cancelRestorePreview(); prompt = null
        controller.unobserve(listener); super.onDestroy()
    }
    private fun pageBackPreviewTarget(): String? = when (retainedPage) {
        "chat" -> null
        "backup", "subagents", "appearance", "haptics", "voice-settings", "browser-settings", "mcp-settings",
        "gui-settings", "compression-settings", "reconnect-settings", "pet-settings",
        "vision-settings", "session-gateway", "balance-settings", "title-model-settings", "platform-settings" -> "settings"
        "generation-settings" -> "settings"
        "legacy-library" -> "backup"
        "terminal" -> terminalReturnPage
        "linux-settings", "chat-workspace" -> linuxSettingsReturnPage
        "usage" -> usageReturnPage
        "providers" -> providersReturnPage
        "skills" -> skillsReturnPage
        "offline-speech" -> offlineSpeechReturnPage
        "pet-model-settings" -> "pet-settings"
        "assistant-edit" -> if (assistantEditReturnPage == "chat" && assistantEditReturnToSidebar)
            "chat-sidebar" else assistantEditReturnPage
        "conversation-search", "message-search" -> searchPage?.returnPage
        "history-search" -> null
        else -> "chat"
    }

    private fun returnToChat() = returnToChat(refreshState = true)

    private fun returnToChat(refreshState: Boolean): Unit = ReplayFrameProbe.timed(ReplayFrameProbe.Area.RETURN_HANDLER) {
        commitChatReturn(refreshState)
    }

    private fun commitChatReturn(refreshState: Boolean) {
        dismissSidebarState()
        dismissChatModels(); modelDraft = null; editingSettings = null; editingCatalogIdentity = null; modelEditingOwner = null; modelError = null
        cancelRestorePreview(); prompt = null; searchPage = null; retainedPage = "chat"
        if (activityUsable() && voiceForeground) {
            val pending = chatReturnRefresh?.takeIf { it.conversation == selected?.id && it.editor == editorGeneration }
            if (pending == null) chatReturnRefresh = ChatReturnRefresh(selected?.id, editorGeneration, refreshState)
            else pending.full = pending.full || refreshState
            ReplayFrameProbe.timed(ReplayFrameProbe.Area.RETURN_ADMIT) {
                chatState = chatState.copy(composer = withComposerAdmission(chatState.composer))
            }
        }
    }

    private fun finishChatReturn(request: ChatReturnRefresh?): Unit = ReplayFrameProbe.timed(ReplayFrameProbe.Area.RETURN_IDLE) {
        settleChatReturn(request)
    }

    private fun settleChatReturn(request: ChatReturnRefresh?) {
        if (request == null || chatReturnRefresh !== request || !activityUsable() || !voiceForeground ||
            retainedPage != "chat" || !lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) return
        chatReturnRefresh = null
        if (request.conversation != selected?.id || request.editor != editorGeneration) return
        // Adopt receipts only after the existing transition has finished, never inside its commit.
        ReplayFrameProbe.timed(ReplayFrameProbe.Area.RESUME) {
            if (request.full || streamPending() || controller.videoSendState() != null) refresh() else publishChat(rowsChanged = false)
        }
    }
    private fun openSkillManagement() {
        skillsReturnPage = if (retainedPage == "settings") "settings" else "chat"
        retainedPage = "skills"
    }
    private fun closeSkillsPage() {
        if (!activityUsable() || retainedPage != "skills") return
        if (skillsReturnPage == "settings") retainedPage = "settings" else returnToChat(refreshState = false)
    }
    private fun openGenerationSettings() {
        requireActivityUsable()
        generationSettingsVisit?.active?.set(false)
        generationSettingsVisit = GenerationSettingsVisit(GenerationSettingsEditor(applicationContext))
        retainedPage = "generation-settings"
    }
    private fun openCompressionSettings() {
        requireActivityUsable()
        compressionSettingsPageOwner?.revoke()
        compressionSettingsPageOwner = app.daiyu.android.context.CompressionSettingsEditor(applicationContext)
        retainedPage = "compression-settings"
    }
    private fun openReconnectSettings() {
        requireActivityUsable()
        reconnectSettingsPageOwner?.revoke()
        reconnectSettingsPageOwner = app.daiyu.android.model.reconnect.ReconnectSettingsSaveOwner()
        retainedPage = "reconnect-settings"
    }
    private fun openBrowserSettings() {
        requireActivityUsable()
        browserSettingsPageOwner?.revoke()
        browserSettingsPageOwner = app.daiyu.android.browser.BrowserSettingsSaveOwner()
        retainedPage = "browser-settings"
    }
    @Composable private fun TerminalLoadingPage(
        state: app.daiyu.android.terminal.TerminalApplicationState,
        onBack: () -> Unit,
        title: String = "终端",
        compactTitle: Boolean = false,
        settingsStyle: Boolean = false,
    ) {
        val content: androidx.compose.foundation.lazy.LazyListScope.() -> Unit = {
            item {
                app.daiyu.android.ui.screens.settings.SettingsNote(
                    if (state == app.daiyu.android.terminal.TerminalApplicationState.Unavailable)
                        "本地 Linux 配置验证失败，请检查配置后重试"
                    else "正在工作线程验证本地 Linux 配置…",
                    error = state == app.daiyu.android.terminal.TerminalApplicationState.Unavailable)
            }
        }
        if (settingsStyle) app.daiyu.android.ui.screens.settings.SettingsScaffoldPage(
            title = title, onBack = onBack, content = content,
        ) else app.daiyu.android.ui.components.MiuixScaffoldPage(
            title = title, onBack = onBack, compactTitle = compactTitle, content = content,
        )
    }
    private fun openLinuxSettings(filesOnly: Boolean = false,
        initialDelivery: app.daiyu.android.delivery.DeliveryWorkspaceLocation? = null) {
        requireActivityUsable()
        deliveryWorkspaceLocation = initialDelivery
        val route = if (filesOnly) "chat-workspace" else "linux-settings"
        linuxSettingsReturnPage = app.daiyu.android.ui.navigation.linuxSettingsBackTarget(
            retainedPage, terminalReturnPage, linuxSettingsReturnPage, filesOnly)
        linuxSettingsPageOwner?.close()
        val visit = Any()
        linuxSettingsVisit = visit
        linuxSettingsPageOwner = null
        retainedPage = route
        lifecycleScope.launch {
            val state = terminalProvider.state.first {
                it != app.daiyu.android.terminal.TerminalApplicationState.Loading
            }
            if (activityUsable() && retainedPage == route && linuxSettingsVisit === visit &&
                state is app.daiyu.android.terminal.TerminalApplicationState.Ready) {
                linuxSettingsPageOwner = state.application.settings.enterPage()
            }
        }
    }
    private fun closeLinuxSettingsPage() {
        if (!activityUsable() || retainedPage !in setOf("linux-settings", "chat-workspace")) return
        when (linuxSettingsReturnPage) {
            "terminal" -> { terminalPageOwner = Any(); retainedPage = "terminal" }
            "chat" -> returnToChat()
            else -> retainedPage = "settings"
        }
    }
    private fun terminalPageCurrent(page: Any) = activityUsable() && voiceForeground &&
        retainedPage == "terminal" && terminalPageOwner === page && !sidebarVisible
    private var terminalWorkspaceCreation: Any? = null
    private fun createTerminalSession(page: Any, initialText: String? = null) {
        if (!terminalPageCurrent(page) || terminalWorkspaceCreation != null) return
        val application = (terminalProvider.state.value as? app.daiyu.android.terminal.TerminalApplicationState.Ready)
            ?.application ?: return
        val conversation = selected?.id
        val before = application.terminalSessions.state.value
        val creation = Any()
        terminalWorkspaceCreation = creation
        lifecycleScope.launch {
            val pending = java.util.concurrent.atomic.AtomicReference<app.daiyu.android.workspace.ConversationWorkspaceRun?>()
            try {
                withContext(Dispatchers.IO) { pending.set(controller.freezeConversationWorkspaceOnWorker(conversation)) }
                val frozen = checkNotNull(pending.get())
                val current = application.terminalSessions.state.value
                if (!terminalPageCurrent(page) || selected?.id != conversation || current.simple != before.simple ||
                    current.linuxSelected != before.linuxSelected ||
                    (initialText != null && current.activeSessionId != before.activeSessionId)) return@launch
                val reference = frozen.resolved.rootfs?.let {
                    app.daiyu.android.terminal.LinuxGenerationRef(it.environmentId, it.generation)
                } ?: application.terminalOwner.host.state.value.linux.selected
                val directory = frozen.terminal(reference)
                if (application.terminalSessions.create(conversation, directory, frozen)) {
                    pending.set(null)
                    if (initialText != null) application.terminalSessions.send(
                        application.terminalSessions.state.value.activeSessionId, initialText, conversation)
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (_: Exception) { if (terminalPageCurrent(page)) toast("会话工作区不可用，无法创建终端") }
            finally {
                pending.getAndSet(null)?.close()
                if (terminalWorkspaceCreation === creation) terminalWorkspaceCreation = null
            }
        }
    }
    private fun openTerminal() {
        requireActivityUsable()
        terminalReturnPage = app.daiyu.android.ui.navigation.terminalBackTarget(
            retainedPage, terminalReturnPage, linuxSettingsReturnPage)
        terminalPageOwner = Any()
        retainedPage = "terminal"
    }
    private fun closeTerminalPage() {
        when (terminalReturnPage) {
            "settings" -> retainedPage = "settings"
            "linux-settings" -> openLinuxSettings()
            "chat-workspace" -> openLinuxSettings(filesOnly = true)
            else -> returnToChat()
        }
    }
    private fun openUsagePage(returnPage: String) {
        usageReturnPage = returnPage
        retainedPage = "usage"
    }
    private fun closeUsagePage() {
        if (usageReturnPage == "settings") retainedPage = "settings" else returnToChat()
    }
    private fun openSettingsRoute(route: FeatureRoute) {
        when (route) {
            FeatureRoute.MODEL_SETTINGS -> modelSettings()
            FeatureRoute.BALANCE_SETTINGS -> retainedPage = "balance-settings"
            FeatureRoute.BACKUP -> backupMenu()
            FeatureRoute.SIDEBAR -> { returnToChat(); openSidebar() }
            FeatureRoute.MANAGE_CHATS -> { updatePane(); retainedPage = "manage" }
            FeatureRoute.USAGE_STATS -> openUsagePage("settings")
            FeatureRoute.CONVERSATIONS -> chooseConversation()
            FeatureRoute.CONVERSATION_SEARCH -> searchConversations()
            FeatureRoute.FOLDERS -> browseFolders()
            FeatureRoute.SKILLS -> openSkillManagement()
            FeatureRoute.TERMINAL -> Unit
            FeatureRoute.LINUX_SETTINGS -> openLinuxSettings()
            FeatureRoute.MCP_SETTINGS -> {
                requireActivityUsable()
                mcpSettingsPageOwner?.revoke()
                mcpSettingsPageOwner = app.daiyu.android.mcp.McpSettingsOwner()
                retainedPage = "mcp-settings"
            }
            FeatureRoute.BROWSER_SETTINGS -> openBrowserSettings()
            FeatureRoute.RECONNECT_SETTINGS -> openReconnectSettings()
            FeatureRoute.GUI_SETTINGS -> { requireActivityUsable(); retainedPage = "gui-settings" }
            FeatureRoute.TITLE_MODEL_SETTINGS -> {
                requireActivityUsable()
                titleSettingsPageOwner?.revoke()
                titleSettingsPageOwner = app.daiyu.android.title.TitleModelSettingsEditor { controller.titleSettings }
                retainedPage = "title-model-settings"
            }
            FeatureRoute.COMPRESSION_SETTINGS -> openCompressionSettings()
            FeatureRoute.GENERATION_SETTINGS -> openGenerationSettings()
            FeatureRoute.PET_SETTINGS -> retainedPage = "pet-settings"
            FeatureRoute.AUXILIARY_VISION_SETTINGS -> retainedPage = "vision-settings"
            // Settings entries are navigation, never implicit execution/send/stop operations.
            FeatureRoute.CHAT, FeatureRoute.USER_MESSAGE -> Unit
        }
    }
    private fun retainsChatThumbnails(page: String): Boolean = when (page) {
        "chat", "context-management", "history-search", "browser" -> true
        else -> false
    }

    private fun openSidebar() { guard {
        cancelPaneConversationSelection()
        cancelShizukuEditor()
        cancelBrowserEditor()
        updatePane(); speechHost.setVisible(false)
        imageHost.setVisible(false, selected?.id?.value, keepThumbnails = retainsChatThumbnails(retainedPage))
        // Opening the drawer changes input ownership, not message history. Actual row
        // updates still arrive through the controller, media and history callbacks.
        sidebarVisible = true; publishChat(rowsChanged = false)
    } }
    private fun dismissSidebarState() {
        sidebarVisible = false; speechHost.setVisible(retainedPage == "chat")
        // returnToChat calls this before changing the route. A covering sheet must not
        // drop the thumbnail lease during that intermediate visibility update.
        imageHost.setVisible(retainedPage == "chat", selected?.id?.value,
            keepThumbnails = retainsChatThumbnails(retainedPage))
    }
    // Only the drawer's own dismiss callback returns to the same chat. Programmatic
    // dismissals also serve other routes and retain their synchronous refresh below.
    private fun onDrawerDismissed() {
        if (!sidebarVisible || retainedPage != "chat") return
        dismissSidebarState()
        if (!activityUsable() || !voiceForeground) return
        // Restore input immediately, but don't remap a hydrated, unchanged conversation
        // in the drawer's final frame. Display-only windows still need authoritative rows.
        val full = displayWindow != null || refreshHistoryTailConversation != null ||
            dataRevision != controller.dataRevision || titleRevision != controller.titleRevision ||
            modelDeletionRevision != controller.modelDeletionRevision || controlOwner != null ||
            !selectionReady || !controller.ready || controller.dataBusy || pendingTextSend != null ||
            controller.textSendState() != null || controller.activeFor(selected?.id) != null || chatReturnRefresh?.full == true
        chatReturnRefresh = ChatReturnRefresh(selected?.id, editorGeneration, full)
        chatState = chatState.copy(composer = withComposerAdmission(chatState.composer))
    }
    private fun dismissSidebar() {
        dismissSidebarState()
        if (activityUsable()) refresh()
    }
    private fun paneRefreshAllowed() = !paneRefreshClosed && activityUsable() &&
        controller.ready && !controller.dataBusy &&
        controller.problem?.startsWith("会话恢复失败") != true

    private fun selectPaneFolder(id: String?) {
        val currentPane = paneState
        if (currentPane.selectedFolderId == id) return
        // A folder tap changes the view, not the data revision or in-flight refresh.
        paneState = currentPane.copy(selectedFolderId = id, conversations = paneConversationsByFolder[id].orEmpty())
    }

    private fun updatePane() = requestPaneRefresh(invalidate = true)

    private fun requestPaneRefresh(invalidate: Boolean) {
        if (invalidate) paneRefreshSerial++
        paneRefreshPending = paneRefreshAllowed()
        if (!paneRefreshPending || paneRefreshRunning) return
        paneRefreshRunning = true
        lifecycleScope.launch {
            try {
                while (paneRefreshPending && paneRefreshAllowed()) {
                    paneRefreshPending = false
                    val request = paneRefreshSerial
                    val data = controller.dataRevision
                    val title = controller.titleRevision
                    val active = controller.activeRunOwners()
                    val read = paneSnapshotReader
                    val projection = try {
                        withContext(Dispatchers.IO) {
                            val snapshot = read(active.lastOrNull()?.first)
                            val activeIds = active.mapTo(hashSetOf()) { it.first.value }
                            val rows = snapshot.conversations.map { row ->
                                val isActiveRun = row.id in activeIds
                                if (row.isActiveRun == isActiveRun) row else row.copy(isActiveRun = isActiveRun)
                            }
                            snapshot.copy(conversations = rows) to rows.groupBy { it.folderId }
                        }
                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        null
                    }
                    if (!paneRefreshAllowed()) break
                    val currentActive = controller.activeRunOwners()
                    if (request != paneRefreshSerial || data != controller.dataRevision ||
                        title != controller.titleRevision || active != currentActive) {
                        paneRefreshPending = true
                        continue
                    }
                    if (projection == null) {
                        if (!paneReadFailureReported) {
                            paneReadFailureReported = true
                            toast("会话列表读取失败")
                        }
                        continue
                    }
                    paneReadFailureReported = false
                    val (snapshot, byFolder) = projection
                    paneConversationsByFolder = byFolder
                    val currentPane = paneState
                    paneState = currentPane.copy(
                        conversations = byFolder[currentPane.selectedFolderId].orEmpty(),
                        historyConversations = snapshot.conversations,
                        selectedConversationId = pendingPaneConversationId ?: selected?.id?.value,
                        folders = snapshot.folders,
                        conversationsLoaded = true,
                    )
                    publishedPane = snapshot
                    paneSnapshotRevision = PaneRevision(data, title, active)
                }
            } finally {
                paneRefreshRunning = false
                paneRefreshPending = false
            }
        }
    }
    private fun paneDisplayPreparationPending(id: ConversationId) =
        paneSelectionRequest != null && pendingPaneConversationId == id.value

    private fun reportSidebarSwitchDraw(owner: String?, generation: Long) {
        val landing = paneSelectionRequest as? SidebarHistoryLanding
        if (landing != null && landing.owner == owner && generation == editorGeneration) {
            landing.onDraw { resume -> window.decorView.post { resume() } }
        }
        val trace = sidebarSwitchTrace ?: return
        val drawerOpen = sidebarVisible
        if (trace.firstDraw(owner, generation, drawerOpen)) {
            sidebarInputSample("selection", "first_draw", "drawer_open" to drawerOpen)
            if (drawerOpen) trace.observeWindowSubmission(window.decorView) {
                chatState.conversationKey == owner && editorGeneration == generation && sidebarVisible
            }
        }
    }

    // A click during preparation owns the same single slot as an in-flight pane read.
    // Keep only the destination, never a stale editor/snapshot or a send to replay.
    private class PaneAfterSend(val ticket: ChatController.TextSendTicket, val source: ChatController.TextSendOwner,
        val id: String?, val target: ChatScrollRequest?, val historyPage: SearchPage?) // null id = explicit new chat

    private fun deferPaneForSend(id: String?, target: ChatScrollRequest? = null, historyPage: SearchPage? = null): Boolean {
        val ticket = pendingTextSend?.ticket ?: controller.textSendState()?.ticket ?: return false
        cancelPaneConversationSelection()
        paneSelectionRequest = PaneAfterSend(ticket, composerMediaOwner(), id, target, historyPage)
        pendingPaneConversationId = id
        if (id != null) paneState = paneState.copy(selectedConversationId = id)
        return true
    }

    private fun finishPaneSendWait(ticket: ChatController.TextSendTicket, source: ChatController.TextSendOwner?) {
        val next = paneSelectionRequest as? PaneAfterSend ?: return
        if (next.ticket !== ticket) return
        cancelPaneConversationSelection()
        if (source != next.source || !activityUsable() || !voiceForeground || !selectionReady ||
            !controller.ready || controller.dataBusy || controller.problem?.startsWith("会话恢复失败") == true ||
            pendingTextSend != null || controller.textSendState() != null) return
        val page = next.historyPage
        if (page == null && retainedPage != "chat" || page != null && (searchPage !== page || retainedPage != page.route)) return
        // Acceptance can turn a provisional draft into a conversation and replace the editor.
        // Start a fresh read only after the source receipt and successor draft have settled.
        if (next.id == null) guard { createNewConversation() }
        else selectPaneConversation(next.id, next.target, page)
    }

    // Main.immediate can run through finally before launch returns (even a dispatched
    // read can finish before its caller suspends). Publish first, never after cleanup.
    internal fun launchPaneSelection(block: suspend CoroutineScope.() -> Unit) {
        val task = lifecycleScope.launch(start = CoroutineStart.LAZY) {
            try { block() }
            finally {
                // A cancelled read can finish after a new selection has taken the slot.
                if (paneSelectionJob === coroutineContext[Job]) paneSelectionJob = null
            }
        }
        paneSelectionJob = task
        task.start()
    }

    private fun cancelPaneConversationSelection() {
        sidebarSwitchTrace?.finish("cancelled")
        sidebarSwitchTrace = null
        val job = paneSelectionJob
        paneTail = null
        paneSelectionRequest = null
        pendingPaneConversationId = null
        paneSelectionJob = null
        job?.cancel()
        paneState = paneState.copy(selectedConversationId = selected?.id?.value)
    }

    private fun openCommittedBranch(branch: Conversation) {
        // A successful branch adds a conversation without modifying the source editor. The
        // controller delivers this receipt before dispatchChanged(). Consume only its revision
        // so refresh() won't invalidate the editor captured by the asynchronous pane read.
        val committed = controller.dataRevision
        if (committed == dataRevision + 1) dataRevision = committed
        if (dataRevision != committed) return
        selectPaneConversation(branch.id.value)
    }

    private fun selectPaneConversation(id: String) = selectPaneConversation(id, null)

    private fun selectPaneConversation(id: String, target: ChatScrollRequest?, historyPage: SearchPage? = null) { guard {
        fun trace(code: HC, detail: Long = -1) {
            if (historyPage != null) RuntimeDiagnostics.historySearchJump(code, target?.historyTrace ?: -1, detail)
        }
        val initial = !selectionReady
        val sidebarSwitch = !initial && sidebarVisible && target == null
        if (sidebarSwitch) {
            // The highlighted destination can still be loading, or filling in older rows.
            if (pendingPaneConversationId == id) return@guard
            if (selected?.id?.value == id) {
                // A -> pending B -> A: retract B without replacing the still-mounted A.
                if (pendingPaneConversationId != null) cancelPaneConversationSelection()
                return@guard
            }
        }
        if (!initial && deferPaneForSend(id, target, historyPage)) return@guard
        check(controller.ready && !controller.dataBusy && controller.problem?.startsWith("会话恢复失败") != true)
        cancelPaneConversationSelection()
        val request = SidebarHistoryLanding(id)
        val owner = selected?.id
        val editor = editorGeneration
        trace(HC.HISTORY_HIT_SELECT_BEGIN)
        val switchTrace = if (sidebarSwitch) SidebarSwitchTrace(id, lifecycleTraceId).also {
            sidebarInputSample("selection", "accepted")
        } else null
        sidebarSwitchTrace = switchTrace
        if (initial) RuntimeDiagnostics.event(RuntimeDiagnostics.Stage.CHAT_RESTORE, RuntimeDiagnostics.Code.BEGIN,
            count = lifecycleTraceId)
        val read = paneConversationReader
        val prepare = panePresentationPreparer
        val readHistoryIndex = paneHistoryIndexReader
        paneSelectionRequest = request
        pendingPaneConversationId = id
        paneState = paneState.copy(selectedConversationId = id)
        launchPaneSelection {
            val started = android.os.SystemClock.elapsedRealtime()
            var published = false
            var revisionRetries = 0
            var timelineRetry: Pair<PaneRevision, PaneConversationSnapshot>? = null
            var phase = "read"
            if (initial) logChatRestore("read")
            try {
                while (paneSelectionRequest === request) {
                    phase = "read"
                    val attempt = revisionRetries
                    switchTrace?.stage("read", attempt)
                    val revision = currentPaneRevision()
                    val timestamps = appearance.messageTimestampsEnabled
                    val reuse = timelineRetry?.takeIf { it.first == revision }?.second
                    timelineRetry = null
                    val dispatchNs = if (switchTrace?.captureGeometry == true) System.nanoTime() else 0L
                    val snapshot = withContext(Dispatchers.IO) {
                        if (reuse != null) {
                            phase = "prepare"
                            switchTrace?.stage("timeline_refresh_begin", attempt)
                            val timeline = readPaneTimeline(reuse)
                            coroutineContext.ensureActive()
                            switchTrace?.stage("timeline_refresh_ready", attempt)
                            return@withContext reuse.copy(timeline = timeline)
                        }
                        switchTrace?.stage("recent_read_begin", attempt)
                        // A superseded IO read must stop at the next SQL slab, not
                        // after decoding an entire large owner beside its replacement.
                        val readSnapshot = HistoryReadStop.during(checkNotNull(coroutineContext[Job])) {
                            read(id)
                        } ?: return@withContext null
                        coroutineContext.ensureActive()
                        if (dispatchNs != 0L) readSnapshot.readTiming?.dispatched(dispatchNs)
                        trace(HC.HISTORY_HIT_RECENT_READY, (readSnapshot.display?.rows?.size ?: readSnapshot.messages.size).toLong())
                        switchTrace?.stage("recent_read", attempt,
                            "rows=${readSnapshot.display?.rows?.size ?: readSnapshot.messages.size} deferred=${readSnapshot.display?.deferredRows ?: 0}")
                        phase = "prepare"
                        if (initial && revisionRetries == 0) logChatRestore("prepare",
                            "rows=${readSnapshot.display?.rows?.size ?: readSnapshot.messages.size} deferred=${readSnapshot.display?.deferredRows ?: 0}")
                        val context = coroutineContext
                        // A normal sidebar selection or mount can present the recent window first.
                        // Exact navigation may need the archived position before handing off.
                        val bookmark = if (initial && target == null) controller.viewportJournal.read(id) else null
                        val recentBookmark = bookmark != null &&
                            (readSnapshot.display?.rows?.any { it.second.id.value == bookmark.ownerMessageId }
                                ?: readSnapshot.messages.any { it.second.id.value == bookmark.ownerMessageId })
                        val needsBookmarkIndex = bookmark != null && !recentBookmark
                        val indexed = if ((initial || sidebarSwitch) && target == null &&
                            !needsBookmarkIndex && readSnapshot.display != null) null else {
                            switchTrace?.stage("old_history_begin", attempt)
                            val before = (readSnapshot.display?.rows ?: readSnapshot.messages).firstOrNull()?.first
                            try {
                                runInterruptible { readHistoryIndex(readSnapshot.conversation.id, before, timestamps, null) }.also {
                                    trace(HC.HISTORY_HIT_INDEX_READY, it.index.rows.size.toLong())
                                    switchTrace?.stage("old_history_ready", attempt, "rows=${it.index.rows.size}")
                                }
                            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                            catch (failure: Exception) {
                                // A missing optional bookmark must not prevent reopening recent history.
                                if (!needsBookmarkIndex) throw failure
                                null
                            }
                        }
                        val snapshot = readSnapshot.copy(indexedHistory = indexed,
                            scrollTarget = target ?: bookmark?.navigation(), sidebarSwitch = sidebarSwitch).forPanePresentation()
                        val prepared = preparePaneSnapshot(id, snapshot, prepare, revision.data,
                            includeThumbnails = !initial,
                            onStage = switchTrace?.let { timing -> { stage: String -> timing.stage(stage, attempt) } }) {
                            context.ensureActive()
                        }
                        prepared.readTiming?.prepared()
                        switchTrace?.stage("recent_prepared", attempt)
                        prepared
                    }?.forPanePresentation()
                    if (snapshot != null) trace(HC.HISTORY_HIT_PREPARED)
                    // A drawer gesture does not own the destination. Install a current
                    // snapshot immediately, even with a pointer still down on the drawer.
                    val routeCurrent = if (historyPage == null) initial || retainedPage == "chat"
                    else searchPage === historyPage && retainedPage == historyPage.route &&
                        lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)
                    if (paneSelectionRequest !== request || !activityUsable() ||
                        !routeCurrent || selected?.id != owner || editorGeneration != editor ||
                        (!initial && (pendingTextSend != null || controller.textSendState() != null)) ||
                        !controller.ready || controller.dataBusy || controller.problem?.startsWith("会话恢复失败") == true) {
                        trace(HC.HISTORY_HIT_OWNER_LOST)
                        return@launchPaneSelection
                    }
                    if (revision != currentPaneRevision()) {
                        switchTrace?.stage("revision_retry", attempt, "reason=pane")
                        trace(HC.HISTORY_HIT_REVISION_RETRY, (revisionRetries + 1).toLong())
                        if (revisionRetries++ == 0 && initial) logChatRestore("retry", "reason=paneRevision")
                        continue
                    }
                    if (snapshot == null) {
                        check(initial) { "会话不存在" }
                        select(null)
                        published = true
                        RuntimeDiagnostics.event(RuntimeDiagnostics.Stage.CHAT_RESTORE, RuntimeDiagnostics.Code.END,
                            count = lifecycleTraceId, size = 0)
                        break
                    }
                    if (snapshot.timeline != null && snapshot.timeline.revision != controller.timelineVersion(snapshot.conversation.id)) {
                        // This conversation changed during the read. Only
                        // reuse this request's prepared window, never a search index or
                        // a snapshot whose data/title/active owners no longer match.
                        if (sidebarSwitch && snapshot.display != null && snapshot.indexedHistory == null)
                            timelineRetry = revision to snapshot
                        switchTrace?.stage("revision_retry", attempt, "reason=timeline")
                        trace(HC.HISTORY_HIT_TIMELINE_RETRY, (revisionRetries + 1).toLong())
                        if (revisionRetries++ == 0 && initial) logChatRestore("retry", "reason=timelineRevision")
                        continue
                    }
                    phase = "publish"
                    val readTiming = snapshot.readTiming.takeIf { switchTrace?.captureGeometry == true }
                    val publishNs = if (readTiming == null) 0L else System.nanoTime()
                    if (readTiming != null && readTiming.preparedNs != 0L)
                        readTiming.returnUs = (publishNs - readTiming.preparedNs) / 1_000L
                    val imagesBefore = if (readTiming != null) imageHost.journalWrites else 0L
                    val videosBefore = if (readTiming != null) videoHost.journalWrites else 0L
                    switchTrace?.stage("publish_begin", attempt)
                    dataRevision = revision.data
                    titleRevision = revision.title
                    select(snapshot.conversation, snapshot)
                    if (historyPage != null) {
                        val serial = checkNotNull(chatState.scrollRequest).serial
                        returnToChat(refreshState = false)
                        // Keep the same dialog window mounted until the exact destination draws.
                        historyHitLanding = HistoryHitLanding(historyPage, serial)
                        // Bridge the selection attempt to the request serial used by the list.
                        trace(HC.HISTORY_HIT_PUBLISHED, serial)
                    }
                    published = true
                    switchTrace?.let {
                        it.published(editorGeneration, attempt)
                        sidebarInputSample("selection", "published")
                        if (readTiming != null) readTiming.publishUs = (System.nanoTime() - publishNs) / 1_000L
                        if (readTiming != null) it.readPublished(readTiming, attempt,
                            imageHost.journalWrites - imagesBefore, videoHost.journalWrites - videosBefore)
                    }
                    if (initial) RuntimeDiagnostics.event(RuntimeDiagnostics.Stage.CHAT_RESTORE, RuntimeDiagnostics.Code.END,
                        count = lifecycleTraceId, size = snapshot.display?.rows?.size?.toLong() ?: snapshot.messages.size.toLong())
                    val firstWindow = snapshot.display
                    val generation = editorGeneration
                    fun traceHistoryPublication(stage: String) {
                        if (sidebarSwitchTrace !== switchTrace || switchTrace == null || !sidebarVisible) return
                        switchTrace.historyPublished(chatState.conversationKey, editorGeneration, stage,
                            displayWindow?.rows?.size, displayWindow?.deferredRows, chatState.indexedPrefixSize, chatState.turns.size)
                    }
                    traceHistoryPublication("recent")
                    val historyTimeline = controller.timelineVersion(snapshot.conversation.id)
                    val joint = if (sidebarSwitch && firstWindow != null && firstWindow.rows.size <= 12 &&
                        firstWindow.matchesRunningTail(controller.activeFor(snapshot.conversation.id))) {
                        PaneTail(request, generation, historyRequestSerial, revision, historyTimeline, firstWindow).also {
                            paneTail = it
                            if (!sidebarVisible) refresh()
                        }
                    } else null
                    fun attachHistory(history: IndexedChatHistory) {
                        val ownRead = joint != null && joint === paneTail && joint.serial == historyRequestSerial &&
                            joint.read == refreshHistoryRequestSerial
                        val joined = ownRead && joint?.admitted == true && displayWindow == null &&
                            joint.window.matchesRunningTail(controller.activeFor(snapshot.conversation.id), shown)
                        // Both stages must belong to the original visit. A running reply may
                        // have advanced: only splice the archive into the CURRENT live state.
                        if (paneSelectionRequest !== request || chatState.conversationKey != id ||
                            history.index.conversation != snapshot.conversation.id || !paneRefreshAllowed() ||
                            retainedPage != "chat" || selected?.id != snapshot.conversation.id || editorGeneration != generation ||
                            revision != currentPaneRevision() || historyTimeline != controller.timelineVersion(snapshot.conversation.id) ||
                            timestamps != appearance.messageTimestampsEnabled || (displayWindow !== firstWindow && !joined) ||
                            (!ownRead && refreshHistoryLoading)) {
                            switchTrace?.historyWork(if (history.preview) SidebarSwitchTrace.HistoryWork.NEAR_REJECTED
                                else SidebarSwitchTrace.HistoryWork.INDEX_REJECTED, attempt)
                            return
                        }
                        val prefix = history.prefixSize(firstWindow?.rows?.firstOrNull()?.first)
                        // Delayed worker offers can only extend this visit's prefix.
                        if (history.preview && prefix <= chatState.indexedPrefixSize) return
                        if (prefix > chatState.indexedPrefixSize) {
                            chatState.indexedHistory?.takeIf { it.preview && it !== history }?.replacedOnMain = true
                        }
                        indexedHistory = history
                        indexedHistoryData = revision.data
                        indexedHistoryTimeline = historyTimeline
                        indexedHistoryTimestamps = timestamps
                        chatState = chatState.copy(indexedHistory = history, indexedPrefixSize = prefix)
                        app.daiyu.android.ui.screens.chat.conversation.ChatPageHostProbe.sampleAttach?.invoke(prefix, history.preview)
                        val stage = if (history.preview) "near" else "index"
                        switchTrace?.stage("history_${stage}_attached", attempt, "prefix=$prefix")
                        switchTrace?.historyWork(if (history.preview) SidebarSwitchTrace.HistoryWork.NEAR_ATTACHED
                            else SidebarSwitchTrace.HistoryWork.INDEX_ATTACHED, attempt, prefix)
                        traceHistoryPublication(stage)
                    }
                    if (sidebarSwitch && firstWindow != null && firstWindow.rows.isNotEmpty()) {
                        val before = firstWindow.rows.first().first
                        val selection = this
                        // Offers are immutable cumulative suffixes. While main is busy measuring a
                        // fling, replace a queued preview, not the job or its validity checks.
                        val pendingNear = java.util.concurrent.atomic.AtomicReference<IndexedChatHistory?>()
                        val offer: ((IndexedChatHistory) -> Unit)? = if (firstWindow.deferredRows == 0) null else { near ->
                            HistoryReadStop.checkActive()
                            switchTrace?.stage("history_near_prepared", attempt)
                            switchTrace?.historyWork(SidebarSwitchTrace.HistoryWork.NEAR_PREPARED, attempt, near.prefixSize(before))
                            if (pendingNear.getAndSet(near) == null) selection.launch {
                                val latest = pendingNear.getAndSet(null)
                                if (latest != null && paneSelectionRequest === request) request.offer { attachHistory(latest) }
                            }
                        }
                        switchTrace?.historyWork(SidebarSwitchTrace.HistoryWork.QUEUED, attempt)
                        val full = try {
                            runInterruptible(Dispatchers.IO) {
                                if (switchTrace != null) {
                                    sidebarArchiveTrace.set(SidebarArchiveTrace(switchTrace, attempt))
                                }
                                try {
                                    HistoryReadStop.during(checkNotNull(selection.coroutineContext[Job])) {
                                        readHistoryIndex(snapshot.conversation.id, before, timestamps, offer)
                                    }
                                }
                                finally { sidebarArchiveTrace.remove() }
                            }.also { switchTrace?.historyWork(SidebarSwitchTrace.HistoryWork.READ_READY, attempt, it.prefixSize(before)) }
                        } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                        catch (_: Exception) {
                            switchTrace?.historyWork(SidebarSwitchTrace.HistoryWork.READ_FAILED, attempt)
                            null
                        }
                        // A delayed preview must never shrink the final list, even if both finished in one frame.
                        request.finish()
                        if (full != null) attachHistory(full)
                    }
                    // A failed archive read must not strand the pane on a two-row tail.
                    // The bounded display reader is independent of the prepared archive.
                    val missingArchive = indexedHistory?.preview != false && (firstWindow?.deferredRows ?: 0) > 0
                    val smallArchive = indexedHistory?.takeUnless { it.preview }?.index?.takeIf { it.conversation == snapshot.conversation.id }
                        ?.rows?.size?.let { it <= 50 } == true
                    if (firstWindow != null && firstWindow.rows.isNotEmpty() && displayWindow === firstWindow &&
                        (missingArchive || smallArchive && !indexedLiveTail(snapshot.conversation.id, firstWindow)) &&
                        (firstWindow.deferredRows > 0 || firstWindow.rows.size >= 50)) {
                        // The complete archive fills the viewport. Only defer the optional
                        // second representation, never the history needed for first draw.
                        if (sidebarSwitch && firstWindow.deferredRows > 0) {
                            switchTrace?.historyWork(SidebarSwitchTrace.HistoryWork.EXPANSION_WAIT, attempt)
                            request.beforeExpansion()
                        }
                        if (paneSelectionRequest !== request || !paneRefreshAllowed() || retainedPage != "chat" ||
                            selected?.id != snapshot.conversation.id || editorGeneration != generation ||
                            revision != currentPaneRevision() || displayWindow !== firstWindow || refreshHistoryLoading) break
                        val expanded = try { withContext(Dispatchers.IO) {
                            val context = coroutineContext
                            switchTrace?.historyWork(SidebarSwitchTrace.HistoryWork.EXPANSION_READ, attempt)
                            val window = HistoryReadStop.during(checkNotNull(context[Job])) {
                                paneDisplayWindowReader(snapshot.conversation.id)
                            }.withTerminalPresentation(controller.activeFor(snapshot.conversation.id))
                            context.ensureActive()
                            // The payload budget can cap both reads at the same tail. Compose keeps
                            // the old value on equality; replacing only its identity-keyed tool cache
                            // would force mapDisplay to parse those results again on the main thread.
                            if (window == firstWindow || (missingArchive && window.rows.size <= firstWindow.rows.size))
                                return@withContext null
                            preparePaneSnapshot(id, snapshot.copy(display = window, presentations = null), prepare, revision.data) {
                                context.ensureActive()
                            }
                        }.also { switchTrace?.historyWork(SidebarSwitchTrace.HistoryWork.EXPANSION_READY, attempt, it?.display?.rows?.size) }
                        } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                        catch (_: Exception) {
                            switchTrace?.historyWork(SidebarSwitchTrace.HistoryWork.EXPANSION_FAILED, attempt)
                            null
                        }
                        if (expanded != null && expanded.display?.rows?.lastOrNull()?.first == firstWindow.rows.lastOrNull()?.first &&
                            paneSelectionRequest === request && activityUsable() &&
                            controller.ready && !controller.dataBusy && retainedPage == "chat" &&
                            controller.problem?.startsWith("会话恢复失败") != true &&
                            selected?.id == snapshot.conversation.id && editorGeneration == generation &&
                            revision == currentPaneRevision() && displayWindow === firstWindow && !refreshHistoryLoading &&
                            (expanded.timeline == null || expanded.timeline.revision == controller.timelineVersion(snapshot.conversation.id))) {
                            displayWindow = expanded.display?.withTerminalPresentation(controller.activeFor(snapshot.conversation.id))
                            expanded.timeline?.let { timeline ->
                                timelineEntries = timeline.entries
                                timelineReadRevision = timeline.revision
                                timelineReadAnchors = timeline.anchors
                            }
                            expanded.presentations?.let { toolPresentations = it }
                            installPreparedToolReceipts(expanded)
                            publishChat()
                            switchTrace?.historyWork(SidebarSwitchTrace.HistoryWork.EXPANSION_ATTACHED, attempt, displayWindow?.rows?.size)
                            traceHistoryPublication("expanded")
                        }
                    }
                    break
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                if (!published) trace(HC.HISTORY_HIT_CANCELLED)
                throw cancelled
            } catch (failure: Exception) {
                trace(HC.HISTORY_HIT_SELECT_FAILED)
                switchTrace?.stage("failed", revisionRetries, "type=${failure.javaClass.simpleName}")
                if (initial) logChatRestore("failed", "stage=$phase type=${failure.javaClass.simpleName}")
                if (paneSelectionRequest === request && activityUsable()) {
                    if (initial && !published && !selectionReady) {
                        initialChatReadFailed = true
                        RuntimeDiagnostics.event(RuntimeDiagnostics.Stage.CHAT_RESTORE, RuntimeDiagnostics.Code.FAILURE,
                            count = lifecycleTraceId)
                        publishChat()
                    } else {
                        RuntimeDiagnostics.uiOperationFailure(when (phase) {
                            "publish" -> UiOperationStep.PANE_PUBLISH
                            "prepare" -> UiOperationStep.PANE_PREPARE
                            else -> UiOperationStep.PANE_READ
                        }, failure)
                        toast("操作或保存失败")
                    }
                }
            } finally {
                if (!published) switchTrace?.finish("not_published", "retries=$revisionRetries")
                if (!published && switchTrace != null) sidebarInputSample("selection", "not_published")
                if (initial) logChatRestore("end",
                    "stage=$phase published=$published retries=$revisionRetries ms=${android.os.SystemClock.elapsedRealtime() - started}")
                if (paneSelectionRequest === request) {
                    paneTail?.let { pending ->
                        if (pending.request === request && pending.read == refreshHistoryRequestSerial &&
                            refreshHistoryLoading && !pending.admitted && pending.serial == historyRequestSerial &&
                            selected?.id?.let { indexedLiveTail(it, pending.window) } == true) pending.releasedTo = indexedHistory
                    }
                    paneTail = null
                    paneSelectionRequest = null
                    pendingPaneConversationId = null
                    if (activityUsable()) {
                        paneState = paneState.copy(selectedConversationId = selected?.id?.value)
                        if (published) refresh()
                    }
                }
            }
        }
    } }

    private fun prepareHistoryThumbnails(window: app.daiyu.android.storage.MessageDisplayWindow, id: ConversationId,
        cancelled: () -> Boolean): ImageChatHost.QueuedThumbnails {
        val images = linkedMapOf<app.daiyu.android.domain.MessageImageReference, androidx.compose.ui.graphics.ImageBitmap>()
        val videos = linkedMapOf<app.daiyu.android.media.video.MessageVideoReference, androidx.compose.ui.graphics.ImageBitmap>()
        var remaining = 12 * 1024 * 1024
        val media = window.rows.asReversed().asSequence().flatMap { (_, row) ->
            if (row.segments.isEmpty()) row.blocks.asReversed().asSequence()
            else row.segments.asReversed().asSequence().flatMap { it.blocks.asReversed().asSequence() }
        }.filter { it is MessageBlock.Image || it is MessageBlock.Video }.distinct().take(24)
        for (block in media) {
            if (remaining <= 0 || cancelled() || controller.isMainContextCompressing(id)) break
            fun retain(bitmap: android.graphics.Bitmap, save: (androidx.compose.ui.graphics.ImageBitmap) -> Unit) {
                val bytes = bitmap.allocationByteCount
                if (bytes <= remaining) {
                    remaining -= bytes
                    save(bitmap.asImageBitmap())
                } else bitmap.recycle()
            }
            try {
                when (block) {
                    is MessageBlock.Image -> {
                        val ref = block.reference
                        val owner = app.daiyu.android.media.MessageImageOwner(ref.owner.conversationId, ref.owner.messageId)
                        retain(controller.messageImageThumbnail(id, owner, app.daiyu.android.media.MessageImageReference(owner,
                            ref.id, ref.mime, ref.bytes, ref.sha256, ref.width, ref.height), CHAT_INLINE_IMAGE_EDGE, cancelled)) { images[ref] = it }
                    }
                    is MessageBlock.Video -> {
                        val ref = app.daiyu.android.storage.MessageVideoBlockCodec.toAsset(block)
                        retain(controller.messageVideoThumbnail(id, app.daiyu.android.ui.screens.chat.conversation.MessageVideoUi(ref.owner, ref),
                            CHAT_INLINE_VIDEO_EDGE, cancelled)) { videos[ref] = it }
                    }
                    else -> Unit
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (_: Exception) { /* Optional media must not prevent opening the chat. */ }
        }
        return ImageChatHost.QueuedThumbnails(images, videos)
    }

    // Resolve the inert preview before preparing receipt keys. Recheck at handoff in case
    // the run failed while the worker was preparing the page or retrying the timeline.
    private fun PaneConversationSnapshot.forPanePresentation(): PaneConversationSnapshot {
        val window = display ?: return this
        val presented = window.withTerminalPresentation(controller.activeFor(conversation.id))
        return if (presented === window) this else copy(display = presented)
    }

    private fun readPaneTimeline(snapshot: PaneConversationSnapshot,
        cost: app.daiyu.android.storage.RecentReadTiming? = null): RefreshTimeline? {
        var mark = if (cost == null) 0L else System.nanoTime()
        fun lap(): Long {
            val now = System.nanoTime()
            val us = (now - mark) / 1_000L
            mark = now
            return us
        }
        val revision = controller.timelineVersion(snapshot.conversation.id)
        cost?.timelineVersionUs = lap()
        return try {
            val anchors = snapshot.display?.let { app.daiyu.android.timeline.displayTimelineAnchors(it) }
                ?: app.daiyu.android.timeline.TimelineAnchor.keys(snapshot.messages.map { it.second })
            cost?.timelineAnchorsUs = lap()
            val events = try { controller.timelineHistory(snapshot.conversation.id, anchors) }
                finally { cost?.timelineQueryUs = lap() }
            RefreshTimeline(revision, anchors, events)
        } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
        catch (_: Exception) { null }
    }

    private suspend fun preparePaneSnapshot(id: String, snapshot: PaneConversationSnapshot,
        prepare: (String, PaneConversationSnapshot, () -> Unit) -> app.daiyu.android.ui.screens.chat.conversation.ToolPresentationCache,
        receiptData: Long, includeThumbnails: Boolean = false, onStage: ((String) -> Unit)? = null,
        checkActive: () -> Unit): PaneConversationSnapshot = coroutineScope {
        checkActive()
        val context = coroutineContext
        fun thumbnails(): ImageChatHost.QueuedThumbnails? {
            val display = snapshot.display ?: return null
            if (controller.isMainContextCompressing(snapshot.conversation.id)) return null
            onStage?.invoke("thumbnails_begin")
            val result = prepareHistoryThumbnails(display, snapshot.conversation.id) { !context.isActive }
            onStage?.invoke("thumbnails_ready")
            return result
        }
        fun toolCards(): app.daiyu.android.ui.screens.chat.conversation.ToolPresentationCache? {
            checkActive()
            onStage?.invoke("tool_presentation_begin")
            val result = try { prepare(id, snapshot, checkActive) }
            catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (_: Exception) { null }
            onStage?.invoke("tool_presentation_ready")
            return result
        }
        // Only overlap the first sidebar window. Workers read the same immutable rows;
        // no cache or bitmap is installed before the normal revision/owner checks.
        val parallel = snapshot.sidebarSwitch && includeThumbnails && snapshot.display != null
        val cardsJob = if (parallel) async(Dispatchers.Default) { toolCards() } else null
        val mediaJob = if (parallel) async(Dispatchers.IO) { thumbnails() } else null
        val timing = snapshot.readTiming?.takeIf { onStage != null }
        fun stamp() = if (timing != null) System.nanoTime() else 0L
        var step = stamp()
        onStage?.invoke("timeline_begin")
        val timeline = readPaneTimeline(snapshot, timing)
        timing?.timelineUs = (stamp() - step) / 1_000L
        step = stamp()
        checkActive()
        onStage?.invoke("markdown_begin")
        try {
            if (snapshot.display != null) {
                app.daiyu.android.ui.screens.chat.conversation.prepareRestoredMarkdown(snapshot.display, checkActive = checkActive)
            } else app.daiyu.android.ui.screens.chat.conversation.prepareRestoredMarkdown(
                snapshot.messages.map { it.second }, checkActive = checkActive)
        } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
        catch (_: Exception) { /* Optional AST preparation must not hide intact history. */ }
        timing?.markdownUs = (stamp() - step) / 1_000L
        val serialCards = if (cardsJob == null) toolCards() else null
        checkActive()
        step = stamp()
        onStage?.invoke("tool_receipts_begin")
        val toolReceipts = try { toolReceiptReader(snapshot.messages.map { it.second }, snapshot.display) }
        catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
        catch (_: Exception) { null }
        checkActive()
        timing?.receiptsUs = (stamp() - step) / 1_000L
        step = stamp()
        onStage?.invoke("model_selection_begin")
        val modelSelection = try {
            val (editor, editing) = controller.conversationModelEditing(snapshot.conversation.id)
            ChatGptSpeedSelection(editor, editing)
        } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
        catch (_: Exception) { null }
        checkActive()
        timing?.modelUs = (stamp() - step) / 1_000L
        onStage?.invoke("model_selection_ready")
        val presentations = if (cardsJob != null) cardsJob.await() else serialCards
        val preparedThumbnails = when {
            mediaJob != null -> mediaJob.await()
            includeThumbnails -> thumbnails()
            else -> snapshot.preparedThumbnails
        }
        checkActive()
        onStage?.invoke("snapshot_finalize_begin")
        snapshot.copy(presentations = presentations, timeline = timeline,
            preparedThumbnails = preparedThumbnails,
            modelSelection = modelSelection, toolReceipts = toolReceipts,
            receiptKey = toolReceipts?.let { ToolReceiptKey(snapshot.conversation.id, receiptData, 0L,
                app.daiyu.android.ui.RetainedToolOutcomes.sources(snapshot.messages.map { it.second }, snapshot.display), null) })
    }

    private fun retainedConversation(id: String) = controller.database.conversations().single { it.id.value == id }
    private fun toggleRetainedPin(id: String) {
        val conversation = retainedConversation(id)
        controller.database.organize(conversation.id, conversation.folder, !conversation.pinned); updatePane()
    }
    private fun deleteRetainedConversation(id: String) = deleteRetainedConversations(setOf(id), batch = false)
    private fun deleteRetainedConversations(ids: Set<String>, batch: Boolean = true) {
        require(ids.isNotEmpty())
        val conversations = controller.database.conversations().filter { it.id.value in ids }
        check(conversations.size == ids.size) { "所选会话已变化，请重新选择" }
        val (retained, deletable) = conversations.partition { controller.conversationDeletionBlocked(it.id) }
        if (retained.isNotEmpty()) RuntimeDiagnostics.event(RuntimeDiagnostics.Stage.CONVERSATION_DELETE,
            HC.DELETE_OWNER_BUSY, size = ids.size.toLong())
        if (retained.isNotEmpty()) toast(if (batch) "进行中会话保留" else "任务进行中")
        if (deletable.isEmpty()) return
        val owners = deletable.map { it.id }.toSet()
        val deletedIds = owners.map { it.value }.toSet()
        if (pendingPaneConversationId in deletedIds) cancelPaneConversationSelection()
        if (selected?.id in owners && revokeContextManagementEntry()) editorGeneration++
        controller.mutateGenerationOwners(deletedIds, completed = { success ->
            if (activityUsable() && success) {
                if (selected?.id in owners) select(null)
                updatePane()
            }
        }, retainedEdit = inlineMessageEditor?.text?.takeUnless { selected?.id in owners },
            mutation = { controller.database.deleteConversations(owners) })
    }
    private fun confirmDelete(id: String) {
        if (controller.conversationDeletionBlocked(ConversationId(id))) { toast("任务进行中"); return }
        prompt = ConfirmPrompt("删除这个会话？", "", "删除", true,
            action = { guard { deleteRetainedConversation(id) } }, showCloseButton = false, deletionAppearance = true)
    }
    private fun confirmDeleteConversations(ids: List<String>) {
        val owners = ids.toSet()
        if (owners.isEmpty()) return
        RuntimeDiagnostics.event(RuntimeDiagnostics.Stage.CONVERSATION_DELETE, HC.DELETE_REQUESTED,
            size = owners.size.toLong())
        prompt = ConfirmPrompt("删除选中的 ${owners.size} 个会话？", "", "删除", true,
            action = {
                guard(onDataBusy = {
                    RuntimeDiagnostics.conversationDeleteBlocked(RuntimeDiagnostics.ConversationDeleteBlock.DATA_OPERATION,
                        owners.size)
                }) { deleteRetainedConversations(owners) }
            }, showCloseButton = false, deletionAppearance = true)
    }
    private fun editRetainedConversation(item: ConversationSummaryUi, folder: Boolean) { guard { editConversation(item.id, folder) } }
    private fun editConversation(id: String, folder: Boolean) {
        val current = retainedConversation(id)
        if (folder) {
            prompt = FolderPrompt(retainedData.folders(), current.folder.takeIf { it.isNotEmpty() }, { folderId -> guard {
                val destination = if (folderId == null) "" else retainedData.folders().single { it.id == folderId }.name
                val latest = retainedConversation(id)
                controller.database.organize(latest.id, destination, latest.pinned)
                if (selected?.id == latest.id) selected = retainedConversation(id)
                updatePane(); refresh()
            } })
        } else {
            prompt = InputPrompt("重命名", current.title, "名称", "保存", { value -> guard {
                val latest = retainedConversation(id)
                controller.database.rename(latest.id, value)
                if (selected?.id == latest.id) selected = retainedConversation(id)
                updatePane(); refresh()
            } }, nameStyle = true)
        }
    }
    private fun searchConversations() = openSearch("conversation-search")

    private fun openSearch(route: String) {
        requireActivityUsable()
        check(controller.ready && !controller.dataBusy && controller.problem?.startsWith("会话恢复失败") != true)
        require(route in setOf("conversation-search", "message-search", "history-search"))
        val origin = if (retainedPage == "manage") "manage" else "chat"
        updatePane()
        prompt = null
        searchPage = SearchPage(route, origin, selected?.id?.value, controller.activeFor(selected?.id), paneState.selectedFolderId)
        // Transition first: dismissSidebar must not briefly make hidden chat speech visible.
        retainedPage = route
        dismissSidebar()
    }

    private fun historySearchHitAction(page: SearchPage): (MessageSearchHit) -> Unit {
        val epoch = historySearchEpoch
        return { hit ->
            if (activityUsable() && epoch == historySearchEpoch && searchPage === page && retainedPage == page.route &&
                selected?.id?.value == page.conversationId &&
                lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) {
                val trace = RuntimeDiagnostics.nextHistorySearchJumpTrace()
                RuntimeDiagnostics.historySearchJump(HC.HISTORY_HIT_HOST_ACCEPTED, trace)
                guard { openHistoryHit(hit, page, trace) }
            } else RuntimeDiagnostics.historySearchJump(HC.HISTORY_HIT_HOST_REJECTED)
        }
    }

    private fun closeSearch(page: SearchPage) {
        if (!activityUsable()) return
        val landing = historyHitLanding
        if (landing != null && landing.page === page) {
            RuntimeDiagnostics.historySearchJump(HC.HISTORY_HIT_DISMISSED_MANUALLY, landing.serial)
            historyHitLanding = null
            return
        }
        if (searchPage !== page || retainedPage != page.route) return
        if (page.route == "history-search") cancelPaneConversationSelection()
        searchPage = null
        try {
            if (page.returnPage == "manage") {
                retainedPage = "manage"
                updatePane()
            } else returnToChat()
        } catch (_: Exception) {
            // A failed reader must not trap Back or turn a refresh error into an Activity crash.
            toast("读取失败")
        }
    }
    private fun browseFolders() {
        val folders = controller.database.conversations().map { it.folder }.distinct().sorted()
        prompt = ChoicePrompt("文件夹", folders.map { it.ifEmpty { "未分类" } }, { index -> guard { chooseConversation(folder = folders[index]) } })
    }
    private fun chooseConversation(query: String = "", folder: String? = null) {
        val list = controller.database.conversations(query, folder)
        prompt = ChoicePrompt("会话", list.map { "${if (it.pinned) "★ " else ""}${if (it.folder.isNotEmpty()) "[${it.folder}] " else ""}${it.title}" },
            { index -> guard {
                val id = list[index].id.value
                val conversation = retainedConversation(id)
                prompt = ChoicePrompt(conversation.title, listOf("打开", "重命名", "删除", if (conversation.pinned) "取消置顶" else "置顶", "移动到文件夹"),
                    { action -> guard { when (action) {
                        0 -> { dismissSidebar(); returnToChat(); selectPaneConversation(id) }
                        1 -> editConversation(id, false)
                        2 -> confirmDelete(id)
                        3 -> { toggleRetainedPin(id); chooseConversation(query, folder) }
                        4 -> editConversation(id, true)
                    } } })
            } })
    }
    private fun openHistoryHit(hit: MessageSearchHit, page: SearchPage? = null, historyTrace: Long = -1) {
        if (page == null) { dismissSidebar(); returnToChat() }
        val target = ChatScrollRequest(0, hit.messageId, false, hit.segmentIndex,
            ownerMessageId = hit.ownerMessageId, snapToTarget = page != null, historyTrace = historyTrace)
        selectPaneConversation(hit.conversationId, target, historyPage = page)
    }

    private fun reportHistoryHitDraw(serial: Long) {
        val landing = historyHitLanding?.takeIf { it.serial == serial && !it.drawPosted } ?: return
        landing.drawPosted = true
        if (!landing.drawTraced) RuntimeDiagnostics.historySearchJump(HC.HISTORY_HIT_DRAWN, serial)
        window.decorView.post {
            if (historyHitLanding !== landing) return@post
            landing.drawPosted = false
            if (activityUsable() && retainedPage == "chat" && chatState.scrollRequest?.serial == serial &&
                lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) {
                RuntimeDiagnostics.historySearchJump(HC.HISTORY_HIT_DISMISSED, serial)
                historyHitLanding = null
            } else if (!landing.drawTraced) {
                RuntimeDiagnostics.historySearchJump(HC.HISTORY_HIT_DRAW_RECEIPT_REJECTED, serial)
            }
            landing.drawTraced = true
        }
    }
    private fun toast(text: String) { Toast.makeText(this, text, Toast.LENGTH_LONG).show() }
    private var lastBusyToastAt = -3000L
    private fun guard(onDataBusy: (() -> Unit)? = null, action: () -> Unit) {
        var step = UiOperationStep.GUARD_ACTIVITY
        try {
            requireActivityUsable()
            step = UiOperationStep.GUARD_DATA_BUSY
            if (controller.dataBusy) {
                onDataBusy?.invoke()
                // An in-flight write is not a failed save. Never queue stale actions or toasts.
                val now = android.os.SystemClock.elapsedRealtime()
                if (now - lastBusyToastAt >= 3000L) {
                    lastBusyToastAt = now
                    Toast.makeText(this, controller.dataStatus ?: "数据处理中，请稍候", Toast.LENGTH_SHORT).show()
                }
                return
            }
            step = UiOperationStep.GUARD_ACTION
            action()
        } catch (blocked: ChatController.ConversationDeleteBlocked) {
            toast(when (blocked.blocker) {
                RuntimeDiagnostics.ConversationDeleteBlock.NON_PARALLEL_MAIN_RUN -> "有独占任务正在运行，请等任务结束后重试删除"
                RuntimeDiagnostics.ConversationDeleteBlock.SELECTED_OWNER_BUSY -> "所选会话还有任务，暂未删除"
                else -> "当前暂不能删除，请等相关操作结束后重试"
            })
        } catch (failure: Exception) {
            RuntimeDiagnostics.uiOperationFailure(step, failure)
            toast("操作或保存失败")
        }
    }
    private fun editComposerSuccessor(successor: ComposerSuccessorDraft, value: String, start: Int, end: Int): Boolean {
        if (currentComposerSuccessor() !== successor || !currentChatControlAvailable() ||
            !composerPageAvailable() || controller.dataBusy || dataRevision != controller.dataRevision) return false
        val changed = successor.text.orEmpty() != value
        val from = start.coerceIn(0, value.length)
        val to = end.coerceIn(0, value.length)
        if (changed) {
            if (!runCatching { controller.database.writeSuccessorDraft(selected?.id, successor, value) }.isSuccess) return false
        }
        if (successor.text != null && (changed || selectionStart != from || selectionEnd != to)) {
            selectionStart = from; selectionEnd = to
            publishChat(rowsChanged = false)
        }
        return true
    }

    private fun updateDraft(value: String) = updateDraft(value, ownedRecognition = false)

    private fun updateDraft(value: String, ownedRecognition: Boolean) {
        if (!activityUsable() || (sidebarVisible && !ownedRecognition) || controller.dataBusy || !controller.ready || controller.textSendState() != null || pendingTextSend != null || imageHost.sending || shizukuWritesBlocked) return
        if (value == draft || pendingComposerMedia != null || videoSending) return
        controller.invalidateVideo(videoUi, VideoRouteInvalidation.DRAFT_EDIT)
        videoDialog?.dismiss(); videoDialog = null
        if (!applyingDictationDraft) { dictationHost.invalidate(); offlineHost.invalidate() }
        cancelShizukuEditor()
        cancelBrowserEditor()
        cancelGuiEditor()
        guard {
            if (draft != value && !imageHost.beforeTextEdit()) return@guard
            val id = selected?.id
            val beforeReferences = if (value.length < draft.length && draft.contains("引用（未读取）："))
                ComposerReferences(draft).references.map { it.serialized } else emptyList()
            val afterReferences = if (beforeReferences.isEmpty()) emptyList() else
                ComposerReferences(value).references.map { it.serialized }
            try {
                // Recognition has a synchronous acknowledgement contract. Removing an
                // attachment reference also needs a durable receipt before logging it.
                val importing = value.length > draft.length && value.startsWith(draft) &&
                    value.indexOf("/导入文件/", draft.length) >= 0
                if (!importing && !ownedRecognition && !applyingDictationDraft && beforeReferences.size <= afterReferences.size) {
                    val generation = editorGeneration
                    val revision = draftRevision + 1
                    val activity = java.lang.ref.WeakReference(this)
                    val callbacks = android.os.Handler(android.os.Looper.getMainLooper())
                    controller.database.enqueueDraft(id, value) {
                        callbacks.post {
                            val host = activity.get()
                            if (host != null && host.activityUsable() && host.editorGeneration == generation &&
                                host.selected?.id == id && host.draftRevision == revision)
                                host.toast("草稿未保存，请保留当前文字并重试")
                        }
                    }
                } else ComposerDeleteTrace.draftWrite {
                    if (id == null) controller.database.draft(value) else controller.database.draft(id, value)
                }
            } catch (failure: Exception) {
                if (beforeReferences.size > afterReferences.size) RuntimeDiagnostics.composerAttachments(
                    RuntimeDiagnostics.AttachmentKind.REFERENCE, RuntimeDiagnostics.AttachmentPhase.PERSIST_FAILED,
                    id?.value ?: "new-draft", draftRevision, before = beforeReferences, after = beforeReferences, persisted = false)
                throw failure
            }
            if (draft != value) draftRevision++
            if (beforeReferences.size > afterReferences.size) RuntimeDiagnostics.composerAttachments(
                RuntimeDiagnostics.AttachmentKind.REFERENCE, RuntimeDiagnostics.AttachmentPhase.PERSISTED,
                id?.value ?: "new-draft", draftRevision, before = beforeReferences, after = afterReferences, persisted = true)
            draft = value; publishChat(rowsChanged = false)
        }
    }
    // One explicit new-chat intent shares the pane selection slot. A later selection,
    // pause or teardown revokes it, including while SQLite is waiting for the writer.
    private class NewConversationRequest(val source: ConversationId?, val editor: Long,
        val draftVersion: Long, val data: Long, val verifyDraft: Boolean)
    private class NewConversationReceipt(val request: NewConversationRequest, val conversation: Conversation)

    internal fun createNewConversation() {
        requireActivityUsable()
        if (sidebarVisible && deferPaneForSend(null)) return
        check(pendingTextSend == null && controller.textSendState() == null) { "请等待本次发送结果" }
        check(controller.ready && !controller.dataBusy && controller.problem?.startsWith("会话恢复失败") != true)
        if (paneSelectionRequest is NewConversationRequest) return
        cancelPaneConversationSelection()
        val controller = this.controller
        val source = selected?.id
        val reasoning = reasoningPreference.snapshot(source?.value)
        val text = draft
        val request = NewConversationRequest(source, editorGeneration, draftRevision, controller.dataRevision,
            selectionReady && !imageHost.sending && shizukuEditor == null && !shizukuWritesBlocked && !videoSending)
        paneSelectionRequest = request
        launchPaneSelection {
            try {
                val created = withContext(Dispatchers.IO) {
                    val context = coroutineContext
                    val database = controller.database
                    // Drain prior edits BEFORE taking the writer. A failed draft write must
                    // never cause an editor switch, nor should we replay stale text over it.
                    if (request.verifyDraft) {
                        val saved = if (source == null) database.draft() else database.visibleConversation(source)?.draft
                        check(saved == text) { "原会话草稿尚未保存" }
                    }
                    context.ensureActive()
                    app.daiyu.android.context.DatabaseTransactions { controller.database.writableDatabase }.run {
                        context.ensureActive()
                        if (editorGeneration != request.editor || draftRevision != request.draftVersion ||
                            controller.dataRevision != request.data || !controller.ready || controller.dataBusy) return@run null
                        val assistant = if (source == null) controller.database.selectedAssistantId()
                            else checkNotNull(controller.database.assistantId(source)) { "请先为当前会话绑定助手" }
                        val workspaces = controller.database.workspaceBinding(source)
                        val conversation = controller.database.create(assistant, workspaceBinding = workspaces, modelSource = source).also {
                            reasoningPreference.retainAccepted(it.id.value, reasoning)
                            subAgentRepository.createConversation(app.daiyu.android.delegation.SubAgentConfigKey.Conversation(it.id.value),
                                source?.let { id -> app.daiyu.android.delegation.SubAgentConfigKey.Conversation(id.value) })
                        }
                        NewConversationReceipt(request, conversation)
                    }
                } ?: return@launchPaneSelection
                if (paneSelectionRequest === request && activityUsable()) {
                    guard { select(created) }
                    updatePane()
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (failure: Exception) {
                if (paneSelectionRequest === request && activityUsable()) {
                    RuntimeDiagnostics.uiOperationFailure(UiOperationStep.GUARD_ACTION, failure)
                    toast("操作或保存失败")
                }
            } finally {
                if (paneSelectionRequest === request) {
                    paneSelectionRequest = null
                }
            }
        }
    }

    private fun select(created: NewConversationReceipt) {
        val request = created.request
        if (!paneRefreshAllowed() || !voiceForeground || retainedPage != "chat" ||
            selected?.id != request.source || editorGeneration != request.editor || draftRevision != request.draftVersion ||
            controller.dataRevision != request.data || pendingTextSend != null || controller.textSendState() != null) return
        if (request.verifyDraft != (selectionReady && !imageHost.sending && shizukuEditor == null &&
                !shizukuWritesBlocked && !videoSending)) return
        // The committed owner is known empty. Never re-enter SQLite on Main for
        // displayMessages, or re-write the already confirmed outgoing draft.
        dataRevision = request.data
        select(created.conversation, PaneConversationSnapshot(created.conversation, emptyList()),
            sourceDraftVerified = request.verifyDraft)
    }

    internal fun select(conversation: Conversation?) {
        cancelPaneConversationSelection()
        val revision = currentPaneRevision()
        val prepared = conversation?.let {
            val current = checkNotNull(controller.database.visibleConversation(it.id)) { "会话不存在" }
            val display = controller.database.displayMessages(current.id)
            PaneConversationSnapshot(current, emptyList(), display).forPanePresentation()
        }
        if (revision != currentPaneRevision() && conversation != null) { selectPaneConversation(conversation.id.value); return }
        dataRevision = revision.data
        titleRevision = revision.title
        select(prepared?.conversation, prepared)
    }

    private fun select(conversation: Conversation?, prepared: PaneConversationSnapshot?,
        sourceDraftVerified: Boolean = false) {
        requireActivityUsable()
        acceptedTextPreview = null
        pendingComposerMedia = null
        acceptedMediaPreviews.clear()
        userMessageEntrance = null
        userEntranceVideoRequest = null
        queuedSupplementEntrances.clear()
        queuedSupplementThumbnails.clear()
        gptSpeedSaveOwner?.revoke(); gptSpeedSaveOwner = null
        revokeCommandApproval()
        check(!selectionReady || (pendingTextSend == null && controller.textSendState() == null)) { "请等待本次发送结果" }
        check(controller.ready && !controller.dataBusy && controller.problem?.startsWith("会话恢复失败") != true)
        if (selectionReady && conversation == null) {
            reasoningPreference.inheritDraft(selected?.id?.value)
            controller.database.inheritModelBinding(selected?.id, null)
        }
        historySearchEpoch++
        if (revokeContextManagementEntry()) editorGeneration++
        voiceConversationDialogOwner = null
        // Replacing the editor retires its visit, not the mounted chat route.
        fenceVideoRoute(VideoRouteInvalidation.EDITOR_REPLACED, detachHost = false)
        val shizukuOwned = shizukuEditor != null || shizukuWritesBlocked
        cancelShizukuEditor()
        cancelBrowserEditor()
        leaveGuiEditor()
        var targetDraft = if (conversation == null) controller.database.draft() else
            (prepared?.conversation ?: checkNotNull(controller.database.visibleConversation(conversation.id))).draft
        if (selectionReady) {
            val id = selected?.id
            // A submitted image revision is already persisted and frozen. Its DB acceptance
            // may precede the UI receipt; writing it again here could resurrect sent text.
            if (!sourceDraftVerified && !imageHost.sending && !shizukuOwned && !videoSending) {
                if (id == null) controller.database.draft(draft)
                else if ((prepared?.conversation?.takeIf { it.id == id } ?: controller.database.visibleConversation(id))
                        ?.let { it.draft != draft } == true) controller.database.draft(id, draft)
            }
            selections[id] = selectionStart to selectionEnd
        }
        if (selectionReady && selected?.id == conversation?.id && !imageHost.sending && !shizukuOwned && !videoSending) targetDraft = draft
        // Commit the owner before allowing any text callbacks to write to it.
        check(controller.preferences.edit().apply {
            if (conversation == null) remove("selected") else putString("selected", conversation.id.value)
        }.commit())
        editorGeneration++
        // Even A -> A re-entry gets a new capability; old click lambdas cannot act on it.
        stopCascadeVoice()
        speechHost.enter(conversation?.id?.value)
        imageHost.enter(conversation?.id?.value, prepared?.preparedThumbnails)
        videoHost.enter(conversation?.id?.value)
        draftRevision = maxOf(draftRevision + 1, imageHost.session.attachments.state.value.draft.revision)
        val initialSelection = !selectionReady
        initialChatReadFailed = false
        selected = conversation; selectionReady = true; draft = targetDraft
        questionCards = emptyMap()
        dismissChatModels()
        modelLabelRead = Any()
        confirmedGptSpeed = prepared?.modelSelection
        confirmedModelLabel = prepared?.modelSelection?.displayLabel ?: "模型"
        confirmedReasoningModel = prepared?.modelSelection?.editing?.settings?.let {
            runCatching { app.daiyu.android.model.ReasoningRequestPolicy.requestModel(it.model, it.requestOptions) }.getOrNull()
        }.orEmpty()
        balanceRuntime = null
        stComposerAccount = null
        paneState = paneState.copy(selectedConversationId = conversation?.id?.value)
        if (initialSelection) {
            restoredSupplementEditor = restoredSupplementEditor?.takeIf {
                it.conversationId == conversation?.id?.value && it.text == draft
            }
            supplementMountEditor = restoredSupplementEditor?.let { supplementEditor() }
        }
        val range = selections[conversation?.id]
        selectionStart = (range?.first ?: draft.length).coerceIn(0, draft.length)
        selectionEnd = (range?.second ?: draft.length).coerceIn(0, draft.length)
        if (prepared?.display != null || messageMediaKey?.conversation != conversation?.id ||
            messageMediaRequested?.let { it.conversation != conversation?.id } == true) retireMessageMedia()
        displayWindow = prepared?.display
        clearHistoryIndex(prepared?.indexedHistory)
        historyWindowReady = conversation == null || prepared != null
        timelineRead?.cancel(); timelineRead = null
        timelineConversation = conversation?.id
        // Remember what IO actually queried. refreshTimeline compares it with the current
        // window after the live overlay, sharing that one expansion with the mapper.
        timelineEntries = prepared?.timeline?.entries.orEmpty()
        timelineReadRevision = prepared?.timeline?.revision ?: -1L
        timelineReadAnchors = prepared?.timeline?.anchors
        prepared?.presentations?.let { toolPresentations = it }
        if (refreshHistoryLoading) refreshHistoryPending = true
        shownEarlierSupplements = (prepared?.messages as? RecentSupplementOrder)?.deferred.orEmpty()
        shown = prepared?.messages.orEmpty().toMutableList()
        installPreparedToolReceipts(prepared)
        if (prepared != null && prepared.display == null) streamingHistoryRefresh.needsRead(
            controller.activeFor(conversation?.id), true, controller.dataRevision, editorGeneration, false)
        childStatusVisit = null; usageVisit = null; revokeWorkspaceVisit(); collaborationOwner = null; collaborationVisible = false
        val beforeRefresh = chatState.contentRevision
        val selectionGeneration = editorGeneration
        refresh()
        // A recreated Activity also publishes the recent window before older rows arrive.
        // Share its bottom edge, not the sidebar's permission to draw unfinished projections.
        val landing = prepared?.scrollTarget?.copy(serial = ++scrollSerial)
            ?: ChatScrollRequest(++scrollSerial, allowPendingProjection = prepared?.sidebarSwitch == true,
                bottomAlignRecentWindow = (initialSelection || prepared?.sidebarSwitch == true) &&
                    (prepared?.display?.deferredRows ?: 0) > 0)
        // refresh() just projected this owner synchronously. Only the fresh landing is
        // missing; do not rebuild its live overlay, question cards and receipt readers.
        if (prepared?.sidebarSwitch == true && selectionGeneration == editorGeneration &&
            selected?.id == prepared.conversation.id && chatState.conversationKey == prepared.conversation.id.value &&
            chatState.contentRevision != beforeRefresh && displayWindow === prepared.display) {
            chatState = chatState.copy(scrollRequest = landing)
        } else publishChat(rowsChanged = false, scrollRequest = landing)
        refreshConfirmedModelLabel()
    }
    private fun compressionSendBlocked(conversationId: ConversationId? = selected?.id): Boolean {
        if (!controller.isMainContextCompressing(conversationId)) return false
        toast("正在压缩上下文")
        return true
    }
    private fun sendDraft(text: String, universal: UniversalSend? = null, output: app.daiyu.android.model.generation.MediaSelection? = null) {
        if (compressionSendBlocked()) {
            universal?.result?.invoke(VoiceControlReceipt.Rejected(universal.turn.requestId)); return
        }
        if (pendingTextSend != null || text != draft || text.isBlank()) {
            universal?.result?.invoke(VoiceControlReceipt.Rejected(universal.turn.requestId)); return
        }
        val owner = ChatController.TextSendOwner(selected?.id, editorGeneration, draftRevision)
        // Changes have already persisted this exact draft; the send transaction will compare it again.
        val pending = PendingTextSend(owner, text, ChatController.TextSendTicket(
            if (universal == null) ChatController.ComposerSendPause(output) else null), positionsOnQueue = true)
        if (universal != null) {
            check(universal.expected == owner)
            universalTickets[pending.ticket] = universal
        }
        cascadeVoice.reserve(pending.ticket)
        acceptedTextPreview = null
        pendingTextSend = pending
        var unknown = false
        val complete: (ChatController.TextSendResult) -> Unit = if (universal == null) {
            val host = java.lang.ref.WeakReference(this)
            val deliver: (ChatController.TextSendResult) -> Unit = { result ->
                host.get()?.completeTextSendUi(pending, result)
            }
            deliver
        } else {
            // Voice still owes its original host an exact receipt, even after teardown.
            { result -> completeTextSend(pending, result, universal) }
        }
        val queued = try {
            controller.sendText(selected, owner.editorGeneration, owner.draftRevision, text, pending.ticket,
                voiceConversation = universal != null, complete = complete)
        } catch (_: Exception) {
            controller.cancelTextSend(pending.ticket)
            unknown = true
            universal?.result?.invoke(VoiceControlReceipt.Unknown(universal.turn.requestId))
            if (universal != null) revokeUniversalVoice()
            false
        }
        if (!queued && !unknown && universal != null) {
            universalTickets.remove(pending.ticket)
            universal.result(VoiceControlReceipt.Rejected(universal.turn.requestId))
            revokeUniversalVoice()
        }
        if (!queued && pendingTextSend === pending) {
            cascadeVoice.rejected(pending.ticket)
            pendingTextSend = null
            if (universal == null) controller.recordLocalSendFailure(owner.conversationId, pending.ticket.previewKey,
                if (unknown) "发送结果未确认" else pending.ticket.recoveryNotice ?: "本次发送未受理")
        }
        if (queued) userMessageEntrance = UserMessageEntrance(pending.ticket.previewKey, waitForIme = true)
        publishChat(rowsChanged = false, scrollRequest =
            if (queued) ChatScrollRequest(++scrollSerial) else chatState.scrollRequest)
    }
    private fun cancelPendingTextSend(pending: PendingTextSend) {
        if (activityUsable() && pendingTextSend === pending) {
            controller.cancelTextSend(pending.ticket)
            publishChat()
        }
    }
    private fun completeTextSend(pending: PendingTextSend, result: ChatController.TextSendResult,
        universal: UniversalSend? = universalTickets[pending.ticket]) {
        if (universal == null) { completeTextSendUi(pending, result); return }
        val before = ChatController.TextSendOwner(selected?.id, editorGeneration, draftRevision)
        val samePermit = universalVoiceDelegate.isInitialized() && universalVoice.state.value.active &&
            universalVoice.state.value.permitId == universal.turn.permit.id
        val completingOriginal = activityUsable() && pendingTextSend === pending
        val ownsEditor = samePermit && completingOriginal && pending.owner == result.owner &&
            pending.editorOwner == before && universalEditor == before && draft == pending.text
        universalOwnMutation = ownsEditor
        try { completeTextSendUi(pending, result) }
        finally {
            universalOwnMutation = false
            val after = ChatController.TextSendOwner(selected?.id, editorGeneration, draftRevision)
            if (ownsEditor && productionUniversalEditorMigration(universal.expected, before, after,
                    result is ChatController.TextSendResult.Accepted, draft.isEmpty())) migrateUniversalEditor(before, after)
            else if (samePermit && completingOriginal) revokeUniversalVoice()
            val receipt = productionUniversalReceipt(universal.turn, universal.expected, result) { owner, exact ->
                if (universal.retained.add(owner)) universalAssistants[owner] = exact
            }
            if (result !is ChatController.TextSendResult.Unknown) universalTickets.remove(pending.ticket)
            if (samePermit && completingOriginal) refreshUniversalAdmission()
            universal.result(receipt) // Even a late durable Accepted must reach the host's exact cleanup fence.
        }
    }
    private fun completeTextSendUi(pending: PendingTextSend, result: ChatController.TextSendResult) {
        if (pendingTextSend !== pending) return
        if (!activityUsable()) return
        pendingTextSend = null
        controller.acknowledgeTextSend(pending.ticket)
        val successor = pending.ticket.pauseControl?.draft
        val matches = result.owner == pending.owner && selected?.id == pending.editorOwner.conversationId &&
            editorGeneration == pending.editorOwner.editorGeneration && draftRevision == pending.editorOwner.draftRevision &&
            (draft == pending.text || successor?.text == draft)
        if (!matches) {
            finishPaneSendWait(pending.ticket, null)
            cascadeVoice.rejected(pending.ticket); refresh(); return
        }
        when (result) {
            is ChatController.TextSendResult.Accepted -> {
                val saved = result.conversation
                userMessageEntrance?.takeIf { it.key == pending.ticket.previewKey }?.let { entrance ->
                    result.userId?.let { entrance.messageId = it }
                }
                acceptedTextPreview = result.assistant?.let { assistant ->
                    saved.id to app.daiyu.android.ui.screens.chat.conversation.ChatSubmissionPreview(
                        pending.ticket.previewKey, pending.text, settledAssistantId = assistant.id.value, settledUserId = result.userId)
                }
                editorGeneration++; draftRevision++
                if (selected?.id != saved.id) shown = emptyList()
                selected = saved; selectionReady = true
                controlOwner = controller.activeFor(saved.id)?.takeIf { it.status == RunStatus.RUNNING }
                finishComposerSuccessor(successor, saved, pending.owner.conversationId)
                try { cascadeVoice.accepted(pending.ticket, result.assistant) }
                catch (_: Exception) { stopCascadeVoice(); toast("语音级联启动失败") }
                val savedSelection = runCatching {
                    controller.preferences.edit().putString("selected", saved.id.value).commit()
                }.getOrDefault(false)
                publishChat()
                loadAcceptedHistory(saved, positionedAtSend = pending.positionsOnQueue)
                if (!savedSelection) toast("消息已保存，但会话选择未保存")
            }
            is ChatController.TextSendResult.Rejected -> {
                cascadeVoice.rejected(pending.ticket)
                if (successor?.text != null) { finishComposerSuccessor(successor); draftRevision++ }
                publishChat()
            }
            is ChatController.TextSendResult.Unknown -> {
                cascadeVoice.rejected(pending.ticket)
                if (successor?.text != null) { finishComposerSuccessor(successor); draftRevision++ }
                publishChat()
            }
        }
        // Unknown is not a rejection: do not let selection write back an unconfirmed draft.
        finishPaneSendWait(pending.ticket, pending.editorOwner.takeUnless { result is ChatController.TextSendResult.Unknown })
    }
    private fun currentChatControlAvailable() = voiceForeground && retainedPage == "chat" && !sidebarVisible
    private fun supplementEditor() = SupplementEditor(selected?.id?.value, editorGeneration, draftRevision, draft)
    private fun receiptSupplementEditor(): SupplementEditor {
        val current = supplementEditor()
        return restoredSupplementEditor?.takeIf { supplementMountEditor == current } ?: current
    }
    private fun settleSupplementReceipt() {
        if (!selectionReady || !activityUsable()) return
        supplementDraft.queuedReceipt?.let { (ticket, queued) ->
            val current = receiptSupplementEditor()
            if (ticket.editor == current && (sidebarVisible || controller.dataBusy || !controller.ready ||
                    imageHost.sending || pendingTextSend != null || shizukuWritesBlocked)) return
            val successor = queuedComposerSuccessor?.takeIf { it.first == ticket.messageId }?.second?.successor
            if (ticket.editor == current) {
                if (successor?.text != null) {
                    finishComposerSuccessor(successor); draftRevision++
                    if (queued) editorGeneration++
                } else if (queued) {
                    updateDraft("")
                    if (draft.isNotEmpty()) return
                    selectionStart = 0; selectionEnd = 0; editorGeneration++
                }
            }
            if (queuedComposerSuccessor?.first == ticket.messageId) queuedComposerSuccessor = null
            supplementDraft.finishQueued(ticket)
            restoredSupplementEditor = null; supplementMountEditor = null
            if (!queued) toast(controller.problem ?: "排队消息未受理，原草稿已保留")
            return
        }
        val (ticket, result) = supplementDraft.receipt ?: return
        val current = receiptSupplementEditor()
        if (ticket.editor == current && (sidebarVisible || controller.dataBusy || !controller.ready ||
                controller.textSendState() != null || pendingTextSend != null || imageHost.sending || shizukuWritesBlocked)) return
        if (result is SupplementAdmission.Accepted && ticket.editor == current) {
            updateDraft("")
            if (draft.isNotEmpty()) return
        }
        val clear = supplementDraft.finish(ticket, result, current)
        RuntimeDiagnostics.event(RuntimeDiagnostics.Stage.SUPPLEMENT_ADMISSION, RuntimeDiagnostics.Code.SUPPLEMENT_EDITOR_SETTLED,
            count = if (clear) 1L else 0L)
        restoredSupplementEditor = null; supplementMountEditor = null
        if (clear) {
            selectionStart = 0; selectionEnd = 0; editorGeneration++
        }
        when (result) {
            is SupplementAdmission.Accepted -> Unit
            is SupplementAdmission.Rejected -> toast("追加未受理")
            is SupplementAdmission.Unconfirmed -> toast("追加结果未确认")
        }
    }
    private fun composerMediaOwner() = ChatController.TextSendOwner(selected?.id, editorGeneration, draftRevision)

    private fun mediaDraftReadyForTap(images: ImageAttachmentsUiState, videos: VideoChatHost.Snapshot): Boolean =
        !imageHost.busy && !imageHost.selecting && !videoSending && videoPickerBinding?.selecting != true &&
            (images.items.isNotEmpty() || videos.items.isNotEmpty()) &&
            ComposerMediaSlots(images, videos).state(images, videos) != ComposerMediaSlots.State.INVALID

    private fun mediaCanSend(images: ImageAttachmentsUiState, videos: VideoChatHost.Snapshot) =
        inlineMessageEditor == null && pendingComposerMedia == null && supplementDraft.pending == null &&
            mediaDraftReadyForTap(images, videos) &&
            (currentControlOwner()?.let(controller::canSupplement) == true || controller.parallelTextAvailable(selected?.id))

    private fun draftMediaTiles(key: String, images: ImageAttachmentsUiState, videos: VideoChatHost.Snapshot): List<ChatDraftMediaTile> {
        val imageSession = imageHost.session
        val loader = imageHost.draftLoader
        val host = videoHost
        val lease = imageHost.mediaPreviews
        val dataRevision = controller.dataRevision
        fun draftPreview(slot: String, mime: String, kind: String, ready: () -> Boolean,
            thumbnail: androidx.compose.ui.graphics.ImageBitmap?,
            load: suspend (PreviewLease, Int) -> androidx.compose.ui.graphics.ImageBitmap?,
            open: suspend (PreviewLease) -> app.daiyu.android.ui.media.ChatMediaPreviewOriginal,
        ): ChatDraftMediaPreview? {
            val owner = lease ?: return null
            // Read-only access through the current route and exact ready draft, even during a send fence.
            fun available() = owner.isOpen() && imageHost.mediaPreviews === owner &&
                controller.dataRevision == dataRevision && ready()
            suspend fun authorized() = withContext(Dispatchers.Main.immediate) { available() }
            return ChatDraftMediaPreview(app.daiyu.android.ui.media.ChatMediaPreviewItem(
                key = "submission:$key:$slot", mimeType = mime, displayName = messageMediaDisplayName(kind, mime),
                loadImage = { edge -> if (authorized()) load(owner, edge) else null },
                openOriginal = { if (authorized()) open(owner) else null },
                cachedImage = { if (available()) thumbnail else null },
            ), ::available)
        }
        return images.items.map { item ->
            val image = (item as? ImageAttachmentItem.Ready)?.attachment
            val slot = "image:${item.key.id}"
            val cached = image?.let(imageHost::cachedDraftThumbnail)
            val preview = image?.let { source ->
                draftPreview(slot, source.mime, "image", ready = {
                    imageHost.session === imageSession && imageSession.attachments.state.value.ready.any {
                        it.key == item.key && it.attachment == source
                    }
                }, thumbnail = cached, load = { owner, edge -> owner.draftLoader(source, edge.coerceIn(1, 2048)) },
                    open = { owner -> owner.openDraftOriginal(imageSession.owner, source) })
            }
            ChatDraftMediaTile(slot, image?.id, false, cached, preview) {
                image?.let { withContext(Dispatchers.IO) { loader(it, CHAT_INLINE_IMAGE_EDGE) } }
            }
        } + videos.items.map { item ->
            val video = (item as? VideoChatHost.Item.Ready)?.video
            val slot = "video:${item.key}"
            val cached = video?.let(host::cachedDraftCover)
            suspend fun decodeCover(edge: Int) = video?.let { source ->
                withContext(Dispatchers.Main.immediate) { host.preview(source, edge) }?.let { preview ->
                    withContext(Dispatchers.IO) {
                        val bytes = preview.bytes()
                        android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
                    }
                }
            }
            val preview = video?.let { source ->
                draftPreview(slot, source.mime, "video", ready = {
                    val current = host.state
                    current.visible && !current.storageFailed && current.owner == videos.owner && current.visit == videos.visit &&
                        current.items.any { it is VideoChatHost.Item.Ready && it.key == item.key && it.video == source }
                }, thumbnail = cached, load = { _, edge -> cached ?: decodeCover(edge.coerceIn(1, 1024)) },
                    open = { owner -> owner.openDraftVideoOriginal(source) })
            }
            ChatDraftMediaTile(slot, video?.id, true, cached, preview) { decodeCover(CHAT_INLINE_VIDEO_EDGE) }
        }
    }

    private fun startComposerMedia(text: String, appendTo: Message? = null, output: app.daiyu.android.model.generation.MediaSelection? = null): Boolean {
        val session = imageHost.session
        val images = session.attachments.state.value
        val videos = videoHost.state
        if (text != draft || !mediaCanSend(images, videos) || (appendTo == null && compressionSendBlocked()) ||
            (appendTo != null && !controller.canSupplement(appendTo))) return false
        val key = java.util.UUID.randomUUID().toString()
        val pending = PendingComposerMedia(composerMediaOwner(), text, session, ComposerMediaSlots(images, videos),
            appendTo, controller.dataRevision, ChatSubmissionPreview(key, text,
                draftMedia = if (appendTo == null) draftMediaTiles(key, images, videos) else emptyList()), output)
        pendingComposerMedia = pending
        // A supplement owns only the composer until the runner admits it at a request boundary.
        if (appendTo == null) {
            userMessageEntrance = UserMessageEntrance(key)
            publishChat(rowsChanged = false, scrollRequest = ChatScrollRequest(++scrollSerial))
        } else publishChat(rowsChanged = false)
        lifecycleScope.launch {
            fun current() = pendingComposerMedia === pending && activityUsable() &&
                pending.editor == composerMediaOwner() && pending.data == controller.dataRevision &&
                imageHost.session === session && pending.text == draft
            val result = combine(session.attachments.state, snapshotFlow { videoHost.state }) { imageState, videoState ->
                if (!current()) ComposerMediaSlots.State.INVALID else {
                    if (appendTo == null) pending.preview = pending.preview.copy(draftMedia = draftMediaTiles(key, imageState, videoState))
                    publishChat(rowsChanged = false)
                    pending.slots.state(imageState, videoState)
                }
            }.first { it != ComposerMediaSlots.State.WAITING }
            if (!current()) { discardComposerMedia(pending); return@launch }
            // Re-read both snapshots on the host thread before admitting any durable or network work.
            if (result != ComposerMediaSlots.State.READY || pending.slots.state(session.attachments.state.value,
                    videoHost.state) != ComposerMediaSlots.State.READY) {
                discardComposerMedia(pending); return@launch
            }
            if (appendTo != null) {
                if (!submitSupplement(appendTo, text, pending)) discardComposerMedia(pending)
            } else if (controller.parallelTextAvailable(selected?.id) && !compressionSendBlocked()) {
                if (pending.slots.hasVideos) {
                    val original = videoUi.editor()
                    val owned = videoHost.state
                    val mixed = if (pending.slots.hasImages) imageHost.captureMixed(original.conversation) else null
                    if (!original.visible || !videoComposerAvailable() || pending.slots.hasImages && mixed == null ||
                        videoHost.submitWithImages(text, owned, mixed) { request ->
                            pending.videoRequest = request
                            handoffVideo(request, original) { receipt -> videoHost.settle(receipt) }
                        } == null || !videoSending) discardComposerMedia(pending)
                } else {
                    sendImageDraft(text, pending)
                    if (pending.imageUserId == null || !imageHost.sending) discardComposerMedia(pending)
                }
            } else discardComposerMedia(pending)
        }
        return true
    }

    private fun discardComposerMedia(pending: PendingComposerMedia) {
        if (pendingComposerMedia !== pending) return
        pendingComposerMedia = null
        if (pending.editor == composerMediaOwner() && pending.successor.text != null) {
            finishComposerSuccessor(pending.successor); draftRevision++
        }
        if (userMessageEntrance?.key == pending.preview.key) userMessageEntrance = null
        if (activityUsable()) publishChat(rowsChanged = false)
    }

    private fun acceptComposerMedia(pending: PendingComposerMedia, conversation: ConversationId, userId: String) {
        if (pendingComposerMedia !== pending) return
        acceptedMediaPreviews[userId] = conversation to pending.preview.copy(settledUserId = userId)
        userMessageEntrance?.takeIf { it.key == pending.preview.key }?.messageId = userId
        pendingComposerMedia = null
    }

    private fun supplementMediaBlocked(): Boolean = imageHost.busy ||
        imageHost.hasAttachments && !imageHost.session.attachments.state.value.canSubmit ||
        videoSending || videoHost.state.items.isNotEmpty() && !videoHost.state.canSubmit

    private suspend fun editQueuedSupplement(id: MessageId, editorCurrent: () -> Boolean): Boolean {
        val conversation = selected?.id ?: return false
        val owner = controller
        val images = imageHost.session.attachments.state.value
        val videos = videoHost.state
        fun available() = editorCurrent() && owner === controller && selected?.id == conversation &&
            !composerMediaOwnsDraft() && supplementDraft.pending == null && !imageHost.selecting &&
            videoPickerBinding?.selecting != true && chatReferencePick == null && !videoHost.state.storageFailed &&
            imageHost.session.attachments.state.value == images && videoHost.state == videos
        if (!available()) { toast("输入框正忙，请稍后再试"); return false }
        if (draft.isNotEmpty() || images.items.isNotEmpty() || videos.items.isNotEmpty()) {
            toast("请先发送或清空当前草稿，再编辑排队消息")
            return false
        }
        val transfer = owner.beginQueuedEdit(conversation, id)
        if (transfer == null) { toast("消息状态已变化，无法编辑"); return false }
        var installed = false
        var imagesAdded = false
        var videosAdded = false
        try {
            if (transfer.entry.message.blocks.videoAssets().isNotEmpty() && !videoHost.reserveQueuedCopy(videos)) {
                toast("视频草稿暂不可用，排队消息已保留")
                return false
            }
            withContext(Dispatchers.IO) {
                transfer.copyOriginals(images.draft.owner, videos.owner) { !isActive }
            }
            // A navigation, picker or newer draft during the copy wins. Never redirect to the new editor.
            if (!available() || draft.isNotEmpty()) return false
            if (transfer.images.isNotEmpty()) {
                imagesAdded = imageHost.replaceQueuedImages(emptyList(), transfer.images)
                if (!imagesAdded && imageHost.fenced) transfer.images.clear()
                check(imagesAdded)
            }
            if (transfer.videos.isNotEmpty()) {
                videosAdded = videoHost.replaceQueuedVideos(emptyList(), transfer.videos)
                if (!videosAdded && videoHost.state.storageFailed) transfer.videos.clear()
                check(videosAdded)
            }
            updateDraft(transfer.text)
            check(draft == transfer.text)
            installed = true
            selectionStart = draft.length
            selectionEnd = selectionStart
            editorGeneration++
            queuedSupplementEntrances.remove(id.value)
            queuedSupplementThumbnails.remove(id.value)
            return true
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            toast("未能恢复到输入框，原消息已保留在排队列表")
            return false
        } finally {
            if (!installed) {
                // On an uncertain journal write retain the corresponding files for recovery.
                if (videosAdded && !videoHost.replaceQueuedVideos(transfer.videos, emptyList())) transfer.videos.clear()
                if (imagesAdded && !imageHost.replaceQueuedImages(transfer.images, emptyList())) transfer.images.clear()
            }
            try { owner.finishQueuedEdit(transfer, installed) }
            catch (_: Exception) { if (activityUsable()) toast("排队状态保存失败，请核对列表") }
            if (activityUsable() && owner === controller) publishChat()
        }
    }

    private fun submitSupplement(owner: Message, text: String, media: PendingComposerMedia? = null): Boolean {
        if (text != draft || supplementMediaBlocked()) return false
        if (!controller.canSupplement(owner)) { toast("当前任务暂不能追加"); return false }
        val images = imageHost.session.attachments.state.value.ready.map { it.attachment }
        val videos = videoHost.state.items.filterIsInstance<VideoChatHost.Item.Ready>().map { it.video }
        val ticket = supplementDraft.begin(MessageId(media?.preview?.key ?: java.util.UUID.randomUUID().toString()), supplementEditor(),
            allowEmpty = images.isNotEmpty() || videos.isNotEmpty()) ?: return false
        val imageTicket = if (images.isEmpty()) null else imageHost.beginSupplement()
        if (images.isNotEmpty() && imageTicket == null) {
            supplementDraft.finishQueued(ticket)
            return false
        }
        var videoTicket: VideoDraftRequest? = null
        if (videos.isNotEmpty()) videoTicket = videoHost.submit(text) { }
        if (videos.isNotEmpty() && videoTicket == null) {
            imageTicket?.let { imageHost.finishSupplement(it, false) }
            supplementDraft.finishQueued(ticket)
            return false
        }
        // These retained hosts settle even if this Activity has been recreated or another chat is selected.
        val retainedImages = imageHost
        val retainedVideos = videoHost
        val retainedDraft = supplementDraft
        val frozenVideoTicket = videoTicket
        queuedSupplementEntrances.add(ticket.messageId.value)
        if (images.isNotEmpty() || frozenVideoTicket != null) {
            val covers = frozenVideoTicket?.let(retainedVideos::draftCoversFor).orEmpty()
            val thumbnails = retainedImages.prepareQueuedThumbnails(owner.conversationId.value, ticket.messageId.value, images, covers)
            queuedSupplementThumbnails[ticket.messageId.value] = thumbnails
            // Retain only a bounded set of in-flight draft pixels; the durable assets are unaffected.
            if (queuedSupplementThumbnails.size > 8) queuedSupplementThumbnails.remove(queuedSupplementThumbnails.keys.first())
        }
        fun settle(queued: Boolean) {
            if (!queued) {
                queuedSupplementEntrances.remove(ticket.messageId.value)
                queuedSupplementThumbnails.remove(ticket.messageId.value)
            }
            try {
                imageTicket?.let { retainedImages.finishSupplement(it, queued) }
                frozenVideoTicket?.let { retainedVideos.settleSupplement(it, queued) }
            } finally { retainedDraft.receiveQueued(ticket.messageId, queued) }
        }
        val submitted = try { controller.queueSupplement(owner, ticket.messageId, text, images, videos, ::settle) }
            catch (_: Exception) { false }
        if (pendingComposerMedia === media && media != null) {
            queuedComposerSuccessor = ticket.messageId to media
            pendingComposerMedia = null
        }
        if (!submitted) settle(false)
        publishChat()
        return submitted
    }
    private fun currentControlOwner(): Message? =
        (if (controlTouchActive) controlTouchOwner else controlOwner)?.takeIf { it.conversationId == selected?.id }
    private fun refresh() { refresh(null) }
    private fun refresh(stream: DeferredStream?) { app.daiyu.android.diagnostics.synchronousTrace("daiyu.chat.refresh") {
        if (!activityUsable()) return
        readingStream?.reset()
        resumeContextManagementPage(contextManagementPage, contextManagementEntryEpoch)
        childStopChoice = controller.childStopChoice()
        refreshUnknownBranchOutcome()
        offerDeferredOpenedBackup()
        settleGenerationReceipt()
        trackShizukuPreparation()
        backupBusy = controller.dataBusy
        backupStatus = controller.dataStatusForDisplay
        chatModelPicker = chatModelPicker?.let { picker -> picker.copy(enabled = !picker.loading && !picker.switching &&
            !chatModelSelectionFailed && (chatModelProviderEditor == null || chatModelSettings != null) &&
            chatModelProviderChoices.isNotEmpty() && chatModelSession != null &&
            !controller.dataBusy && controller.ready) }
        controlOwner = controller.activeFor(selected?.id)?.takeIf { it.status == RunStatus.RUNNING }
        if (controller.dataBusy) {
            if (prompt?.backup == true) prompt = null
            cancelRestorePreview(); publishChat(); return
        }
        if (!controller.ready || controller.problem?.startsWith("会话恢复失败") == true) { publishChat(); return }
        guard {
            terminalEditor?.let { editor ->
                val pending = editor.preparation
                if (pendingTextSend == null && pending != null &&
                    (controller.terminalPreparation() !== pending || pending.isCancelled ||
                        terminalDraft() != pending.draft || runCatching {
                        controller.terminalConfiguration(editor.conversation)
                    }.getOrNull() != (pending.assistant to pending.provider))) cancelTerminalEditor()
            }
            if (!selectionReady) {
                if (!voiceForeground || paneSelectionRequest != null || initialChatReadFailed) return@guard
                val id = controller.preferences.getString("selected", null)
                if (id.isNullOrBlank()) select(null) else selectPaneConversation(id)
                return@guard
            }
            if (modelDeletionRevision != controller.modelDeletionRevision) {
                modelDeletionRevision = controller.modelDeletionRevision
                refreshConfirmedModelLabel()
            }
            if (dataRevision != controller.dataRevision) {
                val initialSupplementRestore = dataRevision == -1L && supplementMountEditor == supplementEditor()
                dataRevision = controller.dataRevision
                displayWindow = null
                cancelShizukuEditor()
                cancelBrowserEditor()
                controller.revokeImageProvider()
                imageHost.enter(selected?.id?.value)
                val latest = selected?.id?.let { id -> controller.database.conversations().firstOrNull { it.id == id } }
                if (selected != null && latest == null) { select(null); return@guard }
                val retainedMessageEdit = inlineMessageEditor?.takeIf { it.target.conversationId == latest?.id }
                if (retainedMessageEdit != null) inlineMessageEditor = null
                editorGeneration++
                selected = latest
                refreshConfirmedModelLabel()
                inlineMessageEditor = retainedMessageEdit?.copy(visit = Any())
                draft = latest?.draft ?: controller.database.draft()
                if (initialSupplementRestore && restoredSupplementEditor?.let {
                        it.conversationId == selected?.id?.value && it.text == draft } == true)
                    supplementMountEditor = supplementEditor()
                selectionStart = selectionStart.coerceIn(0, draft.length); selectionEnd = selectionEnd.coerceIn(0, draft.length)
            }
            if (titleRevision != controller.titleRevision) {
                titleRevision = controller.titleRevision
                // Title-only refresh must not replace a live draft or revoke its editor owner.
                selected?.let { current ->
                    controller.database.readConversationTitle(current.id)?.let { selected = current.copy(title = it) }
                }
            }
            settleSupplementReceipt()
            val beforeVideoReceipt = editorGeneration
            settleRetainedVideoReceipt()
            if (editorGeneration != beforeVideoReceipt) return@guard
            // Capture the replacement editor only after its initial data revision has been restored.
            val sending = controller.textSendState()
            if (sending != null) {
                if (sending.owner.conversationId == selected?.id) {
                    var pending = pendingTextSend
                    if (pending == null) {
                        // Adopt the same application-owned submission after Activity recreation.
                        // An accepted transaction has already cleared its DB draft; never write it back.
                        if (sending.result is ChatController.TextSendResult.Accepted && draft.isEmpty() &&
                            sending.ticket.pauseControl?.draft?.text == null) draft = sending.text
                        pending = PendingTextSend(sending.owner, sending.text, sending.ticket,
                            ChatController.TextSendOwner(selected?.id, editorGeneration, draftRevision))
                        pendingTextSend = pending
                    }
                    sending.result?.let { completeTextSend(pending, it); return@guard }
                } else if (sending.result != null) {
                    // Another editor may observe completion, but may not consume its text or selection.
                    controller.acknowledgeTextSend(sending.ticket)
                    finishPaneSendWait(sending.ticket, composerMediaOwner())
                }
            }
            controller.consumeDataNotice()?.let { toast(it) }
            controller.consumeTitleNotice()?.let { toast(it) }
            // A global refresh or a visible batch subsumes preceding stream-only updates.
            // Re-read the current owner; never replay a message captured before navigation.
            deferredStream = null
            // Keep the already-loaded streaming owner live while the single IO reader is outstanding.
            val active = controller.activeFor(selected?.id)
            // Only this synchronous, scoped overlay can transfer a prefix. An IO result,
            // navigation or full notification cannot authorize a replacement by key.
            // An unchanged owner may separately qualify for the exact-window check.
            val scoped = if (stream != null && stream.owner == selected?.id && stream.editor == editorGeneration &&
                displayWindow == null && active != null && active === controlOwner) currentShownWindow() else null
            val replacement = if (scoped != null && active != null) scoped.replace(active) else null
            if (replacement == null) {
                overlayLiveRows(shown, active)?.let { shown = it }
            } else if (replacement !== scoped) {
                shown = replacement.rows
                shownWindow = replacement
            }
            // Never grant the run cut on a fallback (including duplicate physical owners).
            val overlay = if (scoped == null || replacement == null || replacement === scoped) null else
                scoped.mappedRun?.takeIf { it.inputs.window === scoped.token }?.let { old ->
                    StreamOverlay(old, replacement.token)
                }
            if (overlay == null) publishChat()
            else publishChat(rowsChanged = true, projection = TimelinePublication(overlay))
            selected?.let { conversation ->
                refreshDrawerTerminalDisplay(conversation.id, active)
                val loaded = displayWindow == null && (active == null ||
                    (shown as? StreamingMessageRows)?.containsLive(active) == true || shown.any { (_, message) ->
                    message.conversationId == active.conversationId && message.id == active.id && message.runId == active.runId
                })
                if (!(displayWindow != null && (sidebarVisible || refreshHistoryLoading || paneDisplayPreparationPending(conversation.id)))) {
                    val needsRead = streamingHistoryRefresh.needsRead(active, loaded, controller.dataRevision, editorGeneration,
                        force = refreshHistoryTailConversation == conversation.id)
                    if (RuntimeDiagnostics.enabled) {
                        val forceRead = refreshHistoryTailConversation == conversation.id
                        val decision = listOf(controller.dataRevision, historyRequestSerial, editorGeneration,
                            needsRead, displayWindow != null, loaded, active != null, forceRead).joinToString(":")
                        if (decision != lastHistoryDecisionSignature) {
                            lastHistoryDecisionSignature = decision
                            val flags = (if (needsRead) 1L else 0L) + (if (displayWindow != null) 2L else 0L) +
                                (if (loaded) 4L else 0L) + (if (active != null) 8L else 0L) + (if (forceRead) 16L else 0L)
                            RuntimeDiagnostics.event(RuntimeDiagnostics.Stage.HISTORY_RECEIPT, RuntimeDiagnostics.Code.CHAT_HISTORY_DECISION,
                                count = controller.dataRevision, size = flags)
                        }
                    }
                    if (needsRead) loadRefreshedHistory(conversation)
                } else if (!refreshHistoryLoading && startingPaneTail(conversation.id) != null) {
                    streamingHistoryRefresh.needsRead(active, false, controller.dataRevision, editorGeneration, false)
                    loadRefreshedHistory(conversation)
                }
            }
            // Match against the durable rows after a stop receipt, never the previous live overlay.
            if (!refreshHistoryLoading && !refreshHistoryPending) prepareMessageActionSnapshot()
            if (sidebarVisible || retainedPage == "manage" || paneSnapshotRevision != currentPaneRevision())
                requestPaneRefresh(invalidate = false)
        }
        consumeOpenedAttachments()
    } }
    private fun consumeOpenedAttachments() {
        if (waitingForSetup) return
        if (!app.daiyu.android.attachments.OpenedAttachmentInbox.hasPending() || !generationResumed()) return
        if ((!controller.ready || !selectionReady) && controller.problem?.startsWith("会话恢复失败") != true) return
        val batch = app.daiyu.android.attachments.OpenedAttachmentInbox.take() ?: return
        val store = app.daiyu.android.attachments.OpenedFileStore(applicationContext)
        var accepted = false
        try {
            val blocker = when {
                controller.problem?.startsWith("会话恢复失败") == true -> EntryReason.RECOVERY_FAILED
                !controller.ready || !selectionReady -> EntryReason.SELECTION_NOT_READY
                batch.conversation != selected?.id?.value -> EntryReason.OWNER_CHANGED
                controller.dataBusy -> EntryReason.CONTROLLER_BUSY
                pendingTextSend != null || controller.textSendState() != null -> EntryReason.TEXT_SEND_PENDING
                composerMediaOwnsDraft() -> EntryReason.EDITOR_OR_MEDIA_BUSY
                videoSending || shizukuWritesBlocked -> EntryReason.WRITE_IN_PROGRESS
                else -> null
            }
            if (blocker != null) {
                RuntimeDiagnostics.attachmentEntry(EntryRoute.EXTERNAL_OPEN, EntryPhase.CHAT_BLOCKED, blocker)
                toast("草稿暂不可编辑；未添加附件，请稍后重新打开")
                return
            }
            val owner = ChatController.TextSendOwner(selected?.id, editorGeneration, draftRevision)
            val original = draft
            returnToChat(); dismissSidebar()
            if (ChatController.TextSendOwner(selected?.id, editorGeneration, draftRevision) != owner || draft != original ||
                controller.dataBusy || pendingTextSend != null || controller.textSendState() != null) {
                val reason = when {
                    controller.dataBusy -> EntryReason.CONTROLLER_BUSY
                    pendingTextSend != null || controller.textSendState() != null -> EntryReason.TEXT_SEND_PENDING
                    else -> EntryReason.OWNER_CHANGED
                }
                RuntimeDiagnostics.attachmentEntry(EntryRoute.EXTERNAL_OPEN, EntryPhase.CHAT_BLOCKED, reason)
                toast("当前会话已变化；未添加附件，请重新打开")
                return
            }
            val references = batch.documents.joinToString("\n") { it.reference() }
            val next = if (draft.isEmpty()) references else "$draft\n$references"
            updateDraft(next)
            accepted = draft == next
            RuntimeDiagnostics.attachmentEntry(EntryRoute.EXTERNAL_OPEN,
                if (accepted) EntryPhase.DRAFT_ADDED else EntryPhase.DRAFT_NOT_SAVED, count = batch.documents.size)
            if (accepted) { selectionStart = next.length; selectionEnd = next.length; publishChat(rowsChanged = false) }
            else toast("附件未加入")
        } finally {
            lifecycleScope.launch(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
                store.finish(batch.documents, accepted, platformSaf)
            }
        }
    }

    private fun currentAssistantLabel(): String {
        val conversation = selected
        val binding = if (conversation == null) assistantStore.selectedId.value else conversation.assistantId
        return if (binding == null) "未绑定助手" else assistantStore.assistants.value.firstOrNull { it.id == binding }?.name
            ?: "助手已删除，请重新绑定"
    }
    private fun savedModelLabel(): String = controller.retainedDeletedMainModel(selected?.id?.value) ?: confirmedModelLabel
    private fun readLoadedWindow(id: ConversationId, before: Long, count: Int): List<Pair<Long, Message>> =
        controller.database.chatMessages(id, before, count.coerceAtMost(ChatHistoryPayload.MAX_ROWS))
    private var timelineConversation: ConversationId? = null
    private var timelineEntries: List<app.daiyu.android.timeline.ChatTimelineEntry> = emptyList()
    private var timelineRead: kotlinx.coroutines.Job? = null
    private var timelineReadRevision = -1L
    private var timelineReadAnchors: Set<String>? = null

    // Positions drive the cuts; failed reconnects also own the error notice for their
    // exact reply. Elapsed time and reason changes only update the divider itself.
    private fun sameReconnectPositions(current: List<app.daiyu.android.timeline.ChatTimelineEntry.Reconnect>,
        previous: List<app.daiyu.android.timeline.ChatTimelineEntry>): Boolean {
        var index = 0
        for (entry in previous) {
            if (entry !is app.daiyu.android.timeline.ChatTimelineEntry.Reconnect) continue
            val next = current.getOrNull(index++) ?: return false
            if (entry.id != next.id || entry.anchor != next.anchor || entry.position != next.position ||
                (entry.status == "failed") != (next.status == "failed")) return false
        }
        return index == current.size
    }

    // One synchronous admission + publication, never retained on the Activity or sent to IO.
    // Re-read the window every time: reentrant selection or an overlay invalidates the order.
    private inner class TimelinePublication(val overlay: StreamOverlay? = null) {
        private var batch: ChatTimelineRows? = null
        private var displayBatch: DisplayTimelineRows? = null

        fun timelineRows(): ChatTimelineRows {
            val window = currentShownWindow()
            val messages = window.messages
            return batch?.takeIf { it.messages === messages }
                ?: ChatTimelineRows(messages, window.timelinePrefix).also { batch = it }
        }

        fun displayRows(window: app.daiyu.android.storage.MessageDisplayWindow): DisplayTimelineRows =
            displayBatch?.takeIf { it.window === window } ?: DisplayTimelineRows(window).also { displayBatch = it }

        fun currentTimelineAnchors(): Set<String> = displayWindow?.let { displayRows(it).anchorKeys() }
            ?: timelineRows().anchorKeys()
    }

    // A standalone invalidation has no admitted row order from the previous editor.
    private fun refreshTimeline() = refreshTimeline(TimelinePublication())

    private fun refreshTimeline(projection: TimelinePublication) {
        val id = selected?.id
        if (timelineConversation != id) {
            timelineRead?.cancel(); timelineRead = null
            timelineConversation = id; timelineEntries = emptyList(); timelineReadRevision = -1L; timelineReadAnchors = null
        }
        if (id == null || timelineRead?.isActive == true) return
        val revision = controller.timelineVersion(id)
        // Only the keys reach the reader. Never capture the calling publication in the job.
        val anchors = projection.currentTimelineAnchors()
        if (timelineReadRevision == revision && timelineReadAnchors == anchors) return
        val generation = editorGeneration
        val task = lifecycleScope.launch(start = CoroutineStart.LAZY) {
            // Start empty. The first access occurs on the main thread after the IO boundary.
            val admitted = TimelinePublication()
            var readFailed = false
            try {
                val entries = try { withContext(Dispatchers.IO) { RuntimeDiagnostics.measure(RuntimeDiagnostics.Stage.UI_PREPARE) { controller.timelineHistory(id, anchors) } } }
                    catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                    catch (_: Exception) { readFailed = true; return@launch }
                if (!activityUsable() || selected?.id != id || editorGeneration != generation || revision != controller.timelineVersion(id) || admitted.currentTimelineAnchors() != anchors) return@launch
                timelineEntries = entries; timelineReadRevision = revision; timelineReadAnchors = anchors
                publishChat(rowsChanged = false, projection = admitted)
            } finally {
                if (timelineRead === kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]) {
                    timelineRead = null
                    if (activityUsable() && selected?.id == id) {
                        if (controller.timelineVersion(id) != revision || editorGeneration != generation)
                            refreshTimeline()
                        else if (admitted.currentTimelineAnchors() != anchors)
                            refreshTimeline(admitted)
                        else if (readFailed && chatState.compressionActivities.isNotEmpty())
                            publishChat(rowsChanged = false, timelineReadFailed = true, projection = admitted)
                    }
                }
            }
        }
        timelineRead = task
        task.start()
    }
    private var messageMediaCommitRevision = 0L
    private data class MessageMediaKey(val conversation: ConversationId?, val data: Long, val generation: Long,
        val mediaCommit: Long, val owners: List<MessageId>)
    private var messageMediaKey: MessageMediaKey? = null
    private var messageMediaSnapshot by mutableStateOf<ControllerMessageMediaSnapshot?>(null)
    private var messageMediaRead: kotlinx.coroutines.Job? = null
    private var messageMediaRequested: MessageMediaKey? = null
    private var messageMediaPreparedLoader: app.daiyu.android.ui.screens.chat.conversation.MessageImageLoader? = null
    private var messageMediaRequestedLoader: app.daiyu.android.ui.screens.chat.conversation.MessageImageLoader? = null
    private fun currentMessageMediaKey() = MessageMediaKey(selected?.id, controller.dataRevision, editorGeneration, messageMediaCommitRevision, currentShownWindow().owners.media)

    // Display windows own their gallery. Detach the previous request before
    // cancellation so a late completion cannot clear a new, equal-key visit.
    private fun retireMessageMedia() {
        val previous = messageMediaRead
        messageMediaRead = null
        messageMediaRequested = null; messageMediaRequestedLoader = null
        messageMediaKey = null; messageMediaPreparedLoader = null
        messageMediaSnapshot = null
        previous?.cancel()
    }

    /** SQLite/asset reads occur in this host IO projection, never during composition. */
    private fun prepareMessageMedia() {
        if (displayWindow != null) {
            if (messageMediaRead != null || messageMediaKey != null || messageMediaRequested != null) retireMessageMedia()
            return
        }
        if (!controller.ready) return
        val key = currentMessageMediaKey()
        val loader = imageHost.historyLoader
        if (messageMediaKey == key && messageMediaPreparedLoader === loader ||
            messageMediaRead?.isActive == true && messageMediaRequested == key && messageMediaRequestedLoader === loader) return
        val previous = messageMediaRead
        messageMediaRead = null
        messageMediaRequested = key
        messageMediaRequestedLoader = loader
        previous?.cancel()
        // An editor-only change does not revoke this conversation's already verified display.
        // Dataset changes and other conversations still discard old grants; an accepted append does not.
        if (messageMediaSnapshot?.conversation != key.conversation || messageMediaKey?.data != key.data)
            messageMediaSnapshot = null
        val id = key.conversation
        val owners = key.owners.mapTo(hashSetOf()) { it.value }
        if (id == null) {
            messageMediaRequested = null; messageMediaRequestedLoader = null
            messageMediaKey = key; messageMediaPreparedLoader = loader
            return
        }
        val task = lifecycleScope.launch(start = CoroutineStart.LAZY) {
            val context = kotlinx.coroutines.currentCoroutineContext()
            try {
                val snapshot = try {
                    withContext(Dispatchers.IO) { RuntimeDiagnostics.measure(RuntimeDiagnostics.Stage.UI_PREPARE) { controller.messageMediaProjection(id, owners) { !context.isActive } } }
                } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                  catch (_: Exception) { null } // Damaged/missing witnesses never become grants.
                if (!activityUsable() || displayWindow != null || messageMediaRequested !== key ||
                    currentMessageMediaKey() != key) return@launch
                if (imageHost.historyLoader !== loader) return@launch
                messageMediaKey = key
                messageMediaPreparedLoader = loader
                // This index authorizes the full-screen gallery. It does not gate saved bubbles.
                if (snapshot != null) messageMediaSnapshot = snapshot
                publishChat()
            } finally {
                if (messageMediaRequested === key && messageMediaRequestedLoader === loader) {
                    messageMediaRead = null; messageMediaRequested = null; messageMediaRequestedLoader = null
                    if (activityUsable() && (currentMessageMediaKey() != key || imageHost.historyLoader !== loader)) publishChat()
                }
            }
        }
        messageMediaRead = task
        task.start()
    }

    private var toolPresentations = app.daiyu.android.ui.screens.chat.conversation.ToolPresentationCache()
    internal fun presentationCharges(): LongArray = longArrayOf(toolPresentations.sourceCharge(),
        toolPresentations.mountedCount().toLong())
    private var toolReceiptKey: ToolReceiptKey? = null
    private var toolReceiptSnapshot: app.daiyu.android.ui.RetainedToolOutcomes.Snapshot? = null
    private var toolReceiptRead: kotlinx.coroutines.Job? = null
    private var toolReceiptRequested: ToolReceiptKey? = null
    private var toolReceiptRequest: Any? = null
    private fun currentToolReceiptKey() = ToolReceiptKey(selected?.id, controller.dataRevision, editorGeneration,
        displayWindow?.let { app.daiyu.android.ui.RetainedToolOutcomes.sources(emptyList(), it) }
            ?: currentShownWindow().receiptSources,
        controller.activeFor(selected?.id)?.let(controller::runState))

    internal var toolReceiptReader: (List<Message>, app.daiyu.android.storage.MessageDisplayWindow?) ->
        app.daiyu.android.ui.RetainedToolOutcomes.Snapshot = { rows, display ->
        app.daiyu.android.ui.RetainedToolOutcomes.Snapshot.read(controller.database, rows, display)
    }

    private fun installPreparedToolReceipts(prepared: PaneConversationSnapshot?) {
        toolReceiptRead?.cancel()
        toolReceiptRead = null; toolReceiptRequested = null; toolReceiptRequest = null
        val key = prepared?.receiptKey?.copy(generation = editorGeneration)
        val matches = key?.canDisplayFor(currentToolReceiptKey()) == true
        toolReceiptSnapshot = prepared?.toolReceipts?.takeIf { matches }
        toolReceiptKey = key?.takeIf { matches }
    }

    private fun prepareToolReceipts(key: ToolReceiptKey): Boolean {
        if (toolReceiptKey?.canDisplayFor(key) == true) return true
        if (key.sources.isEmpty()) {
            toolReceiptRead?.cancel(); toolReceiptRead = null; toolReceiptRequested = null; toolReceiptRequest = null
            toolReceiptKey = key; toolReceiptSnapshot = null
            return true
        }
        if (toolReceiptRead?.isActive == true && toolReceiptRequested?.canDisplayFor(key) == true) return false
        toolReceiptRead?.cancel()
        toolReceiptRequested = key
        val request = Any()
        toolReceiptRequest = request
        val rows = currentShownWindow().messages
        val display = displayWindow
        val read = toolReceiptReader
        val task = lifecycleScope.launch(start = CoroutineStart.LAZY) {
            try {
                val snapshot = withContext(Dispatchers.IO) {
                    runInterruptible { ChatHistoryPayload.readOne { RuntimeDiagnostics.measure(RuntimeDiagnostics.Stage.UI_PREPARE) { read(rows, display) } } }
                }
                completeToolReceipts(request, key, snapshot)
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (_: Exception) {
                if (activityUsable() && toolReceiptRequest === request && key.canDisplayFor(currentToolReceiptKey())) {
                    RuntimeDiagnostics.event(RuntimeDiagnostics.Stage.TOOL_RECEIPT_PROJECTION, RuntimeDiagnostics.Code.FAILURE,
                        count = key.sources.size.toLong())
                    publishChat()
                }
            } finally {
                if (toolReceiptRequest === request) {
                    toolReceiptRead = null; toolReceiptRequested = null; toolReceiptRequest = null
                    if (activityUsable() && !key.canDisplayFor(currentToolReceiptKey())) publishChat()
                }
            }
        }
        toolReceiptRead = task
        task.start()
        return false
    }

    private fun completeToolReceipts(request: Any, key: ToolReceiptKey,
        snapshot: app.daiyu.android.ui.RetainedToolOutcomes.Snapshot) {
        if (!activityUsable() || toolReceiptRequest !== request || toolReceiptRequested != key ||
            !key.canDisplayFor(currentToolReceiptKey())) {
            RuntimeDiagnostics.event(RuntimeDiagnostics.Stage.UI_PREPARE, RuntimeDiagnostics.Code.RECEIPT_STALE,
                count = key.sources.size.toLong())
            return
        }
        toolReceiptKey = key; toolReceiptSnapshot = snapshot
        toolReceiptRead = null; toolReceiptRequested = null; toolReceiptRequest = null
        RuntimeDiagnostics.event(RuntimeDiagnostics.Stage.UI_PREPARE, RuntimeDiagnostics.Code.RECEIPT_ACCEPTED,
            count = key.sources.size.toLong())
        // Publish evidence now; a changed live phase can independently request its fresh projection.
        publishChat()
    }

    private fun composerPageAvailable(ignoreSidebar: Boolean = false) = (ignoreSidebar || !sidebarVisible) && controller.ready && selectionReady &&
        controller.problem?.startsWith("会话恢复失败") != true && !shizukuWritesBlocked && !mcpPreparing && mcpApproval == null

    private fun composerProjectionCurrent(composer: ComposerUi) =
        !controller.dataBusy && dataRevision == controller.dataRevision && composer.editorGeneration == editorGeneration

    private fun composerInputIdle() = controller.textSendState() == null && pendingTextSend == null &&
        !imageHost.sending && pendingComposerMedia == null

    private fun withComposerAdmission(composer: ComposerUi): ComposerUi {
        val pageAvailable = composerPageAvailable()
        val currentPage = composerProjectionCurrent(composer)
        val composerAvailable = pageAvailable && composerInputIdle() && currentComposerSuccessor() == null
        val allowed = composerAvailable && currentPage
        // Opening a tool does not write or resend the frozen draft. Each tool retains its own admission.
        val submitting = composer.preparingSendKey != null || composer.mediaSubmissionKey != null
        val toolsAvailable = pageAvailable && currentPage && submitting
        // The drawer owns input and IME, but is not a reason to dim the revealed chat.
        val drawerKeepsComposerAppearance = sidebarVisible && currentPage && composerPageAvailable(ignoreSidebar = true) &&
            (submitting || controller.textSendState() == null && pendingTextSend == null && !imageHost.sending)
        return composer.copy(enabled = allowed || (pageAvailable && currentPage && currentComposerSuccessor() != null), toolsAvailableDuringSend = toolsAvailable,
            drawerKeepsComposerAppearance = drawerKeepsComposerAppearance,
            gptSpeedSaving = composerAvailable && gptSpeedSaveOwner != null,
            gptSpeedEnabled = allowed && controller.active == null && !controller.hasLiveChildTasks() &&
                gptSpeedSaveOwner == null && pendingTextSend == null &&
                !imageHost.sending && !videoSending && inlineMessageEditor == null)
    }

    private fun publishChat() = publishChat(rowsChanged = true)

    private fun publishChat(rowsChanged: Boolean, scrollRequest: ChatScrollRequest? = chatState.scrollRequest,
        timelineReadFailed: Boolean = false, projection: TimelinePublication) {
        app.daiyu.android.diagnostics.synchronousTrace("daiyu.chat.publish") {
        val deletion = ComposerDeleteTrace.current
        val publishStart = if (deletion == null) 0L else System.nanoTime()
        val serial = ++chatPublishSerial
        RuntimeDiagnostics.measure(RuntimeDiagnostics.Stage.UI_PUBLISH) {
            if (rowsChanged) {
                refreshTimeline(projection)
                ensureHistoryIndex()
            }
            contextReceiptRevision = controller.contextUsageRevision
            conversationUsageRevision = controller.usageRevision
            taskLocationVisit?.takeIf { !taskLocationCurrent(it) }?.let(::cancelTaskLocation)
            guiEditor?.let { entry ->
                if (controller.guiEntry() !== entry) guiEditor = null
                else if (!entry.submitted && !guiOwnerCurrent(entry)) cancelGuiEditor(entry)
            }
            refreshUniversalAdmission()
            cascadeVoice.update(controller.activeFor(selected?.id), currentShownWindow().messages, selected?.id?.value)
            syncHaptics()
            // Also catches new-chat -> persisted conversation after sending, without auto-playing.
            speechHost.syncConversation(selected?.id?.value)
            imageHost.syncConversation(selected?.id?.value)
            if (videoHost.state.conversation != selected?.id?.value) videoHost.enter(selected?.id?.value)
            if (rowsChanged) refreshReplyIdentities()
            if (rowsChanged) questionRows = if (!controller.hasQuestionCleanupRetry()) emptyMap() else buildMap {
                // Failed cleanup can outlive the visible stream. Only the current
                // controller's exact owner may offer a retry, never the row status.
                for ((_, message) in shown) {
                    if (message.role == Message.ASSISTANT_ROLE && controller.canRetryQuestionCleanup(message))
                        put(message.id.value, QuestionRowUi(message, retryCleanup = true))
                }
            }
            val state = controlOwner?.let { controller.runState(it) }
            val phase = composerPhaseForRun(state?.pauseRequested)
            if (RuntimeDiagnostics.enabled) {
                // Separate execution state from a terminal reply that only has ink/workflow left.
                val flags = (if (voiceForeground) 1 else 0) or
                    (if (controlOwner != null) 2 else 0) or (if (state?.pauseRequested == true) 4 else 0) or
                    (if (state == null && controller.replyAdmission.pending(selected?.id) && selected != null) 8 else 0)
                val projection = controlOwner?.id?.value to flags
                if (projection != lastReplyControlProjection) {
                    lastReplyControlProjection = projection
                    RuntimeDiagnostics.event(RuntimeDiagnostics.Stage.CHAT_PRESENTATION,
                        RuntimeDiagnostics.Code.REPLY_CONTROL_PROJECTION, count = flags.toLong())
                }
            }
            val messageEditBlocked = inlineMessageEditor?.let { !messageEditTargetForDisplay(it) } == true
            val checkingMessageEdit = selectionReady && messageEditBlocked && messageActionLoading != null
            if (voiceForeground && retainedPage == "chat") {
                // Page-level recovery/editor errors have no request owner. Never mirror a
                // request error or an upstream reconnect notice into a global toast.
                val problem = controller.problem?.takeIf { it.startsWith("会话恢复失败") } ?: when {
                    initialChatReadFailed && !selectionReady -> "会话恢复失败"
                    !selectionReady || !messageEditBlocked || checkingMessageEdit -> null
                    messageActionSnapshot == null -> "暂时无法核对消息；未保存编辑已保留"
                    else -> "原消息或会话结构已变化；编辑已保留，请复制后重新编辑"
                }
                if (problem != lastChatProblemNotice) {
                    lastChatProblemNotice = problem
                    problem?.let(::toast)
                }
            }
            val savedTimeline = timelineEntries.takeIf { timelineConversation == selected?.id }.orEmpty()
            val visibleTimeline = displayWindow?.let {
                projection.displayRows(it).withStoppedRuns(savedTimeline)
            } ?: projection.timelineRows().withStoppedRuns(savedTimeline)
            val activeCompressions = controller.compressionActivities.filter { it.conversationId == selected?.id?.value }
            val previousNotices = chatState.compressionActivities
            val visibleCompressions = if (previousNotices.isEmpty() || previousNotices == activeCompressions ||
                chatState.conversationKey != selected?.id?.value || timelineReadFailed) activeCompressions else {
                // A composer-only publish may observe the commit before the controller notification.
                if (!rowsChanged && timelineReadRevision != controller.timelineVersion(selected?.id))
                    refreshTimeline(projection)
                app.daiyu.android.timeline.compressionNoticesForDisplay(activeCompressions, previousNotices,
                    selected?.id?.value, controller.completedMainCompression(selected?.id),
                    timelineRead?.isActive == true && timelineReadRevision != controller.timelineVersion(selected?.id), visibleTimeline)
            }
            // A temporary notice decorates the existing workflow. Only durable timeline entries
            // can establish a new workflow boundary.
            val timelineMapping = if (displayWindow != null || visibleTimeline.isEmpty()) null else
                projection.timelineRows().prefix?.mappingFor(visibleTimeline)
            val workflowBoundaries = timelineMapping?.boundaries
                ?: app.daiyu.android.timeline.workflowBoundaries(visibleTimeline)
            val oldBoundaries = if (visibleTimeline === chatState.timeline) workflowBoundaries else
                app.daiyu.android.timeline.workflowBoundaries(chatState.timeline)
            val sendPreview = pendingTextSend?.takeIf {
                it.editorOwner == ChatController.TextSendOwner(selected?.id, editorGeneration, draftRevision)
            }?.takeUnless { pending -> controller.textSendState()?.let {
                it.ticket === pending.ticket && it.waitingForPresentation
            } == true }?.let { pending ->
                val receipt = controller.textSendState()?.takeIf { it.ticket === pending.ticket }?.result
                    as? ChatController.TextSendResult.Accepted
                app.daiyu.android.ui.screens.chat.conversation.ChatSubmissionPreview(pending.ticket.previewKey,
                    pending.text, settledAssistantId = receipt?.assistant?.id?.value, settledUserId = receipt?.userId)
            } ?: acceptedTextPreview?.takeIf { it.first == selected?.id }?.second
            // Keep the source draft for admission/rejection, but show it only once in the pending bubble.
            val hideTextSubmission = inlineMessageEditor == null && pendingTextSend?.let { pending ->
                pending.editorOwner == ChatController.TextSendOwner(selected?.id, editorGeneration, draftRevision) &&
                    pending.text == draft && controller.textSendState()?.ticket === pending.ticket
            } == true
            val regeneration = controller.regenerationPreview(selected?.id)
            if (submittedEditMedia?.first != regeneration?.key) submittedEditMedia = null
            regeneration?.assistantId?.let { id ->
                regeneration.replyIdentity?.let { identity -> replyIdentities = replyIdentities + (id to identity) }
            }
            pendingComposerMedia?.takeIf { it.imageUserId != null && !imageHost.sending }?.let { rejected ->
                pendingComposerMedia = null
                if (rejected.editor == composerMediaOwner() && rejected.successor.text != null) {
                    finishComposerSuccessor(rejected.successor); draftRevision++
                }
                if (userMessageEntrance?.key == rejected.preview.key) userMessageEntrance = null
            }
            val pendingMedia = pendingComposerMedia?.takeIf { it.editor == composerMediaOwner() }
            val imageSubmitting = imageHost.submissionVisualKey != null && imageHost.session.frozen?.let {
                it.revision == draftRevision && it.text == draft && imageHost.session.attempt != null
            } == true
            val hideVideoSubmission = videoReceiptRequest?.let { request ->
                videoSending && videoReceiptEditor == videoUi.editor() && request.conversation == selected?.id?.value
            } == true
            val queuedMediaDraftKey = supplementDraft.pending?.takeIf {
                it.editor == supplementEditor() && it.messageId == queuedComposerSuccessor?.first
            }?.messageId?.value
            val successor = currentComposerSuccessor()
            val hideSubmittedDraft = hideTextSubmission || regeneration?.editedText != null || imageSubmitting ||
                hideVideoSubmission || pendingMedia != null || queuedMediaDraftKey != null
            regeneration?.takeIf { it.editedText != null }?.let { preview ->
                val key = "pending-regeneration:${preview.key}"
                if (submittedEditMedia?.first != preview.key) {
                    if (userMessageEntrance?.key != key) userMessageEntrance = UserMessageEntrance(key, waitForIme = true, editReplacement = true).also {
                        it.revisionReady = false
                    }
                    preview.userId?.let { userMessageEntrance?.messageId = it }
                } else if (userMessageEntrance?.key == key) userMessageEntrance = null
            }
            val submissionPreview = regeneration?.let { preview ->
                val target = preview.target
                val key = app.daiyu.android.timeline.TimelineAnchor(target.conversationId.value, target.runId.value,
                    target.messageId.value, target.segmentIndex).listKey
                app.daiyu.android.ui.screens.chat.conversation.ChatSubmissionPreview("pending-regeneration:${preview.key}",
                    text = preview.editedText, replaceFromKey = key, settledAssistantId = preview.assistantId,
                    settledUserId = preview.userId.takeIf { preview.editedText != null },
                    editMedia = submittedEditMedia?.takeIf { it.first == preview.key }?.second)
            } ?: pendingMedia?.takeIf { it.appendTo == null }?.preview ?: sendPreview
            toolPresentations.scope(selected?.id?.value)
            val currentReceipts = currentToolReceiptKey()
            val receiptsReady = prepareToolReceipts(currentReceipts)
            prepareMessageMedia()
            // Validate every row publication before binding questions or admitting
            // an unchanged mapping. Chrome-only changes still defer it until needed.
            val publication = if (displayWindow == null && receiptsReady &&
                (rowsChanged || toolReceiptSnapshot?.hasQuestionEvidence == true))
                ChatTurnMapper.Publication(projection.timelineRows()) else null
            if (receiptsReady) questionCards = buildMap {
                // No matching evidence means questionProjection cannot admit even a read-only card.
                if (toolReceiptSnapshot?.hasQuestionEvidence != true) return@buildMap
                fun collect(conversation: ConversationId, run: RunId, message: MessageId, role: String,
                    blocks: List<MessageBlock>) {
                    if (role != Message.ASSISTANT_ROLE) return
                    val evidence = toolReceiptSnapshot?.questionEvidence(conversation.value, run.value, message.value) ?: return
                    val owner = WorkStepOwnerUi(conversation.value, run.value, message.value)
                    for (block in blocks) {
                        if (block !is MessageBlock.Tool || block.invocation.name != ASK_USER_TOOL_NAME) continue
                        controller.questionProjection(conversation, run, message, role, block.invocation, evidence)?.let { question ->
                            put(owner to block.invocation, question.confirmed(questionCards[owner to block.invocation]))
                        }
                    }
                }
                val display = displayWindow
                if (display == null) currentShownWindow().questionRows(checkNotNull(publication).history).forEach { message ->
                    collect(message.conversationId, message.runId, message.id, message.role, message.blocks)
                } else for (entry in projection.displayRows(display).ordered) {
                    val row = display.rows[entry.sourcePhysicalIndex].second
                    val part = entry.part
                    if (part == null) collect(row.conversationId, row.runId, row.id, row.role, row.blocks)
                    else collect(row.conversationId, row.runId, part.messageId, part.role, part.blocks)
                }
            }
            else questionCards = if (toolReceiptKey?.conversation != selected?.id) emptyMap()
                else questionCards.mapValues { (_, question) -> question.readOnly() }
            val reconnects = if (!rowsChanged && visibleTimeline === chatState.timeline &&
                chatState.conversationKey == selected?.id?.value) emptyList() else
                timelineMapping?.reconnects ?: visibleTimeline.filterIsInstance<app.daiyu.android.timeline.ChatTimelineEntry.Reconnect>()
            // IO preparation and question binding above still run on every publication.
            // Build the per-tool position indexes only when the mapper will consume them.
            var mappedInputs: MappingInputs? = null
            var projectedTurns: List<ChatTurnUi>? = null
            fun mapPublishedTurns(): List<ChatTurnUi> {
                val committed = controller.activeFor(selected?.id)?.let(controller::committedToolReceipts)
                val zone = if (appearance.messageTimestampsEnabled) java.time.ZoneId.systemDefault() else null
                val window = if (publication == null) null else currentShownWindow()
                val loaded = toolReceiptKey
                val compatible = loaded?.canDisplayFor(currentReceipts) == true
                val live = controlOwner
                val inputs = if (rowsChanged && serial == chatPublishSerial && selectionReady && historyWindowReady &&
                    !controller.dataBusy && live != null && live.conversationId == selected?.id &&
                    live === controller.activeFor(selected?.id) && currentReceipts.execution != null &&
                    (committed == null || committed.message.let { it.conversationId == live.conversationId &&
                        it.runId == live.runId && it.id == live.id }) && displayWindow == null && window != null &&
                    publication != null && publication.messages === window.messages &&
                    currentReceipts.sources === window.receiptSources && receiptsReady && compatible && loaded != null &&
                    (currentReceipts.sources.isEmpty() || toolReceiptSnapshot != null) &&
                    loaded.data == controller.dataRevision && loaded.generation == editorGeneration &&
                    loaded.conversation == live.conversationId) {
                    StreamingTurnPartition.from(publication, live)?.let { partition ->
                        MappingInputs(partition, window.token, loaded.data, loaded.generation, zone, loaded,
                            toolReceiptSnapshot, messageMediaSnapshot, replyIdentities, questionCards,
                            visibleTimeline, publication.messages, unfiltered = shownEarlierSupplements.isEmpty())
                    }
                } else null
                mappedInputs = inputs
                val overlay = projection.overlay
                // No transfer across windows. All read/authority gates above have
                // run, and withStreamingOwner below still projects current controls.
                val previous = window?.mappedRun
                if (overlay == null && previous != null && inputs != null && publication != null &&
                    visibleTimeline === chatState.timeline && chatState.conversationKey == selected?.id?.value &&
                    serial == chatPublishSerial) {
                    val installed = inputs.unchangedRun(previous, chatState.turns)
                    if (installed != null) {
                        toolPresentations.retain(publication.history)
                        ReplayFrameProbe.point(ReplayFrameProbe.Work.MAPPING_KEPT)
                        return installed
                    }
                }
                val prefix = if (shownEarlierSupplements.isEmpty() && inputs != null && overlay != null && overlay.target === inputs.window &&
                    chatState.conversationKey == selected?.id?.value && overlay.previous.published.get() === chatState.turns &&
                    inputs.matches(overlay.previous.inputs) && workflowBoundaries == oldBoundaries &&
                    (visibleTimeline === chatState.timeline || sameReconnectPositions(reconnects, chatState.timeline))) {
                    inputs.partition.prefixFrom(overlay.previous.inputs.partition, chatState.turns)
                } else null
                // Narrow only the mapper's position lookup, never the read key or the
                // receipt evidence. The cut is between runs: every occurrence of every
                // queried owner, including repeated call ids, is in this publication's run.
                if (ReplayFrameProbe.sink != null) ReplayFrameProbe.point(when {
                    prefix != null -> ReplayFrameProbe.Work.MAPPING_SUFFIX
                    inputs == null -> ReplayFrameProbe.Work.MAPPING_INELIGIBLE
                    inputs.partition.hasRunTools -> ReplayFrameProbe.Work.MAPPING_TOOLS
                    else -> ReplayFrameProbe.Work.MAPPING_FULL
                })
                val scopedSources = if (prefix == null) null else window?.runSources
                val committedReceipts = app.daiyu.android.ui.RetainedToolOutcomes.committedReader(
                    committed, scopedSources ?: currentReceipts.sources)
                val retainedReceipts = if (displayWindow != null) null else loaded?.let { loaded ->
                    if (scopedSources != null) toolReceiptSnapshot?.projectionReader(
                        controller::runState, controller::runStopping, currentSources = scopedSources)
                    else toolReceiptSnapshot?.displayReader(loaded, currentReceipts, controller::runState, controller::runStopping)
                }
                fun displayLiveOwner(owner: WorkStepOwnerUi) = controller.activeForKey(owner.conversationId)?.takeIf {
                    it.conversationId.value == owner.conversationId && it.runId.value == owner.runId && it.id.value == owner.messageId
                }
                val visibleToolReceipts = { message: Message, block: MessageBlock.Tool ->
                    committedReceipts(WorkStepOwnerUi(message.conversationId.value, message.runId.value, message.id.value), block)
                        ?: retainedReceipts?.invoke(message, block) ?: if (receiptsReady && block.result != null) null else {
                        val live = displayLiveOwner(WorkStepOwnerUi(message.conversationId.value, message.runId.value, message.id.value))
                        app.daiyu.android.ui.RetainedToolOutcomes.pendingProjection(message, block,
                            liveState = live?.let(controller::runState), stopping = live?.let(controller::runStopping) == true)
                    }
                }
                val retainedDisplayReceipts = if (displayWindow == null) null else toolReceiptKey?.let { loaded ->
                    toolReceiptSnapshot?.displayRowReader(loaded, currentReceipts,
                        liveState = { owner -> displayLiveOwner(owner)?.let(controller::runState) },
                        stopping = { owner -> displayLiveOwner(owner)?.let(controller::runStopping) == true })
                }
                val displayReceiptSources = if (displayWindow == null) emptyMap() else currentReceipts.sources.associateBy {
                    WorkStepOwnerUi(it.conversation, it.run, it.message)
                }
                val visibleDisplayReceipts = { owner: WorkStepOwnerUi, block: MessageBlock.Tool ->
                    committedReceipts(owner, block) ?: retainedDisplayReceipts?.invoke(owner, block) ?: if (receiptsReady && block.result != null) null else {
                        val live = displayLiveOwner(owner)
                        displayReceiptSources[owner]?.let { source ->
                            app.daiyu.android.ui.RetainedToolOutcomes.pendingProjection(source.status, block,
                                liveState = live?.let(controller::runState), stopping = live?.let(controller::runStopping) == true)
                        }
                    }
                }
                val visibleChildNames = if (compatible) toolReceiptSnapshot?.childAgentNames.orEmpty() else emptyMap()
                // Only the local mapper can omit earlier owner offsets and failures.
                // The UI and invalidation checks always receive the complete timeline.
                val mappedReconnects = if (prefix != null && live != null && timelineMapping != null)
                    timelineMapping.forRun(live) else reconnects
                return displayWindow?.let { window -> ChatTurnMapper.mapDisplay(window,
                    toolReceipt = visibleDisplayReceipts, presentations = toolPresentations,
                    displayRows = projection.displayRows(window),
                    dedicatedTool = { owner, block -> if (block.invocation.name != ASK_USER_TOOL_NAME) null else
                        questionCards[owner to block.invocation]?.identity?.storageKey },
                    timestamp = { time -> if (zone == null) "" else MessageTimestampFormatter.timestamp(time, true, zone) },
                    reconnects = reconnects, boundariesAfter = workflowBoundaries, childTaskNames = visibleChildNames) }?.let { orderedRecentTurns(it, displayWindow?.earlierSupplementKeys.orEmpty()) } ?: ChatTurnMapper.map(publication ?: ChatTurnMapper.Publication(
                    projection.timelineRows(), validateFlat = receiptsReady), prefix = prefix,
                    messageVideos = { message -> messageMediaSnapshot?.videos(message).orEmpty() },
                    reconnects = mappedReconnects, boundariesAfter = workflowBoundaries,
                    assistantIdentity = { _, owner -> replyIdentities[owner] }, dedicatedTool = { message, block ->
                        if (block.invocation.name != ASK_USER_TOOL_NAME) null else {
                            val owner = WorkStepOwnerUi(message.conversationId.value, message.runId.value, message.id.value)
                            questionCards[owner to block.invocation]?.identity?.storageKey
                        }
                    }, timestamp = { message ->
                        if (zone == null) "" else MessageTimestampFormatter.timestamp(message, enabled = true, zone = zone)
                    }, presentations = toolPresentations, toolReceipt = visibleToolReceipts,
                    childTaskNames = visibleChildNames).let { orderedRecentTurns(it, shownEarlierSupplements) }
            }
            val remapTurns = rowsChanged || chatState.conversationKey != selected?.id?.value ||
                workflowBoundaries != oldBoundaries ||
                (visibleTimeline !== chatState.timeline && !sameReconnectPositions(reconnects, chatState.timeline))
            val traceProjection = app.daiyu.android.diagnostics.ChatGeometryTrace.active
            if (traceProjection && (visibleCompressions != chatState.compressionActivities || workflowBoundaries != oldBoundaries)) {
                app.daiyu.android.diagnostics.ChatGeometryTrace.record("workflow_boundary_projection",
                    "active_notices" to visibleCompressions.size,
                    "previous_notices" to chatState.compressionActivities.size,
                    "added_boundaries" to (workflowBoundaries - oldBoundaries).size,
                    "removed_boundaries" to (oldBoundaries - workflowBoundaries).size,
                    "remap" to remapTurns)
            }
            val previousProjection = if (traceProjection) chatState else null
            val compressionChange = if (RuntimeDiagnostics.enabled && chatState.conversationKey == selected?.id?.value &&
                (workflowBoundaries != oldBoundaries || visibleCompressions != chatState.compressionActivities)) {
                val oldReceipts = chatState.timeline.filterIsInstance<app.daiyu.android.timeline.ChatTimelineEntry.Compression>()
                val receipts = visibleTimeline.filterIsInstance<app.daiyu.android.timeline.ChatTimelineEntry.Compression>()
                if (oldReceipts != receipts || visibleCompressions != chatState.compressionActivities)
                    Triple(chatState, oldReceipts.size, receipts.size) else null
            } else null
            chatState = chatState.copy(title = selected?.title ?: "代鱼", conversationKey = selected?.id?.value,
                indexedHistory = indexedHistory?.takeIf { it.index.conversation == selected?.id },
                indexedPrefixSize = indexedHistory?.takeIf { it.index.conversation == selected?.id }
                    ?.prefixSize((displayWindow?.rows ?: shown).firstOrNull()?.first) ?: 0,
                historyReady = historyWindowReady || initialChatReadFailed ||
                    !selectionReady && controller.problem?.startsWith("会话恢复失败") == true,
                scrollRequest = scrollRequest,
                contentRevision = chatState.contentRevision + if (rowsChanged) 1 else 0,
                replyAdmissionRevision = controller.replyAdmission.displayTarget()?.revision,
                timeline = visibleTimeline,
                compressionActivity = null,
                compressionActivities = visibleCompressions,
                turns = ChatTurnMapper.withStreamingOwner(if (!remapTurns) chatState.turns.takeIf { chatState.conversationKey == selected?.id?.value }.orEmpty() else mapPublishedTurns(),
                    controlOwner, phase = state?.phase ?: ExecutionPhase.IDLE, pauseRequested = state?.pauseRequested == true,
                    stopRequested = controlOwner?.let(controller::runStopping) == true,
                    waitTimings = state?.waitTimings.orEmpty(),
                    terminalTargets = state?.terminalTargets.orEmpty(),
                    cleanupWarning = controller.completedCleanupWarning(selected?.id),
                    previousTurns = chatState.turns.takeIf { chatState.conversationKey == selected?.id?.value }.orEmpty()).also { projected ->
                    projectedTurns = projected
                    // Transfer the selected cover before the first publication of the matching saved row.
                    acceptedVideoCovers?.let { (id, covers) ->
                        projected.filterIsInstance<ChatTurnUi.User>().firstOrNull { it.id == id && !it.pending }?.let { row ->
                            imageHost.installQueuedThumbnails(row, ImageChatHost.QueuedThumbnails(emptyMap(), covers))
                            acceptedVideoCovers = null
                        }
                    }
                    if (acceptedMediaPreviews.isNotEmpty()) {
                        projected.forEach { row -> if (row is ChatTurnUi.User && !row.pending) acceptedMediaPreviews.remove(row.id) }
                    }
                    if (queuedSupplementEntrances.isNotEmpty() || queuedSupplementThumbnails.isNotEmpty()) {
                        var admitted: ChatTurnUi.User? = null
                        for (row in projected) if (row is ChatTurnUi.User && !row.pending) {
                            queuedSupplementThumbnails[row.id]?.let { thumbnails ->
                                if (imageHost.installQueuedThumbnails(row, thumbnails)) queuedSupplementThumbnails.remove(row.id)
                            }
                            if (queuedSupplementEntrances.remove(row.id)) admitted = row
                        }
                        // Queueing does not animate. The exact durable row claims the entrance in its first publication.
                        admitted?.let {
                            userMessageEntrance = UserMessageEntrance(it.id).apply {
                                supplementAnchor = chatState.turns.lastOrNull()?.listKey
                            }
                        }
                    }
                },
                submissionPreview = submissionPreview,
                acceptedMediaPreviews = selected?.id?.let { conversation ->
                    acceptedMediaPreviews.values.filter { it.first == conversation }.map { it.second }
                }.orEmpty(),
                userMessageEntrance = userMessageEntrance,
                localSendFailure = controller.localSendFailure(selected?.id),
                progressText = when {
                    controller.dataBusy -> controller.dataStatusForDisplay
                    checkingMessageEdit -> "正在核对消息；未保存编辑已保留"
                    else -> null
                },
                composer = ComposerUi(text = if (successor != null) successor.text.orEmpty()
                    else if (hideSubmittedDraft) "" else inlineMessageEditor?.text ?: draft,
                    selectionStart = if (successor?.text != null) selectionStart else if (hideSubmittedDraft || successor != null) 0
                    else inlineMessageEditor?.selectionStart ?: selectionStart,
                    selectionEnd = if (successor?.text != null) selectionEnd else if (hideSubmittedDraft || successor != null) 0
                    else inlineMessageEditor?.selectionEnd ?: selectionEnd,
                    editingMessageCanSubmit = inlineMessageEditor?.let { it.canSubmit && !editReferencePending(it) } == true,
                    editingMessageBlocked = messageEditBlocked,
                    mainContextCompressing = controller.isMainContextCompressing(selected?.id),
                    regenerationPreparingKey = submissionPreview?.key?.takeIf { regeneration != null && !regeneration.cutWithoutReply && (controlOwner == null || controller.dataBusy) },
                    regenerationPausing = regeneration?.pausing == true,
                    preparingSendKey = pendingTextSend?.takeIf { pending ->
                        controller.textSendState()?.let { it.ticket === pending.ticket } == true
                    }?.ticket?.previewKey,
                    waitingForPresentation = controller.textSendState()?.let { sending ->
                        sending.owner.conversationId == selected?.id && sending.waitingForPresentation
                    } == true,
                    pendingSendPaused = pendingMedia?.pauseControl?.let(controller::composerSendPaused)
                        ?: pendingTextSend?.takeIf { pending -> controller.textSendState()?.let {
                            it.ticket === pending.ticket && !it.waitingForPresentation
                        } == true }?.ticket?.pauseControl?.let(controller::composerSendPaused)
                        ?: state?.pauseRequested?.takeIf { pendingMedia?.appendTo != null || queuedMediaDraftKey != null },
                    mediaSubmissionKey = pendingMedia?.preview?.key ?: queuedMediaDraftKey ?: imageHost.submissionVisualKey ?: videoReceiptRequest?.takeIf {
                        videoSending && videoReceiptEditor == videoUi.editor() &&
                            videoReceiptEditor?.conversation == selected?.id?.value
                    }?.let { "video:${it.owner}:${it.revision}" },
                    editorGeneration = editorGeneration,
                    draftRevision = draftRevision, draftOwnerKey = selected?.id?.value ?: "new-draft",
                    phase = phase, controlOwnerKey = controlOwner?.id?.value,
                    mainOutputRate = if (state?.phase == ExecutionPhase.STREAMING && !state.pauseRequested) {
                        controlOwner?.takeIf { it.conversationId == selected?.id }
                            ?.let(controller::outputRateFor)?.let { it::label }
                    } else null,
                    queuedMessages = selected?.id?.let { conversation -> controller.queuedSupplements(conversation).map { entry ->
                        val references = ComposerReferences(entry.message.queuedSource())
                        app.daiyu.android.ui.screens.chat.conversation.QueuedMessageUi(entry.message.id.value,
                            references.text, buildList {
                                entry.message.blocks.filterIsInstance<app.daiyu.android.domain.MessageBlock.Image>().forEachIndexed { index, image ->
                                    add("图片 ${index + 1} · ${image.reference.width} × ${image.reference.height}")
                                }
                                entry.message.blocks.videoAssets().forEachIndexed { index, video ->
                                    add("视频 ${index + 1} · ${video.width} × ${video.height} · ${video.durationMs / 1000} 秒")
                                }
                                references.references.forEach { add("${it.kind} · ${it.label}") }
                            }, when (entry.state) {
                                SupplementQueueStore.State.QUEUED -> null
                                SupplementQueueStore.State.REJECTED -> "未发送，任务已结束或拒绝接入"
                                SupplementQueueStore.State.UNCONFIRMED -> "接入结果未确认，请核对聊天记录"
                                SupplementQueueStore.State.INTERRUPTED -> "任务已中断"
                            }, entry.state != SupplementQueueStore.State.UNCONFIRMED)
                    } }.orEmpty(),
                    imageSendAvailable = inlineMessageEditor == null && imageHost.session.attachments.state.value.canSubmit && !imageHost.busy &&
                        videoHost.state.items.isEmpty() && !videoSending &&
                        (controller.active == null || controlOwner?.let(controller::canSupplement) == true),
                    imageSendBlocked = inlineMessageEditor?.let { it.uncertain || it.additions.blocked || editReferencePending(it) } ?: (imageHost.busy || imageHost.hasAttachments &&
                        (!imageHost.session.attachments.state.value.canSubmit || state != null && controlOwner?.let(controller::canSupplement) != true)),
                    modelLabel = savedModelLabel(),
                    reasoningLabel = try { ReasoningEffort.textPreference(reasoningPreference.snapshot(selected?.id?.value), model = confirmedReasoningModel).displayName } catch (_: Exception) { "配置无效，需重存" },
                    gptSpeedMode = confirmedGptSpeed?.mode,
                    assistantLabel = if (!rowsChanged || controller.dataBusy) chatState.composer.assistantLabel else currentAssistantLabel(),
                    supplementAvailable = controlOwner?.let(controller::canSupplement) == true &&
                        supplementDraft.pending == null && !supplementMediaBlocked(),
                    supplementPending = supplementDraft.pending?.editor?.conversationId == selected?.id?.value &&
                        supplementDraft.pending != null,
                    executionPhase = state?.phase,
                ).let(::withComposerAdmission))
            // Authorize only what was actually assigned. A nested publication, equal
            // state suppressed by Compose, or a non-mapping update cannot retag old UI.
            val installed = shownWindow
            if (installed != null && (remapTurns || serial != chatPublishSerial)) {
                val mapped = mappedInputs
                installed.mappedRun = if (mapped != null && serial == chatPublishSerial &&
                    installed.token === mapped.window && installed.rows === shown && displayWindow == null &&
                    chatState.turns === projectedTurns) MappedRun(mapped, chatState.turns) else null
            }
            compressionChange?.let { (old, oldReceipts, receipts) ->
                val before = old.turns
                val after = chatState.turns
                val oldTail = before.lastOrNull() as? ChatTurnUi.Assistant
                val tail = after.lastOrNull() as? ChatTurnUi.Assistant
                RuntimeDiagnostics.compressionProjection(old.compressionActivities.size, visibleCompressions.size,
                    oldReceipts, receipts, (workflowBoundaries - oldBoundaries).size, (oldBoundaries - workflowBoundaries).size,
                    before.size, after.size, before.size == after.size && before.indices.all { before[it].listKey == after[it].listKey },
                    oldTail?.listKey == tail?.listKey,
                    oldTail != null && oldTail.actionKey == tail?.actionKey, remapTurns)
            }
            if (RuntimeDiagnostics.enabled) userMessageEntrance?.takeIf { it.needsImageProjection }?.let { entry ->
                val composer = chatState.composer
                entry.observeImageProjection(
                    rowProjected = chatState.turns.any { it is ChatTurnUi.User && it.id == entry.messageId },
                    visibleControlOwner = composer.controlOwnerKey?.takeIf {
                        composer.mediaSubmissionKey == null && composer.preparingSendKey == null &&
                            composer.regenerationPreparingKey == null && composer.phase == ComposerPhase.RUNNING &&
                            composer.text.isBlank() && !composer.imageSendAvailable && !composer.videoSendAvailable &&
                            !composer.editingMessageCanSubmit && composer.enabled
                    },
                )
            }
            if (previousProjection != null) {
                userMessageEntrance?.let { entry ->
                    val send = controller.textSendState()
                    entry.trace("projection",
                        "waiting_for_presentation" to (send != null && send.ticket.previewKey == entry.key && send.waitingForPresentation),
                        "preview_row" to (submissionPreview?.key == entry.key),
                        "durable_row" to chatState.turns.any { it is ChatTurnUi.User && it.matchesKey(entry.messageId) },
                        "claimed" to entry.claimed)
                }
                val tail = chatState.turns.lastOrNull() as? ChatTurnUi.Assistant
                val oldTail = previousProjection.turns.lastOrNull() as? ChatTurnUi.Assistant
                val sameConversation = previousProjection.conversationKey == chatState.conversationKey
                val oldWorkflow = oldTail?.workProcess
                val workflow = tail?.workProcess
                val oldWorkflowSteps = oldWorkflow?.segments?.sumOf { it.steps.size } ?: 0
                val workflowSteps = workflow?.segments?.sumOf { it.steps.size } ?: 0
                val workflowChanged = (oldWorkflow != null) != (workflow != null) ||
                    oldWorkflowSteps != workflowSteps || oldWorkflow?.running != workflow?.running
                if (!sameConversation || workflowChanged || previousProjection.turns.size != chatState.turns.size ||
                    previousProjection.historyReady != chatState.historyReady || oldTail?.listKey != tail?.listKey ||
                    oldTail?.status != tail?.status || oldTail?.isStreaming != tail?.isStreaming ||
                    oldTail?.content?.size != tail?.content?.size || previousProjection.submissionPreview != chatState.submissionPreview) {
                    app.daiyu.android.diagnostics.ChatGeometryTrace.record("chat_projection_transition",
                        "same_conversation" to sameConversation, "rows_changed" to rowsChanged, "remap" to remapTurns,
                        "history_ready" to chatState.historyReady, "display_window" to (displayWindow != null),
                        "receipts_ready" to receiptsReady,
                        "delivery_turns" to chatState.turns.count { it is ChatTurnUi.Assistant && hasDeliveries(it) },
                        "source_count" to (displayWindow?.rows?.size ?: shown.size), "old_turn_count" to previousProjection.turns.size,
                        "turn_count" to chatState.turns.size, "old_tail_status" to oldTail?.status?.name,
                        "tail_status" to tail?.status?.name, "same_tail" to (oldTail?.listKey == tail?.listKey),
                        "old_tail_content_count" to oldTail?.content?.size, "tail_content_count" to tail?.content?.size,
                        "old_tail_workflow" to (oldWorkflow != null), "tail_workflow" to (workflow != null),
                        "old_tail_workflow_steps" to oldWorkflowSteps, "tail_workflow_steps" to workflowSteps,
                        "old_tail_workflow_running" to oldWorkflow?.running, "tail_workflow_running" to workflow?.running,
                        "tail_streaming" to tail?.isStreaming, "preview" to (submissionPreview != null))
                }
            }
            regeneration?.takeIf { preview -> preview.assistantId?.let { id -> chatState.turns.any { it.id == id } } == true }
                ?.let(controller::acknowledgeRegenerationPreview)
            acceptedTextPreview?.takeIf { preview ->
                preview.first == selected?.id && (preview.second.settledUserId ?: preview.second.settledAssistantId)
                    ?.let { id -> chatState.turns.any { it.id == id } } == true
            }?.let { acceptedTextPreview = null }
        }
        if (deletion != null) {
            deletion.publishNs += System.nanoTime() - publishStart
            deletion.publishes++
        }
    } }

    // Keep the ordinary three-argument host entry point. Only synchronous callers that
    // already checked anchors supply a publication; other events always start fresh.
    private fun publishChat(rowsChanged: Boolean, scrollRequest: ChatScrollRequest? = chatState.scrollRequest,
        timelineReadFailed: Boolean = false) {
        publishChat(rowsChanged, scrollRequest, timelineReadFailed, TimelinePublication())
    }

    private fun requestScroll(id: String? = null, follow: Boolean = true, segmentIndex: Int? = null) {
        chatState = chatState.copy(scrollRequest = ChatScrollRequest(++scrollSerial, id, follow, segmentIndex))
    }
    private fun jumpToBottom() = requestScroll()
    private fun jumpToHistoryStart() {
        val first = chatState.indexedHistory?.index?.rows?.firstOrNull()
        if (first != null) chatState = chatState.copy(scrollRequest = ChatScrollRequest(++scrollSerial,
            followBottom = false, listKey = first.key))
        else chatState.turns.firstOrNull()?.let { requestScroll(it.id, false, it.segmentIndex) }
    }
    internal fun jumpToMessage(id: MessageId) {
        val indexed = chatState.indexedHistory?.index?.rows?.any { it.role == Message.USER_ROLE && it.id == id.value } == true
        check(indexed || shown.any { it.second.id == id && it.second.role == Message.USER_ROLE })
        requestScroll(id.value, false)
    }
    private fun chooseUserMessage() {
        val tail = currentShownWindow().messages.filter { it.role == Message.USER_ROLE }
        val snippets = tail.associate { row -> row.id.value to row.blocks.filterIsInstance<MessageBlock.Text>()
            .joinToString(" ") { it.text }.take(100) }
        val ids = (chatState.indexedHistory?.index?.rows.orEmpty().filter { it.role == Message.USER_ROLE }.map { it.id } +
            tail.map { it.id.value }).distinct()
        if (ids.isEmpty()) return
        prompt = ChoicePrompt("定位用户消息", ids.mapIndexed { index, id -> snippets[id] ?: "用户消息 ${index + 1}" },
            { index -> guard { jumpToMessage(MessageId(ids[index])) } })
    }
    // A retained menu must resolve against this exact visit and its published rows.
    private fun resolveArchivedTurn(key: String, accept: (ChatTurnUi) -> Unit) {
        val history = chatState.indexedHistory ?: return
        val editor = editorGeneration
        val visit = messageActionVisit
        val revision = controller.dataRevision
        val timeline = controller.timelineVersion(history.index.conversation)
        fun valid() = activityUsable() && voiceForeground && retainedPage == "chat" && !sidebarVisible &&
            selected?.id == history.index.conversation && editor == editorGeneration && visit === messageActionVisit &&
            chatState.indexedHistory === history && controller.ready && !controller.dataBusy &&
            revision == controller.dataRevision && timeline == controller.timelineVersion(history.index.conversation)
        if (!valid()) return
        val turn = history.findTurn(key)
        if (turn != null && valid()) accept(turn)
    }

    private fun copyMessage(id: String) {
        submissionTurns(chatState.turns, chatState.submissionPreview).filterIsInstance<ChatTurnUi.User>()
            .firstOrNull { it.pending && it.listKey == id }?.let { preview ->
                (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("代鱼消息", preview.text))
                return
            }
        val turns = chatState.turns
        val turn = turns.firstOrNull { it.matchesKey(id) }
        if (turn == null) {
            resolveArchivedTurn(id) { archived ->
                val text = when (archived) {
                    is ChatTurnUi.User -> archived.text
                    is ChatTurnUi.Assistant -> archived.finalText
                }
                if (text.isNotEmpty()) (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager)
                    .setPrimaryClip(ClipData.newPlainText("代鱼消息", text))
            }
            return
        }
        // An in-flight append is not part of the displayed window yet. Overlay
        // only the matching physical owner for copy, without flushing the page,
        // adopting a cursor projection, or consuming the pending refresh.
        val liveRows = if (streamPending() && turn is ChatTurnUi.Assistant && turn === turns.lastOrNull())
            overlayLiveRows(shown, controller.activeFor(selected?.id)) else null
        val sources = if (liveRows == null) ChatTurnMapper.sourceMessages(turn, shown.map { it.second })
            else ChatTurnMapper.sourceMessages(turn, liveRows.map { it.second })
        val first = sources.firstOrNull() ?: return
        val text = copyableImageHostText(first.copy(blocks = sources.flatMap { it.blocks })) ?: return
        (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("代鱼消息", text))
    }

    private fun cycleChatGptSpeed(expected: ChatGptSpeedSelection?, conversationId: String?) {
        if (expected == null || expected !== confirmedGptSpeed || expected.mode == null ||
            !activityUsable() || retainedPage != "chat" || sidebarVisible || selected?.id?.value != conversationId ||
            !chatState.composer.enabled || !chatState.composer.gptSpeedEnabled || gptSpeedSaveOwner != null) return
        val next = try { expected.next() } catch (failure: IllegalStateException) {
            toast(failure.message ?: "当前模型不支持此速度"); return
        }
        val owner = ModelSettingsSaveOwner()
        gptSpeedSaveOwner = owner
        publishChat(rowsChanged = false)
        val value = expected.editing.settings.copy(requestOptions = expected.editing.settings.requestOptions.copy(speedMode = next))
        try { controller.saveConversationGptSpeed(conversationId?.let(::ConversationId), expected.editor, expected.editing, value, owner) { success ->
            if (gptSpeedSaveOwner !== owner) return@saveConversationGptSpeed
            gptSpeedSaveOwner = null
            if (!activityUsable() || retainedPage != "chat" || selected?.id?.value != conversationId ||
                confirmedGptSpeed?.editor != expected.editor || confirmedGptSpeed?.editing?.settings?.model != value.model) return@saveConversationGptSpeed
            if (success) {
                val saved = expected.copy(editing = expected.editing.copy(settings = value))
                val configurationChanged = confirmedGptSpeed?.hasSameConfiguration(saved) != true
                confirmedGptSpeed = saved
                if (configurationChanged) contextModelRevision++
                toast(chatGptSpeedToast(next))
            } else toast("速度切换未保存，请重新尝试")
            publishChat(rowsChanged = false)
            reloadConfirmedModelLabel(retainBalanceForProvider = expected.editor.slotId)
        } } catch (_: Exception) {
            owner.revoke()
            if (gptSpeedSaveOwner === owner) gptSpeedSaveOwner = null
            toast("速度切换未受理，请稍后重试")
            publishChat(rowsChanged = false)
        }
    }

    private fun refreshConfirmedModelLabel() = reloadConfirmedModelLabel(retainBalanceForProvider = null)

    private fun reloadConfirmedModelLabel(retainBalanceForProvider: String?) {
        val diagnosticToken = app.daiyu.android.diagnostics.captureBackPerformanceToken()
        val request = Any()
        val conversation = selected?.id
        val generation = editorGeneration
        modelLabelRead = request
        val balanceProvider = retainBalanceForProvider ?: confirmedGptSpeed?.editor?.slotId
        if (balanceProvider == null || controller.providerBalances.cached(balanceProvider) !== balanceRuntime) {
            balanceRuntime = null
            stComposerAccount = null
        }
        // Publish the read-back in a later main-loop turn, even if the IO read completes immediately.
        lifecycleScope.launch(Dispatchers.Main) {
            val loaded = withContext(Dispatchers.IO) {
                runCatching {
                    val (editor, editing) = controller.conversationModelEditing(conversation)
                    val runtime = controller.providerBalances.get(editor.slotId)
                    // Local cache only. Publish with the same conversation/editor fence as the model label.
                    val st = if (editing.credentialUnavailable) null else try {
                        app.daiyu.android.stapi.StPickerAccounts.observe(editing.settings)?.let {
                            StComposerAccount(editor.slotId, it)
                        }
                    } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                    catch (_: Exception) { null }
                    Triple(editor, editing, ComposerBalances(runtime, st))
                }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
            }
            if (activityUsable() && modelLabelRead === request && selected?.id == conversation && editorGeneration == generation) {
                app.daiyu.android.diagnostics.synchronousTrace("daiyu.chat.model-refresh-commit", diagnosticToken) {
                    val saved = loaded.getOrNull()
                    val next = saved?.let { ChatGptSpeedSelection(it.first, it.second) }
                    val previous = confirmedGptSpeed
                    val label = next?.displayLabel ?: "模型"
                    val reasoningModel = saved?.second?.settings?.let {
                        runCatching { app.daiyu.android.model.ReasoningRequestPolicy.requestModel(it.model, it.requestOptions) }.getOrNull()
                    }.orEmpty()
                    val configurationChanged = if (previous == null) next != null else !previous.hasSameConfiguration(next)
                    val presentationChanged = confirmedModelLabel != label || confirmedReasoningModel != reasoningModel || previous != next
                    balanceRuntime = saved?.third?.runtime
                    stComposerAccount = saved?.third?.st
                    confirmedModelLabel = label
                    confirmedReasoningModel = reasoningModel
                    if (previous != next) confirmedGptSpeed = next
                    if (configurationChanged) contextModelRevision++
                    if (presentationChanged) {
                        app.daiyu.android.diagnostics.synchronousTrace("daiyu.chat.model-refresh-publish", diagnosticToken) {
                            publishChat(rowsChanged = false)
                        }
                    }
                }
            }
        }
    }

    private fun refreshAutomaticCompression() {
        if (automaticCompressionPending) return
        automaticCompressionPending = true
        val revision = automaticCompressionRevision
        lifecycleScope.launch {
            val value = withContext(Dispatchers.IO) {
                runCatching { app.daiyu.android.context.ProductionCompressionSettingsStore(applicationContext).snapshot().automatic }
                    .getOrNull()
            }
            automaticCompressionPending = false
            if (automaticCompressionRevision == revision && retainedPage != "compression-settings") {
                automaticCompression = value
            } else if (retainedPage == "chat") refreshAutomaticCompression()
        }
    }

    private fun loadManualCompression() {
        if (manualCompressionLoading) return
        manualCompressionLoading = true
        lifecycleScope.launch {
            manualCompressionWrite?.join()
            manualCompressionSeed = withContext(Dispatchers.IO) {
                runCatching { CompressionDialogSeed.from(ManualCompressionSettingsStore(applicationContext).snapshot()) }.getOrNull()
            }
            manualCompressionLoading = false
        }
    }

    private fun rememberManualCompression(seed: CompressionDialogSeed) {
        if (manualCompressionSeed == seed) return
        val previous = manualCompressionWrite
        manualCompressionSeed = seed
        manualCompressionWrite = lifecycleScope.launch {
            previous?.join()
            val saved = withContext(Dispatchers.IO) {
                runCatching { ManualCompressionSettingsStore(applicationContext).save(seed.settings()) }.isSuccess
            }
            if (!saved && manualCompressionSeed === seed && activityUsable())
                toast("手动压缩偏好未保存，重启后可能需要重新选择")
        }
    }

    private fun toggleAutomaticCompression() {
        val expected = automaticCompression ?: return toast("自动压缩配置不可用；请先核对摘要配置")
        if (automaticCompressionPending) return
        automaticCompressionPending = true
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) { runCatching {
                val store = app.daiyu.android.context.ProductionCompressionSettingsStore(applicationContext)
                store.changeAutomatic(expected).automatic
            } }
            automaticCompressionPending = false
            automaticCompression = result.getOrNull()
            if (result.isFailure && activityUsable()) toast("自动压缩设置未确认，请检查摘要配置")
        }
    }

    private fun openChatModels(forVoiceCall: Boolean = false) {
        requireActivityUsable()
        app.daiyu.android.diagnostics.WindowFramePerformance.forContext(this)?.requestPopup(
            app.daiyu.android.diagnostics.PopupPerformanceCapture.Type.MODEL_PICKER)
        dismissChatModels()
        voiceCallModelPicker = forVoiceCall
        chatModelConversation = if (forVoiceCall) voiceCallConversation?.id else selected?.id
        if (BuildConfig.APPLICATION_ID != "app.daiyu.android.synthetic" || replayPickerProbe == null)
            controller.providerBalances.requestRefresh(lifecycleScope)
        val owner = Any(); chatModelOwner = owner
        reloadChatModels(owner)
    }
    private fun dismissChatModels() {
        val resume = voiceCallModelResume
        val resumeReady = voiceCallModelSelectionReady
        voiceCallModelResume = null
        voiceCallModelSelectionReady = false
        if (voiceCallModelPicker) {
            voiceCallModelPicker = false
            if (universalVoiceDelegate.isInitialized()) universalVoice.setModelPicker(false)
        }
        chatModelCancelled.set(true)
        chatModelProviderEditor = null; chatModelPicker = null; chatModelSettings = null; chatModelSession = null; chatModelOwner = null
        chatModelConversation = null
        chatModelSelectionFailed = false; chatModelProviderChoices = emptyMap()
        if (resume != null) {
            if (resumeReady) resume()
            else { clearVoiceCallConversation(); refreshVoiceCallService() }
        }
    }
    private fun reloadChatModels(owner: Any, retainPresentation: Boolean = false) {
        if (!activityUsable() || retainedPage != "chat" || chatModelOwner !== owner) return
        chatModelCancelled.set(true)
        val conversation = chatModelConversation
        if (!chatModelVisitCurrent(conversation)) return
        val generation = editorGeneration
        val cancelled = AtomicBoolean(false); chatModelCancelled = cancelled
        if (!retainPresentation) {
            chatModelProviderEditor = null; chatModelSession = null; chatModelSettings = null
            chatModelProviderChoices = emptyMap()
        }
        chatModelSelectionFailed = false
        val selectionPending = retainPresentation && chatModelPicker?.switching == true
        chatModelPicker = chatModelPicker?.takeIf { retainPresentation }?.copy(
            loading = !selectionPending, enabled = false, switching = selectionPending)
            ?: ChatModelPickerState("", emptyList(), loading = true, enabled = false)
        lifecycleScope.launch {
            val loaded = withContext(Dispatchers.IO) { runCatching {
                val registry = controller.providers.snapshot()
                val binding = controller.database.modelBinding(conversation)
                val choices = registry.providers.filter { it.enabled }.mapNotNull { provider ->
                    val editor = ProviderEditorSlot(provider.slotId, registry.revision)
                    runCatching { controller.providers.withEditor(editor) { store ->
                        val endpoint = store.nonSecretConfiguration()["endpoint"] as? String ?: ""
                        if (app.daiyu.android.voice.providers.DoubaoSpeech.isOpenspeech(endpoint)) null
                        else ChatModelProviderChoice(editor, store.load(),
                            store.localModelCatalogSnapshot())
                    } }.getOrNull()?.let { provider.slotId to it }
                }.toMap()
                check(controller.providers.snapshot().revision == registry.revision) { "提供商列表已变化" }
                val groups = registry.providers.filter { it.enabled && it.slotId in choices }.map { provider ->
                    ChatModelProviderUi(provider.slotId, provider.name,
                        choices[provider.slotId]?.catalog?.models.orEmpty().map { ModelCatalogEntryUi(it.id, it.displayName) },
                        stAccount = app.daiyu.android.stapi.StPickerAccounts.observe(choices[provider.slotId]?.settings),
                        balance = controller.providerBalances.get(provider.slotId).state.value)
                }
                ChatModelCatalogLoad(binding?.providerSlotId?.let { id -> choices[id]?.editor }, choices, groups)
            } }
            if (!activityUsable() || retainedPage != "chat" || chatModelOwner !== owner ||
                cancelled.get() || chatModelCancelled !== cancelled || !chatModelVisitCurrent(conversation) || editorGeneration != generation) return@launch
            val result = loaded.getOrNull()
            chatModelProviderChoices = result?.choices.orEmpty()
            chatModelProviderEditor = result?.activeEditor
            val active = result?.let { loaded -> loaded.activeEditor?.let { loaded.choices[it.slotId] } }
            val binding = controller.database.modelBinding(conversation)
            val record = active?.catalog?.models?.singleOrNull { it.settings.localIdentity == binding?.localModelIdentity }
            val saved = if (record != null && active.settings != null) record.settings.applyTo(active.settings, record.id) else null
            chatModelSettings = saved
            val session = result?.let {
                LocalCatalogChatModelPickerSession(active?.catalog, saved?.model.orEmpty(),
                    providerId = it.activeEditor?.slotId.orEmpty(), providers = it.groups,
                    providerCatalogs = it.choices.mapNotNull { (id, choice) -> choice.catalog?.let { catalog -> id to catalog } }.toMap())
            }
            chatModelSession = session
            val message = when {
                loaded.isFailure -> "本地模型目录读取失败，请关闭后重新打开或到模型设置核对"
                result?.activeEditor != null && saved == null -> "当前提供商凭据或配置不可用，请到模型设置修复"
                result?.choices.isNullOrEmpty() -> "尚无可用提供商，请到模型设置保存或启用"
                else -> null
            }
            chatModelPicker = (session?.state ?: ChatModelPickerState("", emptyList()))
                .copy(loading = false, enabled = result != null && result.choices.isNotEmpty() && !controller.dataBusy && controller.ready,
                    message = message)
        }
    }
    private fun selectChatModel(
        ticket: app.daiyu.android.model.catalog.CatalogModelSelection<app.daiyu.android.model.catalog.CatalogModelParameters>,
        owner: Any?,
        session: LocalCatalogChatModelPickerSession,
        providerId: String = session.state.providerId,
    ) {
        if (owner == null || chatModelOwner !== owner || chatModelSession !== session) return
        val picker = chatModelPicker ?: return
        if (picker.switching) return
        val conversation = chatModelConversation
        if (!chatModelVisitCurrent(conversation) || (voiceCallModelPicker &&
                voiceCallPresentation.state?.presentation == DoubaoCallPresentation.CLOSING)) { dismissChatModels(); return }
        if (voiceCallModelPicker && voiceCallHasDialogue) { voiceConfigurationToast("仅对话前可更改"); return }
        if (voiceCallModelPicker && controller.taskConfigurationBusy(conversation)) {
            lifecycleScope.launch {
                val until = SystemClock.elapsedRealtime() + 10_000
                while (chatModelOwner === owner && chatModelSession === session && voiceCallModelPicker &&
                    controller.taskConfigurationBusy(conversation) && SystemClock.elapsedRealtime() < until) delay(50)
                if (chatModelOwner === owner && chatModelSession === session && voiceCallModelPicker &&
                    !controller.taskConfigurationBusy(conversation)) selectChatModel(ticket, owner, session, providerId)
                else if (chatModelOwner === owner) voiceConfigurationToast("上一轮仍在收尾，请稍后选择模型")
            }
            return
        }
        if (!allowTaskConfigurationChange(conversation)) return
        val saved = chatModelSettings
        val target = chatModelProviderChoices[providerId] ?: return
        val cancelled = chatModelCancelled
        val lease = ordinaryDialogLease ?: return
        try {
            requireActivityUsable()
            check(!chatModelSelectionFailed && picker.enabled && !picker.loading && retainedPage == "chat" && controller.ready &&
                !controller.taskConfigurationBusy(conversation) && !controller.dataBusy)
            chatModelPicker = picker.copy(switching = true)
            controller.selectActiveProviderCatalogModel(chatModelProviderEditor, saved, target.editor, target.settings, ticket,
                cancelled = { cancelled.get() || !lease.isActive }, conversation = conversation, completed = { success ->
                if (activityUsable()) {
                    if (success) {
                        controller.revokeImageProvider()
                        if (!voiceCallModelPicker) refreshConfirmedModelLabel()
                    }
                    if (dialogActionsCurrent(lease) && chatModelOwner === owner && chatModelSession === session && retainedPage == "chat") {
                        if (success) {
                            if (voiceCallModelPicker) {
                                voiceThinkingVisit = null
                                voiceThinkingPicker = null
                                voiceCallModelName = ticket.record.id
                                voiceCallModelSelectionReady = true
                                voiceCallPresentation.setModelName(voiceCallModelName)
                            }
                            reloadChatModels(owner, retainPresentation = true); refresh()
                        }
                        else {
                            chatModelSelectionFailed = true
                            chatModelPicker = chatModelPicker?.copy(enabled = false, switching = false,
                                message = "切换未保存，请关闭后重新打开选择模型")
                        }
                    }
                }
            })
        } catch (_: Exception) {
            if (chatModelOwner === owner && chatModelSession === session) {
                chatModelSelectionFailed = true
                chatModelPicker = picker.copy(enabled = false, switching = false, message = "切换未保存，请关闭后重新打开选择模型")
            }
        }
    }

    private fun gatewayCurrent(owner: ModelSettingsSaveOwner) = activityUsable() &&
        retainedPage == "session-gateway" && gatewayOwner === owner && !gatewayReloadPending

    private fun openSessionGateway() {
        requireActivityUsable()
        check(controller.ready && controller.active == null && !controller.dataBusy)
        retainedPage = "session-gateway"
        loadSessionGateway(restore = false)
    }

    private fun loadSessionGateway(restore: Boolean) {
        val oldEditor = gatewayProviderEditor
        val oldEditing = gatewayEditing
        val oldDraft = gatewayDraft
        gatewayOwner?.revoke()
        val owner = ModelSettingsSaveOwner()
        gatewayOwner = owner
        gatewayReloadPending = true; gatewayReplacementAuthorized = false; gatewayError = null
        if (!restore) { gatewayEditing = null; gatewayProviderEditor = null; gatewayDraft = null }
        lifecycleScope.launch {
            val loaded = withContext(Dispatchers.IO) { runCatching {
                val editor = controller.providers.activeEditor()
                editor to controller.providers.editing(editor)
            } }
            if (!activityUsable() || !voiceForeground || retainedPage != "session-gateway" || gatewayOwner !== owner) return@launch
            loaded.fold(onSuccess = { (editor, editing) ->
                val sameConfiguration = restore && oldEditor == editor && oldEditing == editing && oldDraft != null
                gatewayProviderEditor = editor
                gatewayEditing = editing
                gatewayDraft = if (sameConfiguration) oldDraft else editing.settings.requestOptions.sessionGateway
                gatewayReloadPending = false
                if (restore && !sameConfiguration) gatewayError = "提供商配置已变化，已重新读取会话网关设置"
                if (editing.credentialUnavailable && !editing.requestOptionsUnavailable ||
                    editing.settings.protocol == app.daiyu.android.model.ProviderProtocol.UNKNOWN) {
                    gatewayError = "凭据或协议不可用；请先到模型设置修复，未更改网关策略"
                }
            }, onFailure = {
                gatewayEditing = null; gatewayProviderEditor = null; gatewayReloadPending = false
                gatewayError = "无法读取设置，请返回后重试"
            })
        }
    }

    private fun saveSessionGateway(owner: ModelSettingsSaveOwner,
        value: app.daiyu.android.model.sessiongateway.SessionGatewayRule) {
        try {
            check(gatewayCurrent(owner) && gatewayDraft === value)
            check(controller.ready && controller.active == null && !controller.dataBusy)
            val editing = checkNotNull(gatewayEditing)
            // This page cannot authorize a protocol/key rebind. The model editor owns that flow.
            require(editing.settings.protocol != app.daiyu.android.model.ProviderProtocol.UNKNOWN)
            require(!editing.credentialUnavailable || editing.requestOptionsUnavailable)
            require(editing.settings.oauth != null || editing.settings.apiKey.isNotBlank())
            require(!editing.requestOptionsUnavailable || gatewayReplacementAuthorized)
            value.validate() // Unknown retention/keySource may be saved, but never executed.
            val next = editing.settings.copy(requestOptions = editing.settings.requestOptions.copy(sessionGateway = value))
            controller.saveProviderSettings(checkNotNull(gatewayProviderEditor), next, editing, false, gatewayReplacementAuthorized, owner) { success ->
                if (success && activityUsable()) controller.revokeImageProvider()
                if (gatewayCurrent(owner)) {
                    if (success) retainedPage = "settings"
                    else gatewayError = "设置未保存；配置或页面可能已变化，请返回后重试"
                }
            }
        } catch (_: Exception) {
            if (gatewayCurrent(owner)) gatewayError = "设置未保存；请检查策略或先到模型设置修复凭据/协议"
        }
    }

    private fun modelSettings() {
        requireActivityUsable()
        providersReturnPage = if (retainedPage == "settings") "settings" else "chat"
        retainedPage = "providers"
    }
    private fun closeProvidersPage() {
        if (!activityUsable() || retainedPage != "providers") return
        if (providersReturnPage == "settings") retainedPage = "settings" else returnToChat()
    }
    private fun changeModelDraft(value: ModelSettingsDraftUi) {
        if (activityUsable() && retainedPage == "models" && !controller.dataBusy) modelDraft = value
    }
    private fun ModelSettingsDraftUi.toSettings(base: ModelSettings) = base.copy(endpoint = endpoint.trim(), model = model.trim(),
        apiKey = apiKey, protocol = protocol, responsesPath = responsesPath.trim(), batteryEnabled = batteryEnabled,
        deviceStatusEnabled = deviceStatusEnabled, requestOptions = base.requestOptions.copy(
            customBody = providerRequestDraft().customBody, speedMode = speedMode, codex = codex,
            promptCacheRetention = promptCacheRetention))
    private fun saveModelSettings(value: ModelSettingsDraftUi) {
        try {
            requireActivityUsable(); check(retainedPage == "models" && modelDraft === value)
            check(controller.active == null && !controller.dataBusy)
            val editing = checkNotNull(editingSettings)
            require(value.savedProtocol == editing.settings.protocol)
            require(!editing.requestOptionsUnavailable || value.requestOptionsReplacementAuthorized)
            val owner = checkNotNull(modelEditingOwner)
            val saveOwner = modelSaveOwner ?: ModelSettingsSaveOwner().also { modelSaveOwner = it }
            controller.saveModelSettings(value.toSettings(editing.settings), value.protocol != editing.settings.protocol,
                value.requestOptionsReplacementAuthorized, editing, saveOwner) { success ->
                if (activityUsable()) {
                    if (success) controller.revokeImageProvider()
                    if (retainedPage == "models" && modelEditingOwner === owner && editingSettings === editing) {
                        if (success) returnToChat() else modelError = "设置未保存"
                    }
                }
            }
        } catch (_: Exception) { modelError = "设置未保存" }
    }
    private fun requestModelConnectionTest(owner: Any, value: ModelSettingsDraftUi, cancelled: () -> Boolean,
        deliver: (app.daiyu.android.model.catalog.ModelConnectionResult) -> Unit): Boolean {
        if (!activityUsable() || retainedPage != "models" || modelEditingOwner !== owner ||
            modelDraft != value || cancelled()) return false
        val editing = editingSettings ?: return false
        return controller.testModelConnection(value.toSettings(editing.settings), cancelled) { result ->
            if (activityUsable() && retainedPage == "models" && modelEditingOwner === owner &&
                editingSettings === editing && modelDraft == value && !cancelled()) deliver(result)
        }
    }

    private fun requestSettingsCatalog(
        value: ModelSettingsDraftUi,
        cancelled: () -> Boolean,
        deliver: (List<app.daiyu.android.model.catalog.RemoteModel>?) -> Unit,
    ): Boolean {
        if (!activityUsable() || retainedPage != "models" || modelDraft != value ||
            controller.dataBusy || cancelled()) return false
        val editing = editingSettings ?: return false
        return try {
            controller.fetchModelCatalog(value.toSettings(editing.settings), cancelled) { models ->
                if (activityUsable() && retainedPage == "models" && editingSettings === editing &&
                    modelDraft == value && !cancelled()) deliver(models)
            }
        } catch (_: Exception) { false }
    }

    private fun checkBackupAvailable() {
        requireActivityUsable()
        check(controller.ready && controller.active == null && !controller.dataBusy && controller.problem?.startsWith("会话恢复失败") != true) {
            "会话未就绪、恢复失败或有任务正在进行"
        }
    }
    private fun backupGuard(action: () -> Unit) {
        try { checkBackupAvailable(); action() }
        catch (failure: Exception) { toast(if (failure is IllegalStateException || failure is IllegalArgumentException)
            failure.message ?: "备份操作失败" else "备份操作失败，请重新选择文件") }
    }
    private fun openedBackupUri(open: Intent): Uri {
        val uri = open.data
        require(uri != null && uri.scheme == "content" && !uri.authority.isNullOrBlank() &&
            uri.toString().length <= 8192 && open.type in setOf("application/json", "application/zip")) { "请选择content类型的JSON或ZIP备份文件（URI不超过8192字符）" }
        require(open.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0) { "备份文件未授予读取权限；请重新选择文件" }
        return uri
    }
    private fun showOpenedBackup(uri: Uri) {
        if (lastOpenedBackupUri == uri.toString() && prompt?.backup == true) return
        lastOpenedBackupUri = uri.toString(); retainedPage = "backup"
        confirmBackupImportAuto(uri)
    }
    private fun cancelDeferredOpenedBackup() {
        val deferred = deferredOpenedBackup ?: return
        deferredOpenedBackup = null
        if (prompt === deferred.waitingPrompt) prompt = null
    }
    private fun offerDeferredOpenedBackup() {
        val deferred = deferredOpenedBackup ?: return
        if (controller.problem != null || controller.active != null || controller.dataBusy ||
            retainedPage != "backup" || prompt !== deferred.waitingPrompt) {
            cancelDeferredOpenedBackup(); return
        }
        if (!controller.ready) return
        cancelDeferredOpenedBackup()
        // Reuse the existing choice + second confirmation. No resolver/service call here.
        backupGuard { showOpenedBackup(deferred.uri) }
    }
    private fun offerOpenedBackup(open: Intent?) {
        if (open?.action != Intent.ACTION_VIEW) return
        if (!controller.ready && controller.problem == null && controller.active == null && !controller.dataBusy) {
            try {
                requireActivityUsable()
                val uri = openedBackupUri(open)
                cancelDeferredOpenedBackup()
                retainedPage = "backup"
                val waiting = ConfirmPrompt("等待会话恢复", "恢复完成后确认导入，尚未读取文件。", "取消打开",
                    action = { cancelDeferredOpenedBackup() }, backup = true)
                deferredOpenedBackup = DeferredOpenedBackup(uri, waiting)
                prompt = waiting
            } catch (failure: Exception) { toast(failure.message ?: "文件打开失败；请重新选择") }
            return
        }
        backupGuard { showOpenedBackup(openedBackupUri(open)) }
    }
    private fun backupMenu() {
        if (controller.activeRunOwners().isNotEmpty()) {
            toast("会话运行中，暂时无法备份数据")
            return
        }
        checkBackupAvailable()
        lastOpenedBackupUri = null
        retainedPage = "backup"
    }
    @Suppress("DEPRECATION") private fun pickConversationExports(ids: List<String>) {
        checkBackupAvailable()
        check(!controller.hasLiveChildTasks()) { "子任务运行中，暂不能导出" }
        check(pendingBackupRequest == null) { "请先完成或取消文件选择" }
        val targets = ids.toList()
        targets.forEach { retainedConversation(it) }
        conversationExport.begin(targets); pendingBackupRequest = 105; exportPickerPending = true
        try {
            startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE); type = "application/zip"
                putExtra(Intent.EXTRA_TITLE, if (targets.size == 1) "daiyu-conversation.zip" else "daiyu-conversations.zip")
            }, 105)
        } catch (failure: Exception) {
            pendingBackupRequest = null; exportPickerPending = false; conversationExport.take(); throw failure
        }
    }
    @Suppress("DEPRECATION") private fun pickBackupAuto() {
        checkBackupAvailable(); check(pendingBackupRequest == null)
        cancelRestorePreview(); backupImportVisit = Any(); pendingBackupRequest = 107
        backupImportPickerHopPending = true
        try {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE); type = "*/*"
                putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/json", "application/zip", "application/octet-stream", "text/plain"))
            }, 107)
        } catch (failure: Exception) { pendingBackupRequest = null; backupImportVisit = null; backupImportPickerHopPending = false; throw failure }
    }
    private fun confirmBackupImportAuto(uri: Uri, visit: Any = Any()) {
        checkBackupAvailable(); cancelRestorePreview()
        backupImportVisit = visit
        prompt = ConfirmPrompt("导入备份",
            "将识别所选文件。代鱼备份会添加聊天记录，不覆盖现有记录；" +
                "Linux 环境将恢复到独立目录，运行前需单独授权。恢复 chroot 需要 Root。" +
                "若包含可恢复的模型配置，将另行确认。" +
                "仅支持当前应用的备份格式，不支持的格式不会导入。",
            "导入", action = {
            backupGuard {
                check(backupImportVisit === visit && retainedPage == "backup" &&
                    lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED))
                controller.importUserBackupAuto(uri) { outcome ->
                    if (backupImportVisit !== visit || !activityUsable() || retainedPage != "backup") return@importUserBackupAuto
                    if (outcome == null) { backupImportVisit = null; return@importUserBackupAuto }
                    pendingBackupImportResult = BackupImportResult(visit, uri, outcome)
                    presentBackupImportResult()
            settleChatReference()
                }
            }
        }, backup = true)
    }
    private fun presentBackupImportResult() {
        val result = pendingBackupImportResult ?: return
        if (!lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) return
        pendingBackupImportResult = null
        if (backupImportVisit !== result.visit || !activityUsable() || retainedPage != "backup") return
        backupImportVisit = null
        backupGuard {
                val candidate = result.outcome.linux
                if (candidate == null) offerImportedConfiguration(result.outcome.hasConfiguration)
                else {
                    val installation = candidate.installation
                    val owner = backupExportPageOwner
                    prompt = ConfirmPrompt("批准恢复的 Linux 环境？",
                        "发行版：${installation.distribution}\n运行方式：${installation.executionMode.wire}\n" +
                            "恢复目录：${installation.rootfs.path}\n" +
                            "只使用本机安装包内的运行组件，不恢复外部共享目录授权。批准后，下次启动可选择此环境；不会切换或运行当前环境。",
                        "批准", action = {
                            if (backupExportPageCurrent(owner)) backupGuard {
                                controller.approveRestoredLinux(candidate) { success ->
                                    if (success && backupExportPageCurrent(owner))
                                        backupGuard { offerImportedConfiguration(result.outcome.hasConfiguration) }
                                }
                            }
                        }, backup = true)
                }
        }
    }
    private fun offerImportedConfiguration(hasConfiguration: Boolean) {
        if (hasConfiguration) {
            previewConfigurationRestore()
            if (configurationRestorePreview?.plan?.isNoOp == false) confirmConfigurationRestore()
        }
    }
    @Suppress("DEPRECATION") private fun pickBackup(exporting: Boolean, complete: Boolean, includeLinux: Boolean = false) {
        checkBackupAvailable(); check(pendingBackupRequest == null) { "请先完成或取消文件选择" }
        val owner = if (exporting) backupExportPageOwner.also {
            check(backupExportPageCurrent(it) && generationResumed()) { "备份页面已变化；请重新选择导出" }
        } else null
        val code = if (complete) { if (exporting) 103 else 104 } else { if (exporting) 101 else 102 }
        require(!includeLinux || exporting && complete)
        pendingBackupRequest = code
        pendingBackupIncludeLinux = includeLinux
        pendingBackupExportOwner = owner
        backupExportPickerHopPending = exporting
        try {
            startActivityForResult(Intent(if (exporting) Intent.ACTION_CREATE_DOCUMENT else Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE); type = if (exporting && complete) "application/zip" else "application/json"
                if (exporting) putExtra(Intent.EXTRA_TITLE, if (includeLinux) "daiyu-linux-backup.zip"
                    else if (complete) "daiyu-complete.zip" else "daiyu-text.json")
            }, code)
        } catch (failure: Exception) {
            pendingBackupRequest = null; pendingBackupExportOwner = null; pendingBackupIncludeLinux = false; backupExportPickerHopPending = false
            throw failure
        }
    }
    @Suppress("DEPRECATION") override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val browserSelection = pendingBrowserDownload
        if (browserSelection?.requestCode == requestCode && pendingBackupRequest == requestCode) {
            // Consume once, even on cancellation/invalid URI. Distinct request codes ensure a
            // late/duplicate callback cannot target a newer selection. No reference is restored.
            pendingBrowserDownload = null; pendingBackupRequest = null
            if (resultCode != RESULT_OK) return
            backupGuard {
                assertBrowserSaveOwner(browserSelection)
                val uri = data?.data
                require(uri?.scheme == "content") { "未选择保存位置" }
                // Capture the original visit, not the current UI owner or a replacement
                // token. The callback above consumed the request before any worker starts.
                val visit = browserSelection.visit
                controller.saveBrowserDownload(visit.conversation, browserSelection.reference,
                    checkNotNull(uri), assertUiOwner = {
                        check(visit.active.get()) { "会话已变化，请重新选择保存位置" }
                    })
            }
            return
        }
        val mediaSelection = pendingGenerationMediaOriginal
        if (mediaSelection?.requestCode == requestCode && pendingBackupRequest == requestCode) {
            pendingGenerationMediaOriginal = null; pendingBackupRequest = null
            mediaSelection.pickerHopPending = false
            if (resultCode != RESULT_OK) { cancelGenerationMedia(); return }
            backupGuard {
                val uri = data?.data
                require(mediaSelection.active.get() && generationMediaVisit === mediaSelection.active &&
                    activityUsable() && retainedPage == "chat" && !sidebarVisible && uri?.scheme == "content" &&
                    selected?.id?.value == mediaSelection.binding.conversationId) { "原件选择已失效" }
                controller.saveGenerationMediaOriginal(mediaSelection.binding, mediaSelection.assetKey,
                    checkNotNull(uri), mediaSelection.active)
            }
            return
        }
        val staticSelection = pendingStaticOriginal
        if (staticSelection?.requestCode == requestCode && pendingBackupRequest == requestCode) {
            // Consume before checking result/URI or starting work. Late, duplicate and cancelled
            // callbacks cannot borrow a later selection, including across Activity recreation.
            pendingStaticOriginal = null; pendingBackupRequest = null
            staticSelection.pickerHopPending = false
            if (resultCode != RESULT_OK) return
            backupGuard {
                val uri = data?.data
                require(staticSelection.active.get() && staticGenerationVisit === staticSelection.active &&
                    activityUsable() && retainedPage == "chat" && !sidebarVisible && uri?.scheme == "content" &&
                    selected?.id?.value == staticSelection.output.destination.conversationId) {
                    "静态原件选择已失效"
                }
                controller.saveStaticGenerationOriginal(staticSelection.output, checkNotNull(uri), staticSelection.active)
            }
            return
        }
        if (requestCode !in setOf(101, 102, 103, 104, 105, 106, 107) || pendingBackupRequest != requestCode) return
        val includeLinux = pendingBackupIncludeLinux.also { pendingBackupIncludeLinux = false }
        val exportOwner = if (requestCode == 101 || requestCode == 103) pendingBackupExportOwner.also {
            pendingBackupExportOwner = null; backupExportPickerHopPending = false
        } else null
        pendingBackupRequest = null
        if (requestCode == 107) backupImportPickerHopPending = false
        if (requestCode == 106) {
            // Reference is deliberately memory-only: activity/process recreation fails closed
            // and requires a fresh history selection rather than guessing a different asset.
            val history = pendingHistoricalOriginal.also { pendingHistoricalOriginal = null }
            if (resultCode != RESULT_OK) return
            backupGuard {
                val uri = data?.data
                require(history != null && uri?.scheme == "content" && selected?.id?.value == history.conversationId) {
                    "历史原件选择已失效；请重新打开原会话并选择保存"
                }
                controller.saveHistoricalGenerationOriginal(checkNotNull(history), checkNotNull(uri))
            }
            return
        }
        if (requestCode == 105) {
            exportPickerPending = false
            val originalIds = conversationExport.take()
            if (resultCode != RESULT_OK) return
            val uri = data?.data
            backupGuard {
                require(!originalIds.isNullOrEmpty() && uri?.scheme == "content") { "导出目标已失效或文件未返回；请重新选择" }
                check(!controller.hasLiveChildTasks()) { "子任务运行中，暂不能导出" }
                controller.exportConversationsBackup(checkNotNull(uri), originalIds.map(::ConversationId), portable = true)
            }
            return
        }
        if (resultCode != RESULT_OK) return
        val uri = data?.data ?: run { toast("未选择文件，请重新选择"); return }
        val complete = requestCode == 103 || requestCode == 104
        backupGuard {
            require(uri.scheme == "content") { "文件地址无效，请重新选择" }
            if (requestCode == 101 || requestCode == 103) {
                check(backupExportPageCurrent(exportOwner)) { "备份页面已变化；本次导出已失效，请重新选择" }
                controller.exportUserBackup(uri, complete, includeLinux = includeLinux, portable = complete)
            }
            else if (requestCode == 107) {
                val visit = backupImportVisit
                if (visit != null && retainedPage == "backup") confirmBackupImportAuto(uri, visit)
            }
            else confirmBackupImport(uri, complete)
        }
    }
    private fun confirmBackupImport(uri: Uri, complete: Boolean) {
        checkBackupAvailable()
        val visit = Any()
        backupImportVisit = visit
        prompt = ConfirmPrompt(if (complete) "确认导入完整中立备份" else "确认导入文本备份", "", "导入",
            action = { backupGuard {
                check(backupImportVisit === visit && retainedPage == "backup" && generationResumed())
                backupImportVisit = null
                controller.importUserBackup(uri, complete)
            } }, backup = true)
    }
    private fun cancelRestorePreview() {
        configurationRestorePreview?.let { controller.cancelConfigurationRestore(it) }
        configurationRestorePreview = null; restorePreviewText = ""
    }
    private fun previewConfigurationRestore() {
        checkBackupAvailable(); cancelRestorePreview()
        val preview = controller.previewImportedConfiguration()
        configurationRestorePreview = preview
        val plan = preview.plan
        val labels = listOf("protocol" to "协议", "endpoint" to "服务地址", "responses-path" to "Responses 路径",
            "model" to "模型", "battery" to "只读电量工具", "device-status" to "只读设备状态工具")
        fun value(values: Map<String, Any?>, name: String): String = when {
            name == "protocol" -> when (values[name]) { null, "responses" -> "Responses"; "messages" -> "Messages"; "chat_completions" -> "Chat Completions"; "gemini" -> "Gemini"; else -> "无效" }
            !values.containsKey(name) -> "（未设置）"
            values[name] == "" -> "（空）"
            values[name] is Boolean -> if (values[name] == true) "允许" else "关闭"
            else -> values[name]?.toString() ?: "（空）"
        }
        restorePreviewText = if (plan.isNoOp) "暂无配置" else labels.joinToString("\n") { (name, label) ->
            "$label：${value(plan.before, name)} → ${value(plan.after, name)}"
        } + if (plan.credentialRebindRequired) "\n密钥：重新输入" else ""
    }
    private fun confirmConfigurationRestore() {
        backupGuard {
            val preview = checkNotNull(configurationRestorePreview)
            check(!preview.plan.isNoOp)
            prompt = ConfirmPrompt("恢复模型配置", restorePreviewText, "确认恢复", action = {
                backupGuard {
                    check(configurationRestorePreview === preview)
                    try { controller.restoreImportedConfiguration(preview, authorized = true) { success ->
                        if (success && activityUsable()) controller.revokeImageProvider()
                    } }
                    finally { cancelRestorePreview() }
                }
            }, backup = true)
        }
    }
    private fun loadAppearance(): AppearanceSettings = appearanceStore.load()
    private fun saveAppearance(value: AppearanceSettings): Boolean {
        var saved = false
        guard {
            appearance = appearanceStore.save(value)
            publishChat()
            saved = true
        }
        return saved
    }

}

/** Activity-owned, main-thread-only policy. The factory never runs on enter/render/resume. */
internal interface VoiceHostPlayer : AutoCloseable {
    val state: StateFlow<SpeechPlaybackState>
    fun bindOwner(owner: String)
    fun play(owner: String, requestId: String, text: String): Boolean
    fun stop(owner: String): Boolean
    /** Must confirm release or throw; close() alone is only lifecycle best effort. */
    fun closeStrict()
}

internal class AndroidVoiceHostPlayer(private val player: AndroidSpeechPlayer) : VoiceHostPlayer {
    override val state get() = player.state
    override fun bindOwner(owner: String) = player.bindOwner(owner)
    override fun play(owner: String, requestId: String, text: String) = player.play(owner, requestId, text)
    override fun stop(owner: String) = player.stop(owner)
    override fun close() = player.close()
    override fun closeStrict() = player.closeStrict()
}

/** 每个播放器都通过音频租约管理；正式运行需与听写共用同一个 gate。
 * 默认 gate 仅供独立测试使用。
 */
internal class VoiceHost(
    private val scope: CoroutineScope,
    private val gate: AudioOwnerGate = AudioOwnerGate(),
    private val diagnostics: DiagnosticLogStore? = null,
    private val factory: () -> VoiceHostPlayer,
) : AutoCloseable {
    // UI capability is not the engine identity. Each click gets fresh audio and player tokens.
    var owner by mutableStateOf(java.util.UUID.randomUUID().toString())
        private set
    private class Request(val uiOwner: String, val messageId: String, conversation: String?) {
        val audioOwner = VoiceOwner(conversation ?: "unsaved-draft", java.util.UUID.randomUUID().toString())
        val playerOwner = java.util.UUID.randomUUID().toString()
        val requestId = java.util.UUID.randomUUID().toString()
        lateinit var lease: AudioOwnerGate.Lease
        var player: VoiceHostPlayer? = null
        var observation: Job? = null
    }
    private var conversation: String? = null
    private var foreground = false
    private var visible = true
    private var closed = false
    private var active: Request? = null
    private var requestId: String? = null
    private val mutableState = MutableStateFlow(SpeechPlaybackState(owner = owner))
    val state: StateFlow<SpeechPlaybackState> = mutableState.asStateFlow()

    fun enter(conversationId: String?) {
        if (closed) return
        stop(owner)
        conversation = conversationId
        renewOwner()
    }
    fun syncConversation(conversationId: String?) {
        if (conversation != conversationId) enter(conversationId)
    }
    fun setForeground(value: Boolean) {
        if (closed || foreground == value) return
        if (!value) stop(owner)
        foreground = value
        if (value) renewOwner()
    }
    fun setVisible(value: Boolean) {
        if (closed || visible == value) return
        if (!value) stop(owner)
        visible = value
        if (value) renewOwner()
    }
    private fun renewOwner() {
        owner = java.util.UUID.randomUUID().toString()
        requestId = null
        mutableState.value = SpeechPlaybackState(owner = owner)
    }

    fun speak(expectedOwner: String?, id: String, text: String): Boolean {
        if (closed || !foreground || !visible || owner != expectedOwner || id.isBlank()) return false
        if (text.isBlank()) {
            if (!stop(owner)) return false
            requestId = id
            mutableState.value = SpeechPlaybackState(owner, id, SpeechPhase.ERROR, SpeechError.EMPTY_TEXT)
            return false
        }
        diagnostics?.recordAsync(DiagnosticEvent.SPEECH_HOST_REQUESTED)
        val request = Request(owner, id, conversation)
        try {
            // Previous TTS OR dictation must finish strict teardown before factory/play can run.
            request.lease = gate.acquire(request.audioOwner, {
                !closed && foreground && visible && owner == expectedOwner
            }) { teardown(request, stopped = true) }
            active = request
            requestId = id
            val player = factory()
            request.player = player // Install before bind: a throwing bind still owns resources.
            player.bindOwner(request.playerOwner)
            request.observation = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                player.state.collect { accept(request, player, it) }
            }
            request.observation?.invokeOnCompletion { cause ->
                diagnostics?.recordAsync(when (cause) {
                    is kotlinx.coroutines.CancellationException -> DiagnosticEvent.SPEECH_OBSERVER_CANCELLED
                    null -> DiagnosticEvent.SPEECH_OBSERVER_ENDED
                    else -> DiagnosticEvent.SPEECH_OBSERVER_FAILED
                })
            }
            val accepted = player.play(request.playerOwner, request.requestId, text)
            accept(request, player, player.state.value)
            if (!accepted && active === request) {
                finish(request, SpeechPlaybackState(owner, id, SpeechPhase.ERROR, SpeechError.PLAYBACK_FAILED))
            }
            return accepted
        } catch (_: Exception) {
            // A failure before acquisition is already recorded by the shared gate. If acquired,
            // close through releaseAfter, never best-effort close followed by bare release.
            if (active === request) {
                try { gate.releaseAfter(request.lease) { teardown(request, stopped = false) } }
                catch (_: Exception) { /* poisoned gate remains closed to all subsequent owners */ }
            }
            if (!closed && owner == request.uiOwner) {
                mutableState.value = SpeechPlaybackState(owner, id, SpeechPhase.ERROR, SpeechError.STOP_FAILED)
            }
            return false
        }
    }

    fun stop(expectedOwner: String?, expectedRequestId: String? = null): Boolean {
        if (closed || owner != expectedOwner ||
            (expectedRequestId != null && expectedRequestId != requestId)) return false
        val request = active ?: return true
        return try { gate.cancel(request.audioOwner); true } catch (_: Exception) {
            mutableState.value = SpeechPlaybackState(owner, request.messageId, SpeechPhase.ERROR, SpeechError.STOP_FAILED)
            false
        }
    }

    private fun teardown(request: Request, stopped: Boolean) {
        if (active === request) active = null // Fence callbacks before touching Android.
        request.observation?.cancel(); request.observation = null
        val player = request.player; request.player = null
        try {
            player?.closeStrict()
        } catch (failure: Exception) {
            if (!closed && owner == request.uiOwner) {
                mutableState.value = SpeechPlaybackState(owner, request.messageId, SpeechPhase.ERROR, SpeechError.STOP_FAILED)
            }
            throw failure
        }
        if (stopped && !closed && owner == request.uiOwner) {
            mutableState.value = SpeechPlaybackState(owner, request.messageId, SpeechPhase.STOPPED)
        }
    }
    private fun finish(request: Request, state: SpeechPlaybackState) {
        try {
            if (gate.releaseAfter(request.lease) { teardown(request, stopped = false) }) {
                mutableState.value = state
                diagnostics?.recordAsync(DiagnosticEvent.SPEECH_HOST_RELEASED)
            }
        } catch (_: Exception) {
            diagnostics?.recordAsync(DiagnosticEvent.SPEECH_HOST_RELEASE_FAILED)
            mutableState.value = state.copy(phase = SpeechPhase.ERROR, error = SpeechError.STOP_FAILED)
        }
    }
    private fun accept(request: Request, source: VoiceHostPlayer, value: SpeechPlaybackState) {
        if (closed || active !== request || request.player !== source || !gate.current(request.lease) ||
            owner != request.uiOwner || value.owner != request.playerOwner || value.requestId != request.requestId) return
        val display = value.copy(owner = request.uiOwner, requestId = request.messageId)
        if (mutableState.value != display) diagnostics?.recordAsync(when (value.phase) {
            SpeechPhase.INITIALIZING, SpeechPhase.QUEUED -> DiagnosticEvent.SPEECH_HOST_QUEUED
            SpeechPhase.SPEAKING -> DiagnosticEvent.SPEECH_HOST_SPEAKING
            else -> DiagnosticEvent.SPEECH_HOST_TERMINAL
        })
        when (value.phase) {
            SpeechPhase.COMPLETED, SpeechPhase.ERROR, SpeechPhase.UNAVAILABLE, SpeechPhase.STOPPED, SpeechPhase.CLOSED -> finish(request, display)
            else -> mutableState.value = display
        }
    }
    override fun close() {
        if (closed) return
        stop(owner)
        closed = true
        mutableState.value = SpeechPlaybackState(owner = owner, phase = SpeechPhase.CLOSED)
    }
}

/** Skip media before joining so attachments add neither placeholders nor line breaks. */
internal fun copyableImageHostText(message: Message): String? {
    if (message.blocks.none { it is MessageBlock.Tool || it is MessageBlock.Text && it.text.isNotBlank() }) return null
    return message.blocks.mapNotNull { source ->
        when (val block = LegacySearchDisplay.display(source)) {
            is MessageBlock.Text -> block.text
            is MessageBlock.Tool -> copyableTerminalToolText(block) ?: "${block.invocation.name}: ${block.result ?: "未完成"}"
            is MessageBlock.Image, is MessageBlock.Video -> null
        }
    }.joinToString("\n")
}

/** Resolve the current reply, not a captured payload from a stale row. */
internal fun voiceHostText(turns: List<ChatTurnUi>, id: String): String? =
    turns.asSequence().filterIsInstance<ChatTurnUi.Assistant>().firstOrNull { it.matchesKey(id) }?.messageActionText()

internal fun voiceHostIsActive(state: SpeechPlaybackState) = state.phase in setOf(
    SpeechPhase.INITIALIZING, SpeechPhase.QUEUED, SpeechPhase.SPEAKING,
)

internal fun voiceHostIsPreparing(state: SpeechPlaybackState) = state.phase in setOf(
    SpeechPhase.INITIALIZING, SpeechPhase.QUEUED,
)

internal fun voiceHostStatusResource(state: SpeechPlaybackState): Int? = when (state.phase) {
    SpeechPhase.INITIALIZING -> R.string.voice_host_initializing
    SpeechPhase.QUEUED -> R.string.voice_host_queued
    SpeechPhase.SPEAKING -> R.string.voice_host_speaking
    SpeechPhase.COMPLETED -> R.string.voice_host_completed
    SpeechPhase.STOPPED -> R.string.voice_host_stopped
    SpeechPhase.UNAVAILABLE, SpeechPhase.ERROR -> when (state.error) {
        SpeechError.ENGINE_UNAVAILABLE -> R.string.voice_host_engine_unavailable
        SpeechError.INITIALIZATION_FAILED -> R.string.voice_host_initialization_failed
        SpeechError.LANGUAGE_UNSUPPORTED -> R.string.voice_host_language_unsupported
        SpeechError.LANGUAGE_DATA_MISSING -> R.string.voice_host_language_data_missing
        SpeechError.OFFLINE_VOICE_UNAVAILABLE -> R.string.voice_host_offline_voice_unavailable
        SpeechError.EMPTY_TEXT -> R.string.voice_host_empty_text
        SpeechError.TEXT_TOO_LONG -> R.string.voice_host_text_too_long
        SpeechError.STOP_FAILED -> R.string.voice_host_stop_failed
        SpeechError.AUDIO_FOCUS_DENIED -> R.string.voice_host_audio_focus_denied
        SpeechError.AUDIO_FOCUS_LOST -> R.string.voice_host_audio_focus_lost
        SpeechError.PREPARATION_TIMEOUT -> R.string.voice_host_preparation_timeout
        SpeechError.SYNTHESIS_TIMEOUT -> R.string.voice_host_synthesis_timeout
        SpeechError.PLAYBACK_FAILED, null -> R.string.voice_host_playback_failed
    }
    SpeechPhase.IDLE, SpeechPhase.READY, SpeechPhase.CLOSED -> null
}
