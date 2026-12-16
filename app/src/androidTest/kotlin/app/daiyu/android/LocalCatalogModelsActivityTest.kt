package app.daiyu.android

import android.content.ContextWrapper
import androidx.activity.compose.setContent
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import app.daiyu.android.ui.app.DaiyuPalette
import app.daiyu.android.ui.icons.ModelBrandIdentity
import app.daiyu.android.ui.screens.settings.ModelSettingsDraftUi
import app.daiyu.android.ui.screens.settings.ProviderBalanceFields
import app.daiyu.android.data.model.AppearanceSettings
import app.daiyu.android.data.model.AppearanceThemeMode
import app.daiyu.android.ui.app.AgentAppTheme
import app.daiyu.android.ui.screens.settings.ProviderDirectoryPage
import app.daiyu.android.ui.screens.settings.ProviderSettingsTheme
import app.daiyu.android.storage.ProviderRegistrySnapshot
import app.daiyu.android.storage.RegisteredProvider
import app.daiyu.android.ui.screens.settings.ProviderCardSummary
import app.daiyu.android.ui.screens.settings.ProviderModelCaption
import app.daiyu.android.ui.screens.settings.brandFor
import app.daiyu.android.model.ProviderProtocol
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.state.ToggleableState
import app.daiyu.android.model.catalog.CatalogCommitResult
import app.daiyu.android.model.catalog.CatalogModelParameters
import app.daiyu.android.model.catalog.ModelCatalogService
import app.daiyu.android.model.catalog.RemoteModelFetcher
import app.daiyu.android.model.catalog.SavedCatalogModel
import java.io.File
import java.util.UUID

class LocalCatalogModelsActivityTest : WiredActivityTestCase() {
    private var directory: File? = null
    internal override fun createFixture(): RunControlFixture {
        val root = File(instrumentation.targetContext.cacheDir, "local-models-${UUID.randomUUID()}").apply { check(mkdirs()) }
        directory = root
        return RunControlFixture(object : ContextWrapper(instrumentation.targetContext) { override fun getFilesDir() = root })
    }
    override fun cleanupFixture() {
        try { super.cleanupFixture() } finally { directory?.deleteRecursively(); directory = null }
    }
    private fun openLocalModelTab() {
        selectProviderTab("模型")
        awaitUniqueTag("local-model-add")
        ui.waitUntil(5_000) { ui.onAllNodes(hasTestTag("local-model-add") and isEnabled()).fetchSemanticsNodes().size == 1 }
        reveal("local-model:extra-local").assertExists()
    }
    private fun openLocalModels() {
        val snapshot = fixture.settings.modelCatalogSnapshot()
        if (snapshot.models.none { it.id == "extra-local" }) assertEquals(CatalogCommitResult.COMMITTED,
            fixture.settings.modelCatalog.compareAndAppend(snapshot.providerIdentity, snapshot.revision,
                listOf(SavedCatalogModel("extra-local", "Extra local model",
                    CatalogModelParameters(requestOptions = app.daiyu.android.model.ProviderRequestOptions(openAiWebSearchEnabled = false))))) { false })
        fixture.controller.modelCatalog = ModelCatalogService({ error("local edits must not load credentials for remote fetching") },
            RemoteModelFetcher { error("local edits must not fetch models") })
        openModels()
        openLocalModelTab()
    }
    fun testModelManagementShowsBrandForTextAndImageIdsEvenWithAliases() {
        val snapshot = fixture.settings.modelCatalogSnapshot()
        val ids = listOf("gpt-6.2-astra", "gpt-6.2-sol", "gpt-6.1-sol", "gpt-6.3-astra",
            "gpt-image-2", "gpt-image-2.6-flare", "gpt-image-2.6-sunburst")
        val models = (ids + "deepseek-chat").map { id ->
            SavedCatalogModel(id, if (id == "gpt-image-2") "绘图" else id, CatalogModelParameters())
        }
        assertEquals(CatalogCommitResult.COMMITTED, fixture.settings.modelCatalog.compareAndAppend(
            snapshot.providerIdentity, snapshot.revision, models) { false })
        openModels()
        selectProviderTab("模型")
        awaitUniqueTag("local-model-add")
        for (model in models) {
            reveal("local-model:${model.id}", lazyKey = "local-model:${model.id}").assert(hasText(model.displayName))
            val expected = if (model.id in ids) "OPENAI" else "DEEPSEEK"
            ui.onNodeWithTag("local-model-brand:${model.id}", useUnmergedTree = true)
                .assertIsDisplayed().assert(SemanticsMatcher.expectValue(ModelBrandIdentity, expected))
        }
        assertEquals(0, fixture.opens.get())
    }

