package app.daiyu.android.ui.screens.settings

import androidx.activity.compose.setContent
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import app.daiyu.android.WiredActivityTestCase
import top.yukonga.miuix.kmp.theme.MiuixTheme

class ProviderSaveValidationTest : WiredActivityTestCase() {
    private var draft by mutableStateOf(ModelSettingsDraftUi())
    private var enabled by mutableStateOf(true)
    private var hostError by mutableStateOf<String?>(null)
    private var saves = 0

    private fun render(onSave: (ModelSettingsDraftUi) -> Unit = { saves++ }) {
        mainThread { activity.setContent { MiuixTheme {
            ModelSettingsScreen(draft, { draft = it; hostError = null }, onSave,
                { error("no catalog") }, {}, errorText = hostError, enabled = enabled,
                providerName = "提供商", showCatalog = false)
        } } }
        awaitModelEditor()
    }

    fun testOrdinaryEndpointRemainsEditableWhenDraftResemblesSpeechService() {
        render()
        val endpoint = reveal("settings-field:Base URL")
        for (value in listOf("https://openspeech.bytedance.com/api/v3/tts/unidirectional",
            "https://openspeech.bytedance.com:8443/?invalid=1", "https://example.invalid/v1")) {
            endpoint.performTextReplacement(value)
            endpoint.assertIsEnabled().assertEditableText(value)
        }
        assertEquals("https://example.invalid/v1", draft.endpoint)
        assertEquals(0, fixture.opens.get())
    }

    fun testDedicatedSpeechEntryKeepsOfficialEndpointFixed() {
        mainThread {
            draft = draft.copy(endpoint = app.daiyu.android.voice.providers.DoubaoSpeech.BASE_URL)
            activity.setContent { MiuixTheme {
                ModelSettingsScreen(draft, { draft = it }, { saves++ }, {}, {},
                    providerName = "豆包语音", showCatalog = false, speechOnly = true)
            } }
        }
        awaitUniqueTag("page:模型设置")
        reveal("settings-field:Base URL").assertIsNotEnabled()
        assertEquals(app.daiyu.android.voice.providers.DoubaoSpeech.BASE_URL, draft.endpoint)
        assertEquals(0, saves)
        assertEquals(0, fixture.opens.get())
    }

    fun testInvalidRowsOnlyShowOneBottomSummaryAfterClickAndNeverSubmit() {
        val headerError = "第 1 项请求头名称不能为空"
        val bodyError = "字段值须为有效 JSON，且不能覆盖系统字段。"
        mainThread {
            draft = draft.copy(protocol = app.daiyu.android.model.ProviderProtocol.MESSAGES,
                headerFieldsValid = false, headerFieldsError = headerError,
                headerFieldRows = listOf(ProviderFieldRow(0, "", "header-canary")),
                bodyFieldsValid = false, bodyFieldsError = bodyError,
                bodyFieldRows = listOf(ProviderFieldRow(0, "temperature", "not-json-canary")))
        }
        render()
        openProviderAdvanced("model-custom-headers")
        node("model-header-value:0").scrollToVisible().assertIsDisplayed()
        providerApply().assertIsNotEnabled()
        ui.onNodeWithText(headerError).assertExists()
        closeProviderAdvanced(apply = false)
        ui.onNodeWithText(headerError).assertDoesNotExist()
        ui.onNodeWithText(bodyError).assertDoesNotExist()
        val save = providerSave("模型设置").assertIsEnabled()
        ui.onNodeWithText(headerError).assertDoesNotExist()
        save.performClick()
        providerSave("模型设置").assertIsDisplayed()
        providerSaveError().assertTextEquals(headerError)
        ui.onAllNodesWithText(headerError).assertCountEquals(1)
        ui.onNodeWithText(bodyError).assertDoesNotExist()
        assertEquals(0, saves)
        assertEquals("header-canary", draft.headerFieldRows!!.single().value)
        assertEquals("not-json-canary", draft.bodyFieldRows!!.single().value)
        assertEquals(0, fixture.opens.get())
    }

