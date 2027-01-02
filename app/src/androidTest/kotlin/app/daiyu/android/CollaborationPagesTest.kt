package app.daiyu.android

import android.graphics.Bitmap
import android.view.KeyEvent
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import app.daiyu.android.data.model.AppearanceSettings
import app.daiyu.android.data.model.AppearanceThemeMode
import app.daiyu.android.delegation.*
import app.daiyu.android.domain.delegation.*
import androidx.core.view.WindowCompat
import app.daiyu.android.ui.screens.chat.conversation.CollaborationChat
import app.daiyu.android.ui.screens.chat.conversation.CollaborationRoomWindow
import app.daiyu.android.ui.screens.chat.conversation.peerExchanges
import app.daiyu.android.ui.SubAgentSettingsScreen
import app.daiyu.android.ui.app.AgentAppTheme
import app.daiyu.android.ui.components.ConversationCollaborationDialog
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.File
import java.util.UUID

/** Exercise actual windows, including the title action omitted from the isolated editor fixtures.
 * Keep full frames so the handle, inset, overlay, keyboard and adjacent controls can be reviewed. */
class CollaborationPagesTest : WiredActivityTestCase() {
    override val requiresWindowDraw = true
    private val prefs = "collaboration-pages-${UUID.randomUUID()}"
    private val owner = SubAgentConfigKey.Conversation("room-visual")
    private val repository by lazy {
        ConversationSubAgentPreferences(instrumentation.targetContext.getSharedPreferences(prefs, 0))
    }
    private val provider = SubAgentProvider("p", "云端模型", listOf(
        SubAgentModel("gpt", "gpt-6.1-sol", supportsGptSpeed = true,
            reasoningEfforts = listOf(ReasoningEffort.OFF, ReasoningEffort.LOW, ReasoningEffort.HIGH)),
        SubAgentModel("other", "gemini-3"),
        SubAgentModel("image", "image-fixture", supportsImageGeneration = true),
        SubAgentModel("video", "video-fixture", supportsVideoGeneration = true),
    ))
    private val source = object : SubAgentModelSource {
        override val providers = MutableStateFlow(listOf(provider))
    }
    private val peer = SubAgentProfile("peer", "云舟", "peer", provider.id, "gpt", parallelLimit = 2)
    private val worker = SubAgentProfile("worker", "知夏", providerId = provider.id, modelId = "gpt",
        tier = SubAgentTaskTier.entries.first())
    private val dark get() = name.endsWith("Dark")
    private val theme get() = if (dark) AppearanceThemeMode.DARK else AppearanceThemeMode.LIGHT

    // Replacing MainActivity's content also removes its normal theme-to-system-bars binding.
    private fun setPageContent(content: @androidx.compose.runtime.Composable () -> Unit) {
        mainThread {
            activity.setContent {
                AgentAppTheme(AppearanceSettings(themeMode = theme), applyInterfaceScale = false) {
                    androidx.compose.runtime.SideEffect {
                        val window = activity.window
                        val bars = WindowCompat.getInsetsController(window, window.decorView)
                        bars.isAppearanceLightStatusBars = !dark
                        bars.isAppearanceLightNavigationBars = !dark
                    }
                    content()
                }
            }
        }
    }

    override fun cleanupFixture() {
        try { super.cleanupFixture() } finally { instrumentation.targetContext.deleteSharedPreferences(prefs) }
    }

    private fun prepare() {
        val team = repository.addPreset("星河", CollaborationKind.PEER)
        val group = repository.addPreset("开发组", CollaborationKind.DELEGATE)
        repository.update(SubAgentConfigKey.Preset(team.id)) { it.copy(profiles = listOf(peer)) }
        repository.update(SubAgentConfigKey.Preset(group.id)) { it.copy(profiles = listOf(worker)) }
        repository.createConversation(owner)
    }