    fun testCustomHeroArtworkAndEnabledSwitchPixelsAcrossThemes() {
        val row = RegisteredProvider("primary", "开车", true)
        val summary = ProviderCardSummary("https://fixture.invalid", ProviderProtocol.RESPONSES, 1,
            mapOf("gpt-5" to "通用"), ProviderModelCaption("通用", 400000, "gpt-5"))
        for (mode in listOf(AppearanceThemeMode.LIGHT, AppearanceThemeMode.DARK)) {
            val active = mutableStateOf(true)
            mainThread { activity.setContent {
                val state = ProviderRegistrySnapshot(1L, listOf(row.copy(enabled = active.value)), row.slotId)
                AgentAppTheme(AppearanceSettings(themeMode = mode), applyInterfaceScale = false) {
                    ProviderSettingsTheme {
                        ProviderDirectoryPage(state, mapOf(row.slotId to summary), "", {}, true, null,
                            {}, {}, {}, {}, {}, currentProviderSlotId = row.slotId, onToggle = { active.value = !it.enabled })
                    }
                }
            } }
            awaitUniqueTag("provider-current-card")
            val artwork = captureScreenNode(node("provider-art:openai")).toPixelMap()
            var textured = 0
            for (x in 0 until artwork.width step 3) {
                val base = artwork[x, 0]
                for (y in 0 until artwork.height step 3) {
                    val pixel = artwork[x, y]
                    if (kotlin.math.abs(pixel.green - base.green) > .08f) textured++
                }
            }
            assertTrue("$mode: expected illustration, not flat gradient", textured > 10)
            val pixels = captureScreenNode(node("provider-toggle-primary").assertIsOn()).toPixelMap()
            val track = pixels[pixels.width / 4, pixels.height / 2]
            val thumb = pixels[pixels.width * 3 / 4, pixels.height / 2]
            val palette = if (mode == AppearanceThemeMode.DARK) DaiyuPalette.dark else DaiyuPalette.light
            fun checkColor(part: String, expected: Color, actual: Color) {
                assertTrue("$mode $part: expected $expected, got $actual",
                    kotlin.math.abs(expected.red - actual.red) < .016f &&
                    kotlin.math.abs(expected.green - actual.green) < .016f &&
                    kotlin.math.abs(expected.blue - actual.blue) < .016f)
            }
            checkColor("checked track", Color(0xFF82728F), track)
            checkColor("checked thumb", palette.onPrimary, thumb)
            node("provider-toggle-primary").performClick()
            val off = captureScreenNode(node("provider-toggle-primary").assertIsOff()).toPixelMap()
            checkColor("unchecked thumb", palette.onSurfaceVariantSummary, off[off.width / 4, off.height / 2])
            checkColor("unchecked track", palette.surface, off[off.width * 3 / 4, off.height / 2])
        }
    }

    fun testBalanceSwitchDirectlyRevealsPresetWithoutDisclosure() {
        val draft = mutableStateOf(ModelSettingsDraftUi())
        mainThread { activity.setContent {
            AgentAppTheme(AppearanceSettings(), false) {
                ProviderSettingsTheme {
                    ProviderBalanceFields(draft.value, true, { draft.value = it })
                }
            }
        } }
        awaitUniqueTag("settings-switch:余额")
        node("provider-balance-preset").assertDoesNotExist()
        node("settings-switch:余额").assertIsOff().performClick()
        awaitUniqueTag("provider-balance-preset")
        node("provider-balance-expand").assertDoesNotExist()
        node("provider-balance-preset").assertIsDisplayed().assertHasNoClickAction()
        node("provider-balance-preset:new_api").assertHasClickAction().performClick().assertIsSelected()
        node("provider-balance-token").assertIsDisplayed()
        node("settings-switch:余额").assertIsOn().performClick()
        node("provider-balance-preset").assertDoesNotExist()
    }

    fun testProviderAliasUsesRealModelIdAndDoesNotGuessMixedCatalogs() {
        val custom = ProviderCardSummary("https://fixture.invalid/v1", ProviderProtocol.RESPONSES, 2,
            mapOf("gpt-5" to "通用", "mimo-v2.5-tts" to "朗读"))
        assertNull(custom.brandFor("开车"))
        val gpt = ProviderModelCaption("gpt-5", 400000).copy(name = "通用")
        assertEquals("openai", custom.copy(current = gpt).brandFor("开车")?.id)
        val speech = ProviderModelCaption("mimo-v2.5-tts", null).copy(name = "朗读")
        assertEquals("xiaomimimo", custom.copy(current = speech).brandFor("开车")?.id)
    }

