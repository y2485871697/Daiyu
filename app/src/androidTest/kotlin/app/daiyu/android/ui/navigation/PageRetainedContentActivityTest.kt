package app.daiyu.android.ui.navigation

import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.unit.dp
import androidx.test.platform.graphics.HardwareRendererCompat
import app.daiyu.android.ui.screens.chat.conversation.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.daiyu.android.WiredActivityTestCase
import app.daiyu.android.diagnostics.NavigationFrameWork
import app.daiyu.android.diagnostics.NavigationFrameWork.Phase as NavigationPhase
import app.daiyu.android.awaitControl
import app.daiyu.android.data.model.AppearanceSettings
import app.daiyu.android.ui.app.AgentAppTheme

class PageRetainedContentActivityTest : WiredActivityTestCase() {
    private fun awaitOrdinaryReturnCommit(committed: () -> Boolean) {
        ui.waitUntil(5_000) {
            var reached = false
            instrumentation.runOnMainSync { reached = committed() }
            if (!reached) ui.mainClock.advanceTimeByFrame()
            reached
        }
    }

    private class Parent : LifecycleOwner {
        val registry = LifecycleRegistry(this)
        override val lifecycle: Lifecycle get() = registry
    }

    private lateinit var parent: Parent
    private var route by mutableStateOf("chat")
    private var scopeKey by mutableStateOf(0)
    private var mounts = 0
    private var disposals = 0
    private val rootEvents = mutableListOf<String>()
    private var rootMeasures = 0
    private var rootPlaces = 0
    private var rootDraws = 0
    private var coverStack: Throwable? = null
    private var lastInset = -1
    private var measureInput by mutableStateOf(0)
    private var rootBacks = 0
    private var detailBacks = 0
    private var rootActive = false
    private var rootCompositions = 0
    private var parentRevision by mutableStateOf(0)
    private var observedRevision = -1
    private var rootOwner: LifecycleOwner? = null
    private val owners = mutableListOf<LifecycleOwner>()

