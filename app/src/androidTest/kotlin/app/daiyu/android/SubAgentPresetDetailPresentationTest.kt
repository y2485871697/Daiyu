package app.daiyu.android

import androidx.activity.compose.setContent
import androidx.compose.ui.test.*
import androidx.compose.ui.graphics.asAndroidBitmap
import app.daiyu.android.data.model.AppearanceSettings
import app.daiyu.android.data.model.AppearanceThemeMode
import app.daiyu.android.delegation.*
import app.daiyu.android.model.GptSpeedMode
import app.daiyu.android.ui.SubAgentSettingsScreen
import app.daiyu.android.ui.app.AgentAppTheme
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.UUID

class SubAgentPresetDetailPresentationTest : WiredActivityTestCase() {
    private val preferenceNames = mutableListOf<String>()
    private val model = SubAgentModel("presentation-model", "gpt-presentation", supportsGptSpeed = true)
    private val provider = SubAgentProvider("presentation-provider", "Presentation provider", listOf(model))
    private val source = object : SubAgentModelSource {
        override val providers = MutableStateFlow(listOf(provider))
    }

    override fun cleanupFixture() {
        try { super.cleanupFixture() }
        finally {
            preferenceNames.forEach { instrumentation.targetContext.deleteSharedPreferences(it) }
            preferenceNames.clear()
        }
    }

    private fun newRepository(): ConversationSubAgentPreferences {
        val name = "preset-presentation-${UUID.randomUUID()}"
        preferenceNames += name
        return ConversationSubAgentPreferences(instrumentation.targetContext.getSharedPreferences(name, 0))
    }

    private fun showDirectory(repository: ConversationSubAgentPreferences, dark: Boolean = false) {
        mainThread { activity.setContent {
            AgentAppTheme(AppearanceSettings(themeMode = if (dark) AppearanceThemeMode.DARK else AppearanceThemeMode.LIGHT),
                applyInterfaceScale = false) {
                SubAgentSettingsScreen(onBack = {}, repositoryFactory = { repository }, modelSource = source)
            }
        } }
        ui.waitUntil(5_000) {
            ui.onAllNodes(hasText("添加子代理组") and isEnabled()).fetchSemanticsNodes().size == 1
        }
    }

    private fun openGroup(empty: Boolean, dark: Boolean): Pair<ConversationSubAgentPreferences, SubAgentConfigKey.Preset> {
        val repository = newRepository()
        val group = repository.addPreset("Presentation group")
        val owner = SubAgentConfigKey.Preset(group.id)
        if (!empty) repository.update(owner) { it.copy(profiles = listOf(
            SubAgentProfile("presentation-worker", "Presentation worker", providerId = provider.id,
                modelId = model.id, tier = SubAgentTaskTier.entries.first()),
        )) }
        showDirectory(repository, dark)
        ui.waitUntil(5_000) {
            ui.onAllNodesWithContentDescription("编辑子代理组${group.name}").fetchSemanticsNodes().size == 1
        }
        val entry = ui.onNodeWithContentDescription("编辑子代理组${group.name}")
        awaitNodeTouchReady(entry)
        entry.performClick()
        ui.waitUntil(5_000) {
            ui.onAllNodes(hasText("添加子代理") and hasClickAction()).fetchSemanticsNodes().size == 1
        }
        return repository to owner
    }

    private fun assertPresentationAndCancelAdd(empty: Boolean, dark: Boolean) {
        val (repository, owner) = openGroup(empty, dark)
        val before = repository.snapshot(owner)
        val add = ui.onNode(hasText("添加子代理") and hasClickAction())
        awaitNodeTouchReady(add)
        add.assertIsEnabled()
        ui.onNodeWithText("Presentation group").assertIsDisplayed()
        ui.onNodeWithText("配置属于此预设组；会话应用时复制，后续修改互不影响。").assertDoesNotExist()
        ui.onNodeWithText("正在读取子代理组配置…").assertDoesNotExist()
        if (empty) {
            ui.onNodeWithContentDescription("Presentation worker更多操作").assertDoesNotExist()
        } else {
            val more = ui.onNodeWithContentDescription("Presentation worker更多操作")
            awaitNodeTouchReady(more)
            more.assertIsDisplayed().assertHasClickAction().assertIsEnabled()
            ui.onNodeWithContentDescription("Presentation worker模型").assertIsDisplayed().assertHasClickAction()
            ui.onNodeWithContentDescription("选择Presentation worker职责").assertHasClickAction()
            ui.onNodeWithContentDescription("设置Presentation worker任务分工").assertHasClickAction()
        }
        assertEquals(before, repository.snapshot(owner))
        add.performClick()
        val actions = node("subagent-config-actions")
        awaitNodeWindowFocus(actions)
        actions.assertIsDisplayed()
        ui.onNodeWithContentDescription("草稿职责").assertHasClickAction()
        ui.onNodeWithContentDescription("草稿任务分工").assertHasClickAction()
        val cancel = ui.onNode(hasText("取消") and hasClickAction() and hasAnyAncestor(hasTestTag("subagent-config-actions")))
        awaitNodeTouchReady(cancel)
        cancel.performClick()
        ui.waitUntil(5_000) { ui.onAllNodesWithTag("subagent-config-window").fetchSemanticsNodes().isEmpty() }
        assertEquals(before, repository.snapshot(owner))
        ui.onNodeWithText("Presentation group").assertIsDisplayed()
        ui.onNodeWithText("配置属于此预设组；会话应用时复制，后续修改互不影响。").assertDoesNotExist()
    }