    private fun shot(page: String, anchor: SemanticsNodeInteraction, hideKeyboard: Boolean = false) {
        awaitNodeWindowFocus(anchor)
        if (hideKeyboard) {
            dismissIme()
            awaitDialogImeFrame(anchor, visible = false)
        }
        awaitVisualIdle()
        awaitNodeTouchReady(anchor)
        val automation = instrumentation.uiAutomation
        automation.waitForIdle(100, 5_000)
        val image = checkNotNull(automation.takeScreenshot())
        try {
            val dir = File(checkNotNull(activity.getExternalFilesDir(null)), "visual-diagnostics/subagent")
            check(dir.isDirectory || dir.mkdirs())
            File(dir, "page-$page-${theme.name.lowercase()}.png").outputStream().use {
                check(image.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally { image.recycle() }
    }

    private fun backFrom(tag: String) {
        awaitNodeWindowFocus(node(tag))
        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        gone(tag)
    }
    private fun gone(tag: String) {
        ui.waitUntil(5_000) { ui.onAllNodesWithTag(tag).fetchSemanticsNodes(atLeastOneRootRequired = false).isEmpty() }
    }
    private fun tap(tag: String) = node(tag).assertIsEnabled().performClick()
    private fun action(text: String) = ui.onNode(hasText(text) and hasClickAction())
    private fun described(label: String) = ui.onNodeWithContentDescription(label)
    private fun waitForEntry(label: String) {
        ui.waitUntil(8_000) { ui.onAllNodes(hasContentDescription(label) and isEnabled()).fetchSemanticsNodes().size == 1 }
    }
    private fun checkModes(active: CollaborationKind) {
        val left = node("collaboration-mode:DELEGATE")
        val right = node("collaboration-mode:PEER")
        for (mode in CollaborationKind.entries) {
            val target = node("collaboration-mode:${mode.name}")
            target.assertTextEquals(mode.title).assertIsDisplayed().assertHeightIsAtLeast(48.dp).assertIsEnabled()
            if (mode == active) target.assertIsSelected() else target.assertIsNotSelected()
        }
        val l = left.fetchSemanticsNode().boundsInRoot
        val r = right.fetchSemanticsNode().boundsInRoot
        assertEquals(l.width, r.width, 1f)
        assertTrue(l.right <= r.left && l.top == r.top && l.bottom == r.bottom)
    }
    private fun checkPanel(mode: CollaborationKind, enabled: Boolean, room: Boolean = false) {
        checkModes(mode)
        val handle = node("conversation-agent-handle").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val title = node("collaboration-title").assertTextEquals("本会话协作").fetchSemanticsNode().boundsInRoot
        val tabs = node("collaboration-modes").fetchSemanticsNode().boundsInRoot
        assertTrue("Handle, title and tabs must not overlap", handle.bottom < title.top && title.bottom < tabs.top)
        assertEquals(tabs.center.x, title.center.x, 1f)
        if (room) {
            val open = node("open-peer-chat").assertIsEnabled().assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            assertTrue("Room shortcut must not cover title", open.left >= title.right && open.bottom <= tabs.top)
        } else node("open-peer-chat").assertDoesNotExist()
        val auto = node("subagent-collaboration-auto").assertIsEnabled()
        if (enabled) auto.assertIsOn() else auto.assertIsOff()
        val track = ui.onNodeWithTag("collaboration-switch-track", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val thumb = ui.onNodeWithTag("collaboration-switch-thumb", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        assertEquals(track.center.y, thumb.center.y, 1f)
        assertTrue(thumb.left > track.left && thumb.right < track.right)
        assertEquals(enabled, thumb.center.x > track.center.x)
        val switchGroup = node("collaboration-switch-group").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val done = node("subagent-collaboration-done").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue(switchGroup.right < done.left && switchGroup.top == done.top && switchGroup.bottom == done.bottom)
        assertEquals(switchGroup.width, done.width, 1f)
    }

    private fun openPanel(profile: SubAgentProfile, open: () -> Unit = {}): SemanticsNodeInteraction {
        prepare()
        repository.update(owner) { it.copy(mode = if (profile.isPeer) CollaborationKind.PEER else CollaborationKind.DELEGATE,
            profiles = listOf(profile), enabled = true) }
        var visible by mutableStateOf(true)
        setPageContent {
            Box(Modifier.fillMaxSize().background(if (dark) Color.Black else Color.White)) {
                ConversationCollaborationDialog(visible, owner.value, { visible = false },
                    repositoryFactory = { repository }, modelSource = source, onOpenRoom = open)
            }
        }
        val panel = node("subagent-collaboration-card")
        awaitDialogTouchReady(panel)
        awaitUniqueTag("collaboration-modes")
        dismissIme()
        awaitDialogImeFrame(panel, visible = false)
        return panel
    }

    fun testPanelLight() = panelFlow()
    fun testPanelDark() = panelFlow()
    private fun panelFlow() {
        val panel = openPanel(worker)
        val before = repository.snapshot(owner)
        checkPanel(CollaborationKind.DELEGATE, true)
        shot("delegate", panel)
        tap("subagent-collaboration-auto")
        checkPanel(CollaborationKind.DELEGATE, false)
        shot("delegate-off", panel)
        tap("subagent-collaboration-auto")
        tap("collaboration-switch-group")
        val picker = node("subagent-collaboration-chooser")
        awaitDialogTouchReady(picker)
        waitForEntry("应用协作组开发组")
        described("应用协作组开发组").assertIsDisplayed()
        described("应用协作组星河").assertDoesNotExist()
        shot("delegate-groups", picker)
        action("取消").performClick()
        gone("subagent-collaboration-chooser")
        awaitNodeWindowFocus(panel)
        tap("collaboration-mode:PEER")
        checkPanel(CollaborationKind.PEER, false)
        shot("peer-empty", panel)
        tap("subagent-collaboration-auto")
        tap("collaboration-switch-group")
        awaitDialogTouchReady(picker)
        waitForEntry("应用协作组星河")
        described("应用协作组开发组").assertDoesNotExist()
        described("应用协作组星河").assertIsDisplayed().performClick()
        gone("subagent-collaboration-chooser")
        awaitNodeWindowFocus(panel)
        checkPanel(CollaborationKind.PEER, true)
        tap("collaboration-switch-group")
        awaitDialogTouchReady(picker)
        waitForEntry("应用协作组星河")
        described("应用协作组星河").assertIsSelected().assertTextContains("当前使用")
        shot("peer-groups", picker)
        action("取消").performClick()
        gone("subagent-collaboration-chooser")
        awaitNodeWindowFocus(panel)
        tap("subagent-collaboration-add")
        val form = node("subagent-config-window")
        awaitDialogTouchReady(form)
        shot("peer-add", form, true)
        described("草稿职责").assertDoesNotExist()
        described("草稿任务分工").assertDoesNotExist()
        assertEquals(before, repository.snapshot(owner))
    }

    fun testPeerEditorLight() = peerEditor()
    fun testPeerEditorDark() = peerEditor()
    private fun peerEditor() {
        var visits = 0
        val panel = openPanel(peer) { visits++ }
        checkPanel(CollaborationKind.PEER, true, room = true)
        shot("peer", panel)
        tap("open-peer-chat")
        ui.runOnIdle { assertEquals(1, visits) }
        described("配置云舟").performClick()
        val form = node("subagent-config-window")
        awaitDialogTouchReady(form)
        shot("peer-edit", form, true)
        described("草稿职责").assertDoesNotExist()
        described("草稿任务分工").assertDoesNotExist()
        described("草稿GPT速度").scrollToVisible().performClick()
        described("草稿GPT速度").assertTextContains("快速")
        shot("speed", form)
        described("草稿模型").scrollToVisible().performClick()
        val models = node("chat-model-picker")
        awaitDialogEnter(models)
        node("chat-model-option:image").assertDoesNotExist()
        node("chat-model-option:video").assertDoesNotExist()
        node("chat-model-option:gpt").assertIsSelected()
        shot("models", models, true)
        backFrom("chat-selection-sheet")
        awaitDialogTouchReady(form)
        described("草稿思考深度").scrollToVisible().performClick()
        val effort = node("subagent-thinking-title")
        awaitDialogEnter(effort)
        shot("thinking", effort, true)
        backFrom("subagent-thinking-title")
        awaitDialogTouchReady(form)
        backFrom("subagent-config-window")
        awaitNodeWindowFocus(panel)
        described("云舟模型").performClick()
        awaitDialogEnter(models)
        node("chat-model-option:image").assertDoesNotExist()
        node("chat-model-option:video").assertDoesNotExist()
        node("chat-model-option:other").scrollToVisible().performClick()
        node("chat-model-option:other").assertIsSelected()
        shot("switch-model", models, true)
        backFrom("chat-selection-sheet")
        awaitNodeWindowFocus(panel)
        described("云舟模型").assertTextContains("gemini-3", substring = true)
        node("open-peer-chat").assertDoesNotExist()
        assertEquals("gpt", repository.snapshot(owner).profiles.single().modelId)
        tap("subagent-collaboration-done")
        gone("subagent-collaboration-card")
        val saved = repository.snapshot(owner).profiles.single()
        assertEquals(peer.id, saved.id)
        assertEquals("other", saved.modelId)
    }

    fun testDelegateEditorLight() = delegateEditor()
    fun testDelegateEditorDark() = delegateEditor()
    private fun delegateEditor() {
        openPanel(worker)
        val before = repository.snapshot(owner)
        assertEquals(worker.id, before.profiles.single().id)
        described("配置知夏").performClick()
        val form = node("subagent-config-window")
        awaitDialogTouchReady(form)
        shot("worker-edit", form, true)
        for ((label, page) in listOf("任务分工" to "tier", "职责" to "role")) {
            described("草稿$label").scrollToVisible().performClick()
            val options = node("chat-selection-sheet")
            awaitDialogEnter(options)
            shot(page, options, true)
            if (page == "role") {
                // The underlying form also displays this label after the selection changes.
                ui.onNode(hasText("图片生成") and hasClickAction() and hasAnyAncestor(hasTestTag("chat-selection-sheet")))
                    .assertIsNotSelected().performClick().assertIsSelected()
            }
            backFrom("chat-selection-sheet")
            awaitDialogTouchReady(form)
        }
        described("草稿模型").scrollToVisible().performClick()
        val picker = node("chat-model-picker")
        awaitDialogEnter(picker)
        node("chat-model-option:gpt").assertDoesNotExist()
        node("chat-model-option:video").assertDoesNotExist()
        node("chat-model-option:image").assertIsEnabled().performClick().assertIsSelected()
        shot("delegate-image", picker, true)
        backFrom("chat-selection-sheet")
        awaitDialogTouchReady(form)
        described("草稿分辨率").scrollToVisible().performClick()
        val choices = node("chat-selection-sheet")
        awaitDialogEnter(choices)
        shot("resolution", choices, true)
        assertEquals(before, repository.snapshot(owner))
    }

    private fun directory() {
        prepare()
        setPageContent {
            SubAgentSettingsScreen(onBack = {}, repositoryFactory = { repository }, modelSource = source)
        }
        waitForEntry("编辑子代理组开发组")
        checkModes(CollaborationKind.DELEGATE)
    }
    private fun capturePrompt(page: String) {
        awaitUniqueTag("prompt-input")
        val name = node("prompt-input")
        awaitDialogEnter(name)
        shot(page, name, true)
        tap("dialog-cancel")
        gone("prompt-input")
    }
    private fun captureDelete(page: String) {
        awaitUniqueTag("dialog-cancel")
        val cancel = node("dialog-cancel")
        shot(page, cancel)
        cancel.performClick()
        gone("dialog-cancel")
    }
    fun testGroupsLight() = groups()
    fun testGroupsDark() = groups()
    private fun groups() {
        directory()
        val before = repository.presets()
        val entry = described("编辑子代理组开发组")
        shot("directory-delegate", entry, true)
        entry.performClick()
        val add = action("添加子代理")
        waitForEntry("知夏模型")
        shot("workers", add)
        described("返回").performClick()
        awaitNodeTouchReady(entry)
        tap("collaboration-mode:PEER")
        checkModes(CollaborationKind.PEER)
        val group = described("编辑协作组星河")
        shot("directory-peer", group)
        action("添加协作组").performClick()
        capturePrompt("group-add")
        val more = described("星河组更多操作")
        awaitNodeTouchReady(more)
        more.performClick()
        shot("group-menu", action("重命名组"))
        action("重命名组").performClick()
        capturePrompt("group-rename")
        awaitNodeTouchReady(more)
        more.performClick()
        action("删除组").performClick()
        captureDelete("group-delete")
        assertEquals(before, repository.presets())
    }
    fun testMembersLight() = members()
    fun testMembersDark() = members()
    private fun members() {
        directory()
        val before = repository.presets()
        tap("collaboration-mode:PEER")
        described("编辑协作组星河").performClick()
        val more = described("云舟更多操作")
        waitForEntry("云舟更多操作")
        shot("members", more, true)
        described("选择云舟职责").assertDoesNotExist()
        described("设置云舟任务分工").assertDoesNotExist()
        described("云舟模型").scrollToVisible().performClick()
        val options = node("chat-model-picker")
        awaitDialogTouchReady(options)
        node("chat-model-option:gpt").assertIsSelected()
        node("chat-model-option:image").assertDoesNotExist()
        node("chat-model-option:video").assertDoesNotExist()
        shot("settings-models", options, true)
        backFrom("chat-selection-sheet")
        awaitNodeWindowFocus(more)
        described("调整云舟思考深度").scrollToVisible().performClick()
        val thinking = node("subagent-thinking-title")
        awaitDialogTouchReady(thinking)
        shot("settings-thinking", thinking, true)
        backFrom("subagent-thinking-title")
        awaitNodeWindowFocus(more)
        action("添加成员").performClick()
        val form = node("subagent-config-window")
        awaitDialogTouchReady(form)
        shot("member-add", form, true)
        action("取消").performClick()
        gone("subagent-config-window")
        more.scrollToVisible()
        awaitNodeTouchReady(more)
        more.performClick()
        shot("member-menu", action("重命名"))
        action("重命名").performClick()
        capturePrompt("member-rename")
        awaitNodeTouchReady(more)
        more.performClick()
        action("删除").performClick()
        captureDelete("member-delete")
        awaitNodeTouchReady(more)
        described("设置云舟并行上限").scrollToVisible().performClick()
        shot("limit", action("取消"), true)
        assertEquals(before, repository.presets())
    }

    fun testRoomLight() = room()
    fun testRoomDark() = room()
    private fun room() {
        val other = peer.copy(id = "other-peer", name = "星桥", modelId = "other")
        val config = ConversationSubAgentConfig(listOf(peer, other), enabled = true,
            mode = CollaborationKind.PEER, appliedPresetName = "星河")
        val task = ChildTaskRecord(ChildRunOwner(owner.value, "run", "group", 1L, "task", "answer"),
            "message", "owner", 0, peer.id, "同一个会话怎么展示？", status = ChildTaskStatus.COMPLETED,
            text = "按会话合并，显示匹配数和预览。", display = ChildTaskDisplay(peer.name, "gpt-6.1-sol", "gpt-6.1-sol"),
            originalRole = ChildModelRole.PEER)
        val rows = peerExchanges(owner.value, listOf(task), emptyList()) { "" }
        val sent = mutableListOf<ChildTaskCommand>()
        setPageContent {
            CollaborationRoomWindow({}) {
                CollaborationChat(config, rows, listOf(provider), false, {}, {}, {}, true) {
                    sent += it
                    ChildTaskCommandReceipt.Unconfirmed("fixture")
                }
            }
        }
        awaitUniqueTag("peer-chat")
        val chat = node("peer-chat")
        shot("room-messages", chat, true)
        ui.onNodeWithText("星桥").performClick()
        ui.onNodeWithText("这位成员还没有消息").assertIsDisplayed()
        node("peer-exchange:task").assertDoesNotExist()
        shot("room-filter", chat)
        ui.onNodeWithText("全部").performClick()
        ui.onNodeWithText("只看结论").performClick()
        ui.onNodeWithText("发给 云舟").assertDoesNotExist()
        node("peer-exchange:task").assertIsDisplayed()
        shot("room-conclusions", chat)
        ui.onNodeWithText("任务").performClick()
        ui.onNodeWithText("已完成").assertIsDisplayed()
        shot("room-tasks", chat)
        ui.onNodeWithText("成员").performClick()
        shot("room-members", chat)
        ui.onNodeWithText("追加消息").performClick()
        node("peer-recipient").assertTextEquals("@云舟")
        node("chat-attach").assertIsNotEnabled()
        shot("room-reply", chat)
        val message = "请举一个合并后的例子。"
        node("chat-draft").performTextInput(message)
        node("chat-send").assertIsEnabled().performClick()
        ui.waitUntil(5_000) { ui.onAllNodesWithText("发送结果未确认", substring = true).fetchSemanticsNodes().size == 1 }
        shot("room-unconfirmed", chat, true)
        ui.runOnIdle {
            val command = sent.single()
            assertEquals(ChildTaskCommandKind.APPEND, command.kind)
            assertEquals(task, command.source)
            assertEquals(peer.id, command.profileId)
            assertEquals(message, command.instruction)
        }
    }
}
