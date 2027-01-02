package app.daiyu.android

import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import app.daiyu.android.ui.components.subagent.ConversationAgentField
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import app.daiyu.android.data.model.AppearanceSettings
import app.daiyu.android.data.model.AppearanceThemeMode
import app.daiyu.android.delegation.*
import app.daiyu.android.ui.SubAgentSettingsScreen
import app.daiyu.android.ui.app.AgentAppTheme
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.UUID

/** Add drafts stay transactional; existing preset cards edit directly with owner isolation. */
class SubAgentSettingsProfileSheetTest : WiredActivityTestCase() {
    private val preferenceNames = mutableListOf<String>()
    private val model = SubAgentModel("settings-model", "gpt-settings-model", supportsGptSpeed = true)
    private val provider = SubAgentProvider("settings-provider", "Settings provider", listOf(model))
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

    private fun openGroup(dark: Boolean = false): Pair<ConversationSubAgentPreferences, SubAgentConfigKey.Preset> {
        val name = "settings-profile-sheet-${UUID.randomUUID()}"
        preferenceNames += name
        val repository = ConversationSubAgentPreferences(instrumentation.targetContext.getSharedPreferences(name, 0))
        val group = repository.addPreset("Sheet preset")
        val owner = SubAgentConfigKey.Preset(group.id)
        val profile = SubAgentProfile("existing", "Existing worker", providerId = provider.id, modelId = model.id,
            tier = SubAgentTaskTier.entries.first())
        repository.update(owner) { it.copy(profiles = listOf(profile)) }
        mainThread { activity.setContent {
            AgentAppTheme(AppearanceSettings(themeMode = if (dark) AppearanceThemeMode.DARK else AppearanceThemeMode.LIGHT),
                applyInterfaceScale = false) {
                SubAgentSettingsScreen(onBack = {}, repositoryFactory = { repository }, modelSource = source)
            }
        } }
        ui.waitUntil(5_000) {
            ui.onAllNodesWithContentDescription("编辑子代理组${group.name}").fetchSemanticsNodes().size == 1
        }
        ui.onNodeWithContentDescription("编辑子代理组${group.name}").performClick()
        ui.waitUntil(5_000) {
            ui.onAllNodes(hasText("添加子代理") and hasClickAction()).fetchSemanticsNodes().size == 1
        }
        ui.waitUntil(5_000) {
            ui.onAllNodesWithContentDescription("Existing worker更多操作").fetchSemanticsNodes().size == 1
        }
        ui.onNodeWithText("配置属于此预设组；会话应用时复制，后续修改互不影响。").assertDoesNotExist()
        return repository to owner
    }

    private fun openExistingActions() {
        val more = ui.onNodeWithContentDescription("Existing worker更多操作")
        awaitNodeWindowFocus(more)
        dismissIme()
        more.scrollToVisible().performClick()
        ui.onNode(hasText("重命名") and hasClickAction()).assertIsDisplayed()
        ui.onNode(hasText("删除") and hasClickAction()).assertIsDisplayed()
        ui.onNode(hasText("配置") and hasClickAction()).assertDoesNotExist()
    }

    private fun openAdd() {
        val add = ui.onNode(hasText("添加子代理") and hasClickAction())
        awaitNodeWindowFocus(add)
        dismissIme()
        add.assertIsEnabled().performClick()
        node("conversation-agent-sheet").assertIsDisplayed()
        node("subagent-config-window").assertIsDisplayed()
        node("subagent-config-actions").assertIsDisplayed()
    }

    private fun openDraftModelPicker() {
        val field = ui.onNodeWithContentDescription("草稿模型").scrollToVisible()
        awaitNodeWindowFocus(field)
        dismissIme()
        awaitImeFrame(field, visible = false)
        awaitNodeTouchReady(field)
        field.assertIsEnabled().performClick()
        ui.waitUntil(5_000) { ui.onAllNodesWithTag("chat-model-picker").fetchSemanticsNodes().size == 1 }
        awaitDialogEnter(node("chat-model-picker"))
    }

