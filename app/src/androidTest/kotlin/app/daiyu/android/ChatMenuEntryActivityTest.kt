package app.daiyu.android

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import android.app.Instrumentation
import android.content.Intent
import androidx.compose.ui.test.*
import app.daiyu.android.platform.PlatformSafGrants
import java.util.concurrent.atomic.AtomicInteger
import app.daiyu.android.ui.screens.chat.conversation.ChatMenuAction

/** Real menu callbacks enter existing owners; opening a page must not send a request. */
class ChatMenuEntryActivityTest : WiredActivityTestCase() {
    private fun selectDraft() {
        val conversation = fixture.database.create("default")
        fixture.database.draft(conversation.id, "menu draft stays unsent")
        mainThread { activity.select(conversation) }
        awaitControl("menu readers idle") { !fixture.controller.dataBusy }
        assertDraft("menu draft stays unsent")
    }

    private fun menu(action: ChatMenuAction) {
        ui.onNodeWithContentDescription("更多").performClick()
        if (action == ChatMenuAction.OPEN_TERMINAL) node("chat-menu:${action.name}").assertTextContains("打开终端")
        if (action == ChatMenuAction.OPEN_BROWSER) node("chat-menu:${action.name}").assertTextContains("打开浏览器")
        node("chat-menu:${action.name}").scrollToVisible().performClick()
    }

    private fun context(action: ChatMenuAction) {
        selectDraft()
        val before = fixture.database.exportBackup()
        menu(action)
        node("context-management").assertExists()
        node("compression-dialog-custom").assertExists()
        node("context-compress").assertIsDisplayed().assertTextContains("确定")
        node("context-close").assertIsDisplayed().assertTextContains("取消")
        node("context-refresh").assertDoesNotExist()
        node("context-advanced").assertDoesNotExist()
        assertEquals(before, fixture.database.exportBackup())
        assertEquals(0, fixture.opens.get())
        backToChat(activity)
        assertDraft("menu draft stays unsent")
    }

    fun testExternalPageEntryClosesRetainedOverflowAndReturnDoesNotReopenIt() {
        selectDraft()
        val before = fixture.database.exportBackup()
        val controls = retainedControls(activity)
        ui.onNodeWithContentDescription("更多").performTouchInput { click() }
        node("chat-overflow-menu").assertIsDisplayed()
        ui.onNodeWithContentDescription("更多").assertIsSelected()
        // Navigate independently of ChatMenuItem's own dismissal callback.
        mainThread { controls.onMenuAction(ChatMenuAction.SETTINGS) }
        awaitUniqueTag("page:设置")
        node("chat-overflow-menu").assertDoesNotExist()
        backToChat(activity)
        node("chat-overflow-menu").assertDoesNotExist()
        ui.onNodeWithContentDescription("更多").assertIsNotSelected()
        assertDraft("menu draft stays unsent")
        assertEquals(before, fixture.database.exportBackup())
        assertEquals(0, fixture.opens.get())
        ui.onNodeWithContentDescription("更多").performTouchInput { click() }
        node("chat-overflow-menu").assertIsDisplayed()
    }

    fun testOpeningSidebarClosesOverflowBeforeSettingsAndKeepsDraft() {
        selectDraft()
        val before = fixture.database.exportBackup()
        ui.onNodeWithContentDescription("更多").performTouchInput { click() }
        node("chat-overflow-menu").assertIsDisplayed()
        // Semantics is an independent navigation entry, not the menu's outside scrim.
        ui.mainClock.autoAdvance = false
        try {
            ui.onNode(hasContentDescription("打开侧边栏") and hasClickAction())
                .performSemanticsAction(SemanticsActions.OnClick) { assertTrue(it()) }
            repeat(2) { ui.mainClock.advanceTimeByFrame() }
            ui.onNodeWithTag("chat-menu-exiting", useUnmergedTree = true).assertExists()
        } finally { ui.mainClock.autoAdvance = true }
        val exiting = ui.onAllNodesWithTag("chat-menu-exiting", useUnmergedTree = true)
        ui.waitUntil(5_000) { exiting.fetchSemanticsNodes().isEmpty() }
        node("chat-overflow-menu").assertDoesNotExist()
        val settings = ui.onNode(hasContentDescription(activity.getString(R.string.route_settings)) and hasClickAction())
        ui.waitUntil(5_000) { settings.isDisplayed() }
        settings.performTouchInput { click() }
        awaitUniqueTag("page:设置")
        node("chat-overflow-menu").assertDoesNotExist()
        backToChat(activity)
        node("chat-overflow-menu").assertDoesNotExist()
        ui.onNodeWithContentDescription("更多").assertIsNotSelected()
        mainThread { assertEquals(false, invokeHost(activity, "getSidebarVisible")) }
        assertDraft("menu draft stays unsent")
        assertEquals(before, fixture.database.exportBackup())
        assertEquals(0, fixture.opens.get())
    }

