package app.daiyu.android

import androidx.compose.ui.test.*
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.state.ToggleableState

class ResponsesSearchSettingsActivityTest : WiredActivityTestCase() {
    internal override fun createFixture(): RunControlFixture = RunControlFixture(instrumentation.targetContext,
        initialSettings = app.daiyu.android.storage.ModelSettings(
            "https://api.openai.com/v1", "gpt-4o-search-preview", "synthetic-key", false)).also {
        it.settings.modelCatalogSnapshot()
    }

    private fun awaitLocalCatalogReady() {
        reveal("local-model-add", lazyKey = "catalog-state")
        ui.waitUntil(5_000) {
            ui.mainClock.advanceTimeByFrame()
            ui.onAllNodes(hasTestTag("local-model-add") and hasClickAction() and isEnabled())
                .fetchSemanticsNodes(atLeastOneRootRequired = false).size == 1
        }
    }

    private fun openCurrentModelSearchEditor(expandNative: Boolean = true): String {
        selectProviderTab("模型")
        val id = fixture.settings.load().model
        awaitLocalCatalogReady()
        reveal("local-model:$id", lazyKey = "local-model:$id")
        val edit = hasContentDescription("模型设置") and hasClickAction() and
            hasAnyAncestor(hasTestTag("local-model:$id"))
        ui.onNode(edit).assertIsDisplayed().assertIsEnabled().performTouchInput { click(center) }
        awaitUniqueTag("catalog-model-editor")
        awaitNodeWindowFocus(node("catalog-model-editor"))
        awaitDialogEnter(node("catalog-model-editor"))
        if (!expandNative) {
            node("catalog-model-editor").scrollToDescendant(hasTestTag("settings-switch:搜索工具"))
            return id
        }
        node("catalog-model-editor").scrollToDescendant(hasTestTag("catalog-model-search-expand"))
        node("catalog-model-search-expand").assertIsDisplayed().assertIsEnabled()
            .performTouchInput { click(center) }
        awaitUniqueTag("settings-switch:原生搜索")
        node("catalog-model-editor").scrollToDescendant(hasTestTag("settings-switch:原生搜索"))
        return id
    }

    private fun changeSearchDraft(enabled: Boolean, nativeOptionExpected: Boolean = true) {
        val row = hasTestTag("settings-switch:搜索工具") and
            hasAnyAncestor(hasTestTag("catalog-model-editor"))
        val independent = hasTestTag("settings-switch:搜索工具:toggle") and
            hasAnyAncestor(hasTestTag("catalog-model-editor"))
        val switch = if (ui.onAllNodes(independent).fetchSemanticsNodes(
                atLeastOneRootRequired = false).isNotEmpty()) independent else row
        node("catalog-model-editor").scrollToDescendant(switch)
        val before = if (enabled) ToggleableState.Off else ToggleableState.On
        val after = if (enabled) ToggleableState.On else ToggleableState.Off
        ui.onNode(switch).assertIsDisplayed().assertIsEnabled().assert(
            SemanticsMatcher.expectValue(SemanticsProperties.ToggleableState, before))
        ui.onNode(switch).performTouchInput { click(center) }
        val expected = (independent or row) and
            SemanticsMatcher.expectValue(SemanticsProperties.ToggleableState, after)
        ui.waitUntil(5_000) {
            ui.mainClock.advanceTimeByFrame()
            ui.onAllNodes(expected).fetchSemanticsNodes(atLeastOneRootRequired = false).size == 1
        }
        ui.onNode(expected).assertIsDisplayed().assertIsEnabled()
        if (nativeOptionExpected) {
            node("settings-switch:原生搜索").assertIsOn()
            if (enabled) node("settings-switch:原生搜索").assertIsEnabled()
            else node("settings-switch:原生搜索").assertIsNotEnabled()
        } else node("settings-switch:原生搜索").assertDoesNotExist()
    }

    private fun awaitModelSearchEditorClosed() {
        ui.waitUntil(5_000) {
            ui.mainClock.advanceTimeByFrame()
            ui.onAllNodesWithTag("catalog-model-editor")
                .fetchSemanticsNodes(atLeastOneRootRequired = false).isEmpty()
        }
    }

    private fun editCurrentModelSearch(enabled: Boolean, expandNative: Boolean = true) {
        val id = openCurrentModelSearchEditor(expandNative)
        changeSearchDraft(enabled, nativeOptionExpected = expandNative)
        node("dialog-confirm").assertIsDisplayed().assertIsEnabled().performTouchInput { click(center) }
        awaitControl("model search saved") {
            fixture.settings.localModelCatalogSnapshot()?.models?.singleOrNull { it.id == id }
                ?.settings?.requestOptions?.openAiWebSearchEnabled == enabled
        }
        awaitModelSearchEditorClosed()
        awaitLocalCatalogReady()
    }

    fun testSearchIsModelScopedAndProviderConfigurationHasNoSwitch() {
        setDraft("search settings unsent"); openModels()
        node("settings-switch:Provider 托管网页搜索").assertDoesNotExist()
        editCurrentModelSearch(true)
        assertTrue(fixture.settings.loadForRun().requestOptions.openAiWebSearchEnabled)
        assertFalse(fixture.settings.load().requestOptions.openAiWebSearchEnabled)
        selectProviderTab("配置")
        providerSave().assertIsNotEnabled()
        reveal("provider-name").performTextReplacement("Search provider")
        saveModel()
        awaitUniqueTag("page:Search provider")
        reveal("provider-name", "Search provider").performTextReplacement("主模型服务商")
        providerSave("Search provider").assertIsEnabled().performClick()
        awaitModelEditor()
        assertTrue(fixture.settings.loadForRun().requestOptions.openAiWebSearchEnabled)
        backToChat(activity)
        assertDraft("search settings unsent")
        openModels(); openCurrentModelSearchEditor()
        changeSearchDraft(false)
        node("dialog-cancel").assertIsDisplayed().assertIsEnabled().performTouchInput { click(center) }
        awaitModelSearchEditorClosed()
        assertTrue(fixture.settings.loadForRun().requestOptions.openAiWebSearchEnabled)
        assertEquals(0, fixture.opens.get())
    }

