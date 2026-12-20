package app.daiyu.android.integration.tools

import app.daiyu.android.diagnostics.RuntimeDiagnostics
import app.daiyu.android.diagnostics.RuntimeDiagnostics.Code as TraceCode
import app.daiyu.android.gui.GuiRunSession
import app.daiyu.android.gui.GuiScreenToolFactory
import app.daiyu.android.domain.*
import app.daiyu.android.domain.runtime.ReceiptBatchToolExecutor
import app.daiyu.android.domain.runtime.RunExecutionOwner
import app.daiyu.android.domain.tools.*
import app.daiyu.android.shizuku.*
import app.daiyu.android.skills.SkillRunSession
import java.util.concurrent.atomic.AtomicBoolean

internal sealed interface RunCatalogCloseResult {
    data object Drained : RunCatalogCloseResult
    data class Unknown(val reason: String) : RunCatalogCloseResult
}

/** An unforgeable session/commands pair: never accept unrelated or default-approved commands. */
internal class CatalogShizukuBinding private constructor(
    internal val session: ShizukuRunSession,
    internal val commands: RunShizukuCommands
) : AutoCloseable {
    override fun close() = session.close()

    companion object {
        /** Explicit worker-thread operation, after the user approved this session's exact command. */
        fun open(session: ShizukuRunSession, access: ShizukuAuthorization): CatalogShizukuBinding =
            CatalogShizukuBinding(session, session.open(access))

        /** Same transport seam as ShizukuRunSession.open, for deterministic integration tests. */
        internal fun open(session: ShizukuRunSession, connect: (Int, String) -> ShizukuBackend): CatalogShizukuBinding =
            CatalogShizukuBinding(session, session.open(connect))
    }
}

