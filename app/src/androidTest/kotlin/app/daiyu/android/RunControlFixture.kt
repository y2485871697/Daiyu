package app.daiyu.android

import android.app.Application
import android.content.Context
import android.test.InstrumentationTestCase
import app.daiyu.android.balance.*
import app.daiyu.android.domain.*
import app.daiyu.android.shizuku.ShizukuAuthorization
import app.daiyu.android.storage.*
import app.daiyu.android.tasksurface.*
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@Suppress("DEPRECATION")
internal class RunControlFixture(base:Context,
    onSession: ((app.daiyu.android.model.ProviderSnapshot, app.daiyu.android.assistants.AssistantRunContext,
        app.daiyu.android.model.sessiongateway.SessionGatewayContext) -> Unit)? = null,
    mcpTransport: (app.daiyu.android.mcp.McpServer) -> app.daiyu.android.mcp.McpHttpSession = { app.daiyu.android.mcp.McpHttpSession(it) },
    beforeOpen: (List<Message>) -> Unit = {},
    filesRoot: java.io.File? = null,
    providerBalanceHost: ProviderBalanceRuntimeHost? = null,
    beforeController: (ConversationDatabase, android.content.SharedPreferences) -> Unit = { _, _ -> },
    modelFactory: ((ModelSettings) -> ModelPort)? = null,
    beforeModel: () -> Unit = {},
    initialSettings: ModelSettings = ModelSettings("https://example.invalid","run-control","synthetic-key",false),
    acceptFixtureImages: Boolean = false,
    afterSendRowsWritten: () -> Unit = {},
    contextManagementFactory: ((Context, app.daiyu.android.context.ContextService) -> app.daiyu.android.context.ContextManagementBackend)? = null,
    contextPreparationFactory: (Context, app.daiyu.android.context.ContextService) -> app.daiyu.android.context.ContextPreparationCoordinator =
        app.daiyu.android.context.ProductionContextPreparation::create,
) : AutoCloseable {
    private class FixtureApplication(base:Context):Application() {
        init {attachBaseContext(base)}
        override fun getApplicationContext(): Context = this
    }
    private val fixtureId = UUID.randomUUID().toString()
    private val filesRoot = (filesRoot ?: java.io.File(base.cacheDir, "run-control-files-$fixtureId")).apply { check(mkdirs()) }
    val application:Application=FixtureApplication(object : android.content.ContextWrapper(
        testContext(base,"run-control-$fixtureId-")) {
        override fun getFilesDir() = this@RunControlFixture.filesRoot
    })
    private val shizukuAuthorization = ShizukuAuthorization(application)
    private val ownedBalanceHost = if (providerBalanceHost == null) ProviderBalanceRuntimeHost(
        draftQuery = BalanceQuery { error("Unexpected fixture balance request") },
        factory = { BalanceRuntime(
            ProviderBalanceStore(object : BalancePersistence {
                private var bytes: ByteArray? = null
                override fun read() = bytes?.clone()
                override fun write(record: ByteArray?) { bytes = record?.clone() }
            }), BalanceQuery { error("Unexpected fixture balance request") }) }) else null
    val database=ConversationDatabase(application, afterSendRowsWritten)
    private val alias="app.daiyu.android.test.run-control.${UUID.randomUUID()}"
    val settings=ModelSettingsStore(application,alias)
    internal val diagnosticsFile = java.io.File(application.cacheDir, "run-control-diagnostics-$alias/state.json")
    internal val diagnostics = app.daiyu.android.diagnostics.DiagnosticLogStore(diagnosticsFile)
    // Never use AndroidTaskSurfaceStore here: UI fixtures must not read or change user preference.
    val taskSurfaces = isolatedTaskSurfaceStore(TaskSurfacePreference.FOREGROUND)
    val opens=AtomicInteger()
    private val sessions=mutableListOf<Session>()
    private val queued=java.util.ArrayDeque<Session>()
    val histories=mutableListOf<List<Message>>()
    val controller:ChatController
    init {
        settings.save(initialSettings)
        val factory: (ModelSettings) -> ModelPort = {
            // Test-only gate in real preparation, before the SQLite receipt or model open.
            beforeModel()
            modelFactory?.invoke(it) ?: object : CatalogFixturePort {
                override fun open(history: List<Message>): ModelSession {
                    beforeOpen(history)
                    opens.incrementAndGet()
                    return synchronized(queued) { histories.add(history); checkNotNull(queued.pollFirst()) }
                }
                override fun open(history: List<Message>, definitions: List<ToolDefinition>, images: ModelImagePlan): ModelSession {
                    check(acceptFixtureImages && images is app.daiyu.android.model.images.FrozenMessageImagePlan && images.hasImages)
                    return open(history)
                }
            }
        }
        beforeController(database, application.getSharedPreferences("conversation-ui", 0))
        controller=ChatController(application,database,settings,application.getSharedPreferences("conversation-ui",0),factory,
            mcpTransport = mcpTransport, taskSurfaceStore = taskSurfaces,
            // Native image sends otherwise select the controller's real image transport, not model(...).
            sessionModel = if (onSession == null && !acceptFixtureImages) null else { provider, assistant, session ->
                onSession?.invoke(provider, assistant, session); factory(provider.asModelSettings())
            }, diagnostics = diagnostics, providerBalanceHost = { checkNotNull(providerBalanceHost ?: ownedBalanceHost) },
            contextManagementFactory = contextManagementFactory,
            shizukuAuthorizationOverride = shizukuAuthorization, contextPreparationFactory = contextPreparationFactory)
    }
    class Session(val text:String,held:Boolean,private val holdSeconds:Long=10,
        private val releaseOnCancel:Boolean=true, private val failure: ModelFailure? = null) : ModelSession {
        val entered=CountDownLatch(1)
        val release=CountDownLatch(if(held) 1 else 0)
        val cancelled=CountDownLatch(1)
        val sink=AtomicReference<((ModelEvent)->Unit)?>()
        override fun next(outputs:List<ToolOutput>,sink:(ModelEvent)->Unit) {
            this.sink.set(sink);entered.countDown()
            check(release.await(holdSeconds,TimeUnit.SECONDS))
            sink(ModelEvent.TextDelta("body",text))
            failure?.let { throw ModelRequestException(it) }
        }
        override fun cancel() {cancelled.countDown();if(releaseOnCancel) release.countDown()}
    }
    fun session(text:String="answer",held:Boolean=true,holdSeconds:Long=10,
        releaseOnCancel:Boolean=true, failure: ModelFailure? = null)=Session(text,held,holdSeconds,releaseOnCancel,failure).also {
        synchronized(queued) {sessions.add(it);queued.addLast(it)}
    }
    override fun close() {
        check(android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) { "fixture_cleanup_requires_worker" }
        synchronized(queued) {sessions.forEach {it.release.countDown()}}
        if (diagnosticsFile.exists()) diagnostics.setEnabled(false)
        controller.stop();controller.close()
        shizukuAuthorization.close()
        ownedBalanceHost?.close()
        diagnosticsFile.parentFile?.deleteRecursively()
        application.getSharedPreferences("model-settings",0).edit().clear().commit()
        application.getSharedPreferences("conversation-ui",0).edit().clear().commit()
        check(filesRoot.deleteRecursively())
        database.runtimeLockFile.delete()
        application.deleteDatabase("conversations.db")
        val keys=java.security.KeyStore.getInstance("AndroidKeyStore").apply {load(null)}
        java.util.Collections.list(keys.aliases()).filter {it==alias || it.startsWith("$alias.")}.forEach {keys.deleteEntry(it)}
    }
}