    fun testChatModelSearchPersistsWithoutChangingEndpointOrSending() {
        val before = fixture.settings.load()
        openModels()
        chooseProviderProtocol("OpenAI Chat Completions")
        saveModel()
        awaitModelEditor()
        editCurrentModelSearch(true, expandNative = false)
        val current = fixture.settings.loadForRun()
        assertEquals(app.daiyu.android.model.ProviderProtocol.CHAT_COMPLETIONS, current.protocol)
        assertTrue(current.requestOptions.openAiWebSearchEnabled)
        assertFalse(current.requestOptions.nativeSearchEnabled(current.protocol, current.model, current.endpoint))
        assertEquals(before.endpoint, fixture.settings.load().endpoint)
        editCurrentModelSearch(false, expandNative = false)
        assertFalse(fixture.settings.loadForRun().requestOptions.openAiWebSearchEnabled)
        openCurrentModelSearchEditor(expandNative = false)
        node("catalog-model-search-expand").assertDoesNotExist()
        node("settings-switch:原生搜索").assertDoesNotExist()
        node("dialog-cancel").performClick()
        awaitModelSearchEditorClosed()
        assertEquals(before.endpoint, fixture.settings.load().endpoint)
        assertEquals(0, fixture.opens.get())
    }

    fun testSaveErrorIsCenteredAndDoesNotEscapeConfigurationOrSurviveReopening() {
        val before = fixture.settings.load()
        openModels()
        modelField("API Key").performTextReplacement("")
        saveModel()
        val error = providerSaveError()
        val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
        error.performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult) {
            assertTrue(it(layouts))
        }
        assertEquals(androidx.compose.ui.text.style.TextAlign.Center, layouts.single().layoutInput.style.textAlign)
        val pageBounds = node("page:主模型服务商").fetchSemanticsNode().boundsInRoot
        val errorBounds = error.fetchSemanticsNode().boundsInRoot
        assertEquals(pageBounds.center.x, errorBounds.center.x, 1f)
        assertEquals(before, fixture.settings.load())
        assertTrue("error stays near the bottom", errorBounds.center.y > pageBounds.top + pageBounds.height * .75f)
        reveal("settings-radio:模型").performClick()
        awaitUniqueTag("dialog-confirm")
        ui.onNodeWithText("先保存连接配置？").assertExists()
        node("dialog-confirm").performClick()
        providerSaveError().assertTextEquals("未保存，请检查输入和必要确认。")
        node("settings-radio:配置").assertIsSelected()
        discardProviderChanges(activity)
        reveal("provider-open-primary", "模型提供商").assertIsEnabled()
        ui.onNodeWithText("未保存，请检查输入和必要确认。").assertDoesNotExist()
        node("provider-open-primary").performClick()
        awaitModelEditor()
        providerSave().assertIsNotEnabled()
        node("model-save-error").assertDoesNotExist()
        modelField("API Key").assert(SemanticsMatcher.keyIsDefined(
            androidx.compose.ui.semantics.SemanticsProperties.Password))
        reveal("settings-secret-visibility:API Key").performClick()
        modelField("API Key").assertEditableText(before.apiKey).performTextReplacement("")
        saveModel()
        providerSaveError()
        modelField("API Key").performTextReplacement(before.apiKey)
        providerSave().assertIsNotEnabled()
        selectProviderTab("模型")
        node("model-save-error").assertDoesNotExist()
        node("model-save").assertDoesNotExist()
        selectProviderTab("配置")
        node("model-save-error").assertDoesNotExist()
        assertEquals(before, fixture.settings.load())
        assertEquals(0, fixture.opens.get())
    }

    fun testNewProviderValidationErrorDoesNotEscapeIntoAuthenticationOrDirectory() {
        openProviderManagement()
        val before = fixture.controller.providers.snapshot()
        openProviderTemplate()
        node("provider-auth-api-key").assertIsEnabled().performClick()
        awaitUniqueTag("page:添加提供商")
        newProviderSave().assertIsEnabled().performClick()
        providerSaveError().assertTextEquals("未保存，请检查名称、连接配置及密钥。")
        mainThread { activity.onBackPressedDispatcher.onBackPressed() }
        awaitUniqueTag("provider-management")
        openProviderTemplate()
        ui.onNodeWithText("未保存，请检查名称、连接配置及密钥。").assertDoesNotExist()
        node("provider-auth-api-key").assertIsEnabled().performClick()
        awaitUniqueTag("page:添加提供商")
        newProviderSave().assertIsEnabled().assertIsDisplayed()
        node("model-save-error").assertDoesNotExist()
        mainThread { activity.onBackPressedDispatcher.onBackPressed() }
        awaitUniqueTag("provider-management")
        ui.onNodeWithText("未保存，请检查名称、连接配置及密钥。").assertDoesNotExist()
        assertEquals(before, fixture.controller.providers.snapshot())
        assertEquals(0, fixture.opens.get())
    }
}