    fun testProviderAddSheetAuthAndFirstSaveOpenModelsWithoutChangingChat() {
        openProviderManagement()
        val before = fixture.controller.providers.snapshot()
        val binding = fixture.database.modelBinding(null)
        node("provider-current-card").assertIsDisplayed()
        node("provider-toggle-primary").assertIsOn()
        node("provider-add").assertDoesNotExist()
        node("provider-gallery").assertDoesNotExist()
        node("provider-library-add").assertIsEnabled().performClick()
        awaitUniqueTag("provider-add")
        node("chat-selection-sheet").assertIsDisplayed()
        node("provider-add").performClick()
        awaitUniqueTag("provider-auth-api-key")
        node("page:认证方式").assertDoesNotExist()
        node("provider-auth-oauth").assertHasClickAction()
        node("provider-auth-api-key").performClick()
        awaitUniqueTag("page:添加提供商")
        selectProviderTab("模型", "添加提供商")
        ui.onNodeWithText("返回配置").performClick()
        awaitUniqueTag("model-save")
        reveal("provider-name", "添加提供商").performTextReplacement("V4 fixture")
        reveal("settings-field:Base URL", "添加提供商").performTextReplacement("https://fixture.invalid/v1")
        reveal("settings-field:API Key", "添加提供商").performTextReplacement("synthetic-test-only")
        dismissIme()
        assertEquals(before, fixture.controller.providers.snapshot())
        newProviderSave().assertIsEnabled().performClick()
        awaitUniqueTag("page:V4 fixture")
        awaitUniqueTag("local-model-add")
        node("settings-radio:模型").assertIsSelected()
        val after = fixture.controller.providers.snapshot()
        assertEquals(before.providers.size + 1, after.providers.size)
        assertTrue(after.providers.single { it.name == "V4 fixture" }.enabled)
        assertEquals(before.activeSlotId, after.activeSlotId)
        assertEquals(binding, fixture.database.modelBinding(null))
        assertEquals(0, fixture.opens.get())
    }

    fun testRowEditsModelWithoutChangingConversationBinding() {
        openLocalModels()
        val saved = fixture.settings.load()
        val before = checkNotNull(fixture.settings.localModelCatalogSnapshot())
        val extra = before.models.single { it.id == "extra-local" }
        val registry = fixture.controller.providers.snapshot()
        val binding = fixture.database.modelBinding(null)
        // Provider detail exposes the total through selection, not a list section title.
        node("local-model-manage").assertIsEnabled().performClick()
        awaitUniqueTag("local-model-select-all")
        node("local-model-select-all").assertIsEnabled().performClick()
        node("local-model-count-title").assertTextEquals("已选择 ${before.models.size} 项")
        node("local-model-cancel-selection").performClick()
        awaitUniqueTag("local-model-manage")
        reveal("local-model:extra-local").assertIsEnabled().performClick()
        awaitUniqueTag("catalog-model-editor")
        assertEquals(binding, fixture.database.modelBinding(null))
        assertEquals(saved, fixture.settings.load())
        assertEquals(before, fixture.settings.localModelCatalogSnapshot())
        assertEquals(registry, fixture.controller.providers.snapshot())
        node("settings-field:展示名称").performTextReplacement("Edited from row")
        node("dialog-confirm").assertIsEnabled().performClick()
        awaitControl("edited model without switching") {
            fixture.settings.localModelCatalogSnapshot()?.models?.singleOrNull {
                it.settings.localIdentity == extra.settings.localIdentity
            }?.displayName == "Edited from row"
        }
        assertEquals(binding, fixture.database.modelBinding(null))
        assertEquals(0, fixture.opens.get())
    }

    fun testNameAndSettingsButtonBothEditWithoutSelection() {
        setDraft("model management stays unsent")
        openLocalModels()
        val saved = fixture.settings.load()
        val before = checkNotNull(fixture.settings.localModelCatalogSnapshot())
        val messages = fixture.database.exportBackup()
        val binding = fixture.database.modelBinding(null)
        val tag = "local-model:extra-local"
        reveal(tag)
        ui.onNode(hasText("Extra local model") and hasAnyAncestor(hasTestTag(tag)), useUnmergedTree = true)
            .performTouchInput { click(center) }
        awaitUniqueTag("catalog-model-editor")
        ui.onNodeWithText("切换当前模型？").assertDoesNotExist()
        node("settings-field:展示名称").assertEditableText("Extra local model")
        assertEquals(binding, fixture.database.modelBinding(null))
        node("dialog-cancel").performClick()
        ui.waitUntil(5_000) { ui.onAllNodesWithTag("dialog-cancel").fetchSemanticsNodes().isEmpty() }
        assertEquals(binding, fixture.database.modelBinding(null))
        node("catalog-model-editor").assertDoesNotExist()
        val editTag = "local-model-rename:extra-local"
        reveal(editTag)
        ui.onNodeWithTag(editTag, useUnmergedTree = true).assertHasClickAction().performClick()
        node("catalog-model-editor").assertExists()
        node("settings-field:展示名称").assertEditableText("Extra local model")
        node("dialog-cancel").performClick()
        assertEquals(saved, fixture.settings.load())
        assertEquals(before, fixture.settings.localModelCatalogSnapshot())
        assertEquals(messages, fixture.database.exportBackup())
        assertEquals(0, fixture.opens.get())
        assertNull(fixture.controller.active)
        backToPage(activity, "page:模型提供商")
        backToPage(activity, "page:设置")
        backToChat(activity)
        assertDraft("model management stays unsent")
    }