@Suppress("DEPRECATION")
internal fun InstrumentationTestCase.controlMain(work:()->Unit) {
    val problem=AtomicReference<Throwable?>()
    instrumentation.runOnMainSync {try {work()} catch(t:Throwable) {problem.set(t)}}
    problem.get()?.let {throw it}
}
@Suppress("DEPRECATION")
internal fun InstrumentationTestCase.awaitControl(description:String,predicate:()->Boolean) {
    val deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(30)
    var done=false
    while(!done && System.nanoTime()<deadline) {
        controlMain {done=predicate()}
        if(!done) Thread.sleep(10)
    }
    junit.framework.Assert.assertTrue(description,done)
}

/** Instrumentation access to the live, conversation-keyed Controller registry. */
@Suppress("UNCHECKED_CAST")
internal fun ChatController.fixtureMainRuns(): MutableMap<ConversationId, Any> =
    ChatController::class.java.getDeclaredField("mainRuns").apply { isAccessible = true }
        .get(this) as MutableMap<ConversationId, Any>

internal fun ChatController.fixtureRun(conversation: ConversationId? = null): Any? = synchronized(this) {
    val runs = fixtureMainRuns()
    if (conversation == null) runs.values.singleOrNull() else runs[conversation]
}

internal fun ChatController.fixtureRunTools(conversation: ConversationId? = null): Any =
    checkNotNull(fixtureRun(conversation)).let { run ->
        run.javaClass.getDeclaredField("tools").apply { isAccessible = true }.get(run)
    }

/** Feed the normal active-presentation gate without launching a provider or changing storage. */
@Suppress("UNCHECKED_CAST")
internal fun ChatController.fixtureGatePresentation(message: Message?): Unit = synchronized(this) {
    check(fixtureMainRuns().isEmpty())
    val presentations = ChatController::class.java.getDeclaredField("failedPresentation")
        .apply { isAccessible = true }.get(this) as MutableMap<ConversationId, Message>
    presentations.clear()
    if (message != null) presentations[message.conversationId] = message
}
