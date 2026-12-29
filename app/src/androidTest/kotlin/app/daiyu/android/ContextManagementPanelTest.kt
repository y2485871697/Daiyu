package app.daiyu.android

import androidx.activity.compose.setContent
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.semantics.SemanticsActions
import app.daiyu.android.model.SummaryReasoningLevel
import androidx.compose.ui.test.*
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import app.daiyu.android.storage.ProviderCatalogRunTarget
import app.daiyu.android.storage.ProviderEditorSlot
import app.daiyu.android.ui.screens.chat.context.CompressionDialogDraft
import app.daiyu.android.ui.screens.chat.context.CompressionDialogSeed
import app.daiyu.android.ui.screens.chat.context.ContextManagementPresentation
import app.daiyu.android.context.*
import app.daiyu.android.data.model.AppearanceSettings
import app.daiyu.android.domain.*
import app.daiyu.android.domain.context.ContextRevision
import app.daiyu.android.model.ProviderProtocol
import app.daiyu.android.ui.app.AgentAppTheme
import app.daiyu.android.ui.screens.chat.context.ContextManagementRoute
import app.daiyu.android.ui.screens.settings.SettingsModelSource
import kotlinx.coroutines.flow.MutableStateFlow

/** Actual compact route with controlled worker completion; no transport or archive UI. */
class ContextManagementPanelTest : WiredActivityTestCase() {
    private val owner = ContextManagementOwner(ConversationId("exact-child-not-parent"), 31)
    private fun snapshot(): ContextManagementSnapshot {
        val message = Message(MessageId("raw-message"), owner.conversationId, RunId("raw-run"), "user",
            listOf(MessageBlock.Text("literal", "<script>do not execute tools</script>")), RunStatus.COMPLETED)
        val configuration = CompressionSettings(contextWindowTokens = 10000, reserveTokens = 1000, keepTurns = 1)
        return ContextManagementSnapshot(owner.conversationId, ContextRevision.digest(listOf(message)),
            listOf(message), PreparedContext(listOf(message), 1234, null), configuration, null)
    }
    private var routeCloses = 0
    private val preferences = mutableListOf<CompressionDialogSeed>()
    private inner class Actions(private val holdRefresh: Boolean = false, private val accepts: Boolean = true) : ContextManagementControllerAdapter {
        override val state = MutableStateFlow(ContextManagementState(owner,
            snapshot = if (holdRefresh) null else snapshot()))
        var delayNextRefresh = false
        val events = mutableListOf<String>()
        var selection: ContextManagementSelection? = null
        override fun refresh() {
            events.add("refresh")
            state.value = state.value.copy(snapshot = if (holdRefresh) null else state.value.snapshot,
                operation = if (holdRefresh || delayNextRefresh) ContextManagementOperation.REFRESH else null,
                confirmingCompression = false, requiresRefresh = false, notice = null)
        }
        override fun selectCompression(selection: ContextManagementSelection): Boolean = error("no legacy selection step")
        override fun submitCompression(selection: ContextManagementSelection?): Boolean {
            if (state.value.compressionAccepted) return false
            events.add("submit"); this.selection = selection
            if (!accepts) return false
            state.value = state.value.copy(compressionAccepted = true, confirmingCompression = false)
            return true
        }
        override fun requestCompression() { error("route must select first") }
        override fun dismissCompression() {
            events.add("dismiss"); state.value = state.value.copy(confirmingCompression = false)
        }
        override fun confirmCompression() {
            events.add("confirm"); state.value = state.value.copy(confirmingCompression = false,
                operation = ContextManagementOperation.COMPRESS)
        }
        override fun cancel() { events.add("cancel"); state.value = state.value.copy(cancellationRequested = true) }
        override fun close() { events.add("close") }
        override fun openArchive() { error("no archive entry") }
        override fun nextArchivePage() { error("no archive entry") }
        override fun previousArchivePage() { error("no archive entry") }
    }
    private fun show(actions: Actions, presentation: ContextManagementPresentation = ContextManagementPresentation(),
        awaitConfiguration: Boolean = true, seed: CompressionDialogSeed? = null,
        seedLoading: Boolean = false) {
        val source = SettingsModelSource(fixture.application, fixture.controller.providers)
        mainThread { activity.setContent {
            AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                ContextManagementRoute(actions,
                    source, onClose = { routeCloses++ },
                    presentation = presentation, seed = seed, seedLoading = seedLoading,
                    onPreferenceChanged = { preferences.add(it) })
            }
        } }
        if (awaitConfiguration) awaitUniqueTag("context-management") else awaitVisualIdle()
    }
    @OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
    fun testRepeatedCompressionModelSelectionKeepsPickerAndOnlyChangesDraft() {
        val catalog = fixture.settings.modelCatalogSnapshot()
        assertEquals(app.daiyu.android.model.catalog.CatalogCommitResult.COMMITTED,
            fixture.settings.modelCatalog.compareAndAppend(catalog.providerIdentity, catalog.revision,
                listOf(app.daiyu.android.model.catalog.SavedCatalogModel("picker-audit-b", "picker-audit-b",
                    app.daiyu.android.model.catalog.CatalogModelParameters()))) { false })
        val source = SettingsModelSource(fixture.application, fixture.controller.providers)
        val choices = source.choices(setOf(ProviderProtocol.RESPONSES, ProviderProtocol.CHAT_COMPLETIONS, ProviderProtocol.MESSAGES))
        val presentation = ContextManagementPresentation()
        val actions = Actions()
        val before = fixture.settings.load()
        show(actions, presentation)
        node("compression-dialog-custom").performClick()
        assertTrue(preferences.isEmpty()) // No custom target yet.
        node("compression-dialog-model").performClick()
        ui.waitUntil(timeoutMillis = 5000) {
            ui.onAllNodes(hasTestTag("chat-model-picker") and SemanticsMatcher.expectValue(
                androidx.compose.ui.semantics.SemanticsProperties.StateDescription, "模型目录读取完成")).fetchSemanticsNodes().size == 1
        }
        val sheet = node("chat-selection-sheet").fetchSemanticsNode().root
        val provider = choices.first().provider.slotId
        node("chat-model-search").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.SetText) {
            assertTrue(it(androidx.compose.ui.text.AnnotatedString(choices.first().providerName)))
        }
        for (choice in choices.take(2)) {
            val id = choice.selection.record.id
            ui.onNode(hasTestTag("chat-model-option:$id") or hasTestTag("chat-model-option:$provider:$id")).performClick()
            assertTrue(presentation.choosingModel)
            assertEquals(choice.key, presentation.draft?.modelKey)
            assertEquals(choice.key, preferences.last().draft.modelKey)
            assertEquals(presentation.binding, preferences.last().settings().binding)
            assertEquals(id, checkNotNull(CatalogSummaryBindings.decode(checkNotNull(presentation.binding))).apiModel)
            assertSame(sheet, node("chat-selection-sheet").fetchSemanticsNode().root)
            node("chat-model-option:$id").assertIsSelected()
            ui.onNodeWithText("正在读取模型目录…").assertDoesNotExist()
            assertNull(actions.selection)
        }
        awaitNodeWindowFocus(node("chat-selection-sheet"))
        dismissIme()
        awaitDialogImeFrame(node("chat-selection-sheet"), false)
        instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
        ui.waitUntil(timeoutMillis = 5000) { !presentation.choosingModel }
        awaitUniqueTag("context-management")
        assertFalse(presentation.choosingModel)
        assertEquals(before, fixture.settings.load())
        assertFalse(actions.events.contains("submit"))
        assertEquals(0, routeCloses)
        assertEquals(0, fixture.opens.get())
    }

    fun testCompactRouteShowsNoDiagnosticEntryAndDoesNotStartRequest() {
        val actions = Actions(); show(actions)
        node("compression-dialog-custom").assertIsOff()
        for (tag in listOf("context-view", "context-refresh", "context-advanced", "context-open-archive",
            "context-select-target", "context-current-message-0")) node(tag).assertDoesNotExist()
        ui.onNodeWithText("查看本机上下文", substring = true).assertDoesNotExist()
        ui.onNodeWithText("<script>do not execute tools", substring = true).assertDoesNotExist()
        assertTrue(actions.events.isEmpty())
        assertEquals(0, fixture.opens.get())
    }
    fun testOpeningWhileSeedIsPendingNeverShowsAnUnloadedConfigurationAndBackCloses() {
        val actions = Actions(holdRefresh = true); show(actions, awaitConfiguration = false, seedLoading = true)
        assertNull(actions.state.value.operation)
        assertNull(actions.state.value.snapshot)
        ui.onNodeWithText("压缩会话").assertDoesNotExist()
        node("context-management-unavailable").assertDoesNotExist()
        node("context-close").assertDoesNotExist()
        node("context-management").assertDoesNotExist()
        node("compression-dialog-custom").assertDoesNotExist()
        node("compression-dialog-model").assertDoesNotExist()
        instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
        awaitVisualIdle()
        assertEquals(listOf("close"), actions.events)
        assertNull(actions.selection)
        assertEquals(1, routeCloses)
        assertEquals(0, fixture.opens.get())
    }

    fun testPreloadedConfigurationCanSubmitOnceBeforeAnySnapshotExists() {
        val actions = Actions(holdRefresh = true)
        val selected = binding("cached", ProviderProtocol.RESPONSES)
        val seed = CompressionDialogSeed(CompressionDialogDraft(true, "cached model", "cached/model", ProviderProtocol.RESPONSES), selected)
        show(actions, seed = seed)
        assertNull(actions.state.value.snapshot)
        assertNull(actions.state.value.operation)
        assertTrue(actions.events.isEmpty())
        node("compression-dialog-custom").assertIsEnabled().assertIsOn()
        node("compression-dialog-model").assertIsEnabled().assertTextContains("cached model")
        node("compression-dialog-api:responses").assertIsEnabled().assertIsSelected()
        node("context-compress").assertIsEnabled().performClick()
        awaitVisualIdle()
        assertEquals(listOf("submit"), actions.events)
        assertEquals(ContextManagementSelection(selected, ProviderProtocol.RESPONSES), actions.selection)
        assertEquals(1, routeCloses)
        assertEquals(0, fixture.opens.get())
    }

    fun testEditingPreloadedDraftKeepsTheSelectedModelUntilConfirmation() {
        val actions = Actions(holdRefresh = true)
        val presentation = ContextManagementPresentation()
        val selected = binding("cached", ProviderProtocol.RESPONSES)
        val seed = CompressionDialogSeed(CompressionDialogDraft(true, "cached model", "cached/model", ProviderProtocol.RESPONSES), selected)
        show(actions, presentation, seed = seed)
        node("context-management").scrollToDescendant(hasTestTag("compression-dialog-api:${ProviderProtocol.CHAT_COMPLETIONS.wireName}"))
        node("compression-dialog-api:${ProviderProtocol.CHAT_COMPLETIONS.wireName}").assertIsEnabled().performClick().assertIsSelected()
        assertNull(actions.state.value.snapshot)
        assertEquals(selected, presentation.binding)
        assertEquals(ProviderProtocol.CHAT_COMPLETIONS, presentation.draft?.protocol)
        assertEquals(listOf("dismiss"), actions.events)
        node("context-compress").assertIsEnabled().performClick()
        awaitVisualIdle()
        assertEquals(ContextManagementSelection(selected, ProviderProtocol.CHAT_COMPLETIONS), actions.selection)
        assertEquals(0, fixture.opens.get())
    }

    fun testDelayedSavedCustomModelAndProtocolAppearTogetherInTheFirstConfiguration() {
        val actions = Actions(holdRefresh = true)
        val presentation = ContextManagementPresentation()
        val saved = binding("saved", ProviderProtocol.RESPONSES)
        val automatic = binding("automatic", ProviderProtocol.CHAT_COMPLETIONS)
        var loading by mutableStateOf(true)
        mainThread { activity.setContent {
            AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                ContextManagementRoute(actions, SettingsModelSource(fixture.application, fixture.controller.providers),
                    onClose = {}, presentation = presentation, seedLoading = loading,
                    seed = CompressionDialogSeed.from(ManualCompressionSettings(true, saved, "saved provider / saved model", ProviderProtocol.RESPONSES)))
            }
        } }
        awaitVisualIdle()
        node("compression-dialog-custom").assertDoesNotExist()
        assertNull(presentation.draft)
        mainThread {
            actions.state.value = actions.state.value.copy(snapshot = snapshot().copy(
                savedConfiguration = snapshot().configuration!!.copy(summaryModel = automatic,
                    summaryProtocol = ProviderProtocol.CHAT_COMPLETIONS)))
            loading = false
        }
        awaitUniqueTag("context-management")
        node("compression-dialog-custom").assertIsOn()
        node("compression-dialog-model").assertTextContains("saved provider / saved model")
        node("compression-dialog-api:responses").assertIsSelected()
        assertEquals(saved, presentation.binding)
        assertTrue(actions.events.isEmpty())
        assertEquals(0, fixture.opens.get())
    }

    fun testDelayedDisabledConfigurationDoesNotInferCustomModelFromAStaleLabel() {
        fixture.application.getSharedPreferences("settings-model-selection", android.content.Context.MODE_PRIVATE)
            .edit().putString("compression.label", "old custom model")
            .putString("compression.key", "old/key").commit()
        val actions = Actions(holdRefresh = true); show(actions, awaitConfiguration = false)
        node("compression-dialog-custom").assertDoesNotExist()
        mainThread { actions.state.value = actions.state.value.copy(operation = null, snapshot = snapshot()) }
        awaitUniqueTag("context-management")
        node("compression-dialog-custom").assertIsOff()
        node("compression-dialog-model").assertDoesNotExist()
        assertEquals(0, fixture.opens.get())
    }

    fun testInitialLoadFailureKeepsRetryAndCloseWithoutShowingFalseDefaults() {
        val actions = Actions(holdRefresh = true); show(actions, awaitConfiguration = false)
        mainThread { actions.state.value = actions.state.value.copy(operation = null,
            requiresRefresh = true, notice = "配置读取失败，请刷新") }
        awaitUniqueTag("compression-dialog-refresh")
        node("compression-dialog-custom").assertDoesNotExist()
        node("compression-dialog-refresh").performClick()
        awaitVisualIdle()
        assertEquals(listOf("refresh"), actions.events)
        node("compression-dialog-custom").assertDoesNotExist()
        mainThread { actions.state.value = actions.state.value.copy(operation = null,
            requiresRefresh = true, notice = "配置读取失败，请刷新") }
        node("context-close").assertIsEnabled().performClick()
        awaitVisualIdle()
        assertEquals(listOf("refresh", "close"), actions.events)
        assertEquals(1, routeCloses)
        assertEquals(0, fixture.opens.get())
    }
    fun testInvalidCompletedConfigurationKeepsTheRealFailureInsteadOfDefaultModelSettings() {
        val actions = Actions(holdRefresh = true); show(actions, awaitConfiguration = false)
        mainThread { actions.state.value = actions.state.value.copy(operation = null,
            snapshot = snapshot().copy(configuration = null, savedConfiguration = null),
            notice = "压缩配置不可用，请重新保存设置") }
        awaitUniqueTag("compression-dialog-refresh")
        ui.onNodeWithText("压缩配置不可用，请重新保存设置").assertExists()
        node("compression-dialog-custom").assertDoesNotExist()
        node("context-compress").assertDoesNotExist()
        node("context-close").performClick()
        assertEquals(1, routeCloses)
        assertNull(actions.selection)
        assertEquals(0, fixture.opens.get())
    }

    fun testPausedBeforeFirstConfigurationHasExplicitResumeAndCloseWithoutFalseDefaults() {
        var resumes = 0
        mainThread { activity.setContent {
            AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                ContextManagementRoute(null,
                    SettingsModelSource(fixture.application, fixture.controller.providers),
                    onClose = { routeCloses++ }, onResume = { resumes++ })
            }
        } }
        awaitUniqueTag("compression-dialog-refresh")
        node("compression-dialog-custom").assertDoesNotExist()
        node("compression-dialog-refresh").performClick()
        awaitVisualIdle()
        assertEquals(1, resumes)
        node("context-close").performClick()
        awaitVisualIdle()
        assertEquals(1, routeCloses)
        assertEquals(0, fixture.opens.get())
    }

    fun testOneConfirmationSubmitsExactSelectionAndClosesWithoutAnotherConfirmation() {
        val actions = Actions(); show(actions)
        node("context-compress").performClick()
        awaitVisualIdle()
        assertEquals(ContextManagementSelection(null, ProviderProtocol.CHAT_COMPLETIONS), actions.selection)
        assertEquals(listOf("submit"), actions.events)
        assertTrue(actions.state.value.compressionAccepted)
        assertEquals(1, routeCloses)
        node("context-compression-confirmation").assertDoesNotExist()
        node("context-confirm-compress").assertDoesNotExist()
        node("compression-dialog-operation").assertDoesNotExist()
        assertEquals(0, fixture.opens.get())
    }
    fun testRejectedSubmissionKeepsConfigurationAndDoesNotOpenSecondaryConfirmation() {
        val actions = Actions(accepts = false); show(actions)
        node("context-compress").performClick()
        awaitVisualIdle()
        assertEquals(listOf("submit"), actions.events)
        assertFalse(actions.state.value.compressionAccepted)
        assertEquals(0, routeCloses)
        node("context-management").assertExists()
        node("context-compression-confirmation").assertDoesNotExist()
        ui.onNodeWithText("当前有任务占用，请稍后再压缩").assertExists()
        assertEquals(0, fixture.opens.get())
    }
    fun testFailureRefreshNeverSelectsOrConfirmsAutomatically() {
        val actions = Actions(); show(actions)
        mainThread { actions.state.value = actions.state.value.copy(requiresRefresh = true, notice = "结果未确认，请刷新") }
        node("context-compress").assertIsNotEnabled()
        node("compression-dialog-refresh").scrollToVisible().performClick()
        awaitVisualIdle()
        node("context-compress").assertIsEnabled()
        assertEquals(listOf("refresh"), actions.events)
        assertNull(actions.selection)
        assertEquals(0, fixture.opens.get())
    }
    private fun binding(model: String, protocol: ProviderProtocol): SummaryModelBinding {
        val identity = java.util.UUID.nameUUIDFromBytes(model.toByteArray()).toString()
        return CatalogSummaryBindings.encode(ProviderCatalogRunTarget(ProviderEditorSlot("00000000-0000-0000-0000-000000000003", 7),
            identity, 11, identity, "api-$model", protocol))
    }

    fun testExplicitRefreshInitializesOnlyFromCompletedFreshSnapshot() {
        val presentation = ContextManagementPresentation()
        val actions = Actions()
        val a = binding("A", ProviderProtocol.RESPONSES)
        val b = binding("B", ProviderProtocol.CHAT_COMPLETIONS)
        actions.state.value = actions.state.value.copy(snapshot = snapshot().copy(
            savedConfiguration = snapshot().configuration!!.copy(summaryModel = a)))
        show(actions, presentation)
        awaitVisualIdle()
        assertNull(presentation.binding)
        node("compression-dialog-custom").assertIsOff()
        mainThread {
            actions.delayNextRefresh = true
            actions.state.value = actions.state.value.copy(requiresRefresh = true)
        }
        node("compression-dialog-refresh").scrollToVisible().performClick()
        awaitVisualIdle()
        assertEquals(ContextManagementOperation.REFRESH, actions.state.value.operation)
        assertNull(presentation.draft)
        assertNull(presentation.binding)
        mainThread {
            actions.state.value = actions.state.value.copy(operation = null, requiresRefresh = false,
                snapshot = snapshot().copy(savedConfiguration = snapshot().configuration!!.copy(summaryModel = b)))
        }
        awaitVisualIdle()
        assertNull(presentation.binding)
        node("compression-dialog-custom").assertIsOff()
        assertEquals(ProviderProtocol.CHAT_COMPLETIONS, presentation.draft!!.protocol)
        assertFalse(actions.events.contains("submit"))
        assertEquals(0, fixture.opens.get())
    }

    fun testAdapterReplacementKeepsUnsavedExactTargetWithoutSubmitting() {
        val a = binding("A", ProviderProtocol.RESPONSES)
        val b = binding("B", ProviderProtocol.CHAT_COMPLETIONS)
        val presentation = ContextManagementPresentation().apply {
            retain(CompressionDialogDraft(true, "unsaved A", "local-A", ProviderProtocol.RESPONSES), a)
        }
        val old = Actions(accepts = false)
        val fresh = Actions(accepts = false)
        fresh.state.value = fresh.state.value.copy(snapshot = snapshot().copy(
            savedConfiguration = snapshot().configuration!!.copy(summaryModel = b)))
        var current by mutableStateOf<ContextManagementControllerAdapter?>(old)
        mainThread { activity.setContent {
            AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                val captured = current
                ContextManagementRoute(captured,
                    SettingsModelSource(fixture.application, fixture.controller.providers), onClose = { routeCloses++ },
                    presentation = presentation, isCurrent = { current === captured })
            }
        } }
        awaitUniqueTag("context-management")
        mainThread { current = null }
        awaitVisualIdle()
        node("context-compress").assertIsNotEnabled()
        node("context-management-paused").assertDoesNotExist()
        mainThread { current = fresh }
        awaitVisualIdle()
        node("compression-dialog-custom").assertIsOn()
        assertEquals(a, presentation.binding)
        assertTrue(fresh.events.isEmpty())
        assertFalse(old.events.contains("submit"))
        node("context-compress").performClick()
        awaitVisualIdle()
        assertEquals(ContextManagementSelection(a, ProviderProtocol.RESPONSES), fresh.selection)
        assertEquals(listOf("submit"), fresh.events)
        assertEquals(0, fixture.opens.get())
        assertEquals(0, routeCloses)
    }


    fun testLongPressManualCompressionModel() {
        val actions = Actions(holdRefresh = true)
        val presentation = ContextManagementPresentation()
        val protocol = ProviderProtocol.RESPONSES
        val selected = binding("manual", protocol)
        val saved = ManualCompressionSettings(true, selected, "火山订阅 / deepseek-v4.1-flash", protocol)
        show(actions, presentation, seed = CompressionDialogSeed.from(saved))
        fun open() {
            val row = node("compression-dialog-model")
            awaitDialogTouchReady(row)
            row.performTouchInput { longClick() }
            awaitUniqueTag("thinking-depth-slider")
            awaitDialogTouchReady(node("thinking-depth-slider"))
        }
        open()
        val sheet = node("thinking-depth-slider").fetchSemanticsNode().root
        node("subagent-thinking-value").assertTextEquals("关闭")
        node("thinking-depth-slider").performTouchInput { click(center) }
        awaitVisualIdle()
        assertNull(actions.selection)
        assertFalse(presentation.choosingModel)
        val changed = CompressionDialogSeed(checkNotNull(presentation.draft), presentation.binding)
        assertEquals(saved.copy(reasoning = SummaryReasoningLevel.MEDIUM), changed.settings())
        assertEquals(changed, preferences.single())
        assertSame(sheet, node("thinking-depth-slider").fetchSemanticsNode().root)
        node("subagent-thinking-value").assertTextEquals("中")
        val viewport = ui.onNode(hasTestTag("preview-dialog-viewport") and hasAnyDescendant(hasTestTag("thinking-depth-slider")))
        val bitmap = captureScreenNode(viewport).asAndroidBitmap()
        val dir = java.io.File(activity.getExternalFilesDir(null), "visual-diagnostics/summary-effort").apply { mkdirs() }
        java.io.File(dir, "manual.png").outputStream().use { check(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)) }
        node("thinking-depth-slider").performSemanticsAction(SemanticsActions.SetProgress) { assertTrue(it(2f)) }
        node("subagent-thinking-value").assertTextEquals("低")
        assertSame(sheet, node("thinking-depth-slider").fetchSemanticsNode().root)
        awaitNodeWindowFocus(node("thinking-depth-slider"))
        instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
        awaitNodeWindowFocus(node("context-close"))
        node("context-close").performClick()
        assertNull(actions.selection)
        assertEquals(1, routeCloses)
        assertEquals(saved.copy(reasoning = SummaryReasoningLevel.LOW), preferences.last().settings())
        // Recreate the sheet from its independent preference record, not the in-memory draft.
        val isolated = testContext(instrumentation.targetContext, "manual-reopen-${java.util.UUID.randomUUID()}")
        ManualCompressionSettingsStore(isolated).save(preferences.last().settings())
        val reopened = Actions(holdRefresh = true)
        show(reopened, seed = CompressionDialogSeed.from(ManualCompressionSettingsStore(isolated).snapshot()))
        node("compression-dialog-model").assertTextContains(checkNotNull(saved.modelLabel))
        node("compression-dialog-api:responses").assertIsSelected()
        open()
        node("subagent-thinking-value").assertTextEquals("低")
        assertNull(reopened.selection)
        instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
        awaitNodeWindowFocus(node("context-compress"))
        node("context-compress").performClick()
        awaitVisualIdle()
        assertEquals(ContextManagementSelection(selected, protocol, SummaryReasoningLevel.LOW), reopened.selection)
        assertEquals(1, reopened.events.count { it == "submit" })
        assertEquals(2, preferences.size)
        assertEquals(0, fixture.opens.get())
    }
}