    fun testLoadedGroupKeepsTitleFieldsAndAddWithoutExplanation() {
        assertPresentationAndCancelAdd(empty = false, dark = false)
    }

    fun testEmptyDarkGroupKeepsTitleAndAddWithoutExplanation() {
        assertPresentationAndCancelAdd(empty = true, dark = true)
    }

    private fun captureSettings(name: String) {
        val bitmap = captureScreenNode(ui.onRoot()).asAndroidBitmap()
        val dir = java.io.File(checkNotNull(activity.getExternalFilesDir(null)), "visual-diagnostics/subagent")
        check(dir.isDirectory || dir.mkdirs())
        java.io.File(dir, "collaboration-settings-$name.png").outputStream().use {
            check(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
        }
    }

    private fun assertNoGroupSwitch() {
        ui.onAllNodes(isToggleable()).assertCountEquals(0)
        ui.onNodeWithText("自动委派", substring = true).assertDoesNotExist()
        ui.onNodeWithText("自动组队", substring = true).assertDoesNotExist()
    }

    fun testDirectoryCreatesInSelectedModeAndKeepsGroupsSeparate() {
        val repository = newRepository()
        val delegate = repository.addPreset("委派组")
        val conversation = SubAgentConfigKey.Conversation("presentation-conversation")
        val before = repository.createConversation(conversation)
        showDirectory(repository)
        ui.onNodeWithText("代理组").assertIsDisplayed()
        ui.onNodeWithText("主从委派").assertIsSelected()
        val delegateEntry = ui.onNodeWithContentDescription("编辑子代理组委派组")
        delegateEntry.assertIsDisplayed()
        assertNoGroupSwitch()
        ui.onNodeWithText("平级协作").assertIsNotSelected().performClick()
        ui.onNodeWithText("平级协作").assertIsSelected()
        delegateEntry.assertDoesNotExist()
        ui.onNodeWithText("添加子代理组").assertDoesNotExist()
        assertNoGroupSwitch()

        val add = ui.onNode(hasText("添加协作组") and hasClickAction())
        awaitNodeTouchReady(add)
        add.performClick()
        ui.waitUntil(5_000) { ui.onAllNodes(hasSetTextAction()).fetchSemanticsNodes().size == 1 }
        val name = ui.onNode(hasSetTextAction())
        awaitNodeWindowFocus(name)
        name.performTextReplacement("并肩")
        assertEquals(listOf(delegate), repository.presets())
        dismissIme()
        awaitImeFrame(name, visible = false)
        ui.onNodeWithText("保存").assertIsEnabled().performClick()
        ui.waitUntil(5_000) { ui.onAllNodes(hasSetTextAction()).fetchSemanticsNodes().isEmpty() }
        val peerEntry = ui.onNodeWithContentDescription("编辑协作组并肩")
        awaitNodeTouchReady(peerEntry)
        ui.onNodeWithText("0 位成员", useUnmergedTree = true).assertIsDisplayed()
        val peer = repository.presets().single { it.name == "并肩" }
        assertEquals(CollaborationKind.PEER, peer.config.mode)
        assertTrue(peer.config.profiles.isEmpty())
        peerEntry.performClick()
        val addMember = ui.onNode(hasText("添加成员") and hasClickAction())
        awaitNodeTouchReady(addMember)
        assertNoGroupSwitch()
        ui.onNodeWithContentDescription("返回").performClick()
        ui.onNodeWithText("平级协作").assertIsSelected()
        peerEntry.assertIsDisplayed()
        delegateEntry.assertDoesNotExist()
        ui.onNodeWithText("主从委派").performClick()
        delegateEntry.assertIsDisplayed()
        peerEntry.assertDoesNotExist()
        assertEquals(delegate, repository.presets().single { it.id == delegate.id })
        assertEquals(before, repository.snapshot(conversation))
    }

    private fun assertNoDelegationFields() {
        for (label in listOf("职责", "任务分工", "默认分辨率")) {
            ui.onNodeWithText(label, useUnmergedTree = true).assertDoesNotExist()
        }
        ui.onNodeWithContentDescription("草稿职责").assertDoesNotExist()
        ui.onNodeWithContentDescription("草稿任务分工").assertDoesNotExist()
        assertNoGroupSwitch()
    }

    fun testPeerDetailsAndAddKeepTextModelControlsWithoutRolesOrTiers() {
        val repository = newRepository()
        val group = repository.addPreset("伙伴", CollaborationKind.PEER)
        val owner = SubAgentConfigKey.Preset(group.id)
        val existing = SubAgentProfile("existing-peer", "成员 2", role = "peer", providerId = provider.id,
            modelId = model.id, parallelLimit = 3)
        repository.update(owner) { it.copy(profiles = listOf(existing)) }
        val before = repository.snapshot(owner)
        val excluded = listOf(
            SubAgentModel("image", "image", supportsImageGeneration = true),
            SubAgentModel("video", "video", supportsVideoGeneration = true),
            SubAgentModel("speech", "speech", supportsSpeechSynthesis = true),
            SubAgentModel("disabled", "disabled", isEnabled = false),
        )
        source.providers.value = listOf(provider.copy(models = excluded + model))
        showDirectory(repository, dark = true)
        ui.onNodeWithText("平级协作").performClick()
        ui.onNodeWithText("1 位成员 · 成员 2", useUnmergedTree = true).assertIsDisplayed()
        captureSettings("groups")
        ui.onNodeWithContentDescription("编辑协作组伙伴").performClick()
        val add = ui.onNode(hasText("添加成员") and hasClickAction())
        awaitNodeTouchReady(add)
        ui.onNodeWithContentDescription("成员 2更多操作").assertHasClickAction()
        ui.onNodeWithContentDescription("成员 2模型").assertIsEnabled().assertHasClickAction()
        node("subagent-gpt-speed-${existing.id}").assertIsEnabled().assertHasClickAction()
        ui.onNodeWithContentDescription("调整成员 2思考深度").assertIsEnabled().assertHasClickAction()
        ui.onNodeWithContentDescription("设置成员 2并行上限").assertIsEnabled().assertHasClickAction()
        ui.onNodeWithTag("subagent-role-${existing.id}", useUnmergedTree = true).assertDoesNotExist()
        assertNoDelegationFields()
        captureSettings("members")

        add.performClick()
        awaitDialogTouchReady(node("subagent-config-window"))
        ui.onNode(hasText("添加成员") and hasAnyAncestor(hasTestTag("subagent-config-window"))).assertIsDisplayed()
        ui.onNode(hasSetTextAction() and hasText("成员 3")).assertExists()
        val confirm = ui.onNode(hasText("确认") and hasClickAction() and hasAnyAncestor(hasTestTag("subagent-config-actions")))
        confirm.assertIsNotEnabled()
        assertNoDelegationFields()
        val field = ui.onNodeWithContentDescription("草稿模型").scrollToVisible()
        awaitNodeTouchReady(field)
        field.performClick()
        awaitUniqueTag("chat-model-picker")
        awaitDialogEnter(node("chat-model-picker"))
        excluded.forEach { node("chat-model-option:${it.id}").assertDoesNotExist() }
        node("chat-model-option:${model.id}").assertIsEnabled().performClick()
        node("chat-model-option:${model.id}").assertIsSelected()
        awaitNodeTouchReady(node("chat-selection-sheet"))
        dismissIme()
        instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
        ui.waitUntil(5_000) { ui.onAllNodesWithTag("chat-selection-sheet").fetchSemanticsNodes().isEmpty() }
        awaitNodeWindowFocus(node("subagent-config-window"))
        assertNoDelegationFields()
        ui.onNodeWithContentDescription("草稿思考深度").assertIsEnabled().assertHasClickAction()
        ui.onNodeWithContentDescription("草稿GPT速度").scrollToVisible().assertIsEnabled().performClick()
        val limit = node("subagent-field:并行上限（0 为不限）").scrollToVisible()
        limit.assert(hasText("1")).performTextReplacement("0")
        assertEquals(before, repository.snapshot(owner))
        dismissIme()
        awaitImeFrame(confirm, visible = false)
        awaitNodeTouchReady(confirm)
        confirm.performClick()
        ui.waitUntil(5_000) { ui.onAllNodesWithTag("subagent-config-window").fetchSemanticsNodes().isEmpty() }
        val saved = repository.snapshot(owner)
        assertEquals(CollaborationKind.PEER, saved.mode)
        assertEquals(existing, saved.profiles.first())
        val added = saved.profiles.single { it.id != existing.id }
        assertEquals("成员 3", added.name)
        assertEquals("peer", added.role)
        assertNull(added.tier)
        assertEquals(provider.id, added.providerId)
        assertEquals(model.id, added.modelId)
        assertEquals(GptSpeedMode.FAST, added.gptSpeed)
        assertEquals(0, added.parallelLimit)
        assertNoDelegationFields()
    }
}
