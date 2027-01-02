package app.daiyu.android

import app.daiyu.android.memory.DmrRun
import app.daiyu.android.memory.DmrReason
import app.daiyu.android.diagnostics.TextSendTiming
import app.daiyu.android.diagnostics.TextSendTiming.Point as TextPoint
import app.daiyu.android.diagnostics.VideoChatTrace
import app.daiyu.android.diagnostics.VideoChatTrace.Step as VideoStep

import app.daiyu.android.diagnostics.RuntimeDiagnostics.DeleteStep
import app.daiyu.android.diagnostics.RuntimeDiagnostics.messageDelete
import app.daiyu.android.timeline.withRetainedProgressPlacement
import app.daiyu.android.storage.inlineVideoInputs
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.setValue
import app.daiyu.android.diagnostics.DiagnosticEvent
import app.daiyu.android.diagnostics.RuntimeDiagnostics.ComposerStep
import app.daiyu.android.diagnostics.RuntimeDiagnostics.ComposerSignal as Signal
import app.daiyu.android.diagnostics.RuntimeDiagnostics
import app.daiyu.android.diagnostics.CheckpointPressure.SendWindow.Step as SendHeapStep
import app.daiyu.android.diagnostics.RuntimeDiagnostics.ConversationDeleteBlock as DeleteBlock
import app.daiyu.android.diagnostics.RuntimeDiagnostics.ImageAcceptanceBlock
import app.daiyu.android.diagnostics.RuntimeDiagnostics.ImageSendMilestone
import android.app.Application
import android.widget.Toast
import app.daiyu.android.storage.ConversationCompletionMarkers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import android.content.SharedPreferences
import android.net.Uri
import app.daiyu.android.assistants.*
import app.daiyu.android.model.AssistantModelFactory
import app.daiyu.android.model.sessiongateway.SessionGatewayContext
import app.daiyu.android.backup.NeutralBackupService
import app.daiyu.android.context.ContextService
import app.daiyu.android.context.ContextManagementOwner
import app.daiyu.android.context.ContextManagementControllerAdapter
import app.daiyu.android.context.ControlledContextManagementAdapter
import app.daiyu.android.context.ContextManagementAdmission
import app.daiyu.android.context.CompressionAdmission
import app.daiyu.android.context.ContextManagementLease
import app.daiyu.android.context.ContextManagementBackend
import app.daiyu.android.context.ContextManagementSnapshot
import app.daiyu.android.context.ContextManagementSelection
import app.daiyu.android.context.ContextManagementWorker
import app.daiyu.android.context.ContextPreparationCoordinator
import app.daiyu.android.context.ContextPreparationCancellation
import app.daiyu.android.context.DatabaseTransactions
import app.daiyu.android.context.ProductionContextPreparation
import app.daiyu.android.context.ContextRegistry
import app.daiyu.android.context.ContextRegistryScope
import app.daiyu.android.integration.tools.*
import app.daiyu.android.tasksurface.*
import app.daiyu.android.delegation.*
import app.daiyu.android.domain.delegation.ChildTaskRecord
import app.daiyu.android.domain.delegation.ChildRunOwner
import app.daiyu.android.domain.delegation.ChildTaskStatus
import app.daiyu.android.domain.delegation.ChildTaskCommand
import app.daiyu.android.domain.delegation.ChildTaskCommandReceipt
import app.daiyu.android.domain.delegation.ChildModelBatch
import app.daiyu.android.domain.delegation.ChildModelDefinition
import app.daiyu.android.domain.tools.SessionCapabilities
import app.daiyu.android.domain.tools.ToolLedger
import android.os.Handler
import android.os.Looper
import app.daiyu.android.domain.*
import app.daiyu.android.domain.runtime.RunnerOptions
import app.daiyu.android.domain.question.*
import app.daiyu.android.domain.tools.BarrierOffer
import app.daiyu.android.domain.tools.ExecutionReceipt
import app.daiyu.android.question.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import app.daiyu.android.domain.runtime.SupplementAdmission
import app.daiyu.android.domain.runtime.ExecutionState
import app.daiyu.android.skills.SkillRunSession
import app.daiyu.android.voice.control.VoiceAssistantOwner
import app.daiyu.android.skills.SkillToolRegistry
import app.daiyu.android.skills.SkillManagement
import app.daiyu.android.model.catalog.ModelCatalogService
import app.daiyu.android.model.catalog.RemoteModel
import app.daiyu.android.model.ModelFactory
import app.daiyu.android.model.ProviderSnapshot
import app.daiyu.android.model.generation.*
import app.daiyu.android.media.GenerationAssetOwner
import app.daiyu.android.media.AndroidImageAttachments
import app.daiyu.android.media.ImageAttachmentException
import app.daiyu.android.media.ImageAttachmentFailure
import app.daiyu.android.media.ImageAttachmentOwner
import app.daiyu.android.media.MessageImageAssetStore
import java.io.File
import app.daiyu.android.storage.*
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

class ChatApplication:Application() {
    internal var engineeringUiForTests: Boolean = false
    companion object { internal const val OPEN_PET_SETTINGS = "app.daiyu.android.OPEN_PET_SETTINGS" }
    // 进程级余额运行时；工厂在 IO 线程延迟创建，凭据独立于聊天控制器。
    internal var balanceHost = app.daiyu.android.balance.BalanceRuntimeHost(factory = {
        app.daiyu.android.balance.BalanceRuntime(app.daiyu.android.balance.ProviderBalanceStore(
            app.daiyu.android.balance.EncryptedBalancePersistence(applicationContext)))
    })
    internal var providerBalanceHost = app.daiyu.android.balance.ProviderBalanceRuntimeHost(this)
    private val terminalProviderDelegate = lazy { app.daiyu.android.terminal.TerminalApplicationProvider(this) }
    internal val terminalProvider by terminalProviderDelegate
    internal val terminalOwner get() = checkNotNull(
        (terminalProvider.state.value as? app.daiyu.android.terminal.TerminalApplicationState.Ready)?.application
    ) { "terminal_catalog_not_ready" }.terminalOwner
    internal val notificationAccess by lazy {
        app.daiyu.android.platform.CrossAppNotifications(
            { app.daiyu.android.platform.CrossAppNotifications.systemGranted(this) },
            app.daiyu.android.platform.NotificationHistoryStore(controller.database))
    }
    val shizuku by lazy { app.daiyu.android.shizuku.ShizukuAuthorization(this) }
    lateinit var controller:ChatController
    lateinit var pets: app.daiyu.android.pet.PetApplicationHost
        private set
    internal var petSettingsNavigator: (() -> Unit)? = null
    lateinit var hapticsRuntime: app.daiyu.android.haptics.HapticsRuntime
        private set
    private var completionToasts: app.daiyu.android.domain.pet.PetCancel? = null
    private var touchHaptics: AutoCloseable? = null
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        app.daiyu.android.memory.Dmr.trim()
        app.daiyu.android.ui.screens.chat.conversation.trimMarkdownCaches()
        if (::controller.isInitialized) {
            controller.trimScreenshotPreviews()
            controller.database.trimChatCaches()
        }
    }
    override fun onCreate() {
        super.onCreate()
        try { RuntimeDiagnostics.install(java.io.File(noBackupFilesDir, "diagnostics-v1/runtime-trace")) } catch (_: Throwable) { }
        try { app.daiyu.android.diagnostics.ComposeSystemTrace.install() } catch (_: Throwable) { }
        // One store/runtime for the entire process, shared by UI, streams and settings.
        hapticsRuntime = app.daiyu.android.haptics.HapticsRuntime(
            app.daiyu.android.haptics.LocalHapticSettingsStore(this))
        hapticsRuntime.installForeground(this)
        touchHaptics = app.daiyu.android.ui.haptics.TouchHaptics.install(hapticsRuntime)
        controller = ChatController(this)
        val main = Handler(Looper.getMainLooper())
        completionToasts = controller.petTransitions.subscribeCompletionToasts(
            controller.replyAdmission, controller.database::readConversationTitle,
        ) { text ->
            main.post { Toast.makeText(this, text, Toast.LENGTH_SHORT).show() }
        }
        app.daiyu.android.model.usage.UsageRecorder.install(controller.database)
        val launchPreferences = getSharedPreferences("usage-statistics-local", MODE_PRIVATE)
        try {
            val count = launchPreferences.getInt("launch_count", 0)
            check(launchPreferences.edit().putInt("launch_count", Math.addExact(count, 1)).commit())
        } catch (failure: Exception) { app.daiyu.android.model.usage.UsageAccounting.report(failure) }
        pets = app.daiyu.android.pet.PetApplicationHost(this,
            app.daiyu.android.pet.PetModelResolver { selection ->
                controller.independentModels.resolvePet(selection, controller.assistantStore)
            }, onOpenSettings = {
                val navigate = petSettingsNavigator
                if (navigate != null) navigate() else startActivity(android.content.Intent(this, MainActivity::class.java)
                    .setAction(OPEN_PET_SETTINGS).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or
                        android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP))
            })
        pets.connectAssistantTransitions(controller.petTransitions)
        controller.independentModels.onChanging = {
            pets.onModelConfigurationChanged() // Synchronous worker-safe fence; UI sync is posted by the host.
            controller.independentConfigurationChanging()
        }
        terminalProvider
        app.daiyu.android.proxy.ProxyRuntime.restore(this)
        app.daiyu.android.spacemanagement.StorageCaches.restore(this)
    }
    override fun onTerminate() {
        // Android normally kills the process without this callback; useful for hosted runtimes.
        completionToasts?.cancel()
        balanceHost.close()
        providerBalanceHost.close()
        if (terminalProviderDelegate.isInitialized()) terminalProvider.close()
        pets.close() // Hosted-runtime cleanup; an Activity never closes the application host.
        touchHaptics?.close(); touchHaptics = null
        hapticsRuntime.close()
        super.onTerminate()
    }
}
class ChatController internal constructor(private val application:Application,
    val database:ConversationDatabase, val settings:ModelSettingsStore, val preferences:SharedPreferences,
    private val model:(ModelSettings)->ModelPort,
    private val imageModel: (ProviderSnapshot)->ModelPort = { ModelFactory.create(it) },
    private val assistantModel: ((ProviderSnapshot, AssistantRunContext)->ModelPort)? = null,
    val assistantAssets: AssistantAssets = FileAssistantAssets(application),
    private val contextPreparationFactory: (android.content.Context, ContextService) -> ContextPreparationCoordinator =
        ProductionContextPreparation::create,
    // Optional so existing injected one/two-argument factories remain genuine test seams.
    private val sessionModel: ((ProviderSnapshot, AssistantRunContext, SessionGatewayContext)->ModelPort)? = null,
    private val titleModelFactory: (ProviderSnapshot) -> ModelPort = {
        ModelFactory.create(app.daiyu.android.title.TitleModelCoordinator.requestSnapshot(it),
            app.daiyu.android.title.ConversationTitleModel.INSTRUCTIONS)
    }, private val titleSettingsOverride: app.daiyu.android.title.TitleModelSettingsStore? = null,
    private val contextManagementFactory: ((android.content.Context, ContextService) -> ContextManagementBackend)? = null,
    private val platformActions: app.daiyu.android.platform.actions.PlatformActionBackend =
        app.daiyu.android.platform.actions.AndroidPlatformActionBackend(application),
    private val mcpTransport: (app.daiyu.android.mcp.McpServer) -> app.daiyu.android.mcp.McpHttpSession = {
        app.daiyu.android.mcp.McpHttpSession(it)
    }, private val taskSurfaceStore: TaskSurfaceStore = AndroidTaskSurfaceStore.get(application),
    internal var platformSettings: PlatformToolSettings = PlatformToolSettings(application.getSharedPreferences("platform-read-settings", 0)),
    internal var browserSettings: app.daiyu.android.browser.BrowserSettingsStore =
        app.daiyu.android.browser.BrowserSettingsStore(application.getSharedPreferences("browser-settings", 0)),
    internal val diagnostics: app.daiyu.android.diagnostics.DiagnosticLogStore? = null,
    private val providerBalanceHost: () -> app.daiyu.android.balance.ProviderBalanceRuntimeHost =
        { (application as ChatApplication).providerBalanceHost },
    shizukuAuthorizationOverride: app.daiyu.android.shizuku.ShizukuAuthorization? = null,
    private val acquireExecution: (() -> Unit) -> app.daiyu.android.execution.UserExecutionLeases.Lease? = { onStop ->
        app.daiyu.android.execution.UserExecutionService.acquire(application, onStop)
    }, private val runExecutor: java.util.concurrent.ExecutorService = Executors.newCachedThreadPool(),
    private val isolatedReceipts: ((app.daiyu.android.domain.runtime.ReceiptBatchToolExecutor) ->
        app.daiyu.android.domain.runtime.ReceiptBatchToolExecutor)? = null,
    private val approveOrdinaryTerminalJob: (android.content.Context, TerminalJobPlan, app.daiyu.android.domain.tools.TaskAuthorization) -> TerminalJobSession =
        { app, plan, approval -> TerminalJobSession.approve(app, plan, approval) }) {
    // Voice credentials remain independent from chat settings.
    // Keep startup presentation preferences with this controller's application, including isolated fixtures.
    internal val startupContext: android.content.Context get() = application
    internal val voiceAccounts by lazy { app.daiyu.android.voice.account.VoiceAccountResources.forContext(application) }
    internal val voiceRuntime by lazy {
        ControllerVoiceRuntime(application) { config ->
            voiceAccounts.voices.selected(config.voice, config.speech())
        }
    }
    // The Activity editor and run preparation share this exact independent store instance.
    internal val reconnectSettings = app.daiyu.android.model.reconnect.ReconnectSettingsStore(application)
    internal val reasoningPreference = app.daiyu.android.ui.model.ConversationReasoningPreference(preferences)
    internal val titleSettings by lazy { titleSettingsOverride ?: app.daiyu.android.title.TitleModelSettingsStore(application, providers) }
    private val titleCoordinatorDelegate = lazy {
        app.daiyu.android.title.TitleModelCoordinator(titleSettings,
            app.daiyu.android.title.SqliteTitleCommitAdapter({ database.writableDatabase },
                object : app.daiyu.android.title.ParentTitleUsagePort {
                    override fun beginRequest(db: android.database.sqlite.SQLiteDatabase, receipt: app.daiyu.android.title.ParentTitleUsage) {
                        check(db === database.writableDatabase && db.inTransaction())
                        app.daiyu.android.model.usage.SQLiteAdditionalUsageStore.beginTitle(db, receipt)
                    }
                    override fun observeRequest(db: android.database.sqlite.SQLiteDatabase, receipt: app.daiyu.android.title.ParentTitleUsage) {
                        check(db === database.writableDatabase && db.inTransaction())
                        app.daiyu.android.model.usage.SQLiteAdditionalUsageStore.observeTitle(db, receipt)
                    }
                    override fun recordAfterTitleSaved(db: android.database.sqlite.SQLiteDatabase, receipt: app.daiyu.android.title.ParentTitleUsage) {
                        check(db === database.writableDatabase && db.inTransaction())
                        app.daiyu.android.model.usage.SQLiteAdditionalUsageStore.finishTitle(db, receipt)
                    }
                }), titleModelFactory)
    }
    private val titleCoordinator by titleCoordinatorDelegate
    private val titleExecutor = Executors.newSingleThreadExecutor()
    private var titleReaders = 0
    internal var titleNotice: String? = null
        private set
    internal var titleRevision = 0L
        private set
    @Synchronized internal fun consumeTitleNotice(): String? = titleNotice.also { titleNotice = null }

    /** Independent worker admitted only after the first send transaction commits. */
    private fun enqueueAcceptedTitle(job: app.daiyu.android.title.TitleJob, user: Message) {
        val admitted = synchronized(this) {
            if (closed) false else { titleReaders++; true }
        }
        if (!admitted) { titleCoordinator.revoke(job); return }
        try { titleExecutor.execute {
            val result = try {
                titleCoordinator.generate(job, user)
            } catch (_: Exception) {
                // A failed usage/storage receipt is visible independently of the accepted chat.
                null
            }
            handler.post { synchronized(this) {
                titleReaders--
                if (result == app.daiyu.android.title.TitleOutcome.SAVED) titleRevision++
                titleNotice = when (result) {
                    app.daiyu.android.title.TitleOutcome.SAVED -> null
                    null -> "标题或用量保存结果未确认"
                    else -> "标题未保存（${result.name}）"
                }
                if (closed) closeStorageWhenIdle() else notifyChanged()
            } }
        } } catch (_: java.util.concurrent.RejectedExecutionException) {
            titleCoordinator.revoke(job)
            synchronized(this) { titleReaders--; if (closed) closeStorageWhenIdle() }
        }
    }

    private val contextService by lazy { ContextService(application, database).also { it.onCompression = ::postCompressionActivity } }
    internal data class VoiceCompressionNotice(val conversationId: String, val running: Boolean, val completion: String?)
    private val voiceCompressionListeners = linkedMapOf<(VoiceCompressionNotice) -> Unit, Any>()
    @Synchronized internal fun observeMainCompression(listener: (VoiceCompressionNotice) -> Unit): AutoCloseable {
        val registration = Any()
        if (!closed) voiceCompressionListeners[listener] = registration
        return AutoCloseable { synchronized(this) {
            if (voiceCompressionListeners[listener] === registration) voiceCompressionListeners.remove(listener)
        } }
    }
    private val completedMainCompression = linkedMapOf<String, String>()
    private val idleCompressionUsageRevision = java.util.concurrent.atomic.AtomicLong()
    @Synchronized internal fun completedMainCompression(conversationId: ConversationId?): String? =
        conversationId?.value?.let(completedMainCompression::get)
    private val compressionWaitSpans = linkedMapOf<String, RuntimeDiagnostics.Span>()
    private val compressionActivitiesById = linkedMapOf<String, app.daiyu.android.timeline.CompressionActivity>()
    internal val compressionActivities: List<app.daiyu.android.timeline.CompressionActivity>
        get() = synchronized(this) { compressionActivitiesById.values.toList() }
    internal val compressionActivity: app.daiyu.android.timeline.CompressionActivity?
        get() = synchronized(this) { compressionActivitiesById.values.firstOrNull() }
    @Synchronized internal fun isMainContextCompressing(conversationId: ConversationId?): Boolean {
        if (conversationId == null) return false
        return conversationId in idleCompressions || compressionActivitiesById.values.any {
            it.running && !it.waiting && it.taskId == null && it.conversationId == conversationId.value
        } || mainRuns[conversationId]?.let {
            !it.fenced && it.initial.conversationId == conversationId && it.runner.isCompacting()
        } == true
    }
    // Page reads stay serial, independent of long-running summary requests.
    private val contextVisitExecutor = Executors.newSingleThreadExecutor()
    private val manualCompressionParallelism = 4
    private val contextManagementExecutor = Executors.newFixedThreadPool(manualCompressionParallelism)
    private var contextManagementReaders = 0
    private val reconnectTimeline = linkedMapOf<String, app.daiyu.android.timeline.ChatTimelineEntry.Reconnect>()
    private val reconnectObservedAt = hashMapOf<String, Long>()
    private val compressionFailureTimeline = linkedMapOf<String, app.daiyu.android.timeline.ChatTimelineEntry.Compression>()
    private val timelineExecutor = Executors.newSingleThreadExecutor()
    private var timelineWriters = 0
    internal fun timelineVersion(owner: ConversationId?): Long =
        app.daiyu.android.timeline.ChatTimelineStore.version(owner?.value)
    private fun postCompressionActivity(value: app.daiyu.android.timeline.CompressionActivity) {
        synchronized(this) {
            if (closed) return
            if (value.waiting && value.running) {
                if (value.id !in compressionWaitSpans)
                    compressionWaitSpans[value.id] = RuntimeDiagnostics.begin(RuntimeDiagnostics.Stage.SUMMARY_WAIT)
            } else compressionWaitSpans.remove(value.id)?.end()
            if (!value.running && value.succeeded && value.failure == null && value.taskId == null) {
                // Idle compression invalidates the receipt in its own transaction, not a run checkpoint.
                if (value.runId == null && completedMainCompression[value.conversationId] != value.id)
                    idleCompressionUsageRevision.incrementAndGet()
                completedMainCompression[value.conversationId] = value.id
                while (completedMainCompression.size > 32) completedMainCompression.remove(completedMainCompression.keys.first())
            }
            if (value.running) {
                // Keep one visible row through waiting -> running. Failure receipts still use value.anchor.
                compressionActivitiesById[value.id] = value.withRetainedProgressPlacement(compressionActivitiesById[value.id])
            } else compressionActivitiesById.remove(value.id)
            value.failure?.let { failure ->
                problem = "${value.agentLabel}：$failure"
                val message = activeForKey(value.conversationId)
                val anchor = value.anchor ?: message?.let {
                    val logical = MessageHistory.expand(listOf(it))
                    app.daiyu.android.timeline.TimelineAnchor.at(logical, logical.lastIndex)
                }
                if (anchor != null) {
                    val entry = app.daiyu.android.timeline.ChatTimelineEntry.Compression(
                        value.id, anchor, System.currentTimeMillis(), failure,
                        value.model, value.messages, null, null, value.agentLabel, failure)
                    compressionFailureTimeline[entry.id] = entry
                    persistReconnect(entry)
                }
            }
            app.daiyu.android.timeline.ChatTimelineStore.changed(value.conversationId)
            val running = compressionActivitiesById.values.any {
                it.running && !it.waiting && it.taskId == null && it.conversationId == value.conversationId
            }
            val notice = VoiceCompressionNotice(value.conversationId, running, completedMainCompression[value.conversationId])
            val targets = voiceCompressionListeners.map { it.key to it.value }
            handler.post {
                targets.forEach { (listener, registration) ->
                    val current = synchronized(this) { !closed && voiceCompressionListeners[listener] === registration }
                    if (current) try { listener(notice) } catch (_: Exception) { }
                }
                synchronized(this) { if (!closed) notifyChanged() }
            }
        }
    }
    internal fun timelineHistory(id: ConversationId, displayAnchors: Set<String>? = null, includeLegacy: Boolean = true): List<app.daiyu.android.timeline.ChatTimelineEntry> {
        check(Looper.myLooper() != Looper.getMainLooper())
        val live = synchronized(this) {
            val now = android.os.SystemClock.elapsedRealtime()
            reconnectTimeline.values.filter { it.anchor.conversationId == id.value }.map { entry ->
                val delta = reconnectObservedAt[entry.id]?.let { (now - it).coerceAtLeast(0L) } ?: 0L
                if (entry.status == "running") entry.copy(elapsedMs = entry.elapsedMs + delta.coerceAtMost(Long.MAX_VALUE - entry.elapsedMs))
                else entry
            } + compressionFailureTimeline.values.filter { it.anchor.conversationId == id.value }
        }
        val liveIds = live.map { it.id }.toSet()
        return (contextService.timeline(id, displayAnchors, includeLegacy).filterNot { it.id in liveIds }.map { entry ->
            if (entry is app.daiyu.android.timeline.ChatTimelineEntry.Reconnect && entry.status == "running")
                entry.copy(status = "stopped") else entry
        } + live).sortedWith(compareBy({ it.created }, { it.id }))
    }
    internal fun archivedTimelineHistory(id: ConversationId, rows: app.daiyu.android.timeline.DisplayTimelineRows) =
        contextService.archivedTimeline(id, rows).map { entry ->
            if (entry is app.daiyu.android.timeline.ChatTimelineEntry.Reconnect && entry.status == "running")
                entry.copy(status = "stopped") else entry
        }

    private fun persistReconnect(entry: app.daiyu.android.timeline.ChatTimelineEntry) {
        // Called under the controller monitor; pending writes pin storage through close.
        timelineWriters++
        try { timelineExecutor.execute {
            try {
                app.daiyu.android.context.DatabaseTransactions { database.writableDatabase }.run { db ->
                    if (db.rawQuery("SELECT 1 FROM conversations WHERE id=?", arrayOf(entry.anchor.conversationId)).use { it.moveToFirst() })
                        app.daiyu.android.timeline.ChatTimelineStore.write(db, entry)
                }
            } catch (_: Exception) { /* Display diagnostics never authorize transport recovery. */ }
            finally { handler.post { synchronized(this) {
                timelineWriters--
                if (closed) closeStorageWhenIdle()
            } } }
        } } catch (_: java.util.concurrent.RejectedExecutionException) { timelineWriters-- }
    }
    private val contextPreparation by lazy { contextPreparationFactory(application, contextService) }

    internal class TextSendTicket(val pauseControl: ComposerSendPause? = null) {
        val previewKey = "pending-send:${UUID.randomUUID()}"
        internal var recoveryNotice: String? = null
    }

    /** One pending composer submission, including the time before a preparation token exists.
     * Access under the controller monitor; installation transfers to exactly this run. */
    internal class ComposerSendPause(val output: MediaSelection? = null) {
        val draft = ComposerSuccessorDraft()
        internal var requested = false
        internal var installedOwner: Message? = null
    }

    @Synchronized internal fun composerSendPaused(control: ComposerSendPause): Boolean? {
        val owner = control.installedOwner ?: return control.requested
        return ownedRunner(owner)?.state()?.pauseRequested
    }

    internal fun setComposerSendPaused(control: ComposerSendPause, paused: Boolean): Boolean {
        val owner = synchronized(this) {
            if (closed) return false
            control.installedOwner ?: run { control.requested = paused; return true }
        }
        return if (paused) pause(owner) else resume(owner)
    }
    internal data class TextSendOwner(val conversationId: ConversationId?, val editorGeneration: Long,
        val draftRevision: Long)
    internal data class TextSendState(val ticket: TextSendTicket, val owner: TextSendOwner,
        val text: String, val result: TextSendResult? = null, val waitingForPresentation: Boolean = false,
        val survivesActivityDestroy: Boolean = false)
    internal val viewportJournal = app.daiyu.android.ui.screens.chat.conversation.ChatViewportJournal(
        java.io.File(application.filesDir, "chat-viewport-v1"))
    internal val replyPresentationRetention = app.daiyu.android.ui.screens.chat.conversation.ChatReplyPresentationRetention()
    internal val replyAdmission = app.daiyu.android.domain.runtime.ReplyAdmissionGate()
    private val parallelStreamInput = app.daiyu.android.model.ParallelStreamInput()
    private var pendingTextState: TextSendState? = null
    @Synchronized internal fun textSendState(): TextSendState? = pendingTextState
    @Synchronized internal fun acknowledgeTextSend(ticket: TextSendTicket) {
        if (pendingTextState?.ticket === ticket && pendingTextState?.result != null) pendingTextState = null
    }
    internal sealed interface TextSendResult {
        val owner: TextSendOwner
        data class Accepted(override val owner: TextSendOwner, val conversation: Conversation,
            val assistant: Message? = null, val userId: String? = null): TextSendResult
        data class Rejected(override val owner: TextSendOwner): TextSendResult
        /** Persistence did not return a confirmed receipt; retain the draft and do not auto-retry. */
        data class Unknown(override val owner: TextSendOwner): TextSendResult
    }
    constructor(application:Application):this(application,ConversationDatabase(application),ModelSettingsStore(application),application.getSharedPreferences("conversation-ui",0),{ModelFactory.create(it)},
        assistantModel=AssistantModelFactory::create, sessionModel=AssistantModelFactory::create,
        platformSettings=PlatformToolSettings(application),
        browserSettings=app.daiyu.android.browser.BrowserSettingsStore(application),
        diagnostics=app.daiyu.android.diagnostics.DiagnosticLogStore(java.io.File(application.noBackupFilesDir, "diagnostics-v1/state.json")))
    val assistantStore: SqliteAssistantStore by lazy { SqliteAssistantStore(database) }
    internal val independentModels = IndependentModelSettings(application).also {
        it.onChanging = { independentConfigurationChanging() }
    }
    internal val petTransitions = CommittedPetTransitions()
    internal data class ImageRoute(val actual: ProviderSnapshot, val auxiliaryGeneration: Long?)
    /** Worker-only: native vision takes precedence over the optional auxiliary route. */
    internal fun captureImageRoute(main: ProviderSnapshot): ImageRoute {
        if (main.generationOutput == app.daiyu.android.model.catalog.CatalogOutput.VIDEO &&
            StVideoSpec.applies(main.asModelSettings()) && StVideoSpec.hasManualOptions(main.model) &&
            main.visionOverride != false) {
            return ImageRoute(ProviderSnapshot.capture(main.asModelSettings().copy(visionOverride = true)), null)
        }
        if (main.imageInputSupported != false || !independentModels.visionSelection().enabled) return ImageRoute(main, null)
        val generation = independentModels.generation()
        val frozen = independentModels.freeze(IndependentModelSettings.Slot.VISION)
        independentModels.visionSelection().resolve(listOf(independentModels.visionCandidate(frozen)))
        check(independentModels.isCurrent(generation))
        return ImageRoute(frozen.provider, generation)
    }
    internal fun independentConfigurationChanging() {
        val lifetimes = synchronized(this) { mainRuns.values.filter { it.auxiliary != null } }
        lifetimes.forEach { stop(it.initial) }
    }
    internal val interactiveMode = app.daiyu.android.config.InteractiveModePreference(preferences)
    internal val screenControl = app.daiyu.android.config.ScreenControlPreference(preferences)

    internal fun cycleScreenControl(conversation: ConversationId?) {
        screenControl.cycle(conversation?.value)
        guiEntry()?.let { entry ->
            if (!screenControl.enabled(entry.conversationId.value) ||
                (!entry.accepted && !screenControl.enabled(entry.conversation?.id?.value))) cancelGui(entry)
        }
    }

    private var toolLocationUi: RunScreenLocationUi? = null
    internal fun attachToolLocationUi(ui: RunScreenLocationUi) { toolLocationUi = ui }
    internal fun detachToolLocationUi(ui: RunScreenLocationUi) { if (toolLocationUi === ui) toolLocationUi = null }
    private fun presentToolLocation(question: RunScreenLocation.Question) {
        handler.post {
            val ui = toolLocationUi
            if (ui == null || closed) question.answer(null)
            else {
                question.whenAnswered { handler.post { ui.dismiss(question) } }
                ui.show(question)
            }
        }
    }
    private fun ordinaryBrowserOpened(assistant: Message, binding: CatalogBrowserBinding) {
        handler.post {
            synchronized(this) {
                val lifetime = runFor(assistant)?.takeIf {
                    it.initial.conversationId == assistant.conversationId && !it.fenced && !closed } ?: return@synchronized
                if (lifetime.browserVisual == null && binding.visibleSupported) {
                    lifetime.browserVisual = ControllerBrowserVisual(assistant, binding,
                        ownerCurrent = { isRunUnfenced(assistant) }, pauseOriginal = { pauseForBrowser(assistant) },
                        originalPaused = { lifetime.runner.state().let {
                            it.phase == app.daiyu.android.domain.runtime.ExecutionPhase.PAUSED && it.pauseRequested
                        } }, resumeOriginal = { epoch -> resume(assistant, epoch) }, stopOriginal = { stop(assistant) })
                    notifyChanged()
                }
            }
        }
    }
    private val messageBranchExecutor=Executors.newSingleThreadExecutor()
    private val supplementQueue by lazy { SupplementQueueStore(preferences) }
    private val supplementWorker = Executors.newSingleThreadExecutor()
    private var supplementReaders = 0
    private val executor=Executors.newSingleThreadExecutor()
    private val screenshotExecutor=Executors.newSingleThreadExecutor()
    private val conversationConfigurationExecutor=Executors.newSingleThreadExecutor()
    private val handler=Handler(Looper.getMainLooper())
    private val imageReceiptHandler=Handler(Looper.getMainLooper())
    // Entry points and callback commits share this controller's monitor. Runner control and
    // shutdown waits stay outside it, so a worker can always finish its last publication.
    private val listeners=mutableMapOf<()->Unit,Any>()
    // The ordinary observer API still receives every batch (voice, haptics, tools).
    // Only the chat projection can opt into owner-scoped content notifications.
    private val streamObservers = mutableMapOf<() -> Unit, (Map<ConversationId, Long>) -> Unit>()
    private var streamVersion = 0L
    private var globalChange = false
    private var changedStreams = linkedMapOf<ConversationId, Long>()
    private val reasoningListeners=mutableMapOf<(Message, ModelEvent)->Unit,Any>()
    private val runRevocationListeners=mutableSetOf<(Message)->Unit>()
    private var closed=false
    internal enum class PreparationRevocation {
        CONTEXT_VISIT, GLOBAL_STOP, CONTROLLER_CLOSE, VIDEO_ROUTE, EXECUTION_LEASE,
        VOICE_DISCARD, TEXT_CANCEL, TEXT_UI_DETACH, SHIZUKU, PLATFORM_ACTION,
        GUI, TERMINAL_JOB, TERMINAL, MCP, BROWSER,
    }

    // The existing preparation lane is retained until the worker (and device cleanup) exits.
    // Identity, not a Boolean reset, prevents an old completion from clearing a newer owner.
    private class Preparation(val assistantId: String?, val conversationOwner: ConversationId?, var textTicket: TextSendTicket? = null) {
        var parallelText = false
        var chatSendAttempt = false
        var localSendError: String? = null
        var localSendFailureId: String? = null
        var localSendErrorPublished = false
        var gui: ControllerGuiEntry? = null
        var providerConfiguration: ProviderRunConfiguration? = null
        var summaryPreparation: app.daiyu.android.context.RuntimeSummaryPreparation? = null
        var summaryTransferred = false
        var execution: app.daiyu.android.execution.UserExecutionLeases.Lease? = null
        var executionTransferred = false
        var admittedVoiceOwner: Message? = null
        var replyIdentity: AssistantReplyIdentity? = null
        var revisionKey: String? = null
        var pauseAfterCommit = false
        var composerSendPause: ComposerSendPause? = textTicket?.pauseControl
        var admittedUserId: String? = null
        val cancellation = ContextPreparationCancellation()
        var revocation: PreparationRevocation? = null
            private set
        val revoked: Boolean get() = revocation != null
        // Called under the controller monitor. Preserve the first trigger if cleanup also revokes.
        fun revoke(source: PreparationRevocation) {
            if (revocation == null) revocation = source
        }
        var committing = false
        var persistenceUnconfirmed = false
        var browser: ControllerBrowserPreparation? = null
        var mcp: ControllerMcpPreparation? = null
        var mcpCatalog: RunCatalogTools? = null
        var terminal: ControllerTerminalPreparation? = null
        var terminalJob: ControllerTerminalJobPreparation? = null
        var terminalJobRun: TerminalJobSession? = null
        var terminalLaunch: TerminalPtyLaunch? = null
        var workspace: app.daiyu.android.workspace.ConversationWorkspaceRun? = null
        var workspaceBinding: String? = null
        var workspaceTransferred = false
        var terminalRun: TerminalConfirmedRun? = null
        var terminalCatalog: RunCatalogTools? = null
        var terminalCleanupStarted = false
        var browserContext: AssistantRunContext? = null
        var submitted = false
        var cleanupDeadline = 0L
        @Volatile var videoRequired = false
        @Volatile var videoCommitted = false
        var videoEditor: ControllerVideoEditor? = null
        var videoRouteEpoch = 0L
        // First invalidation of this preparation, including before history reveals it needs video.
        var videoRouteInvalidation: VideoRouteInvalidation? = null
        var videoReceipt: VideoDraftReceipt? = null
        var video: ControllerVideoSession? = null
    }
    private var preparation: Preparation? = null
    // A confirmed idle summary owns only its history. Keep the storage/configuration
    // fence until the worker drains, independently of the composer preparation slot.
    private class IdleCompression(val owner: ConversationId) {
        val cancellation = ContextPreparationCancellation()
        var revoked = false
    }
    private val idleCompressions = mutableMapOf<ConversationId, IdleCompression>()

    // A visit is a capability, including for A -> away -> A. Never identify it by ID alone.
    private class ContextVisit(val owner: ContextManagementOwner) {
        lateinit var adapter: ContextManagementControllerAdapter
        var token: Preparation? = null
    }
    private var contextVisit: ContextVisit? = null
    private fun contextManagementBackend(owner: ConversationId): ContextManagementBackend =
        contextManagementFactory?.invoke(application, contextService) ?: ContextManagementWorker.production(application, contextService) {
            checkNotNull(database.modelBinding(owner)) { "请先为当前会话选择模型" }
        }

    internal fun openContextManagement(owner: ContextManagementOwner): ContextManagementControllerAdapter? {
        check(Looper.myLooper() == Looper.getMainLooper())
        return synchronized(this) {
            // Opening a visit does not write history. Compression admission below checks
            // the target run and shared write fences, not unrelated installed runs.
            if (contextVisit != null || closed || !ready || dataBusy || preparation != null ||
                owner.conversationId in idleCompressions) return null
            val visit = ContextVisit(owner)
            fun current(candidate: ContextManagementOwner): Boolean =
                !closed && contextVisit === visit && visit.owner == candidate &&
                    contextVisit?.adapter === visit.adapter
            val admission = object : ContextManagementAdmission {
                override fun submitCompression(owner: ContextManagementOwner, expected: ContextManagementSnapshot?,
                    selection: ContextManagementSelection?): CompressionAdmission = synchronized(this@ChatController) {
                    if (!current(owner)) CompressionAdmission.STALE else submitContextCompression(owner, expected, selection)
                }
                override fun isCurrent(owner: ContextManagementOwner) = synchronized(this@ChatController) {
                    current(owner)
                }
                override fun tryReserve(owner: ContextManagementOwner): ContextManagementLease? =
                    synchronized(this@ChatController) reservation@ {
                        if (!current(owner) || dataBusy) return@reservation null
                        if (!idleAvailable() || hasLiveChildTasks(owner.conversationId)) {
                            val cancellation = ContextPreparationCancellation()
                            val finished = java.util.concurrent.atomic.AtomicBoolean(false)
                            contextManagementReaders++
                            return@reservation object : ContextManagementLease {
                                override val owner = visit.owner
                                override val cancellation = cancellation
                                override fun checkCurrent() = synchronized(this@ChatController) {
                                    if (!current(this.owner)) throw java.util.concurrent.CancellationException("context_visit_revoked")
                                    cancellation.check()
                                }
                                override fun finish() {
                                    if (!finished.compareAndSet(false, true)) return
                                    synchronized(this@ChatController) {
                                        contextManagementReaders--
                                        if (closed) closeStorageWhenIdle()
                                    }
                                }
                            }
                        }
                        val token = reservePreparation(visit.owner.conversationId)
                        visit.token = token
                        object : ContextManagementLease {
                            override val owner = visit.owner
                            override val cancellation = token.cancellation
                            private val finished = java.util.concurrent.atomic.AtomicBoolean(false)
                            override fun checkCurrent() {
                                synchronized(this@ChatController) {
                                    if (!current(this.owner) || preparation !== token || token.revoked ||
                                        preparationCancelled(token)) throw java.util.concurrent.CancellationException("context_visit_revoked")
                                }
                            }
                            override fun finish() {
                                if (!finished.compareAndSet(false, true)) return
                                // Called only by adapter worker finally (or pre-start rejection).
                                // Token identity in finishPreparation cannot release a newer owner.
                                try { finishPreparation(token) } catch (_: Exception) {
                                    // Fail closed if parent cleanup cannot complete; never clear its slot here.
                                } finally {
                                    synchronized(this@ChatController) { if (visit.token === token) visit.token = null }
                                }
                            }
                        }
                    }
            }
            // Construction is memory-only. Even the shared service's first mkdir must wait for
            // an admitted task on the existing executor, never this monitor/UI call.
            val backend = object : ContextManagementBackend {
                private val delegate by lazy {
                    check(Looper.myLooper() != Looper.getMainLooper())
                    contextManagementBackend(owner.conversationId)
                }
                override fun snapshot(lease: ContextManagementLease): ContextManagementSnapshot {
                    lease.checkCurrent()
                    return delegate.snapshot(lease)
                }
                override fun selectCompression(lease: ContextManagementLease, expected: ContextManagementSnapshot,
                    selection: ContextManagementSelection): ContextManagementSnapshot {
                    lease.checkCurrent()
                    return delegate.selectCompression(lease, expected, selection)
                }
                override fun archive(lease: ContextManagementLease, snapshot: ContextManagementSnapshot, offset: Int) =
                    run { lease.checkCurrent(); delegate.archive(lease, snapshot, offset) }
                override fun compress(lease: ContextManagementLease, expected: ContextManagementSnapshot) =
                    run { lease.checkCurrent(); delegate.compress(lease, expected) }
            }
            visit.adapter = ControlledContextManagementAdapter(owner, admission, backend, contextVisitExecutor,
                java.util.concurrent.Executor { command -> handler.post(command); Unit })
            contextVisit = visit
            visit.adapter
        }
    }

    private fun submitContextCompression(owner: ContextManagementOwner,
        expected: ContextManagementSnapshot?, selection: ContextManagementSelection?): CompressionAdmission {
        if (closed || (expected != null && expected.conversationId != owner.conversationId)) return CompressionAdmission.STALE
        // A stopped presentation is not a live stream, but its persisted checkpoint may
        // still be RUNNING. Keep the write fence until durable recovery has happened.
        val target = owner.conversationId
        if (target in failedPresentation || mainRuns[target]?.recoveryRequired == true) return CompressionAdmission.RECOVERY
        if (target in idleCompressions || compressionActivitiesById.values.any {
                it.running && it.taskId == null && it.conversationId == target.value
            }) return CompressionAdmission.COMPRESSING
        if (dataBusy) return CompressionAdmission.BUSY
        val original = activeFor(owner.conversationId)?.takeIf { it.status == RunStatus.RUNNING }
        val running = mainRuns[owner.conversationId]?.runner
        val submitted = app.daiyu.android.timeline.CompressionActivity(java.util.UUID.randomUUID().toString(),
            owner.conversationId.value, 0, null, agentLabel = "主代理", runId = original?.runId?.value,
            anchor = expected?.originals?.let(MessageHistory::expand)?.let { logical ->
                logical.takeIf { it.isNotEmpty() }?.let {
                    app.daiyu.android.timeline.TimelineAnchor.at(it, it.lastIndex)
                }
            })
        if (original != null && running != null) {
            if (!running.canAcceptCompactionRequest()) return CompressionAdmission.RUNNING
            val waiting = submitted.copy(waiting = true)
            val currentProvider = runFor(original)?.takeIf { it.runner === running }?.provider ?: return CompressionAdmission.STALE
            val cancellation = ContextPreparationCancellation()
            val lease = object : ContextManagementLease {
                override val owner = owner
                override val cancellation = cancellation
                override val compressionActivityId = submitted.id
                override fun checkCurrent() = synchronized(this@ChatController) {
                    if (closed || runFor(original)?.runner !== running) throw java.util.concurrent.CancellationException("compression_owner_changed")
                    cancellation.check()
                }
                override fun finish() = Unit
            }
            val accepted = running.requestCompaction(create = { capacity ->
                val backend = contextManagementBackend(owner.conversationId)
                val snapshot = expected ?: backend.snapshotForCompression(lease)
                backend.runCompression(lease, snapshot, selection, original, capacity.windowTokens, capacity.sendBudgetTokens, currentProvider, systemPrompt = capacity.systemPrompt) { activity ->
                    if (activity.running && !activity.waiting) runtimeStore?.bindCompressionModel(original, activity.model, activity)
                    postCompressionActivity(activity)
                }
            }, completed = { applied, reason ->
                postCompressionActivity(waiting.copy(running = false, waiting = false))
                if (!applied) handler.post { synchronized(this) {
                    if (!closed && runFor(original)?.runner === running) { problem = reason ?: "暂无可压缩的内容"; notifyChanged() }
                } }
            })
            if (!accepted) return CompressionAdmission.RUNNING
            // Admission and progress publication share this controller monitor. Even an immediate
            // boundary cannot publish its progress ahead of this accepted wait.
            postCompressionActivity(waiting)
            return CompressionAdmission.ACCEPTED
        }
        // A retained child journals its own result. Publishing a summary leaves the parent
        // messages intact and rechecks their revision and idle status in the transaction.
        if (preparation != null || !historyStorageAvailable() || !idleMainHistoryAvailable(target)) return CompressionAdmission.BUSY
        val token = IdleCompression(owner.conversationId)
        idleCompressions[token.owner] = token
        val queued = idleCompressions.size > manualCompressionParallelism
        fun cancelled() = closed || idleCompressions[token.owner] !== token || token.revoked || token.cancellation.isCancelled
        fun finishIdleCompression() = synchronized(this) {
            if (idleCompressions[token.owner] === token) {
                idleCompressions.remove(token.owner)
                postCompressionActivity(submitted.copy(running = false))
                if (closed) closeStorageWhenIdle()
            }
        }
        var compressionStarted = false
        val lease = object : ContextManagementLease {
            override val owner = owner
            override val cancellation = token.cancellation
            override fun checkCurrent() = synchronized(this@ChatController) {
                if (cancelled()) throw java.util.concurrent.CancellationException("compression_cancelled")
            }
            override fun finish() = Unit
            override val compressionActivityId = submitted.id
            override fun compressionStarted() { compressionStarted = true }
        }
        postCompressionActivity(submitted.copy(waiting = queued))
        try { contextManagementExecutor.execute {
            var activity = submitted
            try {
                lease.checkCurrent()
                if (queued) postCompressionActivity(submitted)
                val backend = contextManagementBackend(owner.conversationId)
                val snapshot = expected ?: backend.snapshotForCompression(lease)
                val logical = MessageHistory.expand(snapshot.originals)
                activity = submitted.copy(anchor = logical.takeIf { it.isNotEmpty() }?.let {
                    app.daiyu.android.timeline.TimelineAnchor.at(it, it.lastIndex)
                })
                postCompressionActivity(activity)
                val selected = if (selection == null) snapshot else backend.selectCompression(lease, snapshot, selection)
                lease.checkCurrent()
                val receipt = backend.compress(lease, selected)
                if (selection != null && receipt.archiveId == null) synchronized(this) {
                    if (!cancelled()) problem = "暂无可压缩的内容"
                }
            } catch (failure: Exception) {
                if (!compressionStarted && !token.cancellation.isCancelled &&
                    failure !is java.util.concurrent.CancellationException && failure !is InterruptedException)
                    postCompressionActivity(activity.copy(running = false,
                        failure = app.daiyu.android.context.compressionFailureMessage(failure)))
            } finally {
                finishIdleCompression()
            }
        } } catch (_: Exception) {
            finishIdleCompression()
            return CompressionAdmission.UNAVAILABLE
        }
        return CompressionAdmission.ACCEPTED
    }

    internal fun invalidateContextManagement(expected: ContextManagementControllerAdapter) {
        val token = synchronized(this) {
            val visit = contextVisit?.takeIf { it.adapter === expected } ?: return
            contextVisit = null
            visit.token?.also { it.revoke(PreparationRevocation.CONTEXT_VISIT) }
        }
        // Transport callbacks and adapter cancellation are deliberately outside the monitor.
        try { token?.cancellation?.cancel() } finally {
            // Main navigation closes synchronously. Hosted stop/close may originate on a worker;
            // keep adapter commands UI-confined, after the synchronous registration/token fence.
            if (Looper.myLooper() == Looper.getMainLooper()) expected.close()
            else handler.post { expected.close() }
        }
        // Do NOT finish here: queued/running worker retains the original Preparation until exit.
    }

    private fun invalidateCurrentContextManagement() {
        val expected = synchronized(this) { contextVisit?.adapter } ?: return
        invalidateContextManagement(expected)
    }
    // Explicit tool-enabled child resources are retained independently of model worker exit.
    // Unknown cleanup remains here and keeps its permit; no text-only batch is upgraded.
    private val browserChildCapacity = java.util.concurrent.Semaphore(1, true)
    private val browserChildren = mutableListOf<ControllerChildBrowserPlan>()
    internal fun browserChildPlans(): List<ControllerChildBrowserPlan> = synchronized(this) { browserChildren.toList() }
    internal fun stopBrowserChildren() {
        val children = synchronized(this) { browserChildren.toList() }
        children.forEach { it.close() }
        browserChildrenChanged()
    }
    private val browserChildProgress = linkedMapOf<app.daiyu.android.domain.delegation.ChildRunOwner, String>()
    private fun browserChildrenChanged() {
        handler.post { synchronized(this) {
            browserChildren.forEach { plan ->
                val text = plan.progress
                if (text.isNotEmpty()) browserChildProgress[plan.scope.owner] = text
            }
            while (browserChildProgress.size > 64) browserChildProgress.remove(browserChildProgress.keys.first())
            browserChildren.removeAll { it.drained }
            pruneExecutionLeases()
            if (closed) closeStorageWhenIdle() else notifyChanged()
        } }
    }
    private val preparing: Boolean get() = preparation != null || idleCompressions.isNotEmpty()
    // Call only after the idle gate; selection is already initialized in memory.
    private fun reservePreparation(conversation: ConversationId?, textTicket: TextSendTicket? = null): Preparation =
        Preparation(assistantStore.selectedId.value, conversation, textTicket).also {
        check(preparation == null)
        it.videoRouteEpoch = videoRouteEpoch.get()
        preparation = it
    }
    private fun preparationCancelled(token: Preparation): Boolean = synchronized(this) {
        closed || preparation !== token || token.revoked || token.cancellation.isCancelled
    }
    // Fence under the short monitor; transport cancellation callbacks must run OUTSIDE it.
    private fun cancelPreparation(source: PreparationRevocation) {
        val compressions: List<IdleCompression>
        val token = synchronized(this) {
            compressions = idleCompressions.values.toList().onEach { it.revoked = true }
            guiEntry?.let { it.revoked = true; it.session?.close() }
            preparation?.also { token ->
                token.revoke(source); token.video?.revoke()
                compressionActivitiesById.entries.removeAll {
                    val remove = it.value.waiting && it.value.conversationId == token.conversationOwner?.value && it.value.taskId == null
                    if (remove) compressionWaitSpans.remove(it.key)?.end()
                    remove
                }
            }
        }
        compressions.forEach { it.cancellation.cancel() }
        token?.cancellation?.cancel()
        replyAdmission.wake()
        token?.browser?.cancel()
        token?.mcp?.cancel()
        if (token != null && !token.submitted && (token.browser != null || token.mcp != null || token.terminal != null || token.terminalJob != null ||
            synchronized(this) { guiEntry?.submitted == false })) finishPreparation(token)
    }
    internal fun bindConversationAssistant(owner: ConversationId, expected: String?, replacement: String): Boolean {
        val operation = synchronized(this) { reserveConversationConfiguration(owner) } ?: return false
        return try {
            database.bindAssistant(owner, expected, replacement)
        } catch (_: Exception) { false }
        finally { synchronized(this) {
            conversationConfigurations.release(operation)
            if (closed) closeStorageWhenIdle() else notifyChanged()
        } }
    }
    private val conversationWorkspaces by lazy {
        app.daiyu.android.workspace.ConversationWorkspaceAccess(application) {
            ((application as? ChatApplication)?.terminalProvider?.state?.value as?
                app.daiyu.android.terminal.TerminalApplicationState.Ready)?.application
        }
    }
    internal fun workspaceEditorOnWorker(owner: ConversationId?) =
        conversationWorkspaces.editor(database.workspaceBinding(owner))

    internal fun workspaceDirectoryOnWorker(source: String, path: String) = conversationWorkspaces.directory(source, path)

    internal fun modifyWorkspaceEntryOnWorker(source: String, path: String,
        entry: app.daiyu.android.workspace.PrivateWorkspaceFiles.Entry, name: String?, cancelled: () -> Boolean) =
        withTerminalWorkspaceMutation(entry, name) {
            conversationWorkspaces.modifyEntry(source, path, entry, name, cancelled)
        }

    internal fun createWorkspaceDirectoryOnWorker(source: String, path: String, name: String, cancelled: () -> Boolean) =
        conversationWorkspaces.createDirectory(source, path, name, cancelled)

    internal fun saveWorkspaceOnWorker(owner: ConversationId?, expected: String?, source: String, path: String,
        replaceIndex: Int? = null,
    ): Boolean = updateWorkspacesOnWorker(owner, expected, validationIndex = replaceIndex) {
        val binding = conversationWorkspaces.binding(source, path)
        if (replaceIndex == null) it.add(binding) else it.replace(replaceIndex, binding)
    }

    internal fun selectWorkspaceOnWorker(owner: ConversationId?, expected: String?, index: Int): Boolean =
        updateWorkspacesOnWorker(owner, expected) { it.select(index) }

    internal fun removeWorkspacesOnWorker(owner: ConversationId?, expected: String?, indices: Set<Int>): Boolean =
        updateWorkspacesOnWorker(owner, expected, validateActive = false) { it.remove(indices) }

    private fun updateWorkspacesOnWorker(owner: ConversationId?, expected: String?, validateActive: Boolean = true,
        validationIndex: Int? = null,
        change: (app.daiyu.android.workspace.ConversationWorkspaces) -> app.daiyu.android.workspace.ConversationWorkspaces,
    ): Boolean {
        // This only changes the owner's binding for future runs, not any frozen run workspace.
        val operation = synchronized(this) { reserveConversationConfiguration(owner) } ?: return false
        return try {
            val workspaces = change(app.daiyu.android.workspace.ConversationWorkspaceCodec.decodeWorkspaces(expected))
            val encoded = app.daiyu.android.workspace.ConversationWorkspaceCodec.encode(workspaces)
            fun commit() = database.bindWorkspace(owner, expected, encoded)
            if (validateActive) {
                val target = validationIndex?.let { workspaces.bindings[it] } ?: workspaces.active
                conversationWorkspaces.freeze(app.daiyu.android.workspace.ConversationWorkspaceCodec.encode(target)).use { commit() }
            } else commit()
        } finally {
            synchronized(this) {
                conversationConfigurations.release(operation)
                if (closed) closeStorageWhenIdle() else notifyChanged()
            }
        }
    }
    internal fun freezeConversationWorkspaceOnWorker(owner: ConversationId?) =
        conversationWorkspaces.freeze(database.workspaceBinding(owner))

    private fun freezeWorkspace(token: Preparation, owner: ConversationId?): app.daiyu.android.workspace.ConversationWorkspaceRun {
        token.workspace?.let { return it }
        val raw = database.workspaceBinding(owner)
        val frozen = conversationWorkspaces.freeze(raw)
        token.workspaceBinding = raw
        token.workspace = frozen
        return frozen
    }
    private fun releaseWorkspace(token: Preparation) {
        if (!token.workspaceTransferred) {
            token.workspace?.close()
            token.workspace = null
        }
    }
    private var pendingImage:ImageSendHandle?=null
    // 系统动作的独立审批槽，普通消息发送不使用。
    private var pendingPlatformAction: ControllerPlatformActionPreparation? = null
    private var pendingPlatformToken: Preparation? = null
    @Synchronized internal fun platformActionPreparation() = pendingPlatformAction
    private var pendingShizuku:ControllerShizukuPreparation?=null
    private var pendingShizukuToken:Preparation?=null
    @Synchronized internal fun shizukuPreparation():ControllerShizukuPreparation? = pendingShizuku
    private val shizukuAccess by lazy { shizukuAuthorizationOverride ?: checkNotNull((application as? ChatApplication)?.shizuku) {
        "shizuku_application_host_required"
    } }
    // Use this app-scoped importer in the host, rather than creating another draft store instance.
    internal val imageAttachments by lazy { AndroidImageAttachments(application.contentResolver,
        app.daiyu.android.media.ImageAttachmentStore(File(application.filesDir,"media-draft-images"),
            app.daiyu.android.media.AndroidImageInspector())) }
    internal val videoAttachments by lazy {
        app.daiyu.android.media.video.AndroidVideoAttachments(application)
    }
    // One retained draft writer survives Activity recreation; message assets use the existing store.
    internal val videoHost by lazy {
        VideoChatHost(application.getSharedPreferences("video-drafts", 0), videoAttachments) { slot, key ->
            ImageChatHost.acceptMixed(this, slot, key)
        }
    }
    private val videoJournal by lazy { ControllerVideoJournal(application.getSharedPreferences("video-send-identities", 0)) }
    private val messageVideoFiles by lazy { ControllerVideoFiles(database, videoAttachments.store, messageImages, application.filesDir) }
    private val messageVideos by lazy { ControllerMessageVideos(database, videoAttachments.store, messageImages) }
    // The editor owns one unaccepted preparation; accepted upload authority follows the run.
    // Like mainRuns, this map is accessed only under the Controller monitor.
    private val videoSessions = linkedMapOf<RunId, ControllerVideoSession>()
    @Volatile private var videoUi: ControllerVideoUi? = null
    internal data class VideoSendState(val request: VideoDraftRequest, val editor: ControllerVideoEditor,
        val receipt: VideoDraftReceipt? = null, val conversation: Conversation? = null,
        val pauseControl: ComposerSendPause? = null)
    @Volatile private var pendingVideoState: VideoSendState? = null
    internal fun videoSendState(): VideoSendState? = pendingVideoState
    @Synchronized internal fun acknowledgeVideoSend(request: VideoDraftRequest) {
        if (pendingVideoState?.request === request && pendingVideoState?.receipt != null) pendingVideoState = null
    }
    private val videoConfigurationEpoch = java.util.concurrent.atomic.AtomicLong()
    private val videoRouteEpoch = java.util.concurrent.atomic.AtomicLong()
    private val videoRunEpoch = java.util.concurrent.atomic.AtomicLong()
    internal enum class VideoRouteInvalidation(val event: DiagnosticEvent) {
        UI_ATTACH(DiagnosticEvent.VIDEO_ROUTE_INVALIDATED_UI_ATTACH),
        UI_DETACH(DiagnosticEvent.VIDEO_ROUTE_INVALIDATED_UI_DETACH),
        SIDEBAR(DiagnosticEvent.VIDEO_ROUTE_INVALIDATED_SIDEBAR),
        PAGE_CHANGE(DiagnosticEvent.VIDEO_ROUTE_INVALIDATED_PAGE_CHANGE),
        EDITOR_REPLACED(DiagnosticEvent.VIDEO_ROUTE_INVALIDATED_EDITOR_REPLACED),
        DRAFT_EDIT(DiagnosticEvent.VIDEO_ROUTE_INVALIDATED_DRAFT_EDIT),
        ACTIVITY_PAUSE(DiagnosticEvent.VIDEO_ROUTE_INVALIDATED_ACTIVITY_PAUSE),
        ACTIVITY_STOP(DiagnosticEvent.VIDEO_ROUTE_INVALIDATED_ACTIVITY_STOP),
        ACTIVITY_DESTROY(DiagnosticEvent.VIDEO_ROUTE_INVALIDATED_ACTIVITY_DESTROY),
        CONFIGURATION(DiagnosticEvent.VIDEO_ROUTE_INVALIDATED_CONFIGURATION),
    }
    internal fun attachVideoUi(ui: ControllerVideoUi) {
        invalidateVideo(source = VideoRouteInvalidation.UI_ATTACH)
        videoUi = ui
    }
    internal fun detachVideoUi(ui: ControllerVideoUi) {
        if (videoUi === ui) { invalidateVideo(source = VideoRouteInvalidation.UI_DETACH); videoUi = null }
    }
    internal fun ownsVideoUi(ui: ControllerVideoUi): Boolean = videoUi === ui
    internal fun invalidateVideo(expectedUi: ControllerVideoUi? = null, source: VideoRouteInvalidation? = null) {
        if (expectedUi != null && videoUi !== expectedUi) return
        val token = synchronized(this) {
            val previousEpoch = videoRouteEpoch.getAndIncrement()
            preparation?.takeIf { it.videoRouteEpoch == previousEpoch }?.videoRouteInvalidation = source
            preparation?.takeIf { it.videoRequired && !it.videoCommitted }?.also {
                it.revoke(PreparationRevocation.VIDEO_ROUTE)
                it.video?.revoke()
            }
        }
        token?.cancellation?.cancel()
    }
    private fun invalidateVideoConfiguration() {
        // Configuration invalidates real POST permits. In contrast, opening the sidebar,
        // replacing an editor or detaching its UI does not revoke an accepted run.
        val lifetimes = synchronized(this) {
            preparation?.video?.revoke()
            videoSessions.values.mapNotNull { session ->
                session.revoke()
                runFor(session.assistant)
            }.also { videoConfigurationEpoch.incrementAndGet() }
        }
        invalidateVideo(source = VideoRouteInvalidation.CONFIGURATION)
        lifetimes.forEach(::stopRun)
        revokeImageProvider()
    }
    private var videoReaders = 0
    internal fun recoverVideos(complete: () -> Unit = {}) {
        val pending = videoHost.pendingRecovery()
        if (pending.isEmpty()) { complete(); return }
        synchronized(this) { if (closed) return; videoReaders++ }
        try { executor.execute {
            val receipts = pending.map { videoJournal.recover(it, database) }
            handler.post {
                try { receipts.forEach(videoHost::settle); complete() }
                finally { synchronized(this) { videoReaders--; if (closed) closeStorageWhenIdle() } }
            }
        } } catch (_: java.util.concurrent.RejectedExecutionException) {
            synchronized(this) { videoReaders--; if (closed) closeStorageWhenIdle() }
        }
    }
    internal fun sendVideos(conversation: Conversation?, request: VideoDraftRequest,
        editor: ControllerVideoEditor, complete: (VideoDraftReceipt, Conversation?) -> Unit): Boolean =
        sendVideos(conversation, request, editor, {}, complete = complete)

    internal fun sendVideos(conversation: Conversation?, request: VideoDraftRequest,
        editor: ControllerVideoEditor, onPreparedUser: (MessageId) -> Unit,
        pauseControl: ComposerSendPause? = null, complete: (VideoDraftReceipt, Conversation?) -> Unit): Boolean {
        val ui = videoUi ?: return false
        if (Looper.myLooper() != Looper.getMainLooper() || ui.editor() != editor || !editor.visible ||
            editor.conversation != request.conversation || editor.text != request.text ||
            conversation?.id?.value != request.conversation) return false
        val token = synchronized(this) {
            if (!parallelTextAvailable(conversation?.id) || pendingTextState != null || pendingVideoState != null) return false
            reservePreparation(conversation?.id).also {
                it.videoRequired = true; it.videoEditor = editor; it.composerSendPause = pauseControl
                pendingVideoState = VideoSendState(request, editor, pauseControl = pauseControl)
            }
        }
        val attempt = try {
            // This entry already owns the main thread. Bind the presentation identity before
            // dispatch, so starting a send never depends on a timed worker-to-main round trip.
            ControllerVideoAttempt(request, videoJournal).also { onPreparedUser(it.userId) }
        } catch (_: Exception) {
            synchronized(this) { if (pendingVideoState?.request === request) pendingVideoState = null }
            finishPreparation(token)
            return false
        }
        try { executor.execute {
            val result = try {
                val replay = attempt.reserve(database)
                if (replay != null) replay else {
                    val stage = if (request.images == null) RuntimeDiagnostics.Stage.VIDEO_SEND_PREPARE
                        else RuntimeDiagnostics.Stage.MIXED_SEND_PREPARE
                    RuntimeDiagnostics.measure(stage, revision = request.revision,
                        size = request.videos.size.toLong() + (request.images?.images?.size ?: 0)) {
                        sendPrepared(token, conversation, request.text, expectedDraftText = request.text, videoAttempt = attempt)
                        token.videoReceipt ?: attempt.reject()
                    }
                }
            } catch (_: Exception) {
                token.videoReceipt ?: attempt.reject()
            }
            synchronized(this) {
                if (pendingVideoState?.request === request) pendingVideoState = pendingVideoState?.copy(
                    receipt = result, conversation = attempt.acceptedConversation)
            }
            finishPreparation(token)
            handler.post { try { complete(result, attempt.acceptedConversation) } catch (_: Exception) { } }
        } } catch (_: java.util.concurrent.RejectedExecutionException) {
            synchronized(this) { if (pendingVideoState?.request === request) pendingVideoState = null }
            finishPreparation(token); return false
        }
        return true
    }
    internal var screenScreenshotRevision by mutableLongStateOf(0L)
        private set
    private val screenToolImages by lazy { app.daiyu.android.media.ScreenToolImageStore(File(application.filesDir, "media-screen-images")) }
    private fun screenSessionContext(conversation: ConversationId, run: String? = null) = SessionGatewayContext(conversation) { call, receipt ->
        screenToolImages.read(conversation.value, call, receipt, run)
    }
    private val messageImageAssets by lazy { MessageImageAssetStore(File(application.filesDir,"media-message-images")) }
    private val messageImages by lazy { ControllerMessageImages(database,messageImageAssets) }
    private val imageJournal by lazy { application.getSharedPreferences("image-send-identities",0) }
    private var imageProvider:ProviderSnapshot?=null
    private var imageProviderConfiguration: ProviderRunConfiguration? = null
    private var messageActionReaders = 0
    private var imageReaders=0

    // One fixed application DB/account, not a resolver of whichever account is active later.
    @Volatile private var generationScope: String? = null
    private var generationResources: ControllerGenerationResources? = null
    // Deletion also works before any generation settings/resource exists. These in-memory
    // seals are inherited by the first (and only) resource, never cleared by a later import.
    private val generationConversationPublicationSeals = mutableSetOf<String>()
    private val generationRunPublicationSeals = mutableSetOf<Pair<String, String>>()
    // The only Resources constructor in the parent. Never reset this on stop, import, deletion
    // or reader close: its permanent owner gates belong to this actual account/DB lifetime.
    @Synchronized private fun retainGenerationResources(accountScope: String): ControllerGenerationResources {
        check(generationScope == null || generationScope == accountScope) { "generation_account_changed" }
        generationScope = accountScope
        return generationResources ?: ControllerGenerationResources(accountScope,
            { database.writableDatabase }, { generationScope },
            File(application.filesDir, "media-message-generation"),
            downloadTransport = GenerationPublicNetworkHttp()).also { retained ->
            generationResources = retained
            // No existing gates/publications exist in a newly constructed resource, so these
            // seals need no wait. Every future fence inherits them before it can be returned.
            generationConversationPublicationSeals.forEach { retained.sealConversationPublicationAdmission(it) }
            generationRunPublicationSeals.forEach { (conversation, run) -> retained.sealRunPublicationAdmission(conversation, run) }
        }
    }
    private val generationCleanup = ControllerGenerationCleanupQueue(workers = 2, capacity = 8)
    private var generationEntry: GenerationEntry? = null
    private var generationPreparation: Preparation? = null
    private var generationReaders = 0

    internal class GenerationEntry internal constructor(
        val conversation: Conversation?, val editorGeneration: Long,
        val initialEditor: GenerationEditorSnapshot, val identity: GenerationPreparationIdentity,
        val settings: GenerationSettingsSnapshot,
    ) {
        lateinit var handoff: GenerationConfirmationHandoff
        var session: ControllerGenerationSession? = null
        var submitted = false
        var abandoned = false
        var runner: ChatRunner? = null
        var catalog: RunCatalogTools? = null
        val persistenceDone = CountDownLatch(1)
        val runnerDone = CountDownLatch(1)
    }

    @Synchronized internal fun currentGenerationEntry(): GenerationEntry? = generationEntry
    @Synchronized internal fun generationSubmissionPending(): Boolean = generationEntry?.submitted == true

    /** Worker-only settings load. The reservation spans the form, approval and physical drain. */
    internal fun prepareGeneration(conversation: Conversation?, editorGeneration: Long,
        editor: GenerationEditorSnapshot): GenerationEntry? {
        check(Looper.myLooper() != Looper.getMainLooper())
        val reserved = synchronized(this) {
            if (!idleAvailable() ||
                (conversation != null && conversation.id.value in generationConversationPublicationSeals) ||
                editor.text.isBlank() || editor.attachmentIds.isNotEmpty()) return null
            reservePreparation(conversation?.id).also { generationPreparation = it }
        }
        return try {
            val snapshot = GenerationSettingsStore(application).loadSnapshot()
            synchronized(this) {
                check(!preparationCancelled(reserved))
                retainGenerationResources(snapshot.accountScope)
                val identity = GenerationPreparationIdentity(snapshot.accountScope,
                    conversation?.id ?: ConversationId(UUID.randomUUID().toString()),
                    RunId(UUID.randomUUID().toString()), MessageId(UUID.randomUUID().toString()))
                GenerationEntry(conversation, editorGeneration, editor, identity, snapshot).also { entry ->
                    entry.handoff = GenerationConfirmationHandoff { abandonGeneration(entry) }
                    generationEntry = entry
                }
            }
        } catch (_: Exception) {
            synchronized(this) { generationPreparation = null }
            finishPreparation(reserved)
            problem = "生成配置不可用或已变化，请重新保存"
            notifyChanged(); null
        }
    }

    private fun generationSession(entry: GenerationEntry): ControllerGenerationSession = synchronized(this) {
        entry.session ?: ControllerGenerationSession(checkNotNull(entry.handoff.token),
            parentStop = { stopGenerationParent(entry) }, parentDrain = { timeout ->
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeout)
            fun await(latch: CountDownLatch): Boolean = latch.await(
                (deadline - System.nanoTime()).coerceAtLeast(0), TimeUnit.NANOSECONDS)
            if (!await(entry.persistenceDone) || !await(entry.runnerDone))
                GenerationToolsCloseResult.Unknown("generation_parent_runner_not_drained")
            else {
                val drained = CountDownLatch(1)
                var result: RunCatalogCloseResult? = null
                val catalog = entry.catalog
                if (catalog == null) GenerationToolsCloseResult.Drained else {
                    catalog.closeWithResult { result = it; drained.countDown() }
                    if (await(drained) && result == RunCatalogCloseResult.Drained)
                        GenerationToolsCloseResult.Drained
                    else GenerationToolsCloseResult.Unknown("generation_parent_catalog_not_drained")
                }
            }
        }, originalEditor = entry.initialEditor).also { entry.session = it }
    }

    private fun stopGenerationParent(entry: GenerationEntry) {
        val lifetime = synchronized(this) {
            mainRuns.values.firstOrNull { it.runner === entry.runner }?.also { fenceRun(it) }
        }
        lifetime?.let(::refreshBalancesAfterStreaming)
        entry.runner?.stop()
        entry.catalog?.close()
        if (lifetime != null) handler.post { synchronized(this) { cleanupRun(lifetime) } }
    }

    internal fun abandonGeneration(entry: GenerationEntry) {
        val reserved = synchronized(this) {
            if (generationEntry !== entry || entry.submitted || entry.abandoned) return
            entry.abandoned = true
            generationPreparation.also { generationPreparation = null }
        }
        if (entry.handoff.token == null) {
            synchronized(this) { if (generationEntry === entry) generationEntry = null }
        } else {
            val session = generationSession(entry)
            session.recordPersistence(entry.identity, GenerationPersistenceReceipt.Rejected)
            entry.persistenceDone.countDown(); entry.runnerDone.countDown()
            scheduleGenerationCleanup(entry)
        }
        reserved?.let(::finishPreparation)
    }

    /** Invoked ONLY by GenerationApprovalHost's exact paid-confirmation handoff. */
    internal fun sendGeneration(entry: GenerationEntry, current: GenerationEditorSnapshot): Boolean {
        val reserved = synchronized(this) {
            val confirmed = entry.handoff.token ?: return false
            if (generationEntry !== entry || entry.submitted || entry.abandoned || closed ||
                confirmed.preview.identity != entry.identity || !confirmed.preview.editor.matches(current) ||
                entry.initialEditor.text != current.text || entry.initialEditor.attachmentIds.isNotEmpty()) return false
            // These are immutable GENERATION form inputs, not ordinary chat draft attachments.
            // Keep the draft prohibition above and require exact ordered, role-bound input IDs.
            val batches = confirmed.preview.config.batches
            if (batches.any { batch -> batch.items.any {
                    !GenerationFormInputs.supported(batch.protocol, it.references, it.mask)
                } } || current.attachmentIds != batches.flatMap { batch -> batch.items.flatMap {
                    GenerationFormInputs.ids(it.references, it.mask)
                } }) return false
            if (!confirmed.preview.config.batches.all { batch -> entry.settings.profiles.any { profile ->
                    profile.freeze(batch.id, batch.items).fingerprint == batch.fingerprint
                } }) return false
            checkNotNull(generationPreparation).also { entry.submitted = true }
        }
        val session = generationSession(entry)
        try { executor.execute {
            try {
                // Compare saved configuration on the worker before any preparation or model work.
                val latest = GenerationSettingsStore(application).loadSnapshot()
                check(latest.accountScope == entry.settings.accountScope && latest.revision == entry.settings.revision)
                sendPrepared(reserved, entry.conversation, current.text,
                    expectedDraftText = current.text, generation = entry)
            } catch (_: Exception) {
                problem = "生成配置或发送准备已变化"
            } finally {
                if (session.persistenceReceipt == null) session.recordPersistence(entry.identity,
                    if (reserved.persistenceUnconfirmed) GenerationPersistenceReceipt.Unknown
                    else GenerationPersistenceReceipt.Rejected)
                entry.persistenceDone.countDown()
                if (entry.runner == null) entry.runnerDone.countDown()
                synchronized(this) { if (generationPreparation === reserved) generationPreparation = null }
                finishPreparation(reserved)
                if (entry.runner == null) scheduleGenerationCleanup(entry)
                notifyChanged()
            }
        } } catch (_: java.util.concurrent.RejectedExecutionException) {
            session.recordPersistence(entry.identity, GenerationPersistenceReceipt.Rejected)
            entry.persistenceDone.countDown(); entry.runnerDone.countDown()
            synchronized(this) { generationPreparation = null }
            finishPreparation(reserved); scheduleGenerationCleanup(entry); return false
        }
        return true
    }

    internal data class GenerationReceiptNotice(
        val entry: GenerationEntry,
        val identity: GenerationPreparationIdentity,
        val receipt: GenerationPersistenceReceipt.Accepted,
    )

    @Synchronized internal fun pendingGenerationReceiptNotice(): GenerationReceiptNotice? {
        val entry = generationEntry?.takeIf { it.submitted } ?: return null
        val receipt = entry.session?.pendingAcceptedReceipt ?: return null
        return GenerationReceiptNotice(entry, entry.identity, receipt)
    }

    @Synchronized internal fun acknowledgeGenerationReceipt(notice: GenerationReceiptNotice): Boolean {
        val entry = generationEntry ?: return false
        if (entry !== notice.entry || !entry.submitted || notice.identity != entry.identity ||
            entry.session?.acknowledgeAccepted(notice.identity, notice.receipt) != true) return false
        generationCleanupChanged(entry)
        return true
    }

    /** UI CAS and session receipt consumption share this monitor. Never consumes a newer editor. */
    @Synchronized internal fun consumeGenerationReceipt(entry: GenerationEntry, editorGeneration: Long,
        current: GenerationEditorSnapshot, consume: (Conversation) -> Unit): Boolean {
        if (generationEntry !== entry || editorGeneration != entry.editorGeneration) return false
        val receipt = entry.session?.consumeAcceptedForOriginalEditor(entry.initialEditor, current, entry.identity) ?: return false
        consume(receipt.conversation)
        generationCleanupChanged(entry)
        return true
    }

    private fun scheduleGenerationCleanup(entry: GenerationEntry) {
        val session = entry.session ?: return
        session.revokeAdmission()
        if (!generationCleanup.offer(session) {
            handler.post { synchronized(this) { generationCleanupChanged(entry) } }
        }) {
            // Rejection does not run close on the caller and cannot discard the reservation.
            handler.postDelayed({ scheduleGenerationCleanup(entry) }, 100)
        }
    }

    // The queue callback observes a published result AFTER the real worker exits its marker.
    private fun generationCleanupChanged(entry: GenerationEntry) {
        if (generationEntry !== entry) return
        val session = entry.session ?: return
        if (session.canRetire) {
            generationEntry = null
            if (closed) closeStorageWhenIdle() else notifyChanged()
        } else if (session.closeResult is GenerationToolsCloseResult.Unknown ||
            session.persistenceReceipt === GenerationPersistenceReceipt.Unknown) {
            problem = "生成保存或清理结果未确认"
            notifyChanged()
        } else if (session.closeResult == GenerationToolsCloseResult.Drained &&
            session.persistenceReceipt is GenerationPersistenceReceipt.Accepted) {
            problem = "消息已保存，原编辑器确认未匹配"
            notifyChanged()
        }
        // Accepted without a matching editor remains retained; reopening history is not a receipt.

    }

    internal data class GenerationAssetDisplay(val metadata: ControllerGenerationOutputMetadata,
        val thumbnail: android.graphics.Bitmap?, val binding: GenerationAttemptBinding? = null, val itemId: String = "")
    private val generationOutputReaders = linkedMapOf<String, ControllerGenerationOutputReader>()
    private val generationOutputConversations = mutableMapOf<String, String>()

    /** Same account and owner reuse one read fence. Only the controller worker touches this map. */
    internal fun loadGenerationOutputs(conversation: ConversationId, forBinding: GenerationAttemptBinding? = null,
        complete: (List<GenerationAssetDisplay>?) -> Unit): Boolean {
        synchronized(this) {
            if (closed || !ready || dataBusy) return false
            generationReaders++
        }
        try { executor.execute {
            val result = runCatching {
                synchronized(this) {
                    check(conversation.value !in generationConversationPublicationSeals)
                }
                val scope = GenerationSettingsStore(application).readAccountScope()
                    ?: return@runCatching emptyList<GenerationAssetDisplay>()
                val retained = retainGenerationResources(scope)
                val displays = mutableListOf<GenerationAssetDisplay>()
                // Materialize scalars and CLOSE the SQL cursor before any owner/file gate read.
                // Side table is authoritative, including registered outputs beside central UNKNOWN.
                check(forBinding == null || forBinding.conversationId == conversation.value)
                val selection = if (forBinding == null) "" else " AND assistant_id=? AND run_id=? AND tool_call_id=? AND tool_name=?"
                val selectionArgs = if (forBinding == null) arrayOf(scope, conversation.value) else arrayOf(scope,
                    conversation.value, forBinding.assistantMessageId, forBinding.runId, forBinding.toolCallId, forBinding.toolName)
                val selected = retained.database().rawQuery("SELECT operation_id,item_id,output_index,fingerprint,protocol," +
                    "assistant_id,run_id,tool_call_id,tool_name FROM generation_outputs " +
                    "WHERE account_scope=? AND conversation_id=?" + selection + " ORDER BY rowid DESC LIMIT 32",
                    selectionArgs).use { rows ->
                    val result = mutableListOf<Triple<GenerationAttemptBinding, GenerationAttempt, Int>>()
                    while (rows.moveToNext()) {
                        val binding = GenerationAttemptBinding(conversation.value, rows.getString(5),
                            rows.getString(6), rows.getString(7), rows.getString(8))
                        val attempt = GenerationAttempt(GenerationIdentity(rows.getString(0), rows.getString(1)),
                            rows.getString(3), GenerationProtocol.valueOf(rows.getString(4)))
                        result.add(Triple(binding, attempt, rows.getInt(2)))
                    }
                    result
                }
                selected.forEach { (binding, attempt, index) ->
                    val reader = generationOutputReader(scope, binding)
                    val metadata = reader.metadata(attempt, index) ?: return@forEach
                    val thumbnail = if (metadata.kind == GenerationKind.IMAGE) {
                        // Decode bounded display pixels, not a rewritten/published original.
                        reader.openOriginal(attempt, index)?.use { stream ->
                            android.graphics.BitmapFactory.decodeStream(stream, null,
                                android.graphics.BitmapFactory.Options().apply {
                                    inSampleSize = Integer.highestOneBit(
                                        (maxOf(metadata.width, metadata.height) / 512).coerceAtLeast(1))
                                })
                        }
                    } else {
                        // Authenticate the real video descriptor too; external file/URL exposure is denied.
                        reader.openOriginal(attempt, index)?.use { it.read() }
                        null
                    }
                    displays.add(GenerationAssetDisplay(metadata, thumbnail, binding, attempt.identity.itemId))
                }
                displays.toList()
            }.getOrNull()
            handler.post {
                synchronized(this) {
                    generationReaders--
                    if (closed) closeStorageWhenIdle()
                }
                complete(result)
            }
        } } catch (_: java.util.concurrent.RejectedExecutionException) {
            synchronized(this) { generationReaders-- }; return false
        }
        return true
    }

    /** Worker-only cache admission shared by history and complete backup. Both indexes are
     * installed together; delete/close can therefore find every backup-created reader too.
     * The monitor protects only the memory seal check, never openOutputs' gate/SQL validation.
     */
    private fun generationOutputReader(scope: String, binding: GenerationAttemptBinding): ControllerGenerationOutputReader {
        check(Looper.myLooper() != Looper.getMainLooper())
        synchronized(this) { check(binding.conversationId !in generationConversationPublicationSeals) }
        val retained = retainGenerationResources(scope)
        val key = scope + ":" + binding.operationId
        val reader = generationOutputReaders.getOrPut(key) {
            retained.openOutputs(GenerationAssetOwner(scope, binding))
        }
        generationOutputConversations[key] = binding.conversationId
        return reader
    }

    private fun readGenerationBackup(reference: app.daiyu.android.storage.GenerationOutputReference): ByteArray {
        check(Looper.myLooper() != Looper.getMainLooper())
        // Current identity comes ONLY from validated local manifest metadata, never export rows
        // or loadForEditing/loadSnapshot (both decrypt credentials).
        val scope = checkNotNull(GenerationSettingsStore(application).readAccountScope())
        check(scope == reference.accountScope) { "generation_account_changed" }
        val binding = GenerationAttemptBinding(reference.conversationId, reference.assistantMessageId,
            reference.runId, reference.toolCallId, reference.toolName)
        check(binding.operationId == reference.identity.operationId)
        return generationOutputReader(scope, binding).readBackup(reference)
    }

    /** Exact, read-only originals; never converts imported provenance into execution authority. */
    private fun openGenerationMediaOnWorker(binding: GenerationAttemptBinding, key: GenerationMediaKey,
        active: java.util.concurrent.atomic.AtomicBoolean): GenerationMediaOriginal {
        fun authorize() {
            check(active.get())
            synchronized(this) { check(!closed && binding.conversationId !in generationConversationPublicationSeals) }
        }
        check(Looper.myLooper() != Looper.getMainLooper())
        authorize()
        fun fromBytes(metadata: ControllerGenerationOutputMetadata, bytes: ByteArray): GenerationMediaOriginal {
            authorize()
            val file = java.io.File.createTempFile("generation-view-", ".media", application.cacheDir)
            try {
                java.io.FileOutputStream(file).use { it.write(bytes) }
                authorize()
                return GenerationMediaOriginal(metadata, java.io.FileInputStream(file), active)
            } finally { file.delete() }
        }
        return when (key.source) {
            "live" -> {
                val scope = checkNotNull(GenerationSettingsStore(application).readAccountScope())
                val retained = retainGenerationResources(scope)
                val attempt = retained.database().rawQuery(
                    "SELECT fingerprint,protocol FROM generation_outputs WHERE account_scope=? AND conversation_id=? " +
                        "AND assistant_id=? AND run_id=? AND tool_call_id=? AND tool_name=? AND item_id=? AND output_index=?",
                    arrayOf(scope, binding.conversationId, binding.assistantMessageId, binding.runId, binding.toolCallId,
                        binding.toolName, key.itemId, key.outputIndex.toString())).use { rows ->
                    check(rows.moveToFirst())
                    val value = GenerationAttempt(binding.identity(key.itemId), rows.getString(0), GenerationProtocol.valueOf(rows.getString(1)))
                    check(!rows.moveToNext())
                    value
                }
                val reader = generationOutputReader(scope, binding)
                val metadata = checkNotNull(reader.metadata(attempt, key.outputIndex))
                val stream = checkNotNull(reader.openOriginal(attempt, key.outputIndex))
                try { authorize(); GenerationMediaOriginal(metadata, stream, active) }
                catch (failure: Exception) { stream.close(); throw failure }
            }
            "history" -> {
                val history = checkNotNull(neutralBackup.historicalGenerationOutputs(ConversationId(binding.conversationId)).singleOrNull {
                    it.conversationId == binding.conversationId && it.assistantMessageId == binding.assistantMessageId &&
                        it.runId == binding.runId && it.toolCallId == binding.toolCallId && it.source.toolName == binding.toolName &&
                        it.identity.itemId == key.itemId && it.outputIndex == key.outputIndex
                })
                val bytes = neutralBackup.historicalGenerationOriginal(history)
                fromBytes(ControllerGenerationOutputMetadata(history.outputIndex, history.kind, history.mimeType,
                    history.bytes, history.width, history.height, history.durationMs), bytes)
            }
            "static" -> {
                val output = checkNotNull(neutralBackup.staticGenerationOutputs(ConversationId(binding.conversationId)).singleOrNull {
                    val target = it.destination
                    target.conversationId == binding.conversationId && target.assistantMessageId == binding.assistantMessageId &&
                        target.runId == binding.runId && target.toolCallId == binding.toolCallId && target.toolName == binding.toolName &&
                        it.source.itemId == key.itemId && it.source.outputIndex == key.outputIndex
                })
                val bytes = neutralBackup.staticGenerationOriginal(output)
                val source = output.source
                fromBytes(ControllerGenerationOutputMetadata(source.outputIndex, source.kind, source.mimeType,
                    source.bytes, source.width, source.height, source.durationMs), bytes)
            }
            else -> error("generation_media_source_invalid")
        }
    }

    private fun openCardMediaOnWorker(binding: GenerationAttemptBinding, assetKey: String,
        active: java.util.concurrent.atomic.AtomicBoolean): GenerationMediaOriginal {
        if (binding.toolName !in setOf("browser_read", "browser_write"))
            return openGenerationMediaOnWorker(binding, requireNotNull(GenerationMediaKey.parse(assetKey)), active)
        check(assetKey == app.daiyu.android.media.BrowserScreenshotStore.MEDIA_KEY && active.get())
        check(Looper.myLooper() != Looper.getMainLooper())
        synchronized(this) { check(!closed && binding.conversationId !in generationConversationPublicationSeals) }
        val record = committedScreenshotOnWorker(
            app.daiyu.android.ui.screens.chat.conversation.WorkStepOwnerUi(binding.conversationId, binding.runId,
                binding.assistantMessageId), binding.toolCallId) ?: error("browser_screenshot_record_missing")
        check(record.invocation.name == binding.toolName &&
            record.disposition == app.daiyu.android.domain.runtime.ToolDisposition.SUCCEEDED &&
            org.json.JSONObject(record.invocation.arguments).optString("action") == "screenshot")
        val receipt = org.json.JSONObject(checkNotNull(record.result)).getJSONObject("screenshot_receipt")
        val bytes = app.daiyu.android.media.BrowserScreenshotStore(application.filesDir, application.cacheDir).read(
            app.daiyu.android.media.BrowserScreenshotStore.Binding(binding.conversationId, binding.assistantMessageId,
                binding.runId, binding.toolCallId, binding.toolName, record.invocation.arguments), receipt)
        check(active.get())
        val metadata = ControllerGenerationOutputMetadata(0, GenerationKind.IMAGE, "image/jpeg", bytes.size.toLong(),
            receipt.getInt("width"), receipt.getInt("height"), 0)
        val file = java.io.File.createTempFile("browser-view-", ".jpg", application.cacheDir)
        try {
            java.io.FileOutputStream(file).use { it.write(bytes) }
            check(active.get())
            return GenerationMediaOriginal(metadata, java.io.FileInputStream(file), active)
        } finally { file.delete() }
    }

    internal fun loadGenerationMediaOriginal(binding: GenerationAttemptBinding, assetKey: String,
        active: java.util.concurrent.atomic.AtomicBoolean, complete: (GenerationMediaOriginal?) -> Unit): Boolean {
        val browser = binding.toolName in setOf("browser_read", "browser_write")
        if (browser && assetKey != app.daiyu.android.media.BrowserScreenshotStore.MEDIA_KEY ||
            !browser && GenerationMediaKey.parse(assetKey) == null) return false
        synchronized(this) {
            if (closed || !ready || dataBusy || !active.get()) return false
            generationReaders++
        }
        try { executor.execute {
            val result = runCatching { openCardMediaOnWorker(binding, assetKey, active) }.getOrNull()
            handler.post {
                synchronized(this) { generationReaders--; if (closed) closeStorageWhenIdle() }
                if (!active.get()) { result?.close(); complete(null) }
                else try { complete(result) } catch (failure: Exception) { result?.close(); throw failure }
            }
        } } catch (_: java.util.concurrent.RejectedExecutionException) {
            synchronized(this) { generationReaders-- }; return false
        }
        return true
    }

    internal fun saveGenerationMediaOriginal(binding: GenerationAttemptBinding, assetKey: String, uri: Uri,
        active: java.util.concurrent.atomic.AtomicBoolean,
        resolver: android.content.ContentResolver = application.contentResolver) {
        require(uri.scheme == "content")
        dataTask(failureNotice = "原件保存未确认", work = {
            openCardMediaOnWorker(binding, assetKey, active).use { original ->
                original.requireActive()
                resolver.openOutputStream(uri, "wt")?.use { destination ->
                    val buffer = ByteArray(8192)
                    var total = 0L
                    while (true) {
                        original.requireActive()
                        val count = original.stream.read(buffer)
                        if (count < 0) break
                        destination.write(buffer, 0, count); total += count
                    }
                    original.requireActive()
                    check(total == original.metadata.bytes)
                    destination.flush()
                } ?: throw java.io.IOException("无法打开目标")
            }
            if (binding.toolName in setOf("browser_read", "browser_write")) "原件已保存" else "生成原件已保存"
        })
    }

    internal data class HistoricalGenerationAssetDisplay(
        val history: app.daiyu.android.backup.HistoricalGenerationOutput,
        val thumbnail: android.graphics.Bitmap?,
    )

    /** Imported originals have a separate read-only path. No settings/vault, retained live
     * Resources, output registration, reservation, download or restoration of authority.
     */
    internal fun loadHistoricalGenerationOutputs(conversation: ConversationId, forBinding: GenerationAttemptBinding? = null,
        complete: (List<HistoricalGenerationAssetDisplay>?) -> Unit): Boolean {
        synchronized(this) {
            if (closed || !ready || dataBusy) return false
            generationReaders++
        }
        try { executor.execute {
            val result = runCatching {
                synchronized(this) { check(conversation.value !in generationConversationPublicationSeals) }
                // Display is explicitly capped like live history; complete export is not capped.
                check(forBinding == null || forBinding.conversationId == conversation.value)
                neutralBackup.historicalGenerationOutputs(conversation).filter { history ->
                    forBinding == null || (history.conversationId == forBinding.conversationId &&
                        history.assistantMessageId == forBinding.assistantMessageId && history.runId == forBinding.runId &&
                        history.toolCallId == forBinding.toolCallId && history.source.toolName == forBinding.toolName)
                }.take(32).map { history ->
                    val bytes = neutralBackup.historicalGenerationOriginal(history)
                    val thumbnail = if (history.kind == GenerationKind.IMAGE) {
                        android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size,
                            android.graphics.BitmapFactory.Options().apply {
                                inSampleSize = Integer.highestOneBit(
                                    (maxOf(history.width, history.height) / 512).coerceAtLeast(1))
                            })
                    } else null
                    HistoricalGenerationAssetDisplay(history, thumbnail)
                }
            }.getOrNull()
            handler.post {
                synchronized(this) {
                    generationReaders--
                    if (closed) closeStorageWhenIdle()
                }
                complete(result)
            }
        } } catch (_: java.util.concurrent.RejectedExecutionException) {
            synchronized(this) { generationReaders-- }; return false
        }
        return true
    }

    internal data class StaticGenerationAssetDisplay(val output: app.daiyu.android.storage.StaticGenerationOutput,
        val thumbnail: android.graphics.Bitmap?)

    internal fun loadStaticGenerationOutputs(conversation: ConversationId, forBinding: GenerationAttemptBinding? = null,
        complete: (List<StaticGenerationAssetDisplay>?) -> Unit): Boolean {
        synchronized(this) {
            if (closed || !ready || dataBusy) return false
            generationReaders++
        }
        try { executor.execute {
            val result = runCatching {
                synchronized(this) { check(conversation.value !in generationConversationPublicationSeals) }
                check(forBinding == null || forBinding.conversationId == conversation.value)
                neutralBackup.staticGenerationOutputs(conversation).filter { output ->
                    val target = output.destination
                    forBinding == null || (target.conversationId == forBinding.conversationId &&
                        target.assistantMessageId == forBinding.assistantMessageId && target.runId == forBinding.runId &&
                        target.toolCallId == forBinding.toolCallId && target.toolName == forBinding.toolName)
                }.take(32).map { output ->
                    val source = output.source
                    val bytes = neutralBackup.staticGenerationOriginal(output)
                    val thumbnail = if (source.kind == GenerationKind.IMAGE) android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size,
                        android.graphics.BitmapFactory.Options().apply { inSampleSize = Integer.highestOneBit((maxOf(source.width, source.height) / 512).coerceAtLeast(1)) }) else null
                    StaticGenerationAssetDisplay(output, thumbnail)
                }
            }.getOrNull()
            handler.post {
                synchronized(this) { generationReaders--; if (closed) closeStorageWhenIdle() }
                complete(result)
            }
        } } catch (_: java.util.concurrent.RejectedExecutionException) {
            synchronized(this) { generationReaders-- }; return false
        }
        return true
    }

    // Process-local receipts, deliberately independent of Activity/editor leases. Record BEFORE
    // posting the completion: an obsolete host may discard UI callbacks, never this locator.
    // Activity recreation retains these via the Application controller; process death does not.
    private val pendingBranchOutcomes = mutableListOf<MessageActionResult.Unknown>()
    internal fun pendingBranchOutcome(): MessageActionResult.Unknown? = synchronized(this) {
        pendingBranchOutcomes.firstOrNull()
    }
    internal fun dismissBranchOutcome(receipt: MessageActionResult.Unknown) {
        val removed = synchronized(this) {
            val index = pendingBranchOutcomes.indexOfFirst { it === receipt }
            if (index < 0) false else { pendingBranchOutcomes.removeAt(index); true }
        }
        if (removed) notifyChanged()
    }

    /** A read-only inspection of the T1 locator. Absence is NOT permission to repeat the branch. */
    internal fun inspectBranch(locator: app.daiyu.android.context.BranchLocator, complete: (Boolean) -> Unit): Boolean {
        synchronized(this) { if (closed || !ready || dataBusy) return false; generationReaders++ }
        try { executor.execute {
            val verified = runCatching {
                check(conversationExists(locator.conversationId))
                DatabaseTransactions { database.writableDatabase }.run { db ->
                    check(db.rawQuery("SELECT 1 FROM context_branches WHERE conversation_id=?", arrayOf(locator.conversationId.value)).use { it.moveToFirst() })
                    val messages = ContextService.read(db, locator.conversationId)
                    check(messages.isNotEmpty() && messages.all { it.status == RunStatus.COMPLETED })
                }
                val outputs = neutralBackup.staticGenerationOutputs(locator.conversationId)
                check(outputs.map { it.identity }.toSet() == locator.staticIdentities.toSet())
                outputs.forEach { neutralBackup.staticGenerationOriginal(it) }
                true
            }.getOrDefault(false)
            handler.post {
                synchronized(this) { generationReaders--; if (closed) closeStorageWhenIdle() }
                complete(verified)
            }
        } } catch (_: java.util.concurrent.RejectedExecutionException) {
            synchronized(this) { generationReaders-- }; return false
        }
        return true
    }

    internal fun saveStaticGenerationOriginal(output: app.daiyu.android.storage.StaticGenerationOutput, uri: Uri,
        visitActive: java.util.concurrent.atomic.AtomicBoolean,
        resolver: android.content.ContentResolver = application.contentResolver) {
        require(uri.scheme == "content") { "请选择文档目标" }
        dataTask(failureNotice = "静态原件保存未确认", work = {
            fun authorize() {
                check(visitActive.get()) { "原会话访问已失效" }
                synchronized(this) { check(!closed && output.destination.conversationId !in generationConversationPublicationSeals) }
            }
            authorize()
            val bytes = neutralBackup.staticGenerationOriginal(output)
            authorize()
            resolver.openOutputStream(uri, "wt")?.use { destination ->
                var offset = 0
                while (offset < bytes.size) {
                    authorize(); val count = minOf(8192, bytes.size - offset)
                    destination.write(bytes, offset, count); offset += count
                }
                destination.flush()
            } ?: throw java.io.IOException("无法打开目标")
            "静态生成原件已保存"
        })
    }

    internal val browserDownloads = app.daiyu.android.browser.download.BrowserDownloadShelf()

    internal fun completedBrowserDownloads(conversation: ConversationId) = browserDownloads.list(conversation.value)

    /** Save is a separate UI action, not fetch approval or publication. The resolver receives
     * only the user-selected content URI; no SAF-to-host-path translation is attempted.
     */
    internal fun saveBrowserDownload(conversation: ConversationId,
        reference: app.daiyu.android.browser.download.BrowserCompletedDownload, uri: Uri,
        assertUiOwner: () -> Unit,
        resolver: android.content.ContentResolver = application.contentResolver) {
        require(uri.scheme == "content") { "请选择文档目标" }
        browserDownloads.assertOwned(conversation.value, reference)
        assertUiOwner()
        dataTask(failureNotice = "浏览器原件保存失败", work = {
            check(conversationExists(conversation)) { "原会话已不存在" }
            reference.saveOriginal(openDestination = {
                resolver.openOutputStream(uri, "wt") ?: throw java.io.IOException("无法打开目标")
            }, assertOwner = {
                synchronized(this) { check(!closed) { "保存宿主已关闭" } }
                browserDownloads.assertOwned(conversation.value, reference)
                assertUiOwner()
            })
            "浏览器原件已保存；原字节及 SHA-256 校验通过"
        })
    }

    /** Explicit user-selected destination only. Revalidates the backup-owned reference and
     * exact hash-addressed original; never exports a private path or an execution capability.
     */
    internal fun saveHistoricalGenerationOriginal(history: app.daiyu.android.backup.HistoricalGenerationOutput,
        uri: Uri, resolver: android.content.ContentResolver = application.contentResolver) {
        dataTask(failureNotice = "历史原件保存失败", work = {
            synchronized(this) { check(history.conversationId !in generationConversationPublicationSeals) }
            val bytes = neutralBackup.historicalGenerationOriginal(history)
            resolver.openOutputStream(uri, "wt")?.use { it.write(bytes) }
                ?: throw java.io.IOException("无法打开目标")
            "历史生成原件已保存"
        })
    }

    /** Worker-only LOCAL reader cleanup. This is not a publication barrier or a history seal. */
    private fun closeGenerationOutputReaders(owners: Set<String>? = null) {
        check(Looper.myLooper() != Looper.getMainLooper())
        val keys = generationOutputConversations.filterValues { owners == null || it in owners }.keys.toList()
        val readers = keys.mapNotNull { key ->
            generationOutputConversations.remove(key)
            generationOutputReaders.remove(key)
        }
        readers.forEach { it.close() }
    }

    /** Worker-thread only. Preview gets read authority, never draft mutation or a raw URI. */
    internal fun messageImageResolver(conversation:ConversationId):app.daiyu.android.media.MessageImageResolver {
        val scoped=messageImages.resolver(conversation)
        return object : app.daiyu.android.media.MessageImageResolver {
            override fun read(owner:app.daiyu.android.media.MessageImageOwner,
                reference:app.daiyu.android.media.MessageImageReference):ByteArray =
                imageRead {scoped.read(owner,reference)}
            override fun freeze(owner:app.daiyu.android.media.MessageImageOwner,
                references:List<app.daiyu.android.media.MessageImageReference>, imageInputSupported:Boolean,
                isCancelled:()->Boolean):List<app.daiyu.android.media.FrozenImageAttachment> =
                imageRead {scoped.freeze(owner,references,imageInputSupported,isCancelled)}
        }
    }
    internal fun messageMediaProjection(conversation: ConversationId,
        owners: Set<String>? = null, cancelled: () -> Boolean): ControllerMessageMediaSnapshot = imageRead {
        val media = ControllerMessageMedia(database, videoAttachments.store)
        val probe = app.daiyu.android.diagnostics.RuntimeDiagnostics.checkpointPressure?.visitProbe
        if (probe == null) media.capture(conversation, owners, cancelled)
        else probe.during(app.daiyu.android.diagnostics.CheckpointPressure.VisitProbe.Work.GALLERY) {
            media.capture(conversation, owners, cancelled)
        }
    }

    internal fun openMessageVideoOriginal(conversation: ConversationId,
        binding: MessageMediaVideoBinding, cancelled: () -> Boolean): java.io.FileInputStream = imageRead {
        ControllerMessageMedia(database, videoAttachments.store).openOriginal(conversation, binding, cancelled)
    }

    private val messageImageThumbnails by lazy {
        app.daiyu.android.media.video.VideoThumbnailCache(File(application.cacheDir, "message-image-thumbnails-v1"))
    }

    internal fun messageImageThumbnail(conversation: ConversationId, owner: app.daiyu.android.media.MessageImageOwner,
        reference: app.daiyu.android.media.MessageImageReference, edge: Int, cancelled: () -> Boolean): android.graphics.Bitmap = imageRead {
        require(owner == reference.owner && owner.conversationId == conversation.value)
        val key = app.daiyu.android.media.imageDigest((reference.toJson() + ":$edge").toByteArray(Charsets.UTF_8))
        messageImageThumbnails.loadDerivative(key, edge, cancelled) {
            app.daiyu.android.media.AndroidMessageImagePreviews(messageImageResolver(conversation)).decodePreview(owner, reference, edge)
        }
    }

    private val messageVideoCovers by lazy {
        app.daiyu.android.media.video.VideoThumbnailCache(File(application.cacheDir, "message-video-covers-v1"))
    }

    internal fun messageVideoThumbnail(conversation: ConversationId,
        video: app.daiyu.android.ui.screens.chat.conversation.MessageVideoUi, edge: Int,
        cancelled: () -> Boolean): android.graphics.Bitmap = imageRead {
        require(video.expectedOwner.conversationId == conversation.value && video.expectedOwner == video.reference.owner)
        messageVideoCovers.load(video.reference, edge, cancelled) {
            val media = ControllerMessageMedia(database, videoAttachments.store)
            val probe = app.daiyu.android.diagnostics.RuntimeDiagnostics.checkpointPressure?.visitProbe
            val original = if (probe == null) media.openOriginal(conversation, video, cancelled)
                else probe.during(app.daiyu.android.diagnostics.CheckpointPressure.VisitProbe.Work.VIDEO_OPEN) {
                    media.openOriginal(conversation, video, cancelled)
                }
            original.use { stream ->
                if (probe == null) app.daiyu.android.media.video.VideoCoverDecoder.decode(stream, video.reference, edge, cancelled)
                else probe.during(app.daiyu.android.diagnostics.CheckpointPressure.VisitProbe.Work.VIDEO_DECODE) {
                    app.daiyu.android.media.video.VideoCoverDecoder.decode(stream, video.reference, edge, cancelled)
                }
            }
        }
    }

    private fun <T> imageRead(work:()->T):T {
        check(Looper.myLooper()!=Looper.getMainLooper()) {"image_read_requires_worker"}
        synchronized(this) {check(!closed && ready && !recoveryFailed);imageReaders++}
        try {return work()} finally {synchronized(this) {
            imageReaders--
            if(closed) closeStorageWhenIdle()
        }}
    }

    @Synchronized internal fun revokeImageProvider() {
        imageProvider = null; imageProviderConfiguration = null
    }
    private var recoveryFailed=false
    private var runtimeStore:SQLiteRuntimeStore?=null
    private var childSupervisor:app.daiyu.android.domain.delegation.RetainedChildTasks?=null
    private val childRequestHistory = app.daiyu.android.domain.delegation.ChildRequestHistory()
    private val childTaskDiagnostics = app.daiyu.android.domain.delegation.ChildTaskDiagnostics { event ->
        childRequestHistory.record(event)
        RuntimeDiagnostics.childTask(event)
        if (event.phase == app.daiyu.android.domain.delegation.ChildTaskDiagnosticPhase.REQUEST_SENT) notifyChanged()
    }
    private val backgroundRuns=linkedMapOf<RunId,RunChildTasks>()
    private fun childRecoveryPort(provider: ProviderSnapshot, port: ModelPort,
        settings: app.daiyu.android.model.reconnect.ReconnectSettings): ModelPort {
        // Child stores are not atomic response-cursor stores. Never enable background POST here.
        val reconnect = app.daiyu.android.model.reconnect.FrozenReconnectAdapter.freeze(settings, provider.protocol)
        val policy = reconnect.runnerPolicy().copy(failures = setOf(
            app.daiyu.android.domain.ModelFailure.NETWORK, app.daiyu.android.domain.ModelFailure.TIMEOUT,
            app.daiyu.android.domain.ModelFailure.SERVER, app.daiyu.android.domain.ModelFailure.RATE_LIMIT),
            retryHttpForbidden = false, repairRejectedEncryptedReasoning = false)
        return app.daiyu.android.domain.delegation.ChildRecoveryPort(port, policy)
    }
    private inner class ChildRunModelFactory(val systemPrompt: String,
        private val create: (ProviderSnapshot) -> ModelPort) : (ProviderSnapshot) -> ModelPort {
        private val settings = runCatching { reconnectSettings.snapshot() }.getOrNull()
        override fun invoke(snapshot: ProviderSnapshot): ModelPort {
            val port = create(snapshot)
            return settings?.let { childRecoveryPort(snapshot, port, it) } ?: port
        }
    }
    private val childRunFactories = linkedMapOf<RunId, ChildRunModelFactory>()
    private var childCommandReaders=0
    private var childrenClosing=false
    private var childrenClosed=false
    private var questionStore:PrivateQuestionStore?=null
    private val closeDone=CountDownLatch(1)
    private var closingStorage=false
    internal class ChildPauseCapture(val tasks: RunChildTasks,
        val group: app.daiyu.android.domain.delegation.ChildTaskPauseGroup)
    internal class ChildStopChoice internal constructor(val owner: Message, internal val capture: ChildPauseCapture?,
        internal val browser: List<Pair<ControllerChildBrowserPlan, Long>> = emptyList(),
        val hasRunningChildren: Boolean)
    private val childStopChoices = java.util.ArrayDeque<ChildStopChoice>()
    @Synchronized internal fun childStopChoice(): ChildStopChoice? = childStopChoices.peekFirst()
    internal fun finishChildStopChoice(choice: ChildStopChoice,
        disposition: app.daiyu.android.domain.delegation.ChildTaskStopDisposition): Boolean {
        synchronized(this) { if (!childStopChoices.remove(choice)) return false }
        choice.capture?.let { capture ->
            when (disposition) {
                app.daiyu.android.domain.delegation.ChildTaskStopDisposition.CONTINUE -> capture.tasks.resumeGroup(capture.group)
                app.daiyu.android.domain.delegation.ChildTaskStopDisposition.PAUSE -> capture.tasks.finishGroup(capture.group, false)
                app.daiyu.android.domain.delegation.ChildTaskStopDisposition.STOP -> capture.tasks.finishGroup(capture.group, true)
            }
        }
        choice.browser.forEach { (plan, epoch) -> plan.finishPause(epoch, disposition) }
        browserChildrenChanged()
        return true
    }
    internal fun finishChildStopChoice(choice: ChildStopChoice, stop: Boolean): Boolean =
        finishChildStopChoice(choice, if (stop) app.daiyu.android.domain.delegation.ChildTaskStopDisposition.STOP
            else app.daiyu.android.domain.delegation.ChildTaskStopDisposition.PAUSE)
    private fun capturePausedChildren(lifetime: RunResources): ChildPauseCapture? {
        if (!lifetime.childrenPauseRequested) lifetime.childPauseEpoch++
        lifetime.childrenPauseRequested = true
        lifetime.pausedChildren?.let { return it }
        return backgroundRuns[lifetime.initial.runId]?.let { tasks ->
            ChildPauseCapture(tasks, tasks.pauseGroup()).also { lifetime.pausedChildren = it }
        }
    }
    private fun resumePausedChildren(lifetime: RunResources, expectedEpoch: Long) {
        if (lifetime.childPauseEpoch != expectedEpoch || lifetime.runner.state().pauseRequested || lifetime.fenced) return
        val capture = lifetime.pausedChildren
        lifetime.childrenPauseRequested = false; lifetime.pausedChildren = null
        capture?.tasks?.resumeGroup(capture.group)
    }

    private class RunResources(val initial:Message,val runner:ChatRunner,val tools:RunCatalogTools,
        val auxiliary: ControllerAuxiliaryVision? = null,
        val summaryPreparation: app.daiyu.android.context.RuntimeSummaryPreparation? = null,
        val provider: ProviderSnapshot, val modelBinding: Pair<String, String>? = null,
        val supplementImageProvider: ProviderSnapshot = provider, val parallelText: Boolean = false,
        val parallelToolRun: Boolean = false, val outputRate: MainOutputRate,
        val ordinaryWorkspace: java.nio.file.Path?, val memory: DmrRun, val videoTrace: VideoChatTrace? = null) {
        val allowsParallelConversations get() = parallelText || parallelToolRun
        var presented = initial
        var balanceRefreshRequested = false
        var browserVisual: ControllerBrowserVisual? = null
        var reconnectNotice: String? = null
        var childrenPauseRequested = false
        var childPauseEpoch = 0L
        var pausedChildren: ChildPauseCapture? = null
        val writer=Executors.newSingleThreadExecutor()
        val waiter=Executors.newSingleThreadExecutor()
        var question:QuestionRunSession?=null
        var offer:BarrierOffer?=null
        var busy=false
        var waiting=false
        var fenced=false
        var cleaning=false
        var cleanupConfirmed=false
        var cleanupFailed=false
        var devicesClosing=false
        var screenImagesCleaning=false
        var screenImagesCleaned=false
        var screenImagesCleanupFailed=false
        val deviceCleanup=ControllerShizukuCleanup()
        var result:Message?=null
        var terminalCommitted=false
        var recoveryRequired=false
        var outOfMemory=false
    }
    // The controller monitor owns this registry. Preparation remains serialized; model slices do not.
    private val mainRuns = linkedMapOf<ConversationId, RunResources>()
    // Under the same monitor: keep the physical owner, never a second presentation owner.
    private val drainingRuns = linkedMapOf<RunId, RunResources>()
    private fun draining(run: RunResources) = drainingRuns[run.initial.runId] === run
    private fun ownsCleanup(run: RunResources) = installed(run) || draining(run)
    @Synchronized private fun terminalConflict(id: ConversationId?, path: java.nio.file.Path? = null) =
        drainingRuns.values.any { old -> old.tools.commandDrainPending &&
            (old.initial.conversationId == id || path != null && old.ordinaryWorkspace?.let { workspaceOverlaps(it, path) } == true) }

    private val outputCalibrations = MainOutputCalibrations()
    private fun runById(id: RunId): RunResources? = mainRuns.values.firstOrNull { it.initial.runId == id }
    private fun runFor(owner: Message): RunResources? = mainRuns[owner.conversationId]?.takeIf {
        owner.role == Message.ASSISTANT_ROLE && it.initial.id == owner.id && it.initial.runId == owner.runId
    }
    private fun installed(lifetime: RunResources): Boolean = mainRuns[lifetime.initial.conversationId] === lifetime
    private val failedPresentation = linkedMapOf<ConversationId, Message>()
    private class MemoryRecovery(val stop: ChatRunner.MemoryStop, var shown: Message, var noticeRevision: Long) {
        var pending = true
    }
    // Only populated AFTER the original run and its resources have drained. No runner references.
    private val memoryRecoveries = mutableMapOf<ConversationId, MemoryRecovery>()
    // Only the isolated pressure fixture installs an observer, after confirming its package.
    @Volatile internal var replayHistoryObserver: ((Any, List<Message>, List<Message>) -> Unit)? = null
    @Synchronized internal fun activeFor(conversation: ConversationId?): Message? =
        mainRuns[conversation]?.presented ?: failedPresentation[conversation]
    internal fun activeForKey(conversation: String?): Message? = conversation?.let { activeFor(ConversationId(it)) }
    @Synchronized internal fun activeRunOwners(): Set<Triple<ConversationId, MessageId, RunId>> =
        mainRuns.values.mapTo(linkedSetOf()) { Triple(it.initial.conversationId, it.initial.id, it.initial.runId) }

    // Invalidate only on changes to the drawer dots, not on streaming text or tool progress.
    private val markerRevision = MutableStateFlow(0L)
    internal val conversationMarkerRevision: StateFlow<Long> get() = markerRevision
    @Synchronized private fun conversationMarkersChanged() { markerRevision.value++ }
    internal fun acknowledgeCompletion(receipt: ConversationCompletionMarkers.Receipt): Boolean {
        if (!ConversationCompletionMarkers.acknowledge(database.writableDatabase, receipt)) return false
        conversationMarkersChanged()
        return true
    }

    private val executionLeases = linkedMapOf<RunId, app.daiyu.android.execution.UserExecutionLeases.Lease>()
    private fun beginExecution(token: Preparation): Boolean {
        if (token.execution != null) return !preparationCancelled(token)
        val lease = acquireExecution {
            val admitted = synchronized(this) { token.revoke(PreparationRevocation.EXECUTION_LEASE); token.admittedVoiceOwner }
            token.cancellation.cancel()
            token.browser?.cancel()
            token.mcp?.cancel()
            admitted?.let { owner ->
                if (!stop(owner)) {
                    synchronized(this) { browserChildren.filter { it.parent.identity.runId == owner.runId }.toList() }
                        .forEach { it.close() }
                    browserChildrenChanged()
                }
                synchronized(this) { backgroundRuns[owner.runId] }?.revoke()
                stopManagedTerminalJobs(owner.runId)
            }
        } ?: run {
            synchronized(this) { problem = "后台执行服务启动失败"; notifyChanged() }
            return false
        }
        val retained = synchronized(this) {
            if (preparationCancelled(token)) false else { token.execution = lease; true }
        }
        if (!retained) app.daiyu.android.execution.UserExecutionService.release(lease)
        return retained
    }
    private fun retainExecution(token: Preparation, owner: Message) {
        token.admittedVoiceOwner = owner
        executionLeases[owner.runId] = checkNotNull(token.execution)
        token.executionTransferred = true
    }
    private fun pruneExecutionLeases() {
        val entries = executionLeases.entries.iterator()
        while (entries.hasNext()) {
            val (run, lease) = entries.next()
            if (run in drainingRuns || mainRuns.values.any { it.initial.runId == run } || backgroundRuns[run]?.isReleased() == false ||
                browserChildren.any { it.parent.identity.runId == run && !it.drained }) continue
            childRunFactories.remove(run)
            if (managedTerminalJobs.keys.any { it.plan.runId == run }) continue
            entries.remove()
            app.daiyu.android.execution.UserExecutionService.release(lease)
        }
    }
    // Tools can exist before database acceptance. An UNKNOWN close must pin those too.
    private class UnacceptedToolCleanup(val source: ConversationId?, val conversation: ConversationId,
        val execution: app.daiyu.android.execution.UserExecutionLeases.Lease?) {
        val observation = ControllerShizukuCleanup()
    }
    private val unacceptedTools=mutableMapOf<RunCatalogTools,UnacceptedToolCleanup>()
    private fun closeUnacceptedTools(token: Preparation, tools:RunCatalogTools, source: ConversationId?, conversation: ConversationId) {
        val observation=synchronized(this) {
            if(unacceptedTools.containsKey(tools)) return
            UnacceptedToolCleanup(source, conversation, token.execution?.takeUnless { token.executionTransferred }).also {
                if (it.execution != null) token.executionTransferred = true
                unacceptedTools[tools] = it
            }.observation
        }
        tools.closeWithResult { result -> handler.post {synchronized(this) {
            observation.observe(result)
            if(observation.drained) {
                unacceptedTools.remove(tools)?.execution?.let(app.daiyu.android.execution.UserExecutionService::release)
                clearCleanupProblem(tools)
                guiEntry?.takeIf { it.catalog === tools && !it.persistenceUnknown && it.session?.releaseConfirmed == true }
                    ?.let { it.taskSurface.end(); guiEntry = null }
            }
            else reportCleanupProblem(tools, "运行准备资源清理结果未确认")
            if(closed) closeStorageWhenIdle() else notifyChanged()
        }}}
    }
    internal data class QuestionProjection(val identity:QuestionIdentity,val record:QuestionRecord,
        val binding:QuestionCardBinding?,val canAnswer:Boolean) {
        fun confirmed(previous:QuestionProjection?=null):QuestionProjection {
            val saved = record.answer ?: binding?.savedAnswer(identity) ?: previous?.takeIf {
                it.identity == identity && it.record.question == record.question
            }?.let { it.record.answer ?: it.binding?.savedAnswer(identity) }
            return if (record.answer == null && saved != null) copy(record = record.copy(answer = saved)) else this
        }
        fun readOnly():QuestionProjection = confirmed().copy(binding = null, canAnswer = false)
    }
    private val questionHistory=linkedMapOf<String,Pair<QuestionIdentity,QuestionRecord>>()
    private fun questionIdentity(key:String):QuestionIdentity? = try {
        require(key.startsWith("q1:"))
        var offset=3
        val parts=(0 until 4).map {
            val colon=key.indexOf(':',offset)
            require(colon>offset)
            val length=key.substring(offset,colon).toInt()
            require(length in 1..256 && colon+1+length<=key.length)
            key.substring(colon+1,colon+1+length).also {offset=colon+1+length}
        }
        require(offset==key.length)
        QuestionIdentity(parts[0],parts[1],parts[2],parts[3]).also {require(it.storageKey==key)}
    } catch (_:IllegalArgumentException) {null}
    private fun rememberQuestions(records:List<QuestionRecord>) {
        records.forEach { record -> questionIdentity(record.callId)?.let {questionHistory[record.callId]=it to record} }
    }
    @Synchronized internal fun questionProjection(message:Message,call:ToolInvocation,
        evidence:QuestionCheckpointEvidence?):QuestionProjection? =
        questionProjection(message.conversationId, message.runId, message.id, message.role, call, evidence)

    @Synchronized internal fun questionProjection(conversation:ConversationId, run:RunId, message:MessageId,
        role:String, call:ToolInvocation, evidence:QuestionCheckpointEvidence?):QuestionProjection? {
        if (evidence?.matches(conversation, run, message, role, call) != true) return null
        val recoveryOwner = evidence.recoveryOwner
        val expectedOwner = recoveryOwner ?: evidence.owner
        val (identity, record) = questionHistory.values.singleOrNull {
            it.first.conversationId == conversation.value && it.first.runId == run.value &&
                it.first.callId == call.id.value && it.first.ownerId == expectedOwner
        } ?: return null
        if (runCatching { app.daiyu.android.domain.question.AskUserContract.parse(call.arguments) }.getOrNull() != record.question) return null
        val current=mainRuns[conversation]?.takeIf {it.initial.id==message && it.initial.runId==run &&
            it.initial.conversationId==conversation}
        val session=current?.question
        val writable=recoveryOwner == null && !closed && current!=null && !current.fenced && current.waiting &&
            current.offer?.context?.owner?.ownerId==identity.ownerId &&
            current.offer?.pending?.callId==call.id && record.answer==null && !record.interrupted
        return QuestionProjection(identity,record,if (recoveryOwner == null) session?.binding else null,writable)
    }
    @Synchronized internal fun questionWaiting(message:Message):Boolean {
        val current = runFor(message)?.takeIf { it.initial.id == message.id && it.initial.runId == message.runId &&
            it.initial.conversationId == message.conversationId && message.role == Message.ASSISTANT_ROLE &&
            !closed && !it.fenced && it.waiting } ?: return false
        val offer = current.offer?.takeIf { it.waitingCommitted && it.context.invocation.name == ASK_USER_TOOL_NAME }
            ?: return false
        val identity = QuestionIdentity(message.conversationId.value, message.runId.value,
            offer.context.owner.ownerId, offer.pending.callId.value)
        val record = questionHistory[identity.storageKey]?.takeIf { it.first == identity }?.second ?: return false
        return record.answer == null && !record.interrupted
    }
    private val toolLedger = ToolLedger(SQLiteToolLedgerStore(database))
    private val childPreferences by lazy { ConversationSubAgentPreferences(application.getSharedPreferences("subagent_configuration", 0)) }
    private val deletedCatalogModels = java.util.concurrent.ConcurrentHashMap.newKeySet<Pair<String, String>>()
    private val retiredProviders = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private fun unavailable(binding: Pair<String, String>): Boolean =
        binding in deletedCatalogModels || providers.unavailable(binding.first)

    // No disk reads or model resolution under the controller/scheduler monitors.
    internal fun liveProviderIds(): Set<String> {
        val main = synchronized(this) { (mainRuns.values + drainingRuns.values).mapNotNull { it.modelBinding?.first }.toSet() }
        val supervisor = synchronized(this) { childSupervisor }
        val batches = synchronized(this) { childModelBatches.keys.toList() }
        return main + supervisor?.liveProviderIds().orEmpty() + batches.flatMap { it.liveProviderIds() }
    }
    private fun drainRetiredProviders() {
        if (retiredProviders.isEmpty()) return
        val retained = liveProviderIds()
        var failed = false
        for (slot in retiredProviders.toList()) {
            if (slot in retained) continue
            try {
                kotlinx.coroutines.runBlocking { providerBalances.remove(slot) }
                providers.finishRetirement(slot)
                retiredProviders.remove(slot)
            } catch (_: Exception) { failed = true }
        }
        if (failed) handler.post { synchronized(this) {
            if (!closed) { problem = "提供商已删除，部分本地配置清理未完成，下次启动将重试"; notifyChanged() }
        } }
    }
    private val modelDeletionWorker = Executors.newSingleThreadExecutor { action ->
        Thread(action, "catalog-model-deletion").apply { isDaemon = true }
    }
    private var catalogDeletionReaders = 0
    @Volatile internal var modelDeletionRevision = 0L; private set
    @Synchronized internal fun retainedDeletedMainModel(conversationId: String?): String? = mainRuns[conversationId?.let(::ConversationId)]
        ?.takeIf { it.initial.conversationId.value == conversationId && it.modelBinding?.let(::unavailable) == true }
        ?.provider?.model

    private fun reconcileDeletedModelCards(): Int {
        val live = synchronized(this) { childSupervisor }?.liveProfiles().orEmpty() +
            synchronized(this) { childModelBatches.entries.map { it.key to it.value } }.flatMap { (batch, owner) ->
                batch.liveProfiles().map { owner to it }
            }
        return childPreferences.removeDeletedModels(deletedCatalogModels.toSet(), live)
    }
    private fun scheduleDeletedModelCleanup() {
        if (deletedCatalogModels.isEmpty() && retiredProviders.isEmpty()) return
        runCatching { modelDeletionWorker.execute {
            drainRetiredProviders()
            runCatching { reconcileDeletedModelCards() }.onSuccess { removed ->
                if (removed > 0) handler.post { synchronized(this) { if (!closed) notifyChanged() } }
            }.onFailure {
                handler.post { synchronized(this) { if (!closed) { problem = "已删除模型的子代理卡清理未保存；下次启动将继续清理"; notifyChanged() } } }
            }
        } }
    }
    private fun recoverDeletedModelBindings() {
        retiredProviders.addAll(providers.pendingRetirements())
        drainRetiredProviders()
        val slots = providers.snapshot().providers.map { it.slotId }.toSet()
        val available = slots.mapNotNull { slot -> runCatching {
            providers.withEditor(providers.editor(slot)) { store ->
                store.clearMissingCatalogSelection()
                val catalog = store.localModelCatalogSnapshot() ?: return@withEditor null
                slot to catalog.models.map { it.settings.localIdentity }.toSet()
            }
        }.getOrNull() }.toMap()
        childPreferences.runtimeOwners().forEach { owner -> childPreferences.snapshot(owner).allProfiles().forEach { profile ->
            if (profile.providerId.isNotBlank() && profile.modelId.isNotBlank() &&
                (profile.providerId !in slots || available[profile.providerId]?.contains(profile.modelId) == false)) {
                deletedCatalogModels.add(profile.providerId to profile.modelId)
            }
        } }
        reconcileDeletedModelCards()
    }
    private val childModelBatches = java.util.WeakHashMap<ChildModelBatch, String>()
    private val childConfigurationWorker = Executors.newSingleThreadExecutor { action ->
        Thread(action, "child-configuration-control").apply { isDaemon = true }
    }
    private val childConfigurationObserver = childPreferences.observeChanges { owner, _ ->
        if (owner !is SubAgentConfigKey.Preset) scheduleDeletedModelCleanup()
        if (owner is SubAgentConfigKey.Conversation) {
            runCatching { childConfigurationWorker.execute {
                val supervisor = synchronized(this) { if (closed) null else childSupervisor } ?: return@execute
                val current = runCatching { childPreferences.snapshot(owner) }.getOrNull()
                supervisor.reconcile(owner.value) { pool -> current?.let { childPoolLimit(it, owner, pool) } }
                val batches = synchronized(this) { childModelBatches.entries.filter { it.value == owner.value }.map { it.key } }
                batches.forEach { batch -> batch.configurationChanged { pool -> current?.let { childPoolLimit(it, owner, pool) } } }
            } }
        }
    }
    private fun conversationExists(id: ConversationId): Boolean = database.readableDatabase.rawQuery(
        "SELECT 1 FROM conversations WHERE id=?", arrayOf(id.value)).use { it.moveToFirst() }
    private val childBindings = SavedSubAgentRuntimeBindings {
        val config=it.asModelSettings()
        messageImages.wrap(model(config), ProviderSnapshot.capture(config))
    }
    internal fun readSavedChildProviderModel(slotId: String, localModelIdentity: String): ModelSettings {
        check(Looper.myLooper() != Looper.getMainLooper())
        val editor = providers.editor(slotId)
        return providers.withEditor(editor) { store ->
            check(providers.snapshot().providers.single { it.slotId == slotId }.enabled)
            store.modelCatalog.readConfiguration {
                val snapshot = checkNotNull(store.localModelCatalogSnapshot())
                val record = checkNotNull(snapshot.models.singleOrNull { it.settings.localIdentity == localModelIdentity })
                record.settings.applyTo(store.load(), record.id).also { it.validate() }
            }
        }
    }
    private fun childPoolLimit(config: ConversationSubAgentConfig, owner: SubAgentConfigKey.Conversation, pool: String): Int? =
        config.parallelLimitForPool(owner, pool) { profile ->
            if (providers.unavailable(profile.providerId)) null else readSavedChildProviderModel(profile.providerId, profile.modelId).model
        }
    private fun freezeSavedChildModels(key: SubAgentConfigKey.Conversation, hotUpdates: Boolean = true,
        profileId: String? = null, requireAvailableSelection: Boolean = false,
        expectedPeers: ConversationSubAgentConfig? = null, runModel: ChildRunModelFactory): FrozenSubAgentModels {
        val ownerState = childPreferences.ownerState(key)
        val runtimeStart = childPreferences.openRuntime(key)
        val config = runtimeStart.config
        check(expectedPeers == null || config.mode == CollaborationKind.PEER && config == expectedPeers) {
            "child_model_configuration_changed"
        }
        val lifetimes = config.profiles.associate { it.id to childPreferences.profileLifetime(key, it.id) }
        val registry = providers.snapshot()
        val registryRevision = registry.revision
        val availableConfig = config.copy(profiles = config.profiles.filterNot { it.isMedia || (it.providerId to it.modelId) in deletedCatalogModels })
        check(profileId == null || config.mode == CollaborationKind.DELEGATE) { "child_takeover_role_mismatch" }
        val selection = if (profileId == null) availableConfig else availableConfig.copy(enabled = true,
            profiles = availableConfig.profiles.filter { it.id == profileId })
        check(profileId == null || selection.profiles.size == 1) { "child_profile_removed_or_role_changed" }
        val catalogRevisions = selection.profiles.filter { selection.enabled }.map { it.providerId }.distinct()
            .filter { slot -> registry.providers.any { it.slotId == slot && it.enabled } }.associateWith { slot ->
            providers.withEditor(providers.editor(slot)) { store -> store.modelCatalog.readConfiguration { it } }
        }
        val bindingsCurrent = {
            conversationExists(ConversationId(key.value)) && childPreferences.ownerState(key) == ownerState &&
                childPreferences.snapshot(key) == config &&
                lifetimes.all { (id, lifetime) -> childPreferences.profileLifetime(key, id) == lifetime } &&
                providers.snapshot().revision == registryRevision &&
                catalogRevisions.all { (slot, revision) ->
                    providers.withEditor(providers.editor(slot)) { store -> store.modelCatalog.readConfiguration { it == revision } }
                }
        }
        val projected = savedSubAgentProviders()
        val admitted = if (profileId == null) selection.withAvailableModels(projected) else selection
        if (requireAvailableSelection && config.enabled && admitted.profiles.isEmpty()) {
            check(config.profiles.none { !it.isMedia && it.providerId.isNotBlank() && it.modelId.isNotBlank() }) {
                "child_model_binding_unavailable"
            }
        }
        return try { childBindings.freeze(key, admitted, projected, ::readSavedChildProviderModel, bindingsCurrent, runModel,
            latestConfig = if (hotUpdates) ({ childPreferences.snapshot(key) }) else null,
            latestModel = if (hotUpdates) ({ id -> freezeSavedChildModels(key, hotUpdates = false,
                profileId = id, runModel = runModel).getValue(id) }) else null,
            latestModels = if (hotUpdates) ({ freezeSavedChildModels(key, runModel = runModel) }) else null,
            refreshPeers = if (hotUpdates && config.mode == CollaborationKind.PEER) ({ expected ->
                freezeSavedChildModels(key, hotUpdates = false, expectedPeers = expected, runModel = runModel)
            }) else null,
            profileCurrent = { id -> childPreferences.profileLifetime(key, id) == lifetimes[id] },
            modelDeleted = { unavailable(it.providerId to it.modelId) },
            currentLifetime = { childPreferences.profileLifetime(key, it) }, runtimeStart = runtimeStart,
            createContext = { childProvider, initial ->
                app.daiyu.android.context.ProductionContextPreparation.childRuntime(application, initial, childProvider,
                    "子代理 ${initial.runId.value.take(8)}", systemPrompt = runModel.systemPrompt,
                    progress = ::postCompressionActivity)
            })
        } catch (failure: app.daiyu.android.domain.ModelRequestException) {
            problem = failure.userMessage
            notifyChanged()
            throw failure
        }
    }
    internal fun savedSubAgentProviders(): List<SubAgentProvider> {
        check(Looper.myLooper() != Looper.getMainLooper())
        val state = providers.snapshot()
        val projected = state.providers.filter { it.enabled }.mapNotNull { row ->
            val editor = providers.editor(row.slotId)
            check(editor.registryRevision == state.revision)
            providers.withEditor(editor) { store ->
                store.modelCatalog.readConfiguration {
                    val endpoint = store.nonSecretConfiguration()["endpoint"] as? String ?: ""
                    if (app.daiyu.android.voice.providers.DoubaoSpeech.isOpenspeech(endpoint)) null
                    else store.localModelCatalogSnapshot()?.let { snapshot ->
                        projectSubAgentProvider(snapshot, store.localModelCatalogProtocol()).copy(id = row.slotId, name = row.name)
                    }
                }
            }
        }
        check(providers.snapshot().revision == state.revision)
        return projected
    }
    @Synchronized internal fun hasLiveChildTasks(conversationId:ConversationId?=null):Boolean =
        backgroundRuns.values.any { tasks -> tasks.snapshots().any {
            !it.settled && (conversationId==null || it.record.owner.conversationId==conversationId.value)
        } } || browserChildren.any { !it.drained &&
            (conversationId == null || it.scope.owner.conversationId == conversationId.value) }
    internal fun stopChildTask(record:ChildTaskRecord):app.daiyu.android.domain.delegation.ChildTaskStop {
        val browser = synchronized(this) {
            if (closed || !ready) null else browserChildren.firstOrNull { it.scope.owner == record.owner }
        }
        if (browser != null) {
            browser.close()
            browserChildrenChanged()
            return app.daiyu.android.domain.delegation.ChildTaskStop.REQUESTED
        }
        val tasks=synchronized(this) {
            if(closed || !ready) null else backgroundRuns[RunId(record.owner.parentRunId)]
        }
        return tasks?.stop(record.owner) ?: app.daiyu.android.domain.delegation.ChildTaskStop.NOT_FOUND
    }
    internal fun liveChildTasks(conversationId: ConversationId): List<app.daiyu.android.domain.delegation.RetainedChildTask> {
        val retained = synchronized(this) {
            check(!closed && ready && !recoveryFailed) { "child_tasks_unavailable" }
            backgroundRuns.values.toList() to browserChildren.toList()
        }
        return (retained.first.flatMap { it.snapshots() } + retained.second.mapNotNull { it.snapshot } +
            synchronized(this) { childModelBatches.keys.toList() }.flatMap { it.snapshots() })
            .filter { it.record.owner.conversationId == conversationId.value }
    }
    internal fun childTaskProgress(owner: app.daiyu.android.domain.delegation.ChildRunOwner): String =
        synchronized(this) { childSupervisor }?.progress(owner).orEmpty().ifEmpty {
            synchronized(this) { browserChildProgress[owner].orEmpty() }.ifEmpty {
                synchronized(this) { childModelBatches.keys.toList() }.firstNotNullOfOrNull { batch ->
                    batch.progress(owner).takeIf { it.isNotEmpty() }
                }.orEmpty()
            }
        }
    internal fun pauseChildTask(record: ChildTaskRecord): app.daiyu.android.domain.delegation.ChildTaskControlReceipt {
        val retained = synchronized(this) {
            if (closed || !ready || recoveryFailed) null else backgroundRuns[RunId(record.owner.parentRunId)]
        }
        val browser = synchronized(this) { browserChildren.firstOrNull { !closed && ready && it.scope.owner == record.owner } }
        return browser?.pause() ?: retained?.pause(record.owner) ?: app.daiyu.android.domain.delegation.ChildTaskControlReceipt.STALE
    }
    internal fun resumeChildTask(record: ChildTaskRecord): app.daiyu.android.domain.delegation.ChildTaskControlReceipt {
        val retained = synchronized(this) {
            if (closed || !ready || recoveryFailed) null else backgroundRuns[RunId(record.owner.parentRunId)]
        }
        val browser = synchronized(this) { browserChildren.firstOrNull { !closed && ready && it.scope.owner == record.owner } }
        return browser?.resume() ?: retained?.resume(record.owner) ?: app.daiyu.android.domain.delegation.ChildTaskControlReceipt.STALE
    }
    private fun takeOverChildTask(record: ChildTaskRecord, profileId: String): app.daiyu.android.domain.delegation.ChildTaskControlReceipt {
        check(Looper.myLooper() != Looper.getMainLooper()) { "child_command_requires_worker" }
        if (record.originalRole == null || record.originalRole == app.daiyu.android.domain.delegation.ChildModelRole.PEER)
            return app.daiyu.android.domain.delegation.ChildTaskControlReceipt.ROLE_MISMATCH
        val key = SubAgentConfigKey.Conversation(record.owner.conversationId)
        val profile = childPreferences.snapshot(key).profiles.singleOrNull { it.id == profileId }
            ?: return app.daiyu.android.domain.delegation.ChildTaskControlReceipt.CONFIGURATION_REQUIRED
        if (profile.role !in setOf("implementation", "review"))
            return app.daiyu.android.domain.delegation.ChildTaskControlReceipt.ROLE_MISMATCH
        val factory = synchronized(this) { childRunFactories[RunId(record.owner.parentRunId)] }
            ?: return app.daiyu.android.domain.delegation.ChildTaskControlReceipt.CONFIGURATION_REQUIRED
        val selected = try { freezeSavedChildModels(key, profileId = profileId, runModel = factory).getValue(profileId) } catch (_: Exception) {
            return app.daiyu.android.domain.delegation.ChildTaskControlReceipt.CONFIGURATION_REQUIRED
        }
        if (selected.role != record.originalRole) return app.daiyu.android.domain.delegation.ChildTaskControlReceipt.ROLE_MISMATCH
        val retained = synchronized(this) { backgroundRuns[RunId(record.owner.parentRunId)] }
        if (retained != null) return retained.takeOver(record, profileId, selected)
        val batch = synchronized(this) { childModelBatches.keys.firstOrNull { it.contains(record.owner) } }
        return batch?.takeOver(record, profileId, selected) ?: app.daiyu.android.domain.delegation.ChildTaskControlReceipt.STALE
    }

    /** Worker-only records action. Historical work gets a new real Runner owner, never a reopened binding. */
    internal fun directChildTask(command: ChildTaskCommand): ChildTaskCommandReceipt {
        check(Looper.myLooper() != Looper.getMainLooper()) { "child_command_requires_worker" }
        synchronized(this) {
            if (closed || !ready || recoveryFailed) return ChildTaskCommandReceipt.Rejected("child_tasks_unavailable")
            childCommandReaders++
        }
        try { return directChildTaskPinned(command) }
        finally { synchronized(this) {
            childCommandReaders--
            if (closed) closeStorageWhenIdle()
        } }
    }
    private fun directChildTaskPinned(command: ChildTaskCommand): ChildTaskCommandReceipt {
        val runtime = synchronized(this) { checkNotNull(runtimeStore) }
        runtime.childTasks.commandReceipt(command)?.let { return it }
        val liveParent = synchronized(this) {
            backgroundRuns[RunId(command.source.owner.parentRunId)]?.takeIf { mainRuns.values.any { it.initial.runId.value == command.source.owner.parentRunId } }
        }
        val invocation = ToolInvocation(ToolCallId(command.callId), "direct_child_task", "{}")
        if (synchronized(this) { closed }) return ChildTaskCommandReceipt.Rejected("child_tasks_unavailable")
        if (liveParent != null) {
            if (liveParent.snapshots().none { it.record.owner == command.source.owner })
                return ChildTaskCommandReceipt.Rejected("child_source_not_controlled")
            return liveParent.command(invocation, command)
        }
        val token = synchronized(this) {
            if (!idleAvailable()) return ChildTaskCommandReceipt.Rejected("child_host_busy")
            reservePreparation(ConversationId(command.source.owner.conversationId))
        }
        try {
            if (!beginExecution(token)) return ChildTaskCommandReceipt.Rejected("execution_service_unavailable")
            val conversation = ConversationId(command.source.owner.conversationId)
            if (!conversationExists(conversation)) return ChildTaskCommandReceipt.Rejected("child_source_stale")
            val key = SubAgentConfigKey.Conversation(conversation.value)
            var frozenAssistantId: String? = null
            var replyIdentity: AssistantReplyIdentity? = null
            var directChildFactory: ChildRunModelFactory? = null
            val models = try {
                val assistantId = database.assistantId(conversation) ?: throw MissingAssistantBindingException()
                frozenAssistantId = assistantId
                val profile = assistantStore.forConversation(conversation).read(assistantId)?.let { it.copy(enabledSkillIds = it.enabledSkillIds.toList()) }
                    ?: throw AssistantNotFoundException(assistantId)
                val assistantContext = AssistantRunContext.capture(assistantStore.forConversation(conversation), assistantId, assistantAssets)
                replyIdentity = AssistantReplyIdentity.capture(assistantContext, assistantAssets)
                check(assistantStore.forConversation(conversation).read(assistantId) == profile) { "assistant_profile_changed" }
                val factory = ChildRunModelFactory(assistantContext.systemPrompt) { provider ->
                    val delegate = sessionModel?.invoke(provider, assistantContext, screenSessionContext(conversation))
                        ?: assistantModel?.invoke(provider, assistantContext) ?: model(provider.asModelSettings())
                    app.daiyu.android.model.usage.UsageRecorder.wrap(messageImages.wrap(delegate, provider), provider)
                }
                directChildFactory = factory
                freezeSavedChildModels(key, runModel = factory)
            } catch (failure: Exception) {
                return ChildTaskCommandReceipt.Rejected(if (failure is app.daiyu.android.domain.ModelRequestException)
                    failure.userMessage else "child_model_binding_unavailable")
            }
            if (!runCatching { models.isCurrent() }.getOrDefault(false)) return ChildTaskCommandReceipt.Rejected("child_model_configuration_changed")
            if (command.profileId !in models) return ChildTaskCommandReceipt.Rejected("invalid_child_profile")
            if (preparationCancelled(token)) return ChildTaskCommandReceipt.Rejected("cancelled_before_admission")
            val workspace = freezeWorkspace(token, conversation)
            val platform = platformSettings.freeze()
            val browser = browserSettings.snapshot()
            val directProfile = checkNotNull(assistantStore.forConversation(conversation).read(checkNotNull(frozenAssistantId)))
            val directConfig = freezeConversationProvider(conversation).settings
            val childCapabilities = AndroidToolRegistry.capabilitiesFor(
                if (platform.allDeviceTools) ReadOnlyTool.entries.toSet() else directConfig.enabledTools(), platform.platformAllowed) +
                setOf(SkillRunSession.READ, SkillRunSession.RESOURCE, RunCommandTools.CAPABILITY) +
                (if (browser.access == app.daiyu.android.browser.session.BrowserAccess.DISABLED) emptySet()
                 else setOf(RunBrowserTools.READ_CAPABILITY, RunBrowserTools.WRITE_CAPABILITY))
            val executionTools = executionChildTools(application, directProfile, toolLedger, workspace, browser, platform.resultPolicy, shizukuAccess,
                terminalBusy = { terminalConflict(conversation, workspace.resolved.hostDirectory.toPath()) })
            val run = RunId(UUID.randomUUID().toString())
            val acceptedAt = System.currentTimeMillis()
            val user = Message(MessageId(UUID.randomUUID().toString()), conversation, run, Message.USER_ROLE,
                listOf(MessageBlock.Text("child-command", "子任务${command.kind.name}；来源 ${command.source.owner.childRunId}\n${command.instruction}")), RunStatus.COMPLETED, createdAt = acceptedAt)
            val initial = Message(MessageId(UUID.randomUUID().toString()), conversation, run, Message.ASSISTANT_ROLE, emptyList(), RunStatus.RUNNING, createdAt = acceptedAt)
            database.send(user, initial, expectedAssistantId = frozenAssistantId, preserveDraft = true, replyIdentity = replyIdentity,
                expectedWorkspaceBinding = database.workspaceBinding(conversation))
            val supervisor = checkNotNull(childSupervisor)
            val currentConfiguration = childPreferences.snapshot(key)
            supervisor.reconcile(conversation.value) { pool -> childPoolLimit(currentConfiguration, key, pool) }
            return ChildTaskCommandHost.run(initial, command, supervisor, models, database, runtime,
                capabilities = childCapabilities, toolAssembly = executionTools,
                cancelled = { preparationCancelled(token) }, onChanged = ::backgroundTasksChanged,
                retain = { tasks -> synchronized(this) {
                    check(!closed && !preparationCancelled(token))
                    backgroundRuns[run] = tasks
                    childRunFactories[run] = checkNotNull(directChildFactory)
                    retainExecution(token, initial)
                } })
        } finally { finishPreparation(token); backgroundTasksChanged() }
    }

    // Only the supervisor knows when admission is sealed and every actual transport has exited.
    // Terminal history, cancellation requests, and an empty snapshot are not release boundaries.
    private fun pruneBackgroundRuns() {
        val entries=backgroundRuns.entries.iterator()
        while(entries.hasNext()) if(entries.next().value.isReleased()) entries.remove()
    }
    private fun backgroundTasksChanged() {
        scheduleDeletedModelCleanup()
        handler.post {synchronized(this) {
            pruneBackgroundRuns()
            pruneExecutionLeases()
            if(closed) closeStorageWhenIdle() else notifyChanged()
        }}
    }
    internal fun sendWithChildren(conversation: Conversation, text: String): Conversation? {
        if(rejectSynchronousMainSend()) return null
        val token = synchronized(this) {
            if (!idleAvailable() || text.isBlank()) return null
            reservePreparation(conversation.id)
        }
        return try {
            sendPrepared(token, conversation, text, withChildren = conversationChildrenEnabled(conversation))
        } finally {finishPreparation(token)}
    }
    @Synchronized internal fun childTasks(conversationId: ConversationId, limit: Int = 20): List<ChildTaskRecord> {
        check(!closed && ready && !recoveryFailed) { "child_tasks_unavailable" }
        return checkNotNull(runtimeStore).childTasks.list(conversationId.value, limit)
    }
    internal fun childRequestedModels(owners: Set<ChildRunOwner>): Map<ChildRunOwner, List<String>> =
        app.daiyu.android.model.usage.SQLiteChildUsageStore.requestedModels(database.readableDatabase, owners)

    @Synchronized internal fun childTaskStatuses(conversationId: ConversationId): Map<ChildRunOwner, ChildTaskStatus> {
        check(!closed && ready && !recoveryFailed) { "child_tasks_unavailable" }
        return checkNotNull(runtimeStore).childTasks.statuses(conversationId.value)
    }
    /** Read on a worker thread; no runtime acquisition, recovery or provider request. */
    internal fun recordedRequestUsage(conversationId: ConversationId? = null): app.daiyu.android.model.usage.AttributedUsageStats {
        synchronized(this) { check(!closed && ready && !recoveryFailed) { "recorded_usage_unavailable" } }
        check(Looper.myLooper() != Looper.getMainLooper()) { "recorded_usage_requires_worker" }
        return app.daiyu.android.context.DatabaseTransactions { database.readableDatabase }.run {
            RecordedUsageReader.readAttributed(it, conversationId)
        }
    }
    internal fun conversationTokenUsage(conversation: ConversationId): app.daiyu.android.ui.model.ConversationTokenUsageUi {
        check(Looper.myLooper() != Looper.getMainLooper())
        synchronized(this) { check(!closed && ready && !recoveryFailed) }
        return app.daiyu.android.context.DatabaseTransactions { database.readableDatabase }.run { db ->
            app.daiyu.android.storage.RecentReadTiming.tag(app.daiyu.android.storage.RecentReadTiming.Source.USAGE)
            ConversationUsageStore.read(db, conversation.value)
                ?: app.daiyu.android.data.repository.RecordedUsageProjection(
                    RecordedUsageReader.readAttributed(db, conversation)).conversationUsage
        }
    }
    internal val usageRevision: Long get() = ConversationUsageStore.revision.get()
    internal val contextUsageRevision: Long get() = (runtimeStore?.contextUsageRevision ?: 0L) + idleCompressionUsageRevision.get()
    /** A persisted actual-input receipt, never checkpoint billing totals or local afterTokens. */
    internal fun cloudContextUsage(conversation: ConversationId?): app.daiyu.android.ui.model.CloudContextUsageUi {
        check(Looper.myLooper() != Looper.getMainLooper()) { "context_usage_requires_worker" }
        val runningModel = synchronized(this) {
            check(!closed && ready && !recoveryFailed)
            if (conversation != null && activeFor(conversation) != null) runtimeStore?.contextUsageModel(conversation) else null
        }
        val model = runningModel ?: providers.conversationContextUsage(checkNotNull(database.modelBinding(conversation)) { "请先为当前会话选择模型" })
        if (conversation == null) return app.daiyu.android.ui.model.CloudContextUsageUi(0, model.windowTokens)
        return app.daiyu.android.context.DatabaseTransactions { database.readableDatabase }.run {
            CloudContextUsageStore.read(it, conversation, model)
        }
    }
    // Only the covered chat's icon presentation ignores the sheet's own snapshot lease.
    private fun messageActionPreparationBusy(behindCompressionDialog: Boolean) =
        idleCompressions.isNotEmpty() || preparation != null && (!behindCompressionDialog || contextVisit?.token !== preparation)

    private fun idleAvailable(behindCompressionDialog: Boolean = false) =
        !closed && ready && !conversationConfigurations.occupied && !messageActionPreparationBusy(behindCompressionDialog) && !dataBusy && catalogDeletionReaders == 0 && active==null &&
        mainRuns.isEmpty() && generationEntry==null && guiEntry==null && generationReaders==0 && pendingShizuku==null && pendingPlatformAction==null && unacceptedTools.isEmpty() &&
        !recoveryFailed && problem?.startsWith("会话恢复失败")!=true
    // Preparation and draft acknowledgements remain serial; installed runs can overlap.
    @Synchronized internal fun parallelTextAvailable(conversation: ConversationId?): Boolean =
        parallelTextAvailable(conversation, null)
    private fun parallelTextAvailable(conversation: ConversationId?, retry: MemoryRecovery?): Boolean =
        !closed && ready && !recoveryFailed && !conversationConfigurations.occupied && preparation == null && !dataBusy &&
            (conversation == null || conversation !in idleCompressions) &&
            catalogDeletionReaders == 0 && (activeFor(conversation) == null ||
                retry != null && !retry.pending && mainRuns[conversation] == null &&
                    failedPresentation[conversation] === retry.shown && !hasLiveChildTasks(conversation)) &&
            pendingVideoState?.let { it.editor.conversation == conversation?.value ||
                (it.conversation != null && it.conversation.id == conversation) } != true &&
            mainRuns.values.all { it.allowsParallelConversations } &&
            generationEntry == null && !guiBlocksConversation(conversation) && generationReaders == 0 &&
            pendingShizuku == null && pendingPlatformAction == null && unacceptedTools.isEmpty() &&
            problem?.startsWith("会话恢复失败") != true

    // History CAS is conversation-local. Keep shared preparation, storage and exclusive
    // device entry fences, but don't wait for another conversation's installed reply or children.
    @Synchronized internal fun messageMutationsAvailable(conversation: ConversationId?,
        behindCompressionDialog: Boolean = false): Boolean =
        conversation != null && messageBranchAvailable(behindCompressionDialog) &&
            idleMainHistoryAvailable(conversation) && !hasLiveChildTasks(conversation)

    private fun idleMainHistoryAvailable(conversation: ConversationId): Boolean =
        activeFor(conversation) == null && generationEntry == null && !guiBlocksConversation(conversation) &&
            generationReaders == 0 && pendingShizuku == null && pendingPlatformAction == null && unacceptedTools.isEmpty()
    @Synchronized internal fun messageBranchAvailable(behindCompressionDialog: Boolean = false): Boolean =
        !messageActionPreparationBusy(behindCompressionDialog) && historyStorageAvailable()

    private fun historyStorageAvailable(): Boolean = !closed && ready && !recoveryFailed &&
        !dataBusy && !conversationConfigurations.occupied && catalogDeletionReaders == 0 &&
        problem?.startsWith("会话恢复失败") != true
    @Synchronized internal fun taskConfigurationBusy(): Boolean = preparing || active != null ||
        mainRuns.isNotEmpty() || generationEntry != null || guiEntry != null ||
        generationReaders > 0 || pendingShizuku != null || pendingPlatformAction != null ||
        unacceptedTools.isNotEmpty() || hasLiveChildTasks() || conversationConfigurations.occupied

    private val conversationConfigurations = ConversationConfigurationGate()
    private fun configurationTaskOwners(): Set<String?> = buildSet {
        preparation?.let { add(it.conversationOwner?.value) }
        idleCompressions.keys.forEach { add(it.value) }
        failedPresentation.keys.forEach { add(it.value) }
        mainRuns.keys.forEach { add(it.value) }
        generationEntry?.let { add(it.conversation?.id?.value); add(it.identity.conversationId.value) }
        guiEntry?.let { add(it.conversation?.id?.value); add(it.conversationId.value) }
        pendingShizuku?.let { add(it.conversation?.id?.value); add(it.conversationId.value) }
        pendingPlatformAction?.let { add(it.conversation?.id?.value); add(it.conversationId.value) }
        unacceptedTools.values.forEach { add(it.source?.value); add(it.conversation.value) }
        backgroundRuns.values.forEach { tasks -> tasks.snapshots().filterNot { it.settled }.forEach {
            add(it.record.owner.conversationId)
        } }
        browserChildren.filterNot { it.drained }.forEach { add(it.scope.owner.conversationId) }
    }
    @Synchronized internal fun taskConfigurationBusy(conversation: ConversationId?): Boolean =
        closed || !ready || recoveryFailed || dataBusy || providerConfigurationWrite != null || catalogDeletionReaders != 0 ||
            problem?.startsWith("会话恢复失败") == true ||
            (conversation != null && ConversationDatabase.isTemporaryVoice(conversation.value) && !voiceReasoningSources.containsKey(conversation)) ||
            conversationConfigurations.blocks(conversation?.value, configurationTaskOwners())

    private fun reserveConversationConfiguration(conversation: ConversationId?): ConversationConfigurationGate.Operation? {
        if (taskConfigurationBusy(conversation)) return null
        return conversationConfigurations.reserve(conversation?.value, configurationTaskOwners())
    }
    private fun conversationConfigurationTask(conversation: ConversationId?, failureNotice: String,
        completed: (Boolean) -> Unit, work: () -> Unit) {
        val operation = synchronized(this) {
            checkNotNull(reserveConversationConfiguration(conversation)) { "任务占用中" }
        }
        try { conversationConfigurationExecutor.execute {
            val success = try {
                synchronized(this) { check(!closed && conversationConfigurations.current(operation)) }
                work()
                true
            } catch (_: Exception) { false }
            handler.post {
                val publish = synchronized(this) {
                    conversationConfigurations.release(operation)
                    if (closed) { closeStorageWhenIdle(); false }
                    else { if (!success) dataNotice = failureNotice; notifyChanged(); true }
                }
                if (publish) completed(success)
            }
        } } catch (failure: java.util.concurrent.RejectedExecutionException) {
            synchronized(this) { conversationConfigurations.release(operation); if (closed) closeStorageWhenIdle() }
            throw failure
        }
    }

    @Synchronized internal fun setChatReasoning(owner: String?, effort: ReasoningEffort): Boolean {
        if (taskConfigurationBusy(owner?.let(::ConversationId))) return false
        reasoningPreference.set(owner, effort)
        return true
    }

    @Synchronized internal fun deleteAssistant(id: String) {
        check(idleAvailable() && !hasLiveChildTasks()) { "任务占用中" }
        dataTask(failureNotice = "助手删除失败；请重新打开助手列表核对", work = {
            val avatar = assistantStore.read(id)?.avatarFileName
            assistantStore.delete(id)
            assistantAssets.deleteMemory(id)
            assistantAssets.deleteAvatar(avatar)
            null
        })
    }

    internal val selections=mutableMapOf<ConversationId?,Pair<Int,Int>>()
    val active: Message? get() = synchronized(this) { mainRuns.values.lastOrNull()?.presented ?: failedPresentation.values.lastOrNull() }
    private var problemRevision = 0L
    @Volatile var problem:String?=null
        private set(value) { synchronized(this) { field = value; problemRevision++ } }
    // Each cleanup chain owns only its last publication, never a later unrelated error (even
    // one with identical text). All accesses to this map are under the Controller monitor.
    private val cleanupProblemRevisions = mutableMapOf<RunCatalogTools, Long>()
    private fun reportCleanupProblem(tools: RunCatalogTools, text: String) {
        problem = text
        cleanupProblemRevisions[tools] = problemRevision
    }
    private fun clearCleanupProblem(tools: RunCatalogTools) {
        val revision = cleanupProblemRevisions.remove(tools) ?: return
        if (problemRevision == revision) problem = null
    }
    private class DataOperation(val toastOnly: Boolean, var lastProgressAt: Long = -1L)
    @Volatile private var dataOperation: DataOperation? = null
    internal val dataStatusForDisplay: String? get() = if (dataOperation?.toastOnly == true) null else dataStatus
    private var providerConfigurationWrite: Any? = null
    @Volatile var dataStatus: String? = null; private set
    @Volatile var dataBusy=false;private set
    @Volatile var dataRevision=0L;private set
    var dataNotice:String?=null;private set
    @Synchronized internal fun consumeDataNotice():String? = dataNotice.also {dataNotice=null}
    @Volatile var ready=false;private set
    internal val providers = ProviderRepository(application, primary = settings)
    // Post at most one small trim behind foreground work. The single storage executor also
    // serializes close; never hold the controller monitor while waiting on SQLite.
    private val conversationTrim: Runnable = object : Runnable {
        override fun run() {
            synchronized(this@ChatController) {
                if (closed || recoveryFailed) return
                executor.execute {
                    val idle = synchronized(this@ChatController) { idleAvailable() }
                    val more = try {
                        !idle || ConversationSpaceReclaim.step(database.writableDatabase)
                    } catch (_: RuntimeException) {
                        // Committed data is unaffected. Retry on next open or deletion.
                        android.util.Log.w("DaiyuStorage", "Deferred space reclaim interrupted")
                        false
                    }
                    if (more) scheduleConversationTrim(if (idle) 100L else 3_000L)
                }
            }
        }
    }

    @Synchronized private fun scheduleConversationTrim(delayMs: Long = 3_000L) {
        if (closed) return
        handler.removeCallbacks(conversationTrim)
        handler.postDelayed(conversationTrim, delayMs)
    }

    init {executor.execute {
        // Seed a new install even if no chat or settings page is opened before the next update.
        // Invalid or unconfirmed settings still fail on use, independently of conversation recovery.
        try { reconnectSettings.snapshot() } catch (_: Exception) { }
        val failed=try {
            assistantStore.requireReady() // Migration failure closes the send gate without replacing source data.
            database.initializeModelBindings(providers.selectedConversationModel())
            val runtime=SQLiteRuntimeStore.acquire(database, contextService)
            runtime.visibleReplies = replyAdmission
            runtimeStore=runtime
            val questions=PrivateQuestionStore(application)
            questionStore=questions
            runtime.recoverPending {questions.interruptPending(it.ownerPrefix)}
            supplementQueue.recover(database)
            while (true) {
                val abandoned = database.temporaryVoiceConversations()
                if (abandoned.isEmpty()) break
                abandoned.forEach { reasoningPreference.forget(it.value); database.delete(it) }
            }
            app.daiyu.android.voice.control.VoiceCallTempFiles.recover(application.cacheDir)
            childSupervisor=app.daiyu.android.domain.delegation.RetainedChildTasks(runtime.childTasks, usageRecorder=runtime.childUsage,
                diagnostics = childTaskDiagnostics)
            val history=questions.records()
            synchronized(this) {rememberQuestions(history)}
            false
        } catch (_:Exception) {true}
        if (!failed) {
            collectChatGrants(initial = true)
            runCatching { recoverDeletedModelBindings() }.onFailure {
                problem = "已删除模型的绑定清理未完成"
            }
        }
        synchronized(this) {
            if(!closed) {
                recoveryFailed=failed
                if(failed) problem="会话恢复失败"
                ready=true;notifyChanged()
                if (!failed) scheduleConversationTrim()
            }
        }
    }}
    internal fun freezeConversationProvider(owner: ConversationId?): ProviderRunConfiguration =
        providers.freezeConversation(checkNotNull(database.modelBinding(owner)) { "请先为当前会话选择模型" })

    internal fun conversationModelEditing(owner: ConversationId?): Pair<ProviderEditorSlot, EditingSettings> =
        providers.conversationEditing(checkNotNull(database.modelBinding(owner)) { "请先为当前会话选择模型" })

    private fun freezePreparationProvider(token: Preparation, owner: ConversationId?): ProviderRunConfiguration {
        check(Looper.myLooper() != Looper.getMainLooper())
        synchronized(this) {
            token.providerConfiguration?.let { return it }
            check(preparation === token && !token.revoked && !closed)
        }
        val frozen = freezeConversationProvider(owner)
        return synchronized(this) {
            check(preparation === token && !token.revoked && !closed)
            token.providerConfiguration ?: frozen.also { token.providerConfiguration = it }
        }
    }
    internal var modelCatalog=ModelCatalogService(settings)
    internal fun fetchModelCatalog(draft:ModelSettings,cancelled:()->Boolean,
        complete:(List<RemoteModel>?)->Unit) = synchronized(this) {
        if (!providerConfigurationAvailable() || cancelled()) return@synchronized false
        val service=modelCatalog
        executor.execute {
            fun revoked() = synchronized(this) {closed} || cancelled()
            val models=try {service.fetchDraft(draft,::revoked)} catch (_:Exception) {null}
            if(!revoked()) handler.post {if(!revoked()) complete(models)}
        }
        true
    }
    internal fun testModelConnection(draft: ModelSettings, cancelled: () -> Boolean,
        complete: (app.daiyu.android.model.catalog.ModelConnectionResult) -> Unit): Boolean = synchronized(this) {
        if (closed || !ready || dataBusy || cancelled()) return@synchronized false
        val service = modelCatalog
        try {
            executor.execute {
                fun revoked() = synchronized(this) { closed } || cancelled()
                val result = service.testDraft(draft, ::revoked)
                if (!revoked()) handler.post { if (!revoked()) complete(result) }
            }
            true
        } catch (_: java.util.concurrent.RejectedExecutionException) { false }
    }
    @Synchronized fun observe(listener:()->Unit) {
        if(!closed && listener !in listeners) listeners[listener]=Any()
    }
    @Synchronized internal fun observeChat(listener: () -> Unit, stream: (Map<ConversationId, Long>) -> Unit) {
        if (!closed) { observe(listener); streamObservers[listener] = stream }
    }
    @Synchronized fun unobserve(listener:()->Unit) {listeners.remove(listener); streamObservers.remove(listener)}
    private fun runningContentOnly(before: Message, next: Message): Boolean {
        if (next.status != RunStatus.RUNNING || before.status != RunStatus.RUNNING ||
            next.runId != before.runId || next.id != before.id || next.error != before.error ||
            next.conversationId != before.conversationId || next.role != before.role || next.createdAt != before.createdAt ||
            next.historySegments.size != before.historySegments.size) return false
        // Protocol receipts, tool transitions, attachment changes and new segments
        // must reach all listeners. Only plain text/reasoning progress is coalescible.
        if (next.protocolItems != before.protocolItems) return false
        for (i in next.historySegments.indices) {
            val a = before.historySegments[i]
            val b = next.historySegments[i]
            if (a === b) continue
            if (a.messageId != b.messageId || a.role != b.role || a.createdAt != b.createdAt ||
                a.protocolItems != b.protocolItems || !plainProgress(a.blocks, b.blocks)) return false
        }
        return plainProgress(before.blocks, next.blocks)
    }
    private fun plainProgress(old: List<MessageBlock>, now: List<MessageBlock>): Boolean {
        if (old === now) return true
        if (now.size < old.size || now.size > old.size + 1) return false
        for (index in now.indices) {
            val prior = old.getOrNull(index)
            val block = now[index]
            if (block !== prior && !(block is MessageBlock.Text && (prior == null || prior is MessageBlock.Text))) return false
        }
        return true
    }
    private fun dispatchChanged(streams: Map<ConversationId, Long>? = null) {
        RuntimeDiagnostics.measure(RuntimeDiagnostics.Stage.UI_DISPATCH) {
            val snapshot=synchronized(this) {if(closed) emptyList() else listeners.map {it.key to it.value}}
            snapshot.forEach {(listener,registration)->
                val scoped = synchronized(this) {
                    if (closed || listeners[listener] !== registration) return@forEach
                    if (streams == null) null else streamObservers[listener]
                }
                try { RuntimeDiagnostics.measure(RuntimeDiagnostics.Stage.UI_DISPATCH) {
                    if (streams != null && scoped != null) scoped(streams) else listener()
                } } catch (_:Exception) { /* One observer cannot suppress the others. */ }
            }
        }
    }
    private var changedDispatchPending = false
    private var dispatchTicket: Any? = null
    private var batchDispatchPending = false
    private fun notifyChanged() = enqueueChange(null)
    private fun enqueueChange(stream: ConversationId?, batchEdge: Boolean = false) {
        synchronized(this) {
            if (closed) return
            // Merge ALL owners even if the handler is already queued. Never narrow a
            // mixed batch: controls, timeline, terminal and data changes win.
            if (stream == null) globalChange = true
            else if (!globalChange) changedStreams[stream] = ++streamVersion
            // A batch edge may be shorter than the chunk coalescing window. Bring the
            // existing dispatch forward without waiting for UI or replaying stale state.
            // The delayed callback must not be able to drain a subsequent generation.
            val ticket = dispatchTicket ?: Any().also { dispatchTicket = it }
            if (batchEdge && !batchDispatchPending) {
                batchDispatchPending = true
                changedDispatchPending = true
                handler.post { drainChanges(ticket) }
            }
            if (changedDispatchPending) return
            changedDispatchPending = true
            // Batch model chunks, not reveal frames; Handler also delivers while the display is off.
            handler.postDelayed({ drainChanges(ticket) }, 16L)
        }
    }
    private fun drainChanges(ticket: Any) {
        val updates = synchronized(this) {
            if (dispatchTicket !== ticket) return
            dispatchTicket = null
            batchDispatchPending = false
            changedDispatchPending = false
            val batch = if (globalChange) null else changedStreams
            if (changedStreams.isNotEmpty()) changedStreams = linkedMapOf()
            globalChange = false
            batch
        }
        dispatchChanged(updates)
    }

    /** Real accepted runner events only; no persistence, snapshot replay or model interception.
     * Capture registrations at emission, not delivery: a replacement Activity cannot receive an
     * old owner's queued event. Identity and registration are both checked again on the main thread.
     */
    @Synchronized internal fun observeReasoning(listener:(Message, ModelEvent)->Unit):AutoCloseable {
        val registration=Any()
        if(!closed) reasoningListeners[listener]=registration
        return AutoCloseable { synchronized(this) {
            if(reasoningListeners[listener]===registration) reasoningListeners.remove(listener)
        } }
    }
    /** Synchronous capability revocation, not a queued UI/status notification. Callbacks must be
     * thread-safe and must not wait for the main thread or for runner shutdown. */
    @Synchronized internal fun observeRunRevocation(listener:(Message)->Unit):AutoCloseable {
        if(!closed) runRevocationListeners.add(listener)
        return AutoCloseable { synchronized(this) {runRevocationListeners.remove(listener)} }
    }
    @Synchronized internal fun isRunUnfenced(owner: Message): Boolean =
        !closed && runFor(owner)?.fenced == false

    private val commandApprovals = CommandApprovalGate(
        post = { action -> handler.post { action() } },
        current = { owner -> synchronized(this) {
            !closed && mainRuns[owner.conversationId]?.let { !it.fenced && owner.owns(it.initial) } == true
        } })
    internal fun attachCommandApprovalUi(ui: CommandApprovalUi) = commandApprovals.attach(ui)
    internal fun detachCommandApprovalUi(ui: CommandApprovalUi) = commandApprovals.detach(ui)
    internal fun revokeCommandApproval() = commandApprovals.revoke()

    // All callers hold the controller monitor. Revoke before any potentially slow runner control.
    private fun fenceRun(lifetime:RunResources) {
        if(lifetime.fenced) return
        lifetime.fenced=true
        lifetime.memory.mark(DmrReason.FENCED)
        if (nativeSearchOwner?.runId == lifetime.initial.runId.value && lifetime.presented.status != RunStatus.COMPLETED) {
            nativeSearchOwner = null
            nativeSearchActivity = app.daiyu.android.voice.control.VoiceNativeSearchActivity()
        }
        if (problem == lifetime.reconnectNotice) problem = null
        lifetime.reconnectNotice = null
        reconnectTimeline.values.filter { it.anchor.conversationId == lifetime.initial.conversationId.value &&
            it.anchor.runId == lifetime.initial.runId.value && it.status == "running" }.forEach { previous ->
            val observedAt = reconnectObservedAt.remove(previous.id)
            val delta = observedAt?.let { (android.os.SystemClock.elapsedRealtime() - it).coerceAtLeast(0L) } ?: 0L
            val stopped = previous.copy(status = "stopped",
                elapsedMs = previous.elapsedMs + delta.coerceAtMost(Long.MAX_VALUE - previous.elapsedMs))
            reconnectTimeline[previous.id] = stopped
            persistReconnect(stopped)
        }
        compressionActivitiesById.entries.removeAll {
            val remove = it.value.runId == lifetime.initial.runId.value && it.value.taskId == null
            if (remove) compressionWaitSpans.remove(it.key)?.end()
            remove
        }
        app.daiyu.android.timeline.ChatTimelineStore.changed(lifetime.initial.conversationId.value)
        commandApprovals.revokeRun(lifetime.initial)
        lifetime.browserVisual?.revoke()
        guiEntry?.takeIf { it.assistantId == lifetime.initial.id && it.runId == lifetime.initial.runId &&
            it.conversationId == lifetime.initial.conversationId }?.let { it.revoked = true; it.session?.close() }
        videoSessions[lifetime.initial.runId]?.revoke()
        generationEntry?.takeIf { it.runner === lifetime.runner }?.session?.revokeAdmission()
        runRevocationListeners.toList().forEach { listener ->
            try {listener(lifetime.initial)} catch (_:Exception) { /* Optional feedback only. */ }
        }
    }
    private val nativeSearchListeners = linkedMapOf<(app.daiyu.android.voice.control.VoiceNativeSearchState) -> Unit,
        Pair<VoiceAssistantOwner, Any>>()
    @Synchronized internal fun observeNativeSearch(owner: VoiceAssistantOwner,
        listener: (app.daiyu.android.voice.control.VoiceNativeSearchState) -> Unit): AutoCloseable {
        val registration = owner to Any()
        if (!closed) {
            nativeSearchListeners[listener] = registration
            val initial = nativeSearchState(owner)
            handler.post {
                val current = synchronized(this) { !closed && nativeSearchOwner == owner &&
                    nativeSearchListeners[listener] === registration }
                if (current) try { listener(initial) } catch (_: Exception) { }
            }
        }
        return AutoCloseable { synchronized(this) {
            if (nativeSearchListeners[listener] === registration) nativeSearchListeners.remove(listener)
        } }
    }
    private var nativeSearchOwner: VoiceAssistantOwner? = null
    private var nativeSearchActivity = app.daiyu.android.voice.control.VoiceNativeSearchActivity()
    @Synchronized internal fun nativeSearchState(owner: VoiceAssistantOwner): app.daiyu.android.voice.control.VoiceNativeSearchState =
        if (nativeSearchOwner == owner) nativeSearchActivity.state else app.daiyu.android.voice.control.VoiceNativeSearchState()
    private fun publishNativeSearch(owner: Message, event: ModelEvent.NativeSearch) {
        synchronized(this) {
            if (!isRunUnfenced(owner)) return
            val exact = VoiceAssistantOwner(owner.conversationId.value, owner.runId.value, owner.id.value)
            if (nativeSearchOwner != exact) {
                nativeSearchOwner = exact
                nativeSearchActivity = app.daiyu.android.voice.control.VoiceNativeSearchActivity()
            }
            nativeSearchActivity.accept(event)
            val state = nativeSearchActivity.state
            val targets = nativeSearchListeners.filterValues { it.first == exact }.map { it.key to it.value }
            handler.post {
                targets.forEach { (listener, registration) ->
                    val current = synchronized(this) { !closed && nativeSearchOwner == exact &&
                        nativeSearchListeners[listener] === registration }
                    if (current) try { listener(state) } catch (_: Exception) { }
                }
            }
            notifyChanged()
        }
    }
    private fun publishReasoning(owner:Message,event:ModelEvent) {
        synchronized(this) {
            if(!isRunUnfenced(owner)) return
            val targets=reasoningListeners.toList()
            handler.post {
                targets.forEach { (listener,registration) ->
                    val current=synchronized(this) {
                        reasoningListeners[listener]===registration && isRunUnfenced(owner)
                    }
                    if(current) try { listener(owner,event) } catch (_:Exception) {
                        // Optional feedback must never fail a run or suppress another observer.
                    }
                }
            }
        }
    }
    private fun conversationChildrenEnabled(conversation: Conversation?): Boolean =
        conversation?.let { childPreferences.snapshot(SubAgentConfigKey.Conversation(it.id.value)).enabled } ?: false

    fun send(conversation:Conversation?,text:String):Conversation? {
        if(rejectSynchronousMainSend()) return null
        val token = synchronized(this) {
            if(isMainContextCompressing(conversation?.id) || !idleAvailable() || text.isBlank()) return null
            // Legacy synchronous API; UI hosts should use sendText instead.
            reservePreparation(conversation?.id)
        }
        return try {sendPrepared(token,conversation,text,withChildren = conversationChildrenEnabled(conversation))} finally {finishPreparation(token)}
    }
    // Keep source compatibility for worker callers, never turn a legacy UI call into a
    // blocking wait on summary/network I/O. Main must migrate to the owner-aware sendText API.
    private fun rejectSynchronousMainSend(): Boolean {
        if(Looper.myLooper()!=Looper.getMainLooper()) return false
        synchronized(this) {
            if(!idleAvailable()) return true
            problem="主线程不支持同步发送，请使用异步入口"
        }
        notifyChanged()
        return true
    }
    private data class VoiceReasoningSource(val binding: ConversationModelBinding?, val effort: ReasoningEffort)
    private val voiceReasoningSources = java.util.concurrent.ConcurrentHashMap<ConversationId, VoiceReasoningSource>()
    internal data class VoiceCallReasoning(val owner: ConversationId, val binding: ConversationModelBinding,
        val requestModel: String, val effort: ReasoningEffort)
    internal fun voiceCallReasoning(owner: ConversationId): VoiceCallReasoning {
        require(ConversationDatabase.isTemporaryVoice(owner.value))
        val binding = checkNotNull(database.modelBinding(owner))
        val settings = conversationModelEditing(owner).second.settings
        return VoiceCallReasoning(owner, binding,
            app.daiyu.android.model.ReasoningRequestPolicy.requestModel(settings.model, settings.requestOptions), reasoningPreference.snapshot(owner.value))
    }
    @Synchronized internal fun setVoiceCallReasoning(expected: VoiceCallReasoning, effort: ReasoningEffort): Boolean {
        if (closed || !ready || !voiceReasoningSources.containsKey(expected.owner) ||
            database.modelBinding(expected.owner) != expected.binding) return false
        reasoningPreference.setVoice(expected.owner.value, expected.binding.providerSlotId, expected.binding.localModelIdentity, effort)
        return true
    }
    private fun defaultVoiceReasoning(owner: ConversationId, binding: ConversationModelBinding): ReasoningEffort =
        reasoningPreference.rememberedVoiceModel(binding.providerSlotId, binding.localModelIdentity)
            ?: voiceReasoningSources[owner]?.takeIf { it.binding == binding }?.effort
            ?: reasoningPreference.rememberedModel(binding.providerSlotId, binding.localModelIdentity)

    internal data class VoiceCallStart(val conversation: Conversation, val modelName: String, val needsModelSelection: Boolean = false)
    // The source supplies configuration, not the run owner. The call gets a new conversation.
    @Synchronized internal fun voiceCallCreationAvailable(): Boolean = parallelTextAvailable(null)

    @Synchronized internal fun voiceCallSubmissionAvailable(owner: ConversationId): Boolean =
        voiceReasoningSources.containsKey(owner) && parallelTextAvailable(owner) &&
            pendingTextState == null && !isMainContextCompressing(owner)

    internal fun createVoiceCall(source: ConversationId?, complete: (VoiceCallStart?) -> Unit) {
        val token = synchronized(this) {
            if (voiceCallCreationAvailable()) reservePreparation(null) else null
        }
        if (token == null) { complete(null); return }
        try { executor.execute {
            val value = try { runCatching {
                check(!preparationCancelled(token))
                val inheritedReasoning = reasoningPreference.snapshot(source?.value)
                val temporary = database.create(source?.let(database::assistantId) ?: token.assistantId,
                    modelSource = source, temporaryVoice = true)
                try {
                    voiceReasoningSources[temporary.id] = VoiceReasoningSource(database.modelBinding(source), inheritedReasoning)
                    val binding = database.modelBinding(temporary.id)
                    if (binding == null) reasoningPreference.set(temporary.id.value, inheritedReasoning)
                    else reasoningPreference.set(temporary.id.value, defaultVoiceReasoning(temporary.id, binding))
                    val model = runCatching { freezeConversationProvider(temporary.id).settings.model }.getOrNull()
                    check(!preparationCancelled(token))
                    VoiceCallStart(temporary, model ?: "模型", needsModelSelection = model == null)
                } catch (failure: Exception) {
                    voiceReasoningSources.remove(temporary.id)
                    reasoningPreference.forget(temporary.id.value)
                    database.delete(temporary.id)
                    throw failure
                }
            }.getOrNull() } finally { releasePreparation(token) }
            handler.post { complete(value) }
        } } catch (_: java.util.concurrent.RejectedExecutionException) {
            releasePreparation(token)
            complete(null)
        }
    }

    internal fun discardVoiceCall(owner: ConversationId) {
        require(ConversationDatabase.isTemporaryVoice(owner.value))
        // Remove admission before requesting cancellation; a late recognition cannot restart this call.
        val (token, installedOwner) = synchronized(this) {
            if (voiceReasoningSources.remove(owner) == null) return
            val token = preparation?.takeIf { it.conversationOwner == owner }?.also { it.revoke(PreparationRevocation.VOICE_DISCARD) }
            token to mainRuns[owner]?.takeUnless { it.fenced }?.initial
        }
        token?.cancellation?.cancel()
        if (token != null) replyAdmission.wake()
        installedOwner?.let { stop(it) }
        val attempt = object : Runnable {
            private var failures = 0
            override fun run() {
                // Queue serial database work, but do not wait for any other conversation's model run.
                synchronized(this@ChatController) {
                    if (closed) return // closeStorageWhenIdle recovers all temporary owners.
                    executor.execute { deleteWhenDrained() }
                }
            }

            private fun deleteWhenDrained() {
                synchronized(this@ChatController) {
                    if (closed) return
                    if (preparation?.conversationOwner == owner || owner in idleCompressions || mainRuns.containsKey(owner) ||
                        unacceptedTools.values.any { it.source == owner || it.conversation == owner } ||
                        dataBusy || conversationConfigurations.occupied) {
                        handler.postDelayed(this, 100)
                        return
                    }
                    failedPresentation.remove(owner)
                }
                try {
                    reasoningPreference.forget(owner.value)
                    database.delete(owner)
                    app.daiyu.android.voice.control.VoiceCallTempFiles.clear(application.cacheDir, owner.value)
                } catch (_: Exception) {
                    synchronized(this@ChatController) { problem = "临时语音清理未完成" }
                    if (!closed) handler.postDelayed(this, (500L shl (++failures).coerceAtMost(6)).coerceAtMost(30_000L))
                }
                notifyChanged()
            }
        }
        handler.post(attempt)
    }

    // Derive from the same conversation's installed run, never the global problem banner.
    // A terminal presentation is not a receipt that all tools have stopped.
    private fun RunResources.cleanupSignal(): Signal? {
        if (!fenced && presented.status == RunStatus.RUNNING) return null
        val unknown = deviceCleanup.result as? RunCatalogCloseResult.Unknown
        return when {
            unknown?.reason == "terminal_command_drain_unconfirmed" -> Signal.COMMAND_DRAIN_UNKNOWN
            unknown != null -> Signal.DEVICE_CLEANUP_UNKNOWN
            cleanupFailed || screenImagesCleanupFailed -> Signal.CLEANUP_FAILED
            else -> Signal.CLEANUP_PENDING
        }
    }

    // Only categorical evidence, never the draft, conversation or model identifiers.
    private fun traceComposer(owner: ConversationId?, step: ComposerStep) {
        if (!RuntimeDiagnostics.enabled) return
        RuntimeDiagnostics.composerAdmission(step) {
            synchronized(this@ChatController) {
                if (idleCompressions.isNotEmpty()) add(Signal.IDLE_SUMMARY)
                preparation?.let { add(if (it.conversationOwner == owner) Signal.OWN_PREPARATION else Signal.OTHER_PREPARATION) }
                for (activity in compressionActivitiesById.values) {
                    val same = activity.conversationId == owner?.value
                    add(when {
                        activity.taskId != null -> Signal.CHILD_SUMMARY
                        activity.waiting -> if (same) Signal.OWN_WAIT else Signal.OTHER_WAIT
                        same -> Signal.OWN_SUMMARY
                        else -> Signal.OTHER_SUMMARY
                    })
                }
                if (pendingTextState != null) add(Signal.TEXT_PENDING)
                if (owner != null && replyAdmission.pending(owner)) add(Signal.WAIT_DISPLAY)
                if (activeFor(owner) != null) add(Signal.ACTIVE)
                if (owner in failedPresentation) add(Signal.RECOVERY_REQUIRED)
                if (mainRuns.values.any { !it.allowsParallelConversations }) add(Signal.EXCLUSIVE_RUN)
                if (closed || !ready || recoveryFailed || problem?.startsWith("会话恢复失败") == true) add(Signal.NOT_READY)
                if (dataBusy || catalogDeletionReaders != 0) add(Signal.DATA_BUSY)
                if (conversationConfigurations.occupied) add(Signal.CONFIG_BUSY)
                if (generationEntry != null || guiBlocksConversation(owner) || generationReaders != 0 ||
                    pendingShizuku != null || pendingPlatformAction != null || unacceptedTools.isNotEmpty()) add(Signal.DEVICE_BUSY)
                if (pendingVideoState != null) add(Signal.VIDEO_PENDING)
                mainRuns[owner]?.let {
                    it.cleanupSignal()?.let { reason -> add(Signal.FENCED); add(reason) }
                    if (it.browserVisual?.automationHeld == true) add(Signal.BROWSER_HELD)
                    if (it.initial.runId in videoSessions) add(Signal.VIDEO_SESSION)
                }
            }
        }
    }

    /** Queue admission only. Completion is delivered on main, even if close wins after commit.
     * Compare ALL owner fields before touching the editor. No callback clears a draft itself.
     * The host must persist text before admission and freeze that revision until completion. */
    internal fun sendText(conversation: Conversation?, editorGeneration: Long, draftRevision: Long,
        text: String, ticket: TextSendTicket = TextSendTicket(), voiceConversation: Boolean = false, complete: (TextSendResult) -> Unit): Boolean {
        val textTiming = if (voiceConversation) null else TextSendTiming.begin()
        val owner = TextSendOwner(conversation?.id, editorGeneration, draftRevision)
        val retry: MemoryRecovery?
        val token = synchronized(this) {
            val temporaryVoice = conversation?.id?.value?.let { ConversationDatabase.isTemporaryVoice(it) } == true
            if (voiceConversation != temporaryVoice || text.isBlank() || editorGeneration < 0 || draftRevision < 0) return false
            retry = if (voiceConversation) null else memoryRecoveries[owner.conversationId]
            val available = if (voiceConversation) voiceCallSubmissionAvailable(checkNotNull(conversation).id)
                else parallelTextAvailable(conversation?.id, retry) && pendingTextState == null && !isMainContextCompressing(conversation?.id)
            if (!voiceConversation) {
                traceComposer(owner.conversationId, if (available) ComposerStep.SEND_RESERVED else ComposerStep.SEND_BUSY)
                ticket.recoveryNotice = if (available) null else recoveryNotice(owner.conversationId)
            }
            if (!available) return false
            reservePreparation(conversation?.id, ticket).also {
                it.parallelText = !voiceConversation
                it.chatSendAttempt = !voiceConversation
                pendingTextState = TextSendState(ticket, owner, text,
                    waitingForPresentation = conversation?.id?.let(replyAdmission::pending) == true,
                    survivesActivityDestroy = !voiceConversation)
                if (!voiceConversation) it.videoEditor = ControllerVideoEditor(conversation?.id?.value, editorGeneration, draftRevision, text, true)
            }
        }
        textTiming?.reached(TextPoint.RESERVED)
        try { executor.execute {
            if (!voiceConversation) traceComposer(owner.conversationId, ComposerStep.SEND_WORKER)
            textTiming?.enter()
            val result = try {
                val saved = try {
                    if (voiceConversation) {
                        val target = checkNotNull(conversation)
                        check(!preparationCancelled(token))
                        database.draft(target.id, text)
                    }
                    if (retry != null && (preparationCancelled(token) || !finishMemoryRecovery(retry))) {
                        token.localSendError = retry.shown.error
                        null
                    } else {
                        val withChildren = !voiceConversation && conversationChildrenEnabled(conversation)
                        textTiming?.reached(TextPoint.PREPARE)
                        sendPrepared(token,conversation,text,withChildren=withChildren,expectedDraftText=text,voiceConversation=voiceConversation)
                    }
                } catch (_: Exception) { null }
                when {
                    saved != null -> TextSendResult.Accepted(owner,saved,token.admittedVoiceOwner,token.admittedUserId)
                    token.persistenceUnconfirmed -> TextSendResult.Unknown(owner)
                    else -> TextSendResult.Rejected(owner)
                }
            } catch (failure: Throwable) {
                textTiming?.finish(TextSendTiming.Outcome.ABORTED)
                throw failure
            }
            textTiming?.finish(when (result) {
                is TextSendResult.Accepted -> TextSendTiming.Outcome.ACCEPTED
                is TextSendResult.Rejected -> TextSendTiming.Outcome.REJECTED
                is TextSendResult.Unknown -> TextSendTiming.Outcome.UNKNOWN
            })
            if (!voiceConversation) traceComposer(owner.conversationId, when (result) {
                is TextSendResult.Accepted -> ComposerStep.SEND_ACCEPTED
                is TextSendResult.Rejected -> ComposerStep.SEND_REJECTED
                is TextSendResult.Unknown -> ComposerStep.SEND_UNKNOWN
            })
            synchronized(this) {
                if (pendingTextState?.ticket === ticket) pendingTextState = pendingTextState?.copy(result = result)
            }
            finishPreparation(token)
            handler.post { try { complete(result) } catch (_: Exception) {} }
        } } catch (_: java.util.concurrent.RejectedExecutionException) {
            synchronized(this) { if (pendingTextState?.ticket === ticket) pendingTextState = null }
            finishPreparation(token); return false
        }
        return true
    }
    internal fun detachTextSendUi(ticket: TextSendTicket) {
        val survives = synchronized(this) {
            pendingTextState?.let { it.ticket === ticket && it.survivesActivityDestroy } == true
        }
        if (!survives) cancelTextSend(ticket, PreparationRevocation.TEXT_UI_DETACH)
    }
    /** Cancellation is scoped to the original editor submission, never a later preparation. */
    internal fun cancelTextSend(ticket: TextSendTicket): Boolean =
        cancelTextSend(ticket, PreparationRevocation.TEXT_CANCEL)

    private fun cancelTextSend(ticket: TextSendTicket, source: PreparationRevocation): Boolean {
        synchronized(this) { guiEntry?.takeIf { it.textTicket === ticket } }?.let { return cancelGui(it) }
        val token = synchronized(this) {
            preparation?.takeIf { it.textTicket === ticket }?.also { it.revoke(source); it.video?.revoke() }
        } ?: return false
        token.cancellation.cancel()
        replyAdmission.wake()
        token.browser?.cancel()
        token.mcp?.cancel()
        return true
    }
    /** Optional entry point. Ordinary send()/sendImages() never grant Shizuku access.
     * Reservation performs no I/O and blocks other sends until rejected or submitted.
     * Parent must discard this preview if it changes the conversation or editor revision.
     */
    @Synchronized internal fun prepareShizukuSend(conversation:Conversation?, text:String,
        command:String, uidInput:String, timeoutInput:String):ControllerShizukuPreparation? {
        if(!idleAvailable()) return null
        val uid=ControllerShizukuPreparation.parseUid(uidInput) ?: return null
        val timeout=ControllerShizukuPreparation.parseTimeout(timeoutInput) ?: return null
        val preview=runCatching {ControllerShizukuPreparation(conversation,text,uid,command,timeout)}.getOrNull()
            ?: return null
        pendingShizukuToken=reservePreparation(conversation?.id);pendingShizuku=preview;notifyChanged()
        return preview
    }
    internal fun rejectShizuku(preview:ControllerShizukuPreparation) {
        val (draft, token)=synchronized(this) {
            if(pendingShizuku!==preview) return
            val token=checkNotNull(pendingShizukuToken)
            token.revoke(PreparationRevocation.SHIZUKU)
            (!preview.isSubmitted()) to token
        }
        token.cancellation.cancel()
        preview.cancel()
        // A submitted worker, possibly in connect(), retains ownership until its own cleanup.
        if(draft) finishShizukuPreparation(preview,installed=false)
    }
    /** The original explicit command submission authorizes the immutable plan and queues one attempt;
     * acceptance is the database receipt in complete, NOT a guarantee of command completion.
     * No Shizuku permission prompt, probe, new call ID or automatic retry occurs here.
     */
    internal fun confirmShizukuSend(preview:ControllerShizukuPreparation,
        complete:(Conversation?)->Unit):Boolean {
        val (token, authorization)=synchronized(this) {
            if(closed || pendingShizuku!==preview || pendingShizukuToken?.revoked!=false ||
                preview.isSubmitted() || preview.isCancelled()) return false
            checkNotNull(pendingShizukuToken) to preview.approve().also {notifyChanged()}
        }
        try {executor.execute {
            val saved=try {
                if(preview.isCancelled()) null else sendPrepared(token,preview.conversation,preview.messageText,
                    shizukuPreparation=preview,shizukuAuthorization=authorization)
            } catch (_:Exception) {
                synchronized(this) {problem="Shizuku 运行准备失败";notifyChanged()}
                null
            }
            val installed=synchronized(this) {runById(preview.runId) != null}
            finishShizukuPreparation(preview,installed)
            handler.post { try {complete(saved)} catch (_:Exception) {} }
        }} catch (_:java.util.concurrent.RejectedExecutionException) {
            preview.cancel();finishShizukuPreparation(preview,installed=false);return false
        }
        return true
    }
    private fun finishShizukuPreparation(preview:ControllerShizukuPreparation,installed:Boolean) {
        fun release() = synchronized(this) {
            if(pendingShizuku===preview) {
                val token=checkNotNull(pendingShizukuToken)
                pendingShizuku=null
                pendingShizukuToken=null
                finishPreparation(token)
            }
        }
        if(installed) release() else preview.closeWithResult { result ->
            when(result) {
                app.daiyu.android.shizuku.ShizukuCloseResult.Drained -> release()
                is app.daiyu.android.shizuku.ShizukuCloseResult.Unknown -> synchronized(this) {
                    // Keep preparation and storage pinned. Stop/close must not reopen this run.
                    if(pendingShizuku===preview) {
                        problem="Shizuku 清理结果未确认"
                        notifyChanged()
                    }
                }
            }
        }
    }
    // AC037: prepare is validation only; explicit confirmation issues ONE exact grant.
    @Synchronized internal fun preparePlatformAction(conversation: Conversation?, text: String,
        kind: app.daiyu.android.platform.actions.PlatformActionKind, arguments: String): ControllerPlatformActionPreparation? {
        if (!idleAvailable()) return null
        val preview = runCatching {
            ControllerPlatformActionPreparation(conversation, text,
                app.daiyu.android.platform.actions.PlatformAction.parse(kind, arguments), platformActions,
                { taskSurfaceStore }, application.packageName,
                clockTarget = {
                    val action = if (kind == app.daiyu.android.platform.actions.PlatformActionKind.ALARM)
                        android.provider.AlarmClock.ACTION_SET_ALARM else android.provider.AlarmClock.ACTION_SET_TIMER
                    android.content.Intent(action).resolveActivity(application.packageManager)?.packageName
                })
        }.getOrNull() ?: return null
        pendingPlatformToken = reservePreparation(conversation?.id)
        pendingPlatformAction = preview
        notifyChanged()
        return preview
    }
    internal fun preparePlatformActionLocation(preview: ControllerPlatformActionPreparation,
        complete: (app.daiyu.android.tasksurface.TaskSurfaceDecision) -> Unit): Boolean {
        synchronized(this) {
            if (closed || pendingPlatformAction !== preview || preview.cancelled || preview.submitted || !preview.requiresLocation) return false
        }
        return try {
            executor.execute {
                val decision = try { preview.freezeLocationOnWorker() } catch (_: Exception) {
                    app.daiyu.android.tasksurface.TaskSurfaceDecision.NotExecuted("CLOCK_LOCATION_UNAVAILABLE", "时钟位置准备失败")
                }
                handler.post { complete(decision) }
            }
            true
        } catch (_: java.util.concurrent.RejectedExecutionException) { false }
    }
    internal fun rejectPlatformAction(preview: ControllerPlatformActionPreparation) {
        val token = synchronized(this) {
            if (pendingPlatformAction !== preview) null
            else pendingPlatformToken?.also { it.revoke(PreparationRevocation.PLATFORM_ACTION) }
        }
        preview.cancel()
        token?.cancellation?.cancel()
        val installed = synchronized(this) { runById(preview.runId) }
        installed?.let(::stopRun)
        if (!preview.submitted && token != null) finishPlatformAction(preview)
    }
    internal fun confirmPlatformAction(preview: ControllerPlatformActionPreparation,
        complete: (Conversation?) -> Unit): Boolean {
        val token = synchronized(this) {
            if (closed || pendingPlatformAction !== preview || preview.submitted || preview.cancelled ||
                pendingPlatformToken?.revoked != false ||
                (preview.requiresLocation && preview.location?.ready(app.daiyu.android.tasksurface.TaskSurface.FOREGROUND) == null)) return false
            if (runCatching { preview.authorizeForSubmission() }.isFailure) return false
            checkNotNull(pendingPlatformToken)
        }
        try { executor.execute {
            val saved = try {
                if (preview.cancelled) null else sendPrepared(token, preview.conversation, preview.messageText,
                    expectedDraftText = preview.text, platformAction = preview)
            } catch (_: Exception) {
                synchronized(this) { problem = "系统操作准备失败"; notifyChanged() }
                null
            }
            finishPlatformAction(preview)
            handler.post { try { complete(saved) } catch (_: Exception) {} }
        } } catch (_: java.util.concurrent.RejectedExecutionException) {
            preview.cancel(); finishPlatformAction(preview); return false
        }
        return true
    }
    private fun finishPlatformAction(preview: ControllerPlatformActionPreparation) {
        fun release() = synchronized(this) {
            if (pendingPlatformAction === preview) {
                val token = checkNotNull(pendingPlatformToken)
                pendingPlatformAction = null; pendingPlatformToken = null
                finishPreparation(token)
            }
        }
        // Installed scope belongs to the original RunResources and its existing owner-drain.
        if (synchronized(this) { runById(preview.runId) != null }) release()
        else preview.scope?.observeClose { result ->
            if (result == RunCatalogCloseResult.Drained) release()
            else synchronized(this) {
                problem = "系统操作结果未确认"
                notifyChanged()
            }
        } ?: release()
    }

    private fun closeSummaryPreparationSafely(value: app.daiyu.android.context.RuntimeSummaryPreparation?) {
        try { value?.close() }
        catch (_: Exception) {
            synchronized(this) {
                recoveryFailed = true
                problem = "摘要用量清理未确认"
                notifyChanged()
            }
        }
    }
    // Preflight can fail without any persisted message. Retain only the last attempt for each
    // conversation (including the unsaved draft), not a global error or a fabricated reply.
    private val localSendFailures = linkedMapOf<ConversationId?, app.daiyu.android.ui.screens.chat.conversation.LocalSendFailure>()
    @Synchronized internal fun localSendFailure(owner: ConversationId?) = localSendFailures[owner]

    @Synchronized internal fun recordLocalSendFailure(owner: ConversationId?, id: String, details: String) {
        if (closed) return
        localSendFailures.remove(owner)
        localSendFailures[owner] = app.daiyu.android.ui.screens.chat.conversation.LocalSendFailure(id, details)
        if (localSendFailures.size > 48) localSendFailures.remove(localSendFailures.keys.first())
        notifyChanged()
    }

    private fun publishLocalSendFailure(token: Preparation) {
        synchronized(this) {
            val receipt = token.textTicket?.let { ticket -> pendingTextState?.takeIf { it.ticket === ticket }?.result }
            val trackedChatSend = token.chatSendAttempt || receipt is TextSendResult.Rejected || receipt is TextSendResult.Unknown
            if (closed || preparation !== token || !trackedChatSend || token.admittedUserId != null ||
                token.conversationOwner?.value?.let { ConversationDatabase.isTemporaryVoice(it) } == true ||
                token.localSendErrorPublished || receipt is TextSendResult.Accepted) return
            token.localSendErrorPublished = true
            val details = when {
                receipt is TextSendResult.Unknown || token.persistenceUnconfirmed -> "发送结果未确认"
                token.localSendError != null -> checkNotNull(token.localSendError)
                token.revoked || token.cancellation.isCancelled -> "发送准备已取消"
                else -> "本次发送未受理"
            }
            recordLocalSendFailure(token.conversationOwner,
                token.localSendFailureId ?: token.textTicket?.previewKey ?: token.revisionKey ?: UUID.randomUUID().toString(), details)
        }
    }

    private fun finishPreparation(token: Preparation) {
        publishLocalSendFailure(token)
        if (token.mcpCatalog == null) token.mcp?.cancel()
        // Accepted READY belongs to RunResources until the first checkpoint (or final drain).
        // Clearing the editor preparation lane must NOT cancel the handoff.
        if (!token.summaryTransferred) closeSummaryPreparationSafely(token.summaryPreparation)
        val gui = synchronized(this) { token.gui?.takeIf { preparation === token && guiEntry === it && it.catalog == null } }
        if (gui != null) {
            gui.session?.close()
            if (gui.session?.releaseConfirmed == false) {
                if (token.cleanupDeadline == 0L) token.cleanupDeadline = android.os.SystemClock.uptimeMillis() + 30_000
                if (android.os.SystemClock.uptimeMillis() < token.cleanupDeadline)
                    handler.postDelayed({ finishPreparation(token) }, 50)
                else synchronized(this) {
                    problem = "无法确认屏幕控制权是否已释放"
                    notifyChanged()
                }
                return
            }
            synchronized(this) { if (guiEntry === gui && !gui.persistenceUnknown) {
                gui.taskSurface.end()
                guiEntry = null
            } }
        }
        val installed = synchronized(this) { token.video?.assistant?.let(::runFor) != null }
        if (!installed) token.video?.revoke()
        val job = token.terminalJob
        if (job != null && token.terminalCatalog == null) {
            val start = synchronized(this) {
                if (token.terminalCleanupStarted) false else { token.terminalCleanupStarted = true; true }
            }
            if (start) Thread({
                val drained = try { job.cleanupOnWorker() } catch (_: Exception) { false }
                if (drained) releasePreparation(token) else synchronized(this) {
                    problem = "固定命令任务清理结果未确认"
                    notifyChanged()
                }
            }, "terminal-job-preparation-drain").apply { isDaemon = true; start() }
            return
        }
        val terminal = token.terminal
        if (token.terminalCatalog == null && ((terminal != null && terminal.state != ControllerTerminalPreparation.State.DRAINED) ||
                (terminal == null && token.terminalLaunch is TerminalPtyLaunch.Linux))) {
            val start = synchronized(this) {
                if (token.terminalCleanupStarted) false else { token.terminalCleanupStarted = true; true }
            }
            if (start) Thread({
                val drained = try {
                    val transferred = token.terminalRun
                    if (transferred != null) {
                        transferred.binding.close()
                        transferred.binding.awaitTermination(30_000)
                    } else if (terminal != null) {
                        terminal.cancel()
                        terminal.awaitCleanupOnWorker(30_000)
                    } else {
                        (token.terminalLaunch as TerminalPtyLaunch.Linux).close()
                        true
                    }
                } catch (_: Exception) { false }
                if (drained) releasePreparation(token) else synchronized(this) {
                    problem = "终端清理结果未确认"
                    notifyChanged()
                }
            }, "terminal-preparation-drain").apply { isDaemon = true; start() }
            return
        }
        finishNonTerminalPreparation(token)
    }
    private fun releasePreparation(token: Preparation) {
        releaseWorkspace(token)
        synchronized(this) {
            if (preparation !== token) return
            releaseExecutionPreparation(token)
            preparation = null
            pendingImage = null
            if (closed) closeStorageWhenIdle() else notifyChanged()
        }
    }
    private fun releaseExecutionPreparation(token: Preparation) {
        if (!token.executionTransferred) token.execution?.let(app.daiyu.android.execution.UserExecutionService::release)
        token.execution = null
    }
    private fun finishNonTerminalPreparation(token: Preparation) {
        val browser = token.browser
        if (browser != null && browser.state != ControllerBrowserPreparation.State.TRANSFERRED) {
            if (!browser.isCancelled) browser.cancel()
            when (browser.pollCleanup()) {
                RunCatalogCloseResult.Drained -> Unit
                is RunCatalogCloseResult.Unknown -> {
                    synchronized(this) {
                        problem = "浏览器准备资源清理结果未确认"
                        notifyChanged()
                    }
                    return
                }
                null -> {
                    if (token.cleanupDeadline == 0L) token.cleanupDeadline = android.os.SystemClock.uptimeMillis() + 30_000
                    if (android.os.SystemClock.uptimeMillis() < token.cleanupDeadline) {
                        handler.postDelayed({ finishPreparation(token) }, 100)
                    } else synchronized(this) {
                        problem = "浏览器准备资源清理结果未确认"
                        notifyChanged()
                    }
                    return
                }
            }
        }
        releaseWorkspace(token)
        synchronized(this) {
            if (preparation !== token) return
            releaseExecutionPreparation(token)
            preparation = null
            pendingImage = null
            if (closed) closeStorageWhenIdle() else notifyChanged()
        }
    }

    private var guiEntry: ControllerGuiEntry? = null
    @Synchronized internal fun guiEntry(): ControllerGuiEntry? = guiEntry
    private fun installedGui(entry: ControllerGuiEntry): Boolean = entry.accepted && !entry.persistenceUnknown &&
        mainRuns[entry.conversationId]?.let { run -> run.initial.id == entry.assistantId &&
            run.initial.runId == entry.runId && run.tools === entry.catalog } == true
    @Synchronized internal fun guiRunInstalled(entry: ControllerGuiEntry): Boolean = guiEntry === entry && installedGui(entry)
    @Synchronized internal fun guiBlocksConversation(conversation: ConversationId?): Boolean =
        guiEntry?.let { it.conversationId == conversation || !installedGui(it) } == true

    /** Reserve only: no screen lease, overlay, model, or durable acceptance. The original entry
     * is the location owner and must be retained while its one frozen decision is pending. */
    @Synchronized internal fun prepareGuiSend(conversation: Conversation?, editor: TextSendOwner, text: String,
        operation: app.daiyu.android.gui.GuiOperation, input: String?, targetPackage: String? = null): ControllerGuiEntry? {
        if (!screenControl.enabled(conversation?.id?.value) || !parallelTextAvailable(conversation?.id) ||
            guiEntry != null || pendingTextState != null) return null
        val entry = runCatching { ControllerGuiEntry(conversation, editor, text, operation, input, targetPackage) }
            .getOrNull() ?: return null
        entry.taskSurface = ControllerTaskSurface(entry, taskSurfaceStore, application.packageName,
            targetPackage, backgroundSupported = false) {
            synchronized(this) { !closed && guiEntry === entry && !entry.revoked }
        }
        guiEntry = entry
        reservePreparation(conversation?.id).gui = entry
        notifyChanged()
        return entry
    }

    /** The foreground backend is opened separately, only after the retained location decision.
     * Main and direct Controller callers use the same gate; reservation itself is not permission. */
    internal fun openPreparedGui(entry: ControllerGuiEntry): Boolean {
        check(Looper.myLooper() === Looper.getMainLooper())
        synchronized(this) {
            val token = preparation ?: return false
            if (!screenControl.enabled(entry.conversation?.id?.value) ||
                closed || guiEntry !== entry || token.gui !== entry || entry.revoked || entry.submitted || token.revoked ||
                entry.session != null || pendingTextState != null) return false
        }
        val ready = entry.taskSurface.ready(TaskSurface.FOREGROUND) ?: return false
        val opened = try { app.daiyu.android.gui.GuiRuntime.openForUser(
            app.daiyu.android.gui.GuiOwner(entry.sessionId, entry.runId.value),
            targetPackage = entry.targetPackage, selfTarget = ready.selfTarget, surfaceOwner = entry) }
        catch (_: Exception) { app.daiyu.android.gui.GuiResult.Rejected("GUI_HOST_UNAVAILABLE") }
        if (opened !is app.daiyu.android.gui.GuiResult.Value) {
            cancelGui(entry)
            return false
        }
        synchronized(this) {
            entry.session = opened.value // Retain before overlay attachment, including a late cancellation.
            if (closed || guiEntry !== entry || entry.revoked || preparation?.takeIf { it.gui === entry }?.revoked != false) {
                opened.value.close()
                return false
            }
        }
        notifyChanged()
        return true
    }

    internal fun cancelGui(entry: ControllerGuiEntry): Boolean {
        val (running, token) = synchronized(this) {
            if (guiEntry !== entry) return false
            entry.revoked = true
            entry.session?.close() // synchronous admission fence; physical release is separately observed
            val pending = preparation?.takeIf { it.gui === entry }?.also { it.revoke(PreparationRevocation.GUI) }
            val running = mainRuns[entry.conversationId]?.takeIf { it.initial.id == entry.assistantId &&
                it.initial.runId == entry.runId && it.initial.conversationId == entry.conversationId }
                ?.also { fenceRun(it) }
            running to pending
        }
        token?.cancellation?.cancel()
        if (running != null) stopRun(running)
        else if (!entry.submitted && token != null) finishPreparation(token)
        return true
    }

    internal fun sendGui(entry: ControllerGuiEntry, delivery: app.daiyu.android.gui.GuiConfirmedDelivery,
        ticket: TextSendTicket, complete: (TextSendResult) -> Unit): Boolean {
        val token = synchronized(this) {
            val current = preparation ?: return false
            if (!screenControl.enabled(entry.conversation?.id?.value) ||
                closed || guiEntry !== entry || current.gui !== entry || entry.revoked || entry.submitted || current.revoked ||
                entry.taskSurface.ready(TaskSurface.FOREGROUND) == null ||
                pendingTextState != null || entry.session !== delivery.session ||
                delivery.session.identity != app.daiyu.android.gui.GuiOwner(entry.sessionId, entry.runId.value) ||
                delivery.action.operation != entry.operation || delivery.action.text != entry.input ||
                delivery.action.observationId != delivery.observation.observationId ||
                delivery.writes != setOf(delivery.action.effect(delivery.session.identity))) return false
            entry.delivery = delivery
            entry.submitted = true
            entry.textTicket = ticket
            current.submitted = true
            current.textTicket = ticket
            pendingTextState = TextSendState(ticket, entry.editor, entry.text, waitingForPresentation = entry.editor.conversationId?.let(replyAdmission::pending) == true)
            current
        }
        try { executor.execute {
            val saved = try { sendPrepared(token, entry.conversation, entry.text,
                expectedDraftText = entry.text, gui = entry) } catch (_: Exception) { null }
            val result = when {
                saved != null -> TextSendResult.Accepted(entry.editor, saved)
                token.persistenceUnconfirmed -> TextSendResult.Unknown(entry.editor)
                else -> TextSendResult.Rejected(entry.editor)
            }
            synchronized(this) {
                if (pendingTextState?.ticket === ticket) pendingTextState = pendingTextState?.copy(result = result)
            }
            finishPreparation(token)
            handler.post { try { complete(result) } catch (_: Exception) {} }
        } } catch (_: java.util.concurrent.RejectedExecutionException) {
            synchronized(this) { if (pendingTextState?.ticket === ticket) pendingTextState = null }
            cancelGui(entry); finishPreparation(token); return false
        }
        return true
    }

    private fun committedScreenshotOnWorker(owner: app.daiyu.android.ui.screens.chat.conversation.WorkStepOwnerUi,
        callId: String): app.daiyu.android.domain.runtime.ToolRecord? {
        return DatabaseTransactions { database.readableDatabase }.run { db ->
            app.daiyu.android.storage.RecentReadTiming.tag(app.daiyu.android.storage.RecentReadTiming.Source.SCREENSHOT)
            val message = database.storedMessage(db, ConversationId(owner.conversationId), owner.messageId)
            check(message.role == Message.ASSISTANT_ROLE && message.id.value == owner.messageId &&
                message.conversationId.value == owner.conversationId && message.runId.value == owner.runId)
            app.daiyu.android.storage.CheckpointDisplayEvidence.screenshot(db, message, callId)
        }
    }

    private val toolScreenshotPreviews = ToolScreenshotPreviewCache()

    // Drop only the LRU's references, not displayed bitmaps or the original receipt.
    internal fun trimScreenshotPreviews() = toolScreenshotPreviews.clear()

    internal fun cachedToolScreenshot(owner: app.daiyu.android.ui.screens.chat.conversation.WorkStepOwnerUi,
        callId: String): ToolScreenshotPreviewCache.Preview? = synchronized(this) {
        if (closed || !ready || dataBusy) null else
            toolScreenshotPreviews[ToolScreenshotPreviewCache.Key(owner, callId, dataRevision, screenScreenshotRevision)]
    }

    internal fun toolScreenshotPreviewCurrent(expectedDataRevision: Long, expectedScreenshotRevision: Long): Boolean =
        synchronized(this) { !closed && ready && !dataBusy && dataRevision == expectedDataRevision &&
            screenScreenshotRevision == expectedScreenshotRevision }

    internal fun loadToolScreenshotOriginal(owner: app.daiyu.android.ui.screens.chat.conversation.WorkStepOwnerUi,
        callId: String, expectedDataRevision: Long, expectedScreenshotRevision: Long,
        complete: (ToolScreenshotOriginal?) -> Unit): Boolean {
        check(Looper.myLooper() == Looper.getMainLooper())
        synchronized(this) {
            if (!toolScreenshotPreviewCurrent(expectedDataRevision, expectedScreenshotRevision)) return false
            generationReaders++
        }
        try { screenshotExecutor.execute {
            val original = runCatching {
                val record = committedScreenshotOnWorker(owner, callId) ?: return@runCatching null
                check(record.disposition == app.daiyu.android.domain.runtime.ToolDisposition.SUCCEEDED)
                if (record.invocation.name == "screen") {
                    val output = checkNotNull(record.result)
                    val asset = org.json.JSONObject(output).optJSONObject("image_asset")
                    if (asset?.optBoolean("temporary") == true && screenToolImages.wasCleared(owner.conversationId, owner.runId))
                        return@runCatching null
                    val image = app.daiyu.android.media.NativeScreenImage.parse(record.invocation.name,
                        record.invocation.arguments, output) { receipt ->
                        screenToolImages.read(owner.conversationId, callId, receipt, owner.runId)
                    } ?: return@runCatching null
                    ToolScreenshotOriginal(image.bytes, "image/png")
                } else {
                    check(org.json.JSONObject(record.invocation.arguments).optString("action") == "screenshot")
                    val receipt = org.json.JSONObject(checkNotNull(record.result)).getJSONObject("screenshot_receipt")
                    val bytes = app.daiyu.android.media.BrowserScreenshotStore(application.filesDir, application.cacheDir).read(
                        app.daiyu.android.media.BrowserScreenshotStore.Binding(owner.conversationId, owner.messageId,
                            owner.runId, record.invocation.id.value, record.invocation.name, record.invocation.arguments), receipt)
                    ToolScreenshotOriginal(bytes, "image/jpeg")
                }
            }.getOrNull()
            handler.post {
                val valid = synchronized(this) {
                    generationReaders--
                    if (closed) closeStorageWhenIdle()
                    toolScreenshotPreviewCurrent(expectedDataRevision, expectedScreenshotRevision)
                }
                complete(original.takeIf { valid })
            }
        } } catch (_: java.util.concurrent.RejectedExecutionException) {
            synchronized(this) { generationReaders--; if (closed) closeStorageWhenIdle() }
            return false
        }
        return true
    }

    internal fun loadToolScreenshot(owner: app.daiyu.android.ui.screens.chat.conversation.WorkStepOwnerUi,
        callId: String, complete: (android.graphics.Bitmap?, Boolean) -> Unit): Boolean {
        check(Looper.myLooper() == Looper.getMainLooper())
        val (key, cached) = synchronized(this) {
            if (closed || !ready || dataBusy) return false
            val key = ToolScreenshotPreviewCache.Key(owner, callId, dataRevision, screenScreenshotRevision)
            val preview = toolScreenshotPreviews[key]
            if (preview == null) generationReaders++
            key to preview
        }
        if (cached != null) { complete(cached.image, cached.cleared); return true }
        try { screenshotExecutor.execute {
            var cleared = false
            val image = runCatching {
                val record = committedScreenshotOnWorker(owner, callId) ?: return@runCatching null
                if (record.invocation.name == "screen") {
                    val asset = record.result?.let { org.json.JSONObject(it).optJSONObject("image_asset") }
                    cleared = asset?.optBoolean("temporary") == true && screenToolImages.wasCleared(owner.conversationId, owner.runId)
                    if (cleared) null else app.daiyu.android.ui.ToolScreenshotReceipt.decode(record) { receipt ->
                        screenToolImages.read(owner.conversationId, callId, receipt, owner.runId)
                    }
                } else {
                    check(record.disposition == app.daiyu.android.domain.runtime.ToolDisposition.SUCCEEDED &&
                        org.json.JSONObject(record.invocation.arguments).optString("action") == "screenshot")
                    val receipt = org.json.JSONObject(checkNotNull(record.result)).getJSONObject("screenshot_receipt")
                    app.daiyu.android.media.BrowserScreenshotStore(application.filesDir, application.cacheDir).thumbnail(
                        app.daiyu.android.media.BrowserScreenshotStore.Binding(owner.conversationId, owner.messageId,
                            owner.runId, record.invocation.id.value, record.invocation.name, record.invocation.arguments), receipt)
                }
            }.getOrNull()
            handler.post {
                val valid = synchronized(this) {
                    generationReaders--
                    if (closed) closeStorageWhenIdle()
                    val current = !closed && !dataBusy && dataRevision == key.dataRevision &&
                        screenScreenshotRevision == key.screenshotRevision
                    if (current) toolScreenshotPreviews.put(key, image, cleared)
                    current
                }
                if (!valid) image?.recycle()
                complete(if (valid) image else null, valid && cleared)
            }
        } } catch (_: java.util.concurrent.RejectedExecutionException) {
            synchronized(this) { generationReaders-- }; return false
        }
        return true
    }

    @Synchronized internal fun hasBrowserVisual(owner: app.daiyu.android.ui.screens.chat.conversation.WorkStepOwnerUi): Boolean =
        mainRuns[ConversationId(owner.conversationId)]?.let { !closed && ready && !dataBusy && !it.fenced && it.browserVisual != null &&
            it.initial.conversationId.value == owner.conversationId && it.initial.id.value == owner.messageId &&
            it.initial.runId.value == owner.runId } == true

    internal fun openBrowserVisual(conversation: ConversationId,
        expectedOwner: app.daiyu.android.ui.screens.chat.conversation.WorkStepOwnerUi? = null,
        onTakeoverConfirmed: () -> Unit = {},
    ): ControllerBrowserVisual.Visit? {
        check(Looper.myLooper() == Looper.getMainLooper())
        val original = synchronized(this) {
            mainRuns[conversation]?.takeIf { !closed && ready && !dataBusy && !it.fenced &&
                it.initial.conversationId == conversation && (expectedOwner == null ||
                    (it.initial.id.value == expectedOwner.messageId && it.initial.runId.value == expectedOwner.runId &&
                        it.initial.conversationId.value == expectedOwner.conversationId)) }?.browserVisual
        } ?: return null
        return original.openVisit(onTakeoverConfirmed)
    }

    @Synchronized internal fun browserPreparation(): ControllerBrowserPreparation? = preparation?.browser

    @Synchronized internal fun terminalPreparation(): ControllerTerminalPreparation? = preparation?.terminal
    @Synchronized internal fun terminalJobPreparation(): ControllerTerminalJobPreparation? = preparation?.terminalJob

    // Live handles survive their catalog, but not loss of the original app process.
    // Bounded fail-closed retention; never evict UNKNOWN evidence to create dispatch capacity.
    private val retainedTerminalJobs = mutableListOf<TerminalJobSession>()
    // Distinct from mainRuns and configuration task owners. Only actual resource conflicts consult it.
    private val managedTerminalJobs = linkedMapOf<TerminalJobSession, java.nio.file.Path>()
    private val terminalWorkspaceMutations = mutableSetOf<java.nio.file.Path>()
    internal class TerminalWorkspaceInUse : IllegalStateException("workspace_in_use_by_terminal_job")

    private fun workspaceOverlaps(a: java.nio.file.Path, b: java.nio.file.Path) = a.startsWith(b) || b.startsWith(a)

    private inline fun <T> withTerminalWorkspaceMutation(entry: app.daiyu.android.workspace.PrivateWorkspaceFiles.Entry,
        name: String?, work: () -> T): T {
        val root = app.daiyu.android.workspace.PrivateWorkspacePaths(application.filesDir).ensureRoot().toPath()
        val source = root.resolve(entry.relative).normalize()
        require(source != root && source.startsWith(root))
        val destination = name?.let { source.resolveSibling(it).normalize() }
        val paths = setOfNotNull(source, destination)
        synchronized(this) {
            if (paths.any { path -> terminalConflict(null, path) || managedTerminalJobs.values.any { workspaceOverlaps(path, it) } })
                throw TerminalWorkspaceInUse()
            check(paths.none { path -> terminalWorkspaceMutations.any { workspaceOverlaps(path, it) } }) {
                "workspace_mutation_in_progress"
            }
            terminalWorkspaceMutations.addAll(paths)
        }
        try { return work() }
        finally { synchronized(this) { terminalWorkspaceMutations.removeAll(paths) } }
    }

    @Synchronized private fun retainOrdinaryTerminalJob(assistant: Message, session: TerminalJobSession,
        workspace: java.nio.file.Path): Boolean {
        if (!isRunUnfenced(assistant) || retainedTerminalJobs.size >= 64) return false
        if (session.plan.mode == "async") {
            if (terminalWorkspaceMutations.any { workspaceOverlaps(workspace, it) }) return false
            managedTerminalJobs[session] = workspace
        }
        retainedTerminalJobs.add(session)
        return true
    }

    private fun managedTerminalJobDrained(session: TerminalJobSession) {
        handler.post { synchronized(this) {
            if (managedTerminalJobs.remove(session) != null) {
                pruneExecutionLeases()
                if (!closed) notifyChanged()
            }
        } }
    }

    private fun stopManagedTerminalJobs(run: RunId? = null) {
        val owned = synchronized(this) { managedTerminalJobs.keys.filter { run == null || it.plan.runId == run } }
        owned.forEach { it.close() }
    }
    @Synchronized internal fun terminalJobRuns(conversation: ConversationId): List<TerminalJobSession> =
        retainedTerminalJobs.filter { it.plan.conversationId == conversation }.toList()
    internal data class TerminalJobsSnapshot(val sessions: List<TerminalJobSession>,
        val history: List<app.daiyu.android.terminal.TerminalJobHistoryReader.Record>,
        val skipped: Int, val error: String?)

    /** Read-only restart evidence. Only a real Controller conversation may select the owner;
     * this path never creates a TerminalJobSession, Registry or TaskAuthorization. */
    internal fun terminalJobsOnWorker(conversation: ConversationId, admit: () -> Boolean): TerminalJobsSnapshot {
        checkTerminalHistoryOwner(conversation, admit)
        val scan = app.daiyu.android.terminal.TerminalJobHistoryReader(application).list(conversation.value)
        checkTerminalHistoryOwner(conversation, admit)
        val live = terminalJobRuns(conversation)
        val ids = live.mapNotNull { it.jobId }.toSet()
        return TerminalJobsSnapshot(live, scan.records.filter { it.jobId !in ids }, scan.skipped, scan.error)
    }
    internal suspend fun terminalHistoryBatchesOnWorker(conversation: ConversationId, admit: () -> Boolean,
        publish: suspend (List<app.daiyu.android.terminal.TerminalJobHistoryReader.Record>) -> Unit) {
        checkTerminalHistoryOwner(conversation, admit)
        val excluded = terminalJobRuns(conversation).mapNotNull { it.jobId }.toSet()
        val pending = ArrayList<app.daiyu.android.terminal.TerminalJobHistoryReader.Record>()
        var last: Long? = null
        suspend fun deliver() {
            if (pending.isEmpty()) return
            checkTerminalHistoryOwner(conversation, admit)
            val live = terminalJobRuns(conversation).mapNotNull { it.jobId }.toSet()
            val records = pending.filterNot { it.jobId in live }
            pending.clear()
            if (records.isNotEmpty()) {
                publish(records)
                last = System.nanoTime()
            }
        }
        app.daiyu.android.terminal.TerminalJobHistoryReader(application).batches(conversation.value, excluded, admit) { batch ->
            pending.addAll(batch)
            // First paint immediately, then coalesce updates instead of invalidating on every row.
            val since = last
            if (since == null || pending.size >= 512 || System.nanoTime() - since >= 60_000_000L) deliver()
        }
        deliver()
        checkTerminalHistoryOwner(conversation, admit)
    }
    internal fun terminalJobHistoryPageOnWorker(conversation: ConversationId,
        original: app.daiyu.android.terminal.TerminalJobHistoryReader.Record,
        offset: Long, limit: Int, admit: () -> Boolean): org.json.JSONObject {
        checkTerminalHistoryOwner(conversation, admit)
        require(original.owner == conversation.value)
        check(terminalJobRuns(conversation).none { it.jobId == original.jobId }) { "original_live_job_retained" }
        val page = app.daiyu.android.terminal.TerminalJobHistoryReader(application)
            .page(conversation.value, original, offset, limit)
        checkTerminalHistoryOwner(conversation, admit)
        return page
    }
    private fun checkTerminalHistoryOwner(conversation: ConversationId, admit: () -> Boolean) {
        check(Looper.myLooper() != Looper.getMainLooper())
        check(admit()) // Pure visit admission, never caller code under the Controller monitor.
        check(synchronized(this) { !closed })
        check(conversationExists(conversation)) { "terminal_history_conversation_unavailable" }
    }

    internal fun inspectTerminalJobOnWorker(conversation: ConversationId, original: TerminalJobSession): org.json.JSONObject {
        check(Looper.myLooper() != Looper.getMainLooper())
        check(synchronized(this) { original in retainedTerminalJobs && original.plan.conversationId == conversation })
        return original.inspectOnWorker()
    }
    internal fun terminalJobLogOnWorker(conversation: ConversationId, original: TerminalJobSession): org.json.JSONObject {
        check(Looper.myLooper() != Looper.getMainLooper())
        check(synchronized(this) { !closed && original in retainedTerminalJobs && original.plan.conversationId == conversation })
        return original.logTailOnWorker()
    }
    internal fun stopTerminalJobOnWorker(conversation: ConversationId, original: TerminalJobSession,
        admit: () -> Boolean = { false }): org.json.JSONObject {
        check(Looper.myLooper() != Looper.getMainLooper())
        val trace = RuntimeDiagnostics.begin(RuntimeDiagnostics.Stage.TERMINAL_JOB_STOP)
        var failure: Throwable? = null
        try {
            // Pure one-shot page admission; never invoke caller code under Controller monitor.
            check(admit().also { if (!it) trace.mark(RuntimeDiagnostics.Code.TERMINAL_STOP_ADMISSION_REJECTED) })
            val owns = synchronized(this) { !closed && original in retainedTerminalJobs && original.plan.conversationId == conversation }
            if (!owns) trace.mark(RuntimeDiagnostics.Code.TERMINAL_STOP_OWNER_REJECTED)
            check(owns)
            trace.mark(RuntimeDiagnostics.Code.CANCEL_REQUESTED)
            return original.stopOnWorker().also { result ->
                trace.mark(terminalStopReceiptCode(result))
                if (result.opt("scope_drain_confirmed") == true) trace.mark(RuntimeDiagnostics.Code.TERMINAL_STOP_DRAIN_CONFIRMED)
                if (result.opt("execution") == "unknown") trace.mark(RuntimeDiagnostics.Code.TERMINAL_STOP_EXECUTION_UNKNOWN)
            }
        } catch (caught: Throwable) {
            failure = caught
            throw caught
        } finally {
            trace.end(failure)
        }
    }

    internal fun prepareTerminalJobSend(conversation: Conversation?, draft: TerminalDraftSnapshot,
        command: String, mode: String, linux: app.daiyu.android.terminal.LinuxGenerationRef?): ControllerTerminalJobPreparation? {
        check(Looper.myLooper() != Looper.getMainLooper())
        val token = synchronized(this) {
            if (!idleAvailable() || pendingTextState != null || draft.text.isBlank() ||
                draft.owner.conversationId != conversation?.id || retainedTerminalJobs.size >= 64) return null
            reservePreparation(conversation?.id)
        }
        try {
            require(mode in setOf("async", "daemon"))
            val (profile, provider) = terminalConfiguration(conversation, freezePreparationProvider(token, conversation?.id))
            val context = AssistantRunContext.capture(assistantStore.forConversation(conversation?.id), profile.id, assistantAssets)
            check(assistantStore.forConversation(conversation?.id).read(profile.id) == profile)
            val workspace = freezeWorkspace(token, conversation?.id)
            if (terminalConflict(conversation?.id, workspace.resolved.hostDirectory.toPath())) {
                finishPreparation(token)
                return null
            }
            val linuxReference = if (linux == null) null else workspace.resolved.rootfs?.let {
                app.daiyu.android.terminal.LinuxGenerationRef(it.environmentId, it.generation)
            } ?: linux
            val launch = if (linuxReference == null) TerminalPtyLaunch.Android(listOf("/system/bin/sh"),
                mapOf("HOME" to application.filesDir.path, "TMPDIR" to application.cacheDir.path,
                    "PATH" to "/system/bin:/system/xbin"), workspace.resolved.hostDirectory)
            else checkNotNull(((application as? ChatApplication)?.terminalProvider?.state?.value as?
                app.daiyu.android.terminal.TerminalApplicationState.Ready)?.application)
                .freezeTerminalLaunchOnWorker(linuxReference, application.cacheDir, workspace.resolved.hostDirectory, workspace.linux(linuxReference))
            token.terminalLaunch = launch
            val jobWorkspace = workspace.retain()
            val plan = try { TerminalJobPlan(conversation?.id ?: ConversationId(UUID.randomUUID().toString()),
                RunId(UUID.randomUUID().toString()), launch, command, mode, jobWorkspace,
                    androidConfiguration = if (launch is TerminalPtyLaunch.Android)
                        RunCommandTools.androidConfiguration(application, workspace.resolved.hostDirectory) else null) }
                catch (failure: Throwable) { jobWorkspace.close(); throw failure }
            val pending = ControllerTerminalJobPreparation(application, conversation, draft, profile, provider, plan)
            synchronized(this) {
                token.terminalJob = pending
                token.browserContext = context
                check(preparation === token && !token.revoked && !closed)
            }
            notifyChanged()
            return pending
        } catch (_: Exception) {
            problem = "固定命令 job 准备失败或后端不支持"
            finishPreparation(token); notifyChanged(); return null
        }
    }
    internal fun rejectTerminalJob(pending: ControllerTerminalJobPreparation) {
        val token = synchronized(this) {
            preparation?.takeIf { it.terminalJob === pending }?.also { it.revoke(PreparationRevocation.TERMINAL_JOB) }
        } ?: return
        token.cancellation.cancel()
        if (!token.submitted) finishPreparation(token)
    }
    internal fun confirmTerminalJob(pending: ControllerTerminalJobPreparation, current: TerminalDraftSnapshot): Boolean {
        val actual = runCatching { terminalConfiguration(pending.conversation) }.getOrNull()
        if (actual != (pending.assistant to pending.provider) || current != pending.draft) {
            rejectTerminalJob(pending); return false
        }
        return synchronized(this) {
            val token = preparation ?: return false
            token.terminalJob === pending && !token.revoked && !token.submitted && !closed &&
                pending.confirm(current, pending.assistant, pending.provider)
        }
    }
    internal fun sendTerminalJob(pending: ControllerTerminalJobPreparation, current: TerminalDraftSnapshot,
        ticket: TextSendTicket, complete: (TextSendResult) -> Unit): Boolean {
        val actual = runCatching { terminalConfiguration(pending.conversation) }.getOrNull()
        if (actual != (pending.assistant to pending.provider) || current != pending.draft) {
            rejectTerminalJob(pending); return false
        }
        val owner = TextSendOwner(current.owner.conversationId, current.owner.editorGeneration, current.owner.draftRevision)
        val token = synchronized(this) {
            val candidate = preparation ?: return false
            if (candidate.terminalJob !== pending || candidate.revoked || candidate.submitted || closed || pendingTextState != null) return false
            if (!CommandPermissionDefaults.REQUIRE_INTERACTIVE_APPROVAL && !pending.isConfirmed &&
                !pending.confirm(current, pending.assistant, pending.provider)) return false
            val transferred = pending.transfer(current, pending.assistant, pending.provider) ?: return false
            retainedTerminalJobs.add(transferred)
            candidate.terminalJobRun = transferred
            candidate.submitted = true
            candidate.textTicket = ticket
            pendingTextState = TextSendState(ticket, owner, current.text, waitingForPresentation = owner.conversationId?.let(replyAdmission::pending) == true)
            candidate
        }
        try { executor.execute {
            val saved = try { sendPrepared(token, pending.conversation, current.text,
                expectedDraftText = current.text, terminalJobPreparation = pending, terminalJobRun = token.terminalJobRun) }
                catch (_: Exception) { null }
            val result = when {
                saved != null -> TextSendResult.Accepted(owner, saved)
                token.persistenceUnconfirmed -> TextSendResult.Unknown(owner)
                else -> TextSendResult.Rejected(owner)
            }
            synchronized(this) { if (pendingTextState?.ticket === ticket) pendingTextState = pendingTextState?.copy(result = result) }
            finishPreparation(token)
            handler.post { try { complete(result) } catch (_: Exception) { } }
        } } catch (_: java.util.concurrent.RejectedExecutionException) {
            synchronized(this) { if (pendingTextState?.ticket === ticket) pendingTextState = null }
            finishPreparation(token); return false
        }
        return true
    }

    /** Snapshot outside the admission monitor: SQLite/settings reads are never under it. */
    internal fun terminalConfiguration(conversation: Conversation?, configuration: ProviderRunConfiguration? = null): Pair<AssistantProfile, ProviderSnapshot> {
        val id = if (conversation == null) assistantStore.selectedId.value else database.assistantId(conversation.id)
        val profile = checkNotNull(assistantStore.forConversation(conversation?.id).read(checkNotNull(id)))
        return profile.copy(enabledSkillIds = profile.enabledSkillIds.toList()) to
            ProviderSnapshot.capture((configuration ?: freezeConversationProvider(conversation?.id)).settings)
    }

    /** Non-starting worker entry. Linux must already be installed, trusted AND selected. */
    internal fun prepareTerminalSend(conversation: Conversation?, draft: TerminalDraftSnapshot,
        exactCommand: String, linux: app.daiyu.android.terminal.LinuxGenerationRef?): ControllerTerminalPreparation? {
        check(Looper.myLooper() != Looper.getMainLooper())
        val token = synchronized(this) {
            if (!idleAvailable() || pendingTextState != null || draft.text.isBlank() ||
                draft.owner.conversationId != conversation?.id) return null
            reservePreparation(conversation?.id)
        }
        var launch: TerminalPtyLaunch? = null
        var pending: ControllerTerminalPreparation? = null
        try {
            val (profile, provider) = terminalConfiguration(conversation, freezePreparationProvider(token, conversation?.id))
            val context = AssistantRunContext.capture(assistantStore.forConversation(conversation?.id), profile.id, assistantAssets)
            check(assistantStore.forConversation(conversation?.id).read(profile.id) == profile) { "assistant_profile_changed" }
            val workspace = freezeWorkspace(token, conversation?.id)
            if (terminalConflict(conversation?.id, workspace.resolved.hostDirectory.toPath())) {
                finishPreparation(token)
                return null
            }
            val linuxReference = if (linux == null) null else workspace.resolved.rootfs?.let {
                app.daiyu.android.terminal.LinuxGenerationRef(it.environmentId, it.generation)
            } ?: linux
            launch = if (linuxReference == null) TerminalPtyLaunch.Android(listOf("/system/bin/sh"),
                mapOf("HOME" to application.filesDir.path, "TMPDIR" to application.cacheDir.path,
                    "PATH" to "/system/bin:/system/xbin", "TERM" to "xterm-256color"), workspace.resolved.hostDirectory)
            else {
                val host = checkNotNull(((application as? ChatApplication)?.terminalProvider?.state?.value as?
                    app.daiyu.android.terminal.TerminalApplicationState.Ready)?.application)
                host.freezeTerminalLaunchOnWorker(linuxReference, application.cacheDir, workspace.resolved.hostDirectory, workspace.linux(linuxReference))
            }
            token.terminalLaunch = launch
            val plan = TerminalChatPlan.create(conversation?.id ?: ConversationId(UUID.randomUUID().toString()),
                exactCommand, launch, File(application.filesDir, "terminal-chat-journal"))
            pending = ControllerTerminalPreparation.prepare(application, conversation, draft, profile, provider, plan)
            synchronized(this) {
                token.terminal = pending // retain even if cancellation won while freezing
                token.browserContext = context
                check(preparation === token && !token.revoked && !closed)
            }
            notifyChanged()
            return pending
        } catch (_: Exception) {
            problem = "终端准备失败或已取消"
            finishPreparation(token)
            notifyChanged()
            return null
        }
    }

    internal fun rejectTerminal(pending: ControllerTerminalPreparation) {
        val token = synchronized(this) {
            preparation?.takeIf { it.terminal === pending }?.also { it.revoke(PreparationRevocation.TERMINAL) }
        } ?: return
        token.cancellation.cancel()
        if (!token.submitted) finishPreparation(token)
    }

    internal fun confirmTerminal(pending: ControllerTerminalPreparation, displayed: TerminalRunPreview,
        current: TerminalDraftSnapshot, assistant: AssistantProfile, provider: ProviderSnapshot): Boolean {
        val actual = runCatching { terminalConfiguration(pending.conversation) }.getOrNull()
        if (actual != (assistant to provider) || actual != (pending.assistant to pending.provider) || current != pending.draft) {
            rejectTerminal(pending)
            return false
        }
        return synchronized(this) {
            val token = preparation ?: return false
            token.terminal === pending && !token.revoked && !token.submitted && !closed &&
                pending.confirm(displayed, current, assistant, provider)
        }
    }

    /** Explicit send, separate from confirm. Reuses the text ticket and durable receipt path. */
    internal fun sendTerminal(pending: ControllerTerminalPreparation, displayed: TerminalRunPreview,
        current: TerminalDraftSnapshot, assistant: AssistantProfile, provider: ProviderSnapshot,
        ticket: TextSendTicket, complete: (TextSendResult) -> Unit): Boolean {
        val actual = runCatching { terminalConfiguration(pending.conversation) }.getOrNull()
        if (actual != (assistant to provider) || actual != (pending.assistant to pending.provider) || current != pending.draft) {
            rejectTerminal(pending)
            return false
        }
        val owner = TextSendOwner(current.owner.conversationId, current.owner.editorGeneration, current.owner.draftRevision)
        val token = synchronized(this) {
            val candidate = preparation ?: return false
            if (candidate.terminal !== pending || candidate.revoked || candidate.submitted || closed || pendingTextState != null) return false
            if (!CommandPermissionDefaults.REQUIRE_INTERACTIVE_APPROVAL && pending.state == ControllerTerminalPreparation.State.PREVIEW &&
                !pending.confirm(displayed, current, assistant, provider)) return false
            val transferred = pending.takeConfirmed(displayed, current, assistant, provider) ?: return false
            candidate.terminalRun = transferred
            candidate.submitted = true
            candidate.textTicket = ticket
            pendingTextState = TextSendState(ticket, owner, current.text, waitingForPresentation = owner.conversationId?.let(replyAdmission::pending) == true)
            candidate
        }
        try { executor.execute {
            val saved = try { sendPrepared(token, pending.conversation, current.text,
                expectedDraftText = current.text, terminalPreparation = pending, terminalRun = token.terminalRun) }
                catch (_: Exception) { null }
            val result = when {
                saved != null -> TextSendResult.Accepted(owner, saved)
                token.persistenceUnconfirmed -> TextSendResult.Unknown(owner)
                else -> TextSendResult.Rejected(owner)
            }
            synchronized(this) {
                if (pendingTextState?.ticket === ticket) pendingTextState = pendingTextState?.copy(result = result)
            }
            finishPreparation(token)
            handler.post { try { complete(result) } catch (_: Exception) { } }
        } } catch (_: java.util.concurrent.RejectedExecutionException) {
            synchronized(this) { if (pendingTextState?.ticket === ticket) pendingTextState = null }
            finishPreparation(token)
            return false
        }
        return true
    }

    /** Worker-only snapshot. Merely opening approval never creates a browser or calls a model. */
    internal fun prepareMcpSend(conversation: Conversation?, editor: TextSendOwner, text: String,
        serverId: String, tool: String, arguments: String): ControllerMcpPreparation? {
        check(Looper.myLooper() != Looper.getMainLooper()) { "mcp_worker_required" }
        val token = synchronized(this) {
            if (!parallelTextAvailable(conversation?.id) || pendingTextState != null || text.isBlank() ||
                editor.conversationId != conversation?.id || editor.editorGeneration < 0 || editor.draftRevision < 0) return null
            reservePreparation(conversation?.id)
        }
        var pending: ControllerMcpPreparation? = null
        try {
            val binding = if (conversation == null) token.assistantId else database.assistantId(conversation.id)
            val profile = assistantStore.forConversation(conversation?.id).read(checkNotNull(binding)) ?: error("mcp_assistant_missing")
            val context = AssistantRunContext.capture(assistantStore.forConversation(conversation?.id), profile.id, assistantAssets)
            check(assistantStore.forConversation(conversation?.id).read(profile.id) == profile)
            val config = freezePreparationProvider(token, conversation?.id).settings
            val store = app.daiyu.android.mcp.McpSettingsStore(application)
            val frozen = store.snapshot()
            val selection = app.daiyu.android.mcp.McpSelection(serverId, tool, arguments)
            val scope = app.daiyu.android.mcp.McpRunScope(frozen, listOf(selection),
                conversation?.id ?: ConversationId(UUID.randomUUID().toString()), RunId(UUID.randomUUID().toString()),
                configurationCurrent = { store.isCurrent(frozen) }, transport = mcpTransport,
                observeConfiguration = { invalidate -> store.observeInvalidated(frozen, invalidate) })
            pending = ControllerMcpPreparation(conversation, editor, text, profile, ProviderSnapshot.capture(config),
                selection, scope, MessageId(UUID.randomUUID().toString()))
            synchronized(this) {
                check(preparation === token && !closed && !token.revoked)
                token.mcp = pending
                token.browserContext = context
            }
            notifyChanged()
            return pending
        } catch (_: Exception) {
            pending?.cancel()
            problem = "MCP 准备失败或配置已变化"
            finishPreparation(token); notifyChanged(); return null
        }
    }
    internal fun rejectMcp(pending: ControllerMcpPreparation) {
        val token = synchronized(this) {
            preparation?.takeIf { it.mcp === pending }?.also { it.revoke(PreparationRevocation.MCP) }
        } ?: return
        token.cancellation.cancel(); pending.cancel()
        if (!token.submitted) finishPreparation(token)
    }
    internal fun sendMcp(pending: ControllerMcpPreparation, owner: TextSendOwner, text: String,
        ticket: TextSendTicket, complete: (TextSendResult) -> Unit): Boolean {
        val token = synchronized(this) {
            val candidate = preparation ?: return false
            if (candidate.mcp !== pending || candidate.submitted || candidate.revoked || closed ||
                owner != pending.editor || text != pending.text || pendingTextState != null) return false
            if (!pending.authorizeForSubmission(owner, text)) return false
            candidate.submitted = true; candidate.textTicket = ticket
            pendingTextState = TextSendState(ticket, owner, text, waitingForPresentation = owner.conversationId?.let(replyAdmission::pending) == true)
            candidate
        }
        try { executor.execute {
            val saved = try {
                val binding = if (pending.conversation == null) token.assistantId else database.assistantId(pending.conversation.id)
                if (preparationCancelled(token) || !pending.confirmed || binding != pending.assistant.id ||
                    assistantStore.forConversation(pending.conversation?.id).read(pending.assistant.id) != pending.assistant ||
                    freezeConversationProvider(pending.conversation?.id).settings != pending.provider.asModelSettings()) null
                else sendPrepared(token, pending.conversation, text, expectedDraftText = text, mcpPreparation = pending)
            } catch (_: Exception) { null }
            val result = when {
                saved != null -> TextSendResult.Accepted(owner, saved)
                token.persistenceUnconfirmed -> TextSendResult.Unknown(owner)
                else -> TextSendResult.Rejected(owner)
            }
            synchronized(this) {
                if (pendingTextState?.ticket === ticket) pendingTextState = pendingTextState?.copy(result = result)
            }
            finishPreparation(token)
            handler.post { runCatching { complete(result) } }
        } } catch (_: java.util.concurrent.RejectedExecutionException) {
            synchronized(this) { if (pendingTextState?.ticket === ticket) pendingTextState = null }
            rejectMcp(pending); finishPreparation(token); return false
        }
        return true
    }

    internal fun prepareBrowserSend(conversation: Conversation?, draft: BrowserDraftSnapshot,
                                   writes: List<String>): ControllerBrowserPreparation? {
        check(Looper.myLooper() != Looper.getMainLooper()) { "browser_prepare_requires_worker" }
        val token = synchronized(this) {
            if (!parallelTextAvailable(conversation?.id) || pendingTextState != null ||
                draft.text.isBlank() || draft.owner.conversationId != conversation?.id) return null
            reservePreparation(conversation?.id)
        }
        try {
            val id = if (conversation == null) token.assistantId else database.assistantId(conversation.id)
            val profile = assistantStore.forConversation(conversation?.id).read(checkNotNull(id) { "会话未绑定助手" })
                ?.let { it.copy(enabledSkillIds = it.enabledSkillIds.toList()) }
                ?: error("会话助手不存在")
            val context = AssistantRunContext.capture(assistantStore.forConversation(conversation?.id), profile.id, assistantAssets)
            check(assistantStore.forConversation(conversation?.id).read(profile.id) == profile) { "assistant_profile_changed" }
            val config = freezePreparationProvider(token, conversation?.id).settings
            val browserSettings = browserSettings.snapshot()
            val run = RunId(UUID.randomUUID().toString())
            val grant = app.daiyu.android.browser.session.BrowserGrant(
                app.daiyu.android.browser.session.BrowserOwner(run.value,
                    app.daiyu.android.browser.session.BrowserOwnerKind.MAIN), browserSettings.access)
            val actions = app.daiyu.android.browser.session.BrowserSessionRegistry.readOnlyActions +
                "list_tabs" + writes.map { org.json.JSONObject(it).getString("action") }
            val pending = ControllerBrowserPreparation.prepare(conversation, draft, profile,
                ProviderSnapshot.capture(config), browserSettings, grant, actions, writes, runId = run)
            synchronized(this) {
                check(preparation === token && !token.revoked && !closed) { "浏览器准备已取消" }
                token.browser = pending
                token.browserContext = context
            }
            notifyChanged()
            return pending
        } catch (failure: Exception) {
            problem = failure.message ?: "浏览器准备失败"
            finishPreparation(token)
            notifyChanged()
            return null
        }
    }

    /** Pure trusted UI plan; no directories, hosts, DB rows or model creation here. */
    internal fun prepareBrowserChild(pending: ControllerBrowserPreparation, prompt: String,
                                    actions: Set<String>, writes: List<String>): ControllerChildBrowserPlan? {
        synchronized(this) {
            val token = preparation ?: return null
            if (closed || token.revoked || token.submitted || token.browser !== pending ||
                pending.state != ControllerBrowserPreparation.State.PREVIEW || pending.childPlan != null ||
                browserChildren.count { !it.drained } >= 8) return null
        }
        val plan = try { ControllerChildBrowserPlan.prepare(pending, prompt, actions, writes, browserDownloads) }
            catch (_: Exception) { return null }
        val attached = synchronized(this) {
            val token = preparation
            if (closed || token == null || token.revoked || token.submitted || token.browser !== pending) false
            else pending.attachChild(plan).also { if (it) browserChildren.add(plan) }
        }
        if (!attached) { plan.close(); return null }
        notifyChanged()
        return plan
    }

    internal fun rejectBrowser(pending: ControllerBrowserPreparation) {
        val token = synchronized(this) {
            preparation?.takeIf { it.browser === pending }?.also { it.revoke(PreparationRevocation.BROWSER) }
        } ?: return
        token.cancellation.cancel()
        pending.cancel()
        if (!token.submitted) finishPreparation(token)
    }

    internal fun sendBrowser(pending: ControllerBrowserPreparation, current: BrowserDraftSnapshot,
                             ticket: TextSendTicket, complete: (TextSendResult) -> Unit): Boolean {
        val owner = TextSendOwner(current.owner.conversationId, current.owner.editorGeneration, current.owner.draftRevision)
        val token = synchronized(this) {
            val candidate = preparation ?: return false
            if (candidate.browser !== pending || candidate.submitted || candidate.revoked || closed ||
                current != pending.draft || pendingTextState != null) return false
            if (pending.state == ControllerBrowserPreparation.State.PREVIEW && !pending.confirmDefault(current)) return false
            if (pending.state != ControllerBrowserPreparation.State.CONFIRMED) return false
            candidate.submitted = true
            candidate.textTicket = ticket
            pendingTextState = TextSendState(ticket, owner, current.text, waitingForPresentation = owner.conversationId?.let(replyAdmission::pending) == true)
            candidate
        }
        try { executor.execute {
            val saved = try {
                // The queued ticket may have been cancelled before this worker started. Fence
                // BEFORE mkdir as well as native construction; preview/confirmation are pure.
                if (preparationCancelled(token) || pending.isCancelled ||
                    pending.state != ControllerBrowserPreparation.State.CONFIRMED) null else {
                    val root = ControllerBrowserPreparation.preparePrivateRootOnWorker(application)
                    val binding = if (preparationCancelled(token) || pending.isCancelled) null
                        else pending.openOnWorker(application, root, onDownloadCompleted =
                            browserDownloads.recorder(pending.identity.conversationId.value, pending.preview.grant.owner))
                    if (binding == null) null else sendPrepared(token, pending.conversation, pending.text,
                        expectedDraftText = pending.text, browserPreparation = pending, browserBinding = binding)
                }
            } catch (_: Exception) { null }
            val result = when {
                saved != null -> TextSendResult.Accepted(owner, saved)
                token.persistenceUnconfirmed || pending.state == ControllerBrowserPreparation.State.UNKNOWN -> TextSendResult.Unknown(owner)
                else -> TextSendResult.Rejected(owner)
            }
            synchronized(this) {
                if (pendingTextState?.ticket === ticket) pendingTextState = pendingTextState?.copy(result = result)
            }
            finishPreparation(token)
            handler.post { try { complete(result) } catch (_: Exception) {} }
        } } catch (_: java.util.concurrent.RejectedExecutionException) {
            synchronized(this) { if (pendingTextState?.ticket === ticket) pendingTextState = null }
            rejectBrowser(pending)
            finishPreparation(token)
            return false
        }
        return true
    }
    /** Queue acceptance, NOT a receipt. complete always carries the exact owner + revision.
     * The host must retain/freeze that editor revision until completion and remove ONLY the
     * Accepted.images after comparing owner/revision. No callback here deletes a draft.
     * provider is the frozen MAIN configuration; route is the independent actual image capability.
     * An explicitly enabled auxiliary route must be captured on a worker, never by upgrading main.
     * expectedDraftText is the exact persisted composer/conversation text at this revision;
     * it is compared atomically before accepting, never inferred from image labels or URIs.
     * Null means busy/closed/invalid input, no task and no callback. Cancellation is via handle.
     */
    internal fun sendImages(conversation:Conversation?, owner:ImageAttachmentOwner, draftRevision:Long,
        parts:List<ImageSendPart>, provider:ProviderSnapshot, expectedDraftText:String,
        route: ImageRoute = ImageRoute(provider, null),
        identity: ImageSendIdentity? = null,
        configuration: ProviderRunConfiguration? = null,
        pauseControl: ComposerSendPause? = null,
        complete:(ImageSendResult)->Unit):ImageSendHandle? {
        val snapshot=parts.toList()
        val (token, handle)=synchronized(this) {
            if(!parallelTextAvailable(conversation?.id) || pendingTextState != null || draftRevision<0 || snapshot.none {it is ImageSendPart.Image} ||
                conversation!=null && conversation.id.value!=owner.conversationId) return null
            val token=reservePreparation(conversation?.id).also {
                it.providerConfiguration = configuration
                it.composerSendPause = pauseControl
            }
            val handle=ImageSendHandle(owner,draftRevision) { token.cancellation.cancel() }
            pendingImage=handle
            token to handle
        }
        try { executor.execute {
            var attempt:ControllerImageAttempt?=null
            val result=try {
                attempt=ControllerImageAttempt(owner,draftRevision,snapshot,provider,handle,imageJournal,expectedDraftText,
                    route.actual, route.auxiliaryGeneration, identity)
                val replay=try {attempt.reserve(database)} catch (_:Exception) {attempt.unknown()}
                if(replay!=null) replay else {
                    RuntimeDiagnostics.measureImageSendPreparation(
                        revision = draftRevision, size = snapshot.count { it is ImageSendPart.Image }.toLong()) { timings ->
                        sendPrepared(token, conversation, "", imageAttempt = attempt, imageSendTimings = timings)
                        attempt.result ?: attempt.rejected("发送准备被拒绝")
                    }
                }
            } catch (_:Exception) {
                attempt?.result ?: attempt?.rejected("图片发送失败")
                    ?: ImageSendResult.Rejected(owner,draftRevision,"图片身份或存储无效")
            }
            if (result !is ImageSendResult.Accepted) {
                token.chatSendAttempt = true
                token.localSendFailureId = imageSendFailureKey(owner, draftRevision)
                token.localSendError = when (result) {
                    is ImageSendResult.Rejected -> token.localSendError ?: result.reason
                    else -> "发送结果未确认"
                }
            } else synchronized(this) { localSendFailures.remove(token.conversationOwner) }
            finishPreparation(token)
            // A receipt belongs to the submitted revision, not whichever editor is visible now.
            imageReceiptHandler.post {try {complete(result)} catch (_:Exception) {}}
        } } catch (_:java.util.concurrent.RejectedExecutionException) {
            finishPreparation(token);return null
        }
        return handle
    }
    /** Dedicated read-only receipt lane. Does not reserve preparation, read settings, create
     * a model/identity, publish assets, resume a runner or call sendPrepared/sendImages.
     */
    internal fun readImageReceipt(frozen: FrozenImageSend): ImageSendResult = try {
        imageRead {
            ControllerImageAttempt(frozen.owner, frozen.revision, frozen.parts, null,
                ImageSendHandle(frozen.owner, frozen.revision), imageJournal, frozen.text,
                identity = frozen.identity).readReceipt(database)
        }
    } catch (_: Exception) {
        ImageSendResult.Unknown(frozen.owner, frozen.revision, frozen.identity.userId, frozen.identity.assistantId)
    }

    /** Exact local receipt acknowledgement, never a request or SQLite mutation. */
    internal fun confirmImageReceipt(frozen: FrozenImageSend, receipt: ImageSendResult.Accepted): Boolean = try {
        ControllerImageAttempt(frozen.owner, frozen.revision, frozen.parts, null,
            ImageSendHandle(frozen.owner, frozen.revision), imageJournal, frozen.text,
            identity = frozen.identity).confirmReceipt(receipt)
    } catch (_: Exception) { false }

    private fun sendPrepared(token:Preparation, conversation:Conversation?,text:String,
        withChildren:Boolean = false, imageAttempt:ControllerImageAttempt?=null,
        shizukuPreparation:ControllerShizukuPreparation?=null,
        shizukuAuthorization:app.daiyu.android.domain.tools.TaskAuthorization?=null,
        expectedDraftText:String?=null,
        mcpPreparation:ControllerMcpPreparation?=null,
        browserPreparation:ControllerBrowserPreparation?=null,
        browserBinding:CatalogBrowserBinding?=null,
        generation:GenerationEntry?=null,
        terminalPreparation:ControllerTerminalPreparation?=null,
        terminalRun:TerminalConfirmedRun?=null,
        terminalJobPreparation:ControllerTerminalJobPreparation?=null,
        terminalJobRun:TerminalJobSession?=null,
        gui:ControllerGuiEntry?=null,
        videoAttempt:ControllerVideoAttempt?=null,
        platformAction:ControllerPlatformActionPreparation?=null,
        actionRevision: app.daiyu.android.storage.MessageRevision? = null,
        voiceConversation: Boolean = false,
        imageSendTimings: RuntimeDiagnostics.ImageSendTimings? = null):Conversation? {
        token.chatSendAttempt = !voiceConversation
        fun localProblem(details: String) {
            token.localSendError = details
            problem = details
        }
        if (token.chatSendAttempt) synchronized(this) {
            if (preparation === token && localSendFailures.remove(token.conversationOwner) != null) notifyChanged()
        }
        if (isMainContextCompressing(conversation?.id)) return null
        require(platformAction == null || (platformAction.submitted && !platformAction.cancelled &&
            platformAction.scope != null && imageAttempt == null && shizukuPreparation == null &&
            shizukuAuthorization == null && mcpPreparation == null && browserPreparation == null &&
            browserBinding == null && generation == null && terminalRun == null && terminalJobRun == null &&
            gui == null && videoAttempt == null && !withChildren))
        require(gui == null || (mcpPreparation == null && generation == null && shizukuPreparation == null &&
            shizukuAuthorization == null && browserPreparation == null && browserBinding == null &&
            imageAttempt == null && terminalRun == null && terminalJobRun == null && videoAttempt == null && !withChildren &&
            gui.session != null && gui.delivery?.session === gui.session && !gui.revoked))
        require(mcpPreparation == null || (imageAttempt == null && shizukuPreparation == null &&
            browserPreparation == null && browserBinding == null && generation == null &&
            gui == null && terminalJobRun == null && shizukuAuthorization == null && terminalRun == null && videoAttempt == null && !withChildren && mcpPreparation.confirmed))
        require((terminalPreparation == null) == (terminalRun == null))
        require((terminalJobPreparation == null) == (terminalJobRun == null))
        require(terminalJobRun == null || (mcpPreparation == null && terminalRun == null && imageAttempt == null &&
            shizukuPreparation == null && shizukuAuthorization == null && browserPreparation == null &&
            browserBinding == null && generation == null && gui == null && videoAttempt == null && !withChildren &&
            terminalJobRun.plan === terminalJobPreparation?.plan))
        if (terminalJobPreparation != null && runCatching { terminalConfiguration(conversation) }.getOrNull() !=
            (terminalJobPreparation.assistant to terminalJobPreparation.provider)) return null
        require(terminalRun == null || (imageAttempt == null && shizukuPreparation == null &&
            browserPreparation == null && generation == null && videoAttempt == null && !withChildren &&
            terminalRun.preview === terminalPreparation?.preview &&
            terminalRun.authorization === terminalRun.binding.authorization))
        if (terminalPreparation != null && runCatching { terminalConfiguration(conversation) }.getOrNull() !=
            (terminalPreparation.assistant to terminalPreparation.provider)) return null
        require(videoAttempt == null || (generation == null && shizukuPreparation == null && shizukuAuthorization == null &&
            browserPreparation == null && browserBinding == null && imageAttempt == null &&
            terminalRun == null && !withChildren))
        require(shizukuPreparation==null || (imageAttempt==null && shizukuAuthorization!=null))
        require(generation == null || (shizukuPreparation == null && browserBinding == null && imageAttempt == null))
        val regenerationCut = actionRevision?.regenerationRetained
        val reuseStoredUser = regenerationCut != null
        if(preparationCancelled(token) || !beginExecution(token)) return null
        // An explicit revision already owns the replacement; never wait for discarded reply ink.
        if (!reuseStoredUser) conversation?.id?.let { replyAdmission.awaitReady(it, cancelled = { preparationCancelled(token) }) }
        if (preparationCancelled(token)) return null
        synchronized(this) {
            if (token.textTicket != null && pendingTextState?.ticket === token.textTicket) {
                pendingTextState = pendingTextState?.copy(waitingForPresentation = false)
                notifyChanged()
            }
        }
        // All callers, including direct Controller sends, recheck the ORIGINAL location run
        // before draft/history/model preparation or SQLite acceptance. No preference reload here.
        if (gui != null && (!screenControl.enabled(conversation?.id?.value) ||
                gui.taskSurface.ready(TaskSurface.FOREGROUND) == null)) return null
        val textTiming = TextSendTiming.current()
        textTiming?.reached(TextPoint.PRESENTATION_READY)
        imageSendTimings?.reached(ImageSendMilestone.ADMISSION_END)
        // Independent platform capability and destination consents are frozen once for this run.
        // The exact policy and selection below reach the same catalog/resource owner and drain.
        val platformSnapshot = platformSettings.freeze()
        // Freeze the persisted draft before any model/history preparation. Legacy send callers
        // may send text different from their persisted draft; CAS still protects that exact draft.
        val frozenDraft = try {
            database.awaitDraftWrites()
            expectedDraftText ?: imageAttempt?.expectedDraftText ?: shizukuPreparation?.text ?:
                if(conversation==null) database.draft() else database.readableDatabase.rawQuery(
                    "SELECT draft FROM conversations WHERE id=?", arrayOf(conversation.id.value)
                ).use { check(it.moveToFirst()); it.getString(0) }
        } catch (_:Exception) { return null }
        textTiming?.reached(TextPoint.DRAFT_READY)
        val workspace = try { freezeWorkspace(token, conversation?.id) } catch (failure: Exception) {
            localProblem("会话工作区不可用（${failure.message}）")
            notifyChanged(); return null
        }
        val savedAssistantContext = token.browserContext ?: try {
            val binding=if(conversation==null) token.assistantId
                else database.assistantId(conversation.id)
            if(binding==null) throw MissingAssistantBindingException()
            AssistantRunContext.capture(assistantStore.forConversation(conversation?.id),binding,assistantAssets)
        } catch (_:MissingAssistantBindingException) {
            localProblem("会话未绑定助手，请选择助手");notifyChanged();return null
        } catch (_:AssistantNotFoundException) {
            localProblem("会话助手不存在，请重新选择");notifyChanged();return null
        } catch (_:Exception) {
            localProblem("助手配置或记忆读取失败");notifyChanged();return null
        }
        val assistantContext = if (voiceConversation) savedAssistantContext.forVoiceConversation() else savedAssistantContext
        val replyIdentity = try { AssistantReplyIdentity.capture(assistantContext, assistantAssets).also { token.replyIdentity = it } } catch (_: Exception) {
            localProblem("助手头像读取失败");notifyChanged();return null
        }
        val conversationId=platformAction?.conversationId ?: mcpPreparation?.scope?.conversationId ?: gui?.conversationId ?: terminalJobPreparation?.identity?.conversationId ?: terminalRun?.preview?.identity?.conversationId ?: videoAttempt?.conversationId ?: generation?.identity?.conversationId ?: browserPreparation?.identity?.conversationId ?: shizukuPreparation?.conversationId ?: conversation?.id ?: imageAttempt?.let {ConversationId(it.owner.conversationId)}
            ?: ConversationId(UUID.randomUUID().toString())
        val childRunFactory = ChildRunModelFactory(assistantContext.systemPrompt) { provider ->
            val delegate = sessionModel?.invoke(provider, assistantContext, screenSessionContext(conversationId))
                ?: assistantModel?.invoke(provider, assistantContext) ?: model(provider.asModelSettings())
            app.daiyu.android.model.usage.UsageRecorder.wrap(messageImages.wrap(delegate, provider), provider)
        }
        val childPreparation = if (!withChildren) null else try {
            val key = SubAgentConfigKey.Conversation(conversationId.value)
            freezeSavedChildModels(key, requireAvailableSelection = true, runModel = childRunFactory)
        } catch (failure:Exception) {
            localProblem(if (failure is app.daiyu.android.domain.ModelRequestException) failure.userMessage
                else "子模型配置不可用、已变更或不支持")
            notifyChanged();return null
        }
        val childModels: Map<String, ChildModelDefinition> = childPreparation ?: emptyMap()
        val currentChildConfiguration: () -> FrozenSubAgentModels? = { childPreparation?.forNewRequests() }
        val currentChildModels: () -> Map<String, ChildModelDefinition> = {
            currentChildConfiguration() ?: emptyMap()
        }
        val currentChildProfiles: () -> Set<String> = { currentChildModels().keys }
        val interactiveSnapshot = interactiveMode.snapshot(conversation?.id?.value)
        val frozenProvider = try { freezePreparationProvider(token, conversation?.id) } catch (_: CredentialUnavailableException) {
            localProblem("已保存密钥不可用，请在模型设置重新输入");notifyChanged();return null
        } catch (_: Exception) {
            localProblem("请先配置并选择可用提供商");notifyChanged();return null
        }
        val config=try {(mcpPreparation?.provider?.asModelSettings() ?: terminalJobPreparation?.provider?.asModelSettings() ?: terminalPreparation?.provider?.asModelSettings() ?: browserPreparation?.provider?.asModelSettings() ?: frozenProvider.settings).also {it.validate()}} catch (_:CredentialUnavailableException) {
            localProblem("已保存密钥不可用，请在模型设置重新输入");notifyChanged();return null
        } catch (_:Exception) {localProblem("请在模型设置里配置Responses地址、模型与密钥");notifyChanged();return null}
        val mediaOutput = token.composerSendPause?.output
        val actualMedia = MediaTarget.from(frozenProvider.editor.slotId, config, imageAttempt != null || videoAttempt?.request?.images != null)
        if (actualMedia != mediaOutput?.target || (mediaOutput != null &&
            (voiceConversation || actionRevision != null || sessionModel == null || gui != null ||
                mediaOutput.wire?.matches(mediaOutput.target, mediaOutput.option) != true))) {
            localProblem("未核对当前生成模型或输入方式，请在聊天框重新确认参数。未发送。")
            notifyChanged(); return null
        }
        val provider=try {
            val selected=mcpPreparation?.provider ?: terminalJobPreparation?.provider ?: terminalPreparation?.provider ?: browserPreparation?.provider ?: imageAttempt?.provider ?: synchronized(this) {imageProvider.takeIf { imageProviderConfiguration == frozenProvider }}
            if(imageAttempt!=null) require(selected?.asModelSettings()==config) {"stale_image_provider"}
            selected?.takeIf {it.asModelSettings()==config} ?: ProviderSnapshot.capture(config)
        } catch (_:Exception) {localProblem("图片模型配置已变化");notifyChanged();return null}
        // One immutable request policy, read once before context/model preparation. Changing
        // the UI/store during streaming, pause/continue or tool rounds affects only the next run.
        // A saved text-chat effort is not an ST video parameter. Do not inject it into the
        // custom body (which would block a valid video choice as a user configuration conflict).
        val stVideo = mediaOutput?.target?.video == true && StVideoSpec.applies(config)
        val reasoningIntent = try {
            if (stVideo) ReasoningEffort.DEFAULT else reasoningPreference.snapshot(conversation?.id?.value)
        }
        catch (_: Exception) { localProblem("思考偏好无效或读取失败，请重新保存");notifyChanged();return null }
        val requestProvider = try {
            val frozen = app.daiyu.android.model.ReasoningRequestPolicy.freeze(provider, reasoningIntent)
            if (!voiceConversation) frozen else ProviderSnapshot.capture(frozen.asModelSettings().copy(
                requestOptions = frozen.requestOptions.copy(voiceTextOnly = true)), frozen.protocol, frozen.imageInputSupported)
        }
        catch (failure: Exception) {
            localProblem(if (failure is app.daiyu.android.domain.ModelRequestException) failure.userMessage
                else if (failure is IllegalArgumentException) failure.message ?: "当前模型协议不支持此思考配置"
                else "推理参数格式无效")
            notifyChanged();return null
        }
        val frozenReasoning = ReasoningEffort.textPreference(reasoningIntent,
            model = app.daiyu.android.model.ReasoningRequestPolicy.requestModel(provider.model, provider.requestOptions))
        app.daiyu.android.model.VoiceSearchRequestTrace.policy(requestProvider.protocol, requestProvider.requestOptions)
        val requestConfig = requestProvider.asModelSettings()
        val mediaSend = try { mediaOutput?.let { checkNotNull(it.wire).newSend(requestConfig) } }
        catch (_: Exception) { localProblem(MediaWirePlan.CONFLICT); notifyChanged(); return null }
        if (stVideo && videoAttempt != null) {
            localProblem("当前视频生成仅接收文字和图片，未发送视频附件。")
            notifyChanged(); return null
        }
        // sendPrepared runs on the preparation worker. Freeze once, AFTER the exact provider;
        // no settings IO on pause/continue/tool rounds, and no fallback on a corrupt/fenced store.
        val frozenReconnect = try {
            val reconnect = reconnectSettings.snapshot()
            val policy = if (mediaSend == null) reconnect else app.daiyu.android.model.reconnect.ReconnectSettings(
                app.daiyu.android.model.reconnect.ReconnectDurationPreset.NONE)
            app.daiyu.android.model.reconnect.FrozenReconnectAdapter.freeze(policy, requestProvider)
        } catch (_: Exception) {
            localProblem("重连配置无效或保存未确认，请重新保存")
            notifyChanged(); return null
        }
        val run=platformAction?.runId ?: mcpPreparation?.scope?.runId ?: gui?.runId ?: terminalJobPreparation?.identity?.runId ?: terminalRun?.preview?.identity?.runId ?: videoAttempt?.runId ?: generation?.identity?.runId ?: browserPreparation?.identity?.runId ?: shizukuPreparation?.runId ?: imageAttempt?.runId ?: RunId(UUID.randomUUID().toString())
        if (conversation == null) try { reasoningPreference.retainAccepted(conversationId.value, reasoningIntent) }
        catch (_: Exception) { localProblem("会话思考偏好保存未确认");notifyChanged();return null }
        imageSendTimings?.reached(ImageSendMilestone.SETTINGS_END)
        textTiming?.reached(TextPoint.SETTINGS_READY)
        // One acceptance candidate, including its media reconstruction and all run owners.
        // This value must not change during preflight, streaming, or receipt reconciliation.
        val acceptedAt = System.currentTimeMillis()
        var user=try {imageAttempt?.prepare(imageAttachments.store,messageImageAssets,acceptedAt) ?:
            videoAttempt?.takeIf { it.request.images != null }?.prepareMixedImages(imageAttachments.store,
                messageImageAssets, requestProvider.imageInputSupported == true, acceptedAt) { preparationCancelled(token) } ?:
            Message(videoAttempt?.userId ?: MessageId(UUID.randomUUID().toString()),conversationId,run,"user",listOf(MessageBlock.Text("user",text)),RunStatus.COMPLETED,createdAt=acceptedAt)
        } catch (_:Exception) {localProblem("图片冻结失败或模型不支持");notifyChanged();return null}
        if (actionRevision != null) user = if (reuseStoredUser) actionRevision.user else actionRevision.user.copy(runId = run)
        val assistant=Message(mcpPreparation?.assistantMessageId ?: gui?.assistantId ?: terminalJobPreparation?.identity?.assistantMessageId ?: terminalRun?.preview?.identity?.assistantMessageId ?: videoAttempt?.assistantId ?: generation?.identity?.assistantMessageId ?: browserPreparation?.identity?.assistantMessageId ?: imageAttempt?.assistantId ?: MessageId(UUID.randomUUID().toString()),conversationId,run,"assistant",emptyList(),RunStatus.RUNNING,createdAt=acceptedAt)
        imageSendTimings?.reached(ImageSendMilestone.ATTACHMENTS_READY)
        textTiming?.reached(TextPoint.CONTEXT_START)
        val editedUserPreflight = actionRevision?.originalUser?.takeIf { !reuseStoredUser && it.id == user.id }
            ?.let { EditedUserPreflight(it, user) }
        val heapWindow = RuntimeDiagnostics.checkpointPressure?.sendWindow
        val preparedContext = try {
            app.daiyu.android.storage.SendHistoryRead.checkInterrupted()
            // All sends, including the very first message, share the same frozen policy/budget.
            val coordinator = contextPreparation
            val summary = checkNotNull(runtimeStore).summaryPreparation(conversationId, run, assistant.id, token.cancellation)
            token.summaryPreparation = summary
            // Budget the exact confirmed GUI model input in the ORIGINAL preparation, including
            // compression trigger and final admission. Only this projection enters Runner; user,
            // draft CAS and database.send stay unchanged. No re-observe or second resource owner.
            val modelUser = if (gui == null) mediaOutput?.project(user) ?: user else app.daiyu.android.gui.GuiConfirmedModelPort.project(
                user, checkNotNull(gui.delivery))
            val pending = if (reuseStoredUser) emptyList() else listOf(modelUser)
            val frozen = coordinator.freeze(conversationId,pending,token.cancellation, summaryUsage = summary.usagePort,
                contextWindowOverride = requestProvider.contextWindowOverride, chatProvider = requestProvider,
                nextSummaryUsage = summary.nextUsagePort, followChatModelWindow = voiceConversation)
            if (actionRevision != null) {
                val history = contextService.prepareActionSend(conversationId, regenerationCut ?: actionRevision.prefix,
                    frozen.policy, pending, if (reuseStoredUser) emptyList() else actionRevision.videos,
                    keepUser = user.id.takeIf { reuseStoredUser })
                app.daiyu.android.context.PreparedSendContext(frozen, history,
                    app.daiyu.android.domain.context.ContextRevision.digest(regenerationCut ?: actionRevision.original))
            } else coordinator.prepare(frozen)
        } catch (failure: Exception) {
            if (failure is java.util.concurrent.CancellationException || failure is InterruptedException) {
                val interrupted = Thread.currentThread().isInterrupted || failure is InterruptedException
                val (revocation, tokenCancelled) = synchronized(this) { token.revocation to token.cancellation.isCancelled }
                RuntimeDiagnostics.sendContextCancellation(failure, revocation, imageAttempt?.handle?.firstCancellationSource(),
                    tokenCancelled, interrupted)
            }
            logSendModelPreparationFailure("context", failure)
            localProblem(when (failure) {
                is java.util.concurrent.CancellationException ->
                    "上下文准备已取消"
                is app.daiyu.android.context.ContextCapacityExceededException ->
                    "上下文超出发送预算"
                is app.daiyu.android.context.SummaryProfileUnavailableException ->
                    "独立摘要配置不可用（${failure.reason.name}），请重新保存"
                else -> "上下文或摘要准备失败"
            })
            notifyChanged(); return null
        }
        if(preparationCancelled(token)) return null
        imageSendTimings?.reached(ImageSendMilestone.CONTEXT_READY)
        textTiming?.reached(TextPoint.CONTEXT_READY)
        heapWindow?.enter(SendHeapStep.MEDIA)
        val physicalVideoHistory = try {
            if (actionRevision == null) ControllerVideoHistorySnapshot(conversationId, conversation != null,
                checkNotNull(preparedContext.physicalHistory))
            else ControllerVideoHistorySnapshot(conversationId, true, regenerationCut ?: actionRevision.original)
        }
        catch (_: Exception) {
            localProblem("原视频来源无法确认");notifyChanged();return null
        }
        val retainedVideoHistory = if (actionRevision == null || reuseStoredUser) physicalVideoHistory
            else physicalVideoHistory.retaining(actionRevision.prefix)
        val modelVideoHistory = if (actionRevision == null && preparedContext.archiveId == null) physicalVideoHistory
            else physicalVideoHistory.retaining(retainedVideoModelRows(preparedContext.messages.filterNot {
                !reuseStoredUser && it.conversationId == user.conversationId && it.id == user.id
            }))
        val revisionVideos = actionRevision?.videos.orEmpty()
        val modelVideoInputs = modelVideoHistory.inputs + if (reuseStoredUser) emptyList() else revisionVideos
        val hasVideoFiles = !stVideo && (videoAttempt != null || modelVideoInputs.isNotEmpty())
        var videoPrepared: PreparedControllerVideoSend? = null
        var preparedVideoPlan: ControllerVideoModelPlan? = null
        val projectVideoSettings: (ModelSettings) -> ModelSettings = { saved ->
            app.daiyu.android.model.ReasoningRequestPolicy.freeze(ProviderSnapshot.capture(saved), reasoningIntent)
                .asModelSettings()
        }
        val videoInventory = modelVideoInputs.flatMap { it.references } + videoAttempt?.request?.videos.orEmpty()
        val nativeVideoEligible = hasVideoFiles && token.videoEditor != null && videoUi != null &&
            canProbeNativeVideo(requestProvider, videoInventory) && frozenReconnect.responsesBackground == null &&
            !withChildren && imageAttempt == null && generation == null && terminalRun == null && terminalJobRun == null &&
            gui == null && shizukuPreparation == null && shizukuAuthorization == null &&
            mcpPreparation == null && browserPreparation == null && browserBinding == null
        val nativeVideo = if (nativeVideoEligible) try {
            token.videoRequired = true
            check(token.videoRouteEpoch == videoRouteEpoch.get() && !preparationCancelled(token))
            val epoch = videoConfigurationEpoch.get()
            val loadVideoForRun: () -> ModelSettings = {
                val current = freezeConversationProvider(conversation?.id)
                check(current.editor.slotId == frozenProvider.editor.slotId &&
                    current.localModelIdentity == frozenProvider.localModelIdentity) { "video_model_binding_changed" }
                projectVideoSettings(current.settings)
            }
            val proof = try { ModelCatalogService(loadVideoForRun, loadSavedForRun = loadVideoForRun)
                .fetchSavedVideoEvidence(requestProvider, epoch,
                videoConfigurationEpoch::get) { preparationCancelled(token) || token.videoRouteEpoch != videoRouteEpoch.get() } } catch (failure: Exception) {
                    if (preparationCancelled(token) || Thread.currentThread().isInterrupted) throw failure
                    null // No video POST has begun: unknown or unsupported capability uses Linux.
                }
            if (proof == null) null else {
                val ready = CountDownLatch(1)
                var created: ControllerVideoSession? = null
                handler.post {
                    try {
                        val ui = checkNotNull(videoUi)
                        val editor = checkNotNull(token.videoEditor) { "video_requires_editor_owner" }
                        check(!preparationCancelled(token) && ui.editor() == editor)
                        val frozen = if (videoAttempt != null)
                            app.daiyu.android.model.videos.FrozenVideoApprovalRequest.forDraft(videoAttempt.request,
                                run.value, run.value, requestProvider, epoch, MessageHistory.expand(modelVideoHistory.rows), modelVideoHistory.inputs)
                        else app.daiyu.android.model.videos.FrozenVideoApprovalRequest.forText(conversationId.value,
                            run.value, run.value, editor.revision, text, requestProvider, epoch,
                            MessageHistory.expand(modelVideoHistory.rows + listOfNotNull(user.takeIf { actionRevision != null && !reuseStoredUser })), modelVideoInputs)
                        created = ControllerVideoSession(handler, database, requestProvider, epoch, videoRunEpoch.incrementAndGet(), videoConfigurationEpoch::get,
                            { projectVideoSettings(frozenProvider.settings) }, ui, editor, physicalVideoHistory, assistant, frozen,
                            isParentCurrent = { synchronized(this) {
                                !closed && token.video != null && (runFor(assistant)?.let { lifetime ->
                                    !lifetime.fenced && videoSessions[assistant.runId] === token.video
                                } ?: (preparation === token && !token.revoked &&
                                    token.videoRouteEpoch == videoRouteEpoch.get()))
                            } }, currentAssistant = { synchronized(this) { runFor(assistant)?.presented } }, cancelTransport = {
                                token.cancellation.cancel()
                                val owned = synchronized(this) { runFor(assistant) }
                                owned?.let(::stopRun)
                            }, retainedSnapshot = retainedVideoHistory, resubmission = actionRevision != null)
                            .also { token.video = it }
                    } catch (_: Exception) { } finally { ready.countDown() }
                }
                while (!ready.await(50, TimeUnit.MILLISECONDS)) check(!preparationCancelled(token))
                val session = checkNotNull(created)
                val capability = session.authorize(proof)
                videoPrepared = videoAttempt?.prepare(videoAttachments.store, requestProvider, capability, acceptedAt) { session.isRevoked() }
                videoPrepared?.let {
                    check(it.user.copy(blocks = it.user.blocks.filterNot { block -> block is MessageBlock.Video }) == user &&
                        it.assistant == assistant) { "video_candidate_changed" }
                    user = it.user
                }
                preparedVideoPlan = if (reuseStoredUser)
                    messageVideos.preflight(modelVideoHistory, requestProvider, capability) { session.isRevoked() }
                else if (actionRevision != null)
                    messageVideos.preflightRevision(modelVideoHistory, requestProvider, capability, user, revisionVideos,
                        editedUser = editedUserPreflight) { session.isRevoked() }
                else if (videoPrepared != null) messageVideos.preflight(modelVideoHistory, requestProvider,
                    capability, videoPrepared) { session.isRevoked() }
                else messageVideos.preflightText(modelVideoHistory, requestProvider, capability, user) { session.isRevoked() }
                session to capability
            }
        } catch (failure: Exception) {
            if (actionRevision != null) logRevisionPreparationFailure("native_video", failure)
            token.video?.revoke()
            localProblem("原视频发送准备失败，请检查附件和当前模型配置");notifyChanged();return null
        } else null
        var videoFilesFailureStage = DiagnosticEvent.VIDEO_FILES_DRAFT_PREPARATION_FAILED
        if (hasVideoFiles && nativeVideo == null) preparedVideoPlan = try {
            token.videoRequired = true
            val admissionFailure = synchronized(this) {
                when {
                    token.videoRouteEpoch != videoRouteEpoch.get() ->
                        DiagnosticEvent.VIDEO_FILES_ROUTE_STALE to token.videoRouteInvalidation?.event
                    preparationCancelled(token) -> DiagnosticEvent.VIDEO_FILES_ADMISSION_CANCELLED to null
                    else -> null
                }
            }
            if (admissionFailure != null) {
                videoFilesFailureStage = admissionFailure.first
                admissionFailure.second?.let { diagnostics?.recordAsync(it) }
                error("video_files_admission_rejected")
            }
            videoPrepared = videoAttempt?.prepareFiles(videoAttachments.store, acceptedAt) {
                preparationCancelled(token) || token.videoRouteEpoch != videoRouteEpoch.get()
            }
            videoPrepared?.let {
                check(it.user.copy(blocks = it.user.blocks.filterNot { block -> block is MessageBlock.Video }) == user &&
                        it.assistant == assistant) { "video_candidate_changed" }
                user = it.user
            }
            videoFilesFailureStage = DiagnosticEvent.VIDEO_FILES_HISTORY_PREFLIGHT_FAILED
            val onStage: (DiagnosticEvent) -> Unit = { videoFilesFailureStage = it }
            val cancelled = { preparationCancelled(token) || token.videoRouteEpoch != videoRouteEpoch.get() }
            if (reuseStoredUser) messageVideoFiles.preflightRevision(modelVideoHistory, requestProvider, null,
                emptyList(), workspace, onStage = onStage, cancelled = cancelled)
            else if (actionRevision != null) messageVideoFiles.preflightRevision(modelVideoHistory, requestProvider, user,
                revisionVideos, workspace, editedUser = editedUserPreflight, onStage = onStage, cancelled = cancelled)
            else messageVideoFiles.preflight(modelVideoHistory, requestProvider, user, videoPrepared, workspace,
                onStage = onStage, cancelled = cancelled)
        } catch (failure: app.daiyu.android.media.video.VideoAttachmentException) {
            if (actionRevision != null) logRevisionPreparationFailure("video_original", failure)
            else logSendModelPreparationFailure("video_original", failure)
            if (failure.failure == app.daiyu.android.media.video.VideoAttachmentFailure.CANCELLED) {
                val (source, route, cancelled) = synchronized(this) {
                    Triple(token.revocation, token.videoRouteInvalidation, token.cancellation.isCancelled)
                }
                diagnostics?.recordAsync(DiagnosticEvent.VIDEO_FILES_CANCELLED)
                route?.let { diagnostics?.recordAsync(it.event) }
                RuntimeDiagnostics.videoFilesCancellation(videoFilesFailureStage, source, route, cancelled)
            } else diagnostics?.recordAsync(DiagnosticEvent.VIDEO_FILES_ORIGINAL_FAILED)
            localProblem(when (failure.failure) {
                app.daiyu.android.media.video.VideoAttachmentFailure.CANCELLED -> "视频文件准备已取消"
                app.daiyu.android.media.video.VideoAttachmentFailure.MISSING -> "视频原件不存在，请重新添加"
                app.daiyu.android.media.video.VideoAttachmentFailure.CORRUPT -> "视频原件校验失败，请重新添加"
                else -> "视频文件无法读取，请重新添加"
            })
            notifyChanged(); return null
        } catch (failure: Exception) {
            if (actionRevision != null) logRevisionPreparationFailure("video_files", failure)
            else logSendModelPreparationFailure("video_files", failure)
            diagnostics?.recordAsync(videoFilesFailureStage)
            localProblem("视频附件无法写入当前会话工作区，请检查工作区后重试")
            notifyChanged(); return null
        }
        val videoPlan = preparedVideoPlan
        // The context was prepared before the new original was frozen. Carry the exact
        // committed video blocks into the first Runner checkpoint and all model opens.
        val runHistory = if (videoPrepared == null) preparedContext.messages else
            preparedContext.messages.map { if (it.id == user.id && it.conversationId == user.conversationId) mediaOutput?.project(user) ?: user else it }
        // PreparedSendContext includes the pending model user; the physical history is for CAS, not replay.
        val imageHistory = if (videoPlan != null) emptyList() else preparedContext.messages
        val imageCandidate = preparedContext.frozen.pendingMessages.singleOrNull()
        val auxiliaryEpoch = independentModels.generation()
        val (auxiliarySelection, auxiliaryFrozen) = try {
            val auxiliaryNeeded = !stVideo && videoPlan == null &&
                app.daiyu.android.model.auxiliary.requiresAuxiliaryVision(requestProvider, imageHistory)
            val selection = if (auxiliaryNeeded) independentModels.visionSelection()
                else app.daiyu.android.model.auxiliary.AuxiliaryModelSelection(false, "", "")
            val frozen = if (!selection.enabled) null else independentModels.freeze(IndependentModelSettings.Slot.VISION).also {
                selection.resolve(listOf(independentModels.visionCandidate(it)))
            }
            selection to frozen
        } catch (failure: Exception) {
            logSendModelPreparationFailure("image_route", failure)
            localProblem("独立辅助视觉配置或图片历史无法确认");notifyChanged();return null
        }
        if (mediaSend != null && auxiliaryFrozen != null && mediaOutput?.target?.hasImage == true) {
            localProblem("图生模式要求原图直接传入生成模型，不能用文字转述替代。未发送。")
            notifyChanged(); return null
        }
        val auxiliaryCurrent = { auxiliaryFrozen == null || independentModels.isCurrent(auxiliaryEpoch) }
        if (imageAttempt != null && (imageAttempt.auxiliaryGeneration != auxiliaryEpoch.takeIf { auxiliaryFrozen != null } ||
                !auxiliaryCurrent())) {
            localProblem("图片路由已变化");notifyChanged();return null
        }
        var auxiliaryPort: ControllerAuxiliaryVision? = null
        val acceptedTitle = java.util.concurrent.atomic.AtomicReference<String?>()
        heapWindow?.enter(SendHeapStep.REFERENCES)
        textTiming?.reached(TextPoint.REFERENCES_START)
        val messageReferences = app.daiyu.android.references.MessageReferenceReader.forRun(conversationId,
            if (reuseStoredUser) retainedVideoHistory.rows else retainedVideoHistory.rows + user) {
            ContextService.read(database.readableDatabase, conversationId)
        }
        replayHistoryObserver?.invoke(messageReferences, retainedVideoHistory.rows, runHistory)
        // Only the current explicitly submitted user can bind originals to a native input.
        // No authorization travels to summary, title, child or auxiliary model sessions.
        val responsesMedia = requestConfig.protocol == app.daiyu.android.model.ProviderProtocol.RESPONSES
        val mediaBlock = when {
            sessionModel == null -> DiagnosticEvent.RESPONSES_MEDIA_NO_SESSION
            mediaSend != null -> DiagnosticEvent.RESPONSES_MEDIA_GENERATION
            voiceConversation -> DiagnosticEvent.RESPONSES_MEDIA_VOICE
            gui != null -> DiagnosticEvent.RESPONSES_MEDIA_GUI
            else -> null
        }
        val submittedUser = user
        val directMedia = if (mediaBlock != null || (responsesMedia && nativeVideo != null)) null else
            app.daiyu.android.model.DirectMediaPlan.capture(requestConfig, user,
                openVideo = { ref -> videoAttachments.store.openOriginal(ref.owner, ref) { !isRunUnfenced(assistant) } },
                openFile = { ref ->
                    check(isRunUnfenced(assistant))
                    app.daiyu.android.attachments.OpenedFileStore(application).openSelected(ref, workspace.resolved.hostDirectory)
                }, diagnostic = { event -> diagnostics?.recordAsync(event) }, revision = actionRevision,
                onAccepted = { videos, files ->
                    app.daiyu.android.media.DirectMediaReceipts.record(application, submittedUser, videos, files)
                })
        if (responsesMedia && directMedia == null && nativeVideo == null && user.blocks.any {
                it is MessageBlock.Video || (it is MessageBlock.Text && "；媒体原件：" in it.text)
            }) {
            if (mediaBlock != null) diagnostics?.recordAsync(mediaBlock)
            diagnostics?.recordAsync(DiagnosticEvent.RESPONSES_MEDIA_REFERENCE_ONLY)
        }
        val liveAssistant = LiveAssistant(assistantContext, assistantStore.forConversation(conversationId), assistantAssets, voiceConversation)
        val mainSessionContext = screenSessionContext(conversationId, run.value).copy(messageReferences = messageReferences,
            textSendWire = textTiming?.wire,
            assistantPrompt = { liveAssistant.current.systemPrompt }, directMedia = directMedia,
            approvedVideoAccepted = if (nativeVideo == null) null else {
                val ids = submittedUser.blocks.videoAssets().mapTo(mutableSetOf()) { it.id }
                val once = java.util.concurrent.atomic.AtomicBoolean()
                val notify: () -> Unit = {
                    if (ids.isNotEmpty() && once.compareAndSet(false, true)) try {
                        app.daiyu.android.media.DirectMediaReceipts.record(application, submittedUser, ids, emptySet())
                    } catch (_: Exception) { /* presentation only */ }
                }
                notify
            },
            videoChatTrace = mediaOutput?.takeIf { it.target.video }?.let {
                RuntimeDiagnostics.beginVideoChat(requestProvider.protocol, it.target.hasImage, it.option)
            },
            mediaSend = mediaSend,
            publishReplyImage = { bytes ->
                val owner = app.daiyu.android.domain.MessageImageOwner(conversationId.value, assistant.id.value)
                app.daiyu.android.media.ReplyImageCache(application.cacheDir).store(owner, bytes) { isRunUnfenced(assistant) }
            })
        fun fileVideoModel(plan: ControllerVideoModelPlan): ModelPort {
            val assembled = sessionModel?.invoke(requestProvider, assistantContext, mainSessionContext)
                ?: assistantModel?.invoke(requestProvider, assistantContext)
                ?: if (plan.images.hasImages) imageModel(requestProvider) else model(requestConfig)
            val background = frozenReconnect.responsesBackground
            val delegate = if (background != null && assembled is app.daiyu.android.model.ResponsesModel)
                assembled.withBackgroundResume(background) else assembled
            return messageVideoFiles.wrap(delegate, requestProvider, conversationId, assistant.id,
                plan, workspace) { !isRunUnfenced(assistant) }
        }
        var modelPreparationStage = "model_factory"
        val preparedModel=try {
            if (stVideo) {
                // Only this send's verified originals. Prior turns, quotes, tools and the chat-only
                // parameter instruction do not belong in a standalone video prompt.
                modelPreparationStage = "video_generation"
                val route = if (imageAttempt == null) requestProvider else captureImageRoute(requestProvider).actual
                val plan = messageImages.freeze(listOf(submittedUser), route, submittedUser) {
                    preparationCancelled(token) || imageAttempt?.handle?.isCancelled() == true
                }
                val refs = submittedUser.blocks.filterIsInstance<MessageBlock.Image>()
                require(plan.media.size == refs.size)
                val pictures = refs.zip(plan.media) { block, source -> StVideoApi.Picture(block.reference.mime, source) }
                val key = app.daiyu.android.references.MessageQuote.turnKey(conversationId.value, run.value, assistant.id.value, 0)
                val binding = app.daiyu.android.storage.ConversationModelBinding(frozenProvider.editor.slotId,
                    requireNotNull(frozenProvider.localModelIdentity))
                StChatVideo(requestConfig, binding, key, StVideoTask(application.noBackupFilesDir, key),
                    requireNotNull(mediaSend), submittedUser, pictures, StVideoApi(requestConfig,
                        revoked = { !isRunUnfenced(assistant) }, trace = mainSessionContext.videoChatTrace))
            } else if (nativeVideo != null) {
                val nativeModel = messageVideos.wrap(requestProvider, nativeVideo.second, conversationId, assistant.id,
                checkNotNull(videoPlan), assistantContext.systemPrompt, { nativeVideo.first.isRevoked() },
                checkNotNull(nativeVideo.first.post), onFrozenPlan = nativeVideo.first::onFrozenPlan,
                modelFactory = { p, instructions, permission, approval ->
                    app.daiyu.android.model.ResponsesModel(p, instructions, permission, approval,
                        sessionContext = mainSessionContext)
                })
                nativeVideoWithFileFallback(nativeModel) {
                    val filePlan = if (reuseStoredUser)
                        messageVideoFiles.preflightRevision(modelVideoHistory, requestProvider, null,
                            emptyList(), workspace) { !isRunUnfenced(assistant) }
                    else if (actionRevision != null)
                        messageVideoFiles.preflightRevision(modelVideoHistory, requestProvider, user,
                            revisionVideos, workspace) { !isRunUnfenced(assistant) }
                    else messageVideoFiles.preflight(modelVideoHistory, requestProvider, user,
                        videoPrepared, workspace) { !isRunUnfenced(assistant) }
                    fileVideoModel(filePlan)
                }
            } else if (videoPlan != null) fileVideoModel(videoPlan) else {
                // Capability preflight is against the actual image route, not the text/main provider.
                val summaries = preparedContext.messages.filter { row ->
                    preparedContext.archiveId != null && row.id.value == "summary-${preparedContext.archiveId}" &&
                        row.runId.value == "summary-${preparedContext.archiveId}"
                }
                val authorization = if (auxiliaryFrozen == null) null else
                    ControllerVisionAuthorization(database, assistant, summaries) {
                        auxiliaryCurrent() && !closed
                    }
                // Authorize raw owners/segments even before LOCAL auxiliary preflight image reads.
                // The candidate capability is not installed in the post-accept leaf callback.
                modelPreparationStage = "image_authorization"
                if (imageCandidate == null) authorization?.authorize(imageHistory)
                else authorization?.preflight(imageHistory, imageCandidate,
                    preparedArchive = actionRevision == null && preparedContext.archiveId != null,
                    editedUser = editedUserPreflight)
                modelPreparationStage = "image_preflight"
                heapWindow?.enter(SendHeapStep.IMAGES)
                val plan=messageImages.freeze(imageHistory, auxiliaryFrozen?.provider ?: requestProvider, imageCandidate,
                    editedUser = editedUserPreflight) {
                    preparationCancelled(token) || !auxiliaryCurrent() ||
                        imageAttempt?.handle?.isCancelled()==true || shizukuPreparation?.isCancelled()==true
                }
                if (auxiliaryFrozen == null && frozenReconnect.responsesBackground == null && sessionModel != null) {
                    val sourceRows = app.daiyu.android.model.QuotedMessageMedia.imageSourcesBeforeFreeze(
                        imageHistory, messageReferences, requestProvider.protocol, requestProvider.imageInputSupported)
                    for (source in sourceRows) {
                        try {
                            val verified = messageImages.freeze(listOf(source), requestProvider,
                                cancelled = { preparationCancelled(token) })
                            messageReferences.rememberImages(source, requestProvider.protocol, verified)
                        } catch (failure: Exception) {
                            if (failure is java.util.concurrent.CancellationException || failure is InterruptedException ||
                                preparationCancelled(token)) throw failure
                            // Optional historical media: unavailable without changing the accepted message or regular image plan.
                        }
                    }
                }
                modelPreparationStage = "model_factory"
                val assembledDelegate=sessionModel?.invoke(requestProvider,assistantContext,mainSessionContext)
                    ?: assistantModel?.invoke(requestProvider,assistantContext)
                    ?: if(plan.hasImages && auxiliaryFrozen == null) imageModel(requestProvider) else model(requestConfig)
                // Auxiliary vision owns a Unit-sink lifecycle and cannot acknowledge background batches.
                val background = frozenReconnect.responsesBackground.takeIf { auxiliaryFrozen == null }
                val delegate = if (background != null && assembledDelegate is app.daiyu.android.model.ResponsesModel)
                    assembledDelegate.withBackgroundResume(background) else assembledDelegate
                if (auxiliaryFrozen == null) messageVideoFiles.wrapLive(delegate, requestProvider, conversationId, workspace) {
                    !isRunUnfenced(assistant)
                }
                else {
                    ControllerAuxiliaryVision.create(delegate, auxiliarySelection,
                        listOf(independentModels.visionCandidate(auxiliaryFrozen)), messageImageResolver(conversationId),
                        checkNotNull(authorization)::authorize,
                        beginUsage = { checkNotNull(runtimeStore).auxiliaryUsage(assistant) },
                        projectMainHistory = { raw, projection ->
                            messageVideoFiles.projectLiveVideos(raw, projection, workspace) { !isRunUnfenced(assistant) }
                        }).also { auxiliaryPort = it }
                }
            }
        } catch (failure:Exception) {
            if (preparationCancelled(token)) return null
            logSendModelPreparationFailure(modelPreparationStage, failure)
            localProblem(when (failure) {
                is ImageAttachmentException -> when (failure.failure) {
                    ImageAttachmentFailure.MODEL_UNSUPPORTED -> "本次上下文含图片，当前模型未确认支持图片输入"
                    ImageAttachmentFailure.TOO_MANY, ImageAttachmentFailure.TOO_LARGE -> "本次上下文的图片超过发送上限"
                    ImageAttachmentFailure.MISSING, ImageAttachmentFailure.CORRUPT -> "本次上下文中的图片已缺失或损坏"
                    ImageAttachmentFailure.CANCELLED -> "图片发送准备已取消"
                    else -> "本次上下文中的图片无法校验或读取"
                }
                is app.daiyu.android.model.UnsupportedProviderException -> "当前模型协议不受支持，请检查模型设置"
                is app.daiyu.android.domain.ModelRequestException -> failure.userMessage
                else -> if (modelPreparationStage == "video_generation") "视频参数或素材不符合要求，请检查提示词、图片数量和格式。未发送。"
                    else if (modelPreparationStage == "model_factory") "模型初始化失败，请检查模型设置"
                    else "本次上下文的图片或历史记录无法校验"
            })
            notifyChanged();return null
        }
        heapWindow?.enter(SendHeapStep.TOOLS)
        imageSendTimings?.reached(ImageSendMilestone.MODEL_READY)
        textTiming?.reached(TextPoint.MODEL_READY)
        if(preparationCancelled(token)) { auxiliaryPort?.close(); return null }
        // The observer must be OUTSIDE the fully assembled video/image/auxiliary port. It is
        // diagnostic only: no open/resume/repost or tool replay; only approved background sessions resume.
        // Both assignment and callback reads of this original lifetime are under our monitor.
        // Only the installed/draining registries own this generation. A late callback
        // retained by an old provider must not pin the entire retired runner and tools.
        var reconnectResources: java.lang.ref.WeakReference<RunResources>? = null
        fun postReconnectNotice(message: String?) {
            handler.post { synchronized(this) {
                val original = reconnectResources?.get()
                if (original != null && installed(original) && !original.fenced && !closed &&
                    runFor(assistant) === original) {
                    if (message != null || problem == original.reconnectNotice) problem = message
                    original.reconnectNotice = message
                    notifyChanged()
                }
            } }
        }
        val outputRate = MainOutputRate(outputCalibrations.forModel(MainOutputCalibrations.Key(
            frozenProvider.editor.slotId, requestProvider.model,
            frozenProvider.contextReceiptIdentity ?: "${frozenProvider.localModelIdentity}:${frozenProvider.configurationRevision}",
            reasoningIntent.wireValue)))
        val monitoredModel = frozenReconnect.observeFailures(app.daiyu.android.model.usage.UsageRecorder.wrap(preparedModel, requestProvider, conversationId.value), ::postReconnectNotice)
        var preparingTools: RunCatalogTools? = null
        var preparingDevices: RunDeviceResources? = null
        var preparingChildren: RunChildModels? = null
        var preparingLiveMcp: app.daiyu.android.mcp.McpLiveScope? = null
        val inputPort = parallelStreamInput.wrap(monitoredModel) { replyAdmission.isVisible(conversationId) }
        val observedModel = object : ModelPort by inputPort {
            override fun prepareRequest() {
                liveAssistant.prepare()
                monitoredModel.prepareRequest()
            }
        }
        val ordinaryRun = !voiceConversation && platformAction == null && mcpPreparation == null && browserBinding == null &&
            browserPreparation == null && terminalRun == null && terminalJobRun == null && generation == null &&
            shizukuPreparation == null && shizukuAuthorization == null && gui == null
        // Only this sender can relinquish the bindings. Cancellation/close can race either
        // bind, and even a durable send receipt does not guarantee a run will be installed.
        val runMemory = DmrRun()
        var pendingBindingStore: SQLiteRuntimeStore? = null
        try {
        val prepared = try {
            val ordinaryScreen = ordinaryRun && screenControl.enabled(conversation?.id?.value) &&
                screenControl.enabled(conversationId.value)
            val ordinaryBrowserSettings = if (ordinaryRun || voiceConversation) browserSettings.snapshot() else null
            val ordinaryAssistant = if (ordinaryRun || voiceConversation) checkNotNull(assistantStore.read(assistantContext.assistantId)).let {
                // Execution children must not acquire a later edit than their parent turn.
                it.copy(enabledSkillIds = assistantContext.enabledSkillIds.toList())
            } else null
            val runMode = app.daiyu.android.runningmode.AndroidRunningModeStore.get(application).mode.value
            val androidCommands = RunCommandTools.androidConfiguration(application, workspace.resolved.hostDirectory, runMode)
            val mediaOwner = SubAgentConfigKey.Conversation(conversationId.value)
            val currentOrdinaryGeneration: () -> OrdinaryGenerationConfiguration? = {
                if (!ordinaryRun) null else try {
                    val start = childPreferences.openRuntime(mediaOwner)
                    val profiles = if (start.config.enabled) start.config.profiles.filter { it.isMedia } else emptyList()
                    val store = GenerationSettingsStore(application)
                    val connections = profiles.associate { profile -> profile.id to
                        readSavedChildProviderModel(profile.providerId, profile.modelId) }
                    val settings = if (profiles.isNotEmpty()) store.withMediaProfiles(profiles.map { profile ->
                        app.daiyu.android.model.generation.SavedMediaGenerationBindings.profile(profile,
                            connections.getValue(profile.id))
                    }) else store.loadSnapshot()
                    OrdinaryGenerationConfiguration(settings, connections, registry = {
                        kotlinx.coroutines.runBlocking { MediaRegistryStore.load(application) }
                    }) { selected ->
                        val original = profiles.singleOrNull { it.id == selected.id }
                        if (original == null) MediaTaskAdmission({ true }) else {
                            val binding = app.daiyu.android.delegation.CommittedMediaProfileBinding(start, original)
                            MediaTaskAdmission(current = binding::current, subscribe = { changed ->
                                childPreferences.observeChanges { owner, _ -> if (owner == mediaOwner) changed() }
                            })
                        }
                    }
                } catch (_: Exception) { null }
            }
            val ordinaryShizuku = if (ordinaryRun && androidCommands.backend == "shizuku" && application is ChatApplication) shizukuAccess.refresh() else null
            var ordinaryShizukuScope: RunOrdinaryShizukuTools? = null
            val liveMcp = if (!voiceConversation && mcpPreparation == null && gui == null &&
                browserBinding == null && terminalRun == null && terminalJobRun == null && generation == null &&
                shizukuPreparation == null && shizukuAuthorization == null && platformAction == null) {
                val store = app.daiyu.android.mcp.McpSettingsStore(application)
                store.snapshot()
                app.daiyu.android.mcp.McpLiveScope(conversationId, run, store::currentSnapshot, store::observeChanges, mcpTransport)
                    .also { preparingLiveMcp = it }
            } else null
            val referenceTexts = user.blocks.filterIsInstance<MessageBlock.Text>().map { it.text }
            val referenceReader = app.daiyu.android.references.ConversationReferenceReader(database,
                application.filesDir, app.daiyu.android.references.PromptReferences.conversations(referenceTexts), conversationId, messageReferences)
            val contextTools = ScopedContextTools.create(
                ContextRegistry(contextService), ContextRegistryScope(conversationId),
                run, preparedContext.archiveId) + referenceReader.tools()
            val childTaskAccess = app.daiyu.android.integration.tools.RunChildTaskAccess(conversationId.value,
                records = { childTasks(conversationId) },
                recordedStatuses = { childTaskStatuses(conversationId) },
                source = { owner -> checkNotNull(childSupervisor).source(owner) },
                live = { liveChildTasks(conversationId) },
                settledStop = { row -> childSupervisor?.settledStop(row) },
                progress = ::childTaskProgress,
                resume = ::resumeChildTask, pause = ::pauseChildTask, stop = ::stopChildTask,
                currentProfiles = currentChildProfiles,
                currentProfileMetadata = { currentChildConfiguration()?.descriptors.orEmpty() },
                initialProfiles = childPreparation?.descriptors.orEmpty(),
                takeOver = ::takeOverChildTask,
                recentRequests = childRequestHistory::recent,
                requestedModels = { owner -> childRequestedModels(setOf(owner))[owner].orEmpty() },
                configuredRoute = { row -> currentChildModels()[row.assignedProfileId]
                    ?.takeIf { it.role == row.originalRole }?.let { model ->
                        if (model.role == app.daiyu.android.domain.delegation.ChildModelRole.PEER) model.current().requestModel
                        else model.requestModel
                    } })
            val executionChildren = if (!withChildren || !ordinaryRun) null else executionChildTools(application,
                checkNotNull(ordinaryAssistant), toolLedger, workspace, checkNotNull(ordinaryBrowserSettings), platformSnapshot.resultPolicy, shizukuAccess,
                terminalBusy = { terminalConflict(conversationId, workspace.resolved.hostDirectory.toPath()) })
            check(executionChildren != null || childModels.values.none { it.role == app.daiyu.android.domain.delegation.ChildModelRole.PEER }) {
                "peer_execution_tools_unavailable"
            }
            val children = if (!withChildren) null else RunChildModels(
                ChildModelBatch(childModels, store = checkNotNull(runtimeStore).childTasks,
                    onProfilesChanged = ::scheduleDeletedModelCleanup,
                    usageRecorder = checkNotNull(runtimeStore).childUsage,
                    currentModels = currentChildModels, toolAssembly = executionChildren,
                    diagnostics = childTaskDiagnostics).also { batch ->
                    synchronized(this) { childModelBatches[batch] = conversationId.value; childRunFactories[run] = childRunFactory }
                }, childModels.keys, currentProfiles = currentChildProfiles,
                initialProfiles = childPreparation?.descriptors.orEmpty())
            preparingChildren = children
            val devices = RunDeviceResources(application, resultPolicy = platformSnapshot.resultPolicy)
            preparingDevices = devices
            val registry = AndroidToolRegistry.create(devices, contextTools, enableUserBarrier=!voiceConversation && interactiveSnapshot.enabled && gui == null)
            val capabilities = SessionCapabilities(gui?.sessionId ?: terminalJobPreparation?.identity?.sessionId ?: terminalRun?.preview?.identity?.sessionId ?: run.value,
                AndroidToolRegistry.capabilitiesFor(if (platformSnapshot.allDeviceTools) ReadOnlyTool.entries.toSet() else config.enabledTools(),
                    platformAllowed = platformSnapshot.platformAllowed) + contextTools.map { it.definition.capability } +
                    setOf(SkillRunSession.READ, SkillRunSession.RESOURCE,
                        app.daiyu.android.integration.tools.RunChildTaskAccess.CAPABILITY) +
                    (if (voiceConversation) emptySet() else setOf(app.daiyu.android.integration.tools.WaitSecondsTool.CAPABILITY)) +
                    // The request catalog still requires a current port and a checked write grant.
                    setOf(ScopedAssistantMemoryTools.READ) +
                    (if (voiceConversation) emptySet() else setOf(ScopedAssistantMemoryTools.WRITE)) +
                    (if (!voiceConversation && interactiveSnapshot.enabled && gui == null) setOf(AndroidToolRegistry.ASK_USER_CAPABILITY) else emptySet()) +
                    (if (children == null) emptySet() else setOf(RunChildModels.CAPABILITY,RunChildTasks.CAPABILITY)) +
                    (if (platformAction == null) emptySet() else setOf(platformAction.action.kind.capability)) +
                    (if (shizukuPreparation == null) emptySet() else setOf(app.daiyu.android.shizuku.RunShizukuCommands.CAPABILITY)) +
                    (if (browserBinding == null) emptySet() else setOf(RunBrowserTools.READ_CAPABILITY, RunBrowserTools.WRITE_CAPABILITY)) +
                    (if (mcpPreparation == null) emptySet() else setOf(app.daiyu.android.mcp.McpRunScope.CAPABILITY)) +
                    (if (liveMcp == null) emptySet() else setOf(app.daiyu.android.mcp.McpLiveScope.CAPABILITY)) +
                    (if (generation == null) emptySet() else setOf(RunGenerationTools.CAPABILITY)) +
                    (if (terminalRun == null) emptySet() else setOf(RunTerminalTools.CAPABILITY)) +
                    (if (terminalJobRun == null) emptySet() else setOf(TerminalJobSession.CAPABILITY)) +
                    (if (!voiceConversation && terminalRun == null && terminalJobRun == null && gui == null &&
                        generation == null) setOf(RunCommandTools.CAPABILITY) else emptySet()) +
                    (if (gui == null && !ordinaryScreen) emptySet() else setOf(app.daiyu.android.gui.GuiScreenToolFactory.CAPABILITY)) +
                    (if (ordinaryBrowserSettings == null || ordinaryBrowserSettings.access == app.daiyu.android.browser.session.BrowserAccess.DISABLED)
                        emptySet() else setOf(RunBrowserTools.READ_CAPABILITY, RunBrowserTools.WRITE_CAPABILITY)) +
                    (if (!ordinaryRun) emptySet() else app.daiyu.android.platform.actions.PlatformActionKind.entries.map { it.capability }.toSet() +
                        setOf(TerminalJobSession.CAPABILITY) +
                        setOf(RunGenerationTools.CAPABILITY) +
                        (if (ordinaryShizuku?.uid == null) emptySet() else setOf(app.daiyu.android.shizuku.RunShizukuCommands.CAPABILITY))))
            val backgroundFactory: ((app.daiyu.android.domain.runtime.RunExecutionOwner, SessionCapabilities,
                app.daiyu.android.domain.tools.TaskAuthorization) -> RunChildTasks)? =
                if(!withChildren) null else { owner, grants, authorization ->
                    val admittedConfiguration = currentChildConfiguration()
                    val admittedModels: Map<String, ChildModelDefinition> = admittedConfiguration ?: emptyMap()
                    val supervisor = checkNotNull(childSupervisor)
                    val ownerKey = SubAgentConfigKey.Conversation(conversationId.value)
                    val currentConfiguration = childPreferences.snapshot(ownerKey)
                    supervisor.reconcile(conversationId.value) { pool -> childPoolLimit(currentConfiguration, ownerKey, pool) }
                    synchronized(this) {
                        check(!closed)
                        val binding=supervisor.bind(owner,grants,authorization,admittedModels, executionChildren, ::backgroundTasksChanged)
                        RunChildTasks(supervisor, binding, admittedModels.keys, currentChildModels, currentChildProfiles,
                            initialProfiles = admittedConfiguration?.descriptors.orEmpty()).also { tasks ->
                            backgroundRuns[run] = tasks
                            childRunFactories[run] = childRunFactory
                            mainRuns[conversationId]?.takeIf { it.initial.runId == run && it.childrenPauseRequested }?.let { lifetime ->
                                lifetime.pausedChildren = ChildPauseCapture(tasks, tasks.pauseGroup())
                            }
                        }
                    }
                }
            // Only the consumed, controller-owned approval may open the real Android transport.
            // The SAME frozen authorization reaches Dispatcher and RunShizukuCommands.bind.
            val shizuku=shizukuPreparation?.open(shizukuAccess)
            fun ordinaryBrowserScope(realOwner: app.daiyu.android.domain.runtime.RunExecutionOwner,
                task: app.daiyu.android.domain.tools.TaskAuthorization): RunOwnedToolScope? {
                if (!requestProvider.requestOptions.searchToolsEnabled) return null
                val settings = ordinaryBrowserSettings ?: return null
                if (settings.access == app.daiyu.android.browser.session.BrowserAccess.DISABLED) return null
                return RunOrdinaryBrowserTools(application, realOwner, task, checkNotNull(ordinaryAssistant), assistant.id,
                    settings) { binding -> ordinaryBrowserOpened(assistant, binding) }
            }
            val terminalBusy = { terminalConflict(conversationId, workspace.resolved.hostDirectory.toPath()) }
            val tools = RunCatalogTools(registry, capabilities, toolLedger, conversationId, run, devices, children,
                backgroundFactory, memoryContext=assistantContext, liveAssistant=liveAssistant, childTaskAccess=childTaskAccess, mcp=mcpPreparation?.scope, liveMcp=liveMcp,
                workspacePin = workspace, referenceReader = referenceReader, screenImages = screenToolImages,
                allowedToolNames = if (voiceConversation) setOf(RunBrowserTools.READ_TOOL_NAME, RunBrowserTools.WRITE_TOOL_NAME) else null,
                ordinaryFactory = if (voiceConversation) { realOwner, _, task ->
                    listOfNotNull(ordinaryBrowserScope(realOwner, task))
                } else if (!ordinaryRun) null else { realOwner, grants, task ->
                    val jobHost = ((application as? ChatApplication)?.terminalProvider?.state?.value as?
                        app.daiyu.android.terminal.TerminalApplicationState.Ready)?.application
                    val jobLinuxState = jobHost?.linuxStateOnWorker()
                    val jobReference = workspace.resolved.rootfs?.let { app.daiyu.android.terminal.LinuxGenerationRef(it.environmentId, it.generation) }
                        ?: jobLinuxState?.selected
                    val jobLinuxRoot = jobHost?.workspaceRootsOnWorker()?.firstOrNull {
                        it.environmentId == jobReference?.environmentId && it.generation == jobReference?.generation
                    }
                    val jobLinux = app.daiyu.android.integration.tools.CommandLinuxBinding.freeze(jobLinuxState, jobReference) {
                        if (jobHost == null || jobReference == null || jobLinuxRoot == null) null else
                            jobHost.freezeTerminalLaunchOnWorker(jobReference, application.cacheDir,
                                workspace.resolved.hostDirectory, workspace.linux(jobReference))
                    }.launch
                    val androidLaunch = TerminalPtyLaunch.Android(listOf("/system/bin/sh"), androidCommands.environment,
                        checkNotNull(androidCommands.workingDirectory))
                    val jobConfigurations = mutableMapOf("android" to androidCommands)
                    try { jobLinux?.let { jobConfigurations["linux"] = it.commandConfiguration() } }
                    finally { jobLinux?.close() }
                    val generationInputs by lazy { messageImages.generationInputs(user) }
                    val scopes = mutableListOf<RunOwnedToolScope>()
                    try {
                        scopes.add(RunOrdinaryPlatformTools(realOwner, task,
                            app.daiyu.android.platform.actions.AndroidPlatformActionBackend(application)))
                        ordinaryBrowserScope(realOwner, task)?.let(scopes::add)
                        if (ordinaryScreen) {
                            val location = RunScreenLocation(realOwner, taskSurfaceStore, application.packageName,
                                current = { isRunUnfenced(assistant) && screenControl.enabled(realOwner.conversationId.value) },
                                present = ::presentToolLocation)
                            scopes.add(RunOrdinaryGuiTools(realOwner, task, location, screenToolImages,
                                app.daiyu.android.virtualscreen.VirtualScreenSession.configured(application, realOwner.conversationId.value),
                                screenControl))
                        }
                        ordinaryShizuku?.uid?.let { uid ->
                            val scope = RunOrdinaryShizukuTools(realOwner, task, grants, shizukuAccess, uid, runMode)
                            ordinaryShizukuScope = scope
                            scopes.add(scope)
                        }
                        scopes.add(RunOrdinaryGenerationTools(realOwner, task, null, null,
                            latestConfiguration = currentOrdinaryGeneration, resourcesFor = ::retainGenerationResources,
                            currentInputs = { generationInputs }) { isRunUnfenced(assistant) })
                        scopes.add(RunOrdinaryJobTools(application, realOwner, task, grants, jobConfigurations,
                            terminalBusy = terminalBusy, launch = { environment -> if (environment == "android") androidLaunch else {
                                if (jobHost == null || jobReference == null || "linux" !in jobConfigurations) null else
                                    jobHost.freezeTerminalLaunchOnWorker(jobReference, application.cacheDir,
                                        workspace.resolved.hostDirectory, workspace.linux(jobReference))
                            } }, pinWorkspace = { workspace.retain() }, retainJob = { session ->
                                retainOrdinaryTerminalJob(assistant, session, workspace.resolved.hostDirectory.toPath())
                            }, managedJobDrained = ::managedTerminalJobDrained, approveJob = approveOrdinaryTerminalJob,
                            readPrevious = { id ->
                                val conversation = realOwner.conversationId
                                val original = terminalJobRuns(conversation).find { it.jobId == id }
                                original?.inspectOnWorker()?.takeIf { it.optBoolean("ok") }
                                    ?: runCatching {
                                        app.daiyu.android.terminal.TerminalJobHistoryReader(application)
                                            .pageById(conversation.value, id)
                                    }.getOrNull()
                            }))
                        scopes.toList()
                    } catch (failure: Throwable) {
                        scopes.forEach { scope ->
                            try { scope.close() }
                            catch (cleanup: Throwable) { if (cleanup !== failure) failure.addSuppressed(cleanup) }
                        }
                        throw failure
                    }
                },
                platformAction=platformAction?.scope,
                onCatalogReady = browserPreparation?.childPlan?.let { plan -> { realOwner: app.daiyu.android.domain.runtime.RunExecutionOwner,
                    grants: SessionCapabilities, task: app.daiyu.android.domain.tools.TaskAuthorization ->
                    val childProvider = provider.withoutNativeSearch()
                    val childOwner = plan.scope.owner
                    val childInitial = Message(MessageId(childOwner.assistantMessageId), conversationId,
                        RunId(childOwner.childRunId), Message.ASSISTANT_ROLE, emptyList(), RunStatus.RUNNING)
                    val childLabel = "子代理 ${childOwner.childRunId.take(8)}"
                    val parentAnchor = app.daiyu.android.timeline.TimelineAnchor(conversationId.value, run.value, assistant.id.value, 0)
                    var childActivity: app.daiyu.android.timeline.CompressionActivity? = null
                    val childContext = app.daiyu.android.context.ProductionContextPreparation.childRuntime(
                        application, childInitial, childProvider, childLabel, systemPrompt = assistantContext.systemPrompt) { activity ->
                        childActivity = activity
                        postCompressionActivity(activity.copy(anchor = parentAnchor))
                    }
                    plan.launch(application, realOwner, grants, task, toolLedger,
                        checkNotNull(runtimeStore).childTasks, browserChildCapacity,
                        model = {
                            val port = sessionModel?.invoke(childProvider, assistantContext, screenSessionContext(conversationId))
                                ?: assistantModel?.invoke(childProvider, assistantContext) ?: model(childProvider.asModelSettings())
                            childRecoveryPort(childProvider, port, frozenReconnect.settings)
                        },
                        onChanged = ::browserChildrenChanged,
                        childUsage = checkNotNull(runtimeStore).childUsage, contextRuntime = childContext,
                        onCheckpoint = { checkpoint ->
                            app.daiyu.android.timeline.ChatTimelineStore.contextLimit(checkpoint, childLabel, parentAnchor)?.let { entry ->
                                synchronized(this) { if (!closed) persistReconnect(entry) }
                            }
                            val summary = checkpoint.history.firstOrNull { it.role != "system" }
                            val wrapped = (summary?.blocks?.singleOrNull() as? MessageBlock.Text)?.text
                            val summaryText = wrapped?.let(app.daiyu.android.context.SummaryCheckpoint::unframe)
                            if ((checkpoint.context?.compactions ?: 0) > 0 && summary?.id?.value?.startsWith("summary-") == true &&
                                summaryText != null) {
                                val archiveId = summary.id.value.removePrefix("summary-")
                                childActivity?.takeIf { it.id == archiveId && !it.waiting && it.failure == null }?.let { activity ->
                                    val entry = app.daiyu.android.timeline.ChatTimelineEntry.Compression(
                                        archiveId, parentAnchor, System.currentTimeMillis(), summaryText, activity.model, activity.messages,
                                        null, app.daiyu.android.context.TokenTailCompression.messageTokens(summary), agentLabel = childLabel)
                                    synchronized(this) { if (!closed) persistReconnect(entry) }
                                }
                            }
                        })
                } },
                authorization=platformAction?.scope?.authorization ?: mcpPreparation?.scope?.authorization ?: terminalJobRun?.authorization ?: terminalRun?.authorization ?: shizukuAuthorization ?: gui?.let {
                    app.daiyu.android.domain.tools.TaskAuthorization(capabilities.sessionId, run.value,
                        checkNotNull(it.delivery).writes)
                } ?: browserPreparation?.childPlan?.parentAuthorization ?: browserBinding?.let {
                    app.daiyu.android.domain.tools.TaskAuthorization(capabilities.sessionId, run.value, it.requiredWrites)
                }, shizuku=shizuku, browser=browserBinding, terminal=terminalRun?.binding, gui=gui?.session, terminalJobs=terminalJobRun,
                commandFactory = if (RunCommandTools.CAPABILITY !in capabilities.enabled) null else { realOwner, task ->
                    val host = ((application as? ChatApplication)?.terminalProvider?.state?.value as?
                        app.daiyu.android.terminal.TerminalApplicationState.Ready)?.application
                    val commandLinuxState = host?.linuxStateOnWorker()
                    val reference = workspace.resolved.rootfs?.let { app.daiyu.android.terminal.LinuxGenerationRef(it.environmentId, it.generation) }
                        ?: commandLinuxState?.selected
                    val commandLinux = host?.commandRootOnWorker(reference)
                    val linuxBinding = app.daiyu.android.integration.tools.CommandLinuxBinding.freeze(commandLinuxState, reference, commandLinux?.rejection) {
                        if (host == null || reference == null || commandLinux?.installation == null) null else
                            host.freezeTerminalLaunchOnWorker(reference, application.cacheDir, workspace.resolved.hostDirectory,
                                workspace.linux(reference))
                    }
                    val launch = linuxBinding.launch
                    try {
                        RunCommandTools.android(application, realOwner, task, launch, terminalBusy = terminalBusy,
                            workingDirectory = workspace.resolved.hostDirectory, privateWorkspace = workspace.resolved.rootfs == null,
                            linuxState = linuxBinding.state,
                            androidConfiguration = androidCommands, shizukuUid = ordinaryShizuku?.uid,
                            shizukuBackend = { ordinaryShizukuScope?.backendForCommands() },
                            imageReceipt = { context, png ->
                                screenToolImages.fileReceipt(realOwner.conversationId.value, realOwner.runId.value,
                                    context.invocation.id.value, png)
                            },
                            approve = { context, effect, disclosure ->
                            commandApprovals.await(CommandApprovalRequest(realOwner, context.invocation.id.value,
                                effect, disclosure), context.cancelled)
                        })
                    } catch (failure: Throwable) { launch?.close(); throw failure }
                },
                authorizationFactory = if (nativeVideo != null) { realOwner ->
                    nativeVideo.first.bindOwner(realOwner)
                    app.daiyu.android.domain.tools.TaskAuthorization(capabilities.sessionId, run.value,
                        browserBinding?.requiredWrites.orEmpty())
                } else if (generation == null) null else { realOwner ->
                    synchronized(this) {
                        check(generationEntry === generation)
                        val session = checkNotNull(generation.session)
                        if (closed || session.cleanupRequested) {
                            // This real Runner owner can validate a late durable receipt, never paid work.
                            session.validateOwnerForReceipt(realOwner, session.token.preview.editor, generation.identity)
                            notifyChanged()
                            error("generation_session_stopped")
                        }
                        session.bindOwner(realOwner, session.token.preview.editor, generation.identity,
                            capabilities.sessionId).also { notifyChanged() }
                    }
                },
                generationFactory = if (generation == null) null else { realOwner, grants, task ->
                    val retained = synchronized(this) {
                        check(generationEntry === generation && !closed)
                        checkNotNull(generationResources)
                    }
                    checkNotNull(generation.session).openLeaf(realOwner, grants, task, retained,
                        isCurrentOwner = { synchronized(this) {
                            generationEntry === generation && !closed &&
                                mainRuns[realOwner.conversationId]?.let { !it.fenced && realOwner.owns(it.initial) } == true
                        } })
                }) { grants, authorization ->
                SkillToolRegistry(application).captureForRun(grants, authorization,
                    selection = liveAssistant.current.enabledSkillIds.toSet())
            }
            token.workspaceTransferred = true
            preparingTools = tools
            if (mcpPreparation != null) token.mcpCatalog = tools
            if (terminalRun != null || terminalJobRun != null) token.terminalCatalog = tools
            synchronized(this) { gui?.catalog = tools }
            generation?.catalog = tools
            // GUI evidence is already frozen in preparedContext.messages; do not append it again.
            val hasContextWindow = preparedContext.frozen.policy.contextTokens != null
            val bindingStore = checkNotNull(runtimeStore)
            pendingBindingStore = bindingStore
            bindingStore.bindContextUsage(assistant, app.daiyu.android.ui.model.ContextUsageModel(
                frozenProvider.editor.slotId, provider.model, frozenProvider.configurationRevision,
                provider.contextWindowOverride?.toLong(), frozenProvider.editor.registryRevision,
                frozenProvider.contextReceiptIdentity))
            bindingStore.bindCompressionModel(assistant, preparedContext.frozen.summaryIdentity)
            val contextStart = if (!hasContextWindow) null else
                app.daiyu.android.storage.CloudContextUsageStore.start(database.readableDatabase,
                    conversationId, bindingStore.contextUsageModel(conversationId))
            val owned = ChatRunner(observedModel, database, tools,
                RunnerOptions(replyAdmission = replyAdmission,
                    freezeHistory = { app.daiyu.android.context.freezeContextMessages(it).also { rows -> runMemory.index(rows.size) } },
                    logicalArchiveTail = preparedContext.history.logicalTail,
                    onStreamOutput = outputRate::accept,
                    onRequestCompletedBoundary = { outputRate.complete(); synchronized(this) { notifyChanged() } },
                    onWorkflowClosureRequested = { synchronized(this) { notifyChanged() } },
                    diagnostics = app.daiyu.android.diagnostics.RuntimeDiagnosticBridge, reconnect=frozenReconnect.runnerPolicyWithDiagnostics { event ->
                    // Capture before enqueueing UI work so a later fence cannot erase an emitted terminal.
                    synchronized(this) {
                        val original = reconnectResources?.get()
                        val current = original?.presented
                        if (original == null || !installed(original) || original.fenced || closed ||
                            current?.id != assistant.id || current.runId != run ||
                            current.conversationId != conversationId) return@runnerPolicyWithDiagnostics
                        val id = "error-reconnect:${run.value.length}:${run.value}:${event.reconnectId.length}:${event.reconnectId}"
                        val previous = reconnectTimeline[id]
                        if (previous != null && !app.daiyu.android.timeline.reconnectTransitionAllowed(previous.status, event.status)) return@runnerPolicyWithDiagnostics
                        val logical = MessageHistory.expand(listOf(current))
                        val anchor = previous?.anchor ?: app.daiyu.android.timeline.TimelineAnchor.at(logical, logical.lastIndex)
                        val position = if (previous != null) previous.position else
                            app.daiyu.android.timeline.ReconnectPosition.atEnd(logical, anchor)
                        val entry = app.daiyu.android.timeline.ChatTimelineEntry.Reconnect(id,
                            anchor,
                            previous?.created ?: System.currentTimeMillis(), event.status,
                            maxOf(previous?.elapsedMs ?: 0, event.elapsedMs), app.daiyu.android.model.reconnect.reconnectErrorDetails(event.reason, event.diagnostic), event.round, provider.model, position)
                        reconnectTimeline[id] = entry
                        if (event.status == "running") reconnectObservedAt[id] = android.os.SystemClock.elapsedRealtime()
                        else reconnectObservedAt.remove(id)
                        app.daiyu.android.timeline.ChatTimelineStore.changed(entry.anchor.conversationId)
                        persistReconnect(entry)
                    }
                    val notice = when (event.status) {
                        "running" -> "正在重连"
                        "stopped" -> "重连已暂停或停止"
                        "failed" -> "重连未恢复"
                        else -> null
                    }
                    postReconnectNotice(notice?.let { "$it · 第${event.round + 1}轮 · ${event.elapsedMs / 1000}秒" })
                },
                    runtimeStore=bindingStore, receiptBatchExecutor=isolatedReceipts?.let { offline ->
                        check(application.packageName == "app.daiyu.android.synthetic" && application !is ChatApplication)
                        offline(tools)
                    } ?: tools,
                    contextRuntime = if (preparedContext.frozen.policy.contextTokens == null) null
                        else app.daiyu.android.context.ProductionRunContext(preparedContext.frozen, assistant,
                            replayProtocol = requestProvider.protocol, systemPrompt = assistantContext.systemPrompt,
                            archiveToolResult = contextService::archiveToolResult,
                            requestHeader = app.daiyu.android.context.HarnessRequestPolicy.header(requestProvider, assistantContext.systemPrompt),
                            liveHeader = {
                                val prompt = liveAssistant.current.systemPrompt
                                prompt to app.daiyu.android.context.HarnessRequestPolicy.header(requestProvider, prompt)
                            },
                            initialMeter = contextStart?.meter,
                            videoInputs = videoPlan?.inputs ?: modelVideoInputs) { activity ->
                            synchronized(this) {
                                val original = reconnectResources?.get()
                                if (original != null && installed(original) && !original.fenced) {
                                    if (activity.running && !activity.waiting) runtimeStore?.bindCompressionModel(assistant, activity.model, activity)
                                    postCompressionActivity(activity)
                                } else if (!activity.running) {
                                    // A revoked operation may release its row, never publish late success/failure.
                                    postCompressionActivity(activity.copy(succeeded = false, failure = null))
                                }
                            }
                        },
                    onUsage = { synchronized(this) {
                        if (!closed && runFor(assistant) != null) notifyChanged()
                    } },
                    onToolBatchActivity = { owner -> synchronized(this) {
                        val original = reconnectResources?.get()
                        if (original != null && installed(original) && !original.fenced && !closed &&
                            owner.owns(original.initial)) enqueueChange(owner.conversationId, batchEdge = true)
                    } },
                    onToolPresentationChanged = { owner -> synchronized(this) {
                        val original = reconnectResources?.get()
                        if (original != null && installed(original) && !original.fenced && !closed &&
                            owner.owns(original.initial)) notifyChanged()
                    } },
                    onNativeSearch = { event -> publishNativeSearch(assistant, event) },
                    onReasoning={ event -> publishReasoning(assistant,event) })) {
                synchronized(this) {
                    val lifetime = runFor(assistant)
                    if(!closed && lifetime != null && it.id==assistant.id && it.runId==run && it.conversationId==conversationId) {
                        val before = lifetime.presented
                        if (before.status == RunStatus.RUNNING && it.status != RunStatus.RUNNING)
                            refreshBalancesAfterStreaming(lifetime)
                        lifetime.presented = it
                        if (runningContentOnly(before, it)) enqueueChange(conversationId) else notifyChanged()
                        before
                    } else null
                }?.let { before ->
                    acceptedTitle.get()?.let { title -> petTransitions.afterCommit(before, it, title) }
                }
            }
            owned to tools
        } catch (failure: Exception) {
            android.util.Log.e("DaiyuRunPreparation", "prepare_failed type=${failure.javaClass.name} frames=" +
                failure.stackTrace.take(12).joinToString(" <- ") { "${it.className}.${it.methodName}:${it.lineNumber}" })
            auxiliaryPort?.close()
            if(preparingTools!=null) closeUnacceptedTools(token, preparingTools, conversation?.id, conversationId)
            else {
                preparingDevices?.close()
                preparingChildren?.close()
                preparingLiveMcp?.close()
            }
            localProblem("运行准备失败");notifyChanged();return null
        }
        imageSendTimings?.reached(ImageSendMilestone.RESOURCES_READY)
        textTiming?.reached(TextPoint.RESOURCES_READY)
        val (owned, tools) = prepared
        if (childPreparation != null && !runCatching { childPreparation.isCurrent() }.getOrDefault(false)) {
            imageSendTimings?.blocked(ImageAcceptanceBlock.CHILD_CONFIGURATION_STALE)
            auxiliaryPort?.close(); closeUnacceptedTools(token, tools, conversation?.id, conversationId)
            problem="子代理配置或提供商已变化";notifyChanged();return null
        }
        val providerBlock = runCatching {
            val binding = database.modelBinding(conversation?.id)
            when {
                binding == null -> ImageAcceptanceBlock.MODEL_BINDING_MISSING
                binding.providerSlotId != frozenProvider.editor.slotId -> ImageAcceptanceBlock.PROVIDER_SLOT_CHANGED
                binding.localModelIdentity != frozenProvider.localModelIdentity -> ImageAcceptanceBlock.MODEL_IDENTITY_CHANGED
                !providers.isCurrentConversation(binding, frozenProvider) -> ImageAcceptanceBlock.PROVIDER_CONFIGURATION_STALE
                else -> null
            }
        }.getOrElse { ImageAcceptanceBlock.PROVIDER_CHECK_FAILED }
        if (providerBlock != null) {
            imageSendTimings?.blocked(providerBlock)
            auxiliaryPort?.close(); closeUnacceptedTools(token, tools, conversation?.id, conversationId)
            problem="提供商选择或配置已变化";notifyChanged();return null
        }
        // Only the in-memory admission gate is under the controller monitor. In particular,
        // beginCommit must never encompass SQLite or provider/model I/O.
        if (terminalPreparation != null && runCatching { terminalConfiguration(conversation) }.getOrNull() !=
            (terminalPreparation.assistant to terminalPreparation.provider)) {
            imageSendTimings?.blocked(ImageAcceptanceBlock.TERMINAL_CONFIGURATION_STALE)
            closeUnacceptedTools(token, tools, conversation?.id, conversationId)
            return null
        }
        if (terminalJobPreparation != null && runCatching { terminalConfiguration(conversation) }.getOrNull() !=
            (terminalJobPreparation.assistant to terminalJobPreparation.provider)) {
            imageSendTimings?.blocked(ImageAcceptanceBlock.TERMINAL_CONFIGURATION_STALE)
            closeUnacceptedTools(token, tools, conversation?.id, conversationId)
            return null
        }
        val mayCommit=synchronized(this) {
            val block = when {
                preparation !== token -> ImageAcceptanceBlock.PREPARATION_REPLACED
                closed -> ImageAcceptanceBlock.CONTROLLER_CLOSED
                token.revoked -> ImageAcceptanceBlock.PREPARATION_REVOKED
                token.committing -> ImageAcceptanceBlock.ALREADY_COMMITTING
                !auxiliaryCurrent() -> ImageAcceptanceBlock.AUXILIARY_CONFIGURATION_STALE
                token.cancellation.isCancelled -> ImageAcceptanceBlock.TOKEN_CANCELLED
                platformAction?.cancelled == true || shizukuPreparation?.isCancelled() == true ||
                    mcpPreparation?.confirmed == false || browserPreparation?.isCancelled == true ->
                    ImageAcceptanceBlock.AUTHORIZATION_REVOKED
                imageAttempt != null && !imageAttempt.beginCommit() -> ImageAcceptanceBlock.IMAGE_HANDLE_REFUSED
                else -> null
            }
            if (block == null) token.committing = true
            else imageSendTimings?.blocked(block, token.revocation, imageAttempt?.handle?.firstCancellationSource())
            block == null
        }
        if (!mayCommit) { auxiliaryPort?.close(); closeUnacceptedTools(token, tools, conversation?.id, conversationId); return null }
        heapWindow?.enter(SendHeapStep.ADMIT)
        imageSendTimings?.reached(ImageSendMilestone.ACCEPTANCE_START)
        textTiming?.reached(TextPoint.ACCEPTANCE_START)
        var databaseSendEntered=false
        val saved=try {
            checkNotNull(token.summaryPreparation).seal()
            if (videoAttempt != null) {
                val receipt = videoAttempt.commit(database, physicalVideoHistory, checkNotNull(videoPrepared),
                    checkNotNull(videoPlan), assistantContext.assistantId, frozenDraft, replyIdentity = replyIdentity,
                    expectedWorkspaceBinding = token.workspaceBinding, modelSnapshot = modelVideoHistory,
                    successorDraft = token.composerSendPause?.draft,
                    cancelled = { preparationCancelled(token) || (hasVideoFiles && token.videoRouteEpoch != videoRouteEpoch.get()) },
                    beforeSend = { db ->
                        check(database.modelBinding(conversation?.id) == ConversationModelBinding(
                            frozenProvider.editor.slotId, checkNotNull(frozenProvider.localModelIdentity))) { "会话模型已变化" }
                        val table = if (conversation == null) "composer" else "conversations"
                        val ownerId = conversation?.id?.value ?: "1"
                        val binding = db.rawQuery("SELECT workspace_binding FROM $table WHERE id=?", arrayOf(ownerId)).use {
                            check(it.moveToFirst()); if (it.isNull(0)) null else it.getString(0)
                        }
                        check(binding == token.workspaceBinding) { "send_workspace_changed" }
                        check(app.daiyu.android.domain.context.ContextRevision.digest(physicalVideoHistory.rows) ==
                            preparedContext.expectedHistoryRevision)
                    })
                token.videoReceipt = receipt
                check(receipt.outcome == VideoDraftOutcome.ACCEPTED) { "video_acceptance_unconfirmed" }
                token.videoCommitted = true
                checkNotNull(videoAttempt.acceptedConversation)
            } else {
            val commit: () -> Conversation? = {
                try { DatabaseTransactions { database.writableDatabase }.run { db ->
                textTiming?.reached(TextPoint.WRITE_TRANSACTION)
                val ownerExists=db.rawQuery("SELECT 1 FROM conversations WHERE id=?",
                    arrayOf(conversationId.value)).use {it.moveToFirst()}
                check(ownerExists == (conversation != null)) { "send_owner_changed" }
                val successor = token.composerSendPause?.draft?.text
                val expectedDraft = successor ?: frozenDraft
                val sameDraft=if(conversation==null) db.rawQuery(
                    "SELECT 1 FROM composer WHERE id=1 AND draft=?", arrayOf(expectedDraft)
                ).use {it.moveToFirst()} else db.rawQuery(
                    "SELECT 1 FROM conversations WHERE id=? AND draft=?",
                    arrayOf(conversationId.value,expectedDraft)
                ).use {it.moveToFirst()}
                check(sameDraft) { "send_draft_changed" }
                app.daiyu.android.storage.SendHistoryRead.checkInterrupted()
                heapWindow?.enter(SendHeapStep.VERIFY_REVISION)
                textTiming?.reached(TextPoint.VERIFY_START)
                imageSendTimings?.reached(ImageSendMilestone.HISTORY_VERIFY_START)
                // Only a normal send can present the very same private immutable
                // rows that were measured during preparation. Revisions keep their
                // independent verification. Neither result authorizes the SQL write.
                val actualRevision = if (actionRevision == null && physicalVideoHistory.rows === preparedContext.physicalHistory)
                    app.daiyu.android.context.physicalSendRevision(physicalVideoHistory.rows)
                else app.daiyu.android.domain.context.ContextRevision.digest(physicalVideoHistory.rows)
                check(actualRevision == preparedContext.expectedHistoryRevision) {
                    "send_history_changed"
                }
                heapWindow?.enter(SendHeapStep.VERIFY_ROWS)
                textTiming?.reached(TextPoint.VERIFY_ROWS)
                ControllerVideoHistory(database).assertCurrent(db, physicalVideoHistory, strictBlocks = true)
                heapWindow?.enter(SendHeapStep.INSERT)
                textTiming?.reached(TextPoint.INSERT_START)
                imageSendTimings?.reached(ImageSendMilestone.HISTORY_VERIFY_END)
                databaseSendEntered=true
                if (actionRevision != null && !reuseStoredUser) messageActionStore.commitRevision(db, actionRevision)
                database.send(user,assistant,conversation==null,assistantContext.assistantId,
                    preserveDraft = actionRevision != null || conversation != null && successor != null,
                    preserveComposerDraft = conversation == null && successor != null, replyIdentity = replyIdentity,
                    videoInputs = revisionVideos, reuseStoredUser = reuseStoredUser,
                    expectedWorkspaceBinding = token.workspaceBinding,
                    expectedModelBinding = frozenProvider.editor.slotId to checkNotNull(frozenProvider.localModelIdentity),
                    verifiedHistory = retainedVideoHistory)
                } } catch (failure: Exception) {
                    // A failed pre-write CAS is definitely rejected, not an ambiguous commit.
                    if (browserPreparation != null && !databaseSendEntered) null else throw failure
                }
            }
            if (browserPreparation == null) checkNotNull(commit())
            else browserPreparation.accept(checkNotNull(browserBinding), commit)?.conversation
                ?: throw IllegalStateException("browser_acceptance_unconfirmed")
            }
        } catch (failure:Exception) {
            if (actionRevision != null) logRevisionPreparationFailure("acceptance", failure)
            token.persistenceUnconfirmed=databaseSendEntered || token.videoReceipt?.outcome == VideoDraftOutcome.UNKNOWN
            synchronized(this) {
                gui?.persistenceUnknown = token.persistenceUnconfirmed
            }
            val storageFailure = failure is android.database.sqlite.SQLiteException
            val storageNotice = "会话存储读取失败，草稿已保留"
            when {
                databaseSendEntered -> imageAttempt?.unknown()
                storageFailure -> imageAttempt?.rejected(storageNotice)
                else -> imageAttempt?.draftChanged()
            }
            auxiliaryPort?.close()
            closeUnacceptedTools(token, tools, conversation?.id, conversationId)
            localProblem(when {
                token.persistenceUnconfirmed -> "发送结果未确认"
                storageFailure -> storageNotice
                else -> "会话或编辑内容已变化"
            })
            notifyChanged();return null
        }
        heapWindow?.enter(SendHeapStep.COMMITTED)
        imageSendTimings?.reached(ImageSendMilestone.COMMITTED)
        textTiming?.reached(TextPoint.COMMITTED)
        // database.send returns only after its real two-row transaction receipt succeeds.
        if (conversation == null) {
            screenControl.acceptDraft(saved.id.value)
            interactiveMode.acceptDraft(saved.id.value)
        }
        if (token.videoRequired) token.videoCommitted = true
        token.admittedUserId = user.id.value
        acceptedTitle.set(saved.title)
        // Explicit New chat already has a durable row. Admit only its first accepted turn,
        // never restoration, regeneration, or a subsequent send as title catch-up.
        // Title preparation failure cannot turn the accepted chat receipt into rejection.
        if (!voiceConversation && physicalVideoHistory.rows.isEmpty() && actionRevision == null) {
            try {
                val coordinator = titleCoordinator
                if (synchronized(this) { closed }) coordinator.close()
                else {
                    val preparedTitle = coordinator.prepare(saved.id, run, requestProvider)
                    preparedTitle.job?.let { enqueueAcceptedTitle(it, user) }
                    if (preparedTitle.outcome == app.daiyu.android.title.TitleOutcome.BINDING_UNAVAILABLE)
                        synchronized(this) { titleNotice = "独立标题模型绑定或配置无效" }
                }
            } catch (_: Exception) { titleNotice = "独立标题配置不可用" }
        }
        imageAttempt?.accepted(saved)
        heapWindow?.enter(SendHeapStep.INSTALL)
        heapWindow?.start(app.daiyu.android.diagnostics.CheckpointPressure.SendWindow.Startup.QUEUED)
        imageSendTimings?.reached(ImageSendMilestone.RECEIPT_READY)
        nativeVideo?.first?.accepted(user.takeUnless { reuseStoredUser },
            if (reuseStoredUser) emptyList() else videoPrepared?.inputs ?: revisionVideos)
        synchronized(this) { gui?.accepted = true }
        generation?.session?.recordPersistence(generation.identity, GenerationPersistenceReceipt.Accepted(saved))
        mediaOutput?.let { MediaResultRegistry.chat.accepted(assistant, it) }
        mainSessionContext.videoChatTrace?.run(VideoStep.ACCEPTED)
        val lifetime=RunResources(assistant,owned,tools,auxiliaryPort,token.summaryPreparation, requestProvider,
            frozenProvider.localModelIdentity?.let { frozenProvider.editor.slotId to it }, auxiliaryFrozen?.provider ?: provider, token.parallelText,
            outputRate = outputRate, memory = runMemory, videoTrace = mainSessionContext.videoChatTrace,
            ordinaryWorkspace = if (ordinaryRun) workspace.resolved.hostDirectory.toPath() else null,
            parallelToolRun = gui != null || browserPreparation != null || mcpPreparation != null ||
                imageAttempt != null || videoAttempt != null || token.video != null || voiceConversation)
        if (browserBinding?.visibleSupported == true) {
            lifetime.browserVisual = ControllerBrowserVisual(assistant, browserBinding,
                ownerCurrent = { isRunUnfenced(assistant) },
                pauseOriginal = { pauseForBrowser(assistant) },
                originalPaused = { owned.state().let {
                    it.phase == app.daiyu.android.domain.runtime.ExecutionPhase.PAUSED && it.pauseRequested
                } }, resumeOriginal = { epoch -> resume(assistant, epoch) },
                stopOriginal = { stop(assistant) })
        }
        val installed=synchronized(this) {
            val interruption = when {
                closed -> "controller_closed"
                token.revoked -> "preparation_revoked"
                !auxiliaryCurrent() -> "auxiliary_configuration_changed"
                token.cancellation.isCancelled -> "preparation_cancelled"
                shizukuPreparation?.isCancelled() == true -> "shizuku_cancelled"
                mcpPreparation?.confirmed == false -> "mcp_not_confirmed"
                browserPreparation?.isCancelled == true -> "browser_cancelled"
                else -> null
            }
            if (interruption != null) {
                // This branch already has a durable user message. Keep the gate observable even
                // when verbose diagnostics are off; the log contains fixed categories only.
                logAcceptedRunInterruption("install", interruption, token)
                false
            } else {
                if(imageAttempt!=null) { imageProvider=provider; imageProviderConfiguration=frozenProvider }
                if (cleanupProblemRevisions.values.none { it == problemRevision }) problem=null
                check(mainRuns.putIfAbsent(conversationId, lifetime) == null)
                token.video?.let { check(videoSessions.putIfAbsent(run, it) == null) }
                failedPresentation.remove(conversationId)
                retainExecution(token, assistant)
                conversationMarkersChanged()
                val preview = regenerationPreviews[conversationId]
                if (preview != null && preview.key == token.revisionKey) {
                    regenerationPreviews[conversationId] = preview.copy(assistantId = assistant.id.value,
                        userId = user.id.value, replyIdentity = replyIdentity, pausing = token.pauseAfterCommit)
                    if (token.pauseAfterCommit) owned.pause()
                }
                token.composerSendPause?.let { control ->
                    if (control.requested) owned.pause()
                    control.installedOwner = assistant
                }
                token.summaryTransferred = true
                reconnectResources = java.lang.ref.WeakReference(lifetime)
                generation?.let { it.runner=owned; it.catalog=tools }
                val firstHistory = app.daiyu.android.media.ScreenHistoryProjection.Pending(runHistory)
                lifetime.memory.install(runHistory.size)
                enqueueSlice(lifetime,allowStopped=true,firstAfterCommit=true) {
                    val interruption = synchronized(this) {
                        when {
                            closed -> "controller_closed"
                            token.revoked -> "preparation_revoked"
                            lifetime.fenced -> "run_fenced"
                            else -> null
                        }.also { if (it != null) logAcceptedRunInterruption("first_slice", it, token) }
                    }
                    if (interruption != null) {
                        val interrupted=assistant.copy(status=RunStatus.INTERRUPTED)
                        database.save(interrupted)
                        RunSlice.Completed(interrupted)
                    } else if (heapWindow == null) owned.startSlice(assistant, firstHistory.take())
                    else heapWindow.firstSlice { owned.startSlice(assistant, firstHistory.take()) }
                }
                // The first slice (including a posted start rejection) now owns cleanupRun.
                pendingBindingStore = null
                notifyChanged();true
            }
        }
        if(!installed) {
            lifetime.videoTrace?.run(VideoStep.NOT_STARTED)
            // Main-run installation lost AFTER acceptance: do not open its provider request.
            auxiliaryPort?.close()
            closeUnacceptedTools(token, tools, conversation?.id, conversationId)
            try {database.save(assistant.copy(status=RunStatus.INTERRUPTED))} catch (_:Exception) { }
        }
        imageSendTimings?.reached(ImageSendMilestone.RUN_INSTALL_END)
        textTiming?.reached(TextPoint.INSTALL_END)
        return saved
        } finally {
            pendingBindingStore?.releaseRunBindings(assistant)
        }
    }
    // Fixed categories only: no chat content, credentials, or conversation identifiers.
    private fun logAcceptedRunInterruption(phase: String, cause: String, token: Preparation) {
        val source = token.revocation?.name ?: "none"
        android.util.Log.w("DaiyuChatSend", "accepted_run_interrupted phase=$phase cause=$cause revocation_source=$source")
    }

    private fun enqueueSlice(lifetime:RunResources,allowStopped:Boolean=false,firstAfterCommit:Boolean=false,work:()->RunSlice) {
        check(!lifetime.busy)
        lifetime.busy=true
        val task = Runnable {
            val allowed=synchronized(this) {
                val start = installed(lifetime) && (allowStopped || !lifetime.fenced)
                if (start && !lifetime.fenced) lifetime.memory.mark(DmrReason.SLICE)
                start
            }
            lifetime.videoTrace?.run(if (allowed) VideoStep.RUN_START else VideoStep.NOT_STARTED)
            if (allowed) diagnostics?.recordAsync(app.daiyu.android.diagnostics.DiagnosticEvent.RUN_SLICE_STARTED)
            val result=if(allowed) runCatching {
                lifetime.memory.slice { RuntimeDiagnostics.measure(RuntimeDiagnostics.Stage.RUN, work = work) }
            } else null
            result?.fold(onSuccess = { slice ->
                lifetime.videoTrace?.let { video -> when (slice) {
                    is RunSlice.Suspended -> video.run(VideoStep.WAITING_USER)
                    is RunSlice.Completed -> video.run(VideoStep.RUN_END, slice.message.status,
                        slice.message.blocks.any { it is MessageBlock.Text && it.text.isNotBlank() })
                } }
                diagnostics?.recordAsync(when (slice) {
                    is RunSlice.Suspended -> app.daiyu.android.diagnostics.DiagnosticEvent.RUN_WAITING_USER
                    is RunSlice.Completed -> when (slice.message.status) {
                        RunStatus.COMPLETED -> app.daiyu.android.diagnostics.DiagnosticEvent.RUN_COMPLETED
                        RunStatus.INTERRUPTED -> app.daiyu.android.diagnostics.DiagnosticEvent.RUN_INTERRUPTED
                        else -> app.daiyu.android.diagnostics.DiagnosticEvent.RUN_FAILED
                    }
                })
            }, onFailure = { failure ->
                lifetime.videoTrace?.run(VideoStep.RUN_ERROR)
                RuntimeDiagnostics.runSliceFailure(failure)
                diagnostics?.recordAsync(app.daiyu.android.diagnostics.DiagnosticEvent.RUN_FAILED)
            })
            postSliceResult(lifetime, result)
        }
        try {
            runExecutor.execute(task)
        } catch (rejected: RejectedExecutionException) {
            if (!firstAfterCommit) throw rejected
            // The transaction is already authoritative. Fail this reply, not the send receipt.
            lifetime.videoTrace?.run(VideoStep.NOT_STARTED)
            RuntimeDiagnostics.runSliceFailure(rejected)
            diagnostics?.recordAsync(DiagnosticEvent.RUN_FAILED)
            postSliceResult(lifetime, Result.failure(rejected), startRejected = true)
        }
    }

    private fun postSliceResult(lifetime: RunResources, result: Result<RunSlice>?, startRejected: Boolean = false) {
        handler.post {synchronized(this) {
            if(!installed(lifetime)) return@synchronized
            lifetime.busy=false
            // A fenced queued resume has not consumed the Runner continuation.
            if(result==null && lifetime.offer!=null) lifetime.waiting=true
            if(result!=null) result.fold(
                onSuccess={slice -> when(slice) {
                    is RunSlice.Completed -> {lifetime.waiting=false;lifetime.offer=null;lifetime.result=slice.message;lifetime.terminalCommitted=true}
                    is RunSlice.Suspended -> {lifetime.offer=slice.offer;lifetime.waiting=true}
                }},
                onFailure={
                    if(lifetime.fenced && lifetime.runner.state().phase==app.daiyu.android.domain.runtime.ExecutionPhase.WAITING_USER) {
                        // stop may win after the queue gate but before resumeSlice takes its continuation.
                        lifetime.waiting=true
                    } else {
                        lifetime.waiting=false
                        // End the presentation without rewriting the durable send/checkpoint.
                        val error = when {
                            startRejected -> "消息已保存，但回复启动失败"
                            it is OutOfMemoryError -> "内存不足，回复已停止。正在核对已保存的内容，不会自动重发。"
                            else -> "保存失败，运行已停止；原检查点保留，重启代鱼后仅恢复历史"
                        }
                        val interrupted = lifetime.presented.copy(status = RunStatus.INTERRUPTED, error = error)
                        lifetime.result = interrupted
                        lifetime.recoveryRequired = true
                        lifetime.outOfMemory = it is OutOfMemoryError
                        if (!closed) lifetime.presented = interrupted
                        problem = interrupted.error
                        if (!startRejected) refreshBalancesAfterStreaming(lifetime)
                        fenceRun(lifetime)
                        handler.post {lifetime.runner.stop()}
                        if (!closed) notifyChanged()
                    }
                })
            if(lifetime.result!=null || lifetime.fenced) cleanupRun(lifetime)
            else if(lifetime.waiting) {
                lifetime.memory.mark(DmrReason.QUESTION)
                beginQuestion(lifetime,checkNotNull(lifetime.offer))
            }
        }}
    }
    private fun beginQuestion(lifetime:RunResources,offer:BarrierOffer) {
        val original=offer.context.owner
        if(!offer.waitingCommitted || !original.owns(lifetime.initial) || lifetime.fenced) {
            stopRun(lifetime);return
        }
        if(lifetime.question==null) {
            val scope=QuestionIdentity(original.conversationId.value,original.runId.value,original.ownerId,offer.pending.callId.value)
            val registry=QuestionRegistry(checkNotNull(questionStore),scope)
            lifetime.question=QuestionRunSession(registry,scope,lifetime.writer,lifetime.waiter,
                {synchronized(this) {installed(lifetime) && !lifetime.fenced && !closed}},
                {_,_->handler.post {synchronized(this) {
                    if(installed(lifetime)) {problem="提问清理未确认；请重试停止";stopRun(lifetime)}
                }}},original,
                {synchronized(this) {lifetime.offer.takeIf {installed(lifetime) && lifetime.waiting && !lifetime.fenced && !closed}}})
        }
        val accepted=checkNotNull(lifetime.question).begin(offer,
            onPending={record -> synchronized(this) {
                if(installed(lifetime) && lifetime.offer===offer && !lifetime.fenced && !closed) {
                    rememberQuestions(listOf(record));notifyChanged()
                }
            }},
            onResult={result -> synchronized(this) {
                if(!installed(lifetime) || lifetime.offer!==offer || !lifetime.waiting || lifetime.fenced || closed) return@synchronized
                val identity=result.identity
                if(identity.ownerId!=original.ownerId || identity.runId!=original.runId.value ||
                    identity.conversationId!=original.conversationId.value || identity.callId!=offer.pending.callId.value) {
                    stopRun(lifetime);return@synchronized
                }
                val receipt=when(result) {
                    is QuestionRunResult.Answered -> {
                        questionHistory[identity.storageKey]?.let {questionHistory[identity.storageKey]=identity to it.second.copy(answer=result.answer)}
                        ExecutionReceipt.Confirmed(org.json.JSONObject().put("ok",true).put("call_id",identity.callId)
                            .put("answer",result.answer.json()).toString())
                    }
                    is QuestionRunResult.Stopped -> {stopRun(lifetime);return@synchronized}
                    is QuestionRunResult.Rejected -> ExecutionReceipt.Unknown("question_rejected")
                    is QuestionRunResult.Unconfirmed -> ExecutionReceipt.Unknown("question_unconfirmed")
                }
                lifetime.waiting=false
                enqueueSlice(lifetime) {lifetime.runner.resumeSlice(offer,receipt)}
            }})
        if(!accepted) stopRun(lifetime)
        notifyChanged()
    }
    private fun refreshBalancesAfterStreaming(lifetime: RunResources) {
        val refresh = synchronized(this) {
            if (closed || !installed(lifetime) || lifetime.balanceRefreshRequested) false
            else { lifetime.balanceRefreshRequested = true; true }
        }
        if (refresh) providerBalances.requestRefresh()
    }
    private fun stopRun(lifetime:RunResources) {
        synchronized(this) {
            if (!installed(lifetime)) return
            fenceRun(lifetime)
        }
        refreshBalancesAfterStreaming(lifetime)
        handler.post {
            lifetime.auxiliary?.cancel()
            lifetime.runner.stop()
            lifetime.tools.revokeChildren()
            lifetime.tools.close()
            synchronized(this) {cleanupRun(lifetime)}
        }
    }
    // Only a presentation warning. Do not write cleanup state into the model message or ledger.
    @Synchronized internal fun completedCleanupWarning(id: ConversationId?): Message? {
        val run = mainRuns[id] ?: return null
        if (run.deviceCleanup.result !is RunCatalogCloseResult.Unknown) return null
        return run.result?.takeIf { it.status == RunStatus.COMPLETED && runFor(it) === run }
    }
    private fun cleanupRun(lifetime:RunResources) {
        pruneBackgroundRuns()
        if(!ownsCleanup(lifetime)) return
        fenceRun(lifetime)
        if(!lifetime.cleanupConfirmed && !lifetime.cleaning) {
            val question=lifetime.question
            if(question==null) lifetime.cleanupConfirmed=true
            else {
                lifetime.cleaning=true;lifetime.cleanupFailed=false
                question.stop { confirmed ->
                    if(confirmed) lifetime.writer.execute {
                        val history=runCatching {checkNotNull(questionStore).records()}
                        handler.post {synchronized(this) {
                            if(installed(lifetime)) {
                                lifetime.cleaning=false
                                history.fold(onSuccess={rememberQuestions(it);lifetime.cleanupConfirmed=true},
                                    onFailure={lifetime.cleanupFailed=true;problem="提问清理状态读取失败；请重试停止"})
                                if(lifetime.cleanupConfirmed) cleanupRun(lifetime) else notifyChanged()
                            }
                        }}
                    } else synchronized(this) {
                        lifetime.cleaning=false;lifetime.cleanupFailed=true
                        problem="提问停止尚未持久确认";notifyChanged()
                    }
                }
            }
        }
        if(!lifetime.cleanupConfirmed || lifetime.busy) return
        if(lifetime.waiting) {
            lifetime.waiting=false
            enqueueSlice(lifetime,allowStopped=true) {lifetime.runner.drainStoppedSlice()}
            return
        }
        if(lifetime.result==null) return
        if(!lifetime.devicesClosing) {
            lifetime.devicesClosing=true
            lifetime.memory.mark(DmrReason.DEVICES)
            // Only a committed ordinary turn can hand off. Suspensions, failed commits and
            // exclusive device sessions still require their own acknowledgement protocol.
            val terminal = checkNotNull(lifetime.result)
            if (lifetime.ordinaryWorkspace != null && lifetime.terminalCommitted &&
                terminal.status != RunStatus.RUNNING && runFor(terminal) === lifetime) {
                check(drainingRuns.putIfAbsent(lifetime.initial.runId, lifetime) == null)
                mainRuns.remove(lifetime.initial.conversationId)
                conversationMarkersChanged()
                notifyChanged()
            }
            // Closing tools can reach a model/device transport. Fence under the monitor,
            // but invoke close and wait for its drain callback outside the monitor.
            val closeDevices = Runnable {
                lifetime.tools.closeWithResult { result ->
                    handler.post {synchronized(this) {
                        if(ownsCleanup(lifetime)) {
                            lifetime.deviceCleanup.observe(result)
                            if (!lifetime.deviceCleanup.drained) lifetime.memory.mark(DmrReason.UNCONFIRMED)
                            if(lifetime.deviceCleanup.drained) cleanupRun(lifetime)
                            // Catalog records the failure. Do not publish an old error into a new turn.
                            else if (installed(lifetime)) {
                                reportCleanupProblem(lifetime.tools, "运行清理结果未确认")
                                // The completed, committed reply must agree with the drawer's saved row.
                                // Keep the run fenced and installed: Unknown is NOT a release receipt.
                                if (!closed) lifetime.presented = completedCleanupWarning(lifetime.initial.conversationId)
                                    ?: lifetime.presented.copy(status = RunStatus.INTERRUPTED, error = problem)
                                notifyChanged()
                            }
                        }
                    }}
                }
            }
            handler.post {
                lifetime.auxiliary?.close()
                val summary = lifetime.summaryPreparation
                if (summary == null) closeDevices.run()
                else lifetime.writer.execute {
                    // Terminal only. Waiting for the SQLite lease must not hold up input/rendering.
                    // The run-scoped owner keeps the store alive until actual drain.
                    closeSummaryPreparationSafely(summary)
                    handler.post(closeDevices)
                }
            }
        }
        if(!lifetime.deviceCleanup.drained) return
        if (!lifetime.screenImagesCleaned) {
            if (!lifetime.screenImagesCleaning) {
                lifetime.screenImagesCleaning = true
                lifetime.memory.mark(DmrReason.IMAGES)
                lifetime.screenImagesCleanupFailed = false
                screenshotExecutor.execute {
                    val cleaned = runCatching { screenToolImages.finishRun(
                        lifetime.initial.conversationId.value, lifetime.initial.runId.value) }
                    handler.post { synchronized(this) {
                        if (!ownsCleanup(lifetime)) return@synchronized
                        lifetime.screenImagesCleaning = false
                        cleaned.fold(onSuccess = {
                            lifetime.screenImagesCleaned = true
                            if (it > 0) { toolScreenshotPreviews.clear(); screenScreenshotRevision++ }
                            if (installed(lifetime) && problem == "操作临时截图清理失败；请重试停止") problem = null
                            cleanupRun(lifetime)
                        }, onFailure = {
                            lifetime.screenImagesCleanupFailed = true
                            lifetime.memory.mark(DmrReason.UNCONFIRMED)
                            android.util.Log.e("DaiyuMedia", "temporary_screen_capture_cleanup_failed", it)
                            if (draining(lifetime)) return@synchronized
                            problem = "操作临时截图清理失败；请重试停止"
                            if (!closed) lifetime.presented = lifetime.presented.copy(status = RunStatus.INTERRUPTED, error = problem)
                            notifyChanged()
                        })
                    } }
                }
            }
            return
        }
        lifetime.writer.shutdown();lifetime.waiter.shutdown()
        videoSessions.remove(lifetime.initial.runId)?.revoke()
        val detached = draining(lifetime)
        if (detached) drainingRuns.remove(lifetime.initial.runId)
        else {
            check(installed(lifetime))
            mainRuns.remove(lifetime.initial.conversationId)
            conversationMarkersChanged()
        }
        runtimeStore?.releaseRunBindings(lifetime.initial)
        lifetime.memory.close()
        pruneExecutionLeases()
        if (lifetime.modelBinding?.let(::unavailable) == true) modelDeletionRevision++
        scheduleDeletedModelCleanup()
        if (detached) {
            if (closed) closeStorageWhenIdle() else notifyChanged()
            return
        }
        clearCleanupProblem(lifetime.tools)
        guiEntry?.takeIf { it.catalog === lifetime.tools && !it.persistenceUnknown && it.session?.releaseConfirmed == true }
            ?.let { it.taskSurface.end(); guiEntry = null }
        generationEntry?.takeIf { it.runner === lifetime.runner }?.let {
            // Slice completion + receipt persistence + catalog physical drain, not HTTP cancel.
            it.runnerDone.countDown()
            scheduleGenerationCleanup(it)
        }
        val result=checkNotNull(lifetime.result)
        if(!closed) {
            if(lifetime.recoveryRequired) {
                val id = result.conversationId
                failedPresentation[id] = result; problem = result.error
                if (lifetime.outOfMemory && !ConversationDatabase.isTemporaryVoice(id.value)) {
                    val stop = lifetime.runner.stoppedMemoryFailure()
                    if (stop != null && stop.initial === lifetime.initial) {
                        val recovery = MemoryRecovery(stop, result, problemRevision)
                        memoryRecoveries[id] = recovery
                        // The storage queue also serializes shutdown. Never decode a checkpoint on main.
                        executor.execute { finishMemoryRecovery(recovery) }
                    } else {
                        problem = "内存不足，无法核对上次回复。请等其他任务结束后重启代鱼恢复历史。"
                        failedPresentation[id] = result.copy(error = problem)
                    }
                }
            }
            else if (mainRuns.isEmpty() && problem?.startsWith("提问")==true) problem=null
            notifyChanged()
        }
        if(closed) closeStorageWhenIdle()
    }
    // Called under the same lock as send admission, not inferred from a global problem string.
    private fun recoveryNotice(id: ConversationId?): String? = when {
        mainRuns[id]?.recoveryRequired == true -> "上次回复中断，正在清理任务。请稍后再发送。"
        memoryRecoveries[id]?.pending == true -> "正在核对上次回复，本次未发送。请稍后重试。"
        id in memoryRecoveries -> "上次回复中断，请等相关任务结束后再发送。"
        id in failedPresentation -> "上次回复未完整保存，请等其他任务结束后重启代鱼恢复历史。"
        else -> null
    }

    // One local-only attempt after drain. A failed attempt stays fenced until an explicit new
    // text submission retries the same proof. No old request, continuation or tool is replayed.
    private fun finishMemoryRecovery(recovery: MemoryRecovery): Boolean {
        val id = recovery.stop.initial.conversationId
        fun current() = !closed && memoryRecoveries[id] === recovery &&
            failedPresentation[id] === recovery.shown && id !in mainRuns
        val canSeal = synchronized(this) {
            if (!current()) return false
            recovery.pending = true
            !hasLiveChildTasks(id)
        }
        val success = canSeal && try {
            checkNotNull(runtimeStore).finishMemoryStop(recovery.stop)
            true
        } catch (_: OutOfMemoryError) { false }
          catch (_: Exception) { false }
        synchronized(this) {
            if (!current()) return false
            if (success) {
                // A draw acknowledgement for uncommitted text may never arrive after rollback.
                replyAdmission.supersede(id)
                memoryRecoveries.remove(id)
                failedPresentation.remove(id)
                if (problemRevision == recovery.noticeRevision) problem = null
            } else {
                recovery.pending = false
                val detail = "上次回复中断，暂时无法核对历史。请等其他任务结束后再发送；若仍失败，请重启代鱼。"
                recovery.shown = recovery.shown.copy(error = detail)
                failedPresentation[id] = recovery.shown
                if (problemRevision == recovery.noticeRevision) {
                    problem = detail
                    recovery.noticeRevision = problemRevision
                }
            }
            notifyChanged()
            return success
        }
    }
    @Synchronized internal fun canRetryQuestionCleanup(message:Message):Boolean = runFor(message)?.let {
        it.initial.conversationId == message.conversationId && retryableCleanup(it)
    } == true
    private fun retryableCleanup(it: RunResources) = (it.cleanupFailed && !it.cleaning) ||
        (it.screenImagesCleanupFailed && !it.screenImagesCleaning)

    // One monitor entry for the normal publication, not one per historical reply.
    // This is just a negative display fast path. A hit still needs runFor(message).
    @Synchronized internal fun hasQuestionCleanupRetry(): Boolean = mainRuns.values.any(::retryableCleanup)
    private fun closeStorageWhenIdle() {
        browserChildren.removeAll { it.drained }
        if (browserChildren.isNotEmpty()) return // Child workers/UNKNOWN still own the DB and ledger.
        pruneBackgroundRuns()
        if(providerConfigurationWrite != null || conversationConfigurations.occupied || drainingRuns.isNotEmpty() || mainRuns.isNotEmpty() || preparing || generationEntry!=null || guiEntry!=null || generationReaders!=0 ||
            supplementReaders!=0 || catalogDeletionReaders!=0 || unacceptedTools.isNotEmpty() || messageActionReaders!=0 || imageReaders!=0 || videoReaders!=0 || childCommandReaders!=0 || titleReaders!=0 || timelineWriters!=0 || contextManagementReaders!=0 || closingStorage) return
        if(!childrenClosed) {
            if(!childrenClosing) {
                childrenClosing=true
                // Resolve after the initialization task: close may race with runtime recovery.
                // This also keeps provider cancellation outside the Controller monitor.
                executor.execute {
                    val supervisor=childSupervisor
                    val drained={ handler.post {synchronized(this) {
                        childrenClosed=true
                        closeStorageWhenIdle()
                    }}; Unit }
                    if(supervisor==null) drained() else supervisor.closeWhenIdle(drained)
                }
            }
            return
        }
        // Even close acknowledgement must not replace the per-binding release boundary.
        if(backgroundRuns.isNotEmpty()) return
        closingStorage=true
        executor.execute {
            try {
                closeGenerationOutputReaders(); generationCleanup.close()
                try {
                    while (true) {
                        val temporary = database.temporaryVoiceConversations()
                        if (temporary.isEmpty()) break
                        temporary.forEach { reasoningPreference.forget(it.value); database.delete(it) }
                    }
                    app.daiyu.android.voice.control.VoiceCallTempFiles.recover(application.cacheDir)
                } catch (_: Exception) { problem = "临时语音清理未完成" }
                questionStore?.close(); database.close(); runtimeStore?.close(); runtimeStore=null
            }
            finally {supplementWorker.shutdown();conversationConfigurationExecutor.shutdown();modelDeletionWorker.shutdown();timelineExecutor.shutdown();contextVisitExecutor.shutdown();contextManagementExecutor.shutdown();titleExecutor.shutdown();screenshotExecutor.shutdown();messageBranchExecutor.shutdown();runExecutor.shutdown();executor.shutdown();closeDone.countDown()}
        }
    }
    private val staticGenerationAssets by lazy { app.daiyu.android.media.StaticGenerationAssets(
        java.io.File(application.filesDir, "static-generation-assets")) }
    private val staticGenerationBranch by lazy { app.daiyu.android.backup.StaticGenerationBranch(
        staticGenerationAssets,
        account = { checkNotNull(GenerationSettingsStore(application).readAccountScope()) },
        liveOriginal = ::readGenerationBackup,
        historicalOriginal = { neutralBackup.historicalGenerationOriginal(it) },
        lookup = { neutralBackup.findStaticGeneration(it) },
        cancelled = { synchronized(this) { closed } }) }
    private fun readBranchGenerationOriginal(reference: app.daiyu.android.storage.GenerationOutputReference): ByteArray {
        val scope = checkNotNull(GenerationSettingsStore(application).readAccountScope())
        check(scope == reference.accountScope)
        val binding = GenerationAttemptBinding(reference.conversationId, reference.assistantMessageId,
            reference.runId, reference.toolCallId, reference.toolName)
        val retained = retainGenerationResources(scope)
        return retained.openOutputs(GenerationAssetOwner(scope, binding)).use { it.readBackup(reference) }
    }
    private val branchGenerationAssets by lazy { app.daiyu.android.backup.StaticGenerationBranch(
        staticGenerationAssets,
        account = { checkNotNull(GenerationSettingsStore(application).readAccountScope()) },
        liveOriginal = ::readBranchGenerationOriginal,
        historicalOriginal = { neutralBackup.historicalGenerationOriginal(it) },
        lookup = { neutralBackup.findStaticGeneration(it) },
        cancelled = { synchronized(this) { closed } }) }
    private val runningBranchStore by lazy { MessageActionStore(database, contextService, messageImageAssets,
        videoAttachments.store, branchGenerationAssets,
        cancelled = { synchronized(this) { closed } }, draftImages = imageAttachments.store) }
    private val messageActionStore by lazy { MessageActionStore(database, contextService, messageImageAssets,
        videoAttachments.store, staticGenerationBranch,
        cancelled = { synchronized(this) { closed } }, draftImages = imageAttachments.store) }

    /** Capture on the same serialized worker as persistence. Main must bind this snapshot to the
     * rendered conversation/editor owner, never acquire a fresh target from a stale callback. */
    internal fun loadMessageActionSnapshot(owner: ConversationId,
        obsolete: () -> Boolean = { false },
        accept: (MessageActionSnapshot) -> Boolean = { true },
        complete: (MessageActionSnapshot?) -> Unit): Boolean {
        synchronized(this) {
            if (!messageMutationsAvailable(owner)) return false
            messageActionReaders++
        }
        try { executor.execute {
            // Content verification hashes every rendered row; keep it on this worker, not main.
            val snapshot = try {
                // An obsolete presentation request must not serialize a new visit
                // behind a full conversation scan. No write/runner is cancelled.
                if (obsolete()) throw java.util.concurrent.CancellationException()
                val value = messageActionStore.snapshot(owner, obsolete = obsolete)
                if (obsolete()) throw java.util.concurrent.CancellationException()
                value.takeIf(accept).also {
                    if (it == null) android.util.Log.w("DaiyuMessageAction", "rendered history mismatch")
                }
            } catch (failure: Exception) {
                if (failure !is java.util.concurrent.CancellationException)
                    android.util.Log.w("DaiyuMessageAction", "snapshot read failed: ${failure.javaClass.simpleName}")
                null
            }
            handler.post {
                val deliver = synchronized(this) {
                    messageActionReaders--
                    if (closed) { closeStorageWhenIdle(); false } else true
                }
                if (deliver) { complete(snapshot); dispatchChanged() }
            }
        } } catch (_: java.util.concurrent.RejectedExecutionException) {
            synchronized(this) { messageActionReaders--; if (closed) closeStorageWhenIdle() }; return false
        }
        return true
    }

    internal fun loadMessageBranchSnapshot(owner: ConversationId,
        complete: (MessageActionSnapshot?) -> Unit): Boolean {
        synchronized(this) {
            if (!messageBranchAvailable()) return false
            messageActionReaders++
        }
        try { messageBranchExecutor.execute {
            val snapshot = runCatching { runningBranchStore.snapshot(owner, branchOnly = true) }.getOrNull()
            handler.post {
                val deliver = synchronized(this) {
                    messageActionReaders--
                    if (closed) { closeStorageWhenIdle(); false } else true
                }
                if (deliver) complete(snapshot)
            }
        } } catch (_: java.util.concurrent.RejectedExecutionException) {
            synchronized(this) { messageActionReaders--; if (closed) closeStorageWhenIdle() }
            return false
        }
        return true
    }

    private fun logSendModelPreparationFailure(stage: String, failure: Exception) {
        val reason = when (failure) {
            is ImageAttachmentException -> failure.failure.name
            is app.daiyu.android.media.video.VideoAttachmentException -> failure.failure.name
            is app.daiyu.android.domain.ModelRequestException -> failure.failure.name
            else -> failure.javaClass.simpleName
        }
        // Exception messages can contain provider details, user content or asset paths.
        android.util.Log.e("DaiyuSendPreparation", "stage=$stage reason=$reason type=${failure.javaClass.name} frames=" +
            failure.stackTrace.take(12).joinToString(" <- ") { "${it.className}.${it.methodName}:${it.lineNumber}" })
    }

    private fun logRevisionPreparationFailure(stage: String, failure: Exception) {
        android.util.Log.e("DaiyuRevisionPreparation", "stage=$stage type=${failure.javaClass.name} frames=" +
            failure.stackTrace.take(12).joinToString(" <- ") { "${it.className}.${it.methodName}:${it.lineNumber}" })
    }

    private fun logBranchActionFailure(outcome: String, stablePrefix: Boolean, failure: Exception) {
        val source = failure.cause ?: failure
        // Keep the reject site without exposing exception messages, history, or asset paths.
        android.util.Log.w("DaiyuBranchAction", "outcome=$outcome stable_prefix=$stablePrefix " +
            "type=${source.javaClass.name} frames=" + source.stackTrace.take(12).joinToString(" <- ") {
                "${it.className}.${it.methodName}:${it.lineNumber}"
            })
    }

    internal data class RegenerationPreview(val target: MessageActionTarget, val assistantId: String? = null,
        val replyIdentity: AssistantReplyIdentity? = null,
        val editedText: String? = null, val userId: String? = null, val pausing: Boolean = false,
        val cutWithoutReply: Boolean = false, val key: String = UUID.randomUUID().toString())
    private val regenerationPreviews = mutableMapOf<ConversationId, RegenerationPreview>()
    @Synchronized internal fun regenerationPreview(owner: ConversationId?): RegenerationPreview? =
        owner?.let { regenerationPreviews[it] }
    @Synchronized internal fun acknowledgeRegenerationPreview(preview: RegenerationPreview) {
        val owner = preview.target.conversationId
        if (regenerationPreviews[owner] === preview) regenerationPreviews.remove(owner)
    }

    internal fun pauseRegeneration(preview: RegenerationPreview): Boolean {
        val admitted = synchronized(this) {
            val conversation = preview.target.conversationId
            val current = regenerationPreviews[conversation]?.takeIf { it.key == preview.key && !it.pausing } ?: return false
            if (closed) return false
            val token = preparation?.takeIf { it.revisionKey == preview.key }
            val owner = activeFor(current.target.conversationId)?.takeIf { it.id.value == current.assistantId }
            if (current.cutWithoutReply || owner == null && token == null) return false
            token?.pauseAfterCommit = true
            regenerationPreviews[conversation] = current.copy(pausing = true)
            owner
        }
        admitted?.let(::pause)
        regenerationTrace(RuntimeDiagnostics.Code.REGEN_PAUSE_REQUESTED)
        notifyChanged()
        return true
    }

    /** Explicit gestures only. No old tool or model attempt is ever resumed by this API.
     * Deletion seals the exact generation RUN before waiting on its publication barrier.
     * Read fences are closed on the worker; unrelated runs retain their publication rights. */
    internal fun messageAction(action: MessageAction, target: MessageActionTarget,
        replacementText: String? = null, editImages: List<app.daiyu.android.media.ImageAttachment> = emptyList(),
        retainedImages: List<app.daiyu.android.domain.MessageImageReference>? = null,
        retainedVideos: List<app.daiyu.android.media.video.MessageVideoReference>? = null,
        complete: (MessageActionResult) -> Unit): Boolean {
        val retainedImageSelection = retainedImages?.toList()
        val retainedVideoSelection = retainedVideos?.toList()
        val revisionEditor = if (action == MessageAction.REGENERATE || action == MessageAction.SAVE_EDIT)
            videoUi?.editor()?.takeIf { it.visible && it.conversation == target.conversationId.value } else null
        val stableBranch = action == MessageAction.BRANCH && target.branchPrefixSize != null
        var revisionPreparation: Preparation? = null
        synchronized(this) {
            if (stableBranch) { if (!messageBranchAvailable()) return false }
            else if (!messageMutationsAvailable(target.conversationId)) return false
            if ((action == MessageAction.RETRY_STEP) != (target.toolCallId != null)) return false
            if (action == MessageAction.REGENERATE || action == MessageAction.SAVE_EDIT) {
                val preview = RegenerationPreview(target,
                    editedText = replacementText.takeIf { action == MessageAction.SAVE_EDIT })
                revisionPreparation = reservePreparation(target.conversationId).also {
                    it.revisionKey = preview.key
                    it.chatSendAttempt = true
                    it.videoEditor = revisionEditor
                    it.parallelText = true
                }
                regenerationPreviews[target.conversationId] = preview
            }
            if (stableBranch) messageActionReaders++
            dataBusy = true
        }
        notifyChanged()
        val actionExecutor = if (stableBranch) messageBranchExecutor else executor
        try { actionExecutor.execute {
            var changed = false
            var acceptedAssistantId: String? = null
            var acceptedReplyIdentity: AssistantReplyIdentity? = null
            var branchReasoning: app.daiyu.android.delegation.ReasoningEffort? = null
            var branchChildren: String? = null
            fun retainBranchConfiguration(id: ConversationId): Boolean {
                if (!database.readableDatabase.rawQuery("SELECT 1 FROM conversations WHERE id=?", arrayOf(id.value)).use { it.moveToFirst() }) return false
                val reasoningSaved = try {
                    reasoningPreference.retainAccepted(id.value, checkNotNull(branchReasoning)); true
                } catch (_: Exception) { false }
                val childrenSaved = try {
                    childPreferences.importOwner(SubAgentConfigKey.Conversation(id.value), checkNotNull(branchChildren))
                } catch (_: Exception) { false }
                return reasoningSaved && childrenSaved
            }
            fun branchUnknown(locator: app.daiyu.android.context.BranchLocator, configurationConfirmed: Boolean) =
                MessageActionResult.Unknown("分支、原件或配置保存结果未确认" +
                    if (configurationConfirmed) "" else "；思考或子代理配置保存未确认",
                    locator.copy(staticIdentities = locator.staticIdentities.toList())).also { receipt ->
                    synchronized(this) { pendingBranchOutcomes.add(receipt) }
                }
            val result = try {
                if (action == MessageAction.BRANCH) {
                    branchReasoning = reasoningPreference.snapshot(target.conversationId.value)
                    branchChildren = childPreferences.exportForBranch(SubAgentConfigKey.Conversation(target.conversationId.value))
                }
                when (action) {
                    MessageAction.EDIT_USER -> messageActionStore.originalUserEdit(target).let {
                        MessageActionResult.EditDraft(it.text, target, it.videos)
                    }
                    MessageAction.BRANCH -> {
                        val copy = (if (stableBranch) runningBranchStore else messageActionStore).branch(target); changed = true
                        if (retainBranchConfiguration(copy.id)) MessageActionResult.Branch(copy)
                        else branchUnknown(app.daiyu.android.context.BranchLocator(copy.id, emptyList()), false)
                    }
                    MessageAction.DELETE_TURN -> {
                        // Validate before even an in-memory revocation; deleteTurn repeats CAS
                        // inside its final mutation transaction after the physical barrier.
                        messageDelete(DeleteStep.VALIDATING)
                        messageActionStore.validate(target)
                        messageDelete(DeleteStep.VALIDATED)
                        val revocation = synchronized(this) {
                            generationRunPublicationSeals.add(target.conversationId.value to target.runId.value)
                            generationResources?.sealRunPublicationAdmission(target.conversationId.value, target.runId.value)
                        }
                        revocation?.revokeOnWorker()
                        closeGenerationOutputReaders(setOf(target.conversationId.value))
                        messageDelete(DeleteStep.WRITE_STARTED)
                        messageActionStore.deleteTurn(target); changed = true
                        MessageActionResult.Deleted
                    }
                    MessageAction.RETRY_STEP -> messageActionStore.rejectRetry(target)
                    MessageAction.REGENERATE, MessageAction.SAVE_EDIT -> {
                        if (action == MessageAction.REGENERATE) regenerationTrace(RuntimeDiagnostics.Code.REGEN_WORKER_STARTED)
                        val token = checkNotNull(revisionPreparation)
                        val owner = database.conversations().single { it.id == target.conversationId }
                        val revision = messageActionStore.prepareRegeneration(target,
                            if (action == MessageAction.SAVE_EDIT) requireNotNull(replacementText) else null,
                            if (action == MessageAction.SAVE_EDIT) editImages else emptyList(),
                            if (action == MessageAction.SAVE_EDIT) retainedImageSelection else null,
                            if (action == MessageAction.SAVE_EDIT) retainedVideoSelection else null)
                        if (action == MessageAction.REGENERATE && !preparationCancelled(token)) {
                            regenerationTrace(RuntimeDiagnostics.Code.REGEN_CUT_STARTED)
                            // Cut before model/media preflight. A later failed send cannot restore this tail.
                            val runs = revision.regenerationDiscardedRuns()
                            val revocations = synchronized(this) {
                                runs.mapNotNull { run ->
                                    generationRunPublicationSeals.add(target.conversationId.value to run)
                                    generationResources?.sealRunPublicationAdmission(target.conversationId.value, run)
                                }
                            }
                            revocations.forEach { it.revokeOnWorker() }
                            closeGenerationOutputReaders(setOf(target.conversationId.value))
                            messageActionStore.commitRegenerationCut(revision)
                            replyAdmission.supersede(target.conversationId)
                            changed = true
                            regenerationTrace(RuntimeDiagnostics.Code.REGEN_CUT_COMMITTED)
                        }
                        val text = revision.user.blocks.filterIsInstance<MessageBlock.Text>().joinToString("\n") { it.text }
                        if (action == MessageAction.REGENERATE) regenerationTrace(RuntimeDiagnostics.Code.REGEN_SEND_STARTED)
                        val saved = try { sendPrepared(token, owner, text, withChildren = conversationChildrenEnabled(owner), actionRevision = revision) }
                            catch (failure: Exception) {
                                if (action == MessageAction.REGENERATE) regenerationTrace(RuntimeDiagnostics.Code.REGEN_SEND_FAILED)
                                logRevisionPreparationFailure("send", failure); null
                            }
                        val outcome = when {
                            saved != null -> RegenerationSendOutcome.ACCEPTED
                            token.persistenceUnconfirmed -> RegenerationSendOutcome.UNKNOWN
                            else -> RegenerationSendOutcome.NOT_SENT
                        }
                        if (action == MessageAction.REGENERATE) regenerationTrace(when (outcome) {
                            RegenerationSendOutcome.ACCEPTED -> RuntimeDiagnostics.Code.REGEN_SEND_ACCEPTED
                            RegenerationSendOutcome.NOT_SENT -> RuntimeDiagnostics.Code.REGEN_NOT_SENT
                            RegenerationSendOutcome.UNKNOWN -> RuntimeDiagnostics.Code.REGEN_SEND_UNKNOWN
                        })
                        acceptedAssistantId = token.admittedVoiceOwner?.id?.value
                        acceptedReplyIdentity = token.replyIdentity
                        val tailCut = changed
                        changed = changed || outcome != RegenerationSendOutcome.NOT_SENT
                        MessageActionResult.Regenerated(saved ?: owner, outcome, tailCut = tailCut)
                    }
                }
            } catch (failure: app.daiyu.android.context.BranchRolledBack) {
                logBranchActionFailure("confirmed_rollback", stableBranch, failure)
                val reason = (failure.cause as? app.daiyu.android.media.video.VideoAttachmentException)?.failure
                MessageActionResult.Rejected(when (reason) {
                    app.daiyu.android.media.video.VideoAttachmentFailure.STORAGE -> "无法保存分支视频原件，请检查存储空间。原会话未改动。"
                    app.daiyu.android.media.video.VideoAttachmentFailure.MISSING,
                    app.daiyu.android.media.video.VideoAttachmentFailure.CORRUPT -> "历史视频原件缺失或损坏，无法创建分支。"
                    else -> "分支尚未创建"
                })
            } catch (failure: app.daiyu.android.context.BranchOutcomeUnknown) {
                logBranchActionFailure("publication_unknown", stableBranch, failure)
                changed = true
                val configurationConfirmed = try { retainBranchConfiguration(failure.locator.conversationId) }
                    catch (_: Exception) { false }
                branchUnknown(failure.locator, configurationConfirmed)
            } catch (failure: IllegalArgumentException) {
                if (action == MessageAction.REGENERATE) regenerationTrace(RuntimeDiagnostics.Code.REGEN_WORKER_REJECTED)
                if (action == MessageAction.BRANCH) logBranchActionFailure("rejected", stableBranch, failure)
                val reason = failure.message ?: "消息身份或历史版本不匹配"
                revisionPreparation?.localSendError = reason
                MessageActionResult.Rejected(reason)
            } catch (failure: Exception) {
                if (action == MessageAction.REGENERATE) regenerationTrace(RuntimeDiagnostics.Code.REGEN_WORKER_UNKNOWN)
                if (action == MessageAction.BRANCH) logBranchActionFailure("action_unknown", stableBranch, failure)
                // endTransaction can throw after commit.
                changed = true
                val reason = "消息操作结果未确认，请刷新历史"
                revisionPreparation?.localSendError = reason
                MessageActionResult.Unknown(reason)
            } finally { revisionPreparation?.let(::finishPreparation) }
            if (action == MessageAction.DELETE_TURN) messageDelete(when (result) {
                MessageActionResult.Deleted -> DeleteStep.COMMITTED
                is MessageActionResult.Rejected -> DeleteStep.REJECTED
                else -> DeleteStep.UNKNOWN
            })
            handler.post {
                val deliver = synchronized(this) {
                    val conversation = target.conversationId
                    val preview = regenerationPreviews[conversation]
                    if (preview != null && preview.key == revisionPreparation?.revisionKey) {
                        if (result is MessageActionResult.Regenerated && result.outcome == RegenerationSendOutcome.ACCEPTED && acceptedAssistantId != null)
                            regenerationPreviews[conversation] = preview.copy(assistantId = acceptedAssistantId,
                                replyIdentity = acceptedReplyIdentity, userId = revisionPreparation?.admittedUserId)
                        else if (result is MessageActionResult.Regenerated && result.tailCut)
                            regenerationPreviews[conversation] = preview.copy(cutWithoutReply = true)
                        else regenerationPreviews.remove(conversation)
                    }
                    if (changed) {
                        dataRevision++
                        conversationMarkersChanged()
                    }
                    dataBusy = false
                    if (stableBranch) messageActionReaders--
                    if (closed) { closeStorageWhenIdle(); false } else true
                }
                if (deliver) { complete(result); dispatchChanged() }
            }
        } } catch (_: java.util.concurrent.RejectedExecutionException) {
            revisionPreparation?.let(::finishPreparation)
            synchronized(this) {
                val conversation = target.conversationId
                val preview = regenerationPreviews[conversation]
                if (preview != null && preview.key == revisionPreparation?.revisionKey) regenerationPreviews.remove(conversation)
                dataBusy = false
                if (stableBranch) { messageActionReaders--; if (closed) closeStorageWhenIdle() }
            }; return false
        }
        return true
    }

    internal fun skillManagement():SkillManagement = SkillManagement.create {SkillToolRegistry(application)}
    private val neutralBackup by lazy {
        val videoAssets = app.daiyu.android.backup.MessageVideoBackupAssets(videoAttachments.store)
        NeutralBackupService(application, database,
            app.daiyu.android.backup.MessageImageBackupAssets(messageImageAssets),
            app.daiyu.android.backup.BackupVideoIntegration(videoAssets,
                exportText = { db, scope -> database.exportBackupForVideoAssets(db, scope, videoAssets) }),
            generationAssets = app.daiyu.android.backup.BackupGenerationAssets(::readGenerationBackup))
            .withStaticAssets(staticGenerationAssets)
            .withDeliveryFiles(app.daiyu.android.backup.BackupDeliveryFiles(application)
                .withExportWorkspace(database) { id -> conversationWorkspaces.freezeExistingForDeliveryBackup(database.workspaceBinding(id)) })
    }
    internal class ConfigurationRestorePreview internal constructor(
        val plan:NonSecretRestorePlan, internal val metadata:String, internal val editor: ProviderEditorSlot
    )
    private var configurationRestorePreview:ConfigurationRestorePreview?=null
    private fun checkConfigurationRestoreAvailable() {
        check(Looper.myLooper()==Looper.getMainLooper())
        check(idleAvailable()) {
            "请等待会话恢复、运行或数据操作结束后再恢复配置"
        }
    }
    /** Only reads imported metadata and the five non-secret current fields. Never loads a credential. */
    @Synchronized internal fun previewImportedConfiguration():ConfigurationRestorePreview {
        checkConfigurationRestoreAvailable()
        configurationRestorePreview=null
        val metadata=neutralBackup.importedConfiguration()
        val editor = providers.activeEditor()
        val plan = providers.withEditor(editor) { it.prepareNonSecretRestore(metadata) }
        return ConfigurationRestorePreview(plan,metadata.toString(),editor).also {
            configurationRestorePreview=it
        }
    }
    @Synchronized internal fun cancelConfigurationRestore(preview:ConfigurationRestorePreview) {
        if(configurationRestorePreview===preview) configurationRestorePreview=null
    }
    /** Single-use manual confirmation. Recheck runtime gates AND both snapshots at the actual commit. */
    @Synchronized internal fun restoreImportedConfiguration(preview:ConfigurationRestorePreview,authorized:Boolean,
        completed:(Boolean)->Unit = {}) {
        invalidateVideoConfiguration()
        val current=configurationRestorePreview
        configurationRestorePreview=null
        checkConfigurationRestoreAvailable()
        require(authorized && current===preview) {"恢复预览已失效；请重新预览并确认"}
        dataTask(failureNotice="配置未恢复",completed=completed,work={
            check(neutralBackup.importedConfiguration().toString()==preview.metadata) {"备份配置已变化；请重新预览"}
            providers.withEditor(preview.editor) { store ->
                check(providers.activeEditor() == preview.editor) { "活动提供商已变化，请重新预览" }
                store.applyNonSecretRestore(preview.plan,authorized=true)
            }
            "配置已恢复"
        })
    }
    internal fun mutateProviders(expectedRevision: Long, owner: ModelSettingsSaveOwner,
        change: (ProviderRepository, Long, () -> Unit) -> ProviderRegistrySnapshot,
        completed: (ProviderRegistrySnapshot?) -> Unit,
    ) {
        check(Looper.myLooper() == Looper.getMainLooper())
        var result: ProviderRegistrySnapshot? = null
        providerConfigurationTask(failureNotice = "提供商操作未确认；请刷新核对", completed = { completed(if (it) result else null) }, work = {
            val before = providers.snapshot()
            result = change(providers, expectedRevision) { owner.commit { Unit } }
            val remaining = checkNotNull(result).providers.map { it.slotId }.toSet()
            val removed = before.providers.map { it.slotId }.toSet() - remaining
            if (removed.isNotEmpty()) {
                retiredProviders.addAll(removed)
                try {
                    childPreferences.runtimeOwners().forEach { key ->
                        childPreferences.snapshot(key).allProfiles().filter { it.providerId in removed }.forEach {
                            deletedCatalogModels.add(it.providerId to it.modelId)
                        }
                    }
                } finally { scheduleDeletedModelCleanup() }
            }
            "提供商列表已更新"
        })
    }
    // Automatic catalog pruning still requires idle runs.
    @Synchronized internal fun providerMaintenanceAvailable(): Boolean = generationDeletionBlockedReason(null) == null

    @Synchronized internal fun providerConfigurationAvailable(): Boolean =
        !closed && ready && !recoveryFailed && !dataBusy && providerConfigurationWrite == null &&
            !conversationConfigurations.occupied && catalogDeletionReaders == 0

    // Provider edits serialize with other configuration writes, not with running conversations.
    // Do not take dataBusy (which also fences live tools), or revoke frozen video/image routes.
    @Synchronized private fun providerConfigurationTask(failureNotice: String,
        completed: (Boolean) -> Unit, work: () -> String?,
    ) {
        check(providerConfigurationAvailable()) { "当前配置不可写" }
        val operation = Any()
        providerConfigurationWrite = operation
        notifyChanged()
        try { executor.execute {
            val result = try {
                synchronized(this) { check(!closed) }
                Result.success(work())
            } catch (failure: Exception) { Result.failure(failure) }
            handler.post {
                val publish = synchronized(this) {
                    check(providerConfigurationWrite === operation)
                    providerConfigurationWrite = null
                    if (result.isSuccess) modelDeletionRevision++
                    if (closed) { closeStorageWhenIdle(); false }
                    else {
                        val notice = result.getOrElse { failureNotice }
                        if (notice != null) dataNotice = notice
                        true
                    }
                }
                if (publish) {
                    dispatchChanged()
                    try { completed(result.isSuccess) } catch (_: Exception) { /* Write already finished. */ }
                }
            }
        } } catch (failure: java.util.concurrent.RejectedExecutionException) {
            providerConfigurationWrite = null
            notifyChanged()
            throw failure
        }
    }

    internal fun registerProvider(expectedRevision: Long, owner: ModelSettingsSaveOwner,
        name: String, value: ModelSettings, protocolChangeAuthorized: Boolean, enabled: Boolean,
        register: (() -> ProviderRegistrySnapshot) -> ProviderRegistrySnapshot,
        afterRegistration: (ProviderRegistrySnapshot, () -> Unit) -> Unit,
        completed: (ProviderRegistrySnapshot?) -> Unit,
    ) {
        check(Looper.myLooper() == Looper.getMainLooper())
        var result: ProviderRegistrySnapshot? = null
        providerConfigurationTask("提供商操作未确认；请刷新核对", { completed(if (it) result else null) }) {
            val admit = { owner.commit { Unit } }
            val created = register {
                providers.registerConfigured(expectedRevision, name, value, protocolChangeAuthorized, enabled, admit)
            }
            afterRegistration(created, admit)
            result = created
            null
        }
    }

    internal val providerBalances get() = providerBalanceHost()
    /** A balance sheet owns only the encrypted balance slot, never the connection or registry. */
    internal fun saveProviderBalance(editor: ProviderEditorSlot, configurationRevision: Long,
        expected: app.daiyu.android.balance.BalanceConfiguration?,
        value: app.daiyu.android.balance.BalanceConfiguration, owner: ModelSettingsSaveOwner,
        completed: (Boolean) -> Unit,
    ) {
        check(Looper.myLooper() == Looper.getMainLooper())
        providerConfigurationTask("余额设置未确认，请重新打开详情核对", completed) {
            check(value.accountId == editor.slotId)
            val runtime = kotlinx.coroutines.runBlocking { providerBalances.get(editor.slotId) }
            providers.withEditor(editor) { store ->
                store.modelCatalog.readConfiguration { revision ->
                    check(revision == configurationRevision)
                    check(runtime.store.configurationForEditing() == expected)
                    owner.commit {
                        if (value != expected) kotlinx.coroutines.runBlocking { runtime.save(value) }
                        check(runtime.store.configurationForEditing() == value)
                    }
                }
            }
            null
        }
    }

    internal fun saveProviderSettings(editor: ProviderEditorSlot, value: ModelSettings, expected: EditingSettings,
        protocolChangeAuthorized: Boolean, requestOptionsReplacementAuthorized: Boolean, owner: ModelSettingsSaveOwner,
        headersReplacementAuthorized: Boolean = false, providerName: String? = null, providerEnabled: Boolean? = null,
        replaceBalanceConfiguration: Boolean = false,
        balanceConfiguration: app.daiyu.android.balance.BalanceConfiguration? = null,
        expectedBalanceConfiguration: app.daiyu.android.balance.BalanceConfiguration? = null,
        completed: (Boolean) -> Unit,
    ) {
        check(Looper.myLooper() == Looper.getMainLooper())
        val failureNotice = "提供商或余额保存未完整确认；请重新打开详情核对"
        val save: () -> String? = {
            val balance = if (replaceBalanceConfiguration) kotlinx.coroutines.runBlocking { providerBalances.get(editor.slotId) } else null
            if (balance != null) check(balance.store.configurationForEditing() == expectedBalanceConfiguration) {
                "余额配置已变化，请重新打开详情"
            }
            balanceConfiguration?.validate()
            providers.save(editor, value, expected, protocolChangeAuthorized, requestOptionsReplacementAuthorized,
                headersReplacementAuthorized = headersReplacementAuthorized, providerName = providerName,
                providerEnabled = providerEnabled, admit = { owner.commit { Unit } })
            if (balance != null) providers.withEditor(providers.editor(editor.slotId)) {
                owner.commit {
                    check(balance.store.configurationForEditing() == expectedBalanceConfiguration) { "余额配置已变化" }
                    if (balanceConfiguration != expectedBalanceConfiguration) kotlinx.coroutines.runBlocking {
                        if (balanceConfiguration != null) balance.save(balanceConfiguration) else balance.clear()
                    }
                }
            }
            try { providers.catalogSnapshot(providers.editor(editor.slotId)); null }
            catch (_: Exception) { "提供商设置已保存；模型目录尚不可用，请重新打开详情" }
        }
        providerConfigurationTask(failureNotice, completed, save)
    }
    private fun switchChatReasoningModel(previousProvider: String?, previousModel: String?,
        nextProvider: String, nextModel: String, owner: String? = preferences.getString("selected", null), changeModel: () -> Unit) {
        if (previousProvider == nextProvider && previousModel == nextModel) { changeModel(); return }
        val voiceOwner = owner?.takeIf(ConversationDatabase::isTemporaryVoice)?.let(::ConversationId)
        val next = if (voiceOwner != null) defaultVoiceReasoning(voiceOwner, ConversationModelBinding(nextProvider, nextModel))
            else reasoningPreference.rememberedModel(nextProvider, nextModel)
        val previous = if (previousProvider != null && previousModel != null) reasoningPreference.snapshot(owner) else null
        changeModel()
        reasoningPreference.set(owner, next)
        if (previousProvider != null && previousModel != null && previous != null) {
            if (voiceOwner != null) reasoningPreference.rememberVoiceModel(previousProvider, previousModel, previous)
            else reasoningPreference.rememberModel(previousProvider, previousModel, previous)
        }
    }

    internal fun selectProviderCatalogModel(editor: ProviderEditorSlot, expected: ModelSettings,
        ticket: app.daiyu.android.model.catalog.CatalogModelSelection<app.daiyu.android.model.catalog.CatalogModelParameters>,
        cancelled: () -> Boolean = { false }, completed: (Boolean) -> Unit,
    ) {
        check(Looper.myLooper() == Looper.getMainLooper())
        invalidateVideoConfiguration()
        dataTask(failureNotice = "模型切换未保存；请重新打开目录", completed = completed, work = {
            val active = providers.activeEditor().slotId == editor.slotId
            val change = {
                providers.withEditor(editor) { store ->
                    store.modelCatalog.readConfiguration {
                        check(!cancelled()) { "模型选择页面已关闭" }
                        store.selectCatalogModel(expected, ticket, cancelled)
                    }
                }
                Unit
            }
            if (active) switchChatReasoningModel(editor.slotId, providers.catalogSnapshot(editor).models.singleOrNull { it.id == expected.model }?.settings?.localIdentity,
                editor.slotId, ticket.record.settings.localIdentity, changeModel = change) else change()
            null
        })
    }
    internal fun selectActiveProviderCatalogModel(expectedActive: ProviderEditorSlot?, expectedSettings: ModelSettings?,
        target: ProviderEditorSlot, targetSettings: ModelSettings?,
        ticket: app.daiyu.android.model.catalog.CatalogModelSelection<app.daiyu.android.model.catalog.CatalogModelParameters>,
        cancelled: () -> Boolean, completed: (Boolean) -> Unit,
        conversation: ConversationId? = preferences.getString("selected", null)?.let(::ConversationId),
    ) {
        check(Looper.myLooper() == Looper.getMainLooper())
        check(!taskConfigurationBusy(conversation)) { "任务占用中" }
        val expectedBinding = database.modelBinding(conversation)
        check(expectedActive == null || expectedBinding?.providerSlotId == expectedActive.slotId) { "会话模型已变化，请重新打开选择器" }
        conversationConfigurationTask(conversation, failureNotice = "会话模型切换未保存；请重新打开目录核对", completed = completed, work = {
            check(database.modelBinding(conversation) == expectedBinding) { "会话模型已变化" }
            if (expectedBinding != null && expectedSettings != null) check(conversationModelEditing(conversation).second.settings == expectedSettings) { "模型配置已变化" }
            switchChatReasoningModel(expectedBinding?.providerSlotId, expectedBinding?.localModelIdentity,
                target.slotId, ticket.record.settings.localIdentity, owner = conversation?.value) {
                providers.selectConversationModel(target, targetSettings, ticket, cancelled) { binding ->
                    check(database.bindModel(conversation, expectedBinding, binding)) { "会话模型已变化" }
                }
            }
        })
    }

    internal fun saveConversationGptSpeed(conversation: ConversationId?, editor: ProviderEditorSlot,
        expected: EditingSettings, value: ModelSettings, owner: ModelSettingsSaveOwner, completed: (Boolean) -> Unit,
    ) {
        check(Looper.myLooper() == Looper.getMainLooper())
        check(!taskConfigurationBusy()) { "任务占用中" }
        val binding = checkNotNull(database.modelBinding(conversation))
        dataTask(failureNotice = "速度切换未保存，请重新尝试", completed = completed, work = {
            check(database.modelBinding(conversation) == binding)
            providers.withConversationModel(binding) { currentEditor, store, record, _ ->
                check(currentEditor == editor && providers.conversationEditing(binding).second == expected) { "模型配置已变化" }
                owner.commit {
                    val ticket = checkNotNull(store.localModelCatalogSnapshot()).let { catalog ->
                        app.daiyu.android.model.catalog.CatalogModelSelection(catalog.providerIdentity, catalog.revision, record)
                    }
                    val replacement = record.copy(settings = record.settings.copy(requestOptions = value.requestOptions))
                    check(store.modelCatalog.replaceSelection(ticket, replacement) { false } == app.daiyu.android.model.catalog.CatalogLocalEditResult.APPLIED)
                }
            }
            null
        })
    }
    internal fun renameProviderCatalogModel(editor: ProviderEditorSlot,
        ticket: app.daiyu.android.model.catalog.CatalogModelSelection<app.daiyu.android.model.catalog.CatalogModelParameters>,
        name: String, cancelled: () -> Boolean, completed: (app.daiyu.android.model.catalog.CatalogLocalEditResult) -> Unit,
    ) = editConfiguredCatalogModel(cancelled, completed) {
        providers.withEditor(editor) { it.renameCatalogModel(ticket, name, cancelled) }
    }
    internal fun updateProviderCatalogModel(editor: ProviderEditorSlot,
        ticket: app.daiyu.android.model.catalog.CatalogModelSelection<app.daiyu.android.model.catalog.CatalogModelParameters>,
        value: app.daiyu.android.model.catalog.CatalogModelEdit, cancelled: () -> Boolean,
        completed: (app.daiyu.android.model.catalog.CatalogLocalEditResult) -> Unit,
    ) = editConfiguredCatalogModel(cancelled, completed) {
        providers.withEditor(editor) { store ->
            store.checkCatalogConfiguration()
            store.modelCatalog.replaceSelection(ticket, value.applyTo(ticket.record), cancelled)
        }
    }
    internal fun addProviderCatalogModel(editor: ProviderEditorSlot, identity: String, revision: Long,
        value: app.daiyu.android.model.catalog.CatalogModelEdit, cancelled: () -> Boolean,
        completed: (app.daiyu.android.model.catalog.CatalogLocalEditResult) -> Unit,
    ) = editConfiguredCatalogModel(cancelled, completed) {
        providers.withEditor(editor) { store ->
            store.checkCatalogConfiguration()
            val snapshot = store.modelCatalog.read(identity)
            if (snapshot == null || snapshot.revision != revision) app.daiyu.android.model.catalog.CatalogLocalEditResult.STALE
            else if (snapshot.models.any { it.id == value.id }) app.daiyu.android.model.catalog.CatalogLocalEditResult.FAILED
            else when (store.modelCatalog.compareAndAppend(identity, revision, listOf(value.newRecord()), cancelled)) {
                app.daiyu.android.model.catalog.CatalogCommitResult.COMMITTED -> app.daiyu.android.model.catalog.CatalogLocalEditResult.APPLIED
                app.daiyu.android.model.catalog.CatalogCommitResult.STALE -> app.daiyu.android.model.catalog.CatalogLocalEditResult.STALE
                app.daiyu.android.model.catalog.CatalogCommitResult.CANCELLED -> app.daiyu.android.model.catalog.CatalogLocalEditResult.CANCELLED
                app.daiyu.android.model.catalog.CatalogCommitResult.FAILED -> app.daiyu.android.model.catalog.CatalogLocalEditResult.FAILED
            }
        }
    }
    internal fun deleteProviderCatalogModel(editor: ProviderEditorSlot,
        ticket: app.daiyu.android.model.catalog.CatalogModelSelection<app.daiyu.android.model.catalog.CatalogModelParameters>,
        cancelled: () -> Boolean, completed: (app.daiyu.android.model.catalog.CatalogLocalEditResult) -> Unit,
    ) = deleteProviderCatalogModels(editor, listOf(ticket), cancelled, completed)
    internal fun deleteProviderCatalogModels(editor: ProviderEditorSlot,
        tickets: List<app.daiyu.android.model.catalog.CatalogModelSelection<app.daiyu.android.model.catalog.CatalogModelParameters>>,
        cancelled: () -> Boolean, completed: (app.daiyu.android.model.catalog.CatalogLocalEditResult) -> Unit,
    ) = deleteCatalogModelBindings(cancelled, completed) {
        providers.withEditor(editor) { it.deleteCatalogModels(tickets, cancelled) {
            deletedCatalogModels.addAll(tickets.map { editor.slotId to it.record.settings.localIdentity })
        } }
    }
    internal fun deleteConfiguredCatalogModels(
        tickets: List<app.daiyu.android.model.catalog.CatalogModelSelection<app.daiyu.android.model.catalog.CatalogModelParameters>>,
        cancelled: () -> Boolean, completed: (app.daiyu.android.model.catalog.CatalogLocalEditResult) -> Unit,
    ) = deleteCatalogModelBindings(cancelled, completed) { settings.deleteCatalogModels(tickets, cancelled) {
        deletedCatalogModels.addAll(tickets.map { ProviderRegistry.PRIMARY to it.record.settings.localIdentity })
    } }

    internal fun saveModelSettings(value:ModelSettings,protocolChangeAuthorized:Boolean,
        requestOptionsReplacementAuthorized:Boolean,completed:(Boolean)->Unit) =
        saveModelSettings(value, protocolChangeAuthorized, requestOptionsReplacementAuthorized, null, null, completed)

    /** Same authorization/persistence protocol as the old entry, plus a worker-side visit and
     * configuration fence. Never let an asynchronously loaded editor overwrite a newer provider.
     */
    internal fun saveModelSettings(value:ModelSettings,protocolChangeAuthorized:Boolean,
        requestOptionsReplacementAuthorized:Boolean,expected:EditingSettings?,owner:ModelSettingsSaveOwner?,
        completed:(Boolean)->Unit) {
        check(Looper.myLooper()==Looper.getMainLooper())
        invalidateVideoConfiguration()
        dataTask(failureNotice="模型设置未保存",completed=completed,work={
            // Check the visit after waiting for the catalog lease, not before. Departure can
            // revoke queued work; an already admitted persistence operation is never retried.
            if (expected == null && owner == null) settings.save(value,protocolChangeAuthorized,requestOptionsReplacementAuthorized)
            else settings.modelCatalog.configurationChange {
                val save = {
                    if (expected != null) check(settings.loadForEditing() == expected) { "模型配置已变化；请重新打开设置" }
                    settings.save(value,protocolChangeAuthorized,requestOptionsReplacementAuthorized)
                }
                if (owner != null) owner.commit(save) else save()
            }
            try {
                settings.modelCatalogSnapshot()
                "模型设置已保存"
            } catch (_: Exception) {
                "模型设置已保存；模型目录初始化失败，请重新打开模型设置"
            }
        })
    }
    internal fun selectConfiguredModel(expected:ModelSettings,model:String,completed:(Boolean)->Unit) {
        check(Looper.myLooper()==Looper.getMainLooper())
        invalidateVideoConfiguration()
        dataTask(failureNotice="模型切换未保存",completed=completed,work={
            settings.selectModel(expected,model)
            null
        })
    }
    internal fun selectConfiguredCatalogModel(
        expected: ModelSettings,
        ticket: app.daiyu.android.model.catalog.CatalogModelSelection<app.daiyu.android.model.catalog.CatalogModelParameters>,
        completed: (Boolean) -> Unit,
    ) {
        check(Looper.myLooper() == Looper.getMainLooper())
        invalidateVideoConfiguration()
        dataTask(failureNotice = "模型切换未保存", completed = completed, work = {
            settings.selectCatalogModel(expected, ticket)
            null
        })
    }
    internal fun renameConfiguredCatalogModel(
        ticket: app.daiyu.android.model.catalog.CatalogModelSelection<app.daiyu.android.model.catalog.CatalogModelParameters>,
        name: String, cancelled: () -> Boolean,
        completed: (app.daiyu.android.model.catalog.CatalogLocalEditResult) -> Unit,
    ) = editConfiguredCatalogModel(cancelled, completed) { settings.renameCatalogModel(ticket, name, cancelled) }

    internal fun deleteConfiguredCatalogModel(
        ticket: app.daiyu.android.model.catalog.CatalogModelSelection<app.daiyu.android.model.catalog.CatalogModelParameters>,
        cancelled: () -> Boolean,
        completed: (app.daiyu.android.model.catalog.CatalogLocalEditResult) -> Unit,
    ) = deleteConfiguredCatalogModels(listOf(ticket), cancelled, completed)

    private fun deleteCatalogModelBindings(
        cancelled: () -> Boolean,
        completed: (app.daiyu.android.model.catalog.CatalogLocalEditResult) -> Unit,
        change: () -> app.daiyu.android.model.catalog.CatalogLocalEditResult,
    ) {
        check(Looper.myLooper() == Looper.getMainLooper())
        val admitted = synchronized(this) {
            if (!ready || closed || dataBusy || providerConfigurationWrite != null) false else { catalogDeletionReaders++; true }
        }
        if (!admitted) { completed(app.daiyu.android.model.catalog.CatalogLocalEditResult.CANCELLED); return }
        modelDeletionWorker.execute {
            val result = runCatching {
                if (cancelled()) app.daiyu.android.model.catalog.CatalogLocalEditResult.CANCELLED else change()
            }.getOrDefault(app.daiyu.android.model.catalog.CatalogLocalEditResult.FAILED)
            if (result == app.daiyu.android.model.catalog.CatalogLocalEditResult.APPLIED) {
                runCatching { reconcileDeletedModelCards() }.onFailure {
                    handler.post { synchronized(this) { problem = "模型已删除，子代理卡清理未保存；下次启动将继续清理" } }
                }
            }
            handler.post { synchronized(this) {
                catalogDeletionReaders--
                if (closed) closeStorageWhenIdle()
                if (result == app.daiyu.android.model.catalog.CatalogLocalEditResult.APPLIED) modelDeletionRevision++
                if (!closed) notifyChanged()
                completed(result)
            } }
        }
    }

    private fun editConfiguredCatalogModel(
        cancelled: () -> Boolean,
        completed: (app.daiyu.android.model.catalog.CatalogLocalEditResult) -> Unit,
        change: () -> app.daiyu.android.model.catalog.CatalogLocalEditResult,
    ) {
        check(Looper.myLooper() == Looper.getMainLooper())
        if (cancelled()) { completed(app.daiyu.android.model.catalog.CatalogLocalEditResult.CANCELLED); return }
        var result = app.daiyu.android.model.catalog.CatalogLocalEditResult.FAILED
        providerConfigurationTask(failureNotice = "本地模型修改未保存", completed = { success ->
            completed(if (success) result else app.daiyu.android.model.catalog.CatalogLocalEditResult.FAILED)
        }, work = {
            result = change()
            when (result) {
                app.daiyu.android.model.catalog.CatalogLocalEditResult.APPLIED -> null
                app.daiyu.android.model.catalog.CatalogLocalEditResult.STALE -> "目录已变化，请重新选择模型"
                app.daiyu.android.model.catalog.CatalogLocalEditResult.CANCELLED -> "本地模型修改已取消"
                app.daiyu.android.model.catalog.CatalogLocalEditResult.FAILED -> throw java.io.IOException("local_catalog_edit_failed")
            }
        })
    }
    internal fun exportUserBackup(uri:Uri,complete:Boolean,resolver:android.content.ContentResolver=application.contentResolver,
        includeLinux: Boolean = false, portable: Boolean = false) {
        require(!includeLinux || complete) { "linux_backup_requires_complete" }
        dataTaskWithProgress(initialStatus = "正在准备导出", work = { report ->
            var cleanupProblem = false
            val owned = mutableListOf<java.io.Closeable>()
            var linuxFile: File? = null
            var failure: Throwable? = null
            val notice: String
            var skipped = 0
            try {
                if (complete) {
                    val state = providers.snapshot()
                    val configuration = state.activeSlotId?.let { slot ->
                        providers.withEditor(ProviderEditorSlot(slot, state.revision)) { it.nonSecretConfiguration() }
                    }.orEmpty()
                    val prepared = neutralBackup.prepareExport(configuration, portable = portable || includeLinux, onStage = { report(it, true) })
                    owned += prepared
                    skipped = prepared.omittedDeliveries
                    if (includeLinux) {
                        val host = ((application as? ChatApplication)?.terminalProvider?.state?.value as?
                            app.daiyu.android.terminal.TerminalApplicationState.Ready)?.application
                            ?: error("linux_backup_environment_not_ready")
                        val part = File.createTempFile("linux-backup-", ".gz", application.cacheDir).also { linuxFile = it }
                        val metadata = host.withSelectedRootfsBackup { installation ->
                            report("正在备份 Linux 环境", true)
                            app.daiyu.android.terminal.LinuxBackupProcess(application).pack(installation.rootfs, installation.executionMode, part) {
                                report("正在备份 Linux 环境：已读取 $it 字节", false)
                            }
                            org.json.JSONObject().put("distribution", installation.distribution)
                                .put("mode", installation.executionMode.wire)
                                .put("abi", app.daiyu.android.terminal.LinuxRuntimePlatform.requireSupported(installation.executionMode))
                                .put("host_uid", android.os.Process.myUid()).put("host_gid", android.system.Os.getgid())
                        }
                        report("正在校验完整备份", true)
                        val archive = app.daiyu.android.backup.FullBackupArchive.prepare(application.cacheDir, prepared.file, part, metadata)
                        owned += archive
                        report("正在写入备份文件", true)
                        resolver.openOutputStream(uri, "wt")?.use { target -> archive.writeTo(target) {
                            report("正在写入备份：已写入 $it 字节", false)
                        } } ?: throw java.io.IOException("无法打开目标")
                    } else {
                        report("正在写入备份文件", true)
                        resolver.openOutputStream(uri, "wt")?.use { target -> prepared.writeTo(target) {
                            report("正在写入备份：已写入 $it 字节", false)
                        } } ?: throw java.io.IOException("无法打开目标")
                    }
                } else {
                    val text = database.exportBackup()
                    report("正在写入文本备份", true)
                    resolver.openOutputStream(uri, "wt")?.use { target ->
                        target.writer(Charsets.UTF_8).apply { write(text); flush() }
                    } ?: throw java.io.IOException("无法打开目标")
                }
                notice = if (includeLinux) "数据与 Linux 环境已导出"
                    else if (complete) "中立备份已导出"
                    else "纯文本备份已导出"
            } catch (caught: Throwable) { failure = caught; throw caught }
            finally {
                owned.asReversed().forEach { resource ->
                    try { resource.close() } catch (cleanup: Throwable) {
                        if (failure != null) failure.addSuppressed(cleanup) else cleanupProblem = true
                    }
                }
                if (linuxFile?.let { it.exists() && !it.delete() } == true) cleanupProblem = true
            }
            notice + skippedDeliveryNotice(skipped) + if (cleanupProblem) "；暂存文件清理未完成" else ""
        })
    }
    private fun skippedDeliveryNotice(count: Int) = if (count > 0)
        "；$count 个交付文件无法核验或超过 96 MiB，仅保留记录，请另行保存原件" else ""
    internal fun exportConversationBackup(uri:Uri,conversationId:ConversationId,resolver:android.content.ContentResolver=application.contentResolver) =
        exportConversationsBackup(uri, listOf(conversationId), resolver)

    internal fun exportConversationsBackup(uri:Uri,conversationIds:List<ConversationId>,resolver:android.content.ContentResolver=application.contentResolver,
        portable: Boolean = false) {
        val targets = conversationIds.toList()
        dataTaskWithProgress(initialStatus = "正在准备会话导出", work={ report ->
            val skipped = neutralBackup.prepareConversationsExport(targets, portable, onStage = { report(it, true) }).use { prepared ->
                report("正在写入会话备份", true)
                resolver.openOutputStream(uri,"wt")?.use { target -> prepared.writeTo(target) { bytes ->
                    report("正在写入会话备份：已写入 $bytes 字节", false)
                } }
                    ?: throw java.io.IOException("无法打开目标")
                prepared.omittedDeliveries
            }
            val scope = if (targets.distinct().size == 1) "单会话中立备份" else "${targets.distinct().size} 个会话"
            "${scope}已导出" + skippedDeliveryNotice(skipped)
        })
    }
    internal fun importUserBackup(uri:Uri,complete:Boolean,resolver:android.content.ContentResolver=application.contentResolver) {
        dataTaskWithProgress(importing=true, initialStatus="正在读取备份", work={ report ->
            importUserBackupContent(complete, { resolver.openInputStream(uri) ?: throw java.io.IOException("无法打开备份") },
                onStage = { report(it, true) }).first
        })
    }
    internal data class BackupImportOutcome(val kind: app.daiyu.android.backup.BackupImportSource.Kind,
        val hasConfiguration: Boolean = false,
        val linux: app.daiyu.android.terminal.LinuxBackupRestore.Candidate? = null)
    internal fun approveRestoredLinux(candidate: app.daiyu.android.terminal.LinuxBackupRestore.Candidate,
        completed: (Boolean) -> Unit = {}) {
        dataTask(completed = completed, work = {
            kotlinx.coroutines.runBlocking { app.daiyu.android.terminal.LinuxBackupRestore(application).approve(candidate) }
            "Linux 环境已批准，重启应用后可选择"
        })
    }
    internal fun importUserBackupAuto(uri: Uri,
        resolver: android.content.ContentResolver = application.contentResolver,
        completed: (BackupImportOutcome?) -> Unit = {}) {
        var outcome: BackupImportOutcome? = null
        dataTaskWithProgress(importing = true, initialStatus = "正在读取备份",
            completed = { success -> completed(outcome.takeIf { success }) }, work = { report ->
            var bytesRead = 0L
            val source = app.daiyu.android.backup.BackupImportSource.prepare(application.cacheDir, open = {
                resolver.openInputStream(uri) ?: throw java.io.IOException("无法打开备份")
            }, onBytesRead = { total ->
                bytesRead = total
                if (total > 0L) report("正在读取备份：已读取 ${total} 字节", false)
            })
            var notice: String? = null
            var primaryFailure: Throwable? = null
            var cleanupIncomplete = false
            try {
                report("读取结束：已读取 ${bytesRead} 字节", true)
                if (source.kind == app.daiyu.android.backup.BackupImportSource.Kind.ARCHIVE) {
                    report("正在核验数据与 Linux 备份", true)
                    app.daiyu.android.backup.FullBackupArchive.read(source.file, application.cacheDir) {
                        report("正在校验备份：已读取 $it 字节", false)
                    }.use { archive ->
                        report("正在核验聊天与附件数据", true)
                        archive.data.inputStream().use { neutralBackup.preflight(it) }
                        report("正在恢复独立 Linux 环境", true)
                        app.daiyu.android.terminal.LinuxBackupRestore(application).prepare(archive.id,
                            archive.manifest.getJSONObject("environment"), archive.linux) {
                            report("正在恢复 Linux 环境：已读取 $it 字节", false)
                        }.use { prepared ->
                            val (result, publication) = prepared.publishAfter {
                                importUserBackupContent(true, { archive.data.inputStream() }, onStage = { report(it, true) })
                            }
                            val linux = publication.getOrNull()
                            outcome = BackupImportOutcome(source.kind, result.second, linux)
                            notice = result.first + if (linux != null) "；Linux 环境已恢复，待授权"
                                else "；Linux 环境发布未确认，请重试导入同一备份"
                        }
                    }
                } else {
                    val result = importUserBackupContent(source.kind == app.daiyu.android.backup.BackupImportSource.Kind.COMPLETE,
                        source::open, onStage = { report(it, true) })
                    notice = result.first
                    outcome = BackupImportOutcome(source.kind, result.second)
                }
            } catch (failure: Throwable) {
                // Once a result is set, only the nested resources' close calls can still fail.
                // Keep committed data and its UI outcome; use() suppresses close errors on failure.
                if (notice != null && failure is Exception) cleanupIncomplete = true
                else {
                    primaryFailure = failure
                    throw failure
                }
            } finally {
                val cleanup = try {
                    if (source.delete()) null else IllegalStateException("备份临时文件清理失败")
                } catch (failure: Exception) { failure }
                if (cleanup != null) {
                    val failure = primaryFailure
                    if (failure != null) failure.addSuppressed(cleanup)
                    else cleanupIncomplete = true
                }
            }
            checkNotNull(notice) + if (cleanupIncomplete) "；临时文件清理未完成" else ""
        })
    }
    private fun importUserBackupContent(complete: Boolean, open: () -> java.io.InputStream,
        onStage: (String) -> Unit = {}): Pair<String, Boolean> {
        if (complete) {
            val result = neutralBackup.importPackageFrom(open, onStage)
            val inventory = result.inventory
            val summary = if (result.alreadyImported) "此完整备份已导入过"
            else if (result.restoredMissing != null) "已恢复 ${result.restoredMissing} 个已删除会话，保留现有会话"
            else "已导入${inventory.conversations}个会话、${inventory.messages}条消息、${inventory.attachments}个附件"
            return (result.cleanupProblem?.let { "$summary；$it" } ?: summary) to (inventory.configEntries > 0)
        }
        onStage("正在解析纯文本备份")
        val text = open().use { readBackupText(it, 16L * 1024 * 1024) }
        onStage("正在校验并导入纯文本备份")
        val counts = database.importBackup(text)
        return "已导入${counts.first}个会话、${counts.second}条消息" to false
    }
    internal fun readBackupText(stream:java.io.InputStream,limit:Long):String {
        require(limit in 1..Int.MAX_VALUE.toLong())
        return app.daiyu.android.context.Utf8Payload.read(stream,limit.toInt())
    }
    private fun collectChatGrants(initial: Boolean = false, editing: String? = null): Boolean = try {
        app.daiyu.android.storage.ChatGrantReferences.collect(database,
            app.daiyu.android.platform.PlatformSafGrants(application), initial, editing,
            app.daiyu.android.attachments.OpenedFileStore(application))
    } catch (_: Exception) { false }

    /** Destructive owner boundary used by both conversation deletion and delete-all in Main.
     * Seal is only in-memory under the short admission lock. Waiting for publications, closing
     * readers and the caller's actual deletion transaction all run on the worker, in that order.
     * A failed/ambiguous delete remains sealed; neither retry nor import may reopen that owner.
     */
    @Synchronized internal fun conversationDeletionBlocked(id: ConversationId): Boolean =
        id.value in configurationTaskOwners() || hasLiveChildTasks(id) ||
            drainingRuns.values.any { it.initial.conversationId == id } ||
            managedTerminalJobs.keys.any { it.plan.conversationId == id }

    // Targeted deletion may overlap other conversations' model slices, not an exclusive entry
    // or another storage operation. Check and seal the exact owners under one admission lock.
    private fun generationDeletionBlockedReason(owners: Set<String>?): DeleteBlock? {
        if (providerConfigurationWrite != null) return DeleteBlock.DATA_OPERATION
        // Report the first guard that rejects this attempt, not a guess based on the UI.
        if (owners == null) return when {
            !idleAvailable() || drainingRuns.isNotEmpty() -> DeleteBlock.IDLE_UNAVAILABLE
            hasLiveChildTasks() -> DeleteBlock.LIVE_CHILD_TASKS
            managedTerminalJobs.isNotEmpty() -> DeleteBlock.MANAGED_TERMINAL_JOBS
            else -> null
        }
        return when {
            owners.isEmpty() -> DeleteBlock.EMPTY_SELECTION
            !ready -> DeleteBlock.NOT_READY
            recoveryFailed -> DeleteBlock.RECOVERY_FAILED
            closed -> DeleteBlock.CONTROLLER_CLOSED
            dataBusy -> DeleteBlock.DATA_OPERATION
            preparing -> DeleteBlock.PREPARATION
            conversationConfigurations.occupied -> DeleteBlock.CONVERSATION_CONFIGURATION
            catalogDeletionReaders != 0 -> DeleteBlock.CATALOG_READERS
            generationReaders != 0 -> DeleteBlock.GENERATION_READERS
            generationEntry != null -> DeleteBlock.GENERATION_ENTRY
            guiEntry != null -> DeleteBlock.GUI_ENTRY
            pendingShizuku != null -> DeleteBlock.PENDING_SHIZUKU
            pendingPlatformAction != null -> DeleteBlock.PENDING_PLATFORM_ACTION
            unacceptedTools.isNotEmpty() -> DeleteBlock.UNACCEPTED_TOOLS
            mainRuns.values.any { !it.allowsParallelConversations } -> DeleteBlock.NON_PARALLEL_MAIN_RUN
            owners.any { conversationDeletionBlocked(ConversationId(it)) } -> DeleteBlock.SELECTED_OWNER_BUSY
            else -> null
        }
    }

    private fun recordConversationDelete(code: RuntimeDiagnostics.Code, selected: Int) {
        RuntimeDiagnostics.event(RuntimeDiagnostics.Stage.CONVERSATION_DELETE, code, size = selected.toLong())
    }

    internal class ConversationDeleteBlocked(val blocker: DeleteBlock) : IllegalStateException()

    @Synchronized internal fun mutateGenerationOwners(owners: Set<String>? = null, completed: (Boolean) -> Unit,
        retainedEdit: String? = null, mutation: () -> Unit) {
        val selected = owners?.toSet()
        require(selected == null || selected.all { it.isNotBlank() })
        val block = generationDeletionBlockedReason(selected)
        if (block != null) {
            RuntimeDiagnostics.conversationDeleteBlocked(block, selected?.size ?: -1)
            throw ConversationDeleteBlocked(block)
        }
        recordConversationDelete(RuntimeDiagnostics.Code.DELETE_REQUESTED, selected?.size ?: -1)
        val captured = selected?.let(::sealGenerationOwners)
        dataTaskWithProgress(failureNotice = "删除未确认；原生成发布和读取授权已撤销", completed = completed,
            initialStatus = "正在删除会话，完成后可切换和发送", toastOnly = true, deletionOwners = selected) { report ->
            check(Looper.myLooper() != Looper.getMainLooper())
            // Clear history deletes existing conversations, not the account. dataBusy prevents
            // new preparation/read admission while the worker captures and seals this scope.
            val deleted = selected ?: database.conversations().map { it.id.value }.toSet()
            val revocations = captured ?: synchronized(this) { sealGenerationOwners(deleted) }
            revocations.forEach { it.revokeOnWorker() }
            closeGenerationOutputReaders(selected)
            recordConversationDelete(RuntimeDiagnostics.Code.DELETE_WORKER_STARTED, deleted.size)
            mutation()
            scheduleConversationTrim()
            conversationMarkersChanged()
            recordConversationDelete(RuntimeDiagnostics.Code.DELETE_COMPLETED, deleted.size)
            check(!database.writableDatabase.inTransaction())
            report("正在清理会话截图，完成后可切换和发送", true)
            var screenshotsCleaned = true
            val screenshots = app.daiyu.android.media.BrowserScreenshotStore(application.filesDir, application.cacheDir)
            for (id in deleted) {
                database.readableDatabase.rawQuery("SELECT 1 FROM conversations WHERE id=? LIMIT 1", arrayOf(id)).use {
                    check(!it.moveToFirst()) { "会话删除未确认，保留截图" }
                }
                database.readableDatabase.rawQuery("SELECT 1 FROM messages WHERE conversation_id=? LIMIT 1", arrayOf(id)).use {
                    check(!it.moveToFirst()) { "消息删除未确认，保留截图" }
                }
                try { app.daiyu.android.media.ReplyImageCache(application.cacheDir).deleteConversation(id) }
                catch (_: Exception) { screenshotsCleaned = false }
                try { screenToolImages.deleteConversation(id); screenshots.deleteConversation(id) } catch (_: Exception) { screenshotsCleaned = false }
            }
            if (selected == null && screenshotsCleaned) {
                // Also recover originals left by an earlier delete whose filesystem cleanup failed.
                val retained = database.conversations().map { it.id.value }.toMutableSet()
                database.readableDatabase.rawQuery("SELECT DISTINCT conversation_id FROM messages", null).use {
                    while (it.moveToNext()) retained.add(it.getString(0))
                }
                try { screenToolImages.deleteOrphanConversations(retained); screenshots.deleteOrphanConversations(retained) } catch (_: Exception) { screenshotsCleaned = false }
            }
            val grantsCleaned = collectChatGrants(editing = retainedEdit)
            recordConversationDelete(RuntimeDiagnostics.Code.DELETE_CLEANUP_FINISHED, deleted.size)
            when {
                !grantsCleaned && !screenshotsCleaned -> "会话已删除；部分截图和文件授权清理未完成"
                !grantsCleaned -> "会话已删除；部分文件授权清理未完成"
                !screenshotsCleaned -> "会话已删除；部分截图清理未完成"
                else -> "删除已完成"
            }
        }
    }

    // Called only under the controller monitor; no DB/FS/validator or wait in these APIs.
    private fun sealGenerationOwners(owners: Set<String>): List<ControllerGenerationPublicationRevocation> {
        generationConversationPublicationSeals.addAll(owners)
        return generationResources?.let { retained ->
            owners.map { retained.sealConversationPublicationAdmission(it) }
        }.orEmpty()
    }



    @Synchronized internal fun dataTask(importing:Boolean=false,failureNotice:String?=null,
        completed:(Boolean)->Unit = {},work:()->String?) {
        dataTaskWithProgress(importing, failureNotice, completed, initialStatus = null) { _ -> work() }
    }

    @Synchronized private fun dataTaskWithProgress(importing:Boolean=false,failureNotice:String?=null,
        completed:(Boolean)->Unit = {}, initialStatus:String?, toastOnly: Boolean = false, deletionOwners: Set<String>? = null,
        work:((String,Boolean)->Unit)->String?) {
        val deletionBlock = generationDeletionBlockedReason(deletionOwners)
        if (deletionBlock != null && deletionOwners != null)
            RuntimeDiagnostics.conversationDeleteBlocked(deletionBlock, deletionOwners.size)
        check(deletionBlock == null) { "请等待后台子任务实际结束" }
        val operation = DataOperation(toastOnly)
        dataOperation=operation;dataStatus=initialStatus;dataNotice=null;dataBusy=true;notifyChanged()
        val report: (String,Boolean)->Unit = { text, force ->
            synchronized(this) {
                val now = android.os.SystemClock.elapsedRealtime()
                if (!closed && dataBusy && dataOperation === operation &&
                    (force || operation.lastProgressAt < 0L || now - operation.lastProgressAt >= 150L)) {
                    operation.lastProgressAt=now
                    handler.post {
                        val current = synchronized(this) {
                            if (closed || !dataBusy || dataOperation !== operation) false
                            else { dataStatus=text;true }
                        }
                        if (current) dispatchChanged()
                    }
                }
            }
        }
        try {executor.execute {
            var value:String?=failureNotice ?: if(importing) "备份格式、校验或身份冲突" else "备份导出失败"
            var success=false
            diagnostics?.record(app.daiyu.android.diagnostics.DiagnosticEvent.DATA_STARTED)
            try {
                // Both backup importers append new identities or roll back on conflict; even
                // an attempted/duplicate import must leave old owners and their gates untouched.
                value=work(report);success=true
            } catch(failure:Exception) {
                if (deletionOwners != null) recordConversationDelete(RuntimeDiagnostics.Code.DELETE_WORKER_FAILED,
                    deletionOwners.size)
                value=if (failure is AssistantInUseException) "任务占用中" else failureNotice ?: when(failure) {
                    is SecurityException -> "备份文件访问权限不足或已失效，请重新选择"
                    is java.nio.charset.CharacterCodingException -> "备份不是有效 UTF-8 文本"
                    is java.io.IOException -> if(importing) "备份读取或附件写入失败"
                        else "附件读取或备份写入失败"
                    else -> when (failure.message) {
                        "linux_backup_root_required" -> "备份或恢复完整 chroot 环境需要启用 Root 模式并授予 Root 权限"
                        "linux_backup_environment_not_ready", "linux_environment_not_selected" -> "请先在 Linux 设置选择可用环境，再导出完整环境"
                        "linux_backup_mounted_directory" -> "Linux 目录包含挂载点；为避免打包外部数据，本次备份已停止"
                        "linux_backup_permission_denied" -> "Linux 文件权限不足；本次未生成完整备份，请检查 Root 授权"
                        "linux_backup_native_failed", "linux_restore_receipt_missing" -> "Linux 文件打包或恢复未完成"
                        "linux_restore_abi_mismatch" -> "备份的 Linux 架构与本机不一致"
                        "linux_rootfs_in_use", "linux_rootfs_unknown", "linux_environment_in_use", "linux_runner_generation_unknown" -> "Linux 环境仍被任务使用或上次执行尚未确认结束；请结束原任务后再备份"
                        "backup_archive_checksum", "备份摘要不匹配" -> "备份内容校验失败，请检查文件是否完整"
                        "backup_file_limit", "备份文件超出大小限制或无法读取" -> "备份文件过大或不完整，请分批导出或检查文件"
                        "backup_original_limit", "delivery_backup_too_large" -> "备份原件超限（单件 96 MiB、合计 512 MiB），请分批导出会话"
                        "备份超过字节上限", "备份超过32MiB上限" -> "聊天记录超过 32 MiB，请分批导出会话"
                        "备份历史元数据超限", "备份历史数量超限", "备份元数据超限", "backup_row_limit" -> "备份记录过多，请分批导出会话"
                        "备份会话回执不匹配", "备份消息回执不匹配", "统计身份冲突，未覆盖现有账目" -> "已有会话或统计与备份不一致，未覆盖本地数据"
                        "原文或附件缺档", "原文或附件损坏", "备份原视频缺失", "原视频大小或摘要不匹配", "生成原资产损坏或缺失" -> "会话原件缺失或损坏，请检查附件或单独导出其他会话"
                        "会话不存在或已删除" -> "所选会话已变化，请重新选择"
                        "备份来源已变化" -> "源数据已变化，请重新导出"
                        else -> value
                    }
                }
            }
            finally {
                diagnostics?.record(if (success) app.daiyu.android.diagnostics.DiagnosticEvent.DATA_COMPLETED
                    else app.daiyu.android.diagnostics.DiagnosticEvent.DATA_FAILED)
                val notice=value;val changed=success && importing
                handler.post {
                    val committed=synchronized(this) {
                        if(closed || dataOperation !== operation) false else {
                            if (changed) {
                                dataRevision++
                                conversationMarkersChanged()
                            }
                            dataOperation=null;dataStatus=null;dataNotice=notice;dataBusy=false;true
                        }
                    }
                    if(committed) {
                        dispatchChanged()
                        try { completed(success) } catch (_:Exception) { /* Persistence has already finished. */ }
                    }
                }
            }
        }} catch(failure:java.util.concurrent.RejectedExecutionException) {
            if (dataOperation === operation) { dataOperation=null;dataStatus=null;dataBusy=false;notifyChanged() }
            throw failure
        }
    }
    internal val supplementDraft = app.daiyu.android.ui.actions.PausedSupplementDraft()

    internal fun queuedSupplements(conversation: ConversationId) = supplementQueue.list(conversation)

    /** Local preparation only. A durable queue handoff is not a committed chat message. */
    internal fun queueSupplement(owner: Message, messageId: MessageId, text: String,
        images: List<app.daiyu.android.media.ImageAttachment>,
        videos: List<app.daiyu.android.media.video.VideoAttachment>, complete: (Boolean) -> Unit): Boolean {
        if (text.isBlank() && images.isEmpty() && videos.isEmpty()) return false
        val lifetime = synchronized(this) { runFor(owner)?.takeIf { canSupplement(owner) }?.also { supplementReaders++ } } ?: run {
            traceComposer(owner.conversationId, ComposerStep.APPEND_BUSY)
            return false
        }
        traceComposer(owner.conversationId, ComposerStep.APPEND_RESERVED)
        try { supplementWorker.execute {
            traceComposer(owner.conversationId, ComposerStep.APPEND_WORKER)
            var queued = false
            var prepared: Message? = null
            var videoInputs = emptyList<app.daiyu.android.model.videos.MessageVideoInput>()
            try {
                check(canSupplement(owner)) { "当前任务暂不能追加" }
                prepared = Message(messageId, owner.conversationId, owner.runId, Message.USER_ROLE,
                    emptyList(), RunStatus.COMPLETED, createdAt = System.currentTimeMillis())
                val blocks = mutableListOf<MessageBlock>()
                if (text.isNotEmpty()) blocks += MessageBlock.Text("user", text)
                if (images.isNotEmpty()) {
                    val draftOwner = images.first().owner
                    require(images.all { it.owner == draftOwner } && draftOwner.conversationId == owner.conversationId.value)
                    val frozen = imageAttachments.store.freeze(draftOwner, images,
                        lifetime.supplementImageProvider.imageInputSupported == true) { !canSupplement(owner) }
                    val refs = messageImageAssets.prepare(app.daiyu.android.media.MessageImageOwner(
                        owner.conversationId.value, messageId.value), draftOwner, frozen) { !canSupplement(owner) }
                    refs.forEach { ref -> blocks += MessageBlock.Image(MessageImageReference(
                        MessageImageOwner(ref.owner.conversationId, ref.owner.messageId), ref.id, ref.mime,
                        ref.bytes, ref.sha256, ref.width, ref.height)) }
                }
                val user = Message(messageId, owner.conversationId, owner.runId, Message.USER_ROLE,
                    blocks.toList(), RunStatus.COMPLETED, createdAt = System.currentTimeMillis())
                prepared = user
                if (videos.isNotEmpty()) {
                    val videoOwner = app.daiyu.android.media.video.MessageVideoOwner(owner.conversationId.value, messageId.value)
                    require(videos.all { it.owner.conversationId == owner.conversationId.value })
                    val refs = videos.map { videoAttachments.store.prepare(videoOwner, it) { !canSupplement(owner) } }
                    videoInputs = listOf(app.daiyu.android.model.videos.MessageVideoInput(videoOwner, refs))
                }
                check(canSupplement(owner))
                val inline = user.withVideoInputs(videoInputs)
                prepared = inline
                supplementQueue.add(SupplementQueueStore.Entry(owner.id, inline))
                queued = admitSupplementMessage(owner, inline) { result ->
                    try {
                        when (result) {
                            is SupplementAdmission.Accepted -> supplementQueue.remove(messageId)
                            is SupplementAdmission.Rejected -> supplementQueue.state(messageId, SupplementQueueStore.State.REJECTED)
                            is SupplementAdmission.Unconfirmed -> supplementQueue.state(messageId, SupplementQueueStore.State.UNCONFIRMED)
                        }
                    } catch (_: Exception) {
                        supplementQueue.state(messageId, SupplementQueueStore.State.UNCONFIRMED)
                        problem = "排队消息状态保存失败，内容已保留"
                    }
                    synchronized(this) { notifyChanged() }
                }
                if (!queued) supplementQueue.remove(messageId)
            } catch (failure: Exception) {
                problem = failure.message?.take(160) ?: "排队消息准备失败"
                runCatching { supplementQueue.state(messageId, SupplementQueueStore.State.UNCONFIRMED) }
            }
            traceComposer(owner.conversationId, if (queued) ComposerStep.APPEND_QUEUED else ComposerStep.APPEND_REJECTED)
            // Rejection never consumes the original draft. Published copies belong to this exact ID only.
            if (!queued && supplementQueue.list().none { it.message.id == messageId }) prepared?.let { user ->
                runCatching { discardQueuedMedia(SupplementQueueStore.Entry(owner.id, user)) }
            }
            handler.post {
                try { complete(queued) } finally { synchronized(this) {
                    supplementReaders--
                    if (closed) closeStorageWhenIdle() else notifyChanged()
                } }
            }
        } } catch (_: java.util.concurrent.RejectedExecutionException) {
            synchronized(this) { supplementReaders--; if (closed) closeStorageWhenIdle() }
            return false
        }
        return true
    }

    // Main-thread reservation. A rejected receipt posted by cancelSupplement may update the
    // durable row while media is copied, but cannot give another tap ownership of the row.
    private var editingSupplement: QueuedDraft? = null

    private fun withdrawSupplement(conversation: ConversationId, id: MessageId): SupplementQueueStore.Entry? {
        if (closed || editingSupplement?.entry?.message?.id == id) return null
        val entry = supplementQueue.list(conversation).firstOrNull { it.message.id == id } ?: return null
        if (entry.state == SupplementQueueStore.State.UNCONFIRMED) return null
        val owned = synchronized(this) { mainRuns[conversation]?.takeIf { it.initial.id == entry.assistantId &&
            it.initial.runId == entry.message.runId && it.initial.conversationId == conversation }?.runner }
        if (entry.state == SupplementQueueStore.State.QUEUED && owned?.cancelSupplement(id) != true) return null
        return entry
    }

    internal fun beginQueuedEdit(conversation: ConversationId, id: MessageId): QueuedDraft? {
        if (editingSupplement != null || !ready || dataBusy) return null
        val entry = withdrawSupplement(conversation, id) ?: return null
        val draft = QueuedDraft(entry, this) { messageImageAssets.resolver }
        editingSupplement = draft
        synchronized(this) { supplementReaders++ }
        return draft
    }

    internal fun finishQueuedEdit(draft: QueuedDraft, installed: Boolean) {
        val id = draft.entry.message.id
        check(editingSupplement === draft)
        editingSupplement = null
        var removed: SupplementQueueStore.Entry? = null
        try {
            if (installed) removed = supplementQueue.remove(id)
        } finally {
            val original = removed
            finishSupplementCleanup {
                if (!installed) draft.discardCopies()
                else if (original != null) discardQueuedMedia(original)
            }
        }
    }

    internal fun cancelQueuedSupplement(conversation: ConversationId, id: MessageId): Boolean {
        withdrawSupplement(conversation, id) ?: return false
        val removed = supplementQueue.remove(id) ?: return false
        synchronized(this) { supplementReaders++ }
        finishSupplementCleanup { discardQueuedMedia(removed) }
        return true
    }

    private fun finishSupplementCleanup(cleanup: () -> Unit) {
        supplementWorker.execute {
            try { cleanup() }
            catch (_: Exception) { problem = "排队消息附件副本清理未完成" }
            finally { handler.post { synchronized(this) { supplementReaders--; if (closed) closeStorageWhenIdle() } } }
        }
        synchronized(this) { notifyChanged() }
    }

    private fun discardQueuedMedia(entry: SupplementQueueStore.Entry) {
        val user = entry.message
        val present = database.readableDatabase.rawQuery("SELECT 1 FROM messages WHERE id=?", arrayOf(user.id.value))
            .use { it.moveToFirst() }
        if (present) return
        val imageOwner = app.daiyu.android.media.MessageImageOwner(user.conversationId.value, user.id.value)
        val refs = messageImageAssets.preparedReferences(imageOwner)
        if (refs.isNotEmpty()) messageImageAssets.discardUnreferenced(imageOwner, refs)
        val videoOwner = app.daiyu.android.media.video.MessageVideoOwner(user.conversationId.value, user.id.value)
        videoAttachments.store.preparedReferences(videoOwner).forEach { videoAttachments.store.discardUnreferenced(videoOwner, it) }
    }


    private fun ownedRunner(owner: Message): ChatRunner? = runFor(owner)?.takeIf {
        !closed && ready && !it.fenced && it.presented.status == RunStatus.RUNNING
    }?.runner
    @Synchronized internal fun runState(owner:Message):ExecutionState? = ownedRunner(owner)?.state()
    @Synchronized internal fun outputRateFor(owner: Message): MainOutputRate? =
        runFor(owner)?.takeIf { ownedRunner(owner) === it.runner }?.outputRate
    @Synchronized internal fun committedToolReceipts(owner: Message) = ownedRunner(owner)?.committedToolReceipts()
    @Synchronized internal fun runStopping(owner: Message): Boolean = runFor(owner)?.let {
        it.fenced && it.initial.id == owner.id && it.initial.runId == owner.runId &&
            it.initial.conversationId == owner.conversationId && owner.role == Message.ASSISTANT_ROLE
    } == true

    @Synchronized internal fun canSupplement(owner: Message): Boolean = runFor(owner)?.let {
        !it.fenced && it.runner === ownedRunner(owner) && it.browserVisual?.automationHeld != true &&
            owner.runId !in videoSessions
    } == true

    /** Live-run text admission. The Boolean is queueing, never a durable receipt.
     * Callers retain the messageId and draft until Accepted for the matching editor owner. */
    internal fun admitSupplement(owner:Message, messageId:MessageId, text:String,
        complete:(SupplementAdmission)->Unit):Boolean {
        val user = Message(messageId, owner.conversationId, owner.runId, Message.USER_ROLE,
            listOf(MessageBlock.Text("user", text)), RunStatus.COMPLETED, createdAt = System.currentTimeMillis())
        return admitSupplementMessage(owner, user) { result ->
            supplementDraft.receive(result)
            complete(result)
        }
    }

    private fun admitSupplementMessage(owner: Message, user: Message,
        complete: (SupplementAdmission) -> Unit): Boolean {
        val messageId = user.id
        val lifetime = synchronized(this) { runFor(owner)?.takeIf { canSupplement(owner) } }
        val owned = lifetime?.runner
        val pausedChildrenEpoch = synchronized(this) { lifetime?.childPauseEpoch }
        val trace = RuntimeDiagnostics.begin(RuntimeDiagnostics.Stage.SUPPLEMENT_ADMISSION,
            revision = owned?.state()?.phase?.ordinal?.toLong() ?: -1)
        fun deliver(result:SupplementAdmission) {
            trace.mark(when (result) {
                is SupplementAdmission.Accepted -> RuntimeDiagnostics.Code.SUPPLEMENT_COMMIT_ACCEPTED
                is SupplementAdmission.Rejected -> RuntimeDiagnostics.Code.SUPPLEMENT_COMMIT_REJECTED
                is SupplementAdmission.Unconfirmed -> RuntimeDiagnostics.Code.SUPPLEMENT_COMMIT_UNCONFIRMED
            })
            handler.post {
                trace.mark(RuntimeDiagnostics.Code.SUPPLEMENT_UI_RECEIPT)
                trace.end()
                if (result is SupplementAdmission.Accepted && lifetime != null && pausedChildrenEpoch != null) synchronized(this) {
                    resumePausedChildren(lifetime, pausedChildrenEpoch)
                }
                try {complete(result)} catch (_:Exception) { }
                synchronized(this) {if(owned!=null && ownedRunner(owner)===owned) notifyChanged()}
            }
        }
        if(owned==null) {
            deliver(SupplementAdmission.Rejected(messageId));return false
        }
        return try {
            owned.admitSupplement(user, ::deliver).also { if (it) trace.mark(RuntimeDiagnostics.Code.SUPPLEMENT_QUEUED) }
        } catch (failure: Exception) {
            trace.end(failure)
            throw failure
        }
    }
    internal fun pause(owner:Message):Boolean {
        val owned=synchronized(this) {ownedRunner(owner)} ?: return false
        val accepted=owned.pause()
        if(accepted) synchronized(this) {if(ownedRunner(owner)===owned) {
            if (owned.state().pauseRequested) runFor(owner)?.let(::capturePausedChildren)
            notifyChanged()
        }}
        return accepted
    }
    private fun pauseForBrowser(owner: Message): Long? {
        val owned = synchronized(this) { ownedRunner(owner) } ?: return null
        val epoch = owned.pauseForBrowser() ?: return null
        synchronized(this) { if (ownedRunner(owner) === owned) {
            if (owned.state().pauseRequested) runFor(owner)?.let(::capturePausedChildren)
            notifyChanged()
        } }
        return epoch
    }
    internal fun resume(owner:Message):Boolean = resume(owner, null)
    private fun resume(owner: Message, browserPauseEpoch: Long?): Boolean {
        val (lifetime, pauseEpoch) = synchronized(this) {
            val current = runFor(owner)?.takeIf { it.runner === ownedRunner(owner) &&
                it.browserVisual?.automationHeld != true } ?: return false
            current to current.childPauseEpoch
        }
        // Reconnect diagnostics acquire our monitor from the budget callback.
        if (lifetime.runner.state().contextLimited) {
            synchronized(this) { problem = "上下文超限，请先压缩后继续"; notifyChanged() }
            return false
        }
        val accepted = if (browserPauseEpoch == null) lifetime.runner.resume()
            else lifetime.runner.resumeBrowserPause(browserPauseEpoch)
        if (accepted) synchronized(this) {
            if (installed(lifetime) && ownedRunner(owner) === lifetime.runner) {
                resumePausedChildren(lifetime, pauseEpoch)
                notifyChanged()
            }
        }
        return accepted
    }
    private fun childNeedsStopChoice(child: app.daiyu.android.domain.delegation.RetainedChildTask): Boolean =
        !child.settled && !child.stopRequested && !child.journalUnconfirmed &&
            child.record.status in setOf(ChildTaskStatus.QUEUED, ChildTaskStatus.RUNNING) &&
            child.pauseState in setOf(app.daiyu.android.domain.delegation.ChildTaskPauseState.ACTIVE,
                app.daiyu.android.domain.delegation.ChildTaskPauseState.PENDING)

    internal fun stopMain(owner: Message): Boolean {
        val lifetime = synchronized(this) {
            runFor(owner)?.takeIf { ownedRunner(owner) === it.runner }?.also { lifetime ->
                val tasks = backgroundRuns[lifetime.initial.runId]
                tasks?.close()
                val runningChildren = tasks?.snapshots()?.any(::childNeedsStopChoice) == true
                val capture = capturePausedChildren(lifetime)
                val browser = browserChildren.filter { it.parent.identity.runId == owner.runId &&
                    it.snapshot?.let(::childNeedsStopChoice) == true }
                    .mapNotNull { plan -> plan.capturePause()?.let { plan to it } }
                val choice = ChildStopChoice(lifetime.initial, capture, browser,
                    hasRunningChildren = (runningChildren && capture != null && capture.tasks.hasCaptured(capture.group)) || browser.isNotEmpty())
                if (choice.hasRunningChildren) childStopChoices.addLast(choice)
                else capture?.tasks?.finishGroup(capture.group, false)
                fenceRun(lifetime)
            }
        } ?: return false
        refreshBalancesAfterStreaming(lifetime)
        lifetime.runner.stop()
        lifetime.auxiliary?.cancel()
        browserChildrenChanged()
        lifetime.tools.close()
        handler.post { synchronized(this) { cleanupRun(lifetime); notifyChanged() } }
        return true
    }
    // True acknowledges the matching control target, not a persisted terminal outcome.
    internal fun stop(owner:Message):Boolean {
        val lifetime=synchronized(this) {
            runFor(owner)?.takeIf {!closed && it.initial.id==owner.id && it.initial.runId==owner.runId &&
                it.initial.conversationId==owner.conversationId && owner.role==Message.ASSISTANT_ROLE}
                ?.also {fenceRun(it)}
        } ?: return false
        refreshBalancesAfterStreaming(lifetime)
        lifetime.auxiliary?.cancel()
        synchronized(this) { browserChildren.filter { it.parent.identity.runId == owner.runId }.toList() }
            .forEach { it.close() }
        browserChildrenChanged()
        lifetime.runner.stop();lifetime.tools.revokeChildren();lifetime.tools.close()
        handler.post {synchronized(this) {cleanupRun(lifetime)}}
        return true
    }
    fun stop() {
        invalidateCurrentContextManagement()
        stopBrowserChildren()
        synchronized(this) { generationEntry }?.let { entry ->
            if (!entry.submitted) abandonGeneration(entry) else entry.session?.revokeAdmission()
        }
        cancelPreparation(PreparationRevocation.GLOBAL_STOP)
        replyAdmission.wake()
        synchronized(this) {pendingImage}?.cancel()
        synchronized(this) {pendingPlatformAction}?.let(::rejectPlatformAction)
        synchronized(this) {pendingShizuku}?.let(::rejectShizuku)
        val lifetimes=synchronized(this) {mainRuns.values.toList().onEach(::fenceRun)}
        stopManagedTerminalJobs()
        lifetimes.forEach { lifetime ->
            refreshBalancesAfterStreaming(lifetime)
            lifetime.auxiliary?.cancel()
            lifetime.runner.stop();lifetime.tools.revokeChildren();lifetime.tools.close()
            handler.post {synchronized(this) {cleanupRun(lifetime)}}
        }
    }
    internal fun close() {
        viewportJournal.close()
        childConfigurationObserver.close()
        childConfigurationWorker.shutdown()

        stopBrowserChildren()
        synchronized(this) { generationEntry }?.let { entry ->
            if (!entry.submitted) abandonGeneration(entry) else entry.session?.revokeAdmission()
        }
        val lifetimes=synchronized(this) {
            if(!closed) {
                handler.removeCallbacks(conversationTrim)
                closed=true;ready=false;dataOperation=null;dataStatus=null;dataBusy=false;failedPresentation.clear();memoryRecoveries.clear();localSendFailures.clear()
                toolScreenshotPreviews.clear()
                preparation?.revoke(PreparationRevocation.CONTROLLER_CLOSE)
                imageProvider=null; imageProviderConfiguration=null
                configurationRestorePreview=null;dataNotice=null;listeners.clear();streamObservers.clear();changedStreams.clear();reasoningListeners.clear();nativeSearchListeners.clear();voiceCompressionListeners.clear()
            }
            compressionWaitSpans.values.forEach { it.end() }
            compressionWaitSpans.clear()
            mainRuns.values.toList().onEach(::fenceRun).also {runRevocationListeners.clear()}
        }
        stopManagedTerminalJobs()
        invalidateCurrentContextManagement()
        // Fence/cancel the independent title owner before storage drain. No UI join.
        if (titleCoordinatorDelegate.isInitialized()) titleCoordinator.close()
        cancelPreparation(PreparationRevocation.CONTROLLER_CLOSE)
        synchronized(this) {pendingImage}?.cancel()
        synchronized(this) {pendingPlatformAction}?.let(::rejectPlatformAction)
        synchronized(this) {pendingShizuku}?.let(::rejectShizuku)
        lifetimes.forEach { lifetime ->
            lifetime.auxiliary?.cancel()
            lifetime.runner.stop();lifetime.tools.close()
        }
        handler.post {synchronized(this) {
            lifetimes.forEach(::cleanupRun)
            // A second close may retry private image disposal, never a command or close verdict.
            drainingRuns.values.filter { it.screenImagesCleanupFailed }.forEach(::cleanupRun)
            closeStorageWhenIdle()
        }}
        // The control loop must remain available for stop acknowledgments and continuation drain.
        if(Looper.myLooper()!=Looper.getMainLooper()) check(closeDone.await(10,TimeUnit.SECONDS))
    }
}
