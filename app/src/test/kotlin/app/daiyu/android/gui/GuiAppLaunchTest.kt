package app.daiyu.android.gui

import app.daiyu.android.diagnostics.RuntimeDiagnostics.TreeLimit
import app.daiyu.android.diagnostics.RuntimeDiagnostics
import app.daiyu.android.integration.tools.RunCatalogCloseResult
import android.content.ComponentName
import android.content.Intent
import android.os.Looper
import android.graphics.Bitmap
import android.graphics.Rect
import android.view.accessibility.AccessibilityWindowInfo
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter
import org.json.JSONObject
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import app.daiyu.android.RunScreenLocation
import app.daiyu.android.domain.*
import app.daiyu.android.domain.runtime.RunExecutionOwner
import app.daiyu.android.domain.runtime.ReceiptBatchToolExecutor
import app.daiyu.android.domain.runtime.RunnerOptions
import app.daiyu.android.domain.tools.*
import app.daiyu.android.integration.tools.RunOrdinaryGuiTools
import app.daiyu.android.tasksurface.*
import app.daiyu.android.virtualscreen.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowAccessibilityNodeInfo
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], shadows = [GuiAppLaunchTest.CopyingWindowNodeShadow::class])
@LooperMode(LooperMode.Mode.PAUSED)
class GuiAppLaunchTest {
    @get:org.junit.Rule val liveOwners = app.daiyu.android.integration.tools.LiveRunnerOwners()
    @Implements(AccessibilityNodeInfo::class)
    class CopyingWindowNodeShadow : ShadowAccessibilityNodeInfo() {
        @Implementation
        public override fun getWindow(): AccessibilityWindowInfo? =
            super.getWindow()?.let { AccessibilityWindowInfo.obtain(it) }
    }

    private lateinit var service: GuiAccessibilityService
    private lateinit var originalAccess: GuiRuntimeAccess
    private lateinit var platform: Platform
    private val scopes = mutableListOf<RunOrdinaryGuiTools>()
    private val target = "com.eg.android.AlipayGphone"

    private class Platform : GuiRuntimeAccess {
        var enabled = true
        var unlocked = true
        var rootReads = 0
        var resolutions = 0
        var launches = 0
        var nodeActions = 0
        var launchable = true
        var resolvedPackage: String? = null
        var beforeResolve: (() -> Unit)? = null
        var failure: Exception? = null
        var delivered: Intent? = null
        override fun enabled(current: GuiAccessibilityService) = enabled
        override fun unlocked(current: GuiAccessibilityService) = unlocked
        var windowReads = 0
        var listedWindows: (() -> List<AccessibilityWindowInfo>)? = null
        override fun windows(current: GuiAccessibilityService): List<AccessibilityWindowInfo> {
            windowReads++
            return listedWindows?.invoke().orEmpty()
        }
        var rootPackage: String? = null
        var rootWindowType = AccessibilityWindowInfo.TYPE_APPLICATION
        override fun root(current: GuiAccessibilityService): AccessibilityNodeInfo? {
            rootReads++
            val pkg = rootPackage ?: return null
            val window = AccessibilityWindowInfo.obtain()
            ReflectionHelpers.callInstanceMethod<Unit>(window, "setId", ClassParameter.from(Int::class.javaPrimitiveType!!, 7 + launches))
            ReflectionHelpers.callInstanceMethod<Unit>(window, "setType", ClassParameter.from(Int::class.javaPrimitiveType!!, rootWindowType))
            ReflectionHelpers.callInstanceMethod<Unit>(window, "setActive", ClassParameter.from(Boolean::class.javaPrimitiveType!!, true))
            ReflectionHelpers.callInstanceMethod<Unit>(window, "setDisplayId", ClassParameter.from(Int::class.javaPrimitiveType!!, 0))
            return AccessibilityNodeInfo.obtain().apply {
                packageName = pkg; className = "View"; text = "application"
                isEnabled = true; isVisibleToUser = true; isClickable = true
                setBoundsInScreen(Rect(0, 0, 100, 100))
                ReflectionHelpers.setField(this, "mWindowId", 7 + launches)
                shadowOf(this).setAccessibilityWindowInfo(window)
                shadowOf(this).setRefreshReturnValue(true)
                shadowOf(this).setOnPerformActionListener { _, _ -> nodeActions++; true }
            }
        }
        override fun launchIntent(current: GuiAccessibilityService, packageName: String): Intent? {
            resolutions++
            beforeResolve?.invoke()
            return if (!launchable) null else Intent(Intent.ACTION_MAIN)
                .setComponent(ComponentName(resolvedPackage ?: packageName, "$packageName.MainActivity"))
        }
        override fun startActivity(current: GuiAccessibilityService, intent: Intent) {
            launches++
            failure?.let { throw it }
            delivered = Intent(intent)
            rootPackage = intent.component!!.packageName
        }
        var visual: GuiVisualWindow? = null
        var visualReads = 0
        var gestures = 0
        var ownContentBeforeVisual = false
        override fun visualWindow(current: GuiAccessibilityService, completed: (GuiVisualWindow?) -> Unit) {
            visualReads++
            if (ownContentBeforeVisual) GuiRuntime.main.post {
                val event = android.view.accessibility.AccessibilityEvent.obtain(
                    android.view.accessibility.AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED).apply { packageName = current.packageName }
                try { current.onAccessibilityEvent(event); completed(visual) } finally { event.recycle() }
            } else completed(visual)
        }
        override fun gesture(current: GuiAccessibilityService, gesture: GuiGesture, completed: (Boolean) -> Unit): Boolean {
            gestures++; completed(true); return true
        }
        var captures = 0
        var holdCapture = false
        var heldFailure: ((Int) -> Unit)? = null
        override fun capture(current: GuiAccessibilityService, success: (GuiCaptureFrame) -> Unit, failure: (Int) -> Unit) {
            captures++
            if (holdCapture) { heldFailure = failure; return }
            success(object : GuiCaptureFrame {
                override fun encode(observationId: String) = GuiResult.Value(GuiScreenshot(observationId, 1, 1, byteArrayOf(1)))
                override fun dispose(request: GuiCaptureRequest<GuiScreenshot>) { request.resourcesDisposed() }
            })
        }
    }

    @Before fun setUp() {
        originalAccess = GuiRuntime.access
        platform = Platform()
        GuiRuntime.access = platform
        service = Robolectric.buildService(GuiAccessibilityService::class.java).create().get()
        GuiRuntime.connected(service)
    }
    @After fun tearDown() {
        scopes.forEach { it.close() }
        shadowOf(Looper.getMainLooper()).idle()
        GuiRuntime.disconnected(service)
        GuiRuntime.access = originalAccess
    }