    private fun awaitCatalogAfterSave() {
        ui.waitUntil(5_000) {
            ui.mainClock.advanceTimeByFrame()
            ui.onAllNodesWithTag("catalog-model-editor").fetchSemanticsNodes().isEmpty() &&
                ui.onAllNodes(hasTestTag("local-model-manage") and isEnabled()).fetchSemanticsNodes().size == 1
        }
    }

    private fun editorSwitchTag(tag: String): String = if (ui.onAllNodesWithTag("$tag:toggle")
        .fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()) "$tag:toggle" else tag

    private fun editorSwitch(tag: String) = ui.onNode(
        hasTestTag(editorSwitchTag(tag)) and hasAnyAncestor(hasTestTag("catalog-model-editor")))

    private fun awaitEditorSwitch(tag: String, on: Boolean) {
        ui.waitUntil(5_000) {
            ui.mainClock.advanceTimeByFrame()
            val expected = hasTestTag(editorSwitchTag(tag)) and hasAnyAncestor(hasTestTag("catalog-model-editor")) and
                SemanticsMatcher.expectValue(SemanticsProperties.ToggleableState,
                    if (on) ToggleableState.On else ToggleableState.Off)
            ui.onAllNodes(expected).fetchSemanticsNodes(atLeastOneRootRequired = false).size == 1
        }
        if (on) editorSwitch(tag).assertIsOn() else editorSwitch(tag).assertIsOff()
    }

    fun testModelBadgesUseExplicitNamesAndKeepOnlyTheCurrentModelCheck() {
        openLocalModels()
        val current = fixture.settings.load().model
        node("local-model-search").performTextReplacement("extra-local")
        dismissIme()
        reveal("local-model:extra-local").assert(hasText("Extra local model")).assert(hasText("extra-local"))
        ui.onNodeWithText("上下文未知").assertDoesNotExist()
        ui.onNodeWithText("支持视觉").assertDoesNotExist()
        ui.onNodeWithText("搜索工具").assertDoesNotExist()
        ui.onNodeWithText("原生搜索").assertDoesNotExist()
        ui.onNodeWithContentDescription("当前模型").assertDoesNotExist()
        for (old in listOf("当前", "推理", "视觉", "搜索"))
            ui.onNodeWithText(old).assertDoesNotExist()

        reveal("local-model-rename:extra-local").performClick()
        awaitUniqueTag("catalog-model-editor")
        awaitDialogEnter(node("catalog-model-editor"))
        awaitNodeWindowFocus(node("catalog-model-editor"))
        node("settings-field:上下文窗口").performTextReplacement("8")
        dismissIme()
        node("catalog-model-editor").scrollToDescendant(hasTestTag("settings-switch:支持视觉"))
        awaitEditorSwitch("settings-switch:支持视觉", true)
        editorSwitch("settings-switch:支持视觉").performClick()
        awaitEditorSwitch("settings-switch:支持视觉", false)
        node("catalog-model-editor").scrollToDescendant(hasTestTag("settings-switch:搜索工具"))
        awaitEditorSwitch("settings-switch:搜索工具", false)
        editorSwitch("settings-switch:搜索工具").performClick()
        awaitEditorSwitch("settings-switch:搜索工具", true)
        node("dialog-confirm").performClick()
        awaitControl("badge configuration saved") {
            fixture.settings.localModelCatalogSnapshot()!!.models.single { it.id == "extra-local" }
                .settings.let { it.contextWindowOverride == 8000 && it.visionOverride == false &&
                    it.requestOptions.openAiWebSearchEnabled }
        }
        awaitCatalogAfterSave()
        reveal("local-model:extra-local").assert(hasText("8K"))
        ui.onNodeWithText("支持视觉").assertDoesNotExist()
        ui.onNodeWithText("搜索工具").assertDoesNotExist()
        ui.onNodeWithText("原生搜索").assertDoesNotExist()
        reveal("local-model-rename:extra-local").performClick()
        awaitUniqueTag("catalog-model-editor")
        awaitDialogEnter(node("catalog-model-editor"))
        node("catalog-model-editor").scrollToDescendant(hasTestTag("catalog-model-search-expand"))
        node("catalog-model-search-expand").performClick()
        node("catalog-model-editor").scrollToDescendant(hasTestTag("settings-switch:原生搜索"))
        node("settings-switch:原生搜索").assertIsOn().performClick().assertIsOff()
        editorSwitch("settings-switch:搜索工具").assertIsOn()
        node("dialog-confirm").performClick()
        awaitControl("explicit search tool badge saved") {
            fixture.settings.localModelCatalogSnapshot()!!.models.single { it.id == "extra-local" }
                .settings.requestOptions.let { it.openAiWebSearchEnabled && !it.preferNativeSearch }
        }
        awaitCatalogAfterSave()
        reveal("local-model:extra-local")
        ui.onNodeWithText("搜索工具").assertDoesNotExist()
        ui.onNodeWithText("原生搜索").assertDoesNotExist()
        reveal("local-model-rename:extra-local").performClick()
        awaitUniqueTag("catalog-model-editor")
        awaitDialogEnter(node("catalog-model-editor"))
        editorSwitch("settings-switch:搜索工具").assertIsOn()
        node("catalog-model-editor").scrollToDescendant(hasTestTag("catalog-model-search-expand"))
        node("catalog-model-search-expand").performClick()
        node("catalog-model-editor").scrollToDescendant(hasTestTag("settings-switch:原生搜索"))
        node("settings-switch:原生搜索").assertIsOff()
        node("dialog-cancel").performClick()
        ui.waitUntil(5_000) { ui.onAllNodesWithTag("catalog-model-editor").fetchSemanticsNodes().isEmpty() }
        node("local-model-search").performTextReplacement(current)
        dismissIme()
        reveal("local-model:$current").assert(hasText("当前"))
        ui.onNodeWithText("当前").assertExists()
        for (old in listOf("推理", "视觉", "搜索"))
            ui.onNodeWithText(old).assertDoesNotExist()
        assertEquals(current, fixture.settings.load().model)
        assertEquals(0, fixture.opens.get())
    }

