package app.daiyu.android

import androidx.compose.ui.test.*
import app.daiyu.android.ui.screens.chat.conversation.ChatMenuAction
import app.daiyu.android.context.CompressionSettings
import app.daiyu.android.context.ContextManagementControllerAdapter
import app.daiyu.android.context.ContextManagementSelection
import app.daiyu.android.context.ContextManagementState
import app.daiyu.android.context.SummaryModelBinding
import app.daiyu.android.context.SummaryProfileDescriptor
import kotlinx.coroutines.flow.MutableStateFlow
import app.daiyu.android.domain.*
import app.daiyu.android.model.ProviderProtocol

/** 用隔离数据库检查 Main 上下文入口、路由和只读工作线程。 */
@Suppress("DEPRECATION")
class ContextManagementEntryActivityTest : WiredActivityTestCase() {
    private fun seedAndSelect(): Conversation {
        val conversation = fixture.database.create("default")
        val user = Message(MessageId("context-user"), conversation.id, RunId("context-history"), "user",
            listOf(MessageBlock.Text("body", "context entry literal evidence")), RunStatus.COMPLETED)
        val assistant = user.copy(id = MessageId("context-assistant"), role = "assistant", status = RunStatus.RUNNING)
        fixture.database.send(user, assistant)
        fixture.database.save(assistant.copy(status = RunStatus.COMPLETED))
        fixture.database.draft(conversation.id, "retained unsent draft")
        mainThread { activity.select(conversation) }
        return conversation
    }
    private fun adapter(): ContextManagementControllerAdapter {
        val getter = MainActivity::class.java.declaredMethods.single { it.name == "getContextManagementVisit" }
        val visit = checkNotNull(getter.apply { isAccessible = true }.invoke(activity))
        return visit.javaClass.getDeclaredMethod("getAdapter").apply { isAccessible = true }
            .invoke(visit) as ContextManagementControllerAdapter
    }
    private fun page(value: String) {
        MainActivity::class.java.declaredMethods.single { it.name == "setRetainedPage" }
            .apply { isAccessible = true }.invoke(activity, value)
    }
    private fun editorGeneration(): Long = MainActivity::class.java.getDeclaredField("editorGeneration")
        .apply { isAccessible = true }.getLong(activity)
    private fun assertNoVisit() {
        val getter = MainActivity::class.java.declaredMethods.single { it.name == "getContextManagementVisit" }
        assertNull(getter.apply { isAccessible = true }.invoke(activity))
    }
    private fun assertChatRoute() {
        mainThread {
            val getter = MainActivity::class.java.declaredMethods.single { it.name == "getRetainedPage" }
            assertEquals("chat", getter.apply { isAccessible = true }.invoke(activity))
            assertNoVisit()
        }
        node("context-management").assertDoesNotExist()
        ui.onNodeWithText("上下文页面已失效；请返回原会话重新打开").assertDoesNotExist()
    }
    private fun restoredAndAwait(): ContextManagementControllerAdapter {
        awaitUniqueTag("context-management")
        node("context-management-paused").assertDoesNotExist()
        lateinit var result: ContextManagementControllerAdapter
        awaitControl("fresh context visit after resume") {
            val getter = MainActivity::class.java.declaredMethods.single { it.name == "getContextManagementVisit" }
            val visit = getter.apply { isAccessible = true }.invoke(activity)
            if (visit == null) false else {
                result = adapter()
                result.state.value.operation == null && result.state.value.snapshot == null
            }
        }
        assertFalse(result.state.value.confirmingCompression)
        assertFalse(result.state.value.compressionAccepted)
        return result
    }
    private fun stopped(block: () -> Unit) {
        val original = activity
        val stopped = java.util.concurrent.CountDownLatch(1)
        var assertion: Throwable? = null
        val callbacks = object : android.app.Application.ActivityLifecycleCallbacks {
            override fun onActivityStopped(target: android.app.Activity) {
                if (target !== original) return
                try { block() } catch (failure: Throwable) { assertion = failure }
                finally { stopped.countDown() }
            }
            override fun onActivityCreated(target: android.app.Activity, state: android.os.Bundle?) = Unit
            override fun onActivityStarted(target: android.app.Activity) = Unit
            override fun onActivityResumed(target: android.app.Activity) = Unit
            override fun onActivityPaused(target: android.app.Activity) = Unit
            override fun onActivitySaveInstanceState(target: android.app.Activity, state: android.os.Bundle) = Unit
            override fun onActivityDestroyed(target: android.app.Activity) = Unit
        }
        original.application.registerActivityLifecycleCallbacks(callbacks)
        try {
            mainThread { assertTrue(original.moveTaskToBack(true)) }
            assertTrue("original Activity stopped", stopped.await(5, java.util.concurrent.TimeUnit.SECONDS))
        } finally {
            original.application.unregisterActivityLifecycleCallbacks(callbacks)
            instrumentation.targetContext.startActivity(
                android.content.Intent(instrumentation.targetContext, MainActivity::class.java).addFlags(
                    android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        android.content.Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
        }
        ui.waitUntil(5_000) {
            var resumed = false
            instrumentation.runOnMainSync {
                resumed = !original.isDestroyed && original.lifecycle.currentState == androidx.lifecycle.Lifecycle.State.RESUMED
            }
            resumed
        }
        awaitHostWindowFocus(original)
        ui.waitForIdle()
        assertion?.let { throw it }
    }
    @Suppress("UNCHECKED_CAST")
    private fun offerConfirmationMetadata(adapter: ContextManagementControllerAdapter) {
        // Test-only presentation probe: retain the REAL production read/owner/adapter, but supply
        // non-secret, unsaved target metadata for the compact dialog and lifecycle revocation probe.
        // No profile/settings/credentials are read or saved here. This is NOT a summary I/O test.
        val mutable = adapter.javaClass.getDeclaredField("mutable").apply { isAccessible = true }
            .get(adapter) as MutableStateFlow<ContextManagementState>
        val binding = SummaryModelBinding("entry-stop-fixture", "entry-stop-model")
        val state = mutable.value
        val configuration = CompressionSettings(automatic = false, contextWindowTokens = 10000,
            reserveTokens = 1000, keepTurns = 1, summaryModel = binding)
        mutable.value = state.copy(snapshot = checkNotNull(state.snapshot).copy(
            configuration = configuration, savedConfiguration = configuration,
            summaryTarget = SummaryProfileDescriptor(binding, "entry-stop-revision",
                "https://entry-stop.invalid/v1/responses", "entry-stop-api-model")))
    }
    private fun awaitLocalReaders() {
        awaitControl("chat local readers idle") { !fixture.controller.dataBusy }
    }
    private fun retainedCompressionClick(): () -> Unit {
        val captured = retainedControls(activity).onMenuAction
        return { captured(ChatMenuAction.COMPRESS_CONTEXT) }
    }
    private fun openAndAwait(): ContextManagementControllerAdapter {
        awaitLocalReaders()
        dismissIme()
        ui.mainClock.advanceTimeByFrame()
        ui.waitForIdle()
        ui.onNodeWithContentDescription("更多").assertIsDisplayed().performClick()
        awaitUniqueTag("chat-overflow-menu")
        awaitUniqueTag("chat-menu:COMPRESS_CONTEXT")
        node("chat-menu:COMPRESS_CONTEXT").scrollToVisible().assertIsDisplayed().assertIsEnabled().performClick()
        awaitUniqueTag("context-management")
        lateinit var result: ContextManagementControllerAdapter
        mainThread { result = adapter() }
        assertNull(result.state.value.operation)
        assertNull(result.state.value.snapshot)
        return result
    }
    fun testIdleConversationCanSubmitCompressionWhileAnotherReplyRuns() =
        assertIdleConversationCanCompressDuringOtherReply(parallelText = true)

    fun testIdleConversationCanSubmitCompressionWhileAnotherNonParallelReplyRuns() =
        assertIdleConversationCanCompressDuringOtherReply(parallelText = false)

    private fun assertIdleConversationCanCompressDuringOtherReply(parallelText: Boolean) {
        val idle = seedAndSelect()
        val running = fixture.database.create("default")
        val prompt = "another conversation keeps running"
        val model = fixture.session(prompt, holdSeconds = 90)
        try {
            if (parallelText) {
                val ticket = ChatController.TextSendTicket()
                val result = java.util.concurrent.atomic.AtomicReference<ChatController.TextSendResult>()
                fixture.database.draft(running.id, prompt)
                mainThread {
                    assertTrue(fixture.controller.sendText(running, 1, 1, prompt, ticket) {
                        fixture.controller.acknowledgeTextSend(ticket)
                        result.set(it)
                    })
                }
                awaitControl("other conversation accepted submission") { result.get() != null }
                assertTrue(result.get() is ChatController.TextSendResult.Accepted)
            } else {
                awaitLocalReaders()
                // The legacy worker entry installs a real run without the parallel-text flag.
                assertEquals(running.id, fixture.controller.send(running, prompt)?.id)
            }
            awaitControl("other conversation entered the model") { model.entered.count == 0L }
            val original = checkNotNull(fixture.controller.activeFor(running.id))
            val visit = openAndAwait()
            mainThread {
                synchronized(fixture.controller) {
                    assertTrue(visit.submitCompression(ContextManagementSelection(null, ProviderProtocol.RESPONSES)))
                    val notice = fixture.controller.compressionActivities.single()
                    assertEquals(idle.id.value, notice.conversationId)
                    assertNull(notice.runId)
                    assertFalse(notice.waiting)
                    assertEquals(original.runId, fixture.controller.activeFor(running.id)?.runId)
                }
            }
            awaitControl("the admitted compression worker exited") { fixture.controller.compressionActivities.isEmpty() }
            assertEquals(original.runId, fixture.controller.activeFor(running.id)?.runId)
            assertEquals(1L, model.cancelled.count)
        } finally { model.release.countDown() }
    }

    fun testCompressionSheetNeverSlidesOrRemountsChatOnRepeatedOpenAndClose() {
        val drawingWasEnabled = androidx.test.platform.graphics.HardwareRendererCompat.isDrawingEnabled()
        if (!drawingWasEnabled) androidx.test.platform.graphics.HardwareRendererCompat.setDrawingEnabled(true)
        val probe = app.daiyu.android.ui.screens.chat.conversation.ChatPageHostProbe
        val oldObserver = probe.observer
        data class Draw(val root: Any, val visit: Any)
        val draws = java.util.concurrent.CopyOnWriteArrayList<Draw>()
        val disposed = java.util.concurrent.CopyOnWriteArrayList<Any>()
        try {
            val owner = seedAndSelect().id.value
            mainThread {
                probe.observer = app.daiyu.android.ui.screens.chat.conversation.ChatPageHostProbe.Observer(
                    onDraw = { key, root, visit -> if (key == owner) draws += Draw(root, visit) },
                    onDisposed = { disposed += it },
                )
                probe.drawEpoch++
                activity.window.decorView.invalidate()
            }
            ui.waitUntil(5_000) { draws.isNotEmpty() }
            val initialDraw = draws.last()
            awaitLocalReaders()
            dismissIme()
            ui.waitForIdle()
            captureScreenNode(ui.onNodeWithTag("page-back-host"))
            val initial = node("page-back-surface").fetchSemanticsNode().boundsInRoot
            val originalDraftId = node("chat-draft").fetchSemanticsNode().id
            val before = fixture.database.exportBackup()
            fun assertStationaryFrames() {
                repeat(40) {
                    ui.mainClock.advanceTimeByFrame()
                    node("page-enter-previous").assertDoesNotExist()
                    node("page-enter-scrim").assertDoesNotExist()
                    node("page-enter-blocker").assertDoesNotExist()
                    node("page-back-departure").assertDoesNotExist()
                    node("page-back-target").assertDoesNotExist()
                    node("context-management-unavailable").assertDoesNotExist()
                    assertEquals(initial, node("page-back-surface").fetchSemanticsNode().boundsInRoot)
                    assertFalse("retained chat must not be disposed while the modal owns input", initialDraw.visit in disposed)
                    assertEquals(initialDraw, draws.last())
                }
            }
            repeat(2) { attempt ->
                ui.onNodeWithContentDescription("更多").performTouchInput { click() }
                awaitUniqueTag("chat-overflow-menu")
                node("chat-menu:COMPRESS_CONTEXT").scrollToVisible().assertIsDisplayed()
                ui.waitForIdle()
                ui.mainClock.autoAdvance = false
                try {
                    node("chat-menu:COMPRESS_CONTEXT").performTouchInput { click() }
                    ui.mainClock.advanceTimeByFrame()
                    node("chat-overflow-menu").assertDoesNotExist()
                    assertStationaryFrames()
                } finally { ui.mainClock.autoAdvance = true }
                lateinit var openedAdapter: ContextManagementControllerAdapter
                mainThread { openedAdapter = adapter() }
                assertNull(openedAdapter.state.value.operation)
                assertNull(openedAdapter.state.value.snapshot)
                awaitUniqueTag("context-management")
                node("chat-overflow-menu").assertDoesNotExist()
                ui.waitForIdle()
                ui.mainClock.autoAdvance = false
                try {
                    if (attempt == 0) node("context-close").performTouchInput { click() }
                    else mainThread { activity.onBackPressedDispatcher.onBackPressed() }
                    assertStationaryFrames()
                } finally { ui.mainClock.autoAdvance = true }
                assertChatRoute()
                assertDraft("retained unsent draft")
                assertEquals(originalDraftId, node("chat-draft").fetchSemanticsNode().id)
            }
            assertEquals(before, fixture.database.exportBackup())
            assertEquals(0, fixture.opens.get())
        } finally {
            ui.mainClock.autoAdvance = true
            mainThread { probe.observer = oldObserver }
            if (!drawingWasEnabled) androidx.test.platform.graphics.HardwareRendererCompat.setDrawingEnabled(false)
        }
    }
    fun testRealClickOpensWithoutReadingHistoryOrChangingDraftAndBackFencesOldClick() {
        val conversation = seedAndSelect()
        val before = fixture.database.exportBackup()
        lateinit var oldClick: () -> Unit
        mainThread { oldClick = retainedCompressionClick() }
        val old = openAndAwait()
        assertEquals(conversation.id, old.state.value.owner.conversationId)
        assertNull(old.state.value.snapshot)
        assertEquals(before, fixture.database.exportBackup())
        backToChat(activity)
        node("context-management").assertDoesNotExist()
        assertDraft("retained unsent draft")
        mainThread { oldClick() }
        node("context-management").assertDoesNotExist()
        assertNull(old.state.value.snapshot)
        val next = openAndAwait()
        assertNotSame(old, next)
        assertTrue(next.state.value.owner.generation > old.state.value.owner.generation)
        assertEquals(conversation.id, next.state.value.owner.conversationId)
        assertEquals(0, fixture.opens.get())
    }
    @OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
    fun testCompressionChoicesStayLocalUntilConfirmationAndPickerBackKeepsConversation() {
        seedAndSelect()
        val before = fixture.database.exportBackup()
        val configuration = fixture.settings.loadForEditing().settings
        val preferences = instrumentation.targetContext.getSharedPreferences("settings-model-selection", 0)
        val savedSelection = preferences.all.toMap()
        val adapter = openAndAwait()
        node("compression-dialog-custom").assertIsOff().performClick().assertIsOn()
        node("context-refresh").assertDoesNotExist()
        node("context-advanced").assertDoesNotExist()
        val protocol = app.daiyu.android.model.ProviderProtocol.RESPONSES
        node("compression-dialog-api:${protocol.wireName}").performClick()
        node("compression-dialog-custom").performClick().assertIsOff()
        assertFalse(adapter.state.value.confirmingCompression)
        assertNull(adapter.state.value.operation)
        assertNull(adapter.state.value.snapshot)
        node("compression-dialog-custom").performClick().assertIsOn()
        node("compression-dialog-model").performClick()
        awaitUniqueTag("settings-model-picker")
        awaitDialogEnter(node("settings-model-picker"))
        val pickerView = (node("settings-model-picker").fetchSemanticsNode().root
            as androidx.compose.ui.platform.ViewRootForTest).view
        ui.waitUntil(5_000) {
            var focused = false
            instrumentation.runOnMainSync {
                focused = pickerView.isAttachedToWindow && pickerView.hasWindowFocus()
            }
            focused
        }
        dismissIme(pickerView)
        awaitDialogImeFrame(node("settings-model-picker"), visible = false)
        awaitNodeWindowFocus(node("settings-model-picker"))
        instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
        ui.waitUntil(5_000) {
            ui.mainClock.advanceTimeByFrame()
            ui.onAllNodesWithTag("settings-model-picker", useUnmergedTree = true)
                .fetchSemanticsNodes(atLeastOneRootRequired = false).isEmpty()
        }
        awaitUniqueTag("context-management")
        awaitNodeWindowFocus(node("context-management"))
        node("compression-dialog-api:${protocol.wireName}").assertIsSelected()
        awaitDialogTouchReady(node("context-close"))
        node("context-close").performClick()
        node("context-management").assertDoesNotExist()
        assertDraft("retained unsent draft")
        assertNull(adapter.state.value.snapshot)
        assertEquals(savedSelection, preferences.all)
        assertEquals(configuration, fixture.settings.loadForEditing().settings)
        assertEquals(before, fixture.database.exportBackup())
        assertEquals(0, fixture.opens.get())
    }

    @OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
    fun testUnavailableSelectionOffersOnlyCompactNoticeAndExplicitRefresh() {
        seedAndSelect()
        val before = fixture.database.exportBackup()
        val adapter = openAndAwait()
        mainThread {
            // Force a deterministic unavailable configuration without using any installed profile.
            val mutable = adapter.javaClass.getDeclaredField("mutable").apply { isAccessible = true }
                .get(adapter) as MutableStateFlow<ContextManagementState>
            mutable.value = mutable.value.copy(requiresRefresh = true, notice = "压缩配置不可用，请重新保存设置")
        }
        node("context-view").assertDoesNotExist()
        node("context-refresh").assertDoesNotExist()
        node("context-advanced").assertDoesNotExist()
        awaitUniqueTag("compression-dialog-refresh")
        node("context-compress").assertIsNotEnabled()
        node("context-compression-confirmation").assertDoesNotExist()
        node("context-notice").assertExists()
        node("compression-dialog-refresh").scrollToVisible().performClick()
        awaitControl("explicit refresh returns to compact choices") {
            adapter.state.value.operation == null && !adapter.state.value.requiresRefresh
        }
        node("compression-dialog-custom").assertExists()
        node("context-compress").assertIsEnabled()
        assertFalse(adapter.state.value.confirmingCompression)
        assertEquals(before, fixture.database.exportBackup())
        val close = node("context-close")
        val dialog = (close.fetchSemanticsNode().root as androidx.compose.ui.platform.ViewRootForTest).view
        close.performClick()
        ui.waitUntil(5_000) {
            var detached = false
            instrumentation.runOnMainSync { detached = !dialog.isAttachedToWindow }
            detached
        }
        node("context-management").assertDoesNotExist()
        awaitUniqueTag("chat-draft")
        assertDraft("retained unsent draft")
        assertEquals(before, fixture.database.exportBackup())
        assertEquals(0, fixture.opens.get())
    }

    fun testPauseWithoutStopRevokesOldCompressionConfirmationAndRetainsRoute() {
        seedAndSelect()
        val before = fixture.database.exportBackup()
        val old = openAndAwait()
        mainThread { old.refresh() }
        awaitControl("explicit read for legacy consent revocation") { old.state.value.snapshot != null && old.state.value.operation == null }
        mainThread {
            offerConfirmationMetadata(old)
            old.requestCompression()
            assertTrue(old.state.value.confirmingCompression)
        }
        realPauseResume(activity, atPause = {
            assertNoVisit()
            old.confirmCompression()
            assertNull(old.state.value.snapshot)
            assertFalse(old.state.value.confirmingCompression)
        })
        val next = restoredAndAwait()
        mainThread {
            old.refresh(); old.confirmCompression()
            assertSame(next, adapter())
            assertNull(next.state.value.snapshot)
        }
        assertEquals(before, fixture.database.exportBackup())
        assertEquals(0, fixture.opens.get())
    }

    fun testBackgroundRoundTripsKeepDraftAndOldAdaptersCannotActOrReopen() {
        val conversation = seedAndSelect()
        val before = fixture.database.exportBackup()
        var previous = openAndAwait()
        node("compression-dialog-custom").performClick()
        node("context-management").performScrollToIndex(2)
        node("compression-dialog-api:responses").scrollToVisible().performClick()
        repeat(2) {
            val old = previous
            realPauseResume(activity, atPause = {
                assertNoVisit()
                old.refresh(); old.confirmCompression()
                assertFalse(old.submitCompression(ContextManagementSelection(null, ProviderProtocol.RESPONSES)))
            })
            previous = restoredAndAwait()
            assertNotSame(old, previous)
            node("context-management").performScrollToIndex(0)
            node("compression-dialog-custom").assertIsOn()
            node("context-management").performScrollToIndex(2)
            node("compression-dialog-api:responses").scrollToVisible().assertIsSelected()
        }
        val old = previous
        stopped {
            assertNoVisit()
            old.refresh(); assertFalse(old.submitCompression(ContextManagementSelection(null, ProviderProtocol.RESPONSES)))
        }
        val next = restoredAndAwait()
        assertNotSame(old, next)
        node("context-management").performScrollToIndex(0)
        node("compression-dialog-custom").assertIsOn()
        mainThread { activity.select(null); old.confirmCompression(); next.confirmCompression(); assertNoVisit() }
        assertChatRoute()
        mainThread { activity.select(conversation); old.refresh(); assertNoVisit() }
        assertEquals(before, fixture.database.exportBackup())
        assertEquals(0, fixture.opens.get())
    }
    fun testSelectionAndPageChangesRevokeBeforeOldCommandsAndSameIdGetsNewVisit() {
        val conversation = seedAndSelect()
        val old = openAndAwait()
        mainThread {
            activity.select(null)
            old.refresh(); old.requestCompression(); old.confirmCompression()
        }
        assertNull(old.state.value.snapshot)
        assertChatRoute()
        mainThread { activity.select(conversation) }
        val next = openAndAwait()
        assertTrue(next.state.value.owner.generation > old.state.value.owner.generation)
        // Re-enter ordinary settings through the real page setter, not Compose disposal alone.
        mainThread {
            val setter = MainActivity::class.java.declaredMethods.single { it.name == "setRetainedPage" }
            setter.apply { isAccessible = true }.invoke(activity, "settings")
            next.refresh(); next.confirmCompression()
        }
        assertNull(next.state.value.snapshot)
        node("context-management").assertDoesNotExist()
        awaitUniqueTag("page:设置")
        assertEquals("retained unsent draft", fixture.database.conversations().single().draft)
        assertEquals(0, fixture.opens.get())
    }
    fun testActivityRecreationDoesNotRestoreContextVisitOrOldClickAuthority() {
        val conversation = seedAndSelect()
        lateinit var oldClick: () -> Unit
        mainThread { oldClick = retainedCompressionClick() }
        val old = openAndAwait()
        activity = recreateActivity(activity)
        node("context-management").assertDoesNotExist()
        mainThread { oldClick(); old.refresh(); old.confirmCompression() }
        assertNull(old.state.value.snapshot)
        node("context-management").assertDoesNotExist()
        val next = openAndAwait()
        assertNotSame(old, next)
        assertEquals(conversation.id, next.state.value.owner.conversationId)
        assertEquals(0, fixture.opens.get())
    }
    fun testSidebarRevokesEntryWithoutVisitAndClosingDoesNotReviveOldClicks() {
        seedAndSelect()
        awaitLocalReaders()
        val before = fixture.database.exportBackup()
        lateinit var oldClick: () -> Unit
        lateinit var behindSidebarClick: () -> Unit
        var generation = -1L
        mainThread {
            generation = editorGeneration()
            oldClick = retainedCompressionClick()
            retainedControls(activity).onOpenSidebar()
            oldClick()
            behindSidebarClick = retainedCompressionClick()
            behindSidebarClick()
            assertNoVisit()
        }
        node("context-management").assertDoesNotExist()
        backToChat(activity) // Dismiss the actual sidebar, without selecting the conversation again.
        assertDraft("retained unsent draft")
        awaitLocalReaders()
        mainThread {
            oldClick(); behindSidebarClick()
            assertNoVisit()
            assertEquals(generation, editorGeneration())
        }
        node("context-management").assertDoesNotExist()
        lateinit var sidebarClick: () -> Unit
        mainThread { sidebarClick = retainedControls(activity).onOpenSidebar }
        val visit = openAndAwait() // Only the newly rendered chat entry can open a visit.
        mainThread {
            // A retained sidebar action also synchronously revokes an already-open context visit.
            sidebarClick()
            assertNoVisit()
            assertNull(visit.state.value.snapshot)
            visit.refresh(); visit.confirmCompression()
            assertNull(visit.state.value.operation)
        }
        assertChatRoute()
        assertEquals(before, fixture.database.exportBackup())
        assertEquals(0, fixture.opens.get())
    }
    fun testSettingsRoundTripWithoutReselectionCannotRestoreOldEntry() {
        seedAndSelect()
        awaitLocalReaders()
        val before = fixture.database.exportBackup()
        lateinit var oldClick: () -> Unit
        lateinit var settingsClick: () -> Unit
        var generation = -1L
        mainThread {
            generation = editorGeneration()
            oldClick = retainedCompressionClick()
            // Isolate the real page setter from sidebar and selection-generation fences.
            page("settings")
            oldClick()
            settingsClick = retainedCompressionClick()
            settingsClick()
            assertNoVisit()
        }
        awaitUniqueTag("page:设置")
        backToChat(activity)
        awaitLocalReaders()
        mainThread {
            oldClick(); settingsClick()
            assertNoVisit()
            assertEquals(generation, editorGeneration())
        }
        node("context-management").assertDoesNotExist()
        assertDraft("retained unsent draft")
        openAndAwait()
        assertEquals(before, fixture.database.exportBackup())
        assertEquals(0, fixture.opens.get())
    }
    fun testStopRevokesOldEntryAndConsentButRestoresConfigurationAutomatically() {
        val conversation = seedAndSelect()
        awaitLocalReaders()
        val before = fixture.database.exportBackup()
        lateinit var oldClick: () -> Unit
        lateinit var backgroundClick: () -> Unit
        var generation = -1L
        mainThread {
            generation = editorGeneration()
            oldClick = retainedCompressionClick()
        }
        stopped {
            oldClick()
            backgroundClick = retainedCompressionClick()
            backgroundClick()
            assertNoVisit() // onStop must revoke even when no visit existed.
        }
        awaitLocalReaders()
        mainThread {
            oldClick(); backgroundClick()
            assertNoVisit()
            assertEquals(generation, editorGeneration())
        }
        node("context-management").assertDoesNotExist()
        val old = openAndAwait()
        mainThread { old.refresh() }
        awaitControl("explicit read for legacy consent revocation") { old.state.value.snapshot != null && old.state.value.operation == null }
        mainThread { offerConfirmationMetadata(old) }
        node("context-confirm-compress").assertDoesNotExist()
        // Retain the actual one-step submit callback without issuing a paid request.
        val oldSubmit: () -> Boolean = { old.submitCompression(ContextManagementSelection(null, ProviderProtocol.RESPONSES)) }
        stopped {
            assertNoVisit()
            assertNull(old.state.value.snapshot)
            assertFalse(old.state.value.confirmingCompression)
            old.refresh(); old.requestCompression(); assertFalse(oldSubmit()); oldClick()
            assertNull(old.state.value.operation)
            assertNoVisit()
        }
        val next = restoredAndAwait()
        mainThread {
            old.refresh(); old.requestCompression(); assertFalse(oldSubmit()); oldClick(); backgroundClick()
            assertNull(old.state.value.snapshot)
            assertFalse(old.state.value.confirmingCompression)
            assertSame(next, adapter())
        }
        assertNotSame(old, next)
        assertEquals(conversation.id, next.state.value.owner.conversationId)
        mainThread {
            old.refresh(); assertFalse(oldSubmit()); oldClick(); backgroundClick()
            assertSame(next, adapter())
            assertNull(next.state.value.snapshot)
        }
        assertEquals(before, fixture.database.exportBackup())
        assertEquals(0, fixture.opens.get())
    }
    fun testSameConversationReentryClosesRevokedRouteWithoutChangingHistoryOrDraft() {
        val conversation = seedAndSelect()
        val before = fixture.database.exportBackup()
        val old = openAndAwait()
        mainThread {
            activity.select(conversation)
            old.refresh(); old.requestCompression(); old.confirmCompression()
            assertNull(old.state.value.snapshot)
            assertNull(old.state.value.operation)
        }
        assertChatRoute()
        assertDraft("retained unsent draft")
        val next = openAndAwait()
        assertNotSame(old, next)
        assertEquals(conversation.id, next.state.value.owner.conversationId)
        assertEquals(before, fixture.database.exportBackup())
        assertEquals(0, fixture.opens.get())
    }
    fun testStaleChatClickCannotOpenContextFromAnotherPageOrNewEditor() {
        val conversation = seedAndSelect()
        lateinit var oldClick: () -> Unit
        mainThread { oldClick = retainedCompressionClick() }
        openSettings()
        mainThread { oldClick() }
        node("context-management").assertDoesNotExist()
        backToChat(activity)
        mainThread { activity.select(conversation); oldClick() }
        node("context-management").assertDoesNotExist()
        assertEquals(0, fixture.opens.get())
    }
}