    private fun mount() {
        mainThread {
            parent = Parent().also { it.registry.currentState = Lifecycle.State.RESUMED }
            activity.setContent {
                AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                    CompositionLocalProvider(LocalLifecycleOwner provides parent) {
                        val rendered = route
                        val revision = parentRevision
                        PageBackGestureHost(
                            routeKey = rendered, contentKey = rendered,
                            canNavigateBack = rendered != "chat",
                            swipeDismissEnabled = true, predictiveBackEnabled = true,
                            animateBackEnabled = false,
                            dispatchBack = { activity.onBackPressedDispatcher.onBackPressed() },
                            backTargetKey = if (rendered == "chat") null else "chat",
                            retainedRootKey = "chat", retainedRootScopeKey = scopeKey,
                            retainedRootContent = rememberRetainedRootContent(revision) { { active ->
                                val owner = LocalLifecycleOwner.current
                                DisposableEffect(Unit) {
                                    mounts++
                                    owners.add(owner)
                                    onDispose { disposals++ }
                                }
                                SideEffect {
                                    rootOwner = owner
                                    rootActive = active
                                    observedRevision = revision
                                    rootCompositions++
                                    rootEvents.add("commit(active=$active,revision=$revision)")
                                }
                                PageBackHandler { rootBacks++ }
                                Box(Modifier.fillMaxSize().layout { measurable, constraints ->
                                    // A new input requests a real remeasure, not just a recomposition.
                                    val inset = measureInput
                                    rootMeasures++
                                    rootEvents.add("measure(inset=$inset,committedActive=$rootActive)")
                                    if (!rootActive && inset != 0 && coverStack == null) {
                                        coverStack = Throwable("first covered measure")
                                    }
                                    lastInset = inset
                                    val width = (constraints.maxWidth - inset).coerceAtLeast(0)
                                    val child = measurable.measure(constraints.copy(minWidth = width, maxWidth = width))
                                    layout(child.width, child.height) { rootPlaces++; child.place(0, 0) }
                                }.drawWithContent { rootDraws++; drawContent() }
                                    .background(Color.Red).testTag("retained-root"))
                            } },
                        ) {
                            if (rendered != "chat") {
                                PageBackHandler { detailBacks++; route = "chat" }
                                Box(Modifier.fillMaxSize().background(Color.Blue).testTag("detail-root"))
                            }
                        }
                    }
                }
            }
        }
        dismissIme()
        ui.waitForIdle()
    }

    fun testRootRemainsOneMeasuredInstanceAcrossHiddenPagesAndImmediateReturn() {
        mount()
        val original = ui.onNodeWithTag("retained-root").fetchSemanticsNode().id
        val owner = checkNotNull(rootOwner)
        assertTrue(rootActive)
        assertEquals(Lifecycle.State.RESUMED, owner.lifecycle.currentState)
        // Losing ownership must be published once before checking destination-only updates.
        var coveredCount: Int? = null
        for (next in listOf("settings", "providers", "models")) {
            mainThread { route = next }
            ui.onNodeWithTag("detail-root").assertIsDisplayed()
            val committed = ui.runOnIdle { rootCompositions }
            coveredCount?.let { assertEquals("destination-only change re-entered hidden root: $next $rootEvents", it, committed) }
            coveredCount = committed
            ui.onNodeWithTag("retained-root").assertDoesNotExist()
            assertEquals(1, mounts)
            assertEquals(0, disposals)
            assertFalse(rootActive)
            assertEquals(Lifecycle.State.CREATED, owner.lifecycle.currentState)
        }
        mainThread {
            activity.onBackPressedDispatcher.onBackPressed()
            assertEquals("chat", route)
        }
        ui.onNodeWithTag("retained-root").assertIsDisplayed()
        assertEquals(original, ui.onNodeWithTag("retained-root").fetchSemanticsNode().id)
        assertSame(owner, rootOwner)
        assertEquals(1, mounts)
        assertEquals(0, disposals)
        assertEquals(1, detailBacks)
        assertEquals(0, rootBacks)
        assertTrue(rootActive)
        assertEquals(Lifecycle.State.RESUMED, owner.lifecycle.currentState)
    }

    // Separate destination churn inside the host from replacement of a caller's
    // captured content. The original mount() above still tests both together.
    fun testRouteChangesWithOneStableRetainedContentOwner() {
        var commits = 0
        val stable: @androidx.compose.runtime.Composable (Boolean) -> Unit = { active ->
            SideEffect { commits++; rootActive = active }
            PageBackHandler { rootBacks++ }
            Box(Modifier.fillMaxSize().testTag("stable-root"))
        }
        mainThread {
            activity.setContent {
                AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                    val current = route
                    PageBackGestureHost(routeKey = current, contentKey = current,
                        canNavigateBack = current != "chat", swipeDismissEnabled = true,
                        predictiveBackEnabled = true, animateBackEnabled = false, dispatchBack = {},
                        backTargetKey = if (current == "chat") null else "chat",
                        retainedRootKey = "chat", retainedRootContent = stable) {
                        if (current != "chat") Box(Modifier.fillMaxSize().testTag("stable-detail"))
                    }
                }
            }
        }
        val original = node("stable-root").assertIsDisplayed().fetchSemanticsNode().id
        mainThread { route = "settings" }
        node("stable-detail").assertIsDisplayed()
        val covered = ui.runOnIdle { assertFalse(rootActive); commits }
        for (next in listOf("providers", "models")) {
            mainThread { route = next }
            node("stable-root").assertDoesNotExist()
            ui.runOnIdle { assertEquals("stable owner: $next", covered, commits) }
        }
        mainThread { route = "chat" }
        assertEquals(original, node("stable-root").assertIsDisplayed().fetchSemanticsNode().id)
        ui.runOnIdle { assertTrue(rootActive) }
    }

    fun testParentUpdatesReachTheSameVisibleAndRestoredRoot() {
        mount()
        ui.runOnIdle { assertEquals(0, observedRevision); parentRevision = 1 }
        ui.runOnIdle { assertEquals(1, observedRevision); route = "settings" }
        ui.onNodeWithTag("detail-root").assertIsDisplayed()
        ui.runOnIdle { parentRevision = 2 }
        ui.runOnIdle {
            assertEquals("real parent input must still reach a covered root", 2, observedRevision)
            route = "chat"
        }
        ui.onNodeWithTag("retained-root").assertIsDisplayed()
        ui.runOnIdle {
            assertEquals(2, observedRevision)
            assertEquals(1, mounts)
            assertEquals(0, disposals)
        }
    }

    fun testCoveredRootDoesNotMeasureUntilTheSameInstanceReturns() {
        mount()
        val original = ui.onNodeWithTag("retained-root").fetchSemanticsNode().id
        val owner = checkNotNull(rootOwner)
        val measured = ui.runOnIdle { rootMeasures }
        val placed = ui.runOnIdle { rootPlaces }
        val drawn = ui.runOnIdle { rootDraws }
        mainThread { route = "settings"; measureInput++ }
        ui.onNodeWithTag("detail-root").assertIsDisplayed()
        mainThread {
            rootEvents.add("after-cover(m=$rootMeasures,p=${rootPlaces-placed},d=${rootDraws-drawn})")
            measureInput++
        }
        ui.runOnIdle {
            rootEvents.add("after-inset(m=$rootMeasures,p=${rootPlaces-placed},d=${rootDraws-drawn})")
            val failure = coverStack
            if (failure != null) android.util.Log.w("RetainedMeasure", rootEvents.toString(), failure)
            val chain = failure?.stackTrace?.filter { it.className.startsWith("androidx.compose.ui.node.") }
                ?.take(24)?.joinToString(" > ") { "${it.className.substringAfterLast('.')}.${it.methodName}" }
            assertEquals("cover + inset, then covered inset: $rootEvents chain=$chain", measured, rootMeasures)
            assertEquals(placed, rootPlaces)
            assertEquals(drawn, rootDraws)
            assertEquals(Lifecycle.State.CREATED, owner.lifecycle.currentState)
            assertEquals(0, disposals)
        }
        mainThread { route = "chat" }
        ui.onNodeWithTag("retained-root").assertIsDisplayed()
        assertEquals(original, ui.onNodeWithTag("retained-root").fetchSemanticsNode().id)
        ui.runOnIdle {
            assertTrue(rootMeasures > measured)
            assertEquals(measureInput, lastInset)
            assertSame(owner, rootOwner)
            assertEquals(1, mounts)
        }
    }

    private val localCompositions = IntArray(5)
    private var observedActive = true

    @androidx.compose.runtime.Composable
    private fun ActiveLocalProbe() {
        val value = LocalPageContentActive.current
        SideEffect { localCompositions[0]++; observedActive = value }
    }

    @androidx.compose.runtime.Composable
    private fun GestureLocalProbe() {
        val value = LocalPageBackGesture.current
        SideEffect { localCompositions[1]++; observedGesture = value }
    }

    private var observedGesture: PageBackGestureState? = null

    @androidx.compose.runtime.Composable
    private fun StackLocalProbe() {
        val value = LocalPageBackStackPath.current
        SideEffect { localCompositions[2]++; observedPath = value }
    }

    private var observedPath: PageBackStackPath? = null

    @androidx.compose.runtime.Composable
    private fun PreviewLocalProbe() {
        val value = LocalPageBackPreviewFrame.current
        SideEffect { localCompositions[3]++; observedPreview = value }
    }

    private var observedPreview: PageBackPreviewLayers.Frame? = null

    @androidx.compose.runtime.Composable
    private fun UnreadLocalProbe() {
        SideEffect { localCompositions[4]++ }
    }

    fun testDynamicNavigationLocalsOnlyRecomposeTheirSeparateConsumerScopes() {
        var active by mutableStateOf(true)
        var gestureEnabled by mutableStateOf(true)
        var stackEnabled by mutableStateOf(true)
        var previewEnabled by mutableStateOf(true)
        // A stable provider child with five independent restart scopes. None reads the
        // control state; static locals would invalidate all five, including unread.
        val probes: @androidx.compose.runtime.Composable () -> Unit = {
            ActiveLocalProbe()
            GestureLocalProbe()
            StackLocalProbe()
            PreviewLocalProbe()
            UnreadLocalProbe()
        }
        mainThread {
            activity.setContent {
                AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                    PageBackGestureHost("local-probes", canNavigateBack = false,
                        swipeDismissEnabled = false, predictiveBackEnabled = false,
                        animateBackEnabled = false, dispatchBack = {}, captureFromContent = true) {
                        val gesture = checkNotNull(LocalPageBackGesture.current)
                        val stack = checkNotNull(LocalPageBackStackPath.current)
                        val preview = checkNotNull(LocalPageBackPreviewFrame.current)
                        CompositionLocalProvider(
                            LocalPageContentActive provides active,
                            LocalPageBackGesture provides gesture.takeIf { gestureEnabled },
                            LocalPageBackStackPath provides stack.takeIf { stackEnabled },
                            LocalPageBackPreviewFrame provides preview.takeIf { previewEnabled },
                            content = probes,
                        )
                    }
                }
            }
        }
        dismissIme()
        ui.waitForIdle()
        assertNotNull(observedGesture)
        assertNotNull(observedPath)
        assertNotNull(observedPreview)
        val changes: List<() -> Unit> = listOf(
            { active = !active }, { gestureEnabled = !gestureEnabled },
            { stackEnabled = !stackEnabled }, { previewEnabled = !previewEnabled },
        )
        // Both directions, no emulator timing threshold: only actual committed compositions.
        repeat(2) {
            changes.forEachIndexed { consumer, change ->
                val before = localCompositions.copyOf()
                mainThread { change() }
                ui.waitForIdle()
                mainThread {
                    localCompositions.indices.forEach { scope ->
                        if (scope == consumer) assertTrue("consumer $scope must observe its local change",
                            localCompositions[scope] > before[scope])
                        else assertEquals("unrelated scope $scope changed for local $consumer",
                            before[scope], localCompositions[scope])
                    }
                }
            }
        }
        assertNotNull(observedGesture)
        assertNotNull(observedPath)
        assertNotNull(observedPreview)
    }

    fun testRealMainChatReturnReusesRowsAndSidebarDismissStillRefreshesImmediately() {
        val runtime = app.daiyu.android.diagnostics.RuntimeDiagnostics
        val recorder = app.daiyu.android.diagnostics.BackPerformance.recorder
        val previousEnabled = runtime.enabled
        assertFalse(app.daiyu.android.BuildConfig.JANK_DIAGNOSTICS)
        runtime.enabled = false
        runtime.clear()
        fun recordSynchronous(startWindow: Boolean, expectedRefresh: Int = 1, expectedPublish: Int = 1, action: () -> Unit): org.json.JSONObject {
            if (startWindow) runtime.clear()
            mainThread {
                if (startWindow) recorder.start(Any(), app.daiyu.android.diagnostics.BackPerformanceRecorder.Kind.BACK_PRESS)
                action()
                assertNotNull("return callback must start the ordinary automatic recorder", recorder.token())
                // Deterministic synthetic sample: count/path only, not an emulator timing assertion.
                recorder.frame(System.nanoTime(), 40_000_000L, 16_666_667L, 60f, LongArray(9))
                // Close in the same main-thread turn: later IO publications are not part of this assertion.
                recorder.end(app.daiyu.android.diagnostics.BackPerformanceRecorder.End.PAUSED)
            }
            val rows = runtime.export()
            val incidents = (0 until rows.length()).map { rows.getJSONObject(it) }
                .filter { it.optString("stage") == "BACK_PERFORMANCE" }
            assertEquals(1, incidents.size)
            val incident = incidents.single()
            val phases = incident.getJSONArray("phases")
            val refreshCount = (0 until phases.length()).map { phases.getJSONObject(it) }
                .filter { it.getString("phase") == "CHAT_REFRESH" }.sumOf { it.getInt("count") }
            val publishCount = (0 until phases.length()).map { phases.getJSONObject(it) }
                .filter { it.getString("phase") == "CHAT_PUBLISH" }.sumOf { it.getInt("count") }
            assertEquals("count synchronous refreshes, not merely visible compositions", expectedRefresh, refreshCount)
            assertEquals(expectedPublish, publishCount)
            assertFalse("unchanged rendered history must not perform another cold SHA", (0 until phases.length())
                .any { phases.getJSONObject(it).getString("phase") == "MESSAGE_ACTION_REVISION" })
            return incident
        }
        try {
            // Quiet, non-empty rendered history; no pending receipts/attachments/provider work.
            val conversation = fixture.database.create("default")
            val user = app.daiyu.android.domain.Message(app.daiyu.android.domain.MessageId("return-user"),
                conversation.id, app.daiyu.android.domain.RunId("return-run"), "user",
                listOf(app.daiyu.android.domain.MessageBlock.Text("body", "retained history ".repeat(256))),
                app.daiyu.android.domain.RunStatus.COMPLETED)
            val assistant = user.copy(id = app.daiyu.android.domain.MessageId("return-assistant"), role = "assistant",
                blocks = listOf(app.daiyu.android.domain.MessageBlock.Text("answer", "retained answer")),
                status = app.daiyu.android.domain.RunStatus.RUNNING)
            fixture.database.send(user, assistant)
            fixture.database.save(assistant.copy(status = app.daiyu.android.domain.RunStatus.COMPLETED))
            mainThread { activity.select(conversation) }
            awaitControl("message action snapshot admitted before warm returns") {
                !fixture.controller.dataBusy && app.daiyu.android.MainActivity::class.java
                    .getDeclaredField("messageActionSnapshot").apply { isAccessible = true }.get(activity) != null
            }
            setDraft("return refresh count draft")
            openSettings() // Keep production MainActivity content and its real returnToChat wiring.
            ui.waitForIdle()
            fun returnWithRetainedRows(): org.json.JSONObject {
                val advancing = ui.mainClock.autoAdvance
                ui.mainClock.autoAdvance = false
                try {
                    val before = ui.runOnUiThread { invokeHost(activity, "getChatState") as ChatScreenState }
                    runtime.clear()
                    ui.runOnUiThread { activity.onBackPressedDispatcher.onBackPressed() }
                    awaitOrdinaryReturnCommit { invokeHost(activity, "getRetainedPage") == "chat" }
                    return recordSynchronous(startWindow = false, expectedRefresh = 0, expectedPublish = 0) {
                        assertEquals("chat", invokeHost(activity, "getRetainedPage"))
                        assertEquals(false, invokeHost(activity, "getSidebarVisible"))
                        val after = invokeHost(activity, "getChatState") as ChatScreenState
                        assertSame("pure navigation must keep the published turns", before.turns, after.turns)
                        assertEquals(before.contentRevision, after.contentRevision)
                        assertEquals(before.scrollRequest, after.scrollRequest)
                        assertEquals(before.composer.text, after.composer.text)
                        assertNotNull("committed return has not reached transition idle", invokeHost(activity, "getChatReturnRefresh"))
                        assertTrue("the ready retained editor stays usable before idle", after.composer.enabled)
                        assertEquals(0, fixture.opens.get())
                    }
                } finally { ui.mainClock.autoAdvance = advancing }
            }
            fun awaitReturnRefresh() {
                ui.waitForIdle()
                awaitControl("transition idle consumes the return refresh") {
                    invokeHost(activity, "getChatReturnRefresh") == null
                }
            }
            val returned = returnWithRetainedRows()
            assertEquals("BACK_PRESS", returned.getString("kind"))
            assertTrue(returned.getBoolean("commit_attempted"))
            val returnedPhases = returned.getJSONArray("phases")
            val route = (0 until returnedPhases.length()).map { returnedPhases.getJSONObject(it) }
                .single { it.getString("phase") == "ROUTE" }
            assertEquals(1, route.getInt("count"))
            // route_changed is a later Compose observation; the committed route is asserted above.
            awaitReturnRefresh()
            awaitUniqueTag("chat-draft")
            assertDraft("return refresh count draft")
            for (page in listOf("permission-check", "skills", "providers")) {
                mainThread {
                    if (page == "skills") invokeHost(activity, "openSkillManagement")
                    else if (page == "providers") invokeHost(activity, "modelSettings")
                    else invokeHost(activity, "setRetainedPage", page)
                }
                ui.waitForIdle()
                returnWithRetainedRows()
                awaitReturnRefresh()
                awaitUniqueTag("chat-draft")
                assertDraft("return refresh count draft")
            }
            recordSynchronous(startWindow = true, expectedRefresh = 0, expectedPublish = 0) { invokeHost(activity, "returnToChat") }
            awaitReturnRefresh()
            for (full in listOf(false, true)) recordSynchronous(startWindow = true, expectedRefresh = if (full) 1 else 0) {
                val before = invokeHost(activity, "getChatState") as ChatScreenState
                invokeHost(activity, "returnToChat", false)
                val pending = checkNotNull(invokeHost(activity, "getChatReturnRefresh"))
                invokeHost(activity, "returnToChat", full)
                assertSame("same-owner return requests coalesce", pending, invokeHost(activity, "getChatReturnRefresh"))
                invokeHost(activity, "returnToChat", false)
                invokeHost(activity, "finishChatReturn", pending)
                invokeHost(activity, "finishChatReturn", pending)
                assertNull("settled work consumes the request exactly once", invokeHost(activity, "getChatReturnRefresh"))
                val after = invokeHost(activity, "getChatState") as ChatScreenState
                assertTrue("settled publication recalculates current composer admission", after.composer.enabled)
                assertEquals(before.composer.text, after.composer.text)
                assertEquals(before.scrollRequest, after.scrollRequest)
                if (!full) {
                    assertSame("settled pure return retains rows", before.turns, after.turns)
                    assertEquals(before.contentRevision, after.contentRevision)
                }
            }
            repeat(3) {
                recordSynchronous(startWindow = true) { invokeHost(activity, "refresh") }
            }
            // Keep the window open through real Compose work, not just the synchronous refresh.
            ui.waitForIdle()
            repeat(3) {
                runtime.clear()
                mainThread {
                    recorder.start(Any(), app.daiyu.android.diagnostics.BackPerformanceRecorder.Kind.BACK_PRESS)
                    retainedControls(activity).onTextChange("return warm binding $it")
                }
                ui.waitForIdle()
                assertDraft("return warm binding $it")
                mainThread {
                    recorder.frame(System.nanoTime(), 40_000_000L, 16_666_667L, 60f, LongArray(9))
                    recorder.end(app.daiyu.android.diagnostics.BackPerformanceRecorder.End.PAUSED)
                }
                val rows = runtime.export()
                val incident = (0 until rows.length()).map { rows.getJSONObject(it) }
                    .single { it.optString("stage") == "BACK_PERFORMANCE" }
                assertTrue("draft change must execute real compiler callbacks", incident.getBoolean("compose_observed"))
                val phases = incident.getJSONArray("phases")
                assertFalse("warm Compose binding must reuse the unchanged content match", (0 until phases.length())
                    .any { phases.getJSONObject(it).getString("phase") in setOf("MESSAGE_ACTION_MATCH", "MESSAGE_ACTION_REVISION") })
            }
            mainThread { retainedControls(activity).onTextChange("return refresh count draft") }
            ui.waitForIdle()
            dismissIme()
            ui.onNode(hasContentDescription("打开侧边栏") and hasClickAction()).performClick()
            ui.waitForIdle()
            recordSynchronous(startWindow = true) {
                assertEquals(true, invokeHost(activity, "getSidebarVisible"))
                invokeHost(activity, "dismissSidebar")
                assertEquals(false, invokeHost(activity, "getSidebarVisible"))
            }
            awaitUniqueTag("chat-draft")
            assertDraft("return refresh count draft")
            assertEquals(0, fixture.opens.get())
        } finally { runtime.clear(); runtime.enabled = previousEnabled }
    }

    // FirstChatModeTest completed setup in the package context. Each wired
    // controller has a different preference namespace and its own guide window.
    // Do not edit a draft via semantics behind it or relax the screenshot fence.
    private fun enterWiredChat() {
        node("first-mode").assertDoesNotExist()
        awaitUniqueTag("first-guide")
        val skip = node("guide-skip").assertIsDisplayed()
        awaitNodeWindowFocus(skip)
        skip.performClick()
        awaitVisualIdle()
        node("first-guide").assertDoesNotExist()
        awaitNodeWindowFocus(node("chat-draft").assertIsDisplayed())
    }

    fun testNavigationWorkSeparatesEntryAndRealSwipeReturn() {
        val drawingWasEnabled = HardwareRendererCompat.isDrawingEnabled()
        if (!drawingWasEnabled) HardwareRendererCompat.setDrawingEnabled(true)
        val phases = mutableSetOf<NavigationPhase>()
        val capture = NavigationFrameWork.Capture { phase, start, end ->
            check(end > start)
            phases.add(phase)
        }
        try {
            enterWiredChat()
            mainThread { NavigationFrameWork.attach(capture) }
            openSettings()
            captureScreenNode(ui.onNodeWithTag("page-back-surface"))
            mainThread {
                assertTrue("entry route change was not observed: $phases", NavigationPhase.ROUTE_CHANGE in phases)
                assertTrue("entry visual handoff was not observed: $phases", NavigationPhase.TRANSITION_SETUP in phases)
                assertFalse("entry cannot be a return draw: $phases", NavigationPhase.RETURN_PREVIEW_DRAW in phases)
                phases.clear()
            }
            ui.mainClock.autoAdvance = false
            val host = ui.onNodeWithTag("page-back-host")
            host.performTouchInput {
                down(Offset(width * .05f, height * .5f))
                moveTo(Offset(width * .8f, height * .5f), 180)
            }
            ui.mainClock.advanceTimeByFrame()
            ui.onNodeWithTag("page-back-target").assertExists()
            captureScreenNode(host, advanceAnimationClock = false)
            host.performTouchInput { up() }
            ui.mainClock.advanceTimeByFrame()
            assertEquals("chat", invokeHost(activity, "getRetainedPage"))
            ui.onNodeWithTag("page-back-departure").assertExists()
            captureScreenNode(host, advanceAnimationClock = false)
            mainThread {
                for (phase in listOf(NavigationPhase.ROUTE_CHANGE, NavigationPhase.TRANSITION_SETUP,
                    NavigationPhase.CHAT_LAYER_RECORD, NavigationPhase.RETURN_PREVIEW_DRAW)) {
                    assertTrue("expected $phase on a committed return; observed $phases", phase in phases)
                }
                assertFalse("return cannot be an entry draw: $phases", NavigationPhase.ENTRY_PREVIEW_DRAW in phases)
            }
            assertEquals(0, fixture.opens.get())
        } finally {
            instrumentation.runOnMainSync { NavigationFrameWork.detach(capture) }
            ui.mainClock.autoAdvance = true
            if (!drawingWasEnabled) HardwareRendererCompat.setDrawingEnabled(false)
        }
    }

    fun testRealChatReturnFirstDrawerSwipeAndControlsWorkBeforeMotionIdle() {
        val drawingWasEnabled = HardwareRendererCompat.isDrawingEnabled()
        if (!drawingWasEnabled) HardwareRendererCompat.setDrawingEnabled(true)
        try {
            enterWiredChat()
            setDraft("return interaction draft")
            openSettings()
            captureScreenNode(ui.onNodeWithTag("page-back-surface"))
            ui.mainClock.autoAdvance = false
            ui.onNodeWithTag("page-back-host").performTouchInput {
                down(Offset(width * .05f, height * .5f))
                moveTo(Offset(width * .8f, height * .5f), 180)
            }
            ui.mainClock.advanceTimeByFrame()
            ui.onNodeWithTag("page-back-target").assertExists()
            captureScreenNode(ui.onNodeWithTag("page-back-host"), advanceAnimationClock = false)
            ui.onNodeWithTag("page-back-host").performTouchInput { up() }
            ui.mainClock.advanceTimeByFrame()
            assertEquals("chat", invokeHost(activity, "getRetainedPage"))
            assertNotNull("heavy refresh still waits for motion idle", invokeHost(activity, "getChatReturnRefresh"))
            ui.onNodeWithTag("page-back-departure").assertExists()
            for (tag in listOf("chat-model", "chat-attach", "chat-reasoning", "chat-assistant", "chat-send")) {
                ui.onNodeWithTag(tag).assertIsEnabled()
            }
            ui.onNodeWithTag("chat-reasoning").performTouchInput { click() }
            ui.mainClock.advanceTimeByFrame()
            assertEquals("the live reasoning callback works before idle", true, invokeHost(activity, "getThinkingPicker"))
            instrumentation.runOnMainSync { invokeHost(activity, "setThinkingPicker", false) }
            ui.mainClock.advanceTimeByFrame()
            // One gesture, starting in the exposed chat, before advancing the return to idle.
            ui.onNodeWithTag("page-back-host").performTouchInput {
                down(Offset(width * .02f, height * .5f))
                moveTo(Offset(width * .6f, height * .5f), 180)
            }
            ui.mainClock.advanceTimeByFrame()
            ui.onNodeWithTag("conversation-drawer").assertIsDisplayed()
            assertNotNull("the first drawer drag works while return work is pending", invokeHost(activity, "getChatReturnRefresh"))
            instrumentation.runOnMainSync {
                val state = invokeHost(activity, "getChatState") as ChatScreenState
                invokeHost(activity, "publishChat", false, state.scrollRequest, false)
            }
            ui.mainClock.advanceTimeByFrame()
            ui.onNodeWithTag("chat-model").assertIsEnabled()
            ui.onNodeWithTag("chat-attach").assertIsEnabled()
            assertNotNull("publication does not consume the pending refresh", invokeHost(activity, "getChatReturnRefresh"))
            ui.onNodeWithTag("page-back-host").performTouchInput { up() }
            ui.mainClock.advanceTimeBy(1000)
            awaitControl("first drawer swipe opens the sidebar") { invokeHost(activity, "getSidebarVisible") == true }
            assertEquals(0, fixture.opens.get())
        } finally {
            ui.mainClock.autoAdvance = true
            if (!drawingWasEnabled) HardwareRendererCompat.setDrawingEnabled(false)
        }
    }

    fun testReturnAdmissionKeepsUnsynchronizedDataAndEditorDisabled() {
        setDraft("admission draft")
        fun admission() = ui.runOnUiThread {
            invokeHost(activity, "withComposerAdmission", (invokeHost(activity, "getChatState") as ChatScreenState).composer) as ComposerUi
        }
        assertTrue(admission().enabled)
        val data = app.daiyu.android.MainActivity::class.java.getDeclaredField("dataRevision").apply { isAccessible = true }
        val savedData = ui.runOnUiThread { data.getLong(activity) }
        val controls = retainedControls(activity)
        try {
            instrumentation.runOnMainSync {
                data.setLong(activity, savedData - 1)
                controls.onSend("admission draft")
            }
            assertFalse("a deferred refresh must not admit an unreconciled owner", admission().enabled)
            assertEquals("stale callbacks cannot submit with unreconciled data", 0, fixture.opens.get())
        } finally { instrumentation.runOnMainSync { data.setLong(activity, savedData) } }
        val current = ui.runOnUiThread { (invokeHost(activity, "getChatState") as ChatScreenState).composer }
        val stale = ui.runOnUiThread { invokeHost(activity, "withComposerAdmission", current.copy(editorGeneration = current.editorGeneration - 1)) as ComposerUi }
        assertFalse("an older editor cannot regain admission", stale.enabled)
        assertTrue("the synchronized current editor remains usable", admission().enabled)
        assertEquals(0, fixture.opens.get())
    }

    fun testRealSettingsScrollImmediatelyIntoReconnectAndBackKeepsSavedPosition() {
        openSettings()
        ui.waitForIdle()
        ui.mainClock.autoAdvance = false
        try {
            val list = ui.onNodeWithTag("page:设置")
            list.performTouchInput {
                val start = Offset(width * .5f, height * .55f)
                down(start)
                moveTo(start - Offset(0f, 90f), 160)
                advanceEventTime(200)
                up()
            }
            ui.mainClock.advanceTimeByFrame()
            val row = ui.onNodeWithTag("settings-row:错误重连")
            val saved = list.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].value()
            val rowTop = row.fetchSemanticsNode().boundsInRoot.top
            assertTrue("test must leave the initial list position", saved > 0f)
            val click = checkNotNull(row.fetchSemanticsNode().config[SemanticsActions.OnClick].action)
            mainThread {
                assertTrue(click())
                assertEquals("reconnect-settings", invokeHost(activity, "getRetainedPage"))
            }
            ui.mainClock.advanceTimeBy(700)
            ui.onNodeWithTag("page-back-host").performTouchInput {
                val start = Offset(width * .1f, height * .5f)
                down(start); moveTo(start + Offset(width * .6f, 0f), 180); up()
            }
            repeat(4) {
                ui.mainClock.advanceTimeByFrame()
                assertEquals("settings", invokeHost(activity, "getRetainedPage"))
                assertEquals("saved list offset stays fixed during return", saved,
                    list.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].value(), .00002f)
                assertEquals("real row does not move vertically", rowTop, row.fetchSemanticsNode().boundsInRoot.top, 2f)
            }
            ui.mainClock.advanceTimeBy(1000)
            assertEquals(saved, list.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].value(), .00002f)
            assertEquals(rowTop, row.fetchSemanticsNode().boundsInRoot.top, 2f)
            assertEquals(0, fixture.opens.get())
        } finally { ui.mainClock.autoAdvance = true }
    }

    fun testPureChatReturnStillAdoptsVideoReceiptThatRequiredVisibleEditor() {
        val db = fixture.database
        val conversation = db.create("default")
        mainThread { activity.select(conversation) }
        awaitControl("selected conversation ready") {
            invokeHost(activity, "getChatState").let { it as ChatScreenState }.conversationKey == conversation.id.value
        }
        setDraft("accepted video caption")
        lateinit var editor: app.daiyu.android.ControllerVideoEditor
        mainThread {
            editor = (app.daiyu.android.MainActivity::class.java.getDeclaredField("videoUi").apply { isAccessible = true }
                .get(activity) as app.daiyu.android.ControllerVideoUi).editor()
        }
        assertTrue(editor.visible)
        openSettings()
        mainThread {
            val owner = app.daiyu.android.media.video.VideoAttachmentOwner(conversation.id.value, "return-video")
            val video = app.daiyu.android.media.video.VideoAttachment(owner,
                "12345678-1234-1234-1234-123456789abc", "video/mp4", 3, "a".repeat(64), 1000, 32, 24)
            val request = app.daiyu.android.VideoDraftRequest(conversation.id.value, owner, 1, editor.text, listOf(video))
            val user = app.daiyu.android.domain.Message(app.daiyu.android.domain.MessageId("return-video-user"),
                conversation.id, app.daiyu.android.domain.RunId("return-video-run"), "user",
                listOf(app.daiyu.android.domain.MessageBlock.Text("text", editor.text)),
                app.daiyu.android.domain.RunStatus.COMPLETED)
            val messageOwner = app.daiyu.android.media.video.MessageVideoOwner(conversation.id.value, user.id.value)
            val assistant = user.copy(id = app.daiyu.android.domain.MessageId("return-video-assistant"),
                role = "assistant", status = app.daiyu.android.domain.RunStatus.RUNNING)
            val saved = db.send(user, assistant, videoInputs = listOf(app.daiyu.android.model.videos.MessageVideoInput(
                messageOwner, listOf(app.daiyu.android.media.video.MessageVideoReference(messageOwner,
                    video.id, video.mime, video.bytes, video.sha256, video.durationMs, video.width, video.height)))))
            db.save(assistant.copy(status = app.daiyu.android.domain.RunStatus.COMPLETED))
            val receipt = app.daiyu.android.VideoDraftReceipt(request.conversation, owner, request.revision,
                request.videos, app.daiyu.android.VideoDraftOutcome.ACCEPTED, conversation.id.value)
            app.daiyu.android.ChatController::class.java.getDeclaredField("pendingVideoState")
                .apply { isAccessible = true }.set(fixture.controller,
                    app.daiyu.android.ChatController.VideoSendState(request, editor, receipt, saved))
            invokeHost(activity, "settleRetainedVideoReceipt")
            assertNotNull("hidden chat cannot adopt the receipt", fixture.controller.videoSendState())
            assertNull(app.daiyu.android.MainActivity::class.java.getDeclaredField("videoReceiptRequest")
                .apply { isAccessible = true }.get(activity))
            assertEquals(editor.text, (invokeHost(activity, "getChatState") as ChatScreenState).composer.text)
        }
        val advancing = ui.mainClock.autoAdvance
        ui.mainClock.autoAdvance = false
        try {
            ui.runOnUiThread { activity.onBackPressedDispatcher.onBackPressed() }
            awaitOrdinaryReturnCommit { invokeHost(activity, "getRetainedPage") == "chat" }
            ui.runOnUiThread {
                assertEquals("chat", invokeHost(activity, "getRetainedPage"))
                assertNotNull("navigation must wait for transition idle before adopting the receipt", fixture.controller.videoSendState())
            }
        } finally { ui.mainClock.autoAdvance = advancing }
        ui.waitForIdle()
        awaitControl("transition idle takes the video business refresh fallback") { fixture.controller.videoSendState() == null }
        awaitUniqueTag("chat-draft")
        assertDraft("")
        assertEquals(0, fixture.opens.get())
    }

    fun testRealMainChatReturnKeepsExpandedTrustedToolHeightAndLocalState() {
        val db = fixture.database
        val conversation = db.create("default")
        val user = app.daiyu.android.domain.Message(app.daiyu.android.domain.MessageId("handoff-user"),
            conversation.id, app.daiyu.android.domain.RunId("handoff-run"), "user",
            listOf(app.daiyu.android.domain.MessageBlock.Text("question", "检查返回时的工具卡片")),
            app.daiyu.android.domain.RunStatus.COMPLETED)
        val call = app.daiyu.android.domain.ToolInvocation(app.daiyu.android.domain.ToolCallId("handoff-call"),
            "start_child_tasks", """{"tasks":[{"profile_id":"review","prompt":"保留这段下发提示词"}]}""")
        val assistant = user.copy(id = app.daiyu.android.domain.MessageId("handoff-assistant"), role = "assistant",
            blocks = listOf(app.daiyu.android.domain.MessageBlock.Tool(call, """{"accepted":true}""")),
            status = app.daiyu.android.domain.RunStatus.RUNNING)
        db.send(user, assistant)
        var execution: app.daiyu.android.domain.runtime.RunExecutionOwner? = null
        val receiver = object : app.daiyu.android.domain.runtime.ReceiptBatchToolExecutor {
            override fun bindOwner(owner: app.daiyu.android.domain.runtime.RunExecutionOwner) { execution = owner }
            override fun execute(message: app.daiyu.android.domain.Message,
                invocations: List<app.daiyu.android.domain.ToolInvocation>, cancelled: () -> Boolean):
                List<app.daiyu.android.domain.tools.ToolDispatchResult> = error("no tool execution")
        }
        val runner = app.daiyu.android.domain.ChatRunner(app.daiyu.android.domain.ModelPort {
            object : app.daiyu.android.domain.ModelSession {
                override fun next(outputs: List<app.daiyu.android.domain.ToolOutput>,
                    sink: (app.daiyu.android.domain.ModelEvent) -> Unit) { }
                override fun cancel() { }
            }
        }, object : app.daiyu.android.domain.ConversationStore {
            override fun save(message: app.daiyu.android.domain.Message) { }
        }, app.daiyu.android.domain.BatteryTool { error("no legacy tool") },
            app.daiyu.android.domain.runtime.RunnerOptions(receiptBatchExecutor = receiver)) { }
        runner.run(assistant, emptyList())
        val parent = checkNotNull(execution)
        val group = app.daiyu.android.domain.delegation.childTaskCallGroup(conversation.id.value,
            assistant.runId.value, assistant.id.value, call.name, call.id.value)
        val record = app.daiyu.android.domain.delegation.ChildTaskRecord(
            app.daiyu.android.domain.delegation.ChildRunOwner(conversation.id.value, assistant.runId.value,
                group, 1, "handoff-child", "handoff-child-answer"), assistant.id.value, parent.ownerId, 0,
            "review", "保留这段下发提示词", display = app.daiyu.android.domain.delegation.ChildTaskDisplay(
                "审查", "review-model", "冻结模型"))
        val store = app.daiyu.android.storage.SQLiteChildTaskStore(db)
        store.enqueue(parent, listOf(record)); store.started(record)
        store.finished(record, app.daiyu.android.domain.delegation.ChildTaskStatus.COMPLETED, "不能替代提示词的结果", null)
        db.save(assistant.copy(status = app.daiyu.android.domain.RunStatus.COMPLETED))
        mainThread { activity.select(conversation) }
        awaitUniqueTag("work-process-header")
        fun node(tag: String) = ui.onNodeWithTag(tag, useUnmergedTree = true)
        node("work-process-header").performClick()
        awaitUniqueTag("tool-step-header:handoff-call")
        node("tool-step-header:handoff-call").performClick()
        awaitUniqueTag("tool-child-summary:handoff-child")
        node("tool-child-summary:handoff-child").performClick()
        ui.waitForIdle()
        node("tool-child-progress:handoff-child").assertTextEquals(record.prompt)
        val tags = listOf("tool-children:handoff-call", "tool-child-frame:handoff-child",
            "tool-child-summary:handoff-child", "tool-child-progress:handoff-child")
        val before = tags.associateWith { tag -> node(tag).fetchSemanticsNode().let {
            Triple(it.id, it.layoutInfo.coordinates.size.height, it.layoutInfo.coordinates.positionInRoot().y)
        } }
        fun assertRetained() {
            node("tool-child-progress:handoff-child").assertTextEquals(record.prompt)
            node("tool-child-summary:handoff-child").assert(SemanticsMatcher.expectValue(
                SemanticsProperties.StateDescription, "已展开"))
            tags.forEach { tag ->
                val current = node(tag).fetchSemanticsNode()
                val original = before.getValue(tag)
                assertEquals("$tag retains its composition", original.first, current.id)
                assertEquals("$tag retains measured height", original.second, current.layoutInfo.coordinates.size.height)
                assertEquals("$tag has no vertical handoff jump", original.third,
                    current.layoutInfo.coordinates.positionInRoot().y, 1f)
            }
        }
        openSettings()
        ui.waitForIdle()
        node("tool-children:handoff-call").assertIsNotDisplayed()
        ui.onNodeWithTag("tool-children:handoff-call", useUnmergedTree = false).assertDoesNotExist()
        val advancing = ui.mainClock.autoAdvance
        ui.mainClock.autoAdvance = false
        try {
            ui.runOnUiThread { activity.onBackPressedDispatcher.onBackPressed() }
            awaitOrdinaryReturnCommit { invokeHost(activity, "getRetainedPage") == "chat" }
            repeat(4) {
                ui.mainClock.advanceTimeByFrame()
                assertRetained()
            }
        } finally { ui.mainClock.autoAdvance = advancing }
        ui.waitForIdle()
        awaitControl("return refresh consumed") { invokeHost(activity, "getChatReturnRefresh") == null }
        assertRetained()
        assertEquals("return and retained reads do not open a model session", 0, fixture.opens.get())
    }

    fun testRealChatOrdinaryReturnDrawsLiveContentWithoutRemount() = assertRealChatReturn(swipe = false)

    fun testRealChatSwipeReturnDrawsLiveContentWithoutRemount() = assertRealChatReturn(swipe = true)

    private fun awaitFrozenPixels(source: () -> PageBackPreviewLayers.Frame?) {
        // A stopped Compose clock must still submit the real draw and drain the frozen copy.
        captureScreenNode(ui.onNodeWithTag("page-back-host"))
        try {
            ui.waitUntil(5_000) {
                var ready = false
                instrumentation.runOnMainSync {
                    ready = source()?.let { it.frozen && it.navigationFrozen && !it.releaseRequested &&
                        it.size.width > 0 && it.size.height > 0 && it.canDrawPreview } == true
                }
                if (!ready) ui.mainClock.advanceTimeByFrame()
                ready
            }
        } catch (failure: ComposeTimeoutException) {
            var state = "no frame"
            instrumentation.runOnMainSync {
                source()?.let { frame ->
                    state = "key=${frame.key} identity=${System.identityHashCode(frame)} " +
                        "released=${frame.releaseRequested} frozen=${frame.frozen}/${frame.navigationFrozen} " +
                        "generation=${frame.generation} size=${frame.size} image=${frame.image != null} " +
                        "inherited=${frame.inheritedImage != null} " +
                        "capture=${frame.capture?.isCompleted}/${frame.capture?.isCancelled}"
                }
            }
            throw AssertionError("Frozen pixels did not become ready: $state", failure)
        }
    }

    private fun assertRealChatReturn(swipe: Boolean, nested: Boolean = false, rtl: Boolean = false, topLevel: Boolean = false, resumePixels: Boolean = false, hiddenPauseResume: Boolean = false, backgroundToHome: Boolean = false, insetsRecovery: Boolean = false) {
        val drawingWasEnabled = HardwareRendererCompat.isDrawingEnabled()
        if (!drawingWasEnabled) HardwareRendererCompat.setDrawingEnabled(true)
        var marker by mutableStateOf(Color.Green)
        var messagesIdentity: Any? = null
        var composerIdentity: Any? = null
        val terminalClearanceReleased = java.util.concurrent.atomic.AtomicBoolean()
        val terminalPaint = MarkdownPaintSlotsProbe()
        // Reuse the existing real-window reads; never capture inside the real-clock benchmark.
        fun returnPixels(label: String): androidx.compose.ui.graphics.PixelMap {
            val image = captureScreenNode(ui.onNodeWithTag("page-back-host"))
            if (!resumePixels && !hiddenPauseResume && !topLevel) {
                val dir = java.io.File(activity.getExternalFilesDir(null), "visual-diagnostics/retained-return")
                check(dir.isDirectory || dir.mkdirs())
                val kind = when { rtl -> "rtl"; nested -> "nested"; swipe -> "swipe"; else -> "ordinary" }
                java.io.File(dir, "$kind-$label.png").outputStream().use {
                    check(image.asAndroidBitmap().compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
                }
            }
            return image.toPixelMap()
        }
        var liveDraws = 0
        data class LiveFrame(val attached: Boolean, val position: Offset, val size: IntSize,
            val messages: Any?, val composer: Any?)
        val returnFrames = mutableListOf<LiveFrame>()
        var recordReturnFrames = false
        var retainedCoordinates: LayoutCoordinates? = null
        var answerCoordinates: LayoutCoordinates? = null
        var originalPosition = Offset.Zero
        var originalSize = IntSize.Zero
        var chatFrame: PageBackPreviewLayers.Frame? = null
        var settingsFrame: PageBackPreviewLayers.Frame? = null
        var detailFrame: PageBackPreviewLayers.Frame? = null
        fun observeFrame(frame: PageBackPreviewLayers.Frame?) {
            if (frame == null) return
            when (frame.key) {
                "chat" -> chatFrame = frame
                "settings" -> settingsFrame = frame
                else -> detailFrame = frame
            }
        }
        var settingsDetail by mutableStateOf(false)
        var observedStack: PageBackStackRegistry? = null
        val insetsProbe = PageBackInsetsProbe()
        // Legacy platform insets cannot preserve separate synthetic navigation-bar and IME types.
        val initialInsets = IntSize(12, 0)
        val draft = ComposerUi("retained draft", selectionStart = 2, selectionEnd = 5)
        val actions = ChatScreenActions()
        val turns = List(12) { ChatTurnUi.User("u$it", "earlier row $it") } +
            ChatTurnUi.Assistant("retained-answer", finalText = "**Retained formatted answer**")
        try {
            mainThread {
                parent = Parent().also { it.registry.currentState = Lifecycle.State.RESUMED }
                activity.setContent {
                    AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                        CompositionLocalProvider(LocalLifecycleOwner provides if (resumePixels || hiddenPauseResume) activity else parent,
                            LocalLayoutDirection provides if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr) {
                            if (insetsRecovery) insetsProbe.Observe()
                            val rendered = route
                            PageBackGestureHost(rendered, contentKey = rendered,
                                canNavigateBack = rendered != "chat",
                                swipeDismissEnabled = true, predictiveBackEnabled = false,
                                dispatchBack = { activity.onBackPressedDispatcher.onBackPressed() },
                                backTargetKey = when (rendered) { "chat" -> null; "appearance" -> "settings"; else -> "chat" },
                                retainedRootKey = "chat", retainedRootScopeKey = scopeKey,
                                captureFromContent = true,
                                previewCapture = { frame ->
                                    check(frame.frozen && frame.navigationFrozen)
                                    frame.layer.toImageBitmap()
                                },
                                retainedRootContent = {
                                    val currentFrame = LocalPageBackPreviewFrame.current
                                    SideEffect { observeFrame(currentFrame) }
                                    DisposableEffect(Unit) { mounts++; onDispose { disposals++ } }
                                    Box(Modifier.fillMaxSize().pageBackPreviewSource().onGloballyPositioned { retainedCoordinates = it }
                                        .drawWithContent {
                                            liveDraws++
                                            drawContent()
                                            if (recordReturnFrames) {
                                                val answer = answerCoordinates
                                                val root = retainedCoordinates
                                                val attached = answer?.isAttached == true && root?.isAttached == true
                                                returnFrames.add(LiveFrame(attached,
                                                    if (attached) answer!!.positionInRoot() - root!!.positionInRoot() else Offset.Zero,
                                                    if (attached) answer!!.size else IntSize.Zero,
                                                    messagesIdentity, composerIdentity))
                                            }
                                        }) {
                                        ChatConversationLayers(
                                            messages = { inset ->
                                                val identity = remember { Any() }
                                                SideEffect { messagesIdentity = identity }
                                                ChatMessageList(turns, actions,
                                                    composerBottomInset = inset,
                                                    scrollRequest = ChatScrollRequest(1),
                                                    turnExtras = { turn ->
                                                        if (turn.id == "retained-answer") {
                                                            terminalPaint.Capture(turn.id)
                                                            val clearance = LocalStreamingTextClearance.current
                                                            SideEffect { terminalClearanceReleased.set(clearance == null) }
                                                        }
                                                    })
                                            },
                                            composer = {
                                                val identity = remember { Any() }
                                                SideEffect { composerIdentity = identity }
                                                ChatComposer(draft, actions)
                                            },
                                        )
                                        Box(Modifier.align(Alignment.Center).fillMaxWidth().height(32.dp).background(marker).testTag("retained-live-marker"))
                                    }
                                },
                            ) {
                                val registry = LocalPageBackStackPath.current?.registry
                                val currentFrame = LocalPageBackPreviewFrame.current
                                SideEffect { observedStack = registry; observeFrame(currentFrame) }
                                if (rendered != "chat") {
                                    PageBackHandler { detailBacks++; route = if (rendered == "appearance") "settings" else "chat" }
                                    PageBackStack(if (settingsDetail) "detail" else null) {
                                        PageBackHandler(enabled = settingsDetail) { detailBacks++; settingsDetail = false }
                                        Box(Modifier.fillMaxSize().pageBackPreviewSource().background(if (settingsDetail || rendered == "appearance") Color.Yellow else Color.Blue).testTag("detail-root"))
                                    }
                                }
                            }
                        }
                    }
                }
            }
            dismissIme()
            if (insetsRecovery) {
                mainThread { insetsProbe.apply(initialInsets) }
                ui.waitUntil(5_000) { insetsProbe.observed == initialInsets && insetsProbe.observedImeBottom == 0 }
            }
            val answer = ui.onNodeWithText("Retained formatted answer")
            ui.waitUntil(5_000) { ui.onAllNodesWithText("Retained formatted answer").fetchSemanticsNodes().isNotEmpty() }
            answer.assertIsDisplayed()
            val baselineView = (answer.fetchSemanticsNode().root as androidx.compose.ui.platform.ViewRootForTest).view
            val baselineAutoAdvance = ui.mainClock.autoAdvance
            ui.mainClock.autoAdvance = false
            try {
                ui.waitUntil(5_000) {
                    ui.mainClock.advanceTimeByFrame()
                    ui.waitForIdle()
                    awaitNativeWindowDraw(baselineView)
                    ui.onAllNodes(hasContentDescription("复制回答") and
                        hasAnyAncestor(hasTestTag("chat-turn:retained-answer")), useUnmergedTree = true)
                        .fetchSemanticsNodes().size == 1 &&
                        terminalClearanceReleased.get()
                }
            } catch (failure: androidx.compose.ui.test.ComposeTimeoutException) {
                instrumentation.runOnMainSync {
                    println("RETAINED_BASELINE lifecycle=${activity.lifecycle.currentState} " +
                        "clearanceReleased=${terminalClearanceReleased.get()} clock=${ui.mainClock.currentTime}\n" +
                        terminalPaint.sample("retained-answer"))
                }
                throw failure
            } finally { ui.mainClock.autoAdvance = baselineAutoAdvance }
            val baselinePixels = returnPixels("before")
            val baselineHost = ui.onNodeWithTag("page-back-host").fetchSemanticsNode().boundsInRoot
            val baselineMarker = ui.onNodeWithTag("retained-live-marker").fetchSemanticsNode().boundsInRoot
            assertTrue("fixed baseline sample is inside the live marker", baselineMarker.contains(Offset(
                baselineHost.left + (baselinePixels.width * .05f).toInt(), baselineHost.top + baselinePixels.height / 2)))
            val baseline = baselinePixels[(baselinePixels.width * .05f).toInt(), baselinePixels.height / 2]
            assertTrue("the baseline probe must actually hit the green live-chat marker: $baseline",
                baseline.green > .85f && baseline.red < .15f && baseline.blue < .15f)
            val originalMessage = answer.fetchSemanticsNode().id
            val originalBounds = answer.fetchSemanticsNode().boundsInRoot
            val originalComposer = ui.onNodeWithTag("chat-draft").fetchSemanticsNode().id
            val originalMessagesIdentity = checkNotNull(messagesIdentity)
            val originalComposerIdentity = checkNotNull(composerIdentity)
            answerCoordinates = answer.fetchSemanticsNode().layoutInfo.coordinates
            mainThread {
                originalPosition = checkNotNull(answerCoordinates).positionInRoot() - checkNotNull(retainedCoordinates).positionInRoot()
                originalSize = checkNotNull(answerCoordinates).size
                route = "settings"
            }
            ui.mainClock.advanceTimeBy(1000)
            captureScreenNode(ui.onNodeWithTag("page-back-host"))
            awaitFrozenPixels { chatFrame }
            if (nested) {
                mainThread { if (topLevel) route = "appearance" else settingsDetail = true }
                ui.mainClock.advanceTimeBy(1000)
                captureScreenNode(ui.onNodeWithTag("page-back-host"))
                awaitFrozenPixels { settingsFrame }
            }
            if (hiddenPauseResume) {
                if (backgroundToHome) {
                    val stopped = java.util.concurrent.CountDownLatch(1)
                    val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
                        if (event == Lifecycle.Event.ON_STOP) stopped.countDown()
                    }
                    mainThread { activity.lifecycle.addObserver(observer) }
                    try {
                        assertTrue(instrumentation.uiAutomation.performGlobalAction(
                            android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME))
                        assertTrue("hidden-chat host really stopped", stopped.await(5, java.util.concurrent.TimeUnit.SECONDS))
                        mainThread {
                            assertEquals(1, mounts)
                            assertEquals(0, disposals)
                        }
                    } finally {
                        try { mainThread { activity.lifecycle.removeObserver(observer) } }
                        finally {
                            restoreOriginalHost(activity)
                            awaitHostWindowFocus(activity)
                        }
                    }
                } else realPauseResume(activity)
                ui.waitForIdle()
                assertEquals("background begins at the deepest child", if (nested && topLevel) "appearance" else "settings", route)
                assertEquals(1, mounts)
                assertEquals(0, disposals)
                assertSame(originalMessagesIdentity, messagesIdentity)
                assertSame(originalComposerIdentity, composerIdentity)
                ui.onNodeWithTag("chat-draft").assertDoesNotExist()
                ui.onNodeWithTag("page-back-departure").assertDoesNotExist()
                if (insetsRecovery) {
                    mainThread { insetsProbe.apply(IntSize.Zero) }
                    ui.waitUntil(5_000) { insetsProbe.observed == IntSize.Zero }
                    ui.mainClock.advanceTimeByFrame()
                    mainThread { insetsProbe.apply(initialInsets) }
                    ui.waitUntil(5_000) { insetsProbe.observed == initialInsets && insetsProbe.observedImeBottom == 0 }
                    assertTrue("the real Compose system bars observed the zero recovery edge", IntSize.Zero in insetsProbe.observations)
                }
                captureScreenNode(ui.onNodeWithTag("page-back-host"))
                awaitFrozenPixels { chatFrame }
                if (nested) awaitFrozenPixels { settingsFrame }
            }
            mainThread { recordReturnFrames = true; marker = Color.Magenta }
            val beforeReturnDraws = liveDraws
            ui.mainClock.autoAdvance = false
            if (nested) {
                if (insetsRecovery) assertEquals("system-bar recovery must not manufacture an IME", 0, insetsProbe.observedImeBottom)
                val preparedSettings = checkNotNull(settingsFrame)
                assertTrue("settings target owns frozen pixels before first down: key=${preparedSettings.key} frozen=${preparedSettings.frozen} ready=${preparedSettings.ready != null} size=${preparedSettings.size}",
                    !preparedSettings.releaseRequested && preparedSettings.canDrawPreview)
                ui.onNodeWithTag("page-back-host").performTouchInput {
                    down(Offset(width * if (rtl) .95f else .05f, height * .6f))
                    moveTo(Offset(width * if (rtl) .85f else .15f, height * .6f), 32)
                    for (step in 1..18) {
                        val fraction = .15f + .50f * step / 18f
                        moveTo(Offset(width * if (rtl) 1f - fraction else fraction, height * .6f), 16)
                    }
                }
                ui.mainClock.advanceTimeByFrame()
                awaitFrozenPixels { detailFrame }
                val preparedDetail = checkNotNull(detailFrame)
                assertTrue("child gesture locks its prepared pixels: key=${preparedDetail.key} frozen=${preparedDetail.frozen} image=${preparedDetail.image != null} animate=${preparedDetail.animateReturn} target=${preparedDetail.backTargetKey} latest=${preparedDetail === detailFrame} bars=${insetsProbe.observed} ime=${insetsProbe.observedImeBottom}",
                    preparedDetail.frozen && preparedDetail.canDrawPreview && preparedDetail.animateReturn)
                ui.onNodeWithTag("page-back-target").assertExists()
                val firstDragHost = ui.onNodeWithTag("page-back-host").fetchSemanticsNode().boundsInRoot
                val firstDrag = ui.onNodeWithTag("page-back-surface").fetchSemanticsNode().boundsInRoot
                val firstDragProgress = if (rtl) (firstDragHost.right - firstDrag.right) / firstDragHost.width
                    else (firstDrag.left - firstDragHost.left) / firstDragHost.width
                assertTrue("first gesture has a prepared interactive preview: $firstDragProgress", firstDragProgress > .5f && firstDragProgress < .6f)
                ui.onNodeWithTag("page-back-host").performTouchInput { up() }
                assertEquals("first pop stays in settings", "settings", route)
                assertFalse(settingsDetail)
                assertEquals(1, detailBacks)
                ui.mainClock.advanceTimeByFrame()
                if (!topLevel) {
                    assertEquals("local pop publishes the parent path before the host observes it", "settings",
                        checkNotNull(observedStack).routeKey("settings"))
                    ui.mainClock.advanceTimeByFrame()
                }
                val firstHost = ui.onNodeWithTag("page-back-host").fetchSemanticsNode().boundsInRoot
                val firstStart = ui.onNodeWithTag("page-back-departure").assertExists().fetchSemanticsNode().boundsInRoot
                ui.mainClock.advanceTimeBy(32)
                val first = ui.onNodeWithTag("page-back-departure").assertExists().fetchSemanticsNode().boundsInRoot
                assertTrue("first departure must also move before handoff", if (rtl) first.right < firstStart.right else first.left > firstStart.left)
                val firstProgress = if (rtl) (firstHost.right - first.right) / firstHost.width
                    else (first.left - firstHost.left) / firstHost.width
                assertTrue("first departure is still running: $firstProgress", firstProgress > 0f && firstProgress < 1f)
                val secondDown = firstHost.left + firstHost.width * if (rtl) .20f else .80f
                assertTrue("second down hits the running departure", secondDown > first.left && secondDown < first.right)
                ui.onNodeWithTag("page-back-host").performTouchInput {
                    down(Offset(width * if (rtl) .20f else .80f, height * .6f))
                    moveTo(Offset(width * if (rtl) .14f else .86f, height * .6f), 32)
                    moveTo(Offset(width * if (rtl) .10f else .90f, height * .6f), 16)
                }
                ui.mainClock.advanceTimeByFrame()
                assertEquals("second gesture must not pop before up", "settings", route)
                assertEquals(1, detailBacks)
                ui.onNodeWithTag("page-back-departure").assertDoesNotExist()
                ui.onNodeWithTag("page-back-target").assertExists()
                val dragging = ui.onNodeWithTag("page-back-surface").fetchSemanticsNode().boundsInRoot
                val dragProgress = if (rtl) (firstHost.right - dragging.right) / firstHost.width
                    else (dragging.left - firstHost.left) / firstHost.width
                assertTrue("second gesture immediately owns visible motion: $dragProgress", dragProgress > 0f && dragProgress < .18f)
                awaitFrozenPixels { settingsFrame }
                val targetPixels = captureScreenNode(ui.onNodeWithTag("page-back-host")).toPixelMap()
                val target = targetPixels[(targetPixels.width * if (rtl) .95f else .05f).toInt(), targetPixels.height / 2]
                assertTrue("second gesture reveals cached green chat, not the child or blank: $target",
                    target.green > .35f && target.red < .15f && target.blue < .15f)
                ui.onNodeWithTag("page-back-host").performTouchInput {
                    // Re-establish a constant 1.25 screens/s release after the pixel observation.
                    for (fraction in listOf(.92f, .94f, .96f, .98f)) {
                        moveTo(Offset(width * if (rtl) 1f - fraction else fraction, height * .6f), 16)
                    }
                    up()
                }
            } else if (swipe) {
                ui.onNodeWithTag("page-back-host").performTouchInput {
                    down(Offset(width * .02f, height * .6f))
                    moveTo(Offset(width * .12f, height * .6f), 16)
                    moveTo(Offset(width * .70f, height * .6f), 160)
                }
                ui.mainClock.advanceTimeByFrame()
                awaitFrozenPixels { settingsFrame }
                ui.onNodeWithTag("page-back-host").performTouchInput { up() }
            } else {
                ui.runOnUiThread { activity.onBackPressedDispatcher.onBackPressed() }
                awaitOrdinaryReturnCommit { route == "chat" }
            }
            assertEquals("both committed releases invoke their callbacks", if (nested) 2 else 1, detailBacks)
            assertEquals("chat", route)
            assertEquals(if (nested) 2 else 1, detailBacks)
            ui.mainClock.advanceTimeByFrame()
            val departure = ui.onNodeWithTag("page-back-departure").assertExists().fetchSemanticsNode().boundsInRoot
            ui.mainClock.advanceTimeBy(64)
            val advanced = ui.onNodeWithTag("page-back-departure").assertExists().fetchSemanticsNode().boundsInRoot
            assertTrue("departure must animate after committed pop", if (rtl) advanced.right < departure.right else advanced.left > departure.left)
            val hostBounds = ui.onNodeWithTag("page-back-host").fetchSemanticsNode().boundsInRoot
            val returnProgress = if (rtl) (hostBounds.right - advanced.right) / hostBounds.width
                else (advanced.left - hostBounds.left) / hostBounds.width
            assertTrue("second departure stays in an intermediate frame: $returnProgress", returnProgress > .05f && returnProgress < 1f)
            val liveBounds = ui.onNodeWithTag("page-back-surface").fetchSemanticsNode().boundsInRoot
            val parallax = hostBounds.width * .25f * (1f - returnProgress)
            if (rtl) assertEquals(hostBounds.left + parallax, liveBounds.left, 1.1f)
            else assertEquals(hostBounds.right - parallax, liveBounds.right, 1.1f)
            val shift = if (rtl) liveBounds.left - hostBounds.left else liveBounds.right - hostBounds.right
            assertEquals("the live surface is placed on a physical pixel", kotlin.math.round(shift), shift, .001f)
            ui.onNodeWithTag("page-back-departure-scrim").assertExists()
            val pixels = returnPixels("moving")
            val returnMarker = ui.onNodeWithTag("retained-live-marker").fetchSemanticsNode().boundsInRoot
            val sampleX = (pixels.width * if (rtl) .95f else .05f).toInt()
            assertTrue("fixed return sample is inside the live marker", returnMarker.contains(Offset(
                hostBounds.left + sampleX, hostBounds.top + pixels.height / 2)))
            val sample = pixels[sampleX, pixels.height / 2]
            if (nested) {
                val outgoingX = (pixels.width * if (rtl) .05f else .95f).toInt()
                assertTrue("outgoing probe is inside the departing settings", advanced.contains(Offset(
                    hostBounds.left + outgoingX, hostBounds.top + pixels.height / 2)))
                val outgoing = pixels[outgoingX, pixels.height / 2]
                assertTrue("second departure owns blue settings pixels, not yellow child: $outgoing",
                    outgoing.blue > .85f && outgoing.red < .15f && outgoing.green < .15f)
            }
            assertTrue("live chat must draw underneath the departure, not an old target bitmap", liveDraws > beforeReturnDraws)
            assertTrue("return must reveal current magenta chat pixels, not old green or white: $sample",
                sample.red > .35f && sample.blue > .35f && sample.green < .15f)
            ui.mainClock.advanceTimeBy(1000)
            ui.onNodeWithTag("page-back-departure").assertDoesNotExist()
            answer.assertIsDisplayed()
            assertEquals(originalMessage, answer.fetchSemanticsNode().id)
            assertEquals(originalBounds, answer.fetchSemanticsNode().boundsInRoot)
            assertSame(originalMessagesIdentity, messagesIdentity)
            assertSame(originalComposerIdentity, composerIdentity)
            assertEquals(originalComposer, ui.onNodeWithTag("chat-draft").fetchSemanticsNode().id)
            ui.onNodeWithTag("chat-draft").assertTextContains("retained draft")
            ui.onNodeWithTag("chat-draft").assert(SemanticsMatcher.expectValue(
                androidx.compose.ui.semantics.SemanticsProperties.TextSelectionRange,
                androidx.compose.ui.text.TextRange(2, 5)))
            assertTrue("terminal text clearance stays released after return", terminalClearanceReleased.get())
            assertEquals(if (nested) 2 else 1, detailBacks)
            assertEquals(0, rootBacks)
            assertEquals(1, mounts)
            assertEquals(0, disposals)
            if (!resumePixels && !hiddenPauseResume && !topLevel) {
                val finalPixels = returnPixels("settled")
                val settled = finalPixels[sampleX, finalPixels.height / 2]
                assertTrue("live marker must be undimmed after settling: $settled",
                    settled.red > .85f && settled.blue > .85f && settled.green < .15f)
            }
            if (resumePixels) {
                val beforeResume = captureScreenNode(ui.onNodeWithTag("page-back-host")).toPixelMap()
                realPauseResume(activity)
                ui.mainClock.advanceTimeBy(64)
                ui.onNodeWithTag("page-back-departure").assertDoesNotExist()
                ui.onNodeWithTag("page-back-target").assertDoesNotExist()
                val afterResume = captureScreenNode(ui.onNodeWithTag("page-back-host")).toPixelMap()
                assertEquals(beforeResume.width, afterResume.width)
                assertEquals(beforeResume.height, afterResume.height)
                // Sample only the stable message area, outside system bars and the editor caret.
                for (y in beforeResume.height / 5 until beforeResume.height * 3 / 5 step 4) {
                    for (x in beforeResume.width / 5 until beforeResume.width * 4 / 5 step 4) {
                        val before = beforeResume[x, y]
                        val after = afterResume[x, y]
                        assertEquals("resume red at $x,$y", before.red, after.red, .015f)
                        assertEquals("resume green at $x,$y", before.green, after.green, .015f)
                        assertEquals("resume blue at $x,$y", before.blue, after.blue, .015f)
                    }
                }
                assertEquals(1, mounts)
                assertEquals(0, disposals)
            }
            assertTrue("return records its first live draw and subsequent frames", returnFrames.isNotEmpty())
            returnFrames.forEachIndexed { index, frame ->
                assertTrue("return frame $index retains original layout coordinates", frame.attached)
                assertSame("return frame $index retains messages", originalMessagesIdentity, frame.messages)
                assertSame("return frame $index retains composer", originalComposerIdentity, frame.composer)
                assertEquals("return frame $index message width/height", originalSize, frame.size)
                assertEquals("return frame $index message x relative to its moving surface", originalPosition.x, frame.position.x, 1.1f)
                assertEquals("return frame $index message y relative to its moving surface", originalPosition.y, frame.position.y, 1.1f)
            }
        } finally {
            recordReturnFrames = false
            ui.mainClock.autoAdvance = true
            if (insetsRecovery) mainThread { insetsProbe.restore() }
            if (!drawingWasEnabled) HardwareRendererCompat.setDrawingEnabled(false)
        }
    }

    fun testRealChatIdlePauseResumeKeepsOneTextFrame() = assertRealChatReturn(swipe = true, resumePixels = true)

    fun testRealChatHiddenPauseResumeReturnsWithoutRemountOrContentShift() =
        assertRealChatReturn(swipe = true, hiddenPauseResume = true)

    fun testRealChatHiddenHomeResumeReturnsWithoutRemountOrContentShift() =
        assertRealChatReturn(swipe = true, hiddenPauseResume = true, backgroundToHome = true)

    fun testRealChatRapidNestedSwipeReturnsKeepBothAnimations() = assertRealChatReturn(swipe = true, nested = true)

    fun testRealChatRapidNestedSwipeReturnsKeepBothAnimationsInRtl() = assertRealChatReturn(swipe = true, nested = true, rtl = true)

    fun testRealChatRapidTopLevelSwipeReturnsKeepBothAnimations() = assertRealChatReturn(swipe = true, nested = true, topLevel = true)

    fun testRealChatTopLevelChildHomeInsetsRecoveryKeepsEveryReturnAnimation() =
        assertRealChatReturn(swipe = true, nested = true, topLevel = true, hiddenPauseResume = true,
            backgroundToHome = true, insetsRecovery = true)

    fun testRealChatNestedChildPauseInsetsRecoveryKeepsEveryReturnAnimation() =
        assertRealChatReturn(swipe = true, nested = true, hiddenPauseResume = true, insetsRecovery = true)

    private fun assertProductionChildHomeReturns(child: String, swipe: Boolean) {
        val drawingWasEnabled = HardwareRendererCompat.isDrawingEnabled()
        if (!drawingWasEnabled) HardwareRendererCompat.setDrawingEnabled(true)
        try {
            enterWiredChat()
            setDraft("production nested return draft")
            openSettings()
            captureScreenNode(ui.onNodeWithTag("page-back-host"))
            mainThread {
                if (child == "linux-settings") invokeHost(activity, "openLinuxSettings", false, null)
                else invokeHost(activity, "setRetainedPage", child)
            }
            ui.waitForIdle()
            ui.onNode(hasContentDescription(instrumentation.targetContext.getString(app.daiyu.android.R.string.action_back)) and hasClickAction())
                .assertIsDisplayed().assertIsEnabled()
            captureScreenNode(ui.onNodeWithTag("page-back-host"))
            mainThread { assertEquals(child, invokeHost(activity, "getRetainedPage")) }
            val stopped = java.util.concurrent.CountDownLatch(1)
            val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_STOP) stopped.countDown()
            }
            mainThread { activity.lifecycle.addObserver(observer) }
            try {
                assertTrue(instrumentation.uiAutomation.performGlobalAction(
                    android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME))
                assertTrue("production child really stopped", stopped.await(5, java.util.concurrent.TimeUnit.SECONDS))
            } finally {
                try { mainThread { activity.lifecycle.removeObserver(observer) } }
                finally {
                    restoreOriginalHost(activity)
                    awaitHostWindowFocus(activity)
                }
            }
            mainThread { assertEquals("HOME resumes at the deepest production page", child,
                invokeHost(activity, "getRetainedPage")) }
            ui.mainClock.autoAdvance = false
            for ((index, target) in listOf("settings", "chat").withIndex()) {
                captureScreenNode(ui.onNodeWithTag("page-back-host"))
                ui.waitForIdle()
                val host = ui.onNodeWithTag("page-back-host").fetchSemanticsNode().boundsInRoot
                if (swipe) {
                    ui.onNodeWithTag("page-back-host").performTouchInput {
                        down(Offset(width * .03f, height * .6f))
                        moveTo(Offset(width * .13f, height * .6f), 32)
                        moveTo(Offset(width * .65f, height * .6f), 160)
                    }
                    ui.mainClock.advanceTimeByFrame()
                    val moving = ui.onNodeWithTag("page-back-surface").fetchSemanticsNode().boundsInRoot
                    assertTrue("production level $index has interactive motion", moving.left > host.left + host.width * .2f)
                    ui.onNodeWithTag("page-back-target").assertExists()
                    ui.onNodeWithTag("page-back-host").performTouchInput { up() }
                } else {
                    ui.onNode(hasContentDescription(instrumentation.targetContext.getString(app.daiyu.android.R.string.action_back)) and hasClickAction())
                        .assertIsDisplayed().assertIsEnabled().performClick()
                }
                ui.waitUntil(5_000) {
                    var reached = false
                    instrumentation.runOnMainSync { reached = invokeHost(activity, "getRetainedPage") == target }
                    if (!reached) ui.mainClock.advanceTimeByFrame()
                    reached
                }
                mainThread { assertEquals("production return pops exactly one level", target,
                    invokeHost(activity, "getRetainedPage")) }
                fun hasDeparture() = ui.onAllNodesWithTag("page-back-departure").fetchSemanticsNodes().isNotEmpty()
                repeat(2) {
                    if (!hasDeparture()) {
                        ui.mainClock.advanceTimeByFrame()
                        ui.waitForIdle()
                    }
                }
                val samplingClock = ui.mainClock.currentTime
                try {
                    ui.waitUntil(5_000) { hasDeparture() }
                } catch (failure: androidx.compose.ui.test.ComposeTimeoutException) {
                    throw AssertionError("production departure missing: child=$child level=$index target=$target " +
                        "samplingClock=$samplingClock clockNow=${ui.mainClock.currentTime}", failure)
                }
                assertEquals("async waiting must not consume animation time at level=$index",
                    samplingClock, ui.mainClock.currentTime)
                val before = ui.onNodeWithTag("page-back-departure").fetchSemanticsNode().boundsInRoot
                ui.mainClock.advanceTimeBy(32)
                val after = ui.onNodeWithTag("page-back-departure").fetchSemanticsNode().boundsInRoot
                assertTrue("production level $index departure advances", after.left > before.left)
                assertTrue("production level $index retains an intermediate frame", after.left > host.left && after.left < host.right)
                ui.onNodeWithTag("page-back-departure-scrim").assertExists()
                ui.mainClock.advanceTimeBy(1000)
                ui.onNodeWithTag("page-back-departure").assertDoesNotExist()
                mainThread { assertEquals(target, invokeHost(activity, "getRetainedPage")) }
                if (target == "settings") ui.onNodeWithTag("page:设置").assertIsDisplayed()
            }
            awaitUniqueTag("chat-draft")
            assertDraft("production nested return draft")
            assertEquals(0, fixture.opens.get())
        } finally {
            ui.mainClock.autoAdvance = true
            if (!drawingWasEnabled) HardwareRendererCompat.setDrawingEnabled(false)
        }
    }

    fun testProductionAppearanceHomeResumeKeepsSettingsAndChatSwipeAnimations() =
        assertProductionChildHomeReturns("appearance", swipe = true)

    fun testProductionLinuxHomeResumeKeepsSettingsAndChatToolbarAnimations() =
        assertProductionChildHomeReturns("linux-settings", swipe = false)

    fun testHiddenRootRetainsItsStoppedInstanceAcrossPauseAndResume() {
        mount()
        val original = checkNotNull(rootOwner)
        mainThread { route = "settings" }
        mainThread { parent.registry.currentState = Lifecycle.State.CREATED }
        assertEquals(1, mounts)
        assertEquals(0, disposals)
        assertSame(original, rootOwner)
        assertFalse(rootActive)
        assertEquals(Lifecycle.State.CREATED, original.lifecycle.currentState)
        mainThread { parent.registry.currentState = Lifecycle.State.RESUMED }
        assertEquals(1, mounts)
        assertEquals(0, disposals)
        assertEquals(Lifecycle.State.CREATED, original.lifecycle.currentState)
        ui.onNodeWithTag("retained-root").assertDoesNotExist()
        mainThread { route = "chat" }
        ui.onNodeWithTag("retained-root").assertIsDisplayed()
        assertEquals(1, mounts)
        assertEquals(0, disposals)
        assertSame(original, rootOwner)
        assertEquals(Lifecycle.State.RESUMED, original.lifecycle.currentState)
    }

    fun testScopeChangeDisposesTheOldRootRatherThanRetainingTwoInstances() {
        mount()
        val original = checkNotNull(rootOwner)
        mainThread { route = "settings" }
        mainThread { scopeKey++ }
        assertEquals(1, disposals)
        assertEquals(Lifecycle.State.DESTROYED, original.lifecycle.currentState)
        assertEquals(1, mounts)
        mainThread { route = "chat" }
        assertEquals(2, mounts)
        assertEquals(1, disposals)
        assertNotSame(original, rootOwner)
        assertEquals(2, owners.size)
        ui.onNodeWithTag("retained-root").assertIsDisplayed()
    }
}