    private fun selectContextUnit(from: String, to: String) {
        val unit = node("catalog-model-context-unit")
        awaitDialogTouchReady(unit)
        unit.assertContentDescriptionEquals("切换上下文窗口单位").assertTextEquals(from).performClick()
        awaitUniqueTag("chat-selection-sheet")
        awaitDialogTouchReady(node("chat-selection-sheet"))
        ui.onNodeWithText("上下文单位").assertIsDisplayed()
        fun option(label: String) = ui.onNode(hasText(label) and hasAnyAncestor(hasTestTag("chat-selection-sheet")))
        option(from).assertIsSelected()
        option(to).assertIsNotSelected().scrollToVisible().assertIsDisplayed().performClick()
        node("chat-selection-sheet").assertDoesNotExist()
        awaitNodeWindowFocus(unit)
        unit.assertTextEquals(to)
    }

    fun testContextUnitsPersistExactMillionTokensAndReopenInM() {
        openLocalModels()
        val settings = fixture.settings.load()
        reveal("local-model-rename:extra-local").performClick()
        awaitUniqueTag("catalog-model-editor")
        selectContextUnit("K", "M")
        node("settings-field:上下文窗口").performTextReplacement("1.5")
        node("settings-field:上下文窗口").assertEditableText("1.5")
        node("dialog-confirm").assertIsEnabled().performClick()
        ui.waitUntil(5_000) {
            ui.mainClock.advanceTimeByFrame()
            ui.onAllNodesWithTag("catalog-model-editor").fetchSemanticsNodes().isEmpty()
        }
        awaitControl("million-token window saved") {
            fixture.settings.localModelCatalogSnapshot()!!.models.single { it.id == "extra-local" }
                .settings.contextWindowOverride == 1500000
        }
        reveal("local-model-rename:extra-local").performClick()
        awaitUniqueTag("catalog-model-editor")
        node("settings-field:上下文窗口").assertEditableText("1.5")
        selectContextUnit("M", "K")
        node("settings-field:上下文窗口").assertEditableText("1500")
        node("dialog-confirm").assertIsEnabled().performClick()
        ui.waitUntil(5_000) {
            ui.mainClock.advanceTimeByFrame()
            ui.onAllNodesWithTag("catalog-model-editor").fetchSemanticsNodes().isEmpty()
        }
        assertEquals(1500000, fixture.settings.localModelCatalogSnapshot()!!.models.single { it.id == "extra-local" }
            .settings.contextWindowOverride)
        assertEquals(settings, fixture.settings.load())
        assertEquals(0, fixture.opens.get())
    }

    private fun discardEditorChanges() {
        node("dialog-cancel").assertContentDescriptionEquals("取消").performClick()
        ui.waitUntil(5_000) {
            ui.mainClock.advanceTimeByFrame()
            ui.onAllNodesWithText("放弃本次编辑？").fetchSemanticsNodes().size == 1
        }
        node("catalog-model-dialog").assertDoesNotExist()
        val discard = node("dialog-confirm").assertTextEquals("放弃")
        awaitNodeTouchReady(discard)
        discard.performClick()
        ui.waitUntil(5_000) { ui.onAllNodesWithTag("dialog-confirm").fetchSemanticsNodes().isEmpty() }
        node("catalog-model-editor").assertDoesNotExist()
    }