    fun testNewChatMenuCreatesEmptyConversationAndPreservesBothPreviousDrafts() {
        selectDraft()
        val conversation = fixture.database.conversations().single()
        mainThread { fixture.database.draft("未附着草稿") }
        menu(ChatMenuAction.NEW_CHAT)
        awaitUniqueTag("chat-draft")
        assertDraft("")
        val conversations = fixture.database.conversations()
        assertEquals("menu draft stays unsent", conversations.single { it.id == conversation.id }.draft)
        val created = conversations.single { it.id != conversation.id }
        assertEquals("", created.draft)
        assertTrue(fixture.database.messages(created.id).isEmpty())
        assertEquals(created.id.value, fixture.controller.preferences.getString("selected", null))
        assertEquals("未附着草稿", fixture.database.draft())
        assertEquals(2, conversations.size)
        assertEquals(0, fixture.opens.get())
        mainThread { activity.select(conversation) }
        assertDraft("menu draft stays unsent")
    }

    fun testSearchMenuOpensMessageHistoryAndReturnsWithoutConsumingDraft() {
        selectDraft()
        val before = fixture.database.exportBackup()
        menu(ChatMenuAction.SEARCH)
        awaitUniqueTag("search-history-dialog")
        ui.onNodeWithTag("chat-messages", useUnmergedTree = true).assertExists()
        node("page:${activity.getString(R.string.search_messages_title)}").assertDoesNotExist()
        node("search:query").assertIsDisplayed()
        assertEquals(before, fixture.database.exportBackup())
        assertEquals(0, fixture.opens.get())
        backToChat(activity)
        assertDraft("menu draft stays unsent")
    }

    fun testNewAndSearchRetainedCallbacksCannotLeaveSettingsOrReplaceAnotherEditor() {
        selectDraft()
        val oldMenu = retainedControls(activity).onMenuAction
        val before = fixture.database.exportBackup()
        openSettings()
        mainThread {
            oldMenu(ChatMenuAction.NEW_CHAT)
            oldMenu(ChatMenuAction.SEARCH)
        }
        node("page:设置").assertExists()
        backToChat(activity)
        mainThread { activity.select(fixture.database.conversations().single()) }
        mainThread {
            oldMenu(ChatMenuAction.NEW_CHAT)
            oldMenu(ChatMenuAction.SEARCH)
        }
        assertDraft("menu draft stays unsent")
        assertEquals(before, fixture.database.exportBackup())
        assertEquals(0, fixture.opens.get())
    }

    fun testBrowserMenuOpensVisiblePageWithoutCreatingRunOrConsumingDraft() {
        selectDraft()
        val before = fixture.database.exportBackup()
        menu(ChatMenuAction.OPEN_BROWSER)
        node("browser-visual-page").assertExists()
        ui.onNodeWithTag("browser-visual-empty", useUnmergedTree = true).assertIsDisplayed().assertTextEquals(activity.getString(R.string.om_browser_enter_url_hint))
        node("browser-visual-tabs").assertTextEquals("1/3")
        node("browser-visual-new-tab").assertIsEnabled()
        node("browser-visual-takeover").assertDoesNotExist()
        assertEquals(0, fixture.opens.get())
        assertEquals(before, fixture.database.exportBackup())
        node("browser-visual-back").performClick()
        assertDraft("menu draft stays unsent")
        assertEquals(0, fixture.opens.get())
    }