    fun testEditingClearsFailedAttemptAndCorrectedHeaderCanSave() {
        val message = "第 1 项请求头名称不能为空"
        mainThread { draft = draft.copy(headerFieldsValid = false, headerFieldsError = message,
            headerFieldRows = listOf(ProviderFieldRow(0, "", ""))) }
        render()
        ui.onNodeWithText(message).assertDoesNotExist()
        providerSave("模型设置").assertIsEnabled().performClick()
        providerSaveError().assertTextEquals(message)
        assertEquals(0, saves)
        openProviderAdvanced("model-custom-headers")
        providerApply().assertIsNotEnabled()
        node("model-header-name:0").scrollToVisible().performTextReplacement("X-Project")
        node("model-header-value:0").scrollToVisible().performTextReplacement("corrected")
        assertFalse(draft.headerFieldsValid)
        closeProviderAdvanced(apply = true)
        ui.onNodeWithText(message).assertDoesNotExist()
        node("model-save-error").assertDoesNotExist()
        providerSave("模型设置").assertIsEnabled().performClick()
        assertEquals(1, saves)
        assertTrue(draft.headerFieldsValid)
        assertEquals("corrected", org.json.JSONObject(draft.customHeaders).getString("x-project"))
        assertEquals(0, fixture.opens.get())
    }

    fun testMalformedOriginalConfigurationIsHiddenUntilSaveAndClearStillWorks() {
        val message = "自定义请求头配置无效，请修正或清除后保存。"
        mainThread { draft = draft.copy(customHeaders = "not-json-secret-canary") }
        render()
        val save = providerSave("模型设置").assertIsEnabled()
        ui.onNodeWithText(message).assertDoesNotExist()
        save.performClick()
        providerSave("模型设置").assertIsDisplayed()
        ui.onNodeWithText(message).assertIsDisplayed()
        assertEquals(0, saves)
        openProviderAdvanced("model-custom-headers")
        ui.onNodeWithText("清除无效配置").performClick()
        closeProviderAdvanced(apply = true)
        providerSave("模型设置")
        ui.onNodeWithText(message).assertDoesNotExist()
        providerSave("模型设置").performClick()
        assertEquals(1, saves)
        assertEquals(0, org.json.JSONObject(draft.customHeaders).length())
        assertEquals(0, fixture.opens.get())
    }

    fun testInvalidGatewayUsesTheSameSaveSummary() {
        mainThread { draft = draft.copy(sessionGateway = draft.sessionGateway.copy(keyField = "model")) }
        render()
        node("provider-session-gateway").assertDoesNotExist()
        ui.onNodeWithText("会话 ID").assertDoesNotExist()
        ui.onNodeWithText("请检查网关字段。").assertDoesNotExist()
        val save = providerSave("模型设置").assertIsEnabled()
        ui.onNodeWithText("请检查网关字段。").assertDoesNotExist()
        save.performClick()
        providerSave("模型设置").assertIsDisplayed()
        ui.onNodeWithText("请检查网关字段。").assertIsDisplayed()
        assertEquals(0, saves)
        assertEquals(0, fixture.opens.get())
    }

    fun testDisabledAndStaleSaveCallbacksCannotCreateErrorsOrSubmit() {
        render()
        val stale = providerSave("模型设置").fetchSemanticsNode().config[RetainedModelSaveAction]
        mainThread { draft = draft.copy(headerFieldsValid = false, headerFieldsError = "请修正请求头") }
        ui.waitForIdle()
        mainThread { stale() }
        ui.onNodeWithText("请修正请求头").assertDoesNotExist()
        val current = providerSave("模型设置").fetchSemanticsNode().config[RetainedModelSaveAction]
        mainThread { enabled = false }
        ui.waitForIdle()
        node("model-save").assertIsNotEnabled()
        mainThread { current() }
        ui.onNodeWithText("请修正请求头").assertDoesNotExist()
        assertEquals(0, saves)
        assertEquals(0, fixture.opens.get())
    }

    fun testHostSaveFailureAppearsOnlyAfterSaveAndClearsOnEdit() {
        val message = "未保存，请检查输入和必要确认。"
        render { saves++; hostError = message }
        providerSave("模型设置").assertIsEnabled()
        ui.onNodeWithText(message).assertDoesNotExist()
        node("model-save").performClick()
        providerSave("模型设置").assertIsDisplayed()
        ui.onNodeWithText(message).assertIsDisplayed()
        val bottom = providerSaveError().assertTextEquals(message).fetchSemanticsNode().boundsInRoot
        val page = node("page:模型设置").fetchSemanticsNode().boundsInRoot
        assertTrue("error is fixed at the bottom", bottom.center.y > page.top + page.height * .75f)
        assertEquals(1, saves)
        reveal("provider-name").performTextReplacement("新提供商")
        providerSave("模型设置")
        ui.onNodeWithText(message).assertDoesNotExist()
        assertEquals(0, fixture.opens.get())
    }
}