    fun testCustomModelDialogMatchesFieldsAndSavesOnlyAnExplicitValidModel() {
        openLocalModels()
        val saved = fixture.settings.load()
        val before = fixture.settings.localModelCatalogSnapshot()!!
        reveal("local-model-add").performClick()
        awaitUniqueTag("catalog-model-editor")
        awaitDialogEnter(node("catalog-model-editor"))
        ui.onNodeWithText("添加模型").assertIsDisplayed()
        node("settings-field:展示名称").assertEditableText("")
        ui.onNodeWithText("使用模型 ID", useUnmergedTree = true).assertIsDisplayed()
        node("dialog-confirm").assertIsNotEnabled()
        node("settings-field:Model ID").performTextReplacement("invalid id")
        node("dialog-confirm").assertIsNotEnabled()
        node("settings-field:Model ID").performTextReplacement("custom-model")
        node("settings-field:上下文窗口").performTextReplacement("8.192")
        dismissIme()
        node("settings-switch:支持推理").assertDoesNotExist()
        node("catalog-model-editor").scrollToDescendant(hasTestTag("settings-switch:支持视觉"))
        node("settings-switch:支持视觉").assertIsOn()
        node("catalog-model-editor").scrollToDescendant(hasTestTag("settings-switch:搜索工具"))
        awaitEditorSwitch("settings-switch:搜索工具", true)
        node("catalog-model-auto").assertDoesNotExist()
        assertEquals(before, fixture.settings.localModelCatalogSnapshot())
        node("dialog-confirm").assertIsEnabled().performClick()
        awaitControl("custom record saved") {
            fixture.settings.localModelCatalogSnapshot()!!.models.any { it.id == "custom-model" }
        }
        val record = fixture.settings.localModelCatalogSnapshot()!!.models.single { it.id == "custom-model" }
        assertEquals("custom-model", record.displayName)
        assertEquals(8192, record.settings.contextWindowOverride)
        assertEquals(true, record.settings.reasoningOverride)
        assertEquals(true, record.settings.visionOverride)
        assertTrue(record.settings.requestOptions.openAiWebSearchEnabled)
        assertTrue(record.settings.requestOptions.preferNativeSearch)
        assertEquals(saved, fixture.settings.load())
        assertEquals(0, fixture.opens.get())
        awaitCatalogAfterSave()
        reveal("local-model-add").assertIsEnabled().performClick()
        node("settings-field:Model ID").performTextReplacement("cancelled-model")
        node("dialog-confirm").assertIsEnabled()
        discardEditorChanges()
        assertFalse(fixture.settings.localModelCatalogSnapshot()!!.models.any { it.id == "cancelled-model" })
    }

    private fun editorDeleteAction(id: String) = node("local-model-delete:$id")
        .assert(hasAnyAncestor(hasTestTag("catalog-model-actions")))
        .assertContentDescriptionEquals("删除模型").assertIsDisplayed().assertIsEnabled()

    private fun requestExtraDeletion() {
        editorDeleteAction("extra-local").performClick()
        awaitUniqueTag("delete-confirm-dialog")
        awaitNodeWindowFocus(node("delete-confirm-dialog"))
        node("delete-confirm-title").assertTextEquals("删除这个本地模型？")
        node("catalog-model-editor").assertDoesNotExist()
    }