    fun testTokenMenuShowsUsageWithoutSending() {
        selectDraft()
        val before = fixture.database.exportBackup()
        node("chat-context").assertIsDisplayed().assertHasClickAction()
        node("chat-context").performTouchInput { click() }
        node("chat-usage-dialog").assertDoesNotExist()
        node("chat-context").performTouchInput { longClick() }
        node("chat-usage-dialog").assertDoesNotExist()
        menu(ChatMenuAction.CONTEXT_STATS)
        awaitUniqueTag("chat-usage-dialog")
        node("chat-usage-dialog").assertExists()
        awaitUniqueTag("chat-usage-empty")
        ui.onNodeWithText("暂无用量").assertIsDisplayed()
        for (label in listOf("关闭", "刷新", "统计对象：本会话", "统计对象：全部会话", "详细用量")) {
            ui.onNodeWithText(label).assertDoesNotExist()
        }
        instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
        ui.waitForIdle()
        node("chat-usage-dialog").assertDoesNotExist()
        assertEquals(before, fixture.database.exportBackup())
        assertEquals(0, fixture.opens.get())
        assertDraft("menu draft stays unsent")
    }
    fun testCompressMenuEntersExistingContextWithoutSending() = context(ChatMenuAction.COMPRESS_CONTEXT)

    fun testAutomaticCompressionMenuTogglesSavedConfigurationWithoutSending() {
        val preferences = instrumentation.targetContext.getSharedPreferences("context-compression", 0)
        val previous = preferences.all.toMap()
        val store = app.daiyu.android.context.ProductionCompressionSettingsStore(preferences)
        try {
            store.save(app.daiyu.android.context.ProductionCompressionSettings(
                automatic = true, contextWindowTokens = 10000,
                summaryModel = app.daiyu.android.context.SummaryModelBinding("menu-fixture", "menu-model")))
            activity = recreateActivity(activity)
            selectDraft()
            val before = fixture.database.exportBackup()
            ui.onNodeWithContentDescription("更多").performClick()
            ui.waitUntil(5_000) {
                ui.onAllNodes(hasTestTag("chat-menu:AUTO_COMPRESS") and isEnabled()).fetchSemanticsNodes().size == 1
            }
            node("chat-menu:AUTO_COMPRESS").scrollToVisible().performClick()
            awaitControl("automatic compression saved") { !store.snapshot().automatic }
            node("chat-overflow-menu").assertIsDisplayed()
            node("page:上下文压缩").assertDoesNotExist()
            node("context-management").assertDoesNotExist()
            assertEquals(before, fixture.database.exportBackup())
            assertEquals(0, fixture.opens.get())
            assertDraft("menu draft stays unsent")
        } finally {
            val editor = preferences.edit().clear()
            previous.forEach { (key, value) ->
                when (value) {
                    is String -> editor.putString(key, value)
                    is Boolean -> editor.putBoolean(key, value)
                    is Int -> editor.putInt(key, value)
                    is Long -> editor.putLong(key, value)
                    is Float -> editor.putFloat(key, value)
                    is Set<*> -> editor.putStringSet(key, value.filterIsInstance<String>().toSet())
                    else -> error("unsupported preference type")
                }
            }
            check(editor.commit())
        }
    }

    fun testScreenSwitchCyclesWithoutChangingQuestionCardsOrSendingDraft() {
        selectDraft()
        val questions = fixture.controller.interactiveMode.enabled
        val other = fixture.database.create("default")
        val control = fixture.controller.screenControl
        menu(ChatMenuAction.SCREEN_CONTROL)
        node("chat-menu:SCREEN_CONTROL").assertTextContains("当前会话关闭")
        assertTrue(control.enabled(other.id.value))
        activity = recreateActivity(activity)
        ui.onNodeWithContentDescription("更多").performClick()
        node("chat-menu:SCREEN_CONTROL").scrollToVisible().assertTextContains("当前会话关闭").performClick()
        node("chat-menu:SCREEN_CONTROL").assertTextContains("所有会话关闭")
        assertFalse(control.enabled(other.id.value))
        node("chat-menu:SCREEN_CONTROL").performClick()
        node("chat-menu:SCREEN_CONTROL").assertTextContains("开启").assertIsOn()
        node("chat-overflow-menu").assertIsDisplayed()
        assertTrue(control.enabled(other.id.value))
        assertEquals(questions, fixture.controller.interactiveMode.enabled)
        assertDraft("menu draft stays unsent")
        assertEquals(0, fixture.opens.get())
    }