/** Runner reads definitions on its worker, after durable admission and before model.open. */
internal class RunCatalogTools(
    private val registry: ToolRegistry,
    private val capabilities: SessionCapabilities,
    private val ledger: ToolLedger,
    private val conversationId: ConversationId,
    private val runId: RunId,
    private val deviceResources: RunDeviceResources? = null,
    private val children: RunChildModels? = null,
    private val backgroundFactory: ((RunExecutionOwner, SessionCapabilities, TaskAuthorization) -> RunChildTasks)? = null,
    authorization: TaskAuthorization? = null,
    private val shizuku: CatalogShizukuBinding? = null,
    terminal: CatalogTerminalBinding? = null,
    private val terminalJobs: TerminalJobSession? = null,
    private val browser: CatalogBrowserBinding? = null,
    private val observeBrowserClose: (CatalogBrowserBinding, (RunCatalogCloseResult) -> Unit) -> Unit = ::observeBrowserDrain,
    // Same-package failure injection; production always invokes the resource's own stop action.
    private val closeResource: (AutoCloseable) -> Unit = { it.close() },
    // Host factories run only after Runner supplies its actual opaque execution owner.
    private val authorizationFactory: ((RunExecutionOwner) -> TaskAuthorization)? = null,
    private val generationFactory: ((RunExecutionOwner, SessionCapabilities, TaskAuthorization) -> RunGenerationTools)? = null,
    private val memoryContext: app.daiyu.android.assistants.AssistantRunContext? = null,
    // Explicit trusted child admission only. Runs at worker schema setup, NOT in bindOwner,
    // and only after the parent Runner's durable admission. Text-only tools are unchanged.
    private val onCatalogReady: ((RunExecutionOwner, SessionCapabilities, TaskAuthorization) -> Unit)? = null,
    private val gui: GuiRunSession? = null,
    private val screenImages: app.daiyu.android.media.ScreenToolImageStore? = null,
    private val observeGuiClose: (GuiRunSession, (RunCatalogCloseResult) -> Unit) -> Unit = ::observeGuiDrain,
    private val mcp: app.daiyu.android.mcp.McpRunScope? = null,
    private val liveMcp: app.daiyu.android.mcp.McpLiveScope? = null,
    private val platformAction: PlatformActionScope? = null,
    private val commandFactory: ((RunExecutionOwner, TaskAuthorization) -> RunCommandTools)? = null,
    private val childTaskAccess: RunChildTaskAccess? = null,
    private val ordinaryFactory: ((RunExecutionOwner, SessionCapabilities, TaskAuthorization) -> List<RunOwnedToolScope>)? = null,
    private val workspacePin: AutoCloseable? = null,
    private val referenceReader: app.daiyu.android.references.ConversationReferenceReader? = null,
    private val allowedToolNames: Set<String>? = null,
    private val liveAssistant: app.daiyu.android.assistants.LiveAssistant? = null,
    private val capture: (SessionCapabilities, TaskAuthorization) -> SkillRunSession
) : CatalogTool, ReceiptBatchToolExecutor, AutoCloseable {
    // No temporary owner or authorization for generation. Legacy read-only callers retain
    // their empty authorization; a host factory never falls back to one if binding fails.
    private val initialAuthorization: TaskAuthorization? = authorization ?: if (authorizationFactory != null) {
        terminal?.authorization ?: terminalJobs?.authorization // Pre-approved terminal pins the exact object.
    } else run {
        require(shizuku == null) { "shizuku_task_authorization_required" }
        require(terminal == null && terminalJobs == null) { "terminal_task_authorization_required" }
        require(browser == null) { "browser_task_authorization_required" }
        require(gui == null) { "gui_task_authorization_required" }
        require(generationFactory == null) { "generation_task_authorization_required" }
        TaskAuthorization(capabilities.sessionId, runId.value)
    }
    @Volatile private var boundAuthorization: TaskAuthorization? = null
    // No PTY is opened here, during binding, capture, advertising, or preparation.
    private val terminalLeaf = terminal?.let {
        TerminalCatalogLeaf(it, capabilities, ledger, checkNotNull(initialAuthorization), conversationId, runId)
    }
    init {
        require(terminal == null || terminalJobs == null) { "terminal_modes_conflict" }
        terminalJobs?.let {
            require(it.authorization === initialAuthorization && it.plan.conversationId == conversationId &&
                it.plan.runId == runId && it.plan.sessionId == capabilities.sessionId) { "terminal_job_approval_mismatch" }
        }
        require(mcp == null || liveMcp == null) { "mcp_modes_conflict" }
        require(mcp == null || (authorization === mcp.authorization && authorizationFactory == null)) {
            "mcp_task_authorization_required"
        }
        require(platformAction == null || (authorization === platformAction.authorization &&
            authorizationFactory == null &&
            platformAction.conversationId == conversationId && platformAction.runId == runId)) {
            "platform_task_authorization_required"
        }
        initialAuthorization?.let(::validateAuthorization)
        require(shizuku == null || (shizuku.session.sessionId == capabilities.sessionId && shizuku.session.runId == runId.value)) {
            "shizuku_approval_run_mismatch"
        }
    }
    private fun validateAuthorization(authorization: TaskAuthorization) {
        require(authorization.sessionId == capabilities.sessionId && authorization.taskId == runId.value) {
            "tool_run_owner_mismatch"
        }
    }
    private val closed = AtomicBoolean(false)
    @Volatile private var skills: SkillRunSession? = null
    @Volatile private var bridge: CatalogModelBridge? = null
    private val closeLock = Any()
    private var activeDispatches = 0
    private val commandDispatchLock = Any()
    private val memoryMutations = setOf("assistant_memory_write", "assistant_memory_delete")
    @Volatile private var memoryWriteUnconfirmed = false

    // Serialize memory writes through final ledger feedback, not just through the file save.
    private fun needsDispatchLock(calls: List<ToolInvocation>) =
        commandFactory != null || ((liveAssistant?.current ?: memoryContext)?.memoryWritePort != null && calls.any { it.name in memoryMutations })
    private var observingClose = false
    private var activeCreations = 0
    private var pendingStops = 0
    private val stopped = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<AutoCloseable, Boolean>())
    private val failedStops = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<AutoCloseable, Boolean>())
    private var observationsStarted = false
    private var registeringObservations = false
    private var remainingObservations = 0
    private enum class CleanupPhase(val traceValue: Long) {
        CREATE(1), STOP(2), REGISTER_OBSERVER(3), OBSERVED(4), BATCH(5), RELEASE(6),
    }
    private var closeFailure: RunCatalogCloseResult.Unknown? = null
    private var closeResult: RunCatalogCloseResult? = null
    private val closeObservers = mutableListOf<(RunCatalogCloseResult) -> Unit>()
    // Serializes worker setup only. close() never acquires this potentially long-held lock.
    private val setupLock = Any()

    @Volatile private var background: RunChildTasks? = null
    @Volatile private var generation: GenerationCatalogLeaf? = null
    private var browserTools: List<RegisteredTool> = emptyList()
    @Volatile private var commands: RunCommandTools? = null
    internal val commandDrainPending: Boolean get() = commands?.drainPending == true
    @Volatile private var ordinary: List<RunOwnedToolScope> = emptyList()
    @Volatile private var owner: RunExecutionOwner? = null
    private var binding = false

    override fun bindOwner(owner: RunExecutionOwner) {
        synchronized(closeLock) {
            require(owner.conversationId == conversationId && owner.runId == runId) { "tool_run_owner_mismatch" }
            check(!closed.get()) { "run_closed" }
            this.owner?.let {
                check(it === owner) { "tool_owner_already_bound" }
                return // The factories and leaf registration belong to exactly one binding.
            }
            check(!binding) { "tool_owner_binding_in_progress" }
            binding = true
            activeCreations++
        }
        var createdBackground: RunChildTasks? = null
        var createdGeneration: GenerationCatalogLeaf? = null
        var createdCommands: RunCommandTools? = null
        try {
            // No catalog lifecycle/setup lock is held across host code or external open.
            val authorization = when {
                authorizationFactory != null -> authorizationFactory.invoke(owner)
                else -> checkNotNull(initialAuthorization)
            }
            validateAuthorization(authorization)
            require(initialAuthorization == null || authorization === initialAuthorization) { "tool_run_authorization_mismatch" }
            check(!closed.get()) { "run_closed" }
            gui?.bind(owner, authorization)
            deviceResources?.bind(owner, authorization, capabilities)
            children?.bind(owner, capabilities, authorization)
            shizuku?.commands?.bind(owner, capabilities, authorization)
            platformAction?.bind(owner, capabilities, authorization)
            terminalLeaf?.bindOwner(owner)
            terminalJobs?.bind(owner, capabilities, authorization)
            mcp?.bind(owner, capabilities, authorization)
            liveMcp?.bind(owner, capabilities, authorization)
            val boundBrowserTools = browser?.bindOwner(owner, authorization)?.tools ?: emptyList()
            createdBackground = backgroundFactory?.let { factory ->
                createResource(TraceCode.CLEANUP_BACKGROUND) { factory(owner, capabilities, authorization) }
            }
            check(!closed.get()) { "run_closed" }
            createdGeneration = generationFactory?.let { factory ->
                createResource(TraceCode.CLEANUP_GENERATION) { GenerationCatalogLeaf(factory(owner, capabilities, authorization)) }
            }
            check(!closed.get()) { "run_closed" }
            createdCommands = commandFactory?.let { factory ->
                createResource(TraceCode.CLEANUP_FIXED_COMMAND) { factory(owner, authorization) }
            }
            ordinary = createResource(TraceCode.CLEANUP_ORDINARY) {
                ordinaryFactory?.invoke(owner, capabilities, authorization).orEmpty()
            }
            val publish = synchronized(closeLock) {
                commands = createdCommands
                // Retain late resources even after close so their physical drain is observed.
                background = createdBackground
                generation = createdGeneration
                if (closed.get()) false else {
                    browserTools = boundBrowserTools
                    boundAuthorization = authorization
                    this.owner = owner // Publish only the complete binding.
                    true
                }
            }
            check(publish) { "run_closed" }
        } catch (failure: Exception) {
            synchronized(closeLock) {
                background = createdBackground
                generation = createdGeneration
                commands = createdCommands
            }
            close()
            throw failure
        } finally {
            synchronized(closeLock) { binding = false }
            endCreation()
        }
    }

    private var publishedContext: app.daiyu.android.assistants.AssistantRunContext? = null
    @Volatile private var skillTools = emptyList<RegisteredTool>()
    @Volatile private var memoryTools = emptyList<RegisteredTool>()

    // The runner reads definitions once per model request. Dispatch keeps that same view even
    // if an editor commits while a provider is streaming a batch of calls.
    private fun refreshAssistantTools(bound: RunExecutionOwner, authorization: TaskAuthorization) {
        val next = liveAssistant?.current ?: memoryContext
        val previous = publishedContext
        val old = skills
        if (old == null || previous?.enabledSkillIds != next?.enabledSkillIds) {
            val fresh = capture(capabilities, authorization)
            val scope = if (old == null) fresh else try { old.refreshed(fresh) } finally { fresh.close() }
            try {
                val tools = ScopedSkillTools.create(scope, authorization)
                synchronized(closeLock) {
                    check(!closed.get()) { "run_closed" }
                    skills = scope
                    skillTools = tools
                }
            } catch (failure: Throwable) {
                scope.close()
                throw failure
            }
            old?.close()
        }
        if (next != null && (old == null || previous?.memoryReadPort !== next.memoryReadPort ||
                previous?.memoryWritePort !== next.memoryWritePort)) {
            memoryTools = ScopedAssistantMemoryTools.create(next) {
                synchronized(closeLock) { !closed.get() && owner === bound && boundAuthorization === authorization }
            }
        }
        publishedContext = next
    }

    override val definitions: List<app.daiyu.android.domain.ToolDefinition> get() {
        val catalog = initialized()
        if (liveAssistant != null) synchronized(setupLock) {
            check(!closed.get()) { "run_closed" }
            if (publishedContext !== liveAssistant.current)
                refreshAssistantTools(checkNotNull(owner), checkNotNull(boundAuthorization))
        }
        return catalog.definitions
    }

    private fun initialized(): CatalogModelBridge {
        var creating = false
        try {
            return synchronized(setupLock) {
                check(!closed.get()) { "run_closed" }
                bridge?.let { return@synchronized it }
                val bound = checkNotNull(owner) { "tool_owner_not_bound" }
                val authorization = checkNotNull(boundAuthorization) { "tool_owner_not_bound" }
                beginCreation(); creating = true
                refreshAssistantTools(bound, authorization)
                childTaskAccess?.tools()?.forEach { registry.register(it) }
                val retained = background
                if (retained == null) {
                    children?.let { registry.register(it.tool()) }
                } else {
                    registry.register(retained.tool(RunChildModels.TOOL_NAME, RunChildModels.CAPABILITY))
                    registry.register(retained.tool())
                    registry.register(retained.commandTool())
                }
                shizuku?.let { registry.register(it.commands.tool()) }
                platformAction?.tools()?.forEach { registry.register(it) }
                terminalLeaf?.registeredTools?.forEach { registry.register(it) }
                terminalJobs?.tools(capabilities)?.forEach { registry.register(it) }
                commands?.tools()?.forEach { registry.register(it) }
                browserTools.forEach { registry.register(it) }
                ordinary.filterNot { it is RunOrdinaryGenerationTools }.flatMap { it.tools }.forEach { registry.register(it) }
                gui?.let { GuiScreenToolFactory.create(it, screenImages).forEach { tool -> registry.register(tool) } }
                mcp?.registeredTools()?.forEach { registry.register(it) }
                generation?.registeredTools?.forEach { registry.register(it) }
                val snapshot = registry.snapshot().let { catalog -> allowedToolNames?.let(catalog::restrictedTo) ?: catalog }
                // Exact, short-lived screen confirmations never suspend through a user barrier.
                // A suspended receipt completes outside this catalog's final-result boundary.
                // Fail closed instead of allowing that completion to bypass the GUI Unknown fence.
                require(gui == null || snapshot.available(capabilities).none { it.effect == ToolEffect.USER_BARRIER }) {
                    "gui_user_barrier_not_supported"
                }
                val result = CatalogModelBridge(snapshot, capabilities, ledger, conversationId, runId, authorization) {
                    val additional = skillTools + memoryTools + liveMcp?.registeredTools().orEmpty() +
                        ordinary.filterIsInstance<RunOrdinaryGenerationTools>().flatMap { it.tools }
                    val latest = if (additional.isEmpty()) snapshot else snapshot.withAdditional(additional)
                    allowedToolNames?.let(latest::restrictedTo) ?: latest
                }
                result.bindOwner(bound)
                synchronized(closeLock) {
                    check(!closed.get()) { "run_closed" }
                    bridge = result
                }
                onCatalogReady?.invoke(bound, capabilities, authorization)
                result
            }
        } catch (failure: Exception) {
            if (creating) close()
            throw failure
        } finally { if (creating) endCreation() }
    }
    private fun <T> createResource(source: TraceCode, factory: () -> T): T = try { factory() }
    catch (failure: Exception) {
        // A throwing factory handed us no handle proving cleanup of any partial allocation.
        synchronized(closeLock) { recordCloseFailure(source, CleanupPhase.CREATE) }
        throw failure
    }
    private fun beginCreation() = synchronized(closeLock) {
        check(!closed.get()) { "run_closed" }
        activeCreations++
    }
    private fun endCreation() {
        synchronized(closeLock) { activeCreations-- }
        advanceClose()
    }
    override fun execute(invocation: ToolInvocation): String = error("whole_batch_dispatch_required")
    private fun validateOwner(message: Message) {
        require(message.conversationId == conversationId && message.runId == runId && message.role == Message.ASSISTANT_ROLE) {
            "tool_run_owner_mismatch"
        }
        require(checkNotNull(owner) { "tool_owner_not_bound" }.owns(message)) { "tool_run_owner_mismatch" }
    }
    override fun execute(message: Message, invocations: List<ToolInvocation>, cancelled: () -> Boolean): List<ToolDispatchResult> =
        if (!needsDispatchLock(invocations)) executeBatch(message, invocations, cancelled)
        else synchronized(commandDispatchLock) { executeBatch(message, invocations, cancelled) }

    private fun executeBatch(message: Message, invocations: List<ToolInvocation>, cancelled: () -> Boolean): List<ToolDispatchResult> {
        validateOwner(message)
        val batch = CatalogBatch(invocations.toList())
        // A closed catalog cannot open a leaf ticket: leaf revocation is already final.
        if (!beginDispatch()) return batch.invocations.map { ToolDispatchResult(it.id, DispatchOutcome.NotExecuted("run_closed")) }
        try {
            batch.blockedByUnknownMemoryWrite()?.let { return it }
            return checkNotNull(bridge) { "catalog_not_prepared" }.execute(message, batch.invocations) { closed.get() || cancelled() }
                .also(batch::finish)
        } catch (failure: Throwable) {
            batch.unconfirmed()
            throw failure
        } finally { endDispatch() }
    }
    override fun start(message: Message, invocations: List<ToolInvocation>, cancelled: () -> Boolean): ReceiptBatchStart =
        if (!needsDispatchLock(invocations)) startBatch(message, invocations, cancelled)
        else synchronized(commandDispatchLock) { startBatch(message, invocations, cancelled) }

    private fun startBatch(message: Message, invocations: List<ToolInvocation>, cancelled: () -> Boolean): ReceiptBatchStart {
        validateOwner(message)
        val batch = CatalogBatch(invocations.toList())
        if (!beginDispatch()) return ReceiptBatchStart.Completed(
            batch.invocations.map { ToolDispatchResult(it.id, DispatchOutcome.NotExecuted("run_closed")) })
        try {
            batch.blockedByUnknownMemoryWrite()?.let { return ReceiptBatchStart.Completed(it) }
            return checkNotNull(bridge) { "catalog_not_prepared" }.start(message, batch.invocations) { closed.get() || cancelled() }
                .also { result ->
                    when (result) {
                        is ReceiptBatchStart.Completed -> batch.finish(result.receipts)
                        // The central dispatcher only suspends a singleton USER_BARRIER.
                        is ReceiptBatchStart.Suspended -> Unit
                    }
                }
        } catch (failure: Throwable) {
            batch.unconfirmed()
            throw failure
        } finally { endDispatch() }
    }

    private inner class CatalogBatch(val invocations: List<ToolInvocation>) {
        // Do not reserve a new effect for a write that was never attempted.
        fun blockedByUnknownMemoryWrite(): List<ToolDispatchResult>? {
            if (!memoryWriteUnconfirmed || invocations.none { it.name in memoryMutations }) return null
            return invocations.map { call ->
                ToolDispatchResult(call.id, if (call.name in memoryMutations) DispatchOutcome.Unknown("unknown_effect_protected")
                    else DispatchOutcome.NotExecuted("batch_contains_unknown_replay"))
            }
        }
        private var finalForwarded = false
        fun finish(results: List<ToolDispatchResult>) {
            check(!finalForwarded) { "catalog_batch_already_finished" }
            finalForwarded = true // Consume before external feedback, even if feedback throws.
            observeOutcomes(invocations, results)
        }
        fun unconfirmed() {
            fenceUncertainTools(invocations.map { it.name }.toSet())
        }
    }
    private fun observeOutcomes(invocations: List<ToolInvocation>, results: List<ToolDispatchResult>) {
        check(invocations.map { it.id } == results.map { it.callId }) { "catalog_receipt_identity_mismatch" }
        val uncertain = mutableSetOf<String>()
        invocations.zip(results).forEach { (call, result) ->
            RuntimeDiagnostics.event(RuntimeDiagnostics.Stage.TOOL_EXECUTION,
                when (result.outcome) {
                    is DispatchOutcome.Confirmed -> RuntimeDiagnostics.Code.END
                    is DispatchOutcome.NotExecuted -> RuntimeDiagnostics.Code.REJECTED
                    is DispatchOutcome.Unknown -> {
                        uncertain += call.name
                        RuntimeDiagnostics.Code.UNKNOWN
                    }
                })
        }
        commands?.observeOutcomes(invocations.zip(results).filter { it.first.name == "terminal_exec" }.map { it.second })
        // Known original jobs retain their own completion fence; central/persistence uncertainty stays hard-fenced.
        fenceUncertainTools(uncertain - "terminal_exec")
    }

    private fun fenceUncertainTools(names: Set<String>) {
        if (names.isEmpty()) return
        if (names.any { it in memoryMutations }) memoryWriteUnconfirmed = true
        // Keep admission fences on affected stateful resources, not on unrelated tool families.
        ordinary.filterNot { it is RunOrdinaryGenerationTools }.forEach { scope ->
            if (scope.tools.any { it.definition.name in names }) scope.markUnknown()
        }
        if (RunGenerationTools.IMAGE_TOOL in names || RunGenerationTools.VIDEO_TOOL in names)
            ordinary.filterIsInstance<RunOrdinaryGenerationTools>().forEach { it.markUnknown() }
        if (RunTerminalTools.STEP_TOOL in names) terminalLeaf?.markUnknown()
        if (TerminalJobSession.START in names) terminalJobs?.markUnknown()
        if ("terminal_exec" in names) commands?.markUnknown()
        if ("screen" in names || "screen_action" in names) gui?.onCentralUnknown()
        if (names.any { it.startsWith("mcp_") && !it.startsWith("mcp_live_") }) mcp?.markUnknown()
        if (names.any { it.startsWith("mcp_live_") }) liveMcp?.close()
        if (RunShizukuCommands.TOOL_NAME in names) shizuku?.session?.markOutcomeUnknown("dispatcher_outcome_unknown")
        platformAction?.let { if (it.action.kind.toolName in names) it.markUnknown() }
    }
    private fun beginDispatch(): Boolean = synchronized(closeLock) {
        if (closed.get()) false else { activeDispatches++; true }
    }
    private fun endDispatch() {
        synchronized(closeLock) { activeDispatches-- }
        advanceClose()
    }
    // Fence publication under the same short lock as creation admission. Never wait for a factory,
    // capture, dispatch or drain callback on the UI/control thread.
    override fun close() {
        val resources = synchronized(closeLock) {
            closed.set(true)
            generation?.revokeAdmission()
            // Fence the terminal before stopping other resources; join is observed separately.
            claimStops(listOfNotNull(mcp, liveMcp, gui, browser, generation, terminalLeaf, terminalJobs, commands, shizuku, platformAction, background, children, deviceResources, skills, referenceReader) + ordinary)
        }
        browser?.revoke()
        stopClaimed(resources)
    }
    // Claim under closeLock before stop(), which can throw after taking effect.
    private fun claimStops(resources: List<AutoCloseable>): List<AutoCloseable> =
        resources.filter { stopped.add(it) }.also { pendingStops += it.size }

    private fun stopResources(resources: List<AutoCloseable>) =
        stopClaimed(synchronized(closeLock) { claimStops(resources) })

    private fun stopClaimed(resources: List<AutoCloseable>) {
        resources.forEach { resource ->
            try { closeResource(resource) }
            catch (_: Exception) {
                synchronized(closeLock) {
                    failedStops.add(resource)
                    recordCloseFailure(cleanupSource(resource), CleanupPhase.STOP)
                }
            } finally { synchronized(closeLock) { pendingStops-- } }
        }
        advanceClose()
    }
    private fun cleanupSource(resource: AutoCloseable): TraceCode = when {
        resource === gui -> TraceCode.CLEANUP_GUI
        resource === liveMcp -> TraceCode.CLEANUP_LIVE_MCP
        resource === mcp -> TraceCode.CLEANUP_MCP
        resource === children -> TraceCode.CLEANUP_CHILD_MODELS
        resource === deviceResources -> TraceCode.CLEANUP_DEVICE
        resource === platformAction -> TraceCode.CLEANUP_PLATFORM_ACTION
        resource === shizuku -> TraceCode.CLEANUP_SHIZUKU
        resource === terminalLeaf -> TraceCode.CLEANUP_TERMINAL
        resource === terminalJobs -> TraceCode.CLEANUP_TERMINAL_JOB
        resource === browser -> TraceCode.CLEANUP_BROWSER
        resource === skills -> TraceCode.CLEANUP_SKILL
        resource === referenceReader -> TraceCode.CLEANUP_REFERENCE
        resource is RunCommandTools -> TraceCode.CLEANUP_FIXED_COMMAND
        resource is GenerationCatalogLeaf -> TraceCode.CLEANUP_GENERATION
        resource is RunChildTasks -> TraceCode.CLEANUP_BACKGROUND
        resource is RunOrdinaryGuiTools -> TraceCode.CLEANUP_GUI
        resource is RunOrdinaryBrowserTools -> TraceCode.CLEANUP_BROWSER
        resource is RunOrdinaryJobTools -> TraceCode.CLEANUP_TERMINAL_JOB
        resource is RunOrdinaryGenerationTools -> TraceCode.CLEANUP_GENERATION
        resource is RunOrdinaryPlatformTools -> TraceCode.CLEANUP_PLATFORM_ACTION
        resource is RunOrdinaryShizukuTools -> TraceCode.CLEANUP_SHIZUKU
        resource is RunOwnedToolScope -> TraceCode.CLEANUP_ORDINARY
        else -> TraceCode.CLEANUP_OTHER
    }

    // Called under closeLock. Record only fixed categories, never the result's reason or exception.
    private fun recordCloseFailure(source: TraceCode, phase: CleanupPhase, reason: String = "catalog_close_unconfirmed") {
        if (closeFailure != null) return
        closeFailure = RunCatalogCloseResult.Unknown(reason)
        val diagnosticSource = if (source == TraceCode.CLEANUP_GUI && reason == "virtual_screen_cleanup_unknown")
            TraceCode.CLEANUP_VIRTUAL_DISPLAY else source
        RuntimeDiagnostics.event(RuntimeDiagnostics.Stage.RUN_CLEANUP, diagnosticSource, count = phase.traceValue)
    }
    internal fun revokeChildren() { background?.revoke() }

    private fun localDrainReadyLocked(): Boolean =
        closed.get() && observingClose && observationsStarted && !registeringObservations &&
            activeCreations == 0 && activeDispatches == 0 && pendingStops == 0 &&
            remainingObservations == 0 && closeFailure == null

    /** Legacy callback means DRAINED only. External bindings must use closeWithResult instead. */
    internal fun closeWhenIdle(onClosed: () -> Unit) = closeWithResult {
        if (it == RunCatalogCloseResult.Drained) onClosed()
    }

    /** One terminal observation, cached for later callers; Unknown is never retried or treated as drained. */
    internal fun closeWithResult(onClosed: (RunCatalogCloseResult) -> Unit) {
        synchronized(closeLock) {
            closeObservers.add(onClosed)
            observingClose = true
        }
        close()
    }
    private fun advanceClose() {
        val begin = synchronized(closeLock) {
            // The terminal leaf's own dispatcher is not used by this catalog. Its worker join
            // must therefore start only after OUR final receipt persistence/observation settles.
            if (!closed.get() || !observingClose || observationsStarted || activeCreations != 0 || pendingStops != 0 ||
                activeDispatches != 0) false
            else {
                observationsStarted = true
                registeringObservations = true
                remainingObservations = 12 + ordinary.size
                true
            }
        }
        if (begin) {
            ordinary.forEach { scope -> observeResourceClose(scope, scope::observeClose) }
            // Independent registrations: one broken resource must not suppress another's drain.
            observeResourceClose(gui) { done ->
                if (gui == null) done(RunCatalogCloseResult.Drained)
                else observeGuiClose(gui, done)
            }
            observeResourceClose(liveMcp) { done ->
                if (liveMcp == null) done(RunCatalogCloseResult.Drained)
                else liveMcp.observeDrained { done(RunCatalogCloseResult.Drained) }
            }
            observeResourceClose(mcp) { done ->
                if (mcp == null) done(RunCatalogCloseResult.Drained)
                else mcp.observeDrained { done(RunCatalogCloseResult.Drained) }
            }
            observeResourceClose(children) { done ->
                if (children == null) done(RunCatalogCloseResult.Drained)
                else children.closeWhenIdle { done(RunCatalogCloseResult.Drained) }
            }
            observeResourceClose(deviceResources) { done ->
                if (deviceResources == null) done(RunCatalogCloseResult.Drained)
                else deviceResources.closeWhenIdle { done(RunCatalogCloseResult.Drained) }
            }
            observeResourceClose(platformAction) { done ->
                if (platformAction == null) done(RunCatalogCloseResult.Drained)
                else platformAction.observeClose(done)
            }
            observeResourceClose(shizuku) { done ->
                if (shizuku == null) done(RunCatalogCloseResult.Drained)
                else shizuku.session.closeWithResult { result ->
                    done(when (result) {
                        ShizukuCloseResult.Drained -> RunCatalogCloseResult.Drained
                        is ShizukuCloseResult.Unknown -> RunCatalogCloseResult.Unknown(result.reason)
                    })
                }
            }
            observeResourceClose(terminalLeaf) { done ->
                if (terminalLeaf == null) done(RunCatalogCloseResult.Drained)
                else terminalLeaf.observeClose(done)
            }
            observeResourceClose(commands) { done ->
                if (commands == null) done(RunCatalogCloseResult.Drained)
                else commands!!.observeClose(done)
            }
            observeResourceClose(terminalJobs) { done ->
                if (terminalJobs == null) done(RunCatalogCloseResult.Drained)
                else terminalJobs.observeClose(done)
            }
            observeResourceClose(browser) { done ->
                if (browser == null) done(RunCatalogCloseResult.Drained)
                else observeBrowserClose(browser, done)
            }
            observeResourceClose(generation) { done ->
                if (generation == null) done(RunCatalogCloseResult.Drained)
                else generation!!.observeClose(done)
            }
            synchronized(closeLock) { registeringObservations = false }
        }
        notifyClosed()
    }
    private fun observeResourceClose(resource: AutoCloseable?, action: ((RunCatalogCloseResult) -> Unit) -> Unit) {
        val source = if (resource == null) TraceCode.CLEANUP_OTHER else cleanupSource(resource)
        val delivered = AtomicBoolean(false)
        val done: (RunCatalogCloseResult) -> Unit = { result ->
            if (delivered.compareAndSet(false, true)) {
                synchronized(closeLock) {
                    if (result is RunCatalogCloseResult.Unknown) recordCloseFailure(source, CleanupPhase.OBSERVED, result.reason)
                    remainingObservations--
                }
                notifyClosed()
            }
        }
        if (synchronized(closeLock) { resource != null && resource in failedStops }) {
            done(RunCatalogCloseResult.Unknown("catalog_close_unconfirmed"))
            return
        }
        try { action(done) }
        catch (_: Exception) {
            // Also covers a registration that calls back synchronously and then throws.
            synchronized(closeLock) { recordCloseFailure(source, CleanupPhase.REGISTER_OBSERVER) }
            done(RunCatalogCloseResult.Unknown("catalog_close_unconfirmed"))
        }
    }
    private var workspaceReleaseStarted = false
    private var workspaceReleaseFinished = false
    private fun notifyClosed() {
        val release = synchronized(closeLock) {
            if (localDrainReadyLocked() &&
                workspacePin != null && !workspaceReleaseStarted) {
                workspaceReleaseStarted = true
                true
            } else false
        }
        if (release) {
            val failure = runCatching { workspacePin?.close() }.exceptionOrNull()
            synchronized(closeLock) {
                workspaceReleaseFinished = true
                if (failure != null) recordCloseFailure(TraceCode.CLEANUP_WORKSPACE, CleanupPhase.RELEASE, "workspace_close_unconfirmed")
            }
        }
        val notification = synchronized(closeLock) {
            if (closeResult == null && observationsStarted && !registeringObservations &&
                activeCreations == 0 && pendingStops == 0 && activeDispatches == 0 &&
                (closeFailure != null || (remainingObservations == 0 &&
                    (workspacePin == null || workspaceReleaseFinished)))) {
                closeResult = closeFailure ?: RunCatalogCloseResult.Drained
            }
            val result = closeResult ?: return
            val callbacks = closeObservers.toList()
            closeObservers.clear()
            result to callbacks
        }
        // No lifecycle/setup lock is held; reentrant close/observation is safe.
        notification.second.forEach { callback -> runCatching { callback(notification.first) } }
    }
}