    private fun chooseDraftModel() {
        openDraftModelPicker()
        node("chat-model-option:${model.id}").assertIsEnabled().performClick()
        node("chat-model-option:${model.id}").assertIsSelected()
        dismissNestedChoice()
        assertSheet()
    }

    private fun assertSheet() {
        node("conversation-agent-sheet").assertIsDisplayed()
        node("subagent-config-window").assertIsDisplayed()
        node("subagent-config-body").assertExists()
        node("subagent-config-actions").assertIsDisplayed()
        ui.onNodeWithContentDescription("草稿模型").assertExists()
        ui.onNodeWithContentDescription("草稿GPT速度").assertExists()
        ui.onNodeWithContentDescription("草稿职责").assertExists()
        ui.onNodeWithContentDescription("草稿任务分工").assertExists()
        ui.onNodeWithContentDescription("草稿思考深度").assertExists()
        ui.onAllNodes(hasText("启用") and hasAnyAncestor(hasTestTag("subagent-config-body")),
            useUnmergedTree = true).assertCountEquals(0)
        formSwitch().assertDoesNotExist()
    }

    private fun nameField(value: String) = ui.onNode(hasSetTextAction() and hasText(value))
    private fun formSwitch() = ui.onNode(isToggleable() and hasAnyAncestor(hasTestTag("subagent-config-window")))
    private fun confirm() = ui.onNode(hasText("确认") and hasClickAction())
    private fun delete() = ui.onNode(hasText("删除") and hasClickAction() and hasAnyAncestor(hasTestTag("subagent-config-actions")))
    private fun dismissNestedChoice(returnToForm: Boolean = true) {
        awaitNodeTouchReady(node("chat-selection-sheet"))
        dismissIme()
        instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
        ui.waitUntil(5_000) { ui.onAllNodesWithTag("chat-selection-sheet").fetchSemanticsNodes().isEmpty() }
        if (returnToForm) awaitNodeWindowFocus(node("subagent-config-window"))
        else awaitNodeWindowFocus(ui.onNodeWithContentDescription("Existing worker更多操作"))
    }

    private fun dismissForm() {
        awaitNodeTouchReady(node("subagent-config-window"))
        dismissIme()
        ui.onNode(isRoot() and hasAnyDescendant(hasTestTag("subagent-config-window"))).performTouchInput {
            click(androidx.compose.ui.geometry.Offset(2f, 2f))
        }
        ui.waitUntil(5_000) { ui.onAllNodesWithTag("subagent-config-window").fetchSemanticsNodes().isEmpty() }
    }