    fun testInteractiveMenuTogglesExistingStoreAndPreservesDraft() {
        selectDraft()
        val store = fixture.controller.interactiveMode
        val previous = store.enabled
        try {
            mainThread { store.setEnabled(true) }
            menu(ChatMenuAction.INTERACTIVE_MODE)
            node("chat-menu:INTERACTIVE_MODE").assertTextContains("当前会话关闭").performClick()
            node("chat-menu:INTERACTIVE_MODE").assertTextContains("所有会话关闭").performClick()
            node("chat-menu:INTERACTIVE_MODE").assertTextContains("开启").assertIsOn()
            node("chat-menu:SCREEN_CONTROL").assertIsOn()
            assertTrue(store.enabled)
            node("chat-overflow-menu").assertIsDisplayed()
            node("chat-menu:INTERACTIVE_MODE").assertExists()
            assertDraft("menu draft stays unsent")
            assertEquals(0, fixture.opens.get())
        } finally { mainThread { store.setEnabled(previous) } }
    }

    private fun configureConversationVoice() {
        kotlinx.coroutines.runBlocking {
            fixture.controller.voiceRuntime.save(VoiceConfiguration(dictation = "DOUBAO", asrKey = "fixture-asr"), VoiceProfile.CONVERSATION)
        }
    }

    fun testVoiceMenuPersistsSelectionWithoutStartingCallOrSending() {
        configureConversationVoice()
        selectDraft()
        val before = fixture.database.exportBackup()
        withoutCallOverlayPermission { requests ->
            pickVoiceEntryMode(ChatMenuAction.VOICE_DOUBAO)
            pickVoiceEntryMode(ChatMenuAction.VOICE_CHAT, expectChange = true)
            assertTrue("Mode selection must not even request overlay permission", requests.isEmpty())
            assertNull(fixture.controller.textSendState())
            assertEquals(before, fixture.database.exportBackup())
            assertDraft("menu draft stays unsent")
            assertEquals(0, fixture.opens.get())
        }
    }

    fun testShortTapCannotUseOldVoiceCallbackAfterEditorReplacement() {
        configureConversationVoice()
        selectDraft()
        val original = fixture.database.conversations().single()
        val replacement = fixture.database.create("default")
        fixture.database.draft(replacement.id, "other editor")
        val before = fixture.database.exportBackup()
        withoutCallOverlayPermission { requests ->
            pickVoiceEntryMode(ChatMenuAction.VOICE_CHAT)
            val stale = retainedControls(activity).onVoice
            mainThread { activity.select(replacement) }
            assertDraft("other editor")
            mainThread { stale() }
            assertTrue("A callback must not enter another conversation", requests.isEmpty())
            mainThread { activity.select(original) }
            assertDraft("menu draft stays unsent")
            mainThread { stale() }
            assertTrue("Reselecting the conversation must not revive an old editor", requests.isEmpty())
            ui.onNodeWithContentDescription("语音输入").assertIsEnabled().performTouchInput { click() }
            assertEquals("A fresh short tap reaches the overlay permission check", 1, requests.size)
            assertEquals("package:${instrumentation.targetContext.packageName}", requests.single().dataString)
            assertNull(fixture.controller.textSendState())
            assertEquals(before, fixture.database.exportBackup())
            assertEquals(0, fixture.opens.get())
        }
    }