/** A close request or consumer timeout is not a GUI release receipt. Pending captures and
 * attached overlays retain the real lease. Unknown keeps the parent's retention record pinned. */
internal fun observeGuiDrain(session: GuiRunSession, complete: (RunCatalogCloseResult) -> Unit) {
    val deadline = android.os.SystemClock.uptimeMillis() + 30_000L
    val handler = android.os.Handler(android.os.Looper.getMainLooper())
    val observe = object : Runnable {
        override fun run() {
            when {
                session.releaseConfirmed -> complete(RunCatalogCloseResult.Drained)
                android.os.SystemClock.uptimeMillis() >= deadline ->
                    complete(RunCatalogCloseResult.Unknown("gui_close_unconfirmed"))
                !handler.postDelayed(this, 50L) ->
                    complete(RunCatalogCloseResult.Unknown("gui_close_observation_unavailable"))
            }
        }
    }
    observe.run()
}

/** Native browser close is nonblocking; retain its owner until observed, not merely requested. */
internal fun observeBrowserDrain(browser: CatalogBrowserBinding, complete: (RunCatalogCloseResult) -> Unit) {
    val deadline = android.os.SystemClock.uptimeMillis() + 30_000L
    val handler = android.os.Handler(android.os.Looper.getMainLooper())
    val observe = object : Runnable {
        override fun run() {
            val result = try { browser.closeResult() } catch (_: Exception) {
                RunCatalogCloseResult.Unknown("browser_close_observation_failed")
            }
            when {
                result != null -> complete(result)
                android.os.SystemClock.uptimeMillis() >= deadline ->
                    complete(RunCatalogCloseResult.Unknown("browser_close_timeout"))
                !handler.postDelayed(this, 50L) ->
                    complete(RunCatalogCloseResult.Unknown("browser_close_observation_unavailable"))
            }
        }
    }
    observe.run()
}