    fun testProductionEntryRenamesAndDeletesOnlyTheNonCurrentCatalogRecord() {
        setDraft("local model edits remain unsent")
        val saved = fixture.settings.load(); val before = fixture.database.exportBackup()
        openLocalModels()
        val current = checkNotNull(fixture.settings.localModelCatalogSnapshot()).models.single { it.id == saved.model }
        val extra = checkNotNull(fixture.settings.localModelCatalogSnapshot()).models.single { it.id == "extra-local" }
        reveal("local-model-rename:${saved.model}").performClick()
        awaitUniqueTag("catalog-model-editor")
        awaitDialogEnter(node("catalog-model-editor"))
        editorDeleteAction(saved.model)
        node("dialog-confirm").assertIsNotEnabled()
        node("dialog-cancel").performClick()
        reveal("local-model-rename:extra-local").performClick()
        node("settings-field:展示名称").performTextReplacement("Renamed local model")
        node("dialog-confirm").performClick()
        awaitCatalogAfterSave()
        awaitControl("local rename completed") { !fixture.controller.dataBusy }
        reveal("local-model-add").assertIsEnabled()
        val renamedRow = reveal("local-model:extra-local")
        val expectedRenamed = extra.copy(displayName = "Renamed local model",
            settings = extra.settings.copy(reasoningOverride = true, visionOverride = true))
        ui.waitUntil(5_000) {
            ui.mainClock.advanceTimeByFrame()
            fixture.settings.localModelCatalogSnapshot()?.models
                ?.singleOrNull { it.id == extra.id } == expectedRenamed &&
                ui.onAllNodes(hasTestTag("local-model:extra-local") and
                hasAnyAncestor(hasTestTag("page:主模型服务商")) and
                hasText("Renamed local model")).fetchSemanticsNodes().size == 1
        }
        renamedRow.assert(hasText("Renamed local model"))
        val renamed = checkNotNull(fixture.settings.localModelCatalogSnapshot())
        assertEquals(expectedRenamed, renamed.models.single { it.id == extra.id })
        assertEquals(current, renamed.models.single { it.id == current.id })
        reveal("local-model-rename:extra-local").performClick()
        awaitUniqueTag("catalog-model-editor")
        awaitDialogEnter(node("catalog-model-editor"))
        awaitNodeTouchReady(node("local-model-delete:extra-local"))
        requestExtraDeletion()
        awaitUniqueTag("dialog-confirm")
        awaitNodeTouchReady(node("dialog-confirm"))
        node("dialog-confirm").performClick()
        awaitVisualIdle()
        awaitControl("local delete completed") { !fixture.controller.dataBusy }
        ui.waitUntil(5_000) {
            ui.mainClock.advanceTimeByFrame()
            ui.onAllNodesWithTag("local-model:extra-local").fetchSemanticsNodes().isEmpty()
        }
        assertEquals(listOf(current), checkNotNull(fixture.settings.localModelCatalogSnapshot()).models)
        assertEquals(saved, fixture.settings.load()); assertEquals(before, fixture.database.exportBackup())
        assertEquals(0, fixture.opens.get()); assertNull(fixture.controller.active)
        backToPage(activity, "page:模型提供商")
        node("page:主模型服务商").assertDoesNotExist()
        backToPage(activity, "page:设置")
        backToChat(activity)
        assertDraft("local model edits remain unsent")
    }
    fun testInvalidRenameAndCancelledDeletionNeverMutateTheCatalog() {
        openLocalModels()
        val before = fixture.settings.localModelCatalogSnapshot(); val saved = fixture.settings.load()
        reveal("local-model-rename:extra-local").performClick()
        awaitUniqueTag("catalog-model-editor")
        node("dialog-confirm").assertIsNotEnabled()
        // Whitespace falls back to the model ID. Internal control characters remain invalid.
        node("settings-field:展示名称").performTextReplacement(" ")
        node("dialog-confirm").assertIsEnabled()
        assertEquals(before, fixture.settings.localModelCatalogSnapshot())
        for (value in listOf("bad\u007Fname", "x".repeat(201))) {
            node("settings-field:展示名称").performTextReplacement(value)
            node("dialog-confirm").assertIsNotEnabled()
            node("catalog-model-editor").scrollToDescendant(hasTestTag("settings-field:展示名称"))
            node("settings-field:展示名称").assertEditableText(value)
            assertEquals(before, fixture.settings.localModelCatalogSnapshot())
        }
        discardEditorChanges()
        reveal("local-model-rename:extra-local").performClick()
        awaitUniqueTag("catalog-model-editor")
        awaitDialogEnter(node("catalog-model-editor"))
        awaitNodeTouchReady(node("local-model-delete:extra-local"))
        requestExtraDeletion()
        ui.waitUntil(5_000) { ui.onAllNodesWithText("删除这个本地模型？").fetchSemanticsNodes().size == 1 }
        awaitUniqueTag("dialog-cancel")
        awaitNodeTouchReady(node("dialog-cancel"))
        node("dialog-cancel").performClick()
        ui.waitUntil(5_000) { ui.onAllNodesWithText("删除这个本地模型？").fetchSemanticsNodes().isEmpty() }
        awaitUniqueTag("catalog-model-editor")
        node("settings-field:展示名称").assertEditableText("Extra local model")
        node("dialog-confirm").assertIsNotEnabled()
        node("dialog-cancel").performClick()
        node("catalog-model-editor").assertDoesNotExist()
        assertEquals(before, fixture.settings.localModelCatalogSnapshot()); assertEquals(saved, fixture.settings.load())
        assertEquals(0, fixture.opens.get())
    }
    fun testCancelledEditorCallbacksCannotModifyOrDismissFreshEditor() {
        openLocalModels()
        reveal("local-model-rename:extra-local").performClick()
        val before = fixture.settings.localModelCatalogSnapshot()
        // Capture direct dismissal before editing; a dirty editor only requests discard.
        val oldCancel = checkNotNull(node("dialog-cancel").fetchSemanticsNode().config[SemanticsActions.OnClick].action)
        node("settings-field:展示名称").performTextReplacement("stale editor name")
        node("dialog-confirm").assertIsEnabled()
        val oldSave = checkNotNull(node("dialog-confirm").fetchSemanticsNode().config[SemanticsActions.OnClick].action)
        discardEditorChanges()
        reveal("local-model-rename:extra-local").performClick()
        node("settings-field:展示名称").assertEditableText("Extra local model")
        node("dialog-confirm").assertIsNotEnabled()
        node("settings-field:展示名称").performTextReplacement("fresh editor name")
        node("dialog-confirm").assertIsEnabled()
        mainThread { assertTrue(oldSave()) }
        node("catalog-model-editor").assertExists()
        node("dialog-confirm").assertIsEnabled()
        node("settings-field:展示名称").assertEditableText("fresh editor name")
        assertEquals(before, fixture.settings.localModelCatalogSnapshot())
        mainThread { assertTrue(oldCancel()) }
        node("catalog-model-editor").assertExists()
        node("dialog-confirm").assertIsEnabled()
        node("settings-field:展示名称").assertEditableText("fresh editor name")
        discardEditorChanges()
        assertEquals(before, fixture.settings.localModelCatalogSnapshot())
        assertEquals(0, fixture.opens.get()); assertNull(fixture.controller.active)
    }
    fun testOldConfirmationAfterPauseCannotModifyOrDismissFreshConfirmation() {
        openLocalModels()
        reveal("local-model-rename:extra-local").performClick()
        awaitUniqueTag("catalog-model-editor")
        awaitDialogTouchReady(node("local-model-delete:extra-local"))
        requestExtraDeletion()
        val stale = retainedClickCallback(node("dialog-confirm"))
        val staleCancel = retainedClickCallback(node("dialog-cancel"))
        realPauseResume(activity)
        awaitUniqueTag("page:主模型服务商")
        node("delete-confirm-dialog").assertDoesNotExist()
        // Pause revokes the confirmation, but the editing session is retained.
        awaitUniqueTag("catalog-model-editor")
        node("settings-field:展示名称").assertEditableText("Extra local model")
        ui.waitUntil(5_000) {
            ui.onAllNodes(hasTestTag("local-model-delete:extra-local") and isEnabled()).fetchSemanticsNodes().size == 1
        }
        awaitDialogTouchReady(node("local-model-delete:extra-local"))
        requestExtraDeletion()
        val before = checkNotNull(fixture.settings.localModelCatalogSnapshot())
        for (callback in listOf(stale, staleCancel)) {
            mainThread { callback() }
            node("delete-confirm-dialog").assertExists()
            assertEquals(before, fixture.settings.localModelCatalogSnapshot())
        }
        awaitNodeTouchReady(node("dialog-confirm"))
        node("dialog-confirm").performClick()
        awaitVisualIdle()
        awaitControl("fresh local delete completed") { !fixture.controller.dataBusy }
        ui.waitUntil(5_000) {
            ui.mainClock.advanceTimeByFrame()
            ui.onAllNodesWithTag("local-model:extra-local").fetchSemanticsNodes().isEmpty()
        }
        assertEquals(before.models.filterNot { it.id == "extra-local" },
            checkNotNull(fixture.settings.localModelCatalogSnapshot()).models)
        assertEquals(0, fixture.opens.get()); assertNull(fixture.controller.active)
    }
    fun testUnsavedModelAddSurvivesRepeatedPauseWithoutWritingCatalog() {
        openLocalModels()
        val before = fixture.settings.localModelCatalogSnapshot()
        reveal("local-model-add").performClick()
        node("settings-field:展示名称").performTextReplacement("retained custom model")
        node("settings-field:Model ID").performTextReplacement("retained-model-id")
        node("settings-field:上下文窗口").performTextReplacement("32.768")
        repeat(2) {
            realPauseResume(activity)
            awaitUniqueTag("catalog-model-editor")
            node("dialog-confirm").assertIsEnabled()
            node("settings-field:展示名称").assertEditableText("retained custom model")
            node("settings-field:Model ID").assertEditableText("retained-model-id")
            node("settings-field:上下文窗口").assertEditableText("32.768")
            assertEquals(before, fixture.settings.localModelCatalogSnapshot())
        }
        discardEditorChanges()
        assertEquals(before, fixture.settings.localModelCatalogSnapshot())
        assertEquals(0, fixture.opens.get())
    }
    fun testUnsavedModelEditSurvivesPauseAndRejectsOldSaveCallback() {
        openLocalModels()
        val before = fixture.settings.localModelCatalogSnapshot()
        reveal("local-model-rename:extra-local").performClick()
        node("settings-field:展示名称").performTextReplacement("retained local rename")
        val oldSave = checkNotNull(node("dialog-confirm").fetchSemanticsNode().config[SemanticsActions.OnClick].action)
        realPauseResume(activity)
        awaitUniqueTag("catalog-model-editor")
        node("dialog-confirm").assertIsEnabled()
        mainThread { oldSave() }
        node("settings-field:展示名称").assertEditableText("retained local rename")
        assertEquals(before, fixture.settings.localModelCatalogSnapshot())
        node("dialog-confirm").performClick()
        awaitControl("resumed local rename saved") {
            fixture.settings.localModelCatalogSnapshot()?.models?.single { it.id == "extra-local" }?.displayName == "retained local rename"
        }
        assertEquals(0, fixture.opens.get())
    }

}
