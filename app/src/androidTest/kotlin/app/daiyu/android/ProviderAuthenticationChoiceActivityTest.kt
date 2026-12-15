package app.daiyu.android

import androidx.compose.ui.test.*
import app.daiyu.android.ui.screens.settings.RetainedModelSaveAction
import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import app.daiyu.android.data.model.AppearanceSettings
import app.daiyu.android.data.model.AppearanceThemeMode
import app.daiyu.android.ui.app.AgentAppTheme
import app.daiyu.android.ui.screens.settings.ProviderDirectoryPage

class ProviderAuthenticationChoiceActivityTest : WiredActivityTestCase() {
    override val engineeringUi = true
    fun testAddProviderRowsShareIconSlotsAndTextStartsAcrossThemesAndFontScales() {
        val saved = fixture.controller.providers.snapshot()
        for (dark in listOf(false, true)) for (fontScale in listOf(.9f, 1.3f)) {
            mainThread { activity.setContent {
                val platform = LocalDensity.current
                CompositionLocalProvider(LocalDensity provides Density(platform.density, fontScale)) {
                    AgentAppTheme(AppearanceSettings(themeMode = if (dark) AppearanceThemeMode.DARK else AppearanceThemeMode.LIGHT),
                        applyInterfaceScale = false) {
                        key(dark, fontScale) {
                            ProviderDirectoryPage(null, emptyMap(), "", {}, true, null, {}, {}, {}, {}, {})
                        }
                    }
                }
            } }
            ui.waitForIdle()
            node("provider-library-add").assertIsEnabled().performClick()
            awaitUniqueTag("provider-library")
            awaitVisualIdle()
            val tags = listOf("provider-add", "provider-add-anthropic", "provider-add-speech")
            val titles = listOf("OpenAI 及兼容接口", "Anthropic", "豆包语音")
            val summaries = listOf("支持 ChatGPT、DeepSeek、Kimi、GLM、Qwen 等", "支持 Anthropic Claude 官方或兼容 API",
                "仅用于朗读，填写语音控制台 API Key，不是方舟聊天 Key。")
            var iconLeft: Float? = null
            var iconWidth: Float? = null
            var iconHeight: Float? = null
            var textLeft: Float? = null
            tags.forEachIndexed { index, tag ->
                node(tag).scrollToVisible()
                val icon = ui.onNodeWithTag("$tag-icon", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
                val title = ui.onNode(hasText(titles[index]) and hasAnyAncestor(hasTestTag(tag)),
                    useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
                ui.onNodeWithText(summaries[index], useUnmergedTree = true).assertDoesNotExist()
                if (index == 0) {
                    iconLeft = icon.left; iconWidth = icon.width; iconHeight = icon.height; textLeft = title.left
                }
                assertEquals("icon slot dark=$dark font=$fontScale", checkNotNull(iconLeft), icon.left, 1f)
                assertEquals("icon width dark=$dark font=$fontScale", checkNotNull(iconWidth), icon.width, 1f)
                assertEquals("icon height dark=$dark font=$fontScale", checkNotNull(iconHeight), icon.height, 1f)
                assertEquals("title start dark=$dark font=$fontScale", checkNotNull(textLeft), title.left, 1f)
                assertEquals(icon.width, icon.height, 1f)
                val density = activity.resources.displayMetrics.density
                assertEquals("38dp icon width", 38f * density, icon.width, 1f)
                assertEquals("38dp icon height", 38f * density, icon.height, 1f)
                val row = node(tag).fetchSemanticsNode().boundsInRoot
                assertEquals(row.center.y, icon.center.y, 1f)
            }
            node("provider-add").assertHasClickAction()
            node("provider-add-anthropic").assertHasClickAction()
            node("provider-add-speech").assertHasClickAction()
            androidx.test.espresso.Espresso.pressBack()
            ui.waitUntil(5_000) { ui.onAllNodesWithTag("provider-library").fetchSemanticsNodes().isEmpty() }
        }
        assertEquals(saved, fixture.controller.providers.snapshot())
        assertEquals(0, fixture.opens.get())
    }

    private fun fillNew(name: String) {
        reveal("provider-name", "添加提供商").performTextReplacement(name)
        reveal("settings-field:Base URL", "添加提供商").performTextReplacement("https://fixture.invalid/v1")
        reveal("settings-field:API Key", "添加提供商").performTextReplacement("synthetic-new-key")
    }
    fun testAddOpensInlineConfigurationAndOnlySaveRegisters() {
        openProviderManagement()
        val before = fixture.controller.providers.snapshot()
        openProviderTemplate()
        node("chat-selection-sheet").assertIsDisplayed()
        node("page:认证方式").assertDoesNotExist()
        ui.onNodeWithText("OAuth 通过服务商网页登录；API Key 使用您手动配置的密钥。", useUnmergedTree = true).assertDoesNotExist()
        ui.onNodeWithText("OpenAI 官方接口或兼容的第三方站点", useUnmergedTree = true).assertIsDisplayed()
        ui.onNodeWithText("使用 OpenAI Codex 登录", useUnmergedTree = true).assertIsDisplayed()
        node("provider-auth-oauth").assertHasClickAction()
        node("provider-auth-api-key").assertIsEnabled().performClick()
        awaitUniqueTag("page:添加提供商")
        node("prompt-input").assertDoesNotExist()
        newProviderSave().assertIsEnabled()
        fillNew("API Key fixture")
        reveal("settings-switch:启用", "添加提供商", lazyKey = "model_connection").assertIsOn()
        assertEquals(before, fixture.controller.providers.snapshot())
        newProviderSave().assertIsEnabled().performClick()
        awaitUniqueTag("page:API Key fixture")
        val after = fixture.controller.providers.snapshot()
        val added = after.providers.single { it.name == "API Key fixture" }
        assertEquals(before.providers.size + 1, after.providers.size)
        assertTrue(added.enabled)
        assertEquals(before.activeSlotId, after.activeSlotId)
        val editor = fixture.controller.providers.editor(added.slotId)
        assertEquals("", fixture.controller.providers.editing(editor).settings.model)
        assertTrue(fixture.controller.providers.editing(editor).settings.requestOptions.sessionGateway.enabled)
        assertTrue(fixture.controller.providers.catalogSnapshot(editor).models.isEmpty())
        assertEquals(0, fixture.opens.get())
    }
    fun testSavedProviderWithoutModelsCanBeDeletedFromItsConfigurationTopBar() {
        openProviderManagement()
        val before = fixture.controller.providers.snapshot()
        openProviderTemplate()
        node("provider-auth-api-key").assertIsEnabled().performClick()
        awaitUniqueTag("page:添加提供商")
        node("provider-delete").assertDoesNotExist()
        fillNew("empty-catalog fixture")
        newProviderSave().assertIsEnabled().performClick()
        awaitUniqueTag("page:empty-catalog fixture")
        selectProviderTab("配置", "empty-catalog fixture")
        providerSave("empty-catalog fixture").assertIsNotEnabled().assertContentDescriptionEquals("已保存")
        providerDelete("empty-catalog fixture").assertIsEnabled().performClick()
        awaitUniqueTag("dialog-confirm")
        awaitNodeWindowFocus(node("dialog-confirm"))
        awaitVisualIdle()
        node("dialog-confirm").assertIsDisplayed().assertIsEnabled()
        node("dialog-confirm").performClick()
        awaitControl("new provider deleted") {
            fixture.controller.providers.snapshot().providers == before.providers
        }
        awaitUniqueTag("page:模型提供商")
        assertEquals(before.activeSlotId, fixture.controller.providers.snapshot().activeSlotId)
        assertEquals(0, fixture.opens.get())
    }

    fun testPausedAddRetainsDraftWithoutRegisteringAndOldSaveStaysRevoked() {
        openProviderManagement()
        val before = fixture.controller.providers.snapshot()
        openProviderTemplate()
        node("provider-auth-api-key").assertIsEnabled().performClick()
        awaitUniqueTag("page:添加提供商")
        fillNew("retained unsaved provider")
        val oldSave = newProviderSave().assertIsEnabled().fetchSemanticsNode().config[RetainedModelSaveAction]
        repeat(2) {
            realPauseResume(activity, atPause = { oldSave() })
            awaitUniqueTag("page:添加提供商")
            newProviderSave().assertIsEnabled()
            mainThread { oldSave() }
            reveal("provider-name", "添加提供商").assertTextContains("retained unsaved provider")
            reveal("settings-field:Base URL", "添加提供商").assertTextContains("https://fixture.invalid/v1")
            reveal("settings-field:API Key", "添加提供商").assertTextContains("synthetic-new-key")
            assertEquals(before, fixture.controller.providers.snapshot())
            assertEquals(0, fixture.opens.get())
        }
        newProviderSave().assertIsEnabled().performClick()
        awaitUniqueTag("page:retained unsaved provider")
        assertEquals(before.providers.size + 1, fixture.controller.providers.snapshot().providers.size)
    }
    fun testAuthenticationAndNewModelTabRetainTheirPageAcrossPause() {
        openProviderManagement()
        val before = fixture.controller.providers.snapshot()
        openProviderTemplate()
        realPauseResume(activity)
        awaitUniqueTag("provider-auth-api-key")
        node("provider-auth-api-key").assertIsEnabled().performClick()
        fillNew("tab draft")
        selectProviderTab("模型", "添加提供商")
        repeat(2) {
            realPauseResume(activity)
            awaitUniqueTag("page:添加提供商")
            node("settings-radio:模型").assertIsSelected()
            node("provider-name").assertDoesNotExist()
        }
        selectProviderTab("配置", "添加提供商")
        reveal("provider-name", "添加提供商").assertTextContains("tab draft")
        assertEquals(before, fixture.controller.providers.snapshot())
        assertEquals(0, fixture.opens.get())
    }
    fun testAnthropicAddUsesInlineNameAndKeepsProviderDisabled() {
        openProviderManagement()
        val before = fixture.controller.providers.snapshot()
        openProviderTemplate("provider-add-anthropic")
        awaitUniqueTag("page:添加提供商")
        node("prompt-input").assertDoesNotExist()
        fillNew("Anthropic fixture")
        reveal("settings-switch:启用", "添加提供商", lazyKey = "model_connection").assertIsOn().performClick().assertIsOff()
        reveal("provider-cache-retention", "添加提供商", lazyKey = "provider_cache_retention")
            .assertIsEnabled().assertHasClickAction()
        reveal("settings-field:API Key", "添加提供商").assertIsDisplayed()
        node("settings-field:Anthropic 版本").assertDoesNotExist()
        node("provider-endpoint-select").assertDoesNotExist()
        node("settings-radio:Anthropic Messages").assertDoesNotExist()
        assertEquals(before, fixture.controller.providers.snapshot())
        newProviderSave().assertIsEnabled().performClick()
        awaitUniqueTag("page:Anthropic fixture")
        val after = fixture.controller.providers.snapshot()
        val added = after.providers.single { it.name == "Anthropic fixture" }
        assertFalse(added.enabled)
        assertFalse(fixture.controller.providers.editing(fixture.controller.providers.editor(added.slotId)).settings.requestOptions.sessionGateway.enabled)
        assertEquals(app.daiyu.android.model.ProviderProtocol.MESSAGES,
            fixture.controller.providers.editing(fixture.controller.providers.editor(added.slotId)).settings.protocol)
        selectProviderTab("配置", "Anthropic fixture")
        reveal("settings-field:API Key", "Anthropic fixture").assertIsDisplayed()
        node("settings-field:Anthropic 版本").assertDoesNotExist()
        node("provider-endpoint-select").assertDoesNotExist()
        assertEquals(before.activeSlotId, after.activeSlotId)
        assertEquals(0, fixture.opens.get())
    }
    fun testDirectoryHasAddRowsAndCardsInsteadOfExpandedManagementForms() {
        openProviderManagement()
        node("provider-library-add").assertIsEnabled().performClick()
        awaitUniqueTag("provider-library")
        for (tag in listOf("provider-add", "provider-add-anthropic", "provider-add-speech")) {
            node(tag).assertHasClickAction()
        }
        androidx.test.espresso.Espresso.pressBack()
        ui.waitUntil(5_000) { ui.onAllNodesWithTag("provider-library").fetchSemanticsNodes().isEmpty() }
        reveal("provider-open-primary", "模型提供商").assertExists()
        node("provider-enabled-primary").assertDoesNotExist()
        node("provider-refresh").assertDoesNotExist()
        reveal("provider-search", "模型提供商").performTextReplacement("not-a-provider")
        node("provider-open-primary").assertDoesNotExist()
        node("provider-search").performTextReplacement("")
        reveal("provider-open-primary", "模型提供商").performTouchInput { longClick() }
        node("provider-open-primary").assertIsOn()
        node("provider-selection-actions").assertIsDisplayed()
        node("provider-delete-selected").assertIsEnabled()
        ui.onNodeWithText("配置与模型").assertDoesNotExist()
        ui.onNodeWithText("重命名").assertDoesNotExist()
        ui.onNodeWithText("删除提供商").assertDoesNotExist()
        assertEquals(0, fixture.opens.get())
    }
    fun testDoubaoAddRegistersPresetsWithoutChangingChatOrOpeningModel() {
        openProviderManagement()
        val before = fixture.controller.providers.snapshot()
        val chatBefore = before.activeSlotId?.let { fixture.controller.providers.editing(fixture.controller.providers.editor(it)).settings }
        val voiceBefore = activity.getSharedPreferences("voice-credentials-v1", android.content.Context.MODE_PRIVATE).all.toMap()
        openProviderTemplate("provider-add-speech")
        awaitUniqueTag("page:添加提供商")
        node("page:认证方式").assertDoesNotExist()
        reveal("provider-name", "添加提供商").assertTextContains("豆包语音")
        reveal("settings-field:Base URL", "添加提供商").assertTextContains("https://openspeech.bytedance.com")
        node("provider-endpoint-select").assertDoesNotExist()
        reveal("settings-field:API Key", "添加提供商").performTextReplacement("synthetic-doubao-key")
        ui.onNodeWithText("测试会合成“你好”，可能产生语音服务用量；不会播放或录音。", useUnmergedTree = true).assertDoesNotExist()
        reveal("model-connection-test", "添加提供商").assertIsEnabled().assertHasClickAction()
        assertEquals(before, fixture.controller.providers.snapshot())
        newProviderSave().assertIsEnabled().performClick()
        awaitUniqueTag("page:豆包语音")
        val after = fixture.controller.providers.snapshot()
        val added = after.providers.single { it.name == "豆包语音" }
        assertTrue(added.enabled)
        assertEquals(before.activeSlotId, after.activeSlotId)
        val editor = fixture.controller.providers.editor(added.slotId)
        val saved = fixture.controller.providers.editing(editor).settings
        assertEquals("synthetic-doubao-key", saved.apiKey)
        assertEquals("seed-tts-2.0", saved.model)
        assertFalse(saved.requestOptions.sessionGateway.enabled)
        assertTrue(saved.customHeaders.isEmpty)
        assertEquals("", saved.requestOptions.customBody)
        selectProviderTab("配置", "豆包语音")
        node("provider-session-gateway").assertDoesNotExist()
        node("model-custom-headers").assertDoesNotExist()
        node("model-body-fields").assertDoesNotExist()
        assertEquals(listOf("seed-tts-2.0", "seed-audio-1.0"),
            fixture.controller.providers.catalogSnapshot(editor).models.map { it.id })
        val originalIdentities = fixture.controller.providers.catalogSnapshot(editor).models.map { it.settings.localIdentity }
        reveal("settings-field:API Key", "豆包语音").performTextReplacement("synthetic-doubao-replacement-key")
        providerSave("豆包语音").assertIsEnabled().performClick()
        awaitControl("replacement speech key saved") {
            fixture.controller.providers.editing(fixture.controller.providers.editor(added.slotId)).settings.apiKey == "synthetic-doubao-replacement-key"
        }
        awaitUniqueTag("page:豆包语音")
        val replaced = fixture.controller.providers.catalogSnapshot(fixture.controller.providers.editor(added.slotId))
        assertEquals(listOf("seed-tts-2.0", "seed-audio-1.0"), replaced.models.map { it.id })
        assertTrue(replaced.models.none { it.settings.localIdentity in originalIdentities })
        val source = app.daiyu.android.ui.screens.settings.SettingsModelSource(activity, fixture.controller.providers)
        assertTrue(source.choices(app.daiyu.android.ui.screens.settings.SettingsModelProtocols).none { it.provider.slotId == added.slotId })
        assertEquals(listOf("seed-tts-2.0"), source.speechChoices().filter { it.connection.provider.slotId == added.slotId }.map { it.model })
        assertTrue(fixture.controller.savedSubAgentProviders().none { it.id == added.slotId })
        try { fixture.controller.providers.activate(after.revision, added.slotId); fail("speech account activated for chat") }
        catch (_: IllegalArgumentException) { }
        assertEquals(after, fixture.controller.providers.snapshot())
        val chatAfter = after.activeSlotId?.let { fixture.controller.providers.editing(fixture.controller.providers.editor(it)).settings }
        assertEquals(chatBefore, chatAfter)
        assertEquals(voiceBefore, activity.getSharedPreferences("voice-credentials-v1", android.content.Context.MODE_PRIVATE).all.toMap())
        assertEquals(0, fixture.opens.get())
    }

    fun testPausingUnsavedDoubaoProviderRetainsDraftWithoutRegistering() {
        openProviderManagement()
        val before = fixture.controller.providers.snapshot()
        openProviderTemplate("provider-add-speech")
        awaitUniqueTag("page:添加提供商")
        reveal("settings-field:API Key", "添加提供商").performTextReplacement("must-not-persist")
        realPauseResume(activity, atPause = {})
        awaitUniqueTag("page:添加提供商")
        reveal("settings-field:API Key", "添加提供商").assertTextContains("must-not-persist")
        assertEquals(before, fixture.controller.providers.snapshot())
        assertEquals(0, fixture.opens.get())
        discardProviderChanges(activity)
        openProviderTemplate("provider-add-speech")
        awaitUniqueTag("page:添加提供商")
        reveal("settings-field:API Key", "添加提供商").assertEditableText("")
        reveal("provider-name", "添加提供商").assertTextContains("豆包语音")
    }

    fun testAnthropicCreationRemainsOnItsDirectEntryAfterPause() {
        openProviderManagement()
        val before = fixture.controller.providers.snapshot()
        openProviderTemplate("provider-add-anthropic")
        fillNew("retained Anthropic")
        realPauseResume(activity)
        awaitUniqueTag("page:添加提供商")
        reveal("settings-field:API Key", "添加提供商").assertIsDisplayed()
        node("settings-field:Anthropic 版本").assertDoesNotExist()
        reveal("provider-name", "添加提供商").assertTextContains("retained Anthropic")
        discardProviderChanges(activity)
        node("page:认证方式").assertDoesNotExist()
        assertEquals(before, fixture.controller.providers.snapshot())
        assertEquals(0, fixture.opens.get())
    }
}