    private fun owner(): RunExecutionOwner =
        liveOwners.issue(Message(MessageId("a"), ConversationId("c"),
            RunId("r"), Message.ASSISTANT_ROLE, emptyList(), RunStatus.RUNNING))
    private inner class Fixture(preference: TaskSurfacePreference = TaskSurfacePreference.FOREGROUND,
        answer: TaskSurface? = TaskSurface.FOREGROUND, screen: VirtualScreenSession? = null) {
        val owner = owner()
        val auth = TaskAuthorization("s", "r", emptySet())
        var questions = 0
        val location = RunScreenLocation(owner, TaskSurfaceStore(object : TaskSurfacePersistence {
            override fun read() = "task-surface-v1\n${preference.name}\n"
            override fun write(record: String) = error("launch must not change the saved preference")
        }), service.packageName, { true }) { questions++; it.answer(answer) }
        val scope = RunOrdinaryGuiTools(owner, auth, location, virtual = screen).also { scopes += it }
        val dispatcher = ToolDispatcher(ToolRegistry().apply { scope.tools.forEach(::register) }.snapshot(),
            SessionCapabilities("s", setOf(GuiScreenToolFactory.CAPABILITY)), ToolLedger(InMemoryToolLedgerStore()))
        fun callTool(name: String, arguments: String, id: String): DispatchOutcome = worker {
            dispatcher.dispatchOwned(auth, listOf(ToolInvocation(ToolCallId(id), name, arguments)), owner) { false }.single().outcome
        }
        fun call(id: String = "launch", task: TaskAuthorization = auth, token: RunExecutionOwner = owner,
            cancelled: () -> Boolean = { false }): DispatchOutcome = worker {
            dispatcher.dispatchOwned(task, listOf(ToolInvocation(ToolCallId(id), "launch_app",
                "{\"package_name\":\"$target\"}")), token, cancelled).single().outcome
        }
    }
    private inner class External : ScreenBackend {
        val calls = mutableListOf<String>()
        var active = false
        var currentSession = "own"
        var controller = "client"
        var paired = false
        var retainPip = false
        var generation = 1L
        var remaining = 300_000L
        var waits = 0
        var returned = false
        private val token get() = if (generation == 1L) "private" else "renewed"
        var preview: () -> String = { "unavailable" }
        var taken = false
        var lost = false
        var launchFailure: String? = null
        var node: String? = null
        val closed = java.util.concurrent.CountDownLatch(1)
        val modes = mutableListOf<String>()
        var picturePackage = target
        var pictureSession = "own"
        var denyPicture = false
        var truncation: String? = null
        var failAt: String? = null
        var components = listOf("$target/.Main")
        override fun connect() {
            calls += "connect"
            if (failAt == "connect") throw java.net.ConnectException("private-endpoint")
        }
        override fun abort() {}
        override fun cleanup() {}
        override fun redact(text: String) = text
        override fun close() { closed.countDown() }
        override fun call(name: String, args: JSONObject, purpose: String, mutation: Boolean): ScreenReply {
            calls += name
            if (name == failAt) throw java.net.SocketTimeoutException("private-response")
            val result = JSONObject().put("ok", true)
            if (name !in listOf("get_status", "acquire_control")) assertEquals(token, args.getString("lease_token"))
            when (name) {
                "acquire_control" -> result.put("lease_token", token).put("client_id", "client").put("generation", generation)
                "list_apps" -> result.put("applications", org.json.JSONArray().apply {
                    components.forEach { component -> put(JSONObject().put("package", target).put("component", component)) }
                })
                "create_screen" -> {
                    if (paired) assertTrue(args.getBoolean("pip_handoff"))
                    else assertEquals(setOf("lease_token"), args.keys().asSequence().toSet())
                    if (args.has("resume_session")) {
                        assertTrue(active && retainPip)
                        assertEquals(currentSession, args.getString("resume_session"))
                        result.put("resumed", true)
                    } else assertFalse(active)
                    active = true
                    result.put("display_id", 7).put("session_id", "own")
                }
                "get_status" -> {
                    result.put("lease_remaining_ms", remaining)
                    if (paired) {
                        if (args.has("wait_phone_session")) {
                            assertEquals("own", args.getString("wait_phone_session"))
                            assertEquals("phone", controller)
                            waits++
                            if (returned) { controller = "client"; generation++ }
                        }
                        result.put("pip_handoff_v1", true).put("retain_pip_v1", retainPip).put("control_generation", generation)
                            .put("handoff_state", if (controller == "phone") "phone" else "remote")
                    }
                    if (active) result.put("preview_status", preview()).put("display_id", 7).put("session_id", currentSession)
                    result.put("controller", controller)
                }
                "close_screen" -> fail("Task cleanup must never close a display")
                "observe" -> if (taken) result.put("ok", false).put("code", "LEASE_REQUIRED") else
                    result.put("session_id", "own").put("observation_id", "upstream").put("package", target)
                        .put("width", 1080).put("height", 2400).put("nodes", org.json.JSONArray().put(JSONObject().put("id", "remote:123")))
                "tap_at" -> assertEquals("photo-upstream", args.getString("observation_id"))
                "node_action" -> { node = args.getString("node_id"); assertEquals("upstream", args.getString("observation_id")) }
                "launch_app" -> {
                    if (lost) throw java.io.IOException()
                    launchFailure?.let { result.put("ok", false).put("code", it) }
                }
            }
            if (name == "observe") {
                modes += args.getString("mode")
                result.put("width", 8).put("height", 16).put("rotation", 0).put("generation", generation)
            }
            if (name == "observe") truncation?.let {
                result.put("truncated", true).put("truncation_reasons", org.json.JSONArray().put(it))
                    .put("node_count", 80).put("time_budget_ms", 1500)
            }
            if (name == "observe" && !taken && args.getString("mode") == "both") {
                if (denyPicture) return ScreenReply(result.put("ok",false).put("code","LEASE_REQUIRED"))
                result.put("observation_id", "photo-upstream").put("package", picturePackage).put("session_id", pictureSession)
                val bitmap = Bitmap.createBitmap(8, 16, Bitmap.Config.ARGB_8888)
                val bytes = java.io.ByteArrayOutputStream()
                try { check(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, bytes)) }
                finally { bitmap.recycle() }
                result.put("width", 8).put("height", 16).put("image_width", 8).put("image_height", 16)
                return ScreenReply(result, java.util.Base64.getEncoder().encodeToString(bytes.toByteArray()))
            }
            return ScreenReply(result)
        }
        fun session(chat: String? = null) = VirtualScreenSession(this, { true }, service.packageName, chat?.let { it to "config" })
    }
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    @Test fun externalScreenAllowsExplicitScreenshotsWithoutPhysicalCapture() {
        val external = External()
        val f = Fixture(TaskSurfacePreference.BACKGROUND, screen = external.session())
        assertTrue(f.call() is DispatchOutcome.Confirmed)
        val shot = f.callTool("screen", """{"operation":"screenshot"}""", "shot") as DispatchOutcome.Confirmed
        val data = JSONObject(shot.payload)
        assertTrue(data.getString("capture_id").isNotBlank())
        assertEquals("image/png", data.getString("mime_type"))
        assertEquals(0, platform.captures)
    }
    @Test fun virtualCleanupKeepsBothFailureStagesPrivateAndNeverReplays() {
        RuntimeDiagnostics.install(java.nio.file.Files.createTempDirectory("virtual-cleanup").toFile())
        val wasEnabled = RuntimeDiagnostics.enabled
        RuntimeDiagnostics.clear()
        RuntimeDiagnostics.enabled = true
        try {
            fun checkClose(releaseFails: Boolean, deleteFails: Boolean) {
                RuntimeDiagnostics.clear()
                val external = External().apply { if (releaseFails) failAt = "release_control" }
                var closes = 0
                val backend = object : ScreenBackend by external {
                    override val cleanupHttp = ScreenCleanupHttp().apply {
                        response(false, false, 200, System.nanoTime() - TimeUnit.MINUTES.toNanos(6))
                    }
                    override fun close() {
                        closes++
                        if (!releaseFails) cleanupHttp.response(true, false, 200)
                        cleanupHttp.response(true, true, if (deleteFails) 404 else 204)
                        if (deleteFails) error("private-close-canary")
                    }
                }
                val session = VirtualScreenSession(backend, { true }, service.packageName)
                assertTrue(session.execute({ true }) { "ready" } is ExecutionReceipt.Confirmed)
                val result = java.util.concurrent.CompletableFuture<RunCatalogCloseResult>()
                session.observeClose { result.complete(it) }
                session.close(); session.close()
                val failed = releaseFails || deleteFails
                assertEquals(if (failed) RunCatalogCloseResult.Unknown("virtual_screen_cleanup_unknown")
                    else RunCatalogCloseResult.Drained, result.get(5, TimeUnit.SECONDS))
                assertEquals(listOf("connect", "acquire_control", "release_control"), external.calls)
                assertEquals(1, closes)
                val rows = RuntimeDiagnostics.export()
                val events = (0 until rows.length()).map { rows.getJSONObject(it) }
                    .filter { it.optString("code") == "VIRTUAL_CLEANUP_DETAIL" }
                if (!failed) { assertTrue(events.isEmpty()); return }
                val event = events.single()
                assertEquals("RUN_CLEANUP", event.getString("stage"))
                assertFalse(event.toString().contains("private"))
                val detail = event.getJSONObject("virtual_cleanup")
                assertEquals("OK", detail.getString("prepare"))
                assertEquals(if (releaseFails) "TIMEOUT" else "OK", detail.getString("release_control"))
                assertEquals(if (deleteFails) "RESPONSE" else "OK", detail.getString("backend_close"))
                assertEquals(if (releaseFails) -1 else 200, detail.getInt("release_http"))
                assertEquals(if (deleteFails) 404 else 204, detail.getInt("delete_http"))
                assertTrue(detail.getLong("last_response_age_ms") >= 360_000L)
            }
            checkClose(true, true)
            checkClose(true, false)
            checkClose(false, true)
            checkClose(false, false)
        } finally {
            RuntimeDiagnostics.clear()
            RuntimeDiagnostics.enabled = wasEnabled
        }
    }
    @Test fun externalScreenNeverClosesAReplacementDisplay() {
        val external = External()
        val f = Fixture(TaskSurfacePreference.BACKGROUND, screen = external.session())
        assertTrue(f.call() is DispatchOutcome.Confirmed)
        external.currentSession = "replacement"
        f.scope.close()
        assertTrue(external.closed.await(5, TimeUnit.SECONDS))
        assertFalse("close_screen" in external.calls)
        assertEquals("release_control", external.calls.last())
    }
    @Test fun externalScreenRoutesOneRunAndConsumesNodeIdentityWithoutPhysicalAccess() {
        val external = External()
        val f = Fixture(TaskSurfacePreference.ASK, TaskSurface.BACKGROUND, external.session())
        assertTrue(f.call() is DispatchOutcome.Confirmed)
        val result = f.callTool("screen", """{"operation":"observe"}""", "obs") as DispatchOutcome.Confirmed
        assertFalse(result.payload.contains("private")); assertFalse(result.payload.contains("remote:123"))
        val id = JSONObject(result.payload).getString("observation_id")
        assertTrue(f.callTool("screen_action", """{"operation":"tap","node_id":0,"observation_id":"$id"}""", "tap") is DispatchOutcome.Confirmed)
        assertEquals("remote:123", external.node)
        assertTrue(f.callTool("screen_action", """{"operation":"back","observation_id":"$id"}""", "old") is DispatchOutcome.NotExecuted)
        assertEquals(1, f.questions); assertEquals(0, platform.launches); assertEquals(0, platform.rootReads)
        f.scope.close()
        assertTrue(external.closed.await(5, TimeUnit.SECONDS))
        assertEquals("release_control", external.calls.last())
        assertFalse("close_screen" in external.calls)
        assertTrue(external.active)
    }
    @Test fun externalScreenNeverStealsExistingDisplayOrReacquiresOnTakeover() {
        val external = External().apply { active = true }
        val f = Fixture(TaskSurfacePreference.BACKGROUND, screen = external.session())
        assertTrue(f.call() is DispatchOutcome.NotExecuted)
        assertFalse("launch_app" in external.calls)
        external.active = false
        assertTrue(f.call("second") is DispatchOutcome.Confirmed)
        external.taken = true
        repeat(2) { assertTrue(f.callTool("screen", """{"operation":"observe"}""", "obs$it") is DispatchOutcome.NotExecuted) }
        f.scope.close()
        assertTrue(external.closed.await(5, TimeUnit.SECONDS))
        assertFalse("close_screen" in external.calls)
        assertEquals(1, external.calls.count { it == "acquire_control" }); assertEquals(0, platform.launches)
    }
    @Test fun externalLaunchWaitsForStablePreviewOnlyOnNewDisplay() {
        val states = listOf("hidden", "requested", "visible", "hidden", "visible", "visible").iterator()
        val external = External().apply { preview = { states.next() } }
        val f = Fixture(TaskSurfacePreference.BACKGROUND, screen = external.session())
        assertTrue(f.call() is DispatchOutcome.Confirmed)
        assertFalse(states.hasNext())
        assertEquals("launch_app", external.calls.last())
        external.preview = { "hidden" }
        assertTrue(f.call("again") is DispatchOutcome.Confirmed)
        assertEquals(1, external.calls.count { it == "create_screen" })
        assertEquals(2, external.calls.count { it == "launch_app" })
    }
    @Test fun phoneTakeoverDuringPreviewStopsBeforeLaunchAndPreservesViewer() {
        var checks = 0
        val external = External().apply { preview = {
            if (++checks == 2) controller = "phone"
            "visible"
        } }
        val f = Fixture(TaskSurfacePreference.BACKGROUND, screen = external.session())
        assertEquals(DispatchOutcome.NotExecuted("VIRTUAL_SCREEN_PHONE_TAKEOVER"), f.call())
        assertTrue(f.call("again") is DispatchOutcome.NotExecuted)
        f.scope.close()
        assertTrue(external.closed.await(5, TimeUnit.SECONDS))
        assertEquals(1, external.calls.count { it == "acquire_control" })
        assertFalse("launch_app" in external.calls); assertFalse("close_screen" in external.calls)
        assertEquals(0, platform.launches)
    }
    @Test fun previewTimeoutDoesNotIssueALaunchOrSkipTheNextOwnershipCheck() {
        val external = External().apply { preview = { "requested" } }
        val f = Fixture(TaskSurfacePreference.BACKGROUND, screen = external.session())
        assertEquals(DispatchOutcome.NotExecuted("VIRTUAL_SCREEN_PREVIEW_NOT_READY"), f.call())
        assertFalse("launch_app" in external.calls)
        external.preview = { external.currentSession = "different"; "unavailable" }
        assertTrue(f.call("again") is DispatchOutcome.NotExecuted)
        assertFalse("launch_app" in external.calls)
        assertEquals(0, platform.launches)
    }
    private fun pairedScreen() = External().apply { paired = true; preview = { "visible" } }
    private class ManualHeartbeat : ScreenHeartbeat {
        var period = 0L
        lateinit var tick: () -> Unit
        var cancelled = false
        override fun start(intervalMs: Long, tick: () -> Unit): AutoCloseable {
            assertEquals(0L, period)
            period = intervalMs
            this.tick = tick
            return AutoCloseable { cancelled = true }
        }
    }
    @Test fun virtualHeartbeatSurvivesLongThinkingWithoutReadingOrActingAndStopsAtClose() {
        val timer = ManualHeartbeat()
        val external = pairedScreen()
        val backend = object : ScreenBackend by external {
            override fun call(name: String, args: JSONObject, purpose: String, mutation: Boolean): ScreenReply {
                if (external.active && name == "list_apps") {
                    assertFalse(mutation)
                    assertEquals(SCREEN_PACKAGE, args.getString("package"))
                    assertTrue(external.remaining in 1L..180_000L)
                    external.remaining = 300_000L
                }
                return external.call(name, args, purpose, mutation)
            }
        }
        val session = VirtualScreenSession(backend, { true }, service.packageName, heartbeat = timer)
        val f = Fixture(TaskSurfacePreference.BACKGROUND, screen = session)
        assertEquals(0L, timer.period)
        assertTrue(f.call() is DispatchOutcome.Confirmed)
        assertEquals(60_000L, timer.period)
        val initial = external.calls.size
        repeat(60) {
            external.remaining -= timer.period
            assertTrue(external.remaining > 0L)
            timer.tick()
        }
        val idle = external.calls.drop(initial)
        assertEquals(60, idle.count { it == "get_status" })
        assertEquals(30, idle.count { it == "list_apps" })
        assertEquals(90, idle.size)
        assertTrue(f.callTool("screen", """{"operation":"observe"}""", "later") is DispatchOutcome.Confirmed)
        f.scope.close(); assertTrue(external.closed.await(5, TimeUnit.SECONDS))
        assertTrue(timer.cancelled); assertTrue(external.active)
        val count = external.calls.size
        timer.tick()
        assertEquals(count, external.calls.size)
        assertEquals(1, external.calls.count { it == "release_control" })
    }
    @Test fun virtualHeartbeatDoesNotStealPhoneControlOrReapplyActionAfterHandback() {
        val timer = ManualHeartbeat()
        val external = pairedScreen()
        val session = VirtualScreenSession(external, { true }, service.packageName, heartbeat = timer)
        val f = Fixture(TaskSurfacePreference.BACKGROUND, screen = session)
        assertTrue(f.call() is DispatchOutcome.Confirmed)
        external.controller = "phone"; external.remaining = 10_000L
        val initial = external.calls.size
        repeat(8) { timer.tick() }
        assertEquals(List(8) { "get_status" }, external.calls.drop(initial))
        assertEquals(0, external.waits)
        external.controller = "client"; external.generation++; external.remaining = 300_000L
        timer.tick()
        assertEquals(DispatchOutcome.NotExecuted("VIRTUAL_SCREEN_HANDOFF_REOBSERVE_REQUIRED"), f.call("again"))
        assertEquals(1, external.calls.count { it == "launch_app" })
        val read = f.callTool("screen", """{"operation":"observe"}""", "fresh") as DispatchOutcome.Confirmed
        assertEquals("returned_after_phone_takeover", JSONObject(read.payload).getString("virtual_control"))
    }
    @Test fun virtualHeartbeatStopsOnRevocationClosedWindowOrReplacement() {
        for (cause in listOf("revoked", "closed", "changed")) {
            val timer = ManualHeartbeat()
            val external = pairedScreen()
            val session = VirtualScreenSession(external, { true }, service.packageName, heartbeat = timer)
            val f = Fixture(TaskSurfacePreference.BACKGROUND, screen = session)
            assertTrue(f.call() is DispatchOutcome.Confirmed)
            external.remaining = 10_000L
            val initial = external.calls.size
            when (cause) {
                "revoked" -> f.scope.markUnknown()
                "closed" -> external.active = false
                else -> external.currentSession = "other"
            }
            timer.tick(); timer.tick()
            assertTrue(timer.cancelled)
            assertEquals(if (cause == "revoked") emptyList<String>() else listOf("get_status"), external.calls.drop(initial))
            if (cause != "revoked") {
                val reason = if (cause == "closed") "CLOSED_BY_USER" else "CHANGED"
                assertEquals(DispatchOutcome.NotExecuted("VIRTUAL_SCREEN_$reason"), f.call("again"))
            }
            f.scope.close(); assertTrue(external.closed.await(5, TimeUnit.SECONDS))
        }
    }
    @Test fun pairedScreenWaitsThenRejectsStaleActionAndReobservesBeforeInput() {
        val external = pairedScreen()
        val f = Fixture(TaskSurfacePreference.BACKGROUND, screen = external.session())
        assertTrue(f.call() is DispatchOutcome.Confirmed)
        fun observe(id: String) = JSONObject((f.callTool("screen", """{"operation":"observe"}""", id) as DispatchOutcome.Confirmed).payload)
        fun tap(id: String, obs: String) = f.callTool("screen_action", """{"operation":"tap","node_id":0,"observation_id":"$obs"}""", id)
        val old = observe("firstObs").getString("observation_id")
        external.controller = "phone"; external.returned = true
        assertEquals(DispatchOutcome.NotExecuted("VIRTUAL_SCREEN_HANDOFF_REOBSERVE_REQUIRED"),tap("stale",old))
        assertEquals(1,external.waits); assertFalse("node_action" in external.calls)
        val now = observe("afterPhone")
        assertEquals("returned_after_phone_takeover",now.getString("virtual_control"))
        assertTrue(tap("fresh",now.getString("observation_id")) is DispatchOutcome.Confirmed)
        f.scope.close(); assertTrue(external.closed.await(5,TimeUnit.SECONDS))
        assertEquals(1,external.calls.count { it == "node_action" }); assertFalse("close_screen" in external.calls); assertTrue(external.active)
        assertEquals(2,external.calls.count { it == "acquire_control" }); assertEquals(0,platform.launches)
    }
    @Test fun retainedPipRequiresSameChatExplicitLaunchAndMatchingSession() {
        val chat = java.util.UUID.randomUUID().toString()
        val external = pairedScreen().apply { retainPip = true }
        val first = external.session(chat)
        assertTrue(first.execute({ true }) { launch(target) } is ExecutionReceipt.Confirmed)
        first.close(); assertTrue(external.closed.await(5,TimeUnit.SECONDS))
        assertTrue(external.active); assertEquals("release_control", external.calls.last())
        val stranger = external.session("other")
        assertEquals(ExecutionReceipt.NotExecuted("VIRTUAL_SCREEN_EXISTING_NOT_APPROVED"),
            stranger.execute({ true }) { launch(target) })
        val second = external.session(chat)
        external.currentSession = "replacement"
        assertTrue(second.execute({ true }) { launch(target) } is ExecutionReceipt.NotExecuted)
        external.currentSession = "own"
        assertTrue(second.execute({ true }) { launch(target) } is ExecutionReceipt.Confirmed)
        assertEquals(2,external.calls.count { it == "create_screen" })
        assertEquals(2,external.calls.count { it == "launch_app" })
        assertFalse("close_screen" in external.calls)
    }
    @Test fun pairedScreenEndDuringPhoneControlDoesNotCloseOrReacquire() {
        val external = pairedScreen()
        val f = Fixture(TaskSurfacePreference.BACKGROUND, screen = external.session())
        assertTrue(f.call() is DispatchOutcome.Confirmed)
        external.controller = "phone"
        f.scope.close(); assertTrue(external.closed.await(5,TimeUnit.SECONDS))
        assertFalse("close_screen" in external.calls); assertEquals(1,external.calls.count { it == "acquire_control" })
    }
    @Test fun pairedScreenManualCloseNeverRecreatesOrFallsBack() {
        val external = pairedScreen()
        val f = Fixture(TaskSurfacePreference.BACKGROUND, screen = external.session())
        assertTrue(f.call() is DispatchOutcome.Confirmed)
        external.active = false
        assertEquals(DispatchOutcome.NotExecuted("VIRTUAL_SCREEN_CLOSED_BY_USER"), f.call("second"))
        assertTrue(f.call("third") is DispatchOutcome.NotExecuted)
        assertEquals(1, external.calls.count { it == "create_screen" }); assertEquals(0,platform.launches)
    }
    @Test fun pairedScreenReturnedBetweenCallsStillRequiresNewObservation() {
        val external = pairedScreen()
        val f = Fixture(TaskSurfacePreference.BACKGROUND, screen = external.session())
        assertTrue(f.call() is DispatchOutcome.Confirmed)
        external.generation++
        assertEquals(DispatchOutcome.NotExecuted("VIRTUAL_SCREEN_HANDOFF_REOBSERVE_REQUIRED"), f.call("second"))
        assertEquals(1, external.calls.count { it == "launch_app" }); assertEquals(0,external.waits)
    }
    @Test fun connectionFailureKeepsFirstReasonWithoutReconnectOrPhysicalFallback() {
        val external = External().apply { failAt = "connect" }
        val f = Fixture(TaskSurfacePreference.BACKGROUND, screen = external.session())
        val expected = DispatchOutcome.NotExecuted("VIRTUAL_SCREEN_CONNECT_UNREACHABLE")
        assertEquals(expected,f.call()); assertEquals(expected,f.call("again"))
        assertEquals(listOf("connect"),external.calls); assertEquals(0,platform.launches)
    }
    @Test fun virtualLauncherDiagnosticsSeparateNoMatchMultipleAndMalformedBeforeScreenCreation() {
        for ((entries, reason) in listOf(
            emptyList<String>() to "NOT_FOUND",
            listOf("$target/.One", "$target/.Two") to "NOT_UNIQUE",
            listOf("wrong.package/.Other") to "INVALID",
            listOf("$target/") to "INVALID",
        )) {
            val external = External().apply { components = entries }
            val session = external.session()
            try {
                assertEquals(app.daiyu.android.domain.tools.ExecutionReceipt.NotExecuted("VIRTUAL_SCREEN_LAUNCHER_$reason"),
                    session.execute({ true }) { launch(target) })
                assertFalse("create_screen" in external.calls)
                assertFalse("launch_app" in external.calls)
            } finally { session.close() }
        }
    }
    @Test fun appListTimeoutDoesNotCreateOrLaunchAndHidesPrivateDetails() {
        val external = External().apply { failAt = "list_apps" }
        val f = Fixture(TaskSurfacePreference.BACKGROUND, screen = external.session())
        assertEquals(DispatchOutcome.NotExecuted("VIRTUAL_SCREEN_APPS_TIMEOUT"),f.call())
        assertFalse("create_screen" in external.calls); assertFalse("launch_app" in external.calls)
    }
    @Test fun handshakeDiagnosticsAreBoundedAndPreserveSpecificPhase() {
        val auth = screenDiagnostic(ScreenPhase.INITIALIZE, app.daiyu.android.mcp.McpHttpRejected(401))
        assertEquals("VIRTUAL_SCREEN_INITIALIZE_AUTH",screenDiagnostic(ScreenPhase.CONNECT,auth).code)
        assertEquals(ScreenIssue.FORBIDDEN,screenDiagnostic(ScreenPhase.READY,app.daiyu.android.mcp.McpHttpRejected(403)).issue)
        assertEquals(ScreenIssue.BUSY,screenDiagnostic(ScreenPhase.STATUS,app.daiyu.android.mcp.McpHttpRejected(503)).issue)
        val malformed = screenDiagnostic(ScreenPhase.TOOLS,IllegalArgumentException("private-response"))
        assertEquals("VIRTUAL_SCREEN_TOOLS_RESPONSE",malformed.code)
        assertFalse(malformed.hint.contains("private-response")); assertNull(malformed.cause)
    }
    @Test fun virtualRestartUnsupportedIsNotExecutedAndDoesNotPoisonRead() {
        val external = pairedScreen().apply { launchFailure = "APP_RESTART_UNSUPPORTED" }
        val f = Fixture(TaskSurfacePreference.BACKGROUND, screen = external.session())
        assertEquals(DispatchOutcome.NotExecuted("VIRTUAL_SCREEN_APP_RESTART_UNSUPPORTED"), f.call())
        assertTrue(f.callTool("screen", """{"operation":"observe"}""", "fresh") is DispatchOutcome.Confirmed)
        assertEquals(1, external.calls.count { it == "launch_app" }); assertEquals(0, platform.launches)
    }
    @Test fun virtualRestartPostDispatchFailureRemainsUnknown() {
        val external = pairedScreen().apply { launchFailure = "DISPLAY_LAUNCH_MISMATCH" }
        val f = Fixture(TaskSurfacePreference.BACKGROUND, screen = external.session())
        assertTrue(f.call() is DispatchOutcome.Unknown)
        assertEquals(1, external.calls.count { it == "launch_app" }); assertEquals(0, platform.launches)
    }
    private fun launchReceipt(phase: String) = JSONObject().put("tool", "launch_app").put("request_id", "original").put("phase", phase)
    @Test fun virtualRestartRunningReceiptCanFinishAfterApprovalWithoutReplay() {
        var now = 0L; var reads = 0
        val recovered = recoverLaunchReceipt("original", { now }, { false }, { now += it }) {
            reads++
            if (now < 119_999L) launchReceipt("running").put("execution_status", "unknown")
            else launchReceipt("completed").put("ok", true)
        }
        assertEquals(true, recovered?.opt("ok")); assertEquals(21, reads)
    }
    @Test fun virtualRestartOnlyTrustsMatchingDefinitiveRejections() {
        fun recover(receipt: JSONObject) = recoverLaunchReceipt("original", { 0L }, { false }, { fail() }) { receipt }
        val denied = launchReceipt("failed").put("ok", false)
        for (code in listOf("APP_RESTART_UNSUPPORTED", "APP_RESTART_DENIED", "APP_RESTART_TIMEOUT",
                "APP_RESTART_CANCELLED", "NOTIFICATION_PERMISSION_REQUIRED", "APP_LAUNCH_BUSY")) {
            assertSame(denied, recover(denied.put("code", code)))
        }
        assertNull(recover(denied.put("execution_status", "unknown")))
        denied.remove("execution_status")
        assertNull(recover(denied.put("code", "APP_STOP_FAILED")))
        assertNull(recover(denied.put("code", "APP_RESTART_UNSUPPORTED").put("request_id", "other")))
        assertNull(recover(launchReceipt("completed").put("ok", true).put("tool", "tap_at")))
        assertNull(recover(launchReceipt("cancelled")))
    }
    @Test fun virtualRestartRecoveryRespectsOriginalDeadlineCacheAndStop() {
        var now = 0L; var reads = 0
        fun recover(stop: () -> Boolean) = recoverLaunchReceipt("original", { now }, stop, { now += it }) {
            reads++; launchReceipt("running").put("execution_status", "unknown")
        }
        assertNull(recover { false }); assertEquals(155_000L, now); assertTrue(reads < 32)
        reads = 0; now = 154_990L
        assertNull(recover { false }); assertEquals(155_000L, now); assertEquals(2, reads)
        reads = 0; now = 0L
        assertNull(recover { now >= 200L }); assertEquals(1, reads); assertEquals(200L, now)
    }
    @Test fun launchTimeoutStillReturnsUnknownAndNeverReplays() {
        val external = External().apply { failAt = "launch_app" }
        val f = Fixture(TaskSurfacePreference.BACKGROUND, screen = external.session())
        assertTrue(f.call() is DispatchOutcome.Unknown)
        f.call("second")
        assertEquals(1,external.calls.count { it == "launch_app" }); assertEquals(0,platform.launches)
    }
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    @Test fun virtualCycleReturnsOneFreshVisualFrameThenReturnsToNodes() {
        val external = External()
        val f = Fixture(TaskSurfacePreference.BACKGROUND, screen = external.session())
        assertTrue(f.call() is DispatchOutcome.Confirmed)
        fun observe(id: String) = JSONObject((f.callTool("screen", """{"operation":"observe"}""", id) as DispatchOutcome.Confirmed).payload)
        val old = observe("first").getString("observation_id")
        external.truncation = "cycle_detected"
        val fallback = observe("cycle")
        assertEquals(listOf("tree", "tree", "both"), external.modes)
        assertEquals("virtual", fallback.getString("surface"))
        assertEquals("VIRTUAL_SCREEN_CYCLE_DETECTED", fallback.getString("node_failure_code"))
        assertFalse(fallback.getBoolean("node_tree_available")); assertTrue(fallback.getBoolean("visual_actions_available"))
        assertFalse(fallback.has("observation_id")); assertFalse(fallback.has("nodes"))
        assertNotNull(app.daiyu.android.media.NativeScreenImage.parse("screen", """{"operation":"observe"}""", fallback.toString()))
        val capture = fallback.getString("capture_id")
        val tap = """{"operation":"coordinate_tap","capture_id":"$capture","x":3,"y":6}"""
        assertFalse("tap_at" in external.calls)
        val delivered = f.callTool("screen_action", tap, "tap-photo") as DispatchOutcome.Confirmed
        assertFalse(delivered.replayed)
        assertEquals(delivered.copy(replayed = true), f.callTool("screen_action", tap, "again"))
        assertEquals(1, external.calls.count { it == "tap_at" })
        val changed = """{"operation":"coordinate_tap","capture_id":"$capture","x":4,"y":7}"""
        assertTrue(f.callTool("screen_action", changed, "consumed-photo") is DispatchOutcome.NotExecuted)
        assertTrue(f.callTool("screen_action", """{"operation":"tap","observation_id":"$old","node_id":0}""", "expired") is DispatchOutcome.NotExecuted)
        external.truncation = null
        val healthy = observe("healthy")
        assertTrue(healthy.has("observation_id")); assertFalse(healthy.has("capture_id"))
        assertEquals(listOf("tree", "tree", "both", "tree"), external.modes)
        assertEquals(1, external.calls.count { it == "tap_at" }); assertEquals(0, platform.captures)
    }
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    @Test fun virtualCycleCannotReturnAnImageAcrossTargetOrSessionChanges() {
        for (changePackage in listOf(true,false)) {
            val external = External().apply {
                truncation = "cycle_detected"
                if (changePackage) picturePackage = "other.app" else pictureSession = "another"
            }
            val f = Fixture(TaskSurfacePreference.BACKGROUND, screen = external.session())
            assertTrue(f.call() is DispatchOutcome.Confirmed)
            assertTrue(f.callTool("screen", """{"operation":"observe"}""", "mismatch") is DispatchOutcome.NotExecuted)
            assertEquals(listOf("tree", "both"), external.modes)
        }
        assertEquals(0, platform.captures)
    }
    @Test fun virtualCycleDoesNotRetryOrSwitchSurfacesAfterLeaseRejection() {
        val external = External().apply { truncation = "cycle_detected"; denyPicture = true }
        val f = Fixture(TaskSurfacePreference.BACKGROUND, screen = external.session())
        assertTrue(f.call() is DispatchOutcome.Confirmed)
        assertTrue(f.callTool("screen", """{"operation":"observe"}""", "denied") is DispatchOutcome.NotExecuted)
        assertEquals(listOf("tree", "both"), external.modes); assertEquals(0, platform.captures)
    }
    @Test fun truncatedRemoteTreeReportsExactReasonAndStillRefusesNodeInput() {
        val external = External().apply { truncation = "time_limit" }
        val f = Fixture(TaskSurfacePreference.BACKGROUND, screen = external.session())
        assertTrue(f.call() is DispatchOutcome.Confirmed)
        val result = f.callTool("screen", """{"operation":"observe","max_nodes":512}""", "obs") as DispatchOutcome.Confirmed
        val data = JSONObject(result.payload)
        assertTrue(data.getBoolean("truncated"))
        assertEquals("time_limit",data.getJSONArray("truncation_reasons").getString(0))
        assertFalse(data.getString("next_action").contains("max_nodes"))
        val id = data.getString("observation_id")
        assertTrue(f.callTool("screen_action", """{"operation":"tap","node_id":0,"observation_id":"$id"}""", "stale") is DispatchOutcome.NotExecuted)
        assertFalse("node_action" in external.calls)
    }
    @Test fun treeLimitReasonsAreBoundedAndNeverEchoUntrustedText() {
        val data = JSONObject().put("truncated",true).put("truncation_reasons",org.json.JSONArray()
            .put("depth_limit").put("child_limit").put("secret-value").put("cycle_detected").put("depth_limit"))
        val limits = screenTreeLimits(data,600,512,true)
        assertEquals(setOf(TreeLimit.DEPTH_LIMIT, TreeLimit.CHILD_LIMIT, TreeLimit.REMOTE_UNSPECIFIED,
            TreeLimit.CYCLE_DETECTED, TreeLimit.LOCAL_MAX_NODES, TreeLimit.LOCAL_CHAR_BUDGET),limits)
        val stats = app.daiyu.android.diagnostics.RuntimeDiagnostics.TreeStats(700,600,17,512,1500,limits).json()
        assertFalse(stats.toString().contains("secret-value")); assertEquals(17,stats.getInt("returned"))
        assertTrue(screenTreeLimits(JSONObject(),12,512,false).isEmpty())
        assertEquals(setOf(TreeLimit.REMOTE_UNSPECIFIED), screenTreeLimits(JSONObject().put("truncated",true),7,512,false))
    }
    @Test fun externalScreenLostLaunchNeverFallsBackOrReplays() {
        val external = External().apply { lost = true }
        val f = Fixture(TaskSurfacePreference.BACKGROUND, screen = external.session())
        assertTrue(f.call() is DispatchOutcome.Unknown)
        f.call("second")
        assertEquals(1, external.calls.count { it == "launch_app" }); assertEquals(0, platform.launches)
    }
    private fun <T> worker(block: () -> T): T {
        val future = FutureTask(block)
        val thread = Thread(future).apply { start() }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!future.isDone && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(1)
        }
        val result = future.get(1, TimeUnit.SECONDS)
        thread.join(1000)
        assertFalse(thread.isAlive)
        return result
    }

    @Test fun relaunchingTheSameAppAfterAnotherAppActuallyLaunchesAgain() {
        val f = Fixture()
        assertTrue(f.call("first") is DispatchOutcome.Confirmed)
        assertTrue(f.callTool("launch_app", "{\"package_name\":\"other.app\"}", "other") is DispatchOutcome.Confirmed)
        assertTrue(f.call("again") is DispatchOutcome.Confirmed)
        assertEquals(3, platform.launches)
        assertEquals(target, platform.rootPackage)
        assertTrue((f.call("again") as DispatchOutcome.Confirmed).replayed)
        assertEquals(3, platform.launches)
    }
    @Test fun omittedTargetStaysBoundToTheObservedApplicationForNodeActionsAndScreenshots() {
        val f = Fixture()
        platform.rootPackage = target
        val observed = f.callTool("screen", "{\"operation\":\"observe\",\"target_package\":\"$target\"}", "observe") as DispatchOutcome.Confirmed
        val id = JSONObject(observed.payload).getString("observation_id")
        assertTrue(f.callTool("screen", "{\"operation\":\"screenshot\",\"observation_id\":\"$id\"}", "image") is DispatchOutcome.Confirmed)
        assertTrue(f.callTool("screen_action", "{\"operation\":\"tap\",\"node_id\":0,\"observation_id\":\"$id\"}", "tap") is DispatchOutcome.Confirmed)
        assertEquals(1, platform.captures)
    }
    @Test fun recyclingReturnedWindowPreservesTheLaunchFixtureNodeWindow() {
        platform.rootPackage = target
        val root = checkNotNull(platform.root(service))
        try {
            val first = checkNotNull(root.window)
            try { assertEquals(7, first.id) } finally { first.recycle() }
            assertEquals(7, root.windowId)
            val second = checkNotNull(root.window)
            try {
                assertEquals(7, second.id)
                assertEquals(AccessibilityWindowInfo.TYPE_APPLICATION, second.type)
                assertTrue(second.isActive)
            } finally { second.recycle() }
        } finally { root.recycle() }
    }

    @Test fun repeatedExternalChooserObservationsSurviveForeignContentAndDeliverOnlyOneTap() {
        val f = Fixture()
        assertTrue(f.call() is DispatchOutcome.Confirmed)
        platform.rootPackage = "com.vivo.appfilter"
        fun observe(id: String): String {
            val result = f.callTool("screen", JSONObject().put("operation", "observe").toString(), id) as DispatchOutcome.Confirmed
            return JSONObject(result.payload).getString("observation_id")
        }
        fun foreignContent() {
            service.onAccessibilityEvent(AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED).apply {
                packageName = service.packageName
                ReflectionHelpers.callInstanceMethod<Unit>(this, "setWindowId",
                    ClassParameter.from(Int::class.javaPrimitiveType!!, 7))
            })
        }
        val first = observe("first")
        foreignContent()
        val fresh = observe("fresh")
        assertNotEquals(first, fresh)
        foreignContent()
        val args = JSONObject().put("operation", "tap").put("node_id", 0).put("observation_id", fresh).toString()
        val result = f.callTool("screen_action", args, "tap")
        assertTrue(result.toString(), result is DispatchOutcome.Confirmed)
        assertFalse((result as DispatchOutcome.Confirmed).isError)
        assertEquals(1, platform.launches); assertEquals(1, platform.nodeActions)
        assertTrue((f.callTool("screen_action", args, "tap") as DispatchOutcome.Confirmed).replayed)
        assertEquals(1, platform.nodeActions)
        assertEquals(0, platform.captures)
    }

    @Test fun ordinaryLaunchObservesSystemChooserOnlyAfterReleasingTheExplicitAppTarget() {
        val f = Fixture()
        assertTrue(f.call() is DispatchOutcome.Confirmed)
        platform.rootPackage = "system.dialog"
        platform.rootWindowType = AccessibilityWindowInfo.TYPE_SYSTEM
        val targeted = f.callTool("screen", """{"operation":"observe","target_package":"$target"}""", "targeted")
        assertEquals(DispatchOutcome.NotExecuted("TARGET_PACKAGE_MISMATCH_NOT_EXECUTED"), targeted)
        val observed = f.callTool("screen", """{"operation":"observe"}""", "chooser") as DispatchOutcome.Confirmed
        val payload = JSONObject(observed.payload)
        assertEquals("system.dialog", payload.getString("package_name"))
        assertEquals(AccessibilityWindowInfo.TYPE_SYSTEM, payload.getInt("window_type"))
        val args = JSONObject().put("operation", "tap").put("node_id", 0)
            .put("observation_id", payload.getString("observation_id")).toString()
        val delivered = f.callTool("screen_action", args, "choose") as DispatchOutcome.Confirmed
        assertFalse(delivered.isError)
        assertEquals(1, platform.nodeActions)
        assertTrue((f.callTool("screen_action", args, "choose") as DispatchOutcome.Confirmed).replayed)
        assertEquals(1, platform.nodeActions); assertEquals(0, platform.captures)
    }

    @Test fun productionRootlessVisualCaptureAndCoordinateActionKeepTheExactDispatcherReceipt() {
        val f = Fixture()
        assertTrue(f.call() is DispatchOutcome.Confirmed)
        platform.rootPackage = null
        platform.visual = GuiVisualWindow("wm-token", target, 10222,
            GuiBounds(0, 0, 1, 1), GuiBounds(0, 0, 1, 1), 0, emptyList())
        val image = f.callTool("screen", """{"operation":"screenshot"}""", "rootless-image") as DispatchOutcome.Confirmed
        val json = JSONObject(image.payload)
        val capture = json.getString("capture_id")
        assertFalse(json.has("observation_id")); assertTrue(json.getBoolean("visual_actions_available"))
        assertEquals(1, platform.captures); assertEquals(1, platform.rootReads)
        assertEquals(DispatchOutcome.NotExecuted("OBSERVATION_TARGET_MISMATCH_NOT_EXECUTED"),
            f.callTool("screen_action", """{"operation":"coordinate_tap","capture_id":"$capture","x":0,"y":0,"target_package":"other.app"}""", "wrong-visual-target"))
        val args = """{"operation":"coordinate_tap","capture_id":"$capture","x":0,"y":0}"""
        val delivered = f.callTool("screen_action", args, "visual-tap") as DispatchOutcome.Confirmed
        assertEquals(capture, JSONObject(delivered.payload).getString("capture_id"))
        assertEquals(1, platform.gestures); assertEquals(1, platform.captures); assertEquals(3, platform.visualReads); assertEquals(0, platform.nodeActions)
        assertTrue((f.callTool("screen_action", args, "visual-tap") as DispatchOutcome.Confirmed).replayed)
        assertEquals(1, platform.gestures)
        assertEquals(delivered.copy(replayed = true), f.callTool("screen_action", args, "consumed-visual"))
        assertEquals(1, platform.gestures); assertEquals(1, platform.captures)
        val changedAction = """{"operation":"back","capture_id":"$capture"}"""
        assertEquals(DispatchOutcome.NotExecuted("CAPTURE_ID_MISMATCH_NOT_EXECUTED"),
            f.callTool("screen_action", changedAction, "different-consumed-visual"))
        assertEquals(1, platform.gestures); assertEquals(1, platform.captures); assertEquals(3, platform.visualReads); assertEquals(0, platform.nodeActions)
    }

    @Test fun ordinaryObserveAutomaticallyCapturesAllMissingRootCasesWithAndWithoutTarget() {
        val f = Fixture()
        platform.visual = GuiVisualWindow("wm-token", target, 10222,
            GuiBounds(0, 0, 1, 1), GuiBounds(0, 0, 1, 1), 0, emptyList())
        val cases = listOf(null to "NO_ACTIVE_EXTERNAL_WINDOW", false to "APPLICATION_WINDOW_NOT_ACTIVE_NOT_EXECUTED",
            true to "APPLICATION_WINDOW_ROOT_UNAVAILABLE_NOT_EXECUTED")
        for ((active, code) in cases) for (targeted in listOf(true, false)) {
            platform.listedWindows = if (active == null) null else ({ listOf(AccessibilityWindowInfo.obtain().apply {
                shadowOf(this).setId(7); shadowOf(this).setType(AccessibilityWindowInfo.TYPE_APPLICATION)
                shadowOf(this).setActive(active); shadowOf(this).setFocused(false); shadowOf(this).setDisplayId(0)
            }) })
            val beforeWindows = platform.windowReads; val beforeCapture = platform.captures; val beforeVisual = platform.visualReads
            val args = JSONObject().put("operation", "observe").apply { if (targeted) put("target_package", target) }
            val result = f.callTool("screen", args.toString(), "$code-$targeted")
            assertTrue(result.toString(), result is DispatchOutcome.Confirmed)
            val json = JSONObject((result as DispatchOutcome.Confirmed).payload)
            assertEquals("visual_fallback", json.getString("screen_read_mode"))
            assertEquals(code, json.getString("node_failure_code")); assertFalse(json.getBoolean("node_tree_available"))
            assertTrue(json.getBoolean("visual_actions_available")); assertTrue(json.getString("capture_id").isNotBlank())
            assertFalse(json.has("observation_id")); assertFalse(json.has("nodes"))
            assertEquals(beforeWindows + 1, platform.windowReads); assertEquals(beforeCapture + 1, platform.captures)
            assertEquals(beforeVisual + 2, platform.visualReads)
        }
        assertEquals(0, platform.nodeActions); assertEquals(0, platform.gestures); assertEquals(0, platform.launches)
    }
    @Test fun ordinaryLaunchObserveAndVisualActionSurviveOwnWorkflowContentWithOrWithoutTarget() {
        val f = Fixture()
        assertTrue(f.call() is DispatchOutcome.Confirmed)
        platform.rootPackage = null
        platform.visual = GuiVisualWindow("wm-token", target, 10222,
            GuiBounds(0, 0, 1, 1), GuiBounds(0, 0, 1, 1), 0, emptyList())
        platform.ownContentBeforeVisual = true
        for (targeted in listOf(false, true)) {
            val args = JSONObject().put("operation", "observe").apply { if (targeted) put("target_package", target) }
            val observed = f.callTool("screen", args.toString(), "own-content-observe-$targeted") as DispatchOutcome.Confirmed
            val json = JSONObject(observed.payload)
            assertEquals("visual_fallback", json.getString("screen_read_mode"))
            assertFalse(json.has("nodes")); assertFalse(json.has("observation_id"))
            val id = json.getString("capture_id")
            val action = f.callTool("screen_action", """{"operation":"coordinate_tap","capture_id":"$id","x":0,"y":0}""",
                "own-content-action-$targeted") as DispatchOutcome.Confirmed
            assertFalse(action.isError)
        }
        assertEquals(2, platform.gestures); assertEquals(2, platform.captures); assertEquals(6, platform.visualReads); assertEquals(0, platform.nodeActions)
    }

    @Test fun ordinaryObserveVisualFallbackConnectsDirectlyToOneCoordinateAction() {
        val f = Fixture()
        platform.visual = GuiVisualWindow("wm-token", target, 10222,
            GuiBounds(0, 0, 1, 1), GuiBounds(0, 0, 1, 1), 0, emptyList())
        val result = f.callTool("screen", """{"operation":"observe","target_package":"$target"}""", "observe") as DispatchOutcome.Confirmed
        val id = JSONObject(result.payload).getString("capture_id")
        val args = """{"operation":"coordinate_tap","capture_id":"$id","x":0,"y":0}"""
        val action = f.callTool("screen_action", args, "visual-action") as DispatchOutcome.Confirmed
        assertEquals(id, JSONObject(action.payload).getString("capture_id")); assertFalse(action.isError)
        assertEquals(1, platform.gestures); assertEquals(1, platform.captures); assertEquals(3, platform.visualReads); assertEquals(0, platform.nodeActions)
        assertEquals(action.copy(replayed = true), f.callTool("screen_action", args, "same-effect"))
        assertEquals(1, platform.gestures); assertEquals(1, platform.captures)
    }
    @Test fun ordinaryObserveMissingWitnessStopsAfterOneVisualAttempt() {
        val f = Fixture()
        assertEquals(DispatchOutcome.NotExecuted("VISUAL_WINDOW_UNVERIFIABLE_NOT_EXECUTED"),
            f.callTool("screen", """{"operation":"observe"}""", "observe"))
        assertEquals(1, platform.windowReads); assertEquals(1, platform.visualReads)
        assertEquals(0, platform.captures); assertEquals(0, platform.gestures)
    }
    @Test fun ordinaryObserveDoesNotCaptureForHealthyNodesOrTargetMismatch() {
        val f = Fixture(); platform.rootPackage = target
        val nodes = f.callTool("screen", """{"operation":"observe","target_package":"$target"}""", "nodes") as DispatchOutcome.Confirmed
        val json = JSONObject(nodes.payload)
        assertTrue(json.has("observation_id")); assertTrue(json.has("nodes")); assertFalse(json.has("capture_id"))
        platform.rootPackage = "other.app"
        assertEquals(DispatchOutcome.NotExecuted("TARGET_PACKAGE_MISMATCH_NOT_EXECUTED"),
            f.callTool("screen", """{"operation":"observe","target_package":"$target"}""", "mismatch"))
        assertEquals(0, platform.visualReads); assertEquals(0, platform.captures); assertEquals(0, platform.gestures)
    }
    @Test fun ordinaryObserveVisualFallbackStillRejectsAWitnessForTheWrongTarget() {
        val f = Fixture()
        platform.visual = GuiVisualWindow("wm-token", "other.app", 10222,
            GuiBounds(0, 0, 1, 1), GuiBounds(0, 0, 1, 1), 0, emptyList())
        assertEquals(DispatchOutcome.NotExecuted("TARGET_PACKAGE_MISMATCH_NOT_EXECUTED"),
            f.callTool("screen", """{"operation":"observe","target_package":"$target"}""", "wrong-window"))
        assertEquals(1, platform.visualReads); assertEquals(0, platform.captures); assertEquals(0, platform.gestures)
    }

    @Test fun implicitSelfScreenshotRetainsNarrowTargetAndDoesNotAskForExternalLocation() {
        val f = Fixture(TaskSurfacePreference.ASK)
        platform.rootPackage = service.packageName
        assertTrue(f.callTool("screen", "{\"operation\":\"observe\",\"target_package\":\"${service.packageName}\"}", "self") is DispatchOutcome.Confirmed)
        val image = f.callTool("screen", "{\"operation\":\"screenshot\"}", "visual") as DispatchOutcome.Confirmed
        assertTrue(JSONObject(image.payload).has("capture_id"))
        assertEquals(0, f.questions)
        assertEquals(1, platform.captures)
    }
    @Test fun mismatchedTargetAndObservationNeverReplaceTheHeldSession() {
        val f = Fixture()
        platform.rootPackage = target
        val first = f.callTool("screen", "{\"operation\":\"observe\",\"target_package\":\"$target\"}", "observe") as DispatchOutcome.Confirmed
        val id = JSONObject(first.payload).getString("observation_id")
        assertEquals(DispatchOutcome.NotExecuted("OBSERVATION_TARGET_MISMATCH_NOT_EXECUTED"),
            f.callTool("screen_action", "{\"operation\":\"tap\",\"node_id\":0,\"observation_id\":\"$id\",\"target_package\":\"other.app\"}", "wrong-target"))
        assertEquals(DispatchOutcome.NotExecuted("OBSERVATION_ID_MISMATCH"),
            f.callTool("screen_action", "{\"operation\":\"tap\",\"node_id\":0,\"observation_id\":\"wrong\"}", "wrong-id"))
        assertTrue(f.callTool("screen_action", "{\"operation\":\"tap\",\"node_id\":0,\"observation_id\":\"$id\"}", "correct") is DispatchOutcome.Confirmed)
    }
    @Test fun revocationRejectsOldObservationAndFreshObservationCanRecoverAfterReconnection() {
        val f = Fixture()
        platform.rootPackage = target
        val first = f.callTool("screen", "{\"operation\":\"observe\",\"target_package\":\"$target\"}", "before") as DispatchOutcome.Confirmed
        val id = JSONObject(first.payload).getString("observation_id")
        platform.enabled = false
        assertTrue(f.callTool("screen_action", "{\"operation\":\"tap\",\"node_id\":0,\"observation_id\":\"$id\"}", "revoked") is DispatchOutcome.NotExecuted)
        assertTrue(f.callTool("screen", "{\"operation\":\"observe\",\"target_package\":\"other.app\"}", "still-disabled") is DispatchOutcome.NotExecuted)
        platform.enabled = true
        GuiRuntime.connected(service)
        platform.rootPackage = target
        val fresh = f.callTool("screen", "{\"operation\":\"observe\",\"target_package\":\"$target\"}", "recovered") as DispatchOutcome.Confirmed
        assertNotEquals(id, JSONObject(fresh.payload).getString("observation_id"))
        assertEquals(DispatchOutcome.NotExecuted("OBSERVATION_ID_MISMATCH"),
            f.callTool("screen_action", "{\"operation\":\"tap\",\"node_id\":0,\"observation_id\":\"$id\"}", "old"))
    }

    @Test fun defaultScreenshotTargetSurvivesRevocationAndPendingCaptureDrain() {
        val f = Fixture()
        platform.rootPackage = target
        val observed = f.callTool("screen", "{\"operation\":\"observe\",\"target_package\":\"$target\"}", "before-drain") as DispatchOutcome.Confirmed
        val id = JSONObject(observed.payload).getString("observation_id")
        val held = ReflectionHelpers.getField<GuiRunSession>(f.scope, "current")
        platform.holdCapture = true
        assertTrue(GuiRuntime.approveReads(held.lease, GuiReadApproval(0, 1)) is GuiResult.Value)
        val pending = GuiRuntime.screenshot(held.lease, id)
        assertFalse(pending.isDone)
        GuiRuntime.disconnected(service); GuiRuntime.connected(service)
        assertEquals(DispatchOutcome.NotExecuted("FOREGROUND_DRAIN_PENDING_NOT_EXECUTED"),
            f.callTool("screen", "{\"operation\":\"screenshot\"}", "wait-for-drain"))
        platform.heldFailure!!(1)
        assertTrue(held.releaseConfirmed)
        platform.holdCapture = false; platform.rootPackage = "other.app"
        assertEquals(DispatchOutcome.NotExecuted("TARGET_PACKAGE_MISMATCH_NOT_EXECUTED"),
            f.callTool("screen", "{\"operation\":\"screenshot\"}", "after-drain"))
        assertEquals(1, platform.captures)
    }
    @Test fun sessionUnknownCannotBeHiddenByRevocationAndFreshReadOrLaunch() {
        val f = Fixture()
        platform.rootPackage = target
        assertTrue(f.callTool("screen", "{\"operation\":\"observe\",\"target_package\":\"$target\"}", "before-unknown") is DispatchOutcome.Confirmed)
        val held = ReflectionHelpers.getField<GuiRunSession>(f.scope, "current")
        held.onCentralUnknown()
        GuiRuntime.disconnected(service); GuiRuntime.connected(service)
        val reads = platform.rootReads
        assertEquals(DispatchOutcome.NotExecuted("GUI_PREVIOUS_OPERATION_UNCONFIRMED"),
            f.callTool("screen", "{\"operation\":\"observe\"}", "fresh"))
        assertEquals(DispatchOutcome.NotExecuted("GUI_PREVIOUS_OPERATION_UNCONFIRMED"), f.call("launch-after-unknown"))
        assertEquals(reads, platform.rootReads)
        assertEquals(0, platform.launches)
        assertSame(held, ReflectionHelpers.getField<GuiRunSession>(f.scope, "current"))
    }
    @Test fun advertisedLaunchIsExactWriteAndPreparingNeverTouchesAndroid() {
        val f = Fixture()
        val tool = f.scope.tools.single { it.definition.name == "launch_app" }
        assertEquals(ToolEffect.WRITE, tool.definition.effect)
        assertEquals(GuiScreenToolFactory.CAPABILITY, tool.definition.capability)
        val prepared = tool.prepare(tool.definition.schema.parse("{\"package_name\":\"$target\"}"))
        assertEquals(GuiAppLaunch(target).effect(GuiOwner("s", "r")), prepared.writeEffect)
        assertEquals(0, platform.resolutions)
        assertEquals(0, platform.launches)
        assertEquals(0, f.questions)
        listOf("bad package", "https://example.com", "com.foo;input").forEach { invalid ->
            try { GuiAppLaunch(invalid); fail(invalid) } catch (_: IllegalArgumentException) { }
        }
    }
    @Test fun nativeLaunchReceiptNeverClaimsTheTargetWindowWasVerified() {
        val f = Fixture()
        val confirmed = f.call() as DispatchOutcome.Confirmed
        val payload = JSONObject(confirmed.payload)
        assertFalse(confirmed.isError)
        assertEquals("PLATFORM_LAUNCH_ACCEPTED_NOT_VERIFIED", payload.getString("status"))
        assertTrue(payload.getBoolean("launch_request_accepted"))
        assertEquals("NOT_VERIFIED", payload.getString("target_window_state"))
        assertTrue(payload.getBoolean("verification_required")); assertFalse(payload.getBoolean("verified_ui_result"))
        assertTrue(payload.getString("next_action").contains("不代表应用界面或目标页面已显示"))
        assertTrue(payload.getString("next_action").contains("截图或窗口见证仍失败时停止屏幕操作"))
        val replay = f.call() as DispatchOutcome.Confirmed
        assertTrue(replay.replayed); assertEquals(confirmed.payload, replay.payload)
        assertEquals(1, platform.launches); assertEquals(0, platform.rootReads); assertEquals(0, platform.captures)
        platform.rootPackage = null
        assertTrue(f.callTool("screen", """{"operation":"observe"}""", "unreadable") is DispatchOutcome.NotExecuted)
        assertTrue(platform.rootReads > 0); assertEquals(0, platform.nodeActions); assertEquals(0, platform.captures)
        assertEquals(confirmed.payload, (f.call() as DispatchOutcome.Confirmed).payload)
        assertEquals(1, platform.launches)
    }

    @Test fun ordinaryLaunchFromAssistantNeedsNoObservationAndUsesCentralLedgerOnce() {
        val f = Fixture()
        assertTrue(f.call() is DispatchOutcome.Confirmed)
        assertTrue(f.call() is DispatchOutcome.Confirmed)
        assertEquals(1, platform.launches)
        assertEquals(0, platform.rootReads)
        assertEquals(target, platform.delivered!!.component!!.packageName)
        assertTrue(platform.delivered!!.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
    }
    @Test fun selfHomeRejectionDoesNotPreventNativeLaunchThenFreshExternalObserveInSameDispatcher() {
        val f = Fixture()
        platform.rootPackage = service.packageName
        val self = f.callTool("screen", "{\"operation\":\"observe\",\"target_package\":\"${service.packageName}\"}", "self") as DispatchOutcome.Confirmed
        val selfId = JSONObject(self.payload).getString("observation_id")
        assertTrue(f.callTool("screen_action", "{\"operation\":\"home\",\"observation_id\":\"$selfId\",\"target_package\":\"${service.packageName}\"}", "home") is DispatchOutcome.NotExecuted)
        assertTrue(f.call() is DispatchOutcome.Confirmed)
        val external = f.callTool("screen", "{\"operation\":\"observe\"}", "external") as DispatchOutcome.Confirmed
        val observed = JSONObject(external.payload)
        assertEquals(target, observed.getString("package_name"))
        assertNotEquals(selfId, observed.getString("observation_id"))
        assertEquals(1, platform.launches)
        assertTrue(shadowOf(service).globalActionsPerformed.isEmpty())
    }
    @Test fun externalLaunchStillUsesTheBaseLocationAfterASelfRoute() {
        val f = Fixture(TaskSurfacePreference.BACKGROUND)
        assertTrue(f.location.route(service.packageName, false) { false } is TaskSurfaceDecision.Ready)
        assertTrue(f.call() is DispatchOutcome.NotExecuted)
        assertEquals(0, platform.resolutions)
        assertEquals(0, platform.launches)
    }
    @Test fun askIsAnsweredThroughExistingLocationHostWithoutChangingPreferences() {
        val f = Fixture(TaskSurfacePreference.ASK)
        assertTrue(f.call() is DispatchOutcome.Confirmed)
        assertEquals(1, f.questions)
        assertEquals(1, platform.launches)
    }
    @Test fun cancelledLocationCannotBeBypassedByEarlierSelfRouting() {
        val f = Fixture(TaskSurfacePreference.ASK, answer = null)
        f.location.route(service.packageName, false) { false }
        assertTrue(f.call() is DispatchOutcome.NotExecuted)
        assertEquals(1, f.questions)
        assertEquals(0, platform.resolutions)
        assertEquals(0, platform.launches)
    }
    @Test fun foregroundBusyDoesNotResolveLaunchOrStealAnotherOwner() {
        val held = (GuiRuntime.openForUser(GuiOwner("other", "other")) as GuiResult.Value).value
        try {
            assertTrue(Fixture().call() is DispatchOutcome.NotExecuted)
            assertEquals(0, platform.resolutions)
            assertEquals(0, platform.launches)
        } finally { held.close() }
    }
    @Test fun forgedOwnerAuthorizationCancellationAndClosedScopeNeverLaunch() {
        val f = Fixture()
        assertTrue(f.call("auth", task = TaskAuthorization("s", "r", emptySet())) is DispatchOutcome.NotExecuted)
        assertTrue(f.call("owner", token = owner()) is DispatchOutcome.NotExecuted)
        assertTrue(f.call("cancel", cancelled = { true }) is DispatchOutcome.NotExecuted)
        f.scope.close()
        assertTrue(f.call("closed") is DispatchOutcome.NotExecuted)
        assertEquals(0, platform.launches)
    }
    @Test fun lockAndPermissionRevocationDuringResolutionAreRecheckedBeforeLaunch() {
        val f = Fixture()
        platform.beforeResolve = { platform.unlocked = false }
        assertTrue(f.call("locked") is DispatchOutcome.NotExecuted)
        assertEquals(0, platform.launches)
        f.scope.close()
        platform.unlocked = true
        val permission = Fixture()
        platform.beforeResolve = { platform.enabled = false }
        assertTrue(permission.call("permission") is DispatchOutcome.NotExecuted)
        assertEquals(2, platform.resolutions)
        assertFalse(platform.enabled)
        assertEquals(0, platform.launches)
    }
    @Test fun cancellationDuringPackageResolutionNeverReachesStartActivity() {
        val f = Fixture()
        var cancelled = false
        platform.beforeResolve = { cancelled = true }
        assertTrue(f.call(cancelled = { cancelled }) is DispatchOutcome.NotExecuted)
        assertEquals(1, platform.resolutions)
        assertEquals(0, platform.launches)
    }
    @Test fun missingOrDifferentResolvedApplicationNeverStarts() {
        val f = Fixture()
        platform.launchable = false
        assertTrue(f.call("missing") is DispatchOutcome.NotExecuted)
        platform.launchable = true
        platform.resolvedPackage = "different.app"
        assertTrue(f.call("different") is DispatchOutcome.NotExecuted)
        assertEquals(0, platform.launches)
    }
    @Test fun unknownLaunchIsNotRetriedWithANewCallId() {
        val f = Fixture()
        platform.failure = IllegalStateException("unknown binder delivery")
        assertEquals(DispatchOutcome.Unknown("APPLICATION_LAUNCH_UNCONFIRMED"), f.call("first"))
        assertEquals(1, platform.launches)
        platform.failure = null
        assertEquals(DispatchOutcome.Unknown("unknown_effect_protected"), f.call("second"))
        assertEquals(1, platform.resolutions)
        assertEquals(1, platform.launches)
    }
    @Test fun launchRequiresExactLeaseTargetAndRetiresOldObservations() {
        val session = (GuiRuntime.openForUser(GuiOwner("s", "r"), target) as GuiResult.Value).value
        try {
            assertTrue(GuiRuntime.launchApp(session.lease, GuiAppLaunch("different.app")) is GuiResult.Rejected)
            val observation = GuiObservation("old", target, 7, 0, 0, emptyList(), true)
            session.lease.observation = observation
            session.lease.actions += GuiAction("old", GuiOperation.HOME)
            assertTrue(GuiRuntime.launchApp(session.lease, GuiAppLaunch(target)) is GuiResult.Value)
            assertNull(session.lease.observation)
            assertTrue(session.lease.actions.isEmpty())
            assertEquals(1, platform.launches)
        } finally { session.close() }
    }
}
