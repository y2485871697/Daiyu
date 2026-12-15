package app.daiyu.android

import androidx.activity.compose.setContent
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.referentialEqualityPolicy
import androidx.compose.ui.graphics.toPixelMap
import app.daiyu.android.ui.screens.settings.ModelSettingsDraftUi
import app.daiyu.android.ui.screens.settings.ModelSettingsScreen
import app.daiyu.android.ui.screens.settings.RetainedModelSaveAction
import app.daiyu.android.ui.screens.settings.rememberUpdatedSettingsDraft
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import app.daiyu.android.data.model.AppearanceSettings
import app.daiyu.android.ui.app.AgentAppTheme
import app.daiyu.android.ui.screens.settings.RetainedProviderConfigurationForm

/** Real route/controller/store; no model or balance network request is made. */
class ProviderSavePositionActivityTest : WiredActivityTestCase() {
    internal override fun createFixture(): RunControlFixture = super.createFixture().also {
        it.settings.modelCatalogSnapshot()
    }

    private fun form(): Pair<Any, LazyListState> = ui.onNode(
        SemanticsMatcher.keyIsDefined(RetainedProviderConfigurationForm), useUnmergedTree = true,
    ).fetchSemanticsNode().config[RetainedProviderConfigurationForm]

    private fun awaitSavedForm(title: String) {
        awaitUniqueTag("page:$title")
        ui.waitUntil(5_000) {
            ui.onAllNodes(hasTestTag("model-save") and hasContentDescription("已保存") and !isEnabled())
                .fetchSemanticsNodes().size == 1 && !fixture.controller.dataBusy
        }
        awaitVisualIdle()
        val save = providerSave(title).assertIsNotEnabled().fetchSemanticsNode().boundsInRoot
        providerDelete(title).assertIsEnabled()
        val check = ui.onNodeWithTag("model-save-status", useUnmergedTree = true).assertIsDisplayed()
            .assertContentDescriptionEquals("已保存").assert(hasAnyAncestor(hasTestTag("model-save")))
            .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.Text))
        ui.onNodeWithText("已保存", useUnmergedTree = true).assertDoesNotExist()
        val status = check.fetchSemanticsNode().boundsInRoot
        assertEquals(save.center.x, status.center.x, 1f)
        assertEquals(save.center.y, status.center.y, 1f)
        val pixels = captureScreenNode(check).toPixelMap()
        assertTrue("green saved check", (0 until pixels.height).any { y ->
            (0 until pixels.width).any { x ->
                val color = pixels[x, y]
                kotlin.math.abs(color.red - 52f / 255) < .03f && kotlin.math.abs(color.green - 178f / 255) < .03f &&
                    kotlin.math.abs(color.blue - 51f / 255) < .03f
            }
        })
    }

    private fun saveAtBottom(title: String, savedTitle: String) {
        val registration = title == "添加提供商"
        reveal("provider-balance-open", title, lazyKey = "provider_balance").assertIsDisplayed()
        val save = if (registration) newProviderSave() else providerSave(title).assertContentDescriptionEquals("保存配置")
        val before = form()
        val position = ui.runOnIdle {
            before.second.firstVisibleItemIndex to before.second.firstVisibleItemScrollOffset
        }
        assertTrue("test must save away from the top", position.first > 0 || position.second > 0)
        save.assertIsEnabled().performClick()
        if (registration) {
            // Registration opens the models tab. The configuration composition is disposed,
            // but its list owner and offset must survive the round trip.
            awaitUniqueTag("page:$savedTitle")
            awaitUniqueTag("local-model-add")
            node("settings-radio:模型").assertIsSelected()
            ui.waitUntil(5_000) {
                ui.onAllNodes(hasTestTag("local-model-add") and isEnabled()).fetchSemanticsNodes().size == 1
            }
            ui.onNodeWithText("请先在配置页保存 Base URL 和 API Key，再添加或拉取模型。").assertDoesNotExist()
            node("settings-radio:配置").performClick()
        }
        awaitSavedForm(savedTitle)
        val after = form()
        if (!registration) assertSame("save must not reconstruct the form", before.first, after.first)
        assertSame("save must keep the scroll owner", before.second, after.second)
        ui.runOnIdle {
            assertEquals(position.first, after.second.firstVisibleItemIndex)
            assertEquals(position.second, after.second.firstVisibleItemScrollOffset)
        }
        node("provider-balance-open").assertIsDisplayed()
        ui.onNodeWithText("正在读取提供商详情").assertDoesNotExist()
    }

    fun testFirstRegistrationAndFollowingEditSaveKeepOneFormAndBottomPosition() {
        val previous = fixture.controller.providers.snapshot()
        showScrollableProviderRoute()
        openProviderTemplate()
        node("provider-auth-api-key").assertIsEnabled().performClick()
        awaitUniqueTag("page:添加提供商")
        reveal("provider-name", "添加提供商").performTextReplacement("Position provider")
        reveal("settings-field:Base URL", "添加提供商").performTextReplacement("https://position.invalid")
        reveal("settings-field:API Key", "添加提供商").performTextReplacement("position-test-key")
        saveAtBottom("添加提供商", "Position provider")
        val registered = fixture.controller.providers.snapshot()
        val slot = registered.providers.single { added -> previous.providers.none { it.slotId == added.slotId } }.slotId
        assertEquals(previous.activeSlotId, registered.activeSlotId)
        val editor = fixture.controller.providers.editor(slot)
        val saved = fixture.controller.providers.editing(editor).settings
        assertEquals("https://position.invalid", saved.endpoint)
        assertEquals("position-test-key", saved.apiKey)
        val catalog = fixture.controller.providers.withEditor(editor) { it.localModelCatalogSnapshot() }
        assertNotNull("the first save must initialize the catalog without a test-side migration", catalog)
        assertTrue(checkNotNull(catalog).models.isEmpty())

        reveal("provider-name", "Position provider").performTextReplacement("Renamed position provider")
        saveAtBottom("Position provider", "Renamed position provider")
        val currentEditor = fixture.controller.providers.editor(slot)
        assertEquals(saved, fixture.controller.providers.editing(currentEditor).settings)
        val currentCatalog = fixture.controller.providers.withEditor(currentEditor) { it.localModelCatalogSnapshot() }
        assertEquals(catalog?.providerIdentity, currentCatalog?.providerIdentity)
        assertEquals(catalog?.models, currentCatalog?.models)
        assertEquals("Renamed position provider",
            fixture.controller.providers.snapshot().providers.single { it.slotId == slot }.name)

        reveal("provider-name", "Renamed position provider").performTextReplacement("Third position name")
        node("provider-name").assertTextContains("Third position name")
        providerSave("Renamed position provider").assertIsEnabled().assertContentDescriptionEquals("保存配置")
        ui.onNodeWithTag("model-save-status", useUnmergedTree = true).assertDoesNotExist()
        saveAtBottom("Renamed position provider", "Third position name")
        assertEquals("Third position name", fixture.controller.providers.snapshot().providers.single { it.slotId == slot }.name)

        // A real switch must NOT reuse the first provider's form or its scroll state.
        val first = form()
        mainThread { activity.onBackPressedDispatcher.onBackPressed() }
        awaitUniqueTag("provider-management")
        val other = previous.providers.first().slotId
        reveal("provider-open-$other", "模型提供商").performClick()
        awaitModelEditor()
        assertNotSame(first.first, form().first)
        assertNotSame(first.second, form().second)
        providerSave(previous.providers.single { it.slotId == other }.name).assertIsNotEnabled()
        ui.onNodeWithTag("model-save-status", useUnmergedTree = true).assertDoesNotExist()
        assertEquals(0, fixture.opens.get())
    }

    fun testExistingProviderSaveAndValidationFailureKeepPositionAndCatalog() {
        val snapshot = fixture.controller.providers.snapshot()
        val slot = snapshot.providers.first().slotId
        val before = fixture.settings.load()
        val catalog = fixture.settings.localModelCatalogSnapshot()
        showScrollableProviderRoute()
        reveal("provider-open-$slot", "模型提供商").performClick()
        awaitModelEditor()
        val title = snapshot.providers.first().name
        val toggle = reveal("settings-switch:启用", title, lazyKey = "model_connection").assertIsOn()
        val list = form().second
        val center = toggle.fetchSemanticsNode().boundsInRoot.center.y - node("page:$title").fetchSemanticsNode().boundsInRoot.top
        ui.runOnIdle {
            val layout = list.layoutInfo
            val connection = layout.visibleItemsInfo.single { it.key == "model_connection" }
            val top = connection.offset - layout.viewportStartOffset
            assertTrue("enable switch belongs to the connection item", center >= top && center <= top + connection.size)
        }
        providerSave(title).assertIsNotEnabled().assertContentDescriptionEquals("保存配置").performTouchInput { click() }
        ui.onNodeWithTag("model-save-status", useUnmergedTree = true).assertDoesNotExist()
        assertEquals(snapshot, fixture.controller.providers.snapshot())
        assertEquals(before, fixture.settings.load())
        assertEquals(catalog?.providerIdentity, fixture.settings.localModelCatalogSnapshot()?.providerIdentity)
        assertEquals(catalog?.models, fixture.settings.localModelCatalogSnapshot()?.models)

        reveal("provider-name", title).performTextReplacement("First rename")
        node("provider-name").assertTextContains("First rename")
        saveAtBottom(title, "First rename")
        reveal("provider-name", "First rename").performTextReplacement("After renamed save")
        node("provider-name").assertTextContains("After renamed save")
        saveAtBottom("First rename", "After renamed save")
        assertEquals("After renamed save", fixture.controller.providers.snapshot().providers.single { it.slotId == slot }.name)
        val currentTitle = "After renamed save"
        reveal("settings-field:API Key", currentTitle).performTextReplacement("")
        providerSave(currentTitle).assertIsEnabled()
        val failedForm = form()
        node("model-save").performClick()
        val error = providerSaveError().assertTextEquals("未保存，请检查输入和必要确认。")
        val bottom = error.fetchSemanticsNode().boundsInRoot
        node("page:$currentTitle").performScrollToKey("bottom_spacer")
        awaitVisualIdle()
        assertEquals("error stays pinned while the list scrolls", bottom, error.assertIsDisplayed().fetchSemanticsNode().boundsInRoot)
        providerSave(currentTitle).assertIsEnabled()
        ui.onNodeWithTag("model-save-status", useUnmergedTree = true).assertDoesNotExist()
        assertSame(failedForm.first, form().first)
        assertSame(failedForm.second, form().second)
        assertEquals(before, fixture.settings.load())
        assertEquals(catalog?.providerIdentity, fixture.settings.localModelCatalogSnapshot()?.providerIdentity)
        assertEquals(catalog?.models, fixture.settings.localModelCatalogSnapshot()?.models)
        assertEquals(0, fixture.opens.get())
    }

    fun testEqualDraftReplacementUpdatesIdentityAndKeepsCurrentNameEditable() {
        val original = ModelSettingsDraftUi(providerName = "Equal provider", endpoint = "https://equal.invalid", apiKey = "test-key")
        val draftState = mutableStateOf(original, referentialEqualityPolicy())
        var currentIdentity: () -> Boolean = { false }
        var saves = 0
        mainThread { activity.setContent {
            AgentAppTheme(AppearanceSettings(), false) {
                val draft = draftState.value
                val latest by rememberUpdatedSettingsDraft(draft)
                currentIdentity = { latest === draft }
                ModelSettingsScreen(draft, { draftState.value = it }, { saves++ }, onFetchCatalog = {}, onBack = {},
                    providerName = "Equal provider", pageTitle = "Equal provider", showCatalog = false)
            }
        } }
        awaitUniqueTag("provider-name")
        val staleIdentity = currentIdentity
        val staleSubmit = providerSave("Equal provider")
            .fetchSemanticsNode().config[RetainedModelSaveAction]
        val replacement = original.copy()
        assertEquals(original, replacement)
        assertNotSame(original, replacement)
        mainThread { draftState.value = replacement }
        ui.waitForIdle()
        assertFalse("an equal old draft must not regain editing authority", staleIdentity())
        assertTrue("the latest equal draft must own new callbacks", currentIdentity())
        mainThread { staleSubmit() }
        assertEquals("an old equal draft cannot submit", 0, saves)
        reveal("provider-name", "Equal provider").performTextReplacement("Equal draft is editable")
        node("provider-name").assertTextContains("Equal draft is editable")
        providerSave("Equal provider").performClick()
        assertEquals(1, saves)
    }

    fun testBlockedSaveKeepsTopBarAndRejectsTouchAndStaleActions() {
        val snapshot = fixture.controller.providers.snapshot()
        val slot = snapshot.providers.first().slotId
        val title = snapshot.providers.first().name
        showScrollableProviderRoute()
        reveal("provider-open-$slot", "模型提供商").performClick()
        awaitModelEditor()
        providerSave(title).assertIsNotEnabled()
        reveal("settings-field:API Key", title).performTextReplacement("blocked-save-key")
        val save = providerSave(title).assertIsEnabled().fetchSemanticsNode()
        val host = ui.onNode(SemanticsMatcher.keyIsDefined(RetainedProviderConfigurationForm), useUnmergedTree = true)
        val bounds = host.fetchSemanticsNode().boundsInRoot
        val sample = save.boundsInRoot.center - bounds.topLeft
        val staleSave = save.config[RetainedModelSaveAction]
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor()
        val held = executor.submit<Unit> {
            fixture.settings.modelCatalog.readConfiguration {
                entered.countDown()
                check(release.await(30, TimeUnit.SECONDS))
            }
        }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            node("model-save").performClick()
            ui.waitUntil(5_000) { !fixture.controller.providerConfigurationAvailable() }
            assertFalse(fixture.controller.dataBusy)
            ui.waitForIdle()
            host.assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Disabled))
            ui.onNodeWithTag("model-save").assertDoesNotExist()
            host.assertContentDescriptionEquals("正在保存配置")
            assertEquals(bounds, host.fetchSemanticsNode().boundsInRoot)
            host.performTouchInput { click(sample) }
            mainThread { staleSave(); staleSave() }
            assertFalse(fixture.controller.providerConfigurationAvailable())
            assertFalse(fixture.controller.dataBusy)
            release.countDown()
            held.get(5, TimeUnit.SECONDS)
            awaitSavedForm(title)
            ui.onNodeWithTag("model-save-error").assertDoesNotExist()
            assertEquals("blocked-save-key", fixture.settings.load().apiKey)
            reveal("provider-name", title).performTextReplacement("Editable after blocked save")
            node("provider-name").assertTextContains("Editable after blocked save")
            assertEquals(0, fixture.opens.get())
        } finally {
            release.countDown()
            held.get(5, TimeUnit.SECONDS)
            executor.shutdownNow()
        }
    }

}