    fun testWorkspaceMenuOpensExistingReadOnlyPageWithoutPickerOrModelAndReturnsDirectlyToChat() {
        selectDraft()
        val before = fixture.database.exportBackup()
        val settings = fixture.settings.load()
        val grants = PlatformSafGrants(instrumentation.targetContext).grants()
        val launches = AtomicInteger()
        val monitor = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
                if (intent.action !in setOf(Intent.ACTION_OPEN_DOCUMENT_TREE, Intent.ACTION_OPEN_DOCUMENT)) return null
                launches.incrementAndGet()
                return Instrumentation.ActivityResult(android.app.Activity.RESULT_CANCELED, null)
            }
        }
        instrumentation.addMonitor(monitor)
        try {
            menu(ChatMenuAction.OPEN_WORKSPACE)
            awaitUniqueTag("page:工作区")
            node("linux-files:workspace").assertIsSelected()
            node("linux-files:rootfs").assertIsDisplayed()
            node("linux-files:shared").assertIsDisplayed()
            node("linux-bottom-navigation").assertDoesNotExist()
            node("linux-tab:basic").assertDoesNotExist()
            node("linux-tab:files").assertDoesNotExist()
            ui.onNodeWithText("私有工作区").assertDoesNotExist()
            ui.waitUntil(5_000) {
                ui.onAllNodesWithTag("workspace-private-import").fetchSemanticsNodes().singleOrNull()?.let {
                    it.config.contains(androidx.compose.ui.semantics.SemanticsActions.OnClick) &&
                        !it.config.contains(SemanticsProperties.Disabled)
                } == true
            }
            node("workspace-private-import").assertIsDisplayed().assertIsEnabled()
            node("workspace-pick-file").assertDoesNotExist()
            node("workspace-pick-directory").assertDoesNotExist()
            val application = ((instrumentation.targetContext.applicationContext as ChatApplication).terminalProvider.state.value
                as app.daiyu.android.terminal.TerminalApplicationState.Ready).application
            assertFalse(application.terminalOwner.host.state.value.ownsResources)
            assertTrue(application.terminalSessions.state.value.sessions.isEmpty())
            assertEquals(0, launches.get())
            assertEquals(grants, PlatformSafGrants(instrumentation.targetContext).grants())
            assertEquals(before, fixture.database.exportBackup())
            assertEquals(settings, fixture.settings.load())
            assertNull(fixture.controller.active)
            assertEquals(0, fixture.opens.get())
            backToChat(activity)
            assertDraft("menu draft stays unsent")
            openSettings()
            node("page:设置").assertExists()
            node("page:工作区").assertDoesNotExist()
            backToChat(activity)
            assertEquals(0, launches.get())
        } finally { instrumentation.removeMonitor(monitor) }
    }

    fun testWorkspaceTerminalRoundTripAndRecreationReturnToFilesOnlyWithFreshOwner() {
        selectDraft()
        val before = fixture.database.exportBackup()
        val settings = fixture.settings.load()
        menu(ChatMenuAction.OPEN_WORKSPACE)
        awaitUniqueTag("page:工作区")
        lateinit var previousOwner: app.daiyu.android.terminal.LinuxSettingsPageOwner
        mainThread {
            previousOwner = invokeHost(activity, "getLinuxSettingsPageOwner") as app.daiyu.android.terminal.LinuxSettingsPageOwner
        }
        val terminalOwner = (instrumentation.targetContext.applicationContext as ChatApplication).terminalOwner
        assertFalse(terminalOwner.host.state.value.ownsResources)
        val application = ((instrumentation.targetContext.applicationContext as ChatApplication).terminalProvider.state.value
            as app.daiyu.android.terminal.TerminalApplicationState.Ready).application
        assertTrue(application.terminalSessions.state.value.sessions.isEmpty())
        node("linux-open-terminal").assertIsDisplayed().performClick()
        awaitUniqueTag("terminal-screen")
        assertTrue(previousOwner.state.value.revoked)
        assertFalse(terminalOwner.host.state.value.ownsResources)
        activity = recreateActivity(activity)
        awaitUniqueTag("terminal-screen")
        mainThread { activity.onBackPressedDispatcher.onBackPressed() }
        awaitUniqueTag("page:工作区")
        lateinit var currentOwner: app.daiyu.android.terminal.LinuxSettingsPageOwner
        mainThread {
            currentOwner = invokeHost(activity, "getLinuxSettingsPageOwner") as app.daiyu.android.terminal.LinuxSettingsPageOwner
        }
        assertNotSame(previousOwner, currentOwner)
        assertFalse(currentOwner.state.value.revoked)
        node("linux-files:workspace").assertIsSelected()
        node("linux-bottom-navigation").assertDoesNotExist()
        node("linux-tab:basic").assertDoesNotExist()
        node("linux-tab:files").assertDoesNotExist()
        assertFalse(terminalOwner.host.state.value.ownsResources)
        backToChat(activity)
        assertDraft("menu draft stays unsent")
        assertEquals(before, fixture.database.exportBackup())
        assertEquals(settings, fixture.settings.load())
        assertEquals(0, fixture.opens.get())
        assertNull(fixture.controller.active)
    }

    fun testWorkspaceMenuRetainedCallbackCannotNavigateWhilePausedOnAnotherPageOrAfterEditorReplacement() {
        selectDraft()
        val menu = retainedControls(activity).onMenuAction
        val before = fixture.database.exportBackup()
        val settings = fixture.settings.load()
        realPauseResume(activity, atPause = { menu(ChatMenuAction.OPEN_WORKSPACE) })
        awaitUniqueTag("chat-draft")
        node("page:工作区").assertDoesNotExist()
        openSettings()
        mainThread { menu(ChatMenuAction.OPEN_WORKSPACE) }
        node("page:设置").assertExists()
        node("page:工作区").assertDoesNotExist()
        backToChat(activity)
        assertEquals(before, fixture.database.exportBackup())
        val conversation = fixture.database.conversations().single()
        mainThread { activity.select(conversation) }
        val reentered = fixture.database.exportBackup()
        mainThread { menu(ChatMenuAction.OPEN_WORKSPACE) }
        node("chat-draft").assertExists()
        node("page:工作区").assertDoesNotExist()
        assertDraft("menu draft stays unsent")
        assertEquals(reentered, fixture.database.exportBackup())
        assertEquals(settings, fixture.settings.load())
        assertEquals(0, fixture.opens.get())
        assertNull(fixture.controller.active)
    }

    fun testAttachmentMenuContainsExpectedEntriesAndBackPreservesDraftConfigurationAndGrants() {
        selectDraft()
        val before = fixture.database.exportBackup()
        val settings = fixture.settings.load()
        val grants = PlatformSafGrants(instrumentation.targetContext).grants()
        ui.onNodeWithContentDescription("附件").performClick()
        for (action in listOf(ChatMenuAction.ATTACH_IMAGE, ChatMenuAction.ATTACH_VIDEO,
            ChatMenuAction.ATTACH_FILE, ChatMenuAction.ATTACH_FOLDER)) {
            node("chat-attachment:${action.name}").assertIsDisplayed()
        }
        val expectedEntries = setOf("ATTACH_IMAGE", "ATTACH_VIDEO", "ATTACH_FILE", "ATTACH_FOLDER")
        val entries = ui.onAllNodes(SemanticsMatcher("attachment entry") {
            it.config.contains(SemanticsProperties.TestTag) &&
                it.config[SemanticsProperties.TestTag].startsWith("chat-attachment:")
        }).fetchSemanticsNodes()
        assertEquals(expectedEntries.map { "chat-attachment:$it" }.toSet(),
            entries.map { it.config[SemanticsProperties.TestTag] }.toSet())
        assertEquals(expectedEntries.size, entries.size)
        expectedEntries.forEach { node("chat-attachment:$it").scrollToVisible().assertIsDisplayed().assertHasClickAction() }
        node("image-host-authorize").assertDoesNotExist()
        node("chat-attachment-path-toggle").assertDoesNotExist()
        ui.onNodeWithText("声明图片能力").assertDoesNotExist()
        ui.onNodeWithText("输入文件路径").assertDoesNotExist()
        node("prompt-input").assertDoesNotExist()
        instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
        ui.waitForIdle()
        node("chat-attachment:ATTACH_IMAGE").assertDoesNotExist()
        assertDraft("menu draft stays unsent")
        assertEquals(before, fixture.database.exportBackup())
        assertEquals(settings, fixture.settings.load())
        assertEquals(grants, PlatformSafGrants(instrumentation.targetContext).grants())
        assertEquals(0, fixture.opens.get())
        assertNull(fixture.controller.active)
    }

    fun testSettingsVoiceRowEntersExistingConfiguration() {
        selectDraft()
        openSettings()
        node("settings-search").assertDoesNotExist()
        reveal("settings-row:语音", "设置").performClick()
        node("voice-settings").assertExists()
        node("voice-universal-control").assertDoesNotExist()
        assertEquals(0, fixture.opens.get())
        backToPage(activity, "page:设置")
        backToChat(activity)
        assertDraft("menu draft stays unsent")
    }
}