    fun testProfileFieldsCenterTextAndKeepNameAndParallelBackgroundTransparent() {
        val backdrop = Color(0xff643a82)
        for (dark in listOf(false, true)) for (fontScale in listOf(1f, 1.3f))
            for (direction in listOf(LayoutDirection.Ltr, LayoutDirection.Rtl)) {
                mainThread { activity.setContent {
                    val density = LocalDensity.current
                    CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale),
                        LocalLayoutDirection provides direction) {
                        AgentAppTheme(AppearanceSettings(themeMode = if (dark) AppearanceThemeMode.DARK else AppearanceThemeMode.LIGHT),
                            applyInterfaceScale = false) {
                            Box(Modifier.requiredWidth(280.dp).background(backdrop).padding(12.dp)) {
                                Column {
                                    ConversationAgentField("名称", "子代理 1", {}, enabled = true)
                                    ConversationAgentField("并行上限（0 为不限）", "1", {}, enabled = true,
                                        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                                            keyboardType = androidx.compose.ui.text.input.KeyboardType.Number))
                                }
                            }
                        }
                    }
                } }
                for (label in listOf("名称", "并行上限（0 为不限）")) {
                    val field = ui.onNodeWithTag("subagent-field:$label", useUnmergedTree = true)
                        .assertIsDisplayed().assertHeightIsAtLeast(48.dp)
                    val frame = field.fetchSemanticsNode().boundsInRoot
                    val editor = ui.onNodeWithTag("subagent-field-editor:$label", useUnmergedTree = true)
                        .fetchSemanticsNode().boundsInRoot
                    val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
                    field.performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult) {
                        assertTrue(it(layouts))
                    }
                    val text = layouts.single()
                    val context = "$label dark=$dark scale=$fontScale direction=$direction"
                    assertEquals("Editor is vertically centered: $context", frame.center.y, editor.center.y, 1f)
                    assertEquals("Actual text layout is vertically centered: $context", frame.center.y,
                        editor.top + text.size.height / 2f, 1f)
                    assertFalse("Text does not overflow: $context", text.hasVisualOverflow)
                    val inset = if (direction == LayoutDirection.Ltr) editor.left - frame.left else frame.right - editor.right
                    assertEquals("Editor keeps Start padding: $context", 12f * text.layoutInput.density.density, inset, 1f)
                    val pixels = field.captureToImage().toPixelMap()
                    val x = if (direction == LayoutDirection.Ltr) pixels.width * 3 / 4 else pixels.width / 4
                    val actual = pixels[x, pixels.height / 2]
                    assertEquals("No field fill red: $context", backdrop.red, actual.red, .01f)
                    assertEquals("No field fill green: $context", backdrop.green, actual.green, .01f)
                    assertEquals("No field fill blue: $context", backdrop.blue, actual.blue, .01f)
                }
            }
    }

    fun testSettingsAddDraftOutsideDiscardsAllChangesIncludingInvalidParallel() {
        val (repository, owner) = openGroup()
        val before = repository.snapshot(owner)
        openAdd()
        delete().assertDoesNotExist()
        awaitNodeWindowFocus(nameField("子代理 2"))
        nameField("子代理 2").performTextReplacement("Discarded add")
        assertEquals(before, repository.snapshot(owner))
        chooseDraftModel()
        formSwitch().assertDoesNotExist()
        assertEquals(before, repository.snapshot(owner))
        ui.onNodeWithContentDescription("草稿任务分工").scrollToVisible().performClick()
        val tier = SubAgentTaskTier.entries.last()
        ui.onNode(hasText(tier.label) and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton))
            .assertIsDisplayed().performClick()
        ui.onNode(hasText(tier.label) and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton))
            .assertIsDisplayed().assertIsSelected()
        dismissNestedChoice()
        assertEquals(before, repository.snapshot(owner))
        node("subagent-field:并行上限（0 为不限）").scrollToVisible().performTextReplacement("-1")
        ui.onNodeWithText("请输入 0 或正整数").assertExists()
        confirm().assertIsNotEnabled()
        assertEquals(before, repository.snapshot(owner))
        dismissForm()
        node("subagent-config-window").assertDoesNotExist()
        assertEquals(before, repository.snapshot(owner))
        openAdd()
        nameField("子代理 2").assertExists()
        confirm().assertIsNotEnabled()
        formSwitch().assertDoesNotExist()
        dismissForm()
        assertEquals(before, repository.snapshot(owner))
        assertEquals(0, fixture.opens.get())
    }

    fun testSettingsMenuDeleteCancelPreservesAllAndConfirmRemovesOnlyTarget() {
        val (repository, owner) = openGroup()
        val original = repository.snapshot(owner).profiles.single()
        val neighbor = original.copy(id = "neighbor", name = "Neighbor")
        repository.update(owner) { it.copy(profiles = it.profiles + neighbor) }
        val other = repository.addPreset("Independent preset")
        val otherOwner = SubAgentConfigKey.Preset(other.id)
        repository.update(otherOwner) { it.copy(profiles = listOf(original.copy(name = "Independent worker"))) }
        val conversation = SubAgentConfigKey.Conversation("independent-conversation")
        repository.applyPreset(conversation, owner.value)
        val before = repository.snapshot(owner)
        val otherBefore = repository.snapshot(otherOwner)
        val conversationBefore = repository.snapshot(conversation)
        val presetsBefore = repository.presets()
        openExistingActions()
        ui.onNode(hasText("删除") and hasClickAction()).performClick()
        awaitUniqueTag("dialog-confirm")
        awaitNodeTouchReady(node("dialog-cancel"))
        node("dialog-cancel").assertIsEnabled().performTouchInput { click() }
        ui.waitUntil(5_000) { ui.onAllNodesWithTag("dialog-confirm").fetchSemanticsNodes().isEmpty() }
        assertEquals(before, repository.snapshot(owner))
        assertEquals(otherBefore, repository.snapshot(otherOwner))
        assertEquals(conversationBefore, repository.snapshot(conversation))
        assertEquals(presetsBefore, repository.presets())
        openExistingActions()
        ui.onNode(hasText("删除") and hasClickAction()).performClick()
        awaitUniqueTag("dialog-confirm")
        awaitNodeTouchReady(node("dialog-confirm"))
        node("dialog-confirm").assertIsEnabled().performTouchInput { click() }
        awaitControl("only target profile deleted") { repository.snapshot(owner).profiles == listOf(neighbor) }
        ui.waitUntil(5_000) {
            ui.onAllNodesWithTag("dialog-confirm").fetchSemanticsNodes().isEmpty()
        }
        node("dialog-confirm").assertDoesNotExist()
        node("subagent-config-window").assertDoesNotExist()
        assertEquals(before.copy(profiles = listOf(neighbor)), repository.snapshot(owner))
        assertTrue(repository.presetExists(owner.value))
        assertEquals(otherBefore, repository.snapshot(otherOwner))
        assertEquals(conversationBefore, repository.snapshot(conversation))
        assertEquals(presetsBefore.map { if (it.id == owner.value) it.copy(config = before.copy(profiles = listOf(neighbor)).group()) else it },
            repository.presets())
        assertEquals(0, fixture.opens.get())
    }

    fun testSettingsRenameCancelThenConfirmPersistsOnlyTheSelectedProfile() {
        val (repository, owner) = openGroup()
        val original = repository.snapshot(owner).profiles.single()
        val neighbor = original.copy(id = "neighbor", name = "Neighbor")
        repository.update(owner) { it.copy(profiles = it.profiles + neighbor) }
        val other = repository.addPreset("Independent preset")
        val otherOwner = SubAgentConfigKey.Preset(other.id)
        repository.update(otherOwner) { it.copy(profiles = listOf(original.copy(name = "Independent worker"))) }
        val conversation = SubAgentConfigKey.Conversation("independent-conversation")
        repository.applyPreset(conversation, owner.value)
        val before = repository.snapshot(owner)
        val otherBefore = repository.snapshot(otherOwner)
        val conversationBefore = repository.snapshot(conversation)
        val presetsBefore = repository.presets()
        openExistingActions()
        ui.onNode(hasText("重命名") and hasClickAction()).performClick()
        awaitUniqueTag("prompt-input")
        node("prompt-input").assertTextContains("Existing worker").performTextReplacement("Discarded rename")
        node("dialog-confirm").assertIsEnabled()
        assertEquals(before, repository.snapshot(owner))
        dismissIme()
        awaitNodeTouchReady(node("dialog-cancel"))
        node("dialog-cancel").performTouchInput { click() }
        ui.waitUntil(5_000) { ui.onAllNodesWithTag("dialog-confirm").fetchSemanticsNodes().isEmpty() }
        node("prompt-input").assertDoesNotExist()
        assertEquals(before, repository.snapshot(owner))
        assertEquals(otherBefore, repository.snapshot(otherOwner))
        assertEquals(conversationBefore, repository.snapshot(conversation))
        assertEquals(presetsBefore, repository.presets())
        openExistingActions()
        ui.onNode(hasText("重命名") and hasClickAction()).performClick()
        awaitUniqueTag("prompt-input")
        node("prompt-input").assertTextContains("Existing worker").performTextReplacement("  Renamed worker  ")
        dismissIme()
        awaitNodeTouchReady(node("dialog-confirm"))
        node("dialog-confirm").assertIsEnabled().assertTextContains("保存").performTouchInput { click() }
        val expected = before.copy(profiles = before.profiles.map {
            if (it.id == original.id) it.copy(name = "Renamed worker") else it
        })
        awaitControl("rename changes only selected profile") { repository.snapshot(owner) == expected }
        ui.waitUntil(5_000) { ui.onAllNodesWithTag("dialog-confirm").fetchSemanticsNodes().isEmpty() }
        node("prompt-input").assertDoesNotExist()
        ui.onNodeWithContentDescription("Renamed worker更多操作").assertIsDisplayed()
        assertEquals(neighbor, repository.snapshot(owner).profiles.single { it.id == neighbor.id })
        assertEquals(otherBefore, repository.snapshot(otherOwner))
        assertEquals(conversationBefore, repository.snapshot(conversation))
        assertEquals(presetsBefore.map { if (it.id == owner.value) it.copy(config = expected.group()) else it },
            repository.presets())
        val reopened = ConversationSubAgentPreferences(instrumentation.targetContext.getSharedPreferences(preferenceNames.last(), 0))
        assertEquals(expected, reopened.snapshot(owner))
        assertEquals(otherBefore, reopened.snapshot(otherOwner))
        assertEquals(conversationBefore, reopened.snapshot(conversation))
        assertEquals(0, fixture.opens.get())
    }

    fun testAddingKeepsCancelAndDoesNotExposeDeleteOrWriteConfiguration() {
        val (repository, owner) = openGroup()
        val before = repository.snapshot(owner)
        openAdd()
        delete().assertDoesNotExist()
        awaitNodeWindowFocus(nameField("子代理 2"))
        nameField("子代理 2").performTextReplacement("Cancelled valid add")
        chooseDraftModel()
        node("subagent-field:并行上限（0 为不限）").scrollToVisible().performTextReplacement("3")
        confirm().assertIsEnabled()
        assertEquals(before, repository.snapshot(owner))
        ui.onNode(hasText("取消") and hasClickAction() and hasAnyAncestor(hasTestTag("subagent-config-actions")))
            .assertIsEnabled().performClick()
        ui.waitUntil(5_000) { ui.onAllNodesWithTag("subagent-config-window").fetchSemanticsNodes().isEmpty() }
        node("subagent-config-window").assertDoesNotExist()
        assertEquals(before, repository.snapshot(owner))
        assertEquals(0, fixture.opens.get())
    }

    fun testSettingsAddAndDirectEditsPersistOnlyTheSelectedPresetInDarkTheme() {
        val alternate = SubAgentModel("settings-model-alternate", "gpt-settings-model-alternate",
            supportsGptSpeed = true, defaultReasoning = ReasoningEffort.HIGH)
        source.providers.value = listOf(SubAgentProvider(provider.id, provider.name, listOf(model, alternate)))
        val (repository, owner) = openGroup(dark = true)
        val before = repository.snapshot(owner)
        ui.onNode(hasText("添加子代理") and hasClickAction()).performClick()
        node("conversation-agent-sheet").assertIsDisplayed()
        node("subagent-config-actions").assertIsDisplayed()
        confirm().assertIsNotEnabled()
        awaitNodeWindowFocus(nameField("子代理 2"))
        nameField("子代理 2").performTextReplacement("Added worker")
        openDraftModelPicker()
        // The nested picker inherits the same style scope as the settings profile sheet.
        val inPicker = hasAnyAncestor(hasTestTag("chat-model-picker"))
        ui.onAllNodes(hasText("无") and hasClickAction() and inPicker).assertCountEquals(0)
        ui.onNode(hasTestTag("chat-model-provider:${provider.id}") and hasText(provider.name) and inPicker).assertExists()
        ui.onNode(hasTestTag("chat-model-option:${model.id}") and hasText(model.displayName) and inPicker
            and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton))
            .assertIsEnabled().performClick()
        node("chat-model-picker").assertIsDisplayed()
        node("chat-model-option:${model.id}").assertIsSelected()
        assertEquals(before, repository.snapshot(owner))
        dismissNestedChoice()
        assertSheet()
        ui.waitUntil(5_000) {
            confirm().fetchSemanticsNode().config.getOrNull(SemanticsProperties.Disabled) == null
        }
        node("subagent-field:并行上限（0 为不限）").scrollToVisible().performTextReplacement("3")
        ui.onAllNodesWithText("本配置内相同提供商/API 模型共用此上限").assertCountEquals(0)
        assertEquals(before, repository.snapshot(owner))
        val confirmButton = confirm()
        awaitNodeWindowFocus(confirmButton)
        dismissIme()
        awaitImeFrame(confirmButton, visible = false)
        awaitNodeTouchReady(confirmButton)
        confirmButton.assertIsEnabled().performClick()
        ui.waitUntil(5_000) { repository.snapshot(owner).profiles.size == 2 }
        node("subagent-config-window").assertDoesNotExist()
        val added = repository.snapshot(owner).profiles.single { it.name == "Added worker" }
        ui.onNode(hasContentDescription("${added.name}模型") and hasText(provider.name) and hasText(model.displayName))
            .assertExists()
        assertEquals(provider.id, added.providerId)
        assertEquals(model.id, added.modelId)
        assertEquals(3, added.parallelLimit)
        assertTrue(added.toJson().getBoolean("enabled"))
        assertEquals(before.profiles.single(), repository.snapshot(owner).profiles.first())

        val other = repository.addPreset("Independent preset")
        val otherOwner = SubAgentConfigKey.Preset(other.id)
        repository.update(otherOwner) { it.copy(profiles = listOf(before.profiles.single().copy(name = "Independent worker"))) }
        val conversation = SubAgentConfigKey.Conversation("independent-conversation")
        repository.applyPreset(conversation, owner.value)
        val beforeDirectEdit = repository.snapshot(owner)
        val otherBefore = repository.snapshot(otherOwner)
        val conversationBefore = repository.snapshot(conversation)
        val presetsBefore = repository.presets()
        ui.onNodeWithContentDescription("设置Existing worker任务分工").scrollToVisible().performClick()
        ui.onNode(hasText("未设置分工") and hasClickAction() and SemanticsMatcher.keyIsDefined(
            androidx.compose.ui.semantics.SemanticsProperties.Selected)).assertIsDisplayed().performClick()
        val tierEdited = beforeDirectEdit.copy(profiles = beforeDirectEdit.profiles.map {
            if (it.id == "existing") it.copy(tier = null) else it
        })
        awaitControl("direct tier edit persisted") { repository.snapshot(owner) == tierEdited }
        assertEquals(otherBefore, repository.snapshot(otherOwner))
        assertEquals(conversationBefore, repository.snapshot(conversation))
        dismissNestedChoice(returnToForm = false)
        node("subagent-config-window").assertDoesNotExist()
        ui.onNodeWithContentDescription("Existing worker模型").scrollToVisible().performClick()
        node("chat-model-option:${alternate.id}").assertIsEnabled().performClick()
        val expected = tierEdited.copy(profiles = tierEdited.profiles.map {
            // Switching models persists the effort displayed by the old model, not the new default.
            if (it.id == "existing") it.copy(providerId = provider.id, modelId = alternate.id,
                reasoning = model.defaultReasoning, parallelLimit = 1) else it
        })
        awaitControl("direct model edit persisted") { repository.snapshot(owner) == expected }
        dismissNestedChoice(returnToForm = false)
        assertEquals(expected, repository.snapshot(owner))
        assertEquals(added, repository.snapshot(owner).profiles.single { it.id == added.id })
        assertEquals(otherBefore, repository.snapshot(otherOwner))
        assertEquals(conversationBefore, repository.snapshot(conversation))
        assertEquals(presetsBefore.map { if (it.id == owner.value) it.copy(config = expected.group()) else it },
            repository.presets())
        val reopened = ConversationSubAgentPreferences(instrumentation.targetContext.getSharedPreferences(preferenceNames.last(), 0))
        assertEquals(expected, reopened.snapshot(owner))
        assertEquals(0, fixture.opens.get())
    }
}
